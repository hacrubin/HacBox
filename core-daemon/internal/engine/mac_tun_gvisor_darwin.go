//go:build cgo && with_gvisor

package engine

import "github.com/sagernet/sing-tun"

// The mixed and gVisor stack constructors both require GVisorTun, even
// though the inbound accepts the narrower tun.Tun interface.
type macTunDevice interface {
	tun.DarwinTUN
	tun.GVisorTun
}

var _ tun.GVisorTun = (*leasedTunnel)(nil)
