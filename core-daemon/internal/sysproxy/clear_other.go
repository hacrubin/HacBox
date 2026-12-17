//go:build !darwin

package sysproxy

func Clear(userSID string) error { return Disable(userSID) }
