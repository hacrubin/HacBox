package rpc

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func newPolicySelectionServer(t testing.TB, exclude string) (*Server, model.PolicyGroup, model.ProxyProfile, model.ProxyProfile) {
	t.Helper()
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	s.traffic = store.OpenTrafficStore(s.dataDir)
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		enable:   func(string, int, []string, string) error { return fmt.Errorf("unexpected system proxy change") },
		disable:  func(string) error { return nil },
	}
	t.Cleanup(func() { _ = s.engine.Stop() })

	add := func(name string, port int) model.ProxyProfile {
		t.Helper()
		p, err := s.store.SaveProfile(model.ProxyProfile{
			Name:     name,
			Protocol: model.ProtocolSOCKS5,
			Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "127.0.0.1", ServerPort: port},
		})
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	first, second := add("US-1", 1080), add("JP-2", 1081)
	pg, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag:             "Main",
		Type:            "selector",
		Selected:        fmt.Sprintf("node:%d", first.ID),
		MemberRefs:      []string{"direct"},
		IncludeAllNodes: true,
		SourceGroupIds:  []int64{-1},
		ExcludeRegex:    exclude,
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.AllowLan = false
		st.SelectedProfileId = first.ID
		st.SelectedGroupId = first.GroupID
		st.PolicyGroupsEnabled = true
		st.OutboundMode = "RULE"
	}); err != nil {
		t.Fatal(err)
	}
	return s, pg, first, second
}

func checkPolicySelection(t *testing.T, s *Server, want model.ProxyProfile) {
	t.Helper()
	groups := s.engine.OutboundGroups()
	if len(groups) != 1 || groups[0].Resolved != fmt.Sprintf("node_%d", want.ID) {
		t.Fatalf("expected live node %d, got %+v", want.ID, groups)
	}
	disk, err := store.Open(s.dataDir)
	if err != nil {
		t.Fatal(err)
	}
	saved := disk.PolicyGroups()
	if len(saved) != 1 || saved[0].Selected != fmt.Sprintf("node:%d", want.ID) {
		t.Fatalf("expected persisted node %d, got %+v", want.ID, saved)
	}
}

func TestPolicySelectionEditAndRestart(t *testing.T) {
	s, pg, first, second := newPolicySelectionServer(t, "")
	save := func(filter string) error {
		pg.IncludeRegex = filter
		data, err := json.Marshal(map[string]any{"group": pg})
		if err != nil {
			t.Fatal(err)
		}
		_, err = s.dispatch("policy/save", data)
		return err
	}
	for _, running := range []bool{false, true} {
		if running {
			if err := s.startCore(); err != nil {
				t.Fatal(err)
			}
		}
		before := s.runtimeGen
		if err := save("^HK-"); err == nil || !strings.Contains(err.Error(), "no selectable proxy node") {
			t.Fatalf("running=%v: expected rejection, got %v", running, err)
		}
		if s.runtimeGen != before || s.store.PolicyGroups()[0].IncludeRegex != "" {
			t.Fatal("rejected edit changed the runtime or the saved filter")
		}
	}
	checkPolicySelection(t, s, first)
	if err := save("^JP-"); err != nil {
		t.Fatal(err)
	}
	checkPolicySelection(t, s, second)
	if err := s.stopCore(); err != nil {
		t.Fatal(err)
	}
	if err := s.startCore(); err != nil {
		t.Fatal(err)
	}
	checkPolicySelection(t, s, second)
}

func TestPolicySelectionBackgroundRefresh(t *testing.T) {
	sub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "proxies:\n  - {name: B-1, type: socks5, server: 127.0.0.1, port: 1091}\n")
	}))
	defer sub.Close()

	for _, exclude := range []string{"", "^B-"} {
		t.Run("exclude="+exclude, func(t *testing.T) {
			s, pg, first, second := newPolicySelectionServer(t, exclude)
			background, err := s.store.CreateGroup(model.ProxyGroup{
				Name: "B", Type: model.GroupSubscription, SubscriptionUrl: sub.URL, ImportMode: "NODES_ONLY",
			})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.startCore(); err != nil {
				t.Fatal(err)
			}
			// A manual policy selection can differ from the global profile.
			data, err := json.Marshal(map[string]any{
				"groupTag":   pg.Tag,
				"targetTag":  fmt.Sprintf("node_%d", second.ID),
				"subGroupId": first.GroupID,
			})
			if err != nil {
				t.Fatal(err)
			}
			if _, err := s.dispatch("policy/select", data); err != nil {
				t.Fatal(err)
			}
			checkPolicySelection(t, s, second)
			if _, err := s.refreshSubscriptionGroup(background); err != nil {
				t.Fatal(err)
			}
			checkPolicySelection(t, s, second)
			if st := s.store.Settings(); st.SelectedGroupId != first.GroupID || st.SelectedProfileId != first.ID {
				t.Fatal("background refresh changed the active subscription or global profile")
			}
		})
	}
}

func TestConcurrentPolicySelectionSnapshot(t *testing.T) {
	s, pg, first, second := newPolicySelectionServer(t, "")
	s.store.SetOnMutate(func() { s.stateRev.Add(1) })
	if err := s.startCore(); err != nil {
		t.Fatal(err)
	}
	generation := s.runtimeGen
	const n = 12
	results := make(chan uint64, n)
	for i := range n {
		id := []int64{first.ID, second.ID}[i%2]
		go func() {
			tag := fmt.Sprintf("node_%d", id)
			raw, _ := json.Marshal(map[string]any{"groupTag": pg.Tag, "targetTag": tag, "subGroupId": first.GroupID})
			v, err := s.dispatch("policy/select", raw)
			if err != nil {
				t.Error(err)
				results <- 0
				return
			}
			snap := v.(model.StateSnapshot)
			if len(snap.RuntimeGroups) != 1 || snap.RuntimeGroups[0].Selected != tag || len(snap.PolicyGroups) != 1 || snap.PolicyGroups[0].Selected != fmt.Sprintf("node:%d", id) || snap.SnapshotRevision != snap.Status.StatusRevision {
				t.Error("selection crossed snapshot revisions")
			}
			results <- snap.SnapshotRevision
		}()
	}
	seen := make(map[uint64]bool, n)
	for range n {
		rev := <-results
		if rev == 0 || seen[rev] {
			t.Errorf("unexpected snapshot revision %d", rev)
		}
		seen[rev] = true
	}
	if s.runtimeGen != generation {
		t.Error("same-group selection restarted the core")
	}
}

func BenchmarkPolicy1500x20(b *testing.B) {
	s, _, first, second := newPolicySelectionServer(b, "")
	extra := make([]model.ProxyProfile, 1498)
	for i := range extra {
		extra[i] = model.ProxyProfile{Name: fmt.Sprintf("edge-%d", i), Protocol: first.Protocol, Config: first.Config}
	}
	if _, err := s.store.AddProfiles(first.GroupID, extra); err != nil {
		b.Fatal(err)
	}
	for i := range 19 {
		if _, err := s.store.SavePolicyGroup(model.PolicyGroup{Tag: fmt.Sprintf("group-%d", i), Type: "selector", IncludeAllNodes: true, SourceGroupIds: []int64{-1}, IncludeRegex: ".+", ExcludeRegex: "expired"}); err != nil {
			b.Fatal(err)
		}
	}
	s.store.SetOnMutate(func() { s.stateRev.Add(1) })
	if err := s.startCore(); err != nil {
		b.Fatal(err)
	}
	gen := s.runtimeGen
	b.Run("StateSnapshot", func(b *testing.B) {
		for b.Loop() {
			snap := s.stateSnapshot()
			if len(snap.Profiles) != 1500 || len(snap.RuntimeGroups) != 20 {
				b.Fatal(len(snap.Profiles), len(snap.RuntimeGroups))
			}
		}
	})
	b.Run("Select", func(b *testing.B) {
		ids := []int64{first.ID, second.ID}
		i := 0
		for b.Loop() {
			i++
			raw, _ := json.Marshal(map[string]any{"groupTag": "Main", "targetTag": fmt.Sprintf("node_%d", ids[i%2]), "subGroupId": first.GroupID})
			before := s.stateRev.Load()
			value, err := s.dispatch("policy/select", raw)
			if err != nil {
				b.Fatal(err)
			}
			if s.runtimeGen != gen || value.(model.StateSnapshot).SnapshotRevision <= before {
				b.Fatal("unexpected restart or stale revision")
			}
		}
	})
}

func TestClearLatenciesLiveHistory(t *testing.T) {
	s, pg, first, _ := newPolicySelectionServer(t, "")
	other, err := s.store.CreateGroup(model.ProxyGroup{Name: "Other", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	foreign, err := s.store.SaveProfile(model.ProxyProfile{Name: "Other", GroupID: other.ID, Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "node.invalid", ServerPort: 1080}})
	if err != nil {
		t.Fatal(err)
	}
	pg.MemberRefs = append(pg.MemberRefs, fmt.Sprintf("node:%d", foreign.ID))
	if _, err = s.store.SavePolicyGroup(pg); err != nil {
		t.Fatal(err)
	}
	if err = s.startCore(); err != nil {
		t.Fatal(err)
	}
	tag := func(id int64) string { return fmt.Sprintf("node_%d", id) }
	for _, id := range []int64{first.ID, foreign.ID} {
		if err = s.store.UpdateProfileLatency(id, 27); err != nil {
			t.Fatal(err)
		}
		s.engine.SetOutboundDelay(tag(id), 27)
	}
	if groups := s.engine.OutboundGroups(); len(groups) != 1 || groups[0].DelayMs != 27 || groups[0].Delays[tag(foreign.ID)] != 27 {
		t.Fatal("fixture missing history")
	}
	if _, err := s.dispatch("profiles/clearLatencies", json.RawMessage("{\"groupId\":\"invalid\"}")); err == nil {
		t.Fatal("invalid scope cleared all latencies")
	}
	for _, gid := range []int64{first.GroupID, 0} {
		raw, _ := json.Marshal(map[string]any{"groupId": gid})
		res, err := s.dispatch("profiles/clearLatencies", raw)
		if err != nil {
			t.Fatal(err)
		}
		snap := res.(model.StateSnapshot)
		for _, p := range snap.Profiles {
			want := -1
			if gid > 0 && p.ID == foreign.ID {
				want = 27
			}
			if p.LatencyMs != want {
				t.Error("profile latency scope mismatch")
			}
		}
		live := snap.RuntimeGroups[0]
		if _, exists := live.Delays[tag(first.ID)]; exists || live.DelayMs != -1 {
			t.Error("live history restored a cleared latency")
		}
		if _, exists := live.Delays[tag(foreign.ID)]; exists != (gid > 0) {
			t.Error("wrong scope for other subscription")
		}
	}
}

func TestGlobalModeValidatesOverrideSaveAndSubscriptionRefresh(t *testing.T) {
	s, _, first, second := newPolicySelectionServer(t, "")
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "GLOBAL"
	}); err != nil {
		t.Fatal(err)
	}

	saveOverride := func(ov string) error {
		cur := s.store.Settings()
		cur.OverrideJson = ov
		raw, err := json.Marshal(map[string]any{"settings": cur})
		if err != nil {
			t.Fatal(err)
		}
		_, err = s.dispatch("settings/update", raw)
		return err
	}

	// Saving an override with a broken node ref while in GLOBAL mode must still fail RULE-mode validation.
	if err := saveOverride(`{"enabled":true,"appendRules":["MATCH,node:999"]}`); err == nil {
		t.Fatal("expected invalid override node ref to be rejected even in GLOBAL mode")
	}
	if s.store.Settings().OverrideJson != "" {
		t.Fatalf("rejected override mutated settings: %q", s.store.Settings().OverrideJson)
	}

	// Valid override referencing second node succeeds in GLOBAL mode.
	validOv := fmt.Sprintf(`{"enabled":true,"appendRules":["MATCH,node:%d"]}`, second.ID)
	if err := saveOverride(validOv); err != nil {
		t.Fatalf("expected valid override to save in GLOBAL mode, got %v", err)
	}

	// Refreshing subscription when the airport drops the override-pinned node must succeed
	// (never permanently bricking future refreshes), while runtime RULE compilation degrades
	// the orphaned MATCH,node:<id> rule fail-closed to "block" with a warning and preserves
	// the original override text for user inspection/recovery.
	sub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "proxies:\n  - {name: US-1, type: socks5, server: 127.0.0.1, port: 1080}\n")
	}))
	defer sub.Close()

	grp, ok := s.store.GetGroup(first.GroupID)
	if !ok {
		t.Fatal("missing group")
	}
	grp.Type = model.GroupSubscription
	grp.SubscriptionUrl = sub.URL
	grp.ImportMode = "NODES_ONLY"
	grp, err := s.store.UpdateGroup(grp)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.refreshSubscriptionGroup(grp); err != nil {
		t.Fatalf("subscription refresh must survive airport deleting an override-pinned node: %v", err)
	}
	if s.store.Settings().OverrideJson != validOv {
		t.Fatalf("expected original overrideJson preserved for recovery, got %q", s.store.Settings().OverrideJson)
	}
	ruleSt := s.store.Settings()
	ruleSt.OutboundMode = "RULE"
	built, err := s.buildRuntimeFromStore(s.store, s.store.Profiles()[0].ID, ruleSt, ruleSt.OverrideJson)
	if err != nil {
		t.Fatalf("runtime build with orphaned override node must fail-closed to block, got err: %v", err)
	}
	var parsed map[string]any
	if err := json.Unmarshal([]byte(built.ConfigJSON), &parsed); err != nil {
		t.Fatal(err)
	}
	routeObj, _ := parsed["route"].(map[string]any)
	rulesList, _ := routeObj["rules"].([]any)
	var lastRule map[string]any
	if len(rulesList) > 0 {
		lastRule, _ = rulesList[len(rulesList)-1].(map[string]any)
	}
	if lastRule == nil || lastRule["action"] != "reject" {
		t.Fatalf("expected orphaned override MATCH node to degrade fail-closed to reject catch-all rule, got lastRule=%+v final=%v", lastRule, routeObj["final"])
	}
	if !strings.Contains(strings.Join(built.Warnings, "\n"), "blocked until updated") {
		t.Fatalf("expected clear warning about blocked override node, got %v", built.Warnings)
	}
}

func TestPolicyRuleTransaction(t *testing.T) {
	for _, running := range []bool{false, true} {
		t.Run(fmt.Sprintf("running=%t", running), func(t *testing.T) {
			testPolicyRuleTransaction(t, running)
		})
	}
}

func testPolicyRuleTransaction(t *testing.T, running bool) {
	s, pg, _, _ := newPolicySelectionServer(t, "")
	add := func(ob string) model.RoutingRule {
		r, err := s.store.SaveRule(model.RoutingRule{Outbound: ob, Domains: "rule.example", Enabled: true})
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	a, b, other := add("pg:Main"), add("direct"), add("proxy")
	if running {
		if err := s.startCore(); err != nil {
			t.Fatal(err)
		}
	}
	before := s.runtimeGen
	pg.Tag = "PROXY"
	pg.MemberRefs = []string{"DIRECT", "direct", "Reject", "BLOCK"}
	edits := []store.PolicyRuleEdit{
		{ID: a.ID, ProfileID: a.ProfileID, ExpectedOutbound: a.Outbound},
		{ID: b.ID, ProfileID: b.ProfileID, ExpectedOutbound: "stale", Bind: true},
	}
	save := func() error {
		data, err := json.Marshal(map[string]any{"group": pg, "edits": edits})
		if err != nil {
			t.Fatal(err)
		}
		_, err = s.dispatch("policy/saveWithRules", data)
		return err
	}
	check := func(tag, first, second string) {
		t.Helper()
		disk, err := store.Open(s.dataDir)
		if err != nil {
			t.Fatal(err)
		}
		for _, view := range []*store.Store{s.store, disk} {
			if got := view.PolicyGroups()[0].Tag; got != tag {
				t.Fatalf("group %q", got)
			}
			got := map[int64]string{}
			for _, r := range view.Rules() {
				got[r.ID] = r.Outbound
			}
			if got[a.ID] != first || got[b.ID] != second || got[other.ID] != "proxy" {
				t.Fatalf("partial binding: %v", got)
			}
		}
	}
	if save() == nil {
		t.Fatal("accepted stale second rule")
	}
	check("Main", "pg:Main", "direct")
	edits[1].ExpectedOutbound = b.Outbound
	edits[1].ProfileID = "other"
	if save() == nil {
		t.Fatal("accepted wrong profile")
	}
	check("Main", "pg:Main", "direct")
	edits[1].ProfileID = b.ProfileID
	pg.IncludeRegex = "^Nonexistent$"
	if save() == nil {
		t.Fatal("accepted missing selected node")
	}
	check("Main", "pg:Main", "direct")
	if s.runtimeGen != before {
		t.Fatal("a rejected transaction reloaded the runtime")
	}
	pg.IncludeRegex = ""
	if err := save(); err != nil {
		t.Fatal(err)
	}
	check("PROXY", "proxy", "pg:PROXY")
	if running && s.runtimeGen != before+1 {
		t.Fatal("group and both edits must publish in a single runtime generation")
	}
	if got := fmt.Sprint(s.store.PolicyGroups()[0].MemberRefs); got != "[direct block]" {
		t.Fatal(got)
	}
}
