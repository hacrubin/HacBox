package config_test

import (
	"encoding/json"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestDoHFallbackBatchIsolation(t *testing.T) {
	settings := model.DefaultAppSettings()
	settings.SystemProxyEnabled = false
	makeNode := func(id int64, backup string) model.ProxyProfile {
		return model.ProxyProfile{
			ID: id, GroupID: 1, Protocol: model.ProtocolSOCKS5,
			Config: model.ProxyConfig{
				Protocol: model.ProtocolSOCKS5, Server: "node.example", ServerPort: 1080,
				ServerDns:          "https://primary.example/query?profile=A",
				ServerDnsFallbacks: []string{backup, backup, "192.0.2.1"},
			},
		}
	}
	first := makeNode(1, "https://backup.example:8443/dns-query?tenant=A")
	second := makeNode(2, "https://backup.example:8443/dns-query?tenant=B")
	same := makeNode(3, first.Config.ServerDnsFallbacks[0])
	nodes := []model.ProxyProfile{first, second, same}
	eng := engine.New(t.TempDir(), t.TempDir())

	for _, detour := range []string{"", "node:1"} {
		nodes[2].Config.DetourRef = detour
		raw, failures, err := config.BuildBatchUrlTestConfigWithTopologyDetailed(nodes, nodes, nil, settings)
		if err != nil || len(failures) != 0 {
			t.Fatalf("compile: %v, %v", err, failures)
		}
		if err := eng.CheckConfig(raw); err != nil {
			t.Fatal(err)
		}
		var cfg struct {
			DNS struct {
				Servers []struct {
					Type, Tag, Path string
					Servers         []string
				}
			}
		}
		if err := json.Unmarshal([]byte(raw), &cfg); err != nil {
			t.Fatal(err)
		}
		groups := 0
		paths := make(map[string]int)
		for _, server := range cfg.DNS.Servers {
			if server.Type == "hacbox-doh-fallback" {
				groups++
				if len(server.Servers) != 2 {
					t.Fatalf("unexpected resolver count: %v", server.Servers)
				}
			}
			paths[server.Path]++
		}
		if groups != 2 || paths["/dns-query?tenant=A"] != 1 || paths["/dns-query?tenant=B"] != 1 {
			t.Fatal("resolver sets with different backup lists were merged or duplicated")
		}
	}
}
