//go:build windows

package winbridge

import (
	"encoding/binary"
	"errors"
	"net/netip"
	"unsafe"
)

// RFC 1624 Eq. 3 uses one's complement arithmetic, including its two zeros.
func replaceWord(check, old, next uint16) uint16 {
	sum := uint32(^check) + uint32(^old) + uint32(next)
	sum = (sum & 0xffff) + (sum >> 16)
	return ^uint16(sum + (sum >> 16))
}

func (s *bridgeSession) rewriteTCP(p []byte, a *WinDivertAddress, v6 bool, hdr, offset int, port uint16) bool {
	old := binary.BigEndian.Uint16(p[offset:])
	swapIPAddrs(p, v6)
	binary.BigEndian.PutUint16(p[offset:], port)
	a.Flags &^= addrFlagOutbound
	// Both IP sums are invariant under an address swap. WinDivert clears the
	// validity bits for unfinished TX offload. IPv6 has no IP header checksum.
	if a.Flags&addrFlagTCPChecksum != 0 && (v6 || a.Flags&addrFlagIPChecksum != 0) {
		field := p[hdr+16:]
		binary.BigEndian.PutUint16(field, replaceWord(binary.BigEndian.Uint16(field), old, port))
		return true
	}
	return s.recalculate(p, a)
}

var errChecksum = errors.New("WinDivertHelperCalcChecksums failed")
var errNATConflict = errors.New("TCP relay tuple collision")
var errNATFull = errors.New("TCP relay table full")

func (e *tcpNatEntry) retired(now int64) bool {
	// Bound an abandoned handshake without invalidating ordinary SYN retries.
	return e.activeConns.Load() == 0 && (e.accepted.Load() || now-e.lastSeen.Load() > 30)
}

func (s *bridgeSession) recalculate(p []byte, a *WinDivertAddress) bool {
	a.Flags &^= addrFlagIPChecksum | addrFlagTCPChecksum | addrFlagUDPChecksum
	if calc := s.bridge.ops.calcChecksums; calc != nil && calc(p, a) {
		return true
	}
	s.recordReinjectErr(errChecksum)
	return false
}

func (s *bridgeSession) reinject(pkt []byte, addr *WinDivertAddress, recalc bool) {
	if !s.shuttingDown.Load() && (!recalc || s.recalculate(pkt, addr)) {
		s.sendPackets(pkt, unsafe.Slice(addr, 1))
	}
}

func (s *bridgeSession) handleOutboundPacket(pkt []byte, addr *WinDivertAddress) {
	if s.preparePacket(pkt, addr) {
		s.reinject(pkt, addr, false)
	}
}

func (s *bridgeSession) preparePacket(pkt []byte, addr *WinDivertAddress) bool {
	if len(pkt) < 20 {
		return true
	}
	ver := pkt[0] >> 4
	var (
		isV6   bool
		proto  uint8
		hdrLen int
		srcIP  netip.Addr
		dstIP  netip.Addr
	)
	if ver == 4 {
		ihl := int(pkt[0]&0x0f) * 4
		if ihl < 20 || len(pkt) < ihl || binary.BigEndian.Uint16(pkt[6:8])&0x3fff != 0 {
			return true
		}
		hdrLen = ihl
		proto = pkt[9]
		srcIP = netip.AddrFrom4([4]byte{pkt[12], pkt[13], pkt[14], pkt[15]})
		dstIP = netip.AddrFrom4([4]byte{pkt[16], pkt[17], pkt[18], pkt[19]})
	} else if ver == 6 {
		if len(pkt) < 40 {
			return true
		}
		isV6 = true
		hdrLen = 40
		proto = pkt[6]
		var s6, d6 [16]byte
		copy(s6[:], pkt[8:24])
		copy(d6[:], pkt[24:40])
		srcIP = netip.AddrFrom16(s6)
		dstIP = netip.AddrFrom16(d6)
	} else {
		return true
	}

	if proto == 6 { // TCP
		if len(pkt) < hdrLen+20 {
			return true
		}
		srcPort := binary.BigEndian.Uint16(pkt[hdrLen : hdrLen+2])
		dstPort := binary.BigEndian.Uint16(pkt[hdrLen+2 : hdrLen+4])
		tcpFlags := pkt[hdrLen+13]

		// Reply packet emitted by our local TCP relay back to the intercepted App
		if srcPort == s.relayPort {
			key := natKey{localIP: srcIP, remoteIP: dstIP, clientPort: dstPort}
			s.natMu.RLock()
			entry := s.tcpNat[key]
			s.natMu.RUnlock()
			if entry == nil {
				return false // drop stale relay packet
			}
			entry.lastSeen.Store(s.now.Load())
			return s.rewriteTCP(pkt, addr, isV6, hdrLen, hdrLen, entry.origDstPort)
		}

		// Always bypass LAN / private / loopback / multicast destinations
		if isBypassDestination(dstIP) {
			return true
		}

		// Fast path for already-tracked TCP flow
		key := natKey{localIP: srcIP, remoteIP: dstIP, clientPort: srcPort}
		s.natMu.RLock()
		existing := s.tcpNat[key]
		s.natMu.RUnlock()
		isSyn := tcpFlags&0x02 != 0 && tcpFlags&0x10 == 0
		// Retransmitted SYNs must keep the original reverse mapping.
		initialSeq := binary.BigEndian.Uint32(pkt[hdrLen+4:])
		if existing != nil && existing.origDstPort == dstPort && (!isSyn || (initialSeq == existing.initialSeq && !existing.retired(s.now.Load()))) {
			existing.lastSeen.Store(s.now.Load())
			return s.rewriteTCP(pkt, addr, isV6, hdrLen, hdrLen+2, s.relayPort)
		}

		// An inactive mapping may belong to a previous owner of a recycled port.
		if !isSyn {
			return true
		}

		if existing != nil {
			s.natMu.Lock()
			// A fresh SYN on the same four-tuple supersedes the previous
			// client even if its upstream relay is still draining.
			replaced := existing.origDstPort == dstPort && existing.initialSeq != initialSeq
			if s.tcpNat[key] == existing && (replaced || existing.retired(s.now.Load())) {
				delete(s.tcpNat, key)
			}
			s.natMu.Unlock()
		}
		pid := s.owner(flowKey{src: netip.AddrPortFrom(srcIP, srcPort), dst: netip.AddrPortFrom(dstIP, dstPort), proto: proto})
		if pid == 0 || pid == s.bridge.selfPID {
			return true
		}
		execPath := s.bridge.resolvePIDPath(pid, s.now.Load())
		if m := s.matcher.Load(); !m.permits(pid, s.bridge.selfPID, execPath) {
			return true
		}

		natEnt := &tcpNatEntry{
			origDstPort: dstPort,
			initialSeq:  initialSeq,
			pid:         pid,
			execPath:    execPath,
		}
		natEnt.lastSeen.Store(s.now.Load())
		s.natMu.Lock()
		// Two distinct target ports collapse to the same reflected tuple.
		// Never replace an accepted connection's reverse mapping.
		if s.tcpNat[key] != nil {
			s.natMu.Unlock()
			s.recordReinjectErr(errNATConflict)
			return false
		}
		if len(s.tcpNat) >= maxNAT {
			s.natMu.Unlock()
			s.recordReinjectErr(errNATFull)
			return false
		}
		s.tcpNat[key] = natEnt
		s.natMu.Unlock()

		return s.rewriteTCP(pkt, addr, isV6, hdrLen, hdrLen+2, s.relayPort)
	}

	if proto == 17 { // UDP
		if len(pkt) < hdrLen+8 {
			return true
		}
		if isBypassDestination(dstIP) {
			return true
		}
		srcPort := binary.BigEndian.Uint16(pkt[hdrLen : hdrLen+2])
		dstPort := binary.BigEndian.Uint16(pkt[hdrLen+2 : hdrLen+4])
		payload := pkt[hdrLen+8:]

		key := s.udpOwner(netip.AddrPortFrom(srcIP, srcPort), netip.AddrPortFrom(dstIP, dstPort))
		if key.pid == 0 || key.pid == s.bridge.selfPID {
			return true
		}
		execPath := s.bridge.resolvePIDPath(key.pid, s.now.Load())
		if !s.matcher.Load().permits(key.pid, s.bridge.selfPID, execPath) {
			return true
		}

		// Drop QUIC (UDP 443) for intercepted apps so Chromium/Electron/gRPC immediately fall back
		// to TCP 443, where our TLS SNI sniffer overrides GFW-poisoned / IPv6 destinations cleanly.
		if dstPort == 443 {
			return false
		}

		// Enqueue synchronously in packetLoop arrival order (non-blocking) so steady-state
		// UDP flows avoid per-packet goroutine allocation and preserve per-flow FIFO order.
		if s.cfg.RouteUDP != nil || s.cfg.ProxyDialer != nil {
			payloadCopy := borrowDatagram(len(payload))
			copy(payloadCopy, payload)
			ifIdx := addr.ifIdx()
			subIdx := binary.LittleEndian.Uint32(addr.Data[4:8])
			s.dispatchUDP(key, ifIdx, subIdx, execPath, payloadCopy)
			return false
		}
	}

	return true
}

func swapIPAddrs(pkt []byte, isV6 bool) {
	if !isV6 {
		var tmp [4]byte
		copy(tmp[:], pkt[12:16])
		copy(pkt[12:16], pkt[16:20])
		copy(pkt[16:20], tmp[:])
	} else {
		var tmp [16]byte
		copy(tmp[:], pkt[8:24])
		copy(pkt[8:24], pkt[24:40])
		copy(pkt[24:40], tmp[:])
	}
}
