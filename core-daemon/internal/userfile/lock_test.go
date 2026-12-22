package userfile

import (
	"os"
	"path/filepath"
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
