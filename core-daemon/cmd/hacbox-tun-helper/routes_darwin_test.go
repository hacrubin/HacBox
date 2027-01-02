//go:build cgo

package main

import (
	"net"
	"net/netip"
	"slices"
	"testing"

	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

func TestRouteFramesOnlyAddToAllocatedUtun(t *testing.T) {
	for _, raw := range []string{"1.0.0.0/8", "128.0.0.0/1", "fd00::/8", "2001:db8::/32"} {
		p := netip.MustParsePrefix(raw)
		msg := addRouteMessage(p, 42, 17)
		wire, err := msg.Marshal()
		if err != nil {
			t.Fatal(err)
		}
		list, err := route.ParseRIB(route.RIBTypeRoute, wire)
		if err != nil || len(list) != 1 {
			t.Fatalf("%s: %v", p, err)
		}
		got := list[0].(*route.RouteMessage)
		dst, ok := destinationPrefix(got)
		if !ok || dst != p || got.Type != unix.RTM_ADD || got.Index != 42 || got.Seq != 17 || got.Addrs[unix.RTAX_IFP].(*route.LinkAddr).Index != 42 {
			t.Fatalf("unexpected route command %+v", got)
		}
	}
}

func TestPreserveExistingRoutes(t *testing.T) {
	request := []netip.Prefix{netip.MustParsePrefix("8.0.0.0/5")}
	for _, tc := range []struct {
		existing                 string
		owner                    int
		flags                    int
		strict, submit, conflict bool
	}{
		{"0.0.0.0/0", 2, 0, true, true, false},
		{"8.0.0.0/5", 42, 0, true, false, false},
		{"8.0.0.0/5", 2, 0, true, false, true},
		{"8.0.0.0/5", 2, 0, false, false, false},
		{"8.0.0.0/5", 2, unix.RTF_IFSCOPE, true, true, false},
		{"8.0.0.0/6", 2, 0, true, true, false},
		{"8.8.8.8/32", 2, unix.RTF_HOST, true, true, false},
		{"8.0.0.0/5", 42, 0, false, false, false},
		{"0.0.0.0/1", 2, 0, false, false, false},
		{"0.0.0.0/1", 2, 0, true, false, true},
		{"172.19.0.2/32", 2, unix.RTF_HOST, false, false, true},
		{"fdfe:dcba:9877::2/128", 2, unix.RTF_HOST, false, true, false},
	} {
		old := addRouteMessage(netip.MustParsePrefix(tc.existing), tc.owner, 1)
		old.Flags |= tc.flags
		before, _ := old.Marshal()
		got, err := planRoutes(request, []route.Message{old}, 42, tc.strict)
		if (err != nil) != tc.conflict || (len(got) > 0) != tc.submit || (tc.submit && !slices.Equal(got, request)) {
			t.Fatalf("%+v: got %v, err=%v", tc, got, err)
		}
		after, _ := old.Marshal()
		if !slices.Equal(before, after) {
			t.Fatalf("altered pre-existing route %s", tc.existing)
		}
	}
}

func TestCheckAllocatedNetworksBeforeCreatingInterface(t *testing.T) {
	for _, tc := range []struct {
		local          string
		ipv6, conflict bool
	}{
		{"192.168.1.12/24", true, false},
		{"172.19.42.1/16", false, true},
		{"172.19.0.2/32", false, true},
		{"fdfe:dcba:9877::4/64", true, true},
		{"fdfe:dcba:9877::4/64", false, false},
	} {
		_, local, err := net.ParseCIDR(tc.local)
		if err != nil {
			t.Fatal(err)
		}
		if err = checkTunnelAddresses([]net.Addr{local}, tc.ipv6); (err != nil) != tc.conflict {
			t.Fatalf("%+v: %v", tc, err)
		}
	}
}

func TestRouteHealthRequiresOriginalOwner(t *testing.T) {
	prefix := netip.MustParsePrefix("32.0.0.0/3")
	owned := []netip.Prefix{prefix}
	correct := addRouteMessage(prefix, 44, 1)
	foreign := addRouteMessage(prefix, 45, 2)
	scoped := addRouteMessage(prefix, 44, 3)
	scoped.Flags |= unix.RTF_IFSCOPE
	moreSpecific := addRouteMessage(netip.MustParsePrefix("32.0.0.0/4"), 44, 4)
	for _, messages := range [][]route.Message{nil, {foreign}, {scoped}, {moreSpecific}, {foreign, moreSpecific}} {
		if err := checkOwnedRoutes(owned, messages, 44, false); err == nil {
			t.Fatalf("accepted missing or replaced route: %v", messages)
		}
	}
	if err := checkOwnedRoutes(owned, []route.Message{correct, moreSpecific}, 44, false); err != nil {
		t.Fatal(err)
	}
}

func TestRuntimeDNSConflict(t *testing.T) {
	for _, tc := range []struct {
		dst            string
		ipv6, conflict bool
	}{
		{"172.19.0.2/32", false, true}, {"172.19.0.0/16", true, true}, {"0.0.0.0/0", false, false},
		{"fdfe:dcba:9877::/64", false, false}, {"fdfe:dcba:9877::/64", true, true},
	} {
		foreign := addRouteMessage(netip.MustParsePrefix(tc.dst), 45, 1)
		if err := checkOwnedRoutes(nil, []route.Message{foreign}, 44, tc.ipv6); (err != nil) != tc.conflict {
			t.Errorf("%+v: %v", tc, err)
		}
		foreign.Flags |= unix.RTF_IFSCOPE
		if err := checkOwnedRoutes(nil, []route.Message{foreign}, 44, tc.ipv6); err != nil {
			t.Error(err)
		}
	}
}
