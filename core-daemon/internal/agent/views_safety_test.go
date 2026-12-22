package agent

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestAgentReadableLabelsKeepCredentialFiltering(t *testing.T) {
	const longName = "HongKong-Premium-IEPL-01-HighSpeed"
	const speed = "HK@1Gbps"
	const domain = "verylongdomainnameusedforstreamingservices.example.test"
	const tag = "geosite-category-entertainment-streaming-services"
	state := model.StateSnapshot{Profiles: []model.ProxyProfile{{ID: 1, Name: longName}, {ID: 2, Name: speed}}}
	for _, name := range []string{longName, speed} {
		rows := RedactNodes(state, "", strings.ToLower(name))
		if len(rows) != 1 || rows[0]["name"] != name {
			t.Fatalf("unusable node label %q", name)
		}
	}
	if domainLabel("+."+domain) != "+."+domain || domainLabel("*."+domain) != "*."+domain {
		t.Fatal("masked valid domain prefixes")
	}
	rule := redactRule(model.RoutingRule{Domains: domain, DomainSuffixes: "." + domain, RuleSets: tag})
	for key, want := range map[string]string{"domains": domain, "domainSuffixes": "." + domain, "ruleSets": tag} {
		values := rule[key].([]string)
		if len(values) != 1 || values[0] != want {
			t.Fatalf("lost %s: %v", key, values)
		}
	}

	for _, raw := range []string{
		"region-" + strings.Repeat("a", 8) + strings.Repeat("-abcd", 3) + "-" + strings.Repeat("b", 12) + "-speed",
		"prefix0123456789abcdef0123456789abcdefsuffix",
		"client-" + strings.Repeat("QZ3u", 9), "abc-" + strings.Repeat("G3xy-Zkm7_", 4),
		"example.test/path?token=fixture", "https://user:fixture@example.test/", "alice@example.test",
		"alice:fixture@1Gbps", "Bearer fixture", "token:fixture",
	} {
		if label(raw) != "[redacted]" || domainLabel(raw) != "[redacted]" || ruleSetLabel(raw) != "[redacted]" {
			t.Error("credential-like label escaped redaction")
		}
	}
}

func TestAgentStructuredDiagnosticsDoNotEchoOperands(t *testing.T) {
	const marker = "private-fixture"
	data, err := RedactLogs([]model.CoreLogEntry{
		{ID: 1, Message: "dns: lookup " + marker + ": no such host"},
		{ID: 2, Message: "outbound/proxy[" + marker + "]: connection refused"},
		{ID: 3, Message: "inbound " + marker + ": context deadline exceeded"},
		{ID: 4, Message: marker},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	logs := data.([]map[string]any)
	for i, want := range []struct{ code, component string }{
		{"core_event", "core"}, {"timeout", "inbound"}, {"connection_refused", "outbound"}, {"dns_not_found", "dns"},
	} {
		if logs[i]["reasonCode"] != want.code || logs[i]["component"] != want.component {
			t.Fatalf("unexpected event %d", i)
		}
	}
	items := RedactConnections([]model.ActiveConnection{
		{ID: "1", Network: "tcp", Destination: marker + ".example.test:443", Rule: "domain_suffix=" + marker, Process: marker},
		{ID: "2", Destination: "[2001:db8::1]:53", Rule: "final"},
		{ID: "3", Destination: "192.0.2.1:99999", Rule: marker, Domain: marker},
	})
	if items[0]["destinationPort"] != 443 || items[0]["destinationHostMasked"] != "***" || items[0]["ruleType"] != "domain_suffix" {
		t.Fatal("missing connection context")
	}
	if items[1]["destinationPort"] != 53 || items[1]["destinationHostMasked"] != "****:****::" || items[1]["ruleType"] != "final" {
		t.Fatal("missing IPv6 context")
	}
	if _, ok := items[2]["destinationPort"]; ok || items[2]["ruleType"] != "matched" {
		t.Fatal("unrecognized values were not handled conservatively")
	}
	raw, err := json.Marshal([]any{logs, items})
	if err != nil || strings.Contains(string(raw), marker) || strings.Contains(string(raw), "2001:db8") || strings.Contains(string(raw), "192.0.2") {
		t.Fatal("diagnostic context leaked private data")
	}
}

func TestExplainRuleModeCaseKeepsOriginalRule(t *testing.T) {
	state := model.StateSnapshot{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 23, Enabled: true, Domains: "example.test", Outbound: "block"}},
	}
	state.Settings.OutboundMode = "rule"
	out := preview(t, state, RouteInput{Host: "example.test"})
	if out.MatchedRule["id"] != int64(23) {
		t.Fatal("lost source rule for lowercase mode")
	}
}
