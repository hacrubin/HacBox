package config

import (
	"encoding/json"
	"fmt"
	"runtime"
	"sort"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

// RuntimeBuildOutput carries the compiled sing-box JSON together with resolved group metadata
// needed by core-daemon after starting the instance.
type RuntimeBuildOutput struct {
	ConfigJSON        string
	PrimaryTag        string
	DesiredSelections map[string]string
	TagToProfileID    map[string]int64
	MultiGroupMode    bool
	Warnings          []string
}

func toTopologyConfig(c model.ProxyConfig) topology.ProxyConfig {
	return topology.ProxyConfig{
		Protocol:                 string(c.Protocol),
		Server:                   c.Server,
		ServerPort:               c.ServerPort,
		UUID:                     c.UUID,
		Password:                 c.Password,
		Username:                 c.Username,
		Method:                   c.Method,
		AlterID:                  c.AlterID,
		Security:                 c.Security,
		Flow:                     c.Flow,
		PacketEncoding:           c.PacketEncoding,
		Plugin:                   c.Plugin,
		PluginOpts:               c.PluginOpts,
		Transport:                c.Transport,
		TransportPath:            c.TransportPath,
		TransportHost:            c.TransportHost,
		GrpcServiceName:          c.GrpcServiceName,
		XhttpMode:                c.XhttpMode,
		XhttpExtra:               c.XhttpExtra,
		VlessEncryption:          c.VlessEncryption,
		WsEarlyData:              c.WsEarlyData,
		WsEarlyDataHeader:        c.WsEarlyDataHeader,
		WgAmnezia:                c.WgAmnezia,
		RealmUrl:                 c.RealmUrl,
		RealmId:                  c.RealmId,
		RealmToken:               c.RealmToken,
		RealmStun:                c.RealmStun,
		RealmIpVersion:           c.RealmIpVersion,
		OcFlavor:                 c.OcFlavor,
		OcPath:                   c.OcPath,
		OcAuthGroup:              c.OcAuthGroup,
		OcCookie:                 c.OcCookie,
		OcNoUdp:                  c.OcNoUdp,
		OcFingerprint:            c.OcFingerprint,
		OcCa:                     c.OcCa,
		OcCertificate:            c.OcCertificate,
		OcKey:                    c.OcKey,
		TlsEnabled:               c.TlsEnabled,
		Sni:                      c.Sni,
		Alpn:                     c.Alpn,
		AllowInsecure:            c.AllowInsecure,
		TlsCertificate:           c.TlsCertificate,
		UtlsFingerprint:          c.UtlsFingerprint,
		RealityEnabled:           c.RealityEnabled,
		RealityPublicKey:         c.RealityPublicKey,
		RealityShortId:           c.RealityShortId,
		EchEnabled:               c.EchEnabled,
		EchConfig:                c.EchConfig,
		EchQueryServerName:       c.EchQueryServerName,
		MuxEnabled:               c.MuxEnabled,
		MuxProtocol:              c.MuxProtocol,
		MuxMaxConnections:        c.MuxMaxConnections,
		MuxMinStreams:            c.MuxMinStreams,
		MuxMaxStreams:            c.MuxMaxStreams,
		MuxPadding:               c.MuxPadding,
		NaiveQuic:                c.NaiveQuic,
		NaiveUot:                 c.NaiveUot,
		NaiveInsecureConcurrency: c.NaiveInsecureConcurrency,
		SocksVersion:             c.SocksVersion,
		UpMbps:                   c.UpMbps,
		DownMbps:                 c.DownMbps,
		ObfsType:                 c.ObfsType,
		ObfsPassword:             c.ObfsPassword,
		ServerPorts:              c.ServerPorts,
		HopInterval:              c.HopInterval,
		IdleSessionCheckInterval: c.IdleSessionCheckInterval,
		IdleSessionTimeout:       c.IdleSessionTimeout,
		MinIdleSession:           c.MinIdleSession,
		ProtocolVersion:          c.ProtocolVersion,
		SshPrivateKey:            c.SshPrivateKey,
		SshPrivateKeyPassphrase:  c.SshPrivateKeyPassphrase,
		SshHostKey:               c.SshHostKey,
		SshClientVersion:         c.SshClientVersion,
		SnellUserKey:             c.SnellUserKey,
		SnellReuse:               c.SnellReuse,
		SnellMode:                c.SnellMode,
		CongestionControl:        c.CongestionControl,
		UdpRelayMode:             c.UdpRelayMode,
		ZeroRttHandshake:         c.ZeroRttHandshake,
		WgPrivateKey:             c.WgPrivateKey,
		WgPeerPublicKey:          c.WgPeerPublicKey,
		WgPreSharedKey:           c.WgPreSharedKey,
		WgLocalAddresses:         c.WgLocalAddresses,
		WgReserved:               c.WgReserved,
		WgMtu:                    c.WgMtu,
		SsrProtocol:              c.SsrProtocol,
		SsrProtocolParam:         c.SsrProtocolParam,
		SsrObfs:                  c.SsrObfs,
		SsrObfsParam:             c.SsrObfsParam,
		JuicityPinnedCertSha256:  c.JuicityPinnedCertSha256,
		MieruPortRange:           c.MieruPortRange,
		MieruTransport:           c.MieruTransport,
		MieruMultiplexing:        c.MieruMultiplexing,
		MieruHandshakeMode:       c.MieruHandshakeMode,
		MieruTrafficPattern:      c.MieruTrafficPattern,
		MieruMtu:                 c.MieruMtu,
		MieruDialerProtocol:      c.MieruDialerProtocol,
		MieruDialerHost:          c.MieruDialerHost,
		MieruDialerPort:          c.MieruDialerPort,
		MieruDialerUdpAssociate:  c.MieruDialerUdpAssociate,
		MieruDialerUsername:      c.MieruDialerUsername,
		MieruDialerPassword:      c.MieruDialerPassword,
		TrustTunnelQuic:          c.TrustTunnelQuic,
		TrustTunnelHealthCheck:   c.TrustTunnelHealthCheck,
		MasquePrivateKey:         c.MasquePrivateKey,
		MasquePublicKey:          c.MasquePublicKey,
		MasqueLocalAddresses:     c.MasqueLocalAddresses,
		MasqueUri:                c.MasqueUri,
		MasqueMtu:                c.MasqueMtu,
		OvpnMode:                 c.OvpnMode,
		OvpnNetwork:              c.OvpnNetwork,
		OvpnCaCert:               c.OvpnCaCert,
		OvpnPeerFingerprints:     c.OvpnPeerFingerprints,
		OvpnClientCert:           c.OvpnClientCert,
		OvpnClientKey:            c.OvpnClientKey,
		OvpnStaticKey:            c.OvpnStaticKey,
		OvpnTlsCryptType:         c.OvpnTlsCryptType,
		OvpnTlsCryptKey:          c.OvpnTlsCryptKey,
		OvpnKeyDirection:         c.OvpnKeyDirection,
		OvpnCipher:               c.OvpnCipher,
		OvpnDataCiphers:          c.OvpnDataCiphers,
		OvpnAuth:                 c.OvpnAuth,
		OvpnLocalAddresses:       c.OvpnLocalAddresses,
		OvpnMtu:                  c.OvpnMtu,
		ServerDns:                c.ServerDns,
		ServerDnsFallbacks:       c.ServerDnsFallbacks,
		RawSingBoxJson:           c.RawSingBoxJson,
		DetourRef:                c.DetourRef,
		ChainHops:                c.ChainHops,
		SourceProvider:           c.SourceProvider,
		SourceName:               c.SourceName,
	}
}

func toTopologyProfiles(profiles []model.ProxyProfile) []topology.ProfileInput {
	out := make([]topology.ProfileInput, len(profiles))
	for i, p := range profiles {
		proto := string(p.Protocol)
		if proto == "" {
			proto = string(p.Config.Protocol)
		}
		out[i] = topology.ProfileInput{
			ID:         p.ID,
			GroupID:    p.GroupID,
			Name:       p.Name,
			Protocol:   proto,
			Config:     toTopologyConfig(p.Config),
			OrderIndex: p.OrderIndex,
		}
	}
	return out
}

func toTopologyPolicyGroups(groups []model.PolicyGroup) []topology.PolicyGroupInput {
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

	if !isDirectOnly && !usePolicyGroups {
		for _, p := range profiles {
			if p.ID == activeProfileID && p.Config.Protocol == model.ProtocolCustom && strings.TrimSpace(p.Config.RawSingBoxJson) != "" {
				return &RuntimeBuildOutput{
					ConfigJSON: p.Config.RawSingBoxJson,
					PrimaryTag: "proxy",
				}, nil
			}
		}
	}

	var enabledRules []model.RoutingRule
	var ruleOutbounds []string
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		for _, r := range rules {
			if r.Enabled {
				enabledRules = append(enabledRules, r)
				ruleOutbounds = append(ruleOutbounds, r.Outbound)
			}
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

	topoGroups := toTopologyPolicyGroups(policyGroups)
	allTopoGroups := toTopologyPolicyGroups(allPolicyGroups)
	var ovCfg override.Config
	if strings.TrimSpace(settings.OverrideJson) != "" {
		if json.Unmarshal([]byte(settings.OverrideJson), &ovCfg) == nil && ovCfg.Enabled {
			topoGroups = override.ApplyToPolicyGroups(topoGroups, ovCfg)
		}
	}

	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:      activeProfileID,
		ActiveGroupID:        resolvedActiveGroupID,
		Profiles:             toTopologyProfiles(profiles),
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
		if r.Enabled &&
			strings.EqualFold(r.Outbound, "block") &&
			strings.EqualFold(strings.TrimSpace(r.Network), "udp") &&
			containsToken(SplitTokens(r.Ports), "443") {
			blockQuicEnabled = true
			break
		}
	}

	activeRuleSetTags := make(map[string]bool)
	activeRuleSetOrder := make([]string, 0, len(ruleSetPaths))
	for _, r := range enabledRules {
		for _, tag := range SplitTokens(r.RuleSets) {
			if _, ok := ruleSetPaths[tag]; ok && !activeRuleSetTags[tag] {
				activeRuleSetTags[tag] = true
				activeRuleSetOrder = append(activeRuleSetOrder, tag)
			}
		}
	}

	useFakeIp := settings.EnableFakeDns && settings.TunEnabled && !isDirectOnly
	hostIPv6 := HasHostGlobalIPv6()
	tunIPv6 := EffectiveTunIPv6(settings.Ipv6Mode, hostIPv6)
	directIPv6 := EffectiveDirectIPv6(settings.Ipv6Mode, hostIPv6)
	clientInbounds := runtimeClientInbounds(settings.TunEnabled)

	root := map[string]any{
		"log": map[string]any{
			"level":     "info",
			"timestamp": false,
		},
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

	root["dns"] = buildDnsObjectWithOptions(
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
	)

	inbounds := []any{}
	if settings.TunEnabled {
		addrs := []string{"172.19.0.1/30"}
		if tunIPv6 {
			addrs = append(addrs, "fdfe:dcba:9877::1/126")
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
		if runtime.GOOS == "windows" {
			tunObj["interface_name"] = "HacBoxTUN"
		}
		if settings.BypassLan {
			excludes := []string{
				"10.0.0.0/8",
				"100.64.0.0/10",
				"169.254.0.0/16",
				"172.16.0.0/15",
				"172.18.0.0/16",
				"172.20.0.0/14",
				"172.24.0.0/13",
				"192.168.0.0/16",
				"224.0.0.0/4",
			}
			if tunIPv6 {
				excludes = append(excludes, "fe80::/10", "ff00::/8")
			}
			tunObj["route_exclude_address"] = excludes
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

	if len(compiled.Endpoints) > 0 {
		eps := make([]any, len(compiled.Endpoints))
		for i, e := range compiled.Endpoints {
			eps[i] = e
		}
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

	if settings.PerAppEnabled && !isDirectOnly {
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
		if strings.EqualFold(settings.OutboundMode, "RULE") {
			for _, r := range enabledRules {
				mapped := r
				if target, ok := compiled.RuleOutboundMap[r.Outbound]; ok && target != "" {
					mapped.Outbound = target
				} else if strings.EqualFold(strings.TrimSpace(r.Outbound), "proxy") {
					mapped.Outbound = compiled.PrimaryTag
				}
				routeRules = append(routeRules, buildRouteRulesWithDirectResolve(mapped, activeRuleSetTags, directStrat, needDirectResolve)...)
			}
		} else if isDirectOnly && needDirectResolve && settings.BypassLanInCore {
			resolveRule := map[string]any{"action": "resolve"}
			if directStrat != "" {
				resolveRule["strategy"] = directStrat
			}
			routeRules = append(routeRules, resolveRule)
		}
	}

	routeObj := map[string]any{
		"auto_detect_interface":   true,
		"find_process":            true,
		"default_domain_resolver": defaultResolver,
		"final":                   compiled.FinalOutbound,
		"rules":                   routeRules,
	}

	if len(activeRuleSetOrder) > 0 {
		rsArr := make([]any, 0, len(activeRuleSetOrder))
		for _, tag := range activeRuleSetOrder {
			rsArr = append(rsArr, map[string]any{
				"type":   "local",
				"tag":    tag,
				"format": "binary",
				"path":   ruleSetPaths[tag],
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
		ConfigJSON:        string(raw),
		PrimaryTag:        compiled.PrimaryTag,
		DesiredSelections: compiled.DesiredSelections,
		TagToProfileID:    compiled.TagToProfileID,
		MultiGroupMode:    compiled.MultiGroupMode,
		Warnings:          compiled.Warnings,
	}, nil
}

// ApplyOverridesToRuntimeBuild layers subscription static hosts and user OverrideJson (prepend/append
// rules, hosts, DNS overrides, and RFC 7396 JSON Merge Patch) onto built.ConfigJSON.
func ApplyOverridesToRuntimeBuild(built *RuntimeBuildOutput, overrideJson string, subHostsJson string) error {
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
	patched, warns, err := override.ApplyToSingBoxJSON(built.ConfigJSON, cfg, subHosts, built.PrimaryTag)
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
		cfg, err := BuildBatchUrlTestConfig(targets, settings)
		return cfg, nil, err
	}

	resolvedTestGroupID := settings.SelectedGroupId
	if resolvedTestGroupID <= 0 && len(allProfiles) > 0 {
		resolvedTestGroupID = allProfiles[0].GroupID
	}
	topoProfiles := toTopologyProfiles(allProfiles)
	allTopoGroups := toTopologyPolicyGroups(policyGroups)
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
