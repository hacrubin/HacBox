package subscription

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"gopkg.in/yaml.v3"
)

// ParsedProxy is a single parsed outbound node plus optional upstream proxy name (Clash dialer-proxy / sing-box detour).
type ParsedProxy struct {
	Name            string               `json:"name"`
	Config          topology.ProxyConfig `json:"config"`
	DialerProxyName string               `json:"dialerProxyName,omitempty"`
	ProviderName    string               `json:"providerName,omitempty"`
}

// ProxyProviderSpec represents a Clash/Mihomo `proxy-providers` entry.
type ProxyProviderSpec struct {
	Name          string            `json:"name"`
	Type          string            `json:"type"`
	URL           string            `json:"url,omitempty"`
	IntervalSec   int               `json:"intervalSec,omitempty"`
	Filter        string            `json:"filter,omitempty"`
	ExcludeFilter string            `json:"excludeFilter,omitempty"`
	Headers       map[string]string `json:"headers,omitempty"`
}

// RuleProviderSpec represents a Clash/Mihomo `rule-providers` entry.
type RuleProviderSpec struct {
	Name        string `json:"name"`
	Type        string `json:"type"`
	Behavior    string `json:"behavior,omitempty"`
	Format      string `json:"format,omitempty"`
	URL         string `json:"url,omitempty"`
	IntervalSec int    `json:"intervalSec,omitempty"`
}

// ParsedPolicyGroup represents an imported selector/urltest/fallback group with unresolved member names.
type ParsedPolicyGroup struct {
	Tag             string   `json:"tag"`
	Type            string   `json:"type"` // "selector" | "urltest" | "fallback"
	Members         []string `json:"members,omitempty"`
	UseProviders    []string `json:"useProviders,omitempty"`
	IncludeAllNodes bool     `json:"includeAllNodes,omitempty"`
	IncludeRegex    string   `json:"includeRegex,omitempty"`
	ExcludeRegex    string   `json:"excludeRegex,omitempty"`
	URL             string   `json:"url,omitempty"`
	IntervalSec     int      `json:"intervalSec,omitempty"`
	ToleranceMs     int      `json:"toleranceMs,omitempty"`
	Hidden          bool     `json:"hidden,omitempty"`
}

// ParsedRule represents a compact HacBox-compatible routing rule (contiguous Mihomo lines sharing an outbound merged).
type ParsedRule struct {
	Name           string `json:"name"`
	Enabled        bool   `json:"enabled"`
	Domains        string `json:"domains,omitempty"`
	DomainSuffixes string `json:"domainSuffixes,omitempty"`
	DomainKeywords string `json:"domainKeywords,omitempty"`
	IpCidrs        string `json:"ipCidrs,omitempty"`
	Ports          string `json:"ports,omitempty"`
	Packages       string `json:"packages,omitempty"`
	Network        string `json:"network,omitempty"`
	RuleSets       string `json:"ruleSets,omitempty"`
	Outbound       string `json:"outbound"` // raw target name, resolved to "direct"|"block"|"proxy"|"pg:<tag>"|"node:<id>"
}

// ParsedRuleAtom is a single parsed Mihomo comma-separated rule line (reused by core-shared/override).
type ParsedRuleAtom struct {
	Kind      string // DOMAIN, DOMAIN-SUFFIX, DOMAIN-KEYWORD, DOMAIN-REGEX, IP-CIDR, IP-CIDR6, GEOIP, GEOSITE, DST-PORT, PROCESS-NAME, NETWORK, RULE-SET, MATCH
	Value     string
	Outbound  string
	NoResolve bool
}

// ParsedBundle is the full structured subscription representation shared between Android (libcore) and Desktop (core-daemon).
type ParsedBundle struct {
	Format                string              `json:"format"` // "clash_yaml" | "singbox_json"
	Proxies               []ParsedProxy       `json:"proxies"`
	ProxyProviders        []ProxyProviderSpec `json:"proxyProviders,omitempty"`
	PolicyGroups          []ParsedPolicyGroup `json:"policyGroups,omitempty"`
	RuleProviders         []RuleProviderSpec  `json:"ruleProviders,omitempty"`
	Rules                 []ParsedRule        `json:"rules,omitempty"`
	Hosts                 map[string][]string `json:"hosts,omitempty"`
	FinalOutbound         string              `json:"finalOutbound,omitempty"`
	Warnings              []string            `json:"warnings,omitempty"`
	ProviderFetchFailures []string            `json:"providerFetchFailures,omitempty"`
	dnsCfg                clashDNSConfig
}

// HasFullConfig reports whether the parsed subscription actually carries policy groups, rules, hosts, or providers.
func (b *ParsedBundle) HasFullConfig() bool {
	if b == nil {
		return false
	}
	return len(b.PolicyGroups) > 0 || len(b.Rules) > 0 || len(b.Hosts) > 0 || len(b.ProxyProviders) > 0
}

// ParseFullConfig parses a complete Clash/Mihomo YAML or native sing-box JSON document.
// Returns (nil, err) if the payload is neither valid sing-box JSON nor structured Clash/Mihomo YAML.
func ParseFullConfig(raw string) (*ParsedBundle, error) {
	trimmed := strings.TrimSpace(strings.TrimPrefix(raw, "\uFEFF"))
	if trimmed == "" {
		return nil, fmt.Errorf("empty subscription content")
	}
	if strings.HasPrefix(trimmed, "{") {
		if bundle, ok := parseSingBoxJSON(trimmed); ok {
			return bundle, nil
		}
	}
	if bundle, ok := parseClashYAML(trimmed); ok {
		return bundle, nil
	}
	return nil, fmt.Errorf("content is not a full Clash/Mihomo YAML or sing-box JSON config")
}

// FetchAndMergeProxyProviders fetches remote HTTP proxy-providers best-effort and appends their nodes,
// expanding `use:` lists inside PolicyGroups.
func FetchAndMergeProxyProviders(ctx context.Context, bundle *ParsedBundle, proxyPort int, userAgent string) {
	if bundle == nil || len(bundle.ProxyProviders) == 0 {
		return
	}
	tr := &http.Transport{}
	if proxyPort > 0 {
		if pu, err := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", proxyPort)); err == nil {
			tr.Proxy = http.ProxyURL(pu)
		}
	}
	client := &http.Client{Transport: tr, Timeout: 12 * time.Second}
	directClient := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 12 * time.Second}
	if strings.TrimSpace(userAgent) == "" {
		userAgent = "HacBox/0.2.5 (Prefer ClashMeta Format; clash-verge; mihomo)"
	}

	doFetch := func(c *http.Client, spec ProxyProviderSpec) (*http.Response, error) {
		reqCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, spec.URL, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", userAgent)
		for k, v := range spec.Headers {
			req.Header.Set(k, v)
		}
		return c.Do(req)
	}

	for _, spec := range bundle.ProxyProviders {
		if !strings.EqualFold(spec.Type, "http") || spec.URL == "" {
			continue
		}
		if _, err := url.ParseRequestURI(spec.URL); err != nil {
			bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q invalid URL: %v", spec.Name, err))
			bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
			continue
		}
		resp, err := doFetch(client, spec)
		if err != nil && proxyPort > 0 && ctx.Err() == nil {
			// Fallback to direct once if the running local proxy cannot reach the provider host.
			resp, err = doFetch(directClient, spec)
		}
		if err != nil {
			bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q fetch failed: %v", spec.Name, err))
			bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 8*1024*1024))
		_ = resp.Body.Close()
		if readErr != nil || resp.StatusCode < 200 || resp.StatusCode >= 300 {
			if readErr != nil {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q read error: %v", spec.Name, readErr))
			} else {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q HTTP %d", spec.Name, resp.StatusCode))
			}
			bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
			continue
		}
		MergeProviderProxies(bundle, spec, string(body))
	}
	ExpandProviderGroups(bundle)
}

func mergeClashDNSConfig(parent, child clashDNSConfig) clashDNSConfig {
	out := clashDNSConfig{
		proxyServerDefault: parent.proxyServerDefault,
	}
	if child.proxyServerDefault != "" {
		out.proxyServerDefault = child.proxyServerDefault
	}
	if len(parent.proxyServerPolicy) > 0 || len(child.proxyServerPolicy) > 0 {
		out.proxyServerPolicy = make(map[string]string, len(parent.proxyServerPolicy)+len(child.proxyServerPolicy))
		for k, v := range parent.proxyServerPolicy {
			out.proxyServerPolicy[k] = v
		}
		for k, v := range child.proxyServerPolicy {
			out.proxyServerPolicy[k] = v
		}
	}
	if len(parent.nameserverPolicy) > 0 || len(child.nameserverPolicy) > 0 {
		out.nameserverPolicy = make(map[string]string, len(parent.nameserverPolicy)+len(child.nameserverPolicy))
		for k, v := range parent.nameserverPolicy {
			out.nameserverPolicy[k] = v
		}
		for k, v := range child.nameserverPolicy {
			out.nameserverPolicy[k] = v
		}
	}
	return out
}

// MergeProviderProxies parses a YAML proxy-provider payload and attaches filtered proxies to bundle.
func MergeProviderProxies(bundle *ParsedBundle, spec ProxyProviderSpec, rawContent string) int {
	if bundle == nil {
		return 0
	}
	var doc struct {
		Proxies []map[string]any `yaml:"proxies"`
		DNS     map[string]any   `yaml:"dns"`
	}
	if err := yaml.Unmarshal([]byte(rawContent), &doc); err != nil || len(doc.Proxies) == 0 {
		return 0
	}
	effectiveDNS := bundle.dnsCfg
	if len(doc.DNS) > 0 {
		effectiveDNS = mergeClashDNSConfig(bundle.dnsCfg, extractClashDNSConfig(map[string]any{"dns": doc.DNS}))
	}
	incRe := compileOptionalRegex(spec.Filter)
	excRe := compileOptionalRegex(spec.ExcludeFilter)
	existing := make(map[string]bool, len(bundle.Proxies))
	for _, p := range bundle.Proxies {
		existing[p.Name] = true
	}
	added := 0
	for _, m := range doc.Proxies {
		p, ok := parseClashProxyMap(m, effectiveDNS)
		if !ok {
			continue
		}
		if incRe != nil && !incRe.MatchString(p.Name) {
			continue
		}
		if excRe != nil && excRe.MatchString(p.Name) {
			continue
		}
		base := p.Name
		for idx := 2; existing[p.Name]; idx++ {
			p.Name = fmt.Sprintf("%s (%d)", base, idx)
		}
		existing[p.Name] = true
		p.ProviderName = spec.Name
		bundle.Proxies = append(bundle.Proxies, p)
		added++
	}
	return added
}

// ExpandProviderGroups materializes `use:` provider references inside bundle.PolicyGroups into Members.
func ExpandProviderGroups(bundle *ParsedBundle) {
	if bundle == nil || len(bundle.PolicyGroups) == 0 {
		return
	}
	byProvider := make(map[string][]string)
	for _, p := range bundle.Proxies {
		if p.ProviderName != "" {
			byProvider[p.ProviderName] = append(byProvider[p.ProviderName], p.Name)
		}
	}
	for i := range bundle.PolicyGroups {
		pg := &bundle.PolicyGroups[i]
		if len(pg.UseProviders) == 0 {
			continue
		}
		incRe := compileOptionalRegex(pg.IncludeRegex)
		excRe := compileOptionalRegex(pg.ExcludeRegex)
		seen := make(map[string]bool, len(pg.Members))
		for _, m := range pg.Members {
			seen[m] = true
		}
		for _, provName := range pg.UseProviders {
			for _, nodeName := range byProvider[provName] {
				if seen[nodeName] {
					continue
				}
				if incRe != nil && !incRe.MatchString(nodeName) {
					continue
				}
				if excRe != nil && excRe.MatchString(nodeName) {
					continue
				}
				seen[nodeName] = true
				pg.Members = append(pg.Members, nodeName)
			}
		}
	}
}

// NormalizeTargetRef resolves a raw Clash/sing-box outbound name into canonical HacBox ref format
// ("direct" | "block" | "proxy" | "pg:<tag>" | "node:<id>").
func NormalizeTargetRef(raw string, groupTags map[string]bool, nodeNameToID map[string]int64) string {
	t := strings.TrimSpace(raw)
	if t == "" {
		return "proxy"
	}
	switch strings.ToUpper(t) {
	case "DIRECT":
		return "direct"
	case "REJECT", "REJECT-DROP", "BLOCK":
		return "block"
	case "PASS":
		return "direct"
	}
	if strings.HasPrefix(t, "pg:") || strings.HasPrefix(t, "node:") {
		return t
	}
	if groupTags[t] {
		return "pg:" + t
	}
	if id, ok := nodeNameToID[t]; ok && id > 0 {
		return fmt.Sprintf("node:%d", id)
	}
	return "proxy"
}

// ParseMihomoRuleLine parses a single Clash/Mihomo rule string such as:
//   - "DOMAIN-SUFFIX,openai.com,AI 服务"
//   - "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve"
//   - "MATCH,Proxy"
func ParseMihomoRuleLine(raw string) (ParsedRuleAtom, bool) {
	line := strings.TrimSpace(raw)
	if line == "" || strings.HasPrefix(line, "#") {
		return ParsedRuleAtom{}, false
	}
	parts := strings.Split(line, ",")
	for i := range parts {
		parts[i] = strings.TrimSpace(parts[i])
	}
	if len(parts) < 2 {
		return ParsedRuleAtom{}, false
	}
	kind := strings.ToUpper(parts[0])
	if kind == "MATCH" || kind == "FINAL" {
		return ParsedRuleAtom{
			Kind:     "MATCH",
			Outbound: parts[1],
		}, parts[1] != ""
	}
	if len(parts) < 3 {
		return ParsedRuleAtom{}, false
	}
	noResolve := false
	for _, extra := range parts[3:] {
		if strings.EqualFold(extra, "no-resolve") {
			noResolve = true
		}
	}
	return ParsedRuleAtom{
		Kind:      kind,
		Value:     parts[1],
		Outbound:  parts[2],
		NoResolve: noResolve,
	}, parts[1] != "" && parts[2] != ""
}

// MapBuiltinRuleSetTag converts common Mihomo GEOIP/GEOSITE tokens into HacBox's bundled .srs tags when available.
func MapBuiltinRuleSetTag(kind, val string) string {
	v := strings.ToLower(strings.TrimSpace(val))
	switch strings.ToUpper(kind) {
	case "GEOIP":
		switch v {
		case "cn":
			return "geoip-cn"
		case "private", "lan":
			return "geosite-private"
		}
	case "GEOSITE":
		switch v {
		case "cn", "china":
			return "geosite-cn"
		case "geolocation-!cn", "gfw", "proxy":
			return "geosite-geolocation-!cn"
		case "private", "lan":
			return "geosite-private"
		case "telegram":
			return "geosite-telegram"
		case "category-ads-all", "category-ads", "ads", "reject":
			return "geosite-category-ads-all"
		case "category-ai-!cn", "category-ai-chat-!cn", "openai", "anthropic", "google-gemini":
			return "geosite-category-ai-!cn"
		}
	}
	return ""
}

func parseClashYAML(content string) (*ParsedBundle, bool) {
	var raw map[string]any
	if err := yaml.Unmarshal([]byte(content), &raw); err != nil || len(raw) == 0 {
		return nil, false
	}
	_, hasProxies := raw["proxies"]
	_, hasGroups := raw["proxy-groups"]
	_, hasRules := raw["rules"]
	_, hasProviders := raw["proxy-providers"]
	if !hasProxies && !hasGroups && !hasRules && !hasProviders {
		return nil, false
	}

	bundle := &ParsedBundle{
		Format: "clash_yaml",
		Hosts:  make(map[string][]string),
	}

	dnsCfg := extractClashDNSConfig(raw)
	bundle.dnsCfg = dnsCfg

	// 1. Proxies (preserving exact original names, deduplicating collisions)
	seenNames := make(map[string]bool)
	if list, ok := raw["proxies"].([]any); ok {
		for _, item := range list {
			m, ok := item.(map[string]any)
			if !ok {
				continue
			}
			p, ok := parseClashProxyMap(m, dnsCfg)
			if !ok {
				continue
			}
			base := p.Name
			for idx := 2; seenNames[p.Name]; idx++ {
				p.Name = fmt.Sprintf("%s (%d)", base, idx)
			}
			seenNames[p.Name] = true
			bundle.Proxies = append(bundle.Proxies, p)
		}
	}

	// 2. Proxy providers
	if pm, ok := raw["proxy-providers"].(map[string]any); ok {
		for name, v := range pm {
			m, ok := v.(map[string]any)
			if !ok {
				continue
			}
			spec := ProxyProviderSpec{
				Name:          strings.TrimSpace(name),
				Type:          strings.ToLower(firstNonEmpty(strVal(m["type"]), "http")),
				URL:           strVal(m["url"]),
				IntervalSec:   intVal(m["interval"], 3600),
				Filter:        strVal(m["filter"]),
				ExcludeFilter: strVal(m["exclude-filter"]),
			}
			if hdr, ok := m["header"].(map[string]any); ok {
				spec.Headers = make(map[string]string, len(hdr))
				for hk, hv := range hdr {
					if vs := anyToStringSlice(hv); len(vs) > 0 {
						spec.Headers[hk] = vs[0]
					}
				}
			}
			if spec.Name != "" {
				bundle.ProxyProviders = append(bundle.ProxyProviders, spec)
			}
		}
	}

	// 3. Policy groups
	if gl, ok := raw["proxy-groups"].([]any); ok {
		seenGroup := make(map[string]bool)
		for _, item := range gl {
			m, ok := item.(map[string]any)
			if !ok {
				continue
			}
			tag := strings.TrimSpace(strVal(m["name"]))
			if tag == "" || seenGroup[tag] {
				continue
			}
			seenGroup[tag] = true
			rawType := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
			gType := "selector"
			switch rawType {
			case "select", "selector", "":
				gType = "selector"
			case "url-test", "urltest":
				gType = "urltest"
			case "fallback":
				gType = "fallback"
			case "load-balance":
				gType = "urltest"
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("group %q: load-balance mapped to urltest", tag))
			case "relay":
				gType = "selector"
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("group %q: legacy relay mapped to selector", tag))
			default:
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("group %q: unsupported type %q mapped to selector", tag, rawType))
			}

			includeAll := boolVal(m["include-all"]) || boolVal(m["include-all-proxies"]) || boolVal(m["include-all-providers"])
			pg := ParsedPolicyGroup{
				Tag:             tag,
				Type:            gType,
				Members:         anyToStringSlice(m["proxies"]),
				UseProviders:    anyToStringSlice(m["use"]),
				IncludeAllNodes: includeAll,
				IncludeRegex:    strVal(m["filter"]),
				ExcludeRegex:    strVal(m["exclude-filter"]),
				URL:             strVal(m["url"]),
				IntervalSec:     intVal(m["interval"], 600),
				ToleranceMs:     intVal(m["tolerance"], 50),
				Hidden:          boolVal(m["hidden"]),
			}
			bundle.PolicyGroups = append(bundle.PolicyGroups, pg)
		}
	}

	// 4. Rule providers (metadata preserved)
	if rpm, ok := raw["rule-providers"].(map[string]any); ok {
		for name, v := range rpm {
			m, ok := v.(map[string]any)
			if !ok {
				continue
			}
			bundle.RuleProviders = append(bundle.RuleProviders, RuleProviderSpec{
				Name:        strings.TrimSpace(name),
				Type:        strings.ToLower(firstNonEmpty(strVal(m["type"]), "http")),
				Behavior:    strings.ToLower(strVal(m["behavior"])),
				Format:      strings.ToLower(strVal(m["format"])),
				URL:         strVal(m["url"]),
				IntervalSec: intVal(m["interval"], 86400),
			})
		}
	}

	// 5. Rules (order-preserving contiguous aggregation by target outbound)
	if rl, ok := raw["rules"].([]any); ok {
		var atoms []ParsedRuleAtom
		for _, item := range rl {
			line := strVal(item)
			atom, ok := ParseMihomoRuleLine(line)
			if !ok {
				continue
			}
			if atom.Kind == "MATCH" {
				bundle.FinalOutbound = atom.Outbound
				continue
			}
			atoms = append(atoms, atom)
		}
		bundle.Rules, bundle.Warnings = compactMihomoRuleAtoms(atoms, bundle.Warnings)
	}

	// 6. Static hosts
	if hm, ok := raw["hosts"].(map[string]any); ok {
		for host, val := range hm {
			h := strings.TrimSpace(host)
			if h == "" || strings.HasPrefix(h, "+.") || strings.Contains(h, "*") {
				continue
			}
			var ips []string
			for _, candidate := range anyToStringSlice(val) {
				if addr, err := netip.ParseAddr(strings.TrimSpace(candidate)); err == nil {
					ips = append(ips, addr.String())
				}
			}
			if len(ips) > 0 {
				bundle.Hosts[h] = ips
			}
		}
	}
	if len(bundle.Hosts) == 0 {
		bundle.Hosts = nil
	}
	return bundle, true
}

func compactMihomoRuleAtoms(atoms []ParsedRuleAtom, warnings []string) ([]ParsedRule, []string) {
	type ruleAccum struct {
		outbound       string
		domains        []string
		domainSuffixes []string
		domainKeywords []string
		ipCidrs        []string
		ports          []string
		packages       []string
		ruleSets       []string
		network        string
	}
	var accs []*ruleAccum
	unsupported := make(map[string]int)

	getOrAppend := func(outbound, network string) *ruleAccum {
		if len(accs) > 0 {
			last := accs[len(accs)-1]
			if last.outbound == outbound && last.network == network {
				return last
			}
		}
		a := &ruleAccum{outbound: outbound, network: network}
		accs = append(accs, a)
		return a
	}

	// Rules with disjoint match types (e.g. domains vs ip_cidr) inside one sing-box rule act as AND!
	// Therefore, each ruleAccum must stay single-dimension so OR semantics match Mihomo 1:1.
	type dimKey struct {
		outbound string
		dim      string
		network  string
	}
	var lastKey dimKey
	getForDim := func(outbound, dim, network string) *ruleAccum {
		k := dimKey{outbound: outbound, dim: dim, network: network}
		if len(accs) > 0 && lastKey == k {
			return accs[len(accs)-1]
		}
		lastKey = k
		a := &ruleAccum{outbound: outbound, network: network}
		accs = append(accs, a)
		return a
	}
	_ = getOrAppend

	for _, at := range atoms {
		switch at.Kind {
		case "DOMAIN":
			a := getForDim(at.Outbound, "domain", "")
			a.domains = append(a.domains, at.Value)
		case "DOMAIN-SUFFIX":
			a := getForDim(at.Outbound, "domain", "")
			a.domainSuffixes = append(a.domainSuffixes, strings.TrimPrefix(at.Value, "."))
		case "DOMAIN-KEYWORD":
			a := getForDim(at.Outbound, "domain", "")
			a.domainKeywords = append(a.domainKeywords, at.Value)
		case "IP-CIDR", "IP-CIDR6":
			a := getForDim(at.Outbound, "ip", "")
			a.ipCidrs = append(a.ipCidrs, at.Value)
		case "DST-PORT":
			a := getForDim(at.Outbound, "port", "")
			a.ports = append(a.ports, at.Value)
		case "PROCESS-NAME":
			a := getForDim(at.Outbound, "proc", "")
			a.packages = append(a.packages, at.Value)
		case "NETWORK":
			netVal := strings.ToLower(at.Value)
			if netVal == "tcp" || netVal == "udp" {
				_ = getForDim(at.Outbound, "net", netVal)
			}
		case "GEOIP", "GEOSITE":
			if tag := MapBuiltinRuleSetTag(at.Kind, at.Value); tag != "" {
				a := getForDim(at.Outbound, "rs", "")
				if !containsStr(a.ruleSets, tag) {
					a.ruleSets = append(a.ruleSets, tag)
				}
			} else {
				unsupported[at.Kind+":"+at.Value]++
			}
		case "RULE-SET":
			if tag := MapBuiltinRuleSetTag("GEOSITE", at.Value); tag != "" {
				a := getForDim(at.Outbound, "rs", "")
				if !containsStr(a.ruleSets, tag) {
					a.ruleSets = append(a.ruleSets, tag)
				}
			} else {
				unsupported["RULE-SET:"+at.Value]++
			}
		default:
			unsupported[at.Kind]++
		}
	}

	out := make([]ParsedRule, 0, len(accs))
	counterByTarget := make(map[string]int)
	for _, a := range accs {
		counterByTarget[a.outbound]++
		idx := counterByTarget[a.outbound]
		name := a.outbound
		if len(a.ruleSets) > 0 && len(a.ruleSets) <= 2 {
			name = fmt.Sprintf("%s (%s)", a.outbound, strings.Join(a.ruleSets, ", "))
		} else if idx > 1 {
			name = fmt.Sprintf("%s #%d", a.outbound, idx)
		}
		out = append(out, ParsedRule{
			Name:           name,
			Enabled:        true,
			Domains:        strings.Join(uniqueStrings(a.domains), ","),
			DomainSuffixes: strings.Join(uniqueStrings(a.domainSuffixes), ","),
			DomainKeywords: strings.Join(uniqueStrings(a.domainKeywords), ","),
			IpCidrs:        strings.Join(uniqueStrings(a.ipCidrs), ","),
			Ports:          strings.Join(uniqueStrings(a.ports), ","),
			Packages:       strings.Join(uniqueStrings(a.packages), ","),
			Network:        a.network,
			RuleSets:       strings.Join(uniqueStrings(a.ruleSets), ","),
			Outbound:       a.outbound,
		})
	}
	if len(unsupported) > 0 {
		warnings = append(warnings, fmt.Sprintf("skipped %d unmapped Mihomo rule types/sets without local .srs", len(unsupported)))
	}
	return out, warnings
}

func parseSingBoxJSON(content string) (*ParsedBundle, bool) {
	var root map[string]any
	if err := json.Unmarshal([]byte(content), &root); err != nil {
		return nil, false
	}
	outbounds, hasOb := root["outbounds"].([]any)
	endpoints, hasEp := root["endpoints"].([]any)
	if !hasOb && !hasEp {
		return nil, false
	}
	// Reject V2Ray JSON (which uses "protocol" + "settings" instead of sing-box "type").
	for _, item := range outbounds {
		if m, ok := item.(map[string]any); ok {
			if _, hasProto := m["protocol"]; hasProto {
				if _, hasType := m["type"]; !hasType {
					return nil, false
				}
			}
		}
	}

	bundle := &ParsedBundle{
		Format: "singbox_json",
		Hosts:  make(map[string][]string),
	}

	for _, item := range endpoints {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		epType := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
		switch epType {
		case "wireguard":
			if p, ok := parseSingBoxWireGuardEndpoint(m); ok {
				bundle.Proxies = append(bundle.Proxies, p)
			}
		case "openvpn-client":
			if p, ok := parseSingBoxOpenVPNEndpoint(m); ok {
				bundle.Proxies = append(bundle.Proxies, p)
			}
		}
	}

	for _, item := range outbounds {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		t := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
		tag := strings.TrimSpace(strVal(m["tag"]))
		switch t {
		case "direct", "block", "dns":
			continue
		case "selector", "urltest", "fallback":
			if tag == "" {
				continue
			}
			pg := ParsedPolicyGroup{
				Tag:         tag,
				Type:        t,
				Members:     anyToStringSlice(m["outbounds"]),
				URL:         strVal(m["url"]),
				IntervalSec: parseDurationSeconds(strVal(m["interval"]), 600),
				ToleranceMs: intVal(m["tolerance"], 50),
			}
			bundle.PolicyGroups = append(bundle.PolicyGroups, pg)
		default:
			if p, ok := parseSingBoxOutboundMap(m); ok {
				bundle.Proxies = append(bundle.Proxies, p)
			}
		}
	}

	if route, ok := root["route"].(map[string]any); ok {
		bundle.FinalOutbound = strings.TrimSpace(strVal(route["final"]))
		if rules, ok := route["rules"].([]any); ok {
			for i, item := range rules {
				rm, ok := item.(map[string]any)
				if !ok {
					continue
				}
				action := strings.ToLower(strings.TrimSpace(strVal(rm["action"])))
				if action == "sniff" || action == "hijack-dns" || action == "resolve" {
					continue
				}
				ob := strings.TrimSpace(strVal(rm["outbound"]))
				if action == "reject" {
					ob = "REJECT"
				}
				if ob == "" {
					continue
				}
				pr := ParsedRule{
					Name:           fmt.Sprintf("%s #%d", ob, i+1),
					Enabled:        true,
					Domains:        strings.Join(anyToStringSlice(rm["domain"]), ","),
					DomainSuffixes: strings.Join(anyToStringSlice(rm["domain_suffix"]), ","),
					DomainKeywords: strings.Join(anyToStringSlice(rm["domain_keyword"]), ","),
					IpCidrs:        strings.Join(anyToStringSlice(rm["ip_cidr"]), ","),
					Ports:          strings.Join(anyToStringSlice(rm["port"]), ","),
					Packages:       strings.Join(append(anyToStringSlice(rm["package_name"]), anyToStringSlice(rm["process_name"])...), ","),
					Network:        strings.ToLower(strVal(rm["network"])),
					RuleSets:       strings.Join(anyToStringSlice(rm["rule_set"]), ","),
					Outbound:       ob,
				}
				if pr.Domains == "" && pr.DomainSuffixes == "" && pr.DomainKeywords == "" &&
					pr.IpCidrs == "" && pr.Ports == "" && pr.Packages == "" && pr.RuleSets == "" && pr.Network == "" {
					continue
				}
				bundle.Rules = append(bundle.Rules, pr)
			}
		}
	}

	if dnsObj, ok := root["dns"].(map[string]any); ok {
		if servers, ok := dnsObj["servers"].([]any); ok {
			for _, item := range servers {
				sm, ok := item.(map[string]any)
				if !ok || !strings.EqualFold(strVal(sm["type"]), "hosts") {
					continue
				}
				if pred, ok := sm["predefined"].(map[string]any); ok {
					for host, val := range pred {
						var ips []string
						for _, s := range anyToStringSlice(val) {
							if addr, err := netip.ParseAddr(strings.TrimSpace(s)); err == nil {
								ips = append(ips, addr.String())
							}
						}
						if len(ips) > 0 {
							bundle.Hosts[host] = ips
						}
					}
				}
			}
		}
	}
	if len(bundle.Hosts) == 0 {
		bundle.Hosts = nil
	}
	// Reject routing-only sing-box skeletons with zero proxy nodes/endpoints so UA fallback can fetch real nodes.
	return bundle, len(bundle.Proxies) > 0
}

func parseClashProxyMap(m map[string]any, dnsCfg clashDNSConfig) (ParsedProxy, bool) {
	t := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
	name := strings.TrimSpace(strVal(m["name"]))
	server := strings.TrimSpace(strVal(m["server"]))
	port := intVal(m["port"], 0)
	if port <= 0 {
		port = parseFirstPort(firstNonEmpty(strVal(m["ports"]), strVal(m["port-range"])))
	}
	if name == "" || server == "" || port <= 0 {
		return ParsedProxy{}, false
	}

	cfg := topology.ProxyConfig{
		Server:            server,
		ServerPort:        port,
		Method:            "aes-256-gcm",
		Security:          "auto",
		PacketEncoding:    "xudp",
		Transport:         "tcp",
		CongestionControl: "bbr",
		UdpRelayMode:      "native",
		WgLocalAddresses:  []string{"10.0.0.2/32"},
		WgMtu:             1280,
		AllowInsecure:     boolVal(m["skip-cert-verify"]),
		UtlsFingerprint:   strVal(m["client-fingerprint"]),
		Alpn:              anyToStringSlice(m["alpn"]),
	}
	dialerProxy := strings.TrimSpace(strVal(m["dialer-proxy"]))

	switch t {
	case "vless":
		cfg.Protocol = "VLESS"
		cfg.UUID = strVal(m["uuid"])
		cfg.Flow = normalizeVlessFlow(strVal(m["flow"]))
		cfg.PacketEncoding = firstNonEmpty(strVal(m["packet-encoding"]), "xudp")
		cfg.TlsEnabled = boolVal(m["tls"])
		cfg.Sni = firstNonEmpty(strVal(m["servername"]), strVal(m["sni"]))
		if ro, ok := m["reality-opts"].(map[string]any); ok {
			cfg.RealityEnabled = true
			cfg.TlsEnabled = true
			cfg.RealityPublicKey = strVal(ro["public-key"])
			cfg.RealityShortId = strVal(ro["short-id"])
		}
		applyClashTransport(&cfg, m)
	case "vmess":
		cfg.Protocol = "VMESS"
		cfg.UUID = strVal(m["uuid"])
		cfg.AlterID = intVal(m["alterId"], 0)
		cfg.Security = firstNonEmpty(strVal(m["cipher"]), "auto")
		cfg.TlsEnabled = boolVal(m["tls"])
		cfg.Sni = firstNonEmpty(strVal(m["servername"]), strVal(m["sni"]))
		if ro, ok := m["reality-opts"].(map[string]any); ok {
			cfg.RealityEnabled = true
			cfg.TlsEnabled = true
			cfg.RealityPublicKey = strVal(ro["public-key"])
			cfg.RealityShortId = strVal(ro["short-id"])
		}
		applyClashTransport(&cfg, m)
	case "ss", "shadowsocks":
		cfg.Protocol = "SHADOWSOCKS"
		cfg.Method = normalizeSsCipher(strVal(m["cipher"]))
		cfg.Password = strVal(m["password"])
		plugin := strings.TrimSpace(strVal(m["plugin"]))
		if plugin == "obfs" {
			plugin = "obfs-local"
		}
		cfg.Plugin = plugin
		if po, ok := m["plugin-opts"].(map[string]any); ok {
			var parts []string
			if plugin == "obfs-local" {
				if mode := strVal(po["mode"]); mode != "" {
					parts = append(parts, "obfs="+mode)
				}
				if host := strVal(po["host"]); host != "" {
					parts = append(parts, "obfs-host="+host)
				}
			} else if plugin == "v2ray-plugin" {
				if mode := strVal(po["mode"]); mode != "" {
					parts = append(parts, "mode="+mode)
				}
				if boolVal(po["tls"]) {
					parts = append(parts, "tls")
				}
				if host := strVal(po["host"]); host != "" {
					parts = append(parts, "host="+host)
				}
				if path := strVal(po["path"]); path != "" {
					parts = append(parts, "path="+path)
				}
			}
			cfg.PluginOpts = strings.Join(parts, ";")
		} else if ps := strVal(m["plugin-opts"]); ps != "" {
			cfg.PluginOpts = ps
		}
	case "trojan":
		cfg.Protocol = "TROJAN"
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		if ro, ok := m["reality-opts"].(map[string]any); ok {
			cfg.RealityEnabled = true
			cfg.RealityPublicKey = strVal(ro["public-key"])
			cfg.RealityShortId = strVal(ro["short-id"])
		}
		applyClashTransport(&cfg, m)
	case "hysteria2":
		cfg.Protocol = "HYSTERIA2"
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		cfg.ObfsType = strVal(m["obfs"])
		cfg.ObfsPassword = strVal(m["obfs-password"])
		cfg.UpMbps = parseMbps(strVal(m["up"]))
		cfg.DownMbps = parseMbps(strVal(m["down"]))
		if ps := strVal(m["ports"]); ps != "" {
			cfg.ServerPorts = splitCSV(ps)
		}
		cfg.HopInterval = strVal(m["hop-interval"])
	case "hysteria":
		cfg.Protocol = "HYSTERIA"
		cfg.Password = firstNonEmpty(strVal(m["auth-str"]), strVal(m["auth_str"]), strVal(m["auth"]))
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		cfg.ObfsPassword = strVal(m["obfs"])
		cfg.UpMbps = parseMbps(firstNonEmpty(strVal(m["up"]), strVal(m["up-speed"])))
		cfg.DownMbps = parseMbps(firstNonEmpty(strVal(m["down"]), strVal(m["down-speed"])))
		if cfg.UpMbps <= 0 {
			cfg.UpMbps = 50
		}
		if cfg.DownMbps <= 0 {
			cfg.DownMbps = 100
		}
		if ps := strVal(m["ports"]); ps != "" {
			cfg.ServerPorts = splitCSV(ps)
		}
		cfg.HopInterval = strVal(m["hop-interval"])
	case "tuic":
		cfg.Protocol = "TUIC"
		cfg.UUID = strVal(m["uuid"])
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		cfg.CongestionControl = firstNonEmpty(strVal(m["congestion-controller"]), strVal(m["congestion-control"]), "bbr")
		cfg.UdpRelayMode = firstNonEmpty(strVal(m["udp-relay-mode"]), "native")
		cfg.ZeroRttHandshake = boolVal(m["reduce-rtt"])
	case "anytls":
		cfg.Protocol = "ANYTLS"
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		cfg.IdleSessionCheckInterval = strVal(m["idle-session-check-interval"])
		cfg.IdleSessionTimeout = strVal(m["idle-session-timeout"])
		cfg.MinIdleSession = intVal(m["min-idle-session"], 0)
	case "shadowtls", "shadow-tls":
		cfg.Protocol = "SHADOWTLS"
		ver := intVal(m["version"], 3)
		if ver < 1 || ver > 3 {
			ver = 3
		}
		cfg.ProtocolVersion = ver
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	case "ssh":
		cfg.Protocol = "SSH"
		cfg.Username = firstNonEmpty(strVal(m["username"]), strVal(m["user"]), "root")
		cfg.Password = strVal(m["password"])
		cfg.SshPrivateKey = firstNonEmpty(strVal(m["private-key"]), strVal(m["private_key"]))
		cfg.SshPrivateKeyPassphrase = firstNonEmpty(strVal(m["private-key-passphrase"]), strVal(m["private_key_passphrase"]))
		cfg.SshHostKey = anyToStringSlice(m["host-key"])
		cfg.SshClientVersion = strVal(m["client-version"])
	case "snell":
		cfg.Protocol = "SNELL"
		ver := 4
		if intVal(m["version"], 4) == 6 {
			ver = 6
		}
		cfg.ProtocolVersion = ver
		cfg.Password = strVal(m["psk"])
		cfg.SnellUserKey = strVal(m["userkey"])
		cfg.SnellReuse = boolVal(m["reuse"])
		if obfsOpts, ok := m["obfs-opts"].(map[string]any); ok {
			cfg.ObfsType = strVal(obfsOpts["mode"])
			cfg.TransportHost = strVal(obfsOpts["host"])
		}
		cfg.SnellMode = strVal(m["mode"])
	case "wireguard":
		cfg.Protocol = "WIREGUARD"
		cfg.WgPrivateKey = strVal(m["private-key"])
		cfg.WgPeerPublicKey = strVal(m["public-key"])
		cfg.WgPreSharedKey = strVal(m["pre-shared-key"])
		cfg.WgMtu = intVal(m["mtu"], 1280)
		var addrs []string
		if ip := strVal(m["ip"]); ip != "" {
			if !strings.Contains(ip, "/") {
				ip += "/32"
			}
			addrs = append(addrs, ip)
		}
		if ipv6 := strVal(m["ipv6"]); ipv6 != "" {
			if !strings.Contains(ipv6, "/") {
				ipv6 += "/128"
			}
			addrs = append(addrs, ipv6)
		}
		if len(addrs) > 0 {
			cfg.WgLocalAddresses = addrs
		}
	case "naive":
		cfg.Protocol = "NAIVE"
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
		cfg.NaiveQuic = boolVal(m["quic"])
		cfg.NaiveUot = boolVal(m["udp"]) || boolVal(m["udp-over-tcp"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	case "ssr", "shadowsocksr":
		cfg.Protocol = "SHADOWSOCKSR"
		cfg.Method = firstNonEmpty(strVal(m["cipher"]), strVal(m["method"]), "aes-256-cfb")
		cfg.Password = strVal(m["password"])
		cfg.SsrProtocol = firstNonEmpty(strVal(m["protocol"]), "origin")
		cfg.SsrProtocolParam = strVal(m["protocol-param"])
		cfg.SsrObfs = firstNonEmpty(strVal(m["obfs"]), "plain")
		cfg.SsrObfsParam = strVal(m["obfs-param"])
	case "juicity":
		cfg.Protocol = "JUICITY"
		cfg.UUID = strVal(m["uuid"])
		cfg.Password = strVal(m["password"])
		cfg.CongestionControl = firstNonEmpty(strVal(m["congestion-control"]), "bbr")
		cfg.JuicityPinnedCertSha256 = strVal(m["pinned-certchain-sha256"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	case "mieru":
		cfg.Protocol = "MIERU"
		cfg.MieruPortRange = strVal(m["port-range"])
		cfg.MieruTransport = firstNonEmpty(strings.ToUpper(strVal(m["transport"])), "TCP")
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
		cfg.MieruMultiplexing = strVal(m["multiplexing"])
		cfg.MieruHandshakeMode = strVal(m["handshake-mode"])
		cfg.MieruTrafficPattern = strVal(m["traffic-pattern"])
		cfg.MieruMtu = intVal(m["mtu"], 0)
	case "trusttunnel":
		cfg.Protocol = "TRUSTTUNNEL"
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
		cfg.TrustTunnelQuic = boolVal(m["quic"])
		cfg.TrustTunnelHealthCheck = boolVal(m["health-check"])
		cfg.CongestionControl = firstNonEmpty(strVal(m["quic-congestion-controller"]), strVal(m["congestion-control"]), "bbr")
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	case "masque":
		cfg.Protocol = "MASQUE"
		cfg.MasquePrivateKey = firstNonEmpty(strVal(m["private-key"]), strVal(m["private_key"]))
		cfg.MasquePublicKey = firstNonEmpty(strVal(m["public-key"]), strVal(m["public_key"]))
		cfg.MasqueUri = firstNonEmpty(strVal(m["uri"]), "https://cloudflareaccess.com")
		cfg.MasqueMtu = intVal(m["mtu"], 1280)
		cfg.CongestionControl = firstNonEmpty(strVal(m["congestion-control"]), "bbr")
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		var addrs []string
		if ip := strVal(m["ip"]); ip != "" {
			if !strings.Contains(ip, "/") {
				ip += "/32"
			}
			addrs = append(addrs, ip)
		}
		if ipv6 := strVal(m["ipv6"]); ipv6 != "" {
			if !strings.Contains(ipv6, "/") {
				ipv6 += "/128"
			}
			addrs = append(addrs, ipv6)
		}
		if la := anyToStringSlice(m["local-address"]); len(la) > 0 {
			addrs = append(addrs, la...)
		}
		if len(addrs) > 0 {
			cfg.MasqueLocalAddresses = addrs
		}
	case "socks5", "socks4", "socks4a", "socks":
		cfg.Protocol = "SOCKS5"
		switch t {
		case "socks4":
			cfg.SocksVersion = "4"
		case "socks4a":
			cfg.SocksVersion = "4a"
		default:
			cfg.SocksVersion = firstNonEmpty(strVal(m["version"]), "5")
		}
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
	case "http":
		cfg.Protocol = "HTTP"
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = boolVal(m["tls"])
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	default:
		return ParsedProxy{}, false
	}

	if smux, ok := m["smux"].(map[string]any); ok && boolVal(smux["enabled"]) {
		cfg.MuxEnabled = true
		cfg.MuxProtocol = firstNonEmpty(strVal(smux["protocol"]), "h2mux")
		cfg.MuxMaxConnections = intVal(smux["max-connections"], 0)
		cfg.MuxMinStreams = intVal(smux["min-streams"], 0)
		cfg.MuxMaxStreams = intVal(smux["max-streams"], 0)
		cfg.MuxPadding = boolVal(smux["padding"])
	}
	if echOpts, ok := m["ech-opts"].(map[string]any); ok && (boolVal(echOpts["enable"]) || boolVal(echOpts["enabled"])) {
		cfg.EchEnabled = true
		cfg.EchConfig = strVal(echOpts["config"])
		cfg.EchQueryServerName = strVal(echOpts["query-server-name"])
	}
	if ns := resolveClashProxyServerDNS(cfg.Server, dnsCfg); ns != "" {
		cfg.ServerDns = ns
	}
	return ParsedProxy{
		Name:            name,
		Config:          cfg,
		DialerProxyName: dialerProxy,
	}, true
}

func parseSingBoxWireGuardEndpoint(ep map[string]any) (ParsedProxy, bool) {
	priv := strVal(ep["private_key"])
	peers, _ := ep["peers"].([]any)
	if priv == "" || len(peers) == 0 {
		return ParsedProxy{}, false
	}
	peer, _ := peers[0].(map[string]any)
	if peer == nil {
		return ParsedProxy{}, false
	}
	server := strVal(peer["address"])
	port := intVal(peer["port"], 51820)
	if server == "" {
		return ParsedProxy{}, false
	}
	addrs := anyToStringSlice(ep["address"])
	if len(addrs) == 0 {
		addrs = []string{"10.0.0.2/32"}
	}
	tag := firstNonEmpty(strVal(ep["tag"]), fmt.Sprintf("WG %s:%d", server, port))
	return ParsedProxy{
		Name:            tag,
		DialerProxyName: strings.TrimSpace(strVal(ep["detour"])),
		Config: topology.ProxyConfig{
			Protocol:         "WIREGUARD",
			Server:           server,
			ServerPort:       port,
			WgPrivateKey:     priv,
			WgPeerPublicKey:  strVal(peer["public_key"]),
			WgPreSharedKey:   strVal(peer["pre_shared_key"]),
			WgLocalAddresses: addrs,
			WgMtu:            intVal(ep["mtu"], 1280),
		},
	}, true
}

func parseSingBoxOpenVPNEndpoint(ep map[string]any) (ParsedProxy, bool) {
	server := strings.TrimSpace(strVal(ep["server"]))
	port := intVal(ep["server_port"], 1194)
	if server == "" {
		if servers, ok := ep["servers"].([]any); ok && len(servers) > 0 {
			if first, ok := servers[0].(map[string]any); ok {
				server = strings.TrimSpace(strVal(first["server"]))
				port = intVal(first["server_port"], 1194)
			}
		}
	}
	if server == "" {
		return ParsedProxy{}, false
	}
	tag := firstNonEmpty(strVal(ep["tag"]), fmt.Sprintf("OpenVPN %s:%d", server, port))
	cfg := topology.ProxyConfig{
		Protocol:           "OPENVPN",
		Server:             server,
		ServerPort:         port,
		OvpnMode:           firstNonEmpty(strVal(ep["mode"]), "tls"),
		OvpnNetwork:        firstNonEmpty(strVal(ep["network"]), "udp"),
		Username:           strVal(ep["username"]),
		Password:           strVal(ep["password"]),
		OvpnStaticKey:      strings.Join(anyToStringSlice(ep["static_key"]), "\n"),
		OvpnKeyDirection:   strVal(ep["key_direction"]),
		OvpnCipher:         strVal(ep["cipher"]),
		OvpnDataCiphers:    anyToStringSlice(ep["data_ciphers"]),
		OvpnAuth:           strVal(ep["auth"]),
		OvpnLocalAddresses: anyToStringSlice(ep["address"]),
		OvpnMtu:            intVal(ep["mtu"], 0),
	}
	if tlsMap, ok := ep["tls"].(map[string]any); ok {
		cfg.Sni = strVal(tlsMap["server_name"])
		cfg.OvpnCaCert = strings.Join(anyToStringSlice(tlsMap["certificate"]), "\n")
		cfg.OvpnPeerFingerprints = topology.NormalizeOpenVPNPeerFingerprints(anyToStringSlice(tlsMap["peer_fingerprint"]))
		cfg.OvpnClientCert = strings.Join(anyToStringSlice(tlsMap["client_certificate"]), "\n")
		cfg.OvpnClientKey = strings.Join(anyToStringSlice(tlsMap["client_key"]), "\n")
		if strings.EqualFold(strVal(tlsMap["certificate_profile"]), "insecure") {
			cfg.AllowInsecure = true
		}
		if cw, ok := tlsMap["control_wrap"].(map[string]any); ok {
			cfg.OvpnTlsCryptType = strVal(cw["type"])
			cfg.OvpnTlsCryptKey = strings.Join(anyToStringSlice(cw["key"]), "\n")
			if dir := strVal(cw["direction"]); dir != "" {
				cfg.OvpnKeyDirection = dir
			}
		}
	}
	return ParsedProxy{
		Name:            tag,
		DialerProxyName: strings.TrimSpace(strVal(ep["detour"])),
		Config:          cfg,
	}, true
}

func parseSingBoxOutboundMap(ob map[string]any) (ParsedProxy, bool) {
	t := strings.ToLower(strings.TrimSpace(strVal(ob["type"])))
	server := strings.TrimSpace(strVal(ob["server"]))
	port := intVal(ob["server_port"], 0)
	if port <= 0 && t == "mieru" {
		port = parseFirstPort(strVal(ob["port_range"]))
	}
	if server == "" || port <= 0 {
		if t == "ssh" && server != "" {
			port = 22
		} else if t == "masque" && server != "" {
			port = 2408
		} else {
			return ParsedProxy{}, false
		}
	}
	tag := firstNonEmpty(strVal(ob["tag"]), fmt.Sprintf("%s %s:%d", strings.ToUpper(t), server, port))
	cfg := topology.ProxyConfig{
		Server:            server,
		ServerPort:        port,
		Method:            "aes-256-gcm",
		Security:          "auto",
		PacketEncoding:    "xudp",
		Transport:         "tcp",
		CongestionControl: "bbr",
		UdpRelayMode:      "native",
		WgLocalAddresses:  []string{"10.0.0.2/32"},
		WgMtu:             1280,
	}

	switch t {
	case "vless":
		cfg.Protocol = "VLESS"
		cfg.UUID = strVal(ob["uuid"])
		cfg.Flow = normalizeVlessFlow(strVal(ob["flow"]))
		cfg.PacketEncoding = firstNonEmpty(strVal(ob["packet_encoding"]), "xudp")
	case "vmess":
		cfg.Protocol = "VMESS"
		cfg.UUID = strVal(ob["uuid"])
		cfg.Security = firstNonEmpty(strVal(ob["security"]), "auto")
		cfg.AlterID = intVal(ob["alter_id"], 0)
	case "shadowsocks":
		cfg.Protocol = "SHADOWSOCKS"
		cfg.Method = normalizeSsCipher(strVal(ob["method"]))
		cfg.Password = strVal(ob["password"])
		cfg.Plugin = strVal(ob["plugin"])
		cfg.PluginOpts = strVal(ob["plugin_opts"])
	case "trojan":
		cfg.Protocol = "TROJAN"
		cfg.Password = strVal(ob["password"])
		cfg.TlsEnabled = true
	case "hysteria2":
		cfg.Protocol = "HYSTERIA2"
		cfg.Password = strVal(ob["password"])
		cfg.UpMbps = intVal(ob["up_mbps"], 0)
		cfg.DownMbps = intVal(ob["down_mbps"], 0)
		cfg.ServerPorts = anyToStringSlice(ob["server_ports"])
		cfg.HopInterval = strVal(ob["hop_interval"])
		cfg.TlsEnabled = true
		if obfs, ok := ob["obfs"].(map[string]any); ok {
			cfg.ObfsType = strVal(obfs["type"])
			cfg.ObfsPassword = strVal(obfs["password"])
		}
	case "hysteria":
		cfg.Protocol = "HYSTERIA"
		cfg.Password = firstNonEmpty(strVal(ob["auth_str"]), strVal(ob["auth"]))
		cfg.UpMbps = intVal(ob["up_mbps"], parseMbps(strVal(ob["up"])))
		cfg.DownMbps = intVal(ob["down_mbps"], parseMbps(strVal(ob["down"])))
		if cfg.UpMbps <= 0 {
			cfg.UpMbps = 50
		}
		if cfg.DownMbps <= 0 {
			cfg.DownMbps = 100
		}
		cfg.ObfsPassword = strVal(ob["obfs"])
		cfg.ServerPorts = anyToStringSlice(ob["server_ports"])
		cfg.HopInterval = strVal(ob["hop_interval"])
		cfg.TlsEnabled = true
	case "tuic":
		cfg.Protocol = "TUIC"
		cfg.UUID = strVal(ob["uuid"])
		cfg.Password = strVal(ob["password"])
		cfg.CongestionControl = firstNonEmpty(strVal(ob["congestion_control"]), "bbr")
		cfg.UdpRelayMode = firstNonEmpty(strVal(ob["udp_relay_mode"]), "native")
		cfg.ZeroRttHandshake = boolVal(ob["zero_rtt_handshake"])
		cfg.TlsEnabled = true
	case "anytls":
		cfg.Protocol = "ANYTLS"
		cfg.Password = strVal(ob["password"])
		cfg.IdleSessionCheckInterval = strVal(ob["idle_session_check_interval"])
		cfg.IdleSessionTimeout = strVal(ob["idle_session_timeout"])
		cfg.MinIdleSession = intVal(ob["min_idle_session"], 0)
		cfg.TlsEnabled = true
	case "shadowtls":
		cfg.Protocol = "SHADOWTLS"
		ver := intVal(ob["version"], 3)
		if ver < 1 || ver > 3 {
			ver = 3
		}
		cfg.ProtocolVersion = ver
		cfg.Password = strVal(ob["password"])
		cfg.TlsEnabled = true
	case "ssh":
		cfg.Protocol = "SSH"
		cfg.Username = firstNonEmpty(strVal(ob["user"]), "root")
		cfg.Password = strVal(ob["password"])
		if pks := anyToStringSlice(ob["private_key"]); len(pks) > 0 {
			cfg.SshPrivateKey = strings.Join(pks, "\n")
		}
		cfg.SshPrivateKeyPassphrase = strVal(ob["private_key_passphrase"])
		cfg.SshHostKey = anyToStringSlice(ob["host_key"])
		cfg.SshClientVersion = strVal(ob["client_version"])
	case "snell":
		cfg.Protocol = "SNELL"
		ver := 4
		if intVal(ob["version"], 4) == 6 {
			ver = 6
		}
		cfg.ProtocolVersion = ver
		cfg.Password = strVal(ob["psk"])
		cfg.SnellUserKey = strVal(ob["userkey"])
		cfg.SnellReuse = boolVal(ob["reuse"])
		cfg.ObfsType = strVal(ob["obfs_mode"])
		cfg.TransportHost = strVal(ob["obfs_host"])
		cfg.SnellMode = strVal(ob["mode"])
	case "naive":
		cfg.Protocol = "NAIVE"
		cfg.Username = strVal(ob["username"])
		cfg.Password = strVal(ob["password"])
		cfg.NaiveQuic = boolVal(ob["quic"])
		cfg.NaiveInsecureConcurrency = intVal(ob["insecure_concurrency"], 0)
		if uotMap, ok := ob["udp_over_tcp"].(map[string]any); ok {
			cfg.NaiveUot = boolVal(uotMap["enabled"])
		} else if boolVal(ob["udp_over_tcp"]) {
			cfg.NaiveUot = true
		}
		cfg.TlsEnabled = true
	case "shadowsocksr", "ssr":
		cfg.Protocol = "SHADOWSOCKSR"
		cfg.Method = firstNonEmpty(strVal(ob["method"]), "aes-256-cfb")
		cfg.Password = strVal(ob["password"])
		cfg.SsrProtocol = firstNonEmpty(strVal(ob["protocol"]), "origin")
		cfg.SsrProtocolParam = strVal(ob["protocol_param"])
		cfg.SsrObfs = firstNonEmpty(strVal(ob["obfs"]), "plain")
		cfg.SsrObfsParam = strVal(ob["obfs_param"])
	case "juicity":
		cfg.Protocol = "JUICITY"
		cfg.UUID = strVal(ob["uuid"])
		cfg.Password = strVal(ob["password"])
		cfg.CongestionControl = firstNonEmpty(strVal(ob["congestion_control"]), "bbr")
		cfg.JuicityPinnedCertSha256 = strVal(ob["pinned_certchain_sha256"])
		cfg.TlsEnabled = true
	case "mieru":
		cfg.Protocol = "MIERU"
		cfg.MieruPortRange = strVal(ob["port_range"])
		cfg.MieruTransport = firstNonEmpty(strings.ToUpper(strVal(ob["transport"])), "TCP")
		cfg.Username = strVal(ob["username"])
		cfg.Password = strVal(ob["password"])
		cfg.MieruMultiplexing = strVal(ob["multiplexing"])
		cfg.MieruHandshakeMode = strVal(ob["handshake_mode"])
		cfg.MieruTrafficPattern = strVal(ob["traffic_pattern"])
		cfg.MieruMtu = intVal(ob["mtu"], 0)
		if dMap, ok := ob["dialer"].(map[string]any); ok {
			cfg.MieruDialerProtocol = strings.ToLower(strings.TrimSpace(strVal(dMap["protocol"])))
			cfg.MieruDialerHost = strings.TrimSpace(strVal(dMap["host"]))
			cfg.MieruDialerPort = intVal(dMap["port"], 0)
			cfg.MieruDialerUdpAssociate = boolVal(dMap["socks5_udp_associate"])
			cfg.MieruDialerUsername = strVal(dMap["username"])
			cfg.MieruDialerPassword = strVal(dMap["password"])
		}
	case "trusttunnel":
		cfg.Protocol = "TRUSTTUNNEL"
		cfg.Username = strVal(ob["username"])
		cfg.Password = strVal(ob["password"])
		cfg.TrustTunnelQuic = boolVal(ob["quic"])
		cfg.TrustTunnelHealthCheck = boolVal(ob["health_check"])
		cfg.CongestionControl = firstNonEmpty(strVal(ob["congestion_control"]), "bbr")
		cfg.TlsEnabled = true
	case "masque":
		cfg.Protocol = "MASQUE"
		cfg.MasquePrivateKey = strVal(ob["private_key"])
		cfg.MasquePublicKey = strVal(ob["public_key"])
		cfg.MasqueLocalAddresses = anyToStringSlice(ob["local_address"])
		cfg.MasqueUri = firstNonEmpty(strVal(ob["uri"]), "https://cloudflareaccess.com")
		cfg.MasqueMtu = intVal(ob["mtu"], 1280)
		cfg.CongestionControl = firstNonEmpty(strVal(ob["congestion_control"]), "bbr")
		cfg.TlsEnabled = true
	case "socks":
		cfg.Protocol = "SOCKS5"
		cfg.SocksVersion = firstNonEmpty(strVal(ob["version"]), "5")
		cfg.Username = strVal(ob["username"])
		cfg.Password = strVal(ob["password"])
	case "http":
		cfg.Protocol = "HTTP"
		cfg.Username = strVal(ob["username"])
		cfg.Password = strVal(ob["password"])
	default:
		return ParsedProxy{}, false
	}

	if tlsMap, ok := ob["tls"].(map[string]any); ok && boolVal(tlsMap["enabled"]) {
		cfg.TlsEnabled = true
		cfg.Sni = strVal(tlsMap["server_name"])
		cfg.AllowInsecure = boolVal(tlsMap["insecure"])
		cfg.TlsCertificate = strings.Join(anyToStringSlice(tlsMap["certificate"]), "\n")
		cfg.Alpn = anyToStringSlice(tlsMap["alpn"])
		if utlsMap, ok := tlsMap["utls"].(map[string]any); ok && boolVal(utlsMap["enabled"]) {
			cfg.UtlsFingerprint = strVal(utlsMap["fingerprint"])
		}
		if realMap, ok := tlsMap["reality"].(map[string]any); ok && boolVal(realMap["enabled"]) {
			cfg.RealityEnabled = true
			cfg.RealityPublicKey = strVal(realMap["public_key"])
			cfg.RealityShortId = strVal(realMap["short_id"])
		}
		if echMap, ok := tlsMap["ech"].(map[string]any); ok && boolVal(echMap["enabled"]) {
			cfg.EchEnabled = true
			if cfgs := anyToStringSlice(echMap["config"]); len(cfgs) > 0 {
				cfg.EchConfig = strings.Join(cfgs, "\n")
			}
			cfg.EchQueryServerName = strVal(echMap["query_server_name"])
		}
	}
	if muxMap, ok := ob["multiplex"].(map[string]any); ok && boolVal(muxMap["enabled"]) {
		cfg.MuxEnabled = true
		cfg.MuxProtocol = firstNonEmpty(strVal(muxMap["protocol"]), "h2mux")
		cfg.MuxMaxConnections = intVal(muxMap["max_connections"], 0)
		cfg.MuxMinStreams = intVal(muxMap["min_streams"], 0)
		cfg.MuxMaxStreams = intVal(muxMap["max_streams"], 0)
		cfg.MuxPadding = boolVal(muxMap["padding"])
	}
	if trMap, ok := ob["transport"].(map[string]any); ok {
		cfg.Transport = normalizeTransport(strVal(trMap["type"]))
		cfg.TransportPath = strVal(trMap["path"])
		cfg.GrpcServiceName = strVal(trMap["service_name"])
		cfg.XhttpMode = strVal(trMap["mode"])
		if ex, exists := trMap["extra"]; exists && ex != nil {
			if s, ok := ex.(string); ok {
				cfg.XhttpExtra = strings.TrimSpace(s)
			} else if rawEx, err := json.Marshal(ex); err == nil {
				cfg.XhttpExtra = string(rawEx)
			}
		}
		if h := strVal(trMap["host"]); h != "" {
			cfg.TransportHost = h
		} else if hs := anyToStringSlice(trMap["host"]); len(hs) > 0 {
			cfg.TransportHost = hs[0]
		} else if hdrs, ok := trMap["headers"].(map[string]any); ok {
			cfg.TransportHost = firstNonEmpty(strVal(hdrs["Host"]), strVal(hdrs["host"]))
		}
	}

	return ParsedProxy{
		Name:            tag,
		Config:          cfg,
		DialerProxyName: strings.TrimSpace(strVal(ob["detour"])),
	}, true
}

func applyClashTransport(cfg *topology.ProxyConfig, m map[string]any) {
	rawNet := strings.TrimSpace(strVal(m["network"]))
	netType := normalizeTransport(rawNet)
	if rawNet == "" && (m["xhttp-opts"] != nil || m["splithttp-opts"] != nil) {
		netType = "xhttp"
	}
	cfg.Transport = netType
	switch netType {
	case "ws", "httpupgrade":
		if wo, ok := m["ws-opts"].(map[string]any); ok {
			cfg.TransportPath = strVal(wo["path"])
			if hdrs, ok := wo["headers"].(map[string]any); ok {
				cfg.TransportHost = firstNonEmpty(strVal(hdrs["Host"]), strVal(hdrs["host"]))
			}
			if boolVal(wo["v2ray-http-upgrade"]) {
				cfg.Transport = "httpupgrade"
			}
		}
		if hu, ok := m["httpupgrade-opts"].(map[string]any); ok {
			cfg.Transport = "httpupgrade"
			if p := strVal(hu["path"]); p != "" {
				cfg.TransportPath = p
			}
			if h := strVal(hu["host"]); h != "" {
				cfg.TransportHost = h
			} else if hdrs, ok := hu["headers"].(map[string]any); ok {
				cfg.TransportHost = firstNonEmpty(strVal(hdrs["Host"]), strVal(hdrs["host"]), cfg.TransportHost)
			}
		}
	case "grpc":
		if goOpts, ok := m["grpc-opts"].(map[string]any); ok {
			cfg.GrpcServiceName = strVal(goOpts["grpc-service-name"])
		}
	case "http":
		if ho, ok := m["h2-opts"].(map[string]any); ok {
			cfg.TransportPath = strVal(ho["path"])
			if hosts := anyToStringSlice(ho["host"]); len(hosts) > 0 {
				cfg.TransportHost = hosts[0]
			}
		} else if ho, ok := m["http-opts"].(map[string]any); ok {
			if paths := anyToStringSlice(ho["path"]); len(paths) > 0 {
				cfg.TransportPath = paths[0]
			}
		}
	case "xhttp":
		xo, _ := m["xhttp-opts"].(map[string]any)
		if xo == nil {
			xo, _ = m["splithttp-opts"].(map[string]any)
		}
		if xo != nil {
			cfg.TransportPath = strVal(xo["path"])
			if h := strVal(xo["host"]); h != "" {
				cfg.TransportHost = h
			} else if hdrs, ok := xo["headers"].(map[string]any); ok {
				cfg.TransportHost = firstNonEmpty(strVal(hdrs["Host"]), strVal(hdrs["host"]))
			}
			cfg.XhttpMode = strVal(xo["mode"])
			cfg.XhttpExtra = extractClashXhttpExtra(xo)
		}
	}
}

func extractClashXhttpExtra(xo map[string]any) string {
	extra := map[string]any{}
	if v := strVal(xo["x-padding-bytes"]); v != "" {
		extra["xPaddingBytes"] = v
	}
	if _, ok := xo["no-grpc-header"]; ok && boolVal(xo["no-grpc-header"]) {
		extra["noGRPCHeader"] = true
	}
	if v := strVal(xo["sc-max-each-post-bytes"]); v != "" {
		extra["scMaxEachPostBytes"] = v
	}
	if v := strVal(xo["sc-min-posts-interval-ms"]); v != "" {
		extra["scMinPostsIntervalMs"] = v
	}
	if _, ok := xo["x-padding-obfs-mode"]; ok && boolVal(xo["x-padding-obfs-mode"]) {
		extra["xPaddingObfsMode"] = true
	}
	if v := strVal(xo["x-padding-placement"]); v != "" {
		extra["xPaddingPlacement"] = v
	}
	if v := strVal(xo["x-padding-key"]); v != "" {
		extra["xPaddingKey"] = v
	}
	if v := strVal(xo["x-padding-header"]); v != "" {
		extra["xPaddingHeader"] = v
	}
	if v := strVal(xo["uplink-http-method"]); v != "" {
		extra["uplinkHTTPMethod"] = v
	}
	siblingHdrs := map[string]any{}
	if hdrs, ok := xo["headers"].(map[string]any); ok && len(hdrs) > 0 {
		for k, v := range hdrs {
			if strings.EqualFold(k, "host") {
				continue
			}
			if sv := strVal(v); sv != "" {
				siblingHdrs[k] = sv
			}
		}
		if len(siblingHdrs) > 0 {
			extra["headers"] = siblingHdrs
		}
	}

	if ex, exists := xo["extra"]; exists && ex != nil {
		var explicitMap map[string]any
		var rawFallback string
		switch tv := ex.(type) {
		case string:
			trimmed := strings.TrimSpace(tv)
			if trimmed != "" {
				if err := json.Unmarshal([]byte(trimmed), &explicitMap); err != nil {
					rawFallback = trimmed
				}
			}
		default:
			if rawEx, err := json.Marshal(ex); err == nil {
				_ = json.Unmarshal(rawEx, &explicitMap)
			}
		}
		if explicitMap != nil {
			for k, v := range explicitMap {
				if strings.EqualFold(k, "headers") {
					if exHdrs, ok := v.(map[string]any); ok {
						merged := map[string]any{}
						for hk, hv := range siblingHdrs {
							merged[hk] = hv
						}
						for hk, hv := range exHdrs {
							merged[hk] = hv
						}
						if len(merged) > 0 {
							extra["headers"] = merged
						}
						continue
					}
				}
				extra[k] = v
			}
		} else if rawFallback != "" && len(extra) == 0 {
			return rawFallback
		}
	}

	if len(extra) == 0 {
		return ""
	}
	rawEx, err := json.Marshal(extra)
	if err != nil {
		return ""
	}
	return string(rawEx)
}

type clashDNSConfig struct {
	proxyServerPolicy  map[string]string
	nameserverPolicy   map[string]string
	proxyServerDefault string
}

func cleanClashDNSCandidate(raw string) string {
	s, _, _ := strings.Cut(strings.TrimSpace(raw), "#")
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	lower := strings.ToLower(s)
	if lower == "system" || lower == "fake-ip" ||
		strings.HasPrefix(lower, "dhcp://") ||
		strings.HasPrefix(lower, "rcode://") {
		return ""
	}
	for _, prefix := range []string{"https://", "tls://", "tcp://", "udp://", "quic://", "h3://"} {
		if strings.HasPrefix(lower, prefix) {
			return s
		}
	}
	host := s
	if strings.HasPrefix(host, "[") {
		if idx := strings.Index(host, "]"); idx > 1 {
			host = host[1:idx]
		}
	} else if h, _, ok := strings.Cut(host, ":"); ok && strings.Count(host, ":") == 1 {
		host = h
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return s
	}
	return ""
}

func extractClashDNSPolicyMap(raw map[string]any) map[string]string {
	if len(raw) == 0 {
		return nil
	}
	out := make(map[string]string, len(raw))
	for pattern, val := range raw {
		var chosen string
		for _, cand := range anyToStringSlice(val) {
			if cleaned := cleanClashDNSCandidate(cand); cleaned != "" {
				chosen = cleaned
				break
			}
		}
		if chosen == "" {
			continue
		}
		for _, tok := range strings.Split(pattern, ",") {
			k := strings.ToLower(strings.Trim(strings.TrimSpace(tok), `"'`))
			if k != "" {
				out[k] = chosen
			}
		}
	}
	return out
}

func extractClashDNSConfig(raw map[string]any) clashDNSConfig {
	dnsObj, ok := raw["dns"].(map[string]any)
	if !ok {
		return clashDNSConfig{}
	}
	var cfg clashDNSConfig
	if psp, ok := dnsObj["proxy-server-nameserver-policy"].(map[string]any); ok {
		cfg.proxyServerPolicy = extractClashDNSPolicyMap(psp)
	}
	if nsp, ok := dnsObj["nameserver-policy"].(map[string]any); ok {
		cfg.nameserverPolicy = extractClashDNSPolicyMap(nsp)
	}
	for _, cand := range anyToStringSlice(dnsObj["proxy-server-nameserver"]) {
		if cleaned := cleanClashDNSCandidate(cand); cleaned != "" {
			cfg.proxyServerDefault = cleaned
			break
		}
	}
	return cfg
}

func matchNameserverPolicy(server string, policies map[string]string) string {
	if len(policies) == 0 || server == "" {
		return ""
	}
	s := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(server)), ".")
	if _, err := netip.ParseAddr(strings.Trim(s, "[]")); err == nil {
		return ""
	}
	bestServer := ""
	bestScore := -1
	for k, v := range policies {
		pat := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(k)), ".")
		if pat == "" || strings.HasPrefix(pat, "geosite:") || strings.HasPrefix(pat, "rule-set:") {
			continue
		}
		score := -1
		switch {
		case strings.HasPrefix(pat, "+."):
			suf := pat[2:]
			if s == suf || strings.HasSuffix(s, "."+suf) {
				score = len(suf)
			}
		case strings.HasPrefix(pat, "*."):
			suf := pat[2:]
			if strings.HasSuffix(s, "."+suf) {
				score = len(suf)
			}
		case strings.HasPrefix(pat, "."):
			suf := pat[1:]
			if strings.HasSuffix(s, "."+suf) {
				score = len(suf)
			}
		default:
			if s == pat {
				score = len(pat) + 1000
			}
		}
		if score > bestScore {
			bestScore = score
			bestServer = v
		}
	}
	return bestServer
}

func resolveClashProxyServerDNS(server string, dnsCfg clashDNSConfig) string {
	s := strings.TrimSpace(server)
	if s == "" {
		return ""
	}
	if _, err := netip.ParseAddr(strings.Trim(s, "[]")); err == nil {
		return ""
	}
	if ns := matchNameserverPolicy(s, dnsCfg.proxyServerPolicy); ns != "" {
		return ns
	}
	if ns := matchNameserverPolicy(s, dnsCfg.nameserverPolicy); ns != "" {
		return ns
	}
	return dnsCfg.proxyServerDefault
}

func compileOptionalRegex(expr string) *regexp.Regexp {
	s := strings.TrimSpace(expr)
	if s == "" {
		return nil
	}
	re, err := regexp.Compile(s)
	if err != nil {
		return nil
	}
	return re
}

func parseDurationSeconds(raw string, def int) int {
	s := strings.TrimSpace(raw)
	if s == "" {
		return def
	}
	if d, err := time.ParseDuration(s); err == nil && d > 0 {
		return int(d.Seconds())
	}
	if n, err := strconv.Atoi(s); err == nil && n > 0 {
		return n
	}
	return def
}

func normalizeTransport(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "ws", "websocket":
		return "ws"
	case "grpc":
		return "grpc"
	case "h2", "http":
		return "http"
	case "httpupgrade":
		return "httpupgrade"
	case "xhttp", "splithttp":
		return "xhttp"
	case "quic":
		return "quic"
	default:
		return "tcp"
	}
}

func normalizeSsCipher(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "aes-256-gcm"
	}
	return s
}

func normalizeVlessFlow(raw string) string {
	s := strings.TrimSpace(raw)
	if strings.EqualFold(s, "xtls-rprx-vision-udp443") {
		return "xtls-rprx-vision"
	}
	return s
}

func parseFirstPort(spec string) int {
	for _, tok := range strings.FieldsFunc(spec, func(r rune) bool { return r == ',' || r == ' ' || r == '-' || r == ':' }) {
		if p, err := strconv.Atoi(strings.TrimSpace(tok)); err == nil && p > 0 && p <= 65535 {
			return p
		}
	}
	return 0
}

func parseMbps(raw string) int {
	s := strings.ToLower(strings.TrimSpace(raw))
	if s == "" {
		return 0
	}
	numStr := ""
	for _, r := range s {
		if (r >= '0' && r <= '9') || r == '.' {
			numStr += string(r)
		} else if numStr != "" {
			break
		}
	}
	f, err := strconv.ParseFloat(numStr, 64)
	if err != nil || f <= 0 {
		return 0
	}
	if strings.Contains(s, "gbps") || strings.Contains(s, "g") {
		f *= 1000
	}
	return int(f)
}

func splitCSV(raw string) []string {
	var out []string
	for _, part := range strings.Split(raw, ",") {
		if s := strings.TrimSpace(part); s != "" {
			out = append(out, s)
		}
	}
	return out
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if s := strings.TrimSpace(v); s != "" {
			return s
		}
	}
	return ""
}

func strVal(v any) string {
	switch x := v.(type) {
	case nil:
		return ""
	case string:
		return x
	case int:
		return strconv.Itoa(x)
	case int64:
		return strconv.FormatInt(x, 10)
	case float64:
		if x == float64(int64(x)) {
			return strconv.FormatInt(int64(x), 10)
		}
		return strconv.FormatFloat(x, 'f', -1, 64)
	case bool:
		return strconv.FormatBool(x)
	default:
		return fmt.Sprintf("%v", x)
	}
}

func intVal(v any, def int) int {
	switch x := v.(type) {
	case int:
		return x
	case int64:
		return int(x)
	case float64:
		return int(x)
	case string:
		if n, err := strconv.Atoi(strings.TrimSpace(x)); err == nil {
			return n
		}
	}
	return def
}

func boolVal(v any) bool {
	switch x := v.(type) {
	case bool:
		return x
	case int:
		return x != 0
	case string:
		s := strings.ToLower(strings.TrimSpace(x))
		return s == "true" || s == "1" || s == "yes"
	}
	return false
}

func anyToStringSlice(v any) []string {
	switch x := v.(type) {
	case nil:
		return nil
	case string:
		if s := strings.TrimSpace(x); s != "" {
			return []string{s}
		}
	case []string:
		var out []string
		for _, s := range x {
			if t := strings.TrimSpace(s); t != "" {
				out = append(out, t)
			}
		}
		return out
	case []any:
		var out []string
		for _, item := range x {
			if t := strings.TrimSpace(strVal(item)); t != "" {
				out = append(out, t)
			}
		}
		return out
	}
	return nil
}

func containsStr(list []string, target string) bool {
	for _, s := range list {
		if s == target {
			return true
		}
	}
	return false
}

func uniqueStrings(list []string) []string {
	if len(list) <= 1 {
		return list
	}
	seen := make(map[string]bool, len(list))
	out := make([]string, 0, len(list))
	for _, s := range list {
		if s == "" || seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	return out
}
