package rpc

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

const remoteSecretFile = "agent-remote-secrets.json"

// Keep the grant and its credentials in a single private atomic publication,
// outside the settings, snapshot, backup and sync schemas.
type remoteFile struct {
	Config agentmcp.Config `json:"config"`
	agentmcp.Secrets
}

type remoteAccess struct {
	mu      sync.Mutex // ownership, settings and instance transitions
	owner   *os.File
	file    remoteFile
	manager atomic.Pointer[agentmcp.Manager]
	port    atomic.Int64
	// Only the final store commit races revocation. Never wait for HTTP
	// handlers to exit while holding the commit lock.
	commit   sync.Mutex
	updating atomic.Bool
	// The newest post-flush callback owns any durable change to this generation.
	// These fields are guarded by opMu.
	sequence          uint64
	pendingReload     bool
	pendingGeneration uint64
}

func (s *Server) remoteHandler(c *agentmcp.Call) (any, error) {
	ep := &agentEndpoint{scope: c.Scope, remote: c}
	value, err := s.agentRequest(ep, c.Method, c.Params)
	if err != nil {
		return nil, agentmcp.RPCFailure(err.Code)
	}
	return value, nil
}

func (s *Server) checkRemotePort(st model.AppSettings) error {
	p := int(s.remote.port.Load())
	if p != 0 && (p == st.MixedPort || st.ExternalController.Enabled && p == st.ExternalController.Port ||
		st.ExternalController.Native.Enabled && p == st.ExternalController.Native.Port) {
		return errors.New("port conflicts with local MCP listener")
	}
	return nil
}

func validateRemote(cfg agentmcp.Config, st model.AppSettings) error {
	var clash, native int
	if st.ExternalController.Enabled {
		clash = st.ExternalController.Port
	}
	if st.ExternalController.Native.Enabled {
		native = st.ExternalController.Native.Port
	}
	if cfg.LocalPort < 1024 || cfg.LocalPort > 65535 || cfg.TailnetPort == 0 || cfg.FunnelPort == 0 || cfg.Permission == "" || cfg.Validate(st.MixedPort, clash) != nil || cfg.Validate(st.MixedPort, native) != nil {
		return errors.New("invalid remote MCP settings or port conflict")
	}
	return nil
}

// A desktop and a service can overlap during handoff. An incoming owner
// must read the current grant after acquiring the lock, never before it.
func (r *remoteAccess) read(dir string, claim bool) error {
	if r.owner != nil {
		return nil
	}
	if claim {
		lock, err := agent.Lock(filepath.Join(dir, "agent-remote.lock"), true)
		if err != nil {
			return errAgentOwner
		}
		r.owner = lock
	}
	f := remoteFile{Config: agentmcp.Config{LocalPort: 19890, TailnetPort: 443, FunnelPort: 8443, Permission: "readonly"}}
	raw, err := agent.ReadLocal(filepath.Join(dir, remoteSecretFile))
	if err != nil && !os.IsNotExist(err) {
		if errors.Is(err, os.ErrPermission) {
			return errors.New("remote MCP credentials unreadable (file permission denied)")
		}
		return errors.New("invalid remote MCP credentials")
	}
	if err == nil && (json.Unmarshal(raw, &f) != nil || !f.Secrets.Valid()) {
		return errors.New("invalid remote MCP credentials")
	}
	r.file = f
	return nil
}

func (r *remoteAccess) releaseUnused() {
	if r.manager.Load() == nil && r.owner != nil {
		r.owner.Close()
		r.owner = nil
	}
}

func (s *Server) startRemote() {
	if _, err := os.Lstat(filepath.Join(s.dataDir, remoteSecretFile)); os.IsNotExist(err) {
		return
	}
	start := func() error {
		r := &s.remote
		r.mu.Lock()
		defer r.mu.Unlock()
		defer r.releaseUnused()
		select {
		case <-s.stopCh:
			return nil
		default:
		}
		if r.manager.Load() != nil {
			return nil
		}
		if err := r.read(s.dataDir, true); err != nil {
			return err
		}
		if !r.file.Config.Enabled() {
			return nil
		}
		return s.configureRemoteLocked(r.file, false)
	}
	if err := start(); errors.Is(err, errAgentOwner) {
		go func() {
			for range 10 {
				select {
				case <-s.stopCh:
					return
				case <-time.After(time.Second):
					if !errors.Is(start(), errAgentOwner) {
						return
					}
				}
			}
		}()
	}
}

func (s *Server) closeRemote() {
	r := &s.remote
	r.mu.Lock()
	defer r.mu.Unlock()
	if m := r.manager.Swap(nil); m != nil {
		m.Close()
	}
	r.port.Store(0)
	r.file = remoteFile{}
	r.releaseUnused()
}

func (s *Server) configureRemoteLocked(next remoteFile, save bool) error {
	r := &s.remote
	if r.owner == nil || s.store.CheckCurrent() != nil {
		return errAgentOwner
	}
	r.commit.Lock()
	err := s.saveRemoteLocked(next, save)
	if err == nil {
		r.updating.Store(true)
	}
	r.commit.Unlock()
	if err != nil {
		return err
	}
	defer r.updating.Store(false)
	return s.bindRemoteLocked(next)
}

func (s *Server) saveRemoteLocked(next remoteFile, save bool) error {
	r := &s.remote
	if err := validateRemote(next.Config, s.store.Settings()); err != nil {
		return err
	}
	if save {
		// An occupied port must not create a grant that silently activates
		// on the next launch even though the user saw a bind error.
		if next.Config.Local && int64(next.Config.LocalPort) != r.port.Load() {
			ln, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", next.Config.LocalPort))
			if err != nil {
				return errors.New("local MCP port unavailable")
			}
			ln.Close()
		}
		b, err := json.Marshal(next)
		if err != nil || agent.Publish(filepath.Join(s.dataDir, remoteSecretFile), s.userSID, b) != nil {
			return errors.New("could not save private MCP settings")
		}
	}
	r.file = next
	if next.Config.Local {
		r.port.Store(int64(next.Config.LocalPort))
	} else {
		r.port.Store(0)
	}
	return nil
}

func (s *Server) bindRemoteLocked(next remoteFile) error {
	r := &s.remote
	m := r.manager.Load()
	if !next.Config.Enabled() {
		if m != nil {
			r.manager.Store(nil)
			m.Close()
		}
		return nil
	}
	if m == nil {
		m = agentmcp.New(s.remoteHandler)
		m.SetLogFunc(s.engine.LogHub().AppendSystem)
	}
	ctx, inst := s.engine.AgentRuntime()
	if err := m.Configure(next.Config, next.Secrets, inst, ctx); err != nil {
		// A failed rebind must not leave the previous credentials usable.
		r.manager.Store(nil)
		r.port.Store(0)
		m.Close()
		return errors.New("could not activate remote MCP")
	}
	r.manager.Store(m)
	return nil
}

// Configure synchronously retires the old TLS listeners before tsnet closes.
// The daemon's loopback listener stays available while the proxy restarts.
func (s *Server) stopAgentRuntimeLocked() error {
	r := &s.remote
	r.mu.Lock()
	defer r.mu.Unlock()
	if m := r.manager.Load(); m != nil {
		if err := m.Configure(r.file.Config, r.file.Secrets, nil); err != nil {
			m.Close()
		}
	}
	return s.engine.Stop()
}

func (s *Server) attachRemoteRuntime() {
	r := &s.remote
	r.mu.Lock()
	defer r.mu.Unlock()
	if m := r.manager.Load(); m != nil {
		ctx, inst := s.engine.AgentRuntime()
		if err := m.Configure(r.file.Config, r.file.Secrets, inst, ctx); err != nil {
			s.engine.LogHub().AppendSystem(3, "Remote MCP transport unavailable")
		}
	}
}

type remoteUpdate struct {
	AllowRemoteStop                             *bool
	LocalEnabled, TailnetEnabled, FunnelEnabled *bool
	LocalPort, TailnetPort, FunnelPort          *int
	Permission                                  *string
	ConfirmFunnel                               bool
	LeaseMinutes                                *int
}

func assignRemote[T any](dest *T, src *T) {
	if src != nil {
		*dest = *src
	}
}

func (s *Server) patchRemote(cfg *agentmcp.Config, raw json.RawMessage) error {
	var p remoteUpdate
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(&p) != nil {
		return agent.ErrInvalid
	}
	prev := *cfg
	assignRemote(&cfg.Local, p.LocalEnabled)
	assignRemote(&cfg.Tailnet, p.TailnetEnabled)
	assignRemote(&cfg.Funnel, p.FunnelEnabled)
	assignRemote(&cfg.LocalPort, p.LocalPort)
	assignRemote(&cfg.TailnetPort, p.TailnetPort)
	assignRemote(&cfg.FunnelPort, p.FunnelPort)
	assignRemote(&cfg.Permission, p.Permission)
	assignRemote(&cfg.AllowRemoteStop, p.AllowRemoteStop)
	if p.Permission != nil || !cfg.Enabled() {
		cfg.WriteLeaseLevel, cfg.WriteLeaseUntilMs = "", 0
	}
	if p.LeaseMinutes != nil {
		switch *p.LeaseMinutes {
		case 0:
			cfg.WriteLeaseLevel, cfg.WriteLeaseUntilMs = "", 0
		case 15, 60:
			if !cfg.Enabled() {
				return agent.ErrInvalid
			}
			cfg.WriteLeaseLevel = "control"
			cfg.WriteLeaseUntilMs = time.Now().Add(time.Duration(*p.LeaseMinutes) * time.Minute).UnixMilli()
		default:
			return agent.ErrInvalid
		}
	}
	if cfg.Funnel && (!prev.Funnel || cfg.FunnelPort != prev.FunnelPort) {
		ctx, inst := s.engine.AgentRuntime()
		ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
		defer cancel()
		if !p.ConfirmFunnel || inst == nil || !agentmcp.FunnelAllowed(ctx, inst, cfg.FunnelPort) {
			return agent.ErrDenied
		}
	}
	return nil
}

func (s *Server) remoteStatusLocked() map[string]any {
	r := &s.remote
	cfg := r.file.Config
	st := agentmcp.Status{Local: "off", Tailnet: "off", Funnel: "off"}
	if m := r.manager.Load(); m != nil {
		st = m.Status()
	} else {
		if cfg.Local {
			st.Local = "error"
		}
		if cfg.Tailnet {
			st.Tailnet = "error"
		}
		if cfg.Funnel {
			st.Funnel = "error"
		}
	}
	if !cfg.Funnel && !cfg.Tailnet {
		ctx, inst := s.engine.AgentRuntime()
		if inst != nil && s.engine.TailscaleStatus().BackendState == "Running" {
			ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
			defer cancel()
			checked := agentmcp.CheckTailnet(ctx, inst, cfg.FunnelPort)
			st.TailscaleRunning = checked.TailscaleRunning
			st.CertDomains = checked.CertDomains
			st.Domain = checked.Domain
			st.FunnelAllowed = checked.FunnelAllowed
		}
	} else if !cfg.Funnel {
		ctx, inst := s.engine.AgentRuntime()
		if inst != nil && s.engine.TailscaleStatus().BackendState == "Running" {
			ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
			defer cancel()
			checked := agentmcp.CheckTailnet(ctx, inst, cfg.FunnelPort)
			st.TailscaleRunning = checked.TailscaleRunning
			st.FunnelAllowed = checked.FunnelAllowed
			if len(st.CertDomains) == 0 {
				st.CertDomains = checked.CertDomains
			}
		}
	}
	tailscaleRunning := st.TailscaleRunning || s.engine.TailscaleStatus().BackendState == "Running"
	tailscaleHttpsMissing := tailscaleRunning && len(st.CertDomains) == 0 && st.Domain == ""
	return map[string]any{
		"localEnabled": cfg.Local, "tailnetEnabled": cfg.Tailnet, "funnelEnabled": cfg.Funnel,
		"localPort": cfg.LocalPort, "tailnetPort": cfg.TailnetPort, "funnelPort": cfg.FunnelPort,
		"permission": cfg.Permission, "allowRemoteStop": cfg.AllowRemoteStop, "writeLeaseUntilMs": cfg.WriteLeaseUntilMs,
		"localState": st.Local, "tailnetState": st.Tailnet, "funnelState": st.Funnel,
		"activeRequests": st.Active, "totalRequests": st.Requests, "funnelAllowed": st.FunnelAllowed,
		"tailscaleRunning": tailscaleRunning, "tailscaleHttpsMissing": tailscaleHttpsMissing,
	}
}

func (r *remoteAccess) copyValue(target string) (string, error) {
	m := r.manager.Load()
	if m == nil {
		return "", agent.ErrDenied
	}
	// remoteCommand holds r.mu across the status, endpoint and credential
	// lookup so rotation cannot mix different generations in a copied config.
	return r.file.copyValue(m.Status(), target)
}

func (f remoteFile) copyValue(st agentmcp.Status, target string) (string, error) {
	if target == "token" {
		return f.BearerToken, nil
	}
	transport, config := strings.CutPrefix(target, "config-")
	domain := strings.TrimSuffix(st.Domain, ".")
	host := func(port int) string {
		if port == 443 {
			return domain
		}
		return fmt.Sprintf("%s:%d", domain, port)
	}
	var endpoint string
	switch transport {
	case "local":
		if f.Config.Local && st.Local == "ready" {
			endpoint = fmt.Sprintf("http://127.0.0.1:%d/mcp", f.Config.LocalPort)
		}
	case "tailnet":
		if f.Config.Tailnet && st.Tailnet == "ready" && domain != "" {
			endpoint = "https://" + host(f.Config.TailnetPort) + "/mcp"
		}
	case "funnel":
		if f.Config.Funnel && st.Funnel == "ready" && domain != "" {
			endpoint = "https://" + host(f.Config.FunnelPort) + "/mcp/" + f.FunnelPathSlug
		}
	}
	if endpoint == "" {
		return "", agent.ErrInvalid
	}
	if !config {
		return endpoint, nil
	}
	data, err := json.Marshal(map[string]any{
		"mcpServers": map[string]any{
			"hacbox": map[string]any{
				"type":    "streamable-http",
				"url":     endpoint,
				"headers": map[string]string{"Authorization": "Bearer " + f.BearerToken},
			},
		},
	})
	return string(data), err
}

// Only the authenticated desktop dispatcher calls this. These methods are
// intentionally absent from the local agent and MCP capability tables.
func (s *Server) remoteCommand(method string, raw json.RawMessage) (any, error) {
	r := &s.remote
	if method == "agent/remote/update" {
		s.settingsMu.Lock()
		defer s.settingsMu.Unlock()
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	defer r.releaseUnused()
	select {
	case <-s.stopCh:
		return nil, net.ErrClosed
	default:
	}
	if err := r.read(s.dataDir, method != "agent/remote/status"); err != nil {
		return nil, err
	}
	next := r.file
	switch method {
	case "agent/remote/status":
		return s.remoteStatusLocked(), nil
	case "agent/remote/update":
		if err := s.patchRemote(&next.Config, raw); err != nil {
			return nil, err
		}
		if next.BearerToken == "" {
			secrets, err := agentmcp.NewSecrets()
			if err != nil {
				return nil, err
			}
			next.Secrets = secrets
		}
	case "agent/remote/copy", "agent/remote/rotate":
		var p struct{ Target string }
		if json.Unmarshal(raw, &p) != nil {
			return nil, agent.ErrInvalid
		}
		if method == "agent/remote/copy" {
			return r.copyValue(p.Target)
		}
		if next.BearerToken == "" {
			return nil, agent.ErrInvalid
		}
		keys, err := agentmcp.NewSecrets()
		if err != nil {
			return nil, err
		}
		switch p.Target {
		case "token":
			next.BearerToken = keys.BearerToken
		case "path":
			next.FunnelPathSlug = keys.FunnelPathSlug
		default:
			return nil, agent.ErrInvalid
		}
	default:
		return nil, agent.ErrDenied
	}
	if err := s.configureRemoteLocked(next, true); err != nil {
		return nil, err
	}
	return s.remoteStatusLocked(), nil
}
