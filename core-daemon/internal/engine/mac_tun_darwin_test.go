//go:build cgo

package engine

import (
	"context"
	"errors"
	"net/netip"
	"slices"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/inbound"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/service"
	"golang.org/x/sys/unix"
)

type tunnelTestNetwork struct{ adapter.NetworkManager }

func (tunnelTestNetwork) InterfaceMonitor() tun.DefaultInterfaceMonitor { return nil }

func TestMacTunnelRegistryKeepsNativeManagerAndHijacksPeerDNS(t *testing.T) {
	ctx := service.ContextWith[adapter.NetworkManager](context.Background(), tunnelTestNetwork{})
	registry := platformInbounds(inbound.NewRegistry())
	options := &option.TunInboundOptions{AutoRoute: true, MTU: 1500, Address: []netip.Prefix{
		netip.MustParsePrefix(protocol.IPv4), netip.MustParsePrefix(protocol.IPv6),
	}}
	created, err := registry.Create(ctx, nil, nil, "tun-in", "tun", options)
	if err != nil {
		t.Fatal(err)
	}
	if service.FromContext[adapter.PlatformInterface](ctx) != nil {
		t.Fatal("TUN opener leaked into the parent network context")
	}
	// This stage computes peer DNS addresses without opening any device.
	if err = created.Start(adapter.StartStateInitialize, nil); err != nil {
		t.Fatal(err)
	}
	handler := created.(tun.Handler)
	for _, target := range []string{"172.19.0.2:53", "[fdfe:dcba:9877::2]:53"} {
		got := handler.JudgeFlow(unix.IPPROTO_UDP, netip.AddrPort{}, netip.MustParseAddrPort(target), nil)
		if got.Action != tun.ActionHijackDNS {
			t.Fatalf("DNS for %s escaped the tunnel handler", target)
		}
	}
	options.RouteExcludeAddressSet = []string{"unsupported"}
	if _, err = registry.Create(ctx, nil, nil, "tun-in", "tun", options); err == nil {
		t.Fatal("registry bypassed the HacBox TUN opener")
	}
}

func TestMacTunnelMatchesSingTunOptions(t *testing.T) {
	for _, ipv6 := range []bool{false, true} {
		for _, bypass := range []bool{false, true} {
			opts := tun.Options{MTU: 1500, AutoRoute: true, StrictRoute: true, Inet4Address: []netip.Prefix{netip.MustParsePrefix(protocol.IPv4)}}
			if ipv6 {
				opts.Inet6Address = []netip.Prefix{netip.MustParsePrefix(protocol.IPv6)}
			}
			if bypass {
				opts.Inet4RouteExcludeAddress = []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("192.168.0.0/16")}
				if ipv6 {
					opts.Inet6RouteExcludeAddress = []netip.Prefix{netip.MustParsePrefix("fe80::/10"), netip.MustParsePrefix("ff00::/8")}
				}
			}
			cfg, err := tunnelConfig(&opts)
			if err != nil || !cfg.Strict || cfg.IPv6 != ipv6 || cfg.MTU != opts.MTU {
				t.Fatalf("options: %+v %v", cfg, err)
			}
			expected, err := opts.BuildAutoRouteRanges(false)
			if err != nil {
				t.Fatal(err)
			}
			got, err := cfg.Routes()
			if err != nil || !slices.Equal(got, expected) {
				t.Fatalf("unexpected Darwin routes: %v, got %v want %v", err, got, expected)
			}
		}
	}
}

func TestMacTunnelRejectsUnexpectedProfile(t *testing.T) {
	valid := tun.Options{MTU: 1500, AutoRoute: true, Inet4Address: []netip.Prefix{netip.MustParsePrefix(protocol.IPv4)}}
	for _, modify := range []func(*tun.Options){
		func(o *tun.Options) { o.DNSAddress = []netip.Addr{netip.MustParseAddr("127.0.0.1")} },
		func(o *tun.Options) { o.MTU = 9001 },
		func(o *tun.Options) { o.AutoRoute = false },
		func(o *tun.Options) { o.Inet4Address = nil },
		func(o *tun.Options) { o.Inet6Address = []netip.Prefix{netip.MustParsePrefix("ff00::/8")} },
		func(o *tun.Options) { o.Inet4RouteAddress = []netip.Prefix{netip.MustParsePrefix("172.17.0.0/16")} },
	} {
		candidate := valid
		modify(&candidate)
		if _, err := tunnelConfig(&candidate); err == nil {
			t.Fatalf("unexpectedly allowed %+v", candidate)
		}
	}
}

type simulatedTunnel struct {
	macTunDevice
	startErr error
	closed   atomic.Int32
}

func (t *simulatedTunnel) Start() error { return t.startErr }
func (t *simulatedTunnel) Close() error { t.closed.Add(1); return nil }

type simulatedLease struct {
	activateErr error
	activations atomic.Int32
	closed      atomic.Int32
}

func (c *simulatedLease) Activate() error { c.activations.Add(1); return c.activateErr }
func (c *simulatedLease) Check() error    { return nil }
func (c *simulatedLease) Close() error    { c.closed.Add(1); return nil }

func TestMacTunnelStartupAndDisconnectCleanup(t *testing.T) {
	for _, step := range []string{"stack", "activation", "lost", "normal"} {
		raw := &simulatedTunnel{}
		lease := &simulatedLease{}
		if step == "stack" {
			raw.startErr = errors.New("stack failed")
		}
		if step == "activation" {
			lease.activateErr = errors.New("route collision")
		}
		var notified atomic.Int32
		tunnel := &leasedTunnel{macTunDevice: raw, lease: lease, done: make(chan struct{}), onLost: func(error) { notified.Add(1) }}
		err := tunnel.Start()
		if (err != nil) != (step == "stack" || step == "activation") || (lease.activations.Load() == 0) != (step == "stack") {
			t.Fatalf("wrong startup order for %s", step)
		}
		if step == "lost" {
			_ = tunnel.release(errors.New("helper lost"))
		}
		var wg sync.WaitGroup
		for i := 0; i < 8; i++ {
			wg.Go(func() { _ = tunnel.Close() })
		}
		wg.Wait()
		if raw.closed.Load() != 1 || lease.closed.Load() != 1 || (notified.Load() != 0) != (step == "lost") {
			t.Fatalf("unexpected cleanup for %s", step)
		}
	}
}

// Construct the same stacks as sing-box without starting them or opening a utun.
func TestMacTunnelLeasedStacks(t *testing.T) {
	stacks := []string{"system"}
	if tun.WithGVisor {
		stacks = append(stacks, "gvisor", "mixed")
	}
	for _, name := range stacks {
		t.Run(name, func(t *testing.T) {
			device := &leasedTunnel{macTunDevice: &simulatedTunnel{}}
			_, err := tun.NewStack(name, tun.StackOptions{
				Context: t.Context(),
				Tun:     device,
				TunOptions: tun.Options{
					MTU:          1500,
					Inet4Address: []netip.Prefix{netip.MustParsePrefix(protocol.IPv4)},
				},
			})
			if err != nil {
				t.Fatal(err)
			}
		})
	}
}
