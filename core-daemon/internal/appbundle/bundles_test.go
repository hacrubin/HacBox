package appbundle

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestIsBroadSystemDirBlocksSharedLinuxDirs(t *testing.T) {
	home := "/home/alice"
	for _, blocked := range []string{
		"/",
		"/usr",
		"/usr/bin",
		"/usr/local/bin",
		"/opt",
		"/snap/bin",
		"/var/lib/flatpak",
		home,
		filepath.Join(home, ".local", "bin"),
		filepath.Join(home, ".config"),
	} {
		if !isBroadSystemDir(blocked, home) {
			t.Fatalf("expected broad dir %q to be blocked", blocked)
		}
	}
	if isBroadSystemDir("/opt/google/chrome", home) {
		t.Fatal("isolated app dir /opt/google/chrome should NOT be blocked")
	}
}

func TestLinuxBundleExpansionAndLocalSync(t *testing.T) {
	if runtime.GOOS != "linux" {
		return
	}
	home := t.TempDir()
	dataDir := filepath.Join(home, ".config", "HacBox")
	if err := os.MkdirAll(dataDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if got := ResolveUserHome(dataDir); got != home {
		t.Fatalf("ResolveUserHome(%q) = %q, want %q", dataDir, got, home)
	}

	chromeDir := filepath.Join(home, "opt", "google", "chrome")
	_ = os.MkdirAll(chromeDir, 0o755)
	installed := []model.InstalledAppInfo{
		{
			ID:         filepath.Join(chromeDir, "chrome"),
			Name:       "Google Chrome",
			ExecPath:   filepath.Join(chromeDir, "chrome"),
			InstallDir: chromeDir,
			BundleID:   "google-chrome",
			Platform:   "linux",
		},
	}
	entries := ExpandBundlesToEntries(dataDir, []string{"chrome"}, installed)
	if len(entries) == 0 {
		t.Fatal("expected chrome bundle entries on Linux")
	}

	// Verify local tool sync (npm_pnpm + python_uv + cargo_go)
	for _, toolID := range []string{"npm_pnpm", "python_uv", "cargo_go"} {
		if err := ApplyLocalToolSync(toolID, dataDir, true, 2080); err != nil {
			t.Fatalf("ApplyLocalToolSync(%s, true): %v", toolID, err)
		}
		active, target := InspectLocalToolSync(toolID, dataDir)
		if !active || target != "http://127.0.0.1:2080" {
			t.Fatalf("InspectLocalToolSync(%s) = (%v, %q), want (true, http://127.0.0.1:2080)", toolID, active, target)
		}
		if err := ApplyLocalToolSync(toolID, dataDir, false, 2080); err != nil {
			t.Fatalf("ApplyLocalToolSync(%s, false): %v", toolID, err)
		}
		active, _ = InspectLocalToolSync(toolID, dataDir)
		if active {
			t.Fatalf("expected %s sync disabled after unset", toolID)
		}
	}
}
