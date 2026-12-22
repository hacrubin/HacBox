package agent

import (
	"encoding/json"
	"os"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestOptInAndDefaults(t *testing.T) {
	a := model.DefaultAppSettings().AgentControl
	if a.Enabled || !a.NotifyGuiOnWrite || !a.AllowHeadlessStart || a.Permission != "control" || a.MaxSnapshots != 20 {
		t.Fatal("invalid defaults")
	}
	for _, tc := range []struct {
		raw   string
		limit int
		scope string
	}{
		{"{}", 20, "control"},
		{`{"permission":"invalid","maxSnapshots":0}`, 1, "readonly"},
		{`{"permission":"admin","maxSnapshots":100}`, 50, "admin"},
	} {
		if json.Unmarshal([]byte(tc.raw), &a) != nil || a.MaxSnapshots != tc.limit || a.Permission != tc.scope || !a.NotifyGuiOnWrite || !a.AllowHeadlessStart {
			t.Fatal("settings normalization")
		}
	}
}

func TestBoundedHistory(t *testing.T) {
	h := History{Dir: t.TempDir()}
	a := NewAction("agent/mode/set", "control", true)
	if err := h.Record(a); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(h.audit(), make([]byte, auditLimit), 0600); err != nil {
		t.Fatal(err)
	}
	if err := h.Record(a); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(h.audit())
	if err != nil || info.Size() > auditLimit || len(h.List(10, false, "control")) != 1 {
		t.Fatal("audit bound")
	}
	if err := h.Load("../escape", nil); err == nil {
		t.Fatal("untrusted path")
	}
}
