//go:build darwin

package rpc

import (
	"encoding/json"
	"errors"
	"net"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
)

func TestMacServiceChangesRequireIdleLeases(t *testing.T) {
	// Keep management isolated even if a guard regresses.
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	s := newIsolatedRPCServer(t)
	_, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.TunEnabled, st.SystemProxyEnabled = true, true
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ tun, proxy bool }{{true, false}, {false, true}, {true, true}, {false, false}} {
		s.tunActive = tc.tun
		s.sysProxy = &sysProxyDriver{isActive: func() bool { return tc.proxy }}
		want := "disconnect"
		if !tc.tun && !tc.proxy {
			want = "isolated"
		}
		for _, method := range []string{"privilege/install", "privilege/uninstall"} {
			if _, err := s.dispatch(method, nil); err == nil || !strings.Contains(err.Error(), want) {
				t.Errorf("%s %+v expected %s, got %v", method, tc, want, err)
			}
		}
	}
}

func TestMacProxyStartupRespectsDesktopIsolation(t *testing.T) {
	for _, tc := range []struct {
		mode, env string
		wantProxy bool
	}{
		{"isolated", "1", false},
		{"normal", "", true},
	} {
		t.Run(tc.mode, func(t *testing.T) {
			t.Setenv("HACBOX_ISOLATED_DESKTOP", tc.env)
			ln, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			port := ln.Addr().(*net.TCPAddr).Port
			_ = ln.Close()
			s := newIsolatedRPCServer(t)
			s.dataDir = t.TempDir()
			s.rules = engine.NewRuleSetManager(s.dataDir, "")
			s.stopCh = make(chan struct{})
			defer close(s.stopCh)
			active := false
			s.sysProxy = &sysProxyDriver{
				isActive: func() bool { return active },
				enable: func(host string, target int, _ []string, _ string) error {
					if !tc.wantProxy || host != "127.0.0.1" || target != port {
						t.Fatalf("unexpected proxy request for %s:%d", host, target)
					}
					active = true
					return nil
				},
				disable: func(string) error { active = false; return nil },
			}
			_, err = s.store.UpdateSettings(func(st *model.AppSettings) {
				st.SystemProxyEnabled = true
				st.OutboundMode = "DIRECT"
				st.MixedPort = port
			})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.startCore(); err != nil {
				t.Fatal(err)
			}
			defer s.engine.Stop()
			snap := s.stateSnapshot()
			if snap.Status.State != model.StateRunning || snap.Status.LastError != "" ||
				snap.Status.SystemProxyActive != tc.wantProxy || snap.Settings.SystemProxyEnabled != tc.wantProxy {
				t.Fatalf("incorrect startup: active=%v, warning=%q", snap.Status.SystemProxyActive, snap.Status.LastError)
			}
			if changed, err := s.reloadCoreIfRunningIfChanged(); err != nil || changed {
				t.Fatalf("unchanged proxy preset triggered reload: changed=%v, err=%v", changed, err)
			}
			if err := s.stopCore(); err != nil || active || !s.store.Settings().SystemProxyEnabled {
				t.Fatalf("stop did not release the proxy and retain the preset: %v", err)
			}
		})
	}
}

func TestMacIsolatedDesktopProxyPreset(t *testing.T) {
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	s := newIsolatedRPCServer(t)
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		enable: func(string, int, []string, string) error {
			t.Fatal("isolated desktop reached the system proxy driver")
			return nil
		},
	}
	for _, saved := range []bool{true, false} {
		_, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.SystemProxyEnabled = saved })
		if err != nil {
			t.Fatal(err)
		}
		if s.stateSnapshot().Settings.SystemProxyEnabled || s.probeStatusSnapshot()["systemProxyEnabled"] != false {
			t.Fatal("isolated snapshots advertised a system proxy")
		}
		for _, method := range []string{"settings/update", "core/reclaimSystemProxy"} {
			if _, err := s.dispatch(method, json.RawMessage(`{"fields":["systemProxyEnabled"],"settings":{"systemProxyEnabled":true}}`)); !errors.Is(err, sysproxy.ErrMacProxyIsolated) {
				t.Fatalf("%s: got %v", method, err)
			}
		}
		settings := s.stateSnapshot().Settings
		settings.StartMinimized = true
		params, err := json.Marshal(map[string]any{"settings": settings})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := s.dispatch("settings/update", params); err != nil {
			t.Fatal(err)
		}
		if got := s.store.Settings(); got.SystemProxyEnabled != saved || !got.StartMinimized {
			t.Fatal("unrelated update changed the saved system proxy preset")
		}
	}
}

func TestMacOSProxyRecoveryGuards(t *testing.T) {
	disabled := 0
	s := &Server{
		sysProxy:       &sysProxyDriver{disable: func(string) error { disabled++; return nil }},
		state:          model.StateRunning,
		activeSysProxy: true, activeSysProxyTarget: "127.0.0.1:2080",
		runtimeGen: 2, powerEpoch: 3,
	}
	s.restoreBackgroundProxy(2, 3, false) // a healthy wake never rewrites preferences
	s.restoreBackgroundProxy(2, 3, true)  // still running
	s.state = model.StateStopped
	s.restoreBackgroundProxy(1, 3, true)
	s.restoreBackgroundProxy(2, 2, true)
	s.wantRunningAfterRecovery = true
	s.restoreBackgroundProxy(2, 3, true)
	if disabled != 0 || !s.activeSysProxy {
		t.Fatal("released a live or recovering proxy")
	}
	s.wantRunningAfterRecovery = false
	s.restoreBackgroundProxy(2, 3, true)
	s.restoreBackgroundProxy(2, 3, true)
	if disabled != 1 || s.activeSysProxy || s.activeSysProxyTarget != "" {
		t.Fatal("expected one cleanup after retry exhaustion")
	}
}
