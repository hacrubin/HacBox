//go:build linux

package userfile

import (
	"os"
	"path/filepath"
	"testing"
)

func TestParseOwnerSpec(t *testing.T) {
	uid, gid, ok := ParseOwnerSpec("1000:1001")
	if !ok || uid != 1000 || gid != 1001 {
		t.Fatalf("expected (1000,1001,true), got (%d,%d,%v)", uid, gid, ok)
	}
	if _, _, ok := ParseOwnerSpec("0:0"); ok {
		t.Fatal("root UID 0 must be rejected")
	}
	if _, _, ok := ParseOwnerSpec("not-a-uid"); ok {
		t.Fatal("invalid spec must be rejected")
	}
	if _, _, ok := ParseOwnerSpec(""); ok {
		t.Fatal("empty spec must be rejected")
	}
}

func TestDesktopUserDirsPortable(t *testing.T) {
	t.Setenv("PKEXEC_UID", "")
	t.Setenv("SUDO_UID", "")
	home := t.TempDir()
	t.Setenv("HOME", home)
	got, config := DesktopUserDirs(filepath.Join(t.TempDir(), "portable"))
	if got != home || config != filepath.Join(home, ".config") {
		t.Fatalf("portable data directory changed the user profile: %q, %q", got, config)
	}
}

func TestResolveTargetOwnerPriority(t *testing.T) {
	t.Cleanup(func() { SetTargetOwner(0, 0) })

	SetTargetOwner(0, 0)
	t.Setenv("PKEXEC_UID", "1042")
	t.Setenv("SUDO_UID", "1099")
	t.Setenv("SUDO_GID", "1099")

	uid, _, ok := ResolveTargetOwner("/nonexistent/path")
	if !ok || uid != 1042 {
		t.Fatalf("expected PKEXEC_UID=1042 to win, got uid=%d ok=%v", uid, ok)
	}

	SetTargetOwner(2001, 2002)
	uid, gid, ok := ResolveTargetOwner("/nonexistent/path")
	if !ok || uid != 2001 || gid != 2002 {
		t.Fatalf("expected pinned owner (2001,2002), got (%d,%d,%v)", uid, gid, ok)
	}
}

func TestReplaceWritesAtomically(t *testing.T) {
	dir := t.TempDir()
	dst := filepath.Join(dir, "state.json")
	if err := Replace(dst, []byte(`{"ok":true}`)); err != nil {
		t.Fatalf("Replace failed: %v", err)
	}
	got, err := os.ReadFile(dst)
	if err != nil {
		t.Fatalf("ReadFile failed: %v", err)
	}
	if string(got) != `{"ok":true}` {
		t.Fatalf("unexpected content: %q", string(got))
	}
}
