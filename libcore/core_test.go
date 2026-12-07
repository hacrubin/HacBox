package libcore

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/srs"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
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

func (m *mockPowerPlatform) ProtectFd(fd int32) bool { return true }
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

	// Verify pause/wake hooks are safe when core is idle
	DevicePause()
	DeviceWake()
	NetworkPause()
	NetworkWake()
}
