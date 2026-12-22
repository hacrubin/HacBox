package agent

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/netip"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/route/rule"
	singjson "github.com/sagernet/sing/common/json"
)

type RouteInput struct {
	Host     string `json:"host"`
	IP       string `json:"ip"`
	Port     uint16 `json:"port"`
	Protocol string `json:"protocol"`
	Process  string `json:"process"`
}

type RouteExplanation struct {
	OutboundMode       string         `json:"outboundMode"`
	RoutingProfileID   string         `json:"routingProfileId"`
	RoutingProfileName string         `json:"routingProfileName"`
	Matched            bool           `json:"matched"`
	MatchSource        string         `json:"matchSource"`
	MatchedRule        map[string]any `json:"matchedRule"`
	MatchedRuleSet     []string       `json:"matchedRuleSet"`
	RuleSetEvaluated   bool           `json:"ruleSetEvaluated"`
	ResolvedOutbound   string         `json:"resolvedOutbound"`
	PolicyChain        []string       `json:"policyChain"`
	Warnings           []string       `json:"warnings"`
}

func (out *RouteExplanation) warn(text string) {
	if !slices.Contains(out.Warnings, text) {
		out.Warnings = append(out.Warnings, text)
	}
}

func (q RouteInput) metadata() (*adapter.InboundContext, error) {
	network := strings.ToLower(strings.TrimSpace(q.Protocol))
	if network == "" {
		network = "tcp"
	}
	if network != "tcp" && network != "udp" {
		return nil, errors.New("protocol must be tcp or udp")
	}
	host := strings.TrimSuffix(strings.TrimSpace(q.Host), ".")
	if host == "" && q.IP == "" {
		return nil, errors.New("provide a host or IP address")
	}
	if strings.ContainsAny(host, " \t\r\n/?@#") {
		return nil, errors.New("host must be a domain or IP address")
	}
	md := &adapter.InboundContext{Inbound: "mixed-in", Network: network, Domain: host}
	md.Destination.Port = q.Port
	if q.IP != "" {
		addr, err := netip.ParseAddr(q.IP)
		if err != nil {
			return nil, errors.New("invalid IP address")
		}
		md.Destination.Addr = addr.Unmap()
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		if md.Destination.Addr.IsValid() && addr.Unmap() != md.Destination.Addr {
			return nil, errors.New("conflicting IP addresses")
		}
		md.Domain = ""
		md.Destination.Addr = addr.Unmap()
	} else if strings.Contains(host, ":") {
		return nil, errors.New("supply port separately")
	}
	if q.Process != "" {
		md.ProcessInfo = &adapter.ConnectionOwner{ProcessPath: q.Process}
	}
	return md, nil
}

type routeConfig struct {
	Inbounds []struct {
		Type     string
		Excludes []netip.Prefix `json:"route_exclude_address"`
	}
	Route struct {
		Final string
		Rules []map[string]any
	}
	Outbounds []struct {
		Tag       string
		Type      string
		Default   string
		Outbounds []string
	}
}

// Explain uses the compiled route order, including generated rules and any
// overrides. Only match conditions are evaluated. No outbound or DNS is run.
func Explain(state model.StateSnapshot, built *config.RuntimeBuildOutput, input RouteInput) (*RouteExplanation, error) {
	md, err := input.metadata()
	if err != nil {
		return nil, err
	}
	rules, profile := effectiveRouting(state)
	s := state.Settings
	out := &RouteExplanation{
		OutboundMode: s.OutboundMode, RoutingProfileID: profile.ID, RoutingProfileName: label(profile.Name),
		MatchSource: "final", MatchedRuleSet: []string{}, RuleSetEvaluated: true, PolicyChain: []string{}, Warnings: []string{},
	}
	if built == nil {
		// A new installation may have rules but no selected node. Compile
		// their constraints without loading or downloading rule sets.
		s.ResolvedDefaultOutbound = profile.DefaultOutbound
		paths := map[string]string{}
		for _, r := range rules {
			for _, tag := range config.SplitTokens(r.RuleSets) {
				paths[tag] = ""
			}
		}
		raw, err := config.BuildRuntimeConfig(model.ProxyConfig{}, s, rules, paths, "")
		if err != nil {
			return nil, errors.New("could not build routing preview")
		}
		built = &config.RuntimeBuildOutput{ConfigJSON: raw}
		out.warn("Runtime configuration unavailable. Showing a static preview without compiled policy targets.")
	}
	var cfg routeConfig
	if json.Unmarshal([]byte(built.ConfigJSON), &cfg) != nil {
		return nil, errors.New("invalid compiled routing configuration")
	}
	if len(built.Warnings) > 0 {
		out.warn("The runtime builder reported warnings. Check the desktop configuration.")
	}
	for _, inbound := range cfg.Inbounds {
		if inbound.Type != "tun" {
			continue
		}
		md.Inbound = "tun-in"
		out.warn("Assuming TUN traffic. Explicit mixed proxy connections may differ.")
		for _, prefix := range inbound.Excludes {
			if prefix.Contains(md.Destination.Addr) {
				out.MatchSource, out.ResolvedOutbound, out.Matched = "bypass_lan", "direct", true
				return out, nil
			}
		}
	}
	target := cfg.Route.Final
	if !strings.EqualFold(s.OutboundMode, "RULE") {
		out.MatchSource, out.Matched = "mode", true
	}
	for index, row := range cfg.Route.Rules {
		action, _ := row["action"].(string)
		switch action {
		case "resolve", "sniff", "route-options":
			continue
		case "route", "", "hijack-dns", "reject":
		default:
			out.warn("A runtime action could not be evaluated.")
			continue
		}
		if row["ip_cidr"] != nil && !md.Destination.Addr.IsValid() {
			out.warn("Provide an IP to evaluate CIDR rules. No DNS lookup was performed.")
		}
		if row["process_name"] != nil || row["process_path"] != nil || row["process_path_regex"] != nil || row["type"] == "logical" {
			if md.ProcessInfo == nil {
				out.warn("Process-dependent rules may differ without process metadata.")
			}
		}
		hit, candidates, ok := matchCompiled(row, md)
		if !ok {
			out.warn("A runtime-only or unsupported condition was skipped. The result is conditional.")
			continue
		}
		if !hit {
			continue
		}
		if len(candidates) > 0 {
			out.RuleSetEvaluated = false
			out.warn("rule_set contents were not evaluated. Tags are candidates only and may take precedence over the result shown.")
			for _, tag := range candidates {
				safeTag := ruleSetLabel(tag)
				if !slices.Contains(out.MatchedRuleSet, safeTag) {
					out.MatchedRuleSet = append(out.MatchedRuleSet, safeTag)
				}
			}
			continue
		}
		target, _ = row["outbound"].(string)
		if action == "reject" {
			target = "block"
		}
		if action == "hijack-dns" {
			target = "hijack-dns"
		}
		out.Matched, out.MatchSource = true, "rule"
		if row["ip_is_private"] == true && target == "direct" {
			out.MatchSource = "bypass_lan"
		} else {
			out.MatchedRule = map[string]any{"compiledIndex": index, "action": action}
			if strings.EqualFold(s.OutboundMode, "RULE") {
				if original := sourceRule(row, rules, s); original != nil {
					out.MatchedRule = redactRule(*original)
					out.MatchedRule["compiledIndex"] = index
				}
			}
		}
		break
	}
	if target == "" {
		out.warn("The compiled route has no explicit final outbound.")
	}
	out.resolve(target, state.RuntimeGroups, built, cfg, md.Network)
	return out, nil
}

// Restrict the matcher to fields that work without a live router, network
// manager or process lookup. Unsupported constraints must never widen a rule.
func supported(row map[string]any, depth int) bool {
	if depth > 16 {
		return false
	}
	for key, v := range row {
		switch key {
		case "type", "mode", "invert", "network", "port", "port_range", "inbound", "protocol", "domain", "domain_suffix", "domain_keyword", "domain_regex", "ip_cidr", "ip_is_private", "process_name", "process_path", "process_path_regex", "action", "outbound", "no_drop", "method":
		case "rule_set":
			if depth > 0 {
				return false
			}
		case "rules":
			nested, ok := v.([]any)
			if !ok {
				return false
			}
			for _, child := range nested {
				sub, ok := child.(map[string]any)
				if !ok || !supported(sub, depth+1) {
					return false
				}
			}
		default:
			return false
		}
	}
	return true
}

func matchCompiled(row map[string]any, md *adapter.InboundContext) (matched bool, candidates []string, ok bool) {
	if !supported(row, 0) {
		return false, nil, false
	}
	raw, err := json.Marshal(row)
	if err != nil {
		return false, nil, false
	}
	var opts option.Rule
	ctx := context.Background()
	if singjson.UnmarshalContext(ctx, raw, &opts) != nil {
		return false, nil, false
	}
	candidates = opts.DefaultOptions.RuleSet
	opts.DefaultOptions.RuleSet = nil
	if len(candidates) > 0 && opts.DefaultOptions.Invert {
		return true, candidates, true
	}
	matcher, err := rule.NewRule(ctx, nil, opts, false)
	if err != nil {
		return false, nil, false
	}
	defer matcher.Close()
	md.ResetRuleCache()
	return matcher.Match(md), candidates, true
}

// The builder may rewrite a node or policy reference to a runtime tag.
func sourceRule(row map[string]any, rules []model.RoutingRule, s model.AppSettings) *model.RoutingRule {
	want, _ := json.Marshal(row)
	for i, r := range rules {
		if !r.Enabled || (!s.Tailscale.Enabled && strings.EqualFold(strings.TrimSpace(r.Outbound), config.TailscaleEndpointTag)) {
			continue
		}
		if target, ok := row["outbound"].(string); ok && !strings.EqualFold(r.Outbound, "block") {
			r.Outbound = target
		}
		for _, v := range config.BuildRouteRules(r, nil) {
			raw, _ := json.Marshal(v)
			if bytes.Equal(want, raw) {
				return &rules[i]
			}
		}
	}
	return nil
}

func (out *RouteExplanation) resolve(target string, groups []model.OutboundGroupSnapshot, built *config.RuntimeBuildOutput, cfg routeConfig, network string) {
	selections := map[string]string{}
	for _, ob := range cfg.Outbounds {
		switch ob.Type {
		case "selector":
			selection := built.DesiredSelections[ob.Tag]
			if selection == "" {
				selection = ob.Default
			}
			if selection == "" && len(ob.Outbounds) > 0 {
				selection = ob.Outbounds[0]
			}
			selections[ob.Tag] = selection
		case "urltest", "fallback":
			selections[ob.Tag] = ""
		}
	}
	for _, g := range groups {
		selections[g.Tag] = g.Selected
		if g.Tag == target && len(g.Chain) > 0 {
			if network == "udp" {
				out.warn("The live policy snapshot reflects TCP selection. UDP may use a different member.")
			}
			out.PolicyChain = append([]string{label(target)}, labels(g.Chain)...)
			out.ResolvedOutbound = label(g.Chain[len(g.Chain)-1])
			return
		}
	}
	seen := map[string]bool{}
	for {
		next, isGroup := selections[target]
		if !isGroup {
			break
		}
		if seen[target] {
			out.warn("Policy group cycle detected.")
			break
		}
		seen[target] = true
		out.PolicyChain = append(out.PolicyChain, label(target))
		if next == "" {
			out.warn("No live selection is available for a policy group.")
			break
		}
		target = next
	}
	if len(out.PolicyChain) > 0 && !seen[target] {
		out.PolicyChain = append(out.PolicyChain, label(target))
	}
	out.ResolvedOutbound = label(target)
}
