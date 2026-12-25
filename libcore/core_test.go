package libcore

import (
	"context"
	"crypto/x509"
	"encoding/binary"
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
	"strings"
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
	"github.com/sagernet/sing/common/control"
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
	// Resolve bundled assets from the package even after Setup used a temporary workspace.
	coreMu.Lock()
	previous := workingDir
	workingDir = "."
	coreMu.Unlock()
	t.Cleanup(func() {
		coreMu.Lock()
		workingDir = previous
		coreMu.Unlock()
	})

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
			{"tag": "proxy", "type": "hysteria2", "server": "hy.entry.example.org", "server_port": 443, "password": "pw", "domain_resolver": "dns-node", "tls": {"enabled": true, "server_name": "hy.entry.example.org"}},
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
	// Use an explicit static UDP DNS server so non-Android Linux hosts (e.g. Ubuntu CI runners
	// with systemd-resolved on D-Bus) do not start DBusResolvedResolver and overwrite the
	// synthetic Android InterfaceFinder with host interfaces via ByIndex -> net.Interfaces().
	minimalCfg := `{"log":{"level":"info"},"dns":{"servers":[{"tag":"dns-stub","type":"udp","server":"127.0.0.1"}]},"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}`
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

func TestResetNetworkClearsOptimisticDNSCacheAndPreservesFakeIP(t *testing.T) {
	_ = setupTempDirs(t)

	var answerOctet atomic.Int32
	answerOctet.Store(1)
	var queryCount atomic.Int32

	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ready := make(chan struct{})
	server := &mDNS.Server{
		PacketConn:        listener,
		NotifyStartedFunc: func() { close(ready) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			queryCount.Add(1)
			response := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 && query.Question[0].Qtype == mDNS.TypeA {
				response.Answer = []mDNS.RR{&mDNS.A{
					Hdr: mDNS.RR_Header{Name: query.Question[0].Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 300},
					A:   net.IPv4(198, 51, 100, byte(answerOctet.Load())),
				}}
			}
			_ = w.WriteMsg(response)
		}),
	}
	go server.ActivateAndServe()
	<-ready
	t.Cleanup(func() { _ = server.Shutdown() })

	udpAddr := listener.LocalAddr().(*net.UDPAddr)
	cfg := fmt.Sprintf(`{
		"log": {"level": "error"},
		"dns": {
			"servers": [
				{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d},
				{"type": "fakeip", "tag": "dns-fakeip", "inet4_range": "198.18.0.0/15"}
			],
			"rules": [
				{"domain_suffix": ["domestic.example"], "server": "dns-direct"},
				{"query_type": ["A"], "server": "dns-fakeip"}
			],
			"final": "dns-direct",
			"strategy": "ipv4_only",
			"optimistic": true
		},
		"outbounds": [{"type": "direct", "tag": "direct"}],
		"route": {"final": "direct"},
		"experimental": {
			"cache_file": {"enabled": true, "store_fakeip": true}
		}
	}`, udpAddr.Port)

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	t.Cleanup(func() { _ = Stop() })

	router := service.FromContext[adapter.DNSRouter](mainCtx)
	if router == nil {
		t.Fatal("DNSRouter missing from mainCtx")
	}

	exchangeA := func(domain string) netip.Addr {
		t.Helper()
		q := new(mDNS.Msg)
		q.SetQuestion(mDNS.Fqdn(domain), mDNS.TypeA)
		resp, err := router.Exchange(context.Background(), q, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("Exchange(%s): %v", domain, err)
		}
		for _, rr := range resp.Answer {
			if a, ok := rr.(*mDNS.A); ok {
				if addr, ok := netip.AddrFromSlice(a.A.To4()); ok {
					return addr
				}
			}
		}
		t.Fatalf("Exchange(%s) returned no A record: %v", domain, resp.Answer)
		return netip.Addr{}
	}

	// 1. First domestic query caches 198.51.100.1 (TTL=300s, optimistic=true).
	if got := exchangeA("api.domestic.example"); got.String() != "198.51.100.1" {
		t.Fatalf("first domestic lookup = %s; want 198.51.100.1", got)
	}
	if got := queryCount.Load(); got != 1 {
		t.Fatalf("queryCount after first lookup = %d, want 1", got)
	}

	// Also allocate a FakeIP mapping for an overseas domain before ResetNetwork.
	fake1 := exchangeA("overseas.example")
	if !netip.MustParsePrefix("198.18.0.0/15").Contains(fake1) {
		t.Fatalf("first fakeip lookup = %s; want 198.18.0.0/15", fake1)
	}

	// 2. Upstream changes answer (simulating ISP/CDN change after Wi-Fi -> 5G switch).
	// Before ResetNetwork(), optimistic RAM cache still serves 198.51.100.1 without hitting server.
	answerOctet.Store(2)
	if got := exchangeA("api.domestic.example"); got.String() != "198.51.100.1" {
		t.Fatalf("cached lookup before ResetNetwork = %s; want 198.51.100.1", got)
	}
	if got := queryCount.Load(); got != 1 {
		t.Fatalf("queryCount while cached = %d, want 1", got)
	}

	// 3. ResetNetwork() must clear RAM DNS cache so domestic lookup refreshes to 198.51.100.2,
	// while preserving the FakeIP bbolt mapping for overseas.example!
	ResetNetwork()

	if got := exchangeA("api.domestic.example"); got.String() != "198.51.100.2" {
		t.Fatalf("post-ResetNetwork domestic lookup = %s; want 198.51.100.2", got)
	}
	if got := queryCount.Load(); got < 2 {
		t.Fatalf("queryCount after ResetNetwork = %d, want >= 2", got)
	}

	if fake2 := exchangeA("overseas.example"); fake2 != fake1 {
		t.Fatalf("post-ResetNetwork fakeip lookup = %s; want preserved %s", fake2, fake1)
	}
}

func TestDynamicDirectIPv6HotSwitchWithoutRestart(t *testing.T) {
	_ = setupTempDirs(t)
	SetDirectIpv6Enabled(true)
	t.Cleanup(func() { SetDirectIpv6Enabled(true) })

	var aaaaHits atomic.Int32
	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ready := make(chan struct{})
	server := &mDNS.Server{
		PacketConn:        listener,
		NotifyStartedFunc: func() { close(ready) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			resp := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 {
				q := query.Question[0]
				switch q.Qtype {
				case mDNS.TypeA:
					resp.Answer = []mDNS.RR{&mDNS.A{
						Hdr: mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 300},
						A:   net.IPv4(198, 51, 100, 10),
					}}
				case mDNS.TypeAAAA:
					aaaaHits.Add(1)
					resp.Answer = []mDNS.RR{&mDNS.AAAA{
						Hdr:  mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
						AAAA: net.ParseIP("2001:db8::10"),
					}}
				case mDNS.TypeHTTPS:
					resp.Answer = []mDNS.RR{&mDNS.HTTPS{
						SVCB: mDNS.SVCB{
							Hdr:      mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 300},
							Priority: 1,
							Target:   ".",
							Value: []mDNS.SVCBKeyValue{
								&mDNS.SVCBIPv6Hint{Hint: []net.IP{net.ParseIP("2001:db8::10")}},
							},
						},
					}}
				}
			}
			_ = w.WriteMsg(resp)
		}),
	}
	go server.ActivateAndServe()
	<-ready
	t.Cleanup(func() { _ = server.Shutdown() })

	udpAddr := listener.LocalAddr().(*net.UDPAddr)
	cfg := fmt.Sprintf(`{
		"log": {"level": "error"},
		"dns": {
			"servers": [
				{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d},
				{"type": "udp", "tag": "dns-remote", "server": "127.0.0.1", "server_port": %d}
			],
			"rules": [
				{"domain_suffix": ["domestic.example"], "server": "dns-direct"},
				{"domain_suffix": ["overseas.example"], "server": "dns-remote"}
			],
			"final": "dns-direct",
			"optimistic": true
		},
		"outbounds": [{"type": "direct", "tag": "direct"}],
		"route": {"final": "direct"}
	}`, udpAddr.Port, udpAddr.Port)

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	t.Cleanup(func() { _ = Stop() })

	router := service.FromContext[adapter.DNSRouter](mainCtx)
	exchange := func(domain string, qtype uint16) *mDNS.Msg {
		t.Helper()
		q := new(mDNS.Msg)
		q.SetQuestion(mDNS.Fqdn(domain), qtype)
		resp, err := router.Exchange(context.Background(), q, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("Exchange(%s, %d): %v", domain, qtype, err)
		}
		return resp
	}

	// 1. Dual-stack Wi-Fi (directIPv6=true): domestic A, AAAA, and HTTPS all resolve.
	if resp := exchange("app.domestic.example", mDNS.TypeAAAA); len(resp.Answer) != 1 {
		t.Fatalf("directIPv6=true AAAA answers = %d, want 1", len(resp.Answer))
	}
	if resp := exchange("app.domestic.example", mDNS.TypeHTTPS); len(resp.Answer) != 1 {
		t.Fatalf("directIPv6=true HTTPS answers = %d, want 1", len(resp.Answer))
	}
	hitsAfterEnable := aaaaHits.Load()

	// 2. Seamless switch to IPv4-only 5G (directIPv6=false, NO restart!):
	// domestic AAAA returns 0ms empty NOERROR without querying upstream;
	// domestic HTTPS preserves service discovery while stripping ipv6hint;
	// domestic A & remote AAAA still work.
	SetDirectIpv6Enabled(false)
	if resp := exchange("app.domestic.example", mDNS.TypeAAAA); resp.Rcode != mDNS.RcodeSuccess || len(resp.Answer) != 0 {
		t.Fatalf("directIPv6=false domestic AAAA = rcode %d answers %d, want NOERROR with 0 answers", resp.Rcode, len(resp.Answer))
	}
	httpsResp := exchange("app.domestic.example", mDNS.TypeHTTPS)
	if httpsResp.Rcode != mDNS.RcodeSuccess || len(httpsResp.Answer) != 1 {
		t.Fatalf("directIPv6=false domestic HTTPS = rcode %d answers %d, want NOERROR with 1 sanitized HTTPS RR", httpsResp.Rcode, len(httpsResp.Answer))
	}
	if hrr, ok := httpsResp.Answer[0].(*mDNS.HTTPS); !ok {
		t.Fatalf("directIPv6=false domestic HTTPS answer type = %T, want *dns.HTTPS", httpsResp.Answer[0])
	} else {
		for _, kv := range hrr.Value {
			if _, isV6Hint := kv.(*mDNS.SVCBIPv6Hint); isV6Hint {
				t.Fatalf("directIPv6=false domestic HTTPS still contained ipv6hint: %v", hrr)
			}
		}
	}
	if aaaaHits.Load() != hitsAfterEnable {
		t.Fatalf("upstream AAAA hit while directIPv6=false: got %d, want %d", aaaaHits.Load(), hitsAfterEnable)
	}
	if resp := exchange("app.domestic.example", mDNS.TypeA); len(resp.Answer) != 1 {
		t.Fatalf("directIPv6=false domestic A answers = %d, want 1", len(resp.Answer))
	}
	if resp := exchange("app.overseas.example", mDNS.TypeAAAA); len(resp.Answer) != 1 {
		t.Fatalf("directIPv6=false remote AAAA answers = %d, want 1 (remote must stay unaffected)", len(resp.Answer))
	}

	// 3. Seamless switch back to dual-stack Wi-Fi (directIPv6=true, NO restart!):
	// domestic AAAA immediately resolves again, and HTTPS ipv6hint is restored.
	SetDirectIpv6Enabled(true)
	if resp := exchange("app.domestic.example", mDNS.TypeAAAA); len(resp.Answer) != 1 {
		t.Fatalf("re-enabled directIPv6=true AAAA answers = %d, want 1", len(resp.Answer))
	}
	if reHttps := exchange("app.domestic.example", mDNS.TypeHTTPS); len(reHttps.Answer) != 1 {
		t.Fatalf("re-enabled directIPv6=true HTTPS answers = %d, want 1", len(reHttps.Answer))
	} else if hrr, ok := reHttps.Answer[0].(*mDNS.HTTPS); !ok || len(hrr.Value) != 1 {
		t.Fatalf("re-enabled directIPv6=true HTTPS did not restore ipv6hint: %v", reHttps.Answer[0])
	}
}

func TestAdaptiveDirectIPv6EvalFallbackAndProbeIsolation(t *testing.T) {
	_ = setupTempDirs(t)
	SetDirectIpv6Enabled(true)
	t.Cleanup(func() { SetDirectIpv6Enabled(true) })

	// Direct mock DNS: domestic A/AAAA, empty NOERROR for unlisted IPv4-only CN, and unreachable AAAA for unlisted overseas.
	directLn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	directReady := make(chan struct{})
	directSrv := &mDNS.Server{
		PacketConn:        directLn,
		NotifyStartedFunc: func() { close(directReady) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			resp := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 {
				q := query.Question[0]
				switch q.Qtype {
				case mDNS.TypeA:
					resp.Answer = []mDNS.RR{&mDNS.A{
						Hdr: mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 300},
						A:   net.IPv4(198, 51, 100, 20),
					}}
				case mDNS.TypeAAAA:
					if q.Name != "ipv4only-cn.unlisted.example." {
						resp.Answer = []mDNS.RR{&mDNS.AAAA{
							Hdr:  mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
							AAAA: net.ParseIP("2001:db8:1::20"),
						}}
					}
				}
			}
			_ = w.WriteMsg(resp)
		}),
	}
	go directSrv.ActivateAndServe()
	<-directReady
	t.Cleanup(func() { _ = directSrv.Shutdown() })

	// Remote mock DNS: returns proxied IPv6 record 2001:db8:99::99 for unlisted overseas AAAA.
	remoteLn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	remoteReady := make(chan struct{})
	remoteSrv := &mDNS.Server{
		PacketConn:        remoteLn,
		NotifyStartedFunc: func() { close(remoteReady) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			resp := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 && query.Question[0].Qtype == mDNS.TypeAAAA {
				resp.Answer = []mDNS.RR{&mDNS.AAAA{
					Hdr:  mDNS.RR_Header{Name: query.Question[0].Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
					AAAA: net.ParseIP("2001:db8:99::99"),
				}}
			}
			_ = w.WriteMsg(resp)
		}),
	}
	go remoteSrv.ActivateAndServe()
	<-remoteReady
	t.Cleanup(func() { _ = remoteSrv.Shutdown() })

	directPort := directLn.LocalAddr().(*net.UDPAddr).Port
	remotePort := remoteLn.LocalAddr().(*net.UDPAddr).Port
	cfg := fmt.Sprintf(`{
		"log": {"level": "error"},
		"dns": {
			"servers": [
				{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d},
				{"type": "udp", "tag": "dns-direct-eval", "server": "127.0.0.1", "server_port": %d},
				{"type": "udp", "tag": "dns-remote", "server": "127.0.0.1", "server_port": %d}
			],
			"rules": [
				{"domain_suffix": ["domestic.example"], "server": "dns-direct"},
				{"query_type": ["A", "AAAA"], "action": "evaluate", "server": "dns-direct-eval", "timeout": "2s"},
				{"match_response": true, "ip_is_private": true, "action": "respond"},
				{
					"type": "logical",
					"mode": "and",
					"rules": [
						{"query_type": ["AAAA"]},
						{"match_response": true, "response_rcode": "NOERROR"},
						{"match_response": true, "ip_accept_any": true, "invert": true}
					],
					"action": "respond"
				}
			],
			"final": "dns-remote",
			"optimistic": true
		},
		"outbounds": [{"type": "direct", "tag": "direct"}],
		"route": {"final": "direct"}
	}`, directPort, directPort, remotePort)

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	router := service.FromContext[adapter.DNSRouter](mainCtx)

	exchangeAAAA := func(domain string) *mDNS.Msg {
		t.Helper()
		q := new(mDNS.Msg)
		q.SetQuestion(mDNS.Fqdn(domain), mDNS.TypeAAAA)
		resp, err := router.Exchange(context.Background(), q, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("Exchange(%s): %v", domain, err)
		}
		return resp
	}

	// On IPv4-only physical network (directIPv6=false):
	// 1. Known domestic AAAA is fast-suppressed with empty NOERROR.
	// 2. Unlisted overseas domain AAAA MUST NOT be swallowed by the empty-NOERROR evaluate guard;
	//    it must fall through dns-direct-eval (REFUSED) to dns-remote and receive 2001:db8:99::99!
	SetDirectIpv6Enabled(false)
	domResp := exchangeAAAA("cdn.domestic.example")
	if domResp.Rcode != mDNS.RcodeSuccess || len(domResp.Answer) != 0 {
		t.Fatalf("domestic AAAA while directIPv6=false = rcode %d answers %d, want NOERROR/0", domResp.Rcode, len(domResp.Answer))
	}
	overseasResp := exchangeAAAA("ipv6only.unlisted.example")
	if overseasResp.Rcode != mDNS.RcodeSuccess || len(overseasResp.Answer) != 1 {
		t.Fatalf("unlisted overseas AAAA while directIPv6=false = rcode %d answers %d, want NOERROR/1 from dns-remote", overseasResp.Rcode, len(overseasResp.Answer))
	}
	if aaaa, ok := overseasResp.Answer[0].(*mDNS.AAAA); !ok || aaaa.AAAA.String() != "2001:db8:99::99" {
		t.Fatalf("unlisted overseas AAAA = %v, want 2001:db8:99::99", overseasResp.Answer[0])
	}

	// 3. Offline/probe UrlTest uses newBaseContext() (adaptive direct IPv6 registry disabled) so it
	//    must NOT inherit directIPv6Enabled=false even while VPN is paused or stopped!
	probeCtx := newBaseContext()
	probeReg := service.FromContext[adapter.DNSTransportRegistry](probeCtx)
	if _, wrapped := probeReg.(*adaptiveDirectIPv6Registry); wrapped {
		t.Fatal("newBaseContext() must not wrap DNSTransportRegistry with adaptiveDirectIPv6Registry")
	}

	// 4. Stop() must reset directIPv6Enabled back to true so future state starts clean.
	if err := Stop(); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	if !IsDirectIpv6Enabled() {
		t.Fatal("Stop() must reset directIPv6Enabled to true")
	}
}

type stubCloser struct {
	closed atomic.Bool
}

func (s *stubCloser) Close() error {
	s.closed.Store(true)
	return nil
}

func TestCloseDirectIpv6ConnectionsLeavesIpv4AndProxyIntact(t *testing.T) {
	tr := newTrafficTracker(nil)

	directV4Closer := &stubCloser{}
	directV6Closer := &stubCloser{}
	directDomainV6Closer := &stubCloser{}
	proxyV6Closer := &stubCloser{}

	directV4 := &trackedConnection{
		id:          "dv4",
		network:     "tcp",
		outbound:    "direct",
		isDirect:    true,
		srcAddr:     netip.MustParseAddrPort("172.19.0.1:40001"),
		origDstAddr: netip.MustParseAddrPort("198.51.100.1:443"),
		destination: "198.51.100.1:443",
		upload:      new(atomic.Int64),
		download:    new(atomic.Int64),
		closer:      directV4Closer,
	}
	directV6 := &trackedConnection{
		id:          "dv6",
		network:     "tcp",
		outbound:    "direct",
		isDirect:    true,
		srcAddr:     netip.MustParseAddrPort("[fdfe:dcba:9876::1]:40002"),
		origDstAddr: netip.MustParseAddrPort("[2001:db8::1]:443"),
		destination: "[2001:db8::1]:443",
		upload:      new(atomic.Int64),
		download:    new(atomic.Int64),
		closer:      directV6Closer,
	}
	directV4FromV6InboundCloser := &stubCloser{}
	directV4FromV6Inbound := &trackedConnection{
		id:          "dv4v6in",
		network:     "tcp",
		outbound:    "direct",
		isDirect:    true,
		srcAddr:     netip.MustParseAddrPort("[::1]:40005"),
		origDstAddr: netip.MustParseAddrPort("198.51.100.2:443"),
		destination: "198.51.100.2:443",
		upload:      new(atomic.Int64),
		download:    new(atomic.Int64),
		closer:      directV4FromV6InboundCloser,
	}
	directV4FromV6Inbound.remoteFamily.Store(4)
	directDomainV6 := &trackedConnection{
		id:          "ddv6",
		network:     "tcp",
		outbound:    "direct",
		isDirect:    true,
		srcAddr:     netip.MustParseAddrPort("127.0.0.1:40003"),
		destination: "example.cn:443",
		upload:      new(atomic.Int64),
		download:    new(atomic.Int64),
		closer:      directDomainV6Closer,
	}
	directDomainV6.remoteFamily.Store(6)
	proxyV6 := &trackedConnection{
		id:          "pv6",
		network:     "tcp",
		outbound:    "proxy",
		isDirect:    false,
		srcAddr:     netip.MustParseAddrPort("[fdfe:dcba:9876::1]:40004"),
		origDstAddr: netip.MustParseAddrPort("[2001:db8::3]:443"),
		destination: "[2001:db8::3]:443",
		upload:      new(atomic.Int64),
		download:    new(atomic.Int64),
		closer:      proxyV6Closer,
	}
	tr.addEntry(directV4)
	tr.addEntry(directV4FromV6Inbound)
	tr.addEntry(directV6)
	tr.addEntry(directDomainV6)
	tr.addEntry(proxyV6)

	closed := tr.CloseDirectIPv6()
	if closed != 2 {
		t.Fatalf("CloseDirectIPv6 closed = %d, want 2", closed)
	}
	if !directV6Closer.closed.Load() || !directDomainV6Closer.closed.Load() {
		t.Fatal("expected both direct IPv6 connections to be closed")
	}
	if directV4Closer.closed.Load() || directV4FromV6InboundCloser.closed.Load() {
		t.Fatal("healthy direct IPv4 connections (including from [::1] inbound) must NOT be closed when IPv6 drops")
	}
	if proxyV6Closer.closed.Load() {
		t.Fatal("proxied IPv6 connection must NOT be closed when direct IPv6 drops")
	}
	if tr.Count() != 3 {
		t.Fatalf("remaining tracked connections = %d, want 3", tr.Count())
	}
}

func startTCPEchoServer(t *testing.T, network, addr string) (int, func()) {
	t.Helper()
	ln, err := net.Listen(network, addr)
	if err != nil {
		t.Skipf("loopback listener %s/%s unavailable: %v", network, addr, err)
	}
	var wg sync.WaitGroup
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			wg.Add(1)
			go func(conn net.Conn) {
				defer wg.Done()
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()
	return ln.Addr().(*net.TCPAddr).Port, func() {
		_ = ln.Close()
		wg.Wait()
	}
}

func dialSocks5Target(t *testing.T, proxyAddr string, dstHost string, dstPort int) net.Conn {
	t.Helper()
	c, err := net.DialTimeout("tcp", proxyAddr, 3*time.Second)
	if err != nil {
		t.Fatalf("dial mixed proxy %s: %v", proxyAddr, err)
	}
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		_ = c.Close()
		t.Fatalf("socks5 greeting write: %v", err)
	}
	var greetResp [2]byte
	if _, err := io.ReadFull(c, greetResp[:]); err != nil || greetResp[0] != 0x05 || greetResp[1] != 0x00 {
		_ = c.Close()
		t.Fatalf("socks5 greeting resp=%v err=%v", greetResp, err)
	}
	req := []byte{0x05, 0x01, 0x00}
	if ip := net.ParseIP(dstHost); ip != nil {
		if ip4 := ip.To4(); ip4 != nil {
			req = append(req, 0x01)
			req = append(req, ip4...)
		} else {
			req = append(req, 0x04)
			req = append(req, ip.To16()...)
		}
	} else {
		req = append(req, 0x03, byte(len(dstHost)))
		req = append(req, []byte(dstHost)...)
	}
	var portBuf [2]byte
	binary.BigEndian.PutUint16(portBuf[:], uint16(dstPort))
	req = append(req, portBuf[:]...)
	if _, err := c.Write(req); err != nil {
		_ = c.Close()
		t.Fatalf("socks5 connect write: %v", err)
	}
	var hdr [4]byte
	if _, err := io.ReadFull(c, hdr[:]); err != nil || hdr[1] != 0x00 {
		_ = c.Close()
		t.Fatalf("socks5 connect hdr=%v err=%v", hdr, err)
	}
	switch hdr[3] {
	case 0x01:
		var discard [6]byte
		_, _ = io.ReadFull(c, discard[:])
	case 0x04:
		var discard [18]byte
		_, _ = io.ReadFull(c, discard[:])
	case 0x03:
		var l [1]byte
		_, _ = io.ReadFull(c, l[:])
		discard := make([]byte, int(l[0])+2)
		_, _ = io.ReadFull(c, discard)
	}
	_ = c.SetDeadline(time.Time{})
	return c
}

func TestCloseDirectIpv6RealDualStackLoopback(t *testing.T) {
	_ = setupTempDirs(t)
	t.Cleanup(func() {
		_ = Stop()
		SetDirectIpv6Enabled(true)
	})

	v4Port, stopV4 := startTCPEchoServer(t, "tcp4", "127.0.0.1:0")
	defer stopV4()
	v6Port, stopV6 := startTCPEchoServer(t, "tcp6", "[::1]:0")
	defer stopV6()

	// Find a dual-stack free TCP port for mixed inbound on "::".
	probeLn, err := net.Listen("tcp", "[::]:0")
	if err != nil {
		t.Skipf("dual-stack [::] listen unavailable: %v", err)
	}
	mixedPort := probeLn.Addr().(*net.TCPAddr).Port
	_ = probeLn.Close()

	// Local mock DNS mapping v6only.direct.test -> ::1 so FQDN outbound resolves to IPv6.
	dnsLn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	dnsReady := make(chan struct{})
	dnsSrv := &mDNS.Server{
		PacketConn:        dnsLn,
		NotifyStartedFunc: func() { close(dnsReady) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			resp := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 && query.Question[0].Qtype == mDNS.TypeAAAA &&
				query.Question[0].Name == "v6only.direct.test." {
				resp.Answer = []mDNS.RR{&mDNS.AAAA{
					Hdr:  mDNS.RR_Header{Name: query.Question[0].Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 60},
					AAAA: net.ParseIP("::1"),
				}}
			}
			_ = w.WriteMsg(resp)
		}),
	}
	go dnsSrv.ActivateAndServe()
	<-dnsReady
	t.Cleanup(func() { _ = dnsSrv.Shutdown() })

	cfg := fmt.Sprintf(`{
		"log": {"level": "error"},
		"dns": {
			"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}],
			"final": "dns-direct"
		},
		"inbounds": [
			{"type": "mixed", "tag": "mixed-in", "listen": "::", "listen_port": %d}
		],
		"outbounds": [
			{"type": "direct", "tag": "direct"}
		],
		"route": {
			"default_domain_resolver": "dns-direct",
			"final": "direct"
		}
	}`, dnsLn.LocalAddr().(*net.UDPAddr).Port, mixedPort)

	SetDirectIpv6Enabled(true)
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}

	// Stream A: client enters via IPv6 inbound ([::1]) -> dials real IPv4 outbound (127.0.0.1:v4Port).
	streamV4FromV6In := dialSocks5Target(t, fmt.Sprintf("[::1]:%d", mixedPort), "127.0.0.1", v4Port)
	defer streamV4FromV6In.Close()
	// Stream B: client enters via IPv4 inbound (127.0.0.1) -> dials FQDN resolving to IPv6 outbound ([::1]:v6Port).
	streamV6FromV4In := dialSocks5Target(t, fmt.Sprintf("127.0.0.1:%d", mixedPort), "v6only.direct.test", v6Port)
	defer streamV6FromV4In.Close()

	assertEcho := func(c net.Conn, payload string) error {
		_ = c.SetDeadline(time.Now().Add(2 * time.Second))
		defer c.SetDeadline(time.Time{})
		if _, err := c.Write([]byte(payload)); err != nil {
			return err
		}
		buf := make([]byte, len(payload))
		_, err := io.ReadFull(c, buf)
		if err != nil {
			return err
		}
		if string(buf) != payload {
			return fmt.Errorf("got %q, want %q", string(buf), payload)
		}
		return nil
	}

	if err := assertEcho(streamV4FromV6In, "ping-v4"); err != nil {
		t.Fatalf("initial echo on IPv6-in -> IPv4-out failed: %v", err)
	}
	if err := assertEcho(streamV6FromV4In, "ping-v6"); err != nil {
		t.Fatalf("initial echo on IPv4-in -> FQDN-IPv6-out failed: %v", err)
	}

	// Drop direct IPv6 connections only.
	CloseDirectIpv6Connections()

	// Stream B (real outbound IPv6 via domain) MUST be closed immediately.
	_ = streamV6FromV4In.SetReadDeadline(time.Now().Add(2 * time.Second))
	var probeBuf [16]byte
	if n, err := streamV6FromV4In.Read(probeBuf[:]); err == nil {
		t.Fatalf("expected IPv4-in -> FQDN-IPv6-out stream to close, but Read returned %d bytes with nil error", n)
	}

	// Stream A (real outbound IPv4 from [::1] inbound) MUST remain completely alive!
	if err := assertEcho(streamV4FromV6In, "still-alive-v4"); err != nil {
		t.Fatalf("IPv6-in -> IPv4-out stream was falsely killed by CloseDirectIpv6Connections: %v", err)
	}

	// Reloading via Start() must preserve directIPv6Enabled=false; only Stop() resets to true.
	SetDirectIpv6Enabled(false)
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("reload Start: %v", err)
	}
	if IsDirectIpv6Enabled() {
		t.Fatal("Start() reload must preserve directIPv6Enabled=false")
	}
	if err := Stop(); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	if !IsDirectIpv6Enabled() {
		t.Fatal("Stop() must reset directIPv6Enabled=true")
	}
}

func TestAdaptiveDirectIPv6PreservesHTTPSServiceDiscoveryOnPhysicalAndDirectDNS(t *testing.T) {
	_ = setupTempDirs(t)
	t.Cleanup(func() {
		_ = Stop()
		SetDirectIpv6Enabled(true)
	})

	dnsLn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	dnsReady := make(chan struct{})
	dnsSrv := &mDNS.Server{
		PacketConn:        dnsLn,
		NotifyStartedFunc: func() { close(dnsReady) },
		Handler: mDNS.HandlerFunc(func(w mDNS.ResponseWriter, query *mDNS.Msg) {
			resp := new(mDNS.Msg).SetReply(query)
			if len(query.Question) > 0 {
				q := query.Question[0]
				switch q.Qtype {
				case mDNS.TypeHTTPS:
					resp.AuthenticatedData = true
					resp.Answer = []mDNS.RR{
						&mDNS.HTTPS{
							SVCB: mDNS.SVCB{
								Hdr:      mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 300},
								Priority: 1,
								Target:   ".",
								Value: []mDNS.SVCBKeyValue{
									&mDNS.SVCBMandatory{Code: []mDNS.SVCBKey{mDNS.SVCB_ALPN, mDNS.SVCB_IPV6HINT}},
									&mDNS.SVCBAlpn{Alpn: []string{"h3", "h2"}},
									&mDNS.SVCBIPv4Hint{Hint: []net.IP{net.ParseIP("198.51.100.10")}},
									&mDNS.SVCBIPv6Hint{Hint: []net.IP{net.ParseIP("2001:db8::10")}},
								},
							},
						},
						&mDNS.RRSIG{
							Hdr:         mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
							TypeCovered: mDNS.TypeHTTPS,
							Algorithm:   13,
							Labels:      3,
							OrigTtl:     300,
							Expiration:  2000000000,
							Inception:   1700000000,
							KeyTag:      12345,
							SignerName:  "example.",
							Signature:   "AAAA",
						},
					}
					resp.Extra = []mDNS.RR{
						&mDNS.A{
							Hdr: mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 300},
							A:   net.ParseIP("198.51.100.10"),
						},
						&mDNS.RRSIG{
							Hdr:         mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
							TypeCovered: mDNS.TypeA,
							Algorithm:   13,
							Labels:      3,
							OrigTtl:     300,
							Expiration:  2000000000,
							Inception:   1700000000,
							KeyTag:      12345,
							SignerName:  "example.",
							Signature:   "BBBB",
						},
						&mDNS.AAAA{
							Hdr:  mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
							AAAA: net.ParseIP("2001:db8::10"),
						},
						&mDNS.RRSIG{
							Hdr:         mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
							TypeCovered: mDNS.TypeAAAA,
							Algorithm:   13,
							Labels:      3,
							OrigTtl:     300,
							Expiration:  2000000000,
							Inception:   1700000000,
							KeyTag:      12345,
							SignerName:  "example.",
							Signature:   "CCCC",
						},
					}
				case mDNS.TypeAAAA:
					resp.Answer = []mDNS.RR{&mDNS.AAAA{
						Hdr:  mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
						AAAA: net.ParseIP("2001:db8::10"),
					}}
				}
			}
			_ = w.WriteMsg(resp)
		}),
	}
	go dnsSrv.ActivateAndServe()
	<-dnsReady
	t.Cleanup(func() { _ = dnsSrv.Shutdown() })

	dnsPort := dnsLn.LocalAddr().(*net.UDPAddr).Port
	cfg := fmt.Sprintf(`{
		"log": {"level": "error"},
		"dns": {
			"servers": [
				{"type": "udp", "tag": "dns-physical", "server": "127.0.0.1", "server_port": %d},
				{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}
			],
			"rules": [
				{"domain_suffix": ["phys.example"], "server": "dns-physical"},
				{"domain_suffix": ["direct.example"], "server": "dns-direct"}
			],
			"final": "dns-direct"
		},
		"outbounds": [{"type": "direct", "tag": "direct"}],
		"route": {"final": "direct"}
	}`, dnsPort, dnsPort)

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	router := service.FromContext[adapter.DNSRouter](mainCtx)
	SetDirectIpv6Enabled(false)

	for _, domain := range []string{"app.phys.example", "app.direct.example"} {
		// HTTPS must still be returned with alpn + ipv4hint intact and ONLY ipv6hint / Extra AAAA stripped.
		q := new(mDNS.Msg)
		q.SetQuestion(mDNS.Fqdn(domain), mDNS.TypeHTTPS)
		resp, err := router.Exchange(context.Background(), q, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("HTTPS Exchange(%s): %v", domain, err)
		}
		if resp.AuthenticatedData {
			t.Fatalf("HTTPS(%s) still had AD=true after ipv6hint rewrite", domain)
		}
		if resp.Rcode != mDNS.RcodeSuccess || len(resp.Answer) != 1 {
			t.Fatalf("HTTPS(%s) = rcode %d answers %d, want NOERROR/1 (RRSIG over modified HTTPS must be stripped)", domain, resp.Rcode, len(resp.Answer))
		}
		httpsRR, ok := resp.Answer[0].(*mDNS.HTTPS)
		if !ok {
			t.Fatalf("HTTPS(%s) answer type = %T, want *dns.HTTPS", domain, resp.Answer[0])
		}
		var sawAlpn, sawV4Hint, sawV6Hint, sawMandAlpn, sawMandV6 bool
		for _, kv := range httpsRR.Value {
			switch v := kv.(type) {
			case *mDNS.SVCBAlpn:
				sawAlpn = len(v.Alpn) == 2 && v.Alpn[0] == "h3" && v.Alpn[1] == "h2"
			case *mDNS.SVCBIPv4Hint:
				sawV4Hint = len(v.Hint) == 1 && v.Hint[0].String() == "198.51.100.10"
			case *mDNS.SVCBIPv6Hint:
				sawV6Hint = true
			case *mDNS.SVCBMandatory:
				for _, code := range v.Code {
					if code == mDNS.SVCB_ALPN {
						sawMandAlpn = true
					}
					if code == mDNS.SVCB_IPV6HINT {
						sawMandV6 = true
					}
				}
			}
		}
		if !sawAlpn || !sawV4Hint || sawV6Hint || !sawMandAlpn || sawMandV6 {
			t.Fatalf("HTTPS(%s) sanitization mismatch: alpn=%v v4hint=%v v6hint=%v mandAlpn=%v mandV6=%v",
				domain, sawAlpn, sawV4Hint, sawV6Hint, sawMandAlpn, sawMandV6)
		}
		var sawExtraARRSIG bool
		for _, rr := range resp.Extra {
			if _, isAAAA := rr.(*mDNS.AAAA); isAAAA {
				t.Fatalf("HTTPS(%s) Extra still contained AAAA glue: %v", domain, rr)
			}
			if sig, isSig := rr.(*mDNS.RRSIG); isSig {
				if sig.TypeCovered == mDNS.TypeAAAA || sig.TypeCovered == mDNS.TypeHTTPS {
					t.Fatalf("HTTPS(%s) Extra still contained RRSIG over modified RRset type=%d", domain, sig.TypeCovered)
				}
				if sig.TypeCovered == mDNS.TypeA {
					sawExtraARRSIG = true
				}
			}
		}
		if !sawExtraARRSIG {
			t.Fatalf("HTTPS(%s) Extra unexpectedly dropped RRSIG over unmodified A record", domain)
		}

		// Plain AAAA on both dns-physical and dns-direct must still return empty NOERROR.
		q6 := new(mDNS.Msg)
		q6.SetQuestion(mDNS.Fqdn(domain), mDNS.TypeAAAA)
		r6, err := router.Exchange(context.Background(), q6, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("AAAA Exchange(%s): %v", domain, err)
		}
		if r6.Rcode != mDNS.RcodeSuccess || len(r6.Answer) != 0 {
			t.Fatalf("AAAA(%s) while directIPv6=false = rcode %d answers %d, want NOERROR/0", domain, r6.Rcode, len(r6.Answer))
		}
	}
}

func TestStripIPv6HintsPreservesUnmodifiedOwnerRRSIG(t *testing.T) {
	// Alias-mode HTTPS in Answer is untouched; target-mode HTTPS + AAAA in Extra have IPv6 stripped.
	msg := new(mDNS.Msg)
	msg.SetQuestion("alias.direct.example.", mDNS.TypeHTTPS)
	msg.Response = true
	msg.AuthenticatedData = true
	msg.Answer = []mDNS.RR{
		&mDNS.HTTPS{
			SVCB: mDNS.SVCB{
				Hdr:      mDNS.RR_Header{Name: "alias.direct.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 300},
				Priority: 0,
				Target:   "target.direct.example.",
			},
		},
		&mDNS.RRSIG{
			Hdr:         mDNS.RR_Header{Name: "alias.direct.example.", Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
			TypeCovered: mDNS.TypeHTTPS,
			Algorithm:   13,
			Labels:      3,
			OrigTtl:     300,
			Expiration:  2000000000,
			Inception:   1700000000,
			KeyTag:      11111,
			SignerName:  "example.",
			Signature:   "ALIASHTTPS",
		},
	}
	msg.Extra = []mDNS.RR{
		&mDNS.HTTPS{
			SVCB: mDNS.SVCB{
				Hdr:      mDNS.RR_Header{Name: "target.direct.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 300},
				Priority: 1,
				Target:   ".",
				Value: []mDNS.SVCBKeyValue{
					&mDNS.SVCBMandatory{Code: []mDNS.SVCBKey{mDNS.SVCB_ALPN, mDNS.SVCB_IPV6HINT}},
					&mDNS.SVCBAlpn{Alpn: []string{"h3", "h2"}},
					&mDNS.SVCBIPv4Hint{Hint: []net.IP{net.ParseIP("198.51.100.20")}},
					&mDNS.SVCBIPv6Hint{Hint: []net.IP{net.ParseIP("2001:db8::20")}},
				},
			},
		},
		&mDNS.RRSIG{
			// Mixed-case owner name ensures canonical case-insensitive RRset matching.
			Hdr:         mDNS.RR_Header{Name: "Target.Direct.Example.", Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
			TypeCovered: mDNS.TypeHTTPS,
			Algorithm:   13,
			Labels:      3,
			OrigTtl:     300,
			Expiration:  2000000000,
			Inception:   1700000000,
			KeyTag:      22222,
			SignerName:  "example.",
			Signature:   "TARGETHTTPS",
		},
		&mDNS.A{
			Hdr: mDNS.RR_Header{Name: "target.direct.example.", Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 300},
			A:   net.ParseIP("198.51.100.20"),
		},
		&mDNS.RRSIG{
			Hdr:         mDNS.RR_Header{Name: "target.direct.example.", Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
			TypeCovered: mDNS.TypeA,
			Algorithm:   13,
			Labels:      3,
			OrigTtl:     300,
			Expiration:  2000000000,
			Inception:   1700000000,
			KeyTag:      33333,
			SignerName:  "example.",
			Signature:   "TARGETA",
		},
		&mDNS.AAAA{
			Hdr:  mDNS.RR_Header{Name: "target.direct.example.", Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 300},
			AAAA: net.ParseIP("2001:db8::20"),
		},
		&mDNS.RRSIG{
			Hdr:         mDNS.RR_Header{Name: "target.direct.example.", Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
			TypeCovered: mDNS.TypeAAAA,
			Algorithm:   13,
			Labels:      3,
			OrigTtl:     300,
			Expiration:  2000000000,
			Inception:   1700000000,
			KeyTag:      44444,
			SignerName:  "example.",
			Signature:   "TARGETAAAA",
		},
	}

	got := stripIPv6HintsFromDNSMessage(msg)
	if got.AuthenticatedData {
		t.Fatalf("expected AD=false when target Extra RRsets were modified")
	}
	if len(got.Answer) != 2 {
		t.Fatalf("Answer count = %d, want 2 (alias HTTPS + its untouched RRSIG)", len(got.Answer))
	}
	aliasSig, ok := got.Answer[1].(*mDNS.RRSIG)
	if !ok || aliasSig.TypeCovered != mDNS.TypeHTTPS || aliasSig.KeyTag != 11111 {
		t.Fatalf("Answer[1] = %#v, want preserved alias HTTPS RRSIG (keyTag=11111)", got.Answer[1])
	}

	var sawTargetHTTPS, sawTargetA, sawTargetARRSIG bool
	for _, rr := range got.Extra {
		switch v := rr.(type) {
		case *mDNS.HTTPS:
			sawTargetHTTPS = true
			if hasIPv6HintInSVCBValues(v.Value) {
				t.Fatalf("Extra target HTTPS still contained ipv6hint: %v", v)
			}
		case *mDNS.A:
			sawTargetA = true
		case *mDNS.AAAA:
			t.Fatalf("Extra still contained AAAA: %v", v)
		case *mDNS.RRSIG:
			if v.TypeCovered == mDNS.TypeHTTPS || v.TypeCovered == mDNS.TypeAAAA {
				t.Fatalf("Extra still contained invalidated RRSIG for modified target RRset: %v", v)
			}
			if v.TypeCovered == mDNS.TypeA && v.KeyTag == 33333 {
				sawTargetARRSIG = true
			}
		}
	}
	if !sawTargetHTTPS || !sawTargetA || !sawTargetARRSIG {
		t.Fatalf("Extra missing preserved records: targetHTTPS=%v targetA=%v targetARRSIG=%v",
			sawTargetHTTPS, sawTargetA, sawTargetARRSIG)
	}

	// Unmodified response must preserve AD=true and all RRSIGs without alteration.
	clean := new(mDNS.Msg)
	clean.SetQuestion("v4only.direct.example.", mDNS.TypeHTTPS)
	clean.Response = true
	clean.AuthenticatedData = true
	clean.Answer = []mDNS.RR{
		&mDNS.HTTPS{
			SVCB: mDNS.SVCB{
				Hdr:      mDNS.RR_Header{Name: "v4only.direct.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 300},
				Priority: 1,
				Target:   ".",
				Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBIPv4Hint{Hint: []net.IP{net.ParseIP("198.51.100.30")}}},
			},
		},
		&mDNS.RRSIG{
			Hdr:         mDNS.RR_Header{Name: "v4only.direct.example.", Rrtype: mDNS.TypeRRSIG, Class: mDNS.ClassINET, Ttl: 300},
			TypeCovered: mDNS.TypeHTTPS,
			KeyTag:      55555,
		},
	}
	gotClean := stripIPv6HintsFromDNSMessage(clean)
	if !gotClean.AuthenticatedData || len(gotClean.Answer) != 2 {
		t.Fatalf("unmodified HTTPS response was altered: AD=%v answers=%d", gotClean.AuthenticatedData, len(gotClean.Answer))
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

func TestTrafficTrackerAppDeltaConservation(t *testing.T) {
	mock := &mockPowerPlatform{}
	tracker := newTrafficTracker(mock)
	meta := adapter.InboundContext{
		Network:           "tcp",
		Source:            M.SocksaddrFrom(netip.MustParseAddr("172.19.0.1"), 23456),
		OriginDestination: M.SocksaddrFrom(netip.MustParseAddr("198.18.0.6"), 443),
		Destination:       M.ParseSocksaddrHostPort("example.com", 443),
	}
	up := new(atomic.Int64)
	down := new(atomic.Int64)
	entry := tracker.buildEntry(meta, nil, nil, up, down, nil)
	up.Add(100)
	down.Add(500)

	var first []AppTrafficDelta
	if err := json.Unmarshal([]byte(tracker.DrainAppTrafficJson()), &first); err != nil {
		t.Fatalf("first drain unmarshal: %v", err)
	}
	if len(first) != 1 || first[0].App != "com.example.testapp" || first[0].ProxyUp != 100 || first[0].ProxyDown != 500 {
		t.Fatalf("unexpected first drain: %+v", first)
	}

	// Second drain with no new bytes must return empty list.
	if got := tracker.DrainAppTrafficJson(); got != "[]" {
		t.Fatalf("expected empty second drain, got %s", got)
	}

	// Additional traffic followed by connection close must be preserved on next drain.
	up.Add(50)
	down.Add(250)
	tracker.removeEntry(entry)

	var final []AppTrafficDelta
	if err := json.Unmarshal([]byte(tracker.DrainAppTrafficJson()), &final); err != nil {
		t.Fatalf("final drain unmarshal: %v", err)
	}
	if len(final) != 1 || final[0].App != "com.example.testapp" || final[0].ProxyUp != 50 || final[0].ProxyDown != 250 {
		t.Fatalf("unexpected final drain after close: %+v", final)
	}
}

func TestTrafficTrackerDomainRootAggregationAndDrain(t *testing.T) {
	if got := normalizeRootDomain("r3---sn-test.googlevideo.com."); got != "googlevideo.com" {
		t.Fatalf("normalizeRootDomain googlevideo = %q, want googlevideo.com", got)
	}
	if got := normalizeRootDomain("news.bbc.co.uk"); got != "bbc.co.uk" {
		t.Fatalf("normalizeRootDomain co.uk = %q, want bbc.co.uk", got)
	}
	if got := normalizeRootDomain("1.1.1.1"); got != "" {
		t.Fatalf("normalizeRootDomain IPv4 = %q, want empty", got)
	}
	if got := normalizeRootDomain("2606:4700::1111"); got != "" {
		t.Fatalf("normalizeRootDomain IPv6 = %q, want empty", got)
	}

	tracker := newTrafficTracker(nil)
	up1, down1 := new(atomic.Int64), new(atomic.Int64)
	up2, down2 := new(atomic.Int64), new(atomic.Int64)
	up3, down3 := new(atomic.Int64), new(atomic.Int64)

	e1 := tracker.buildEntry(adapter.InboundContext{
		Network: "tcp",
		Domain:  "r1---sn-a.googlevideo.com",
	}, nil, nil, up1, down1, nil)
	e2 := tracker.buildEntry(adapter.InboundContext{
		Network: "tcp",
		Domain:  "www.googlevideo.com",
	}, nil, nil, up2, down2, nil)
	e3 := tracker.buildEntry(adapter.InboundContext{
		Network:     "tcp",
		Destination: M.ParseSocksaddrHostPort("1.1.1.1", 443),
	}, nil, nil, up3, down3, nil)

	up1.Add(100)
	down1.Add(1000)
	up2.Add(200)
	down2.Add(500)
	up3.Add(50)
	down3.Add(50)

	// Drain app traffic first — domain pending deltas must remain intact.
	_ = tracker.DrainAppTrafficJson()

	var drained []DomainTrafficDelta
	if err := json.Unmarshal([]byte(tracker.DrainDomainTrafficJson()), &drained); err != nil {
		t.Fatalf("unmarshal domain deltas: %v", err)
	}
	if len(drained) != 1 || drained[0].Domain != "googlevideo.com" || drained[0].ProxyUp != 300 || drained[0].ProxyDown != 1500 {
		t.Fatalf("unexpected domain deltas: %+v", drained)
	}
	if got := tracker.DrainDomainTrafficJson(); got != "[]" {
		t.Fatalf("expected empty second domain drain, got %s", got)
	}

	tracker.removeEntry(e1)
	tracker.removeEntry(e2)
	tracker.removeEntry(e3)
}

func TestDefaultInterfaceDetailsSyncsInterfaceFinderForTailscale(t *testing.T) {
	tmpDir := setupTempDirs(t)
	_ = tmpDir
	SetDefaultInterfaceDetails("wlan0", 7, 1500, "10.0.2.15/24, 2001:db8::10/64, 127.0.0.1/8, ::1/128, invalid")
	defer SetDefaultInterface("", 0)

	// Use an explicit static UDP DNS server so non-Android Linux hosts (e.g. Ubuntu CI runners
	// with systemd-resolved on D-Bus) do not start DBusResolvedResolver and overwrite the
	// synthetic Android InterfaceFinder with host interfaces via ByIndex -> net.Interfaces().
	minimalCfg := `{"log":{"level":"info"},"dns":{"servers":[{"tag":"dns-stub","type":"udp","server":"127.0.0.1"}]},"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}`
	if err := Start(minimalCfg, -1, nil); err != nil {
		t.Fatalf("Start minimal config: %v", err)
	}
	defer func() { _ = Stop() }()

	instanceMu.RLock()
	nm := mainBox.Network()
	instanceMu.RUnlock()
	if nm == nil {
		t.Fatal("expected non-nil NetworkManager")
	}

	finder := nm.InterfaceFinder()
	ifaces := finder.Interfaces()
	if len(ifaces) != 1 {
		t.Fatalf("initial InterfaceFinder len = %d, want 1 (%+v)", len(ifaces), ifaces)
	}
	got := ifaces[0]
	if got.Name != "wlan0" || got.Index != 7 || got.MTU != 1500 {
		t.Fatalf("unexpected initial interface metadata: %+v", got)
	}
	if got.Flags&net.FlagUp == 0 {
		t.Fatalf("expected FlagUp set on Android interface, got flags=%v", got.Flags)
	}
	if len(got.Addresses) != 2 || got.Addresses[0].String() != "10.0.2.15/24" || got.Addresses[1].String() != "2001:db8::10/64" {
		t.Fatalf("unexpected initial interface addresses: %+v", got.Addresses)
	}

	// Non-primary CheckConfig must not hijack or clear activeInterfaceFinder.
	if err := CheckConfig(minimalCfg); err != nil {
		t.Fatalf("CheckConfig failed: %v", err)
	}

	// Callback invoking DefaultInterface() must not deadlock when SetDefaultInterfaceDetails runs.
	var callbackUpdates atomic.Int32
	el := finder.RegisterInterfaceUpdateCallback(func(updated []control.Interface) {
		_ = nm.InterfaceMonitor().DefaultInterface()
		callbackUpdates.Add(1)
	})
	defer finder.UnregisterInterfaceUpdateCallback(el)

	SetDefaultInterfaceDetails("rmnet_data0", 11, 1410, "198.51.100.42/32")
	if callbackUpdates.Load() != 1 {
		t.Fatalf("expected 1 live interface update callback, got %d", callbackUpdates.Load())
	}
	ifaces = finder.Interfaces()
	if len(ifaces) != 1 || ifaces[0].Name != "rmnet_data0" || ifaces[0].Index != 11 || ifaces[0].MTU != 1410 {
		t.Fatalf("unexpected updated interface: %+v", ifaces)
	}
	if len(ifaces[0].Addresses) != 1 || ifaces[0].Addresses[0].String() != "198.51.100.42/32" {
		t.Fatalf("unexpected updated addresses: %+v", ifaces[0].Addresses)
	}

	// Clearing interface must propagate empty list so Tailscale netmon observes offline state.
	SetDefaultInterface("", 0)
	if len(finder.Interfaces()) != 0 {
		t.Fatalf("expected empty InterfaceFinder after clear, got %+v", finder.Interfaces())
	}

	// Stopping must unregister activeInterfaceFinder cleanly.
	if err := Stop(); err != nil {
		t.Fatalf("Stop failed: %v", err)
	}
	defaultIfaceMu.RLock()
	staleFinder := activeInterfaceFinder
	defaultIfaceMu.RUnlock()
	if staleFinder != nil {
		t.Fatal("expected activeInterfaceFinder cleared after Stop")
	}
}

func TestTailscaleEndpointUnpausesControlClientWithAndroidInterfaceDetails(t *testing.T) {
	setupTempDirs(t)
	var controlHits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		controlHits.Add(1)
		http.Error(w, "stub control", http.StatusServiceUnavailable)
	}))
	defer srv.Close()

	SetDefaultInterface("", 0)
	defer SetDefaultInterface("", 0)

	cfg := fmt.Sprintf(`{
		"log":{"level":"warn"},
		"dns":{"servers":[{"tag":"dns-direct","type":"udp","server":"127.0.0.1"}]},
		"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":0}],
		"endpoints":[{"type":"tailscale","tag":"tailscale","state_directory":"ts-test","control_url":%q,"hostname":"test-phone"}],
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{"auto_detect_interface":true,"default_domain_resolver":"dns-direct","final":"direct"}
	}`, srv.URL)

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start with tailscale endpoint: %v", err)
	}
	defer func() { _ = Stop() }()

	// Even when started while no interface was synced yet, publishing Android interface details
	// live must trigger InterfaceFinder -> netMon.Poll() and immediately unpause controlclient.
	time.Sleep(150 * time.Millisecond)
	SetDefaultInterfaceDetails("wlan0", 7, 1500, "198.51.100.10/24")

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if controlHits.Load() > 0 {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("Tailscale controlclient never contacted control_url (%s) after live interface update; status=%s", srv.URL, GetTailscaleStatusJson())
}

func TestOwnedDetourScopeAcrossMobileBridge(t *testing.T) {
	raw := `{"activeProfileId":1,"activeGroupId":7,"outboundMode":"RULE",
 "profiles":[{"id":1,"groupId":7,"protocol":"VLESS","ownedPolicyOnly":true,
 "config":{"protocol":"VLESS","server":"exit.example.test","serverPort":443,"uuid":"11111111-1111-1111-1111-111111111111","detourRef":"pg:Entry"}}],
 "allPolicyGroups":[{"tag":"Entry","type":"selector","memberRefs":["direct"],"selected":"direct"}]}`
	if _, err := CompileTopologyJson(raw); err == nil || !strings.Contains(err.Error(), "Entry") {
		t.Fatalf("runtime borrowed a global policy: %v", err)
	}
	if _, err := CompileUrlTestTopologyJson(raw, 1, "probe"); err == nil || !strings.Contains(err.Error(), "Entry") {
		t.Fatalf("URLTest borrowed a global policy: %v", err)
	}
	if _, err := CompileTopologyJson(strings.Replace(raw, `"ownedPolicyOnly":true`, `"ownedPolicyOnly":false`, 1)); err != nil {
		t.Fatalf("manual detour: %v", err)
	}
}

func TestAndroidOverrideModeAndGroupWarnings(t *testing.T) {
	const base = `{"outbounds":[{"tag":"Main","type":"selector","outbounds":["node_2"]}],"route":{"final":"Main"}}`
	const cfg = `{"enabled":true,"appendRules":["MATCH,DIRECT"],"jsonMergePatch":"{\"route\":{\"final\":\"direct\"}}"}`
	for _, mode := range []string{"GLOBAL", "RULE"} {
		raw, err := ApplyConfigOverrideModeJson(base, cfg, "", "Main", mode)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ Route struct{ Final string } }
		if json.Unmarshal([]byte(raw), &got) != nil || (got.Route.Final == "Main") != (mode == "GLOBAL") {
			t.Fatal(raw)
		}
	}
	const bad = `{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Main","memberRefs":["node:99"]}]}`
	if CheckGroupInjections(base, bad) == nil || CheckGroupInjections(base, strings.ReplaceAll(bad, "node:99", "node:2")) != nil {
		t.Fatal("wrong injection diagnostics")
	}
}

func TestAndroidOverrideOnlyRuleSets(t *testing.T) {
	got := OverrideRuleSetsJson(`{"enabled":true,"prependRules":["RULE-SET,private-test,DIRECT"],"appendRules":["GEOSITE,cn,Main"]}`)
	if got != `["geosite-cn","private-test"]` {
		t.Fatal(got)
	}
}

func TestOverrideRuleSetMustBeLoadedBeforeApplyingRules(t *testing.T) {
	const cfg = `{"enabled":true,"prependRules":["RULE-SET,qa-deny,REJECT"]}`
	const missing = `{"route":{"final":"direct"}}`
	if _, err := ApplyConfigOverrideModeJson(missing, cfg, "", "Main", "RULE"); err == nil || !strings.Contains(err.Error(), "qa-deny") {
		t.Fatalf("missing dependency accepted: %v", err)
	}
	const ready = `{"route":{"final":"direct","rule_set":[{"tag":"QA-DENY"}]}}`
	got, err := ApplyConfigOverrideModeJson(ready, cfg, "", "Main", "RULE")
	if err != nil || !strings.Contains(got, `"reject"`) {
		t.Fatalf("loaded dependency: %s %v", got, err)
	}
	for _, mode := range []string{"GLOBAL", "DIRECT"} {
		if _, err := ApplyConfigOverrideModeJson(missing, cfg, "", "Main", mode); err != nil {
			t.Fatal(err)
		}
	}
	for _, raw := range []string{strings.Replace(cfg, "true", "false", 1), `{"enabled":true,"appendRules":["# comment"]}`} {
		if _, err := ApplyConfigOverrideJson(missing, raw, "", "Main"); err != nil {
			t.Fatal(err)
		}
	}
}

func TestSetOutboundDelayForGenRejectsStaleCoreInstance(t *testing.T) {
	_ = Stop()
	tmpDir := t.TempDir()
	if err := Setup(tmpDir, tmpDir, tmpDir); err != nil {
		t.Fatalf("Setup: %v", err)
	}
	cfg := `{
		"log": {"level": "error"},
		"outbounds": [
			{"type": "direct", "tag": "node_42"},
			{"type": "direct", "tag": "direct"},
			{"type": "selector", "tag": "Main", "outbounds": ["node_42", "direct"]}
		],
		"route": {"final": "Main"}
	}`
	if GetCoreInstanceGen() != 0 {
		t.Fatalf("expected gen=0 while stopped, got %d", GetCoreInstanceGen())
	}
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start #1: %v", err)
	}
	defer func() { _ = Stop() }()

	gen1 := GetCoreInstanceGen()
	if gen1 <= 0 {
		t.Fatalf("expected positive gen1, got %d", gen1)
	}
	if !SetOutboundDelayForGen(gen1, "node_42", 45) {
		t.Fatalf("expected SetOutboundDelayForGen(gen1) to succeed")
	}
	if SetOutboundDelayForGen(gen1+1, "node_42", 99) {
		t.Fatalf("expected mismatched future gen to be rejected")
	}
	var snaps1 []coreruntime.GroupSnapshot
	if err := json.Unmarshal([]byte(GetOutboundGroupsJson()), &snaps1); err != nil {
		t.Fatalf("unmarshal snaps1: %v", err)
	}
	if len(snaps1) == 0 || snaps1[0].Delays["node_42"] != 45 {
		t.Fatalf("expected node_42 delay 45 on gen1, got %+v", snaps1)
	}

	if err := Stop(); err != nil {
		t.Fatalf("Stop #1: %v", err)
	}
	if GetCoreInstanceGen() != 0 {
		t.Fatalf("expected gen=0 after Stop, got %d", GetCoreInstanceGen())
	}
	if SetOutboundDelayForGen(gen1, "node_42", 77) {
		t.Fatalf("expected SetOutboundDelayForGen to fail while stopped")
	}

	if err := Start(cfg, -1, nil); err != nil {
		t.Fatalf("Start #2: %v", err)
	}
	gen2 := GetCoreInstanceGen()
	if gen2 <= gen1 {
		t.Fatalf("expected gen2 > gen1 (%d <= %d)", gen2, gen1)
	}
	if SetOutboundDelayForGen(gen1, "node_42", 88) {
		t.Fatalf("expected stale gen1 write to be rejected on gen2")
	}
	if ms, err := TestSingleOutboundForGen(gen1, "node_42", "", 1000); err != nil || ms != -2 {
		t.Fatal("old task attached to replacement instance")
	}
	if _, err := TestOutboundGroupStreamForGenJson(gen1, "Main", "", 1, 1000, nil); err == nil {
		t.Fatal("old task started a probe on replacement group")
	}
	var snaps2 []coreruntime.GroupSnapshot
	if err := json.Unmarshal([]byte(GetOutboundGroupsJson()), &snaps2); err != nil {
		t.Fatalf("unmarshal snaps2: %v", err)
	}
	if len(snaps2) > 0 && snaps2[0].Delays["node_42"] != 0 {
		t.Fatalf("stale gen1 polluted gen2 delays: %+v", snaps2)
	}
	if !SetOutboundDelayForGen(gen2, "node_42", 52) {
		t.Fatalf("expected current gen2 write to succeed")
	}
	var snaps3 []coreruntime.GroupSnapshot
	if err := json.Unmarshal([]byte(GetOutboundGroupsJson()), &snaps3); err != nil {
		t.Fatalf("unmarshal snaps3: %v", err)
	}
	if len(snaps3) == 0 || snaps3[0].Delays["node_42"] != 52 {
		t.Fatalf("expected node_42 delay 52 on gen2, got %+v", snaps3)
	}
	// Existing live outbound whose probe fails must return (0, nil) instead of an error,
	// so Android does not mistake it for -2 (not found) and re-probe standalone.
	if ms, err := TestSingleOutboundForGen(gen2, "node_42", "http://127.0.0.1:1/generate_204", 300); err != nil || ms != 0 {
		t.Fatalf("failed live outbound probe should return (0, nil), got (%d, %v)", ms, err)
	}
	if ms, err := TestSingleOutboundForGen(gen2, "node_missing", "http://127.0.0.1:1/generate_204", 300); err != nil || ms != -2 {
		t.Fatalf("missing live outbound should return (-2, nil), got (%d, %v)", ms, err)
	}
}
