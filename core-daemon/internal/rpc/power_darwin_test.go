package rpc

import (
	"testing"

	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

func TestDarwinGatewayReadiness(t *testing.T) {
	const use = unix.RTF_UP | unix.RTF_GATEWAY
	v4 := func(index, flags int, mask byte) *route.RouteMessage {
		return &route.RouteMessage{Index: index, Flags: flags,
			Addrs: []route.Addr{unix.RTAX_DST: &route.Inet4Addr{}, unix.RTAX_NETMASK: &route.Inet4Addr{IP: [4]byte{mask}}}}
	}
	v6 := &route.RouteMessage{Index: 2, Flags: use,
		Addrs: []route.Addr{unix.RTAX_DST: &route.Inet6Addr{}, unix.RTAX_NETMASK: &route.Inet6Addr{}}}
	lookup := func(index int, ipv4 bool) string {
		if index == 2 {
			return "en0"
		}
		return ""
	}
	routes := []route.Message{
		&route.InterfaceMessage{}, &route.RouteMessage{Index: 2, Flags: use},
		v4(1, use, 0), v4(2, unix.RTF_GATEWAY, 0), v4(2, unix.RTF_UP, 0),
		v4(2, use, 128), v4(2, use|unix.RTF_IFSCOPE, 0), v4(2, use|unix.RTF_REJECT, 0),
		v4(2, use|unix.RTF_BLACKHOLE, 0), v4(2, use|unix.RTF_HOST, 0), v6,
	}
	res := macDefaultRoutes(routes, lookup)
	if res.HasIPv4DefaultRoute || !res.HasIPv6DefaultRoute || res.readyForRecovery() {
		t.Fatalf("premature recovery or missing IPv6 diagnostic: %+v", res)
	}
	res = macDefaultRoutes(append(routes, v4(2, use, 0)), lookup)
	if !res.readyForRecovery() || res.IPv4Interface != "en0" {
		t.Fatalf("missing default route: %+v", res)
	}
}
