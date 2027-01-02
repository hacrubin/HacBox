package engine

import (
	"github.com/sagernet/sing-box/adapter/inbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/protocol/http"
	"github.com/sagernet/sing-box/protocol/mixed"
	"github.com/sagernet/sing-box/protocol/socks"
)

func platformInbounds(registry *inbound.Registry) *inbound.Registry {
	inbound.Register(registry, C.TypeMixed, macClientInbound(mixed.NewInbound))
	inbound.Register(registry, C.TypeHTTP, macClientInbound(http.NewInbound))
	inbound.Register(registry, C.TypeSOCKS, macClientInbound(socks.NewInbound))
	inbound.Register(registry, C.TypeTun, macClientInbound(newMacTunInbound))
	return registry
}
