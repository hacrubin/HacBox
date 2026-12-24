package agentmcp

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

func responseFixture(t *testing.T, h func(*Call) (any, error)) func(string) string {
	t.Helper()
	keys := credentials(t)
	m := New(h)
	t.Cleanup(func() { m.Close() })
	if err := m.Configure(Config{Tailnet: true}, keys, nil); err != nil {
		t.Fatal(err)
	}
	ep := &endpoint{manager: m, kind: "tailnet", verify: func(context.Context, string) bool { return true }}
	return func(body string) string {
		w := request(ep, "/mcp", keys.BearerToken, body, nil)
		if w.Code != 200 {
			t.Fatalf("unexpected HTTP status %d", w.Code)
		}
		return w.Body.String()
	}
}

func TestScrubResolverAndRuleFields(t *testing.T) {
	const name = "HongKong-Premium-IPLC-Streaming-01"
	const tag = "geosite-category-games-cn-extras"
	const domain = "+.verylongdomainnameusedforstreamingservices.example.test"
	const dns = "https://resolver.example.test/dns-query"
	call := responseFixture(t, func(*Call) (any, error) {
		return object{
			"name": name, "speed": "HK@1Gbps", "remoteDns": dns, "directDns": "tls://192.0.2.1:853",
			"rules": []object{{"domains": []string{domain, "user@private.example.test"}, "ruleSets": []string{tag, "../private"}}},
			"bad":   []string{dns, "token:private", strings.Repeat("QZ3u", 9), "user@private.example.test"},
		}, nil
	})
	for _, req := range []string{readStatus, `{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"hacbox://routing"}}`} {
		response := call(req)
		for _, want := range []string{name, tag, domain, "HK@1Gbps", dns, "tls://192.0.2.1:853"} {
			if !strings.Contains(response, want) {
				t.Fatalf("redacted valid %q", want)
			}
		}
		if strings.Count(response, dns) != 1 || strings.Contains(response, "private") || strings.Contains(response, "QZ3u") {
			t.Fatal("unsafe label in response")
		}
	}
	for _, valid := range []string{"local", "192.0.2.1", "2001:db8::1", "https://192.0.2.1/dns-query", "quic://resolver.example.test", "dhcp://auto", "udp://[2001:db8::1]:53", "tcp://192.0.2.1", "h3://resolver.example.test/dns-query"} {
		if RedactDNS(valid) != valid {
			t.Errorf("lost allowed DNS %q", valid)
		}
	}
	for _, bad := range []string{"https://user:private@resolver.example.test", "https://resolver.example.test/?", "https://resolver.example.test/dns-query?key=private", "https://resolver.example.test/dns-query#private", "https://resolver.example.test/private", "https://resolver.example.test/%64ns-query", "http://resolver.example.test", "tls://resolver.example.test:65536", "udp://[fe80::1%25en0]:53", "udp://*.example.test"} {
		if RedactDNS(bad) != "[redacted]" {
			t.Error("unsafe resolver")
		}
	}
	if got := DomainListLabel("office.example.test, corp.example.test"); got != "office.example.test, corp.example.test" {
		t.Fatalf("unexpected domain list label: %q", got)
	}
	if DomainListLabel("https://evil.test/a, office.example.test") != "[redacted]" {
		t.Fatal("unsafe domain list allowed")
	}
	if got := CIDRListLabel("10.0.0.0/8, 172.16.0.0/12, fe80::/10"); got != "10.0.0.0/8, 172.16.0.0/12, fe80::/10" {
		t.Fatalf("unexpected cidr list label: %q", got)
	}
	if CIDRListLabel("10.0.0.0/8, not-a-cidr") != "[redacted]" {
		t.Fatal("unsafe cidr list allowed")
	}
	// Policy group tags with non-ASCII names must survive while ruleset tags apply strict RuleSetLabel.
	listCall := responseFixture(t, func(*Call) (any, error) {
		return object{
			"localDnsDomainSuffixes": "office.example.test, intranet.local",
			"bypassLanCidrs":         "10.0.0.0/8, 192.168.0.0/16, fe80::/10",
			"groups":                 []object{{"tag": "节点选择", "type": "selector"}},
			"ruleSets":               []object{{"tag": "geosite-private", "sourceType": "BUNDLED"}, {"tag": "../escape", "sourceType": "REMOTE"}},
		}, nil
	})
	resp := listCall(readStatus)
	for _, want := range []string{"office.example.test, intranet.local", "10.0.0.0/8, 192.168.0.0/16, fe80::/10", "节点选择", "geosite-private"} {
		if !strings.Contains(resp, want) {
			t.Fatalf("missing expected value %q in %s", want, resp)
		}
	}
	if strings.Contains(resp, "../escape") {
		t.Fatal("unsafe ruleset tag leaked")
	}
}

func TestHTTPToolFailureCodes(t *testing.T) {
	var cause error
	post := responseFixture(t, func(*Call) (any, error) { return nil, cause })
	check := func(err error, want string, number int) {
		t.Helper()
		cause = err
		raw := post(readStatus)
		var reply struct {
			Result struct {
				IsError bool
				Content []struct{ Text string }
			}
		}
		if json.Unmarshal([]byte(raw), &reply) != nil || !reply.Result.IsError || len(reply.Result.Content) != 1 || strings.Contains(raw, "private") {
			t.Fatal("unsafe error envelope")
		}
		var result operationError
		if json.Unmarshal([]byte(reply.Result.Content[0].Text), &result) != nil || result.Code != want || result.RPCCode != number || result.Message == "" {
			t.Fatal("unexpected failure code", want)
		}
	}
	for code, name := range map[int]string{-32000: "operation_failed", -32010: "ambiguous_name", -32011: "port_conflict", -32012: "core_stopped", -32006: "desktop_required", -32003: "permission_denied", -32602: "invalid_parameters", -32005: "config_rejected"} {
		check(RPCFailure(code), name, code)
		check(HostFailure(name), name, code)
	}
	check(ErrInvalid, "invalid_parameters", -32602)
	check(errors.New("private exception"), "operation_failed", -32000)
	check(HostFailure("private"), "operation_failed", -32000)
	check(RPCFailure(42), "operation_failed", -32000)
	cause = RPCFailure(-32012)
	res := post(`{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"hacbox://status"}}`)
	if !strings.Contains(res, `"code":-32012`) || strings.Contains(res, "isError") {
		t.Fatal("wrong resource error format")
	}
	invalid := post(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"unknown"}}`)
	if !strings.Contains(invalid, `"code":-32602`) || strings.Contains(invalid, "isError") {
		t.Fatal("malformed tool calls must use RPC errors")
	}
}
