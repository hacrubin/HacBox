package rpc

import (
	"encoding/json"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

func checkCopiedMCPConfig(t *testing.T, raw, endpoint, token string) {
	t.Helper()
	var cfg struct {
		MCPServers map[string]struct {
			Type    string
			URL     string
			Headers map[string]string
		}
	}
	if json.Unmarshal([]byte(raw), &cfg) != nil || len(cfg.MCPServers) != 1 {
		t.Fatal("expected a single MCP server")
	}
	server := cfg.MCPServers["hacbox"]
	if server.Type != "streamable-http" || server.URL != endpoint ||
		len(server.Headers) != 1 || server.Headers["Authorization"] != "Bearer "+token {
		t.Fatal("wrong MCP transport, endpoint or credentials")
	}
}

func TestRemoteCopyMCPConfig(t *testing.T) {
	keys, err := agentmcp.NewSecrets()
	if err != nil {
		t.Fatal(err)
	}
	f := remoteFile{Secrets: keys, Config: agentmcp.Config{
		Local: true, Tailnet: true, Funnel: true,
		LocalPort: 19890, TailnetPort: 443, FunnelPort: 8443,
	}}
	st := agentmcp.Status{Local: "ready", Tailnet: "ready", Funnel: "ready", Domain: "device.example.invalid."}
	for target, endpoint := range map[string]string{
		"local":   "http://127.0.0.1:19890/mcp",
		"tailnet": "https://device.example.invalid/mcp",
		"funnel":  "https://device.example.invalid:8443/mcp/" + keys.FunnelPathSlug,
	} {
		url, err := f.copyValue(st, target)
		if err != nil || url != endpoint {
			t.Fatal(target, "unexpected endpoint")
		}
		raw, err := f.copyValue(st, "config-"+target)
		if err != nil {
			t.Fatal(target, err)
		}
		checkCopiedMCPConfig(t, raw, endpoint, keys.BearerToken)
	}

	f.Config.Local = false
	st.Tailnet, st.Funnel = "waiting", "error"
	for _, target := range []string{"config-token", "config-local", "config-tailnet", "config-funnel", "config-unknown"} {
		if raw, err := f.copyValue(st, target); err != agent.ErrInvalid || raw != "" {
			t.Fatal(target, "configuration must not be available")
		}
	}
}

func TestRemoteCopyMCPConfigAfterRotation(t *testing.T) {
	s := newTestRPCServer(t)
	client := remoteLoopback(t, s)
	copyTarget := func(target string) string {
		t.Helper()
		return desktopRemote(t, s, "copy", map[string]string{"target": target}).(string)
	}
	checkCopiedMCPConfig(t, copyTarget("config-local"), client.url, client.key)
	desktopRemote(t, s, "rotate", map[string]string{"target": "token"})
	key := copyTarget("token")
	if key == "" || key == client.key {
		t.Fatal("token was not rotated")
	}
	checkCopiedMCPConfig(t, copyTarget("config-local"), client.url, key)
}
