package rpc

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/cloudsync"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func TestHandleSyncPullPreFetchesCustomRuleSetsBeforeCommitAndRejectsConcurrentMutation(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	validJSONRuleSet := `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`
	var mu sync.Mutex
	var remoteBackup []byte
	fetchStarted := make(chan struct{}, 2)
	releaseFetch := make(chan struct{})
	blockFetch := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/dav/"):
			mu.Lock()
			data := append([]byte(nil), remoteBackup...)
			mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(data)
		case r.URL.Path == "/rs-new.json":
			mu.Lock()
			shouldBlock := blockFetch
			mu.Unlock()
			if shouldBlock {
				fetchStarted <- struct{}{}
				<-releaseFetch
			}
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(validJSONRuleSet))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	// Seed a valid local proxy node so buildAndCheckStagedRuntimeLocked succeeds if invoked.
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update webdav settings: %v", err)
	}

	// Build remote backup containing a brand-new custom rule-set + an enabled routing rule referencing it.
	rsEntry := model.RuleSetEntry{
		Tag:        "custom-sync-rs",
		Name:       "Custom Sync RS",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        srv.URL + "/rs-new.json",
	}
	remoteState := cloudsync.SyncState{
		Settings:       model.DefaultAppSettings(),
		CustomRuleSets: []model.RuleSetEntry{rsEntry},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "Use Custom RS", Enabled: true, RuleSets: "custom-sync-rs", Outbound: "direct", ProfileID: model.DefaultRoutingProfileID},
		},
	}
	payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		remoteState,
		nil,
		[]string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets},
		"windows",
	)
	if err != nil {
		t.Fatalf("compose payload: %v", err)
	}
	encoded, err := cloudsync.EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatalf("encode envelope: %v", err)
	}
	mu.Lock()
	remoteBackup = encoded
	mu.Unlock()

	// P1-06: Pull routing + custom_rulesets together — custom-sync-rs MUST be fetched & published
	// atomically with the pull so local file is immediately Ready and store records Ready=true.
	res, err := s.handleSyncPull([]string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets})
	if err != nil {
		t.Fatalf("handleSyncPull failed: %v", err)
	}
	if _, ready := s.rules.LocalFileInfo("custom-sync-rs", "source"); !ready {
		t.Fatalf("expected custom-sync-rs file ready immediately after handleSyncPull")
	}
	saved := s.store.CustomRuleSets()
	if len(saved) != 1 || saved[0].Tag != "custom-sync-rs" || !saved[0].Ready {
		t.Fatalf("expected saved ready custom rule-set, got %+v", saved)
	}
	if m, ok := res.(map[string]any); !ok || len(m["failedRuleSets"].([]string)) != 0 {
		t.Fatalf("unexpected failedRuleSets: %+v", res)
	}

	// P1-07: If the user concurrently modifies custom rule-sets while handleSyncPull is downloading,
	// the stale sync pull MUST fail cleanly without overwriting the user's newer rule-set entry!
	_ = s.rules.DeleteLocalFile("custom-sync-rs")
	mu.Lock()
	blockFetch = true
	mu.Unlock()

	errCh := make(chan error, 1)
	go func() {
		_, pullErr := s.handleSyncPull([]string{cloudsync.ModuleCustomRuleSets})
		errCh <- pullErr
	}()

	<-fetchStarted
	userNewer := model.RuleSetEntry{
		Tag:        "custom-sync-rs",
		Name:       "User Edited Newer",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        srv.URL + "/user-newer.json",
	}
	if _, err := s.store.SaveCustomRuleSet(userNewer); err != nil {
		t.Fatalf("save user newer ruleset: %v", err)
	}
	close(releaseFetch)

	pullErr := <-errCh
	if pullErr == nil || !strings.Contains(pullErr.Error(), "modified concurrently") {
		t.Fatalf("expected concurrent modification rejection, got %v", pullErr)
	}
	after := s.store.CustomRuleSets()
	if len(after) != 1 || after[0].URL != userNewer.URL {
		t.Fatalf("stale sync pull clobbered user's newer custom rule-set: %+v", after)
	}
}

func TestHandleSyncPullStoppedCoreRequiredRuleSetFailureRollsBackLocalFile(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	validJSONRuleSet := `{"version":2,"rules":[{"domain_suffix":["orig.test"]}]}`
	var mu sync.Mutex
	var remoteBackup []byte

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/dav/"):
			mu.Lock()
			data := append([]byte(nil), remoteBackup...)
			mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(data)
		case r.URL.Path == "/rs-orig.json":
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(validJSONRuleSet))
		default:
			// Broken URL B returns 404!
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	// Seed a valid local proxy node + existing working custom rule-set A on disk.
	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Main", Type: model.GroupManual})
	if err != nil {
		t.Fatalf("create group: %v", err)
	}
	prof, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Node1",
		Protocol: model.ProtocolVLESS,
		Config:   model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "node1.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"},
	})
	if err != nil {
		t.Fatalf("create profile: %v", err)
	}
	origEntry := model.RuleSetEntry{
		Tag:        "critical-rs",
		Name:       "Critical RS",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        srv.URL + "/rs-orig.json",
	}
	downloadedOrig, err := s.rules.DownloadEntry(t.Context(), origEntry, "JSDELIVR_FIRST", 0)
	if err != nil {
		t.Fatalf("seed orig ruleset: %v", err)
	}
	if _, err := s.store.SaveCustomRuleSet(downloadedOrig); err != nil {
		t.Fatalf("save orig ruleset: %v", err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedGroupId = grp.ID
		st.SelectedProfileId = prof.ID
		st.OutboundMode = "RULE"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update settings: %v", err)
	}

	// Cloud updates `critical-rs` to broken URL B (404) + enabled BLOCK rule referencing `critical-rs`.
	brokenEntry := origEntry
	brokenEntry.URL = srv.URL + "/rs-broken-404.json"
	remoteState := cloudsync.SyncState{
		Settings:       model.DefaultAppSettings(),
		CustomRuleSets: []model.RuleSetEntry{brokenEntry},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "Block Critical", Enabled: true, RuleSets: "critical-rs", Outbound: "block", ProfileID: model.DefaultRoutingProfileID},
		},
	}
	payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		remoteState,
		nil,
		[]string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets},
		"windows",
	)
	if err != nil {
		t.Fatalf("compose payload: %v", err)
	}
	encoded, err := cloudsync.EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatalf("encode envelope: %v", err)
	}
	mu.Lock()
	remoteBackup = encoded
	mu.Unlock()

	// P1-08 & P1-09: Even while stopped, pulling a broken required rule-set MUST fail and roll back
	// BOTH store state AND the deleted original file A on disk!
	_, pullErr := s.handleSyncPull([]string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets})
	if pullErr == nil || !strings.Contains(pullErr.Error(), "missing required rule-set") {
		t.Fatalf("expected stopped-core pull to reject missing required rule-set, got %v", pullErr)
	}
	if _, ready := s.rules.LocalFileInfo("critical-rs", "source"); !ready {
		t.Fatalf("expected original critical-rs file rolled back and still ready on disk")
	}
	curRS := s.store.CustomRuleSets()
	if len(curRS) != 1 || curRS[0].URL != origEntry.URL {
		t.Fatalf("expected original store rule-set preserved on rollback, got %+v", curRS)
	}
}

func TestHandleSyncPullExplicitEmptyRulesSurviveAppearanceSyncAndRestartT05T06(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	var mu sync.Mutex
	var remoteBackup []byte
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		data := append([]byte(nil), remoteBackup...)
		mu.Unlock()
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(data)
	}))
	defer srv.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update webdav settings: %v", err)
	}

	// T05: Delete ALL local routing rules, then pull ONLY appearance -> rules MUST remain empty!
	for _, r := range s.store.Rules() {
		if err := s.store.DeleteRule(r.ID); err != nil {
			t.Fatalf("delete rule %d: %v", r.ID, err)
		}
	}
	if len(s.store.Rules()) != 0 {
		t.Fatalf("expected 0 rules after deleting all, got %d", len(s.store.Rules()))
	}
	appRemote := cloudsync.SyncState{Settings: model.DefaultAppSettings()}
	appRemote.Settings.ThemeMode = "DARK"
	appPayload, _, err := cloudsync.DefaultEngine().ComposePushPayload(appRemote, nil, []string{cloudsync.ModuleAppearance}, "android")
	if err != nil {
		t.Fatalf("compose appearance payload: %v", err)
	}
	encApp, err := cloudsync.EncodeEnvelope(appPayload, "")
	if err != nil {
		t.Fatalf("encode appearance payload: %v", err)
	}
	mu.Lock()
	remoteBackup = encApp
	mu.Unlock()

	if _, err := s.handleSyncPull([]string{cloudsync.ModuleAppearance}); err != nil {
		t.Fatalf("appearance-only pull failed: %v", err)
	}
	if len(s.store.Rules()) != 0 {
		t.Fatalf("T05: appearance-only sync resurrected %d default routing rules!", len(s.store.Rules()))
	}

	// T06: Explicitly restore `rules: []` via routing sync and reopen store from disk (simulated restart) -> STILL 0 rules!
	if _, err := s.store.ResetDefaultRules(model.DefaultRoutingProfileID); err != nil {
		t.Fatalf("re-seed default rules before T06: %v", err)
	}
	emptyRoutingRemote := cloudsync.SyncState{
		Settings: model.DefaultAppSettings(),
		Rules:    []model.RoutingRule{},
	}
	emptyRoutingPayload, _, err := cloudsync.DefaultEngine().ComposePushPayload(emptyRoutingRemote, nil, []string{cloudsync.ModuleRouting}, "android")
	if err != nil {
		t.Fatalf("compose empty routing payload: %v", err)
	}
	encEmptyRouting, err := cloudsync.EncodeEnvelope(emptyRoutingPayload, "")
	if err != nil {
		t.Fatalf("encode empty routing payload: %v", err)
	}
	mu.Lock()
	remoteBackup = encEmptyRouting
	mu.Unlock()

	if _, err := s.handleSyncPull([]string{cloudsync.ModuleRouting}); err != nil {
		t.Fatalf("empty routing pull failed: %v", err)
	}
	if len(s.store.Rules()) != 0 {
		t.Fatalf("T06: explicit empty routing pull left %d rules", len(s.store.Rules()))
	}
	reopened, err := store.Open(s.dataDir)
	if err != nil {
		t.Fatalf("reopen store: %v", err)
	}
	if len(reopened.Rules()) != 0 {
		t.Fatalf("T06: restarting Desktop resurrected %d default routing rules!", len(reopened.Rules()))
	}

	// Legacy state file missing "rules" key entirely still initializes default rules safely:
	legacyDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(legacyDir, "hacbox-state.json"), []byte(`{"version":1,"settings":{},"groups":[],"profiles":[]}`), 0o600); err != nil {
		t.Fatalf("write legacy state: %v", err)
	}
	legacyStore, err := store.Open(legacyDir)
	if err != nil {
		t.Fatalf("open legacy store: %v", err)
	}
	if len(legacyStore.Rules()) == 0 {
		t.Fatalf("expected legacy state without rules key to seed default rules")
	}
}

func TestHandleSyncPullRunningCoreRuleSetFailureRestoresCoreAndFilesT13(t *testing.T) {
	s := newTestRPCServer(t)
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		enable:   func(string, int, []string, string) error { return nil },
		disable:  func(string) error { return nil },
	}

	validJSONOrig := `{"version":2,"rules":[{"domain_suffix":["orig-running.test"]}]}`
	validJSONNew := `{"version":2,"rules":[{"domain_suffix":["new-running.test"]}]}`
	var mu sync.Mutex
	var remoteBackup []byte

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/dav/"):
			mu.Lock()
			data := append([]byte(nil), remoteBackup...)
			mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(data)
		case r.URL.Path == "/rs-orig.json":
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(validJSONOrig))
		case r.URL.Path == "/rs-new.json":
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(validJSONNew))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	// Pick a free mixed port so the real in-process sing-box core can start cleanly in test.
	probeLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("allocate free mixed port: %v", err)
	}
	freeMixedPort := probeLn.Addr().(*net.TCPAddr).Port
	_ = probeLn.Close()

	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Main", Type: model.GroupManual})
	if err != nil {
		t.Fatalf("create group: %v", err)
	}
	prof, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Node1",
		Protocol: model.ProtocolVLESS,
		Config:   model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "127.0.0.1", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"},
	})
	if err != nil {
		t.Fatalf("create profile: %v", err)
	}
	origEntry := model.RuleSetEntry{
		Tag:        "running-rs",
		Name:       "Running RS",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        srv.URL + "/rs-orig.json",
	}
	downloadedOrig, err := s.rules.DownloadEntry(t.Context(), origEntry, "JSDELIVR_FIRST", 0)
	if err != nil {
		t.Fatalf("seed orig ruleset: %v", err)
	}
	if _, err := s.store.SaveCustomRuleSet(downloadedOrig); err != nil {
		t.Fatalf("save orig ruleset: %v", err)
	}
	if _, err := s.store.SaveRule(model.RoutingRule{
		Name:      "Block Running RS",
		Enabled:   true,
		RuleSets:  "running-rs",
		Outbound:  "block",
		ProfileID: model.DefaultRoutingProfileID,
	}); err != nil {
		t.Fatalf("save initial rule: %v", err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedGroupId = grp.ID
		st.SelectedProfileId = prof.ID
		st.MixedPort = freeMixedPort
		st.OutboundMode = "RULE"
		st.PolicyGroupsEnabled = true
		st.AllowLan = false
		st.SystemProxyEnabled = false
		st.WinBridgeEnabled = false
		st.TunEnabled = false
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update settings: %v", err)
	}

	// Start the REAL sing-box core!
	if err := s.startCore(); err != nil {
		t.Fatalf("startCore failed: %v", err)
	}
	defer s.stopCore()
	if s.stateSnapshot().Status.State != model.StateRunning {
		t.Fatalf("expected core RUNNING before pull")
	}

	origPath := s.rules.ResolvePaths([]string{"running-rs"})["running-rs"]
	if origPath == "" {
		t.Fatalf("expected running-rs path to resolve")
	}
	origBytesBefore, err := os.ReadFile(origPath)
	if err != nil {
		t.Fatalf("read orig ruleset file: %v", err)
	}

	// Case 13A: Running core pulls broken 404 required rule-set -> pull fails, core stays RUNNING, original file intact!
	brokenEntry := origEntry
	brokenEntry.URL = srv.URL + "/rs-404.json"
	remoteBroken := cloudsync.SyncState{
		Settings:       model.DefaultAppSettings(),
		CustomRuleSets: []model.RuleSetEntry{brokenEntry},
		Rules: []model.RoutingRule{
			{ID: 1, Name: "Block Running RS", Enabled: true, RuleSets: "running-rs", Outbound: "block", ProfileID: model.DefaultRoutingProfileID},
		},
	}
	pBroken, _, err := cloudsync.DefaultEngine().ComposePushPayload(remoteBroken, nil, []string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets}, "windows")
	if err != nil {
		t.Fatalf("compose broken payload: %v", err)
	}
	encBroken, err := cloudsync.EncodeEnvelope(pBroken, "")
	if err != nil {
		t.Fatalf("encode broken payload: %v", err)
	}
	mu.Lock()
	remoteBackup = encBroken
	mu.Unlock()

	if _, err := s.handleSyncPull([]string{cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets}); err == nil {
		t.Fatalf("T13A: expected running-core pull with missing required rule-set to fail")
	}
	if s.stateSnapshot().Status.State != model.StateRunning {
		t.Fatalf("T13A: expected core to remain RUNNING after rejected pull")
	}
	after13A, err := os.ReadFile(origPath)
	if err != nil || string(after13A) != string(origBytesBefore) {
		t.Fatalf("T13A: original running-rs.json was altered after failed pull: got %q", string(after13A))
	}

	// Case 13B: Running core pulls valid new rule-set B + override inbound on an externally occupied
	// port so static CheckConfig passes, rule-set B is published, and late core Start() fails ->
	// restoreCore() MUST restore original running-rs.json byte-for-byte AND restart original core!
	busyLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen busy port: %v", err)
	}
	defer busyLn.Close()
	busyPort := busyLn.Addr().(*net.TCPAddr).Port
	patchBytes, _ := json.Marshal(map[string]any{
		"inbounds": []map[string]any{{
			"type":        "socks",
			"tag":         "busy-sync-socks",
			"listen":      "127.0.0.1",
			"listen_port": busyPort,
		}},
	})
	ovBytes, _ := json.Marshal(map[string]any{"enabled": true, "jsonMergePatch": string(patchBytes)})

	newEntry := origEntry
	newEntry.URL = srv.URL + "/rs-new.json"
	remoteLateFail := cloudsync.SyncState{
		Settings:       model.DefaultAppSettings(),
		CustomRuleSets: []model.RuleSetEntry{newEntry},
	}
	remoteLateFail.Settings.OverrideJson = string(ovBytes)
	pLateFail, _, err := cloudsync.DefaultEngine().ComposePushPayload(remoteLateFail, nil, []string{cloudsync.ModuleCustomRuleSets, cloudsync.ModuleProxyNetwork}, "windows")
	if err != nil {
		t.Fatalf("compose late-fail payload: %v", err)
	}
	encLateFail, err := cloudsync.EncodeEnvelope(pLateFail, "")
	if err != nil {
		t.Fatalf("encode late-fail payload: %v", err)
	}
	mu.Lock()
	remoteBackup = encLateFail
	mu.Unlock()

	if _, err := s.handleSyncPull([]string{cloudsync.ModuleCustomRuleSets, cloudsync.ModuleProxyNetwork}); err == nil {
		t.Fatalf("T13B: expected running-core pull with occupied override port to fail and roll back")
	}
	if !s.engine.IsRunning() || s.stateSnapshot().Status.State != model.StateRunning {
		t.Fatalf("T13B: expected previous running core restored cleanly after late start failure, got %s", s.stateSnapshot().Status.State)
	}
	after13B, err := os.ReadFile(origPath)
	if err != nil || string(after13B) != string(origBytesBefore) {
		t.Fatalf("T13B: original running-rs.json must be restored byte-for-byte, got %q", string(after13B))
	}
	curRS := s.store.CustomRuleSets()
	if len(curRS) != 1 || curRS[0].URL != origEntry.URL {
		t.Fatalf("T13B: store must retain original rule-set URL on rollback, got %+v", curRS)
	}
}

func TestRound7LegacyNullRulesUpgradeCrashJournalRecoveryAndConcurrentETagPushT22T28T29(t *testing.T) {
	// T22: Exact 578cd13 state file with `"rules": null` (and NO `rulesInitialized`) MUST stay empty on upgrade!
	legacyNullDir := t.TempDir()
	if err := os.WriteFile(
		filepath.Join(legacyNullDir, "hacbox-state.json"),
		[]byte(`{"version":1,"settings":{"outboundMode":"RULE"},"groups":[{"id":1,"name":"Default","type":"MANUAL"}],"profiles":[],"rules":null}`),
		0o600,
	); err != nil {
		t.Fatalf("write legacy null-rules state: %v", err)
	}
	upgradedStore, err := store.Open(legacyNullDir)
	if err != nil {
		t.Fatalf("open upgraded store: %v", err)
	}
	if len(upgradedStore.Rules()) != 0 {
		t.Fatalf("T22: upgrading 578cd13 rules:null state resurrected %d default routing rules!", len(upgradedStore.Rules()))
	}

	// T28: Desktop WAL journal crash recovery — publish file B to disk, simulate SIGKILL BEFORE Store commits,
	// restart NewServer -> original file A is restored byte-for-byte! Also verify post-commit SIGKILL keeps B!
	crashDir := t.TempDir()
	srvA, err := NewServer(crashDir, "", "")
	if err != nil {
		t.Fatalf("NewServer initial: %v", err)
	}
	origContent := `{"version":2,"rules":[{"domain_suffix":["desktop-orig-a.test"]}]}`
	newContent := `{"version":2,"rules":[{"domain_suffix":["desktop-new-b.test"]}]}`
	if err := srvA.rules.RestoreLocalFiles(engine.RuleSetFileBackup{
		Tag:      "crash-rs",
		HasJson:  true,
		JsonData: []byte(origContent),
	}); err != nil {
		t.Fatalf("seed crash-rs A: %v", err)
	}
	// Begin batch publish writing B + `.publish-journal.json`, then drop handle without committing Store (SIGKILL!):
	if _, err := srvA.rules.BeginBatchPublish(
		"tx-crash-pre",
		map[string]engine.RuleSetFileBackup{
			"crash-rs": {Tag: "crash-rs", HasJson: true, JsonData: []byte(newContent)},
		},
		nil,
		nil,
	); err != nil {
		t.Fatalf("BeginBatchPublish pre-crash: %v", err)
	}
	rsPath := srvA.rules.ResolvePaths([]string{"crash-rs"})["crash-rs"]
	midBytes, _ := os.ReadFile(rsPath)
	if string(midBytes) != newContent {
		t.Fatalf("expected file B on disk before simulated SIGKILL")
	}
	// Restart daemon via NewServer (Store does NOT have tx-crash-pre):
	srvB, err := NewServer(crashDir, "", "")
	if err != nil {
		t.Fatalf("NewServer after pre-commit crash: %v", err)
	}
	recoveredPre, err := os.ReadFile(rsPath)
	if err != nil || string(recoveredPre) != origContent {
		t.Fatalf("T28 pre-commit crash: expected file A restored byte-for-byte, got %q (err=%v)", string(recoveredPre), err)
	}
	// Now verify post-commit SIGKILL (Store DID persist `tx-crash-post` before kill) preserves B & cleans journal:
	if _, err := srvB.rules.BeginBatchPublish(
		"tx-crash-post",
		map[string]engine.RuleSetFileBackup{
			"crash-rs": {Tag: "crash-rs", HasJson: true, JsonData: []byte(newContent)},
		},
		nil,
		nil,
	); err != nil {
		t.Fatalf("BeginBatchPublish post-crash: %v", err)
	}
	if err := srvB.store.ReplaceSyncedStateWithTx(
		srvB.store.Settings(), srvB.store.Groups(), srvB.store.Profiles(),
		srvB.store.Rules(), srvB.store.PolicyGroups(), srvB.store.RoutingProfiles(), srvB.store.CustomRuleSets(),
		"tx-crash-post",
	); err != nil {
		t.Fatalf("commit store with tx-crash-post: %v", err)
	}
	if _, err := NewServer(crashDir, "", ""); err != nil {
		t.Fatalf("NewServer after post-commit crash: %v", err)
	}
	recoveredPost, err := os.ReadFile(rsPath)
	if err != nil || string(recoveredPost) != newContent {
		t.Fatalf("T28 post-commit crash: expected file B kept, got %q (err=%v)", string(recoveredPost), err)
	}

	// T29: Real concurrent ETag WebDAV server — Desktop reads V0, Android pushes `subscriptions` -> V1,
	// Desktop pushes `appearance` with stale If-Match: V0 -> 412 -> Desktop re-downloads V1, merges
	// `appearance` onto V1, uploads V2 with If-Match: V1 -> V2 contains BOTH Android's subscriptions AND Desktop's appearance!
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	var mu sync.Mutex
	var remoteBody []byte
	remoteVer := 0
	currentETag := ""
	androidPushedDuringDesktop := false
	conflictCount := 0

	// Seed V0 on server:
	v0Payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		cloudsync.SyncState{Settings: model.DefaultAppSettings()},
		nil,
		[]string{cloudsync.ModuleAppearance},
		"windows",
	)
	if err != nil {
		t.Fatalf("compose V0: %v", err)
	}
	remoteBody, _ = cloudsync.EncodeEnvelope(v0Payload, "")
	remoteVer = 1
	currentETag = `"v1"`

	// Build Android's concurrent V1 payload (adding a new subscription + node):
	androidGrp := model.ProxyGroup{ID: 77, Name: "AndroidSub", Type: model.GroupSubscription, SubscriptionUrl: "https://sub.example/android"}
	androidNode := model.ProxyProfile{ID: 777, GroupID: 77, Name: "Phone-SG", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "phone.example.test", ServerPort: 443, UUID: "77777777-7777-7777-7777-777777777777"}}
	v1Payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		cloudsync.SyncState{
			Settings: model.DefaultAppSettings(),
			Groups:   []model.ProxyGroup{androidGrp},
			Profiles: []model.ProxyProfile{androidNode},
		},
		&v0Payload,
		[]string{cloudsync.ModuleSubscriptions},
		"android",
	)
	if err != nil {
		t.Fatalf("compose V1: %v", err)
	}
	v1Encoded, _ := cloudsync.EncodeEnvelope(v1Payload, "")

	davSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch r.Method {
		case "MKCOL":
			w.WriteHeader(http.StatusCreated)
		case http.MethodGet:
			w.Header().Set("ETag", currentETag)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(remoteBody)
			// Simulate Android winning the race right after Desktop's FIRST GET!
			if !androidPushedDuringDesktop {
				androidPushedDuringDesktop = true
				remoteBody = append([]byte(nil), v1Encoded...)
				remoteVer++
				currentETag = fmt.Sprintf(`"v%d"`, remoteVer)
			}
		case http.MethodPut:
			body, _ := io.ReadAll(r.Body)
			ifMatch := strings.TrimSpace(r.Header.Get("If-Match"))
			if ifMatch != "" && ifMatch != currentETag {
				conflictCount++
				w.WriteHeader(http.StatusPreconditionFailed)
				return
			}
			remoteBody = body
			remoteVer++
			currentETag = fmt.Sprintf(`"v%d"`, remoteVer)
			w.Header().Set("ETag", currentETag)
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusMethodNotAllowed)
		}
	}))
	defer davSrv.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.ThemeMode = "DARK"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = davSrv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("configure webdav: %v", err)
	}

	if _, err := s.handleSyncPush([]string{cloudsync.ModuleAppearance}); err != nil {
		t.Fatalf("T29: Desktop push with concurrent Android push should auto-merge on 412, got err=%v", err)
	}
	if conflictCount != 1 {
		t.Fatalf("T29: expected exactly 1 HTTP 412 conflict retry, got %d", conflictCount)
	}
	mu.Lock()
	finalRaw := append([]byte(nil), remoteBody...)
	mu.Unlock()
	finalPayload, err := cloudsync.DecodeEnvelope(finalRaw, "")
	if err != nil {
		t.Fatalf("T29 decode final V2: %v", err)
	}
	if len(finalPayload.Profiles) != 1 || finalPayload.Profiles[0].Name != "Phone-SG" {
		t.Fatalf("T29: Android's concurrent subscriptions push was LOST! got profiles=%+v", finalPayload.Profiles)
	}
	if finalPayload.SharedSettings.ThemeMode != "DARK" {
		t.Fatalf("T29: Desktop's appearance push was LOST! got theme=%q", finalPayload.SharedSettings.ThemeMode)
	}
}

func TestSyncJournalRestartCannotStealLivePublication(t *testing.T) {
	dir := t.TempDir()
	s, err := NewServer(dir, "", "")
	if err != nil {
		t.Fatal(err)
	}
	guard, err := s.rules.LockPublication()
	if err != nil {
		t.Fatal(err)
	}
	defer guard.Close()
	previous := engine.RuleSetFileBackup{Tag: "one", HasJson: true, JsonData: []byte("old")}
	if err := s.rules.RestoreLocalFiles(previous); err != nil {
		t.Fatal(err)
	}
	_, err = s.rules.BeginBatchPublish("in-flight", map[string]engine.RuleSetFileBackup{"one": {Tag: "one", HasJson: true, JsonData: []byte("new")}}, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := NewServer(dir, "", ""); err == nil {
		t.Fatal("another server recovered a live journal")
	}
	path := filepath.Join(dir, "rulesets", "one.json")
	if b, _ := os.ReadFile(path); string(b) != "new" {
		t.Fatalf("live file was changed: %q", b)
	}
	guard.Close()
	if _, err := NewServer(dir, "", ""); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(path); string(b) != "old" {
		t.Fatalf("abandoned WAL did not recover: %q", b)
	}
}

func TestSyncJournalRollbackCanRetryAfterPartialFailure(t *testing.T) {
	dir := t.TempDir()
	m := engine.NewRuleSetManager(dir, "")
	for _, tag := range []string{"a", "b"} {
		if err := m.RestoreLocalFiles(engine.RuleSetFileBackup{Tag: tag, HasJson: true, JsonData: []byte(tag)}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := m.BeginBatchPublish("partial", nil, []string{"a", "b"}, nil); err != nil {
		t.Fatal(err)
	}
	backup := filepath.Join(dir, "rulesets", "b.json.partial.bak")
	if err := os.Rename(backup, backup+".held"); err != nil {
		t.Fatal(err)
	}
	if _, err := m.RecoverPendingJournal(""); err == nil {
		t.Fatal("incomplete rollback reported success")
	}
	if err := os.Rename(backup+".held", backup); err != nil {
		t.Fatal(err)
	}
	if _, err := m.RecoverPendingJournal(""); err != nil {
		t.Fatal(err)
	}
	for _, tag := range []string{"a", "b"} {
		if raw, _ := os.ReadFile(filepath.Join(dir, "rulesets", tag+".json")); string(raw) != tag {
			t.Fatalf("lost %s", tag)
		}
	}
}

func TestHandleSyncPullStoppedCoreValidatesOverrideAndControllerConflicts(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	var mu sync.Mutex
	var remoteBackup []byte
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		data := append([]byte(nil), remoteBackup...)
		mu.Unlock()
		w.Header().Set("ETag", `"v1"`)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(data)
	}))
	defer srv.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.ExternalController.Enabled = true
		st.ExternalController.Host = "127.0.0.1"
		st.ExternalController.Port = 9090
		st.ExternalController.Secret = "test-controller-secret"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update settings: %v", err)
	}

	// Build remote payload whose custom inbound collides with local ExternalController port 9090.
	badSettings := model.DefaultAppSettings()
	badSettings.PolicyGroupsEnabled = true
	badSettings.OverrideJson = `{"enabled":true,"jsonMergePatch":"{\"inbounds\":[{\"type\":\"socks\",\"tag\":\"custom-in\",\"listen\":\"127.0.0.1\",\"listen_port\":9090}]}"}`
	remoteState := cloudsync.SyncState{Settings: badSettings}
	payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		remoteState,
		nil,
		[]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups},
		"android",
	)
	if err != nil {
		t.Fatalf("compose payload: %v", err)
	}
	encoded, err := cloudsync.EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatalf("encode envelope: %v", err)
	}
	mu.Lock()
	remoteBackup = encoded
	mu.Unlock()

	// Case 1: 0 nodes imported yet — stopped-core pull must still reject colliding override!
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups}); err == nil {
		t.Fatal("expected stopped-core pull with 0 nodes to reject controller-conflicting overrideJson")
	}
	if s.store.Settings().OverrideJson != "" {
		t.Fatalf("conflicting overrideJson leaked into store: %q", s.store.Settings().OverrideJson)
	}

	// The same invalid schema must fail both before and after the first import.
	badSchemaSettings := model.DefaultAppSettings()
	badSchemaSettings.PolicyGroupsEnabled = true
	badSchemaSettings.OverrideJson = `{"enabled":true,"jsonMergePatch":"{\"invalid_singbox_top_key\":true}"}`
	badSchemaPayload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		cloudsync.SyncState{Settings: badSchemaSettings},
		nil,
		[]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups},
		"android",
	)
	if err != nil {
		t.Fatalf("compose bad schema payload: %v", err)
	}
	badSchemaEncoded, err := cloudsync.EncodeEnvelope(badSchemaPayload, "")
	if err != nil {
		t.Fatalf("encode bad schema envelope: %v", err)
	}
	mu.Lock()
	remoteBackup = badSchemaEncoded
	mu.Unlock()
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups}); err == nil {
		t.Fatal("expected stopped-core pull to reject invalid sing-box schema overrideJson")
	}
	if s.store.Settings().OverrideJson != "" {
		t.Fatalf("invalid schema overrideJson leaked into store: %q", s.store.Settings().OverrideJson)
	}
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork}); err == nil || s.store.Settings().OverrideJson != "" {
		t.Fatal("proxy_network alone accepted invalid schema in empty store")
	}
	mu.Lock()
	remoteBackup = encoded
	mu.Unlock()

	// Case 2: With a valid node — stopped-core pull must run CheckConfigWithController and reject
	// BOTH controller port conflicts AND invalid sing-box schema fields!
	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Main", Type: model.GroupManual})
	if err != nil {
		t.Fatalf("create group: %v", err)
	}
	prof, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID: grp.ID, Name: "Node1", Protocol: model.ProtocolVLESS,
		Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "node1.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111"},
	})
	if err != nil {
		t.Fatalf("save profile: %v", err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedGroupId = grp.ID
		st.SelectedProfileId = prof.ID
	}); err != nil {
		t.Fatalf("select profile: %v", err)
	}
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups}); err == nil {
		t.Fatal("expected stopped-core pull with node to reject controller-conflicting overrideJson")
	}
	if s.store.Settings().OverrideJson != "" {
		t.Fatalf("conflicting overrideJson leaked into store with node: %q", s.store.Settings().OverrideJson)
	}

	// Case 3: With a valid node — overrideJson containing an unknown sing-box top-level field
	// passes JSON merge but MUST be rejected by CheckConfigWithController while stopped.
	mu.Lock()
	remoteBackup = badSchemaEncoded
	mu.Unlock()
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork, cloudsync.ModulePolicyGroups}); err == nil {
		t.Fatal("expected stopped-core pull to reject invalid sing-box schema overrideJson")
	}
	if s.store.Settings().OverrideJson != "" {
		t.Fatalf("invalid schema overrideJson leaked into store: %q", s.store.Settings().OverrideJson)
	}
}

func TestHandleSyncPullStoppedCoreAllowsValidOverrideWithZeroNodesAndDirectMode(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	validOverride := `{"enabled":true,"prependRules":["DOMAIN-SUFFIX,openai.com,PROXY","DOMAIN-SUFFIX,ai.example,AI"],"appendRules":["MATCH,PROXY"],"remoteDns":"https://1.1.1.1/dns-query"}`
	remoteSettings := model.DefaultAppSettings()
	remoteSettings.OutboundMode = "RULE"
	remoteSettings.PolicyGroupsEnabled = true
	remoteSettings.OverrideJson = validOverride
	payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(
		cloudsync.SyncState{Settings: remoteSettings},
		nil,
		[]string{cloudsync.ModuleProxyNetwork},
		"android",
	)
	if err != nil {
		t.Fatalf("compose payload: %v", err)
	}
	encoded, err := cloudsync.EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatalf("encode envelope: %v", err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("ETag", `"v1"`)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(encoded)
	}))
	defer srv.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = srv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatalf("update settings: %v", err)
	}

	// Zero-node fresh desktop pulling valid overrideJson (with PROXY rules & remoteDns) must succeed.
	if _, err := s.handleSyncPull([]string{cloudsync.ModuleProxyNetwork}); err != nil {
		t.Fatalf("expected stopped-core pull with 0 nodes to accept valid overrideJson: %v", err)
	}
	if s.store.Settings().OverrideJson != validOverride {
		t.Fatalf("valid overrideJson not persisted: got %q", s.store.Settings().OverrideJson)
	}

	// Explicit DIRECT mode with policyGroupsEnabled + valid overrideJson must also build valid sing-box config.
	directSt := s.store.Settings()
	directSt.OutboundMode = "DIRECT"
	directSt.PolicyGroupsEnabled = true
	built, err := s.buildRuntimeFromStore(s.store, -1, directSt, directSt.OverrideJson)
	if err != nil {
		t.Fatalf("buildRuntimeFromStore DIRECT with valid override failed: %v", err)
	}
	if built.PrimaryTag != "direct" {
		t.Fatalf("expected DIRECT primaryTag=direct, got %q", built.PrimaryTag)
	}
	if err := s.engine.CheckConfigWithController(built.ConfigJSON, directSt.ExternalController); err != nil {
		t.Fatalf("CheckConfigWithController DIRECT with valid override failed: %v", err)
	}
}

func TestSyncRejectsConcurrentOperationsBeforeNetwork(t *testing.T) {
	s := newTestRPCServer(t)
	s.syncMu.Lock()
	defer s.syncMu.Unlock()
	for _, op := range []func([]string) (any, error){s.handleSyncPush, s.handleSyncPull} {
		if _, err := op(nil); err != errSyncBusy {
			t.Fatalf("expected busy, got %v", err)
		}
	}
}

func TestRuleSetUpdateDoesNotHoldPublicationLockDuringFetch(t *testing.T) {
	for _, method := range []string{"agent/ruleset/update", "ruleset/save", "ruleset/update", "ruleset/updateAll"} {
		t.Run(method, func(t *testing.T) {
			if method == "ruleset/updateAll" {
				// Isolate the local test server from bundled upstream mirrors.
				previous := engine.BundledRuleSetTags
				engine.BundledRuleSetTags = nil
				defer func() { engine.BundledRuleSetTags = previous }()
			}
			s := newTestRPCServer(t)
			s.state = model.StateStopped

			validJSON := `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`
			fetchStarted := make(chan struct{}, 1)
			releaseFetch := make(chan struct{})
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				fetchStarted <- struct{}{}
				<-releaseFetch
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(http.StatusOK)
				_, _ = w.Write([]byte(validJSON))
			}))
			defer srv.Close()

			rs := model.RuleSetEntry{
				Tag:        "agent-slow-rs",
				Name:       "Agent Slow RS",
				SourceType: "REMOTE_URL",
				Format:     "source",
				URL:        srv.URL + "/slow.json",
			}
			if _, err := s.store.SaveCustomRuleSet(rs); err != nil {
				t.Fatalf("save custom ruleset: %v", err)
			}

			rawParams, _ := json.Marshal(map[string]any{"tag": "agent-slow-rs"})
			if method == "ruleset/save" {
				rawParams, _ = json.Marshal(rs)
			}
			done := make(chan error, 1)
			go func() {
				if method != "agent/ruleset/update" {
					_, e := s.dispatch(method, rawParams)
					done <- e
					return
				}
				_, rpcErr := s.agentRequest(nil, "agent/ruleset/update", rawParams)
				if rpcErr != nil {
					done <- fmt.Errorf("%s", rpcErr.Message)
					return
				}
				done <- nil
			}()

			<-fetchStarted
			// While network fetch is in flight, LockPublication MUST succeed immediately (not held across I/O).
			guard, err := s.rules.LockPublication()
			if err != nil {
				close(releaseFetch)
				t.Fatalf("expected publication lock to remain free during agent ruleset fetch: %v", err)
			}
			guard.Close()
			close(releaseFetch)

			if err := <-done; err != nil {
				t.Fatalf("agent/ruleset/update failed: %v", err)
			}
		})
	}
}

func TestRuntimeUsesSyncedDetourScope(t *testing.T) {
	s := newTestRPCServer(t)
	st := s.store.Settings()
	st.OutboundMode = "RULE"
	st.SelectedGroupId = 7
	st.SelectedProfileId = 10
	st.PolicyGroupsEnabled = false
	group := model.ProxyGroup{ID: 7, Name: "scope", Type: model.GroupSubscription, ImportMode: "NODES_ONLY", PendingSyncRouting: true}
	p := model.ProxyProfile{ID: 10, GroupID: 7, Name: "exit", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{Protocol: model.ProtocolVLESS, Server: "exit.example.test", ServerPort: 443, UUID: "11111111-1111-1111-1111-111111111111", DetourRef: "pg:Entry"}}
	global := model.PolicyGroup{ID: 1, Tag: "Entry", Type: "selector", MemberRefs: []string{"direct"}, Selected: "direct"}
	check := func(wantBlocked bool) {
		t.Helper()
		if err := s.store.ReplaceSyncedStateWithTx(st, []model.ProxyGroup{group}, []model.ProxyProfile{p}, nil, []model.PolicyGroup{global}, nil, nil, ""); err != nil {
			t.Fatal(err)
		}
		_, err := s.buildRuntimeFromStore(s.store, 10, st, "")
		if wantBlocked && (err == nil || !strings.Contains(err.Error(), "Entry")) {
			t.Fatalf("expected missing owned policy, got %v", err)
		}
		if !wantBlocked && err != nil {
			t.Fatalf("manual global reference should work: %v", err)
		}
	}
	check(true)
	group.PendingSyncRouting = false
	group.ImportMode = "FULL_CONFIG"
	check(true)
	group.Type = model.GroupManual
	group.ImportMode = "NODES_ONLY"
	check(false)
}

func TestSyncPushFallsBackGracefullyWithoutStrongETag(t *testing.T) {
	cases := []struct {
		name     string
		getETag  string
		propETag string
		propCode int
		condCode int
	}{
		{name: "no_etag", getETag: "", propETag: "", propCode: http.StatusMultiStatus},
		{name: "weak_etag", getETag: `W/"weak-v1"`, propETag: `W/"weak-v1"`, propCode: http.StatusMultiStatus},
		{name: "unquoted_etag", getETag: "bare-hash-123", propETag: "bare-hash-123", propCode: http.StatusMultiStatus},
		{name: "propfind_unsupported", getETag: "", propETag: "", propCode: http.StatusMethodNotAllowed},
		{name: "conditional_get_501", getETag: `W/"weak-v1"`, propETag: `"strong-v1"`, propCode: http.StatusMultiStatus, condCode: http.StatusNotImplemented},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := newTestRPCServer(t)

			var (
				mu            sync.Mutex
				remoteBody    []byte
				putCount      int
				secondIfMatch string
				firstIfNone   string
			)

			davSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				defer mu.Unlock()
				switch r.Method {
				case "PROPFIND":
					if tc.propCode != http.StatusMultiStatus {
						w.WriteHeader(tc.propCode)
						return
					}
					w.Header().Set("Content-Type", "application/xml; charset=utf-8")
					w.WriteHeader(http.StatusMultiStatus)
					if len(remoteBody) > 0 && tc.propETag != "" {
						_, _ = fmt.Fprintf(w, `<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/hacbox-sync-v1.json</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>%s</D:getetag></D:prop></D:propstat></D:response></D:multistatus>`, tc.propETag)
					} else {
						_, _ = w.Write([]byte(`<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"></D:multistatus>`))
					}
				case "MKCOL":
					w.WriteHeader(http.StatusMethodNotAllowed)
				case http.MethodGet:
					if len(remoteBody) == 0 {
						w.WriteHeader(http.StatusNotFound)
						return
					}
					if tc.condCode != 0 && r.Header.Get("If-Match") != "" {
						w.WriteHeader(tc.condCode)
						return
					}
					if tc.getETag != "" {
						w.Header().Set("ETag", tc.getETag)
					}
					w.WriteHeader(http.StatusOK)
					_, _ = w.Write(remoteBody)
				case http.MethodPut:
					putCount++
					if putCount == 1 {
						firstIfNone = r.Header.Get("If-None-Match")
					} else if putCount == 2 {
						secondIfMatch = r.Header.Get("If-Match")
					}
					body, _ := io.ReadAll(r.Body)
					remoteBody = body
					w.WriteHeader(http.StatusNoContent)
				default:
					w.WriteHeader(http.StatusMethodNotAllowed)
				}
			}))
			defer davSrv.Close()

			if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.ThemeMode = "LIGHT"
				st.SyncProvider = cloudsync.ProviderWebDAV
				st.WebdavUrl = davSrv.URL + "/dav/"
				st.SyncFileName = "hacbox-sync-v1.json"
			}); err != nil {
				t.Fatalf("configure webdav: %v", err)
			}

			// First push creates the backup with If-None-Match: *.
			if _, err := s.handleSyncPush([]string{cloudsync.ModuleAppearance}); err != nil {
				t.Fatalf("first push failed: %v", err)
			}
			if firstIfNone != "*" {
				t.Fatalf("expected first push If-None-Match=*, got %q", firstIfNone)
			}

			// Second push updates the existing backup without failing on missing/weak ETag.
			if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.ThemeMode = "DARK"
			}); err != nil {
				t.Fatalf("update theme: %v", err)
			}
			if _, err := s.handleSyncPush([]string{cloudsync.ModuleAppearance}); err != nil {
				t.Fatalf("second push without strong ETag must succeed via unconditional PUT, got: %v", err)
			}
			if secondIfMatch != "" {
				t.Fatalf("expected second push to omit If-Match when no strong ETag is available, got %q", secondIfMatch)
			}

			mu.Lock()
			finalRaw := append([]byte(nil), remoteBody...)
			mu.Unlock()
			finalPayload, err := cloudsync.DecodeEnvelope(finalRaw, "")
			if err != nil {
				t.Fatalf("decode final backup: %v", err)
			}
			if finalPayload.SharedSettings.ThemeMode != "DARK" {
				t.Fatalf("expected merged ThemeMode=DARK, got %q", finalPayload.SharedSettings.ThemeMode)
			}
		})
	}
}

func TestWebDAVMKCOL403And501FallBackToPropfind(t *testing.T) {
	for _, mkcolStatus := range []int{http.StatusForbidden, http.StatusNotImplemented} {
		t.Run(fmt.Sprintf("MKCOL_%d", mkcolStatus), func(t *testing.T) {
			s := newTestRPCServer(t)
			s.state = model.StateStopped
			var mu sync.Mutex
			var remoteBody []byte
			var propfindDirHits int
			davSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				defer mu.Unlock()
				switch r.Method {
				case "MKCOL":
					w.WriteHeader(mkcolStatus)
				case "PROPFIND":
					if strings.HasSuffix(r.URL.Path, "/dav/") {
						propfindDirHits++
						w.WriteHeader(207)
						return
					}
					w.WriteHeader(http.StatusNotFound)
				case http.MethodGet:
					if len(remoteBody) == 0 {
						w.WriteHeader(http.StatusNotFound)
						return
					}
					w.WriteHeader(http.StatusOK)
					_, _ = w.Write(remoteBody)
				case http.MethodPut:
					body, _ := io.ReadAll(r.Body)
					remoteBody = body
					w.WriteHeader(http.StatusCreated)
				default:
					w.WriteHeader(http.StatusMethodNotAllowed)
				}
			}))
			defer davSrv.Close()

			if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.SyncProvider = cloudsync.ProviderWebDAV
				st.WebdavUrl = davSrv.URL + "/dav/"
				st.SyncFileName = "hacbox-sync-v1.json"
			}); err != nil {
				t.Fatal(err)
			}
			if _, err := s.handleSyncPush([]string{cloudsync.ModuleAppearance}); err != nil {
				t.Fatalf("push failed on MKCOL %d with existing directory: %v", mkcolStatus, err)
			}
			if propfindDirHits == 0 || len(remoteBody) == 0 {
				t.Fatalf("expected PROPFIND directory verification and PUT upload, hits=%d bytes=%d", propfindDirHits, len(remoteBody))
			}
		})
	}
}

func TestFreshDeviceBootstrapSyncPullAllowsUnreachableRuleSets(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	// Remote backup contains a node, a routing rule referencing custom-rs, and custom-rs from a dead URL.
	deadSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	}))
	defer deadSrv.Close()

	remoteState := cloudsync.SyncState{
		Settings: model.DefaultAppSettings(),
		Groups:   []model.ProxyGroup{{ID: 1, Name: "MainSub", Type: "LOCAL"}},
		Profiles: []model.ProxyProfile{{
			ID: 1, GroupID: 1, Name: "HK-1",
			Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
		}},
		Rules: []model.RoutingRule{{
			ID: 1, Name: "BlockCustom", Enabled: true, ProfileID: model.DefaultRoutingProfileID,
			RuleSets: "bootstrap-rs", Outbound: "block",
		}},
		CustomRuleSets: []model.RuleSetEntry{{
			Tag: "bootstrap-rs", Name: "Bootstrap", SourceType: "REMOTE_URL",
			Format: "source", URL: deadSrv.URL + "/missing.json",
		}},
	}
	mods := []string{cloudsync.ModuleSubscriptions, cloudsync.ModuleRouting, cloudsync.ModuleCustomRuleSets}
	payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(remoteState, nil, mods, "windows")
	if err != nil {
		t.Fatal(err)
	}
	encoded, err := cloudsync.EncodeEnvelope(payload, "")
	if err != nil {
		t.Fatal(err)
	}
	davSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(encoded)
	}))
	defer davSrv.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = davSrv.URL + "/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatal(err)
	}

	resAny, err := s.handleSyncPull(mods)
	if err != nil {
		t.Fatalf("fresh-device bootstrap pull must not roll back all nodes when remote rule-set fails: %v", err)
	}
	resMap := resAny.(map[string]any)
	failed, _ := resMap["failedRuleSets"].([]string)
	if len(failed) != 1 || failed[0] != "bootstrap-rs" {
		t.Fatalf("expected failedRuleSets=[bootstrap-rs], got %v", resMap["failedRuleSets"])
	}
	if len(s.store.Profiles()) != 1 || s.store.Profiles()[0].Name != "HK-1" {
		t.Fatalf("expected pulled profile persisted on fresh device, got %+v", s.store.Profiles())
	}
}

func TestRepairDanglingSelectorFallsBackToSubGroupAndParallelRuleSetSave(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	// 1. Selector containing only a sub-group + a deleted node should fall back to pg:<subGroup>.
	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Sub", Type: "LOCAL"})
	if err != nil {
		t.Fatal(err)
	}
	p1, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID: grp.ID,
		Name:    "NodeA",
		Config:  model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.PolicyGroupsEnabled = true
		st.SelectedGroupId = grp.ID
		st.SelectedProfileId = p1.ID
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag: "Auto", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{grp.ID},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag: "Proxy", Type: "selector", MemberRefs: []string{"pg:Auto"}, Selected: "node:9999",
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.repairDanglingSelectorsForGroup(s.store, grp.ID, nil, true); err != nil {
		t.Fatalf("expected selector to repair to pg:Auto instead of failing: %v", err)
	}
	var proxySel string
	for _, pg := range s.store.PolicyGroups() {
		if pg.Tag == "Proxy" {
			proxySel = pg.Selected
		}
	}
	if proxySel != "pg:Auto" {
		t.Fatalf("expected Proxy selected=pg:Auto, got %q", proxySel)
	}

	// 2. Concurrent single-tag ruleset/save on two different tags must not conflict.
	rsSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`))
	}))
	defer rsSrv.Close()

	before := s.store.CustomRuleSets()
	if _, err := s.store.SaveCustomRuleSet(model.RuleSetEntry{
		Tag: "other-tag", Name: "Other", SourceType: "REMOTE_URL", Format: "source", URL: rsSrv.URL + "/a.json",
	}); err != nil {
		t.Fatal(err)
	}
	release, err := s.lockFetchedRuleSetTag(context.Background(), "second-tag", before)
	if err != nil {
		t.Fatalf("expected unrelated tag edit not to conflict with second-tag: %v", err)
	}
	release()
}

func TestSelectorRepairSkipsDirectSubGroupAndPicksProxySubGroup(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Sub", Type: "LOCAL"})
	if err != nil {
		t.Fatal(err)
	}
	p1, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID: grp.ID, Name: "NodeA",
		Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.PolicyGroupsEnabled = true
		st.SelectedGroupId = grp.ID
		st.SelectedProfileId = p1.ID
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag: "Local", Type: "selector", MemberRefs: []string{"direct"}, Selected: "direct",
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag: "Auto", Type: "urltest", IncludeAllNodes: true, SourceGroupIds: []int64{grp.ID},
	}); err != nil {
		t.Fatal(err)
	}
	for _, typ := range []string{"fallback", "urltest"} {
		if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
			Tag: typ, Type: typ, MemberRefs: []string{"node:" + formatID(p1.ID), "direct"},
		}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := s.store.SavePolicyGroup(model.PolicyGroup{
		Tag: "Main", Type: "selector", MemberRefs: []string{"pg:Local", "pg:fallback", "pg:urltest", "pg:Auto"}, Selected: "node:9999",
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.repairDanglingSelectorsForGroup(s.store, grp.ID, nil, true); err != nil {
		t.Fatalf("repair failed: %v", err)
	}
	var mainSel string
	for _, pg := range s.store.PolicyGroups() {
		if pg.Tag == "Main" {
			mainSel = pg.Selected
		}
	}
	if mainSel != "pg:Auto" {
		t.Fatalf("Main must skip direct-resolving pg:Local and pick pg:Auto, got %q", mainSel)
	}
}

func TestCloudSyncAtTagAndTwoDeviceConcurrentPushWithoutETag(t *testing.T) {
	// 1. P1-01: geosite-apple@cn must pass CloudSync structural validation end-to-end.
	stAt := cloudsync.SyncState{
		Settings: model.DefaultAppSettings(),
		CustomRuleSets: []model.RuleSetEntry{{
			Tag: "geosite-apple@cn", Name: "Apple CN", SourceType: "REMOTE_URL",
			Format: "source", URL: "https://rules.example.test/apple.json",
		}},
	}
	payloadAt, _, err := cloudsync.DefaultEngine().ComposePushPayload(stAt, nil, []string{cloudsync.ModuleCustomRuleSets}, "android")
	if err != nil {
		t.Fatalf("compose @-tag ruleset failed: %v", err)
	}
	pulledAt, _, err := cloudsync.DefaultEngine().ApplyPullPayload(cloudsync.SyncState{Settings: model.DefaultAppSettings()}, &payloadAt, []string{cloudsync.ModuleCustomRuleSets}, "windows")
	if err != nil || len(pulledAt.CustomRuleSets) != 1 || pulledAt.CustomRuleSets[0].Tag != "geosite-apple@cn" {
		t.Fatalf("pull @-tag ruleset failed: err=%v rulesets=%+v", err, pulledAt.CustomRuleSets)
	}

	// 2. P1-10 + P2-05: Two devices push concurrently to a no-ETag WebDAV server whose
	// recursive MKCOL retry returns 403 on an existing directory (confirmed by PROPFIND 207).
	devA := newTestRPCServer(t)
	devB := newTestRPCServer(t)
	devA.state = model.StateStopped
	devB.state = model.StateStopped

	seedGroup, _ := devA.store.CreateGroup(model.ProxyGroup{Name: "Seed", Type: "LOCAL"})
	_, _ = devA.store.SaveProfile(model.ProxyProfile{
		GroupID: seedGroup.ID, Name: "InitialNode",
		Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	initPayload, _, err := cloudsync.DefaultEngine().ComposePushPayload(devA.currentSyncStateFromStore(devA.store), nil, []string{cloudsync.ModuleSubscriptions, cloudsync.ModuleAppearance}, "windows")
	if err != nil {
		t.Fatal(err)
	}
	v1Bytes, err := cloudsync.EncodeEnvelope(initPayload, "")
	if err != nil {
		t.Fatal(err)
	}

	// Prepare V2 written concurrently by Device A (adds NewNodeA to subscriptions).
	_, _ = devA.store.SaveProfile(model.ProxyProfile{
		GroupID: seedGroup.ID, Name: "NewNodeA",
		Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.2", ServerPort: 1080},
	})
	v2Payload, _, err := cloudsync.DefaultEngine().ComposePushPayload(devA.currentSyncStateFromStore(devA.store), &initPayload, []string{cloudsync.ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatal(err)
	}
	v2Bytes, err := cloudsync.EncodeEnvelope(v2Payload, "")
	if err != nil {
		t.Fatal(err)
	}

	var mu sync.Mutex
	remoteBody := v1Bytes
	getCount := 0
	mkcolLeafHits := 0
	davSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch r.Method {
		case http.MethodGet:
			getCount++
			if getCount == 2 {
				// Simulate Device A finishing its push while Device B was composing!
				remoteBody = v2Bytes
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(remoteBody)
		case "PROPFIND":
			if strings.HasSuffix(r.URL.Path, "/") {
				w.WriteHeader(207)
				return
			}
			w.WriteHeader(http.StatusMethodNotAllowed)
		case "MKCOL":
			if strings.HasSuffix(r.URL.Path, "/nested/dav/") {
				mkcolLeafHits++
				if mkcolLeafHits == 1 {
					w.WriteHeader(http.StatusConflict)
					return
				}
				// P2-05: recursive retry returns 403 -> must probe PROPFIND 207 and succeed!
				w.WriteHeader(http.StatusForbidden)
				return
			}
			w.WriteHeader(http.StatusCreated)
		case http.MethodPut:
			b, _ := io.ReadAll(r.Body)
			remoteBody = b
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusMethodNotAllowed)
		}
	}))
	defer davSrv.Close()

	if _, err := devB.store.UpdateSettings(func(st *model.AppSettings) {
		st.ThemeMode = "DARK"
		st.SyncProvider = cloudsync.ProviderWebDAV
		st.WebdavUrl = davSrv.URL + "/nested/dav/"
		st.SyncFileName = "hacbox-sync-v1.json"
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := devB.handleSyncPush([]string{cloudsync.ModuleAppearance}); err != nil {
		t.Fatalf("Device B push failed: %v", err)
	}
	mu.Lock()
	finalRaw := append([]byte(nil), remoteBody...)
	mu.Unlock()
	finalPayload, err := cloudsync.DecodeEnvelope(finalRaw, "")
	if err != nil {
		t.Fatal(err)
	}
	if finalPayload.SharedSettings.ThemeMode != "DARK" {
		t.Fatalf("lost Device B ThemeMode=DARK: %+v", finalPayload.SharedSettings.ThemeMode)
	}
	pulledMerged, _, err := cloudsync.DefaultEngine().ApplyPullPayload(cloudsync.SyncState{Settings: model.DefaultAppSettings()}, finalPayload, []string{cloudsync.ModuleSubscriptions}, "windows")
	if err != nil {
		t.Fatal(err)
	}
	foundA := false
	for _, p := range pulledMerged.Profiles {
		if p.Name == "NewNodeA" {
			foundA = true
		}
	}
	if !foundA {
		t.Fatalf("Device B clobbered Device A's concurrent subscription update instead of re-merging! profiles=%+v", pulledMerged.Profiles)
	}
}

func TestPartialMultiProviderRefreshAndBrokenUnusedDetourIsolation(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped

	var failProvB bool
	provSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/a":
			if failProvB {
				_, _ = w.Write([]byte("proxies:\n  - {name: A-Updated, type: socks5, server: 198.51.100.11, port: 1080}\n"))
			} else {
				_, _ = w.Write([]byte("proxies:\n  - {name: A-Old, type: socks5, server: 198.51.100.10, port: 1080}\n"))
			}
		case "/b":
			if failProvB {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			_, _ = w.Write([]byte("proxies:\n  - {name: B-Cached, type: socks5, server: 198.51.100.20, port: 1080}\n"))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer provSrv.Close()

	// P1-05 + P1-04: Subscription contains 2 providers + 1 unused broken detour node.
	fullYAML := fmt.Sprintf(`proxies:
  - {name: BrokenUnused, type: socks5, server: 198.51.100.99, port: 1080, dialer-proxy: RemovedUpstream}
proxy-providers:
  provA: {type: http, url: %s/a}
  provB: {type: http, url: %s/b}
proxy-groups:
  - {name: Main, type: select, use: [provA, provB]}
`, provSrv.URL, provSrv.URL)

	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "MultiProv", Type: model.GroupSubscription, ImportMode: "FULL_CONFIG"})
	if err != nil {
		t.Fatal(err)
	}
	if _, _, _, _, ok, err := s.applyFullSubscriptionBody(context.Background(), grp, fullYAML, 0, false, nil); !ok || err != nil {
		t.Fatalf("initial import with unused broken detour failed: ok=%v err=%v", ok, err)
	}
	// BrokenUnused must be quarantined (NOT imported as direct!), while A-Old and B-Cached exist.
	for _, p := range s.groupProfiles(grp.ID) {
		if p.Name == "BrokenUnused" {
			t.Fatalf("broken detour node must be quarantined, not imported!")
		}
	}

	// Now fail provB on refresh: provA MUST update to A-Updated while B-Cached is preserved!
	failProvB = true
	if _, _, _, _, ok, err := s.applyFullSubscriptionBody(context.Background(), grp, fullYAML, 0, true, nil); !ok || err != nil {
		t.Fatalf("partial multi-provider refresh must succeed and preserve cached provB nodes: ok=%v err=%v", ok, err)
	}
	names := make(map[string]bool)
	for _, p := range s.groupProfiles(grp.ID) {
		names[p.Name] = true
	}
	if !names["A-Updated"] || !names["B-Cached"] || names["BrokenUnused"] {
		t.Fatalf("expected A-Updated + B-Cached without BrokenUnused, got %+v", names)
	}
}

func TestAgentPartialBatchRefreshAndUppercaseRuleSetTag(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)

	okSub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"outbounds":[{"type":"socks","tag":"ok-node","server":"192.0.2.1","server_port":8001}]}`)
	}))
	defer okSub.Close()
	badSub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	}))
	defer badSub.Close()

	if _, err := s.store.CreateGroup(model.ProxyGroup{Name: "GoodSub", Type: model.GroupSubscription, SubscriptionUrl: okSub.URL, ImportMode: "NODES_ONLY"}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.CreateGroup(model.ProxyGroup{Name: "DeadSub", Type: model.GroupSubscription, SubscriptionUrl: badSub.URL, ImportMode: "NODES_ONLY"}); err != nil {
		t.Fatal(err)
	}

	// P1-09: agent/subscription/refreshAll succeeds partially instead of failing all on DeadSub.
	raw := c.call(t, "agent/subscription/refreshAll", nil, 0)
	var batchRes struct {
		Updated int `json:"updated"`
		Failed  int `json:"failed"`
	}
	if err := json.Unmarshal(raw, &batchRes); err != nil || batchRes.Updated != 1 || batchRes.Failed != 1 {
		t.Fatalf("expected updated=1 failed=1, got %s", raw)
	}

	// P2-02: Uppercase @-suffixed rule-set tag normalizes cleanly on add and delete.
	rsSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"version":2,"rules":[]}`)
	}))
	defer rsSrv.Close()
	c.call(t, "agent/ruleset/add", map[string]string{
		"tag": "GeoSite-Apple@CN", "format": "source", "name": "Apple CN", "url": rsSrv.URL,
	}, 0)
	c.call(t, "agent/ruleset/delete", map[string]string{"tag": "GeoSite-Apple@CN"}, 0)
}
