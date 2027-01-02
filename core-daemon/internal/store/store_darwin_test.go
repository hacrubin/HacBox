//go:build darwin

package store

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestMacLegacyProxySettings(t *testing.T) {
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "")
	for _, mode := range []string{"tun", "bridge", "system"} {
		t.Run(mode, func(t *testing.T) {
			dir := t.TempDir()
			original, err := Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			_, err = original.UpdateSettings(func(s *model.AppSettings) {
				s.AutoConnect = true
				s.TunEnabled = mode == "tun"
				s.WinBridgeEnabled = mode == "bridge"
				s.SystemProxyEnabled = mode == "system"
				s.MixedPort = 12080
			})
			if err != nil {
				t.Fatal(err)
			}
			reopened, err := Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			got := reopened.Settings()
			if got.TunEnabled || got.WinBridgeEnabled || got.AutoConnect != (mode == "system") ||
				got.SystemProxyEnabled != (mode == "system") || got.MixedPort != 12080 {
				t.Fatal("unexpected settings after macOS migration")
			}
			called := false
			approved, err := OpenWithNetworkCheck(dir, func(st model.AppSettings) bool {
				called = true
				return st.TunEnabled != st.WinBridgeEnabled
			})
			if err != nil {
				t.Fatal(err)
			}
			got = approved.Settings()
			if called != (mode != "system") || !got.AutoConnect || got.TunEnabled != (mode == "tun") ||
				got.WinBridgeEnabled != (mode == "bridge") || got.MixedPort != 12080 {
				t.Fatal("approved mode must survive a normal macOS restart")
			}
		})
	}
}

func TestMacIsolatedSaveKeepsNormalNetworkPresets(t *testing.T) {
	for _, tun := range []bool{true, false} {
		dir := t.TempDir()
		normal, err := Open(dir)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := normal.UpdateSettings(func(s *model.AppSettings) {
			s.TunEnabled, s.WinBridgeEnabled, s.AutoConnect = tun, !tun, true
			s.StartMinimized = false
		}); err != nil {
			t.Fatal(err)
		}
		t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
		isolated, err := OpenWithNetworkCheck(dir, func(model.AppSettings) bool {
			t.Fatal("isolated session queried host network permissions")
			return true
		})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := isolated.UpdateSettings(func(s *model.AppSettings) { s.StartMinimized = true }); err != nil {
			t.Fatal(err)
		}
		if got := isolated.Settings(); got.TunEnabled || got.WinBridgeEnabled {
			t.Fatal("persisting the preset enabled an unavailable mode in the isolated session")
		}
		t.Setenv("HACBOX_ISOLATED_DESKTOP", "")
		reopened, err := OpenWithNetworkCheck(dir, func(model.AppSettings) bool { return true })
		if err != nil {
			t.Fatal(err)
		}
		got := reopened.Settings()
		if !got.StartMinimized || !got.AutoConnect || got.TunEnabled != tun || got.WinBridgeEnabled == tun {
			t.Fatal("saving an unrelated setting lost the normal network preset")
		}
	}
}
