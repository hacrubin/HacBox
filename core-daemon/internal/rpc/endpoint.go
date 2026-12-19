package rpc

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

type ServiceEndpointFile struct {
	Addr         string `json:"addr"`
	SocketPath   string `json:"socketPath,omitempty"`
	Token        string `json:"token"`
	PID          int    `json:"pid"`
	StartedAt    int64  `json:"startedAt"`
	BinaryPath   string `json:"binaryPath,omitempty"`
	BinarySHA256 string `json:"binarySha256,omitempty"`
}

func fileSHA256Hex(path string) (string, error) {
	if strings.TrimSpace(path) == "" {
		return "", errors.New("empty executable path")
	}
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

type rpcEndpoint struct {
	listener     net.Listener
	unixListener net.Listener
	socketPath   string
	path         string
	raw          []byte
}

func (s *Server) openEndpoint(path string) (net.Listener, error) {
	ln, _, err := s.openEndpointWithMode(path, false)
	return ln, err
}

func (s *Server) openEndpointWithMode(path string, service bool) (net.Listener, net.Listener, error) {
	s.endpointMu.Lock()
	defer s.endpointMu.Unlock()
	select {
	case <-s.stopCh:
		return nil, nil, net.ErrClosed
	default:
	}
	if s.endpoint != nil {
		return nil, nil, errors.New("RPC endpoint already open")
	}
	tokenBytes := make([]byte, 32)
	if _, err := rand.Read(tokenBytes); err != nil {
		return nil, nil, err
	}

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, nil, err
	}
	unixLn, sockPath, unixErr := openPlatformUnixListener(filepath.Dir(path), service, s.userSID)
	if unixErr != nil {
		s.LogDiagnostic(3, fmt.Sprintf("[service] unix socket listener unavailable (using loopback TCP): %v", unixErr))
	}

	binPath := strings.TrimSpace(s.execPath)
	if binPath == "" {
		binPath, _ = os.Executable()
	}
	binSHA, shaErr := fileSHA256Hex(binPath)
	if shaErr != nil && binPath != "" {
		s.LogDiagnostic(3, fmt.Sprintf("[service] failed to hash core executable %s: %v", binPath, shaErr))
	}

	ep := ServiceEndpointFile{
		Addr:         ln.Addr().String(),
		SocketPath:   sockPath,
		Token:        hex.EncodeToString(tokenBytes),
		PID:          os.Getpid(),
		StartedAt:    model.NowMs(),
		BinaryPath:   binPath,
		BinarySHA256: binSHA,
	}
	epRaw, err := json.MarshalIndent(ep, "", "  ")
	if err == nil {
		err = publishEndpoint(path, epRaw)
	}
	if err != nil {
		_ = ln.Close()
		if unixLn != nil {
			_ = unixLn.Close()
		}
		return nil, nil, err
	}
	s.authToken = ep.Token
	s.endpoint = &rpcEndpoint{
		listener:     ln,
		unixListener: unixLn,
		socketPath:   sockPath,
		path:         path,
		raw:          epRaw,
	}
	return ln, unixLn, nil
}

// Publish a complete, owner-only record readable by the desktop user who owns dataDir.
func publishEndpoint(path string, raw []byte) error {
	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, ".endpoint-*")
	if err != nil {
		return err
	}
	if _, err = f.Write(raw); err == nil {
		err = userfile.ChownNewFile(f, dir)
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(f.Name(), path)
	}
	if err != nil {
		_ = os.Remove(f.Name())
	}
	return err
}

// Shutdown may run without the listener's deferred cleanup. A newer core
// may already have replaced the file, even at the same path and PID.
func (s *Server) closeEndpoint() {
	s.endpointMu.Lock()
	defer s.endpointMu.Unlock()
	ep := s.endpoint
	if ep == nil {
		return
	}
	s.endpoint = nil
	_ = ep.listener.Close()
	if ep.unixListener != nil {
		_ = ep.unixListener.Close()
	}
	if raw, err := os.ReadFile(ep.path); err == nil && bytes.Equal(raw, ep.raw) {
		_ = os.Remove(ep.path)
	}
}
