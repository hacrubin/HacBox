package rpc

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/sagernet/sing-box/common/srs"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

func TestAgentPreviewLeavesStoreAndCacheUntouched(t *testing.T) {
	s := newTestRPCServer(t)
	bundled := t.TempDir()
	s.rules = engine.NewRuleSetManager(s.dataDir, bundled)
	var buf bytes.Buffer
	set := option.PlainRuleSet{Rules: []option.HeadlessRule{{Type: C.RuleTypeDefault, DefaultOptions: option.DefaultHeadlessRule{DomainSuffix: []string{"example.test"}}}}}
	if err := srs.Write(&buf, set, C.RuleSetVersionCurrent); err != nil {
		t.Fatal(err)
	}
	tag := engine.BundledRuleSetTags[0]
	if err := os.WriteFile(filepath.Join(bundled, tag+".srs"), buf.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	profile, err := s.store.SaveRoutingProfile(model.RoutingProfile{Name: "Preview", DefaultOutbound: "proxy"}, false)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.store.SaveRule(model.RoutingRule{ProfileID: profile.ID, Enabled: true, RuleSets: tag, Outbound: "block"}); err != nil {
		t.Fatal(err)
	}
	settings, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.ActiveRoutingProfileID = profile.ID })
	if err != nil {
		t.Fatal(err)
	}
	nodes := []model.ProxyProfile{{Name: "Preview", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "example.test", ServerPort: settings.MixedPort}}}
	if _, err = s.store.AddProfiles(settings.SelectedGroupId, nodes); err != nil {
		t.Fatal(err)
	}
	snapshot := func() map[string][]byte {
		t.Helper()
		entries, err := os.ReadDir(s.dataDir)
		if err != nil {
			t.Fatal(err)
		}
		out := map[string][]byte{}
		for _, entry := range entries {
			if entry.IsDir() {
				t.Fatalf("unexpected directory %s", entry.Name())
			}
			data, err := os.ReadFile(filepath.Join(s.dataDir, entry.Name()))
			if err != nil {
				t.Fatal(err)
			}
			out[entry.Name()] = data
		}
		return out
	}
	before := snapshot()
	result, err := s.agentRead("agent/route/explain", json.RawMessage(`{"host":"example.test"}`), 0, "readonly")
	if err != nil {
		t.Fatal(err)
	}
	explanation := result.(*agent.RouteExplanation)
	if explanation.RuleSetEvaluated || len(explanation.MatchedRuleSet) != 1 {
		t.Fatalf("expected bundled rule candidate, got %+v", explanation)
	}
	if _, err = s.agentWrite(nil, "agent/settings/update", "control", agentParams{DryRun: true, Settings: map[string]json.RawMessage{"strictRoute": json.RawMessage("false")}}); err != nil {
		t.Fatal(err)
	}
	if _, err = s.agentWrite(nil, "agent/ruleset/update", "admin", agentParams{DryRun: true, Tag: tag}); err != nil {
		t.Fatal(err)
	}
	view, _ := s.store.PrepareSubscription()
	if err = s.applyAgentImports(view, []agentImport{{group: model.ProxyGroup{Name: "Test", Type: model.GroupManual}, nodes: nodes, appendOnly: true}}); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(before, snapshot()) || s.store.Settings().StrictRoute != settings.StrictRoute {
		t.Fatal("a preview changed persistent or in-memory state")
	}
}
