package rpc

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestOnlyWinBridgeSettingsChanged(t *testing.T) {
	base := model.DefaultAppSettings()
	base.WinBridgeEnabled = false
	base.WinBridgeEntries = []model.PerAppEntry{{ID: "a", Name: "a.exe", Pattern: "a.exe", MatchMode: "process_name", Enabled: true}}
	base.WinBridgeBundles = []string{"chrome"}

	wbOnly := base
	wbOnly.WinBridgeEnabled = true
	wbOnly.WinBridgeEntries = append(append([]model.PerAppEntry(nil), base.WinBridgeEntries...), model.PerAppEntry{
		ID: "b", Name: "b.exe", Pattern: `C:\b.exe`, MatchMode: "exact_path", Enabled: true,
	})
	wbOnly.WinBridgeBundles = []string{"chrome", "vscode"}
	if !onlyWinBridgeSettingsChanged(base, wbOnly) {
		t.Fatal("expected pure WinBridge change to qualify for hot-sync")
	}

	withTun := wbOnly
	withTun.TunEnabled = true
	if onlyWinBridgeSettingsChanged(base, withTun) {
		t.Fatal("TUN change must not be treated as WinBridge-only")
	}

	withPort := wbOnly
	withPort.MixedPort = base.MixedPort + 1
	if onlyWinBridgeSettingsChanged(base, withPort) {
		t.Fatal("MixedPort change must not be treated as WinBridge-only")
	}

	withTailscale := wbOnly
	withTailscale.Tailscale.Enabled = !base.Tailscale.Enabled
	if onlyWinBridgeSettingsChanged(base, withTailscale) {
		t.Fatal("Tailscale change must not be treated as WinBridge-only")
	}
}
