//go:build cgo

package main

import (
	"net"
	"os"
	"path/filepath"
	"testing"
)

func TestOwnsLocalProxyListener(t *testing.T) {
	pid := os.Getpid()
	for _, tc := range []struct {
		network, addr string
		want          bool
	}{
		{"tcp4", "127.0.0.1:0", true},
		{"tcp", "0.0.0.0:0", true}, // Go may bind a dual-stack socket in LAN mode.
		{"tcp6", "[::1]:0", false},
	} {
		l, err := net.Listen(tc.network, tc.addr)
		if err != nil {
			t.Fatal(err)
		}
		port := l.Addr().(*net.TCPAddr).Port
		got := ownsListener(pid, port)
		if got != tc.want || ownsListener(0, port) || ownsListener(pid, port+65536) {
			t.Errorf("%s %s listener %v: got %v, want %v", tc.network, tc.addr, l.Addr(), got, tc.want)
		}
		if err := l.Close(); err != nil {
			t.Fatal(err)
		}
		if ownsListener(pid, port) {
			t.Error("accepted a closed listener")
		}
	}
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	if ownsListener(pid, udp.LocalAddr().(*net.UDPAddr).Port) {
		t.Error("accepted a UDP port")
	}
}

func TestPrivateProxyState(t *testing.T) {
	root := t.TempDir()
	state := filepath.Join(root, "state")
	owner := uint32(os.Geteuid())
	for range 2 {
		if err := prepareProxyDir(state, owner); err != nil {
			t.Fatal(err)
		}
	}
	if err := prepareProxyDir(state, owner+1); err == nil {
		t.Fatal("accepted foreign ownership")
	}
	link := filepath.Join(root, "link")
	if err := os.Symlink(state, link); err != nil {
		t.Fatal(err)
	}
	if err := prepareProxyDir(link, owner); err == nil {
		t.Fatal("followed a symbolic link")
	}
	if err := os.Chmod(state, 0755); err != nil {
		t.Fatal(err)
	}
	if err := prepareProxyDir(state, owner); err == nil {
		t.Fatal("accepted a readable recovery directory")
	}
}
