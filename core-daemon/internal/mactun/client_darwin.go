//go:build cgo

package mactun

/*
#cgo CFLAGS: -fobjc-arc -fblocks -mmacosx-version-min=13.0
#cgo LDFLAGS: -framework Foundation -framework Security
#include <stdlib.h>
#include <stdbool.h>
char *hb_tun_core_hash(void);
void *hb_tun_connect(void);
bool hb_tun_alive(void *client);
bool hb_tun_current(void *client);
char *hb_tun_call(void *client, int version, int op, const void *data, size_t length, int *fd);
void hb_tun_disconnect(void *client);
*/
import "C"

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/macproxy"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
	"golang.org/x/sys/unix"
)

func coreHash() string {
	hash := C.hb_tun_core_hash()
	if hash == nil {
		return ""
	}
	defer C.free(unsafe.Pointer(hash))
	return C.GoString(hash)
}

var validBundle = sync.OnceValue(func() bool { return coreHash() != "" })

func Supported() bool {
	return os.Getenv("HACBOX_ISOLATED_DESKTOP") != "1" && validBundle()
}

type Client struct {
	mu         sync.Mutex
	conn       unsafe.Pointer
	nextCheck  time.Time
	proxyLease bool
}

func connect() (*Client, error) {
	if !Supported() {
		return nil, errors.New("the network service requires a complete HacBox.app running as a regular user")
	}
	if !serviceFilesReady() {
		return nil, errors.New("missing or unsafe network service files")
	}
	conn := C.hb_tun_connect()
	if conn == nil {
		return nil, errors.New("could not authenticate the bundled network helper")
	}
	return &Client{conn: conn}, nil
}

func (c *Client) call(op int, data []byte) (int, error) {
	if c.conn == nil {
		return -1, errors.New("closed network service connection")
	}
	fd := C.int(-1)
	var out *C.int
	if op == protocol.Prepare {
		out = &fd
	}
	err := C.hb_tun_call(c.conn, protocol.Version, C.int(op), unsafe.Pointer(unsafe.SliceData(data)), C.size_t(len(data)), out)
	if err != nil {
		defer C.free(unsafe.Pointer(err))
		message := C.GoString(err)
		for _, known := range []error{proxyerr.Changed, proxyerr.Deferred, proxyerr.NotApplied} {
			if message == known.Error() {
				return -1, known
			}
		}
		return -1, errors.New(message)
	}
	return int(fd), nil
}

func Ping() error {
	c, err := connect()
	if err != nil {
		return err
	}
	defer C.hb_tun_disconnect(c.conn)
	_, err = c.call(protocol.Ping, nil)
	return err
}

// AcquireProxy uses a dedicated XPC peer so stopping TUN cannot release the
// system proxy. Probe on this same peer before deciding to use the fallback.
func AcquireProxy(port int, bypass []string) (macproxy.Session, error) {
	if !Supported() || !Installed() {
		return nil, nil
	}
	c, err := connect()
	if err != nil {
		return nil, nil
	}
	if _, err = c.call(protocol.Ping, nil); err != nil {
		C.hb_tun_disconnect(c.conn)
		return nil, nil
	}
	if err := c.proxyRequest(protocol.EnableProxy, port, bypass); err != nil {
		_ = c.Close()
		return nil, err
	}
	c.proxyLease = true
	return c, nil
}

func (c *Client) proxyRequest(op int, port int, bypass []string) error {
	cfg := protocol.ProxyConfig{Port: port, Bypass: bypass}
	if err := cfg.Validate(); err != nil {
		return err
	}
	data, err := json.Marshal(cfg)
	if err != nil || len(data) > protocol.MaxPayload {
		return errors.New("invalid system proxy request size")
	}
	_, err = c.call(op, data)
	return err
}

func (c *Client) Alive() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.conn != nil && bool(C.hb_tun_alive(c.conn))
}

func (c *Client) Refresh(port int, bypass []string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.conn == nil || !bool(C.hb_tun_current(c.conn)) {
		return errors.New("HacBox installation changed. Restart HacBox and authorize the network service again")
	}
	return c.proxyRequest(protocol.RefreshProxy, port, bypass)
}

// Prepare returns a descriptor owned by the caller, with no routes or DNS
// interception until the userspace stack has started and calls Activate.
func Prepare(cfg protocol.Config) (*Client, int, error) {
	if err := cfg.Validate(); err != nil {
		return nil, -1, err
	}
	data, err := json.Marshal(cfg)
	if err != nil {
		return nil, -1, err
	}
	c, err := connect()
	if err != nil {
		return nil, -1, err
	}
	fd, err := c.call(protocol.Prepare, data)
	if err != nil {
		C.hb_tun_disconnect(c.conn)
		return nil, -1, err
	}
	if fd < 3 {
		if fd >= 0 {
			_ = unix.Close(fd)
		}
		_ = c.Close()
		return nil, -1, errors.New("invalid TUN descriptor")
	}
	unix.CloseOnExec(fd)
	return c, fd, nil
}

func (c *Client) Activate() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	_, err := c.call(protocol.Activate, nil)
	c.nextCheck = time.Now().Add(30 * time.Second)
	return err
}

func (c *Client) Check() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.conn == nil || !bool(C.hb_tun_alive(c.conn)) {
		return errors.New("network service disconnected")
	}
	if time.Now().Before(c.nextCheck) {
		return nil
	}
	if !bool(C.hb_tun_current(c.conn)) {
		return errors.New("HacBox installation changed. Restart HacBox and authorize the network service again")
	}
	_, err := c.call(protocol.Check, nil)
	c.nextCheck = time.Now().Add(30 * time.Second)
	return err
}

func (c *Client) Close() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.conn == nil {
		return nil
	}
	var err error
	if bool(C.hb_tun_alive(c.conn)) {
		_, err = c.call(protocol.Release, nil)
		if err != nil && c.proxyLease && bool(C.hb_tun_alive(c.conn)) {
			return err // keep the same authenticated peer for the next Release
		}
	}
	C.hb_tun_disconnect(c.conn)
	c.conn = nil
	return err
}
