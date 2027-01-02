//go:build cgo

package main

/*
#include <stdbool.h>
int hb_open_device(int mtu, bool ipv6, int *fd, int *index);
int hb_deactivate_device(int fd, int index, bool ipv6);
void *hb_publish_dns(bool ipv6);
bool hb_check_dns(void *store, bool ipv6);
void hb_release_dns(void *store);
*/
import "C"

import (
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"golang.org/x/net/route"
	"golang.org/x/sys/unix"
)

type device struct {
	fd, index    int
	ipv6, strict bool
	dns          unsafe.Pointer
	installed    []netip.Prefix
}

func openDevice(cfg protocol.Config) (protocol.Device, error) {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return nil, fmt.Errorf("inspect current interface addresses: %w", err)
	}
	if err := checkTunnelAddresses(addrs, cfg.IPv6); err != nil {
		return nil, err
	}
	var fd, index C.int
	if errno := C.hb_open_device(C.int(cfg.MTU), C.bool(cfg.IPv6), &fd, &index); errno != 0 {
		return nil, unix.Errno(errno)
	}
	return &device{fd: int(fd), index: int(index), ipv6: cfg.IPv6, strict: cfg.Strict}, nil
}

func (d *device) Descriptor() int { return d.fd }

func (d *device) PublishDNS() error {
	d.dns = C.hb_publish_dns(C.bool(d.ipv6))
	if d.dns == nil {
		return errors.New("cannot create temporary SystemConfiguration resolver")
	}
	return nil
}

func (d *device) Check() error {
	if d.dns == nil || !bool(C.hb_check_dns(d.dns, C.bool(d.ipv6))) {
		return errors.New("HacBox temporary TUN resolver disappeared or changed")
	}
	messages, err := readRoutes()
	if err != nil {
		return err
	}
	return checkOwnedRoutes(d.installed, messages, d.index, d.ipv6)
}

func (d *device) Close() error {
	if d.dns != nil {
		C.hb_release_dns(d.dns)
		d.dns = nil
	}
	// Never issue an unscoped RTM_DELETE that might hit another VPN.
	var err error
	if code := C.hb_deactivate_device(C.int(d.fd), C.int(d.index), C.bool(d.ipv6)); code != 0 {
		err = fmt.Errorf("deactivate utun: %w", unix.Errno(code))
	}
	return errors.Join(err, unix.Close(d.fd))
}

func addRouteMessage(dst netip.Prefix, index, seq int) *route.RouteMessage {
	addrs := make([]route.Addr, unix.RTAX_IFP+1)
	addrs[unix.RTAX_IFP] = &route.LinkAddr{Index: index}
	mask := net.CIDRMask(dst.Bits(), dst.Addr().BitLen())
	if dst.Addr().Is4() {
		addrs[unix.RTAX_DST] = &route.Inet4Addr{IP: dst.Addr().As4()}
		addrs[unix.RTAX_GATEWAY] = &route.Inet4Addr{IP: netip.MustParsePrefix(protocol.IPv4).Addr().As4()}
		addrs[unix.RTAX_NETMASK] = &route.Inet4Addr{IP: [4]byte(mask)}
	} else {
		addrs[unix.RTAX_DST] = &route.Inet6Addr{IP: dst.Addr().As16()}
		addrs[unix.RTAX_GATEWAY] = &route.Inet6Addr{IP: netip.MustParsePrefix(protocol.IPv6).Addr().As16()}
		addrs[unix.RTAX_NETMASK] = &route.Inet6Addr{IP: [16]byte(mask)}
	}
	return &route.RouteMessage{
		Version: unix.RTM_VERSION, Type: unix.RTM_ADD, Flags: unix.RTF_UP | unix.RTF_STATIC | unix.RTF_GATEWAY,
		Index: index, ID: uintptr(os.Getpid()), Seq: seq, Addrs: addrs,
	}
}

func readRoutes() ([]route.Message, error) {
	rib, err := route.FetchRIB(unix.AF_UNSPEC, route.RIBTypeRoute, 0)
	if err != nil {
		return nil, err
	}
	return route.ParseRIB(route.RIBTypeRoute, rib)
}

func (d *device) AddRoutes(destinations []netip.Prefix) error {
	messages, err := readRoutes()
	if err != nil {
		return err
	}
	destinations, err = planRoutes(destinations, messages, d.index, d.strict)
	if err != nil {
		return err
	}

	sock, err := unix.Socket(unix.AF_ROUTE, unix.SOCK_RAW, 0)
	if err != nil {
		return err
	}
	defer unix.Close(sock)
	timeout := unix.NsecToTimeval(int64(500 * time.Millisecond))
	if err := unix.SetsockoptTimeval(sock, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &timeout); err != nil {
		return err
	}
	deadline := time.Now().Add(3 * time.Second)
	buf := make([]byte, 8192)
	for i, destination := range destinations {
		msg := addRouteMessage(destination, d.index, i+1)
		if err := writeRoute(sock, msg, buf, deadline); err != nil {
			if errors.Is(err, unix.EEXIST) {
				if !d.strict && !isTunnelDNSRoute(destination) {
					continue
				}
				return routeConflict(destination)
			}
			return fmt.Errorf("add %s: %w", destination, err)
		}
		d.installed = append(d.installed, destination)
	}
	return nil
}

func writeRoute(sock int, msg *route.RouteMessage, buf []byte, deadline time.Time) error {
	request, err := msg.Marshal()
	if err != nil {
		return err
	}
	n, err := unix.Write(sock, request)
	if err != nil {
		return err
	}
	if n != len(request) {
		return io.ErrShortWrite
	}
	for time.Now().Before(deadline) {
		n, err = unix.Read(sock, buf)
		if err != nil {
			return err
		}
		messages, err := route.ParseRIB(route.RIBTypeRoute, buf[:n])
		if err != nil {
			continue
		}
		for _, m := range messages {
			ack, ok := m.(*route.RouteMessage)
			if !ok || ack.ID != msg.ID || ack.Seq != msg.Seq || ack.Type != msg.Type {
				continue
			}
			if ack.Err != nil {
				return ack.Err
			}
			if ack.Index != msg.Index {
				return errors.New("kernel selected an unexpected TUN interface")
			}
			return nil
		}
	}
	return errors.New("timed out waiting for routing socket acknowledgement")
}
