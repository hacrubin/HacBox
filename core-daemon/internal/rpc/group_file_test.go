package rpc

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-shared/subscription"
)

const groupFileFixture = `proxies:
  - {name: Alpha, type: socks5, server: example.test, port: 1080}
proxy-groups:
  - {name: Pick, type: select, proxies: [Alpha, DIRECT]}
rules:
  - DOMAIN-SUFFIX,example.test,Pick
`

func fileCall(t *testing.T, s *Server, method string, params any) map[string]any {
	t.Helper()
	raw, err := json.Marshal(params)
	if err != nil {
		t.Fatal(err)
	}
	res, err := s.dispatch(method, raw)
	if err != nil {
		t.Fatal(err)
	}
	return res.(map[string]any)
}

func TestGroupFileRoundTrip(t *testing.T) {
	s := newTestRPCServer(t)
	p := groupImportParams{FileName: "demo.yaml", Content: "\uFEFF" + groupFileFixture, ImportMode: "FULL_CONFIG"}
	res := fileCall(t, s, "group/importFile", p)
	grp := res["group"].(model.ProxyGroup)
	if grp.Type != model.GroupManual || grp.Name != "demo" || res["count"] != 1 || res["pgCount"] != 1 || res["ruleCount"] != 1 || !s.store.Settings().PolicyGroupsEnabled {
		t.Fatal("incomplete file import")
	}
	export := func(format string, full bool) string {
		v := fileCall(t, s, "group/exportFile", map[string]any{"groupId": grp.ID, "format": format, "includePolicies": full})
		if v["exported"] != 1 || v["skipped"] != 0 || v["suggestedFileName"] != "demo."+format {
			t.Fatal("incorrect export metadata")
		}
		return v["content"].(string)
	}
	yaml := export("yaml", true)
	bundle, err := subscription.ParseFullConfig(yaml)
	if err != nil || len(bundle.Proxies) != 1 || len(bundle.PolicyGroups) != 1 || len(bundle.Rules) != 1 || bundle.Rules[0].Outbound != "Pick" {
		t.Fatalf("incomplete exported configuration: %v", err)
	}
	if strings.Contains(export("yaml", false), "proxy-groups:") {
		t.Fatal("unexpected policy export")
	}
	txt := export("txt", false)
	p.TargetGroupID = grp.ID
	for _, body := range []string{txt, base64.StdEncoding.EncodeToString([]byte(txt)), yaml} {
		p.Content = body
		v := fileCall(t, s, "group/importFile", p)
		if v["count"] != 1 || v["pgCount"] != 0 {
			t.Fatal("expected append only")
		}
	}
	if len(s.store.Profiles()) != 4 || len(s.store.PolicyGroups()) != 1 {
		t.Fatal("append replaced existing data")
	}
	p.TargetGroupID = 0
	p.Name = "Other"
	p.Content = txt + "\nunsupported://example.invalid"
	r := fileCall(t, s, "subscription/importRaw", p)
	if r["skipped"] != 1 || r["count"] != 1 || r["group"].(model.ProxyGroup).ImportMode != "NODES_ONLY" {
		t.Fatal("plain share links must fall back to nodes")
	}
}

func TestGroupFileRefusesInvalidInput(t *testing.T) {
	s := newTestRPCServer(t)
	initial := len(s.store.Groups())
	for _, p := range []groupImportParams{
		{Content: "\uFEFF  "}, {Content: "\x00" + groupFileFixture}, {Content: strings.Repeat(" ", maxGroupFileSize) + groupFileFixture}, {Content: groupFileFixture, TargetGroupID: 99999}, {Content: "not a subscription"},
	} {
		raw, _ := json.Marshal(p)
		if _, err := s.dispatch("group/importFile", raw); err == nil {
			t.Fatal("accepted invalid file or target")
		}
	}
	invalid := groupImportParams{Content: string([]byte{0xff})}
	if invalid.normalize() == nil || len(s.store.Groups()) != initial || len(s.store.Profiles()) != 0 {
		t.Fatal("invalid input changed store")
	}
	for name, want := range map[string]string{"CON. ": "_CON", "..": "HacBox", "a:b/c": "a_b_c"} {
		if got := groupFileName(name, "txt"); got != want+".txt" {
			t.Fatal(got)
		}
	}
}

func TestGroupFileDetourAppend(t *testing.T) {
	s := newTestRPCServer(t)
	first := fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture})["group"].(model.ProxyGroup)
	text := `proxies:
  - {name: Up, type: socks5, server: example.test, port: 1080}
  - {name: Down, type: socks5, server: example.test, port: 1081, dialer-proxy: Up}
`
	p := groupImportParams{TargetGroupID: first.ID, Content: text}
	fileCall(t, s, "group/importFile", p)
	nodes := s.store.Profiles()
	if len(nodes) != 3 || nodes[2].Config.DetourRef != fmt.Sprintf("node:%d", nodes[1].ID) {
		t.Fatal("wrong upstream binding")
	}
	p.Content = strings.Replace(text, "proxy: Up", "proxy: Missing", 1)
	raw, _ := json.Marshal(p)
	if _, err := s.dispatch("group/importFile", raw); err == nil || len(s.store.Profiles()) != 3 {
		t.Fatal("unresolved upstream must fail atomically")
	}
}

func TestGroupFileLocalFormats(t *testing.T) {
	const singBox = `{"outbounds":[{"tag":"Pool","type":"selector","outbounds":["A"]},{"type":"socks","tag":"A","server":"example.test","server_port":1080}], "route":{"rules":[{"domain_suffix":["example.test"],"outbound":"Pool"}]}}`
	for _, tc := range []struct {
		file, body, mode string
		wantFull         bool
	}{
		{"tunnel.conf", "[Interface]\nPrivateKey = example\n[Peer]\nPublicKey = example\nEndpoint = tunnel.invalid:51820", "FULL_CONFIG", false},
		{"tunnel.ovpn", "client\ndev tun\nproto udp\nremote tunnel.invalid 1194\n", "FULL_CONFIG", false},
		{"pool.json", singBox, "FULL_CONFIG", true},
		{"edges.json", singBox, "NODES_ONLY", false},
		{"edges.yml", groupFileFixture, "NODES_ONLY", false},
	} {
		t.Run(tc.file, func(t *testing.T) {
			s := newTestRPCServer(t)
			v := fileCall(t, s, "group/importFile", groupImportParams{FileName: tc.file, Content: tc.body, ImportMode: tc.mode})
			grp := v["group"].(model.ProxyGroup)
			if v["count"] != 1 || v["skipped"] != 0 || (grp.ImportMode == "FULL_CONFIG") != tc.wantFull || (v["pgCount"].(int) > 0) != tc.wantFull || (v["ruleCount"].(int) > 0) != tc.wantFull {
				t.Fatalf("unexpected result for %s: %s, count %d, skipped %d, groups %d, rules %d", tc.file, grp.ImportMode, v["count"], v["skipped"], v["pgCount"], v["ruleCount"])
			}
		})
	}
}

func TestGroupFileRestrictedToDesktop(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	client := loginAgent(t, s)
	for _, method := range []string{"group/importFile", "group/exportFile", "subscription/importRaw"} {
		client.call(t, method, nil, -32003)
	}
}

func TestFileScopeFallback(t *testing.T) {
	for _, target := range []string{"DIRECT", "REJECT", "Alpha", "Pick", "Other"} {
		t.Run(target, func(t *testing.T) {
			s := newTestRPCServer(t)
			content := strings.Replace(groupFileFixture, "rules:", "  - {name: Other, type: select, proxies: [DIRECT]}\nrules:", 1) + "  - MATCH," + target + "\n"
			res := fileCall(t, s, "group/importFile", groupImportParams{FileName: "group.yaml", Content: content, ImportMode: "FULL_CONFIG"})
			id := res["group"].(model.ProxyGroup).ID
			profile := s.store.Profiles()[0]
			settings := s.store.Settings()
			settings.OutboundMode = "RULE"
			built, err := s.buildActiveRuntimeWithOverrides(profile.ID, settings, "")
			if err != nil {
				t.Fatal(err)
			}
			if err = s.engine.CheckConfig(built.ConfigJSON); err != nil {
				t.Fatal(err)
			}
			var runtime struct {
				Route struct {
					Final string
					Rules []map[string]any
				}
			}
			if err = json.Unmarshal([]byte(built.ConfigJSON), &runtime); err != nil {
				t.Fatal(err)
			}
			ok := false
			switch target {
			case "DIRECT":
				ok = runtime.Route.Final == "direct"
			case "REJECT":
				rules := runtime.Route.Rules
				ok = len(rules) > 0 && rules[len(rules)-1]["action"] == "reject"
			case "Alpha":
				ok = built.TagToProfileID[runtime.Route.Final] == profile.ID
			default:
				ok = runtime.Route.Final == target
			}
			if !ok {
				t.Errorf("incorrect runtime fallback for %s", target)
			}
			v := fileCall(t, s, "group/exportFile", map[string]any{"groupId": id, "format": "yaml", "includePolicies": true})
			b, err := subscription.ParseFullConfig(v["content"].(string))
			if err != nil || b.FinalOutbound != target {
				t.Error("final outbound changed on export")
			}
		})
	}
}

func TestFileScopeProcessPath(t *testing.T) {
	s := newTestRPCServer(t)
	res := fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, FileName: "policy.yaml", ImportMode: "FULL_CONFIG"})
	id := res["group"].(model.ProxyGroup).ID
	_, err := s.store.SaveRule(model.RoutingRule{Enabled: true, OriginGroupId: id, Name: "local", Domains: "example.invalid", ProcessPaths: "app.bin", Outbound: "direct"})
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal(map[string]any{"groupId": id, "format": "yaml", "includePolicies": true})
	if _, err = s.exportGroupFile(raw); err == nil || err.Error() != "unsupported routing condition for YAML export" {
		t.Error("process path constraint silently lost")
	}
}

func TestFileScopeSingleFinalAndSelectors(t *testing.T) {
	t.Run("only final", func(t *testing.T) {
		s := newTestRPCServer(t)
		body := "{\"outbounds\":[{\"tag\":\"Exit\",\"type\":\"socks\",\"server\":\"example.invalid\",\"server_port\":1080},{\"type\":\"block\",\"tag\":\"deny\"}],\"route\":{\"final\":\"deny\"}}"
		result := fileCall(t, s, "group/importFile", groupImportParams{Content: body, FileName: "only.json", ImportMode: "FULL_CONFIG"})
		grp := result["group"].(model.ProxyGroup)
		rules, final := s.store.EffectiveRoutingForGroup(grp.ID, true, "default")
		if grp.ImportMode != "FULL_CONFIG" || len(rules) != 0 || final != "block" {
			t.Fatal("final-only config inherited global routing")
		}
	})
	t.Run("selection", func(t *testing.T) {
		s := newTestRPCServer(t)
		body := strings.Replace(groupFileFixture, "[Alpha, DIRECT]", "[REJECT, DIRECT, Alpha]", 1)
		result := fileCall(t, s, "group/importFile", groupImportParams{Content: body, FileName: "selection.yaml", ImportMode: "FULL_CONFIG"})
		grp := result["group"].(model.ProxyGroup)
		pgs, _ := s.store.EffectivePolicyGroupsForSub(grp.ID)
		if len(pgs) != 1 || pgs[0].Selected != "block" {
			t.Fatal("explicit first choice missing")
		}
	})
	t.Run("scoped node", func(t *testing.T) {
		s := newTestRPCServer(t)
		fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, FileName: "a.yaml"})
		first := s.store.Profiles()[0]
		ref := fmt.Sprintf("node:%d", first.ID)
		body := strings.ReplaceAll(groupFileFixture, "Alpha", ref) + "  - MATCH," + ref + "\n"
		body = strings.Replace(body, "proxy-groups:", "  - {name: Leaf, type: socks5, server: next.invalid, port: 1080, dialer-proxy: "+ref+"}\nproxy-groups:", 1)
		result := fileCall(t, s, "group/importFile", groupImportParams{Content: body, FileName: "b.yaml", ImportMode: "FULL_CONFIG"})
		grp := result["group"].(model.ProxyGroup)
		pgs, _ := s.store.EffectivePolicyGroupsForSub(grp.ID)
		nodes := s.groupProfiles(grp.ID)
		if len(nodes) != 2 || len(pgs) != 1 {
			t.Fatal("scoped configuration missing")
		}
		want := fmt.Sprintf("node:%d", nodes[0].ID)
		if want == ref || nodes[1].Config.DetourRef != want || grp.FinalOutbound != want || pgs[0].MemberRefs[0] != want {
			t.Fatal("reference escaped the imported group")
		}
	})
}

func TestGroupFilePolicyActivation(t *testing.T) {
	s := newTestRPCServer(t)
	first := fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, Name: "Nodes"})
	oldID := first["group"].(model.ProxyGroup).ID
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.PolicyGroupsEnabled = false }); err != nil {
		t.Fatal(err)
	}
	const rulesOnly = "proxies:\n  - {name: Node, type: socks5, server: node.invalid, port: 1080}\nrules:\n  - MATCH,REJECT\n"
	v := fileCall(t, s, "group/importFile", groupImportParams{Content: rulesOnly, Name: "Rules", ImportMode: "FULL_CONFIG"})
	if st := s.store.Settings(); st.PolicyGroupsEnabled || st.SelectedGroupId != oldID || v["group"].(model.ProxyGroup).FinalOutbound != "block" {
		t.Error("rules alone must be preserved without taking over the current mode or group")
	}
	v = fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, Name: "Policies", ImportMode: "FULL_CONFIG"})
	id := v["group"].(model.ProxyGroup).ID
	if st := s.store.Settings(); !st.PolicyGroupsEnabled || st.SelectedGroupId != id || s.activeRoutingGroupID(st) != id {
		t.Error("new policy subscription not selected while offline")
	}
	fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, TargetGroupID: oldID, ImportMode: "FULL_CONFIG"})
	if st := s.store.Settings(); !st.PolicyGroupsEnabled || st.SelectedGroupId != id {
		t.Error("append changed the selection")
	}
}

func TestGroupFileProviderRouting(t *testing.T) {
	for _, tc := range []struct {
		name, mode     string
		running, proxy bool
	}{
		{"running", "RULE", true, true}, {"direct", "DIRECT", true, false}, {"stopped", "RULE", false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := newTestRPCServer(t)
			var viaProxy, direct atomic.Int32
			handler := func(counter *atomic.Int32) http.HandlerFunc {
				return func(w http.ResponseWriter, r *http.Request) {
					counter.Add(1)
					if r.UserAgent() != parser.DefaultSubscriptionUA {
						t.Error("unexpected provider user agent")
					}
					fmt.Fprint(w, "proxies:\n  - {name: Node, type: socks5, server: node.invalid, port: 1080}\n")
				}
			}
			origin := httptest.NewServer(handler(&direct))
			defer origin.Close()
			proxy := httptest.NewServer(handler(&viaProxy))
			defer proxy.Close()
			if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.MixedPort = proxy.Listener.Addr().(*net.TCPAddr).Port
				st.OutboundMode = tc.mode
			}); err != nil {
				t.Fatal(err)
			}
			if tc.running {
				if err := s.engine.Start("{\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"}]}"); err != nil {
					t.Fatal(err)
				}
				defer s.engine.Stop()
			}
			body := fmt.Sprintf("proxy-providers:\n  pool: {type: http, url: %s/group}\nproxy-groups:\n  - {name: Pick, type: select, use: [pool]}\n", origin.URL)
			v := fileCall(t, s, "group/importFile", groupImportParams{Content: body, Name: "Providers", ImportMode: "FULL_CONFIG"})
			if v["count"] != 1 || viaProxy.Load()+direct.Load() != 1 || (viaProxy.Load() == 1) != tc.proxy {
				t.Error("provider request did not follow the active proxy mode")
			}
		})
	}
}

func TestGroupFileKeepsConnectedProfile(t *testing.T) {
	for _, policyMode := range []bool{true, false} {
		name := "node_mode"
		if policyMode {
			name = "policy_mode"
		}
		t.Run(name, func(t *testing.T) {
			s, origGroup, first, _ := newPolicySelectionServer(t, "")
			if !policyMode {
				if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
					st.PolicyGroupsEnabled = false
				}); err != nil {
					t.Fatal(err)
				}
			}
			if err := s.startCore(); err != nil {
				t.Fatal(err)
			}
			defer s.stopCore()
			before := s.runtimeGen
			result := fileCall(t, s, "group/importFile", groupImportParams{Content: groupFileFixture, Name: "Policies", ImportMode: "FULL_CONFIG"})
			snap := result["state"].(model.StateSnapshot)
			imported := result["group"].(model.ProxyGroup)
			if imported.ID == origGroup.ID ||
				snap.Settings.SelectedGroupId != origGroup.ID ||
				snap.Settings.PolicyGroupsEnabled != policyMode ||
				snap.Status.ActiveProfileId != first.ID ||
				snap.Settings.SelectedProfileId != first.ID ||
				s.runtimeGen != before {
				t.Errorf("connected file import mutated live selection/mode: selectedGroup=%d (want %d), policyMode=%v (want %v), activeProfile=%d (want %d), runtimeGen=%d (want %d)",
					snap.Settings.SelectedGroupId, origGroup.ID, snap.Settings.PolicyGroupsEnabled, policyMode, snap.Status.ActiveProfileId, first.ID, s.runtimeGen, before)
			}
		})
	}
}
