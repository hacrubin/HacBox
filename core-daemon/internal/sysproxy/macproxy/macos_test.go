package macproxy

import (
	"context"
	"errors"
	"maps"
	"os"
	"reflect"
	"runtime"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
)

// No live system preferences are read or written by these tests.
func fakeMacProxy(t *testing.T) (*Manager, map[string]macNetworkService) {
	t.Helper()
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "")
	services := map[string]macNetworkService{
		"wifi-id": {true, macProxyConfig{
			"HTTPEnable": 1.0, "HTTPProxy": "proxy.example.org", "HTTPPort": 8181.0,
			"ProxyAutoConfigEnable": 1.0, "ExceptionsList": []any{"intranet.example.org"},
		}},
		"lan-id":      {true, macProxyConfig{}},
		"disabled-id": {false, macProxyConfig{"HTTPSProxy": "managed.example.org"}},
	}
	m := &Manager{
		dir:       t.TempDir(),
		services:  func() (map[string]macNetworkService, error) { return services, nil },
		reachable: func(context.Context, int) bool { return false },
	}
	t.Cleanup(m.releaseOwner)
	m.apply = func(changes map[string]macProxyChange) error {
		if _, err := os.Stat(m.recoveryPath()); err != nil {
			t.Fatalf("missing write-ahead journal: %v", err)
		}
		for id, change := range changes {
			if !reflect.DeepEqual(services[id].Proxy, change.From) {
				return proxyerr.Changed
			}
		}
		for id, change := range changes {
			services[id] = macNetworkService{services[id].Enabled, maps.Clone(change.To)}
		}
		return nil
	}
	return m, services
}

func TestMacProxyIsolatedProfileCannotReplayJournal(t *testing.T) {
	m, _ := fakeMacProxy(t)
	if err := m.Enable(t.Context(), 2080, nil); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	m.services = func() (map[string]macNetworkService, error) { t.Fatal("read host services"); return nil, nil }
	m.apply = func(map[string]macProxyChange) error { t.Fatal("modified host services"); return nil }
	if err := m.Enable(t.Context(), 2081, nil); !errors.Is(err, proxyerr.Isolated) {
		t.Fatalf("allowed isolated proxy changes: %v", err)
	}
	if err := m.Refresh(t.Context(), 2080, nil); !errors.Is(err, proxyerr.Isolated) {
		t.Fatalf("allowed isolated wake reapplication: %v", err)
	}
	for _, stale := range []bool{true, false} {
		if err := m.Clear(t.Context(), stale, 0); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := os.Stat(m.recordPath()); err != nil {
		t.Fatal("isolated core consumed the recovery record")
	}
}

func TestMacProxyWakeRequiresUnchangedOwnership(t *testing.T) {
	m, services := fakeMacProxy(t)
	original := maps.Clone(services)
	ctx := t.Context()
	bypass := []string{"localhost", "<local>"}
	if err := m.Refresh(ctx, 2080, bypass); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("refreshed without journal: %v", err)
	}
	for _, port := range []int{2080, 3090} {
		if err := m.Enable(ctx, port, bypass); err != nil {
			t.Fatal(err)
		}
	}
	apply := m.apply
	count := 0
	m.apply = func(changes map[string]macProxyChange) error {
		count++
		for _, change := range changes {
			if !reflect.DeepEqual(change.From, change.To) {
				t.Fatal("refresh should only republish unchanged preferences")
			}
		}
		return apply(changes)
	}
	if err := m.Refresh(ctx, 3090, bypass); err != nil || count != 1 {
		t.Fatalf("failed to republish owned settings: %v", err)
	}
	if err := m.Refresh(ctx, 2080, bypass); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("accepted obsolete port: %v", err)
	}
	if err := m.Refresh(ctx, 3090, []string{"other"}); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("accepted obsolete bypass list: %v", err)
	}
	for key, value := range map[string]any{
		"HTTPEnable": false, "HTTPSProxy": "user.example.org", "SOCKSPort": 8080.0,
		"ExceptionsList": []any{"user.example.org"}, "ProxyAutoConfigEnable": true,
		"ProxyAutoDiscoveryEnable": true, "ExcludeSimpleHostnames": false,
	} {
		cfg := services["wifi-id"].Proxy
		previous := cfg[key]
		cfg[key] = value
		if err := m.Refresh(ctx, 3090, bypass); !errors.Is(err, proxyerr.Changed) || count != 1 {
			t.Fatalf("wake ignored an edit to %s: %v", key, err)
		}
		cfg[key] = previous
	}
	services["new-location"] = macNetworkService{true, macProxyConfig{}}
	if err := m.Refresh(ctx, 3090, bypass); !errors.Is(err, proxyerr.Changed) || count != 1 {
		t.Fatalf("wake claimed a new service: %v", err)
	}
	delete(services, "new-location")
	m.apply = apply
	if err := m.Clear(ctx, false, 3090); err != nil || !reflect.DeepEqual(services, original) {
		t.Fatalf("refresh or port change replaced original settings: %v", err)
	}
}

func TestMacProxyRoundTrip(t *testing.T) {
	m, services := fakeMacProxy(t)
	original := maps.Clone(services)
	ctx := t.Context()
	for _, port := range []int{2080, 2081} {
		if err := m.Enable(ctx, port, []string{"localhost", "<local>", "*.example.com"}); err != nil {
			t.Fatal(err)
		}
		file, err := os.Stat(m.recordPath())
		if err != nil || (runtime.GOOS != "windows" && file.Mode().Perm()&0077 != 0) {
			t.Fatal("missing or publicly readable recovery record")
		}
		if !reflect.DeepEqual(services["disabled-id"], original["disabled-id"]) {
			t.Fatal("disabled service changed")
		}
		for _, id := range []string{"wifi-id", "lan-id"} {
			live := services[id].Proxy
			if live.check(port) != nil || !live.enabled("ExcludeSimpleHostnames") ||
				!reflect.DeepEqual(live["ExceptionsList"], []any{"localhost", "*.example.com"}) {
				t.Fatalf("incorrect proxy on %s: %+v", id, live)
			}
		}
	}
	if err := m.Clear(ctx, false, 2080); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("old core cleared a new port: %v", err)
	}
	if err := m.Clear(ctx, false, 2081); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(services, original) || m.active != 0 {
		t.Fatalf("original settings not restored: %+v", services)
	}
	if _, err := os.Stat(m.recordPath()); !os.IsNotExist(err) {
		t.Fatal("journal retained after successful restoration")
	}
}

func TestMacProxyCrashAndExternalChanges(t *testing.T) {
	m, services := fakeMacProxy(t)
	ctx := t.Context()
	if err := m.Enable(ctx, 2080, []string{"localhost", "<local>", "127.*"}); err != nil {
		t.Fatal(err)
	}
	m.releaseOwner()
	m.active = 0 // new process
	m.reachable = func(context.Context, int) bool { return true }
	if err := m.Clear(ctx, true, 0); !errors.Is(err, proxyerr.Deferred) {
		t.Fatalf("live detached core lost ownership: %v", err)
	}
	m.reachable = func(context.Context, int) bool { return false }
	services["wifi-id"].Proxy["HTTPSProxy"] = "changed.example.org"
	services["lan-id"].Proxy["ExceptionsList"] = []any{"keep.this"}
	services["lan-id"] = macNetworkService{false, services["lan-id"].Proxy}
	if err := m.Clear(ctx, true, 0); err != nil {
		t.Fatal(err)
	}
	wifi := services["wifi-id"].Proxy
	if wifi["HTTPSProxy"] != "changed.example.org" || wifi["HTTPProxy"] != "proxy.example.org" || wifi["SOCKSEnable"] != nil {
		t.Fatalf("lost external edits or retained owned proxy: %v", wifi)
	}
	if !wifi.enabled("ProxyAutoConfigEnable") || !reflect.DeepEqual(wifi["ExceptionsList"], []any{"intranet.example.org"}) || wifi["ExcludeSimpleHostnames"] != nil {
		t.Fatalf("shared settings not restored after a partial takeover: %v", wifi)
	}
	if !reflect.DeepEqual(services["lan-id"].Proxy, macProxyConfig{"ExceptionsList": []any{"keep.this"}}) {
		t.Fatal("location switch left stale settings or clobbered bypass list")
	}
}

func TestMacProxyPartialRestorePreservesIndividualChanges(t *testing.T) {
	for _, tc := range []struct {
		name string
		edit func(macProxyConfig)
		want macProxyConfig
	}{
		{"disabled protocol", func(cfg macProxyConfig) {
			cfg["HTTPEnable"] = false
			cfg["ProxyAutoConfigEnable"] = false
			cfg["ExcludeSimpleHostnames"] = true
		}, macProxyConfig{
			"HTTPEnable": false, "HTTPProxy": "127.0.0.1", "HTTPPort": 2080.0,
			"ProxyAutoConfigEnable": 1.0, "ExceptionsList": []any{"intranet.example.org"},
		}},
		{"one protocol left", func(cfg macProxyConfig) {
			cfg["HTTPSPort"] = 9000.0
			cfg["SOCKSEnable"] = 0.0
			cfg["ExceptionsList"] = []any{"edited.example.org"}
			cfg["ProxyAutoDiscoveryEnable"] = 1.0
			delete(cfg, "ProxyAutoConfigEnable")
		}, macProxyConfig{
			"HTTPEnable": 1.0, "HTTPProxy": "proxy.example.org", "HTTPPort": 8181.0,
			"HTTPSEnable": 1.0, "HTTPSProxy": "127.0.0.1", "HTTPSPort": 9000.0,
			"SOCKSEnable": 0.0, "SOCKSProxy": "127.0.0.1", "SOCKSPort": 2080.0,
			"ProxyAutoDiscoveryEnable": 1.0, "ExceptionsList": []any{"edited.example.org"},
		}},
		{"complete takeover", func(cfg macProxyConfig) {
			for _, p := range macProtocols {
				cfg[p+"Proxy"] = "other.example.org"
			}
		}, nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m, services := fakeMacProxy(t)
			if err := m.Enable(t.Context(), 2080, []string{"localhost", "<local>"}); err != nil {
				t.Fatal(err)
			}
			live := services["wifi-id"].Proxy
			tc.edit(live)
			want := tc.want
			if want == nil {
				want = maps.Clone(live)
			}
			if err := m.Clear(t.Context(), false, 2080); err != nil {
				t.Fatal(err)
			}
			if got := services["wifi-id"].Proxy; !reflect.DeepEqual(got, want) {
				t.Fatalf("after restore = %v, want %v", got, want)
			}
		})
	}
}

func TestMacProxyInterruptedCommitAndFailedCleanup(t *testing.T) {
	m, services := fakeMacProxy(t)
	original := maps.Clone(services)
	apply := m.apply
	ctx := t.Context()
	failure := errors.New("apply failed after commit")
	calls := 0
	m.apply = func(changes map[string]macProxyChange) error {
		calls++
		if calls == 1 {
			if err := apply(changes); err != nil {
				return err
			}
		}
		return failure
	}
	if err := m.Enable(ctx, 2080, nil); !errors.Is(err, failure) || calls != 2 {
		t.Fatalf("expected rollback after failed commit, got %d calls and %v", calls, err)
	}
	if _, err := os.Stat(m.recordPath()); err != nil {
		t.Fatal("missing journal after failed rollback")
	}
	if m.ActivePort() != 2080 || m.owner == nil {
		t.Fatal("failed rollback lost retry state")
	}
	m.apply = apply
	if err := m.Clear(ctx, false, m.ActivePort()); err != nil || !reflect.DeepEqual(services, original) {
		t.Fatalf("recovery failed: %v", err)
	}
}

func TestMacProxyRejectedStageDoesNotUndoExternalWriter(t *testing.T) {
	m, services := fakeMacProxy(t)
	calls := 0
	m.apply = func(changes map[string]macProxyChange) error {
		calls++
		// Another writer selected the same endpoint between snapshot and commit.
		services["wifi-id"] = macNetworkService{true, maps.Clone(changes["wifi-id"].To)}
		return proxyerr.Changed
	}
	if err := m.Enable(t.Context(), 2080, nil); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("expected a changed configuration: %v", err)
	}
	if calls != 1 || m.active != 0 {
		t.Fatalf("tried to undo another writer: %d calls, active %d", calls, m.active)
	}
	if _, err := os.Stat(m.recordPath()); !os.IsNotExist(err) {
		t.Fatal("retained an uncommitted recovery record")
	}
}

func TestMacProxyNoOwnershipNoMutation(t *testing.T) {
	m, services := fakeMacProxy(t)
	m.apply = func(map[string]macProxyChange) error { t.Fatal("unexpected mutation"); return nil }
	if err := m.Clear(t.Context(), false, 0); err != nil {
		t.Fatal(err)
	}
	for id, s := range services {
		s.Enabled = false
		services[id] = s
	}
	if err := m.Enable(t.Context(), 2080, nil); err == nil {
		t.Fatal("claimed success without any enabled service")
	}
	for _, raw := range []string{
		"malformed",
		`{"port":2080,"before":{"wifi-id":null}}`,
		`{"port":2080,"before":{"wifi-id":{"ExceptionsList":[1]}}}`,
		`{"port":2080,"before":{"wifi-id":{"HTTPPort":"80"}}}`,
		`{"port":2080,"before":{"wifi-id":{"HTTPEnable":[]}}}`,
		`{"port":2080,"before":{"wifi-id":{"ProxyAutoConfigURLString":"https://example.org"}}}`,
	} {
		if err := os.WriteFile(m.recordPath(), []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		if err := m.Clear(t.Context(), true, 0); err == nil {
			t.Errorf("ignored corrupt journal %s", raw)
		}
	}
}

func TestMacProxyCheck(t *testing.T) {
	for _, invalid := range []string{"host:2080", "127.0.0.1:0", "127.0.0.1:65536", "127.0.0.1"} {
		if _, err := TargetPort(invalid); err == nil {
			t.Errorf("accepted %q", invalid)
		}
	}
	port, err := TargetPort("127.0.0.1:2080")
	if err != nil || port != 2080 {
		t.Fatal(err)
	}
	cfg := (&macProxyRecord{Port: port}).desired()
	cfg["HTTPEnable"] = true
	if err := cfg.check(port); err != nil {
		t.Fatal(err)
	}
	cfg["HTTPEnable"] = false
	if !errors.Is(cfg.check(port), proxyerr.NotApplied) {
		t.Fatal("partially disabled proxy reported active")
	}
	cfg["ProxyAutoDiscoveryEnable"] = 1.0
	if !errors.Is(cfg.check(port), proxyerr.Changed) {
		t.Fatal("external proxy not detected")
	}
}

func TestMacProxyRestoreRetriesPublicationAfterCommit(t *testing.T) {
	m, services := fakeMacProxy(t)
	original := maps.Clone(services)
	if err := m.Enable(t.Context(), 2080, nil); err != nil {
		t.Fatal(err)
	}
	// Model two different stores: Commit updates the service preferences,
	// Apply publishes them to clients. The first two publications fail.
	effective := maps.Clone(services)
	commit := m.apply
	failure := errors.New("apply failed after commit")
	attempts := 0
	m.apply = func(changes map[string]macProxyChange) error {
		attempts++
		if attempts == 1 {
			if err := commit(changes); err != nil {
				return err
			}
		} else if len(changes) != 0 {
			t.Fatal("retry rewrote the already restored preferences")
		}
		if attempts <= 2 {
			return failure
		}
		effective = maps.Clone(services)
		return nil
	}
	for i := range 2 {
		if err := m.Clear(t.Context(), i != 0, 2080); !errors.Is(err, failure) {
			t.Fatalf("attempt %d: %v", i+1, err)
		}
		rec, err := readMacProxyRecord(m.recordPath())
		if err != nil || !rec.RestorePending || !reflect.DeepEqual(services, original) || effective["wifi-id"].Proxy.check(2080) != nil {
			t.Fatalf("lost pending publication after commit: %v", err)
		}
		// Nothing in memory survives to tell the new core to retry Apply.
		m.releaseOwner()
		m.active = 0
	}
	services["lan-id"] = macNetworkService{true, macProxyConfig{"HTTPProxy": "new.example.org"}}
	if err := m.Clear(t.Context(), true, 0); err != nil || !reflect.DeepEqual(effective, services) || attempts != 3 {
		t.Fatalf("pending publication did not recover current preferences: %v", err)
	}
	if _, err := os.Stat(m.recordPath()); !os.IsNotExist(err) {
		t.Fatal("journal retained after successful publication")
	}
}

func TestMacProxySharedOwnershipAcrossProfiles(t *testing.T) {
	config := t.TempDir()
	a, services := fakeMacProxy(t)
	original := maps.Clone(services)
	b, _ := fakeMacProxy(t)
	a.SetDataDir(config, t.TempDir())
	b.SetDataDir(config, t.TempDir())
	b.services, b.apply = a.services, a.apply
	if a.recordPath() != b.recordPath() || a.legacyPath == b.legacyPath {
		t.Fatal("profiles must share one recovery journal")
	}
	if err := a.Enable(t.Context(), 2080, nil); err != nil {
		t.Fatal(err)
	}
	// Even if the listener is momentarily down, the owner still holds the lock.
	if err := b.Enable(t.Context(), 2081, nil); err == nil {
		t.Fatal("second profile claimed an active proxy")
	}
	for _, staleOnly := range []bool{true, false} {
		if err := b.Clear(t.Context(), staleOnly, 0); err == nil || services["wifi-id"].Proxy.check(2080) != nil {
			t.Fatal("second profile cleared a live session")
		}
	}
	if err := a.Clear(t.Context(), false, 2080); err != nil || !reflect.DeepEqual(services, original) {
		t.Fatalf("first profile lost the original proxy: %v", err)
	}
	if err := b.Enable(t.Context(), 2081, nil); err != nil {
		t.Fatal(err)
	}
	// Simulate an abrupt exit. A different profile must be able to restore.
	b.releaseOwner()
	if err := a.Clear(t.Context(), true, 0); err != nil || !reflect.DeepEqual(services, original) {
		t.Fatalf("cross-profile crash recovery: %v", err)
	}
}

func TestMacProxyRecoversLegacyCustomDirectory(t *testing.T) {
	m, services := fakeMacProxy(t)
	original := maps.Clone(services)
	profile := m.dir
	if err := m.Enable(t.Context(), 2080, nil); err != nil {
		t.Fatal(err)
	}
	m.releaseOwner()
	m.active = 0
	m.SetDataDir(t.TempDir(), profile)
	if err := m.Clear(t.Context(), true, 0); err != nil || !reflect.DeepEqual(services, original) {
		t.Fatalf("legacy proxy was not restored: %v", err)
	}
	if _, err := os.Stat(m.legacyPath); !os.IsNotExist(err) {
		t.Fatal("legacy journal was not consumed")
	}
}
