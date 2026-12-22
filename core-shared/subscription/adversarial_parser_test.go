package subscription

import (
	"encoding/base64"
	"strings"
	"testing"
)

func TestDecodeClashDuplicateKeysLastWinsAndPreservesLeadingZeros(t *testing.T) {
	yamlDoc := `
proxies:
  - name: 00123
    type: socks5
    server: 1.2.3.4
    port: "1080"
    username: 001234
    password: 005678
    udp: true
    udp: false
  - name: "Reality-Node"
    type: vless
    server: 1.2.3.5
    port: 443
    uuid: 11111111-1111-1111-1111-111111111111
    tls: true
    servername: example.com
    reality-opts:
      public-key: pubkey123
      short-id: 001234
proxy-groups:
  - name: "Proxy"
    type: select
    proxies:
      - "00123"
      - "Reality-Node"
rules:
  - MATCH,Proxy
`
	bundle, err := ParseFullConfig(yamlDoc)
	if err != nil {
		t.Fatalf("ParseFullConfig failed on duplicate key YAML: %v", err)
	}
	if len(bundle.Proxies) != 2 {
		t.Fatalf("got %d proxies, want 2", len(bundle.Proxies))
	}
	s5 := bundle.Proxies[0]
	if s5.Name != "00123" || s5.Config.Username != "001234" || s5.Config.Password != "005678" {
		t.Fatalf("scalar coercion corrupted fields: name=%q user=%q pass=%q", s5.Name, s5.Config.Username, s5.Config.Password)
	}
	if !s5.Config.TCPOnly {
		t.Fatalf("expected last duplicate key udp: false to win (TCPOnly=true)")
	}
	rl := bundle.Proxies[1]
	if rl.Config.RealityShortId != "001234" {
		t.Fatalf("short-id=%q, want 001234", rl.Config.RealityShortId)
	}
}

func TestDecodeEnvelopeWhitespaceWrappedBase64AndFragmentPlus(t *testing.T) {
	rawYAML := "proxies:\n  - name: demo\n    type: socks5\n    server: 1.1.1.1\n    port: 1080\n"
	enc := base64.StdEncoding.EncodeToString([]byte(rawYAML))
	wrapped := enc[:20] + " \r\n " + enc[20:40] + "\t\n" + enc[40:]
	dec := DecodeEnvelope(wrapped)
	if !strings.Contains(dec, "proxies:") {
		t.Fatalf("DecodeEnvelope failed to unwrap whitespace-wrapped base64: %q", dec)
	}

	p, ok := ParseProviderLink("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#HK+IEPL%2001")
	if !ok {
		t.Fatal("ParseProviderLink failed")
	}
	if p.Name != "HK+IEPL 01" {
		t.Fatalf("fragment '+' corrupted: got %q, want %q", p.Name, "HK+IEPL 01")
	}
}
