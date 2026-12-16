package store

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestProfileDNSFallbackIsolation(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	const backup = "https://backup.example/dns-query"
	p, err := s.SaveProfile(model.ProxyProfile{
		Config: model.ProxyConfig{ServerDnsFallbacks: []string{backup}},
	})
	if err != nil {
		t.Fatal(err)
	}
	p.Config.ServerDnsFallbacks[0] = "changed after save"
	s.Profiles()[0].Config.ServerDnsFallbacks[0] = "changed in list"
	clonePersistedData(s.data).Profiles[0].Config.ServerDnsFallbacks[0] = "changed in rollback"
	got, ok := s.GetProfile(p.ID)
	if !ok || len(got.Config.ServerDnsFallbacks) != 1 || got.Config.ServerDnsFallbacks[0] != backup {
		t.Fatal("caller mutated stored DNS fallbacks through a shared slice")
	}
}

func TestOpenPreservesUnreadableState(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "hacbox-state.json"), 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir); err == nil {
		t.Fatal("opened a default store after a read error")
	}
	if _, err := os.Stat(filepath.Join(dir, "hacbox-state.json.tmp")); !os.IsNotExist(err) {
		t.Fatal("attempted to replace unreadable state")
	}
}

func TestSubscriptionCommitKeepsLiveMeasurements(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p, err := s.SaveProfile(model.ProxyProfile{Name: "Other group"})
	if err != nil {
		t.Fatal(err)
	}
	view, commit := s.PrepareSubscription()
	if _, err := view.UpdateSettings(func(st *model.AppSettings) { st.LightweightDelaySec = 90 }); err != nil {
		t.Fatal(err)
	}
	s.SetProfileLatencyMemory(p.ID, 42)
	s.AddProfileTraffic(p.ID, 7, 9)
	if err := s.Flush(); err != nil {
		t.Fatal(err)
	}
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	if got, ok := s.GetProfile(p.ID); !ok || got.LatencyMs != 42 || got.TxBytes != 7 || got.RxBytes != 9 || s.Settings().LightweightDelaySec != 90 {
		t.Fatal("lost a concurrent measurement or staged settings")
	}
	_, stale := s.PrepareSubscription()
	if _, err := s.UpdateSettings(func(st *model.AppSettings) { st.LightweightDelaySec = 120 }); err != nil {
		t.Fatal(err)
	}
	if stale() == nil || s.Settings().LightweightDelaySec != 120 {
		t.Fatal("overwrote a concurrent settings edit")
	}
}

func TestSubscriptionCommitDoesNotCopyStatsToReplacement(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	p, err := s.SaveProfile(model.ProxyProfile{Name: "Edge", GroupID: 1})
	if err != nil {
		t.Fatal(err)
	}
	view, commit := s.PrepareSubscription()
	added, err := view.ReplaceGroupProfiles(1, []model.ProxyProfile{{Name: "Edge"}})
	if err != nil {
		t.Fatal(err)
	}
	s.SetProfileLatencyMemory(p.ID, 50)
	s.AddProfileTraffic(p.ID, 100, 200)
	if err := commit(); err != nil {
		t.Fatal(err)
	}
	if _, ok := s.GetProfile(p.ID); ok {
		t.Fatal("old row survived replacement")
	}
	if next, ok := s.GetProfile(added[0].ID); !ok || next.LatencyMs != -1 || next.TxBytes != 0 || next.RxBytes != 0 {
		t.Fatal("measurements leaked to the new ID")
	}
}
