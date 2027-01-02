//go:build cgo

package main

import (
	"fmt"
	"net"
	"net/netip"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

func routeConflict(dst netip.Prefix) error {
	return fmt.Errorf("route %s is already in use. Disconnect the competing VPN or exclude its network in LAN bypass settings", dst)
}

func isTunnelDNSRoute(dst netip.Prefix) bool {
	return dst.Contains(netip.MustParsePrefix(protocol.IPv4).Addr().Next()) ||
		dst.Contains(netip.MustParsePrefix(protocol.IPv6).Addr().Next())
}

func checkTunnelAddresses(addrs []net.Addr, ipv6 bool) error {
	for _, addr := range addrs {
		local, err := netip.ParsePrefix(addr.String())
		if err != nil {
			continue
		}
		if local.Overlaps(netip.MustParsePrefix(protocol.IPv4)) ||
			(ipv6 && local.Overlaps(netip.MustParsePrefix(protocol.IPv6))) {
			return fmt.Errorf("local network %s overlaps the HacBox TUN address. Disconnect the conflicting interface before enabling TUN", local.Masked())
		}
	}
	return nil
}

// An existing longer prefix still wins naturally. Never shadow an existing
// non-default route with a new, narrower split route. On an exact conflict
// preserve the owner and fail in strict mode. Scoped routes are independent.
func planRoutes(request []netip.Prefix, messages []route.Message, index int, strict bool) ([]netip.Prefix, error) {
	var ipv6 bool
	for _, dst := range request {
		if dst.Addr().Is6() {
			ipv6 = true
			break
		}
	}
	owners, err := routeOwners(messages, index, ipv6)
	if err != nil {
		return nil, err
	}
	out := make([]netip.Prefix, 0, len(request))
nextRoute:
	for _, dst := range request {
		for bits := dst.Bits(); bits > 0; bits-- {
			prefix := netip.PrefixFrom(dst.Addr(), bits).Masked()
			if owner, exists := owners[prefix]; exists {
				if owner.Index != index && strict {
					return nil, routeConflict(prefix)
				}
				continue nextRoute
			}
		}
		out = append(out, dst)
	}
	return out, nil
}

func destinationPrefix(msg *route.RouteMessage) (netip.Prefix, bool) {
	if len(msg.Addrs) <= unix.RTAX_DST {
		return netip.Prefix{}, false
	}
	var addr netip.Addr
	switch dst := msg.Addrs[unix.RTAX_DST].(type) {
	case *route.Inet4Addr:
		addr = netip.AddrFrom4(dst.IP)
	case *route.Inet6Addr:
		addr = netip.AddrFrom16(dst.IP)
	default:
		return netip.Prefix{}, false
	}
	if msg.Flags&unix.RTF_HOST != 0 {
		return netip.PrefixFrom(addr, addr.BitLen()), true
	}
	if len(msg.Addrs) <= unix.RTAX_NETMASK {
		return netip.Prefix{}, false
	}
	var mask net.IPMask
	switch m := msg.Addrs[unix.RTAX_NETMASK].(type) {
	case *route.Inet4Addr:
		mask = m.IP[:]
	case *route.Inet6Addr:
		mask = m.IP[:]
	default:
		return netip.Prefix{}, false
	}
	bits, width := mask.Size()
	return netip.PrefixFrom(addr, bits).Masked(), width == addr.BitLen()
}

// Apply the same DNS conflict rules at activation and on each health check.
func routeOwners(messages []route.Message, index int, ipv6 bool) (map[netip.Prefix]*route.RouteMessage, error) {
	owners := make(map[netip.Prefix]*route.RouteMessage)
	for _, raw := range messages {
		msg, ok := raw.(*route.RouteMessage)
		if !ok || msg.Index <= 0 || msg.Flags&unix.RTF_UP == 0 || msg.Flags&unix.RTF_IFSCOPE != 0 {
			continue
		}
		dst, ok := destinationPrefix(msg)
		if !ok || dst.Bits() == 0 || (!ipv6 && dst.Addr().Is6()) {
			continue
		}
		if msg.Index != index && isTunnelDNSRoute(dst) {
			return nil, routeConflict(dst)
		}
		owners[dst] = msg
	}
	return owners, nil
}

func checkOwnedRoutes(installed []netip.Prefix, messages []route.Message, index int, ipv6 bool) error {
	current, err := routeOwners(messages, index, ipv6)
	if err != nil {
		return err
	}
	for _, dst := range installed {
		if msg := current[dst]; msg == nil || msg.Index != index || msg.Flags&(unix.RTF_REJECT|unix.RTF_BLACKHOLE) != 0 {
			return fmt.Errorf("HacBox TUN route %s disappeared or changed interface", dst)
		}
	}
	return nil
}
