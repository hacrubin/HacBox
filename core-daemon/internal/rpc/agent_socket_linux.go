package rpc

import (
	"net"
	"os"
	"path/filepath"

	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

func agentSocket(dir, suffix string) (net.Listener, string) {
	path := filepath.Join(dir, "agent-"+suffix+".sock")
	if len(path) > maxUnixSocketPathLen {
		return nil, ""
	}
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, ""
	}
	uid := os.Getuid()
	if os.Geteuid() == 0 {
		if owner, gid, ok := userfile.ResolveTargetOwner(dir); ok {
			uid = owner
			if os.Chown(path, uid, gid) != nil {
				ln.Close()
				return nil, ""
			}
		}
	}
	if os.Chmod(path, 0600) != nil {
		ln.Close()
		return nil, ""
	}
	return &peerCredListener{UnixListener: ln, allowedUID: uint32(uid)}, path
}
