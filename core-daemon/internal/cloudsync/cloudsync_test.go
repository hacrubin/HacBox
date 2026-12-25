package cloudsync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-shared/topology"
	M "github.com/sagernet/sing/common/metadata"
)

func TestEnvelopeEncryptDecryptAndCrossPlatformMerge(t *testing.T) {
	local := model.DefaultAppSettings()
	local.MixedPort = 7890
	local.WinBridgeBundles = []string{"antigravity", "git"}
	local.SyncProvider = ProviderWebDAV
	local.WebdavPassword = "keep-local-webdav-secret"

	androidSnap := json.RawMessage(`{"perAppEnabled":true,"perAppBypassMode":true,"perAppPackages":["com.tencent.mm"]}`)
	payload := BuildPayload(
		local,
		[]model.ProxyGroup{{ID: 1, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a", ExpireMs: 999}},
		[]model.ProxyProfile{{ID: 10, GroupID: 1, Name: "US Hy2", Protocol: model.ProtocolHysteria2, Config: model.ProxyConfig{Protocol: model.ProtocolHysteria2, Server: "us.example.com", ServerPort: 443}}},
		[]model.RoutingRule{{ID: 1, Name: "Android Rule", Enabled: true, Packages: "com.android.chrome", Outbound: "direct"}},
		map[string]json.RawMessage{"android": androidSnap},
	)

	// Verify encrypted round-trip
	rawEnc, err := EncodeEnvelope(payload, "my-secret-passphrase")
	if err != nil {
		t.Fatalf("EncodeEnvelope encrypted: %v", err)
	}
	if strings.Contains(string(rawEnc), "us.example.com") {
		t.Fatalf("encrypted envelope leaked server host in plaintext")
	}
	meta, err := ParseRemoteMeta(rawEnc)
	if err != nil || !meta.Encrypted || meta.ProfileCount != 1 {
		t.Fatalf("ParseRemoteMeta unexpected: %+v err=%v", meta, err)
	}
	if _, err := DecodeEnvelope(rawEnc, ""); !errors.Is(err, ErrPasswordNeeded) {
		t.Fatalf("expected ErrPasswordNeeded, got %v", err)
	}
	if _, err := DecodeEnvelope(rawEnc, "wrong-password"); !errors.Is(err, ErrDecryptFailed) {
		t.Fatalf("expected ErrDecryptFailed, got %v", err)
	}
	dec, err := DecodeEnvelope(rawEnc, "my-secret-passphrase")
	if err != nil {
		t.Fatalf("DecodeEnvelope valid passphrase: %v", err)
	}
	if len(dec.Profiles) != 1 || dec.Profiles[0].Name != "US Hy2" {
		t.Fatalf("decoded profiles mismatch: %+v", dec.Profiles)
	}
	if dec.Groups[0].ExpireMs != -1 || dec.Profiles[0].LatencyMs != -1 {
		t.Fatal("legacy export included local measurements")
	}
	if string(dec.PlatformSnapshots["android"]) != string(androidSnap) {
		t.Fatalf("android platform snapshot was not preserved")
	}

	// Apply on a different machine and verify local port + credentials stay intact
	otherMachine := model.DefaultAppSettings()
	otherMachine.MixedPort = 2080
	otherMachine.SyncProvider = ProviderWebDAV
	otherMachine.WebdavPassword = "local-webdav-secret"
	dec.SharedSettings.OutboundMode = "GLOBAL"
	dec.SharedSettings.RemoteDns = "https://8.8.8.8/dns-query"
	merged := MergePayloadIntoSettings(otherMachine, dec)
	if merged.MixedPort != 2080 {
		t.Fatalf("expected local MixedPort 2080 preserved, got %d", merged.MixedPort)
	}
	if merged.WebdavPassword != "local-webdav-secret" {
		t.Fatalf("expected local sync credentials preserved")
	}
	if merged.OutboundMode != otherMachine.OutboundMode || merged.RemoteDns != "https://8.8.8.8/dns-query" {
		t.Fatalf("expected shared settings applied: %+v", merged)
	}
	if runtime.GOOS == "windows" && len(merged.WinBridgeBundles) != 2 {
		t.Fatalf("expected windows platform snapshot restored, got %+v", merged.WinBridgeBundles)
	}
}

func TestWebDAVRoundTrip(t *testing.T) {
	var mu sync.Mutex
	files := map[string][]byte{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, pass, ok := r.BasicAuth()
		if !ok || user != "alice" || pass != "secret" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		mu.Lock()
		defer mu.Unlock()
		switch r.Method {
		case "PROPFIND":
			w.WriteHeader(207)
		case "MKCOL":
			w.WriteHeader(http.StatusCreated)
		case http.MethodPut:
			b, _ := io.ReadAll(r.Body)
			files[r.URL.Path] = b
			w.WriteHeader(http.StatusCreated)
		case http.MethodGet:
			b, ok := files[r.URL.Path]
			if !ok {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(b)
		default:
			w.WriteHeader(http.StatusMethodNotAllowed)
		}
	}))
	defer srv.Close()

	cfg := WebDAVConfig{
		BaseURL:  srv.URL + "/dav/HacBox",
		Username: "alice",
		Password: "secret",
		FileName: DefaultFileName,
	}
	client := srv.Client()
	ctx := context.Background()

	if err := WebDAVTest(ctx, client, cfg); err != nil {
		t.Fatalf("WebDAVTest failed: %v", err)
	}
	if _, err := WebDAVDownload(ctx, client, cfg); !errors.Is(err, ErrRemoteNotFound) {
		t.Fatalf("expected ErrRemoteNotFound before upload, got %v", err)
	}
	payload := []byte(`{"schemaVersion":1,"encrypted":false}`)
	if err := WebDAVUpload(ctx, client, cfg, payload); err != nil {
		t.Fatalf("WebDAVUpload failed: %v", err)
	}
	got, err := WebDAVDownload(ctx, client, cfg)
	if err != nil {
		t.Fatalf("WebDAVDownload failed: %v", err)
	}
	if string(got) != string(payload) {
		t.Fatalf("WebDAVDownload = %q, want %q", string(got), string(payload))
	}
}

func TestMergeSettingsClearsExplicitEmptyPerAppListsAndProjectsMode(t *testing.T) {
	local := model.DefaultAppSettings()
	local.PerAppEnabled = true
	local.PerAppBypassMode = true
	local.PerAppEntries = []model.PerAppEntry{{ID: "a", Name: "A", Pattern: "a.exe"}}
	local.PerAppBypassEntries = []model.PerAppEntry{{ID: "a", Name: "A", Pattern: "a.exe"}}
	local.PerAppProxyEntries = []model.PerAppEntry{{ID: "b", Name: "B", Pattern: "b.exe"}}
	local.TunAppBundles = []string{"browser"}
	local.TunBypassBundles = []string{"browser"}
	local.TunProxyBundles = []string{"dev_tools"}

	// Remote explicitly switches to proxy-only mode with BOTH lists cleared to empty.
	remoteSettings := model.DefaultAppSettings()
	remoteSettings.PerAppEnabled = true
	remoteSettings.PerAppBypassMode = false
	remoteSettings.PerAppEntries = nil
	remoteSettings.PerAppBypassEntries = nil
	remoteSettings.PerAppProxyEntries = nil
	remoteSettings.TunAppBundles = nil
	remoteSettings.TunBypassBundles = nil
	remoteSettings.TunProxyBundles = nil

	payload := BuildPayload(remoteSettings, nil, nil, nil, nil)
	merged := MergePayloadIntoSettings(local, &payload)

	if merged.PerAppBypassMode {
		t.Fatalf("expected PerAppBypassMode=false after merge")
	}
	if len(merged.PerAppEntries) != 0 || len(merged.PerAppBypassEntries) != 0 || len(merged.PerAppProxyEntries) != 0 {
		t.Fatalf("expected all per-app entry lists cleared, got active=%v bypass=%v proxy=%v",
			merged.PerAppEntries, merged.PerAppBypassEntries, merged.PerAppProxyEntries)
	}
	if len(merged.TunAppBundles) != 0 || len(merged.TunBypassBundles) != 0 || len(merged.TunProxyBundles) != 0 {
		t.Fatalf("expected all tun bundle lists cleared, got active=%v bypass=%v proxy=%v",
			merged.TunAppBundles, merged.TunBypassBundles, merged.TunProxyBundles)
	}
}

func TestLegacyNullSnapshotProjectsTargetModeList(t *testing.T) {
	bypassList := []model.PerAppEntry{{ID: "b", Name: "bypass-app", Enabled: true, Pattern: "bypass.exe"}}
	proxyList := []model.PerAppEntry{{ID: "p", Name: "proxy-app", Enabled: true, Pattern: "proxy.exe"}}
	local := model.DefaultAppSettings()
	local.PerAppEnabled = true
	local.PerAppBypassMode = true
	local.PerAppDualInit = true
	local.PerAppEntries = bypassList
	local.PerAppBypassEntries = bypassList
	local.PerAppProxyEntries = proxyList
	local.TunAppBundles = []string{"bypass-bundle"}
	local.TunBypassBundles = []string{"bypass-bundle"}
	local.TunProxyBundles = []string{"proxy-bundle"}

	payload := BuildPayload(local, nil, nil, nil, nil)
	payload.PlatformSnapshots[runtime.GOOS] = json.RawMessage(`{"perAppEnabled":true,"perAppBypassMode":false,"perAppEntries":null,"tunAppBundles":null}`)
	merged := MergePayloadIntoSettings(local, &payload)
	if merged.PerAppBypassMode {
		t.Fatal("expected PerAppBypassMode=false")
	}
	if len(merged.PerAppEntries) != 1 || merged.PerAppEntries[0].Name != "proxy-app" {
		t.Fatalf("expected proxy-app projected, got %+v", merged.PerAppEntries)
	}
	if len(merged.TunAppBundles) != 1 || merged.TunAppBundles[0] != "proxy-bundle" {
		t.Fatalf("expected proxy-bundle projected, got %+v", merged.TunAppBundles)
	}
}

func TestWebDAVJianguoyun409AndRecursiveMKCOL(t *testing.T) {
	var mu sync.Mutex
	dirs := map[string]bool{"/dav": true}
	files := map[string][]byte{}

	parentOf := func(p string) string {
		trimmed := strings.TrimRight(p, "/")
		idx := strings.LastIndex(trimmed, "/")
		if idx <= 0 {
			return "/"
		}
		return trimmed[:idx]
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, pass, ok := r.BasicAuth()
		if !ok || user != "alice@example.com" || pass != "app-pass" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		mu.Lock()
		defer mu.Unlock()
		clean := strings.TrimRight(r.URL.Path, "/")
		if clean == "" {
			clean = "/"
		}
		switch r.Method {
		case "PROPFIND":
			if strings.HasSuffix(r.URL.Path, ".json/") {
				// Strict WebDAV servers reject trailing slashes on non-collection file URLs.
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			if dirs[clean] {
				w.WriteHeader(207)
				return
			}
			if _, exists := files[clean]; exists {
				w.WriteHeader(207)
				return
			}
			// Jianguoyun returns 409 Conflict when an intermediate directory does not exist.
			if !dirs[parentOf(clean)] {
				w.WriteHeader(http.StatusConflict)
				return
			}
			w.WriteHeader(http.StatusNotFound)
		case "MKCOL":
			if clean == "/dav" {
				// Jianguoyun forbids MKCOL on read-only /dav root.
				w.WriteHeader(http.StatusForbidden)
				return
			}
			if dirs[clean] {
				w.WriteHeader(http.StatusMethodNotAllowed)
				return
			}
			if !dirs[parentOf(clean)] {
				w.WriteHeader(http.StatusConflict)
				return
			}
			dirs[clean] = true
			w.WriteHeader(http.StatusCreated)
		case http.MethodPut:
			if !dirs[parentOf(clean)] {
				w.WriteHeader(http.StatusConflict)
				return
			}
			b, _ := io.ReadAll(r.Body)
			files[clean] = b
			w.WriteHeader(http.StatusCreated)
		case http.MethodGet:
			if !dirs[parentOf(clean)] {
				// Exact Jianguoyun Issue #9 behavior: GET inside non-existent subfolder returns HTTP 409!
				w.WriteHeader(http.StatusConflict)
				return
			}
			b, exists := files[clean]
			if !exists {
				// Jianguoyun can also return 409 when folder exists but target file has not been uploaded yet.
				w.WriteHeader(http.StatusConflict)
				return
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(b)
		default:
			w.WriteHeader(http.StatusMethodNotAllowed)
		}
	}))
	defer srv.Close()

	cfg := WebDAVConfig{
		BaseURL:  srv.URL + "/dav/Apps/HacBox",
		Username: "alice@example.com",
		Password: "app-pass",
		FileName: DefaultFileName,
	}
	client := srv.Client()
	ctx := context.Background()

	// 1. Download before nested dir exists must classify HTTP 409 as ErrRemoteNotFound (NOT an error!).
	if _, err := WebDAVDownload(ctx, client, cfg); !errors.Is(err, ErrRemoteNotFound) {
		t.Fatalf("expected ErrRemoteNotFound on Jianguoyun 409 missing folder, got %v", err)
	}
	// 2. Test connection must recursively create /dav/Apps and /dav/Apps/HacBox without failing on /dav 403.
	if err := WebDAVTest(ctx, client, cfg); err != nil {
		t.Fatalf("WebDAVTest failed on nested Jianguoyun folder: %v", err)
	}
	// 2b. Download after folder exists (before first push) with GET=409 must probe file WITHOUT trailing slash.
	if _, err := WebDAVDownload(ctx, client, cfg); !errors.Is(err, ErrRemoteNotFound) {
		t.Fatalf("expected ErrRemoteNotFound on Jianguoyun 409 missing file inside existing folder, got %v", err)
	}
	// 3. Upload + Download roundtrip works cleanly.
	doc := []byte(`{"schemaVersion":1,"engineVersion":2,"encrypted":false}`)
	if err := WebDAVUpload(ctx, client, cfg, doc); err != nil {
		t.Fatalf("WebDAVUpload failed: %v", err)
	}
	got, err := WebDAVDownload(ctx, client, cfg)
	if err != nil || string(got) != string(doc) {
		t.Fatalf("WebDAVDownload = %q err=%v", string(got), err)
	}
}

func TestModularSyncEngineSelectivePushPullCrossVersionAndPlatformIsolation(t *testing.T) {
	eng := DefaultEngine()

	// 1. Remote starts with an Android v2 snapshot containing an unknown future v3 module.
	androidState := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.ThemeMode = "DARK"
			s.SeedColorIndex = 4
			s.OutboundMode = "GLOBAL"
			return s
		}(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "AndroidSub", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{{ID: 10, GroupID: 1, Name: "HK-01", Protocol: model.ProtocolVLESS}},
		Rules:    []model.RoutingRule{{ID: 1, Name: "RuleA", Enabled: true, Outbound: "proxy"}},
	}
	androidPayload, _, err := eng.ComposePushPayload(androidState, nil, AllModuleIDs, "android")
	if err != nil {
		t.Fatalf("ComposePushPayload android: %v", err)
	}
	androidPayload.Modules["future_v3_quantum"] = ModuleEnvelope{
		Version:     3,
		Scope:       ScopeShared,
		UpdatedAtMs: 123456,
		DeviceName:  "FutureBox",
		Platform:    "android",
		Data:        json.RawMessage(`{"enabled":true}`),
	}
	androidPayload.PlatformSnapshots["android"] = json.RawMessage(`{"perAppPackages":["com.android.chrome"]}`)

	// 2. Windows client modifies routing + appearance locally, but pushes ONLY ["routing"].
	winState := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.ThemeMode = "LIGHT"
			s.SeedColorIndex = 1
			s.WinBridgeBundles = []string{"git"}
			return s
		}(),
		Groups:   []model.ProxyGroup{{ID: 2, Name: "LocalOnlySub", Type: model.GroupManual}},
		Profiles: []model.ProxyProfile{{ID: 20, GroupID: 2, Name: "LocalNode", Protocol: model.ProtocolShadowsocks}},
		Rules:    []model.RoutingRule{{ID: 2, Name: "WinRule", Enabled: true, Outbound: "direct"}},
	}
	mergedPush, _, err := eng.ComposePushPayload(winState, &androidPayload, []string{ModuleRouting}, "windows")
	if err != nil {
		t.Fatalf("ComposePushPayload partial windows: %v", err)
	}
	// Unselected subscriptions must remain Android's, NOT overwritten by Windows' LocalOnlySub!
	if len(mergedPush.Profiles) != 1 || mergedPush.Profiles[0].Name != "HK-01" {
		t.Fatalf("partial push clobbered unselected subscriptions: %+v", mergedPush.Profiles)
	}
	// Selected routing must update both v2 module AND projected v1 top-level Rules for v0.2 compatibility.
	if len(mergedPush.Rules) != 1 || mergedPush.Rules[0].Name != "WinRule" {
		t.Fatalf("partial push did not project selected routing to v1 field: %+v", mergedPush.Rules)
	}
	// Unknown future v3 module and Android platform snapshot must be preserved losslessly.
	if _, ok := mergedPush.Modules["future_v3_quantum"]; !ok {
		t.Fatal("partial push dropped unknown future v3 module")
	}
	if len(mergedPush.PlatformSnapshots["android"]) == 0 {
		t.Fatal("partial push dropped android platform snapshot")
	}

	// 3. Inspect on Windows: per_app (only has android) must report Compatible=false, routing Changed=false, appearance Changed=true.
	rawEnv, err := EncodeEnvelope(mergedPush, "")
	if err != nil {
		t.Fatalf("EncodeEnvelope: %v", err)
	}
	meta, err := eng.InspectWithLocal(rawEnv, "", winState, "windows")
	if err != nil {
		t.Fatalf("InspectWithLocal: %v", err)
	}
	if meta.EngineVersion != EngineVersion {
		t.Fatalf("expected engineVersion=%d, got %d", EngineVersion, meta.EngineVersion)
	}
	modByID := map[string]RemoteModuleInfo{}
	for _, m := range meta.Modules {
		modByID[m.ID] = m
	}
	if modByID[ModuleRouting].Changed {
		t.Fatalf("expected routing Changed=false after push, got %+v", modByID[ModuleRouting])
	}
	if !modByID[ModuleAppearance].Changed {
		t.Fatalf("expected appearance Changed=true, got %+v", modByID[ModuleAppearance])
	}
	if modByID[ModulePerApp].Compatible {
		t.Fatalf("expected android-only per_app Compatible=false on windows, got %+v", modByID[ModulePerApp])
	}

	// 4. Selective Pull ONLY ["appearance"] on Windows: updates theme without touching subscriptions/routing/per_app.
	pulled, applied, err := eng.ApplyPullPayload(winState, &mergedPush, []string{ModuleAppearance}, "windows")
	if err != nil {
		t.Fatalf("ApplyPullPayload appearance: %v", err)
	}
	if len(applied) != 1 || applied[0] != ModuleAppearance {
		t.Fatalf("expected only appearance applied, got %v", applied)
	}
	if pulled.Settings.ThemeMode != "DARK" || pulled.Settings.SeedColorIndex != 4 {
		t.Fatalf("expected appearance restored from remote, got mode=%s seed=%d", pulled.Settings.ThemeMode, pulled.Settings.SeedColorIndex)
	}
	if len(pulled.Profiles) != 1 || pulled.Profiles[0].Name != "LocalNode" {
		t.Fatalf("selective pull clobbered unselected local profiles: %+v", pulled.Profiles)
	}
	if len(pulled.Settings.WinBridgeBundles) != 1 || pulled.Settings.WinBridgeBundles[0] != "git" {
		t.Fatalf("selective pull clobbered local windows per-app list: %+v", pulled.Settings.WinBridgeBundles)
	}

	// 5. Legacy v1 payload (no Modules map) must still normalize and allow selective pull cleanly.
	v1Payload := BuildPayload(androidState.Settings, androidState.Groups, androidState.Profiles, androidState.Rules, nil)
	v1Payload.EngineVersion = 0
	v1Payload.Modules = nil
	pulledV1, appliedV1, err := eng.ApplyPullPayload(winState, &v1Payload, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("ApplyPullPayload legacy v1: %v", err)
	}
	if len(appliedV1) != 1 || appliedV1[0] != ModuleSubscriptions {
		t.Fatalf("expected subscriptions applied from v1, got %v", appliedV1)
	}
	if len(pulledV1.Profiles) != 1 || pulledV1.Profiles[0].Name != "HK-01" {
		t.Fatalf("expected v1 profile restored, got %+v", pulledV1.Profiles)
	}
	if pulledV1.Settings.ThemeMode != "LIGHT" {
		t.Fatalf("expected unselected appearance untouched during v1 selective pull, got %s", pulledV1.Settings.ThemeMode)
	}
}

func TestFirstPartialV2PushDoesNotWipeUnuploadedModulesAndEncodesNonNullEmptyArrays(t *testing.T) {
	eng := DefaultEngine()
	deviceA := SyncState{
		Settings: func() model.AppSettings {
			s := model.DefaultAppSettings()
			s.ThemeMode = "DARK"
			s.SeedColorIndex = 5
			return s
		}(),
	}
	// First partial push to empty WebDAV containing ONLY appearance.
	partial, _, err := eng.ComposePushPayload(deviceA, nil, []string{ModuleAppearance}, "windows")
	if err != nil {
		t.Fatalf("partial push: %v", err)
	}
	rawJSON, err := json.Marshal(partial)
	if err != nil {
		t.Fatalf("marshal partial: %v", err)
	}
	// Empty slices MUST serialize as `[]` rather than `null` for strict cross-platform Android decoding.
	for _, needle := range []string{`"groups":null`, `"profiles":null`, `"rules":null`, `"policyGroups":null`, `"customRuleSets":null`} {
		if strings.Contains(string(rawJSON), needle) {
			t.Fatalf("payload emitted nil slice %s: %s", needle, string(rawJSON))
		}
	}

	deviceB := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "KeepSub", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{{ID: 10, GroupID: 1, Name: "KeepNode", Protocol: model.ProtocolVLESS}},
		Rules: []model.RoutingRule{
			{ID: 7, Name: "KeepGlobal", OriginGroupId: 0, Outbound: "direct"},
			{ID: 8, Name: "KeepSubRule", OriginGroupId: 1, Outbound: "proxy"},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 3, Tag: "KeepSubPG", OriginGroupId: 1, Type: "selector"},
		},
	}
	pulled, applied, err := eng.ApplyPullPayload(deviceB, &partial, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("pull partial: %v", err)
	}
	if len(applied) != 1 || applied[0] != ModuleAppearance {
		t.Fatalf("expected only appearance applied, got %v", applied)
	}
	if pulled.Settings.ThemeMode != "DARK" || pulled.Settings.SeedColorIndex != 5 {
		t.Fatalf("expected appearance applied, got %+v", pulled.Settings)
	}
	if len(pulled.Profiles) != 1 || pulled.Profiles[0].Name != "KeepNode" {
		t.Fatalf("first partial v2 push wiped existing subscriptions: %+v", pulled.Profiles)
	}
	if len(pulled.Rules) != 2 || len(pulled.PolicyGroups) != 1 {
		t.Fatalf("first partial v2 push wiped existing rules/policyGroups: rules=%d pg=%d", len(pulled.Rules), len(pulled.PolicyGroups))
	}

	// Selective routing + policy_groups pull WITHOUT subscriptions must preserve local sub-owned items and avoid ID clashes.
	remoteWithSub := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules: []model.RoutingRule{
			{ID: 8, Name: "RemoteGlobalClashingID", OriginGroupId: 0, Outbound: "block"},
			{ID: 9, Name: "RemoteForeignSubRule", OriginGroupId: 99, Outbound: "proxy"},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 3, Tag: "RemoteGlobalPG", OriginGroupId: 0, Type: "urltest"},
			{ID: 4, Tag: "RemoteForeignSubPG", OriginGroupId: 99, Type: "selector"},
		},
	}
	remoteFull, _, err := eng.ComposePushPayload(remoteWithSub, nil, []string{ModuleRouting, ModulePolicyGroups}, "android")
	if err != nil {
		t.Fatalf("push remoteWithSub: %v", err)
	}
	selective, _, err := eng.ApplyPullPayload(deviceB, &remoteFull, []string{ModuleRouting, ModulePolicyGroups}, "windows")
	if err != nil {
		t.Fatalf("selective pull: %v", err)
	}
	if len(selective.Rules) != 2 {
		t.Fatalf("expected 1 remote global + 1 preserved sub rule, got %+v", selective.Rules)
	}
	if selective.Rules[0].ID == selective.Rules[1].ID {
		t.Fatalf("expected non-colliding IDs after selective merge, got %+v", selective.Rules)
	}
	if len(selective.PolicyGroups) != 2 {
		t.Fatalf("expected 1 remote global + 1 preserved sub policy group, got %+v", selective.PolicyGroups)
	}
	if selective.PolicyGroups[0].ID == selective.PolicyGroups[1].ID {
		t.Fatalf("expected non-colliding policyGroup IDs, got %+v", selective.PolicyGroups)
	}

	// P0-01: partial-only v2 backup must carry schemaVersion=0 so legacy v0.2.x rejects it, while v0.3 decodes it.
	encPartial, err := EncodeEnvelope(partial, "pw")
	if err != nil {
		t.Fatalf("encode partial: %v", err)
	}
	metaPartial, err := ParseRemoteMeta(encPartial)
	if err != nil {
		t.Fatalf("v0.3 ParseRemoteMeta partial: %v", err)
	}
	if metaPartial.SchemaVersion != 0 || metaPartial.EngineVersion != EngineVersion {
		t.Fatalf("expected schemaVersion=0 engineVersion=2 on partial-only v2, got %+v", metaPartial)
	}
	if _, err := DecodeEnvelope(encPartial, "pw"); err != nil {
		t.Fatalf("v0.3 DecodeEnvelope partial failed: %v", err)
	}

	// P1-01 & P1-02: unsupported subscriptions v2 must NOT trigger full routing wipe, and pushing must preserve v2 envelope.
	futureSubs := ModuleEnvelope{Version: 2, Scope: ScopeShared, UpdatedAtMs: 9000, DeviceName: "Future", Platform: "android", Data: json.RawMessage(`{"v2":true}`)}
	remoteFull.Modules[ModuleSubscriptions] = futureSubs
	mixedPull, _, err := eng.ApplyPullPayload(deviceB, &remoteFull, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("mixed version pull: %v", err)
	}
	if len(mixedPull.Rules) != 2 || len(mixedPull.PolicyGroups) != 2 {
		t.Fatalf("unsupported subscriptions v2 clobbered local sub rules/policyGroups: rules=%d pg=%d", len(mixedPull.Rules), len(mixedPull.PolicyGroups))
	}
	repushed, pushedMods, err := eng.ComposePushPayload(deviceB, &remoteFull, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("repush with future module: %v", err)
	}
	if repushed.Modules[ModuleSubscriptions].Version != 2 {
		t.Fatalf("expected future subscriptions v2 preserved, got v%d", repushed.Modules[ModuleSubscriptions].Version)
	}
	if slices.Contains(pushedMods, ModuleSubscriptions) {
		t.Fatalf("expected skipped future module omitted from pushed list, got %v", pushedMods)
	}

	// P2-01: explicit v2 payload with empty modules map must never synthesize empty v1 modules.
	emptyV2 := &SyncPayload{SchemaVersion: 0, EngineVersion: EngineVersion, Modules: map[string]ModuleEnvelope{}}
	emptyPull, emptyApplied, err := eng.ApplyPullPayload(deviceB, emptyV2, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("empty v2 pull: %v", err)
	}
	if len(emptyApplied) != 0 || len(emptyPull.Profiles) != 1 || len(emptyPull.Rules) != 2 {
		t.Fatalf("empty v2 backup modified local state: applied=%v profiles=%d rules=%d", emptyApplied, len(emptyPull.Profiles), len(emptyPull.Rules))
	}
}

func TestSubscriptionsOnlyPullFingerprintGuardPreventsCollidingNodeHijack(t *testing.T) {
	eng := DefaultEngine()
	local := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Local", Type: model.GroupManual}},
		Profiles: []model.ProxyProfile{
			{ID: 10, GroupID: 1, Name: "JP-Same", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "jp.example.test", ServerPort: 443}},
			{ID: 42, GroupID: 1, Name: "SG-Moved", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443}},
			{ID: 55, GroupID: 1, Name: "HK-Deleted", Protocol: model.ProtocolShadowsocks, Config: model.ProxyConfig{Server: "hk.example.test", ServerPort: 8388}},
		},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "SameNode", Outbound: "node:10"},
			{ID: 2, Name: "MovedNode", Outbound: "node:42"},
			{ID: 3, Name: "DeletedNode", Outbound: "node:55"},
			{ID: 4, Name: "Direct", Outbound: "direct"},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "Manual", Type: "selector", MemberRefs: []string{"node:10", "node:42", "node:55", "direct"}, Selected: "node:55"},
			{ID: 2, Tag: "Manual2", Type: "selector", MemberRefs: []string{"node:42"}, Selected: "node:42"},
		},
	}
	remoteState := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Remote", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{
			{ID: 10, GroupID: 1, Name: "JP-Same", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "jp.example.test", ServerPort: 443}},
			{ID: 42, GroupID: 1, Name: "US-Different", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "us.example.test", ServerPort: 443}},
			{ID: 88, GroupID: 1, Name: "SG-Moved", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443}},
			{ID: 55, GroupID: 1, Name: "EU-Different", Protocol: model.ProtocolHysteria2, Config: model.ProxyConfig{Server: "eu.example.test", ServerPort: 443}},
		},
	}
	remotePayload, _, err := eng.ComposePushPayload(remoteState, nil, []string{ModuleSubscriptions}, "android")
	if err != nil {
		t.Fatalf("compose remote subscriptions: %v", err)
	}
	pulled, _, err := eng.ApplyPullPayload(local, &remotePayload, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("pull subscriptions only: %v", err)
	}
	if pulled.Rules[0].Outbound != "node:10" {
		t.Fatalf("expected same node kept at node:10, got %s", pulled.Rules[0].Outbound)
	}
	if pulled.Rules[1].Outbound != "node:88" {
		t.Fatalf("expected moved node remapped 42->88, got %s", pulled.Rules[1].Outbound)
	}
	if pulled.Rules[2].Outbound != "proxy" {
		t.Fatalf("expected deleted colliding node 55 fallback to proxy, got %s", pulled.Rules[2].Outbound)
	}
	if pulled.Rules[3].Outbound != "direct" {
		t.Fatalf("expected direct untouched, got %s", pulled.Rules[3].Outbound)
	}
	wantMembers := []string{"node:10", "node:88", "direct"}
	if !slices.Equal(pulled.PolicyGroups[0].MemberRefs, wantMembers) || pulled.PolicyGroups[0].Selected != "" {
		t.Fatalf("unexpected reconciled policyGroup[0]: %+v", pulled.PolicyGroups[0])
	}
	if pulled.PolicyGroups[1].Selected != "node:88" {
		t.Fatalf("expected moved selected 42->88, got %s", pulled.PolicyGroups[1].Selected)
	}
}

func TestRound3SelectedProfileAndGroupCollisionProtection(t *testing.T) {
	eng := DefaultEngine()
	localSettings := model.DefaultAppSettings()
	localSettings.SelectedGroupId = 1
	localSettings.SelectedProfileId = 42
	localSettings.LastProfileByGroup = map[int64]int64{1: 42}
	local := SyncState{
		Settings: localSettings,
		Groups: []model.ProxyGroup{
			{ID: 1, Name: "Main", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/main"},
			{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"},
		},
		Profiles: []model.ProxyProfile{
			{ID: 10, GroupID: 1, Name: "JP-Same", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "jp.example.test", ServerPort: 443, UUID: "jp-uuid"}},
			{ID: 42, GroupID: 1, Name: "SG-Moved", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443, Password: "sg-pw"}},
			{ID: 55, GroupID: 1, Name: "HK-Deleted", Protocol: model.ProtocolShadowsocks, Config: model.ProxyConfig{Server: "hk.example.test", ServerPort: 8388, Password: "hk-pw"}},
		},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "SubA-Rule", OriginGroupId: 7, Outbound: "direct"},
			{ID: 2, Name: "Global-Rule", OriginGroupId: 0, Outbound: "node:42"},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "SubA-PG", OriginGroupId: 7, Type: "selector", MemberRefs: []string{"direct"}},
			{ID: 2, Tag: "Dyn-PG", OriginGroupId: 0, Type: "urltest", SourceGroupIds: []int64{7, 1}},
		},
	}
	remoteState := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups: []model.ProxyGroup{
			{ID: 1, Name: "Main", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/main"},
			// Group 7 is now a completely different subscription B!
			{ID: 7, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"},
		},
		Profiles: []model.ProxyProfile{
			{ID: 10, GroupID: 1, Name: "JP-Same", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "jp.example.test", ServerPort: 443, UUID: "jp-uuid"}},
			{ID: 42, GroupID: 1, Name: "US-Different", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "us.example.test", ServerPort: 443, UUID: "us-uuid"}},
			{ID: 88, GroupID: 1, Name: "SG-Moved", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443, Password: "sg-pw"}},
		},
	}
	remotePayload, _, err := eng.ComposePushPayload(remoteState, nil, []string{ModuleSubscriptions}, "android")
	if err != nil {
		t.Fatalf("compose remote: %v", err)
	}
	pulled, _, err := eng.ApplyPullPayload(local, &remotePayload, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("pull subscriptions: %v", err)
	}
	// P1-01: SelectedProfileId and LastProfileByGroup must follow SG-Moved (42 -> 88), not colliding US-Different (42).
	if pulled.Settings.SelectedProfileId != 88 {
		t.Fatalf("expected SelectedProfileId remapped to 88, got %d", pulled.Settings.SelectedProfileId)
	}
	if pulled.Settings.LastProfileByGroup[1] != 88 {
		t.Fatalf("expected LastProfileByGroup[1]=88, got %+v", pulled.Settings.LastProfileByGroup)
	}
	// P1-04: Stale SubA rule/policyGroup at colliding OriginGroupId=7 must be dropped; SourceGroupIds drops 7 and keeps 1.
	if len(pulled.Rules) != 1 || pulled.Rules[0].Name != "Global-Rule" || pulled.Rules[0].Outbound != "node:88" {
		t.Fatalf("expected stale SubA rule dropped and Global-Rule remapped, got %+v", pulled.Rules)
	}
	if len(pulled.PolicyGroups) != 1 || pulled.PolicyGroups[0].Tag != "Dyn-PG" || !slices.Equal(pulled.PolicyGroups[0].SourceGroupIds, []int64{1}) {
		t.Fatalf("expected stale SubA PG dropped and Dyn-PG sourceGroupIds=[1], got %+v", pulled.PolicyGroups)
	}
}

func TestRound3CrossAccountAndRoutingOnlyNodeReconciliation(t *testing.T) {
	eng := DefaultEngine()
	// P1-02: Two accounts sharing same endpoint; A-Line deleted, B-Line kept -> A must NOT map to B.
	oldProfs := []model.ProxyProfile{
		{ID: 10, GroupID: 1, Name: "A-Line", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "shared.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"}},
		{ID: 20, GroupID: 1, Name: "B-Line", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "shared.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"}},
	}
	newProfs := []model.ProxyProfile{
		{ID: 20, GroupID: 1, Name: "B-Line", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "shared.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"}},
	}
	rec := buildPreservedNodeReconciliation(oldProfs, newProfs)
	if rec.reconcileRuleOutbound("node:10") != "proxy" {
		t.Fatalf("expected deleted A-Line to fail closed to proxy, got %s", rec.reconcileRuleOutbound("node:10"))
	}
	if rec.reconcileRuleOutbound("node:20") != "node:20" {
		t.Fatalf("expected B-Line preserved, got %s", rec.reconcileRuleOutbound("node:20"))
	}

	// P1-03: Routing-only pull from Device A (SG=42) onto Device B (US=42, SG=88) must remap to node:88!
	devA := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Sub", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{{ID: 42, GroupID: 1, Name: "SG", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443, Password: "sg-pw"}}},
		Rules:    []model.RoutingRule{{ID: 1, Name: "SG-Rule", Outbound: "node:42"}},
	}
	devB := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Sub", Type: model.GroupSubscription}},
		Profiles: []model.ProxyProfile{
			{ID: 42, GroupID: 1, Name: "US", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "us.example.test", ServerPort: 443, UUID: "us-uuid"}},
			{ID: 88, GroupID: 1, Name: "SG", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443, Password: "sg-pw"}},
		},
	}
	fullA, _, err := eng.ComposePushPayload(devA, nil, []string{ModuleSubscriptions, ModuleRouting}, "android")
	if err != nil {
		t.Fatalf("compose fullA: %v", err)
	}
	pulledB, _, err := eng.ApplyPullPayload(devB, &fullA, []string{ModuleRouting}, "windows")
	if err != nil {
		t.Fatalf("routing-only pull: %v", err)
	}
	if len(pulledB.Rules) != 1 || pulledB.Rules[0].Outbound != "node:88" {
		t.Fatalf("expected remote node:42 remapped to local node:88, got %+v", pulledB.Rules)
	}

	// Without subscriptions snapshot in backup, routing-only pull must fail closed to proxy.
	routingOnlyA, _, err := eng.ComposePushPayload(devA, nil, []string{ModuleRouting}, "android")
	if err != nil {
		t.Fatalf("compose routingOnlyA: %v", err)
	}
	pulledFailClosed, _, err := eng.ApplyPullPayload(devB, &routingOnlyA, []string{ModuleRouting}, "windows")
	if err != nil {
		t.Fatalf("routing-only fail-closed pull: %v", err)
	}
	if len(pulledFailClosed.Rules) != 1 || pulledFailClosed.Rules[0].Outbound != "proxy" {
		t.Fatalf("expected unverified node:42 sanitized to proxy, got %+v", pulledFailClosed.Rules)
	}
}

func TestRound3MixedFutureSchemaVersionAndIDNormalizedHashes(t *testing.T) {
	eng := DefaultEngine()
	localA := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 3, Name: "DirectCN", Enabled: true, DomainSuffixes: "cn", Outbound: "direct"}},
		PolicyGroups: []model.PolicyGroup{
			{ID: 5, Tag: "Auto", Type: "urltest", MemberRefs: []string{"direct"}},
		},
	}
	localB := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 107, Name: "DirectCN", Enabled: true, DomainSuffixes: "cn", Outbound: "direct"}},
		PolicyGroups: []model.PolicyGroup{
			{ID: 999, Tag: "Auto", Type: "urltest", MemberRefs: []string{"direct"}},
		},
	}
	// P1-05: Mixed backup with future subscriptions v2 + routing v1 must emit schemaVersion=0.
	base, _, err := eng.ComposePushPayload(localA, nil, []string{ModuleRouting}, "windows")
	if err != nil {
		t.Fatalf("compose base: %v", err)
	}
	base.Modules[ModuleSubscriptions] = ModuleEnvelope{Version: 2, Scope: ScopeShared, UpdatedAtMs: 9999, Data: json.RawMessage(`{"v2":true}`)}
	repushed, _, err := eng.ComposePushPayload(localA, &base, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("repush mixed: %v", err)
	}
	if repushed.SchemaVersion != 0 {
		t.Fatalf("expected schemaVersion=0 for mixed future subscriptions v2 backup, got %d", repushed.SchemaVersion)
	}
	enc, err := EncodeEnvelope(repushed, "pw")
	if err != nil {
		t.Fatalf("encode mixed: %v", err)
	}
	meta, err := ParseRemoteMeta(enc)
	if err != nil || meta.SchemaVersion != 0 || meta.EngineVersion != EngineVersion {
		t.Fatalf("expected schemaVersion=0 engineVersion=2 on mixed backup, got %+v err=%v", meta, err)
	}

	// P2-02: Identical rules & policy groups with different local auto-increment IDs must have changed=false.
	pushedA, _, err := eng.ComposePushPayload(localA, nil, []string{ModuleRouting, ModulePolicyGroups}, "windows")
	if err != nil {
		t.Fatalf("push localA: %v", err)
	}
	rawA, err := EncodeEnvelope(pushedA, "")
	if err != nil {
		t.Fatalf("encode localA: %v", err)
	}
	inspectB, err := eng.InspectWithLocal(rawA, "", localB, "windows")
	if err != nil {
		t.Fatalf("inspect on localB: %v", err)
	}
	for _, m := range inspectB.Modules {
		if (m.ID == ModuleRouting || m.ID == ModulePolicyGroups) && m.Changed {
			t.Fatalf("expected module %s changed=false across differing DB IDs, got %+v", m.ID, m)
		}
	}
}

func TestRound4SplitPushDynamicGroupOverrideAndCrossSubGuards(t *testing.T) {
	eng := DefaultEngine()
	subA := model.ProxyGroup{ID: 1, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}
	sg := model.ProxyProfile{ID: 42, GroupID: 1, Name: "SG", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "sg.example.test", ServerPort: 443, Password: "sg-pw"}}
	initSettings := model.DefaultAppSettings()
	initSettings.OverrideJson = `{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42","direct"]}],"customFutureField":"keep"}`
	initState := SyncState{
		Settings: initSettings,
		Groups:   []model.ProxyGroup{subA},
		Profiles: []model.ProxyProfile{sg},
		Rules:    []model.RoutingRule{{ID: 1, Name: "SG-Rule", Outbound: "node:42"}},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "Manual", Type: "selector", MemberRefs: []string{"node:42", "direct"}, Selected: "node:42"},
		},
	}
	// 1. Full push (42 = SG)
	fullBackup, _, err := eng.ComposePushPayload(initState, nil, []string{ModuleSubscriptions, ModuleRouting, ModulePolicyGroups, ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("full push: %v", err)
	}
	// 2. Refresh shifts 42 -> US, 88 -> SG; push ONLY subscriptions!
	refreshed := initState
	sgMoved := sg
	sgMoved.ID = 88
	refreshed.Profiles = []model.ProxyProfile{
		{ID: 42, GroupID: 1, Name: "US", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "us.example.test", ServerPort: 443, UUID: "us-uuid"}},
		sgMoved,
	}
	splitBackup, _, err := eng.ComposePushPayload(refreshed, &fullBackup, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("split push subscriptions: %v", err)
	}
	// 3. Another device pulls ALL: preserved routing/policy/override MUST point to 88, NOT colliding 42!
	pulled, _, err := eng.ApplyPullPayload(SyncState{Settings: model.DefaultAppSettings()}, &splitBackup, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("full pull after split push: %v", err)
	}
	if len(pulled.Rules) != 1 || pulled.Rules[0].Outbound != "node:88" {
		t.Fatalf("expected split-push reconciled routing node:88, got %+v", pulled.Rules)
	}
	if len(pulled.PolicyGroups) != 1 || pulled.PolicyGroups[0].Selected != "node:88" || !slices.Equal(pulled.PolicyGroups[0].MemberRefs, []string{"node:88", "direct"}) {
		t.Fatalf("expected split-push reconciled policyGroup node:88, got %+v", pulled.PolicyGroups)
	}
	if !strings.Contains(pulled.Settings.OverrideJson, "node:88") || strings.Contains(pulled.Settings.OverrideJson, "node:42") || !strings.Contains(pulled.Settings.OverrideJson, "customFutureField") {
		t.Fatalf("expected split-push reconciled overrideJson, got %s", pulled.Settings.OverrideJson)
	}

	// P1-02: Dynamic policy group losing its last explicit source group must disable IncludeAllNodes!
	oldGs := []model.ProxyGroup{{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}}
	newGs := []model.ProxyGroup{{ID: 7, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"}}
	gRec := buildPreservedGroupReconciliation(oldGs, newGs)
	nRec := buildPreservedNodeReconciliationWithGroups(nil, nil, &gRec, oldGs, newGs)
	dynRes := nRec.reconcilePolicyGroup(model.PolicyGroup{Tag: "AutoA", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{7}}, &gRec)
	if dynRes.IncludeAllNodes || len(dynRes.SourceGroupIds) != 0 {
		t.Fatalf("expected dynamic group losing last source to fail closed (IncludeAllNodes=false), got %+v", dynRes)
	}
	// Preserve -1 active-group sentinel!
	dynActive := nRec.reconcilePolicyGroup(model.PolicyGroup{Tag: "AutoActive", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{-1}}, &gRec)
	if !dynActive.IncludeAllNodes || !slices.Equal(dynActive.SourceGroupIds, []int64{-1}) {
		t.Fatalf("expected -1 sentinel preserved, got %+v", dynActive)
	}

	// P1-02 reverse: pulling ONLY policy_groups remaps colliding remote group 7 (SubA) -> local group 9 (SubA).
	remotePGState := SyncState{
		Settings:     model.DefaultAppSettings(),
		Groups:       []model.ProxyGroup{{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}},
		PolicyGroups: []model.PolicyGroup{{ID: 1, Tag: "AutoA", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{7}}},
	}
	remotePGPayload, _, err := eng.ComposePushPayload(remotePGState, nil, []string{ModuleSubscriptions, ModulePolicyGroups}, "android")
	if err != nil {
		t.Fatalf("compose remotePG: %v", err)
	}
	localPGTarget := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups: []model.ProxyGroup{
			{ID: 7, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"},
			{ID: 9, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"},
		},
	}
	pulledPGOnly, _, err := eng.ApplyPullPayload(localPGTarget, &remotePGPayload, []string{ModulePolicyGroups}, "windows")
	if err != nil {
		t.Fatalf("pull policy_groups only: %v", err)
	}
	if len(pulledPGOnly.PolicyGroups) != 1 || !pulledPGOnly.PolicyGroups[0].IncludeAllNodes || !slices.Equal(pulledPGOnly.PolicyGroups[0].SourceGroupIds, []int64{9}) {
		t.Fatalf("expected colliding remote group 7 remapped to local 9, got %+v", pulledPGOnly.PolicyGroups)
	}

	// P1-04: Same generic display name "香港01" across different server, UUID, and subscription must be rejected.
	oldSubNode := []model.ProxyProfile{{ID: 10, GroupID: 1, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "a.example.test", ServerPort: 443, UUID: "aaaa"}}}
	newSubNode := []model.ProxyProfile{{ID: 20, GroupID: 2, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "b.example.test", ServerPort: 443, UUID: "bbbb"}}}
	subG1 := []model.ProxyGroup{{ID: 1, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}}
	subG2 := []model.ProxyGroup{{ID: 2, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"}}
	crossG := buildPreservedGroupReconciliation(subG1, subG2)
	crossN := buildPreservedNodeReconciliationWithGroups(oldSubNode, newSubNode, &crossG, subG1, subG2)
	if _, ok := crossN.reconcileProfileID(10); ok {
		t.Fatalf("expected same-name different-sub/server/UUID node rejected")
	}

	// P1-03: Desktop subscriptions-only pull must reconcile preserved local overrideJson too (remap 42->88, drop colliding 55).
	localWithOverride := initState
	localWithOverride.Settings.OverrideJson = `{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42","node:55","direct"]}]}`
	localWithOverride.Profiles = append(localWithOverride.Profiles, model.ProxyProfile{ID: 55, GroupID: 1, Name: "HK", Protocol: model.ProtocolTrojan, Config: model.ProxyConfig{Server: "hk.test", ServerPort: 443, Password: "hk-pw"}})
	remoteOverrideSubs := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subA},
		Profiles: []model.ProxyProfile{
			sgMoved,
			{ID: 55, GroupID: 1, Name: "EU-Colliding", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "eu.test", ServerPort: 443, UUID: "eu-uuid"}},
		},
	}
	subsOnlyPayload, _, err := eng.ComposePushPayload(remoteOverrideSubs, nil, []string{ModuleSubscriptions}, "android")
	if err != nil {
		t.Fatalf("compose subsOnlyPayload: %v", err)
	}
	pulledSubsOnly, _, err := eng.ApplyPullPayload(localWithOverride, &subsOnlyPayload, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("pull subs only: %v", err)
	}
	if !strings.Contains(pulledSubsOnly.Settings.OverrideJson, "node:88") || strings.Contains(pulledSubsOnly.Settings.OverrideJson, "node:55") || !strings.Contains(pulledSubsOnly.Settings.OverrideJson, "direct") {
		t.Fatalf("expected Desktop subscriptions pull to remap 42->88 and drop stale 55 in overrideJson, got %s", pulledSubsOnly.Settings.OverrideJson)
	}
}

func TestRound4IncompleteSubscriptionsAndroidSuffixesAndCanonicalHashVector(t *testing.T) {
	eng := DefaultEngine()
	// P1-08: Structurally incomplete subscriptions ({}, itemCount=20) must error without wiping local subscriptions.
	malformed := &SyncPayload{
		SchemaVersion: 0,
		EngineVersion: EngineVersion,
		Modules: map[string]ModuleEnvelope{
			ModuleSubscriptions: {
				Version:   1,
				Scope:     ScopeShared,
				ItemCount: 20,
				Data:      json.RawMessage(`{}`),
			},
		},
	}
	localSafe := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Keep", Type: model.GroupManual}},
		Profiles: []model.ProxyProfile{{ID: 1, GroupID: 1, Name: "KeepNode", Protocol: model.ProtocolVLESS}},
	}
	if _, _, err := eng.ApplyPullPayload(localSafe, malformed, []string{ModuleSubscriptions}, "windows"); err == nil {
		t.Fatalf("expected error on incomplete subscriptions module data={}")
	}

	// User request: Desktop preserves Android's localDnsDomainSuffixes across pull & push even when Desktop edits proxy_network.
	androidNet := SyncState{Settings: model.DefaultAppSettings()}
	androidNet.Settings.LocalDnsDomainSuffixes = "office.example.test, corp.local"
	androidPayload, _, err := eng.ComposePushPayload(androidNet, nil, []string{ModuleProxyNetwork}, "android")
	if err != nil {
		t.Fatalf("compose androidNet: %v", err)
	}
	// Case A: Desktop pushes proxy_network WITHOUT having pulled first -> prevRemote suffix must still survive!
	deskLocal := SyncState{Settings: model.DefaultAppSettings()}
	deskLocal.Settings.TunMtu = 1500
	deskPushed, _, err := eng.ComposePushPayload(deskLocal, &androidPayload, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("desktop push proxy_network: %v", err)
	}
	if deskPushed.SharedSettings.LocalDnsDomainSuffixes != "office.example.test, corp.local" {
		t.Fatalf("expected Android localDnsDomainSuffixes preserved on Desktop push, got %q", deskPushed.SharedSettings.LocalDnsDomainSuffixes)
	}
	// Case B: Desktop pulls Android backup -> stores LocalDnsDomainSuffixes -> inspect shows changed=false!
	deskPulled, _, err := eng.ApplyPullPayload(deskLocal, &androidPayload, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("desktop pull proxy_network: %v", err)
	}
	if deskPulled.Settings.LocalDnsDomainSuffixes != "office.example.test, corp.local" {
		t.Fatalf("expected Desktop settings to retain localDnsDomainSuffixes, got %q", deskPulled.Settings.LocalDnsDomainSuffixes)
	}

	// P2-01: Fixed cross-platform canonical hash vector (matches Android CloudSyncEngineTest byte-for-byte!).
	vecSettings := model.DefaultAppSettings()
	vecSettings.ActiveRoutingProfileID = "default"
	vecSettings.RuleSetSource = "JSDELIVR_FIRST"
	vecState := SyncState{
		Settings: vecSettings,
		PolicyGroups: []model.PolicyGroup{
			{
				ID:             42,
				Tag:            "Auto",
				Type:           "selector",
				MemberRefs:     []string{"direct"},
				IntervalSec:    600,
				ToleranceMs:    50,
				IdleTimeoutSec: 1800,
			},
		},
	}
	vecPayload, _, err := eng.ComposePushPayload(vecState, nil, []string{ModuleRouting, ModulePolicyGroups}, "windows")
	if err != nil {
		t.Fatalf("compose vector: %v", err)
	}
	// P2-01: Fixed cross-platform canonical hash vector (exact same hardcoded digests asserted in Android CloudSyncEngineTest!).
	if got := vecPayload.Modules[ModuleRouting].Hash; got != "b55fbecb971cc917" {
		t.Fatalf("routing canonical hash mismatch: got=%s want=b55fbecb971cc917", got)
	}
	if got := vecPayload.Modules[ModulePolicyGroups].Hash; got != "d720a1d185185a2e" {
		t.Fatalf("policy_groups canonical hash mismatch: got=%s want=d720a1d185185a2e", got)
	}
}

func TestRound5RealTopologyCompileLegacyV1OverrideDnsSuffixClearAndStrictV1Schema(t *testing.T) {
	eng := DefaultEngine()

	// P1-02 END-TO-END: Dynamic policy group losing its last explicit source subscription MUST
	// compile via real `topology.Compile` to ["block"] (never ActiveProfileID from SubB or "direct"!).
	subA := model.ProxyGroup{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}
	subB := model.ProxyGroup{ID: 8, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"}
	nodeA := model.ProxyProfile{ID: 10, GroupID: 7, Name: "A-Node", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "a.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"}}
	nodeB := model.ProxyProfile{ID: 20, GroupID: 8, Name: "B-Node", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"}}
	localBefore := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subA, subB},
		Profiles: []model.ProxyProfile{nodeA, nodeB},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "AutoA", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{7}},
		},
	}
	remoteOnlyB := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subB},
		Profiles: []model.ProxyProfile{nodeB},
	}
	remoteSubsOnly, _, err := eng.ComposePushPayload(remoteOnlyB, nil, []string{ModuleSubscriptions}, "android")
	if err != nil {
		t.Fatalf("compose remoteOnlyB: %v", err)
	}
	afterPull, _, err := eng.ApplyPullPayload(localBefore, &remoteSubsOnly, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("pull remoteOnlyB: %v", err)
	}
	reconciledPG := afterPull.PolicyGroups[0]
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:     nodeB.ID,
		ActiveGroupID:       subB.ID,
		OutboundMode:        "RULE",
		PolicyGroupsEnabled: true,
		Profiles: []topology.ProfileInput{{
			ID: nodeB.ID, GroupID: nodeB.GroupID, Name: nodeB.Name,
			Config: topology.ProxyConfig{Protocol: "VLESS", Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"},
		}},
		PolicyGroups: []topology.PolicyGroupInput{{
			Tag:             reconciledPG.Tag,
			Type:            reconciledPG.Type,
			Selected:        reconciledPG.Selected,
			MemberRefs:      reconciledPG.MemberRefs,
			SourceGroupIds:  reconciledPG.SourceGroupIds,
			IncludeAllNodes: reconciledPG.IncludeAllNodes,
		}},
	})
	if err != nil {
		t.Fatalf("topology.Compile failed: %v", err)
	}
	var autoOutbounds []string
	for _, ob := range compiled.Outbounds {
		if ob["tag"] == "AutoA" {
			if list, ok := ob["outbounds"].([]string); ok {
				autoOutbounds = list
			}
		}
	}
	if !slices.Equal(autoOutbounds, []string{"block"}) {
		t.Fatalf("expected AutoA to compile fail-closed to [block], got %v", autoOutbounds)
	}

	// P1-03 Scenarios A & B: same server+different sub/UUID AND same sourceProvider+different sub URL must be rejected.
	crossG := buildPreservedGroupReconciliation([]model.ProxyGroup{subA}, []model.ProxyGroup{subB})
	scenAOld := []model.ProxyProfile{{ID: 10, GroupID: 7, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "same.test", ServerPort: 443, UUID: "u-a"}}}
	scenANew := []model.ProxyProfile{{ID: 20, GroupID: 8, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "same.test", ServerPort: 443, UUID: "u-b"}}}
	if _, ok := buildPreservedNodeReconciliationWithGroups(scenAOld, scenANew, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(10); ok {
		t.Fatalf("P1-03A: same server across different sub URLs and UUIDs must be rejected")
	}
	scenBOld := []model.ProxyProfile{{ID: 11, GroupID: 7, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "a.test", ServerPort: 443, UUID: "u-a", SourceProvider: "default"}}}
	scenBNew := []model.ProxyProfile{{ID: 21, GroupID: 8, Name: "香港01", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Server: "b.test", ServerPort: 443, UUID: "u-b", SourceProvider: "default"}}}
	if _, ok := buildPreservedNodeReconciliationWithGroups(scenBOld, scenBNew, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(11); ok {
		t.Fatalf("P1-03B: same sourceProvider across different sub URLs must be rejected")
	}

	// P1-04: Legacy v1 backup without overrideJson must NOT touch local override on proxy_network-only pull,
	// AND MUST still reconcile local override when pulling subscriptions + proxy_network together!
	legacyV1 := &SyncPayload{
		SchemaVersion:  1,
		EngineVersion:  0,
		Groups:         []model.ProxyGroup{subA},
		Profiles:       []model.ProxyProfile{{ID: 88, GroupID: 7, Name: "A-Node", Protocol: model.ProtocolVLESS, Config: nodeA.Config}},
		SharedSettings: SharedSettings{OutboundMode: "RULE", TunMtu: 1500, OverrideJson: ""},
	}
	localWithLocalOverride := localBefore
	localWithLocalOverride.Settings.OverrideJson = `{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:10","direct"]}]}`
	pullNetOnlyV1, _, err := eng.ApplyPullPayload(localWithLocalOverride, legacyV1, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("legacy v1 proxy_network pull: %v", err)
	}
	if !strings.Contains(pullNetOnlyV1.Settings.OverrideJson, "node:10") {
		t.Fatalf("P1-04: legacy v1 proxy_network pull wiped local override node:10: %s", pullNetOnlyV1.Settings.OverrideJson)
	}
	pullSubsAndNetV1, _, err := eng.ApplyPullPayload(localWithLocalOverride, legacyV1, []string{ModuleSubscriptions, ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("legacy v1 subs+net pull: %v", err)
	}
	if !strings.Contains(pullSubsAndNetV1.Settings.OverrideJson, "node:88") || strings.Contains(pullSubsAndNetV1.Settings.OverrideJson, "node:10") {
		t.Fatalf("P1-04: legacy v1 subs+net pull failed to migrate preserved local override 10->88: %s", pullSubsAndNetV1.Settings.OverrideJson)
	}

	// P1-05 & P1-06: Truncated subscriptions with Default group + itemCount=20 rejected AND EncodeEnvelope preserves schemaVersion=0!
	truncSubsRaw, _ := json.Marshal(subscriptionsData{
		Groups:   []model.ProxyGroup{{ID: 1, Name: "Default", Type: model.GroupManual}},
		Profiles: []model.ProxyProfile{},
	})
	brokenRemote := remoteSubsOnly
	brokenRemote.Modules[ModuleSubscriptions] = ModuleEnvelope{
		Version:   1,
		Scope:     ScopeShared,
		ItemCount: 20,
		Data:      truncSubsRaw,
	}
	brokenRemote.Modules[ModuleRouting] = ModuleEnvelope{
		Version: 1,
		Scope:   ScopeShared,
		Data:    json.RawMessage(`{"rules":[]}`),
	}
	if _, _, err := eng.ApplyPullPayload(localBefore, &brokenRemote, []string{ModuleSubscriptions}, "windows"); err == nil {
		t.Fatalf("P1-05: truncated subscriptions with Default group and itemCount=20 must fail")
	}
	repushedApp, _, err := eng.ComposePushPayload(localBefore, &brokenRemote, []string{ModuleAppearance}, "windows")
	if err != nil {
		t.Fatalf("repush appearance onto broken remote: %v", err)
	}
	if repushedApp.SchemaVersion != 0 {
		t.Fatalf("P1-06: expected schemaVersion=0, got %d", repushedApp.SchemaVersion)
	}
	encBroken, err := EncodeEnvelope(repushedApp, "")
	if err != nil {
		t.Fatalf("encode broken: %v", err)
	}
	metaBroken, err := ParseRemoteMeta(encBroken)
	if err != nil || metaBroken.SchemaVersion != 0 {
		t.Fatalf("P1-06: EncodeEnvelope re-promoted broken v2 payload schemaVersion to %d", metaBroken.SchemaVersion)
	}

	// P1-07: Full 5-step Android DNS suffix lifecycle — Desktop MUST NOT resurrect a suffix Android cleared!
	phoneSet := SyncState{Settings: model.DefaultAppSettings()}
	phoneSet.Settings.LocalDnsDomainSuffixes = "office.example.test"
	cloudV1, _, err := eng.ComposePushPayload(phoneSet, nil, []string{ModuleProxyNetwork}, "android")
	if err != nil {
		t.Fatalf("step1 phone push: %v", err)
	}
	deskCached, _, err := eng.ApplyPullPayload(SyncState{Settings: model.DefaultAppSettings()}, &cloudV1, []string{ModuleProxyNetwork}, "windows")
	if err != nil || deskCached.Settings.LocalDnsDomainSuffixes != "office.example.test" {
		t.Fatalf("step2 desk pull: %+v err=%v", deskCached.Settings.LocalDnsDomainSuffixes, err)
	}
	phoneCleared := SyncState{Settings: model.DefaultAppSettings()}
	phoneCleared.Settings.LocalDnsDomainSuffixes = ""
	cloudV2, _, err := eng.ComposePushPayload(phoneCleared, &cloudV1, []string{ModuleProxyNetwork}, "android")
	if err != nil {
		t.Fatalf("step3 phone clear push: %v", err)
	}
	// Step 4: Desktop STILL has stale "office.example.test" locally, edits TunMtu=1500, and pushes proxy_network!
	deskCached.Settings.TunMtu = 1500
	cloudV3, _, err := eng.ComposePushPayload(deskCached, &cloudV2, []string{ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("step4 desk push after phone clear: %v", err)
	}
	if cloudV3.SharedSettings.LocalDnsDomainSuffixes != "" {
		t.Fatalf("P1-07: Desktop resurrected Android-cleared localDnsDomainSuffixes: %q", cloudV3.SharedSettings.LocalDnsDomainSuffixes)
	}
	var netV3 proxyNetworkData
	if err := json.Unmarshal(cloudV3.Modules[ModuleProxyNetwork].Data, &netV3); err != nil {
		t.Fatalf("unmarshal cloudV3 proxy_network: %v", err)
	}
	if netV3.LocalDnsDomainSuffixes != nil && *netV3.LocalDnsDomainSuffixes != "" {
		t.Fatalf("P1-07: cloudV3 proxy_network resurrected suffix: %q", *netV3.LocalDnsDomainSuffixes)
	}

	// P2-01: Subscription-owned rule (originGroupId=7) hashes identically with profileId="" vs "default"
	subRuleA := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 1, Name: "R", Enabled: true, DomainSuffixes: "a.test", Outbound: "direct", OriginGroupId: 7, ProfileID: ""}},
	}
	subRuleB := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 99, Name: "R", Enabled: true, DomainSuffixes: "a.test", Outbound: "direct", OriginGroupId: 7, ProfileID: "default"}},
	}
	pA, _, _ := eng.ComposePushPayload(subRuleA, nil, []string{ModuleRouting}, "windows")
	pB, _, _ := eng.ComposePushPayload(subRuleB, nil, []string{ModuleRouting}, "android")
	if pA.Modules[ModuleRouting].Hash != pB.Modules[ModuleRouting].Hash {
		t.Fatalf("P2-01: subscription rule hash diverged: %s vs %s", pA.Modules[ModuleRouting].Hash, pB.Modules[ModuleRouting].Hash)
	}
}

func TestRound6RestrictedPolicyFalseWireGuardIdentityCorruptPushAndNonEmptyTruncT07T09ToT12(t *testing.T) {
	eng := DefaultEngine()
	subA := model.ProxyGroup{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}
	subB := model.ProxyGroup{ID: 8, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"}
	nodeA := model.ProxyProfile{ID: 10, GroupID: 7, Name: "A1", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "a.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"}}
	nodeB := model.ProxyProfile{ID: 20, GroupID: 8, Name: "B1", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"}}

	// T07: includeAllNodes=false with explicit sourceGroupIds=[7] loses sub 7 -> real topology.Compile emits ["block"]!
	localBefore := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subA, subB},
		Profiles: []model.ProxyProfile{nodeA, nodeB},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "Restricted", Type: "urltest", IncludeAllNodes: false, SourceGroupIds: []int64{7}, MemberRefs: []string{}, Selected: ""},
		},
	}
	remoteOnlyB, _, err := eng.ComposePushPayload(SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subB},
		Profiles: []model.ProxyProfile{nodeB},
	}, nil, []string{ModuleSubscriptions}, "android")
	if err != nil {
		t.Fatalf("compose remoteOnlyB: %v", err)
	}
	afterPull, _, err := eng.ApplyPullPayload(localBefore, &remoteOnlyB, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("pull remoteOnlyB: %v", err)
	}
	pg := afterPull.PolicyGroups[0]
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:     nodeB.ID,
		ActiveGroupID:       subB.ID,
		OutboundMode:        "RULE",
		PolicyGroupsEnabled: true,
		Profiles: []topology.ProfileInput{{
			ID: nodeB.ID, GroupID: nodeB.GroupID, Name: nodeB.Name,
			Config: topology.ProxyConfig{Protocol: "VLESS", Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"},
		}},
		PolicyGroups: []topology.PolicyGroupInput{{
			Tag:             pg.Tag,
			Type:            pg.Type,
			Selected:        pg.Selected,
			MemberRefs:      pg.MemberRefs,
			SourceGroupIds:  pg.SourceGroupIds,
			IncludeAllNodes: pg.IncludeAllNodes,
		}},
	})
	if err != nil {
		t.Fatalf("topology.Compile failed: %v", err)
	}
	var restrictedOutbounds []string
	for _, ob := range compiled.Outbounds {
		if ob["tag"] == "Restricted" {
			if list, ok := ob["outbounds"].([]string); ok {
				restrictedOutbounds = list
			}
		}
	}
	if !slices.Equal(restrictedOutbounds, []string{"block"}) {
		t.Fatalf("T07: expected Restricted(includeAllNodes=false) to compile fail-closed to [block], got %v", restrictedOutbounds)
	}

	// T09: WireGuard different wgPrivateKey / wgLocalAddresses + MASQUE + secret-less SOCKS5 across different subs MUST be rejected!
	crossG := buildPreservedGroupReconciliation([]model.ProxyGroup{subA}, []model.ProxyGroup{subB})
	wgA := model.ProxyProfile{
		ID: 10, GroupID: 7, Name: "WG-01", Protocol: model.ProtocolWireGuard,
		Config: model.ProxyConfig{
			Protocol: model.ProtocolWireGuard, Server: "wg.example.test", ServerPort: 51820,
			WgPeerPublicKey: "peer-shared", WgPrivateKey: "priv-A", WgLocalAddresses: []string{"10.0.0.2/32"},
			SourceProvider: "wgprov",
		},
	}
	wgB := model.ProxyProfile{
		ID: 20, GroupID: 8, Name: "WG-01", Protocol: model.ProtocolWireGuard,
		Config: model.ProxyConfig{
			Protocol: model.ProtocolWireGuard, Server: "wg.example.test", ServerPort: 51820,
			WgPeerPublicKey: "peer-shared", WgPrivateKey: "priv-B", WgLocalAddresses: []string{"10.0.0.3/32"},
			SourceProvider: "wgprov",
		},
	}
	if _, ok := buildPreservedNodeReconciliationWithGroups([]model.ProxyProfile{wgA}, []model.ProxyProfile{wgB}, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(10); ok {
		t.Fatalf("T09: WireGuard with different wgPrivateKey/wgLocalAddresses must NOT cross-match")
	}
	socksA := model.ProxyProfile{ID: 11, GroupID: 7, Name: "Socks-01", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "sk.example.test", ServerPort: 1080}}
	socksB := model.ProxyProfile{ID: 21, GroupID: 8, Name: "Socks-01", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "sk.example.test", ServerPort: 1080}}
	if _, ok := buildPreservedNodeReconciliationWithGroups([]model.ProxyProfile{socksA}, []model.ProxyProfile{socksB}, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(11); ok {
		t.Fatalf("T09: unauthenticated SOCKS5 across different subscriptions must NOT cross-match")
	}

	// T10: Corrupted remote routing `{itemCount: 5, data: {}}` MUST fail subscriptions-only push instead of laundering to valid empty!
	corruptRoutingRemote := remoteOnlyB
	corruptRoutingRemote.Modules = map[string]ModuleEnvelope{
		ModuleSubscriptions: remoteOnlyB.Modules[ModuleSubscriptions],
		ModuleRouting: {
			Version:   1,
			Scope:     ScopeShared,
			ItemCount: 5,
			Data:      json.RawMessage(`{}`),
		},
	}
	if _, _, err := eng.ComposePushPayload(localBefore, &corruptRoutingRemote, []string{ModuleSubscriptions}, "windows"); err == nil {
		t.Fatalf("T10: pushing subscriptions onto corrupted remote routing must fail instead of laundering into valid empty")
	}

	// T11: Non-empty truncated subscriptions (itemCount=100, profiles=1) MUST be rejected!
	truncOneRaw, _ := json.Marshal(subscriptionsData{
		Groups:   []model.ProxyGroup{subB},
		Profiles: []model.ProxyProfile{nodeB},
	})
	truncOneEnv := ModuleEnvelope{Version: 1, Scope: ScopeShared, ItemCount: 100, Data: truncOneRaw}
	if err := validateModuleStructure(ModuleSubscriptions, truncOneEnv); err == nil {
		t.Fatalf("T11: itemCount=100 with 1 profile must fail validation")
	}
	truncPayload := remoteOnlyB
	truncPayload.Modules = map[string]ModuleEnvelope{
		ModuleSubscriptions: truncOneEnv,
		ModuleRouting:       {Version: 1, Scope: ScopeShared, Data: json.RawMessage(`{"rules":[]}`)},
	}
	if canProjectV1(truncPayload.Modules) {
		t.Fatalf("T11: truncated subscriptions must disallow v1 projection")
	}
	if _, _, err := eng.ApplyPullPayload(localBefore, &truncPayload, []string{ModuleSubscriptions}, "windows"); err == nil {
		t.Fatalf("T11: pull of non-empty truncated subscriptions must fail")
	}

	// T12: groups=[] with profile referencing positive groupId=7 MUST be rejected!
	orphanRaw, _ := json.Marshal(subscriptionsData{
		Groups:   []model.ProxyGroup{},
		Profiles: []model.ProxyProfile{nodeA}, // GroupID = 7
	})
	orphanEnv := ModuleEnvelope{Version: 1, Scope: ScopeShared, ItemCount: 1, Data: orphanRaw}
	if err := validateModuleStructure(ModuleSubscriptions, orphanEnv); err == nil {
		t.Fatalf("T12: groups=[] with profile referencing positive groupId=7 must fail validation")
	}
	ungroupedNode := nodeA
	ungroupedNode.GroupID = 0
	ungroupedRaw, _ := json.Marshal(subscriptionsData{
		Groups:   []model.ProxyGroup{},
		Profiles: []model.ProxyProfile{ungroupedNode},
	})
	if err := validateModuleStructure(ModuleSubscriptions, ModuleEnvelope{Version: 1, Scope: ScopeShared, ItemCount: 1, Data: ungroupedRaw}); err != nil {
		t.Fatalf("T12: legacy ungrouped profile (groupId=0) with empty groups must remain valid, got %v", err)
	}
}

func TestRound7FullConfigSplitManualPgMieruDetourV1StrictAndGcmPanicT23ToT27AndT30(t *testing.T) {
	eng := DefaultEngine()
	subA := model.ProxyGroup{ID: 7, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}
	subB := model.ProxyGroup{ID: 8, Name: "SubB", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/b"}
	nodeA := model.ProxyProfile{ID: 10, GroupID: 7, Name: "A1", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "a.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"}}
	nodeB := model.ProxyProfile{ID: 20, GroupID: 8, Name: "B1", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"}}

	// T23: FULL_CONFIG subscription with finalOutbound="direct" pulled via subscriptions-only MUST demote
	// to NODES_ONLY until routing arrives, then subsequent routing-only pull restores exclusive rules + FULL_CONFIG!
	fcGroup := model.ProxyGroup{
		ID: 7, Name: "FullSub", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/full",
		ImportMode: "FULL_CONFIG", FinalOutbound: "direct",
	}
	remoteFull, _, err := eng.ComposePushPayload(SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{fcGroup},
		Profiles: []model.ProxyProfile{nodeA},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "ProxyTarget", Enabled: true, DomainSuffixes: "proxy.test", Outbound: "proxy", OriginGroupId: 7},
			{ID: 2, Name: "BlockAds", Enabled: true, DomainSuffixes: "ads.test", Outbound: "block", OriginGroupId: 7},
		},
	}, nil, []string{ModuleSubscriptions, ModuleRouting}, "android")
	if err != nil {
		t.Fatalf("compose remoteFull: %v", err)
	}
	freshLocal := SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{{ID: 99, Name: "Global", Enabled: true, DomainSuffixes: "global.test", Outbound: "proxy", OriginGroupId: 0}},
	}
	step1, _, err := eng.ApplyPullPayload(freshLocal, &remoteFull, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("T23 step1 subs-only pull: %v", err)
	}
	if len(step1.Groups) != 1 || step1.Groups[0].ImportMode != "NODES_ONLY" || step1.Groups[0].FinalOutbound != "" {
		t.Fatalf("T23 step1: unmatched FULL_CONFIG must demote to NODES_ONLY/empty finalOutbound, got %+v", step1.Groups)
	}
	step2, _, err := eng.ApplyPullPayload(step1, &remoteFull, []string{ModuleRouting}, "windows")
	if err != nil {
		t.Fatalf("T23 step2 routing-only pull: %v", err)
	}
	if step2.Groups[0].ImportMode != "FULL_CONFIG" || step2.Groups[0].FinalOutbound != "direct" {
		t.Fatalf("T23 step2: routing pull must activate FULL_CONFIG + direct, got %+v", step2.Groups[0])
	}
	subRulesCount := 0
	for _, r := range step2.Rules {
		if r.OriginGroupId == step2.Groups[0].ID {
			subRulesCount++
		}
	}
	if subRulesCount != 2 {
		t.Fatalf("T23 step2: expected 2 exclusive subscription rules restored, got %d (%+v)", subRulesCount, step2.Rules)
	}

	// T24: Pure manual policy group losing its last explicit member MUST compile fail-closed to ["block"]!
	manualBefore := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subA, subB},
		Profiles: []model.ProxyProfile{nodeA, nodeB},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "RestrictedManual", Type: "selector", IncludeAllNodes: false, SourceGroupIds: []int64{}, MemberRefs: []string{"node:10"}, Selected: "node:10"},
		},
	}
	remoteOnlyB, _, _ := eng.ComposePushPayload(SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{subB},
		Profiles: []model.ProxyProfile{nodeB},
	}, nil, []string{ModuleSubscriptions}, "android")
	afterManual, _, err := eng.ApplyPullPayload(manualBefore, &remoteOnlyB, []string{ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatalf("T24 pull: %v", err)
	}
	pg := afterManual.PolicyGroups[0]
	compiled, err := topology.Compile(topology.CompileRequest{
		ActiveProfileID:     nodeB.ID,
		ActiveGroupID:       subB.ID,
		OutboundMode:        "RULE",
		PolicyGroupsEnabled: true,
		Profiles: []topology.ProfileInput{{
			ID: nodeB.ID, GroupID: nodeB.GroupID, Name: nodeB.Name,
			Config: topology.ProxyConfig{Protocol: "VLESS", Server: "b.example.test", ServerPort: 443, UUID: "22222222-2222-2222-2222-222222222222"},
		}},
		PolicyGroups: []topology.PolicyGroupInput{{
			Tag: pg.Tag, Type: pg.Type, Selected: pg.Selected, MemberRefs: pg.MemberRefs,
			SourceGroupIds: pg.SourceGroupIds, IncludeAllNodes: pg.IncludeAllNodes,
		}},
	})
	if err != nil {
		t.Fatalf("T24 topology.Compile: %v", err)
	}
	var manualOutbounds []string
	for _, ob := range compiled.Outbounds {
		if ob["tag"] == "RestrictedManual" {
			if list, ok := ob["outbounds"].([]string); ok {
				manualOutbounds = list
			}
		}
	}
	if !slices.Equal(manualOutbounds, []string{"block"}) {
		t.Fatalf("T24: manual policy group losing last member must compile to [block], got %v", manualOutbounds)
	}

	// T25: Mieru different dialer identity + VLESS different resolved detourRef upstream identity rejected!
	crossG := buildPreservedGroupReconciliation([]model.ProxyGroup{subA}, []model.ProxyGroup{subB})
	mA := model.ProxyProfile{
		ID: 10, GroupID: 7, Name: "M-01", Protocol: model.ProtocolMieru,
		Config: model.ProxyConfig{
			Protocol: model.ProtocolMieru, Server: "m.example.test", ServerPort: 443, Username: "u", Password: "p",
			MieruDialerProtocol: "socks5", MieruDialerHost: "hop-a.test", MieruDialerPort: 1080, MieruDialerPassword: "pw-a",
		},
	}
	mB := model.ProxyProfile{
		ID: 20, GroupID: 8, Name: "M-01", Protocol: model.ProtocolMieru,
		Config: model.ProxyConfig{
			Protocol: model.ProtocolMieru, Server: "m.example.test", ServerPort: 443, Username: "u", Password: "p",
			MieruDialerProtocol: "socks5", MieruDialerHost: "hop-b.test", MieruDialerPort: 1080, MieruDialerPassword: "pw-b",
		},
	}
	if _, ok := buildPreservedNodeReconciliationWithGroups([]model.ProxyProfile{mA}, []model.ProxyProfile{mB}, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(10); ok {
		t.Fatalf("T25: Mieru different upstream dialer must NOT cross-match")
	}
	upA := model.ProxyProfile{ID: 5, GroupID: 7, Name: "UpA", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "up-a.test", ServerPort: 443, UUID: "u-a"}}
	upB := model.ProxyProfile{ID: 6, GroupID: 8, Name: "UpB", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "up-b.test", ServerPort: 443, UUID: "u-b"}}
	detA := model.ProxyProfile{ID: 15, GroupID: 7, Name: "Exit", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "exit.test", ServerPort: 443, UUID: "u-shared", DetourRef: "node:5"}}
	detB := model.ProxyProfile{ID: 25, GroupID: 8, Name: "Exit", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "exit.test", ServerPort: 443, UUID: "u-shared", DetourRef: "node:6"}}
	if _, ok := buildPreservedNodeReconciliationWithGroups([]model.ProxyProfile{upA, detA}, []model.ProxyProfile{upB, detB}, &crossG, []model.ProxyGroup{subA}, []model.ProxyGroup{subB}).reconcileProfileID(15); ok {
		t.Fatalf("T25: different resolved detourRef upstream identity must NOT cross-match")
	}

	// T26: Legacy v1 missing core fields `{"schemaVersion":1,"encrypted":false,"payload":{}}` rejected!
	if _, err := DecodeEnvelope([]byte(`{"schemaVersion":1,"encrypted":false,"payload":{}}`), ""); err == nil {
		t.Fatalf("T26: legacy v1 payload={} missing groups/profiles/rules must be rejected")
	}

	// T27: Duplicate rule IDs, duplicate policy group (tag, origin), invalid custom rule-set entry, empty proxy_network: {}!
	for _, bad := range []string{`{"rules":[{}]}`, `{"rules":[{"outbound":" "}]}`, `{"rules":[{"outbound":null}]}`} {
		if validateModuleStructure(ModuleRouting, ModuleEnvelope{Version: 1, Data: json.RawMessage(bad)}) == nil {
			t.Fatalf("missing routing target accepted: %s", bad)
		}
	}
	dupRuleRaw, _ := json.Marshal(routingData{Rules: []model.RoutingRule{{ID: 12, Name: "A", Outbound: "block"}, {ID: 12, Name: "B", Outbound: "direct"}}})
	if err := validateModuleStructure(ModuleRouting, ModuleEnvelope{Version: 1, ItemCount: 2, Data: dupRuleRaw}); err == nil {
		t.Fatalf("T27: duplicate rule IDs must fail validation")
	}
	dupPGRaw, _ := json.Marshal(policyGroupsData{PolicyGroups: []model.PolicyGroup{{Tag: "Auto", OriginGroupId: 0}, {Tag: "Auto", OriginGroupId: 0}}})
	if err := validateModuleStructure(ModulePolicyGroups, ModuleEnvelope{Version: 1, ItemCount: 2, Data: dupPGRaw}); err == nil {
		t.Fatalf("T27: duplicate policy group (tag, origin) must fail validation")
	}
	badRSRaw, _ := json.Marshal(customRuleSetsData{CustomRuleSets: []model.RuleSetEntry{{Tag: "", URL: "https://x.test/a.json"}}})
	if err := validateModuleStructure(ModuleCustomRuleSets, ModuleEnvelope{Version: 1, ItemCount: 1, Data: badRSRaw}); err == nil {
		t.Fatalf("T27: invalid custom rule-set tag must fail validation")
	}
	if err := validateModuleStructure(ModuleProxyNetwork, ModuleEnvelope{Version: 1, Data: json.RawMessage(`{}`)}); err == nil {
		t.Fatalf("T27: empty proxy_network {} must fail validation")
	}
	if err := validateModuleStructure(ModuleAppearance, ModuleEnvelope{Version: 1, Data: json.RawMessage(`{}`)}); err == nil {
		t.Fatalf("T27: empty appearance {} must fail validation")
	}
	if err := validateModuleStructure(ModulePerApp, ModuleEnvelope{Version: 1, Data: json.RawMessage(`{}`)}); err == nil {
		t.Fatalf("T27: empty per_app {} must fail validation")
	}

	// T30 (P1-13): Malformed encrypted backups (bad nonce length / bad salt / huge iterations) NEVER panic!
	for _, bad := range []string{
		`{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","nonce":"","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":120000}`,
		`{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","nonce":"AAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":120000}`,
		`{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"","nonce":"AAAAAAAAAAAAAAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":120000}`,
		`{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","nonce":"AAAAAAAAAAAAAAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":999999999}`,
	} {
		if _, err := DecodeEnvelope([]byte(bad), "secret"); err == nil {
			t.Fatalf("T30: malformed encrypted backup must return error without panicking: %s", bad)
		}
	}
}

func TestSyncRoutingOwnershipAcrossSplitTransfers(t *testing.T) {
	e := DefaultEngine()
	state := SyncState{Settings: model.DefaultAppSettings(), Groups: []model.ProxyGroup{{ID: 7, Name: "Main", Type: model.GroupSubscription, SubscriptionUrl: "https://example.test/sub", ImportMode: "FULL_CONFIG", FinalOutbound: "node:10"}},
		Profiles:     []model.ProxyProfile{{ID: 10, GroupID: 7, Name: "Exit", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "exit.example.test", ServerPort: 443, UUID: "exit"}}},
		Rules:        []model.RoutingRule{{ID: 3, OriginGroupId: 7, Enabled: true, Outbound: "block", Domains: "blocked.test"}},
		PolicyGroups: []model.PolicyGroup{{ID: 2, Tag: "Owned", OriginGroupId: 7, MemberRefs: []string{"node:10"}}}}
	push := func(st SyncState, prev *SyncPayload, mods ...string) *SyncPayload {
		p, _, err := e.ComposePushPayload(st, prev, mods, "android")
		if err != nil {
			t.Fatal(err)
		}
		return &p
	}
	pull := func(st SyncState, p *SyncPayload, mods ...string) SyncState {
		next, _, err := e.ApplyPullPayload(st, p, mods, "windows")
		if err != nil {
			t.Fatal(err)
		}
		return next
	}
	empty := SyncState{Settings: model.DefaultAppSettings()}
	old := push(empty, nil, ModuleRouting)
	direct := state
	direct.Groups = slices.Clone(state.Groups)
	direct.Groups[0].FinalOutbound = "direct"
	projection := push(direct, nil, ModuleSubscriptions)
	if g := projection.Groups[0]; g.ImportMode != "NODES_ONLY" || g.FinalOutbound != "" {
		t.Fatal("standalone final leaked to legacy projection")
	}
	split := push(direct, old, ModuleSubscriptions)
	got := pull(empty, split, ModuleSubscriptions, ModuleRouting)
	if got.Groups[0].ImportMode != "NODES_ONLY" || got.Groups[0].FinalOutbound != "" || split.Groups[0].FinalOutbound != "" {
		t.Fatal("unrelated routing activated direct")
	}
	full := push(state, nil, ModuleSubscriptions, ModuleRouting, ModulePolicyGroups)
	local := pull(empty, full, ModuleSubscriptions)
	relayed := pull(empty, push(local, nil, ModuleSubscriptions), ModuleSubscriptions)
	if !relayed.Groups[0].PendingSyncRouting || !local.Groups[0].PendingSyncRouting {
		t.Fatal("second-device export lost ownership or mutated local group")
	}

	local.Profiles[0].ID = 88
	local.Profiles = append(local.Profiles, model.ProxyProfile{ID: 10, GroupID: 7, Name: "Other", Config: model.ProxyConfig{Server: "other.example.test"}})
	upgraded := pull(local, full, ModuleRouting, ModulePolicyGroups)
	if upgraded.Groups[0].FinalOutbound != "node:88" || upgraded.Groups[0].PendingSyncRouting || len(upgraded.PolicyGroups) != 1 || upgraded.PolicyGroups[0].MemberRefs[0] != "node:88" {
		t.Fatalf("bad split upgrade: %+v", upgraded.Groups)
	}
	replacement := local
	replacement.Groups = slices.Clone(local.Groups)
	replacement.Groups[0].ImportMode = "FULL_CONFIG"
	refreshed := pull(state, push(replacement, nil, ModuleSubscriptions), ModuleSubscriptions)
	if refreshed.Groups[0].FinalOutbound != "node:88" {
		t.Fatal("local final did not follow its original node")
	}
	local.Groups[0].PendingSyncRouting = false
	if pull(local, full, ModuleRouting).Groups[0].ImportMode != "NODES_ONLY" {
		t.Fatal("user node-only choice overwritten")
	}
	direct.Rules = nil
	match := pull(empty, push(direct, nil, ModuleSubscriptions, ModuleRouting), ModuleSubscriptions, ModuleRouting)
	if match.Groups[0].FinalOutbound != "direct" {
		t.Fatal("intentional MATCH-only document lost its final")
	}
}

func TestTransitiveDetourReconciliation(t *testing.T) {
	p := func(id int64, host, via string) model.ProxyProfile {
		return model.ProxyProfile{ID: id, GroupID: 1, Name: host, Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: host, ServerPort: 443, UUID: host, DetourRef: via}}
	}
	old := []model.ProxyProfile{p(1, "a", "node:2"), p(2, "b", "node:3"), p(3, "c", "")}
	next := []model.ProxyProfile{p(4, "a", "node:5"), p(5, "b", "node:6"), p(6, "c", "")}
	if got := buildPreservedNodeReconciliation(old, next).confirmed[1]; got != 4 {
		t.Fatalf("renumbered chain lost: %d", got)
	}
	next[2] = p(6, "changed", "")
	if got := buildPreservedNodeReconciliation(old, next).confirmed[1]; got != 0 {
		t.Fatalf("changed leaf accepted: %d", got)
	}
}

func TestRejectUnsafeSyncDefaults(t *testing.T) {
	for id, data := range map[string]string{
		ModulePolicyGroups:  `{"policyGroups":[{"id":7,"tag":"A"},{"id":7,"tag":"B"}]}`,
		ModuleProxyNetwork:  `{"outboundMode":"RULE"}`,
		ModulePerApp:        `{"byPlatform":{"windows":{}}}`,
		ModuleSubscriptions: `{"profiles":[{}],"groups":[]}`,
		ModuleRouting:       `{"rules":[],"routingProfiles":[{"id":" "}]}`,
	} {
		if validateModuleStructure(id, ModuleEnvelope{Version: 1, Data: json.RawMessage(data)}) == nil {
			t.Errorf("accepted malformed %s", id)
		}
	}
	if _, err := DecodeEnvelope([]byte(`{"schemaVersion":1,"profileCount":2,"payload":{"groups":[],"profiles":[],"rules":[]}}`), ""); err == nil {
		t.Fatal("accepted truncated v1")
	}
	if _, _, err := DefaultEngine().ApplyPullPayload(SyncState{}, &SyncPayload{}, []string{"future-only"}, "windows"); err == nil {
		t.Fatal("unknown selection expanded to full pull")
	}
	for _, bad := range []string{"", "*", "W/\"v1\"", "\"a\",\"b\""} {
		if StrongETag(bad) {
			t.Fatalf("accepted ETag %q", bad)
		}
	}
	if !StrongETag("\"v1\"") {
		t.Fatal("valid ETag rejected")
	}
}

func TestWebDAVIdentityEncodingAndPropfindETagFallback(t *testing.T) {
	var sawIdentity bool
	var sawPropfindETag bool
	var putIfMatch string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.Method {
		case http.MethodGet:
			sawIdentity = strings.EqualFold(r.Header.Get("Accept-Encoding"), "identity")
			// Simulate a proxy/server that downgrades GET ETag to a weak validator.
			w.Header().Set("ETag", `W/"v1-weak"`)
			if r.Header.Get("If-Match") == "" {
				_, _ = w.Write([]byte("old"))
			} else if r.Header.Get("If-Match") == `"v1-strong"` {
				_, _ = w.Write([]byte("new"))
			} else {
				w.WriteHeader(412)
			}
		case "PROPFIND":
			body, _ := io.ReadAll(r.Body)
			if strings.Contains(string(body), "getetag") {
				sawPropfindETag = true
				w.Header().Set("Content-Type", "application/xml; charset=utf-8")
				w.WriteHeader(http.StatusMultiStatus)
				_, _ = w.Write([]byte(`<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>/other</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>"wrong"</D:getetag></D:prop></D:propstat></D:response><D:response><D:href>/dav/hacbox-sync-v1.json</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>&quot;v1-strong&quot;</D:getetag></D:prop></D:propstat></D:response></D:multistatus>`))
				return
			}
			w.WriteHeader(http.StatusMultiStatus)
		case "MKCOL":
			w.WriteHeader(http.StatusMethodNotAllowed)
		case http.MethodPut:
			putIfMatch = r.Header.Get("If-Match")
			if putIfMatch != `"v1-strong"` {
				w.WriteHeader(http.StatusPreconditionFailed)
				return
			}
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	client := NewHTTPClient(nil, 0)
	cfg := WebDAVConfig{BaseURL: srv.URL + "/dav", FileName: "hacbox-sync-v1.json"}
	fresh, etag, err := WebDAVDownloadWithETag(context.Background(), client, cfg)
	if string(fresh) != "new" {
		t.Fatalf("validator paired with stale body %q: %v", fresh, err)
	}
	if err != nil {
		t.Fatalf("download failed: %v", err)
	}
	if !sawIdentity {
		t.Fatal("expected WebDAV GET to request Accept-Encoding: identity")
	}
	if !sawPropfindETag || etag != `"v1-strong"` {
		t.Fatalf("expected PROPFIND strong ETag fallback, got saw=%v etag=%q", sawPropfindETag, etag)
	}
	if err := WebDAVUploadConditional(context.Background(), client, cfg, []byte(`{"schemaVersion":1}`), etag, false); err != nil {
		t.Fatalf("conditional upload with recovered strong ETag failed: %v", err)
	}
	if putIfMatch != `"v1-strong"` {
		t.Fatalf("unexpected If-Match header: %q", putIfMatch)
	}
}

func TestWeakDAVRejectsChangingVersionButAllowsPlainRead(t *testing.T) {
	for _, code := range []int{200, 412} {
		t.Run(fmt.Sprint(code), func(t *testing.T) {
			var probes atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method == "PROPFIND" {
					w.WriteHeader(207)
					fmt.Fprintf(w, `<multistatus xmlns="DAV:"><response><href>/snapshot.json</href><propstat><status>HTTP/1.1 200 OK</status><prop><getetag>"v%d"</getetag></prop></propstat></response></multistatus>`, probes.Add(1))
					return
				}
				if r.Header.Get("If-Match") != "" {
					w.WriteHeader(code)
				}
				_, _ = w.Write([]byte("body"))
			}))
			defer srv.Close()
			cfg := WebDAVConfig{BaseURL: srv.URL + "/snapshot.json"}
			if data, err := WebDAVDownload(t.Context(), srv.Client(), cfg); err != nil || string(data) != "body" || probes.Load() != 0 {
				t.Fatalf("read-only download: %q %v", data, err)
			}
			if _, tag, err := WebDAVDownloadWithETag(t.Context(), srv.Client(), cfg); !errors.Is(err, ErrRemoteConflict) || tag != "" {
				t.Fatalf("expected conflict, got %q %v", tag, err)
			}
		})
	}
}

func TestChainNodeCrossDeviceRenumberingReconciliation(t *testing.T) {
	manualOld := []model.ProxyGroup{{ID: 1, Name: "Manual", Type: model.GroupManual}}
	manualNew := []model.ProxyGroup{{ID: 1, Name: "Manual", Type: model.GroupManual}}
	makeHop := func(id int64, name, host, uuid string) model.ProxyProfile {
		return model.ProxyProfile{
			ID: id, GroupID: 1, Name: name, Protocol: model.ProtocolVLESS,
			Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: host, ServerPort: 443, UUID: uuid},
		}
	}
	makeChain := func(id int64, hops ...string) model.ProxyProfile {
		return model.ProxyProfile{
			ID: id, GroupID: 1, Name: "HK->JP Chain", Protocol: model.ProtocolChain,
			Config: model.ProxyConfig{Protocol: model.ProtocolChain, ChainHops: hops},
		}
	}

	oldProfiles := []model.ProxyProfile{
		makeHop(10, "HK", "hk.example.test", "uuid-hk"),
		makeHop(20, "JP", "jp.example.test", "uuid-jp"),
		makeChain(30, "node:10", "node:20"),
	}
	newProfiles := []model.ProxyProfile{
		makeHop(100, "HK", "hk.example.test", "uuid-hk"),
		makeHop(200, "JP", "jp.example.test", "uuid-jp"),
		makeChain(300, "node:100", "node:200"),
	}

	gRec := buildPreservedGroupReconciliation(manualOld, manualNew)
	nRec := buildPreservedNodeReconciliationWithGroups(oldProfiles, newProfiles, &gRec, manualOld, manualNew)
	if got, ok := nRec.reconcileProfileID(30); !ok || got != 300 {
		t.Fatalf("expected manual CHAIN node 30 -> 300 across renumbered hops, got %d (ok=%v)", got, ok)
	}
	oldMore := append(oldProfiles, makeChain(31, "node:20", "node:10"), makeChain(32, "node:30", "node:31"))
	swapped := append([]model.ProxyProfile{makeChain(310, "node:200", "node:100"), makeChain(320, "node:300", "node:310")}, newProfiles...)
	pairs := buildPreservedNodeReconciliationWithGroups(oldMore, swapped, &gRec, manualOld, manualNew)
	for id, want := range map[int64]int64{30: 300, 31: 310, 32: 320} {
		if got, ok := pairs.reconcileProfileID(id); !ok || got != want {
			t.Fatalf("reordered CHAIN %d: %d, want %d", id, got, want)
		}
	}
	if pairs.reconcileRuleOutbound("node:30") != "node:300" {
		t.Fatal("lost route to chain")
	}

	// Changing a hop's server/account must still invalidate the dependent CHAIN node.
	mutatedProfiles := []model.ProxyProfile{
		makeHop(100, "HK", "hk.example.test", "uuid-hk"),
		makeHop(200, "JP", "evil.example.test", "uuid-evil"),
		makeChain(300, "node:100", "node:200"),
	}
	nRecBad := buildPreservedNodeReconciliationWithGroups(oldProfiles, mutatedProfiles, &gRec, manualOld, manualNew)
	if got, ok := nRecBad.reconcileProfileID(30); ok {
		t.Fatalf("expected CHAIN node with mutated hop to be rejected, got %d", got)
	}
}

func TestPerAppPullIgnoresLegacyForeignPlatformSlice(t *testing.T) {
	payload := &SyncPayload{
		SchemaVersion: 0,
		EngineVersion: EngineVersion,
		Modules: map[string]ModuleEnvelope{
			ModulePerApp: {
				Version: 1,
				Scope:   ScopePlatform,
				Data:    json.RawMessage(`{"byPlatform":{"android":{},"windows":{"perAppEnabled":true,"perAppBypassMode":false,"perAppEntries":[],"tunAppBundles":["foo.exe"]}}}`),
			},
		},
	}
	local := SyncState{Settings: model.DefaultAppSettings()}
	next, applied, err := DefaultEngine().ApplyPullPayload(local, payload, []string{ModulePerApp}, "windows")
	if err != nil {
		t.Fatalf("expected windows pull to succeed despite legacy android slice: %v", err)
	}
	if !slices.Contains(applied, ModulePerApp) || !next.Settings.PerAppEnabled || next.Settings.PerAppBypassMode {
		t.Fatalf("expected windows per-app slice applied, got applied=%v enabled=%v bypass=%v", applied, next.Settings.PerAppEnabled, next.Settings.PerAppBypassMode)
	}
	if _, _, err := DefaultEngine().ApplyPullPayload(local, payload, []string{ModulePerApp}, "android"); err == nil {
		t.Fatal("expected android pull to reject invalid android per-app slice")
	}
}

type redirectProxyDialer struct {
	targetAddr string
}

func (d redirectProxyDialer) DialContext(ctx context.Context, network string, _ M.Socksaddr) (net.Conn, error) {
	var dialer net.Dialer
	return dialer.DialContext(ctx, network, d.targetAddr)
}

func (d redirectProxyDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("udp unsupported in test")
}

func TestProxyFallbackPreservesConflictAndAuthErrors(t *testing.T) {
	// Allocate and immediately close a local port so direct dial fails deterministically with connection refused.
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	deadAddr := deadLn.Addr().String()
	_ = deadLn.Close()

	var mode atomic.Int32 // 0 = 412 conflict on conditional GET, 1 = 401 auth failure
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if mode.Load() == 1 {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if r.Method == "PROPFIND" {
			w.WriteHeader(http.StatusMultiStatus)
			_, _ = w.Write([]byte(`<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/hacbox-sync-v1.json</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>"v1"</D:getetag></D:prop></D:propstat></D:response></D:multistatus>`))
			return
		}
		if r.Method == http.MethodGet && r.Header.Get("If-Match") != "" {
			w.WriteHeader(http.StatusPreconditionFailed)
			return
		}
		if r.Method == http.MethodPut {
			w.WriteHeader(http.StatusPreconditionFailed)
			return
		}
		_, _ = w.Write([]byte("body"))
	}))
	defer srv.Close()

	proxyDialer := redirectProxyDialer{targetAddr: srv.Listener.Addr().String()}
	settings := model.DefaultAppSettings()
	settings.WebdavUrl = "http://" + deadAddr + "/dav"
	settings.SyncFileName = "hacbox-sync-v1.json"

	if _, _, err := DownloadRawWithMeta(context.Background(), &settings, proxyDialer); !errors.Is(err, ErrRemoteConflict) {
		t.Fatalf("expected ErrRemoteConflict via proxy fallback, got %v", err)
	}
	if err := UploadRawConditional(context.Background(), &settings, proxyDialer, []byte("{}"), `"v1"`, false); !errors.Is(err, ErrRemoteConflict) {
		t.Fatalf("expected upload ErrRemoteConflict via proxy fallback, got %v", err)
	}

	mode.Store(1)
	if _, _, err := DownloadRawWithMeta(context.Background(), &settings, proxyDialer); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("expected ErrAuthFailed via proxy fallback on download, got %v", err)
	}
	if err := UploadRawConditional(context.Background(), &settings, proxyDialer, []byte("{}"), `"v1"`, false); !errors.Is(err, ErrAuthFailed) {
		t.Fatalf("expected ErrAuthFailed via proxy fallback on upload, got %v", err)
	}
}

func TestExtractPropfindETagCanonicalURLMatching(t *testing.T) {
	fileURL := "https://dav.example.com:443/dav/%E5%90%8C%E6%AD%A5%201.json"
	cases := []struct {
		name string
		href string
		want string
	}{
		{"lowercase-percent", "/dav/%e5%90%8c%e6%ad%a5%201.json", `"v-low"`},
		{"unescaped-utf8-space", "/dav/同步 1.json", `"v-raw"`},
		{"default-port-omitted-host-case", "https://DAV.EXAMPLE.COM/dav/%E5%90%8C%E6%AD%A5%201.json", `"v-port"`},
		{"different-path-rejected", "/dav/other.json", ""},
		{"different-host-rejected", "https://evil.example.com/dav/%E5%90%8C%E6%AD%A5%201.json", ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			tag := tc.want
			if tag == "" {
				tag = `"should-not-match"`
			}
			xmlBody := fmt.Sprintf(`<D:multistatus xmlns:D="DAV:"><D:response><D:href>%s</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>%s</D:getetag></D:prop></D:propstat></D:response></D:multistatus>`, tc.href, tag)
			if got := extractPropfindETag([]byte(xmlBody), fileURL); got != tc.want {
				t.Fatalf("href=%q: got %q, want %q", tc.href, got, tc.want)
			}
		})
	}
}

func TestReconcileOverrideRuleReferences(t *testing.T) {
	r := preservedNodeReconciliation{confirmed: map[int64]int64{2: 3}}
	raw := `{"enabled":true,"prependRules":["DOMAIN-REGEX,node:2,node:2"],"appendRules":["MATCH,node:4"],"opaque":"node:2"}`
	next := r.reconcileOverrideJSON(raw)
	if !strings.Contains(next, "DOMAIN-REGEX,node:2,node:3") || !strings.Contains(next, "MATCH,REJECT") || !strings.Contains(next, `"opaque":"node:2"`) {
		t.Fatal(next)
	}
}

func TestDirtyDetectionIgnoresRuntimeTelemetryAndDetectsRealConfigChanges(t *testing.T) {
	eng := DefaultEngine()
	baseSettings := model.DefaultAppSettings()
	baseSettings.OutboundMode = "RULE"
	baseSettings.ProxySortMode = "DEFAULT"
	baseSettings.ProxyGridColumns = 2
	baseSettings.OverrideJson = `{"enabled":true,"appendRules":["DOMAIN,example.com,DIRECT"]}`
	baseSettings.PerAppEntries = []model.PerAppEntry{
		{ID: "app-b", Name: "B", ExecPath: `C:\B.exe`, MatchMode: model.MatchModeExactPath, Pattern: `C:\B.exe`, IconPath: `C:\cache\b1.png`, Enabled: true},
		{ID: "app-a", Name: "A", ExecPath: `C:\A.exe`, MatchMode: model.MatchModeExactPath, Pattern: `C:\A.exe`, IconPath: `C:\cache\a1.png`, Enabled: true},
	}

	base := SyncState{
		Settings: baseSettings,
		Groups: []model.ProxyGroup{
			{ID: 1, Name: "Airport", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a", AutoUpdate: true, AutoUpdateIntervalHr: 24, OrderIndex: 0},
			{ID: 2, Name: "Manual", Type: model.GroupManual, OrderIndex: 1},
		},
		Profiles: []model.ProxyProfile{
			{ID: 10, GroupID: 1, Name: "HK-01", Protocol: model.ProtocolVLESS, OrderIndex: 0, LatencyMs: -1, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "hk.example.test", ServerPort: 443, UUID: "uuid-hk"}},
			{ID: 11, GroupID: 2, Name: "Chain-Exit", Protocol: model.ProtocolTrojan, OrderIndex: 0, LatencyMs: -1, Config: model.ProxyConfig{Protocol: model.ProtocolTrojan, Server: "exit.example.test", ServerPort: 443, Password: "pw", DetourRef: "node:10"}},
		},
		PolicyGroups: []model.PolicyGroup{
			{ID: 1, Tag: "Auto", Type: "urltest", Selected: "node:10", IncludeAllNodes: true, SourceGroupIds: []int64{2, 1}},
		},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "DirectCN", Enabled: true, OrderIndex: 0, DomainSuffixes: "cn", Outbound: "direct"},
		},
		CustomRuleSets: []model.RuleSetEntry{
			{Tag: "my-list", Name: "MyList", SourceType: "REMOTE_URL", Format: "binary", URL: "https://example.test/list.srs", MirrorAware: true, AutoUpdateIntervalHr: 24, Ready: true, FileSizeBytes: 2048, LastUpdatedMs: 1000, LastError: "old timeout"},
		},
	}

	pushed, _, err := eng.ComposePushPayload(base, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatalf("compose base: %v", err)
	}
	// Export must strip runtime telemetry from subscriptions & custom_rulesets wire payloads.
	var exportedSubs subscriptionsData
	if err := json.Unmarshal(pushed.Modules[ModuleSubscriptions].Data, &exportedSubs); err != nil {
		t.Fatalf("decode exported subs: %v", err)
	}
	for _, p := range exportedSubs.Profiles {
		if p.LatencyMs != -1 || p.TxBytes != 0 || p.RxBytes != 0 || p.CreatedAt != 0 {
			t.Fatalf("exported profile leaked runtime telemetry: %+v", p)
		}
	}
	var exportedRS customRuleSetsData
	if err := json.Unmarshal(pushed.Modules[ModuleCustomRuleSets].Data, &exportedRS); err != nil {
		t.Fatalf("decode exported rulesets: %v", err)
	}
	if exportedRS.CustomRuleSets[0].Ready || exportedRS.CustomRuleSets[0].FileSizeBytes != 0 || exportedRS.CustomRuleSets[0].LastError != "" {
		t.Fatalf("exported ruleset leaked local cache state: %+v", exportedRS.CustomRuleSets[0])
	}

	rawEnv, err := EncodeEnvelope(pushed, "")
	if err != nil {
		t.Fatalf("encode: %v", err)
	}

	// Simulate typical daily usage: URLTest latency updates, traffic counters, policy group selection switch,
	// clicking "sort by latency", different desktop grid columns, toggling GLOBAL mode, reformatted override JSON,
	// subscription refresh bumping DB IDs (1->50, 2->60, 10->100, 11->110) + reordered slices + Android default drift,
	// different machine-local icon paths, and ruleset cache refresh timestamps.
	afterUsage := cloneSyncState(base)
	afterUsage.Settings.OutboundMode = "GLOBAL"
	afterUsage.Settings.ProxySortMode = "LATENCY"
	afterUsage.Settings.ProxyGridColumns = 4
	afterUsage.Settings.OverrideJson = "{\n  \"appendRules\": [\"DOMAIN,example.com,DIRECT\"],\n  \"enabled\": true\n}"
	afterUsage.Settings.PerAppEntries = []model.PerAppEntry{
		{ID: "app-a", Name: "A", ExecPath: `C:\A.exe`, MatchMode: model.MatchModeExactPath, Pattern: `C:\A.exe`, IconPath: `D:\other-cache\a9.png`, Enabled: true},
		{ID: "app-b", Name: "B", ExecPath: `C:\B.exe`, MatchMode: model.MatchModeExactPath, Pattern: `C:\B.exe`, IconPath: `D:\other-cache\b9.png`, Enabled: true},
	}
	afterUsage.Groups = []model.ProxyGroup{
		{ID: 60, Name: "Manual", Type: model.GroupManual, OrderIndex: 1, ImportMode: "NODES_ONLY", AutoUpdateIntervalHr: 24},
		{ID: 50, Name: "Airport", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a", AutoUpdate: true, AutoUpdateIntervalHr: 24, OrderIndex: 0, LastUpdatedMs: 999999, UploadBytes: 500, DownloadBytes: 9000, TotalBytes: 100000, ExpireMs: 1899999999},
	}
	afterUsage.Profiles = []model.ProxyProfile{
		// Reordered slice + bumped IDs + speed test latency/traffic + Android-style non-zero irrelevant defaults.
		{ID: 110, GroupID: 60, Name: "Chain-Exit", Protocol: model.ProtocolTrojan, OrderIndex: 0, LatencyMs: 42, TxBytes: 12345, RxBytes: 67890, CreatedAt: 88888, Config: model.ProxyConfig{
			Protocol: model.ProtocolTrojan, Server: "exit.example.test", ServerPort: 443, Password: "pw", DetourRef: "node:100",
			Method: "aes-256-gcm", Security: "auto", PacketEncoding: "xudp", Transport: "tcp", MuxProtocol: "h2mux", NaiveUot: true, CongestionControl: "bbr", UdpRelayMode: "native", WgLocalAddresses: []string{"10.0.0.2/32"}, WgMtu: 1280,
		}},
		{ID: 100, GroupID: 50, Name: "HK-01", Protocol: model.ProtocolVLESS, OrderIndex: 0, LatencyMs: 0, TxBytes: 999, RxBytes: 888, CreatedAt: 77777, Config: model.ProxyConfig{
			Protocol: model.ProtocolVLESS, Server: "hk.example.test", ServerPort: 443, UUID: "uuid-hk",
			Method: "aes-256-gcm", Security: "auto", PacketEncoding: "xudp", Transport: "tcp", MuxProtocol: "h2mux", NaiveUot: true, CongestionControl: "bbr", UdpRelayMode: "native", WgLocalAddresses: []string{"10.0.0.2/32"}, WgMtu: 1280,
		}},
	}
	afterUsage.PolicyGroups = []model.PolicyGroup{
		{ID: 77, Tag: "Auto", Type: "urltest", Selected: "node:110", IncludeAllNodes: true, SourceGroupIds: []int64{50, 60}, IntervalSec: 600, ToleranceMs: 50, IdleTimeoutSec: 1800},
	}
	afterUsage.CustomRuleSets = []model.RuleSetEntry{
		{Tag: "MY-LIST", Name: "MyList", SourceType: "REMOTE_URL", Format: "binary", URL: "https://example.test/list.srs", MirrorAware: true, AutoUpdateIntervalHr: 24, Ready: false, FileSizeBytes: 0, LastUpdatedMs: 999999, LastError: "dns failed"},
	}

	meta, err := eng.InspectWithLocal(rawEnv, "", afterUsage, "windows")
	if err != nil {
		t.Fatalf("inspect after usage: %v", err)
	}
	for _, m := range meta.Modules {
		if m.Changed {
			t.Fatalf("module %s falsely reported changed=true after runtime telemetry / speed test / sort / mode switch: %+v", m.ID, m)
		}
	}

	// Verify real declarative config edits still report changed=true on each affected module.
	realEdit := cloneSyncState(afterUsage)
	realEdit.Profiles[1].Config.UUID = "uuid-hk-v2"
	realEdit.PolicyGroups[0].IncludeRegex = "HK|SG"
	realEdit.Settings.RemoteDns = "https://8.8.8.8/dns-query"
	realEdit.Settings.ThemeMode = "DARK"
	realEdit.Settings.PerAppEntries[0].Enabled = false
	realEdit.CustomRuleSets[0].URL = "https://example.test/list-v2.srs"
	realEdit.Rules[0].Outbound = "proxy"

	metaEdit, err := eng.InspectWithLocal(rawEnv, "", realEdit, "windows")
	if err != nil {
		t.Fatalf("inspect after real edit: %v", err)
	}
	for _, m := range metaEdit.Modules {
		if !m.Changed {
			t.Fatalf("module %s missed real declarative config edit: %+v", m.ID, m)
		}
	}

	// Cross-platform subscriptions canonical hash vector (matches Android CloudSyncEngineTest byte-for-byte!).
	crossState := SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "MainSub", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/main", AutoUpdate: true}},
		Profiles: []model.ProxyProfile{{ID: 1, GroupID: 1, Name: "VLESS-HK", Protocol: model.ProtocolVLESS, OrderIndex: 0, Config: model.ProxyConfig{Server: "hk.example.test", ServerPort: 443, UUID: "11111111-2222-3333-4444-555555555555"}}},
	}
	crossHash := subscriptionsModule{}.LocalHash(crossState, "windows")
	if crossHash != "f732755c732e7a0d" {
		t.Fatalf("cross-platform subscriptions hash mismatch: got=%s want=f732755c732e7a0d", crossHash)
	}
}

func comparisonState(gid, id int64) SyncState {
	settings := model.DefaultAppSettings()
	settings.OutboundMode, settings.ProxyGridColumns, settings.ProxySortMode = "RULE", 2, "DEFAULT"
	ref := fmt.Sprintf("node:%d", id)
	settings.OverrideJson = fmt.Sprintf(`{"appendRules":["DOMAIN,example.test,%s"],"appendNodeGroups":[{"tag":"extra","memberRefs":["%s"]}]}`, ref, ref)
	return SyncState{
		Settings:     settings,
		Groups:       []model.ProxyGroup{{ID: gid, Type: model.GroupSubscription, Name: "S", SubscriptionUrl: "https://sub.example/test", LastUpdatedMs: 999, UploadBytes: 123, DownloadBytes: 456, TotalBytes: 9999, ExpireMs: 12345}},
		Profiles:     []model.ProxyProfile{{ID: id, GroupID: gid, Name: "N", Protocol: model.ProtocolNaive, Config: model.ProxyConfig{Protocol: model.ProtocolNaive, Server: "n.example", ServerPort: 443, Username: "u", Password: "p"}, LatencyMs: 35, TxBytes: 123, RxBytes: 456, CreatedAt: 889}},
		PolicyGroups: []model.PolicyGroup{{ID: 1, Tag: "Choice", Type: "selector", Selected: ref, MemberRefs: []string{ref, "direct"}, SourceGroupIds: []int64{gid}}},
		Rules:        []model.RoutingRule{{ID: 1, Name: "R", Enabled: true, DomainSuffixes: "example.test", Outbound: ref, ProfileID: "default"}},
	}
}

func TestRestoreKeepsDeviceStateAcrossRenumbering(t *testing.T) {
	eng := DefaultEngine()
	local, remote := comparisonState(50, 100), comparisonState(1, 10)
	remote.Settings.OutboundMode, remote.Settings.ProxyGridColumns, remote.Settings.ProxySortMode = "DIRECT", 4, "LATENCY_ASC"
	remote.PolicyGroups[0].Selected = "direct"
	remote.Settings.PerAppEntries = []model.PerAppEntry{{ID: "a", ExecPath: "/bin/tool", IconPath: "/cache/secret.png"}}
	remote.Settings.WinBridgeEntries = remote.Settings.PerAppEntries
	payload, _, err := eng.ComposePushPayload(remote, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatal(err)
	}
	raw, err := EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatal(err)
	}
	serialized, _ := json.Marshal(payload)
	if strings.Contains(string(serialized), "secret.png") || remote.Settings.PerAppEntries[0].IconPath == "" {
		t.Fatal("icon cache path leaked or input was mutated")
	}
	// Shared with CloudSyncEngineTest.restoreKeepsDeviceStateAcrossRenumbering.
	if got := payload.Modules[ModuleSubscriptions].Hash; got != "24a04d05481a4af2" {
		t.Fatalf("cross-platform Naive subscriptions hash mismatch: %s", got)
	}
	if !strings.Contains(string(payload.Modules[ModuleSubscriptions].Data), `"naiveUot":false`) {
		t.Fatal("an older Android reader would enable UoT")
	}
	inspect := func(input SyncState) map[string]bool {
		meta, err := eng.InspectWithLocal(raw, "", input, "windows")
		if err != nil {
			t.Fatal(err)
		}
		changes := map[string]bool{}
		for _, m := range meta.Modules {
			if m.Compatible {
				changes[m.ID] = m.Changed
			}
		}
		return changes
	}
	changes := inspect(local)
	for _, id := range []string{ModuleSubscriptions, ModuleRouting, ModulePolicyGroups, ModuleProxyNetwork, ModuleAppearance} {
		if v, ok := changes[id]; !ok || v {
			t.Errorf("spurious diff or missing module %s", id)
		}
	}
	edited := cloneSyncState(local)
	edited.Rules[0].Outbound = "direct"
	edited.PolicyGroups[0].MemberRefs = []string{"direct"}
	edited.Settings.OverrideJson = `{"appendRules":["DOMAIN,example.test,REJECT"]}`
	changes = inspect(edited)
	for _, id := range []string{ModuleRouting, ModulePolicyGroups, ModuleProxyNetwork} {
		if !changes[id] {
			t.Errorf("missed real change %s", id)
		}
	}
	for _, mods := range [][]string{AllModuleIDs, {ModuleProxyNetwork, ModuleAppearance, ModulePolicyGroups}, {ModuleSubscriptions}} {
		next, _, err := eng.ApplyPullPayload(local, &payload, mods, "windows")
		if err != nil {
			t.Fatal(err)
		}
		if next.Settings.OutboundMode != "RULE" || next.Settings.ProxyGridColumns != 2 || next.Settings.ProxySortMode != "DEFAULT" {
			t.Fatal("changed device preferences")
		}
		p, g := next.Profiles[0], next.Groups[0]
		if p.LatencyMs != 35 || p.TxBytes != 123 || p.RxBytes != 456 || p.CreatedAt != 889 || g.LastUpdatedMs != 999 || g.TotalBytes != 9999 || g.ExpireMs != 12345 || g.UploadBytes != 123 || g.DownloadBytes != 456 {
			t.Fatal("lost local measurements")
		}
		if next.PolicyGroups[0].Selected != fmt.Sprintf("node:%d", p.ID) {
			t.Errorf("lost selection %q", next.PolicyGroups[0].Selected)
		}
	}
	other := comparisonState(1, 10)
	other.Profiles[0].Config.Password = "different"
	next, _, err := eng.ApplyPullPayload(other, &payload, []string{ModuleSubscriptions}, "windows")
	if err != nil || next.Profiles[0].TxBytes != 0 || next.Profiles[0].LatencyMs != -1 {
		t.Fatal("reused measurements across accounts")
	}
}

func TestMasqueIdentityUsesEffectiveTransport(t *testing.T) {
	identity := func(network, uri string) string {
		return profileAccountSecret(model.ProxyProfile{Protocol: model.ProtocolMasque, Config: model.ProxyConfig{
			MasqueNetwork: network, MasqueUri: uri, MasquePrivateKey: "test-key",
		}})
	}
	defaultID := identity("", "")
	for _, alias := range []string{"h3", "http3", "quic"} {
		if identity(alias, "https://cloudflareaccess.com") != defaultID {
			t.Fatalf("explicit default %s lost local history", alias)
		}
	}
	if identity("http2", "") != identity("h2", "") || identity("h2", "") == defaultID {
		t.Fatal("H2 must be distinct from H3, including aliases")
	}
}

func TestCompareReferencesWithoutRestoreFallbacks(t *testing.T) {
	eng := DefaultEngine()
	check := func(name string, remote, local SyncState, changed bool) {
		t.Helper()
		payload, _, err := eng.ComposePushPayload(remote, nil, AllModuleIDs, "windows")
		if err != nil {
			t.Fatal(err)
		}
		raw, err := EncodeEnvelope(payload, "")
		if err != nil {
			t.Fatal(err)
		}
		meta, err := eng.InspectWithLocal(raw, "", local, "windows")
		if err != nil {
			t.Fatal(err)
		}
		for _, id := range []string{ModuleRouting, ModulePolicyGroups, ModuleProxyNetwork} {
			i := slices.IndexFunc(meta.Modules, func(m RemoteModuleInfo) bool { return m.ID == id })
			if i < 0 || !meta.Modules[i].Compatible || meta.Modules[i].Changed != changed {
				t.Errorf("%s: expected %s changed=%t", name, id, changed)
			}
		}
	}
	remote, local := comparisonState(1, 10), comparisonState(1, 10)
	local.Groups[0].SubscriptionUrl = "https://other.example/test"
	local.Profiles[0].Config.Server = "other.example"
	local.Profiles[0].Name = "other"
	check("same IDs, different targets", remote, local, true)

	// A missing remote node must not be assigned the ID of a dangling local reference.
	local = comparisonState(50, 1)
	local.Profiles = nil
	check("local orphan", remote, local, true)

	remote.Rules[0].Outbound = "node:999"
	remote.PolicyGroups[0].MemberRefs = []string{"node:999", "direct"}
	remote.Settings.OverrideJson = `{"appendRules":["MATCH,node:999"]}`
	local = comparisonState(50, 100)
	local.Rules[0].Outbound = "proxy"
	local.PolicyGroups[0].MemberRefs = []string{"direct"}
	local.Settings.OverrideJson = `{"appendRules":["MATCH,REJECT"]}`
	check("orphan vs restore fallback", remote, local, true)

	remote.Rules[0].Outbound = "proxy"
	remote.PolicyGroups[0].MemberRefs = []string{"direct"}
	remote.PolicyGroups[0].SourceGroupIds = nil
	local.PolicyGroups[0].SourceGroupIds = nil
	remote.Settings.OverrideJson = local.Settings.OverrideJson
	local.Profiles = nil
	check("unreferenced changes", remote, local, false)

	// Comparing a backup with itself must preserve literal aliases and duplicates.
	remote.Settings.OverrideJson = `{"appendNodeGroups":[{"tag":"extra","memberRefs":["node_10","node_10"]}]}`
	check("identical override", remote, remote, false)
}

func TestRestoreKeepsRemoteChoiceWhenLocalChoiceIsInvalid(t *testing.T) {
	eng := DefaultEngine()
	remote := comparisonState(1, 10)
	remote.PolicyGroups[0].SourceGroupIds = nil
	payload, _, err := eng.ComposePushPayload(remote, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatal(err)
	}
	for _, selection := range []string{"", "node:999", "removed-group"} {
		local := comparisonState(50, 100)
		local.PolicyGroups[0].Selected = selection
		for _, ids := range [][]string{AllModuleIDs, {ModulePolicyGroups}} {
			next, _, err := eng.ApplyPullPayload(local, &payload, ids, "windows")
			if err != nil {
				t.Fatal(err)
			}
			if got, want := next.PolicyGroups[0].Selected, fmt.Sprintf("node:%d", next.Profiles[0].ID); got != want {
				t.Errorf("local %q: got %q, want %q", selection, got, want)
			}
		}
	}
}

func TestRestoreDynamicChoiceUsesTargetFilters(t *testing.T) {
	eng := DefaultEngine()
	for _, filter := range []string{"^N$", "^other$"} {
		remote, local := comparisonState(1, 10), comparisonState(50, 100)
		pg := &remote.PolicyGroups[0]
		pg.MemberRefs, pg.Selected, pg.IncludeRegex = []string{"block"}, "block", filter
		payload, _, err := eng.ComposePushPayload(remote, nil, AllModuleIDs, "windows")
		if err != nil {
			t.Fatal(err)
		}
		for _, ids := range [][]string{AllModuleIDs, {ModulePolicyGroups}} {
			next, _, err := eng.ApplyPullPayload(local, &payload, ids, "windows")
			if err != nil {
				t.Fatal(err)
			}
			want := "block"
			if filter == "^N$" {
				want = fmt.Sprintf("node:%d", next.Profiles[0].ID)
			}
			if got := next.PolicyGroups[0].Selected; got != want {
				t.Errorf("filter %s: got %q, want %q", filter, got, want)
			}
		}
	}
}

func TestClashNaiveSubscriptionDigest(t *testing.T) {
	const yaml = "proxies:\n  - {name: N, type: naive, server: n.example, port: 443, username: u, password: p, insecure-concurrency: 3, udp: true, udp-over-tcp: true}"
	items := parser.ParseSubscriptionContent(yaml)
	if len(items) != 1 {
		t.Fatal("missing Naive profile")
	}
	state := comparisonState(1, 10)
	state.Profiles[0].Config = items[0].Config
	// Same vector as CloudSyncEngineTest.clashNaiveSubscriptionDigest.
	const want = "9b9732959d698e1a"
	digest := func() string { return subscriptionsModule{}.LocalHash(state, "windows") }
	if got := digest(); got != want {
		t.Fatalf("Clash Naive subscription digest: got %s, want %s", got, want)
	}
	state.Profiles[0].Config.Sni = "n.example"
	if digest() != want {
		t.Fatal("explicit default SNI should not change the digest")
	}
	state.Profiles[0].Config.Sni = "other.example"
	if digest() == want {
		t.Fatal("custom SNI did not change the digest")
	}
}
