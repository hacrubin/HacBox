//go:build !darwin || !cgo

package sysproxy

func EnableForCore(host string, port int, bypass []string, userSID string) error {
	return Enable(host, port, bypass, userSID)
}
