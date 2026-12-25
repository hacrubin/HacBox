package rpc

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func TestAgentFullConfigRefresh(t *testing.T) {
	s := newTestRPCServer(t)
	var version atomic.Int32
	var rejectSecond atomic.Bool
	var downgrade atomic.Bool
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path == "/second" && rejectSecond.Load() {
			io.WriteString(w, `proxies:
  - {name: Entry, type: socks5, server: entry.example, port: 1080}
proxy-groups:
  - {name: Pick, type: select, proxies: [Pick]}
`)
			return
		}
		fmt.Fprintf(w, `proxies:
  - {name: Entry, type: socks5, server: entry.example, port: 1080}
  - {name: Exit, type: socks5, server: exit.example, port: %d, dialer-proxy: Entry}
`, 1081+version.Load())
		if downgrade.Load() {
			return
		}
		io.WriteString(w, `proxy-groups:
  - {name: Pick, type: select, proxies: [Exit, Entry]}
hosts:
  static.example: 192.0.2.3
rules:
  - DOMAIN,service.example,Pick
  - MATCH,Pick
`)
	}))
	t.Cleanup(server.Close)
	if _, err := s.importSubscriptionURLWithOptions(server.URL+"/first", "First", "FULL_CONFIG", "", false, 24); err != nil {
		t.Fatal(err)
	}
	first := s.store.Settings().SelectedGroupId
	if _, err := s.store.SaveRule(model.RoutingRule{Name: "Manual", Enabled: true, Domains: "manual.example", OriginGroupId: first, UserManaged: true, Outbound: "direct"}); err != nil {
		t.Fatal(err)
	}
	s.traffic = store.OpenTrafficStore(t.TempDir())
	now := time.Now()
	firstNode := s.groupProfiles(first)[0].ID
	s.traffic.Record(now, []model.AppTrafficDelta{{ProfileID: firstNode, ProxyDown: 80}})
	before := s.store.Snapshot()
	version.Store(1)
	params := agentParams{GroupID: first, DryRun: true}
	if _, err := s.agentWrite(nil, "agent/subscription/refresh", "admin", params); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(before, s.store.Snapshot()) || len(s.history().IDs()) != 0 {
		t.Fatal("preview committed changes")
	}
	params.DryRun = false
	if _, err := s.agentWrite(nil, "agent/subscription/refresh", "admin", params); err != nil {
		t.Fatal(err)
	}
	check := func(groupID int64, port int) {
		t.Helper()
		profiles := s.groupProfiles(groupID)
		if len(profiles) != 2 || profiles[1].Config.ServerPort != port || profiles[1].Config.DetourRef != "node:"+formatID(profiles[0].ID) {
			t.Fatal("detour not remapped")
		}
		policies, owned := s.store.EffectivePolicyGroupsForSub(groupID)
		if !owned || len(policies) != 1 || policies[0].Tag != "Pick" || len(policies[0].MemberRefs) != 2 || policies[0].MemberRefs[0] != "node:"+formatID(profiles[1].ID) {
			t.Fatal("policy not remapped")
		}
		group, ok := s.store.GetGroup(groupID)
		if !ok || group.ImportMode != "FULL_CONFIG" || !strings.Contains(group.HostsJson, "static.example") {
			t.Fatal("lost imported hosts")
		}
		rules, _ := s.store.EffectiveRoutingForGroup(groupID, true, "")
		manual, imported := false, false
		for _, rule := range rules {
			manual = manual || rule.UserManaged && rule.Name == "Manual"
			imported = imported || rule.Domains == "service.example" && rule.Outbound == "pg:Pick"
		}
		if !imported || groupID == first && !manual {
			t.Fatal("lost routing rules")
		}
	}
	check(first, 1082)
	if _, err := s.importSubscriptionURLWithOptions(server.URL+"/second", "Second", "FULL_CONFIG", "", false, 24); err != nil {
		t.Fatal(err)
	}
	second := s.store.Settings().SelectedGroupId
	if first == second {
		t.Fatal("missing second subscription")
	}
	version.Store(2)
	rejectSecond.Store(true)
	secondBefore := s.groupProfiles(second)
	partial, err := s.agentWrite(nil, "agent/subscription/refreshAll", "admin", agentParams{})
	if err != nil {
		t.Fatal(err)
	}
	counts := partial.(map[string]any)
	if counts["updated"] != 1 || counts["failed"] != 1 || counts["success"] != true || counts["partial"] != true {
		t.Fatalf("expected one committed and one rejected subscription, got %v", counts)
	}
	check(first, 1083)
	check(second, 1082)
	if !reflect.DeepEqual(secondBefore, s.groupProfiles(second)) {
		t.Fatal("rejected subscription lost its previous profiles")
	}
	if _, err := s.agentWrite(nil, "agent/rollback/apply", "admin", agentParams{SnapshotID: counts["snapshotId"].(string)}); err != nil {
		t.Fatal(err)
	}
	check(first, 1082)
	check(second, 1082)
	before = s.store.Snapshot()
	rejectSecond.Store(false)
	downgrade.Store(true)
	if _, err := s.agentWrite(nil, "agent/subscription/refresh", "admin", params); err == nil || !reflect.DeepEqual(before, s.store.Snapshot()) {
		t.Fatal("accepted topology downgrade")
	}
	downgrade.Store(false)
	requests.Store(0)
	beforeRefresh := s.groupProfiles(first)[0].ID
	secondNode := s.groupProfiles(second)[0].ID
	s.traffic.Record(now, []model.AppTrafficDelta{{ProfileID: secondNode, ProxyDown: 20}})
	result, err := s.agentWrite(nil, "agent/subscription/refreshAll", "admin", agentParams{})
	if err != nil {
		t.Fatal(err)
	}
	if requests.Load() != 2 {
		t.Fatal("unexpected refetch during staging")
	}
	check(first, 1083)
	check(second, 1083)
	checkTraffic := func(firstID, secondID int64) {
		t.Helper()
		nodes := s.traffic.Query("day", now).Nodes
		if len(nodes) != 2 || nodes[firstID].RxBytes != 80 || nodes[secondID].RxBytes != 20 {
			t.Fatal("traffic not remapped by group")
		}
	}
	checkTraffic(s.groupProfiles(first)[0].ID, s.groupProfiles(second)[0].ID)
	snapshotID := result.(map[string]any)["snapshotId"].(string)
	if _, err := s.agentWrite(nil, "agent/rollback/apply", "admin", agentParams{SnapshotID: snapshotID}); err != nil {
		t.Fatal(err)
	}
	check(first, 1082)
	check(second, 1082)
	checkTraffic(beforeRefresh, secondNode)
}

func TestAgentFullRefreshProviderFailurePreservesState(t *testing.T) {
	s := newTestRPCServer(t)
	var reject atomic.Bool
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if reject.Load() {
			http.Error(w, "unavailable", http.StatusServiceUnavailable)
			return
		}
		io.WriteString(w, "proxies:\n  - {name: Provider, type: socks5, server: service.example, port: 1080}\n")
	}))
	t.Cleanup(provider.Close)
	source := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprintf(w, "proxy-providers:\n  remote: {type: http, url: %s}\nproxy-groups:\n  - {name: Pick, type: select, use: [remote]}\nrules:\n  - MATCH,Pick\n", provider.URL)
	}))
	t.Cleanup(source.Close)
	if _, err := s.importSubscriptionURLWithOptions(source.URL, "Preview", "FULL_CONFIG", "", false, 24); err != nil {
		t.Fatal(err)
	}
	before := s.store.Snapshot()
	p := agentParams{GroupID: before.Settings.SelectedGroupId, DryRun: true}
	if _, err := s.agentWrite(nil, "agent/subscription/refresh", "admin", p); err != nil {
		t.Fatal(err)
	}
	reject.Store(true)
	p.DryRun = false
	if _, err := s.agentWrite(nil, "agent/subscription/refresh", "admin", p); err == nil || !reflect.DeepEqual(before, s.store.Snapshot()) || len(s.history().IDs()) != 0 {
		t.Fatal("provider failure did not preserve local state")
	}
}

func TestAgentNodesRefreshProtectsActiveSelector(t *testing.T) {
	for _, exclude := range []string{"", "^New-"} {
		t.Run("exclude="+exclude, func(t *testing.T) {
			s, _, first, _ := newPolicySelectionServer(t, exclude)
			g, ok := s.store.GetGroup(first.GroupID)
			if !ok {
				t.Fatal("missing source group")
			}
			g.Type = model.GroupSubscription
			g.ImportMode = "NODES_ONLY"
			g, err := s.store.UpdateGroup(g)
			if err != nil {
				t.Fatal(err)
			}
			before := s.store.Snapshot()
			view, _ := s.store.PrepareSubscription()
			if err := s.applyAgentImports(view, []agentImport{{group: g, nodes: s.groupProfiles(g.ID)}}); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(view.Snapshot(), before) {
				t.Fatal("unchanged subscription replaced existing IDs")
			}
			replacement := model.ProxyProfile{Name: "New-1", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "example.test", ServerPort: 1080}}
			err = s.applyAgentImports(view, []agentImport{{group: g, nodes: []model.ProxyProfile{replacement}}})
			if exclude != "" {
				if err == nil {
					t.Fatal("allowed silent direct fallback")
				}
			} else {
				if err != nil {
					t.Fatal(err)
				}
				if got := view.PolicyGroups()[0].Selected; got != "node:"+formatID(view.Profiles()[0].ID) {
					t.Fatalf("selector still points at retired node: %q", got)
				}
			}
			if !reflect.DeepEqual(s.store.Snapshot(), before) {
				t.Fatal("staging changed the live store")
			}
		})
	}
}
