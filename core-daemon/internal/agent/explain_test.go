package agent

import (
	"encoding/json"
	"slices"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func preview(t *testing.T, state model.StateSnapshot, input RouteInput) *RouteExplanation {
	t.Helper()
	out, err := Explain(state, nil, input)
	if err != nil {
		t.Fatal(err)
	}
	return out
}

func TestExplainExplicitMatches(t *testing.T) {
	state := model.StateSnapshot{
		Settings: model.DefaultAppSettings(),
		Rules: []model.RoutingRule{
			{ID: 1, Domains: "one.example", Outbound: "direct"},
			{ID: 2, Enabled: true, Domains: "one.example", Outbound: "block"},
			{ID: 3, Enabled: true, DomainSuffixes: "example", Outbound: "direct"},
			{ID: 4, Enabled: true, DomainKeywords: "sample", Outbound: "block"},
			{ID: 5, Enabled: true, IpCidrs: "192.0.2.0/24", Outbound: "direct"},
			{ID: 6, Enabled: true, Ports: "1234,4567", Network: "udp", ProcessNames: "viewer", Outbound: "block"},
			{ID: 7, Enabled: true, ProcessPaths: "bin/tool", Outbound: "direct"},
			{ID: 8, Enabled: true, ProcessPathRegexes: "^worker[0-9]+$", Outbound: "direct"},
			{ID: 9, Enabled: true, Packages: "app", Domains: "reserved.test", Outbound: "block"},
		},
	}
	state.Settings.BypassLanInCore = false
	tests := []struct {
		name   string
		input  RouteInput
		id     int64
		target string
	}{
		{"exact first", RouteInput{Host: "ONE.EXAMPLE."}, 2, "block"},
		{"suffix", RouteInput{Host: "x.example"}, 3, "direct"},
		{"suffix apex", RouteInput{Host: "example"}, 3, "direct"},
		{"suffix boundary", RouteInput{Host: "myexample"}, 0, "proxy"},
		{"keyword", RouteInput{Host: "sample.test"}, 4, "block"},
		{"CIDR with host", RouteInput{Host: "example.test", IP: "192.0.2.1"}, 5, "direct"},
		{"CIDR literal", RouteInput{Host: "192.0.2.9"}, 5, "direct"},
		{"process ports network", RouteInput{Host: "example.test", Port: 4567, Protocol: "udp", Process: "viewer"}, 6, "block"},
		{"different port", RouteInput{Host: "example.test", Port: 4568, Protocol: "udp", Process: "viewer"}, 0, "proxy"},
		{"different network", RouteInput{Host: "example.test", Port: 4567, Protocol: "tcp", Process: "viewer"}, 0, "proxy"},
		{"different process", RouteInput{Host: "example.test", Port: 4567, Protocol: "udp", Process: "other"}, 0, "proxy"},
		{"process path", RouteInput{Host: "example.test", Process: "bin/tool"}, 7, "direct"},
		{"process regex", RouteInput{Host: "example.test", Process: "worker1"}, 8, "direct"},
		{"Android only", RouteInput{Host: "reserved.test"}, 0, "proxy"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			out := preview(t, state, tc.input)
			id, _ := out.MatchedRule["id"].(int64)
			if id != tc.id || out.ResolvedOutbound != tc.target || out.Matched != (tc.id > 0) || (tc.id > 0 && out.MatchSource != "rule") {
				t.Fatalf("got %+v", out)
			}
		})
	}
}

func TestExplainModeAndGeneratedRules(t *testing.T) {
	state := model.StateSnapshot{Settings: model.DefaultAppSettings(), Rules: []model.RoutingRule{
		{ID: 1, Enabled: true, Domains: "example.test", Outbound: "block"},
		{ID: 2, Enabled: true, Ports: "443", Network: "udp", Outbound: "block"},
	}}
	input := RouteInput{Host: "example.test", IP: "127.0.0.1"}
	check := func(source, target string) {
		t.Helper()
		out := preview(t, state, input)
		if out.MatchSource != source || out.ResolvedOutbound != target {
			t.Fatalf("expected %s %s, got %+v", source, target, out)
		}
	}
	check("bypass_lan", "direct")
	state.Settings.BypassLanInCore = false
	check("rule", "block")
	state.Settings.OutboundMode = "DIRECT"
	check("mode", "direct")
	state.Settings.OutboundMode = "GLOBAL"
	check("mode", "proxy")
	input.Protocol, input.Port = "udp", 443
	check("rule", "block")
	input.Port = 53
	check("rule", "hijack-dns")
	input.Port = 80
	state.Settings.TunEnabled = true
	input.IP = "192.168.0.1"
	check("bypass_lan", "direct")
	state.Settings.BypassLan = false
	state.Settings.PerAppEnabled = true
	state.Settings.PerAppEntries = []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "viewer"}}
	input.Process = "viewer"
	check("rule", "direct")
	input.Process = "other"
	check("mode", "proxy")
	state.Settings.PerAppBypassMode = false
	check("rule", "direct")
}

func TestExplainProfileAndRuleSets(t *testing.T) {
	state := model.StateSnapshot{
		Settings:        model.DefaultAppSettings(),
		Profiles:        []model.ProxyProfile{{ID: 4, GroupID: 8}},
		Groups:          []model.ProxyGroup{{ID: 8, Name: "Imported", RoutingProfileID: "work", ImportMode: "FULL_CONFIG"}},
		RoutingProfiles: []model.RoutingProfile{{ID: "work", Name: "Work", DefaultOutbound: "direct"}},
		Rules: []model.RoutingRule{
			{ID: 2, Enabled: true, Domains: "x.test", Outbound: "block"},
			{ID: 3, Enabled: true, ProfileID: "work", RuleSets: "candidate,second", Outbound: "block", Ports: "443"},
			{ID: 4, Enabled: true, ProfileID: "work", Domains: "x.test", Outbound: "proxy"},
			{ID: 5, Enabled: true, OriginGroupId: 8, Domains: "x.test", Outbound: "block"},
		},
	}
	state.Settings.SelectedProfileId = 4
	input := RouteInput{Host: "x.test", Port: 443}
	out := preview(t, state, input)
	if out.RoutingProfileID != "work" || out.RoutingProfileName != "Work" || out.ResolvedOutbound != "proxy" ||
		out.MatchedRule["id"] != int64(4) || out.RuleSetEvaluated || !slices.Equal(out.MatchedRuleSet, []string{"candidate", "second"}) ||
		!strings.Contains(strings.Join(out.Warnings, " "), "rule_set") {
		t.Fatalf("got %+v", out)
	}
	input.Host = "other.test"
	out = preview(t, state, input)
	if out.MatchSource != "final" || out.Matched || out.RuleSetEvaluated || out.ResolvedOutbound != "direct" {
		t.Fatalf("got %+v", out)
	}
	input.Port = 80
	out = preview(t, state, input)
	if len(out.MatchedRuleSet) > 0 || !out.RuleSetEvaluated {
		t.Fatalf("filtered rule set leaked into result: %+v", out)
	}
	state.Settings.PolicyGroupsEnabled = true
	input.Host = "x.test"
	out = preview(t, state, input)
	if out.RoutingProfileName != "Imported" || out.MatchedRule["id"] != int64(5) {
		t.Fatalf("got %+v", out)
	}
}

func TestExplainCompiledTopology(t *testing.T) {
	state := model.StateSnapshot{
		Settings: model.DefaultAppSettings(),
		Profiles: []model.ProxyProfile{{ID: 1, GroupID: 1, Name: "test", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "example.test", ServerPort: 1234}}},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "parent", Type: "selector", MemberRefs: []string{"pg:child"}, Selected: "pg:child"},
			{ID: 2, Tag: "child", Type: "selector", MemberRefs: []string{"node:1", "direct"}, Selected: "direct"},
		},
		Rules: []model.RoutingRule{{ID: 1, Enabled: true, Domains: "x.test", Outbound: "pg:parent"}},
	}
	state.Settings.PolicyGroupsEnabled = true
	state.Settings.SelectedProfileId = 1
	built, err := config.BuildRuntimeConfigWithScopedTopology(1, state.Profiles, state.PolicyGroups, state.PolicyGroups, state.Settings, state.Rules, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	input := RouteInput{Host: "x.test"}
	out, err := Explain(state, built, input)
	if err != nil || out.ResolvedOutbound != "direct" || !slices.Equal(out.PolicyChain, []string{"parent", "child", "direct"}) {
		t.Fatalf("got %+v, %v", out, err)
	}
	state.RuntimeGroups = []model.OutboundGroupSnapshot{{Tag: "parent", Selected: "child", Resolved: "test", Chain: []string{"child", "test"}}}
	out, err = Explain(state, built, input)
	if err != nil || out.ResolvedOutbound != "test" || !slices.Equal(out.PolicyChain, []string{"parent", "child", "test"}) {
		t.Fatalf("got %+v, %v", out, err)
	}
}

func TestExplainRejectsInvalidQuery(t *testing.T) {
	for _, params := range []string{`{}`, `{"ip":"invalid"}`, `{"host":"example.test","protocol":"http"}`, `{"host":"x.test","port":65536}`} {
		if _, err := ReadView("agent/route/explain", json.RawMessage(params), model.StateSnapshot{}, nil); err == nil {
			t.Fatalf("accepted %s", params)
		}
	}
}
