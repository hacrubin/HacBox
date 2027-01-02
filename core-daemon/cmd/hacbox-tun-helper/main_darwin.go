//go:build cgo

// launchd supplies the approved user's UID and the exact core cdhash from a
// root-owned job. Only that local core may request a TUN or system proxy lease.
package main

/*
#cgo CFLAGS: -fobjc-arc -fblocks -mmacosx-version-min=13.0
#cgo LDFLAGS: -framework Foundation -framework Security -framework SystemConfiguration
#include <stdint.h>
#include <stdlib.h>
#include <stdbool.h>
bool hb_tun_listen(int version, int release, int max_payload, unsigned int uid, const char *core_hash);
bool hb_console_user(unsigned int uid);
bool hb_network_owns_listener(int pid, uint16_t port);
*/
import "C"

import (
	"fmt"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/macproxy"
)

const proxyDir = "/private/var/db/com.hacrubin.hacbox.network"

var sessions = protocol.Server{Open: openDevice, OwnsListener: ownsListener}

func ownsListener(pid, port int) bool {
	return pid > 0 && port >= 1024 && port <= 65535 &&
		bool(C.hb_network_owns_listener(C.int(pid), C.uint16_t(port)))
}

// The parent is a protected system directory. Never follow a link or use the
// desktop user's writable journal as authority to restore a privileged value.
func prepareProxyDir(dir string, owner uint32) error {
	if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
		return err
	}
	info, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	if !info.IsDir() || info.Mode().Perm() != 0700 || info.Sys().(*syscall.Stat_t).Uid != owner {
		return fmt.Errorf("unsafe network service directory")
	}
	return nil
}

func main() {
	if os.Geteuid() != 0 || os.Getppid() != 1 || len(os.Args) != 3 {
		fmt.Fprintln(os.Stderr, "The HacBox network service requires its registered LaunchDaemon.")
		os.Exit(1)
	}
	uid, err := strconv.ParseUint(os.Args[1], 10, 32)
	if err != nil || uid == 0 || uid == 0xffffffff {
		fmt.Fprintln(os.Stderr, "Invalid network service owner.")
		os.Exit(1)
	}
	hash := C.CString(os.Args[2])
	defer C.free(unsafe.Pointer(hash))
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, os.Interrupt)
	if err := prepareProxyDir(proxyDir, 0); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	sessions.Proxy = macproxy.New(proxyDir)
	if err := sessions.RecoverProxy(true); err != nil {
		fmt.Fprintln(os.Stderr, "Will retry system proxy recovery:", err)
	}
	if !bool(C.hb_tun_listen(protocol.Version, protocol.Release, protocol.MaxPayload, C.uint(uid), hash)) {
		fmt.Fprintln(os.Stderr, "Cannot register the HacBox network XPC listener.")
		os.Exit(1)
	}
	const idle = 90 * time.Second
	check := time.NewTicker(5 * time.Second)
	defer check.Stop()
	for {
		select {
		case <-stop:
		case now := <-check.C:
			if bool(C.hb_console_user(C.uint(uid))) {
				_ = sessions.RecoverProxy(false)
				if sessions.StopIfIdle(now.Add(-idle)) {
					return
				}
				continue
			}
			// Fast user switching may suspend the core without closing XPC.
			// Exit after revoking both leases so old clients see invalidation.
		}
		if err := sessions.Shutdown(); err != nil {
			fmt.Fprintln(os.Stderr, "Network recovery on shutdown:", err)
			os.Exit(1) // launchd retries recovery after an unsuccessful exit.
		}
		return
	}
}

//export hbTunRequest
func hbTunRequest(peer C.uint64_t, pid, op C.int, data unsafe.Pointer, size C.int, out *C.int) *C.char {
	fd, err := sessions.Handle(uint64(peer), int(pid), int(op), C.GoBytes(data, size))
	if err != nil {
		return C.CString(err.Error())
	}
	*out = C.int(fd)
	return nil
}
