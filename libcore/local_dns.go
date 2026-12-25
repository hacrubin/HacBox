package libcore

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"
)

const physicalDNSType = "android-physical"

type physicalNetwork struct {
	handle      int64
	servers     []netip.AddrPort
	environment []string
}

var currentPhysicalNetwork atomic.Pointer[physicalNetwork]

// SetPhysicalDnsServers publishes the network and its DNS servers together for in-flight lookups.
func SetPhysicalDnsServers(handle int64, serversCSV string) {
	if handle == 0 {
		currentPhysicalNetwork.Store(nil)
		return
	}
	var servers []netip.AddrPort
	for _, server := range strings.Split(serversCSV, ",") {
		addr, err := netip.ParseAddr(server)
		if err == nil {
			servers = append(servers, netip.AddrPortFrom(addr, 53))
		}
	}
	currentPhysicalNetwork.Store(newPhysicalNetwork(handle, servers))
}

func newPhysicalNetwork(handle int64, servers []netip.AddrPort) *physicalNetwork {
	environment := []string{strconv.FormatInt(handle, 10)}
	for _, server := range servers {
		environment = append(environment, server.String())
	}
	return &physicalNetwork{handle: handle, servers: servers, environment: environment}
}

func registerPhysicalDNS(registry *dns.TransportRegistry) *dns.TransportRegistry {
	dns.RegisterTransport[struct{}](registry, physicalDNSType, newPhysicalDNS)
	return registry
}

type physicalDNS struct {
	dns.TransportAdapter
	platform        AndroidPlatform
	systemBootstrap bool
}

func newPhysicalDNS(ctx context.Context, _ log.ContextLogger, tag string, _ struct{}) (adapter.DNSTransport, error) {
	bridge, ok := service.FromContext[adapter.PlatformInterface](ctx).(*platformBridge)
	if !ok {
		return nil, fmt.Errorf("physical DNS requires the Android platform")
	}
	return &physicalDNS{
		TransportAdapter: dns.NewTransportAdapter(physicalDNSType, tag, nil),
		platform:         bridge.android,
		// Offline probes and the temporary proxy have no VPN network to bind.
		systemBootstrap: tag == "dns-bootstrap" && (bridge.android == nil || bridge.isPrimary && bridge.tunFd < 0),
	}, nil
}

func (t *physicalDNS) Start(adapter.StartStage, *adapter.Scope) error { return nil }
func (t *physicalDNS) Reset()                                         {}

func (t *physicalDNS) Environment() []string {
	if network := currentPhysicalNetwork.Load(); network != nil {
		return network.environment
	}
	return nil
}

func (t *physicalDNS) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	network := currentPhysicalNetwork.Load()
	if t.systemBootstrap && (network == nil || t.platform == nil) {
		return bootstrapDNSHost(ctx, message)
	}
	if network == nil || len(network.servers) == 0 || t.platform == nil {
		return nil, fmt.Errorf("no physical DNS server available")
	}
	dialer := &net.Dialer{
		Control: func(_, _ string, conn syscall.RawConn) error {
			var bound bool
			if err := conn.Control(func(fd uintptr) {
				bound = t.platform.BindPhysicalSocket(int32(fd), network.handle)
			}); err != nil {
				return err
			}
			if !bound {
				return fmt.Errorf("bind DNS socket to Android network %d", network.handle)
			}
			return nil
		},
	}
	var lastErr error
	for _, server := range network.servers {
		client := mDNS.Client{Net: "udp", Dialer: dialer}
		attempt, cancel := context.WithTimeout(ctx, 2*time.Second)
		response, _, err := client.ExchangeContext(attempt, message, server.String())
		if err == nil && response.Truncated {
			client.Net = "tcp"
			response, _, err = client.ExchangeContext(attempt, message, server.String())
		}
		cancel()
		if err == nil {
			return response, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		lastErr = err
	}
	return nil, lastErr
}

// Android's cgo resolver uses the system network when the VPN is offline.
// This path is never used for routing rules or ordinary application queries.
func bootstrapDNSHost(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	if len(message.Question) != 1 {
		return dns.FixedResponseStatus(message, mDNS.RcodeFormatError), nil
	}
	q := message.Question[0]
	var family string
	switch q.Qtype {
	case mDNS.TypeA:
		family = "ip4"
	case mDNS.TypeAAAA:
		family = "ip6"
	default:
		return dns.FixedResponseStatus(message, mDNS.RcodeRefused), nil
	}
	addresses, err := net.DefaultResolver.LookupNetIP(ctx, family, strings.TrimSuffix(q.Name, "."))
	if err != nil {
		return nil, err
	}
	// LookupNetIP may return IPv4-mapped addresses. FixedResponse emits
	// A records only for native IPv4 addresses.
	for i, addr := range addresses {
		addresses[i] = addr.Unmap()
	}
	return dns.FixedResponse(message.Id, q, addresses, 60), nil
}

func (t *physicalDNS) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	go func() {
		callback(t.Exchange(ctx, message))
	}()
}
