package appbundle

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func toolHome(t *testing.T) (string, string) {
	t.Helper()
	home := t.TempDir()
	t.Setenv("HOME", home)
	for _, env := range []string{
		"HACBOX_ISOLATED_DESKTOP", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "GIT_CONFIG_GLOBAL",
		"npm_config_userconfig", "NPM_CONFIG_USERCONFIG", "CARGO_HOME", "PIP_CONFIG_FILE",
	} {
		t.Setenv(env, "")
	}
	return home, t.TempDir()
}

func writeUserConfig(t *testing.T, path, raw string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
		t.Fatal(err)
	}
}

func readUserConfig(t *testing.T, path string) string {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func TestMacToolSyncRoundTrip(t *testing.T) {
	for _, tc := range []struct {
		id, file, raw, want string
	}{
		{"git", ".gitconfig", "[user]\n  name = Test\n[http]\n  proxy = http://user:private@localhost:3128\n[http \"https://example.org\"]\n  proxy = https://custom.invalid\n", "proxy = http://127.0.0.1:2080"},
		{"git", ".config/git/config", "[https]\n  proxy = http://localhost:1080", "proxy = http://127.0.0.1:2080"},
		{"npm_pnpm", ".npmrc", "registry=https://registry.example.org\r\nproxy=http://127.0.0.1:9000\r\nhttps-proxy=http://localhost:8400\r\n", "https-proxy=http://127.0.0.1:2080"},
		{"python_uv", "Library/Application Support/pip/pip.conf", "[global]\nproxy: http://localhost:8080\ntimeout = 3\n[install]\nuser = yes\n", "proxy = http://127.0.0.1:2080"},
		{"python_uv", ".pip/pip.conf", "[global]\nindex-url = https://test.invalid\n", "proxy = http://127.0.0.1:2080"},
		{"python_uv", ".config/pip/pip.conf", "[install]\nuser = yes\n", "proxy = http://127.0.0.1:2080"},
		{"cargo_go", ".cargo/config", "[http] # configuration\nproxy = \"http://localhost:4170\"\n[build]\njobs = 2\n", "proxy = \"http://127.0.0.1:2080\""},
		{"cargo_go", ".cargo/config.toml", "[build]\njobs = 1", "proxy = \"http://127.0.0.1:2080\""},
	} {
		t.Run(tc.file, func(t *testing.T) {
			home, data := toolHome(t)
			path := filepath.Join(home, tc.file)
			writeUserConfig(t, path, tc.raw)
			if active, target := InspectLocalToolSync(tc.id, data); active || target != "" {
				t.Fatal("external proxy reported to the dashboard")
			}
			ResyncActiveLocalTools(data, 2081)
			if err := ApplyLocalToolSync(tc.id, data, false, 0); err != nil || readUserConfig(t, path) != tc.raw {
				t.Fatalf("changed an unmanaged config: %v", err)
			}
			for _, port := range []int{2080, 2080} {
				if err := ApplyLocalToolSync(tc.id, data, true, port); err != nil {
					t.Fatal(err)
				}
				if !strings.Contains(readUserConfig(t, path), tc.want) {
					t.Fatalf("missing expected assignment for %s", tc.id)
				}
				if active, target := InspectLocalToolSync(tc.id, data); !active || target != "http://127.0.0.1:2080" {
					t.Fatalf("sync state = %v, %q", active, target)
				}
			}
			if tc.id == "git" {
				for _, key := range []string{"http.proxy", "https.proxy"} {
					out, err := exec.Command("/usr/bin/git", "config", "--file", path, "--get", key).Output()
					if err != nil || strings.TrimSpace(string(out)) != toolURL(2080) {
						t.Fatalf("Git rejected %s, %v", key, err)
					}
				}
			}
			ResyncActiveLocalTools(data, 2082)
			if active, target := InspectLocalToolSync(tc.id, data); !active || target != "http://127.0.0.1:2082" {
				t.Fatalf("resync state = %v, %q", active, target)
			}
			if err := ApplyLocalToolSync(tc.id, data, false, 0); err != nil {
				t.Fatal(err)
			}
			if readUserConfig(t, path) != tc.raw {
				t.Fatalf("%s not restored byte for byte", tc.file)
			}
			if active, target := InspectLocalToolSync(tc.id, data); active || target != "" {
				t.Fatal("stale active state")
			}
		})
	}
}

func TestMacToolSyncNewConfigs(t *testing.T) {
	home, data := toolHome(t)
	files := map[string]string{"git": ".gitconfig", "npm_pnpm": ".npmrc", "python_uv": ".config/pip/pip.conf", "cargo_go": ".cargo/config.toml"}
	for id, rel := range files {
		if err := ApplyLocalToolSync(id, data, true, 2080); err != nil {
			t.Fatal(err)
		}
		if info, err := os.Stat(filepath.Join(home, rel)); err != nil || info.Mode().Perm() != 0600 {
			t.Fatalf("%s file missing or not private", id)
		}
	}
	ResyncActiveLocalTools(data, 3010)
	for id, rel := range files {
		if active, target := InspectLocalToolSync(id, data); !active || target != toolURL(3010) {
			t.Fatalf("%s port did not follow profile", id)
		}
		if err := ApplyLocalToolSync(id, data, false, 0); err != nil {
			t.Fatal(err)
		}
		if _, err := os.Stat(filepath.Join(home, rel)); !os.IsNotExist(err) {
			t.Fatalf("%s left behind an empty file", id)
		}
	}
}

func TestMacToolSyncMigrationTransfersOnlyOwnedMarkers(t *testing.T) {
	home, src := toolHome(t)
	dst := t.TempDir()
	files := []struct{ id, path, raw string }{
		{"git", ".gitconfig", "[http]\nproxy = http://previous.invalid\n"},
		{"npm_pnpm", ".npmrc", "registry=https://example.org\r\n"},
		{"python_uv", ".config/pip/pip.conf", "[global]\n  proxy = http://previous.invalid\n"},
		{"cargo_go", ".cargo/config.toml", "[http]\ntimeout = 45\n"},
	}
	for _, f := range files {
		writeUserConfig(t, filepath.Join(home, f.path), f.raw)
		if err := ApplyLocalToolSync(f.id, src, true, 2080); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.CopyFS(dst, os.DirFS(src)); err != nil {
		t.Fatal(err)
	}
	if active, _ := InspectLocalToolSync("git", dst); active {
		t.Fatal("a file copy alone acquired the source profile's tools")
	}
	if err := MigrateLocalTools(src, dst); err != nil {
		t.Fatal(err)
	}
	ResyncActiveLocalTools(dst, 3090)
	ResyncActiveLocalTools(src, 4090)
	for _, f := range files {
		if active, _ := InspectLocalToolSync(f.id, src); active {
			t.Fatalf("%s still owned by source", f.id)
		}
		if active, target := InspectLocalToolSync(f.id, dst); !active || target != toolURL(3090) {
			t.Fatalf("%s did not follow destination port: %v %q", f.id, active, target)
		}
		if err := ApplyLocalToolSync(f.id, dst, false, 0); err != nil {
			t.Fatal(err)
		}
		if readUserConfig(t, filepath.Join(home, f.path)) != f.raw {
			t.Fatalf("%s failed to restore original configuration", f.id)
		}
	}
}

func TestMacToolSyncMigrationRollsBackAndRespectsOtherProfiles(t *testing.T) {
	home, src := toolHome(t)
	dst, other := t.TempDir(), t.TempDir()
	for id, profile := range map[string]string{"git": src, "npm_pnpm": other, "cargo_go": src} {
		if err := ApplyLocalToolSync(id, profile, true, 2080); err != nil {
			t.Fatal(err)
		}
	}
	git := filepath.Join(home, ".gitconfig")
	npm := filepath.Join(home, ".npmrc")
	cargo := filepath.Join(home, ".cargo/config.toml")
	beforeGit, beforeNPM := readUserConfig(t, git), readUserConfig(t, npm)
	// Cargo is migrated last. Its failed write must undo the Git change.
	if err := os.Chmod(cargo, 0400); err != nil {
		t.Fatal(err)
	}
	if err := MigrateLocalTools(src, dst); err == nil || readUserConfig(t, git) != beforeGit {
		t.Fatal("failed migration left Git pointing to the destination profile")
	}
	if err := os.Chmod(cargo, 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	if err := MigrateLocalTools(src, dst); err == nil || readUserConfig(t, git) != beforeGit {
		t.Fatal("isolated desktop transferred proxy ownership")
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "")
	if err := MigrateLocalTools(src, dst); err != nil {
		t.Fatal(err)
	}
	if readUserConfig(t, npm) != beforeNPM {
		t.Fatal("migration changed another profile's config")
	}
}

func TestMacToolSyncHonorsOverrides(t *testing.T) {
	home, data := toolHome(t)
	t.Setenv("XDG_DATA_HOME", filepath.Join(home, "data"))
	t.Setenv("CARGO_HOME", filepath.Join(home, "custom-cargo"))
	t.Setenv("GIT_CONFIG_GLOBAL", filepath.Join(home, "custom-git"))
	t.Setenv("NPM_CONFIG_USERCONFIG", filepath.Join(home, "custom-npm"))
	if err := os.MkdirAll(filepath.Join(home, "data", "pip"), 0700); err != nil {
		t.Fatal(err)
	}
	for id, rel := range map[string]string{
		"git": "custom-git", "npm_pnpm": "custom-npm", "python_uv": "data/pip/pip.conf", "cargo_go": "custom-cargo/config.toml",
	} {
		if err := ApplyLocalToolSync(id, data, true, 2100); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(readUserConfig(t, filepath.Join(home, rel)), toolURL(2100)) {
			t.Fatalf("ignored %s override", id)
		}
	}
}

func TestMacToolSyncExternalEditsAndIsolation(t *testing.T) {
	home, data := toolHome(t)
	other := t.TempDir()
	path := filepath.Join(home, ".npmrc")
	writeUserConfig(t, path, "registry=https://example.org\nproxy=http://old.invalid\n")
	if err := ApplyLocalToolSync("npm_pnpm", data, true, 2080); err != nil {
		t.Fatal(err)
	}
	before := readUserConfig(t, path)
	if err := ApplyLocalToolSync("npm_pnpm", other, true, 3000); err == nil {
		t.Fatal("second profile claimed another profile's tool")
	}
	ResyncActiveLocalTools(other, 3000)
	if err := ApplyLocalToolSync("npm_pnpm", other, false, 0); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	ResyncActiveLocalTools(data, 4000)
	for _, enabled := range []bool{false, true} {
		if err := ApplyLocalToolSync("npm_pnpm", data, enabled, 4000); err == nil {
			t.Fatal("accepted writes in an isolated desktop")
		}
	}
	if active, target := InspectLocalToolSync("npm_pnpm", data); active || target != "" {
		t.Fatal("isolated profile returned host tool settings")
	}
	if readUserConfig(t, path) != before {
		t.Fatal("another profile or isolated process modified the config")
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "")
	edited := strings.Replace(before, "https-proxy="+toolURL(2080), "https-proxy=http://127.0.0.1:9999", 1)
	writeUserConfig(t, path, edited+"save-exact=true\n")
	ResyncActiveLocalTools(data, 3010)
	current := readUserConfig(t, path)
	if !strings.Contains(current, "https-proxy=http://127.0.0.1:9999") || !strings.Contains(current, "proxy="+toolURL(3010)) {
		t.Fatal("port update clobbered user edits or skipped an owned field")
	}
	if err := ApplyLocalToolSync("npm_pnpm", data, false, 0); err != nil {
		t.Fatal(err)
	}
	if got := readUserConfig(t, path); got != "https-proxy=http://127.0.0.1:9999\nregistry=https://example.org\nproxy=http://old.invalid\nsave-exact=true\n" {
		t.Fatalf("lost edits after disabling: %q", got)
	}
}

func TestMacToolSyncRejectsUnsafePaths(t *testing.T) {
	home, data := toolHome(t)
	outside := filepath.Join(t.TempDir(), "other")
	writeUserConfig(t, outside, "original")
	if err := os.Symlink(outside, filepath.Join(home, ".npmrc")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Dir(outside), filepath.Join(home, ".cargo")); err != nil {
		t.Fatal(err)
	}
	t.Setenv("GIT_CONFIG_GLOBAL", outside)
	for _, id := range []string{"npm_pnpm", "git", "cargo_go", "unknown"} {
		if err := ApplyLocalToolSync(id, data, true, 2080); err == nil {
			t.Errorf("accepted unsafe configuration for %s", id)
		}
	}
	for _, port := range []int{0, 65536, -1} {
		if err := ApplyLocalToolSync("python_uv", data, true, port); err == nil {
			t.Errorf("accepted invalid port %d", port)
		}
	}
	// An unrelated tool outside HOME must not block moving a supported one.
	if err := ApplyLocalToolSync("python_uv", data, true, 2080); err != nil {
		t.Fatal(err)
	}
	dst := t.TempDir()
	if err := MigrateLocalTools(data, dst); err != nil {
		t.Fatal(err)
	}
	if active, _ := InspectLocalToolSync("python_uv", dst); !active {
		t.Fatal("external configuration blocked migration of pip")
	}
	if readUserConfig(t, outside) != "original" {
		t.Fatal("modified an external file")
	}
}

func TestMacToolSyncProfilesCompeteForSameConfig(t *testing.T) {
	home, first := toolHome(t)
	second := filepath.Join(t.TempDir(), "new", "profile")
	start := make(chan struct{})
	type result struct {
		profile string
		err     error
	}
	results := make(chan result, 2)
	for _, profile := range []string{first, second} {
		go func() {
			<-start
			results <- result{profile, ApplyLocalToolSync("cargo_go", profile, true, 2080)}
		}()
	}
	close(start)
	one, two := <-results, <-results
	if (one.err == nil) == (two.err == nil) {
		t.Fatalf("expected exactly one owner: %v, %v", one.err, two.err)
	}
	owner := one.profile
	if one.err != nil {
		owner = two.profile
	}
	if active, target := InspectLocalToolSync("cargo_go", owner); !active || target != toolURL(2080) {
		t.Fatal("winning profile cannot identify its configuration")
	}
	path := filepath.Join(home, ".cargo", "config.toml")
	writeUserConfig(t, path, readUserConfig(t, path)+"timeout = 45\n")
	if err := ApplyLocalToolSync("cargo_go", owner, false, 0); err != nil {
		t.Fatal(err)
	}
	if got := readUserConfig(t, path); got != "[http]\ntimeout = 45\n" {
		t.Fatalf("lost user setting or its section: %q", got)
	}
}

func TestMacToolSyncPermissionsAndConflict(t *testing.T) {
	home, data := toolHome(t)
	path := filepath.Join(home, ".gitconfig")
	const original = "[http]\nproxy = http://old.invalid\n"
	writeUserConfig(t, path, original)
	if err := os.Chmod(path, 0640); err != nil {
		t.Fatal(err)
	}
	for _, enabled := range []bool{true, false} {
		if err := ApplyLocalToolSync("git", data, enabled, 2080); err != nil {
			t.Fatal(err)
		}
		if info, err := os.Stat(path); err != nil || info.Mode().Perm() != 0640 {
			t.Fatal("changed original file permissions")
		}
	}
	root, err := os.OpenRoot(home)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	writeUserConfig(t, path, original+"timeout = 7\n")
	if err := writeToolConfig(root, ".gitconfig", 0640, []byte(original), []byte("changed"), false); err == nil {
		t.Fatal("published a stale snapshot over a concurrent edit")
	}
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	if err := ApplyLocalToolSync("git", data, true, 2080); err == nil {
		t.Fatal("overwrote a read-only file")
	}
	if readUserConfig(t, path) != original+"timeout = 7\n" {
		t.Fatal("lost concurrent edit")
	}
}

func TestMacToolSyncAmbiguousKeysAreLeftAlone(t *testing.T) {
	home, data := toolHome(t)
	for _, tc := range []struct{ id, path, raw string }{
		{"git", ".gitconfig", "[http]\nproxy = one\nproxy = two\n"},
		{"python_uv", ".config/pip/pip.conf", "[global]\nproxy = http://old.invalid\n    extra\n"},
		{"cargo_go", ".cargo/config.toml", "http.proxy = \"http://other.invalid\"\n"},
		{"cargo_go", ".cargo/config.toml", "http . timeout = 45\n[build]\njobs = 2\n"},
		{"cargo_go", ".cargo/config.toml", "\"http\".timeout = 45\n"},
		{"cargo_go", ".cargo/config.toml", "'http' = { timeout = 45 }\n"},
		{"cargo_go", ".cargo/config.toml", "note = '''\n[http]\n'''\n"},
		{"npm_pnpm", ".npmrc", "proxy=http://old.invalid\nregistry=test\r\n"},
	} {
		path := filepath.Join(home, tc.path)
		writeUserConfig(t, path, tc.raw)
		if err := ApplyLocalToolSync(tc.id, data, true, 2080); err == nil || readUserConfig(t, path) != tc.raw {
			t.Errorf("ambiguous %s config was not protected", tc.id)
		}
	}
}

func TestMacToolSyncIndentedPipOptions(t *testing.T) {
	python, err := exec.LookPath("python3")
	if err != nil {
		t.Skip("requires Python 3")
	}
	for _, tc := range []struct{ name, indent, proxy string }{
		{"insert", "    ", ""},
		{"replace", "\t", "\tproxy: http://old.invalid\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			home, data := toolHome(t)
			path := filepath.Join(home, ".config/pip/pip.conf")
			raw := "[global]\n\n  ; options\n" + tc.proxy + tc.indent + "timeout = 15\n" +
				tc.indent + "index-url = https://packages.example.org/simple\n"
			writeUserConfig(t, path, raw)
			if err := ApplyLocalToolSync("python_uv", data, true, 2080); err != nil {
				t.Fatal(err)
			}
			if err := ApplyLocalToolSync("python_uv", t.TempDir(), true, 4080); err == nil {
				t.Fatal("another profile took over an indented proxy")
			}
			for _, port := range []int{2080, 3080} {
				ResyncActiveLocalTools(data, port)
				if ok, url := InspectLocalToolSync("python_uv", data); !ok || url != toolURL(port) {
					t.Fatalf("unexpected pip proxy: %v %q", ok, url)
				}
				cmd := exec.Command(python, "-I", "-c", `
import configparser, sys
cfg = configparser.RawConfigParser()
cfg.read_file(sys.stdin)
items = dict(cfg["global"])
assert items == {"proxy": sys.argv[1], "timeout": "15",
                 "index-url": "https://packages.example.org/simple"}, items
`, toolURL(port))
				cmd.Stdin = strings.NewReader(readUserConfig(t, path))
				if msg, err := cmd.CombinedOutput(); err != nil {
					t.Fatalf("pip options changed: %v: %s", err, msg)
				}
			}
			if err := ApplyLocalToolSync("python_uv", data, false, 0); err != nil || readUserConfig(t, path) != raw {
				t.Fatalf("failed to restore pip.conf: %v", err)
			}
		})
	}
}
