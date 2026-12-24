package rpc

import (
	"bufio"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

type agentEndpointFile struct {
	ServiceEndpointFile
	SocketPath      string `json:"socketPath"`
	Permission      string `json:"permission"`
	ProtocolVersion int    `json:"protocolVersion"`
}

type agentEndpoint struct {
	rpcEndpoint
	remote       *agentmcp.Call
	token, scope string
	clients      map[*clientConn]bool
}

type agentManager struct {
	reset  sync.Mutex
	mu     sync.Mutex
	writes sync.Mutex
	probes sync.Mutex
	probe  *agentProbe
	status sync.Mutex
	ep     *agentEndpoint

	// reset guards the file lock across listener generations and settings writes.
	owner    *os.File
	reserved bool
}

func (s *Server) agentSummary() any {
	cfg := s.store.Settings().AgentControl
	s.agent.mu.Lock()
	defer s.agent.mu.Unlock()
	ep := s.agent.ep
	n := 0
	if ep != nil {
		for _, active := range ep.clients {
			if active {
				n++
			}
		}
	}
	return map[string]any{"enabled": cfg.Enabled, "ready": ep != nil, "connections": n, "permission": cfg.Permission}
}

func (s *Server) publishAgentStatus() {
	s.agent.status.Lock()
	defer s.agent.status.Unlock()
	s.broadcast("agent/statusSummary", s.agentSummary())
}

var errAgentOwner = errors.New("agent settings changed in another core; reconnect the desktop")

func persistedAgentControl(dir string) (model.AgentControl, error) {
	var state struct {
		Version  int
		Settings struct{ AgentControl model.AgentControl }
	}
	state.Settings.AgentControl = model.DefaultAgentControl()
	raw, err := agent.ReadLocal(filepath.Join(dir, "hacbox-state.json"))
	if err != nil || json.Unmarshal(raw, &state) != nil || state.Version < 1 {
		return model.AgentControl{}, errAgentOwner
	}
	return state.Settings.AgentControl, nil
}

// Caller holds reset. The desktop and service can overlap while handing off,
// but only the endpoint owner can commit access changes during that window.
func (a *agentManager) claim(dir string) error {
	if a.owner != nil {
		return nil
	}
	f, err := agent.Lock(filepath.Join(dir, "agent.lock"), true)
	if err != nil {
		return err
	}
	a.owner = f
	return nil
}

func (a *agentManager) releaseUnused() {
	if !a.reserved && a.ep == nil && a.owner != nil {
		a.owner.Close()
		a.owner = nil
	}
}

func (s *Server) guardAgentControl(previous model.AgentControl) (func(), error) {
	a := &s.agent
	a.reset.Lock()
	defer a.reset.Unlock()
	select {
	case <-s.stopCh:
		return nil, net.ErrClosed
	default:
	}
	if a.reserved {
		return nil, errAgentOwner
	}
	if err := a.claim(s.dataDir); err != nil {
		return nil, err
	}
	if s.store.CheckCurrent() != nil || s.store.Settings().AgentControl != previous {
		a.releaseUnused()
		return nil, errAgentOwner
	}
	a.reserved = true
	return func() {
		a.reset.Lock()
		a.reserved = false
		a.releaseUnused()
		a.reset.Unlock()
	}, nil
}

// Caller holds reset. Detach before closing any transport, so sockets can
// finish outside the client lock without mutating the retired map.
func (a *agentManager) detach() {
	a.mu.Lock()
	old := a.ep
	a.ep = nil
	a.mu.Unlock()
	if old == nil {
		return
	}
	old.listener.Close()
	if old.unixListener != nil {
		old.unixListener.Close()
	}
	for c := range old.clients {
		_ = c.closer.Close()
	}
	agent.RemoveOwned(old.path, old.raw)
}

func (s *Server) resetAgent(rotate bool) error {
	a := &s.agent
	a.reset.Lock()
	defer a.reset.Unlock()
	defer a.releaseUnused()
	cfg := s.store.Settings().AgentControl
	select {
	case <-s.stopCh:
		cfg.Enabled = false
	default:
	}
	if a.ep != nil && !rotate && cfg.Enabled && a.ep.scope == cfg.Permission && s.store.CheckCurrent() == nil {
		return nil
	}
	a.detach()
	if !cfg.Enabled {
		return nil
	}
	if err := a.claim(s.dataDir); err != nil {
		return err
	}
	// Never promote a stale copy of settings after acquiring a retired owner's lock.
	if s.store.CheckCurrent() != nil {
		return errAgentOwner
	}
	ep, err := s.listenAgent(cfg.Permission)
	if err != nil {
		return err
	}
	a.mu.Lock()
	a.ep = ep
	a.mu.Unlock()
	go s.acceptAgents(ep, ep.listener)
	if ep.unixListener != nil {
		go s.acceptAgents(ep, ep.unixListener)
	}
	return nil
}

func (s *Server) listenAgent(scope string) (*agentEndpoint, error) {
	var key [32]byte
	var socketID [6]byte
	if _, err := rand.Read(socketID[:]); err != nil {
		return nil, err
	}
	if _, err := rand.Read(key[:]); err != nil {
		return nil, err
	}
	sha, err := fileSHA256Hex(s.execPath)
	if err != nil {
		return nil, err
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	token := hex.EncodeToString(key[:])
	ul, path := agentSocket(s.dataDir, hex.EncodeToString(socketID[:]))
	info := agentEndpointFile{
		ServiceEndpointFile: ServiceEndpointFile{
			Addr: ln.Addr().String(), Token: token, PID: os.Getpid(),
			StartedAt: model.NowMs(), BinaryPath: s.execPath, BinarySHA256: sha,
		},
		SocketPath: path, Permission: scope, ProtocolVersion: 1,
	}
	raw, err := json.Marshal(info)
	dst := filepath.Join(s.dataDir, "agent-endpoint.json")
	if err == nil {
		err = agent.Publish(dst, s.userSID, raw)
	}
	if err != nil {
		ln.Close()
		if ul != nil {
			ul.Close()
		}
		return nil, err
	}
	return &agentEndpoint{rpcEndpoint: rpcEndpoint{listener: ln, unixListener: ul, path: dst, raw: raw}, token: token, scope: scope, clients: make(map[*clientConn]bool)}, nil
}

func (s *Server) acceptAgents(ep *agentEndpoint, ln net.Listener) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		cc := &clientConn{writer: c, closer: c, isAgent: true}
		s.agent.mu.Lock()
		if s.agent.ep != ep || len(ep.clients) >= 64 {
			s.agent.mu.Unlock()
			c.Close()
			continue
		}
		ep.clients[cc] = false
		s.agent.mu.Unlock()
		go s.serveAgent(ep, cc, c)
	}
}

func (s *Server) serveAgent(ep *agentEndpoint, cc *clientConn, c net.Conn) {
	defer func() {
		c.Close()
		s.agent.mu.Lock()
		if s.agent.ep == ep {
			delete(ep.clients, cc)
		}
		s.agent.mu.Unlock()
		if cc.authed {
			s.publishAgentStatus()
		}
	}()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	scan := bufio.NewScanner(c)
	scan.Buffer(make([]byte, 4096), 4<<20)
	for scan.Scan() {
		var req Request
		if json.Unmarshal(scan.Bytes(), &req) != nil || req.JSONRPC != "2.0" {
			return
		}
		res := Response{JSONRPC: "2.0", ID: req.ID}
		if !cc.authed {
			var auth struct{ Token string }
			if req.Method != "auth" || json.Unmarshal(req.Params, &auth) != nil || subtle.ConstantTimeCompare([]byte(auth.Token), []byte(ep.token)) != 1 {
				res.Error = &RPCError{Code: -32001, Message: "unauthorized"}
				_ = cc.send(res)
				return
			}
			if !s.agentActive(ep) {
				return
			}
			s.agent.mu.Lock()
			if s.agent.ep != ep {
				s.agent.mu.Unlock()
				return
			}
			ep.clients[cc], cc.authed = true, true
			s.agent.mu.Unlock()
			_ = c.SetReadDeadline(time.Time{})
			res.Result = map[string]any{"ok": true, "pid": os.Getpid()}
			s.publishAgentStatus()
		} else {
			res.Result, res.Error = s.agentRequest(ep, req.Method, req.Params)
		}
		if cc.send(res) != nil {
			return
		}
	}
}

// Serialize only publication with token replacement and MCP port changes.
// Lease expiry and revocation can still intervene during downloads or validation.
func (s *Server) publishAgentMutation(ep *agentEndpoint, commit func() error) error {
	if ep != nil && ep.remote == nil {
		s.agent.reset.Lock()
		defer s.agent.reset.Unlock()
		if s.agent.ep != ep {
			return agent.ErrDenied
		}
		select {
		case <-s.stopCh:
			return agent.ErrDenied
		default:
		}
	}
	s.remote.commit.Lock()
	defer s.remote.commit.Unlock()
	if ep != nil && ep.remote != nil && !s.agentActive(ep) {
		return agent.ErrDenied
	}
	return commit()
}

func (s *Server) agentActive(ep *agentEndpoint) bool {
	if ep == nil {
		return true // Trusted desktop management RPC.
	}
	select {
	case <-s.stopCh:
		return false
	default:
	}
	if ep.remote != nil {
		return !s.remote.updating.Load() && ep.remote.Valid() && s.store.CheckCurrent() == nil
	}
	cfg := s.store.Settings().AgentControl
	if !cfg.Enabled || cfg.Permission != ep.scope {
		return false
	}
	a := &s.agent
	if s.store.CheckCurrent() != nil {
		a.reset.Lock()
		if a.ep == ep {
			a.detach()
			a.releaseUnused()
		}
		a.reset.Unlock()
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.ep == ep
}

func (s *Server) startAgent() {
	s.startRemote()
	if s.resetAgent(false) == nil {
		return
	}
	// During a desktop-to-service handoff the previous core may still own the
	// listener. Retry only until it has had a chance to finish shutting down.
	go func() {
		for range 10 {
			select {
			case <-s.stopCh:
				return
			case <-time.After(time.Second):
				if s.resetAgent(false) == nil {
					s.publishAgentStatus()
					return
				}
			}
		}
		s.LogDiagnostic(3, "Agent listener unavailable")
	}()
}

func canStartHeadless(cfg model.AgentControl) bool {
	return cfg.Enabled && cfg.AllowHeadlessStart && agent.Level(cfg.Permission) >= agent.Control
}

// CoreGuard holds core.lock throughout a core's lifetime. A second lock
// serializes headless starts across the non-atomic exclusive-to-shared switch.
type CoreGuard struct {
	core, startup *os.File
}

func (g *CoreGuard) Close() error {
	var err error
	if g.core != nil {
		err = g.core.Close()
		g.core = nil
	}
	if g.startup != nil {
		err = errors.Join(err, g.startup.Close())
		g.startup = nil
	}
	return err
}

func (g *CoreGuard) allowHandoff() error {
	path := g.core.Name()
	if err := g.core.Close(); err != nil {
		return err
	}
	var err error
	g.core, err = agent.Lock(path, false)
	if err != nil {
		return err // Keep the startup lock until shutdown.
	}
	err = g.startup.Close()
	g.startup = nil
	return err
}

// Desktop/service handoff may overlap. Headless startup requires exclusive
// access until both the Agent and desktop endpoints have been published.
func GuardHeadless(dir string, headless bool) (*CoreGuard, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	var g CoreGuard
	var err error
	if headless {
		g.startup, err = agent.Lock(filepath.Join(dir, "headless-start.lock"), true)
		if err != nil {
			return nil, err
		}
	}
	g.core, err = agent.Lock(filepath.Join(dir, "core.lock"), headless)
	if err != nil {
		g.Close()
		return nil, err
	}
	if !headless {
		return &g, nil
	}
	fail := func() (*CoreGuard, error) { g.Close(); return nil, errors.New("headless launch unavailable") }
	for _, name := range []string{"agent-endpoint.json", "service-endpoint.json", "background-endpoint.json"} {
		var ep ServiceEndpointFile
		b, err := agent.ReadLocal(filepath.Join(dir, name))
		if err != nil || json.Unmarshal(b, &ep) != nil {
			continue
		}
		host, _, err := net.SplitHostPort(ep.Addr)
		if err != nil || host != "127.0.0.1" {
			continue
		}
		c, err := net.DialTimeout("tcp4", ep.Addr, 300*time.Millisecond)
		if err == nil {
			c.Close()
			return fail()
		}
	}
	cfg, err := persistedAgentControl(dir)
	if err != nil || !canStartHeadless(cfg) {
		return fail()
	}
	return &g, nil
}

func (s *Server) ServeHeadless(guard *CoreGuard) error {
	cfg := s.store.Settings().AgentControl
	if !canStartHeadless(cfg) {
		return errors.New("headless access disabled")
	}
	if guard == nil || guard.startup == nil || guard.core == nil || guard.core.Name() != filepath.Join(s.dataDir, "core.lock") {
		return errors.New("missing headless startup lock")
	}
	if err := s.resetAgent(false); err != nil {
		return err
	}
	ln, ul, err := s.openEndpointWithMode(filepath.Join(s.dataDir, "background-endpoint.json"), false)
	if err != nil {
		return err
	}
	defer s.closeEndpoint()
	if err := guard.allowHandoff(); err != nil {
		return err
	}
	s.startRemote()
	return s.serveListeners(ln, ul, nil, true)
}
