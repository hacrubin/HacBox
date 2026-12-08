package libcore

import (
	"context"
	"net/netip"
	"slices"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	N "github.com/sagernet/sing/common/network"
)

var droppedTunSubnetUDP atomic.Int64

// DroppedTunSubnetUdpCount returns the number of packets sent to a TUN network address.
func DroppedTunSubnetUdpCount() int64 {
	return droppedTunSubnetUDP.Load()
}

type tunInboundRegistry struct {
	adapter.InboundRegistry
}

func (r tunInboundRegistry) Create(ctx context.Context, router adapter.Router, logger log.ContextLogger,
	tag string, inboundType string, options any,
) (adapter.Inbound, error) {
	if inboundType == C.TypeTun {
		if tun, ok := options.(*option.TunInboundOptions); ok && tun != nil {
			router = &tunSubnetRouter{Router: router, networkAddresses: tunNetworkAddresses(tun)}
		}
	}
	return r.InboundRegistry.Create(ctx, router, logger, tag, inboundType, options)
}

func tunNetworkAddresses(tun *option.TunInboundOptions) []netip.Addr {
	var addresses []netip.Addr
	for _, prefix := range tun.Address {
		// Both addresses of a /31 and the single address of a /32 are usable hosts.
		if !prefix.Addr().Is4() || prefix.Bits() > 30 {
			continue
		}
		base := prefix.Masked().Addr()
		if slices.Contains(tun.DNSAddress, base) || slices.ContainsFunc(tun.Address, func(p netip.Prefix) bool {
			return p.Addr() == base
		}) {
			continue
		}
		addresses = append(addresses, base)
	}
	return addresses
}

type tunSubnetRouter struct {
	adapter.Router
	networkAddresses []netip.Addr
}

func (r *tunSubnetRouter) PreMatch(metadata adapter.InboundContext, firstPacket []byte) adapter.PreMatchResult {
	if metadata.Network == N.NetworkUDP && slices.Contains(r.networkAddresses, metadata.Destination.Addr) {
		droppedTunSubnetUDP.Add(1)
		return adapter.PreMatchResult{Action: adapter.PreMatchDrop}
	}
	return r.Router.PreMatch(metadata, firstPacket)
}
