//go:build !with_quic

package outboundgroup

import "context"

func withQUICProbeSession(ctx context.Context) context.Context {
	return ctx
}
