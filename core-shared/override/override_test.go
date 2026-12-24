package override

import (
	"context"
	"encoding/json"
	"os"
	"reflect"
	"runtime"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/option"
	singjson "github.com/sagernet/sing/common/json"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
	"github.com/sagernet/sing/service/pause"
)

func TestFullMihomoYAMLAndOverridesValidateWithSingBox(t *testing.T) {
	yamlDoc := `
hosts:
  internal.corp: 10.20.30.40
  dual.corp:
    - 10.20.30.41
    - 2001:db8::41
proxies:
  - name: HK-Relay
    type: vless
    server: 198.51.100.1
    port: 443
    uuid: 11111111-1111-1111-1111-111111111111
    tls: true
    servername: hk.example.com
  - name: US-Home
    type: socks5
    server: 198.51.100.2
    port: 1080
    dialer-proxy: HK-Relay
  - name: JP-AnyTLS
    type: anytls
    server: 198.51.100.3
    port: 443
    password: secret
    sni: jp.example.com
proxy-groups:
  - name: Proxy
    type: select
    proxies: [Auto, HK-Relay, US-Home, JP-AnyTLS, DIRECT]
  - name: Auto
    type: url-test
    include-all: true
    filter: "(?i)HK|JP"
    interval: 300
    tolerance: 50
  - name: AI
    type: select
    proxies: [US-Home, Proxy]
rules:
  - DOMAIN-SUFFIX,openai.com,AI
  - DOMAIN-SUFFIX,anthropic.com,AI
  - DOMAIN,custom.example.org,DIRECT
  - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
  - GEOIP,CN,DIRECT
  - MATCH,Proxy
`
	bundle, err := subscription.ParseFullConfig(yamlDoc)
	if err != nil {
		t.Fatalf("ParseFullConfig YAML failed: %v", err)
	}
	if bundle.Format != "clash_yaml" || len(bundle.Proxies) != 3 || len(bundle.PolicyGroups) != 3 {
		t.Fatalf("unexpected bundle summary: format=%s proxies=%d groups=%d", bundle.Format, len(bundle.Proxies), len(bundle.PolicyGroups))
	}
	if bundle.Proxies[1].DialerProxyName != "HK-Relay" {
		t.Fatalf("expected dialer-proxy HK-Relay, got %q", bundle.Proxies[1].DialerProxyName)
	}
	if bundle.FinalOutbound != "Proxy" {
		t.Fatalf("expected final Proxy, got %q", bundle.FinalOutbound)
	}
	if len(bundle.Hosts["dual.corp"]) != 2 {
		t.Fatalf("expected 2 IPs for dual.corp, got %v", bundle.Hosts["dual.corp"])
	}

	// Build profiles with resolved dialer-proxy + extra custom node appended by override
	nameToID := map[string]int64{}
	groupTags := map[string]bool{}
	for _, pg := range bundle.PolicyGroups {
		groupTags[pg.Tag] = true
	}
	profiles := make([]topology.ProfileInput, 0, len(bundle.Proxies)+1)
	for i, p := range bundle.Proxies {
		id := int64(i + 1)
		nameToID[p.Name] = id
		profiles = append(profiles, topology.ProfileInput{
			ID: id, GroupID: 1, Name: p.Name, Protocol: p.Config.Protocol, Config: p.Config, OrderIndex: i,
		})
	}
	for i, p := range bundle.Proxies {
		if p.DialerProxyName != "" {
			profiles[i].Config.DetourRef = subscription.NormalizeTargetRef(p.DialerProxyName, groupTags, nameToID)
		}
	}
	profiles = append(profiles, topology.ProfileInput{
		ID: 99, GroupID: 2, Name: "Custom-Landing", Protocol: "SOCKS5",
		Config: topology.ProxyConfig{Protocol: "SOCKS5", Server: "198.51.100.99", ServerPort: 1080},
	})

	pgInputs := make([]topology.PolicyGroupInput, 0, len(bundle.PolicyGroups))
	for i, pg := range bundle.PolicyGroups {
		refs := make([]string, 0, len(pg.Members))
		for _, m := range pg.Members {
			refs = append(refs, subscription.NormalizeTargetRef(m, groupTags, nameToID))
		}
		pgInputs = append(pgInputs, topology.PolicyGroupInput{
			ID: int64(i + 1), Tag: pg.Tag, Type: pg.Type, MemberRefs: refs,
			IncludeAllNodes: pg.IncludeAllNodes, SourceGroupIds: []int64{1},
			IncludeRegex: pg.IncludeRegex, ExcludeRegex: pg.ExcludeRegex,
			URL: pg.URL, IntervalSec: pg.IntervalSec, ToleranceMs: pg.ToleranceMs, OrderIndex: i,
		})
	}

	ovCfg := Config{
		Enabled:      true,
		PrependRules: []string{"DOMAIN-SUFFIX,company.local,DIRECT", "DOMAIN-SUFFIX,claude.ai,AI", "MATCH,DIRECT", "RULE-SET,missing-rs,DIRECT"},
		AppendRules:  []string{"DOMAIN-KEYWORD,ads-custom,REJECT"},
		Hosts:        ParseHostsText("override.test = 10.0.0.88\n10.0.0.89 hosts.style\nspace.style 10.0.0.90"),
		DirectDns:    "https://dns.alidns.com/dns-query",
		AppendNodeGroups: []GroupNodeAppend{
			{TargetGroupTag: "AI", MemberRefs: []string{"node:99"}},
		},
		JsonMergePatch: `{"log":{"level":"warn"}}`,
	}
	pgInputs = ApplyToPolicyGroups(pgInputs, ovCfg)
	res, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:     1,
		ActiveGroupID:       1,
		PolicyGroupsEnabled: true,
		OutboundMode:        "RULE",
		Profiles:            profiles,
		PolicyGroups:        pgInputs,
	})
	if err != nil {
		t.Fatalf("topology.Compile failed: %v", err)
	}

	allOutbounds := append(res.Outbounds, map[string]any{"type": "direct", "tag": "direct"})
	baseDoc := map[string]any{
		"log": map[string]any{"level": "info"},
		"dns": map[string]any{
			"servers": []any{
				map[string]any{"tag": "dns-local", "type": "local"},
				map[string]any{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				map[string]any{"tag": "dns-remote", "type": "https", "server": "8.8.8.8", "detour": res.PrimaryTag},
			},
			"rules": []any{},
			"final": "dns-remote",
		},
		"inbounds":  []any{map[string]any{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0}},
		"outbounds": allOutbounds,
		"route": map[string]any{
			"rules": []any{
				map[string]any{"action": "sniff"},
			},
			"final": res.PrimaryTag,
		},
	}
	baseRaw, _ := json.Marshal(baseDoc)
	patched, warns, err := ApplyToSingBoxJSON(string(baseRaw), ovCfg, bundle.Hosts, res.PrimaryTag)
	if err != nil {
		t.Fatalf("ApplyToSingBoxJSON failed: %v", err)
	}
	if len(warns) > 0 {
		t.Logf("warnings: %v", warns)
	}

	// Validate patched JSON with real sing-box v1.14.6 box.New()!
	ctx := filemanager.WithDefault(context.Background(), t.TempDir(), os.TempDir(), os.Getuid(), os.Getgid())
	ctx = pause.WithDefaultManager(ctx)
	ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
	ctx = box.Context(ctx, include.InboundRegistry(), outboundgroup.NewOutboundRegistry(), include.EndpointRegistry(), include.DNSTransportRegistry(), include.ServiceRegistry(), include.CertificateProviderRegistry())
	opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, []byte(patched))
	if err != nil {
		t.Fatalf("sing-box unmarshal failed: %v\nJSON:\n%s", err, patched)
	}
	inst, err := box.New(box.Options{Context: ctx, Options: opts})
	if err != nil {
		t.Fatalf("sing-box box.New failed: %v\nJSON:\n%s", err, patched)
	}
	_ = inst.Close()

	// Also verify native sing-box JSON full import!
	sbBundle, err := subscription.ParseFullConfig(patched)
	if err != nil {
		t.Fatalf("ParseFullConfig sing-box JSON failed: %v", err)
	}
	if sbBundle.Format != "singbox_json" || len(sbBundle.PolicyGroups) < 3 || len(sbBundle.Hosts) < 4 {
		t.Fatalf("unexpected sing-box parsed bundle: format=%s groups=%d hosts=%d", sbBundle.Format, len(sbBundle.PolicyGroups), len(sbBundle.Hosts))
	}
	if len(warns) < 2 {
		t.Fatalf("expected warnings for prepend MATCH and unmounted RULE-SET, got: %v", warns)
	}
}

func TestDirectModeCompileAndOverrideApplyValidSingBox(t *testing.T) {
	res, err := topology.Compile(topology.CompileRequest{
		OutboundMode:        "DIRECT",
		PolicyGroupsEnabled: true,
	})
	if err != nil {
		t.Fatalf("topology.Compile DIRECT failed: %v", err)
	}
	if res.PrimaryTag != "direct" || res.FinalOutbound != "direct" {
		t.Fatalf("expected DIRECT compile primary=direct final=direct, got primary=%q final=%q", res.PrimaryTag, res.FinalOutbound)
	}

	ovCfg := Config{
		Enabled:      true,
		PrependRules: []string{"DOMAIN-SUFFIX,openai.com,PROXY", "DOMAIN-SUFFIX,ai.example,AI"},
		AppendRules:  []string{"MATCH,PROXY"},
		RemoteDns:    "https://1.1.1.1/dns-query",
	}
	baseDoc := map[string]any{
		"log": map[string]any{"level": "info"},
		"dns": map[string]any{
			"servers": []any{
				map[string]any{"tag": "dns-local", "type": "local"},
				map[string]any{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
			},
			"rules": []any{},
			"final": "dns-direct",
		},
		"inbounds":  []any{map[string]any{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0}},
		"outbounds": []any{map[string]any{"type": "direct", "tag": "direct"}},
		"route": map[string]any{
			"rules": []any{map[string]any{"action": "sniff"}},
			"final": "direct",
		},
	}
	baseRaw, _ := json.Marshal(baseDoc)
	// Also test passing a stale "proxy" primaryTag to verify ApplyToSingBoxJSON guards !knownTags[primaryTag].
	for _, primary := range []string{res.PrimaryTag, "proxy"} {
		patched, _, err := ApplyToSingBoxJSON(string(baseRaw), ovCfg, nil, primary)
		if err != nil {
			t.Fatalf("ApplyToSingBoxJSON(primary=%q) failed: %v", primary, err)
		}
		ctx := filemanager.WithDefault(context.Background(), t.TempDir(), os.TempDir(), os.Getuid(), os.Getgid())
		ctx = pause.WithDefaultManager(ctx)
		ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
		ctx = box.Context(ctx, include.InboundRegistry(), outboundgroup.NewOutboundRegistry(), include.EndpointRegistry(), include.DNSTransportRegistry(), include.ServiceRegistry(), include.CertificateProviderRegistry())
		opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, []byte(patched))
		if err != nil {
			t.Fatalf("sing-box unmarshal failed (primary=%q): %v\nJSON:\n%s", primary, err, patched)
		}
		inst, err := box.New(box.Options{Context: ctx, Options: opts})
		if err != nil {
			t.Fatalf("sing-box box.New failed (primary=%q): %v\nJSON:\n%s", primary, err, patched)
		}
		_ = inst.Close()
	}
}

func TestExtractReferencedRuleSetTags(t *testing.T) {
	cfg := Config{
		Enabled: true,
		PrependRules: []string{
			"GEOSITE,cn,DIRECT",
			"GEOIP,CN,DIRECT",
			"RULE-SET,Custom-AI-Rules,AI",
			`{"rule_set":["Raw-Json-RS","geosite-cn"],"action":"route","outbound":"direct"}`,
		},
		AppendRules: []string{
			"RULE-SET,extra-block,REJECT",
		},
	}
	raw, _ := json.Marshal(cfg)
	got := ExtractReferencedRuleSetTags(string(raw))
	want := []string{"custom-ai-rules", "extra-block", "geoip-cn", "geosite-cn", "raw-json-rs"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("ExtractReferencedRuleSetTags = %v, want %v", got, want)
	}
	cfg.Enabled = false
	rawDisabled, _ := json.Marshal(cfg)
	if got := ExtractReferencedRuleSetTags(string(rawDisabled)); len(got) != 0 {
		t.Fatalf("disabled override should extract no rule-sets, got %v", got)
	}
}

func TestClashOverridesPolicyGroupAdversarial(t *testing.T) {
	baseDoc := map[string]any{
		"log": map[string]any{"level": "error"},
		"dns": map[string]any{
			"servers": []any{
				map[string]any{"tag": "dns-local", "type": "local"},
				map[string]any{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				map[string]any{"tag": "dns-remote", "type": "https", "server": "8.8.8.8", "detour": "Main"},
				map[string]any{"tag": "ts-dns", "type": "tailscale", "endpoint": "ts-ep"},
				map[string]any{"tag": "dns-fakeip", "type": "fakeip", "inet4_range": "198.18.0.0/15"},
			},
			"rules": []any{
				map[string]any{"inbound": []string{"tun-in", "mixed-in"}, "query_type": []string{"AAAA"}, "action": "predefined", "rcode": "NOERROR"},
				map[string]any{"preferred_by": "ts-dns", "action": "route", "server": "ts-dns"},
				map[string]any{"domain_suffix": []string{"cn"}, "server": "dns-direct"},
				map[string]any{"inbound": []string{"tun-in", "mixed-in"}, "query_type": []string{"A"}, "server": "dns-fakeip"},
			},
			"final": "dns-remote",
		},
		"inbounds": []any{
			map[string]any{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0},
		},
		"endpoints": []any{
			map[string]any{"type": "tailscale", "tag": "ts-ep"},
		},
		"outbounds": []any{
			map[string]any{"type": "socks", "tag": "node_1", "server": "127.0.0.1", "server_port": 1081},
			map[string]any{"type": "socks", "tag": "node_2", "server": "127.0.0.1", "server_port": 1082},
			map[string]any{"type": "selector", "tag": "AI", "outbounds": []string{"node_2", "direct"}},
			map[string]any{"type": "selector", "tag": "Main", "outbounds": []string{"node_1", "AI", "direct"}},
			map[string]any{"type": "direct", "tag": "direct"},
		},
		"route": map[string]any{
			"rules": []any{
				map[string]any{"port": []int{53}, "action": "hijack-dns"},
				map[string]any{"action": "sniff"},
				map[string]any{"protocol": "dns", "action": "hijack-dns"},
				map[string]any{"inbound": []string{"tun-in"}, "process_path_regex": []string{`(?i)^C:\\HacBox\\hacbox-core\.exe$`}, "action": "route", "outbound": "direct"},
				map[string]any{"inbound": []string{"ts-ep"}, "ip_cidr": []string{"127.0.0.1/32", "::1/128"}, "action": "route", "outbound": "direct"},
				map[string]any{"preferred_by": "ts-ep", "action": "route", "outbound": "ts-ep"},
				map[string]any{
					"type": "logical",
					"mode": "and",
					"rules": []any{
						map[string]any{"inbound": []string{"tun-in"}},
						map[string]any{"type": "logical", "mode": "or", "rules": []any{map[string]any{"process_name": []string{"chrome.exe"}}}, "invert": true},
					},
					"action":   "route",
					"outbound": "direct",
				},
				map[string]any{"ip_is_private": true, "action": "route", "outbound": "direct"},
			},
			"final": "Main",
		},
	}
	baseRaw, _ := json.Marshal(baseDoc)
	ovCfg := Config{
		Enabled: true,
		PrependRules: []string{
			"DOMAIN-SUFFIX,corp.example.test,DIRECT",
			"DOMAIN-SUFFIX,special.cn,AI",
			"PROCESS-NAME,SwitchAI.exe,AI",
			`PROCESS-PATH,C:\Tools\Worker.exe,node:2`,
			"PROCESS-NAME-REGEX,^codex.*\\.exe$,node:1",
			"PROCESS-PATH-REGEX,[invalid-regex,AI",
		},
		AppendRules: []string{
			"DOMAIN-SUFFIX,fallback-direct.internal,DIRECT",
			"MATCH,node:2",
		},
		Hosts: map[string][]string{"intranet.example.test": {"10.10.10.10"}},
	}

	patched, warns, err := ApplyToSingBoxJSON(string(baseRaw), ovCfg, nil, "Main")
	if err != nil {
		t.Fatalf("ApplyToSingBoxJSON failed: %v", err)
	}
	if len(warns) == 0 || !strings.Contains(strings.Join(warns, ";"), "PROCESS-PATH-REGEX") {
		t.Fatalf("expected warning for invalid PROCESS-PATH-REGEX, got: %v", warns)
	}

	var doc map[string]any
	if err := json.Unmarshal([]byte(patched), &doc); err != nil {
		t.Fatalf("unmarshal patched: %v", err)
	}
	routeObj := doc["route"].(map[string]any)
	if routeObj["final"] != "node_2" {
		t.Fatalf("expected MATCH,node:2 to normalize final to node_2, got %v", routeObj["final"])
	}
	rules := routeObj["rules"].([]any)
	// First 3 rules are hijack-dns/sniff/dns, index 3 is injected dns-hosts resolve rule,
	// indices 4..7 are leading protected rules (tun selfRegex, ts loopback, ts preferred_by, tun per-app gate).
	// Prepend rule #1 (corp.example.test resolve + direct) MUST start at index 8 (BEFORE ip_is_private!).
	hostsResolve := rules[3].(map[string]any)
	if hostsResolve["action"] != "resolve" || hostsResolve["server"] != "dns-hosts" {
		t.Fatalf("expected dns-hosts resolve rule at index 3, got: %v", hostsResolve)
	}
	firstPrepend := rules[8].(map[string]any)
	if firstPrepend["action"] != "resolve" {
		t.Fatalf("expected direct-domain resolve rule at index 8 (after protected rules), got: %v", firstPrepend)
	}
	secondPrepend := rules[9].(map[string]any)
	if secondPrepend["outbound"] != "direct" {
		t.Fatalf("expected corp.example.test direct route rule at index 9, got: %v", secondPrepend)
	}
	// Verify Windows process rules compiled to case-insensitive process_path_regex and node:2 normalized to node_2.
	foundWorkerNode2 := false
	foundSwitchAI := false
	for _, rawRule := range rules {
		rm := rawRule.(map[string]any)
		if rm["outbound"] == "node_2" {
			if rx, ok := rm["process_path_regex"].([]any); ok && len(rx) == 1 && strings.Contains(rx[0].(string), "Worker") {
				foundWorkerNode2 = true
			} else if runtime.GOOS != "windows" {
				if pp, ok := rm["process_path"].([]any); ok && len(pp) == 1 && strings.Contains(pp[0].(string), "Worker") {
					foundWorkerNode2 = true
				}
			}
		}
		if rm["outbound"] == "AI" {
			if rx, ok := rm["process_path_regex"].([]any); ok && len(rx) == 1 && strings.Contains(rx[0].(string), "SwitchAI") {
				foundSwitchAI = true
			} else if runtime.GOOS != "windows" {
				if pn, ok := rm["process_name"].([]any); ok && len(pn) == 1 && pn[0] == "SwitchAI.exe" {
					foundSwitchAI = true
				}
			}
		}
	}
	if !foundWorkerNode2 || !foundSwitchAI {
		t.Fatalf("expected compiled Worker->node_2 (%v) and SwitchAI->AI (%v) in rules:\n%s", foundWorkerNode2, foundSwitchAI, patched)
	}

	// Verify DNS rules ordering:
	// [0] dns-hosts, [1] AAAA predefined, [2] ts-dns preferred_by,
	// [3] corp.example.test -> dns-direct, [4] special.cn -> dns-fakeip, [5] special.cn -> dns-remote,
	// [6] existing cn -> dns-direct, [7] append fallback-direct.internal -> dns-direct, [8] catch-all dns-fakeip
	dnsRules := doc["dns"].(map[string]any)["rules"].([]any)
	if dnsRules[0].(map[string]any)["server"] != "dns-hosts" {
		t.Fatalf("expected dns-hosts at index 0, got %v", dnsRules[0])
	}
	if dnsRules[3].(map[string]any)["server"] != "dns-direct" {
		t.Fatalf("expected prepend corp.example.test dns-direct at index 3, got %v", dnsRules[3])
	}
	if dnsRules[4].(map[string]any)["server"] != "dns-fakeip" {
		t.Fatalf("expected prepend special.cn dns-fakeip before cn direct rule, got %v", dnsRules[4])
	}
	lastDNS := dnsRules[len(dnsRules)-1].(map[string]any)
	if lastDNS["server"] != "dns-fakeip" || lastDNS["domain_suffix"] != nil {
		t.Fatalf("expected catch-all dns-fakeip to stay last (after appendRules DNS), got %v", lastDNS)
	}

	// Validate entire patched document against real sing-box v1.14.6 unmarshal!
	// (Strip tailscale endpoint before box.New since tailscale needs real state_directory on disk.)
	delete(doc, "endpoints")
	trimmedRoutes := make([]any, 0, len(rules))
	for _, item := range rules {
		m := item.(map[string]any)
		if m["preferred_by"] == "ts-ep" || ruleHasInbound(m, "ts-ep") {
			continue
		}
		trimmedRoutes = append(trimmedRoutes, item)
	}
	routeObj["rules"] = trimmedRoutes
	dnsObj := doc["dns"].(map[string]any)
	trimmedDnsServers := make([]any, 0)
	for _, item := range dnsObj["servers"].([]any) {
		if item.(map[string]any)["tag"] != "ts-dns" {
			trimmedDnsServers = append(trimmedDnsServers, item)
		}
	}
	dnsObj["servers"] = trimmedDnsServers
	trimmedDnsRules := make([]any, 0)
	for _, item := range dnsObj["rules"].([]any) {
		if item.(map[string]any)["preferred_by"] != "ts-dns" {
			trimmedDnsRules = append(trimmedDnsRules, item)
		}
	}
	dnsObj["rules"] = trimmedDnsRules
	validRaw, _ := json.Marshal(doc)

	ctx := filemanager.WithDefault(context.Background(), t.TempDir(), os.TempDir(), os.Getuid(), os.Getgid())
	ctx = pause.WithDefaultManager(ctx)
	ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
	ctx = box.Context(ctx, include.InboundRegistry(), outboundgroup.NewOutboundRegistry(), include.EndpointRegistry(), include.DNSTransportRegistry(), include.ServiceRegistry(), include.CertificateProviderRegistry())
	opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, validRaw)
	if err != nil {
		t.Fatalf("sing-box unmarshal failed: %v\nJSON:\n%s", err, string(validRaw))
	}
	inst, err := box.New(box.Options{Context: ctx, Options: opts})
	if err != nil {
		t.Fatalf("sing-box box.New failed: %v\nJSON:\n%s", err, string(validRaw))
	}
	_ = inst.Close()
}

func TestProtectedModesAndRuleRefRemap(t *testing.T) {
	const base = `{"route":{"final":"Main","rules":[{"action":"sniff"}]},"outbounds":[{"type":"selector","tag":"Main","outbounds":["node_2"]},{"tag":"node_2","type":"socks"},{"tag":"direct","type":"direct"}]}`
	cfg := Config{Enabled: true, PrependRules: []string{"DOMAIN,qa.test,DIRECT"}, AppendRules: []string{"MATCH,DIRECT"}, JsonMergePatch: `{"route":{"final":"direct","rules":null},"outbounds":[],"log":{"level":"warn"}}`}
	for _, mode := range []string{"GLOBAL", "direct"} {
		out, _, err := ApplyForMode(base, cfg, nil, "Main", mode)
		if err != nil {
			t.Fatal(err)
		}
		var old, next map[string]any
		json.Unmarshal([]byte(base), &old)
		json.Unmarshal([]byte(out), &next)
		if !reflect.DeepEqual(old["route"], next["route"]) || !reflect.DeepEqual(old["outbounds"], next["outbounds"]) || next["log"] == nil {
			t.Fatal(out)
		}
	}
	raw := `{"enabled":false,"prependRules":["DOMAIN-REGEX,node:2, node:2 ,no-resolve","# MATCH,node:2"],"appendRules":["MATCH,node:2","FINAL,node:2"],"future":"node:2"}`
	out, changed := RemapAppendNodeGroupRefs(raw, map[int64]int64{2: 3})
	if !changed || !strings.Contains(out, "DOMAIN-REGEX,node:2, node:3 ,no-resolve") || !strings.Contains(out, "# MATCH,node:2") || !strings.Contains(out, "MATCH,node:3") || !strings.Contains(out, "FINAL,node:3") || !strings.Contains(out, `"future":"node:2"`) {
		t.Fatal(out)
	}
	cfg = Config{Enabled: true, AppendRules: []string{"MATCH,node:99"}}
	if _, _, err := ApplyForMode(base, cfg, nil, "Main", "RULE"); err == nil {
		t.Fatal("missing pinned target was reassigned")
	}
	cfg = Config{Enabled: true, AppendNodeGroups: []GroupNodeAppend{{TargetGroupTag: "Main", MemberRefs: []string{"node:2"}}, {TargetGroupTag: "Missing", MemberRefs: []string{"node:2"}}, {TargetGroupTag: "*", MemberRefs: []string{"node:99"}}}}
	if _, w, err := ApplyForMode(base, cfg, nil, "Main", "RULE"); err != nil || len(w) != 2 || !strings.Contains(w[0], "Missing") || !strings.Contains(w[1], "unavailable") {
		t.Fatalf("warnings=%v err=%v", w, err)
	}
	normDoc := map[string]any{
		"outbounds": []any{
			map[string]any{"type": "selector", "tag": "Main", "outbounds": []any{"node_2", "direct", "block", "Sub"}},
		},
	}
	if w := InjectionWarnings(normDoc, []GroupNodeAppend{{TargetGroupTag: "Main", MemberRefs: []string{"node: 2", "DIRECT", "REJECT", "pg: Sub"}}}); len(w) != 0 {
		t.Fatalf("expected normalized refs to produce no warnings, got %v", w)
	}
}

func TestUnresolvedCloudFinalRejectsBeforeDefault(t *testing.T) {
	raw, _, err := ApplyForMode(`{"outbounds":[{"tag":"direct","type":"direct"}],"route":{"final":"direct"}}`, Config{Enabled: true, AppendRules: []string{"MATCH,REJECT"}}, nil, "direct", "RULE")
	if err != nil || !strings.Contains(raw, `"action": "reject"`) || strings.Contains(raw, `"final": "block"`) {
		t.Fatal(raw, err)
	}
}
