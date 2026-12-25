package override

import (
	"encoding/json"
	"fmt"
	"net/netip"
	"net/url"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

var overrideNodeRefPattern = regexp.MustCompile(`(?i)node:(\d+)`)

// UnparseableOverrideProtectedNodeIDs returns node IDs that appear inside raw overrideJSON
// when raw overrideJSON cannot be safely parsed as a structured JSON object, so callers
// such as deduplication can avoid deleting nodes that an unparseable override may depend on.
func UnparseableOverrideProtectedNodeIDs(overrideJSON string) map[int64]bool {
	trimmed := strings.TrimSpace(overrideJSON)
	if trimmed == "" {
		return nil
	}
	var obj map[string]any
	if err := json.Unmarshal([]byte(trimmed), &obj); err == nil && obj != nil {
		return nil
	}
	matches := overrideNodeRefPattern.FindAllStringSubmatch(trimmed, -1)
	if len(matches) == 0 {
		return nil
	}
	out := make(map[int64]bool, len(matches))
	for _, m := range matches {
		if len(m) < 2 {
			continue
		}
		if id, err := strconv.ParseInt(m[1], 10, 64); err == nil && id > 0 {
			out[id] = true
		}
	}
	return out
}

// RemapAppendNodeGroupRefs also updates explicit Mihomo outbound fields. Never
// substitute inside a matcher, comment, JSON patch or unrelated extension.
func RemapAppendNodeGroupRefs(overrideJSON string, remapped map[int64]int64) (string, bool) {
	trimmed := strings.TrimSpace(overrideJSON)
	if trimmed == "" || len(remapped) == 0 {
		return overrideJSON, false
	}
	var root map[string]any
	if err := json.Unmarshal([]byte(trimmed), &root); err != nil || root == nil {
		return overrideJSON, false
	}
	rawGroups, _ := root["appendNodeGroups"].([]any)
	anyChanged := false
	for i, item := range rawGroups {
		entry, ok := item.(map[string]any)
		if !ok {
			continue
		}
		rawRefs, ok := entry["memberRefs"].([]any)
		if !ok || len(rawRefs) == 0 {
			continue
		}
		seen := make(map[string]bool, len(rawRefs))
		nextRefs := make([]any, 0, len(rawRefs))
		entryChanged := false
		for _, r := range rawRefs {
			s, ok := r.(string)
			if !ok {
				nextRefs = append(nextRefs, r)
				continue
			}
			clean := strings.TrimSpace(s)
			mapped := clean
			if strings.HasPrefix(strings.ToLower(clean), "node:") {
				if id, err := strconv.ParseInt(strings.TrimSpace(clean[5:]), 10, 64); err == nil {
					if nextID, exists := remapped[id]; exists && nextID != id {
						mapped = fmt.Sprintf("node:%d", nextID)
						entryChanged = true
					}
				}
			}
			if mapped == "" {
				continue
			}
			if !seen[mapped] {
				seen[mapped] = true
				nextRefs = append(nextRefs, mapped)
			} else {
				entryChanged = true
			}
		}
		if entryChanged {
			entry["memberRefs"] = nextRefs
			rawGroups[i] = entry
			anyChanged = true
		}
	}
	if anyChanged {
		root["appendNodeGroups"] = rawGroups
	}
	for _, key := range []string{"prependRules", "appendRules"} {
		lines, _ := root[key].([]any)
		for i, v := range lines {
			if line, ok := v.(string); ok {
				next := RewriteRuleNode(line, func(id int64) string {
					if n := remapped[id]; n > 0 && n != id {
						return fmt.Sprintf("node:%d", n)
					}
					return ""
				})
				if next != line {
					lines[i] = next
					anyChanged = true
				}
			}
		}
	}
	if !anyChanged {
		return overrideJSON, false
	}
	encoded, err := json.Marshal(root)
	if err != nil {
		return overrideJSON, false
	}
	return string(encoded), true
}

// GroupNodeAppend injects custom/chain node refs into target policy group(s) on every compile,
// surviving subscription refreshes in FULL_CONFIG or NODES_ONLY mode.
type GroupNodeAppend struct {
	TargetGroupTag string   `json:"targetGroupTag"` // exact group tag or "*" for all selector groups
	MemberRefs     []string `json:"memberRefs"`     // canonical refs such as "node:42"
}

// Config is the portable user override layer applied cleanly on top of compiled sing-box configs
// across Android, Windows, macOS, and CloudSync.
type Config struct {
	Enabled          bool                `json:"enabled"`
	PrependRules     []string            `json:"prependRules,omitempty"`
	AppendRules      []string            `json:"appendRules,omitempty"`
	Hosts            map[string][]string `json:"hosts,omitempty"`
	DirectDns        string              `json:"directDns,omitempty"`
	RemoteDns        string              `json:"remoteDns,omitempty"`
	AppendNodeGroups []GroupNodeAppend   `json:"appendNodeGroups,omitempty"`
	JsonMergePatch   string              `json:"jsonMergePatch,omitempty"`
}

// HasActiveChanges reports whether cfg has anything to apply.
func (c Config) HasActiveChanges() bool {
	if !c.Enabled {
		return false
	}
	return len(c.PrependRules) > 0 ||
		len(c.AppendRules) > 0 ||
		len(c.Hosts) > 0 ||
		strings.TrimSpace(c.DirectDns) != "" ||
		strings.TrimSpace(c.RemoteDns) != "" ||
		len(c.AppendNodeGroups) > 0 ||
		strings.TrimSpace(c.JsonMergePatch) != ""
}

// ExtractReferencedRuleSetTags returns a deduplicated, sorted list of lowercase
// rule-set tags referenced by enabled override PrependRules / AppendRules
// (via RULE-SET, GEOSITE, GEOIP, or raw sing-box JSON rule_set lines) so callers
// can resolve and mount locally installed .srs/.json files even when no GUI rule
// references them.
func ExtractReferencedRuleSetTags(overrideJSON string) []string {
	trimmed := strings.TrimSpace(overrideJSON)
	if trimmed == "" {
		return nil
	}
	var cfg Config
	if err := json.Unmarshal([]byte(trimmed), &cfg); err != nil || !cfg.Enabled {
		return nil
	}
	seen := make(map[string]bool)
	addTag := func(raw string) {
		tag := strings.ToLower(strings.TrimSpace(raw))
		if tag != "" {
			seen[tag] = true
		}
	}
	scanLines := func(lines []string) {
		for _, raw := range lines {
			line := strings.TrimSpace(raw)
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			if strings.HasPrefix(line, "{") {
				var obj map[string]any
				if err := json.Unmarshal([]byte(line), &obj); err == nil {
					switch v := obj["rule_set"].(type) {
					case string:
						addTag(v)
					case []any:
						for _, item := range v {
							if s, ok := item.(string); ok {
								addTag(s)
							}
						}
					}
				}
				continue
			}
			atom, ok := subscription.ParseMihomoRuleLine(line)
			if !ok {
				continue
			}
			switch atom.Kind {
			case "GEOIP", "GEOSITE":
				addTag(subscription.MapBuiltinRuleSetTag(atom.Kind, atom.Value))
			case "RULE-SET":
				addTag(atom.Value)
			}
		}
	}
	scanLines(cfg.PrependRules)
	scanLines(cfg.AppendRules)
	if len(seen) == 0 {
		return nil
	}
	out := make([]string, 0, len(seen))
	for tag := range seen {
		out = append(out, tag)
	}
	sort.Strings(out)
	return out
}

// ApplyToPolicyGroups returns a copy of groups with AppendNodeGroups injected (deduplicated).
func ApplyToPolicyGroups(groups []topology.PolicyGroupInput, cfg Config) []topology.PolicyGroupInput {
	if !cfg.Enabled || len(cfg.AppendNodeGroups) == 0 || len(groups) == 0 {
		return groups
	}
	out := make([]topology.PolicyGroupInput, len(groups))
	for i, g := range groups {
		cp := g
		cp.MemberRefs = append([]string(nil), g.MemberRefs...)
		seen := make(map[string]bool, len(cp.MemberRefs))
		for _, r := range cp.MemberRefs {
			seen[strings.TrimSpace(r)] = true
		}
		for _, rule := range cfg.AppendNodeGroups {
			target := strings.TrimSpace(rule.TargetGroupTag)
			match := false
			if target == "*" {
				match = strings.EqualFold(cp.Type, "selector") || cp.Type == ""
			} else if target != "" {
				match = cp.Tag == target
			}
			if !match {
				continue
			}
			for _, ref := range rule.MemberRefs {
				clean := strings.TrimSpace(ref)
				if clean == "" || seen[clean] {
					continue
				}
				seen[clean] = true
				cp.MemberRefs = append(cp.MemberRefs, clean)
			}
		}
		out[i] = cp
	}
	return out
}

// ReferencesPolicyGroup checks destinations, never matcher values or comments.
func (cfg Config) ReferencesPolicyGroup(tag string) bool {
	if !cfg.Enabled || tag == "" {
		return false
	}
	for _, g := range cfg.AppendNodeGroups {
		if strings.TrimSpace(g.TargetGroupTag) == tag {
			return true
		}
		for _, ref := range g.MemberRefs {
			if strings.TrimSpace(ref) == "pg:"+tag {
				return true
			}
		}
	}
	known := map[string]bool{tag: true}
	for i, lines := range [][]string{cfg.PrependRules, cfg.AppendRules} {
		for _, raw := range lines {
			line := strings.TrimSpace(raw)
			if strings.HasPrefix(line, "{") {
				var obj struct{ Outbound string }
				if json.Unmarshal([]byte(line), &obj) == nil && obj.Outbound == tag {
					return true
				}
				continue
			}
			atom, ok := subscription.ParseMihomoRuleLine(line)
			if !ok || i == 0 && atom.Kind == "MATCH" {
				continue
			}
			if target, ok := resolveOverrideTargetTag(atom.Outbound, known, ""); ok && target == tag {
				return true
			}
		}
	}
	return false
}

// RewriteRuleNode edits only the parsed outbound field. An empty replacement
// means that the reference belongs to an unaffected subscription.
func RewriteRuleNode(line string, replace func(int64) string) string {
	if strings.HasPrefix(strings.TrimSpace(line), "{") {
		return line
	}
	atom, ok := subscription.ParseMihomoRuleLine(line)
	if !ok || !strings.HasPrefix(strings.ToLower(atom.Outbound), "node:") {
		return line
	}
	id, err := strconv.ParseInt(strings.TrimSpace(atom.Outbound[5:]), 10, 64)
	if err != nil || id <= 0 {
		return line
	}
	next := replace(id)
	if next == "" || next == atom.Outbound {
		return line
	}
	fields := strings.Split(line, ",")
	pos := atom.OutboundIndex()
	fields[pos] = strings.Replace(fields[pos], atom.Outbound, next, 1)
	return strings.Join(fields, ",")
}

// RuleNodeRefs ensures a node referenced only from an override is compiled.
func (cfg Config) RuleNodeRefs() []string {
	if !cfg.Enabled {
		return nil
	}
	var refs []string
	for _, lines := range [][]string{cfg.PrependRules, cfg.AppendRules} {
		for _, line := range lines {
			RewriteRuleNode(line, func(id int64) string {
				refs = append(refs, fmt.Sprintf("node:%d", id))
				return ""
			})
		}
	}
	return refs
}

// ApplyOptions controls strictness when applying user overrides to a sing-box config.
type ApplyOptions struct {
	// AllowMissingNodeTargets degrades rules/MATCH targeting deleted node:<id> profiles
	// to fail-closed reject/block with warnings instead of aborting compilation (used on
	// external subscription refreshes and runtime startup; user override saves stay strict).
	AllowMissingNodeTargets bool
}

func ApplyToSingBoxJSON(configJSON string, cfg Config, subHosts map[string][]string, primaryTag string) (string, []string, error) {
	return ApplyForMode(configJSON, cfg, subHosts, primaryTag, "RULE")
}

// ApplyForMode keeps routing policy under the control of the mode selected by
// the user. Filtering happens before rule compilation (including paired DNS).
func ApplyForMode(configJSON string, cfg Config, subHosts map[string][]string, primaryTag, mode string) (string, []string, error) {
	return ApplyForModeWithOptions(configJSON, cfg, subHosts, primaryTag, mode, ApplyOptions{})
}

func ApplyForModeWithOptions(configJSON string, cfg Config, subHosts map[string][]string, primaryTag, mode string, opts ApplyOptions) (string, []string, error) {
	restricted := strings.EqualFold(mode, "GLOBAL") || strings.EqualFold(mode, "DIRECT")
	if restricted {
		cfg.PrependRules = nil
		cfg.AppendRules = nil
	}
	needHosts := len(subHosts) > 0 || (cfg.Enabled && len(cfg.Hosts) > 0)
	if !needHosts && !cfg.HasActiveChanges() {
		return configJSON, nil, nil
	}

	var root map[string]any
	if err := json.Unmarshal([]byte(configJSON), &root); err != nil {
		return "", nil, fmt.Errorf("override: invalid base sing-box JSON: %w", err)
	}
	var warnings []string

	// Collect known outbound tags (and Tailscale endpoint tags) so override rule targets
	// validate cleanly and prependRules never hijack loopback/Tailscale/TUN-self rules.
	knownTags := map[string]bool{"direct": true, "block": true}
	tailscaleTags := map[string]bool{}
	if obs, ok := root["outbounds"].([]any); ok {
		for _, item := range obs {
			if m, ok := item.(map[string]any); ok {
				if tag, ok := m["tag"].(string); ok && tag != "" {
					knownTags[tag] = true
				}
			}
		}
	}
	if eps, ok := root["endpoints"].([]any); ok {
		for _, item := range eps {
			if m, ok := item.(map[string]any); ok {
				tag, _ := m["tag"].(string)
				if tag != "" {
					knownTags[tag] = true
					if typ, _ := m["type"].(string); strings.EqualFold(typ, "tailscale") {
						tailscaleTags[tag] = true
					}
				}
			}
		}
	}
	if strings.TrimSpace(primaryTag) == "" || !knownTags[primaryTag] {
		if knownTags["proxy"] {
			primaryTag = "proxy"
		} else {
			primaryTag = "direct"
		}
	}

	// 1. Optional DNS server overrides (directDns / remoteDns) run before rule compilation
	// so direct-domain DNS/resolve hygiene sees the effective dns-direct / dns-remote config.
	if cfg.Enabled {
		resolver := ""
		if hasDnsServerTag(root, "dns-bootstrap") {
			resolver = "dns-bootstrap"
		} else if hasDnsServerTag(root, "dns-local") {
			resolver = "dns-local"
		}
		if d := strings.TrimSpace(cfg.DirectDns); d != "" {
			if srv := buildDnsServerObj("dns-direct", d, "", resolver); srv != nil {
				replaceDnsServer(root, "dns-direct", srv)
			} else {
				warnings = append(warnings, fmt.Sprintf("ignored invalid directDns override: %q", d))
			}
		}
		if r := strings.TrimSpace(cfg.RemoteDns); r != "" {
			detour := primaryTag
			if detour == "direct" {
				detour = ""
			}
			if srv := buildDnsServerObj("dns-remote", r, detour, resolver); srv != nil {
				replaceDnsServer(root, "dns-remote", srv)
			} else {
				warnings = append(warnings, fmt.Sprintf("ignored invalid remoteDns override: %q", r))
			}
		}
	}

	// 2. Prepend / Append Mihomo rule lines (with paired DNS/resolve hygiene for FakeIP/Direct)
	if cfg.Enabled && (len(cfg.PrependRules) > 0 || len(cfg.AppendRules) > 0) {
		if !opts.AllowMissingNodeTargets {
			for _, ref := range cfg.RuleNodeRefs() {
				if _, ok := resolveOverrideTargetTag(ref, knownTags, primaryTag); !ok {
					return "", warnings, fmt.Errorf("override rule node %q unavailable", ref)
				}
			}
		}
		routeObj, _ := root["route"].(map[string]any)
		if routeObj == nil {
			routeObj = map[string]any{}
			root["route"] = routeObj
		}
		knownRuleSets := map[string]string{} // lowercase -> canonical tag
		if rsList, ok := routeObj["rule_set"].([]any); ok {
			for _, item := range rsList {
				if m, ok := item.(map[string]any); ok {
					if tag, ok := m["tag"].(string); ok && tag != "" {
						knownRuleSets[strings.ToLower(strings.TrimSpace(tag))] = tag
					}
				}
			}
		}
		dnsOpts := inspectDnsRuleOptions(root)
		existingRules, _ := routeObj["rules"].([]any)
		prepended, prependDNS, _ := compileRuleLines(cfg.PrependRules, knownTags, knownRuleSets, primaryTag, false, opts.AllowMissingNodeTargets, dnsOpts, &warnings)
		appended, appendDNS, appendFinal := compileRuleLines(cfg.AppendRules, knownTags, knownRuleSets, primaryTag, true, opts.AllowMissingNodeTargets, dnsOpts, &warnings)

		if len(prepended) > 0 {
			insertAt := findPrependInsertIndex(existingRules, tailscaleTags)
			merged := make([]any, 0, len(existingRules)+len(prepended))
			merged = append(merged, existingRules[:insertAt]...)
			merged = append(merged, prepended...)
			merged = append(merged, existingRules[insertAt:]...)
			existingRules = merged
		}
		if len(appended) > 0 {
			existingRules = append(existingRules, appended...)
		}
		if appendFinal == "block" {
			// Newer sing-box builds use a reject action, not a synthetic block
			// outbound. Never fall through to a different node on a stale pin.
			existingRules = append(existingRules, map[string]any{
				"network": []string{"tcp", "udp"}, "action": "reject", "no_drop": true,
			})
		} else if appendFinal != "" {
			routeObj["final"] = appendFinal
		}
		routeObj["rules"] = existingRules
		if len(prependDNS) > 0 || len(appendDNS) > 0 {
			injectOverrideDNSRules(root, prependDNS, appendDNS)
		}
	}

	// 3. Merge static DNS hosts (subscription hosts + user override hosts)
	// Always runs after step 2 so static hosts sit at dns.rules[0] with highest priority.
	mergedHosts := make(map[string][]string)
	addHostMap(mergedHosts, subHosts, &warnings)
	if cfg.Enabled {
		addHostMap(mergedHosts, cfg.Hosts, &warnings)
	}
	if len(mergedHosts) > 0 {
		injectHostsDNS(root, mergedHosts)
	}

	// 4. Advanced RFC 7396 JSON Merge Patch
	if cfg.Enabled && strings.TrimSpace(cfg.JsonMergePatch) != "" {
		var patch any
		if err := json.Unmarshal([]byte(cfg.JsonMergePatch), &patch); err != nil {
			return "", warnings, fmt.Errorf("override JSON patch syntax error: %w", err)
		}
		pm, ok := patch.(map[string]any)
		if !ok {
			return "", warnings, fmt.Errorf("override JSON patch must be a JSON object")
		}
		if restricted {
			// A merge patch replaces entire arrays and can even change an outbound's
			// implementation without changing its tag. Retain the compiled packet path.
			for key := range pm {
				switch strings.ToLower(key) {
				case "route", "outbounds", "endpoints":
					delete(pm, key)
				}
			}
		}
		root = mergePatchObject(root, pm)
	}
	if cfg.Enabled && !strings.EqualFold(mode, "DIRECT") {
		warnings = append(warnings, InjectionWarnings(root, cfg.AppendNodeGroups)...)
	}

	encoded, err := json.MarshalIndent(root, "", "  ")
	if err != nil {
		return "", warnings, err
	}
	return string(encoded), warnings, nil
}

// InjectionWarnings checks real, compiled membership, including wildcard
// expansion and rules whose target or referenced node no longer exists.
func InjectionWarnings(root map[string]any, rules []GroupNodeAppend) []string {
	if len(rules) == 0 {
		return nil
	}
	members := map[string]map[string]bool{}
	selectors := map[string]bool{}
	obs, _ := root["outbounds"].([]any)
	for _, item := range obs {
		ob, _ := item.(map[string]any)
		tag, _ := ob["tag"].(string)
		children, ok := ob["outbounds"].([]any)
		if !ok {
			continue
		}
		if ob["type"] == "selector" {
			selectors[tag] = true
		}
		members[tag] = map[string]bool{}
		for _, raw := range children {
			if s, ok := raw.(string); ok {
				members[tag][s] = true
			}
		}
	}
	var warns []string
	for i, r := range rules {
		target := strings.TrimSpace(r.TargetGroupTag)
		targets := []string{target}
		if target == "*" {
			targets = nil
			for tag := range selectors {
				targets = append(targets, tag)
			}
			sort.Strings(targets)
		}
		if len(targets) == 0 || members[targets[0]] == nil {
			warns = append(warns, fmt.Sprintf("appendNodeGroups[%d]: group %q not found", i, target))
			continue
		}
		if len(r.MemberRefs) == 0 {
			warns = append(warns, fmt.Sprintf("appendNodeGroups[%d]: no members", i))
			continue
		}
		for j, raw := range r.MemberRefs {
			tag := strings.TrimSpace(raw)
			switch strings.ToLower(tag) {
			case "direct":
				tag = "direct"
			case "block", "reject":
				tag = "block"
			default:
				if strings.HasPrefix(tag, "node:") {
					if id, err := strconv.ParseInt(strings.TrimSpace(tag[5:]), 10, 64); err == nil && id > 0 {
						tag = fmt.Sprintf("node_%d", id)
					}
				} else if strings.HasPrefix(tag, "pg:") {
					tag = strings.TrimSpace(tag[3:])
				}
			}
			for _, dst := range targets {
				if !members[dst][tag] {
					warns = append(warns, fmt.Sprintf("appendNodeGroups[%d].memberRefs[%d]: member unavailable in %q", i, j, dst))
					break
				}
			}
		}
	}
	return warns
}

// ParseHostsText parses lines like "example.com = 1.2.3.4, 5.6.7.8" or "1.2.3.4 example.com".
func ParseHostsText(raw string) map[string][]string {
	out := make(map[string][]string)
	for _, line := range strings.Split(raw, "\n") {
		s := strings.TrimSpace(line)
		if s == "" || strings.HasPrefix(s, "#") {
			continue
		}
		if idx := strings.IndexAny(s, "=:"); idx > 0 && !strings.Contains(s[:idx], " ") {
			host := strings.TrimSpace(s[:idx])
			rhs := strings.TrimSpace(s[idx+1:])
			// Guard against bare IPv6 address before space (e.g. "::1 localhost")
			if _, err := netip.ParseAddr(strings.Fields(s)[0]); err != nil && host != "" {
				for _, tok := range strings.FieldsFunc(rhs, func(r rune) bool { return r == ',' || r == ' ' || r == '\t' }) {
					if addr, err := netip.ParseAddr(strings.TrimSpace(tok)); err == nil {
						out[host] = append(out[host], addr.String())
					}
				}
				continue
			}
		}
		fields := strings.Fields(s)
		if len(fields) >= 2 {
			if addr, err := netip.ParseAddr(fields[0]); err == nil {
				for _, h := range fields[1:] {
					if strings.HasPrefix(h, "#") {
						break
					}
					out[h] = append(out[h], addr.String())
				}
			} else {
				// Also accept "domain ip [ip2 ...]" format
				host := fields[0]
				for _, tok := range fields[1:] {
					if strings.HasPrefix(tok, "#") {
						break
					}
					if addr, err := netip.ParseAddr(strings.TrimRight(tok, ",")); err == nil {
						out[host] = append(out[host], addr.String())
					}
				}
			}
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

type overrideDnsOptions struct {
	hasDirect         bool
	directIsLocal     bool
	hasRemote         bool
	hasFakeIP         bool
	fakeIPQueryTypes  []string
	emitDirectResolve bool
}

func inspectDnsRuleOptions(root map[string]any) overrideDnsOptions {
	var opts overrideDnsOptions
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj == nil {
		return opts
	}
	servers, _ := dnsObj["servers"].([]any)
	for _, item := range servers {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		tag, _ := m["tag"].(string)
		typ, _ := m["type"].(string)
		switch tag {
		case "dns-direct":
			opts.hasDirect = true
			opts.directIsLocal = strings.EqualFold(typ, "local")
		case "dns-remote":
			opts.hasRemote = true
		case "dns-fakeip":
			opts.hasFakeIP = true
			opts.fakeIPQueryTypes = []string{"A"}
			if v6, _ := m["inet6_range"].(string); strings.TrimSpace(v6) != "" {
				opts.fakeIPQueryTypes = append(opts.fakeIPQueryTypes, "AAAA")
			}
		}
	}
	opts.emitDirectResolve = opts.hasFakeIP || (opts.hasDirect && !opts.directIsLocal)
	return opts
}

func ruleHasInbound(m map[string]any, target string) bool {
	switch v := m["inbound"].(type) {
	case string:
		return v == target
	case []any:
		for _, item := range v {
			if s, ok := item.(string); ok && s == target {
				return true
			}
		}
	case []string:
		for _, s := range v {
			if s == target {
				return true
			}
		}
	}
	return false
}

func ruleMatchesAnyTag(raw any, tags map[string]bool) bool {
	if len(tags) == 0 {
		return false
	}
	switch v := raw.(type) {
	case string:
		return tags[v]
	case []any:
		for _, item := range v {
			if s, ok := item.(string); ok && tags[s] {
				return true
			}
		}
	case []string:
		for _, s := range v {
			if tags[s] {
				return true
			}
		}
	}
	return false
}

func isLeadingProtectedRouteRule(m map[string]any, tailscaleTags map[string]bool) bool {
	action, _ := m["action"].(string)
	if action == "hijack-dns" || action == "sniff" || action == "resolve" {
		return true
	}
	outbound, _ := m["outbound"].(string)
	// TUN self-process loop prevention rule (inbound: ["tun-in"], process_path_regex: [...], outbound: "direct")
	if outbound == "direct" && ruleHasInbound(m, "tun-in") && m["process_path_regex"] != nil {
		return true
	}
	// Tailscale reserved rules: loopback reply on ts endpoint inbound, or preferred_by ts endpoint
	if ruleMatchesAnyTag(m["preferred_by"], tailscaleTags) {
		return true
	}
	if outbound == "direct" && ruleMatchesAnyTag(m["inbound"], tailscaleTags) {
		return true
	}
	// TUN Per-App allowlist/bypass logical gate: type=logical, mode=and, first sub-rule inbound=["tun-in"], outbound="direct"
	if outbound == "direct" && m["type"] == "logical" && m["mode"] == "and" {
		if subRules, ok := m["rules"].([]any); ok && len(subRules) > 0 {
			if first, ok := subRules[0].(map[string]any); ok && ruleHasInbound(first, "tun-in") {
				return true
			}
		}
	}
	return false
}

func findPrependInsertIndex(rules []any, tailscaleTags map[string]bool) int {
	idx := 0
	for i, item := range rules {
		m, ok := item.(map[string]any)
		if !ok {
			break
		}
		if isLeadingProtectedRouteRule(m, tailscaleTags) {
			idx = i + 1
			continue
		}
		break
	}
	return idx
}

func resolveOverrideTargetTag(raw string, knownTags map[string]bool, primaryTag string) (string, bool) {
	t := strings.TrimSpace(raw)
	switch strings.ToUpper(t) {
	case "DIRECT", "PASS":
		return "direct", true
	case "PROXY":
		return primaryTag, true
	}
	lower := strings.ToLower(t)
	if strings.HasPrefix(lower, "node:") {
		if id, err := strconv.ParseInt(strings.TrimSpace(t[5:]), 10, 64); err == nil && id > 0 {
			nodeTag := topology.NodeTag(id)
			if knownTags[nodeTag] {
				return nodeTag, true
			}
		}
	}
	clean := t
	if strings.HasPrefix(lower, "pg:") {
		clean = strings.TrimSpace(t[3:])
	}
	if knownTags[clean] {
		return clean, true
	}
	return "", false
}

func compileProcessNameRegex(rawPattern string) (string, error) {
	if _, err := regexp.Compile(rawPattern); err != nil {
		return "", err
	}
	inner := rawPattern
	// Strip outer anchors when users write Mihomo patterns like "^chrome.*\\.exe$"
	// so wrapping with path-separator boundaries still matches full paths.
	inner = strings.TrimPrefix(inner, "^")
	inner = strings.TrimSuffix(inner, "$")
	if runtime.GOOS == "windows" {
		return `(?i)(^|[\\/])(?:` + inner + `)$`, nil
	}
	return `(^|/)(?:` + inner + `)$`, nil
}

func cloneMap(src map[string]any) map[string]any {
	out := make(map[string]any, len(src)+4)
	for k, v := range src {
		out[k] = v
	}
	return out
}

func injectOverrideDNSRules(root map[string]any, prependDNS, appendDNS []any) {
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj == nil {
		return
	}
	existing, _ := dnsObj["rules"].([]any)

	if len(prependDNS) > 0 {
		// Insert after leading dns-hosts, global AAAA suppression, and Tailscale preferred_by rules.
		insertAt := 0
		for i, item := range existing {
			m, ok := item.(map[string]any)
			if !ok {
				break
			}
			if m["server"] == "dns-hosts" || m["preferred_by"] != nil {
				insertAt = i + 1
				continue
			}
			if m["action"] == "predefined" && m["domain"] == nil && m["domain_suffix"] == nil && m["domain_keyword"] == nil && m["domain_regex"] == nil && m["rule_set"] == nil {
				insertAt = i + 1
				continue
			}
			break
		}
		merged := make([]any, 0, len(existing)+len(prependDNS))
		merged = append(merged, existing[:insertAt]...)
		merged = append(merged, prependDNS...)
		merged = append(merged, existing[insertAt:]...)
		existing = merged
	}

	if len(appendDNS) > 0 {
		// Insert right before trailing catch-all rules (rules without domain/rule_set/preferred_by matchers).
		insertAt := len(existing)
		for insertAt > 0 {
			m, ok := existing[insertAt-1].(map[string]any)
			if !ok {
				break
			}
			if m["domain"] == nil && m["domain_suffix"] == nil && m["domain_keyword"] == nil && m["domain_regex"] == nil && m["rule_set"] == nil && m["preferred_by"] == nil && m["type"] != "logical" {
				insertAt--
				continue
			}
			break
		}
		merged := make([]any, 0, len(existing)+len(appendDNS))
		merged = append(merged, existing[:insertAt]...)
		merged = append(merged, appendDNS...)
		merged = append(merged, existing[insertAt:]...)
		existing = merged
	}

	dnsObj["rules"] = existing
}

func compileRuleLines(
	lines []string,
	knownTags map[string]bool,
	knownRuleSets map[string]string,
	primaryTag string,
	allowMatchFinal bool,
	allowMissingNodeTargets bool,
	dnsOpts overrideDnsOptions,
	warnings *[]string,
) ([]any, []any, string) {
	var out []any
	var dnsRules []any
	finalOverride := ""
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		// Allow raw sing-box JSON rule object lines too
		if strings.HasPrefix(line, "{") {
			var obj map[string]any
			if err := json.Unmarshal([]byte(line), &obj); err == nil {
				out = append(out, obj)
				continue
			}
		}
		atom, ok := subscription.ParseMihomoRuleLine(line)
		if !ok {
			*warnings = append(*warnings, fmt.Sprintf("ignored unparseable override rule: %q", line))
			continue
		}
		if atom.Kind == "MATCH" {
			if !allowMatchFinal {
				*warnings = append(*warnings, fmt.Sprintf("ignored MATCH in prependRules (would swallow all traffic): %q", line))
				continue
			}
			t := strings.TrimSpace(atom.Outbound)
			switch strings.ToUpper(t) {
			case "REJECT", "BLOCK", "REJECT-DROP":
				if knownTags["block"] {
					finalOverride = "block"
				} else {
					*warnings = append(*warnings, fmt.Sprintf("ignored MATCH reject without block outbound: %q", line))
				}
			default:
				if resolved, ok := resolveOverrideTargetTag(t, knownTags, primaryTag); ok {
					finalOverride = resolved
				} else if allowMissingNodeTargets && strings.HasPrefix(strings.ToLower(t), "node:") {
					finalOverride = "block"
					*warnings = append(*warnings, fmt.Sprintf("override MATCH target %q unavailable; blocked until updated", t))
				} else {
					*warnings = append(*warnings, fmt.Sprintf("override MATCH target %q not found; kept default final", t))
				}
			}
			continue
		}
		ruleObj := map[string]any{}
		var dnsMatcher map[string]any
		switch atom.Kind {
		case "DOMAIN":
			ruleObj["domain"] = []string{atom.Value}
			dnsMatcher = map[string]any{"domain": []string{atom.Value}}
		case "DOMAIN-SUFFIX":
			sfx := strings.TrimPrefix(atom.Value, ".")
			ruleObj["domain_suffix"] = []string{sfx}
			dnsMatcher = map[string]any{"domain_suffix": []string{sfx}}
		case "DOMAIN-KEYWORD":
			ruleObj["domain_keyword"] = []string{atom.Value}
			dnsMatcher = map[string]any{"domain_keyword": []string{atom.Value}}
		case "DOMAIN-REGEX":
			if _, err := regexp.Compile(atom.Value); err != nil {
				*warnings = append(*warnings, fmt.Sprintf("ignored invalid DOMAIN-REGEX override %q: %v", line, err))
				continue
			}
			ruleObj["domain_regex"] = []string{atom.Value}
			dnsMatcher = map[string]any{"domain_regex": []string{atom.Value}}
		case "IP-CIDR", "IP-CIDR6":
			ruleObj["ip_cidr"] = []string{atom.Value}
		case "SRC-IP-CIDR":
			ruleObj["source_ip_cidr"] = []string{atom.Value}
		case "DST-PORT":
			if p, err := strconv.Atoi(atom.Value); err == nil && p > 0 && p <= 65535 {
				ruleObj["port"] = []int{p}
			} else {
				ruleObj["port_range"] = []string{strings.ReplaceAll(atom.Value, "-", ":")}
			}
		case "PROCESS-NAME":
			if runtime.GOOS == "windows" {
				// sing-box process_name matching is case-sensitive on Windows; compile a case-insensitive
				// basename regex so "chrome.exe" and "Chrome.exe" match reliably regardless of NTFS casing.
				ruleObj["process_path_regex"] = []string{`(?i)(^|[\\/])` + regexp.QuoteMeta(atom.Value) + `$`}
			} else {
				ruleObj["process_name"] = []string{atom.Value}
			}
		case "PROCESS-PATH":
			if runtime.GOOS == "windows" {
				ruleObj["process_path_regex"] = []string{`(?i)^` + regexp.QuoteMeta(atom.Value) + `$`}
			} else {
				ruleObj["process_path"] = []string{atom.Value}
			}
		case "PROCESS-PATH-REGEX":
			if _, err := regexp.Compile(atom.Value); err != nil {
				*warnings = append(*warnings, fmt.Sprintf("ignored invalid PROCESS-PATH-REGEX override %q: %v", line, err))
				continue
			}
			ruleObj["process_path_regex"] = []string{atom.Value}
		case "PROCESS-NAME-REGEX":
			rx, err := compileProcessNameRegex(atom.Value)
			if err != nil {
				*warnings = append(*warnings, fmt.Sprintf("ignored invalid PROCESS-NAME-REGEX override %q: %v", line, err))
				continue
			}
			ruleObj["process_path_regex"] = []string{rx}
		case "PACKAGE-NAME":
			ruleObj["package_name"] = []string{atom.Value}
		case "PACKAGE-NAME-REGEX":
			if _, err := regexp.Compile(atom.Value); err != nil {
				*warnings = append(*warnings, fmt.Sprintf("ignored invalid PACKAGE-NAME-REGEX override %q: %v", line, err))
				continue
			}
			ruleObj["package_name_regex"] = []string{atom.Value}
		case "NETWORK":
			ruleObj["network"] = []string{strings.ToLower(atom.Value)}
		case "GEOIP", "GEOSITE":
			tag := subscription.MapBuiltinRuleSetTag(atom.Kind, atom.Value)
			if tag == "" {
				*warnings = append(*warnings, fmt.Sprintf("override rule %q: no bundled .srs for %s", line, atom.Value))
				continue
			}
			canonical, ok := knownRuleSets[strings.ToLower(strings.TrimSpace(tag))]
			if !ok {
				*warnings = append(*warnings, fmt.Sprintf("override rule %q: rule-set %q is not loaded in active config", line, tag))
				continue
			}
			ruleObj["rule_set"] = []string{canonical}
			if atom.Kind == "GEOSITE" && !strings.HasPrefix(strings.ToLower(canonical), "geoip-") {
				dnsMatcher = map[string]any{"rule_set": []string{canonical}}
			}
		case "RULE-SET":
			canonical, ok := knownRuleSets[strings.ToLower(strings.TrimSpace(atom.Value))]
			if !ok {
				*warnings = append(*warnings, fmt.Sprintf("override rule %q: rule-set %q is not loaded in active config", line, atom.Value))
				continue
			}
			ruleObj["rule_set"] = []string{canonical}
			if !strings.HasPrefix(strings.ToLower(canonical), "geoip-") {
				dnsMatcher = map[string]any{"rule_set": []string{canonical}}
			}
		default:
			*warnings = append(*warnings, fmt.Sprintf("ignored unsupported override rule kind: %s", atom.Kind))
			continue
		}

		target := strings.TrimSpace(atom.Outbound)
		switch strings.ToUpper(target) {
		case "REJECT", "BLOCK":
			ruleObj["action"] = "reject"
			ruleObj["no_drop"] = true
			if dnsMatcher != nil {
				dr := cloneMap(dnsMatcher)
				dr["action"] = "predefined"
				dr["rcode"] = "NOERROR"
				dnsRules = append(dnsRules, dr)
			}
		case "REJECT-DROP":
			ruleObj["action"] = "reject"
			ruleObj["method"] = "drop"
			if dnsMatcher != nil {
				dr := cloneMap(dnsMatcher)
				dr["action"] = "predefined"
				dr["rcode"] = "NOERROR"
				dnsRules = append(dnsRules, dr)
			}
		default:
			resolved, ok := resolveOverrideTargetTag(target, knownTags, primaryTag)
			if !ok {
				if allowMissingNodeTargets && strings.HasPrefix(strings.ToLower(target), "node:") {
					ruleObj["action"] = "reject"
					ruleObj["no_drop"] = true
					if dnsMatcher != nil {
						dr := cloneMap(dnsMatcher)
						dr["action"] = "predefined"
						dr["rcode"] = "NOERROR"
						dnsRules = append(dnsRules, dr)
					}
					*warnings = append(*warnings, fmt.Sprintf("override rule target %q unavailable; blocked until updated", target))
					out = append(out, ruleObj)
					continue
				}
				*warnings = append(*warnings, fmt.Sprintf("override rule target %q not found; routed to %s", target, primaryTag))
				resolved = primaryTag
			}
			if resolved == "direct" && dnsMatcher != nil {
				if dnsOpts.hasDirect {
					dr := cloneMap(dnsMatcher)
					dr["server"] = "dns-direct"
					dnsRules = append(dnsRules, dr)
				}
				if dnsOpts.emitDirectResolve {
					resObj := cloneMap(dnsMatcher)
					resObj["action"] = "resolve"
					out = append(out, resObj)
				}
			} else if resolved != "direct" && dnsMatcher != nil {
				if dnsOpts.hasFakeIP && len(dnsOpts.fakeIPQueryTypes) > 0 {
					dr := cloneMap(dnsMatcher)
					dr["query_type"] = dnsOpts.fakeIPQueryTypes
					dr["server"] = "dns-fakeip"
					dnsRules = append(dnsRules, dr)
				}
				if dnsOpts.hasRemote {
					dr := cloneMap(dnsMatcher)
					dr["server"] = "dns-remote"
					dnsRules = append(dnsRules, dr)
				}
			}
			ruleObj["action"] = "route"
			ruleObj["outbound"] = resolved
		}
		out = append(out, ruleObj)
	}
	return out, dnsRules, finalOverride
}

func addHostMap(dst, src map[string][]string, warnings *[]string) {
	for rawHost, vals := range src {
		host := strings.TrimSpace(rawHost)
		if host == "" {
			continue
		}
		var valid []string
		for _, v := range vals {
			if addr, err := netip.ParseAddr(strings.TrimSpace(v)); err == nil {
				valid = append(valid, addr.String())
			} else if strings.TrimSpace(v) != "" {
				*warnings = append(*warnings, fmt.Sprintf("ignored invalid host IP %q for %q", v, host))
			}
		}
		if len(valid) > 0 {
			dst[host] = valid
		}
	}
}

func injectHostsDNS(root map[string]any, hosts map[string][]string) {
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj == nil {
		dnsObj = map[string]any{}
		root["dns"] = dnsObj
	}
	predefined := make(map[string]any, len(hosts))
	domains := make([]string, 0, len(hosts))
	for h, ips := range hosts {
		predefined[h] = ips
		domains = append(domains, h)
	}
	sort.Strings(domains)

	hostsServer := map[string]any{
		"type":       "hosts",
		"tag":        "dns-hosts",
		"predefined": predefined,
	}
	replaceOrPrependDnsServer(dnsObj, "dns-hosts", hostsServer)

	existingRules, _ := dnsObj["rules"].([]any)
	hostRule := map[string]any{
		"domain": domains,
		"server": "dns-hosts",
	}
	dnsObj["rules"] = append([]any{hostRule}, existingRules...)

	// Also resolve static hosts domains via dns-hosts right after leading sniff/hijack-dns
	// rules so direct outbounds (which pin domain_resolver to dns-direct) do not bypass
	// dns-hosts and fail with NXDOMAIN on intranet / custom hosts entries.
	if routeObj, ok := root["route"].(map[string]any); ok {
		rRules, _ := routeObj["rules"].([]any)
		insertAt := 0
		for i, item := range rRules {
			m, ok := item.(map[string]any)
			if !ok {
				break
			}
			action, _ := m["action"].(string)
			if action == "hijack-dns" || action == "sniff" {
				insertAt = i + 1
				continue
			}
			break
		}
		resolveHostsRule := map[string]any{
			"domain": domains,
			"action": "resolve",
			"server": "dns-hosts",
		}
		merged := make([]any, 0, len(rRules)+1)
		merged = append(merged, rRules[:insertAt]...)
		merged = append(merged, resolveHostsRule)
		merged = append(merged, rRules[insertAt:]...)
		routeObj["rules"] = merged
	}
}

func replaceOrPrependDnsServer(dnsObj map[string]any, tag string, srv map[string]any) {
	servers, _ := dnsObj["servers"].([]any)
	for i, item := range servers {
		if m, ok := item.(map[string]any); ok && m["tag"] == tag {
			servers[i] = srv
			dnsObj["servers"] = servers
			return
		}
	}
	dnsObj["servers"] = append([]any{srv}, servers...)
}

func replaceDnsServer(root map[string]any, tag string, srv map[string]any) {
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj == nil {
		return
	}
	replaceOrPrependDnsServer(dnsObj, tag, srv)
}

func hasDnsServerTag(root map[string]any, tag string) bool {
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj == nil {
		return false
	}
	servers, _ := dnsObj["servers"].([]any)
	for _, item := range servers {
		if m, ok := item.(map[string]any); ok && m["tag"] == tag {
			return true
		}
	}
	return false
}

func buildDnsServerObj(tag, raw, detour, domainResolver string) map[string]any {
	s := strings.TrimSpace(raw)
	if s == "" {
		return nil
	}
	if addr, err := netip.ParseAddr(s); err == nil {
		obj := map[string]any{"tag": tag, "type": "udp", "server": addr.String()}
		if detour != "" {
			obj["detour"] = detour
		}
		return obj
	}
	u, err := url.Parse(s)
	if err != nil || u.Hostname() == "" {
		return nil
	}
	scheme := strings.ToLower(u.Scheme)
	obj := map[string]any{
		"tag":    tag,
		"server": u.Hostname(),
	}
	switch scheme {
	case "https":
		obj["type"] = "https"
		if u.Path != "" && u.Path != "/" {
			obj["path"] = u.Path
		}
	case "h3":
		obj["type"] = "h3"
		if u.Path != "" && u.Path != "/" {
			obj["path"] = u.Path
		}
	case "tls":
		obj["type"] = "tls"
	case "quic":
		obj["type"] = "quic"
	case "tcp":
		obj["type"] = "tcp"
	case "udp":
		obj["type"] = "udp"
	default:
		return nil
	}
	if p := u.Port(); p != "" {
		if pn, err := strconv.Atoi(p); err == nil && pn > 0 && pn <= 65535 {
			obj["server_port"] = pn
		}
	}
	if _, err := netip.ParseAddr(u.Hostname()); err != nil && domainResolver != "" {
		obj["domain_resolver"] = domainResolver
	}
	if detour != "" {
		obj["detour"] = detour
	}
	return obj
}

// mergePatchObject implements RFC 7396 JSON Merge Patch.
func mergePatchObject(target, patch map[string]any) map[string]any {
	out := make(map[string]any, len(target)+len(patch))
	for k, v := range target {
		out[k] = v
	}
	for k, pv := range patch {
		if pv == nil {
			delete(out, k)
			continue
		}
		if pm, ok := pv.(map[string]any); ok {
			if tm, ok := out[k].(map[string]any); ok {
				out[k] = mergePatchObject(tm, pm)
				continue
			}
			out[k] = mergePatchObject(map[string]any{}, pm)
			continue
		}
		out[k] = pv
	}
	return out
}
