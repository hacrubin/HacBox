package agentmcp

import (
	"context"
	"net/netip"
	"slices"
	"strings"
	"sync"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
)

type dnsProbeKey struct{}

// Only an explicit diagnostic lookup carries this observer. Compare answers
// against the router's final IPs so rejected candidates aren't reported as hits.
type dnsProbe struct {
	domain  string
	mu      sync.Mutex
	answers map[netip.Addr]string
}

func ObserveDNS(ctx context.Context, tag string, query, reply *dns.Msg) {
	probe, _ := ctx.Value(dnsProbeKey{}).(*dnsProbe)
	if probe == nil || reply == nil || query == nil || len(query.Question) != 1 || !strings.EqualFold(probe.domain, query.Question[0].Name) {
		return
	}
	probe.mu.Lock()
	defer probe.mu.Unlock()
	for _, record := range reply.Answer {
		for _, ip := range adapter.AppendDNSRecordAddresses(nil, record) {
			if len(probe.answers) < 128 {
				probe.answers[ip.Unmap()] = tag
			}
		}
	}
}

func (p *dnsProbe) servers(ips []netip.Addr) []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	var out []string
	for _, ip := range ips {
		if tag, ok := p.answers[ip.Unmap()]; ok && !slices.Contains(out, tag) {
			out = append(out, Label(tag))
		}
	}
	return out
}

type DNSRegistry struct{ adapter.DNSTransportRegistry }

func (r DNSRegistry) CreateDNSTransport(ctx context.Context, logger log.ContextLogger, tag, kind string, options any) (adapter.DNSTransport, error) {
	t, err := r.DNSTransportRegistry.CreateDNSTransport(ctx, logger, tag, kind, options)
	if err != nil {
		return nil, err
	}
	return observedTransport(t), nil
}

type preferredDNS struct{ *observedDNS }

func (t *preferredDNS) PreferredDomain(domain string) bool {
	return t.DNSTransport.(adapter.DNSTransportWithPreferredDomain).PreferredDomain(domain)
}

func observedTransport(t adapter.DNSTransport) adapter.DNSTransport {
	// FakeIP and interface-bound transports have extra lifecycle semantics.
	switch t.(type) {
	case adapter.FakeIPTransport, adapter.DNSTransportWithEnvironment:
		return t
	}
	observed := &observedDNS{t}
	keeper, idle := t.(adapter.IdleConnectionKeeper)
	if _, preferred := t.(adapter.DNSTransportWithPreferredDomain); preferred {
		p := &preferredDNS{observed}
		if idle {
			return &struct {
				*preferredDNS
				adapter.IdleConnectionKeeper
			}{p, keeper}
		}
		return p
	}
	// A transport without an idle pool must retain the router's Reset fallback.
	if idle {
		return &struct {
			*observedDNS
			adapter.IdleConnectionKeeper
		}{observed, keeper}
	}
	return observed
}

type observedDNS struct{ adapter.DNSTransport }

func (t *observedDNS) Exchange(ctx context.Context, q *dns.Msg) (*dns.Msg, error) {
	reply, err := t.DNSTransport.Exchange(ctx, q)
	ObserveDNS(ctx, t.Tag(), q, reply)
	return reply, err
}

func (t *observedDNS) ExchangeAsync(ctx context.Context, q *dns.Msg, callback func(*dns.Msg, error)) {
	if ctx.Value(dnsProbeKey{}) == nil {
		t.DNSTransport.ExchangeAsync(ctx, q, callback)
		return
	}
	t.DNSTransport.ExchangeAsync(ctx, q, func(reply *dns.Msg, err error) {
		ObserveDNS(ctx, t.Tag(), q, reply)
		callback(reply, err)
	})
}
