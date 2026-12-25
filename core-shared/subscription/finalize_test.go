package subscription

import (
	"slices"
	"testing"

	"github.com/hacrubin/hacbox/core-shared/topology"
)

func testProviderNode(provider, name, source string) ParsedProxy {
	return ParsedProxy{Name: name, ProviderName: provider, Config: topology.ProxyConfig{
		Protocol: "SOCKS5", Server: "192.0.2.1", ServerPort: 1080, SourceProvider: provider, SourceName: source,
	}}
}

func TestFinalizeRestoresBeforePruningAndReindexes(t *testing.T) {
	entry := testProviderNode("A", "entry", "entry")
	exit := testProviderNode("A", "exit", "exit")
	exit.Config.DetourRef = "node:10"
	other := testProviderNode("a", "other", "other")
	old := []topology.ProfileInput{
		{ID: 10, Name: entry.Name, Config: entry.Config}, {ID: 11, Name: exit.Name, Config: exit.Config},
		{ID: 12, Name: other.Name, Config: other.Config},
	}
	for _, filter := range []string{"", "^exit$"} {
		unrelated := testProviderNode("B", "entry", "entry")
		b := ParsedBundle{
			Proxies:               []ParsedProxy{unrelated},
			ProxyProviders:        []ProxyProviderSpec{{Name: "A", Filter: filter}},
			ProviderFetchFailures: []string{"A"},
			PolicyGroups:          []ParsedPolicyGroup{{Tag: "main", Members: []string{"entry"}}, {Tag: "backup", UseProviders: []string{"A"}}},
		}
		if err := FinalizeFullBundle(&b, old); err != nil {
			t.Fatal(err)
		}
		if filter != "" {
			if len(b.Proxies) != 1 {
				t.Fatalf("filtered cached detour rebound to unrelated provider: %+v", b.Proxies)
			}
			continue
		}
		if len(b.Proxies) != 3 || b.Proxies[2].DialerProxyIndex == nil || *b.Proxies[2].DialerProxyIndex != 1 ||
			!slices.Equal(b.PolicyGroups[1].ProviderMemberIndices, []int{1, 2}) {
			t.Fatalf("cached detour or provider members not restored: %+v", b)
		}
	}
}

func TestFinalizeIsolatesAmbiguityCyclesAndUnusedFilter(t *testing.T) {
	for _, target := range []string{"dup", "main", "missing"} {
		bad := testProviderNode("P", "bad", "bad")
		bad.DialerProxyName = target
		child := testProviderNode("P", "child", "child")
		child.DialerProxyName = "bad"
		b := ParsedBundle{
			Proxies: []ParsedProxy{bad, child, testProviderNode("A", "dup", "dup"), testProviderNode("B", "dup (2)", "dup")},
			PolicyGroups: []ParsedPolicyGroup{
				{Tag: "main", Members: []string{"bad", "dup"}},
				{Tag: "unused", IncludeAllNodes: true, IncludeRegex: "["},
				{Tag: "local", Members: []string{"child", "DIRECT"}},
			},
			Rules: []ParsedRule{{Outbound: "child"}, {Outbound: "dup"}}, FinalOutbound: "bad",
		}
		if err := FinalizeFullBundle(&b, nil); err != nil {
			t.Fatalf("%s: %v", target, err)
		}
		if len(b.Proxies) != 2 || !slices.Equal(b.PolicyGroups[0].Members, []string{"dup"}) ||
			b.PolicyGroups[1].Members[0] != "REJECT" || b.PolicyGroups[2].Members[0] != "REJECT" ||
			b.Rules[0].Outbound != "REJECT" || b.Rules[1].Outbound != "dup" || b.FinalOutbound != "REJECT" {
			t.Fatalf("%s: broken dependency changed healthy siblings or bypassed the requested proxy: %+v", target, b)
		}
	}
}

func TestFinalizePreservesIndependentGroupMembers(t *testing.T) {
	b := ParsedBundle{
		Proxies: []ParsedProxy{testProviderNode("A", "healthy", "healthy")},
		PolicyGroups: []ParsedPolicyGroup{
			{Tag: "main", Members: []string{"back", "healthy"}},
			{Tag: "back", Members: []string{"main"}, UseProviders: []string{"A"}},
		},
	}
	if err := FinalizeFullBundle(&b, []topology.ProfileInput{{ID: 1}}); err != nil {
		t.Fatal(err)
	}
	for _, group := range b.PolicyGroups {
		if !slices.Equal(group.Members, []string{"healthy"}) {
			t.Fatalf("healthy sibling was lost: %+v", group)
		}
	}
	if !slices.Equal(b.PolicyGroups[1].ProviderMemberIndices, []int{0}) {
		t.Fatal("provider binding was lost")
	}
}
