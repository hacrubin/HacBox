package coreruntime

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type localProbeDialer struct {
	N.Dialer
	delay time.Duration
	dials atomic.Int32
}

func (d *localProbeDialer) DialContext(ctx context.Context, network string, target M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	if d.delay > 0 {
		select {
		case <-time.After(d.delay):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return (&net.Dialer{}).DialContext(ctx, network, target.String())
}

func TestLiveProbeUsesHeadersAndChecksStatus(t *testing.T) {
	var mu sync.Mutex
	var requests []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		requests = append(requests, r.Method+":"+r.URL.Path)
		mu.Unlock()
		switch {
		case r.URL.Path == "/generate_204":
			w.WriteHeader(http.StatusOK)
		case r.URL.Path == "/legacy" && r.Method == http.MethodHead:
			w.WriteHeader(http.StatusMethodNotAllowed)
		default:
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	defer server.Close()
	dialer := &localProbeDialer{}
	for _, path := range []string{"/gen_204", "/legacy", "/generate_204"} {
		ms, err := probeDialerBounded(context.Background(), nil, server.URL+path, dialer, time.Second)
		if (err != nil) != (path == "/generate_204") || (err == nil && ms == 0) {
			t.Fatalf("%s: delay=%d, err=%v", path, ms, err)
		}
	}
	want := []string{
		"HEAD:/gen_204",
		"HEAD:/gen_204",
		"HEAD:/legacy",
		"GET:/legacy",
		"GET:/legacy",
		"HEAD:/generate_204",
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != len(want) {
		t.Fatalf("got %v, want %v", requests, want)
	}
	for i := range want {
		if requests[i] != want[i] {
			t.Fatalf("req[%d]: got %s, want %s (all=%v)", i, requests[i], want[i], requests)
		}
	}
}

func TestLiveProbeMeasuresWarmOneRttExcludingSlowDial(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer server.Close()

	// Simulate a 220ms cold proxy handshake while server HTTP response is ~1ms.
	// Warm Keep-Alive 1-RTT must reuse the single dialed connection and exclude dial overhead.
	dialer := &localProbeDialer{delay: 220 * time.Millisecond}
	ms, err := probeDialerBounded(context.Background(), nil, server.URL+"/gen_204", dialer, 2*time.Second)
	if err != nil {
		t.Fatalf("probe failed: %v", err)
	}
	if dials := dialer.dials.Load(); dials != 1 {
		t.Fatalf("expected 1 warm Keep-Alive dial, got %d", dials)
	}
	if ms >= 150 {
		t.Fatalf("expected warm 1-RTT excluding 220ms dial handshake, got %dms", ms)
	}
}
