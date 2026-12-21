//go:build linux

package winbridge

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/cilium/ebpf"
	M "github.com/sagernet/sing/common/metadata"
	"golang.org/x/sys/unix"
)

// 256 readers bound the large receive buffers to 16 MiB.
const (
	udpIdle        = 45 * time.Second
	maxUDPSessions = 256
)

// One reader and one FIFO writer per live socket/destination. The kernel
// cookie separates a new socket that has recycled a client's source port.
type packetFlow struct {
	cookie uint64
	target netip.AddrPort
	send   chan []byte
	cancel context.CancelFunc
}

// A released socket no longer needs a reply. Let the writer drain any
// queued sends instead of keeping the association until its read timeout.
// The caller holds udpMu, the same lock used when enqueueing a datagram.
func (s *linuxSession) reapReleasedUDPLocked() {
	for key, f := range s.udp {
		var meta originalTarget
		err := s.obj.Datagrams.Lookup(key, &meta)
		if errors.Is(err, ebpf.ErrKeyNotExist) || (err == nil && meta.Cookie != f.cookie) {
			delete(s.udp, key)
			close(f.send)
		}
	}
}

func (s *linuxSession) receive(sock *net.UDPConn) {
	var delay time.Duration
	buf := make([]byte, 65535)
	port := sock.LocalAddr().(*net.UDPAddr).Port
	for {
		n, peer, err := sock.ReadFromUDPAddrPort(buf)
		if err != nil {
			if s.retryListener(err, &delay) {
				continue
			}
			return
		}
		delay = 0
		if !peer.Addr().IsLoopback() {
			continue
		}
		key := keyFor(peer, unix.IPPROTO_UDP, port)
		meta, dst, err := s.destination(key)
		if err != nil {
			continue
		}
		s.udpMu.Lock()
		f := s.udp[key]
		if f != nil && (f.cookie != meta.Cookie || f.target != dst) {
			f.cancel()
			delete(s.udp, key)
			f = nil
		}
		if f == nil {
			if len(s.udp) >= maxUDPSessions {
				s.reapReleasedUDPLocked()
			}
			if len(s.udp) >= maxUDPSessions || s.cfg.ProxyDialer == nil {
				s.udpMu.Unlock()
				s.failures.busy.Add(1)
				continue
			}
			ctx, cancel := context.WithCancel(s.ctx)
			f = &packetFlow{meta.Cookie, dst, make(chan []byte, 8), cancel}
			s.udp[key] = f
			s.workers.Go(func() { s.forward(ctx, key, f, sock, peer) })
		}
		select {
		case f.send <- append([]byte(nil), buf[:n]...):
		default:
			s.failures.busy.Add(1)
		}
		s.udpMu.Unlock()
	}
}

func (s *linuxSession) forward(ctx context.Context, key routeKey, f *packetFlow, local *net.UDPConn, peer netip.AddrPort) {
	defer func() {
		f.cancel()
		s.udpMu.Lock()
		// Only the kernel can recycle an idle route without deleting a
		// newer socket with the same port or breaking connected UDP.
		if s.udp[key] == f {
			delete(s.udp, key)
		}
		s.udpMu.Unlock()
	}()
	upstream, err := s.cfg.ProxyDialer.ListenPacket(ctx, M.SocksaddrFrom(f.target.Addr(), f.target.Port()))
	if err != nil {
		if ctx.Err() == nil {
			s.failures.udp.Add(1)
		}
		return
	}
	closeUpstream := sync.OnceFunc(func() { _ = upstream.Close() })
	stop := context.AfterFunc(ctx, closeUpstream)
	defer stop()
	defer closeUpstream()
	s.workers.Go(func() {
		defer f.cancel()
		buf := make([]byte, 65535)
		for ctx.Err() == nil {
			_ = upstream.SetReadDeadline(time.Now().Add(udpIdle))
			n, from, err := upstream.ReadFrom(buf)
			if err != nil {
				if e, ok := err.(net.Error); ctx.Err() == nil && (!ok || !e.Timeout()) {
					s.failures.udp.Add(1)
				}
				return
			}
			origin := M.SocksaddrFromNet(from)
			if origin.Addr.Unmap() != f.target.Addr() || origin.Port != f.target.Port() {
				continue
			}
			// Never return a delayed reply to the next owner of a closed port.
			var meta originalTarget
			if s.obj.Datagrams.Lookup(key, &meta) != nil || meta.Cookie != f.cookie {
				return
			}
			dst, err := meta.destination(key.Family)
			if err != nil || dst != f.target || ctx.Err() != nil {
				return
			}
			if _, err := local.WriteToUDPAddrPort(buf[:n], peer); err != nil {
				if ctx.Err() == nil {
					s.failures.udp.Add(1)
				}
				return
			}
		}
	})
	addr := net.UDPAddrFromAddrPort(f.target)
	for {
		select {
		case <-ctx.Done():
			return
		case payload, ok := <-f.send:
			if !ok {
				// Mark the drain complete before Close wakes the reader.
				f.cancel()
				return
			}
			if _, err := upstream.WriteTo(payload, addr); err != nil {
				if ctx.Err() == nil {
					s.failures.udp.Add(1)
				}
				return
			}
		}
	}
}
