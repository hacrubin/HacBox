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
