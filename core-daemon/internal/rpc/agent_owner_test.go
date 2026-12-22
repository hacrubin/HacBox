package rpc

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func otherAgentServer(t *testing.T, dir string) *Server {
	t.Helper()
	peer, err := NewServer(dir, "", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(peer.Shutdown)
	return peer
}

func TestAgentOwnerReservation(t *testing.T) {
	first := testAgentServer(t)
	second := otherAgentServer(t, first.dataDir)
	cfg := first.store.Settings().AgentControl
	release, err := first.guardAgentControl(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if unlock, err := second.guardAgentControl(cfg); err == nil {
		unlock()
		t.Fatal("two owners acquired the same settings transaction")
	}
	// Even a failed save that never opened a listener must release its lock.
	release()
	setAgent(t, second, true, "admin")
	session := loginAgent(t, second)
	if unlock, err := first.guardAgentControl(cfg); err == nil {
		unlock()
		t.Fatal("new listener did not retain ownership")
	}
	session.call(t, "agent/ping", nil, 0)
}

func TestAgentOwnerHandoffRejectsStalePermission(t *testing.T) {
	first := testAgentServer(t)
	setAgent(t, first, true, "admin")
	waiting := otherAgentServer(t, first.dataDir)
	if err := waiting.resetAgent(false); err == nil {
		t.Fatal("concurrent listener")
	}
	before := readAgent(t, first)
	if err := waiting.store.Flush(); err != nil {
		t.Fatal(err)
	}
	if _, err := waiting.dispatch("settings/update", []byte(`{"fields":["agentControl.enabled"],"settings":{"agentControl":{"enabled":false}}}`)); err == nil {
		t.Fatal("non-owner accepted an opt-out while admin remained live")
	}
	if readAgent(t, first).Token != before.Token {
		t.Fatal("non-owner replaced the active endpoint")
	}
	loginAgent(t, first).call(t, "agent/ping", nil, 0)
	setAgent(t, first, true, "readonly")
	first.Shutdown()

	if err := waiting.resetAgent(false); !errors.Is(err, errAgentOwner) {
		t.Fatalf("stale admin claim: %v", err)
	}
	if _, err := os.Stat(filepath.Join(first.dataDir, "agent-endpoint.json")); !os.IsNotExist(err) {
		t.Fatal("stale endpoint published")
	}
	next := otherAgentServer(t, first.dataDir)
	if err := next.resetAgent(false); err != nil {
		t.Fatal(err)
	}
	after := readAgent(t, next)
	if after.Token == before.Token || after.Permission != "readonly" {
		t.Fatal("wrong generation")
	}
	loginAgent(t, next).call(t, "agent/core/start", nil, -32003)
}

func TestAgentOwnerRevocationBetweenRequests(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "control")
	session := loginAgent(t, s)
	session.call(t, "agent/ping", nil, 0)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.SniffEnabled = !st.SniffEnabled }); err != nil {
		t.Fatal(err)
	}
	session.call(t, "agent/ping", nil, 0)
	// Model a persisted opt-out from an older process without a shared lock.
	other, err := store.Open(s.dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = other.UpdateSettings(func(st *model.AppSettings) { st.AgentControl.Enabled = false }); err != nil {
		t.Fatal(err)
	}
	if err := json.NewEncoder(session).Encode(Request{JSONRPC: "2.0", ID: 2, Method: "agent/ping"}); err != nil {
		t.Fatal(err)
	}
	session.disconnected(t)
	if err := s.resetAgent(true); !errors.Is(err, errAgentOwner) {
		t.Fatalf("rotation resurrected opt-out: %v", err)
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, "agent-endpoint.json")); !os.IsNotExist(err) {
		t.Fatal("descriptor remained after opt-out")
	}
}

func TestAgentHeadlessAllowsServiceHandoffAfterPublication(t *testing.T) {
	s := testAgentServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.AgentControl.Enabled = true }); err != nil {
		t.Fatal(err)
	}
	guard, err := GuardHeadless(s.dataDir, true)
	if err != nil {
		t.Fatal(err)
	}
	defer guard.Close()
	if other, err := GuardHeadless(s.dataDir, false); err == nil {
		other.Close()
		t.Fatal("another core started before publication")
	}

	done := make(chan error, 1)
	go func() { done <- s.ServeHeadless(guard) }()
	shutdown := func() {
		s.ShutdownHeadless()
		if err := <-done; err != nil {
			t.Errorf("headless: %v", err)
		}
	}
	var service *CoreGuard
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		service, err = GuardHeadless(s.dataDir, false)
		if err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if service == nil {
		shutdown()
		t.Fatal("service could not acquire a shared lock", err)
	}
	defer service.Close()
	for _, name := range []string{"background-endpoint.json", "agent-endpoint.json"} {
		if _, err := os.Stat(filepath.Join(s.dataDir, name)); err != nil {
			t.Error("premature handoff", err)
		}
	}
	shutdown()
	// With descriptors gone, each shared guard must independently prevent
	// a new headless launch, including a handoff with a single remaining core.
	for _, current := range []*CoreGuard{service, guard} {
		if other, err := GuardHeadless(s.dataDir, true); err == nil {
			other.Close()
			t.Fatal("headless launch overlapped a running core")
		}
		current.Close()
	}
	fresh, err := GuardHeadless(s.dataDir, true)
	if err != nil {
		t.Fatalf("startup lock leaked after shutdown: %v", err)
	}
	fresh.Close()
}

func TestAgentHeadlessExclusiveDuringLockSwitch(t *testing.T) {
	s := testAgentServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.AgentControl.Enabled = true }); err != nil {
		t.Fatal(err)
	}
	guard, err := GuardHeadless(s.dataDir, true)
	if err != nil {
		t.Fatal(err)
	}
	defer guard.Close()
	// Simulate the gap between the two OS calls, without any live descriptor
	// or agent lock that would mask a missing startup guard.
	if err := guard.core.Close(); err != nil {
		t.Fatal(err)
	}
	guard.core = nil
	if other, err := GuardHeadless(s.dataDir, true); err == nil {
		other.Close()
		t.Fatal("second headless launch in lock conversion gap")
	}
}

func TestAgentHeadlessRechecksPermission(t *testing.T) {
	s := testAgentServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.AgentControl.Enabled = true
		st.AgentControl.Permission = "readonly"
	}); err != nil {
		t.Fatal(err)
	}
	if guard, err := GuardHeadless(s.dataDir, true); err == nil {
		guard.Close()
		t.Fatal("readonly start guard")
	}
	// Keep the test from opening any listeners if the second check regresses.
	s.execPath = ""
	if err := s.ServeHeadless(nil); err == nil || err.Error() != "headless access disabled" {
		t.Fatalf("readonly headless startup: %v", err)
	}
}
