package rpc

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/hacrubin/hacbox/core-shared/override"
)

type agentParams struct {
	raw                                                             json.RawMessage
	ImportMode, GroupName, UserAgent, Type, Format, DefaultOutbound string
	AutoUpdate                                                      bool
	IntervalHours, URLTestIntervalSec                               int
	OriginGroupID                                                   *int64
	IncludeAllNodes, Hidden                                         *bool
	Hops, MemberRefs                                                []string
	SourceGroupIds                                                  []int64
	IncludeRegex, ExcludeRegex, Detour                              *string

	Replace                              *bool
	PrependRules, AppendRules            json.RawMessage
	Hosts, AppendNodeGroups              json.RawMessage
	DirectDns, RemoteDns, JsonMergePatch json.RawMessage

	ID         string
	Mode       string
	Action     string
	App        string
	Group      string
	Target     string
	MatchType  string
	Value      string
	Outbound   string
	Name       string
	Profile    string
	SnapshotID string
	Tag        string
	URL        string
	Text       string
	GroupID    int64
	Enabled    *bool
	Position   *int
	Limit      int
	Settings   map[string]json.RawMessage
	DryRun     bool
}

// Only summarize validated enums and setting names. Never echo an address,
// subscription body or an untrusted label into an action receipt.
func (p agentParams) summary(a agent.Action) string {
	switch a.Method {
	case "agent/settings/update":
		keys := make([]string, 0, len(p.Settings))
		for k := range p.Settings {
			if agent.AllowedSetting(k) {
				keys = append(keys, k)
			}
		}
		slices.Sort(keys)
		return a.Summary + " (" + strings.Join(keys, ", ") + ")"
	case "agent/mode/set":
		return a.Summary + " " + strings.ToUpper(p.Mode)
	case "agent/routing/ruleSave":
		return a.Summary + " (" + p.MatchType + ")"
	case "agent/appProxy/update":
		return a.Summary + " " + p.Action
	}
	return a.Summary
}

// encoding/json normally accepts duplicate keys and treats null as the zero
// value. Reject ambiguous previews and explicit invalid snapshot selectors.
func validAgentWrite(method string, raw json.RawMessage) bool {
	dec := json.NewDecoder(bytes.NewReader(raw))
	token, err := dec.Token()
	if err != nil {
		return false
	}
	if token == nil {
		return true // No parameters.
	}
	if token != json.Delim('{') {
		return false
	}
	seen := make(map[string]bool)
	for dec.More() {
		k, err := dec.Token()
		name, ok := k.(string)
		name = strings.ToLower(name)
		if err != nil || !ok || seen[name] {
			return false
		}
		seen[name] = true
		var value json.RawMessage
		if dec.Decode(&value) != nil {
			return false
		}
		if name == "dryrun" {
			if string(value) != "true" && string(value) != "false" {
				return false
			}
		} else if method == "agent/rollback/apply" {
			var id string
			if name != "snapshotid" || json.Unmarshal(value, &id) != nil || strings.TrimSpace(id) == "" {
				return false
			}
		}
	}
	_, err = dec.Token()
	return err == nil
}

func (s *Server) agentRequest(ep *agentEndpoint, method string, raw json.RawMessage) (any, *RPCError) {
	scope := "admin"
	if ep != nil {
		scope = ep.scope
	}
	need := agent.Required(method)
	if need == 0 || need > agent.Level(scope) || !s.agentActive(ep) {
		return nil, &RPCError{Code: -32003, Message: "permission denied"}
	}
	if len(raw) == 0 {
		raw = []byte("{}")
	}
	var p agentParams
	dec := json.NewDecoder(bytes.NewReader(raw))
	if need != agent.Read {
		// A misspelled preview flag must never turn into a real mutation.
		if !validAgentWrite(method, raw) {
			return nil, &RPCError{Code: -32602, Message: "invalid parameters"}
		}
		dec.DisallowUnknownFields()
	}
	if dec.Decode(&p) != nil {
		return nil, &RPCError{Code: -32602, Message: "invalid parameters"}
	}
	p.raw = raw
	if method == "agent/override/set" && len(p.JsonMergePatch) > 0 && scope != "admin" {
		return nil, &RPCError{Code: -32003, Message: "permission denied"}
	}
	var value any
	var err error
	if need == agent.Read {
		value, err = s.agentRead(method, raw, p.Limit, scope)
	} else if method == "agent/policy/test" || method == "agent/nodes/test" || strings.HasPrefix(method, "agent/subscription/") || strings.HasPrefix(method, "agent/ruleset/") {
		// Probes may block on the network for tens of seconds. Never queue a hot
		// selection behind one, or start unbounded overlapping probe batches.
		value, err = s.agentWrite(ep, method, scope, p)
	} else {
		s.agent.writes.Lock()
		defer s.agent.writes.Unlock()
		value, err = s.agentWrite(ep, method, scope, p)
	}
	if err == nil {
		return value, nil
	}
	// Never expose parser errors, wrapped engine errors or user input on this transport.
	switch {
	case errors.Is(err, errProbeBusy):
		return nil, &RPCError{Code: -32013, Message: errProbeBusy.Error()}
	case errors.Is(err, agent.ErrAmbiguous):
		return nil, &RPCError{Code: -32010, Message: agent.ErrAmbiguous.Error()}
	case errors.Is(err, agent.ErrPortConflict):
		return nil, &RPCError{Code: -32011, Message: agent.ErrPortConflict.Error()}
	case errors.Is(err, errAgentCoreStopped):
		return nil, &RPCError{Code: -32012, Message: errAgentCoreStopped.Error()}
	case errors.Is(err, errAgentNeedsDesktop):
		return nil, &RPCError{Code: -32006, Message: errAgentNeedsDesktop.Error()}
	case errors.Is(err, agent.ErrDenied):
		return nil, &RPCError{Code: -32003, Message: agent.ErrDenied.Error()}
	case errors.Is(err, agent.ErrInvalid), errors.Is(err, agentmcp.ErrInvalid):
		return nil, &RPCError{Code: -32602, Message: agent.ErrInvalid.Error()}
	case errors.Is(err, agent.ErrConfig):
		return nil, &RPCError{Code: -32005, Message: agent.ErrConfig.Error()}
	default:
		return nil, &RPCError{Code: -32000, Message: "operation failed"}
	}
}

func (s *Server) history() agent.History { return agent.History{Dir: s.dataDir, SID: s.userSID} }

func (s *Server) agentRead(method string, raw json.RawMessage, limit int, scope string) (any, error) {
	switch method {
	case "agent/mode/get":
		return map[string]any{"outboundMode": s.store.Settings().OutboundMode}, nil
	case "agent/ruleset/list":
		entries := s.rules.PreviewEntries(s.store.CustomRuleSets())
		out := make([]map[string]any, 0, len(entries))
		for _, rs := range entries {
			sourceType := "REMOTE"
			if engine.IsBundledRuleSetTag(rs.Tag) || strings.EqualFold(rs.SourceType, "BUNDLED") {
				sourceType = "BUNDLED"
			} else if strings.EqualFold(rs.SourceType, "CATALOG") {
				sourceType = "CATALOG"
			}
			out = append(out, map[string]any{
				"tag":           agentmcp.RuleSetLabel(rs.Tag),
				"sourceType":    sourceType,
				"format":        rs.Format,
				"ready":         rs.Ready,
				"sizeBytes":     rs.FileSizeBytes,
				"lastUpdatedMs": rs.LastUpdatedMs,
			})
		}
		return agentPage(raw, out), nil
	case "agent/diag/httpProbe", "agent/diag/egress", "agent/appProxy/installed", "agent/diag/recent", "agent/diag/dns", "agent/diag/udp", "agent/tailscale/status", "agent/tailscale/ping":
		return s.agentDiagnostics(method, raw)
	case "agent/ping":
		return map[string]any{"pong": true, "protocolVersion": 1, "permission": scope}, nil
	case "agent/audit/list", "agent/rollback/list":
		return s.history().List(limit, method == "agent/rollback/list", scope), nil
	case "agent/diag/traffic":
		return agent.RedactTraffic(s.engine.Stats()), nil
	case "agent/diag/logs":
		return agent.RedactLogs(s.engine.LogHub().Recent(), raw)
	case "agent/diag/connections":
		items := s.engine.Connections()
		if limit <= 0 || limit > 200 {
			limit = 200
		}
		if limit < len(items) {
			items = items[:limit]
		}
		return agent.RedactConnections(items), nil
	case "agent/override/get":
		return agentmcp.OverrideView(s.store.Settings().OverrideJson)
	case "agent/override/preview":
		view, _ := s.store.PrepareSubscription()
		warnings := []string{}
		valid := s.checkOverride(view, &warnings, false) == nil
		if !valid {
			warnings = append(warnings, "Invalid RULE configuration or unresolved injection")
		}
		return map[string]any{"valid": valid, "warnings": warnings}, nil
	case "agent/diag/trafficStats":
		return s.agentTrafficStats(raw)
	}
	source := s.store
	if method == "agent/route/explain" {
		// Source metadata and compiled rules must describe the same revision.
		source, _ = s.store.PrepareSubscription()
	}
	ss := source.Snapshot()
	snap := model.StateSnapshot{
		Settings: ss.Settings, Groups: ss.Groups, Profiles: ss.Profiles,
		Rules: ss.Rules, RoutingProfiles: ss.RoutingProfiles, PolicyGroups: ss.PolicyGroups,
	}
	var built *config.RuntimeBuildOutput
	switch method {
	case "agent/status":
		s.opMu.Lock()
		// Agent status does not expose service installation privileges.
		snap.Status = s.statusWithPrivilege(snap.Settings, s.stateRev.Load(), model.PrivilegeStatus{})
		s.opMu.Unlock()
		return s.agentStatus(snap, scope), nil
	case "agent/route/explain":
		built, _, _ = s.previewBuilder().buildCandidate(source, snap.Settings, snap.Settings.OverrideJson)
		fallthrough
	case "agent/policy/list":
		snap.RuntimeGroups = s.engine.OutboundGroups()
	}
	v, err := agent.ReadView(method, raw, snap, built)
	if errors.Is(err, agent.ErrAmbiguous) {
		return nil, agent.ErrAmbiguous
	}
	if err != nil {
		return nil, agent.ErrInvalid
	}
	switch rows := v.(type) {
	case []map[string]any:
		v = agentPage(raw, rows)
	case map[string]any:
		if rules, ok := rows["rules"].([]map[string]any); ok {
			rows["rules"] = agentPage(raw, rules)
		}
	}
	return v, nil
}

type agentSnapshot struct {
	// History reads the action first without decoding configuration or files.
	Action   agent.Action `json:"action"`
	Override *string      `json:"override,omitempty"`
	Graph    bool         `json:"graph,omitempty"`

	Backup  store.AgentBackup          `json:"backup"`
	Files   []engine.RuleSetFileBackup `json:"files,omitempty"`
	Entries []model.RuleSetEntry       `json:"entries,omitempty"`
}

func snapshotField(key string) bool {
	switch key {
	case "outboundMode", "selectedProfileId", "selectedGroupId", "lastProfileByGroup", "activeRoutingProfileId", "perAppEntries", "perAppBypassEntries", "perAppProxyEntries", "winBridgeEntries":
		return true
	}
	return agent.AllowedSetting(key)
}

func (s *Server) agentCheck(view *store.Store, allowEmpty bool, deferredRuleSets ...string) error {
	st := view.Settings()
	if s.checkRemotePort(st) != nil {
		return agent.ErrPortConflict
	}
	if st.ExternalController.Validate(st.MixedPort) != nil {
		return agent.ErrConfig
	}
	// An empty, stopped store is valid before the first import. Validate the
	// remaining configuration without persisting a fallback mode.
	if allowEmpty && !s.engine.IsRunning() && len(view.Profiles()) == 0 {
		st.OutboundMode = "DIRECT"
	}
	builder := s.previewBuilder()
	builder.allowMissingOverrideNodes = true
	builder.deferredRuleSets = deferredRuleSets
	built, ok, err := builder.buildCandidate(view, st, st.OverrideJson)
	if err != nil || !ok || built == nil || s.engine.CheckConfigWithController(built.ConfigJSON, st.ExternalController) != nil {
		return agent.ErrConfig
	}
	return nil
}

func (s *Server) agentWrite(ep *agentEndpoint, method, scope string, p agentParams) (any, error) {
	if !s.agentActive(ep) {
		return nil, agent.ErrDenied
	}
	history := s.history()
	remote := ep != nil && ep.remote != nil
	runtimeOnly := method == "agent/tailscale/exitNodeSet" || strings.HasPrefix(method, "agent/core/") || method == "agent/diag/closeAll" || method == "agent/diag/closeConnection" || method == "agent/nodes/test" || method == "agent/policy/test"
	ruleset := strings.HasPrefix(method, "agent/ruleset/")
	sub := strings.HasPrefix(method, "agent/subscription/")
	dry := p.DryRun || method == "agent/routing/dryRun"
	action := agent.NewAction(method, scope, !runtimeOnly)
	graph := graphChange(method)
	var restore agentSnapshot
	if method == "agent/rollback/apply" {
		if p.SnapshotID == "" {
			list := history.List(1, true, scope)
			if len(list) == 0 {
				return nil, agent.ErrInvalid
			}
			p.SnapshotID = list[0].SnapshotID
		}
		if err := history.Load(p.SnapshotID, &restore); err != nil {
			return nil, err
		}
		if !restore.Action.CanUndo || restore.Action.ID != p.SnapshotID {
			return nil, agent.ErrInvalid
		}
		graph = restore.Graph
		sub = restore.Backup.Subscriptions != nil && !graph
		ruleset = len(restore.Files) > 0 || len(restore.Entries) > 0
		if (sub || ruleset || agent.Required(restore.Action.Method) == agent.Admin || restore.Action.Scope == "admin") && scope != "admin" {
			return nil, agent.ErrDenied
		}
	}
	var imports []agentImport
	var subFailed int
	var err error
	if sub && method != "agent/rollback/apply" {
		imports, subFailed, err = s.prepareAgentImports(method, p)
		if err != nil {
			return nil, err
		}
	}
	if sub && method != "agent/rollback/apply" {
		s.agent.writes.Lock()
		defer s.agent.writes.Unlock()
	}
	var entries []model.RuleSetEntry
	var backups []engine.RuleSetFileBackup
	var rulesetFailed int
	var rulesetUpdated int
	pending, updates := restore.Files, restore.Entries
	if ruleset {
		// P2-02: Normalize rule-set tag case once at entry so GeoSite-Apple@CN works consistently.
		if strings.TrimSpace(p.Tag) != "" {
			if norm, normErr := engine.ValidateRuleSetTag(p.Tag); normErr == nil {
				p.Tag = norm
			}
		}
		// P2-01: Fetch remote rule-sets OUTSIDE lockRuleSetWriter() so 90s network I/O
		// never starves cross-process `.publish.lock` handoffs (3s timeout in NewServer).
		var customBefore []model.RuleSetEntry
		var targets []model.RuleSetEntry
		var succeededTargets []model.RuleSetEntry
		adding, deleting := method == "agent/ruleset/add", method == "agent/ruleset/delete"
		if adding {
			entry, err := newRemoteEntry(p)
			if err != nil {
				return nil, err
			}
			targets = append(targets, entry)
			if dry {
				updates = append(updates, entry)
			}
		}
		if method != "agent/rollback/apply" && !dry && !deleting {
			customBefore = s.store.CustomRuleSets()
			if !adding {
				for _, rs := range s.rules.PreviewEntries(customBefore) {
					if method == "agent/ruleset/updateAll" || rs.Tag == p.Tag {
						targets = append(targets, rs)
					}
				}
			}
			if len(targets) == 0 {
				return nil, agent.ErrInvalid
			}
			st := s.store.Settings()
			proxyPort := 0
			if s.engine.IsRunning() && !strings.EqualFold(st.OutboundMode, "DIRECT") {
				proxyPort = st.MixedPort
			}
			allowPartial := method == "agent/ruleset/updateAll"
			var firstErr error
			ctx, cancel := context.WithTimeout(context.Background(), 65*time.Second)
			defer cancel()
			for _, rs := range targets {
				if !s.agentActive(ep) {
					return nil, agent.ErrDenied
				}
				if ctx.Err() != nil {
					if allowPartial {
						rulesetFailed++
						if firstErr == nil {
							firstErr = ctx.Err()
						}
						continue
					}
					return nil, ctx.Err()
				}
				entryCtx, entryCancel := context.WithTimeout(ctx, 25*time.Second)
				updated, file, err := s.rules.FetchEntry(entryCtx, rs, st.RuleSetSource, proxyPort)
				entryCancel()
				if !s.agentActive(ep) {
					return nil, agent.ErrDenied
				}
				if err != nil {
					if allowPartial {
						rulesetFailed++
						if firstErr == nil {
							firstErr = err
						}
						continue
					}
					return nil, err
				}
				succeededTargets = append(succeededTargets, rs)
				pending = append(pending, file)
				if !engine.IsBundledRuleSetTag(rs.Tag) {
					updates = append(updates, updated)
				}
			}
			if len(succeededTargets) == 0 {
				if firstErr != nil {
					return nil, firstErr
				}
				return nil, agent.ErrConfig
			}
			rulesetUpdated = len(succeededTargets)
		}

		if method != "agent/rollback/apply" {
			s.agent.writes.Lock()
			defer s.agent.writes.Unlock()
		}
		if dry {
			s.rulesMu.Lock()
			defer s.rulesMu.Unlock()
		} else {
			release, err := s.lockRuleSetWriter()
			if err != nil {
				return nil, err
			}
			defer release()
		}
		custom := s.store.CustomRuleSets()
		if method == "agent/rollback/apply" {
			for _, file := range pending {
				backups = append(backups, s.rules.BackupLocalFiles(file.Tag))
			}
		} else if adding || deleting {
			exists := slices.ContainsFunc(custom, func(rs model.RuleSetEntry) bool { return rs.Tag == p.Tag })
			tag, e := engine.ValidateRuleSetTag(p.Tag)
			if e != nil || engine.IsBundledRuleSetTag(tag) || exists != deleting {
				return nil, agent.ErrInvalid
			}
			p.Tag = tag
			backups = append(backups, s.rules.BackupLocalFiles(p.Tag))
			if deleting && !dry {
				pending = append(pending, engine.RuleSetFileBackup{Tag: p.Tag, SrsAbsent: true, JsonAbsent: true})
			}
		} else if dry {
			for _, rs := range s.rules.PreviewEntries(custom) {
				if method == "agent/ruleset/updateAll" || rs.Tag == p.Tag {
					backups = append(backups, s.rules.BackupLocalFiles(rs.Tag))
				}
			}
		} else {
			for _, rs := range succeededTargets {
				if !engine.IsBundledRuleSetTag(rs.Tag) && !slices.ContainsFunc(custom, func(e model.RuleSetEntry) bool {
					return e.Tag == rs.Tag && e.URL == rs.URL && e.Format == rs.Format && e.SourceType == rs.SourceType
				}) {
					return nil, agent.ErrInvalid
				}
				backups = append(backups, s.rules.BackupLocalFiles(rs.Tag))
			}
		}
		if len(backups) == 0 {
			return nil, agent.ErrInvalid
		}
		for _, b := range backups {
			if err := b.Err(); err != nil {
				return nil, err
			}
			for _, entry := range custom {
				if entry.Tag == b.Tag {
					entries = append(entries, entry)
				}
			}
		}
	}
	var ids []int64
	if method == "agent/nodes/test" {
		for _, node := range agent.RedactNodes(s.stateSnapshot(), p.Group, "") {
			id := node["id"].(int64)
			if p.ID == "" || p.ID == formatID(id) {
				ids = append(ids, id)
			}
		}
		if len(ids) == 0 {
			return nil, agent.ErrInvalid
		}
	}
	if method == "agent/diag/closeConnection" && p.ID == "" || method == "agent/policy/test" && p.Group == "" {
		return nil, agent.ErrInvalid
	}
	reload := !runtimeOnly || method == "agent/core/reload"
	var hot *agentSelection
	var trafficRemap map[int64]int64
	if (sub || graph) && !dry {
		trafficRemap = make(map[int64]int64)
	}
	var saved bool
	var filesApplied bool
	var restoreFiles func() error
	if len(pending) > 0 {
		restoreFiles = func() error {
			if !filesApplied {
				return nil
			}
			var err error
			for _, b := range backups {
				err = errors.Join(err, s.rules.RestoreLocalFiles(b))
			}
			filesApplied = err != nil
			return err
		}
	}
	defer func() {
		if saved && !filesApplied {
			history.Remove(action.ID)
		}
	}()
	// Re-run the same mutation on a fresh view after a concurrent GUI commit.
	result := map[string]any{"success": true, "dryRun": dry, "valid": true, "warnings": []string{}, "diffSummary": p.summary(action), "wouldReload": reload && s.engine.IsRunning(), "requiresReload": reload && s.engine.IsRunning(), "canUndo": false}
	mutate := func(view *store.Store) (bool, error) {
		hot = nil
		if !s.agentActive(ep) {
			return false, agent.ErrDenied
		}
		var backup store.AgentBackup
		var oldOverride *string
		if method == "agent/override/set" || restore.Override != nil {
			raw := view.Settings().OverrideJson
			oldOverride = &raw
		}
		if !dry && !ruleset && oldOverride == nil {
			var err error
			backup, err = view.AgentBackup(snapshotField, sub || graph)
			if err != nil {
				return false, err
			}
		}
		if graph && scope == "control" && backup.Subscriptions != nil {
			backup.Subscriptions.CustomRuleSets = nil
			for i, g := range backup.Subscriptions.Groups {
				backup.Subscriptions.Groups[i] = model.ProxyGroup{ID: g.ID, FinalOutbound: g.FinalOutbound, RoutingProfileID: g.RoutingProfileID}
			}
		}
		switch {
		case method == "agent/rollback/apply":
			if !ruleset && restore.Override == nil {
				if restore.Graph && restore.Action.Scope == "control" {
					// Control may restore routing links, but never replace subscription sources.
					data := restore.Backup.Subscriptions
					if data == nil || len(data.Groups) != len(view.Groups()) {
						return false, agent.ErrInvalid
					}
					for i, g := range data.Groups {
						current, ok := view.GetGroup(g.ID)
						if !ok {
							return false, agent.ErrInvalid
						}
						current.FinalOutbound, current.RoutingProfileID = g.FinalOutbound, g.RoutingProfileID
						data.Groups[i] = current
					}
				}
				if err := view.RestoreAgentBackup(restore.Backup, snapshotField); err != nil {
					return false, agent.ErrConfig
				}
			}
			if restore.Override != nil {
				var prior, live override.Config
				_ = json.Unmarshal([]byte(*restore.Override), &prior)
				_ = json.Unmarshal([]byte(*oldOverride), &live)
				if scope != "admin" && prior.JsonMergePatch != live.JsonMergePatch {
					return false, agent.ErrDenied
				}
				if _, err := view.UpdateSettings(func(st *model.AppSettings) { st.OverrideJson = *restore.Override }); err != nil {
					return false, err
				}
			}
			for _, file := range restore.Files {
				if !engine.IsBundledRuleSetTag(file.Tag) && !slices.ContainsFunc(restore.Entries, func(e model.RuleSetEntry) bool { return e.Tag == file.Tag }) {
					if err := removeAgentEntry(view, file.Tag); err != nil {
						return false, err
					}
				}
			}
		case method == "agent/ruleset/delete":
			if err := removeAgentEntry(view, p.Tag); err != nil {
				return false, err
			}
		case method == "agent/override/set":
			if err := setAgentOverride(view, p, scope); err != nil {
				return false, err
			}
		case graph:
			if err := s.mutateGraph(view, method, p, result); err != nil {
				return false, err
			}
		case sub:
			if method == "agent/subscription/refreshAll" {
				updated, failed, err := s.applyAgentBatch(view, imports)
				if err != nil {
					return false, err
				}
				result["updated"], result["failed"] = updated, subFailed+failed
			} else if err := s.applyAgentImports(view, imports); err != nil {
				return false, err
			}
			if method == "agent/subscription/importText" || method == "agent/subscription/add" {
				item := imports[0]
				count := len(item.nodes)
				if item.bundle != nil {
					count = len(groupProfilesFrom(view, item.appliedGroupID))
				}
				result["id"] = item.appliedGroupID
				result["groupId"] = item.appliedGroupID
				result["updated"] = count
				result["failed"] = 0
			}
		case ruleset && method == "agent/ruleset/updateAll" && !dry:
			result["updated"] = rulesetUpdated
			result["failed"] = rulesetFailed
		case !ruleset:
			if err := s.mutateAgent(view, method, p); err != nil {
				return false, err
			}
		}
		if failed, _ := result["failed"].(int); failed > 0 {
			result["partial"] = true
			result["warnings"] = []string{"Some items could not be refreshed. Their previous data was retained."}
		}
		for _, entry := range updates {
			if _, err := view.SaveCustomRuleSet(entry); err != nil {
				return false, err
			}
		}
		if oldOverride != nil {
			var warnings []string
			if s.checkOverride(view, &warnings, restore.Override != nil) != nil {
				return false, agent.ErrConfig
			}
			result["warnings"] = warnings
		}
		allowEmpty := method == "agent/rollback/apply" || ruleset || graph
		// A pending file may be the missing dependency. Check the candidate
		// against the staged files below before committing the store.
		if len(pending) == 0 || dry {
			if err := s.agentCheck(view, allowEmpty); err != nil {
				return false, err
			}
		}
		if !s.manageSysProxyInCore() {
			// The real commit already holds opMu.
			if dry {
				s.opMu.Lock()
			}
			err := s.checkAgentDesktopLocked(method, view)
			if dry {
				s.opMu.Unlock()
			}
			if err != nil {
				return false, err
			}
		}
		if s.engine.IsRunning() {
			hot = s.agentHotSelection(view, method, p)
			if remote && hot == nil && !dry && len(pending) == 0 {
				if _, _, _, err := s.buildAndCheckStagedRuntimeLocked(action.Summary, view); err != nil {
					return false, agent.ErrConfig
				}
			}
		}
		if dry {
			return false, nil
		}
		if !s.agentActive(ep) {
			return false, agent.ErrDenied
		}
		if trafficRemap != nil {
			remapAgentTraffic(trafficRemap, backup.Subscriptions.Profiles, view.Profiles())
		}
		if err := history.Save(action.ID, agentSnapshot{Override: oldOverride, Graph: graph, Action: action, Backup: backup, Files: backups, Entries: entries}); err != nil {
			return false, err
		}
		saved = true
		if len(pending) > 0 && !filesApplied {
			filesApplied = true
			for _, file := range pending {
				if !s.agentActive(ep) {
					return false, agent.ErrDenied
				}
				if err := s.rules.RestoreLocalFiles(file); err != nil {
					return false, err
				}
			}
			if err := s.agentCheck(view, allowEmpty); err != nil {
				return false, err
			}
			if remote && s.engine.IsRunning() && hot == nil {
				if _, _, _, err := s.buildAndCheckStagedRuntimeLocked(action.Summary, view); err != nil {
					return false, agent.ErrConfig
				}
			}
		}
		// Remote writes publish the validated store first. The live core
		// changes only after its HTTP response has left this instance.
		// Hot policy/node selections switch in-place without restarting the core.
		return reload && !remote && hot == nil, nil
	}
	if runtimeOnly {
		// Live operations have an audit receipt but no configuration to restore.
		err = s.runAgentOperation(ep, method, p, ids, result, dry)
		if err != nil {
			return nil, err
		}
		if dry {
			return result, nil
		}
	} else if dry {
		view, _ := s.store.PrepareSubscription()
		if _, err = mutate(view); err != nil {
			return nil, err
		}
		if hot != nil {
			result["wouldReload"] = false
			result["requiresReload"] = false
		}
		if ruleset && method != "agent/rollback/apply" && method != "agent/ruleset/delete" {
			result["warnings"] = []string{"Remote rule-set contents are validated on download."}
		}
		return result, nil
	} else {
		s.opMu.Lock()
		err = s.commitStagedLocked(action.Summary, mutate, stagedOptions{endpoint: ep, trafficRemap: trafficRemap, restoreFiles: restoreFiles})
		committed := err == nil
		if committed {
			// Store mutation is already durable on disk; never let deferred cleanup delete its undo snapshot.
			saved = false
		}
		if err == nil && s.state == model.StateRunning {
			if hot != nil {
				if s.engine.SelectOutbound(hot.group, hot.target) == nil {
					if hot.profileID > 0 {
						s.activeProfileID, s.activeProfile = hot.profileID, hot.name
					}
					result["wouldReload"] = false
					result["requiresReload"] = false
				} else if remote {
					s.deferRemoteOperationLocked(ep, "", result)
				} else if reload {
					err = s.reloadCoreIfRunningLocked()
				}
			} else if remote && reload {
				s.deferRemoteOperationLocked(ep, "", result)
			}
		}
		if err != nil && !committed && restoreFiles != nil {
			err = errors.Join(err, restoreFiles())
		}
		s.opMu.Unlock()
		if err != nil && committed {
			s.broadcast("event/stateSync", s.stateSnapshot())
		}
	}
	if err != nil {
		return nil, err
	}
	saved = false
	if action.CanUndo {
		result["snapshotId"] = action.SnapshotID
	}
	result["canUndo"] = action.CanUndo
	if method == "agent/policy/test" || method == "agent/nodes/test" {
		s.agent.writes.Lock()
		defer s.agent.writes.Unlock()
	}
	if err := history.Record(action); err != nil {
		result["warnings"] = []string{"Change applied but audit recording failed."}
	}
	if action.CanUndo {
		history.Prune(s.store.Settings().AgentControl.MaxSnapshots)
	}
	s.broadcast("event/stateSync", s.stateSnapshot())
	if s.store.Settings().AgentControl.NotifyGuiOnWrite {
		s.broadcast("agent/action", action)
	}
	return result, nil
}

var errAgentCoreStopped = errors.New("operation requires a running core")
var errAgentNeedsDesktop = errors.New("open the desktop to change the system proxy")

// In service mode the desktop owns the user-session proxy. Do not leave it
// pointing at a stopped listener or report a proxy change nobody can apply.
func (s *Server) checkAgentDesktopLocked(method string, next *store.Store) error {
	st := next.Settings()
	switch method {
	case "agent/core/stop":
		if !s.activeSysProxy {
			return nil
		}
	case "agent/core/start":
		if s.state == model.StateRunning || !st.SystemProxyEnabled {
			return nil
		}
	default:
		if s.state != model.StateRunning || (!s.activeSysProxy && !st.SystemProxyEnabled) || s.canPreserveSysProxyOnReloadLocked(next, st) {
			return nil
		}
	}
	s.clientsMu.RLock()
	defer s.clientsMu.RUnlock()
	for c := range s.clients {
		if c.authed && !c.isAgent && !c.muted.Load() && !c.stalled.Load() {
			return nil
		}
	}
	return errAgentNeedsDesktop
}

func probeableGroup(groups []model.OutboundGroupSnapshot, tag string) bool {
	return len(probeGroupLeaves(groups, tag)) > 0
}

func probeGroupLeaves(groups []model.OutboundGroupSnapshot, tag string) []string {
	var leaves []string
	byTag := make(map[string][]string, len(groups))
	for _, g := range groups {
		byTag[g.Tag] = g.All
	}
	if _, ok := byTag[tag]; !ok {
		return nil
	}
	seen := map[string]bool{}
	todo := []string{tag}
	for len(todo) > 0 {
		t := todo[len(todo)-1]
		todo = todo[:len(todo)-1]
		if seen[t] {
			continue
		}
		seen[t] = true
		if children, ok := byTag[t]; ok {
			todo = append(todo, children...)
			continue
		}
		if t != "" && t != "direct" && t != "block" {
			leaves = append(leaves, t)
		}
	}
	return leaves
}

type agentProbe struct {
	key        [3]string
	generation uint64
	done       chan struct{}
	err        error
}

// Share network I/O only. Each caller validates its own permissions and
// records its own receipt. No configuration lock is held while waiting.
func (s *Server) probeOnce(key [3]string, run func() error) error {
	s.opMu.Lock()
	gen := s.runtimeGen
	s.opMu.Unlock()
	a := &s.agent
	a.probes.Lock()
	if current := a.probe; current != nil {
		a.probes.Unlock()
		if current.key != key || current.generation != gen {
			return errProbeBusy
		}
		select {
		case <-current.done:
			return current.err
		case <-s.stopCh:
			return errAgentCoreStopped
		}
	}
	current := &agentProbe{key: key, generation: gen, done: make(chan struct{}), err: errAgentCoreStopped}
	a.probe = current
	a.probes.Unlock()
	defer func() {
		a.probes.Lock()
		a.probe = nil
		close(current.done)
		a.probes.Unlock()
	}()
	current.err = run()
	s.opMu.Lock()
	if gen != s.runtimeGen {
		current.err = errAgentCoreStopped
	}
	s.opMu.Unlock()
	return current.err
}

var errProbeBusy = errors.New("latency test already running")

func (s *Server) runAgentOperation(ep *agentEndpoint, method string, p agentParams, ids []int64, result map[string]any, dry bool) error {
	if method == "agent/core/start" && !dry {
		return s.startCoreChecked(func() error {
			if !s.agentActive(ep) {
				return agent.ErrDenied
			}
			if !s.manageSysProxyInCore() {
				return s.checkAgentDesktopLocked(method, s.store)
			}
			return nil
		})
	}
	if strings.HasPrefix(method, "agent/core/") {
		s.opMu.Lock()
		defer s.opMu.Unlock()
		if !s.agentActive(ep) {
			return agent.ErrDenied
		}
		if method == "agent/core/start" || method == "agent/core/reload" {
			// The desktop may have committed a new configuration while this
			// operation waited for the previous runtime transition.
			view, _ := s.store.PrepareSubscription()
			var deferred []string
			if dry && method == "agent/core/start" && s.state != model.StateRunning {
				// Use the same dependencies as startCoreChecked, without downloading
				// files or starting a temporary proxy during a preview.
				_, pending := s.pendingBootstrapRuleSets(view, view.Settings())
				for _, entry := range pending {
					deferred = append(deferred, entry.Tag)
				}
			}
			if err := s.agentCheck(view, false, deferred...); err != nil {
				return err
			}
			if len(deferred) > 0 {
				result["warnings"] = []string{"Startup will try to download missing custom rule sets through the selected node and validate their contents."}
			}
		}
		if !s.manageSysProxyInCore() && method != "agent/core/resetNetwork" {
			if err := s.checkAgentDesktopLocked(method, s.store); err != nil {
				return err
			}
		}
	}
	if !s.agentActive(ep) {
		return agent.ErrDenied
	}
	if method == "agent/tailscale/exitNodeSet" {
		return s.agentExitNode(ep, p.ID, dry)
	}
	if method == "agent/policy/test" {
		if !s.engine.IsRunning() {
			return errAgentCoreStopped
		}
		if !probeableGroup(s.engine.OutboundGroups(), p.Group) {
			return agent.ErrInvalid
		}
	}
	if dry {
		return nil
	}
	if ep != nil && ep.remote != nil && (method == "agent/core/stop" || method == "agent/core/reload") {
		s.deferRemoteOperationLocked(ep, method, result)
		return nil
	}
	switch method {
	case "agent/core/stop":
		return s.stopCoreLocked()
	case "agent/core/reload":
		return s.reloadCoreIfRunningLocked()
	case "agent/core/resetNetwork":
		s.engine.ResetNetwork()
	case "agent/diag/closeAll":
		s.engine.CloseAllConnections()
	case "agent/diag/closeConnection":
		if p.ID == "all" {
			s.engine.CloseAllConnections()
		} else {
			result["closed"] = s.engine.CloseConnection(p.ID)
		}
	case "agent/nodes/test", "agent/policy/test":
		err := s.probeOnce([3]string{method, p.Group, p.ID}, func() error {
			if method == "agent/nodes/test" {
				_, err := s.runUrlTestBatch(ids)
				return err
			}
			raw, _ := json.Marshal(map[string]string{"groupTag": p.Group})
			_, err := s.dispatch("policy/testGroup", raw)
			return err
		})
		if err != nil {
			return err
		}
		if !s.agentActive(ep) {
			return agent.ErrDenied
		}
		snap := s.stateSnapshot()
		if method == "agent/nodes/test" {
			result["nodes"] = agentPage(nil, agent.RedactNodes(snap, p.Group, ""))
		} else {
			snap.RuntimeGroups = s.engine.OutboundGroups()
			result["groups"] = agentPage(nil, agent.RedactPolicy(snap))
		}
	default:
		return agent.ErrDenied
	}
	return nil
}
func agentPage(raw json.RawMessage, items []map[string]any) []map[string]any {
	var p struct{ Offset, Limit int }
	_ = json.Unmarshal(raw, &p)
	if p.Limit <= 0 || p.Limit > 200 {
		p.Limit = 50
	}
	start := min(len(items), max(p.Offset, 0))
	return items[start:min(len(items), start+p.Limit)]
}

func (s *Server) agentTrafficStats(raw json.RawMessage) (any, error) {
	var p struct {
		Period, Tab string
		Limit       int
	}
	if json.Unmarshal(raw, &p) != nil || p.Limit < 0 || p.Limit > 50 || !slices.Contains([]string{"day", "week", "month"}, p.Period) {
		return nil, agent.ErrInvalid
	}
	if p.Tab == "" {
		p.Tab = "summary"
	}
	if p.Limit == 0 {
		p.Limit = 50
	}
	v := s.traffic.Query(p.Period, time.Now())
	items := []map[string]any{}
	add := func(name string, up, down, du, dd int64) {
		items = append(items, map[string]any{"name": name, "proxyUp": up, "proxyDown": down, "directUp": du, "directDown": dd, "totalBytes": up + down + du + dd})
	}
	switch p.Tab {
	case "summary":
	case "apps":
		for _, a := range v.Apps {
			add(agentmcp.Label(a.Label), a.ProxyUp, a.ProxyDown, a.DirectUp, a.DirectDown)
		}
	case "domains":
		for _, a := range v.Domains {
			add(agentmcp.DomainLabel(a.Domain), a.ProxyUp, a.ProxyDown, a.DirectUp, a.DirectDown)
		}
	case "nodes":
		for id, n := range v.Nodes {
			items = append(items, map[string]any{"id": id, "txBytes": n.TxBytes, "rxBytes": n.RxBytes, "totalBytes": n.TxBytes + n.RxBytes})
		}
	default:
		return nil, agent.ErrInvalid
	}
	sort.Slice(items, func(i, j int) bool { return items[i]["totalBytes"].(int64) > items[j]["totalBytes"].(int64) })
	return map[string]any{"period": p.Period, "tab": p.Tab, "totalBytes": v.TotalBytes, "proxyUp": v.ProxyUp, "proxyDown": v.ProxyDown, "directUp": v.DirectUp, "directDown": v.DirectDown, "items": items[:min(len(items), p.Limit)]}, nil
}
