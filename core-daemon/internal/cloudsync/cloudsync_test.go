package cloudsync

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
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
		[]model.ProxyGroup{{ID: 1, Name: "SubA", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/a"}},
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
	if merged.OutboundMode != "GLOBAL" || merged.RemoteDns != "https://8.8.8.8/dns-query" {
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
