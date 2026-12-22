//go:build with_gvisor && with_tailscale

package agentmcp

import (
	"context"
	"crypto/tls"
	"errors"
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
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/tailscale/client/local"
	"github.com/sagernet/tailscale/ipn"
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
	if err != nil || st.BackendState != "Running" || st.Self == nil || len(st.CertDomains) == 0 {
		return Status{}
	}
	return Status{Domain: st.CertDomains[0], CertDomains: st.CertDomains, FunnelAllowed: httpsPort(port) && ipn.CheckFunnelAccess(uint16(port), st.Self) == nil}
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

func certificateTLS(b *box.Box, lc *local.Client, domain string) *tls.Config {
	// LocalClient caches a transport using sync.Once. Construct a fresh client
	// instead of copying the lock or mutating tsnet's shared Dial function.
	original := lc.Dial
	client := &local.Client{OmitAuth: lc.OmitAuth, UseSocketOnly: lc.UseSocketOnly, Socket: lc.Socket, Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
		if addr == "local-tailscaled.sock:80" {
			if original == nil {
				return nil, unavailable
			}
			return original(ctx, network, addr)
		}
		if b.Outbound() == nil || b.Outbound().Default() == nil {
			return nil, unavailable
		}
		return b.Outbound().Default().DialContext(ctx, network, M.ParseSocksaddr(addr))
	}}
	return &tls.Config{MinVersion: tls.VersionTLS12, NextProtos: []string{"h2", "http/1.1"}, GetCertificate: func(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
		if !strings.EqualFold(hello.ServerName, domain) {
			return nil, unavailable
		}
		return client.GetCertificate(hello)
	}}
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
	return m.watchStatus(parent, ep.SubscribeTailscaleStatus, func(ctx context.Context, s *adapter.TailscaleEndpointStatus, kind string, port int) (net.Listener, func(context.Context, string) bool, error) {
		srv := ep.Server()
		lc, err := srv.LocalClient()
		if err != nil {
			return nil, nil, err
		}
		addr := ":" + strconv.Itoa(port)
		conf := certificateTLS(b, lc, s.CertDomains[0])
		if kind == "funnel" {
			ln, err := openFunnel(ctx, srv, lc, addr, s.CertDomains[0], conf)
			return ln, nil, err
		}
		ln, err := srv.Listen("tcp", addr)
		if err != nil {
			return nil, nil, err
		}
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
	once   sync.Once
	err    error
}

func (l *funnelListener) Close() error {
	// http.Server and the manager can both close the same listener. A second
	// close must never revoke a later listener's grant on the same port.
	l.once.Do(func() { l.err = errors.Join(l.Listener.Close(), cleanupFunnel(l.client, l.hp)) })
	return l.err
}
