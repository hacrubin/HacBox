package cloudsync

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestAgentAccessIsDeviceLocal(t *testing.T) {
	local := model.DefaultAppSettings()
	local.AgentControl.Enabled = true
	local.AgentControl.Permission = "admin"
	engine := DefaultEngine()
	current, _, err := engine.ComposePushPayload(SyncState{Settings: local}, nil, AllModuleIDs, "windows")
	if err != nil {
		t.Fatal(err)
	}
	legacy := BuildPayload(local, nil, nil, nil, nil)
	for _, payload := range []SyncPayload{legacy, current} {
		raw, err := json.Marshal(payload)
		if err != nil {
			t.Fatal(err)
		}
		for _, key := range []string{"agentControl", "allowHeadlessStart", "notifyGuiOnWrite", "maxSnapshots", "agent-endpoint.json", "agent-snapshots", "agent-audit.jsonl", "agentToken", "agent-remote-secrets.json", "remoteMcp", "bearerToken", "funnelPathSlug", "writeLeaseUntilMs"} {
			if strings.Contains(string(raw), key) {
				t.Fatalf("local-only field in sync payload: %s", key)
			}
		}
		for _, settings := range []model.AppSettings{model.DefaultAppSettings(), local} {
			merged := MergePayloadIntoSettings(settings, &payload)
			if merged.AgentControl != settings.AgentControl {
				t.Fatal("legacy merge changed agent access")
			}
			pulled, _, err := engine.ApplyPullPayload(SyncState{Settings: settings}, &payload, AllModuleIDs, "windows")
			if err != nil {
				t.Fatal(err)
			}
			if pulled.Settings.AgentControl != settings.AgentControl {
				t.Fatal("modular merge changed agent access")
			}
		}
	}
}
