package libcore

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"runtime/metrics"
	"sync/atomic"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func TestComputeAdaptiveMemoryLimit(t *testing.T) {
	if got := computeAdaptiveMemoryLimit(0); got != minSoftMemoryLimitBytes {
		t.Fatalf("live=0 -> %d, want %d", got, minSoftMemoryLimitBytes)
	}
	if got := computeAdaptiveMemoryLimit(10 * 1024 * 1024); got != minSoftMemoryLimitBytes {
		t.Fatalf("live=10MiB -> %d, want floor %d", got, minSoftMemoryLimitBytes)
	}
	if got := computeAdaptiveMemoryLimit(18 * 1024 * 1024); got != 36*1024*1024 {
		t.Fatalf("live=18MiB -> %d, want 36MiB", got)
	}
	if got := computeAdaptiveMemoryLimit(40 * 1024 * 1024); got != maxSoftMemoryLimitBytes {
		t.Fatalf("live=40MiB -> %d, want ceiling %d", got, maxSoftMemoryLimitBytes)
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
