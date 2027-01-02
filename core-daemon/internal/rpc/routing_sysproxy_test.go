package rpc

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/cloudsync"
	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func newIsolatedRPCServer(t *testing.T) *Server {
	t.Helper()
	dir := t.TempDir()
	db, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	return &Server{
		store:   db,
		engine:  engine.New(dir, t.TempDir()),
		state:   model.StateStopped,
		traffic: store.OpenTrafficStore(dir),
	}
}

func TestEffectiveSysProxyBypassExcludesManualRules(t *testing.T) {
	s := newIsolatedRPCServer(t)
	inactive, err := s.store.SaveRoutingProfile(model.RoutingProfile{Name: "Campus"}, false)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SaveRule(model.RoutingRule{
		ProfileID: inactive.ID,
		Enabled:   true,
		Name:      "Campus Direct",
		Domains:   "only-inactive.example, demo.example",
		Outbound:  "direct",
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SaveRule(model.RoutingRule{
		ProfileID:      model.DefaultRoutingProfileID,
		Enabled:        true,
		Name:           "Default Direct",
		Domains:        "active-direct.example",
		DomainSuffixes: "internal.example",
		Outbound:       "direct",
	}); err != nil {
		t.Fatal(err)
	}

	snap := s.stateSnapshot()
	if slices.Contains(snap.EffectiveSysProxyBypass, "only-inactive.example") ||
		slices.Contains(snap.EffectiveSysProxyBypass, "demo.example") {
		t.Fatalf("inactive profile domains leaked into effectiveSysProxyBypass: %v", snap.EffectiveSysProxyBypass)
	}
	if snap.EffectiveSysProxyBypass == nil || len(snap.EffectiveSysProxyBypass) != 0 {
		t.Fatalf("manual rules must stay in core: %v", snap.EffectiveSysProxyBypass)
	}

	// GLOBAL mode must never emit rule-based OS bypass exceptions.
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.OutboundMode = "GLOBAL" }); err != nil {
		t.Fatal(err)
	}
	globalSnap := s.stateSnapshot()
	if len(globalSnap.EffectiveSysProxyBypass) != 0 {
		t.Fatalf("GLOBAL mode must have empty effectiveSysProxyBypass, got %v", globalSnap.EffectiveSysProxyBypass)
	}
}

func TestSeparateTrafficResetPreservesPendingProfileTraffic(t *testing.T) {
	s := newIsolatedRPCServer(t)
	prof, err := s.store.SaveProfile(model.ProxyProfile{Name: "Demo"})
	if err != nil {
		t.Fatal(err)
	}
	s.accumulateProfileTraffic(prof.ID, 200, 300)
	if _, err := s.dispatch("traffic/reset", json.RawMessage(`{}`)); err != nil {
		t.Fatal(err)
	}
	if err := s.settleTrafficSnapshot(time.Now(), true, false); err != nil {
		t.Fatal(err)
	}
	got, ok := s.store.GetProfile(prof.ID)
	if !ok || got.TxBytes+got.RxBytes != 500 {
		t.Fatalf("history-only traffic/reset wiped pending profile traffic: got %d want 500", got.TxBytes+got.RxBytes)
	}

	// Atomic reset with includeProfiles clears profile counters too.
	s.accumulateProfileTraffic(prof.ID, 50, 50)
	if _, err := s.dispatch("traffic/reset", json.RawMessage(`{"includeProfiles":true}`)); err != nil {
		t.Fatal(err)
	}
	if err := s.settleTrafficSnapshot(time.Now(), true, false); err != nil {
		t.Fatal(err)
	}
	got2, _ := s.store.GetProfile(prof.ID)
	if got2.TxBytes+got2.RxBytes != 0 {
		t.Fatalf("includeProfiles reset did not clear profile traffic: got %d", got2.TxBytes+got2.RxBytes)
	}
}

func TestSystemProxyToggleRollsBackOnDriverFailure(t *testing.T) {
	s := newIsolatedRPCServer(t)
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		enable:   func(string, int, []string, string) error { return fmt.Errorf("networksetup denied") },
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SystemProxyEnabled = false
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.engine.Start(`{"outbounds":[{"type":"direct","tag":"direct"}]}`); err != nil {
		t.Fatal(err)
	}
	defer s.engine.Stop()
	s.state = model.StateRunning
	_, err := s.dispatch("settings/update", json.RawMessage(`{
		"settings":{"systemProxyEnabled":true},
		"fields":["systemProxyEnabled"]
	}`))
	if err == nil || !strings.Contains(err.Error(), "networksetup denied") {
		t.Fatalf("expected proxy failure, got %v", err)
	}
	if s.store.Settings().SystemProxyEnabled || s.activeSysProxy {
		t.Fatal("failed proxy toggle remained enabled")
	}
}

func TestDisconnectPreservesListenerUntilProxyRestored(t *testing.T) {
	for _, tc := range []struct {
		name     string
		released bool
		shutdown bool
	}{
		{name: "cancel then retry"},
		{name: "error after release", released: true},
		{name: "forced shutdown", shutdown: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := newIsolatedRPCServer(t)
			s.stopCh = make(chan struct{})
			if tc.shutdown {
				close(s.stopCh)
			}
			active, calls := true, 0
			s.sysProxy = &sysProxyDriver{
				isActive: func() bool { return active },
				disable: func(string) error {
					calls++
					if calls == 1 {
						active = !tc.released
						return fmt.Errorf("restore failed")
					}
					active = false
					return nil
				},
			}
			if err := s.engine.Start(`{"outbounds":[{"type":"direct","tag":"direct"}]}`); err != nil {
				t.Fatal(err)
			}
			defer s.engine.Stop()
			s.state, s.activeSysProxy, s.tunActive = model.StateRunning, true, true
			gen := s.runtimeGen
			canceled := false
			s.proxyCancel = func() { canceled = true }
			if _, err := s.dispatch("core/stop", nil); err == nil || !strings.Contains(err.Error(), "restore failed") {
				t.Fatalf("missing proxy restoration error: %v", err)
			}
			if calls != 1 {
				t.Fatalf("unexpected restoration attempts: %d", calls)
			}
			if !tc.released && !tc.shutdown {
				st := s.stateSnapshot().Status
				if st.State != model.StateRunning || !st.SystemProxyActive || !st.TunActive ||
					!s.engine.IsRunning() || s.runtimeGen != gen || canceled {
					t.Fatal("denied restoration invalidated the running core")
				}
				if _, err := s.dispatch("core/stop", nil); err != nil || calls != 2 || active {
					t.Fatalf("retry did not release the proxy: %v", err)
				}
			}
			if s.state != model.StateStopped || s.engine.IsRunning() || s.tunActive {
				t.Fatal("core did not finish stopping")
			}
		})
	}
}

func TestReclaimSystemProxyReappliesWhenAlreadyEnabled(t *testing.T) {
	s := newIsolatedRPCServer(t)
	var enableCalls int
	var lastHost string
	var lastPort int
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return enableCalls > 0 },
		enable: func(host string, port int, _ []string, _ string) error {
			enableCalls++
			lastHost = host
			lastPort = port
			return nil
		},
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SystemProxyEnabled = true
		st.MixedPort = 2080
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.engine.Start(`{"outbounds":[{"type":"direct","tag":"direct"}]}`); err != nil {
		t.Fatal(err)
	}
	defer s.engine.Stop()
	s.state = model.StateRunning

	if _, err := s.dispatch("core/reclaimSystemProxy", json.RawMessage(`{}`)); err != nil {
		t.Fatalf("core/reclaimSystemProxy failed: %v", err)
	}
	if enableCalls != 1 || lastHost != "127.0.0.1" || lastPort != 2080 {
		t.Fatalf("expected active reclaim enable(127.0.0.1:2080), got calls=%d host=%q port=%d", enableCalls, lastHost, lastPort)
	}
	if !s.activeSysProxy || s.activeSysProxyTarget != "127.0.0.1:2080" {
		t.Fatalf("unexpected active sysproxy state: active=%v target=%q", s.activeSysProxy, s.activeSysProxyTarget)
	}
}

func TestCombinedPerAppModeAndListUpdateSurvivesCloudSync(t *testing.T) {
	s := newIsolatedRPCServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.PerAppBypassMode = true
		st.PerAppDualInit = true
	}); err != nil {
		t.Fatal(err)
	}
	_, err := s.dispatch("settings/update", json.RawMessage(`{
		"settings": {
			"perAppBypassMode": false,
			"perAppEntries": [{"name": "new", "enabled": true, "pattern": "new.exe"}],
			"tunAppBundles": ["dev_tools"]
		},
		"fields": ["perAppBypassMode", "perAppEntries", "tunAppBundles"]
	}`))
	if err != nil {
		t.Fatal(err)
	}
	got := s.store.Settings()
	payload := cloudsync.BuildPayload(got, nil, nil, nil, nil)
	merged := cloudsync.MergePayloadIntoSettings(got, &payload)
	if merged.PerAppBypassMode || len(merged.PerAppEntries) != 1 || len(merged.TunAppBundles) != 1 {
		t.Fatalf("combined mode+list update lost after cloudsync roundtrip: mode=%v entries=%v bundles=%v",
			merged.PerAppBypassMode, merged.PerAppEntries, merged.TunAppBundles)
	}
}

func TestRoutingProfileSwitchToMissingRuleSetKeepsLiveCoreRunning(t *testing.T) {
	s := newIsolatedRPCServer(t)
	s.rules = engine.NewRuleSetManager(t.TempDir(), "")
	_, err := s.store.SaveProfile(model.ProxyProfile{
		Name:     "Demo",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.10", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	rp, err := s.store.SaveRoutingProfile(model.RoutingProfile{Name: "Work", DefaultOutbound: "direct"}, false)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.SaveRule(model.RoutingRule{
		ProfileID: rp.ID,
		Name:      "Office Proxy",
		Enabled:   true,
		RuleSets:  "office-missing",
		Outbound:  "proxy",
	}); err != nil {
		t.Fatal(err)
	}
	prevActive := s.store.Settings().ActiveRoutingProfileID
	s.state = model.StateRunning
	raw, _ := json.Marshal(map[string]string{"id": rp.ID})
	if _, err := s.dispatch("routingProfile/select", raw); err == nil {
		t.Fatal("expected routingProfile/select to reject profile with missing required rule-set")
	}
	if s.store.Settings().ActiveRoutingProfileID != prevActive {
		t.Fatalf("expected active profile rolled back to %q, got %q", prevActive, s.store.Settings().ActiveRoutingProfileID)
	}
	if s.state != model.StateRunning {
		t.Fatalf("expected running core preserved, got state=%s", s.state)
	}
}

func TestStartBeforeCommitPreservesConcurrentDuplicateAndTraffic(t *testing.T) {
	dir := t.TempDir()
	db, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	s := &Server{
		dataDir: dir,
		store:   db,
		engine:  engine.New(dir, t.TempDir()),
		rules:   engine.NewRuleSetManager(dir, ""),
		state:   model.StateStopped,
		stopCh:  make(chan struct{}),
		sysProxy: &sysProxyDriver{
			isActive: func() bool { return false },
			enable:   func(string, int, []string, string) error { return nil },
			disable:  func(string) error { return nil },
		},
	}

	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Sub", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	baseProf, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Base",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	// Occupy a loopback TCP port so a custom node targeting that port passes CheckConfig
	// yet fails during actual sing-box startup.
	blocker, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer blocker.Close()
	blockedPort := blocker.Addr().(*net.TCPAddr).Port
	blockedJSON := fmt.Sprintf(
		`{"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":%d}],"outbounds":[{"type":"direct","tag":"direct"}]}`,
		blockedPort,
	)
	blockedProf, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Blocked",
		Protocol: model.ProtocolCustom,
		Config:   model.ProxyConfig{Protocol: model.ProtocolCustom, RawSingBoxJson: blockedJSON},
	})
	if err != nil {
		t.Fatal(err)
	}
	goodProf, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "Good",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.2", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}

	tmpPortLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	mixedPort := tmpPortLn.Addr().(*net.TCPAddr).Port
	_ = tmpPortLn.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedProfileId = baseProf.ID
		st.SelectedGroupId = baseProf.GroupID
		st.MixedPort = mixedPort
		st.SystemProxyEnabled = false
		st.TunEnabled = false
		st.WinBridgeEnabled = false
		st.PolicyGroupsEnabled = false
		st.AllowLan = false
		st.OutboundMode = "RULE"
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.startCoreLocked(); err != nil {
		t.Fatal(err)
	}
	defer s.engine.Stop()

	hasProfileName := func(st *store.Store, name string) bool {
		for _, rp := range st.RoutingProfiles() {
			if rp.Name == name {
				return true
			}
		}
		return false
	}

	// Pause the reload before traffic settlement. The switch holds opMu, so
	// observe the published status and the live store while both RPCs overlap.
	selectWithDuplicate := func(profileID int64, name string) error {
		t.Helper()
		selection, _ := json.Marshal(map[string]int64{"profileId": profileID})
		duplicate, _ := json.Marshal(map[string]string{"sourceId": "default", "name": name})
		var selectErr, duplicateErr error
		func() {
			var wg sync.WaitGroup
			defer wg.Wait()
			s.trafficMu.Lock()
			defer s.trafficMu.Unlock()

			wg.Go(func() {
				_, selectErr = s.dispatch("profile/select", selection)
			})
			waitForCondition(t, 5*time.Second, "reload to enter STARTING", func() bool {
				st := s.lastStatus.Load()
				return st != nil && st.State == model.StateStarting
			})
			if got := s.store.Settings().SelectedProfileId; got != baseProf.ID {
				t.Fatalf("store was mutated before candidate core started: selected=%d", got)
			}

			wg.Go(func() {
				_, duplicateErr = s.dispatch("routingProfile/duplicate", duplicate)
			})
			waitForCondition(t, 5*time.Second, "concurrent routing profile "+name, func() bool {
				return hasProfileName(s.store, name)
			})
		}()
		if duplicateErr != nil {
			t.Fatalf("concurrent routingProfile/duplicate failed: %v", duplicateErr)
		}
		return selectErr
	}

	// Phase 1: Late bind failure must restore the previous core.
	s.accumulateProfileTraffic(baseProf.ID, 200, 300)
	if err := selectWithDuplicate(blockedProf.ID, "Keep on failure"); err == nil || !strings.Contains(err.Error(), "restored previous core") {
		t.Fatalf("expected late bind failure with previous core restored, got %v", err)
	}
	if !s.engine.IsRunning() || s.store.Settings().SelectedProfileId != baseProf.ID {
		t.Fatalf("expected previous core alive and selected=%d, got running=%v selected=%d", baseProf.ID, s.engine.IsRunning(), s.store.Settings().SelectedProfileId)
	}
	reopened, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if !hasProfileName(reopened, "Keep on failure") {
		t.Fatal("concurrent routingProfile/duplicate vanished after late bind failure")
	}
	gotBase, _ := reopened.GetProfile(baseProf.ID)
	if gotBase.TxBytes+gotBase.RxBytes != 500 {
		t.Fatalf("expected 500 settled bytes preserved on disk after late bind failure, got %d", gotBase.TxBytes+gotBase.RxBytes)
	}

	// Phase 2: Successful switch with concurrent routingProfile/duplicate + pending traffic.
	s.accumulateProfileTraffic(baseProf.ID, 40, 60)
	if err := selectWithDuplicate(goodProf.ID, "Keep on success"); err != nil {
		t.Fatalf("expected valid switch with concurrent duplicate to succeed via rebase, got %v", err)
	}
	reopened2, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if reopened2.Settings().SelectedProfileId != goodProf.ID {
		t.Fatalf("expected selected=%d after rebase commit, got %d", goodProf.ID, reopened2.Settings().SelectedProfileId)
	}
	if !hasProfileName(reopened2, "Keep on success") || !hasProfileName(reopened2, "Keep on failure") {
		t.Fatal("expected both concurrent routingProfile/duplicate entries preserved on disk")
	}
	gotBase2, _ := reopened2.GetProfile(baseProf.ID)
	if gotBase2.TxBytes+gotBase2.RxBytes != 600 {
		t.Fatalf("expected cumulative 600 settled bytes preserved after successful switch, got %d", gotBase2.TxBytes+gotBase2.RxBytes)
	}
}

func TestHotReloadPreservesSystemProxyAndCleansUpOnFailure(t *testing.T) {
	dir := t.TempDir()
	db, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	var enableCalls, disableCalls atomic.Int32
	s := &Server{
		dataDir: dir,
		store:   db,
		engine:  engine.New(dir, t.TempDir()),
		rules:   engine.NewRuleSetManager(dir, ""),
		state:   model.StateStopped,
		stopCh:  make(chan struct{}),
		sysProxy: &sysProxyDriver{
			isActive: func() bool { return false },
			enable: func(string, int, []string, string) error {
				enableCalls.Add(1)
				return nil
			},
			disable: func(string) error {
				disableCalls.Add(1)
				return nil
			},
		},
	}

	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Sub", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	p1, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "NodeA",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.1", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	p2, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "NodeB",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.2", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}
	r1, err := s.store.SaveRule(model.RoutingRule{
		ProfileID:  model.DefaultRoutingProfileID,
		Name:       "First Proxy Rule",
		Enabled:    true,
		Domains:    "first.example",
		Outbound:   "proxy",
		OrderIndex: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	r2, err := s.store.SaveRule(model.RoutingRule{
		ProfileID:  model.DefaultRoutingProfileID,
		Name:       "Second Proxy Rule",
		Enabled:    true,
		Domains:    "second.example",
		Outbound:   "proxy",
		OrderIndex: 2,
	})
	if err != nil {
		t.Fatal(err)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	mixedPort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedProfileId = p1.ID
		st.SelectedGroupId = grp.ID
		st.MixedPort = mixedPort
		st.SystemProxyEnabled = true
		st.TunEnabled = false
		st.WinBridgeEnabled = false
		st.PolicyGroupsEnabled = false
		st.OutboundMode = "RULE"
	}); err != nil {
		t.Fatal(err)
	}

	if err := s.startCoreLocked(); err != nil {
		t.Fatal(err)
	}
	defer s.engine.Stop()

	initEnable := enableCalls.Load()
	initDisable := disableCalls.Load()
	if initEnable != 1 {
		t.Fatalf("expected 1 sysproxy enable on initial start, got %d", initEnable)
	}

	// 1. Hot reload via profile/select with unchanged port/bypass must preserve OS system proxy (0 churn).
	selRaw, _ := json.Marshal(map[string]int64{"profileId": p2.ID})
	if _, err := s.dispatch("profile/select", selRaw); err != nil {
		t.Fatalf("profile/select failed: %v", err)
	}
	if enableCalls.Load() != initEnable || disableCalls.Load() != initDisable {
		t.Fatalf("hot reload churned OS system proxy: enable=%d->%d disable=%d->%d",
			initEnable, enableCalls.Load(), initDisable, disableCalls.Load())
	}

	// 2. Atomic rule/swapOrder swaps orders in a single reload and still causes 0 OS system proxy churn.
	r1Swapped := r1
	r2Swapped := r2
	r1Swapped.OrderIndex, r2Swapped.OrderIndex = r2.OrderIndex, r1.OrderIndex
	swapRaw, _ := json.Marshal(map[string]any{"ruleA": r1Swapped, "ruleB": r2Swapped})
	genBeforeSwap := s.runtimeGen
	if _, err := s.dispatch("rule/swapOrder", swapRaw); err != nil {
		t.Fatalf("rule/swapOrder failed: %v", err)
	}
	if s.runtimeGen != genBeforeSwap+1 {
		t.Fatalf("expected exactly 1 reload for rule/swapOrder, runtimeGen %d->%d", genBeforeSwap, s.runtimeGen)
	}
	if enableCalls.Load() != initEnable || disableCalls.Load() != initDisable {
		t.Fatalf("rule/swapOrder churned OS system proxy: enable=%d->%d disable=%d->%d",
			initEnable, enableCalls.Load(), initDisable, disableCalls.Load())
	}
	for _, r := range s.store.Rules() {
		if r.ID == r1.ID && r.OrderIndex != r2.OrderIndex {
			t.Fatalf("rule1 order not swapped: got %d want %d", r.OrderIndex, r2.OrderIndex)
		}
		if r.ID == r2.ID && r.OrderIndex != r1.OrderIndex {
			t.Fatalf("rule2 order not swapped: got %d want %d", r.OrderIndex, r1.OrderIndex)
		}
	}

	// 3. Editing a disabled rule must produce identical effective sing-box config and trigger 0 core reloads.
	genBeforeNoop := s.runtimeGen
	disabledRuleRaw, _ := json.Marshal(model.RoutingRule{
		ProfileID: model.DefaultRoutingProfileID,
		Name:      "Disabled Draft",
		Enabled:   false,
		Domains:   "disabled.example",
		Outbound:  "proxy",
	})
	if _, err := s.dispatch("rule/save", disabledRuleRaw); err != nil {
		t.Fatalf("disabled rule/save failed: %v", err)
	}
	if s.runtimeGen != genBeforeNoop {
		t.Fatalf("disabled rule edit triggered unexpected core reload: runtimeGen %d->%d", genBeforeNoop, s.runtimeGen)
	}

	// 4. Failure path: if a preserved-sysproxy start fails, stale OS system proxy MUST be disabled and cleared.
	s.opMu.Lock()
	// Empty cloned store has no profiles so startCoreWithOptionsLocked fails cleanly before engine start.
	emptyStore, err := store.Open(t.TempDir())
	if err != nil {
		s.opMu.Unlock()
		t.Fatal(err)
	}
	_, _ = emptyStore.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.SystemProxyEnabled = true
		st.MixedPort = mixedPort
	})
	failErr := s.startCoreWithOptionsLocked(nil, startCoreOptions{
		sourceStore:         emptyStore,
		preserveSystemProxy: true,
	})
	s.opMu.Unlock()
	if failErr == nil {
		t.Fatal("expected startCoreWithOptionsLocked with no profiles to fail")
	}
	if disableCalls.Load() != initDisable+1 {
		t.Fatalf("expected preserved sysproxy cleanup disable on start failure, got disable=%d want %d",
			disableCalls.Load(), initDisable+1)
	}
	if s.activeSysProxy || s.activeSysProxyTarget != "" || len(s.activeSysProxyBypass) != 0 {
		t.Fatalf("expected activeSysProxy cleared on failure, got active=%v target=%q bypass=%v",
			s.activeSysProxy, s.activeSysProxyTarget, s.activeSysProxyBypass)
	}
}

func TestRuleSetUpdateUnchangedSkipsCoreReload(t *testing.T) {
	dir := t.TempDir()
	db, err := store.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	var enableCalls, disableCalls atomic.Int32
	s := &Server{
		dataDir: dir,
		store:   db,
		engine:  engine.New(dir, t.TempDir()),
		rules:   engine.NewRuleSetManager(dir, ""),
		state:   model.StateStopped,
		stopCh:  make(chan struct{}),
		sysProxy: &sysProxyDriver{
			isActive: func() bool { return false },
			enable: func(string, int, []string, string) error {
				enableCalls.Add(1)
				return nil
			},
			disable: func(string) error {
				disableCalls.Add(1)
				return nil
			},
		},
	}

	var payload atomic.Value
	payload.Store(`{"version":2,"rules":[{"domain_suffix":["alpha.example"]}]}`)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(payload.Load().(string)))
	}))
	defer srv.Close()

	grp, err := s.store.CreateGroup(model.ProxyGroup{Name: "Sub", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	prof, err := s.store.SaveProfile(model.ProxyProfile{
		GroupID:  grp.ID,
		Name:     "NodeA",
		Protocol: model.ProtocolSOCKS5,
		Config:   model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "198.51.100.10", ServerPort: 1080},
	})
	if err != nil {
		t.Fatal(err)
	}

	// Save custom rule-set & reference it in an active rule before starting core.
	saveRaw, _ := json.Marshal(model.RuleSetEntry{
		Tag:        "custom-demo",
		Name:       "Custom Demo",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        srv.URL + "/rules.json",
	})
	if _, err := s.dispatch("ruleset/save", saveRaw); err != nil {
		t.Fatalf("ruleset/save failed: %v", err)
	}
	if _, err := s.store.SaveRule(model.RoutingRule{
		ProfileID: model.DefaultRoutingProfileID,
		Name:      "Custom RuleSet Route",
		Enabled:   true,
		RuleSets:  "custom-demo",
		Outbound:  "proxy",
	}); err != nil {
		t.Fatal(err)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	mixedPort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedProfileId = prof.ID
		st.SelectedGroupId = grp.ID
		st.MixedPort = mixedPort
		st.SystemProxyEnabled = true
		st.TunEnabled = false
		st.WinBridgeEnabled = false
		st.PolicyGroupsEnabled = false
		st.OutboundMode = "RULE"
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.startCoreLocked(); err != nil {
		t.Fatal(err)
	}
	defer s.engine.Stop()

	genStart := s.runtimeGen
	initEnable := enableCalls.Load()
	initDisable := disableCalls.Load()

	// 1. Updating with identical bytes must NOT reload the running core.
	updRaw, _ := json.Marshal(map[string]string{"tag": "custom-demo"})
	if _, err := s.dispatch("ruleset/update", updRaw); err != nil {
		t.Fatalf("ruleset/update (unchanged) failed: %v", err)
	}
	if s.runtimeGen != genStart {
		t.Fatalf("unchanged ruleset bytes triggered unnecessary reload: runtimeGen %d->%d", genStart, s.runtimeGen)
	}

	// 2. Updating with new bytes reloads core once while preserving OS system proxy (0 enable/disable churn).
	payload.Store(`{"version":2,"rules":[{"domain_suffix":["alpha.example","beta.example"]}]}`)
	if _, err := s.dispatch("ruleset/update", updRaw); err != nil {
		t.Fatalf("ruleset/update (changed) failed: %v", err)
	}
	if s.runtimeGen != genStart+1 {
		t.Fatalf("changed ruleset bytes should reload core once: runtimeGen %d->%d", genStart, s.runtimeGen)
	}
	if enableCalls.Load() != initEnable || disableCalls.Load() != initDisable {
		t.Fatalf("ruleset reload churned OS system proxy: enable=%d->%d disable=%d->%d",
			initEnable, enableCalls.Load(), initDisable, disableCalls.Load())
	}
}

func TestManualDirectMixedInboundTraffic(t *testing.T) {
	for _, tc := range []struct {
		host, suffix string
		routing      bool
	}{
		{"office.example", "", true},
		{"site.campus.example", "campus.example", true},
		{"site.campus.example", "campus.example", false},
	} {
		t.Run(fmt.Sprintf("%s-routing-%t", tc.host, tc.routing), func(t *testing.T) {
			s := newTestRPCServer(t)
			settings, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.OutboundMode = "RULE"
				st.SystemProxyEnabled = true
				st.DirectDns = "192.0.2.1"
				st.EnableDnsRouting = tc.routing
				st.ResolveDestination = false
				st.LocalDnsDomainSuffixes = tc.suffix
				st.BypassLanInCore = false
			})
			if err != nil {
				t.Fatal(err)
			}
			rule := model.RoutingRule{Name: "Office", Enabled: true, Outbound: "direct", DomainSuffixes: tc.suffix}
			if tc.suffix == "" {
				rule.Domains = tc.host
			}
			rule, err = s.store.SaveRule(rule)
			if err != nil {
				t.Fatal(err)
			}
			if got := s.stateSnapshot().EffectiveSysProxyBypass; len(got) != 0 {
				t.Fatalf("OS bypass: %v", got)
			}
			raw, err := config.BuildRuntimeConfig(model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "127.0.0.1", ServerPort: 1}, settings, []model.RoutingRule{rule}, nil, "")
			if err != nil {
				t.Fatal(err)
			}
			// Keep the generated DNS rules, but isolate both resolvers from the host.
			var doc map[string]any
			if err = json.Unmarshal([]byte(raw), &doc); err != nil {
				t.Fatal(err)
			}
			servers := doc["dns"].(map[string]any)["servers"].([]any)
			for i, item := range servers {
				tag := item.(map[string]any)["tag"].(string)
				if tag != "dns-local" && tag != "dns-direct" {
					continue
				}
				records := map[string]string{"unused.example": "192.0.2.1"}
				if (tag == "dns-local") == (tc.suffix != "") {
					records[tc.host] = "127.0.0.1"
				}
				servers[i] = map[string]any{"type": "hosts", "tag": tag, "predefined": records}
			}
			data, err := json.Marshal(doc)
			if err != nil {
				t.Fatal(err)
			}
			// Start only the core. No OS proxy driver is involved.
			if err := s.engine.Start(string(data)); err != nil {
				t.Fatal(err)
			}
			defer s.engine.Stop()
			// Keep the response in flight until the active connection is inspected.
			release := make(chan struct{})
			const payload = "direct response"
			target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.WriteString(w, payload)
				w.(http.Flusher).Flush()
				<-release
			}))
			defer target.Close()
			defer close(release)
			proxy, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", settings.MixedPort))
			client := http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(proxy)}, Timeout: 4 * time.Second}
			defer client.CloseIdleConnections()
			resp, err := client.Get(strings.Replace(target.URL, "127.0.0.1", tc.host, 1))
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			body := make([]byte, len(payload))
			if _, err = io.ReadFull(resp.Body, body); err != nil || string(body) != payload {
				t.Fatalf("direct response %q: %v", body, err)
			}
			conns := s.engine.Connections()
			if len(conns) != 1 || conns[0].Outbound != "direct" || !strings.Contains(conns[0].Rule, "example") {
				t.Fatalf("active connection: %+v", conns)
			}
			// The peer can read the payload before the writer accounts for it.
			waitForCondition(t, time.Second, "direct traffic accounted", func() bool {
				return s.engine.Stats().DirectDownlinkTotal > 0
			})
			if st := s.engine.Stats(); st.ProxyDownlinkTotal != 0 {
				t.Fatalf("traffic: %+v", st)
			}
		})
	}
}

func TestNetworkServicePromptDoesNotHoldOpLock(t *testing.T) {
	s := newIsolatedRPCServer(t)
	s.sysProxy = &sysProxyDriver{isActive: func() bool { return false }}
	if err := s.beginNetworkServiceChange(); err != nil {
		t.Fatal(err)
	}
	if !s.opMu.TryLock() {
		t.Fatal("prompt holds opMu")
	}
	s.opMu.Unlock()
	if err := s.beginNetworkServiceChange(); err != errNetworkServiceChanging {
		t.Fatal("overlapping service change accepted")
	}
	if _, err := s.dispatch("core/reclaimSystemProxy", nil); err != errNetworkServiceChanging {
		t.Fatalf("proxy reclaim: %v", err)
	}
	s.endNetworkServiceChange()
	s.tunActive = true
	if err := s.beginNetworkServiceChange(); err == nil {
		t.Fatal("changing service with live TUN")
	}
}

func TestMixedPortReloadRestoresSettingsAndListener(t *testing.T) {
	for _, failRelease := range []bool{true, false} {
		t.Run(fmt.Sprintf("release_failure_%t", failRelease), func(t *testing.T) {
			s := newIsolatedRPCServer(t)
			s.rules = engine.NewRuleSetManager(t.TempDir(), "")
			s.stopCh = make(chan struct{})
			port := func() int {
				ln, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer ln.Close()
				return ln.Addr().(*net.TCPAddr).Port
			}
			old, next := port(), port()
			for next == old {
				next = port()
			}
			active := 0
			s.sysProxy = &sysProxyDriver{
				isActive: func() bool { return active != 0 },
				disable: func(string) error {
					if active == old && failRelease {
						return fmt.Errorf("release denied")
					}
					active = 0
					return nil
				},
				enable: func(_ string, p int, _ []string, _ string) error {
					if p == next {
						return fmt.Errorf("new port denied")
					}
					active = p
					return nil
				},
			}
			if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.MixedPort = old
				st.OutboundMode = "DIRECT"
				st.SystemProxyEnabled = true
			}); err != nil {
				t.Fatal(err)
			}
			if err := s.startCoreLocked(); err != nil {
				t.Fatal(err)
			}
			defer s.engine.Stop()
			gen := s.runtimeGen
			_, err := s.dispatch("settings/update", json.RawMessage(fmt.Sprintf(`{"settings":{"mixedPort":%d},"fields":["mixedPort"]}`, next)))
			if err == nil || !strings.Contains(err.Error(), "denied") || active != old || s.store.Settings().MixedPort != old || (failRelease && gen != s.runtimeGen) {
				t.Fatalf("rollback: %v, proxy=%d, port=%d, gen=%d", err, active, s.store.Settings().MixedPort, s.runtimeGen)
			}
			conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", old), time.Second)
			if err != nil {
				t.Fatal(err)
			}
			conn.Close()
		})
	}
}
