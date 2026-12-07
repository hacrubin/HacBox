package rpc

import (
	"testing"
	"time"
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
