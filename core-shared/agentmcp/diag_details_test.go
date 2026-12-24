package agentmcp

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
)

type fixtureFakeIPStore struct {
	adapter.FakeIPStore
	prefix netip.Prefix
}

func (s fixtureFakeIPStore) Contains(ip netip.Addr) bool { return s.prefix.Contains(ip) }

func TestDNSAnswerClassification(t *testing.T) {
	for _, test := range []struct {
		ip, masked, category string
	}{
		{"198.18.2.3", "198.18.*.*", "fakeip"},
		{"198.19.2.3", "198.19.*.*", "fakeip"},
		{"127.0.0.1", "127.0.*.*", "loopback"},
		{"0.0.0.0", "0.0.*.*", "unspecified"},
		{"10.23.4.5", "10.23.*.*", "private"},
		{"198.51.100.7", "198.51.*.*", "public"},
		{"::ffff:192.168.3.1", "192.168.*.*", "private"},
		{"::", "0000:0000:*:*:*:*:*:*", "unspecified"},
		{"::1", "0000:0000:*:*:*:*:*:*", "loopback"},
		{"fe80::7%zone", "fe80:0000:*:*:*:*:*:*", "private"},
		{"fd12::42", "fd12:0000:*:*:*:*:*:*", "private"},
		{"2001:db8::81", "2001:0db8:*:*:*:*:*:*", "public"},
	} {
		got := maskDNSAnswer(netip.MustParseAddr(test.ip), nil)
		if got.Masked != test.masked || got.Category != test.category {
			t.Errorf("unexpected mask or class for %s: %+v", test.ip, got)
		}
	}
	store := fixtureFakeIPStore{prefix: netip.MustParsePrefix("fd12::/48")}
	if got := maskDNSAnswer(netip.MustParseAddr("fd12::42"), store); got.Category != "fakeip" {
		t.Fatal("configured IPv6 fake range ignored")
	}
}

func TestConnectionMetadata(t *testing.T) {
	var r Ring
	for _, test := range []struct {
		dst, mask, process, name, message, reason string
	}{
		{"private.example.test:443", "***", `C:\hidden\App.exe`, "App.exe", "connection refused", "connection_refused"},
		{"192.0.2.7:443", "***.***.***.***", "/hidden/client", "client", "deadline exceeded", "timeout"},
		{"[2001:db8::99]:443", "****:****::", "org.example.app", "org.example.app", "unknown", "handshake_failed"},
		{"private.example.test:443", "***", "https://example.test/hidden", "[redacted]", "certificate", "tls_certificate"},
		{"private.example.test:443", "***", strings.Repeat("hidden", 20), "[redacted]", "no such host", "dns_not_found"},
	} {
		r.Record("tcp", "domain_suffix=private.example.test", "proxy", time.Now(), 1, 2, ConnectionDetails{
			Destination: test.dst, Process: test.process, Failure: HandshakeFailure(errors.New(test.message + " hidden")),
		})
		e := r.List(1, true)[0]
		if e.DestinationPort != 443 || e.DestinationHostMasked != test.mask || e.ProcessName != test.name || e.RuleType != "domain_suffix" || e.Rule != e.RuleType || e.ReasonCode != test.reason || !e.Failed {
			t.Fatalf("unexpected summary: %+v", e)
		}
	}
	data, err := json.Marshal(r.List(0, false))
	if err != nil {
		t.Fatal(err)
	}
	for _, text := range []string{"private.example.test", "hidden", "192.0.2.7", "2001:db8::99"} {
		if bytes.Contains(data, []byte(text)) {
			t.Fatal("raw target, process path or error leaked")
		}
	}
}

func TestResolveDNSServerAlias(t *testing.T) {
	valid := map[string]string{
		"":              "",
		"auto":          "",
		"AUTO":          "",
		"direct":        "dns-direct",
		"dns-direct":    "dns-direct",
		"remote":        "dns-remote",
		"local":         "dns-local",
		"physical":      "dns-physical",
		"dns-physical":  "dns-physical",
		"tailscale":     "dns-tailscale",
		"dns-tailscale": "dns-tailscale",
	}
	for input, want := range valid {
		got, ok := ResolveDNSServerAlias(input)
		if !ok || got != want {
			t.Fatalf("ResolveDNSServerAlias(%q) = (%q, %v), want (%q, true)", input, got, ok, want)
		}
	}
	for _, bad := range []string{"dns-node-0", "dns-fakeip", "https://1.1.1.1/dns-query", "8.8.8.8", "custom"} {
		if got, ok := ResolveDNSServerAlias(bad); ok {
			t.Fatalf("unexpectedly accepted DNS server %q -> %q", bad, got)
		}
	}
}
