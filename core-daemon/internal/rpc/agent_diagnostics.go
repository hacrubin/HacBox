package rpc

import (
	"context"
	"encoding/json"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

func (s *Server) agentStatus(snap model.StateSnapshot, scope string) map[string]any {
	out := agent.RedactStatus(snap)
	out["permission"] = scope
	stats := s.engine.Stats()
	out["memoryBytes"], out["goroutines"] = stats.MemoryBytes, stats.Goroutines
	out["primaryGroup"] = agentmcp.Label(s.engine.PrimaryTag())
	ts := s.engine.TailscaleStatus()
	online := 0
	for _, peer := range ts.Peers {
		if peer.Online {
			online++
		}
	}
	out["tailscale"] = map[string]any{
		"enabled": ts.EndpointActive, "backendState": agentmcp.Label(ts.BackendState), "onlinePeers": online,
	}
	st := agentmcp.Status{Local: "off", Tailnet: "off", Funnel: "off"}
	if manager := s.remote.manager.Load(); manager != nil {
		st = manager.Status()
	}
	out["remoteMcp"] = map[string]any{
		"local": st.Local, "tailnet": st.Tailnet, "funnel": st.Funnel,
		"active": st.Active, "requests": st.Requests,
	}
	return out
}

func (s *Server) agentDiagnostics(method string, raw json.RawMessage) (any, error) {
	var p struct {
		URL, Method, Domain, Server, Outbound, Peer, Keyword string
		Limit, Offset                                        int
		FailuresOnly                                         bool
	}
	if len(raw) > 0 && json.Unmarshal(raw, &p) != nil {
		return nil, agent.ErrInvalid
	}
	switch method {
	case "agent/appProxy/installed":
		return s.agentInstalled(p.Keyword, p.Offset, p.Limit)
	case "agent/diag/recent":
		return s.engine.RecentConnections(p.Limit, p.FailuresOnly), nil
	}
	ctx, inst := s.engine.AgentRuntime()
	if inst == nil && method != "agent/tailscale/status" {
		return nil, errAgentCoreStopped
	}
	// WebProbe owns the shared eight-second budget, including redirects.
	if method == "agent/diag/httpProbe" || method == "agent/diag/egress" {
		if p.Outbound == "" {
			p.Outbound = s.engine.PrimaryTag()
		}
		return agentmcp.WebProbe(ctx, inst, p.Outbound, p.URL, p.Method, method == "agent/diag/egress")
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	switch method {
	case "agent/diag/dns":
		return agentmcp.DNSLookupServer(ctx, inst, p.Domain, p.Server, nil)
	case "agent/diag/udp":
		if p.Outbound == "" {
			p.Outbound = s.engine.PrimaryTag()
		}
		return agentmcp.UDPTest(ctx, inst, p.Outbound)
	case "agent/tailscale/status":
		return agentmcp.TailscaleStatus(ctx, inst)
	case "agent/tailscale/ping":
		return agentmcp.TailscalePing(ctx, inst, p.Peer)
	}
	return nil, agent.ErrInvalid
}

// Filter only displayed fields. Querying for a hidden path must not be an
// oracle for the install directory, account name, or the raw application ID.
func (s *Server) agentInstalled(keyword string, offset, limit int) (any, error) {
	keyword = strings.ToLower(strings.TrimSpace(keyword))
	if keyword == "" || len(keyword) > 128 || offset < 0 || limit < 0 {
		return nil, agent.ErrInvalid
	}
	if limit == 0 {
		limit = 20
	}
	limit = min(limit, 50)
	out := make([]map[string]string, 0, limit)
	for _, a := range s.getInstalledAppsForCore() {
		exec := filepath.Base(a.ExecPath)
		if exec == "." || exec == string(filepath.Separator) {
			exec = ""
		}
		display := func(s string) string {
			if strings.ContainsAny(s, "/\\:") {
				return ""
			}
			return agentmcp.Label(s)
		}
		name, pkg, exe := display(a.Name), display(a.BundleID), display(exec)
		if !strings.Contains(strings.ToLower(name+" "+pkg+" "+exe), keyword) {
			continue
		}
		if offset > 0 {
			offset--
			continue
		}
		out = append(out, map[string]string{"name": name, "package": pkg, "process": exe})
		if len(out) == limit {
			break
		}
	}
	return out, nil
}

func (s *Server) agentExitNode(ep *agentEndpoint, id string, dry bool) error {
	s.settingsMu.Lock()
	defer s.settingsMu.Unlock()
	s.opMu.Lock()
	defer s.opMu.Unlock()
	st := s.engine.TailscaleStatus()
	if !st.EndpointActive || st.BackendState != "Running" {
		return errAgentCoreStopped
	}
	var stable, ip, previous string
	if st.ExitNode != nil {
		previous = st.ExitNode.StableID
	}
	if id != "none" {
		if id == "" {
			return agent.ErrInvalid
		}
		for _, peer := range st.Peers {
			if peer.StableID != id && !slices.Contains(peer.TailscaleIPs, id) {
				continue
			}
			if !peer.Online || peer.Expired || (!peer.ExitNode && !peer.ExitNodeOption) || len(peer.TailscaleIPs) == 0 {
				return agent.ErrInvalid
			}
			stable, ip = peer.StableID, peer.TailscaleIPs[0]
			break
		}
		if stable == "" {
			return agent.ErrInvalid
		}
	}
	if dry {
		return nil
	}
	if !s.agentActive(ep) {
		return agent.ErrDenied
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := s.engine.SetTailscaleExitNode(ctx, stable); err != nil {
		return err
	}
	err := s.publishAgentMutation(ep, func() error {
		_, err := s.store.UpdateSettings(func(cfg *model.AppSettings) { cfg.Tailscale.ExitNode = ip })
		return err
	})
	if err != nil {
		rollback, stop := context.WithTimeout(context.Background(), 5*time.Second)
		defer stop()
		_ = s.engine.SetTailscaleExitNode(rollback, previous)
	}
	return err
}
