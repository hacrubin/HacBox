package libcore

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	"github.com/sagernet/sing-box/adapter"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

var _ adapter.ConnectionTracker = (*trafficTracker)(nil)

type trackedConnection struct {
	profileID    int64
	id           string
	network      string
	source       string
	destination  string
	sourceAddr   M.Socksaddr
	destAddr     M.Socksaddr
	domain       string
	protocol     string
	outbound     string
	isDirect     bool
	rule         string
	process      string
	srcAddr      netip.AddrPort
	origDstAddr  netip.AddrPort
	remoteFamily atomic.Int32 // 0=unknown, 4=IPv4, 6=IPv6 (set from actual outbound socket)
	remoteMu     sync.Mutex
	remoteCloser io.Closer
	ownerChecked bool
	failure      atomic.Pointer[agentmcp.ConnectionFailure]
	startTimeMs  int64
	upload       *atomic.Int64
	download     *atomic.Int64
	drainedUp    atomic.Int64
	drainedDown  atomic.Int64
	closer       io.Closer
}

type AppTrafficDelta struct {
	ProfileID  int64  `json:"profileId,omitempty"`
	App        string `json:"app"`
	ProxyUp    int64  `json:"proxyUp"`
	ProxyDown  int64  `json:"proxyDown"`
	DirectUp   int64  `json:"directUp"`
	DirectDown int64  `json:"directDown"`
}

type DomainTrafficDelta struct {
	Domain     string `json:"domain"`
	ProxyUp    int64  `json:"proxyUp"`
	ProxyDown  int64  `json:"proxyDown"`
	DirectUp   int64  `json:"directUp"`
	DirectDown int64  `json:"directDown"`
}

func normalizeRootDomain(raw string) string {
	host := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(raw), "."))
	if host == "" || strings.ContainsAny(host, ":/\\ ") {
		return ""
	}
	if net.ParseIP(host) != nil {
		return ""
	}
	parts := strings.Split(host, ".")
	if len(parts) < 2 {
		return ""
	}
	for _, p := range parts {
		if p == "" {
			return ""
		}
	}
	if len(parts) >= 3 {
		last2 := parts[len(parts)-2] + "." + parts[len(parts)-1]
		switch last2 {
		case "co.uk", "org.uk", "ac.uk", "gov.uk",
			"co.jp", "ne.jp", "or.jp", "ac.jp",
			"com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
			"com.hk", "com.tw", "com.au", "co.kr", "com.sg", "com.br", "co.in":
			return parts[len(parts)-3] + "." + last2
		}
	}
	return parts[len(parts)-2] + "." + parts[len(parts)-1]
}

type ConnectionSnapshot struct {
	ID          string `json:"id"`
	Network     string `json:"network"`
	Source      string `json:"source"`
	Destination string `json:"destination"`
	Domain      string `json:"domain"`
	Protocol    string `json:"protocol"`
	Outbound    string `json:"outbound"`
	Rule        string `json:"rule"`
	Process     string `json:"process"`
	StartTimeMs int64  `json:"startTimeMs"`
	Upload      int64  `json:"upload"`
	Download    int64  `json:"download"`
}

type trafficTracker struct {
	activeProfileID    int64
	android            AndroidPlatform
	mu                 sync.RWMutex
	active             map[string]*trackedConnection
	pendingApp         map[coreruntime.AppTrafficKey]*AppTrafficDelta
	pendingDomain      map[string]*DomainTrafficDelta
	nextID             atomic.Uint64
	closedProxyUpload  atomic.Int64
	closedProxyDown    atomic.Int64
	closedDirectUpload atomic.Int64
	closedDirectDown   atomic.Int64
}

func newTrafficTracker(android AndroidPlatform) *trafficTracker {
	return &trafficTracker{
		android:       android,
		active:        make(map[string]*trackedConnection),
		pendingApp:    make(map[coreruntime.AppTrafficKey]*AppTrafficDelta),
		pendingDomain: make(map[string]*DomainTrafficDelta),
	}
}

func (t *trafficTracker) buildEntry(metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound, up, down *atomic.Int64, closer io.Closer) *trackedConnection {
	entry := t.newEntry(metadata, matchedRule, matchOutbound, up, down, closer)
	t.addEntry(entry)
	return entry
}

func (t *trafficTracker) newEntry(metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound, up, down *atomic.Int64, closer io.Closer) *trackedConnection {
	id := strconv.FormatUint(t.nextID.Add(1), 36)
	profileID, direct := coreruntime.TrafficRoute(matchOutbound, metadata.Network, t.activeProfileID)
	outboundTag := ""
	if matchOutbound != nil {
		outboundTag = matchOutbound.Tag()
	}
	ruleStr := "final"
	if matchedRule != nil {
		ruleStr = matchedRule.String()
	}
	domain := metadata.Domain
	if domain == "" && metadata.Destination.IsFqdn() {
		domain = metadata.Destination.Fqdn
	}
	process := ""
	if metadata.ProcessInfo != nil {
		if len(metadata.ProcessInfo.AndroidPackageNames) > 0 {
			process = metadata.ProcessInfo.AndroidPackageNames[0]
		} else if metadata.ProcessInfo.ProcessPath != "" {
			process = metadata.ProcessInfo.ProcessPath
		}
	}
	var srcAddr netip.AddrPort
	if metadata.Source.IsIP() {
		srcAddr = metadata.Source.AddrPort()
	}
	var origDstAddr netip.AddrPort
	if metadata.OriginDestination.IsValid() {
		origDstAddr = metadata.OriginDestination.AddrPort()
	} else if metadata.Destination.IsIP() {
		origDstAddr = metadata.Destination.AddrPort()
	}
	entry := &trackedConnection{
		id:           id,
		network:      metadata.Network,
		sourceAddr:   metadata.Source,
		destAddr:     metadata.Destination,
		domain:       domain,
		protocol:     metadata.Protocol,
		outbound:     outboundTag,
		isDirect:     direct,
		profileID:    profileID,
		rule:         ruleStr,
		process:      process,
		srcAddr:      srcAddr,
		origDstAddr:  origDstAddr,
		ownerChecked: process != "",
		startTimeMs:  time.Now().UnixMilli(),
		upload:       up,
		download:     down,
		closer:       closer,
	}
	return entry
}

func (t *trafficTracker) addEntry(entry *trackedConnection) {
	t.mu.Lock()
	t.active[entry.id] = entry
	t.mu.Unlock()
}

func isDirectOutbound(tag string) bool {
	return strings.EqualFold(tag, "direct")
}

func (t *trafficTracker) recordEntryDeltaLocked(entry *trackedConnection) {
	curUp := entry.upload.Load()
	curDown := entry.download.Load()
	prevUp := entry.drainedUp.Swap(curUp)
	prevDown := entry.drainedDown.Swap(curDown)
	upDelta := curUp - prevUp
	downDelta := curDown - prevDown
	if upDelta < 0 {
		upDelta = 0
	}
	if downDelta < 0 {
		downDelta = 0
	}
	if upDelta == 0 && downDelta == 0 {
		return
	}
	key := entry.process
	appKey := coreruntime.AppTrafficKey{App: key, ProfileID: entry.profileID}
	bucket, ok := t.pendingApp[appKey]
	if !ok {
		bucket = &AppTrafficDelta{App: key, ProfileID: entry.profileID}
		t.pendingApp[appKey] = bucket
	}
	if entry.isDirect || isDirectOutbound(entry.outbound) {
		bucket.DirectUp += upDelta
		bucket.DirectDown += downDelta
	} else {
		bucket.ProxyUp += upDelta
		bucket.ProxyDown += downDelta
	}
	if rootDom := normalizeRootDomain(entry.domain); rootDom != "" {
		db, ok := t.pendingDomain[rootDom]
		if !ok {
			db = &DomainTrafficDelta{Domain: rootDom}
			t.pendingDomain[rootDom] = db
		}
		if entry.isDirect || isDirectOutbound(entry.outbound) {
			db.DirectUp += upDelta
			db.DirectDown += downDelta
		} else {
			db.ProxyUp += upDelta
			db.ProxyDown += downDelta
		}
	}
}

func (t *trafficTracker) removeEntry(entry *trackedConnection) {
	t.mu.Lock()
	_, existed := t.active[entry.id]
	if existed {
		t.recordEntryDeltaLocked(entry)
		delete(t.active, entry.id)
	}
	process := entry.process // lazy owner resolution also writes under t.mu
	t.mu.Unlock()
	// Release io.Closer references promptly so closed sockets and TLS buffers are never
	// pinned by retained trackedConnection wrappers.
	entry.clearClosers()
	if existed {
		up := entry.upload.Load()
		down := entry.download.Load()
		if a := remote.current.Load(); a != nil {
			a.manager.Recent().Record(entry.network, entry.rule, entry.outbound, time.UnixMilli(entry.startTimeMs), up, down, agentmcp.ConnectionDetails{
				Destination: entry.destinationString(), Domain: entry.domain, Process: process, Failure: entry.failure.Load(),
			})
		}
		if entry.isDirect || isDirectOutbound(entry.outbound) {
			t.closedDirectUpload.Add(up)
			t.closedDirectDown.Add(down)
		} else {
			t.closedProxyUpload.Add(up)
			t.closedProxyDown.Add(down)
		}
	}
}

func (t *trafficTracker) RoutedConnection(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) net.Conn {
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	counter := bufio.NewInt64CounterConn(conn, []*atomic.Int64{up}, []*atomic.Int64{down})
	wrapped := &trackedConn{
		ExtendedConn: counter,
		tracker:      t,
	}
	wrapped.entry = t.buildEntry(metadata, matchedRule, matchOutbound, up, down, counter)
	return wrapped
}

func (t *trafficTracker) RoutedPacketConnection(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) N.PacketConn {
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	counter := bufio.NewInt64CounterPacketConn(conn, []*atomic.Int64{up}, nil, []*atomic.Int64{down}, nil)
	wrapped := &trackedPacketConn{
		PacketConn: counter,
		tracker:    t,
	}
	wrapped.entry = t.buildEntry(metadata, matchedRule, matchOutbound, up, down, counter)
	return wrapped
}

func (t *trafficTracker) RoutedFlow(ctx context.Context, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) tun.FlowTracker {
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	flow := &trackedFlow{
		tracker: t,
	}
	flow.entry = t.newEntry(metadata, matchedRule, matchOutbound, up, down, flow)
	return flow
}

func (t *trafficTracker) TotalsSplit() (proxyUp, proxyDown, directUp, directDown int64) {
	proxyUp = t.closedProxyUpload.Load()
	proxyDown = t.closedProxyDown.Load()
	directUp = t.closedDirectUpload.Load()
	directDown = t.closedDirectDown.Load()
	t.mu.RLock()
	for _, entry := range t.active {
		u := entry.upload.Load()
		d := entry.download.Load()
		if entry.isDirect || isDirectOutbound(entry.outbound) {
			directUp += u
			directDown += d
		} else {
			proxyUp += u
			proxyDown += d
		}
	}
	t.mu.RUnlock()
	return
}

func (t *trafficTracker) Total() (int64, int64) {
	pu, pd, du, dd := t.TotalsSplit()
	return pu + du, pd + dd
}

func (t *trafficTracker) Count() int {
	t.mu.RLock()
	defer t.mu.RUnlock()
	return len(t.active)
}

func networkToIPProto(network string) int32 {
	switch strings.ToLower(network) {
	case "tcp":
		return syscall.IPPROTO_TCP
	case "udp":
		return syscall.IPPROTO_UDP
	default:
		return 0
	}
}

func (t *trafficTracker) resolveMissingOwners() {
	t.resolveMissingOwnersFiltered(false)
}

func (t *trafficTracker) resolveMissingOwnersWithTraffic() {
	t.resolveMissingOwnersFiltered(true)
}

func (t *trafficTracker) resolveMissingOwnersFiltered(onlyWithTraffic bool) {
	if t.android == nil {
		return
	}
	type pendingLookup struct {
		entry   *trackedConnection
		proto   int32
		srcAddr netip.AddrPort
		dstAddr netip.AddrPort
	}
	var pending []pendingLookup
	t.mu.RLock()
	for _, entry := range t.active {
		if entry.ownerChecked || entry.process != "" {
			continue
		}
		if onlyWithTraffic && entry.upload.Load()+entry.download.Load() == 0 {
			continue
		}
		proto := networkToIPProto(entry.network)
		if proto == 0 || !entry.srcAddr.IsValid() || !entry.origDstAddr.IsValid() {
			continue
		}
		pending = append(pending, pendingLookup{
			entry:   entry,
			proto:   proto,
			srcAddr: entry.srcAddr,
			dstAddr: entry.origDstAddr,
		})
	}
	t.mu.RUnlock()

	if len(pending) == 0 {
		return
	}
	resolved := make([]string, len(pending))
	for i, item := range pending {
		uid := t.android.FindConnectionOwner(
			item.proto,
			item.srcAddr.Addr().String(),
			int32(item.srcAddr.Port()),
			item.dstAddr.Addr().String(),
			int32(item.dstAddr.Port()),
		)
		if uid >= 0 {
			resolved[i] = t.android.PackageNameByUid(uid)
		}
	}
	t.mu.Lock()
	for i, item := range pending {
		item.entry.ownerChecked = true
		if resolved[i] != "" && item.entry.process == "" {
			item.entry.process = resolved[i]
		}
	}
	t.mu.Unlock()
}

func (t *trafficTracker) DrainAppTrafficJson() string {
	t.resolveMissingOwnersWithTraffic()
	t.mu.Lock()
	for _, entry := range t.active {
		t.recordEntryDeltaLocked(entry)
	}
	if len(t.pendingApp) == 0 {
		t.mu.Unlock()
		return "[]"
	}
	out := make([]AppTrafficDelta, 0, len(t.pendingApp))
	for _, d := range t.pendingApp {
		if d.ProxyUp > 0 || d.ProxyDown > 0 || d.DirectUp > 0 || d.DirectDown > 0 {
			out = append(out, *d)
		}
	}
	t.pendingApp = make(map[coreruntime.AppTrafficKey]*AppTrafficDelta)
	t.mu.Unlock()
	if len(out) == 0 {
		return "[]"
	}
	data, err := json.Marshal(out)
	if err != nil {
		return "[]"
	}
	return string(data)
}

func (t *trafficTracker) DrainDomainTrafficJson() string {
	t.mu.Lock()
	for _, entry := range t.active {
		t.recordEntryDeltaLocked(entry)
	}
	if len(t.pendingDomain) == 0 {
		t.mu.Unlock()
		return "[]"
	}
	out := make([]DomainTrafficDelta, 0, len(t.pendingDomain))
	for _, d := range t.pendingDomain {
		if d.ProxyUp > 0 || d.ProxyDown > 0 || d.DirectUp > 0 || d.DirectDown > 0 {
			out = append(out, *d)
		}
	}
	t.pendingDomain = make(map[string]*DomainTrafficDelta)
	t.mu.Unlock()
	if len(out) == 0 {
		return "[]"
	}
	data, err := json.Marshal(out)
	if err != nil {
		return "[]"
	}
	return string(data)
}

func (t *trafficTracker) ConnectionsJson() string {
	t.resolveMissingOwners()
	t.mu.RLock()
	list := make([]ConnectionSnapshot, 0, len(t.active))
	for _, entry := range t.active {
		list = append(list, ConnectionSnapshot{
			ID:          entry.id,
			Network:     entry.network,
			Source:      entry.sourceString(),
			Destination: entry.destinationString(),
			Domain:      entry.domain,
			Protocol:    entry.protocol,
			Outbound:    entry.outbound,
			Rule:        entry.rule,
			Process:     entry.process,
			StartTimeMs: entry.startTimeMs,
			Upload:      entry.upload.Load(),
			Download:    entry.download.Load(),
		})
	}
	t.mu.RUnlock()

	sort.Slice(list, func(i, j int) bool {
		return list[i].StartTimeMs > list[j].StartTimeMs
	})
	data, _ := json.Marshal(list)
	return string(data)
}

func (t *trafficTracker) CloseByID(id string) bool {
	t.mu.RLock()
	entry, ok := t.active[id]
	t.mu.RUnlock()
	if !ok {
		return false
	}
	if c := entry.takeCloser(); c != nil {
		_ = c.Close()
	}
	t.removeEntry(entry)
	return true
}

func (t *trafficTracker) CloseAll() {
	t.mu.RLock()
	entries := make([]*trackedConnection, 0, len(t.active))
	for _, entry := range t.active {
		entries = append(entries, entry)
	}
	t.mu.RUnlock()
	for _, entry := range entries {
		if c := entry.takeCloser(); c != nil {
			_ = c.Close()
		}
		t.removeEntry(entry)
	}
}

func parseNetAddrIP(addr net.Addr) (netip.Addr, bool) {
	if addr == nil {
		return netip.Addr{}, false
	}
	switch v := addr.(type) {
	case *net.TCPAddr:
		if parsed, ok := netip.AddrFromSlice(v.IP); ok {
			u := parsed.Unmap()
			return u, !u.IsUnspecified()
		}
	case *net.UDPAddr:
		if parsed, ok := netip.AddrFromSlice(v.IP); ok {
			u := parsed.Unmap()
			return u, !u.IsUnspecified()
		}
	default:
		if host, _, err := net.SplitHostPort(addr.String()); err == nil {
			if parsed, err := netip.ParseAddr(host); err == nil {
				u := parsed.Unmap()
				return u, !u.IsUnspecified()
			}
		}
	}
	return netip.Addr{}, false
}

func isNetAddrIPv6(addr net.Addr) bool {
	ip, ok := parseNetAddrIP(addr)
	return ok && ip.Is6()
}

func (e *trackedConnection) recordRemoteAddr(addr net.Addr, closer io.Closer) {
	if ip, ok := parseNetAddrIP(addr); ok {
		if ip.Is6() {
			e.remoteFamily.Store(6)
		} else if ip.Is4() {
			e.remoteFamily.Store(4)
		}
	}
	if closer != nil {
		e.setRemoteCloser(closer)
	}
}

func (e *trackedConnection) setRemoteCloser(closer io.Closer) {
	e.remoteMu.Lock()
	e.remoteCloser = closer
	e.remoteMu.Unlock()
}

func (e *trackedConnection) sourceString() string {
	if e.source != "" {
		return e.source
	}
	if e.sourceAddr.IsValid() {
		return e.sourceAddr.String()
	}
	return ""
}

func (e *trackedConnection) destinationString() string {
	if e.destination != "" {
		return e.destination
	}
	if e.destAddr.IsValid() {
		return e.destAddr.String()
	}
	return ""
}

func (e *trackedConnection) takeCloser() io.Closer {
	e.remoteMu.Lock()
	c := e.closer
	e.closer = nil
	e.remoteMu.Unlock()
	return c
}

func (e *trackedConnection) takeRemoteCloser() io.Closer {
	e.remoteMu.Lock()
	c := e.remoteCloser
	e.remoteCloser = nil
	e.remoteMu.Unlock()
	return c
}

func (e *trackedConnection) clearClosers() {
	e.remoteMu.Lock()
	e.closer = nil
	e.remoteCloser = nil
	e.remoteMu.Unlock()
}

func isTrackedEntryIPv6(entry *trackedConnection) bool {
	switch entry.remoteFamily.Load() {
	case 6:
		return true
	case 4:
		// Outbound socket was definitively established over IPv4; never mis-classify
		// regardless of inbound client address family (e.g., [::1] mixed/SOCKS5 inbound).
		return false
	}
	// Fallback before outbound handshake (or for L3 TUN zero-copy flows where destination is concrete):
	// inspect ONLY destination IP, NEVER inbound srcAddr.
	if entry.origDstAddr.IsValid() && !entry.origDstAddr.Addr().IsUnspecified() {
		return entry.origDstAddr.Addr().Unmap().Is6()
	}
	if entry.destAddr.IsIP() && !entry.destAddr.Addr.IsUnspecified() {
		return entry.destAddr.Addr.Unmap().Is6()
	}
	if dst := entry.destinationString(); dst != "" {
		if host, _, err := net.SplitHostPort(dst); err == nil {
			if addr, err := netip.ParseAddr(host); err == nil && !addr.IsUnspecified() {
				return addr.Unmap().Is6()
			}
		}
	}
	return false
}

func (t *trafficTracker) CloseDirectIPv6() int {
	t.mu.RLock()
	var victims []*trackedConnection
	for _, entry := range t.active {
		if (entry.isDirect || isDirectOutbound(entry.outbound)) && isTrackedEntryIPv6(entry) {
			victims = append(victims, entry)
		}
	}
	t.mu.RUnlock()
	for _, entry := range victims {
		if rc := entry.takeRemoteCloser(); rc != nil {
			_ = rc.Close()
		}
		if c := entry.takeCloser(); c != nil {
			_ = c.Close()
		}
		t.removeEntry(entry)
	}
	return len(victims)
}

var (
	_ N.ConnHandshakeSuccess       = (*trackedConn)(nil)
	_ N.PacketConnHandshakeSuccess = (*trackedPacketConn)(nil)
)

type trackedConn struct {
	N.ExtendedConn
	tracker *trafficTracker
	entry   *trackedConnection
	once    sync.Once
}

func (c *trackedConn) ConnHandshakeSuccess(remoteConn net.Conn) error {
	if remoteConn != nil {
		c.entry.recordRemoteAddr(remoteConn.RemoteAddr(), remoteConn)
	}
	return N.ReportConnHandshakeSuccess(c.ExtendedConn, remoteConn)
}

func (c *trackedConn) HandshakeFailure(err error) error {
	if remote.current.Load() != nil {
		c.entry.failure.Store(agentmcp.HandshakeFailure(err))
	}
	if reporter, ok := common.Cast[N.HandshakeFailure](c.ExtendedConn); ok {
		return reporter.HandshakeFailure(err)
	}
	if tcp, ok := common.Cast[interface{ SetLinger(int) error }](c.ExtendedConn); ok {
		_ = tcp.SetLinger(0)
	}
	return nil
}

func (c *trackedConn) Close() error {
	c.once.Do(func() {
		c.tracker.removeEntry(c.entry)
	})
	return c.ExtendedConn.Close()
}

func (c *trackedConn) Upstream() any           { return c.ExtendedConn }
func (c *trackedConn) ReaderReplaceable() bool { return true }
func (c *trackedConn) WriterReplaceable() bool { return true }

type trackedPacketConn struct {
	N.PacketConn
	tracker *trafficTracker
	entry   *trackedConnection
	once    sync.Once
}

func (c *trackedPacketConn) PacketConnHandshakeSuccess(remotePacketConn net.PacketConn) error {
	if remotePacketConn != nil {
		if remoteConn, ok := common.Cast[net.Conn](remotePacketConn); ok {
			c.entry.recordRemoteAddr(remoteConn.RemoteAddr(), remotePacketConn)
		} else {
			c.entry.setRemoteCloser(remotePacketConn)
		}
	}
	return N.ReportPacketConnHandshakeSuccess(c.PacketConn, remotePacketConn)
}

func (c *trackedPacketConn) HandshakeFailure(err error) error {
	if remote.current.Load() != nil {
		c.entry.failure.Store(agentmcp.HandshakeFailure(err))
	}
	if reporter, ok := common.Cast[N.HandshakeFailure](c.PacketConn); ok {
		return reporter.HandshakeFailure(err)
	}
	if tcp, ok := common.Cast[interface{ SetLinger(int) error }](c.PacketConn); ok {
		_ = tcp.SetLinger(0)
	}
	return nil
}

func (c *trackedPacketConn) Close() error {
	c.once.Do(func() {
		c.tracker.removeEntry(c.entry)
	})
	return c.PacketConn.Close()
}

func (c *trackedPacketConn) Upstream() any           { return c.PacketConn }
func (c *trackedPacketConn) ReaderReplaceable() bool { return true }
func (c *trackedPacketConn) WriterReplaceable() bool { return true }

type trackedFlow struct {
	tracker  *trafficTracker
	entry    *trackedConnection
	mu       sync.Mutex
	handle   tun.FlowHandle
	attached bool
	closed   bool
}

func (f *trackedFlow) AttachFlow(handle tun.FlowHandle) {
	f.mu.Lock()
	if f.closed || f.attached {
		f.mu.Unlock()
		return
	}
	f.handle = handle
	f.attached = true
	f.tracker.addEntry(f.entry)
	f.mu.Unlock()
}

func (f *trackedFlow) CountForward(n int) {
	f.entry.upload.Add(int64(n))
}

func (f *trackedFlow) CountReverse(n int) {
	f.entry.download.Add(int64(n))
}

func (f *trackedFlow) FlowEstablished() {}

func (f *trackedFlow) CloseFlow(reason tun.FlowCloseReason) {
	f.mu.Lock()
	if f.closed {
		f.mu.Unlock()
		return
	}
	if reason == tun.FlowCloseReset {
		f.entry.failure.Store(agentmcp.ResetFailure())
	}
	wasAttached := f.attached
	f.closed = true
	f.mu.Unlock()
	if wasAttached {
		f.tracker.removeEntry(f.entry)
	}
}

func (f *trackedFlow) Close() error {
	f.mu.Lock()
	handle := f.handle
	alreadyClosed := f.closed
	wasAttached := f.attached
	f.closed = true
	f.mu.Unlock()
	if handle != nil {
		handle.CloseFlow()
	}
	if !alreadyClosed && wasAttached {
		f.tracker.removeEntry(f.entry)
	}
	return nil
}
