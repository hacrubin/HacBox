package parser

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestParseV2RayXrayJSONOutbounds(t *testing.T) {
	xrayConfig := `{
		"log": { "loglevel": "warning" },
		"inbounds": [
			{ "tag": "socks", "protocol": "socks", "port": 10808, "listen": "127.0.0.1" }
		],
		"outbounds": [
			{
				"tag": "us-reality",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "us.example.com",
						"port": 443,
						"users": [{ "id": "11111111-2222-3333-4444-555555555555", "flow": "xtls-rprx-vision", "encryption": "none" }]
					}]
				},
				"streamSettings": {
					"network": "tcp",
					"security": "reality",
					"realitySettings": {
						"serverName": "www.microsoft.com",
						"fingerprint": "chrome",
						"publicKey": "PUBKEY123",
						"shortId": "abcd"
					}
				}
			},
			{
				"tag": "jp-ws",
				"protocol": "vmess",
				"settings": {
					"vnext": [{
						"address": "jp.example.com",
						"port": 8443,
						"users": [{ "id": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "security": "auto", "alterId": 0 }]
					}]
				},
				"streamSettings": {
					"network": "ws",
					"security": "tls",
					"tlsSettings": { "serverName": "cdn.example.com", "alpn": ["http/1.1"] },
					"wsSettings": { "path": "/ray", "headers": { "Host": "cdn.example.com" } }
				}
			},
			{ "tag": "direct", "protocol": "freedom" },
			{ "tag": "block", "protocol": "blackhole" }
		],
		"routing": { "rules": [] }
	}`

	nodes := ParseSubscriptionContent(xrayConfig)
	if len(nodes) != 2 {
		t.Fatalf("expected 2 extracted nodes from Xray JSON, got %d: %+v", len(nodes), nodes)
	}

	vless := nodes[0]
	if vless.Name != "us-reality" || vless.Config.Protocol != model.ProtocolVLESS {
		t.Fatalf("unexpected vless node: %+v", vless)
	}
	if !vless.Config.RealityEnabled || vless.Config.RealityPublicKey != "PUBKEY123" || vless.Config.RealityShortId != "abcd" || vless.Config.Sni != "www.microsoft.com" || vless.Config.Flow != "xtls-rprx-vision" {
		t.Fatalf("vless reality fields mismatch: %+v", vless.Config)
	}

	vmess := nodes[1]
	if vmess.Name != "jp-ws" || vmess.Config.Protocol != model.ProtocolVMESS {
		t.Fatalf("unexpected vmess node: %+v", vmess)
	}
	if vmess.Config.Transport != "ws" || vmess.Config.TransportPath != "/ray" || vmess.Config.TransportHost != "cdn.example.com" || !vmess.Config.TlsEnabled {
		t.Fatalf("vmess ws/tls fields mismatch: %+v", vmess.Config)
	}
}

func TestRejectIncompatibleV2RayJSONWithoutProxyOutbounds(t *testing.T) {
	v2rayOnlyDirect := `{
		"log": { "loglevel": "warning" },
		"inbounds": [{ "protocol": "socks", "port": 10808 }],
		"outbounds": [{ "tag": "direct", "protocol": "freedom" }],
		"routing": { "rules": [] }
	}`

	nodes := ParseSubscriptionContent(v2rayOnlyDirect)
	if len(nodes) != 0 {
		t.Fatalf("expected 0 nodes for incompatible V2Ray JSON with no proxy outbounds (must not wrap as Custom sing-box), got %d: %+v", len(nodes), nodes)
	}
}

func TestValidSingBoxCustomJSONStillAccepted(t *testing.T) {
	singBoxCustom := `{
		"log": { "level": "warn" },
		"inbounds": [{ "type": "mixed", "listen": "127.0.0.1", "listen_port": 2080 }],
		"outbounds": [{ "type": "direct", "tag": "direct" }],
		"route": { "final": "direct" }
	}`

	nodes := ParseSubscriptionContent(singBoxCustom)
	if len(nodes) != 1 || nodes[0].Config.Protocol != model.ProtocolCustom {
		t.Fatalf("expected valid sing-box JSON fallback as ProtocolCustom, got %+v", nodes)
	}
}
