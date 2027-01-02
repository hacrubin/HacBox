//go:build darwin && cgo

package macproxy

import (
	"os/exec"
	"path/filepath"
	"testing"
)

// Build the native bridge against an isolated preferences session. No
// authorization, locking of the host configuration or OS commit is involved.
func TestMacNativePreferenceStaging(t *testing.T) {
	dir := t.TempDir()
	bin := filepath.Join(dir, "proxy-test")
	cmd := exec.Command("/usr/bin/xcrun", "clang", "testdata/preferences.m", "-o", bin,
		"-framework", "Foundation", "-framework", "SystemConfiguration", "-framework", "Security")
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("compile native proxy test: %v\n%s", err, out)
	}
	if out, err := exec.Command(bin, filepath.Join(dir, "test.plist")).CombinedOutput(); err != nil {
		t.Fatalf("native proxy staging: %v\n%s", err, out)
	}
}

// Always read-only. Exercise the SystemConfiguration/JSON bridge on a real Mac.
func TestMacNativeProxyReads(t *testing.T) {
	if _, err := macReadServices(); err != nil {
		t.Fatal(err)
	}
	if _, err := macReadEffective(); err != nil {
		t.Fatal(err)
	}
}
