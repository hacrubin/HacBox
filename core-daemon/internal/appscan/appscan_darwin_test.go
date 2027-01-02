//go:build darwin && cgo

package appscan

import (
	"image"
	"image/png"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestMacOSBundleDiscovery(t *testing.T) {
	root := t.TempDir()
	bundle := filepath.Join(root, "Utilities", "测试 App.app")
	contents := filepath.Join(bundle, "Contents")
	icons := t.TempDir()
	for _, dir := range []string{"MacOS", "Resources"} {
		if err := os.MkdirAll(filepath.Join(contents, dir), 0700); err != nil {
			t.Fatal(err)
		}
	}
	exe := filepath.Join(contents, "MacOS", "App Binary")
	if err := os.WriteFile(exe, []byte("test"), 0700); err != nil {
		t.Fatal(err)
	}
	info := filepath.Join(contents, "Info.plist")
	raw := `<?xml version="1.0" encoding="UTF-8"?>
    <plist version="1.0"><dict>
    <key>CFBundleExecutable</key><string>App Binary</string>
    <key>CFBundleDisplayName</key><string>示例 App</string>
    <key>CFBundleIdentifier</key><string>org.example.TestApp</string>
    <key>CFBundleIconFile</key><string>Icon.png</string>
    </dict></plist>`
	if err := os.WriteFile(info, []byte(raw), 0600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(filepath.Join(contents, "Resources", "Icon.png"))
	if err != nil {
		t.Fatal(err)
	}
	if err := png.Encode(f, image.NewRGBA(image.Rect(0, 0, 128, 128))); err != nil {
		t.Fatal(err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}

	apps := scanBundles([]string{root, root}, "")
	if len(apps) != 1 || apps[0].Name != "示例 App" || apps[0].InstallDir != bundle || apps[0].ExecPath != exe || apps[0].IconData != "" {
		t.Fatal("path-only scan should select exactly the bundle's executable without decoding icons")
	}
	if err := exec.Command("/usr/bin/plutil", "-convert", "binary1", info).Run(); err != nil {
		t.Fatal(err)
	}
	apps = scanBundles([]string{root}, icons)
	if len(apps) != 1 || apps[0].BundleID != "org.example.TestApp" || !strings.HasPrefix(apps[0].IconData, "data:image/png;base64,") {
		t.Fatal("binary plist and cached icon must be readable")
	}
	links := t.TempDir()
	for name, target := range map[string]string{
		"Visible.app": bundle, "Duplicate.app": bundle, "NotAnApp.app": root, "Utilities": filepath.Dir(bundle),
	} {
		if err := os.Symlink(target, filepath.Join(links, name)); err != nil {
			t.Fatal(err)
		}
	}
	canonical, err := filepath.EvalSymlinks(bundle)
	if err != nil {
		t.Fatal(err)
	}
	apps = scanBundles([]string{links}, "")
	if len(apps) != 1 || apps[0].InstallDir != canonical {
		t.Fatalf("expected one canonical app without directory traversal, got %+v", apps)
	}
	for _, leaf := range []string{"", ".", "..", "../Other", "/bin/sh", "sub/name"} {
		if bundleLeaf(leaf) {
			t.Errorf("accepted invalid bundle field %q", leaf)
		}
	}
}

func TestMacOSProcessLookup(t *testing.T) {
	processes, err := ListRunningProcesses("")
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range processes {
		if p.PID == uint32(os.Getpid()) && filepath.IsAbs(p.ExecPath) && p.Name == filepath.Base(p.ExecPath) {
			return
		}
	}
	t.Fatal("test process not found")
}
