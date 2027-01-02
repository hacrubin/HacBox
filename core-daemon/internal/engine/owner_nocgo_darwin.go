//go:build darwin && !cgo

package engine

import "github.com/sagernet/sing-box/adapter/inbound"

// Cross-compiled cores without libproc retain sing-box's built-in searcher.
func macClientInbound[T any](create inbound.ConstructorFunc[T]) inbound.ConstructorFunc[T] {
	return create
}
