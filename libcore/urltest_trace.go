package libcore

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"net/http/httptrace"
	"net/netip"
	"strings"
	"sync/atomic"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/service"
)

type probeTraceKey struct{}

var errProbeDNS = errors.New("probe DNS lookup failed")

type probeTrace struct {
	stage    atomic.Value // string
	lookups  atomic.Int32
	firstRTT atomic.Int32
}

func (p *probeTrace) failure(err error) error {
	stage := p.stage.Load().(string)
	if p.lookups.Load() > 0 {
		stage = "DNS lookup"
	}
	return probeFailure(stage, err)
}

func probeFailure(stage string, err error) error {
	// Only fixed labels cross the Android logging boundary.
	reason := "failed"
	var dnsErr *net.DNSError
	if errors.Is(err, errProbeDNS) || errors.As(err, &dnsErr) {
		stage = "DNS lookup"
	}
	var (
		netErr             net.Error
		certErr            *tls.CertificateVerificationError
		unknownAuthErr     x509.UnknownAuthorityError
		hostnameErr        x509.HostnameError
		certInvalidErr     x509.CertificateInvalidError
		systemRootsErr     x509.SystemRootsError
	)
	switch {
	case errors.Is(err, context.Canceled):
		reason = "cancelled"
	case errors.Is(err, context.DeadlineExceeded) || errors.As(err, &netErr) && netErr.Timeout():
		reason = "timeout"
	case errors.Is(err, syscall.ECONNREFUSED):
		reason = "connection refused"
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		reason = "unreachable"
	case errors.As(err, &certErr),
		errors.As(err, &unknownAuthErr),
		errors.As(err, &hostnameErr),
		errors.As(err, &certInvalidErr),
		errors.As(err, &systemRootsErr):
		reason = "certificate rejected"
	case errors.Is(err, syscall.ECONNRESET), errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		reason = "connection closed"
	}
	return errors.New(stage + ": " + reason)
}

func (p *probeTrace) connectTrace() *httptrace.ClientTrace {
	return &httptrace.ClientTrace{
		ConnectStart: func(network, _ string) {
			if strings.HasPrefix(network, "tcp") && p.lookups.Load() == 0 {
				p.stage.Store("proxy connection")
			}
		},
		ConnectDone: func(network, _ string, err error) {
			if err == nil && strings.HasPrefix(network, "tcp") && p.lookups.Load() == 0 {
				p.stage.Store("proxy handshake")
			}
		},
	}
}

// sing-box resolves node names through its own DNS router, outside net/http's DNS trace.
type probeRegistry struct{ service.Registry }

func newProbeContext() context.Context {
	ctx := newBaseContext()
	return service.ContextWithRegistry(ctx, probeRegistry{service.RegistryFromContext(ctx)})
}

func (r probeRegistry) Register(key, value any) any {
	if _, ok := key.(*adapter.DNSRouter); ok {
		if router, valid := value.(adapter.DNSRouter); valid && router != nil {
			value = probeDNSRouter{router}
		}
	}
	return r.Registry.Register(key, value)
}

type probeDNSRouter struct{ adapter.DNSRouter }

func (r probeDNSRouter) Lookup(ctx context.Context, domain string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	p, _ := ctx.Value(probeTraceKey{}).(*probeTrace)
	if p != nil {
		p.lookups.Add(1)
		defer p.lookups.Add(-1)
	}
	addresses, err := r.DNSRouter.Lookup(ctx, domain, options)
	if err != nil {
		if p != nil {
			p.stage.Store("DNS lookup")
		}
		return nil, errors.Join(errProbeDNS, err)
	}
	return addresses, nil
}
