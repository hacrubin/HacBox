package outboundgroup

import (
	"container/list"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type smartTestNode struct {
	adapter.Outbound
	tag string
}

func (n smartTestNode) Tag() string       { return n.tag }
func (n smartTestNode) Type() string      { return "shadowsocks" }
func (n smartTestNode) Network() []string { return []string{"tcp", "udp"} }
func smartTestPool(t *testing.T, size int) *Smart {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx: ctx, cancel: cancel, sites: map[string]*list.Element{},
		wake: make(chan struct{}, 1), powerCh: make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.Settings.Strategy = "low_latency"
	s.weights = smartWeights(s.opts.Settings)
	for i := range size {
		tag := fmt.Sprintf("node_%d", i+1)
		n := &smartNode{Outbound: smartTestNode{tag: tag}, boost: 1}
		n.sample(&adapter.URLTestHistory{Time: time.Now(), Delay: uint16(30 + i*10)})
		s.nodes = append(s.nodes, n)
	}
	t.Cleanup(func() { s.Close(); s.history.Close() })
	return s
}
func TestSmartDomainAndBounds(t *testing.T) {
	ctx := adapter.WithContext(t.Context(), &adapter.InboundContext{Domain: "i.ytimg.com."})
	dst := M.ParseSocksaddr("192.0.2.1:443")
	if a, b := siteKey(ctx, "tcp", dst), siteKey(t.Context(), "tcp", M.ParseSocksaddr("mail.google.com:443")); a != b || a != "google.com" {
		t.Fatal(a, b)
	}
	for _, pair := range [][2]string{{"a.foo.co.uk", "foo.co.uk"}, {"chatgpt.com", "api.openai.com"}, {"icloud.com", "apple.com"}, {"githubusercontent.com", "github.com"}, {"192.0.2.2", "192.0.2.91"}, {"2001:db8:2::1", "2001:db8:2:aa::1"}} {
		if siteKey(t.Context(), "tcp", M.ParseSocksaddrHostPort(pair[0], 443)) != siteKey(t.Context(), "tcp", M.ParseSocksaddrHostPort(pair[1], 443)) {
			t.Fatal(pair)
		}
	}
	if siteKey(ctx, "tcp", dst) != siteKey(ctx, "udp", dst) {
		t.Fatal("expected unified TCP/UDP siteKey for same host")
	}
	s := smartTestPool(t, 2)
	for i := range maxSites + 60 {
		s.rank(fmt.Sprint(i), "tcp")
	}
	if len(s.sites) != maxSites || s.sites["0"] != nil {
		t.Fatal("lru")
	}
}
func TestSmartStickyBreakerGenerationAndFlood(t *testing.T) {
	s := smartTestPool(t, 2)
	a, b := s.nodes[0], s.nodes[1]
	s.record(b, "one", 0, true, 40*time.Millisecond)
	if nodes, pinned, _ := s.rank("one", "tcp"); !pinned || nodes[0] != b {
		t.Fatal("sticky")
	}
	s.opts.Settings.ToleranceMs = 0
	if nodes, pinned, _ := s.rank("one", "tcp"); pinned || nodes[0] != a {
		t.Fatal("tolerance")
	}
	s.record(a, "one", 0, false, 0)
	if nodes, _, _ := s.rank("one", "tcp"); len(nodes) != 1 || nodes[0] != b {
		t.Fatal("breaker")
	}
	if nodes, _, _ := s.rank("two", "tcp"); len(nodes) != 2 || nodes[0] != a {
		t.Fatal("breaker affected another site")
	}
	s.site("one").blocked[a.Tag()] = time.Now().Add(-time.Second)
	if nodes, _, _ := s.rank("one", "tcp"); len(nodes) != 2 {
		t.Fatal("breaker expiry")
	}
	s.InterfaceUpdated(t.Context())
	s.record(a, "late", 0, false, 0)
	flow := smartFlow{s: s, node: a, key: "late", start: time.Now().Add(-time.Second)}
	flow.received(100000)
	flow.finish()
	if len(s.sites) > 0 || a.rate != 0 {
		t.Fatal("stale callback")
	}
	for i := range 7 {
		s.record(s.nodes[i%2], fmt.Sprint(i), 1, false, 0)
	}
	prev := b.loss
	s.record(b, "eighth", 1, false, 0)
	if b.loss != prev || s.sites["eighth"] != nil {
		t.Fatal("outage cascade")
	}
	s.ResetStats()
	if b.loss != 0 || len(s.sites) != 0 || b.count != 0 || b.failures != 0 {
		t.Fatal("reset")
	}
}
func TestSmartWeightsPriorityAndTraffic(t *testing.T) {
	w := smartWeights(topology.SmartCompileConfig{Strategy: "custom", LatencyWeight: 2, StabilityWeight: 3, ThroughputWeight: 5})
	if w != [3]float64{.2, .3, .5} {
		t.Fatal(w)
	}
	factors := priorityFactors("[:2;IEPL:2;.*:NaN;slow:-3", map[string]string{"p": "HK IEPL", "q": "slow"})
	if factors["p"] != 2 || len(factors) != 1 {
		t.Fatal(factors)
	}
	s := smartTestPool(t, 1)
	a := s.nodes[0]
	now := time.Now()
	for i, seconds := range []int{15, 30, 60, 120, 300, 300} {
		a.penalize(now)
		if a.coolUntil.Sub(now) != time.Duration(seconds)*time.Second {
			t.Fatal(i)
		}
	}
	a.recover()
	if a.failures != 4 {
		t.Fatal("recovery")
	}
	for i := range 10 {
		a.sample(&adapter.URLTestHistory{Time: now.Add(time.Duration(i+1) * time.Second), Delay: uint16(i + 1)})
	}
	if a.count != 6 || math.IsNaN(a.score(w, now)) {
		t.Fatal("window")
	}
	f := smartFlow{s: s, node: a, key: "stall", start: now.Add(-6 * time.Second), tcp: true}
	f.up.Store(1)
	f.finish()
	f.finish()
	if len(s.recent) != 1 {
		t.Fatal("stall not counted exactly once")
	}
	f2 := smartFlow{s: s, node: a, key: "healthy", start: now.Add(-time.Second)}
	f2.received(1 << 20)
	f2.finish()
	if a.rate <= 0 || a.ttfb <= 0 {
		t.Fatal("missing measurements")
	}
}

type mockSmartDial func(context.Context, adapter.Outbound) (net.Conn, error)

func testSmartDial(ctx context.Context, s *Smart, open mockSmartDial) (net.Conn, *smartFlow, error) {
	return dialSmart(ctx, s, "tcp", M.ParseSocksaddr("www.example.com:443"), open)
}
func TestSmartHedgedDialAndLoserClose(t *testing.T) {
	s := smartTestPool(t, 2)
	loser, peer := net.Pipe()
	defer peer.Close()
	winner, other := net.Pipe()
	defer other.Close()
	start := time.Now()
	c, flow, err := testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
		if n == s.nodes[0].Outbound {
			<-ctx.Done()
			return loser, nil
		}
		return winner, nil
	})
	if err != nil || c != winner || flow.node != s.nodes[1] || time.Since(start) < 180*time.Millisecond {
		t.Fatal(err)
	}
	c.Close()
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, e := peer.Read(make([]byte, 1)); e != io.EOF {
		t.Fatalf("loser leaked: %v", e)
	}
	var calls atomic.Int32
	c, _, err = testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
		calls.Add(1)
		if n == s.nodes[1].Outbound {
			return nil, errors.New("failed pin")
		}
		a, b := net.Pipe()
		b.Close()
		return a, nil
	})
	if err != nil || calls.Load() != 2 {
		t.Fatal("pinned retry", err, calls.Load())
	}
	c.Close()
}
func TestSmartFastWinnerBoundedRetryAndClose(t *testing.T) {
	s := smartTestPool(t, 5)
	var calls atomic.Int32
	c, _, err := testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
		calls.Add(1)
		a, b := net.Pipe()
		b.Close()
		return a, nil
	})
	if err != nil || calls.Load() != 1 {
		t.Fatal("unnecessary hedge")
	}
	c.Close()
	calls.Store(0)
	_, _, err = testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
		calls.Add(1)
		return nil, errors.New("offline")
	})
	if err == nil || calls.Load() != 3 {
		t.Fatal("unbounded retry", calls.Load())
	}
	s.ResetStats()
	entered := make(chan struct{}, 1)
	var workers sync.WaitGroup
	workers.Add(12)
	for range 12 {
		go func() {
			defer workers.Done()
			testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
				select {
				case entered <- struct{}{}:
				default:
				}
				<-ctx.Done()
				return nil, ctx.Err()
			})
		}()
	}
	<-entered
	end := make(chan struct{})
	go func() { s.Close(); workers.Wait(); close(end) }()
	select {
	case <-end:
	case <-time.After(2 * time.Second):
		t.Fatal("close leaked pending workers")
	}
}

func TestSmartManualDelayAndTopThree(t *testing.T) {
	s := smartTestPool(t, 6)
	for i, n := range s.nodes {
		n.count, n.next = 0, 0
		s.history.StoreURLTestHistory(n.Tag(), &adapter.URLTestHistory{
			Time: time.Now().Add(time.Millisecond), Delay: uint16(60 - i*10),
		})
	}
	if s.NowTag() != s.nodes[5].Tag() {
		t.Fatal("manual test not picked up")
	}
	nodes, _, _ := s.rank("site", "tcp")
	if len(nodes) != 3 || nodes[0] != s.nodes[5] || nodes[1] != s.nodes[4] || nodes[2] != s.nodes[3] || s.nodes[5].count != 1 {
		t.Fatal("wrong order or duplicated measurement")
	}
}

func TestSmartAllBlockedRetriesProxyAndRepins(t *testing.T) {
	for size := 1; size <= 3; size++ {
		s := smartTestPool(t, size)
		_, _, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("www.youtube.com:443"), func(context.Context, adapter.Outbound) (net.Conn, error) { return nil, io.ErrUnexpectedEOF })
		if err == nil {
			t.Fatal("expected failure")
		}
		a, b := net.Pipe()
		defer b.Close()
		conn, flow, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("mail.google.com:443"), func(context.Context, adapter.Outbound) (net.Conn, error) { return a, nil })
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
		nodes, pinned, _ := s.rank("google.com", "tcp")
		if !pinned || len(nodes) != 1 || nodes[0] != flow.node {
			t.Fatal("recovered exit not re-pinned")
		}
	}
}

func TestSmartHalfCloseAndAccounting(t *testing.T) {
	pair := func() (*net.TCPConn, *net.TCPConn) {
		listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		defer listener.Close()
		a, err := net.DialTCP("tcp4", nil, listener.Addr().(*net.TCPAddr))
		if err != nil {
			t.Fatal(err)
		}
		b, err := listener.AcceptTCP()
		if err != nil {
			t.Fatal(err)
		}
		for _, c := range []*net.TCPConn{a, b} {
			_ = c.SetDeadline(time.Now().Add(3 * time.Second))
			t.Cleanup(func() { _ = c.Close() })
		}
		return a, b
	}
	s := smartTestPool(t, 1)
	user, in := pair()
	out, server := pair()
	f := &smartFlow{s: s, node: s.nodes[0], start: time.Now(), tcp: true}
	wrapped := f.wrapConn(out)
	defer wrapped.Close()
	done := make(chan error, 1)
	go func() { done <- bufio.CopyConn(t.Context(), in, wrapped) }()
	if _, err := user.Write([]byte("hi")); err != nil {
		t.Fatal(err)
	}
	if err := user.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if data, err := io.ReadAll(server); err != nil || string(data) != "hi" {
		t.Fatal("missing FIN", err)
	}
	if _, err := server.Write([]byte("after FIN")); err != nil {
		t.Fatal(err)
	}
	_ = server.CloseWrite()
	data, err := io.ReadAll(user)
	if err != nil || string(data) != "after FIN" {
		t.Fatalf("lost half-close reply %q %v", data, err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if f.up.Load() != 2 || f.down.Load() != 9 {
		t.Fatalf("counts %d/%d", f.up.Load(), f.down.Load())
	}
	w, _ := N.UnwrapCountWriter(wrapped, nil)
	if _, ok := N.UnwrapWriter(w).(N.WriteCloser); !ok {
		t.Fatal("lost write closer")
	}
}

func TestSmartNetworkChangeAndRate(t *testing.T) {
	s := smartTestPool(t, 1)
	s.InterfaceUpdated(t.Context())
	if len(s.wake) != 0 {
		t.Fatal("woke idle probe")
	}
	s.touch()
	<-s.wake
	s.InterfaceUpdated(t.Context())
	if len(s.wake) != 1 {
		t.Fatal("missing probe for new network")
	}
	f := &smartFlow{s: s, node: s.nodes[0], start: time.Now().Add(time.Second), gen: s.netGen.Load()}
	f.received(32768)
	f.finish()
	if f.node.rate != 0 {
		t.Fatal("nonpositive sample time")
	}
}

func TestSmartUDPAccounting(t *testing.T) {
	s := smartTestPool(t, 1)
	raw, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	flow := &smartFlow{s: s, node: s.nodes[0], start: time.Now()}
	conn := flow.wrapPacketConn(raw)
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(3 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.WriteTo([]byte("up"), raw.LocalAddr()); err != nil {
		t.Fatal(err)
	}
	packet := buf.NewPacket()
	defer packet.Release()
	if _, err := conn.ReadPacket(packet); err != nil || string(packet.Bytes()) != "up" {
		t.Fatal("ReadPacket", err)
	}
	if err := conn.WritePacket(buf.As([]byte("down")), M.SocksaddrFromNet(raw.LocalAddr())); err != nil {
		t.Fatal(err)
	}
	var data [32]byte
	if n, _, err := conn.ReadFrom(data[:]); err != nil || string(data[:n]) != "down" {
		t.Fatal("ReadFrom", err)
	}
	if flow.up.Load() != 6 || flow.down.Load() != 6 {
		t.Fatalf("unexpected UDP counts %d/%d", flow.up.Load(), flow.down.Load())
	}
}

type smartTestTCPOnlyNode struct {
	adapter.Outbound
	tag string
}

func (n smartTestTCPOnlyNode) Tag() string       { return n.tag }
func (n smartTestTCPOnlyNode) Network() []string { return []string{"tcp"} }

type smartProbeOutbound struct {
	adapter.Outbound
	tag  string
	dial func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error)
}

func (n smartProbeOutbound) Tag() string       { return n.tag }
func (n smartProbeOutbound) Network() []string { return []string{"tcp", "udp"} }
func (n smartProbeOutbound) Dependencies() []string {
	return nil
}
func (n smartProbeOutbound) DialContext(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
	return n.dial(ctx, network, dst)
}

func TestSmartPrimaryHysteresisAndTrueMsTolerance(t *testing.T) {
	for _, tc := range []struct {
		strategy string
		boost    float64
	}{
		{"balanced", 1},
		{"stability", 1},
		{"throughput", 1},
		{"balanced", 2},
	} {
		t.Run(fmt.Sprintf("%s_boost=%.1f", tc.strategy, tc.boost), func(t *testing.T) {
			s := smartTestPool(t, 2)
			s.opts.Settings.Strategy = tc.strategy
			s.opts.Settings.ToleranceMs = 50
			s.weights = smartWeights(s.opts.Settings)
			a, b := s.nodes[0], s.nodes[1]
			a.boost, b.boost = tc.boost, tc.boost
			now := time.Now()
			a.count, a.next, a.sampled = 0, 0, time.Time{}
			b.count, b.next, b.sampled = 0, 0, time.Time{}
			a.sample(&adapter.URLTestHistory{Time: now, Delay: 80})
			b.sample(&adapter.URLTestHistory{Time: now, Delay: 100})
			if got := s.NowTag(); got != a.Tag() {
				t.Fatalf("initial primary = %s, want %s", got, a.Tag())
			}

			// Challenger B improves to 45ms (35ms faster than A=80ms, within 50ms tolerance):
			// incumbent A MUST hold on both NowTag() and unpinned new sites.
			b.count, b.next, b.sampled = 0, 0, time.Time{}
			b.sample(&adapter.URLTestHistory{Time: now.Add(time.Second), Delay: 45})
			if got := s.NowTag(); got != a.Tag() {
				t.Fatalf("primary flipped within 50ms tolerance: got %s, want %s", got, a.Tag())
			}
			if nodes, _, _ := s.rank("fresh-site.example", "tcp"); nodes[0] != a {
				t.Fatalf("unpinned site ignored primary hysteresis: got %s, want %s", nodes[0].Tag(), a.Tag())
			}

			// Challenger B improves to 20ms (60ms faster than A=80ms, > 50ms tolerance):
			// MUST switch primary to B cleanly.
			b.count, b.next, b.sampled = 0, 0, time.Time{}
			b.sample(&adapter.URLTestHistory{Time: now.Add(2 * time.Second), Delay: 20})
			if got := s.NowTag(); got != b.Tag() {
				t.Fatalf("primary did not switch beyond 50ms tolerance: got %s, want %s", got, b.Tag())
			}
		})
	}
}

func TestSmartNoWinnersCurseAndDecayRecovery(t *testing.T) {
	s := smartTestPool(t, 2)
	s.opts.Settings.Strategy = "balanced"
	s.opts.Settings.ToleranceMs = 50
	s.weights = smartWeights(s.opts.Settings)
	a, b := s.nodes[0], s.nodes[1]
	now := time.Now()
	a.count, a.next, a.sampled = 0, 0, time.Time{}
	b.count, b.next, b.sampled = 0, 0, time.Time{}
	a.sample(&adapter.URLTestHistory{Time: now, Delay: 40})
	b.sample(&adapter.URLTestHistory{Time: now, Delay: 45})
	if got := s.NowTag(); got != a.Tag() {
		t.Fatalf("want %s initially, got %s", a.Tag(), got)
	}

	// Active node A serves normal HTTPS flows (120ms dial, 480ms TTFB, 50 KiB/s):
	// must NOT score worse than idle peer B.
	for range 5 {
		s.recordNet(a, "web.example", 0, true, 120*time.Millisecond, true)
		f := &smartFlow{s: s, node: a, key: "web.example", gen: 0, start: now.Add(-480 * time.Millisecond), tcp: true}
		f.up.Store(512)
		f.firstUp.Store(now.Add(-480 * time.Millisecond).UnixNano())
		f.received(50 << 10)
		f.finish()
	}
	if a.score(s.weights, time.Now()) >= b.score(s.weights, time.Now()) {
		t.Fatalf("winner's curse: active node score %.2f >= idle node score %.2f", a.score(s.weights, time.Now()), b.score(s.weights, time.Now()))
	}
	if got := s.NowTag(); got != a.Tag() {
		t.Fatalf("active node oscillated to %s after normal HTTPS traffic", got)
	}

	// Long-poll 60s TTFB must be ignored and keep-alive idle time must not crush rate.
	beforeTTFB := a.ttfb
	fLong := &smartFlow{s: s, node: a, key: "sse.example", gen: 0, start: now.Add(-60 * time.Second), tcp: true}
	fLong.up.Store(200)
	fLong.received(100)
	fLong.finish()
	if a.ttfb != beforeTTFB {
		t.Fatalf("60s long-poll polluted ttfb: before=%.1f after=%.1f", beforeTTFB, a.ttfb)
	}

	// Keep-alive flow: downloaded 64 KiB in 200ms then sat idle 120s before close.
	fIdle := &smartFlow{s: s, node: b, key: "h2.example", gen: 0, start: now.Add(-120 * time.Second), tcp: true}
	fIdle.firstUp.Store(now.Add(-120 * time.Second).UnixNano())
	fIdle.down.Store(64 << 10)
	fIdle.lastRx.Store(now.Add(-119800 * time.Millisecond).UnixNano())
	fIdle.finish()
	if b.rate < 200*1024 {
		t.Fatalf("keep-alive idle time diluted active transfer rate: got %.1f B/s", b.rate)
	}

	// Severe historical dial/ttfb spike must decay back over time so node never starves permanently.
	cleanScore := a.score(s.weights, now)
	a.dial = 3000
	a.dialAt = now
	a.ttfb = 3000
	a.ttfbAt = now
	spikedScore := a.score(s.weights, now)
	if spikedScore <= cleanScore+50 {
		t.Fatalf("fresh severe dial/ttfb spike did not degrade score: clean=%.2f spiked=%.2f", cleanScore, spikedScore)
	}
	a.dialAt = now.Add(-30 * time.Minute)
	a.ttfbAt = now.Add(-30 * time.Minute)
	decayedScore := a.score(s.weights, now)
	if decayedScore > cleanScore+5 {
		t.Fatalf("old dial/ttfb spike did not decay: clean=%.2f spiked=%.2f decayed=%.2f", cleanScore, spikedScore, decayedScore)
	}
}

func TestSmartUDPBlackholeDialIsolationAndUnifiedPin(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{ctx: ctx, cancel: cancel, sites: map[string]*list.Element{}, wake: make(chan struct{}, 1), history: urltest.NewHistoryStorage()}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	tcpOnly := &smartNode{Outbound: smartTestTCPOnlyNode{tag: "tcp_only"}, boost: 1}
	udpNode := &smartNode{Outbound: smartTestNode{tag: "udp_ok"}, boost: 1}
	udpNode2 := &smartNode{Outbound: smartTestNode{tag: "udp_backup"}, boost: 1}
	now := time.Now()
	tcpOnly.sample(&adapter.URLTestHistory{Time: now, Delay: 20})
	udpNode.sample(&adapter.URLTestHistory{Time: now, Delay: 40})
	udpNode2.sample(&adapter.URLTestHistory{Time: now, Delay: 50})
	s.nodes = []*smartNode{tcpOnly, udpNode, udpNode2}

	// TCP pins tcp_only to google.com; UDP for google.com cleanly falls back to udp_ok.
	s.recordNet(tcpOnly, "google.com", 0, true, 30*time.Millisecond, true)
	nodes, _, _ := s.rank("google.com", "udp")
	if len(nodes) == 0 || nodes[0] != udpNode {
		t.Fatalf("UDP did not fall back from TCP-only pin: got %+v", nodes)
	}

	// ListenPacket (<1ms) must NEVER pollute n.dial.
	s.recordNet(udpNode, "google.com", 0, true, 200*time.Microsecond, false)
	if udpNode.dial != 0 {
		t.Fatalf("UDP ListenPacket polluted n.dial: %.3f", udpNode.dial)
	}
	// Now google.com is pinned to udpNode (which supports both TCP & UDP), so TCP shares the pin!
	tcpNodes, pinned, _ := s.rank("google.com", "tcp")
	if !pinned || tcpNodes[0] != udpNode {
		t.Fatalf("expected unified TCP/UDP pin on udp_ok, got pinned=%v first=%v", pinned, tcpNodes[0].Tag())
	}

	// Silent UDP blackhole (up > 0, down == 0 after >=2s) must unpin & block udpNode on google.com.
	fBlackhole := &smartFlow{s: s, node: udpNode, key: "google.com", gen: 0, start: time.Now().Add(-3 * time.Second), tcp: false}
	fBlackhole.up.Store(1200)
	fBlackhole.finish()
	udpAfter, _, _ := s.rank("google.com", "udp")
	if len(udpAfter) == 0 || udpAfter[0] != udpNode2 {
		t.Fatalf("UDP blackhole did not failover from %s to %s: got %+v", udpNode.Tag(), udpNode2.Tag(), udpAfter)
	}
}

func TestSmartEarlyConnFastFailureUnpins(t *testing.T) {
	s := smartTestPool(t, 2)
	a, b := s.nodes[0], s.nodes[1]
	// DialContext succeeds immediately (EarlyConn) and pins node A.
	s.recordNet(a, "early.example", 0, true, 20*time.Millisecond, true)
	if nodes, pinned, _ := s.rank("early.example", "tcp"); !pinned || nodes[0] != a {
		t.Fatal("expected initial pin on A")
	}
	// Remote resets / rejects auth within 50ms (<= 5s) with 0 received bytes.
	f := &smartFlow{s: s, node: a, key: "early.example", gen: 0, start: time.Now().Add(-50 * time.Millisecond), tcp: true}
	f.up.Store(256)
	f.readFailed.Store(true)
	f.finish()
	if nodes, pinned, _ := s.rank("early.example", "tcp"); pinned || nodes[0] != b {
		t.Fatalf("EarlyConn fast failure stayed pinned on broken node: pinned=%v first=%s", pinned, nodes[0].Tag())
	}
}

func TestSmartRecoverPriorityWindowResetAndLivePrune(t *testing.T) {
	// 1. priorityFactors: first-match-wins + safe clamping [0.1, 10.0].
	factors := priorityFactors("HK-IPLC:2;HK:1.2;tiny:0.0001;huge:999", map[string]string{
		"a": "HK-IPLC 01",
		"b": "HK Standard",
		"c": "tiny node",
		"d": "huge node",
	})
	if factors["a"] != 2 || factors["b"] != 1.2 || factors["c"] != 0.1 || factors["d"] != 10.0 {
		t.Fatalf("unexpected priorityFactors: %+v", factors)
	}

	// 2. recover() clears coolUntil immediately while preserving backoff step decrement.
	s := smartTestPool(t, 3)
	a := s.nodes[0]
	now := time.Now()
	for range 5 {
		a.penalize(now)
	}
	if a.failures != 5 || !now.Before(a.coolUntil) {
		t.Fatal("expected full cooldown")
	}
	a.recover()
	if a.failures != 4 || !a.coolUntil.IsZero() {
		t.Fatalf("recover() must clear coolUntil while decrementing failures: failures=%d coolUntil=%v", a.failures, a.coolUntil)
	}

	// 3. 30s multi-site failure window & single-site failure never reduces loss.
	a.loss = 0.4
	a.updated = now
	s.recent = []dialFailure{{tag: a.Tag(), key: "site1.example", at: now.Add(-10 * time.Second)}}
	s.recordNet(a, "site2.example", 0, false, 0, true)
	if a.loss <= 0.4 || a.failures == 4 {
		t.Fatalf("expected 30s multi-site failure to increase loss & penalize: loss=%.3f failures=%d", a.loss, a.failures)
	}
	lossBefore := a.loss
	s.recent = nil
	s.recordNet(a, "site3.example", 0, false, 0, true)
	if a.loss < lossBefore*0.95 {
		t.Fatalf("single-site failure unexpectedly reduced loss from %.3f to %.3f", lossBefore, a.loss)
	}

	// 4. ResetStats clears s.history and triggers re-probe.
	s.history.StoreURLTestHistory(a.Tag(), &adapter.URLTestHistory{Time: time.Now(), Delay: 25})
	s.ResetStats()
	if s.history.LoadURLTestHistory(a.Tag()) != nil {
		t.Fatal("ResetStats left stale entry in history")
	}
	if len(s.wake) == 0 {
		t.Fatal("ResetStats did not schedule re-probe")
	}

	// 5. RemoveCandidates prunes live nodes without restarting and refuses to empty pool.
	s.opts.Outbounds = []string{"node_1", "node_2", "node_3"}
	if !s.RemoveCandidates([]string{"node_2"}) {
		t.Fatal("RemoveCandidates failed")
	}
	if got := s.All(); len(got) != 2 || got[0] != "node_1" || got[1] != "node_3" {
		t.Fatalf("unexpected remaining outbounds: %v", got)
	}
	if s.RemoveCandidates([]string{"node_1", "node_3"}) {
		t.Fatal("RemoveCandidates must reject emptying the entire pool")
	}
}

func TestSmartProbeProgressiveAndCancelOnInterfaceUpdate(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.URL = srv.URL + "/generate_204"
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	fastNode := &smartNode{
		Outbound: smartProbeOutbound{
			tag: "fast",
			dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, network, srv.Listener.Addr().String())
			},
		},
		boost: 1,
	}
	deadEntered := make(chan struct{}, 1)
	deadNode := &smartNode{
		Outbound: smartProbeOutbound{
			tag: "dead",
			dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
				select {
				case deadEntered <- struct{}{}:
				default:
				}
				<-ctx.Done()
				return nil, ctx.Err()
			},
		},
		boost: 1,
	}
	s.nodes = []*smartNode{deadNode, fastNode}
	s.opts.Outbounds = []string{"dead", "fast"}

	probeDone := make(chan struct{})
	go func() {
		s.probe(s.ctx)
		close(probeDone)
	}()

	// Fast node MUST be published progressively before deadNode times out!
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if h := s.history.LoadURLTestHistory("fast"); h != nil && h.Delay > 0 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if h := s.history.LoadURLTestHistory("fast"); h == nil || h.Delay == 0 {
		t.Fatal("fast node was not published progressively while dead node was still pending")
	}
	if got := s.NowTag(); got != "fast" {
		t.Fatalf("expected fast node selected immediately after progressive sample, got %s", got)
	}

	// InterfaceUpdated MUST immediately cancel the in-flight probe (not wait for deadNode timeout).
	<-deadEntered
	s.lastActive.Store(time.Now().UnixNano())
	cancelStart := time.Now()
	s.InterfaceUpdated(t.Context())
	select {
	case <-probeDone:
		if time.Since(cancelStart) > time.Second {
			t.Fatalf("in-flight probe took too long to cancel on InterfaceUpdated: %v", time.Since(cancelStart))
		}
	case <-time.After(2 * time.Second):
		t.Fatal("in-flight probe was not cancelled on InterfaceUpdated")
	}
}

func TestSmartSiteBlockDoesNotFlipGlobalPrimary(t *testing.T) {
	for _, tc := range []struct {
		name        string
		backupDelay uint16
		toleranceMs int
	}{
		{"within_tolerance", 55, 50},
		{"beyond_tolerance", 120, 50},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := smartTestPool(t, 2)
			s.opts.Settings.Strategy = "low_latency"
			s.opts.Settings.ToleranceMs = tc.toleranceMs
			s.weights = smartWeights(s.opts.Settings)
			a, b := s.nodes[0], s.nodes[1]
			now := time.Now()
			a.count, a.next, a.sampled = 0, 0, time.Time{}
			b.count, b.next, b.sampled = 0, 0, time.Time{}
			a.sample(&adapter.URLTestHistory{Time: now, Delay: 30})
			b.sample(&adapter.URLTestHistory{Time: now, Delay: tc.backupDelay})

			if got := s.NowTag(); got != a.Tag() {
				t.Fatalf("initial primary = %s, want %s", got, a.Tag())
			}

			// Single-site failure blocks primary A only for blocked.example.
			s.recordNet(a, "blocked.example", 0, false, 0, true)
			if s.primary != a.Tag() {
				t.Fatalf("single-site failure cleared global primary: got %q, want %q", s.primary, a.Tag())
			}

			// Next TCP dial to blocked.example must route via B without flipping global s.primary.
			nodes, _, _ := s.rank("blocked.example", "tcp")
			if len(nodes) == 0 || nodes[0] != b {
				t.Fatalf("blocked.example expected fallback to %s, got %+v", b.Tag(), nodes)
			}
			if s.primary != a.Tag() {
				t.Fatalf("rank() on site-blocked site overwrote global primary: got %q, want %q", s.primary, a.Tag())
			}
			if got := s.NowTag(); got != a.Tag() {
				t.Fatalf("NowTag() flickered after single-site block: got %s, want %s", got, a.Tag())
			}
			if other, _, _ := s.rank("healthy.example", "tcp"); len(other) == 0 || other[0] != a {
				t.Fatalf("unrelated site shifted off primary %s to %+v", a.Tag(), other)
			}

			// A second failure on a distinct site triggers global failover cleanly.
			s.recordNet(a, "second-bad.example", 0, false, 0, true)
			if got := s.NowTag(); got != b.Tag() {
				t.Fatalf("multi-site failure did not fail over global primary to %s: got %s", b.Tag(), got)
			}
		})
	}
}

func TestSmartUnprobedNeverOutranksProbedHighLatency(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	probed := &smartNode{Outbound: smartTestNode{tag: "probed_us"}, boost: 1}
	probed.sample(&adapter.URLTestHistory{Time: time.Now(), Delay: 420})
	unprobed := &smartNode{Outbound: smartTestNode{tag: "unprobed_unknown"}, boost: 1}
	s.nodes = []*smartNode{unprobed, probed}

	if got := s.NowTag(); got != "probed_us" {
		t.Fatalf("unprobed node outranked probed 420ms healthy node: got %s", got)
	}
}

type delayedWriteConn struct {
	net.Conn
	delay time.Duration
}

func (c *delayedWriteConn) Write(p []byte) (int, error) {
	if c.delay > 0 {
		time.Sleep(c.delay)
	}
	return c.Conn.Write(p)
}

func TestSmartColdStartBatchedProbeNoThrash(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.URL = srv.URL + "/generate_204"
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	// Simulate realistic RTT across both Pass 1 and Keep-Alive Pass 2 of compactURLTest.
	// Gaps exceed ToleranceMs (100ms) or start with empty primary so n_4 (12ms) clearly wins.
	delays := []time.Duration{140 * time.Millisecond, 95 * time.Millisecond, 55 * time.Millisecond, 12 * time.Millisecond}
	for i, wait := range delays {
		tag := fmt.Sprintf("n_%d", i+1)
		w := wait
		s.nodes = append(s.nodes, &smartNode{
			Outbound: smartProbeOutbound{
				tag: tag,
				dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
					select {
					case <-time.After(w):
					case <-ctx.Done():
						return nil, ctx.Err()
					}
					var d net.Dialer
					conn, err := d.DialContext(ctx, network, srv.Listener.Addr().String())
					if err != nil {
						return nil, err
					}
					return &delayedWriteConn{Conn: conn, delay: w}, nil
				},
			},
			boost: 1,
		})
		s.opts.Outbounds = append(s.opts.Outbounds, tag)
	}

	revBefore := GroupsRevision()
	s.probe(s.ctx)
	revAfter := GroupsRevision()
	// Batched cold-start probe must NOT bump groups revision per-node (4+ times); at most 2 commits.
	if delta := revAfter - revBefore; delta > 2 {
		t.Fatalf("cold-start probe thrashed groups revision %d times across 4 nodes", delta)
	}
	if got := s.NowTag(); got != "n_4" {
		t.Fatalf("expected fastest settled node n_4, got %s", got)
	}
}

func TestSmartPerGroupOverridesAndManualExclude(t *testing.T) {
	base := topology.DefaultSmartConfig()
	base.Enabled = true
	base.Active = true
	base.ActiveGroupID = 7
	base.GroupOverrides = map[string]topology.SmartGroupConfig{
		"7": {
			Strategy:          "low_latency",
			LatencyWeight:     75,
			StabilityWeight:   20,
			ThroughputWeight:  5,
			StickySession:     true,
			StickyTTLSec:      600,
			ToleranceMs:       80,
			FastFailover:      true,
			ProbeIntervalSec:  180,
			ExcludeInfoNodes:  true,
			ExcludedNodeNames: []string{"HK 02", "JP 01"},
		},
	}
	eff7 := base.ForGroup(7, false)
	if eff7 == nil || eff7.Strategy != "low_latency" || eff7.ToleranceMs != 80 {
		t.Fatalf("unexpected group 7 effective config: %+v", eff7)
	}
	filter, err := eff7.CandidateFilter()
	if err != nil {
		t.Fatalf("CandidateFilter failed: %v", err)
	}
	if filter("HK 02", "VLESS") || filter(" JP 01 ", "HYSTERIA2") {
		t.Fatal("manually excluded nodes must be filtered out")
	}
	if !filter("HK 01", "VLESS") {
		t.Fatal("non-excluded node was unexpectedly filtered out")
	}
	// Unrelated group falls back to base defaults without group 7's exclusions.
	eff9 := base.EffectiveForGroup(9)
	filter9, err := eff9.CandidateFilter()
	if err != nil || !filter9("HK 02", "VLESS") {
		t.Fatalf("group 9 should not inherit group 7 exclusions: err=%v", err)
	}
	remapped := base.RemapGroups(func(old int64) (int64, bool) {
		if old == 7 {
			return 42, true
		}
		return 0, false
	})
	if remapped.EffectiveForGroup(42).Strategy != "low_latency" || len(remapped.EffectiveForGroup(7).ExcludedNodeNames) != 0 {
		t.Fatalf("RemapGroups failed: %+v", remapped.GroupOverrides)
	}
	pruned := remapped.WithoutGroup(42)
	if len(pruned.GroupOverrides) != 0 {
		t.Fatalf("WithoutGroup did not remove override: %+v", pruned.GroupOverrides)
	}
}

type stubSmartCacheFile struct {
	adapter.CacheFile
	mu       sync.Mutex
	selected map[string]string
}

func newStubSmartCacheFile() *stubSmartCacheFile {
	return &stubSmartCacheFile{selected: make(map[string]string)}
}

func (c *stubSmartCacheFile) LoadSelected(group string) string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.selected[group]
}

func (c *stubSmartCacheFile) StoreSelected(group string, selected string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if selected == "" {
		delete(c.selected, group)
	} else {
		c.selected[group] = selected
	}
	return nil
}

type stubSmartOutboundManager struct {
	adapter.OutboundManager
	outbounds map[string]adapter.Outbound
}

func (m *stubSmartOutboundManager) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.outbounds[tag]
	return ob, ok
}

func TestSmartStaleSeededIncumbentFastFailover(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.URL = srv.URL + "/generate_204"
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	// Observe the published leaf without triggering ranking via NowTag.
	release := make(chan struct{})
	dead := &smartNode{
		Outbound: smartProbeOutbound{
			tag: "n_dead",
			dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
				select {
				case <-release:
					return nil, errors.New("timeout")
				case <-ctx.Done():
					return nil, ctx.Err()
				}
			},
		},
		boost:     1,
		seedDelay: 50,
	}
	live := &smartNode{
		Outbound: smartProbeOutbound{
			tag: "n_live",
			dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, network, srv.Listener.Addr().String())
			},
		},
		boost:     1,
		seedDelay: 120,
	}
	s.nodes = []*smartNode{dead, live}
	s.opts.Outbounds = []string{"n_dead", "n_live"}
	s.primary = "n_dead"
	s.setActiveLeaf(s.primary)

	done := make(chan struct{})
	go func() {
		defer close(done)
		s.probe(s.ctx)
	}()

	deadline := time.Now().Add(1200 * time.Millisecond)
	for time.Now().Before(deadline) {
		if s.ActiveLeaf() == "n_live" {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	got := s.ActiveLeaf()
	close(release)
	<-done
	if got != "n_live" {
		t.Fatalf("expected live candidate before hanging incumbent finished, got %s", got)
	}
	s.mu.Lock()
	deadFailed := dead.probeFailed
	s.mu.Unlock()
	if !deadFailed {
		t.Fatal("expected dead node to be marked probeFailed after probe timeout")
	}
}

func startSmartWithCache(t *testing.T, cache adapter.CacheFile, outbounds []string, initial map[string]int) *Smart {
	t.Helper()
	history := urltest.NewHistoryStorage()
	t.Cleanup(func() { history.Close() })
	mgr := &stubSmartOutboundManager{
		outbounds: map[string]adapter.Outbound{
			"n_1": smartTestNode{tag: "n_1"},
			"n_2": smartTestNode{tag: "n_2"},
			"n_3": smartTestNode{tag: "n_3"},
		},
	}

	ctx := service.ContextWith[adapter.CacheFile](t.Context(), cache)
	ctx = service.ContextWith[adapter.OutboundManager](ctx, mgr)
	ctx = service.ContextWithPtr[urltest.HistoryStorage](ctx, history)
	ob, err := NewSmart(ctx, nil, nil, "proxy", SmartOptions{
		Outbounds:     outbounds,
		Settings:      topology.DefaultSmartConfig(),
		InitialDelays: initial,
	})
	if err != nil {
		t.Fatalf("NewSmart: %v", err)
	}
	s := ob.(*Smart)
	if err := s.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	return s
}

func TestSmartCachePersistenceAndResetWipe(t *testing.T) {
	cache := newStubSmartCacheFile()
	// Session 1: live-verify n_2 as winner and close to flush cache.db.
	s1 := startSmartWithCache(t, cache, []string{"n_1", "n_2", "n_3"}, nil)
	now := time.Now()
	s1.mu.Lock()
	s1.nodes[0].sample(&adapter.URLTestHistory{Time: now, Delay: 260})
	s1.nodes[1].sample(&adapter.URLTestHistory{Time: now, Delay: 75})
	s1.nodes[2].sample(&adapter.URLTestHistory{Time: now, Delay: 150})
	s1.recomputePrimaryLocked(now)
	s1.mu.Unlock()
	if got := s1.NowTag(); got != "n_2" {
		t.Fatalf("session 1 expected n_2, got %s", got)
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("s1.Close: %v", err)
	}
	if raw := cache.LoadSelected("hacbox:smart:v1:proxy"); raw == "" {
		t.Fatal("expected Smart Close() to persist state in cache.db")
	}

	// Session 2: cold restart restores n_2 as warm primary and seedDelay hints with count == 0.
	s2 := startSmartWithCache(t, cache, []string{"n_1", "n_2", "n_3"}, map[string]int{"n_1": 90})
	if got := s2.NowTag(); got != "n_2" {
		t.Fatalf("session 2 expected restored warm primary n_2, got %s", got)
	}
	s2.mu.Lock()
	n2Count := s2.nodes[1].count
	n2Seed := s2.nodes[1].seedDelay
	s2.mu.Unlock()
	if n2Count != 0 || n2Seed != 75 {
		t.Fatalf("expected unverified seedDelay=75 with count=0, got count=%d seed=%.0f", n2Count, n2Seed)
	}

	// ResetStats must wipe cache.db and subsequent Close() must not re-write cleared state.
	s2.ResetStats()
	if raw := cache.LoadSelected("hacbox:smart:v1:proxy"); raw != "" {
		t.Fatalf("expected ResetStats to clear persisted cache entry, got %q", raw)
	}
	if err := s2.Close(); err != nil {
		t.Fatalf("s2.Close: %v", err)
	}
	if raw := cache.LoadSelected("hacbox:smart:v1:proxy"); raw != "" {
		t.Fatalf("Close after ResetStats unexpectedly re-persisted %q", raw)
	}

	// Expired persisted entries (>24h old) must be ignored cleanly.
	expired, _ := json.Marshal(smartPersistedState{
		Primary: "n_3",
		Delays:  map[string]int{"n_3": 40},
		SavedAt: time.Now().Add(-25 * time.Hour).Unix(),
	})
	_ = cache.StoreSelected("hacbox:smart:v1:proxy", string(expired))
	s3 := startSmartWithCache(t, cache, []string{"n_1", "n_2", "n_3"}, nil)
	defer s3.Close()
	s3.mu.Lock()
	n3Seed := s3.nodes[2].seedDelay
	s3.mu.Unlock()
	if n3Seed != 0 {
		t.Fatalf("expected expired cache entry to be ignored, got n_3 seedDelay=%.0f", n3Seed)
	}
}

func TestSmartChainedHedgeAndColdStartFiveCandidates(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.Settings.FastFailover = true
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	for i := range 6 {
		s.nodes = append(s.nodes, &smartNode{
			Outbound: smartTestNode{tag: fmt.Sprintf("n_%d", i+1)},
			boost:    1,
		})
	}

	// Unprobed cold-start pool expands candidate set to 5.
	coldNodes, _, _ := s.rank("example.com", "tcp")
	if len(coldNodes) != 5 {
		t.Fatalf("expected 5 cold-start candidates, got %d", len(coldNodes))
	}

	// Chained hedging: n_1 and n_2 hang (blackholed), n_3 succeeds immediately.
	// Must chain hedge to n_3 in <1.2s without waiting for dial timeout and cancel losers.
	loser1, peer1 := net.Pipe()
	defer peer1.Close()
	loser2, peer2 := net.Pipe()
	defer peer2.Close()
	winner, other := net.Pipe()
	defer other.Close()

	start := time.Now()
	c, flow, err := testSmartDial(t.Context(), s, func(ctx context.Context, n adapter.Outbound) (net.Conn, error) {
		switch n.Tag() {
		case "n_1":
			<-ctx.Done()
			return loser1, nil
		case "n_2":
			<-ctx.Done()
			return loser2, nil
		case "n_3":
			return winner, nil
		default:
			return nil, errors.New("unexpected")
		}
	})
	elapsed := time.Since(start)
	if err != nil || c != winner || flow.node.Tag() != "n_3" {
		t.Fatalf("chained hedge failed: err=%v node=%v", err, flow)
	}
	if elapsed > 1200*time.Millisecond {
		t.Fatalf("chained hedge took too long: %v", elapsed)
	}
	c.Close()
	for i, peer := range []net.Conn{peer1, peer2} {
		peer.SetReadDeadline(time.Now().Add(time.Second))
		if _, e := peer.Read(make([]byte, 1)); e != io.EOF {
			t.Fatalf("loser %d leaked: %v", i+1, e)
		}
	}

	// Once top candidate is live-probed, steady-state pool stays bounded at 3.
	s.mu.Lock()
	s.nodes[2].sample(&adapter.URLTestHistory{Time: time.Now(), Delay: 60})
	s.mu.Unlock()
	steadyNodes, _, _ := s.rank("steady.example", "tcp")
	if len(steadyNodes) != 3 {
		t.Fatalf("expected steady-state pool bounded at 3, got %d", len(steadyNodes))
	}
}

func TestSmartPriorityProbeOrderTestsSeededFirst(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(t.Context())
	s := &Smart{
		ctx:     ctx,
		cancel:  cancel,
		sites:   map[string]*list.Element{},
		wake:    make(chan struct{}, 1),
		history: urltest.NewHistoryStorage(),
	}
	s.opts.Settings = topology.DefaultSmartConfig()
	s.opts.URL = srv.URL + "/generate_204"
	s.weights = smartWeights(s.opts.Settings)
	t.Cleanup(func() { s.Close(); s.history.Close() })

	// 18 unprobed hanging nodes at the front (> cold-start concurrency 16),
	// plus seeded primary/warm nodes at the tail.
	for i := range 18 {
		tag := fmt.Sprintf("slow_%02d", i)
		s.nodes = append(s.nodes, &smartNode{
			Outbound: smartProbeOutbound{
				tag: tag,
				dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
					select {
					case <-time.After(1800 * time.Millisecond):
						return nil, errors.New("slow timeout")
					case <-ctx.Done():
						return nil, ctx.Err()
					}
				},
			},
			boost: 1,
		})
	}
	seededDial := func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, network, srv.Listener.Addr().String())
	}
	s.nodes = append(s.nodes,
		&smartNode{Outbound: smartProbeOutbound{tag: "warm_tail", dial: seededDial}, boost: 1, seedDelay: 90},
		&smartNode{Outbound: smartProbeOutbound{tag: "primary_tail", dial: seededDial}, boost: 1, seedDelay: 60},
	)
	s.primary = "primary_tail"

	done := make(chan struct{})
	go func() {
		defer close(done)
		s.probe(s.ctx)
	}()

	// Tail seeded/primary nodes must be probed in the very first wave (<500ms),
	// NOT stuck behind the 18 slow front nodes.
	deadline := time.Now().Add(600 * time.Millisecond)
	for time.Now().Before(deadline) {
		s.mu.Lock()
		pCount := s.nodes[len(s.nodes)-1].count
		wCount := s.nodes[len(s.nodes)-2].count
		s.mu.Unlock()
		if pCount > 0 && wCount > 0 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	s.mu.Lock()
	pCount := s.nodes[len(s.nodes)-1].count
	wCount := s.nodes[len(s.nodes)-2].count
	s.mu.Unlock()
	cancel()
	<-done
	if pCount == 0 || wCount == 0 {
		t.Fatalf("expected primary_tail and warm_tail to be probed in wave 1, got primary=%d warm=%d", pCount, wCount)
	}
}

func TestSmartInterfaceUpdatedDemotesSamplesToSeed(t *testing.T) {
	s := smartTestPool(t, 2)
	s.mu.Lock()
	s.nodes[0].samples[0] = 45
	s.nodes[0].count = 1
	s.nodes[1].samples[0] = 220
	s.nodes[1].count = 1
	s.recomputePrimaryLocked(time.Now())
	s.mu.Unlock()

	s.InterfaceUpdated(s.ctx)

	s.mu.Lock()
	c0, seed0 := s.nodes[0].count, s.nodes[0].seedDelay
	c1, seed1 := s.nodes[1].count, s.nodes[1].seedDelay
	s.mu.Unlock()
	if c0 != 0 || c1 != 0 || math.Round(seed0) != 45 || math.Round(seed1) != 220 {
		t.Fatalf("InterfaceUpdated should demote samples to seedDelay: n0=(%d,%.0f) n1=(%d,%.0f)", c0, seed0, c1, seed1)
	}
	// A fresh live sample on the new network for node_2 (180ms) must beat stale unverified seed node_1 (45ms).
	s.mu.Lock()
	s.nodes[1].sample(&adapter.URLTestHistory{Time: time.Now().Add(time.Millisecond), Delay: 180})
	s.recomputePrimaryLocked(time.Now().Add(time.Millisecond))
	s.mu.Unlock()
	if got := s.NowTag(); got != "node_2" {
		t.Fatalf("expected new-network live node_2 to beat stale seed node_1, got %s", got)
	}
}

func TestSmartWarmFailoverBeforeSlowTail(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	for _, failureFirst := range []bool{true, false} {
		t.Run(fmt.Sprintf("failureFirst=%t", failureFirst), func(t *testing.T) {
			s := smartTestPool(t, 3)
			s.opts.URL = srv.URL
			first, second := s.nodes[0], s.nodes[1]
			first.samples[0], second.samples[0], s.nodes[2].samples[0] = 5, 180, 260
			gate := make(chan struct{})
			for i, n := range s.nodes {
				n.Outbound = smartProbeOutbound{tag: n.Tag(), dial: func(ctx context.Context, network string, _ M.Socksaddr) (net.Conn, error) {
					if i == 2 {
						<-ctx.Done()
						return nil, ctx.Err()
					}
					if (i == 1) == failureFirst {
						select {
						case <-gate:
						case <-ctx.Done():
							return nil, ctx.Err()
						}
					}
					if i == 0 {
						return nil, errors.New("offline")
					}
					var d net.Dialer
					return d.DialContext(ctx, network, srv.Listener.Addr().String())
				}}
			}
			if s.NowTag() != first.Tag() {
				t.Fatal("wrong initial primary")
			}
			s.record(first, "sticky", 0, true, 5*time.Millisecond)
			if _, sticky, _ := s.rank("sticky", "tcp"); !sticky {
				t.Fatal("missing initial pin")
			}
			ctx, cancel := context.WithCancel(s.ctx)
			done := make(chan struct{})
			go func() { defer close(done); s.probeWithMode(ctx, true) }()
			defer func() { cancel(); <-done }()
			wait := func(ready func() bool) {
				t.Helper()
				deadline := time.Now().Add(time.Second)
				for time.Now().Before(deadline) {
					s.mu.Lock()
					ok := ready()
					s.mu.Unlock()
					if ok {
						return
					}
					time.Sleep(5 * time.Millisecond)
				}
				t.Fatal("expected probe result before slow node finished")
			}
			wait(func() bool {
				if failureFirst {
					return first.probeFailed
				}
				return second.count > 1
			})
			close(gate)
			wait(func() bool { return first.probeFailed && second.count > 1 })
			if got := s.ActiveLeaf(); got != second.Tag() {
				t.Errorf("published primary = %s, want %s", got, second.Tag())
			}
			for _, key := range []string{"sticky", ""} {
				nodes, sticky, _ := s.rank(key, "tcp")
				if sticky || nodes[0] != second {
					t.Errorf("key=%q sticky=%t first=%s", key, sticky, nodes[0].Tag())
				}
			}
		})
	}
}

func TestSmartLiveResultBeatsBoostedHint(t *testing.T) {
	s := smartTestPool(t, 2)
	s.nodes[0].boost = maxPriorityBoost
	s.InterfaceUpdated(s.ctx)
	if s.NowTag() != "node_1" {
		t.Fatal("expected warm start hint")
	}
	s.nodes[1].sample(&adapter.URLTestHistory{Time: s.nodes[1].sampled.Add(time.Second), Delay: 195})
	if got := s.NowTag(); got != "node_2" {
		t.Fatalf("unverified hint won: %s", got)
	}
	s.nodes[0].sample(&adapter.URLTestHistory{Time: s.nodes[0].sampled.Add(time.Second), Delay: 240})
	if got := s.NowTag(); got != "node_1" {
		t.Fatalf("lost priority between live nodes: %s", got)
	}
}

func TestSmartSingleNodeFailureStillFailsOverImmediately(t *testing.T) {
	s := smartTestPool(t, 3)
	s.opts.Settings.FastFailover = true
	a, b := s.nodes[0], s.nodes[1]
	if got := s.NowTag(); got != a.Tag() {
		t.Fatalf("initial primary = %s, want %s", got, a.Tag())
	}

	dialFor := func(host string) *smartNode {
		t.Helper()
		c, flow, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddrHostPort(host, 443), func(ctx context.Context, ob adapter.Outbound) (net.Conn, error) {
			if ob.Tag() == a.Tag() {
				return nil, errors.New("node_1 dead")
			}
			p1, p2 := net.Pipe()
			p2.Close()
			return p1, nil
		})
		if err != nil {
			t.Fatalf("dial %s failed: %v", host, err)
		}
		c.Close()
		return flow.node
	}

	// Two distinct sites fail on node_1 while node_2 succeeds -> immediate failover & node_1 penalized.
	if got := dialFor("one.example"); got != b {
		t.Fatalf("site1 failed over to %s, want %s", got.Tag(), b.Tag())
	}
	if got := dialFor("two.example"); got != b {
		t.Fatalf("site2 failed over to %s, want %s", got.Tag(), b.Tag())
	}

	s.mu.Lock()
	inOutage := s.inTotalOutage
	aFailures := a.failures
	aCool := a.coolUntil
	aLoss := a.loss
	bFailures := b.failures
	s.mu.Unlock()
	if inOutage {
		t.Fatal("single-node failure must not trigger total outage")
	}
	if aFailures == 0 || !time.Now().Before(aCool) || aLoss <= 0 {
		t.Fatalf("dead single node not penalized: failures=%d cool=%v loss=%.2f", aFailures, aCool, aLoss)
	}
	if bFailures != 0 {
		t.Fatalf("healthy backup node unexpectedly penalized: failures=%d", bFailures)
	}
	if got := s.NowTag(); got != b.Tag() {
		t.Fatalf("primary did not fail over to %s: got %s", b.Tag(), got)
	}
}

func TestSmartTotalOutageProbePreservesRankingBackoffAndRecovers(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	makeOutagePool := func(t *testing.T) (*Smart, *atomic.Bool, []atomic.Int32) {
		t.Helper()
		s := smartTestPool(t, 6)
		s.opts.URL = srv.URL + "/generate_204"
		s.outageBackoff = []time.Duration{90 * time.Millisecond, 180 * time.Millisecond, 360 * time.Millisecond}
		offline := &atomic.Bool{}
		offline.Store(true)
		counts := make([]atomic.Int32, len(s.nodes))
		now := time.Now()
		for i, n := range s.nodes {
			idx := i
			n.dial = float64(50 + idx*20)
			n.dialAt = now
			n.ttfb = float64(100 + idx*30)
			n.ttfbAt = now
			n.rate = float64((6 - idx) * (1 << 20))
			n.rateAt = now
			n.Outbound = smartProbeOutbound{
				tag: n.Tag(),
				dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
					counts[idx].Add(1)
					if offline.Load() {
						return nil, context.DeadlineExceeded
					}
					var d net.Dialer
					return d.DialContext(ctx, network, srv.Listener.Addr().String())
				},
			}
		}
		if got := s.NowTag(); got != "node_1" {
			t.Fatalf("initial primary = %s, want node_1", got)
		}
		return s, offline, counts
	}

	t.Run("backoff_canary_and_recovery_without_interface_update", func(t *testing.T) {
		s, offline, counts := makeOutagePool(t)
		beforeMeans := make([]float64, len(s.nodes))
		for i, n := range s.nodes {
			beforeMeans[i] = n.meanDelay()
		}

		// Round 1: 100% failure across all 6 nodes -> outage engaged, zero nodes penalized, ranking preserved.
		s.probe(s.ctx)

		s.mu.Lock()
		inOutage := s.inTotalOutage
		streak1 := s.outageStreak
		until1 := s.outageUntil
		s.mu.Unlock()
		if !inOutage || streak1 != 1 || !time.Now().Before(until1) {
			t.Fatalf("expected total outage backoff streak=1, got inOutage=%t streak=%d until=%v", inOutage, streak1, until1)
		}
		for i, n := range s.nodes {
			if n.failures != 0 || !n.coolUntil.IsZero() || n.loss != 0 {
				t.Fatalf("node %s poisoned during total outage: failures=%d cool=%v loss=%.2f", n.Tag(), n.failures, n.coolUntil, n.loss)
			}
			if n.meanDelay() != beforeMeans[i] {
				t.Fatalf("node %s learned delay overwritten: got %.1f want %.1f", n.Tag(), n.meanDelay(), beforeMeans[i])
			}
		}
		if got := s.NowTag(); got != "node_1" {
			t.Fatalf("ranking lost during total outage: got %s, want node_1", got)
		}

		// Automatic probe inside backoff window must not dial any candidate.
		beforeSkip := make([]int32, len(counts))
		for i := range counts {
			beforeSkip[i] = counts[i].Load()
		}
		s.probe(s.ctx)
		for i := range counts {
			if counts[i].Load() != beforeSkip[i] {
				t.Fatalf("backoff did not suppress probe for node_%d: before=%d after=%d", i+1, beforeSkip[i], counts[i].Load())
			}
		}

		// Wait past first backoff -> canary probe tests only three nodes while outage persists.
		time.Sleep(110 * time.Millisecond)
		s.probe(s.ctx)
		canaryDialed := 0
		for i := range counts {
			if counts[i].Load() > beforeSkip[i] {
				canaryDialed++
			}
		}
		if canaryDialed != smartOutageCanaryCount {
			t.Fatalf("expected canary probe to dial %d nodes during persistent outage, dialed %d", smartOutageCanaryCount, canaryDialed)
		}
		s.mu.Lock()
		streak2 := s.outageStreak
		s.mu.Unlock()
		if streak2 != 2 {
			t.Fatalf("expected escalated outageStreak=2, got %d", streak2)
		}

		// Network recovers without InterfaceUpdated: wait past backoff -> canary succeeds and expands to all six exits.
		offline.Store(false)
		time.Sleep(200 * time.Millisecond)
		beforeRecover := make([]int32, len(counts))
		for i := range counts {
			beforeRecover[i] = counts[i].Load()
		}
		s.probe(s.ctx)
		for i := range counts {
			if counts[i].Load() <= beforeRecover[i] {
				t.Fatalf("node_%d was not probed after canary detected recovery", i+1)
			}
		}
		s.mu.Lock()
		stillOutage := s.inTotalOutage
		s.mu.Unlock()
		if stillOutage {
			t.Fatal("inTotalOutage not cleared after successful probe")
		}
		if got := s.NowTag(); got == "" {
			t.Fatal("expected valid primary after recovery")
		}
	})

	t.Run("tcp_dial_recovery_cancels_outage_without_interface_update", func(t *testing.T) {
		s, offline, counts := makeOutagePool(t)
		s.probe(s.ctx)
		if !s.inOutageAtomic.Load() {
			t.Fatal("expected total outage active")
		}
		// Cellular returns silently: next TCP dial succeeds on the preferred node and clears backoff.
		offline.Store(false)
		c, flow, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("recover.example:443"), func(ctx context.Context, ob adapter.Outbound) (net.Conn, error) {
			p1, p2 := net.Pipe()
			p2.Close()
			return p1, nil
		})
		if err != nil {
			t.Fatalf("expected immediate TCP recovery: %v", err)
		}
		c.Close()
		if flow.node.Tag() != "node_1" {
			t.Fatalf("expected best learned node_1 on recovery, got %s", flow.node.Tag())
		}
		if s.inOutageAtomic.Load() {
			t.Fatal("TCP dial success did not clear total outage")
		}
		// Subsequent probe is no longer blocked by stale outage backoff.
		before := counts[0].Load()
		s.probe(s.ctx)
		if counts[0].Load() <= before {
			t.Fatal("probe remained suppressed after TCP dial cleared total outage")
		}
	})

	t.Run("interface_updated_cancels_outage_backoff_immediately", func(t *testing.T) {
		s, offline, counts := makeOutagePool(t)
		s.outageBackoff = []time.Duration{10 * time.Second}
		s.probe(s.ctx)
		if !s.inOutageAtomic.Load() {
			t.Fatal("expected total outage active")
		}
		offline.Store(false)
		s.lastActive.Store(time.Now().UnixNano())
		s.InterfaceUpdated(s.ctx)
		if s.inOutageAtomic.Load() {
			t.Fatal("InterfaceUpdated did not clear total outage")
		}
		before := counts[0].Load()
		s.probe(s.ctx)
		if counts[0].Load() <= before {
			t.Fatal("InterfaceUpdated did not cancel outage backoff for immediate probe")
		}
	})
}

func TestSmartOutagePreservesPinsAndBoundedFailover(t *testing.T) {
	s := smartTestPool(t, 4)
	s.opts.Settings.FastFailover = true
	a := s.nodes[0]

	// Establish sticky pin on google.com -> node_1 before outage.
	s.recordNet(a, "google.com", 0, true, 30*time.Millisecond, true)
	if nodes, pinned, _ := s.rank("google.com", "tcp"); !pinned || nodes[0] != a {
		t.Fatal("expected initial sticky pin on google.com -> node_1")
	}

	// Outage begins: two distinct sites fail across all tried candidates.
	for _, host := range []string{"www.google.com", "api.github.com"} {
		_, _, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddrHostPort(host, 443), func(context.Context, adapter.Outbound) (net.Conn, error) {
			return nil, context.DeadlineExceeded
		})
		if err == nil {
			t.Fatalf("expected %s to fail during outage", host)
		}
	}

	s.mu.Lock()
	inOutage := s.inTotalOutage
	googleSite := s.site("google.com")
	googlePin := googleSite.pin
	googleBlockedCount := len(googleSite.blocked)
	s.mu.Unlock()
	if !inOutage {
		t.Fatal("expected systemic total outage after 2 distinct sites failed all candidates")
	}
	if googlePin != a.Tag() || googleBlockedCount != 0 {
		t.Fatalf("expected google.com sticky pin preserved and temp blocks cleared: pin=%q blocked=%d", googlePin, googleBlockedCount)
	}
	for _, n := range s.nodes {
		if n.failures != 0 || !n.coolUntil.IsZero() || n.loss != 0 {
			t.Fatalf("healthy node %s poisoned during total dial outage: failures=%d cool=%v loss=%.2f", n.Tag(), n.failures, n.coolUntil, n.loss)
		}
	}
	if got := s.NowTag(); got != a.Tag() {
		t.Fatalf("primary drifted during total outage: got %s, want %s", got, a.Tag())
	}

	// Probe backoff cannot prevent a request from reaching a healthy backup.
	var attempts atomic.Int32
	_, _, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("chat.openai.com:443"), func(context.Context, adapter.Outbound) (net.Conn, error) {
		attempts.Add(1)
		return nil, context.DeadlineExceeded
	})
	if err == nil || attempts.Load() != 3 {
		t.Fatalf("expected three bounded attempts, got err=%v attempts=%d", err, attempts.Load())
	}

	// Local UDP ListenPacket success must not falsely clear total outage before downlink bytes arrive!
	uConn, uFlow, err := dialSmart(t.Context(), s, N.NetworkUDP, M.ParseSocksaddr("quic.example:443"), func(context.Context, adapter.Outbound) (net.PacketConn, error) {
		return net.ListenPacket("udp4", "127.0.0.1:0")
	})
	if err != nil {
		t.Fatalf("UDP ListenPacket failed: %v", err)
	}
	if !s.inOutageAtomic.Load() {
		t.Fatal("UDP ListenPacket (0 downlink) falsely cleared total outage")
	}
	// Real downlink bytes on the UDP flow clear total outage!
	uFlow.received(128)
	uConn.Close()
	if s.inOutageAtomic.Load() {
		t.Fatal("real UDP downlink bytes did not clear total outage")
	}
}

func TestSmartTotalOutageUDPBlackholeAvoidsNodeCooldown(t *testing.T) {
	s := smartTestPool(t, 3)
	a, b := s.nodes[0], s.nodes[1]
	// Simulate 1-way blackhole where UDP flows send uplink packets and receive 0 bytes across nodes/sites.
	for _, item := range []struct {
		n   *smartNode
		key string
	}{
		{a, "site1.example"},
		{b, "site1.example"},
		{a, "site2.example"},
		{b, "site2.example"},
	} {
		f := &smartFlow{s: s, node: item.n, key: item.key, gen: 0, start: time.Now().Add(-3 * time.Second), tcp: false}
		f.up.Store(1200)
		f.finish()
	}
	if !s.inOutageAtomic.Load() {
		t.Fatal("expected 1-way UDP blackhole across multiple nodes & sites to engage total outage")
	}
	for _, n := range s.nodes {
		if n.failures != 0 || !n.coolUntil.IsZero() || n.loss != 0 {
			t.Fatalf("node %s penalized during 1-way UDP blackhole: failures=%d cool=%v loss=%.2f", n.Tag(), n.failures, n.coolUntil, n.loss)
		}
	}
}

func TestSmartTotalOutageConcurrentResetInterfaceUpdatedAndProbe(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	s := smartTestPool(t, 5)
	s.opts.URL = srv.URL + "/generate_204"
	s.outageBackoff = []time.Duration{20 * time.Millisecond, 40 * time.Millisecond}
	var offline atomic.Bool
	offline.Store(true)
	for _, n := range s.nodes {
		n.Outbound = smartProbeOutbound{
			tag: n.Tag(),
			dial: func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
				if offline.Load() {
					select {
					case <-time.After(15 * time.Millisecond):
						return nil, context.DeadlineExceeded
					case <-ctx.Done():
						return nil, ctx.Err()
					}
				}
				var d net.Dialer
				return d.DialContext(ctx, network, srv.Listener.Addr().String())
			},
		}
	}

	var wg sync.WaitGroup
	for g := range 4 {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := range 25 {
				switch (id + i) % 4 {
				case 0:
					s.probeWithMode(s.ctx, i%3 == 0)
				case 1:
					s.InterfaceUpdated(s.ctx)
				case 2:
					s.ResetStats()
				case 3:
					c, _, err := dialSmart(s.ctx, s, "tcp", M.ParseSocksaddrHostPort(fmt.Sprintf("h%d.example", i%3), 443), func(ctx context.Context, ob adapter.Outbound) (net.Conn, error) {
						if offline.Load() {
							return nil, context.DeadlineExceeded
						}
						p1, p2 := net.Pipe()
						p2.Close()
						return p1, nil
					})
					if err == nil {
						c.Close()
					}
				}
			}
		}(g)
	}
	time.Sleep(40 * time.Millisecond)
	offline.Store(false)
	wg.Wait()

	// Final healthy reset + probe must converge cleanly with zero stale outage state.
	s.InterfaceUpdated(s.ctx)
	s.probeWithMode(s.ctx, true)
	if s.inOutageAtomic.Load() {
		t.Fatal("stale inTotalOutage remained after concurrent recovery")
	}
	if got := s.NowTag(); got == "" {
		t.Fatal("expected valid primary after concurrent recovery")
	}
}

func TestSmartSystemicOutageNotShadowedByFullRecentBuffer(t *testing.T) {
	s := smartTestPool(t, 3)
	a, b, c := s.nodes[0], s.nodes[1], s.nodes[2]
	now := time.Now()

	// Seed 7 recent prior-epoch failures from a single-node failover on node_1.
	s.mu.Lock()
	priorEpoch := s.okEpoch.Load()
	for i := range 7 {
		s.recent = append(s.recent, dialFailure{
			tag:     a.Tag(),
			key:     fmt.Sprintf("old%d.example", i),
			at:      now.Add(-time.Duration(7-i) * time.Second),
			okEpoch: priorEpoch,
		})
	}
	s.mu.Unlock()

	// Healthy traffic advances okEpoch before the cellular blackhole begins.
	s.recordNet(b, "healthy.example", 0, true, 30*time.Millisecond, true)
	if s.inOutageAtomic.Load() {
		t.Fatal("unexpected outage after healthy dial")
	}

	// Now a 1-way UDP blackhole hits node_2 and node_3 across 2 sites while len(s.recent) == 8.
	for _, item := range []struct {
		n   *smartNode
		key string
	}{
		{b, "site1.example"},
		{c, "site1.example"},
		{b, "site2.example"},
	} {
		f := &smartFlow{s: s, node: item.n, key: item.key, gen: 0, start: now.Add(-3 * time.Second), tcp: false}
		f.up.Store(1200)
		f.finish()
	}

	if !s.inOutageAtomic.Load() {
		t.Fatal("len(s.recent)==8 shadowed hasSystemicFailurePatternLocked and failed to engage total outage")
	}
	if b.failures != 0 || c.failures != 0 || !b.coolUntil.IsZero() || !c.coolUntil.IsZero() {
		t.Fatalf("healthy nodes penalized during shadowed outage: b=(%d,%v) c=(%d,%v)", b.failures, b.coolUntil, c.failures, c.coolUntil)
	}
}

func TestSmartHealthyUDPDownlinkAdvancesOkEpochAndPreventsFalseOutage(t *testing.T) {
	t.Run("udp_downlink_prevents_false_systemic_outage", func(t *testing.T) {
		s := smartTestPool(t, 3)
		a, b, c := s.nodes[0], s.nodes[1], s.nodes[2]
		now := time.Now()

		// Site 1 UDP fails on node_1, then healthy QUIC/UDP flow on node_3 receives real downlink.
		fFail1 := &smartFlow{s: s, node: a, key: "blocked1.example", gen: 0, start: now.Add(-3 * time.Second), tcp: false}
		fFail1.up.Store(1200)
		fFail1.finish()

		fHealthy1 := &smartFlow{s: s, node: c, key: "quic-ok1.example", gen: 0, start: now, tcp: false}
		fHealthy1.received(1024)
		fHealthy1.finish()

		// Unrelated site fails on node_2, then another healthy UDP flow receives downlink.
		fFail2 := &smartFlow{s: s, node: b, key: "blocked1.example", gen: 0, start: now.Add(-3 * time.Second), tcp: false}
		fFail2.up.Store(1200)
		fFail2.finish()

		fHealthy2 := &smartFlow{s: s, node: c, key: "quic-ok2.example", gen: 0, start: now, tcp: false}
		fHealthy2.received(2048)
		fHealthy2.finish()

		// node_1 fails a 2nd distinct site -> must not falsely enter total outage, and node_1 must be penalized.
		fFail3 := &smartFlow{s: s, node: a, key: "blocked2.example", gen: 0, start: now.Add(-3 * time.Second), tcp: false}
		fFail3.up.Store(1200)
		fFail3.finish()

		if s.inOutageAtomic.Load() {
			t.Fatal("healthy UDP downlink did not advance okEpoch; falsely entered total outage")
		}
		if a.failures == 0 || !time.Now().Before(a.coolUntil) {
			t.Fatalf("dead node_1 was not penalized despite healthy UDP traffic: failures=%d cool=%v", a.failures, a.coolUntil)
		}
	})

	t.Run("ongoing_stream_downlink_prevents_false_all_dial_outage_and_recovers", func(t *testing.T) {
		s := smartTestPool(t, 3)
		now := time.Now()

		// Open an ongoing active stream that already received its first byte earlier.
		stream := &smartFlow{s: s, node: s.nodes[2], key: "video.example", gen: 0, start: now.Add(-10 * time.Second), tcp: true}
		stream.received(4096)

		// Site 1 fails all candidates.
		_, _, err := dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("bad1.example:443"), func(context.Context, adapter.Outbound) (net.Conn, error) {
			return nil, context.DeadlineExceeded
		})
		if err == nil {
			t.Fatal("expected bad1 failure")
		}

		// Simulate >=1s elapsed since last throttled bump; ongoing stream receives more bytes -> advances okEpoch.
		s.lastOkEpochBumpNs.Store(time.Now().Add(-2 * time.Second).UnixNano())
		epochBefore := s.okEpoch.Load()
		stream.received(8192)
		if s.okEpoch.Load() <= epochBefore {
			t.Fatal("ongoing stream downlink after >=1s did not advance okEpoch")
		}

		// Site 2 fails all candidates -> must not falsely enter total outage because ongoing stream just proved downlink!
		_, _, err = dialSmart(t.Context(), s, "tcp", M.ParseSocksaddr("bad2.example:443"), func(context.Context, adapter.Outbound) (net.Conn, error) {
			return nil, context.DeadlineExceeded
		})
		if err == nil {
			t.Fatal("expected bad2 failure")
		}
		if s.inOutageAtomic.Load() {
			t.Fatal("ongoing stream downlink did not prevent false total outage on recordDialAllFailed")
		}

		// If outage does engage later, subsequent downlink on an already-open stream recovers it cleanly.
		s.mu.Lock()
		s.enterTotalOutageLocked(time.Now(), true)
		s.mu.Unlock()
		if !s.inOutageAtomic.Load() {
			t.Fatal("expected outage active")
		}
		stream.received(4096)
		if s.inOutageAtomic.Load() {
			t.Fatal("subsequent downlink bytes on an existing stream did not clear total outage")
		}
	})
}
