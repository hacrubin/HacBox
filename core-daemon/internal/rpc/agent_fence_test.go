package rpc

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

func TestAgentUndoToEmptyStore(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	if st := s.store.Settings(); st.OutboundMode != "RULE" || len(s.store.Profiles()) != 0 {
		t.Fatal("expected fresh store")
	}
	change, err := s.agentWrite(nil, "agent/mode/set", "control", agentParams{Mode: "DIRECT"})
	if err != nil {
		t.Fatal(err)
	}
	id := change.(map[string]any)["snapshotId"].(string)
	for _, dry := range []bool{true, false} {
		if _, err := s.agentWrite(nil, "agent/rollback/apply", "control", agentParams{SnapshotID: id, DryRun: dry}); err != nil {
			t.Fatalf("restore empty store: %v", err)
		}
	}
	if s.store.Settings().OutboundMode != "RULE" {
		t.Fatal("validation changed saved mode")
	}
	if _, err := s.agentWrite(nil, "agent/core/start", "control", agentParams{DryRun: true}); !errors.Is(err, agent.ErrConfig) {
		t.Fatal("start without a node should be rejected")
	}
}

func TestAgentRevokedWhileWaitingForCore(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "control")
	s.agent.mu.Lock()
	ep := s.agent.ep
	s.agent.mu.Unlock()
	s.opMu.Lock()
	before := s.stopGen
	done := make(chan *RPCError, 1)
	go func() { _, err := s.agentRequest(ep, "agent/core/stop", nil); done <- err }()
	deadline := time.Now().Add(4 * time.Second)
	// The write lock signals an authorized request queued behind opMu.
	for s.agent.writes.TryLock() {
		s.agent.writes.Unlock()
		if time.Now().After(deadline) {
			s.opMu.Unlock()
			t.Fatal("operation was not queued")
		}
		time.Sleep(time.Millisecond)
	}
	err := s.resetAgent(true)
	s.opMu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	if err := <-done; err == nil || err.Code != -32003 {
		t.Fatalf("queued stop after rotation returned %v", err)
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if s.stopGen != before || len(s.history().IDs()) != 0 {
		t.Fatal("revoked operation had side effects")
	}
}

func TestAgentRevokedDuringRuleSetDownload(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	s.agent.mu.Lock()
	ep := s.agent.ep
	s.agent.mu.Unlock()
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case started <- struct{}{}:
		default:
		}
		<-release
		_, _ = io.WriteString(w, `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`)
	}))
	defer srv.Close()
	entry := model.RuleSetEntry{Tag: "review", Format: "source", SourceType: "REMOTE_URL", URL: srv.URL + "/review.json"}
	if _, err := s.store.SaveCustomRuleSet(entry); err != nil {
		close(release)
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := s.agentWrite(ep, "agent/ruleset/update", "admin", agentParams{Tag: entry.Tag})
		done <- err
	}()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		close(release)
		t.Fatal("fetch did not start")
	}
	err := s.resetAgent(true)
	close(release)
	if err != nil {
		t.Fatal(err)
	}
	if err := <-done; !errors.Is(err, agent.ErrDenied) {
		t.Fatalf("revoked update returned %v", err)
	}
	if s.rules.BackupLocalFiles(entry.Tag).HasJson || s.store.CustomRuleSets()[0].Ready || len(s.history().IDs()) != 0 {
		t.Fatal("published after revocation")
	}
}

func TestAgentRejectsAmbiguousRollback(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "control")
	c := loginAgent(t, s)
	c.call(t, "agent/settings/update", map[string]any{"settings": map[string]any{"sniffEnabled": false}}, 0)
	for _, raw := range []string{`{"snapshotId":null}`, `{"snapshotId":""}`, `{"groupId":1}`, `{"dryRun":true,"dryRun":false}`, `{"dryRun":null}`, `{"DRYRUN":true,"dryrun":false}`} {
		c.call(t, "agent/rollback/apply", json.RawMessage(raw), -32602)
	}
	if s.store.Settings().SniffEnabled {
		t.Fatal("malformed rollback overwrote settings")
	}
}

func TestAgentDetachedServiceProxy(t *testing.T) {
	s := newTestRPCServer(t)
	settings, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.SystemProxyEnabled = true })
	if err != nil {
		t.Fatal(err)
	}
	s.state = model.StateStopped
	if !errors.Is(s.checkAgentDesktopLocked("agent/core/start", s.store), errAgentNeedsDesktop) {
		t.Fatal("detached service cannot set the desktop proxy")
	}
	s.state = model.StateRunning
	s.activeSysProxy = true
	s.activeSysProxyTarget = fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
	s.activeSysProxyBypass = s.effectiveSysProxyBypassDomains(settings)
	if err := s.checkAgentDesktopLocked("agent/core/reload", s.store); err != nil {
		t.Fatal(err)
	}
	next, _ := s.store.PrepareSubscription()
	if _, err := next.UpdateSettings(func(st *model.AppSettings) { st.SystemProxyEnabled = false }); err != nil {
		t.Fatal(err)
	}
	cc := &clientConn{}
	s.addClient(cc)
	for _, kind := range []string{"probe", "muted", "desktop"} {
		cc.authed = kind != "probe"
		cc.muted.Store(kind == "muted")
		for _, method := range []string{"agent/core/stop", "agent/settings/update", "agent/rollback/apply"} {
			err := s.checkAgentDesktopLocked(method, next)
			if (err == nil) != (kind == "desktop") {
				t.Fatalf("%s with %s: %v", method, kind, err)
			}
		}
	}
}

func TestAgentRevokedBeforeSubscriptionCommit(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	s.agent.mu.Lock()
	ep := s.agent.ep
	s.agent.mu.Unlock()
	s.trafficMu.Lock()
	done := make(chan error, 1)
	go func() {
		_, err := s.agentWrite(ep, "agent/subscription/importText", "admin", agentParams{Text: "proxies:\n  - {name: Entry, type: socks5, server: entry.example, port: 1080}\n"})
		done <- err
	}()
	deadline := time.Now().Add(4 * time.Second)
	for len(s.history().IDs()) == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if len(s.history().IDs()) == 0 {
		s.trafficMu.Unlock()
		t.Fatal("subscription never reached commit")
	}
	err := s.resetAgent(true)
	s.trafficMu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	if err := <-done; !errors.Is(err, agent.ErrDenied) {
		t.Fatalf("queued import after rotation returned %v", err)
	}
	if len(s.store.Profiles()) != 0 || len(s.history().IDs()) != 0 {
		t.Fatal("revoked subscription was published")
	}
}

func TestAgentRuleSetCommitFailureRestoresFiles(t *testing.T) {
	s := testAgentServer(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`)
	}))
	defer server.Close()
	entry := model.RuleSetEntry{Tag: "restore", Format: "source", SourceType: "REMOTE_URL", URL: server.URL + "/test.json"}
	if _, err := s.store.SaveCustomRuleSet(entry); err != nil {
		t.Fatal(err)
	}
	prior := s.rules.BackupLocalFiles(entry.Tag)
	prior.HasJson, prior.JsonAbsent, prior.JsonData = true, false, []byte(`{"version":2,"rules":[]}`)
	if err := s.rules.RestoreLocalFiles(prior); err != nil {
		t.Fatal(err)
	}
	lock, err := userfile.Lock(filepath.Join(s.dataDir, "hacbox-state.json.lock"), true)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	if _, err := s.agentWrite(nil, "agent/ruleset/update", "admin", agentParams{Tag: entry.Tag}); err == nil {
		t.Fatal("expected store commit failure")
	}
	after := s.rules.BackupLocalFiles(entry.Tag)
	if string(after.JsonData) != string(prior.JsonData) || after.HasSrs || s.store.CustomRuleSets()[0].Ready || len(s.history().IDs()) != 0 {
		t.Fatal("failed commit leaked rule-set changes")
	}
}

func TestAgentRevocationSurvivesFailedSettingsReload(t *testing.T) {
	var before model.AppSettings
	before.AgentControl = model.DefaultAgentControl()
	before.AgentControl.Enabled = true
	before.AgentControl.Permission = "admin"
	before.MixedPort = 8000
	for _, field := range []string{"enabled", "permission", "headless"} {
		next := before
		next.MixedPort++
		switch field {
		case "enabled":
			next.AgentControl.Enabled = false
		case "permission":
			next.AgentControl.Permission = "readonly"
		case "headless":
			next.AgentControl.AllowHeadlessStart = false
		}
		current := next
		rollbackAppSettingsFields(&current, before, next)
		if current.MixedPort != before.MixedPort || current.AgentControl != next.AgentControl {
			t.Errorf("reload failure undid %s revocation", field)
		}
		current = before
		rollbackAppSettingsFields(&current, next, before)
		if current.AgentControl != next.AgentControl {
			t.Errorf("failed grant retained %s", field)
		}
	}
}

func TestAgentStaleBulkSettingsCannotReenable(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	stale := s.store.Settings()
	setAgent(t, s, false, "readonly")
	stale.SniffEnabled = !stale.SniffEnabled
	raw, err := json.Marshal(map[string]any{"settings": stale})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.dispatch("settings/update", raw); err != nil {
		t.Fatal(err)
	}
	updated := s.store.Settings()
	if updated.SniffEnabled != stale.SniffEnabled || updated.AgentControl.Enabled || updated.AgentControl.Permission != "readonly" {
		t.Fatal("stale full settings overwrote agent access")
	}
}
