package config

import (
	"encoding/json"
	"fmt"
	"maps"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"sort"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/appbundle"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

const (
	tunIPv4Address = "172.19.0.1/30"
	tunIPv6Address = "fdfe:dcba:9877::1/126"
)

func buildLogObject(settings model.AppSettings) map[string]any {
	level := model.NormalizeCoreLogLevel(settings.CoreLogLevel)
	if level == "disabled" {
		return map[string]any{
			"disabled": true,
		}
	}
	return map[string]any{
		"level":     level,
		"timestamp": false,
	}
}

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

	if settings.Tailscale.Enabled {
		if err := ValidateTailscaleConfig(settings.Tailscale); err != nil {
			return "", err
		}
	}

	var enabledRules []model.RoutingRule
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		for _, r := range rules {
			if !r.Enabled {
				continue
			}
			if strings.EqualFold(strings.TrimSpace(r.Outbound), TailscaleEndpointTag) && !settings.Tailscale.Enabled {
				continue
			}
			r = NormalizeRule(r)
			if !validRuleFilters(r) {
				return "", fmt.Errorf("invalid port or network in rule %q", r.Name)
			}
			enabledRules = append(enabledRules, r)
		}
	}

	blockQuicEnabled := false
	for _, r := range rules {
		if isGlobalQuicBlockRule(r) {
			blockQuicEnabled = true
			break
		}
	}

	normalizedPaths := make(map[string]string, len(ruleSetPaths))
	for k, v := range ruleSetPaths {
		normalizedPaths[strings.ToLower(strings.TrimSpace(k))] = v
	}
	activeRuleSetTags := make(map[string]bool)
	activeRuleSetOrder := make([]string, 0, len(normalizedPaths))
	for _, r := range enabledRules {
		for _, rawTag := range SplitTokens(r.RuleSets) {
			tag := strings.ToLower(strings.TrimSpace(rawTag))
			if _, ok := normalizedPaths[tag]; ok && !activeRuleSetTags[tag] {
				activeRuleSetTags[tag] = true
				activeRuleSetOrder = append(activeRuleSetOrder, tag)
			}
		}
	}

	isWireGuard := !isDirectOnly && cfg.Protocol == model.ProtocolWireGuard
	isOpenVPN := !isDirectOnly && cfg.Protocol == model.ProtocolOpenVPN
	isOpenConnect := !isDirectOnly && cfg.Protocol == model.ProtocolOpenConnect
	isEndpoint := isWireGuard || isOpenVPN || isOpenConnect
	useFakeIp := settings.EnableFakeDns && settings.TunEnabled && !isDirectOnly
	hostIPv6 := HasHostGlobalIPv6()
	tunIPv6 := EffectiveTunIPv6(settings.Ipv6Mode, hostIPv6)
	directIPv6 := EffectiveDirectIPv6(settings.Ipv6Mode, hostIPv6)
	clientInbounds := runtimeClientInbounds(settings.TunEnabled)

	nodeDnsMap := map[string][]string{}
	if !isDirectOnly && strings.TrimSpace(cfg.ServerDns) != "" && !isIpLiteral(cfg.Server) {
		nodeDnsMap["dns-node"] = topology.NodeDNSResolvers(cfg.ServerDns, cfg.ServerDnsFallbacks)
	}
	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)

	root := map[string]any{
		"log": buildLogObject(settings),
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
		settings.Tailscale.Enabled,
	)

	inbounds := []any{}
	if settings.TunEnabled {
		addrs := []string{tunIPv4Address}
		if tunIPv6 {
			addrs = append(addrs, tunIPv6Address)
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
		if ifName := defaultTunInterfaceName(); ifName != "" {
			tunObj["interface_name"] = ifName
		}
		if settings.BypassLan {
			// Exclude private LAN CIDRs directly at OS route table layer without colliding with
			// the TUN addresses, 198.18.0.0/15 (FakeIPv4), or fc00::/18 (FakeIPv6).
			// Keep 100.64.0.0/10 routed into TUN when Tailscale is enabled so peer CGNAT IPs work.
			excludes := []string{
				"10.0.0.0/8",
			}
			if !settings.Tailscale.Enabled {
				excludes = append(excludes, "100.64.0.0/10")
			}
			excludes = append(excludes,
				"169.254.0.0/16",
				"172.16.0.0/15",
				"172.18.0.0/16",
				"172.20.0.0/14",
				"172.24.0.0/13",
				"192.168.0.0/16",
				"224.0.0.0/4",
			)
			if tunIPv6 {
				excludes = append(excludes, "fe80::/10", "ff00::/8")
			}
			tunObj["route_exclude_address"] = append(excludes, extraBypassCIDRs(settings, tunIPv6)...)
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

	var endpoints []any
	if isWireGuard {
		endpoints = append(endpoints, buildWireGuardEndpoint(cfg, "proxy"))
	} else if isOpenConnect {
		endpoints = append(endpoints, topology.BuildOpenConnectEndpoint(cfg.TopologyConfig(), "proxy", ""))
	} else if isOpenVPN {
		endpoints = append(endpoints, buildOpenVPNEndpoint(cfg, "proxy"))
	}
	if settings.Tailscale.Enabled {
		tsDetour := ""
		if !isDirectOnly {
			tsDetour = "proxy"
		}
		tsEp, err := BuildTailscaleEndpoint(settings.Tailscale, tsDetour)
		if err != nil {
			return "", err
		}
		endpoints = append(endpoints, tsEp)
	}
	if len(endpoints) > 0 {
		root["endpoints"] = endpoints
	}

	outbounds := []any{}
	if !isDirectOnly && !isEndpoint {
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
	if isEndpoint && len(nodeDnsMap) > 0 {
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
	if isDirectOnly || (strings.EqualFold(settings.OutboundMode, "RULE") && strings.EqualFold(settings.ResolvedDefaultOutbound, "direct")) {
		finalOutbound = "direct"
	}
	if strings.EqualFold(settings.OutboundMode, "RULE") {
		if _, err := validateRuleSetDependencies(enabledRules, activeRuleSetTags, finalOutbound, "proxy", nil); err != nil {
			return "", err
		}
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

	if settings.Tailscale.Enabled {
		routeRules = append(routeRules, buildTailscaleRouteRules(TailscaleEndpointTag)...)
	}

	// Desktop Per-App Proxy rules (process_path_regex + process_name)
	if settings.TunEnabled && settings.PerAppEnabled && !isDirectOnly {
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
		localSuffixes := mixedLocalSuffixes(settings)
		if strings.EqualFold(settings.OutboundMode, "RULE") {
			for _, r := range enabledRules {
				routeRules = append(routeRules, buildRouteRulesWithDirectResolve(r, activeRuleSetTags, directStrat, needDirectResolve, localSuffixes)...)
			}
			if strings.EqualFold(settings.ResolvedDefaultOutbound, "direct") && len(localSuffixes) > 0 {
				routeRules = append(routeRules, localResolve(localSuffixes))
			}
		} else if isDirectOnly && needDirectResolve && settings.BypassLanInCore {
			// The DNS router already sends local suffixes to dns-local.
			resolveRule := map[string]any{"action": "resolve"}
			if directStrat != "" {
				resolveRule["strategy"] = directStrat
			}
			routeRules = append(routeRules, resolveRule)
		} else if isDirectOnly && len(localSuffixes) > 0 {
			routeRules = append(routeRules, localResolve(localSuffixes))
		}
	}

	if strings.EqualFold(settings.OutboundMode, "RULE") && settings.ResolvedDefaultOutbound == "block" {
		routeRules = append(routeRules, map[string]any{"action": "reject", "no_drop": true})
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
			rsPath := normalizedPaths[tag]
			rsFormat := "binary"
			if strings.HasSuffix(strings.ToLower(rsPath), ".json") {
				rsFormat = "source"
			}
			rsArr = append(rsArr, map[string]any{
				"type":   "local",
				"tag":    tag,
				"format": rsFormat,
				"path":   rsPath,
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

func defaultTunInterfaceName() string {
	switch runtime.GOOS {
	case "windows":
		return "HacBoxTUN"
	case "linux":
		return "hacbox0"
	default:
		// On macOS the system assigns an available utun number at open time.
		return ""
	}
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
		base = appbundle.MacBundleRoot(base)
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

	if len(regexes) == 0 && len(names) == 0 {
		// The bypass and allow lists are independent. An empty slot has no effect.
		return nil
	}

	selected := make([]any, 0, 2)
	if len(regexes) > 0 {
		selected = append(selected, map[string]any{"process_path_regex": regexes})
	}
	if len(names) > 0 {
		selected = append(selected, map[string]any{"process_name": names})
	}

	// Keep the inbound outside the inversion so explicit mixed-in requests
	// always follow the normal route, even with TUN and system proxy both on.
	return []any{map[string]any{
		"type": "logical",
		"mode": "and",
		"rules": []any{
			map[string]any{"inbound": []string{"tun-in"}},
			map[string]any{
				"type":   "logical",
				"mode":   "or",
				"rules":  selected,
				"invert": !settings.PerAppBypassMode,
			},
		},
		"action":   "route",
		"outbound": "direct",
	}}
}

func BuildUrlTestConfig(cfg model.ProxyConfig, settings model.AppSettings) (string, error) {
	return BuildBatchUrlTestConfig([]model.ProxyProfile{{ID: 1, Config: cfg}}, settings)
}

func BuildBatchUrlTestConfig(profiles []model.ProxyProfile, settings model.AppSettings) (string, error) {
	serverStrat := domainStrategyValue(settings.ServerDomainStrategy)
	extraNodeDns := map[string][]string{}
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
		if servers := topology.NodeDNSResolvers(c.ServerDns, c.ServerDnsFallbacks); len(servers) > 0 && !isIpLiteral(c.Server) {
			dnsAddr := strings.Join(servers, "\x00")
			if existing, ok := dnsByURL[dnsAddr]; ok {
				nodeDnsTag = existing
			} else {
				nodeDnsTag = fmt.Sprintf("dns-node-%d", dnsIdx)
				dnsIdx++
				dnsByURL[dnsAddr] = nodeDnsTag
				extraNodeDns[nodeDnsTag] = servers
			}
		}
		if c.Protocol == model.ProtocolWireGuard || c.Protocol == model.ProtocolOpenVPN || c.Protocol == model.ProtocolOpenConnect {
			var ep map[string]any
			if c.Protocol == model.ProtocolWireGuard {
				ep = buildWireGuardEndpoint(c, tag)
			} else if c.Protocol == model.ProtocolOpenConnect {
				ep = topology.BuildOpenConnectEndpoint(c.TopologyConfig(), tag, "")
			} else {
				ep = buildOpenVPNEndpoint(c, tag)
			}
			if nodeDnsTag != "" {
				if serverStrat != "" {
					ep["domain_resolver"] = map[string]any{
						"server":   nodeDnsTag,
						"strategy": serverStrat,
					}
				} else {
					ep["domain_resolver"] = nodeDnsTag
				}
			}
			endpoints = append(endpoints, ep)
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
		"dns":       buildDnsObject(settings, nil, false, false, nil, extraNodeDns, false, false),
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
	extraNodeDnsServers map[string][]string,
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
	extraNodeDnsServers map[string][]string,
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
		false,
	)
}

func buildDnsObjectWithOptions(
	settings model.AppSettings,
	rules []model.RoutingRule,
	includeRemote bool,
	preferDualStack bool,
	availableRuleSets map[string]bool,
	extraNodeDnsServers map[string][]string,
	suppressHttpsSvcb bool,
	enableOptimistic bool,
	proxyDetourTag string,
	tunIPv6 bool,
	directIPv6 bool,
	clientInbounds []string,
	includeTailscale bool,
) map[string]any {
	tsEpTag := ""
	tsDnsTag := ""
	if includeTailscale {
		tsEpTag = TailscaleEndpointTag
		tsDnsTag = TailscaleDNSTag
	}
	return buildDnsObjectWithTailscaleTags(
		settings,
		rules,
		includeRemote,
		preferDualStack,
		availableRuleSets,
		extraNodeDnsServers,
		suppressHttpsSvcb,
		enableOptimistic,
		proxyDetourTag,
		tunIPv6,
		directIPv6,
		clientInbounds,
		tsEpTag,
		tsDnsTag,
	)
}

func buildDnsObjectWithTailscaleTags(
	settings model.AppSettings,
	rules []model.RoutingRule,
	includeRemote bool,
	preferDualStack bool,
	availableRuleSets map[string]bool,
	extraNodeDnsServers map[string][]string,
	suppressHttpsSvcb bool,
	enableOptimistic bool,
	proxyDetourTag string,
	tunIPv6 bool,
	directIPv6 bool,
	clientInbounds []string,
	tailscaleEndpointTag string,
	tailscaleDnsTag string,
) map[string]any {
	includeTailscale := strings.TrimSpace(tailscaleEndpointTag) != ""
	if includeTailscale && strings.TrimSpace(tailscaleDnsTag) == "" {
		tailscaleDnsTag = TailscaleDNSTag
	}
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
	if len(extraNodeDnsServers) > 0 {
		extraTags := make([]string, 0, len(extraNodeDnsServers))
		for tag := range extraNodeDnsServers {
			extraTags = append(extraTags, tag)
		}
		sort.Strings(extraTags)
		for _, tag := range extraTags {
			addresses := extraNodeDnsServers[tag]
			if len(addresses) == 0 {
				continue
			}
			if len(addresses) == 1 {
				servers = append(servers, parseDnsServer(addresses[0], tag, "", "dns-direct"))
				continue
			}
			var members []string
			for i, address := range addresses {
				member := fmt.Sprintf("%s-doh-%d", tag, i)
				members = append(members, member)
				servers = append(servers, parseDnsServer(address, member, "", "dns-direct"))
			}
			servers = append(servers, map[string]any{
				"type":    "hacbox-doh-fallback",
				"tag":     tag,
				"servers": members,
			})
		}
	}
	servers = append(servers, map[string]any{
		"type": "local",
		"tag":  "dns-local",
	})
	if includeTailscale {
		servers = append(servers, TailscaleDNSServerWithTags(tailscaleDnsTag, tailscaleEndpointTag))
	}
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

	addLocalSuffixes := func() {
		if suffixes := SplitTokens(settings.LocalDnsDomainSuffixes); len(suffixes) > 0 && !strings.EqualFold(settings.OutboundMode, "GLOBAL") {
			dnsRules = append(dnsRules, map[string]any{"domain_suffix": suffixes, "action": "route", "server": "dns-local"})
		}
	}
	if includeRemote {
		if !tunIPv6 && len(clientInbounds) > 0 {
			addClientQuerySuppression([]string{"AAAA"}, nil, nil, nil, nil)
		}
		addLocalSuffixes()
		if includeTailscale {
			dnsRules = append(dnsRules, TailscaleDNSRuleWithTag(tailscaleDnsTag))
		}
		isRuleMode := settings.EnableDnsRouting && strings.EqualFold(settings.OutboundMode, "RULE")
		if isRuleMode {
			for _, r := range rules {
				// DNS lacks socket metadata. Preserve the order of the remaining DNS rules.
				if !r.Enabled || scopedRoute(r) {
					continue
				}
				isBlock := strings.EqualFold(r.Outbound, "block")
				isDirect := strings.EqualFold(r.Outbound, "direct")

				var domainRuleSets []string
				for _, rawTag := range SplitTokens(r.RuleSets) {
					tag := strings.ToLower(strings.TrimSpace(rawTag))
					if availableRuleSets[tag] && !strings.HasPrefix(tag, "geoip-") {
						domainRuleSets = append(domainRuleSets, tag)
					}
				}
				d := SplitTokens(r.Domains)
				s := SplitTokens(r.DomainSuffixes)
				k := SplitTokens(r.DomainKeywords)
				rx := RuleExpressions(r.DomainRegexes)

				if isBlock {
					if len(domainRuleSets) > 0 {
						dnsRules = append(dnsRules, map[string]any{
							"rule_set": domainRuleSets,
							"action":   "predefined",
							"rcode":    "NOERROR",
						})
					}
					if len(d) > 0 || len(s) > 0 || len(k) > 0 || len(rx) > 0 {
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
						if len(rx) > 0 {
							item["domain_regex"] = rx
						}
						dnsRules = append(dnsRules, item)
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
					len(SplitTokens(r.RuleSets)) == 0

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

				if len(d) > 0 || len(s) > 0 || len(k) > 0 || len(rx) > 0 {
					if !isDirect && suppressHttpsSvcb {
						if len(d) > 0 || len(s) > 0 || len(k) > 0 {
							addHttpsSvcbSuppression(nil, d, s, k)
						}
					} else if isDirect && !directIPv6 {
						if len(d) > 0 || len(s) > 0 || len(k) > 0 {
							qTypes := []string{"HTTPS", "SVCB"}
							if tunIPv6 {
								qTypes = []string{"AAAA", "HTTPS", "SVCB"}
							}
							addClientQuerySuppression(qTypes, nil, d, s, k)
						}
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
					if len(rx) > 0 {
						matchers["domain_regex"] = rx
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
		addLocalSuffixes()
		if includeTailscale {
			dnsRules = append(dnsRules, TailscaleDNSRuleWithTag(tailscaleDnsTag))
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
	} else {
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
	value, _, _ := strings.Cut(strings.TrimSpace(raw), "#")
	value = strings.TrimSpace(value)
	if value == "" {
		value = "https://223.5.5.5/dns-query"
	}
	obj := map[string]any{"tag": tag}
	lower := strings.ToLower(value)
	serverHost := ""
	switch {
	case lower == "local":
		obj["type"] = "local"
	case strings.HasPrefix(lower, "https://"), strings.HasPrefix(lower, "h3://"):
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
			if ep := u.EscapedPath(); ep != "" {
				path = ep
			}
			if u.RawQuery != "" {
				path += "?" + u.RawQuery
			}
		}
		if strings.HasPrefix(lower, "h3://") {
			obj["type"] = "h3"
		} else {
			obj["type"] = "https"
		}
		obj["server"] = serverHost
		obj["server_port"] = port
		obj["path"] = path
	case strings.HasPrefix(lower, "quic://"):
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
		obj["type"] = "quic"
		obj["server"] = serverHost
		obj["server_port"] = port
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
		var host, portStr string
		var hasPort bool
		if strings.HasPrefix(clean, "[") {
			if end := strings.Index(clean, "]"); end > 1 {
				host = clean[1:end]
				rest := clean[end+1:]
				if strings.HasPrefix(rest, ":") {
					portStr = rest[1:]
					hasPort = true
				}
			}
		} else if strings.Count(clean, ":") == 1 {
			host, portStr, hasPort = strings.Cut(clean, ":")
		} else {
			host = clean
		}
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
	if serverHost != "" && !isIpLiteral(serverHost) && tag != "dns-local" && detour == "" {
		obj["domain_resolver"] = bootstrapResolver
	}
	if detour != "" {
		obj["detour"] = detour
	}
	return obj
}

func buildWireGuardEndpoint(c model.ProxyConfig, tag string) map[string]any {
	return topology.BuildWireGuardEndpoint(c.TopologyConfig(), tag, "")
}

func buildOpenVPNEndpoint(c model.ProxyConfig, tag string) map[string]any {
	return topology.BuildOpenVPNEndpoint(c.TopologyConfig(), tag, "")
}

func buildProxyOutbound(c model.ProxyConfig, tag, domainResolverTag, domainResolverStrategy string) map[string]any {
	return topology.BuildProxyOutbound(c.TopologyConfig(), string(c.Protocol), tag, domainResolverTag, domainResolverStrategy, "")
}

// BuildRouteRules returns terminal route actions, excluding any DNS pre-resolution steps.
func BuildRouteRules(r model.RoutingRule, availableRuleSets map[string]bool) []any {
	return buildRouteRulesWithDirectResolve(NormalizeRule(r), availableRuleSets, "", false, nil)
}

// Resolve matching direct domains before the terminal route so mixed-in can
// use DNS rules. With DNS routing disabled, resolve only explicit local suffixes.
func buildRouteRulesWithDirectResolve(
	r model.RoutingRule,
	availableRuleSets map[string]bool,
	directStrategy string,
	emitDirectResolve bool,
	localSuffixes []string,
) []any {
	if isAndroidOnlyPackageRule(r) || !validRuleFilters(r) {
		return nil
	}
	domains := SplitTokens(r.Domains)
	suffixes := SplitTokens(r.DomainSuffixes)
	keywords := SplitTokens(r.DomainKeywords)
	domainRegexes := RuleExpressions(r.DomainRegexes)
	cidrs := SplitTokens(r.IpCidrs)
	requestedRuleSets := SplitTokens(r.RuleSets)
	var ruleSets []string
	var domainRuleSets []string
	for _, rawTag := range requestedRuleSets {
		tag := strings.ToLower(strings.TrimSpace(rawTag))
		if tag == "geoip-private" || availableRuleSets[tag] {
			ruleSets = append(ruleSets, tag)
			if !strings.HasPrefix(tag, "geoip-") {
				domainRuleSets = append(domainRuleSets, tag)
			}
		}
	}
	ports, portRanges := ParseRulePorts(r.Ports)
	procNames := SplitTokens(r.ProcessNames)
	procPaths := SplitTokens(r.ProcessPaths)
	procRegexes := RuleExpressions(r.ProcessPathRegexes)
	netType := strings.ToLower(strings.TrimSpace(r.Network))

	hasManualDomains := len(domains) > 0 || len(suffixes) > 0 || len(keywords) > 0 || len(domainRegexes) > 0
	hasManual := hasManualDomains || len(cidrs) > 0
	hasRS := len(ruleSets) > 0
	if r.Invert && len(requestedRuleSets) != len(ruleSets) {
		return nil
	}
	hasFilters := len(ports) > 0 || len(portRanges) > 0 || len(procNames) > 0 || len(procPaths) > 0 || len(procRegexes) > 0 || netType != "" || len(SplitTokens(r.SourceIpCidrs)) > 0 || len(SplitTokens(r.Protocols)) > 0
	if !hasManual && !hasRS && !hasFilters {
		return nil
	}

	isDirect := strings.EqualFold(strings.TrimSpace(r.Outbound), "direct")
	applyFilters := func(obj map[string]any) {
		if len(ports) > 0 {
			obj["port"] = ports
		}
		if len(portRanges) > 0 {
			obj["port_range"] = portRanges
		}
		// Different process fields are ANDed by sing-box. Only convert a
		// single field to an OR list of case-insensitive Windows patterns.
		if runtime.GOOS == "windows" && len(procRegexes) == 0 && (len(procNames) == 0 || len(procPaths) == 0) {
			// sing-box process_name and process_path matching are case-sensitive on Windows.
			// Compile process_name and process_path into case-insensitive process_path_regex
			// entries so GUI routing rules match reliably regardless of NTFS or user casing.
			if len(procNames) > 0 || len(procPaths) > 0 {
				var mergedRx []string
				seenRx := make(map[string]bool, len(procNames)+len(procPaths)+len(procRegexes))
				addRx := func(pat string) {
					if pat != "" && !seenRx[pat] {
						seenRx[pat] = true
						mergedRx = append(mergedRx, pat)
					}
				}
				for _, name := range procNames {
					addRx(`(?i)(^|[\\/])` + regexp.QuoteMeta(name) + `$`)
				}
				for _, p := range procPaths {
					addRx(`(?i)^` + regexp.QuoteMeta(p) + `$`)
				}
				if len(mergedRx) > 0 {
					obj["process_path_regex"] = mergedRx
				}
			}
		} else {
			if len(procNames) > 0 {
				obj["process_name"] = procNames
			}
			if len(procPaths) > 0 {
				obj["process_path"] = procPaths
			}
			if len(procRegexes) > 0 {
				obj["process_path_regex"] = procRegexes
			}
		}
		if nets := SplitTokens(netType); len(nets) > 1 {
			obj["network"] = nets
		} else if len(nets) == 1 {
			obj["network"] = nets[0]
		}
		if r.Invert {
			obj["invert"] = true
		}
		if protocols := SplitTokens(r.Protocols); len(protocols) > 0 {
			obj["protocol"] = protocols
		}
		if src := SplitTokens(r.SourceIpCidrs); len(src) > 0 {
			obj["source_ip_cidr"] = src
		}
	}
	applyCommon := func(obj map[string]any) {
		applyFilters(obj)
		if strings.EqualFold(r.Outbound, "block") || strings.TrimSpace(r.Outbound) == "" {
			obj["action"] = "reject"
			obj["no_drop"] = true
		} else {
			obj["action"] = "route"
			obj["outbound"] = strings.TrimSpace(r.Outbound)
		}
	}
	// A scoped direct rule resolves via its explicit direct resolver. Only
	// local suffixes need a separate DNS action, guarded by the same match.
	emitDirectResolve = emitDirectResolve && !scopedRoute(r)
	var out []any
	add := func(obj map[string]any, domain bool) {
		applyCommon(obj)
		if isDirect && (emitDirectResolve && domain || len(localSuffixes) > 0) {
			match := maps.Clone(obj)
			delete(match, "action")
			delete(match, "outbound")
			if !emitDirectResolve || !domain {
				match = map[string]any{"type": "logical", "mode": "and", "rules": []any{
					match, map[string]any{"inbound": "mixed-in", "domain_suffix": localSuffixes},
				}, "server": "dns-local"}
			}
			match["action"] = "resolve"
			if directStrategy != "" {
				match["strategy"] = directStrategy
			}
			out = append(out, match)
		}
		out = append(out, obj)
	}
	hasPrivate := slices.Contains(ruleSets, "geoip-private")
	if hasPrivate {
		ruleSets = slices.DeleteFunc(ruleSets, func(t string) bool { return t == "geoip-private" })
	}
	if hasRS && !r.Invert {
		if hasPrivate {
			add(map[string]any{"ip_is_private": true}, false)
		}
		if len(ruleSets) > 0 {
			add(map[string]any{"rule_set": ruleSets}, len(domainRuleSets) > 0)
		}
	}
	if hasManual || (hasRS && r.Invert) {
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
		if len(domainRegexes) > 0 {
			obj["domain_regex"] = domainRegexes
		}
		if len(cidrs) > 0 {
			obj["ip_cidr"] = cidrs
		}
		// Keep all inverted destinations in one matcher, including native private IPs.
		if hasRS && r.Invert {
			if hasPrivate {
				obj["ip_is_private"] = true
			}
			if len(ruleSets) > 0 {
				obj["rule_set"] = ruleSets
			}
		}
		add(obj, hasManualDomains)
	}
	// Never silently drop missing rule_set constraints and emit a broadened filters-only rule
	// (e.g. process_name + missing rule_set must NOT become process_name-only direct).
	if len(requestedRuleSets) == 0 && !hasRS && !hasManual && hasFilters {
		add(map[string]any{}, false)
	}
	return out
}

func resolveEffectiveRuleOutbound(rawOutbound string, outboundMap map[string]string, primaryTag string) string {
	trimmed := strings.TrimSpace(rawOutbound)
	if trimmed == "" || strings.EqualFold(trimmed, "direct") {
		return "direct"
	}
	if strings.EqualFold(trimmed, "block") {
		return "block"
	}
	if outboundMap != nil {
		if mapped, ok := outboundMap[trimmed]; ok && mapped != "" {
			return mapped
		}
	}
	if strings.EqualFold(trimmed, "proxy") {
		if primaryTag != "" {
			return primaryTag
		}
		return "proxy"
	}
	return trimmed
}

// isGlobalQuicBlockRule returns true only for an unconstrained global UDP:443 block rule,
// ensuring app-specific, process-specific, domain-specific, or IP-specific UDP:443 block rules
// are never widened into a global QUIC block in GLOBAL mode.
func isGlobalQuicBlockRule(r model.RoutingRule) bool {
	return r.Enabled && !r.Invert && r.Protocols == "" && r.SourceIpCidrs == "" &&
		strings.EqualFold(r.Outbound, "block") &&
		strings.EqualFold(strings.TrimSpace(r.Network), "udp") &&
		containsToken(SplitTokens(r.Ports), "443") &&
		len(SplitTokens(r.Domains)) == 0 &&
		len(SplitTokens(r.DomainSuffixes)) == 0 &&
		len(SplitTokens(r.DomainKeywords)) == 0 &&
		len(RuleExpressions(r.DomainRegexes)) == 0 &&
		len(SplitTokens(r.IpCidrs)) == 0 &&
		len(SplitTokens(r.RuleSets)) == 0 &&
		len(SplitTokens(r.Packages)) == 0 &&
		len(SplitTokens(r.ProcessNames)) == 0 &&
		len(SplitTokens(r.ProcessPaths)) == 0 &&
		len(RuleExpressions(r.ProcessPathRegexes)) == 0
}

// ParseRulePorts splits a rule's Ports string into single TCP/UDP ports (1..65535)
// and canonical sing-box port ranges ("start:end", accepting both "-" and ":").
func ParseRulePorts(raw string) (ports []int, portRanges []string) {
	for _, tok := range SplitTokens(raw) {
		if n, err := strconv.Atoi(tok); err == nil && n > 0 && n <= 65535 {
			ports = append(ports, n)
			continue
		}
		sep := "-"
		if strings.Contains(tok, ":") && !strings.Contains(tok, "-") {
			sep = ":"
		}
		if loStr, hiStr, ok := strings.Cut(tok, sep); ok {
			if sep == ":" && loStr == "" {
				loStr = "0"
			}
			if sep == ":" && hiStr == "" {
				hiStr = "65535"
			}
			lo, err1 := strconv.Atoi(strings.TrimSpace(loStr))
			hi, err2 := strconv.Atoi(strings.TrimSpace(hiStr))
			if err1 == nil && err2 == nil && lo >= 0 && hi <= 65535 && lo <= hi && (lo > 0 || sep == ":") {
				if lo == hi {
					ports = append(ports, lo)
				} else {
					portRanges = append(portRanges, fmt.Sprintf("%d:%d", lo, hi))
				}
			}
		}
	}
	return ports, portRanges
}

// isAndroidOnlyPackageRule reports whether a synced rule constrains Android packages without
// any desktop process matcher; desktop cannot enforce Android package names, so applying its
// other fields alone would silently broaden the rule.
func isAndroidOnlyPackageRule(r model.RoutingRule) bool {
	return len(SplitTokens(r.Packages)) > 0 &&
		len(SplitTokens(r.ProcessNames)) == 0 &&
		len(SplitTokens(r.ProcessPaths)) == 0 &&
		len(RuleExpressions(r.ProcessPathRegexes)) == 0
}

func parsedPortIntervals(raw string) [][2]int {
	ports, ranges := ParseRulePorts(raw)
	if len(ports) == 0 && len(ranges) == 0 {
		return nil
	}
	out := make([][2]int, 0, len(ports)+len(ranges))
	for _, p := range ports {
		out = append(out, [2]int{p, p})
	}
	for _, rng := range ranges {
		if loStr, hiStr, ok := strings.Cut(rng, ":"); ok {
			lo, err1 := strconv.Atoi(loStr)
			hi, err2 := strconv.Atoi(hiStr)
			if err1 == nil && err2 == nil {
				out = append(out, [2]int{lo, hi})
			}
		}
	}
	return out
}

func portIntervalsOverlap(a, b [][2]int) bool {
	for _, ia := range a {
		for _, ib := range b {
			if ia[0] <= ib[1] && ib[0] <= ia[1] {
				return true
			}
		}
	}
	return false
}

func tokenSetLower(raw string) map[string]struct{} {
	tokens := SplitTokens(raw)
	if len(tokens) == 0 {
		return nil
	}
	out := make(map[string]struct{}, len(tokens))
	for _, t := range tokens {
		out[strings.ToLower(t)] = struct{}{}
	}
	return out
}

func setsIntersect[T comparable](a, b map[T]struct{}) bool {
	for k := range a {
		if _, ok := b[k]; ok {
			return true
		}
	}
	return false
}

// rulesCanOverlap conservatively checks whether traffic matched by a could also match a later rule b.
// Provably disjoint constraints (mutually exclusive TCP vs UDP, disjoint explicit port sets, or
// disjoint explicit process-name sets) return false; all other cases conservatively return true.
func rulesCanOverlap(a, b model.RoutingRule) bool {
	if a.Invert || b.Invert {
		return true
	}
	netA := strings.ToLower(strings.TrimSpace(a.Network))
	netB := strings.ToLower(strings.TrimSpace(b.Network))
	if (netA == "tcp" || netA == "udp") && (netB == "tcp" || netB == "udp") && netA != netB {
		return false
	}
	portsA := parsedPortIntervals(a.Ports)
	portsB := parsedPortIntervals(b.Ports)
	if len(portsA) > 0 && len(portsB) > 0 && !portIntervalsOverlap(portsA, portsB) {
		return false
	}
	if len(SplitTokens(a.ProcessPaths)) == 0 && len(SplitTokens(a.ProcessPathRegexes)) == 0 &&
		len(SplitTokens(b.ProcessPaths)) == 0 && len(SplitTokens(b.ProcessPathRegexes)) == 0 {
		procA := tokenSetLower(a.ProcessNames)
		procB := tokenSetLower(b.ProcessNames)
		if len(procA) > 0 && len(procB) > 0 && !setsIntersect(procA, procB) {
			return false
		}
	}
	return true
}

// validateRuleSetDependencies validates missing rule-set tags referenced by enabled rules.
// Whenever skipping an enabled non-direct rule (proxy, block, or policy group) can alter its
// effective outbound — either because finalOutbound differs OR because a lower-priority active
// rule that can overlap its traffic would capture it with a different outbound — reject the
// candidate config so traffic can never silently leak or bypass policy.
func validateRuleSetDependencies(
	enabledRules []model.RoutingRule,
	availableRuleSets map[string]bool,
	finalOutbound string,
	primaryTag string,
	outboundMap map[string]string,
) ([]string, error) {
	finalOut := resolveEffectiveRuleOutbound(finalOutbound, outboundMap, primaryTag)
	var warnings []string
	for i, r := range enabledRules {
		if !r.Enabled || isAndroidOnlyPackageRule(r) {
			continue
		}
		requested := SplitTokens(r.RuleSets)
		if len(requested) == 0 {
			continue
		}
		var missing []string
		seenMissing := make(map[string]bool)
		for _, rawTag := range requested {
			tag := strings.ToLower(strings.TrimSpace(rawTag))
			if tag == "" || tag == "geoip-private" || availableRuleSets[tag] || seenMissing[tag] {
				continue
			}
			seenMissing[tag] = true
			missing = append(missing, tag)
		}
		if len(missing) == 0 {
			continue
		}
		label := strings.TrimSpace(r.Name)
		if label == "" {
			label = fmt.Sprintf("#%d", r.ID)
		}
		ruleOut := resolveEffectiveRuleOutbound(r.Outbound, outboundMap, primaryTag)
		if !strings.EqualFold(ruleOut, "direct") {
			canAlterOutbound := !strings.EqualFold(ruleOut, finalOut)
			if !canAlterOutbound {
				for j := i + 1; j < len(enabledRules); j++ {
					later := enabledRules[j]
					if !later.Enabled || isAndroidOnlyPackageRule(later) {
						continue
					}
					laterOut := resolveEffectiveRuleOutbound(later.Outbound, outboundMap, primaryTag)
					if strings.EqualFold(laterOut, ruleOut) {
						continue
					}
					if !rulesCanOverlap(r, later) {
						continue
					}
					if len(BuildRouteRules(later, availableRuleSets)) > 0 {
						canAlterOutbound = true
						break
					}
				}
			}
			if canAlterOutbound {
				return nil, &MissingRuleSetsError{Tags: missing, Rule: label}
			}
		}
		warnings = append(warnings, fmt.Sprintf("rule %q skipped missing rule-set(s): %s", label, strings.Join(missing, ", ")))
	}
	return warnings, nil
}

// MissingRuleSetsError distinguishes downloadable dependencies from other build failures.
type MissingRuleSetsError struct {
	Tags []string
	Rule string
}

func (e *MissingRuleSetsError) Error() string {
	return fmt.Sprintf("missing required rule-set(s) [%s] for rule %q; download the rule-set or disable the rule", strings.Join(e.Tags, ", "), e.Rule)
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

func extraBypassCIDRs(settings model.AppSettings, v6 bool) []string {
	var out []string
	for _, token := range SplitTokens(settings.BypassLanCidrs) {
		p, err := netip.ParsePrefix(token)
		if err != nil || p.Bits() == 0 || p.Addr().Is6() && !v6 {
			continue
		}
		reserved := false
		for _, prefix := range []string{tunIPv4Address, tunIPv6Address, "198.18.0.0/15", "fc00::/18", "100.64.0.0/10", "fd7a:115c:a1e0::/48"} {
			if p.Overlaps(netip.MustParsePrefix(prefix)) {
				reserved = true
				break
			}
		}
		if !reserved {
			out = append(out, p.Masked().String())
		}
	}
	return out
}

func localResolve(suffixes []string) map[string]any {
	return map[string]any{"inbound": "mixed-in", "domain_suffix": suffixes, "action": "resolve", "server": "dns-local"}
}

func mixedLocalSuffixes(s model.AppSettings) []string {
	if (s.ResolveDestination && !s.EnableFakeDns) || strings.EqualFold(s.DirectDns, "local") {
		return nil
	}
	return SplitTokens(s.LocalDnsDomainSuffixes)
}
