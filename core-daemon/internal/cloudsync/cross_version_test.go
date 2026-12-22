package cloudsync

import (
	"encoding/json"
	"errors"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestCrossVersionLegacyV023DoesNotWipeV03PolicyGroupsOrOverride(t *testing.T) {
	eng := DefaultEngine()

	// Exact wire shape produced by a v0.2.3-v0.2.6 client: no engineVersion, no modules,
	// no policyGroups, no routingProfiles, no customRuleSets, no overrideJson, no dashboardStyle.
	legacyRaw := []byte(`{
	  "schemaVersion": 1,
	  "encrypted": false,
	  "updatedAtMs": 1700000000000,
	  "deviceName": "OldPhone-v0.2.4",
	  "platform": "android",
	  "groupCount": 1,
	  "profileCount": 1,
	  "ruleCount": 1,
	  "payload": {
	    "schemaVersion": 1,
	    "updatedAtMs": 1700000000000,
	    "deviceName": "OldPhone-v0.2.4",
	    "platform": "android",
	    "groups": [{"id": 1, "name": "LegacySub", "type": "SUBSCRIPTION", "subscriptionUrl": "https://sub.example/legacy"}],
	    "profiles": [{"id": 100, "groupId": 1, "name": "LegacyNode", "protocol": "VLESS", "config": {"protocol": "VLESS", "server": "legacy.example", "serverPort": 443, "uuid": "11111111-1111-1111-1111-111111111111"}}],
	    "rules": [{"id": 1, "name": "DirectCN", "enabled": true, "domainSuffixes": "cn", "outbound": "direct"}],
	    "sharedSettings": {
	      "outboundMode": "RULE",
	      "remoteDns": "https://9.9.9.9/dns-query",
	      "themeMode": "DARK",
	      "language": "ZH_CN"
	    },
	    "platformSnapshots": {
	      "android": {"perAppEnabled": true, "perAppBypassMode": true, "perAppPackages": ["com.example.chat"]}
	    }
	  }
	}`)

	local := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.PolicyGroupsEnabled = true
			s.OverrideJson = `{"log":{"level":"warn"}}`
			s.DashboardStyle = "LANDMARK"
			s.ProxyGridColumns = 4
			s.WinBridgeBundles = []string{"git"}
			return s
		}(),
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "Proxy", Type: "selector", IncludeAllNodes: true, Selected: "node:10"},
		},
		CustomRuleSets: []model.RuleSetEntry{
			{Tag: "my-custom-rs", URL: "https://example.com/rs.srs"},
		},
	}

	meta, err := eng.InspectWithLocal(legacyRaw, "", local, "windows")
	if err != nil {
		t.Fatalf("InspectWithLocal legacy v1: %v", err)
	}
	byID := map[string]RemoteModuleInfo{}
	for _, m := range meta.Modules {
		byID[m.ID] = m
	}
	if byID[ModulePolicyGroups].Present {
		t.Fatalf("legacy v1 backup without policyGroups must report policy_groups Present=false, got %+v", byID[ModulePolicyGroups])
	}
	if byID[ModuleCustomRuleSets].Present {
		t.Fatalf("legacy v1 backup without customRuleSets must report custom_rulesets Present=false, got %+v", byID[ModuleCustomRuleSets])
	}

	payload, err := DecodeEnvelope(legacyRaw, "")
	if err != nil {
		t.Fatalf("DecodeEnvelope legacy v1: %v", err)
	}
	pulled, _, err := eng.ApplyPullPayload(local, payload, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("ApplyPullPayload legacy v1: %v", err)
	}
	if len(pulled.Profiles) != 1 || pulled.Profiles[0].Name != "LegacyNode" {
		t.Fatalf("expected legacy subscription profile imported, got %+v", pulled.Profiles)
	}
	if pulled.Settings.RemoteDns != "https://9.9.9.9/dns-query" {
		t.Fatalf("expected legacy remoteDns applied, got %q", pulled.Settings.RemoteDns)
	}
	if !pulled.Settings.PolicyGroupsEnabled || len(pulled.PolicyGroups) != 1 {
		t.Fatalf("legacy v1 backup wiped v0.3 local policyGroups: enabled=%v len=%d", pulled.Settings.PolicyGroupsEnabled, len(pulled.PolicyGroups))
	}
	if pulled.Settings.OverrideJson != `{"log":{"level":"warn"}}` {
		t.Fatalf("legacy v1 backup wiped v0.3 local overrideJson: got %q", pulled.Settings.OverrideJson)
	}
	if pulled.Settings.DashboardStyle != "LANDMARK" || pulled.Settings.ProxyGridColumns != 4 {
		t.Fatalf("legacy v1 backup clobbered desktop-only appearance fields: style=%q cols=%d", pulled.Settings.DashboardStyle, pulled.Settings.ProxyGridColumns)
	}
	if len(pulled.CustomRuleSets) != 1 || pulled.CustomRuleSets[0].Tag != "my-custom-rs" {
		t.Fatalf("legacy v1 backup wiped v0.3 local customRuleSets: %+v", pulled.CustomRuleSets)
	}
	if len(pulled.Settings.WinBridgeBundles) != 1 || pulled.Settings.WinBridgeBundles[0] != "git" {
		t.Fatalf("legacy v1 android backup clobbered windows WinBridgeBundles: %+v", pulled.Settings.WinBridgeBundles)
	}
}

func TestCrossPlatformEncryptedMultiOSPerAppCompatibility(t *testing.T) {
	eng := DefaultEngine()
	pass := "strong-sync-pass-2026"

	// 1. Windows pushes first with WinBridge entries.
	winState := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.WinBridgeBundles = []string{"git", "chrome"}
			s.PerAppEnabled = true
			return s
		}(),
	}
	p1, _, err := eng.ComposePushPayload(winState, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("windows push: %v", err)
	}

	// 2. Linux pushes second, preserving Windows per_app slice.
	linuxState := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.WinBridgeBundles = []string{"curl"}
			return s
		}(),
	}
	p2, _, err := eng.ComposePushPayload(linuxState, &p1, []string{ModulePerApp}, "linux")
	if err != nil {
		t.Fatalf("linux push: %v", err)
	}

	// 3. Android v2 pushes LAST (so outer ModuleEnvelope.Platform == "android").
	androidState := SyncState{Settings: model.DefaultAppSettings()}
	p3, _, err := eng.ComposePushPayload(androidState, &p2, []string{ModulePerApp}, "android")
	if err != nil {
		t.Fatalf("android push: %v", err)
	}

	rawEnc, err := EncodeEnvelope(p3, pass)
	if err != nil {
		t.Fatalf("EncodeEnvelope: %v", err)
	}

	// 4. Encrypted preview WITHOUT passphrase on Windows must STILL recognize Windows slice!
	encMetaWin, err := eng.InspectWithLocal(rawEnc, "", winState, "windows")
	if err != nil {
		t.Fatalf("InspectWithLocal encrypted no pass: %v", err)
	}
	var perAppEnc RemoteModuleInfo
	for _, m := range encMetaWin.Modules {
		if m.ID == ModulePerApp {
			perAppEnc = m
		}
	}
	if !perAppEnc.Present || !perAppEnc.Compatible || perAppEnc.Platform != "windows" {
		t.Fatalf("encrypted multi-OS preview must report windows compatible, got %+v", perAppEnc)
	}
	// macOS (darwin) was never pushed -> must report Compatible=false!
	encMetaMac, err := eng.InspectWithLocal(rawEnc, "", winState, "darwin")
	if err != nil {
		t.Fatalf("InspectWithLocal encrypted darwin: %v", err)
	}
	for _, m := range encMetaMac.Modules {
		if m.ID == ModulePerApp && m.Compatible {
			t.Fatalf("darwin was never pushed, expected Compatible=false, got %+v", m)
		}
	}

	// 5. Decrypted preview on Windows must report Platform="windows" and Changed=false (identical to winState).
	decMetaWin, err := eng.InspectWithLocal(rawEnc, pass, winState, "windows")
	if err != nil {
		t.Fatalf("InspectWithLocal decrypted windows: %v", err)
	}
	for _, m := range decMetaWin.Modules {
		if m.ID == ModulePerApp {
			if !m.Compatible || m.Platform != "windows" || m.Changed {
				t.Fatalf("expected decrypted windows per_app Compatible=true Platform=windows Changed=false, got %+v", m)
			}
		}
	}
}

func TestV2ToAndroidV1BackToV2BidirectionalRoundTrip(t *testing.T) {
	eng := DefaultEngine()

	// 1. Desktop v0.3 pushes full v2 snapshot (with policy groups, routing profiles, custom rulesets, windows per-app).
	desktopV03 := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.PolicyGroupsEnabled = true
			s.ActiveRoutingProfileID = "work"
			s.WinBridgeBundles = []string{"code"}
			s.OverrideJson = `{"experimental":{"clash_api":{}}}`
			return s
		}(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Airport", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{{ID: 11, GroupID: 1, Name: "JP-01", Protocol: model.ProtocolVLESS}},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "WinProcess", Enabled: true, ProcessNames: "git.exe", Outbound: "proxy", ProfileID: "work"},
			{ID: 2, Name: "DomainRule", Enabled: true, DomainSuffixes: "example.com", Outbound: "pg:AI", ProfileID: "work"},
		},
		RoutingProfiles: []model.RoutingProfile{
			{ID: "default", Name: "Default", DefaultOutbound: "proxy", OrderIndex: 0},
			{ID: "work", Name: "Work", DefaultOutbound: "direct", OrderIndex: 1},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "AI", Type: "selector", MemberRefs: []string{"node:11"}, Selected: "node:11"},
		},
		CustomRuleSets: []model.RuleSetEntry{
			{Tag: "custom-ai", URL: "https://example.com/ai.srs"},
		},
	}
	pushedV2, _, err := eng.ComposePushPayload(desktopV03, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("desktop v2 push: %v", err)
	}
	rawV2, err := EncodeEnvelope(pushedV2, "sync-pass")
	if err != nil {
		t.Fatalf("encode v2: %v", err)
	}

	// 2. Simulate Android v0.2.9 decoding v2 envelope (drops v2-only `modules` & `customRuleSets`,
	//    preserves `platformSnapshots["windows"]` and desktop-only process rules, adds android snapshot & a new rule,
	//    then pushes back a v1 envelope).
	decByAndroid, err := DecodeEnvelope(rawV2, "sync-pass")
	if err != nil {
		t.Fatalf("android decode v2: %v", err)
	}
	androidV1 := SyncPayload{
		SchemaVersion:   SchemaVersion,
		EngineVersion:   0, // Android v0.2.9 emits v1 only
		UpdatedAtMs:     decByAndroid.UpdatedAtMs + 5000,
		DeviceName:      "Android-v0.2.9",
		Platform:        "android",
		Groups:          decByAndroid.Groups,
		Profiles:        append(decByAndroid.Profiles, model.ProxyProfile{ID: 12, GroupID: 1, Name: "SG-02", Protocol: model.ProtocolTrojan}),
		Rules:           append(decByAndroid.Rules, model.RoutingRule{ID: 3, Name: "AndroidApp", Enabled: true, Packages: "com.example.app", Outbound: "direct", ProfileID: "work"}),
		RoutingProfiles: decByAndroid.RoutingProfiles,
		PolicyGroups:    decByAndroid.PolicyGroups,
		SharedSettings:  decByAndroid.SharedSettings,
		PlatformSnapshots: map[string]json.RawMessage{
			"windows": decByAndroid.PlatformSnapshots["windows"],
			"android": json.RawMessage(`{"perAppEnabled":true,"perAppBypassMode":true,"perAppPackages":["com.example.bank"]}`),
		},
	}
	rawAndroidV1, err := EncodeEnvelope(androidV1, "sync-pass")
	if err != nil {
		t.Fatalf("encode android v1: %v", err)
	}

	// 3. Desktop v0.3 pulls Android v0.2.9's v1 backup: must receive SG-02 & AndroidApp rule while keeping
	//    Windows WinBridgeBundles, WinProcess rule, PolicyGroups, ActiveRoutingProfileID, AND local CustomRuleSets!
	decBack, err := DecodeEnvelope(rawAndroidV1, "sync-pass")
	if err != nil {
		t.Fatalf("desktop decode android v1: %v", err)
	}
	pulled, _, err := eng.ApplyPullPayload(desktopV03, decBack, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("desktop pull android v1: %v", err)
	}
	if len(pulled.Profiles) != 2 || pulled.Profiles[1].Name != "SG-02" {
		t.Fatalf("expected new Android profile SG-02 pulled, got %+v", pulled.Profiles)
	}
	if len(pulled.Rules) != 3 {
		t.Fatalf("expected all 3 rules preserved (WinProcess + DomainRule + AndroidApp), got %d", len(pulled.Rules))
	}
	if len(pulled.PolicyGroups) != 1 || !pulled.Settings.PolicyGroupsEnabled {
		t.Fatalf("expected policyGroups preserved from Android v1 roundtrip")
	}
	if len(pulled.Settings.WinBridgeBundles) != 1 || pulled.Settings.WinBridgeBundles[0] != "code" {
		t.Fatalf("expected Windows WinBridgeBundles preserved across Android push, got %+v", pulled.Settings.WinBridgeBundles)
	}
	if len(pulled.CustomRuleSets) != 1 || pulled.CustomRuleSets[0].Tag != "custom-ai" {
		t.Fatalf("expected desktop local customRuleSets NOT wiped by Android v1 push, got %+v", pulled.CustomRuleSets)
	}

	// 4. Verify explicit v2 clearing of OverrideJson still works (unlike legacy v1 preservation).
	clearLocal := desktopV03
	clearLocal.Settings.OverrideJson = ""
	clearedV2, _, err := eng.ComposePushPayload(clearLocal, &pushedV2, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("compose v2 clear override: %v", err)
	}
	afterClear, _, err := eng.ApplyPullPayload(desktopV03, &clearedV2, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("apply v2 clear override: %v", err)
	}
	if afterClear.Settings.OverrideJson != "" {
		t.Fatalf("explicit v2 empty overrideJson must clear local overrideJson, got %q", afterClear.Settings.OverrideJson)
	}

	// 5. Verify corrupted / wrong-passphrase / schema-0 documents fail closed.
	if _, err := DecodeEnvelope(rawAndroidV1, "wrong-pass"); !errors.Is(err, ErrDecryptFailed) {
		t.Fatalf("expected ErrDecryptFailed on wrong pass, got %v", err)
	}
	if _, err := DecodeEnvelope([]byte(`{"schemaVersion":0,"encrypted":false}`), ""); err == nil {
		t.Fatal("expected schemaVersion=0 to fail")
	}
	if _, err := DecodeEnvelope([]byte(`not-json`), ""); err == nil {
		t.Fatal("expected malformed JSON to fail")
	}
}
