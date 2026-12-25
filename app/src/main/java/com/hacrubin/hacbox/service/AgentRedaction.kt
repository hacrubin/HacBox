package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.TunNetworkUtils
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.repo.RuleSetManager
import kotlinx.serialization.json.*
import java.net.URI

private const val REDACTED = "[redacted]"
private val unsafe = Regex(
    """(?i)://|[\\?\x00-\x1f\x7f]|-----begin |bearer\s+|tskey-|hb_mcp_|(?:authorization|token|password|passwd|private[-_ ]?key|authkey|auth|psk|uuid|secret|apikey|api_key|pass|pwd|cookie|session|sig|signature|key)\s*[:=]|&[a-z0-9_.-]+=|[a-z0-9_+/=-]{16,}=|[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|[a-f0-9]{32,}""",
)
private val emailOrUserInfo = Regex("""(?i)[^\s@:/]+@[^\s@:/]+\.[a-z]{2,}|[^\s@:/]+:[^\s@:/]+@[^\s@:/]+""")
private val dohPath = Regex("""^/[a-zA-Z0-9._/-]*$""")
private val longToken = Regex("""[a-zA-Z0-9_+/-]{32,}""")
private val namePart = Regex("""(?:[A-Z]?[a-z]+(?:[A-Z][a-z]+)*|[A-Z]{1,12}|[0-9]{1,4}[A-Za-z]{0,6})[0-9]{0,4}""")
private val domainPart = Regex("""[\p{L}\p{N}_](?:[\p{L}\p{N}_-]{0,61}[\p{L}\p{N}_])?""")

// Keep the same distinction as agentmcp between structured words and opaque tokens.
private fun safeLabel(text: String, rule: Boolean): String {
    if (text.length > 512 || text.encodeToByteArray().size > 512 || text.startsWith('/') ||
        unsafe.containsMatchIn(text) || emailOrUserInfo.containsMatchIn(text)
    ) return REDACTED
    for (match in longToken.findAll(text)) {
        val parts = match.value.split('-', '_')
        if (!rule && parts.size == 1) return REDACTED
        if (parts.any { (!rule && it.length >= 32) || !namePart.matches(it) }) return REDACTED
    }
    return text
}

internal fun agentLabel(text: String): String = safeLabel(text, rule = false)

internal fun domainLabel(text: String): String {
    val host = text.removeSuffix(".").let {
        when {
            it.startsWith("*.") || it.startsWith("+.") -> it.drop(2)
            else -> it.removePrefix(".")
        }
    }
    if (host.length > 253 || host.encodeToByteArray().size > 253 || !host.split('.').all(domainPart::matches)) return REDACTED
    return safeLabel(text, rule = true)
}

internal fun ruleSetLabel(tag: String): String =
    if (RuleSetManager.validateTag(tag) == null) REDACTED else safeLabel(tag, rule = true)

internal fun agentDomainSuffixList(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val tokens = SingBoxConfigBuilder.splitTokens(trimmed)
    if (tokens.size > 64) return REDACTED
    val normalized = tokens.map { token ->
        val clean = token.trim().trim('.').lowercase()
        if (clean.isEmpty() || domainLabel(clean) != clean) return REDACTED
        clean
    }.distinct()
    return normalized.joinToString(", ")
}

internal fun agentCidrList(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val parsed = TunNetworkUtils.parseBypassCidrs(trimmed)
    if (parsed.invalidTokens.isNotEmpty() || parsed.ipv4.size + parsed.ipv6.size > 64) return REDACTED
    return (parsed.ipv4.map { it.cidrText } + parsed.ipv6.map { it.cidrText }).joinToString(", ")
}

private val dnsSchemes = setOf("https", "h3", "tls", "tcp", "quic", "udp")

// Validates user-supplied DNS resolvers written via MCP. Unlike agentDns (which redacts custom DoH
// paths on read), writes accept clean custom-path HTTPS/H3 DoH URLs (NextDNS, Control D, AliDNS).
internal fun isValidAgentDnsAddress(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value.length > 300) return false
    if (value == "local") return true
    if (value.any { it in "?#%\r\n\t " }) return false
    if (':' in value && value.all { it in "0123456789abcdefABCDEF:." }) {
        return runCatching { URI("tcp://[$value]").host }.getOrNull() != null
    }
    if (value.count { it == '.' } == 3 && value.split('.').all {
            it.length in 1..3 && (it.length == 1 || it.first() != '0') &&
                it.all { c -> c in '0'..'9' } && it.toIntOrNull() in 0..255
        }
    ) return true
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    val host = uri.host ?: return false
    val scheme = uri.scheme?.lowercase()
    if (scheme !in dnsSchemes || uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
        (uri.port != -1 && uri.port !in 1..65535)
    ) return false
    if (uri.rawPath != "" && uri.rawPath != "/") {
        if (scheme != "https" && scheme != "h3") return false
        if (".." in uri.rawPath || !dohPath.matches(uri.rawPath)) return false
    }
    if (!host.startsWith('[') && domainLabel(host) != host) return false
    return true
}

// DNS URLs are allowed only in the two DNS fields. Never resolve a host during projection.
internal fun agentDns(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty() || value == "local") return value
    if (value.length > 300 || value.any { it in "?#%" }) return REDACTED
    if (':' in value && value.all { it in "0123456789abcdefABCDEF:." }) {
        return if (runCatching { URI("tcp://[$value]").host }.getOrNull() != null) value else REDACTED
    }
    if (value.count { it == '.' } == 3 && value.split('.').all {
            it.length in 1..3 && (it.length == 1 || it.first() != '0') &&
                it.all { c -> c in '0'..'9' } && it.toIntOrNull() in 0..255
        }
    ) return value
    val uri = runCatching { URI(value) }.getOrNull() ?: return REDACTED
    val host = uri.host ?: return REDACTED
    val scheme = uri.scheme?.lowercase()
    if (scheme !in dnsSchemes || uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
        (uri.port != -1 && uri.port !in 1..65535)
    ) return REDACTED
    if (uri.rawPath != "" && uri.rawPath != "/" &&
        (uri.rawPath != "/dns-query" || (scheme != "https" && scheme != "h3"))
    ) return REDACTED
    if (!host.startsWith('[') && domainLabel(host) != host) return REDACTED
    return value
}

internal fun AppSettings.agentSettingsView(): JsonObject = agentSettings()

internal fun RoutingRuleEntity.agentRuleView(): JsonObject {
    fun labels(raw: String, project: (String) -> String = ::agentLabel) =
        JsonArray(SingBoxConfigBuilder.splitTokens(raw).map { JsonPrimitive(project(it)) })

    return buildJsonObject {
        put("id", id)
        put("name", agentLabel(name))
        put("enabled", enabled)
        put("orderIndex", orderIndex)
        put("profileId", agentLabel(profileId))
        put("originGroupId", originGroupId)
        put("outbound", agentLabel(outbound))
        put("domains", labels(domains, ::domainLabel))
        put("domainSuffixes", labels(domainSuffixes, ::domainLabel))
        put("domainKeywords", labels(domainKeywords))
        put("ipCidrs", labels(ipCidrs))
        put("ports", labels(ports))
        put("network", agentLabel(network))
        put("ruleSets", labels(ruleSets, ::ruleSetLabel))
        val apps = labels(packages) { if (validPackage(it)) agentLabel(it) else REDACTED }
        put("packages", apps)
        put("processNames", apps)
        put("hasProcessPaths", false)
    }
}
