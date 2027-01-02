//go:build cgo

package elevate

import (
	"sync"
	"testing"
	"time"
)

// These observers are read-only. No sleep, logout, power setting, or network
// change is requested. Closing immediately also covers stop-before-run-loop.
func TestMacNativeWatcherLifecycle(t *testing.T) {
	for _, session := range []bool{false, true} {
		name := "power"
		if session {
			name = "console"
		}
		t.Run(name, func(t *testing.T) {
			w, err := startNativeWatch(session, func(int) {})
			if err != nil {
				t.Skipf("native observer unavailable: %v", err)
			}
			done := make(chan struct{})
			go func() {
				var wg sync.WaitGroup
				for i := 0; i < 4; i++ {
					wg.Go(w.close)
				}
				wg.Wait()
				close(done)
			}()
			select {
			case <-done:
			case <-time.After(3 * time.Second):
				t.Fatal("native run loop did not stop")
			}
		})
	}
}

func TestMacNativeWatcherNilHandlers(t *testing.T) {
	power, err := StartPowerNotifier(nil)
	if power != nil || err != nil {
		t.Fatal("unexpected power subscription")
	}
	if err = power.Close(); err != nil {
		t.Fatal(err)
	}
	session, err := StartSessionEndWatcher(nil)
	if session != nil || err != nil {
		t.Fatal("unexpected console subscription")
	}
	session.Close()
}
