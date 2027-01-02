//go:build !darwin

package engine

import "github.com/sagernet/sing-box/adapter/inbound"

func platformInbounds(registry *inbound.Registry) *inbound.Registry {
	return registry
}
