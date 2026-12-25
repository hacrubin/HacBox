package subscription

import (
	"fmt"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-shared/topology"
)

// FinalizeFullBundle runs after fetching providers. Both platforms must restore
// dependencies before pruning and derive all indexes from the final node list.
func FinalizeFullBundle(b *ParsedBundle, previous []topology.ProfileInput) error {
	if len(b.Proxies) == 0 && len(b.ProviderFetchFailures) > 0 {
		return fmt.Errorf("proxy-provider fetch failed (%s); existing nodes preserved", strings.Join(b.ProviderFetchFailures, ", "))
	}
	var providers []ProxyProviderSpec
	for _, spec := range b.ProxyProviders {
		if err := ValidateBundleFilters(&ParsedBundle{ProxyProviders: []ProxyProviderSpec{spec}}); err != nil {
			b.Warnings = append(b.Warnings, err.Error())
			continue
		}
		providers = append(providers, spec)
	}
	b.ProxyProviders = providers
	for i, pg := range b.PolicyGroups {
		if err := ValidateBundleFilters(&ParsedBundle{PolicyGroups: []ParsedPolicyGroup{pg}}); err != nil {
			b.Warnings = append(b.Warnings, err.Error())
			if i == 0 && (len(previous) > 0 || len(b.PolicyGroups) == 1) {
				return err
			}
			// Never turn an invalid include/exclude into an unrestricted group.
			b.PolicyGroups[i] = ParsedPolicyGroup{Tag: pg.Tag, Type: "selector", Members: []string{"REJECT"}, Hidden: pg.Hidden}
		}
	}
	if len(b.ProviderFetchFailures) > 0 && len(previous) > 0 {
		restoreProviderNodes(b, previous)
	}
	ExpandProviderGroups(b)
	if len(previous) > 0 && len(b.PolicyGroups) > 0 {
		first := b.PolicyGroups[0]
		if len(first.UseProviders) > 0 && !first.IncludeAllNodes && len(first.Members) == 0 {
			return fmt.Errorf("primary policy group %q has no matching provider nodes; existing configuration preserved", first.Tag)
		}
	}
	hadPrimaryTarget := false
	if len(b.PolicyGroups) > 0 {
		for _, member := range b.PolicyGroups[0].Members {
			if !strings.EqualFold(member, "REJECT") {
				hadPrimaryTarget = true
				break
			}
		}
	}
	PruneBrokenDetourNodes(b)
	if hadPrimaryTarget && len(previous) > 0 {
		first := b.PolicyGroups[0]
		if !first.IncludeAllNodes && len(first.Members) == 1 && first.Members[0] == "REJECT" {
			return fmt.Errorf("primary policy group %q lost its only upstream; existing configuration preserved", first.Tag)
		}
	}
	if err := ValidateBundleDependencies(b); err != nil {
		return err
	}
	if err := b.ValidateCompatibility(); err != nil {
		return err
	}
	PopulateDynamicGroupMatches(b)
	b.ValidatedByCore = true
	return nil
}

type nodeSource struct{ provider, name string }

func restoreProviderNodes(b *ParsedBundle, previous []topology.ProfileInput) {
	failed := make(map[string]bool)
	for _, name := range b.ProviderFetchFailures {
		failed[name] = true
	}
	type filters struct{ include, exclude *topology.FilterRegex }
	allowed := make(map[string]filters)
	for _, spec := range b.ProxyProviders {
		if !failed[spec.Name] {
			continue
		}
		var f filters
		if v := strings.TrimSpace(spec.Filter); v != "" {
			f.include, _ = topology.CompileFilterRegex(v)
		}
		if v := strings.TrimSpace(spec.ExcludeFilter); v != "" {
			f.exclude, _ = topology.CompileFilterRegex(v)
		}
		allowed[spec.Name] = f
	}
	used := make(map[string]bool)
	for _, p := range b.Proxies {
		used[p.Name] = true
	}
	byID := make(map[int64]nodeSource)
	counts := make(map[string]int)
	start := len(b.Proxies)
	for _, p := range previous {
		cfg := p.Config
		if cfg.SourceName == "" {
			cfg.SourceName = p.Name
		}
		byID[p.ID] = nodeSource{cfg.SourceProvider, cfg.SourceName}
		f, ok := allowed[cfg.SourceProvider]
		if !ok || f.include != nil && !f.include.MatchString(cfg.SourceName) || f.exclude != nil && f.exclude.MatchString(cfg.SourceName) {
			continue
		}
		name := p.Name
		for n := 2; used[name]; n++ {
			name = fmt.Sprintf("%s (%d)", p.Name, n)
		}
		used[name] = true
		b.Proxies = append(b.Proxies, ParsedProxy{Name: name, Config: cfg, ProviderName: cfg.SourceProvider})
		counts[cfg.SourceProvider]++
	}
	// Resolve old IDs by exact provider and original name, never by a recycled
	// display name. An unavailable upstream must not become an unchained node.
	targets := make(map[nodeSource]int)
	for i, p := range b.Proxies {
		key := nodeSource{p.ProviderName, filterMatchName(p)}
		if _, exists := targets[key]; exists {
			targets[key] = -1
		} else {
			targets[key] = i
		}
	}
	groups := make(map[string]bool)
	for _, g := range b.PolicyGroups {
		groups[g.Tag] = true
	}
	for i := start; i < len(b.Proxies); i++ {
		p := &b.Proxies[i]
		ref := strings.TrimSpace(p.Config.DetourRef)
		p.Config.DetourRef = ""
		if ref == "" {
			continue
		}
		p.DialerProxyName = ref
		if tag, ok := strings.CutPrefix(ref, "pg:"); ok {
			if groups[tag] {
				p.DialerProxyName = tag
			} else {
				p.unresolved = true
			}
		} else if raw, ok := strings.CutPrefix(ref, "node:"); ok {
			id, err := strconv.ParseInt(raw, 10, 64)
			key, known := byID[id]
			idx, found := targets[key]
			if err != nil || !known || !found || idx < 0 {
				p.unresolved = true
				continue
			}
			target := b.Proxies[idx].Name
			p.DialerProxyName = target
			p.cachedTarget = target
		}
	}
	for _, name := range b.ProviderFetchFailures {
		if n := counts[name]; n > 0 {
			b.Warnings = append(b.Warnings, fmt.Sprintf("proxy-provider %q refresh failed; kept %d cached node(s)", name, n))
		}
	}
}

// explicitCycles finds strongly connected components of explicit dependencies.
// Dynamic groups are resolved separately because they exclude their ancestors.
func explicitCycles(b *ParsedBundle) (nodes map[int]bool, groups map[int]map[string]bool) {
	n := len(b.Proxies)
	edges := make([][]int, n+len(b.PolicyGroups))
	index := make(map[string]int, len(edges))
	for i, p := range b.Proxies {
		index[p.Name] = i
	}
	for i, g := range b.PolicyGroups {
		index[g.Tag] = n + i
	}
	add := func(i int, name string) {
		name = strings.TrimSpace(name)
		if isBuiltinDetourTarget(name) {
			return
		}
		j, ok := index[name]
		if !ok && strings.HasPrefix(name, "pg:") {
			j, ok = index[name[3:]]
			ok = ok && j >= n
		}
		if ok {
			edges[i] = append(edges[i], j)
		}
	}
	for i, p := range b.Proxies {
		if j := p.DialerProxyIndex; j != nil && *j >= 0 && *j < n {
			edges[i] = append(edges[i], *j)
		} else if p.DialerProxyName != "" {
			add(i, p.DialerProxyName)
		}
	}
	for i, g := range b.PolicyGroups {
		for _, m := range g.Members[:max(0, len(g.Members)-len(g.ProviderMemberIndices))] {
			switch strings.ToUpper(strings.TrimSpace(m)) {
			case "BLOCK", "REJECT", "REJECT-DROP":
				continue
			}
			add(i+n, m)
		}
		for _, j := range g.ProviderMemberIndices {
			if j >= 0 && j < n {
				edges[i+n] = append(edges[i+n], j)
			}
		}
	}
	nodes, groups = map[int]bool{}, map[int]map[string]bool{}
	order, low := make([]int, len(edges)), make([]int, len(edges))
	onStack := make([]bool, len(edges))
	var stack []int
	seq := 0
	var visit func(int)
	visit = func(v int) {
		seq++
		order[v], low[v] = seq, seq
		stack = append(stack, v)
		onStack[v] = true
		self := false
		for _, w := range edges[v] {
			if w == v {
				self = true
			}
			if order[w] == 0 {
				visit(w)
				low[v] = min(low[v], low[w])
			} else if onStack[w] {
				low[v] = min(low[v], order[w])
			}
		}
		if low[v] != order[v] {
			return
		}
		start := len(stack) - 1
		for stack[start] != v {
			start--
		}
		component := stack[start:]
		circular := self || len(component) > 1
		var tags map[string]bool
		for _, w := range component {
			onStack[w] = false
			if !circular {
				continue
			}
			if w < n {
				nodes[w] = true
				continue
			}
			if tags == nil {
				tags = make(map[string]bool)
			}
			tags[b.PolicyGroups[w-n].Tag] = true
			groups[w-n] = tags
		}
		stack = stack[:start]
	}
	for v := range edges {
		if order[v] == 0 {
			visit(v)
		}
	}
	return
}

// Preserve the provider suffix and its parallel indices. Losing a proxy must
// not promote DIRECT or make an empty group borrow an unrelated node.
func (g *ParsedPolicyGroup) retainMembers(kept []string) {
	if len(g.Members) > 0 && (len(kept) == 0 && !g.IncludeAllNodes ||
		len(kept) > 0 && isBuiltinDetourTarget(kept[0]) && !isBuiltinDetourTarget(g.Members[0])) {
		kept = append([]string{"REJECT"}, kept...)
	}
	g.Members = kept
}
