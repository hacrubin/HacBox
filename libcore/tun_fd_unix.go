//go:build !windows && !darwin

package libcore

import (
	"fmt"
	"syscall"
	"unsafe"

	"golang.org/x/sys/unix"
)

const ifReqSize = unix.IFNAMSIZ + 64

func dupFd(fd int) (int, error) {
	return syscall.Dup(fd)
}

func getTunnelName(fd int32) (string, error) {
	var ifr [ifReqSize]byte
	_, _, errno := unix.Syscall(
		unix.SYS_IOCTL,
		uintptr(fd),
		uintptr(unix.TUNGETIFF),
		uintptr(unsafe.Pointer(&ifr[0])),
	)
	if errno != 0 {
		return "", fmt.Errorf("failed to query tun name: %w", errno)
	}
	return unix.ByteSliceToString(ifr[:]), nil
}
