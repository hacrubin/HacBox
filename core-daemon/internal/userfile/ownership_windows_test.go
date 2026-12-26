//go:build windows

package userfile

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"golang.org/x/sys/windows"
)

func TestTargetUserHomeResolvesInteractiveWindowsSID(t *testing.T) {
	t.Cleanup(func() { SetTargetOwnerFromSpec("") })

	// Reject malformed or path-traversal SIDs.
	SetTargetOwnerFromSpec(`S-1-5-21-1\..\Evil`)
	if got := profileHome(targetSID); got != "" {
		t.Fatalf("expected empty home for invalid SID, got %q", got)
	}

	tok, err := windows.OpenCurrentProcessToken()
	if err != nil {
		t.Fatalf("OpenCurrentProcessToken: %v", err)
	}
	defer tok.Close()
	tu, err := tok.GetTokenUser()
	if err != nil || tu == nil || tu.User.Sid == nil {
		t.Fatalf("GetTokenUser: %v", err)
	}
	SetTargetOwnerFromSpec(tu.User.Sid.String())
	got, roaming := DesktopUserDirs(filepath.Join(t.TempDir(), "AppData", "Roaming", "Portable", "Data"))
	if !strings.EqualFold(roaming, filepath.Join(got, "AppData", "Roaming")) {
		t.Fatal("a nested custom folder must not change the service user's roaming directory")
	}
	want, err := os.UserHomeDir()
	if err != nil {
		t.Fatalf("UserHomeDir: %v", err)
	}
	if !strings.EqualFold(filepath.Clean(got), filepath.Clean(want)) {
		t.Fatalf("TargetUserHome() = %q, want %q", got, want)
	}

	// Legacy Windows services without --user-sid still resolve the exact default
	// <home>\AppData\Roaming\HacBox layout, while ignoring nested portable dirs.
	SetTargetOwnerFromSpec("")
	legacyHome := t.TempDir()
	legacyData := filepath.Join(legacyHome, "AppData", "Roaming", "HacBox")
	if err := os.MkdirAll(legacyData, 0o755); err != nil {
		t.Fatal(err)
	}
	gotLegacy, gotRoaming := DesktopUserDirs(legacyData)
	if !strings.EqualFold(gotLegacy, legacyHome) || !strings.EqualFold(gotRoaming, filepath.Join(legacyHome, "AppData", "Roaming")) {
		t.Fatalf("legacy default dataDir fallback failed: home=%q roaming=%q", gotLegacy, gotRoaming)
	}
}
