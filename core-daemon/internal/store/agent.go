package store

import (
	"encoding/json"
	"errors"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

// AgentTailscaleSafe captures only the non-secret Tailscale network preferences
// editable via MCP, never authKey, controlUrl, enabled, or exitNode.
type AgentTailscaleSafe struct {
	DetourMode             string `json:"detourMode"`
	AcceptRoutes           bool   `json:"acceptRoutes"`
	ExitNodeAllowLanAccess bool   `json:"exitNodeAllowLanAccess"`
}

// Only subscription changes require local copies of node credentials.
// Ordinary control snapshots contain a settings projection, rules and selections.
type AgentBackup struct {
	Settings      map[string]json.RawMessage `json:"settings"`
	TailscaleSafe *AgentTailscaleSafe        `json:"tailscaleSafe,omitempty"`
	Rules         []model.RoutingRule        `json:"rules"`
	NextRuleID    int64                      `json:"nextRuleId"`
	Selected      map[int64]string           `json:"selected"`
	Subscriptions *persistedData             `json:"subscriptions,omitempty"`
}

func (s *Store) AgentBackup(include func(string) bool, subscriptions bool) (AgentBackup, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	d := s.data
	if subscriptions {
		d = clonePersistedData(d)
	}
	b := AgentBackup{
		Rules:      append([]model.RoutingRule(nil), d.Rules...),
		NextRuleID: d.NextRuleID,
		Selected:   map[int64]string{},
		TailscaleSafe: &AgentTailscaleSafe{
			DetourMode:             d.Settings.Tailscale.DetourMode,
			AcceptRoutes:           d.Settings.Tailscale.AcceptRoutes,
			ExitNodeAllowLanAccess: d.Settings.Tailscale.ExitNodeAllowLanAccess,
		},
	}
	for _, g := range d.PolicyGroups {
		b.Selected[g.ID] = g.Selected
	}
	raw, err := json.Marshal(d.Settings)
	if err != nil {
		return b, err
	}
	if err = json.Unmarshal(raw, &b.Settings); err != nil {
		return b, err
	}
	for key := range b.Settings {
		if !include(key) {
			delete(b.Settings, key)
		}
	}
	if subscriptions {
		d.Settings = model.AppSettings{}
		b.Subscriptions = &d
	}
	return b, nil
}

// Restore only to a private staging view. The normal revision-checked commit
// remains responsible for publication and concurrent traffic accounting.
func (s *Store) RestoreAgentBackup(b AgentBackup, include func(string) bool) error {
	if !s.staged || b.NextRuleID < 1 || b.Settings == nil {
		return errors.New("invalid snapshot")
	}
	for key := range b.Settings {
		if !include(key) {
			return errors.New("invalid snapshot field")
		}
	}
	raw, err := json.Marshal(b.Settings)
	if err != nil {
		return err
	}
	st := s.Settings()
	st.LastProfileByGroup = nil
	st.PerAppBypassEntries = nil
	st.PerAppProxyEntries = nil
	if err = json.Unmarshal(raw, &st); err != nil {
		return err
	}
	if b.TailscaleSafe != nil {
		st.Tailscale.DetourMode = b.TailscaleSafe.DetourMode
		st.Tailscale.AcceptRoutes = b.TailscaleSafe.AcceptRoutes
		st.Tailscale.ExitNodeAllowLanAccess = b.TailscaleSafe.ExitNodeAllowLanAccess
	}
	// Normalization can disable an existing controller on a port conflict.
	// A rollback has no permission to change that device-local setting.
	if err := st.ExternalController.Validate(st.MixedPort); err != nil {
		return err
	}
	if b.Subscriptions != nil {
		// Refresh can rewrite node references inside the active override. Reverse
		// those references without storing or replacing arbitrary override JSON.
		remap := make(map[int64]int64)
		AgentProfileRemap(remap, s.data.Profiles, b.Subscriptions.Profiles)
		if len(remap) > 0 && st.OverrideJson != "" {
			projection := Store{data: persistedData{Settings: model.AppSettings{OverrideJson: st.OverrideJson}}}
			projection.remapNodeRefsLocked(remap)
			st.OverrideJson = projection.data.Settings.OverrideJson
		}
		live := make(map[int64]model.ProxyProfile, len(s.data.Profiles))
		for _, p := range s.data.Profiles {
			if id := remap[p.ID]; id != 0 {
				p.ID = id
			}
			live[p.ID] = p
		}
		// Retired IDs may still redirect late traffic from the previous runtime.
		nextID := s.data.NextProfileID
		custom, nextGroup := s.data.CustomRuleSets, s.data.NextGroupID
		s.data = clonePersistedData(*b.Subscriptions)
		s.data.CustomRuleSets = custom
		s.data.NextGroupID = max(nextGroup, s.data.NextGroupID)
		s.data.NextProfileID = max(nextID, s.data.NextProfileID)
		for i, p := range s.data.Profiles {
			if v, ok := live[p.ID]; ok && v.GroupID == p.GroupID {
				s.data.Profiles[i].TxBytes = v.TxBytes
				s.data.Profiles[i].RxBytes = v.RxBytes
			}
		}
	}
	s.data.Settings = st
	s.data.Rules = b.Rules
	s.data.NextRuleID = b.NextRuleID
	for i, g := range s.data.PolicyGroups {
		if selected, ok := b.Selected[g.ID]; ok {
			s.data.PolicyGroups[i].Selected = selected
		}
	}
	s.normalizeLocked()
	return nil
}

// PrepareAgentSubscription keeps per-node counters and the traffic history on
// the same ID map. The caller populates remap after staging and before commit.
func (s *Store) PrepareAgentSubscription(remap map[int64]int64) (*Store, func() error) {
	return s.prepareSubscription(remap)
}

// AgentProfileRemap matches within each subscription, including on rollback. Different providers
// can publish nodes with identical names and endpoints.
func AgentProfileRemap(remap map[int64]int64, before, after []model.ProxyProfile) {
	// Keep surviving IDs pinned, even when duplicate profiles change order.
	changed := make(map[int64]bool, len(before))
	for i := range before {
		changed[before[i].ID] = true
	}
	for i := range after {
		id := after[i].ID
		changed[id] = !changed[id]
	}
	grouped := func(profiles []model.ProxyProfile) map[int64][]model.ProxyProfile {
		rows := make(map[int64][]model.ProxyProfile)
		for i := range profiles {
			p := &profiles[i]
			if changed[p.ID] {
				rows[p.GroupID] = append(rows[p.GroupID], *p)
			}
		}
		return rows
	}
	clear(remap)
	current := grouped(after)
	for id, previous := range grouped(before) {
		for old, next := range BuildProfileIDRemap(previous, current[id]) {
			if old != next {
				remap[old] = next
			}
		}
	}
}
