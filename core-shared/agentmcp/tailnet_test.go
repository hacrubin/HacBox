//go:build with_gvisor && with_tailscale

package agentmcp

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"errors"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/tailscale/client/local"
	"github.com/sagernet/tailscale/ipn"
	"github.com/sagernet/tailscale/ipn/ipnlocal"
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

func makeSelfSignedPair(t *testing.T, domain string) *ipnlocal.TLSCertKeyPair {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: domain},
		DNSNames:     []string{domain},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(72 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	return &ipnlocal.TLSCertKeyPair{
		CertPEM: pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
		KeyPEM:  pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}),
		Cached:  true,
	}
}

func TestCertProviderCachesAndChecksSNI(t *testing.T) {
	const domain = "mcp.example.invalid"
	pair := makeSelfSignedPair(t, domain)
	var calls atomic.Int32
	p := &certProvider{
		domain: domain,
		fetch: func(_ context.Context, got string) (*ipnlocal.TLSCertKeyPair, error) {
			if got != domain {
				return nil, errors.New("unexpected domain")
			}
			calls.Add(1)
			return pair, nil
		},
	}
	cfg := p.tlsConfig()
	if _, err := cfg.GetCertificate(&tls.ClientHelloInfo{ServerName: "other.example.invalid"}); err == nil {
		t.Fatal("expected SNI mismatch rejection")
	}
	if calls.Load() != 0 {
		t.Fatalf("unexpected fetch on SNI mismatch: %d", calls.Load())
	}
	c1, err := cfg.GetCertificate(&tls.ClientHelloInfo{ServerName: domain})
	if err != nil || c1 == nil {
		t.Fatalf("first GetCertificate failed: %v", err)
	}
	c2, err := cfg.GetCertificate(&tls.ClientHelloInfo{ServerName: "MCP.EXAMPLE.INVALID"})
	if err != nil || c2 != c1 {
		t.Fatalf("expected cached cert reuse, err=%v", err)
	}
	if calls.Load() != 1 {
		t.Fatalf("expected single backend fetch, got %d", calls.Load())
	}
}

func TestCertProviderCallerCancelDoesNotAbortACME(t *testing.T) {
	const domain = "mcp.example.invalid"
	pair := makeSelfSignedPair(t, domain)
	started := make(chan struct{})
	release := make(chan struct{})
	var calls atomic.Int32
	parent, cancelParent := context.WithCancel(context.Background())
	defer cancelParent()
	p := &certProvider{
		parent: parent,
		domain: domain,
		fetch: func(ctx context.Context, _ string) (*ipnlocal.TLSCertKeyPair, error) {
			calls.Add(1)
			close(started)
			select {
			case <-release:
				return pair, nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		},
	}
	caller1, cancel1 := context.WithCancel(context.Background())
	errCh := make(chan error, 1)
	go func() {
		_, err := p.get(caller1)
		errCh <- err
	}()
	<-started
	cancel1()
	if err := <-errCh; !errors.Is(err, context.Canceled) {
		t.Fatalf("expected caller1 cancel, got %v", err)
	}
	close(release)
	cert, err := p.get(context.Background())
	if err != nil || cert == nil {
		t.Fatalf("expected second caller to reuse completed ACME fetch, err=%v", err)
	}
	if calls.Load() != 1 {
		t.Fatalf("expected single ACME call across caller timeout, got %d", calls.Load())
	}
}

func TestTLSServeTimeoutsCoverColdACME(t *testing.T) {
	m := New(nil)
	for _, tc := range []struct {
		kind    string
		minHead time.Duration
	}{
		{"local", 15 * time.Second},
		{"tailnet", 50 * time.Second},
		{"funnel", 50 * time.Second},
	} {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		l := m.serve(context.Background(), ln, tc.kind, nil)
		if l.server.ReadHeaderTimeout < tc.minHead {
			l.close()
			t.Fatalf("%s ReadHeaderTimeout=%v < %v", tc.kind, l.server.ReadHeaderTimeout, tc.minHead)
		}
		l.close()
	}
}

func TestCertProviderServesStillValidCertDuringRenewalFailureWithBackoff(t *testing.T) {
	var calls atomic.Int32
	done := make(chan struct{}, 4)
	existing := &tls.Certificate{}
	p := &certProvider{
		parent: context.Background(),
		domain: "node.example.ts.net",
		cert:   existing,
		expiry: time.Now().Add(6 * time.Hour), // inside 24h proactive renewal window, still valid
		fetch: func(context.Context, string) (*ipnlocal.TLSCertKeyPair, error) {
			calls.Add(1)
			done <- struct{}{}
			return nil, errors.New("temporary acme failure")
		},
	}
	cert1, err := p.get(context.Background())
	if err != nil || cert1 != existing {
		t.Fatalf("expected existing valid cert returned immediately, cert=%v err=%v", cert1, err)
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("expected background proactive renewal attempt")
	}
	// Wait briefly for flight completion and backoff recording.
	for i := 0; i < 40; i++ {
		p.mu.Lock()
		active := p.flight != nil
		p.mu.Unlock()
		if !active {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	cert2, err := p.get(context.Background())
	if err != nil || cert2 != existing {
		t.Fatalf("expected existing valid cert during backoff, cert=%v err=%v", cert2, err)
	}
	if calls.Load() != 1 {
		t.Fatalf("expected backoff to suppress immediate retry, got %d calls", calls.Load())
	}
}
