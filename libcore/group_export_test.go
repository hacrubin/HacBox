package libcore

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-shared/subscription"
)

func TestGroupYamlMobileBridge(t *testing.T) {
	const input = `{
 "profiles":[
   {"id":7,"groupId":9,"name":"demo","config":{"protocol":"SOCKS5","server":"demo.invalid","serverPort":1080}},
   {"id":8,"groupId":9,"name":"custom","config":{"protocol":"CUSTOM"}}
 ],
 "policyGroups":[{"tag":"Pick","type":"selector","memberRefs":["node:7","direct"]}],
 "rules":[{"name":"demo","enabled":true,"domains":"example.invalid","outbound":"pg:Pick"}],
 "finalOutbound":"pg:Pick"
 }`
	raw, err := ExportGroupYamlJson(input)
	var result subscription.ExportResult
	if err != nil || json.Unmarshal([]byte(raw), &result) != nil || result.Exported != 1 || result.Skipped != 1 {
		t.Fatal("invalid mobile export result")
	}
	got, err := ParseGroupNodesJson(result.Content)
	var nodes []subscription.ParsedProxy
	if err != nil || json.Unmarshal([]byte(got), &nodes) != nil || len(nodes) != 1 || nodes[0].Name != "demo" || nodes[0].Config.ServerPort != 1080 {
		t.Fatal("node-only mobile import failed")
	}
	got, err = ParseFullSubscriptionJson(result.Content)
	var bundle subscription.ParsedBundle
	if err != nil || json.Unmarshal([]byte(got), &bundle) != nil || !bundle.ValidatedByCore || len(bundle.PolicyGroups) != 1 || len(bundle.Rules) != 1 || bundle.FinalOutbound != "Pick" {
		t.Fatal("full mobile import failed")
	}
	if _, err := ExportGroupYamlJson("{}"); err == nil {
		t.Fatal("missing profiles accepted")
	}
	if got, err := ParseGroupNodesJson("socks5://demo.invalid:1080"); err != nil || got != "[]" {
		t.Fatal("missing plain link fallback")
	}
	if _, err := ParseGroupNodesJson(strings.Repeat(" ", (16<<20)+1)); err == nil {
		t.Fatal("oversized mobile import accepted")
	}
}

func TestGroupNodesMobileDetour(t *testing.T) {
	const input = `proxies:
  - {name: exit, type: socks5, server: exit.invalid, port: 1080}
  - {name: front, type: socks5, server: front.invalid, port: 1080, dialer-proxy: exit}
`
	got, err := ParseGroupNodesJson(input)
	var nodes []subscription.ParsedProxy
	if err != nil || json.Unmarshal([]byte(got), &nodes) != nil || len(nodes) != 2 || nodes[1].DialerProxyIndex == nil || *nodes[1].DialerProxyIndex != 0 {
		t.Fatal("missing zero-based upstream reference")
	}
	if _, err := ParseGroupNodesJson(strings.Replace(input, "dialer-proxy: exit", "dialer-proxy: missing", 1)); err == nil {
		t.Fatal("node import silently discarded upstream")
	}
}
