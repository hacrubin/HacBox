package coreruntime

import (
	"context"
	"errors"
	"strings"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"
)

const dohFallbackType = "hacbox-doh-fallback"

type dohFallbackOptions struct {
	Servers []string `json:"servers"`
}

type dohFallback struct {
	dns.TransportAdapter
	manager adapter.DNSTransportManager
	members []adapter.DNSTransport
}

func newDoHFallback(ctx context.Context, _ log.ContextLogger, tag string, options dohFallbackOptions) (adapter.DNSTransport, error) {
	manager := service.FromContext[adapter.DNSTransportManager](ctx)
	if manager == nil || len(options.Servers) < 2 || len(options.Servers) > 8 {
		return nil, errors.New("invalid DoH fallback group")
	}
	seen := make(map[string]bool, len(options.Servers))
	for _, member := range options.Servers {
		if strings.TrimSpace(member) == "" || member == tag || seen[member] {
			return nil, errors.New("invalid DoH fallback member")
		}
		seen[member] = true
	}
	return &dohFallback{
		TransportAdapter: dns.NewTransportAdapter(dohFallbackType, tag, options.Servers),
		manager:          manager,
	}, nil
}

func (t *dohFallback) Start(stage adapter.StartStage, _ *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	for _, tag := range t.Dependencies() {
		server, ok := t.manager.Transport(tag)
		if !ok || (server.Type() != C.DNSTypeHTTPS && server.Type() != C.DNSTypeHTTP3) {
			return errors.New("invalid DoH fallback member")
		}
		t.members = append(t.members, server)
	}
	return nil
}

// The transport manager owns and resets the underlying HTTPS sessions.
func (t *dohFallback) Reset() {}

func (t *dohFallback) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	go func() { callback(t.Exchange(ctx, message)) }()
}

func (t *dohFallback) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	// Give the primary a head start, but leave time for backups inside URLTest's
	// deadline. Only skip the delay if no other request is still in flight.
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type result struct {
		reply *mDNS.Msg
		err   error
	}
	results := make(chan result, len(t.members))
	delay := 500 * time.Millisecond
	if deadline, ok := ctx.Deadline(); ok {
		delay = min(delay, time.Until(deadline)/time.Duration(len(t.members)+1))
	}
	timer := time.NewTimer(0)
	defer timer.Stop()
	var negative *mDNS.Msg
	var started, finished int
	for finished < len(t.members) {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-timer.C:
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			server := t.members[started]
			started++
			query := message.Copy()
			go func() {
				reply, err := server.Exchange(ctx, query)
				results <- result{reply, err}
			}()
			if started < len(t.members) {
				timer.Reset(delay)
			}
		case r := <-results:
			finished++
			if r.err == nil && r.reply != nil && !r.reply.Truncated {
				switch r.reply.Rcode {
				case mDNS.RcodeSuccess:
					// NOERROR without AAAA records is normal for IPv4-only nodes.
					return r.reply, nil
				case mDNS.RcodeNameError:
					negative = r.reply
				}
			}
			if finished == started && started < len(t.members) {
				timer.Reset(0)
			}
		}
	}
	if negative != nil {
		return negative, nil
	}
	return nil, errors.New("all subscription DoH resolvers failed")
}
