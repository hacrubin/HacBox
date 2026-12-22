package rpc

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestAgentNameLookupAndConflictErrors(t *testing.T) {
	s := testAgentServer(t)
	makeProfile := func(name string) model.RoutingProfile {
		t.Helper()
		rp, err := s.store.SaveRoutingProfile(model.RoutingProfile{Name: name}, false)
		if err != nil {
			t.Fatal(err)
		}
		return rp
	}
	makeProfile("Work")
	duplicate := makeProfile("WORK")
	unique := makeProfile("Home")
	const longName = "HongKong-Premium-IEPL-01-HighSpeed"
	var nodes []model.ProxyProfile
	for _, name := range []string{"3", "3", longName, "HK@1Gbps", "East", "EAST", "secret:fixture-token"} {
		nodes = append(nodes, model.ProxyProfile{Name: name, Protocol: model.ProtocolSOCKS5, Config: model.ProxyConfig{
			Protocol: model.ProtocolSOCKS5, Server: "example.test", ServerPort: 1080,
		}})
	}
	nodes, err := s.store.AddProfiles(1, nodes)
	if err != nil {
		t.Fatal(err)
	}
	setAgent(t, s, true, "control")
	c := loginAgent(t, s)
	before := s.store.Settings()
	c.call(t, "agent/routing/get", map[string]string{"profile": "work"}, -32010)
	c.call(t, "agent/routing/profileSelect", map[string]string{"profile": "Work"}, -32010)
	c.call(t, "agent/nodes/select", map[string]string{"id": "east"}, -32010)
	if st := s.store.Settings(); st.ActiveRoutingProfileID != before.ActiveRoutingProfileID || st.SelectedProfileId != before.SelectedProfileId {
		t.Fatal("ambiguous name changed selection")
	}
	for name, want := range map[string]string{"hOmE": unique.ID, duplicate.ID: duplicate.ID} {
		p := map[string]string{"profile": name}
		c.call(t, "agent/routing/get", p, 0)
		c.call(t, "agent/routing/profileSelect", p, 0)
		if s.store.Settings().ActiveRoutingProfileID != want {
			t.Fatal("read and selection mismatch")
		}
	}
	for name, want := range map[string]int64{longName: nodes[2].ID, "hk@1gbps": nodes[3].ID, "3": nodes[2].ID} {
		c.call(t, "agent/nodes/select", map[string]string{"id": name}, 0)
		if s.store.Settings().SelectedProfileId != want {
			t.Fatalf("failed to select %q", name)
		}
	}
	c.call(t, "agent/nodes/select", map[string]string{"id": "secret:fixture-token"}, -32602)
	c.call(t, "agent/nodes/select", map[string]string{"id": formatID(nodes[6].ID)}, 0)
	if s.store.Settings().SelectedProfileId != nodes[6].ID {
		t.Fatal("failed to select redacted node by numeric ID")
	}
	for _, native := range []bool{false, true} {
		st, err := s.store.UpdateSettings(func(st *model.AppSettings) {
			st.ExternalController.Enabled = !native
			st.ExternalController.Native.Enabled = native
			st.ExternalController.Port = st.MixedPort + 1
			st.ExternalController.Native.Port = st.MixedPort + 1
			st.ExternalController.Secret = "fixture-only"
			st.ExternalController.Native.Secret = "fixture-only"
		})
		if err != nil {
			t.Fatal(err)
		}
		c.call(t, "agent/settings/update", map[string]any{"settings": map[string]int{"mixedPort": st.MixedPort + 1}}, -32011)
		if s.store.Settings().MixedPort != st.MixedPort {
			t.Fatal("conflicting port was persisted")
		}
	}
}
