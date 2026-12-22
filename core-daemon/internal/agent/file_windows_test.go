//go:build windows

package agent

import (
	"path/filepath"
	"strings"
	"testing"

	"golang.org/x/sys/windows"
)

func TestPrivateFileIncludesLocalSystemACL(t *testing.T) {
	sddl, err := privateSDDL("S-1-5-21-1000-2000-3000-1001", "")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(sddl, "D:P(A;;FA;;;SY)(A;;FA;;;S-1-5-21-1000-2000-3000-1001)") {
		t.Fatalf("unexpected SDDL: %s", sddl)
	}
	// Avoid duplicate SY when already running as LocalSystem.
	sysOnly, err := privateSDDL(localSystemSID, "")
	if err != nil {
		t.Fatal(err)
	}
	if sysOnly != "D:P(A;;FA;;;SY)" {
		t.Fatalf("unexpected SYSTEM SDDL: %s", sysOnly)
	}

	target := filepath.Join(t.TempDir(), "agent-remote-secrets.json")
	if err := Publish(target, "", []byte(`{"ok":true}`)); err != nil {
		t.Fatal(err)
	}
	sd, err := windows.GetNamedSecurityInfo(target, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil || sd == nil {
		t.Fatalf("GetNamedSecurityInfo failed: %v", err)
	}
	text := sd.String()
	if !strings.Contains(text, "(A;;FA;;;SY)") {
		t.Fatalf("expected SYSTEM full-access ACE in DACL, got %s", text)
	}
	got, err := ReadLocal(target)
	if err != nil || string(got) != `{"ok":true}` {
		t.Fatalf("ReadLocal failed: %q %v", string(got), err)
	}
}
