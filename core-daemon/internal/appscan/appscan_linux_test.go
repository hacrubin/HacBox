//go:build linux

package appscan

import (
	"os"
	"path/filepath"
	"testing"
)

func TestTokenizeDesktopExecAndSharedBinaryExclusion(t *testing.T) {
	dir := t.TempDir()
	// Create a fake isolated app binary and a fake shared interpreter binary.
	appDir := filepath.Join(dir, "opt", "mybrowser")
	binDir := filepath.Join(dir, "usr", "bin")
	if err := os.MkdirAll(appDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(binDir, 0o755); err != nil {
		t.Fatal(err)
	}
	appBin := filepath.Join(appDir, "mybrowser")
	pyBin := filepath.Join(binDir, "python3")
	shBin := filepath.Join(binDir, "bash")
	for _, p := range []string{appBin, pyBin, shBin} {
		if err := os.WriteFile(p, []byte("#!/bin/sh\n"), 0o755); err != nil {
			t.Fatal(err)
		}
	}

	// 1. Valid app wrapped in env KEY=VAL with field codes
	ent := &desktopEntry{
		DesktopID: "mybrowser.desktop",
		Name:      "My Browser",
		Type:      "Application",
		Exec:      `env MOZ_ENABLE_WAYLAND=1 "` + appBin + `" --profile default %U`,
	}
	execPath, installDir, bundleID, ok := resolveDesktopTarget(ent, dir, nil)
	if !ok || execPath != appBin || installDir != appDir || bundleID != "mybrowser" {
		t.Fatalf("unexpected resolve result: ok=%v exec=%q dir=%q bundle=%q", ok, execPath, installDir, bundleID)
	}

	// 2. Shared interpreter (python3 / bash / flatpak / snap / node) MUST be excluded
	for _, blockedExec := range []string{
		pyBin + " /opt/tool/main.py",
		shBin + " -c 'echo hello'",
		"/usr/bin/env node /opt/app/index.js",
		"/usr/bin/flatpak run org.missing.UninstalledApp",
		"/usr/bin/snap run nonexistent-snap",
	} {
		badEnt := &desktopEntry{
			DesktopID: "bad.desktop",
			Name:      "Bad",
			Type:      "Application",
			Exec:      blockedExec,
		}
		if gotPath, _, _, gotOK := resolveDesktopTarget(badEnt, dir, func(string) (string, error) {
			return pyBin, nil
		}); gotOK {
			t.Fatalf("expected shared binary %q to be excluded, but resolved to %q", blockedExec, gotPath)
		}
	}
}

func TestScanDesktopDirsFiltersHiddenAndReadsIcons(t *testing.T) {
	home := t.TempDir()
	appsDir := filepath.Join(home, ".local", "share", "applications")
	appDir := filepath.Join(home, "opt", "demoapp")
	iconDir := filepath.Join(home, "cache-icons")
	if err := os.MkdirAll(appsDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(appDir, 0o755); err != nil {
		t.Fatal(err)
	}
	bin := filepath.Join(appDir, "demoapp")
	iconPng := filepath.Join(appDir, "demo.png")
	_ = os.WriteFile(bin, []byte("elf"), 0o755)
	_ = os.WriteFile(iconPng, []byte("\x89PNG\r\n\x1a\nfake"), 0o644)

	visibleDesktop := "[Desktop Entry]\nType=Application\nName=Demo App\nExec=" + bin + " %u\nIcon=" + iconPng + "\n"
	hiddenDesktop := "[Desktop Entry]\nType=Application\nName=Hidden App\nNoDisplay=true\nExec=" + bin + "\n"
	_ = os.WriteFile(filepath.Join(appsDir, "demo.desktop"), []byte(visibleDesktop), 0o644)
	_ = os.WriteFile(filepath.Join(appsDir, "hidden.desktop"), []byte(hiddenDesktop), 0o644)

	if apps := scanDesktopDirs([]string{appsDir}, home, iconDir, false); len(apps) != 1 || apps[0].IconData != "" {
		t.Fatalf("unexpected path-only scan: %+v", apps)
	}
	if _, err := os.Stat(iconDir); !os.IsNotExist(err) {
		t.Fatalf("path-only scan touched the icon cache: %v", err)
	}
	apps := scanDesktopDirs([]string{appsDir}, home, iconDir, true)
	if len(apps) != 1 {
		t.Fatalf("expected 1 visible app, got %d: %+v", len(apps), apps)
	}
	if apps[0].Name != "Demo App" || apps[0].Platform != "linux" || apps[0].IconData == "" {
		t.Fatalf("unexpected app entry: %+v", apps[0])
	}
}

func TestScanProcRunningProcesses(t *testing.T) {
	root := t.TempDir()
	targetBin := filepath.Join(root, "opt", "chrome", "chrome")
	_ = os.MkdirAll(filepath.Dir(targetBin), 0o755)
	_ = os.WriteFile(targetBin, []byte("elf"), 0o755)

	pidDir := filepath.Join(root, "1234")
	sysPidDir := filepath.Join(root, "1")
	_ = os.MkdirAll(pidDir, 0o755)
	_ = os.MkdirAll(sysPidDir, 0o755)
	if err := os.Symlink(targetBin, filepath.Join(pidDir, "exe")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("/usr/lib/systemd/systemd", filepath.Join(sysPidDir, "exe")); err != nil {
		t.Fatal(err)
	}

	procs, err := scanProcRunningProcesses(root, "")
	if err != nil {
		t.Fatalf("scanProcRunningProcesses failed: %v", err)
	}
	if len(procs) != 1 || procs[0].PID != 1234 || procs[0].ExecPath != targetBin {
		t.Fatalf("unexpected running processes: %+v", procs)
	}
}

func TestScanDesktopDirsKeepsCaseDistinctApps(t *testing.T) {
	home := t.TempDir()
	icons := filepath.Join(home, "icons")
	for _, name := range []string{"Editor", "editor"} {
		bin := filepath.Join(home, name)
		if err := os.WriteFile(bin, []byte("elf"), 0o755); err != nil {
			t.Fatal(err)
		}
		entry := "[Desktop Entry]\nType=Application\nName=" + name + "\nExec=" + bin + "\n"
		if err := os.WriteFile(bin+".desktop", []byte(entry), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	apps := scanDesktopDirs([]string{home}, home, icons, true)
	if len(apps) != 2 || iconCachePath(icons, apps[0].ExecPath) == iconCachePath(icons, apps[1].ExecPath) {
		t.Fatalf("case-distinct Linux applications must keep separate icons: %+v", apps)
	}
}
