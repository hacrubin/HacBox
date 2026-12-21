//go:build linux

package elevate

import (
	"context"
	"errors"
	"sync"
	"syscall"
	"time"

	"github.com/godbus/dbus/v5"
)

const (
	logindBusName      = "org.freedesktop.login1"
	logindObjectPath   = dbus.ObjectPath("/org/freedesktop/login1")
	logindManagerIface = "org.freedesktop.login1.Manager"

	linuxPowerQueueCap        = 16
	linuxPowerCloseWaitWindow = 2 * time.Second
	linuxInhibitTimeout       = 2 * time.Second
)

// PowerNotifier subscribes to systemd-logind PrepareForSleep signals on a private
// D-Bus system bus connection and holds a bounded delay sleep inhibitor so HacBox
// can cleanly pause sing-box before the kernel suspends.
type PowerNotifier struct {
	conn      *dbus.Conn
	sigCh     chan *dbus.Signal
	onEvent   func(event string)
	stopCh    chan struct{}
	doneCh    chan struct{}
	closeOnce sync.Once
	closeErr  error

	inhibitMu sync.Mutex
	inhibitFD int
}

// StartPowerNotifier connects to org.freedesktop.login1.Manager.PrepareForSleep.
// Returns (nil, nil) gracefully when system D-Bus or systemd-logind is absent.
func StartPowerNotifier(onEvent func(event string)) (*PowerNotifier, error) {
	if onEvent == nil {
		return nil, errors.New("onEvent callback is required")
	}
	conn, err := dialSystemBusPrivate()
	if err != nil {
		// Graceful no-op in minimal containers or hosts without system D-Bus.
		return nil, nil
	}
	if err := conn.AddMatchSignal(
		dbus.WithMatchSender(logindBusName),
		dbus.WithMatchObjectPath(logindObjectPath),
		dbus.WithMatchInterface(logindManagerIface),
		dbus.WithMatchMember("PrepareForSleep"),
	); err != nil {
		_ = conn.Close()
		return nil, nil
	}

	sigCh := make(chan *dbus.Signal, linuxPowerQueueCap)
	conn.Signal(sigCh)

	n := &PowerNotifier{
		conn:      conn,
		sigCh:     sigCh,
		onEvent:   onEvent,
		stopCh:    make(chan struct{}),
		doneCh:    make(chan struct{}),
		inhibitFD: -1,
	}
	n.acquireSleepInhibitor()
	go n.loop()
	return n, nil
}

func dialSystemBusPrivate() (*dbus.Conn, error) {
	conn, err := dbus.SystemBusPrivate()
	if err != nil {
		return nil, err
	}
	if err := conn.Auth(nil); err != nil {
		_ = conn.Close()
		return nil, err
	}
	if err := conn.Hello(); err != nil {
		_ = conn.Close()
		return nil, err
	}
	return conn, nil
}

func (n *PowerNotifier) acquireSleepInhibitor() {
	if n == nil || n.conn == nil {
		return
	}
	n.inhibitMu.Lock()
	defer n.inhibitMu.Unlock()
	if n.inhibitFD >= 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), linuxInhibitTimeout)
	defer cancel()
	var fd dbus.UnixFD
	call := n.conn.Object(logindBusName, logindObjectPath).CallWithContext(
		ctx,
		logindManagerIface+".Inhibit",
		0,
		"sleep",
		"HacBox",
		"Pause proxy core before system suspend",
		"delay",
	)
	if call.Err != nil {
		return
	}
	if err := call.Store(&fd); err != nil {
		return
	}
	n.inhibitFD = int(fd)
}

func (n *PowerNotifier) releaseSleepInhibitor() {
	if n == nil {
		return
	}
	n.inhibitMu.Lock()
	fd := n.inhibitFD
	n.inhibitFD = -1
	n.inhibitMu.Unlock()
	if fd >= 0 {
		_ = syscall.Close(fd)
	}
}

func mapPrepareForSleepSignal(sig *dbus.Signal) (string, bool) {
	if sig == nil || sig.Name != logindManagerIface+".PrepareForSleep" || len(sig.Body) == 0 {
		return "", false
	}
	enteringSleep, ok := sig.Body[0].(bool)
	if !ok {
		return "", false
	}
	if enteringSleep {
		return "suspend", true
	}
	return "resume", true
}

func (n *PowerNotifier) loop() {
	defer close(n.doneCh)
	defer n.releaseSleepInhibitor()

	for {
		select {
		case <-n.stopCh:
			return
		case sig, ok := <-n.sigCh:
			if !ok {
				return
			}
			ev, valid := mapPrepareForSleepSignal(sig)
			if !valid {
				continue
			}
			if ev == "suspend" {
				// Bound suspend handler wait before releasing the delay inhibitor so logind never stalls.
				done := make(chan struct{})
				go func() {
					defer close(done)
					n.onEvent("suspend")
				}()
				timer := time.NewTimer(linuxInhibitTimeout)
				select {
				case <-done:
				case <-timer.C:
				case <-n.stopCh:
					timer.Stop()
					return
				}
				timer.Stop()
				n.releaseSleepInhibitor()
				continue
			}
			n.onEvent("resume")
			n.acquireSleepInhibitor()
		}
	}
}

func (n *PowerNotifier) Close() error {
	if n == nil {
		return nil
	}
	n.closeOnce.Do(func() {
		close(n.stopCh)
		n.releaseSleepInhibitor()
		if n.conn != nil {
			n.conn.RemoveSignal(n.sigCh)
			_ = n.conn.RemoveMatchSignal(
				dbus.WithMatchSender(logindBusName),
				dbus.WithMatchObjectPath(logindObjectPath),
				dbus.WithMatchInterface(logindManagerIface),
				dbus.WithMatchMember("PrepareForSleep"),
			)
			n.closeErr = n.conn.Close()
		}
		timer := time.NewTimer(linuxPowerCloseWaitWindow)
		defer timer.Stop()
		select {
		case <-n.doneCh:
		case <-timer.C:
		}
	})
	return n.closeErr
}
