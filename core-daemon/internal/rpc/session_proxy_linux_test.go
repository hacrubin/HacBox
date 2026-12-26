package rpc

import (
	"bytes"
	"encoding/json"
	"errors"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestLinuxServiceProxyToggleNotifiesOtherDesktop(t *testing.T) {
	t.Setenv("HACBOX_SYSTEMD_SERVICE", "1")
	s := testAgentServer(t)
	var output bytes.Buffer
	observer := &clientConn{writer: &output, authed: true}
	s.addClient(observer)
	defer s.removeClient(observer)
	enabled := !s.store.Settings().SystemProxyEnabled
	raw, _ := json.Marshal(map[string]any{"fields": []string{"systemProxyEnabled"}, "settings": map[string]bool{"systemProxyEnabled": enabled}})
	if _, err := s.dispatchFrom(&clientConn{authed: true}, "settings/update", raw); err != nil {
		t.Fatal(err)
	}
	select {
	case <-observer.enqueueNotification([]byte("\n"), true, s.stopCh, true):
	case <-time.After(3 * time.Second):
		t.Fatal("desktop notification timed out")
	}
	if !bytes.Contains(output.Bytes(), []byte(`"event/stateSync"`)) || s.store.Settings().SystemProxyEnabled != enabled {
		t.Fatal("observer did not receive the updated proxy settings")
	}
}

func TestLinuxServiceProxyNeedsCurrentSessionConfirmation(t *testing.T) {
	t.Setenv("HACBOX_SYSTEMD_SERVICE", "1")
	s := newIsolatedRPCServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.SystemProxyEnabled = true
		st.MixedPort = 2080
	}); err != nil {
		t.Fatal(err)
	}
	s.state = model.StateRunning
	s.controllerEpoch = 7
	s.activeSysProxy = true
	s.activeSysProxyTarget = "127.0.0.1:2080"
	if s.manageSysProxyInCore() || s.currentStatus().SystemProxyActive {
		t.Fatal("systemd proxy intent was mistaken for an applied proxy")
	}
	desktop := &clientConn{authed: true}
	if _, err := s.dispatchFrom(desktop, "core/reclaimSystemProxy", nil); !errors.Is(err, errAgentNeedsDesktop) {
		t.Fatalf("delegated reclaim returned %v", err)
	}
	report := func(sender *clientConn, target string, epoch uint64, active bool) error {
		raw, _ := json.Marshal(map[string]any{"controllerEpoch": epoch, "target": target, "active": active})
		_, err := s.dispatchFrom(sender, "core/reportSystemProxy", raw)
		return err
	}
	for _, c := range []*clientConn{nil, {}, {authed: true, isAgent: true}} {
		if err := report(c, s.activeSysProxyTarget, 7, true); !errors.Is(err, errAgentNeedsDesktop) {
			t.Fatalf("non-desktop report: %v", err)
		}
	}
	for _, tc := range []struct {
		target       string
		epoch        uint64
		active, want bool
	}{
		{"127.0.0.1:2080", 6, true, false},
		{"127.0.0.1:2081", 7, true, false},
		{"127.0.0.1:2080", 7, true, true},
		{"127.0.0.1:2080", 6, false, true},
		{"127.0.0.1:2080", 7, false, false},
	} {
		if err := report(desktop, tc.target, tc.epoch, tc.active); err != nil {
			t.Fatal(err)
		}
		if s.currentStatus().SystemProxyActive != tc.want {
			t.Fatalf("unexpected proxy state after %+v", tc)
		}
	}
	s.state = model.StateStopped
	if err := report(desktop, s.activeSysProxyTarget, 7, true); err != nil || s.sessionProxyVerified {
		t.Fatalf("late report after stop: %v", err)
	}
}
