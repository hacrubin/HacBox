//go:build windows

package libcore

import "errors"

func dupFd(fd int) (int, error) {
	return -1, errors.New("tun fd dup is only supported on Android/Unix")
}

func getTunnelName(fd int32) (string, error) {
	return "tun0", nil
}
