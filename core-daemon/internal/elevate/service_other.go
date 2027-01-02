//go:build !windows && !linux && (!darwin || !cgo)

package elevate

import (
	"fmt"
	"runtime"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func Status(coreExecPath string) model.PrivilegeStatus {
	return model.PrivilegeStatus{
		Platform:           runtime.GOOS,
		IsElevated:         IsElevated(),
		TunReady:           runtime.GOOS != "darwin" && IsElevated(),
		CoreExecutablePath: coreExecPath,
	}
}

func RequestInstallService(_, _, _ string) error { return fmt.Errorf("unsupported platform") }
func RequestUninstallService(_ string) error     { return fmt.Errorf("unsupported platform") }
