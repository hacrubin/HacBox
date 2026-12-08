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
		ServerDns:                c.ServerDns,
		RawSingBoxJson:           c.RawSingBoxJson,
		DetourRef:                c.DetourRef,
		ChainHops:                c.ChainHops,
	}
}

// applyFullSubscriptionBody parses a Clash/Mihomo YAML or native sing-box JSON document via core-shared,
// optionally fetches remote proxy-providers, persists nodes with resolved dialer-proxy refs, and
// stores subscription-scoped policy groups, routing rules, and static DNS hosts without touching user rows.
func (s *Server) applyFullSubscriptionBody(
	ctx context.Context,
	grp model.ProxyGroup,
	rawBody string,
	proxyPort int,
) (int, int, int, []string, bool, error) {
	bundle, err := subscription.ParseFullConfig(rawBody)
	if err != nil || bundle == nil {
		return 0, 0, 0, nil, false, err
	}
	if len(bundle.ProxyProviders) > 0 {
		subscription.FetchAndMergeProxyProviders(ctx, bundle, proxyPort, "")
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
	added, err := s.store.ReplaceGroupProfiles(grp.ID, profiles)
	if err != nil {
		return 0, 0, 0, bundle.Warnings, true, err
	}

	nameToID := make(map[string]int64, len(added))
	for _, ap := range added {
		nameToID[ap.Name] = ap.ID
	}
	groupTags := make(map[string]bool, len(bundle.PolicyGroups))
	for _, pg := range bundle.PolicyGroups {
		groupTags[pg.Tag] = true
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

	importedPGs := make([]model.PolicyGroup, 0, len(bundle.PolicyGroups))
	for i, pg := range bundle.PolicyGroups {
		refs := make([]string, 0, len(pg.Members))
		for _, m := range pg.Members {
			r := subscription.NormalizeTargetRef(m, groupTags, nameToID)
			if r != "" {
				refs = append(refs, r)
			}
		}
		var srcIDs []int64
		if pg.IncludeAllNodes || len(refs) == 0 {
			srcIDs = []int64{grp.ID}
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
			Tag:            pg.Tag,
			Type:           pg.Type,
			MemberRefs:     refs,
			SourceGroupIds: srcIDs,
			IncludeAllNodes: pg.IncludeAllNodes,
			IncludeRegex:   pg.IncludeRegex,
			ExcludeRegex:   pg.ExcludeRegex,
			URL:            pg.URL,
			IntervalSec:    iv,
			ToleranceMs:    tol,
			IdleTimeoutSec: 1800,
			Hidden:         pg.Hidden,
			OrderIndex:     i,
			OriginGroupId:  grp.ID,
		})
	}

	importedRules := make([]model.RoutingRule, 0, len(bundle.Rules))
	for i, r := range bundle.Rules {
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
			OriginGroupId:  grp.ID,
		})
	}

	hostsJson := ""
	if len(bundle.Hosts) > 0 {
		if rawH, mErr := json.Marshal(bundle.Hosts); mErr == nil {
			hostsJson = string(rawH)
		}
	}

	if err := s.store.ReplaceSubscriptionFullConfig(grp.ID, importedPGs, importedRules, hostsJson); err != nil {
		return len(added), 0, 0, bundle.Warnings, true, err
	}
	return len(added), len(importedPGs), len(importedRules), bundle.Warnings, true, nil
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
