package cloudsync

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math/big"
	"regexp"
	"runtime"
	"slices"
	"sort"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/topology"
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
		return nil
	}
	out := make([]string, 0, len(want))
	for _, id := range AllModuleIDs {
		if want[id] {
			out = append(out, id)
		}
	}
	return out
}

// canonicalHash computes a cross-platform sparse key-sorted canonical JSON SHA-256 digest
// matching Android `CloudSyncEngine.canonicalHash` byte-for-byte regardless of `omitempty`
// vs `encodeDefaults` or struct field order.
func canonicalHash(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		return ""
	}
	canonical := canonicalizeJSONBytes(b)
	sum := sha256.Sum256(canonical)
	return hex.EncodeToString(sum[:8])
}

func canonicalizeJSONBytes(raw []byte) []byte {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var val any
	if err := dec.Decode(&val); err != nil {
		return raw
	}
	var buf bytes.Buffer
	writeCanonicalJSON(&buf, val)
	return buf.Bytes()
}

func isCanonicalZeroOrEmpty(v any) bool {
	switch x := v.(type) {
	case nil:
		return true
	case bool:
		return !x
	case string:
		return x == ""
	case json.Number:
		r, ok := new(big.Rat).SetString(x.String())
		return ok && r.Sign() == 0
	case float64:
		return x == 0
	case []any:
		return len(x) == 0
	case map[string]any:
		for _, mv := range x {
			if !isCanonicalZeroOrEmpty(mv) {
				return false
			}
		}
		return true
	default:
		return false
	}
}

func writeCanonicalJSONString(buf *bytes.Buffer, s string) {
	var tmp bytes.Buffer
	enc := json.NewEncoder(&tmp)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(s)
	out := tmp.Bytes()
	if len(out) > 0 && out[len(out)-1] == '\n' {
		out = out[:len(out)-1]
	}
	buf.Write(out)
}

func normalizeCanonicalNumber(n json.Number) string {
	s := n.String()
	r, ok := new(big.Rat).SetString(s)
	if !ok {
		return s
	}
	if r.Sign() == 0 {
		return "0"
	}
	if r.IsInt() {
		return r.Num().String()
	}
	if f, err := strconv.ParseFloat(s, 64); err == nil {
		return strconv.FormatFloat(f, 'f', -1, 64)
	}
	return s
}

func writeCanonicalJSON(buf *bytes.Buffer, v any) {
	switch x := v.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		if x {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
	case string:
		writeCanonicalJSONString(buf, x)
	case json.Number:
		buf.WriteString(normalizeCanonicalNumber(x))
	case float64:
		if x == 0 {
			buf.WriteString("0")
		} else {
			buf.WriteString(strconv.FormatFloat(x, 'f', -1, 64))
		}
	case []any:
		buf.WriteByte('[')
		for i, item := range x {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonicalJSON(buf, item)
		}
		buf.WriteByte(']')
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k, mv := range x {
			if isCanonicalZeroOrEmpty(mv) {
				continue
			}
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonicalJSONString(buf, k)
			buf.WriteByte(':')
			writeCanonicalJSON(buf, x[k])
		}
		buf.WriteByte('}')
	default:
		b, _ := json.Marshal(x)
		buf.Write(b)
	}
}

func canonicalizeStrictJSON(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	dec := json.NewDecoder(strings.NewReader(trimmed))
	dec.UseNumber()
	var val any
	if err := dec.Decode(&val); err != nil {
		return trimmed
	}
	var buf bytes.Buffer
	writeStrictCanonicalJSON(&buf, val)
	return buf.String()
}

func writeStrictCanonicalJSON(buf *bytes.Buffer, v any) {
	switch x := v.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		if x {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
	case string:
		writeCanonicalJSONString(buf, x)
	case json.Number:
		buf.WriteString(normalizeCanonicalNumber(x))
	case float64:
		if x == 0 {
			buf.WriteString("0")
		} else {
			buf.WriteString(strconv.FormatFloat(x, 'f', -1, 64))
		}
	case []any:
		buf.WriteByte('[')
		for i, item := range x {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeStrictCanonicalJSON(buf, item)
		}
		buf.WriteByte(']')
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k := range x {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonicalJSONString(buf, k)
			buf.WriteByte(':')
			writeStrictCanonicalJSON(buf, x[k])
		}
		buf.WriteByte('}')
	default:
		b, _ := json.Marshal(x)
		buf.Write(b)
	}
}

func nonNilSlice[T any](in []T) []T {
	if len(in) == 0 {
		return make([]T, 0)
	}
	out := make([]T, len(in))
	copy(out, in)
	return out
}

func cloneSyncState(in SyncState) SyncState {
	out := in
	out.Groups = nonNilSlice(in.Groups)
	out.Profiles = nonNilSlice(in.Profiles)
	out.Rules = nonNilSlice(in.Rules)
	out.RoutingProfiles = nonNilSlice(in.RoutingProfiles)
	out.PolicyGroups = make([]model.PolicyGroup, len(in.PolicyGroups))
	for i, pg := range in.PolicyGroups {
		cp := pg
		cp.MemberRefs = nonNilSlice(pg.MemberRefs)
		cp.SourceGroupIds = nonNilSlice(pg.SourceGroupIds)
		out.PolicyGroups[i] = cp
	}
	out.CustomRuleSets = nonNilSlice(in.CustomRuleSets)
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

type hashSubscriptionProfile struct {
	Name       string            `json:"name"`
	Protocol   string            `json:"protocol"`
	OrderIndex int               `json:"orderIndex"`
	Config     model.ProxyConfig `json:"config"`
}

type hashSubscriptionGroup struct {
	Name                 string                    `json:"name"`
	Type                 string                    `json:"type"`
	SubscriptionUrl      string                    `json:"subscriptionUrl,omitempty"`
	UserAgent            string                    `json:"userAgent,omitempty"`
	AutoUpdate           bool                      `json:"autoUpdate"`
	AutoUpdateIntervalHr int                       `json:"autoUpdateIntervalHr"`
	OrderIndex           int                       `json:"orderIndex"`
	ImportMode           string                    `json:"importMode,omitempty"`
	HostsJson            string                    `json:"hostsJson,omitempty"`
	FinalOutbound        string                    `json:"finalOutbound,omitempty"`
	RoutingProfileID     string                    `json:"routingProfileId,omitempty"`
	Profiles             []hashSubscriptionProfile `json:"profiles"`
}

type hashSubscriptionsData struct {
	Groups         []hashSubscriptionGroup   `json:"groups"`
	OrphanProfiles []hashSubscriptionProfile `json:"orphanProfiles,omitempty"`
}

type hashProfileBaseSig struct {
	GroupKey string            `json:"groupKey"`
	Name     string            `json:"name"`
	Protocol string            `json:"protocol"`
	Config   model.ProxyConfig `json:"config"`
}

func remapNodeRefForSyncHash(raw string, sigByID map[int64]string) string {
	trimmed := strings.TrimSpace(raw)
	if len(sigByID) == 0 || len(trimmed) <= 5 || !strings.EqualFold(trimmed[:5], "node:") {
		return trimmed
	}
	id, err := strconv.ParseInt(strings.TrimSpace(trimmed[5:]), 10, 64)
	if err != nil || id <= 0 {
		return trimmed
	}
	if sig, ok := sigByID[id]; ok {
		return "node-sig:" + sig
	}
	return trimmed
}

func normalizeProxyConfigForSyncHash(c model.ProxyConfig, profileProto model.ProxyProtocol, sigByID map[int64]string) model.ProxyConfig {
	proto := strings.ToUpper(strings.TrimSpace(string(profileProto)))
	if proto == "" {
		proto = strings.ToUpper(strings.TrimSpace(string(c.Protocol)))
	}
	if proto == "" {
		proto = string(model.ProtocolVLESS)
	}
	c.Protocol = model.ProxyProtocol(proto)
	c.Server = strings.TrimSpace(c.Server)
	if proto == string(model.ProtocolChain) || proto == string(model.ProtocolCustom) {
		c.ServerPort = 0
	}
	switch proto {
	case string(model.ProtocolShadowsocks):
		c.Method = strings.TrimSpace(c.Method)
		if c.Method == "" {
			c.Method = "aes-256-gcm"
		}
	case string(model.ProtocolShadowsocksR):
		c.Method = strings.TrimSpace(c.Method)
	default:
		c.Method = ""
	}
	if proto == string(model.ProtocolVMESS) {
		c.Security = strings.TrimSpace(c.Security)
		if c.Security == "" {
			c.Security = "auto"
		}
	} else {
		c.Security = ""
		c.AlterID = 0
	}
	if proto == string(model.ProtocolVLESS) || proto == string(model.ProtocolVMESS) {
		c.PacketEncoding = strings.ToLower(strings.TrimSpace(c.PacketEncoding))
		if c.PacketEncoding == "" {
			c.PacketEncoding = "xudp"
		}
	} else {
		c.PacketEncoding = ""
	}
	if proto == string(model.ProtocolVLESS) || proto == string(model.ProtocolVMESS) || proto == string(model.ProtocolTrojan) {
		c.Transport = strings.ToLower(strings.TrimSpace(c.Transport))
		if c.Transport == "" {
			c.Transport = "tcp"
		}
	} else {
		c.Transport = ""
	}
	if !c.MuxEnabled {
		c.MuxProtocol = ""
		c.MuxMaxConnections = 0
		c.MuxMinStreams = 0
		c.MuxMaxStreams = 0
		c.MuxPadding = false
	} else {
		c.MuxProtocol = strings.ToLower(strings.TrimSpace(c.MuxProtocol))
		if c.MuxProtocol == "" {
			c.MuxProtocol = "h2mux"
		}
	}
	if proto != string(model.ProtocolNaive) {
		c.NaiveQuic = false
		c.NaiveUot = false
		c.NaiveInsecureConcurrency = 0
	} else {
		// The Naive compiler defaults an omitted TLS server name to the server.
		if c.Sni == c.Server {
			c.Sni = ""
		}
		c.NaiveInsecureConcurrency = max(0, c.NaiveInsecureConcurrency)
	}
	// Native UoT without an explicit version uses v2.
	if !c.NaiveUot || c.NaiveUotVersion != 1 {
		c.NaiveUotVersion = 0
	}
	if proto == string(model.ProtocolSOCKS5) {
		c.SocksVersion = strings.ToLower(strings.TrimSpace(c.SocksVersion))
		if c.SocksVersion == "" {
			c.SocksVersion = "5"
		}
	} else {
		c.SocksVersion = ""
	}
	switch proto {
	case string(model.ProtocolTUIC), string(model.ProtocolJuicity), string(model.ProtocolTrustTunnel), string(model.ProtocolMasque):
		c.CongestionControl = strings.ToLower(strings.TrimSpace(c.CongestionControl))
		if c.CongestionControl == "" {
			c.CongestionControl = "bbr"
		}
	default:
		c.CongestionControl = ""
	}
	if proto == string(model.ProtocolTUIC) {
		c.UdpRelayMode = strings.ToLower(strings.TrimSpace(c.UdpRelayMode))
		if c.UdpRelayMode == "" {
			c.UdpRelayMode = "native"
		}
	} else {
		c.UdpRelayMode = ""
		c.ZeroRttHandshake = false
	}
	if proto == string(model.ProtocolWireGuard) {
		if len(c.WgLocalAddresses) == 0 {
			c.WgLocalAddresses = []string{"10.0.0.2/32"}
		}
		if c.WgMtu <= 0 {
			c.WgMtu = 1280
		}
	} else {
		c.WgPrivateKey = ""
		c.WgPeerPublicKey = ""
		c.WgPreSharedKey = ""
		c.WgLocalAddresses = nil
		c.WgReserved = nil
		c.WgMtu = 0
		c.WgAmnezia = nil
	}
	if proto == string(model.ProtocolMasque) {
		switch strings.ToLower(strings.TrimSpace(c.MasqueNetwork)) {
		case "h2", "http2":
			c.MasqueNetwork = "h2"
		default:
			c.MasqueNetwork = ""
		}
		if c.MasqueMtu <= 0 {
			c.MasqueMtu = 1280
		}
		c.MasqueUri = strings.TrimSpace(c.MasqueUri)
		if c.MasqueUri == "" {
			c.MasqueUri = "https://cloudflareaccess.com"
		}
	} else {
		c.MasquePrivateKey = ""
		c.MasquePublicKey = ""
		c.MasqueLocalAddresses = nil
		c.MasqueUri = ""
		c.MasqueMtu = 0
		c.MasqueNetwork = ""
	}
	c.RawSingBoxJson = canonicalizeStrictJSON(c.RawSingBoxJson)
	if sigByID == nil {
		c.DetourRef = ""
		c.ChainHops = nil
	} else {
		c.DetourRef = remapNodeRefForSyncHash(c.DetourRef, sigByID)
		if len(c.ChainHops) > 0 {
			hops := make([]string, len(c.ChainHops))
			for i, hop := range c.ChainHops {
				hops[i] = remapNodeRefForSyncHash(hop, sigByID)
			}
			c.ChainHops = hops
		}
	}
	return c
}

func sortHashProfiles(ps []hashSubscriptionProfile) {
	if len(ps) <= 1 {
		return
	}
	cfgHashes := make([]string, len(ps))
	for i, p := range ps {
		cfgHashes[i] = canonicalHash(p.Config)
	}
	idx := make([]int, len(ps))
	for i := range idx {
		idx[i] = i
	}
	sort.Slice(idx, func(a, b int) bool {
		ia, ib := idx[a], idx[b]
		pa, pb := ps[ia], ps[ib]
		if pa.OrderIndex != pb.OrderIndex {
			return pa.OrderIndex < pb.OrderIndex
		}
		if pa.Name != pb.Name {
			return pa.Name < pb.Name
		}
		if pa.Protocol != pb.Protocol {
			return pa.Protocol < pb.Protocol
		}
		return cfgHashes[ia] < cfgHashes[ib]
	})
	sorted := make([]hashSubscriptionProfile, len(ps))
	for i, j := range idx {
		sorted[i] = ps[j]
	}
	copy(ps, sorted)
}

func normalizeSubscriptionsForHash(groups []model.ProxyGroup, profiles []model.ProxyProfile) hashSubscriptionsData {
	groupKeyByID := make(map[int64]string, len(groups))
	groupIdxByID := make(map[int64]int, len(groups))
	for i, g := range groups {
		typ := strings.ToUpper(strings.TrimSpace(string(g.Type)))
		if typ == "" {
			typ = string(model.GroupManual)
		}
		subURL := strings.TrimSpace(g.SubscriptionUrl)
		keyVal := strings.TrimSpace(g.Name)
		if subURL != "" {
			keyVal = subURL
		}
		if g.ID > 0 {
			groupKeyByID[g.ID] = typ + "|" + keyVal
			groupIdxByID[g.ID] = i
		}
	}

	profileSigByID := make(map[int64]string, len(profiles))
	for _, p := range profiles {
		if p.ID <= 0 {
			continue
		}
		proto := strings.ToUpper(strings.TrimSpace(string(p.Protocol)))
		if proto == "" {
			proto = strings.ToUpper(strings.TrimSpace(string(p.Config.Protocol)))
		}
		if proto == "" {
			proto = string(model.ProtocolVLESS)
		}
		baseCfg := normalizeProxyConfigForSyncHash(p.Config, model.ProxyProtocol(proto), nil)
		profileSigByID[p.ID] = canonicalHash(hashProfileBaseSig{
			GroupKey: groupKeyByID[p.GroupID],
			Name:     strings.TrimSpace(p.Name),
			Protocol: proto,
			Config:   baseCfg,
		})
	}

	groupedProfiles := make([][]hashSubscriptionProfile, len(groups))
	var orphans []hashSubscriptionProfile
	for _, p := range profiles {
		proto := strings.ToUpper(strings.TrimSpace(string(p.Protocol)))
		if proto == "" {
			proto = strings.ToUpper(strings.TrimSpace(string(p.Config.Protocol)))
		}
		if proto == "" {
			proto = string(model.ProtocolVLESS)
		}
		hp := hashSubscriptionProfile{
			Name:       strings.TrimSpace(p.Name),
			Protocol:   proto,
			OrderIndex: p.OrderIndex,
			Config:     normalizeProxyConfigForSyncHash(p.Config, model.ProxyProtocol(proto), profileSigByID),
		}
		if idx, ok := groupIdxByID[p.GroupID]; ok {
			groupedProfiles[idx] = append(groupedProfiles[idx], hp)
		} else {
			orphans = append(orphans, hp)
		}
	}

	outGroups := make([]hashSubscriptionGroup, len(groups))
	for i, g := range groups {
		typ := strings.ToUpper(strings.TrimSpace(string(g.Type)))
		if typ == "" {
			typ = string(model.GroupManual)
		}
		imp := strings.ToUpper(strings.TrimSpace(g.ImportMode))
		if g.PendingSyncRouting {
			imp = "FULL_CONFIG"
		}
		if imp == "" {
			imp = "NODES_ONLY"
		}
		interval := g.AutoUpdateIntervalHr
		if interval <= 0 {
			interval = 24
		}
		rpID := strings.TrimSpace(g.RoutingProfileID)
		if rpID == model.DefaultRoutingProfileID {
			rpID = ""
		}
		ps := groupedProfiles[i]
		sortHashProfiles(ps)
		outGroups[i] = hashSubscriptionGroup{
			Name:                 strings.TrimSpace(g.Name),
			Type:                 typ,
			SubscriptionUrl:      strings.TrimSpace(g.SubscriptionUrl),
			UserAgent:            strings.TrimSpace(g.UserAgent),
			AutoUpdate:           g.AutoUpdate,
			AutoUpdateIntervalHr: interval,
			OrderIndex:           g.OrderIndex,
			ImportMode:           imp,
			HostsJson:            canonicalizeStrictJSON(g.HostsJson),
			FinalOutbound:        remapNodeRefForSyncHash(g.FinalOutbound, profileSigByID),
			RoutingProfileID:     rpID,
			Profiles:             nonNilSlice(ps),
		}
	}
	if len(outGroups) > 1 {
		profHashes := make([]string, len(outGroups))
		for i, g := range outGroups {
			profHashes[i] = canonicalHash(g.Profiles)
		}
		idx := make([]int, len(outGroups))
		for i := range idx {
			idx[i] = i
		}
		sort.Slice(idx, func(a, b int) bool {
			ia, ib := idx[a], idx[b]
			ga, gb := outGroups[ia], outGroups[ib]
			if ga.OrderIndex != gb.OrderIndex {
				return ga.OrderIndex < gb.OrderIndex
			}
			if ga.Type != gb.Type {
				return ga.Type < gb.Type
			}
			if ga.Name != gb.Name {
				return ga.Name < gb.Name
			}
			if ga.SubscriptionUrl != gb.SubscriptionUrl {
				return ga.SubscriptionUrl < gb.SubscriptionUrl
			}
			if ga.UserAgent != gb.UserAgent {
				return ga.UserAgent < gb.UserAgent
			}
			if ga.ImportMode != gb.ImportMode {
				return ga.ImportMode < gb.ImportMode
			}
			if ga.RoutingProfileID != gb.RoutingProfileID {
				return ga.RoutingProfileID < gb.RoutingProfileID
			}
			if ga.FinalOutbound != gb.FinalOutbound {
				return ga.FinalOutbound < gb.FinalOutbound
			}
			if ga.HostsJson != gb.HostsJson {
				return ga.HostsJson < gb.HostsJson
			}
			return profHashes[ia] < profHashes[ib]
		})
		sorted := make([]hashSubscriptionGroup, len(outGroups))
		for i, j := range idx {
			sorted[i] = outGroups[j]
		}
		outGroups = sorted
	}
	sortHashProfiles(orphans)
	return hashSubscriptionsData{
		Groups:         nonNilSlice(outGroups),
		OrphanProfiles: orphans,
	}
}

func exportSubscriptions(groups []model.ProxyGroup, profiles []model.ProxyProfile) subscriptionsData {
	data := subscriptionsData{
		Groups:   nonNilSlice(append([]model.ProxyGroup(nil), groups...)),
		Profiles: nonNilSlice(append([]model.ProxyProfile(nil), profiles...)),
	}
	for i := range data.Groups {
		// Preserve subscription ownership through a second-device export.
		if data.Groups[i].PendingSyncRouting {
			data.Groups[i].ImportMode = "FULL_CONFIG"
		}
		data.Groups[i].PendingSyncRouting = false
		// Strip local runtime telemetry so speed-test/usage updates are never uploaded as config state.
		data.Groups[i].LastUpdatedMs = 0
		data.Groups[i].UploadBytes = -1
		data.Groups[i].DownloadBytes = -1
		data.Groups[i].TotalBytes = -1
		data.Groups[i].ExpireMs = -1
	}
	for i := range data.Profiles {
		data.Profiles[i].LatencyMs = -1
		data.Profiles[i].TxBytes = 0
		data.Profiles[i].RxBytes = 0
		data.Profiles[i].CreatedAt = 0
	}
	return data
}

func (m subscriptionsModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	data := exportSubscriptions(local.Groups, local.Profiles)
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
	local.Groups = nonNilSlice(data.Groups)
	for i := range local.Groups {
		local.Groups[i].PendingSyncRouting = false
	}
	local.Profiles = nonNilSlice(data.Profiles)
	return true, nil
}

func (subscriptionsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version == 1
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
		cp.MemberRefs = nonNilSlice(pg.MemberRefs)
		cp.SourceGroupIds = nonNilSlice(pg.SourceGroupIds)
		pgs[i] = cp
	}
	return policyGroupsData{
		PolicyGroups:        pgs,
		PolicyGroupsEnabled: local.Settings.PolicyGroupsEnabled,
		StripGroupEmojis:    &strip,
	}
}

func normalizePolicyGroupsForHash(in policyGroupsData) policyGroupsData {
	out := in
	pgs := make([]model.PolicyGroup, len(in.PolicyGroups))
	for i, pg := range in.PolicyGroups {
		pg.ID = 0
		// Runtime active selection (changed by URLTest / Fallback / user clicking nodes)
		// is ephemeral runtime state (like Clash cache.db), never a declarative config diff.
		pg.Selected = ""
		pg.Tag = strings.TrimSpace(pg.Tag)
		pg.Type = strings.ToLower(strings.TrimSpace(pg.Type))
		if pg.Type == "" {
			pg.Type = "selector"
		}
		pg.URL = strings.TrimSpace(pg.URL)
		pg.IncludeRegex = strings.TrimSpace(pg.IncludeRegex)
		pg.ExcludeRegex = strings.TrimSpace(pg.ExcludeRegex)
		if pg.IntervalSec <= 0 {
			pg.IntervalSec = 600
		}
		if pg.ToleranceMs <= 0 {
			pg.ToleranceMs = 50
		}
		if pg.IdleTimeoutSec <= 0 {
			pg.IdleTimeoutSec = 1800
		}
		if len(pg.SourceGroupIds) > 0 {
			sids := append([]int64(nil), pg.SourceGroupIds...)
			slices.Sort(sids)
			sids = slices.Compact(sids)
			pg.SourceGroupIds = sids
		} else {
			pg.SourceGroupIds = nil
		}
		pgs[i] = pg
	}
	sort.Slice(pgs, func(i, j int) bool {
		if pgs[i].OriginGroupId != pgs[j].OriginGroupId {
			return pgs[i].OriginGroupId < pgs[j].OriginGroupId
		}
		if pgs[i].OrderIndex != pgs[j].OrderIndex {
			return pgs[i].OrderIndex < pgs[j].OrderIndex
		}
		if pgs[i].Tag != pgs[j].Tag {
			return pgs[i].Tag < pgs[j].Tag
		}
		return pgs[i].Type < pgs[j].Type
	})
	out.PolicyGroups = pgs
	return out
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
		Hash:        canonicalHash(normalizePolicyGroupsForHash(data)),
		ItemCount:   len(data.PolicyGroups),
		Data:        raw,
	}, nil
}

func (policyGroupsModule) Apply(local *SyncState, env ModuleEnvelope, _ string) (bool, error) {
	var data policyGroupsData
	if err := json.Unmarshal(env.Data, &data); err != nil {
		return false, fmt.Errorf("decode policy_groups module: %w", err)
	}
	local.PolicyGroups = nonNilSlice(data.PolicyGroups)
	local.Settings.PolicyGroupsEnabled = data.PolicyGroupsEnabled
	if data.StripGroupEmojis != nil {
		local.Settings.StripGroupEmojis = *data.StripGroupEmojis
	}
	return true, nil
}

func (policyGroupsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version == 1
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
	return canonicalHash(normalizePolicyGroupsForHash(m.buildData(local)))
}

// ---------------------------------------------------------------------------
// Module 3: Routing Profiles & Rules
// ---------------------------------------------------------------------------

type routingData struct {
	RoutingProfiles        []model.RoutingProfile `json:"routingProfiles,omitempty"`
	Rules                  []model.RoutingRule    `json:"rules"`
	ActiveRoutingProfileID string                 `json:"activeRoutingProfileId,omitempty"`
	RuleSetSource          string                 `json:"ruleSetSource,omitempty"`
	FullConfigFinals       map[int64]string       `json:"fullConfigFinals,omitempty"`
}

func fullConfigFinals(groups []model.ProxyGroup) map[int64]string {
	out := map[int64]string{}
	for _, g := range groups {
		if g.ID > 0 && strings.EqualFold(g.ImportMode, "FULL_CONFIG") {
			out[g.ID] = g.FinalOutbound
		}
	}
	return out
}

// The presence of a global routing module alone proves nothing about a specific
// subscription. New documents carry the final alongside the rules (even MATCH-only).
func bindRouting(groups []model.ProxyGroup, data routingData) {
	owned := map[int64]bool{}
	for _, r := range data.Rules {
		owned[r.OriginGroupId] = true
	}
	for i := range groups {
		g := &groups[i]
		if !strings.EqualFold(g.ImportMode, "FULL_CONFIG") {
			continue
		}
		if ref, ok := data.FullConfigFinals[g.ID]; ok {
			g.FinalOutbound = ref
		} else if !owned[g.ID] {
			g.ImportMode = "NODES_ONLY"
			g.FinalOutbound = ""
			g.PendingSyncRouting = true
		}
	}
}

type routingModule struct{}

func (routingModule) ID() string    { return ModuleRouting }
func (routingModule) Version() int  { return 1 }
func (routingModule) Scope() string { return ScopeShared }

func (routingModule) buildData(local SyncState) routingData {
	return routingData{
		FullConfigFinals:       fullConfigFinals(local.Groups),
		RoutingProfiles:        nonNilSlice(local.RoutingProfiles),
		Rules:                  nonNilSlice(local.Rules),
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
	sort.Slice(out.RoutingProfiles, func(i, j int) bool {
		if out.RoutingProfiles[i].OriginGroupId != out.RoutingProfiles[j].OriginGroupId {
			return out.RoutingProfiles[i].OriginGroupId < out.RoutingProfiles[j].OriginGroupId
		}
		if out.RoutingProfiles[i].OrderIndex != out.RoutingProfiles[j].OrderIndex {
			return out.RoutingProfiles[i].OrderIndex < out.RoutingProfiles[j].OrderIndex
		}
		return out.RoutingProfiles[i].ID < out.RoutingProfiles[j].ID
	})
	if strings.TrimSpace(out.ActiveRoutingProfileID) == "" {
		out.ActiveRoutingProfileID = model.DefaultRoutingProfileID
	}
	rules := make([]model.RoutingRule, len(out.Rules))
	for i, r := range out.Rules {
		r.ID = 0
		// P2-01: Normalize profileId symmetrically with Android (`""` for subscription-owned rules,
		// `"default"` for global rules with blank profileId).
		if r.OriginGroupId > 0 && !r.UserManaged {
			r.ProfileID = ""
		} else if strings.TrimSpace(r.ProfileID) == "" {
			r.ProfileID = model.DefaultRoutingProfileID
		}
		rules[i] = r
	}
	sort.Slice(rules, func(i, j int) bool {
		a, b := rules[i], rules[j]
		if a.OriginGroupId != b.OriginGroupId {
			return a.OriginGroupId < b.OriginGroupId
		}
		if a.ProfileID != b.ProfileID {
			return a.ProfileID < b.ProfileID
		}
		if a.OrderIndex != b.OrderIndex {
			return a.OrderIndex < b.OrderIndex
		}
		if a.Name != b.Name {
			return a.Name < b.Name
		}
		if a.Outbound != b.Outbound {
			return a.Outbound < b.Outbound
		}
		if a.Domains != b.Domains {
			return a.Domains < b.Domains
		}
		if a.DomainSuffixes != b.DomainSuffixes {
			return a.DomainSuffixes < b.DomainSuffixes
		}
		if a.DomainKeywords != b.DomainKeywords {
			return a.DomainKeywords < b.DomainKeywords
		}
		if a.IpCidrs != b.IpCidrs {
			return a.IpCidrs < b.IpCidrs
		}
		if a.RuleSets != b.RuleSets {
			return a.RuleSets < b.RuleSets
		}
		if a.Ports != b.Ports {
			return a.Ports < b.Ports
		}
		if a.Packages != b.Packages {
			return a.Packages < b.Packages
		}
		return a.Network < b.Network
	})
	out.Rules = rules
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
	local.Rules = nonNilSlice(data.Rules)
	if len(data.RoutingProfiles) > 0 {
		local.RoutingProfiles = nonNilSlice(data.RoutingProfiles)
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
	return len(env.Data) > 0 && env.Version == 1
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
		r.Tag = strings.ToLower(strings.TrimSpace(r.Tag))
		r.Name = strings.TrimSpace(r.Name)
		r.SourceType = strings.ToUpper(strings.TrimSpace(r.SourceType))
		if r.SourceType == "" {
			r.SourceType = "REMOTE_URL"
		}
		r.Format = strings.ToLower(strings.TrimSpace(r.Format))
		if r.Format == "" {
			r.Format = "binary"
		}
		r.URL = strings.TrimSpace(r.URL)
		if r.AutoUpdateIntervalHr <= 0 {
			r.AutoUpdateIntervalHr = 24
		} else if r.AutoUpdateIntervalHr > 720 {
			r.AutoUpdateIntervalHr = 720
		}
		r.Ready = false
		r.FileSizeBytes = 0
		r.LastUpdatedMs = 0
		r.LastError = ""
		out[i] = r
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Tag < out[j].Tag
	})
	return customRuleSetsData{CustomRuleSets: out}
}

func (m customRuleSetsModule) Export(local SyncState, platform string, _ *ModuleEnvelope) (ModuleEnvelope, error) {
	entries := make([]model.RuleSetEntry, len(local.CustomRuleSets))
	for i, r := range local.CustomRuleSets {
		r.Ready = false
		r.FileSizeBytes = 0
		r.LastUpdatedMs = 0
		r.LastError = ""
		entries[i] = r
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
	local.CustomRuleSets = nonNilSlice(data.CustomRuleSets)
	return true, nil
}

func (customRuleSetsModule) Compatible(env ModuleEnvelope, _ string) bool {
	return len(env.Data) > 0 && env.Version == 1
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
	OutboundMode           string  `json:"outboundMode"`
	AllowLan               bool    `json:"allowLan"`
	StrictRoute            bool    `json:"strictRoute"`
	Ipv6Mode               string  `json:"ipv6Mode"`
	TunMtu                 int     `json:"tunMtu"`
	TunStack               string  `json:"tunStack"`
	SniffEnabled           bool    `json:"sniffEnabled"`
	ResolveDestination     bool    `json:"resolveDestination"`
	BypassLan              bool    `json:"bypassLan"`
	BypassLanInCore        bool    `json:"bypassLanInCore"`
	RemoteDns              string  `json:"remoteDns"`
	RemoteDnsStrategy      string  `json:"remoteDnsStrategy"`
	DirectDns              string  `json:"directDns"`
	DirectDnsStrategy      string  `json:"directDnsStrategy"`
	LocalDnsDomainSuffixes *string `json:"localDnsDomainSuffixes,omitempty"`
	ServerDomainStrategy   string  `json:"serverDomainStrategy"`
	EnableDnsRouting       bool    `json:"enableDnsRouting"`
	EnableFakeDns          bool    `json:"enableFakeDns"`
	UrlTestUrl             string  `json:"urlTestUrl"`
	UrlTestConcurrency     int     `json:"urlTestConcurrency"`
	OverrideJson           string  `json:"overrideJson,omitempty"`
	LegacyV1               bool    `json:"legacyV1,omitempty"`
}

type proxyNetworkModule struct{}

func (proxyNetworkModule) ID() string    { return ModuleProxyNetwork }
func (proxyNetworkModule) Version() int  { return 1 }
func (proxyNetworkModule) Scope() string { return ScopeShared }

func strPtrIfNonEmpty(s string) *string {
	t := strings.TrimSpace(s)
	if t == "" {
		return nil
	}
	return &t
}

func (proxyNetworkModule) buildData(local SyncState) proxyNetworkData {
	s := local.Settings
	return proxyNetworkData{
		OutboundMode:           s.OutboundMode,
		AllowLan:               s.AllowLan,
		StrictRoute:            s.StrictRoute,
		Ipv6Mode:               s.Ipv6Mode,
		TunMtu:                 s.TunMtu,
		TunStack:               s.TunStack,
		SniffEnabled:           s.SniffEnabled,
		ResolveDestination:     s.ResolveDestination,
		BypassLan:              s.BypassLan,
		BypassLanInCore:        s.BypassLanInCore,
		RemoteDns:              s.RemoteDns,
		RemoteDnsStrategy:      s.RemoteDnsStrategy,
		DirectDns:              s.DirectDns,
		DirectDnsStrategy:      s.DirectDnsStrategy,
		LocalDnsDomainSuffixes: strPtrIfNonEmpty(s.LocalDnsDomainSuffixes),
		ServerDomainStrategy:   s.ServerDomainStrategy,
		EnableDnsRouting:       s.EnableDnsRouting,
		EnableFakeDns:          s.EnableFakeDns,
		UrlTestUrl:             s.UrlTestUrl,
		UrlTestConcurrency:     s.UrlTestConcurrency,
		OverrideJson:           s.OverrideJson,
	}
}

func normalizeProxyNetworkForHash(in proxyNetworkData) proxyNetworkData {
	// Retain the wire field for older readers. Mode belongs to the local device.
	in.OutboundMode = ""
	in.Ipv6Mode = strings.ToUpper(strings.TrimSpace(in.Ipv6Mode))
	in.TunStack = strings.ToLower(strings.TrimSpace(in.TunStack))
	in.RemoteDns = strings.TrimSpace(in.RemoteDns)
	in.RemoteDnsStrategy = strings.ToUpper(strings.TrimSpace(in.RemoteDnsStrategy))
	in.DirectDns = strings.TrimSpace(in.DirectDns)
	in.DirectDnsStrategy = strings.ToUpper(strings.TrimSpace(in.DirectDnsStrategy))
	in.ServerDomainStrategy = strings.ToUpper(strings.TrimSpace(in.ServerDomainStrategy))
	in.UrlTestUrl = strings.TrimSpace(in.UrlTestUrl)
	in.OverrideJson = canonicalizeStrictJSON(in.OverrideJson)
	if in.LocalDnsDomainSuffixes != nil {
		trimmed := strings.TrimSpace(*in.LocalDnsDomainSuffixes)
		if trimmed == "" {
			in.LocalDnsDomainSuffixes = nil
		} else {
			in.LocalDnsDomainSuffixes = &trimmed
		}
	}
	in.LegacyV1 = false
	return in
}

func (m proxyNetworkModule) Export(local SyncState, platform string, prev *ModuleEnvelope) (ModuleEnvelope, error) {
	data := m.buildData(local)
	// P1-07: `localDnsDomainSuffixes` is Android-owned (Desktop has no UI to edit it).
	// When pushing from Desktop onto an existing remote proxy_network module, ALWAYS preserve
	// the latest remote value (including an explicit empty string "" cleared on Android) so a
	// stale Desktop cache never resurrects suffixes Android already deleted!
	if !strings.EqualFold(platform, "android") && prev != nil && len(prev.Data) > 0 {
		var prevObj map[string]json.RawMessage
		if json.Unmarshal(prev.Data, &prevObj) == nil {
			if rawSuffix, hasKey := prevObj["localDnsDomainSuffixes"]; hasKey {
				var s string
				if json.Unmarshal(rawSuffix, &s) == nil {
					trimmed := strings.TrimSpace(s)
					data.LocalDnsDomainSuffixes = &trimmed
				} else {
					data.LocalDnsDomainSuffixes = nil
				}
			} else {
				data.LocalDnsDomainSuffixes = nil
			}
		}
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
		Hash:        canonicalHash(normalizeProxyNetworkForHash(data)),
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
	// Preserve Android's localDnsDomainSuffixes across Desktop pull->push round-trips,
	// including clearing to "" when Android explicitly cleared it.
	var rawObj map[string]json.RawMessage
	if json.Unmarshal(env.Data, &rawObj) == nil {
		if _, hasSuffixes := rawObj["localDnsDomainSuffixes"]; hasSuffixes {
			if data.LocalDnsDomainSuffixes != nil {
				dst.LocalDnsDomainSuffixes = strings.TrimSpace(*data.LocalDnsDomainSuffixes)
			} else {
				dst.LocalDnsDomainSuffixes = ""
			}
		} else if !data.LegacyV1 {
			dst.LocalDnsDomainSuffixes = ""
		}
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
	return len(env.Data) > 0 && env.Version == 1
}
func (proxyNetworkModule) LocalCount(_ SyncState, _ string) int       { return 1 }
func (proxyNetworkModule) RemoteCount(_ ModuleEnvelope, _ string) int { return 1 }
func (m proxyNetworkModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(normalizeProxyNetworkForHash(m.buildData(local)))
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
		out := append([]model.PerAppEntry(nil), in...)
		for i := range out {
			out[i].IconPath = ""
		}
		return out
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
		Hash:        canonicalHash(normalizeDesktopPerAppForHash(ds)),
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

func normalizeDesktopPerAppEntriesForHash(in []model.PerAppEntry) []model.PerAppEntry {
	if len(in) == 0 {
		return nil
	}
	out := make([]model.PerAppEntry, len(in))
	for i, e := range in {
		e.ID = strings.TrimSpace(e.ID)
		e.Name = strings.TrimSpace(e.Name)
		e.ExecPath = strings.TrimSpace(e.ExecPath)
		e.Pattern = strings.TrimSpace(e.Pattern)
		// IconPath is a machine-local cache path and must never trigger sync diffs.
		e.IconPath = ""
		out[i] = e
	}
	sort.Slice(out, func(i, j int) bool {
		a, b := out[i], out[j]
		if a.ID != b.ID {
			return a.ID < b.ID
		}
		if a.MatchMode != b.MatchMode {
			return a.MatchMode < b.MatchMode
		}
		if a.Pattern != b.Pattern {
			return a.Pattern < b.Pattern
		}
		if a.ExecPath != b.ExecPath {
			return a.ExecPath < b.ExecPath
		}
		if a.Name != b.Name {
			return a.Name < b.Name
		}
		return !a.Enabled && b.Enabled
	})
	return out
}

func normalizeDesktopStringsForHash(in []string) []string {
	if len(in) == 0 {
		return nil
	}
	out := make([]string, 0, len(in))
	for _, s := range in {
		if t := strings.TrimSpace(s); t != "" {
			out = append(out, t)
		}
	}
	sort.Strings(out)
	return out
}

func normalizeDesktopPerAppForHash(ds DesktopPlatformSnapshot) DesktopPlatformSnapshot {
	out := DesktopPlatformSnapshot{
		PerAppEnabled:    ds.PerAppEnabled,
		PerAppBypassMode: ds.PerAppBypassMode,
		PerAppEntries:    normalizeDesktopPerAppEntriesForHash(ds.PerAppEntries),
		TunAppBundles:    normalizeDesktopStringsForHash(ds.TunAppBundles),
	}
	if ds.PerAppBypassEntries != nil {
		s := normalizeDesktopPerAppEntriesForHash(*ds.PerAppBypassEntries)
		out.PerAppBypassEntries = &s
	}
	if ds.PerAppProxyEntries != nil {
		s := normalizeDesktopPerAppEntriesForHash(*ds.PerAppProxyEntries)
		out.PerAppProxyEntries = &s
	}
	if ds.TunBypassBundles != nil {
		s := normalizeDesktopStringsForHash(*ds.TunBypassBundles)
		out.TunBypassBundles = &s
	}
	if ds.TunProxyBundles != nil {
		s := normalizeDesktopStringsForHash(*ds.TunProxyBundles)
		out.TunProxyBundles = &s
	}
	if ds.WinBridgeBundles != nil {
		s := normalizeDesktopStringsForHash(*ds.WinBridgeBundles)
		out.WinBridgeBundles = &s
	}
	if ds.WinBridgeEntries != nil {
		s := normalizeDesktopPerAppEntriesForHash(*ds.WinBridgeEntries)
		out.WinBridgeEntries = &s
	}
	return out
}

func (perAppModule) LocalHash(local SyncState, platform string) string {
	return canonicalHash(normalizeDesktopPerAppForHash(buildDesktopPlatformSnapshot(local.Settings, platform)))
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

func normalizeAppearanceForHash(in appearanceData) appearanceData {
	in.ThemeMode = strings.ToUpper(strings.TrimSpace(in.ThemeMode))
	in.Language = strings.ToUpper(strings.TrimSpace(in.Language))
	in.DashboardStyle = strings.ToLower(strings.TrimSpace(in.DashboardStyle))
	// ProxySortMode (e.g. clicking "sort by latency" after speed testing) and ProxyGridColumns
	// (phone 2-col vs desktop 3-col layout) are ephemeral / device-specific view state.
	in.ProxySortMode = ""
	in.ProxyGridColumns = 0
	return in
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
		Hash:        canonicalHash(normalizeAppearanceForHash(data)),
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
	return len(env.Data) > 0 && env.Version == 1
}
func (appearanceModule) LocalCount(_ SyncState, _ string) int       { return 1 }
func (appearanceModule) RemoteCount(_ ModuleEnvelope, _ string) int { return 1 }
func (m appearanceModule) LocalHash(local SyncState, _ string) string {
	return canonicalHash(normalizeAppearanceForHash(m.buildData(local)))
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

	// For v2 modular backups, `Modules` is authoritative (even when empty): a module absent
	// from `Modules` was never uploaded and must never be synthesized from v1 fields.
	if p.EngineVersion >= EngineVersion {
		return out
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
			out[ModulePolicyGroups] = synthMeta(policyGroupsModule{}, raw, len(d.PolicyGroups), normalizePolicyGroupsForHash(d))
		}
	}
	if _, ok := out[ModuleRouting]; !ok {
		d := routingData{
			FullConfigFinals:       fullConfigFinals(p.Groups),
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
			OutboundMode:           s.OutboundMode,
			AllowLan:               s.AllowLan,
			StrictRoute:            s.StrictRoute,
			Ipv6Mode:               s.Ipv6Mode,
			TunMtu:                 s.TunMtu,
			TunStack:               s.TunStack,
			SniffEnabled:           s.SniffEnabled,
			ResolveDestination:     s.ResolveDestination,
			BypassLan:              s.BypassLan,
			BypassLanInCore:        s.BypassLanInCore,
			RemoteDns:              s.RemoteDns,
			RemoteDnsStrategy:      s.RemoteDnsStrategy,
			DirectDns:              s.DirectDns,
			DirectDnsStrategy:      s.DirectDnsStrategy,
			LocalDnsDomainSuffixes: strPtrIfNonEmpty(s.LocalDnsDomainSuffixes),
			ServerDomainStrategy:   s.ServerDomainStrategy,
			EnableDnsRouting:       s.EnableDnsRouting,
			EnableFakeDns:          s.EnableFakeDns,
			UrlTestUrl:             s.UrlTestUrl,
			UrlTestConcurrency:     s.UrlTestConcurrency,
			OverrideJson:           s.OverrideJson,
			LegacyV1:               p.EngineVersion < EngineVersion,
		}
		hashData := normalizeProxyNetworkForHash(d)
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
			out[ModuleAppearance] = synthMeta(appearanceModule{}, raw, 1, normalizeAppearanceForHash(d))
		}
	}

	return out
}

var syncRuleSetTagRe = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._@!-]{0,63}$`)

func validateSyncRuleSetTag(raw string) (string, bool) {
	tag := strings.ToLower(strings.TrimSpace(raw))
	if tag == "" || strings.Contains(tag, "..") || !syncRuleSetTagRe.MatchString(tag) {
		return "", false
	}
	switch tag {
	case "geosite-private", "geosite-cn", "geosite-geolocation-!cn", "geosite-telegram",
		"geosite-category-ai-!cn", "geosite-category-ads-all", "geoip-cn":
		return "", false
	}
	return tag, true
}

func canProjectV1(modules map[string]ModuleEnvelope) bool {
	subs, hasSubs := modules[ModuleSubscriptions]
	routing, hasRouting := modules[ModuleRouting]
	if !hasSubs || subs.Version != 1 || !hasRouting || routing.Version != 1 {
		return false
	}
	for _, id := range AllModuleIDs {
		env, exists := modules[id]
		if !exists {
			continue
		}
		if env.Version == 1 && validateModuleStructure(id, env) != nil {
			return false
		}
	}
	return true
}

func validateModuleStructure(id string, env ModuleEnvelope) error {
	return validateModuleStructureForPlatform(id, env, "")
}

func validateModuleStructureForPlatform(id string, env ModuleEnvelope, targetPlatform string) error {
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(env.Data, &obj); err != nil || obj == nil {
		return fmt.Errorf("module %s payload is not a JSON object", id)
	}
	checkArrayField := func(raw json.RawMessage, field string) (int, error) {
		trimmed := bytes.TrimSpace(raw)
		if len(trimmed) == 0 {
			return 0, fmt.Errorf("module %s missing required %s field", id, field)
		}
		if bytes.Equal(trimmed, []byte("null")) {
			return 0, nil
		}
		var arr []json.RawMessage
		if err := json.Unmarshal(trimmed, &arr); err != nil {
			return 0, fmt.Errorf("module %s has invalid %s field", id, field)
		}
		return len(arr), nil
	}
	switch id {
	case ModuleSubscriptions:
		gRaw, okG := obj["groups"]
		pRaw, okP := obj["profiles"]
		if !okG || !okP {
			return fmt.Errorf("subscriptions module missing required groups/profiles fields")
		}
		if _, err := checkArrayField(gRaw, "groups"); err != nil {
			return err
		}
		pCount, err := checkArrayField(pRaw, "profiles")
		if err != nil {
			return err
		}
		// P1-05 & P1-08 (T11): Reject negative itemCount and ANY non-zero itemCount mismatch
		// (both empty-array truncation and non-empty truncation like 100 -> 1).
		if env.ItemCount < 0 {
			return fmt.Errorf("subscriptions module has negative itemCount %d", env.ItemCount)
		}
		if env.ItemCount > 0 && pCount != env.ItemCount {
			return fmt.Errorf("subscriptions module declares %d nodes but contains %d profiles", env.ItemCount, pCount)
		}
		var decoded subscriptionsData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("subscriptions module decode failed: %w", err)
		}
		groupIDs := make(map[int64]struct{}, len(decoded.Groups))
		for _, g := range decoded.Groups {
			if g.ID <= 0 || g.ID == 1<<63-1 {
				return fmt.Errorf("invalid subscription group id")
			}
			if g.ID > 0 {
				if _, dup := groupIDs[g.ID]; dup {
					return fmt.Errorf("subscriptions module contains duplicate group id %d", g.ID)
				}
				groupIDs[g.ID] = struct{}{}
			}
		}
		profileIDs := make(map[int64]struct{}, len(decoded.Profiles))
		for _, p := range decoded.Profiles {
			if p.ID <= 0 || p.ID == 1<<63-1 {
				return fmt.Errorf("invalid subscription profile id")
			}
			if p.ID > 0 {
				if _, dup := profileIDs[p.ID]; dup {
					return fmt.Errorf("subscriptions module contains duplicate profile id %d", p.ID)
				}
				profileIDs[p.ID] = struct{}{}
			}
			// P1-08 (T12): Any positive groupId reference MUST resolve to a declared group even
			// when `groups` is empty.
			if p.GroupID > 0 {
				if _, exists := groupIDs[p.GroupID]; !exists {
					return fmt.Errorf("subscriptions module profile %d references unknown groupId %d", p.ID, p.GroupID)
				}
			}
		}
	case ModuleRouting:
		rRaw, ok := obj["rules"]
		if !ok {
			return fmt.Errorf("routing module missing required rules field")
		}
		rCount, err := checkArrayField(rRaw, "rules")
		if err != nil {
			return err
		}
		if env.ItemCount < 0 {
			return fmt.Errorf("routing module has negative itemCount %d", env.ItemCount)
		}
		if env.ItemCount > 0 && rCount != env.ItemCount {
			return fmt.Errorf("routing module declares %d items but contains %d rules", env.ItemCount, rCount)
		}
		var decoded routingData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("routing module decode failed: %w", err)
		}
		// P1-10A (T27): Reject duplicate positive rule IDs and duplicate routing profile IDs.
		seenRuleIDs := make(map[int64]struct{}, len(decoded.Rules))
		for _, r := range decoded.Rules {
			if strings.TrimSpace(r.Outbound) == "" {
				return fmt.Errorf("routing rule %d missing outbound", r.ID)
			}
			if r.ID > 0 {
				if _, dup := seenRuleIDs[r.ID]; dup || r.ID == 1<<63-1 {
					return fmt.Errorf("routing module contains duplicate rule id %d", r.ID)
				}
				seenRuleIDs[r.ID] = struct{}{}
			}
		}
		seenRPIDs := make(map[string]struct{}, len(decoded.RoutingProfiles))
		for _, rp := range decoded.RoutingProfiles {
			id := strings.TrimSpace(rp.ID)
			if id == "" {
				return fmt.Errorf("blank routing profile id")
			}
			if id != "" {
				if _, dup := seenRPIDs[id]; dup {
					return fmt.Errorf("routing module contains duplicate routing profile id %q", id)
				}
				seenRPIDs[id] = struct{}{}
			}
		}
	case ModulePolicyGroups:
		pgRaw, ok := obj["policyGroups"]
		if !ok {
			return fmt.Errorf("policy_groups module missing required policyGroups field")
		}
		pgCount, err := checkArrayField(pgRaw, "policyGroups")
		if err != nil {
			return err
		}
		if env.ItemCount < 0 {
			return fmt.Errorf("policy_groups module has negative itemCount %d", env.ItemCount)
		}
		if env.ItemCount > 0 && pgCount != env.ItemCount {
			return fmt.Errorf("policy_groups module declares %d items but contains %d policyGroups", env.ItemCount, pgCount)
		}
		var decoded policyGroupsData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("policy_groups module decode failed: %w", err)
		}
		// P1-10A: Enforce composite uniqueness (tag, originGroupId) and non-empty tag.
		type pgKey struct {
			tag    string
			origin int64
		}
		seenPG := make(map[pgKey]struct{}, len(decoded.PolicyGroups))
		seenIDs := map[int64]bool{}
		for _, pg := range decoded.PolicyGroups {
			cleanTag := strings.TrimSpace(pg.Tag)
			if pg.ID > 0 && (pg.ID == 1<<63-1 || seenIDs[pg.ID]) {
				return fmt.Errorf("invalid or duplicate policy group id")
			}
			seenIDs[pg.ID] = true
			if cleanTag == "" || strings.EqualFold(cleanTag, "direct") || strings.EqualFold(cleanTag, "block") {
				return fmt.Errorf("policy_groups module contains blank group tag")
			}
			origin := pg.OriginGroupId
			if origin < 0 {
				origin = 0
			}
			k := pgKey{tag: cleanTag, origin: origin}
			if _, dup := seenPG[k]; dup {
				return fmt.Errorf("policy_groups module contains duplicate group (%q, origin=%d)", cleanTag, origin)
			}
			seenPG[k] = struct{}{}
		}
	case ModuleCustomRuleSets:
		rsRaw, ok := obj["customRuleSets"]
		if !ok {
			return fmt.Errorf("custom_rulesets module missing required customRuleSets field")
		}
		rsCount, err := checkArrayField(rsRaw, "customRuleSets")
		if err != nil {
			return err
		}
		if env.ItemCount < 0 {
			return fmt.Errorf("custom_rulesets module has negative itemCount %d", env.ItemCount)
		}
		if env.ItemCount > 0 && rsCount != env.ItemCount {
			return fmt.Errorf("custom_rulesets module declares %d items but contains %d customRuleSets", env.ItemCount, rsCount)
		}
		var decoded customRuleSetsData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("custom_rulesets module decode failed: %w", err)
		}
		// P1-10B (T27): Validate every element's tag/uniqueness/source URL so invalid entries
		// cannot pass array-length checks and later be dropped into a silent wipe.
		seenTags := make(map[string]struct{}, len(decoded.CustomRuleSets))
		for _, rs := range decoded.CustomRuleSets {
			tag, okTag := validateSyncRuleSetTag(rs.Tag)
			if !okTag {
				return fmt.Errorf("custom_rulesets module contains invalid or bundled tag %q", rs.Tag)
			}
			if _, dup := seenTags[tag]; dup {
				return fmt.Errorf("custom_rulesets module contains duplicate tag %q", tag)
			}
			seenTags[tag] = struct{}{}
			if !strings.EqualFold(strings.TrimSpace(rs.SourceType), "CATALOG") && strings.TrimSpace(rs.URL) == "" {
				return fmt.Errorf("custom_rulesets module entry %q is missing source URL", tag)
			}
		}
	case ModuleProxyNetwork:
		// P1-10C (T27): Reject empty `{}` proxy_network objects that would reset valid settings.
		modeRaw, hasMode := obj["outboundMode"]
		var modeStr string
		if !hasMode || json.Unmarshal(modeRaw, &modeStr) != nil {
			return fmt.Errorf("proxy_network module missing required outboundMode")
		}
		switch strings.ToUpper(strings.TrimSpace(modeStr)) {
		case "RULE", "GLOBAL", "DIRECT":
		default:
			return fmt.Errorf("proxy_network module has invalid outboundMode %q", modeStr)
		}
		for _, key := range []string{"strictRoute", "allowLan", "bypassLan", "bypassLanInCore", "sniffEnabled", "resolveDestination", "enableDnsRouting", "enableFakeDns"} {
			if v := string(obj[key]); v != "true" && v != "false" {
				return fmt.Errorf("proxy_network missing %s", key)
			}
		}
		var decoded proxyNetworkData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("proxy_network module decode failed: %w", err)
		}
	case ModulePerApp:
		byPlatRaw, hasPlat := obj["byPlatform"]
		if !hasPlat {
			return fmt.Errorf("per_app module missing required byPlatform object")
		}
		var platMap map[string]json.RawMessage
		if err := json.Unmarshal(byPlatRaw, &platMap); err != nil || platMap == nil {
			return fmt.Errorf("per_app module has invalid byPlatform object")
		}
		for platform, raw := range platMap {
			switch platform {
			case "android", "windows", "linux", "darwin":
			default:
				continue
			}
			// When validating a pull/inspect for a specific OS, do not let a legacy/foreign
			// platform slice block applying this platform's own valid per-app snapshot.
			if targetPlatform != "" && !strings.EqualFold(platform, targetPlatform) {
				var objCheck map[string]json.RawMessage
				if json.Unmarshal(raw, &objCheck) != nil || objCheck == nil {
					return fmt.Errorf("invalid per_app snapshot for %s", platform)
				}
				continue
			}
			var flags struct {
				Enabled *bool `json:"perAppEnabled"`
				Bypass  *bool `json:"perAppBypassMode"`
			}
			if json.Unmarshal(raw, &flags) != nil || flags.Enabled == nil || flags.Bypass == nil {
				return fmt.Errorf("invalid per_app snapshot for %s", platform)
			}
		}
		var decoded perAppData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("per_app module decode failed: %w", err)
		}
	case ModuleAppearance:
		var decoded appearanceData
		if err := json.Unmarshal(env.Data, &decoded); err != nil {
			return fmt.Errorf("appearance module decode failed: %w", err)
		}
		if len(obj) == 0 || (strings.TrimSpace(decoded.ThemeMode) == "" && strings.TrimSpace(decoded.Language) == "") {
			return fmt.Errorf("appearance module missing required themeMode/language fields")
		}
	}
	return nil
}

func decodeSubsFromEnvelope(env ModuleEnvelope, exists bool) (*subscriptionsData, bool) {
	if !exists || env.Version != 1 {
		return nil, false
	}
	if validateModuleStructure(ModuleSubscriptions, env) != nil {
		return nil, false
	}
	var data subscriptionsData
	if json.Unmarshal(env.Data, &data) != nil {
		return nil, false
	}
	return &data, true
}

func emptyGroupReconciliation() preservedGroupReconciliation {
	return preservedGroupReconciliation{
		confirmed:   map[int64]int64{},
		remap:       map[int64]int64{},
		staleIDs:    map[int64]struct{}{},
		validNewIDs: map[int64]struct{}{},
	}
}

func emptyNodeReconciliation() preservedNodeReconciliation {
	return preservedNodeReconciliation{
		confirmed:   map[int64]int64{},
		remap:       map[int64]int64{},
		staleIDs:    map[int64]struct{}{},
		validNewIDs: map[int64]struct{}{},
	}
}

func reconcileModuleEnvelope(
	id string,
	env ModuleEnvelope,
	nodeRec preservedNodeReconciliation,
	groupRec preservedGroupReconciliation,
) (ModuleEnvelope, error) {
	if env.Version != 1 {
		return env, nil
	}
	// P1-07 (T10): Validate structural integrity BEFORE decoding/re-serializing any preserved
	// remote module so a corrupted module is never laundered into a valid empty module.
	if err := validateModuleStructure(id, env); err != nil {
		return env, fmt.Errorf("cannot reconcile corrupted remote module %s: %w", id, err)
	}
	switch id {
	case ModuleRouting:
		var data routingData
		if err := json.Unmarshal(env.Data, &data); err != nil {
			return env, fmt.Errorf("decode routing module: %w", err)
		}
		kept := make([]model.RoutingRule, 0, len(data.Rules))
		for _, r := range data.Rules {
			mappedOrigin, ok := groupRec.remapOriginGroupID(r.OriginGroupId)
			if !ok {
				continue
			}
			r.OriginGroupId = mappedOrigin
			r.Outbound = nodeRec.reconcileRuleOutbound(r.Outbound)
			kept = append(kept, r)
		}
		data.Rules = nonNilSlice(kept)
		for i := range data.RoutingProfiles {
			rp := &data.RoutingProfiles[i]
			if origin, ok := groupRec.remapOriginGroupID(rp.OriginGroupId); ok {
				rp.OriginGroupId = origin
			}
			rp.DefaultOutbound = nodeRec.reconcileRuleOutbound(rp.DefaultOutbound)
		}
		finals := map[int64]string{}
		for id, ref := range data.FullConfigFinals {
			if gid, ok := groupRec.confirmed[id]; ok {
				finals[gid] = nodeRec.reconcileFinal(ref)
			}
		}
		data.FullConfigFinals = finals
		raw, err := json.Marshal(data)
		if err != nil {
			return env, fmt.Errorf("encode routing module: %w", err)
		}
		env.Data = raw
		env.ItemCount = len(data.Rules)
		env.Hash = canonicalHash(normalizeRoutingForHash(data))
	case ModulePolicyGroups:
		var data policyGroupsData
		if err := json.Unmarshal(env.Data, &data); err != nil {
			return env, fmt.Errorf("decode policy_groups module: %w", err)
		}
		kept := make([]model.PolicyGroup, 0, len(data.PolicyGroups))
		for _, pg := range data.PolicyGroups {
			mappedOrigin, ok := groupRec.remapOriginGroupID(pg.OriginGroupId)
			if !ok {
				continue
			}
			pg.OriginGroupId = mappedOrigin
			kept = append(kept, nodeRec.reconcilePolicyGroup(pg, &groupRec))
		}
		data.PolicyGroups = nonNilSlice(kept)
		raw, err := json.Marshal(data)
		if err != nil {
			return env, fmt.Errorf("encode policy_groups module: %w", err)
		}
		env.Data = raw
		env.ItemCount = len(data.PolicyGroups)
		env.Hash = canonicalHash(normalizePolicyGroupsForHash(data))
	case ModuleProxyNetwork:
		var data proxyNetworkData
		if err := json.Unmarshal(env.Data, &data); err != nil {
			return env, fmt.Errorf("decode proxy_network module: %w", err)
		}
		nextOverride := nodeRec.reconcileOverrideJSON(data.OverrideJson)
		if nextOverride != data.OverrideJson {
			data.OverrideJson = nextOverride
			raw, err := json.Marshal(data)
			if err != nil {
				return env, fmt.Errorf("encode proxy_network module: %w", err)
			}
			env.Data = raw
			env.Hash = canonicalHash(normalizeProxyNetworkForHash(data))
		}
	}
	return env, nil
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
	if len(selected) == 0 {
		return SyncPayload{}, nil, fmt.Errorf("unknown sync module selection")
	}
	modules := e.NormalizePayload(remoteOrNil(prevRemote))
	prevSubsEnv, hasPrevSubs := modules[ModuleSubscriptions]
	depMods := []string{ModuleRouting, ModulePolicyGroups, ModuleProxyNetwork}
	if hasPrevSubs && prevSubsEnv.Version == 1 && validateModuleStructure(ModuleSubscriptions, prevSubsEnv) != nil {
		pushingSubs := slices.Contains(selected, ModuleSubscriptions)
		if !pushingSubs {
			for _, depID := range depMods {
				if slices.Contains(selected, depID) {
					return SyncPayload{}, nil, fmt.Errorf("remote subscriptions module is corrupted; cannot push %s without replacing subscriptions", depID)
				}
			}
		} else {
			for _, depID := range depMods {
				if !slices.Contains(selected, depID) {
					if depEnv, exists := modules[depID]; exists && depEnv.Version == 1 {
						return SyncPayload{}, nil, fmt.Errorf("remote subscriptions module is corrupted; include %s when replacing subscriptions", depID)
					}
				}
			}
		}
	}
	prevRemoteSubs, prevRemoteSubsOK := decodeSubsFromEnvelope(prevSubsEnv, hasPrevSubs)
	var pushed []string

	for _, id := range selected {
		mod, ok := e.byID[id]
		if !ok {
			continue
		}
		var prevEnv *ModuleEnvelope
		if existing, exists := modules[id]; exists {
			if existing.Version > mod.Version() {
				// Preserve higher-version remote module envelope untouched instead of downgrading to v1.
				continue
			}
			cp := existing
			prevEnv = &cp
		}
		env, err := mod.Export(local, platform, prevEnv)
		if err != nil {
			return SyncPayload{}, nil, fmt.Errorf("export sync module %s: %w", id, err)
		}
		modules[id] = env
		pushed = append(pushed, id)
	}

	// P1-01 & P1-07: Maintain node/group reference consistency across cloud modules on split pushes,
	// rejecting corrupted remote dependent modules instead of laundering them into valid empties.
	if slices.Contains(pushed, ModuleSubscriptions) {
		groupRec := emptyGroupReconciliation()
		nodeRec := emptyNodeReconciliation()
		if prevRemoteSubsOK {
			groupRec = buildPreservedGroupReconciliation(prevRemoteSubs.Groups, local.Groups)
			nodeRec = buildPreservedNodeReconciliationWithGroups(
				prevRemoteSubs.Profiles, local.Profiles, &groupRec, prevRemoteSubs.Groups, local.Groups,
			)
		}
		for _, depID := range depMods {
			if slices.Contains(pushed, depID) {
				continue
			}
			if preserved, exists := modules[depID]; exists {
				nextEnv, err := reconcileModuleEnvelope(depID, preserved, nodeRec, groupRec)
				if err != nil {
					return SyncPayload{}, nil, err
				}
				modules[depID] = nextEnv
			}
		}
	} else if prevRemoteSubsOK {
		groupRec := buildPreservedGroupReconciliation(local.Groups, prevRemoteSubs.Groups)
		nodeRec := buildPreservedNodeReconciliationWithGroups(
			local.Profiles, prevRemoteSubs.Profiles, &groupRec, local.Groups, prevRemoteSubs.Groups,
		)
		for _, depID := range depMods {
			if !slices.Contains(pushed, depID) {
				continue
			}
			if newlyPushed, exists := modules[depID]; exists {
				nextEnv, err := reconcileModuleEnvelope(depID, newlyPushed, nodeRec, groupRec)
				if err != nil {
					return SyncPayload{}, nil, err
				}
				modules[depID] = nextEnv
			}
		}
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
	// Apply every compatible known module in `modules` onto `projected` to keep v1 fields 100% in sync,
	// propagating any apply/decode failure instead of silently ignoring it (P1-07).
	for _, mod := range e.ordered {
		if env, ok := modules[mod.ID()]; ok && env.Version == mod.Version() && validateModuleStructure(mod.ID(), env) == nil {
			if _, err := mod.Apply(&projected, env, platform); err != nil {
				return SyncPayload{}, nil, fmt.Errorf("project sync module %s: %w", mod.ID(), err)
			}
		}
	}
	// V1 readers cannot see module selection. Never project a standalone
	// FULL_CONFIG final into a document that does not include its routing.
	if env, ok := modules[ModuleRouting]; ok && env.Version == 1 && validateModuleStructure(ModuleRouting, env) == nil {
		var data routingData
		if err := json.Unmarshal(env.Data, &data); err != nil {
			return SyncPayload{}, nil, err
		}
		bindRouting(projected.Groups, data)
	} else if slices.Contains(pushed, ModuleSubscriptions) {
		for i := range projected.Groups {
			projected.Groups[i].ImportMode = "NODES_ONLY"
			projected.Groups[i].FinalOutbound = ""
		}
	}
	for i := range projected.Groups {
		projected.Groups[i].PendingSyncRouting = false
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
	effectiveSchema := SchemaVersion
	if !canProjectV1(modules) {
		effectiveSchema = 0
	}
	payload := SyncPayload{
		SchemaVersion:   effectiveSchema,
		EngineVersion:   EngineVersion,
		UpdatedAtMs:     now,
		DeviceName:      DeviceName(),
		Platform:        platform,
		Groups:          nonNilSlice(projected.Groups),
		Profiles:        nonNilSlice(projected.Profiles),
		Rules:           nonNilSlice(projected.Rules),
		RoutingProfiles: nonNilSlice(projected.RoutingProfiles),
		PolicyGroups:    nonNilSlice(projected.PolicyGroups),
		CustomRuleSets:  nonNilSlice(projected.CustomRuleSets),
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
			LocalDnsDomainSuffixes: strings.TrimSpace(projected.Settings.LocalDnsDomainSuffixes),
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
	return payload, pushed, nil
}

func remoteOrNil(p *SyncPayload) *SyncPayload { return p }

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
	if len(selected) == 0 {
		return local, nil, fmt.Errorf("unknown sync module selection")
	}
	modules := e.NormalizePayload(remote)
	subEnv, subPresent := modules[ModuleSubscriptions]
	includeSubscriptions := slices.Contains(selected, ModuleSubscriptions) && subPresent && subEnv.Version == 1

	// P1-08: Validate structural completeness of every selected v1 module BEFORE mutating state.
	for _, id := range selected {
		mod, ok := e.byID[id]
		if !ok {
			continue
		}
		env, exists := modules[id]
		if !exists || env.Version != mod.Version() {
			continue
		}
		if err := validateModuleStructureForPlatform(id, env, platform); err != nil {
			return local, nil, err
		}
	}

	// When pulling routing, policy_groups, or proxy_network WITHOUT subscriptions, reconcile
	// incoming remote `node:<id>` and `sourceGroupIds` references against local groups/profiles
	// using remote's read-only subscriptions module (or fail closed if absent).
	var incomingGroupRec *preservedGroupReconciliation
	var incomingNodeRec *preservedNodeReconciliation
	var remoteSubsData *subscriptionsData
	if !includeSubscriptions {
		if subData, ok := decodeSubsFromEnvelope(subEnv, subPresent); ok {
			remoteSubsData = subData
			gRec := buildPreservedGroupReconciliation(subData.Groups, local.Groups)
			nRec := buildPreservedNodeReconciliationWithGroups(subData.Profiles, local.Profiles, &gRec, subData.Groups, local.Groups)
			incomingGroupRec = &gRec
			incomingNodeRec = &nRec
		} else {
			gRec := emptyGroupReconciliation()
			nRec := emptyNodeReconciliation()
			incomingGroupRec = &gRec
			incomingNodeRec = &nRec
		}
	}

	var routes routingData
	if env, ok := modules[ModuleRouting]; ok && env.Version == 1 && slices.Contains(selected, ModuleRouting) {
		if err := json.Unmarshal(env.Data, &routes); err != nil {
			return local, nil, err
		}
	}
	var applied []string
	overrideWasImported := false
	for _, id := range selected {
		mod, ok := e.byID[id]
		if !ok {
			continue
		}
		env, exists := modules[id]
		if !exists || env.Version != mod.Version() {
			continue
		}
		var preservedSubRules []model.RoutingRule
		var preservedSubPolicyGroups []model.PolicyGroup
		if !includeSubscriptions && id == ModuleRouting {
			for _, r := range next.Rules {
				if r.OriginGroupId > 0 {
					preservedSubRules = append(preservedSubRules, r)
				}
			}
		}
		if !includeSubscriptions && id == ModulePolicyGroups {
			for _, pg := range next.PolicyGroups {
				if pg.OriginGroupId > 0 {
					preservedSubPolicyGroups = append(preservedSubPolicyGroups, pg)
				}
			}
		}
		if id == ModuleProxyNetwork {
			var netData proxyNetworkData
			if json.Unmarshal(env.Data, &netData) == nil && (!netData.LegacyV1 || netData.OverrideJson != "") {
				overrideWasImported = true
			}
		}
		didApply, err := mod.Apply(&next, env, platform)
		if err != nil {
			return local, nil, err
		}
		if didApply {
			if !includeSubscriptions && id == ModuleRouting {
				remoteRulesAll := append([]model.RoutingRule(nil), next.Rules...)
				if incomingNodeRec != nil {
					for i := range next.Rules {
						next.Rules[i].Outbound = incomingNodeRec.reconcileRuleOutbound(next.Rules[i].Outbound)
					}
				}
				// P1-06 (T23): If a previously demoted local subscription matches a remote
				// FULL_CONFIG subscription, restore its exclusive rules AND promote its ImportMode
				// + FinalOutbound atomically now that `routing` is being pulled!
				restoredSubGroupIDs := make(map[int64]bool)
				var restoredSubRules []model.RoutingRule
				if remoteSubsData != nil && incomingGroupRec != nil {
					localIdxByID := make(map[int64]int, len(next.Groups))
					for idx, lg := range next.Groups {
						localIdxByID[lg.ID] = idx
					}
					for _, rg := range remoteSubsData.Groups {
						if !strings.EqualFold(rg.ImportMode, "FULL_CONFIG") && strings.TrimSpace(rg.FinalOutbound) == "" {
							continue
						}
						localGID, ok := incomingGroupRec.confirmed[rg.ID]
						if !ok {
							continue
						}
						idx, exists := localIdxByID[localGID]
						if !exists || !next.Groups[idx].PendingSyncRouting || strings.EqualFold(next.Groups[idx].ImportMode, "FULL_CONFIG") {
							continue
						}
						start := len(restoredSubRules)
						for _, r := range remoteRulesAll {
							if r.OriginGroupId != rg.ID {
								continue
							}
							r.ID = 0
							r.OriginGroupId = localGID
							if incomingNodeRec != nil {
								r.Outbound = incomingNodeRec.reconcileRuleOutbound(r.Outbound)
							}
							restoredSubRules = append(restoredSubRules, r)
						}
						ref, bound := routes.FullConfigFinals[rg.ID]
						if !bound {
							if len(restoredSubRules) == start {
								continue
							}
							ref = rg.FinalOutbound
						}
						restoredSubGroupIDs[localGID] = true
						next.Groups[idx].ImportMode = "FULL_CONFIG"
						next.Groups[idx].PendingSyncRouting = false
						next.Groups[idx].FinalOutbound = incomingNodeRec.reconcileFinal(ref)
					}
				}
				filteredPreserved := make([]model.RoutingRule, 0, len(preservedSubRules))
				for _, r := range preservedSubRules {
					if !restoredSubGroupIDs[r.OriginGroupId] {
						filteredPreserved = append(filteredPreserved, r)
					}
				}
				filteredPreserved = append(filteredPreserved, restoredSubRules...)
				next.Rules = mergeGlobalRulesPreservingSubRules(next.Rules, filteredPreserved)
			}
			if !includeSubscriptions && id == ModulePolicyGroups {
				if incomingNodeRec != nil {
					for i := range next.PolicyGroups {
						next.PolicyGroups[i] = incomingNodeRec.reconcilePolicyGroup(next.PolicyGroups[i], incomingGroupRec)
					}
				}
				eligible := map[int64]bool{}
				for _, g := range local.Groups {
					eligible[g.ID] = g.PendingSyncRouting || strings.EqualFold(g.ImportMode, "FULL_CONFIG")
				}
				for _, pg := range preservedSubPolicyGroups {
					delete(eligible, pg.OriginGroupId)
				}
				for _, pg := range next.PolicyGroups {
					if gid, ok := incomingGroupRec.confirmed[pg.OriginGroupId]; ok && eligible[gid] {
						pg.ID = 0
						pg.OriginGroupId = gid
						preservedSubPolicyGroups = append(preservedSubPolicyGroups, pg)
					}
				}
				next.PolicyGroups = mergeGlobalPolicyGroupsPreservingSubGroups(next.PolicyGroups, preservedSubPolicyGroups)
			}
			// P1-04: Only reconcile overrideJson against remote->local mapping when overrideJson
			// was actually imported from remote (never rewrite local override on legacy v1 backups).
			if !includeSubscriptions && id == ModuleProxyNetwork && overrideWasImported && incomingNodeRec != nil {
				next.Settings.OverrideJson = incomingNodeRec.reconcileOverrideJSON(next.Settings.OverrideJson)
			}
			applied = append(applied, id)
		}
	}
	// The legacy projection still carries these fields. Applying a backup must
	// never change an active device's routing mode or display preferences.
	next.Settings.OutboundMode = local.Settings.OutboundMode
	next.Settings.ProxySortMode = local.Settings.ProxySortMode
	next.Settings.ProxyGridColumns = local.Settings.ProxyGridColumns
	var groupRec preservedGroupReconciliation
	var nodeRec preservedNodeReconciliation
	if slices.Contains(applied, ModuleSubscriptions) {
		groupRec = buildPreservedGroupReconciliation(local.Groups, next.Groups)
		nodeRec = buildPreservedNodeReconciliationWithGroups(local.Profiles, next.Profiles, &groupRec, local.Groups, next.Groups)
		restoreLocalMeasurements(local, &next, groupRec, nodeRec)
		reconcileSelectedSettings(&next.Settings, nodeRec, groupRec, next.Groups, next.Profiles)
		routingApplied := slices.Contains(applied, ModuleRouting)
		policyApplied := slices.Contains(applied, ModulePolicyGroups)
		if routingApplied {
			bindRouting(next.Groups, routes)
		} else {
			keptRules := make([]model.RoutingRule, 0, len(next.Rules))
			keptByOrigin := make(map[int64]int)
			for _, r := range next.Rules {
				mappedOrigin, ok := groupRec.remapOriginGroupID(r.OriginGroupId)
				if !ok {
					// Old subscription was removed or its group ID was reassigned to a different subscription.
					continue
				}
				r.OriginGroupId = mappedOrigin
				r.Outbound = nodeRec.reconcileRuleOutbound(r.Outbound)
				keptRules = append(keptRules, r)
				if mappedOrigin > 0 {
					keptByOrigin[mappedOrigin]++
				}
			}
			next.Rules = keptRules

			// P1-06 (T23): Never activate FULL_CONFIG + FinalOutbound (e.g. "direct") without its
			// exclusive routing rules. Preserve local FULL_CONFIG metadata when refreshing a matched
			// local FULL_CONFIG subscription; demote new/unmatched ones to NODES_ONLY until routing arrives.
			localByID := make(map[int64]model.ProxyGroup, len(local.Groups))
			for _, lg := range local.Groups {
				localByID[lg.ID] = lg
			}
			newToOldLocal := make(map[int64]model.ProxyGroup, len(groupRec.confirmed))
			for oldID, newID := range groupRec.confirmed {
				if lg, ok := localByID[oldID]; ok {
					newToOldLocal[newID] = lg
				}
			}
			for i := range next.Groups {
				g := &next.Groups[i]
				if !strings.EqualFold(g.ImportMode, "FULL_CONFIG") && strings.TrimSpace(g.FinalOutbound) == "" {
					continue
				}
				matchedLocal, ok := newToOldLocal[g.ID]
				if ok && strings.EqualFold(matchedLocal.ImportMode, "FULL_CONFIG") &&
					(keptByOrigin[g.ID] > 0 || strings.TrimSpace(matchedLocal.FinalOutbound) != "") {
					g.ImportMode = matchedLocal.ImportMode
					g.FinalOutbound = nodeRec.reconcileFinal(matchedLocal.FinalOutbound)
				} else {
					g.ImportMode = "NODES_ONLY"
					g.FinalOutbound = ""
					g.PendingSyncRouting = true
				}
			}
		}
		if !policyApplied {
			keptPGs := make([]model.PolicyGroup, 0, len(next.PolicyGroups))
			for _, pg := range next.PolicyGroups {
				mappedOrigin, ok := groupRec.remapOriginGroupID(pg.OriginGroupId)
				if !ok {
					continue
				}
				pg.OriginGroupId = mappedOrigin
				keptPGs = append(keptPGs, nodeRec.reconcilePolicyGroup(pg, &groupRec))
			}
			next.PolicyGroups = keptPGs
		}
		if !overrideWasImported {
			// P1-03 & P1-04: Reconcile preserved local overrideJson node refs whenever subscriptions
			// changed and overrideJson remained local (including legacy v1 proxy_network backups).
			next.Settings.OverrideJson = nodeRec.reconcileOverrideJSON(next.Settings.OverrideJson)
		}
	}
	if slices.Contains(applied, ModulePolicyGroups) {
		restoreLocalSelections(local.PolicyGroups, &next, groupRec, nodeRec)
	}
	next.Settings.SyncLastAtMs = model.NowMs()
	next.Settings.SyncLastDevice = remote.DeviceName
	return next, applied, nil
}

// Cloud telemetry is absent or belongs to another device, including in v1
// backups. Match the original account, never just its database row number.
func restoreLocalMeasurements(local SyncState, next *SyncState, groups preservedGroupReconciliation, nodes preservedNodeReconciliation) {
	oldGroups := make(map[int64]model.ProxyGroup, len(local.Groups))
	for _, g := range local.Groups {
		if id, ok := groups.confirmed[g.ID]; ok {
			oldGroups[id] = g
		}
	}
	for i := range next.Groups {
		g := &next.Groups[i]
		old, ok := oldGroups[g.ID]
		if ok && strings.TrimSpace(old.SubscriptionUrl) == strings.TrimSpace(g.SubscriptionUrl) {
			g.LastUpdatedMs, g.UploadBytes, g.DownloadBytes = old.LastUpdatedMs, old.UploadBytes, old.DownloadBytes
			g.TotalBytes, g.ExpireMs = old.TotalBytes, old.ExpireMs
		} else {
			g.LastUpdatedMs, g.UploadBytes, g.DownloadBytes, g.TotalBytes, g.ExpireMs = 0, -1, -1, -1, -1
		}
	}
	oldProfiles := make(map[int64]*model.ProxyProfile, len(local.Profiles))
	for i := range local.Profiles {
		p := &local.Profiles[i]
		if id, ok := nodes.confirmed[p.ID]; ok {
			oldProfiles[id] = p
		}
	}
	now := model.NowMs()
	for i := range next.Profiles {
		p := &next.Profiles[i]
		old := oldProfiles[p.ID]
		p.TxBytes, p.RxBytes, p.CreatedAt, p.LatencyMs = 0, 0, now, -1
		if old == nil || groups.confirmed[old.GroupID] != p.GroupID || profileAccountSecret(*old) != profileAccountSecret(*p) {
			continue
		}
		p.TxBytes, p.RxBytes, p.CreatedAt = old.TxBytes, old.RxBytes, old.CreatedAt
		if strings.EqualFold(old.Config.Server, p.Config.Server) && old.Config.ServerPort == p.Config.ServerPort {
			p.LatencyMs = old.LatencyMs
		}
	}
}

// Scope choices by subscription, and keep the backup's choice if the old one no longer applies.
func restoreLocalSelections(previous []model.PolicyGroup, next *SyncState, groups preservedGroupReconciliation, nodes preservedNodeReconciliation) {
	type key struct {
		origin int64
		tag    string
	}
	selections := make(map[key]string, len(previous))
	for _, pg := range previous {
		if groups.confirmed != nil {
			origin, ok := groups.remapOriginGroupID(pg.OriginGroupId)
			if !ok {
				continue
			}
			pg.OriginGroupId = origin
			pg = nodes.reconcilePolicyGroup(pg, &groups)
		}
		if strings.TrimSpace(pg.Selected) != "" {
			selections[key{pg.OriginGroupId, pg.Tag}] = pg.Selected
		}
	}
	var profiles map[int64]*model.ProxyProfile
	for i := range next.PolicyGroups {
		pg := &next.PolicyGroups[i]
		sel, ok := selections[key{pg.OriginGroupId, pg.Tag}]
		if !ok {
			continue
		}
		if slices.Contains(pg.MemberRefs, sel) {
			pg.Selected = sel
			continue
		}
		id, node := parseNodeRefID(sel)
		if !node || (!pg.IncludeAllNodes && len(pg.SourceGroupIds) == 0) {
			continue
		}
		if profiles == nil {
			profiles = make(map[int64]*model.ProxyProfile, len(next.Profiles))
			for j := range next.Profiles {
				profiles[next.Profiles[j].ID] = &next.Profiles[j]
			}
		}
		if p := profiles[id]; p != nil && topology.MatchesDynamicMember(topology.PolicyGroupInput{
			OriginGroupID: pg.OriginGroupId, SourceGroupIds: pg.SourceGroupIds,
			IncludeAllNodes: pg.IncludeAllNodes, IncludeRegex: pg.IncludeRegex, ExcludeRegex: pg.ExcludeRegex,
		}, topology.ProfileInput{
			ID: p.ID, GroupID: p.GroupID, Name: p.Name, Protocol: string(p.Protocol), Config: p.Config.TopologyConfig(),
		}, next.Settings.SelectedGroupId) {
			pg.Selected = sel
		}
	}
}

type preservedGroupReconciliation struct {
	confirmed   map[int64]int64
	remap       map[int64]int64
	staleIDs    map[int64]struct{}
	validNewIDs map[int64]struct{}
}

func (r preservedGroupReconciliation) remapOriginGroupID(originID int64) (int64, bool) {
	if originID <= 0 {
		return 0, true
	}
	nextID, ok := r.confirmed[originID]
	return nextID, ok
}

func (r preservedGroupReconciliation) reconcileSourceGroupIDs(ids []int64) ([]int64, bool) {
	hadExplicitPositive := false
	hasActiveSentinel := false
	seen := make(map[int64]struct{}, len(ids))
	out := make([]int64, 0, len(ids))
	for _, gid := range ids {
		if gid < 0 {
			if gid == -1 {
				hasActiveSentinel = true
			}
			if _, dup := seen[gid]; !dup {
				seen[gid] = struct{}{}
				out = append(out, gid)
			}
			continue
		}
		if gid == 0 {
			continue
		}
		hadExplicitPositive = true
		mapped, ok := r.confirmed[gid]
		if !ok {
			continue
		}
		if _, dup := seen[mapped]; dup {
			continue
		}
		seen[mapped] = struct{}{}
		out = append(out, mapped)
	}
	restrictedAllLost := hadExplicitPositive && !hasActiveSentinel && len(out) == 0
	return out, restrictedAllLost
}

func buildPreservedGroupReconciliation(previousGroups, newGroups []model.ProxyGroup) preservedGroupReconciliation {
	validNewIDs := make(map[int64]struct{}, len(newGroups))
	usedNew := make(map[int64]bool, len(newGroups))
	matched := make(map[int64]int64, len(previousGroups))

	urlKey := func(g model.ProxyGroup) (string, bool) {
		u := strings.TrimSpace(g.SubscriptionUrl)
		if u == "" {
			return "", false
		}
		return strings.ToUpper(strings.TrimSpace(string(g.Type))) + "\x00" + u, true
	}
	nameKey := func(g model.ProxyGroup) string {
		return strings.ToUpper(strings.TrimSpace(string(g.Type))) + "\x00" + strings.ToLower(strings.TrimSpace(g.Name))
	}

	byURL := make(map[string][]model.ProxyGroup, len(newGroups))
	byName := make(map[string][]model.ProxyGroup, len(newGroups))
	for _, g := range newGroups {
		if g.ID <= 0 {
			continue
		}
		validNewIDs[g.ID] = struct{}{}
		if uk, ok := urlKey(g); ok {
			byURL[uk] = append(byURL[uk], g)
		}
		nk := nameKey(g)
		byName[nk] = append(byName[nk], g)
	}

	// Tier 1: Exact subscription URL match (1-to-1)
	for _, old := range previousGroups {
		if old.ID <= 0 {
			continue
		}
		uk, ok := urlKey(old)
		if !ok {
			continue
		}
		var avail []model.ProxyGroup
		var sameIDHit *model.ProxyGroup
		for i := range byURL[uk] {
			cand := &byURL[uk][i]
			if usedNew[cand.ID] {
				continue
			}
			avail = append(avail, *cand)
			if cand.ID == old.ID {
				sameIDHit = cand
			}
		}
		if sameIDHit != nil {
			matched[old.ID] = sameIDHit.ID
			usedNew[sameIDHit.ID] = true
		} else if len(avail) == 1 {
			matched[old.ID] = avail[0].ID
			usedNew[avail[0].ID] = true
		}
	}
	// Tier 2: Unambiguous (type, name) match without conflicting URLs
	for _, old := range previousGroups {
		if old.ID <= 0 {
			continue
		}
		if _, done := matched[old.ID]; done {
			continue
		}
		oldURL := strings.TrimSpace(old.SubscriptionUrl)
		nk := nameKey(old)
		var avail []model.ProxyGroup
		var sameIDHit *model.ProxyGroup
		for i := range byName[nk] {
			cand := &byName[nk][i]
			if usedNew[cand.ID] {
				continue
			}
			cURL := strings.TrimSpace(cand.SubscriptionUrl)
			if oldURL != "" && cURL != "" && oldURL != cURL {
				continue
			}
			avail = append(avail, *cand)
			if cand.ID == old.ID {
				sameIDHit = cand
			}
		}
		if sameIDHit != nil {
			matched[old.ID] = sameIDHit.ID
			usedNew[sameIDHit.ID] = true
		} else if len(avail) == 1 {
			matched[old.ID] = avail[0].ID
			usedNew[avail[0].ID] = true
		}
	}

	remap := make(map[int64]int64)
	staleIDs := make(map[int64]struct{})
	for _, old := range previousGroups {
		if old.ID <= 0 {
			continue
		}
		if newID, ok := matched[old.ID]; ok {
			if newID != old.ID {
				remap[old.ID] = newID
			}
		} else {
			staleIDs[old.ID] = struct{}{}
		}
	}
	return preservedGroupReconciliation{
		confirmed:   matched,
		remap:       remap,
		staleIDs:    staleIDs,
		validNewIDs: validNewIDs,
	}
}

type preservedNodeReconciliation struct {
	confirmed   map[int64]int64
	remap       map[int64]int64
	staleIDs    map[int64]struct{}
	validNewIDs map[int64]struct{}
}

func (r preservedNodeReconciliation) reconcileProfileID(id int64) (int64, bool) {
	if id <= 0 {
		return 0, false
	}
	nextID, ok := r.confirmed[id]
	return nextID, ok
}

func profileAccountSecret(p model.ProxyProfile) string {
	return store.AccountIdentityDigest(p.Config, p.Protocol)
}

func extractUpstreamDetourSignature(p model.ProxyProfile, profilesByID map[int64]model.ProxyProfile) string {
	resolveRef := func(ref string) string {
		trimmed := strings.TrimSpace(ref)
		if trimmed == "" {
			return ""
		}
		pid, isNode := parseNodeRefID(trimmed)
		if !isNode {
			return trimmed
		}
		target, ok := profilesByID[pid]
		if !ok {
			return "missing:" + strconv.FormatInt(pid, 10)
		}
		proto := strings.ToUpper(strings.TrimSpace(string(target.Protocol)))
		if proto == "" {
			proto = strings.ToUpper(strings.TrimSpace(string(target.Config.Protocol)))
		}
		return fmt.Sprintf("%s|%s:%d|%s", proto, strings.ToLower(strings.TrimSpace(target.Config.Server)), target.Config.ServerPort, profileAccountSecret(target))
	}
	var segs []string
	if d := resolveRef(p.Config.DetourRef); d != "" {
		segs = append(segs, d)
	}
	var hops []string
	for _, h := range p.Config.ChainHops {
		if r := resolveRef(h); r != "" {
			hops = append(hops, r)
		}
	}
	if len(hops) > 0 {
		segs = append(segs, strings.Join(hops, "->"))
	}
	return strings.Join(segs, "||")
}

func buildPreservedNodeReconciliation(previousProfiles, newProfiles []model.ProxyProfile) preservedNodeReconciliation {
	return buildPreservedNodeReconciliationWithGroups(previousProfiles, newProfiles, nil, nil, nil)
}

func buildPreservedNodeReconciliationWithGroups(
	previousProfiles, newProfiles []model.ProxyProfile,
	groupRec *preservedGroupReconciliation,
	previousGroups, newGroups []model.ProxyGroup,
) preservedNodeReconciliation {
	rawRemap := store.BuildProfileIDRemap(previousProfiles, newProfiles)
	oldByID := make(map[int64]model.ProxyProfile, len(previousProfiles))
	for _, p := range previousProfiles {
		if p.ID > 0 {
			oldByID[p.ID] = p
		}
	}
	newByID := make(map[int64]model.ProxyProfile, len(newProfiles))
	validNewIDs := make(map[int64]struct{}, len(newProfiles))
	for _, p := range newProfiles {
		if p.ID > 0 {
			newByID[p.ID] = p
			validNewIDs[p.ID] = struct{}{}
		}
	}
	oldGroupByID := make(map[int64]model.ProxyGroup, len(previousGroups))
	for _, g := range previousGroups {
		if g.ID > 0 {
			oldGroupByID[g.ID] = g
		}
	}
	newGroupByID := make(map[int64]model.ProxyGroup, len(newGroups))
	for _, g := range newGroups {
		if g.ID > 0 {
			newGroupByID[g.ID] = g
		}
	}

	confirmed := make(map[int64]int64, len(rawRemap))
	for oldID, newID := range rawRemap {
		oldP, okOld := oldByID[oldID]
		newP, okNew := newByID[newID]
		if !okOld || !okNew {
			continue
		}
		oldProto := strings.ToUpper(strings.TrimSpace(string(oldP.Protocol)))
		if oldProto == "" {
			oldProto = strings.ToUpper(strings.TrimSpace(string(oldP.Config.Protocol)))
		}
		newProto := strings.ToUpper(strings.TrimSpace(string(newP.Protocol)))
		if newProto == "" {
			newProto = strings.ToUpper(strings.TrimSpace(string(newP.Config.Protocol)))
		}
		if oldProto != "" && newProto != "" && oldProto != newProto {
			continue
		}
		oldSrv := strings.ToLower(strings.TrimSpace(oldP.Config.Server))
		newSrv := strings.ToLower(strings.TrimSpace(newP.Config.Server))
		bothHaveEndpoint := oldSrv != "" && oldP.Config.ServerPort > 0 && newSrv != "" && newP.Config.ServerPort > 0
		sameEndpoint := bothHaveEndpoint && oldSrv == newSrv && oldP.Config.ServerPort == newP.Config.ServerPort

		oldProv := strings.TrimSpace(oldP.Config.SourceProvider)
		newProv := strings.TrimSpace(newP.Config.SourceProvider)
		sameNamedProv := oldProv != "" && oldProv == newProv

		oldGrp, hasOldGrp := oldGroupByID[oldP.GroupID]
		newGrp, hasNewGrp := newGroupByID[newP.GroupID]
		oldSubURL := ""
		if hasOldGrp {
			oldSubURL = strings.TrimSpace(oldGrp.SubscriptionUrl)
		}
		newSubURL := ""
		if hasNewGrp {
			newSubURL = strings.TrimSpace(newGrp.SubscriptionUrl)
		}
		explicitlyDifferentSub := oldSubURL != "" && newSubURL != "" && oldSubURL != newSubURL
		sameMatchedGrp := false
		explicitlyDifferentMatchedGrp := false
		if groupRec != nil && oldP.GroupID > 0 && newP.GroupID > 0 {
			if mappedG, ok := groupRec.confirmed[oldP.GroupID]; ok && mappedG == newP.GroupID {
				sameMatchedGrp = true
			} else {
				explicitlyDifferentMatchedGrp = true
			}
		}
		sameSubURL := oldSubURL != "" && oldSubURL == newSubURL
		// P1-03: `sourceProvider` is a local provider label that can collide across distinct
		// subscriptions; it only proves shared provenance when subscription URLs and group
		// reconciliation do not contradict it.
		provenSameProv := sameSubURL || (sameNamedProv && !explicitlyDifferentSub && !explicitlyDifferentMatchedGrp)
		sameName := strings.EqualFold(strings.TrimSpace(oldP.Name), strings.TrimSpace(newP.Name))

		oldSec := profileAccountSecret(oldP)
		newSec := profileAccountSecret(newP)
		anySecPresent := oldSec != "" || newSec != ""
		secMatches := anySecPresent && oldSec == newSec
		if anySecPresent && !secMatches {
			// P1-03, P1-04 & P1-06: Reject mapping across differing account secrets (including
			// WireGuard private key / local addresses, MASQUE, OpenVPN, SSH, Snell, etc.) if
			// subscriptions/groups explicitly differ, or without exact same name + same endpoint/proven same subscription.
			if explicitlyDifferentSub || explicitlyDifferentMatchedGrp || !sameName || (!sameEndpoint && !provenSameProv) {
				continue
			}
		}
		if explicitlyDifferentSub && !anySecPresent {
			// Unauthenticated / secret-less nodes across explicitly different subscription URLs
			// cannot prove shared account identity and must never cross-match.
			continue
		}
		oldDetour := extractUpstreamDetourSignature(oldP, oldByID)
		newDetour := extractUpstreamDetourSignature(newP, newByID)
		if oldDetour != newDetour {
			continue
		}
		if bothHaveEndpoint && !sameEndpoint && !secMatches {
			hasGroupInfo := groupRec != nil || len(previousGroups) > 0 || len(newGroups) > 0
			if explicitlyDifferentSub || (!provenSameProv && (!hasGroupInfo || !sameMatchedGrp)) {
				continue
			}
		}
		confirmed[oldID] = newID
	}
	// Confirm numeric links from leaves to roots. Reject cycles, dangling links and
	// parents of any upstream whose identity failed reconciliation.
	links := func(p model.ProxyProfile) []int64 {
		var out []int64
		for _, ref := range append([]string{p.Config.DetourRef}, p.Config.ChainHops...) {
			if id, ok := parseNodeRefID(ref); ok {
				out = append(out, id)
			}
		}
		return out
	}
	// Match CHAINs only after their ordered dependencies have been mapped. A
	// name/arity match can consume the wrong candidate before the DAG check.
	type chainKey struct {
		group                                                      int64
		protocol, name, provider, source, account, hops, signature string
	}
	keyFor := func(p model.ProxyProfile, gid int64, ids []int64, byID map[int64]model.ProxyProfile) chainKey {
		protocol := p.Protocol
		if protocol == "" {
			protocol = p.Config.Protocol
		}
		return chainKey{gid, strings.ToUpper(strings.TrimSpace(string(protocol))), strings.TrimSpace(p.Name), strings.TrimSpace(p.Config.SourceProvider), strings.TrimSpace(p.Config.SourceName), profileAccountSecret(p), fmt.Sprint(ids), extractUpstreamDetourSignature(p, byID)}
	}
	chains := map[chainKey]int64{}
	for _, p := range newByID {
		if len(p.Config.ChainHops) == 0 {
			continue
		}
		key := keyFor(p, p.GroupID, links(p), newByID)
		if _, duplicate := chains[key]; duplicate {
			chains[key] = 0
		} else {
			chains[key] = p.ID
		}
	}
	tentative := confirmed
	confirmed = make(map[int64]int64, len(oldByID))
	used := map[int64]bool{}
	dependents := map[int64][]int64{}
	pending := map[int64]int{}
	var ready []int64
	for id, p := range oldByID {
		refs := links(p)
		pending[id] = len(refs)
		if len(refs) == 0 {
			ready = append(ready, id)
		}
		for _, child := range refs {
			dependents[child] = append(dependents[child], id)
		}
	}
	for len(ready) > 0 {
		id := ready[0]
		ready = ready[1:]
		p := oldByID[id]
		refs := links(p)
		for i, child := range refs {
			refs[i] = confirmed[child]
		}
		next := tentative[id]
		if len(p.Config.ChainHops) > 0 {
			gid := p.GroupID
			if groupRec != nil && gid > 0 {
				gid = groupRec.confirmed[gid]
				if gid <= 0 {
					continue
				}
			}
			next = chains[keyFor(p, gid, refs, oldByID)]
		} else if next > 0 {
			target := newByID[next]
			if len(target.Config.ChainHops) > 0 || !slices.Equal(refs, links(target)) {
				continue
			}
		}
		if next <= 0 || used[next] {
			continue
		}
		confirmed[id] = next
		used[next] = true
		for _, parent := range dependents[id] {
			pending[parent]--
			if pending[parent] == 0 {
				ready = append(ready, parent)
			}
		}
	}
	remap := make(map[int64]int64)
	staleIDs := make(map[int64]struct{})
	for oldID := range oldByID {
		if newID, ok := confirmed[oldID]; ok {
			if newID != oldID {
				remap[oldID] = newID
			}
		} else {
			staleIDs[oldID] = struct{}{}
		}
	}
	return preservedNodeReconciliation{
		confirmed:   confirmed,
		remap:       remap,
		staleIDs:    staleIDs,
		validNewIDs: validNewIDs,
	}
}

func reconcileSelectedSettings(
	dst *model.AppSettings,
	nodeRec preservedNodeReconciliation,
	groupRec preservedGroupReconciliation,
	newGroups []model.ProxyGroup,
	newProfiles []model.ProxyProfile,
) {
	profileGroup := make(map[int64]int64, len(newProfiles))
	profilesByGroup := make(map[int64][]int64, len(newGroups))
	for _, p := range newProfiles {
		if p.ID > 0 {
			profileGroup[p.ID] = p.GroupID
			profilesByGroup[p.GroupID] = append(profilesByGroup[p.GroupID], p.ID)
		}
	}
	if len(newProfiles) == 0 {
		dst.SelectedProfileId = 0
		dst.LastProfileByGroup = nil
		if len(newGroups) > 0 {
			if gid, ok := groupRec.remapOriginGroupID(dst.SelectedGroupId); ok && gid > 0 {
				dst.SelectedGroupId = gid
			} else {
				dst.SelectedGroupId = newGroups[0].ID
			}
		}
		return
	}

	if nextPid, ok := nodeRec.reconcileProfileID(dst.SelectedProfileId); ok {
		dst.SelectedProfileId = nextPid
		if owningGid, exists := profileGroup[nextPid]; exists && owningGid > 0 {
			dst.SelectedGroupId = owningGid
		}
	} else {
		var fallbackGroup int64
		if gid, ok := groupRec.remapOriginGroupID(dst.SelectedGroupId); ok && len(profilesByGroup[gid]) > 0 {
			fallbackGroup = gid
		}
		if fallbackGroup == 0 {
			for _, g := range newGroups {
				if len(profilesByGroup[g.ID]) > 0 {
					fallbackGroup = g.ID
					break
				}
			}
		}
		if fallbackGroup > 0 && len(profilesByGroup[fallbackGroup]) > 0 {
			dst.SelectedGroupId = fallbackGroup
			dst.SelectedProfileId = profilesByGroup[fallbackGroup][0]
		} else {
			dst.SelectedProfileId = newProfiles[0].ID
			dst.SelectedGroupId = newProfiles[0].GroupID
		}
	}

	if len(dst.LastProfileByGroup) > 0 {
		nextLast := make(map[int64]int64, len(dst.LastProfileByGroup))
		for oldGid, oldPid := range dst.LastProfileByGroup {
			mappedPid, ok := nodeRec.reconcileProfileID(oldPid)
			if !ok {
				continue
			}
			actualGid := profileGroup[mappedPid]
			if actualGid <= 0 {
				continue
			}
			targetGid := actualGid
			if mappedGid, okG := groupRec.remapOriginGroupID(oldGid); okG && mappedGid == actualGid {
				targetGid = mappedGid
			}
			nextLast[targetGid] = mappedPid
		}
		dst.LastProfileByGroup = nextLast
	}
}

func parseNodeRefID(ref string) (int64, bool) {
	trimmed := strings.TrimSpace(ref)
	var num string
	if rest, ok := strings.CutPrefix(trimmed, "node:"); ok {
		num = rest
	} else if rest, ok := strings.CutPrefix(trimmed, "node_"); ok {
		num = rest
	} else {
		return 0, false
	}
	id, err := strconv.ParseInt(num, 10, 64)
	if err != nil || id <= 0 {
		return 0, false
	}
	return id, true
}

func (r preservedNodeReconciliation) reconcileFinal(ref string) string {
	id, isNode := parseNodeRefID(ref)
	if !isNode {
		return ref
	}
	if next, ok := r.confirmed[id]; ok {
		return "node:" + strconv.FormatInt(next, 10)
	}
	return "block"
}
func (r preservedNodeReconciliation) reconcileRuleOutbound(outbound string) string {
	trimmed := strings.TrimSpace(outbound)
	rest, ok := strings.CutPrefix(trimmed, "node:")
	if !ok {
		return outbound
	}
	id, err := strconv.ParseInt(rest, 10, 64)
	if err != nil || id <= 0 {
		return outbound
	}
	nextID, ok := r.confirmed[id]
	if !ok {
		return "proxy"
	}
	return "node:" + strconv.FormatInt(nextID, 10)
}

func (r preservedNodeReconciliation) reconcilePolicyGroup(pg model.PolicyGroup, groupRec *preservedGroupReconciliation) model.PolicyGroup {
	hadExplicitMembers := false
	seen := make(map[string]struct{}, len(pg.MemberRefs))
	nextMembers := make([]string, 0, len(pg.MemberRefs))
	for _, ref := range pg.MemberRefs {
		if strings.TrimSpace(ref) != "" {
			hadExplicitMembers = true
		}
		resolved := ref
		if id, isNode := parseNodeRefID(ref); isNode {
			nextID, ok := r.confirmed[id]
			if !ok {
				continue
			}
			resolved = "node:" + strconv.FormatInt(nextID, 10)
		}
		if _, dup := seen[resolved]; dup {
			continue
		}
		seen[resolved] = struct{}{}
		nextMembers = append(nextMembers, resolved)
	}
	pg.MemberRefs = nextMembers
	restrictedAllLost := false
	if groupRec != nil {
		var nextSourceIDs []int64
		nextSourceIDs, restrictedAllLost = groupRec.reconcileSourceGroupIDs(pg.SourceGroupIds)
		pg.SourceGroupIds = nextSourceIDs
	}
	// P1-02, P1-04 & P1-07 (T07/T24): Fail closed to explicit "block" whenever ANY policy group
	// restricted to explicit subscription groups loses ALL allowed subscriptions, OR a pure manual
	// policy group with explicit members loses ALL of its explicit members (with no dynamic source).
	lostAllExplicitMembers := hadExplicitMembers && len(pg.MemberRefs) == 0 && !pg.IncludeAllNodes && len(pg.SourceGroupIds) == 0
	if restrictedAllLost {
		pg.IncludeAllNodes = false
	}
	if (restrictedAllLost || lostAllExplicitMembers) && len(pg.MemberRefs) == 0 {
		pg.MemberRefs = []string{"block"}
		pg.Selected = ""
	}
	if selID, isNode := parseNodeRefID(pg.Selected); isNode {
		if nextID, ok := r.confirmed[selID]; ok {
			pg.Selected = "node:" + strconv.FormatInt(nextID, 10)
		} else {
			pg.Selected = ""
		}
	}
	return pg
}

// reconcileOverrideJSON remaps confirmed `node:<id>` references and drops stale/unverified
// numeric IDs inside `appendNodeGroups[*].memberRefs` while keeping unknown JSON fields intact.
func (r preservedNodeReconciliation) reconcileOverrideJSON(raw string) string {
	return rewriteOverrideJSON(raw, r.reconcileProfileID, true)
}

// Inspection keeps list order and duplicates. Only a restore may discard stale members.
func rewriteOverrideJSON(raw string, resolve func(int64) (int64, bool), restoring bool) string {
	if strings.TrimSpace(raw) == "" {
		return raw
	}
	var root map[string]json.RawMessage
	if err := json.Unmarshal([]byte(raw), &root); err != nil || root == nil {
		return raw
	}
	changed := false
	for _, field := range []string{"prependRules", "appendRules"} {
		var lines []string
		if json.Unmarshal(root[field], &lines) != nil {
			continue
		}
		dirty := false
		for i, line := range lines {
			lines[i] = override.RewriteRuleNode(line, func(id int64) string {
				if mapped, ok := resolve(id); ok {
					if !restoring && id == mapped {
						return ""
					}
					return fmt.Sprintf("node:%d", mapped)
				}
				return "REJECT"
			})
			dirty = dirty || lines[i] != line
		}
		if dirty {
			root[field], _ = json.Marshal(lines)
			changed = true
		}
	}
	var groups []json.RawMessage
	haveGroups := json.Unmarshal(root["appendNodeGroups"], &groups) == nil && groups != nil
	for i, item := range groups {
		var grp map[string]json.RawMessage
		if err := json.Unmarshal(item, &grp); err != nil || grp == nil {
			continue
		}
		rawRefs, hasRefs := grp["memberRefs"]
		if !hasRefs {
			continue
		}
		var refs []any
		if err := json.Unmarshal(rawRefs, &refs); err != nil {
			continue
		}
		next := make([]any, 0, len(refs))
		seen := make(map[string]struct{}, len(refs))
		grpChanged := false
		for _, v := range refs {
			s, isStr := v.(string)
			if !isStr {
				next = append(next, v)
				continue
			}
			if id, isNode := parseNodeRefID(s); isNode {
				nextID, ok := resolve(id)
				if !ok {
					grpChanged = true
					continue
				}
				if !restoring && nextID == id {
					next = append(next, s)
					continue
				}
				nextRef := "node:" + strconv.FormatInt(nextID, 10)
				if nextRef != s {
					grpChanged = true
				}
				if _, dup := seen[nextRef]; restoring && dup {
					grpChanged = true
					continue
				}
				seen[nextRef] = struct{}{}
				next = append(next, nextRef)
			} else {
				if _, dup := seen[s]; restoring && dup {
					grpChanged = true
					continue
				}
				seen[s] = struct{}{}
				next = append(next, s)
			}
		}
		if grpChanged {
			changed = true
			encodedRefs, err := json.Marshal(next)
			if err != nil {
				return raw
			}
			grp["memberRefs"] = encodedRefs
			encodedGrp, err := json.Marshal(grp)
			if err != nil {
				return raw
			}
			groups[i] = encodedGrp
		}
	}
	if !changed {
		return raw
	}
	encodedGroups, err := json.Marshal(groups)
	if err != nil {
		return raw
	}
	if haveGroups {
		root["appendNodeGroups"] = encodedGroups
	}
	out, err := json.Marshal(root)
	if err != nil {
		return raw
	}
	return string(out)
}

func mergeGlobalRulesPreservingSubRules(remoteRules, preservedSubRules []model.RoutingRule) []model.RoutingRule {
	usedIDs := make(map[int64]struct{}, len(preservedSubRules)+len(remoteRules))
	var maxID int64
	out := make([]model.RoutingRule, 0, len(preservedSubRules)+len(remoteRules))
	for _, r := range preservedSubRules {
		if r.ID > 0 {
			usedIDs[r.ID] = struct{}{}
			if r.ID > maxID {
				maxID = r.ID
			}
		}
	}
	for _, r := range remoteRules {
		if r.OriginGroupId > 0 {
			continue
		}
		cp := r
		cp.OriginGroupId = 0
		if cp.ID <= 0 {
			maxID++
			cp.ID = maxID
		} else if _, clash := usedIDs[cp.ID]; clash {
			maxID++
			cp.ID = maxID
		}
		usedIDs[cp.ID] = struct{}{}
		if cp.ID > maxID {
			maxID = cp.ID
		}
		out = append(out, cp)
	}
	out = append(out, preservedSubRules...)
	return out
}

func mergeGlobalPolicyGroupsPreservingSubGroups(remoteGroups, preservedSubGroups []model.PolicyGroup) []model.PolicyGroup {
	usedIDs := make(map[int64]struct{}, len(preservedSubGroups)+len(remoteGroups))
	var maxID int64
	out := make([]model.PolicyGroup, 0, len(preservedSubGroups)+len(remoteGroups))
	for _, pg := range preservedSubGroups {
		if pg.ID > 0 {
			usedIDs[pg.ID] = struct{}{}
			if pg.ID > maxID {
				maxID = pg.ID
			}
		}
	}
	for _, pg := range remoteGroups {
		if pg.OriginGroupId > 0 {
			continue
		}
		cp := pg
		cp.OriginGroupId = 0
		if cp.ID <= 0 {
			maxID++
			cp.ID = maxID
		} else if _, clash := usedIDs[cp.ID]; clash {
			maxID++
			cp.ID = maxID
		}
		usedIDs[cp.ID] = struct{}{}
		if cp.ID > maxID {
			maxID = cp.ID
		}
		out = append(out, cp)
	}
	out = append(out, preservedSubGroups...)
	return out
}

// Compare only references that a module actually uses. Missing identities in
// either snapshot make that module different, even when numeric IDs coincide.
// A dangling ID absent from both snapshots remains literal, never a restore fallback.
type comparisonReferences struct {
	groups    preservedGroupReconciliation
	nodes     preservedNodeReconciliation
	unmatched bool
}

func (r *comparisonReferences) group(id int64) int64 {
	if mapped, ok := r.groups.confirmed[id]; ok {
		return mapped
	}
	_, remote := r.groups.staleIDs[id]
	_, local := r.groups.validNewIDs[id]
	r.unmatched = r.unmatched || remote || local
	return id
}

func (r *comparisonReferences) node(id int64) (int64, bool) {
	if mapped, ok := r.nodes.confirmed[id]; ok {
		return mapped, true
	}
	_, remote := r.nodes.staleIDs[id]
	_, local := r.nodes.validNewIDs[id]
	r.unmatched = r.unmatched || remote || local
	return id, true
}

func (r *comparisonReferences) ref(raw string) string {
	if id, ok := parseNodeRefID(raw); ok {
		if mapped, _ := r.node(id); mapped != id {
			return "node:" + strconv.FormatInt(mapped, 10)
		}
	}
	return raw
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

	var refs comparisonReferences
	var normMods map[string]ModuleEnvelope
	if decoded != nil {
		normMods = e.NormalizePayload(decoded)
		env, present := normMods[ModuleSubscriptions]
		if subs, ok := decodeSubsFromEnvelope(env, present); ok {
			refs.groups = buildPreservedGroupReconciliation(subs.Groups, local.Groups)
			refs.nodes = buildPreservedNodeReconciliationWithGroups(subs.Profiles, local.Profiles, &refs.groups, subs.Groups, local.Groups)
		}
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
				structValid := validateModuleStructureForPlatform(id, mEnv, platform) == nil
				info.Compatible = structValid && mod.Compatible(mEnv, platform)
				info.ItemCount = mod.RemoteCount(mEnv, platform)
				info.UpdatedAtMs = mEnv.UpdatedAtMs
				info.DeviceName = mEnv.DeviceName
				info.Platform = mEnv.Platform
				remoteHash := mEnv.Hash
				moduleRefs := refs
				if info.Compatible {
					if computed := computeRemoteModuleHash(id, mEnv, platform, &moduleRefs); computed != "" {
						remoteHash = computed
					}
					if id == ModulePerApp {
						info.Platform = platform
					}
				}
				info.Changed = info.Compatible && (moduleRefs.unmatched || remoteHash == "" || remoteHash != localHash)
			}
		} else if env.ModuleMetas != nil {
			if mm, ok := env.ModuleMetas[id]; ok {
				info.Present = true
				info.Version = mm.Version
				platMatch := strings.EqualFold(mm.Platform, platform) || slices.ContainsFunc(mm.Platforms, func(p string) bool {
					return strings.EqualFold(p, platform)
				})
				info.Compatible = mm.Version == mod.Version() && (mod.Scope() == ScopeShared || platMatch)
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

func computeRemoteModuleHash(id string, mEnv ModuleEnvelope, platform string, refs *comparisonReferences) string {
	switch id {
	case ModuleSubscriptions:
		var d subscriptionsData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			return canonicalHash(normalizeSubscriptionsForHash(d.Groups, d.Profiles))
		}
	case ModulePolicyGroups:
		var d policyGroupsData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			for i := range d.PolicyGroups {
				pg := &d.PolicyGroups[i]
				pg.OriginGroupId = refs.group(pg.OriginGroupId)
				for j, gid := range pg.SourceGroupIds {
					pg.SourceGroupIds[j] = refs.group(gid)
				}
				for j, ref := range pg.MemberRefs {
					pg.MemberRefs[j] = refs.ref(ref)
				}
			}
			return canonicalHash(normalizePolicyGroupsForHash(d))
		}
	case ModuleRouting:
		var d routingData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			for i := range d.Rules {
				rule := &d.Rules[i]
				rule.OriginGroupId = refs.group(rule.OriginGroupId)
				rule.Outbound = refs.ref(rule.Outbound)
			}
			for i := range d.RoutingProfiles {
				rp := &d.RoutingProfiles[i]
				rp.OriginGroupId = refs.group(rp.OriginGroupId)
				rp.DefaultOutbound = refs.ref(rp.DefaultOutbound)
			}
			if len(d.FullConfigFinals) > 0 {
				finals := make(map[int64]string, len(d.FullConfigFinals))
				for gid, ref := range d.FullConfigFinals {
					finals[refs.group(gid)] = refs.ref(ref)
				}
				d.FullConfigFinals = finals
			}
			return canonicalHash(normalizeRoutingForHash(d))
		}
	case ModuleCustomRuleSets:
		var d customRuleSetsData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			return canonicalHash(normalizeRuleSetsForHash(d.CustomRuleSets))
		}
	case ModuleProxyNetwork:
		var d proxyNetworkData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			d.OverrideJson = rewriteOverrideJSON(d.OverrideJson, refs.node, false)
			return canonicalHash(normalizeProxyNetworkForHash(d))
		}
	case ModulePerApp:
		var pa perAppData
		if json.Unmarshal(mEnv.Data, &pa) == nil {
			if rp, ok := pa.ByPlatform[platform]; ok && len(rp) > 0 {
				var ds DesktopPlatformSnapshot
				if json.Unmarshal(rp, &ds) == nil {
					return canonicalHash(normalizeDesktopPerAppForHash(ds))
				}
			}
		}
	case ModuleAppearance:
		var d appearanceData
		if json.Unmarshal(mEnv.Data, &d) == nil {
			return canonicalHash(normalizeAppearanceForHash(d))
		}
	}
	return ""
}
