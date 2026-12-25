package store

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestProfileDNSFallbackIsolation(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	const backup = "https://backup.example/dns-query"
	p, err := s.SaveProfile(model.ProxyProfile{
		Config: model.ProxyConfig{ServerDnsFallbacks: []string{backup}},
	})
	if err != nil {
		t.Fatal(err)
	}
	p.Config.ServerDnsFallbacks[0] = "changed after save"
	s.Profiles()[0].Config.ServerDnsFallbacks[0] = "changed in list"
	clonePersistedData(s.data).Profiles[0].Config.ServerDnsFallbacks[0] = "changed in rollback"
	got, ok := s.GetProfile(p.ID)
	if !ok || len(got.Config.ServerDnsFallbacks) != 1 || got.Config.ServerDnsFallbacks[0] != backup {
		t.Fatal("caller mutated stored DNS fallbacks through a shared slice")
	}
}

func TestOpenPreservesUnreadableState(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "hacbox-state.json"), 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir); err == nil {
		t.Fatal("opened a default store after a read error")
	}
	if _, err := os.Stat(filepath.Join(dir, "hacbox-state.json.tmp")); !os.IsNotExist(err) {
		t.Fatal("attempted to replace unreadable state")
	}
}

func TestSubscriptionCommitKeepsLiveMeasurements(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p, err := s.SaveProfile(model.ProxyProfile{Name: "Other group"})
	if err != nil {
		t.Fatal(err)
	}
	view, commit := s.PrepareSubscription()
	if _, err := view.UpdateSettings(func(st *model.AppSettings) { st.LightweightDelaySec = 90 }); err != nil {
		t.Fatal(err)
	}
	s.SetProfileLatencyMemory(p.ID, 42)
	s.AddProfileTraffic(p.ID, 7, 9)
	if err := s.Flush(); err != nil {
		t.Fatal(err)
	}
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	if got, ok := s.GetProfile(p.ID); !ok || got.LatencyMs != 42 || got.TxBytes != 7 || got.RxBytes != 9 || s.Settings().LightweightDelaySec != 90 {
		t.Fatal("lost a concurrent measurement or staged settings")
	}
	_, stale := s.PrepareSubscription()
	if _, err := s.UpdateSettings(func(st *model.AppSettings) { st.LightweightDelaySec = 120 }); err != nil {
		t.Fatal(err)
	}
	if stale() == nil || s.Settings().LightweightDelaySec != 120 {
		t.Fatal("overwrote a concurrent settings edit")
	}
}

func TestSubscriptionCommitDoesNotCopyStatsToReplacement(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p, err := s.SaveProfile(model.ProxyProfile{Name: "Edge", GroupID: 1})
	if err != nil {
		t.Fatal(err)
	}
	view, commit := s.PrepareSubscription()
	added, err := view.ReplaceGroupProfiles(1, []model.ProxyProfile{{Name: "Edge"}})
	if err != nil {
		t.Fatal(err)
	}
	s.SetProfileLatencyMemory(p.ID, 50)
	s.AddProfileTraffic(p.ID, 100, 200)
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	if _, ok := s.GetProfile(p.ID); ok {
		t.Fatal("old row survived replacement")
	}
	if next, ok := s.GetProfile(added[0].ID); !ok || next.LatencyMs != -1 || next.TxBytes != 0 || next.RxBytes != 0 {
		t.Fatal("measurements leaked to the new ID")
	}
}

func TestResetAllProfileTrafficClearsCounters(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p1, err := s.SaveProfile(model.ProxyProfile{Name: "Node A", GroupID: 1})
	if err != nil {
		t.Fatal(err)
	}
	p2, err := s.SaveProfile(model.ProxyProfile{Name: "Node B", GroupID: 1})
	if err != nil {
		t.Fatal(err)
	}
	s.AddProfileTraffic(p1.ID, 1024, 2048)
	s.AddProfileTraffic(p2.ID, 512, 4096)

	if err := s.ResetAllProfileTraffic(); err != nil {
		t.Fatalf("ResetAllProfileTraffic failed: %v", err)
	}
	for _, id := range []int64{p1.ID, p2.ID} {
		got, ok := s.GetProfile(id)
		if !ok || got.TxBytes != 0 || got.RxBytes != 0 {
			t.Fatalf("profile %d traffic not reset: tx=%d rx=%d", id, got.TxBytes, got.RxBytes)
		}
	}
}

func TestOpenDefaultsAutoCheckUpdateTrueForLegacyStore(t *testing.T) {
	dir := t.TempDir()
	legacy := `{"version":1,"nextGroupId":2,"nextProfileId":1,"nextRuleId":1,"settings":{"outboundMode":"RULE","mixedPort":2080},"groups":[],"profiles":[],"rules":[]}`
	if err := os.WriteFile(filepath.Join(dir, "hacbox-state.json"), []byte(legacy), 0o600); err != nil {
		t.Fatal(err)
	}
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if !s.Settings().AutoCheckUpdate {
		t.Fatal("legacy state without autoCheckUpdate should default AutoCheckUpdate to true")
	}

	if _, err := s.UpdateSettings(func(st *model.AppSettings) {
		st.AutoCheckUpdate = false
		st.DismissedUpdateVersion = "0.2.8"
	}); err != nil {
		t.Fatal(err)
	}
	reopened, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if reopened.Settings().AutoCheckUpdate {
		t.Fatal("explicit autoCheckUpdate=false was overwritten on reopen")
	}
	if reopened.Settings().DismissedUpdateVersion != "0.2.8" {
		t.Fatalf("dismissedUpdateVersion lost on reopen: got %q", reopened.Settings().DismissedUpdateVersion)
	}
}

func TestRoutingProfilesLifecycleAndEffectiveResolution(t *testing.T) {
	dir := t.TempDir()
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	rps := s.RoutingProfiles()
	if len(rps) == 0 || rps[0].ID != model.DefaultRoutingProfileID {
		t.Fatalf("expected seeded default routing profile, got %+v", rps)
	}

	// Update default profile fallback to direct so we verify stale-ID fallthrough honors it.
	if _, err := s.SaveRoutingProfile(model.RoutingProfile{
		ID:              model.DefaultRoutingProfileID,
		Name:            "Default",
		DefaultOutbound: "direct",
	}, false); err != nil {
		t.Fatal(err)
	}

	// Create custom profile with seeded default rules and proxy fallback.
	work, err := s.SaveRoutingProfile(model.RoutingProfile{
		Name:            "Work",
		DefaultOutbound: "proxy",
	}, true)
	if err != nil {
		t.Fatal(err)
	}
	if work.ID == "" || work.ID == model.DefaultRoutingProfileID {
		t.Fatalf("unexpected work profile id: %q", work.ID)
	}

	// Duplicate custom profile.
	dup, err := s.DuplicateRoutingProfile(work.ID, "Work Copy")
	if err != nil {
		t.Fatal(err)
	}
	if dup.ID == "" || dup.ID == work.ID {
		t.Fatalf("unexpected duplicate profile id: %q", dup.ID)
	}

	// Bind a group to Work profile; active global stays default.
	grp, err := s.CreateGroup(model.ProxyGroup{
		Name:             "Corp Sub",
		Type:             model.GroupSubscription,
		RoutingProfileID: work.ID,
	})
	if err != nil {
		t.Fatal(err)
	}
	rules, fallback := s.EffectiveRoutingForGroup(grp.ID, false, model.DefaultRoutingProfileID)
	if fallback != "proxy" || len(rules) == 0 {
		t.Fatalf("expected Work profile rules with proxy fallback, got len=%d fallback=%q", len(rules), fallback)
	}

	// Unbound group with stale globalProfileID must fall through to default (direct).
	_, staleFallback := s.EffectiveRoutingForGroup(0, false, "nonexistent_profile")
	if staleFallback != "direct" {
		t.Fatalf("stale global profile should fall through to default (direct), got %q", staleFallback)
	}

	// Set global active to Work, then delete Work -> group unbinds & global resets to default.
	if _, err := s.UpdateSettings(func(st *model.AppSettings) {
		st.ActiveRoutingProfileID = work.ID
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.DeleteRoutingProfile(work.ID); err != nil {
		t.Fatal(err)
	}
	if got := s.Settings().ActiveRoutingProfileID; got != model.DefaultRoutingProfileID {
		t.Fatalf("expected activeRoutingProfileId reset to default, got %q", got)
	}
	reloadedGrp, ok := s.GetGroup(grp.ID)
	if !ok || reloadedGrp.RoutingProfileID != "" {
		t.Fatalf("expected deleted profile unbound from group, got %+v", reloadedGrp)
	}

	// Default profile cannot be deleted.
	if err := s.DeleteRoutingProfile(model.DefaultRoutingProfileID); err == nil {
		t.Fatal("expected error when deleting built-in default routing profile")
	}
}

func TestResetDefaultRulesRejectsEmptyProfileAndPreservesOtherSources(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	grp, err := s.CreateGroup(model.ProxyGroup{Name: "FullSub", Type: model.GroupSubscription, ImportMode: "FULL_CONFIG"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.SaveRule(model.RoutingRule{Name: "sub-owned", OriginGroupId: grp.ID, Enabled: true, Outbound: "proxy"}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.SaveRule(model.RoutingRule{Name: "personal-default", ProfileID: model.DefaultRoutingProfileID, Enabled: true, Outbound: "direct"}); err != nil {
		t.Fatal(err)
	}

	// Empty explicit profileID must be rejected and leave all personal & subscription rules untouched.
	if _, err := s.ResetDefaultRules(""); err == nil {
		t.Fatal("expected error when ResetDefaultRules receives empty profileID")
	}
	var hasPersonal, hasSub bool
	for _, r := range s.Rules() {
		if r.Name == "personal-default" {
			hasPersonal = true
		}
		if r.Name == "sub-owned" && r.OriginGroupId == grp.ID {
			hasSub = true
		}
	}
	if !hasPersonal || !hasSub {
		t.Fatalf("empty profileID reset mutated rules: hasPersonal=%v hasSub=%v", hasPersonal, hasSub)
	}

	// Explicit default reset replaces default rules while preserving subscription-owned rules.
	if _, err := s.ResetDefaultRules(model.DefaultRoutingProfileID); err != nil {
		t.Fatalf("explicit default reset failed: %v", err)
	}
	hasPersonal, hasSub = false, false
	for _, r := range s.Rules() {
		if r.Name == "personal-default" {
			hasPersonal = true
		}
		if r.Name == "sub-owned" && r.OriginGroupId == grp.ID {
			hasSub = true
		}
	}
	if hasPersonal || !hasSub {
		t.Fatalf("explicit default reset mismatch: hasPersonal=%v hasSub=%v", hasPersonal, hasSub)
	}
}

func TestFullSubRefreshPreservesManualQuickRules(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	grp, err := s.CreateGroup(model.ProxyGroup{Name: "Plan", Type: model.GroupSubscription, ImportMode: "FULL_CONFIG"})
	if err != nil {
		t.Fatal(err)
	}
	feed := []model.RoutingRule{{Name: "feed", Enabled: true, Domains: "news.example", Outbound: "proxy"}}
	if err := s.ReplaceSubscriptionFullConfig(grp.ID, nil, feed, "", ""); err != nil {
		t.Fatal(err)
	}
	if _, err := s.SaveRule(model.RoutingRule{
		OriginGroupId: grp.ID,
		ProfileID:     "default",
		Enabled:       true,
		Name:          "quick-block",
		Domains:       "ads.example",
		Outbound:      "block",
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.ReplaceSubscriptionFullConfig(grp.ID, nil, feed, "", ""); err != nil {
		t.Fatal(err)
	}
	eff, _ := s.EffectiveRoutingForGroup(grp.ID, true, "default")
	if len(eff) != 2 || eff[0].Name != "quick-block" || eff[1].Name != "feed" {
		t.Fatalf("expected manual quick rule preserved ahead of refreshed feed rules, got %+v", eff)
	}
}

func TestR5StoreRegressions(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	// 1. SavePolicyGroup accepts Clash lookahead filters and still rejects unsupported/malformed regexes when core is stopped.
	if _, err := s.SavePolicyGroup(model.PolicyGroup{
		Tag:             "MainLookahead",
		Type:            "selector",
		IncludeAllNodes: true,
		IncludeRegex:    "^(?!trial)",
	}); err != nil {
		t.Fatalf("expected Clash lookahead include regex to be accepted by SavePolicyGroup, got: %v", err)
	}
	for _, bad := range []string{"(?<=trial)", "[unclosed"} {
		if _, err := s.SavePolicyGroup(model.PolicyGroup{
			Tag:             "Main",
			Type:            "selector",
			IncludeAllNodes: true,
			IncludeRegex:    bad,
		}); err == nil {
			t.Fatalf("expected invalid include regex %q to be rejected by SavePolicyGroup", bad)
		}
	}

	// 2. Duplicate rule IDs imported via sync are deduplicated so DeleteRule removes only one rule.
	if err := s.ReplaceSyncedDataWithRoutingProfiles(
		s.Settings(),
		s.Groups(),
		s.Profiles(),
		[]model.RoutingRule{
			{ID: 11, Name: "Mobile", Enabled: true, Domains: "m.example.org", Outbound: "direct"},
			{ID: 11, Name: "Desktop", Enabled: true, ProcessNames: "demo.exe", Domains: "d.example.org", Outbound: "direct"},
		},
		nil,
		nil,
	); err != nil {
		t.Fatal(err)
	}
	rules := s.Rules()
	if len(rules) != 2 || rules[0].ID == rules[1].ID {
		t.Fatalf("expected unique rule IDs after import, got %+v", rules)
	}
	if err := s.DeleteRule(rules[0].ID); err != nil {
		t.Fatal(err)
	}
	if len(s.Rules()) != 1 || s.Rules()[0].Name != "Desktop" {
		t.Fatalf("expected deleting Mobile rule to preserve Desktop rule, got %+v", s.Rules())
	}

	// 3. Staged cloud pull replacing an endpoint that reuses an existing ID must NOT inherit stale metrics.
	grp, err := s.CreateGroup(model.ProxyGroup{Name: "Sub", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	oldProf, err := s.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Old",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.AddProfileTraffic(oldProf.ID, 0, 500); err != nil {
		t.Fatal(err)
	}
	if err := s.UpdateProfileLatency(oldProf.ID, -1); err != nil {
		t.Fatal(err)
	}
	staged, commit := s.PrepareSubscription()
	newProf := model.ProxyProfile{
		ID:        oldProf.ID,
		GroupID:   grp.ID,
		Name:      "NewEndpoint",
		Protocol:  model.ProtocolSOCKS5,
		LatencyMs: 55,
		RxBytes:   18,
		Config:    model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "203.0.113.9", ServerPort: 1080},
	}
	if err := staged.ReplaceSyncedDataWithRoutingProfiles(staged.Settings(), staged.Groups(), []model.ProxyProfile{newProf}, staged.Rules(), nil, nil); err != nil {
		t.Fatal(err)
	}
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	got, ok := s.GetProfile(oldProf.ID)
	if !ok || got.RxBytes != 18 || got.LatencyMs != 55 {
		t.Fatalf("expected replaced endpoint to keep synced metrics (18, 55), got (%d, %d)", got.RxBytes, got.LatencyMs)
	}
}

func TestFullConfigFinalOutboundLifecycle(t *testing.T) {
	dir := t.TempDir()
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	group, err := s.CreateGroup(model.ProxyGroup{Name: "Plan", Type: model.GroupManual, ImportMode: "FULL_CONFIG"})
	if err != nil {
		t.Fatal(err)
	}
	node := model.ProxyProfile{Name: "exit", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{
		Protocol: model.ProtocolSOCKS5, Server: "example.invalid", ServerPort: 1080,
	}}
	profiles, err := s.AddProfiles(group.ID, []model.ProxyProfile{node, node})
	if err != nil {
		t.Fatal(err)
	}
	ref := func(id int64) string { return fmt.Sprintf("node:%d", id) }
	check := func(want string) {
		t.Helper()
		rules, final := s.EffectiveRoutingForGroup(group.ID, true, model.DefaultRoutingProfileID)
		if len(rules) != 0 || final != want {
			t.Fatalf("expected only final %q, got %d rules and %q", want, len(rules), final)
		}
	}
	if err := s.ReplaceSubscriptionFullConfig(group.ID, nil, nil, "", ref(profiles[1].ID)); err != nil {
		t.Fatal(err)
	}
	// Metadata updates from older clients omit the imported target.
	group.Name = "Renamed"
	if _, err := s.UpdateGroup(group); err != nil {
		t.Fatal(err)
	}
	s, err = Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	check(ref(profiles[1].ID))
	if _, final := s.EffectiveRoutingForGroup(group.ID, false, ""); final == ref(profiles[1].ID) {
		t.Fatal("nodes-only mode applied a subscription route")
	}
	removed, _, changed, err := s.DeduplicateProfiles(group.ID)
	if err != nil || removed != 1 || !changed {
		t.Fatal("deduplication did not update routing")
	}
	check(ref(profiles[0].ID))
	next, err := s.ReplaceGroupProfiles(group.ID, []model.ProxyProfile{node})
	if err != nil {
		t.Fatal(err)
	}
	check(ref(next[0].ID))
	if err := s.DeleteProfile(next[0].ID); err != nil {
		t.Fatal(err)
	}
	check("block")
	group.ImportMode = "NODES_ONLY"
	got, err := s.UpdateGroup(group)
	if err != nil || got.FinalOutbound != "" {
		t.Fatal("downgraded group retained an imported route")
	}
}

func TestRenameDoesNotStealPendingSubscriptionTargets(t *testing.T) {
	s := &Store{staged: true}
	s.data.Groups = []model.ProxyGroup{{ID: 1, PendingSyncRouting: true}, {ID: 2, ImportMode: "FULL_CONFIG"}}
	s.data.PolicyGroups = []model.PolicyGroup{{ID: 1, Tag: "old"}}
	for _, owner := range []int64{1, 2} {
		s.data.Profiles = append(s.data.Profiles, model.ProxyProfile{ID: owner, GroupID: owner, Config: model.ProxyConfig{DetourRef: "pg:old", ChainHops: []string{"pg:old"}}})
	}
	if _, err := s.SavePolicyGroup(model.PolicyGroup{ID: 1, Tag: "new"}); err != nil {
		t.Fatal(err)
	}
	for _, p := range s.data.Profiles {
		if p.Config.DetourRef != "pg:old" || p.Config.ChainHops[0] != "pg:old" {
			t.Fatal("rewrote private target")
		}
	}
}

func TestRenamePolicyGroupRespectsSubscriptionScope(t *testing.T) {
	s := &Store{staged: true}
	for _, origin := range []int64{0, 1, 2} {
		id := origin + 1
		groupID := origin
		group := model.ProxyGroup{ID: origin, ImportMode: "FULL_CONFIG", FinalOutbound: "pg:shared"}
		if origin == 0 {
			groupID = 3
			group = model.ProxyGroup{ID: groupID, ImportMode: "NODES_ONLY"}
		}
		s.data.Groups = append(s.data.Groups, group)
		s.data.PolicyGroups = append(s.data.PolicyGroups,
			model.PolicyGroup{ID: id, OriginGroupId: origin, Tag: "shared"},
			model.PolicyGroup{ID: id + 3, OriginGroupId: origin, Tag: "select", Selected: "shared", MemberRefs: []string{"pg:shared"}})
		s.data.Rules = append(s.data.Rules, model.RoutingRule{ID: id, OriginGroupId: origin, Outbound: "pg:shared"})
		s.data.Profiles = append(s.data.Profiles, model.ProxyProfile{ID: id, GroupID: groupID, Config: model.ProxyConfig{DetourRef: "pg:shared", ChainHops: []string{"pg:shared"}}})
	}
	for _, rename := range []struct {
		id  int64
		tag string
	}{{2, "local"}, {1, "global"}} {
		pg := s.data.PolicyGroups[(rename.id-1)*2]
		pg.Tag = rename.tag
		if _, err := s.SavePolicyGroup(pg); err != nil {
			t.Fatal(err)
		}
	}
	for i, want := range []string{"pg:global", "pg:local", "pg:shared"} {
		pg := s.data.PolicyGroups[2*i+1]
		cfg := s.data.Profiles[i].Config
		if pg.MemberRefs[0] != want || strings.TrimPrefix(pg.Selected, "pg:") != strings.TrimPrefix(want, "pg:") ||
			s.data.Rules[i].Outbound != want || cfg.DetourRef != want || cfg.ChainHops[0] != want ||
			(i != 0 && s.data.Groups[i].FinalOutbound != want) {
			t.Fatalf("policy rename changed references outside origin %d", i)
		}
	}
	if err := s.DeletePolicyGroup(2); err != nil {
		t.Fatal(err)
	}
	if s.data.Groups[1].FinalOutbound != "block" || s.data.Groups[2].FinalOutbound != "pg:shared" {
		t.Fatal("deleting a policy group changed a different subscription's final route")
	}
}

func TestFinalOutboundWaitsForOwnedPolicySync(t *testing.T) {
	dir := t.TempDir()
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	state := s.Settings()
	state.PolicyGroupsEnabled = true
	const target = "pg:shared"
	const groupID = 5
	group := model.ProxyGroup{ID: groupID, Name: "Plan", Type: model.GroupSubscription, ImportMode: "FULL_CONFIG", FinalOutbound: target}
	foreign := model.PolicyGroup{ID: 1, Tag: "shared"}
	rule := model.RoutingRule{ID: 1, Name: "Owned", Enabled: true, Domains: "example.test", OriginGroupId: groupID, Outbound: target}
	if err := s.ReplaceSyncedState(state, []model.ProxyGroup{group}, nil, []model.RoutingRule{rule}, []model.PolicyGroup{foreign}, nil, nil); err != nil {
		t.Fatal(err)
	}
	s, err = Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if rules, final := s.EffectiveRoutingForGroup(groupID, true, ""); final != "block" || len(rules) != 1 || rules[0].Outbound != "block" {
		t.Fatal("missing subscription policy resolved to an unrelated global policy")
	}
	if g, _ := s.GetGroup(groupID); g.FinalOutbound != target {
		t.Fatal("partial sync destroyed a pending final route")
	}
	owned := model.PolicyGroup{ID: 2, Tag: "shared", OriginGroupId: groupID}
	if err := s.ReplaceSyncedState(state, s.Groups(), nil, s.Rules(), []model.PolicyGroup{owned}, nil, nil); err != nil {
		t.Fatal(err)
	}
	if rules, final := s.EffectiveRoutingForGroup(groupID, true, ""); final != target || len(rules) != 1 || rules[0].Outbound != target {
		t.Fatal("owned policy sync did not restore the subscription route")
	}
	if err := s.DeletePolicyGroup(owned.ID); err != nil {
		t.Fatal(err)
	}
	if _, final := s.EffectiveRoutingForGroup(groupID, s.Settings().PolicyGroupsEnabled, ""); final != "block" {
		t.Fatal("removing the last policy group bypassed the final route")
	}
}

func TestMergeSubscriptionRuleAnchors(t *testing.T) {
	block := model.RoutingRule{ID: 9, Domains: "qa.test", Outbound: "block", Enabled: true}
	local := model.RoutingRule{ID: 13, Domains: "qa.test", Outbound: "direct", Enabled: true, UserManaged: true, OrderIndex: 1}
	fresh := block
	fresh.ID = 55
	fresh.Name = "renamed"
	extra := fresh
	extra.Domains = "different.test"
	old := []model.RoutingRule{local, block}
	for _, incoming := range [][]model.RoutingRule{{fresh}, {extra, fresh}, {fresh, extra}, {extra}} {
		got := mergeSubscriptionRules(old, incoming)
		for i, r := range got {
			if r.OrderIndex != i {
				t.Fatal(got)
			}
		}
		if got[0].Outbound != "block" || len(got) != len(incoming)+1 {
			t.Fatal(got)
		}
	}
	second := block
	second.OrderIndex = 1
	second.ID = 11
	local.OrderIndex = 2
	got := mergeSubscriptionRules([]model.RoutingRule{block, second, local}, []model.RoutingRule{fresh, fresh})
	if got[2].ID != 13 {
		t.Fatal(got)
	}
}
func TestRejectProbeAfterProfileReuse(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p, err := s.SaveProfile(model.ProxyProfile{Name: "A", Config: model.ProxyConfig{Server: "a.test", ServerPort: 443}})
	if err != nil {
		t.Fatal(err)
	}
	if !s.SetProbeLatency(p, 20) {
		t.Fatal("fresh result lost")
	}
	changed := p
	changed.Config.Server = "b.test"
	if _, err = s.SaveProfile(changed); err != nil {
		t.Fatal(err)
	}
	if s.SetProbeLatency(p, 55) {
		t.Fatal("stale result accepted")
	}
}
