//go:build linux

package rpc

import (
	"net"
	"strings"

	"github.com/sagernet/netlink"
	"golang.org/x/sys/unix"
)

func platformServiceDelegatesSysProxy() bool { return true }
func platformSupportsPowerProxySync() bool   { return true }
func platformSupportsNativeRouteProbe() bool { return true }
func platformRequiresIPv4DefaultRoute() bool { return false }

func isDefaultRouteDst(dst *net.IPNet) (isDefault bool, isIPv6 bool) {
	if dst == nil {
		return true, false
	}
	ones, bits := dst.Mask.Size()
	if ones != 0 {
		return false, bits == 128
	}
	return true, bits == 128
}

func isIgnoredLinuxInterface(name string) bool {
	low := strings.ToLower(strings.TrimSpace(name))
	return low == "" || low == "lo" || low == "hacbox0" || low == "hacboxtun"
}

func probePlatformNetwork() networkReadiness {
	routes, err := netlink.RouteListFiltered(
		netlink.FAMILY_ALL,
		&netlink.Route{Table: unix.RT_TABLE_MAIN},
		netlink.RT_FILTER_TABLE,
	)
	if err != nil {
		return networkReadiness{
			ProbeErr: err.Error(),
		}
	}

	var res networkReadiness
	linkCache := make(map[int]netlink.Link)
	resolveLink := func(idx int) netlink.Link {
		if idx <= 0 {
			return nil
		}
		if l, ok := linkCache[idx]; ok {
			return l
		}
		l, lErr := netlink.LinkByIndex(idx)
		if lErr != nil {
			linkCache[idx] = nil
			return nil
		}
		linkCache[idx] = l
		return l
	}

	for _, route := range routes {
		if route.Type != unix.RTN_UNICAST {
			continue
		}
		isDef, isV6 := isDefaultRouteDst(route.Dst)
		if !isDef {
			continue
		}
		// Infer IPv6 accurately from route.Family, route.Dst, route.Gw, or route.Src.
		if route.Family == unix.AF_INET6 {
			isV6 = true
		} else if route.Dst == nil {
			if route.Gw != nil && route.Gw.To4() == nil {
				isV6 = true
			} else if route.Src != nil && route.Src.IP != nil && route.Src.IP.To4() == nil {
				isV6 = true
			}
		}

		linkIdx := route.LinkIndex
		if linkIdx == 0 && len(route.MultiPath) > 0 {
			for _, nh := range route.MultiPath {
				if nh != nil && nh.Flags&unix.RTNH_F_DEAD == 0 && nh.LinkIndex > 0 {
					linkIdx = nh.LinkIndex
					break
				}
			}
		}
		link := resolveLink(linkIdx)
		if link == nil || link.Attrs() == nil {
			continue
		}
		attrs := link.Attrs()
		if attrs.Flags&net.FlagUp == 0 || attrs.Flags&net.FlagLoopback != 0 {
			continue
		}
		if isIgnoredLinuxInterface(attrs.Name) {
			continue
		}
		if isV6 {
			res.HasIPv6DefaultRoute = true
			if res.IPv6Interface == "" {
				res.IPv6Interface = attrs.Name
			}
		} else {
			res.HasIPv4DefaultRoute = true
			if res.IPv4Interface == "" {
				res.IPv4Interface = attrs.Name
			}
		}
	}
	return res
}
