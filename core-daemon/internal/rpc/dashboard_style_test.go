package rpc

import (
	"encoding/json"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func TestSettingsUpdateDashboardStylePersistsAcrossRestart(t *testing.T) {
	dataDir := t.TempDir()
	srv, err := NewServer(dataDir, "", "")
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	defer srv.Shutdown()

	// Seed an unrelated setting so we verify field-scoped projection doesn't clobber it.
	if _, err := srv.store.UpdateSettings(func(st *model.AppSettings) {
		st.ThemeMode = "DARK"
		st.MixedPort = 2099
	}); err != nil {
		t.Fatalf("seed UpdateSettings: %v", err)
	}

	// Default/legacy state omits dashboardStyle cleanly.
	if got := srv.stateSnapshot().Settings.DashboardStyle; got != "" {
		t.Fatalf("expected initial DashboardStyle empty for backward compatibility, got %q", got)
	}

	// Update ONLY dashboardStyle with stale unrelated fields in payload.
	reqRaw, err := json.Marshal(map[string]any{
		"settings": map[string]any{
			"dashboardStyle": "compact",
			"themeMode":      "LIGHT",
			"mixedPort":      7890,
		},
		"fields":          []string{"dashboardStyle"},
		"reloadIfRunning": false,
	})
	if err != nil {
		t.Fatalf("marshal settings/update: %v", err)
	}
	res, err := srv.dispatch("settings/update", reqRaw)
	if err != nil {
		t.Fatalf("settings/update failed: %v", err)
	}
	snap, ok := res.(model.StateSnapshot)
	if !ok {
		t.Fatalf("expected model.StateSnapshot, got %T", res)
	}
	if snap.Settings.DashboardStyle != "compact" {
		t.Fatalf("snapshot DashboardStyle = %q, want %q", snap.Settings.DashboardStyle, "compact")
	}
	if snap.Settings.ThemeMode != "DARK" || snap.Settings.MixedPort != 2099 {
		t.Fatalf("unrelated settings were clobbered: theme=%q port=%d", snap.Settings.ThemeMode, snap.Settings.MixedPort)
	}

	// Verify persistence across store reopen & fresh server restart.
	reopenedStore, err := store.Open(dataDir)
	if err != nil {
		t.Fatalf("store.Open: %v", err)
	}
	if got := reopenedStore.Settings().DashboardStyle; got != "compact" {
		t.Fatalf("reopened store DashboardStyle = %q, want %q", got, "compact")
	}

	srv.Shutdown()
	srv2, err := NewServer(dataDir, "", "")
	if err != nil {
		t.Fatalf("second NewServer: %v", err)
	}
	defer srv2.Shutdown()

	stateRes, err := srv2.dispatch("state/get", nil)
	if err != nil {
		t.Fatalf("state/get after restart: %v", err)
	}
	reloadedSnap := stateRes.(model.StateSnapshot)
	if reloadedSnap.Settings.DashboardStyle != "compact" {
		t.Fatalf("restarted server DashboardStyle = %q, want %q", reloadedSnap.Settings.DashboardStyle, "compact")
	}
}
