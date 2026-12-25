//go:build windows

package elevate

import (
	"strings"
	"testing"

	"golang.org/x/sys/windows"
)

func TestUpdaterLeaseSpansParentAndElevatedChild(t *testing.T) {
	dir := t.TempDir()
	parent, err := acquireUpdateLease(dir, false)
	if err != nil {
		t.Fatal(err)
	}
	child, err := acquireUpdateLease(dir, true)
	_ = windows.CloseHandle(parent)
	if err != nil {
		t.Fatal(err)
	}
	if duplicate, err := acquireUpdateLease(strings.ToUpper(dir), false); err == nil {
		_ = windows.CloseHandle(duplicate)
		t.Error("concurrent install accepted while child is active")
	}
	_ = windows.CloseHandle(child)
	retry, err := acquireUpdateLease(dir, false)
	if err != nil {
		t.Fatal(err)
	}
	_ = windows.CloseHandle(retry)
}
