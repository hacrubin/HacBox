package userfile

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestLockWaitOnlyRetriesContention(t *testing.T) {
	path := filepath.Join(t.TempDir(), "writer.lock")
	owner, err := Lock(path, true)
	if err != nil {
		t.Fatal(err)
	}
	defer owner.Close()
	const timeout = 30 * time.Millisecond
	start := time.Now()
	other, err := LockWait(path, true, timeout)
	if err == nil {
		other.Close()
		t.Fatal("admitted a second writer")
	}
	if !lockContended(err) || time.Since(start) < timeout {
		t.Fatalf("unexpected contention handling: %v", err)
	}
	for _, err := range []error{os.ErrPermission, os.ErrInvalid, os.ErrNotExist} {
		if lockContended(err) {
			t.Fatalf("retrying non-contention error: %v", err)
		}
	}
}

func TestReplaceWithBriefWindowsReader(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("Windows file sharing")
	}
	path := filepath.Join(t.TempDir(), "state.json")
	if err := Replace(path, []byte("before")); err != nil {
		t.Fatal(err)
	}
	reader, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	closed := make(chan error, 1)
	go func() { time.Sleep(25 * time.Millisecond); closed <- reader.Close() }()
	err = Replace(path, []byte("after"))
	if closeErr := <-closed; closeErr != nil {
		t.Fatal(closeErr)
	}
	if err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(path); err != nil || string(b) != "after" {
		t.Fatalf("unexpected replacement %q: %v", b, err)
	}
}
