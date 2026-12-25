package topology

import (
	"slices"
	"testing"
)

func TestPolicyReferences(t *testing.T) {
	got := CanonicalPolicyMembers([]string{"", "   ", "DIRECT", "direct", "Reject", "BLOCK", "pg:PROXY", "pg:Proxy"})
	if !slices.Equal(got, []string{"direct", "block", "pg:PROXY", "pg:Proxy"}) {
		t.Fatal(got)
	}
	for _, tag := range []string{"node:42", "pg:x", "tailscale", "node_42", "direct", "BLOCK"} {
		if !ReservedPolicyTag(tag) || IsPolicyRef(tag, tag) {
			t.Fatal(tag)
		}
	}
	if IsPolicyRef("PROXY", "PROXY") || !IsPolicyRef("pg:PROXY", "PROXY") || !IsPolicyRef("Pool", "Pool") {
		t.Fatal("policy alias collision")
	}
}

func TestTypedPolicyBindingsPreserveRouteSemantics(t *testing.T) {
	res, err := Compile(CompileRequest{
		PolicyGroupsEnabled: true, OutboundMode: "RULE",
		PolicyGroups: []PolicyGroupInput{
			{ID: 1, Tag: "Main", MemberRefs: []string{"block"}},
			{ID: 2, Tag: "PROXY", MemberRefs: []string{"DIRECT"}},
			{ID: 3, Tag: "node:42", MemberRefs: []string{"block"}},
		},
		RuleOutbounds: []string{"PROXY", "pg:PROXY", "node:42", "pg:node:42"},
	})
	if err != nil {
		t.Fatal(err)
	}
	for ref, want := range map[string]string{"PROXY": "Main", "pg:PROXY": "PROXY", "node:42": "Main", "pg:node:42": "node:42"} {
		if res.RuleOutboundMap[ref] != want {
			t.Errorf("%s: got %q, want %q", ref, res.RuleOutboundMap[ref], want)
		}
	}
}
