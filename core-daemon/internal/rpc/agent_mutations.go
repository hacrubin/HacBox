package rpc

import (
	"net/netip"
	"path/filepath"
	"slices"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-daemon/internal/winbridge"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

func formatID(id int64) string { return strconv.FormatInt(id, 10) }

func (s *Server) mutateAgent(view *store.Store, method string, p agentParams) error {
	st := view.Settings()
	groupID := s.activeRoutingGroupIDFromStore(view, st)
	switch method {
	case "agent/smart/select":
		return selectSmartGroup(view, st, p.GroupID)
	case "agent/smart/set":
		return patchAgentSmart(view, st, p)
	case "agent/settings/update":
		next, err := agent.PatchSettings(st, p.Settings)
		if err != nil {
			return err
		}
		st = next
		if st.PolicyGroupsEnabled {
			st.SmartMode.Active, st.SmartMode.ActiveGroupID = false, 0
		}
	case "agent/mode/set":
		mode := strings.ToUpper(p.Mode)
		if mode != "RULE" && mode != "DIRECT" && mode != "GLOBAL" {
			return agent.ErrConfig
		}
		st.OutboundMode = mode
	case "agent/nodes/select":
		var target model.ProxyProfile
		if id, err := strconv.ParseInt(p.ID, 10, 64); err == nil && id > 0 && formatID(id) == p.ID {
			target, _ = view.GetProfile(id)
		}
		if target.ID == 0 && p.ID != "" {
			for _, node := range view.Profiles() {
				if !strings.EqualFold(node.Name, p.ID) || !agent.VisibleLabel(node.Name) {
					continue
				}
				if target.ID > 0 {
					return agent.ErrAmbiguous
				}
				target = node
			}
		}
		if target.ID < 1 {
			return agent.ErrInvalid
		}
		if err := view.SelectProfileAndPolicySelection(target.ID, target.GroupID, "", "", 0); err != nil {
			return err
		}
		return syncPrimarySelectorToNode(view, target, true)
	case "agent/policy/select":
		groups, full := view.EffectivePolicyGroupsForSub(groupID)
		_, types, members, err := config.CompilePolicyGroupSnapshot(st.SelectedProfileId, groupID, view.Profiles(), groups, view.AllEffectivePolicyGroups(), st)
		if err != nil || !strings.EqualFold(types[p.Group], topology.GroupTypeSelector) {
			return agent.ErrInvalid
		}
		target := agentTarget(p.Target)
		if !slices.Contains(members[p.Group], target) {
			return agent.ErrInvalid
		}
		ref := target
		if id, ok := topology.ParseProfileIDFromTag(target); ok {
			ref = "node:" + formatID(id)
		} else if target != "block" && target != "direct" {
			ref = "pg:" + target
		}
		var origin int64
		if full {
			origin = groupID
		}
		return view.UpdatePolicyGroupSelectionForOrigin(p.Group, ref, origin)
	case "agent/routing/profileSelect":
		id := p.Profile
		if id == "" {
			id = p.ID
		}
		rp, err := agent.ResolveRoutingProfile(view.RoutingProfiles(), id)
		if err != nil {
			return err
		}
		_, err = view.UpdateSettings(func(st *model.AppSettings) { st.ActiveRoutingProfileID = rp.ID })
		return err
	case "agent/routing/ruleToggle", "agent/routing/ruleDelete":
		for _, r := range view.Rules() {
			if formatID(r.ID) != p.ID {
				continue
			}
			if method == "agent/routing/ruleDelete" {
				return view.DeleteRule(r.ID)
			}
			if p.Enabled == nil {
				return agent.ErrInvalid
			}
			r.Enabled = *p.Enabled
			_, err := view.SaveRule(r)
			return err
		}
		return agent.ErrInvalid
	case "agent/routing/ruleMove":
		if p.Position == nil || *p.Position < 0 {
			return agent.ErrInvalid
		}
		group, _ := view.GetGroup(groupID)
		scoped, _ := store.ResolveRouting(group, view.Rules(), view.RoutingProfiles(), st.PolicyGroupsEnabled, st.ActiveRoutingProfileID)
		currentIdx := slices.IndexFunc(scoped, func(r model.RoutingRule) bool {
			return formatID(r.ID) == p.ID
		})
		if currentIdx < 0 || *p.Position >= len(scoped) {
			return agent.ErrInvalid
		}
		reordered := slices.Clone(scoped)
		moved := reordered[currentIdx]
		reordered = slices.Delete(reordered, currentIdx, currentIdx+1)
		reordered = slices.Insert(reordered, *p.Position, moved)
		for idx, r := range reordered {
			r.OrderIndex = idx
			if _, err := view.SaveRule(r); err != nil {
				return err
			}
		}
		return nil
	case "agent/routing/ruleEdit", "agent/routing/ruleSave", "agent/routing/dryRun":
		if method == "agent/routing/dryRun" && p.MatchType == "" && p.Value == "" {
			return nil
		}
		group, _ := view.GetGroup(groupID)
		_, profile := store.ResolveRouting(group, view.Rules(), view.RoutingProfiles(), st.PolicyGroupsEnabled, st.ActiveRoutingProfileID)
		r := model.RoutingRule{Name: p.Name, Enabled: true, ProfileID: profile.ID, OriginGroupId: profile.OriginGroupId, Outbound: p.Outbound, UserManaged: true}
		if method == "agent/routing/ruleEdit" {
			scoped, _ := store.ResolveRouting(group, view.Rules(), view.RoutingProfiles(), st.PolicyGroupsEnabled, st.ActiveRoutingProfileID)
			idx := slices.IndexFunc(scoped, func(old model.RoutingRule) bool { return formatID(old.ID) == p.ID })
			if idx < 0 {
				return agent.ErrInvalid
			}
			old := scoped[idx]
			if p.Name != "" {
				old.Name = p.Name
			}
			if p.Outbound != "" {
				if !validAgentOutbound(view, p.Outbound) {
					return agent.ErrConfig
				}
				old.Outbound = p.Outbound
			}
			if p.Enabled != nil {
				old.Enabled = *p.Enabled
			}
			old.UserManaged = true
			if p.MatchType == "" && p.Value == "" {
				_, err := view.SaveRule(old)
				return err
			}
			p.Outbound = old.Outbound
			r.ID, r.OrderIndex, r.Name, r.Outbound, r.Enabled = old.ID, old.OrderIndex, old.Name, old.Outbound, old.Enabled
			r.ProfileID, r.OriginGroupId = old.ProfileID, old.OriginGroupId
		}
		if !validAgentOutbound(view, p.Outbound) {
			return agent.ErrConfig
		}
		v := strings.TrimSpace(p.Value)
		if v == "" || strings.ContainsAny(v, "\r\n\x00") {
			return agent.ErrInvalid
		}
		if r.Name == "" {
			r.Name = p.MatchType + " " + v
		}
		switch p.MatchType {
		case "domain":
			r.Domains = v
		case "domain-suffix":
			r.DomainSuffixes = v
		case "domain-keyword":
			r.DomainKeywords = v
		case "cidr":
			if _, err := netip.ParsePrefix(v); err != nil {
				return agent.ErrConfig
			}
			r.IpCidrs = v
		case "port":
			ports, portRanges := config.ParseRulePorts(v)
			if len(ports)+len(portRanges) != len(config.SplitTokens(v)) || (len(ports) == 0 && len(portRanges) == 0) {
				return agent.ErrConfig
			}
			r.Ports = v
		case "process":
			r.ProcessNames = v
		case "process-path":
			r.ProcessPaths = v
		case "network":
			if v != "tcp" && v != "udp" {
				return agent.ErrConfig
			}
			r.Network = v
		case "rule-set":
			if _, err := engine.ValidateRuleSetTag(v); err != nil {
				return agent.ErrConfig
			}
			r.RuleSets = v
		default:
			return agent.ErrInvalid
		}
		_, err := view.SaveRule(r)
		return err
	case "agent/appProxy/update":
		if p.Action == "mode-set" {
			switch p.Mode {
			case "tun":
				st.TunEnabled, st.PerAppEnabled, st.WinBridgeEnabled = true, true, false
			case "transparent":
				if !winbridge.Supported() {
					return agent.ErrConfig
				}
				st.TunEnabled, st.WinBridgeEnabled = false, true
			default:
				return agent.ErrInvalid
			}
			break
		}
		entries := &st.WinBridgeEntries
		if p.Mode == "tun" {
			entries = &st.PerAppEntries
		} else if p.Mode != "" && p.Mode != "transparent" {
			return agent.ErrInvalid
		}
		app := strings.TrimSpace(p.App)
		if app == "" || strings.ContainsAny(app, "\r\n\x00") {
			return agent.ErrInvalid
		}
		idx := slices.IndexFunc(*entries, func(entry model.PerAppEntry) bool {
			return entry.ID == app || strings.EqualFold(entry.Pattern, app) || strings.EqualFold(entry.ExecPath, app)
		})
		switch p.Action {
		case "remove":
			if idx < 0 {
				return agent.ErrInvalid
			}
			*entries = slices.Delete(*entries, idx, idx+1)
		case "add":
			if idx >= 0 {
				return agent.ErrInvalid
			}
			entry := model.PerAppEntry{ID: agent.NewAction(method, "control", false).ID, Name: filepath.Base(app), Pattern: app, MatchMode: model.MatchModeProcessName, Enabled: true}
			if filepath.IsAbs(app) {
				entry.ExecPath = app
				entry.MatchMode = model.MatchModeExactPath
			}
			*entries = append(*entries, entry)
		default:
			return agent.ErrInvalid
		}
		if p.Mode == "tun" {
			if st.PerAppBypassMode {
				st.PerAppBypassEntries = slices.Clone(*entries)
			} else {
				st.PerAppProxyEntries = slices.Clone(*entries)
			}
		}
	default:
		return agent.ErrDenied
	}
	if s.checkMacOSModeChange(view.Settings(), st) != nil {
		return agent.ErrConfig
	}
	_, err := view.UpdateSettings(func(dst *model.AppSettings) { *dst = st })
	return err
}

func agentTarget(raw string) string {
	target := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(raw), "pg:"))
	if strings.EqualFold(target, "direct") {
		return "direct"
	}
	if strings.EqualFold(target, "block") {
		return "block"
	}
	if n, err := strconv.ParseInt(strings.TrimPrefix(target, "node:"), 10, 64); err == nil {
		return topology.NodeTag(n)
	}
	return target
}

func validAgentOutbound(view *store.Store, target string) bool {
	switch target {
	case "proxy", "block", "direct":
		return true
	}
	if tag, ok := strings.CutPrefix(target, "pg:"); ok {
		for _, g := range view.AllEffectivePolicyGroups() {
			if g.Tag == tag {
				return true
			}
		}
	}
	if raw, ok := strings.CutPrefix(target, "node:"); ok {
		id, err := strconv.ParseInt(raw, 10, 64)
		_, exists := view.GetProfile(id)
		return err == nil && exists
	}
	return false
}
