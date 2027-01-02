//go:build cgo

package elevate

import (
	"errors"
	"os"
	"sync"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

var macStatus struct {
	sync.Mutex
	value   model.PrivilegeStatus
	expires time.Time
}

func Status(coreExecPath string) model.PrivilegeStatus {
	macStatus.Lock()
	defer macStatus.Unlock()
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" || coreExecPath != macStatus.value.CoreExecutablePath || time.Now().After(macStatus.expires) {
		updateMacStatus(coreExecPath)
	}
	return macStatus.value
}

func RefreshMacOSStatus(coreExecPath string) {
	macStatus.Lock()
	defer macStatus.Unlock()
	updateMacStatus(coreExecPath)
}

func RequestInstallService(coreExecPath, _, _ string) error {
	return changeMacService(coreExecPath, true)
}

func RequestUninstallService(coreExecPath string) error {
	return changeMacService(coreExecPath, false)
}

func changeMacService(coreExecPath string, install bool) error {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return errors.New("The network service is unavailable in an isolated desktop session")
	}
	// Do not hold the status lock while the administrator dialog is open.
	err := mactun.Manage(install)
	RefreshMacOSStatus(coreExecPath)
	if err == nil && install {
		if s := Status(coreExecPath); !s.TunReady {
			return errors.New(s.Message)
		}
	}
	return err
}

func updateMacStatus(coreExecPath string) {
	status := model.PrivilegeStatus{Platform: "darwin", CoreExecutablePath: coreExecPath, IsElevated: IsElevated()}
	switch {
	case os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1":
		status.Message = "The network service is unavailable in an isolated desktop session."
	case status.IsElevated || !mactun.Supported():
		status.Message = "The network service requires the complete HacBox.app running as a regular user."
	default:
		applyMacStatus(&status, mactun.Installed(), mactun.Ping)
	}
	macStatus.value = status
	ttl := 30 * time.Second
	if status.ServiceInstalled && !status.TunReady {
		ttl = 5 * time.Second
	}
	macStatus.expires = time.Now().Add(ttl)
}

func applyMacStatus(status *model.PrivilegeStatus, installed bool, ping func() error) {
	status.TunSupported = true
	status.ServiceInstalled = installed
	status.ServiceRunning = false
	status.TunReady = false
	if !installed {
		status.Message = "Approve the HacBox network service to manage TUN and the local system proxy."
		return
	}
	if err := ping(); err != nil {
		status.Message = "Reauthorize the HacBox network service for TUN and the local system proxy: " + err.Error()
		return
	}
	status.ServiceRunning = true
	status.TunReady = true
	status.Message = ""
}
