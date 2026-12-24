//go:build with_gvisor && with_tailscale

package agentmcp

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/protocol/tailscale"
	"github.com/sagernet/tailscale/client/local"
	"github.com/sagernet/tailscale/ipn"
	"github.com/sagernet/tailscale/ipn/ipnlocal"
	"github.com/sagernet/tailscale/ipn/ipnstate"
	"github.com/sagernet/tailscale/tailcfg"
	"github.com/sagernet/tailscale/tsnet"
)

func embedded(b *box.Box) *tailscale.Endpoint {
	if b != nil && b.Endpoint() != nil {
		for _, e := range b.Endpoint().Endpoints() {
			if t, ok := e.(*tailscale.Endpoint); ok {
				return t
			}
		}
	}
	return nil
}

func inspect(ctx context.Context, b *box.Box) (*ipnstate.Status, *local.Client, error) {
	ep := embedded(b)
	if ep == nil {
		return nil, nil, unavailable
	}
	lc, err := ep.Server().LocalClient()
	if err != nil {
		return nil, nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return nil, nil, unavailable
	}
	return st, lc, nil
}

func CheckTailnet(ctx context.Context, b *box.Box, port int) Status {
	st, _, err := inspect(ctx, b)
	if err != nil || st.BackendState != "Running" {
		return Status{}
	}
	if st.Self == nil || len(st.CertDomains) == 0 {
		return Status{TailscaleRunning: true}
	}
	return Status{
		Domain:           st.CertDomains[0],
		CertDomains:      st.CertDomains,
		FunnelAllowed:    httpsPort(port) && ipn.CheckFunnelAccess(uint16(port), st.Self) == nil,
		TailscaleRunning: true,
	}
}

func FunnelAllowed(ctx context.Context, b *box.Box, port int) bool {
	return CheckTailnet(ctx, b, port).FunnelAllowed
}

func TailscaleStatus(ctx context.Context, b *box.Box) (any, error) {
	st, _, err := inspect(ctx, b)
	if err != nil {
		return object{"running": false}, nil
	}
	peers := []object{}
	for _, p := range st.Peer {
		if p == nil || p.Expired || p.ShareeNode || !p.Online {
			continue
		}
		peers = append(peers, object{"id": p.ID, "dnsName": Label(p.DNSName), "ips": p.TailscaleIPs, "exitNode": p.ExitNode, "exitNodeOption": p.ExitNodeOption})
	}
	out := object{"running": st.BackendState == "Running", "backendState": st.BackendState, "certDomains": st.CertDomains, "peers": peers, "ips": st.TailscaleIPs}
	if st.Self != nil {
		out["dnsName"] = Label(st.Self.DNSName)
	}
	return out, nil
}

func TailscalePing(ctx context.Context, b *box.Box, peer string) (any, error) {
	ip, err := netip.ParseAddr(peer)
	if err != nil {
		return nil, ErrInvalid
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	st, lc, err := inspect(ctx, b)
	if err != nil {
		return nil, err
	}
	for _, p := range st.Peer {
		if p == nil || p.ShareeNode || p.Expired || !slices.Contains(p.TailscaleIPs, ip) {
			continue
		}
		res, err := lc.Ping(ctx, ip, tailcfg.PingDisco)
		if err != nil || res == nil || res.Err != "" {
			return nil, unavailable
		}
		return object{"latencyMs": res.LatencySeconds * 1000, "isDirect": res.Endpoint != "", "derpRegion": res.DERPRegionCode}, nil
	}
	return nil, ErrInvalid
}

type certFlight struct {
	done chan struct{}
	cert *tls.Certificate
	err  error
}

// certProvider calls LocalBackend.GetCertPEMWithValidity directly instead of
// /localapi/v0/cert/ (which is excluded on Android by Tailscale's !android
// build tag) and caches the parsed certificate in memory to avoid repeating
// PEM parsing or ACME calls on every TLS handshake. In-flight ACME fetches
// are single-flighted on parent so one caller timeout never aborts issuance.
type certProvider struct {
	parent     context.Context
	domain     string
	fetch      func(context.Context, string) (*ipnlocal.TLSCertKeyPair, error)
	logf       func(int, string)
	mu         sync.Mutex
	cert       *tls.Certificate
	expiry     time.Time
	retryAfter time.Time
	flight     *certFlight
}

func newCertProvider(parent context.Context, srv *tsnet.Server, domain string, logf func(int, string)) *certProvider {
	return &certProvider{
		parent: parent,
		domain: domain,
		fetch: func(ctx context.Context, d string) (*ipnlocal.TLSCertKeyPair, error) {
			lb := srv.ExportLocalBackend()
			if lb == nil {
				return nil, unavailable
			}
			return lb.GetCertPEMWithValidity(ctx, d, 0)
		},
		logf: logf,
	}
}

func (p *certProvider) fetchOnce() (*tls.Certificate, time.Time, error) {
	base := p.parent
	if base == nil {
		base = context.Background()
	}
	fetchCtx, cancel := context.WithTimeout(base, 45*time.Second)
	defer cancel()
	pair, err := p.fetch(fetchCtx, p.domain)
	if err != nil || pair == nil || len(pair.CertPEM) == 0 || len(pair.KeyPEM) == 0 {
		if p.logf != nil {
			p.logf(3, fmt.Sprintf("[agentmcp] TLS cert fetch failed: %s", sanitizeLogReason(err)))
		}
		if err != nil {
			return nil, time.Time{}, err
		}
		return nil, time.Time{}, unavailable
	}
	cert, err := tls.X509KeyPair(pair.CertPEM, pair.KeyPEM)
	if err != nil {
		if p.logf != nil {
			p.logf(3, "[agentmcp] TLS cert keypair parse failed")
		}
		return nil, time.Time{}, err
	}
	expiry := time.Now().Add(time.Hour)
	if len(cert.Certificate) > 0 {
		if leaf, err := x509.ParseCertificate(cert.Certificate[0]); err == nil {
			cert.Leaf = leaf
			expiry = leaf.NotAfter
		}
	}
	if p.logf != nil {
		p.logf(4, fmt.Sprintf("[agentmcp] TLS cert ready (cached=%v)", pair.Cached))
	}
	return &cert, expiry, nil
}

func (p *certProvider) startFlightLocked() *certFlight {
	if p.flight != nil {
		return p.flight
	}
	f := &certFlight{done: make(chan struct{})}
	p.flight = f
	go func() {
		cert, expiry, err := p.fetchOnce()
		p.mu.Lock()
		if err == nil && cert != nil {
			p.cert = cert
			p.expiry = expiry
			p.retryAfter = time.Time{}
		} else if p.cert != nil {
			// Back off background renewal retries while an existing valid cert can still serve handshakes.
			p.retryAfter = time.Now().Add(5 * time.Minute)
		}
		f.cert, f.err = cert, err
		if p.flight == f {
			p.flight = nil
		}
		p.mu.Unlock()
		close(f.done)
	}()
	return f
}

func (p *certProvider) get(ctx context.Context) (*tls.Certificate, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	now := time.Now()
	p.mu.Lock()
	if p.cert != nil && now.Before(p.expiry) {
		cert := p.cert
		if !now.Add(24*time.Hour).Before(p.expiry) && p.flight == nil && !now.Before(p.retryAfter) {
			_ = p.startFlightLocked()
		}
		p.mu.Unlock()
		return cert, nil
	}
	if ctx.Err() != nil {
		p.mu.Unlock()
		return nil, ctx.Err()
	}
	f := p.startFlightLocked()
	p.mu.Unlock()
	select {
	case <-f.done:
		return f.cert, f.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (p *certProvider) warm(ctx context.Context) {
	_, _ = p.get(ctx)
}

func (p *certProvider) tlsConfig() *tls.Config {
	return &tls.Config{
		MinVersion: tls.VersionTLS12,
		NextProtos: []string{"h2", "http/1.1"},
		GetCertificate: func(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
			if !strings.EqualFold(hello.ServerName, p.domain) {
				if p.logf != nil {
					p.logf(3, "[agentmcp] rejected TLS handshake: SNI mismatch")
				}
				return nil, unavailable
			}
			return p.get(hello.Context())
		},
	}
}

func checkPeer(lc *local.Client, suffix string) func(context.Context, string) bool {
	suffix = "." + strings.Trim(strings.ToLower(suffix), ".")
	return func(ctx context.Context, remote string) bool {
		ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		who, err := lc.WhoIs(ctx, remote)
		if err != nil || who == nil || who.Node == nil || who.Node.Expired || suffix == "." {
			return false
		}
		return strings.HasSuffix(strings.TrimSuffix(strings.ToLower(who.Node.Name), "."), suffix)
	}
}

func cleanupFunnel(lc *local.Client, hp ipn.HostPort) error {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	var err error
	// Re-read the configuration and ETag on each attempt. Concurrent changes to
	// other listeners must survive a failed conditional update.
	for range 3 {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		var sc *ipn.ServeConfig
		sc, err = lc.GetServeConfig(ctx)
		if err != nil {
			continue
		}
		if sc == nil || !sc.AllowFunnel[hp] {
			return nil
		}
		delete(sc.AllowFunnel, hp)
		if err = lc.SetServeConfig(ctx, sc); err == nil {
			return nil
		}
	}
	return err
}

type funnelServer interface {
	Up(context.Context) (*ipnstate.Status, error)
	ListenFunnel(string, string, ...tsnet.FunnelOption) (net.Listener, error)
}

func openFunnel(ctx context.Context, s funnelServer, lc *local.Client, addr, domain string, conf *tls.Config) (net.Listener, error) {
	// Preflight with the cancellable Up before tsnet's internal Background Up.
	st, err := s.Up(ctx)
	if err != nil || ctx.Err() != nil || st == nil || len(st.CertDomains) == 0 || st.CertDomains[0] != domain {
		return nil, unavailable
	}
	// The embedded node is exclusive to HacBox. Adopt this exact grant after
	// an interrupted shutdown. tsnet skips its close hook for existing grants.
	hp := ipn.HostPort(domain + addr)
	ln, err := s.ListenFunnel("tcp", addr, tsnet.FunnelOnly(), tsnet.FunnelTLSConfig(conf))
	if err != nil {
		return nil, errors.Join(err, cleanupFunnel(lc, hp))
	}
	return &funnelListener{Listener: ln, client: lc, hp: hp}, nil
}

func (m *Manager) watch(parent context.Context, b *box.Box, cfg Config) func() {
	ep := embedded(b)
	if ep == nil {
		return nil
	}
	var providerMu sync.Mutex
	var sharedProvider *certProvider
	getProvider := func(ctx context.Context, srv *tsnet.Server, domain string) *certProvider {
		providerMu.Lock()
		defer providerMu.Unlock()
		if sharedProvider == nil || sharedProvider.domain != domain {
			sharedProvider = newCertProvider(ctx, srv, domain, m.emitLog)
			go sharedProvider.warm(ctx)
		}
		return sharedProvider
	}
	return m.watchStatus(parent, ep.SubscribeTailscaleStatus, func(ctx context.Context, s *adapter.TailscaleEndpointStatus, kind string, port int) (net.Listener, func(context.Context, string) bool, error) {
		srv := ep.Server()
		lc, err := srv.LocalClient()
		if err != nil {
			return nil, nil, err
		}
		addr := ":" + strconv.Itoa(port)
		conf := getProvider(ctx, srv, s.CertDomains[0]).tlsConfig()
		if kind == "funnel" {
			ln, err := openFunnel(ctx, srv, lc, addr, s.CertDomains[0], conf)
			if err != nil {
				m.emitLog(3, fmt.Sprintf("[agentmcp] funnel bind port %d failed: %s", port, sanitizeLogReason(err)))
				return nil, nil, err
			}
			if fl, ok := ln.(*funnelListener); ok {
				fl.logf = m.emitLog
			}
			m.emitLog(4, fmt.Sprintf("[agentmcp] funnel listener active on port %d", port))
			return ln, nil, nil
		}
		ln, err := srv.Listen("tcp", addr)
		if err != nil {
			m.emitLog(3, fmt.Sprintf("[agentmcp] tailnet bind port %d failed: %s", port, sanitizeLogReason(err)))
			return nil, nil, err
		}
		m.emitLog(4, fmt.Sprintf("[agentmcp] tailnet listener active on port %d", port))
		return tls.NewListener(ln, conf), checkPeer(lc, s.MagicDNSSuffix), nil
	}, cfg, func(ctx context.Context) bool { return FunnelAllowed(ctx, b, cfg.FunnelPort) })
}

// The underlying TCP peer is the relay. Only the authenticated ingress
// connection metadata contains the original address. Never trust HTTP headers.
func funnelContext(ctx context.Context, c net.Conn) context.Context {
	var ip netip.Addr
	if secure, ok := c.(*tls.Conn); ok {
		c = secure.NetConn()
	}
	if ingress, ok := c.(*ipn.FunnelConn); ok {
		ip = ingress.Src.Addr().Unmap()
	}
	return context.WithValue(ctx, sourceKey{}, ip)
}

type funnelListener struct {
	net.Listener
	client *local.Client
	hp     ipn.HostPort
	logf   func(int, string)
	once   sync.Once
	err    error
}

func (l *funnelListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		if l.logf != nil && !errors.Is(err, net.ErrClosed) {
			l.logf(3, fmt.Sprintf("[agentmcp] funnel accept error: %s", sanitizeLogReason(err)))
		}
		return nil, err
	}
	if l.logf != nil {
		isFunnel := false
		if tc, ok := c.(*tls.Conn); ok {
			_, isFunnel = tc.NetConn().(*ipn.FunnelConn)
		}
		l.logf(4, fmt.Sprintf("[agentmcp] funnel accepted conn (ingress=%v)", isFunnel))
	}
	return c, nil
}

func (l *funnelListener) Close() error {
	// http.Server and the manager can both close the same listener. A second
	// close must never revoke a later listener's grant on the same port.
	l.once.Do(func() { l.err = errors.Join(l.Listener.Close(), cleanupFunnel(l.client, l.hp)) })
	return l.err
}
