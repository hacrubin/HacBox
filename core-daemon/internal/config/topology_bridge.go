package config

import (
	"encoding/json"
	"fmt"
	"sort"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

// RuntimeBuildOutput carries the compiled sing-box JSON together with resolved group metadata
// needed by core-daemon after starting the instance.
type RuntimeBuildOutput struct {
	OutboundMode      string
	ConfigJSON        string
	PrimaryTag        string
	DesiredSelections map[string]string
	TagToProfileID    map[string]int64
	MultiGroupMode    bool
	Warnings          []string
}

func TopologyProfiles(profiles []model.ProxyProfile) []topology.ProfileInput {
	out := make([]topology.ProfileInput, len(profiles))
	for i, p := range profiles {
		proto := string(p.Protocol)
		if proto == "" {
			proto = string(p.Config.Protocol)
		}
		out[i] = topology.ProfileInput{
			ID:              p.ID,
			GroupID:         p.GroupID,
			OwnedPolicyOnly: p.OwnedPolicyOnly,
			Name:            p.Name,
			Protocol:        proto,
			Config:          p.Config.TopologyConfig(),
			OrderIndex:      p.OrderIndex,
			LatencyMs:       p.LatencyMs,
		}
	}
	return out
}

func TopologyPolicyGroups(groups []model.PolicyGroup) []topology.PolicyGroupInput {
	out := make([]topology.PolicyGroupInput, len(groups))
	for i, g := range groups {
		out[i] = topology.PolicyGroupInput{
			ID:                        g.ID,
			Tag:                       g.Tag,
			Type:                      g.Type,
			Selected:                  g.Selected,
			MemberRefs:                g.MemberRefs,
			SourceGroupIds:            g.SourceGroupIds,
			IncludeAllNodes:           g.IncludeAllNodes,
			IncludeRegex:              g.IncludeRegex,
			ExcludeRegex:              g.ExcludeRegex,
			URL:                       g.URL,
			IntervalSec:               g.IntervalSec,
			ToleranceMs:               g.ToleranceMs,
			IdleTimeoutSec:            g.IdleTimeoutSec,
			InterruptExistConnections: g.InterruptExistConnections,
			Hidden:                    g.Hidden,
			OrderIndex:                g.OrderIndex,
			OriginGroupID:             g.OriginGroupId,
		}
	}
	return out
}

// PolicyGroupTopologySnapshot holds compiled primary/final tags plus each compiled
// policy group's effective type and member tag list.
type PolicyGroupTopologySnapshot struct {
	PrimaryTag    string
	FinalOutbound string
	GroupTypes    map[string]string
	GroupMembers  map[string][]string
	Selections    map[string]string
}

// CompilePolicyGroupTopology compiles the active policy topology with the shared compiler
// and returns the compiled primary tag, final outbound, and each group's effective members.
func CompilePolicyGroupTopology(
	activeProfileID int64,
	activeGroupID int64,
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	allPolicyGroups []model.PolicyGroup,
	settings model.AppSettings,
) (*PolicyGroupTopologySnapshot, error) {
	if len(policyGroups) == 0 {
		return &PolicyGroupTopologySnapshot{}, nil
	}
	topoGroups := TopologyPolicyGroups(policyGroups)
	allTopoGroups := TopologyPolicyGroups(allPolicyGroups)
	var ovCfg override.Config
	if strings.TrimSpace(settings.OverrideJson) != "" {
		if json.Unmarshal([]byte(settings.OverrideJson), &ovCfg) == nil && ovCfg.Enabled {
			topoGroups = override.ApplyToPolicyGroups(topoGroups, ovCfg)
		}
	}
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:      activeProfileID,
		ActiveGroupID:        activeGroupID,
		Profiles:             TopologyProfiles(profiles),
		PolicyGroups:         topoGroups,
		AllPolicyGroups:      allTopoGroups,
		PolicyGroupsEnabled:  true,
		ServerDomainStrategy: domainStrategyValue(settings.ServerDomainStrategy),
		DefaultUrlTestUrl:    settings.UrlTestUrl,
		OutboundMode:         "RULE",
	})
	if err != nil {
		return nil, err
	}
	groupTypes := make(map[string]string, len(compiled.Outbounds))
	groupMembers := make(map[string][]string, len(compiled.Outbounds))
	for _, ob := range compiled.Outbounds {
		tag, _ := ob["tag"].(string)
		typ, _ := ob["type"].(string)
		if tag == "" {
			continue
		}
		if members, ok := ob["outbounds"].([]string); ok {
			groupTypes[tag] = typ
			groupMembers[tag] = append([]string(nil), members...)
		} else if anyMembers, ok := ob["outbounds"].([]any); ok {
			groupTypes[tag] = typ
			list := make([]string, 0, len(anyMembers))
			for _, raw := range anyMembers {
				if m, ok := raw.(string); ok {
					list = append(list, m)
				}
			}
			groupMembers[tag] = list
		}
	}
	return &PolicyGroupTopologySnapshot{
		PrimaryTag:    compiled.PrimaryTag,
		FinalOutbound: compiled.FinalOutbound,
		GroupTypes:    groupTypes,
		GroupMembers:  groupMembers,
		Selections:    compiled.DesiredSelections,
	}, nil
}

// CompilePolicyGroupSnapshot compiles the active policy topology with the shared compiler
// and returns the compiled primary tag, each compiled group's type, and each compiled group's
// effective member tags (including sourceGroupIds=-1, explicit sources, regexes, and overrides).
func CompilePolicyGroupSnapshot(
	activeProfileID int64,
	activeGroupID int64,
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	allPolicyGroups []model.PolicyGroup,
	settings model.AppSettings,
) (primaryTag string, groupTypes map[string]string, groupMembers map[string][]string, err error) {
	if !settings.PolicyGroupsEnabled || len(policyGroups) == 0 {
		return "", nil, nil, nil
	}
	snap, err := CompilePolicyGroupTopology(
		activeProfileID,
		activeGroupID,
		profiles,
		policyGroups,
		allPolicyGroups,
		settings,
	)
	if err != nil {
		return "", nil, nil, err
	}
	return snap.PrimaryTag, snap.GroupTypes, snap.GroupMembers, nil
}

// PrimarySelectorContainsNode compiles the active policy topology with the shared compiler
// and reports whether the compiled primary outbound is a selector containing nodeID.
func PrimarySelectorContainsNode(
	activeProfileID int64,
	activeGroupID int64,
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	allPolicyGroups []model.PolicyGroup,
	settings model.AppSettings,
	nodeID int64,
) (primaryTag string, contains bool, err error) {
	if !settings.PolicyGroupsEnabled || len(policyGroups) == 0 || nodeID <= 0 {
		return "", false, nil
	}
	primaryTag, groupTypes, groupMembers, err := CompilePolicyGroupSnapshot(
		activeProfileID,
		activeGroupID,
		profiles,
		policyGroups,
		allPolicyGroups,
		settings,
	)
	if err != nil || primaryTag == "" {
		return primaryTag, false, err
	}
	if !strings.EqualFold(groupTypes[primaryTag], topology.GroupTypeSelector) {
		return primaryTag, false, nil
	}
	targetTag := topology.NodeTag(nodeID)
	for _, m := range groupMembers[primaryTag] {
		if m == targetTag {
			return primaryTag, true, nil
		}
	}
	return primaryTag, false, nil
}

// BuildRuntimeConfigWithTopology builds a sing-box v1.14.6 desktop runtime configuration backed by
// core-shared/topology (supporting single-node, multi-hop CHAIN, per-node detourRef, and multi-selector PolicyGroups).
func BuildRuntimeConfigWithTopology(
	activeProfileID int64,
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	settings model.AppSettings,
	rules []model.RoutingRule,
	ruleSetPaths map[string]string,
	selfExecPath string,
) (*RuntimeBuildOutput, error) {
	return BuildRuntimeConfigWithScopedTopology(
		activeProfileID,
		profiles,
		policyGroups,
		policyGroups,
		settings,
		rules,
		ruleSetPaths,
		selfExecPath,
	)
}

// DeferredRuleSetPath is used only in a validation candidate, never persisted.
const DeferredRuleSetPath = "\x00deferred"

// BuildRuntimeConfigWithScopedTopology builds a runtime config where activePolicyGroups drives
// the active subscription's policy selectors (when PolicyGroupsEnabled is true) while allPolicyGroups
// supplies per-subscription policy groups for resolving cross-subscription rule/chain node detours.
func BuildRuntimeConfigWithScopedTopology(
	activeProfileID int64,
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	allPolicyGroups []model.PolicyGroup,
	settings model.AppSettings,
	rules []model.RoutingRule,
	ruleSetPaths map[string]string,
	selfExecPath string,
) (*RuntimeBuildOutput, error) {
	isDirectOnly := strings.EqualFold(settings.OutboundMode, "DIRECT")
	usePolicyGroups := settings.PolicyGroupsEnabled && len(policyGroups) > 0 && !isDirectOnly

	if !isDirectOnly && !usePolicyGroups && !(settings.SmartMode.Enabled && settings.SmartMode.Active && !settings.PolicyGroupsEnabled) {
		for _, p := range profiles {
			if p.ID == activeProfileID && p.Config.Protocol == model.ProtocolCustom && strings.TrimSpace(p.Config.RawSingBoxJson) != "" {
				return &RuntimeBuildOutput{
					OutboundMode: settings.OutboundMode,
					ConfigJSON:   p.Config.RawSingBoxJson,
					PrimaryTag:   "proxy",
				}, nil
			}
		}
	}

	if settings.Tailscale.Enabled {
		if err := ValidateTailscaleConfig(settings.Tailscale); err != nil {
			return nil, err
		}
	}

	var enabledRules []model.RoutingRule
	var ruleOutbounds []string
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		if ref := settings.ResolvedDefaultOutbound; strings.HasPrefix(ref, "node:") || strings.HasPrefix(ref, "pg:") {
			ruleOutbounds = append(ruleOutbounds, ref)
		}
		for _, r := range rules {
			if !r.Enabled {
				continue
			}
			if strings.EqualFold(strings.TrimSpace(r.Outbound), TailscaleEndpointTag) && !settings.Tailscale.Enabled {
				continue
			}
			r = NormalizeRule(r)
			if !validRuleFilters(r) {
				return nil, fmt.Errorf("invalid port or network in rule %q", r.Name)
			}
			enabledRules = append(enabledRules, r)
			ruleOutbounds = append(ruleOutbounds, r.Outbound)
		}
	}

	resolvedActiveGroupID := settings.SelectedGroupId
	for _, p := range profiles {
		if p.ID == activeProfileID && p.GroupID > 0 {
			resolvedActiveGroupID = p.GroupID
			break
		}
	}
	if resolvedActiveGroupID <= 0 && len(profiles) > 0 {
		resolvedActiveGroupID = profiles[0].GroupID
	}

	topoGroups := TopologyPolicyGroups(policyGroups)
	allTopoGroups := TopologyPolicyGroups(allPolicyGroups)
	var ovCfg override.Config
	if strings.TrimSpace(settings.OverrideJson) != "" {
		if json.Unmarshal([]byte(settings.OverrideJson), &ovCfg) == nil && ovCfg.Enabled {
			topoGroups = override.ApplyToPolicyGroups(topoGroups, ovCfg)
			if settings.PolicyGroupsEnabled && strings.EqualFold(settings.OutboundMode, "RULE") {
				ruleOutbounds = append(ruleOutbounds, ovCfg.RuleNodeRefs()...)
			}
		}
	}

	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)
	if !isDirectOnly && !settings.PolicyGroupsEnabled && settings.SmartMode.Active && settings.SmartMode.Enabled && settings.SmartMode.ForGroup(resolvedActiveGroupID, false) == nil {
		return nil, fmt.Errorf("smart: invalid fallback group")
	}
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:      activeProfileID,
		ActiveGroupID:        resolvedActiveGroupID,
		Smart:                settings.SmartMode.ForGroup(resolvedActiveGroupID, settings.PolicyGroupsEnabled),
		Profiles:             TopologyProfiles(profiles),
		PolicyGroups:         topoGroups,
		AllPolicyGroups:      allTopoGroups,
		PolicyGroupsEnabled:  usePolicyGroups,
		RuleOutbounds:        ruleOutbounds,
		ServerDomainStrategy: serverStrat,
		DefaultUrlTestUrl:    settings.UrlTestUrl,
		OutboundMode:         settings.OutboundMode,
	})
	if err != nil {
		return nil, err
	}

	blockQuicEnabled := false
	for _, r := range rules {
		if isGlobalQuicBlockRule(r) {
			blockQuicEnabled = true
			break
		}
	}

	normalizedPaths := make(map[string]string, len(ruleSetPaths))
	for k, v := range ruleSetPaths {
		normalizedPaths[strings.ToLower(strings.TrimSpace(k))] = v
	}
	activeRuleSetTags := make(map[string]bool)
	activeRuleSetOrder := make([]string, 0, len(normalizedPaths))
	addRuleSetTag := func(rawTag string) {
		tag := strings.ToLower(strings.TrimSpace(rawTag))
		if _, ok := normalizedPaths[tag]; ok && !activeRuleSetTags[tag] {
			activeRuleSetTags[tag] = true
			activeRuleSetOrder = append(activeRuleSetOrder, tag)
		}
	}
	for _, r := range enabledRules {
		for _, rawTag := range SplitTokens(r.RuleSets) {
			addRuleSetTag(rawTag)
		}
	}
	if strings.EqualFold(settings.OutboundMode, "RULE") && settings.PolicyGroupsEnabled && strings.TrimSpace(settings.OverrideJson) != "" {
		for _, rawTag := range override.ExtractReferencedRuleSetTags(settings.OverrideJson) {
			addRuleSetTag(rawTag)
			if !activeRuleSetTags[rawTag] {
				return nil, &MissingRuleSetsError{Tags: []string{rawTag}, Rule: "override"}
			}
		}
	}

	useFakeIp := settings.EnableFakeDns && settings.TunEnabled && !isDirectOnly
	hostIPv6 := HasHostGlobalIPv6()
	tunIPv6 := EffectiveTunIPv6(settings.Ipv6Mode, hostIPv6)
	directIPv6 := EffectiveDirectIPv6(settings.Ipv6Mode, hostIPv6)
	clientInbounds := runtimeClientInbounds(settings.TunEnabled)

	root := map[string]any{
		"log": buildLogObject(settings),
	}

	if useFakeIp || settings.TunEnabled || compiled.MultiGroupMode {
		cacheFile := map[string]any{
			"enabled":   true,
			"store_dns": false,
		}
		if useFakeIp {
			cacheFile["store_fakeip"] = true
			cacheFile["store_rdrc"] = true
		}
		root["experimental"] = map[string]any{
			"cache_file": cacheFile,
		}
	}

	usedTagsLower := map[string]bool{
		"direct": true,
		"block":  true,
	}
	for _, ob := range compiled.Outbounds {
		if tag, ok := ob["tag"].(string); ok && strings.TrimSpace(tag) != "" {
			usedTagsLower[strings.ToLower(strings.TrimSpace(tag))] = true
		}
	}
	for _, ep := range compiled.Endpoints {
		if tag, ok := ep["tag"].(string); ok && strings.TrimSpace(tag) != "" {
			usedTagsLower[strings.ToLower(strings.TrimSpace(tag))] = true
		}
	}
	usedDnsTagsLower := map[string]bool{
		"dns-remote": true,
		"dns-direct": true,
		"dns-local":  true,
		"dns-fakeip": true,
	}
	for tag := range compiled.NodeDnsServers {
		usedDnsTagsLower[strings.ToLower(strings.TrimSpace(tag))] = true
	}
	resolvedTsTag := ""
	resolvedTsDnsTag := ""
	if settings.Tailscale.Enabled {
		resolvedTsTag = ResolveTailscaleEndpointTag(usedTagsLower)
		resolvedTsDnsTag = ResolveTailscaleDNSTag(usedDnsTagsLower)
	}

	root["dns"] = buildDnsObjectWithTailscaleTags(
		settings,
		enabledRules,
		!isDirectOnly,
		false,
		activeRuleSetTags,
		compiled.NodeDnsServers,
		useFakeIp || blockQuicEnabled,
		settings.TunEnabled,
		compiled.PrimaryTag,
		tunIPv6,
		directIPv6,
		clientInbounds,
		resolvedTsTag,
		resolvedTsDnsTag,
	)

	inbounds := []any{}
	if settings.TunEnabled {
		addrs := []string{tunIPv4Address}
		if tunIPv6 {
			addrs = append(addrs, tunIPv6Address)
		}
		mtu := clampInt(settings.TunMtu, 1280, 9000)
		stack := strings.TrimSpace(settings.TunStack)
		if stack == "" {
			stack = "gvisor"
		}
		tunObj := map[string]any{
			"type":         "tun",
			"tag":          "tun-in",
			"address":      addrs,
			"mtu":          mtu,
			"auto_route":   true,
			"strict_route": settings.StrictRoute,
			"stack":        stack,
			"udp_timeout":  "1m",
		}
		if ifName := defaultTunInterfaceName(); ifName != "" {
			tunObj["interface_name"] = ifName
		}
		if settings.BypassLan {
			excludes := []string{
				"10.0.0.0/8",
			}
			if !settings.Tailscale.Enabled {
				excludes = append(excludes, "100.64.0.0/10")
			}
			excludes = append(excludes,
				"169.254.0.0/16",
				"172.16.0.0/15",
				"172.18.0.0/16",
				"172.20.0.0/14",
				"172.24.0.0/13",
				"192.168.0.0/16",
				"224.0.0.0/4",
			)
			if tunIPv6 {
				excludes = append(excludes, "fe80::/10", "ff00::/8")
			}
			tunObj["route_exclude_address"] = append(excludes, extraBypassCIDRs(settings, tunIPv6)...)
		}
		inbounds = append(inbounds, tunObj)
	}

	listenAddr := "127.0.0.1"
	if settings.AllowLan {
		listenAddr = "0.0.0.0"
	}
	inbounds = append(inbounds, map[string]any{
		"type":        "mixed",
		"tag":         "mixed-in",
		"listen":      listenAddr,
		"listen_port": clampInt(settings.MixedPort, 1024, 65535),
	})
	root["inbounds"] = inbounds

	eps := make([]any, 0, len(compiled.Endpoints)+1)
	for _, e := range compiled.Endpoints {
		eps = append(eps, e)
	}
	if settings.Tailscale.Enabled {
		tsDetour := ""
		if !isDirectOnly {
			tsDetour = compiled.PrimaryTag
		}
		tsEp, err := BuildTailscaleEndpointWithTag(settings.Tailscale, tsDetour, resolvedTsTag)
		if err != nil {
			return nil, err
		}
		eps = append(eps, tsEp)
	}
	if len(eps) > 0 {
		root["endpoints"] = eps
	}

	outbounds := make([]any, 0, len(compiled.Outbounds)+1)
	for _, ob := range compiled.Outbounds {
		outbounds = append(outbounds, ob)
	}
	directOb := map[string]any{
		"type": "direct",
		"tag":  "direct",
	}
	directStrat := domainStrategyValue(settings.DirectDnsStrategy)
	if directStrat == "" && !directIPv6 {
		directStrat = "ipv4_only"
	}
	if directStrat != "" {
		directOb["domain_resolver"] = map[string]any{
			"server":   "dns-direct",
			"strategy": directStrat,
		}
	} else {
		directOb["domain_resolver"] = "dns-direct"
	}
	outbounds = append(outbounds, directOb)
	root["outbounds"] = outbounds

	defaultResolverServer := compiled.DefaultResolverServer
	if defaultResolverServer == "" {
		defaultResolverServer = "dns-direct"
	}
	var defaultResolver any = defaultResolverServer
	if serverStrat != "" {
		defaultResolver = map[string]any{
			"server":   defaultResolverServer,
			"strategy": serverStrat,
		}
	}

	routeRules := []any{
		map[string]any{
			"port":   []int{53},
			"action": "hijack-dns",
		},
	}
	if settings.SniffEnabled || settings.EnableFakeDns {
		routeRules = append(routeRules, map[string]any{"action": "sniff"})
	}
	routeRules = append(routeRules, map[string]any{
		"protocol": "dns",
		"action":   "hijack-dns",
	})
	if settings.ResolveDestination && !settings.EnableFakeDns {
		resolveRule := map[string]any{"action": "resolve"}
		rs := domainStrategyValue(settings.RemoteDnsStrategy)
		if rs == "" {
			rs = ipv6DnsStrategy(settings.Ipv6Mode)
		}
		if rs != "" {
			resolveRule["strategy"] = rs
		}
		routeRules = append(routeRules, resolveRule)
	}

	if settings.TunEnabled {
		if selfRegex := buildSelfProcessRegex(selfExecPath); selfRegex != "" {
			routeRules = append(routeRules, map[string]any{
				"inbound":            []string{"tun-in"},
				"process_path_regex": []string{selfRegex},
				"action":             "route",
				"outbound":           "direct",
			})
		}
	}

	if settings.Tailscale.Enabled {
		routeRules = append(routeRules, buildTailscaleRouteRules(resolvedTsTag)...)
	}

	if settings.TunEnabled && settings.PerAppEnabled && !isDirectOnly {
		routeRules = append(routeRules, buildPerAppRouteRules(settings)...)
	}

	if strings.EqualFold(settings.OutboundMode, "GLOBAL") && blockQuicEnabled {
		routeRules = append(routeRules, map[string]any{
			"port":    []int{443},
			"network": "udp",
			"action":  "reject",
			"no_drop": true,
		})
	}

	if !strings.EqualFold(settings.OutboundMode, "GLOBAL") {
		if settings.BypassLanInCore {
			routeRules = append(routeRules, map[string]any{
				"ip_is_private": true,
				"action":        "route",
				"outbound":      "direct",
			})
		}
		needDirectResolve := settings.EnableDnsRouting &&
			!strings.EqualFold(strings.TrimSpace(settings.DirectDns), "local") &&
			!(settings.ResolveDestination && !settings.EnableFakeDns)
		localSuffixes := mixedLocalSuffixes(settings)
		if strings.EqualFold(settings.OutboundMode, "RULE") {
			for _, r := range enabledRules {
				mapped := r
				if settings.Tailscale.Enabled && strings.EqualFold(strings.TrimSpace(r.Outbound), TailscaleEndpointTag) {
					mapped.Outbound = resolvedTsTag
				} else if target, ok := compiled.RuleOutboundMap[r.Outbound]; ok && target != "" {
					mapped.Outbound = target
				} else if strings.EqualFold(strings.TrimSpace(r.Outbound), "proxy") {
					mapped.Outbound = compiled.PrimaryTag
				}
				routeRules = append(routeRules, buildRouteRulesWithDirectResolve(mapped, activeRuleSetTags, directStrat, needDirectResolve, localSuffixes)...)
			}
			if strings.EqualFold(settings.ResolvedDefaultOutbound, "direct") && len(localSuffixes) > 0 {
				routeRules = append(routeRules, localResolve(localSuffixes))
			}
		} else if isDirectOnly && needDirectResolve && settings.BypassLanInCore {
			// The DNS router already sends local suffixes to dns-local.
			resolveRule := map[string]any{"action": "resolve"}
			if directStrat != "" {
				resolveRule["strategy"] = directStrat
			}
			routeRules = append(routeRules, resolveRule)
		} else if isDirectOnly && len(localSuffixes) > 0 {
			routeRules = append(routeRules, localResolve(localSuffixes))
		}
	}

	finalOutbound := compiled.FinalOutbound
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		ref := settings.ResolvedDefaultOutbound
		switch {
		case strings.EqualFold(ref, "direct"):
			finalOutbound = "direct"
		case strings.EqualFold(ref, "block"):
			// A reject action is terminal and does not require a legacy block outbound.
			routeRules = append(routeRules, map[string]any{"action": "reject", "no_drop": true})
		case strings.HasPrefix(ref, "pg:"), strings.HasPrefix(ref, "node:"):
			finalOutbound = compiled.RuleOutboundMap[ref]
			if finalOutbound == "" ||
				(strings.HasPrefix(ref, "pg:") && finalOutbound != strings.TrimPrefix(ref, "pg:")) ||
				(strings.HasPrefix(ref, "node:") && ref != fmt.Sprintf("node:%d", compiled.TagToProfileID[finalOutbound])) {
				return nil, fmt.Errorf("unresolved configuration final outbound")
			}
		}
		effectiveRuleMap := compiled.RuleOutboundMap
		if settings.Tailscale.Enabled && resolvedTsTag != TailscaleEndpointTag {
			cloned := make(map[string]string, len(compiled.RuleOutboundMap)+1)
			for k, v := range compiled.RuleOutboundMap {
				if strings.EqualFold(strings.TrimSpace(k), TailscaleEndpointTag) {
					cloned[k] = resolvedTsTag
				} else {
					cloned[k] = v
				}
			}
			effectiveRuleMap = cloned
		}
		effectiveFinal := finalOutbound
		if strings.EqualFold(ref, "block") {
			effectiveFinal = "block"
		}
		rsWarnings, err := validateRuleSetDependencies(enabledRules, activeRuleSetTags, effectiveFinal, compiled.PrimaryTag, effectiveRuleMap)
		if err != nil {
			return nil, err
		}
		compiled.Warnings = append(compiled.Warnings, rsWarnings...)
	}
	routeObj := map[string]any{
		"auto_detect_interface":   true,
		"find_process":            true,
		"default_domain_resolver": defaultResolver,
		"final":                   finalOutbound,
		"rules":                   routeRules,
	}

	if len(activeRuleSetOrder) > 0 {
		rsArr := make([]any, 0, len(activeRuleSetOrder))
		for _, tag := range activeRuleSetOrder {
			rsPath := normalizedPaths[tag]
			// Only disposable validation previews can supply deferred paths.
			if rsPath == DeferredRuleSetPath {
				rsArr = append(rsArr, map[string]any{"type": "inline", "tag": tag, "rules": []any{map[string]any{"domain": []string{"preview.invalid"}}}})
				continue
			}
			rsFormat := "binary"
			if strings.HasSuffix(strings.ToLower(rsPath), ".json") {
				rsFormat = "source"
			}
			rsArr = append(rsArr, map[string]any{
				"type":   "local",
				"tag":    tag,
				"format": rsFormat,
				"path":   rsPath,
			})
		}
		routeObj["rule_set"] = rsArr
	}

	root["route"] = routeObj
	raw, err := json.MarshalIndent(root, "", "  ")
	if err != nil {
		return nil, err
	}
	return &RuntimeBuildOutput{
		OutboundMode:      settings.OutboundMode,
		ConfigJSON:        string(raw),
		PrimaryTag:        compiled.PrimaryTag,
		DesiredSelections: compiled.DesiredSelections,
		TagToProfileID:    compiled.TagToProfileID,
		MultiGroupMode:    compiled.MultiGroupMode,
		Warnings:          compiled.Warnings,
	}, nil
}

// ApplyOverridesToRuntimeBuild layers subscription static hosts and user OverrideJson (prepend/append
// rules, hosts, DNS overrides, and RFC 7396 JSON Merge Patch) onto built.ConfigJSON with strict node checks.
func ApplyOverridesToRuntimeBuild(built *RuntimeBuildOutput, overrideJson string, subHostsJson string) error {
	return ApplyOverridesToRuntimeBuildWithOptions(built, overrideJson, subHostsJson, false)
}

// ApplyOverridesToRuntimeBuildWithOptions applies overrides and optionally degrades rules/MATCH
// targeting externally deleted node:<id> profiles to fail-closed reject/block with warnings.
func ApplyOverridesToRuntimeBuildWithOptions(built *RuntimeBuildOutput, overrideJson string, subHostsJson string, allowMissingNodes bool) error {
	if built == nil {
		return nil
	}
	var cfg override.Config
	if strings.TrimSpace(overrideJson) != "" {
		if err := json.Unmarshal([]byte(overrideJson), &cfg); err != nil {
			return fmt.Errorf("invalid override config JSON: %w", err)
		}
	}
	var subHosts map[string][]string
	if strings.TrimSpace(subHostsJson) != "" {
		_ = json.Unmarshal([]byte(subHostsJson), &subHosts)
	}
	patched, warns, err := override.ApplyForModeWithOptions(
		built.ConfigJSON,
		cfg,
		subHosts,
		built.PrimaryTag,
		built.OutboundMode,
		override.ApplyOptions{AllowMissingNodeTargets: allowMissingNodes},
	)
	if err != nil {
		return err
	}
	built.ConfigJSON = patched
	built.Warnings = append(built.Warnings, warns...)
	return nil
}

// BuildBatchUrlTestConfigWithTopology expands multi-hop CHAIN and per-node detourRef dependencies
// when batch-testing profiles (while staying lightweight for plain nodes).
func BuildBatchUrlTestConfigWithTopology(
	targets []model.ProxyProfile,
	allProfiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	settings model.AppSettings,
) (string, error) {
	cfg, _, err := BuildBatchUrlTestConfigWithTopologyDetailed(targets, allProfiles, policyGroups, settings)
	return cfg, err
}

// BuildBatchUrlTestConfigWithTopologyDetailed expands multi-hop CHAIN and per-node detourRef
// dependencies while preserving per-target compilation errors instead of silently dropping targets.
func BuildBatchUrlTestConfigWithTopologyDetailed(
	targets []model.ProxyProfile,
	allProfiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	settings model.AppSettings,
) (string, map[int64]error, error) {
	hasChainOrDetour := false
	for _, p := range targets {
		if p.Protocol == model.ProtocolChain || p.Config.Protocol == model.ProtocolChain || strings.TrimSpace(p.Config.DetourRef) != "" {
			hasChainOrDetour = true
			break
		}
	}
	if !hasChainOrDetour {
		// The fast path bypasses the topology compiler. Apply the same node
		// checks before building transport options or starting a shared box.
		valid := make([]model.ProxyProfile, 0, len(targets))
		failures := make(map[int64]error)
		var firstErr error
		for _, p := range targets {
			if err := topology.CompatibilityError(p.Config.TopologyConfig()); err != nil {
				failures[p.ID] = err
				if firstErr == nil {
					firstErr = err
				}
				continue
			}
			valid = append(valid, p)
		}
		if len(valid) == 0 && firstErr != nil {
			return "", failures, firstErr
		}
		cfg, err := BuildBatchUrlTestConfig(valid, settings)
		return cfg, failures, err
	}

	resolvedTestGroupID := settings.SelectedGroupId
	if resolvedTestGroupID <= 0 && len(allProfiles) > 0 {
		resolvedTestGroupID = allProfiles[0].GroupID
	}
	topoProfiles := TopologyProfiles(allProfiles)
	allTopoGroups := TopologyPolicyGroups(policyGroups)
	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)
	batchCompiler := topology.NewBatchUrlTestCompiler(topoProfiles, allTopoGroups, serverStrat, settings.UrlTestUrl)

	seenTag := map[string]bool{}
	var outbounds []any
	var endpoints []any
	extraNodeDns := map[string][]string{}
	dnsTagByAddr := map[string]string{}
	compileErrors := map[int64]error{}
	var firstErr error

	for _, p := range targets {
		if p.Config.Protocol == model.ProtocolCustom {
			continue
		}
		targetSubID := p.GroupID
		if targetSubID <= 0 {
			targetSubID = resolvedTestGroupID
		}
		tag := fmt.Sprintf("node-%d", p.ID)
		res, err := batchCompiler.CompileTarget(p.ID, tag, targetSubID)
		if err != nil {
			compileErrors[p.ID] = err
			if firstErr == nil {
				firstErr = fmt.Errorf("profile %q: %w", p.Name, err)
			}
			continue
		}
		// Deduplicate per-node DNS servers across the batch by address and remap local
		// "dns-node*" tags on both outbounds and endpoints so distinct servers never overwrite each other.
		var tagRemap map[string]string
		if len(res.NodeDnsServers) > 0 {
			localTags := make([]string, 0, len(res.NodeDnsServers))
			for k := range res.NodeDnsServers {
				localTags = append(localTags, k)
			}
			sort.Strings(localTags)
			tagRemap = make(map[string]string, len(localTags))
			for _, localTag := range localTags {
				servers := res.NodeDnsServers[localTag]
				addr := strings.Join(servers, "\x00")
				if addr == "" {
					continue
				}
				batchTag, exists := dnsTagByAddr[addr]
				if !exists {
					if len(dnsTagByAddr) == 0 {
						batchTag = "dns-node"
					} else {
						batchTag = fmt.Sprintf("dns-node-%d", len(dnsTagByAddr)+1)
					}
					dnsTagByAddr[addr] = batchTag
					extraNodeDns[batchTag] = servers
				}
				tagRemap[localTag] = batchTag
			}
		}
		for _, ob := range res.Outbounds {
			t, _ := ob["tag"].(string)
			if t == "" || seenTag[t] {
				continue
			}
			seenTag[t] = true
			rewriteDomainResolverTag(ob, tagRemap)
			outbounds = append(outbounds, ob)
		}
		for _, ep := range res.Endpoints {
			t, _ := ep["tag"].(string)
			if t == "" || seenTag[t] {
				continue
			}
			seenTag[t] = true
			rewriteDomainResolverTag(ep, tagRemap)
			endpoints = append(endpoints, ep)
		}
	}
	if len(outbounds) == 0 && len(endpoints) == 0 && firstErr != nil {
		return "", compileErrors, firstErr
	}
	outbounds = append(outbounds, map[string]any{
		"type": "direct",
		"tag":  "direct",
	})

	defaultRes := any("dns-direct")
	if serverStrat != "" {
		defaultRes = map[string]any{
			"server":   "dns-direct",
			"strategy": serverStrat,
		}
	}

	root := map[string]any{
		"log": map[string]any{
			"level":     "error",
			"timestamp": false,
		},
		"dns":       buildDnsObject(settings, nil, false, false, nil, extraNodeDns, false, false),
		"outbounds": outbounds,
		"route": map[string]any{
			"auto_detect_interface":   false,
			"default_domain_resolver": defaultRes,
			"final":                   "direct",
		},
	}
	if len(endpoints) > 0 {
		root["endpoints"] = endpoints
	}
	raw, err := json.Marshal(root)
	if err != nil {
		return "", compileErrors, err
	}
	return string(raw), compileErrors, nil
}

func rewriteDomainResolverTag(obj map[string]any, tagRemap map[string]string) {
	if obj == nil || len(tagRemap) == 0 {
		return
	}
	dr, ok := obj["domain_resolver"]
	if !ok || dr == nil {
		return
	}
	switch v := dr.(type) {
	case string:
		if mapped, exists := tagRemap[v]; exists && mapped != v {
			obj["domain_resolver"] = mapped
		}
	case map[string]any:
		if srv, ok := v["server"].(string); ok {
			if mapped, exists := tagRemap[srv]; exists && mapped != srv {
				cloned := make(map[string]any, len(v))
				for k, val := range v {
					cloned[k] = val
				}
				cloned["server"] = mapped
				obj["domain_resolver"] = cloned
			}
		}
	}
}
