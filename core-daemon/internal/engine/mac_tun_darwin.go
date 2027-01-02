//go:build cgo

package engine

import (
	"context"
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun"
	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	inboundTun "github.com/sagernet/sing-box/protocol/tun"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
	"golang.org/x/sys/unix"
)

// Keep the native macOS route monitor, process lookup and network manager.
// Only the TUN inbound receives a platform implementation for opening its FD.
func newMacTunInbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.TunInboundOptions) (adapter.Inbound, error) {
	if len(options.RouteAddressSet)+len(options.RouteExcludeAddressSet) != 0 {
		return nil, errors.New("dynamic route sets are unsupported by the macOS network helper")
	}
	onTunLost := service.FromContext[tunLostHandler](ctx)
	platform := macTunPlatform{onLost: func(err error) {
		logger.Error("macOS TUN session ended, waiting for network recovery: ", err)
		if manager := service.FromContext[pause.Manager](ctx); manager != nil {
			manager.NetworkPause()
		}
		// A default-interface change can clear NetworkPause immediately.
		if onTunLost != nil && ctx.Err() == nil {
			onTunLost(err)
		}
	}}
	local := service.ContextWith[adapter.PlatformInterface](service.ExtendContext(ctx), platform)
	// The constructor captures the opener. Restore the local registry before
	// any dialers or DNS transports can inherit its per-connection context.
	defer service.MustRegister[adapter.PlatformInterface](local, service.FromContext[adapter.PlatformInterface](ctx))
	return inboundTun.NewInbound(local, router, logger, tag, options)
}

type macTunPlatform struct {
	adapter.PlatformInterface
	onLost func(error)
}

func (macTunPlatform) UsePlatformInterface() bool                             { return true }
func (macTunPlatform) UnderNetworkExtension() bool                            { return false }
func (macTunPlatform) ProcessPlatformOptions(option.TunPlatformOptions) error { return nil }

func tunnelConfig(opts *tun.Options) (protocol.Config, error) {
	v4, v6 := netip.MustParsePrefix(protocol.IPv4), netip.MustParsePrefix(protocol.IPv6)
	if !opts.AutoRoute || len(opts.Inet4Address) != 1 || opts.Inet4Address[0] != v4 ||
		len(opts.Inet6Address) > 1 || (len(opts.Inet6Address) == 1 && opts.Inet6Address[0] != v6) ||
		len(opts.Inet4RouteAddress)+len(opts.Inet6RouteAddress)+len(opts.DNSAddress) != 0 ||
		opts.DNSModeOrDefault() != tun.DNSModeHijack {
		return protocol.Config{}, errors.New("unexpected HacBox TUN address, route or DNS configuration")
	}
	cfg := protocol.Config{MTU: opts.MTU, Strict: opts.StrictRoute, IPv6: len(opts.Inet6Address) != 0,
		Exclude: slices.Concat(opts.Inet4RouteExcludeAddress, opts.Inet6RouteExcludeAddress)}
	return cfg, cfg.Validate()
}

func (platform macTunPlatform) OpenInterface(opts *tun.Options, _ option.TunPlatformOptions) (tun.Tun, error) {
	cfg, err := tunnelConfig(opts)
	if err != nil {
		return nil, err
	}
	client, fd, err := mactun.Prepare(cfg)
	if err != nil {
		return nil, err
	}
	name, err := unix.GetsockoptString(fd, 2 /* SYSPROTO_CONTROL */, 2 /* UTUN_OPT_IFNAME */)
	if err != nil || !strings.HasPrefix(name, "utun") {
		_ = unix.Close(fd)
		_ = client.Close()
		return nil, fmt.Errorf("invalid utun descriptor from HacBox helper: %v", err)
	}
	opts.Name = name
	opts.FileDescriptor = fd
	opts.EXP_ExternalConfiguration = true
	opts.EXP_MultiPendingPackets = false // set by the helper before fd transfer
	raw, err := tun.New(*opts)
	if err != nil {
		_ = unix.Close(fd)
		_ = client.Close()
		return nil, err
	}
	device, ok := raw.(macTunDevice)
	if !ok {
		_ = raw.Close()
		_ = client.Close()
		return nil, errors.New("sing-tun did not provide a Darwin interface")
	}
	if opts.InterfaceMonitor != nil {
		opts.InterfaceMonitor.RegisterMyInterface(name)
	}
	return &leasedTunnel{macTunDevice: device, lease: client, done: make(chan struct{}), onLost: platform.onLost}, nil
}

type macLease interface {
	Activate() error
	Check() error
	Close() error
}

type leasedTunnel struct {
	macTunDevice
	lease    macLease
	done     chan struct{}
	once     sync.Once
	closeErr error
	onLost   func(error)
}

func (t *leasedTunnel) Start() error {
	if err := t.macTunDevice.Start(); err != nil {
		return errors.Join(err, t.Close())
	}
	if err := t.lease.Activate(); err != nil {
		return errors.Join(err, t.Close())
	}
	go t.watch()
	return nil
}

func (t *leasedTunnel) watch() {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-t.done:
			return
		case <-tick.C:
			if err := t.lease.Check(); err != nil {
				t.release(err)
				return
			}
		}
	}
}

func (t *leasedTunnel) Close() error { return t.release(nil) }

func (t *leasedTunnel) release(lost error) error {
	notify := false
	t.once.Do(func() {
		close(t.done)
		t.closeErr = errors.Join(t.lease.Close(), t.macTunDevice.Close())
		notify = lost != nil
	})
	if notify {
		t.onLost(lost)
	}
	return t.closeErr
}
