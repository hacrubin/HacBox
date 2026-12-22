package parser

import (
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

func TestGroupExportSubscriptionRoundTrip(t *testing.T) {
	const fixture = `proxies:
  - {name: VLESS, type: vless, server: a.invalid, port: 443, uuid: example, tls: true, network: ws, ws-opts: {path: /test}}
  - {name: VMess, type: vmess, server: b.invalid, port: 443, uuid: example, network: grpc, grpc-opts: {grpc-service-name: test}}
  - {name: SS, type: ss, server: c.invalid, port: 443, cipher: aes-256-gcm, password: example}
  - {name: Trojan, type: trojan, server: d.invalid, port: 443, password: example}
  - {name: Hysteria2, type: hysteria2, server: e.invalid, port: 443, password: example}
  - {name: TUIC, type: tuic, server: f.invalid, port: 443, uuid: example, password: sample}
  - {name: WireGuard, type: wireguard, server: g.invalid, port: 51820, private-key: example, public-key: sample, ip: 192.0.2.1/32}
  - {name: 本地, type: socks5, server: h.invalid, port: 1080}
  - {name: HTTP, type: http, server: i.invalid, port: 8080, username: sample, password: example}
  - {name: Snell, type: snell, server: j.invalid, port: 443, psk: sample, version: 4}
  - {name: SSR, type: ssr, server: k.invalid, port: 443, cipher: aes-256-cfb, password: sample, protocol: auth_chain_a, obfs: tls1.2_ticket_auth}
  - {name: AnyTLS, type: anytls, server: l.invalid, port: 443, password: example}
  - {name: Mieru, type: mieru, server: m.invalid, port: 443, username: sample, password: example, transport: TCP}
`
	items := ParseSubscriptionContent(fixture)
	if len(items) != 13 {
		t.Fatal("incomplete fixture")
	}
	var profiles []model.ProxyProfile
	req := subscription.ExportRequest{}
	for i, node := range items {
		id := int64(i + 1)
		profiles = append(profiles, model.ProxyProfile{ID: id, Name: node.Name, Protocol: node.Config.Protocol, Config: node.Config})
		req.Profiles = append(req.Profiles, topology.ProfileInput{ID: id, Name: node.Name, Config: node.Config.TopologyConfig()})
	}
	profiles = append(profiles, model.ProxyProfile{Config: model.ProxyConfig{Protocol: model.ProtocolCustom, RawSingBoxJson: "{}"}}, model.ProxyProfile{Config: model.ProxyConfig{Protocol: model.ProtocolChain}})
	yaml, err := subscription.ExportClashYAML(req)
	if err != nil || yaml.Exported != len(items) || yaml.Skipped != 0 {
		t.Fatal("YAML export failed")
	}
	txt, exported, skipped := ExportGroupShareLinks(profiles)
	if exported != len(items) || skipped != 2 || strings.ContainsRune(txt, '\r') || strings.Count(txt, "\n") != exported-1 {
		for _, p := range profiles[:len(items)] {
			if _, n, _ := ExportGroupShareLinks([]model.ProxyProfile{p}); n != 1 {
				t.Errorf("unexpected skip for %s", p.Name)
			}
		}
		t.Fatal("bad TXT export counts or line endings")
	}
	for _, raw := range []string{txt, yaml.Content} {
		got := ParseSubscriptionContent("\ufeff" + raw)
		if len(got) != len(items) {
			t.Fatal("incomplete import")
		}
		for i, p := range got {
			if p.Name != items[i].Name || !configsRoundTripEquivalent(p.Config, items[i].Config) {
				t.Errorf("lost settings for %s", items[i].Name)
			}
		}
	}
}

func TestUnnamedClashProxyRetainsUpstream(t *testing.T) {
	const source = `proxies:
  - {name: upstream, type: socks5, server: a.invalid, port: 1080}
  - {type: http, server: b.invalid, port: 8080, dialer-proxy: upstream}
`
	nodes := ParseSubscriptionContentWithOptions(source, true)
	if len(nodes) != 2 || nodes[1].Name != "HTTP b.invalid:8080" {
		t.Fatal("nodes-only parser rejected an unnamed proxy")
	}
	bundle, err := subscription.ParseFullConfig(source)
	if err != nil || len(bundle.Proxies) != len(nodes) || bundle.Proxies[1].Name != nodes[1].Name {
		t.Fatal("detour resolution and nodes-only import disagree on unnamed proxies")
	}
	if err := subscription.ResolveNodeDetours(bundle); err != nil {
		t.Fatal(err)
	}
	if index := bundle.Proxies[1].DialerProxyIndex; index == nil || *index != 0 {
		t.Fatal("unnamed proxy lost its upstream")
	}
}
