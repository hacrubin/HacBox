package rpc

import (
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/sagernet/sing-box/log"
)

func TestPowerResumeGateDebouncesAndAllowsFreshSuspend(t *testing.T) {
	var g powerResumeGate
	t0 := time.Unix(1700000000, 0)

	if !g.tryBeginResume(t0) {
		t.Fatal("first resume should be accepted")
	}
	// Concurrent duplicate resume (e.g., PBT_APMRESUMESUSPEND + Electron resume) must collapse.
	if g.tryBeginResume(t0.Add(200 * time.Millisecond)) {
		t.Fatal("concurrent resume while recovering must be rejected")
	}
	g.finishResume(t0.Add(2 * time.Second))

	// Another resume within cooldown without an intervening suspend is suppressed.
	if g.tryBeginResume(t0.Add(5 * time.Second)) {
		t.Fatal("resume within cooldown without fresh suspend must be rejected")
	}

	// An intervening suspend immediately permits the next resume even inside cooldown.
	g.markSuspended(t0.Add(6 * time.Second))
	if !g.tryBeginResume(t0.Add(7 * time.Second)) {
		t.Fatal("resume after fresh suspend should be accepted")
	}
	g.finishResume(t0.Add(8 * time.Second))

	// After cooldown expires, a wall-clock sleep-gap resume is accepted cleanly.
	if !g.tryBeginResume(t0.Add(8*time.Second + resumeRecoveryMinGap)) {
		t.Fatal("resume after cooldown window should be accepted")
	}
}

func TestShouldTreatAsSleepGap(t *testing.T) {
	if shouldTreatAsSleepGap(-30 * time.Second) {
		t.Fatal("backward NTP jump must not trigger sleep recovery")
	}
	if shouldTreatAsSleepGap(5 * time.Second) {
		t.Fatal("short jitter must not trigger sleep recovery")
	}
	if !shouldTreatAsSleepGap(sleepWallGapThreshold) {
		t.Fatal("gap at threshold should trigger sleep recovery")
	}
	if !shouldTreatAsSleepGap(4 * time.Hour) {
		t.Fatal("multi-hour hibernation should trigger sleep recovery")
	}
}

func TestLogStreamGateConcurrentHandoff(t *testing.T) {
	eng := engine.New(t.TempDir(), t.TempDir())
	var delivered atomic.Int32
	eng.LogHub().SetListener(func(model.CoreLogEntry) {
		delivered.Add(1)
	})

	s := &Server{
		engine:  eng,
		clients: make(map[*clientConn]struct{}),
	}
	a := &clientConn{authed: true}
	b := &clientConn{authed: true}
	s.addClient(a)
	s.addClient(b)

	for i := 0; i < 200; i++ {
		s.setClientLogStream(a, true)
		s.setClientLogStream(b, false)

		var start sync.WaitGroup
		var done sync.WaitGroup
		start.Add(1)
		done.Add(2)
		go func() {
			defer done.Done()
			start.Wait()
			s.setClientLogStream(a, false)
		}()
		go func() {
			defer done.Done()
			start.Wait()
			s.setClientLogStream(b, true)
		}()
		start.Done()
		done.Wait()

		before := delivered.Load()
		eng.LogHub().WriteMessage(log.LevelInfo, "handoff-check")
		if delivered.Load() != before+1 {
			t.Fatalf("iter %d: client B is subscribed, but global log stream gate was disabled", i)
		}
	}

	s.setClientLogStream(b, false)
	before := delivered.Load()
	eng.LogHub().WriteMessage(log.LevelInfo, "idle-check")
	if delivered.Load() != before {
		t.Fatal("expected global log stream gate disabled after all clients unsubscribed")
	}
}
