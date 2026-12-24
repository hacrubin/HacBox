// Package userfile writes desktop data that must survive a change of privileges.
package userfile

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"syscall"
	"time"
)

// Replace transfers only the newly created inode, never an existing path
// supplied by the desktop user. Publish it after the write and chown succeed.
func Replace(path string, data []byte) error {
	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, "."+filepath.Base(path)+"-*")
	if err != nil {
		return err
	}
	if _, err = f.Write(data); err == nil {
		err = ChownNewFile(f, dir)
	}
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = PublishTemp(f.Name(), path)
	}
	if err != nil {
		_ = os.Remove(f.Name())
	}
	return err
}

// PublishTemp atomically replaces the destination with a completed sibling file.
// A short-lived Windows reader can deny delete sharing even after the writer
// closed its own handle. Retry only the rename, never unlink the destination.
func PublishTemp(tmp, path string) error {
	err := os.Rename(tmp, path)
	if runtime.GOOS != "windows" {
		return err
	}
	const sharingViolation = syscall.Errno(32)
	for delay := 5 * time.Millisecond; delay <= 80*time.Millisecond; delay *= 2 {
		if !errors.Is(err, os.ErrPermission) && !errors.Is(err, sharingViolation) {
			break
		}
		time.Sleep(delay)
		err = os.Rename(tmp, path)
	}
	return err
}

// Lock files persist, but the OS releases ownership even on abnormal process exit.
func Lock(path string, exclusive bool) (*os.File, error) {
	return LockWait(path, exclusive, 0)
}

// LockWait retries only competing file locks. Open, permission and ownership
// failures are permanent for this attempt and must be reported immediately.
func LockWait(path string, exclusive bool, timeout time.Duration) (*os.File, error) {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if os.IsExist(err) {
		f, err = os.OpenFile(path, os.O_RDWR, 0)
	} else if err == nil {
		err = ChownNewFile(f, filepath.Dir(path))
		if err != nil {
			f.Close()
		}
	}
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(timeout)
	for {
		err = lock(f, exclusive)
		if err == nil {
			return f, nil
		}
		remaining := time.Until(deadline)
		if remaining <= 0 || !lockContended(err) {
			f.Close()
			return nil, err
		}
		time.Sleep(min(10*time.Millisecond, remaining))
	}
}
