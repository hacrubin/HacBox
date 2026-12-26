package rpc

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestStdioReadyOptInBeforePing(t *testing.T) {
	for _, tc := range []struct {
		name  string
		optIn string
	}{
		{"legacy", ""},
		{"desktop", "1"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("HACBOX_STDIO_READY", tc.optIn)
			s := testAgentServer(t)
			var out bytes.Buffer
			in := strings.NewReader(`{"jsonrpc":"2.0","id":7,"method":"ping","params":{}}` + "\n")
			if err := s.ServeStdio(in, &out); err != nil {
				t.Fatal(err)
			}
			if tc.optIn == "1" {
				var event struct {
					Method string
					ID     *int
				}
				line, err := out.ReadBytes('\n')
				if err != nil {
					t.Fatal(err)
				}
				if err := json.Unmarshal(line, &event); err != nil || event.Method != "event/stdioReady" || event.ID != nil {
					t.Fatalf("invalid readiness event: %+v (%v)", event, err)
				}
			}
			var reply struct {
				ID     int
				Result struct{ Pong bool }
			}
			if err := json.Unmarshal(out.Bytes(), &reply); err != nil || reply.ID != 7 || !reply.Result.Pong {
				t.Fatalf("expected only the matching pong, got %q (%v)", out.String(), err)
			}
		})
	}
}

func TestNewServerSkipsUnusedDashboard(t *testing.T) {
	resources := t.TempDir()
	dashboard := filepath.Join(resources, "sb-dashboard")
	if err := os.Mkdir(dashboard, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dashboard, "index.html"), []byte("<html></html>"), 0o600); err != nil {
		t.Fatal(err)
	}
	data := t.TempDir()
	s, err := NewServer(data, filepath.Join(resources, "rulesets"), "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Shutdown)
	if _, err := os.Stat(filepath.Join(data, "runtime", "sb-dashboard")); !os.IsNotExist(err) {
		t.Fatalf("unexpected dashboard installation at RPC startup: %v", err)
	}
}
