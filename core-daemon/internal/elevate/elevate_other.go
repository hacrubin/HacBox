//go:build !windows && !linux

package elevate

import (
	"fmt"
	"os"
)

func CurrentUserSID() string   { return "" }
func IsElevated() bool         { return os.Geteuid() == 0 }
func IsRunningAsService() bool { return false }

func InstallAndStartServiceDirect(_, _, _, _ string) error { return fmt.Errorf("unsupported platform") }
func UninstallServiceDirect() error                        { return fmt.Errorf("unsupported platform") }
func RunWindowsService(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event string)) error {
	return fmt.Errorf("unsupported platform")
}
func RunWindowsServiceWithPower(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event, source string), _ func(level int, msg string)) error {
	return fmt.Errorf("unsupported platform")
}
