//go:build darwin && cgo

package main

import (
	"archive/zip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func fixturePlan(t *testing.T) updatePlan {
	t.Helper()
	dir := t.TempDir()
	return updatePlan{ParentPID: os.Getppid(), Version: "0.3.3.1-beta.2", Package: filepath.Join(dir, "release.zip"),
		UpdatesDir: dir, DataDir: dir, Args: []string{"--data-dir", dir, "--show"}}
}

func TestUpdatePlanBindsParentAndArgs(t *testing.T) {
	p := fixturePlan(t)
	if err := p.validate(); err != nil {
		t.Fatal(err)
	}
	for _, mutate := range []func(*updatePlan){
		func(p *updatePlan) { p.Args = []string{"--macos-tun-service", "install"} },
		func(p *updatePlan) { p.Args = []string{"--data-dir", "/", "--show"} },
		func(p *updatePlan) { p.ParentPID = 1 },
		func(p *updatePlan) { p.Version = "0.3/../../1" },
		func(p *updatePlan) { p.Package = "/tmp/other.zip" },
		func(p *updatePlan) { p.Package = filepath.Join(p.UpdatesDir, "other.dmg") },
	} {
		bad := p
		mutate(&bad)
		if bad.validate() == nil {
			t.Fatal("accepted invalid plan")
		}
	}
	if trustedApp(t.TempDir(), p.Version, false) {
		t.Fatal("unsigned directory accepted")
	}
}

func TestUpdateArchiveChecks(t *testing.T) {
	for _, tc := range []struct {
		name, path string
		mode       os.FileMode
		ok         bool
	}{
		{"valid", "HacBox.app/Contents/MacOS/HacBox", 0755, true},
		{"outside", "../overwrite", 0644, false},
		{"nested", "HacBox.app/../../overwrite", 0644, false},
		{"absolute", "/HacBox.app/Contents/MacOS/HacBox", 0644, false},
		{"wrong-root", "Other.app/Contents/MacOS/HacBox", 0755, false},
		{"bad-metadata", "HacBox.app/Contents/MacOS/._HacBox", 0644, false},
		{"symlink", "HacBox.app/Contents/link", os.ModeSymlink | 0777, false},
		{"device", "HacBox.app/device", os.ModeDevice | 0644, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := fixturePlan(t)
			out, err := os.Create(p.Package)
			if err != nil {
				t.Fatal(err)
			}
			z := zip.NewWriter(out)
			h := &zip.FileHeader{Name: tc.path}
			h.SetMode(tc.mode)
			f, err := z.CreateHeader(h)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := io.WriteString(f, "fixture"); err != nil {
				t.Fatal(err)
			}
			if tc.ok {
				for _, metadata := range []string{
					"HacBox.app/Contents/MacOS/._HacBox",
					"HacBox.app/Contents/._MacOS",
					"__MACOSX/HacBox.app/Contents/._Info.plist",
				} {
					w, err := z.Create(metadata)
					if err != nil {
						t.Fatal(err)
					}
					if _, err := w.Write([]byte{0, 5, 0x16, 7, 0, 2, 0, 0}); err != nil {
						t.Fatal(err)
					}
				}
			}
			if err := errors.Join(z.Close(), out.Close()); err != nil {
				t.Fatal(err)
			}
			data, err := os.ReadFile(p.Package)
			if err != nil {
				t.Fatal(err)
			}
			digest := sha256.Sum256(data)
			dir := t.TempDir()
			if stageArchive(p.Package, filepath.Join(dir, "bad"), strings.Repeat("0", 64)) == nil {
				t.Fatal("accepted mismatched SHA")
			}
			copyPath := filepath.Join(dir, "copy")
			if err := stageArchive(p.Package, copyPath, hex.EncodeToString(digest[:])); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(p.Package, []byte("replaced"), 0600); err != nil {
				t.Fatal(err)
			}
			err = extractApp(copyPath, dir)
			if (err == nil) != tc.ok {
				t.Fatalf("extract result %v", err)
			}
			if tc.ok {
				for _, extra := range []string{"HacBox.app/Contents/MacOS/._HacBox", "HacBox.app/Contents/._MacOS", "__MACOSX"} {
					if _, err := os.Lstat(filepath.Join(dir, extra)); !os.IsNotExist(err) {
						t.Fatalf("AppleDouble record extracted as a file: %s", extra)
					}
				}
				info, err := os.Stat(filepath.Join(dir, tc.path))
				if err != nil || info.Mode().Perm()&0100 == 0 {
					t.Fatal("lost executable mode")
				}
				if err := extractApp(copyPath, dir); err == nil {
					t.Fatal("duplicate overwrote existing file")
				}
				if validateExecutables(dir, filepath.Join(dir, "HacBox.app")) == nil {
					t.Fatal("accepted invalid Mach-O")
				}
			}
		})
	}
}

func TestUpdateSwapAndRollback(t *testing.T) {
	for _, fail := range []bool{false, true} {
		p := fixturePlan(t)
		root := filepath.Join(p.DataDir, "Applications with spaces")
		app := filepath.Join(root, "HacBox.app")
		staged := filepath.Join(root, "staging", "HacBox.app")
		for path, version := range map[string]string{app: "old", staged: "new"} {
			if err := os.MkdirAll(path, 0700); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(filepath.Join(path, "version"), []byte(version), 0600); err != nil {
				t.Fatal(err)
			}
		}
		version := func(path string) string {
			b, err := os.ReadFile(filepath.Join(path, "version"))
			if err != nil {
				t.Fatal(err)
			}
			return string(b)
		}
		attempts := 0
		preserve, err := p.replace(app, staged, func(path string, args []string, observe time.Duration) error {
			attempts++
			if !slices.Equal(args, p.Args) || path != app {
				t.Fatal("wrong relaunch")
			}
			if attempts == 1 {
				if version(path) != "new" || observe <= 0 {
					t.Fatal("did not test new app")
				}
				if fail {
					return errors.New("simulated start failure")
				}
			} else if version(path) != "old" || observe != 0 {
				t.Fatal("did not relaunch original")
			}
			return nil
		})
		if preserve || (err != nil) != fail || (attempts == 2) != fail || (version(app) == "old") != fail {
			t.Fatalf("wrong swap result %v", err)
		}
		raw, err := os.ReadFile(filepath.Join(p.UpdatesDir, "last-apply-result.json"))
		if err != nil {
			t.Fatal(err)
		}
		var result struct {
			OK, RolledBack       bool
			TargetVersion, Error string
		}
		if err := json.Unmarshal(raw, &result); err != nil || result.OK == fail || result.RolledBack != fail ||
			(result.Error != "") != fail || result.TargetVersion != p.Version {
			t.Fatalf("wrong result %s", raw)
		}
	}
}

// CI runs this against its own architecture's exact distribution ZIP.
// It extracts into a disposable directory and never launches an app.
func TestPackagedMacOSUpdateArchive(t *testing.T) {
	archive := os.Getenv("HACBOX_TEST_MACOS_ZIP")
	if archive == "" {
		t.Skip("set HACBOX_TEST_MACOS_ZIP after packaging")
	}
	dir := t.TempDir()
	if err := extractApp(archive, dir); err != nil {
		t.Fatal(err)
	}
	app := filepath.Join(dir, "HacBox.app")
	if err := validateExecutables(dir, app); err != nil {
		t.Fatal(err)
	}
	version, err := exec.Command("/usr/bin/plutil", "-extract", "HacBoxVersion", "raw", filepath.Join(app, "Contents", "Info.plist")).Output()
	if err != nil || !trustedApp(app, strings.TrimSpace(string(version)), false) || trustedApp(app, "wrong-version", false) {
		t.Fatalf("local package failed the updater's identity or version checks: %v", err)
	}
	// Exercise the helper's own extractor, not just the ditto copy used by
	// the desktop smoke test. The app must retain all sealed resources.
	if log, err := exec.Command("/usr/bin/codesign", "--verify", "--deep", "--strict", "--verbose=2", app).CombinedOutput(); err != nil {
		t.Fatalf("signature after update extraction: %v\n%s", err, log)
	}
}

func TestUpdateRejectsImmediateExit(t *testing.T) {
	for _, code := range []string{"0", "1"} {
		app := filepath.Join(t.TempDir(), "HacBox.app")
		bin := filepath.Join(app, "Contents", "MacOS")
		if err := os.MkdirAll(bin, 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(bin, "HacBox"), []byte("#!/bin/sh\nexit "+code+"\n"), 0700); err != nil {
			t.Fatal(err)
		}
		if err := launch(app, []string{"--show"}, 10*time.Second); err == nil || !strings.Contains(err.Error(), "exited during startup") {
			t.Fatalf("premature exit %s must trigger rollback, got %v", code, err)
		}
	}
}

func TestRollbackPreservesConcurrentReplacement(t *testing.T) {
	p := fixturePlan(t)
	app, staged := filepath.Join(p.DataDir, "app"), filepath.Join(p.DataDir, "staged")
	for _, path := range []string{app, staged} {
		if err := os.Mkdir(path, 0700); err != nil {
			t.Fatal(err)
		}
	}
	old, _ := os.Stat(app)
	var replacement os.FileInfo
	preserve, err := p.replace(app, staged, func(path string, _ []string, _ time.Duration) error {
		if replacement != nil {
			t.Fatal("unexpected relaunch")
		}
		if err := os.Rename(path, path+".other"); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(path, 0700); err != nil {
			t.Fatal(err)
		}
		replacement, _ = os.Stat(path)
		return errors.New("early exit")
	})
	now, _ := os.Stat(app)
	saved, _ := os.Stat(staged)
	if err == nil || !preserve || !os.SameFile(replacement, now) || !os.SameFile(old, saved) {
		t.Fatal("rollback overwrote a concurrent update")
	}
}
