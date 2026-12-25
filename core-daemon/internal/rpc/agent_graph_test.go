package rpc

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestAgentGraphLifecycle(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	const nodes = `{"outbounds":[{"type":"socks","tag":"first","server":"192.0.2.1","server_port":8001},{"type":"socks","tag":"second","server":"192.0.2.2","server_port":8002}]}`
	c.call(t, "agent/subscription/importText", map[string]any{"groupName": "demo", "text": nodes}, 0)
	profiles := s.store.Profiles()
	if len(profiles) != 2 {
		t.Fatal("import failed")
	}
	gid := profiles[0].GroupID
	first, second := formatID(profiles[0].ID), formatID(profiles[1].ID)
	setAgent(t, s, true, "control")
	c = loginAgent(t, s)
	c.call(t, "agent/override/set", map[string]any{"jsonMergePatch": "{}", "dryRun": true}, -32003)
	c.call(t, "agent/core/stop", map[string]bool{"dryRun": true}, -32003)
	hops := map[string]any{"groupId": gid, "name": "chain", "hops": []string{"node:" + first, "node:" + second}, "dryRun": true}
	c.call(t, "agent/nodes/chainSave", hops, 0)
	if len(s.store.Profiles()) != 2 {
		t.Fatal("preview wrote profiles")
	}
	delete(hops, "dryRun")
	c.call(t, "agent/nodes/chainSave", hops, 0)
	rows := c.call(t, "agent/nodes/list", nil, 0)
	if !bytes.Contains(rows, []byte(`"isChain":true`)) || bytes.Contains(rows, []byte("server")) || bytes.Contains(rows, []byte("192.0.")) {
		t.Fatal("unsafe node projection")
	}
	c.call(t, "agent/nodes/detourSet", map[string]string{"id": first, "detour": "node:" + first}, -32005)
	c.call(t, "agent/rollback/apply", nil, 0)
	if len(s.store.Profiles()) != 2 {
		t.Fatal("chain rollback failed")
	}
	for _, ref := range []string{"proxy", "PROXY"} {
		c.call(t, "agent/policy/save", map[string]any{"tag": "bad-alias", "memberRefs": []string{ref}}, -32602)
	}
	c.call(t, "agent/policy/save", map[string]any{"tag": "empty-manual", "type": "selector"}, -32602)
	c.call(t, "agent/policy/save", map[string]any{"tag": "empty-manual-blank", "includeAllNodes": false, "memberRefs": []string{"   "}}, -32602)
	c.call(t, "agent/policy/save", map[string]any{"tag": "empty-manual-explicit", "includeAllNodes": false, "sourceGroupIds": []int64{}, "memberRefs": []string{}}, -32602)
	c.call(t, "agent/policy/save", map[string]any{"tag": "demo", "memberRefs": []string{"node:" + first}}, 0)
	var id int64
	for _, g := range s.store.PolicyGroups() {
		if g.Tag == "demo" {
			id = g.ID
		}
	}
	if id == 0 {
		t.Fatal("missing policy")
	}
	c.call(t, "agent/policy/save", map[string]any{"id": formatID(id), "tag": "demo", "includeRegex": "["}, -32005)
	c.call(t, "agent/policy/delete", map[string]string{"id": formatID(id)}, 0)
	warning := c.call(t, "agent/override/set", map[string]any{"enabled": true, "prependRules": []string{"INVALID,example.test,direct"}, "dryRun": true}, 0)
	if bytes.Contains(warning, []byte("example.test")) || !bytes.Contains(warning, []byte("ignored")) {
		t.Fatal("unsafe or missing warning")
	}
	c.call(t, "agent/override/set", map[string]any{"enabled": true, "prependRules": []string{"DOMAIN,example.test,direct"}}, 0)
	if !bytes.Contains(c.call(t, "agent/override/preview", nil, 0), []byte(`"valid":true`)) {
		t.Fatal("override invalid")
	}
	c.call(t, "agent/rollback/apply", nil, 0)
	if bytes.Contains(c.call(t, "agent/override/get", nil, 0), []byte("example.test")) {
		t.Fatal("override rollback failed")
	}
	c.call(t, "agent/settings/update", map[string]any{"settings": map[string]string{"localDnsDomainSuffixes": "example.test", "bypassLanCidrs": "192.0.2.0/24"}}, 0)
	c.call(t, "agent/rollback/apply", nil, 0)
	if s.store.Settings().LocalDnsDomainSuffixes != "" || s.store.Settings().BypassLanCidrs != "" {
		t.Fatal("rollback lost empty fields")
	}
	for _, tab := range []string{"apps", "domains", "nodes", "summary"} {
		data := c.call(t, "agent/diag/trafficStats", map[string]any{"period": "day", "tab": tab, "limit": 1}, 0)
		if !bytes.Contains(data, []byte("totalBytes")) {
			t.Fatal("traffic projection")
		}
	}
	c.call(t, "agent/diag/trafficStats", map[string]any{"period": "day", "limit": 51}, -32602)
}

func TestAgentRemoteEntryLifecycle(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`)
	}))
	defer srv.Close()
	p := map[string]string{"tag": "demo", "format": "source", "name": "demo", "url": srv.URL}
	res := c.call(t, "agent/ruleset/add", p, 0)
	var receipt struct{ SnapshotID string }
	if json.Unmarshal(res, &receipt) != nil || receipt.SnapshotID == "" || !s.rules.BackupLocalFiles("demo").HasJson {
		t.Fatal("add")
	}
	c.call(t, "agent/rollback/apply", map[string]string{"snapshotId": receipt.SnapshotID}, 0)
	if len(s.store.CustomRuleSets()) != 0 || s.rules.BackupLocalFiles("demo").HasJson {
		t.Fatal("restore added entry")
	}
	c.call(t, "agent/ruleset/add", p, 0)
	c.call(t, "agent/ruleset/delete", map[string]string{"tag": "demo"}, 0)
	if len(s.store.CustomRuleSets()) != 0 || s.rules.BackupLocalFiles("demo").HasJson {
		t.Fatal("delete")
	}
	c.call(t, "agent/rollback/apply", nil, 0)
	if len(s.store.CustomRuleSets()) != 1 || !s.rules.BackupLocalFiles("demo").HasJson {
		t.Fatal("restore deleted entry")
	}
}
func TestAgentScopedUndoAndRefresh(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"outbounds":[{"type":"socks","tag":"demo","server":"192.0.2.1","server_port":8001}]}`)
	}))
	defer srv.Close()
	receipt := c.call(t, "agent/subscription/add", map[string]any{"name": "demo", "url": srv.URL, "autoUpdate": true, "intervalHours": 12, "importMode": "NODES_ONLY"}, 0)
	id := s.store.Profiles()[0].GroupID
	var added struct{ ID, GroupID int64 }
	if json.Unmarshal(receipt, &added) != nil || added.ID != id || added.GroupID != id {
		t.Fatal("missing subscription group ID")
	}
	g, ok := s.store.GetGroup(id)
	if !ok || !g.AutoUpdate || g.AutoUpdateIntervalHr != 12 || bytes.Contains(c.call(t, "agent/groups/list", nil, 0), []byte(srv.URL)) {
		t.Fatal("subscription projection")
	}
	setAgent(t, s, true, "control")
	c = loginAgent(t, s)
	var row struct{ ID string }
	if json.Unmarshal(c.call(t, "agent/routing/profileCreate", map[string]string{"name": "test"}, 0), &row) != nil || row.ID == "" {
		t.Fatal("profile id")
	}
	c.call(t, "agent/routing/profileBind", map[string]any{"groupId": id, "profile": row.ID}, 0)
	g, _ = s.store.GetGroup(id)
	if g.RoutingProfileID != row.ID {
		t.Fatal("binding")
	}
	g.SubscriptionUrl = "https://example.test/next"
	if _, err := s.store.UpdateGroup(g); err != nil {
		t.Fatal(err)
	}
	c.call(t, "agent/rollback/apply", nil, 0)
	g, _ = s.store.GetGroup(id)
	if g.RoutingProfileID != "" || g.SubscriptionUrl != "https://example.test/next" {
		t.Fatal("undo overwrote group source")
	}
	c.call(t, "agent/routing/profileDelete", map[string]string{"profile": row.ID}, 0)
	c.call(t, "agent/routing/ruleSave", map[string]string{"matchType": "domain", "value": "example.test", "outbound": "direct"}, 0)
	for _, r := range s.store.Rules() {
		if r.Domains == "example.test" {
			c.call(t, "agent/routing/ruleEdit", map[string]any{"id": formatID(r.ID), "enabled": false, "name": "edited"}, 0)
			for _, next := range s.store.Rules() {
				if next.ID == r.ID && next.Name == "edited" && !next.Enabled && next.OrderIndex == r.OrderIndex && next.Domains == r.Domains {
					return
				}
			}
		}
	}
	t.Fatal("rule edit lost scope or position")
}

func TestRemoveFailedOnlyBlocksRetestedTargets(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	c.call(t, "agent/subscription/importText", map[string]any{"groupName": "demo", "text": `{"outbounds":[{"type":"socks","tag":"first","server":"192.0.2.1","server_port":8001},{"type":"socks","tag":"second","server":"192.0.2.2","server_port":8002}]}`}, 0)
	rows := s.store.Profiles()
	if len(rows) != 2 || !s.store.SetProbeLatency(rows[1], 0) || !s.store.SetProbeLatency(rows[0], 42) {
		t.Fatal("fixture")
	}
	args := map[string]any{"groupId": rows[1].GroupID, "dryRun": true}
	releaseOne := s.trackURLTests([]int64{rows[0].ID})
	defer releaseOne()
	c.call(t, "agent/nodes/removeFailed", args, 0)
	releaseTwo := s.trackURLTests([]int64{rows[1].ID})
	releaseConcurrent := s.trackURLTests([]int64{rows[1].ID})
	c.call(t, "agent/nodes/removeFailed", args, -32013)
	releaseTwo()
	c.call(t, "agent/nodes/removeFailed", args, -32013)
	releaseConcurrent()
	delete(args, "dryRun")
	c.call(t, "agent/nodes/removeFailed", args, 0)
	if _, ok := s.store.GetProfile(rows[1].ID); ok {
		t.Fatal("timed-out row retained")
	}
	leaves := probeGroupLeaves([]model.OutboundGroupSnapshot{
		{Tag: "outer", All: []string{"inner", "direct", "node_2"}},
		{Tag: "inner", All: []string{"outer", "node_2", "block"}},
		{Tag: "other", All: []string{"node_3"}},
	}, "outer")
	if len(leaves) != 1 || leaves[0] != "node_2" {
		t.Fatal(leaves)
	}
}

func TestAgentPolicyRenameAndRollback(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	const nodes = `{"outbounds":[{"type":"socks","tag":"alpha","server":"192.0.2.1","server_port":8001},{"type":"socks","tag":"beta","server":"192.0.2.2","server_port":8002}]}`
	raw := c.call(t, "agent/subscription/importText", map[string]any{"groupName": "demo", "text": nodes}, 0)
	var receipt struct{ ID, GroupID int64 }
	if json.Unmarshal(raw, &receipt) != nil || receipt.ID == 0 || receipt.ID != receipt.GroupID {
		t.Fatal("missing group ID")
	}
	rows := s.store.Profiles()
	if len(rows) != 2 {
		t.Fatal("import")
	}
	setAgent(t, s, true, "control")
	c = loginAgent(t, s)
	raw = c.call(t, "agent/policy/save", map[string]any{"tag": "demo", "memberRefs": []string{"node:" + formatID(rows[0].ID)}}, 0)
	var policy struct{ ID int64 }
	if json.Unmarshal(raw, &policy) != nil || policy.ID == 0 {
		t.Fatal("missing policy ID")
	}
	id := formatID(policy.ID)
	c.call(t, "agent/nodes/detourSet", map[string]any{"id": formatID(rows[1].ID), "detour": "pg:demo"}, 0)
	check := func(want string) {
		t.Helper()
		p, ok := s.store.GetProfile(rows[1].ID)
		if !ok || p.Config.DetourRef != want {
			t.Fatalf("detour %q, want %q", p.Config.DetourRef, want)
		}
	}
	c.call(t, "agent/policy/save", map[string]any{"id": id, "tag": "next", "dryRun": true}, 0)
	check("pg:demo")
	c.call(t, "agent/policy/save", map[string]any{"id": id, "tag": "next"}, 0)
	check("pg:next")
	c.call(t, "agent/rollback/apply", nil, 0)
	check("pg:demo")
	c.call(t, "agent/nodes/detourSet", map[string]any{"id": formatID(rows[1].ID), "detour": ""}, 0)
	setRules := func(raw string) {
		t.Helper()
		if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.PolicyGroupsEnabled = true; st.OverrideJson = raw }); err != nil {
			t.Fatal(err)
		}
	}
	setRules(`{"enabled":true,"appendRules":["DOMAIN-REGEX,^[a-z]{2,4}$,pg:demo"]}`)
	c.call(t, "agent/policy/save", map[string]any{"id": id, "tag": "next"}, -32005)
	c.call(t, "agent/policy/delete", map[string]any{"id": id}, -32005)
	setRules(`{"enabled":true,"appendNodeGroups":null,"prependRules":null,"appendRules":["# note,demo","DOMAIN-KEYWORD,demo,DIRECT"]}`)
	c.call(t, "agent/policy/delete", map[string]any{"id": id}, 0)
}

func TestAgentPolicyMemberRoundTrip(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	c.call(t, "agent/policy/save", map[string]any{"tag": "canonical", "memberRefs": []string{"DIRECT", "direct", "Reject", "block"}}, 0)
	for _, pg := range s.store.PolicyGroups() {
		if pg.Tag != "canonical" {
			continue
		}
		if got := fmt.Sprint(pg.MemberRefs); got != "[direct block]" {
			t.Fatal(got)
		}
		c.call(t, "agent/policy/save", map[string]any{"id": formatID(pg.ID), "tag": pg.Tag, "hidden": true}, 0)
		for _, saved := range s.store.PolicyGroups() {
			if saved.ID == pg.ID && saved.Hidden && fmt.Sprint(saved.MemberRefs) == "[direct block]" {
				return
			}
		}
		t.Fatal("partial edit lost canonical members")
	}
	t.Fatal("missing policy")
}
