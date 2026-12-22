package subscription

import (
	"reflect"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-shared/topology"
)

func TestExportClashYAMLProtocolRoundTrip(t *testing.T) {
	const source = `proxies:
  - {name: ss, type: ss, server: a.invalid, port: 443, cipher: aes-256-gcm, password: "000123", plugin: obfs, plugin-opts: {mode: tls, host: b.invalid}, udp-over-tcp: true, udp-over-tcp-version: 2}
  - {name: ss-ws, type: ss, server: a.invalid, port: 443, cipher: aes-256-gcm, password: example, plugin: v2ray-plugin, plugin-opts: {mode: websocket, tls: true, host: b.invalid, path: /stream, mux: 8}}
  - {name: vmess, type: vmess, server: b.invalid, port: 443, uuid: example, alterId: 4, cipher: auto, tls: true, servername: b.invalid, network: grpc, grpc-opts: {grpc-service-name: tunnel}, udp: false}
  - {name: reality, type: vless, server: c.invalid, port: 443, uuid: example, flow: xtls-rprx-vision, encryption: none, client-fingerprint: chrome, reality-opts: {public-key: example, short-id: "00001234"}}
  - {name: ws, type: vless, server: d.invalid, port: 443, uuid: example, tls: true, network: ws, ws-opts: {path: /ws, headers: {Host: e.invalid, X-Test: text}, max-early-data: 32, early-data-header-name: Sec-WebSocket-Protocol}, ech-opts: {enable: true, config: example, query-server-name: d.invalid}}
  - {name: http, type: vless, server: f.invalid, port: 443, uuid: example, network: http, http-opts: {method: GET, path: [/test], headers: {Host: [g.invalid], X-Values: [a,b]}}}
  - {name: grpc, type: vless, server: h.invalid, port: 443, uuid: example, network: grpc, grpc-opts: {grpc-service-name: example}}
  - {name: xhttp, type: vless, server: i.invalid, port: 443, uuid: example, tls: true, network: xhttp, xhttp-opts: {mode: stream-one, path: /xhttp, host: j.invalid, extra: {xmux: {maxConcurrency: "4-8"}, xPaddingBytes: "100-200"}}}
  - {name: trojan, type: trojan, server: k.invalid, port: 443, password: example, sni: l.invalid, skip-cert-verify: true, network: ws, ws-opts: {path: /test, v2ray-http-upgrade: true}, smux: {enabled: true, protocol: h2mux, max-connections: 3, padding: true}}
  - {name: hy2, type: hysteria2, server: m.invalid, port: 443, password: example, obfs: salamander, obfs-password: "000001", up: 30, down: 100, ports: "443,1001-1010", hop-interval: 30s, alpn: [h3]}
  - {name: hy, type: hysteria, server: m.invalid, port: 443, auth-str: sample, obfs: example, up: 30, down: 100}
  - {name: tuic, type: tuic, server: n.invalid, port: 443, uuid: example, password: sample, congestion-controller: cubic, udp-relay-mode: quic, reduce-rtt: true}
  - {name: wg, type: wireguard, server: o.invalid, port: 51820, private-key: example, public-key: sample, pre-shared-key: unused, ip: 192.0.2.1/32, ipv6: '2001:db8::1/128', reserved: [0, 3, 42], mtu: 1400, amnezia-wg-option: {jc: "2"}}
  - {name: socks, type: socks5, server: p.invalid, port: 1080, username: sample, password: "example: #!!"}
  - {name: web, type: http, server: q.invalid, port: 8080, username: sample, password: example, tls: true, sni: q.invalid}
  - {name: snell, type: snell, server: r.invalid, port: 443, psk: sample, version: 6, mode: test, userkey: sample, reuse: true, obfs-opts: {mode: http, host: r.invalid}}
  - {name: ssr, type: ssr, server: s.invalid, port: 443, cipher: aes-256-cfb, password: sample, protocol: auth_chain_a, protocol-param: x, obfs: tls1.2_ticket_auth, obfs-param: sample}
  - {name: anytls, type: anytls, server: t.invalid, port: 443, password: example, idle-session-check-interval: 1m, idle-session-timeout: 5m, min-idle-session: 3}
  - {name: mieru, type: mieru, server: u.invalid, port-range: 8000-8010, username: sample, password: example, transport: UDP, multiplexing: HIGH, handshake-mode: standard, mtu: 1300, dialer: {protocol: socks5, host: v.invalid, port: 1080, socks5-udp-associate: true}}
dns:
  proxy-server-nameserver-policy:
    b.invalid: [192.0.2.53, 192.0.2.54]
`
	bundle, err := ParseFullConfig(source)
	if err != nil || len(bundle.Proxies) != 19 {
		t.Fatal("invalid fixture")
	}
	if len(bundle.Proxies[12].Config.WgReserved) != 3 {
		t.Fatal("WireGuard reserved bytes missing")
	}
	req := ExportRequest{}
	for i, p := range bundle.Proxies {
		req.Profiles = append(req.Profiles, topology.ProfileInput{ID: int64(i + 1), Name: p.Name, Config: p.Config})
	}
	res, err := ExportClashYAML(req)
	if err != nil || res.Skipped != 0 || res.Exported != len(req.Profiles) {
		t.Fatalf("exported %d, skipped %d, err %v", res.Exported, res.Skipped, err)
	}
	again, err := ExportClashYAML(req)
	if err != nil || res != again {
		t.Fatal("non-deterministic export")
	}
	got, err := ParseFullConfig("\ufeff" + res.Content)
	if err != nil || got.HasFullConfig() || len(got.Proxies) != res.Exported {
		t.Fatal("node-only YAML did not re-import")
	}
	for i, p := range bundle.Proxies {
		if !reflect.DeepEqual(p, got.Proxies[i]) {
			t.Errorf("proxy %d (%s) changed after YAML round trip", i, p.Name)
		}
	}
}

func TestExportClashYAMLReferencesAndRules(t *testing.T) {
	profile := func(id int64, name, detour string) topology.ProfileInput {
		return topology.ProfileInput{ID: id, GroupID: 5, Name: name, Config: topology.ProxyConfig{Protocol: "SOCKS5", Server: "test.invalid", ServerPort: 1080, DetourRef: detour}}
	}
	req := ExportRequest{
		Profiles: []topology.ProfileInput{
			profile(10, "same", "node:11"), profile(11, "same", ""), profile(12, "DIRECT", ""),
			profile(13, "same", "node:14"), profile(14, "lost", "node:20"),
			{ID: 20, Name: "not portable", Config: topology.ProxyConfig{Protocol: "CUSTOM", Server: "example.invalid", ServerPort: 443}},
			profile(21, "cycle", "node:22"), profile(22, "cycle", "node:21"),
			profile(23, "same (2)", ""),
		},
		PolicyGroups: []topology.PolicyGroupInput{
			{Tag: "same", Type: "selector", MemberRefs: []string{"node:10", "node:11", "pg:auto", "direct", "block", "node:13", "node:10", "node:23"}},
			{Tag: "auto", Type: "urltest", SourceGroupIds: []int64{-1}, IncludeRegex: "same", ExcludeRegex: "offline", URL: "https://check.invalid/", IntervalSec: 120, ToleranceMs: 40, Hidden: true},
			{Tag: "empty", Type: "fallback", SourceGroupIds: []int64{7}},
		},
		Rules: []ParsedRule{
			{Enabled: true, Domains: "a.invalid", DomainSuffixes: "b.invalid", DomainKeywords: "test", Outbound: "pg:same"},
			{Enabled: true, IpCidrs: "192.0.2.0/24,2001:db8::/32", Outbound: "node:11"},
			{Enabled: true, Ports: "80,443", Outbound: "block"},
			{Enabled: true, RuleSets: "geosite-cn,geoip-cn", Outbound: "direct"},
			{Enabled: true, Network: "udp", Outbound: "proxy"},
			{Enabled: true, Domains: "a.invalid,b.invalid", Ports: "80,443", Packages: "example.test", Network: "tcp", Outbound: "direct"},
			{Enabled: true, Domains: "c.invalid", Ports: "123,456", Outbound: "block"},
			{Enabled: false, Domains: "disabled.invalid", Outbound: "direct"},
		},
		FinalOutbound: "pg:same",
		Hosts:         map[string][]string{"demo.invalid": {"192.0.2.3"}},
	}
	result, err := ExportClashYAML(req)
	if err != nil || result.Exported != 4 || result.Skipped != 5 {
		t.Fatalf("exported %d skipped %d err %v", result.Exported, result.Skipped, err)
	}
	got, err := ParseFullConfig(result.Content)
	if err != nil || len(got.PolicyGroups) != 3 || len(got.Proxies) != 4 || len(got.Rules) != 7 || got.FinalOutbound != "same" || !reflect.DeepEqual(got.Hosts, req.Hosts) {
		t.Fatal("full configuration was not restored")
	}
	if err := ValidateBundleDependencies(got); err != nil {
		t.Fatal(err)
	}
	if index := got.Proxies[0].DialerProxyIndex; index == nil || *index != 1 {
		t.Fatal("detour lost")
	}
	if got.Proxies[2].Name == "DIRECT" || !reflect.DeepEqual(got.PolicyGroups[0].Members, []string{"same (2)", "same (3)", "auto", "DIRECT", "REJECT", "same (2) (2)"}) {
		t.Fatal("policy references were not resolved by ID")
	}
	if auto := got.PolicyGroups[1]; !auto.IncludeAllNodes || auto.IncludeRegex != "same" || auto.ExcludeRegex != "offline" || !auto.Hidden || auto.ToleranceMs != 40 || auto.IntervalSec != 120 || auto.Type != "urltest" {
		t.Fatal("dynamic group changed")
	}
	if group := got.PolicyGroups[2]; group.IncludeAllNodes || !reflect.DeepEqual(group.Members, []string{"REJECT"}) {
		t.Fatal("foreign group expanded")
	}
	for i, rule := range got.Rules {
		want := req.Rules[i]
		want.Outbound = []string{"same", "same (3)", "REJECT", "DIRECT", "same", "DIRECT", "REJECT"}[i]
		rule.Name = ""
		if rule != want {
			t.Errorf("rule %d did not round trip", i)
		}
	}
}

func TestExportTextLinks(t *testing.T) {
	input := []string{"vless://sample@one.invalid:443#一", "", "ss://test\nss://test", "trojan://sample@two.invalid:443#二", "not a URI"}
	result := ExportTextLinks(input, func(s string) string { return s })
	if result.Exported != 2 || result.Skipped != 3 || result.Content != input[0]+"\n"+input[3] {
		t.Fatal("unexpected URI list")
	}
	for _, line := range strings.Split(result.Content, "\n") {
		if _, ok := ParseProviderLink(line); !ok {
			t.Fatal("link did not re-import")
		}
	}
}

func TestResolveNodeDetours(t *testing.T) {
	proxy := func(name, target string) ParsedProxy { return ParsedProxy{Name: name, DialerProxyName: target} }
	nested := &ParsedBundle{Proxies: []ParsedProxy{proxy("outer", "middle"), proxy("middle", "exit"), proxy("other", "middle"), proxy("exit", "DIRECT"), proxy("plain", "PASS")}}
	if err := ResolveNodeDetours(nested); err != nil {
		t.Fatal(err)
	}
	for i, expected := range []int{1, 3, 1} {
		if index := nested.Proxies[i].DialerProxyIndex; index == nil || *index != expected {
			t.Fatal("lost upstream")
		}
	}
	for _, target := range []string{"missing", "node:1", "pg:foreign", "group", "REJECT", "outer", "inner"} {
		b := &ParsedBundle{Proxies: []ParsedProxy{proxy("outer", target), proxy("inner", "outer"), proxy("group", "")}, PolicyGroups: []ParsedPolicyGroup{{Tag: "group"}}}
		if ResolveNodeDetours(b) == nil {
			t.Errorf("permitted unbound or cyclic upstream %s", target)
		}
	}
}

func TestExportSkipsLossyOptions(t *testing.T) {
	first := topology.ProxyConfig{Protocol: "SOCKS5", Server: "a.invalid", ServerPort: 1080, ServerDns: "tls://resolver.invalid"}
	other := first
	other.ServerDns = "tls://different.invalid"
	req := ExportRequest{Profiles: []topology.ProfileInput{
		{ID: 1, Config: first}, {ID: 2, Config: other},
		{ID: 3, Config: topology.ProxyConfig{Protocol: "SHADOWSOCKS", Server: "b.invalid", ServerPort: 443, Plugin: "obfs-local", PluginOpts: "obfs=tls;certificate=local.pem"}},
		{ID: 4, Config: topology.ProxyConfig{Protocol: "WIREGUARD", Server: "c.invalid", ServerPort: 443, WgReserved: []int{0, -1, 300}}},
		{ID: 5, Config: topology.ProxyConfig{Protocol: "SHADOWSOCKS", Server: "b.invalid", ServerPort: 443, Plugin: "unsupported"}},
	}}
	r, err := ExportClashYAML(req)
	if err != nil || r.Exported != 1 || r.Skipped != 4 || strings.Contains(r.Content, "local.pem") {
		t.Fatal("unsupported options exported")
	}
	got, err := ParseFullConfig(r.Content)
	if err != nil || len(got.Proxies) != 1 || got.Proxies[0].Config.ServerDns != first.ServerDns {
		t.Fatal("DNS policy changed")
	}
}

func TestExportSkipsUnrepresentableReality(t *testing.T) {
	req := ExportRequest{}
	for _, proto := range []string{"HTTP", "ANYTLS"} {
		req.Profiles = append(req.Profiles, topology.ProfileInput{Config: topology.ProxyConfig{
			Protocol: proto, Server: "node.invalid", ServerPort: 443,
			TlsEnabled: proto != "HTTP", RealityEnabled: true, RealityPublicKey: "example",
		}})
	}
	res, err := ExportClashYAML(req)
	if err != nil || res.Exported != 0 || res.Skipped != len(req.Profiles) {
		t.Fatal("unsupported Reality settings would be silently removed")
	}
}

func TestExportPreservesCredentialWhitespace(t *testing.T) {
	const value = " example "
	req := ExportRequest{Profiles: []topology.ProfileInput{
		{Config: topology.ProxyConfig{Protocol: "HYSTERIA", Server: "a.invalid", ServerPort: 443, Password: value}},
		{Config: topology.ProxyConfig{Protocol: "SSH", Server: "b.invalid", ServerPort: 22, SshPrivateKeyPassphrase: value}},
	}}
	res, err := ExportClashYAML(req)
	if err != nil || res.Exported != len(req.Profiles) {
		t.Fatal("YAML export failed")
	}
	got, err := ParseFullConfig(res.Content)
	if err != nil || len(got.Proxies) != 2 || got.Proxies[0].Config.Password != value || got.Proxies[1].Config.SshPrivateKeyPassphrase != value {
		t.Fatal("credentials changed during YAML round trip")
	}
}

func TestFileScopeReferences(t *testing.T) {
	for _, name := range []string{"node:17", "pg:other"} {
		if got := NormalizeTargetRef(name, nil, map[string]int64{name: 42}); got != "node:42" {
			t.Errorf("local name resolved to %q", got)
		}
		if got := NormalizeTargetRef(name, nil, nil); got != "block" {
			t.Errorf("unknown scoped reference resolved to %q", got)
		}
	}
	if got := NormalizeTargetRef("pg:other", map[string]bool{"other": true}, nil); got != "pg:other" {
		t.Error("declared group alias lost")
	}
	if got := NormalizeTargetRef("pg:other", map[string]bool{"pg:other": true}, nil); got != "pg:pg:other" {
		t.Error("nested group name misinterpreted")
	}
}

func TestFileScopeSelectorAndFinal(t *testing.T) {
	p := topology.ProfileInput{ID: 4, Name: "Exit", Config: topology.ProxyConfig{Protocol: "SOCKS5", Server: "node.invalid", ServerPort: 1080}}
	req := ExportRequest{Profiles: []topology.ProfileInput{p}, PolicyGroups: []topology.PolicyGroupInput{
		{Tag: "Pick", Selected: "node:4", MemberRefs: []string{"direct", "node:4"}},
		{Tag: "Final", Selected: "pg:Pick", MemberRefs: []string{"direct", "pg:Pick"}},
		{Tag: "Filtered", Selected: "node:4", MemberRefs: []string{"direct"}, IncludeAllNodes: true, IncludeRegex: "^Exit$"},
		{Tag: "Missing", Selected: "node:5", MemberRefs: []string{"direct", "node:5"}},
	}}
	result, err := ExportClashYAML(req)
	if err != nil || result.Exported != 1 {
		t.Fatalf("export failed: %v %d", err, result.Exported)
	}
	got, err := ParseFullConfig(result.Content)
	if err != nil || len(got.PolicyGroups) != 4 {
		t.Fatal("missing groups")
	}
	for i, expected := range []string{"Exit", "Pick", "Exit", "REJECT"} {
		if members := got.PolicyGroups[i].Members; len(members) == 0 || members[0] != expected {
			t.Errorf("group %d: %v", i, members)
		}
	}
	if got.FinalOutbound != "Final" {
		t.Errorf("wrong implicit final outbound: %s", got.FinalOutbound)
	}
}

func TestFileScopeFirstMatchTerminatesRules(t *testing.T) {
	raw := "proxies:\n  - {name: A, type: socks5, server: node.invalid, port: 1080}\nrules:\n  - MATCH,REJECT\n"
	if !HasPolicies(raw) {
		t.Error("MATCH was dropped")
	}
	b, err := ParseFullConfig(raw + "  - DOMAIN,example.invalid,DIRECT\n  - MATCH,DIRECT\n")
	if err != nil || len(b.Rules) != 0 || b.FinalOutbound != "REJECT" {
		t.Error("unreachable rules replaced the first MATCH")
	}
}

func TestFileScopeUnsupportedRule(t *testing.T) {
	for _, rule := range []ParsedRule{
		{Enabled: true, RuleSets: "unavailable", Outbound: "block"},
		{Enabled: true, Domains: "example.invalid", Packages: "sample (test).exe", Outbound: "direct"},
	} {
		if _, err := ExportClashYAML(ExportRequest{Rules: []ParsedRule{rule}}); err != ErrUnsupportedRoutingCondition {
			t.Error("unsupported routing condition disappeared during export")
		}
	}
}
