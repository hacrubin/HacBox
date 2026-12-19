//go:build !linux

package rpc

import "net"

func openPlatformUnixListener(_ string, _ bool, _ string) (net.Listener, string, error) {
	return nil, "", nil
}
