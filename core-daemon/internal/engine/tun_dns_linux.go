//go:build linux

package engine

import (
	"bytes"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"

	"github.com/sagernet/sing-box/option"
)

const (
	hacboxResolvConfSentinel = "# Managed by HacBox TUN — automatically restored on disconnect\n"
	defaultLinuxTunName      = "hacbox0"
	defaultResolvConfPath    = "/etc/resolv.conf"
)

type linuxTunDNSOps struct {
	resolvConfPath  string
	lookPath        func(string) (string, error)
	runCmd          func(name string, stdin string, args ...string) error
	systemdResolved func() bool
}

var defaultLinuxTunDNSOps = linuxTunDNSOps{
	resolvConfPath:  defaultResolvConfPath,
	lookPath:        exec.LookPath,
	runCmd:          runLinuxDNSCmd,
	systemdResolved: isSystemdResolvedActive,
}

func runLinuxDNSCmd(name string, stdin string, args ...string) error {
	cmd := exec.Command(name, args...)
	if stdin != "" {
		cmd.Stdin = strings.NewReader(stdin)
	}
	return cmd.Run()
}

// isSystemdResolvedActive detects whether systemd-resolved manages host DNS.
// Locked sing-tun (tun_linux.go) already invokes resolvectl automatically when
// systemd-resolved is active; we avoid racing or overriding it.
func isSystemdResolvedActive() bool {
	if _, err := exec.LookPath("resolvectl"); err != nil {
		return false
	}
	if target, err := filepath.EvalSymlinks(defaultResolvConfPath); err == nil {
		if strings.Contains(target, "/systemd/resolve/") {
			return true
		}
	}
	if raw, err := os.ReadFile(defaultResolvConfPath); err == nil {
		for _, line := range strings.Split(string(raw), "\n") {
			fields := strings.Fields(line)
			if len(fields) >= 2 && fields[0] == "nameserver" && fields[1] == "127.0.0.53" {
				return true
			}
		}
	}
	if _, err := os.Stat("/run/systemd/resolve/stub-resolv.conf"); err == nil {
		if err := exec.Command("systemctl", "is-active", "--quiet", "systemd-resolved").Run(); err == nil {
			return true
		}
	}
	return false
}

// installTunDNS complements sing-tun's native resolvectl support on Linux hosts
// that do NOT run systemd-resolved (for example minimal or openresolv systems).
func installTunDNS(inbounds []option.Inbound) (func(), error) {
	return installTunDNSWithOps(inbounds, defaultLinuxTunDNSOps)
}

func extractTunDNSConfig(inbounds []option.Inbound) (ifName string, servers []netip.Addr) {
	for _, inbound := range inbounds {
		t, ok := inbound.Options.(*option.TunInboundOptions)
		if !ok || inbound.Tag != "tun-in" || !t.AutoRoute || t.DNSMode == "disabled" || len(t.DNSAddress) > 0 {
			continue
		}
		ifName = strings.TrimSpace(t.InterfaceName)
		if ifName == "" {
			ifName = defaultLinuxTunName
		}
		for _, prefix := range t.Address {
			if peer := prefix.Addr().Next(); prefix.Contains(peer) {
				servers = append(servers, peer)
			}
		}
		return ifName, servers
	}
	return "", nil
}

func formatResolvConfBody(servers []netip.Addr) string {
	var b strings.Builder
	b.WriteString(hacboxResolvConfSentinel)
	for _, addr := range servers {
		b.WriteString("nameserver ")
		b.WriteString(addr.String())
		b.WriteByte('\n')
	}
	return b.String()
}

func installTunDNSWithOps(inbounds []option.Inbound, ops linuxTunDNSOps) (func(), error) {
	ifName, servers := extractTunDNSConfig(inbounds)
	if len(servers) == 0 {
		return nil, nil
	}
	// When systemd-resolved is active, sing-tun's native setSearchDomainForSystemdResolved
	// already configures resolvectl dns/domain/default-route and reverts on Close.
	if ops.systemdResolved != nil && ops.systemdResolved() {
		return nil, nil
	}

	body := formatResolvConfBody(servers)

	// Fallback 1: openresolv / resolvconf
	if ops.lookPath != nil && ops.runCmd != nil {
		if resolvconfBin, err := ops.lookPath("resolvconf"); err == nil && resolvconfBin != "" {
			if err := ops.runCmd(resolvconfBin, body, "-a", ifName); err == nil {
				var once sync.Once
				return func() {
					once.Do(func() {
						_ = ops.runCmd(resolvconfBin, "", "-d", ifName)
					})
				}, nil
			}
		}
	}

	// Fallback 2: plain writable regular /etc/resolv.conf (never clobber symlinks
	// owned by another resolver manager, and gracefully skip when non-root).
	resolvPath := ops.resolvConfPath
	if resolvPath == "" {
		return nil, nil
	}
	lstat, err := os.Lstat(resolvPath)
	if err != nil || !lstat.Mode().IsRegular() {
		return nil, nil
	}
	origBytes, err := os.ReadFile(resolvPath)
	if err != nil {
		return nil, nil
	}
	// Avoid overwriting an existing sentinel backup if recovering from an unclean exit.
	if bytes.HasPrefix(origBytes, []byte(hacboxResolvConfSentinel)) {
		return nil, nil
	}
	if err := os.WriteFile(resolvPath, []byte(body), lstat.Mode().Perm()); err != nil {
		// Unprivileged CAP_NET_ADMIN mode cannot write /etc/resolv.conf; do not fail TUN start.
		return nil, nil
	}

	var once sync.Once
	return func() {
		once.Do(func() {
			cur, err := os.ReadFile(resolvPath)
			if err != nil || !bytes.HasPrefix(cur, []byte(hacboxResolvConfSentinel)) {
				return
			}
			_ = os.WriteFile(resolvPath, origBytes, lstat.Mode().Perm())
		})
	}, nil
}
