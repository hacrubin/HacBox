// Package winbridge preserves the desktop RPC contract across native transparent backends.
package winbridge

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/protocol/socks"
)

// Config belongs to one generation. Fatal callbacks run after detachment, outside
// lifecycle locks, so the RPC owner can safely schedule recovery for that generation.
type Config struct {
	CoreExecPath  string
	OwnerSpec     string // Linux desktop identity when the daemon is elevated.
	MixedPort     int
	ProxyDialer   N.Dialer // Fallback UDP dialer when RouteUDP is nil.
	RouteTCP      func(ctx context.Context, conn net.Conn, src, dst netip.AddrPort, host string, peeked []byte, pid uint32, execPath string) error
	RouteUDP      func(ctx context.Context, src, dst netip.AddrPort, pid uint32, execPath string) (net.PacketConn, error)
	BypassMode    bool
	Entries       []model.PerAppEntry
	LogFunc       func(level int, msg string)
	OnFatalError  func(reason string)
	OnStateChange func(active bool, reason string)
}

// MixedUDPDialer gives each UDP flow a SOCKS association on the same mixed
// inbound as TCP. Dialing the primary outbound directly skips routing rules.
func MixedUDPDialer(port int) N.Dialer {
	server := M.SocksaddrFrom(netip.MustParseAddr("127.0.0.1"), uint16(port))
	client := socks.NewClient(N.SystemDialer, server, socks.Version5, "", "")
	client.SetHandshakeTimeout(5 * time.Second)
	return client
}

// Supported controls config compilation even if the selected backend needs authorization.
func Supported() bool { return runtime.GOOS == "windows" || runtime.GOOS == "linux" }

func (cfg Config) reportFailure(reason string) {
	if cfg.OnStateChange != nil {
		cfg.OnStateChange(false, reason)
	}
	if cfg.OnFatalError != nil {
		cfg.OnFatalError(reason)
	}
}

func (cfg Config) warn(err error) {
	if err != nil && cfg.LogFunc != nil {
		cfg.LogFunc(3, "[winbridge] "+err.Error())
	}
}

// A root service can still lack capabilities in its systemd bounding set.
func checkLinuxCaps(status string) error {
	for _, line := range strings.Split(status, "\n") {
		if v, ok := strings.CutPrefix(line, "CapEff:"); ok {
			mask, err := strconv.ParseUint(strings.TrimSpace(v), 16, 64)
			if err != nil {
				return fmt.Errorf("parse CapEff: %w", err)
			}
			const netAdmin, sysAdmin, perfmon, bpf = 1 << 12, 1 << 21, 1 << 38, 1 << 39
			if mask&netAdmin == 0 || (mask&sysAdmin == 0 && mask&(bpf|perfmon) != bpf|perfmon) {
				return errors.New("eBPF requires CAP_NET_ADMIN and CAP_BPF + CAP_PERFMON (or CAP_SYS_ADMIN). Reinstall the HacBox systemd service to refresh capabilities")
			}
			return nil
		}
	}
	return errors.New("eBPF: missing CapEff in /proc/self/status")
}

// Aggregate high-rate failures without retaining destination strings or
// logging inside the queue lock. The heartbeat and finalizer drain counters.
type relayFailures struct {
	tcp, udp, busy atomic.Uint64
}

func (f *relayFailures) flush(cfg Config) {
	tcp, udp, busy := f.tcp.Swap(0), f.udp.Swap(0), f.busy.Swap(0)
	if tcp|udp|busy != 0 {
		cfg.warn(fmt.Errorf("relay failures: TCP=%d UDP=%d unavailable/queue full=%d", tcp, udp, busy))
	}
}
