package rpc

import (
	"net"

	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

func platformSupportsNativeRouteProbe() bool { return true }

// sing-tun's Darwin defaultInterfaceMonitor only uses an IPv4 gateway.
// A scoped IPv6 default or an address on a leftover utun isn't sufficient.
func platformRequiresIPv4DefaultRoute() bool { return true }

func probePlatformNetwork() networkReadiness {
	rib, err := route.FetchRIB(unix.AF_UNSPEC, route.RIBTypeRoute, 0)
	if err != nil {
		return networkReadiness{ProbeErr: err.Error()}
	}
	messages, err := route.ParseRIB(route.RIBTypeRoute, rib)
	if err != nil {
		return networkReadiness{ProbeErr: err.Error()}
	}
	return macDefaultRoutes(messages, func(index int, ipv4 bool) string {
		iface, err := net.InterfaceByIndex(index)
		if err != nil || iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			return ""
		}
		addrs, err := iface.Addrs()
		if err != nil {
			return ""
		}
		for _, addr := range addrs {
			if network, ok := addr.(*net.IPNet); ok && network.IP.IsGlobalUnicast() && (network.IP.To4() != nil) == ipv4 {
				return iface.Name
			}
		}
		return ""
	})
}

func macDefaultRoutes(messages []route.Message, lookup func(index int, ipv4 bool) string) (res networkReadiness) {
	const required = unix.RTF_UP | unix.RTF_GATEWAY
	const forbidden = unix.RTF_HOST | unix.RTF_REJECT | unix.RTF_BLACKHOLE | unix.RTF_IFSCOPE
	for _, msg := range messages {
		r, ok := msg.(*route.RouteMessage)
		if !ok || r.Index <= 0 || r.Flags&required != required || r.Flags&forbidden != 0 || len(r.Addrs) <= unix.RTAX_NETMASK {
			continue
		}
		switch dst := r.Addrs[unix.RTAX_DST].(type) {
		case *route.Inet4Addr:
			mask, ok := r.Addrs[unix.RTAX_NETMASK].(*route.Inet4Addr)
			if ok && dst.IP == [4]byte{} && mask.IP == [4]byte{} && !res.HasIPv4DefaultRoute {
				res.IPv4Interface = lookup(r.Index, true)
				res.HasIPv4DefaultRoute = res.IPv4Interface != ""
			}
		case *route.Inet6Addr:
			mask, ok := r.Addrs[unix.RTAX_NETMASK].(*route.Inet6Addr)
			if ok && dst.IP == [16]byte{} && mask.IP == [16]byte{} && !res.HasIPv6DefaultRoute {
				res.IPv6Interface = lookup(r.Index, false)
				res.HasIPv6DefaultRoute = res.IPv6Interface != ""
			}
		}
	}
	return res
}
