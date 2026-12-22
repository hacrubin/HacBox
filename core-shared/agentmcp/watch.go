package agentmcp

import (
	"context"
	"net"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
)

type subscription func(context.Context, func(*adapter.TailscaleEndpointStatus)) error
type binder func(context.Context, *adapter.TailscaleEndpointStatus, string, int) (net.Listener, func(context.Context, string) bool, error)

// One owner per generation. IPN callbacks only signal a coalesced state change.
// Listener cleanup (including tsnet's AllowFunnel cleanup) precedes handover.
func (m *Manager) watchStatus(parent context.Context, subscribe subscription, bind binder, cfg Config, allowed func(context.Context) bool) func() {
	ctx, cancel := context.WithCancel(parent)
	done := make(chan struct{})
	events := make(chan struct{}, 1)
	var latest atomic.Pointer[adapter.TailscaleEndpointStatus]
	go func() {
		defer close(done)
		stopped := make(chan struct{})
		go func() {
			defer close(stopped)
			_ = subscribe(ctx, func(st *adapter.TailscaleEndpointStatus) {
				latest.Store(st)
				select {
				case events <- struct{}{}:
				default:
				}
			})
		}()
		var tail, funnel *listener
		domain := ""
		closeBoth := func() { funnel.close(); tail.close(); tail = nil; funnel = nil }
		defer func() {
			cancel()
			closeBoth()
			<-stopped
			m.statusMu.Lock()
			if cfg.Tailnet {
				m.status.Tailnet = "waiting"
			}
			if cfg.Funnel {
				m.status.Funnel = "waiting"
			}
			m.status.Domain, m.status.CertDomains, m.status.FunnelAllowed, m.status.TailscaleRunning = "", nil, false, false
			m.statusMu.Unlock()
		}()
		for {
			select {
			case <-ctx.Done():
				return
			case <-stopped:
				return
			case <-events:
			}
			st := latest.Load()
			tsRunning := st != nil && st.BackendState == "Running"
			ready := tsRunning && len(st.CertDomains) > 0 && st.CertDomains[0] != ""
			if !ready || domain != st.CertDomains[0] {
				closeBoth()
				domain = ""
			}
			canFunnel := ready && allowed(ctx)
			if !canFunnel && funnel != nil {
				funnel.close()
				funnel = nil
			}
			var domains []string
			if ready {
				domain = st.CertDomains[0]
				domains = st.CertDomains
			}
			start := func(enabled bool, kind string, port int, l **listener) string {
				if !enabled {
					return "off"
				}
				if !ready || ctx.Err() != nil {
					return "waiting"
				}
				if kind == "funnel" && !canFunnel {
					return "error"
				}
				if *l == nil {
					ln, verify, err := bind(ctx, st, kind, port)
					if err != nil {
						return "error"
					}
					if ctx.Err() != nil {
						_ = ln.Close()
						return "waiting"
					}
					*l = m.serve(ctx, ln, kind, verify)
				}
				return "ready"
			}
			a := start(cfg.Tailnet, "tailnet", cfg.TailnetPort, &tail)
			f := start(cfg.Funnel, "funnel", cfg.FunnelPort, &funnel)
			m.statusMu.Lock()
			m.status.Tailnet, m.status.Funnel = a, f
			m.status.Domain, m.status.CertDomains, m.status.FunnelAllowed, m.status.TailscaleRunning = domain, domains, canFunnel, tsRunning
			m.statusMu.Unlock()
		}
	}()
	return func() { cancel(); <-done }
}
