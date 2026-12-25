package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.ServiceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI

internal class MissingRuleSetsException(message: String) : IllegalStateException(message)

internal fun ruleSetPathsForValidation(
    paths: Map<String, String>,
    deferred: Set<String>,
): Map<String, String?> = buildMap {
    deferred.forEach { put(it.trim().lowercase(), null) }
    paths.forEach { (tag, path) -> put(tag.trim().lowercase(), path) }
}

// Deferred downloads exist only in a sync candidate. An inline rule lets the
// core check the complete override and its references before a file exists.
internal fun JsonArrayBuilder.addRuleSetDefinition(tag: String, path: String?) {
    addJsonObject {
        put("tag", tag)
        if (path == null) {
            put("type", "inline")
            putJsonArray("rules") { addJsonObject { put("domain", "preview.invalid") } }
        } else {
            put("type", "local")
            put("format", if (path.endsWith(".json", ignoreCase = true)) "source" else "binary")
            put("path", path)
        }
    }
}

/**
 * Generates sing-box v1.14.6-compliant JSON configuration.
 * Key v1.14 schema rules respected:
 *  - WireGuard uses top-level `endpoints` (WireGuard outbound was removed in sing-box 1.13).
 *  - DNS servers use typed format (`type: "https" | "udp" | "tls" | "local"`).
 *  - Route uses rule actions (`sniff`, `hijack-dns`, `route`, `reject`) instead of legacy special outbounds.
 *  - TUN inbound uses unified `address` array instead of deprecated `inet4_address`/`inet6_address`.
 */
object SingBoxConfigBuilder {
    private val prettyJson = Json { prettyPrint = true }

    fun effectiveTunIpv6Enabled(
        mode: com.hacrubin.hacbox.data.model.Ipv6Mode,
        underlyingIpv6Available: Boolean,
        tunIpv6Setting: Boolean = true,
    ): Boolean {
        if (!tunIpv6Setting) return false
        return when (mode) {
            com.hacrubin.hacbox.data.model.Ipv6Mode.DISABLE -> false
            com.hacrubin.hacbox.data.model.Ipv6Mode.ENABLE -> underlyingIpv6Available
            com.hacrubin.hacbox.data.model.Ipv6Mode.PREFER,
            com.hacrubin.hacbox.data.model.Ipv6Mode.ONLY,
            -> true
        }
    }

    fun effectiveDirectIpv6Enabled(
        mode: com.hacrubin.hacbox.data.model.Ipv6Mode,
        underlyingIpv6Available: Boolean,
    ): Boolean = when (mode) {
        com.hacrubin.hacbox.data.model.Ipv6Mode.DISABLE -> false
        com.hacrubin.hacbox.data.model.Ipv6Mode.ONLY -> true
        com.hacrubin.hacbox.data.model.Ipv6Mode.ENABLE,
        com.hacrubin.hacbox.data.model.Ipv6Mode.PREFER,
        -> underlyingIpv6Available
    }

    fun buildRuntimeConfig(
        config: ProxyConfig,
        settings: AppSettings,
        rules: List<RoutingRuleEntity>,
        ruleSetPaths: Map<String, String> = emptyMap(),
        underlyingIpv6Available: Boolean = true,
        defaultFinalOutbound: String = "proxy",
        overrideRuleSets: List<String> = emptyList(),
        deferredRuleSets: Set<String> = emptySet(),
    ): String {
        val isDirectOnly = settings.outboundMode == OutboundMode.DIRECT
        if (!isDirectOnly && config.protocol == ProxyProtocol.CUSTOM && config.rawSingBoxJson.isNotBlank()) {
            return config.rawSingBoxJson
        }

        require(isDirectOnly || SubscriptionCompat.canSelect(config)) {
            "Unsupported node settings. Refresh the subscription or select another node."
        }
        if (settings.tailscale.enabled) {
            require(isValidTailscaleControlUrl(settings.tailscale.controlUrl)) {
                "Invalid Tailscale control URL: must be a valid http:// or https:// URL."
            }
        }

        val enabledRules = if (settings.outboundMode == OutboundMode.RULE) {
            rules.filter {
                it.enabled && (settings.tailscale.enabled || !it.outbound.trim().equals(TAILSCALE_ENDPOINT_TAG, ignoreCase = true))
            }
        } else {
            emptyList()
        }
        val blockQuicEnabled = rules.any(::isGlobalQuicBlockRule)
        val normalizedRuleSetPaths = ruleSetPathsForValidation(ruleSetPaths, deferredRuleSets)
        val activeRuleSetTags = linkedSetOf<String>()
        if (settings.policyGroupsEnabled && settings.outboundMode == OutboundMode.RULE) {
            overrideRuleSets.filterTo(activeRuleSetTags) { it in normalizedRuleSetPaths }
        }
        enabledRules.forEach { r ->
            splitTokens(r.ruleSets).forEach { rawTag ->
                val tag = rawTag.trim().lowercase()
                if (normalizedRuleSetPaths.containsKey(tag)) {
                    activeRuleSetTags += tag
                }
            }
        }

        val resolvedFinal = resolveRouteFinal(settings.outboundMode, defaultFinalOutbound)
        if (settings.outboundMode == OutboundMode.RULE) {
            validateRuleSetDependencies(
                enabledRules = enabledRules,
                availableRuleSets = activeRuleSetTags + deferredRuleSets,
                finalOutbound = resolvedFinal,
                primaryTag = "proxy",
            )
        }

        val isWireGuard = !isDirectOnly && config.protocol == ProxyProtocol.WIREGUARD
        val isOpenVpn = !isDirectOnly && config.protocol == ProxyProtocol.OPENVPN
        val isOpenConnect = !isDirectOnly && config.protocol == ProxyProtocol.OPENCONNECT
        val isEndpoint = isWireGuard || isOpenVpn || isOpenConnect
        val useFakeIp = settings.enableFakeDns &&
            settings.serviceMode == ServiceMode.VPN &&
            !isDirectOnly
        val tunIpv6 = effectiveTunIpv6Enabled(settings.ipv6Mode, underlyingIpv6Available, settings.tunIpv6Enabled)
        val directIpv6 = effectiveDirectIpv6Enabled(settings.ipv6Mode, underlyingIpv6Available)
        val clientInbounds = buildList {
            if (settings.serviceMode == ServiceMode.VPN) add("tun-in")
            add("mixed-in")
        }
        val nodeDnsMap = if (!isDirectOnly && config.serverDns.isNotBlank() && !isIpLiteral(config.server)) {
            mapOf("dns-node" to config.nodeDnsResolvers())
        } else {
            emptyMap()
        }
        val serverStrat = settings.serverDomainStrategy.singBoxValue

        val root = buildJsonObject {
            putJsonObject("log") {
                put("level", "info")
                put("timestamp", false)
            }

            // Persist FakeIP & RDRC mappings in cache.db so reconnects keep active FakeIP domains,
            // but leave store_dns disabled to avoid per-query bbolt fdatasync flash writes on mobile
            // (sing-box already caches DNS entries in RAM with optimistic caching enabled).
            if (useFakeIp) {
                putJsonObject("experimental") {
                    putJsonObject("cache_file") {
                        put("enabled", true)
                        put("store_fakeip", true)
                        put("store_rdrc", true)
                        put("store_dns", false)
                    }
                }
            }

            put(
                "dns",
                buildDnsObject(
                    settings = settings,
                    rules = enabledRules,
                    includeRemote = !isDirectOnly,
                    availableRuleSets = activeRuleSetTags,
                    extraNodeDnsServers = nodeDnsMap,
                    suppressHttpsSvcb = useFakeIp || blockQuicEnabled,
                    enableOptimistic = settings.serviceMode == ServiceMode.VPN,
                    tunIpv6Enabled = tunIpv6,
                    directIpv6Enabled = directIpv6,
                    clientInbounds = clientInbounds,
                    includeLocalDnsSuffixes = settings.outboundMode != OutboundMode.GLOBAL,
                    includeTailscale = settings.tailscale.enabled,
                ),
            )

            putJsonArray("inbounds") {
                if (settings.serviceMode == ServiceMode.VPN) {
                    val tunV4 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet4(settings.tunInet4Address)
                    val tunV6 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet6(settings.tunInet6Address)
                    addJsonObject {
                        put("type", "tun")
                        put("tag", "tun-in")
                        putJsonArray("address") {
                            add(tunV4.cidr)
                            if (tunIpv6) add(tunV6.cidr)
                        }
                        put("mtu", settings.tunMtu.coerceIn(1280, 9000))
                        put("auto_route", true)
                        put("strict_route", settings.strictRoute)
                        put("stack", settings.tunStack.ifBlank { "gvisor" })
                        put("udp_timeout", "1m")
                    }
                }
                addJsonObject {
                    put("type", "mixed")
                    put("tag", "mixed-in")
                    put("listen", if (settings.allowLan) "0.0.0.0" else "127.0.0.1")
                    put("listen_port", settings.mixedPort.coerceIn(1024, 65535))
                }
            }

            val endpointsList = buildList<JsonObject> {
                if (isWireGuard) {
                    add(buildWireGuardEndpoint(config, "proxy"))
                } else if (isOpenConnect) {
                    add(buildOpenConnectEndpoint(config, "proxy"))
                } else if (isOpenVpn) {
                    add(buildOpenVpnEndpoint(config, "proxy"))
                }
                if (settings.tailscale.enabled) {
                    add(buildTailscaleEndpoint(settings.tailscale, detourTag = if (!isDirectOnly) "proxy" else ""))
                }
            }
            if (endpointsList.isNotEmpty()) {
                putJsonArray("endpoints") {
                    endpointsList.forEach { add(it) }
                }
            }

            putJsonArray("outbounds") {
                if (!isDirectOnly && !isEndpoint) {
                    add(
                        buildProxyOutbound(
                            c = config,
                            tag = "proxy",
                            domainResolverTag = nodeDnsMap.keys.firstOrNull(),
                            domainResolverStrategy = serverStrat,
                        ),
                    )
                }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                    val directStrat = settings.directDnsStrategy.singBoxValue
                        .ifBlank { if (!directIpv6) "ipv4_only" else "" }
                    putDomainResolver("domain_resolver", "dns-direct", directStrat)
                }
            }

            putJsonObject("route") {
                put("auto_detect_interface", true)
                val defaultResolverServer = when {
                    isEndpoint && nodeDnsMap.isNotEmpty() -> "dns-node"
                    isDirectOnly -> "dns-direct"
                    else -> NODE_DEFAULT_DNS_TAG
                }
                putDomainResolver("default_domain_resolver", defaultResolverServer, serverStrat)
                put("final", if (resolvedFinal == "block") "proxy" else resolvedFinal)
                if (activeRuleSetTags.isNotEmpty()) {
                    putJsonArray("rule_set") {
                        activeRuleSetTags.forEach { tag ->
                            addRuleSetDefinition(tag, normalizedRuleSetPaths.getValue(tag))
                        }
                    }
                }
                putJsonArray("rules") {
                    // Hijack port 53 directly before sniffing (aligned with NekoBox & FlClash `any:53`).
                    addJsonObject {
                        put("port", JsonArray(listOf(JsonPrimitive(53))))
                        put("action", "hijack-dns")
                    }
                    if (settings.sniffEnabled || settings.enableFakeDns) {
                        addJsonObject {
                            put("action", "sniff")
                        }
                    }
                    addJsonObject {
                        put("protocol", "dns")
                        put("action", "hijack-dns")
                    }
                    if (settings.tailscale.enabled) {
                        addTailscaleRouteRules()
                    }
                    if (settings.outboundMode != OutboundMode.GLOBAL && !(settings.resolveDestination && !settings.enableFakeDns)) {
                        val localDnsSuffixes = normalizeDomainSuffixTokens(settings.localDnsDomainSuffixes)
                        if (localDnsSuffixes.isNotEmpty()) {
                            add(buildLocalDnsResolveRule(localDnsSuffixes, settings, directIpv6))
                        }
                    }
                    if (settings.resolveDestination && !settings.enableFakeDns) {
                        addJsonObject {
                            put("action", "resolve")
                            val resolveStrat = settings.remoteDnsStrategy.singBoxValue
                                .ifBlank { settings.ipv6Mode.dnsStrategy }
                            if (resolveStrat.isNotBlank()) {
                                put("strategy", resolveStrat)
                            }
                        }
                    }
                    if (settings.outboundMode == OutboundMode.GLOBAL && blockQuicEnabled) {
                        addJsonObject {
                            put("port", JsonArray(listOf(JsonPrimitive(443))))
                            put("network", "udp")
                            put("action", "reject")
                            put("no_drop", true)
                        }
                    }
                    if (settings.outboundMode != OutboundMode.GLOBAL) {
                        if (settings.bypassLanInCore) {
                            addJsonObject {
                                put("ip_is_private", true)
                                put("action", "route")
                                put("outbound", "direct")
                            }
                        }
                        if (settings.outboundMode == OutboundMode.RULE) {
                            enabledRules.forEach { rule ->
                                buildRouteRules(rule, activeRuleSetTags).forEach { add(it) }
                            }
                            if (resolvedFinal == "block") addFinalReject()
                        }
                    }
                }
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * Minimal standalone sing-box JSON for concurrent single-node URLTest (no TUN, no local listen).
     */
    fun buildUrlTestConfig(config: ProxyConfig, settings: AppSettings): String {
        require(SubscriptionCompat.canSelect(config)) { "Unsupported node settings." }
        if (config.protocol == ProxyProtocol.CUSTOM && config.rawSingBoxJson.isNotBlank()) {
            return config.rawSingBoxJson
        }
        val serverStrat = settings.serverDomainStrategy.singBoxValue
        val isWireGuard = config.protocol == ProxyProtocol.WIREGUARD
        val isOpenVpn = config.protocol == ProxyProtocol.OPENVPN
        val isOpenConnect = config.protocol == ProxyProtocol.OPENCONNECT
        val isEndpoint = isWireGuard || isOpenVpn || isOpenConnect
        val nodeDnsMap = if (config.serverDns.isNotBlank() && !isIpLiteral(config.server)) {
            mapOf("dns-node" to config.nodeDnsResolvers())
        } else {
            emptyMap()
        }
        val root = buildJsonObject {
            putJsonObject("log") {
                put("disabled", true)
            }
            put(
                "dns",
                buildDnsObject(
                    settings = settings,
                    rules = emptyList(),
                    includeRemote = false,
                    extraNodeDnsServers = nodeDnsMap,
                ),
            )
            if (isWireGuard) {
                putJsonArray("endpoints") {
                    add(buildWireGuardEndpoint(config, "proxy"))
                }
            } else if (isOpenConnect) {
                putJsonArray("endpoints") {
                    add(buildOpenConnectEndpoint(config, "proxy"))
                }
            } else if (isOpenVpn) {
                putJsonArray("endpoints") {
                    add(buildOpenVpnEndpoint(config, "proxy"))
                }
            }
            putJsonArray("outbounds") {
                if (!isEndpoint) {
                    add(
                        buildProxyOutbound(
                            c = config,
                            tag = "proxy",
                            domainResolverTag = nodeDnsMap.keys.firstOrNull(),
                            domainResolverStrategy = serverStrat,
                        ),
                    )
                }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                }
            }
            putJsonObject("route") {
                put("auto_detect_interface", true)
                val defaultResolver = if (isEndpoint && nodeDnsMap.isNotEmpty()) "dns-node" else NODE_DEFAULT_DNS_TAG
                putDomainResolver("default_domain_resolver", defaultResolver, serverStrat)
                put("final", "proxy")
            }
        }
        return root.toString()
    }

    /**
     * Shared multi-outbound sing-box JSON for high-reliability batch URLTest (one shared DNS router/cache).
     */
    fun buildBatchUrlTestConfig(
        entries: List<Pair<String, ProxyConfig>>,
        settings: AppSettings,
    ): String {
        val serverStrat = settings.serverDomainStrategy.singBoxValue
        val (endpointEntries, outboundEntries) = entries.partition { (_, cfg) ->
            cfg.protocol == ProxyProtocol.WIREGUARD || cfg.protocol == ProxyProtocol.OPENVPN ||
                cfg.protocol == ProxyProtocol.OPENCONNECT
        }

        val dnsUrlToTag = linkedMapOf<List<String>, String>()
        entries.forEach { (_, cfg) ->
            val dnsAddr = cfg.nodeDnsResolvers()
            if (dnsAddr.isNotEmpty() && !isIpLiteral(cfg.server)) {
                dnsUrlToTag.getOrPut(dnsAddr) { "dns-node-${dnsUrlToTag.size}" }
            }
        }
        val extraNodeDns = dnsUrlToTag.entries.associate { (url, tag) -> tag to url }
        fun nodeDnsTag(cfg: ProxyConfig): String? =
            dnsUrlToTag[cfg.nodeDnsResolvers()]?.takeUnless { isIpLiteral(cfg.server) }

        val root = buildJsonObject {
            putJsonObject("log") {
                put("disabled", true)
            }
            put(
                "dns",
                buildDnsObject(
                    settings = settings,
                    rules = emptyList(),
                    includeRemote = false,
                    extraNodeDnsServers = extraNodeDns,
                ),
            )
            if (endpointEntries.isNotEmpty()) {
                putJsonArray("endpoints") {
                    endpointEntries.forEach { (tag, cfg) ->
                        if (cfg.protocol == ProxyProtocol.OPENCONNECT) {
                            add(buildOpenConnectEndpoint(cfg, tag, nodeDnsTag(cfg), serverStrat))
                        } else if (cfg.protocol == ProxyProtocol.OPENVPN) {
                            add(buildOpenVpnEndpoint(cfg, tag, nodeDnsTag(cfg), serverStrat))
                        } else {
                            add(buildWireGuardEndpoint(cfg, tag, nodeDnsTag(cfg), serverStrat))
                        }
                    }
                }
            }
            putJsonArray("outbounds") {
                outboundEntries.forEach { (tag, cfg) ->
                    add(buildProxyOutbound(cfg, tag, nodeDnsTag(cfg), serverStrat))
                }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                }
            }
            putJsonObject("route") {
                put("auto_detect_interface", true)
                putDomainResolver("default_domain_resolver", NODE_DEFAULT_DNS_TAG, serverStrat)
                put("final", "direct")
            }
        }
        return root.toString()
    }

    private fun buildDnsObject(
        settings: AppSettings,
        rules: List<RoutingRuleEntity>,
        includeRemote: Boolean,
        availableRuleSets: Set<String> = emptySet(),
        extraNodeDnsServers: Map<String, List<String>> = emptyMap(),
        suppressHttpsSvcb: Boolean = false,
        enableOptimistic: Boolean = false,
        remoteDetourTag: String = "proxy",
        tunIpv6Enabled: Boolean = settings.ipv6Enabled,
        directIpv6Enabled: Boolean = settings.ipv6Enabled,
        clientInbounds: List<String> = emptyList(),
        includeLocalDnsSuffixes: Boolean = false,
        includeTailscale: Boolean = false,
        tailscaleEndpointTag: String = TAILSCALE_ENDPOINT_TAG,
        tailscaleDnsTag: String = TAILSCALE_DNS_TAG,
    ): JsonObject = buildJsonObject {
        val useFakeIp = includeRemote &&
            settings.enableFakeDns &&
            settings.serviceMode == ServiceMode.VPN &&
            settings.outboundMode != OutboundMode.DIRECT
        val localDnsSuffixes = if (includeLocalDnsSuffixes) {
            normalizeDomainSuffixTokens(settings.localDnsDomainSuffixes)
        } else {
            emptyList()
        }

        val isRuleModeRouting = includeRemote && settings.enableDnsRouting && settings.outboundMode == OutboundMode.RULE
        val hasGeoIpCnForEval = "geoip-cn" in availableRuleSets
        val matchPrivateForEval = settings.bypassLanInCore
        val useDirectEvalAlias = isRuleModeRouting && directIpv6Enabled && (hasGeoIpCnForEval || matchPrivateForEval)

        putJsonArray("servers") {
            val remote = if (includeRemote) {
                parseDnsServer(
                    settings.remoteDns,
                    "dns-remote",
                    detour = remoteDetourTag.ifBlank { "proxy" },
                    bootstrapResolver = BOOTSTRAP_DNS_TAG,
                )
            } else {
                null
            }
            if (remote != null) {
                add(remote)
            }
            // Android has no resolv.conf for sing-box's local resolver. Direct,
            // remote, and overridden domain DNS hosts all use this bootstrap transport.
            val direct = parseDnsServer(settings.directDns, "dns-direct", null, BOOTSTRAP_DNS_TAG)
            val needBootstrap = "domain_resolver" in direct ||
                (remote != null && "domain_resolver" in remote) ||
                (settings.policyGroupsEnabled && hasOverrideDomainDns(settings.overrideJson))
            if (needBootstrap) {
                addJsonObject {
                    put("type", "android-physical")
                    put("tag", BOOTSTRAP_DNS_TAG)
                }
            }
            add(direct)
            // Dedicated shared-pool alias for proxy server bootstrap resolution (`route.default_domain_resolver`
            // and per-node DNS bootstrap) so dynamic `directV6=false` AAAA suppression on `dns-direct`
            // never blocks IPv6-only or dual-stack proxy server endpoints.
            add(JsonObject(direct + ("tag" to JsonPrimitive(NODE_DEFAULT_DNS_TAG))))
            if (useDirectEvalAlias) {
                // Separate alias tag for unlisted-domain `evaluate` rules (shared pool in libcore)
                // so IPv4-only dynamic gating never truncates unlisted IPv6-only overseas domains
                // before they reach `dns-fakeip` / `dns-remote`.
                add(JsonObject(direct + ("tag" to JsonPrimitive("dns-direct-eval"))))
            }
            extraNodeDnsServers.forEach { (tag, addresses) ->
                if (addresses.isEmpty()) return@forEach
                if (addresses.size == 1) {
                    add(parseDnsServer(addresses.first(), tag, detour = null, bootstrapResolver = NODE_DEFAULT_DNS_TAG))
                } else {
                    val members = addresses.mapIndexed { index, address ->
                        val member = "$tag-doh-$index"
                        add(parseDnsServer(address, member, detour = null, bootstrapResolver = NODE_DEFAULT_DNS_TAG))
                        member
                    }
                    addJsonObject {
                        put("type", "hacbox-doh-fallback")
                        put("tag", tag)
                        putJsonArray("servers") { members.forEach { add(it) } }
                    }
                }
            }
            addJsonObject {
                put("type", "local")
                put("tag", "dns-local")
            }
            if (includeTailscale) {
                add(buildTailscaleDnsServer(tailscaleDnsTag, tailscaleEndpointTag))
            }
            if (localDnsSuffixes.isNotEmpty()) {
                addJsonObject {
                    put("type", "android-physical")
                    put("tag", PHYSICAL_DNS_TAG)
                }
            }
            if (useFakeIp) {
                // Keep FakeIP IPv4-only under default ENABLE (prefer_ipv4) mode so sing-box returns
                // 0ms empty NOERROR for AAAA on proxied domains (matching NekoBox/FlClash) without
                // stalling dual-stack WebViews on IPv4-only exit servers; enable fc00::/18 for PREFER/ONLY.
                val fakeIpV6 = settings.ipv6Mode == com.hacrubin.hacbox.data.model.Ipv6Mode.PREFER ||
                    settings.ipv6Mode == com.hacrubin.hacbox.data.model.Ipv6Mode.ONLY
                addJsonObject {
                    put("type", "fakeip")
                    put("tag", "dns-fakeip")
                    put("inet4_range", "198.18.0.0/15")
                    if (fakeIpV6) {
                        put("inet6_range", "fc00::/18")
                    }
                }
            }
        }
        if (includeRemote) {
            val dnsRuleObjects = mutableListOf<JsonObject>()
            val isRuleModeRouting = settings.enableDnsRouting && settings.outboundMode == OutboundMode.RULE

            fun buildQueryTypeArray(includeV6: Boolean = tunIpv6Enabled): JsonArray = buildJsonArray {
                add("A")
                if (includeV6) add("AAAA")
            }

            fun addClientQuerySuppression(
                queryTypes: List<String>,
                ruleSets: List<String> = emptyList(),
                domains: List<String> = emptyList(),
                suffixes: List<String> = emptyList(),
                keywords: List<String> = emptyList(),
                packages: List<String> = emptyList(),
            ) {
                if (clientInbounds.isEmpty() || queryTypes.isEmpty()) return
                dnsRuleObjects += buildJsonObject {
                    putJsonArray("inbound") { clientInbounds.forEach { add(it) } }
                    if (ruleSets.isNotEmpty()) putJsonArray("rule_set") { ruleSets.forEach { add(it) } }
                    if (domains.isNotEmpty()) putJsonArray("domain") { domains.forEach { add(it) } }
                    if (suffixes.isNotEmpty()) putJsonArray("domain_suffix") { suffixes.forEach { add(it) } }
                    if (keywords.isNotEmpty()) putJsonArray("domain_keyword") { keywords.forEach { add(it) } }
                    if (packages.isNotEmpty()) putJsonArray("package_name") { packages.forEach { add(it) } }
                    putJsonArray("query_type") { queryTypes.forEach { add(it) } }
                    put("action", "predefined")
                    put("rcode", "NOERROR")
                }
            }

            // When TUN/client IPv6 is disabled (DISABLE mode or ENABLE on an IPv4-only physical network),
            // answer client AAAA queries with 0ms empty NOERROR so WebViews (e.g. JD H5) never receive
            // unreachable 2409::/global IPv6 addresses from IPv4 DoH, while leaving outbound proxy server
            // DNS lookups unaffected.
            if (!tunIpv6Enabled && clientInbounds.isNotEmpty()) {
                addClientQuerySuppression(queryTypes = listOf("AAAA"))
            }
            if (includeTailscale) {
                dnsRuleObjects += buildTailscaleDnsRule(tailscaleDnsTag)
            }

            // User-configured domain suffixes resolved via the active physical underlying network DNS
            // (`dns-physical`), taking precedence over DoH direct/remote/FakeIP rules for split-horizon networks.
            if (localDnsSuffixes.isNotEmpty()) {
                if (!directIpv6Enabled && tunIpv6Enabled && clientInbounds.isNotEmpty()) {
                    addClientQuerySuppression(queryTypes = listOf("AAAA"), suffixes = localDnsSuffixes)
                }
                dnsRuleObjects += buildJsonObject {
                    putJsonArray("domain_suffix") { localDnsSuffixes.forEach { add(it) } }
                    put("server", PHYSICAL_DNS_TAG)
                }
            }

            fun addHttpsSvcbSuppression(
                ruleSets: List<String> = emptyList(),
                domains: List<String> = emptyList(),
                suffixes: List<String> = emptyList(),
                keywords: List<String> = emptyList(),
            ) {
                // Fast-answer HTTPS/SVCB (type 65/64) locally with empty NOERROR ONLY for proxied/non-CN targets
                // so overseas FakeIP/QUIC-blocked sites never stall on DoH type-65, while domestic direct domains
                // keep native HTTPS/SVCB records and HTTP/3 acceleration.
                dnsRuleObjects += buildJsonObject {
                    if (ruleSets.isNotEmpty()) putJsonArray("rule_set") { ruleSets.forEach { add(it) } }
                    if (domains.isNotEmpty()) putJsonArray("domain") { domains.forEach { add(it) } }
                    if (suffixes.isNotEmpty()) putJsonArray("domain_suffix") { suffixes.forEach { add(it) } }
                    if (keywords.isNotEmpty()) putJsonArray("domain_keyword") { keywords.forEach { add(it) } }
                    putJsonArray("query_type") {
                        add("HTTPS")
                        add("SVCB")
                    }
                    put("action", "predefined")
                    put("rcode", "NOERROR")
                }
            }

            if (isRuleModeRouting) {
                rules.filter { it.enabled }.forEach { r ->
                    val isBlock = r.outbound.equals("block", ignoreCase = true)
                    val isDirect = r.outbound.equals("direct", ignoreCase = true)
                    val pkgs = splitTokens(r.packages)
                    val hasPortOrNetFilter = splitTokens(r.ports).isNotEmpty() ||
                        r.network.equals("tcp", ignoreCase = true) ||
                        r.network.equals("udp", ignoreCase = true)
                    val requestedRuleSets = splitTokens(r.ruleSets)
                    val domainRuleSets = requestedRuleSets
                        .map { it.trim().lowercase() }
                        .filter { tag -> tag in availableRuleSets && !tag.startsWith("geoip-") }
                    val d = splitTokens(r.domains)
                    val s = splitTokens(r.domainSuffixes)
                    val k = splitTokens(r.domainKeywords)

                    if (isBlock) {
                        // Fast-answer domain block rules (e.g. geosite-category-ads-all) at DNS layer
                        // with empty NOERROR (aligned with NekoBox dns-block) so WebViews never stall
                        // opening TCP/TLS connections to rejected ad/tracker hosts.
                        if (!hasPortOrNetFilter) {
                            if (domainRuleSets.isNotEmpty()) {
                                dnsRuleObjects += buildJsonObject {
                                    putJsonArray("rule_set") { domainRuleSets.forEach { add(it) } }
                                    if (pkgs.isNotEmpty()) putJsonArray("package_name") { pkgs.forEach { add(it) } }
                                    put("action", "predefined")
                                    put("rcode", "NOERROR")
                                }
                            }
                            if (d.isNotEmpty() || s.isNotEmpty() || k.isNotEmpty()) {
                                dnsRuleObjects += buildJsonObject {
                                    if (d.isNotEmpty()) putJsonArray("domain") { d.forEach { add(it) } }
                                    if (s.isNotEmpty()) putJsonArray("domain_suffix") { s.forEach { add(it) } }
                                    if (k.isNotEmpty()) putJsonArray("domain_keyword") { k.forEach { add(it) } }
                                    if (pkgs.isNotEmpty()) putJsonArray("package_name") { pkgs.forEach { add(it) } }
                                    put("action", "predefined")
                                    put("rcode", "NOERROR")
                                }
                            }
                        }
                        return@forEach
                    }

                    val targetServer = if (isDirect) "dns-direct" else if (useFakeIp) "dns-fakeip" else "dns-remote"

                    if (domainRuleSets.isNotEmpty()) {
                        if (!isDirect && suppressHttpsSvcb) {
                            addHttpsSvcbSuppression(ruleSets = domainRuleSets)
                        } else if (isDirect && !directIpv6Enabled) {
                            val suppressed = if (tunIpv6Enabled) listOf("AAAA", "HTTPS", "SVCB") else listOf("HTTPS", "SVCB")
                            addClientQuerySuppression(queryTypes = suppressed, ruleSets = domainRuleSets, packages = pkgs)
                        }
                        dnsRuleObjects += buildJsonObject {
                            putJsonArray("rule_set") { domainRuleSets.forEach { add(it) } }
                            if (pkgs.isNotEmpty()) putJsonArray("package_name") { pkgs.forEach { add(it) } }
                            if (targetServer == "dns-fakeip") {
                                put("query_type", buildQueryTypeArray(tunIpv6Enabled))
                            }
                            put("server", targetServer)
                        }
                    }
                    if (d.isNotEmpty() || s.isNotEmpty() || k.isNotEmpty()) {
                        if (!isDirect && suppressHttpsSvcb) {
                            addHttpsSvcbSuppression(domains = d, suffixes = s, keywords = k)
                        } else if (isDirect && !directIpv6Enabled) {
                            val suppressed = if (tunIpv6Enabled) listOf("AAAA", "HTTPS", "SVCB") else listOf("HTTPS", "SVCB")
                            addClientQuerySuppression(queryTypes = suppressed, domains = d, suffixes = s, keywords = k, packages = pkgs)
                        }
                        dnsRuleObjects += buildJsonObject {
                            if (d.isNotEmpty()) putJsonArray("domain") { d.forEach { add(it) } }
                            if (s.isNotEmpty()) putJsonArray("domain_suffix") { s.forEach { add(it) } }
                            if (k.isNotEmpty()) putJsonArray("domain_keyword") { k.forEach { add(it) } }
                            if (pkgs.isNotEmpty()) putJsonArray("package_name") { pkgs.forEach { add(it) } }
                            if (targetServer == "dns-fakeip") {
                                put("query_type", buildQueryTypeArray(tunIpv6Enabled))
                            }
                            put("server", targetServer)
                        }
                    }
                    // Package-only direct rule (e.g. user routes an entire app to direct): resolve via dns-direct directly.
                    // Never widen a rule that declared rule_set constraints whose tags were unavailable.
                    if (isDirect && pkgs.isNotEmpty() && requestedRuleSets.isEmpty() && d.isEmpty() && s.isEmpty() && k.isEmpty() && !hasPortOrNetFilter && splitTokens(r.ipCidrs).isEmpty()) {
                        if (!directIpv6Enabled) {
                            val suppressed = if (tunIpv6Enabled) listOf("AAAA", "HTTPS", "SVCB") else listOf("HTTPS", "SVCB")
                            addClientQuerySuppression(queryTypes = suppressed, packages = pkgs)
                        }
                        dnsRuleObjects += buildJsonObject {
                            putJsonArray("package_name") { pkgs.forEach { add(it) } }
                            put("server", "dns-direct")
                        }
                    }
                }

                // Unlisted / gray domains: evaluate via fast domestic dns-direct (capped at 2s timeout so
                // slow queries never stall before FakeIP fallback) and respond with the real IP whenever
                // the answer is a private/campus/LAN address or in geoip-cn.
                val hasGeoIpCn = "geoip-cn" in availableRuleSets
                val matchPrivate = settings.bypassLanInCore
                if (hasGeoIpCn || matchPrivate) {
                    dnsRuleObjects += buildJsonObject {
                        put("query_type", buildQueryTypeArray(directIpv6Enabled))
                        put("action", "evaluate")
                        put("server", if (useDirectEvalAlias) "dns-direct-eval" else "dns-direct")
                        put("timeout", "2s")
                    }
                    if (matchPrivate) {
                        dnsRuleObjects += buildJsonObject {
                            put("match_response", true)
                            put("ip_is_private", true)
                            put("action", "respond")
                        }
                    }
                    if (hasGeoIpCn) {
                        dnsRuleObjects += buildJsonObject {
                            put("match_response", true)
                            putJsonArray("rule_set") { add("geoip-cn") }
                            put("action", "respond")
                        }
                    }
                    if (directIpv6Enabled) {
                        // Prevent IPv4-only unlisted CN domains from falling through to FakeIPv6 on empty AAAA replies.
                        dnsRuleObjects += buildJsonObject {
                            put("type", "logical")
                            put("mode", "and")
                            putJsonArray("rules") {
                                addJsonObject {
                                    putJsonArray("query_type") { add("AAAA") }
                                }
                                addJsonObject {
                                    put("match_response", true)
                                    put("response_rcode", "NOERROR")
                                }
                                addJsonObject {
                                    put("match_response", true)
                                    put("ip_accept_any", true)
                                    put("invert", true)
                                }
                            }
                            put("action", "respond")
                        }
                    }
                }
            }

            if (suppressHttpsSvcb) {
                addHttpsSvcbSuppression()
            }

            if (useFakeIp) {
                dnsRuleObjects += buildJsonObject {
                    put("query_type", buildQueryTypeArray())
                    put("server", "dns-fakeip")
                }
            }

            if (dnsRuleObjects.isNotEmpty()) {
                putJsonArray("rules") {
                    dnsRuleObjects.forEach { add(it) }
                }
            }
        } else {
            val directDnsRuleObjects = mutableListOf<JsonObject>()
            val suppressDirectV6 = !directIpv6Enabled || (settings.serviceMode == ServiceMode.VPN && !tunIpv6Enabled)
            if (suppressDirectV6 && clientInbounds.isNotEmpty()) {
                directDnsRuleObjects += buildJsonObject {
                    putJsonArray("inbound") { clientInbounds.forEach { add(it) } }
                    putJsonArray("query_type") {
                        add("AAAA")
                        add("HTTPS")
                        add("SVCB")
                    }
                    put("action", "predefined")
                    put("rcode", "NOERROR")
                }
            }
            if (includeTailscale) {
                directDnsRuleObjects += buildTailscaleDnsRule(tailscaleDnsTag)
            }
            if (localDnsSuffixes.isNotEmpty()) {
                directDnsRuleObjects += buildJsonObject {
                    putJsonArray("domain_suffix") { localDnsSuffixes.forEach { add(it) } }
                    put("server", PHYSICAL_DNS_TAG)
                }
            }
            if (directDnsRuleObjects.isNotEmpty()) {
                putJsonArray("rules") {
                    directDnsRuleObjects.forEach { add(it) }
                }
            }
        }
        put(
            "final",
            if (!includeRemote || settings.outboundMode == OutboundMode.DIRECT) "dns-direct" else "dns-remote",
        )
        if (includeRemote) {
            put("reverse_mapping", true)
        }
        if (enableOptimistic) {
            put("optimistic", true)
        }
        val globalStrategy = when {
            settings.outboundMode == OutboundMode.DIRECT && settings.directDnsStrategy != DomainStrategyOption.AUTO ->
                settings.directDnsStrategy.singBoxValue
            settings.outboundMode != OutboundMode.DIRECT && settings.remoteDnsStrategy != DomainStrategyOption.AUTO ->
                settings.remoteDnsStrategy.singBoxValue
            else -> settings.ipv6Mode.dnsStrategy
        }
        put("strategy", globalStrategy)
    }

    private fun parseDnsServer(
        raw: String,
        tag: String,
        detour: String?,
        bootstrapResolver: String = "dns-local",
    ): JsonObject {
        val value = raw.trim().substringBefore('#').trim().ifBlank { "https://223.5.5.5/dns-query" }
        return buildJsonObject {
            put("tag", tag)
            var serverHost = ""
            when {
                value.equals("local", ignoreCase = true) -> {
                    put("type", "local")
                }
                value.startsWith("https://", ignoreCase = true) || value.startsWith("h3://", ignoreCase = true) -> {
                    val uri = runCatching { URI(value) }.getOrNull()
                    serverHost = uri?.host ?: "1.1.1.1"
                    put("type", if (value.startsWith("h3://", ignoreCase = true)) "h3" else "https")
                    put("server", serverHost)
                    put("server_port", if ((uri?.port ?: -1) > 0) uri!!.port else 443)
                    val basePath = uri?.rawPath?.takeIf { it.isNotBlank() } ?: "/dns-query"
                    val fullPath = if (!uri?.rawQuery.isNullOrBlank()) "$basePath?${uri!!.rawQuery}" else basePath
                    put("path", fullPath)
                }
                value.startsWith("quic://", ignoreCase = true) -> {
                    val uri = runCatching { URI(value) }.getOrNull()
                    serverHost = uri?.host ?: "1.1.1.1"
                    put("type", "quic")
                    put("server", serverHost)
                    put("server_port", if ((uri?.port ?: -1) > 0) uri!!.port else 853)
                }
                value.startsWith("tls://", ignoreCase = true) -> {
                    val uri = runCatching { URI(value) }.getOrNull()
                    serverHost = uri?.host ?: "1.1.1.1"
                    put("type", "tls")
                    put("server", serverHost)
                    put("server_port", if ((uri?.port ?: -1) > 0) uri!!.port else 853)
                }
                value.startsWith("tcp://", ignoreCase = true) -> {
                    val uri = runCatching { URI(value) }.getOrNull()
                    serverHost = uri?.host ?: "8.8.8.8"
                    put("type", "tcp")
                    put("server", serverHost)
                    if ((uri?.port ?: -1) > 0) put("server_port", uri!!.port)
                }
                else -> {
                    val clean = value.removePrefix("udp://").substringBefore("/")
                    val host: String
                    val port: Int?
                    if (clean.startsWith("[") && clean.contains("]")) {
                        host = clean.substringAfter('[').substringBefore(']').ifBlank { "223.5.5.5" }
                        port = clean.substringAfter("]:", "").toIntOrNull()
                    } else if (clean.count { it == ':' } == 1) {
                        host = clean.substringBefore(":").ifBlank { "223.5.5.5" }
                        port = clean.substringAfter(":", "").toIntOrNull()
                    } else {
                        host = clean.ifBlank { "223.5.5.5" }
                        port = null
                    }
                    serverHost = host
                    put("type", "udp")
                    put("server", host)
                    if (port != null && port > 0) put("server_port", port)
                }
            }
            if (serverHost.isNotBlank() && !isIpLiteral(serverHost) && tag != "dns-local") {
                put("domain_resolver", bootstrapResolver)
            }
            if (!detour.isNullOrBlank()) {
                put("detour", detour)
            }
        }
    }

    private fun hasOverrideDomainDns(overrideJson: String): Boolean {
        val raw = overrideJson.trim()
        if (raw.isEmpty()) return false
        val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return false
        val enabled = (root["enabled"] as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
        if (!enabled) return false
        return listOf("directDns", "remoteDns").any { key ->
            val value = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            value.isNotEmpty() && "domain_resolver" in parseDnsServer(value, "dns-probe", null, BOOTSTRAP_DNS_TAG)
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        val h = host.trim('[', ']')
        if (h.contains(':')) return h.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun JsonObjectBuilder.putDomainResolver(key: String, server: String, strategy: String) {
        if (strategy.isBlank()) {
            put(key, server)
        } else {
            putJsonObject(key) {
                put("server", server)
                put("strategy", strategy)
            }
        }
    }

    private fun buildWireGuardEndpoint(
        c: ProxyConfig,
        tag: String,
        domainResolverTag: String? = null,
        domainResolverStrategy: String = "",
    ): JsonObject = buildJsonObject {
        put("type", if (c.wgAmnezia.isEmpty()) "wireguard" else "amneziawg")
        if (c.wgAmnezia.isNotEmpty()) {
            putJsonObject("amnezia") {
                c.wgAmnezia.forEach { (key, value) -> put(key, value) }
            }
        }
        put("tag", tag)
        if (domainResolverTag != null) {
            putDomainResolver("domain_resolver", domainResolverTag, domainResolverStrategy)
        }
        put("mtu", c.wgMtu.coerceIn(1280, 1500))
        putJsonArray("address") {
            c.wgLocalAddresses.ifEmpty { listOf("10.0.0.2/32") }.forEach { add(it) }
        }
        put("private_key", c.wgPrivateKey)
        putJsonArray("peers") {
            addJsonObject {
                put("address", c.server)
                put("port", c.serverPort)
                put("public_key", c.wgPeerPublicKey)
                if (c.wgPreSharedKey.isNotBlank()) {
                    put("pre_shared_key", c.wgPreSharedKey)
                }
                putJsonArray("allowed_ips") {
                    add("0.0.0.0/0")
                    add("::/0")
                }
                if (c.wgReserved.size == 3) {
                    putJsonArray("reserved") {
                        c.wgReserved.forEach { add(it) }
                    }
                }
            }
        }
    }

    private fun buildOpenConnectEndpoint(
        c: ProxyConfig,
        tag: String,
        domainResolverTag: String? = null,
        domainResolverStrategy: String = "",
    ): JsonObject = buildJsonObject {
        val host = if (c.server.contains(':')) "[${c.server}]" else c.server
        val path = if (c.ocPath.isBlank()) "" else "/" + c.ocPath.trimStart('/')
        put("type", "openconnect")
        put("tag", tag)
        put("server", "https://$host:${c.serverPort}$path")
        if (!domainResolverTag.isNullOrBlank()) {
            putDomainResolver("domain_resolver", domainResolverTag, domainResolverStrategy)
        }
        put("flavor", c.ocFlavor.ifBlank { "anyconnect" })
        put("username", c.username)
        put("password", c.password)
        put("auth_group", c.ocAuthGroup)
        put("cookie", c.ocCookie)
        put("no_udp", c.ocNoUdp)
        putJsonObject("tls") {
            put("server_name", c.sni)
            put("insecure", c.allowInsecure)
            if (c.ocFingerprint.isNotBlank()) put("peer_fingerprint", c.ocFingerprint)
            if (c.ocCa.isNotBlank()) put("certificate_authority", c.ocCa)
            if (c.ocCertificate.isNotBlank()) put("client_certificate", c.ocCertificate)
            if (c.ocKey.isNotBlank()) put("client_key", c.ocKey)
        }
    }

    private fun buildOpenVpnEndpoint(
        c: ProxyConfig,
        tag: String,
        domainResolverTag: String? = null,
        domainResolverStrategy: String = "",
    ): JsonObject = buildJsonObject {
        val mode = c.ovpnMode.trim().lowercase().takeIf { it == "static_key" } ?: "tls"
        val network = c.ovpnNetwork.trim().lowercase().ifBlank { "udp" }
        val port = if (c.serverPort > 0) c.serverPort else 1194
        put("type", "openvpn-client")
        put("tag", tag)
        if (!domainResolverTag.isNullOrBlank()) {
            putDomainResolver("domain_resolver", domainResolverTag, domainResolverStrategy)
        }
        put("server", c.server)
        put("server_port", port)
        put("mode", mode)
        put("network", network)
        if (c.ovpnMtu > 0) put("mtu", c.ovpnMtu.coerceIn(576, 9000))
        val addrs = c.ovpnLocalAddresses.map { it.trim() }.filter { it.isNotEmpty() }
        if (addrs.isNotEmpty()) {
            putJsonArray("address") { addrs.forEach { add(it) } }
        }
        if (c.username.isNotBlank()) put("username", c.username)
        if (c.password.isNotBlank()) put("password", c.password)
        if (c.ovpnCipher.isNotBlank()) put("cipher", c.ovpnCipher.trim())
        val dcs = c.ovpnDataCiphers.map { it.trim() }.filter { it.isNotEmpty() }
        if (dcs.isNotEmpty()) {
            putJsonArray("data_ciphers") { dcs.forEach { add(it) } }
        }
        if (c.ovpnAuth.isNotBlank()) put("auth", c.ovpnAuth.trim())
        if (mode == "static_key") {
            if (c.ovpnStaticKey.isNotBlank()) {
                putJsonArray("static_key") { add(c.ovpnStaticKey.trim()) }
            }
            val kd = c.ovpnKeyDirection.trim().lowercase()
            if (kd == "server" || kd == "client") put("key_direction", kd)
        } else {
            putJsonObject("tls") {
                if (c.sni.isNotBlank()) put("server_name", c.sni.trim())
                if (c.ovpnCaCert.isNotBlank()) {
                    putJsonArray("certificate") { add(c.ovpnCaCert.trim()) }
                }
                val fps = normalizeOpenVpnPeerFingerprints(c.ovpnPeerFingerprints)
                if (fps.isNotEmpty()) {
                    putJsonArray("peer_fingerprint") { fps.forEach { add(it) } }
                }
                if (c.ovpnClientCert.isNotBlank()) {
                    putJsonArray("client_certificate") { add(c.ovpnClientCert.trim()) }
                }
                if (c.ovpnClientKey.isNotBlank()) {
                    putJsonArray("client_key") { add(c.ovpnClientKey.trim()) }
                }
                if (c.allowInsecure) {
                    put("certificate_profile", "insecure")
                }
                if (c.ovpnTlsCryptKey.isNotBlank()) {
                    putJsonObject("control_wrap") {
                        put("type", c.ovpnTlsCryptType.trim().lowercase().ifBlank { "tls_crypt" })
                        putJsonArray("key") { add(c.ovpnTlsCryptKey.trim()) }
                        val kd = c.ovpnKeyDirection.trim().lowercase()
                        if (kd == "server" || kd == "client") put("direction", kd)
                    }
                }
            }
        }
    }

    private fun buildProxyOutbound(
        c: ProxyConfig,
        tag: String,
        domainResolverTag: String? = null,
        domainResolverStrategy: String = "",
    ): JsonObject = buildJsonObject {
        put("tag", tag)
        if (!domainResolverTag.isNullOrBlank()) {
            putDomainResolver("domain_resolver", domainResolverTag, domainResolverStrategy)
        }
        if (c.tcpOnly) {
            when (c.protocol) {
                ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.SHADOWSOCKS,
                ProxyProtocol.SHADOWSOCKSR, ProxyProtocol.TROJAN, ProxyProtocol.SOCKS5,
                ProxyProtocol.HYSTERIA, ProxyProtocol.HYSTERIA2, ProxyProtocol.TUIC -> put("network", "tcp")
                else -> Unit
            }
        }
        when (c.protocol) {
            ProxyProtocol.VLESS -> {
                put("type", "vless")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("uuid", c.uuid)
                val hasVlessEnc = c.vlessEncryption.isNotBlank() && c.vlessEncryption != "none"
                if (hasVlessEnc) {
                    put("encryption", c.vlessEncryption)
                }
                val isXhttp = c.transport.equals("xhttp", true) || c.transport.equals("splithttp", true)
                val effectiveFlow = if (isXhttp || hasVlessEnc) "" else c.flow
                if (effectiveFlow.isNotBlank()) put("flow", effectiveFlow)
                if (c.packetEncoding.isNotBlank()) put("packet_encoding", c.packetEncoding)
                putTlsIfEnabled(c)
                putTransportIfNeeded(c)
                if (effectiveFlow.isBlank()) putMultiplexIfEnabled(c)
            }
            ProxyProtocol.VMESS -> {
                put("type", "vmess")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("uuid", c.uuid)
                put("security", c.security.ifBlank { "auto" })
                put("alter_id", c.alterId)
                putTlsIfEnabled(c)
                putTransportIfNeeded(c)
                putMultiplexIfEnabled(c)
            }
            ProxyProtocol.SHADOWSOCKS -> {
                put("type", "shadowsocks")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("method", SubscriptionCompat.cipher(c.method))
                put("password", c.password)
                if (c.plugin.isNotBlank()) {
                    val plugin = SubscriptionCompat.plugin(c.plugin)
                    put("plugin", plugin)
                    if (c.pluginOpts.isNotBlank()) put("plugin_opts", SubscriptionCompat.pluginOptions(plugin, c.pluginOpts))
                }
                if (c.ssUotVersion > 0) {
                    putJsonObject("udp_over_tcp") {
                        put("enabled", true)
                        put("version", c.ssUotVersion)
                    }
                } else {
                    putMultiplexIfEnabled(c)
                }
            }
            ProxyProtocol.TROJAN -> {
                put("type", "trojan")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("password", c.password)
                putTlsIfEnabled(c, forceTls = true)
                putTransportIfNeeded(c)
                putMultiplexIfEnabled(c)
            }
            ProxyProtocol.HYSTERIA2 -> {
                put("type", "hysteria2")
                put("password", c.password)
                if (c.realmUrl.isNotBlank() || c.realmId.isNotBlank()) {
                    val normRealm = normalizeRealmUrl(c.realmUrl)
                    putJsonObject("realm") {
                        put("server_url", normRealm?.url ?: "")
                        put("realm_id", c.realmId)
                        put("token", c.realmToken)
                        put("ip_version", c.realmIpVersion)
                        // Match the official Realm defaults when the URI has no STUN override.
                        val stun = c.realmStun.ifEmpty {
                            listOf("stun.nextcloud.com:3478", "stun.sip.us:3478", "global.stun.twilio.com:3478")
                        }
                        putJsonArray("stun_servers") { stun.forEach { add(it) } }
                    }
                } else {
                    put("server", c.server)
                    put("server_port", c.serverPort)
                    val ports = normalizeHysteriaPorts(c.serverPorts)
                    if (ports.isNotEmpty()) putJsonArray("server_ports") { ports.forEach { add(it) } }
                    putHopInterval(c.hopInterval)
                }
                if (c.upMbps > 0) put("up_mbps", c.upMbps)
                if (c.downMbps > 0) put("down_mbps", c.downMbps)
                val obfsType = SubscriptionCompat.hysteria2Obfs(c.obfsType)
                if (obfsType.isNotEmpty()) {
                    putJsonObject("obfs") {
                        put("type", obfsType)
                        put("password", c.obfsPassword)
                    }
                }
                // Hysteria2 uses QUIC TLS. A TCP uTLS fingerprint prevents the handshake.
                putTlsIfEnabled(c, forceTls = true, disableUtls = true)
            }
            ProxyProtocol.HYSTERIA -> {
                put("type", "hysteria")
                put("server", c.server)
                put("server_port", c.serverPort)
                val ports = normalizeHysteriaPorts(c.serverPorts)
                if (ports.isNotEmpty()) putJsonArray("server_ports") { ports.forEach { add(it) } }
                putHopInterval(c.hopInterval)
                put("up_mbps", if (c.upMbps > 0) c.upMbps else 50)
                put("down_mbps", if (c.downMbps > 0) c.downMbps else 100)
                if (c.password.isNotEmpty()) put("auth_str", c.password)
                val obfsPw = c.obfsPassword.trim().ifEmpty {
                    val ot = c.obfsType.trim()
                    if (ot.isNotEmpty() && !ot.equals("xplus", true) && !ot.equals("none", true)) ot else ""
                }
                if (obfsPw.isNotEmpty()) put("obfs", obfsPw)
                putTlsIfEnabled(c, forceTls = true)
            }
            ProxyProtocol.ANYTLS -> {
                put("type", "anytls")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("password", c.password)
                normalizeDurationString(c.idleSessionCheckInterval)?.let { put("idle_session_check_interval", it) }
                normalizeDurationString(c.idleSessionTimeout)?.let { put("idle_session_timeout", it) }
                if (c.minIdleSession > 0) put("min_idle_session", c.minIdleSession)
                putTlsIfEnabled(c, forceTls = true)
            }
            ProxyProtocol.SHADOWTLS -> {
                put("type", "shadowtls")
                put("server", c.server)
                put("server_port", c.serverPort)
                val ver = c.protocolVersion.takeIf { it in 1..3 } ?: 3
                put("version", ver)
                if (ver >= 2 && c.password.isNotEmpty()) put("password", c.password)
                putTlsIfEnabled(c, forceTls = true)
            }
            ProxyProtocol.SSH -> {
                put("type", "ssh")
                put("server", c.server)
                put("server_port", if (c.serverPort > 0) c.serverPort else 22)
                put("user", c.username.trim().ifEmpty { "root" })
                if (c.password.isNotEmpty()) put("password", c.password)
                val pk = c.sshPrivateKey.trim()
                if (pk.isNotEmpty()) putJsonArray("private_key") { add(pk) }
                if (c.sshPrivateKeyPassphrase.isNotEmpty()) put("private_key_passphrase", c.sshPrivateKeyPassphrase)
                val hks = c.sshHostKey.map { it.trim() }.filter { it.isNotEmpty() }
                if (hks.isNotEmpty()) putJsonArray("host_key") { hks.forEach { add(it) } }
                val cv = c.sshClientVersion.trim()
                if (cv.isNotEmpty()) put("client_version", cv)
            }
            ProxyProtocol.SNELL -> {
                put("type", "snell")
                put("server", c.server)
                put("server_port", c.serverPort)
                val ver = if (c.protocolVersion == 6) 6 else 4
                put("version", ver)
                put("psk", c.password)
                val uk = c.snellUserKey.trim()
                if (uk.isNotEmpty()) put("userkey", uk)
                if (c.snellReuse) put("reuse", true)
                if (ver == 4) {
                    val om = c.obfsType.trim().lowercase()
                    if (om in listOf("none", "http", "tls")) put("obfs_mode", om)
                    val oh = c.transportHost.trim()
                    if (oh.isNotEmpty()) put("obfs_host", oh)
                } else {
                    val sm = c.snellMode.trim().lowercase()
                    if (sm in listOf("default", "unshaped", "unsafe-raw")) put("mode", sm)
                }
            }
            ProxyProtocol.TUIC -> {
                put("type", "tuic")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("uuid", c.uuid)
                put("password", c.password)
                put("congestion_control", c.congestionControl.ifBlank { "bbr" })
                put("udp_relay_mode", c.udpRelayMode.ifBlank { "native" })
                if (c.zeroRttHandshake) put("zero_rtt_handshake", true)
                putTlsIfEnabled(c, forceTls = true)
            }
            ProxyProtocol.NAIVE -> {
                put("type", "naive")
                put("server", c.server)
                put("server_port", c.serverPort)
                if (c.username.isNotBlank()) put("username", c.username)
                if (c.password.isNotBlank()) put("password", c.password)
                if (c.naiveQuic) put("quic", true)
                if (c.naiveInsecureConcurrency > 0) put("insecure_concurrency", c.naiveInsecureConcurrency)
                if (c.naiveUot) {
                    putJsonObject("udp_over_tcp") {
                        put("enabled", true)
                        put("version", if (c.naiveUotVersion == 1) 1 else 2)
                    }
                }
                putTlsIfEnabled(c, forceTls = true)
            }
            ProxyProtocol.SHADOWSOCKSR -> {
                put("type", "shadowsocksr")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("method", c.method.ifBlank { "aes-256-cfb" })
                put("password", c.password)
                put("protocol", c.ssrProtocol.ifBlank { "origin" })
                if (c.ssrProtocolParam.isNotBlank()) put("protocol_param", c.ssrProtocolParam.trim())
                put("obfs", c.ssrObfs.ifBlank { "plain" })
                if (c.ssrObfsParam.isNotBlank()) put("obfs_param", c.ssrObfsParam.trim())
            }
            ProxyProtocol.JUICITY -> {
                put("type", "juicity")
                put("server", c.server)
                put("server_port", c.serverPort)
                put("uuid", c.uuid)
                put("password", c.password)
                put("congestion_control", c.congestionControl.ifBlank { "bbr" })
                if (c.juicityPinnedCertSha256.isNotBlank()) {
                    put("pinned_certchain_sha256", c.juicityPinnedCertSha256.trim())
                }
                putTlsIfEnabled(c, forceTls = true, disableUtls = true)
            }
            ProxyProtocol.MIERU -> {
                put("type", "mieru")
                put("server", c.server)
                if (c.mieruPortRange.isNotBlank()) {
                    put("port_range", c.mieruPortRange.trim())
                } else {
                    put("server_port", c.serverPort)
                }
                val tr = c.mieruTransport.trim().uppercase().takeIf { it == "UDP" } ?: "TCP"
                put("transport", tr)
                put("username", c.username)
                put("password", c.password)
                if (c.mieruMultiplexing.isNotBlank()) put("multiplexing", c.mieruMultiplexing.trim())
                if (c.mieruHandshakeMode.isNotBlank()) put("handshake_mode", c.mieruHandshakeMode.trim())
                if (c.mieruTrafficPattern.isNotBlank()) put("traffic_pattern", c.mieruTrafficPattern.trim())
                if (c.mieruMtu > 0) put("mtu", c.mieruMtu.coerceIn(576, 1500))
                if (c.mieruDialerProtocol.isNotBlank() || c.mieruDialerHost.isNotBlank() || c.mieruDialerPort > 0) {
                    putJsonObject("dialer") {
                        put("protocol", c.mieruDialerProtocol.trim().lowercase())
                        put("host", c.mieruDialerHost.trim())
                        put("port", c.mieruDialerPort)
                        if (c.mieruDialerUdpAssociate) put("socks5_udp_associate", true)
                        if (c.mieruDialerUsername.isNotEmpty()) put("username", c.mieruDialerUsername)
                        if (c.mieruDialerPassword.isNotEmpty()) put("password", c.mieruDialerPassword)
                    }
                }
            }
            ProxyProtocol.TRUSTTUNNEL -> {
                put("type", "trusttunnel")
                put("server", c.server)
                put("server_port", c.serverPort)
                if (c.username.isNotBlank()) put("username", c.username)
                if (c.password.isNotBlank()) put("password", c.password)
                if (c.trustTunnelQuic) {
                    put("quic", true)
                    if (c.congestionControl.isNotBlank()) put("congestion_control", c.congestionControl.trim())
                }
                if (c.trustTunnelHealthCheck) put("health_check", true)
                putTlsIfEnabled(c, forceTls = true, disableUtls = c.trustTunnelQuic)
            }
            ProxyProtocol.MASQUE -> {
                put("type", "masque")
                put("server", c.server)
                put("server_port", if (c.serverPort > 0) c.serverPort else 2408)
                if (c.masquePrivateKey.isNotBlank()) put("private_key", c.masquePrivateKey.trim())
                if (c.masquePublicKey.isNotBlank()) put("public_key", c.masquePublicKey.trim())
                val addrs = c.masqueLocalAddresses.map { it.trim() }.filter { it.isNotEmpty() }
                if (addrs.isNotEmpty()) {
                    putJsonArray("local_address") { addrs.forEach { add(it) } }
                }
                if (c.masqueUri.isNotBlank()) put("uri", c.masqueUri.trim())
                if (c.masqueMtu > 0) put("mtu", c.masqueMtu.coerceIn(1200, 1500))
                val masqueNet = c.masqueNetwork.trim().lowercase()
                if (masqueNet.isNotEmpty()) put("transport", masqueNet)
                if (c.congestionControl.isNotBlank()) put("congestion_control", c.congestionControl.trim())
                putTlsIfEnabled(c, forceTls = true, disableUtls = true)
            }
            ProxyProtocol.SOCKS5 -> {
                put("type", "socks")
                put("server", c.server)
                put("server_port", c.serverPort)
                val ver = c.socksVersion.trim().lowercase().takeIf { it in listOf("4", "4a", "5") } ?: "5"
                put("version", ver)
                if (c.username.isNotBlank()) put("username", c.username)
                if (c.password.isNotBlank()) put("password", c.password)
            }
            ProxyProtocol.HTTP -> {
                put("type", "http")
                put("server", c.server)
                put("server_port", c.serverPort)
                if (c.username.isNotBlank()) put("username", c.username)
                if (c.password.isNotBlank()) put("password", c.password)
                putTlsIfEnabled(c)
            }
            else -> {
                put("type", "direct")
            }
        }
    }

    private fun normalizeHysteriaPorts(raw: List<String>): List<String> = buildList {
        for (entry in raw) {
            entry.split(',', ';', ' ', '\t').forEach { part ->
                val tok = part.trim().replace('-', ':')
                if (tok.isEmpty()) return@forEach
                if (tok.contains(':')) {
                    add(tok)
                } else {
                    val p = tok.toIntOrNull()
                    if (p != null && p in 1..65535) add("$p:$p")
                }
            }
        }
    }

    private fun JsonObjectBuilder.putHopInterval(raw: String) {
        if (raw.isBlank()) return
        val lower = normalizeDurationString(raw.substringBefore('-'))
        val upper = normalizeDurationString(raw.substringAfter('-', ""))
        require(lower != null && ('-' !in raw || (upper != null && '-' !in upper))) { "Invalid hop interval" }
        put("hop_interval", lower)
        if (upper != null) put("hop_interval_max", upper)
    }

    private fun normalizeDurationString(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val n = s.toIntOrNull()
        return if (n != null && n > 0) "${n}s" else s
    }

    internal fun normalizeOpenVpnPeerFingerprint(raw: String): String {
        var s = raw.trim().trim('"', '\'').trim()
        if (s.isEmpty()) return ""
        val lower = s.lowercase()
        for (prefix in listOf("sha256:", "sha-256:", "sha256=", "sha-256=")) {
            if (lower.startsWith(prefix)) {
                s = s.substring(prefix.length).trim()
                break
            }
        }
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch == ':' || ch == '-' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') continue
            sb.append(if (ch in 'A'..'Z') (ch.code + ('a'.code - 'A'.code)).toChar() else ch)
        }
        return sb.toString()
    }

    internal fun normalizeOpenVpnPeerFingerprints(raw: List<String>): List<String> {
        if (raw.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>(raw.size)
        for (item in raw) {
            val norm = normalizeOpenVpnPeerFingerprint(item)
            if (norm.isNotEmpty()) seen.add(norm)
        }
        return seen.toList()
    }

    private fun JsonObjectBuilder.putTlsIfEnabled(
        c: ProxyConfig,
        forceTls: Boolean = false,
        disableUtls: Boolean = false,
    ) {
        if (!forceTls && !c.tlsEnabled && !c.realityEnabled) return
        putJsonObject("tls") {
            put("enabled", true)
            val sni = c.sni.ifBlank {
                when {
                    c.protocol == ProxyProtocol.MASQUE -> ""
                    c.protocol == ProxyProtocol.HYSTERIA2 && c.realmUrl.isNotBlank() ->
                        normalizeRealmUrl(c.realmUrl)?.host ?: c.server
                    else -> c.server
                }
            }
            if (sni.isNotBlank()) put("server_name", sni)
            if (c.allowInsecure) put("insecure", true)
            if (c.tlsCertificate.isNotBlank()) {
                putJsonArray("certificate") { add(c.tlsCertificate.trim()) }
            }
            if (c.alpn.isNotEmpty()) {
                putJsonArray("alpn") { c.alpn.forEach { add(it) } }
            }
            if (!disableUtls) {
                val fp = c.utlsFingerprint.ifBlank { if (c.realityEnabled) "chrome" else "" }
                if (fp.isNotBlank()) {
                    putJsonObject("utls") {
                        put("enabled", true)
                        put("fingerprint", fp)
                    }
                }
            }
            if (c.realityEnabled && c.realityPublicKey.isNotBlank()) {
                putJsonObject("reality") {
                    put("enabled", true)
                    put("public_key", c.realityPublicKey)
                    if (c.realityShortId.isNotBlank()) put("short_id", c.realityShortId)
                }
            }
            if (c.echEnabled) {
                putJsonObject("ech") {
                    put("enabled", true)
                    if (c.echConfig.isNotBlank()) {
                        putJsonArray("config") { add(c.echConfig.trim()) }
                    }
                    if (c.echQueryServerName.isNotBlank()) {
                        put("query_server_name", c.echQueryServerName.trim())
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.putMultiplexIfEnabled(c: ProxyConfig) {
        if (!c.muxEnabled) return
        val proto = c.muxProtocol.trim().lowercase().takeIf { it in listOf("h2mux", "smux", "yamux") } ?: "h2mux"
        putJsonObject("multiplex") {
            put("enabled", true)
            put("protocol", proto)
            if (c.muxMaxConnections > 0) put("max_connections", c.muxMaxConnections)
            if (c.muxMinStreams > 0) put("min_streams", c.muxMinStreams)
            if (c.muxMaxStreams > 0) put("max_streams", c.muxMaxStreams)
            if (c.muxPadding) put("padding", true)
        }
    }

    private fun JsonObjectBuilder.putTransportHeaders(c: ProxyConfig, includeHost: Boolean) {
        if (c.transportHeaders.isEmpty() && (!includeHost || c.transportHost.isBlank())) return
        putJsonObject("headers") {
            c.transportHeaders.forEach { (name, values) ->
                putJsonArray(name) { values.forEach { add(it) } }
            }
            if (includeHost && c.transportHost.isNotBlank()) put("Host", c.transportHost)
        }
    }

    private fun JsonObjectBuilder.putTransportIfNeeded(c: ProxyConfig) {
        when (c.transport.lowercase()) {
            "ws" -> putJsonObject("transport") {
                put("type", "ws")
                // Keep signed query parameters byte-for-byte when extracting Xray's ed option.
                var size = c.wsEarlyData
                var header = c.wsEarlyDataHeader
                val path = c.transportPath.substringBefore('?')
                val query = c.transportPath.substringAfter('?', "").split('&').filterNot { item ->
                    val ed = item.removePrefix("ed=").toIntOrNull()
                    if (!item.startsWith("ed=") || ed == null || ed !in 1..1048576) return@filterNot false
                    if (size <= 0) size = ed
                    if (header.isBlank()) header = "Sec-WebSocket-Protocol"
                    true
                }.joinToString("&")
                val fullPath = if (query.isBlank()) path else "$path?$query"
                if (fullPath.isNotBlank()) put("path", fullPath)
                if (size > 0) {
                    put("max_early_data", size)
                    put("early_data_header_name", header)
                }
                putTransportHeaders(c, includeHost = true)
            }
            "grpc" -> putJsonObject("transport") {
                put("type", "grpc")
                if (c.grpcServiceName.isNotBlank()) put("service_name", c.grpcServiceName)
            }
            "http", "h2" -> putJsonObject("transport") {
                put("type", "http")
                if (c.httpMethod.isNotBlank()) put("method", c.httpMethod)
                putTransportHeaders(c, includeHost = false)
                if (c.transportPath.isNotBlank()) put("path", c.transportPath)
                if (c.transportHost.isNotBlank()) {
                    putJsonArray("host") { add(c.transportHost) }
                }
            }
            "httpupgrade" -> putJsonObject("transport") {
                put("type", "httpupgrade")
                if (c.transportPath.isNotBlank()) put("path", c.transportPath)
                if (c.transportHost.isNotBlank()) put("host", c.transportHost)
            }
            "quic" -> putJsonObject("transport") {
                put("type", "quic")
            }
            "xhttp", "splithttp" -> putJsonObject("transport") {
                put("type", "xhttp")
                if (c.transportPath.isNotBlank()) put("path", c.transportPath)
                if (c.transportHost.isNotBlank()) put("host", c.transportHost)
                if (c.xhttpMode.isNotBlank()) put("mode", c.xhttpMode.trim())
                if (c.xhttpExtra.isNotBlank()) {
                    runCatching { prettyJson.parseToJsonElement(c.xhttpExtra.trim()) }
                        .getOrNull()
                        ?.let { put("extra", it) }
                }
            }
        }
    }

    private fun resolveRouteFinal(
        mode: OutboundMode,
        target: String,
        compiled: com.hacrubin.hacbox.data.model.TopologyCompileResultDto? = null,
    ): String {
        if (mode == OutboundMode.DIRECT) return "direct"
        val fallback = compiled?.finalOutbound?.ifBlank { compiled.primaryTag }?.ifBlank { "proxy" } ?: "proxy"
        if (mode != OutboundMode.RULE) return fallback
        val ref = target.trim()
        return when {
            ref.equals("direct", ignoreCase = true) -> "direct"
            ref.equals("block", ignoreCase = true) -> "block"
            ref.startsWith("pg:") -> compiled?.ruleOutboundMap?.get(ref)
                ?.takeIf { it == ref.removePrefix("pg:") } ?: "block"
            ref.startsWith("node:") -> compiled?.ruleOutboundMap?.get(ref)
                ?.takeIf { tag -> compiled.tagToProfileId[tag]?.let { "node:$it" } == ref } ?: "block"
            else -> fallback
        }
    }

    // A reject is a rule action, not an outbound tag. Keep it after all explicit rules.
    private fun JsonArrayBuilder.addFinalReject() {
        addJsonObject {
            put("action", "reject")
            put("no_drop", true)
        }
    }

    private fun resolveEffectiveRuleOutbound(
        rawOutbound: String,
        primaryTag: String,
        outboundMap: Map<String, String>,
    ): String {
        val trimmed = rawOutbound.trim()
        if (trimmed.isEmpty() || trimmed.equals("direct", ignoreCase = true)) return "direct"
        if (trimmed.equals("block", ignoreCase = true)) return "block"
        outboundMap[trimmed]?.takeIf { it.isNotBlank() }?.let { return it }
        if (trimmed.equals("proxy", ignoreCase = true)) return primaryTag.ifBlank { "proxy" }
        return trimmed
    }

    private fun isGlobalQuicBlockRule(r: RoutingRuleEntity): Boolean =
        r.enabled &&
            r.outbound.equals("block", ignoreCase = true) &&
            r.network.trim().equals("udp", ignoreCase = true) &&
            splitTokens(r.ports).contains("443") &&
            splitTokens(r.domains).isEmpty() &&
            splitTokens(r.domainSuffixes).isEmpty() &&
            splitTokens(r.domainKeywords).isEmpty() &&
            splitTokens(r.ipCidrs).isEmpty() &&
            splitTokens(r.ruleSets).isEmpty() &&
            splitTokens(r.packages).isEmpty()

    private fun rulesCanOverlap(a: RoutingRuleEntity, b: RoutingRuleEntity): Boolean {
        val netA = a.network.trim().lowercase()
        val netB = b.network.trim().lowercase()
        if ((netA == "tcp" || netA == "udp") && (netB == "tcp" || netB == "udp") && netA != netB) {
            return false
        }
        val portsA = splitTokens(a.ports).mapNotNull { it.toIntOrNull()?.takeIf { p -> p in 1..65535 } }.toSet()
        val portsB = splitTokens(b.ports).mapNotNull { it.toIntOrNull()?.takeIf { p -> p in 1..65535 } }.toSet()
        if (portsA.isNotEmpty() && portsB.isNotEmpty() && portsA.none { it in portsB }) {
            return false
        }
        val pkgsA = splitTokens(a.packages).map { it.lowercase() }.toSet()
        val pkgsB = splitTokens(b.packages).map { it.lowercase() }.toSet()
        if (pkgsA.isNotEmpty() && pkgsB.isNotEmpty() && pkgsA.none { it in pkgsB }) {
            return false
        }
        return true
    }

    internal fun validateRuleSetDependencies(
        enabledRules: List<RoutingRuleEntity>,
        availableRuleSets: Set<String>,
        finalOutbound: String,
        primaryTag: String = "proxy",
        outboundMap: Map<String, String> = emptyMap(),
    ) {
        val finalOut = resolveEffectiveRuleOutbound(finalOutbound, primaryTag, outboundMap)
        for (i in enabledRules.indices) {
            val rule = enabledRules[i]
            if (!rule.enabled) continue
            val ruleOut = resolveEffectiveRuleOutbound(rule.outbound, primaryTag, outboundMap)
            if (ruleOut.equals("direct", ignoreCase = true)) continue
            val missing = splitTokens(rule.ruleSets)
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() && it !in availableRuleSets }
                .distinct()
            if (missing.isEmpty()) continue
            var canAlterOutbound = !ruleOut.equals(finalOut, ignoreCase = true)
            if (!canAlterOutbound) {
                for (j in (i + 1) until enabledRules.size) {
                    val later = enabledRules[j]
                    if (!later.enabled) continue
                    val laterOut = resolveEffectiveRuleOutbound(later.outbound, primaryTag, outboundMap)
                    if (laterOut.equals(ruleOut, ignoreCase = true)) continue
                    if (!rulesCanOverlap(rule, later)) continue
                    if (buildRouteRules(later, availableRuleSets).isNotEmpty()) {
                        canAlterOutbound = true
                        break
                    }
                }
            }
            if (canAlterOutbound) {
                val label = rule.name.trim().ifBlank { "#${rule.id}" }
                throw MissingRuleSetsException(
                    "Missing required rule-set(s) [${missing.joinToString(", ")}] for rule \"$label\"; download the rule-set or disable the rule",
                )
            }
        }
    }

    private fun buildRouteRules(
        rule: RoutingRuleEntity,
        availableRuleSets: Set<String>,
    ): List<JsonObject> {
        val domains = splitTokens(rule.domains)
        val suffixes = splitTokens(rule.domainSuffixes)
        val keywords = splitTokens(rule.domainKeywords)
        val cidrs = splitTokens(rule.ipCidrs)
        val requestedRuleSets = splitTokens(rule.ruleSets)
        val ruleSets = requestedRuleSets.map { it.trim().lowercase() }.filter { it in availableRuleSets }
        val ports = splitTokens(rule.ports).mapNotNull { it.toIntOrNull() }
        val pkgs = splitTokens(rule.packages)
        val net = rule.network.trim().lowercase()

        val hasManualTargets = domains.isNotEmpty() || suffixes.isNotEmpty() || keywords.isNotEmpty() || cidrs.isNotEmpty()
        val hasRuleSets = ruleSets.isNotEmpty()
        val hasFilters = ports.isNotEmpty() || pkgs.isNotEmpty() || net == "tcp" || net == "udp"

        if (!hasManualTargets && !hasRuleSets && !hasFilters) {
            return emptyList()
        }

        fun JsonObjectBuilder.putCommonFiltersAndAction() {
            if (ports.isNotEmpty()) put("port", JsonArray(ports.map { JsonPrimitive(it) }))
            if (pkgs.isNotEmpty()) put("package_name", JsonArray(pkgs.map { JsonPrimitive(it) }))
            if (net == "tcp" || net == "udp") put("network", net)
            if (rule.outbound.equals("block", ignoreCase = true)) {
                put("action", "reject")
                // Prevent sing-box RuleActionReject from silently switching to blackhole ErrDrop
                // after >50 hits / 30s so QUIC UDP:443 & ad requests fall back immediately.
                put("no_drop", true)
            } else {
                put("action", "route")
                put("outbound", rule.outbound.ifBlank { "direct" })
            }
        }

        val out = mutableListOf<JsonObject>()
        if (hasRuleSets) {
            out += buildJsonObject {
                put("rule_set", JsonArray(ruleSets.map { JsonPrimitive(it) }))
                putCommonFiltersAndAction()
            }
        }
        if (hasManualTargets) {
            out += buildJsonObject {
                if (domains.isNotEmpty()) put("domain", JsonArray(domains.map { JsonPrimitive(it) }))
                if (suffixes.isNotEmpty()) put("domain_suffix", JsonArray(suffixes.map { JsonPrimitive(it) }))
                if (keywords.isNotEmpty()) put("domain_keyword", JsonArray(keywords.map { JsonPrimitive(it) }))
                if (cidrs.isNotEmpty()) put("ip_cidr", JsonArray(cidrs.map { JsonPrimitive(it) }))
                putCommonFiltersAndAction()
            }
        }
        // Never silently strip missing rule_set constraints and emit a broadened filters-only rule
        // (e.g., package_name + missing rule_set must NOT become package_name-only direct).
        if (requestedRuleSets.isEmpty() && !hasRuleSets && !hasManualTargets && hasFilters) {
            out += buildJsonObject {
                putCommonFiltersAndAction()
            }
        }
        return out
    }

    fun buildRuntimeConfigFromTopology(
        compiled: com.hacrubin.hacbox.data.model.TopologyCompileResultDto,
        settings: AppSettings,
        rules: List<RoutingRuleEntity>,
        ruleSetPaths: Map<String, String> = emptyMap(),
        underlyingIpv6Available: Boolean = true,
        defaultFinalOutbound: String = "proxy",
        overrideRuleSets: List<String> = emptyList(),
        deferredRuleSets: Set<String> = emptySet(),
    ): String {
        val isDirectOnly = settings.outboundMode == OutboundMode.DIRECT
        if (settings.tailscale.enabled) {
            require(isValidTailscaleControlUrl(settings.tailscale.controlUrl)) {
                "Invalid Tailscale control URL: must be a valid http:// or https:// URL."
            }
        }
        val enabledRules = if (settings.outboundMode == OutboundMode.RULE) {
            rules.filter {
                it.enabled && (settings.tailscale.enabled || !it.outbound.trim().equals(TAILSCALE_ENDPOINT_TAG, ignoreCase = true))
            }
        } else {
            emptyList()
        }
        val blockQuicEnabled = rules.any(::isGlobalQuicBlockRule)
        val normalizedRuleSetPaths = ruleSetPathsForValidation(ruleSetPaths, deferredRuleSets)
        val activeRuleSetTags = linkedSetOf<String>()
        if (settings.policyGroupsEnabled && settings.outboundMode == OutboundMode.RULE) {
            overrideRuleSets.filterTo(activeRuleSetTags) { it in normalizedRuleSetPaths }
        }
        enabledRules.forEach { r ->
            splitTokens(r.ruleSets).forEach { rawTag ->
                val tag = rawTag.trim().lowercase()
                if (normalizedRuleSetPaths.containsKey(tag)) {
                    activeRuleSetTags += tag
                }
            }
        }
        val useFakeIp = settings.enableFakeDns &&
            settings.serviceMode == ServiceMode.VPN &&
            !isDirectOnly
        val tunIpv6 = effectiveTunIpv6Enabled(settings.ipv6Mode, underlyingIpv6Available, settings.tunIpv6Enabled)
        val directIpv6 = effectiveDirectIpv6Enabled(settings.ipv6Mode, underlyingIpv6Available)
        val clientInbounds = buildList {
            if (settings.serviceMode == ServiceMode.VPN) add("tun-in")
            add("mixed-in")
        }
        val serverStrat = settings.serverDomainStrategy.singBoxValue
        val primaryTag = compiled.primaryTag.ifBlank { "proxy" }
        val usedTagsLower = mutableSetOf("direct", "block")
        compiled.outbounds.forEach { el ->
            (el as? JsonObject)?.get("tag")?.let { (it as? JsonPrimitive)?.content }
                ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { usedTagsLower += it }
        }
        compiled.endpoints.forEach { el ->
            (el as? JsonObject)?.get("tag")?.let { (it as? JsonPrimitive)?.content }
                ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { usedTagsLower += it }
        }
        val usedDnsTagsLower = mutableSetOf(
            "dns-remote", "dns-direct", "dns-local", "dns-fakeip",
            NODE_DEFAULT_DNS_TAG, PHYSICAL_DNS_TAG, BOOTSTRAP_DNS_TAG,
        )
        compiled.nodeDnsServers.keys.forEach { k ->
            k.trim().lowercase().takeIf { it.isNotEmpty() }?.let { usedDnsTagsLower += it }
        }
        val resolvedTsTag = if (settings.tailscale.enabled) resolveTailscaleEndpointTag(usedTagsLower) else TAILSCALE_ENDPOINT_TAG
        val resolvedTsDnsTag = if (settings.tailscale.enabled) resolveTailscaleDnsTag(usedDnsTagsLower) else TAILSCALE_DNS_TAG
        val effectiveRuleOutboundMap = if (settings.tailscale.enabled && resolvedTsTag != TAILSCALE_ENDPOINT_TAG) {
            compiled.ruleOutboundMap.mapValues { (k, v) ->
                if (k.trim().equals(TAILSCALE_ENDPOINT_TAG, ignoreCase = true)) resolvedTsTag else v
            }
        } else {
            compiled.ruleOutboundMap
        }

        val resolvedFinal = resolveRouteFinal(settings.outboundMode, defaultFinalOutbound, compiled)
        if (settings.outboundMode == OutboundMode.RULE) {
            validateRuleSetDependencies(
                enabledRules = enabledRules,
                availableRuleSets = activeRuleSetTags + deferredRuleSets,
                finalOutbound = resolvedFinal,
                primaryTag = primaryTag,
                outboundMap = effectiveRuleOutboundMap,
            )
        }

        val root = buildJsonObject {
            putJsonObject("log") {
                put("level", "info")
                put("timestamp", false)
            }

            // Always keep store_dns=false on Android to avoid per-query bbolt fdatasync flash writes.
            if (useFakeIp || compiled.multiGroupMode) {
                putJsonObject("experimental") {
                    putJsonObject("cache_file") {
                        put("enabled", true)
                        if (useFakeIp) {
                            put("store_fakeip", true)
                            put("store_rdrc", true)
                        }
                        put("store_dns", false)
                    }
                }
            }

            put(
                "dns",
                buildDnsObject(
                    settings = settings,
                    rules = enabledRules,
                    includeRemote = !isDirectOnly,
                    availableRuleSets = activeRuleSetTags,
                    extraNodeDnsServers = compiled.nodeDnsServers,
                    suppressHttpsSvcb = useFakeIp || blockQuicEnabled,
                    enableOptimistic = settings.serviceMode == ServiceMode.VPN,
                    remoteDetourTag = primaryTag,
                    tunIpv6Enabled = tunIpv6,
                    directIpv6Enabled = directIpv6,
                    clientInbounds = clientInbounds,
                    includeLocalDnsSuffixes = settings.outboundMode != OutboundMode.GLOBAL,
                    includeTailscale = settings.tailscale.enabled,
                    tailscaleEndpointTag = resolvedTsTag,
                    tailscaleDnsTag = resolvedTsDnsTag,
                ),
            )

            putJsonArray("inbounds") {
                if (settings.serviceMode == ServiceMode.VPN) {
                    val tunV4 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet4(settings.tunInet4Address)
                    val tunV6 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet6(settings.tunInet6Address)
                    addJsonObject {
                        put("type", "tun")
                        put("tag", "tun-in")
                        putJsonArray("address") {
                            add(tunV4.cidr)
                            if (tunIpv6) add(tunV6.cidr)
                        }
                        put("mtu", settings.tunMtu.coerceIn(1280, 9000))
                        put("auto_route", true)
                        put("strict_route", settings.strictRoute)
                        put("stack", settings.tunStack.ifBlank { "gvisor" })
                        put("udp_timeout", "1m")
                    }
                }
                addJsonObject {
                    put("type", "mixed")
                    put("tag", "mixed-in")
                    put("listen", if (settings.allowLan) "0.0.0.0" else "127.0.0.1")
                    put("listen_port", settings.mixedPort.coerceIn(1024, 65535))
                }
            }

            val allEndpoints = buildList<kotlinx.serialization.json.JsonElement> {
                addAll(compiled.endpoints)
                if (settings.tailscale.enabled) {
                    add(
                        buildTailscaleEndpoint(
                            settings.tailscale,
                            detourTag = if (!isDirectOnly) primaryTag else "",
                            endpointTag = resolvedTsTag,
                        ),
                    )
                }
            }
            if (allEndpoints.isNotEmpty()) {
                putJsonArray("endpoints") {
                    allEndpoints.forEach { add(it) }
                }
            }

            putJsonArray("outbounds") {
                compiled.outbounds.forEach { add(it) }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                    val directStrat = settings.directDnsStrategy.singBoxValue
                        .ifBlank { if (!directIpv6) "ipv4_only" else "" }
                    putDomainResolver("domain_resolver", "dns-direct", directStrat)
                }
            }

            putJsonObject("route") {
                put("auto_detect_interface", true)
                val defaultResolverServer = compiled.defaultResolverServer
                    .ifBlank { NODE_DEFAULT_DNS_TAG }
                    .let { if (it == "dns-direct" && !isDirectOnly) NODE_DEFAULT_DNS_TAG else it }
                putDomainResolver("default_domain_resolver", defaultResolverServer, serverStrat)
                put("final", if (resolvedFinal == "block") primaryTag else resolvedFinal)
                if (activeRuleSetTags.isNotEmpty()) {
                    putJsonArray("rule_set") {
                        activeRuleSetTags.forEach { tag ->
                            addRuleSetDefinition(tag, normalizedRuleSetPaths.getValue(tag))
                        }
                    }
                }
                putJsonArray("rules") {
                    addJsonObject {
                        put("port", JsonArray(listOf(JsonPrimitive(53))))
                        put("action", "hijack-dns")
                    }
                    if (settings.sniffEnabled || settings.enableFakeDns) {
                        addJsonObject { put("action", "sniff") }
                    }
                    addJsonObject {
                        put("protocol", "dns")
                        put("action", "hijack-dns")
                    }
                    if (settings.tailscale.enabled) {
                        addTailscaleRouteRules(resolvedTsTag)
                    }
                    if (settings.outboundMode != OutboundMode.GLOBAL && !(settings.resolveDestination && !settings.enableFakeDns)) {
                        val localDnsSuffixes = normalizeDomainSuffixTokens(settings.localDnsDomainSuffixes)
                        if (localDnsSuffixes.isNotEmpty()) {
                            add(buildLocalDnsResolveRule(localDnsSuffixes, settings, directIpv6))
                        }
                    }
                    if (settings.resolveDestination && !settings.enableFakeDns) {
                        addJsonObject {
                            put("action", "resolve")
                            val resolveStrat = settings.remoteDnsStrategy.singBoxValue
                                .ifBlank { settings.ipv6Mode.dnsStrategy }
                            if (resolveStrat.isNotBlank()) {
                                put("strategy", resolveStrat)
                            }
                        }
                    }
                    if (settings.outboundMode == OutboundMode.GLOBAL && blockQuicEnabled) {
                        addJsonObject {
                            put("port", JsonArray(listOf(JsonPrimitive(443))))
                            put("network", "udp")
                            put("action", "reject")
                            put("no_drop", true)
                        }
                    }
                    if (settings.outboundMode != OutboundMode.GLOBAL) {
                        if (settings.bypassLanInCore) {
                            addJsonObject {
                                put("ip_is_private", true)
                                put("action", "route")
                                put("outbound", "direct")
                            }
                        }
                        if (settings.outboundMode == OutboundMode.RULE) {
                            enabledRules.forEach { rule ->
                                val resolvedOb = if (settings.tailscale.enabled &&
                                    rule.outbound.trim().equals(TAILSCALE_ENDPOINT_TAG, ignoreCase = true)
                                ) {
                                    resolvedTsTag
                                } else {
                                    effectiveRuleOutboundMap[rule.outbound]
                                        ?: if (rule.outbound.equals("proxy", ignoreCase = true)) primaryTag else rule.outbound
                                }
                                buildRouteRules(rule.copy(outbound = resolvedOb), activeRuleSetTags).forEach { add(it) }
                            }
                            if (resolvedFinal == "block") addFinalReject()
                        }
                    }
                }
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    fun buildUrlTestConfigFromTopology(
        compiled: com.hacrubin.hacbox.data.model.TopologyCompileResultDto,
        settings: AppSettings,
    ): String {
        val serverStrat = settings.serverDomainStrategy.singBoxValue
        val root = buildJsonObject {
            putJsonObject("log") {
                put("level", "error")
                put("timestamp", false)
            }
            put(
                "dns",
                buildDnsObject(
                    settings = settings,
                    rules = emptyList(),
                    includeRemote = false,
                    extraNodeDnsServers = compiled.nodeDnsServers,
                ),
            )
            if (compiled.endpoints.isNotEmpty()) {
                putJsonArray("endpoints") {
                    compiled.endpoints.forEach { add(it) }
                }
            }
            putJsonArray("outbounds") {
                compiled.outbounds.forEach { add(it) }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                }
            }
            putJsonObject("route") {
                put("auto_detect_interface", true)
                val defaultResolver = compiled.defaultResolverServer
                    .ifBlank { NODE_DEFAULT_DNS_TAG }
                    .let { if (it == "dns-direct") NODE_DEFAULT_DNS_TAG else it }
                putDomainResolver("default_domain_resolver", defaultResolver, serverStrat)
                put("final", "direct")
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    const val TAILSCALE_ENDPOINT_TAG = "tailscale"
    const val TAILSCALE_DNS_TAG = "dns-tailscale"

    fun resolveTailscaleEndpointTag(usedLower: Set<String>): String {
        if (TAILSCALE_ENDPOINT_TAG !in usedLower) return TAILSCALE_ENDPOINT_TAG
        val base = "__hacbox_tailscale"
        if (base !in usedLower) return base
        var idx = 2
        while ("${base}_$idx" in usedLower) idx++
        return "${base}_$idx"
    }

    fun resolveTailscaleDnsTag(usedLower: Set<String>): String {
        if (TAILSCALE_DNS_TAG !in usedLower) return TAILSCALE_DNS_TAG
        val base = "__hacbox_dns_tailscale"
        if (base !in usedLower) return base
        var idx = 2
        while ("${base}_$idx" in usedLower) idx++
        return "${base}_$idx"
    }

    fun isValidTailscaleControlUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private fun defaultAndroidTailscaleHostname(): String {
        val model = runCatching { android.os.Build.MODEL }.getOrNull().orEmpty().trim()
        if (model.isEmpty()) return ""
        return model
            .replace(Regex("[^A-Za-z0-9-]+"), "-")
            .trim('-')
            .take(63)
    }

    private fun buildTailscaleEndpoint(
        cfg: com.hacrubin.hacbox.data.model.TailscaleConfig,
        detourTag: String,
        endpointTag: String = TAILSCALE_ENDPOINT_TAG,
    ): JsonObject = buildJsonObject {
        val resolvedTag = endpointTag.trim().ifEmpty { TAILSCALE_ENDPOINT_TAG }
        put("type", "tailscale")
        put("tag", resolvedTag)
        put("state_directory", "tailscale")
        put("udp_timeout", "5m")
        val hostname = cfg.hostname.trim().ifEmpty { defaultAndroidTailscaleHostname() }
        if (hostname.isNotEmpty()) put("hostname", hostname)
        val controlUrl = cfg.controlUrl.trim()
        if (controlUrl.isNotEmpty()) put("control_url", controlUrl)
        val authKey = cfg.authKey.trim()
        if (authKey.isNotEmpty()) put("auth_key", authKey)
        if (cfg.ephemeral) put("ephemeral", true)
        if (cfg.acceptRoutes) put("accept_routes", true)
        val exitNode = cfg.exitNode.trim()
        if (exitNode.isNotEmpty()) put("exit_node", exitNode)
        if (cfg.exitNodeAllowLanAccess) put("exit_node_allow_lan_access", true)
        val detour = detourTag.trim()
        if (cfg.detourMode.equals("PROXY", ignoreCase = true) &&
            detour.isNotEmpty() &&
            !detour.equals("direct", ignoreCase = true) &&
            !detour.equals(resolvedTag, ignoreCase = true)
        ) {
            put("detour", detour)
        }
    }

    private fun buildTailscaleDnsServer(
        dnsTag: String = TAILSCALE_DNS_TAG,
        endpointTag: String = TAILSCALE_ENDPOINT_TAG,
    ): JsonObject = buildJsonObject {
        put("type", "tailscale")
        put("tag", dnsTag.trim().ifEmpty { TAILSCALE_DNS_TAG })
        put("endpoint", endpointTag.trim().ifEmpty { TAILSCALE_ENDPOINT_TAG })
        put("accept_default_resolvers", false)
        put("accept_search_domain", true)
    }

    private fun buildTailscaleDnsRule(
        dnsTag: String = TAILSCALE_DNS_TAG,
    ): JsonObject = buildJsonObject {
        val tag = dnsTag.trim().ifEmpty { TAILSCALE_DNS_TAG }
        put("preferred_by", tag)
        put("action", "route")
        put("server", tag)
    }

    private fun JsonArrayBuilder.addTailscaleRouteRules(
        endpointTag: String = TAILSCALE_ENDPOINT_TAG,
    ) {
        // sing-box rewrites connections to this device's Tailscale IPs to loopback.
        // Deliver them locally even in global mode or with LAN bypass disabled.
        addJsonObject {
            putJsonArray("inbound") { add(endpointTag) }
            putJsonArray("ip_cidr") {
                add("127.0.0.1/32")
                add("::1/128")
            }
            put("action", "route")
            put("outbound", "direct")
        }
        addJsonObject {
            put("preferred_by", endpointTag)
            put("action", "route")
            put("outbound", endpointTag)
        }
    }

    internal data class NormalizedRealmUrl(
        val url: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val authority: String,
        val path: String = "",
    )

    internal fun normalizeRealmUrl(raw: String): NormalizedRealmUrl? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null) return null
        val rawHost = uri.host?.trim().orEmpty()
        if (rawHost.isEmpty()) return null
        val bareHost = rawHost.removePrefix("[").removeSuffix("]")
        if (bareHost.isEmpty() || bareHost.any { it.isWhitespace() }) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val port = if (uri.port > 0) uri.port else if (scheme == "http") 80 else 443
        val hostFmt = if (":" in bareHost) "[$bareHost]" else bareHost
        val authority = if (uri.port > 0) "$hostFmt:${uri.port}" else hostFmt
        val path = uri.rawPath.orEmpty()
        return NormalizedRealmUrl(
            url = "$scheme://$authority$path",
            scheme = scheme,
            host = bareHost,
            port = port,
            authority = authority,
            path = path,
        )
    }

    private const val PHYSICAL_DNS_TAG = "dns-physical"
    private const val BOOTSTRAP_DNS_TAG = "dns-bootstrap"
    private const val NODE_DEFAULT_DNS_TAG = "dns-node-default"

    private fun buildLocalDnsResolveRule(
        suffixes: List<String>,
        settings: AppSettings,
        directIpv6: Boolean,
    ): JsonObject = buildJsonObject {
        putJsonArray("domain_suffix") { suffixes.forEach { add(it) } }
        put("action", "resolve")
        put("server", PHYSICAL_DNS_TAG)
        val resolveStrat = settings.directDnsStrategy.singBoxValue
            .ifBlank { if (!directIpv6) "ipv4_only" else "" }
        if (resolveStrat.isNotBlank()) {
            put("strategy", resolveStrat)
        }
    }

    internal fun normalizeDomainSuffixTokens(raw: String): List<String> =
        splitTokens(raw)
            .map { token -> token.trim().trim('.').lowercase() }
            .filter { token ->
                token.isNotEmpty() &&
                    !token.contains("://") &&
                    !token.any { it.isWhitespace() }
            }
            .distinct()

    fun splitTokens(raw: String): List<String> =
        raw.split(',', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }
}
