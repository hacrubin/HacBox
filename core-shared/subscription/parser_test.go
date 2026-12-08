package subscription

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestParseFullConfigClashProxyServerNameserverAndXHTTP(t *testing.T) {
	yamlDoc := `
dns:
  proxy-server-nameserver:
    - system
    - https://doh-proxy.example:44443/dns-query/tok#DIRECT
    - https://doh-backup.example:44443/dns-query
  proxy-server-nameserver-policy:
    "+.special.example": "https://special-dns.example/dns-query?k=1#PROXY"
  nameserver-policy:
    "+.mid.example": "tls://mid-dns.example:853"
proxies:
  - name: Node-Default
    type: anytls
    server: node1.carrier.example
    port: 443
    password: secret
  - name: Node-Special
    type: anytls
    server: edge.special.example
    port: 443
    password: secret
  - name: Node-Mid
    type: anytls
    server: edge.mid.example
    port: 443
    password: secret
  - name: Node-IP
    type: anytls
    server: 198.51.100.10
    port: 443
    password: secret
  - name: Node-XHTTP
    type: vless
    server: xhttp.carrier.example
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    tls: true
    xhttp-opts:
      path: /xh
      mode: stream-one
      headers:
        Host: cdn.carrier.example
        X-Test: "1"
      x-padding-bytes: "100-200"
      no-grpc-header: true
proxy-groups:
  - name: Proxy
    type: select
    proxies:
      - Node-Default
rules:
  - MATCH,Proxy
`
	bundle, err := ParseFullConfig(yamlDoc)
	if err != nil {
		t.Fatalf("ParseFullConfig failed: %v", err)
	}
	if len(bundle.Proxies) != 5 {
		t.Fatalf("expected 5 proxies, got %d", len(bundle.Proxies))
	}
	if bundle.Proxies[0].Config.ServerDns != "https://doh-proxy.example:44443/dns-query/tok" {
		t.Fatalf("Node-Default ServerDns mismatch: %q", bundle.Proxies[0].Config.ServerDns)
	}
	if bundle.Proxies[1].Config.ServerDns != "https://special-dns.example/dns-query?k=1" {
		t.Fatalf("Node-Special ServerDns mismatch: %q", bundle.Proxies[1].Config.ServerDns)
	}
	if bundle.Proxies[2].Config.ServerDns != "tls://mid-dns.example:853" {
		t.Fatalf("Node-Mid ServerDns mismatch: %q", bundle.Proxies[2].Config.ServerDns)
	}
	if bundle.Proxies[3].Config.ServerDns != "" {
		t.Fatalf("IP literal server must not receive ServerDns, got %q", bundle.Proxies[3].Config.ServerDns)
	}
	xh := bundle.Proxies[4].Config
	if xh.Transport != "xhttp" || xh.TransportPath != "/xh" || xh.TransportHost != "cdn.carrier.example" || xh.XhttpMode != "stream-one" {
		t.Fatalf("Node-XHTTP fields mismatch: %+v", xh)
	}
	if !strings.Contains(xh.XhttpExtra, `"xPaddingBytes":"100-200"`) || !strings.Contains(xh.XhttpExtra, `"noGRPCHeader":true`) {
		t.Fatalf("Node-XHTTP extra mismatch: %q", xh.XhttpExtra)
	}
}

func TestParseFullConfigRejectsRoutingOnlySingBoxSkeleton(t *testing.T) {
	skeleton := `{
  "outbounds": [
    {"type": "selector", "tag": "proxy", "outbounds": ["auto"]},
    {"type": "urltest", "tag": "auto", "outbounds": []},
    {"type": "direct", "tag": "direct"}
  ]
}`
	if bundle, err := ParseFullConfig(skeleton); err == nil || bundle != nil {
		t.Fatalf("expected routing-only sing-box skeleton to fail ParseFullConfig, got bundle=%+v err=%v", bundle, err)
	}
}

func TestMergeProviderProxiesInheritsParentDNSConfig(t *testing.T) {
	mainYAML := `
dns:
  proxy-server-nameserver:
    - https://parent-doh.example:8443/dns-query?k=parent#DIRECT
  proxy-server-nameserver-policy:
    "+.special.example": "https://policy-doh.example/dns-query?tenant=1"
proxy-providers:
  subA:
    type: http
    url: https://provider.example/nodes.yaml
proxy-groups:
  - name: Proxy
    type: select
    use:
      - subA
rules:
  - MATCH,Proxy
`
	bundle, err := ParseFullConfig(mainYAML)
	if err != nil {
		t.Fatalf("ParseFullConfig failed: %v", err)
	}
	providerYAML := `
proxies:
  - name: Provider-Default
    type: anytls
    server: node.general.example
    port: 443
    password: secret
  - name: Provider-Policy
    type: anytls
    server: edge.special.example
    port: 443
    password: secret
`
	added := MergeProviderProxies(bundle, bundle.ProxyProviders[0], providerYAML)
	if added != 2 || len(bundle.Proxies) != 2 {
		t.Fatalf("expected 2 merged provider proxies, added=%d len=%d", added, len(bundle.Proxies))
	}
	if bundle.Proxies[0].Config.ServerDns != "https://parent-doh.example:8443/dns-query?k=parent" {
		t.Fatalf("provider node did not inherit parent proxy-server-nameserver: %q", bundle.Proxies[0].Config.ServerDns)
	}
	if bundle.Proxies[1].Config.ServerDns != "https://policy-doh.example/dns-query?tenant=1" {
		t.Fatalf("provider node did not inherit parent policy DNS: %q", bundle.Proxies[1].Config.ServerDns)
	}
}

func TestFetchAndMergeProxyProvidersRecordsFailures(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "upstream overloaded", http.StatusServiceUnavailable)
	}))
	defer srv.Close()

	mainYAML := `
proxy-providers:
  brokenSub:
    type: http
    url: ` + srv.URL + `
proxy-groups:
  - name: Proxy
    type: select
    use:
      - brokenSub
`
	bundle, err := ParseFullConfig(mainYAML)
	if err != nil {
		t.Fatalf("ParseFullConfig failed: %v", err)
	}
	FetchAndMergeProxyProviders(context.Background(), bundle, 0, "")
	if len(bundle.ProviderFetchFailures) != 1 || bundle.ProviderFetchFailures[0] != "brokenSub" {
		t.Fatalf("expected ProviderFetchFailures=[brokenSub], got %v (warnings=%v)", bundle.ProviderFetchFailures, bundle.Warnings)
	}
}

func TestExtractClashXhttpExtraMergesSiblingFields(t *testing.T) {
	yamlDoc := `
proxies:
  - name: XHTTP-MapExtra
    type: vless
    server: xh.example.com
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    tls: true
    network: xhttp
    xhttp-opts:
      path: /xh
      mode: packet-up
      x-padding-bytes: "100-200"
      no-grpc-header: true
      headers:
        Host: cdn.example.com
        X-Sibling: "keep-me"
        X-Overlap: "from-sibling"
      extra:
        scMaxEachPostBytes: "500000"
        headers:
          X-Overlap: "from-extra"
          X-Extra-Only: "extra-val"
  - name: XHTTP-StringExtra
    type: vless
    server: xh2.example.com
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    tls: true
    network: xhttp
    xhttp-opts:
      path: /xh2
      x-padding-bytes: "200-400"
      headers:
        Host: cdn2.example.com
        X-Custom: "hello"
      extra: '{"scMinPostsIntervalMs":"30"}'
`
	bundle, err := ParseFullConfig(yamlDoc)
	if err != nil || len(bundle.Proxies) != 2 {
		t.Fatalf("ParseFullConfig failed: err=%v len=%d", err, len(bundle.Proxies))
	}
	var ex1 map[string]any
	if err := json.Unmarshal([]byte(bundle.Proxies[0].Config.XhttpExtra), &ex1); err != nil {
		t.Fatalf("unmarshal XhttpExtra[0] failed: %v raw=%q", err, bundle.Proxies[0].Config.XhttpExtra)
	}
	if bundle.Proxies[0].Config.TransportHost != "cdn.example.com" {
		t.Fatalf("expected Host in TransportHost, got %q", bundle.Proxies[0].Config.TransportHost)
	}
	if ex1["xPaddingBytes"] != "100-200" || ex1["noGRPCHeader"] != true || ex1["scMaxEachPostBytes"] != "500000" {
		t.Fatalf("merged fields mismatch: %+v", ex1)
	}
	hdrs1, _ := ex1["headers"].(map[string]any)
	if hdrs1["X-Sibling"] != "keep-me" || hdrs1["X-Overlap"] != "from-extra" || hdrs1["X-Extra-Only"] != "extra-val" {
		t.Fatalf("merged headers mismatch: %+v", hdrs1)
	}
	if _, hasHost := hdrs1["Host"]; hasHost {
		t.Fatalf("Host header must not leak into XhttpExtra.headers: %+v", hdrs1)
	}

	var ex2 map[string]any
	if err := json.Unmarshal([]byte(bundle.Proxies[1].Config.XhttpExtra), &ex2); err != nil {
		t.Fatalf("unmarshal XhttpExtra[1] failed: %v raw=%q", err, bundle.Proxies[1].Config.XhttpExtra)
	}
	if ex2["xPaddingBytes"] != "200-400" || ex2["scMinPostsIntervalMs"] != "30" {
		t.Fatalf("string extra merge mismatch: %+v", ex2)
	}
	hdrs2, _ := ex2["headers"].(map[string]any)
	if hdrs2["X-Custom"] != "hello" {
		t.Fatalf("sibling header lost when extra was JSON string: %+v", hdrs2)
	}
}
