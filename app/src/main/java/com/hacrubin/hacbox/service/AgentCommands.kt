package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.belongsToPolicyScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.InetAddress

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
    val snapshotId: String? = null,
    val limit: Int = 50,
    val offset: Int = 0,
    val settings: JsonObject = JsonObject(emptyMap()),
)

internal fun AppSettings.agentSettings(): JsonObject = buildJsonObject {
    put("mixedPort", mixedPort)
    put("tunMtu", tunMtu)
    put("urlTestConcurrency", urlTestConcurrency)
    put("strictRoute", strictRoute)
    put("sniffEnabled", sniffEnabled)
    put("resolveDestination", resolveDestination)
    put("bypassLan", bypassLan)
    put("bypassLanInCore", bypassLanInCore)
    put("enableDnsRouting", enableDnsRouting)
    put("enableFakeDns", enableFakeDns)
    put("perAppEnabled", perAppEnabled)
    put("policyGroupsEnabled", policyGroupsEnabled)
    put("ipv6Mode", ipv6Mode.name)
    put("tunStack", tunStack)
    put("remoteDnsStrategy", remoteDnsStrategy.name)
    put("directDnsStrategy", directDnsStrategy.name)
    put("serverDomainStrategy", serverDomainStrategy.name)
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
    fun strategy(key: String, current: DomainStrategyOption) =
        patch[key]?.let { Json.decodeFromJsonElement<DomainStrategyOption>(it) } ?: current
    return copy(
        mixedPort = number("mixedPort", mixedPort, 1024..65535),
        tunMtu = number("tunMtu", tunMtu, 1280..9000),
        urlTestConcurrency = number("urlTestConcurrency", urlTestConcurrency, 1..64),
        strictRoute = flag("strictRoute", strictRoute),
        sniffEnabled = flag("sniffEnabled", sniffEnabled),
        resolveDestination = flag("resolveDestination", resolveDestination),
        bypassLan = flag("bypassLan", bypassLan),
        bypassLanInCore = flag("bypassLanInCore", bypassLanInCore),
        enableDnsRouting = flag("enableDnsRouting", enableDnsRouting),
        enableFakeDns = flag("enableFakeDns", enableFakeDns),
        perAppEnabled = flag("perAppEnabled", perAppEnabled),
        policyGroupsEnabled = flag("policyGroupsEnabled", policyGroupsEnabled),
        ipv6Mode = patch["ipv6Mode"]?.let { Json.decodeFromJsonElement<Ipv6Mode>(it) } ?: ipv6Mode,
        tunStack = patch["tunStack"]?.jsonPrimitive?.content?.also { require(it in setOf("gvisor", "mixed", "system")) } ?: tunStack,
        remoteDnsStrategy = strategy("remoteDnsStrategy", remoteDnsStrategy),
        directDnsStrategy = strategy("directDnsStrategy", directDnsStrategy),
        serverDomainStrategy = strategy("serverDomainStrategy", serverDomainStrategy),
    ).also {
        if (it.mixedPort != mixedPort && ExternalControllerSettings.effectiveSettingsConflictError(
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
            val host = value.substringBefore('/')
            require(host.matches(Regex("[0-9a-fA-F:.]+")) && (':' in host || host.count { it == '.' } == 3))
            require(value.substringAfter('/').toInt() in 0..(InetAddress.getByName(host).address.size * 8))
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
    val patch = JsonObject(backup.filterKeys { it in agentSettings() })
    var next = if (patch.isEmpty()) this else patchAgentSettings(patch)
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
        tailscale = tailscale.copy(exitNode = backup["exit"]?.jsonPrimitive?.content ?: tailscale.exitNode),
    )
}
