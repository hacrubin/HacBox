package outboundgroup

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

// Keep the HTTP exchange real and control only which exit can reach it.
func smartHTTPPool(t *testing.T, size int, handler http.HandlerFunc, dialError func(int, M.Socksaddr) error) *Smart {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	s := smartTestPool(t, size)
	s.opts.URL = server.URL + "/generate_204"
	s.lastActive.Store(time.Now().UnixNano())
	for i, node := range s.nodes {
		node.Outbound = smartProbeOutbound{tag: node.Tag(), dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
			if dialError != nil {
				if err := dialError(i, dst); err != nil {
					return nil, err
				}
			}
			var d net.Dialer
			return d.DialContext(ctx, network, server.Listener.Addr().String())
		}}
	}
	return s
}

func checkSmartHTTP(t *testing.T, s *Smart) {
	t.Helper()
	tr := &http.Transport{DisableKeepAlives: true, DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		return s.DialContext(ctx, network, M.ParseSocksaddr(addr))
	}}
	defer tr.CloseIdleConnections()
	client := http.Client{Transport: tr, Timeout: 2 * time.Second}
	resp, err := client.Get("http://client.example/business")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("business response: %s", resp.Status)
	}
}

func TestSmartProbeFailureIsolatedFromTraffic(t *testing.T) {
	for _, tc := range []string{"service unavailable", "policy rejection", "probe timeout"} {
		t.Run(tc, func(t *testing.T) {
			var probes atomic.Int32
			s := smartHTTPPool(t, 2, func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/generate_204" {
					probes.Add(1)
					w.WriteHeader(http.StatusServiceUnavailable)
					return
				}
				w.WriteHeader(http.StatusNoContent)
			}, func(i int, dst M.Socksaddr) error {
				switch dst.Fqdn {
				case "blocked.example", "blocked.test":
					return errors.New("destination rejected")
				case "client.example":
					if i == 0 {
						return context.DeadlineExceeded
					}
				case "":
					if tc == "probe timeout" {
						return context.DeadlineExceeded
					}
				}
				return nil
			})
			if tc == "policy rejection" {
				for _, host := range []string{"blocked.example", "blocked.test"} {
					conn, err := s.DialContext(t.Context(), "tcp", M.ParseSocksaddrHostPort(host, 443))
					if err == nil {
						conn.Close()
						t.Fatal("policy rejection expected")
					}
				}
			} else {
				s.probe(s.ctx)
			}
			if tc == "service unavailable" && probes.Load() != 2 {
				t.Fatalf("got %d probe responses", probes.Load())
			}
			if s.inOutageAtomic.Load() != (tc == "probe timeout") {
				t.Fatalf("unexpected outage state after %s", tc)
			}
			for range 5 {
				checkSmartHTTP(t, s)
			}
			if s.inOutageAtomic.Load() {
				t.Fatal("successful traffic did not clear backoff")
			}
			select {
			case <-s.wake:
				t.Fatal("client recovery scheduled an immediate full probe")
			default:
			}
		})
	}
}

func TestSmartProbeRotationFindsRecoveredTail(t *testing.T) {
	var live atomic.Bool
	s := smartHTTPPool(t, 6, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }, func(i int, _ M.Socksaddr) error {
		if i != 5 || !live.Load() {
			return context.DeadlineExceeded
		}
		return nil
	})
	s.probe(s.ctx)
	live.Store(true)
	for range len(s.nodes) {
		s.mu.Lock()
		s.outageUntil = time.Now()
		s.mu.Unlock()
		s.probe(s.ctx)
		if !s.inOutageAtomic.Load() {
			break
		}
	}
	if s.inOutageAtomic.Load() || s.NowTag() != "node_6" {
		t.Fatal("automatic probes never found the recovered exit")
	}
	checkSmartHTTP(t, s)
}

func TestSmartProbeTimeoutAfterDownlink(t *testing.T) {
	entered := make(chan struct{}, 2)
	release := make(chan struct{})
	s := smartHTTPPool(t, 2, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }, func(_ int, dst M.Socksaddr) error {
		if dst.Fqdn != "" {
			return nil
		}
		entered <- struct{}{}
		<-release
		return context.DeadlineExceeded
	})
	done := make(chan struct{})
	go func() {
		defer close(done)
		s.probe(s.ctx)
	}()
	finish := sync.OnceFunc(func() {
		close(release)
		<-done
	})
	defer finish()
	for range 2 {
		select {
		case <-entered:
		case <-time.After(time.Second):
			t.Fatal("probe did not start")
		}
	}
	checkSmartHTTP(t, s)
	finish()
	if s.inOutageAtomic.Load() {
		t.Fatal("a late failed round overrode live traffic")
	}
}

func TestSmartPassiveOutageReschedulesProbeLoop(t *testing.T) {
	s := smartHTTPPool(t, 2, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }, func(_ int, dst M.Socksaddr) error {
		if dst.Fqdn != "" {
			return context.DeadlineExceeded
		}
		return nil
	})
	s.outageBackoff = []time.Duration{40 * time.Millisecond}
	s.wg.Add(1)
	go s.probeLoop()
	waitFor := func(label string, ready func() bool) {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for !ready() {
			if time.Now().After(deadline) {
				t.Fatalf("timed out waiting for %s", label)
			}
			time.Sleep(time.Millisecond)
		}
	}
	waitFor("startup probe", func() bool { return s.lastProbeAt.Load() != 0 && !s.checking.Load() })
	for _, host := range []string{"one.example", "two.test"} {
		c, err := s.DialContext(t.Context(), "tcp", M.ParseSocksaddrHostPort(host, 443))
		if err == nil {
			c.Close()
			t.Fatal("expected timeout")
		}
	}
	if !s.inOutageAtomic.Load() {
		t.Fatal("expected backoff after both timeouts")
	}
	waitFor("automatic recovery", func() bool { return !s.inOutageAtomic.Load() })
}

func TestSmartUDPRejectionsDoNotCountTowardNextTimeout(t *testing.T) {
	s := smartTestPool(t, 2)
	rejected := errors.New("destination rejected")
	var rejects atomic.Int32
	var timedOut atomic.Bool
	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	for i, n := range s.nodes {
		n.Outbound = smartProbeOutbound{tag: n.Tag(), dial: func(ctx context.Context, network string, _ M.Socksaddr) (net.Conn, error) {
			if i == 0 {
				rejects.Add(1)
				return nil, rejected
			}
			if timedOut.Load() {
				return nil, context.DeadlineExceeded
			}
			var d net.Dialer
			return d.DialContext(ctx, network, listener.LocalAddr().String())
		}}
	}
	// UDP setup alone cannot prove that replies are flowing.
	for _, host := range []string{"one.example", "two.test"} {
		conn, err := s.DialContext(t.Context(), "udp", M.ParseSocksaddrHostPort(host, 443))
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
	}
	timedOut.Store(true)
	conn, err := s.DialContext(t.Context(), "udp", M.ParseSocksaddrHostPort("one.example", 443))
	if err == nil {
		conn.Close()
		t.Fatal("expected timeout")
	}
	if !errors.Is(err, context.DeadlineExceeded) || rejects.Load() != 2 {
		t.Fatalf("unexpected result: %v, rejections=%d", err, rejects.Load())
	}
	if s.inOutageAtomic.Load() {
		t.Fatal("policy rejections turned one UDP timeout into a group outage")
	}
}

func TestSmartClientRecoveryRestoresNormalProbeInterval(t *testing.T) {
	var probeDials atomic.Int32
	s := smartHTTPPool(t, 6, func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}, func(_ int, dst M.Socksaddr) error {
		// Probe URL silently times out while normal business traffic stays healthy.
		if dst.Fqdn == "" {
			probeDials.Add(1)
			return context.DeadlineExceeded
		}
		return nil
	})
	s.opts.Settings.ProbeIntervalSec = 300
	s.outageBackoff = []time.Duration{80 * time.Millisecond, 160 * time.Millisecond}
	s.wg.Add(1)
	go s.probeLoop()

	waitIdle := func() {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for s.lastProbeAt.Load() == 0 || s.checking.Load() {
			if time.Now().After(deadline) {
				t.Fatal("timed out waiting for startup probe")
			}
			time.Sleep(time.Millisecond)
		}
	}
	waitIdle()
	afterStartup := probeDials.Load()
	if afterStartup != 6 {
		t.Fatalf("startup probe dials = %d, want 6", afterStartup)
	}
	if !s.inOutageAtomic.Load() {
		t.Fatal("expected outage backoff after startup probe timeout")
	}

	// Healthy business traffic clears outage and must restore the normal 300s interval
	// instead of letting the shortened 80ms outage ticker keep firing full scans.
	for round := range 4 {
		checkSmartHTTP(t, s)
		if s.inOutageAtomic.Load() {
			t.Fatalf("round %d: healthy traffic did not clear outage", round)
		}
		time.Sleep(100 * time.Millisecond)
		waitIdle()
	}
	if got := probeDials.Load(); got != afterStartup {
		t.Fatalf("client recovery failed to restore probe interval: dials grew from %d to %d", afterStartup, got)
	}
}
