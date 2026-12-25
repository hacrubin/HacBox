package topology

import (
	"strings"
	"testing"
)

func TestScopedFilterFlagsAndLateMatch(t *testing.T) {
	for pattern, name := range map[string]string{
		"(?i:hk(?!-X))": "HK",
		"HK(?!X)":       strings.Repeat("HKX", 32) + "HK",
	} {
		re, err := CompileFilterRegex(pattern)
		if err != nil || !re.MatchString(name) {
			t.Fatalf("%s: %v", pattern, err)
		}
	}
}

func TestCompileFilterRegexLookaheads(t *testing.T) {
	cases := []struct {
		name    string
		pattern string
		match   []string
		noMatch []string
	}{
		{
			name:    "StandardRE2",
			pattern: `(?i)香港|HK`,
			match:   []string{"香港 01", "hk-iplc"},
			noMatch: []string{"日本 01", "美国 BGP"},
		},
		{
			name:    "NegativeRegionExclusion",
			pattern: `(?i)^(?!.*(香港|台湾|日本|新加坡|美国|HK|TW|JP|SG|US)).*$`,
			match:   []string{"德国 法兰克福 01", "英国 伦敦 BGP", "法国 巴黎"},
			noMatch: []string{"香港 01", "HK IPLC 02", "日本 东京", "us-west-1"},
		},
		{
			name:    "PositiveAndNegativeLookaheads",
			pattern: `(?i)^(?=.*(香港|HK))(?=.*(IPLC|IEPL))(?!.*(2x|高倍)).*$`,
			match:   []string{"香港 IPLC 01", "IEPL HK 专线 02"},
			noMatch: []string{"香港 BGP 01", "香港 IPLC 2x", "日本 IPLC 01", "HK IEPL 高倍"},
		},
		{
			name:    "UnanchoredExclusionPlusKeyword",
			pattern: `(?i)(?!.*(到期|剩余|官网))(香港|HK)`,
			match:   []string{"香港 01", "HK-02"},
			noMatch: []string{"香港 剩余流量", "到期提醒 HK", "美国 01"},
		},
		{
			name:    "SubconverterNegativeDotScan",
			pattern: `(?i)^(?:(?!香港|日本|HK|JP).)*$`,
			match:   []string{"新加坡 01", "德国 BGP"},
			noMatch: []string{"香港 01", "专线 日本 02", "hk-01"},
		},
		{
			name:    "TrailingLookaheadAfterPrefix",
			pattern: `(香港|HK)(?!.*(高倍|测试))`,
			match:   []string{"香港 01", "HK IPLC", "测试 香港"},
			noMatch: []string{"香港 高倍 01", "HK 测试节点", "美国 01"},
		},
		{
			name:    "TopLevelAlternationWithLookahead",
			pattern: `(?i)^(?=.*香港)(?!.*高倍).*$|^新加坡.*$`,
			match:   []string{"香港 01", "新加坡 高倍"},
			noMatch: []string{"香港 高倍", "日本 01"},
		},
		{
			name:    "UnparenthesizedUTF8AfterLookahead",
			pattern: `^(?!.*高倍)香港`,
			match:   []string{"香港 IPLC", "香港 01"},
			noMatch: []string{"香港 高倍", "日本 IPLC", "专线 香港"},
		},
		{
			name:    "UTF8PrefixAndClassWithTrailingLookahead",
			pattern: `(?i)香港[0-9]+(?!.*高倍)`,
			match:   []string{"香港01 IPLC", "专线 香港99"},
			noMatch: []string{"香港01 高倍", "日本01"},
		},
		{
			name:    "UTF8UnparenthesizedRemainderWithWildcard",
			pattern: `^(?!.*测试).*香港.*$`,
			match:   []string{"专线 香港 01", "香港 BGP"},
			noMatch: []string{"香港 测试 01", "测试 香港", "美国 01"},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			re, err := CompileFilterRegex(tc.pattern)
			if err != nil {
				t.Fatalf("CompileFilterRegex(%q) failed: %v", tc.pattern, err)
			}
			for _, s := range tc.match {
				if !re.MatchString(s) {
					t.Errorf("pattern %q expected match for %q", tc.pattern, s)
				}
			}
			for _, s := range tc.noMatch {
				if re.MatchString(s) {
					t.Errorf("pattern %q expected NO match for %q", tc.pattern, s)
				}
			}
		})
	}

	for _, bad := range []string{`[unclosed`, `(?i)^(?!.*[unclosed).*$`, `(?<=behind)foo`} {
		if _, err := CompileFilterRegex(bad); err == nil {
			t.Errorf("expected invalid regex %q to fail", bad)
		}
	}
}

func TestHysteria2ObfsNormalizationAndCompat(t *testing.T) {
	if got := NormalizeHysteria2Obfs("none"); got != "" {
		t.Fatalf("expected none -> empty, got %q", got)
	}
	if got := NormalizeHysteria2Obfs(" NONE "); got != "" {
		t.Fatalf("expected NONE -> empty, got %q", got)
	}
	if got := NormalizeHysteria2Obfs("Salamander"); got != "salamander" {
		t.Fatalf("expected Salamander -> salamander, got %q", got)
	}

	noneCfg := ProxyConfig{Protocol: "HYSTERIA2", Server: "198.51.100.1", ServerPort: 443, Password: "pw", ObfsType: "none"}
	if err := CompatibilityError(noneCfg); err != nil {
		t.Fatalf("obfs=none must be compatible, got: %v", err)
	}
	obNone := BuildProxyOutbound(noneCfg, "HYSTERIA2", "hy2-none", "", "", "")
	if _, hasObfs := obNone["obfs"]; hasObfs {
		t.Fatalf("obfs=none must omit sing-box obfs block, got: %+v", obNone["obfs"])
	}

	mixedCfg := ProxyConfig{Protocol: "HYSTERIA2", Server: "198.51.100.1", ServerPort: 443, Password: "pw", ObfsType: "Salamander", ObfsPassword: "sec"}
	if err := CompatibilityError(mixedCfg); err != nil {
		t.Fatalf("obfs=Salamander with password must be compatible, got: %v", err)
	}
	obMixed := BuildProxyOutbound(mixedCfg, "HYSTERIA2", "hy2-sal", "", "", "")
	obfsMap, _ := obMixed["obfs"].(map[string]any)
	if obfsMap["type"] != "salamander" {
		t.Fatalf("expected lowercased obfs type salamander, got %+v", obMixed["obfs"])
	}

	missingPw := ProxyConfig{Protocol: "HYSTERIA2", Server: "198.51.100.1", ServerPort: 443, Password: "pw", ObfsType: "Salamander"}
	if err := CompatibilityError(missingPw); err == nil {
		t.Fatalf("expected salamander without password to remain incompatible")
	}
}

func TestDynamicPolicyGroupSkipsUnselectedBrokenChainCandidate(t *testing.T) {
	req := CompileRequest{
		PolicyGroupsEnabled: true,
		ActiveProfileID:     1,
		ActiveGroupID:       10,
		Profiles: []ProfileInput{
			{
				ID:      1,
				GroupID: 10,
				Name:    "Healthy-HK",
				Config:  ProxyConfig{Protocol: "SOCKS", Server: "198.51.100.1", ServerPort: 1080},
			},
			{
				ID:      2,
				GroupID: 10,
				Name:    "Stale-Chain",
				Config:  ProxyConfig{Protocol: "CHAIN", ChainHops: []string{"node:999", "node:1"}},
			},
		},
		PolicyGroups: []PolicyGroupInput{
			{
				Tag:             "Auto",
				Type:            GroupTypeSelector,
				IncludeAllNodes: true,
				SourceGroupIds:  []int64{-1},
				Selected:        "node:1",
			},
		},
	}

	res, err := Compile(req)
	if err != nil {
		t.Fatalf("expected unselected broken chain in dynamic group to be skipped, got: %v", err)
	}
	var autoMembers []string
	for _, ob := range res.Outbounds {
		if ob["tag"] == "Auto" {
			if raw, ok := ob["outbounds"].([]string); ok {
				autoMembers = raw
			}
		}
	}
	if len(autoMembers) != 1 || autoMembers[0] != "node_1" {
		t.Fatalf("expected only healthy node_1 in Auto, got %v", autoMembers)
	}
	foundWarn := false
	for _, w := range res.Warnings {
		if strings.Contains(w, "Stale-Chain") {
			foundWarn = true
		}
	}
	if !foundWarn {
		t.Fatalf("expected warning mentioning skipped Stale-Chain, got %v", res.Warnings)
	}

	// Explicitly selecting the broken chain MUST still fail fast.
	req.PolicyGroups[0].Selected = "node:2"
	if _, err := Compile(req); err == nil {
		t.Fatalf("expected explicitly selected broken chain to still fail compilation")
	}
}
