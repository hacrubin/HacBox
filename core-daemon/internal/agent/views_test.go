package agent

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestRedactAgentViews(t *testing.T) {
	const marker = "private-fixture"
	const link = "https://" + marker + ":" + marker + "@example.test/api/v1/client/subscribe?query=" + marker + "#" + marker
	s := model.DefaultAppSettings()
	s.AgentControl.Permission = "admin"
	s.WebdavPassword, s.WebdavUsername, s.WebdavUrl = marker, marker, link
	s.SyncEncryptionPassword, s.Tailscale.AuthKey, s.OverrideJson = marker, marker, marker
	s.ExternalController.Secret, s.ExternalController.Native.Secret = marker, marker
	s.DirectDns, s.RemoteDns, s.UrlTestUrl = link, link, link
	s.PerAppEntries = []model.PerAppEntry{{Name: "tool", ExecPath: marker, Pattern: marker, IconPath: marker}}
	state := model.StateSnapshot{
		Settings: s,
		Profiles: []model.ProxyProfile{{ID: 1, Name: "Test", Protocol: model.ProtocolVLESS, Config: model.ProxyConfig{
			Server: marker, UUID: marker, Password: marker, Username: marker, ObfsPassword: marker, MieruDialerPassword: marker,
			WgPrivateKey: marker, WgPreSharedKey: marker, RealityPublicKey: marker, RealityShortId: marker, EchConfig: marker,
			RawSingBoxJson: marker, OcCookie: marker, SshPrivateKey: marker, RealmToken: marker,
		}}},
		Groups:        []model.ProxyGroup{{Name: "Group", SubscriptionUrl: link, UserAgent: marker, HostsJson: marker}},
		PolicyGroups:  []model.PolicyGroup{{Tag: "Policy", URL: link, IncludeRegex: marker, ExcludeRegex: marker}},
		RuntimeGroups: []model.OutboundGroupSnapshot{{Tag: "Policy", Selected: link, All: []string{link}}},
		Status:        model.CoreStatus{LastError: marker, WinBridgeMessage: marker, ActiveProfileName: marker},
		Rules:         []model.RoutingRule{{Name: "Rule", ProcessPaths: marker, ProcessPathRegexes: marker}},
	}
	check := func(name string, value any) {
		t.Helper()
		raw, err := json.Marshal(value)
		if err != nil || strings.Contains(string(raw), marker) {
			t.Fatalf("%s leaked private fields or failed serialization", name)
		}
	}
	for _, method := range []string{"status", "nodes/list", "groups/list", "policy/list", "routing/get", "appProxy/list", "settings/get", "route/explain"} {
		view, err := ReadView("agent/"+method, json.RawMessage(`{"host":"example.test"}`), state, nil)
		if err != nil {
			t.Fatalf("%s: %v", method, err)
		}
		check(method, view)
	}
	logs, err := RedactLogs([]model.CoreLogEntry{{Message: "request failed " + link}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	check("logs", logs)
	check("connections", RedactConnections([]model.ActiveConnection{{Source: marker, Destination: marker, Domain: marker, Rule: marker, Process: marker}}))
	check("egress", RedactEgress(&model.EgressIpInfo{IP: marker, Org: marker, Source: link}))
	settings := RedactSettings(s)
	for _, key := range []string{"hasWebdavPassword", "hasSyncPassword", "hasTailscaleAuthKey", "hasClashSecret", "hasNativeSecret"} {
		if settings[key] != true {
			t.Errorf("missing %s", key)
		}
	}
	if subscriptionURL(link) != "https://example.test/api/v1/client/subscribe?...(redacted)" {
		t.Error("unexpected subscription URL redaction")
	}
	check("path", subscriptionURL("https://example.test/sub/"+marker))
	check("invalid URL", subscriptionURL(marker))
}

func TestAgentViewFilters(t *testing.T) {
	state := model.StateSnapshot{
		Settings:        model.DefaultAppSettings(),
		Groups:          []model.ProxyGroup{{ID: 1, Name: "Example"}, {ID: 2, Name: "Other"}},
		Profiles:        []model.ProxyProfile{{ID: 1, GroupID: 1, Name: "South"}, {ID: 2, GroupID: 2, Name: "South"}, {ID: 3, GroupID: 1, Name: "North"}},
		RoutingProfiles: []model.RoutingProfile{{ID: "p", Name: "Preview"}},
		Rules:           []model.RoutingRule{{ID: 1, ProfileID: "p"}, {ID: 2}},
	}
	if nodes := RedactNodes(state, "example", "OU"); len(nodes) != 1 || nodes[0]["id"] != int64(1) {
		t.Fatalf("unexpected result %+v", nodes)
	}
	if rows, err := RedactRouting(state, "preview"); err != nil || rows["profileId"] != "p" || len(rows["rules"].([]map[string]any)) != 1 {
		t.Fatal("routing profile filter")
	}
	if _, err := RedactRouting(state, "missing"); err == nil {
		t.Fatal("unknown routing profile accepted")
	}
	logs := []model.CoreLogEntry{{ID: 1, Level: 2}, {ID: 2, Level: 2}, {ID: 3, Level: 4}}
	view, err := RedactLogs(logs, json.RawMessage(`{"level":"error","limit":1}`))
	if err != nil {
		t.Fatal(err)
	}
	rows := view.([]map[string]any)
	if len(rows) != 1 || rows[0]["id"] != int64(2) {
		t.Fatalf("unexpected logs %+v", rows)
	}
	if _, err := ReadView("state/get", nil, state, nil); err == nil {
		t.Fatal("unexpected raw method")
	}
}
