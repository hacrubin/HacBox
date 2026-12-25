package agent

import (
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/sagernet/sing-box/log"
)

// ReadView projects the same ordered snapshot used by the GUI. Never marshal a
// state, profile, raw log message, or compiled configuration to an agent.
func ReadView(method string, params json.RawMessage, state model.StateSnapshot, built *config.RuntimeBuildOutput) (any, error) {
	switch method {
	case "agent/status":
		return RedactStatus(state), nil
	case "agent/nodes/list":
		var q struct{ Group, Search string }
		if len(params) > 0 && json.Unmarshal(params, &q) != nil {
			return nil, errors.New("expected group and search strings")
		}
		return RedactNodes(state, q.Group, q.Search), nil
	case "agent/groups/list":
		return RedactGroups(state.Groups), nil
	case "agent/policy/list":
		return RedactPolicy(state), nil
	case "agent/routing/get":
		var q struct{ Profile string }
		if len(params) > 0 && json.Unmarshal(params, &q) != nil {
			return nil, errors.New("expected a routing profile ID or name")
		}
		return RedactRouting(state, q.Profile)
	case "agent/route/explain":
		var input RouteInput
		if json.Unmarshal(params, &input) != nil {
			return nil, errors.New("invalid route input")
		}
		return Explain(state, built, input)
	case "agent/appProxy/list":
		return RedactAppProxy(state.Settings), nil
	case "agent/settings/get":
		return RedactSettings(state.Settings), nil
	default:
		return nil, errors.New("unknown agent read method")
	}
}

func label(s string) string        { return agentmcp.Label(s) }
func domainLabel(s string) string  { return agentmcp.DomainLabel(s) }
func ruleSetLabel(s string) string { return agentmcp.RuleSetLabel(s) }

// VisibleLabel reports whether s is emitted unchanged in redacted agent views.
func VisibleLabel(s string) bool { return label(s) == s }

func projectLabels(values []string, project func(string) string) []string {
	out := make([]string, len(values))
	for i, s := range values {
		out[i] = project(s)
	}
	return out
}

func labels(values []string) []string { return projectLabels(values, label) }

func maskedHost(host string) string {
	if host == "" {
		return ""
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if ip.Is4() {
			return "***.***.***.***"
		}
		return "****:****::"
	}
	return "***"
}

func RedactStatus(state model.StateSnapshot) map[string]any {
	s, st := state.Settings, state.Status
	return map[string]any{
		"state": st.State, "outboundMode": s.OutboundMode, "permission": s.AgentControl.Permission,
		"activeProfileId": st.ActiveProfileId, "selectedProfileId": s.SelectedProfileId,
		"selectedGroupId": s.SelectedGroupId, "connectedSinceMs": st.ConnectedSinceMs,
		"systemProxyActive": st.SystemProxyActive, "tunActive": st.TunActive,
		"winBridgeActive": st.WinBridgeActive, "mixedPort": st.MixedPort,
		"runningAsService": st.RunningAsService, "coreVersion": st.CoreVersion,
		"hasError": st.LastError != "", "nodeCount": len(state.Profiles),
	}
}

func RedactNodes(state model.StateSnapshot, group, search string) []map[string]any {
	group, search = strings.TrimSpace(group), strings.ToLower(strings.TrimSpace(search))
	names := map[int64]string{}
	groups := map[int64]bool{}
	for _, g := range state.Groups {
		names[g.ID] = label(g.Name)
		if strings.EqualFold(label(g.Name), group) || strconv.FormatInt(g.ID, 10) == group {
			groups[g.ID] = true
		}
	}
	out := make([]map[string]any, 0)
	for _, n := range state.Profiles {
		name := label(n.Name)
		if (group != "" && !groups[n.GroupID]) || !strings.Contains(strings.ToLower(name), search) {
			continue
		}
		protocol := n.Protocol
		if protocol == "" {
			protocol = n.Config.Protocol
		}
		out = append(out, map[string]any{
			"id": n.ID, "groupId": n.GroupID, "name": name, "protocol": label(string(protocol)),
			"groupName": names[n.GroupID], "isChain": protocol == model.ProtocolChain, "hasDetour": n.Config.DetourRef != "",
			"latencyMs": n.LatencyMs, "selected": n.ID == state.Settings.SelectedProfileId,
		})
	}
	return out
}

// Preserve common API paths, but never emit opaque path credentials.
func subscriptionURL(raw string) string {
	if raw == "" {
		return ""
	}
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return "[redacted]"
	}
	path := strings.Split(u.Path, "/")
	for i, segment := range path {
		switch strings.ToLower(segment) {
		case "", "api", "v1", "v2", "v3", "client", "sub", "subscribe", "subscription", "link", "path", "download":
		default:
			path[i] = "(redacted)"
		}
	}
	safe := u.Scheme + "://" + u.Host + strings.Join(path, "/")
	if u.RawQuery != "" || u.ForceQuery {
		safe += "?...(redacted)"
	}
	return safe
}

func RedactGroups(groups []model.ProxyGroup) []map[string]any {
	out := make([]map[string]any, 0, len(groups))
	for _, g := range groups {
		out = append(out, map[string]any{
			"id": g.ID, "name": label(g.Name), "type": g.Type, "lastUpdatedMs": g.LastUpdatedMs,
			"routingProfileId": label(g.RoutingProfileID),
			"uploadBytes":      g.UploadBytes, "downloadBytes": g.DownloadBytes, "totalBytes": g.TotalBytes, "expireMs": g.ExpireMs,
		})
	}
	return out
}

func RedactSettings(s model.AppSettings) map[string]any {
	detourMode := "DIRECT"
	if strings.EqualFold(s.Tailscale.DetourMode, "PROXY") {
		detourMode = "PROXY"
	}
	return map[string]any{
		"outboundMode": s.OutboundMode, "systemProxyEnabled": s.SystemProxyEnabled, "tunEnabled": s.TunEnabled,
		"winBridgeEnabled": s.WinBridgeEnabled, "mixedPort": s.MixedPort, "allowLan": s.AllowLan, "strictRoute": s.StrictRoute,
		"ipv6Mode": s.Ipv6Mode, "tunMtu": s.TunMtu, "tunStack": s.TunStack, "ruleSetSource": s.RuleSetSource,
		"sniffEnabled": s.SniffEnabled, "resolveDestination": s.ResolveDestination, "bypassLan": s.BypassLan, "bypassLanInCore": s.BypassLanInCore,
		"localDnsDomainSuffixes": agentmcp.DomainListLabel(s.LocalDnsDomainSuffixes), "bypassLanCidrs": agentmcp.CIDRListLabel(s.BypassLanCidrs),
		"remoteDns": agentmcp.RedactDNS(s.RemoteDns), "directDns": agentmcp.RedactDNS(s.DirectDns),
		"remoteDnsStrategy": s.RemoteDnsStrategy, "directDnsStrategy": s.DirectDnsStrategy, "serverDomainStrategy": s.ServerDomainStrategy,
		"enableDnsRouting": s.EnableDnsRouting, "enableFakeDns": s.EnableFakeDns, "perAppEnabled": s.PerAppEnabled,
		"perAppBypassMode": s.PerAppBypassMode, "urlTestConcurrency": s.UrlTestConcurrency,
		"selectedProfileId": s.SelectedProfileId, "selectedGroupId": s.SelectedGroupId,
		"activeRoutingProfileId": s.ActiveRoutingProfileID, "policyGroupsEnabled": s.PolicyGroupsEnabled,
		"tailscaleDetourMode": detourMode, "tailscaleAcceptRoutes": s.Tailscale.AcceptRoutes,
		"tailscaleExitNodeAllowLanAccess": s.Tailscale.ExitNodeAllowLanAccess,
		"hasWebdavPassword":               s.WebdavPassword != "", "hasSyncPassword": s.SyncEncryptionPassword != "",
		"hasTailscaleAuthKey": s.Tailscale.AuthKey != "", "hasClashSecret": s.ExternalController.Secret != "",
		"hasNativeSecret": s.ExternalController.Native.Secret != "",
	}
}

func RedactAppProxy(s model.AppSettings) map[string]any {
	entries := func(items []model.PerAppEntry) []map[string]any {
		out := make([]map[string]any, 0, len(items))
		for _, item := range items {
			out = append(out, map[string]any{"id": item.ID, "name": label(item.Name), "matchMode": item.MatchMode, "enabled": item.Enabled})
		}
		return out
	}
	return map[string]any{
		"tun": entries(s.PerAppEntries), "tunBundles": labels(s.TunAppBundles), "bypassMode": s.PerAppBypassMode,
		"transparent": entries(s.WinBridgeEntries), "transparentBundles": labels(s.WinBridgeBundles),
	}
}

func activeGroup(state model.StateSnapshot) model.ProxyGroup {
	s := state.Settings
	gid := s.SelectedGroupId
	if !strings.EqualFold(s.OutboundMode, "DIRECT") && len(state.Profiles) > 0 {
		p := state.Profiles[0]
		for _, n := range state.Profiles {
			if n.ID == s.SelectedProfileId {
				p = n
				break
			}
		}
		if p.GroupID > 0 {
			gid = p.GroupID
		}
	}
	for _, g := range state.Groups {
		if g.ID == gid {
			return g
		}
	}
	return model.ProxyGroup{}
}

func RedactPolicy(state model.StateSnapshot) []map[string]any {
	grp := activeGroup(state)
	var owner int64
	if strings.EqualFold(grp.ImportMode, "FULL_CONFIG") {
		for _, g := range state.PolicyGroups {
			if g.OriginGroupId == grp.ID {
				owner = grp.ID
				break
			}
		}
	}
	live := map[string]model.OutboundGroupSnapshot{}
	for _, g := range state.RuntimeGroups {
		live[g.Tag] = g
	}
	var offlineMembers map[string][]string
	if len(live) == 0 && len(state.Profiles) > 0 {
		effective := make([]model.PolicyGroup, 0)
		for _, g := range state.PolicyGroups {
			if g.OriginGroupId == owner {
				effective = append(effective, g)
			}
		}
		if len(effective) > 0 {
			if _, _, compiled, err := config.CompilePolicyGroupSnapshot(
				state.Settings.SelectedProfileId,
				grp.ID,
				state.Profiles,
				effective,
				state.PolicyGroups,
				state.Settings,
			); err == nil {
				offlineMembers = compiled
			}
		}
	}
	out := make([]map[string]any, 0)
	for _, g := range state.PolicyGroups {
		members := g.MemberRefs
		if g.OriginGroupId == owner && len(offlineMembers[g.Tag]) > 0 {
			members = offlineMembers[g.Tag]
		}
		row := map[string]any{"id": g.ID, "originGroupId": g.OriginGroupId, "tag": label(g.Tag), "hidden": g.Hidden, "type": g.Type, "selected": label(g.Selected), "members": labels(members[:min(200, len(members))])}
		if runtime, ok := live[g.Tag]; ok && g.OriginGroupId == owner {
			row["selected"], row["members"] = label(runtime.Selected), labels(runtime.All[:min(200, len(runtime.All))])
			row["resolved"], row["chain"], row["delayMs"] = label(runtime.Resolved), labels(runtime.Chain), runtime.DelayMs
			delete(live, g.Tag)
		}
		out = append(out, row)
	}
	for _, g := range state.RuntimeGroups {
		if _, ok := live[g.Tag]; ok {
			out = append(out, map[string]any{"tag": label(g.Tag), "hidden": false, "type": g.Type, "selected": label(g.Selected), "members": labels(g.All[:min(200, len(g.All))]),
				"resolved": label(g.Resolved), "chain": labels(g.Chain), "delayMs": g.DelayMs})
		}
	}
	return out
}

func effectiveRouting(state model.StateSnapshot) ([]model.RoutingRule, model.RoutingProfile) {
	s := state.Settings
	return store.ResolveRouting(activeGroup(state), state.Rules, state.RoutingProfiles, s.PolicyGroupsEnabled, s.ActiveRoutingProfileID)
}

func redactRule(r model.RoutingRule) map[string]any {
	return map[string]any{
		"id": r.ID, "name": label(r.Name), "enabled": r.Enabled, "orderIndex": r.OrderIndex,
		"profileId": r.ProfileID, "originGroupId": r.OriginGroupId, "outbound": label(r.Outbound),
		"domains": projectLabels(config.SplitTokens(r.Domains), domainLabel), "domainSuffixes": projectLabels(config.SplitTokens(r.DomainSuffixes), domainLabel),
		"domainKeywords": labels(config.SplitTokens(r.DomainKeywords)), "domainRegexes": labels(config.SplitTokens(r.DomainRegexes)), "ipCidrs": labels(config.SplitTokens(r.IpCidrs)),
		"ports": labels(config.SplitTokens(r.Ports)), "network": r.Network, "ruleSets": projectLabels(config.SplitTokens(r.RuleSets), ruleSetLabel),
		"processNames": labels(config.SplitTokens(r.ProcessNames)), "hasProcessPaths": r.ProcessPaths != "" || r.ProcessPathRegexes != "",
	}
}

// ResolveRoutingProfile uses exact IDs first so a duplicate display name
// can still be disambiguated. Reads and selections use the same lookup.
func ResolveRoutingProfile(profiles []model.RoutingProfile, key string) (model.RoutingProfile, error) {
	if key == "" {
		return model.RoutingProfile{}, ErrInvalid
	}
	for _, p := range profiles {
		if p.ID == key {
			return p, nil
		}
	}
	var selected model.RoutingProfile
	for _, p := range profiles {
		if !strings.EqualFold(p.Name, key) || !VisibleLabel(p.Name) {
			continue
		}
		if selected.ID != "" {
			return model.RoutingProfile{}, ErrAmbiguous
		}
		selected = p
	}
	if selected.ID == "" {
		return selected, ErrInvalid
	}
	return selected, nil
}

func RedactRouting(state model.StateSnapshot, profile string) (map[string]any, error) {
	rules, active := effectiveRouting(state)
	selected := active
	if profile != "" {
		var err error
		selected, err = ResolveRoutingProfile(state.RoutingProfiles, profile)
		if err != nil {
			return nil, err
		}
		rules, _ = store.ResolveRouting(model.ProxyGroup{}, state.Rules, state.RoutingProfiles, false, selected.ID)
	}
	profiles := make([]map[string]any, 0, len(state.RoutingProfiles))
	for _, p := range state.RoutingProfiles {
		profiles = append(profiles, map[string]any{"id": p.ID, "name": label(p.Name), "defaultOutbound": p.DefaultOutbound})
	}
	rows := make([]map[string]any, 0, len(rules))
	for _, r := range rules {
		rows = append(rows, redactRule(r))
	}
	return map[string]any{"activeRoutingProfileId": active.ID, "routingProfiles": profiles, "profileId": selected.ID,
		"originGroupId": selected.OriginGroupId, "defaultOutbound": selected.DefaultOutbound, "rules": rows}, nil
}

func RedactLogs(logs []model.CoreLogEntry, params json.RawMessage) (any, error) {
	var q struct {
		Level string
		Limit int
	}
	if len(params) > 0 && json.Unmarshal(params, &q) != nil || q.Limit < 0 {
		return nil, ErrInvalid
	}
	if q.Limit == 0 {
		q.Limit = 100
	}
	level, err := log.ParseLevel(strings.ToLower(q.Level))
	if q.Level != "" && err != nil {
		number, parseErr := strconv.Atoi(q.Level)
		if parseErr != nil || number < 0 || number > int(log.LevelTrace) {
			return nil, ErrInvalid
		}
		level = log.Level(number)
	}
	out := make([]map[string]any, 0, min(q.Limit, len(logs)))
	for i := len(logs) - 1; i >= 0 && len(out) < q.Limit; i-- {
		entry := logs[i]
		if q.Level != "" && entry.Level != int(level) {
			continue
		}
		// Emit only fixed vocabulary. A remote peer can inject arbitrary text,
		// including credentials and fake address fields, into a log line.
		message := strings.ToLower(entry.Message)
		code, summary := agentmcp.LogReason(message)
		component := "core"
		for _, name := range []string{"dns", "inbound", "outbound", "router", "proxy"} {
			if strings.Contains(message, name) {
				component = name
				break
			}
		}
		out = append(out, map[string]any{"id": entry.ID, "timestampMs": entry.TimestampMs, "level": entry.Level,
			"message": summary, "reasonCode": code, "component": component})
	}
	return out, nil
}

// sing-box's rule description may include hostnames, process paths, and
// arbitrary patterns. Report the kind of match without its operands.
func connectionRuleType(rule string) string {
	if rule == "" || rule == "final" {
		return rule
	}
	kind, _, _ := strings.Cut(rule, "=")
	switch kind {
	case "domain", "domain_suffix", "domain_keyword", "domain_regex", "ip_cidr", "ip_is_private",
		"rule_set", "process_name", "process_path", "process_path_regex", "port", "network", "protocol", "inbound":
		return kind
	}
	return "matched"
}

func RedactConnections(items []model.ActiveConnection) []map[string]any {
	out := make([]map[string]any, 0, len(items))
	for _, c := range items {
		host, portText, err := net.SplitHostPort(c.Destination)
		if err != nil {
			host = c.Destination
		}
		if host == "" {
			host = c.Domain
		}
		row := map[string]any{"id": c.ID, "network": label(c.Network), "protocol": label(c.Protocol), "outbound": label(c.Outbound),
			"destinationHostMasked": maskedHost(host), "ruleType": connectionRuleType(c.Rule),
			"processName": label(c.ProcessName), "startTimeMs": c.StartTimeMs, "upload": c.Upload, "download": c.Download}
		if port, err := strconv.ParseUint(portText, 10, 16); err == nil && port > 0 {
			row["destinationPort"] = int(port)
		}
		out = append(out, row)
	}
	return out
}

func RedactEgress(info *model.EgressIpInfo) map[string]any {
	if info == nil {
		return map[string]any{"available": false}
	}
	return map[string]any{"available": true, "ipMasked": maskedHost(info.IP), "countryCode": label(info.CountryCode),
		"ipType": info.IpType, "quality": info.Quality, "isProxyOrVpn": info.IsProxyOrVpn, "isDirect": info.IsDirect, "checkedAtMs": info.CheckedAtMs}
}

func RedactTraffic(s model.CoreStatsSnapshot) map[string]any {
	return map[string]any{"running": s.Running, "uplinkTotal": s.UplinkTotal, "downlinkTotal": s.DownlinkTotal,
		"proxyUplinkTotal": s.ProxyUplinkTotal, "proxyDownlinkTotal": s.ProxyDownlinkTotal,
		"directUplinkTotal": s.DirectUplinkTotal, "directDownlinkTotal": s.DirectDownlinkTotal,
		"uplinkRate": s.UplinkRate, "downlinkRate": s.DownlinkRate, "activeConnections": s.ActiveConnections}
}
