package topology

import "testing"

func TestDynamicMembersReusedAcrossCompilationStages(t *testing.T) {
	st := newCompilerState(largeCompileRequest())
	st.ensureGroundedDynamic()
	if len(st.matches) != 20 {
		t.Fatalf("got %d filter evaluations, want 20", len(st.matches))
	}
	groups := make(map[string]map[string]any)
	var order []string
	for _, pg := range st.orderedGroups {
		first := st.matches[pgStackKey(pg)]
		if len(first.indices) != 1500 {
			t.Fatal("unexpected number of matches")
		}
		if err := st.compilePolicyGroup(pg, nil, groups, &order); err != nil {
			t.Fatal(err)
		}
		after := st.matches[pgStackKey(pg)]
		if &first.indices[0] != &after.indices[0] {
			t.Fatal("dynamic members recomputed")
		}
	}
}
