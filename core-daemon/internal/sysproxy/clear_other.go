//go:build !windows && !linux

package sysproxy

func Clear(userSID string) error { return Disable(userSID) }
