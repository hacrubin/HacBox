//go:build darwin && cgo

package engine

/*
#include <libproc.h>
#include <netinet/in.h>

int hacbox_socket_owner(int protocol, int ipv4, const unsigned char *source,
                        uint16_t source_port, const unsigned char *destination,
                        uint16_t destination_port, const int *recent,
                        size_t recent_count, char *path);
*/
import "C"

import (
	"context"
	"net"
	"net/netip"
	"os"
	"os/user"
	"slices"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/inbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

// On newer macOS versions the PCB snapshot used by sing-box may omit
// sockets owned by other processes. Resolve only local client connections,
// before the inbound's original addresses are rewritten by routing or DNS.
func macClientInbound[T any](create inbound.ConstructorFunc[T]) inbound.ConstructorFunc[T] {
	return func(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, opts T) (adapter.Inbound, error) {
		local := &macClientRouter{Router: router, manager: service.FromContext[adapter.NetworkManager](ctx)}
		if tun, ok := any(opts).(option.TunInboundOptions); ok {
			// The interface monitor can lag the first packets on a new utun.
			// Only the interface's own address is local, never the whole subnet.
			for _, prefix := range tun.Address {
				local.tun = append(local.tun, prefix.Addr().Unmap())
			}
		}
		return create(ctx, local, logger, tag, opts)
	}
}

type macClientRouter struct {
	adapter.Router
	manager adapter.NetworkManager
	tun     []netip.Addr
	finder  macSocketFinder
}

func (r *macClientRouter) isLocal(source netip.Addr) bool {
	if source.IsLoopback() || slices.Contains(r.tun, source) {
		return true
	}
	if r.manager != nil && r.manager.InterfaceFinder() != nil {
		for _, iface := range r.manager.InterfaceFinder().Interfaces() {
			for _, prefix := range iface.Addresses {
				if prefix.Addr().Unmap() == source {
					return true
				}
			}
		}
	}
	return false
}

func (r *macClientRouter) identify(metadata *adapter.InboundContext, network string) {
	if metadata.ProcessInfo != nil || !r.NeedFindProcess() || !r.isLocal(metadata.Source.Addr.Unmap()) {
		return
	}
	destination := metadata.OriginDestination
	if !destination.IsValid() {
		destination = metadata.Destination
	}
	if network != N.NetworkTCP && network != N.NetworkUDP {
		return
	}
	owner := r.finder.find(network, metadata.Source.AddrPort(), destination.AddrPort())
	if owner == nil {
		// An unresolved connection must not inherit another socket's path
		// through a subsequent UDP source-port or wildcard-only lookup.
		owner = &adapter.ConnectionOwner{UserId: -1}
	}
	metadata.ProcessInfo = owner
}

func (r *macClientRouter) PreMatch(metadata adapter.InboundContext, packet []byte) adapter.PreMatchResult {
	r.identify(&metadata, metadata.Network)
	return r.Router.PreMatch(metadata, packet)
}

func (r *macClientRouter) HijackDNSPacket(ctx context.Context, payload []byte, writer N.PacketWriter, metadata adapter.InboundContext) {
	r.identify(&metadata, metadata.Network)
	r.Router.HijackDNSPacket(ctx, payload, writer, metadata)
}

func (r *macClientRouter) RouteConnectionEx(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, onClose N.CloseHandlerFunc) {
	r.identify(&metadata, N.NetworkTCP)
	r.Router.RouteConnectionEx(ctx, conn, metadata, onClose)
}

func (r *macClientRouter) RoutePacketConnectionEx(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, onClose N.CloseHandlerFunc) {
	r.identify(&metadata, N.NetworkUDP)
	r.Router.RoutePacketConnectionEx(ctx, conn, metadata, onClose)
}

type macSocketFinder struct {
	// Bound concurrent native work. Only the search order is cached, never
	// the path or ownership of a PID, port, or previous connection.
	mu     sync.Mutex
	recent [8]C.int
}

func (f *macSocketFinder) find(network string, source, destination netip.AddrPort) *adapter.ConnectionOwner {
	local, peer := source.Addr().Unmap(), destination.Addr().Unmap()
	if !local.IsValid() || local.IsUnspecified() || !peer.IsValid() || peer.IsUnspecified() ||
		source.Port() == 0 || destination.Port() == 0 || local.BitLen() != peer.BitLen() {
		return nil
	}
	var proto, ipv4 C.int
	switch network {
	case N.NetworkTCP:
		proto = C.IPPROTO_TCP
	case N.NetworkUDP:
		proto = C.IPPROTO_UDP
	default:
		return nil
	}
	if local.Is4() {
		ipv4 = 1
	}
	src, dst := local.As16(), peer.As16()
	var path [C.PROC_PIDPATHINFO_MAXSIZE]C.char
	f.mu.Lock()
	defer f.mu.Unlock()
	pid := C.hacbox_socket_owner(proto, ipv4, (*C.uchar)(&src[0]), C.uint16_t(source.Port()),
		(*C.uchar)(&dst[0]), C.uint16_t(destination.Port()), &f.recent[0], C.size_t(len(f.recent)), &path[0])
	if pid <= 0 {
		return nil
	}
	index := slices.Index(f.recent[:], pid)
	if index < 0 {
		index = len(f.recent) - 1
	}
	copy(f.recent[1:], f.recent[:index])
	f.recent[0] = pid
	info := &adapter.ConnectionOwner{ProcessID: uint32(pid), ProcessPath: C.GoString(&path[0]), UserId: int32(os.Geteuid())}
	if current, err := user.Current(); err == nil {
		info.UserName = current.Username
	}
	return info
}
