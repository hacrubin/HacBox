package cloudsync

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"runtime"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

const (
	ModuleSubscriptions  = "subscriptions"
	ModulePolicyGroups   = "policy_groups"
	ModuleRouting        = "routing"
	ModuleCustomRuleSets = "custom_rulesets"
	ModuleProxyNetwork   = "proxy_network"
	ModulePerApp         = "per_app"
	ModuleAppearance     = "appearance"

	ScopeShared   = "shared"
	ScopePlatform = "platform"
)

// AllModuleIDs defines the canonical display and execution order for decoupled sync modules.
var AllModuleIDs = []string{
	ModuleSubscriptions,
	ModulePolicyGroups,
	ModuleRouting,
	ModuleCustomRuleSets,
	ModuleProxyNetwork,
	ModulePerApp,
	ModuleAppearance,
}

// SyncState represents the full local configuration state fed into / updated by SyncModules.
type SyncState struct {
	Settings        model.AppSettings
	Groups          []model.ProxyGroup
	Profiles        []model.ProxyProfile
	Rules           []model.RoutingRule
	RoutingProfiles []model.RoutingProfile
	PolicyGroups    []model.PolicyGroup
	CustomRuleSets  []model.RuleSetEntry
}

// SyncModule is the decoupled contract for an independently versioned, selectable sync domain.
type SyncModule interface {
	ID() string
	Version() int
	Scope() string
	Export(local SyncState, platform string, prev *ModuleEnvelope) (ModuleEnvelope, error)
	Apply(local *SyncState, env ModuleEnvelope, platform string) (applied bool, err error)
	Compatible(env ModuleEnvelope, platform string) bool
	LocalCount(local SyncState, platform string) int
	RemoteCount(env ModuleEnvelope, platform string) int
	LocalHash(local SyncState, platform string) string
}

// Engine coordinates decoupled modules, cross-version v1<->v2 projections,
// cross-platform isolation, and unknown-module preservation.
type Engine struct {
	ordered []SyncModule
	byID    map[string]SyncModule
}

var defaultEngine = NewEngine(
	subscriptionsModule{},
	policyGroupsModule{},
	routingModule{},
	customRuleSetsModule{},
	proxyNetworkModule{},
	perAppModule{},
	appearanceModule{},
)

func DefaultEngine() *Engine {
	return defaultEngine
}

func NewEngine(mods ...SyncModule) *Engine {
	e := &Engine{
		ordered: append([]SyncModule(nil), mods...),
		byID:    make(map[string]SyncModule, len(mods)),
	}
	for _, m := range mods {
		e.byID[m.ID()] = m
	}
	return e
}

func (e *Engine) Module(id string) (SyncModule, bool) {
	m, ok := e.byID[strings.TrimSpace(strings.ToLower(id))]
	return m, ok
}

// NormalizeModuleSelection cleans, validates, and canonically orders a module list.
// When empty, it defaults to all registered modules.
func NormalizeModuleSelection(requested []string) []string {
	if len(requested) == 0 {
		return append([]string(nil), AllModuleIDs...)
	}
	want := make(map[string]bool, len(requested))
	for _, raw := range requested {
		id := strings.TrimSpace(strings.ToLower(raw))
		if _, ok := defaultEngine.byID[id]; ok {
			want[id] = true
		}
	}
	if len(want) == 0 {
		return append([]string(nil), AllModuleIDs...)
	}
	out := make([]string, 0, len(want))
	for _, id := range AllModuleIDs {
		if want[id] {
			out = append(out, id)
		}
	}
	return out
}

func canonicalHash(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		return ""
	}
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:8])
}

func cloneSyncState(in SyncState) SyncState {
	out := in
	out.Groups = append([]model.ProxyGroup(nil), in.Groups...)
	out.Profiles = append([]model.ProxyProfile(nil), in.Profiles...)
	out.Rules = append([]model.RoutingRule(nil), in.Rules...)
	out.RoutingProfiles = append([]model.RoutingProfile(nil), in.RoutingProfiles...)
	out.PolicyGroups = make([]model.PolicyGroup, len(in.PolicyGroups))
	for i, pg := range in.PolicyGroups {
		cp := pg
		cp.MemberRefs = append([]string(nil), pg.MemberRefs...)
		cp.SourceGroupIds = append([]int64(nil), pg.SourceGroupIds...)
		out.PolicyGroups[i] = cp
	}
	out.CustomRuleSets = append([]model.RuleSetEntry(nil), in.CustomRuleSets...)
	return out
}

// ---------------------------------------------------------------------------
// Module 1: Subscriptions (Groups & Nodes)
// ---------------------------------------------------------------------------

type subscriptionsData struct {
	Groups   []model.ProxyGroup   `json:"groups"`
	Profiles []model.ProxyProfile `json:"profiles"`
}

type subscriptionsModule struct{}

func (subscriptionsModule) ID() string    { return ModuleSubscriptions }
func (subscriptionsModule) Version() int  { return 1 }
func (subscriptionsModule) Scope() string { return ScopeShared }

func normalizeSubscriptionsForHash(groups []model.ProxyGroup, profiles []model.ProxyProfile) subscriptionsData {
	gs := make([]model.ProxyGroup, len(groups))
	for i, g := range groups {
		g.LastUpdatedMs = 0
		g.UploadBytes = 0
		g.DownloadBytes = 0
		g.TotalBytes = 0
		g.ExpireMs = 0
		gs[i] = g
	}
	ps := make([]model.ProxyProfile, len(profiles))
	for i, p := range profiles {
		p.LatencyMs = 0
		p.TxBytes = 0
		p.RxBytes = 0
		p.CreatedAt = 0
		ps[i] = p
	}
	return subscriptionsData{Groups: gs, Profiles: ps}
}

func (m subscriptionsModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := subscriptionsData{
		Groups:   append([]model.ProxyGroup(nil), local.Groups...),
		Profiles: append([]model.ProxyProfile(nil), local.Profiles...),
	}
	raw, err := json.Marshal(data)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(normalizeSubscriptionsForHash(data.Groups, data.Profiles)),
		ItemCount:   len(data.Profiles),
		Data:        raw,
	}, nil
}

func (subscriptionsModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data subscriptionsData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode subscriptions module: %w", err)
	}
	local.Groups = append([]model.ProxyGroup(nil), data.Groups...)
	local.Profiles = append([]model.ProxyProfile(nil), data.Profiles...)
	return true, nil
}

func (subscriptionsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}

func (subscriptionsModule) LocalCount(local SyncState, _ string) int { return len(local.Profiles) }
func (subscriptionsModule) RemoteCount(env ModuleEnvelope, _ string) int {
	if env.ItemCount > 0 {
		return env.ItemCount
	}
	var data subscriptionsData
	if json.Unmarshal(env.Data, &data) == nil {
		return len(data.Profiles)
	}
	return 0
}
func (subscriptionsModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(normalizeSubscriptionsForHash(local.Groups, local.Profiles))
}

// ---------------------------------------------------------------------------
// Module 2: Policy Groups & Chain Topology
// ---------------------------------------------------------------------------

type policyGroupsData struct {
	PolicyGroups        []model.PolicyGroup `json:"policyGroups"`
	PolicyGroupsEnabled bool                `json:"policyGroupsEnabled"`
	StripGroupEmojis    *bool               `json:"stripGroupEmojis,omitempty"`
}

type policyGroupsModule struct{}

func (policyGroupsModule) ID() string    { return ModulePolicyGroups }
func (policyGroupsModule) Version() int  { return 1 }
func (policyGroupsModule) Scope() string { return ScopeShared }

func (m policyGroupsModule) buildData(local SyncState) policyGroupsData {
	strip := local.Settings.StripGroupEmojis
	pgs := make([]model.PolicyGroup, len(local.PolicyGroups))
	for i, pg := range local.PolicyGroups {
		cp := pg
		cp.MemberRefs = append([]string(nil), pg.MemberRefs...)
		cp.SourceGroupIds = append([]int64(nil), pg.SourceGroupIds...)
		pgs[i] = cp
	}
	return policyGroupsData{
		PolicyGroups:        pgs,
		PolicyGroupsEnabled: local.Settings.PolicyGroupsEnabled,
		StripGroupEmojis:    &strip,
	}
}

func (m policyGroupsModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := m.buildData(local)
	raw, err := json.Marshal(data)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(data),
		ItemCount:   len(data.PolicyGroups),
		Data:        raw,
	}, nil
}

func (policyGroupsModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data policyGroupsData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode policy_groups module: %w", err)
	}
	if data.PolicyGroups != nil {
		local.PolicyGroups = append([]model.PolicyGroup(nil), data.PolicyGroups...)
	} else {
		local.PolicyGroups = []model.PolicyGroup{}
	}
	local.Settings.PolicyGroupsEnabled = data.PolicyGroupsEnabled
	if data.StripGroupEmojis != nil {
		local.Settings.StripGroupEmojis = *data.StripGroupEmojis
	}
	return true, nil
}

func (policyGroupsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}
func (policyGroupsModule) LocalCount(local SyncState, _ string) int { return len(local.PolicyGroups) }
func (policyGroupsModule) RemoteCount(env ModuleEnvelope, _ string) int {
	if env.ItemCount > 0 {
		return env.ItemCount
	}
	var data policyGroupsData
	if json.Unmarshal(env.Data, &data) == nil {
		return len(data.PolicyGroups)
	}
	return 0
}
func (m policyGroupsModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(m.buildData(local))
}

// ---------------------------------------------------------------------------
// Module 3: Routing Profiles & Rules
// ---------------------------------------------------------------------------

type routingData struct {
	RoutingProfiles        []model.RoutingProfile `json:"routingProfiles,omitempty"`
	Rules                  []model.RoutingRule    `json:"rules"`
	ActiveRoutingProfileID string                 `json:"activeRoutingProfileId,omitempty"`
	RuleSetSource          string                 `json:"ruleSetSource,omitempty"`
}

type routingModule struct{}

func (routingModule) ID() string    { return ModuleRouting }
func (routingModule) Version() int  { return 1 }
func (routingModule) Scope() string { return ScopeShared }

func (routingModule) buildData(local SyncState) routingData {
	return routingData{
		RoutingProfiles:        append([]model.RoutingProfile(nil), local.RoutingProfiles...),
		Rules:                  append([]model.RoutingRule(nil), local.Rules...),
		ActiveRoutingProfileID: local.Settings.ActiveRoutingProfileID,
		RuleSetSource:          local.Settings.RuleSetSource,
	}
}

func normalizeRoutingForHash(in routingData) routingData {
	out := in
	if len(out.RoutingProfiles) == 0 {
		out.RoutingProfiles = []model.RoutingProfile{{
			ID:              model.DefaultRoutingProfileID,
			Name:            "Default",
			DefaultOutbound: "proxy",
			OrderIndex:      0,
		}}
	} else {
		rps := append([]model.RoutingProfile(nil), out.RoutingProfiles...)
		for i := range rps {
			if rps[i].ID == model.DefaultRoutingProfileID {
				rps[i].Name = "Default"
			}
		}
		out.RoutingProfiles = rps
	}
	if strings.TrimSpace(out.ActiveRoutingProfileID) == "" {
		out.ActiveRoutingProfileID = model.DefaultRoutingProfileID
	}
	return out
}

func (m routingModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := m.buildData(local)
	raw, err := json.Marshal(data)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(normalizeRoutingForHash(data)),
		ItemCount:   len(data.Rules),
		Data:        raw,
	}, nil
}

func (routingModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data routingData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode routing module: %w", err)
	}
	local.Rules = append([]model.RoutingRule(nil), data.Rules...)
	if len(data.RoutingProfiles) > 0 {
		local.RoutingProfiles = append([]model.RoutingProfile(nil), data.RoutingProfiles...)
	}
	if strings.TrimSpace(data.ActiveRoutingProfileID) != "" {
		local.Settings.ActiveRoutingProfileID = strings.TrimSpace(data.ActiveRoutingProfileID)
	}
	if strings.TrimSpace(data.RuleSetSource) != "" {
		local.Settings.RuleSetSource = strings.TrimSpace(data.RuleSetSource)
	}
	return true, nil
}

func (routingModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}
func (routingModule) LocalCount(local SyncState, _ string) int { return len(local.Rules) }
func (routingModule) RemoteCount(env ModuleEnvelope, _ string) int {
	if env.ItemCount > 0 {
		return env.ItemCount
	}
	var data routingData
	if json.Unmarshal(env.Data, &data) == nil {
		return len(data.Rules)
	}
	return 0
}
func (m routingModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(normalizeRoutingForHash(m.buildData(local)))
}

// ---------------------------------------------------------------------------
// Module 4: Custom Rule-Sets
// ---------------------------------------------------------------------------

type customRuleSetsData struct {
	CustomRuleSets []model.RuleSetEntry `json:"customRuleSets"`
}

type customRuleSetsModule struct{}

func (customRuleSetsModule) ID() string    { return ModuleCustomRuleSets }
func (customRuleSetsModule) Version() int  { return 1 }
func (customRuleSetsModule) Scope() string { return ScopeShared }

func normalizeRuleSetsForHash(in []model.RuleSetEntry) customRuleSetsData {
	out := make([]model.RuleSetEntry, len(in))
	for i, r := range in {
		r.Ready = false
		r.FileSizeBytes = 0
		r.LastUpdatedMs = 0
		out[i] = r
	}
	return customRuleSetsData{CustomRuleSets: out}
}

func (m customRuleSetsModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	entries := append([]model.RuleSetEntry(nil), local.CustomRuleSets...)
	if entries == nil {
		entries = []model.RuleSetEntry{}
	}
	raw, err := json.Marshal(customRuleSetsData{CustomRuleSets: entries})
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(normalizeRuleSetsForHash(entries)),
		ItemCount:   len(entries),
		Data:        raw,
	}, nil
}

func (customRuleSetsModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data customRuleSetsData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode custom_rulesets module: %w", err)
	}
	if data.CustomRuleSets == nil {
		local.CustomRuleSets = []model.RuleSetEntry{}
	} else {
		local.CustomRuleSets = append([]model.RuleSetEntry(nil), data.CustomRuleSets...)
	}
	return true, nil
}

func (customRuleSetsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}
func (customRuleSetsModule) LocalCount(local SyncState, _ string) int {
	return len(local.CustomRuleSets)
}
func (customRuleSetsModule) RemoteCount(env ModuleEnvelope, _ string) int {
	if env.ItemCount > 0 {
		return env.ItemCount
	}
	var data customRuleSetsData
	if json.Unmarshal(env.Data, &data) == nil {
		return len(data.CustomRuleSets)
	}
	return 0
}
func (customRuleSetsModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(normalizeRuleSetsForHash(local.CustomRuleSets))
}

// ---------------------------------------------------------------------------
// Module 5: Core Proxy & Network Settings (DNS, TUN params, Sniff, URLTest, Override)
// ---------------------------------------------------------------------------

type proxyNetworkData struct {
	OutboundMode         string `json:"outboundMode"`
	AllowLan             bool   `json:"allowLan"`
	StrictRoute          bool   `json:"strictRoute"`
	Ipv6Mode             string `json:"ipv6Mode"`
	TunMtu               int    `json:"tunMtu"`
	TunStack             string `json:"tunStack"`
	SniffEnabled         bool   `json:"sniffEnabled"`
	ResolveDestination   bool   `json:"resolveDestination"`
	BypassLan            bool   `json:"bypassLan"`
	BypassLanInCore      bool   `json:"bypassLanInCore"`
	RemoteDns            string `json:"remoteDns"`
	RemoteDnsStrategy    string `json:"remoteDnsStrategy"`
	DirectDns            string `json:"directDns"`
	DirectDnsStrategy    string `json:"directDnsStrategy"`
	ServerDomainStrategy string `json:"serverDomainStrategy"`
	EnableDnsRouting     bool   `json:"enableDnsRouting"`
	EnableFakeDns        bool   `json:"enableFakeDns"`
	UrlTestUrl           string `json:"urlTestUrl"`
	UrlTestConcurrency   int    `json:"urlTestConcurrency"`
	OverrideJson         string `json:"overrideJson,omitempty"`
	LegacyV1             bool   `json:"legacyV1,omitempty"`
}

type proxyNetworkModule struct{}

func (proxyNetworkModule) ID() string    { return ModuleProxyNetwork }
func (proxyNetworkModule) Version() int  { return 1 }
func (proxyNetworkModule) Scope() string { return ScopeShared }

func (proxyNetworkModule) buildData(local SyncState) proxyNetworkData {
	s := local.Settings
	return proxyNetworkData{
		OutboundMode:         s.OutboundMode,
		AllowLan:             s.AllowLan,
		StrictRoute:          s.StrictRoute,
		Ipv6Mode:             s.Ipv6Mode,
		TunMtu:               s.TunMtu,
		TunStack:             s.TunStack,
		SniffEnabled:         s.SniffEnabled,
		ResolveDestination:   s.ResolveDestination,
		BypassLan:            s.BypassLan,
		BypassLanInCore:      s.BypassLanInCore,
		RemoteDns:            s.RemoteDns,
		RemoteDnsStrategy:    s.RemoteDnsStrategy,
		DirectDns:            s.DirectDns,
		DirectDnsStrategy:    s.DirectDnsStrategy,
		ServerDomainStrategy: s.ServerDomainStrategy,
		EnableDnsRouting:     s.EnableDnsRouting,
		EnableFakeDns:        s.EnableFakeDns,
		UrlTestUrl:           s.UrlTestUrl,
		UrlTestConcurrency:   s.UrlTestConcurrency,
		OverrideJson:         s.OverrideJson,
	}
}

func (m proxyNetworkModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := m.buildData(local)
	raw, err := json.Marshal(data)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(data),
		ItemCount:   1,
		Data:        raw,
	}, nil
}

func (proxyNetworkModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data proxyNetworkData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode proxy_network module: %w", err)
	}
	dst := &local.Settings
	if data.OutboundMode != "" {
		dst.OutboundMode = data.OutboundMode
	}
	dst.AllowLan = data.AllowLan
	dst.StrictRoute = data.StrictRoute
	if data.Ipv6Mode != "" {
		dst.Ipv6Mode = data.Ipv6Mode
	}
	if data.TunMtu >= 1280 && data.TunMtu <= 9000 {
		dst.TunMtu = data.TunMtu
	}
	if data.TunStack != "" {
		dst.TunStack = data.TunStack
	}
	dst.SniffEnabled = data.SniffEnabled
	dst.ResolveDestination = data.ResolveDestination
	dst.BypassLan = data.BypassLan
	dst.BypassLanInCore = data.BypassLanInCore
	if data.RemoteDns != "" {
		dst.RemoteDns = data.RemoteDns
	}
	if data.RemoteDnsStrategy != "" {
		dst.RemoteDnsStrategy = data.RemoteDnsStrategy
	}
	if data.DirectDns != "" {
		dst.DirectDns = data.DirectDns
	}
	if data.DirectDnsStrategy != "" {
		dst.DirectDnsStrategy = data.DirectDnsStrategy
	}
	if data.ServerDomainStrategy != "" {
		dst.ServerDomainStrategy = data.ServerDomainStrategy
	}
	dst.EnableDnsRouting = data.EnableDnsRouting
	dst.EnableFakeDns = data.EnableFakeDns
	if data.UrlTestUrl != "" {
		dst.UrlTestUrl = data.UrlTestUrl
	}
	if data.UrlTestConcurrency > 0 {
		dst.UrlTestConcurrency = data.UrlTestConcurrency
	}
	if !data.LegacyV1 || data.OverrideJson != "" {
		dst.OverrideJson = data.OverrideJson
	}
	return true, nil
}

func (proxyNetworkModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}
func (proxyNetworkModule) LocalCount(_ SyncState, _ string) int       { return 1 }
func (proxyNetworkModule) RemoteCount(_ ModuleEnvelope, _ string) int { return 1 }
func (m proxyNetworkModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(m.buildData(local))
}

// ---------------------------------------------------------------------------
// Module 6: Platform-Scoped Per-App & Transparent Proxy Lists
// ---------------------------------------------------------------------------

type perAppData struct {
	ByPlatform map[string]json.RawMessage `json:"byPlatform"`
}

type perAppModule struct{}

func (perAppModule) ID() string    { return ModulePerApp }
func (perAppModule) Version() int  { return 1 }
func (perAppModule) Scope() string { return ScopePlatform }

func buildDesktopPlatformSnapshot(settings model.AppSettings, platform string) DesktopPlatformSnapshot {
	nonNilEntries := func(in []model.PerAppEntry) []model.PerAppEntry {
		if len(in) == 0 {
			return []model.PerAppEntry{}
		}
		return append([]model.PerAppEntry(nil), in...)
	}
	nonNilStrings := func(in []string) []string {
		if len(in) == 0 {
			return []string{}
		}
		return append([]string(nil), in...)
	}
	bypassEntries := nonNilEntries(settings.PerAppBypassEntries)
	proxyEntries := nonNilEntries(settings.PerAppProxyEntries)
	bypassBundles := nonNilStrings(settings.TunBypassBundles)
	proxyBundles := nonNilStrings(settings.TunProxyBundles)
	snap := DesktopPlatformSnapshot{
		PerAppEnabled:       settings.PerAppEnabled,
		PerAppBypassMode:    settings.PerAppBypassMode,
		PerAppEntries:       nonNilEntries(settings.PerAppEntries),
		PerAppBypassEntries: &bypassEntries,
		PerAppProxyEntries:  &proxyEntries,
		TunAppBundles:       nonNilStrings(settings.TunAppBundles),
		TunBypassBundles:    &bypassBundles,
		TunProxyBundles:     &proxyBundles,
	}
	// Both Windows (WinDivert) and Linux (cgroup eBPF) support Transparent Proxy allowlists.
	if platform == "windows" || platform == "linux" {
		wbBundles := nonNilStrings(settings.WinBridgeBundles)
		wbEntries := nonNilEntries(settings.WinBridgeEntries)
		snap.WinBridgeBundles = &wbBundles
		snap.WinBridgeEntries = &wbEntries
	}
	return snap
}

func countDesktopPlatformSnapshot(ds DesktopPlatformSnapshot) int {
	n := len(ds.PerAppEntries) + len(ds.TunAppBundles)
	if ds.WinBridgeEntries != nil {
		n += len(*ds.WinBridgeEntries)
	}
	if ds.WinBridgeBundles != nil {
		n += len(*ds.WinBridgeBundles)
	}
	return n
}

func applyDesktopPlatformSnapshot(merged *model.AppSettings, ds DesktopPlatformSnapshot, platform string) {
	cloneEntries := func(in []model.PerAppEntry) []model.PerAppEntry {
		if len(in) == 0 {
			return []model.PerAppEntry{}
		}
		return append([]model.PerAppEntry(nil), in...)
	}
	cloneStrings := func(in []string) []string {
		if len(in) == 0 {
			return []string{}
		}
		return append([]string(nil), in...)
	}
	if !merged.PerAppDualInit {
		if merged.PerAppBypassMode {
			if len(merged.PerAppBypassEntries) == 0 && len(merged.PerAppEntries) > 0 {
				merged.PerAppBypassEntries = cloneEntries(merged.PerAppEntries)
			}
			if len(merged.TunBypassBundles) == 0 && len(merged.TunAppBundles) > 0 {
				merged.TunBypassBundles = cloneStrings(merged.TunAppBundles)
			}
		} else {
			if len(merged.PerAppProxyEntries) == 0 && len(merged.PerAppEntries) > 0 {
				merged.PerAppProxyEntries = cloneEntries(merged.PerAppEntries)
			}
			if len(merged.TunProxyBundles) == 0 && len(merged.TunAppBundles) > 0 {
				merged.TunProxyBundles = cloneStrings(merged.TunAppBundles)
			}
		}
	}
	merged.PerAppEnabled = ds.PerAppEnabled
	merged.PerAppBypassMode = ds.PerAppBypassMode
	if ds.PerAppBypassEntries != nil {
		merged.PerAppBypassEntries = cloneEntries(*ds.PerAppBypassEntries)
	} else if ds.PerAppBypassMode && ds.PerAppEntries != nil {
		merged.PerAppBypassEntries = cloneEntries(ds.PerAppEntries)
	}
	if ds.PerAppProxyEntries != nil {
		merged.PerAppProxyEntries = cloneEntries(*ds.PerAppProxyEntries)
	} else if !ds.PerAppBypassMode && ds.PerAppEntries != nil {
		merged.PerAppProxyEntries = cloneEntries(ds.PerAppEntries)
	}
	if merged.PerAppBypassMode {
		merged.PerAppEntries = cloneEntries(merged.PerAppBypassEntries)
	} else {
		merged.PerAppEntries = cloneEntries(merged.PerAppProxyEntries)
	}

	if ds.TunBypassBundles != nil {
		merged.TunBypassBundles = cloneStrings(*ds.TunBypassBundles)
	} else if ds.PerAppBypassMode && ds.TunAppBundles != nil {
		merged.TunBypassBundles = cloneStrings(ds.TunAppBundles)
	}
	if ds.TunProxyBundles != nil {
		merged.TunProxyBundles = cloneStrings(*ds.TunProxyBundles)
	} else if !ds.PerAppBypassMode && ds.TunAppBundles != nil {
		merged.TunProxyBundles = cloneStrings(ds.TunAppBundles)
	}
	if merged.PerAppBypassMode {
		merged.TunAppBundles = cloneStrings(merged.TunBypassBundles)
	} else {
		merged.TunAppBundles = cloneStrings(merged.TunProxyBundles)
	}
	merged.PerAppDualInit = true
	if platform == "windows" || platform == "linux" {
		if ds.WinBridgeBundles != nil {
			merged.WinBridgeBundles = cloneStrings(*ds.WinBridgeBundles)
		}
		if ds.WinBridgeEntries != nil {
			merged.WinBridgeEntries = cloneEntries(*ds.WinBridgeEntries)
		}
	}
}

func (m perAppModule) Export(local SyncState, platform string, prev *ModuleEnvelope) (ModuleEnvelope, error) {
	byPlat := make(map[string]json.RawMessage)
	if prev != nil && len(prev.Data) > 0 {
		var prevData perAppData
		if json.Unmarshal(prev.Data, &prevData) == nil && prevData.ByPlatform != nil {
			for k, v := range prevData.ByPlatform {
				if len(v) > 0 {
					byPlat[k] = append(json.RawMessage(nil), v...)
				}
			}
		}
	}
	ds := buildDesktopPlatformSnapshot(local.Settings, platform)
	rawPlat, err := json.Marshal(ds)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	byPlat[platform] = rawPlat
	raw, err := json.Marshal(perAppData{ByPlatform: byPlat})
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(ds),
		ItemCount:   countDesktopPlatformSnapshot(ds),
		Data:        raw,
	}, nil
}

func (perAppModule) Apply(local *SyncState, env ModuleEnvelope, platform string) (bool, error) {
	var data perAppData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode per_app module: %w", err)
	}
	rawPlat, ok := data.ByPlatform[platform]
	if !ok || len(rawPlat) == 0 {
		// Remote snapshot came from a different OS (e.g. Android -> Windows): safely skip without clobbering.
		return false, nil
	}
	var ds DesktopPlatformSnapshot
	if err := json.Unmarshal(rawPlat, &ds); err != nil {
		return false, fmt.Errorf("decode per_app snapshot for %s: %w", platform, err)
	}
	applyDesktopPlatformSnapshot(&local.Settings, ds, platform)
	return true, nil
}

func (perAppModule) Compatible(env ModuleEnvelope, platform string) bool {
	if len(env.Data) == 0 || env.Version < 1 {
		return false
	}
	var data perAppData
	if json.Unmarshal(env.Data, &data) != nil {
		return false
	}
	raw, ok := data.ByPlatform[platform]
	return ok && len(raw) > 0
}

func (perAppModule) LocalCount(local SyncState, platform string) int {
	return countDesktopPlatformSnapshot(buildDesktopPlatformSnapshot(local.Settings, platform))
}

func (perAppModule) RemoteCount(env ModuleEnvelope, platform string) int {
	var data perAppData
	if json.Unmarshal(env.Data, &data) == nil {
		if raw, ok := data.ByPlatform[platform]; ok && len(raw) > 0 {
			var ds DesktopPlatformSnapshot
			if json.Unmarshal(raw, &ds) == nil {
				return countDesktopPlatformSnapshot(ds)
			}
		}
	}
	return env.ItemCount
}

func (perAppModule) LocalHash(local SyncState, platform string) string {
	return canonicalHash(buildDesktopPlatformSnapshot(local.Settings, platform))
}

// ---------------------------------------------------------------------------
// Module 7: Appearance & UI Preferences
// ---------------------------------------------------------------------------

type appearanceData struct {
	ThemeMode        string `json:"themeMode"`
	PureBlackDark    bool   `json:"pureBlackDark"`
	SeedColorIndex   int    `json:"seedColorIndex"`
	Language         string `json:"language"`
	ProxySortMode    string `json:"proxySortMode"`
	DashboardStyle   string `json:"dashboardStyle,omitempty"`
	ProxyGridColumns int    `json:"proxyGridColumns,omitempty"`
}

type appearanceModule struct{}

func (appearanceModule) ID() string    { return ModuleAppearance }
func (appearanceModule) Version() int  { return 1 }
func (appearanceModule) Scope() string { return ScopeShared }

func (appearanceModule) buildData(local SyncState) appearanceData {
	s := local.Settings
	return appearanceData{
		ThemeMode:        s.ThemeMode,
		PureBlackDark:    s.PureBlackDark,
		SeedColorIndex:   s.SeedColorIndex,
		Language:         s.Language,
		ProxySortMode:    s.ProxySortMode,
		DashboardStyle:   s.DashboardStyle,
		ProxyGridColumns: s.ProxyGridColumns,
	}
}

func (m appearanceModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := m.buildData(local)
	raw, err := json.Marshal(data)
	if err != nil {
		return ModuleEnvelope{}, err
	}
	return ModuleEnvelope{
		Version:     m.Version(),
		Scope:       m.Scope(),
		UpdatedAtMs: model.NowMs(),
		DeviceName:  DeviceName(),
		Platform:    platform,
		Hash:        canonicalHash(data),
		ItemCount:   1,
		Data:        raw,
	}, nil
}

func (appearanceModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data appearanceData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode appearance module: %w", err)
	}
	dst := &local.Settings
	if data.ThemeMode != "" {
		dst.ThemeMode = data.ThemeMode
	}
	dst.PureBlackDark = data.PureBlackDark
	dst.SeedColorIndex = data.SeedColorIndex
	if data.Language != "" {
		dst.Language = data.Language
	}
	if data.ProxySortMode != "" {
		dst.ProxySortMode = data.ProxySortMode
	}
	if strings.TrimSpace(data.DashboardStyle) != "" {
		dst.DashboardStyle = strings.TrimSpace(data.DashboardStyle)
	}
	if data.ProxyGridColumns >= 1 && data.ProxyGridColumns <= 4 {
		dst.ProxyGridColumns = data.ProxyGridColumns
	}
	return true, nil
}

func (appearanceModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version >= 1
}
func (appearanceModule) LocalCount(_ SyncState, _ string) int       { return 1 }
func (appearanceModule) RemoteCount(_ ModuleEnvelope, _ string) int { return 1 }
func (m appearanceModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(m.buildData(local))
}

// ---------------------------------------------------------------------------
// Cross-Version Normalization (v1 -> v2) & Bidirectional Projection (v2 -> v1)
// ---------------------------------------------------------------------------

// NormalizePayload guarantees that any decoded SyncPayload (whether from v0.2.x Android/Desktop
// or v0.3+ modular sync) exposes a populated Modules map while preserving unknown future modules.
func (e *Engine) NormalizePayload(p *SyncPayload) map[string]ModuleEnvelope {
	out := make(map[string]ModuleEnvelope)
	if p == nil {
		return out
	}
	for k, v := range p.Modules {
		out[k] = v
	}

	// Project any missing canonical modules from v1 top-level fields.
	synthMeta := func(mod SyncModule, raw []byte, count int, hashVal any) ModuleEnvelope {
		return ModuleEnvelope{
			Version:     mod.Version(),
			Scope:       mod.Scope(),
			UpdatedAtMs: p.UpdatedAtMs,
			DeviceName:  p.DeviceName,
			Platform:    p.Platform,
			Hash:        canonicalHash(hashVal),
			ItemCount:   count,
			Data:        raw,
		}
	}

	if _, ok := out[ModuleSubscriptions]; !ok {
		d := subscriptionsData{Groups: p.Groups, Profiles: p.Profiles}
		if raw, err := json.Marshal(d); err == nil {
			out[ModuleSubscriptions] = synthMeta(subscriptionsModule{}, raw, len(d.Profiles), normalizeSubscriptionsForHash(d.Groups, d.Profiles))
		}
	}
	if _, ok := out[ModulePolicyGroups]; !ok && (p.EngineVersion >= EngineVersion || len(p.PolicyGroups) > 0 || p.SharedSettings.PolicyGroupsEnabled) {
		d := policyGroupsData{
			PolicyGroups:        p.PolicyGroups,
			PolicyGroupsEnabled: p.SharedSettings.PolicyGroupsEnabled,
			StripGroupEmojis:    p.SharedSettings.StripGroupEmojis,
		}
		if raw, err := json.Marshal(d); err == nil {
			out[ModulePolicyGroups] = synthMeta(policyGroupsModule{}, raw, len(d.PolicyGroups), d)
		}
	}
	if _, ok := out[ModuleRouting]; !ok {
		d := routingData{
			RoutingProfiles:        p.RoutingProfiles,
			Rules:                  p.Rules,
			ActiveRoutingProfileID: p.SharedSettings.ActiveRoutingProfileID,
			RuleSetSource:          p.SharedSettings.RuleSetSource,
		}
		if raw, err := json.Marshal(d); err == nil {
			out[ModuleRouting] = synthMeta(routingModule{}, raw, len(d.Rules), normalizeRoutingForHash(d))
		}
	}
	if _, ok := out[ModuleCustomRuleSets]; !ok && len(p.CustomRuleSets) > 0 {
		d := customRuleSetsData{CustomRuleSets: p.CustomRuleSets}
		if raw, err := json.Marshal(d); err == nil {
			out[ModuleCustomRuleSets] = synthMeta(customRuleSetsModule{}, raw, len(d.CustomRuleSets), normalizeRuleSetsForHash(d.CustomRuleSets))
		}
	}
	if _, ok := out[ModuleProxyNetwork]; !ok {
		s := p.SharedSettings
		d := proxyNetworkData{
			OutboundMode:         s.OutboundMode,
			AllowLan:             s.AllowLan,
			StrictRoute:          s.StrictRoute,
			Ipv6Mode:             s.Ipv6Mode,
			TunMtu:               s.TunMtu,
			TunStack:             s.TunStack,
			SniffEnabled:         s.SniffEnabled,
			ResolveDestination:   s.ResolveDestination,
			BypassLan:            s.BypassLan,
			BypassLanInCore:      s.BypassLanInCore,
			RemoteDns:            s.RemoteDns,
			RemoteDnsStrategy:    s.RemoteDnsStrategy,
			DirectDns:            s.DirectDns,
			DirectDnsStrategy:    s.DirectDnsStrategy,
			ServerDomainStrategy: s.ServerDomainStrategy,
			EnableDnsRouting:     s.EnableDnsRouting,
			EnableFakeDns:        s.EnableFakeDns,
			UrlTestUrl:           s.UrlTestUrl,
			UrlTestConcurrency:   s.UrlTestConcurrency,
			OverrideJson:         s.OverrideJson,
			LegacyV1:             p.EngineVersion < EngineVersion,
		}
		hashData := d
		hashData.LegacyV1 = false
		if raw, err := json.Marshal(d); err == nil {
			out[ModuleProxyNetwork] = synthMeta(proxyNetworkModule{}, raw, 1, hashData)
		}
	}
	if _, ok := out[ModulePerApp]; !ok && len(p.PlatformSnapshots) > 0 {
		byPlat := make(map[string]json.RawMessage, len(p.PlatformSnapshots))
		for k, v := range p.PlatformSnapshots {
			if len(v) > 0 {
				byPlat[k] = append(json.RawMessage(nil), v...)
			}
		}
		if raw, err := json.Marshal(perAppData{ByPlatform: byPlat}); err == nil {
			out[ModulePerApp] = synthMeta(perAppModule{}, raw, len(byPlat), byPlat)
		}
	}
	if _, ok := out[ModuleAppearance]; !ok {
		s := p.SharedSettings
		d := appearanceData{
			ThemeMode:        s.ThemeMode,
			PureBlackDark:    s.PureBlackDark,
			SeedColorIndex:   s.SeedColorIndex,
			Language:         s.Language,
			ProxySortMode:    s.ProxySortMode,
			DashboardStyle:   s.DashboardStyle,
			ProxyGridColumns: s.ProxyGridColumns,
		}
		if raw, err := json.Marshal(d); err == nil {
			out[ModuleAppearance] = synthMeta(appearanceModule{}, raw, 1, d)
		}
	}

	return out
}

// ComposePushPayload builds a v2-enriched, v1-backward-compatible SyncPayload by updating ONLY
// the selected modules from `local` while preserving all unselected modules, all other platforms'
// snapshots, and any unknown future v3+ modules from `prevRemote`.
func (e *Engine) ComposePushPayload(
	local SyncState,
	prevRemote *SyncPayload,
	selectedModules []string,
	platform string,
) (SyncPayload, []string, error) {
	if strings.TrimSpace(platform) == "" {
		platform = runtime.GOOS
	}
	selected := NormalizeModuleSelection(selectedModules)
	modules := e.NormalizePayload(prevRemote)

	for _, id := range selected {
		mod, ok := e.byID[id]
		if !ok {
			continue
		}
		var prevEnv *ModuleEnvelope
		if existing, exists := modules[id]; exists {
			cp := existing
			prevEnv = &cp
		}
		env, err := mod.Export(local, platform, prevEnv)
		if err != nil {
			return SyncPayload{}, nil, fmt.Errorf("export sync module %s: %w", id, err)
		}
		modules[id] = env
	}

	// Project the merged modular state into a canonical v1-compatible top-level payload so older
	// v0.2.x Android / Desktop clients can still decode & restore cleanly.
	projected := SyncState{Settings: model.DefaultAppSettings()}
	if prevRemote != nil {
		projected.Groups = append([]model.ProxyGroup(nil), prevRemote.Groups...)
		projected.Profiles = append([]model.ProxyProfile(nil), prevRemote.Profiles...)
		projected.Rules = append([]model.RoutingRule(nil), prevRemote.Rules...)
		projected.RoutingProfiles = append([]model.RoutingProfile(nil), prevRemote.RoutingProfiles...)
		projected.PolicyGroups = append([]model.PolicyGroup(nil), prevRemote.PolicyGroups...)
		projected.CustomRuleSets = append([]model.RuleSetEntry(nil), prevRemote.CustomRuleSets...)
		projected.Settings = MergePayloadIntoSettings(projected.Settings, prevRemote)
	}
	// Apply every known module in `modules` onto `projected` to keep v1 fields 100% in sync.
	for _, mod := range e.ordered {
		if env, ok := modules[mod.ID()]; ok {
			_, _ = mod.Apply(&projected, env, platform)
		}
	}

	// Merge PlatformSnapshots across all platforms (preserving Android/macOS/Linux/Windows).
	platSnaps := make(map[string]json.RawMessage)
	if prevRemote != nil {
		for k, v := range prevRemote.PlatformSnapshots {
			if len(v) > 0 {
				platSnaps[k] = append(json.RawMessage(nil), v...)
			}
		}
	}
	if env, ok := modules[ModulePerApp]; ok {
		var pa perAppData
		if json.Unmarshal(env.Data, &pa) == nil {
			for k, v := range pa.ByPlatform {
				if len(v) > 0 {
					platSnaps[k] = append(json.RawMessage(nil), v...)
				}
			}
		}
	}

	strip := projected.Settings.StripGroupEmojis
	now := model.NowMs()
	payload := SyncPayload{
		SchemaVersion:   SchemaVersion,
		EngineVersion:   EngineVersion,
		UpdatedAtMs:     now,
		DeviceName:      DeviceName(),
		Platform:        platform,
		Groups:          projected.Groups,
		Profiles:        projected.Profiles,
		Rules:           projected.Rules,
		RoutingProfiles: projected.RoutingProfiles,
		PolicyGroups:    projected.PolicyGroups,
		CustomRuleSets:  projected.CustomRuleSets,
		SharedSettings: SharedSettings{
			OutboundMode:           projected.Settings.OutboundMode,
			AllowLan:               projected.Settings.AllowLan,
			StrictRoute:            projected.Settings.StrictRoute,
			Ipv6Mode:               projected.Settings.Ipv6Mode,
			TunMtu:                 projected.Settings.TunMtu,
			TunStack:               projected.Settings.TunStack,
			SniffEnabled:           projected.Settings.SniffEnabled,
			ResolveDestination:     projected.Settings.ResolveDestination,
			BypassLan:              projected.Settings.BypassLan,
			BypassLanInCore:        projected.Settings.BypassLanInCore,
			RuleSetSource:          projected.Settings.RuleSetSource,
			RemoteDns:              projected.Settings.RemoteDns,
			RemoteDnsStrategy:      projected.Settings.RemoteDnsStrategy,
			DirectDns:              projected.Settings.DirectDns,
			DirectDnsStrategy:      projected.Settings.DirectDnsStrategy,
			ServerDomainStrategy:   projected.Settings.ServerDomainStrategy,
			EnableDnsRouting:       projected.Settings.EnableDnsRouting,
			EnableFakeDns:          projected.Settings.EnableFakeDns,
			UrlTestUrl:             projected.Settings.UrlTestUrl,
			UrlTestConcurrency:     projected.Settings.UrlTestConcurrency,
			ThemeMode:              projected.Settings.ThemeMode,
			PureBlackDark:          projected.Settings.PureBlackDark,
			SeedColorIndex:         projected.Settings.SeedColorIndex,
			Language:               projected.Settings.Language,
			ProxySortMode:          projected.Settings.ProxySortMode,
			DashboardStyle:         projected.Settings.DashboardStyle,
			ProxyGridColumns:       projected.Settings.ProxyGridColumns,
			PolicyGroupsEnabled:    projected.Settings.PolicyGroupsEnabled,
			StripGroupEmojis:       &strip,
			OverrideJson:           projected.Settings.OverrideJson,
			ActiveRoutingProfileID: projected.Settings.ActiveRoutingProfileID,
		},
		PlatformSnapshots: platSnaps,
		Modules:           modules,
	}
	return payload, selected, nil
}

// ApplyPullPayload selectively restores ONLY `selectedModules` from `remote` onto `local`,
// skipping incompatible platform modules and leaving all unselected local domains untouched.
func (e *Engine) ApplyPullPayload(
	local SyncState,
	remote *SyncPayload,
	selectedModules []string,
	platform string,
) (SyncState, []string, error) {
	if strings.TrimSpace(platform) == "" {
		platform = runtime.GOOS
	}
	next := cloneSyncState(local)
	if remote == nil {
		return next, nil, fmt.Errorf("empty remote payload")
	}
	selected := NormalizeModuleSelection(selectedModules)
	modules := e.NormalizePayload(remote)
	var applied []string
	for _, id := range selected {
		mod, ok := e.byID[id]
		if !ok {
			continue
		}
		env, exists := modules[id]
		if !exists {
			continue
		}
		didApply, err := mod.Apply(&next, env, platform)
		if err != nil {
			return local, nil, err
		}
		if didApply {
			applied = append(applied, id)
		}
	}
	next.Settings.SyncLastAtMs = model.NowMs()
	next.Settings.SyncLastDevice = remote.DeviceName
	return next, applied, nil
}

// InspectWithLocal parses remote metadata and enriches it with per-module presence,
// cross-platform compatibility, item counts, and local-vs-remote change detection.
func (e *Engine) InspectWithLocal(
	raw []byte,
	passphrase string,
	local SyncState,
	platform string,
) (*RemoteMeta, error) {
	if strings.TrimSpace(platform) == "" {
		platform = runtime.GOOS
	}
	meta, err := ParseRemoteMeta(raw)
	if err != nil {
		return nil, err
	}

	var decoded *SyncPayload
	if !meta.Encrypted || strings.TrimSpace(passphrase) != "" {
		if p, decErr := DecodeEnvelope(raw, passphrase); decErr == nil {
			decoded = p
		}
	}

	var env Envelope
	_ = json.Unmarshal(raw, &env)

	var normMods map[string]ModuleEnvelope
	if decoded != nil {
		normMods = e.NormalizePayload(decoded)
	}

	infos := make([]RemoteModuleInfo, 0, len(e.ordered))
	for _, mod := range e.ordered {
		id := mod.ID()
		localCount := mod.LocalCount(local, platform)
		localHash := mod.LocalHash(local, platform)
		info := RemoteModuleInfo{
			ID:         id,
			Scope:      mod.Scope(),
			Version:    mod.Version(),
			LocalCount: localCount,
		}
		if normMods != nil {
			if mEnv, ok := normMods[id]; ok {
				info.Present = true
				info.Version = mEnv.Version
				info.Compatible = mod.Compatible(mEnv, platform)
				info.ItemCount = mod.RemoteCount(mEnv, platform)
				info.UpdatedAtMs = mEnv.UpdatedAtMs
				info.DeviceName = mEnv.DeviceName
				info.Platform = mEnv.Platform
				remoteHash := mEnv.Hash
				if id == ModulePerApp {
					var pa perAppData
					if json.Unmarshal(mEnv.Data, &pa) == nil {
						if rp, ok := pa.ByPlatform[platform]; ok && len(rp) > 0 {
							info.Platform = platform
							var ds DesktopPlatformSnapshot
							if json.Unmarshal(rp, &ds) == nil {
								remoteHash = canonicalHash(ds)
							}
						}
					}
				}
				info.Changed = info.Compatible && (remoteHash == "" || remoteHash != localHash)
			}
		} else if env.ModuleMetas != nil {
			if mm, ok := env.ModuleMetas[id]; ok {
				info.Present = true
				info.Version = mm.Version
				platMatch := strings.EqualFold(mm.Platform, platform) || slices.ContainsFunc(mm.Platforms, func(p string) bool {
					return strings.EqualFold(p, platform)
				})
				info.Compatible = mod.Scope() == ScopeShared || platMatch
				info.ItemCount = mm.ItemCount
				info.UpdatedAtMs = mm.UpdatedAtMs
				info.DeviceName = mm.DeviceName
				if mod.Scope() == ScopePlatform && platMatch {
					info.Platform = platform
				} else {
					info.Platform = mm.Platform
				}
				info.Changed = info.Compatible && (mm.Hash == "" || mm.Hash != localHash)
			}
		} else if meta.Exists {
			// Encrypted v1 backup without passphrase yet: mark core v1 modules as present.
			if slices.Contains([]string{ModuleSubscriptions, ModulePolicyGroups, ModuleRouting, ModuleProxyNetwork, ModuleAppearance}, id) {
				info.Present = true
				info.Compatible = true
				info.UpdatedAtMs = meta.UpdatedAtMs
				info.DeviceName = meta.DeviceName
				info.Platform = meta.Platform
				info.Changed = true
			} else if id == ModulePerApp {
				info.Present = true
				info.Compatible = strings.EqualFold(meta.Platform, platform)
				info.UpdatedAtMs = meta.UpdatedAtMs
				info.DeviceName = meta.DeviceName
				info.Platform = meta.Platform
				info.Changed = info.Compatible
			}
		}
		infos = append(infos, info)
	}
	meta.Modules = infos
	return meta, nil
}
