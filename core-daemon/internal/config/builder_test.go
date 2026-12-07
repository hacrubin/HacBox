package config_test

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func TestSingBox1146DesktopConfigsAndPerAppRules(t *testing.T) {
	tmpDir := t.TempDir()
	eng := engine.New(filepath.Join(tmpDir, "work"), filepath.Join(tmpDir, "tmp"))

	bundledRulesets := filepath.Join("..", "..", "..", "app", "src", "main", "assets", "rulesets")
	rsm := engine.NewRuleSetManager(tmpDir, bundledRulesets)
	if err := rsm.EnsureBundled(); err != nil {
		t.Fatalf("ensure bundled rulesets: %v", err)
	}
	rsPaths := rsm.ResolvePaths(engine.BundledRuleSetTags)
	if len(rsPaths) != len(engine.BundledRuleSetTags) {
		t.Fatalf("expected %d rulesets, got %d", len(engine.BundledRuleSetTags), len(rsPaths))
	}

	rules := store.DefaultRoutingRules()

	vlessCfg := model.DefaultProxyConfig()
	vlessCfg.Protocol = model.ProtocolVLESS
	vlessCfg.Server = "example.com"
	vlessCfg.ServerPort = 443
	vlessCfg.UUID = "11111111-2222-3333-4444-555555555555"
	vlessCfg.Flow = "xtls-rprx-vision"
	vlessCfg.RealityEnabled = true
	vlessCfg.RealityPublicKey = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	vlessCfg.RealityShortId = "01234567"
	vlessCfg.Sni = "www.microsoft.com"

	wgCfg := model.DefaultProxyConfig()
	wgCfg.Protocol = model.ProtocolWireGuard
	wgCfg.Server = "1.2.3.4"
	wgCfg.ServerPort = 51820
	wgCfg.WgPrivateKey = "gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEA="
	wgCfg.WgPeerPublicKey = "hAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEA="

	hy2Cfg := model.DefaultProxyConfig()
	hy2Cfg.Protocol = model.ProtocolHysteria2
	hy2Cfg.Server = "hy2.example.com"
	hy2Cfg.ServerPort = 8443
	hy2Cfg.Password = "secret"

	cases := []struct {
		name     string
		cfg      model.ProxyConfig
		settings func() model.AppSettings
	}{
		{
			name: "VLESS Reality + System Proxy + Rule Mode",
			cfg:  vlessCfg,
			settings: func() model.AppSettings {
				s := model.DefaultAppSettings()
				s.TunEnabled = false
				return s
			},
		},
		{
			name: "VLESS + TUN + FakeIP + Per-App Bypass",
			cfg:  vlessCfg,
			settings: func() model.AppSettings {
				s := model.DefaultAppSettings()
				s.TunEnabled = true
				s.PerAppEnabled = true
				s.PerAppBypassMode = true
				s.PerAppEntries = []model.PerAppEntry{
					{ID: "1", Name: "WeChat", ExecPath: `C:\Program Files\Tencent\WeChat\WeChat.exe`, MatchMode: model.MatchModeDirPrefix, Enabled: true},
					{ID: "2", Name: "Safari", ExecPath: `/Applications/Safari.app/Contents/MacOS/Safari`, MatchMode: model.MatchModeBundlePrefix, Enabled: true},
				}
				return s
			},
		},
		{
			name: "WireGuard Endpoint + TUN + Per-App Allowlist (Logical Invert)",
			cfg:  wgCfg,
			settings: func() model.AppSettings {
				s := model.DefaultAppSettings()
				s.TunEnabled = true
				s.PerAppEnabled = true
				s.PerAppBypassMode = false
				s.PerAppEntries = []model.PerAppEntry{
					{ID: "1", Name: "Chrome", ExecPath: `C:\Program Files\Google\Chrome\Application\chrome.exe`, MatchMode: model.MatchModeExactPath, Enabled: true},
					{ID: "2", Name: "git", Pattern: "git.exe", MatchMode: model.MatchModeProcessName, Enabled: true},
				}
				return s
			},
		},
		{
			name: "Hysteria2 + Global Mode + Empty Allowlist",
			cfg:  hy2Cfg,
			settings: func() model.AppSettings {
				s := model.DefaultAppSettings()
				s.OutboundMode = "GLOBAL"
				s.TunEnabled = true
				s.PerAppEnabled = true
				s.PerAppBypassMode = false
				s.PerAppEntries = nil
				return s
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfgJson, err := config.BuildRuntimeConfig(tc.cfg, tc.settings(), rules, rsPaths, os.Args[0])
			if err != nil {
				t.Fatalf("BuildRuntimeConfig error: %v", err)
			}
			if err := eng.CheckConfig(cfgJson); err != nil {
				t.Fatalf("sing-box CheckConfig rejected config:\n%v\nConfig:\n%s", err, cfgJson)
			}
		})
	}
}

func TestShareLinksAndClashYamlParsing(t *testing.T) {
	links := []string{
		"vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com&fp=chrome&pbk=abc123&sid=01#TestVLESS",
		"trojan://pass123@tr.example.com:443?sni=tr.example.com#TestTrojan",
		"hysteria2://mysecret@hy.example.com:8443?sni=hy.example.com&insecure=1#TestHY2",
		"ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ@ss.example.com:8388#TestSS",
	}
	parsed := parser.ParseSubscriptionContent(strings.Join(links, "\n"))
	if len(parsed) != 4 {
		t.Fatalf("expected 4 parsed links, got %d", len(parsed))
	}
	for _, p := range parsed {
		exported := parser.ExportShareLink(p.Name, p.Config)
		if exported == "" {
			t.Fatalf("empty export link for %s", p.Name)
		}
	}

	clashYaml := `
proxies:
  - name: "HK 01"
    type: vless
    server: hk.example.com
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    tls: true
    network: ws
    ws-opts:
      path: /ws
      headers:
        Host: hk.example.com
  - name: "JP 02"
    type: hysteria2
    server: jp.example.com
    port: 443
    password: secret
    sni: jp.example.com
`
	yamlNodes := parser.ParseSubscriptionContent(clashYaml)
	if len(yamlNodes) != 2 {
		t.Fatalf("expected 2 Clash YAML nodes, got %d", len(yamlNodes))
	}
}

func TestReplaceGroupProfilesRemapsChainAndPolicyRefs(t *testing.T) {
	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatalf("store.Open: %v", err)
	}
	sub, err := st.CreateGroup(model.ProxyGroup{Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://example.com/sub"})
	if err != nil {
		t.Fatalf("SaveGroup sub: %v", err)
	}
	manual, err := st.CreateGroup(model.ProxyGroup{Name: "Manual", Type: model.GroupManual})
	if err != nil {
		t.Fatalf("SaveGroup manual: %v", err)
	}
	p1Cfg := model.DefaultProxyConfig()
	p1Cfg.Protocol = model.ProtocolShadowsocks
	p1Cfg.Server = "us.example.com"
	p1Cfg.ServerPort = 8388
	p2Cfg := model.DefaultProxyConfig()
	p2Cfg.Protocol = model.ProtocolVMESS
	p2Cfg.Server = "jp.example.com"
	p2Cfg.ServerPort = 443
	added, err := st.ReplaceGroupProfiles(sub.ID, []model.ProxyProfile{
		{Name: "US-1", Protocol: model.ProtocolShadowsocks, Config: p1Cfg},
		{Name: "JP-1", Protocol: model.ProtocolVMESS, Config: p2Cfg},
	})
	if err != nil || len(added) != 2 {
		t.Fatalf("initial ReplaceGroupProfiles: %v len=%d", err, len(added))
	}
	oldUS, oldJP := added[0].ID, added[1].ID
	chainCfg := model.DefaultProxyConfig()
	chainCfg.Protocol = model.ProtocolChain
	chainCfg.ChainHops = []string{
		"node:" + strings.TrimSpace(formatInt64(oldUS)),
		"node:" + strings.TrimSpace(formatInt64(oldJP)),
	}
	chain, err := st.SaveProfile(model.ProxyProfile{
		GroupID:  manual.ID,
		Name:     "MyChain",
		Protocol: model.ProtocolChain,
		Config:   chainCfg,
	})
	if err != nil {
		t.Fatalf("SaveProfile chain: %v", err)
	}
	_, err = st.SavePolicyGroup(model.PolicyGroup{
		Tag:        "Main",
		Type:       "selector",
		Selected:   "node:" + formatInt64(oldUS),
		MemberRefs: []string{"node:" + formatInt64(oldJP)},
	})
	if err != nil {
		t.Fatalf("SavePolicyGroup: %v", err)
	}

	// Refresh subscription: US-1 unchanged, JP-1 moved server keeping name
	p2Moved := p2Cfg
	p2Moved.Server = "jp2.example.com"
	refreshed, err := st.ReplaceGroupProfiles(sub.ID, []model.ProxyProfile{
		{Name: "US-1", Protocol: model.ProtocolShadowsocks, Config: p1Cfg},
		{Name: "JP-1", Protocol: model.ProtocolVMESS, Config: p2Moved},
	})
	if err != nil || len(refreshed) != 2 {
		t.Fatalf("refresh ReplaceGroupProfiles: %v", err)
	}
	newUS, newJP := refreshed[0].ID, refreshed[1].ID
	if newUS == oldUS || newJP == oldJP {
		t.Fatalf("expected new IDs after refresh")
	}
	var gotChain *model.ProxyProfile
	for _, p := range st.Profiles() {
		if p.ID == chain.ID {
			cp := p
			gotChain = &cp
		}
	}
	if gotChain == nil || len(gotChain.Config.ChainHops) != 2 ||
		gotChain.Config.ChainHops[0] != "node:"+formatInt64(newUS) ||
		gotChain.Config.ChainHops[1] != "node:"+formatInt64(newJP) {
		t.Fatalf("chain hops not remapped: %+v (want %d -> %d)", gotChain, newUS, newJP)
	}
	pgs := st.PolicyGroups()
	if len(pgs) != 1 || pgs[0].Selected != "node:"+formatInt64(newUS) || pgs[0].MemberRefs[0] != "node:"+formatInt64(newJP) {
		t.Fatalf("policy group refs not remapped: %+v", pgs)
	}
}

func TestSplitHorizonDirectDNSAndRuleOrderValidation(t *testing.T) {
	tmpDir := t.TempDir()
	eng := engine.New(filepath.Join(tmpDir, "work"), filepath.Join(tmpDir, "tmp"))
	bundledRulesets := filepath.Join("..", "..", "..", "app", "src", "main", "assets", "rulesets")
	rsm := engine.NewRuleSetManager(tmpDir, bundledRulesets)
	if err := rsm.EnsureBundled(); err != nil {
		t.Fatalf("ensure bundled rulesets: %v", err)
	}
	rsPaths := rsm.ResolvePaths(engine.BundledRuleSetTags)

	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatalf("store.Open: %v", err)
	}
	// Newly added custom rule must be inserted at top (orderIndex 0), ahead of built-in presets.
	saved, err := st.SaveRule(model.RoutingRule{
		Name:           "Intranet Direct",
		Enabled:        true,
		DomainSuffixes: "bbs.example.org, campus.example.edu.cn",
		Outbound:       "direct",
	})
	if err != nil {
		t.Fatalf("SaveRule: %v", err)
	}
	rules := st.Rules()
	if len(rules) < 2 || rules[0].ID != saved.ID || rules[0].OrderIndex != 0 {
		t.Fatalf("expected custom rule at top (orderIndex=0), got first=%+v", rules[0])
	}

	vlessCfg := model.DefaultProxyConfig()
	vlessCfg.Protocol = model.ProtocolVLESS
	vlessCfg.Server = "example.com"
	vlessCfg.ServerPort = 443
	vlessCfg.UUID = "11111111-2222-3333-4444-555555555555"

	settings := model.DefaultAppSettings()
	settings.TunEnabled = false
	settings.OutboundMode = "RULE"

	built, err := config.BuildRuntimeConfigWithTopology(
		1,
		[]model.ProxyProfile{{ID: 1, GroupID: 1, Name: "Node", Protocol: model.ProtocolVLESS, Config: vlessCfg}},
		nil,
		settings,
		rules,
		rsPaths,
		os.Args[0],
	)
	if err != nil {
		t.Fatalf("BuildRuntimeConfigWithTopology: %v", err)
	}
	if err := eng.CheckConfig(built.ConfigJSON); err != nil {
		t.Fatalf("sing-box CheckConfig rejected split-horizon config:\n%v\nConfig:\n%s", err, built.ConfigJSON)
	}

	// Verify custom direct rule emits both pre-route resolve action and dns-local evaluate + dns-direct fallback.
	var parsed map[string]any
	if err := json.Unmarshal([]byte(built.ConfigJSON), &parsed); err != nil {
		t.Fatalf("unmarshal built config: %v", err)
	}
	if !strings.Contains(built.ConfigJSON, `"server": "dns-local"`) {
		t.Fatalf("expected dns-local split-horizon evaluation in DNS rules")
	}
	if !strings.Contains(built.ConfigJSON, `"action": "resolve"`) {
		t.Fatalf("expected pre-route resolve action for direct domain rules")
	}

	// Also verify DIRECT mode validates cleanly with sing-box.
	settings.OutboundMode = "DIRECT"
	directBuilt, err := config.BuildRuntimeConfigWithTopology(
		-1,
		nil,
		nil,
		settings,
		rules,
		rsPaths,
		os.Args[0],
	)
	if err != nil {
		t.Fatalf("BuildRuntimeConfigWithTopology DIRECT: %v", err)
	}
	if err := eng.CheckConfig(directBuilt.ConfigJSON); err != nil {
		t.Fatalf("sing-box CheckConfig rejected DIRECT config:\n%v\nConfig:\n%s", err, directBuilt.ConfigJSON)
	}
}

func formatInt64(v int64) string {
	return strconv.FormatInt(v, 10)
}
