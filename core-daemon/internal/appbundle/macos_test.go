package appbundle

import (
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestMacBundleDetection(t *testing.T) {
	apps := []model.InstalledAppInfo{
		{InstallDir: "/Applications/Visual Studio Code.app", BundleID: "org.other.editor", IconData: "wrong"},
		{InstallDir: "/Applications/Visual Studio Code Helper.app", IconData: "prefix"},
		{InstallDir: "/Applications/Visual Studio Code - Insiders.app", IconData: "name"},
		{InstallDir: "/Applications/Insiders.app", BundleID: "com.microsoft.VSCodeInsiders", IconData: "secondary"},
		{ExecPath: "/Users/test/Applications/改名.app/Contents/MacOS/Electron", BundleID: "com.microsoft.vscode", IconData: "primary"},
		{InstallDir: "/Users/test/Applications/改名.app", BundleID: "com.microsoft.VSCode"},
		{InstallDir: "/Applications", BundleID: "com.microsoft.VSCode"},
		{InstallDir: "/Applications/One.app", ExecPath: "/Applications/Other.app/Contents/MacOS/Other", BundleID: "com.microsoft.VSCode"},
		{InstallDir: "/Applications/Other.app", BundleID: "com.microsoft.VSCode", Platform: "linux"},
	}
	paths, _, icon := detectBundleForOS("darwin", findCatalogSpec(t, "vscode"), "", apps)
	want := []string{"/Applications/Visual Studio Code - Insiders.app", "/Applications/Insiders.app", "/Users/test/Applications/改名.app"}
	if !slices.Equal(paths, want) || icon != "primary" {
		t.Fatalf("unexpected VS Code paths or icon %q, %q", paths, icon)
	}
	for _, spec := range catalog {
		preset, ok := macPresets[spec.ID]
		if !ok || len(preset.apps)+len(preset.processes) == 0 {
			t.Errorf("missing macOS preset for %s", spec.ID)
		}
		for _, process := range preset.processes {
			switch strings.ToLower(process) {
			case "electron", "node", "python", "python3", "helper", "java":
				t.Errorf("generic runtime %q in %s", process, spec.ID)
			}
		}
	}
}

func TestMacBundleExpansion(t *testing.T) {
	if runtime.GOOS != "darwin" {
		t.Skip("macOS presets")
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("PATH", t.TempDir())
	data := t.TempDir()
	dir := filepath.Join(home, ".cargo", "bin")
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "cargo"), []byte("stub"), 0700); err != nil {
		t.Fatal(err)
	}
	const chrome = "/Applications/Chrome Test.app"
	installed := []model.InstalledAppInfo{
		{InstallDir: chrome, BundleID: "com.google.Chrome", IconData: "icon"},
		{InstallDir: "/Applications/Other.app", ExecPath: "/Applications/Other.app/Contents/MacOS/Google Chrome"},
	}
	ids := []string{"chrome", "chrome", "git", "unknown"}
	bundles := ListBundles(data, ids, installed)
	for _, b := range bundles {
		if len(b.ProcessHints) == 0 || strings.Contains(strings.Join(b.ProcessHints, ","), ".exe") {
			t.Errorf("invalid macOS hints for %s: %v", b.ID, b.ProcessHints)
		}
		switch b.ID {
		case "chrome":
			if !b.Installed || !b.Enabled || b.IconData != "icon" || !slices.Equal(b.DetectedPaths, []string{chrome}) {
				t.Errorf("bad Chrome preset: %+v", b)
			}
		case "cargo_go":
			if !b.Installed || !b.SupportsSync || b.Enabled {
				t.Errorf("missing CLI installed outside PATH: %+v", b)
			}
		}
	}
	entries := CombineScopeEntries(data, ids, []model.PerAppEntry{{ID: "manual"}}, installed)
	if len(entries) != 2+len(macPresets["git"].processes) || entries[0].ID != "manual" {
		t.Fatalf("unexpected preset expansion: %+v", entries)
	}
	for _, entry := range entries[1:] {
		if !entry.Enabled || (entry.MatchMode != model.MatchModeBundlePrefix || entry.Pattern != chrome) &&
			(entry.MatchMode != model.MatchModeProcessName || !slices.Contains(macPresets["git"].processes, entry.Pattern)) {
			t.Errorf("unexpected entry %+v", entry)
		}
	}
}
