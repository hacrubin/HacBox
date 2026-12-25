package subscription

import (
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"runtime"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"gopkg.in/yaml.v3"
)

// ParsedProxy is a single parsed outbound node plus optional upstream proxy name (Clash dialer-proxy / sing-box detour).
type ParsedProxy struct {
	Name             string               `json:"name"`
	Config           topology.ProxyConfig `json:"config"`
	DialerProxyName  string               `json:"dialerProxyName,omitempty"`
	cachedTarget     string
	unresolved       bool
	DialerProxyIndex *int   `json:"dialerProxyIndex,omitempty"`
	ProviderName     string `json:"providerName,omitempty"`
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
	Tag                   string   `json:"tag"`
	Type                  string   `json:"type"` // "selector" | "urltest" | "fallback"
	Members               []string `json:"members,omitempty"`
	ProviderMemberIndices []int    `json:"providerMemberIndices,omitempty"`
	UseProviders          []string `json:"useProviders,omitempty"`
	IncludeAllNodes       bool     `json:"includeAllNodes,omitempty"`
	IncludeRegex          string   `json:"includeRegex,omitempty"`
	ExcludeRegex          string   `json:"excludeRegex,omitempty"`
	MatchedDynamicNodes   []string `json:"matchedDynamicNodes,omitempty"`
	URL                   string   `json:"url,omitempty"`
	IntervalSec           int      `json:"intervalSec,omitempty"`
	ToleranceMs           int      `json:"toleranceMs,omitempty"`
	Hidden                bool     `json:"hidden,omitempty"`
}

// ParsedRule represents a compact HacBox-compatible routing rule (contiguous Mihomo lines sharing an outbound merged).
type ParsedRule struct {
	Name               string `json:"name"`
	Enabled            bool   `json:"enabled"`
	Domains            string `json:"domains,omitempty"`
	DomainSuffixes     string `json:"domainSuffixes,omitempty"`
	DomainKeywords     string `json:"domainKeywords,omitempty"`
	DomainRegexes      string `json:"domainRegexes,omitempty"`
	IpCidrs            string `json:"ipCidrs,omitempty"`
	Ports              string `json:"ports,omitempty"`
	Packages           string `json:"packages,omitempty"`
	ProcessPaths       string `json:"processPaths,omitempty"`
	ProcessPathRegexes string `json:"processPathRegexes,omitempty"`
	Network            string `json:"network,omitempty"`
	RuleSets           string `json:"ruleSets,omitempty"`
	Outbound           string `json:"outbound"` // raw target name, resolved to "direct"|"block"|"proxy"|"pg:<tag>"|"node:<id>"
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
	ValidatedByCore       bool                `json:"validatedByCore,omitempty"`
	DependencyError       string              `json:"dependencyError,omitempty"`
	dnsCfg                ClashDNSConfig
}

// HasFullConfig reports whether the parsed subscription actually carries policy groups, rules, hosts, or providers.
func (b *ParsedBundle) HasFullConfig() bool {
	if b == nil {
		return false
	}
	return len(b.PolicyGroups) > 0 || len(b.Rules) > 0 || len(b.Hosts) > 0 || len(b.ProxyProviders) > 0 || b.FinalOutbound != ""
}

// ErrNotFullConfig lets callers try a node list without hiding validation failures.
var ErrNotFullConfig = errors.New("content is not a full Clash/Mihomo YAML or sing-box JSON config")

// ParseFullConfig parses a complete Clash/Mihomo YAML or native sing-box JSON document.
// Returns (nil, err) if the payload is neither valid sing-box JSON nor structured Clash/Mihomo YAML.
func ParseFullConfig(raw string) (*ParsedBundle, error) {
	trimmed := DecodeEnvelope(raw)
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
	return nil, ErrNotFullConfig
}

// ValidateCompatibility keeps unsupported nodes addressable for dependency
// checks, but rejects a subscription with no usable candidates.
func (b *ParsedBundle) ValidateCompatibility() error {
	var first error
	available := false
	for i, node := range b.Proxies {
		if err := topology.CompatibilityError(node.Config); err != nil {
			if first == nil {
				first = err
			}
			b.Warnings = append(b.Warnings, fmt.Sprintf("node %d: %v", i+1, err))
		} else {
			available = true
		}
	}
	if !available && first != nil {
		return fmt.Errorf("no compatible subscription nodes: %w", first)
	}
	return nil
}

// FetchAndMergeProxyProviders fetches remote HTTP proxy-providers best-effort and appends their nodes,
// expanding `use:` lists inside PolicyGroups.
func FetchAndMergeProxyProviders(ctx context.Context, bundle *ParsedBundle, proxyPort int, userAgent string) {
	if bundle == nil || len(bundle.ProxyProviders) == 0 {
		return
	}
	// Mobile callers have no outer RPC deadline. Share one bounded window
	// across batches so later providers still get an attempt.
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	tr := &http.Transport{}
	if proxyPort > 0 {
		if pu, err := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", proxyPort)); err == nil {
			tr.Proxy = http.ProxyURL(pu)
		}
	}
	client := &http.Client{Transport: tr, Timeout: 12 * time.Second}
	directClient := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 12 * time.Second}
	defer client.CloseIdleConnections()
	defer directClient.CloseIdleConnections()
	if strings.TrimSpace(userAgent) == "" {
		userAgent = "HacBox/0.2.5 (Prefer ClashMeta Format; clash-verge; mihomo)"
	}

	// Keep request execution, full body reading, body close, and per-attempt context cancel
	// in a single scope so chunked/slow responses after flushed headers are never canceled prematurely.
	const maxProviderBodyBytes = 8 * 1024 * 1024
	batches := (len(bundle.ProxyProviders) + 3) / 4
	fetchBody := func(c *http.Client, spec ProxyProviderSpec) (body []byte, statusCode int, isReadErr bool, retryable bool, err error) {
		budget := 10 * time.Second
		if deadline, ok := ctx.Deadline(); ok {
			tries := 1
			if proxyPort > 0 && c == client {
				tries = 2
			}
			budget = min(budget, time.Until(deadline)/time.Duration(max(1, batches*tries)))
		}
		reqCtx, cancel := context.WithTimeout(ctx, budget)
		defer cancel()
		req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, spec.URL, nil)
		if err != nil {
			return nil, 0, false, false, err
		}
		req.Header.Set("User-Agent", userAgent)
		for k, v := range spec.Headers {
			req.Header.Set(k, v)
		}
		resp, err := c.Do(req)
		if err != nil {
			return nil, 0, false, true, err
		}
		defer func() { _ = resp.Body.Close() }()
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			retry := resp.StatusCode == http.StatusForbidden ||
				resp.StatusCode == http.StatusTooManyRequests ||
				resp.StatusCode >= 500
			return nil, resp.StatusCode, false, retry, nil
		}
		if resp.ContentLength > maxProviderBodyBytes {
			return nil, resp.StatusCode, false, false, fmt.Errorf("response exceeds %d-byte safety limit", maxProviderBodyBytes)
		}
		b, readErr := io.ReadAll(io.LimitReader(resp.Body, maxProviderBodyBytes+1))
		if readErr != nil {
			return nil, resp.StatusCode, true, true, readErr
		}
		if int64(len(b)) > maxProviderBodyBytes {
			return nil, resp.StatusCode, false, false, fmt.Errorf("response exceeds %d-byte safety limit", maxProviderBodyBytes)
		}
		return b, resp.StatusCode, false, false, nil
	}

	// Limit buffered provider bodies and merge in declaration order, even when
	// a slow provider takes its full timeout or needs a second transport.
	type result struct {
		body    []byte
		status  int
		readErr bool
		err     error
	}
	fetch := func(spec ProxyProviderSpec) result {
		if _, err := url.ParseRequestURI(spec.URL); err != nil {
			return result{err: errors.New("invalid provider URL")}
		}
		body, status, readErr, retry, err := fetchBody(client, spec)
		if retry && proxyPort > 0 && ctx.Err() == nil {
			body, status, readErr, _, err = fetchBody(directClient, spec)
		}
		return result{body, status, readErr, err}
	}
	for batch := range slices.Chunk(bundle.ProxyProviders, 4) {
		results := make([]result, len(batch))
		var wg sync.WaitGroup
		for i, spec := range batch {
			if strings.EqualFold(spec.Type, "http") && spec.URL != "" {
				wg.Go(func() { results[i] = fetch(spec) })
			}
		}
		wg.Wait()
		batches--
		for i, spec := range batch {
			if !strings.EqualFold(spec.Type, "http") || spec.URL == "" {
				continue
			}
			r := results[i]
			body, statusCode, isReadErr, err := r.body, r.status, r.readErr, r.err
			if err != nil {
				if isReadErr {
					bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q read error: %v", spec.Name, err))
				} else {
					bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q fetch failed: %v", spec.Name, err))
				}
				bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
				continue
			}
			if statusCode < 200 || statusCode >= 300 {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q HTTP %d", spec.Name, statusCode))
				bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
				continue
			}
			added, validBeforeFilter, parseErr := mergeProviderProxiesDetailed(bundle, spec, string(body))
			if parseErr != nil {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q parse failed: %v", spec.Name, parseErr))
				bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
			} else if validBeforeFilter == 0 {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q returned no valid proxy nodes", spec.Name))
				bundle.ProviderFetchFailures = append(bundle.ProviderFetchFailures, spec.Name)
			} else if added == 0 {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("proxy-provider %q had no nodes matching filters", spec.Name))
			}
		}
	}
	ExpandProviderGroups(bundle)
}

func mergeClashDNSConfig(parent, child ClashDNSConfig) ClashDNSConfig {
	out := ClashDNSConfig{
		proxyServerDefault: parent.proxyServerDefault,
	}
	if len(child.proxyServerDefault) > 0 {
		out.proxyServerDefault = child.proxyServerDefault
	}
	if len(parent.proxyServerPolicy) > 0 || len(child.proxyServerPolicy) > 0 {
		out.proxyServerPolicy = make(map[string][]string, len(parent.proxyServerPolicy)+len(child.proxyServerPolicy))
		for k, v := range parent.proxyServerPolicy {
			out.proxyServerPolicy[k] = v
		}
		for k, v := range child.proxyServerPolicy {
			out.proxyServerPolicy[k] = v
		}
	}
	if len(parent.nameserverPolicy) > 0 || len(child.nameserverPolicy) > 0 {
		out.nameserverPolicy = make(map[string][]string, len(parent.nameserverPolicy)+len(child.nameserverPolicy))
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
	added, _, _ := mergeProviderProxiesDetailed(bundle, spec, rawContent)
	return added
}

func mergeProviderProxiesDetailed(bundle *ParsedBundle, spec ProxyProviderSpec, rawContent string) (added int, validBeforeFilter int, parseErr error) {
	if bundle == nil {
		return 0, 0, nil
	}
	var incRe, excRe *topology.FilterRegex
	if rawInc := strings.TrimSpace(spec.Filter); rawInc != "" {
		var err error
		incRe, err = topology.CompileFilterRegex(rawInc)
		if err != nil {
			return 0, 0, fmt.Errorf("invalid filter regex in proxy-provider %q: %w", spec.Name, err)
		}
	}
	if rawExc := strings.TrimSpace(spec.ExcludeFilter); rawExc != "" {
		var err error
		excRe, err = topology.CompileFilterRegex(rawExc)
		if err != nil {
			return 0, 0, fmt.Errorf("invalid exclude-filter regex in proxy-provider %q: %w", spec.Name, err)
		}
	}
	rawContent = DecodeEnvelope(rawContent)
	var entries []ParsedProxy
	var first string
	for line := range strings.SplitSeq(rawContent, "\n") {
		line = strings.TrimSpace(line)
		if line != "" && !strings.HasPrefix(line, "#") {
			first = line
			break
		}
	}
	if scheme, _, ok := strings.Cut(first, "://"); ok && !strings.ContainsAny(scheme, " :\t[{") {
		for _, line := range strings.Split(rawContent, "\n") {
			if node, ok := ParseProviderLink(line); ok {
				node.Config.ServerDns, node.Config.ServerDnsFallbacks = bundle.dnsCfg.Resolvers(node.Config.Server)
				entries = append(entries, *node)
			}
		}
		if len(entries) == 0 {
			return 0, 0, fmt.Errorf("no supported provider links")
		}
	} else {
		var root any
		if err := yaml.Unmarshal([]byte(rawContent), &root); err != nil {
			return 0, 0, fmt.Errorf("invalid YAML: %w", err)
		}
		if _, isMap := root.(map[string]any); !isMap {
			return 0, 0, fmt.Errorf("expected YAML mapping")
		}
		var doc struct {
			Proxies []map[string]any `yaml:"proxies"`
			DNS     map[string]any   `yaml:"dns"`
		}
		if err := DecodeClash(rawContent, &doc); err != nil {
			return 0, 0, fmt.Errorf("invalid provider schema: %w", err)
		}
		if len(doc.Proxies) == 0 {
			return 0, 0, nil
		}
		effectiveDNS := bundle.dnsCfg
		if len(doc.DNS) > 0 {
			effectiveDNS = mergeClashDNSConfig(bundle.dnsCfg, extractClashDNSConfig(map[string]any{"dns": doc.DNS}))
		}
		for _, m := range doc.Proxies {
			if node, ok := ParseClashProxy(m, effectiveDNS); ok {
				entries = append(entries, node)
			}
		}
	}
	existing := make(map[string]bool, len(bundle.Proxies))
	for _, p := range bundle.Proxies {
		existing[p.Name] = true
	}
	for _, p := range entries {
		validBeforeFilter++
		if incRe != nil && !incRe.MatchString(p.Name) {
			continue
		}
		if excRe != nil && excRe.MatchString(p.Name) {
			continue
		}
		base := p.Name
		p.Config.SourceProvider = spec.Name
		p.Config.SourceName = base
		for idx := 2; existing[p.Name]; idx++ {
			p.Name = fmt.Sprintf("%s (%d)", base, idx)
		}
		existing[p.Name] = true
		p.ProviderName = spec.Name
		bundle.Proxies = append(bundle.Proxies, p)
		added++
	}
	return added, validBeforeFilter, nil
}

func filterMatchName(p ParsedProxy) string {
	if raw := strings.TrimSpace(p.Config.SourceName); raw != "" {
		return raw
	}
	return p.Name
}

// ResolveNodeDetours binds a node-only import to this document, never to
// an unrelated profile ID or policy group already present in the store.
func ResolveNodeDetours(bundle *ParsedBundle) error {
	if bundle == nil {
		return nil
	}
	if err := ResolveBundleDetours(bundle); err != nil {
		return errors.New("ambiguous upstream proxy in file")
	}
	// Each proxy has at most one upstream. Revisiting the current walk
	// means a cycle, while a previous walk is already known to terminate.
	visited := make([]int, len(bundle.Proxies))
	for start := range bundle.Proxies {
		for i := start; ; {
			if visited[i] == start+1 {
				return errors.New("upstream proxy cycle in file")
			}
			if visited[i] != 0 {
				break
			}
			visited[i] = start + 1
			p := &bundle.Proxies[i]
			if p.DialerProxyIndex == nil {
				if target := strings.TrimSpace(p.DialerProxyName); target != "" && !isBuiltinDetourTarget(target) {
					return errors.New("node-only import requires all upstream proxies in the file")
				}
				break
			}
			i = *p.DialerProxyIndex
		}
	}
	return nil
}

// ResolveBundleDetours resolves per-proxy dialer-proxy / detour references to concrete
// bundle.Proxies indices when referencing a node, preferring a unique match within the proxy's
// own source (same provider or inline) so name collisions from unrelated sources never hijack chains.
func ResolveBundleDetours(bundle *ParsedBundle) error {
	return resolveBundleDetours(bundle, nil)
}

// A full import can quarantine ambiguous nodes. Explicit file edits remain strict.
func resolveBundleDetours(bundle *ParsedBundle, invalid map[int]bool) error {
	if bundle == nil || len(bundle.Proxies) == 0 {
		return nil
	}
	groupByTag := make(map[string]bool, len(bundle.PolicyGroups))
	for _, pg := range bundle.PolicyGroups {
		groupByTag[pg.Tag] = true
	}
	sameSourceByRaw := make(map[string][]int, len(bundle.Proxies))
	allByRaw := make(map[string][]int, len(bundle.Proxies))
	byDisplayName := make(map[string]int, len(bundle.Proxies))
	for i, p := range bundle.Proxies {
		prov := strings.TrimSpace(p.ProviderName)
		if prov == "" {
			prov = strings.TrimSpace(p.Config.SourceProvider)
		}
		raw := filterMatchName(p)
		if raw != "" {
			key := prov + "\x00" + raw
			sameSourceByRaw[key] = append(sameSourceByRaw[key], i)
			allByRaw[raw] = append(allByRaw[raw], i)
		}
		if _, exists := byDisplayName[p.Name]; !exists {
			byDisplayName[p.Name] = i
		}
	}
	for i := range bundle.Proxies {
		p := &bundle.Proxies[i]
		p.DialerProxyIndex = nil
		if p.unresolved {
			if invalid == nil {
				return fmt.Errorf("unresolved cached detour for %q", p.Name)
			}
			invalid[i] = true
			continue
		}
		if p.cachedTarget != "" {
			if idx, ok := byDisplayName[p.cachedTarget]; ok {
				p.DialerProxyIndex = &idx
				continue
			}
			if invalid == nil {
				return fmt.Errorf("unresolved cached detour for %q", p.Name)
			}
			invalid[i] = true
			continue
		}
		target := strings.TrimSpace(p.DialerProxyName)
		if target == "" || isBuiltinDetourTarget(target) ||
			strings.EqualFold(target, "REJECT") || strings.EqualFold(target, "REJECT-DROP") || strings.EqualFold(target, "BLOCK") {
			continue
		}
		// Policy groups explicitly declared in the subscription take precedence over
		// same-named proxy nodes for both inline and provider proxies (matching
		// NormalizeTargetRef and Clash/Mihomo top-level proxy-group semantics).
		if groupByTag[target] {
			continue
		}
		prov := strings.TrimSpace(p.ProviderName)
		if prov == "" {
			prov = strings.TrimSpace(p.Config.SourceProvider)
		}
		if prov != "" {
			var same []int
			hasSelfSame := false
			for _, idx := range sameSourceByRaw[prov+"\x00"+target] {
				if idx == i {
					hasSelfSame = true
				} else {
					same = append(same, idx)
				}
			}
			if len(same) == 1 {
				idx := same[0]
				p.DialerProxyIndex = &idx
				continue
			}
			if len(same) > 1 {
				if invalid == nil {
					return fmt.Errorf("ambiguous detour dependency: proxy %q in provider %q matches multiple nodes named %q", p.Name, prov, target)
				}
				invalid[i] = true
				continue
			}
			if hasSelfSame {
				idx := i
				p.DialerProxyIndex = &idx
				continue
			}
			// Fallback to unique inline node, then unique cross-provider node; reject ambiguity.
			var inlineHits []int
			for _, idx := range sameSourceByRaw["\x00"+target] {
				if idx != i {
					inlineHits = append(inlineHits, idx)
				}
			}
			if len(inlineHits) == 1 {
				idx := inlineHits[0]
				p.DialerProxyIndex = &idx
				continue
			}
			if len(inlineHits) > 1 {
				if invalid == nil {
					return fmt.Errorf("ambiguous detour dependency: proxy %q in provider %q matches multiple inline nodes named %q", p.Name, prov, target)
				}
				invalid[i] = true
				continue
			}
			var crossRaw []int
			for _, idx := range allByRaw[target] {
				if idx != i {
					crossRaw = append(crossRaw, idx)
				}
			}
			if len(crossRaw) == 1 {
				idx := crossRaw[0]
				p.DialerProxyIndex = &idx
				continue
			}
			if len(crossRaw) > 1 {
				if invalid == nil {
					return fmt.Errorf("ambiguous detour dependency: proxy %q in provider %q matches multiple nodes named %q", p.Name, prov, target)
				}
				invalid[i] = true
				continue
			}
			if len(allByRaw[target]) == 0 {
				if idx, ok := byDisplayName[target]; ok && idx != i {
					p.DialerProxyIndex = &idx
				}
			}
			continue
		}
		// Inline proxy: prefer unique same-source inline node, then unique provider node.
		var sameInline []int
		hasSelfInline := false
		for _, idx := range sameSourceByRaw["\x00"+target] {
			if idx == i {
				hasSelfInline = true
			} else {
				sameInline = append(sameInline, idx)
			}
		}
		if len(sameInline) == 1 {
			idx := sameInline[0]
			p.DialerProxyIndex = &idx
			continue
		}
		if len(sameInline) > 1 {
			if invalid == nil {
				return fmt.Errorf("ambiguous detour dependency: inline proxy %q matches multiple inline nodes named %q", p.Name, target)
			}
			invalid[i] = true
			continue
		}
		if hasSelfInline {
			idx := i
			p.DialerProxyIndex = &idx
			continue
		}
		var crossRaw []int
		for _, idx := range allByRaw[target] {
			if idx != i {
				crossRaw = append(crossRaw, idx)
			}
		}
		if len(crossRaw) == 1 {
			idx := crossRaw[0]
			p.DialerProxyIndex = &idx
			continue
		}
		if len(crossRaw) > 1 {
			if invalid == nil {
				return fmt.Errorf("ambiguous detour dependency: inline proxy %q matches multiple provider nodes named %q", p.Name, target)
			}
			invalid[i] = true
			continue
		}
		if len(allByRaw[target]) == 0 {
			if idx, ok := byDisplayName[target]; ok && idx != i {
				p.DialerProxyIndex = &idx
			}
		}
	}
	return nil
}

// ExpandProviderGroups materializes `use:` provider references inside bundle.PolicyGroups,
// matching group filters against each node's original SourceName (immune to "(2)" dedup suffixes)
// and recording concrete bundle.Proxies indices in ProviderMemberIndices so provider nodes named
// like built-in keywords ("Direct", "pass") or other policy groups never lose concrete identity.
func ExpandProviderGroups(bundle *ParsedBundle) {
	if bundle == nil || len(bundle.PolicyGroups) == 0 {
		return
	}
	byProvider := make(map[string][]int)
	for idx, p := range bundle.Proxies {
		if p.ProviderName != "" {
			byProvider[p.ProviderName] = append(byProvider[p.ProviderName], idx)
		}
	}
	for i := range bundle.PolicyGroups {
		pg := &bundle.PolicyGroups[i]
		if len(pg.UseProviders) == 0 {
			continue
		}
		var incRe, excRe *topology.FilterRegex
		if rawInc := strings.TrimSpace(pg.IncludeRegex); rawInc != "" {
			var err error
			incRe, err = topology.CompileFilterRegex(rawInc)
			if err != nil {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("policy group %q has invalid include regex: %v", pg.Tag, err))
				continue
			}
		}
		if rawExc := strings.TrimSpace(pg.ExcludeRegex); rawExc != "" {
			var err error
			excRe, err = topology.CompileFilterRegex(rawExc)
			if err != nil {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("policy group %q has invalid exclude regex: %v", pg.Tag, err))
				continue
			}
		}
		// Reset any previously expanded provider suffix if ExpandProviderGroups is re-invoked.
		if len(pg.ProviderMemberIndices) > 0 && len(pg.Members) >= len(pg.ProviderMemberIndices) {
			pg.Members = pg.Members[:len(pg.Members)-len(pg.ProviderMemberIndices)]
			pg.ProviderMemberIndices = nil
		}
		seenIdx := make(map[int]bool)
		for _, provName := range pg.UseProviders {
			for _, proxyIdx := range byProvider[provName] {
				if seenIdx[proxyIdx] {
					continue
				}
				proxy := bundle.Proxies[proxyIdx]
				matchName := filterMatchName(proxy)
				if incRe != nil && !incRe.MatchString(matchName) {
					continue
				}
				if excRe != nil && excRe.MatchString(matchName) {
					continue
				}
				seenIdx[proxyIdx] = true
				pg.Members = append(pg.Members, proxy.Name)
				pg.ProviderMemberIndices = append(pg.ProviderMemberIndices, proxyIdx)
			}
		}
		if !pg.IncludeAllNodes && len(pg.Members) == 0 {
			bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("policy group %q using proxy-provider(s) [%s] matched no nodes", pg.Tag, strings.Join(pg.UseProviders, ", ")))
		}
	}
	_ = ResolveBundleDetours(bundle)
}

// EmptyScopedProviderGroups returns tags of policy groups that explicitly restrict their source to
// proxy-providers (`use: [...]`, without `include-all`) yet ended up with zero resolved members.
func EmptyScopedProviderGroups(bundle *ParsedBundle) []string {
	if bundle == nil || len(bundle.PolicyGroups) == 0 {
		return nil
	}
	var out []string
	for _, pg := range bundle.PolicyGroups {
		if len(pg.UseProviders) > 0 && !pg.IncludeAllNodes && len(pg.Members) == 0 {
			out = append(out, pg.Tag)
		}
	}
	return out
}

// ValidateBundleFilters strictly compiles every non-empty proxy-provider and policy-group RE2 filter
// without leaking provider URLs or response bodies in error messages.
func ValidateBundleFilters(bundle *ParsedBundle) error {
	if bundle == nil {
		return nil
	}
	for _, prov := range bundle.ProxyProviders {
		if rawInc := strings.TrimSpace(prov.Filter); rawInc != "" {
			if _, err := topology.CompileFilterRegex(rawInc); err != nil {
				return fmt.Errorf("invalid filter regex in proxy-provider %q: %w", prov.Name, err)
			}
		}
		if rawExc := strings.TrimSpace(prov.ExcludeFilter); rawExc != "" {
			if _, err := topology.CompileFilterRegex(rawExc); err != nil {
				return fmt.Errorf("invalid exclude-filter regex in proxy-provider %q: %w", prov.Name, err)
			}
		}
	}
	for _, pg := range bundle.PolicyGroups {
		if rawInc := strings.TrimSpace(pg.IncludeRegex); rawInc != "" {
			if _, err := topology.CompileFilterRegex(rawInc); err != nil {
				return fmt.Errorf("invalid include regex in policy group %q: %w", pg.Tag, err)
			}
		}
		if rawExc := strings.TrimSpace(pg.ExcludeRegex); rawExc != "" {
			if _, err := topology.CompileFilterRegex(rawExc); err != nil {
				return fmt.Errorf("invalid exclude regex in policy group %q: %w", pg.Tag, err)
			}
		}
	}
	return nil
}

// PopulateDynamicGroupMatches precomputes Go RE2 filter matches for every dynamic policy group
// so non-Go consumers (e.g. Android Kotlin repository) never re-evaluate RE2 patterns with JVM Regex.
func PopulateDynamicGroupMatches(bundle *ParsedBundle) {
	if bundle == nil || len(bundle.PolicyGroups) == 0 {
		return
	}
	for i := range bundle.PolicyGroups {
		pg := &bundle.PolicyGroups[i]
		if !pg.IncludeAllNodes {
			pg.MatchedDynamicNodes = nil
			continue
		}
		var incRe, excRe *topology.FilterRegex
		if rawInc := strings.TrimSpace(pg.IncludeRegex); rawInc != "" {
			var err error
			incRe, err = topology.CompileFilterRegex(rawInc)
			if err != nil {
				pg.MatchedDynamicNodes = nil
				continue
			}
		}
		if rawExc := strings.TrimSpace(pg.ExcludeRegex); rawExc != "" {
			var err error
			excRe, err = topology.CompileFilterRegex(rawExc)
			if err != nil {
				pg.MatchedDynamicNodes = nil
				continue
			}
		}
		matched := make([]string, 0, len(bundle.Proxies))
		for _, p := range bundle.Proxies {
			matchName := filterMatchName(p)
			if incRe != nil && !incRe.MatchString(matchName) {
				continue
			}
			if excRe != nil && excRe.MatchString(matchName) {
				continue
			}
			matched = append(matched, p.Name)
		}
		pg.MatchedDynamicNodes = matched
	}
}

// isBuiltinDetourTarget reports whether raw is a built-in direct dialer target
// that needs no proxy node or policy group resolution.
func isBuiltinDetourTarget(raw string) bool {
	switch strings.ToUpper(strings.TrimSpace(raw)) {
	case "DIRECT", "PASS":
		return true
	default:
		return false
	}
}

// PruneBrokenDetourNodes isolates and removes individual proxies whose dialer-proxy / detour
// target is missing, cyclic, or depends transitively on another broken proxy — WITHOUT ever
// stripping dialer-proxy from a node (so relay requirements are never silently bypassed).
// When pruning would leave zero surviving proxies, the bundle is left untouched so downstream
// dependency validation returns the exact descriptive error.
func PruneBrokenDetourNodes(bundle *ParsedBundle) []string {
	if bundle == nil || len(bundle.Proxies) == 0 {
		return nil
	}
	invalid := make(map[int]bool)
	_ = resolveBundleDetours(bundle, invalid)
	cyclic, groups := explicitCycles(bundle)
	for i := range cyclic {
		invalid[i] = true
	}
	for i := range bundle.PolicyGroups {
		tags := groups[i]
		if len(tags) == 0 {
			continue
		}
		pg := &bundle.PolicyGroups[i]
		// Remove only edges inside the cycle. Independent explicit members
		// and expanded provider members remain selectable.
		explicit := max(0, len(pg.Members)-len(pg.ProviderMemberIndices))
		kept := make([]string, 0, len(pg.Members))
		for _, member := range pg.Members[:explicit] {
			name := strings.TrimSpace(member)
			if tags[name] || tags[strings.TrimPrefix(name, "pg:")] {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped circular member %q in group %q", member, pg.Tag))
				continue
			}
			kept = append(kept, member)
		}
		if len(kept) != explicit {
			pg.retainMembers(append(kept, pg.Members[explicit:]...))
		}
	}
	hasAnyDetour := len(invalid) > 0
	for _, p := range bundle.Proxies {
		if target := strings.TrimSpace(p.DialerProxyName); target != "" && !isBuiltinDetourTarget(target) {
			hasAnyDetour = true
			break
		}
	}
	if !hasAnyDetour {
		return nil
	}

	groupByTag := make(map[string]ParsedPolicyGroup, len(bundle.PolicyGroups))
	compiledInclude := make(map[string]*topology.FilterRegex, len(bundle.PolicyGroups))
	compiledExclude := make(map[string]*topology.FilterRegex, len(bundle.PolicyGroups))
	for _, pg := range bundle.PolicyGroups {
		if _, exists := groupByTag[pg.Tag]; !exists {
			groupByTag[pg.Tag] = pg
		}
		if rawInc := strings.TrimSpace(pg.IncludeRegex); rawInc != "" {
			if re, err := topology.CompileFilterRegex(rawInc); err == nil {
				compiledInclude[pg.Tag] = re
			}
		}
		if rawExc := strings.TrimSpace(pg.ExcludeRegex); rawExc != "" {
			if re, err := topology.CompileFilterRegex(rawExc); err == nil {
				compiledExclude[pg.Tag] = re
			}
		}
	}

	alive := make([]bool, len(bundle.Proxies))
	for i := range alive {
		alive[i] = !invalid[i]
	}

	for {
		aliveByName := make(map[string]int, len(bundle.Proxies))
		for i, p := range bundle.Proxies {
			if alive[i] {
				if _, exists := aliveByName[p.Name]; !exists {
					aliveByName[p.Name] = i
				}
			}
		}
		localTarget := func(raw string) string {
			name := strings.TrimSpace(raw)
			if tag, prefixed := strings.CutPrefix(name, "pg:"); prefixed {
				_, literalNode := aliveByName[name]
				_, literalGroup := groupByTag[name]
				if _, ok := groupByTag[tag]; ok && !literalNode && !literalGroup {
					return tag
				}
			}
			return name
		}

		var proxyValid func(idx int, ancestors map[int]bool, blockedGroups map[string]bool) bool
		var groupValid func(tag string, ancestors map[int]bool, blockedGroups map[string]bool) bool

		groupValid = func(tag string, ancestors map[int]bool, blockedGroups map[string]bool) bool {
			if blockedGroups[tag] {
				return false
			}
			pg, ok := groupByTag[tag]
			if !ok {
				return false
			}
			blockedGroups[tag] = true
			defer delete(blockedGroups, tag)

			explicitCount := len(pg.Members) - len(pg.ProviderMemberIndices)
			if explicitCount < 0 {
				explicitCount = 0
			}
			for _, rawMember := range pg.Members[:explicitCount] {
				m := localTarget(rawMember)
				if m == "" {
					continue
				}
				if isBuiltinDetourTarget(m) {
					return true
				}
				if _, isGroup := groupByTag[m]; isGroup {
					if groupValid(m, ancestors, blockedGroups) {
						return true
					}
					continue
				}
				if memberIdx, isNode := aliveByName[m]; isNode && !ancestors[memberIdx] {
					if proxyValid(memberIdx, ancestors, blockedGroups) {
						return true
					}
				}
			}
			for _, proxyIdx := range pg.ProviderMemberIndices {
				if proxyIdx < 0 || proxyIdx >= len(bundle.Proxies) || !alive[proxyIdx] || ancestors[proxyIdx] {
					continue
				}
				if proxyValid(proxyIdx, ancestors, blockedGroups) {
					return true
				}
			}
			if pg.IncludeAllNodes {
				incRe := compiledInclude[pg.Tag]
				excRe := compiledExclude[pg.Tag]
				for idx, p := range bundle.Proxies {
					if !alive[idx] || ancestors[idx] {
						continue
					}
					matchName := filterMatchName(p)
					if incRe != nil && !incRe.MatchString(matchName) {
						continue
					}
					if excRe != nil && excRe.MatchString(matchName) {
						continue
					}
					if proxyValid(idx, ancestors, blockedGroups) {
						return true
					}
				}
			}
			return false
		}

		proxyValid = func(idx int, ancestors map[int]bool, blockedGroups map[string]bool) bool {
			if idx < 0 || idx >= len(bundle.Proxies) || !alive[idx] {
				return false
			}
			p := bundle.Proxies[idx]
			target := localTarget(p.DialerProxyName)
			if target == "" || isBuiltinDetourTarget(target) {
				return true
			}
			if ancestors[idx] {
				return false
			}
			ancestors[idx] = true
			defer delete(ancestors, idx)

			if p.DialerProxyIndex != nil && *p.DialerProxyIndex >= 0 && *p.DialerProxyIndex < len(bundle.Proxies) {
				nextIdx := *p.DialerProxyIndex
				if !alive[nextIdx] || ancestors[nextIdx] {
					return false
				}
				return proxyValid(nextIdx, ancestors, blockedGroups)
			}
			if _, isGroup := groupByTag[target]; isGroup {
				return groupValid(target, ancestors, blockedGroups)
			}
			if nextIdx, isNode := aliveByName[target]; isNode && !ancestors[nextIdx] {
				return proxyValid(nextIdx, ancestors, blockedGroups)
			}
			return false
		}

		changed := false
		nextAlive := make([]bool, len(alive))
		for i := range bundle.Proxies {
			if !alive[i] {
				continue
			}
			ok := proxyValid(i, make(map[int]bool), make(map[string]bool))
			nextAlive[i] = ok
			if !ok {
				changed = true
			}
		}
		alive = nextAlive
		if !changed {
			break
		}
	}

	surviving := 0
	for _, ok := range alive {
		if ok {
			surviving++
		}
	}
	if surviving == 0 || surviving == len(bundle.Proxies) {
		return nil
	}

	survivingNames := make(map[string]bool, surviving)
	oldToNew := make(map[int]int, surviving)
	newProxies := make([]ParsedProxy, 0, surviving)
	var removed []string
	removedNames := make(map[string]bool)
	for i, p := range bundle.Proxies {
		if alive[i] {
			oldToNew[i] = len(newProxies)
			p.DialerProxyIndex = nil
			newProxies = append(newProxies, p)
			survivingNames[p.Name] = true
		} else {
			removed = append(removed, p.Name)
			removedNames[p.Name] = true
			bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped proxy %q: unresolved or cyclic dialer-proxy %q", p.Name, p.DialerProxyName))
		}
	}
	for name := range survivingNames {
		delete(removedNames, name)
	}
	// Group and built-in names take precedence over identically named nodes.
	for name := range removedNames {
		if _, group := groupByTag[name]; group || isBuiltinDetourTarget(name) {
			delete(removedNames, name)
		}
	}
	for i := range bundle.Rules {
		if removedNames[strings.TrimSpace(bundle.Rules[i].Outbound)] {
			bundle.Rules[i].Outbound = "REJECT"
		}
	}
	if removedNames[strings.TrimSpace(bundle.FinalOutbound)] {
		bundle.FinalOutbound = "REJECT"
	}
	bundle.Proxies = newProxies

	for i := range bundle.PolicyGroups {
		pg := &bundle.PolicyGroups[i]
		explicitCount := len(pg.Members) - len(pg.ProviderMemberIndices)
		if explicitCount < 0 {
			explicitCount = 0
		}
		keptMembers := make([]string, 0, len(pg.Members))
		for _, m := range pg.Members[:explicitCount] {
			if removedNames[strings.TrimSpace(m)] {
				continue
			}
			keptMembers = append(keptMembers, m)
		}
		var keptProvIdx []int
		for _, oldIdx := range pg.ProviderMemberIndices {
			if newIdx, ok := oldToNew[oldIdx]; ok {
				keptProvIdx = append(keptProvIdx, newIdx)
				keptMembers = append(keptMembers, bundle.Proxies[newIdx].Name)
			}
		}
		pg.retainMembers(keptMembers)
		pg.ProviderMemberIndices = keptProvIdx
	}
	_ = ResolveBundleDetours(bundle)
	return removed
}

// ValidateBundleDependencies verifies three invariants before persisting a FULL_CONFIG bundle:
//  1. Every non-empty policy-group IncludeRegex / ExcludeRegex compiles cleanly with RE2.
//  2. The entire explicit proxy-detour and policy-group dependency graph is acyclic (no sibling
//     can mask an explicit proxy or group cycle).
//  3. Every explicit dialer-proxy / detour resolves to a concrete node, a policy group with at
//     least one non-cyclic resolvable target, or built-in DIRECT/PASS.
//
// Call after proxy-providers have been merged and expanded.
func ValidateBundleDependencies(bundle *ParsedBundle) error {
	if bundle == nil || (len(bundle.Proxies) == 0 && len(bundle.PolicyGroups) == 0 && len(bundle.ProxyProviders) == 0) {
		return nil
	}
	if err := ValidateBundleFilters(bundle); err != nil {
		return err
	}
	if len(bundle.Proxies) == 0 && len(bundle.PolicyGroups) == 0 {
		return nil
	}
	if err := ResolveBundleDetours(bundle); err != nil {
		return err
	}
	nodeByName := make(map[string]ParsedProxy, len(bundle.Proxies))
	for _, p := range bundle.Proxies {
		if _, exists := nodeByName[p.Name]; !exists {
			nodeByName[p.Name] = p
		}
	}
	groupByTag := make(map[string]ParsedPolicyGroup, len(bundle.PolicyGroups))
	compiledInclude := make(map[string]*topology.FilterRegex, len(bundle.PolicyGroups))
	compiledExclude := make(map[string]*topology.FilterRegex, len(bundle.PolicyGroups))
	for _, pg := range bundle.PolicyGroups {
		if _, exists := groupByTag[pg.Tag]; !exists {
			groupByTag[pg.Tag] = pg
		}
		if rawInc := strings.TrimSpace(pg.IncludeRegex); rawInc != "" {
			re, err := topology.CompileFilterRegex(rawInc)
			if err != nil {
				return fmt.Errorf("invalid include regex in policy group %q: %w", pg.Tag, err)
			}
			compiledInclude[pg.Tag] = re
		}
		if rawExc := strings.TrimSpace(pg.ExcludeRegex); rawExc != "" {
			re, err := topology.CompileFilterRegex(rawExc)
			if err != nil {
				return fmt.Errorf("invalid exclude regex in policy group %q: %w", pg.Tag, err)
			}
			compiledExclude[pg.Tag] = re
		}
	}

	// Older files can spell a group as pg:<tag>. Literal names take
	// precedence, and aliases are confined to groups in this document.
	localTarget := func(raw string) string {
		name := strings.TrimSpace(raw)
		if tag, prefixed := strings.CutPrefix(name, "pg:"); prefixed {
			_, literalNode := nodeByName[name]
			_, literalGroup := groupByTag[name]
			if _, ok := groupByTag[tag]; ok && !literalNode && !literalGroup {
				return tag
			}
		}
		return name
	}

	if nodes, groups := explicitCycles(bundle); len(nodes)+len(groups) > 0 {
		return fmt.Errorf("circular outbound dependency detected")
	}
	// Phase 2: Verify every explicit detour target exists and can reach at least one concrete
	// non-cyclic target (dynamic include-all skips nodes whose detour chain loops back).
	var proxyResolvesCleanly func(bp ParsedProxy, ancestors map[string]bool, blockedGroups map[string]bool) bool
	var groupHasResolvableTarget func(tag string, ancestors map[string]bool, blockedGroups map[string]bool) bool

	groupHasResolvableTarget = func(tag string, ancestors map[string]bool, blockedGroups map[string]bool) bool {
		if blockedGroups[tag] {
			return false
		}
		pg, ok := groupByTag[tag]
		if !ok {
			return false
		}
		blockedGroups[tag] = true
		defer delete(blockedGroups, tag)

		explicitCount := len(pg.Members) - len(pg.ProviderMemberIndices)
		if explicitCount < 0 {
			explicitCount = 0
		}
		for _, rawMember := range pg.Members[:explicitCount] {
			m := localTarget(rawMember)
			if m == "" {
				continue
			}
			if isBuiltinDetourTarget(m) {
				return true
			}
			if _, isGroup := groupByTag[m]; isGroup {
				if groupHasResolvableTarget(m, ancestors, blockedGroups) {
					return true
				}
				continue
			}
			if memberProxy, isNode := nodeByName[m]; isNode {
				if ancestors[m] {
					continue
				}
				if proxyResolvesCleanly(memberProxy, ancestors, blockedGroups) {
					return true
				}
			}
		}
		for _, proxyIdx := range pg.ProviderMemberIndices {
			if proxyIdx < 0 || proxyIdx >= len(bundle.Proxies) {
				continue
			}
			memberProxy := bundle.Proxies[proxyIdx]
			if ancestors[memberProxy.Name] {
				continue
			}
			if proxyResolvesCleanly(memberProxy, ancestors, blockedGroups) {
				return true
			}
		}
		if pg.IncludeAllNodes {
			incRe := compiledInclude[pg.Tag]
			excRe := compiledExclude[pg.Tag]
			for _, p := range bundle.Proxies {
				if ancestors[p.Name] {
					continue
				}
				matchName := filterMatchName(p)
				if incRe != nil && !incRe.MatchString(matchName) {
					continue
				}
				if excRe != nil && excRe.MatchString(matchName) {
					continue
				}
				if proxyResolvesCleanly(p, ancestors, blockedGroups) {
					return true
				}
			}
		}
		return false
	}

	proxyResolvesCleanly = func(bp ParsedProxy, ancestors map[string]bool, blockedGroups map[string]bool) bool {
		target := localTarget(bp.DialerProxyName)
		if target == "" || isBuiltinDetourTarget(target) {
			return true
		}
		if ancestors[bp.Name] {
			return false
		}
		ancestors[bp.Name] = true
		defer delete(ancestors, bp.Name)

		if bp.DialerProxyIndex != nil && *bp.DialerProxyIndex >= 0 && *bp.DialerProxyIndex < len(bundle.Proxies) {
			nextProxy := bundle.Proxies[*bp.DialerProxyIndex]
			if ancestors[nextProxy.Name] {
				return false
			}
			return proxyResolvesCleanly(nextProxy, ancestors, blockedGroups)
		}
		if _, isGroup := groupByTag[target]; isGroup {
			return groupHasResolvableTarget(target, ancestors, blockedGroups)
		}
		if nextProxy, isNode := nodeByName[target]; isNode {
			if ancestors[target] {
				return false
			}
			return proxyResolvesCleanly(nextProxy, ancestors, blockedGroups)
		}
		return false
	}

	for _, p := range bundle.Proxies {
		target := localTarget(p.DialerProxyName)
		if target == "" || isBuiltinDetourTarget(target) {
			continue
		}
		ancestors := map[string]bool{p.Name: true}
		if p.DialerProxyIndex != nil && *p.DialerProxyIndex >= 0 && *p.DialerProxyIndex < len(bundle.Proxies) {
			nextProxy := bundle.Proxies[*p.DialerProxyIndex]
			if !proxyResolvesCleanly(nextProxy, ancestors, make(map[string]bool)) {
				return fmt.Errorf("unresolved detour dependency: proxy %q chain through %q has no valid target", p.Name, target)
			}
			continue
		}
		if _, isGroup := groupByTag[target]; isGroup {
			if !groupHasResolvableTarget(target, ancestors, make(map[string]bool)) {
				return fmt.Errorf("unresolved detour dependency: proxy %q requires policy group %q with no valid members", p.Name, target)
			}
			continue
		}
		if nextProxy, isNode := nodeByName[target]; isNode {
			if !proxyResolvesCleanly(nextProxy, ancestors, make(map[string]bool)) {
				return fmt.Errorf("unresolved detour dependency: proxy %q chain through %q has no valid target", p.Name, target)
			}
			continue
		}
		return fmt.Errorf("unresolved detour dependency: proxy %q requires missing outbound %q", p.Name, target)
	}
	return nil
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
	if groupTags[t] {
		return "pg:" + t
	}
	if id, ok := nodeNameToID[t]; ok && id > 0 {
		return fmt.Sprintf("node:%d", id)
	}
	if tag, ok := strings.CutPrefix(t, "pg:"); ok && groupTags[tag] {
		return t
	}
	// A file cannot refer to a host database ID or another subscription.
	if strings.HasPrefix(t, "pg:") || strings.HasPrefix(t, "node:") {
		return "block"
	}
	return "proxy"
}

func (a ParsedRuleAtom) OutboundIndex() int {
	if a.Kind == "MATCH" {
		return 1
	}
	return 2 + strings.Count(a.Value, ",")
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
	// A regex may itself contain commas (for example {2,4}).
	if strings.HasSuffix(kind, "-REGEX") {
		end := len(parts) - 1
		for end > 2 && strings.EqualFold(parts[end], "no-resolve") {
			end--
		}
		value := strings.TrimSpace(strings.Join(strings.Split(line, ",")[1:end], ","))
		return ParsedRuleAtom{Kind: kind, Value: value, Outbound: parts[end], NoResolve: end < len(parts)-1}, value != "" && parts[end] != ""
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
		v = strings.TrimPrefix(v, "geoip-")
		switch v {
		case "cn":
			return "geoip-cn"
		case "private", "lan":
			return "geosite-private"
		}
	case "GEOSITE":
		if strings.HasPrefix(v, "geoip-") {
			return MapBuiltinRuleSetTag("GEOIP", v)
		}
		v = strings.TrimPrefix(v, "geosite-")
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
	if err := DecodeClash(content, &raw); err != nil || len(raw) == 0 {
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
			p, ok := ParseClashProxy(m, dnsCfg)
			if !ok {
				if pType := strings.TrimSpace(strVal(m["type"])); pType != "" {
					bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped invalid %s proxy %q", pType, strings.TrimSpace(strVal(m["name"]))))
				}
				continue
			}
			base := p.Name
			p.Config.SourceProvider = ""
			p.Config.SourceName = base
			for idx := 2; seenNames[p.Name]; idx++ {
				p.Name = fmt.Sprintf("%s (%d)", base, idx)
			}
			seenNames[p.Name] = true
			bundle.Proxies = append(bundle.Proxies, p)
		}
	}

	// 2. Proxy providers (sorted by name for deterministic fetch & duplicate-name suffix assignment)
	if pm, ok := raw["proxy-providers"].(map[string]any); ok {
		provNames := make([]string, 0, len(pm))
		for name := range pm {
			provNames = append(provNames, name)
		}
		sort.Strings(provNames)
		for _, name := range provNames {
			m, ok := pm[name].(map[string]any)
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

	// 4. Rule providers (sorted by name for deterministic serialization)
	if rpm, ok := raw["rule-providers"].(map[string]any); ok {
		rpNames := make([]string, 0, len(rpm))
		for name := range rpm {
			rpNames = append(rpNames, name)
		}
		sort.Strings(rpNames)
		for _, name := range rpNames {
			m, ok := rpm[name].(map[string]any)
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
		flush := func() {
			var rules []ParsedRule
			rules, bundle.Warnings = compactMihomoRuleAtoms(atoms, bundle.Warnings)
			bundle.Rules = append(bundle.Rules, rules...)
			atoms = atoms[:0]
		}
		for _, item := range rl {
			line := strVal(item)
			if rule, ok := parseCombinedRule(line); ok {
				flush()
				bundle.Rules = append(bundle.Rules, rule)
				continue
			}
			atom, ok := ParseMihomoRuleLine(line)
			if !ok {
				continue
			}
			if atom.Kind == "MATCH" {
				bundle.FinalOutbound = atom.Outbound
				break
			}
			atoms = append(atoms, atom)
		}
		flush()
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
		outbound           string
		domains            []string
		domainSuffixes     []string
		domainKeywords     []string
		domainRegexes      []string
		ipCidrs            []string
		ports              []string
		packages           []string
		processPaths       []string
		processPathRegexes []string
		ruleSets           []string
		network            string
	}
	var accs []*ruleAccum
	unsupported := make(map[string]int)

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
		case "DOMAIN-REGEX":
			if _, err := regexp.Compile(at.Value); err != nil {
				warnings = append(warnings, fmt.Sprintf("skipped invalid DOMAIN-REGEX %q: %v", at.Value, err))
				continue
			}
			a := getForDim(at.Outbound, "domain", "")
			a.domainRegexes = append(a.domainRegexes, at.Value)
		case "IP-CIDR", "IP-CIDR6":
			a := getForDim(at.Outbound, "ip", "")
			a.ipCidrs = append(a.ipCidrs, at.Value)
		case "DST-PORT":
			a := getForDim(at.Outbound, "port", "")
			a.ports = append(a.ports, at.Value)
		case "PROCESS-NAME":
			a := getForDim(at.Outbound, "proc", "")
			a.packages = append(a.packages, at.Value)
		case "PROCESS-PATH":
			a := getForDim(at.Outbound, "proc_path", "")
			a.processPaths = append(a.processPaths, at.Value)
		case "PROCESS-PATH-REGEX":
			if _, err := regexp.Compile(at.Value); err != nil {
				warnings = append(warnings, fmt.Sprintf("skipped invalid PROCESS-PATH-REGEX %q: %v", at.Value, err))
				continue
			}
			a := getForDim(at.Outbound, "proc_regex", "")
			a.processPathRegexes = append(a.processPathRegexes, at.Value)
		case "PROCESS-NAME-REGEX":
			if _, err := regexp.Compile(at.Value); err != nil {
				warnings = append(warnings, fmt.Sprintf("skipped invalid PROCESS-NAME-REGEX %q: %v", at.Value, err))
				continue
			}
			inner := strings.TrimSuffix(strings.TrimPrefix(at.Value, "^"), "$")
			rx := `(^|/)(?:` + inner + `)$`
			if runtime.GOOS == "windows" {
				rx = `(?i)(^|[\\/])(?:` + inner + `)$`
			}
			a := getForDim(at.Outbound, "proc_regex", "")
			a.processPathRegexes = append(a.processPathRegexes, rx)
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
			Name:               name,
			Enabled:            true,
			Domains:            strings.Join(uniqueStrings(a.domains), ","),
			DomainSuffixes:     strings.Join(uniqueStrings(a.domainSuffixes), ","),
			DomainKeywords:     strings.Join(uniqueStrings(a.domainKeywords), ","),
			DomainRegexes:      strings.Join(uniqueStrings(a.domainRegexes), ","),
			IpCidrs:            strings.Join(uniqueStrings(a.ipCidrs), ","),
			Ports:              strings.Join(uniqueStrings(a.ports), ","),
			Packages:           strings.Join(uniqueStrings(a.packages), ","),
			ProcessPaths:       strings.Join(uniqueStrings(a.processPaths), ","),
			ProcessPathRegexes: strings.Join(uniqueStrings(a.processPathRegexes), ","),
			Network:            a.network,
			RuleSets:           strings.Join(uniqueStrings(a.ruleSets), ","),
			Outbound:           a.outbound,
		})
	}
	if len(unsupported) > 0 {
		names := make([]string, 0, len(unsupported))
		for k := range unsupported {
			names = append(names, k)
		}
		sort.Strings(names)
		if len(names) > 6 {
			names = append(names[:6], fmt.Sprintf("+%d more", len(names)-6))
		}
		warnings = append(warnings, fmt.Sprintf("skipped %d unmapped Mihomo rule types/sets without local .srs (%s)", len(unsupported), strings.Join(names, ", ")))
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
		case "wireguard", "amneziawg":
			if p, ok := parseSingBoxWireGuardEndpoint(m); ok {
				if strings.TrimSpace(p.Config.SourceName) == "" {
					p.Config.SourceName = p.Name
				}
				bundle.Proxies = append(bundle.Proxies, p)
			} else {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped invalid %s endpoint %q", epType, strings.TrimSpace(strVal(m["tag"]))))
			}
		case "openconnect":
			if p, ok := ParseOpenConnect(m); ok {
				if strings.TrimSpace(p.Config.SourceName) == "" {
					p.Config.SourceName = p.Name
				}
				bundle.Proxies = append(bundle.Proxies, p)
			} else {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped invalid %s endpoint %q", epType, strings.TrimSpace(strVal(m["tag"]))))
			}
		case "openvpn-client":
			if p, ok := parseSingBoxOpenVPNEndpoint(m); ok {
				if strings.TrimSpace(p.Config.SourceName) == "" {
					p.Config.SourceName = p.Name
				}
				bundle.Proxies = append(bundle.Proxies, p)
			} else {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped invalid %s endpoint %q", epType, strings.TrimSpace(strVal(m["tag"]))))
			}
		}
	}

	aliases := make(map[string]string)
	for _, item := range outbounds {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		t := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
		tag := strings.TrimSpace(strVal(m["tag"]))
		switch t {
		case "direct", "block":
			if tag != "" {
				aliases[tag] = strings.ToUpper(t)
			}
			continue
		case "dns":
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
			if t == "selector" {
				moveMemberFirst(pg.Members, strings.TrimSpace(strVal(m["default"])))
			}
			bundle.PolicyGroups = append(bundle.PolicyGroups, pg)
		default:
			if p, ok := parseSingBoxOutboundMap(m); ok {
				if strings.TrimSpace(p.Config.SourceName) == "" {
					p.Config.SourceName = p.Name
				}
				bundle.Proxies = append(bundle.Proxies, p)
			} else if t != "" {
				bundle.Warnings = append(bundle.Warnings, fmt.Sprintf("skipped invalid %s outbound %q", t, tag))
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
				portVals := append(anyToStringSlice(rm["port"]), anyToStringSlice(rm["port_range"])...)
				pr := ParsedRule{
					Name:               fmt.Sprintf("%s #%d", ob, i+1),
					Enabled:            true,
					Domains:            strings.Join(anyToStringSlice(rm["domain"]), ","),
					DomainSuffixes:     strings.Join(anyToStringSlice(rm["domain_suffix"]), ","),
					DomainKeywords:     strings.Join(anyToStringSlice(rm["domain_keyword"]), ","),
					DomainRegexes:      strings.Join(anyToStringSlice(rm["domain_regex"]), ","),
					IpCidrs:            strings.Join(anyToStringSlice(rm["ip_cidr"]), ","),
					Ports:              strings.Join(portVals, ","),
					Packages:           strings.Join(append(anyToStringSlice(rm["package_name"]), anyToStringSlice(rm["process_name"])...), ","),
					ProcessPaths:       strings.Join(anyToStringSlice(rm["process_path"]), ","),
					ProcessPathRegexes: strings.Join(anyToStringSlice(rm["process_path_regex"]), ","),
					Network:            strings.ToLower(strVal(rm["network"])),
					RuleSets:           strings.Join(anyToStringSlice(rm["rule_set"]), ","),
					Outbound:           ob,
				}
				if pr.Domains == "" && pr.DomainSuffixes == "" && pr.DomainKeywords == "" && pr.DomainRegexes == "" &&
					pr.IpCidrs == "" && pr.Ports == "" && pr.Packages == "" && pr.ProcessPaths == "" && pr.ProcessPathRegexes == "" &&
					pr.RuleSets == "" && pr.Network == "" {
					continue
				}
				bundle.Rules = append(bundle.Rules, pr)
			}
		}
	}

	// sing-box names its direct and block outbounds independently of their type.
	if len(aliases) > 0 {
		resolve := func(name *string) {
			if builtin, ok := aliases[*name]; ok {
				*name = builtin
			}
		}
		resolve(&bundle.FinalOutbound)
		for i := range bundle.Proxies {
			resolve(&bundle.Proxies[i].DialerProxyName)
		}
		for i := range bundle.Rules {
			resolve(&bundle.Rules[i].Outbound)
		}
		for _, pg := range bundle.PolicyGroups {
			for i := range pg.Members {
				resolve(&pg.Members[i])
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

// Clash's "network" describes the transport. Only an explicit udp: false
// restricts the payload. Omitted flags retain the core's protocol defaults.
func ClashTCPOnly(value any) bool {
	switch strings.ToLower(strings.TrimSpace(fmt.Sprint(value))) {
	case "false", "0", "off", "no":
		return true
	}
	return false
}

func SingBoxTCPOnly(value any) bool {
	if list, ok := value.([]any); ok && len(list) == 1 {
		value = list[0]
	}
	return strings.EqualFold(strings.TrimSpace(strVal(value)), "tcp")
}

// ParseClashProxy shares protocol defaults and transport options across both import modes.
func ParseClashProxy(m map[string]any, dnsCfg ClashDNSConfig) (ParsedProxy, bool) {
	t := strings.ToLower(strings.TrimSpace(strVal(m["type"])))
	name := strings.TrimSpace(strVal(m["name"]))
	server := strings.TrimSpace(strVal(m["server"]))
	port := intVal(m["port"], 0)
	if port == 0 {
		port = parseFirstPort(firstNonEmpty(strVal(m["ports"]), strVal(m["port-range"])))
	}
	if server == "" || port <= 0 || port > 65535 {
		return ParsedProxy{}, false
	}
	// Resolve upstreams against the same nodes accepted by nodes-only imports.
	if name == "" {
		name = fmt.Sprintf("%s %s:%d", strings.ToUpper(t), server, port)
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
		TCPOnly:           ClashTCPOnly(m["udp"]),
		AllowInsecure:     boolVal(m["skip-cert-verify"]),
		UtlsFingerprint:   strVal(m["client-fingerprint"]),
		Alpn:              anyToStringSlice(m["alpn"]),
	}
	dialerProxy := strings.TrimSpace(strVal(m["dialer-proxy"]))

	switch t {
	case "vless":
		cfg.Protocol = "VLESS"
		cfg.VlessEncryption = strVal(m["encryption"])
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
		ApplyClashTransport(&cfg, m)
	case "vmess":
		cfg.Protocol = "VMESS"
		cfg.UUID = strVal(m["uuid"])
		cfg.AlterID = intVal(m["alterId"], 0)
		cfg.Security = firstNonEmpty(strVal(m["cipher"]), "auto")
		cfg.PacketEncoding = firstNonEmpty(strVal(m["packet-encoding"]), "xudp")
		cfg.TlsEnabled = boolVal(m["tls"])
		cfg.Sni = firstNonEmpty(strVal(m["servername"]), strVal(m["sni"]))
		if ro, ok := m["reality-opts"].(map[string]any); ok {
			cfg.RealityEnabled = true
			cfg.TlsEnabled = true
			cfg.RealityPublicKey = strVal(ro["public-key"])
			cfg.RealityShortId = strVal(ro["short-id"])
		}
		ApplyClashTransport(&cfg, m)
	case "ss", "shadowsocks":
		cfg.Protocol = "SHADOWSOCKS"
		cfg.Method = normalizeSsCipher(strVal(m["cipher"]))
		cfg.Password = strVal(m["password"])
		cfg.Plugin, cfg.PluginOpts = ClashPlugin(m)
		cfg.SsUotVersion = ClashUOTVersion(m["udp-over-tcp"], m["udp-over-tcp-version"])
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
		ApplyClashTransport(&cfg, m)
	case "hysteria2", "hy2":
		cfg.Protocol = "HYSTERIA2"
		cfg.Password = strVal(m["password"])
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
		cfg.ObfsType = topology.NormalizeHysteria2Obfs(strVal(m["obfs"]))
		cfg.ObfsPassword = strVal(m["obfs-password"])
		cfg.UpMbps = parseMbps(strVal(m["up"]))
		cfg.DownMbps = parseMbps(strVal(m["down"]))
		if ps := strVal(m["ports"]); ps != "" {
			cfg.ServerPorts = splitCSV(ps)
		}
		cfg.HopInterval = strVal(m["hop-interval"])
	case "hysteria":
		cfg.Protocol = "HYSTERIA"
		cfg.Password = cmp.Or(strVal(m["auth-str"]), strVal(m["auth_str"]), strVal(m["auth"]))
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
		cfg.SshPrivateKeyPassphrase = cmp.Or(strVal(m["private-key-passphrase"]), strVal(m["private_key_passphrase"]))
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
		awgOpts, awgOK := AmneziaOptionsStrict(m["amnezia-wg-option"])
		if !awgOK {
			return ParsedProxy{}, false
		}
		cfg.WgAmnezia = awgOpts
		cfg.WgPeerPublicKey = strVal(m["public-key"])
		cfg.WgPreSharedKey = strVal(m["pre-shared-key"])
		cfg.WgMtu = intVal(m["mtu"], 1280)
		if raw, ok := m["reserved"].([]any); ok && len(raw) == 3 {
			for _, value := range raw {
				n := intVal(value, -1)
				if n < 0 || n > 255 {
					return ParsedProxy{}, false
				}
				cfg.WgReserved = append(cfg.WgReserved, n)
			}
		}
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
		if boolVal(m["udp"]) {
			version := ClashUOTVersion(m["udp-over-tcp"], m["udp-over-tcp-version"])
			if version == 1 || version == 2 {
				cfg.NaiveUot, cfg.NaiveUotVersion = true, version
			}
		}
		cfg.NaiveInsecureConcurrency = intVal(m["insecure-concurrency"], 0)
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
		if d, ok := m["dialer"].(map[string]any); ok {
			cfg.MieruDialerProtocol = strVal(d["protocol"])
			cfg.MieruDialerHost = strVal(d["host"])
			cfg.MieruDialerPort = intVal(d["port"], 0)
			cfg.MieruDialerUdpAssociate = boolVal(d["socks5-udp-associate"])
			cfg.MieruDialerUsername = strVal(d["username"])
			cfg.MieruDialerPassword = strVal(d["password"])
		}
	case "trusttunnel":
		cfg.Protocol = "TRUSTTUNNEL"
		cfg.Username = strVal(m["username"])
		cfg.Password = strVal(m["password"])
		cfg.TrustTunnelQuic = boolVal(m["quic"])
		cfg.TrustTunnelHealthCheck = boolVal(m["health-check"])
		cfg.CongestionControl = firstNonEmpty(strVal(m["congestion-controller"]), strVal(m["quic-congestion-controller"]), strVal(m["congestion-control"]), "bbr")
		cfg.TlsEnabled = true
		cfg.Sni = firstNonEmpty(strVal(m["sni"]), strVal(m["servername"]))
	case "masque":
		cfg.Protocol = "MASQUE"
		cfg.MasquePrivateKey = firstNonEmpty(strVal(m["private-key"]), strVal(m["private_key"]))
		cfg.MasquePublicKey = firstNonEmpty(strVal(m["public-key"]), strVal(m["public_key"]))
		cfg.MasqueUri = firstNonEmpty(strVal(m["uri"]), "https://cloudflareaccess.com")
		cfg.MasqueMtu = intVal(m["mtu"], 1280)
		cfg.MasqueNetwork = normalizeMasqueNetwork(firstNonEmpty(strVal(m["network"]), strVal(m["transport"])))
		cfg.CongestionControl = firstNonEmpty(strVal(m["congestion-controller"]), strVal(m["congestion-control"]), "bbr")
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
		if la := anyToStringSlice(m["local_address"]); len(la) > 0 {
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
	cfg.ServerDns, cfg.ServerDnsFallbacks = dnsCfg.Resolvers(cfg.Server)
	return ParsedProxy{
		Name:            name,
		Config:          cfg,
		DialerProxyName: dialerProxy,
	}, true
}

func normalizeMasqueNetwork(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "h2", "http2":
		return "h2"
	case "h3", "http3", "quic":
		return "h3"
	default:
		return ""
	}
}

// AmneziaOptionsStrict parses AmneziaWG options, preserving ranges and packet templates as strings.
// Returns (nil, true) when raw is nil, and (nil, false) when raw is not a map or contains
// case-insensitive duplicate keys (e.g. "Jc" and "jc").
func AmneziaOptionsStrict(raw any) (map[string]string, bool) {
	if raw == nil {
		return nil, true
	}
	opts, ok := raw.(map[string]any)
	if !ok {
		return nil, false
	}
	seen := make(map[string]struct{}, len(opts))
	result := make(map[string]string, len(opts))
	for key, value := range opts {
		k := strings.ToLower(strings.TrimSpace(key))
		if k == "" {
			continue
		}
		if _, dup := seen[k]; dup {
			return nil, false
		}
		seen[k] = struct{}{}
		if value == nil {
			continue
		}
		v := strVal(value)
		if v != "" {
			result[k] = v
		}
	}
	if len(result) == 0 {
		return nil, true
	}
	return result, true
}

// AmneziaOptions preserves ranges and packet templates as strings, including numeric YAML values.
func AmneziaOptions(raw any) map[string]string {
	opts, ok := AmneziaOptionsStrict(raw)
	if !ok {
		return nil
	}
	return opts
}

// Hysteria2DisplayPort supplies a profile port when sing-box specifies only server_ports.
func Hysteria2DisplayPort(ports any) int {
	for _, spec := range anyToStringSlice(ports) {
		if port := parseFirstPort(spec); port > 0 {
			return port
		}
	}
	return 0
}

// GatewayAddress supplies the display address for endpoints whose server is a URL.
func GatewayAddress(raw string) (string, int) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "", 0
	}
	if !strings.Contains(trimmed, "://") {
		trimmed = "https://" + trimmed
	}
	u, err := url.Parse(trimmed)
	if err != nil || u.Hostname() == "" || u.User != nil {
		return "", 0
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return "", 0
	}
	port := 443
	if scheme == "http" {
		port = 80
	}
	if u.Port() != "" {
		p, err := strconv.Atoi(u.Port())
		if err != nil || p < 1 || p > 65535 {
			return "", 0
		}
		port = p
	}
	return u.Hostname(), port
}

// ParseOpenConnect imports inline credentials only. Subscriptions cannot set file paths or wrappers.
func ParseOpenConnect(ep map[string]any) (ParsedProxy, bool) {
	raw := strVal(ep["server"])
	if !strings.Contains(raw, "://") {
		raw = "https://" + raw
	}
	host, port := GatewayAddress(raw)
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || host == "" || port < 1 || port > 65535 {
		return ParsedProxy{}, false
	}
	tls, _ := ep["tls"].(map[string]any)
	pins := anyToStringSlice(tls["peer_fingerprint"])
	return ParsedProxy{
		Name:            firstNonEmpty(strVal(ep["tag"]), "OpenConnect "+host),
		DialerProxyName: strVal(ep["detour"]),
		Config: topology.ProxyConfig{
			Protocol:      "OPENCONNECT",
			Server:        host,
			ServerPort:    port,
			Username:      strVal(ep["username"]),
			Password:      strVal(ep["password"]),
			OcPath:        u.EscapedPath(),
			OcFlavor:      firstNonEmpty(strVal(ep["flavor"]), "anyconnect"),
			OcAuthGroup:   strVal(ep["auth_group"]),
			OcCookie:      strVal(ep["cookie"]),
			OcNoUdp:       boolVal(ep["no_udp"]),
			Sni:           strVal(tls["server_name"]),
			AllowInsecure: boolVal(tls["insecure"]),
			OcFingerprint: firstNonEmpty(pins...),
			OcCa:          strings.Join(anyToStringSlice(tls["certificate_authority"]), "\n"),
			OcCertificate: strings.Join(anyToStringSlice(tls["client_certificate"]), "\n"),
			OcKey:         strings.Join(anyToStringSlice(tls["client_key"]), "\n"),
		},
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
	awgOpts, awgOK := AmneziaOptionsStrict(ep["amnezia"])
	if !awgOK {
		return ParsedProxy{}, false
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
			WgAmnezia:        awgOpts,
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
	realm, hasRealm := ob["realm"].(map[string]any)
	if t == "hysteria2" && hasRealm {
		server, port = GatewayAddress(strVal(realm["server_url"]))
	}
	if t == "hysteria2" && !hasRealm && port <= 0 {
		port = Hysteria2DisplayPort(ob["server_ports"])
	}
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
		TCPOnly:           SingBoxTCPOnly(ob["network"]),
	}

	switch t {
	case "vless":
		cfg.Protocol = "VLESS"
		cfg.VlessEncryption = strVal(ob["encryption"])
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
		cfg.Plugin = topology.SSPlugin(strVal(ob["plugin"]))
		cfg.PluginOpts = topology.SSPluginOptions(cfg.Plugin, strVal(ob["plugin_opts"]))
		cfg.SsUotVersion = UOTVersion(ob["udp_over_tcp"])
	case "trojan":
		cfg.Protocol = "TROJAN"
		cfg.Password = strVal(ob["password"])
		cfg.TlsEnabled = true
	case "hysteria2":
		cfg.Protocol = "HYSTERIA2"
		cfg.RealmUrl = strVal(realm["server_url"])
		cfg.RealmId = strVal(realm["realm_id"])
		cfg.RealmToken = strVal(realm["token"])
		cfg.RealmStun = anyToStringSlice(realm["stun_servers"])
		cfg.RealmIpVersion = intVal(realm["ip_version"], 0)
		cfg.Password = strVal(ob["password"])
		cfg.UpMbps = intVal(ob["up_mbps"], 0)
		cfg.DownMbps = intVal(ob["down_mbps"], 0)
		cfg.ServerPorts = anyToStringSlice(ob["server_ports"])
		cfg.HopInterval = strVal(ob["hop_interval"])
		if upper := strVal(ob["hop_interval_max"]); upper != "" && cfg.HopInterval != "" {
			cfg.HopInterval += "-" + upper
		}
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
		if upper := strVal(ob["hop_interval_max"]); upper != "" && cfg.HopInterval != "" {
			cfg.HopInterval += "-" + upper
		}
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
		if version := UOTVersion(ob["udp_over_tcp"]); version == 1 || version == 2 {
			cfg.NaiveUot, cfg.NaiveUotVersion = true, version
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
		cfg.MasqueNetwork = normalizeMasqueNetwork(firstNonEmpty(strVal(ob["transport"]), strVal(ob["network"])))
		cfg.CongestionControl = firstNonEmpty(strVal(ob["congestion_control"]), strVal(ob["congestion_controller"]), "bbr")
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
		cfg.Transport = NormalizeTransport(strVal(trMap["type"]))
		cfg.TransportPath = strVal(trMap["path"])
		cfg.WsEarlyData = intVal(trMap["max_early_data"], 0)
		cfg.WsEarlyDataHeader = strVal(trMap["early_data_header_name"])
		cfg.GrpcServiceName = strVal(trMap["service_name"])
		cfg.XhttpMode = strVal(trMap["mode"])
		cfg.XhttpExtra = TransportExtra(trMap)
		cfg.HttpMethod = strVal(trMap["method"])
		cfg.TransportHost, cfg.TransportHeaders = TransportHeaders(trMap["headers"])
		if hosts := anyToStringSlice(trMap["host"]); len(hosts) > 0 {
			cfg.TransportHost = hosts[0]
		}
	}

	return ParsedProxy{
		Name:            tag,
		Config:          cfg,
		DialerProxyName: strings.TrimSpace(strVal(ob["detour"])),
	}, true
}

// ApplyClashTransport is shared by nodes-only and full subscriptions.
func ApplyClashTransport(cfg *topology.ProxyConfig, m map[string]any) {
	rawNet := strings.TrimSpace(strVal(m["network"]))
	netType := NormalizeTransport(rawNet)
	if rawNet == "" && (m["xhttp-opts"] != nil || m["splithttp-opts"] != nil) {
		netType = "xhttp"
	}
	cfg.Transport = netType
	switch netType {
	case "ws", "httpupgrade":
		cfg.TransportPath = strVal(m["ws-path"])
		cfg.TransportHost, cfg.TransportHeaders = TransportHeaders(m["ws-headers"])
		if wo, ok := m["ws-opts"].(map[string]any); ok {
			cfg.TransportPath = firstNonEmpty(strVal(wo["path"]), cfg.TransportPath)
			cfg.WsEarlyData = intVal(wo["max-early-data"], 0)
			cfg.WsEarlyDataHeader = strVal(wo["early-data-header-name"])
			if headers, exists := wo["headers"]; exists {
				cfg.TransportHost, cfg.TransportHeaders = TransportHeaders(headers)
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
			cfg.TransportHost, cfg.TransportHeaders = TransportHeaders(ho["headers"])
			cfg.HttpMethod = strVal(ho["method"])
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

// TransportExtra keeps explicit Xray extra fields ahead of sibling options.
func TransportExtra(transport map[string]any) string {
	extra := make(map[string]any)
	for _, key := range []string{"downloadSettings", "xmux"} {
		if value, ok := transport[key]; ok {
			extra[key] = value
		}
	}
	raw := transport["extra"]
	if text, ok := raw.(string); ok {
		if len(extra) == 0 {
			return text
		}
		if err := json.Unmarshal([]byte(text), &raw); err != nil {
			return text
		}
	}
	if explicit, ok := raw.(map[string]any); ok {
		for key, value := range explicit {
			extra[key] = value
		}
	}
	if len(extra) == 0 {
		return ""
	}
	data, _ := json.Marshal(extra)
	return string(data)
}

type orderedKeyRule struct {
	canonical  string
	keys       []string // ordered highest-to-lowest priority (canonical first)
	transform  func(any) any
	failClosed bool // for security booleans: conflicting alias values resolve to false
}

func normalizeOrderedMapKeys(raw any, rules []orderedKeyRule) any {
	m, ok := raw.(map[string]any)
	if !ok {
		return raw
	}
	handled := make(map[string]struct{}, len(rules)*2)
	out := make(map[string]any, len(m))
	for _, rule := range rules {
		for _, k := range rule.keys {
			handled[k] = struct{}{}
		}
		if rule.failClosed {
			var (
				found    bool
				hasTrue  bool
				hasFalse bool
			)
			for _, k := range rule.keys {
				v, exists := m[k]
				if !exists || v == nil {
					continue
				}
				found = true
				if boolVal(v) {
					hasTrue = true
				} else {
					hasFalse = true
				}
			}
			if found {
				// Fail closed on conflicting TLS verification aliases (e.g. allow-insecure: false vs skip-cert-verify: true).
				out[rule.canonical] = hasTrue && !hasFalse
			}
			continue
		}
		for _, k := range rule.keys {
			v, exists := m[k]
			if !exists || v == nil {
				continue
			}
			if rule.transform != nil {
				out[rule.canonical] = rule.transform(v)
			} else {
				out[rule.canonical] = v
			}
			break
		}
	}
	for k, v := range m {
		if v == nil {
			continue
		}
		if _, isHandled := handled[k]; isHandled {
			continue
		}
		out[k] = v
	}
	return out
}

func normalizeClashXhttpXmux(raw any) any {
	return normalizeOrderedMapKeys(raw, []orderedKeyRule{
		{canonical: "maxConcurrency", keys: []string{"maxConcurrency", "max-concurrency"}},
		{canonical: "maxConnections", keys: []string{"maxConnections", "max-connections"}},
		{canonical: "cMaxReuseTimes", keys: []string{"cMaxReuseTimes", "c-max-reuse-times"}},
		{canonical: "hMaxRequestTimes", keys: []string{"hMaxRequestTimes", "h-max-request-times"}},
		{canonical: "hMaxReusableSecs", keys: []string{"hMaxReusableSecs", "h-max-reusable-secs"}},
		{canonical: "hKeepAlivePeriod", keys: []string{"hKeepAlivePeriod", "h-keep-alive-period"}},
	})
}

func normalizeClashXhttpTLS(raw any) any {
	return normalizeOrderedMapKeys(raw, []orderedKeyRule{
		{canonical: "serverName", keys: []string{"serverName", "server-name", "servername", "sni"}},
		{canonical: "allowInsecure", keys: []string{"allowInsecure", "allow-insecure", "skip-cert-verify"}, failClosed: true},
		{canonical: "fingerprint", keys: []string{"fingerprint", "client-fingerprint"}},
		{canonical: "publicKey", keys: []string{"publicKey", "public-key"}},
		{canonical: "shortId", keys: []string{"shortId", "short-id"}},
	})
}

func normalizeClashXhttpInner(raw any) any {
	return normalizeOrderedMapKeys(raw, []orderedKeyRule{
		{canonical: "xPaddingBytes", keys: []string{"xPaddingBytes", "x-padding-bytes"}},
		{canonical: "noGRPCHeader", keys: []string{"noGRPCHeader", "no-grpc-header"}},
		{canonical: "scMaxEachPostBytes", keys: []string{"scMaxEachPostBytes", "sc-max-each-post-bytes"}},
		{canonical: "scMinPostsIntervalMs", keys: []string{"scMinPostsIntervalMs", "sc-min-posts-interval-ms"}},
		{canonical: "xPaddingObfsMode", keys: []string{"xPaddingObfsMode", "x-padding-obfs-mode"}},
		{canonical: "xPaddingPlacement", keys: []string{"xPaddingPlacement", "x-padding-placement"}},
		{canonical: "xPaddingKey", keys: []string{"xPaddingKey", "x-padding-key"}},
		{canonical: "xPaddingHeader", keys: []string{"xPaddingHeader", "x-padding-header"}},
		{canonical: "uplinkHTTPMethod", keys: []string{"uplinkHTTPMethod", "uplink-http-method"}},
		{canonical: "xmux", keys: []string{"xmux"}, transform: normalizeClashXhttpXmux},
	})
}

func normalizeClashXhttpDownload(raw any) any {
	normalized, ok := normalizeOrderedMapKeys(raw, []orderedKeyRule{
		{canonical: "address", keys: []string{"address", "server"}},
		{canonical: "tlsSettings", keys: []string{"tlsSettings", "tls-settings"}, transform: normalizeClashXhttpTLS},
		{canonical: "realitySettings", keys: []string{"realitySettings", "reality-settings", "reality-opts"}, transform: normalizeClashXhttpTLS},
		{canonical: "xhttpSettings", keys: []string{"xhttpSettings", "xhttp-settings", "xhttp-opts"}, transform: normalizeClashXhttpInner},
		{canonical: "splithttpSettings", keys: []string{"splithttpSettings", "splithttp-settings", "splithttp-opts"}, transform: normalizeClashXhttpInner},
	}).(map[string]any)
	if !ok {
		return raw
	}
	// Support Mihomo-style flat TLS flags inside download-settings.
	if strVal(normalized["security"]) == "" {
		if _, hasReality := normalized["realitySettings"]; hasReality {
			normalized["security"] = "reality"
		} else if boolVal(normalized["tls"]) {
			normalized["security"] = "tls"
		}
	}
	sec := strings.ToLower(strVal(normalized["security"]))
	if sec == "tls" || sec == "reality" {
		targetKey := "tlsSettings"
		if sec == "reality" {
			targetKey = "realitySettings"
		}
		target, _ := normalized[targetKey].(map[string]any)
		if target == nil {
			target = map[string]any{}
		}
		copyIfMissing := func(dstKey string, srcKeys ...string) {
			if _, exists := target[dstKey]; exists {
				return
			}
			for _, sk := range srcKeys {
				if v, ok := normalized[sk]; ok && v != nil {
					target[dstKey] = v
					return
				}
			}
		}
		copyIfMissing("serverName", "serverName", "server-name", "servername", "sni")
		// Merge TLS verification flags across both nested tls/reality settings and outer flat fields fail-closed:
		// any explicit false at either layer enforces strict verification.
		var found, hasTrue, hasFalse bool
		if v, exists := target["allowInsecure"]; exists && v != nil {
			found = true
			if boolVal(v) {
				hasTrue = true
			} else {
				hasFalse = true
			}
		}
		for _, sk := range []string{"allowInsecure", "allow-insecure", "skip-cert-verify"} {
			if v, ok := normalized[sk]; ok && v != nil {
				found = true
				if boolVal(v) {
					hasTrue = true
				} else {
					hasFalse = true
				}
			}
		}
		if found {
			target["allowInsecure"] = hasTrue && !hasFalse
		}
		copyIfMissing("fingerprint", "fingerprint", "client-fingerprint")
		copyIfMissing("alpn", "alpn")
		if len(target) > 0 {
			normalized[targetKey] = target
		}
	}
	return normalized
}

// NormalizeClashXhttpExtra extracts and normalizes Clash/Mihomo xhttp-opts
// (including kebab-case xmux and download-settings) into Xray camelCase extra JSON.
func NormalizeClashXhttpExtra(xo map[string]any) string {
	extra := map[string]any{}
	if value, found := xo["downloadSettings"]; found && value != nil {
		extra["downloadSettings"] = normalizeClashXhttpDownload(value)
	} else if value, found := xo["download-settings"]; found && value != nil {
		extra["downloadSettings"] = normalizeClashXhttpDownload(value)
	}
	if value, found := xo["xmux"]; found && value != nil {
		extra["xmux"] = normalizeClashXhttpXmux(value)
	}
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
				switch k {
				case "downloadSettings":
					extra["downloadSettings"] = normalizeClashXhttpDownload(v)
				case "download-settings":
					if _, hasCamel := explicitMap["downloadSettings"]; !hasCamel {
						extra["downloadSettings"] = normalizeClashXhttpDownload(v)
					}
				case "xmux":
					extra["xmux"] = normalizeClashXhttpXmux(v)
				default:
					extra[k] = v
				}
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

func extractClashXhttpExtra(xo map[string]any) string {
	return NormalizeClashXhttpExtra(xo)
}

// ClashDNSConfig keeps resolver order within each policy, including inherited provider settings.
type ClashDNSConfig struct {
	proxyServerPolicy  map[string][]string
	nameserverPolicy   map[string][]string
	proxyServerDefault []string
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
			u, err := url.Parse(s)
			if err != nil || u.Hostname() == "" || u.User != nil {
				return ""
			}
			if port := u.Port(); port != "" {
				if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
					return ""
				}
			}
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

func extractClashDNSPolicyMap(raw map[string]any) map[string][]string {
	if len(raw) == 0 {
		return nil
	}
	out := make(map[string][]string, len(raw))
	for pattern, val := range raw {
		chosen := clashDNSCandidates(val)
		if len(chosen) == 0 {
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

func extractClashDNSConfig(raw map[string]any) ClashDNSConfig {
	dnsObj, ok := raw["dns"].(map[string]any)
	if !ok {
		return ClashDNSConfig{}
	}
	proxyPolicy, _ := dnsObj["proxy-server-nameserver-policy"].(map[string]any)
	policy, _ := dnsObj["nameserver-policy"].(map[string]any)
	return NewClashDNSConfig(dnsObj["proxy-server-nameserver"], proxyPolicy, policy)
}

func NewClashDNSConfig(servers any, proxyPolicy, policy map[string]any) ClashDNSConfig {
	return ClashDNSConfig{
		proxyServerDefault: clashDNSCandidates(servers),
		proxyServerPolicy:  extractClashDNSPolicyMap(proxyPolicy),
		nameserverPolicy:   extractClashDNSPolicyMap(policy),
	}
}

func clashDNSCandidates(raw any) []string {
	var servers []string
	for _, candidate := range anyToStringSlice(raw) {
		if addr := cleanClashDNSCandidate(candidate); addr != "" {
			servers = append(servers, addr)
		}
	}
	if len(servers) == 0 {
		return nil
	}
	return topology.NodeDNSResolvers(servers[0], servers[1:])
}

func matchNameserverPolicy(server string, policies map[string][]string) []string {
	if len(policies) == 0 || server == "" {
		return nil
	}
	s := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(server)), ".")
	if _, err := netip.ParseAddr(strings.Trim(s, "[]")); err == nil {
		return nil
	}
	var bestServer []string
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

// Resolvers never mix a matching domain policy with the subscription default.
func (cfg ClashDNSConfig) Resolvers(server string) (string, []string) {
	host := strings.TrimSpace(server)
	if _, err := netip.ParseAddr(strings.Trim(host, "[]")); host == "" || err == nil {
		return "", nil
	}
	servers := matchNameserverPolicy(host, cfg.proxyServerPolicy)
	if len(servers) == 0 {
		servers = matchNameserverPolicy(host, cfg.nameserverPolicy)
	}
	if len(servers) == 0 {
		servers = cfg.proxyServerDefault
	}
	if len(servers) == 0 {
		return "", nil
	}
	return servers[0], servers[1:]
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

// NormalizeTransport keeps unknown network types visible for compatibility
// checks instead of accidentally turning an unsupported transport into TCP.
func NormalizeTransport(raw string) string {
	switch name := strings.ToLower(strings.TrimSpace(raw)); name {
	case "", "raw", "none":
		return "tcp"
	case "websocket":
		return "ws"
	case "gun":
		return "grpc"
	case "h2":
		return "http"
	case "splithttp":
		return "xhttp"
	default:
		return name
	}
}

func normalizeSsCipher(raw string) string {
	return topology.SSCipher(raw)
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
