// Package userfile writes desktop data that must survive a change of privileges.
package userfile

import (
	"os"
	"path/filepath"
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
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(f.Name(), path)
	}
	if err != nil {
		_ = os.Remove(f.Name())
	}
	return err
}
