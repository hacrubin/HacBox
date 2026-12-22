package rpc

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/sagernet/sing-box/common/srs"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

func TestAgentRuntimeOnlyKeepsUndo(t *testing.T) {
	s := testAgentServer(t)
	setAgent(t, s, true, "control")
	c := loginAgent(t, s)
	var receipt struct{ SnapshotID string }
	before := s.store.Settings().SniffEnabled
	raw := c.call(t, "agent/settings/update", map[string]any{"settings": map[string]any{"sniffEnabled": !before}}, 0)
	if json.Unmarshal(raw, &receipt) != nil || receipt.SnapshotID == "" {
		t.Fatal("missing config snapshot")
	}
	for i := 0; i < 5; i++ {
		raw = c.call(t, "agent/diag/closeConnection", map[string]any{"id": "all"}, 0)
		var runtime struct {
			SnapshotID string
			CanUndo    bool
		}
		if json.Unmarshal(raw, &runtime) != nil || runtime.SnapshotID != "" || runtime.CanUndo {
			t.Error("non-undoable operation advertised a snapshot")
		}
	}
	if ids := s.history().IDs(); len(ids) != 1 || ids[0] != receipt.SnapshotID {
		t.Fatalf("lost rollback point, got %d snapshots", len(ids))
	}
	list := s.history().List(10, false, "control")
	if len(list) != 6 || list[0].ID == "" || list[0].CanUndo || list[0].SnapshotID != "" {
		t.Fatal("runtime actions missing from audit")
	}
	// Snapshot discovery must outlive audit rotation.
	if err := os.Truncate(filepath.Join(s.dataDir, "logs", "agent-audit.jsonl"), 0); err != nil {
		t.Fatal(err)
	}
	c.call(t, "agent/rollback/apply", nil, 0)
	if s.store.Settings().SniffEnabled != before {
		t.Fatal("undo did not restore settings")
	}
}

func TestAgentEmergencyOperationsOnEmptyStore(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.OverrideJson = "{" }); err != nil {
		t.Fatal(err)
	}
	for _, dry := range []bool{true, false} {
		for _, method := range []string{"agent/core/stop", "agent/core/resetNetwork", "agent/diag/closeConnection"} {
			if _, err := s.agentWrite(nil, method, "control", agentParams{ID: "all", DryRun: dry}); err != nil {
				t.Errorf("%s: %v", method, err)
			}
		}
		if dry && (s.stopGen != 0 || len(s.history().List(10, false, "control")) != 0) {
			t.Fatal("dry run changed runtime or audit")
		}
	}
	if len(s.history().IDs()) != 0 || s.stopGen != 1 {
		t.Fatal("stop must execute once without a snapshot")
	}
	if _, err := s.agentRequest(nil, "agent/policy/test", json.RawMessage(`{"group":"test"}`)); err == nil || err.Code != -32012 {
		t.Fatalf("expected core_stopped, got %v", err)
	}
	if _, err := s.agentWrite(nil, "agent/core/start", "control", agentParams{DryRun: true}); err != agent.ErrConfig {
		t.Fatal("invalid start accepted")
	}
}

func TestAgentNestedSwitchesPreserveAccess(t *testing.T) {
	s := testAgentServer(t)
	for _, field := range []string{"allowHeadlessStart", "notifyGuiOnWrite"} {
		raw, _ := json.Marshal(map[string]any{"fields": []string{"agentControl." + field}, "settings": map[string]any{"agentControl": map[string]any{"enabled": true, "permission": "admin", field: false}}})
		if _, err := s.dispatch("settings/update", raw); err != nil {
			t.Fatal(err)
		}
	}
	st := s.store.Settings().AgentControl
	if st.Enabled || st.Permission != "control" || st.NotifyGuiOnWrite || st.AllowHeadlessStart {
		t.Fatal("partial update ignored or modified unrelated access")
	}
}

func TestAgentDesktopSaveSyncsOnlyOtherClients(t *testing.T) {
	s := testAgentServer(t)
	var origin, peer bytes.Buffer
	sender := &clientConn{writer: &origin, authed: true}
	observer := &clientConn{writer: &peer, authed: true}
	s.addClient(sender)
	s.addClient(observer)
	defer s.removeClient(sender)
	defer s.removeClient(observer)
	raw := json.RawMessage(`{"fields":["agentControl.notifyGuiOnWrite"],"settings":{"agentControl":{"notifyGuiOnWrite":false}}}`)
	response, err := s.dispatchFrom(sender, "settings/update", raw)
	if err != nil || response == nil || s.store.Settings().AgentControl.NotifyGuiOnWrite {
		t.Fatalf("preferences not saved: %v", err)
	}
	for _, c := range []*clientConn{sender, observer} {
		select {
		case <-c.enqueueNotification([]byte("\n"), true, s.stopCh, true):
		case <-time.After(3 * time.Second):
			t.Fatal("timeout waiting for desktop queue")
		}
	}
	key := []byte(`"event/stateSync"`)
	if bytes.Contains(origin.Bytes(), key) || bytes.Count(peer.Bytes(), key) != 1 {
		t.Fatal("expected one state notification on the observing desktop only")
	}
}

func TestAgentRetentionIgnoresLegacyRuntimeSnapshots(t *testing.T) {
	h := agent.History{Dir: t.TempDir()}
	for i, method := range []string{"agent/mode/set", "agent/core/stop", "agent/settings/update"} {
		canUndo := method != "agent/core/stop"
		action := agent.NewAction(method, "control", canUndo)
		action.ID = fmt.Sprintf("%019d-%016x", i+1, i+1)
		action.SnapshotID = action.ID
		if err := h.Save(action.ID, agentSnapshot{Action: action}); err != nil {
			t.Fatal(err)
		}
	}
	h.Prune(2)
	eligible := h.List(2, true, "control")
	if len(h.IDs()) != 2 || len(eligible) != 2 || eligible[0].Method != "agent/settings/update" || eligible[1].Method != "agent/mode/set" {
		t.Fatal("older runtime snapshot displaced a rollback point")
	}
}

func TestAgentEmptyStoppedStoreAllowsRuleSetUpdateAndRollback(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	var buf bytes.Buffer
	set := option.PlainRuleSet{Rules: []option.HeadlessRule{{Type: C.RuleTypeDefault, DefaultOptions: option.DefaultHeadlessRule{DomainSuffix: []string{"example.test"}}}}}
	if err := srs.Write(&buf, set, C.RuleSetVersionCurrent); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(buf.Bytes())
	}))
	defer srv.Close()

	const tag = "custom-empty-test"
	if _, err := s.store.SaveCustomRuleSet(model.RuleSetEntry{
		Tag: tag, Name: tag, SourceType: "REMOTE_URL", Format: "binary", URL: srv.URL + "/rules.srs",
	}); err != nil {
		t.Fatal(err)
	}
	res, err := s.agentWrite(nil, "agent/ruleset/update", "admin", agentParams{Tag: tag})
	if err != nil {
		t.Fatalf("ruleset update on empty stopped store failed: %v", err)
	}
	snapID, _ := res.(map[string]any)["snapshotId"].(string)
	if snapID == "" {
		t.Fatal("expected snapshotId from ruleset update")
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, "rulesets", tag+".srs")); err != nil {
		t.Fatalf("expected updated ruleset file: %v", err)
	}
	if _, err := s.agentWrite(nil, "agent/rollback/apply", "admin", agentParams{SnapshotID: snapID}); err != nil {
		t.Fatalf("ruleset rollback on empty stopped store failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, "rulesets", tag+".srs")); !os.IsNotExist(err) {
		t.Fatalf("expected ruleset file removed after rollback, got %v", err)
	}
}
