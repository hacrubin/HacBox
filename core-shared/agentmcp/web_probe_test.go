package agentmcp

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func TestProbePinnedPublicDestination(t *testing.T) {
	for _, s := range []string{"127.0.0.1", "::1", "::ffff:10.0.0.1", "fc00::1", "169.254.169.254", "100.100.100.200", "fe80::1", "64:ff9b::a00:1", "192.168.1.1", "172.16.1.1", "0.0.0.0"} {
		if publicProbeIP(netip.MustParseAddr(s)) {
			t.Fatal("accepted local destination")
		}
	}
	if probeTag("node:42") != "node_42" || probeTag("pg:demo") != "demo" || probeTag("direct") != "direct" {
		t.Fatal("outbound selection")
	}
	ip := netip.MustParseAddr("192.0.2.1")
	client := probeClient(context.Background(), func(ctx context.Context, h string) ([]netip.Addr, error) {
		ips := []netip.Addr{ip}
		if h == "mixed.example.test" {
			ips = append(ips, netip.MustParseAddr("127.0.0.1"))
		}
		return ips, nil
	}, func(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
		if dst.Addr != ip || dst.Fqdn != "" {
			t.Error("not pinned")
		}
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			req, err := http.ReadRequest(bufio.NewReader(b))
			if err != nil {
				return
			}
			switch req.URL.Path {
			case "/private":
				fmt.Fprint(b, "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1/\r\n\r\n")
			case "/loop":
				fmt.Fprint(b, "HTTP/1.1 302 Found\r\nLocation: /loop\r\n\r\n")
			default:
				fmt.Fprint(b, "HTTP/1.1 204 No Content\r\nServer: demo\r\nSet-Cookie: hidden\r\n\r\n")
			}
		}()
		return a, nil
	})
	for _, raw := range []string{"http://example.test/private", "http://example.test/loop", "file:///", "http://mixed.example.test/", "http://@example.test/"} {
		if _, err := runWebProbe(context.Background(), client, "direct", raw, "", false); err == nil {
			t.Errorf("accepted %s", raw)
		}
	}
	v, err := runWebProbe(context.Background(), client, "direct", "http://example.test/", "GET", false)
	if err != nil || v.(map[string]any)["statusCode"] != 204 || strings.Contains(fmt.Sprint(v), "hidden") {
		t.Fatal(v, err)
	}
	out := map[string]any{}
	if !egressView(strings.NewReader(`{"ip":"192.0.2.1","isp":{"asn":42},"location":{"country_code":"xx"},"risk":{"is_mobile":false,"is_datacenter":true,"risk_score":52}}`), out) || out["quality"] != "MODERATE" || out["ipType"] != "DATACENTER" || out["ipMasked"] != "192.0.*.*" {
		t.Fatal(out)
	}
}

func TestOverrideProtectedPatch(t *testing.T) {
	raw := `{"enabled":true,"jsonMergePatch":"{\"password\":\"hidden\"}","unknown":"hidden"}`
	if _, err := PatchOverride(raw, []byte(`{"jsonMergePatch":""}`), false); err == nil {
		t.Fatal("privileged patch")
	}
	next, err := PatchOverride(raw, []byte(`{"replace":true,"prependRules":["DOMAIN,example.test,direct"]}`), false)
	if err != nil {
		t.Fatal(err)
	}
	view, err := OverrideView(next)
	if err != nil || view["hasJsonMergePatch"] != true || strings.Contains(fmt.Sprint(view), "hidden") || !strings.Contains(fmt.Sprint(view), "example.test") {
		t.Fatal(view, err)
	}
}

type egressTransport struct{}

func (egressTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	return &http.Response{Request: req, StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"ip":"192.0.2.1","isp":{"org":"demo","asn":42},"location":{"country_code":"xx"}}`))}, nil
}

func TestEgressSelectedOutbound(t *testing.T) {
	client := &http.Client{Transport: egressTransport{}}
	for _, tag := range []string{"node:42", "pg:demo", "direct"} {
		v, err := runWebProbe(context.Background(), client, probeTag(tag), "", "", true)
		if err != nil {
			t.Fatal(err)
		}
		row := v.(map[string]any)
		if row["outbound"] != probeTag(tag) || row["quality"] != "UNKNOWN" || row["countryCode"] != "XX" || row["org"] != "demo" || strings.Contains(fmt.Sprint(row), "192.0.2.1") {
			t.Fatal("unsafe egress response")
		}
	}
}

type probeResolver struct {
	adapter.DNSTransportManager
	remote adapter.DNSTransport
	direct adapter.DNSTransport
}

func (m probeResolver) Transport(tag string) (adapter.DNSTransport, bool) {
	switch tag {
	case "dns-remote":
		return m.remote, m.remote != nil
	case "dns-direct":
		return m.direct, m.direct != nil
	default:
		return nil, false
	}
}

type probeTransport struct{ adapter.DNSTransport }

func TestProbeMultiAddressAndResolver(t *testing.T) {
	mgr := probeResolver{remote: &probeTransport{}, direct: &probeTransport{}}
	if probeDNSOptions(mgr, false).Transport != mgr.remote || probeDNSOptions(mgr, true).Transport != mgr.direct || probeDNSOptions(probeResolver{remote: mgr.remote}, true).Transport != nil || probeDNSOptions(nil, false).Transport != nil {
		t.Fatal("resolver choice")
	}
	v6, v4 := netip.MustParseAddr("2001:db8::1"), netip.MustParseAddr("192.0.2.1")
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	var attempts []netip.Addr
	client := probeClient(ctx, func(context.Context, string) ([]netip.Addr, error) {
		return []netip.Addr{v6, v6.Next(), v4}, nil
	}, func(c context.Context, _ string, dst M.Socksaddr) (net.Conn, error) {
		attempts = append(attempts, dst.Addr)
		if deadline, ok := c.Deadline(); !ok || time.Until(deadline) > 2*time.Second {
			t.Error("unbounded attempt")
		}
		if dst.Addr != v4 {
			return nil, io.EOF
		}
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			if _, err := http.ReadRequest(bufio.NewReader(b)); err == nil {
				fmt.Fprint(b, "HTTP/1.1 204 No Content\r\n\r\n")
			}
		}()
		return a, nil
	})
	out, err := runWebProbe(ctx, client, "demo", "http://example.test/", "HEAD", false)
	if err != nil || out.(map[string]any)["success"] != true || len(attempts) != 2 || attempts[0] != v6 || attempts[1] != v4 {
		t.Fatal(out, err, attempts)
	}
	// Large dual-stack RRsets must bound fan-out and avoid starving the primary/fallback pair.
	tightCtx, tightCancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer tightCancel()
	var tightAttempts []netip.Addr
	var firstBudget time.Duration
	tightClient := probeClient(tightCtx, func(context.Context, string) ([]netip.Addr, error) {
		return []netip.Addr{
			netip.MustParseAddr("2001:db8::1"), netip.MustParseAddr("2001:db8::2"),
			netip.MustParseAddr("2001:db8::3"), netip.MustParseAddr("2001:db8::4"),
			netip.MustParseAddr("192.0.2.1"), netip.MustParseAddr("192.0.2.2"),
			netip.MustParseAddr("192.0.2.3"), netip.MustParseAddr("192.0.2.4"),
		}, nil
	}, func(c context.Context, _ string, dst M.Socksaddr) (net.Conn, error) {
		if len(tightAttempts) == 0 {
			if dl, ok := c.Deadline(); ok {
				firstBudget = time.Until(dl)
			}
		}
		tightAttempts = append(tightAttempts, dst.Addr)
		return nil, io.EOF
	})
	_, _ = runWebProbe(tightCtx, tightClient, "demo", "http://example.test/", "HEAD", false)
	if len(tightAttempts) != 4 || tightAttempts[0] != netip.MustParseAddr("2001:db8::1") || tightAttempts[1] != netip.MustParseAddr("192.0.2.1") || firstBudget < 1200*time.Millisecond {
		t.Fatalf("unexpected large RRset budget: attempts=%v firstBudget=%v", tightAttempts, firstBudget)
	}
}

func TestOverrideRuleProjectionAndTarget(t *testing.T) {
	lines := []string{
		`DOMAIN-REGEX,^(?:demo|[a-z]{2,4})\.example\.test$,pg:demo`,
		`DOMAIN-REGEX,^x=?\.example\.test$,DIRECT`,
		`DOMAIN-REGEX,\.example\.test$,pg:demo`,
		`DOMAIN-REGEX,\d+\.cdn\.example\.test$,pg:Streaming-Media-Global-Japan-Group`,
		`{"outbound":"demo"}`,
		`DOMAIN-REGEX,^token=abc$,DIRECT`,
		`PROCESS-PATH,/hidden,DIRECT`,
		`PROCESS-NAME,\Windows\System32\cmd.exe,DIRECT`,
		`DOMAIN-REGEX,C:\Users\alice,DIRECT`,
		`DOMAIN-REGEX,\\server\share,DIRECT`,
		`DOMAIN,https://example.test,DIRECT`,
		`DOMAIN-REGEX,^abcdefghijklmnopqrstuvwxyzabcdef$,DIRECT`,
	}
	raw, _ := json.Marshal(override.Config{Enabled: true, PrependRules: lines, Hosts: map[string][]string{"example.test": {"192.0.2.1", "hidden", "fe80::1%hidden"}}})
	view, err := OverrideView(string(raw))
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(view)
	var fields map[string]any
	if json.Unmarshal(data, &fields) != nil {
		t.Fatal("view")
	}
	scrub(fields, Secrets{})
	for i, v := range fields["prependRules"].([]any) {
		want := "[redacted]"
		if i < 4 {
			want = lines[i]
		}
		if v != want {
			t.Errorf("rule %d projected as %v", i, v)
		}
	}
	if fmt.Sprint(fields["hosts"]) != "map[example.test:[192.0.2.1]]" {
		t.Fatal(fields["hosts"])
	}
	if scrubField(lines[0], Secrets{BearerToken: "demo"}, "prependRules") != "[redacted]" {
		t.Fatal("secret exposed")
	}
	node := `DOMAIN-REGEX,^[a-z]{2,4}\.example\.test$,node:7,no-resolve`
	if got := override.RewriteRuleNode(node, func(int64) string { return "node:8" }); got != strings.Replace(node, "node:7", "node:8", 1) {
		t.Fatal(got)
	}
}

func TestReplaceOnlyAndPortRange(t *testing.T) {
	next, err := PatchOverride(`{"enabled":true,"jsonMergePatch":"{}","future":1}`, []byte(`{"replace":true}`), false)
	if err != nil || strings.Contains(next, "enabled") || !strings.Contains(next, "jsonMergePatch") || !strings.Contains(next, "future") {
		t.Fatal(next, err)
	}
	if _, err = PatchOverride("", []byte(`{"replace":false}`), true); err == nil {
		t.Fatal("empty edit")
	}
	for _, p := range []string{"0", "1", "65535", "65536"} {
		_, ok := resolve("hacbox_routing", object{"action": "explain", "host": "example.test", "port": json.Number(p)})
		if ok != (p == "1" || p == "65535") {
			t.Fatal(p)
		}
	}
}
