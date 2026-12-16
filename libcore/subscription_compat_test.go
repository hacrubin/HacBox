package libcore

import "testing"

func TestSubscriptionCompatibilityBridge(t *testing.T) {
	for _, tc := range []struct {
		raw  string
		want bool
	}{
		{`{"protocol":"SHADOWSOCKS","method":"aes-128-gcm","password":"sample","plugin":"gost-plugin","ssUotVersion":1,"muxEnabled":true}`, true},
		{`{"protocol":"SHADOWSOCKS","method":"unknown","password":"sample"}`, false},
		{`{"protocol":"SHADOWSOCKS","password":"sample","plugin":"shadow-tls","pluginOpts":"version=3"}`, false},
		{`{"protocol":"SHADOWSOCKS","password":"sample","plugin":"restls","pluginOpts":"host=example.org;password=sample;restls-script=wrong"}`, false},
		{`{"protocol":"SHADOWSOCKS","password":"sample","plugin":"gost-plugin","pluginOpts":"mode=quic"}`, false},
		{`{"protocol":"SHADOWSOCKS","password":"sample","plugin":"v2ray-plugin","pluginOpts":"mux=wrong"}`, false},
		{`{"protocol":"SHADOWSOCKS","password":"sample","plugin":"obfs-local","pluginOpts":"obfs=wrong"}`, false},
		{`{"protocol":"HYSTERIA2","hopInterval":"-5s"}`, false},
		{`{"protocol":"HYSTERIA","hopInterval":"30-15"}`, false},
		{`{"protocol":"VLESS","transport":"kcp"}`, false},
		{`{"protocol":"VLESS","realityEnabled":true,"realityPublicKey":"invalid"}`, false},
		{`{"protocol":"TUIC","uuid":"invalid"}`, false},
	} {
		if IsCompatibleProxyJson(tc.raw) != tc.want {
			t.Errorf("unexpected compatibility for %s", tc.raw)
		}
	}
	const nodes = "proxies:\n  - {name: Edge, type: ss, server: 192.0.2.8, port: 443, cipher: aes-128-gcm, password: sample}\n"
	if HasSubscriptionPolicies(nodes) || !HasSubscriptionPolicies(nodes+"rules:\n  - DOMAIN,example.org,Edge\n") {
		t.Fatal("failed to distinguish a node list from a policy document")
	}
}

func TestSubscriptionValidationReason(t *testing.T) {
	if got := SubscriptionValidationReason("initialize outbound[0]: invalid packet encoding: private-value"); got != "packet encoding" {
		t.Fatal("expected a redacted reason")
	}
	if got := SubscriptionValidationReason("private-value"); got != "configuration validation" {
		t.Fatal("unrecognized message escaped the allowlist")
	}
}
