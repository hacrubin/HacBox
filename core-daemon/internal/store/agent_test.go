package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

func agentFields(key string) bool {
	switch key {
	case "mixedPort", "selectedProfileId", "selectedGroupId", "lastProfileByGroup":
		return true
	}
	return false
}

func TestAgentRestoreProtectsLocalControllers(t *testing.T) {
	for _, native := range []bool{false, true} {
		t.Run(fmt.Sprintf("native=%t", native), func(t *testing.T) {
			s, err := Open(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			before, err := s.AgentBackup(agentFields, false)
			if err != nil {
				t.Fatal(err)
			}
			current, err := s.UpdateSettings(func(st *model.AppSettings) {
				port := st.MixedPort
				st.MixedPort++
				if native {
					st.ExternalController.Native.Enabled = true
					st.ExternalController.Native.Port = port
					st.ExternalController.Native.Secret = "test-only"
				} else {
					st.ExternalController.Enabled = true
					st.ExternalController.Port = port
					st.ExternalController.Secret = "test-only"
				}
			})
			if err != nil || !current.ExternalController.Enabled && !current.ExternalController.Native.Enabled {
				t.Fatal("invalid controller fixture", err)
			}
			view, _ := s.PrepareSubscription()
			if err := view.RestoreAgentBackup(before, agentFields); err == nil {
				t.Fatal("accepted conflicting mixed port")
			}
			if !reflect.DeepEqual(current, view.Settings()) || !reflect.DeepEqual(current, s.Settings()) {
				t.Fatal("failed restore mutated settings")
			}
		})
	}
}

func TestAgentSubscriptionRestoreReferencesAndTraffic(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	group, err := s.CreateGroup(model.ProxyGroup{Name: "Example", Type: model.GroupSubscription})
	if err != nil {
		t.Fatal(err)
	}
	node := model.ProxyProfile{Name: "Entry", Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{Protocol: model.ProtocolSOCKS5, Server: "example.test", ServerPort: 1080}}
	old, err := s.AddProfiles(group.ID, []model.ProxyProfile{node})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.AddProfileTraffic(old[0].ID, 11, 22); err != nil {
		t.Fatal(err)
	}
	override := func(id int64, tag string) string {
		return fmt.Sprintf(`{"appendNodeGroups":[{"memberRefs":["node:%d","direct"],"tag":"%s"}]}`, id, tag)
	}
	_, err = s.UpdateSettings(func(st *model.AppSettings) { st.OverrideJson = override(old[0].ID, "original") })
	if err != nil {
		t.Fatal(err)
	}
	remap := make(map[int64]int64)
	view, commit := s.PrepareAgentSubscription(remap)
	b, err := view.AgentBackup(agentFields, true)
	if err != nil {
		t.Fatal(err)
	}
	if b.Subscriptions.Settings.OverrideJson != "" {
		t.Fatal("arbitrary override copied into subscription backup")
	}
	raw, err := json.Marshal(b)
	if err != nil {
		t.Fatal(err)
	}
	var snapshot AgentBackup
	if err = json.Unmarshal(raw, &snapshot); err != nil {
		t.Fatal(err)
	}
	node.Config.ServerPort++
	next, err := view.ReplaceGroupProfiles(group.ID, []model.ProxyProfile{node})
	if err != nil {
		t.Fatal(err)
	}
	if view.Settings().OverrideJson != override(next[0].ID, "original") {
		t.Fatal("fixture did not remap the override")
	}
	AgentProfileRemap(remap, s.Profiles(), view.Profiles())
	if err = s.AddProfileTraffic(old[0].ID, 4, 5); err != nil {
		t.Fatal(err)
	}
	if err = commit(); err != nil {
		t.Fatal(err)
	}
	if n, ok := s.GetProfile(next[0].ID); !ok || n.TxBytes != 15 || n.RxBytes != 27 {
		t.Fatal("subscription lost traffic during refresh")
	}
	_, err = s.UpdateSettings(func(st *model.AppSettings) { st.OverrideJson = override(next[0].ID, "edited") })
	if err != nil {
		t.Fatal(err)
	}
	view, commit = s.PrepareAgentSubscription(remap)
	if err = view.RestoreAgentBackup(snapshot, agentFields); err != nil {
		t.Fatal(err)
	}
	AgentProfileRemap(remap, s.Profiles(), view.Profiles())
	if err = s.AddProfileTraffic(next[0].ID, 7, 9); err != nil {
		t.Fatal(err)
	}
	if err = commit(); err != nil {
		t.Fatal(err)
	}
	if got := s.Settings(); got.OverrideJson != override(old[0].ID, "edited") || got.SelectedProfileId != old[0].ID {
		t.Fatal("restored ID mismatch or unrelated override edit lost")
	}
	if n, ok := s.GetProfile(old[0].ID); !ok || n.TxBytes != 22 || n.RxBytes != 36 {
		t.Fatal("subscription lost traffic during restore")
	}
	if err = s.ResetAllProfileTraffic(); err != nil {
		t.Fatal(err)
	}
	view, _ = s.PrepareSubscription()
	if err = view.RestoreAgentBackup(snapshot, agentFields); err != nil {
		t.Fatal(err)
	}
	if n, ok := view.GetProfile(old[0].ID); !ok || n.TxBytes != 0 || n.RxBytes != 0 {
		t.Fatal("restore resurrected reset counters")
	}
}

func TestOpenPreservesMalformedState(t *testing.T) {
	for _, invalid := range []string{
		`{"version":1,"settings":{"agentControl":{"enabled":"oops"}}}`,
		`{"version":1,"settings":{"agentControl":false}}`,
		`{"version":1`,
		`{}`,
	} {
		dir := t.TempDir()
		path := filepath.Join(dir, "hacbox-state.json")
		if err := os.WriteFile(path, []byte(invalid), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := Open(dir); err == nil {
			t.Fatal("opened malformed state")
		}
		if raw, err := os.ReadFile(path); err != nil || string(raw) != invalid {
			t.Fatal("malformed state was lost", err)
		}
	}
}

func TestAgentStaleStoreCannotRestorePermission(t *testing.T) {
	for _, disable := range []bool{true, false} {
		t.Run(fmt.Sprintf("disable=%t", disable), func(t *testing.T) {
			dir := t.TempDir()
			owner, err := Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			if _, err = owner.UpdateSettings(func(st *model.AppSettings) {
				st.AgentControl.Enabled = true
				st.AgentControl.NotifyGuiOnWrite = false
				st.AgentControl.Permission = "admin"
			}); err != nil {
				t.Fatal(err)
			}
			stale, err := Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			if err := owner.Flush(); err != nil {
				t.Fatal(err)
			}
			if err := stale.CheckCurrent(); err != nil {
				t.Fatal("byte-identical handoff flush rejected", err)
			}
			previous := stale.disk.Load().info
			current, err := owner.UpdateSettings(func(st *model.AppSettings) {
				if disable {
					// Keep file size unchanged so the new file ID is required.
					st.AgentControl.Enabled = false
					st.AgentControl.NotifyGuiOnWrite = true
				} else {
					st.AgentControl.Permission = "readonly"
				}
			})
			if err != nil {
				t.Fatal(err)
			}
			if disable {
				if owner.disk.Load().info.Size() != previous.Size() {
					t.Fatal("fixture changed size")
				}
				if err := os.Chtimes(owner.filePath, previous.ModTime(), previous.ModTime()); err != nil {
					t.Fatal(err)
				}
			}
			if err := stale.CheckCurrent(); !errors.Is(err, ErrStoreChanged) {
				t.Fatal("stale agent policy accepted", err)
			}
			if err := stale.Flush(); !errors.Is(err, ErrStoreChanged) {
				t.Fatal("stale flush accepted", err)
			}
			if _, err := stale.UpdateSettings(func(st *model.AppSettings) {
				st.MixedPort++
			}); !errors.Is(err, ErrStoreChanged) {
				t.Fatal("stale config write accepted", err)
			}
			if err := owner.CheckCurrent(); err != nil {
				t.Fatal("owner lost authority", err)
			}
			fresh, err := Open(dir)
			if err != nil || fresh.Settings().AgentControl != current.AgentControl {
				t.Fatal("stale write restored previous agent policy", err)
			}
		})
	}
}

func TestAgentStoreWaitsForBriefWriterAndRechecksVersion(t *testing.T) {
	for _, changed := range []bool{false, true} {
		t.Run(fmt.Sprintf("changed=%v", changed), func(t *testing.T) {
			s, err := Open(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			guard, err := userfile.Lock(s.filePath+".lock", true)
			if err != nil {
				t.Fatal(err)
			}
			defer guard.Close()
			done := make(chan error, 1)
			go func() { done <- s.Flush() }()
			select {
			case err := <-done:
				t.Fatalf("writer failed to wait for handoff: %v", err)
			case <-time.After(40 * time.Millisecond):
			}
			if changed {
				if err := userfile.Replace(s.filePath, []byte(`{"version":1}`)); err != nil {
					t.Fatal(err)
				}
			}
			guard.Close()
			err = <-done
			if changed && !errors.Is(err, ErrStoreChanged) {
				t.Fatalf("stale writer accepted after handoff: %v", err)
			}
			if !changed && err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestAgentStoreSerializesSaveAndDetectsRemoval(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	guard, err := userfile.Lock(s.filePath+".lock", true)
	if err != nil {
		t.Fatal(err)
	}
	err = s.Flush()
	guard.Close()
	if err == nil {
		t.Fatal("wrote state while another writer held the lock")
	}
	if err := s.Flush(); err != nil {
		t.Fatal("lock not released", err)
	}
	if err := os.Remove(s.filePath); err != nil {
		t.Fatal(err)
	}
	if err := s.CheckCurrent(); !errors.Is(err, ErrStoreChanged) {
		t.Fatal("accepted missing state", err)
	}
	if err := s.Flush(); !errors.Is(err, ErrStoreChanged) {
		t.Fatal("recreated deleted state", err)
	}
}

func TestAgentRefreshPreservesInactiveGroupSelection(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	active, err := s.AddProfiles(1, []model.ProxyProfile{{Name: "Active"}})
	if err != nil {
		t.Fatal(err)
	}
	group, err := s.CreateGroup(model.ProxyGroup{Name: "Other", Type: model.GroupSubscription})
	if err != nil {
		t.Fatal(err)
	}
	nodes := []model.ProxyProfile{{Name: "First"}, {Name: "Preferred"}}
	old, err := s.AddProfiles(group.ID, nodes)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedProfileId = active[0].ID
		st.SelectedGroupId = 1
		st.LastProfileByGroup = map[int64]int64{group.ID: old[1].ID}
	}); err != nil {
		t.Fatal(err)
	}
	remap := make(map[int64]int64)
	view, commit := s.PrepareAgentSubscription(remap)
	nodes[0].Name = "New"
	next, err := view.ReplaceGroupProfiles(group.ID, nodes)
	if err != nil {
		t.Fatal(err)
	}
	AgentProfileRemap(remap, s.Profiles(), view.Profiles())
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	if got := s.Settings(); got.SelectedProfileId != active[0].ID || got.LastProfileByGroup[group.ID] != next[1].ID {
		t.Fatal("refresh changed the active node or forgot an inactive group's selection")
	}
}

func TestOpenAgentPermissionDefaults(t *testing.T) {
	for _, tc := range []struct{ policy, want string }{
		{`{"enabled":true}`, "control"},
		{`{"enabled":true,"permission":null}`, "readonly"},
		{`{"enabled":true,"Permission":null}`, "readonly"},
		{`{"enabled":true,"permission":"unknown"}`, "readonly"},
		{`{"enabled":true,"permission":"admin"}`, "admin"},
	} {
		dir := t.TempDir()
		path := filepath.Join(dir, "hacbox-state.json")
		raw := `{"version":1,"settings":{"agentControl":` + tc.policy + `}}`
		if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		s, err := Open(dir)
		if err != nil {
			t.Fatal(err)
		}
		want := model.DefaultAgentControl()
		want.Enabled = true
		want.Permission = tc.want
		if got := s.Settings().AgentControl; got != want {
			t.Fatalf("policy %s decoded to %+v, want %+v", tc.policy, got, want)
		}
	}
}
