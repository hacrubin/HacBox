//go:build with_gvisor && with_tailscale

package agentmcp

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"sync/atomic"
	"testing"

	"github.com/sagernet/tailscale/client/local"
	"github.com/sagernet/tailscale/ipn"
	"github.com/sagernet/tailscale/ipn/ipnstate"
	"github.com/sagernet/tailscale/tsnet"
)

func TestIngressSourceIsNotRelay(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	source := netip.MustParseAddrPort("192.0.2.7:14001")
	c := tls.Server(&ipn.FunnelConn{Conn: a, Src: source}, &tls.Config{MinVersion: tls.VersionTLS12})
	ctx := funnelContext(context.Background(), c)
	if ctx.Value(sourceKey{}) != source.Addr() {
		t.Fatal("using relay address for rate limits")
	}
	if funnelContext(context.Background(), a).Value(sourceKey{}).(netip.Addr).IsValid() {
		t.Fatal("unverified source")
	}
}

// The first Close emulates tsnet reporting a control-plane write failure.
// The recovery path must clear only this listener's entry, using the latest ETag.
type failingCleanup struct{ net.Listener }

func (l failingCleanup) Close() error {
	_ = l.Listener.Close()
	return errors.New("cleanup interrupted")
}

func TestFunnelCloseRetriesOnlyOwnedGrant(t *testing.T) {
	const mine ipn.HostPort = "mcp.example.invalid:8443"
	const another ipn.HostPort = "other.example.invalid:443"
	var updated atomic.Bool
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/localapi/v0/serve-config" {
			w.WriteHeader(404)
			return
		}
		if r.Method == "GET" {
			w.Header().Set("ETag", "current")
			_ = json.NewEncoder(w).Encode(ipn.ServeConfig{AllowFunnel: map[ipn.HostPort]bool{mine: true, another: true}})
			return
		}
		var sc ipn.ServeConfig
		if r.Method != "POST" || r.Header.Get("If-Match") != "current" || json.NewDecoder(r.Body).Decode(&sc) != nil || len(sc.AllowFunnel) != 1 || !sc.AllowFunnel[another] {
			w.WriteHeader(400)
			return
		}
		updated.Store(true)
	}))
	defer backend.Close()
	client := &local.Client{OmitAuth: true, Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
		if addr != "local-tailscaled.sock:80" {
			return nil, errors.New("unexpected dial")
		}
		return (&net.Dialer{}).DialContext(ctx, "tcp", backend.Listener.Addr().String())
	}}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	m := New(nil)
	l := m.serve(context.Background(), &funnelListener{Listener: failingCleanup{ln}, client: client, hp: mine}, "funnel", nil)
	l.close()
	if !updated.Load() {
		t.Fatal("missing or overbroad AllowFunnel cleanup")
	}
}

func TestTailnetPeerMustBelongToSameDomain(t *testing.T) {
	var peer atomic.Value
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"Node": map[string]any{"Name": peer.Load()}})
	}))
	defer backend.Close()
	client := &local.Client{OmitAuth: true, Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "tcp", backend.Listener.Addr().String())
	}}
	check := checkPeer(client, "team.example.invalid")
	for name, want := range map[string]bool{"peer.team.example.invalid.": true, "peer.other.example.invalid.": false, "pretendteam.example.invalid.": false} {
		peer.Store(name)
		if check(context.Background(), "192.0.2.1:5000") != want {
			t.Fatal("incorrect tailnet scope")
		}
	}
}

type testFunnelServer struct{ fail bool }

func (testFunnelServer) Up(context.Context) (*ipnstate.Status, error) {
	return &ipnstate.Status{CertDomains: []string{"mcp.example.invalid"}}, nil
}

func (f testFunnelServer) ListenFunnel(string, string, ...tsnet.FunnelOption) (net.Listener, error) {
	if f.fail {
		return nil, unavailable
	}
	// An adopted grant has no built-in tsnet cleanup hook.
	return net.Listen("tcp4", "127.0.0.1:0")
}

func TestFunnelAdoptsStaleGrant(t *testing.T) {
	const mine ipn.HostPort = "mcp.example.invalid:8443"
	const other ipn.HostPort = "mcp.example.invalid:443"
	for _, fail := range []bool{false, true} {
		var attempts atomic.Int32
		backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method == "GET" {
				tag := "old"
				if attempts.Load() > 0 {
					tag = "updated"
				}
				w.Header().Set("ETag", tag)
				_ = json.NewEncoder(w).Encode(ipn.ServeConfig{AllowFunnel: map[ipn.HostPort]bool{mine: true, other: true}})
				return
			}
			if attempts.Add(1) == 1 {
				w.WriteHeader(http.StatusPreconditionFailed)
				return
			}
			var sc ipn.ServeConfig
			if r.Header.Get("If-Match") != "updated" || json.NewDecoder(r.Body).Decode(&sc) != nil || len(sc.AllowFunnel) != 1 || !sc.AllowFunnel[other] {
				t.Error("wrong ETag or unrelated grant modified")
				w.WriteHeader(400)
			}
		}))
		client := &local.Client{OmitAuth: true, Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "tcp", backend.Listener.Addr().String())
		}}
		ln, err := openFunnel(context.Background(), testFunnelServer{fail}, client, ":8443", "mcp.example.invalid", &tls.Config{MinVersion: tls.VersionTLS12})
		if fail != (err != nil) {
			t.Fatal("incorrect handling of existing grant")
		}
		if !fail {
			if attempts.Load() != 0 || ln.Close() != nil || ln.Close() != nil {
				t.Fatal("listener lifecycle")
			}
		}
		backend.Close()
		if attempts.Load() != 2 {
			t.Fatal("cleanup must retry once with fresh config, even after bind failure")
		}
	}
}
