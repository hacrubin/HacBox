//go:build cgo

package sysproxy

import "github.com/hacrubin/hacbox/core-daemon/internal/mactun"

// Only the long-lived core owns the local listener and can hold an XPC lease.
func EnableForCore(host string, port int, bypass []string, _ string) error {
	return enableMacProxy(host, port, bypass, mactun.AcquireProxy)
}
