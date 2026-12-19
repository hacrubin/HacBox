//go:build linux

package rpc

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"golang.org/x/sys/unix"
)

const (
	linuxServiceSocketDir  = "/run/hacbox"
	linuxServiceSocketPath = "/run/hacbox/core.sock"
	maxUnixSocketPathLen   = 100
)

type peerCredListener struct {
	*net.UnixListener
	allowedUID uint32
}

func (l *peerCredListener) Accept() (net.Conn, error) {
	for {
		conn, err := l.AcceptUnix()
		if err != nil {
			return nil, err
		}
		if err := verifyPeerUID(conn, l.allowedUID); err != nil {
			_ = conn.Close()
			continue
		}
		return conn, nil
	}
}

func verifyPeerUID(conn *net.UnixConn, allowedUID uint32) error {
	rawConn, err := conn.SyscallConn()
	if err != nil {
		return err
	}
	var cred *unix.Ucred
	var credErr error
	if err := rawConn.Control(func(fd uintptr) {
		cred, credErr = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
	}); err != nil {
		return err
	}
	if credErr != nil {
		return credErr
	}
	if cred == nil {
		return errors.New("missing SO_PEERCRED credentials")
	}
	if cred.Uid == 0 || cred.Uid == allowedUID {
		return nil
	}
	return errors.New("unauthorized peer UID")
}

func resolveLinuxSocketPath(dataDir string, service bool) string {
	if service {
		if st, err := os.Stat(linuxServiceSocketDir); err == nil && st.IsDir() {
			return linuxServiceSocketPath
		}
		if os.Geteuid() == 0 {
			if err := os.MkdirAll(linuxServiceSocketDir, 0o750); err == nil {
				return linuxServiceSocketPath
			}
		}
	}
	if rtDir := strings.TrimSpace(os.Getenv("XDG_RUNTIME_DIR")); rtDir != "" {
		dir := filepath.Join(rtDir, "hacbox")
		name := "background.sock"
		if service {
			name = "core.sock"
		}
		cand := filepath.Join(dir, name)
		if len(cand) <= maxUnixSocketPathLen && os.MkdirAll(dir, 0o700) == nil {
			return cand
		}
	}
	if strings.TrimSpace(dataDir) != "" {
		name := "background.sock"
		if service {
			name = "service.sock"
		}
		cand := filepath.Join(dataDir, name)
		if len(cand) <= maxUnixSocketPathLen {
			return cand
		}
	}
	return ""
}

func removeStaleUnixSocket(path string) error {
	st, err := os.Lstat(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	if st.Mode()&os.ModeSocket == 0 {
		return errors.New("refusing to remove non-socket file at socket path")
	}
	return os.Remove(path)
}

func openPlatformUnixListener(dataDir string, service bool, userSID string) (net.Listener, string, error) {
	sockPath := resolveLinuxSocketPath(dataDir, service)
	if sockPath == "" {
		return nil, "", nil
	}
	if err := removeStaleUnixSocket(sockPath); err != nil {
		return nil, "", err
	}

	addr := &net.UnixAddr{Name: sockPath, Net: "unix"}
	oldMask := syscall.Umask(0o077)
	ln, err := net.ListenUnix("unix", addr)
	syscall.Umask(oldMask)
	if err != nil {
		return nil, "", err
	}
	ln.SetUnlinkOnClose(true)

	allowedUID := uint32(os.Getuid())
	targetGID := os.Getgid()
	if os.Geteuid() == 0 {
		if uid, gid, ok := userfile.ParseOwnerSpec(userSID); ok {
			allowedUID = uint32(uid)
			if gid >= 0 {
				targetGID = gid
			}
		} else if uid, gid, ok := userfile.ResolveTargetOwner(dataDir); ok {
			allowedUID = uint32(uid)
			if gid >= 0 {
				targetGID = gid
			}
		}
		// Make /run/hacbox/core.sock accessible strictly to root and the owning desktop user.
		if allowedUID > 0 {
			_ = os.Chown(filepath.Dir(sockPath), 0, targetGID)
			_ = os.Chmod(filepath.Dir(sockPath), 0o750)
			_ = os.Chown(sockPath, int(allowedUID), targetGID)
			_ = os.Chmod(sockPath, 0o600)
		}
	} else {
		_ = os.Chmod(sockPath, 0o600)
	}

	return &peerCredListener{UnixListener: ln, allowedUID: allowedUID}, sockPath, nil
}
