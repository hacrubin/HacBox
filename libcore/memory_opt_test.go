package libcore

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"runtime"
	"runtime/debug"
	"runtime/metrics"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func TestComputeAdaptiveMemoryLimit(t *testing.T) {
	const MiB = 1024 * 1024
	if got, _ := computeAdaptiveMemoryLimit(goRuntimeMemorySnapshot{}, 0); got != minSoftMemoryLimitBytes {
		t.Fatalf("empty snapshot -> %d, want floor %d", got, minSoftMemoryLimitBytes)
	}
	// Small live heap with realistic sing-box non-heap runtime overhead must stay >= 64 MiB.
	small := goRuntimeMemorySnapshot{
		liveHeapBytes:    4 * MiB,
		nonHeapBytes:     12 * MiB,
		mappedReadyBytes: 16 * MiB,
	}
	if got, _ := computeAdaptiveMemoryLimit(small, 0); got != minSoftMemoryLimitBytes {
		t.Fatalf("small snapshot -> %d, want floor %d", got, minSoftMemoryLimitBytes)
	}
	// Medium live heap + non-heap runtime overhead: 16 nonHeap + 20 live + 24 runway + 16 margin = 76 MiB.
	medium := goRuntimeMemorySnapshot{
		liveHeapBytes:    20 * MiB,
		nonHeapBytes:     16 * MiB,
		mappedReadyBytes: 40 * MiB,
	}
	if got, _ := computeAdaptiveMemoryLimit(medium, 0); got != 76*MiB {
		t.Fatalf("medium snapshot -> %d, want %d", got, 76*MiB)
	}
	// High mappedReady (e.g. unscavenged spans) still guarantees >= mappedReady + 24 MiB.
	highMapped := goRuntimeMemorySnapshot{
		liveHeapBytes:    12 * MiB,
		nonHeapBytes:     12 * MiB,
		mappedReadyBytes: 60 * MiB,
	}
	if got, _ := computeAdaptiveMemoryLimit(highMapped, 0); got != 84*MiB {
		t.Fatalf("highMapped snapshot -> %d, want %d", got, 84*MiB)
	}
	// A single GC CPU limiter event may only bump once across repeated evaluations;
	// a brand-new limiter cycle may bump once more.
	limiterSnap := goRuntimeMemorySnapshot{
		liveHeapBytes:    10 * MiB,
		nonHeapBytes:     10 * MiB,
		mappedReadyBytes: 24 * MiB,
		currentLimit:     64 * MiB,
		totalCycles:      50,
		limiterLastCycle: 48,
	}
	got, handled := computeAdaptiveMemoryLimit(limiterSnap, 0)
	if got != 96*MiB || handled != 48 {
		t.Fatalf("first limiter evaluation -> (%d, handled=%d), want (%d, 48)", got, handled, 96*MiB)
	}
	// Re-evaluating the same historical limiter cycle (e.g. via TrimMemory or repeated heartbeat)
	// must NOT repeatedly ratchet the limit upward (96 -> 128 -> 160 -> ... -> 256 MiB).
	for i := 0; i < 6; i++ {
		repeatSnap := limiterSnap
		repeatSnap.currentLimit = got
		repeatTarget, repeatHandled := computeAdaptiveMemoryLimit(repeatSnap, handled)
		if repeatTarget != minSoftMemoryLimitBytes || repeatHandled != 48 {
			t.Fatalf("repeat #%d with same limiter cycle -> (%d, handled=%d), want (%d, 48)",
				i, repeatTarget, repeatHandled, minSoftMemoryLimitBytes)
		}
	}
	// A genuinely newer limiter cycle (52 > 48) triggers one additional +32 MiB step.
	newLimiterSnap := limiterSnap
	newLimiterSnap.currentLimit = 96 * MiB
	newLimiterSnap.totalCycles = 54
	newLimiterSnap.limiterLastCycle = 52
	got2, handled2 := computeAdaptiveMemoryLimit(newLimiterSnap, handled)
	if got2 != 128*MiB || handled2 != 52 {
		t.Fatalf("new limiter cycle -> (%d, handled=%d), want (%d, 52)", got2, handled2, 128*MiB)
	}
	// Extreme heap clamps at maxSoftMemoryLimitBytes (256 MiB).
	huge := goRuntimeMemorySnapshot{
		liveHeapBytes:    180 * MiB,
		nonHeapBytes:     40 * MiB,
		mappedReadyBytes: 230 * MiB,
	}
	if got, _ := computeAdaptiveMemoryLimit(huge, 0); got != maxSoftMemoryLimitBytes {
		t.Fatalf("huge snapshot -> %d, want ceiling %d", got, maxSoftMemoryLimitBytes)
	}
}

func TestMemoryLimitPreventsBackgroundGCThrashing(t *testing.T) {
	if err := Setup(t.TempDir(), t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer func() {
		coreRunning.Store(false)
		debug.SetMemoryLimit(minSoftMemoryLimitBytes)
		debug.SetGCPercent(mobileGCPercent)
	}()

	type pointerNode struct {
		next [4]*pointerNode
		tag  string
		id   uint64
	}
	// Retain ~18-20 MiB of pointer-rich heap objects (comparable to sing-box rule-sets + gVisor).
	const nodeCount = 240_000
	retained := make([]*pointerNode, nodeCount)
	for i := range retained {
		n := &pointerNode{id: uint64(i), tag: "rule.example.invalid"}
		if i > 0 {
			n.next[0] = retained[i-1]
		}
		retained[i] = n
	}

	// 1. Verify maybeExpandGoMemoryLimit self-heals if GOMEMLIMIT is ever too tight relative to mappedReady.
	coreRunning.Store(true)
	debug.SetMemoryLimit(24 * 1024 * 1024)
	lastMemoryCheckNs.Store(0)
	_ = GetStatsJson()
	healed := readGoRuntimeMemorySnapshot()
	if healed.currentLimit < minSoftMemoryLimitBytes || healed.currentLimit < healed.mappedReadyBytes+mappedReadyHeadroomBytes {
		t.Fatalf("expected GetStatsJson to self-heal GOMEMLIMIT above mappedReady+24MiB: limit=%d mappedReady=%d",
			healed.currentLimit, healed.mappedReadyBytes)
	}

	// 2. Verify routine background GetStatsJson polling + tiny packet allocations do not thrash GC.
	rebalanceGoMemoryLimit()
	runtime.GC()
	time.Sleep(20 * time.Millisecond)

	readAutoGC := func() uint64 {
		s := [1]metrics.Sample{{Name: "/gc/cycles/automatic:gc-cycles"}}
		metrics.Read(s[:])
		return s[0].Value.Uint64()
	}
	before := readAutoGC()
	var sink []byte
	for i := 0; i < 20; i++ {
		_ = GetStatsJson()
		buf := make([]byte, 2048)
		buf[0] = byte(i)
		sink = buf
		time.Sleep(5 * time.Millisecond)
	}
	if delta := readAutoGC() - before; delta > 1 {
		t.Fatalf("background stats polling triggered %d automatic GC cycles for ~45KB allocation, want <= 1", delta)
	}
	runtime.KeepAlive(sink)
	runtime.KeepAlive(retained)
}

func TestScreenOffHeartbeatExpandsLimitAndIgnoresPostStopCalls(t *testing.T) {
	if err := Setup(t.TempDir(), t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer func() {
		coreRunning.Store(false)
		debug.SetMemoryLimit(minSoftMemoryLimitBytes)
		debug.SetGCPercent(mobileGCPercent)
	}()

	// Start running and simulate initial screen-off trim when live heap is tiny (~64 MiB limit).
	coreRunning.Store(true)
	TrimMemory()
	afterTrim := readGoRuntimeMemorySnapshot()
	if afterTrim.currentLimit != minSoftMemoryLimitBytes {
		t.Fatalf("expected initial idle limit=%d after TrimMemory, got %d", minSoftMemoryLimitBytes, afterTrim.currentLimit)
	}

	// Grow long-lived pointer-rich objects past 64 MiB while screen stays off (no GetStatsJson calls).
	type bigNode struct {
		next [4]*bigNode
		pad  [48]byte
	}
	const count = 820_000 // ~65+ MiB of pointer-rich heap objects -> mappedReady > 70 MiB
	retained := make([]*bigNode, count)
	for i := range retained {
		n := &bigNode{}
		if i > 0 {
			n.next[0] = retained[i-1]
		}
		retained[i] = n
	}

	// Simulate one due 60s screen-off heartbeat invoking CheckMemoryPressure without GetStatsJson.
	lastMemoryCheckNs.Store(0)
	CheckMemoryPressure()
	expanded := readGoRuntimeMemorySnapshot()
	if expanded.currentLimit <= minSoftMemoryLimitBytes || expanded.currentLimit < expanded.mappedReadyBytes+mappedReadyHeadroomBytes {
		t.Fatalf("screen-off CheckMemoryPressure did not expand limit above mappedReady+24MiB: limit=%d mappedReady=%d",
			expanded.currentLimit, expanded.mappedReadyBytes)
	}

	runtime.GC()
	time.Sleep(20 * time.Millisecond)
	readAutoGC := func() uint64 {
		s := [1]metrics.Sample{{Name: "/gc/cycles/automatic:gc-cycles"}}
		metrics.Read(s[:])
		return s[0].Value.Uint64()
	}
	before := readAutoGC()
	var sink []byte
	for i := 0; i < 40; i++ {
		buf := make([]byte, 2048)
		buf[0] = byte(i)
		sink = buf
		time.Sleep(3 * time.Millisecond)
	}
	if delta := readAutoGC() - before; delta > 1 {
		t.Fatalf("after screen-off heartbeat expansion, 40 tiny allocations triggered %d auto GC cycles, want <= 1", delta)
	}

	// Simulate Stop() followed by a late screen-off heartbeat: limit must remain at 64 MiB floor.
	coreRunning.Store(false)
	debug.SetMemoryLimit(minSoftMemoryLimitBytes)
	lastMemoryCheckNs.Store(0)
	CheckMemoryPressure()
	afterStop := readGoRuntimeMemorySnapshot()
	if afterStop.currentLimit != minSoftMemoryLimitBytes {
		t.Fatalf("late CheckMemoryPressure after stop mutated limit to %d, want %d", afterStop.currentLimit, minSoftMemoryLimitBytes)
	}
	runtime.KeepAlive(sink)
	runtime.KeepAlive(retained)
}

func TestStopAndRestartDoesNotInheritHistoricalLimiterCycle(t *testing.T) {
	if err := Setup(t.TempDir(), t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer func() {
		coreRunning.Store(false)
		debug.SetMemoryLimit(minSoftMemoryLimitBytes)
		debug.SetGCPercent(mobileGCPercent)
	}()

	// Simulate a previous run where a limiter event was observed at cycle 100, then stopped.
	prevHandled := lastHandledLimiterCycle.Load()
	defer lastHandledLimiterCycle.Store(prevHandled)
	memoryLimitMu.Lock()
	markObservedLimiterCycleLocked(100)
	memoryLimitMu.Unlock()

	if err := stopLocked(true); err != nil {
		t.Fatalf("stopLocked failed: %v", err)
	}
	if got := lastHandledLimiterCycle.Load(); got < 100 {
		t.Fatalf("stopLocked reset lastHandledLimiterCycle to %d, want >= 100", got)
	}

	// Verify Setup() also preserves monotonic handled limiter tracking instead of zeroing it.
	if err := Setup(t.TempDir(), t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	if got := lastHandledLimiterCycle.Load(); got < 100 {
		t.Fatalf("Setup reset lastHandledLimiterCycle to %d, want >= 100", got)
	}
}

func TestTrackerLazyAddressesAndCloserRelease(t *testing.T) {
	tr := newTrafficTracker(nil)
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	c := &stubCloser{}
	rc := &stubCloser{}
	meta := adapter.InboundContext{
		Network:     "tcp",
		Source:      M.SocksaddrFrom(netip.MustParseAddr("172.19.0.1"), 54321),
		Destination: M.Socksaddr{Fqdn: "api.example.com", Port: 443},
		Domain:      "api.example.com",
	}
	entry := tr.buildEntry(meta, nil, nil, up, down, c)
	entry.setRemoteCloser(rc)

	// Hot path must avoid eagerly formatting source/destination strings.
	if entry.source != "" || entry.destination != "" {
		t.Fatalf("expected lazy address formatting, got source=%q destination=%q", entry.source, entry.destination)
	}

	var snaps []ConnectionSnapshot
	if err := json.Unmarshal([]byte(tr.ConnectionsJson()), &snaps); err != nil {
		t.Fatalf("ConnectionsJson unmarshal failed: %v", err)
	}
	if len(snaps) != 1 {
		t.Fatalf("len(snaps) = %d, want 1", len(snaps))
	}
	if snaps[0].Source != "172.19.0.1:54321" || snaps[0].Destination != "api.example.com:443" {
		t.Fatalf("unexpected formatted snapshot: %+v", snaps[0])
	}

	tr.removeEntry(entry)
	entry.remoteMu.Lock()
	leftCloser := entry.closer
	leftRemote := entry.remoteCloser
	entry.remoteMu.Unlock()
	if leftCloser != nil || leftRemote != nil {
		t.Fatalf("expected closers to be cleared after removeEntry, got closer=%v remote=%v", leftCloser, leftRemote)
	}
}

func TestTrackerDomainTrafficConservation(t *testing.T) {
	tr := newTrafficTracker(nil)

	// 1. Over 1024 distinct root domains closed in one drain window (proxy + direct, up + down).
	const totalDomains = 1200
	var expectedProxyUp, expectedProxyDown, expectedDirectUp, expectedDirectDown int64
	for i := 0; i < totalDomains; i++ {
		up := new(atomic.Int64)
		down := new(atomic.Int64)
		u := int64(1 + (i % 7))
		d := int64(1)
		if i == totalDomains-1 {
			d = 1024 * 1024
		}
		up.Store(u)
		down.Store(d)
		isDirect := i%3 == 0
		outbound := "proxy"
		if isDirect {
			outbound = "direct"
			expectedDirectUp += u
			expectedDirectDown += d
		} else {
			expectedProxyUp += u
			expectedProxyDown += d
		}
		entry := &trackedConnection{
			id:       fmt.Sprintf("closed-%d", i),
			network:  "tcp",
			domain:   fmt.Sprintf("sub.example%d.invalid", i),
			process:  "app.test",
			outbound: outbound,
			isDirect: isDirect,
			upload:   up,
			download: down,
		}
		tr.addEntry(entry)
		tr.removeEntry(entry)
	}

	// 2. Active (unclosed) connection accumulating traffic across two drain cycles.
	liveUp, liveDown := new(atomic.Int64), new(atomic.Int64)
	liveUp.Store(2048)
	liveDown.Store(4096)
	expectedProxyUp += 2048
	expectedProxyDown += 4096
	liveEntry := &trackedConnection{
		id:       "live-1",
		network:  "tcp",
		domain:   "stream.active.invalid",
		process:  "app.test",
		outbound: "proxy",
		upload:   liveUp,
		download: liveDown,
	}
	tr.addEntry(liveEntry)

	var appDeltas []AppTrafficDelta
	if err := json.Unmarshal([]byte(tr.DrainAppTrafficJson()), &appDeltas); err != nil {
		t.Fatalf("DrainAppTrafficJson failed: %v", err)
	}
	// Simulate additional traffic on the live connection between app drain and domain drain.
	liveUp.Add(512)
	liveDown.Add(1024)

	var domDeltas []DomainTrafficDelta
	if err := json.Unmarshal([]byte(tr.DrainDomainTrafficJson()), &domDeltas); err != nil {
		t.Fatalf("DrainDomainTrafficJson failed: %v", err)
	}

	// Second drain captures the post-app-drain increment on the app side and closes the live entry.
	tr.removeEntry(liveEntry)
	var appDeltas2 []AppTrafficDelta
	if err := json.Unmarshal([]byte(tr.DrainAppTrafficJson()), &appDeltas2); err != nil {
		t.Fatalf("second DrainAppTrafficJson failed: %v", err)
	}
	var domDeltas2 []DomainTrafficDelta
	if err := json.Unmarshal([]byte(tr.DrainDomainTrafficJson()), &domDeltas2); err != nil {
		t.Fatalf("second DrainDomainTrafficJson failed: %v", err)
	}

	expectedProxyUp += 512
	expectedProxyDown += 1024

	var appPU, appPD, appDU, appDD int64
	for _, a := range append(appDeltas, appDeltas2...) {
		appPU += a.ProxyUp
		appPD += a.ProxyDown
		appDU += a.DirectUp
		appDD += a.DirectDown
	}
	var domPU, domPD, domDU, domDD int64
	for _, d := range append(domDeltas, domDeltas2...) {
		domPU += d.ProxyUp
		domPD += d.ProxyDown
		domDU += d.DirectUp
		domDD += d.DirectDown
	}

	if appPU != expectedProxyUp || appPD != expectedProxyDown || appDU != expectedDirectUp || appDD != expectedDirectDown {
		t.Fatalf("app totals mismatch: got (%d,%d,%d,%d), want (%d,%d,%d,%d)",
			appPU, appPD, appDU, appDD, expectedProxyUp, expectedProxyDown, expectedDirectUp, expectedDirectDown)
	}
	if domPU != appPU || domPD != appPD || domDU != appDU || domDD != appDD {
		t.Fatalf("domain/app byte conservation failed: domain=(%d,%d,%d,%d) vs app=(%d,%d,%d,%d)",
			domPU, domPD, domDU, domDD, appPU, appPD, appDU, appDD)
	}
	if len(domDeltas) != totalDomains+1 {
		t.Fatalf("first domain drain count = %d, want %d", len(domDeltas), totalDomains+1)
	}
	if got := tr.DrainDomainTrafficJson(); got != "[]" {
		t.Fatalf("expected empty drain after flush, got %s", got)
	}
}

func TestCheckConfigAvoidsForcedGC(t *testing.T) {
	if err := Setup(t.TempDir(), t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	readForcedGC := func() uint64 {
		samples := []metrics.Sample{{Name: "/gc/cycles/forced:gc-cycles"}}
		metrics.Read(samples)
		return samples[0].Value.Uint64()
	}
	cfg := `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"out"}]}`
	if err := CheckConfig(cfg); err != nil {
		t.Fatalf("warmup CheckConfig failed: %v", err)
	}
	before := readForcedGC()
	for i := 0; i < 20; i++ {
		if err := CheckConfig(cfg); err != nil {
			t.Fatalf("CheckConfig #%d failed: %v", i, err)
		}
	}
	if delta := readForcedGC() - before; delta != 0 {
		t.Fatalf("CheckConfig triggered %d forced GC cycles across 20 calls, want 0", delta)
	}

	// UrlTest should not add an extra forced GC on top of sing-box instance.Start().
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	if _, err := UrlTest(cfg, "out", srv.URL, 3000); err != nil {
		t.Fatalf("warmup UrlTest failed: %v", err)
	}
	beforeUrl := readForcedGC()
	for i := 0; i < 10; i++ {
		if _, err := UrlTest(cfg, "out", srv.URL, 3000); err != nil {
			t.Fatalf("UrlTest #%d failed: %v", i, err)
		}
	}
	if delta := readForcedGC() - beforeUrl; delta > 10 {
		t.Fatalf("UrlTest triggered %d forced GC cycles across 10 calls, want <= 10", delta)
	}
}
