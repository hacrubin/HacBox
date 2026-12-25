package libcore

import (
	"context"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/protocol/direct"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

const (
	directDNSTag      = "dns-direct"
	directEvalDNSTag  = "dns-direct-eval"
	nodeDefaultDNSTag = "dns-node-default"
	physicalDNSTag    = "dns-physical"
)

type adaptiveDirectMode uint8

const (
	directModeGated adaptiveDirectMode = iota
	directModeEval
	directModePassthrough
)

var directIPv6Enabled atomic.Bool

func init() {
	directIPv6Enabled.Store(true)
}

// SetDirectIpv6Enabled toggles IPv6 resolution on direct and physical DNS transports
// (`dns-direct`, `dns-physical`, `dns-direct-eval`) at runtime without stopping sing-box
// or rebuilding Android's TUN interface. Clears the RAM DNS cache on change.
func SetDirectIpv6Enabled(enabled bool) {
	prev := directIPv6Enabled.Swap(enabled)
	if prev == enabled {
		return
	}
	instanceMu.RLock()
	ctx := mainCtx
	instanceMu.RUnlock()
	if ctx != nil && ctx.Err() == nil {
		if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
			dnsRouter.ClearCache()
		}
	}
}

// IsDirectIpv6Enabled reports the current runtime state of the direct/physical DNS IPv6 gate.
func IsDirectIpv6Enabled() bool {
	return directIPv6Enabled.Load()
}

type adaptiveDirectIPv6Registry struct {
	adapter.DNSTransportRegistry
	mu          sync.Mutex
	directInner adapter.DNSTransport
}

func newAdaptiveDirectIPv6Registry(inner adapter.DNSTransportRegistry) *adaptiveDirectIPv6Registry {
	return &adaptiveDirectIPv6Registry{DNSTransportRegistry: inner}
}

func (r *adaptiveDirectIPv6Registry) CreateDNSTransport(
	ctx context.Context,
	logger log.ContextLogger,
	tag string,
	transportType string,
	options any,
) (adapter.DNSTransport, error) {
	// For shared-pool aliases (`dns-direct-eval` and `dns-node-default`), reuse the
	// already-created `dns-direct` inner transport instead of opening a duplicate HTTP/2
	// or UDP connection pool. `dns-node-default` is a passthrough alias for proxy server
	// bootstrap resolution and is intentionally immune to the `directV6=false` AAAA gate.
	if tag == directEvalDNSTag || tag == nodeDefaultDNSTag {
		mode := directModeEval
		if tag == nodeDefaultDNSTag {
			mode = directModePassthrough
		}
		r.mu.Lock()
		shared := r.directInner
		r.mu.Unlock()
		if shared != nil {
			return wrapAdaptiveDirectIPv6Transport(shared, tag, mode, true), nil
		}
		transport, err := r.DNSTransportRegistry.CreateDNSTransport(ctx, logger, tag, transportType, options)
		if err != nil {
			return nil, err
		}
		if mode == directModePassthrough {
			return transport, nil
		}
		return wrapAdaptiveDirectIPv6Transport(transport, tag, mode, false), nil
	}

	transport, err := r.DNSTransportRegistry.CreateDNSTransport(ctx, logger, tag, transportType, options)
	if err != nil {
		return nil, err
	}
	if tag == directDNSTag {
		r.mu.Lock()
		r.directInner = transport
		r.mu.Unlock()
		return wrapAdaptiveDirectIPv6Transport(transport, tag, directModeGated, false), nil
	}
	if tag == physicalDNSTag {
		return wrapAdaptiveDirectIPv6Transport(transport, tag, directModeGated, false), nil
	}
	return transport, nil
}

type adaptiveDirectIPv6Transport struct {
	adapter.DNSTransport
	tag        string
	mode       adaptiveDirectMode
	sharedPool bool
}

type adaptiveDirectIPv6PreferredTransport struct {
	*adaptiveDirectIPv6Transport
	preferred adapter.DNSTransportWithPreferredDomain
}

func (t *adaptiveDirectIPv6PreferredTransport) PreferredDomain(domain string) bool {
	return t.preferred.PreferredDomain(domain)
}

var (
	_ adapter.DNSTransport                    = (*adaptiveDirectIPv6Transport)(nil)
	_ adapter.DNSTransportWithEnvironment     = (*adaptiveDirectIPv6Transport)(nil)
	_ adapter.DNSTransportWithPreferredDomain = (*adaptiveDirectIPv6PreferredTransport)(nil)
)

func wrapAdaptiveDirectIPv6Transport(
	inner adapter.DNSTransport,
	tag string,
	mode adaptiveDirectMode,
	sharedPool bool,
) adapter.DNSTransport {
	base := &adaptiveDirectIPv6Transport{
		DNSTransport: inner,
		tag:          tag,
		mode:         mode,
		sharedPool:   sharedPool,
	}
	// Only the owner manages a shared pool. An unused alias must never
	// disable keep-alive on a transport still used by another tag.
	keeper, idle := inner.(adapter.IdleConnectionKeeper)
	if pref, ok := inner.(adapter.DNSTransportWithPreferredDomain); ok {
		preferred := &adaptiveDirectIPv6PreferredTransport{base, pref}
		if idle && !sharedPool {
			return &struct {
				*adaptiveDirectIPv6PreferredTransport
				adapter.IdleConnectionKeeper
			}{preferred, keeper}
		}
		return preferred
	}
	if idle && !sharedPool {
		return &struct {
			*adaptiveDirectIPv6Transport
			adapter.IdleConnectionKeeper
		}{base, keeper}
	}
	return base
}

func (t *adaptiveDirectIPv6Transport) Tag() string {
	return t.tag
}

func (t *adaptiveDirectIPv6Transport) Dependencies() []string {
	if t.sharedPool {
		return []string{directDNSTag}
	}
	return t.DNSTransport.Dependencies()
}

func (t *adaptiveDirectIPv6Transport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if t.sharedPool {
		return nil
	}
	return t.DNSTransport.Start(stage, scope)
}

func (t *adaptiveDirectIPv6Transport) Reset() {
	if t.sharedPool {
		return
	}
	t.DNSTransport.Reset()
}

func (t *adaptiveDirectIPv6Transport) Environment() []string {
	var env []string
	if withEnv, ok := t.DNSTransport.(adapter.DNSTransportWithEnvironment); ok {
		baseEnv := withEnv.Environment()
		if len(baseEnv) > 0 {
			env = append(env, baseEnv...)
		}
	}
	switch t.mode {
	case directModePassthrough:
		env = append(env, "node-default-v6=1")
	case directModeEval:
		if directIPv6Enabled.Load() {
			env = append(env, "direct-eval-v6=1")
		} else {
			env = append(env, "direct-eval-v6=0")
		}
	default:
		if directIPv6Enabled.Load() {
			env = append(env, "direct-v6=1")
		} else {
			env = append(env, "direct-v6=0")
		}
	}
	return env
}

func (t *adaptiveDirectIPv6Transport) suppressedReply(message *mDNS.Msg) *mDNS.Msg {
	if t.mode == directModePassthrough || directIPv6Enabled.Load() || message == nil || len(message.Question) != 1 {
		return nil
	}
	qType := message.Question[0].Qtype
	if qType != mDNS.TypeAAAA {
		return nil
	}
	if t.mode == directModeEval {
		// In evaluate rules for unlisted domains, returning REFUSED (uncached, no error log)
		// avoids matching `response_rcode: NOERROR` guards so unlisted IPv6-only overseas domains
		// fall through to `dns-fakeip` / `dns-remote` cleanly on IPv4-only physical networks.
		resp := new(mDNS.Msg)
		resp.SetReply(message)
		resp.Rcode = mDNS.RcodeRefused
		resp.RecursionAvailable = true
		return resp
	}
	// On `dns-direct` and `dns-physical`, answer AAAA immediately with empty NOERROR while
	// allowing HTTPS/SVCB queries through and stripping only IPv6 hints (RFC 9460) so IPv4
	// service discovery (ipv4hint, alpn, port, ech, target) stays intact.
	resp := new(mDNS.Msg)
	resp.SetReply(message)
	resp.RecursionAvailable = true
	return resp
}

func (t *adaptiveDirectIPv6Transport) sanitizeReply(message, resp *mDNS.Msg) *mDNS.Msg {
	if resp == nil || directIPv6Enabled.Load() || t.mode != directModeGated {
		return resp
	}
	if message != nil && len(message.Question) == 1 {
		qType := message.Question[0].Qtype
		if qType != mDNS.TypeHTTPS && qType != mDNS.TypeSVCB {
			return resp
		}
	}
	return stripIPv6HintsFromDNSMessage(resp)
}

func hasIPv6HintInSVCBValues(values []mDNS.SVCBKeyValue) bool {
	for _, kv := range values {
		if kv.Key() == mDNS.SVCB_IPV6HINT {
			return true
		}
		if mand, ok := kv.(*mDNS.SVCBMandatory); ok {
			for _, code := range mand.Code {
				if code == mDNS.SVCB_IPV6HINT {
					return true
				}
			}
		}
	}
	return false
}

func stripIPv6HintsFromSVCBValues(values []mDNS.SVCBKeyValue) ([]mDNS.SVCBKeyValue, bool) {
	if !hasIPv6HintInSVCBValues(values) {
		return values, false
	}
	out := make([]mDNS.SVCBKeyValue, 0, len(values))
	for _, kv := range values {
		if kv.Key() == mDNS.SVCB_IPV6HINT {
			continue
		}
		if mand, ok := kv.(*mDNS.SVCBMandatory); ok {
			filteredCodes := make([]mDNS.SVCBKey, 0, len(mand.Code))
			for _, code := range mand.Code {
				if code != mDNS.SVCB_IPV6HINT {
					filteredCodes = append(filteredCodes, code)
				}
			}
			if len(filteredCodes) > 0 {
				out = append(out, &mDNS.SVCBMandatory{Code: filteredCodes})
			}
			continue
		}
		out = append(out, kv)
	}
	return out, true
}

type dnsRRsetKey struct {
	name   string
	class  uint16
	rrtype uint16
}

func makeDNSRRsetKey(name string, class, rrtype uint16) dnsRRsetKey {
	return dnsRRsetKey{
		name:   strings.ToLower(mDNS.CanonicalName(name)),
		class:  class,
		rrtype: rrtype,
	}
}

func stripIPv6HintsFromDNSMessage(resp *mDNS.Msg) *mDNS.Msg {
	if resp == nil {
		return nil
	}
	var modified map[dnsRRsetKey]struct{}
	markModified := func(hdr *mDNS.RR_Header) {
		if modified == nil {
			modified = make(map[dnsRRsetKey]struct{})
		}
		modified[makeDNSRRsetKey(hdr.Name, hdr.Class, hdr.Rrtype)] = struct{}{}
	}
	checkSection := func(rrs []mDNS.RR, checkAAAA bool) {
		for _, rr := range rrs {
			switch v := rr.(type) {
			case *mDNS.HTTPS:
				if hasIPv6HintInSVCBValues(v.Value) {
					markModified(&v.Hdr)
				}
			case *mDNS.SVCB:
				if hasIPv6HintInSVCBValues(v.Value) {
					markModified(&v.Hdr)
				}
			case *mDNS.AAAA:
				if checkAAAA {
					markModified(&v.Hdr)
				}
			}
		}
	}
	checkSection(resp.Answer, false)
	checkSection(resp.Extra, true)
	if len(modified) == 0 {
		return resp
	}

	dropModifiedRRSIG := func(rr mDNS.RR, includeAAAA bool) bool {
		sig, ok := rr.(*mDNS.RRSIG)
		if !ok {
			return false
		}
		if sig.TypeCovered == mDNS.TypeAAAA && !includeAAAA {
			return false
		}
		_, hit := modified[makeDNSRRsetKey(sig.Hdr.Name, sig.Hdr.Class, sig.TypeCovered)]
		return hit
	}

	cloned := resp.Copy()
	// Modifying any RRset invalidates upstream DNSSEC authentication (RFC 4035 / RFC 6840).
	cloned.AuthenticatedData = false
	if len(cloned.Answer) > 0 {
		filteredAnswer := make([]mDNS.RR, 0, len(cloned.Answer))
		for _, rr := range cloned.Answer {
			if dropModifiedRRSIG(rr, false) {
				continue
			}
			switch v := rr.(type) {
			case *mDNS.HTTPS:
				v.Value, _ = stripIPv6HintsFromSVCBValues(v.Value)
			case *mDNS.SVCB:
				v.Value, _ = stripIPv6HintsFromSVCBValues(v.Value)
			}
			filteredAnswer = append(filteredAnswer, rr)
		}
		cloned.Answer = filteredAnswer
	}
	if len(cloned.Extra) > 0 {
		filteredExtra := make([]mDNS.RR, 0, len(cloned.Extra))
		for _, rr := range cloned.Extra {
			if dropModifiedRRSIG(rr, true) {
				continue
			}
			switch v := rr.(type) {
			case *mDNS.AAAA:
				continue
			case *mDNS.HTTPS:
				v.Value, _ = stripIPv6HintsFromSVCBValues(v.Value)
				filteredExtra = append(filteredExtra, v)
			case *mDNS.SVCB:
				v.Value, _ = stripIPv6HintsFromSVCBValues(v.Value)
				filteredExtra = append(filteredExtra, v)
			default:
				filteredExtra = append(filteredExtra, rr)
			}
		}
		cloned.Extra = filteredExtra
	}
	return cloned
}

func (t *adaptiveDirectIPv6Transport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	if resp := t.suppressedReply(message); resp != nil {
		return resp, nil
	}
	resp, err := t.DNSTransport.Exchange(ctx, message)
	if err != nil {
		return nil, err
	}
	if remote.current.Load() != nil {
		agentmcp.ObserveDNS(ctx, t.Tag(), message, resp)
	}
	return t.sanitizeReply(message, resp), nil
}

func (t *adaptiveDirectIPv6Transport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	if resp := t.suppressedReply(message); resp != nil {
		callback(resp, nil)
		return
	}
	t.DNSTransport.ExchangeAsync(ctx, message, func(resp *mDNS.Msg, err error) {
		if err != nil {
			callback(nil, err)
			return
		}
		if remote.current.Load() != nil {
			agentmcp.ObserveDNS(ctx, t.Tag(), message, resp)
		}
		callback(t.sanitizeReply(message, resp), nil)
	})
}

// directIPv6SocketPool tracks live outbound sockets dialed specifically over IPv6 through
// sing-box's `direct` outbound (TCP, connected UDP, and unconnected FQDN-resolved UDP), so
// CloseDirectIpv6Connections() tears down only real IPv6 direct sockets without ever closing
// IPv4 connections arriving on dual-stack/IPv6 inbounds or proxied flows.
type directIPv6SocketPool struct {
	mu      sync.Mutex
	nextID  uint64
	closers map[uint64]io.Closer
}

func newDirectIPv6SocketPool() *directIPv6SocketPool {
	return &directIPv6SocketPool{
		closers: make(map[uint64]io.Closer),
	}
}

func (p *directIPv6SocketPool) add(c io.Closer) uint64 {
	p.mu.Lock()
	p.nextID++
	id := p.nextID
	p.closers[id] = c
	p.mu.Unlock()
	return id
}

func (p *directIPv6SocketPool) remove(id uint64) {
	p.mu.Lock()
	delete(p.closers, id)
	p.mu.Unlock()
}

func (p *directIPv6SocketPool) CloseAll() int {
	p.mu.Lock()
	if len(p.closers) == 0 {
		p.mu.Unlock()
		return 0
	}
	victims := make([]io.Closer, 0, len(p.closers))
	for _, c := range p.closers {
		victims = append(victims, c)
	}
	clear(p.closers)
	p.mu.Unlock()
	for _, c := range victims {
		_ = c.Close()
	}
	return len(victims)
}

type trackedDirectConn struct {
	net.Conn
	pool      *directIPv6SocketPool
	id        uint64
	closeOnce sync.Once
}

func (c *trackedDirectConn) Close() error {
	c.closeOnce.Do(func() {
		c.pool.remove(c.id)
	})
	return c.Conn.Close()
}

func (c *trackedDirectConn) Upstream() any           { return c.Conn }
func (c *trackedDirectConn) ReaderReplaceable() bool { return true }
func (c *trackedDirectConn) WriterReplaceable() bool { return true }

type trackedDirectPacketConn struct {
	N.NetPacketConn
	pool      *directIPv6SocketPool
	id        uint64
	closeOnce sync.Once
}

func (c *trackedDirectPacketConn) Close() error {
	c.closeOnce.Do(func() {
		c.pool.remove(c.id)
	})
	return c.NetPacketConn.Close()
}

func (c *trackedDirectPacketConn) Upstream() any           { return c.NetPacketConn }
func (c *trackedDirectPacketConn) ReaderReplaceable() bool { return true }
func (c *trackedDirectPacketConn) WriterReplaceable() bool { return true }

type trackingDirectOutboundRegistry struct {
	adapter.OutboundRegistry
	pool *directIPv6SocketPool
}

func (r *trackingDirectOutboundRegistry) CreateOutbound(
	ctx context.Context,
	router adapter.Router,
	logger log.ContextLogger,
	tag string,
	outboundType string,
	options any,
) (adapter.Outbound, error) {
	ob, err := r.OutboundRegistry.CreateOutbound(ctx, router, logger, tag, outboundType, options)
	if err != nil {
		return nil, err
	}
	if outboundType == C.TypeDirect && r.pool != nil {
		if directOb, ok := ob.(*direct.Outbound); ok {
			return &trackingDirectOutbound{Outbound: directOb, pool: r.pool}, nil
		}
	}
	return ob, nil
}

type trackingDirectOutbound struct {
	*direct.Outbound
	pool *directIPv6SocketPool
}

func (w *trackingDirectOutbound) wrapConnIfIPv6(conn net.Conn) net.Conn {
	if conn == nil || w.pool == nil {
		return conn
	}
	if isNetAddrIPv6(conn.RemoteAddr()) {
		tc := &trackedDirectConn{Conn: conn, pool: w.pool}
		tc.id = w.pool.add(tc)
		return tc
	}
	return conn
}

func (w *trackingDirectOutbound) wrapPacketConnIfIPv6(pc net.PacketConn, resolved netip.Addr, destination M.Socksaddr) net.PacketConn {
	if pc == nil || w.pool == nil {
		return pc
	}
	isV6 := false
	if resolved.IsValid() && !resolved.IsUnspecified() {
		isV6 = resolved.Unmap().Is6()
	} else if destination.IsIP() && !destination.Addr.IsUnspecified() {
		isV6 = destination.Addr.Unmap().Is6()
	}
	if !isV6 {
		return pc
	}
	tpc := &trackedDirectPacketConn{NetPacketConn: bufio.NewPacketConn(pc), pool: w.pool}
	tpc.id = w.pool.add(tpc)
	return tpc
}

func (w *trackingDirectOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	conn, err := w.Outbound.DialContext(ctx, network, destination)
	if err != nil {
		return nil, err
	}
	return w.wrapConnIfIPv6(conn), nil
}

func (w *trackingDirectOutbound) DialParallel(ctx context.Context, network string, destination M.Socksaddr, destinationAddresses []netip.Addr) (net.Conn, error) {
	conn, err := w.Outbound.DialParallel(ctx, network, destination, destinationAddresses)
	if err != nil {
		return nil, err
	}
	return w.wrapConnIfIPv6(conn), nil
}

func (w *trackingDirectOutbound) DialParallelNetwork(ctx context.Context, network string, destination M.Socksaddr, destinationAddresses []netip.Addr, networkStrategy *C.NetworkStrategy, networkType []C.InterfaceType, fallbackNetworkType []C.InterfaceType, fallbackDelay time.Duration) (net.Conn, error) {
	conn, err := w.Outbound.DialParallelNetwork(ctx, network, destination, destinationAddresses, networkStrategy, networkType, fallbackNetworkType, fallbackDelay)
	if err != nil {
		return nil, err
	}
	return w.wrapConnIfIPv6(conn), nil
}

func (w *trackingDirectOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	pc, err := w.Outbound.ListenPacket(ctx, destination)
	if err != nil {
		return nil, err
	}
	return w.wrapPacketConnIfIPv6(pc, netip.Addr{}, destination), nil
}

func (w *trackingDirectOutbound) ListenPacketWithDestination(ctx context.Context, destination M.Socksaddr) (net.PacketConn, netip.Addr, error) {
	pc, addr, err := w.Outbound.ListenPacketWithDestination(ctx, destination)
	if err != nil {
		return nil, netip.Addr{}, err
	}
	return w.wrapPacketConnIfIPv6(pc, addr, destination), addr, nil
}

func (w *trackingDirectOutbound) ListenSerialNetworkPacket(ctx context.Context, destination M.Socksaddr, destinationAddresses []netip.Addr, networkStrategy *C.NetworkStrategy, networkType []C.InterfaceType, fallbackNetworkType []C.InterfaceType, fallbackDelay time.Duration) (net.PacketConn, netip.Addr, error) {
	pc, addr, err := w.Outbound.ListenSerialNetworkPacket(ctx, destination, destinationAddresses, networkStrategy, networkType, fallbackNetworkType, fallbackDelay)
	if err != nil {
		return nil, netip.Addr{}, err
	}
	return w.wrapPacketConnIfIPv6(pc, addr, destination), addr, nil
}
