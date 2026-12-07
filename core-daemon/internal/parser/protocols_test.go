package parser

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestPhase2ProtocolShareLinksAndRoundTrip(t *testing.T) {
	links := []struct {
		raw  string
		want model.ProxyProtocol
	}{
		{"anytls://pw123@example.com:443?sni=a.example.com&fp=chrome&idle_session_check_interval=30s&min_idle_session=2#AnyTLS-HK", model.ProtocolAnyTLS},
		{"shadowtls://stlspw@example.com:443?version=3&sni=www.bing.com&fp=chrome#STLS-JP", model.ProtocolShadowTLS},
		{"ssh://root:topsecret@198.51.100.2:2222#SSH-US", model.ProtocolSSH},
		{"snell://psk-token@198.51.100.3:8443?version=4&obfs=http&obfs-host=bing.com&reuse=1#Snell-v4", model.ProtocolSnell},
		{"snell://psk-v6@198.51.100.4:8443?version=6&mode=unshaped#Snell-v6", model.ProtocolSnell},
		{"hysteria://198.51.100.5:443?protocol=udp&auth=hy1pw&peer=hy.example.com&upmbps=30&downmbps=150&obfs=xplus&obfsParam=xp&mport=20000-20010#HY1-SG", model.ProtocolHysteria},
		{"hy2://hy2pw@198.51.100.6:443?sni=hy2.example.com&mport=30000-30050&hop-interval=30s#HY2-Hop", model.ProtocolHysteria2},
	}

	for _, tc := range links {
		parsed, ok := ParseShareLink(tc.raw)
		if !ok || parsed == nil {
			t.Fatalf("failed to parse %s", tc.raw)
		}
		if parsed.Config.Protocol != tc.want {
			t.Fatalf("protocol mismatch for %s: got %s want %s", tc.raw, parsed.Config.Protocol, tc.want)
		}
		exported := ExportShareLink(parsed.Name, parsed.Config)
		reparsed, ok := ParseShareLink(exported)
		if !ok || reparsed == nil || reparsed.Config.Protocol != tc.want {
			t.Fatalf("round-trip failed for %s -> %s", tc.raw, exported)
		}
		if reparsed.Config.Server != parsed.Config.Server || reparsed.Config.ServerPort != parsed.Config.ServerPort {
			t.Fatalf("host/port mismatch after round-trip for %s", tc.raw)
		}
	}
}

func TestPhase2ProtocolClashYAMLAndSingBoxJSON(t *testing.T) {
	yamlSub := `
proxies:
  - name: any-1
    type: anytls
    server: 198.51.100.1
    port: 443
    password: pw
    sni: example.com
    idle-session-check-interval: 30
    min-idle-session: 1
  - name: stls-1
    type: shadowtls
    server: 198.51.100.2
    port: 443
    version: 3
    password: pw2
    sni: www.bing.com
  - name: ssh-1
    type: ssh
    server: 198.51.100.3
    port: 22
    username: alice
    password: secret
  - name: snell-6
    type: snell
    server: 198.51.100.4
    port: 443
    version: 6
    psk: mypsk
    mode: default
  - name: hy-1
    type: hysteria
    server: 198.51.100.5
    port: 443
    ports: 20000-20010
    auth-str: auth1
    up: 40 Mbps
    down: 200 Mbps
    obfs: xpluspw
    sni: example.com
`
	items := ParseSubscriptionContent(yamlSub)
	if len(items) != 5 {
		t.Fatalf("expected 5 Clash YAML proxies, got %d", len(items))
	}
	if items[0].Config.Protocol != model.ProtocolAnyTLS ||
		items[1].Config.Protocol != model.ProtocolShadowTLS ||
		items[2].Config.Protocol != model.ProtocolSSH ||
		items[3].Config.Protocol != model.ProtocolSnell || items[3].Config.ProtocolVersion != 6 ||
		items[4].Config.Protocol != model.ProtocolHysteria || len(items[4].Config.ServerPorts) != 1 {
		t.Fatalf("unexpected Clash YAML parsed protocols: %+v", items)
	}

	sbJson := `{"outbounds":[
		{"type":"anytls","tag":"sb-any","server":"198.51.100.10","server_port":443,"password":"p","tls":{"enabled":true,"server_name":"ex.com"}},
		{"type":"shadowtls","tag":"sb-stls","server":"198.51.100.11","server_port":443,"version":2,"password":"p","tls":{"enabled":true,"server_name":"ex.com"}},
		{"type":"ssh","tag":"sb-ssh","server":"198.51.100.12","server_port":22,"user":"u","password":"p"},
		{"type":"snell","tag":"sb-snell","server":"198.51.100.13","server_port":443,"version":4,"psk":"p","obfs_mode":"tls","obfs_host":"bing.com"},
		{"type":"hysteria","tag":"sb-hy","server":"198.51.100.14","server_port":443,"up_mbps":50,"down_mbps":100,"auth_str":"a","tls":{"enabled":true,"server_name":"ex.com"}}
	]}`
	sbItems := ParseSubscriptionContent(sbJson)
	if len(sbItems) != 5 {
		t.Fatalf("expected 5 sing-box JSON proxies, got %d", len(sbItems))
	}
}
