package config

import (
	"net"
	"net/netip"
	"strings"
)

// IsGlobalUnicastIPv6 reports whether addr is a routable public IPv6 unicast address
// (excluding loopback, link-local, multicast, ULA fc00::/7, Teredo 2001::/32, 6to4 2002::/16,
// and IPv4-mapped ::ffff:0:0/96).
func IsGlobalUnicastIPv6(addr netip.Addr) bool {
	if !addr.IsValid() || !addr.Is6() || addr.Is4In6() {
		return false
	}
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() || addr.IsPrivate() {
		return false
	}
	b := addr.As16()
	// Teredo 2001::/32
	if b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00 {
		return false
	}
	// 6to4 2002::/16
	if b[0] == 0x20 && b[1] == 0x02 {
		return false
	}
	return true
}

func isVirtualTunInterface(name string) bool {
	n := strings.ToLower(strings.TrimSpace(name))
	for _, prefix := range []string{
		"hacbox", "wintun", "utun", "tun", "tap", "wg", "wireguard",
		"tailscale", "zerotier", "clash", "sing", "mihomo", "flclash",
		"docker", "veth", "br-", "wsl",
	} {
		if strings.HasPrefix(n, prefix) || strings.Contains(n, "hacboxtun") {
			return true
		}
	}
	return false
}

// HasHostGlobalIPv6 checks whether at least one active non-TUN host interface holds a global
// unicast IPv6 address and performs a zero-packet kernel UDP route lookup when not captured
// by our own TUN adapter.
func HasHostGlobalIPv6() bool {
	ifaces, err := net.Interfaces()
	if err != nil {
		return false
	}
	hasPhysicalV6 := false
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		if isVirtualTunInterface(iface.Name) {
			continue
		}
		addrs, addrErr := iface.Addrs()
		if addrErr != nil {
			continue
		}
		for _, raw := range addrs {
			var ip net.IP
			switch v := raw.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil {
				continue
			}
			if parsed, ok := netip.AddrFromSlice(ip); ok && IsGlobalUnicastIPv6(parsed) {
				hasPhysicalV6 = true
				break
			}
		}
		if hasPhysicalV6 {
			break
		}
	}
	if !hasPhysicalV6 {
		return false
	}
	// Zero-packet kernel FIB check (UDP connect sends nothing over the wire).
	conn, err := net.Dial("udp6", "[2400:3200::1]:53")
	if err != nil {
		return false
	}
	defer conn.Close()
	udpAddr, ok := conn.LocalAddr().(*net.UDPAddr)
	if !ok || udpAddr.IP == nil {
		return true
	}
	local, ok := netip.AddrFromSlice(udpAddr.IP)
	if !ok {
		return true
	}
	// If our own TUN (fdfe:dcba:9877::1, ULA) currently holds ::/0 during a live reload,
	// trust the physical interface check above rather than falsely returning false.
	if local.IsPrivate() && strings.HasPrefix(strings.ToLower(local.String()), "fdfe:dcba:9877:") {
		return true
	}
	return IsGlobalUnicastIPv6(local)
}

func EffectiveTunIPv6(mode string, hostIPv6 bool) bool {
	switch strings.ToUpper(strings.TrimSpace(mode)) {
	case "DISABLE":
		return false
	case "PREFER", "ONLY":
		return true
	default: // ENABLE
		return hostIPv6
	}
}

func EffectiveDirectIPv6(mode string, hostIPv6 bool) bool {
	switch strings.ToUpper(strings.TrimSpace(mode)) {
	case "DISABLE":
		return false
	case "ONLY":
		return true
	default: // ENABLE, PREFER
		return hostIPv6
	}
}
