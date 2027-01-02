package store

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/hacrubin/hacbox/core-shared/controller"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

type persistedData struct {
	Version           int                    `json:"version"`
	NextGroupID       int64                  `json:"nextGroupId"`
	NextProfileID     int64                  `json:"nextProfileId"`
	NextRuleID        int64                  `json:"nextRuleId"`
	NextPolicyGroupID int64                  `json:"nextPolicyGroupId"`
	Settings          model.AppSettings      `json:"settings"`
	Groups            []model.ProxyGroup     `json:"groups"`
	Profiles          []model.ProxyProfile   `json:"profiles"`
	Rules             []model.RoutingRule    `json:"rules"`
	RulesInitialized  bool                   `json:"rulesInitialized,omitempty"`
	LastSyncTxID      string                 `json:"lastSyncTxId,omitempty"`
	RoutingProfiles   []model.RoutingProfile `json:"routingProfiles,omitempty"`
	PolicyGroups      []model.PolicyGroup    `json:"policyGroups,omitempty"`
	CustomRuleSets    []model.RuleSetEntry   `json:"customRuleSets,omitempty"`
}

type Store struct {
	mu             sync.RWMutex
	staged         bool
	configRevision uint64
	filePath       string
	disk           atomic.Pointer[stateVersion]
	data           persistedData
	onMutate       func()
	// An isolated macOS desktop can open the normal profile. Keep its
	// unavailable presets out of runtime settings but preserve them on disk.
	isolatedModes *networkModes
}

type networkModes struct {
	tun, transparent bool
}

type StoreSnapshot struct {
	Settings        model.AppSettings
	Groups          []model.ProxyGroup
	Profiles        []model.ProxyProfile
	Rules           []model.RoutingRule
	RoutingProfiles []model.RoutingProfile
	PolicyGroups    []model.PolicyGroup
}

// SetOnMutate registers a lock-free callback (e.g. atomic revision counter bump)
// invoked whenever persisted or in-memory store state mutates.
func (s *Store) SetOnMutate(fn func()) {
	s.mu.Lock()
	s.onMutate = fn
	s.mu.Unlock()
}

// Snapshot returns a mutually consistent point-in-time copy of all persisted collections.
func (s *Store) Snapshot() StoreSnapshot {
	ss, _ := s.SnapshotWithRev(nil)
	return ss
}

// SnapshotWithRev reads a mutually consistent copy of all persisted collections AND invokes
// readRev while holding the store's read lock, ensuring no concurrent store write can advance
// the external revision counter between copying data and reading its corresponding revision.
func (s *Store) SnapshotWithRev(readRev func() uint64) (StoreSnapshot, uint64) {
	s.mu.RLock()
	defer s.mu.RUnlock()

	var rev uint64
	if readRev != nil {
		rev = readRev()
	}

	groups := append([]model.ProxyGroup(nil), s.data.Groups...)
	sort.Slice(groups, func(i, j int) bool {
		if groups[i].OrderIndex != groups[j].OrderIndex {
			return groups[i].OrderIndex < groups[j].OrderIndex
		}
		return groups[i].ID < groups[j].ID
	})

	profiles := cloneProxyProfiles(s.data.Profiles)
	sort.Slice(profiles, func(i, j int) bool {
		if profiles[i].GroupID != profiles[j].GroupID {
			return profiles[i].GroupID < profiles[j].GroupID
		}
		if profiles[i].OrderIndex != profiles[j].OrderIndex {
			return profiles[i].OrderIndex < profiles[j].OrderIndex
		}
		return profiles[i].ID < profiles[j].ID
	})

	rules := append([]model.RoutingRule(nil), s.data.Rules...)
	sort.Slice(rules, func(i, j int) bool {
		if rules[i].OrderIndex != rules[j].OrderIndex {
			return rules[i].OrderIndex < rules[j].OrderIndex
		}
		return rules[i].ID < rules[j].ID
	})

	policyGroups := make([]model.PolicyGroup, len(s.data.PolicyGroups))
	for i, g := range s.data.PolicyGroups {
		cp := g
		cp.MemberRefs = append([]string(nil), g.MemberRefs...)
		cp.SourceGroupIds = append([]int64(nil), g.SourceGroupIds...)
		policyGroups[i] = cp
	}
	sort.Slice(policyGroups, func(i, j int) bool {
		if policyGroups[i].OrderIndex != policyGroups[j].OrderIndex {
			return policyGroups[i].OrderIndex < policyGroups[j].OrderIndex
		}
		return policyGroups[i].ID < policyGroups[j].ID
	})

	routingProfiles := append([]model.RoutingProfile(nil), s.data.RoutingProfiles...)
	sort.Slice(routingProfiles, func(i, j int) bool {
		if routingProfiles[i].OrderIndex != routingProfiles[j].OrderIndex {
			return routingProfiles[i].OrderIndex < routingProfiles[j].OrderIndex
		}
		return routingProfiles[i].ID < routingProfiles[j].ID
	})

	return StoreSnapshot{
		Settings:        cloneSettings(s.data.Settings),
		Groups:          groups,
		Profiles:        profiles,
		Rules:           rules,
		RoutingProfiles: routingProfiles,
		PolicyGroups:    policyGroups,
	}, rev
}

func Open(dataDir string) (*Store, error) {
	return OpenWithNetworkCheck(dataDir, nil)
}

// OpenWithNetworkCheck lets the desktop preserve an approved macOS network
// mode across restarts. Offline readers cannot assume OS authorization.
func OpenWithNetworkCheck(dataDir string, authorized func(model.AppSettings) bool) (*Store, error) {
	if err := os.MkdirAll(dataDir, 0o755); err != nil {
		return nil, err
	}
	fp := filepath.Join(dataDir, "hacbox-state.json")
	s := &Store{filePath: fp}
	// A read error after dropping privileges must never reset an existing store.
	f, err := os.Open(fp)
	if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	var raw []byte
	if err == nil {
		info, err := f.Stat()
		if err == nil {
			raw, err = io.ReadAll(f)
		}
		f.Close()
		if err != nil {
			return nil, err
		}
		s.disk.Store(&stateVersion{info, sha256.Sum256(raw)})
	}
	if len(raw) > 0 {
		d := persistedData{
			Settings: model.AppSettings{
				AutoCheckUpdate: true,
				SmartMode:       topology.DefaultSmartConfig(),
				AgentControl:    model.DefaultAgentControl(),
			},
		}
		if err := json.Unmarshal(raw, &d); err != nil || d.Version <= 0 {
			return nil, errors.New("invalid persisted state")
		}
		// P1-05 (T22): Legacy v0.2.x (578cd13) persisted user-emptied rules as `"rules": null`
		// because clonePersistedData copied empty slices onto a nil slice. Detect whether the
		// `"rules"` key existed in the JSON object so upgrading users keep 0 rules while truly
		// ancient files omitting `"rules"` entirely still receive DefaultRoutingRules().
		var rawTop map[string]json.RawMessage
		if json.Unmarshal(raw, &rawTop) == nil {
			if _, hasRulesKey := rawTop["rules"]; hasRulesKey {
				d.RulesInitialized = true
			}
		}
		// Old desktop installs and imported states may request privileged
		// interception. Never auto-connect with reduced coverage on macOS.
		if runtime.GOOS == "darwin" && (d.Settings.TunEnabled || d.Settings.WinBridgeEnabled) {
			switch {
			case os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1":
				// Isolated desktops already skip startup auto-connect. Leave the
				// user's normal preference visible and editable in Settings.
				s.isolatedModes = &networkModes{tun: d.Settings.TunEnabled, transparent: d.Settings.WinBridgeEnabled}
				d.Settings.TunEnabled, d.Settings.WinBridgeEnabled = false, false
			case authorized == nil || !authorized(d.Settings):
				d.Settings.TunEnabled, d.Settings.WinBridgeEnabled = false, false
				d.Settings.AutoConnect = false
			}
		}
		s.data = d
		s.normalizeLocked()
		return s, nil
	}
	s.data = defaultPersistedData()
	s.normalizeLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return s, nil
}

func defaultPersistedData() persistedData {
	rules := DefaultRoutingRules()
	var maxRuleID int64
	for i := range rules {
		rules[i].ID = int64(i + 1)
		rules[i].ProfileID = model.DefaultRoutingProfileID
		maxRuleID = rules[i].ID
	}
	return persistedData{
		Version:           1,
		NextGroupID:       2,
		NextProfileID:     1,
		NextRuleID:        maxRuleID + 1,
		NextPolicyGroupID: 1,
		Settings:          model.DefaultAppSettings(),
		Groups: []model.ProxyGroup{
			{
				ID:         1,
				Name:       "Default",
				Type:       model.GroupManual,
				OrderIndex: 0,
			},
		},
		Profiles:         []model.ProxyProfile{},
		Rules:            rules,
		RulesInitialized: true,
		RoutingProfiles: []model.RoutingProfile{
			{
				ID:              model.DefaultRoutingProfileID,
				Name:            "Default",
				DefaultOutbound: "proxy",
				OrderIndex:      0,
			},
		},
		PolicyGroups: []model.PolicyGroup{},
	}
}

func (s *Store) normalizeLocked() {
	s.data.Settings.AgentControl.Normalize()
	if s.data.NextGroupID < 2 {
		s.data.NextGroupID = 2
	}
	if s.data.NextProfileID < 1 {
		s.data.NextProfileID = 1
	}
	if s.data.NextRuleID < 1 {
		s.data.NextRuleID = 1
	}
	if s.data.NextPolicyGroupID < 1 {
		s.data.NextPolicyGroupID = 1
	}
	if s.data.Groups == nil {
		s.data.Groups = []model.ProxyGroup{}
	}
	if s.data.Profiles == nil {
		s.data.Profiles = []model.ProxyProfile{}
	}
	if s.data.PolicyGroups == nil {
		s.data.PolicyGroups = []model.PolicyGroup{}
	}
	if !strings.EqualFold(strings.TrimSpace(s.data.Settings.Tailscale.DetourMode), "PROXY") {
		s.data.Settings.Tailscale.DetourMode = "DIRECT"
	} else {
		s.data.Settings.Tailscale.DetourMode = "PROXY"
	}
	// Full backups can come from clients with local-only policy row IDs. Allocate
	// replacements above every explicit ID before exposing edit/delete by ID.
	for _, pg := range s.data.PolicyGroups {
		if pg.ID >= s.data.NextPolicyGroupID {
			s.data.NextPolicyGroupID = pg.ID + 1
		}
	}
	seenPolicyIDs := make(map[int64]bool, len(s.data.PolicyGroups))
	for i := range s.data.PolicyGroups {
		id := s.data.PolicyGroups[i].ID
		if id <= 0 || seenPolicyIDs[id] {
			s.data.PolicyGroups[i].ID = s.data.NextPolicyGroupID
			s.data.NextPolicyGroupID++
		}
		seenPolicyIDs[s.data.PolicyGroups[i].ID] = true
		if s.data.PolicyGroups[i].MemberRefs == nil {
			s.data.PolicyGroups[i].MemberRefs = []string{}
		}
		if s.data.PolicyGroups[i].SourceGroupIds == nil {
			s.data.PolicyGroups[i].SourceGroupIds = []int64{}
		}
	}
	for _, g := range s.data.Groups {
		if g.ID >= s.data.NextGroupID {
			s.data.NextGroupID = g.ID + 1
		}
	}
	if len(s.data.Groups) > 0 {
		foundSel := false
		for _, g := range s.data.Groups {
			if g.ID == s.data.Settings.SelectedGroupId {
				foundSel = true
				break
			}
		}
		if !foundSel {
			s.data.Settings.SelectedGroupId = s.data.Groups[0].ID
		}
	} else {
		s.data.Settings.SelectedGroupId = 0
	}
	for _, p := range s.data.Profiles {
		if p.ID >= s.data.NextProfileID {
			s.data.NextProfileID = p.ID + 1
		}
	}
	for _, r := range s.data.Rules {
		if r.ID >= s.data.NextRuleID {
			s.data.NextRuleID = r.ID + 1
		}
	}
	// Guarantee unique positive rule IDs (e.g. after cross-platform sync or legacy backup import)
	// so DeleteRule(id) and SaveRule(id) can never affect unrelated rules.
	seenRuleIDs := make(map[int64]bool, len(s.data.Rules))
	for i := range s.data.Rules {
		id := s.data.Rules[i].ID
		if id <= 0 || seenRuleIDs[id] {
			s.data.Rules[i].ID = s.data.NextRuleID
			s.data.NextRuleID++
		}
		seenRuleIDs[s.data.Rules[i].ID] = true
	}
	// P1-03 (T05 & T06): Distinguish first-time / legacy-null initialization from an explicit
	// user-cleared or cloud-synced empty `rules: []` list so partial syncs and restarts never
	// resurrect default direct routing rules.
	if !s.data.RulesInitialized {
		if s.data.Rules == nil {
			rules := DefaultRoutingRules()
			for i := range rules {
				rules[i].ID = s.data.NextRuleID
				s.data.NextRuleID++
			}
			s.data.Rules = rules
		}
		s.data.RulesInitialized = true
	}
	if s.data.Rules == nil {
		s.data.Rules = []model.RoutingRule{}
	}
	if s.data.Settings.LightweightMode != "CORE" {
		s.data.Settings.LightweightMode = "TRAY"
	}
	if delay := s.data.Settings.LightweightDelaySec; delay < 1 || delay > 3600 {
		s.data.Settings.LightweightDelaySec = 60
	}
	if s.data.Settings.MixedPort < 1024 || s.data.Settings.MixedPort > 65535 {
		s.data.Settings.MixedPort = 2080
	}
	// Older stores do not have controller settings. Never recover an
	// invalid or conflicting listener by enabling defaults or wiping saved secrets.
	external := &s.data.Settings.ExternalController
	external.SuppressCustom = false
	external.Native.SuppressCustom = false
	defaults := controller.Defaults()
	if normHost, err := controller.NormalizeHost(external.Host); err == nil {
		external.Host = normHost
	} else {
		external.Host = defaults.Host
		external.Enabled = false
	}
	if external.Port == 0 && external.Secret == "" && external.PanelURL == "" {
		external.Port = defaults.Port
		external.PanelURL = defaults.PanelURL
	} else if external.Port < 1024 || external.Port > 65535 {
		external.Port = defaults.Port
		external.Enabled = false
	}
	if external.Native.Port == 0 && external.Native.Secret == "" && !external.Native.Enabled {
		external.Native = defaults.Native
	} else if external.Native.Port < 1024 || external.Native.Port > 65535 {
		external.Native.Port = defaults.Native.Port
		external.Native.Enabled = false
	}
	clashOnly := *external
	clashOnly.Native = controller.NativeSettings{Port: defaults.Native.Port, Dashboard: true}
	if external.Enabled && clashOnly.Validate(s.data.Settings.MixedPort) != nil {
		external.Enabled = false
	}
	if external.Native.Enabled && external.Validate(s.data.Settings.MixedPort) != nil {
		external.Native.Enabled = false
	}
	if s.data.Settings.TunMtu < 1280 || s.data.Settings.TunMtu > 9000 {
		s.data.Settings.TunMtu = model.DefaultTunMTU()
	}
	if s.data.Settings.TunStack == "" {
		s.data.Settings.TunStack = "gvisor"
	}
	if s.data.Settings.RemoteDns == "" {
		s.data.Settings.RemoteDns = "https://1.1.1.1/dns-query"
	}
	if s.data.Settings.DirectDns == "" {
		s.data.Settings.DirectDns = "https://223.5.5.5/dns-query"
	}
	if s.data.Settings.UrlTestUrl == "" {
		s.data.Settings.UrlTestUrl = "https://www.google.com/generate_204"
	}
	if s.data.Settings.UrlTestConcurrency <= 0 {
		s.data.Settings.UrlTestConcurrency = 20
	}
	if s.data.Settings.PerAppEntries == nil {
		s.data.Settings.PerAppEntries = []model.PerAppEntry{}
	}
	if s.data.Settings.TunAppBundles == nil {
		s.data.Settings.TunAppBundles = []string{}
	}
	if !s.data.Settings.PerAppDualInit {
		if len(s.data.Settings.PerAppBypassEntries) == 0 && len(s.data.Settings.PerAppProxyEntries) == 0 && len(s.data.Settings.PerAppEntries) > 0 {
			if s.data.Settings.PerAppBypassMode {
				s.data.Settings.PerAppBypassEntries = append([]model.PerAppEntry(nil), s.data.Settings.PerAppEntries...)
			} else {
				s.data.Settings.PerAppProxyEntries = append([]model.PerAppEntry(nil), s.data.Settings.PerAppEntries...)
			}
		}
		if len(s.data.Settings.TunBypassBundles) == 0 && len(s.data.Settings.TunProxyBundles) == 0 && len(s.data.Settings.TunAppBundles) > 0 {
			if s.data.Settings.PerAppBypassMode {
				s.data.Settings.TunBypassBundles = append([]string(nil), s.data.Settings.TunAppBundles...)
			} else {
				s.data.Settings.TunProxyBundles = append([]string(nil), s.data.Settings.TunAppBundles...)
			}
		}
		s.data.Settings.PerAppDualInit = true
	}
	if s.data.Settings.PerAppBypassEntries == nil {
		s.data.Settings.PerAppBypassEntries = []model.PerAppEntry{}
	}
	if s.data.Settings.PerAppProxyEntries == nil {
		s.data.Settings.PerAppProxyEntries = []model.PerAppEntry{}
	}
	if s.data.Settings.TunBypassBundles == nil {
		s.data.Settings.TunBypassBundles = []string{}
	}
	if s.data.Settings.TunProxyBundles == nil {
		s.data.Settings.TunProxyBundles = []string{}
	}
	if s.data.Settings.WinBridgeBundles == nil {
		s.data.Settings.WinBridgeBundles = []string{}
	}
	if s.data.Settings.WinBridgeEntries == nil {
		s.data.Settings.WinBridgeEntries = []model.PerAppEntry{}
	}
	if s.data.Settings.OutboundMode == "" {
		s.data.Settings.OutboundMode = "RULE"
	}
	s.data.Settings.CoreLogLevel = model.NormalizeCoreLogLevel(s.data.Settings.CoreLogLevel)
	// A legacy interval in an unopened subscription must not block a later settings save.
	smart := &s.data.Settings.SmartMode
	if smart.ProbeIntervalSec > 0 && smart.ProbeIntervalSec < 60 {
		smart.ProbeIntervalSec = 60
	}
	for key, cfg := range smart.GroupOverrides {
		if cfg.ProbeIntervalSec > 0 && cfg.ProbeIntervalSec < 60 {
			cfg.ProbeIntervalSec = 60
			smart.GroupOverrides[key] = cfg
		}
	}
	if s.data.Settings.Ipv6Mode == "" {
		s.data.Settings.Ipv6Mode = "ENABLE"
	}
	if s.data.Settings.RuleSetSource == "" {
		s.data.Settings.RuleSetSource = "JSDELIVR_FIRST"
	}
	if s.data.Settings.ProxyGridColumns < 1 || s.data.Settings.ProxyGridColumns > 4 {
		s.data.Settings.ProxyGridColumns = 3
	}
	if s.data.Settings.SyncProvider == "" {
		s.data.Settings.SyncProvider = "NONE"
	}
	if strings.TrimSpace(s.data.Settings.SyncFileName) == "" {
		s.data.Settings.SyncFileName = "hacbox-sync-v1.json"
	}
	if s.data.Settings.ProxyViewMode != "POLICY" && s.data.Settings.ProxyViewMode != "NODES" {
		s.data.Settings.ProxyViewMode = "NODES"
	}
	s.data.Settings.DashboardStyle = strings.TrimSpace(s.data.Settings.DashboardStyle)
	if s.data.Version < 1 {
		s.data.Version = 1
	}
	// Ensure built-in "default" RoutingProfile always exists and backfill legacy rules.
	hasDefaultRP := false
	rpIDs := make(map[string]struct{}, len(s.data.RoutingProfiles)+1)
	for i := range s.data.RoutingProfiles {
		s.data.RoutingProfiles[i].ID = strings.TrimSpace(s.data.RoutingProfiles[i].ID)
		if s.data.RoutingProfiles[i].ID == "" {
			continue
		}
		if !strings.EqualFold(s.data.RoutingProfiles[i].DefaultOutbound, "direct") {
			s.data.RoutingProfiles[i].DefaultOutbound = "proxy"
		} else {
			s.data.RoutingProfiles[i].DefaultOutbound = "direct"
		}
		if s.data.RoutingProfiles[i].ID == model.DefaultRoutingProfileID {
			hasDefaultRP = true
		}
		rpIDs[s.data.RoutingProfiles[i].ID] = struct{}{}
	}
	if !hasDefaultRP {
		s.data.RoutingProfiles = append([]model.RoutingProfile{{
			ID:              model.DefaultRoutingProfileID,
			Name:            "Default",
			DefaultOutbound: "proxy",
			OrderIndex:      0,
		}}, s.data.RoutingProfiles...)
		rpIDs[model.DefaultRoutingProfileID] = struct{}{}
	}
	for i := range s.data.Rules {
		if s.data.Rules[i].OriginGroupId == 0 && strings.TrimSpace(s.data.Rules[i].ProfileID) == "" {
			s.data.Rules[i].ProfileID = model.DefaultRoutingProfileID
		}
	}
	activeRP := strings.TrimSpace(s.data.Settings.ActiveRoutingProfileID)
	if activeRP == "" {
		s.data.Settings.ActiveRoutingProfileID = model.DefaultRoutingProfileID
	} else if _, ok := rpIDs[activeRP]; !ok {
		s.data.Settings.ActiveRoutingProfileID = model.DefaultRoutingProfileID
	}
}

// A subscription and its policy groups can arrive in separate sync modules.
// Block an unresolved final without overwriting the reference waiting for sync.
func (s *Store) effectiveFinalLocked(g model.ProxyGroup) string {
	switch g.FinalOutbound {
	case "", "proxy", "direct", "block":
		return g.FinalOutbound
	}
	if tag, ok := strings.CutPrefix(g.FinalOutbound, "pg:"); ok {
		for i := range s.data.PolicyGroups {
			pg := &s.data.PolicyGroups[i]
			if pg.OriginGroupId == g.ID && pg.Tag == tag {
				return g.FinalOutbound
			}
		}
	} else if raw, ok := strings.CutPrefix(g.FinalOutbound, "node:"); ok {
		if id, err := strconv.ParseInt(raw, 10, 64); err == nil && id > 0 {
			for i := range s.data.Profiles {
				p := &s.data.Profiles[i]
				if p.GroupID == g.ID && p.ID == id {
					return g.FinalOutbound
				}
			}
		}
	}
	return "block"
}

// A deliberate local deletion is permanent, even if the same tag is later reused.
func (s *Store) blockDeletedFinalLocked(groupID int64, ref string) {
	for i := range s.data.Groups {
		g := &s.data.Groups[i]
		if g.ID == groupID && g.FinalOutbound == ref {
			g.FinalOutbound = "block"
		}
	}
}

// ErrStagedRevisionConflict is returned when a staged store view tries to commit after
// another concurrent configuration change has already committed to the live store.
var ErrStagedRevisionConflict = errors.New("configuration changed during staged validation; retry")

func sameProfileEndpoint(a, b model.ProxyProfile) bool {
	return a.GroupID == b.GroupID &&
		a.Protocol == b.Protocol &&
		strings.EqualFold(strings.TrimSpace(a.Config.Server), strings.TrimSpace(b.Config.Server)) &&
		a.Config.ServerPort == b.Config.ServerPort &&
		reflect.DeepEqual(a.Config, b.Config)
}

// SyncSnapshot captures a single consistent read-locked snapshot of all sync-relevant store
// domains so concurrent subscription refreshes can never produce a mixed profiles/rules push.
func (s *Store) SyncSnapshot() (
	model.AppSettings,
	[]model.ProxyGroup,
	[]model.ProxyProfile,
	[]model.RoutingRule,
	[]model.RoutingProfile,
	[]model.PolicyGroup,
	[]model.RuleSetEntry,
) {
	s.mu.RLock()
	snap := clonePersistedData(s.data)
	s.mu.RUnlock()
	return snap.Settings, snap.Groups, snap.Profiles, snap.Rules, snap.RoutingProfiles, snap.PolicyGroups, snap.CustomRuleSets
}

// PrepareSubscription stages node replacement, reference remapping, groups
// and rules in one isolated view. No file is written until validation succeeds.
func (s *Store) PrepareSubscription() (*Store, func() error) {
	return s.prepareSubscription(nil)
}

func (s *Store) prepareSubscription(remap map[int64]int64) (*Store, func() error) {
	s.mu.RLock()
	revision := s.configRevision
	baseSnapshot := clonePersistedData(s.data)
	view := &Store{data: clonePersistedData(s.data), staged: true}
	s.mu.RUnlock()
	baseByID := make(map[int64]model.ProxyProfile, len(baseSnapshot.Profiles))
	for _, p := range baseSnapshot.Profiles {
		baseByID[p.ID] = p
	}
	return view, func() error {
		next := clonePersistedData(view.data)
		s.mu.Lock()
		defer s.mu.Unlock()
		if revision != s.configRevision {
			return ErrStagedRevisionConflict
		}
		// Replacing profiles updates the active group's remembered selection. Keep
		// inactive groups pointing at the same nodes after an agent refresh too.
		if len(remap) > 0 {
			for group, id := range next.Settings.LastProfileByGroup {
				if target := remap[id]; target > 0 {
					next.Settings.LastProfileByGroup[group] = target
				}
			}
		}
		// Measurements can change concurrently (live traffic or URLTest while CheckConfig/start runs).
		// Carry forward only concurrent deltas on matching surviving endpoints, never overwriting
		// synced metrics on a replaced endpoint reusing an ID or unmodified live counters.
		live := make(map[int64]*model.ProxyProfile, len(s.data.Profiles))
		for i := range s.data.Profiles {
			profile := &s.data.Profiles[i]
			live[profile.ID] = profile
			if target := remap[profile.ID]; target > 0 {
				live[target] = profile
			}
		}
		for i := range next.Profiles {
			profile := &next.Profiles[i]
			base, hadBase := baseByID[profile.ID]
			current := live[profile.ID]
			if !hadBase && current != nil && current.GroupID == profile.GroupID && remap[current.ID] == profile.ID {
				// Include bytes flushed by the previous runtime during validation.
				profile.TxBytes, profile.RxBytes = current.TxBytes, current.RxBytes
				continue
			}
			if !hadBase || current == nil || !sameProfileEndpoint(base, *profile) {
				continue
			}
			if current.LatencyMs != base.LatencyMs && profile.LatencyMs == base.LatencyMs {
				profile.LatencyMs = current.LatencyMs
			}
			if txDelta := current.TxBytes - base.TxBytes; txDelta > 0 {
				profile.TxBytes += txDelta
			} else if current.TxBytes != base.TxBytes && profile.TxBytes == base.TxBytes {
				profile.TxBytes = current.TxBytes
			}
			if rxDelta := current.RxBytes - base.RxBytes; rxDelta > 0 {
				profile.RxBytes += rxDelta
			} else if current.RxBytes != base.RxBytes && profile.RxBytes == base.RxBytes {
				profile.RxBytes = current.RxBytes
			}
		}
		before := s.data
		s.data = next
		return s.commitLocked(before)
	}
}

// ErrStoreChanged means another process replaced or removed the loaded state.
// Reopen the store before making further changes to avoid restoring stale policy.
var ErrStoreChanged = errors.New("state file changed in another process, reopen the store")

type stateVersion struct {
	info os.FileInfo
	hash [sha256.Size]byte
}

// CheckCurrent checks the persisted state before using the cached agent policy.
func (s *Store) CheckCurrent() error {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.checkCurrentLocked()
}

func (s *Store) checkCurrentLocked() error {
	prev := s.disk.Load()
	f, err := os.Open(s.filePath)
	if os.IsNotExist(err) {
		if prev == nil {
			return nil // First save.
		}
		return ErrStoreChanged
	}
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	if prev == nil || prev.info.Size() != info.Size() {
		return ErrStoreChanged
	}
	// Stat the actual open file. On Windows os.Stat can resolve the file ID
	// lazily after another process has already replaced the path.
	if os.SameFile(prev.info, info) && prev.info.ModTime().Equal(info.ModTime()) {
		return nil
	}
	// A handoff can flush identical bytes through a new inode. Accept this
	// without requiring a restart or re-reading a large store on every request.
	raw, err := io.ReadAll(f)
	if err != nil {
		return err
	}
	if sha256.Sum256(raw) != prev.hash {
		return ErrStoreChanged
	}
	s.disk.Store(&stateVersion{info, prev.hash})
	return nil
}

func (s *Store) saveLocked() error {
	if s.staged {
		return nil
	}
	data := s.data
	if modes := s.isolatedModes; modes != nil {
		data.Settings.TunEnabled = modes.tun
		data.Settings.WinBridgeEnabled = modes.transparent
	}
	raw, err := json.MarshalIndent(data, "", "  ")
	if err != nil {
		return err
	}
	// Serialize the version check and atomic replacement across the GUI,
	// service and headless processes, including background traffic flushes.
	guard, err := userfile.LockWait(s.filePath+".lock", true, 400*time.Millisecond)
	if err != nil {
		return err
	}
	defer guard.Close()
	if err := s.checkCurrentLocked(); err != nil {
		return err
	}
	var f *os.File
	elevatedUnix := runtime.GOOS != "windows" && (os.Getuid() != os.Geteuid() || os.Geteuid() == 0)
	if elevatedUnix {
		// Transfer ownership only on a new private file so root-service or elevated
		// writes remain readable and writable by the desktop user.
		f, err = os.CreateTemp(filepath.Dir(s.filePath), ".hacbox-state-*")
	} else {
		f, err = os.OpenFile(s.filePath+".tmp", os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	}
	if err != nil {
		return err
	}
	if _, err = f.Write(raw); err == nil && elevatedUnix {
		err = userfile.ChownNewFile(f, filepath.Dir(s.filePath))
	}
	if err == nil {
		err = f.Sync()
	}
	var info os.FileInfo
	if err == nil {
		info, err = f.Stat()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = userfile.PublishTemp(f.Name(), s.filePath)
	}
	if err != nil {
		_ = os.Remove(f.Name())
		return err
	}
	s.disk.Store(&stateVersion{info, sha256.Sum256(raw)})
	if s.onMutate != nil {
		s.onMutate()
	}
	return nil
}

func (s *Store) Settings() model.AppSettings {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return cloneSettings(s.data.Settings)
}

func cloneProxyProfile(in model.ProxyProfile) model.ProxyProfile {
	cp := in
	if in.Config.TransportHeaders != nil {
		cp.Config.TransportHeaders = make(map[string][]string, len(in.Config.TransportHeaders))
		for key, values := range in.Config.TransportHeaders {
			cp.Config.TransportHeaders[key] = append([]string(nil), values...)
		}
	}
	cp.Config.ServerDnsFallbacks = append([]string(nil), in.Config.ServerDnsFallbacks...)
	cp.Config.Alpn = append([]string(nil), in.Config.Alpn...)
	cp.Config.ServerPorts = append([]string(nil), in.Config.ServerPorts...)
	cp.Config.SshHostKey = append([]string(nil), in.Config.SshHostKey...)
	cp.Config.WgLocalAddresses = append([]string(nil), in.Config.WgLocalAddresses...)
	cp.Config.WgReserved = append([]int(nil), in.Config.WgReserved...)
	cp.Config.MasqueLocalAddresses = append([]string(nil), in.Config.MasqueLocalAddresses...)
	cp.Config.OvpnPeerFingerprints = append([]string(nil), in.Config.OvpnPeerFingerprints...)
	cp.Config.OvpnDataCiphers = append([]string(nil), in.Config.OvpnDataCiphers...)
	cp.Config.OvpnLocalAddresses = append([]string(nil), in.Config.OvpnLocalAddresses...)
	cp.Config.ChainHops = append([]string(nil), in.Config.ChainHops...)
	return cp
}

func cloneProxyProfiles(in []model.ProxyProfile) []model.ProxyProfile {
	if in == nil {
		return nil
	}
	out := make([]model.ProxyProfile, len(in))
	for i, p := range in {
		out[i] = cloneProxyProfile(p)
	}
	return out
}

func clonePersistedData(in persistedData) persistedData {
	cp := in
	cp.Settings = cloneSettings(in.Settings)
	cp.Groups = append([]model.ProxyGroup(nil), in.Groups...)
	cp.Profiles = cloneProxyProfiles(in.Profiles)
	if in.Rules != nil {
		cp.Rules = append([]model.RoutingRule{}, in.Rules...)
	} else {
		cp.Rules = nil
	}
	if in.PolicyGroups != nil {
		cp.PolicyGroups = make([]model.PolicyGroup, len(in.PolicyGroups))
		for i, g := range in.PolicyGroups {
			pg := g
			pg.MemberRefs = append([]string(nil), g.MemberRefs...)
			pg.SourceGroupIds = append([]int64(nil), g.SourceGroupIds...)
			cp.PolicyGroups[i] = pg
		}
	}
	if in.CustomRuleSets != nil {
		cp.CustomRuleSets = append([]model.RuleSetEntry(nil), in.CustomRuleSets...)
	}
	if in.RoutingProfiles != nil {
		cp.RoutingProfiles = append([]model.RoutingProfile(nil), in.RoutingProfiles...)
	}
	return cp
}

// commitLocked persists s.data and rolls back to prev atomically if disk write fails,
// preserving memory/disk/revision consistency across all store mutations.
func (s *Store) commitLocked(prev persistedData) error {
	if err := s.saveOrRollbackLocked(prev); err != nil {
		return err
	}
	// Flush, traffic counters and latency measurements do not edit configuration.
	s.configRevision++
	return nil
}

func (s *Store) saveOrRollbackLocked(prev persistedData) error {
	if err := s.saveLocked(); err != nil {
		s.data = prev
		return err
	}
	return nil
}

func (s *Store) UpdateSettings(fn func(*model.AppSettings)) (model.AppSettings, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	fn(&s.data.Settings)
	s.normalizeLocked()
	if err := s.commitLocked(prev); err != nil {
		return cloneSettings(s.data.Settings), err
	}
	return cloneSettings(s.data.Settings), nil
}

func cloneSettings(in model.AppSettings) model.AppSettings {
	cp := in
	cp.PerAppEntries = append([]model.PerAppEntry(nil), in.PerAppEntries...)
	cp.PerAppBypassEntries = append([]model.PerAppEntry(nil), in.PerAppBypassEntries...)
	cp.PerAppProxyEntries = append([]model.PerAppEntry(nil), in.PerAppProxyEntries...)
	cp.TunAppBundles = append([]string(nil), in.TunAppBundles...)
	cp.TunBypassBundles = append([]string(nil), in.TunBypassBundles...)
	cp.TunProxyBundles = append([]string(nil), in.TunProxyBundles...)
	cp.WinBridgeBundles = append([]string(nil), in.WinBridgeBundles...)
	cp.WinBridgeEntries = append([]model.PerAppEntry(nil), in.WinBridgeEntries...)
	if in.LastProfileByGroup != nil {
		cp.LastProfileByGroup = make(map[int64]int64, len(in.LastProfileByGroup))
		for k, v := range in.LastProfileByGroup {
			cp.LastProfileByGroup[k] = v
		}
	}
	return cp
}

func (s *Store) Groups() []model.ProxyGroup {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := append([]model.ProxyGroup(nil), s.data.Groups...)
	sort.Slice(out, func(i, j int) bool {
		if out[i].OrderIndex != out[j].OrderIndex {
			return out[i].OrderIndex < out[j].OrderIndex
		}
		return out[i].ID < out[j].ID
	})
	return out
}

func (s *Store) GetGroup(id int64) (model.ProxyGroup, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, g := range s.data.Groups {
		if g.ID == id {
			return g, true
		}
	}
	return model.ProxyGroup{}, false
}

func (s *Store) CreateGroup(g model.ProxyGroup) (model.ProxyGroup, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	g.ID = s.data.NextGroupID
	s.data.NextGroupID++
	g.OrderIndex = len(s.data.Groups)
	s.data.Groups = append(s.data.Groups, g)
	if err := s.commitLocked(prev); err != nil {
		return model.ProxyGroup{}, err
	}
	return g, nil
}

func (s *Store) UpdateGroup(g model.ProxyGroup) (model.ProxyGroup, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.data.Groups {
		if s.data.Groups[i].ID == g.ID {
			prevData := clonePersistedData(s.data)
			prev := s.data.Groups[i]
			// Imported routing data is updated only with the full document.
			g.FinalOutbound = prev.FinalOutbound
			g.PendingSyncRouting = prev.PendingSyncRouting && g.SubscriptionUrl == prev.SubscriptionUrl && g.ImportMode == prev.ImportMode
			downgradedFromFull := strings.EqualFold(prev.ImportMode, "FULL_CONFIG") &&
				!strings.EqualFold(g.ImportMode, "FULL_CONFIG")
			if downgradedFromFull {
				g.ImportMode = "NODES_ONLY"
				g.HostsJson = ""
				g.FinalOutbound = ""
				nextPGs := make([]model.PolicyGroup, 0, len(s.data.PolicyGroups))
				for _, pg := range s.data.PolicyGroups {
					if pg.OriginGroupId != g.ID {
						nextPGs = append(nextPGs, pg)
					}
				}
				s.data.PolicyGroups = nextPGs
				nextRules := make([]model.RoutingRule, 0, len(s.data.Rules))
				for _, r := range s.data.Rules {
					if r.OriginGroupId != g.ID {
						nextRules = append(nextRules, r)
					}
				}
				s.data.Rules = nextRules
			}
			s.data.Groups[i] = g
			if err := s.commitLocked(prevData); err != nil {
				return prev, err
			}
			return g, nil
		}
	}
	return model.ProxyGroup{}, errors.New("group not found")
}

func (s *Store) DeleteGroup(id int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	nextGroups := make([]model.ProxyGroup, 0, len(s.data.Groups))
	for _, g := range s.data.Groups {
		if g.ID != id {
			nextGroups = append(nextGroups, g)
		}
	}
	s.data.Groups = nextGroups

	nextProfiles := make([]model.ProxyProfile, 0, len(s.data.Profiles))
	for _, p := range s.data.Profiles {
		if p.GroupID != id {
			nextProfiles = append(nextProfiles, p)
		}
	}
	s.data.Profiles = nextProfiles

	// Remove any FULL_CONFIG policy groups & routing rules owned by this deleted subscription.
	nextPGs := make([]model.PolicyGroup, 0, len(s.data.PolicyGroups))
	for _, pg := range s.data.PolicyGroups {
		if pg.OriginGroupId != id {
			nextPGs = append(nextPGs, pg)
		}
	}
	s.data.PolicyGroups = nextPGs

	nextRules := make([]model.RoutingRule, 0, len(s.data.Rules))
	for _, r := range s.data.Rules {
		if r.OriginGroupId != id {
			nextRules = append(nextRules, r)
		}
	}
	s.data.Rules = nextRules

	if s.data.Settings.SmartMode.ActiveGroupID == id {
		s.data.Settings.SmartMode.Active = false
		s.data.Settings.SmartMode.ActiveGroupID = 0
	}
	s.data.Settings.SmartMode = s.data.Settings.SmartMode.WithoutGroup(id)
	if s.data.Settings.LastProfileByGroup != nil {
		delete(s.data.Settings.LastProfileByGroup, id)
	}

	if !s.profileExistsLocked(s.data.Settings.SelectedProfileId) {
		s.data.Settings.SelectedProfileId = s.firstProfileIDLocked()
	}
	s.syncSelectedGroupToProfileLocked()
	return s.commitLocked(prev)
}

func (s *Store) ensureTargetGroupLocked(groupID int64) int64 {
	if groupID > 0 {
		for _, g := range s.data.Groups {
			if g.ID == groupID {
				return groupID
			}
		}
	}
	if len(s.data.Groups) > 0 {
		return s.data.Groups[0].ID
	}
	g := model.ProxyGroup{
		ID:         s.data.NextGroupID,
		Name:       "Default",
		Type:       model.GroupManual,
		OrderIndex: 0,
	}
	s.data.NextGroupID++
	s.data.Groups = append(s.data.Groups, g)
	return g.ID
}

// PruneEmptyDefaultGroup removes the initial empty manual "Default" placeholder once real groups exist.
func (s *Store) PruneEmptyDefaultGroup() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.data.Groups) <= 1 {
		return nil
	}
	changed := false
	nextGroups := make([]model.ProxyGroup, 0, len(s.data.Groups))
	for _, g := range s.data.Groups {
		if g.ID == 1 && g.Type == model.GroupManual && strings.EqualFold(g.Name, "Default") && s.countProfilesInGroupLocked(g.ID) == 0 {
			changed = true
			continue
		}
		nextGroups = append(nextGroups, g)
	}
	if !changed {
		return nil
	}
	prev := clonePersistedData(s.data)
	s.data.Groups = nextGroups
	if s.data.Settings.SelectedGroupId == 1 && len(s.data.Groups) > 0 {
		s.data.Settings.SelectedGroupId = s.data.Groups[0].ID
	}
	return s.commitLocked(prev)
}

func (s *Store) Profiles() []model.ProxyProfile {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := cloneProxyProfiles(s.data.Profiles)
	scoped := map[int64]bool{}
	for _, g := range s.data.Groups {
		scoped[g.ID] = g.PendingSyncRouting || strings.EqualFold(g.ImportMode, "FULL_CONFIG")
	}
	for i := range out {
		out[i].OwnedPolicyOnly = scoped[out[i].GroupID]
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].GroupID != out[j].GroupID {
			return out[i].GroupID < out[j].GroupID
		}
		if out[i].OrderIndex != out[j].OrderIndex {
			return out[i].OrderIndex < out[j].OrderIndex
		}
		return out[i].ID < out[j].ID
	})
	return out
}

func (s *Store) GetProfile(id int64) (model.ProxyProfile, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, p := range s.data.Profiles {
		if p.ID == id {
			return cloneProxyProfile(p), true
		}
	}
	return model.ProxyProfile{}, false
}

func (s *Store) SaveProfile(p model.ProxyProfile) (model.ProxyProfile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	p.GroupID = s.ensureTargetGroupLocked(p.GroupID)
	if p.ID <= 0 {
		p.ID = s.data.NextProfileID
		s.data.NextProfileID++
		p.CreatedAt = model.NowMs()
		p.LatencyMs = -1
		p.OrderIndex = s.countProfilesInGroupLocked(p.GroupID)
		s.data.Profiles = append(s.data.Profiles, cloneProxyProfile(p))
		if s.data.Settings.SelectedProfileId <= 0 {
			s.data.Settings.SelectedProfileId = p.ID
			s.data.Settings.SelectedGroupId = p.GroupID
		}
	} else {
		updated := false
		for i := range s.data.Profiles {
			if s.data.Profiles[i].ID == p.ID {
				p.CreatedAt = s.data.Profiles[i].CreatedAt
				if prevGroup := s.data.Profiles[i].GroupID; p.GroupID != prevGroup {
					s.blockDeletedFinalLocked(prevGroup, "node:"+strconv.FormatInt(p.ID, 10))
				}
				s.data.Profiles[i] = cloneProxyProfile(p)
				updated = true
				break
			}
		}
		if !updated {
			s.data = prev
			return model.ProxyProfile{}, errors.New("profile not found")
		}
	}
	if err := s.commitLocked(prev); err != nil {
		return model.ProxyProfile{}, err
	}
	return p, nil
}

func (s *Store) ReplaceGroupProfiles(groupID int64, profiles []model.ProxyProfile) ([]model.ProxyProfile, error) {
	added, _, err := s.ReplaceGroupProfilesWithRemap(groupID, profiles)
	return added, err
}

// ReplaceGroupProfilesWithRemap returns the same identity decisions used for
// policy references. Staged callers publish them only after committing the view.
func (s *Store) ReplaceGroupProfilesWithRemap(groupID int64, profiles []model.ProxyProfile) ([]model.ProxyProfile, map[int64]int64, error) {
	return s.ReplaceGroupProfilesWithDetours(groupID, profiles, nil)
}

// ReplaceGroupProfilesWithDetours binds batch-local dependencies under the
// same lock as ID allocation, before default selection and identity remapping.
func (s *Store) ReplaceGroupProfilesWithDetours(groupID int64, profiles []model.ProxyProfile, detours map[int]int) ([]model.ProxyProfile, map[int64]int64, error) {
	if err := validateDetours(profiles, detours); err != nil {
		return nil, nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	var oldSelectedID int64
	oldSelectedWasInGroup := false
	for _, p := range s.data.Profiles {
		if p.ID == s.data.Settings.SelectedProfileId && p.GroupID == groupID {
			oldSelectedID = p.ID
			oldSelectedWasInGroup = true
			break
		}
	}

	kept := make([]model.ProxyProfile, 0, len(s.data.Profiles)+len(profiles))
	oldGroup := make([]model.ProxyProfile, 0)
	for _, p := range s.data.Profiles {
		if p.GroupID != groupID {
			kept = append(kept, p)
		} else {
			oldGroup = append(oldGroup, p)
		}
	}
	added := make([]model.ProxyProfile, 0, len(profiles))
	now := model.NowMs()
	firstID := s.data.NextProfileID
	for i, p := range profiles {
		if target, ok := detours[i]; ok {
			p.Config.DetourRef = fmt.Sprintf("node:%d", firstID+int64(target))
		}
		p.ID = s.data.NextProfileID
		s.data.NextProfileID++
		p.GroupID = groupID
		p.OrderIndex = i
		p.CreatedAt = now
		p.LatencyMs = -1
		added = append(added, p)
		kept = append(kept, cloneProxyProfile(p))
	}
	s.data.Profiles = kept
	remap := BuildProfileIDRemap(oldGroup, added)
	if len(remap) > 0 {
		s.remapNodeRefsLocked(remap)
	}
	for i := range s.data.Groups {
		g := &s.data.Groups[i]
		if g.ID == groupID && strings.HasPrefix(g.FinalOutbound, "node:") {
			g.FinalOutbound = s.effectiveFinalLocked(*g)
		}
	}
	if oldSelectedWasInGroup {
		if matchedNewID := remap[oldSelectedID]; matchedNewID > 0 {
			s.data.Settings.SelectedProfileId = matchedNewID
		} else if len(added) > 0 {
			chosen, _ := PickDefaultProfile(added, 0)
			s.data.Settings.SelectedProfileId = chosen.ID
		} else {
			s.data.Settings.SelectedProfileId = s.firstProfileIDLocked()
		}
	} else if s.data.Settings.SelectedProfileId <= 0 && len(added) > 0 {
		chosen, _ := PickDefaultProfile(added, 0)
		s.data.Settings.SelectedProfileId = chosen.ID
		s.data.Settings.SelectedGroupId = groupID
	}
	s.syncSelectedGroupToProfileLocked()
	// A subscription refresh cannot opt the user out of Smart. Unlike an
	// explicit deletion, reject a replacement that empties the active pool.
	if smart := prev.Settings.SmartMode; smart.Active && smart.ActiveGroupID == groupID && !s.data.Settings.SmartMode.Active {
		s.data = prev
		return nil, nil, errors.New("smart: no eligible proxy in refreshed group; existing configuration preserved")
	}
	if err := s.commitLocked(prev); err != nil {
		return nil, nil, err
	}
	return added, remap, nil
}

// AccountIdentityDigest returns a protocol-aware in-memory SHA-256 digest covering all
// client-account credentials and identity fields (WireGuard private key & local addresses,
// MASQUE, OpenVPN, OpenConnect, SSH, Snell, Hysteria2 obfs, Realm, Chain, Custom, etc.).
// Protocol-specific fields with non-empty defaults (like WgLocalAddresses) are strictly gated
// so non-WireGuard unauthenticated nodes still produce "". Never logged or persisted.
func AccountIdentityDigest(c model.ProxyConfig, protocolOverride model.ProxyProtocol) string {
	proto := strings.ToUpper(strings.TrimSpace(string(protocolOverride)))
	if proto == "" {
		proto = strings.ToUpper(strings.TrimSpace(string(c.Protocol)))
	}
	var parts []string
	add := func(key, val string) {
		if t := strings.TrimSpace(val); t != "" {
			parts = append(parts, key+"="+t)
		}
	}
	addSorted := func(key string, vals []string) {
		norm := make([]string, 0, len(vals))
		for _, v := range vals {
			if t := strings.ToLower(strings.TrimSpace(v)); t != "" {
				norm = append(norm, t)
			}
		}
		if len(norm) == 0 {
			return
		}
		sort.Strings(norm)
		parts = append(parts, key+"="+strings.Join(norm, ","))
	}
	add("uuid", c.UUID)
	add("pw", c.Password)
	add("user", c.Username)
	add("vlessEnc", c.VlessEncryption)
	add("obfsType", c.ObfsType)
	add("obfsPw", c.ObfsPassword)
	add("ssrParam", c.SsrProtocolParam)
	add("realmId", c.RealmId)
	add("realmTok", c.RealmToken)
	if c.RealityEnabled || strings.TrimSpace(c.RealityPublicKey) != "" || strings.TrimSpace(c.RealityShortId) != "" {
		add("realityPub", c.RealityPublicKey)
		add("realitySid", c.RealityShortId)
	}
	add("juicityPin", c.JuicityPinnedCertSha256)
	if dt := strings.TrimSpace(c.DetourRef); dt != "" && !strings.HasPrefix(dt, "node:") && !strings.HasPrefix(dt, "node_") {
		add("detour", dt)
	}

	if proto == string(model.ProtocolWireGuard) || strings.TrimSpace(c.WgPrivateKey) != "" || strings.TrimSpace(c.WgPeerPublicKey) != "" || strings.TrimSpace(c.WgPreSharedKey) != "" {
		add("wgPriv", c.WgPrivateKey)
		add("wgPeer", c.WgPeerPublicKey)
		add("wgPsk", c.WgPreSharedKey)
		addSorted("wgAddr", c.WgLocalAddresses)
		if len(c.WgReserved) > 0 {
			res := make([]string, len(c.WgReserved))
			for i, n := range c.WgReserved {
				res[i] = strconv.Itoa(n)
			}
			parts = append(parts, "wgRes="+strings.Join(res, ","))
		}
	}
	if proto == string(model.ProtocolMasque) || strings.TrimSpace(c.MasquePrivateKey) != "" || strings.TrimSpace(c.MasquePublicKey) != "" || strings.TrimSpace(c.MasqueUri) != "" {
		add("masqPriv", c.MasquePrivateKey)
		add("masqPub", c.MasquePublicKey)
		addSorted("masqAddr", c.MasqueLocalAddresses)
		uri := strings.TrimSpace(c.MasqueUri)
		if uri == "" {
			uri = "https://cloudflareaccess.com"
		}
		add("masqUri", uri)
		// The default transport is H3, including when the field is absent.
		switch strings.ToLower(strings.TrimSpace(c.MasqueNetwork)) {
		case "h2", "http2":
			add("masqNet", "h2")
		}
	}
	if proto == string(model.ProtocolOpenVPN) || strings.TrimSpace(c.OvpnClientCert) != "" || strings.TrimSpace(c.OvpnClientKey) != "" || strings.TrimSpace(c.OvpnStaticKey) != "" || strings.TrimSpace(c.OvpnTlsCryptKey) != "" {
		add("ovpnCert", c.OvpnClientCert)
		add("ovpnKey", c.OvpnClientKey)
		add("ovpnStatic", c.OvpnStaticKey)
		add("ovpnCrypt", c.OvpnTlsCryptKey)
		add("ovpnCa", c.OvpnCaCert)
		addSorted("ovpnFp", c.OvpnPeerFingerprints)
		addSorted("ovpnAddr", c.OvpnLocalAddresses)
	}
	if proto == string(model.ProtocolOpenConnect) || strings.TrimSpace(c.OcAuthGroup) != "" || strings.TrimSpace(c.OcCookie) != "" || strings.TrimSpace(c.OcCertificate) != "" || strings.TrimSpace(c.OcKey) != "" {
		add("ocGroup", c.OcAuthGroup)
		add("ocCookie", c.OcCookie)
		add("ocCert", c.OcCertificate)
		add("ocKey", c.OcKey)
		add("ocPath", c.OcPath)
		add("ocFp", c.OcFingerprint)
	}
	if proto == string(model.ProtocolSSH) || strings.TrimSpace(c.SshPrivateKey) != "" || strings.TrimSpace(c.SshPrivateKeyPassphrase) != "" {
		add("sshKey", c.SshPrivateKey)
		add("sshPass", c.SshPrivateKeyPassphrase)
		addSorted("sshHost", c.SshHostKey)
	}
	if proto == string(model.ProtocolSnell) || strings.TrimSpace(c.SnellUserKey) != "" {
		add("snellKey", c.SnellUserKey)
	}
	if proto == string(model.ProtocolShadowsocksR) {
		add("ssrProto", c.SsrProtocol)
		add("ssrObfs", c.SsrObfs)
		add("ssrObfsParam", c.SsrObfsParam)
	}
	if proto == string(model.ProtocolMieru) || strings.TrimSpace(c.MieruDialerProtocol) != "" || strings.TrimSpace(c.MieruDialerHost) != "" || c.MieruDialerPort > 0 || strings.TrimSpace(c.MieruDialerUsername) != "" || strings.TrimSpace(c.MieruDialerPassword) != "" {
		add("mieruRange", c.MieruPortRange)
		add("mieruDProto", strings.ToLower(c.MieruDialerProtocol))
		add("mieruDHost", strings.ToLower(c.MieruDialerHost))
		if c.MieruDialerPort > 0 {
			parts = append(parts, "mieruDPort="+strconv.Itoa(c.MieruDialerPort))
		}
		if c.MieruDialerUdpAssociate {
			parts = append(parts, "mieruDUdp=1")
		}
		add("mieruDUser", c.MieruDialerUsername)
		add("mieruDPass", c.MieruDialerPassword)
	}
	if proto == string(model.ProtocolCustom) || strings.TrimSpace(c.RawSingBoxJson) != "" {
		add("raw", c.RawSingBoxJson)
	}
	if proto == string(model.ProtocolChain) || len(c.ChainHops) > 0 {
		hops := make([]string, 0, len(c.ChainHops))
		for _, h := range c.ChainHops {
			t := strings.TrimSpace(h)
			if t == "" {
				continue
			}
			// Numeric hop IDs vary across devices and re-imports; upstream node identity
			// is verified semantically by extractUpstreamDetourSignature + leaf-to-root DAG check.
			if rest, ok := strings.CutPrefix(t, "node:"); ok {
				if id, err := strconv.ParseInt(rest, 10, 64); err == nil && id > 0 {
					hops = append(hops, "<node>")
					continue
				}
			} else if rest, ok := strings.CutPrefix(t, "node_"); ok {
				if id, err := strconv.ParseInt(rest, 10, 64); err == nil && id > 0 {
					hops = append(hops, "<node>")
					continue
				}
			}
			hops = append(hops, t)
		}
		if len(hops) > 0 {
			parts = append(parts, "hops="+strings.Join(hops, ","))
		}
	}
	if len(parts) == 0 {
		return ""
	}
	sum := sha256.Sum256([]byte(strings.Join(parts, "\x00")))
	return fmt.Sprintf("sha256:%x", sum)
}

func profileCredFingerprint(c model.ProxyConfig, protocolOverride model.ProxyProtocol) string {
	parts := []string{
		AccountIdentityDigest(c, protocolOverride),
		strings.TrimSpace(c.Sni),
		strings.TrimSpace(c.TransportHost),
		strings.TrimSpace(c.TransportPath),
		strings.TrimSpace(c.Method),
		strings.TrimSpace(c.VlessEncryption),
		strings.TrimSpace(c.OcAuthGroup),
	}
	return strings.Join(parts, "\x00")
}

func compatibleProvenance(a, b string) bool {
	return a == "" || b == "" || a == b
}

// BuildProfileIDRemap matches deleted subscription profile IDs to their newly inserted
// replacements so active selection, CHAIN hops, per-node detourRef, policy-group selections,
// and routing rules survive refreshes without shifting across providers or accounts.
func BuildProfileIDRemap(oldList, newList []model.ProxyProfile) map[int64]int64 {
	if len(oldList) == 0 || len(newList) == 0 {
		return nil
	}
	remap := make(map[int64]int64, len(oldList))
	used := make(map[int64]bool, len(newList))

	protoOf := func(p model.ProxyProfile) string {
		pr := strings.ToUpper(strings.TrimSpace(string(p.Protocol)))
		if pr == "" {
			pr = strings.ToUpper(strings.TrimSpace(string(p.Config.Protocol)))
		}
		return pr
	}
	provOf := func(p model.ProxyProfile) string { return strings.TrimSpace(p.Config.SourceProvider) }
	srcNameOf := func(p model.ProxyProfile) string { return strings.TrimSpace(p.Config.SourceName) }
	epKey := func(p model.ProxyProfile) string {
		return fmt.Sprintf("%s\x00%s\x00%d", protoOf(p), strings.ToLower(strings.TrimSpace(p.Config.Server)), p.Config.ServerPort)
	}
	epCredKey := func(p model.ProxyProfile) string {
		return epKey(p) + "\x00" + profileCredFingerprint(p.Config, p.Protocol)
	}
	fullKey := func(p model.ProxyProfile) string {
		return fmt.Sprintf("%s\x00%s\x00%s\x00%s", strings.TrimSpace(p.Name), provOf(p), srcNameOf(p), epCredKey(p))
	}
	provEpKey := func(p model.ProxyProfile) string {
		return fmt.Sprintf("%s\x00%s\x00%s", provOf(p), srcNameOf(p), epCredKey(p))
	}
	provSrcKey := func(p model.ProxyProfile) string {
		return provOf(p) + "\x00" + srcNameOf(p)
	}

	byFull := make(map[string][]model.ProxyProfile, len(newList))
	byProvEp := make(map[string][]model.ProxyProfile, len(newList))
	byProvSrc := make(map[string][]model.ProxyProfile, len(newList))
	byEpCred := make(map[string][]model.ProxyProfile, len(newList))
	byName := make(map[string][]model.ProxyProfile, len(newList))
	byEp := make(map[string][]model.ProxyProfile, len(newList))
	for _, np := range newList {
		byFull[fullKey(np)] = append(byFull[fullKey(np)], np)
		if provOf(np) != "" || srcNameOf(np) != "" {
			byProvEp[provEpKey(np)] = append(byProvEp[provEpKey(np)], np)
		}
		if provOf(np) != "" && srcNameOf(np) != "" {
			byProvSrc[provSrcKey(np)] = append(byProvSrc[provSrcKey(np)], np)
		}
		if strings.TrimSpace(np.Config.Server) != "" && np.Config.ServerPort > 0 {
			byEpCred[epCredKey(np)] = append(byEpCred[epCredKey(np)], np)
			byEp[epKey(np)] = append(byEp[epKey(np)], np)
		}
		byName[strings.TrimSpace(np.Name)] = append(byName[strings.TrimSpace(np.Name)], np)
	}

	pickFirst := func(cands []model.ProxyProfile) (int64, bool) {
		for _, c := range cands {
			if !used[c.ID] {
				used[c.ID] = true
				return c.ID, true
			}
		}
		return 0, false
	}

	// Tier 1: Exact full identity (display name + provenance + endpoint + credentials).
	for _, op := range oldList {
		if id, ok := pickFirst(byFull[fullKey(op)]); ok {
			remap[op.ID] = id
		}
	}
	// Tier 2: Exact provenance + endpoint + credentials (survives synthetic "(2)" suffix shifts).
	for _, op := range oldList {
		if _, done := remap[op.ID]; done {
			continue
		}
		if (provOf(op) == "" && srcNameOf(op) == "") || strings.TrimSpace(op.Config.Server) == "" || op.Config.ServerPort <= 0 {
			continue
		}
		if id, ok := pickFirst(byProvEp[provEpKey(op)]); ok {
			remap[op.ID] = id
		}
	}
	// Tier 3: Same-provider exact endpoint + credential match (locks unchanged accounts 1:1 BEFORE
	// source-name fallback so renumbering Seat1->Seat2 / Seat2->Seat3 never swaps accounts).
	oldSameProvEpCredCount := make(map[string]int)
	for _, op := range oldList {
		if _, done := remap[op.ID]; !done && strings.TrimSpace(op.Config.Server) != "" && op.Config.ServerPort > 0 {
			oldSameProvEpCredCount[provOf(op)+"\x00"+epCredKey(op)]++
		}
	}
	for _, op := range oldList {
		if _, done := remap[op.ID]; done || strings.TrimSpace(op.Config.Server) == "" || op.Config.ServerPort <= 0 {
			continue
		}
		var sameProv []model.ProxyProfile
		for _, c := range byEpCred[epCredKey(op)] {
			if !used[c.ID] && provOf(c) == provOf(op) {
				sameProv = append(sameProv, c)
			}
		}
		if len(sameProv) == 1 && oldSameProvEpCredCount[provOf(op)+"\x00"+epCredKey(op)] == 1 {
			used[sameProv[0].ID] = true
			remap[op.ID] = sameProv[0].ID
		} else if len(sameProv) > 1 {
			for _, c := range sameProv {
				if strings.TrimSpace(c.Name) == strings.TrimSpace(op.Name) || (srcNameOf(op) != "" && srcNameOf(c) == srcNameOf(op)) {
					used[c.ID] = true
					remap[op.ID] = c.ID
					break
				}
			}
		}
	}
	// Tier 4: Unique provider + original source name (handles same provider rotating server IP/domain
	// after unchanged endpoint+account pairs in that provider have already been locked).
	oldProvSrcCount := make(map[string]int)
	for _, op := range oldList {
		if _, done := remap[op.ID]; !done && provOf(op) != "" && srcNameOf(op) != "" {
			oldProvSrcCount[provSrcKey(op)]++
		}
	}
	for _, op := range oldList {
		if _, done := remap[op.ID]; done || provOf(op) == "" || srcNameOf(op) == "" {
			continue
		}
		k := provSrcKey(op)
		if oldProvSrcCount[k] != 1 {
			continue
		}
		var matches []model.ProxyProfile
		for _, c := range byProvSrc[k] {
			if !used[c.ID] {
				matches = append(matches, c)
			}
		}
		if len(matches) == 1 {
			used[matches[0].ID] = true
			remap[op.ID] = matches[0].ID
		}
	}
	// Tier 5: Compatible endpoint + credential fingerprint for legacy profiles missing provenance
	// (never crosses between two distinct non-empty providers).
	oldEpCredCount := make(map[string]int)
	for _, op := range oldList {
		if _, done := remap[op.ID]; !done && strings.TrimSpace(op.Config.Server) != "" && op.Config.ServerPort > 0 {
			oldEpCredCount[epCredKey(op)]++
		}
	}
	for _, op := range oldList {
		if _, done := remap[op.ID]; done || strings.TrimSpace(op.Config.Server) == "" || op.Config.ServerPort <= 0 {
			continue
		}
		var compat []model.ProxyProfile
		for _, c := range byEpCred[epCredKey(op)] {
			if !used[c.ID] && compatibleProvenance(provOf(op), provOf(c)) {
				compat = append(compat, c)
			}
		}
		if len(compat) == 1 && oldEpCredCount[epCredKey(op)] == 1 {
			used[compat[0].ID] = true
			remap[op.ID] = compat[0].ID
		} else if len(compat) > 1 {
			for _, c := range compat {
				if strings.TrimSpace(c.Name) == strings.TrimSpace(op.Name) || (srcNameOf(op) != "" && srcNameOf(c) == srcNameOf(op)) {
					used[c.ID] = true
					remap[op.ID] = c.ID
					break
				}
			}
		}
	}
	// Tier 6: Unambiguous display name within the exact same provenance (handles inline node IP rotation
	// without ever letting a new inline node hijack a provider node of the same name).
	oldProvNameCount := make(map[string]int)
	for _, op := range oldList {
		if _, done := remap[op.ID]; !done {
			oldProvNameCount[provOf(op)+"\x00"+strings.TrimSpace(op.Name)]++
		}
	}
	for _, op := range oldList {
		if _, done := remap[op.ID]; done {
			continue
		}
		name := strings.TrimSpace(op.Name)
		if name == "" || oldProvNameCount[provOf(op)+"\x00"+name] != 1 {
			continue
		}
		var matches []model.ProxyProfile
		for _, c := range byName[name] {
			if !used[c.ID] && provOf(c) == provOf(op) {
				matches = append(matches, c)
			}
		}
		if len(matches) == 1 {
			used[matches[0].ID] = true
			remap[op.ID] = matches[0].ID
		}
	}
	// Tier 7: Unique endpoint fallback when credentials rotated and name changed on a non-shared host.
	oldEpCount := make(map[string]int)
	for _, op := range oldList {
		if _, done := remap[op.ID]; !done && strings.TrimSpace(op.Config.Server) != "" && op.Config.ServerPort > 0 {
			oldEpCount[epKey(op)]++
		}
	}
	for _, op := range oldList {
		if _, done := remap[op.ID]; done || strings.TrimSpace(op.Config.Server) == "" || op.Config.ServerPort <= 0 {
			continue
		}
		k := epKey(op)
		if oldEpCount[k] != 1 {
			continue
		}
		var matches []model.ProxyProfile
		for _, c := range byEp[k] {
			if !used[c.ID] && compatibleProvenance(provOf(op), provOf(c)) {
				matches = append(matches, c)
			}
		}
		if len(matches) == 1 {
			used[matches[0].ID] = true
			remap[op.ID] = matches[0].ID
		}
	}
	return remap
}

func (s *Store) remapNodeRefsLocked(remap map[int64]int64) {
	rewrite := func(raw string) string {
		t := strings.TrimSpace(raw)
		if !strings.HasPrefix(t, "node:") {
			return raw
		}
		oldID, err := strconv.ParseInt(strings.TrimPrefix(t, "node:"), 10, 64)
		if err != nil {
			return raw
		}
		if newID, ok := remap[oldID]; ok && newID != oldID {
			return fmt.Sprintf("node:%d", newID)
		}
		return raw
	}
	rewriteSelection := func(raw string) string {
		t := strings.TrimSpace(raw)
		if strings.HasPrefix(t, "node_") {
			if oldID, err := strconv.ParseInt(strings.TrimPrefix(t, "node_"), 10, 64); err == nil && oldID > 0 {
				if newID, ok := remap[oldID]; ok {
					return fmt.Sprintf("node:%d", newID)
				}
				return fmt.Sprintf("node:%d", oldID)
			}
		}
		return rewrite(raw)
	}
	for i := range s.data.Profiles {
		p := &s.data.Profiles[i]
		if p.Config.DetourRef != "" {
			p.Config.DetourRef = rewrite(p.Config.DetourRef)
		}
		if len(p.Config.ChainHops) > 0 {
			hops := append([]string(nil), p.Config.ChainHops...)
			for j := range hops {
				hops[j] = rewrite(hops[j])
			}
			p.Config.ChainHops = hops
		}
	}
	for i := range s.data.PolicyGroups {
		pg := &s.data.PolicyGroups[i]
		if pg.Selected != "" {
			pg.Selected = rewriteSelection(pg.Selected)
		}
		if len(pg.MemberRefs) > 0 {
			refs := append([]string(nil), pg.MemberRefs...)
			for j := range refs {
				refs[j] = rewrite(refs[j])
			}
			pg.MemberRefs = refs
		}
	}
	for i := range s.data.Groups {
		s.data.Groups[i].FinalOutbound = rewrite(s.data.Groups[i].FinalOutbound)
	}
	for i := range s.data.Rules {
		s.data.Rules[i].Outbound = rewrite(s.data.Rules[i].Outbound)
	}
	if next, changed := override.RemapAppendNodeGroupRefs(s.data.Settings.OverrideJson, remap); changed {
		s.data.Settings.OverrideJson = next
	}
}

func (s *Store) AddProfiles(groupID int64, profiles []model.ProxyProfile) ([]model.ProxyProfile, error) {
	return s.AddProfilesWithDetours(groupID, profiles, nil)
}

// AddProfilesWithDetours binds file-local indices only to IDs reserved by this append.
func (s *Store) AddProfilesWithDetours(groupID int64, profiles []model.ProxyProfile, detours map[int]int) ([]model.ProxyProfile, error) {
	if err := validateDetours(profiles, detours); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	groupID = s.ensureTargetGroupLocked(groupID)
	baseOrder := s.countProfilesInGroupLocked(groupID)
	now := model.NowMs()
	added := make([]model.ProxyProfile, 0, len(profiles))
	firstID := s.data.NextProfileID
	for i, p := range profiles {
		if target, ok := detours[i]; ok {
			p.Config.DetourRef = fmt.Sprintf("node:%d", firstID+int64(target))
		}
		p.ID = s.data.NextProfileID
		s.data.NextProfileID++
		p.GroupID = groupID
		p.OrderIndex = baseOrder + i
		p.CreatedAt = now
		p.LatencyMs = -1
		s.data.Profiles = append(s.data.Profiles, cloneProxyProfile(p))
		added = append(added, p)
	}
	if s.data.Settings.SelectedProfileId <= 0 && len(added) > 0 {
		chosen, _ := PickDefaultProfile(added, 0)
		s.data.Settings.SelectedProfileId = chosen.ID
		s.data.Settings.SelectedGroupId = groupID
	}
	s.syncSelectedGroupToProfileLocked()
	if err := s.commitLocked(prev); err != nil {
		return nil, err
	}
	return added, nil
}

func (s *Store) DeleteProfile(id int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	next := s.data.Profiles[:0]
	for _, p := range s.data.Profiles {
		if p.ID != id {
			next = append(next, p)
		} else {
			s.blockDeletedFinalLocked(p.GroupID, "node:"+strconv.FormatInt(id, 10))
		}
	}
	s.data.Profiles = next
	if s.data.Settings.SelectedProfileId == id {
		s.data.Settings.SelectedProfileId = s.firstProfileIDLocked()
	}
	s.syncSelectedGroupToProfileLocked()
	return s.commitLocked(prev)
}

func (s *Store) UpdateProfileLatency(id int64, latencyMs int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.data.Profiles {
		if s.data.Profiles[i].ID == id {
			s.data.Profiles[i].LatencyMs = latencyMs
			return s.saveLocked()
		}
	}
	return nil
}

// SetProbeLatency refuses results from a deleted, replaced or edited node.
func (s *Store) SetProbeLatency(expected model.ProxyProfile, ms int) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, p := range s.data.Profiles {
		if p.ID == expected.ID {
			if !sameProfileEndpoint(p, expected) {
				return false
			}
			s.data.Profiles[i].LatencyMs = ms
			if s.onMutate != nil {
				s.onMutate()
			}
			return true
		}
	}
	return false
}

// SetProfileLatencyMemory updates a profile's latency in memory without triggering
// an immediate synchronous disk fsync; callers running batch/group tests call Flush() once at the end.
func (s *Store) SetProfileLatencyMemory(id int64, latencyMs int) {
	s.mu.Lock()
	changed := false
	for i := range s.data.Profiles {
		if s.data.Profiles[i].ID == id {
			s.data.Profiles[i].LatencyMs = latencyMs
			changed = true
			break
		}
	}
	if changed && s.onMutate != nil {
		s.onMutate()
	}
	s.mu.Unlock()
}

// Flush persists the current in-memory store state to disk atomically once.
func (s *Store) Flush() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.saveLocked()
}

// ClearGroupLatencies returns the same set of IDs for clearing live history,
// including nodes that have only been measured by an automatic group.
func (s *Store) ClearGroupLatencies(groupID int64) ([]int64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	var ids []int64
	for i := range s.data.Profiles {
		if groupID <= 0 || s.data.Profiles[i].GroupID == groupID {
			s.data.Profiles[i].LatencyMs = -1
			ids = append(ids, s.data.Profiles[i].ID)
		}
	}
	if err := s.saveOrRollbackLocked(prev); err != nil {
		return nil, err
	}
	return ids, nil
}

func (s *Store) DeleteTimedOutProfiles(groupID int64) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	removed := 0
	finals := make(map[int64]*model.ProxyGroup)
	for i := range s.data.Groups {
		g := &s.data.Groups[i]
		if strings.HasPrefix(g.FinalOutbound, "node:") {
			finals[g.ID] = g
		}
	}
	selectedID := s.data.Settings.SelectedProfileId
	kept := s.data.Profiles[:0]
	for _, p := range s.data.Profiles {
		if (groupID <= 0 || p.GroupID == groupID) && p.LatencyMs == 0 && p.ID != selectedID {
			if g := finals[p.GroupID]; g != nil && g.FinalOutbound == "node:"+strconv.FormatInt(p.ID, 10) {
				g.FinalOutbound = "block"
			}
			removed++
			continue
		}
		kept = append(kept, p)
	}
	s.data.Profiles = kept

	if !s.profileExistsLocked(s.data.Settings.SelectedProfileId) {
		s.data.Settings.SelectedProfileId = s.firstProfileIDLocked()
	}
	s.syncSelectedGroupToProfileLocked()
	if err := s.commitLocked(prev); err != nil {
		return 0, err
	}
	return removed, nil
}

// ProfileConfigFingerprint returns a canonical string representing a node's effective
// connection configuration, ignoring display name, latency, traffic, and subscription provenance.
func ProfileConfigFingerprint(c model.ProxyConfig) string {
	norm := c
	norm.SourceProvider = ""
	norm.SourceName = ""
	server := strings.TrimSpace(norm.Server)
	if strings.HasPrefix(server, "[") && strings.HasSuffix(server, "]") && len(server) > 2 {
		server = server[1 : len(server)-1]
	}
	norm.Server = strings.ToLower(server)
	norm.Method = strings.ToLower(strings.TrimSpace(norm.Method))
	norm.Security = strings.ToLower(strings.TrimSpace(norm.Security))
	norm.PacketEncoding = strings.ToLower(strings.TrimSpace(norm.PacketEncoding))
	norm.Transport = strings.ToLower(strings.TrimSpace(norm.Transport))
	if norm.Transport == "" {
		norm.Transport = "tcp"
	}
	norm.Sni = strings.ToLower(strings.TrimSpace(norm.Sni))
	norm.TransportHost = strings.ToLower(strings.TrimSpace(norm.TransportHost))
	norm.UtlsFingerprint = strings.ToLower(strings.TrimSpace(norm.UtlsFingerprint))
	norm.CongestionControl = strings.ToLower(strings.TrimSpace(norm.CongestionControl))
	norm.UdpRelayMode = strings.ToLower(strings.TrimSpace(norm.UdpRelayMode))
	if len(norm.TransportHeaders) == 0 {
		norm.TransportHeaders = nil
	}
	if len(norm.WgAmnezia) == 0 {
		norm.WgAmnezia = nil
	}
	if len(norm.RealmStun) == 0 {
		norm.RealmStun = nil
	}
	if len(norm.Alpn) == 0 {
		norm.Alpn = nil
	}
	if len(norm.ServerPorts) == 0 {
		norm.ServerPorts = nil
	}
	if len(norm.SshHostKey) == 0 {
		norm.SshHostKey = nil
	}
	if len(norm.WgLocalAddresses) == 0 {
		norm.WgLocalAddresses = nil
	}
	if len(norm.WgReserved) == 0 {
		norm.WgReserved = nil
	}
	if len(norm.MasqueLocalAddresses) == 0 {
		norm.MasqueLocalAddresses = nil
	}
	if len(norm.OvpnPeerFingerprints) == 0 {
		norm.OvpnPeerFingerprints = nil
	}
	if len(norm.OvpnDataCiphers) == 0 {
		norm.OvpnDataCiphers = nil
	}
	if len(norm.OvpnLocalAddresses) == 0 {
		norm.OvpnLocalAddresses = nil
	}
	if len(norm.ServerDnsFallbacks) == 0 {
		norm.ServerDnsFallbacks = nil
	}
	if len(norm.ChainHops) == 0 {
		norm.ChainHops = nil
	}
	if raw := strings.TrimSpace(norm.RawSingBoxJson); raw != "" {
		var parsed any
		if err := json.Unmarshal([]byte(raw), &parsed); err == nil {
			if canonical, err := json.Marshal(parsed); err == nil {
				norm.RawSingBoxJson = string(canonical)
			} else {
				norm.RawSingBoxJson = raw
			}
		} else {
			norm.RawSingBoxJson = raw
		}
	}
	raw, _ := json.Marshal(norm)
	return string(raw)
}

func dedupCandidateBetter(a, b model.ProxyProfile, selectedID int64) bool {
	aSel := a.ID == selectedID
	bSel := b.ID == selectedID
	if aSel != bSel {
		return aSel
	}
	aPos := a.LatencyMs > 0
	bPos := b.LatencyMs > 0
	if aPos != bPos {
		return aPos
	}
	if aPos && bPos && a.LatencyMs != b.LatencyMs {
		return a.LatencyMs < b.LatencyMs
	}
	aTimedOut := a.LatencyMs == 0
	bTimedOut := b.LatencyMs == 0
	if aTimedOut != bTimedOut {
		return !aTimedOut
	}
	if a.OrderIndex != b.OrderIndex {
		return a.OrderIndex < b.OrderIndex
	}
	return a.ID < b.ID
}

func remapNodeRefString(raw string, remapped map[int64]int64) (string, bool) {
	trimmed := strings.TrimSpace(raw)
	prefix := ""
	switch {
	case strings.HasPrefix(trimmed, "node:"):
		prefix = "node:"
	case strings.HasPrefix(trimmed, "node_"):
		prefix = "node_"
	default:
		return raw, false
	}
	id, err := strconv.ParseInt(strings.TrimPrefix(trimmed, prefix), 10, 64)
	if err != nil {
		return raw, false
	}
	nextID, ok := remapped[id]
	if !ok || nextID == id {
		return raw, false
	}
	return fmt.Sprintf("node:%d", nextID), true
}

func evaluateDynamicFilterSignatures(
	profiles []model.ProxyProfile,
	policyGroups []model.PolicyGroup,
	overrideJSON string,
) map[int64]string {
	pgInputs := make([]topology.PolicyGroupInput, 0, len(policyGroups))
	for _, pg := range policyGroups {
		pgInputs = append(pgInputs, topology.PolicyGroupInput{
			Tag:             pg.Tag,
			Type:            pg.Type,
			MemberRefs:      append([]string(nil), pg.MemberRefs...),
			SourceGroupIds:  append([]int64(nil), pg.SourceGroupIds...),
			IncludeAllNodes: pg.IncludeAllNodes,
			IncludeRegex:    pg.IncludeRegex,
			ExcludeRegex:    pg.ExcludeRegex,
			OriginGroupID:   pg.OriginGroupId,
		})
	}
	if strings.TrimSpace(overrideJSON) != "" {
		var ov override.Config
		if json.Unmarshal([]byte(overrideJSON), &ov) == nil && ov.Enabled {
			pgInputs = override.ApplyToPolicyGroups(pgInputs, ov)
		}
	}
	profInputs := make([]topology.DynamicFilterProfileInput, 0, len(profiles))
	for _, p := range profiles {
		profInputs = append(profInputs, topology.DynamicFilterProfileInput{
			ID:         p.ID,
			GroupID:    p.GroupID,
			Name:       p.Name,
			SourceName: p.Config.SourceName,
		})
	}
	return topology.EvaluateDynamicFilterSignatures(topology.DynamicFilterSignatureRequest{
		Profiles:     profInputs,
		PolicyGroups: pgInputs,
	}).Signatures
}

// DeduplicateProfiles removes profiles with identical effective connection configuration
// within groupID (or within each group independently when groupID <= 0), preserving the
// best representative (active selection > fastest positive latency > untested > earliest),
// keeping candidates whose names evaluate differently under regex-filtered dynamic policy
// groups, and remapping references in settings, overrideJson.appendNodeGroups, policy groups,
// routing rules, and chained nodes.
func (s *Store) DeduplicateProfiles(groupID int64) (int, map[int64]int64, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	protectedIDs := override.UnparseableOverrideProtectedNodeIDs(s.data.Settings.OverrideJson)
	dynSigs := evaluateDynamicFilterSignatures(s.data.Profiles, s.data.PolicyGroups, s.data.Settings.OverrideJson)

	type bucketKey struct {
		groupID int64
		fp      string
		dynSig  string
	}
	buckets := make(map[bucketKey][]int)
	for i, p := range s.data.Profiles {
		if groupID > 0 && p.GroupID != groupID {
			continue
		}
		if protectedIDs[p.ID] {
			continue
		}
		k := bucketKey{
			groupID: p.GroupID,
			fp:      ProfileConfigFingerprint(p.Config),
			dynSig:  dynSigs[p.ID],
		}
		buckets[k] = append(buckets[k], i)
	}

	selectedID := s.data.Settings.SelectedProfileId
	remapped := make(map[int64]int64)
	removedSet := make(map[int64]bool)

	for _, indices := range buckets {
		if len(indices) <= 1 {
			continue
		}
		bestIdx := indices[0]
		for _, idx := range indices[1:] {
			if dedupCandidateBetter(s.data.Profiles[idx], s.data.Profiles[bestIdx], selectedID) {
				bestIdx = idx
			}
		}
		keepID := s.data.Profiles[bestIdx].ID
		for _, idx := range indices {
			if idx == bestIdx {
				continue
			}
			dup := s.data.Profiles[idx]
			remapped[dup.ID] = keepID
			removedSet[dup.ID] = true
			s.data.Profiles[bestIdx].TxBytes += dup.TxBytes
			s.data.Profiles[bestIdx].RxBytes += dup.RxBytes
		}
	}

	if len(removedSet) == 0 {
		return 0, nil, false, nil
	}

	kept := make([]model.ProxyProfile, 0, len(s.data.Profiles)-len(removedSet))
	for _, p := range s.data.Profiles {
		if removedSet[p.ID] {
			continue
		}
		kept = append(kept, p)
	}
	s.data.Profiles = kept

	changedRuntime := false
	if nextID, ok := remapped[s.data.Settings.SelectedProfileId]; ok {
		s.data.Settings.SelectedProfileId = nextID
		changedRuntime = true
	}
	for gid, pid := range s.data.Settings.LastProfileByGroup {
		if nextID, ok := remapped[pid]; ok {
			s.data.Settings.LastProfileByGroup[gid] = nextID
		}
	}
	for i := range s.data.PolicyGroups {
		pg := &s.data.PolicyGroups[i]
		if nextSel, changed := remapNodeRefString(pg.Selected, remapped); changed {
			pg.Selected = nextSel
			changedRuntime = true
		}
		if len(pg.MemberRefs) > 0 {
			seen := make(map[string]bool, len(pg.MemberRefs))
			nextRefs := make([]string, 0, len(pg.MemberRefs))
			refsChanged := false
			for _, ref := range pg.MemberRefs {
				if nextRef, changed := remapNodeRefString(ref, remapped); changed {
					ref = nextRef
					refsChanged = true
				}
				if !seen[ref] {
					seen[ref] = true
					nextRefs = append(nextRefs, ref)
				} else {
					refsChanged = true
				}
			}
			if refsChanged {
				pg.MemberRefs = nextRefs
				changedRuntime = true
			}
		}
	}
	for i := range s.data.Groups {
		if final, changed := remapNodeRefString(s.data.Groups[i].FinalOutbound, remapped); changed {
			s.data.Groups[i].FinalOutbound = final
			changedRuntime = true
		}
	}
	for i := range s.data.Rules {
		if nextOb, changed := remapNodeRefString(s.data.Rules[i].Outbound, remapped); changed {
			s.data.Rules[i].Outbound = nextOb
			changedRuntime = true
		}
	}
	for i := range s.data.Profiles {
		p := &s.data.Profiles[i]
		if nextDetour, changed := remapNodeRefString(p.Config.DetourRef, remapped); changed {
			p.Config.DetourRef = nextDetour
			changedRuntime = true
		}
		if len(p.Config.ChainHops) > 0 {
			for j, hop := range p.Config.ChainHops {
				if nextHop, changed := remapNodeRefString(hop, remapped); changed {
					p.Config.ChainHops[j] = nextHop
					changedRuntime = true
				}
			}
		}
	}

	if nextOverride, ovChanged := override.RemapAppendNodeGroupRefs(s.data.Settings.OverrideJson, remapped); ovChanged {
		s.data.Settings.OverrideJson = nextOverride
		changedRuntime = true
	}

	if !s.profileExistsLocked(s.data.Settings.SelectedProfileId) {
		s.data.Settings.SelectedProfileId = s.firstProfileIDLocked()
		changedRuntime = true
	}
	s.syncSelectedGroupToProfileLocked()
	if err := s.commitLocked(prev); err != nil {
		return 0, nil, false, err
	}
	return len(removedSet), remapped, changedRuntime, nil
}

func isLikelyInfoNode(p model.ProxyProfile) bool {
	host := strings.Trim(strings.ToLower(strings.TrimSpace(p.Config.Server)), "[]")
	switch host {
	case "127.0.0.1", "0.0.0.0", "::1", "localhost", "example.com":
		return true
	}
	lower := strings.ToLower(strings.TrimSpace(p.Name))
	for _, kw := range []string{
		"剩余流量", "过期时间", "套餐到期", "到期时间", "距离下次重置", "重置流量",
		"官网", "网址", "最新地址", "备用地址", "防失联", "客服", "续费", "公告", "群组",
		"traffic", "expire", "remaining", "reset day", "official",
	} {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	return false
}

// PickDefaultProfile mirrors Android HacBoxRepository.pickDefaultProfile 1:1:
// 1. Remembered last-selected node in this group (if still present)
// 2. Fastest tested healthy (non-info) node (latencyMs > 0)
// 3. First non-info, non-timed-out (latencyMs != 0) node
// 4. First non-info node, falling back to profiles[0]
func PickDefaultProfile(profiles []model.ProxyProfile, preferredID int64) (model.ProxyProfile, bool) {
	if len(profiles) == 0 {
		return model.ProxyProfile{}, false
	}
	if preferredID > 0 {
		for _, p := range profiles {
			if p.ID == preferredID {
				return p, true
			}
		}
	}
	// Keep incompatible rows available for inspection without automatically
	// selecting one on first import. An explicit remembered choice wins above.
	shells := ShadowTLSTransports(profiles)
	selectable := make([]model.ProxyProfile, 0, len(profiles))
	for _, p := range profiles {
		if !shells[p.ID] && topology.CompatibilityError(p.Config.TopologyConfig()) == nil {
			selectable = append(selectable, p)
		}
	}
	if len(selectable) > 0 {
		profiles = selectable
	}
	realNodes := make([]model.ProxyProfile, 0, len(profiles))
	for _, p := range profiles {
		if !isLikelyInfoNode(p) {
			realNodes = append(realNodes, p)
		}
	}
	if len(realNodes) == 0 {
		realNodes = profiles
	}

	var fastest *model.ProxyProfile
	for i := range realNodes {
		p := &realNodes[i]
		if p.LatencyMs > 0 && (fastest == nil || p.LatencyMs < fastest.LatencyMs) {
			fastest = p
		}
	}
	if fastest != nil {
		return *fastest, true
	}
	for _, p := range realNodes {
		if p.LatencyMs != 0 {
			return p, true
		}
	}
	return realNodes[0], true
}

func (s *Store) syncSelectedGroupToProfileLocked() {
	if smart := &s.data.Settings.SmartMode; smart.Active {
		eligible, err := smart.EffectiveForGroup(smart.ActiveGroupID).CandidateFilter()
		var fallback int64
		for _, p := range s.data.Profiles {
			if p.GroupID != smart.ActiveGroupID || err != nil || !eligible(p.Name, string(p.Protocol)) {
				continue
			}
			if fallback == 0 || p.ID == s.data.Settings.SelectedProfileId {
				fallback = p.ID
			}
		}
		if fallback > 0 {
			s.data.Settings.SelectedProfileId = fallback
		} else {
			smart.Active, smart.ActiveGroupID = false, 0
		}
	}
	if s.data.Settings.SelectedProfileId > 0 {
		for _, p := range s.data.Profiles {
			if p.ID == s.data.Settings.SelectedProfileId {
				s.data.Settings.SelectedGroupId = p.GroupID
				if s.data.Settings.LastProfileByGroup == nil {
					s.data.Settings.LastProfileByGroup = map[int64]int64{}
				}
				s.data.Settings.LastProfileByGroup[p.GroupID] = p.ID
				return
			}
		}
	}
	if len(s.data.Groups) > 0 {
		found := false
		for _, g := range s.data.Groups {
			if g.ID == s.data.Settings.SelectedGroupId {
				found = true
				break
			}
		}
		if !found {
			s.data.Settings.SelectedGroupId = s.data.Groups[0].ID
		}
	} else {
		s.data.Settings.SelectedGroupId = 0
	}
}

// ActivateGroup mirrors Android CoreController.activateGroup 1:1.
func (s *Store) ActivateGroup(groupID int64) (chosen model.ProxyProfile, outboundChanged bool, found bool, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	inGroup := make([]model.ProxyProfile, 0)
	for _, p := range s.data.Profiles {
		if p.GroupID == groupID {
			inGroup = append(inGroup, p)
		}
	}
	if len(inGroup) == 0 {
		return model.ProxyProfile{}, false, false, nil
	}
	var preferred int64
	if s.data.Settings.LastProfileByGroup != nil {
		preferred = s.data.Settings.LastProfileByGroup[groupID]
	}
	chosen, ok := PickDefaultProfile(inGroup, preferred)
	if !ok {
		return model.ProxyProfile{}, false, false, nil
	}
	prev := clonePersistedData(s.data)
	outboundChanged = s.data.Settings.SmartMode.Active || s.data.Settings.SelectedProfileId != chosen.ID || s.data.Settings.SelectedGroupId != groupID
	s.data.Settings.SmartMode.Active = false
	s.data.Settings.SmartMode.ActiveGroupID = 0
	s.data.Settings.SelectedProfileId = chosen.ID
	s.data.Settings.SelectedGroupId = groupID
	if s.data.Settings.LastProfileByGroup == nil {
		s.data.Settings.LastProfileByGroup = map[int64]int64{}
	}
	s.data.Settings.LastProfileByGroup[groupID] = chosen.ID
	if err = s.commitLocked(prev); err != nil {
		return chosen, false, true, err
	}
	return chosen, outboundChanged, true, nil
}

func (s *Store) AddProfileTraffic(id int64, txDelta, rxDelta int64) error {
	if id <= 0 || (txDelta <= 0 && rxDelta <= 0) {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.data.Profiles {
		if s.data.Profiles[i].ID == id {
			oldTx := s.data.Profiles[i].TxBytes
			oldRx := s.data.Profiles[i].RxBytes
			s.data.Profiles[i].TxBytes += txDelta
			s.data.Profiles[i].RxBytes += rxDelta
			if err := s.saveLocked(); err != nil {
				s.data.Profiles[i].TxBytes = oldTx
				s.data.Profiles[i].RxBytes = oldRx
				return err
			}
			return nil
		}
	}
	return nil
}

func (s *Store) SnapshotProfileTraffic() map[int64][2]int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	snap := make(map[int64][2]int64, len(s.data.Profiles))
	for _, p := range s.data.Profiles {
		if p.TxBytes != 0 || p.RxBytes != 0 {
			snap[p.ID] = [2]int64{p.TxBytes, p.RxBytes}
		}
	}
	return snap
}

func (s *Store) RestoreProfileTraffic(snap map[int64][2]int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	for i := range s.data.Profiles {
		pair := snap[s.data.Profiles[i].ID]
		s.data.Profiles[i].TxBytes = pair[0]
		s.data.Profiles[i].RxBytes = pair[1]
	}
	return s.commitLocked(prev)
}

func (s *Store) ResetAllProfileTraffic() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	changed := false
	for i := range s.data.Profiles {
		if s.data.Profiles[i].TxBytes != 0 || s.data.Profiles[i].RxBytes != 0 {
			s.data.Profiles[i].TxBytes = 0
			s.data.Profiles[i].RxBytes = 0
			changed = true
		}
	}
	if !changed {
		return nil
	}
	return s.commitLocked(prev)
}

func (s *Store) Rules() []model.RoutingRule {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.rulesLocked()
}

func (s *Store) rulesLocked() []model.RoutingRule {
	out := append([]model.RoutingRule(nil), s.data.Rules...)
	sort.Slice(out, func(i, j int) bool {
		if out[i].OrderIndex != out[j].OrderIndex {
			return out[i].OrderIndex < out[j].OrderIndex
		}
		return out[i].ID < out[j].ID
	})
	return out
}

// SwapRuleOrder swaps positions in the current scope, not the contents of
// possibly stale UI rows. Normalize ties in one transaction.
func (s *Store) SwapRuleOrder(a, b int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	var first *model.RoutingRule
	for i := range s.data.Rules {
		if s.data.Rules[i].ID == a {
			first = &s.data.Rules[i]
			break
		}
	}
	if first == nil || a == b {
		return errors.New("invalid rule pair")
	}
	var rows []*model.RoutingRule
	for i := range s.data.Rules {
		r := &s.data.Rules[i]
		if r.OriginGroupId == first.OriginGroupId && (r.OriginGroupId > 0 || effectiveRuleProfileID(*r) == effectiveRuleProfileID(*first)) {
			rows = append(rows, r)
		}
	}
	sort.Slice(rows, func(i, j int) bool {
		if rows[i].OrderIndex == rows[j].OrderIndex {
			return rows[i].ID < rows[j].ID
		}
		return rows[i].OrderIndex < rows[j].OrderIndex
	})
	ia, ib := -1, -1
	for i, r := range rows {
		if r.ID == a {
			ia = i
		}
		if r.ID == b {
			ib = i
		}
	}
	if ia < 0 || ib < 0 {
		return errors.New("rule not found in same scope")
	}
	prev := clonePersistedData(s.data)
	rows[ia].OrderIndex, rows[ib].OrderIndex = rows[ib].OrderIndex, rows[ia].OrderIndex
	rows[ia], rows[ib] = rows[ib], rows[ia]
	// Preserve existing indices whenever swapping the weights is sufficient.
	for i := 1; i < len(rows); i++ {
		left, right := rows[i-1], rows[i]
		if left.OrderIndex == right.OrderIndex && left.ID > right.ID {
			for pos, r := range rows {
				r.OrderIndex = pos
			}
			break
		}
	}
	return s.commitLocked(prev)
}

func (s *Store) SaveRule(r model.RoutingRule) (model.RoutingRule, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	r.Outbound = topology.CanonicalRuleTarget(r.Outbound)
	prev := clonePersistedData(s.data)
	if r.OriginGroupId == 0 && strings.TrimSpace(r.ProfileID) == "" {
		r.ProfileID = model.DefaultRoutingProfileID
	}
	if r.OriginGroupId > 0 && r.ID <= 0 {
		r.UserManaged = true
	}
	if r.ID <= 0 {
		r.ID = s.data.NextRuleID
		s.data.NextRuleID++
		if r.OrderIndex <= 0 && len(s.data.Rules) > 0 {
			// Insert new custom rules at the top so user overrides take precedence over built-in presets.
			r.OrderIndex = 0
			for i := range s.data.Rules {
				sameScope := s.data.Rules[i].OriginGroupId == r.OriginGroupId &&
					(r.OriginGroupId > 0 || effectiveRuleProfileID(s.data.Rules[i]) == effectiveRuleProfileID(r))
				if sameScope {
					r.OrderIndex = min(r.OrderIndex, s.data.Rules[i].OrderIndex)
					s.data.Rules[i].OrderIndex++
				}
			}
		}
		s.data.Rules = append(s.data.Rules, r)
	} else {
		found := false
		for i := range s.data.Rules {
			if s.data.Rules[i].ID == r.ID {
				r.UserManaged = s.data.Rules[i].UserManaged
				s.data.Rules[i] = r
				found = true
				break
			}
		}
		if !found {
			return model.RoutingRule{}, errors.New("rule not found")
		}
	}
	if err := s.commitLocked(prev); err != nil {
		return model.RoutingRule{}, err
	}
	return r, nil
}

func (s *Store) DeleteRule(id int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	next := make([]model.RoutingRule, 0, len(s.data.Rules))
	for _, r := range s.data.Rules {
		if r.ID != id {
			next = append(next, r)
		}
	}
	s.data.Rules = next
	s.data.RulesInitialized = true
	return s.commitLocked(prev)
}

func effectiveRuleProfileID(r model.RoutingRule) string {
	if p := strings.TrimSpace(r.ProfileID); p != "" {
		return p
	}
	return model.DefaultRoutingProfileID
}

// RoutingStateBackup captures only routing-scoped fields (rules, routing profiles,
// activeRoutingProfileId, and per-group routingProfileId bindings) so failed live-reload
// rollbacks never clobber concurrent latency, traffic, or sync metadata updates.
type RoutingStateBackup struct {
	Rules                  []model.RoutingRule
	RoutingProfiles        []model.RoutingProfile
	GroupRoutingProfileIDs map[int64]string
	ActiveRoutingProfileID string
	NextRuleID             int64
}

func (s *Store) BackupRoutingState() RoutingStateBackup {
	s.mu.RLock()
	defer s.mu.RUnlock()
	grpBindings := make(map[int64]string, len(s.data.Groups))
	for _, g := range s.data.Groups {
		grpBindings[g.ID] = g.RoutingProfileID
	}
	return RoutingStateBackup{
		Rules:                  append([]model.RoutingRule(nil), s.data.Rules...),
		RoutingProfiles:        append([]model.RoutingProfile(nil), s.data.RoutingProfiles...),
		GroupRoutingProfileIDs: grpBindings,
		ActiveRoutingProfileID: s.data.Settings.ActiveRoutingProfileID,
		NextRuleID:             s.data.NextRuleID,
	}
}

func (s *Store) RestoreRoutingState(bk RoutingStateBackup) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	s.data.Rules = append([]model.RoutingRule{}, bk.Rules...)
	s.data.RulesInitialized = true
	s.data.RoutingProfiles = append([]model.RoutingProfile(nil), bk.RoutingProfiles...)
	s.data.Settings.ActiveRoutingProfileID = bk.ActiveRoutingProfileID
	s.data.NextRuleID = bk.NextRuleID
	for i := range s.data.Groups {
		if bound, ok := bk.GroupRoutingProfileIDs[s.data.Groups[i].ID]; ok {
			s.data.Groups[i].RoutingProfileID = bound
		}
	}
	return s.commitLocked(prev)
}

type FullStateBackup struct {
	data persistedData
}

func (s *Store) BackupFullState() FullStateBackup {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return FullStateBackup{data: clonePersistedData(s.data)}
}

func (s *Store) RestoreFullState(bk FullStateBackup) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	s.data = clonePersistedData(bk.data)
	return s.commitLocked(prev)
}

func (s *Store) ResetDefaultRules(profileID ...string) ([]model.RoutingRule, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	targetProfile := model.DefaultRoutingProfileID
	if len(profileID) > 0 {
		trimmed := strings.TrimSpace(profileID[0])
		if trimmed == "" {
			return nil, fmt.Errorf("routing profile id is required")
		}
		targetProfile = trimmed
	}
	profileExists := targetProfile == model.DefaultRoutingProfileID
	if !profileExists {
		for _, p := range s.data.RoutingProfiles {
			if p.ID == targetProfile {
				profileExists = true
				break
			}
		}
	}
	if !profileExists {
		return nil, fmt.Errorf("routing profile %q not found", targetProfile)
	}
	rules := DefaultRoutingRules()
	for i := range rules {
		rules[i].ID = s.data.NextRuleID
		s.data.NextRuleID++
		rules[i].ProfileID = targetProfile
		rules[i].OriginGroupId = 0
	}
	// Preserve FULL_CONFIG subscription-owned rules (OriginGroupId > 0) and rules belonging to other profiles.
	kept := make([]model.RoutingRule, 0, len(rules)+len(s.data.Rules))
	kept = append(kept, rules...)
	for _, r := range s.data.Rules {
		if r.OriginGroupId > 0 || effectiveRuleProfileID(r) != targetProfile {
			kept = append(kept, r)
		}
	}
	s.data.Rules = kept
	if err := s.commitLocked(prev); err != nil {
		return nil, err
	}
	return append([]model.RoutingRule(nil), kept...), nil
}

func (s *Store) RoutingProfiles() []model.RoutingProfile {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.routingProfilesLocked()
}

func (s *Store) routingProfilesLocked() []model.RoutingProfile {
	out := append([]model.RoutingProfile(nil), s.data.RoutingProfiles...)
	sort.Slice(out, func(i, j int) bool {
		if out[i].OrderIndex != out[j].OrderIndex {
			return out[i].OrderIndex < out[j].OrderIndex
		}
		return out[i].ID < out[j].ID
	})
	return out
}

func (s *Store) SaveRoutingProfile(p model.RoutingProfile, seedDefaultRulesIfNew bool) (model.RoutingProfile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	p.ID = strings.TrimSpace(p.ID)
	p.Name = strings.TrimSpace(p.Name)
	if strings.EqualFold(p.DefaultOutbound, "direct") {
		p.DefaultOutbound = "direct"
	} else {
		p.DefaultOutbound = "proxy"
	}
	isNew := p.ID == ""
	if isNew {
		base := fmt.Sprintf("rp_%x", model.NowMs())
		candidate := base
		for suffix := 1; ; suffix++ {
			conflict := false
			for _, existing := range s.data.RoutingProfiles {
				if existing.ID == candidate {
					conflict = true
					break
				}
			}
			if !conflict {
				break
			}
			candidate = fmt.Sprintf("%s_%d", base, suffix)
		}
		p.ID = candidate
		p.OrderIndex = len(s.data.RoutingProfiles)
		if p.Name == "" {
			p.Name = p.ID
		}
		s.data.RoutingProfiles = append(s.data.RoutingProfiles, p)
		if seedDefaultRulesIfNew {
			rules := DefaultRoutingRules()
			for i := range rules {
				rules[i].ID = s.data.NextRuleID
				s.data.NextRuleID++
				rules[i].ProfileID = p.ID
				rules[i].OriginGroupId = 0
			}
			s.data.Rules = append(s.data.Rules, rules...)
		}
	} else {
		if p.Name == "" {
			if p.ID == model.DefaultRoutingProfileID {
				p.Name = "Default"
			} else {
				p.Name = p.ID
			}
		}
		found := false
		for i := range s.data.RoutingProfiles {
			if s.data.RoutingProfiles[i].ID == p.ID {
				p.OrderIndex = s.data.RoutingProfiles[i].OrderIndex
				s.data.RoutingProfiles[i] = p
				found = true
				break
			}
		}
		if !found {
			p.OrderIndex = len(s.data.RoutingProfiles)
			s.data.RoutingProfiles = append(s.data.RoutingProfiles, p)
		}
	}
	if err := s.commitLocked(prev); err != nil {
		return model.RoutingProfile{}, err
	}
	return p, nil
}

func (s *Store) DuplicateRoutingProfile(sourceID, newName string) (model.RoutingProfile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	srcID := strings.TrimSpace(sourceID)
	if srcID == "" {
		srcID = model.DefaultRoutingProfileID
	}
	src := model.RoutingProfile{ID: model.DefaultRoutingProfileID, Name: "Default", DefaultOutbound: "proxy"}
	for _, rp := range s.data.RoutingProfiles {
		if rp.ID == srcID {
			src = rp
			break
		}
	}
	base := fmt.Sprintf("rp_%x", model.NowMs())
	candidate := base
	for suffix := 1; ; suffix++ {
		conflict := false
		for _, existing := range s.data.RoutingProfiles {
			if existing.ID == candidate {
				conflict = true
				break
			}
		}
		if !conflict {
			break
		}
		candidate = fmt.Sprintf("%s_%d", base, suffix)
	}
	name := strings.TrimSpace(newName)
	if name == "" {
		name = src.Name + " Copy"
	}
	created := model.RoutingProfile{
		ID:              candidate,
		Name:            name,
		DefaultOutbound: src.DefaultOutbound,
		OrderIndex:      len(s.data.RoutingProfiles),
	}
	s.data.RoutingProfiles = append(s.data.RoutingProfiles, created)
	for _, r := range s.data.Rules {
		if r.OriginGroupId == 0 && effectiveRuleProfileID(r) == src.ID {
			cp := r
			cp.ID = s.data.NextRuleID
			s.data.NextRuleID++
			cp.ProfileID = created.ID
			s.data.Rules = append(s.data.Rules, cp)
		}
	}
	if err := s.commitLocked(prev); err != nil {
		return model.RoutingProfile{}, err
	}
	return created, nil
}

func (s *Store) DeleteRoutingProfile(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	target := strings.TrimSpace(id)
	if target == "" || target == model.DefaultRoutingProfileID {
		return errors.New("cannot delete built-in default routing profile")
	}
	prev := clonePersistedData(s.data)
	nextRPs := make([]model.RoutingProfile, 0, len(s.data.RoutingProfiles))
	for _, rp := range s.data.RoutingProfiles {
		if rp.ID != target {
			nextRPs = append(nextRPs, rp)
		}
	}
	s.data.RoutingProfiles = nextRPs
	nextRules := make([]model.RoutingRule, 0, len(s.data.Rules))
	for _, r := range s.data.Rules {
		if r.OriginGroupId > 0 || effectiveRuleProfileID(r) != target {
			nextRules = append(nextRules, r)
		}
	}
	s.data.Rules = nextRules
	for i := range s.data.Groups {
		if s.data.Groups[i].RoutingProfileID == target {
			s.data.Groups[i].RoutingProfileID = ""
		}
	}
	if s.data.Settings.ActiveRoutingProfileID == target {
		s.data.Settings.ActiveRoutingProfileID = model.DefaultRoutingProfileID
	}
	return s.commitLocked(prev)
}

func (s *Store) CustomRuleSets() []model.RuleSetEntry {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return append([]model.RuleSetEntry(nil), s.data.CustomRuleSets...)
}

func (s *Store) SaveCustomRuleSet(entry model.RuleSetEntry) (model.RuleSetEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	entry.Tag = strings.ToLower(strings.TrimSpace(entry.Tag))
	if entry.Tag == "" {
		return model.RuleSetEntry{}, errors.New("rule-set tag is required")
	}
	replaced := false
	for i := range s.data.CustomRuleSets {
		if strings.EqualFold(s.data.CustomRuleSets[i].Tag, entry.Tag) {
			s.data.CustomRuleSets[i] = entry
			replaced = true
			break
		}
	}
	if !replaced {
		s.data.CustomRuleSets = append(s.data.CustomRuleSets, entry)
	}
	if err := s.commitLocked(prev); err != nil {
		return model.RuleSetEntry{}, err
	}
	return entry, nil
}

func (s *Store) DeleteCustomRuleSet(tag string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	target := strings.ToLower(strings.TrimSpace(tag))
	next := make([]model.RuleSetEntry, 0, len(s.data.CustomRuleSets))
	for _, rs := range s.data.CustomRuleSets {
		if !strings.EqualFold(rs.Tag, target) {
			next = append(next, rs)
		}
	}
	s.data.CustomRuleSets = next
	return s.commitLocked(prev)
}

func (s *Store) ExportBackupJSON() (string, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	backup := s.data
	backup.Settings.WebdavPassword = ""
	backup.Settings.SyncEncryptionPassword = ""
	backup.Settings.AgentControl = model.DefaultAgentControl()
	backup.Settings.ExternalController = controller.Defaults()
	// Tailscale settings (especially local authKey, exitNode, and login state) are device-local.
	backup.Settings.Tailscale = model.TailscaleConfig{}
	raw, err := json.MarshalIndent(backup, "", "  ")
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func (s *Store) ImportBackupJSON(raw string) error {
	d := persistedData{
		Settings: model.AppSettings{
			AutoCheckUpdate: true,
			SmartMode:       topology.DefaultSmartConfig(),
		},
	}
	if err := json.Unmarshal([]byte(raw), &d); err != nil {
		return err
	}
	if d.Version <= 0 {
		d.Version = 1
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	if d.Settings.WebdavPassword == "" {
		d.Settings.WebdavPassword = prev.Settings.WebdavPassword
		// Never pair a local credential with a different backup server.
		if prev.Settings.WebdavPassword != "" {
			d.Settings.WebdavUrl = prev.Settings.WebdavUrl
			d.Settings.WebdavUsername = prev.Settings.WebdavUsername
		}
	}
	if d.Settings.SyncEncryptionPassword == "" {
		d.Settings.SyncEncryptionPassword = prev.Settings.SyncEncryptionPassword
	}
	d.Settings.AgentControl = prev.Settings.AgentControl
	d.Settings.ExternalController = prev.Settings.ExternalController
	// Always preserve the local device's Tailscale configuration across backup imports.
	d.Settings.Tailscale = prev.Settings.Tailscale
	var rawTop map[string]json.RawMessage
	if json.Unmarshal([]byte(raw), &rawTop) == nil {
		if _, hasRulesKey := rawTop["rules"]; hasRulesKey {
			d.RulesInitialized = true
		}
	}
	if d.Rules != nil {
		d.RulesInitialized = true
	}
	s.data = d
	s.normalizeLocked()
	return s.commitLocked(prev)
}

func (s *Store) LastSyncTxID() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.data.LastSyncTxID
}

// ReplaceSyncedState atomically applies a Cloud Sync restore across settings, subscriptions,
// rules, routing profiles, policy groups, and custom rule-sets.
func (s *Store) ReplaceSyncedState(
	settings model.AppSettings,
	groups []model.ProxyGroup,
	profiles []model.ProxyProfile,
	rules []model.RoutingRule,
	policyGroups []model.PolicyGroup,
	routingProfiles []model.RoutingProfile,
	customRuleSets []model.RuleSetEntry,
) error {
	return s.ReplaceSyncedStateWithTx(settings, groups, profiles, rules, policyGroups, routingProfiles, customRuleSets, "")
}

// ReplaceSyncedStateWithTx persists a Cloud Sync restore together with the authoritative `txID`
// inside the same atomic state file write so crash recovery can verify commit completion (P1-11).
func (s *Store) ReplaceSyncedStateWithTx(
	settings model.AppSettings,
	groups []model.ProxyGroup,
	profiles []model.ProxyProfile,
	rules []model.RoutingRule,
	policyGroups []model.PolicyGroup,
	routingProfiles []model.RoutingProfile,
	customRuleSets []model.RuleSetEntry,
	txID string,
) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	settings.AgentControl = prev.Settings.AgentControl
	s.data.Settings = settings
	s.data.Groups = append([]model.ProxyGroup(nil), groups...)
	s.data.Profiles = cloneProxyProfiles(profiles)
	s.data.Rules = append([]model.RoutingRule{}, rules...)
	s.data.RulesInitialized = true
	if strings.TrimSpace(txID) != "" {
		s.data.LastSyncTxID = strings.TrimSpace(txID)
	}
	if policyGroups != nil {
		s.data.PolicyGroups = append([]model.PolicyGroup(nil), policyGroups...)
	}
	if len(routingProfiles) > 0 {
		s.data.RoutingProfiles = append([]model.RoutingProfile(nil), routingProfiles...)
	}
	if customRuleSets != nil {
		s.data.CustomRuleSets = append([]model.RuleSetEntry(nil), customRuleSets...)
	}
	s.normalizeLocked()
	// After partial or cross-device Cloud Sync restores, repair any dangling SelectedProfileId
	// or LastProfileByGroup entry that no longer exists in the restored profile list.
	if len(s.data.Profiles) == 0 {
		if s.data.Settings.SelectedProfileId > 0 {
			s.data.Settings.SelectedProfileId = 0
		}
		s.data.Settings.LastProfileByGroup = nil
	} else {
		profileGroup := make(map[int64]int64, len(s.data.Profiles))
		for _, p := range s.data.Profiles {
			profileGroup[p.ID] = p.GroupID
		}
		if s.data.Settings.SelectedProfileId > 0 {
			if _, ok := profileGroup[s.data.Settings.SelectedProfileId]; !ok {
				var fallbackID int64
				for _, p := range s.data.Profiles {
					if p.GroupID == s.data.Settings.SelectedGroupId {
						fallbackID = p.ID
						break
					}
				}
				if fallbackID == 0 {
					fallbackID = s.data.Profiles[0].ID
				}
				s.data.Settings.SelectedProfileId = fallbackID
			}
		}
		for gid, pid := range s.data.Settings.LastProfileByGroup {
			if pGid, ok := profileGroup[pid]; !ok || (gid > 0 && pGid != gid) {
				delete(s.data.Settings.LastProfileByGroup, gid)
			}
		}
	}
	return s.commitLocked(prev)
}

// ReplaceSyncedDataWithRoutingProfiles atomically replaces groups, profiles, rules, policy groups, and merged settings from Cloud Sync.
func (s *Store) ReplaceSyncedDataWithRoutingProfiles(
	settings model.AppSettings,
	groups []model.ProxyGroup,
	profiles []model.ProxyProfile,
	rules []model.RoutingRule,
	policyGroups []model.PolicyGroup,
	routingProfiles []model.RoutingProfile,
) error {
	return s.ReplaceSyncedState(settings, groups, profiles, rules, policyGroups, routingProfiles, nil)
}

func (s *Store) ReplaceSyncedData(
	settings model.AppSettings,
	groups []model.ProxyGroup,
	profiles []model.ProxyProfile,
	rules []model.RoutingRule,
	policyGroups ...[]model.PolicyGroup,
) error {
	var pgs []model.PolicyGroup
	if len(policyGroups) > 0 {
		pgs = policyGroups[0]
	}
	return s.ReplaceSyncedDataWithRoutingProfiles(settings, groups, profiles, rules, pgs, nil)
}

func (s *Store) PolicyGroups() []model.PolicyGroup {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]model.PolicyGroup, len(s.data.PolicyGroups))
	for i, g := range s.data.PolicyGroups {
		cp := g
		cp.MemberRefs = append([]string(nil), g.MemberRefs...)
		cp.SourceGroupIds = append([]int64(nil), g.SourceGroupIds...)
		out[i] = cp
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].OrderIndex != out[j].OrderIndex {
			return out[i].OrderIndex < out[j].OrderIndex
		}
		return out[i].ID < out[j].ID
	})
	return out
}

type PolicyRuleEdit struct {
	ID               int64  `json:"id"`
	ProfileID        string `json:"profileId"`
	ExpectedOutbound string `json:"expectedOutbound"`
	Bind             bool   `json:"bind"`
}

func (s *Store) SavePolicyGroup(g model.PolicyGroup) (model.PolicyGroup, error) {
	return s.SavePolicyGroupWithRules(g, nil)
}

// Compare against the original rule destinations before applying a group rename.
// No change is inferred from a missing ID: it may be a concurrent insertion.
func (s *Store) SavePolicyGroupWithRules(g model.PolicyGroup, edits []PolicyRuleEdit) (model.PolicyGroup, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	g.Tag = strings.TrimSpace(g.Tag)
	if g.Tag == "" {
		return model.PolicyGroup{}, errors.New("policy group name cannot be empty")
	}
	if inc := strings.TrimSpace(g.IncludeRegex); inc != "" {
		if _, err := topology.CompileFilterRegex(inc); err != nil {
			return model.PolicyGroup{}, fmt.Errorf("invalid include regex in group %q: %w", g.Tag, err)
		}
	}
	if exc := strings.TrimSpace(g.ExcludeRegex); exc != "" {
		if _, err := topology.CompileFilterRegex(exc); err != nil {
			return model.PolicyGroup{}, fmt.Errorf("invalid exclude regex in group %q: %w", g.Tag, err)
		}
	}
	switch strings.ToLower(strings.TrimSpace(g.Type)) {
	case "urltest", "fallback":
		g.Type = strings.ToLower(strings.TrimSpace(g.Type))
	default:
		g.Type = "selector"
	}
	if g.IntervalSec <= 0 {
		g.IntervalSec = 600
	}
	if g.ToleranceMs <= 0 {
		g.ToleranceMs = 50
	}
	if g.IdleTimeoutSec <= 0 {
		g.IdleTimeoutSec = 1800
	}
	g.MemberRefs = topology.CanonicalPolicyMembers(g.MemberRefs)
	if topology.ReservedPolicyTag(g.Tag) && !slices.ContainsFunc(s.data.PolicyGroups, func(old model.PolicyGroup) bool {
		return old.ID == g.ID && old.Tag == g.Tag
	}) {
		return model.PolicyGroup{}, errors.New("reserved policy group name")
	}
	if g.SourceGroupIds == nil {
		g.SourceGroupIds = []int64{}
	}
	for _, existing := range s.data.PolicyGroups {
		if existing.ID == g.ID && existing.OriginGroupId != g.OriginGroupId {
			return model.PolicyGroup{}, errors.New("cannot change policy group origin")
		}
		if existing.Tag == g.Tag && existing.OriginGroupId == g.OriginGroupId && existing.ID != g.ID {
			return model.PolicyGroup{}, errors.New("policy group with this name already exists")
		}
	}
	updates := make(map[int]string, len(edits))
	if len(edits) > 0 {
		oldTag := ""
		for _, old := range s.data.PolicyGroups {
			if old.ID == g.ID {
				oldTag = old.Tag
				break
			}
		}
		index := make(map[int64]int, len(s.data.Rules))
		for i, r := range s.data.Rules {
			index[r.ID] = i
		}
		for _, edit := range edits {
			i, ok := index[edit.ID]
			if !ok {
				return model.PolicyGroup{}, errors.New("bound rule no longer exists")
			}
			r := s.data.Rules[i]
			if _, dup := updates[i]; dup || r.OriginGroupId != g.OriginGroupId || r.Outbound != edit.ExpectedOutbound ||
				(r.OriginGroupId == 0 && effectiveRuleProfileID(r) != edit.ProfileID) {
				return model.PolicyGroup{}, errors.New("rule binding changed; reopen the policy editor")
			}
			if edit.Bind {
				updates[i] = "pg:" + g.Tag
			} else {
				if !topology.IsPolicyRef(r.Outbound, oldTag) {
					return model.PolicyGroup{}, errors.New("rule no longer belongs to this policy")
				}
				updates[i] = "proxy"
			}
		}
	}
	prev := clonePersistedData(s.data)
	if g.ID <= 0 {
		g.ID = s.data.NextPolicyGroupID
		s.data.NextPolicyGroupID++
		if g.OrderIndex == 0 && len(s.data.PolicyGroups) > 0 {
			g.OrderIndex = len(s.data.PolicyGroups)
		}
		s.data.PolicyGroups = append(s.data.PolicyGroups, g)
	} else {
		found := false
		for i := range s.data.PolicyGroups {
			if s.data.PolicyGroups[i].ID == g.ID {
				oldTag := s.data.PolicyGroups[i].Tag
				s.data.PolicyGroups[i] = g
				// Keep references aligned if renamed
				if oldTag != g.Tag {
					s.rewritePolicyGroupRefsLocked(g.OriginGroupId, oldTag, "pg:"+g.Tag)
				}
				found = true
				break
			}
		}
		if !found {
			return model.PolicyGroup{}, errors.New("policy group not found")
		}
	}
	for i, outbound := range updates {
		s.data.Rules[i].Outbound = outbound
	}
	if err := s.commitLocked(prev); err != nil {
		return model.PolicyGroup{}, err
	}
	return g, nil
}

func (s *Store) rewritePolicyGroupRefsLocked(origin int64, oldTag, newRef string) {
	rewrite := func(ref string) string {
		if topology.IsPolicyRef(ref, oldTag) {
			return newRef
		}
		return ref
	}
	// Use the same ownership as Profiles, including a pending full sync.
	owned := make(map[int64]bool)
	for i := range s.data.PolicyGroups {
		pg := &s.data.PolicyGroups[i]
		if pg.OriginGroupId != origin {
			continue
		}
		if newRef == "block" {
			auto := strings.EqualFold(pg.Type, "urltest") || strings.EqualFold(pg.Type, "fallback")
			if auto && topology.IsPolicyRef(pg.Selected, oldTag) {
				pg.Selected = ""
			} else {
				pg.Selected = rewrite(pg.Selected)
			}
			refs := pg.MemberRefs[:0]
			for _, ref := range pg.MemberRefs {
				if auto && topology.IsPolicyRef(ref, oldTag) {
					continue
				}
				ref = rewrite(ref)
				if ref != "block" || !slices.Contains(refs, ref) {
					refs = append(refs, ref)
				}
			}
			pg.MemberRefs = refs
			continue
		}
		pg.Selected = rewrite(pg.Selected)
		for j, ref := range pg.MemberRefs {
			pg.MemberRefs[j] = rewrite(ref)
		}
	}
	for i := range s.data.Rules {
		r := &s.data.Rules[i]
		if r.OriginGroupId == origin {
			r.Outbound = rewrite(r.Outbound)
		}
	}
	for i := range s.data.Groups {
		g := &s.data.Groups[i]
		owned[g.ID] = g.PendingSyncRouting || strings.EqualFold(g.ImportMode, "FULL_CONFIG")
		if g.ID == origin {
			g.FinalOutbound = rewrite(g.FinalOutbound)
		}
	}
	for i := range s.data.Profiles {
		p := &s.data.Profiles[i]
		if origin != 0 && p.GroupID != origin || origin == 0 && owned[p.GroupID] {
			continue
		}
		p.Config.DetourRef = rewrite(p.Config.DetourRef)
		for j, ref := range p.Config.ChainHops {
			p.Config.ChainHops[j] = rewrite(ref)
		}
	}
}

func (s *Store) DeletePolicyGroup(id int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	next := s.data.PolicyGroups[:0]
	for _, g := range s.data.PolicyGroups {
		if g.ID != id {
			next = append(next, g)
		} else {
			s.rewritePolicyGroupRefsLocked(g.OriginGroupId, g.Tag, "block")
		}
	}
	s.data.PolicyGroups = next
	if len(s.data.PolicyGroups) == 0 && !slices.ContainsFunc(s.data.Groups, func(g model.ProxyGroup) bool {
		return strings.EqualFold(g.ImportMode, "FULL_CONFIG") && g.FinalOutbound != ""
	}) {
		s.data.Settings.PolicyGroupsEnabled = false
	}
	return s.commitLocked(prev)
}

func (s *Store) ReorderPolicyGroups(ids []int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	pos := make(map[int64]int, len(ids))
	for i, id := range ids {
		pos[id] = i
	}
	for i := range s.data.PolicyGroups {
		if idx, ok := pos[s.data.PolicyGroups[i].ID]; ok {
			s.data.PolicyGroups[i].OrderIndex = idx
		}
	}
	return s.commitLocked(prev)
}

func (s *Store) UpdatePolicyGroupSelection(groupTag, targetRef string) error {
	return s.UpdatePolicyGroupSelectionForOrigin(groupTag, targetRef, -1)
}

func (s *Store) UpdatePolicyGroupSelectionForOrigin(groupTag, targetRef string, originGroupId int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.data.PolicyGroups {
		if s.data.PolicyGroups[i].Tag == groupTag && (originGroupId < 0 || s.data.PolicyGroups[i].OriginGroupId == originGroupId) {
			prev := clonePersistedData(s.data)
			s.data.PolicyGroups[i].Selected = targetRef
			return s.commitLocked(prev)
		}
	}
	return nil
}

// SelectProfileAndPolicySelection atomically persists the active node selection together with
// the primary selector's target member in a single disk write.
func (s *Store) SelectProfileAndPolicySelection(
	profileID, groupID int64,
	groupTag, targetRef string,
	originGroupID int64,
) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)
	s.data.Settings.SmartMode.Active = false
	s.data.Settings.SmartMode.ActiveGroupID = 0
	s.data.Settings.SelectedProfileId = profileID
	s.data.Settings.SelectedGroupId = groupID
	if s.data.Settings.LastProfileByGroup == nil {
		s.data.Settings.LastProfileByGroup = map[int64]int64{}
	}
	s.data.Settings.LastProfileByGroup[groupID] = profileID
	if groupTag != "" && targetRef != "" {
		for i := range s.data.PolicyGroups {
			if s.data.PolicyGroups[i].Tag == groupTag && (originGroupID < 0 || s.data.PolicyGroups[i].OriginGroupId == originGroupID) {
				s.data.PolicyGroups[i].Selected = targetRef
				break
			}
		}
	}
	return s.commitLocked(prev)
}

// ReplaceSubscriptionFullConfig atomically replaces ONLY the FULL_CONFIG policy groups & rules owned
// by groupID, preserving user's prior per-group selections across refreshes while leaving user groups/rules untouched.
func (s *Store) ReplaceSubscriptionFullConfig(
	groupID int64,
	policyGroups []model.PolicyGroup,
	rules []model.RoutingRule,
	hostsJson, finalOutbound string,
) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := clonePersistedData(s.data)

	prevSelected := make(map[string]string)
	keptPGs := make([]model.PolicyGroup, 0, len(s.data.PolicyGroups))
	for _, pg := range s.data.PolicyGroups {
		if pg.OriginGroupId == groupID {
			if pg.Selected != "" {
				prevSelected[pg.Tag] = pg.Selected
			}
			continue
		}
		keptPGs = append(keptPGs, pg)
	}
	for i, pg := range policyGroups {
		pg.ID = s.data.NextPolicyGroupID
		s.data.NextPolicyGroupID++
		pg.OriginGroupId = groupID
		pg.OrderIndex = i
		if pg.Selected == "" {
			if prev, ok := prevSelected[pg.Tag]; ok && isSelectionValidForPolicyGroup(prev, pg, groupID, s.data.Profiles) {
				pg.Selected = prev
			}
		}
		if pg.MemberRefs == nil {
			pg.MemberRefs = []string{}
		}
		if pg.SourceGroupIds == nil {
			pg.SourceGroupIds = []int64{}
		}
		keptPGs = append(keptPGs, pg)
	}
	s.data.PolicyGroups = keptPGs

	var oldScope, keptRules []model.RoutingRule
	for _, r := range s.data.Rules {
		if r.OriginGroupId == groupID {
			oldScope = append(oldScope, r)
		} else {
			keptRules = append(keptRules, r)
		}
	}
	for i := range rules {
		r := &rules[i]
		r.ID = s.data.NextRuleID
		s.data.NextRuleID++
		r.OriginGroupId = groupID
		r.ProfileID = ""
		r.UserManaged = false
	}
	s.data.Rules = append(keptRules, mergeSubscriptionRules(oldScope, rules)...)

	for i := range s.data.Groups {
		if s.data.Groups[i].ID == groupID {
			s.data.Groups[i].HostsJson = hostsJson
			s.data.Groups[i].FinalOutbound = strings.TrimSpace(finalOutbound)
			s.data.Groups[i].FinalOutbound = s.effectiveFinalLocked(s.data.Groups[i])
			break
		}
	}
	return s.commitLocked(prev)
}

// AllEffectivePolicyGroups returns global user groups (OriginGroupId == 0) plus owned policy groups
// for every FULL_CONFIG subscription, enabling cross-subscription detour resolution without collisions.
func (s *Store) AllEffectivePolicyGroups() []model.PolicyGroup {
	s.mu.RLock()
	defer s.mu.RUnlock()
	fullSubIDs := make(map[int64]bool, len(s.data.Groups))
	for _, g := range s.data.Groups {
		if strings.EqualFold(g.ImportMode, "FULL_CONFIG") {
			fullSubIDs[g.ID] = true
		}
	}
	out := make([]model.PolicyGroup, 0, len(s.data.PolicyGroups))
	for _, pg := range s.data.PolicyGroups {
		if pg.OriginGroupId == 0 || fullSubIDs[pg.OriginGroupId] {
			cp := pg
			cp.MemberRefs = append([]string(nil), pg.MemberRefs...)
			cp.SourceGroupIds = append([]int64(nil), pg.SourceGroupIds...)
			out = append(out, cp)
		}
	}
	return out
}

// Keep a local rule after its nearest surviving subscription predecessor.
// Match duplicate rules by occurrence, never by their transient IDs or labels.
// If all preceding anchors vanished, avoid promoting an exception to the top.
func mergeSubscriptionRules(old, incoming []model.RoutingRule) []model.RoutingRule {
	key := func(r model.RoutingRule) model.RoutingRule {
		r.ID = 0
		r.Name = ""
		r.OrderIndex = 0
		r.ProfileID = ""
		r.OriginGroupId = 0
		r.UserManaged = false
		r.Enabled = false
		return r
	}
	sort.SliceStable(old, func(i, j int) bool {
		if old[i].OrderIndex == old[j].OrderIndex {
			return old[i].ID < old[j].ID
		}
		return old[i].OrderIndex < old[j].OrderIndex
	})
	positions := make(map[model.RoutingRule][]int)
	for i, r := range incoming {
		k := key(r)
		positions[k] = append(positions[k], i+1)
	}
	slots := make([][]model.RoutingRule, len(incoming)+1)
	anchor := 0
	sawImported := false
	for _, r := range old {
		if r.UserManaged || strings.TrimSpace(r.ProfileID) == "__user__" {
			r.UserManaged = true
			pos := anchor
			if pos == 0 && sawImported {
				pos = len(incoming)
			}
			slots[pos] = append(slots[pos], r)
			continue
		}
		sawImported = true
		k := key(r)
		if indices := positions[k]; len(indices) > 0 {
			anchor = indices[0]
			positions[k] = indices[1:]
		}
	}
	out := append([]model.RoutingRule(nil), slots[0]...)
	for i, r := range incoming {
		out = append(out, r)
		out = append(out, slots[i+1]...)
	}
	for i := range out {
		out[i].OrderIndex = i
	}
	return out
}
func isSelectionValidForPolicyGroup(sel string, pg model.PolicyGroup, groupID int64, profiles []model.ProxyProfile) bool {
	s := strings.TrimSpace(sel)
	if s == "" {
		return false
	}
	if strings.HasPrefix(s, "node_") {
		if id, err := strconv.ParseInt(strings.TrimPrefix(s, "node_"), 10, 64); err == nil && id > 0 {
			s = fmt.Sprintf("node:%d", id)
		}
	}
	for _, rawRef := range pg.MemberRefs {
		ref := strings.TrimSpace(rawRef)
		if ref == "" {
			continue
		}
		if strings.EqualFold(s, ref) {
			return true
		}
		if strings.HasPrefix(ref, "pg:") && strings.TrimPrefix(ref, "pg:") == s {
			return true
		}
		if strings.HasPrefix(s, "pg:") && strings.TrimPrefix(s, "pg:") == ref {
			return true
		}
	}
	if !strings.HasPrefix(s, "node:") || (!pg.IncludeAllNodes && len(pg.SourceGroupIds) == 0) {
		return false
	}
	pid, err := strconv.ParseInt(strings.TrimPrefix(s, "node:"), 10, 64)
	if err != nil || pid <= 0 {
		return false
	}
	var matched *model.ProxyProfile
	for i := range profiles {
		if profiles[i].ID == pid {
			matched = &profiles[i]
			break
		}
	}
	if matched == nil || matched.Config.Protocol == model.ProtocolCustom || matched.Protocol == model.ProtocolCustom {
		return false
	}
	allowedGroups := make(map[int64]bool, len(pg.SourceGroupIds))
	for _, gid := range pg.SourceGroupIds {
		if gid == -1 && groupID > 0 {
			allowedGroups[groupID] = true
		} else if gid > 0 {
			allowedGroups[gid] = true
		}
	}
	if len(allowedGroups) > 0 && !allowedGroups[matched.GroupID] {
		return false
	}
	matchName := matched.Name
	if pg.OriginGroupId > 0 {
		if raw := strings.TrimSpace(matched.Config.SourceName); raw != "" {
			matchName = raw
		}
	}
	if inc := strings.TrimSpace(pg.IncludeRegex); inc != "" {
		re, err := topology.CompileFilterRegex(inc)
		if err != nil || !re.MatchString(matchName) {
			return false
		}
	}
	if exc := strings.TrimSpace(pg.ExcludeRegex); exc != "" {
		re, err := topology.CompileFilterRegex(exc)
		if err != nil || re.MatchString(matchName) {
			return false
		}
	}
	return true
}

// EffectivePolicyGroupsForSub returns imported groups when groupID is FULL_CONFIG and owns groups,
// otherwise returns user/default groups (OriginGroupId == 0).
func (s *Store) EffectivePolicyGroupsForSub(groupID int64) ([]model.PolicyGroup, bool) {
	grp, ok := s.GetGroup(groupID)
	all := s.PolicyGroups()
	if ok && strings.EqualFold(grp.ImportMode, "FULL_CONFIG") {
		var owned []model.PolicyGroup
		for _, pg := range all {
			if pg.OriginGroupId == groupID {
				owned = append(owned, pg)
			}
		}
		if len(owned) > 0 {
			return owned, true
		}
	}
	var global []model.PolicyGroup
	for _, pg := range all {
		if pg.OriginGroupId == 0 {
			global = append(global, pg)
		}
	}
	return global, false
}

// EffectiveRoutingForGroup resolves the active RoutingProfile (group-bound override, else global active,
// else built-in "default") and returns its ordered rules plus the fallback outbound.
// A full configuration can specify just a final target without any preceding rules.
func (s *Store) EffectiveRoutingForGroup(groupID int64, policyMode bool, globalProfileID string) ([]model.RoutingRule, string) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var grp model.ProxyGroup
	for _, g := range s.data.Groups {
		if g.ID == groupID {
			grp = g
			break
		}
	}
	if policyMode && grp.FinalOutbound != "" {
		grp.FinalOutbound = s.effectiveFinalLocked(grp)
	}
	rules, profile := ResolveRouting(grp, s.rulesLocked(), s.routingProfilesLocked(), policyMode, globalProfileID)
	// During a split restore, an owned rule must not bind to a same-name
	// global policy. Keep the original target in storage until its owner arrives.
	if policyMode && grp.ID > 0 && strings.EqualFold(grp.ImportMode, "FULL_CONFIG") && profile.OriginGroupId == grp.ID {
		owned := make(map[string]bool)
		for _, pg := range s.data.PolicyGroups {
			if pg.OriginGroupId == grp.ID {
				owned[pg.Tag] = true
			}
		}
		for i, r := range rules {
			if tag, ok := strings.CutPrefix(strings.TrimSpace(r.Outbound), "pg:"); ok && !owned[tag] {
				rules[i].Outbound = "block"
			}
		}
	}
	return rules, profile.DefaultOutbound
}

// ResolveRouting selects a profile and its ordered rules from a single snapshot.
// A full subscription owns its rules directly, without a separate profile ID.
func ResolveRouting(grp model.ProxyGroup, all []model.RoutingRule, rps []model.RoutingProfile, policyMode bool, globalProfileID string) ([]model.RoutingRule, model.RoutingProfile) {
	if policyMode && grp.ID > 0 && strings.EqualFold(grp.ImportMode, "FULL_CONFIG") {
		var owned []model.RoutingRule
		for _, r := range all {
			if r.OriginGroupId == grp.ID {
				owned = append(owned, r)
			}
		}
		if final := strings.TrimSpace(grp.FinalOutbound); len(owned) > 0 || final != "" {
			if final == "" {
				final = "proxy"
			}
			return owned, model.RoutingProfile{Name: grp.Name, OriginGroupId: grp.ID, DefaultOutbound: final}
		}
	}
	byID := make(map[string]model.RoutingProfile, len(rps))
	for _, rp := range rps {
		byID[rp.ID] = rp
	}
	target := model.RoutingProfile{ID: model.DefaultRoutingProfileID, Name: "Default", DefaultOutbound: "proxy"}
	boundID := strings.TrimSpace(grp.RoutingProfileID)
	resolved := false
	if boundID != "" {
		if rp, ok := byID[boundID]; ok {
			target = rp
			resolved = true
		}
	}
	if !resolved {
		if gid := strings.TrimSpace(globalProfileID); gid != "" {
			if rp, ok := byID[gid]; ok {
				target = rp
				resolved = true
			}
		}
	}
	if !resolved {
		if rp, ok := byID[model.DefaultRoutingProfileID]; ok {
			target = rp
		}
	}

	var scoped []model.RoutingRule
	for _, r := range all {
		if r.OriginGroupId == 0 && effectiveRuleProfileID(r) == target.ID {
			scoped = append(scoped, r)
		}
	}
	defaultOut := "proxy"
	if strings.EqualFold(target.DefaultOutbound, "direct") {
		defaultOut = "direct"
	}
	target.DefaultOutbound = defaultOut
	return scoped, target
}

// EffectiveRulesForSub returns imported rules when groupID is FULL_CONFIG and owns rules,
// otherwise returns rules of the active RoutingProfile.
func (s *Store) EffectiveRulesForSub(groupID int64) []model.RoutingRule {
	rules, _ := s.EffectiveRoutingForGroup(groupID, groupID > 0, s.Settings().ActiveRoutingProfileID)
	return rules
}

// PrepareDefaultPolicyGroups builds a private view for validation and startup.
// Only publish the template after the new listeners have successfully bound.
func (s *Store) PrepareDefaultPolicyGroups(language string) (*Store, func() error) {
	s.mu.RLock()
	before := clonePersistedData(s.data)
	s.mu.RUnlock()

	view := &Store{data: clonePersistedData(before)}
	applyDefaultPolicyGroups(&view.data, language)
	commit := func() error {
		s.mu.Lock()
		defer s.mu.Unlock()

		// The core can take time to start. Keep independent settings writes and
		// never replace rules or groups edited while the candidate was starting.
		current := clonePersistedData(s.data)
		if current.NextPolicyGroupID != before.NextPolicyGroupID ||
			current.Settings.PolicyGroupsEnabled != before.Settings.PolicyGroupsEnabled ||
			!reflect.DeepEqual(current.PolicyGroups, before.PolicyGroups) ||
			!reflect.DeepEqual(current.Rules, before.Rules) {
			return errors.New("policy groups or rules changed while applying the template")
		}
		applyDefaultPolicyGroups(&s.data, language)
		return s.commitLocked(current)
	}
	return view, commit
}

func applyDefaultPolicyGroups(data *persistedData, language string) {
	tpl := topology.DefaultPolicyGroups(language)
	next := make([]model.PolicyGroup, 0, len(tpl))
	for _, t := range tpl {
		id := data.NextPolicyGroupID
		data.NextPolicyGroupID++
		refs := append([]string(nil), t.MemberRefs...)
		if refs == nil {
			refs = []string{}
		}
		srcIDs := append([]int64(nil), t.SourceGroupIds...)
		if srcIDs == nil {
			srcIDs = []int64{}
		}
		next = append(next, model.PolicyGroup{
			ID:                        id,
			Tag:                       t.Tag,
			Type:                      t.Type,
			Selected:                  t.Selected,
			MemberRefs:                refs,
			SourceGroupIds:            srcIDs,
			IncludeAllNodes:           t.IncludeAllNodes,
			IncludeRegex:              t.IncludeRegex,
			ExcludeRegex:              t.ExcludeRegex,
			URL:                       t.URL,
			IntervalSec:               t.IntervalSec,
			ToleranceMs:               t.ToleranceMs,
			IdleTimeoutSec:            t.IdleTimeoutSec,
			InterruptExistConnections: t.InterruptExistConnections,
			OrderIndex:                t.OrderIndex,
		})
	}
	// Preserve FULL_CONFIG subscription-owned policy groups (OriginGroupId > 0).
	combined := make([]model.PolicyGroup, 0, len(next)+len(data.PolicyGroups))
	combined = append(combined, next...)
	for _, pg := range data.PolicyGroups {
		if pg.OriginGroupId > 0 {
			combined = append(combined, pg)
		}
	}
	data.PolicyGroups = combined
	data.Settings.PolicyGroupsEnabled = true
	data.Settings.SmartMode.Active, data.Settings.SmartMode.ActiveGroupID = false, 0
	// Bind the built-in AI routing rule (global OriginGroupId == 0 only) directly to the AI policy group.
	aiTag := ""
	for _, g := range next {
		if g.Tag == "AI 服务" || g.Tag == "AI 服務" || strings.EqualFold(g.Tag, "AI") {
			aiTag = g.Tag
			break
		}
	}
	if aiTag != "" {
		for i := range data.Rules {
			r := &data.Rules[i]
			if r.OriginGroupId == 0 && strings.Contains(r.RuleSets, "geosite-category-ai-!cn") &&
				(strings.EqualFold(r.Outbound, "proxy") || r.Outbound == "pg:AI 服务" || r.Outbound == "pg:AI 服務" || strings.EqualFold(r.Outbound, "pg:AI")) {
				r.Outbound = "pg:" + aiTag
			}
		}
	}
}

func (s *Store) profileExistsLocked(id int64) bool {
	for _, p := range s.data.Profiles {
		if p.ID == id {
			return true
		}
	}
	return false
}

func (s *Store) firstProfileIDLocked() int64 {
	if p, ok := PickDefaultProfile(s.data.Profiles, 0); ok {
		return p.ID
	}
	return -1
}

func (s *Store) countProfilesInGroupLocked(groupID int64) int {
	n := 0
	for _, p := range s.data.Profiles {
		if p.GroupID == groupID {
			n++
		}
	}
	return n
}

var DefaultCNDomainSuffixes = []string{
	"cn",
	"douyin.com", "douyinvod.com", "douyinpic.com", "douyinliving.com", "douyincdn.com", "iesdouyin.com",
	"snssdk.com", "amemv.com", "byteimg.com", "bytedance.com", "bytetos.com", "byteeffecttos.com",
	"ibyteimg.com", "bytegoofy.com", "zijieapi.com", "toutiaoapi.com", "pstatp.com",
	"volcengine.com", "volces.com", "volccdn.com",
	"meituan.com", "meituan.net", "sankuai.com", "dpfile.com", "dianping.com",
	"servicewechat.com", "weixin.qq.com", "tenpay.com",
	"xiaohongshu.com", "xhscdn.com", "xhscdn.net",
	// JD (incl. in-app WebView static/HK/CDN domains)
	"jd.com", "jd.hk", "360buy.com", "360buyimg.com", "3.cn", "jstatic.com",
	"jdcloud.com", "jcloudstatic.com", "jdcloudstatic.com", "jdpay.com", "jdl.com", "jdwl.com", "jdcdn.com", "jdgslb.com",
	// NetEase / 163 Mail safety net
	"163.com", "126.com", "126.net", "127.net", "yeah.net", "netease.com", "netease.im", "ydstatic.com",
	// Captive portal & NTP FakeIP-bypass safety net
	"msftconnecttest.com", "msftncsi.com", "captive.apple.com", "time.apple.com", "time.windows.com", "pool.ntp.org",
	"connect.rom.miui.com", "conn1.oppomobile.com", "conn2.oppomobile.com",
	"connectivitycheck.platform.hicloud.com", "wifi.vivo.com.cn",
}

var DefaultNonCNDomainSuffixes = []string{
	"okx.com", "okex.com", "okx-dns.com", "okx-dns1.com", "okx-dns2.com",
	"okcoin.com", "okg.com", "coinall.ltd", "myouyi.com", "ouyicn.blue", "ouyi.art",
}

func DefaultRoutingRules() []model.RoutingRule {
	return []model.RoutingRule{
		{
			Name:       "Private & LAN Direct",
			Enabled:    true,
			OrderIndex: 0,
			RuleSets:   "geosite-private",
			Outbound:   "direct",
		},
		{
			Name:       "Block Ads & Trackers",
			Enabled:    false,
			OrderIndex: 1,
			RuleSets:   "geosite-category-ads-all",
			Outbound:   "block",
		},
		{
			Name:           "China Direct Domains",
			Enabled:        true,
			OrderIndex:     2,
			RuleSets:       "geosite-cn",
			DomainSuffixes: strings.Join(DefaultCNDomainSuffixes, ", "),
			Outbound:       "direct",
		},
		{
			Name:       "China Direct IPs",
			Enabled:    true,
			OrderIndex: 3,
			RuleSets:   "geoip-cn",
			Outbound:   "direct",
		},
		{
			Name:       "Block QUIC on 443",
			Enabled:    true,
			OrderIndex: 4,
			Ports:      "443",
			Network:    "udp",
			Outbound:   "block",
		},
		{
			Name:       "Telegram",
			Enabled:    true,
			OrderIndex: 5,
			RuleSets:   "geosite-telegram",
			IpCidrs:    "91.108.4.0/22, 91.108.8.0/22, 91.108.12.0/22, 91.108.16.0/22, 91.108.20.0/22, 91.108.56.0/22, 149.154.160.0/20, 91.105.192.0/23, 95.161.64.0/20, 185.76.151.0/24, 2001:b28:f23d::/48, 2001:b28:f23f::/48, 2001:67c:4e8::/48, 2001:b28:f23c::/48, 2a0a:f280::/32",
			Outbound:   "proxy",
		},
		{
			Name:       "AI Services (OpenAI / Claude / Gemini)",
			Enabled:    true,
			OrderIndex: 6,
			RuleSets:   "geosite-category-ai-!cn",
			Outbound:   "proxy",
		},
		{
			Name:           "Global Non-CN Domains",
			Enabled:        true,
			OrderIndex:     7,
			RuleSets:       "geosite-geolocation-!cn",
			DomainSuffixes: strings.Join(DefaultNonCNDomainSuffixes, ", "),
			Outbound:       "proxy",
		},
	}
}

func validateDetours(profiles []model.ProxyProfile, detours map[int]int) error {
	for i, target := range detours {
		if i < 0 || target < 0 || i >= len(profiles) || target >= len(profiles) || target == i {
			return errors.New("invalid upstream index")
		}
	}
	return nil
}

// ShadowTLSTransports identifies only referenced stream wrappers. Explicit
// selections and hand-written chain members remain addressable.
func ShadowTLSTransports(profiles []model.ProxyProfile) map[int64]bool {
	refs := make(map[string]bool)
	for _, p := range profiles {
		if ref := strings.TrimSpace(p.Config.DetourRef); ref != "" {
			refs[ref] = true
		}
	}
	ids := make(map[int64]bool)
	for _, p := range profiles {
		if p.Config.Protocol == model.ProtocolShadowTLS && refs[fmt.Sprintf("node:%d", p.ID)] {
			ids[p.ID] = true
		}
	}
	return ids
}
