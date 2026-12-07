package sysproxy

import (
	"slices"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestBuildBypassDomainsIncludesCustomManualDirectRulesOnly(t *testing.T) {
	rules := []model.RoutingRule{
		{
			ID:             1,
			Name:           "Intranet Direct",
			Enabled:        true,
			Domains:        "intranet.example.edu.cn",
			DomainSuffixes: "bbs.example.org, .campus.example.edu.cn",
			Outbound:       "direct",
		},
		{
			ID:             2,
			Name:           "China Direct Domains",
			Enabled:        true,
			RuleSets:       "geosite-cn",
			DomainSuffixes: "cn, jd.com",
			Outbound:       "direct",
		},
		{
			ID:             3,
			Name:           "Disabled Direct",
			Enabled:        false,
			DomainSuffixes: "disabled.example.org",
			Outbound:       "direct",
		},
		{
			ID:             4,
			Name:           "Proxy Rule",
			Enabled:        true,
			DomainSuffixes: "proxy.example.com",
			Outbound:       "proxy",
		},
	}

	got := BuildBypassDomains(rules)
	for _, want := range []string{"intranet.example.edu.cn", "bbs.example.org", "*.bbs.example.org", "campus.example.edu.cn", "*.campus.example.edu.cn"} {
		if !slices.Contains(got, want) {
			t.Fatalf("expected bypass list to contain %q, got %v", want, got)
		}
	}
	for _, unwanted := range []string{"cn", "*.cn", "disabled.example.org", "proxy.example.com"} {
		if slices.Contains(got, unwanted) {
			t.Fatalf("expected bypass list NOT to contain %q, got %v", unwanted, got)
		}
	}
}
