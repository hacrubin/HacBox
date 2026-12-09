package parser_test

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
)

func TestExpandedProtocolsShareLinksRoundTrip(t *testing.T) {
	// 1. SSR
	b64 := base64.RawURLEncoding.EncodeToString
	ssrBody := "198.51.100.10:8388:auth_aes128_md5:aes-256-cfb:tls1.2_ticket_auth:" + b64([]byte("ssrpass")) +
		"/?obfsparam=" + b64([]byte("cdn.example.com")) +
		"&protoparam=" + b64([]byte("42:upass")) +
		"&remarks=" + b64([]byte("SSR-Node"))
	ssrParsed, ok := parser.ParseShareLink("ssr://" + b64([]byte(ssrBody)))
	if !ok || ssrParsed.Config.Protocol != model.ProtocolShadowsocksR || ssrParsed.Name != "SSR-Node" ||
		ssrParsed.Config.Method != "aes-256-cfb" || ssrParsed.Config.SsrProtocol != "auth_aes128_md5" ||
		ssrParsed.Config.SsrObfs != "tls1.2_ticket_auth" || ssrParsed.Config.SsrObfsParam != "cdn.example.com" ||
		ssrParsed.Config.SsrProtocolParam != "42:upass" {
		t.Fatalf("SSR parse mismatch: %+v", ssrParsed)
	}
	ssrRe, ok := parser.ParseShareLink(parser.ExportShareLink(ssrParsed.Name, ssrParsed.Config))
	if !ok || ssrRe.Config.SsrProtocol != "auth_aes128_md5" || ssrRe.Config.SsrObfsParam != "cdn.example.com" {
		t.Fatalf("SSR round-trip mismatch: %+v", ssrRe)
	}

	// 2. Juicity
	jLink := "juicity://11111111-2222-3333-4444-555555555555:jpass@198.51.100.11:8443?congestion_control=bbr&sni=j.example&pinned_certchain_sha256=deadbeef#Juicity-Node"
	jParsed, ok := parser.ParseShareLink(jLink)
	if !ok || jParsed.Config.Protocol != model.ProtocolJuicity || jParsed.Config.UUID != "11111111-2222-3333-4444-555555555555" ||
		jParsed.Config.JuicityPinnedCertSha256 != "deadbeef" || jParsed.Config.Sni != "j.example" {
		t.Fatalf("Juicity parse mismatch: %+v", jParsed)
	}
	jRe, ok := parser.ParseShareLink(parser.ExportShareLink(jParsed.Name, jParsed.Config))
	if !ok || jRe.Config.JuicityPinnedCertSha256 != "deadbeef" {
		t.Fatalf("Juicity round-trip mismatch: %+v", jRe)
	}

	// 3. Mieru (port-range + single port)
	mLink := "mierus://alice:msecret@198.51.100.12?port=2012-2022&protocol=UDP&multiplexing=MULTIPLEXING_HIGH&handshake-mode=HANDSHAKE_NO_WAIT&mtu=1380#Mieru-Range"
	mParsed, ok := parser.ParseShareLink(mLink)
	if !ok || mParsed.Config.Protocol != model.ProtocolMieru || mParsed.Config.MieruPortRange != "2012-2022" ||
		mParsed.Config.MieruTransport != "UDP" || mParsed.Config.MieruMultiplexing != "MULTIPLEXING_HIGH" ||
		mParsed.Config.MieruMtu != 1380 {
		t.Fatalf("Mieru parse mismatch: %+v", mParsed)
	}
	mRe, ok := parser.ParseShareLink(parser.ExportShareLink(mParsed.Name, mParsed.Config))
	if !ok || mRe.Config.MieruPortRange != "2012-2022" || mRe.Config.MieruTransport != "UDP" {
		t.Fatalf("Mieru round-trip mismatch: %+v", mRe)
	}

	// 4. TrustTunnel (HTTP/3)
	ttLink := "trusttunnel://bob:ttpass@198.51.100.13:443?quic=1&sni=tt.example&cc=bbr&fp=chrome&health_check=1#TT-H3"
	ttParsed, ok := parser.ParseShareLink(ttLink)
	if !ok || ttParsed.Config.Protocol != model.ProtocolTrustTunnel || !ttParsed.Config.TrustTunnelQuic ||
		!ttParsed.Config.TrustTunnelHealthCheck || ttParsed.Config.UtlsFingerprint != "chrome" {
		t.Fatalf("TrustTunnel parse mismatch: %+v", ttParsed)
	}
	ttRe, ok := parser.ParseShareLink(parser.ExportShareLink(ttParsed.Name, ttParsed.Config))
	if !ok || !ttRe.Config.TrustTunnelQuic || ttRe.Config.Sni != "tt.example" {
		t.Fatalf("TrustTunnel round-trip mismatch: %+v", ttRe)
	}

	// 5. MASQUE
	mqLink := "masque://198.51.100.14:2408?private_key=PRIVB64&public_key=PUBB64&address=172.16.0.2/32,2606:4700:110::2/128&uri=https://cloudflareaccess.com&mtu=1280&sni=consumer-masque.cloudflareclient.com#WARP-MASQUE"
	mqParsed, ok := parser.ParseShareLink(mqLink)
	if !ok || mqParsed.Config.Protocol != model.ProtocolMasque || mqParsed.Config.MasquePrivateKey != "PRIVB64" ||
		mqParsed.Config.MasquePublicKey != "PUBB64" || len(mqParsed.Config.MasqueLocalAddresses) != 2 {
		t.Fatalf("MASQUE parse mismatch: %+v", mqParsed)
	}
	mqRe, ok := parser.ParseShareLink(parser.ExportShareLink(mqParsed.Name, mqParsed.Config))
	if !ok || mqRe.Config.MasquePublicKey != "PUBB64" || len(mqRe.Config.MasqueLocalAddresses) != 2 {
		t.Fatalf("MASQUE round-trip mismatch: %+v", mqRe)
	}

	// 6. OpenVPN (.ovpn file + openvpn:// sharelink)
	ovpnText := `
client
dev tun
proto udp
remote 198.51.100.15 1194
cipher AES-256-GCM
data-ciphers AES-256-GCM:CHACHA20-POLY1305
auth SHA256
key-direction 1
verify-x509-name vpn.example name
tun-mtu 1420
<ca>
-----BEGIN CERTIFICATE-----
TESTCA
-----END CERTIFICATE-----
</ca>
<cert>
-----BEGIN CERTIFICATE-----
TESTCERT
-----END CERTIFICATE-----
</cert>
<key>
-----BEGIN PRIVATE KEY-----
TESTKEY
-----END PRIVATE KEY-----
</key>
<tls-crypt>
-----BEGIN OpenVPN Static key V1-----
TESTTLSCRYPT
-----END OpenVPN Static key V1-----
</tls-crypt>
`
	ovpnItems := parser.ParseSubscriptionContent(ovpnText)
	if len(ovpnItems) != 1 || ovpnItems[0].Config.Protocol != model.ProtocolOpenVPN ||
		ovpnItems[0].Config.Server != "198.51.100.15" || ovpnItems[0].Config.ServerPort != 1194 ||
		ovpnItems[0].Config.OvpnNetwork != "udp" || ovpnItems[0].Config.OvpnTlsCryptType != "tls_crypt" ||
		ovpnItems[0].Config.OvpnKeyDirection != "client" || ovpnItems[0].Config.OvpnMtu != 1420 ||
		!strings.Contains(ovpnItems[0].Config.OvpnCaCert, "TESTCA") {
		t.Fatalf(".ovpn parse mismatch: %+v", ovpnItems)
	}
	ovpnLink := parser.ExportShareLink(ovpnItems[0].Name, ovpnItems[0].Config)
	ovpnRe, ok := parser.ParseShareLink(ovpnLink)
	if !ok || ovpnRe.Config.Protocol != model.ProtocolOpenVPN || !strings.Contains(ovpnRe.Config.OvpnCaCert, "TESTCA") ||
		ovpnRe.Config.OvpnTlsCryptType != "tls_crypt" {
		t.Fatalf("OpenVPN sharelink round-trip mismatch: %+v", ovpnRe)
	}
}

func TestExpandedProtocolsClashYAMLAndConfigBuilder(t *testing.T) {
	clashYAML := `
proxies:
  - name: C-SSR
    type: ssr
    server: 198.51.100.20
    port: 8388
    cipher: chacha20-ietf
    password: pass
    protocol: auth_chain_a
    obfs: tls1.2_ticket_auth
    obfs-param: edge.example
  - name: C-Juicity
    type: juicity
    server: 198.51.100.21
    port: 8443
    uuid: 11111111-2222-3333-4444-555555555555
    password: jpass
    sni: j.example
  - name: C-Mieru
    type: mieru
    server: 198.51.100.22
    port-range: 2012-2022
    transport: TCP
    username: alice
    password: secret
    multiplexing: MULTIPLEXING_MIDDLE
  - name: C-TT
    type: trusttunnel
    server: 198.51.100.23
    port: 443
    username: bob
    password: secret
    quic: true
    sni: tt.example
  - name: C-Masque
    type: masque
    server: 198.51.100.24
    port: 2408
    private-key: PRIV
    public-key: PUB
    ip: 172.16.0.2
    ipv6: 2606:4700:110::2
    sni: consumer-masque.cloudflareclient.com
`
	items := parser.ParseSubscriptionContent(clashYAML)
	if len(items) != 5 {
		t.Fatalf("expected 5 Clash YAML proxies, got %d", len(items))
	}

	profiles := make([]model.ProxyProfile, 0, len(items)+1)
	for i, it := range items {
		profiles = append(profiles, model.ProxyProfile{
			ID:       int64(i + 1),
			Name:     it.Name,
			Protocol: it.Config.Protocol,
			Config:   it.Config,
		})
	}
	ovpnCfg := model.DefaultProxyConfig()
	ovpnCfg.Protocol = model.ProtocolOpenVPN
	ovpnCfg.Server = "198.51.100.25"
	ovpnCfg.ServerPort = 1194
	ovpnCfg.OvpnCaCert = "-----BEGIN CERTIFICATE-----\nDUMMY\n-----END CERTIFICATE-----"
	profiles = append(profiles, model.ProxyProfile{
		ID:       6,
		Name:     "C-OpenVPN",
		Protocol: model.ProtocolOpenVPN,
		Config:   ovpnCfg,
	})

	batchJSON, err := config.BuildBatchUrlTestConfig(profiles, model.DefaultAppSettings())
	if err != nil {
		t.Fatalf("BuildBatchUrlTestConfig failed: %v", err)
	}
	var doc map[string]any
	if err := json.Unmarshal([]byte(batchJSON), &doc); err != nil {
		t.Fatalf("invalid batch JSON: %v", err)
	}
	eps, _ := doc["endpoints"].([]any)
	if len(eps) != 1 {
		t.Fatalf("expected 1 openvpn-client endpoint in batch config, got %d", len(eps))
	}
	epMap, _ := eps[0].(map[string]any)
	if epMap["type"] != "openvpn-client" {
		t.Fatalf("expected openvpn-client endpoint, got %v", epMap["type"])
	}
	obs, _ := doc["outbounds"].([]any)
	types := map[string]bool{}
	for _, ob := range obs {
		if m, ok := ob.(map[string]any); ok {
			if typ, ok := m["type"].(string); ok {
				types[typ] = true
			}
		}
	}
	for _, want := range []string{"shadowsocksr", "juicity", "mieru", "trusttunnel", "masque"} {
		if !types[want] {
			t.Fatalf("expected outbound type %q in batch config, got types=%v", want, types)
		}
	}
}
