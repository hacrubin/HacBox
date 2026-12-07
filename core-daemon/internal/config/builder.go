package config

import (
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

func BuildRuntimeConfig(
	cfg model.ProxyConfig,
	settings model.AppSettings,
	rules []model.RoutingRule,
	ruleSetPaths map[string]string,
	selfExecPath string,
) (string, error) {
	isDirectOnly := strings.EqualFold(settings.OutboundMode, "DIRECT")
	if !isDirectOnly && cfg.Protocol == model.ProtocolCustom && strings.TrimSpace(cfg.RawSingBoxJson) != "" {
		return cfg.RawSingBoxJson, nil
	}

	var enabledRules []model.RoutingRule
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		for _, r := range rules {
			if r.Enabled {
				enabledRules = append(enabledRules, r)
			}
		}
	}

	blockQuicEnabled := false
	for _, r := range rules {
		if r.Enabled &&
			strings.EqualFold(r.Outbound, "block") &&
			strings.EqualFold(strings.TrimSpace(r.Network), "udp") &&
			containsToken(SplitTokens(r.Ports), "443") {
			blockQuicEnabled = true
			break
		}
	}

	activeRuleSetTags := make(map[string]bool)
	activeRuleSetOrder := make([]string, 0, len(ruleSetPaths))
	for _, r := range enabledRules {
		for _, tag := range SplitTokens(r.RuleSets) {
			if _, ok := ruleSetPaths[tag]; ok && !activeRuleSetTags[tag] {
				activeRuleSetTags[tag] = true
				activeRuleSetOrder = append(activeRuleSetOrder, tag)
			}
		}
	}

	isWireGuard := !isDirectOnly && cfg.Protocol == model.ProtocolWireGuard
	useFakeIp := settings.EnableFakeDns && settings.TunEnabled && !isDirectOnly
	hostIPv6 := HasHostGlobalIPv6()
	tunIPv6 := EffectiveTunIPv6(settings.Ipv6Mode, hostIPv6)
	directIPv6 := EffectiveDirectIPv6(settings.Ipv6Mode, hostIPv6)
	clientInbounds := runtimeClientInbounds(settings.TunEnabled)

	nodeDnsMap := map[string]string{}
	if !isDirectOnly && strings.TrimSpace(cfg.ServerDns) != "" && !isIpLiteral(cfg.Server) {
		nodeDnsMap["dns-node"] = strings.TrimSpace(cfg.ServerDns)
	}
	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)

	root := map[string]any{
		"log": map[string]any{
			"level":     "info",
			"timestamp": false,
		},
	}

	if useFakeIp || settings.TunEnabled {
		cacheFile := map[string]any{
			"enabled":   true,
			"store_dns": true,
		}
		if useFakeIp {
			cacheFile["store_fakeip"] = true
			cacheFile["store_rdrc"] = true
		}
		root["experimental"] = map[string]any{
			"cache_file": cacheFile,
		}
	}

	root["dns"] = buildDnsObjectWithOptions(
		settings,
		enabledRules,
		!isDirectOnly,
		false,
		activeRuleSetTags,
		nodeDnsMap,
		useFakeIp || blockQuicEnabled,
		settings.TunEnabled,
		"proxy",
		tunIPv6,
		directIPv6,
		clientInbounds,
	)

	inbounds := []any{}
	if settings.TunEnabled {
		addrs := []string{"172.19.0.1/30"}
		if tunIPv6 {
			addrs = append(addrs, "fdfe:dcba:9877::1/126")
		}
		mtu := clampInt(settings.TunMtu, 1280, 9000)
		stack := strings.TrimSpace(settings.TunStack)
		if stack == "" {
			stack = "gvisor"
		}
		tunObj := map[string]any{
			"type":         "tun",
			"tag":          "tun-in",
			"address":      addrs,
			"mtu":          mtu,
			"auto_route":   true,
			"strict_route": settings.StrictRoute,
			"stack":        stack,
			"udp_timeout":  "1m",
		}
		if runtime.GOOS == "windows" {
			tunObj["interface_name"] = "HacBoxTUN"
		}
		if settings.BypassLan {
			// Exclude private LAN CIDRs directly at OS route table layer without colliding with
			// 172.19.0.0/30 (TUN), 198.18.0.0/15 (FakeIPv4), fc00::/18 (FakeIPv6), or fdfe::/126 (TUN v6).
			excludes := []string{
				"10.0.0.0/8",
				"100.64.0.0/10",
				"169.254.0.0/16",
				"172.16.0.0/15",
				"172.18.0.0/16",
				"172.20.0.0/14",
				"172.24.0.0/13",
				"192.168.0.0/16",
				"224.0.0.0/4",
			}
			if tunIPv6 {
				excludes = append(excludes, "fe80::/10", "ff00::/8")
			}
			tunObj["route_exclude_address"] = excludes
		}
		inbounds = append(inbounds, tunObj)
	}

	listenAddr := "127.0.0.1"
	if settings.AllowLan {
		listenAddr = "0.0.0.0"
	}
	inbounds = append(inbounds, map[string]any{
		"type":        "mixed",
		"tag":         "mixed-in",
		"listen":      listenAddr,
		"listen_port": clampInt(settings.MixedPort, 1024, 65535),
	})
	root["inbounds"] = inbounds

	if isWireGuard {
		root["endpoints"] = []any{buildWireGuardEndpoint(cfg, "proxy")}
	}

	outbounds := []any{}
	if !isDirectOnly && !isWireGuard {
		var nodeDnsTag string
		for k := range nodeDnsMap {
			nodeDnsTag = k
			break
		}
		outbounds = append(outbounds, buildProxyOutbound(cfg, "proxy", nodeDnsTag, serverStrat))
	}
	directOb := map[string]any{
		"type": "direct",
		"tag":  "direct",
	}
	directStrat := domainStrategyValue(settings.DirectDnsStrategy)
	if directStrat == "" && !directIPv6 {
		directStrat = "ipv4_only"
	}
	if directStrat != "" {
		directOb["domain_resolver"] = map[string]any{
			"server":   "dns-direct",
			"strategy": directStrat,
		}
	} else {
		directOb["domain_resolver"] = "dns-direct"
	}
	outbounds = append(outbounds, directOb)
	root["outbounds"] = outbounds

	defaultResolverServer := "dns-direct"
	if isWireGuard && len(nodeDnsMap) > 0 {
		defaultResolverServer = "dns-node"
	}
	var defaultResolver any = defaultResolverServer
	if serverStrat != "" {
		defaultResolver = map[string]any{
			"server":   defaultResolverServer,
			"strategy": serverStrat,
		}
	}

	finalOutbound := "proxy"
	if isDirectOnly {
		finalOutbound = "direct"
	}

	routeRules := []any{
		map[string]any{
			"port":   []int{53},
			"action": "hijack-dns",
		},
	}
	if settings.SniffEnabled || settings.EnableFakeDns {
		routeRules = append(routeRules, map[string]any{"action": "sniff"})
	}
	routeRules = append(routeRules, map[string]any{
		"protocol": "dns",
		"action":   "hijack-dns",
	})
	if settings.ResolveDestination && !settings.EnableFakeDns {
		resolveRule := map[string]any{"action": "resolve"}
		rs := domainStrategyValue(settings.RemoteDnsStrategy)
		if rs == "" {
			rs = ipv6DnsStrategy(settings.Ipv6Mode)
		}
		if rs != "" {
			resolveRule["strategy"] = rs
		}
		routeRules = append(routeRules, resolveRule)
	}

	// Only bypass core's own outbound traffic on TUN inbound to prevent routing loops;
	// explicit connections sent by core to mixed-in (127.0.0.1) must follow proxy routing.
	if settings.TunEnabled {
		if selfRegex := buildSelfProcessRegex(selfExecPath); selfRegex != "" {
			routeRules = append(routeRules, map[string]any{
				"inbound":            []string{"tun-in"},
				"process_path_regex": []string{selfRegex},
				"action":             "route",
				"outbound":           "direct",
			})
		}
	}

	// Desktop Per-App Proxy rules (process_path_regex + process_name)
	if settings.PerAppEnabled && !isDirectOnly {
		routeRules = append(routeRules, buildPerAppRouteRules(settings)...)
	}

	if strings.EqualFold(settings.OutboundMode, "GLOBAL") && blockQuicEnabled {
		routeRules = append(routeRules, map[string]any{
			"port":    []int{443},
			"network": "udp",
			"action":  "reject",
			"no_drop": true,
		})
	}

	if !strings.EqualFold(settings.OutboundMode, "GLOBAL") {
		if settings.BypassLanInCore {
			routeRules = append(routeRules, map[string]any{
				"ip_is_private": true,
				"action":        "route",
				"outbound":      "direct",
			})
		}
		needDirectResolve := settings.EnableDnsRouting &&
			!strings.EqualFold(strings.TrimSpace(settings.DirectDns), "local") &&
			!(settings.ResolveDestination && !settings.EnableFakeDns)
		if strings.EqualFold(settings.OutboundMode, "RULE") {
			for _, r := range enabledRules {
				routeRules = append(routeRules, buildRouteRulesWithDirectResolve(r, activeRuleSetTags, directStrat, needDirectResolve)...)
			}
		} else if isDirectOnly && needDirectResolve && settings.BypassLanInCore {
			resolveRule := map[string]any{"action": "resolve"}
			if directStrat != "" {
				resolveRule["strategy"] = directStrat
			}
			routeRules = append(routeRules, resolveRule)
		}
	}

	routeObj := map[string]any{
		"auto_detect_interface":   true,
		"find_process":            true,
		"default_domain_resolver": defaultResolver,
		"final":                   finalOutbound,
		"rules":                   routeRules,
	}

	if len(activeRuleSetOrder) > 0 {
		rsArr := make([]any, 0, len(activeRuleSetOrder))
		for _, tag := range activeRuleSetOrder {
			rsArr = append(rsArr, map[string]any{
				"type":   "local",
				"tag":    tag,
				"format": "binary",
				"path":   ruleSetPaths[tag],
			})
		}
		routeObj["rule_set"] = rsArr
	}

	root["route"] = routeObj

	raw, err := json.MarshalIndent(root, "", "  ")
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func buildSelfProcessRegex(selfExecPath string) string {
	p := strings.TrimSpace(selfExecPath)
	if p == "" {
		if exe, err := os.Executable(); err == nil {
			p = exe
		}
	}
	if p == "" {
		return ""
	}
	if realP, err := filepath.EvalSymlinks(p); err == nil && realP != "" {
		p = realP
	}
	escaped := regexp.QuoteMeta(p)
	if runtime.GOOS == "windows" {
		return "(?i)^" + escaped + "$"
	}
	return "^" + escaped + "$"
}

func CompilePerAppEntryRegex(entry model.PerAppEntry) (regexPattern string, processName string) {
	pat := strings.TrimSpace(entry.Pattern)
	execPath := strings.TrimSpace(entry.ExecPath)
	switch entry.MatchMode {
	case model.MatchModeProcessName:
		if pat == "" && execPath != "" {
			pat = filepath.Base(execPath)
		}
		if pat == "" {
			return "", ""
		}
		if runtime.GOOS == "windows" {
			// Windows process_name in sing-box is case-sensitive; compile case-insensitive basename regex instead
			return `(?i)(^|[\\/])` + regexp.QuoteMeta(pat) + `$`, ""
		}
		return "", pat
	case model.MatchModeRegex:
		if pat == "" {
			return "", ""
		}
		if _, err := regexp.Compile(pat); err != nil {
			return "", ""
		}
		return pat, ""
	case model.MatchModeBundlePrefix:
		base := pat
		if base == "" {
			base = execPath
		}
		if idx := strings.Index(base, ".app"); idx > 0 {
			base = base[:idx+len(".app")]
		}
		base = strings.TrimRight(base, "/\\")
		if base == "" {
			return "", ""
		}
		return "^" + regexp.QuoteMeta(base) + "(/|$)", ""
	case model.MatchModeDirPrefix:
		dir := pat
		if dir == "" && execPath != "" {
			dir = filepath.Dir(execPath)
		}
		dir = strings.TrimRight(dir, "/\\")
		if dir == "" {
			return "", ""
		}
		if runtime.GOOS == "windows" {
			return "(?i)^" + regexp.QuoteMeta(dir) + `(\\|$)`, ""
		}
		return "^" + regexp.QuoteMeta(dir) + `(/|$)`, ""
	default: // exact_path
		target := pat
		if target == "" {
			target = execPath
		}
		if target == "" {
			return "", ""
		}
		if runtime.GOOS == "windows" {
			return "(?i)^" + regexp.QuoteMeta(target) + "$", ""
		}
		return "^" + regexp.QuoteMeta(target) + "$", ""
	}
}

func buildPerAppRouteRules(settings model.AppSettings) []any {
	var regexes []string
	var names []string
	seenRegex := make(map[string]bool)
	seenName := make(map[string]bool)

	for _, entry := range settings.PerAppEntries {
		if !entry.Enabled {
			continue
		}
		rx, pn := CompilePerAppEntryRegex(entry)
		if rx != "" && !seenRegex[rx] {
			seenRegex[rx] = true
			regexes = append(regexes, rx)
		}
		if pn != "" && !seenName[pn] {
			seenName[pn] = true
			names = append(names, pn)
		}
	}

	if settings.PerAppBypassMode {
		// Bypass selected apps: matched apps go direct immediately
		var out []any
		if len(regexes) > 0 {
			out = append(out, map[string]any{
				"process_path_regex": regexes,
				"action":             "route",
				"outbound":           "direct",
			})
		}
		if len(names) > 0 {
			out = append(out, map[string]any{
				"process_name": names,
				"action":       "route",
				"outbound":     "direct",
			})
		}
		return out
	}

	// Allowlist ("Proxy Selected Only") mode:
	// If zero apps are selected, route everything direct so nothing is unexpectedly proxied.
	if len(regexes) == 0 && len(names) == 0 {
		return []any{
			map[string]any{
				"network":  []string{"tcp", "udp"},
				"action":   "route",
				"outbound": "direct",
			},
		}
	}

	subRules := make([]any, 0, 2)
	if len(regexes) > 0 {
		subRules = append(subRules, map[string]any{"process_path_regex": regexes})
	}
	if len(names) > 0 {
		subRules = append(subRules, map[string]any{"process_name": names})
	}

	// Logical NOT(selected apps) -> direct; selected apps fall through to subsequent routing/proxy rules!
	return []any{
		map[string]any{
			"type":     "logical",
			"mode":     "or",
			"rules":    subRules,
			"invert":   true,
			"action":   "route",
			"outbound": "direct",
		},
	}
}

func BuildUrlTestConfig(cfg model.ProxyConfig, settings model.AppSettings) (string, error) {
	return BuildBatchUrlTestConfig([]model.ProxyProfile{{ID: 1, Config: cfg}}, settings)
}

func BuildBatchUrlTestConfig(profiles []model.ProxyProfile, settings model.AppSettings) (string, error) {
	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)
	extraNodeDns := map[string]string{}
	dnsIdx := 0
	dnsByURL := map[string]string{}
	var endpoints []any
	var outbounds []any

	for _, p := range profiles {
		tag := fmt.Sprintf("node-%d", p.ID)
		c := p.Config
		if c.Protocol == model.ProtocolCustom {
			continue
		}
		var nodeDnsTag string
		if strings.TrimSpace(c.ServerDns) != "" && !isIpLiteral(c.Server) {
			if existing, ok := dnsByURL[c.ServerDns]; ok {
				nodeDnsTag = existing
			} else {
				nodeDnsTag = fmt.Sprintf("dns-node-%d", dnsIdx)
				dnsIdx++
				dnsByURL[c.ServerDns] = nodeDnsTag
				extraNodeDns[nodeDnsTag] = c.ServerDns
			}
		}
		if c.Protocol == model.ProtocolWireGuard {
			endpoints = append(endpoints, buildWireGuardEndpoint(c, tag))
		} else {
			outbounds = append(outbounds, buildProxyOutbound(c, tag, nodeDnsTag, serverStrat))
		}
	}
	outbounds = append(outbounds, map[string]any{
		"type": "direct",
		"tag":  "direct",
	})

	defaultRes := any("dns-direct")
	if serverStrat != "" {
		defaultRes = map[string]any{
			"server":   "dns-direct",
			"strategy": serverStrat,
		}
	}

	root := map[string]any{
		"log": map[string]any{
			"level":     "error",
			"timestamp": false,
		},
		"dns": buildDnsObject(settings, nil, false, true, nil, extraNodeDns, false, false),
		"outbounds": outbounds,
		"route": map[string]any{
			"auto_detect_interface":   false,
			"default_domain_resolver": defaultRes,
			"final":                   "direct",
		},
	}
	if len(endpoints) > 0 {
		root["endpoints"] = endpoints
	}

	raw, err := json.Marshal(root)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func buildDnsObject(
	settings model.AppSettings,
	rules []model.RoutingRule,
	includeRemote bool,
	preferDualStack bool,
	availableRuleSets map[string]bool,
	extraNodeDnsServers map[string]string,
	suppressHttpsSvcb bool,
	enableOptimistic bool,
) map[string]any {
	return buildDnsObjectWithDetour(
		settings,
		rules,
		includeRemote,
		preferDualStack,
		availableRuleSets,
		extraNodeDnsServers,
		suppressHttpsSvcb,
		enableOptimistic,
		"proxy",
	)
}

func runtimeClientInbounds(tunEnabled bool) []string {
	if tunEnabled {
		return []string{"tun-in", "mixed-in"}
	}
	return []string{"mixed-in"}
}

func buildDnsObjectWithDetour(
	settings model.AppSettings,
	rules []model.RoutingRule,
	includeRemote bool,
	preferDualStack bool,
	availableRuleSets map[string]bool,
	extraNodeDnsServers map[string]string,
	suppressHttpsSvcb bool,
	enableOptimistic bool,
	proxyDetourTag string,
) map[string]any {
	ipv6Enabled := !strings.EqualFold(settings.Ipv6Mode, "DISABLE")
	return buildDnsObjectWithOptions(
		settings,
		rules,
		includeRemote,
		preferDualStack,
		availableRuleSets,
		extraNodeDnsServers,
		suppressHttpsSvcb,
		enableOptimistic,
		proxyDetourTag,
		ipv6Enabled,
		ipv6Enabled,
		nil,
	)
}

func buildDnsObjectWithOptions(
	settings model.AppSettings,
	rules []model.RoutingRule,
	includeRemote bool,
	preferDualStack bool,
	availableRuleSets map[string]bool,
	extraNodeDnsServers map[string]string,
	suppressHttpsSvcb bool,
	enableOptimistic bool,
	proxyDetourTag string,
	tunIPv6 bool,
	directIPv6 bool,
	clientInbounds []string,
) map[string]any {
	if strings.TrimSpace(proxyDetourTag) == "" {
		proxyDetourTag = "proxy"
	}
	useFakeIp := includeRemote &&
		settings.EnableFakeDns &&
		settings.TunEnabled &&
		!strings.EqualFold(settings.OutboundMode, "DIRECT")

	servers := []any{}
	if includeRemote {
		servers = append(servers, parseDnsServer(settings.RemoteDns, "dns-remote", proxyDetourTag, "dns-local"))
	}
	servers = append(servers, parseDnsServer(settings.DirectDns, "dns-direct", "", "dns-local"))
	for tag, serverURL := range extraNodeDnsServers {
		servers = append(servers, parseDnsServer(serverURL, tag, "", "dns-direct"))
	}
	servers = append(servers, map[string]any{
		"type": "local",
		"tag":  "dns-local",
	})
	if useFakeIp {
		fakeIpV6 := strings.EqualFold(settings.Ipv6Mode, "PREFER") || strings.EqualFold(settings.Ipv6Mode, "ONLY")
		fip := map[string]any{
			"type":        "fakeip",
			"tag":         "dns-fakeip",
			"inet4_range": "198.18.0.0/15",
		}
		if fakeIpV6 {
			fip["inet6_range"] = "fc00::/18"
		}
		servers = append(servers, fip)
	}

	queryTypes := []string{"A"}
	if tunIPv6 {
		queryTypes = append(queryTypes, "AAAA")
	}
	directEvalQueryTypes := []string{"A"}
	if directIPv6 {
		directEvalQueryTypes = append(directEvalQueryTypes, "AAAA")
	}

	dnsRules := []any{}
	addClientQuerySuppression := func(qTypes, ruleSets, domains, suffixes, keywords []string) {
		if len(clientInbounds) == 0 || len(qTypes) == 0 {
			return
		}
		obj := map[string]any{
			"inbound":    clientInbounds,
			"query_type": qTypes,
			"action":     "predefined",
			"rcode":      "NOERROR",
		}
		if len(ruleSets) > 0 {
			obj["rule_set"] = ruleSets
		}
		if len(domains) > 0 {
			obj["domain"] = domains
		}
		if len(suffixes) > 0 {
			obj["domain_suffix"] = suffixes
		}
		if len(keywords) > 0 {
			obj["domain_keyword"] = keywords
		}
		dnsRules = append(dnsRules, obj)
	}
	addHttpsSvcbSuppression := func(ruleSets, domains, suffixes, keywords []string) {
		obj := map[string]any{
			"query_type": []string{"HTTPS", "SVCB"},
			"action":     "predefined",
			"rcode":      "NOERROR",
		}
		if len(ruleSets) > 0 {
			obj["rule_set"] = ruleSets
		}
		if len(domains) > 0 {
			obj["domain"] = domains
		}
		if len(suffixes) > 0 {
			obj["domain_suffix"] = suffixes
		}
		if len(keywords) > 0 {
			obj["domain_keyword"] = keywords
		}
		dnsRules = append(dnsRules, obj)
	}

	directIsLocal := strings.EqualFold(strings.TrimSpace(settings.DirectDns), "local")
	appendDirectDnsRules := func(matchers map[string]any, preferLocalAnyIP bool) {
		cloneMatchers := func() map[string]any {
			m := make(map[string]any, len(matchers)+4)
			for mk, mv := range matchers {
				m[mk] = mv
			}
			return m
		}
		if !directIsLocal && (preferLocalAnyIP || settings.BypassLanInCore) {
			evalRule := cloneMatchers()
			evalRule["query_type"] = directEvalQueryTypes
			evalRule["action"] = "evaluate"
			evalRule["server"] = "dns-local"
			if preferLocalAnyIP {
				evalRule["timeout"] = "1s"
			} else {
				evalRule["timeout"] = "500ms"
			}
			dnsRules = append(dnsRules, evalRule)

			respMatch := map[string]any{
				"match_response": true,
			}
			if preferLocalAnyIP {
				respMatch["response_rcode"] = "NOERROR"
				respMatch["ip_accept_any"] = true
			} else {
				respMatch["ip_is_private"] = true
			}
			if len(matchers) > 0 {
				dnsRules = append(dnsRules, map[string]any{
					"type": "logical",
					"mode": "and",
					"rules": []any{
						cloneMatchers(),
						respMatch,
					},
					"action": "respond",
				})
			} else {
				respMatch["action"] = "respond"
				dnsRules = append(dnsRules, respMatch)
			}
		}
		if len(matchers) > 0 {
			fallback := cloneMatchers()
			fallback["server"] = "dns-direct"
			dnsRules = append(dnsRules, fallback)
		}
	}

	if includeRemote {
		if !tunIPv6 && len(clientInbounds) > 0 {
			addClientQuerySuppression([]string{"AAAA"}, nil, nil, nil, nil)
		}
		isRuleMode := settings.EnableDnsRouting && strings.EqualFold(settings.OutboundMode, "RULE")
		if isRuleMode {
			for _, r := range rules {
				if !r.Enabled {
					continue
				}
				isBlock := strings.EqualFold(r.Outbound, "block")
				isDirect := strings.EqualFold(r.Outbound, "direct")
				netLow := strings.ToLower(strings.TrimSpace(r.Network))
				hasPortOrNet := len(SplitTokens(r.Ports)) > 0 || netLow == "tcp" || netLow == "udp"

				var domainRuleSets []string
				for _, tag := range SplitTokens(r.RuleSets) {
					if availableRuleSets[tag] && !strings.HasPrefix(strings.ToLower(tag), "geoip-") {
						domainRuleSets = append(domainRuleSets, tag)
					}
				}
				d := SplitTokens(r.Domains)
				s := SplitTokens(r.DomainSuffixes)
				k := SplitTokens(r.DomainKeywords)

				if isBlock {
					if !hasPortOrNet {
						if len(domainRuleSets) > 0 {
							dnsRules = append(dnsRules, map[string]any{
								"rule_set": domainRuleSets,
								"action":   "predefined",
								"rcode":    "NOERROR",
							})
						}
						if len(d) > 0 || len(s) > 0 || len(k) > 0 {
							item := map[string]any{
								"action": "predefined",
								"rcode":  "NOERROR",
							}
							if len(d) > 0 {
								item["domain"] = d
							}
							if len(s) > 0 {
								item["domain_suffix"] = s
							}
							if len(k) > 0 {
								item["domain_keyword"] = k
							}
							dnsRules = append(dnsRules, item)
						}
					}
					continue
				}

				targetServer := "dns-remote"
				if isDirect {
					targetServer = "dns-direct"
				} else if useFakeIp {
					targetServer = "dns-fakeip"
				}
				isUserManualDirect := isDirect &&
					r.OriginGroupId == 0 &&
					len(domainRuleSets) == 0 &&
					!hasPortOrNet

				if len(domainRuleSets) > 0 {
					if !isDirect && suppressHttpsSvcb {
						addHttpsSvcbSuppression(domainRuleSets, nil, nil, nil)
					} else if isDirect && !directIPv6 {
						qTypes := []string{"HTTPS", "SVCB"}
						if tunIPv6 {
							qTypes = []string{"AAAA", "HTTPS", "SVCB"}
						}
						addClientQuerySuppression(qTypes, domainRuleSets, nil, nil, nil)
					}
					if isDirect {
						appendDirectDnsRules(map[string]any{"rule_set": domainRuleSets}, false)
					} else {
						item := map[string]any{
							"rule_set": domainRuleSets,
							"server":   targetServer,
						}
						if targetServer == "dns-fakeip" {
							item["query_type"] = queryTypes
						}
						dnsRules = append(dnsRules, item)
					}
				}

				if len(d) > 0 || len(s) > 0 || len(k) > 0 {
					if !isDirect && suppressHttpsSvcb {
						addHttpsSvcbSuppression(nil, d, s, k)
					} else if isDirect && !directIPv6 {
						qTypes := []string{"HTTPS", "SVCB"}
						if tunIPv6 {
							qTypes = []string{"AAAA", "HTTPS", "SVCB"}
						}
						addClientQuerySuppression(qTypes, nil, d, s, k)
					}
					matchers := map[string]any{}
					if len(d) > 0 {
						matchers["domain"] = d
					}
					if len(s) > 0 {
						matchers["domain_suffix"] = s
					}
					if len(k) > 0 {
						matchers["domain_keyword"] = k
					}
					if isDirect {
						appendDirectDnsRules(matchers, isUserManualDirect)
					} else {
						matchers["server"] = targetServer
						if targetServer == "dns-fakeip" {
							matchers["query_type"] = queryTypes
						}
						dnsRules = append(dnsRules, matchers)
					}
				}
			}

			// Evaluate unlisted/gray domains via dns-direct (2s cap) and keep real IP if private or geoip-cn
			hasGeoIpCn := availableRuleSets["geoip-cn"]
			matchPrivate := settings.BypassLanInCore
			if hasGeoIpCn || matchPrivate {
				dnsRules = append(dnsRules, map[string]any{
					"query_type": directEvalQueryTypes,
					"action":     "evaluate",
					"server":     "dns-direct",
					"timeout":    "2s",
				})
				if matchPrivate {
					dnsRules = append(dnsRules, map[string]any{
						"match_response": true,
						"ip_is_private":  true,
						"action":         "respond",
					})
				}
				if hasGeoIpCn {
					dnsRules = append(dnsRules, map[string]any{
						"match_response": true,
						"rule_set":       []string{"geoip-cn"},
						"action":         "respond",
					})
				}
				if directIPv6 {
					dnsRules = append(dnsRules, map[string]any{
						"type": "logical",
						"mode": "and",
						"rules": []any{
							map[string]any{"query_type": []string{"AAAA"}},
							map[string]any{"match_response": true, "response_rcode": "NOERROR"},
							map[string]any{"match_response": true, "ip_accept_any": true, "invert": true},
						},
						"action": "respond",
					})
				}
			}
		}

		if suppressHttpsSvcb {
			addHttpsSvcbSuppression(nil, nil, nil, nil)
		}
		if useFakeIp {
			dnsRules = append(dnsRules, map[string]any{
				"query_type": queryTypes,
				"server":     "dns-fakeip",
			})
		}
	} else {
		if !directIPv6 && len(clientInbounds) > 0 {
			addClientQuerySuppression([]string{"AAAA", "HTTPS", "SVCB"}, nil, nil, nil, nil)
		}
		if !directIsLocal && settings.BypassLanInCore {
			appendDirectDnsRules(nil, false)
		}
	}

	finalServer := "dns-remote"
	if !includeRemote || strings.EqualFold(settings.OutboundMode, "DIRECT") {
		finalServer = "dns-direct"
	}

	globalStrategy := ipv6DnsStrategy(settings.Ipv6Mode)
	if !includeRemote && preferDualStack {
		globalStrategy = "prefer_ipv4"
	} else if strings.EqualFold(settings.OutboundMode, "DIRECT") {
		if ds := domainStrategyValue(settings.DirectDnsStrategy); ds != "" {
			globalStrategy = ds
		}
	} else if includeRemote {
		if rs := domainStrategyValue(settings.RemoteDnsStrategy); rs != "" {
			globalStrategy = rs
		}
	}

	dnsObj := map[string]any{
		"servers":  servers,
		"final":    finalServer,
		"strategy": globalStrategy,
	}
	if len(dnsRules) > 0 {
		dnsObj["rules"] = dnsRules
	}
	if includeRemote {
		dnsObj["reverse_mapping"] = true
	}
	if enableOptimistic {
		dnsObj["optimistic"] = true
	}
	return dnsObj
}

func parseDnsServer(raw, tag, detour, bootstrapResolver string) map[string]any {
	value := strings.TrimSpace(raw)
	if value == "" {
		value = "https://223.5.5.5/dns-query"
	}
	obj := map[string]any{"tag": tag}
	lower := strings.ToLower(value)
	serverHost := ""
	switch {
	case lower == "local":
		obj["type"] = "local"
	case strings.HasPrefix(lower, "https://"):
		u, _ := url.Parse(value)
		serverHost = "1.1.1.1"
		port := 443
		path := "/dns-query"
		if u != nil {
			if u.Hostname() != "" {
				serverHost = u.Hostname()
			}
			if p, err := strconv.Atoi(u.Port()); err == nil && p > 0 {
				port = p
			}
			if u.EscapedPath() != "" {
				path = u.EscapedPath()
			}
		}
		obj["type"] = "https"
		obj["server"] = serverHost
		obj["server_port"] = port
		obj["path"] = path
	case strings.HasPrefix(lower, "tls://"):
		u, _ := url.Parse(value)
		serverHost = "1.1.1.1"
		port := 853
		if u != nil {
			if u.Hostname() != "" {
				serverHost = u.Hostname()
			}
			if p, err := strconv.Atoi(u.Port()); err == nil && p > 0 {
				port = p
			}
		}
		obj["type"] = "tls"
		obj["server"] = serverHost
		obj["server_port"] = port
	case strings.HasPrefix(lower, "tcp://"):
		u, _ := url.Parse(value)
		serverHost = "8.8.8.8"
		obj["type"] = "tcp"
		if u != nil {
			if u.Hostname() != "" {
				serverHost = u.Hostname()
			}
			if p, err := strconv.Atoi(u.Port()); err == nil && p > 0 {
				obj["server_port"] = p
			}
		}
		obj["server"] = serverHost
	default:
		clean := strings.TrimPrefix(value, "udp://")
		clean, _, _ = strings.Cut(clean, "/")
		host, portStr, hasPort := strings.Cut(clean, ":")
		if strings.TrimSpace(host) == "" {
			host = "223.5.5.5"
		}
		serverHost = strings.TrimSpace(host)
		obj["type"] = "udp"
		obj["server"] = serverHost
		if hasPort {
			if p, err := strconv.Atoi(portStr); err == nil && p > 0 {
				obj["server_port"] = p
			}
		}
	}
	if serverHost != "" && !isIpLiteral(serverHost) && tag != "dns-local" {
		obj["domain_resolver"] = bootstrapResolver
	}
	if detour != "" {
		obj["detour"] = detour
	}
	return obj
}

func buildWireGuardEndpoint(c model.ProxyConfig, tag string) map[string]any {
	addrs := c.WgLocalAddresses
	if len(addrs) == 0 {
		addrs = []string{"10.0.0.2/32"}
	}
	peer := map[string]any{
		"address":     c.Server,
		"port":        c.ServerPort,
		"public_key":  c.WgPeerPublicKey,
		"allowed_ips": []string{"0.0.0.0/0", "::/0"},
	}
	if c.WgPreSharedKey != "" {
		peer["pre_shared_key"] = c.WgPreSharedKey
	}
	if len(c.WgReserved) == 3 {
		peer["reserved"] = c.WgReserved
	}
	return map[string]any{
		"type":        "wireguard",
		"tag":         tag,
		"mtu":         clampInt(c.WgMtu, 1280, 1500),
		"address":     addrs,
		"private_key": c.WgPrivateKey,
		"peers":       []any{peer},
	}
}

func buildProxyOutbound(c model.ProxyConfig, tag, domainResolverTag, domainResolverStrategy string) map[string]any {
	ob := map[string]any{"tag": tag}
	if domainResolverTag != "" {
		if domainResolverStrategy != "" {
			ob["domain_resolver"] = map[string]any{
				"server":   domainResolverTag,
				"strategy": domainResolverStrategy,
			}
		} else {
			ob["domain_resolver"] = domainResolverTag
		}
	}

	switch c.Protocol {
	case model.ProtocolVLESS:
		ob["type"] = "vless"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		ob["uuid"] = c.UUID
		if c.Flow != "" {
			ob["flow"] = c.Flow
		}
		if c.PacketEncoding != "" {
			ob["packet_encoding"] = c.PacketEncoding
		}
		putTlsIfEnabled(ob, c, false)
		putTransportIfNeeded(ob, c)
	case model.ProtocolVMESS:
		ob["type"] = "vmess"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		ob["uuid"] = c.UUID
		sec := c.Security
		if sec == "" {
			sec = "auto"
		}
		ob["security"] = sec
		ob["alter_id"] = c.AlterID
		putTlsIfEnabled(ob, c, false)
		putTransportIfNeeded(ob, c)
	case model.ProtocolShadowsocks:
		ob["type"] = "shadowsocks"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		m := c.Method
		if m == "" {
			m = "aes-256-gcm"
		}
		ob["method"] = m
		ob["password"] = c.Password
		if c.Plugin != "" {
			ob["plugin"] = c.Plugin
			if c.PluginOpts != "" {
				ob["plugin_opts"] = c.PluginOpts
			}
		}
	case model.ProtocolTrojan:
		ob["type"] = "trojan"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		ob["password"] = c.Password
		putTlsIfEnabled(ob, c, true)
		putTransportIfNeeded(ob, c)
	case model.ProtocolHysteria2, model.ProtocolHysteria, model.ProtocolAnyTLS, model.ProtocolShadowTLS, model.ProtocolSSH, model.ProtocolSnell:
		return topology.BuildProxyOutbound(toTopologyConfig(c), string(c.Protocol), tag, domainResolverTag, domainResolverStrategy, "")
	case model.ProtocolTUIC:
		ob["type"] = "tuic"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		ob["uuid"] = c.UUID
		ob["password"] = c.Password
		cc := c.CongestionControl
		if cc == "" {
			cc = "bbr"
		}
		ob["congestion_control"] = cc
		rm := c.UdpRelayMode
		if rm == "" {
			rm = "native"
		}
		ob["udp_relay_mode"] = rm
		if c.ZeroRttHandshake {
			ob["zero_rtt_handshake"] = true
		}
		putTlsIfEnabled(ob, c, true)
	case model.ProtocolSOCKS5:
		ob["type"] = "socks"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		ob["version"] = "5"
		if c.Username != "" {
			ob["username"] = c.Username
		}
		if c.Password != "" {
			ob["password"] = c.Password
		}
	case model.ProtocolHTTP:
		ob["type"] = "http"
		ob["server"] = c.Server
		ob["server_port"] = c.ServerPort
		if c.Username != "" {
			ob["username"] = c.Username
		}
		if c.Password != "" {
			ob["password"] = c.Password
		}
		putTlsIfEnabled(ob, c, false)
	default:
		ob["type"] = "direct"
	}
	return ob
}

func putTlsIfEnabled(ob map[string]any, c model.ProxyConfig, forceTls bool) {
	if !forceTls && !c.TlsEnabled && !c.RealityEnabled {
		return
	}
	tlsObj := map[string]any{"enabled": true}
	sni := strings.TrimSpace(c.Sni)
	if sni == "" {
		sni = c.Server
	}
	if sni != "" {
		tlsObj["server_name"] = sni
	}
	if c.AllowInsecure {
		tlsObj["insecure"] = true
	}
	if len(c.Alpn) > 0 {
		tlsObj["alpn"] = c.Alpn
	}
	fp := strings.TrimSpace(c.UtlsFingerprint)
	if fp == "" && c.RealityEnabled {
		fp = "chrome"
	}
	if fp != "" {
		tlsObj["utls"] = map[string]any{
			"enabled":     true,
			"fingerprint": fp,
		}
	}
	if c.RealityEnabled && c.RealityPublicKey != "" {
		realObj := map[string]any{
			"enabled":    true,
			"public_key": c.RealityPublicKey,
		}
		if c.RealityShortId != "" {
			realObj["short_id"] = c.RealityShortId
		}
		tlsObj["reality"] = realObj
	}
	ob["tls"] = tlsObj
}

func putTransportIfNeeded(ob map[string]any, c model.ProxyConfig) {
	switch strings.ToLower(strings.TrimSpace(c.Transport)) {
	case "ws":
		tr := map[string]any{"type": "ws"}
		if c.TransportPath != "" {
			tr["path"] = c.TransportPath
		}
		if c.TransportHost != "" {
			tr["headers"] = map[string]any{"Host": c.TransportHost}
		}
		ob["transport"] = tr
	case "grpc":
		tr := map[string]any{"type": "grpc"}
		if c.GrpcServiceName != "" {
			tr["service_name"] = c.GrpcServiceName
		}
		ob["transport"] = tr
	case "http", "h2":
		tr := map[string]any{"type": "http"}
		if c.TransportPath != "" {
			tr["path"] = c.TransportPath
		}
		if c.TransportHost != "" {
			tr["host"] = []string{c.TransportHost}
		}
		ob["transport"] = tr
	case "httpupgrade":
		tr := map[string]any{"type": "httpupgrade"}
		if c.TransportPath != "" {
			tr["path"] = c.TransportPath
		}
		if c.TransportHost != "" {
			tr["host"] = c.TransportHost
		}
		ob["transport"] = tr
	}
}

func buildRouteRules(r model.RoutingRule, availableRuleSets map[string]bool) []any {
	return buildRouteRulesWithDirectResolve(r, availableRuleSets, "", false)
}

// buildRouteRulesWithDirectResolve emits route rules for r, interleaving a pre-route `resolve`
// action (without a hardcoded `server`) immediately before each direct-bound domain/rule-set route
// rule so connections arriving as hostnames (e.g. HTTP/SOCKS5 mixed-in System Proxy) run through
// `dns.rules` (enabling local split-horizon DNS for campus/intranet hosts) once and only once.
func buildRouteRulesWithDirectResolve(
	r model.RoutingRule,
	availableRuleSets map[string]bool,
	directStrategy string,
	emitDirectResolve bool,
) []any {
	domains := SplitTokens(r.Domains)
	suffixes := SplitTokens(r.DomainSuffixes)
	keywords := SplitTokens(r.DomainKeywords)
	cidrs := SplitTokens(r.IpCidrs)
	var ruleSets []string
	var domainRuleSets []string
	for _, tag := range SplitTokens(r.RuleSets) {
		if availableRuleSets[tag] {
			ruleSets = append(ruleSets, tag)
			if !strings.HasPrefix(strings.ToLower(tag), "geoip-") {
				domainRuleSets = append(domainRuleSets, tag)
			}
		}
	}
	var ports []int
	for _, p := range SplitTokens(r.Ports) {
		if n, err := strconv.Atoi(p); err == nil && n > 0 && n <= 65535 {
			ports = append(ports, n)
		}
	}
	procNames := SplitTokens(r.ProcessNames)
	procPaths := SplitTokens(r.ProcessPaths)
	procRegexes := SplitTokens(r.ProcessPathRegexes)
	netType := strings.ToLower(strings.TrimSpace(r.Network))

	hasManualDomains := len(domains) > 0 || len(suffixes) > 0 || len(keywords) > 0
	hasManual := hasManualDomains || len(cidrs) > 0
	hasRS := len(ruleSets) > 0
	hasFilters := len(ports) > 0 || len(procNames) > 0 || len(procPaths) > 0 || len(procRegexes) > 0 || netType == "tcp" || netType == "udp"
	if !hasManual && !hasRS && !hasFilters {
		return nil
	}

	isDirect := strings.EqualFold(strings.TrimSpace(r.Outbound), "direct")
	applyFilters := func(obj map[string]any) {
		if len(ports) > 0 {
			obj["port"] = ports
		}
		if len(procNames) > 0 {
			obj["process_name"] = procNames
		}
		if len(procPaths) > 0 {
			obj["process_path"] = procPaths
		}
		if len(procRegexes) > 0 {
			obj["process_path_regex"] = procRegexes
		}
		if netType == "tcp" || netType == "udp" {
			obj["network"] = netType
		}
	}
	applyCommon := func(obj map[string]any) {
		applyFilters(obj)
		if strings.EqualFold(r.Outbound, "block") {
			obj["action"] = "reject"
			obj["no_drop"] = true
		} else {
			obj["action"] = "route"
			ob := strings.TrimSpace(r.Outbound)
			if ob == "" {
				ob = "direct"
			}
			obj["outbound"] = ob
		}
	}
	applyResolve := func(obj map[string]any) {
		applyFilters(obj)
		obj["action"] = "resolve"
		if directStrategy != "" {
			obj["strategy"] = directStrategy
		}
	}

	var out []any
	if hasRS {
		if emitDirectResolve && isDirect && len(domainRuleSets) > 0 {
			resObj := map[string]any{"rule_set": domainRuleSets}
			applyResolve(resObj)
			out = append(out, resObj)
		}
		obj := map[string]any{"rule_set": ruleSets}
		applyCommon(obj)
		out = append(out, obj)
	}
	if hasManual {
		if emitDirectResolve && isDirect && hasManualDomains {
			resObj := map[string]any{}
			if len(domains) > 0 {
				resObj["domain"] = domains
			}
			if len(suffixes) > 0 {
				resObj["domain_suffix"] = suffixes
			}
			if len(keywords) > 0 {
				resObj["domain_keyword"] = keywords
			}
			applyResolve(resObj)
			out = append(out, resObj)
		}
		obj := map[string]any{}
		if len(domains) > 0 {
			obj["domain"] = domains
		}
		if len(suffixes) > 0 {
			obj["domain_suffix"] = suffixes
		}
		if len(keywords) > 0 {
			obj["domain_keyword"] = keywords
		}
		if len(cidrs) > 0 {
			obj["ip_cidr"] = cidrs
		}
		applyCommon(obj)
		out = append(out, obj)
	}
	if !hasRS && !hasManual && hasFilters {
		obj := map[string]any{}
		applyCommon(obj)
		out = append(out, obj)
	}
	return out
}

func SplitTokens(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	parts := strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == '\n' || r == '\r' || r == ';'
	})
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if t := strings.TrimSpace(p); t != "" {
			out = append(out, t)
		}
	}
	return out
}

func containsToken(tokens []string, target string) bool {
	for _, t := range tokens {
		if t == target {
			return true
		}
	}
	return false
}

func domainStrategyValue(opt string) string {
	switch strings.ToUpper(strings.TrimSpace(opt)) {
	case "PREFER_IPV4":
		return "prefer_ipv4"
	case "PREFER_IPV6":
		return "prefer_ipv6"
	case "IPV4_ONLY":
		return "ipv4_only"
	case "IPV6_ONLY":
		return "ipv6_only"
	default:
		return ""
	}
}

func ipv6DnsStrategy(mode string) string {
	switch strings.ToUpper(strings.TrimSpace(mode)) {
	case "DISABLE":
		return "ipv4_only"
	case "PREFER":
		return "prefer_ipv6"
	case "ONLY":
		return "ipv6_only"
	default:
		return "prefer_ipv4"
	}
}

func isIpLiteral(host string) bool {
	h := strings.Trim(strings.TrimSpace(host), "[]")
	if h == "" {
		return false
	}
	if strings.Contains(h, ":") {
		for _, r := range h {
			if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F') || r == ':' || r == '.') {
				return false
			}
		}
		return true
	}
	parts := strings.Split(h, ".")
	if len(parts) != 4 {
		return false
	}
	for _, p := range parts {
		n, err := strconv.Atoi(p)
		if err != nil || n < 0 || n > 255 {
			return false
		}
	}
	return true
}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}
