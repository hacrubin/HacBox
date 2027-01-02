//go:build cgo

package elevate

import (
	"errors"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestMacServiceApprovalAndRepair(t *testing.T) {
	for _, tc := range []struct {
		installed, broken, ready bool
	}{
		{false, false, false},
		{true, false, true},
		{true, true, false},
	} {
		s := model.PrivilegeStatus{TunReady: true, ServiceRunning: true, ServiceInstalled: true}
		applyMacStatus(&s, tc.installed, func() error {
			if !tc.installed {
				t.Fatal("probed an uninstalled helper")
			}
			if tc.broken {
				return errors.New("incompatible helper version")
			}
			return nil
		})
		if !s.TunSupported || s.ServiceInstalled != tc.installed || s.TunReady != tc.ready || s.ServiceRunning != tc.ready || (s.Message == "") != tc.ready {
			t.Fatalf("%+v got %+v", tc, s)
		}
	}
}

func TestIsolatedDesktopBlocksAllServiceActions(t *testing.T) {
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	const exe = "/isolated/core"
	macStatus.Lock()
	macStatus.value = model.PrivilegeStatus{ServiceInstalled: true, TunReady: true, TunSupported: true, CoreExecutablePath: exe}
	macStatus.expires = time.Now().Add(time.Hour)
	macStatus.Unlock()
	t.Cleanup(func() {
		macStatus.Lock()
		macStatus.expires = time.Time{}
		macStatus.Unlock()
	})
	if s := Status(exe); s.TunReady || s.TunSupported || s.ServiceInstalled {
		t.Fatalf("cached permission leaked into isolated mode: %+v", s)
	}
	RefreshMacOSStatus(exe)
	if RequestInstallService(exe, "", "") == nil || RequestUninstallService(exe) == nil {
		t.Fatal("isolated service mutation accepted")
	}
}
