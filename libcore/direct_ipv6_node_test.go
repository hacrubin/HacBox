package libcore

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
	mDNS "github.com/miekg/dns"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

func generateNodeTestCertPEM(t *testing.T) (string, string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "hy2.ipv6.test"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.IPv6loopback},
		DNSNames:     []string{"hy2.ipv6.test"},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := string(pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}))
	return certPEM, keyPEM
}

// TestNodeDefaultDNSIsolatedFromDirectIPv6Gate verifies that `dns-node-default`
// shares `dns-direct`'s underlying transport pool without inheriting `directV6=false`
// AAAA suppression or cache poisoning, while `dns-direct` still suppresses direct AAAA
// queries and FakeIP A/AAAA behavior remains intact.
func TestNodeDefaultDNSIsolatedFromDirectIPv6Gate(t *testing.T) {
	setupTempDirs(t)
	defer Stop()

	dnsPC, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	dnsPort := dnsPC.LocalAddr().(*net.UDPAddr).Port
	dnsSrv := &mDNS.Server{
		PacketConn: dnsPC,
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, r *mDNS.Msg) {
			reply := new(mDNS.Msg).SetReply(r)
			if len(r.Question) > 0 && r.Question[0].Qtype == mDNS.TypeAAAA {
				reply.Answer = []mDNS.RR{
					&mDNS.AAAA{
						Hdr:  mDNS.RR_Header{Name: r.Question[0].Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 60},
						AAAA: net.IPv6loopback,
					},
				}
			}
			_ = w.WriteMsg(reply)
		}),
	}
	go dnsSrv.ActivateAndServe()
	defer dnsSrv.Shutdown()

	probeSock, err := net.ListenPacket("udp6", "[::1]:0")
	if err != nil {
		t.Skipf("IPv6 loopback unavailable: %v", err)
	}
	hy2Port := probeSock.LocalAddr().(*net.UDPAddr).Port
	_ = probeSock.Close()

	cert, key := generateNodeTestCertPEM(t)
	serverCfg, _ := json.Marshal(map[string]any{
		"log": map[string]any{"disabled": true},
		"inbounds": []any{
			map[string]any{
				"type":        "hysteria2",
				"listen":      "::1",
				"listen_port": hy2Port,
				"users":       []any{map[string]string{"password": "unit"}},
				"tls":         map[string]any{"enabled": true, "certificate": cert, "key": key},
			},
		},
		"outbounds": []any{map[string]string{"tag": "direct", "type": "direct"}},
	})
	srvCtx, srvCancel := context.WithCancel(newBaseContext())
	defer srvCancel()
	srvOpts, err := parseSingBoxOptions(srvCtx, string(serverCfg))
	if err != nil {
		t.Fatal(err)
	}
	serverBox, err := box.New(box.Options{Context: srvCtx, Options: srvOpts})
	if err != nil {
		t.Fatal(err)
	}
	if err := serverBox.Start(); err != nil {
		t.Fatal(err)
	}
	defer serverBox.Close()

	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer target.Close()

	buildCfg := func(fakeV6 bool) string {
		fake := map[string]any{"type": "fakeip", "tag": "dns-fakeip", "inet4_range": "198.18.0.0/15"}
		if fakeV6 {
			fake["inet6_range"] = "fc00::/18"
		}
		data, _ := json.Marshal(map[string]any{
			"log": map[string]any{"disabled": true},
			"dns": map[string]any{
				"strategy": "prefer_ipv4",
				"servers": []any{
					map[string]any{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": dnsPort},
					map[string]any{"type": "udp", "tag": "dns-node-default", "server": "127.0.0.1", "server_port": dnsPort},
					fake,
				},
				"rules": []any{
					map[string]any{"domain": "website.test", "query_type": []string{"A", "AAAA"}, "server": "dns-fakeip"},
					map[string]any{"domain": "direct-site.test", "server": "dns-direct"},
				},
				"final": "dns-direct",
			},
			"outbounds": []any{
				map[string]any{
					"tag":         "proxy",
					"type":        "hysteria2",
					"server":      "hy2.ipv6.test",
					"server_port": hy2Port,
					"password":    "unit",
					"tls":         map[string]any{"enabled": true, "server_name": "hy2.ipv6.test", "certificate": cert},
				},
				map[string]any{
					"tag":             "direct",
					"type":            "direct",
					"domain_resolver": map[string]any{"server": "dns-direct", "strategy": "ipv4_only"},
				},
			},
			"route": map[string]any{
				"final":                   "proxy",
				"default_domain_resolver": "dns-node-default",
			},
		})
		return string(data)
	}

	for _, tc := range []struct {
		name     string
		directV6 bool
		fakeV6   bool
	}{
		{"gate_off_fakev4", false, false},
		{"gate_on_fakev4", true, false},
		{"gate_off_fakev6", false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			SetDirectIpv6Enabled(tc.directV6)
			raw := buildCfg(tc.fakeV6)

			ms, err := UrlTest(raw, "proxy", target.URL+"/generate_204", 2500)
			if err != nil || ms < 1 {
				t.Fatalf("UrlTest failed: ms=%d err=%v", ms, err)
			}

			if err := Start(raw, -1, nil); err != nil {
				t.Fatalf("Start failed: %v", err)
			}
			defer Stop()
			SetDirectIpv6Enabled(tc.directV6)

			router := service.FromContext[adapter.DNSRouter](mainCtx)
			exchange := func(domain string, qtype uint16) *mDNS.Msg {
				q := new(mDNS.Msg)
				q.SetQuestion(mDNS.Fqdn(domain), qtype)
				resp, err := router.Exchange(context.Background(), q, adapter.DNSQueryOptions{})
				if err != nil {
					t.Fatalf("DNS exchange(%s, %d) failed: %v", domain, qtype, err)
				}
				return resp
			}

			// Pre-query the proxy server domain via dns-direct while gate is off to verify
			// dns-direct's empty AAAA cache entry cannot poison dns-node-default.
			directNodeResp := exchange("hy2.ipv6.test", mDNS.TypeAAAA)
			wantDirectAnswers := 0
			if tc.directV6 {
				wantDirectAnswers = 1
			}
			if len(directNodeResp.Answer) != wantDirectAnswers {
				t.Fatalf("dns-direct AAAA(hy2.ipv6.test) answers=%d, want %d", len(directNodeResp.Answer), wantDirectAnswers)
			}

			// Direct website domain must still obey directV6 gate.
			directSiteResp := exchange("direct-site.test", mDNS.TypeAAAA)
			if len(directSiteResp.Answer) != wantDirectAnswers {
				t.Fatalf("dns-direct AAAA(direct-site.test) answers=%d, want %d", len(directSiteResp.Answer), wantDirectAnswers)
			}

			// Now dial through the AAAA-only Hysteria2 proxy using dns-node-default.
			ob := lookupDialer(mainBox, "proxy")
			tr := &http.Transport{
				DialContext: func(c context.Context, _, addr string) (net.Conn, error) {
					return ob.DialContext(c, "tcp", M.ParseSocksaddr(addr))
				},
				DisableKeepAlives: true,
			}
			defer tr.CloseIdleConnections()
			cl := http.Client{Transport: tr, Timeout: 2500 * time.Millisecond}
			resp, err := cl.Get(target.URL + "/generate_204")
			if err != nil {
				t.Fatalf("runtime proxy request failed with directV6=%v: %v", tc.directV6, err)
			}
			resp.Body.Close()
			if resp.StatusCode != http.StatusNoContent {
				t.Fatalf("runtime status = %d, want 204", resp.StatusCode)
			}

			// FakeIP A/AAAA behavior must remain unaffected.
			if a := exchange("website.test", mDNS.TypeA); len(a.Answer) != 1 {
				t.Fatalf("FakeIP A answers=%d, want 1", len(a.Answer))
			}
			wantFakeAAAA := 0
			if tc.fakeV6 {
				wantFakeAAAA = 1
			}
			if aaaa := exchange("website.test", mDNS.TypeAAAA); len(aaaa.Answer) != wantFakeAAAA {
				t.Fatalf("FakeIP AAAA answers=%d, want %d (fakeV6=%v)", len(aaaa.Answer), wantFakeAAAA, tc.fakeV6)
			}
			_ = fmt.Sprintf("verified %s", tc.name)
		})
	}
}

func TestRealmNormalizedURLStartsSingBox(t *testing.T) {
	setupTempDirs(t)
	for _, rawURL := range []string{"https://coord.example:443", "coord.example:443", "https://[2001:db8::1]:8443"} {
		t.Run(rawURL, func(t *testing.T) {
			cfg := topology.ProxyConfig{
				Server:     "fallback.example",
				RealmUrl:   rawURL,
				RealmId:    "lab",
				RealmToken: "unit",
				Password:   "unit",
				TlsEnabled: true,
			}
			ob := topology.BuildProxyOutbound(cfg, "HYSTERIA2", "proxy", "", "", "")
			raw, err := json.Marshal(map[string]any{
				"log":       map[string]any{"disabled": true},
				"outbounds": []any{ob},
			})
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(newBaseContext())
			defer cancel()
			options, err := parseSingBoxOptions(ctx, string(raw))
			if err != nil {
				t.Fatalf("parseSingBoxOptions(%s): %v", rawURL, err)
			}
			core, err := box.New(box.Options{Context: ctx, Options: options})
			if err != nil {
				t.Fatalf("box.New(%s): %v", rawURL, err)
			}
			_ = core.Close()
		})
	}
}

func TestInvalidRealmRejectedAtRuntime(t *testing.T) {
	setupTempDirs(t)
	for _, tc := range []struct{ name, url string }{
		{"userinfo", "https://demo:synthetic@coord.example:443"},
		{"bad_scheme", "ftp://coord.example:443"},
		{"bad_port", "https://coord.example:70000"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, _, ok := topology.NormalizeRealmURL(tc.url); ok {
				t.Fatal("invalid URL accepted by NormalizeRealmURL")
			}
			cfg := topology.ProxyConfig{
				Server:     "fallback.example",
				RealmUrl:   tc.url,
				RealmId:    "lab",
				RealmToken: "unit",
				Password:   "unit",
				TlsEnabled: true,
			}
			ob := topology.BuildProxyOutbound(cfg, "HYSTERIA2", "proxy", "", "", "")
			realm, _ := ob["realm"].(map[string]any)
			if got := realm["server_url"]; got != "" {
				t.Fatalf("invalid realm URL leaked into outbound config: got %q, want empty", got)
			}
			raw, err := json.Marshal(map[string]any{
				"log":       map[string]any{"disabled": true},
				"outbounds": []any{ob},
			})
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(newBaseContext())
			defer cancel()
			options, err := parseSingBoxOptions(ctx, string(raw))
			if err != nil {
				return
			}
			core, err := box.New(box.Options{Context: ctx, Options: options})
			if err == nil {
				_ = core.Close()
				t.Fatal("invalid realm outbound was unexpectedly accepted by box.New")
			}
		})
	}
}

func TestParseFullSubscriptionJsonNeverEmitsNullSlices(t *testing.T) {
	rawYAML := "proxies:\n  - {name: entry, type: socks5, server: new.example, port: 0}\nproxy-groups:\n  - {name: picker, type: select, proxies: [entry]}\n"
	out, err := ParseFullSubscriptionJson(rawYAML)
	if err != nil {
		t.Fatalf("ParseFullSubscriptionJson failed: %v", err)
	}
	var parsed map[string]any
	if err := json.Unmarshal([]byte(out), &parsed); err != nil {
		t.Fatalf("invalid JSON from bridge: %v", err)
	}
	proxies, ok := parsed["proxies"].([]any)
	if !ok || len(proxies) != 0 {
		t.Fatalf("expected non-null empty proxies array [], got %#v (raw=%s)", parsed["proxies"], out)
	}
	warnings, ok := parsed["warnings"].([]any)
	if !ok || len(warnings) == 0 {
		t.Fatalf("expected non-empty warnings array, got %#v", parsed["warnings"])
	}
}

func TestParseFullSubscriptionJsonRejectsUnsupportedGoRe2Filter(t *testing.T) {
	for _, tc := range []struct {
		name  string
		expr  string
		valid bool
	}{
		{"literal", "^TW01$", true},
		{"named_capture", "^(?<region>TW)[0-9]+$", true},
		{"posix_digit", "^TW[[:digit:]]+$", true},
		{"octal_escape", `^\124W01$`, true},
		{"lookahead", "^(?!office).*", true},
		{"lookbehind", "(?<=TW)01", false},
		{"unclosed", "[unclosed", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			raw := fmt.Sprintf(`proxies:
  - {name: TW01, type: socks5, server: entry.example, port: 1080}
  - {name: office, type: socks5, server: office.example, port: 1080, dialer-proxy: pool}
proxy-groups:
  - {name: pool, type: select, include-all: true, filter: '%s'}
`, tc.expr)
			out, err := ParseFullSubscriptionJson(raw)
			if !tc.valid {
				if err == nil {
					t.Fatalf("unsupported RE2 filter %q was accepted", tc.expr)
				}
				return
			}
			if err != nil {
				t.Fatalf("valid Go RE2 filter %q rejected: %v", tc.expr, err)
			}
			var bundle subscription.ParsedBundle
			if err := json.Unmarshal([]byte(out), &bundle); err != nil {
				t.Fatal(err)
			}
			if !bundle.ValidatedByCore {
				t.Fatal("expected validatedByCore=true from bridge")
			}
			if len(bundle.PolicyGroups) != 1 || len(bundle.PolicyGroups[0].MatchedDynamicNodes) != 1 || bundle.PolicyGroups[0].MatchedDynamicNodes[0] != "TW01" {
				t.Fatalf("expected matchedDynamicNodes=[TW01], got %+v", bundle.PolicyGroups)
			}
		})
	}

	// Invalid provider filter must also be rejected at bridge boundary.
	badProv := `proxy-providers:
  a: {type: http, url: "http://127.0.0.1:1/a", filter: "["}
proxy-groups:
  - {name: A-only, type: select, use: [a]}
`
	if _, err := ParseFullSubscriptionJson(badProv); err == nil {
		t.Fatal("invalid proxy-provider filter was accepted by ParseFullSubscriptionJson")
	}
}

func TestBridgeStreamingProviderAndDeterministicOrder(t *testing.T) {
	// 1. Delayed body after flushed headers must succeed through ParseFullSubscriptionWithProvidersJson.
	streamSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		time.Sleep(75 * time.Millisecond)
		fmt.Fprintln(w, "proxies:\n  - {name: Direct, type: socks5, server: a.example, port: 1080}")
	}))
	defer streamSrv.Close()
	streamYAML := fmt.Sprintf(`proxy-providers:
  a: {type: http, url: %s/a}
proxy-groups:
  - {name: entry, type: select, use: [a]}
`, streamSrv.URL)
	data, err := ParseFullSubscriptionWithProvidersJson(streamYAML, 0, "")
	if err != nil {
		t.Fatalf("streamed provider bridge failed: %v", err)
	}
	var streamed subscription.ParsedBundle
	if err := json.Unmarshal([]byte(data), &streamed); err != nil {
		t.Fatal(err)
	}
	if len(streamed.ProviderFetchFailures) != 0 || len(streamed.Proxies) != 1 || streamed.Proxies[0].Config.SourceProvider != "a" {
		t.Fatalf("streamed provider lost data or provenance: %+v", streamed)
	}
	if len(streamed.PolicyGroups) != 1 || len(streamed.PolicyGroups[0].ProviderMemberIndices) != 1 || streamed.PolicyGroups[0].ProviderMemberIndices[0] != 0 {
		t.Fatalf("expected concrete providerMemberIndices=[0], got %+v", streamed.PolicyGroups)
	}

	// 2. Repeated parses of two providers with colliding names must always produce identical deterministic order.
	dupSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host := r.URL.Path[1:]
		fmt.Fprintf(w, "proxies:\n  - {name: Berlin01, type: socks5, server: %s.example, port: 1080}\n", host)
	}))
	defer dupSrv.Close()
	dupYAML := fmt.Sprintf(`proxy-providers:
  a: {type: http, url: %s/a}
  b: {type: http, url: %s/b}
proxy-groups:
  - {name: both, type: select, use: [a, b]}
`, dupSrv.URL, dupSrv.URL)
	for i := 0; i < 32; i++ {
		out, err := ParseFullSubscriptionWithProvidersJson(dupYAML, 0, "")
		if err != nil {
			t.Fatal(err)
		}
		var b subscription.ParsedBundle
		if err := json.Unmarshal([]byte(out), &b); err != nil {
			t.Fatal(err)
		}
		if len(b.Proxies) != 2 || b.Proxies[0].ProviderName != "a" || b.Proxies[0].Config.Server != "a.example" {
			t.Fatalf("parse %d nondeterministic provider order: %+v", i, b.Proxies)
		}
	}
}

func TestBridgeSourceNameFilterAndSameProviderDetourIndex(t *testing.T) {
	child := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "proxies:\n  - {name: Berlin01, type: socks5, server: b.example, port: 1080}\n  - {name: Safe, type: socks5, server: safe.example, port: 1080, dialer-proxy: Berlin01}\n")
	}))
	defer child.Close()
	for _, tc := range []struct {
		field     string
		wantIndex int
	}{
		{"filter", 1},
		{"exclude-filter", 2},
	} {
		t.Run(tc.field, func(t *testing.T) {
			raw := fmt.Sprintf("proxies:\n  - {name: Berlin01, type: socks5, server: inline.example, port: 1080}\nproxy-providers:\n  b: {type: http, url: %s/b}\nproxy-groups:\n  - {name: B-only, type: select, use: [b], %s: '^Berlin01$'}\n", child.URL, tc.field)
			data, err := ParseFullSubscriptionWithProvidersJson(raw, 0, "")
			if err != nil {
				t.Fatal(err)
			}
			var bundle subscription.ParsedBundle
			if err := json.Unmarshal([]byte(data), &bundle); err != nil {
				t.Fatal(err)
			}
			if len(bundle.Proxies) != 3 || len(bundle.PolicyGroups) != 1 {
				t.Fatalf("unexpected fixture size: %+v", bundle)
			}
			indices := bundle.PolicyGroups[0].ProviderMemberIndices
			if len(indices) != 1 || indices[0] != tc.wantIndex {
				t.Fatalf("%s: providerMemberIndices=%v, want [%d]", tc.field, indices, tc.wantIndex)
			}
			if bundle.Proxies[2].DialerProxyIndex == nil || *bundle.Proxies[2].DialerProxyIndex != 1 {
				t.Fatalf("expected Safe detour to resolve to same-provider index 1, got %v", bundle.Proxies[2].DialerProxyIndex)
			}
		})
	}
}

func TestBridgePolicyGroupPrecedenceOverSameProviderNode(t *testing.T) {
	child := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "proxies:\n  - {name: gateway, type: socks5, server: new.example, port: 1080}\n  - {name: office, type: socks5, server: office.example, port: 1080, dialer-proxy: gateway}\n")
	}))
	defer child.Close()

	raw := fmt.Sprintf(`proxies:
  - {name: old-entry, type: socks5, server: old.example, port: 1080}
proxy-providers:
  b: {type: http, url: %s/b}
proxy-groups:
  - {name: gateway, type: select, proxies: [old-entry]}
  - {name: B-only, type: select, use: [b]}
`, child.URL)

	data, err := ParseFullSubscriptionWithProvidersJson(raw, 0, "")
	if err != nil {
		t.Fatal(err)
	}
	var bundle subscription.ParsedBundle
	if err := json.Unmarshal([]byte(data), &bundle); err != nil {
		t.Fatal(err)
	}
	if !bundle.ValidatedByCore {
		t.Fatal("expected validatedByCore=true")
	}
	var office *subscription.ParsedProxy
	for i := range bundle.Proxies {
		if bundle.Proxies[i].Name == "office" {
			office = &bundle.Proxies[i]
		}
	}
	if office == nil {
		t.Fatalf("office proxy missing: %+v", bundle.Proxies)
	}
	if office.DialerProxyIndex != nil {
		t.Fatalf("expected bridge to keep policy group precedence (dialerProxyIndex == nil), got %d", *office.DialerProxyIndex)
	}
}
