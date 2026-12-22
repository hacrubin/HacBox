package subscription

import (
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"gopkg.in/yaml.v3"
)

// ExportRequest is scoped by the caller. Never resolve references outside this group.
type ExportRequest struct {
	Profiles      []topology.ProfileInput     `json:"profiles"`
	PolicyGroups  []topology.PolicyGroupInput `json:"policyGroups,omitempty"`
	Rules         []ParsedRule                `json:"rules,omitempty"`
	FinalOutbound string                      `json:"finalOutbound,omitempty"`
	Hosts         map[string][]string         `json:"hosts,omitempty"`
}

type ExportResult struct {
	Content  string `json:"content"`
	Exported int    `json:"exported"`
	Skipped  int    `json:"skipped"`
}

// ExportTextLinks keeps protocol-specific round-trip checks in the URI codec.
func ExportTextLinks[T any](profiles []T, encode func(T) string) ExportResult {
	var b strings.Builder
	var res ExportResult
	for i := range profiles {
		link := strings.TrimSpace(encode(profiles[i]))
		if !utf8.ValidString(link) || strings.ContainsAny(link, "\r\n\x00") || strings.Index(link, "://") < 1 {
			res.Skipped++
			continue
		}
		if res.Exported > 0 {
			b.WriteByte('\n')
		}
		b.WriteString(link)
		res.Exported++
	}
	res.Content = b.String()
	return res
}

var ErrUnsupportedRoutingCondition = errors.New("unsupported routing condition for YAML export")

type clashExport struct {
	Proxies []clashOptions      `yaml:"proxies"`
	Groups  []clashOptions      `yaml:"proxy-groups,omitempty"`
	Rules   []string            `yaml:"rules,omitempty"`
	Hosts   map[string][]string `yaml:"hosts,omitempty"`
	DNS     clashOptions        `yaml:"dns,omitempty"`
}

// Node names and policy tags share a namespace. Rule targets cannot contain commas.
type clashNames map[string]int

func (used clashNames) allocate(name string) string {
	base := strings.Map(func(r rune) rune {
		switch r {
		case ',':
			return '，'
		case '\r', '\n', '\x00':
			return ' '
		}
		return r
	}, strings.TrimSpace(name))
	if strings.HasPrefix(base, "pg:") || strings.HasPrefix(base, "node:") {
		base = "_" + base
	}
	switch strings.ToUpper(base) {
	case "DIRECT", "REJECT", "REJECT-DROP", "PASS", "BLOCK", "GLOBAL", "COMPATIBLE":
		used[base] = max(1, used[base])
	}
	candidate := base
	for used[candidate] != 0 {
		used[base]++
		candidate = fmt.Sprintf("%s (%d)", base, used[base])
	}
	used[candidate] = 1
	return candidate
}

func nodeRef(id int64) string { return "node:" + strconv.FormatInt(id, 10) }

type clashRefs map[string]string

func (refs clashRefs) target(raw string) string {
	ref := strings.TrimSpace(raw)
	switch strings.ToLower(ref) {
	case "direct", "pass":
		return "DIRECT"
	case "block", "reject", "reject-drop":
		return "REJECT"
	}
	if name := refs[ref]; name != "" {
		return name
	}
	if strings.HasPrefix(ref, "pg:") || strings.HasPrefix(ref, "node:") {
		return ""
	}
	return refs["pg:"+ref]
}

// ExportClashYAML resolves canonical IDs only after assigning all names, including
// forward references. A missing upstream skips the dependent proxy as well.
func ExportClashYAML(req ExportRequest) (ExportResult, error) {
	doc := clashExport{Hosts: req.Hosts}
	used := make(clashNames)
	refs := make(clashRefs)
	for _, group := range req.PolicyGroups {
		if strings.TrimSpace(group.Tag) == "" || refs["pg:"+group.Tag] != "" {
			return ExportResult{}, errors.New("invalid policy group tag")
		}
		refs["pg:"+group.Tag] = used.allocate(group.Tag)
	}

	nodes := make([]clashOptions, len(req.Profiles))
	byID := make(map[string]int, len(nodes))
	resolvers := make(map[string][]string)
	for i := range req.Profiles {
		profile := &req.Profiles[i]
		node := exportProxy(profile)
		if node == nil {
			continue
		}
		// Mihomo can express only one DNS policy per hostname.
		host := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(profile.Config.Server)), ".")
		var servers []string
		if profile.Config.ServerDns != "" {
			servers = append([]string{profile.Config.ServerDns}, profile.Config.ServerDnsFallbacks...)
		}
		if previous, ok := resolvers[host]; ok && !slices.Equal(previous, servers) {
			continue
		}
		resolvers[host] = servers
		name := used.allocate(firstNonEmpty(profile.Name, profile.Config.Server))
		node["name"] = name
		nodes[i] = node
		if profile.ID > 0 {
			ref := nodeRef(profile.ID)
			if _, exists := byID[ref]; exists {
				return ExportResult{}, errors.New("duplicate profile ID")
			}
			byID[ref], refs[ref] = i, name
		}
	}
	checked := make([]bool, len(nodes))
	var resolve func(int) bool
	resolve = func(i int) bool {
		if checked[i] {
			return nodes[i] != nil
		}
		checked[i] = true
		node := nodes[i]
		if node == nil {
			return false
		}
		if raw := strings.TrimSpace(req.Profiles[i].Config.DetourRef); raw != "" {
			nodes[i] = nil // Reject cycles, including a self-reference.
			if j, ok := byID[raw]; ok && !resolve(j) {
				return false
			}
			name := refs.target(raw)
			if name == "" || name == "REJECT" {
				return false
			}
			node["dialer-proxy"] = name
			nodes[i] = node
		}
		return true
	}
	dns := make(map[string][]string)
	for i := range nodes {
		p := &req.Profiles[i]
		if !resolve(i) {
			delete(refs, nodeRef(p.ID))
			continue
		}
		doc.Proxies = append(doc.Proxies, nodes[i])
		if p.Config.ServerDns != "" {
			host := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(p.Config.Server)), ".")
			dns[host] = resolvers[host]
		}
	}
	if len(dns) > 0 {
		doc.DNS = clashOptions{"proxy-server-nameserver-policy": dns}
	}
	for _, group := range req.PolicyGroups {
		doc.Groups = append(doc.Groups, exportPolicy(group, req.Profiles, refs, byID))
	}
	if len(doc.Groups) > 0 {
		refs["proxy"] = doc.Groups[0]["name"].(string)
	} else if len(doc.Proxies) > 0 {
		refs["proxy"] = doc.Proxies[0]["name"].(string)
	}
	for _, rule := range req.Rules {
		if rule.Enabled {
			lines, err := exportRule(rule, refs)
			if err != nil {
				return ExportResult{}, err
			}
			doc.Rules = append(doc.Rules, lines...)
		}
	}
	if req.FinalOutbound != "" || len(doc.Groups) > 0 || len(doc.Rules) > 0 {
		target := refs.target(req.FinalOutbound)
		if (req.FinalOutbound == "" || req.FinalOutbound == "proxy") && len(req.PolicyGroups) > 0 {
			target = refs["pg:"+topology.DefaultFinalTag(req.PolicyGroups)]
		} else if req.FinalOutbound == "" {
			target = refs["proxy"]
		}
		doc.Rules = append(doc.Rules, "MATCH,"+firstNonEmpty(target, "REJECT"))
	}
	raw, err := yaml.Marshal(doc)
	if err != nil {
		return ExportResult{}, errors.New("could not encode group YAML")
	}
	return ExportResult{Content: string(raw), Exported: len(doc.Proxies), Skipped: len(nodes) - len(doc.Proxies)}, nil
}

func exportPolicy(pg topology.PolicyGroupInput, profiles []topology.ProfileInput, refs clashRefs, byID map[string]int) clashOptions {
	kind := "select"
	switch strings.ToLower(pg.Type) {
	case "urltest", "url-test":
		kind = "url-test"
	case "fallback":
		kind = "fallback"
	}
	group := clashOptions{"name": refs["pg:"+pg.Tag], "type": kind}
	var members []string
	for _, member := range pg.MemberRefs {
		if name := refs.target(member); name != "" {
			members = append(members, name)
		}
	}
	// A scoped export contains only a single source subscription.
	dynamic := pg.IncludeAllNodes || len(pg.SourceGroupIds) > 0
	if len(pg.SourceGroupIds) > 0 && !slices.Contains(pg.SourceGroupIds, int64(-1)) {
		dynamic = len(profiles) > 0 && slices.Contains(pg.SourceGroupIds, profiles[0].GroupID)
	}
	if dynamic {
		group["include-all-proxies"] = true
		group.put("filter", pg.IncludeRegex)
		group.put("exclude-filter", pg.ExcludeRegex)
	} else if len(members) == 0 {
		members = []string{"REJECT"}
	}
	// Clash selectors start on their first member. A skipped selection must
	// not silently promote DIRECT, including when the first proxy was skipped.
	if kind == "select" {
		selected := pg.Selected
		if selected == "" && len(pg.MemberRefs) > 0 {
			selected = pg.MemberRefs[0]
		}
		if selected != "" {
			name := refs.target(selected)
			if name == "" {
				name = "REJECT"
			} else if i, ok := byID[selected]; ok && dynamic && !slices.Contains(members, name) && matchesExportFilter(pg, profiles[i]) {
				members = append(members, name)
			}
			if !slices.Contains(members, name) && (name == "REJECT" || strings.HasPrefix(selected, "node:")) {
				name = "REJECT"
				members = append(members, name)
			}
			moveMemberFirst(members, name)
		}
	}
	if len(members) > 0 {
		group["proxies"] = uniqueStrings(members)
	}
	group.put("url", pg.URL)
	group.put("interval", pg.IntervalSec)
	if kind == "url-test" {
		group["tolerance"] = pg.ToleranceMs
	}
	group.put("hidden", pg.Hidden)
	return group
}

func moveMemberFirst(members []string, name string) {
	if i := slices.Index(members, name); i > 0 {
		copy(members[1:i+1], members[:i])
		members[0] = name
	}
}

func matchesExportFilter(pg topology.PolicyGroupInput, profile topology.ProfileInput) bool {
	name := profile.Name
	if pg.OriginGroupID > 0 {
		name = firstNonEmpty(profile.Config.SourceName, name)
	}
	if pattern := strings.TrimSpace(pg.IncludeRegex); pattern != "" {
		if match, err := regexp.MatchString(pattern, name); err != nil || !match {
			return false
		}
	}
	if pattern := strings.TrimSpace(pg.ExcludeRegex); pattern != "" {
		if match, err := regexp.MatchString(pattern, name); err != nil || match {
			return false
		}
	}
	return true
}
