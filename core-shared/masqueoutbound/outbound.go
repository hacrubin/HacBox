//go:build with_quic && with_gvisor

package masqueoutbound

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/waiter"
	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/quic-go/quicvarint"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	congestion_meta1 "github.com/sagernet/sing-quic/congestion_meta1"
	congestion_meta2 "github.com/sagernet/sing-quic/congestion_meta2"
	tun "github.com/sagernet/sing-tun"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"golang.org/x/net/http2"
)

const (
	TypeMasque = "masque"

	DefaultCloudflareSNI = "consumer-masque.cloudflareclient.com"
	DefaultCloudflareURI = "https://cloudflareaccess.com"
	DefaultMTU           = 1280

	// MinInitialPacketSize matches usque's minimum QUIC packet size so a full
	// 1280-byte tunnel packet plus QUIC/HTTP3/context-ID framing fits in one
	// DATAGRAM frame before PMTUD grows the path MTU.
	MinInitialPacketSize uint16 = 1350

	// cloudflareConnectionIDLength matches usque and mihomo; shorter default CIDs
	// cause Cloudflare's QUIC edge to occasionally emit PROTOCOL_VIOLATION.
	cloudflareConnectionIDLength = 20

	capsuleTypeDatagram http3.CapsuleType = 0x00

	ipv4MinHeaderLen = 20
	ipv6HeaderLen    = 40
	minIPv4MTU       = 576
	minIPv6MTU       = 1280
)

// OutboundOptions configures an RFC 9484 CONNECT-IP over HTTP/3 or HTTP/2 MASQUE outbound
// (compatible with Cloudflare WARP MASQUE and standard RFC 9484 CONNECT-IP servers).
type OutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	PrivateKey        string                           `json:"private_key,omitempty"`
	PublicKey         string                           `json:"public_key,omitempty"`
	LocalAddress      badoption.Listable[netip.Prefix] `json:"local_address,omitempty"`
	URI               string                           `json:"uri,omitempty"`
	MTU               uint32                           `json:"mtu,omitempty"`
	Transport         string                           `json:"transport,omitempty"` // "" / "h3" (default) | "h2"
	KeepAlivePeriod   int                              `json:"keepalive_period,omitempty"`
	CongestionControl string                           `json:"congestion_control,omitempty"`
	Network           option.NetworkList               `json:"network,omitempty"`
	option.OutboundTLSOptionsContainer
}

// RegisterOutbound registers the "masque" outbound type on sing-box's outbound registry.
func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[OutboundOptions](registry, TypeMasque, NewOutbound)
}

var (
	_ adapter.Outbound                = (*Outbound)(nil)
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
)

type dialAttempt struct {
	done   chan struct{}
	cancel context.CancelFunc
	err    error
}

type Outbound struct {
	outbound.Adapter
	ctx               context.Context
	logger            logger.ContextLogger
	dialer            N.Dialer
	dnsRouter         adapter.DNSRouter
	queryOpts         adapter.DNSQueryOptions
	serverAddr        M.Socksaddr
	tlsConfig         *tls.Config
	connectURI        string
	mtu               uint32
	transport         string // "h3" or "h2"
	keepAlive         time.Duration
	localAddresses    []netip.Prefix
	congestionControl string

	mu      sync.Mutex
	tunnel  *masqueTunnel
	dialing *dialAttempt
	closed  bool
}

func resolveMasqueSNI(rawSNI, server, publicKey string) string {
	sni := strings.TrimSpace(rawSNI)
	// RFC 6066 forbids IP literals in TLS SNI; ignore accidentally populated IP SNI.
	if sni != "" && !M.ParseAddr(sni).IsValid() {
		return sni
	}
	if strings.TrimSpace(publicKey) != "" {
		return DefaultCloudflareSNI
	}
	srv := strings.TrimSpace(server)
	if srv != "" && !M.ParseAddr(srv).IsValid() {
		return srv
	}
	return ""
}

func normalizeMasqueTransport(raw string) (string, error) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", "h3", "http3", "quic":
		return "h3", nil
	case "h2", "http2":
		return "h2", nil
	default:
		return "", E.New("masque: unsupported transport ", raw)
	}
}

func NewOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	if strings.TrimSpace(options.Server) == "" {
		return nil, E.New("masque: missing server")
	}
	if options.ServerPort == 0 {
		options.ServerPort = 2408
	}

	transport, err := normalizeMasqueTransport(options.Transport)
	if err != nil {
		return nil, err
	}

	localAddrs := []netip.Prefix(options.LocalAddress)
	if len(localAddrs) == 0 {
		localAddrs = []netip.Prefix{netip.MustParsePrefix("172.16.0.2/32")}
	}
	mtu := options.MTU
	if mtu == 0 {
		mtu = DefaultMTU
	}

	connectURI := strings.TrimSpace(options.URI)
	if connectURI == "" {
		connectURI = DefaultCloudflareURI
	}
	if _, err := url.Parse(connectURI); err != nil {
		return nil, E.Cause(err, "masque: invalid uri")
	}

	var rawSNI string
	var insecure bool
	if options.TLS != nil {
		rawSNI = options.TLS.ServerName
		insecure = options.TLS.Insecure
	}
	sni := resolveMasqueSNI(rawSNI, options.Server, options.PublicKey)

	tlsCfg, err := buildMasqueTLSConfig(options.PrivateKey, options.PublicKey, sni, insecure, options.TLS)
	if err != nil {
		return nil, err
	}

	keepAlive := 30 * time.Second
	if options.KeepAlivePeriod > 0 {
		keepAlive = time.Duration(options.KeepAlivePeriod) * time.Second
	}

	outboundDialer, err := dialer.NewWithOptions(dialer.Options{
		Context:          ctx,
		Options:          options.DialerOptions,
		RemoteIsDomain:   options.ServerIsDomain(),
		ResolverOnDetour: true,
	})
	if err != nil {
		return nil, err
	}

	dnsRouter := service.FromContext[adapter.DNSRouter](ctx)
	var queryOpts adapter.DNSQueryOptions
	if rd, ok := outboundDialer.(dialer.ResolveDialer); ok {
		queryOpts = rd.QueryOptions()
	}

	networks := options.Network.Build()
	if len(networks) == 0 {
		networks = []string{N.NetworkTCP, N.NetworkUDP}
	}

	return &Outbound{
		Adapter:           outbound.NewAdapterWithDialerOptions(TypeMasque, tag, networks, options.DialerOptions),
		ctx:               ctx,
		logger:            logger,
		dialer:            outboundDialer,
		dnsRouter:         dnsRouter,
		queryOpts:         queryOpts,
		serverAddr:        options.ServerOptions.Build(),
		tlsConfig:         tlsCfg,
		connectURI:        connectURI,
		mtu:               mtu,
		transport:         transport,
		keepAlive:         keepAlive,
		localAddresses:    localAddrs,
		congestionControl: options.CongestionControl,
	}, nil
}

func (h *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	scope.Add(h.Close)
	return nil
}

func (h *Outbound) Close() error {
	h.resetTunnel(true)
	return nil
}

func (h *Outbound) InterfaceUpdated(_ context.Context) {
	h.resetTunnel(false)
}

func (h *Outbound) resetTunnel(closing bool) {
	h.mu.Lock()
	h.closed = h.closed || closing
	t, attempt := h.tunnel, h.dialing
	h.tunnel, h.dialing = nil, nil
	h.mu.Unlock()
	if attempt != nil {
		attempt.cancel()
	}
	if t != nil {
		t.close()
	}
}

// Share the handshake, not the first caller's lifetime. Recheck the published
// tunnel under the lock because the network may change as a waiter wakes up.
func (h *Outbound) ensureTunnel(ctx context.Context) (*masqueTunnel, error) {
	for {
		h.mu.Lock()
		if h.closed {
			h.mu.Unlock()
			return nil, net.ErrClosed
		}
		if h.tunnel != nil && h.tunnel.active() {
			t := h.tunnel
			h.mu.Unlock()
			return t, nil
		}
		attempt := h.dialing
		if attempt == nil {
			dialCtx, cancel := context.WithTimeout(h.ctx, 20*time.Second)
			attempt = &dialAttempt{done: make(chan struct{}), cancel: cancel}
			h.dialing = attempt
			old := h.tunnel
			h.tunnel = nil
			go h.connectTunnel(dialCtx, attempt, old)
		}
		h.mu.Unlock()
		select {
		case <-attempt.done:
			if attempt.err != nil {
				return nil, attempt.err
			}
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
}

func (h *Outbound) connectTunnel(ctx context.Context, attempt *dialAttempt, old *masqueTunnel) {
	defer attempt.cancel()
	if old != nil {
		old.close()
	}
	t, err := h.dialTunnel(ctx)
	h.finishDial(ctx, attempt, t, err)
}

func (h *Outbound) finishDial(ctx context.Context, attempt *dialAttempt, t *masqueTunnel, err error) {
	h.mu.Lock()
	switch {
	case h.closed:
		err = net.ErrClosed
	case h.dialing != attempt:
		err = context.Canceled
	case ctx.Err() != nil:
		err = ctx.Err()
	case err == nil:
		h.tunnel = t
	}
	if h.dialing == attempt {
		h.dialing = nil
	}
	attempt.err = err
	close(attempt.done)
	h.mu.Unlock()
	if err != nil && t != nil {
		t.close()
	}
}

func (h *Outbound) dialTunnel(ctx context.Context) (*masqueTunnel, error) {
	if h.transport == "h2" {
		return h.dialTunnelH2(ctx)
	}
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		t, err := h.dialTunnelH3(ctx)
		if err == nil {
			return t, nil
		}
		if isTLSAccessDenied(err) {
			return nil, E.Cause(err, "masque: TLS client key rejected (verify key enrollment)")
		}
		lastErr = err
		if !isRetryableHTTP3ConnectFailure(err) {
			break
		}
	}
	return nil, lastErr
}

func isTLSAccessDenied(err error) bool {
	if err == nil {
		return false
	}
	return strings.Contains(strings.ToLower(err.Error()), "tls: access denied")
}

func isRetryableHTTP3ConnectFailure(err error) bool {
	if err == nil {
		return false
	}
	msg := err.Error()
	return strings.Contains(msg, "PROTOCOL_VIOLATION")
}

// connectedPacketConn adapts a connected packet-oriented net.Conn to net.PacketConn
// so quic.Transport can enforce ConnectionIDLength=20 even over sing-box detours.
type connectedPacketConn struct {
	net.Conn
	remoteAddr net.Addr
}

func (c *connectedPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, err := c.Conn.Read(p)
	return n, c.remoteAddr, err
}

func (c *connectedPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	return c.Conn.Write(p)
}

func (h *Outbound) openQUICPacketConn(ctx context.Context) (net.PacketConn, net.Addr, error) {
	dialCtx := adapter.ContextForMultiplexSession(ctx)
	// Prefer a raw unconnected *net.UDPConn when the server is already an IP so
	// quic-go enables DF/DPLPMTUD/ECN/GSO optimizations directly on the socket.
	if h.serverAddr.IsIP() {
		if pc, err := h.dialer.ListenPacket(dialCtx, h.serverAddr); err == nil {
			if udpConn, ok := pc.(*net.UDPConn); ok {
				remote := &net.UDPAddr{
					IP:   h.serverAddr.Addr.Unmap().AsSlice(),
					Port: int(h.serverAddr.Port),
				}
				return udpConn, remote, nil
			}
			_ = pc.Close()
		}
	}
	rawConn, err := h.dialer.DialContext(dialCtx, N.NetworkUDP, h.serverAddr)
	if err != nil {
		return nil, nil, E.Cause(err, "masque: dial UDP")
	}
	remote := rawConn.RemoteAddr()
	if remote == nil {
		remote = &net.UDPAddr{IP: net.IPv4zero, Port: int(h.serverAddr.Port)}
	}
	return &connectedPacketConn{Conn: rawConn, remoteAddr: remote}, remote, nil
}

func (h *Outbound) initialQUICPacketSize() uint16 {
	size := MinInitialPacketSize
	if need := int(h.mtu) + 70; need > int(size) {
		if need > 1452 {
			need = 1452
		}
		size = uint16(need)
	}
	return size
}

func (h *Outbound) dialTunnelH3(ctx context.Context) (*masqueTunnel, error) {
	pc, remoteAddr, err := h.openQUICPacketConn(ctx)
	if err != nil {
		return nil, err
	}

	qtr := &quic.Transport{
		Conn:               pc,
		ConnectionIDLength: cloudflareConnectionIDLength,
	}
	qCfg := &quic.Config{
		EnableDatagrams:         true,
		InitialPacketSize:       h.initialQUICPacketSize(),
		KeepAlivePeriod:         h.keepAlive,
		MaxIdleTimeout:          60 * time.Second,
		HandshakeIdleTimeout:    10 * time.Second,
		DisablePathMTUDiscovery: false,
	}
	quicConn, err := qtr.Dial(ctx, remoteAddr, h.tlsConfig.Clone(), qCfg)
	if err != nil {
		_ = qtr.Close()
		_ = pc.Close()
		return nil, E.Cause(err, "masque: QUIC handshake")
	}
	applyCongestionControl(quicConn, h.congestionControl)

	h3Tr := &http3.Transport{
		EnableDatagrams: true,
		AdditionalSettings: map[uint64]uint64{
			0x276: 1, // SETTINGS_H3_DATAGRAM_00 for Cloudflare WARP compatibility
		},
		DisableCompression: true,
	}
	cleanupEarly := func(reason string) {
		_ = h3Tr.Close()
		_ = quicConn.CloseWithError(0, reason)
		_ = qtr.Close()
		_ = pc.Close()
	}

	h3Client := h3Tr.NewClientConn(quicConn)
	select {
	case <-h3Client.ReceivedSettings():
	case <-ctx.Done():
		cleanupEarly("cancelled")
		return nil, ctx.Err()
	case <-quicConn.Context().Done():
		cleanupEarly("quic closed")
		return nil, context.Cause(quicConn.Context())
	}

	parsedURI, err := url.Parse(h.connectURI)
	if err != nil {
		cleanupEarly("bad uri")
		return nil, err
	}
	if parsedURI.Path == "" {
		parsedURI.Path = "/"
	}

	// OpenRequestStream only bounds stream creation. Interrupt pending header
	// I/O too, but detach the established tunnel from the handshake timeout.
	stopHandshake := context.AfterFunc(ctx, func() {
		_ = quicConn.CloseWithError(0, "CONNECT-IP cancelled")
	})
	defer stopHandshake()
	protos := connectIPProtocols(parsedURI, h.tlsConfig.ServerName)
	var (
		reqStream  *http3.RequestStream
		lastProto  string
		lastStatus int
	)
	for idx, proto := range protos {
		s, err := h3Client.OpenRequestStream(ctx)
		if err != nil {
			cleanupEarly("open stream failed")
			return nil, E.Cause(err, "masque: open HTTP/3 request stream")
		}
		req := &http.Request{
			Method: http.MethodConnect,
			Proto:  proto,
			URL:    parsedURI,
			Host:   parsedURI.Host,
			Header: http.Header{
				http3.CapsuleProtocolHeader: []string{"?1"},
				"User-Agent":                []string{""},
			},
		}
		if err := s.SendRequestHeader(req); err != nil {
			_ = s.Close()
			cleanupEarly("send CONNECT-IP failed")
			return nil, E.Cause(err, "masque: send CONNECT-IP header")
		}
		resp, err := s.ReadResponse()
		if err != nil {
			_ = s.Close()
			cleanupEarly("read CONNECT-IP response failed")
			return nil, E.Cause(err, "masque: read CONNECT-IP response")
		}
		if resp.StatusCode >= 200 && resp.StatusCode <= 299 {
			reqStream = s
			break
		}
		lastProto = proto
		lastStatus = resp.StatusCode
		_ = s.Close()
		if idx+1 < len(protos) && shouldRetryConnectIPProto(resp.StatusCode) {
			continue
		}
		cleanupEarly("connect-ip rejected")
		return nil, fmt.Errorf("masque: %s rejected with HTTP %d", lastProto, lastStatus)
	}
	if reqStream == nil {
		cleanupEarly("connect-ip rejected")
		return nil, fmt.Errorf("masque: %s rejected with HTTP %d", lastProto, lastStatus)
	}

	if !stopHandshake() {
		cleanupEarly("CONNECT-IP cancelled")
		return nil, ctx.Err()
	}
	useDatagrams := quicConn.ConnectionState().SupportsDatagrams.Remote && h3Client.Settings().EnableDatagrams
	t, err := newMasqueH3Tunnel(h.mtu, h.localAddresses, pc, qtr, quicConn, h3Tr, reqStream, useDatagrams)
	if err != nil {
		_ = reqStream.Close()
		cleanupEarly("netstack init failed")
		return nil, err
	}
	return t, nil
}

func authorityWithDefaultPort(u *url.URL, defaultPort string) string {
	if u == nil {
		return ""
	}
	if u.Port() != "" {
		return u.Host
	}
	host := u.Hostname()
	if host == "" {
		return u.Host
	}
	return net.JoinHostPort(host, defaultPort)
}

func (h *Outbound) dialTunnelH2(ctx context.Context) (*masqueTunnel, error) {
	rawConn, err := h.dialer.DialContext(adapter.ContextForMultiplexSession(ctx), N.NetworkTCP, h.serverAddr)
	if err != nil {
		return nil, E.Cause(err, "masque: dial TCP")
	}

	tlsCfg := h.tlsConfig.Clone()
	tlsCfg.NextProtos = []string{"h2"}
	tlsConn := tls.Client(rawConn, tlsCfg)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = rawConn.Close()
		if isTLSAccessDenied(err) {
			return nil, E.Cause(err, "masque: TLS client key rejected (verify key enrollment)")
		}
		return nil, E.Cause(err, "masque: HTTP/2 TLS handshake")
	}

	h2Tr := &http2.Transport{
		DisableCompression: true,
		ReadIdleTimeout:    h.keepAlive,
		PingTimeout:        15 * time.Second,
	}
	cc, err := h2Tr.NewClientConn(tlsConn)
	if err != nil {
		_ = tlsConn.Close()
		return nil, E.Cause(err, "masque: create HTTP/2 client conn")
	}

	parsedURI, err := url.Parse(h.connectURI)
	if err != nil {
		_ = cc.Close()
		_ = tlsConn.Close()
		return nil, err
	}

	// Disconnect request context from the dial context once RoundTrip returns so
	// dial timeout cancellation does not terminate the established HTTP/2 tunnel.
	reqCtx, reqCancel := context.WithCancel(context.Background())
	pr, pw := io.Pipe()
	req, err := http.NewRequestWithContext(reqCtx, http.MethodConnect, parsedURI.String(), pr)
	if err != nil {
		reqCancel()
		_ = pr.Close()
		_ = pw.Close()
		_ = cc.Close()
		_ = tlsConn.Close()
		return nil, E.Cause(err, "masque: build HTTP/2 CONNECT request")
	}
	req.Host = authorityWithDefaultPort(parsedURI, "443")
	req.ContentLength = -1
	cfH2 := isCloudflareMasque(parsedURI, h.tlsConfig.ServerName)
	req.Header = http.Header{
		"User-Agent": []string{""},
	}
	if cfH2 {
		req.Header.Set("cf-connect-proto", "cf-connect-ip")
		req.Header.Set("pq-enabled", "false")
	} else {
		req.Header.Set(":protocol", "connect-ip")
		req.Header.Set(http3.CapsuleProtocolHeader, "?1")
	}

	stopCancel := context.AfterFunc(ctx, reqCancel)
	resp, err := cc.RoundTrip(req)
	// If cancellation already won the race with response headers, discard the
	// response before building the IP stack around a cancelled request.
	if !stopCancel() && err == nil {
		_ = resp.Body.Close()
		err = ctx.Err()
	}
	if err != nil {
		reqCancel()
		_ = pr.Close()
		_ = pw.Close()
		_ = cc.Close()
		_ = tlsConn.Close()
		return nil, E.Cause(err, "masque: HTTP/2 CONNECT-IP handshake")
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		reqCancel()
		_ = pr.Close()
		_ = pw.Close()
		_ = resp.Body.Close()
		_ = cc.Close()
		_ = tlsConn.Close()
		return nil, fmt.Errorf("masque: HTTP/2 CONNECT-IP rejected with HTTP %d", resp.StatusCode)
	}

	t, err := newMasqueH2Tunnel(h.mtu, h.localAddresses, tlsConn, cc, pw, resp.Body, reqCancel, cfH2)
	if err != nil {
		reqCancel()
		_ = pw.Close()
		_ = resp.Body.Close()
		_ = cc.Close()
		_ = tlsConn.Close()
		return nil, err
	}
	return t, nil
}

func isCloudflareMasque(parsedURI *url.URL, sni string) bool {
	if parsedURI != nil {
		host := strings.ToLower(strings.TrimSuffix(parsedURI.Hostname(), "."))
		if host == "cloudflareaccess.com" || strings.HasSuffix(host, ".cloudflareaccess.com") ||
			host == "cloudflareclient.com" || strings.HasSuffix(host, ".cloudflareclient.com") {
			return true
		}
	}
	s := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(sni), "."))
	return s == "cloudflareclient.com" || strings.HasSuffix(s, ".cloudflareclient.com") ||
		s == "cloudflareaccess.com" || strings.HasSuffix(s, ".cloudflareaccess.com")
}

// connectIPProtocols returns the ordered HTTP/3 extended CONNECT :protocol tokens to try.
// Cloudflare WARP requires "cf-connect-ip" (rejecting RFC 9484 "connect-ip" with HTTP 403),
// while standard RFC 9484 MASQUE servers expect "connect-ip".
func connectIPProtocols(parsedURI *url.URL, sni string) [2]string {
	if isCloudflareMasque(parsedURI, sni) {
		return [2]string{"cf-connect-ip", "connect-ip"}
	}
	return [2]string{"connect-ip", "cf-connect-ip"}
}

func shouldRetryConnectIPProto(statusCode int) bool {
	return statusCode == http.StatusBadRequest ||
		statusCode == http.StatusForbidden ||
		statusCode == http.StatusMethodNotAllowed ||
		statusCode == http.StatusNotImplemented
}

func (h *Outbound) resolveDest(ctx context.Context, dst M.Socksaddr, t *masqueTunnel) (M.Socksaddr, error) {
	if dst.IsIP() {
		return dst, nil
	}
	var (
		addrs []netip.Addr
		err   error
	)
	if h.dnsRouter != nil {
		addrs, err = h.dnsRouter.Lookup(ctx, dst.Fqdn, h.queryOpts)
		if err != nil {
			return M.Socksaddr{}, E.Cause(err, "masque: resolve ", dst.Fqdn)
		}
		if len(addrs) == 0 {
			return M.Socksaddr{}, E.Cause(errors.New("no IP records"), "masque: resolve ", dst.Fqdn)
		}
	} else {
		addrs, err = net.DefaultResolver.LookupNetIP(ctx, "ip", dst.Fqdn)
		if err != nil || len(addrs) == 0 {
			if err == nil {
				err = errors.New("no IP records")
			}
			return M.Socksaddr{}, E.Cause(err, "masque: resolve ", dst.Fqdn)
		}
	}
	for _, a := range addrs {
		a = a.Unmap()
		if a.Is4() && t.inet4Addr.IsValid() {
			return M.Socksaddr{Addr: a, Port: dst.Port}, nil
		}
		if a.Is6() && t.inet6Addr.IsValid() {
			return M.Socksaddr{Addr: a, Port: dst.Port}, nil
		}
	}
	return M.Socksaddr{Addr: addrs[0].Unmap(), Port: dst.Port}, nil
}

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	h.logger.InfoContext(ctx, "outbound connection to ", destination)
	t, err := h.ensureTunnel(ctx)
	if err != nil {
		return nil, err
	}
	resolved, err := h.resolveDest(ctx, destination, t)
	if err != nil {
		return nil, err
	}
	return t.dial(ctx, network, resolved)
}

func (h *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	h.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	t, err := h.ensureTunnel(ctx)
	if err != nil {
		return nil, err
	}
	isV6 := destination.IsIPv6()
	if !destination.IsIP() {
		isV6 = !t.inet4Addr.IsValid() && t.inet6Addr.IsValid()
	}
	return t.listenPacket(isV6)
}

// masqueTunnel couples a gVisor userspace IP stack to an HTTP/3 or HTTP/2 CONNECT-IP stream.
type masqueTunnel struct {
	mtu          uint32
	ipStack      *stack.Stack
	dispatcherMu sync.RWMutex
	dispatcher   stack.NetworkDispatcher
	inet4Addr    netip.Addr
	inet6Addr    netip.Addr

	// HTTP/3 fields
	packetConn   net.PacketConn
	quicTr       *quic.Transport
	quicConn     *quic.Conn
	h3Tr         *http3.Transport
	reqStream    *http3.RequestStream
	useDatagrams bool

	// HTTP/2 fields
	h2Mode   bool
	h2RawIP  bool
	h2Conn   net.Conn
	h2Client *http2.ClientConn
	h2Writer *io.PipeWriter
	h2Reader io.ReadCloser
	h2Cancel context.CancelFunc

	writeMu     sync.Mutex
	closed      chan struct{}
	closeOnce   sync.Once
	cleanupDone chan struct{}
}

func initMasqueStack(t *masqueTunnel, addrs []netip.Prefix) error {
	ipStack, err := tun.NewGVisorStackWithOptions((*masqueLinkEndpoint)(t), stack.NICOptions{}, true)
	if err != nil {
		return err
	}
	for _, prefix := range addrs {
		addr := prefix.Addr().Unmap()
		protoAddr := tcpip.ProtocolAddress{
			AddressWithPrefix: tcpip.AddressWithPrefix{
				Address:   tun.AddressFromAddr(addr),
				PrefixLen: prefix.Bits(),
			},
		}
		if addr.Is4() {
			t.inet4Addr = addr
			protoAddr.Protocol = ipv4.ProtocolNumber
		} else {
			t.inet6Addr = addr
			protoAddr.Protocol = ipv6.ProtocolNumber
		}
		if gErr := ipStack.AddProtocolAddress(tun.DefaultNIC, protoAddr, stack.AddressProperties{}); gErr != nil {
			ipStack.Close()
			return E.New("masque: add local address ", prefix, ": ", gErr.String())
		}
	}
	t.cleanupDone = make(chan struct{})
	t.ipStack = ipStack
	return nil
}

func newMasqueH3Tunnel(
	mtu uint32,
	addrs []netip.Prefix,
	packetConn net.PacketConn,
	quicTr *quic.Transport,
	quicConn *quic.Conn,
	h3Tr *http3.Transport,
	reqStream *http3.RequestStream,
	useDatagrams bool,
) (*masqueTunnel, error) {
	t := &masqueTunnel{
		mtu:          mtu,
		packetConn:   packetConn,
		quicTr:       quicTr,
		quicConn:     quicConn,
		h3Tr:         h3Tr,
		reqStream:    reqStream,
		useDatagrams: useDatagrams,
		closed:       make(chan struct{}),
	}
	if err := initMasqueStack(t, addrs); err != nil {
		return nil, err
	}

	if useDatagrams {
		go t.readDatagramLoop()
	}
	go t.readCapsuleLoop()
	go func() {
		<-quicConn.Context().Done()
		t.close()
	}()
	return t, nil
}

func newMasqueH2Tunnel(
	mtu uint32,
	addrs []netip.Prefix,
	tlsConn net.Conn,
	h2Client *http2.ClientConn,
	writer *io.PipeWriter,
	reader io.ReadCloser,
	cancel context.CancelFunc,
	cfRawIP bool,
) (*masqueTunnel, error) {
	t := &masqueTunnel{
		mtu:      mtu,
		h2Mode:   true,
		h2RawIP:  cfRawIP,
		h2Conn:   tlsConn,
		h2Client: h2Client,
		h2Writer: writer,
		h2Reader: reader,
		h2Cancel: cancel,
		closed:   make(chan struct{}),
	}
	if err := initMasqueStack(t, addrs); err != nil {
		return nil, err
	}
	go t.readH2CapsuleLoop()
	return t, nil
}

func (t *masqueTunnel) active() bool {
	select {
	case <-t.closed:
		return false
	default:
	}
	if t.quicConn != nil {
		select {
		case <-t.quicConn.Context().Done():
			return false
		default:
		}
	}
	return true
}

func (t *masqueTunnel) close() {
	t.requestClose()
	<-t.cleanupDone
}

// A link write may hold an endpoint lock. Stack.Close aborts endpoints and
// sends TCP resets, so it must run outside the gVisor write callback.
func (t *masqueTunnel) requestClose() {
	t.closeOnce.Do(func() {
		close(t.closed)
		go t.shutdown()
	})
}

func (t *masqueTunnel) shutdown() {
	defer close(t.cleanupDone)
	if t.h2Mode {
		t.h2Cancel()
		_ = t.h2Writer.Close()
		_ = t.h2Conn.Close()
		_ = t.h2Reader.Close()
		_ = t.h2Client.Close()
	} else {
		_ = t.quicConn.CloseWithError(0, "closed")
		_ = t.reqStream.Close()
		_ = t.h3Tr.Close()
		_ = t.quicTr.Close()
		_ = t.packetConn.Close()
	}
	t.ipStack.Close()
}

func (t *masqueTunnel) readDatagramLoop() {
	for {
		b, err := t.reqStream.ReceiveDatagram(t.quicConn.Context())
		if err != nil {
			return
		}
		t.handleIncomingPayload(b)
	}
}

func (t *masqueTunnel) readCapsuleLoop() {
	defer t.close()
	parser := http3.NewCapsuleParser(t.reqStream)
	for {
		ct, r, err := parser.Next()
		if err != nil {
			return
		}
		data, err := io.ReadAll(io.LimitReader(r, 65536))
		if err != nil {
			return
		}
		if ct == capsuleTypeDatagram {
			t.handleIncomingPayload(data)
		}
	}
}

func (t *masqueTunnel) readH2CapsuleLoop() {
	defer t.close()
	reader := quicvarint.NewReader(t.h2Reader)
	for {
		capsuleType, err := quicvarint.Read(reader)
		if err != nil {
			return
		}
		payloadLen, err := quicvarint.Read(reader)
		if err != nil {
			return
		}
		if payloadLen > 65536 {
			return
		}
		payload := make([]byte, payloadLen)
		if _, err := io.ReadFull(reader, payload); err != nil {
			return
		}
		if capsuleType != uint64(capsuleTypeDatagram) || len(payload) == 0 {
			continue
		}
		// Cloudflare H2 cf-connect-ip carries raw IP packets inside capsule type 0,
		// while standard RFC 9484 prepends Context ID 0x00. Detect cleanly via IP version.
		if payload[0] == 0x00 && len(payload) > 1 && (payload[1]>>4 == 4 || payload[1]>>4 == 6) {
			t.deliverIPPacket(payload[1:])
		} else {
			t.deliverIPPacket(payload)
		}
	}
}

func (t *masqueTunnel) handleIncomingPayload(raw []byte) {
	if len(raw) < 2 {
		return
	}
	// Strip RFC 9484 Context ID varint (must be 0 for IP payloads).
	ctxID, n, err := quicvarint.Parse(raw)
	if err != nil || ctxID != 0 || n >= len(raw) {
		return
	}
	t.deliverIPPacket(raw[n:])
}

func (t *masqueTunnel) deliverIPPacket(pkt []byte) {
	if len(pkt) < 1 {
		return
	}
	var netProto tcpip.NetworkProtocolNumber
	switch pkt[0] >> 4 {
	case 4:
		if len(pkt) < ipv4MinHeaderLen {
			return
		}
		netProto = header.IPv4ProtocolNumber
	case 6:
		if len(pkt) < ipv6HeaderLen {
			return
		}
		netProto = header.IPv6ProtocolNumber
	default:
		return
	}
	t.dispatcherMu.RLock()
	disp := t.dispatcher
	t.dispatcherMu.RUnlock()
	if disp == nil {
		return
	}
	pb := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(pkt),
	})
	disp.DeliverNetworkPacket(netProto, pb)
	pb.DecRef()
}

// prepareOutgoingIPPacket validates an outbound IPv4/IPv6 packet and decrements its
// TTL / Hop Limit (recalculating the IPv4 header checksum) per RFC 9484 Section 7.2.
func prepareOutgoingIPPacket(raw []byte) ([]byte, bool) {
	if len(raw) == 0 {
		return nil, false
	}
	pkt := make([]byte, len(raw))
	copy(pkt, raw)
	switch pkt[0] >> 4 {
	case 4:
		if len(pkt) < ipv4MinHeaderLen {
			return nil, false
		}
		hdrLen := int(pkt[0]&0x0f) * 4
		if hdrLen < ipv4MinHeaderLen || hdrLen > len(pkt) {
			return nil, false
		}
		if pkt[8] <= 1 {
			return nil, false
		}
		pkt[8]--
		binary.BigEndian.PutUint16(pkt[10:12], computeIPv4HeaderChecksum(pkt[:hdrLen]))
		return pkt, true
	case 6:
		if len(pkt) < ipv6HeaderLen {
			return nil, false
		}
		if pkt[7] <= 1 {
			return nil, false
		}
		pkt[7]--
		return pkt, true
	default:
		return nil, false
	}
}

func computeIPv4HeaderChecksum(hdr []byte) uint16 {
	var sum uint32
	for i := 0; i+1 < len(hdr); i += 2 {
		if i == 10 {
			continue
		}
		sum += uint32(binary.BigEndian.Uint16(hdr[i : i+2]))
	}
	if len(hdr)%2 == 1 {
		sum += uint32(hdr[len(hdr)-1]) << 8
	}
	for (sum >> 16) > 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}

func internetChecksum(parts ...[]byte) uint16 {
	var sum uint32
	for _, b := range parts {
		for i := 0; i+1 < len(b); i += 2 {
			sum += uint32(binary.BigEndian.Uint16(b[i : i+2]))
		}
		if len(b)%2 == 1 {
			sum += uint32(b[len(b)-1]) << 8
		}
	}
	for (sum >> 16) > 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}

// buildICMPPacketTooBig constructs an ICMPv4 Fragmentation Needed (Type 3, Code 4)
// or ICMPv6 Packet Too Big (Type 2, Code 0) message so gVisor shrinks path MTU cleanly
// when a QUIC datagram exceeds MaxDatagramPayloadSize.
func buildICMPPacketTooBig(orig []byte, mtu int) []byte {
	if len(orig) == 0 {
		return nil
	}
	switch orig[0] >> 4 {
	case 4:
		if len(orig) < ipv4MinHeaderLen {
			return nil
		}
		hdrLen := int(orig[0]&0x0f) * 4
		if hdrLen < ipv4MinHeaderLen || hdrLen > len(orig) {
			return nil
		}
		if mtu < minIPv4MTU {
			mtu = minIPv4MTU
		}
		if mtu > 65535 {
			mtu = 65535
		}
		quoteLen := hdrLen + 8
		if quoteLen > len(orig) {
			quoteLen = len(orig)
		}
		icmpLen := 8 + quoteLen
		totalLen := ipv4MinHeaderLen + icmpLen
		out := make([]byte, totalLen)
		// IPv4 header (swap dst -> src so gVisor routes back to our local tunnel IP)
		out[0] = 0x45
		binary.BigEndian.PutUint16(out[2:4], uint16(totalLen))
		out[8] = 64 // TTL
		out[9] = 1  // ICMP
		copy(out[12:16], orig[16:20])
		copy(out[16:20], orig[12:16])
		binary.BigEndian.PutUint16(out[10:12], computeIPv4HeaderChecksum(out[:ipv4MinHeaderLen]))
		// ICMP Type 3 (Dest Unreachable), Code 4 (Fragmentation Needed)
		icmp := out[ipv4MinHeaderLen:]
		icmp[0] = 3
		icmp[1] = 4
		binary.BigEndian.PutUint16(icmp[6:8], uint16(mtu))
		copy(icmp[8:], orig[:quoteLen])
		binary.BigEndian.PutUint16(icmp[2:4], internetChecksum(icmp))
		return out
	case 6:
		if len(orig) < ipv6HeaderLen {
			return nil
		}
		if mtu < minIPv6MTU {
			mtu = minIPv6MTU
		}
		// RFC 4443: ICMPv6 error packet must not exceed 1280 bytes.
		maxQuote := 1280 - ipv6HeaderLen - 8
		quoteLen := len(orig)
		if quoteLen > maxQuote {
			quoteLen = maxQuote
		}
		icmpLen := 8 + quoteLen
		out := make([]byte, ipv6HeaderLen+icmpLen)
		out[0] = 0x60
		binary.BigEndian.PutUint16(out[4:6], uint16(icmpLen))
		out[6] = 58 // ICMPv6
		out[7] = 64 // Hop Limit
		copy(out[8:24], orig[24:40])
		copy(out[24:40], orig[8:24])
		icmp := out[ipv6HeaderLen:]
		icmp[0] = 2 // Packet Too Big
		icmp[1] = 0
		binary.BigEndian.PutUint32(icmp[4:8], uint32(mtu))
		copy(icmp[8:], orig[:quoteLen])
		// Pseudo-header checksum per RFC 4443 / RFC 8200
		var pseudo [40]byte
		copy(pseudo[0:16], out[8:24])
		copy(pseudo[16:32], out[24:40])
		binary.BigEndian.PutUint32(pseudo[32:36], uint32(icmpLen))
		pseudo[39] = 58
		binary.BigEndian.PutUint16(icmp[2:4], internetChecksum(pseudo[:], icmp))
		return out
	default:
		return nil
	}
}

func (t *masqueTunnel) sendIPPacket(raw []byte) error {
	select {
	case <-t.closed:
		return net.ErrClosed
	default:
	}
	pkt, ok := prepareOutgoingIPPacket(raw)
	if !ok {
		return nil
	}

	if t.h2Mode {
		var body []byte
		if t.h2RawIP {
			body = pkt
		} else {
			body = make([]byte, 1+len(pkt))
			body[0] = 0x00
			copy(body[1:], pkt)
		}
		frame := make([]byte, 0, quicvarint.Len(uint64(capsuleTypeDatagram))+quicvarint.Len(uint64(len(body)))+len(body))
		frame = quicvarint.Append(frame, uint64(capsuleTypeDatagram))
		frame = quicvarint.Append(frame, uint64(len(body)))
		frame = append(frame, body...)
		t.writeMu.Lock()
		_, err := t.h2Writer.Write(frame)
		t.writeMu.Unlock()
		if err != nil {
			t.requestClose()
		}
		return err
	}

	// Context ID 0 (1 byte 0x00) + IP packet.
	payload := make([]byte, 1+len(pkt))
	payload[0] = 0x00
	copy(payload[1:], pkt)

	if t.useDatagrams {
		err := t.reqStream.SendDatagram(payload)
		if err == nil {
			return nil
		}
		var tooLarge *quic.DatagramTooLargeError
		if errors.As(err, &tooLarge) {
			usableMTU := int(tooLarge.MaxDatagramPayloadSize) - quicvarint.Len(uint64(t.reqStream.StreamID()/4)) - 1
			if usableMTU >= len(pkt) {
				usableMTU = len(pkt) - 1
			}
			if icmp := buildICMPPacketTooBig(raw, usableMTU); len(icmp) > 0 {
				t.deliverIPPacket(icmp)
			}
			return nil
		}
		if t.quicConn != nil && t.quicConn.Context().Err() != nil {
			t.requestClose()
		}
		return err
	}

	var capBuf bytes.Buffer
	if err := http3.WriteCapsule(&capBuf, capsuleTypeDatagram, payload); err != nil {
		return err
	}
	t.writeMu.Lock()
	_, err := t.reqStream.Write(capBuf.Bytes())
	t.writeMu.Unlock()
	if err != nil && t.quicConn != nil && t.quicConn.Context().Err() != nil {
		t.requestClose()
	}
	return err
}

func (t *masqueTunnel) dial(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
	addr := tcpip.FullAddress{
		NIC:  tun.DefaultNIC,
		Port: dst.Port,
		Addr: tun.AddressFromAddr(dst.Addr.Unmap()),
	}
	bind := tcpip.FullAddress{NIC: tun.DefaultNIC}
	var netProto tcpip.NetworkProtocolNumber
	if dst.IsIPv4() {
		if !t.inet4Addr.IsValid() {
			return nil, E.New("masque: missing IPv4 local_address")
		}
		netProto = header.IPv4ProtocolNumber
		bind.Addr = tun.AddressFromAddr(t.inet4Addr)
	} else {
		if !t.inet6Addr.IsValid() {
			return nil, E.New("masque: missing IPv6 local_address")
		}
		netProto = header.IPv6ProtocolNumber
		bind.Addr = tun.AddressFromAddr(t.inet6Addr)
	}
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		return dialTCPWithBind(ctx, t.ipStack, bind, addr, netProto)
	case N.NetworkUDP:
		return gonet.DialUDP(t.ipStack, &bind, &addr, netProto)
	default:
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (t *masqueTunnel) listenPacket(ipv6Mode bool) (net.PacketConn, error) {
	bind := tcpip.FullAddress{NIC: tun.DefaultNIC}
	var netProto tcpip.NetworkProtocolNumber
	if ipv6Mode && t.inet6Addr.IsValid() {
		netProto = header.IPv6ProtocolNumber
		bind.Addr = tun.AddressFromAddr(t.inet6Addr)
	} else if t.inet4Addr.IsValid() {
		netProto = header.IPv4ProtocolNumber
		bind.Addr = tun.AddressFromAddr(t.inet4Addr)
	} else {
		return nil, E.New("masque: missing local_address")
	}
	return gonet.DialUDP(t.ipStack, &bind, nil, netProto)
}

// masqueLinkEndpoint implements gVisor's stack.LinkEndpoint.
type masqueLinkEndpoint masqueTunnel

var _ stack.LinkEndpoint = (*masqueLinkEndpoint)(nil)

func (e *masqueLinkEndpoint) MTU() uint32                      { return e.mtu }
func (e *masqueLinkEndpoint) SetMTU(mtu uint32)                { e.mtu = mtu }
func (e *masqueLinkEndpoint) MaxHeaderLength() uint16          { return 0 }
func (e *masqueLinkEndpoint) LinkAddress() tcpip.LinkAddress   { return "" }
func (e *masqueLinkEndpoint) SetLinkAddress(tcpip.LinkAddress) {}
func (e *masqueLinkEndpoint) Capabilities() stack.LinkEndpointCapabilities {
	return stack.CapabilityNone
}
func (e *masqueLinkEndpoint) Attach(dispatcher stack.NetworkDispatcher) {
	e.dispatcherMu.Lock()
	e.dispatcher = dispatcher
	e.dispatcherMu.Unlock()
}
func (e *masqueLinkEndpoint) IsAttached() bool {
	e.dispatcherMu.RLock()
	attached := e.dispatcher != nil
	e.dispatcherMu.RUnlock()
	return attached
}
func (e *masqueLinkEndpoint) Wait()                                   {}
func (e *masqueLinkEndpoint) ARPHardwareType() header.ARPHardwareType { return header.ARPHardwareNone }
func (e *masqueLinkEndpoint) AddHeader(*stack.PacketBuffer)           {}
func (e *masqueLinkEndpoint) ParseHeader(*stack.PacketBuffer) bool    { return true }
func (e *masqueLinkEndpoint) Close()                                  {}
func (e *masqueLinkEndpoint) SetOnCloseAction(func())                 {}

func (e *masqueLinkEndpoint) WritePackets(list stack.PacketBufferList) (int, tcpip.Error) {
	sent := 0
	for _, pb := range list.AsSlice() {
		view := pb.ToView()
		data := view.AsSlice()
		if err := (*masqueTunnel)(e).sendIPPacket(data); err == nil {
			sent++
		}
		view.Release()
	}
	return sent, nil
}

func dialTCPWithBind(ctx context.Context, s *stack.Stack, localAddr, remoteAddr tcpip.FullAddress, network tcpip.NetworkProtocolNumber) (*gonet.TCPConn, error) {
	var wq waiter.Queue
	ep, err := s.NewEndpoint(tcp.ProtocolNumber, network, &wq)
	if err != nil {
		return nil, errors.New(err.String())
	}
	waitEntry, notifyCh := waiter.NewChannelEntry(waiter.WritableEvents)
	wq.EventRegister(&waitEntry)
	defer wq.EventUnregister(&waitEntry)

	select {
	case <-ctx.Done():
		ep.Close()
		return nil, ctx.Err()
	default:
	}

	if localAddr != (tcpip.FullAddress{}) {
		if err = ep.Bind(localAddr); err != nil {
			ep.Close()
			return nil, fmt.Errorf("masque: bind %v: %s", localAddr, err)
		}
	}
	err = ep.Connect(remoteAddr)
	if _, ok := err.(*tcpip.ErrConnectStarted); ok {
		select {
		case <-ctx.Done():
			ep.Close()
			return nil, ctx.Err()
		case <-notifyCh:
		}
		err = ep.LastError()
	}
	if err != nil {
		ep.Close()
		return nil, errors.New(err.String())
	}
	ep.SocketOptions().SetKeepAlive(true)
	return gonet.NewTCPConn(&wq, ep), nil
}

type rotatingClientCert struct {
	priv      *ecdsa.PrivateKey
	mu        sync.Mutex
	cert      *tls.Certificate
	expiresAt time.Time
}

func (r *rotatingClientCert) get(_ *tls.CertificateRequestInfo) (*tls.Certificate, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := time.Now()
	if r.cert != nil && now.Add(6*time.Hour).Before(r.expiresAt) {
		return r.cert, nil
	}
	notAfter := now.Add(24 * time.Hour)
	certDER, err := generateSelfSignedClientCertAt(r.priv, now, notAfter)
	if err != nil {
		return nil, err
	}
	r.cert = &tls.Certificate{
		Certificate: [][]byte{certDER},
		PrivateKey:  r.priv,
	}
	r.expiresAt = notAfter
	return r.cert, nil
}

func buildMasqueTLSConfig(privateKeyRaw, publicKeyRaw, sni string, insecure bool, tlsOpts *option.OutboundTLSOptions) (*tls.Config, error) {
	cfg := &tls.Config{
		ServerName: sni,
		NextProtos: []string{http3.NextProtoH3},
		MinVersion: tls.VersionTLS13,
	}

	if strings.TrimSpace(privateKeyRaw) != "" {
		priv, err := parsePrivateKey(privateKeyRaw)
		if err != nil {
			return nil, E.Cause(err, "masque: parse private_key")
		}
		rotator := &rotatingClientCert{priv: priv}
		// Pre-validate certificate creation eagerly so invalid keys fail at NewOutbound.
		if _, err := rotator.get(nil); err != nil {
			return nil, E.Cause(err, "masque: generate client cert")
		}
		cfg.GetClientCertificate = rotator.get
	}

	if strings.TrimSpace(publicKeyRaw) != "" {
		peerPub, err := parsePublicKey(publicKeyRaw)
		if err != nil {
			return nil, E.Cause(err, "masque: parse public_key")
		}
		cfg.InsecureSkipVerify = true
		if !insecure {
			cfg.VerifyConnection = func(cs tls.ConnectionState) error {
				if len(cs.PeerCertificates) == 0 {
					return E.New("masque: server sent no certificate")
				}
				// TLS 1.3 CertificateVerify binds key possession ONLY to the leaf certificate
				// (PeerCertificates[0]); scanning PeerCertificates[1:] would allow a MITM to
				// append any public certificate with the pinned key behind a self-signed leaf.
				leaf := cs.PeerCertificates[0]
				if eq, ok := leaf.PublicKey.(interface{ Equal(crypto.PublicKey) bool }); ok && eq.Equal(peerPub) {
					return nil
				}
				return E.New("masque: server leaf public key does not match pinned public_key")
			}
		}
	} else {
		cfg.InsecureSkipVerify = insecure
		if tlsOpts != nil && len(tlsOpts.Certificate) > 0 {
			pool := x509.NewCertPool()
			if !pool.AppendCertsFromPEM([]byte(strings.Join(tlsOpts.Certificate, "\n"))) {
				return nil, E.New("masque: invalid TLS certificate PEM")
			}
			cfg.RootCAs = pool
		}
	}

	return cfg, nil
}

func parsePrivateKey(raw string) (*ecdsa.PrivateKey, error) {
	s := strings.TrimSpace(raw)
	var der []byte
	if block, _ := pem.Decode([]byte(s)); block != nil {
		der = block.Bytes
	} else {
		var err error
		der, err = decodeBase64Any(s)
		if err != nil {
			return nil, err
		}
	}
	if key, err := x509.ParsePKCS8PrivateKey(der); err == nil {
		if ec, ok := key.(*ecdsa.PrivateKey); ok {
			return ec, nil
		}
		return nil, E.New("private_key is not ECDSA")
	}
	if ec, err := x509.ParseECPrivateKey(der); err == nil {
		return ec, nil
	}
	if len(der) == 32 {
		// Raw P-256 scalar fallback
		curve := elliptic.P256()
		d := new(big.Int).SetBytes(der)
		x, y := curve.ScalarBaseMult(der)
		return &ecdsa.PrivateKey{PublicKey: ecdsa.PublicKey{Curve: curve, X: x, Y: y}, D: d}, nil
	}
	return nil, E.New("unsupported ECDSA private key format")
}

func parsePublicKey(raw string) (crypto.PublicKey, error) {
	s := strings.TrimSpace(raw)
	var der []byte
	if block, _ := pem.Decode([]byte(s)); block != nil {
		der = block.Bytes
	} else {
		var err error
		der, err = decodeBase64Any(s)
		if err != nil {
			return nil, err
		}
	}
	if pub, err := x509.ParsePKIXPublicKey(der); err == nil {
		return pub, nil
	}
	if cert, err := x509.ParseCertificate(der); err == nil {
		return cert.PublicKey, nil
	}
	return nil, E.New("unsupported peer public key format")
}

func generateSelfSignedClientCertAt(priv *ecdsa.PrivateKey, now, notAfter time.Time) ([]byte, error) {
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		NotBefore:    now.Add(-time.Hour),
		NotAfter:     notAfter,
	}
	return x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
}

func decodeBase64Any(s string) ([]byte, error) {
	s = strings.TrimSpace(s)
	s = strings.ReplaceAll(s, "\r", "")
	s = strings.ReplaceAll(s, "\n", "")
	for _, enc := range []*base64.Encoding{
		base64.StdEncoding,
		base64.RawStdEncoding,
		base64.URLEncoding,
		base64.RawURLEncoding,
	} {
		if b, err := enc.DecodeString(s); err == nil && len(b) > 0 {
			return b, nil
		}
	}
	return nil, E.New("invalid base64 key")
}

func applyCongestionControl(conn *quic.Conn, cc string) {
	initialPacketSize := conn.InitialPacketSize()
	switch strings.ToLower(strings.TrimSpace(cc)) {
	case "bbr", "":
		conn.SetCongestionControl(congestion_meta2.NewBbrSenderWithProfile(initialPacketSize, congestion_meta2.ProfileStandard))
	case "cubic":
		conn.SetCongestionControl(congestion_meta1.NewCubicSender(
			congestion_meta1.DefaultClock{TimeFunc: time.Now},
			initialPacketSize,
			false,
		))
	case "new_reno", "reno":
		conn.SetCongestionControl(congestion_meta1.NewCubicSender(
			congestion_meta1.DefaultClock{TimeFunc: time.Now},
			initialPacketSize,
			true,
		))
	}
}
