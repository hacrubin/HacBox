package libcore

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	stdlog "log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	"github.com/hacrubin/hacbox/core-shared/topology"
	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/srs"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/experimental/clashmode"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

func TestSingBox1146GeneratedConfigs(t *testing.T) {
	configs := map[string]string{
		"vless_reality_tun": `{
			"log": {"level": "info", "timestamp": true},
			"dns": {
				"servers": [
					{"tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy"},
					{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
					{"type": "local", "tag": "dns-local"}
				],
				"rules": [{"domain_suffix": ["cn", "baidu.com"], "server": "dns-direct"}],
				"final": "dns-remote",
				"strategy": "ipv4_only"
			},
			"inbounds": [
				{"type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "mtu": 9000, "auto_route": true, "strict_route": true, "stack": "gvisor"},
				{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080}
			],
			"outbounds": [
				{
					"tag": "proxy",
					"type": "vless",
					"server": "example.com",
					"server_port": 443,
					"uuid": "11111111-2222-3333-4444-555555555555",
					"flow": "xtls-rprx-vision",
					"packet_encoding": "xudp",
					"tls": {
						"enabled": true,
						"server_name": "www.microsoft.com",
						"utls": {"enabled": true, "fingerprint": "chrome"},
						"reality": {"enabled": true, "public_key": "jLGb1vH8c6sH9e2M5G3d0W3k0B6r6F8j2M9w1S5x7Qo", "short_id": "abcd"}
					}
				},
				{"type": "direct", "tag": "direct"}
			],
			"route": {
				"auto_detect_interface": true,
				"default_domain_resolver": "dns-direct",
				"final": "proxy",
				"rules": [
					{"action": "sniff"},
					{"protocol": "dns", "action": "hijack-dns"},
					{"ip_is_private": true, "action": "route", "outbound": "direct"},
					{"domain_suffix": ["cn"], "action": "route", "outbound": "direct"},
					{"port": [443], "network": "udp", "action": "reject"}
				]
			}
		}`,
		// Public example WireGuard keypair from official wireguard.com documentation (test fixture only).
		"wireguard_endpoint_v114": `{
			"log": {"level": "info"},
			"dns": {
				"servers": [
					{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"}
				],
				"final": "dns-direct"
			},
			"inbounds": [
				{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080}
			],
			"endpoints": [
				{
					"type": "wireguard",
					"tag": "proxy",
					"mtu": 1280,
					"address": ["10.0.0.2/32"],
					"private_key": "yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=",
					"peers": [
						{
							"address": "1.2.3.4",
							"port": 51820,
							"public_key": "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=",
							"allowed_ips": ["0.0.0.0/0", "::/0"]
						}
					]
				}
			],
			"outbounds": [
				{"type": "direct", "tag": "direct"}
			],
			"route": {
				"auto_detect_interface": true,
				"default_domain_resolver": "dns-direct",
				"final": "proxy"
			}
		}`,
		"hysteria2_and_tuic": `{
			"log": {"disabled": true},
			"dns": {
				"servers": [{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"}],
				"final": "dns-direct"
			},
			"outbounds": [
				{
					"tag": "hy2",
					"type": "hysteria2",
					"server": "hy.example.com",
					"server_port": 8443,
					"password": "secret",
					"up_mbps": 50,
					"down_mbps": 200,
					"obfs": {"type": "salamander", "password": "obfs"},
					"tls": {"enabled": true, "server_name": "hy.example.com"}
				},
				{
					"tag": "tuic",
					"type": "tuic",
					"server": "tuic.example.com",
					"server_port": 8443,
					"uuid": "11111111-2222-3333-4444-555555555555",
					"password": "pass",
					"congestion_control": "bbr",
					"udp_relay_mode": "native",
					"tls": {"enabled": true, "server_name": "tuic.example.com", "alpn": ["h3"]}
				},
				{"type": "direct", "tag": "direct"}
			],
			"route": {
				"auto_detect_interface": true,
				"default_domain_resolver": "dns-direct",
				"final": "hy2"
			}
		}`,
	}

	for name, cfg := range configs {
		t.Run(name, func(t *testing.T) {
			if err := CheckConfig(cfg); err != nil {
				t.Fatalf("sing-box v1.14.6 rejected %s config: %v", name, err)
			}
		})
	}
}

type testBatchCallback struct {
	mu      sync.Mutex
	results map[string]int32
	errs    map[string]string
}

func (c *testBatchCallback) OnResult(tag string, latencyMs int32, errMsg string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.results[tag] = latencyMs
	if errMsg != "" {
		c.errs[tag] = errMsg
	}
}

func TestUrlTestBatchLocalHttpServer(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	cfg := `{
		"log": {"disabled": true},
		"dns": {
			"servers": [{"tag": "dns-local", "type": "local"}],
			"final": "dns-local"
		},
		"outbounds": [
			{"type": "direct", "tag": "node-1"},
			{"type": "direct", "tag": "node-2"},
			{"type": "direct", "tag": "node-3"}
		],
		"route": {
			"auto_detect_interface": false,
			"final": "node-1"
		}
	}`

	cb := &testBatchCallback{
		results: make(map[string]int32),
		errs:    make(map[string]string),
	}
	if err := UrlTestBatch(cfg, "node-1,node-2,node-3", srv.URL, 2, 4000, cb); err != nil {
		t.Fatalf("UrlTestBatch failed: %v", err)
	}
	for _, tag := range []string{"node-1", "node-2", "node-3"} {
		ms, ok := cb.results[tag]
		if !ok || ms <= 0 {
			t.Fatalf("expected positive latency for %s, got ok=%v ms=%d err=%q", tag, ok, ms, cb.errs[tag])
		}
	}
}

func TestUrlTestFailureStages(t *testing.T) {
	const direct = `{"outbounds":[{"type":"direct","tag":"private-node"}]}`
	check := func(t *testing.T, config, target, want string) {
		t.Helper()
		ms, err := UrlTest(config, "private-node", target, 500)
		if ms > 0 || err == nil || err.Error() != want {
			t.Fatalf("single result = (%d, %v), want %q", ms, err, want)
		}
		cb := &testBatchCallback{results: make(map[string]int32), errs: make(map[string]string)}
		err = UrlTestBatch(config, "private-node", target, 1, 500, cb)
		if err != nil || cb.errs["private-node"] != want {
			t.Fatalf("batch result = (%q, %v), want %q", cb.errs["private-node"], err, want)
		}
	}

	t.Run("invalid URL", func(t *testing.T) {
		check(t, direct, "https://node.example/%zz", "test URL: failed")
	})
	t.Run("connection refused", func(t *testing.T) {
		err := &net.OpError{
			Op:   "dial",
			Net:  "tcp",
			Addr: &net.TCPAddr{IP: net.ParseIP("192.0.2.1"), Port: 443},
			Err:  syscall.ECONNREFUSED,
		}
		if got := probeFailure("proxy connection", err).Error(); got != "proxy connection: connection refused" {
			t.Fatalf("unexpected diagnostic: %q", got)
		}
	})
	t.Run("uTLS x509 certificate", func(t *testing.T) {
		if got := probeFailure("proxy handshake", x509.UnknownAuthorityError{}).Error(); got != "proxy handshake: certificate rejected" {
			t.Fatalf("unexpected uTLS cert diagnostic: %q", got)
		}
		if got := probeFailure("proxy handshake", x509.HostnameError{Host: "node.example"}).Error(); got != "proxy handshake: certificate rejected" {
			t.Fatalf("unexpected hostname cert diagnostic: %q", got)
		}
	})
	t.Run("target certificate", func(t *testing.T) {
		server := httptest.NewUnstartedServer(http.NotFoundHandler())
		server.Config.ErrorLog = stdlog.New(io.Discard, "", 0)
		server.StartTLS()
		defer server.Close()
		check(t, direct, server.URL, "target TLS: certificate rejected")
	})
	t.Run("response timeout", func(t *testing.T) {
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			<-r.Context().Done()
		}))
		defer server.Close()
		check(t, direct, server.URL, "HTTP response: timeout")
	})
	t.Run("node DNS timeout", func(t *testing.T) {
		packet, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer packet.Close()
		config := fmt.Sprintf(`{
			"dns":{"servers":[{"type":"udp","tag":"resolver","server":"127.0.0.1","server_port":%d}]},
			"outbounds":[{"type":"socks","tag":"private-node","server":"node.example","server_port":1080}],
			"route":{"default_domain_resolver":"resolver"}
		}`, packet.LocalAddr().(*net.UDPAddr).Port)
		check(t, config, "http://192.0.2.1/", "DNS lookup: timeout")
	})
	t.Run("proxy handshake timeout", func(t *testing.T) {
		listener, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer listener.Close()
		// Leave both connections in the accept queue so TCP succeeds but SOCKS never replies.
		config := fmt.Sprintf(`{"outbounds":[{"type":"socks","tag":"private-node",
			"server":"127.0.0.1","server_port":%d}]}`, listener.Addr().(*net.TCPAddr).Port)
		check(t, config, "http://192.0.2.1/", "proxy handshake: timeout")
	})
	t.Run("QUIC setup timeout", func(t *testing.T) {
		packet, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer packet.Close()
		config := fmt.Sprintf(`{"outbounds":[{"type":"hysteria2","tag":"private-node",
			"server":"127.0.0.1","server_port":%d,"password":"example",
			"tls":{"enabled":true,"server_name":"node.example"}}]}`, packet.LocalAddr().(*net.UDPAddr).Port)
		check(t, config, "http://192.0.2.1/", "QUIC setup: timeout")
	})
}

func TestUrlTestBatchKeepsFailureStagesAcrossRetries(t *testing.T) {
	packet, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer packet.Close()
	var count atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count.Add(1)
		<-r.Context().Done()
	}))
	defer server.Close()
	config := fmt.Sprintf(`{
		"dns":{"servers":[{"type":"udp","tag":"resolver","server":"127.0.0.1","server_port":%d}]},
		"outbounds":[{"type":"socks","tag":"one","server":"node.example","server_port":1080},
			{"type":"direct","tag":"two"}],
		"route":{"default_domain_resolver":"resolver"}
	}`, packet.LocalAddr().(*net.UDPAddr).Port)
	cb := &testBatchCallback{results: make(map[string]int32), errs: make(map[string]string)}
	if err := UrlTestBatch(config, "one,two", server.URL, 2, 500, cb); err != nil {
		t.Fatal(err)
	}
	if cb.errs["one"] != "DNS lookup: timeout" || cb.errs["two"] != "HTTP response: timeout" || count.Load() != 2 {
		t.Fatalf("batch diagnostics = %v, HTTP requests = %d", cb.errs, count.Load())
	}
}

func TestUrlTestKeepsWarmupResult(t *testing.T) {
	var count atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if count.Add(1) == 1 {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		<-r.Context().Done()
	}))
	defer server.Close()
	config := `{"outbounds":[{"type":"direct","tag":"test"}]}`
	ms, err := UrlTest(config, "test", server.URL, 500)
	if err != nil || ms <= 0 || count.Load() != 2 {
		t.Fatalf("warmup result = (%d, %v), requests = %d", ms, err, count.Load())
	}
}

func TestBundledRuleSetsValidAndMatchCNApps(t *testing.T) {
	rulesetDir := filepath.Join("..", "app", "src", "main", "assets", "rulesets")
	required := []string{
		"geosite-private",
		"geosite-cn",
		"geoip-cn",
		"geosite-geolocation-!cn",
		"geosite-telegram",
		"geosite-category-ai-!cn",
		"geosite-category-ads-all",
	}

	for _, tag := range required {
		p := filepath.Join(rulesetDir, tag+".srs")
		f, err := os.Open(p)
		if err != nil {
			t.Fatalf("missing bundled ruleset %s: %v", p, err)
		}
		rs, err := srs.Read(f, false)
		_ = f.Close()
		if err != nil {
			t.Fatalf("invalid srs binary %s: %v", p, err)
		}
		if len(rs.Options.Rules) == 0 {
			t.Fatalf("empty ruleset %s", tag)
		}
	}

	// Verify full sing-box v1.14.6 config referencing local binary rule-sets in both DNS and Route
	cnPath := filepath.ToSlash(filepath.Join(rulesetDir, "geosite-cn.srs"))
	cnIpPath := filepath.ToSlash(filepath.Join(rulesetDir, "geoip-cn.srs"))
	adsPath := filepath.ToSlash(filepath.Join(rulesetDir, "geosite-category-ads-all.srs"))
	nonCnPath := filepath.ToSlash(filepath.Join(rulesetDir, "geosite-geolocation-!cn.srs"))

	fullCfg := `{
		"log": {"level": "info"},
		"dns": {
			"servers": [
				{"tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy"},
				{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				{"type": "local", "tag": "dns-local"}
			],
			"rules": [
				{"rule_set": ["geosite-geolocation-!cn"], "server": "dns-remote"},
				{"rule_set": ["geosite-cn"], "server": "dns-direct"}
			],
			"final": "dns-remote",
			"reverse_mapping": true,
			"strategy": "ipv4_only"
		},
		"inbounds": [
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080}
		],
		"outbounds": [
			{"tag": "proxy", "type": "socks", "server": "127.0.0.1", "server_port": 1080},
			{"tag": "direct", "type": "direct"}
		],
		"route": {
			"auto_detect_interface": true,
			"default_domain_resolver": "dns-direct",
			"rule_set": [
				{"type": "local", "tag": "geosite-cn", "format": "binary", "path": "` + cnPath + `"},
				{"type": "local", "tag": "geoip-cn", "format": "binary", "path": "` + cnIpPath + `"},
				{"type": "local", "tag": "geosite-category-ads-all", "format": "binary", "path": "` + adsPath + `"},
				{"type": "local", "tag": "geosite-geolocation-!cn", "format": "binary", "path": "` + nonCnPath + `"}
			],
			"rules": [
				{"action": "sniff"},
				{"protocol": "dns", "action": "hijack-dns"},
				{"ip_is_private": true, "action": "route", "outbound": "direct"},
				{"rule_set": ["geosite-category-ads-all"], "action": "reject"},
				{"rule_set": ["geosite-cn"], "action": "route", "outbound": "direct"},
				{"rule_set": ["geoip-cn"], "action": "route", "outbound": "direct"},
				{"rule_set": ["geosite-geolocation-!cn"], "action": "route", "outbound": "proxy"}
			],
			"final": "proxy"
		}
	}`
	if err := CheckConfig(fullCfg); err != nil {
		t.Fatalf("sing-box v1.14.6 rejected rule_set config: %v", err)
	}

	// Verify geosite-cn.srs matches Douyin, Xiaohongshu, WeChat, Taobao, Bilibili domains
	f, err := os.Open(filepath.Join(rulesetDir, "geosite-cn.srs"))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	compat, err := srs.Read(f, false)
	if err != nil {
		t.Fatal(err)
	}
	var matchers []adapter.HeadlessRule
	for _, r := range compat.Options.Rules {
		hr, err := rule.NewHeadlessRule(newBaseContext(), r)
		if err != nil {
			t.Fatal(err)
		}
		matchers = append(matchers, hr)
	}
	_ = logger.NOP()
	matchDomain := func(d string) bool {
		meta := &adapter.InboundContext{Domain: d, Destination: M.ParseSocksaddrHostPort(d, 443)}
		for _, m := range matchers {
			if m.Match(meta) {
				return true
			}
		}
		return false
	}
	for _, d := range []string{
		"www.douyin.com",
		"aweme.snssdk.com",
		"p3-sign.douyinpic.com",
		"v3-dy-o.zjcdn.com",
		"amemv.com",
		"douyinvod.com",
		"p3.byteimg.com",
		"www.xiaohongshu.com",
		"edith.xiaohongshu.com",
		"sns-webpic-qc.xhscdn.com",
		"ci.xiaohongshu.com",
		"www.bilibili.com",
		"www.taobao.com",
		"wx.qq.com",
		"weixin.qq.com",
		"meituan.com",
		"weibo.com",
		"zhihu.com",
		"jd.com",
		"alipay.com",
	} {
		if !matchDomain(d) {
			t.Errorf("expected geosite-cn.srs to match %s, but it did NOT", d)
		}
	}

	// Also verify sing-box v1.14.6 accepts FakeIP typed DNS server + resolve action + outbound/route domain_resolver strategies
	fakeIpCfg := `{
		"log": {"level": "info"},
		"dns": {
			"servers": [
				{"tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy"},
				{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				{"type": "local", "tag": "dns-local"},
				{"type": "fakeip", "tag": "dns-fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"}
			],
			"rules": [
				{"rule_set": ["geosite-cn"], "server": "dns-direct"},
				{"query_type": ["A", "AAAA"], "server": "dns-fakeip"}
			],
			"final": "dns-remote",
			"reverse_mapping": true,
			"strategy": "prefer_ipv4"
		},
		"inbounds": [
			{"type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "mtu": 9000, "auto_route": true, "strict_route": false, "stack": "gvisor"},
			{"type": "mixed", "tag": "mixed-in", "listen": "0.0.0.0", "listen_port": 2080}
		],
		"outbounds": [
			{"tag": "proxy", "type": "socks", "server": "127.0.0.1", "server_port": 1080},
			{"tag": "direct", "type": "direct", "domain_resolver": {"server": "dns-direct", "strategy": "ipv4_only"}}
		],
		"route": {
			"auto_detect_interface": true,
			"default_domain_resolver": {"server": "dns-direct", "strategy": "prefer_ipv4"},
			"rule_set": [
				{"type": "local", "tag": "geosite-cn", "format": "binary", "path": "` + cnPath + `"}
			],
			"rules": [
				{"action": "sniff"},
				{"protocol": "dns", "action": "hijack-dns"},
				{"action": "resolve", "strategy": "prefer_ipv4"},
				{"ip_is_private": true, "action": "route", "outbound": "direct"},
				{"rule_set": ["geosite-cn"], "action": "route", "outbound": "direct"}
			],
			"final": "proxy"
		}
	}`
	if err := CheckConfig(fakeIpCfg); err != nil {
		t.Fatalf("sing-box v1.14.6 rejected FakeIP + resolve + domain strategy config: %v", err)
	}

	// Verify geosite-geolocation-!cn.srs matches X / Twitter / Google / YouTube / GitHub
	nonCnFile, err := os.Open(filepath.Join(rulesetDir, "geosite-geolocation-!cn.srs"))
	if err != nil {
		t.Fatal(err)
	}
	defer nonCnFile.Close()
	nonCnCompat, err := srs.Read(nonCnFile, false)
	if err != nil {
		t.Fatal(err)
	}
	var nonCnMatchers []adapter.HeadlessRule
	for _, r := range nonCnCompat.Options.Rules {
		hr, err := rule.NewHeadlessRule(newBaseContext(), r)
		if err != nil {
			t.Fatal(err)
		}
		nonCnMatchers = append(nonCnMatchers, hr)
	}
	matchNonCn := func(d string) bool {
		meta := &adapter.InboundContext{Domain: d, Destination: M.ParseSocksaddrHostPort(d, 443)}
		for _, m := range nonCnMatchers {
			if m.Match(meta) {
				return true
			}
		}
		return false
	}
	for _, d := range []string{"x.com", "api.x.com", "pbs.twimg.com", "video.twimg.com", "www.google.com", "www.youtube.com", "github.com"} {
		if !matchNonCn(d) {
			t.Errorf("expected geosite-geolocation-!cn.srs to match %s, but it did NOT", d)
		}
	}

	// Verify sing-box v1.14.6 accepts our hardened v0.1.3 runtime schema:
	// - experimental.cache_file (store_fakeip + store_rdrc)
	// - dns.rules predefined NOERROR for HTTPS/SVCB
	// - per-node dns-node (Clash nameserver-policy TCP DNS) + outbound domain_resolver
	// - Hysteria2 BBR mode (no up_mbps/down_mbps) + UDP 443 QUIC reject
	tmpCache := filepath.ToSlash(filepath.Join(t.TempDir(), "cache.db"))
	v013Cfg := `{
		"log": {"level": "info"},
		"experimental": {
			"cache_file": {
				"enabled": true,
				"path": "` + tmpCache + `",
				"store_fakeip": true,
				"store_rdrc": true
			}
		},
		"dns": {
			"servers": [
				{"tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy"},
				{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				{"tag": "dns-node", "type": "tcp", "server": "dns.example.org", "server_port": 8080, "domain_resolver": "dns-direct"},
				{"type": "local", "tag": "dns-local"},
				{"type": "fakeip", "tag": "dns-fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"}
			],
			"rules": [
				{"query_type": ["HTTPS", "SVCB"], "action": "predefined", "rcode": "NOERROR"},
				{"rule_set": ["geosite-cn"], "server": "dns-direct"},
				{"query_type": ["A", "AAAA"], "server": "dns-fakeip"}
			],
			"final": "dns-remote",
			"reverse_mapping": true,
			"strategy": "prefer_ipv4"
		},
		"inbounds": [
			{"type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "mtu": 9000, "auto_route": true, "strict_route": true, "stack": "gvisor"},
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080}
		],
		"outbounds": [
			{"tag": "proxy", "type": "hysteria2", "server": "hy.entry.example.qpon", "server_port": 443, "password": "pw", "domain_resolver": "dns-node", "tls": {"enabled": true, "server_name": "hy.entry.example.qpon"}},
			{"tag": "direct", "type": "direct"}
		],
		"route": {
			"auto_detect_interface": true,
			"default_domain_resolver": "dns-direct",
			"rule_set": [
				{"type": "local", "tag": "geosite-cn", "format": "binary", "path": "` + cnPath + `"}
			],
			"rules": [
				{"action": "sniff"},
				{"protocol": "dns", "action": "hijack-dns"},
				{"ip_is_private": true, "action": "route", "outbound": "direct"},
				{"port": [443], "network": "udp", "action": "reject"},
				{"rule_set": ["geosite-cn"], "action": "route", "outbound": "direct"}
			],
			"final": "proxy"
		}
	}`
	if err := CheckConfig(v013Cfg); err != nil {
		t.Fatalf("sing-box v1.14.6 rejected hardened v0.1.3 config: %v", err)
	}

	// Verify sing-box v1.14.6 accepts our domestic-optimized DNS pipeline:
	// - experimental.cache_file.store_dns + dns.optimistic
	// - scoped HTTPS/SVCB NOERROR (preserving domestic HTTP/3)
	// - evaluate(dns-direct) + match_response(ip_is_private / geoip-cn / empty-AAAA logical guard)
	// - Block QUIC UDP:443 placed AFTER geosite-cn and geoip-cn
	tmpCacheOpt := filepath.ToSlash(filepath.Join(t.TempDir(), "cache-opt.db"))
	domesticOptCfg := `{
		"log": {"level": "info"},
		"experimental": {
			"cache_file": {
				"enabled": true,
				"path": "` + tmpCacheOpt + `",
				"store_fakeip": true,
				"store_dns": true,
				"store_rdrc": true
			}
		},
		"dns": {
			"servers": [
				{"tag": "dns-remote", "type": "https", "server": "1.1.1.1", "server_port": 443, "path": "/dns-query", "detour": "proxy"},
				{"tag": "dns-direct", "type": "udp", "server": "223.5.5.5"},
				{"type": "local", "tag": "dns-local"},
				{"type": "fakeip", "tag": "dns-fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"}
			],
			"rules": [
				{"rule_set": ["geosite-cn"], "server": "dns-direct"},
				{"rule_set": ["geosite-geolocation-!cn"], "query_type": ["HTTPS", "SVCB"], "action": "predefined", "rcode": "NOERROR"},
				{"rule_set": ["geosite-geolocation-!cn"], "query_type": ["A", "AAAA"], "server": "dns-fakeip"},
				{"query_type": ["A", "AAAA"], "action": "evaluate", "server": "dns-direct"},
				{"match_response": true, "ip_is_private": true, "action": "respond"},
				{"match_response": true, "rule_set": ["geoip-cn"], "action": "respond"},
				{
					"type": "logical",
					"mode": "and",
					"rules": [
						{"query_type": ["AAAA"]},
						{"match_response": true, "response_rcode": "NOERROR"},
						{"match_response": true, "ip_accept_any": true, "invert": true}
					],
					"action": "respond"
				},
				{"query_type": ["HTTPS", "SVCB"], "action": "predefined", "rcode": "NOERROR"},
				{"query_type": ["A", "AAAA"], "server": "dns-fakeip"}
			],
			"final": "dns-remote",
			"reverse_mapping": true,
			"optimistic": true,
			"strategy": "prefer_ipv4"
		},
		"inbounds": [
			{"type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "mtu": 9000, "auto_route": true, "strict_route": true, "stack": "gvisor"},
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080}
		],
		"outbounds": [
			{"tag": "proxy", "type": "socks", "server": "127.0.0.1", "server_port": 1080},
			{"tag": "direct", "type": "direct"}
		],
		"route": {
			"auto_detect_interface": true,
			"default_domain_resolver": "dns-direct",
			"rule_set": [
				{"type": "local", "tag": "geosite-cn", "format": "binary", "path": "` + cnPath + `"},
				{"type": "local", "tag": "geosite-geolocation-!cn", "format": "binary", "path": "` + nonCnPath + `"},
				{"type": "local", "tag": "geoip-cn", "format": "binary", "path": "` + cnIpPath + `"}
			],
			"rules": [
				{"action": "sniff"},
				{"protocol": "dns", "action": "hijack-dns"},
				{"ip_is_private": true, "action": "route", "outbound": "direct"},
				{"rule_set": ["geosite-cn"], "action": "route", "outbound": "direct"},
				{"rule_set": ["geoip-cn"], "action": "route", "outbound": "direct"},
				{"port": [443], "network": "udp", "action": "reject"},
				{"rule_set": ["geosite-geolocation-!cn"], "action": "route", "outbound": "proxy"}
			],
			"final": "proxy"
		}
	}`
	if err := CheckConfig(domesticOptCfg); err != nil {
		t.Fatalf("sing-box v1.14.6 rejected domestic-optimized config: %v", err)
	}
}

type mockPowerPlatform struct {
	ownerCalls atomic.Int32
	logCalls   atomic.Int32
}

func (m *mockPowerPlatform) ProtectFd(fd int32) bool                               { return true }
func (m *mockPowerPlatform) BindPhysicalSocket(fd int32, networkHandle int64) bool { return true }
func (m *mockPowerPlatform) FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) int32 {
	m.ownerCalls.Add(1)
	return 10498
}
func (m *mockPowerPlatform) PackageNameByUid(uid int32) string {
	if uid == 10498 {
		return "com.example.testapp"
	}
	return ""
}
func (m *mockPowerPlatform) OnLog(level int32, message string) {
	m.logCalls.Add(1)
}

func TestPowerOptimizations_MetricsRingLogAndLazyOwner(t *testing.T) {
	if mem := readMemoryUsageBytes(); mem <= 0 {
		t.Fatalf("readMemoryUsageBytes() = %d, want > 0", mem)
	}

	// Verify O(1) log ring buffer, fast sanitization, and JNI stream gating
	mock := &mockPowerPlatform{}
	hub := &logHub{}
	hub.SetPlatform(mock)
	hub.SetStreamEnabled(false)
	hub.WriteMessage(log.LevelInfo, "\x1b[32mINFO[0012] hello world\x1b[0m")
	hub.WriteMessage(log.LevelWarn, "WARN[0003] plain warn")
	hub.WriteMessage(log.LevelDebug, "DEBUG[0004] filtered debug")
	hub.WriteMessage(log.LevelTrace, "TRACE[0005] filtered trace")
	if got := mock.logCalls.Load(); got != 0 {
		t.Fatalf("expected 0 JNI log callbacks when stream disabled, got %d", got)
	}
	if hub.Count() != 2 {
		t.Fatalf("expected hub.Count()=2, got %d", hub.Count())
	}
	var entries []LogEntry
	if err := json.Unmarshal([]byte(hub.RecentJson()), &entries); err != nil {
		t.Fatalf("unmarshal RecentJson: %v", err)
	}
	if len(entries) != 2 || entries[0].Message != "hello world" || entries[1].Message != "plain warn" {
		t.Fatalf("unexpected sanitized entries: %+v", entries)
	}
	hub.SetStreamEnabled(true)
	hub.WriteMessage(log.LevelInfo, "streamed")
	if got := mock.logCalls.Load(); got != 1 {
		t.Fatalf("expected 1 JNI log callback when stream enabled, got %d", got)
	}

	// Verify platformBridge skips FindConnectionOwner when eager lookup is disabled,
	// and trafficTracker resolves owner lazily once on ConnectionsJson()
	SetEagerConnectionOwnerLookup(false)
	bridge := newPlatformBridge(mock, -1)
	owner, err := bridge.FindConnectionOwner(&adapter.FindConnectionOwnerRequest{
		IpProtocol:         6,
		SourceAddress:      "172.19.0.1",
		SourcePort:         12345,
		DestinationAddress: "198.18.0.5",
		DestinationPort:    443,
	})
	if err != nil || owner == nil || owner.UserId != -1 {
		t.Fatalf("expected silent UserId=-1 owner when eager lookup off, got %+v, err=%v", owner, err)
	}
	if mock.ownerCalls.Load() != 0 {
		t.Fatalf("expected 0 Android FindConnectionOwner calls when eager off, got %d", mock.ownerCalls.Load())
	}

	tracker := newTrafficTracker(mock)
	meta := adapter.InboundContext{
		Network:           "tcp",
		Source:            M.SocksaddrFrom(netip.MustParseAddr("172.19.0.1"), 12345),
		OriginDestination: M.SocksaddrFrom(netip.MustParseAddr("198.18.0.5"), 443),
		Destination:       M.ParseSocksaddrHostPort("example.com", 443),
	}
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	tracker.buildEntry(meta, nil, nil, up, down, nil)
	if mock.ownerCalls.Load() != 0 {
		t.Fatalf("buildEntry must not call FindConnectionOwner eagerly")
	}
	var snaps []ConnectionSnapshot
	if err := json.Unmarshal([]byte(tracker.ConnectionsJson()), &snaps); err != nil {
		t.Fatalf("unmarshal ConnectionsJson: %v", err)
	}
	if len(snaps) != 1 || snaps[0].Process != "com.example.testapp" {
		t.Fatalf("expected lazy resolved process=com.example.testapp, got %+v", snaps)
	}
	if mock.ownerCalls.Load() != 1 {
		t.Fatalf("expected 1 lazy owner call, got %d", mock.ownerCalls.Load())
	}
	// Second ConnectionsJson() call must use cached process without hitting Android again
	_ = tracker.ConnectionsJson()
	if mock.ownerCalls.Load() != 1 {
		t.Fatalf("expected cached owner lookup (still 1 call), got %d", mock.ownerCalls.Load())
	}

	// Verify RoutedFlow defers map registration until AttachFlow (matching upstream sing-box).
	unattached := tracker.RoutedFlow(nil, meta, nil, nil)
	if tracker.Count() != 1 {
		t.Fatalf("unattached RoutedFlow must not enter active map, got count=%d", tracker.Count())
	}
	unattached.AttachFlow(nil)
	if tracker.Count() != 2 {
		t.Fatalf("attached RoutedFlow should enter active map, got count=%d", tracker.Count())
	}
	unattached.CloseFlow(0)
	if tracker.Count() != 1 {
		t.Fatalf("closed RoutedFlow should be removed from active map, got count=%d", tracker.Count())
	}

	// Verify SetDefaultInterface populates androidInterfaceMonitor without nil error state.
	SetDefaultInterface("wlan0", 12)
	mon := bridge.CreateDefaultInterfaceMonitor(nil)
	if iface := mon.DefaultInterface(); iface == nil || iface.Name != "wlan0" || iface.Index != 12 {
		t.Fatalf("unexpected default interface: %+v", iface)
	}
	SetDefaultInterface("", 0)
	if iface := mon.DefaultInterface(); iface != nil {
		t.Fatalf("expected cleared default interface, got %+v", iface)
	}

	// Verify pause/wake/trim hooks are safe when core is idle
	DevicePause()
	DeviceWake()
	NetworkPause()
	NetworkWake()
	TrimMemory()

	// Verify Start does NOT instantiate duplicate upstream trafficcontrol.Manager
	tmpDir := setupTempDirs(t)
	_ = tmpDir
	SetDefaultInterface("wlan0", 7)
	defer SetDefaultInterface("", 0)
	minimalCfg := `{"log":{"level":"info"},"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}`
	if err := Start(minimalCfg, -1, nil); err != nil {
		t.Fatalf("Start minimal config: %v", err)
	}
	coreMu.Lock()
	dupMgr := service.PtrFromContext[trafficcontrol.Manager](mainCtx)
	noClashMode := service.PtrFromContext[clashmode.Manager](mainCtx)
	coreMu.Unlock()
	_ = Stop()
	if dupMgr != nil {
		t.Fatalf("expected no duplicate upstream trafficcontrol.Manager in box context")
	}
	if noClashMode != nil {
		t.Fatalf("expected no clashmode.Manager when config has no clash_mode rules")
	}

	// Verify clash_mode rules keep working without experimental.clash_api and still omit trafficcontrol.Manager
	clashModeCfg := `{"log":{"level":"info"},"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],"outbounds":[{"type":"direct","tag":"direct"}],"route":{"rules":[{"clash_mode":"Rule","action":"reject"}],"final":"direct"}}`
	if err := Start(clashModeCfg, -1, nil); err != nil {
		t.Fatalf("Start clash_mode config: %v", err)
	}
	coreMu.Lock()
	cmMgr := service.PtrFromContext[clashmode.Manager](mainCtx)
	dupMgr2 := service.PtrFromContext[trafficcontrol.Manager](mainCtx)
	preMatch := mainBox.Router().PreMatch(adapter.InboundContext{
		Network:     "tcp",
		Destination: M.ParseSocksaddrHostPort("1.1.1.1", 443),
	}, nil)
	coreMu.Unlock()
	_ = Stop()
	if dupMgr2 != nil {
		t.Fatalf("expected no duplicate trafficcontrol.Manager even with clash_mode rule")
	}
	if cmMgr == nil || cmMgr.Mode() != "Rule" {
		t.Fatalf("expected clashmode.Manager with default Mode=Rule, got %+v", cmMgr)
	}
	if preMatch.Action != adapter.PreMatchReject {
		t.Fatalf("expected clash_mode=Rule reject rule to match (PreMatchReject), got %v", preMatch.Action)
	}
}

func TestLibcoreImplicitCacheAndPersistedClashMode(t *testing.T) {
	var failUpstream atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failUpstream.Load() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"version":3,"rules":[{"domain":["cached.example"]}]}`))
	}))
	defer srv.Close()

	_ = setupTempDirs(t)
	SetDefaultInterface("wlan0", 7)
	defer SetDefaultInterface("", 0)

	// 1. Omitting experimental.cache_file preserves remote rule-set caching (HTTP 503 fallback)
	//    and selector persistence across restart.
	cfg := fmt.Sprintf(`{
		"log":{"level":"info"},
		"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],
		"outbounds":[
			{"type":"selector","tag":"sel","outbounds":["out-a","out-b"],"default":"out-a"},
			{"type":"direct","tag":"out-a"},
			{"type":"direct","tag":"out-b"}
		],
		"route":{
			"rule_set":[{"type":"remote","tag":"rs-test","format":"source","url":"%s/rs.json","download_detour":"out-a"}],
			"rules":[{"rule_set":["rs-test"],"action":"route","outbound":"sel"}],
			"final":"sel"
		}
	}`, srv.URL)
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("first Start: %v", err)
	}
	if err := SelectOutbound("sel", "out-b"); err != nil {
		_ = Stop()
		t.Fatalf("SelectOutbound(sel, out-b): %v", err)
	}
	_ = Stop()

	failUpstream.Store(true)
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("second Start should fall back to cached rule-set on HTTP 503, got: %v", err)
	}
	coreMu.Lock()
	groups := coreruntime.SnapshotGroups(mainBox, mainCtx)
	coreMu.Unlock()
	_ = Stop()
	if len(groups) != 1 || groups[0].Tag != "sel" || groups[0].Selected != "out-b" {
		t.Fatalf("expected persisted selector sel=out-b across restart, got %+v", groups)
	}

	// 2. Persisted "Global" clash_mode in cache.db is restored when clash_api is absent.
	_ = setupTempDirs(t)
	modeCfg := `{
		"log":{"level":"info"},
		"experimental":{"cache_file":{"enabled":true}},
		"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{"rules":[{"clash_mode":"Global","action":"reject"}],"final":"direct"}
	}`
	if err := Start(modeCfg, -1, nil); err != nil {
		t.Fatalf("seed mode Start: %v", err)
	}
	coreMu.Lock()
	cf := service.FromContext[adapter.CacheFile](mainCtx)
	coreMu.Unlock()
	if cf == nil {
		_ = Stop()
		t.Fatal("expected adapter.CacheFile")
	}
	if err := cf.StoreMode("Global"); err != nil {
		_ = Stop()
		t.Fatalf("StoreMode(Global): %v", err)
	}
	_ = Stop()

	if err := Start(modeCfg, -1, nil); err != nil {
		t.Fatalf("restart mode Start: %v", err)
	}
	coreMu.Lock()
	dup := service.PtrFromContext[trafficcontrol.Manager](mainCtx)
	cm := service.PtrFromContext[clashmode.Manager](mainCtx)
	preMatch := mainBox.Router().PreMatch(adapter.InboundContext{
		Network:     "tcp",
		Destination: M.ParseSocksaddrHostPort("1.1.1.1", 443),
	}, nil)
	coreMu.Unlock()
	_ = Stop()
	if dup != nil {
		t.Fatal("expected no duplicate trafficcontrol.Manager")
	}
	if cm == nil || cm.Mode() != "Global" {
		t.Fatalf("expected restored clashmode.Manager Mode=Global, got %+v", cm)
	}
	if preMatch.Action != adapter.PreMatchReject {
		t.Fatalf("expected clash_mode=Global reject rule to match (PreMatchReject), got %v", preMatch.Action)
	}

	// 3. Synthetic internal initializer service type must not be constructible from user JSON.
	badCfg := `{"services":[{"type":"__hacbox_clash_mode_init","tag":"forbidden"}],"outbounds":[{"type":"direct","tag":"direct"}]}`
	if err := CheckConfig(badCfg); err == nil {
		t.Fatal("expected CheckConfig to reject internal __hacbox_clash_mode_init service type")
	}
}

func TestLibcoreIsRunningNonBlockingDuringSlowStart(t *testing.T) {
	reqArrived := make(chan struct{})
	releaseResp := make(chan struct{})
	var once sync.Once
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		once.Do(func() { close(reqArrived) })
		<-releaseResp
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"version":3,"rules":[{"domain":["slow.example"]}]}`))
	}))
	defer srv.Close()

	_ = setupTempDirs(t)
	SetDefaultInterface("wlan0", 7)
	defer SetDefaultInterface("", 0)

	cfg := fmt.Sprintf(`{
		"log":{"level":"info"},
		"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{
			"rule_set":[{"type":"remote","tag":"rs-slow","format":"source","url":"%s/rs.json","download_detour":"direct"}],
			"rules":[{"rule_set":["rs-slow"],"action":"route","outbound":"direct"}],
			"final":"direct"
		}
	}`, srv.URL)

	startDone := make(chan error, 1)
	go func() {
		startDone <- Start(cfg, -1, nil)
	}()

	select {
	case <-reqArrived:
	case <-time.After(5 * time.Second):
		close(releaseResp)
		t.Fatal("timed out waiting for Start to fetch slow remote rule-set")
	}

	isRunningCh := make(chan bool, 1)
	go func() {
		isRunningCh <- IsRunning()
	}()
	select {
	case running := <-isRunningCh:
		if running {
			close(releaseResp)
			<-startDone
			_ = Stop()
			t.Fatal("expected IsRunning()=false while Start() is still blocked on initial rule-set fetch")
		}
	case <-time.After(250 * time.Millisecond):
		close(releaseResp)
		<-startDone
		_ = Stop()
		t.Fatal("IsRunning() blocked on coreMu while Start() waited for slow remote rule-set")
	}

	close(releaseResp)
	if err := <-startDone; err != nil {
		t.Fatalf("Start failed after unblocking rule-set: %v", err)
	}
	if !IsRunning() {
		_ = Stop()
		t.Fatal("expected IsRunning()=true after Start() succeeded")
	}
	_ = Stop()
	if IsRunning() {
		t.Fatal("expected IsRunning()=false after Stop()")
	}
}

func setupTempDirs(t *testing.T) string {
	t.Helper()
	coreMu.Lock()
	prevBase, prevWork, prevTemp := baseDir, workingDir, tempDir
	coreMu.Unlock()
	t.Cleanup(func() {
		coreMu.Lock()
		baseDir, workingDir, tempDir = prevBase, prevWork, prevTemp
		coreMu.Unlock()
	})
	dir := t.TempDir()
	if err := Setup(dir, dir, dir); err != nil {
		t.Fatalf("Setup: %v", err)
	}
	return dir
}

func TestResetNetworkConcurrentWithStopDoesNotRaceOrPanic(t *testing.T) {
	_ = setupTempDirs(t)
	SetDefaultInterface("wlan0", 7)
	defer SetDefaultInterface("", 0)

	cfg := `{
		"log":{"level":"error"},
		"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{"final":"direct"}
	}`
	for iter := 0; iter < 5; iter++ {
		if err := Start(cfg, -1, nil); err != nil {
			t.Fatalf("iter %d Start: %v", iter, err)
		}
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			for i := 0; i < 4; i++ {
				ResetNetwork()
			}
		}()
		go func() {
			defer wg.Done()
			time.Sleep(time.Millisecond)
			_ = Stop()
		}()
		wg.Wait()
		_ = Stop()
	}
}

type testPhysicalPlatform struct {
	mockPowerPlatform
	handle atomic.Int64
}

func (p *testPhysicalPlatform) BindPhysicalSocket(_ int32, handle int64) bool {
	p.handle.Store(handle)
	return true
}

func TestPhysicalDNSFollowsNetworkAndPreservesLocal(t *testing.T) {
	_ = setupTempDirs(t)

	platform := &testPhysicalPlatform{}
	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ready := make(chan struct{})
	server := &mDNS.Server{
		PacketConn:        listener,
		NotifyStartedFunc: func() { close(ready) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			response := new(mDNS.Msg).SetReply(query)
			addr := net.IPv4(192, 0, 2, byte(platform.handle.Load()))
			response.Answer = []mDNS.RR{&mDNS.A{
				Hdr: mDNS.RR_Header{Name: query.Question[0].Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 120},
				A:   addr,
			}}
			_ = w.WriteMsg(response)
		}),
	}
	go server.ActivateAndServe()
	<-ready
	t.Cleanup(func() { _ = server.Shutdown() })

	cfg := `{
		"dns": {
			"servers": [{"type":"local","tag":"system"},{"type":"android-physical","tag":"physical"}],
			"rules": [{"preferred_by":"system","server":"system"}],
			"final": "physical",
			"strategy": "ipv4_only"
		},
		"outbounds": [{"type":"direct","tag":"direct"}],
		"route": {"final":"direct"}
	}`
	if err := Start(cfg, -1, platform); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = Stop()
		SetPhysicalDnsServers(0, "")
		SetPlatform(nil)
	})
	router := service.FromContext[adapter.DNSRouter](mainCtx)
	servers := []netip.AddrPort{listener.LocalAddr().(*net.UDPAddr).AddrPort()}
	for _, handle := range []int64{1, 2} {
		currentPhysicalNetwork.Store(newPhysicalNetwork(handle, servers))
		ResetNetwork()
		addrs, err := router.Lookup(context.Background(), "portal.office.example", adapter.DNSQueryOptions{})
		want := fmt.Sprintf("192.0.2.%d", handle)
		if err != nil || len(addrs) != 1 || addrs[0].String() != want {
			t.Fatalf("network %d lookup = %v, %v; want %s", handle, addrs, err, want)
		}
	}

	SetPhysicalDnsServers(0, "")
	if _, err := router.Lookup(context.Background(), "portal.office.example", adapter.DNSQueryOptions{}); err == nil {
		t.Fatal("physical DNS lookup succeeded after the network was removed")
	}
}

type testForwardRouter struct {
	adapter.Router
}

func (testForwardRouter) PreMatch(adapter.InboundContext, []byte) adapter.PreMatchResult {
	return adapter.PreMatchResult{Action: adapter.PreMatchContinue}
}

func TestTunSubnetUDPPreMatch(t *testing.T) {
	tun := &option.TunInboundOptions{
		Address: []netip.Prefix{
			netip.MustParsePrefix("192.0.2.5/30"),
			netip.MustParsePrefix("198.51.100.11/31"),
			netip.MustParsePrefix("198.51.100.20/32"),
		},
	}
	router := &tunSubnetRouter{Router: testForwardRouter{}, networkAddresses: tunNetworkAddresses(tun)}
	for _, tc := range []struct {
		network string
		target  string
		want    adapter.PreMatchAction
	}{
		{"udp", "192.0.2.4:8567", adapter.PreMatchDrop},
		{"udp", "192.0.2.4:56481", adapter.PreMatchDrop},
		{"udp", "192.0.2.6:53", adapter.PreMatchContinue},
		{"udp", "203.0.113.17:56481", adapter.PreMatchContinue},
		{"udp", "198.51.100.10:8567", adapter.PreMatchContinue},
		{"udp", "198.51.100.20:8567", adapter.PreMatchContinue},
		{"tcp", "192.0.2.4:8567", adapter.PreMatchContinue},
	} {
		metadata := adapter.InboundContext{Network: tc.network, Destination: M.ParseSocksaddr(tc.target)}
		if got := router.PreMatch(metadata, nil).Action; got != tc.want {
			t.Errorf("%s %s = %v, want %v", tc.network, tc.target, got, tc.want)
		}
	}
}

func TestCheckConfigAcceptsNormalizedOpenVPNPeerFingerprint(t *testing.T) {
	ep := topology.BuildOpenVPNEndpoint(topology.ProxyConfig{
		Protocol:    "OPENVPN",
		Server:      "198.51.100.40",
		ServerPort:  1194,
		OvpnMode:    "tls",
		OvpnNetwork: "udp",
		OvpnPeerFingerprints: []string{
			"AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99",
			"sha256:11-22-33-44-55-66-77-88-99-00-AA-BB-CC-DD-EE-FF-11-22-33-44-55-66-77-88-99-00-AA-BB-CC-DD-EE-FF",
		},
	}, "proxy", "")
	doc := map[string]any{
		"log":       map[string]any{"disabled": true},
		"endpoints": []any{ep},
		"outbounds": []any{map[string]any{"type": "direct", "tag": "direct"}},
		"route":     map[string]any{"final": "proxy"},
	}
	raw, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	if err := CheckConfig(string(raw)); err != nil {
		t.Fatalf("CheckConfig rejected OpenVPN endpoint built from colon/sha256 peer_fingerprint: %v\nconfig=%s", err, string(raw))
	}
}
