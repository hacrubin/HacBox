package rpc

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

func fromTopologyProxyConfig(c topology.ProxyConfig) model.ProxyConfig {
	return model.ProxyConfig{
		Protocol:                 model.ProxyProtocol(c.Protocol),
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
		RawSingBoxJson:           c.RawSingBoxJson,
		DetourRef:                c.DetourRef,
		ChainHops:                c.ChainHops,
	}
}

func (s *Server) groupProfiles(groupID int64) []model.ProxyProfile {
	all := s.store.Profiles()
	out := make([]model.ProxyProfile, 0)
	for _, p := range all {
		if p.GroupID == groupID {
			out = append(out, p)
		}
	}
	return out
}

func profilesContentEqual(existing, incoming []model.ProxyProfile) bool {
	if len(existing) != len(incoming) {
		return false
	}
	type cmp struct {
		Name     string              `json:"name"`
		Protocol model.ProxyProtocol `json:"protocol"`
		Config   model.ProxyConfig   `json:"config"`
	}
	for i := range existing {
		a, errA := json.Marshal(cmp{Name: existing[i].Name, Protocol: existing[i].Protocol, Config: existing[i].Config})
		b, errB := json.Marshal(cmp{Name: incoming[i].Name, Protocol: incoming[i].Protocol, Config: incoming[i].Config})
		if errA != nil || errB != nil || string(a) != string(b) {
			return false
		}
	}
	return true
}

func fullConfigArtifactsEqual(
	existingPGs, incomingPGs []model.PolicyGroup,
	existingRules, incomingRules []model.RoutingRule,
	existingHosts, incomingHosts string,
) bool {
	if strings.TrimSpace(existingHosts) != strings.TrimSpace(incomingHosts) {
		return false
	}
	if len(existingPGs) != len(incomingPGs) || len(existingRules) != len(incomingRules) {
		return false
	}
	type pgCmp struct {
		Tag             string   `json:"tag"`
		Type            string   `json:"type"`
		MemberRefs      []string `json:"memberRefs"`
		SourceGroupIds  []int64  `json:"sourceGroupIds"`
		IncludeAllNodes bool     `json:"includeAllNodes"`
		IncludeRegex    string   `json:"includeRegex"`
		ExcludeRegex    string   `json:"excludeRegex"`
		URL             string   `json:"url"`
		IntervalSec     int      `json:"intervalSec"`
		ToleranceMs     int      `json:"toleranceMs"`
		IdleTimeoutSec  int      `json:"idleTimeoutSec"`
		Hidden          bool     `json:"hidden"`
	}
	normStrs := func(in []string) []string {
		if len(in) == 0 {
			return []string{}
		}
		return in
	}
	normInt64s := func(in []int64) []int64 {
		if len(in) == 0 {
			return []int64{}
		}
		return in
	}
	for i := range existingPGs {
		a, errA := json.Marshal(pgCmp{
			Tag: existingPGs[i].Tag, Type: existingPGs[i].Type,
			MemberRefs: normStrs(existingPGs[i].MemberRefs), SourceGroupIds: normInt64s(existingPGs[i].SourceGroupIds),
			IncludeAllNodes: existingPGs[i].IncludeAllNodes, IncludeRegex: existingPGs[i].IncludeRegex,
			ExcludeRegex: existingPGs[i].ExcludeRegex, URL: existingPGs[i].URL,
			IntervalSec: existingPGs[i].IntervalSec, ToleranceMs: existingPGs[i].ToleranceMs,
			IdleTimeoutSec: existingPGs[i].IdleTimeoutSec, Hidden: existingPGs[i].Hidden,
		})
		b, errB := json.Marshal(pgCmp{
			Tag: incomingPGs[i].Tag, Type: incomingPGs[i].Type,
			MemberRefs: normStrs(incomingPGs[i].MemberRefs), SourceGroupIds: normInt64s(incomingPGs[i].SourceGroupIds),
			IncludeAllNodes: incomingPGs[i].IncludeAllNodes, IncludeRegex: incomingPGs[i].IncludeRegex,
			ExcludeRegex: incomingPGs[i].ExcludeRegex, URL: incomingPGs[i].URL,
			IntervalSec: incomingPGs[i].IntervalSec, ToleranceMs: incomingPGs[i].ToleranceMs,
			IdleTimeoutSec: incomingPGs[i].IdleTimeoutSec, Hidden: incomingPGs[i].Hidden,
		})
		if errA != nil || errB != nil || string(a) != string(b) {
			return false
		}
	}
	type ruleCmp struct {
		Name           string `json:"name"`
		Enabled        bool   `json:"enabled"`
		Domains        string `json:"domains"`
		DomainSuffixes string `json:"domainSuffixes"`
		DomainKeywords string `json:"domainKeywords"`
		IpCidrs        string `json:"ipCidrs"`
		Ports          string `json:"ports"`
		ProcessNames   string `json:"processNames"`
		Packages       string `json:"packages"`
		Network        string `json:"network"`
		RuleSets       string `json:"ruleSets"`
		Outbound       string `json:"outbound"`
	}
	for i := range existingRules {
		a, errA := json.Marshal(ruleCmp{
			Name: existingRules[i].Name, Enabled: existingRules[i].Enabled,
			Domains: existingRules[i].Domains, DomainSuffixes: existingRules[i].DomainSuffixes,
			DomainKeywords: existingRules[i].DomainKeywords, IpCidrs: existingRules[i].IpCidrs,
			Ports: existingRules[i].Ports, ProcessNames: existingRules[i].ProcessNames,
			Packages: existingRules[i].Packages, Network: existingRules[i].Network,
			RuleSets: existingRules[i].RuleSets, Outbound: existingRules[i].Outbound,
		})
		b, errB := json.Marshal(ruleCmp{
			Name: incomingRules[i].Name, Enabled: incomingRules[i].Enabled,
			Domains: incomingRules[i].Domains, DomainSuffixes: incomingRules[i].DomainSuffixes,
			DomainKeywords: incomingRules[i].DomainKeywords, IpCidrs: incomingRules[i].IpCidrs,
			Ports: incomingRules[i].Ports, ProcessNames: incomingRules[i].ProcessNames,
			Packages: incomingRules[i].Packages, Network: incomingRules[i].Network,
			RuleSets: incomingRules[i].RuleSets, Outbound: incomingRules[i].Outbound,
		})
		if errA != nil || errB != nil || string(a) != string(b) {
			return false
		}
	}
	return true
}

// applyFullSubscriptionBody parses a Clash/Mihomo YAML or native sing-box JSON document via core-shared,
// optionally fetches remote proxy-providers, persists nodes with resolved dialer-proxy refs, and
// stores subscription-scoped policy groups, routing rules, and static DNS hosts without touching user rows.
func (s *Server) applyFullSubscriptionBody(
	ctx context.Context,
	grp model.ProxyGroup,
	rawBody string,
	proxyPort int,
	isRefresh bool,
	verifyBeforeWrite func() error,
) (int, int, int, []string, bool, error) {
	bundle, err := subscription.ParseFullConfig(rawBody)
	if err != nil || bundle == nil {
		return 0, 0, 0, nil, false, err
	}
	if len(bundle.ProxyProviders) > 0 {
		subscription.FetchAndMergeProxyProviders(ctx, bundle, proxyPort, grp.UserAgent)
	}
	if verifyBeforeWrite != nil {
		if err := verifyBeforeWrite(); err != nil {
			return 0, 0, 0, bundle.Warnings, true, err
		}
	}
	existingProfiles := s.groupProfiles(grp.ID)
	if len(bundle.ProviderFetchFailures) > 0 {
		if len(bundle.Proxies) == 0 || (isRefresh && len(existingProfiles) > 0) {
			return 0, 0, 0, bundle.Warnings, true, fmt.Errorf(
				"proxy-provider fetch failed (%s); existing nodes preserved",
				strings.Join(bundle.ProviderFetchFailures, ", "),
			)
		}
	}
	if len(bundle.Proxies) == 0 && len(bundle.PolicyGroups) == 0 {
		return 0, 0, 0, bundle.Warnings, false, nil
	}

	profiles := make([]model.ProxyProfile, 0, len(bundle.Proxies))
	for _, p := range bundle.Proxies {
		cfg := fromTopologyProxyConfig(p.Config)
		profiles = append(profiles, model.ProxyProfile{
			GroupID:  grp.ID,
			Name:     p.Name,
			Protocol: cfg.Protocol,
			Config:   cfg,
		})
	}

	groupTags := make(map[string]bool, len(bundle.PolicyGroups))
	for _, pg := range bundle.PolicyGroups {
		groupTags[pg.Tag] = true
	}

	// Fast no-op check on refresh: if incoming profiles + resolved detours + policy groups + rules + hosts
	// are identical to existing persisted state, keep existing profile IDs untouched so live policy/chain
	// outbound tags stay in sync and the running core does not need to restart.
	if isRefresh && len(existingProfiles) == len(profiles) {
		existingNameToID := make(map[string]int64, len(existingProfiles))
		for _, ep := range existingProfiles {
			existingNameToID[ep.Name] = ep.ID
		}
		candidateProfiles := make([]model.ProxyProfile, len(profiles))
		copy(candidateProfiles, profiles)
		for i, bp := range bundle.Proxies {
			if bp.DialerProxyName == "" {
				continue
			}
			ref := subscription.NormalizeTargetRef(bp.DialerProxyName, groupTags, existingNameToID)
			if ref != "proxy" && ref != "direct" && ref != "block" {
				candidateProfiles[i].Config.DetourRef = ref
			}
		}
		if profilesContentEqual(existingProfiles, candidateProfiles) {
			candPGs := buildImportedPolicyGroups(grp.ID, bundle.PolicyGroups, groupTags, existingNameToID)
			candRules := buildImportedRules(grp.ID, bundle.Rules, groupTags, existingNameToID)
			candHosts := marshalHostsJSON(bundle.Hosts)
			var ownedPGs []model.PolicyGroup
			for _, pg := range s.store.PolicyGroups() {
				if pg.OriginGroupId == grp.ID {
					ownedPGs = append(ownedPGs, pg)
				}
			}
			var ownedRules []model.RoutingRule
			for _, r := range s.store.Rules() {
				if r.OriginGroupId == grp.ID {
					ownedRules = append(ownedRules, r)
				}
			}
			if fullConfigArtifactsEqual(ownedPGs, candPGs, ownedRules, candRules, grp.HostsJson, candHosts) {
				return len(existingProfiles), len(ownedPGs), len(ownedRules), bundle.Warnings, true, nil
			}
		}
	}

	added, err := s.store.ReplaceGroupProfiles(grp.ID, profiles)
	if err != nil {
		return 0, 0, 0, bundle.Warnings, true, err
	}

	nameToID := make(map[string]int64, len(added))
	for _, ap := range added {
		nameToID[ap.Name] = ap.ID
	}

	// Resolve dialer-proxy / detour names to canonical node:<id> or pg:<tag> refs
	for i, bp := range bundle.Proxies {
		if bp.DialerProxyName == "" || i >= len(added) {
			continue
		}
		ref := subscription.NormalizeTargetRef(bp.DialerProxyName, groupTags, nameToID)
		if ref != "proxy" && ref != "direct" && ref != "block" {
			prof := added[i]
			prof.Config.DetourRef = ref
			_, _ = s.store.SaveProfile(prof)
		}
	}

	importedPGs := buildImportedPolicyGroups(grp.ID, bundle.PolicyGroups, groupTags, nameToID)
	importedRules := buildImportedRules(grp.ID, bundle.Rules, groupTags, nameToID)
	hostsJson := marshalHostsJSON(bundle.Hosts)

	if err := s.store.ReplaceSubscriptionFullConfig(grp.ID, importedPGs, importedRules, hostsJson); err != nil {
		return len(added), 0, 0, bundle.Warnings, true, err
	}
	return len(added), len(importedPGs), len(importedRules), bundle.Warnings, true, nil
}

func buildImportedPolicyGroups(
	groupID int64,
	parsed []subscription.ParsedPolicyGroup,
	groupTags map[string]bool,
	nameToID map[string]int64,
) []model.PolicyGroup {
	importedPGs := make([]model.PolicyGroup, 0, len(parsed))
	for i, pg := range parsed {
		refs := make([]string, 0, len(pg.Members))
		for _, m := range pg.Members {
			r := subscription.NormalizeTargetRef(m, groupTags, nameToID)
			if r != "" {
				refs = append(refs, r)
			}
		}
		var srcIDs []int64
		if pg.IncludeAllNodes || len(refs) == 0 {
			srcIDs = []int64{groupID}
		}
		iv := pg.IntervalSec
		if iv <= 0 {
			iv = 600
		}
		tol := pg.ToleranceMs
		if tol <= 0 {
			tol = 50
		}
		importedPGs = append(importedPGs, model.PolicyGroup{
			Tag:             pg.Tag,
			Type:            pg.Type,
			MemberRefs:      refs,
			SourceGroupIds:  srcIDs,
			IncludeAllNodes: pg.IncludeAllNodes,
			IncludeRegex:    pg.IncludeRegex,
			ExcludeRegex:    pg.ExcludeRegex,
			URL:             pg.URL,
			IntervalSec:     iv,
			ToleranceMs:     tol,
			IdleTimeoutSec:  1800,
			Hidden:          pg.Hidden,
			OrderIndex:      i,
			OriginGroupId:   groupID,
		})
	}
	return importedPGs
}

func buildImportedRules(
	groupID int64,
	parsed []subscription.ParsedRule,
	groupTags map[string]bool,
	nameToID map[string]int64,
) []model.RoutingRule {
	importedRules := make([]model.RoutingRule, 0, len(parsed))
	for i, r := range parsed {
		target := subscription.NormalizeTargetRef(r.Outbound, groupTags, nameToID)
		importedRules = append(importedRules, model.RoutingRule{
			Name:           r.Name,
			Enabled:        r.Enabled,
			OrderIndex:     i,
			Domains:        r.Domains,
			DomainSuffixes: r.DomainSuffixes,
			DomainKeywords: r.DomainKeywords,
			IpCidrs:        r.IpCidrs,
			Ports:          r.Ports,
			ProcessNames:   r.Packages,
			Packages:       r.Packages,
			Network:        r.Network,
			RuleSets:       r.RuleSets,
			Outbound:       target,
			OriginGroupId:  groupID,
		})
	}
	return importedRules
}

func marshalHostsJSON(hosts map[string][]string) string {
	if len(hosts) == 0 {
		return ""
	}
	rawH, err := json.Marshal(hosts)
	if err != nil {
		return ""
	}
	return string(rawH)
}

// buildActiveRuntimeWithOverrides builds the effective sing-box runtime config for the active profile/group.
// In Nodes mode (PolicyGroupsEnabled == false), FULL_CONFIG subscription groups/rules/hosts and policy-mode
// overrides stay cleanly dormant while remaining safely preserved in storage until Policy mode is enabled.
func (s *Server) buildActiveRuntimeWithOverrides(
	activeID int64,
	coreSettings model.AppSettings,
	overrideJson string,
) (*config.RuntimeBuildOutput, error) {
	activeSubID := coreSettings.SelectedGroupId
	if activeID > 0 {
		if p, ok := s.store.GetProfile(activeID); ok && p.GroupID > 0 {
			activeSubID = p.GroupID
		}
	}
	policyMode := coreSettings.PolicyGroupsEnabled
	var rules []model.RoutingRule
	if policyMode {
		rules = s.store.EffectiveRulesForSub(activeSubID)
	} else {
		rules = s.store.EffectiveRulesForSub(0)
	}
	var reqTags []string
	for _, r := range rules {
		if r.Enabled {
			reqTags = append(reqTags, config.SplitTokens(r.RuleSets)...)
		}
	}
	rsPaths := s.rules.ResolvePaths(reqTags)

	allProfiles := s.store.Profiles()
	var policyGroups []model.PolicyGroup
	effSettings := coreSettings
	if policyMode {
		policyGroups, _ = s.store.EffectivePolicyGroupsForSub(activeSubID)
		effSettings.OverrideJson = overrideJson
	} else {
		effSettings.OverrideJson = ""
	}

	built, err := config.BuildRuntimeConfigWithTopology(
		activeID,
		allProfiles,
		policyGroups,
		effSettings,
		rules,
		rsPaths,
		s.execPath,
	)
	if err != nil {
		return nil, err
	}
	if policyMode {
		subHostsJson := ""
		if grp, ok := s.store.GetGroup(activeSubID); ok && strings.EqualFold(grp.ImportMode, "FULL_CONFIG") {
			subHostsJson = grp.HostsJson
		}
		if err := config.ApplyOverridesToRuntimeBuild(built, overrideJson, subHostsJson); err != nil {
			return nil, fmt.Errorf("apply overrides: %w", err)
		}
	}
	return built, nil
}
