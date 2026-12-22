//go:build !windows

package userfile

import (
	"os"

	"golang.org/x/sys/unix"
)

func lockContended(err error) bool {
	return err == unix.EWOULDBLOCK || err == unix.EAGAIN
}

func lock(f *os.File, exclusive bool) error {
	mode := unix.LOCK_SH
	if exclusive {
		mode = unix.LOCK_EX
	}
	return unix.Flock(int(f.Fd()), mode|unix.LOCK_NB)
}
