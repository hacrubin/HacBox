package rpc

import (
	"encoding/json"
	"net/url"
	"slices"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

func graphChange(method string) bool {
	switch method {
	case "agent/groups/create", "agent/groups/delete", "agent/nodes/delete", "agent/nodes/deduplicate",
		"agent/nodes/removeFailed", "agent/nodes/chainSave", "agent/nodes/detourSet",
		"agent/policy/save", "agent/policy/delete", "agent/routing/profileCreate",
		"agent/routing/profileDelete", "agent/routing/profileBind":
		return true
	}
	return false
}

func activeOverride(st model.AppSettings) override.Config {
	var c override.Config
	if st.PolicyGroupsEnabled && json.Unmarshal([]byte(st.OverrideJson), &c) == nil && c.Enabled {
		return c
	}
	return override.Config{}
}

func checkRemoval(view *store.Store, removed map[int64]bool, tag string) error {
	c := activeOverride(view.Settings())
	used := func(ref string) bool {
		if tag != "" && ref == "pg:"+tag {
			return true
		}
		id, _ := strconv.ParseInt(strings.TrimPrefix(ref, "node:"), 10, 64)
		return strings.HasPrefix(ref, "node:") && removed[id]
	}
	if slices.ContainsFunc(c.RuleNodeRefs(), used) {
		return agent.ErrConfig
	}
	for _, g := range c.AppendNodeGroups {
		if tag != "" && g.TargetGroupTag == tag || slices.ContainsFunc(g.MemberRefs, used) {
			return agent.ErrConfig
		}
	}
	for _, n := range view.Profiles() {
		if !removed[n.ID] && (used(n.Config.DetourRef) || slices.ContainsFunc(n.Config.ChainHops, used)) {
			return agent.ErrConfig
		}
	}
	if tag != "" {
		for _, g := range view.PolicyGroups() {
			if slices.ContainsFunc(g.MemberRefs, used) {
				return agent.ErrConfig
			}
		}
		for _, g := range view.Groups() {
			if used(g.FinalOutbound) {
				return agent.ErrConfig
			}
		}
		for _, r := range view.Rules() {
			if used(r.Outbound) {
				return agent.ErrConfig
			}
		}
		if c.ReferencesPolicyGroup(tag) {
			return agent.ErrConfig
		}
	}
	return nil
}

func (s *Server) mutateGraph(view *store.Store, method string, p agentParams, out map[string]any) error {
	id, err := strconv.ParseInt(p.ID, 10, 64)
	if p.ID != "" && (err != nil || id <= 0 || formatID(id) != p.ID) {
		return agent.ErrInvalid
	}
	g, found := view.GetGroup(p.GroupID)
	st := view.Settings()
	if !st.PolicyGroupsEnabled {
		st.OverrideJson = ""
	}
	switch method {
	case "agent/groups/create":
		if strings.TrimSpace(p.Name) == "" {
			return agent.ErrInvalid
		}
		created, err := view.CreateGroup(model.ProxyGroup{Name: p.Name, Type: model.GroupManual})
		out["id"] = created.ID
		return err
	case "agent/groups/delete", "agent/nodes/delete", "agent/nodes/removeFailed", "agent/nodes/deduplicate":
		if method != "agent/nodes/delete" && !found {
			return agent.ErrInvalid
		}
		if method == "agent/nodes/deduplicate" {
			n, _, _, err := view.DeduplicateProfiles(p.GroupID)
			out["removed"] = n
			return err
		}
		removed := map[int64]bool{}
		for _, n := range view.Profiles() {
			if method == "agent/nodes/delete" && n.ID == id || method != "agent/nodes/delete" && n.GroupID == g.ID && (method == "agent/groups/delete" || n.LatencyMs == 0) {
				removed[n.ID] = true
			}
		}
		if method == "agent/nodes/removeFailed" && s.retesting(removed) {
			return errProbeBusy
		}
		if err := checkRemoval(view, removed, ""); err != nil {
			return err
		}
		out["removed"] = len(removed)
		if method == "agent/groups/delete" {
			return view.DeleteGroup(g.ID)
		}
		if method == "agent/nodes/delete" {
			if len(removed) == 0 {
				return agent.ErrInvalid
			}
			return view.DeleteProfile(id)
		}
		_, err := view.DeleteTimedOutProfiles(g.ID)
		return err
	case "agent/nodes/chainSave", "agent/nodes/detourSet":
		n, ok := view.GetProfile(id)
		if id > 0 && !ok {
			return agent.ErrInvalid
		}
		if method == "agent/nodes/chainSave" {
			if !found || slices.Contains(p.Hops, "") || len(p.Hops) < 2 || strings.TrimSpace(p.Name) == "" || ok && n.Protocol != model.ProtocolChain {
				return agent.ErrInvalid
			}
			n.Name, n.GroupID, n.Protocol = p.Name, g.ID, model.ProtocolChain
			n.Config.Protocol, n.Config.ChainHops = model.ProtocolChain, p.Hops
		} else {
			if !ok || p.Detour == nil || n.Protocol == model.ProtocolChain {
				return agent.ErrInvalid
			}
			n.Config.DetourRef = *p.Detour
		}
		for _, ref := range append(slices.Clone(n.Config.ChainHops), n.Config.DetourRef) {
			if ref != "" && (!strings.HasPrefix(ref, "node:") && !strings.HasPrefix(ref, "pg:") || !validAgentOutbound(view, ref)) {
				return agent.ErrInvalid
			}
		}
		n, err := view.SaveProfile(n)
		if err != nil {
			return agent.ErrConfig
		}
		groups, _ := view.EffectivePolicyGroupsForSub(n.GroupID)
		_, err = topology.CompileForUrlTest(topology.CompileRequest{ActiveProfileID: n.ID, ActiveGroupID: n.GroupID, Profiles: config.TopologyProfiles(view.Profiles()), PolicyGroups: config.TopologyPolicyGroups(groups), AllPolicyGroups: config.TopologyPolicyGroups(view.AllEffectivePolicyGroups()), PolicyGroupsEnabled: st.PolicyGroupsEnabled, OutboundMode: "RULE"}, n.ID, "probe")
		if err != nil {
			return agent.ErrConfig
		}
		out["id"] = n.ID
		return nil
	case "agent/policy/save", "agent/policy/delete":
		groups := view.PolicyGroups()
		pg := model.PolicyGroup{Type: "selector", OrderIndex: len(groups)}
		if id > 0 {
			i := slices.IndexFunc(groups, func(a model.PolicyGroup) bool { return a.ID == id })
			if i < 0 {
				return agent.ErrInvalid
			}
			pg = groups[i]
		}
		if method == "agent/policy/delete" {
			if id == 0 || pg.OriginGroupId != 0 {
				return agent.ErrInvalid
			}
			if err := checkRemoval(view, nil, pg.Tag); err != nil {
				return err
			}
			return view.DeletePolicyGroup(id)
		}
		if p.OriginGroupID != nil {
			pg.OriginGroupId = *p.OriginGroupID
		}
		if pg.OriginGroupId != 0 {
			origin, ok := view.GetGroup(pg.OriginGroupId)
			if !ok || origin.ImportMode != "FULL_CONFIG" {
				return agent.ErrInvalid
			}
		}
		if pg.Tag != strings.TrimSpace(p.Tag) && activeOverride(st).ReferencesPolicyGroup(pg.Tag) {
			return agent.ErrConfig
		}
		pg.Tag = strings.TrimSpace(p.Tag)
		if p.Type != "" {
			pg.Type = p.Type
		}
		if pg.Type != "selector" && pg.Type != "urltest" && pg.Type != "fallback" {
			return agent.ErrInvalid
		}
		if p.IncludeAllNodes != nil {
			pg.IncludeAllNodes = *p.IncludeAllNodes
		}
		if p.SourceGroupIds != nil {
			pg.SourceGroupIds = p.SourceGroupIds
		}
		if p.MemberRefs != nil {
			pg.MemberRefs = p.MemberRefs
		}
		if p.Hidden != nil {
			pg.Hidden = *p.Hidden
		}
		if p.IncludeRegex != nil {
			pg.IncludeRegex = *p.IncludeRegex
		}
		if p.ExcludeRegex != nil {
			pg.ExcludeRegex = *p.ExcludeRegex
		}
		if p.URLTestIntervalSec > 0 {
			pg.IntervalSec = p.URLTestIntervalSec
		}
		pg.MemberRefs = topology.CanonicalPolicyMembers(pg.MemberRefs)
		if !pg.IncludeAllNodes && len(pg.SourceGroupIds) == 0 && len(pg.MemberRefs) == 0 {
			return agent.ErrInvalid
		}
		for _, gid := range pg.SourceGroupIds {
			if _, ok := view.GetGroup(gid); !ok && gid != -1 {
				return agent.ErrInvalid
			}
		}
		for _, ref := range pg.MemberRefs {
			if strings.EqualFold(ref, "proxy") {
				return agent.ErrInvalid
			}
			if ref == "pg:"+pg.Tag || !validAgentOutbound(view, ref) {
				return agent.ErrConfig
			}
		}
		pg, err := view.SavePolicyGroup(pg)
		if err != nil {
			return agent.ErrConfig
		}
		scoped, _ := view.EffectivePolicyGroupsForSub(pg.OriginGroupId)
		if _, err = config.CompilePolicyGroupTopology(st.SelectedProfileId, pg.OriginGroupId, view.Profiles(), scoped, view.AllEffectivePolicyGroups(), st); err != nil {
			return agent.ErrConfig
		}
		out["id"] = pg.ID
		return nil
	case "agent/routing/profileCreate":
		if strings.TrimSpace(p.Name) == "" || p.DefaultOutbound != "" && p.DefaultOutbound != "proxy" && p.DefaultOutbound != "direct" {
			return agent.ErrInvalid
		}
		rp, err := view.SaveRoutingProfile(model.RoutingProfile{Name: p.Name, DefaultOutbound: p.DefaultOutbound}, false)
		out["id"] = rp.ID
		return err
	case "agent/routing/profileDelete", "agent/routing/profileBind":
		var rp model.RoutingProfile
		if p.Profile != "" || method == "agent/routing/profileDelete" {
			rp, err = agent.ResolveRoutingProfile(view.RoutingProfiles(), p.Profile)
			if err != nil || rp.OriginGroupId != 0 {
				return agent.ErrInvalid
			}
		}
		if method == "agent/routing/profileDelete" {
			if rp.ID == model.DefaultRoutingProfileID {
				return agent.ErrInvalid
			}
			return view.DeleteRoutingProfile(rp.ID)
		}
		if !found || g.Type != model.GroupSubscription {
			return agent.ErrInvalid
		}
		g.RoutingProfileID = rp.ID
		_, err = view.UpdateGroup(g)
		return err
	}
	return agent.ErrInvalid
}

func (s *Server) checkOverride(view *store.Store, warnings *[]string, restoring bool) error {
	st := view.Settings()
	st.OutboundMode = "RULE"
	st.PolicyGroupsEnabled = true
	if checkRawOverrideAgainstController(st.OverrideJson, st.ExternalController) != nil {
		return agent.ErrConfig
	}
	// A rollback can restore an inactive override after the last node was removed.
	// Validate only this disposable candidate in DIRECT, as in agentCheck.
	if restoring && !s.engine.IsRunning() && !activeOverride(st).Enabled && len(view.Profiles()) == 0 {
		st.OutboundMode = "DIRECT"
	}
	built, ok, err := s.previewBuilder().buildCandidate(view, st, st.OverrideJson)
	if err != nil || !ok || built == nil || s.engine.CheckConfigWithController(built.ConfigJSON, st.ExternalController) != nil {
		return agent.ErrConfig
	}
	*warnings = agentmcp.OverrideWarnings(built.Warnings)
	var root map[string]any
	if json.Unmarshal([]byte(built.ConfigJSON), &root) != nil || len(override.InjectionWarnings(root, activeOverride(st).AppendNodeGroups)) > 0 {
		return agent.ErrConfig
	}
	tags := override.ExtractReferencedRuleSetTags(st.OverrideJson)
	if len(s.rules.PreviewPaths(tags)) < len(tags) {
		return agent.ErrConfig
	}
	return nil
}

func newRemoteEntry(p agentParams) (model.RuleSetEntry, error) {
	u, e := url.Parse(p.URL)
	tag, err := engine.ValidateRuleSetTag(p.Tag)
	if err != nil || engine.IsBundledRuleSetTag(tag) || strings.TrimSpace(p.Name) == "" || p.Format != "binary" && p.Format != "source" || e != nil || u.Hostname() == "" || u.Scheme != "https" && u.Scheme != "http" {
		return model.RuleSetEntry{}, agent.ErrInvalid
	}
	return model.RuleSetEntry{Tag: tag, Name: p.Name, URL: p.URL, Format: p.Format, SourceType: "REMOTE_URL"}, nil
}

func removeAgentEntry(view *store.Store, tag string) error {
	for _, r := range view.Rules() {
		if !r.Enabled {
			continue
		}
		if slices.ContainsFunc(config.SplitTokens(r.RuleSets), func(t string) bool { return strings.EqualFold(t, tag) }) {
			return agent.ErrConfig
		}
	}
	st := view.Settings()
	if st.PolicyGroupsEnabled && slices.Contains(override.ExtractReferencedRuleSetTags(st.OverrideJson), tag) {
		return agent.ErrConfig
	}
	return view.DeleteCustomRuleSet(tag)
}

func setAgentOverride(view *store.Store, p agentParams, scope string) error {
	raw, err := agentmcp.PatchOverride(view.Settings().OverrideJson, p.raw, scope == "admin")
	if err != nil {
		return err
	}
	_, err = view.UpdateSettings(func(st *model.AppSettings) { st.OverrideJson = raw })
	return err
}
