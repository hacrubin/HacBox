package libcore

import "golang.org/x/sys/unix"

func dupFd(fd int) (int, error) { return unix.Dup(fd) }

func getTunnelName(fd int32) (string, error) {
	// Darwin exposes utun's interface name through its control socket.
	const sysProtoControl = 2
	const utunOptIfName = 2
	return unix.GetsockoptString(int(fd), sysProtoControl, utunOptIfName)
}
