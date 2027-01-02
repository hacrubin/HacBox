//go:build cgo && !with_gvisor

package engine

import "github.com/sagernet/sing-tun"

type macTunDevice = tun.DarwinTUN
