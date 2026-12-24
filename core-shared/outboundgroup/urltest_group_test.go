package outboundgroup

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type slowDialTestOutbound struct {
	outbound.Adapter
	dialDelay time.Duration
	dials     atomic.Int32
}

func newSlowDialTestOutbound(tag string, dialDelay time.Duration) *slowDialTestOutbound {
	return &slowDialTestOutbound{
		Adapter:   outbound.NewAdapter("test", tag, []string{N.NetworkTCP}, nil),
		dialDelay: dialDelay,
	}
}

func (o *slowDialTestOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	o.dials.Add(1)
	if o.dialDelay > 0 {
		select {
		case <-time.After(o.dialDelay):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return (&net.Dialer{}).DialContext(ctx, network, destination.String())
}

func (o *slowDialTestOutbound) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, context.DeadlineExceeded
}

func TestRegistryURLTestAndFallbackUseWarmOneRttProbes(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer server.Close()

	// Verify NewOutboundRegistry overrides built-in "urltest" with our 1-RTT URLTest.
	reg := NewOutboundRegistry()
	ctx := service.ContextWithPtr(context.Background(), urltest.NewHistoryStorage())
	rawURLTest, err := reg.CreateOutbound(ctx, nil, nil, "auto", C.TypeURLTest, &option.URLTestOutboundOptions{
		Outbounds: []string{"node-a"},
		URL:       server.URL + "/generate_204",
	})
	if err != nil {
		t.Fatalf("registry Create(urltest) failed: %v", err)
	}
	if _, ok := rawURLTest.(*URLTest); !ok {
		t.Fatalf("expected *outboundgroup.URLTest from registry, got %T", rawURLTest)
	}
	if _, ok := rawURLTest.(adapter.URLTestGroup); !ok {
		t.Fatalf("expected URLTest to implement adapter.URLTestGroup")
	}

	// Simulate a 220ms cold handshake while HTTP round-trip is ~1ms.
	// Both URLTestGroup and Fallback auto-checks must reuse 1 Keep-Alive connection and exclude dial overhead.
	slowA := newSlowDialTestOutbound("node-a", 220*time.Millisecond)
	slowB := newSlowDialTestOutbound("node-b", 220*time.Millisecond)
	history := urltest.NewHistoryStorage()
	ctx = service.ContextWithPtr(context.Background(), history)

	g, err := NewURLTestGroup(
		ctx,
		nil,
		nil,
		[]adapter.Outbound{slowA, slowB},
		server.URL+"/generate_204",
		time.Minute,
		50,
		10*time.Minute,
		false,
	)
	if err != nil {
		t.Fatalf("NewURLTestGroup failed: %v", err)
	}
	defer g.Close()

	delays, err := g.URLTest(context.Background())
	if err != nil {
		t.Fatalf("URLTest failed: %v", err)
	}
	for _, node := range []*slowDialTestOutbound{slowA, slowB} {
		ms, ok := delays[node.Tag()]
		if !ok || ms == 0 {
			t.Fatalf("missing delay for %s: %v", node.Tag(), delays)
		}
		if dials := node.dials.Load(); dials != 1 {
			t.Fatalf("%s: expected 1 warm Keep-Alive dial, got %d", node.Tag(), dials)
		}
		if ms >= 150 {
			t.Fatalf("%s: expected warm 1-RTT excluding 220ms dial, got %dms", node.Tag(), ms)
		}
		stored := history.LoadURLTestHistory(node.Tag())
		if stored == nil || stored.Delay != ms {
			t.Fatalf("%s: history mismatch: got %+v want %d", node.Tag(), stored, ms)
		}
	}

	// Verify Fallback uses the same 1-RTT URLTestOutbounds.
	slowC := newSlowDialTestOutbound("node-c", 220*time.Millisecond)
	fbHistory := urltest.NewHistoryStorage()
	fbCtx := service.ContextWithPtr(context.Background(), fbHistory)
	fb := &Fallback{
		Adapter:        outbound.NewAdapter(TypeFallback, "fb", []string{N.NetworkTCP}, []string{"node-c"}),
		ctx:            fbCtx,
		outbounds:      []adapter.Outbound{slowC},
		link:           server.URL + "/generate_204",
		interval:       time.Minute,
		idleTimeout:    10 * time.Minute,
		history:        fbHistory,
		closeCh:        make(chan struct{}),
	}
	defer fb.Close()
	fbDelays, err := fb.URLTest(context.Background())
	if err != nil {
		t.Fatalf("Fallback URLTest failed: %v", err)
	}
	if ms := fbDelays["node-c"]; ms == 0 || ms >= 150 {
		t.Fatalf("Fallback expected warm 1-RTT (<150ms), got %dms", ms)
	}
	if dials := slowC.dials.Load(); dials != 1 {
		t.Fatalf("Fallback expected 1 warm Keep-Alive dial, got %d", dials)
	}
}
