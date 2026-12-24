//go:build windows

package winbridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func tcpSample(v6 bool, n int) []byte {
	hdr := 20
	if v6 {
		hdr = 40
	}
	p := make([]byte, n)
	if v6 {
		p[0] = 0x60
		p[6] = 6
		p[7] = 64
		binary.BigEndian.PutUint16(p[4:], uint16(n-40))
		src := netip.MustParseAddr("2001:db8::1").As16()
		dst := netip.MustParseAddr("2001:db8::2").As16()
		copy(p[8:], src[:])
		copy(p[24:], dst[:])
	} else {
		p[0] = 0x45
		p[8] = 64
		p[9] = 6
		binary.BigEndian.PutUint16(p[2:], uint16(n))
		copy(p[12:], []byte{192, 0, 2, 1, 198, 51, 100, 2})
	}
	binary.BigEndian.PutUint16(p[hdr:], 51001)
	binary.BigEndian.PutUint16(p[hdr+2:], 443)
	p[hdr+12] = 0x50
	p[hdr+13] = 0x10
	for i := hdr + 20; i < n; i++ {
		p[i] = byte(i)
	}
	fullTCP(p, &WinDivertAddress{})
	return p
}

func sumWords(data []byte, sum uint32) uint16 {
	for len(data) >= 2 {
		sum += uint32(binary.BigEndian.Uint16(data))
		data = data[2:]
	}
	if len(data) > 0 {
		sum += uint32(data[0]) << 8
	}
	for sum>>16 != 0 {
		sum = sum>>16 + sum&65535
	}
	return ^uint16(sum)
}

// Reference checksum includes the complete pseudo-header and odd final octet.
func fullTCP(p []byte, a *WinDivertAddress) bool {
	hdr, start := 20, 12
	if p[0]>>4 == 6 {
		hdr, start = 40, 8
	} else {
		clear(p[10:12])
		binary.BigEndian.PutUint16(p[10:], sumWords(p[:20], 0))
		a.Flags |= addrFlagIPChecksum
	}
	clear(p[hdr+16 : hdr+18])
	sum := uint32(len(p)-hdr) + 6
	for off := start; off < hdr; off += 2 {
		sum += uint32(binary.BigEndian.Uint16(p[off:]))
	}
	binary.BigEndian.PutUint16(p[hdr+16:], sumWords(p[hdr:], sum))
	a.Flags |= addrFlagTCPChecksum
	return true
}

func TestTCPChecksumOffload(t *testing.T) {
	if replaceWord(0xdd2f, 0x5555, 0x3285) != 0 {
		t.Fatal("RFC 1624 negative zero")
	}
	for _, v6 := range []bool{false, true} {
		hdr := 20
		if v6 {
			hdr = 40
		}
		for _, flags := range []uint32{0, addrFlagIPChecksum, addrFlagTCPChecksum, addrFlagIPChecksum | addrFlagTCPChecksum} {
			for _, n := range []int{hdr + 20, 151, 1500, 65535} {
				for _, off := range []int{hdr, hdr + 2} {
					p := tcpSample(v6, n)
					if flags&addrFlagTCPChecksum == 0 {
						p[hdr+16] ^= 255
					}
					if !v6 && flags&addrFlagIPChecksum == 0 {
						p[10] ^= 255
					}
					want := bytes.Clone(p)
					swapIPAddrs(want, v6)
					binary.BigEndian.PutUint16(want[off:], 32100)
					fullTCP(want, &WinDivertAddress{})
					a := WinDivertAddress{Flags: flags | addrFlagOutbound}
					calls := 0
					s := bridgeSession{bridge: &Bridge{ops: &divertOps{calcChecksums: func(p []byte, a *WinDivertAddress) bool { calls++; return fullTCP(p, a) }}}}
					fast := flags&addrFlagTCPChecksum != 0 && (v6 || flags&addrFlagIPChecksum != 0)
					if !s.rewriteTCP(p, &a, v6, hdr, off, 32100) || !bytes.Equal(p, want) || a.Flags&addrFlagOutbound != 0 || (calls == 0) != fast {
						t.Fatalf("v6=%v flags=%x n=%d off=%d calls=%d", v6, flags, n, off, calls)
					}
				}
			}
		}
	}
}

func TestMixedBatchAndMalformedTail(t *testing.T) {
	remote := netip.MustParseAddr("198.51.100.2")
	s := bridgeSession{ctx: context.Background(), bridge: New(), handle: 1, relayPort: 34000,
		tcpNat: map[natKey]*tcpNatEntry{{localIP: netip.MustParseAddr("192.0.2.1"), remoteIP: remote, clientPort: 51001}: {origDstPort: 443}}}
	straight := tcpSample(true, 111)
	rewrite := tcpSample(false, 70)
	dropped := tcpSample(false, 80)
	binary.BigEndian.PutUint16(dropped[20:], 34000)
	udp := buildUDPPacket(false, remote, 80, netip.MustParseAddr("127.0.0.1"), 40000, []byte{1, 2, 3})
	defer releaseDatagram(udp)
	stream := bytes.Join([][]byte{straight, dropped, rewrite, udp}, nil)
	var addrs [4]WinDivertAddress
	for i := range addrs {
		addrs[i].Timestamp = int64(i)
		addrs[i].Flags = addrFlagOutbound | addrFlagIPChecksum | addrFlagTCPChecksum
	}
	sent := 0
	s.bridge.ops = &divertOps{sendBatch: func(_ syscall.Handle, data []byte, a []WinDivertAddress) (uint32, error) {
		sent++
		if len(a) != 3 || a[1].Timestamp != 2 || a[2].Timestamp != 3 || !bytes.Equal(data[:111], straight) || !bytes.Equal(data[181:], udp) || binary.BigEndian.Uint16(data[111+22:]) != 34000 || a[1].Flags&addrFlagOutbound != 0 {
			t.Error("misaligned compacted batch")
		}
		return uint32(len(data)), nil
	}}
	for _, n := range []int{0, 1, 19, 40, len(stream) - 1} {
		if err := s.processBatch(stream[:n], addrs[:]); err == nil {
			t.Errorf("accepted %d bytes", n)
		}
	}
	if err := s.processBatch(stream, addrs[:]); err != nil || sent != 1 {
		t.Fatalf("send count %d: %v", sent, err)
	}
}

func testSocketConnect(k flowKey, pid uint32, endpoint uint64) WinDivertAddress {
	a := WinDivertAddress{Flags: 4 << 8}
	d := a.Data[:]
	binary.LittleEndian.PutUint64(d, endpoint)
	binary.LittleEndian.PutUint32(d[16:], pid)
	for i, ap := range []netip.AddrPort{k.src, k.dst} {
		raw := ap.Addr().As16()
		for j := range raw {
			d[20+16*i+j] = raw[15-j]
		}
		binary.LittleEndian.PutUint16(d[52+2*i:], ap.Port())
	}
	d[56] = k.proto
	return a
}

func TestSocketOwnerCache(t *testing.T) {
	k := flowKey{netip.MustParseAddrPort("192.0.2.1:51001"), netip.MustParseAddrPort("198.51.100.2:443"), 6}
	b := New()
	b.ops = &divertOps{lookupOwner: func(flowKey) uint32 { return 900 }}
	s := bridgeSession{bridge: b}
	s.now.Store(1)
	a := testSocketConnect(k, 123, 1)
	d := a.Data[:]
	if s.owner(k) != 900 {
		t.Fatal("expected IP Helper fallback")
	}
	s.owners.observe(&a, 1)
	if s.owner(k) != 123 {
		t.Fatal("lost event")
	}
	a.Flags = 7 << 8
	s.owners.observe(&a, 1)
	if s.owner(k) != 900 {
		t.Fatal("stale owner after close")
	}
	a.Flags = 4 << 8
	for i := 1; i <= flowLimit+2; i++ {
		binary.LittleEndian.PutUint16(d[52:], uint16(i))
		s.owners.observe(&a, 1)
	}
	if len(s.owners.entries) != flowLimit {
		t.Fatal("owner cache not bounded")
	}
	s.owners.expire(1 + flowTTL)
	if len(s.owners.entries) != 0 {
		t.Fatal("stale owners")
	}
}

func TestConnectDuringTableLookup(t *testing.T) {
	k := flowKey{netip.MustParseAddrPort("192.0.2.1:51001"), netip.MustParseAddrPort("198.51.100.2:443"), 6}
	s := bridgeSession{bridge: New()}
	s.bridge.ops = &divertOps{lookupOwner: func(flowKey) uint32 {
		a := testSocketConnect(k, 123, 1)
		s.owners.observe(&a, 1)
		return 0
	}}
	if pid := s.owner(k); pid != 123 {
		t.Fatalf("late table miss replaced CONNECT: %d", pid)
	}
}

func TestAbandonedHandshakePortReuse(t *testing.T) {
	key := natKey{localIP: netip.MustParseAddr("192.0.2.1"), remoteIP: netip.MustParseAddr("198.51.100.2"), clientPort: 51001}
	s := bridgeSession{bridge: New(), relayPort: 43001, tcpNat: map[natKey]*tcpNatEntry{
		key: {origDstPort: 443, initialSeq: 7},
	}}
	s.bridge.ops = &divertOps{lookupOwner: func(flowKey) uint32 { return 123 }}
	s.bridge.pidCache[123] = pidCacheItem{execPath: "other.exe", expireAt: 5}
	s.matcher.Store(newProcessMatcher(false, nil))
	s.now.Store(2)
	for i, flags := range []byte{2, 16} {
		p := tcpSample(false, 40)
		p[33] = flags
		binary.BigEndian.PutUint32(p[24:], uint32(100+i))
		a := WinDivertAddress{Flags: addrFlagOutbound}
		fullTCP(p, &a)
		if !s.preparePacket(p, &a) || a.Flags&addrFlagOutbound == 0 || binary.BigEndian.Uint16(p[22:]) != 443 {
			t.Fatalf("stale mapping captured new packet with flags %x", flags)
		}
	}
}

func TestUDPAssociationSurvivesOwnerRefresh(t *testing.T) {
	k := flowKey{netip.MustParseAddrPort("192.0.2.1:51001"), netip.MustParseAddrPort("198.51.100.2:9000"), 17}
	s := bridgeSession{bridge: New()}
	pid := uint32(123)
	s.bridge.ops = &divertOps{lookupOwner: func(flowKey) uint32 { return pid }}
	a := testSocketConnect(k, pid, 7)
	s.owners.observe(&a, 1)
	first := s.udpOwner(k.src, k.dst)
	s.now.Store(1 + flowTTL)
	s.owners.expire(s.now.Load())
	if s.udpOwner(k.src, k.dst) != first {
		t.Fatal("periodic PID validation changed the active association")
	}
	pid++
	s.now.Add(flowTTL)
	if next := s.udpOwner(k.src, k.dst); next.pid != pid || next.endpoint != 0 {
		t.Fatalf("recycled port retained old endpoint: %+v", next)
	}
}

func TestUDPFlowIsolation(t *testing.T) {
	d := &slowBurstUDPDialer{
		started: make(chan struct{}), release: make(chan struct{}),
	}
	s := bridgeSession{
		bridge: New(), ctx: context.Background(), cfg: Config{ProxyDialer: d},
		udpSesses: make(map[udpKey]*udpSession),
	}
	s.bridge.selfPID = 900
	s.bridge.pidCache[101] = pidCacheItem{execPath: "selected.exe", expireAt: 5}
	s.bridge.pidCache[202] = pidCacheItem{execPath: "other.exe", expireAt: 5}
	s.matcher.Store(&processMatcher{names: map[string]bool{"selected.exe": true}})
	s.now.Store(1)
	k := flowKey{netip.MustParseAddrPort("192.0.2.1:51001"), netip.MustParseAddrPort("198.51.100.2:9000"), 17}
	send := func(k flowKey, pid uint32, endpoint uint64) bool {
		a := testSocketConnect(k, pid, endpoint)
		s.owners.observe(&a, 1)
		pkt := buildUDPPacket(false, k.src.Addr(), k.src.Port(), k.dst.Addr(), k.dst.Port(), []byte("test"))
		defer releaseDatagram(pkt)
		return s.preparePacket(pkt, &WinDivertAddress{Flags: addrFlagOutbound})
	}
	defer func() {
		s.shuttingDown.Store(true)
		s.closeDatagrams()
		close(d.release)
		s.relayWG.Wait()
	}()
	other := flowKey{k.src, netip.MustParseAddrPort("198.51.100.3:9001"), 17}
	if send(k, 101, 1) || send(other, 101, 1) {
		t.Fatal("selected UDP went direct")
	}
	select {
	case <-d.started:
	case <-time.After(time.Second):
		t.Fatal("UDP dial never started")
	}
	s.udpMu.Lock()
	n := len(s.udpInflight)
	s.udpMu.Unlock()
	if n != 2 {
		t.Fatal("different destinations shared an association")
	}
	if !send(k, 202, 2) || !send(k, 900, 3) {
		t.Fatal("in-flight UDP dial captured a different owner")
	}
	if send(k, 101, 4) {
		t.Fatal("new socket was not intercepted")
	}
	old := testSocketConnect(k, 101, 1)
	old.Flags = 7 << 8
	s.closeUDP(s.owners.observe(&old, 1))
	key := s.udpOwner(k.src, k.dst)
	s.udpMu.Lock()
	pending := s.udpInflight[key]
	n = len(s.udpInflight)
	s.udpMu.Unlock()
	if key.endpoint != 4 || pending == nil || n != 2 {
		t.Fatal("late CLOSE did not retire exactly the old dial")
	}
}

func TestStopWithConcurrentBatchAndUDP(t *testing.T) {
	b := New()
	var ioCount, closed atomic.Int32
	var received atomic.Bool
	unblock := make(chan struct{})
	entered := make(chan struct{}, 2)
	var once sync.Once
	block := func(p []byte) (uint32, error) {
		ioCount.Add(1)
		defer ioCount.Add(-1)
		entered <- struct{}{}
		<-unblock
		return uint32(len(p)), nil
	}
	b.ops = &divertOps{
		open:       func([]byte) (syscall.Handle, error) { return 11, nil },
		openEvents: func() (syscall.Handle, error) { return 12, nil },
		recv: func(syscall.Handle, []byte, *WinDivertAddress) (uint32, error) {
			<-unblock
			return 0, syscall.Errno(995)
		},
		recvBatch: func(_ syscall.Handle, p []byte, _ []WinDivertAddress) (uint32, uint32, error) {
			if received.Swap(true) {
				<-unblock
				return 0, 0, syscall.Errno(995)
			}
			copy(p, tcpSample(false, 80))
			copy(p[80:], tcpSample(false, 80))
			return 160, 2, nil
		},
		send:      func(_ syscall.Handle, p []byte, _ *WinDivertAddress) (uint32, error) { return block(p) },
		sendBatch: func(_ syscall.Handle, p []byte, _ []WinDivertAddress) (uint32, error) { return block(p) },
		shutdown:  func(syscall.Handle, uint32) error { once.Do(func() { close(unblock) }); return nil },
		close: func(h syscall.Handle) error {
			if ioCount.Load() != 0 {
				t.Error("closed during send")
			}
			closed.Add(1)
			return nil
		},
	}
	if err := b.Start(Config{BypassMode: true}); err != nil {
		t.Fatal(err)
	}
	defer b.Stop()
	s := b.session
	done := make(chan struct{})
	go func() { defer close(done); s.reinject([]byte{1}, &WinDivertAddress{}, false) }()
	for i := 0; i < 2; i++ {
		select {
		case <-entered:
		case <-time.After(time.Second):
			t.Fatal("sends serialized")
		}
	}
	b.Stop()
	<-done
	if closed.Load() != 2 {
		t.Fatalf("closed %d handles", closed.Load())
	}
}

func TestIPHelperOwnerFallback(t *testing.T) {
	local := netip.MustParseAddrPort("192.0.2.2:50123")
	peer := netip.MustParseAddrPort("198.51.100.1:443")
	var table [4 + 2*24]byte
	binary.LittleEndian.PutUint32(table[:], 2)
	for i := range 2 {
		row := table[4+i*24:]
		copy(row[4:], local.Addr().AsSlice())
		binary.BigEndian.PutUint16(row[8:], local.Port())
		copy(row[12:], peer.Addr().AsSlice())
		binary.BigEndian.PutUint16(row[16:], 442+uint16(i))
		binary.LittleEndian.PutUint32(row[20:], uint32(90+i))
	}
	if tcpTablePID(table[:], local, peer) != 91 || tcpTablePID(table[:30], local, peer) != 0 {
		t.Fatal("matched an unrelated socket sharing the client port")
	}
	calls := 0
	s := bridgeSession{bridge: &Bridge{ops: &divertOps{lookupOwner: func(flowKey) uint32 { calls++; return 80 }}}}
	key := flowKey{local, peer, 17}
	if s.owner(key) != 80 || s.owner(key) != 80 || calls != 1 {
		t.Fatal("unconnected UDP repeatedly scanned the table")
	}
	s.now.Add(1)
	if s.owner(key) != 80 || calls != 2 {
		t.Fatal("stale UDP owner survived the next tick")
	}
}

func TestRelayNATCollision(t *testing.T) {
	key := natKey{localIP: netip.MustParseAddr("192.0.2.1"), remoteIP: netip.MustParseAddr("198.51.100.2"), clientPort: 51001}
	old := &tcpNatEntry{origDstPort: 8443}
	old.accepted.Store(true)
	old.activeConns.Store(1)
	b := New()
	b.ops = &divertOps{lookupOwner: func(flowKey) uint32 { return 987654 }}
	b.pidCache[987654] = pidCacheItem{execPath: "editor.exe", expireAt: 2}
	s := bridgeSession{bridge: b, tcpNat: map[natKey]*tcpNatEntry{key: old}, relayPort: 43001}
	s.matcher.Store(newProcessMatcher(true, nil))
	pkt := tcpSample(false, 60)
	pkt[33] = 2
	if s.preparePacket(pkt, &WinDivertAddress{}) || s.tcpNat[key] != old {
		t.Fatal("conflicting SYN replaced an accepted relay")
	}
	old.activeConns.Store(0)
	s.matcher.Store(newProcessMatcher(false, nil))
	if !s.preparePacket(pkt, &WinDivertAddress{}) || s.tcpNat[key] != nil {
		t.Fatal("an inactive mapping survived port reuse by an unselected process")
	}
}

func TestPendingSYNPreservesMapping(t *testing.T) {
	key := natKey{localIP: netip.MustParseAddr("192.0.2.1"), remoteIP: netip.MustParseAddr("198.51.100.2"), clientPort: 51001}
	pending := &tcpNatEntry{origDstPort: 443, initialSeq: 7}
	b := New()
	b.ops = &divertOps{lookupOwner: func(flowKey) uint32 { t.Fatal("retransmission looked up a new owner"); return 0 }}
	s := bridgeSession{bridge: b, tcpNat: map[natKey]*tcpNatEntry{key: pending}, relayPort: 43001}
	for range 3 {
		p := tcpSample(false, 60)
		p[33] = 2
		binary.BigEndian.PutUint32(p[24:], 7)
		a := WinDivertAddress{Flags: addrFlagIPChecksum | addrFlagTCPChecksum}
		if !s.preparePacket(p, &a) || binary.BigEndian.Uint16(p[22:]) != 43001 || s.tcpNat[key] != pending {
			t.Fatal("lost mapping during SYN retransmission before accept")
		}
	}
	if !pending.retired(31) {
		t.Fatal("abandoned handshake never expired")
	}
}

func TestStopIsolatesOutboundAndMetadata(t *testing.T) {
	for _, scenario := range []string{"slowDial", "eventClose", "eventShutdown"} {
		t.Run(scenario, func(t *testing.T) {
			b := New()
			b.stopWaitTimeout = time.Second
			network := make(chan struct{})
			second := make(chan struct{})
			events := make(chan struct{})
			entered := make(chan struct{})
			closed := make(chan struct{})
			var generation atomic.Int32
			var released atomic.Int32
			b.ops = &divertOps{
				open: func([]byte) (syscall.Handle, error) { return syscall.Handle(generation.Add(1)), nil },
				recv: func(h syscall.Handle, _ []byte, _ *WinDivertAddress) (uint32, error) {
					if h == 42 {
						close(entered)
						<-events
					} else if h == 1 {
						<-network
					} else {
						<-second
					}
					return 0, syscall.Errno(995)
				},
				shutdown: func(h syscall.Handle, _ uint32) error {
					if h == 42 {
						if scenario == "eventShutdown" {
							return syscall.Errno(5)
						}
						close(events)
					} else if h == 1 {
						close(network)
					} else {
						close(second)
					}
					return nil
				},
				close: func(h syscall.Handle) error {
					if h == 42 {
						close(closed)
						if scenario == "eventClose" {
							return syscall.Errno(5)
						}
					} else {
						released.Add(1)
					}
					return nil
				},
			}
			if scenario != "slowDial" {
				b.ops.openEvents = func() (syscall.Handle, error) { return 42, nil }
			}
			d := &slowBurstUDPDialer{started: make(chan struct{}), release: make(chan struct{}), conn: &fakePacketConn{closed: make(chan struct{})}}
			cfg := Config{BypassMode: true, ProxyDialer: d}
			if err := b.Start(cfg); err != nil {
				t.Fatal(err)
			}
			defer b.Stop()
			old := b.session
			if scenario == "slowDial" {
				key := udpKey{src: netip.MustParseAddrPort("192.0.2.2:50123"), dst: netip.MustParseAddrPort("198.51.100.1:53")}
				old.dispatchUDP(key, 0, 0, "", []byte("request"))
				entered = d.started
			}
			select {
			case <-entered:
			case <-time.After(time.Second):
				t.Fatal("worker did not start")
			}
			b.Stop()
			if released.Load() != 1 {
				t.Fatal("network handle pinned by unrelated worker")
			}
			if err := b.Start(cfg); err != nil {
				t.Fatal(err)
			}
			if scenario == "eventShutdown" {
				close(events)
			}
			if scenario == "slowDial" {
				close(d.release)
			} else {
				select {
				case <-closed:
				case <-time.After(time.Second):
					t.Fatal("leaked metadata handle")
				}
			}
			old.relayWG.Wait()
			if !b.IsActive() {
				t.Fatal("late cleanup stopped the new generation")
			}
		})
	}
}

func TestShutdownReleasesPendingDatagrams(t *testing.T) {
	key := udpKey{src: netip.MustParseAddrPort("192.0.2.5:12345")}
	pending := &udpPendingCreate{queued: [][]byte{borrowDatagram(1500)}}
	s := bridgeSession{udpInflight: map[udpKey]*udpPendingCreate{key: pending}}
	s.closeDatagrams()
	if pending.queued != nil || len(s.udpInflight) != 0 {
		t.Fatal("pending dial retained the packet queue after shutdown")
	}
}

func TestTCPRelayLocalAddress(t *testing.T) {
	first := netip.MustParseAddr("192.0.2.1")
	second := netip.MustParseAddr("192.0.2.2")
	peer := netip.MustParseAddr("198.51.100.2")
	b := New()
	b.selfPID = 900
	b.ops = &divertOps{lookupOwner: func(k flowKey) uint32 {
		if k.src.Addr() == second && k.dst.Port() == 443 {
			return 202
		}
		return 101
	}}
	b.pidCache[101] = pidCacheItem{execPath: "selected.exe", expireAt: 10}
	b.pidCache[202] = pidCacheItem{execPath: "other.exe", expireAt: 10}
	s := bridgeSession{bridge: b, relayPort: 40000, tcpNat: make(map[natKey]*tcpNatEntry)}
	s.matcher.Store(&processMatcher{names: map[string]bool{"selected.exe": true}})

	send := func(local netip.Addr, src, dst uint16, flags byte, seq uint32) uint16 {
		t.Helper()
		p := tcpSample(false, 40)
		copy(p[12:], local.AsSlice())
		binary.BigEndian.PutUint16(p[20:], src)
		binary.BigEndian.PutUint16(p[22:], dst)
		binary.BigEndian.PutUint32(p[24:], seq)
		p[33] = flags
		a := WinDivertAddress{Flags: addrFlagOutbound}
		fullTCP(p, &a)
		if !s.preparePacket(p, &a) {
			t.Fatal("unexpected drop")
		}
		if src == s.relayPort {
			return binary.BigEndian.Uint16(p[20:])
		}
		return binary.BigEndian.Uint16(p[22:])
	}
	if send(first, 51001, 443, 2, 10) != s.relayPort {
		t.Fatal("first SYN not intercepted")
	}
	entry := s.tcpNat[natKey{localIP: first, remoteIP: peer, clientPort: 51001}]
	entry.activeConns.Store(1)
	entry.accepted.Store(true)
	if send(second, 51001, 443, 2, 20) != 443 || send(second, 51001, 443, 16, 21) != 443 {
		t.Fatal("another interface captured a direct handshake")
	}
	if send(second, 51001, 8443, 2, 30) != s.relayPort ||
		send(first, s.relayPort, 51001, 16, 11) != 443 ||
		send(second, s.relayPort, 51001, 16, 31) != 8443 {
		t.Fatal("shared source port lost its per-interface reverse mapping")
	}
	s.matcher.Store(newProcessMatcher(false, nil))
	if send(first, 51001, 443, 2, 40) != 443 || send(first, 51001, 443, 16, 41) != 443 {
		t.Fatal("a draining relay captured a new connection on the same tuple")
	}
}

func TestUDPIdentityAcrossLateConnect(t *testing.T) {
	k := flowKey{netip.MustParseAddrPort("192.0.2.1:51001"), netip.MustParseAddrPort("198.51.100.2:9000"), 17}
	s := bridgeSession{bridge: New()}
	lookups := 0
	s.bridge.ops = &divertOps{lookupOwner: func(flowKey) uint32 {
		lookups++
		return 101
	}}
	s.now.Store(1)
	first := s.udpOwner(k.src, k.dst)
	a := testSocketConnect(k, 101, 1234)
	s.owners.observe(&a, 1)
	if s.udpOwner(k.src, k.dst) != first {
		t.Fatal("late CONNECT split the first association")
	}
	s.now.Store(33)
	s.owners.expire(33)
	if s.udpOwner(k.src, k.dst) != first || lookups != 2 {
		t.Fatal("idle association must revalidate the PID without losing its identity")
	}
	a.Flags = 7 << 8
	if closed := s.owners.observe(&a, 33); closed != first {
		t.Fatal("CLOSE did not retire the original IP Helper association")
	}
	second := s.udpOwner(k.src, k.dst)
	if second == first {
		t.Fatal("new socket inherited the previous association")
	}
	next := testSocketConnect(k, 101, 5678)
	s.owners.observe(&next, 33)
	s.owners.observe(&a, 33)
	if s.udpOwner(k.src, k.dst) != second {
		t.Fatal("a delayed CLOSE removed the new socket")
	}
	replaced := testSocketConnect(k, 101, 7890)
	s.owners.observe(&replaced, 33)
	if s.udpOwner(k.src, k.dst) == second {
		t.Fatal("a new endpoint reused the same process's old association")
	}
}
