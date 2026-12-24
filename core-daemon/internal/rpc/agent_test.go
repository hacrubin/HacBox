package rpc

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func testAgentServer(t *testing.T) *Server {
	t.Helper()
	s, err := NewServer(t.TempDir(), "", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Shutdown)
	// A stopped, valid candidate with no proxy listeners or network drivers.
	_, err = s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "DIRECT"
		st.SystemProxyEnabled = false
		st.WinBridgeEnabled = false
		st.TunEnabled = false
	})
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func setAgent(t *testing.T, s *Server, enabled bool, scope string) {
	t.Helper()
	cfg := model.DefaultAgentControl()
	cfg.Enabled = enabled
	cfg.Permission = scope
	cfg.MaxSnapshots = 2
	b, _ := json.Marshal(map[string]any{"fields": []string{"agentControl"}, "settings": map[string]any{"agentControl": cfg}})
	if _, err := s.dispatch("settings/update", b); err != nil {
		t.Fatal(err)
	}
}

func readAgent(t *testing.T, s *Server) agentEndpointFile {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(s.dataDir, "agent-endpoint.json"))
	var ep agentEndpointFile
	if err != nil || json.Unmarshal(b, &ep) != nil || ep.ProtocolVersion != 1 || len(ep.Token) != 64 || ep.BinarySHA256 == "" || !strings.HasPrefix(ep.Addr, "127.0.0.1:") {
		t.Fatal("bad agent endpoint", err)
	}
	return ep
}

type agentWire struct {
	net.Conn
	decoder *json.Decoder
}

func openAgent(t *testing.T, ep agentEndpointFile) *agentWire {
	t.Helper()
	conn, err := net.DialTimeout("tcp4", ep.Addr, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return &agentWire{conn, json.NewDecoder(conn)}
}

func (w *agentWire) call(t *testing.T, method string, p any, code int) json.RawMessage {
	t.Helper()
	_ = w.SetDeadline(time.Now().Add(10 * time.Second))
	if err := json.NewEncoder(w).Encode(map[string]any{"jsonrpc": "2.0", "method": method, "params": p, "id": 1}); err != nil {
		t.Fatal(err)
	}
	var res struct {
		ID     int
		Result json.RawMessage
		Error  *RPCError
	}
	if err := w.decoder.Decode(&res); err != nil {
		t.Fatal(method, err)
	}
	got := 0
	if res.Error != nil {
		got = res.Error.Code
	}
	if got != code || res.ID != 1 {
		t.Fatalf("%s: got %d, want %d (id %d)", method, got, code, res.ID)
	}
	return res.Result
}

func (w *agentWire) disconnected(t *testing.T) {
	t.Helper()
	_ = w.SetReadDeadline(time.Now().Add(time.Second))
	var v any
	if err := w.decoder.Decode(&v); err == nil || os.IsTimeout(err) {
		t.Fatal("connection still open or leaked notification")
	}
}

func loginAgent(t *testing.T, s *Server) *agentWire {
	t.Helper()
	ep := readAgent(t, s)
	c := openAgent(t, ep)
	c.call(t, "auth", map[string]string{"token": ep.Token}, 0)
	return c
}

func TestAgentLifetimeAndAccess(t *testing.T) {
	s := testAgentServer(t)
	path := filepath.Join(s.dataDir, "agent-endpoint.json")
	s.startAgent()
	if _, err := os.Stat(path); !os.IsNotExist(err) || s.agent.ep != nil {
		t.Fatal("default access")
	}
	setAgent(t, s, true, "control")
	ep := readAgent(t, s)
	if ep.Token == s.authToken {
		t.Fatal("shared token")
	}
	bad := openAgent(t, ep)
	bad.call(t, "auth", map[string]string{"token": "incorrect"}, -32001)
	bad.disconnected(t)
	c := loginAgent(t, s)
	for _, method := range []string{"state/get", "backup/export", "profile/exportLink", "profiles/exportLinks", "privilege/install", "sync/push", "agent/rotateToken", "agent/subscription/add", "agent/ruleset/update", "core/probeStatus"} {
		c.call(t, method, nil, -32003)
	}
	for _, key := range []string{"webdavPassword", "syncEncryptionPassword", "tailscale", "tailscale.authKey", "externalController", "externalController.native.secret", "agentControl", "AgentControl", "overrideJson"} {
		c.call(t, "agent/settings/update", map[string]any{"settings": map[string]any{key: "forbidden"}}, -32003)
	}
	if _, err := s.dispatch("agent/rotateToken", nil); err != nil {
		t.Fatal(err)
	}
	c.disconnected(t)
	fresh := readAgent(t, s)
	if fresh.Token == ep.Token {
		t.Fatal("token not rotated")
	}
	old := openAgent(t, fresh)
	old.call(t, "auth", map[string]string{"token": ep.Token}, -32001)
	old.disconnected(t)
	c = loginAgent(t, s)
	setAgent(t, s, true, "unrecognized")
	c.disconnected(t)
	if readAgent(t, s).Permission != "readonly" {
		t.Fatal("expected readonly")
	}
	c = loginAgent(t, s)
	c.call(t, "agent/ping", nil, 0)
	c.call(t, "agent/mode/set", map[string]string{"mode": "DIRECT"}, -32003)
	setAgent(t, s, false, "control")
	c.disconnected(t)
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("stale endpoint")
	}
	if conn, err := net.DialTimeout("tcp4", fresh.Addr, time.Second); err == nil {
		conn.Close()
		t.Fatal("old listener active")
	}
}

func TestAgentTransactionAndDesktop(t *testing.T) {
	s := testAgentServer(t)
	server, desktop := net.Pipe()
	done := make(chan error, 1)
	go func() { done <- s.ServeStdio(server, server) }()
	defer func() { desktop.Close(); server.Close(); <-done }()
	notifications := make(chan string, 100)
	go func() {
		d := json.NewDecoder(desktop)
		for {
			var n Notification
			if d.Decode(&n) != nil {
				return
			}
			notifications <- n.Method
		}
	}()
	waitForCondition(t, 3*time.Second, "desktop attached", func() bool { s.clientsMu.RLock(); defer s.clientsMu.RUnlock(); return len(s.clients) == 1 })
	setAgent(t, s, true, "control")
	c := loginAgent(t, s)
	c.call(t, "agent/settings/update", map[string]any{"dry_run": true, "settings": map[string]any{"sniffEnabled": false}}, -32602)
	before := s.store.Settings()
	path := filepath.Join(s.dataDir, "hacbox-state.json")
	original, _ := os.ReadFile(path)
	for _, dry := range []bool{true, false} {
		c.call(t, "agent/settings/update", map[string]any{"dryRun": dry, "settings": map[string]any{"mixedPort": -1}}, -32005)
	}
	patch := map[string]any{"dryRun": true, "settings": map[string]any{"sniffEnabled": !before.SniffEnabled}}
	c.call(t, "agent/settings/update", patch, 0)
	now, _ := os.ReadFile(path)
	if !bytes.Equal(now, original) || len(s.history().IDs()) != 0 || len(s.history().List(10, false, "control")) != 0 {
		t.Fatal("candidate wrote state")
	}
	patch["dryRun"] = false
	result := c.call(t, "agent/settings/update", patch, 0)
	var change struct{ SnapshotID string }
	if json.Unmarshal(result, &change) != nil || change.SnapshotID == "" || s.store.Settings().SniffEnabled == before.SniffEnabled {
		t.Fatal("candidate not committed")
	}
	want := map[string]bool{"agent/action": true, "event/stateSync": true}
	timeout := time.After(4 * time.Second)
	for len(want) > 0 {
		select {
		case method := <-notifications:
			delete(want, method)
		case <-timeout:
			t.Fatalf("missing desktop events %v", want)
		}
	}
	c.call(t, "agent/rollback/apply", map[string]string{"snapshotId": change.SnapshotID}, 0)
	if s.store.Settings().SniffEnabled != before.SniffEnabled {
		t.Fatal("rollback failed")
	}
	c.call(t, "agent/routing/ruleSave", map[string]any{"matchType": "domain", "value": "example.invalid", "outbound": "direct"}, 0)
	if len(s.history().IDs()) != 2 {
		t.Fatal("retention bound")
	}
	if _, err := s.dispatch("agent/rollback/apply", []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if len(s.history().List(50, false, "control")) != 4 {
		t.Fatal("audit mismatch")
	}
}

func TestAgentHeadlessGuardAndCleanup(t *testing.T) {
	s := testAgentServer(t)
	if f, err := GuardHeadless(s.dataDir, true); err == nil {
		f.Close()
		t.Fatal("opt-in bypass")
	}
	_, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.AgentControl.Enabled = true })
	if err != nil {
		t.Fatal(err)
	}
	f, err := GuardHeadless(s.dataDir, true)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if other, err := GuardHeadless(s.dataDir, true); err == nil {
		other.Close()
		t.Fatal("second owner")
	}
	if err := s.resetAgent(false); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.dataDir, "agent-endpoint.json")
	replacement := []byte(fmt.Sprintf("{%q:2}", "generation"))
	if err := os.WriteFile(path, replacement, 0600); err != nil {
		t.Fatal(err)
	}
	s.Shutdown()
	b, _ := os.ReadFile(path)
	if !bytes.Equal(b, replacement) {
		t.Fatal("removed newer endpoint")
	}
}

func TestAgentPartialSettingsDoNotReviveStalePermissions(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "readonly")
	if _, err := s.dispatch("settings/update", []byte(`{"fields":["agentControl.enabled"],"settings":{"agentControl":{"enabled":false,"permission":"admin"}}}`)); err != nil {
		t.Fatal(err)
	}
	cfg := s.store.Settings().AgentControl
	if cfg.Enabled || cfg.Permission != "readonly" || cfg.MaxSnapshots != 2 {
		t.Fatal("stale scope or unrelated setting applied")
	}
	if _, err := s.dispatch("settings/update", []byte(`{"fields":["agentControl.permission"],"settings":{"agentControl":{"enabled":true,"permission":"control"}}}`)); err != nil {
		t.Fatal(err)
	}
	cfg = s.store.Settings().AgentControl
	if cfg.Enabled || cfg.Permission != "control" {
		t.Fatal("stale toggle re-enabled access")
	}
	if _, err := s.dispatch("settings/update", []byte(`{"fields":["agentControl.permission"],"settings":{"agentControl":{"enabled":true,"permission":null}}}`)); err != nil {
		t.Fatal(err)
	}
	cfg = s.store.Settings().AgentControl
	if cfg.Enabled || cfg.Permission != "readonly" || cfg.MaxSnapshots != 2 {
		t.Fatal("null permission granted access or changed unrelated settings")
	}
}

func TestAgentRuleAndAdminRollback(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "admin")
	c := loginAgent(t, s)
	before := s.store.Rules()
	c.call(t, "agent/routing/ruleSave", map[string]string{"matchType": "domain", "value": "example.invalid", "outbound": "block"}, 0)
	c.call(t, "agent/rollback/apply", nil, 0)
	if !reflect.DeepEqual(before, s.store.Rules()) {
		t.Fatal("rule order changed after restore")
	}
	// Rule reordering + rollback must preserve original order and reject out-of-range positions.
	if len(before) >= 2 {
		movedID := fmt.Sprintf("%d", before[len(before)-1].ID)
		c.call(t, "agent/routing/ruleMove", map[string]any{"id": movedID, "position": len(before)}, -32602)
		c.call(t, "agent/routing/ruleMove", map[string]any{"id": movedID, "position": 0}, 0)
		if after := s.store.Rules(); after[0].ID != before[len(before)-1].ID {
			t.Fatalf("ruleMove did not move rule %s to index 0", movedID)
		}
		c.call(t, "agent/rollback/apply", nil, 0)
		if !reflect.DeepEqual(before, s.store.Rules()) {
			t.Fatal("ruleMove rollback failed")
		}
	}
	// Safe Tailscale + ruleSetSource settings patch & rollback without exposing authKey.
	_, _ = s.store.UpdateSettings(func(st *model.AppSettings) { st.Tailscale.AuthKey = "tskey-fixture-secret" })
	c.call(t, "agent/settings/update", map[string]any{"settings": map[string]any{
		"ruleSetSource":                   "GITHUB_FIRST",
		"tailscaleDetourMode":             "PROXY",
		"tailscaleAcceptRoutes":           true,
		"tailscaleExitNodeAllowLanAccess": true,
	}}, 0)
	gotSettings := c.call(t, "agent/settings/get", nil, 0)
	if !bytes.Contains(gotSettings, []byte(`"GITHUB_FIRST"`)) || !bytes.Contains(gotSettings, []byte(`"tailscaleDetourMode":"PROXY"`)) || bytes.Contains(gotSettings, []byte("tskey-fixture-secret")) {
		t.Fatalf("unexpected settings view: %s", gotSettings)
	}
	c.call(t, "agent/settings/update", map[string]any{"settings": map[string]any{"remoteDns": "https://user:pw@resolver.example.test"}}, -32005)
	c.call(t, "agent/rollback/apply", nil, 0)
	stAfter := s.store.Settings()
	if stAfter.RuleSetSource != "JSDELIVR_FIRST" || stAfter.Tailscale.DetourMode != "DIRECT" || stAfter.Tailscale.AcceptRoutes || stAfter.Tailscale.ExitNodeAllowLanAccess || stAfter.Tailscale.AuthKey != "tskey-fixture-secret" {
		t.Fatalf("tailscale safe settings rollback corrupted state: %+v", stAfter.Tailscale)
	}
	c.call(t, "agent/settings/update", map[string]any{"settings": map[string]string{"webdavPassword": "not-allowed"}}, -32003)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`))
	}))
	defer server.Close()
	const tag = "agent-test"
	entry := model.RuleSetEntry{URL: server.URL + "/index.json", Tag: tag, SourceType: "REMOTE_URL", Format: "source"}
	if _, err := s.store.SaveCustomRuleSet(entry); err != nil {
		t.Fatal(err)
	}
	rsList := c.call(t, "agent/ruleset/list", nil, 0)
	if !bytes.Contains(rsList, []byte(`"geosite-private"`)) || !bytes.Contains(rsList, []byte(`"agent-test"`)) || bytes.Contains(rsList, []byte(server.URL)) {
		t.Fatalf("unexpected ruleset list or URL leak: %s", rsList)
	}
	res := c.call(t, "agent/ruleset/update", map[string]string{"tag": tag}, 0)
	if !s.rules.BackupLocalFiles(tag).HasJson || bytes.Contains(res, []byte(server.URL)) {
		t.Fatal("update or redaction failed")
	}
	var receipt struct{ SnapshotID string }
	if json.Unmarshal(res, &receipt) != nil || receipt.SnapshotID == "" {
		t.Fatal("missing receipt")
	}
	setAgent(t, s, true, "control")
	ctrl := loginAgent(t, s)
	params := map[string]string{"snapshotId": receipt.SnapshotID}
	ctrl.call(t, "agent/rollback/apply", params, -32003)
	setAgent(t, s, true, "admin")
	loginAgent(t, s).call(t, "agent/rollback/apply", params, 0)
	if s.rules.BackupLocalFiles(tag).HasJson || !reflect.DeepEqual(s.store.CustomRuleSets(), []model.RuleSetEntry{entry}) {
		t.Fatal("failed to restore rule set")
	}
}

func TestAgentServiceIsolation(t *testing.T) {
	s := testAgentServer(t)
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.AgentControl.Enabled = true }); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	if runtime.GOOS == "linux" {
		// Avoid the system service socket in /run even when tests run as root.
		t.Setenv("XDG_RUNTIME_DIR", t.TempDir())
		s.startAgent()
		tcp, local, err := s.openEndpointWithMode(filepath.Join(s.dataDir, "service-endpoint.json"), false)
		if err != nil {
			t.Fatal(err)
		}
		go func() { done <- s.serveListeners(tcp, local, nil, false) }()
	} else {
		go func() { done <- s.ServeTCPService(nil) }()
	}
	defer func() {
		s.Shutdown()
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	var service ServiceEndpointFile
	waitForCondition(t, 5*time.Second, "service endpoint", func() bool {
		raw, err := os.ReadFile(filepath.Join(s.dataDir, "service-endpoint.json"))
		return err == nil && json.Unmarshal(raw, &service) == nil
	})
	ep := readAgent(t, s)
	if service.Token == ep.Token || service.Addr == ep.Addr {
		t.Fatal("shared authority")
	}
	c := openAgent(t, ep)
	c.call(t, "auth", map[string]string{"token": service.Token}, -32001)
	c.disconnected(t)
	active := loginAgent(t, s)
	s.broadcast("event/stateSync", s.stateSnapshot())
	active.call(t, "agent/status", nil, 0)
}

func TestProjectAppSettingsFieldsSupportsTailscaleSubfields(t *testing.T) {
	base := model.DefaultAppSettings()
	base.Tailscale.Enabled = true
	base.Tailscale.Hostname = "desk-node"
	base.Tailscale.ControlUrl = "https://headscale.example"
	base.Tailscale.AuthKey = "tskey-auth-fixture-1234"
	base.Tailscale.ExitNode = "peer-1"

	incoming := model.DefaultAppSettings()
	incoming.Tailscale.AuthKey = ""
	incoming.Tailscale.Hostname = "should-not-overwrite"

	projected := projectAppSettingsFields(base, incoming, []string{"tailscale.authKey"})
	if projected.Tailscale.AuthKey != "" {
		t.Fatalf("expected tailscale.authKey cleared, got %q", projected.Tailscale.AuthKey)
	}
	if projected.Tailscale.Hostname != "desk-node" ||
		projected.Tailscale.ControlUrl != "https://headscale.example" ||
		projected.Tailscale.ExitNode != "peer-1" ||
		!projected.Tailscale.Enabled {
		t.Fatalf("unrelated tailscale fields were clobbered: %+v", projected.Tailscale)
	}
}

func TestProbeDoesNotSerializeControlOrPermitInvalidGroup(t *testing.T) {
	s := testAgentServer(t)
	groups := []model.OutboundGroupSnapshot{{Tag: "ga", All: []string{"auto", "direct"}}, {Tag: "auto", All: []string{"node_1"}}}
	if !probeableGroup(groups, "ga") || probeableGroup(groups, "absent") {
		t.Fatal("nested group mismatch")
	}
	groups[1].All = []string{"ga", "block"}
	if probeableGroup(groups, "ga") {
		t.Fatal("cyclic direct-only group cannot be tested")
	}
	entered, release, done := make(chan struct{}), make(chan struct{}), make(chan error, 1)
	key := [3]string{"agent/policy/test", "ga", ""}
	go func() { done <- s.probeOnce(key, func() error { close(entered); <-release; return nil }) }()
	<-entered
	defer func() {
		close(release)
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	if err := s.probeOnce([3]string{"agent/nodes/test", "", "1"}, func() error { t.Fatal("overlap"); return nil }); err != errProbeBusy {
		t.Fatal(err)
	}
	if !s.agent.writes.TryLock() {
		t.Fatal("probe blocked configuration")
	}
	s.agent.writes.Unlock()
	if _, err := s.agentRequest(nil, "agent/mode/set", json.RawMessage(`{"mode":"direct","dryRun":true}`)); err != nil {
		t.Fatal(err)
	}
}
