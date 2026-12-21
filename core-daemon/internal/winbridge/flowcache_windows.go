//go:build windows

package winbridge

import (
	"encoding/binary"
	"fmt"
	"net/netip"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// SOCKET_CONNECT precedes the SYN, unlike FLOW_ESTABLISHED. Short expiry
// limits stale PID reuse if a close event is lost during a burst.
const (
	flowLimit      = 8192
	flowTTL        = 15
	udpIdleSeconds = 60
	maxPIDPaths    = 2048
	maxNAT         = 32768
	maxUDPSessions = 512 // At most 32 MiB of active receive buffers.
)

type flowKey struct {
	src, dst netip.AddrPort
	proto    byte
}

type flowOwner struct {
	pid      uint32
	until    int64
	endpoint uint64
	fallback uint64
}

// A late CONNECT supplies a driver endpoint for CLOSE, but must not change
// the identity already used by the dial queue and reply reader.
func (o flowOwner) udpKey(k flowKey) udpKey {
	key := udpKey{src: k.src, dst: k.dst, pid: o.pid, fallback: o.fallback}
	if o.fallback == 0 {
		key.endpoint = o.endpoint
	}
	return key
}

type ownerCache struct {
	mu           sync.RWMutex
	entries      map[flowKey]flowOwner
	nextFallback uint64
}

func (c *ownerCache) expire(now int64) {
	c.mu.Lock()
	for k, v := range c.entries {
		// An idle reader can still receive a reply after the PID expires.
		// resolveOwner revalidates the PID before reusing this identity.
		if k.proto == 17 && now-v.until <= udpIdleSeconds {
			continue
		}
		if v.until <= now {
			delete(c.entries, k)
		}
	}
	c.mu.Unlock()
}

// WinDivert stores each address as four host-order words, least significant
// word first. IPv4 occupies the low word of an IPv4-mapped IPv6 address.
func socketIP(bytes []byte) netip.Addr {
	var raw [16]byte
	for i := range raw {
		raw[15-i] = bytes[i]
	}
	return netip.AddrFrom16(raw).Unmap()
}

func (c *ownerCache) observe(addr *WinDivertAddress, now int64) udpKey {
	// SOCKET union: endpoint IDs at 0/8, PID at 16, IPs at 20/36, host-order
	// ports at 52/54 and protocol at 56. Event is byte 1 of the flags word.
	d := addr.Data[:]
	event := byte(addr.Flags >> 8)
	le := binary.LittleEndian
	k := flowKey{netip.AddrPortFrom(socketIP(d[20:]), le.Uint16(d[52:])), netip.AddrPortFrom(socketIP(d[36:]), le.Uint16(d[54:])), d[56]}
	if k.src.Port() == 0 || k.dst.Port() == 0 || k.src.Addr().IsUnspecified() {
		return udpKey{}
	}
	endpoint := le.Uint64(d)
	pid := le.Uint32(d[16:])
	c.mu.Lock()
	defer c.mu.Unlock()
	current := c.entries[k]
	owner := flowOwner{pid: pid, endpoint: endpoint, until: now + flowTTL}
	if event == 7 {
		if current.endpoint == endpoint && current.pid == pid {
			delete(c.entries, k)
			owner = current
		}
		if k.proto == 17 {
			return owner.udpKey(k)
		}
	} else if event == 4 {
		if k.proto == 17 && current.pid == pid && (current.endpoint == 0 || current.endpoint == endpoint) {
			owner.fallback = current.fallback
		}
		c.storeLocked(k, owner)
	}
	return udpKey{}
}

func (c *ownerCache) storeLocked(k flowKey, v flowOwner) {
	if c.entries == nil {
		c.entries = make(map[flowKey]flowOwner)
	}
	if _, exists := c.entries[k]; !exists && len(c.entries) >= flowLimit {
		for victim := range c.entries {
			delete(c.entries, victim)
			break
		}
	}
	c.entries[k] = v
}

func (s *bridgeSession) owner(k flowKey) uint32 {
	return s.resolveOwner(k).pid
}

func (s *bridgeSession) resolveOwner(k flowKey) flowOwner {
	c := &s.owners
	c.mu.RLock()
	owner := c.entries[k]
	c.mu.RUnlock()
	if owner.until > s.now.Load() {
		return owner
	}
	fallback := lookupOwner
	if s.bridge.ops != nil && s.bridge.ops.lookupOwner != nil {
		fallback = s.bridge.ops.lookupOwner
	}
	pid := fallback(k)

	// A CONNECT event received during the table walk is newer than the
	// snapshot, including when IP Helper failed to find the initial SYN.
	c.mu.Lock()
	defer c.mu.Unlock()
	now := s.now.Load()
	current := c.entries[k]
	if current.until > now {
		return current
	}
	owner = flowOwner{pid: pid}
	if k.proto == 17 && pid != 0 {
		// Unconnected UDP may never produce a CONNECT. Give each new
		// binding its own identity even when a process reuses the port.
		if current.pid == pid {
			owner = current
		} else {
			c.nextFallback++
			owner.fallback = c.nextFallback
		}
		owner.until = now + 1
		if owner.endpoint != 0 {
			owner.until = now + flowTTL
		}
		c.storeLocked(k, owner)
	}
	return owner
}

func (s *bridgeSession) udpOwner(src, dst netip.AddrPort) udpKey {
	k := flowKey{src, dst, 17}
	return s.resolveOwner(k).udpKey(k)
}

func lookupOwner(k flowKey) uint32 {
	ip := k.src.Addr()
	if k.proto == 6 {
		return findTCPOwnerPID(k.src, k.dst)
	}
	return findUDPOwnerPID(ip.Is6(), ip, k.src.Port())
}

func (b *Bridge) openEvents() (syscall.Handle, error) {
	filter := append([]byte("!loopback and (tcp or udp) and (event == CONNECT or event == CLOSE)"), 0)
	// Layer 3, SNIFF | RECV_ONLY. Metadata failure must never block traffic.
	h, _, err := b.procOpen.Call(uintptr(unsafe.Pointer(&filter[0])), 3, 0, 1|4)
	if syscall.Handle(h) == syscall.InvalidHandle || h == 0 {
		return 0, err
	}
	return syscall.Handle(h), nil
}

func (s *bridgeSession) eventLoop() {
	defer close(s.eventDone)
	var a WinDivertAddress
	for !s.shuttingDown.Load() {
		if _, err := s.bridge.ops.recv(s.eventHandle, nil, &a); err != nil {
			if !s.shuttingDown.Load() {
				s.cfg.warn(fmt.Errorf("socket event stream stopped, using IP Helper: %w", err))
			}
			return
		}
		if closed := s.owners.observe(&a, s.now.Load()); closed.pid != 0 {
			s.closeUDP(closed)
		}
	}
}

// An auxiliary receive may outlive the network handle on driver errors.
// Keep its handle pinned until that receive returns, without delaying the
// next network generation. A pending listener forces IP Helper fallback.
func (s *bridgeSession) stopEvents() {
	released := make(chan struct{})
	go func() {
		defer close(released)
		ops := s.bridge.ops
		h := s.eventHandle
		if ops != nil && ops.shutdown != nil {
			if err := ops.shutdown(h, winDivertShutdownBoth); err != nil {
				s.cfg.warn(fmt.Errorf("socket event shutdown: %w", err))
				if retry := ops.shutdown(h, winDivertShutdownBoth); retry != nil && s.bridge.dll != nil {
					s.cfg.warn(windows.CancelIoEx(windows.Handle(h), nil))
				}
			}
		}
		if s.eventDone != nil {
			<-s.eventDone
		}
		if ops != nil && ops.close != nil {
			if err := ops.close(h); err != nil {
				s.cfg.warn(fmt.Errorf("socket event close: %w", err))
				// Never accumulate unconfirmed metadata handles on every restart.
				if err != syscall.Errno(6) {
					return
				}
			}
		}
		s.bridge.eventsBusy.Store(false)
	}()
	select {
	case <-released:
	case <-time.After(50 * time.Millisecond):
		s.cfg.warn(fmt.Errorf("socket event listener still draining, using IP Helper"))
	}
}

// IP Helper ports are network-order uint16s in the low half of DWORDs.
// A shared source port alone does not establish ownership of an outbound SYN.
func findTCPOwnerPID(local, remote netip.AddrPort) uint32 {
	table := ownerTable(procGetExtTcpTable, local.Addr().Is6(), tcpTableOwnerPIDAll)
	return tcpTablePID(table, local, remote)
}

func ownerTable(proc *syscall.LazyProc, v6 bool, class uintptr) []byte {
	family := uintptr(afInet)
	if v6 {
		family = afInet6
	}
	var size uint32
	_, _, _ = proc.Call(0, uintptr(unsafe.Pointer(&size)), 0, family, class, 0)
	if size < 4 {
		return nil
	}
	// Leave room for endpoints created between the size and data queries.
	buf := make([]byte, int(size)+256)
	size = uint32(len(buf))
	ret, _, _ := proc.Call(uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&size)), 0, family, class, 0)
	if ret != 0 || size < 4 || int(size) > len(buf) {
		return nil
	}
	return buf[:size]
}

func tcpTablePID(table []byte, local, remote netip.AddrPort) uint32 {
	if len(table) < 4 {
		return 0
	}
	// TCP4 starts with State. TCP6 moves State behind the remote scope and port.
	size, ip, port, dst, dport, width := 24, 4, 8, 12, 16, 4
	if local.Addr().Is6() {
		size, ip, port, dst, dport, width = 56, 0, 20, 24, 44, 16
	}
	n := int(binary.LittleEndian.Uint32(table))
	data := table[4:]
	for ; n > 0 && len(data) >= size; n, data = n-1, data[size:] {
		if binary.BigEndian.Uint16(data[port:]) != local.Port() {
			continue
		}
		addr, _ := netip.AddrFromSlice(data[ip : ip+width])
		if addr != local.Addr() {
			continue
		}
		if remote.IsValid() {
			peer, _ := netip.AddrFromSlice(data[dst : dst+width])
			if peer != remote.Addr() || binary.BigEndian.Uint16(data[dport:]) != remote.Port() {
				continue
			}
		}
		return binary.LittleEndian.Uint32(data[size-4:])
	}
	return 0
}

func findUDPOwnerPID(isV6 bool, localIP netip.Addr, localPort uint16) uint32 {
	table := ownerTable(procGetExtUdpTable, isV6, udpTableOwnerPID)
	if len(table) < 4 {
		return 0
	}
	// UDP has no peer column. Prefer an exact interface over a wildcard bind.
	size, port, width := 12, 4, 4
	if isV6 {
		size, port, width = 28, 20, 16
	}
	var wildcard uint32
	n := int(binary.LittleEndian.Uint32(table))
	data := table[4:]
	for ; n > 0 && len(data) >= size; n, data = n-1, data[size:] {
		if binary.BigEndian.Uint16(data[port:]) != localPort {
			continue
		}
		ip, _ := netip.AddrFromSlice(data[:width])
		pid := binary.LittleEndian.Uint32(data[size-4:])
		if ip == localIP {
			return pid
		}
		if ip.IsUnspecified() {
			wildcard = pid
		}
	}
	return wildcard
}
