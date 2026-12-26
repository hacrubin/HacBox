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

func TestWindowsPortableToolSyncUsesUserRoamingDirectory(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("Windows profile paths")
	}
	home := t.TempDir()
	roaming := filepath.Join(home, "AppData", "Roaming")
	t.Setenv("USERPROFILE", home)
	t.Setenv("APPDATA", roaming)
	for _, dataDir := range []string{
		filepath.Join(roaming, "HacBoxPortable", "Data"),
		filepath.Join(home, "AppData", "RoamingBackup", "Data"),
		filepath.Join(home, "Portable", "Data"),
	} {
		if got := ResolveUserHome(dataDir); got != home {
			t.Fatalf("unexpected profile for %q", dataDir)
		}
		if err := ApplyLocalToolSync("python_uv", dataDir, true, 2080); err != nil {
			t.Fatal(err)
		}
		if _, err := os.Stat(filepath.Join(roaming, "pip", "pip.ini")); err != nil {
			t.Fatal(err)
		}
		if err := os.Remove(filepath.Join(roaming, "pip", "pip.ini")); err != nil {
			t.Fatal(err)
		}
	}
}

func findCatalogSpec(t *testing.T, id string) bundleSpec {
	t.Helper()
	for _, spec := range catalog {
		if spec.ID == id {
			return spec
		}
	}
	t.Fatalf("bundle %q not found in catalog", id)
	return bundleSpec{}
}

func TestWindowsBundleKeywordBoundariesAndIconPriority(t *testing.T) {
	agSpec := findCatalogSpec(t, "antigravity")
	installed := []model.InstalledAppInfo{
		{
			ID:         `d:\tools\antigravityaccountswitcher\tray\switcher.exe`,
			Name:       "AntigravityAccountSwitcher",
			ExecPath:   `D:\Tools\AntigravityAccountSwitcher\Tray\Switcher.exe`,
			InstallDir: `D:\Tools\AntigravityAccountSwitcher\Tray`,
			IconData:   "data:image/png;base64,WRONG_SWITCHER_ICON",
			Platform:   "windows",
		},
		{
			ID:         `c:\users\alice\appdata\local\programs\antigravity\resources\language_server.exe`,
			Name:       "Language Server",
			ExecPath:   `C:\Users\alice\AppData\Local\Programs\Antigravity\resources\language_server.exe`,
			InstallDir: `C:\Users\alice\AppData\Local\Programs\Antigravity\resources`,
			IconData:   "data:image/png;base64,HELPER_ICON",
			Platform:   "windows",
		},
		{
			ID:         `c:\users\alice\appdata\local\programs\antigravity\antigravity.exe`,
			Name:       "Antigravity 2.43.1",
			ExecPath:   `C:\Users\alice\AppData\Local\Programs\Antigravity\Antigravity.exe`,
			InstallDir: `C:\Users\alice\AppData\Local\Programs\Antigravity`,
			IconData:   "data:image/png;base64,REAL_AG_ICON",
			Platform:   "windows",
		},
	}

	paths, _, icon := detectBundleForOS("windows", agSpec, "", installed)
	if icon != "data:image/png;base64,REAL_AG_ICON" {
		t.Fatalf("expected primary executable icon, got %q", icon)
	}
	for _, p := range paths {
		if p == `D:\Tools\AntigravityAccountSwitcher\Tray` {
			t.Fatalf("unrelated helper directory must not match antigravity bundle: %v", paths)
		}
	}
	if len(paths) != 1 || paths[0] != filepath.Clean(`C:\Users\alice\AppData\Local\Programs\Antigravity`) {
		t.Fatalf("unexpected antigravity detected paths: %v", paths)
	}

	// Dir-only entry without ExecPath still matches via trailing-separator path boundary.
	dirOnlyPaths, _, _ := detectBundleForOS("windows", agSpec, "", []model.InstalledAppInfo{
		{
			ID:         "ag-dir-only",
			Name:       "Antigravity",
			InstallDir: `C:\Users\alice\AppData\Local\Programs\Antigravity`,
			Platform:   "windows",
		},
	})
	if len(dirOnlyPaths) != 1 {
		t.Fatalf("expected dir-only Antigravity install to match, got %v", dirOnlyPaths)
	}

	// Similar third-party companion apps must not hijack Windsurf / Telegram / Codex bundles.
	for _, tc := range []struct {
		id  string
		app model.InstalledAppInfo
	}{
		{
			id: "windsurf",
			app: model.InstalledAppInfo{
				Name:       "WindsurfHelper",
				ExecPath:   `D:\Tools\WindsurfHelper\WindsurfHelper.exe`,
				InstallDir: `D:\Tools\WindsurfHelper`,
				IconData:   "wrong",
			},
		},
		{
			id: "telegram",
			app: model.InstalledAppInfo{
				Name:       "TelegramBotManager",
				ExecPath:   `D:\Tools\TelegramBotManager\Bot.exe`,
				InstallDir: `D:\Tools\TelegramBotManager`,
				IconData:   "wrong",
			},
		},
		{
			id: "codex_claude",
			app: model.InstalledAppInfo{
				Name:       "ClaudeAccountSwitcher",
				ExecPath:   `D:\Tools\ClaudeAccountSwitcher\Tray.exe`,
				InstallDir: `D:\Tools\ClaudeAccountSwitcher`,
				IconData:   "wrong",
			},
		},
	} {
		spec := findCatalogSpec(t, tc.id)
		gotPaths, _, gotIcon := detectBundleForOS("windows", spec, "", []model.InstalledAppInfo{tc.app})
		if len(gotPaths) != 0 || gotIcon != "" {
			t.Fatalf("bundle %s falsely matched %q: paths=%v icon=%q", tc.id, tc.app.Name, gotPaths, gotIcon)
		}
	}
}

func TestExecutableKeywordsDoNotClaimOtherApps(t *testing.T) {
	for _, tc := range []struct{ bundle, file string }{
		{"vscode", "OpenCode.exe"},
		{"vscode", "MyCloud-Code.exe"},
		{"antigravity", "MyAntigravity.exe"},
		{"cursor", "RemoteCursor.exe"},
		{"telegram", "OtherTelegram.exe"},
		{"windsurf", "MyWindsurf.exe"},
		{"trae", "NotTrae.exe"},
		{"codex_claude", "OtherClaude.exe"},
	} {
		spec := findCatalogSpec(t, tc.bundle)
		app := model.InstalledAppInfo{
			Name: spec.Name, ExecPath: "D:/Tools/Other/" + tc.file, InstallDir: "D:/Tools/Other", IconData: "wrong",
		}
		paths, _, icon := detectBundleForOS("windows", spec, "", []model.InstalledAppInfo{app})
		if len(paths) != 0 || icon != "" {
			t.Errorf("%s claimed %s: %v %q", tc.bundle, tc.file, paths, icon)
		}
	}
}

func TestLinuxBundleVersionedDirectories(t *testing.T) {
	for _, tc := range []struct {
		bundle, dir string
		want        bool
	}{
		{"cursor", "Cursor-2.0", true},
		{"vscode", "VSCodeHelper", false},
		{"codex_claude", "OpenCodeLauncher", false},
		{"cursor", "Cursor-v2.1.3", true},
		{"cursor", "cursor", true},
		{"cursor", "cursor-backup", false},
		{"cursor", "cursor-2.0-tools", false},
		{"windsurf", "Windsurf-1.2.3", true},
		{"trae", "Trae-2", true},
		{"antigravity", "AntigravityAccountSwitcher", false},
		{"telegram", "telegram-desktop-5.4", true},
		{"telegram", "telegram-desktop-backup", false},
	} {
		dir := "/opt/" + tc.dir
		app := model.InstalledAppInfo{
			Name: tc.dir, ExecPath: dir + "/app-bin", InstallDir: dir, BundleID: tc.dir + "-local", IconData: "app",
		}
		paths, _, icon := detectBundleForOS("linux", findCatalogSpec(t, tc.bundle), "", []model.InstalledAppInfo{app})
		if (len(paths) == 1) != tc.want || (icon == "app") != tc.want {
			t.Errorf("%s: %s got paths=%v icon=%q", tc.bundle, dir, paths, icon)
		}
	}
}

func TestLinuxFullPathKeywordUsesDirectoryBoundary(t *testing.T) {
	for _, dir := range []string{"/usr/share/code", "/usr/share/code/resources"} {
		if !linuxAppMatchesKeyword(model.InstalledAppInfo{InstallDir: dir}, "/usr/share/code") {
			t.Errorf("missed %s", dir)
		}
	}
	for _, dir := range []string{"/usr/share/codex", "/usr/share/codecs", "/opt/code"} {
		if linuxAppMatchesKeyword(model.InstalledAppInfo{InstallDir: dir}, "/usr/share/code") {
			t.Errorf("unexpected path match for %s", dir)
		}
	}
}

func TestBundlePathPruningFollowsTargetOS(t *testing.T) {
	paths := []string{"C:/Apps/Editor", `c:\APPS\EDITOR\bin`, "C:/Apps/Editor-Preview"}
	got := pruneRedundantSubdirs("windows", paths)
	if len(got) != 2 || got[0] != paths[0] || got[1] != paths[2] {
		t.Fatalf("Windows mixed separators or sibling boundary: %v", got)
	}
	paths = []string{"/opt/Editor", "/opt/editor/bin", "/opt/Editor/bin"}
	got = pruneRedundantSubdirs("linux", paths)
	if len(got) != 2 || got[0] != paths[0] || got[1] != paths[1] {
		t.Fatalf("Linux paths with different case: %v", got)
	}
}
