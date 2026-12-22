//go:build !linux

package rpc

import "net"

func agentSocket(string, string) (net.Listener, string) { return nil, "" }

func openPlatformUnixListener(_ string, _ bool, _ string) (net.Listener, string, error) {
	return nil, "", nil
}
