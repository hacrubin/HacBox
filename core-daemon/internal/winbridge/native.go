package winbridge

import (
	"errors"
	"fmt"
	"io"
	"math/bits"
	"net/netip"
	"strconv"
	"strings"
)

// Owned resources close in reverse creation order. Continue after failures so
// partial attachment cannot leak the remaining hooks or relay listeners.
type resources []io.Closer

func (r *resources) add(c io.Closer) { *r = append(*r, c) }
func (r *resources) close() error {
	var err error
	for i := len(*r) - 1; i >= 0; i-- {
		err = errors.Join(err, (*r)[i].Close())
	}
	*r = nil
	return err
}

// These layouts mirror bpf/bridge.c. Linux amd64 and arm64 use little-endian
// host words and 100 USER_HZ ticks per second in /proc/<pid>/stat.
const udpSlots = 16

type hookConfig struct {
	Netns            uint64
	Self, UID, Ready uint32
	TCP              [2]uint32
	UDP              [2][udpSlots]uint32
	UDPIdleMillis    uint32
	BtrfsRootDelta   int16
	BtrfsAnonDev     uint16
	_                uint32
}
type executableID struct {
	Inode         uint64
	Device, Epoch uint32
	Name          [64]byte
}
type processID struct {
	Birth, Inode  uint64
	Device, Epoch uint32
	PID, Pad      uint32
}
type routeKey struct{ Family, Proto, Client, Relay uint32 }
type originalTarget struct {
	Cookie, Since   uint64
	Addr            [16]byte
	Port, Connected uint32
}

func (t originalTarget) destination(family uint32) (netip.AddrPort, error) {
	ip := netip.AddrFrom16(t.Addr)
	if family == 2 {
		ip = netip.AddrFrom4([4]byte(t.Addr[:4]))
	}
	port := bits.ReverseBytes16(uint16(t.Port))
	if (family != 2 && family != 10) || isBypassDestination(ip) || port == 0 || t.Cookie == 0 {
		return netip.AddrPort{}, errors.New("invalid eBPF relay metadata")
	}
	return netip.AddrPortFrom(ip.Unmap(), port), nil
}

func startTicks(stat string) (uint64, error) {
	// The parenthesized comm field may itself contain spaces and parentheses.
	end := strings.LastIndexByte(stat, ')')
	fields := strings.Fields(stat[end+1:])
	if end < 0 || len(fields) < 20 {
		return 0, fmt.Errorf("missing process start time")
	}
	return strconv.ParseUint(fields[19], 10, 64)
}
