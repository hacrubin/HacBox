//go:build !windows && !linux && !darwin

package sysproxy

func Clear(userSID string) error { return Disable(userSID) }
