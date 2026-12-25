package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/hacrubin/hacbox/core-shared/override"
)

type AgentHostBridge interface {
	HandleRpc(method string, paramsJson string) (string, error)
}

type mobileAgent struct {
	manager *agentmcp.Manager
	bridge  AgentHostBridge
	tickets sync.Map
	writes  sync.Mutex
}

var remote struct {
	sync.Mutex
	host    AgentHostBridge
	current atomic.Pointer[mobileAgent]
	port    int
}

var nextTicket atomic.Uint64
var errRemote = errors.New("remote MCP unavailable")

func SetAgentHostBridge(bridge AgentHostBridge) {
	remote.Lock()
	defer remote.Unlock()
	closeAgent()
	remote.host = bridge
}

func NewAgentSecretsJson() string {
	keys, err := agentmcp.NewSecrets()
	if err != nil {
		return ""
	}
	b, _ := json.Marshal(keys)
	return string(b)
}

func ConfigureRemoteMcp(configJson string) error {
	var cfg struct {
		agentmcp.Config
		agentmcp.Secrets
		MixedPort      int
		ControllerPort int
	}
	if json.Unmarshal([]byte(configJson), &cfg) != nil {
		return agentmcp.ErrInvalid
	}
	cfg.Android = true
	if err := cfg.Validate(cfg.MixedPort, cfg.ControllerPort); err != nil {
		return err
	}
	remote.Lock()
	defer remote.Unlock()
	remote.port = cfg.FunnelPort
	if !cfg.Enabled() {
		closeAgent()
		return nil
	}
	instanceMu.RLock()
	inst, ctx := mainBox, mainCtx
	instanceMu.RUnlock()
	if remote.host == nil || inst == nil || ctx == nil || !coreRunning.Load() {
		return errRemote
	}
	a := remote.current.Load()
	if a == nil {
		a = &mobileAgent{bridge: remote.host}
		a.manager = agentmcp.New(a.handle)
	}
	if err := a.manager.Configure(cfg.Config, cfg.Secrets, inst, ctx); err != nil {
		return errRemote
	}
	remote.current.Store(a)
	return nil
}

func closeAgent() {
	if a := remote.current.Swap(nil); a != nil {
		a.manager.Close()
	}
}

func CloseRemoteMcp() {
	remote.Lock()
	defer remote.Unlock()
	closeAgent()
}

func CheckRemoteFunnel(port int32) bool {
	instanceMu.RLock()
	inst := mainBox
	instanceMu.RUnlock()
	return agentmcp.FunnelAllowed(context.Background(), inst, int(port))
}

func GetRemoteMcpStatusJson() string {
	s := agentmcp.Status{Local: "off", Tailnet: "off", Funnel: "off", CertDomains: []string{}}
	if a := remote.current.Load(); a != nil {
		s = a.manager.Status()
	}
	if s.Tailnet == "off" && s.Funnel == "off" {
		remote.Lock()
		p := remote.port
		remote.Unlock()
		if p == 0 {
			p = 8443
		}
		instanceMu.RLock()
		inst := mainBox
		instanceMu.RUnlock()
		checked := agentmcp.CheckTailnet(context.Background(), inst, p)
		s.TailscaleRunning = checked.TailscaleRunning
		if checked.Domain != "" {
			s.Domain = checked.Domain
			s.CertDomains = checked.CertDomains
			s.FunnelAllowed = checked.FunnelAllowed
		}
	}
	b, _ := json.Marshal(s)
	return string(b)
}

// A ticket exists only on the original synchronous JNI call stack. The
// repository rechecks it after acquiring its transaction and before committing.
func AgentCommitAllowed(ticket string) bool {
	a := remote.current.Load()
	if a == nil {
		return false
	}
	v, ok := a.tickets.Load(ticket)
	return ok && v.(*agentmcp.Call).Valid() && v.(*agentmcp.Call).Ctx.Err() == nil
}

// Only a top-level error field is a bridge failure. A node name or a
// nested value may contain the same text.
func (a *mobileAgent) callHost(method, params string) (string, error) {
	raw, err := a.bridge.HandleRpc(method, params)
	if err != nil || !json.Valid([]byte(raw)) {
		return "", errRemote
	}
	if strings.HasPrefix(strings.TrimSpace(raw), "{") {
		var envelope struct {
			Failure json.RawMessage `json:"_agentError"`
		}
		if json.Unmarshal([]byte(raw), &envelope) != nil {
			return "", errRemote
		}
		if envelope.Failure != nil {
			var code string
			if json.Unmarshal(envelope.Failure, &code) != nil {
				return "", errRemote
			}
			return "", agentmcp.HostFailure(code)
		}
	}
	return raw, nil
}

func (a *mobileAgent) handle(c *agentmcp.Call) (any, error) {
	write := agentmcp.Required(c.Method) > agentmcp.Read
	if write && !strings.HasPrefix(c.Method, "agent/subscription/") && !strings.HasPrefix(c.Method, "agent/ruleset/") {
		a.writes.Lock()
		defer a.writes.Unlock()
	}
	if !c.Valid() || c.Ctx.Err() != nil {
		return nil, agentmcp.RPCFailure(-32003)
	}
	var p struct {
		URL, Method, ID, Domain, Server, Outbound, Peer, Level string
		Limit                                                  int
		FailuresOnly, DryRun                                   bool
	}
	if json.Unmarshal(c.Params, &p) != nil {
		return nil, agentmcp.ErrInvalid
	}
	switch c.Method {
	case "agent/diag/httpProbe", "agent/diag/egress":
		instanceMu.RLock()
		inst, ctx := mainBox, mainCtx
		instanceMu.RUnlock()
		if ctx == nil {
			return nil, errRemote
		}
		ctx, cancel := context.WithCancel(ctx)
		defer cancel()
		stop := context.AfterFunc(c.Ctx, cancel)
		defer stop()
		return agentmcp.WebProbe(ctx, inst, p.Outbound, p.URL, p.Method, c.Method == "agent/diag/egress")
	case "agent/diag/dns":
		return lookupRemoteDNS(p.Domain, p.Server)
	case "agent/diag/udp":
		return testRemoteUDP(c.Ctx, p.Outbound)
	case "agent/diag/recent":
		return a.manager.Recent().List(p.Limit, p.FailuresOnly), nil
	case "agent/diag/logs":
		return remoteLogs(p.Level, p.Limit)
	case "agent/diag/connections":
		return remoteConnections(p.Limit), nil
	case "agent/diag/traffic":
		return json.RawMessage(GetStatsJson()), nil
	case "agent/tailscale/status", "agent/tailscale/ping":
		instanceMu.RLock()
		inst := mainBox
		instanceMu.RUnlock()
		if c.Method == "agent/tailscale/status" {
			return agentmcp.TailscaleStatus(c.Ctx, inst)
		}
		return agentmcp.TailscalePing(c.Ctx, inst, p.Peer)
	case "agent/core/resetNetwork", "agent/diag/closeConnection", "agent/diag/closeAll":
		if c.Method == "agent/diag/closeConnection" && p.ID == "" {
			return nil, agentmcp.ErrInvalid
		}
		if !c.Valid() {
			return nil, agentmcp.RPCFailure(-32003)
		}
		ok := true
		if !p.DryRun {
			if c.Method == "agent/core/resetNetwork" {
				ResetNetwork()
			} else if c.Method == "agent/diag/closeAll" {
				CloseAllConnections()
			} else {
				ok = CloseConnection(p.ID)
			}
			audit, _ := json.Marshal(map[string]any{"scope": c.Scope, "success": ok, "method": c.Method})
			if _, err := a.callHost("agent/runtime/audit", string(audit)); err != nil {
				return nil, err
			}
		}
		return map[string]any{"dryRun": p.DryRun, "success": ok, "valid": ok, "canUndo": false, "requiresReload": false, "wouldReload": false, "warnings": []string{}}, nil
	}
	var args map[string]json.RawMessage
	if json.Unmarshal(c.Params, &args) != nil {
		return nil, errRemote
	}
	if c.Method == "agent/override/set" {
		args = map[string]json.RawMessage{"patch": c.Params}
		if p.DryRun {
			args["dryRun"] = json.RawMessage("true")
		}
	}
	ticket := strconv.FormatUint(nextTicket.Add(1), 10)
	a.tickets.Store(ticket, c)
	defer a.tickets.Delete(ticket)
	args["scope"], _ = json.Marshal(c.Scope)
	args["ticket"], _ = json.Marshal(ticket)
	data, _ := json.Marshal(args)
	raw, err := a.callHost(c.Method, string(data))
	if err != nil {
		return nil, err
	}
	if c.Method == "agent/route/explain" {
		var preview struct {
			Config                               json.RawMessage
			OutboundMode, ProfileID, ProfileName string
		}
		var input agentmcp.RouteInput
		if json.Unmarshal([]byte(raw), &preview) != nil || len(preview.Config) == 0 || json.Unmarshal(c.Params, &input) != nil {
			return nil, errRemote
		}
		var groups []agentmcp.Selection
		_ = json.Unmarshal([]byte(GetOutboundGroupsJson()), &groups)
		answer, err := agentmcp.Explain(input, agentmcp.Preview{Config: string(preview.Config), Mode: preview.OutboundMode, ProfileID: preview.ProfileID, ProfileName: agentmcp.Label(preview.ProfileName), Groups: groups})
		if err != nil {
			return nil, agentmcp.ErrInvalid
		}
		return answer, nil
	}
	if !write && c.Method != "agent/status" {
		return json.RawMessage(raw), nil
	}
	var result map[string]json.RawMessage
	if json.Unmarshal([]byte(raw), &result) != nil || result == nil {
		return nil, errRemote
	}
	if c.Method == "agent/status" {
		result["runtime"] = json.RawMessage(GetStatsJson())
		result["remoteMcp"], _ = json.Marshal(a.manager.Status())
		instanceMu.RLock()
		inst := mainBox
		instanceMu.RUnlock()
		if status, e := agentmcp.TailscaleStatus(c.Ctx, inst); e == nil {
			result["tailscale"], _ = json.Marshal(status)
		}
	}
	stop := string(result["_stop"]) == "true" && c.Method == "agent/core/stop"
	reload := string(result["_reload"]) == "true"
	delete(result, "_stop")
	delete(result, "_reload")
	if write && !p.DryRun && (stop || reload) {
		method := "agent/deferred/reload"
		if stop {
			method = "agent/deferred/stop"
		}
		c.AfterFlush = func() {
			if remote.current.Load() == a && (!(stop || c.Method == "agent/core/reload") || c.Valid()) {
				_, _ = a.bridge.HandleRpc(method, "{}")
			}
		}
	}
	return result, nil
}
func AgentOverrideReferencesPolicy(raw, tag string) (bool, error) {
	var cfg override.Config
	if strings.TrimSpace(raw) != "" && json.Unmarshal([]byte(raw), &cfg) != nil {
		return false, agentmcp.ErrInvalid
	}
	return cfg.ReferencesPolicyGroup(tag), nil
}

func AgentOverrideViewJson(raw string) (string, error) {
	v, err := agentmcp.OverrideView(raw)
	if err != nil {
		return "", err
	}
	data, err := json.Marshal(v)
	return string(data), err
}
func AgentPatchOverrideJson(raw, patch string, admin bool) (string, error) {
	return agentmcp.PatchOverride(raw, json.RawMessage(patch), admin)
}

// Only WarningsJson is public MCP output. Config is used inside the Android
// candidate validator and never passed to the remote response.
type AgentOverrideCandidate struct {
	Config       string
	WarningsJson string
}

func AgentApplyOverride(config, raw, hosts, primary, mode string) (*AgentOverrideCandidate, error) {
	var notes []string
	out, err := applyConfigOverrideMode(config, raw, hosts, primary, mode, false, &notes)
	if err != nil {
		return nil, err
	}
	b, _ := json.Marshal(agentmcp.OverrideWarnings(notes))
	return &AgentOverrideCandidate{Config: out, WarningsJson: string(b)}, nil
}
