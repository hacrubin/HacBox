package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.TunNetworkUtils
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.belongsToPolicyScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

// The bridge only returns these public codes. Exception text may contain config or credentials.
internal enum class AgentError {
    INVALID_PARAMETERS, CONFIG_REJECTED, PERMISSION_DENIED, CORE_STOPPED,
    PORT_CONFLICT, AMBIGUOUS_NAME, OPERATION_FAILED,
}

internal class AgentFailure(val code: AgentError) : IllegalArgumentException()

internal fun agentErrorJson(failure: Exception): String {
    val code = when (failure) {
        is AgentFailure -> failure.code
        is IllegalArgumentException, is NoSuchElementException -> AgentError.INVALID_PARAMETERS
        else -> AgentError.OPERATION_FAILED
    }
    return buildJsonObject { put("_agentError", code.name.lowercase()) }.toString()
}

internal fun <T> Result<T>.checkedAgentConfig(): T =
    getOrElse { throw AgentFailure(AgentError.CONFIG_REJECTED) }

internal fun requireAgentSourceUrl(url: String) {
    val uri = java.net.URI.create(url)
    require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank())
    require(uri.port == -1 || uri.port in 1..65535)
}

internal inline fun patchAgentOverride(
    current: String,
    patch: JsonObject,
    admin: Boolean,
    apply: (String, String, Boolean) -> String,
): String = try {
    apply(current, patch.toString(), admin)
} catch (failure: Exception) {
    val storedInvalid = current.isNotBlank() &&
        runCatching { Json.parseToJsonElement(current) as? JsonObject }.getOrNull() == null
    if (storedInvalid) throw failure
    throw AgentFailure(AgentError.INVALID_PARAMETERS)
}

internal fun requireAgentPermission(allowed: Boolean) {
    if (!allowed) throw AgentFailure(AgentError.PERMISSION_DENIED)
}

internal inline fun <T> List<T>.byAgentName(selector: String, name: (T) -> String): T {
    val matches = filter {
        val label = name(it)
        label.equals(selector, ignoreCase = true) && agentLabel(label) == label
    }
    if (matches.size > 1) throw AgentFailure(AgentError.AMBIGUOUS_NAME)
    return matches.single()
}

internal fun List<RoutingRuleEntity>.agentRuleInScope(id: String, origin: Long, profile: String) =
    single { it.id.toString() == id && it.belongsToPolicyScope(origin, profile) }

@Serializable
internal data class AgentParams(
    val scope: String,
    val url: String = "",
    val userAgent: String = "",
    val importMode: String = "",
    val intervalHours: Int = 24,
    val autoUpdate: Boolean = false,
    val groupName: String = "",
    val text: String = "",
    val type: String? = null,
    val hops: List<String> = emptyList(),
    val detour: String? = null,
    val sourceGroupIds: List<Long>? = null,
    val memberRefs: List<String>? = null,
    val includeAllNodes: Boolean? = null,
    val includeRegex: String? = null,
    val excludeRegex: String? = null,
    val urlTestIntervalSec: Int? = null,
    val hidden: Boolean? = null,
    val originGroupId: Long? = null,
    val defaultOutbound: String = "proxy",
    val format: String = "",
    val period: String = "",
    val tab: String = "summary",
    val patch: JsonObject = JsonObject(emptyMap()),
    val ticket: String = "",
    val method: String = "",
    val success: Boolean = false,
    val dryRun: Boolean = false,
    val id: String = "",
    val groupId: Long = 0,
    val group: String = "",
    val target: String = "",
    val action: String = "",
    val app: String = "",
    val mode: String = "",
    val keyword: String = "",
    val search: String = "",
    val tag: String = "",
    val matchType: String = "",
    val value: String = "",
    val name: String = "",
    val outbound: String = "",
    val profile: String = "",
    val enabled: Boolean? = null,
    val position: Int? = null,
    val snapshotId: String? = null,
    val limit: Int = 50,
    val offset: Int = 0,
    val settings: JsonObject = JsonObject(emptyMap()),
)

internal fun AppSettings.agentSettings(): JsonObject = buildJsonObject {
    put("mixedPort", mixedPort)
    put("allowLan", allowLan)
    put("appendHttpProxy", appendHttpProxy)
    put("tunMtu", tunMtu)
    put("tunIpv6Enabled", tunIpv6Enabled)
    put("tunInet4Address", TunNetworkUtils.parseTunInet4(tunInet4Address)?.cidr ?: "[redacted]")
    put("tunInet6Address", TunNetworkUtils.parseTunInet6(tunInet6Address)?.cidr ?: "[redacted]")
    put("allowBypassVpn", allowBypassVpn)
    put("urlTestConcurrency", urlTestConcurrency)
    put("strictRoute", strictRoute)
    put("sniffEnabled", sniffEnabled)
    put("resolveDestination", resolveDestination)
    put("bypassLan", bypassLan)
    put("bypassLanCidrs", agentCidrList(bypassLanCidrs))
    put("bypassLanInCore", bypassLanInCore)
    put("enableDnsRouting", enableDnsRouting)
    put("enableFakeDns", enableFakeDns)
    put("remoteDns", agentDns(remoteDns))
    put("directDns", agentDns(directDns))
    put("localDnsDomainSuffixes", agentDomainSuffixList(localDnsDomainSuffixes))
    put("perAppEnabled", perAppEnabled)
    put("policyGroupsEnabled", policyGroupsEnabled)
    put("ipv6Mode", ipv6Mode.name)
    put("tunStack", tunStack)
    put("ruleSetSource", ruleSetSource.name)
    put("remoteDnsStrategy", remoteDnsStrategy.name)
    put("directDnsStrategy", directDnsStrategy.name)
    put("serverDomainStrategy", serverDomainStrategy.name)
    put("tailscaleDetourMode", if (tailscale.detourMode.equals("PROXY", true)) "PROXY" else "DIRECT")
    put("tailscaleAcceptRoutes", tailscale.acceptRoutes)
    put("tailscaleExitNodeAllowLanAccess", tailscale.exitNodeAllowLanAccess)
}

internal fun AppSettings.patchAgentSettings(patch: JsonObject): AppSettings {
    require(patch.isNotEmpty() && agentSettings().keys.containsAll(patch.keys))
    fun flag(key: String, current: Boolean): Boolean = patch[key]?.let {
        require(!it.jsonPrimitive.isString)
        it.jsonPrimitive.boolean
    } ?: current
    fun number(key: String, current: Int, range: IntRange): Int = patch[key]?.let {
        require(!it.jsonPrimitive.isString)
        it.jsonPrimitive.int.also { n -> require(n in range) }
    } ?: current
    fun text(key: String): String? = patch[key]?.let {
        require(it.jsonPrimitive.isString)
        it.jsonPrimitive.content
    }
    fun strategy(key: String, current: DomainStrategyOption) =
        patch[key]?.let { Json.decodeFromJsonElement<DomainStrategyOption>(it) } ?: current
    fun dns(key: String, current: String): String = text(key)?.let { raw ->
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && isValidAgentDnsAddress(trimmed))
        trimmed
    } ?: current
    fun localSuffixes(current: String): String = text("localDnsDomainSuffixes")?.let { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@let ""
        val rawTokens = SingBoxConfigBuilder.splitTokens(trimmed)
        require(rawTokens.size <= 64)
        rawTokens.map { token ->
            val clean = token.trim().trim('.').lowercase()
            require(clean.isNotEmpty() && !clean.contains("://") && clean.none(Char::isWhitespace) && domainLabel(clean) == clean)
            clean
        }.distinct().joinToString(", ")
    } ?: current
    fun bypassCidrs(current: String): String = text("bypassLanCidrs")?.let { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@let ""
        val parsed = TunNetworkUtils.parseBypassCidrs(trimmed)
        require(parsed.invalidTokens.isEmpty() && parsed.ipv4.size + parsed.ipv6.size <= 64)
        (parsed.ipv4.map { it.cidrText } + parsed.ipv6.map { it.cidrText }).joinToString(", ")
    } ?: current
    val nextTailscale = tailscale.copy(
        detourMode = text("tailscaleDetourMode")?.let { raw ->
            raw.trim().uppercase().also { require(it == "DIRECT" || it == "PROXY") }
        } ?: tailscale.detourMode,
        acceptRoutes = flag("tailscaleAcceptRoutes", tailscale.acceptRoutes),
        exitNodeAllowLanAccess = flag("tailscaleExitNodeAllowLanAccess", tailscale.exitNodeAllowLanAccess),
    )
    return copy(
        mixedPort = number("mixedPort", mixedPort, 1024..65535),
        allowLan = flag("allowLan", allowLan),
        appendHttpProxy = flag("appendHttpProxy", appendHttpProxy),
        tunMtu = number("tunMtu", tunMtu, 1280..9000),
        tunIpv6Enabled = flag("tunIpv6Enabled", tunIpv6Enabled),
        tunInet4Address = text("tunInet4Address")?.let { requireNotNull(TunNetworkUtils.parseTunInet4(it)).cidr } ?: tunInet4Address,
        tunInet6Address = text("tunInet6Address")?.let { requireNotNull(TunNetworkUtils.parseTunInet6(it)).cidr } ?: tunInet6Address,
        allowBypassVpn = flag("allowBypassVpn", allowBypassVpn),
        urlTestConcurrency = number("urlTestConcurrency", urlTestConcurrency, 1..64),
        strictRoute = flag("strictRoute", strictRoute),
        sniffEnabled = flag("sniffEnabled", sniffEnabled),
        resolveDestination = flag("resolveDestination", resolveDestination),
        bypassLan = flag("bypassLan", bypassLan),
        bypassLanCidrs = bypassCidrs(bypassLanCidrs),
        bypassLanInCore = flag("bypassLanInCore", bypassLanInCore),
        enableDnsRouting = flag("enableDnsRouting", enableDnsRouting),
        enableFakeDns = flag("enableFakeDns", enableFakeDns),
        remoteDns = dns("remoteDns", remoteDns),
        directDns = dns("directDns", directDns),
        localDnsDomainSuffixes = localSuffixes(localDnsDomainSuffixes),
        perAppEnabled = flag("perAppEnabled", perAppEnabled),
        policyGroupsEnabled = flag("policyGroupsEnabled", policyGroupsEnabled),
        ipv6Mode = patch["ipv6Mode"]?.let { Json.decodeFromJsonElement<Ipv6Mode>(it) } ?: ipv6Mode,
        tunStack = text("tunStack")?.also { require(it in setOf("gvisor", "mixed", "system")) } ?: tunStack,
        ruleSetSource = patch["ruleSetSource"]?.let { Json.decodeFromJsonElement<RuleSetSource>(it) } ?: ruleSetSource,
        remoteDnsStrategy = strategy("remoteDnsStrategy", remoteDnsStrategy),
        directDnsStrategy = strategy("directDnsStrategy", directDnsStrategy),
        serverDomainStrategy = strategy("serverDomainStrategy", serverDomainStrategy),
        tailscale = nextTailscale,
    ).also {
        require(it.tunIpv6Enabled || it.ipv6Mode != Ipv6Mode.ONLY)
        if ((it.mixedPort != mixedPort || it.allowLan != allowLan) && ExternalControllerSettings.effectiveSettingsConflictError(
                it.overrideJson, it.policyGroupsEnabled, it.mixedPort, it.allowLan,
                it.externalController, it.remoteMcp.loopbackPort,
            ) != null
        ) throw AgentFailure(AgentError.PORT_CONFLICT)
        it.remoteMcp.validate(it)
    }
}

internal fun AppSettings.agentApps(p: AgentParams): AppSettings {
    val bypass = when (p.mode.lowercase()) {
        "" -> perAppBypassMode
        "bypass", "blacklist" -> true
        "proxy", "whitelist" -> false
        "off" -> {
            require(p.action == "mode-set")
            return copy(perAppEnabled = false)
        }
        else -> throw AgentFailure(AgentError.INVALID_PARAMETERS)
    }
    if (p.action == "mode-set") {
        require(p.mode.isNotEmpty())
        return withPerAppBypassMode(bypass).copy(perAppEnabled = true)
    }
    require(validPackage(p.app))
    val packages = if (bypass) perAppBypassPackages else perAppProxyPackages
    return withPerAppPackages(
        bypass,
        when (p.action) {
            "add" -> (packages + p.app).also { require(it.size > packages.size) }
            "remove" -> (packages - p.app).also { require(it.size < packages.size) }
            else -> throw AgentFailure(AgentError.INVALID_PARAMETERS)
        },
    )
}

internal fun validPackage(value: String): Boolean =
    value.length <= 255 && value.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(?:[.][a-zA-Z][a-zA-Z0-9_]*)+"))

internal fun AgentParams.rule(origin: Long, profileId: String, index: Int): RoutingRuleEntity {
    require(value.isNotBlank() && value.length <= 255 && value.none { it.isWhitespace() || it in ",;\u0000" })
    require(outbound in setOf("proxy", "block", "direct") || outbound.startsWith("pg:") ||
        outbound.removePrefix("node:").toLongOrNull()?.let { it > 0 && outbound == "node:$it" } == true)
    require(agentLabel(name) == name && agentLabel(outbound) == outbound)
    val rule = RoutingRuleEntity(
        name = name.ifBlank { matchType },
        originGroupId = origin,
        profileId = if (origin > 0) RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID else profileId,
        outbound = outbound,
        orderIndex = index,
    )
    return when (matchType) {
        "domain" -> rule.copy(domains = value)
        "domain-suffix" -> rule.copy(domainSuffixes = value)
        "domain-keyword" -> rule.copy(domainKeywords = value)
        "cidr" -> {
            require(TunNetworkUtils.isValidCidr(value, allowDefaultRoute = true))
            rule.copy(ipCidrs = value)
        }
        "port" -> rule.copy(ports = value.also { require(it.toInt() in 1..65535) })
        "package", "process" -> rule.copy(packages = value.also { require(validPackage(it)) })
        "network" -> rule.copy(network = value.also { require(it == "tcp" || it == "udp") })
        "rule-set" -> rule.copy(ruleSets = requireNotNull(RuleSetManager.validateTag(value)))
        else -> throw AgentFailure(AgentError.INVALID_PARAMETERS)
    }
}

internal fun AppSettings.agentBackup(keys: Set<String>): JsonObject = buildJsonObject {
    agentSettings().filterKeys { it in keys }.forEach { (key, value) -> put(key, value) }
    // Preserve raw user values for text settings that might carry legacy formatting or custom paths.
    if ("remoteDns" in keys) put("remoteDns", remoteDns)
    if ("directDns" in keys) put("directDns", directDns)
    if ("localDnsDomainSuffixes" in keys) put("localDnsDomainSuffixes", localDnsDomainSuffixes)
    if ("bypassLanCidrs" in keys) put("bypassLanCidrs", bypassLanCidrs)
    if ("tunInet4Address" in keys) put("tunInet4Address", tunInet4Address)
    if ("tunInet6Address" in keys) put("tunInet6Address", tunInet6Address)
    if ("selection" in keys) putJsonObject("selection") {
        put("node", selectedProfileId)
        put("group", selectedGroupId)
        put("last", Json.encodeToJsonElement(lastProfileByGroup))
    }
    if ("apps" in keys) putJsonObject("apps") {
        put("enabled", perAppEnabled)
        put("bypassMode", perAppBypassMode)
        put("bypass", Json.encodeToJsonElement(perAppBypassPackages))
        put("proxy", Json.encodeToJsonElement(perAppProxyPackages))
    }
    if ("mode" in keys) put("mode", outboundMode.name)
    if ("profile" in keys) put("profile", activeRoutingProfileId)
    if ("override" in keys) put("override", overrideJson)
    if ("exit" in keys) put("exit", tailscale.exitNode)
}

internal fun AppSettings.restoreAgentBackup(backup: JsonObject): AppSettings {
    val rawRestoreKeys = setOf("remoteDns", "directDns", "localDnsDomainSuffixes", "bypassLanCidrs", "tunInet4Address", "tunInet6Address")
    val patch = JsonObject(backup.filterKeys { it in agentSettings() && it !in rawRestoreKeys })
    var next = if (patch.isEmpty()) this else patchAgentSettings(patch)
    next = next.copy(
        remoteDns = backup["remoteDns"]?.jsonPrimitive?.content ?: next.remoteDns,
        directDns = backup["directDns"]?.jsonPrimitive?.content ?: next.directDns,
        localDnsDomainSuffixes = backup["localDnsDomainSuffixes"]?.jsonPrimitive?.content ?: next.localDnsDomainSuffixes,
        bypassLanCidrs = backup["bypassLanCidrs"]?.jsonPrimitive?.content ?: next.bypassLanCidrs,
        tunInet4Address = backup["tunInet4Address"]?.jsonPrimitive?.content ?: next.tunInet4Address,
        tunInet6Address = backup["tunInet6Address"]?.jsonPrimitive?.content ?: next.tunInet6Address,
    )
    backup["selection"]?.jsonObject?.let {
        next = next.copy(
            selectedProfileId = it.getValue("node").jsonPrimitive.long,
            selectedGroupId = it.getValue("group").jsonPrimitive.long,
            lastProfileByGroup = Json.decodeFromJsonElement(it.getValue("last")),
        )
    }
    backup["apps"]?.jsonObject?.let {
        next = next.copy(
            perAppEnabled = it.getValue("enabled").jsonPrimitive.boolean,
            perAppBypassPackages = Json.decodeFromJsonElement(it.getValue("bypass")),
            perAppProxyPackages = Json.decodeFromJsonElement(it.getValue("proxy")),
        ).withPerAppBypassMode(it.getValue("bypassMode").jsonPrimitive.boolean)
    }
    return next.copy(
        outboundMode = backup["mode"]?.let { Json.decodeFromJsonElement<OutboundMode>(it) } ?: next.outboundMode,
        activeRoutingProfileId = backup["profile"]?.jsonPrimitive?.content ?: next.activeRoutingProfileId,
        overrideJson = backup["override"]?.jsonPrimitive?.content ?: next.overrideJson,
        tailscale = next.tailscale.copy(exitNode = backup["exit"]?.jsonPrimitive?.content ?: next.tailscale.exitNode),
    )
}

internal fun AgentParams.editRule(old: RoutingRuleEntity): RoutingRuleEntity {
    val target = outbound.ifBlank { old.outbound }
    val title = name.ifBlank { old.name }
    require(agentLabel(target) == target && agentLabel(title) == title)
    require(target in setOf("direct", "proxy", "block") || target.startsWith("node:") || target.startsWith("pg:"))
    val updated = if (matchType.isEmpty() && value.isEmpty()) old else {
        copy(name = title, outbound = target).rule(old.originGroupId, old.profileId, old.orderIndex)
    }
    return updated.copy(
        id = old.id, profileId = old.profileId, name = title, outbound = target, enabled = enabled ?: old.enabled,
    )
}

internal fun AgentParams.policy(old: com.hacrubin.hacbox.data.model.PolicyGroupDto): com.hacrubin.hacbox.data.model.PolicyGroupDto {
    require(tag.isNotBlank() && type in setOf(null, "selector", "urltest", "fallback"))
    require(originGroupId == null || originGroupId >= 0 && (old.id == 0L || originGroupId == old.originGroupId))
    require(urlTestIntervalSec == null || urlTestIntervalSec > 0)
    val updated = old.copy(
        tag = tag.trim(), type = type ?: old.type, includeAllNodes = includeAllNodes ?: old.includeAllNodes,
        sourceGroupIds = sourceGroupIds ?: old.sourceGroupIds,
        memberRefs = com.hacrubin.hacbox.data.repo.canonicalPolicyMembers(memberRefs ?: old.memberRefs),
        includeRegex = includeRegex ?: old.includeRegex, excludeRegex = excludeRegex ?: old.excludeRegex,
        intervalSec = urlTestIntervalSec ?: old.intervalSec, hidden = hidden ?: old.hidden,
        originGroupId = originGroupId ?: old.originGroupId,
    )
    require(updated.memberRefs.none { it.isEmpty() || it.equals("proxy", true) })
    require("pg:" + updated.tag !in updated.memberRefs)
    require(updated.includeAllNodes || updated.sourceGroupIds.isNotEmpty() || updated.memberRefs.isNotEmpty())
    return updated
}
