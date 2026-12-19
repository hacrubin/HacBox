//go:build linux

package elevate

import (
	"sync"
	"time"

	"github.com/godbus/dbus/v5"
)

// SessionEndWatcher listens to systemd-logind PrepareForShutdown signals on a
// private D-Bus system bus connection so HacBox can clean up system proxy and
// flush traffic before poweroff/reboot.
type SessionEndWatcher struct {
	conn      *dbus.Conn
	sigCh     chan *dbus.Signal
	onEnd     func()
	endOnce   sync.Once
	stopCh    chan struct{}
	doneCh    chan struct{}
	closeOnce sync.Once
}

// StartSessionEndWatcher subscribes to org.freedesktop.login1.Manager.PrepareForShutdown.
// Returns (nil, nil) gracefully when system D-Bus or systemd-logind is absent.
func StartSessionEndWatcher(onEnd func()) (*SessionEndWatcher, error) {
	if onEnd == nil {
		return nil, nil
	}
	conn, err := dialSystemBusPrivate()
	if err != nil {
		return nil, nil
	}
	if err := conn.AddMatchSignal(
		dbus.WithMatchSender(logindBusName),
		dbus.WithMatchObjectPath(logindObjectPath),
		dbus.WithMatchInterface(logindManagerIface),
		dbus.WithMatchMember("PrepareForShutdown"),
	); err != nil {
		_ = conn.Close()
		return nil, nil
	}

	sigCh := make(chan *dbus.Signal, 8)
	conn.Signal(sigCh)

	w := &SessionEndWatcher{
		conn:   conn,
		sigCh:  sigCh,
		onEnd:  onEnd,
		stopCh: make(chan struct{}),
		doneCh: make(chan struct{}),
	}
	go w.loop()
	return w, nil
}

func isPrepareForShutdownActive(sig *dbus.Signal) bool {
	if sig == nil || sig.Name != logindManagerIface+".PrepareForShutdown" || len(sig.Body) == 0 {
		return false
	}
	active, ok := sig.Body[0].(bool)
	return ok && active
}

func (w *SessionEndWatcher) loop() {
	defer close(w.doneCh)
	for {
		select {
		case <-w.stopCh:
			return
		case sig, ok := <-w.sigCh:
			if !ok {
				return
			}
			if isPrepareForShutdownActive(sig) {
				w.endOnce.Do(w.onEnd)
				return
			}
		}
	}
}

func (w *SessionEndWatcher) Close() {
	if w == nil {
		return
	}
	w.closeOnce.Do(func() {
		close(w.stopCh)
		if w.conn != nil {
			w.conn.RemoveSignal(w.sigCh)
			_ = w.conn.RemoveMatchSignal(
				dbus.WithMatchSender(logindBusName),
				dbus.WithMatchObjectPath(logindObjectPath),
				dbus.WithMatchInterface(logindManagerIface),
				dbus.WithMatchMember("PrepareForShutdown"),
			)
			_ = w.conn.Close()
		}
		timer := time.NewTimer(2 * time.Second)
		defer timer.Stop()
		select {
		case <-w.doneCh:
		case <-timer.C:
		}
	})
}
