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

	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	"github.com/sagernet/sing-box/adapter"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/bufio"
	N "github.com/sagernet/sing/common/network"
)

var _ adapter.ConnectionTracker = (*trafficTracker)(nil)

type trackedConnection struct {
	id           string
	network      string
	source       string
	destination  string
	domain       string
	protocol     string
	outbound     string
	isDirect     bool
	rule         string
	process      string
	srcAddr      netip.AddrPort
	origDstAddr  netip.AddrPort
	ownerChecked bool
	startTimeMs  int64
	upload       *atomic.Int64
	download     *atomic.Int64
	closer       io.Closer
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
	android            AndroidPlatform
	mu                 sync.RWMutex
	active             map[string]*trackedConnection
	nextID             atomic.Uint64
	closedProxyUpload  atomic.Int64
	closedProxyDown    atomic.Int64
	closedDirectUpload atomic.Int64
	closedDirectDown   atomic.Int64
}

func newTrafficTracker(android AndroidPlatform) *trafficTracker {
	return &trafficTracker{
		android: android,
		active:  make(map[string]*trackedConnection),
	}
}

func (t *trafficTracker) buildEntry(metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound, up, down *atomic.Int64, closer io.Closer) *trackedConnection {
	entry := t.newEntry(metadata, matchedRule, matchOutbound, up, down, closer)
	t.addEntry(entry)
	return entry
}

func (t *trafficTracker) newEntry(metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound, up, down *atomic.Int64, closer io.Closer) *trackedConnection {
	id := strconv.FormatUint(t.nextID.Add(1), 36)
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
		source:       metadata.Source.String(),
		destination:  metadata.Destination.String(),
		domain:       domain,
		protocol:     metadata.Protocol,
		outbound:     outboundTag,
		isDirect:     coreruntime.IsDirectOutbound(matchOutbound, metadata.Network),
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

func (t *trafficTracker) removeEntry(entry *trackedConnection) {
	t.mu.Lock()
	_, existed := t.active[entry.id]
	if existed {
		delete(t.active, entry.id)
	}
	t.mu.Unlock()
	if existed {
		up := entry.upload.Load()
		down := entry.download.Load()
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

func (t *trafficTracker) ConnectionsJson() string {
	t.resolveMissingOwners()
	t.mu.RLock()
	list := make([]ConnectionSnapshot, 0, len(t.active))
	for _, entry := range t.active {
		list = append(list, ConnectionSnapshot{
			ID:          entry.id,
			Network:     entry.network,
			Source:      entry.source,
			Destination: entry.destination,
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
	if entry.closer != nil {
		_ = entry.closer.Close()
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
		if entry.closer != nil {
			_ = entry.closer.Close()
		}
		t.removeEntry(entry)
	}
}

type trackedConn struct {
	N.ExtendedConn
	tracker *trafficTracker
	entry   *trackedConnection
	once    sync.Once
}

func (c *trackedConn) Close() error {
	c.once.Do(func() {
		c.tracker.removeEntry(c.entry)
	})
	return c.ExtendedConn.Close()
}

func (c *trackedConn) Upstream() any            { return c.ExtendedConn }
func (c *trackedConn) ReaderReplaceable() bool  { return true }
func (c *trackedConn) WriterReplaceable() bool  { return true }

type trackedPacketConn struct {
	N.PacketConn
	tracker *trafficTracker
	entry   *trackedConnection
	once    sync.Once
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
	f.mu.Unlock()
	f.tracker.addEntry(f.entry)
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
