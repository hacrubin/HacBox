//go:build !with_gvisor || !with_tailscale

package agentmcp

import (
	"context"
	"net"

	box "github.com/sagernet/sing-box"
)

func (m *Manager) watch(context.Context, *box.Box, Config) func() { return nil }

func CheckTailnet(context.Context, *box.Box, int) Status { return Status{} }

func TailscaleStatus(context.Context, *box.Box) (any, error) { return object{"running": false}, nil }

func TailscalePing(context.Context, *box.Box, string) (any, error) { return nil, unavailable }

func FunnelAllowed(context.Context, *box.Box, int) bool { return false }

func funnelContext(ctx context.Context, _ net.Conn) context.Context { return ctx }
