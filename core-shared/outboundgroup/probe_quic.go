//go:build with_quic

package outboundgroup

import (
	"context"

	qtls "github.com/sagernet/sing-quic"
)

func withQUICProbeSession(ctx context.Context) context.Context {
	return qtls.ContextWithKeepSession(ctx)
}
