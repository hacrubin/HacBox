//go:build linux

package engine

import (
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/option"
)

func sampleTunInbounds() []option.Inbound {
	return []option.Inbound{
		{
			Tag: "tun-in",
			Options: &option.TunInboundOptions{
				InterfaceName: "hacbox0",
				AutoRoute:     true,
				Address: []netip.Prefix{
					netip.MustParsePrefix("172.19.0.1/30"),
					netip.MustParsePrefix("fdfe:dcba:9877::1/126"),
				},
			},
		},
	}
}

func TestLinuxTunDNSSkipsWhenSystemdResolvedActive(t *testing.T) {
	called := false
	release, err := installTunDNSWithOps(sampleTunInbounds(), linuxTunDNSOps{
		systemdResolved: func() bool { return true },
		lookPath: func(string) (string, error) {
			called = true
			return "/sbin/resolvconf", nil
		},
	})
	if err != nil || release != nil || called {
		t.Fatalf("expected no-op under systemd-resolved, got release=%v err=%v called=%v", release != nil, err, called)
	}
}

func TestLinuxTunDNSResolvconfFallback(t *testing.T) {
	var calls []string
	release, err := installTunDNSWithOps(sampleTunInbounds(), linuxTunDNSOps{
		systemdResolved: func() bool { return false },
		lookPath:        func(bin string) (string, error) { return "/usr/sbin/" + bin, nil },
		runCmd: func(name, stdin string, args ...string) error {
			calls = append(calls, name+" "+strings.Join(args, " ")+"|"+strings.TrimSpace(stdin))
			return nil
		},
	})
	if err != nil || release == nil {
		t.Fatalf("expected resolvconf release func, got release=%v err=%v", release != nil, err)
	}
	release()
	release() // idempotent
	if len(calls) != 2 || !strings.Contains(calls[0], "-a hacbox0") || !strings.Contains(calls[0], "nameserver 172.19.0.2") || !strings.Contains(calls[1], "-d hacbox0") {
		t.Fatalf("unexpected resolvconf calls: %v", calls)
	}
}

func TestLinuxTunDNSResolvConfBackupAndRespectExternalEdit(t *testing.T) {
	dir := t.TempDir()
	resolvPath := filepath.Join(dir, "resolv.conf")
	orig := "nameserver 192.168.1.1\n"
	if err := os.WriteFile(resolvPath, []byte(orig), 0o644); err != nil {
		t.Fatal(err)
	}

	ops := linuxTunDNSOps{
		resolvConfPath:  resolvPath,
		systemdResolved: func() bool { return false },
		lookPath:        func(string) (string, error) { return "", os.ErrNotExist },
	}
	release, err := installTunDNSWithOps(sampleTunInbounds(), ops)
	if err != nil || release == nil {
		t.Fatalf("expected resolv.conf release func, got err=%v", err)
	}
	written, _ := os.ReadFile(resolvPath)
	if !strings.HasPrefix(string(written), hacboxResolvConfSentinel) || !strings.Contains(string(written), "nameserver 172.19.0.2") {
		t.Fatalf("unexpected managed resolv.conf:\n%s", string(written))
	}
	release()
	restored, _ := os.ReadFile(resolvPath)
	if string(restored) != orig {
		t.Fatalf("expected original resolv.conf restored, got %q", string(restored))
	}

	// If externally overwritten while active, release must NOT clobber the external edit.
	release2, err := installTunDNSWithOps(sampleTunInbounds(), ops)
	if err != nil || release2 == nil {
		t.Fatalf("second install failed: %v", err)
	}
	external := "nameserver 8.8.8.8\n"
	_ = os.WriteFile(resolvPath, []byte(external), 0o644)
	release2()
	afterExternal, _ := os.ReadFile(resolvPath)
	if string(afterExternal) != external {
		t.Fatalf("release clobbered external resolv.conf edit: got %q", string(afterExternal))
	}
}
