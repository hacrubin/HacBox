//go:build windows

package winbridge

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"net/netip"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

var (
	errUDPWrite  = errors.New("UDP outbound write")
	errUDPCreate = errors.New("UDP outbound open")
	// Retain at most 1 MiB per tier. A jumbo reply cannot poison the MTU pool.
	datagrams = [...]*bufferPool{newBufferPool(2048, 512), newBufferPool(8192, 128), newBufferPool(65535, 16)}
)

func borrowDatagram(n int) []byte {
	for _, pool := range datagrams {
		if n <= pool.size {
			return pool.take(n)
		}
	}
	return make([]byte, n)
}

func releaseDatagram(p []byte) {
	for _, pool := range datagrams {
		if cap(p) == pool.size {
			pool.put(p)
			return
		}
	}
}

func releaseQueue(q [][]byte) {
	for i, payload := range q {
		releaseDatagram(payload)
		q[i] = nil
	}
}

func (sess *udpSession) close() {
	sess.closeOnce.Do(func() {
		if sess.cancel != nil {
			sess.cancel()
		}
		if sess.conn != nil {
			_ = sess.conn.Close()
		}
	})
}

func (s *bridgeSession) closeDatagrams() {
	s.udpMu.Lock()
	sessions := s.udpSesses
	s.udpSesses = nil
	// A dialer may return long after shutdown. Detach the pooled data
	// under the same lock used by createAndDrainUDP to claim the queue.
	for _, pending := range s.udpInflight {
		releaseQueue(pending.queued)
		pending.queued = nil
	}
	clear(s.udpInflight)
	s.udpMu.Unlock()
	for _, sess := range sessions {
		sess.close()
	}
}

// A CLOSE belongs to one socket generation. An unfinished dial must
// neither publish its connection nor take the next owner's queue.
func (s *bridgeSession) closeUDP(key udpKey) {
	s.udpMu.Lock()
	if pending := s.udpInflight[key]; pending != nil {
		delete(s.udpInflight, key)
		pending.cancel()
		releaseQueue(pending.queued)
		pending.queued = nil
	}
	sess := s.udpSesses[key]
	delete(s.udpSesses, key)
	s.udpMu.Unlock()
	if sess != nil {
		s.relayWG.Go(sess.close)
	}
}

func (sess *udpSession) enqueueAsync(s *bridgeSession, payload []byte) {
	sess.writeMu.Lock()
	if len(sess.writeQ) >= maxUDPQueuedPerKey {
		sess.writeMu.Unlock()
		s.udpQueueDrops.Add(1)
		releaseDatagram(payload)
		return
	}
	sess.writeQ = append(sess.writeQ, payload)
	start := !sess.writing
	sess.writing = true
	sess.writeMu.Unlock()
	if start {
		s.relayWG.Go(func() { sess.drainWriteQueue(s) })
	}
}

func (sess *udpSession) drainWriteQueue(s *bridgeSession) {
	for {
		sess.writeMu.Lock()
		if len(sess.writeQ) == 0 || s.ctx.Err() != nil || s.shuttingDown.Load() {
			releaseQueue(sess.writeQ)
			sess.writeQ = nil
			sess.writing = false
			sess.writeMu.Unlock()
			return
		}
		payload := sess.writeQ[0]
		sess.writeQ[0] = nil
		sess.writeQ = sess.writeQ[1:]
		if len(sess.writeQ) == 0 {
			sess.writeQ = nil
		}
		conn := sess.conn
		sess.writeMu.Unlock()

		if conn != nil {
			// Bound a stalled write independently of the receive deadline.
			_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if _, err := conn.WriteTo(payload, net.UDPAddrFromAddrPort(sess.key.dst)); err != nil && !s.shuttingDown.Load() {
				s.recordReinjectErr(errUDPWrite)
			}
		}
		releaseDatagram(payload)
	}
}

// dispatchUDP enqueues a UDP datagram without blocking packetLoop, preserving per-flow
// arrival order while spawning at most one goroutine per new flow or idle drainer.
func (s *bridgeSession) dispatchUDP(key udpKey, ifIdx, subIdx uint32, execPath string, payload []byte) {
	s.udpMu.Lock()
	if s.shuttingDown.Load() || s.ctx.Err() != nil {
		s.udpMu.Unlock()
		releaseDatagram(payload)
		return
	}
	if sess := s.udpSesses[key]; sess != nil {
		sess.lastActive.Store(s.now.Load())
		s.udpMu.Unlock()
		sess.enqueueAsync(s, payload)
		return
	}
	if pend := s.udpInflight[key]; pend != nil {
		if len(pend.queued) < maxUDPQueuedPerKey {
			pend.queued = append(pend.queued, payload)
		} else {
			s.udpQueueDrops.Add(1)
			releaseDatagram(payload)
		}
		s.udpMu.Unlock()
		return
	}
	if len(s.udpInflight) >= maxUDPInflightCreates || len(s.udpSesses)+len(s.udpInflight) >= maxUDPSessions {
		s.udpMu.Unlock()
		releaseDatagram(payload)
		s.udpInflightDrops.Add(1)
		return
	}
	ctx, cancel := context.WithCancel(s.ctx)
	pending := &udpPendingCreate{queued: [][]byte{payload}, cancel: cancel}
	if s.udpInflight == nil {
		s.udpInflight = make(map[udpKey]*udpPendingCreate)
	}
	s.udpInflight[key] = pending
	s.udpMu.Unlock()

	s.relayWG.Go(func() { s.createAndDrainUDP(ctx, key, pending, ifIdx, subIdx, execPath) })
}

func (s *bridgeSession) createAndDrainUDP(ctx context.Context, key udpKey, pending *udpPendingCreate, ifIdx, subIdx uint32, execPath string) {
	var (
		conn net.PacketConn
		err  error
	)
	if s.cfg.RouteUDP != nil {
		conn, err = s.cfg.RouteUDP(ctx, key.src, key.dst, key.pid, execPath)
	} else {
		conn, err = s.cfg.ProxyDialer.ListenPacket(ctx, M.SocksaddrFromNetIP(key.dst))
	}

	s.udpMu.Lock()
	current := s.udpInflight[key] == pending
	if current {
		delete(s.udpInflight, key)
	}
	queued := pending.queued
	pending.queued = nil
	if !current || err != nil || ctx.Err() != nil || s.shuttingDown.Load() {
		s.udpMu.Unlock()
		if err != nil && ctx.Err() == nil && !s.shuttingDown.Load() {
			s.recordReinjectErr(errUDPCreate)
		}
		pending.cancel()
		releaseQueue(queued)
		if conn != nil {
			_ = conn.Close()
		}
		return
	}

	// Publish the initial queue and its writer together so new packets
	// cannot overtake the burst received during the SOCKS handshake.
	sess := &udpSession{
		key:        key,
		origIfIdx:  ifIdx,
		origSubIdx: subIdx,
		isV6:       key.src.Addr().Is6(),
		conn:       conn,
		cancel:     pending.cancel,
		writeQ:     queued,
		writing:    true,
	}
	sess.lastActive.Store(s.now.Load())
	s.udpSesses[key] = sess
	s.udpMu.Unlock()
	s.relayWG.Go(func() { s.udpReadLoop(ctx, sess) })
	sess.drainWriteQueue(s)
}

func (s *bridgeSession) udpReadLoop(ctx context.Context, sess *udpSession) {
	buf := borrowDatagram(65535)
	defer releaseDatagram(buf)
	for {
		_ = sess.conn.SetReadDeadline(time.Now().Add(45 * time.Second))
		n, from, err := sess.conn.ReadFrom(buf)
		if err != nil {
			break
		}
		if ctx.Err() != nil || s.shuttingDown.Load() || n == 0 {
			break
		}
		sess.lastActive.Store(s.now.Load())
		fromAddr := M.SocksaddrFromNet(from)
		if !fromAddr.IsValid() || !fromAddr.Addr.IsValid() {
			continue
		}
		fromIP := fromAddr.Addr.Unmap()
		if fromIP.Is6() != sess.isV6 {
			continue
		}
		// Don't inject a late reply into a recycled local port.
		if s.udpOwner(sess.key.src, sess.key.dst) != sess.key {
			break
		}
		pkt := buildUDPPacket(sess.isV6, fromIP, fromAddr.Port, sess.key.src.Addr(), sess.key.src.Port(), buf[:n])
		if len(pkt) == 0 {
			continue
		}
		var addr WinDivertAddress
		if sess.isV6 {
			addr.Flags |= addrFlagIPv6
		}
		binary.LittleEndian.PutUint32(addr.Data[0:4], sess.origIfIdx)
		binary.LittleEndian.PutUint32(addr.Data[4:8], sess.origSubIdx)
		s.reinject(pkt, &addr, true)
		releaseDatagram(pkt)
	}

	s.udpMu.Lock()
	if cur := s.udpSesses[sess.key]; cur == sess {
		delete(s.udpSesses, sess.key)
	}
	s.udpMu.Unlock()
	sess.close()
}

func buildUDPPacket(isV6 bool, srcIP netip.Addr, srcPort uint16, dstIP netip.Addr, dstPort uint16, payload []byte) []byte {
	udpLen := 8 + len(payload)
	if !isV6 {
		if !srcIP.Is4() || !dstIP.Is4() {
			return nil
		}
		totalLen := 20 + udpLen
		if totalLen > 65535 {
			return nil
		}
		pkt := borrowDatagram(totalLen)
		clear(pkt[:28])
		pkt[0] = 0x45
		binary.BigEndian.PutUint16(pkt[2:4], uint16(totalLen))
		pkt[8] = 64 // TTL
		pkt[9] = 17 // UDP
		s4 := srcIP.As4()
		d4 := dstIP.As4()
		copy(pkt[12:16], s4[:])
		copy(pkt[16:20], d4[:])
		binary.BigEndian.PutUint16(pkt[20:22], srcPort)
		binary.BigEndian.PutUint16(pkt[22:24], dstPort)
		binary.BigEndian.PutUint16(pkt[24:26], uint16(udpLen))
		copy(pkt[28:], payload)
		return pkt
	}
	if !srcIP.Is6() || !dstIP.Is6() {
		return nil
	}
	totalLen := 40 + udpLen
	if totalLen > 65535 {
		return nil
	}
	pkt := borrowDatagram(totalLen)
	clear(pkt[:48])
	pkt[0] = 0x60
	binary.BigEndian.PutUint16(pkt[4:6], uint16(udpLen))
	pkt[6] = 17 // UDP
	pkt[7] = 64 // HopLimit
	s16 := srcIP.As16()
	d16 := dstIP.As16()
	copy(pkt[8:24], s16[:])
	copy(pkt[24:40], d16[:])
	binary.BigEndian.PutUint16(pkt[40:42], srcPort)
	binary.BigEndian.PutUint16(pkt[42:44], dstPort)
	binary.BigEndian.PutUint16(pkt[44:46], uint16(udpLen))
	copy(pkt[48:], payload)
	return pkt
}
