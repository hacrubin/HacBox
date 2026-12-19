//go:build linux

package rpc

import (
	"net"
	"path/filepath"
	"testing"
)

func TestIsDefaultRouteDst(t *testing.T) {
	if ok, v6 := isDefaultRouteDst(nil); !ok || v6 {
		t.Fatalf("nil dst should be IPv4 default, got (%v,%v)", ok, v6)
	}
	_, v4Def, _ := net.ParseCIDR("0.0.0.0/0")
	if ok, v6 := isDefaultRouteDst(v4Def); !ok || v6 {
		t.Fatalf("0.0.0.0/0 should be IPv4 default, got (%v,%v)", ok, v6)
	}
	_, v6Def, _ := net.ParseCIDR("::/0")
	if ok, v6 := isDefaultRouteDst(v6Def); !ok || !v6 {
		t.Fatalf("::/0 should be IPv6 default, got (%v,%v)", ok, v6)
	}
	_, specific, _ := net.ParseCIDR("192.168.1.0/24")
	if ok, _ := isDefaultRouteDst(specific); ok {
		t.Fatal("192.168.1.0/24 must not be treated as default route")
	}
}

func TestIsIgnoredLinuxInterface(t *testing.T) {
	for _, name := range []string{"lo", "hacbox0", "HacBoxTUN", ""} {
		if !isIgnoredLinuxInterface(name) {
			t.Fatalf("expected %q to be ignored", name)
		}
	}
	for _, name := range []string{"eth0", "wlan0", "enp3s0", "wlp2s0"} {
		if isIgnoredLinuxInterface(name) {
			t.Fatalf("expected %q NOT to be ignored", name)
		}
	}
}

func TestLinuxUnixSocketPeerCredListener(t *testing.T) {
	dir := t.TempDir()
	ln, sockPath, err := openPlatformUnixListener(dir, false, "")
	if err != nil {
		t.Fatalf("openPlatformUnixListener failed: %v", err)
	}
	if ln == nil || sockPath == "" {
		t.Fatalf("expected valid unix listener and socket path, got ln=%v path=%q", ln, sockPath)
	}
	defer ln.Close()
	if filepath.Base(sockPath) != "background.sock" {
		t.Fatalf("unexpected socket name: %s", sockPath)
	}

	done := make(chan error, 1)
	go func() {
		conn, aErr := ln.Accept()
		if aErr == nil {
			_ = conn.Close()
		}
		done <- aErr
	}()

	client, err := net.Dial("unix", sockPath)
	if err != nil {
		t.Fatalf("dial unix socket failed: %v", err)
	}
	_ = client.Close()
	if err := <-done; err != nil {
		t.Fatalf("Accept failed: %v", err)
	}
}
