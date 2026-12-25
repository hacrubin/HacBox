package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.parser.SubscriptionCompat.hopInterval
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.Tag

import java.io.Reader
import java.net.URI
import java.net.URLDecoder

data class SubscriptionUserInfo(
    val uploadBytes: Long = -1L,
    val downloadBytes: Long = -1L,
    val totalBytes: Long = -1L,
    val expireTimestampMs: Long = -1L,
)

object SubscriptionParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Detects whether a clipboard payload is a subscription URL (NekoBox behavior):
     *  - Single-line http:// or https:// URL (excluding explicit user:pass@host:port HTTP proxies with no path/query)
     *  - sub://BASE64_URL wrapper
     * Returns the normalized subscription URL, or null if this should be parsed as node share links / config.
     */
    fun extractSingleSubscriptionUrl(raw: String): String? {
        val lines = raw.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size != 1) return null
        return parseSubscriptionUrlCandidate(lines.first())
    }

    /**
     * Detects when clipboard contains one or more subscription URLs (one per line) and no proxy share links.
     */
    fun extractSubscriptionUrls(raw: String): List<String> {
        val lines = raw.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        val urls = lines.mapNotNull { parseSubscriptionUrlCandidate(it) }
        return if (urls.size == lines.size) urls else emptyList()
    }

    private fun parseSubscriptionUrlCandidate(line: String): String? {
        val trimmed = line.trim()
        val lower = trimmed.lowercase()
        if (lower.startsWith("tt://?")) {
            return ShareLinkParser.extractTrustTunnelSubscriptionUrl(trimmed)
        }
        val candidate = when {
            lower.startsWith("sub://") -> {
                val decoded = ShareLinkParser.decodeBase64Flexible(trimmed.substring(6)) ?: return null
                val inner = decoded.trim()
                if (inner.startsWith("http://", true) || inner.startsWith("https://", true)) inner else return null
            }
            lower.startsWith("clash://") ||
                lower.startsWith("clashmeta://") ||
                lower.startsWith("mihomo://") ||
                lower.startsWith("sing-box://") ||
                lower.startsWith("hacbox://") -> {
                val rawQuery = trimmed.substringAfter('?', "").substringBefore('#')
                if (rawQuery.isBlank()) return null
                val urlParam = rawQuery.split('&')
                    .mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq <= 0) null else part.substring(0, eq).lowercase() to part.substring(eq + 1)
                    }
                    .firstOrNull { it.first == "url" }
                    ?.second
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    ?.trim()
                    ?: return null
                if (urlParam.startsWith("http://", true) || urlParam.startsWith("https://", true)) urlParam else return null
            }
            lower.startsWith("http://") || lower.startsWith("https://") -> trimmed
            else -> return null
        }

        val uri = runCatching { URI(candidate.replace(" ", "%20")) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val hasUserInfo = !uri.rawUserInfo.isNullOrBlank()
        val path = uri.rawPath.orEmpty()
        val hasNonRootPath = path.isNotBlank() && path != "/"
        val hasQuery = !uri.rawQuery.isNullOrBlank()

        // Explicit HTTP proxy link like http://user:pass@1.2.3.4:8080#MyProxy -> treat as proxy node, not subscription
        if (hasUserInfo && !hasNonRootPath && !hasQuery) {
            return null
        }
        // Bare IP:port with non-standard port and no path/query (e.g. http://1.2.3.4:8080) -> likely HTTP proxy
        val isIpv4 = host.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull() in 0..255 } }
        if (isIpv4 && uri.port > 0 && uri.port != 80 && uri.port != 443 && !hasNonRootPath && !hasQuery) {
            return null
        }
        return candidate
    }

    /**
     * Derives a clean human-readable subscription group title from HTTP response headers or the URL itself
     * (matches NekoBox / Clash / v2rayN `profile-title` & `Content-Disposition` conventions).
     */
    fun extractSubscriptionTitle(
        url: String,
        profileTitleHeader: String?,
        contentDispositionHeader: String?,
    ): String? {
        // 1. profile-title header (supports both "base64:..." and plain text)
        profileTitleHeader?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            val decoded = if (raw.startsWith("base64:", ignoreCase = true)) {
                ShareLinkParser.decodeBase64Flexible(raw.substring(7))?.trim()
            } else {
                raw
            }
            if (!decoded.isNullOrBlank()) return decoded
        }

        // 2. Content-Disposition header (filename*=UTF-8''... or filename="...")
        contentDispositionHeader?.takeIf { it.isNotBlank() }?.let { cd ->
            val utf8Match = Regex("filename\\*\\s*=\\s*UTF-8''([^;\\r\\n]+)", RegexOption.IGNORE_CASE).find(cd)
            val plainMatch = Regex("filename\\s*=\\s*\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE).find(cd)
            val rawName = utf8Match?.groupValues?.getOrNull(1) ?: plainMatch?.groupValues?.getOrNull(1)
            val cleaned = rawName
                ?.let { runCatching { URLDecoder.decode(it.trim(), "UTF-8") }.getOrDefault(it.trim()) }
                ?.replace(Regex("\\.(yaml|yml|txt|json|conf)$", RegexOption.IGNORE_CASE), "")
                ?.trim()
            if (!cleaned.isNullOrBlank()) return cleaned
        }

        // 3. URL fragment (#MyAirport) or query param (name=... / remark=...) or host
        val uri = runCatching { URI(url.replace(" ", "%20")) }.getOrNull()
        val frag = uri?.rawFragment
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.trim()
        if (!frag.isNullOrBlank()) return frag

        val queryName = uri?.rawQuery?.split('&')?.firstNotNullOfOrNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val k = pair.substring(0, idx).lowercase()
                if (k == "name" || k == "remark" || k == "remarks" || k == "flag") {
                    runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrNull()?.trim()
                } else null
            }
        }
        if (!queryName.isNullOrBlank()) return queryName

        return uri?.host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }

    private val proxiesKeyRegex = Regex("(?m)^\\s*proxies\\s*:")
    private val routingOutboundTypes = setOf("direct", "block", "dns", "selector", "urltest", "fallback")
    private val knownSingBoxOutboundTypes = setOf(
        "vless", "vmess", "shadowsocks", "trojan", "hysteria2", "hysteria",
        "anytls", "shadowtls", "ssh", "snell", "tuic", "wireguard", "naive",
        "shadowsocksr", "ssr", "juicity", "mieru", "trusttunnel", "masque",
        "socks", "http",
    )

    private data class JsonExtractResult(
        val proxies: List<ParsedProxy>,
        val rejectedKnown: Int,
        val hasUnknownCustom: Boolean,
    )

    internal fun unwrapSubscription(raw: String): String {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.length > 24 * 1024 * 1024 || ':' in text || text.startsWith("{") || text.startsWith("[")) return text
        val decoded = ShareLinkParser.decodeBase64Flexible(text)?.removePrefix("\uFEFF")?.trim() ?: return text
        return if (decoded.length <= 16 * 1024 * 1024 && ':' in decoded) decoded else text
    }

    fun parseContent(
        raw: String,
        fallbackName: String = "Imported Config",
        nodesOnly: Boolean = false,
    ): List<ParsedProxy> {
        val trimmed = raw.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return emptyList()

        val result = parseContentInternal(trimmed, fallbackName, nodesOnly)
        return deduplicateNames(result)
    }

    private fun parseContentInternal(trimmed: String, fallbackName: String, nodesOnly: Boolean): List<ParsedProxy> {
        // 1. Check JSON (sing-box config outbounds/endpoints or SIP008 Shadowsocks array)
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseJsonPayload(trimmed, fallbackName, nodesOnly)?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        // 2. Check Clash / Mihomo YAML (contains top-level "proxies:")
        if (proxiesKeyRegex.containsMatchIn(trimmed)) {
            parseClashYaml(trimmed).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // 3. Check WireGuard .conf ([Interface] + [Peer])
        if (trimmed.contains("[Interface]", ignoreCase = true) && trimmed.contains("[Peer]", ignoreCase = true)) {
            parseWireGuardConf(trimmed, fallbackName).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // 3b. Check OpenVPN .ovpn config
        if (looksLikeOpenVpnConf(trimmed)) {
            parseOpenVpnConf(trimmed, fallbackName)?.let { return listOf(it) }
        }

        // 4. Direct share links
        val directLinks = trimmed.lines().mapNotNull { ShareLinkParser.parseLine(it) }
        if (directLinks.isNotEmpty()) return directLinks

        // 5. Base64-encoded payload (share links, Clash YAML, sing-box JSON, or WireGuard conf)
        val decoded = ShareLinkParser.decodeBase64Flexible(trimmed)
        if (!decoded.isNullOrBlank()) {
            val cleanDecoded = decoded.removePrefix("\uFEFF").trim()
            if (cleanDecoded.startsWith("{") || cleanDecoded.startsWith("[")) {
                parseJsonPayload(cleanDecoded, fallbackName, nodesOnly)?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            if (proxiesKeyRegex.containsMatchIn(cleanDecoded)) {
                parseClashYaml(cleanDecoded).takeIf { it.isNotEmpty() }?.let { return it }
            }
            if (cleanDecoded.contains("[Interface]", ignoreCase = true) && cleanDecoded.contains("[Peer]", ignoreCase = true)) {
                parseWireGuardConf(cleanDecoded, fallbackName).takeIf { it.isNotEmpty() }?.let { return it }
            }
            val decodedLinks = cleanDecoded.lines().mapNotNull { ShareLinkParser.parseLine(it) }
            if (decodedLinks.isNotEmpty()) return decodedLinks
        }

        return emptyList()
    }

    private fun deduplicateNames(proxies: List<ParsedProxy>): List<ParsedProxy> {
        if (proxies.size <= 1) return proxies
        val seen = HashSet<String>(proxies.size)
        return proxies.map { p ->
            val base = p.name.trim().ifBlank { "${p.config.server}:${p.config.serverPort}" }
            var candidate = base
            var idx = 2
            while (!seen.add(candidate)) {
                candidate = "$base ($idx)"
                idx++
            }
            if (candidate == p.name) p else p.copy(name = candidate)
        }
    }

    fun parseUserInfoHeader(header: String?): SubscriptionUserInfo {
        if (header.isNullOrBlank()) return SubscriptionUserInfo()
        val map = header.split(";").mapNotNull { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2) {
                val rawVal = kv[1].trim()
                val num = rawVal.toLongOrNull() ?: rawVal.toDoubleOrNull()?.toLong()
                kv[0].trim().lowercase() to num
            } else null
        }.toMap()
        val expireSec = map["expire"]
        return SubscriptionUserInfo(
            uploadBytes = map["upload"] ?: -1L,
            downloadBytes = map["download"] ?: -1L,
            totalBytes = map["total"] ?: -1L,
            expireTimestampMs = if (expireSec != null && expireSec > 0) expireSec * 1000L else -1L,
        )
    }

    fun isRoutingOnlySingBoxJson(raw: String): Boolean {
        val trimmed = raw.removePrefix("\uFEFF").trim()
        if (!trimmed.startsWith("{")) return false
        val obj = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject ?: return false
        if (extractSingBoxJsonProxies(obj).isNotEmpty()) return false
        return hasOnlyRoutingOutbounds(obj)
    }

    fun isRejectedOnlySingBoxJson(raw: String): Boolean {
        val trimmed = raw.removePrefix("\uFEFF").trim()
        if (!trimmed.startsWith("{")) return false
        val obj = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject ?: return false
        val res = extractSingBoxJsonProxiesWithMeta(obj)
        return res.proxies.isEmpty() && res.rejectedKnown > 0
    }

    private fun parseJsonPayload(content: String, fallbackName: String, nodesOnly: Boolean): List<ParsedProxy>? {
        val element = runCatching { json.parseToJsonElement(content) }.getOrNull() ?: return null

        // Array of V2Ray/sing-box config objects (e.g. 3x-ui /json/) or SIP008 Shadowsocks array
        if (element is JsonArray) {
            val fromConfigs = mutableListOf<ParsedProxy>()
            element.forEach { item ->
                val obj = item as? JsonObject ?: return@forEach
                if (obj.containsKey("outbounds") || obj.containsKey("endpoints")) {
                    fromConfigs.addAll(extractSingBoxJsonProxies(obj))
                } else {
                    parseTrustTunnelSubscriptionJson(obj)?.let { fromConfigs.add(it) }
                }
            }
            if (fromConfigs.isNotEmpty()) return fromConfigs
            return parseSip008Array(element)
        }
        val obj = element as? JsonObject ?: return null
        val servers = obj["servers"] as? JsonArray
        if (servers != null && "outbounds" !in obj && "endpoints" !in obj) {
            parseSip008Array(servers).takeIf { it.isNotEmpty() }?.let { return it }
        }
        parseTrustTunnelSubscriptionJson(obj)?.let { return listOf(it) }

        // Full sing-box or V2Ray / Xray configuration JSON: extract individual proxy outbounds & WireGuard endpoints,
        // falling back to a single CUSTOM node ONLY when the document actually uses sing-box schema (never V2Ray/Xray JSON).
        if (obj.containsKey("outbounds") || obj.containsKey("inbounds") || obj.containsKey("endpoints")) {
            val extracted = extractSingBoxJsonProxiesWithMeta(obj)
            if (extracted.proxies.isNotEmpty()) {
                return extracted.proxies
            }
            if (isIncompatibleV2RayJson(obj)) {
                return emptyList()
            }
            // Never bypass protocol validation by wrapping rejected known proxy/endpoint definitions as CUSTOM.
            if (extracted.rejectedKnown > 0) {
                return emptyList()
            }
            // A subscription server may return just routing groups for one User-Agent and nodes for another.
            if (nodesOnly && hasOnlyRoutingOutbounds(obj)) {
                return emptyList()
            }
            return listOf(
                ParsedProxy(
                    name = fallbackName,
                    config = ProxyConfig(
                        protocol = ProxyProtocol.CUSTOM,
                        server = "sing-box JSON",
                        serverPort = 0,
                        rawSingBoxJson = content,
                    ),
                ),
            )
        }
        return null
    }

    private fun parseTrustTunnelSubscriptionJson(obj: JsonObject): ParsedProxy? {
        if (obj.containsKey("outbounds") || obj.containsKey("inbounds") ||
            obj.containsKey("endpoints") || obj.containsKey("servers")
        ) {
            return null
        }
        val markerKeys = listOf(
            "upstream_protocol", "skip_verification", "has_ipv6", "custom_sni",
            "tls_profile", "anti_dpi", "version", "dns_upstreams",
            "client_random_prefix", "client_random_auth_key",
        )
        if (markerKeys.none { obj.containsKey(it) }) return null
        val verElem = obj["version"]
        if (verElem != null && verElem !is kotlinx.serialization.json.JsonNull) {
            val verPrim = verElem as? JsonPrimitive ?: return null
            if (verPrim.isString) return null
            val verVal = verPrim.intOrNull ?: return null
            if (verVal < 0) return null
        }

        val hostname = (obj["hostname"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val userPrim = obj["username"] as? JsonPrimitive ?: return null
        val passPrim = obj["password"] as? JsonPrimitive ?: return null
        if (!userPrim.isString || !passPrim.isString) return null
        val username = userPrim.content
        val password = passPrim.content
        val rawAddr = (obj["address"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifEmpty {
            (obj["addresses"] as? JsonArray)?.firstNotNullOfOrNull {
                (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() }
            }.orEmpty()
        }
        if (hostname.isEmpty() || rawAddr.isEmpty() || username.isEmpty() || password.isEmpty()) return null

        val server: String
        var port = 443
        if (rawAddr.startsWith("[")) {
            val closeIdx = rawAddr.indexOf(']')
            if (closeIdx <= 1) return null
            server = rawAddr.substring(1, closeIdx).trim()
            if (server.isEmpty()) return null
            val rest = rawAddr.substring(closeIdx + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return null
                port = rest.substring(1).trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
        } else {
            val firstColon = rawAddr.indexOf(':')
            val lastColon = rawAddr.lastIndexOf(':')
            if (firstColon >= 0) {
                if (firstColon != lastColon) return null // unbracketed IPv6 without port ambiguity
                server = rawAddr.substring(0, lastColon).trim()
                port = rawAddr.substring(lastColon + 1).trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                if (server.isEmpty()) return null
            } else {
                server = rawAddr
            }
        }

        val upstreamQuic = when ((obj["upstream_protocol"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()) {
            "", "http2", "h2" -> false
            "http3", "h3" -> true
            else -> return null
        }

        val tlsFp = when ((obj["tls_profile"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()) {
            "" -> ""
            "chrome", "chrome_canary" -> "chrome"
            "safari" -> "safari"
            "firefox" -> "firefox"
            "okhttp" -> "android"
            "openssl", "boringssl" -> ""
            else -> return null
        }

        val certElem = obj["certificate"]
        val tlsCertPem = if (certElem == null || certElem is kotlinx.serialization.json.JsonNull) {
            ""
        } else {
            val certPrim = certElem as? JsonPrimitive ?: return null
            if (!certPrim.isString) return null
            val rawCert = certPrim.content.trim()
            if (rawCert.isEmpty()) "" else (ShareLinkParser.parseStrictCertPemOrDer(rawCert) ?: return null)
        }

        val customSni = (obj["custom_sni"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val displayName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val skipVerify = (obj["skip_verification"] as? JsonPrimitive)?.booleanOrNull == true
        val name = displayName.ifBlank { hostname }.ifBlank { "TrustTunnel $server:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.TRUSTTUNNEL,
                server = server,
                serverPort = port,
                username = username,
                password = password,
                trustTunnelQuic = upstreamQuic,
                congestionControl = "bbr",
                tlsEnabled = true,
                sni = customSni.ifBlank { hostname }.ifBlank { server },
                tlsCertificate = tlsCertPem,
                utlsFingerprint = tlsFp,
                allowInsecure = skipVerify,
            ),
        )
    }

    private fun hasOnlyRoutingOutbounds(root: JsonObject): Boolean {
        val outbounds = root["outbounds"] as? JsonArray ?: return false
        if (!(root["endpoints"] as? JsonArray).isNullOrEmpty()) return false
        return outbounds.all { entry ->
            val type = ((entry as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
            type in routingOutboundTypes
        }
    }

    private fun isIncompatibleV2RayJson(root: JsonObject): Boolean {
        val logObj = root["log"] as? JsonObject
        if (logObj != null && logObj.containsKey("loglevel")) return true
        if (root.containsKey("routing") && !root.containsKey("route")) return true
        for (key in listOf("outbounds", "inbounds")) {
            val arr = root[key] as? JsonArray ?: continue
            for (elem in arr) {
                val m = elem as? JsonObject ?: continue
                val hasProtocol = m["protocol"]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true
                val hasType = m["type"]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true
                if (hasProtocol && !hasType) return true
            }
        }
        return false
    }

    private fun extractSingBoxJsonProxiesWithMeta(root: JsonObject): JsonExtractResult {
        val out = mutableListOf<ParsedProxy>()
        var rejectedKnown = 0
        var hasUnknownCustom = false
        val endpoints = root["endpoints"] as? JsonArray
        endpoints?.forEach { elem ->
            val ep = elem as? JsonObject ?: return@forEach
            val epType = (ep["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            when (epType) {
                "openconnect" -> {
                    val parsed = runCatching { parseOpenConnectEndpoint(ep) }.getOrNull()
                    if (parsed != null) out.add(parsed) else rejectedKnown++
                }
                "wireguard", "amneziawg" -> {
                    val parsed = runCatching { parseSingBoxWireGuardEndpoint(ep) }.getOrNull()
                    if (parsed != null) out.add(parsed) else rejectedKnown++
                }
                "openvpn-client" -> {
                    val parsed = runCatching { parseSingBoxOpenVpnEndpoint(ep) }.getOrNull()
                    if (parsed != null) out.add(parsed) else rejectedKnown++
                }
                else -> if (epType.isNotEmpty()) hasUnknownCustom = true
            }
        }
        val outbounds = root["outbounds"] as? JsonArray
        outbounds?.forEach { elem ->
            val ob = elem as? JsonObject ?: return@forEach
            val obType = (ob["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            if (obType in routingOutboundTypes) return@forEach
            val sb = runCatching { parseSingBoxOutbound(ob) }.getOrNull()
            if (sb != null) {
                out.add(sb)
                return@forEach
            }
            val v2 = runCatching { parseV2RayOutbound(ob) }.getOrNull().orEmpty()
            if (v2.isNotEmpty()) {
                out.addAll(v2)
                return@forEach
            }
            if (obType in knownSingBoxOutboundTypes) {
                rejectedKnown++
            } else if (obType.isNotEmpty()) {
                hasUnknownCustom = true
            }
        }
        return JsonExtractResult(
            proxies = out,
            rejectedKnown = rejectedKnown,
            hasUnknownCustom = hasUnknownCustom,
        )
    }

    private fun extractSingBoxJsonProxies(root: JsonObject): List<ParsedProxy> =
        extractSingBoxJsonProxiesWithMeta(root).proxies

    private fun parseV2RayOutbound(ob: JsonObject): List<ParsedProxy> {
        val proto = ob["protocol"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: return emptyList()
        if (proto in setOf("", "freedom", "blackhole", "dns", "loopback", "direct", "block")) return emptyList()
        val settings = ob["settings"] as? JsonObject ?: return emptyList()
        val tag = ob["tag"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val stream = ob["streamSettings"] as? JsonObject

        val sec = stream?.get("security")?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        val tlsObj = stream?.get("tlsSettings") as? JsonObject
        val realObj = stream?.get("realitySettings") as? JsonObject
        val tlsEnabled = sec == "tls" || sec == "reality"
        val realityEnabled = sec == "reality"
        val sni = when (sec) {
            "reality" -> realObj?.get("serverName")?.jsonPrimitive?.contentOrNull.orEmpty()
            "tls" -> tlsObj?.get("serverName")?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> ""
        }
        val insecure = tlsObj?.get("allowInsecure")?.jsonPrimitive?.booleanOrNull == true
        val alpn = (tlsObj?.get("alpn") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val fp = when (sec) {
            "reality" -> realObj?.get("fingerprint")?.jsonPrimitive?.contentOrNull.orEmpty()
            "tls" -> tlsObj?.get("fingerprint")?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> ""
        }
        val realityPbk = realObj?.get("publicKey")?.jsonPrimitive?.contentOrNull.orEmpty()
        val realitySid = realObj?.get("shortId")?.jsonPrimitive?.contentOrNull.orEmpty()

        val trType = SubscriptionCompat.transport(stream?.get("network")?.jsonPrimitive?.contentOrNull.orEmpty())
        val wsObj = stream?.get("wsSettings") as? JsonObject
        val grpcObj = stream?.get("grpcSettings") as? JsonObject
        val upObj = stream?.get("httpupgradeSettings") as? JsonObject
        val httpObj = stream?.get("httpSettings") as? JsonObject
        val xhttpObj = (stream?.get("xhttpSettings") as? JsonObject) ?: (stream?.get("splithttpSettings") as? JsonObject)
        val wsHeaders = wsObj?.get("headers") as? JsonObject

        val trPath = when (trType) {
            "ws" -> (wsObj?.get("path") as? JsonPrimitive)?.contentOrNull.orEmpty()
            "httpupgrade" -> (upObj?.get("path") as? JsonPrimitive)?.contentOrNull.orEmpty()
            "http" -> (httpObj?.get("path") as? JsonPrimitive)?.contentOrNull.orEmpty()
            "xhttp" -> (xhttpObj?.get("path") as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
        }
        val trHost = when (trType) {
            "ws" -> (wsObj?.get("host") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (wsHeaders?.get("Host") as? JsonPrimitive)?.contentOrNull
                ?: (wsHeaders?.get("host") as? JsonPrimitive)?.contentOrNull
                ?: ""
            "httpupgrade" -> (upObj?.get("host") as? JsonPrimitive)?.contentOrNull.orEmpty()
            "http" -> when (val hElem = httpObj?.get("host")) {
                is JsonArray -> hElem.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                is JsonPrimitive -> hElem.contentOrNull.orEmpty()
                else -> ""
            }
            "xhttp" -> (xhttpObj?.get("host") as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
        }
        val grpcService = if (trType == "grpc") {
            (grpcObj?.get("serviceName") as? JsonPrimitive)?.contentOrNull.orEmpty()
        } else {
            ""
        }
        val xhttpMode = if (trType == "xhttp") (xhttpObj?.get("mode") as? JsonPrimitive)?.contentOrNull.orEmpty() else ""
        val xhttpExtra = if (trType == "xhttp") transportExtra(xhttpObj) else ""

        val out = mutableListOf<ParsedProxy>()
        when (proto) {
            "vless", "vmess" -> {
                val vnext = settings["vnext"] as? JsonArray ?: return emptyList()
                vnext.forEach { vnElem ->
                    val vn = vnElem as? JsonObject ?: return@forEach
                    val server = vn["address"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        ?: return@forEach
                    val port = vn["port"]?.jsonPrimitive?.intOrNull
                        ?: vn["port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: 443
                    val users = vn["users"] as? JsonArray ?: return@forEach
                    users.forEach { uElem ->
                        val u = uElem as? JsonObject ?: return@forEach
                        val uuid = u["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                            ?: return@forEach
                        val cfg = if (proto == "vless") {
                            ProxyConfig(
                                protocol = ProxyProtocol.VLESS,
                                vlessEncryption = u.stringValue("encryption"),
                                server = server,
                                serverPort = port,
                                uuid = uuid,
                                flow = normalizeVlessFlow(u["flow"]?.jsonPrimitive?.contentOrNull.orEmpty()),
                                packetEncoding = "xudp",
                                transport = trType,
                                transportPath = trPath,
                                transportHost = trHost,
                                grpcServiceName = grpcService,
                                xhttpMode = xhttpMode,
                                xhttpExtra = xhttpExtra,
                                wsEarlyData = wsObj?.stringValue("maxEarlyData")?.toIntOrNull() ?: 0,
                                wsEarlyDataHeader = wsObj?.stringValue("earlyDataHeaderName").orEmpty(),
                                tlsEnabled = tlsEnabled,
                                sni = sni.ifBlank { if (tlsEnabled) server else "" },
                                alpn = alpn,
                                allowInsecure = insecure,
                                utlsFingerprint = fp,
                                realityEnabled = realityEnabled,
                                realityPublicKey = realityPbk,
                                realityShortId = realitySid,
                            )
                        } else {
                            ProxyConfig(
                                protocol = ProxyProtocol.VMESS,
                                server = server,
                                serverPort = port,
                                uuid = uuid,
                                security = u["security"]?.jsonPrimitive?.contentOrNull?.ifBlank { "auto" } ?: "auto",
                                alterId = u["alterId"]?.jsonPrimitive?.intOrNull ?: 0,
                                transport = trType,
                                transportPath = trPath,
                                transportHost = trHost,
                                grpcServiceName = grpcService,
                                xhttpMode = xhttpMode,
                                xhttpExtra = xhttpExtra,
                                wsEarlyData = wsObj?.stringValue("maxEarlyData")?.toIntOrNull() ?: 0,
                                wsEarlyDataHeader = wsObj?.stringValue("earlyDataHeaderName").orEmpty(),
                                tlsEnabled = tlsEnabled,
                                sni = sni.ifBlank { if (tlsEnabled) server else "" },
                                alpn = alpn,
                                allowInsecure = insecure,
                                utlsFingerprint = fp,
                                realityEnabled = realityEnabled,
                                realityPublicKey = realityPbk,
                                realityShortId = realitySid,
                            )
                        }
                        out.add(ParsedProxy(name = tag.ifBlank { "${proto.uppercase()} $server:$port" }, config = cfg))
                    }
                }
            }
            "trojan", "shadowsocks", "socks", "http" -> {
                val servers = settings["servers"] as? JsonArray ?: return emptyList()
                servers.forEach { srvElem ->
                    val srv = srvElem as? JsonObject ?: return@forEach
                    val server = srv["address"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        ?: return@forEach
                    val port = srv["port"]?.jsonPrimitive?.intOrNull
                        ?: srv["port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: 443
                    val cfg = when (proto) {
                        "trojan" -> {
                            val pw = srv["password"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: return@forEach
                            ProxyConfig(
                                protocol = ProxyProtocol.TROJAN,
                                server = server,
                                serverPort = port,
                                password = pw,
                                transport = trType,
                                transportPath = trPath,
                                transportHost = trHost,
                                grpcServiceName = grpcService,
                                xhttpMode = xhttpMode,
                                xhttpExtra = xhttpExtra,
                                wsEarlyData = wsObj?.stringValue("maxEarlyData")?.toIntOrNull() ?: 0,
                                wsEarlyDataHeader = wsObj?.stringValue("earlyDataHeaderName").orEmpty(),
                                tlsEnabled = true,
                                sni = sni.ifBlank { server },
                                alpn = alpn,
                                allowInsecure = insecure,
                                utlsFingerprint = fp,
                                realityEnabled = realityEnabled,
                                realityPublicKey = realityPbk,
                                realityShortId = realitySid,
                            )
                        }
                        "shadowsocks" -> ProxyConfig(
                            protocol = ProxyProtocol.SHADOWSOCKS,
                            server = server,
                            serverPort = port,
                            method = normalizeSsCipher(srv["method"]?.jsonPrimitive?.contentOrNull ?: "aes-256-gcm"),
                            password = srv["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        )
                        "socks" -> {
                            val u = (srv["users"] as? JsonArray)?.firstOrNull() as? JsonObject
                            ProxyConfig(
                                protocol = ProxyProtocol.SOCKS5,
                                server = server,
                                serverPort = port,
                                username = u?.get("user")?.jsonPrimitive?.contentOrNull.orEmpty(),
                                password = u?.get("pass")?.jsonPrimitive?.contentOrNull.orEmpty(),
                            )
                        }
                        "http" -> {
                            val u = (srv["users"] as? JsonArray)?.firstOrNull() as? JsonObject
                            ProxyConfig(
                                protocol = ProxyProtocol.HTTP,
                                server = server,
                                serverPort = port,
                                username = u?.get("user")?.jsonPrimitive?.contentOrNull.orEmpty(),
                                password = u?.get("pass")?.jsonPrimitive?.contentOrNull.orEmpty(),
                                tlsEnabled = tlsEnabled,
                                sni = sni,
                                allowInsecure = insecure,
                            )
                        }
                        else -> return@forEach
                    }
                    out.add(ParsedProxy(name = tag.ifBlank { "${proto.uppercase()} $server:$port" }, config = cfg))
                }
            }
        }
        return out
    }

    private fun JsonObject.stringValue(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.strings(key: String): List<String> = when (val value = get(key)) {
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(value.contentOrNull)
        else -> emptyList()
    }

    private fun parseOpenConnectEndpoint(ep: JsonObject): ParsedProxy? {
        val server = ep.stringValue("server").trim()
        if (server.isEmpty()) return null
        val uri = runCatching { URI(if ("://" in server) server else "https://$server") }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() } ?: return null
        val tls = ep["tls"] as? JsonObject ?: JsonObject(emptyMap())
        return ParsedProxy(
            name = ep.stringValue("tag").ifBlank { "OpenConnect $host" },
            config = ProxyConfig(
                protocol = ProxyProtocol.OPENCONNECT,
                server = host,
                serverPort = uri.port.takeIf { it > 0 } ?: 443,
                username = ep.stringValue("username"),
                password = ep.stringValue("password"),
                ocFlavor = ep.stringValue("flavor").ifBlank { "anyconnect" },
                ocPath = uri.rawPath.orEmpty(),
                ocAuthGroup = ep.stringValue("auth_group"),
                ocCookie = ep.stringValue("cookie"),
                ocNoUdp = ep.stringValue("no_udp").toBoolean(),
                ocFingerprint = tls.strings("peer_fingerprint").firstOrNull().orEmpty(),
                ocCa = tls.strings("certificate_authority").joinToString("\n"),
                ocCertificate = tls.strings("client_certificate").joinToString("\n"),
                ocKey = tls.strings("client_key").joinToString("\n"),
                sni = tls.stringValue("server_name"),
                allowInsecure = tls.stringValue("insecure").toBoolean(),
            ),
        )
    }

    private fun parseSingBoxAmnezia(el: JsonElement?): Pair<Map<String, String>, Boolean> {
        if (el == null || el is kotlinx.serialization.json.JsonNull) return emptyMap<String, String>() to true
        val obj = el as? JsonObject ?: return emptyMap<String, String>() to false
        val seen = hashSetOf<String>()
        val out = linkedMapOf<String, String>()
        for ((rawKey, v) in obj) {
            val k = rawKey.trim().lowercase()
            if (k.isEmpty()) continue
            if (!seen.add(k)) return emptyMap<String, String>() to false
            if (v is kotlinx.serialization.json.JsonNull) continue
            val prim = v as? JsonPrimitive ?: return emptyMap<String, String>() to false
            val vs = prim.content.trim()
            if (vs.isNotEmpty()) out[k] = vs
        }
        return out to true
    }

    private fun parseClashAmnezia(raw: Any?): Pair<Map<String, String>, Boolean> {
        if (raw == null) return emptyMap<String, String>() to true
        val map = raw as? Map<*, *> ?: return emptyMap<String, String>() to false
        val seen = hashSetOf<String>()
        val out = linkedMapOf<String, String>()
        for ((rawKey, v) in map) {
            val k = rawKey?.toString()?.trim()?.lowercase().orEmpty()
            if (k.isEmpty()) continue
            if (!seen.add(k)) return emptyMap<String, String>() to false
            val vs = v?.toString()?.trim().orEmpty()
            if (vs.isNotEmpty()) out[k] = vs
        }
        return out to true
    }

    private fun parseSingBoxWireGuardEndpoint(ep: JsonObject): ParsedProxy? {
        val peers = ep["peers"] as? JsonArray ?: return null
        val peer = peers.firstOrNull() as? JsonObject ?: return null
        val server = peer["address"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val port = peer["port"]?.jsonPrimitive?.intOrNull ?: return null
        val privKey = ep["private_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val pubKey = peer["public_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val addrs = (ep["address"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.filter { it.isNotBlank() }
            ?.ifEmpty { listOf("10.0.0.2/32") }
            ?: listOf("10.0.0.2/32")
        val reserved = (peer["reserved"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
        val (wgAmnezia, awgOk) = parseSingBoxAmnezia(ep["amnezia"])
        if (!awgOk) return null
        val tag = ep["tag"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "WG $server:$port"
        return ParsedProxy(
            name = tag,
            config = ProxyConfig(
                protocol = ProxyProtocol.WIREGUARD,
                server = server,
                serverPort = port,
                wgPrivateKey = privKey,
                wgAmnezia = wgAmnezia,
                wgPeerPublicKey = pubKey,
                wgPreSharedKey = peer["pre_shared_key"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                wgLocalAddresses = addrs,
                wgReserved = reserved,
                wgMtu = ep["mtu"]?.jsonPrimitive?.intOrNull ?: 1280,
            ),
        )
    }

    private fun parseSingBoxOpenVpnEndpoint(ep: JsonObject): ParsedProxy? {
        fun strList(el: JsonElement?): List<String> = when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
            is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            else -> emptyList()
        }
        var server = (ep["server"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        var port = (ep["server_port"] as? JsonPrimitive)?.intOrNull ?: 1194
        if (server.isEmpty()) {
            val first = (ep["servers"] as? JsonArray)?.firstOrNull() as? JsonObject
            server = (first?.get("server") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            port = (first?.get("server_port") as? JsonPrimitive)?.intOrNull ?: 1194
        }
        if (server.isEmpty()) return null
        val tlsObj = ep["tls"] as? JsonObject
        val cwObj = tlsObj?.get("control_wrap") as? JsonObject
        val tag = (ep["tag"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "OpenVPN $server:$port"
        return ParsedProxy(
            name = tag,
            config = ProxyConfig(
                protocol = ProxyProtocol.OPENVPN,
                server = server,
                serverPort = port,
                ovpnMode = (ep["mode"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "tls" } ?: "tls",
                ovpnNetwork = (ep["network"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "udp" } ?: "udp",
                username = (ep["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                password = (ep["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                sni = (tlsObj?.get("server_name") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                allowInsecure = (tlsObj?.get("certificate_profile") as? JsonPrimitive)?.contentOrNull.equals("insecure", true),
                ovpnCaCert = strList(tlsObj?.get("certificate")).joinToString("\n"),
                ovpnPeerFingerprints = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprints(
                    strList(tlsObj?.get("peer_fingerprint")),
                ),
                ovpnClientCert = strList(tlsObj?.get("client_certificate")).joinToString("\n"),
                ovpnClientKey = strList(tlsObj?.get("client_key")).joinToString("\n"),
                ovpnStaticKey = strList(ep["static_key"]).joinToString("\n"),
                ovpnTlsCryptType = (cwObj?.get("type") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ovpnTlsCryptKey = strList(cwObj?.get("key")).joinToString("\n"),
                ovpnKeyDirection = (cwObj?.get("direction") as? JsonPrimitive)?.contentOrNull
                    ?: (ep["key_direction"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ovpnCipher = (ep["cipher"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ovpnDataCiphers = strList(ep["data_ciphers"]),
                ovpnAuth = (ep["auth"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ovpnLocalAddresses = strList(ep["address"]),
                ovpnMtu = (ep["mtu"] as? JsonPrimitive)?.intOrNull ?: 0,
            ),
        )
    }

    private fun parseSingBoxOutbound(ob: JsonObject): ParsedProxy? {
        val type = ob["type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: return null
        if (type in routingOutboundTypes) return null

        val realm = (ob["realm"] as? JsonObject)?.takeIf { type == "hysteria2" }
        val normRealm = realm?.let { SingBoxConfigBuilder.normalizeRealmUrl(it.stringValue("server_url")) ?: return null }
        val server = normRealm?.host
            ?: ob.stringValue("server").trim().takeIf { it.isNotBlank() } ?: return null
        val portRange = (ob["port_range"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val hoppingPorts = if (type == "hysteria2" && realm == null) {
            ob.strings("server_ports").filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        val port: Int = normRealm?.port
            ?: ob["server_port"]?.jsonPrimitive?.intOrNull
            ?: ob["server_port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: hoppingPorts.firstNotNullOfOrNull { parseFirstPortFromPortsSpec(it.replace(':', '-')) }
            ?: (if (type == "mieru" && portRange.isNotEmpty()) portRange.substringBefore("-").trim().toIntOrNull() else null)
            ?: (if (type == "masque") 2408 else null)
            ?: return null
        val tag = ob["tag"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: "$server:$port"

        val tlsObj = ob["tls"] as? JsonObject
        val tlsEnabled = tlsObj?.get("enabled")?.jsonPrimitive?.booleanOrNull == true
        val sni = tlsObj?.get("server_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val insecure = tlsObj?.get("insecure")?.jsonPrimitive?.booleanOrNull == true
        val tlsCertificate = when (val certElem = tlsObj?.get("certificate")) {
            is JsonArray -> certElem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
            is JsonPrimitive -> certElem.contentOrNull.orEmpty()
            else -> ""
        }
        val alpn = (tlsObj?.get("alpn") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val utlsObj = tlsObj?.get("utls") as? JsonObject
        val fp = if (utlsObj?.get("enabled")?.jsonPrimitive?.booleanOrNull == true) {
            utlsObj["fingerprint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        } else {
            ""
        }
        val realityObj = tlsObj?.get("reality") as? JsonObject
        val realityEnabled = realityObj?.get("enabled")?.jsonPrimitive?.booleanOrNull == true
        val realityPbk = realityObj?.get("public_key")?.jsonPrimitive?.contentOrNull.orEmpty()
        val realitySid = realityObj?.get("short_id")?.jsonPrimitive?.contentOrNull.orEmpty()
        val echObj = tlsObj?.get("ech") as? JsonObject
        val echEnabled = (echObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        val echConfig = when (val cfgElem = echObj?.get("config")) {
            is JsonArray -> cfgElem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
            is JsonPrimitive -> cfgElem.contentOrNull.orEmpty()
            else -> ""
        }
        val echQueryServerName = (echObj?.get("query_server_name") as? JsonPrimitive)?.contentOrNull.orEmpty()

        val plugin = SubscriptionCompat.plugin((ob["plugin"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        val muxObj = ob["multiplex"] as? JsonObject
        val muxEnabled = (muxObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        val muxProtocol = (muxObj?.get("protocol") as? JsonPrimitive)?.contentOrNull?.ifBlank { "h2mux" } ?: "h2mux"
        val muxMaxConns = (muxObj?.get("max_connections") as? JsonPrimitive)?.intOrNull ?: 0
        val muxMinStreams = (muxObj?.get("min_streams") as? JsonPrimitive)?.intOrNull ?: 0
        val muxMaxStreams = (muxObj?.get("max_streams") as? JsonPrimitive)?.intOrNull ?: 0
        val muxPadding = (muxObj?.get("padding") as? JsonPrimitive)?.booleanOrNull == true

        val trObj = ob["transport"] as? JsonObject
        val trType = SubscriptionCompat.transport((trObj?.get("type") as? JsonPrimitive)?.contentOrNull.orEmpty())
        val trPath = (trObj?.get("path") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val trHeaders = trObj?.get("headers") as? JsonObject
        val extraHeaders = trHeaders.orEmpty().mapNotNull { (key, value) ->
            if (key.equals("host", ignoreCase = true)) return@mapNotNull null
            val items = if (value is JsonArray) value else listOf(value)
            val values = items.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (values.isEmpty()) null else key to values
        }.toMap()
        val hdrHostElem = trHeaders?.get("Host") ?: trHeaders?.get("host")
        val trHeaderHost = when (hdrHostElem) {
            is JsonPrimitive -> hdrHostElem.contentOrNull
            is JsonArray -> hdrHostElem.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
            else -> null
        }
        val trHostField = when (val hostElem = trObj?.get("host")) {
            is JsonArray -> hostElem.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> hostElem.contentOrNull
            else -> null
        }
        val trHost = trHeaderHost ?: trHostField ?: ""
        val grpcService = (trObj?.get("service_name") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val xhttpMode = (trObj?.get("mode") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val xhttpExtra = transportExtra(trObj)

        val config = when (type) {
            "vless" -> ProxyConfig(
                protocol = ProxyProtocol.VLESS,
                vlessEncryption = ob.stringValue("encryption"),
                server = server,
                serverPort = port,
                uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null,
                flow = normalizeVlessFlow(ob["flow"]?.jsonPrimitive?.contentOrNull.orEmpty()),
                packetEncoding = ob["packet_encoding"]?.jsonPrimitive?.contentOrNull ?: "xudp",
                transport = trType,
                transportPath = trPath,
                transportHost = trHost,
                transportHeaders = extraHeaders,
                httpMethod = (trObj?.get("method") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = trObj?.stringValue("max_early_data")?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = trObj?.stringValue("early_data_header_name").orEmpty(),
                tlsEnabled = tlsEnabled || realityEnabled,
                sni = sni,
                alpn = alpn,
                allowInsecure = insecure,
                tlsCertificate = tlsCertificate,
                utlsFingerprint = fp,
                realityEnabled = realityEnabled,
                realityPublicKey = realityPbk,
                realityShortId = realitySid,
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "vmess" -> ProxyConfig(
                protocol = ProxyProtocol.VMESS,
                server = server,
                serverPort = port,
                uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null,
                alterId = ob["alter_id"]?.jsonPrimitive?.intOrNull ?: 0,
                security = ob["security"]?.jsonPrimitive?.contentOrNull ?: "auto",
                transport = trType,
                transportPath = trPath,
                transportHost = trHost,
                transportHeaders = extraHeaders,
                httpMethod = (trObj?.get("method") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = trObj?.stringValue("max_early_data")?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = trObj?.stringValue("early_data_header_name").orEmpty(),
                tlsEnabled = tlsEnabled || realityEnabled,
                sni = sni,
                alpn = alpn,
                allowInsecure = insecure,
                tlsCertificate = tlsCertificate,
                utlsFingerprint = fp,
                realityEnabled = realityEnabled,
                realityPublicKey = realityPbk,
                realityShortId = realitySid,
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "shadowsocks" -> ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKS,
                server = server,
                serverPort = port,
                method = normalizeSsCipher(ob["method"]?.jsonPrimitive?.contentOrNull ?: "aes-256-gcm"),
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                plugin = plugin,
                pluginOpts = SubscriptionCompat.pluginOptions(plugin, ob["plugin_opts"]?.jsonPrimitive?.contentOrNull.orEmpty()),
                ssUotVersion = SubscriptionCompat.uotVersion(ob),
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "trojan" -> ProxyConfig(
                protocol = ProxyProtocol.TROJAN,
                server = server,
                serverPort = port,
                password = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null,
                transport = trType,
                transportPath = trPath,
                transportHost = trHost,
                transportHeaders = extraHeaders,
                httpMethod = (trObj?.get("method") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = trObj?.stringValue("max_early_data")?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = trObj?.stringValue("early_data_header_name").orEmpty(),
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                tlsCertificate = tlsCertificate,
                utlsFingerprint = fp,
                realityEnabled = realityEnabled,
                realityPublicKey = realityPbk,
                realityShortId = realitySid,
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "hysteria2" -> {
                val obfsObj = ob["obfs"] as? JsonObject
                ProxyConfig(
                    protocol = ProxyProtocol.HYSTERIA2,
                    realmUrl = normRealm?.url.orEmpty(),
                    realmId = realm?.stringValue("realm_id").orEmpty(),
                    realmToken = realm?.stringValue("token").orEmpty(),
                    realmStun = realm?.strings("stun_servers").orEmpty(),
                    realmIpVersion = realm?.stringValue("ip_version")?.toIntOrNull() ?: 0,
                    server = server,
                    serverPort = port,
                    password = ob["password"]?.jsonPrimitive?.contentOrNull ?: return null,
                    tlsEnabled = true,
                    sni = sni.ifBlank { server },
                    alpn = alpn,
                    allowInsecure = insecure,
                    obfsType = SubscriptionCompat.hysteria2Obfs(obfsObj?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()),
                    obfsPassword = obfsObj?.get("password")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    upMbps = ob["up_mbps"]?.jsonPrimitive?.intOrNull ?: 0,
                    downMbps = ob["down_mbps"]?.jsonPrimitive?.intOrNull ?: 0,
                    serverPorts = hoppingPorts,
                    hopInterval = ob.hopInterval(),
                )
            }
            "hysteria" -> {
                val sp = (ob["server_ports"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.filter { it.isNotBlank() }
                    ?: listOfNotNull(ob["server_ports"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() })
                ProxyConfig(
                    protocol = ProxyProtocol.HYSTERIA,
                    server = server,
                    serverPort = port,
                    password = ob["auth_str"]?.jsonPrimitive?.contentOrNull
                        ?: ob["auth"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    tlsEnabled = true,
                    sni = sni.ifBlank { server },
                    alpn = alpn,
                    allowInsecure = insecure,
                    obfsPassword = ob["obfs"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    upMbps = (ob["up_mbps"]?.jsonPrimitive?.intOrNull ?: parseMbps(ob["up"]?.jsonPrimitive?.contentOrNull, 50)).coerceAtLeast(1),
                    downMbps = (ob["down_mbps"]?.jsonPrimitive?.intOrNull ?: parseMbps(ob["down"]?.jsonPrimitive?.contentOrNull, 100)).coerceAtLeast(1),
                    serverPorts = sp,
                    hopInterval = ob.hopInterval(),
                )
            }
            "anytls" -> ProxyConfig(
                protocol = ProxyProtocol.ANYTLS,
                server = server,
                serverPort = port,
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = fp,
                realityEnabled = realityEnabled,
                realityPublicKey = realityPbk,
                realityShortId = realitySid,
                idleSessionCheckInterval = ob["idle_session_check_interval"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                idleSessionTimeout = ob["idle_session_timeout"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                minIdleSession = ob["min_idle_session"]?.jsonPrimitive?.intOrNull ?: 0,
            )
            "shadowtls" -> ProxyConfig(
                protocol = ProxyProtocol.SHADOWTLS,
                server = server,
                serverPort = port,
                protocolVersion = ob["version"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..3 } ?: 3,
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = fp,
            )
            "ssh" -> {
                val pk = when (val pkEl = ob["private_key"]) {
                    is JsonArray -> pkEl.mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString("\n")
                    else -> pkEl?.jsonPrimitive?.contentOrNull.orEmpty()
                }
                val hks = when (val hkEl = ob["host_key"]) {
                    is JsonArray -> hkEl.mapNotNull { it.jsonPrimitive.contentOrNull }.filter { it.isNotBlank() }
                    else -> listOfNotNull(hkEl?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() })
                }
                ProxyConfig(
                    protocol = ProxyProtocol.SSH,
                    server = server,
                    serverPort = port,
                    username = ob["user"]?.jsonPrimitive?.contentOrNull?.ifBlank { "root" } ?: "root",
                    password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sshPrivateKey = pk,
                    sshPrivateKeyPassphrase = ob["private_key_passphrase"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sshHostKey = hks,
                    sshClientVersion = ob["client_version"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            }
            "snell" -> ProxyConfig(
                protocol = ProxyProtocol.SNELL,
                server = server,
                serverPort = port,
                protocolVersion = if (ob["version"]?.jsonPrimitive?.intOrNull == 6) 6 else 4,
                password = ob["psk"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                snellUserKey = ob["userkey"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                snellReuse = ob["reuse"]?.jsonPrimitive?.booleanOrNull == true,
                obfsType = ob["obfs_mode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                transportHost = ob["obfs_host"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                snellMode = ob["mode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
            "tuic" -> ProxyConfig(
                protocol = ProxyProtocol.TUIC,
                server = server,
                serverPort = port,
                uuid = ob["uuid"]?.jsonPrimitive?.contentOrNull ?: return null,
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                congestionControl = ob["congestion_control"]?.jsonPrimitive?.contentOrNull ?: "bbr",
                udpRelayMode = ob["udp_relay_mode"]?.jsonPrimitive?.contentOrNull ?: "native",
                zeroRttHandshake = ob["zero_rtt_handshake"]?.jsonPrimitive?.booleanOrNull == true,
            )
            "wireguard" -> {
                val addrs = (ob["local_address"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.filter { it.isNotBlank() }
                    ?.ifEmpty { listOf("10.0.0.2/32") }
                    ?: listOf("10.0.0.2/32")
                val reserved = (ob["reserved"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
                ProxyConfig(
                    protocol = ProxyProtocol.WIREGUARD,
                    server = server,
                    serverPort = port,
                    wgPrivateKey = ob["private_key"]?.jsonPrimitive?.contentOrNull ?: return null,
                    wgPeerPublicKey = ob["peer_public_key"]?.jsonPrimitive?.contentOrNull ?: return null,
                    wgPreSharedKey = ob["pre_shared_key"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    wgLocalAddresses = addrs,
                    wgReserved = reserved,
                    wgMtu = ob["mtu"]?.jsonPrimitive?.intOrNull ?: 1280,
                )
            }
            "naive" -> {
                val uotVersion = SubscriptionCompat.uotVersion(ob)
                ProxyConfig(
                    protocol = ProxyProtocol.NAIVE,
                    server = server,
                    serverPort = port,
                    username = (ob["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    password = (ob["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    naiveQuic = (ob["quic"] as? JsonPrimitive)?.booleanOrNull == true,
                    naiveUot = uotVersion in 1..2,
                    naiveUotVersion = uotVersion.takeIf { it in 1..2 } ?: 0,
                    naiveInsecureConcurrency = (ob["insecure_concurrency"] as? JsonPrimitive)?.intOrNull ?: 0,
                    tlsEnabled = true,
                    sni = sni.ifBlank { server },
                    alpn = alpn,
                    allowInsecure = insecure,
                    utlsFingerprint = fp,
                    echEnabled = echEnabled,
                    echConfig = echConfig,
                    echQueryServerName = echQueryServerName,
                )
            }
            "shadowsocksr", "ssr" -> ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKSR,
                server = server,
                serverPort = port,
                method = (ob["method"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "aes-256-cfb" } ?: "aes-256-cfb",
                password = (ob["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ssrProtocol = (ob["protocol"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "origin" } ?: "origin",
                ssrProtocolParam = (ob["protocol_param"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ssrObfs = (ob["obfs"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "plain" } ?: "plain",
                ssrObfsParam = (ob["obfs_param"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
            "juicity" -> ProxyConfig(
                protocol = ProxyProtocol.JUICITY,
                server = server,
                serverPort = port,
                uuid = (ob["uuid"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                password = (ob["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                congestionControl = (ob["congestion_control"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "bbr" } ?: "bbr",
                juicityPinnedCertSha256 = (ob["pinned_certchain_sha256"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
            )
            "mieru" -> {
                val dialerObj = ob["dialer"] as? JsonObject
                ProxyConfig(
                    protocol = ProxyProtocol.MIERU,
                    server = server,
                    serverPort = port,
                    mieruPortRange = portRange,
                    mieruTransport = (ob["transport"] as? JsonPrimitive)?.contentOrNull?.uppercase()?.ifBlank { "TCP" } ?: "TCP",
                    username = (ob["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    password = (ob["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mieruMultiplexing = (ob["multiplexing"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mieruHandshakeMode = (ob["handshake_mode"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mieruTrafficPattern = (ob["traffic_pattern"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mieruMtu = (ob["mtu"] as? JsonPrimitive)?.intOrNull ?: 0,
                    mieruDialerProtocol = (dialerObj?.get("protocol") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty(),
                    mieruDialerHost = (dialerObj?.get("host") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                    mieruDialerPort = (dialerObj?.get("port") as? JsonPrimitive)?.intOrNull ?: 0,
                    mieruDialerUdpAssociate = (dialerObj?.get("socks5_udp_associate") as? JsonPrimitive)?.booleanOrNull == true,
                    mieruDialerUsername = (dialerObj?.get("username") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mieruDialerPassword = (dialerObj?.get("password") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                )
            }
            "trusttunnel" -> ProxyConfig(
                protocol = ProxyProtocol.TRUSTTUNNEL,
                server = server,
                serverPort = port,
                username = (ob["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                password = (ob["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                trustTunnelQuic = (ob["quic"] as? JsonPrimitive)?.booleanOrNull == true,
                trustTunnelHealthCheck = (ob["health_check"] as? JsonPrimitive)?.booleanOrNull == true,
                congestionControl = (ob["congestion_control"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "bbr" } ?: "bbr",
                tlsEnabled = true,
                sni = sni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                tlsCertificate = tlsCertificate,
                utlsFingerprint = fp,
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
            )
            "masque" -> {
                val addrs = ob.strings("local_address").flatMap { it.split(',') }
                    .map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("172.16.0.2/32") }
                ProxyConfig(
                    protocol = ProxyProtocol.MASQUE,
                    server = server,
                    serverPort = port,
                    masquePrivateKey = (ob["private_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    masquePublicKey = (ob["public_key"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    masqueLocalAddresses = addrs,
                    masqueUri = (ob["uri"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "https://cloudflareaccess.com" } ?: "https://cloudflareaccess.com",
                    masqueMtu = (ob["mtu"] as? JsonPrimitive)?.intOrNull ?: 1280,
                    masqueNetwork = ShareLinkParser.normalizeMasqueNetwork(
                        (ob["transport"] as? JsonPrimitive)?.contentOrNull
                            ?: (ob["network"] as? JsonPrimitive)?.contentOrNull,
                    ),
                    congestionControl = (ob["congestion_control"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
                        ?: (ob["congestion_controller"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
                        ?: "bbr",
                    tlsEnabled = true,
                    sni = sni,
                    allowInsecure = insecure,
                )
            }
            "socks" -> ProxyConfig(
                protocol = ProxyProtocol.SOCKS5,
                socksVersion = ob["version"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "5" },
                server = server,
                serverPort = port,
                username = ob["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
            "http" -> ProxyConfig(
                protocol = ProxyProtocol.HTTP,
                server = server,
                serverPort = port,
                username = ob["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                password = ob["password"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                tlsEnabled = tlsEnabled,
                sni = sni,
                allowInsecure = insecure,
            )
            else -> return null
        }
        val network = when (val value = ob["network"]) {
            is JsonArray -> value.singleOrNull()
            else -> value
        }
        val tcpOnly = (network as? JsonPrimitive)?.contentOrNull.equals("tcp", ignoreCase = true)
        return ParsedProxy(name = tag, config = config.copy(tcpOnly = tcpOnly))
    }

    private fun parseWireGuardConf(conf: String, fallbackName: String): List<ParsedProxy> {
        var section = ""
        var privateKey = ""
        val seenAmnezia = hashSetOf<String>()
        val amnezia = mutableMapOf<String, String>()
        val addresses = mutableListOf<String>()
        var mtu = 1280

        data class PeerAcc(
            var endpoint: String = "",
            var publicKey: String = "",
            var presharedKey: String = "",
            var reserved: List<Int> = emptyList(),
        )
        val peers = mutableListOf<PeerAcc>()
        var currentPeer: PeerAcc? = null

        for (rawLine in conf.lines()) {
            val line = rawLine.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                if (section == "peer") {
                    currentPeer = PeerAcc().also { peers.add(it) }
                }
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val k = line.substring(0, eq).trim().lowercase()
            val v = line.substring(eq + 1).trim()
            if (section == "interface") {
                when (k) {
                    "privatekey" -> privateKey = v
                    "jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4" -> {
                        if (!seenAmnezia.add(k) || v.isEmpty()) return emptyList()
                        amnezia[k] = v
                    }
                    "i1", "i2", "i3", "i4", "i5" -> {
                        if (!seenAmnezia.add(k)) return emptyList()
                        if (v.isNotEmpty()) amnezia[k] = v
                    }
                    "address" -> v.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { addresses.add(it) }
                    "mtu" -> v.toIntOrNull()?.let { mtu = it }
                }
            } else if (section == "peer" && currentPeer != null) {
                when (k) {
                    "endpoint" -> currentPeer.endpoint = v
                    "publickey" -> currentPeer.publicKey = v
                    "presharedkey" -> currentPeer.presharedKey = v
                    "reserved" -> currentPeer.reserved = v.split(",").mapNotNull { it.trim().toIntOrNull() }
                }
            }
        }
        if (privateKey.isBlank() || peers.isEmpty()) return emptyList()
        val resolvedAddrs = addresses.ifEmpty { listOf("10.0.0.2/32") }
        return peers.mapIndexedNotNull { idx, peer ->
            if (peer.publicKey.isBlank() || peer.endpoint.isBlank()) return@mapIndexedNotNull null
            val ep = peer.endpoint
            val (host, port) = if (ep.startsWith("[")) {
                val end = ep.indexOf(']')
                if (end <= 0) return@mapIndexedNotNull null
                val h = ep.substring(1, end)
                val p = ep.substring(end + 1).removePrefix(":").toIntOrNull() ?: return@mapIndexedNotNull null
                h to p
            } else {
                val colon = ep.lastIndexOf(':')
                if (colon <= 0) return@mapIndexedNotNull null
                val h = ep.substring(0, colon)
                val p = ep.substring(colon + 1).toIntOrNull() ?: return@mapIndexedNotNull null
                h to p
            }
            val label = if (peers.size == 1) fallbackName.ifBlank { "WG $host:$port" } else "${fallbackName.ifBlank { "WG" }} ${idx + 1}"
            ParsedProxy(
                name = label,
                config = ProxyConfig(
                    protocol = ProxyProtocol.WIREGUARD,
                    server = host,
                    serverPort = port,
                    wgPrivateKey = privateKey,
                    wgAmnezia = amnezia.toMap(),
                    wgPeerPublicKey = peer.publicKey,
                    wgPreSharedKey = peer.presharedKey,
                    wgLocalAddresses = resolvedAddrs,
                    wgReserved = peer.reserved,
                    wgMtu = mtu,
                ),
            )
        }
    }

    private fun looksLikeOpenVpnConf(raw: String): Boolean {
        var hasRemote = false
        var hasMarker = false
        for (line in raw.lines()) {
            val l = line.trim().lowercase()
            if (l.startsWith("remote ")) hasRemote = true
            if (l == "client" || l == "tls-client" || l.startsWith("dev ") || l.startsWith("proto ") ||
                l.startsWith("peer-fingerprint ") || l.startsWith("<peer-fingerprint>") ||
                l.startsWith("<ca>") || l.startsWith("<secret>") ||
                l.startsWith("<tls-crypt>") || l.startsWith("<tls-crypt-v2>") ||
                l.startsWith("<tls-auth>") || l.startsWith("<auth-user-pass>")
            ) {
                hasMarker = true
            }
        }
        return hasRemote && hasMarker
    }

    private fun parseOpenVpnConf(raw: String, fallbackName: String): ParsedProxy? {
        fun extractBlockRaw(tag: String): String {
            val lower = raw.lowercase()
            val open = "<$tag>"
            val close = "</$tag>"
            val start = lower.indexOf(open)
            if (start < 0) return ""
            val end = lower.indexOf(close, start + open.length)
            if (end < 0) return ""
            return raw.substring(start + open.length, end)
        }
        fun extractBlock(tag: String): String = extractBlockRaw(tag).trim()
        fun normProto(p: String): String = when (p.trim().lowercase()) {
            "tcp", "tcp-client", "tcp-server" -> "tcp"
            "tcp4", "tcp4-client" -> "tcp4"
            "tcp6", "tcp6-client" -> "tcp6"
            "udp4", "udp4-client" -> "udp4"
            "udp6", "udp6-client" -> "udp6"
            else -> "udp"
        }

        val ca = extractBlock("ca")
        val cert = extractBlock("cert")
        val key = extractBlock("key")
        val secret = extractBlock("secret")
        var inlineUser = ""
        var inlinePass = ""
        val authBlock = extractBlockRaw("auth-user-pass").trim('\r', '\n')
        if (authBlock.isNotEmpty()) {
            val authLines = authBlock.replace("\r\n", "\n").split("\n")
            if (authLines.isNotEmpty() && authLines[0].trim().isNotEmpty()) {
                inlineUser = authLines[0].trim()
            }
            if (authLines.size >= 2) {
                inlinePass = authLines[1].trimEnd('\r')
            }
        }
        val peerFingerprints = mutableListOf<String>()
        val fpBlock = extractBlock("peer-fingerprint")
        if (fpBlock.isNotEmpty()) {
            fpBlock.replace("\r\n", "\n").split("\n").forEach { line ->
                val fp = line.trim()
                if (fp.isNotEmpty() && !fp.startsWith("#") && !fp.startsWith(";")) {
                    val norm = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprint(fp)
                    if (norm.isNotEmpty()) peerFingerprints += norm
                }
            }
        }
        val (wrapType, wrapKey) = when {
            extractBlock("tls-crypt-v2").isNotEmpty() -> "tls_crypt_v2" to extractBlock("tls-crypt-v2")
            extractBlock("tls-crypt").isNotEmpty() -> "tls_crypt" to extractBlock("tls-crypt")
            extractBlock("tls-auth").isNotEmpty() -> "tls_auth" to extractBlock("tls-auth")
            else -> "" to ""
        }

        var server = ""
        var port = 1194
        var network = "udp"
        var cipher = ""
        var dataCiphers = emptyList<String>()
        var auth = ""
        var keyDir = ""
        var sni = ""
        var mtu = 0
        var addrs = emptyList<String>()

        var inBlock = false
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#") || t.startsWith(";")) continue
            if (t.startsWith("<") && t.endsWith(">")) {
                inBlock = !t.startsWith("</")
                continue
            }
            if (inBlock) continue
            val fields = t.split(Regex("\\s+"))
            if (fields.isEmpty()) continue
            when (fields[0].lowercase()) {
                "remote" -> if (fields.size >= 2 && server.isEmpty()) {
                    server = fields[1]
                    if (fields.size >= 3) fields[2].toIntOrNull()?.takeIf { it in 1..65535 }?.let { port = it }
                    if (fields.size >= 4) network = normProto(fields[3])
                }
                "port" -> if (fields.size >= 2) fields[1].toIntOrNull()?.takeIf { it in 1..65535 }?.let { port = it }
                "proto" -> if (fields.size >= 2) network = normProto(fields[1])
                "cipher" -> if (fields.size >= 2) cipher = fields[1]
                "data-ciphers", "ncp-ciphers" -> if (fields.size >= 2) {
                    dataCiphers = fields[1].split(":").map { it.trim() }.filter { it.isNotEmpty() }
                }
                "auth" -> if (fields.size >= 2) auth = fields[1]
                "key-direction" -> if (fields.size >= 2) {
                    keyDir = when (fields[1].lowercase()) {
                        "0", "server" -> "server"
                        "1", "client" -> "client"
                        else -> keyDir
                    }
                }
                "verify-x509-name" -> if (fields.size >= 2) sni = fields[1].trim('"', '\'')
                "peer-fingerprint" -> {
                    for (rawFp in fields.drop(1)) {
                        if (rawFp.startsWith("#") || rawFp.startsWith(";")) break
                        val norm = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprint(rawFp)
                        if (norm.isNotEmpty()) peerFingerprints += norm
                    }
                }
                "tun-mtu" -> if (fields.size >= 2) fields[1].toIntOrNull()?.takeIf { it >= 576 }?.let { mtu = it }
                "ifconfig" -> if (fields.size >= 2) {
                    val ip = fields[1]
                    addrs = listOf(if (ip.contains("/")) ip else "$ip/32")
                }
            }
        }
        if (server.isEmpty()) return null
        val normalizedPeerFps = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprints(peerFingerprints)
        val mode = if (secret.isNotEmpty() && ca.isEmpty() && normalizedPeerFps.isEmpty()) "static_key" else "tls"
        return ParsedProxy(
            name = fallbackName.ifBlank { "OpenVPN $server:$port" },
            config = ProxyConfig(
                protocol = ProxyProtocol.OPENVPN,
                server = server,
                serverPort = port,
                ovpnMode = mode,
                ovpnNetwork = network,
                username = inlineUser,
                password = inlinePass,
                sni = sni,
                ovpnCaCert = ca,
                ovpnPeerFingerprints = normalizedPeerFps,
                ovpnClientCert = cert,
                ovpnClientKey = key,
                ovpnStaticKey = secret,
                ovpnTlsCryptType = wrapType,
                ovpnTlsCryptKey = wrapKey,
                ovpnKeyDirection = keyDir,
                ovpnCipher = cipher,
                ovpnDataCiphers = dataCiphers,
                ovpnAuth = auth,
                ovpnLocalAddresses = addrs,
                ovpnMtu = mtu,
            ),
        )
    }

    private fun parseSip008Array(arr: JsonArray): List<ParsedProxy> = arr.mapNotNull { item ->
        val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
        val server = (obj["server"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val port = (obj["server_port"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..65535 } ?: return@mapNotNull null
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val password = (obj["password"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val remarks = (obj["remarks"] as? JsonPrimitive)?.contentOrNull ?: "$server:$port"
        val plugin = SubscriptionCompat.plugin((obj["plugin"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        ParsedProxy(
            name = remarks,
            config = ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKS,
                server = server,
                serverPort = port,
                method = normalizeSsCipher(method),
                password = password,
                plugin = plugin,
                pluginOpts = SubscriptionCompat.pluginOptions(plugin, (obj["plugin_opts"] as? JsonPrimitive)?.contentOrNull.orEmpty()),
            ),
        )
    }

    /**
     * Two critical SnakeYAML 2.3 reader protections in one zero-copy Reader:
     * 1. Works around SnakeYAML 2.3's StreamReader.update() bug where a UTF-16 high surrogate
     *    (e.g. country flag emojis 🇭🇰 / 🇯🇵) landing on the 1024-char buffer boundary throws
     *    `IndexOutOfBoundsException: Range [1024, 1024 + 1) out of bounds for length 1024`.
     *    Never ending a read chunk on a high surrogate guarantees SnakeYAML never hits that branch.
     * 2. Strips illegal YAML control chars (0x00..0x08, 0x0B, 0x0C, 0x0E..0x1F, 0x7F) that
     *    broken airport converters occasionally inject and which otherwise make SnakeYAML abort
     *    the entire document with `ReaderException: special characters are not allowed`.
     */
    private class SafeSurrogateReader(raw: String) : Reader() {
        private val src: String = sanitizeYamlControlChars(raw)
        private var pos = 0

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (pos >= src.length) return -1
            if (len <= 0) return 0
            var count = minOf(len, src.length - pos)
            if (count > 1 && Character.isHighSurrogate(src[pos + count - 1])) {
                count--
            }
            src.toCharArray(cbuf, off, pos, pos + count)
            pos += count
            return count
        }

        override fun close() = Unit

        companion object {
            private fun sanitizeYamlControlChars(input: String): String {
                var needsClean = false
                for (ch in input) {
                    if (isIllegalYamlChar(ch)) {
                        needsClean = true
                        break
                    }
                }
                if (!needsClean) return input
                val sb = StringBuilder(input.length)
                for (ch in input) {
                    if (!isIllegalYamlChar(ch)) sb.append(ch)
                }
                return sb.toString()
            }

            private fun isIllegalYamlChar(ch: Char): Boolean {
                val code = ch.code
                return (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') || code == 0x7F
            }
        }
    }

    private fun createSafeYaml(): Yaml {
        val opts = LoaderOptions().apply {
            codePointLimit = 50 * 1024 * 1024
            maxAliasesForCollections = 1000
        }
        // Preserve leading zeroes in credentials and Reality short IDs before YAML
        // turns an unquoted number into a decimal or octal integer.
        return Yaml(object : SafeConstructor(opts) {
            override fun constructObject(node: Node): Any? {
                if (node is MappingNode) {
                    for (item in node.value) {
                        val key = (item.keyNode as? ScalarNode)?.value ?: continue
                        val value = item.valueNode as? ScalarNode ?: continue
                        if (value.tag != Tag.NULL && (key == "short-id" || key == "password" || key == "obfs-password")) {
                            value.tag = Tag.STR
                        }
                    }
                }
                return super.constructObject(node)
            }
        })
    }

    private val globalFingerprintRegex = Regex("(?m)^\\s*global-client-fingerprint\\s*:\\s*['\"]?([a-zA-Z0-9_-]+)['\"]?")

    /**
     * Extracts ONLY the top-level `proxies:` YAML block so giant 10,000-line `rules:` sections
     * or syntax quirks in `dns:`/`proxy-groups:` never slow down or break proxy import.
     */
    private fun extractProxiesSection(yamlContent: String): String? {
        val lines = yamlContent.split('\n')
        val out = StringBuilder()
        var inProxies = false
        var baseIndent = 0
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (!inProxies) {
                val trimmedStart = line.trimStart()
                if (trimmedStart.startsWith("proxies:") && !trimmedStart.startsWith("#")) {
                    inProxies = true
                    baseIndent = line.length - trimmedStart.length
                    out.append(trimmedStart).append('\n')
                }
            } else {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    out.append(line).append('\n')
                    continue
                }
                // Explicit YAML document markers end the current document/section
                if (trimmed == "---" || trimmed == "...") {
                    break
                }
                val indent = line.length - line.trimStart().length
                // Top-level sibling key (e.g. `proxy-groups:` or `rules:`) ends the `proxies:` section
                if (indent <= baseIndent && !trimmed.startsWith("-")) {
                    break
                }
                out.append(line).append('\n')
            }
        }
        return out.toString().takeIf { inProxies && it.isNotBlank() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadProxiesList(yamlSnippet: String): List<Map<String, Any?>>? {
        val loaded = runCatching {
            createSafeYaml().load<Any>(SafeSurrogateReader(yamlSnippet))
        }.getOrNull() ?: return null
        val root = loaded as? Map<String, Any?> ?: return null
        val list = root["proxies"] as? List<*> ?: return null
        return list.mapNotNull { it as? Map<String, Any?> }
    }

    /**
     * Per-item salvage fallback: if one malformed proxy entry breaks bulk YAML parsing,
     * split each `- ...` item inside the `proxies:` block and parse every valid item independently.
     */
    @Suppress("UNCHECKED_CAST")
    private fun parseProxiesSectionItemByItem(section: String): List<Map<String, Any?>> {
        val lines = section.split('\n').drop(1) // drop "proxies:" header
        val itemIndent = lines
            .firstOrNull { it.trimStart().startsWith("-") }
            ?.let { it.length - it.trimStart().length }
            ?: return emptyList()

        val items = mutableListOf<String>()
        val current = StringBuilder()
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = line.length - line.trimStart().length
            if (indent == itemIndent && trimmed.startsWith("-")) {
                if (current.isNotEmpty()) {
                    items.add(current.toString())
                    current.clear()
                }
                current.append(line).append('\n')
            } else if (current.isNotEmpty()) {
                current.append(line).append('\n')
            }
        }
        if (current.isNotEmpty()) {
            items.add(current.toString())
        }

        val result = mutableListOf<Map<String, Any?>>()
        for (item in items) {
            val parsed = runCatching {
                createSafeYaml().load<Any>(SafeSurrogateReader(item))
            }.getOrNull()
            when (parsed) {
                is List<*> -> parsed.forEach { entry ->
                    (entry as? Map<String, Any?>)?.let { result.add(it) }
                }
                is Map<*, *> -> result.add(parsed as Map<String, Any?>)
            }
        }
        return result
    }

    private fun extractTopLevelSection(yamlContent: String, keyPrefix: String): String? {
        val lines = yamlContent.split('\n')
        val out = StringBuilder()
        var inSection = false
        var baseIndent = 0
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (!inSection) {
                val trimmedStart = line.trimStart()
                if (trimmedStart.startsWith(keyPrefix) && !trimmedStart.startsWith("#")) {
                    inSection = true
                    baseIndent = line.length - trimmedStart.length
                    out.append(trimmedStart).append('\n')
                }
            } else {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    out.append(line).append('\n')
                    continue
                }
                if (trimmed == "---" || trimmed == "...") break
                val indent = line.length - line.trimStart().length
                if (indent <= baseIndent && !trimmed.startsWith("-")) break
                out.append(line).append('\n')
            }
        }
        return out.toString().takeIf { inSection && it.isNotBlank() }
    }

    private data class ClashDnsConfig(
        val proxyServerPolicy: Map<String, List<String>> = emptyMap(),
        val nameserverPolicy: Map<String, List<String>> = emptyMap(),
        val proxyServerDefault: List<String> = emptyList(),
    )

    private fun cleanClashDnsCandidate(raw: String): String? {
        val noFrag = raw.trim().substringBefore('#').trim()
        if (noFrag.isEmpty()) return null
        val lower = noFrag.lowercase()
        if (lower == "system" || lower == "fake-ip" ||
            lower.startsWith("dhcp://") || lower.startsWith("rcode://")
        ) {
            return null
        }
        if (lower.startsWith("tcp://") || lower.startsWith("udp://") ||
            lower.startsWith("tls://") || lower.startsWith("https://") ||
            lower.startsWith("quic://") || lower.startsWith("h3://")
        ) {
            val uri = runCatching { URI(noFrag) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.port == 0 || uri.port > 65535) return null
            return noFrag
        }
        val hostOnly = if (noFrag.startsWith("[")) {
            noFrag.substringAfter('[').substringBefore(']')
        } else if (noFrag.count { it == ':' } == 1) {
            noFrag.substringBefore(':')
        } else {
            noFrag
        }
        return if (isIpLiteral(hostOnly)) noFrag else null
    }

    private fun parseClashDnsPolicyMap(policyMap: Map<*, *>?): Map<String, List<String>> {
        if (policyMap == null || policyMap.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, List<String>>()
        policyMap.forEach { (k, v) ->
            val keyStr = k?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            val candidates = when (v) {
                is List<*> -> v.mapNotNull { it?.toString() }
                else -> listOfNotNull(v?.toString())
            }
            val server = nodeDnsResolvers(candidates.mapNotNull(::cleanClashDnsCandidate))
            if (server.isEmpty()) return@forEach
            out[keyStr] = server
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractClashDnsConfig(yamlContent: String): ClashDnsConfig {
        val dnsSection = extractTopLevelSection(yamlContent, "dns:") ?: return ClashDnsConfig()
        val parsed = runCatching {
            createSafeYaml().load<Any?>(SafeSurrogateReader(dnsSection))
        }.getOrNull() as? Map<*, *> ?: return ClashDnsConfig()
        val dnsMap = parsed["dns"] as? Map<*, *> ?: return ClashDnsConfig()

        val proxyPolicy = parseClashDnsPolicyMap(dnsMap["proxy-server-nameserver-policy"] as? Map<*, *>)
        val nameserverPolicy = parseClashDnsPolicyMap(dnsMap["nameserver-policy"] as? Map<*, *>)
        val proxyServerRaw = dnsMap["proxy-server-nameserver"]
        val proxyServerCandidates = when (proxyServerRaw) {
            is List<*> -> proxyServerRaw.mapNotNull { it?.toString() }
            else -> listOfNotNull(proxyServerRaw?.toString())
        }
        val proxyServerDefault = nodeDnsResolvers(proxyServerCandidates.mapNotNull(::cleanClashDnsCandidate))
        return ClashDnsConfig(
            proxyServerPolicy = proxyPolicy,
            nameserverPolicy = nameserverPolicy,
            proxyServerDefault = proxyServerDefault,
        )
    }

    private fun resolveClashProxyServerDns(server: String, dnsConfig: ClashDnsConfig): List<String> {
        if (server.isBlank() || isIpLiteral(server)) return emptyList()
        val byProxyPolicy = matchNameserverPolicy(server, dnsConfig.proxyServerPolicy)
        if (byProxyPolicy.isNotEmpty()) return byProxyPolicy
        val byPolicy = matchNameserverPolicy(server, dnsConfig.nameserverPolicy)
        if (byPolicy.isNotEmpty()) return byPolicy
        return dnsConfig.proxyServerDefault
    }

    private fun matchNameserverPolicy(server: String, policies: Map<String, List<String>>): List<String> {
        if (policies.isEmpty() || server.isBlank() || isIpLiteral(server)) return emptyList()
        val host = server.trim().lowercase().trimEnd('.')
        var bestServer = emptyList<String>()
        var bestScore = -1
        for ((rawKey, dnsServer) in policies) {
            for (rawPat in rawKey.split(',')) {
                val pat = rawPat.trim().trim('\'', '"').lowercase().trimEnd('.')
                if (pat.isEmpty() || pat.startsWith("geosite:") || pat.startsWith("rule-set:")) continue
                val score = when {
                    pat.startsWith("+.") -> {
                        val suffix = pat.removePrefix("+.")
                        if (host == suffix || host.endsWith(".$suffix")) suffix.length else -1
                    }
                    pat.startsWith("*.") -> {
                        val suffix = pat.removePrefix("*.")
                        if (host.endsWith(".$suffix")) suffix.length else -1
                    }
                    pat.startsWith(".") -> {
                        val suffix = pat.removePrefix(".")
                        if (host.endsWith(".$suffix")) suffix.length else -1
                    }
                    else -> if (host == pat) pat.length + 1000 else -1
                }
                if (score > bestScore) {
                    bestScore = score
                    bestServer = dnsServer
                }
            }
        }
        return bestServer
    }

    private fun parseClashYaml(yamlContent: String): List<ParsedProxy> {
        val globalFingerprint = globalFingerprintRegex.find(yamlContent)?.groupValues?.getOrNull(1).orEmpty()
        val clashDns = extractClashDnsConfig(yamlContent)
        val section = extractProxiesSection(yamlContent)
        val hasYamlAlias = section != null && Regex("(?<![a-zA-Z0-9_])\\*[a-zA-Z0-9_-]+").containsMatchIn(section)

        // 1. Fast path: parse ONLY the `proxies:` section (40x faster & immune to malformed rules/dns)
        var proxyMaps: List<Map<String, Any?>>? = if (section != null && !hasYamlAlias) {
            loadProxiesList(section)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        // 2. Full-document fallback (handles YAML anchors/aliases defined above `proxies:`)
        if (proxyMaps.isNullOrEmpty()) {
            proxyMaps = loadProxiesList(yamlContent)?.takeIf { it.isNotEmpty() }
        }

        // 3. Per-item salvage fallback (resists isolated malformed proxy entries)
        if (proxyMaps.isNullOrEmpty() && section != null) {
            proxyMaps = parseProxiesSectionItemByItem(section)
        }

        if (proxyMaps.isNullOrEmpty()) return emptyList()
        return proxyMaps.mapNotNull { map ->
            runCatching { parseClashProxyMap(map, globalFingerprint, clashDns) }.getOrNull()
        }
    }

    private fun asBool(value: Any?, default: Boolean = false): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }
        else -> default
    }

    private fun asInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun parseFirstPortFromPortsSpec(raw: Any?): Int? {
        val s = raw?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val firstToken = s.split(',', '/').firstOrNull()?.trim().orEmpty()
        return firstToken.substringBefore('-').trim().toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun parseMbps(raw: Any?, default: Int): Int {
        val s = raw?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return default
        val digits = s.takeWhile { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it > 0 } ?: default
    }

    private fun clashUotVersion(m: Map<*, *>): Int = when {
        !asBool(m["udp-over-tcp"]) -> 0
        m["udp-over-tcp-version"]?.toString().isNullOrBlank() -> 1
        else -> asInt(m["udp-over-tcp-version"])?.let { if (it == 0) 1 else it } ?: -1
    }

    private fun asStringList(value: Any?): List<String> = when (value) {
        is List<*> -> value.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
        is String -> value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }

    private fun normalizeSsCipher(raw: String): String = SubscriptionCompat.cipher(raw)

    private fun normalizeVlessFlow(raw: String): String {
        val clean = raw.trim()
        return if (clean.contains("xtls-rprx-vision", ignoreCase = true)) {
            "xtls-rprx-vision"
        } else {
            clean
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        val h = host.trim('[', ']')
        if (h.contains(':')) return h.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun anyToJsonElement(v: Any?): kotlinx.serialization.json.JsonElement? = when (v) {
        null -> null
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(
            buildMap {
                v.forEach { (k, mv) ->
                    val ks = k?.toString()?.takeIf { it.isNotEmpty() } ?: return@forEach
                    anyToJsonElement(mv)?.let { put(ks, it) }
                }
            },
        )
        is List<*> -> JsonArray(v.mapNotNull { anyToJsonElement(it) })
        else -> JsonPrimitive(v.toString())
    }

    @Suppress("UNCHECKED_CAST")
    private fun transportExtra(transport: JsonObject?): String {
        if (transport == null) return ""
        val siblings = transport.filterKeys { it == "downloadSettings" || it == "xmux" }
        val extra = when (val raw = transport["extra"]) {
            is JsonPrimitive -> raw.contentOrNull.orEmpty()
            null -> ""
            else -> raw.toString()
        }
        if (siblings.isEmpty()) return extra
        if (extra.isBlank()) return JsonObject(siblings).toString()
        val explicit = runCatching { Json.parseToJsonElement(extra).jsonObject }.getOrNull() ?: return extra
        return JsonObject(siblings + explicit).toString()
    }

    private data class OrderedKeyRule(
        val canonical: String,
        val keys: List<String>,
        val transform: ((Any?) -> Any?)? = null,
        val failClosedBool: Boolean = false,
    )

    private fun normalizeOrderedMapKeys(
        raw: Any?,
        rules: List<OrderedKeyRule>,
    ): Any? {
        val m = raw as? Map<*, *> ?: return raw
        val strMap = linkedMapOf<String, Any?>()
        m.forEach { (k, v) ->
            val ks = k?.toString()?.takeIf { it.isNotEmpty() } ?: return@forEach
            if (v != null) strMap[ks] = v
        }
        val handled = hashSetOf<String>()
        val out = linkedMapOf<String, Any?>()
        for (rule in rules) {
            handled.addAll(rule.keys)
            if (rule.failClosedBool) {
                var found = false
                var hasTrue = false
                var hasFalse = false
                for (k in rule.keys) {
                    val v = strMap[k] ?: continue
                    found = true
                    if (asBool(v, false)) hasTrue = true else hasFalse = true
                }
                if (found) {
                    // Fail closed on conflicting TLS verification aliases (matches Go parser).
                    out[rule.canonical] = hasTrue && !hasFalse
                }
                continue
            }
            for (k in rule.keys) {
                val v = strMap[k] ?: continue
                out[rule.canonical] = rule.transform?.invoke(v) ?: v
                break
            }
        }
        strMap.forEach { (k, v) ->
            if (k !in handled) out[k] = v
        }
        return out
    }

    private fun normalizeClashXhttpXmux(raw: Any?): Any? = normalizeOrderedMapKeys(
        raw,
        listOf(
            OrderedKeyRule("maxConcurrency", listOf("maxConcurrency", "max-concurrency")),
            OrderedKeyRule("maxConnections", listOf("maxConnections", "max-connections")),
            OrderedKeyRule("cMaxReuseTimes", listOf("cMaxReuseTimes", "c-max-reuse-times")),
            OrderedKeyRule("hMaxRequestTimes", listOf("hMaxRequestTimes", "h-max-request-times")),
            OrderedKeyRule("hMaxReusableSecs", listOf("hMaxReusableSecs", "h-max-reusable-secs")),
            OrderedKeyRule("hKeepAlivePeriod", listOf("hKeepAlivePeriod", "h-keep-alive-period")),
        ),
    )

    private fun normalizeClashXhttpTls(raw: Any?): Any? = normalizeOrderedMapKeys(
        raw,
        listOf(
            OrderedKeyRule("serverName", listOf("serverName", "server-name", "servername", "sni")),
            OrderedKeyRule("allowInsecure", listOf("allowInsecure", "allow-insecure", "skip-cert-verify"), failClosedBool = true),
            OrderedKeyRule("fingerprint", listOf("fingerprint", "client-fingerprint")),
            OrderedKeyRule("publicKey", listOf("publicKey", "public-key")),
            OrderedKeyRule("shortId", listOf("shortId", "short-id")),
        ),
    )

    private fun normalizeClashXhttpInner(raw: Any?): Any? = normalizeOrderedMapKeys(
        raw,
        listOf(
            OrderedKeyRule("xPaddingBytes", listOf("xPaddingBytes", "x-padding-bytes")),
            OrderedKeyRule("noGRPCHeader", listOf("noGRPCHeader", "no-grpc-header")),
            OrderedKeyRule("scMaxEachPostBytes", listOf("scMaxEachPostBytes", "sc-max-each-post-bytes")),
            OrderedKeyRule("scMinPostsIntervalMs", listOf("scMinPostsIntervalMs", "sc-min-posts-interval-ms")),
            OrderedKeyRule("xPaddingObfsMode", listOf("xPaddingObfsMode", "x-padding-obfs-mode")),
            OrderedKeyRule("xPaddingPlacement", listOf("xPaddingPlacement", "x-padding-placement")),
            OrderedKeyRule("xPaddingKey", listOf("xPaddingKey", "x-padding-key")),
            OrderedKeyRule("xPaddingHeader", listOf("xPaddingHeader", "x-padding-header")),
            OrderedKeyRule("uplinkHTTPMethod", listOf("uplinkHTTPMethod", "uplink-http-method")),
            OrderedKeyRule("xmux", listOf("xmux"), transform = ::normalizeClashXhttpXmux),
        ),
    )

    @Suppress("UNCHECKED_CAST")
    private fun normalizeClashXhttpDownload(raw: Any?): Any? {
        val normalized = normalizeOrderedMapKeys(
            raw,
            listOf(
                OrderedKeyRule("address", listOf("address", "server")),
                OrderedKeyRule("tlsSettings", listOf("tlsSettings", "tls-settings"), transform = ::normalizeClashXhttpTls),
                OrderedKeyRule("realitySettings", listOf("realitySettings", "reality-settings", "reality-opts"), transform = ::normalizeClashXhttpTls),
                OrderedKeyRule("xhttpSettings", listOf("xhttpSettings", "xhttp-settings", "xhttp-opts"), transform = ::normalizeClashXhttpInner),
                OrderedKeyRule("splithttpSettings", listOf("splithttpSettings", "splithttp-settings", "splithttp-opts"), transform = ::normalizeClashXhttpInner),
            ),
        ) as? MutableMap<String, Any?> ?: return raw

        val secRaw = normalized["security"]?.toString()?.trim().orEmpty()
        if (secRaw.isEmpty()) {
            if (normalized.containsKey("realitySettings")) {
                normalized["security"] = "reality"
            } else if (asBool(normalized["tls"], false)) {
                normalized["security"] = "tls"
            }
        }
        val sec = normalized["security"]?.toString()?.trim()?.lowercase().orEmpty()
        if (sec == "tls" || sec == "reality") {
            val targetKey = if (sec == "reality") "realitySettings" else "tlsSettings"
            val existing = normalized[targetKey] as? Map<*, *>
            val target = linkedMapOf<String, Any?>()
            existing?.forEach { (k, v) ->
                val ks = k?.toString()?.takeIf { it.isNotEmpty() } ?: return@forEach
                if (v != null) target[ks] = v
            }
            fun copyIfMissing(dstKey: String, vararg srcKeys: String) {
                if (target.containsKey(dstKey)) return
                for (sk in srcKeys) {
                    val v = normalized[sk]
                    if (v != null) {
                        target[dstKey] = v
                        return
                    }
                }
            }
            copyIfMissing("serverName", "serverName", "server-name", "servername", "sni")
            // Merge TLS verification flags across both nested tls/reality settings and outer flat fields fail-closed:
            // any explicit false at either layer enforces strict verification.
            var found = false
            var hasTrue = false
            var hasFalse = false
            target["allowInsecure"]?.let { v ->
                found = true
                if (asBool(v, false)) hasTrue = true else hasFalse = true
            }
            for (sk in listOf("allowInsecure", "allow-insecure", "skip-cert-verify")) {
                val v = normalized[sk] ?: continue
                found = true
                if (asBool(v, false)) hasTrue = true else hasFalse = true
            }
            if (found) {
                target["allowInsecure"] = hasTrue && !hasFalse
            }
            copyIfMissing("fingerprint", "fingerprint", "client-fingerprint")
            copyIfMissing("alpn", "alpn")
            if (target.isNotEmpty()) {
                normalized[targetKey] = target
            }
        }
        return normalized
    }

    private fun jsonElementToAny(el: kotlinx.serialization.json.JsonElement): Any? = when (el) {
        is kotlinx.serialization.json.JsonNull -> null
        is JsonPrimitive -> when {
            el.isString -> el.content
            el.content == "true" -> true
            el.content == "false" -> false
            el.content.toLongOrNull() != null -> el.content.toLong()
            el.content.toDoubleOrNull() != null -> el.content.toDouble()
            else -> el.content
        }
        is JsonObject -> el.mapValues { (_, v) -> jsonElementToAny(v) }
        is JsonArray -> el.map { jsonElementToAny(it) }
    }

    private fun extractClashXhttpExtra(xhttpOpts: Map<String, Any?>?): String {
        if (xhttpOpts == null) return ""
        val synthesized = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
        fun strOpt(key: String): String? = xhttpOpts[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val rawDl = xhttpOpts["downloadSettings"] ?: xhttpOpts["download-settings"]
        anyToJsonElement(normalizeClashXhttpDownload(rawDl))?.let {
            synthesized["downloadSettings"] = it
        }
        anyToJsonElement(normalizeClashXhttpXmux(xhttpOpts["xmux"]))?.let { synthesized["xmux"] = it }
        strOpt("x-padding-bytes")?.let { synthesized["xPaddingBytes"] = JsonPrimitive(it) }
        if (xhttpOpts.containsKey("no-grpc-header") && asBool(xhttpOpts["no-grpc-header"], false)) {
            synthesized["noGRPCHeader"] = JsonPrimitive(true)
        }
        strOpt("sc-max-each-post-bytes")?.let { synthesized["scMaxEachPostBytes"] = JsonPrimitive(it) }
        strOpt("sc-min-posts-interval-ms")?.let { synthesized["scMinPostsIntervalMs"] = JsonPrimitive(it) }
        if (xhttpOpts.containsKey("x-padding-obfs-mode") && asBool(xhttpOpts["x-padding-obfs-mode"], false)) {
            synthesized["xPaddingObfsMode"] = JsonPrimitive(true)
        }
        strOpt("x-padding-placement")?.let { synthesized["xPaddingPlacement"] = JsonPrimitive(it) }
        strOpt("x-padding-key")?.let { synthesized["xPaddingKey"] = JsonPrimitive(it) }
        strOpt("x-padding-header")?.let { synthesized["xPaddingHeader"] = JsonPrimitive(it) }
        strOpt("uplink-http-method")?.let { synthesized["uplinkHTTPMethod"] = JsonPrimitive(it) }
        val siblingHeaders = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
        val xhHeaders = xhttpOpts["headers"] as? Map<String, Any?>
        if (!xhHeaders.isNullOrEmpty()) {
            xhHeaders.forEach { (k, v) ->
                if (!k.equals("host", ignoreCase = true)) {
                    v?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        siblingHeaders[k] = JsonPrimitive(it)
                    }
                }
            }
            if (siblingHeaders.isNotEmpty()) {
                synthesized["headers"] = JsonObject(siblingHeaders)
            }
        }

        val rawExtra = xhttpOpts["extra"]
        if (rawExtra != null) {
            var explicitObj: JsonObject? = null
            var rawFallback: String? = null
            if (rawExtra is String) {
                val trimmed = rawExtra.trim()
                if (trimmed.isNotEmpty()) {
                    val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
                    if (parsed is JsonObject) {
                        explicitObj = parsed
                    } else {
                        rawFallback = trimmed
                    }
                }
            } else {
                val converted = anyToJsonElement(rawExtra)
                if (converted is JsonObject) {
                    explicitObj = converted
                } else if (converted != null) {
                    rawFallback = converted.toString()
                }
            }
            if (explicitObj != null) {
                explicitObj.forEach { (k, v) ->
                    if (k.equals("headers", ignoreCase = true) && v is JsonObject) {
                        val mergedHeaders = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
                        mergedHeaders.putAll(siblingHeaders)
                        mergedHeaders.putAll(v)
                        if (mergedHeaders.isNotEmpty()) {
                            synthesized["headers"] = JsonObject(mergedHeaders)
                        }
                    } else if (k == "downloadSettings") {
                        anyToJsonElement(normalizeClashXhttpDownload(jsonElementToAny(v)))?.let {
                            synthesized["downloadSettings"] = it
                        }
                    } else if (k == "download-settings") {
                        if (!explicitObj.containsKey("downloadSettings")) {
                            anyToJsonElement(normalizeClashXhttpDownload(jsonElementToAny(v)))?.let {
                                synthesized["downloadSettings"] = it
                            }
                        }
                    } else if (k == "xmux") {
                        anyToJsonElement(normalizeClashXhttpXmux(jsonElementToAny(v)))?.let {
                            synthesized["xmux"] = it
                        }
                    } else {
                        synthesized[k] = v
                    }
                }
            } else if (!rawFallback.isNullOrEmpty() && synthesized.isEmpty()) {
                return rawFallback
            }
        }
        return if (synthesized.isEmpty()) "" else JsonObject(synthesized).toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseClashProxyMap(
        m: Map<String, Any?>,
        globalClientFingerprint: String = "",
        clashDns: ClashDnsConfig = ClashDnsConfig(),
    ): ParsedProxy? {
        val rawType = (m["type"]?.toString())?.trim()?.lowercase() ?: return null
        val type = when (rawType) {
            "shadowsocks" -> "ss"
            "hy2" -> "hysteria2"
            "wg" -> "wireguard"
            "socks", "socks5h" -> "socks5"
            "socks4", "socks4a" -> rawType
            else -> rawType
        }
        val name = (m["name"]?.toString())?.trim()?.ifBlank { null } ?: "Unnamed"
        val server = (m["server"]?.toString())?.trim()?.ifBlank { null } ?: return null
        val port = asInt(m["port"])
            ?: parseFirstPortFromPortsSpec(m["ports"])
            ?: parseFirstPortFromPortsSpec(m["port-range"])
            ?: return null

        val explicitNetwork = (m["network"]?.toString())?.trim()?.lowercase().orEmpty()
        val wsOpts = m["ws-opts"] as? Map<String, Any?>
        val grpcOpts = m["grpc-opts"] as? Map<String, Any?>
        val h2Opts = m["h2-opts"] as? Map<String, Any?>
        val httpOpts = m["http-opts"] as? Map<String, Any?>
        val xhttpOpts = (m["xhttp-opts"] ?: m["splithttp-opts"]) as? Map<String, Any?>
        val realityOpts = m["reality-opts"] as? Map<String, Any?>
        val smuxOpts = m["smux"] as? Map<String, Any?>
        val echOpts = m["ech-opts"] as? Map<String, Any?>
        val wsHeaders = (wsOpts?.get("headers") ?: m["ws-headers"]) as? Map<String, Any?>
        val httpHeaders = httpOpts?.get("headers") as? Map<String, Any?>
        val xhttpHeaders = xhttpOpts?.get("headers") as? Map<String, Any?>

        val extraHeaders = when (explicitNetwork) {
            "ws", "websocket" -> wsHeaders
            "http" -> httpHeaders
            else -> null
        }.orEmpty().filterKeys { !it.equals("host", ignoreCase = true) }.mapValues { (_, value) ->
            if (value is List<*>) value.mapNotNull { it?.toString() } else listOfNotNull(value?.toString())
        }
        val isHttpUpgrade = asBool(wsOpts?.get("v2ray-http-upgrade"), false)
        val network = when {
            isHttpUpgrade -> "httpupgrade"
            explicitNetwork.isEmpty() && xhttpOpts != null -> "xhttp"
            else -> SubscriptionCompat.transport(explicitNetwork)
        }

        fun firstString(v: Any?): String? = when (v) {
            is List<*> -> v.firstOrNull()?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            else -> v?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }
        fun headerHost(headers: Map<String, Any?>?): String? {
            if (headers == null) return null
            val entry = headers.entries.firstOrNull { it.key.equals("host", ignoreCase = true) }
            return firstString(entry?.value)
        }

        val path = firstString(xhttpOpts?.get("path"))
            ?: firstString(wsOpts?.get("path"))
            ?: firstString(m["ws-path"])
            ?: firstString(h2Opts?.get("path"))
            ?: firstString(httpOpts?.get("path"))
            ?: ""
        val wsHost = firstString(xhttpOpts?.get("host"))
            ?: headerHost(xhttpHeaders)
            ?: headerHost(wsHeaders)
            ?: firstString(h2Opts?.get("host"))
            ?: headerHost(httpHeaders)
            ?: firstString(httpOpts?.get("host"))
            ?: ""
        val grpcService = firstString(grpcOpts?.get("grpc-service-name")) ?: ""
        val xhttpMode = firstString(xhttpOpts?.get("mode")) ?: ""
        val xhttpExtra = extractClashXhttpExtra(xhttpOpts)
        val echEnabled = asBool(echOpts?.get("enable"), false) || asBool(echOpts?.get("enabled"), false)
        val echConfig = firstString(echOpts?.get("config")) ?: ""
        val echQueryServerName = firstString(echOpts?.get("query-server-name")) ?: ""
        val muxEnabled = asBool(smuxOpts?.get("enabled"), false)
        val muxProtocol = firstString(smuxOpts?.get("protocol")) ?: "h2mux"
        val muxMaxConns = asInt(smuxOpts?.get("max-connections")) ?: 0
        val muxMinStreams = asInt(smuxOpts?.get("min-streams")) ?: 0
        val muxMaxStreams = asInt(smuxOpts?.get("max-streams")) ?: 0
        val muxPadding = asBool(smuxOpts?.get("padding"), false)
        val tls = asBool(m["tls"], false)
        val explicitSni = firstString(m["servername"]) ?: firstString(m["sni"]) ?: ""
        val resolvedSni = when {
            explicitSni.isNotBlank() -> explicitSni
            (tls || realityOpts != null) && wsHost.isNotBlank() && !isIpLiteral(wsHost) -> wsHost
            else -> ""
        }
        val insecure = asBool(m["skip-cert-verify"], false)
        val rawFp = firstString(m["client-fingerprint"]) ?: ""
        val resolvedFp = when {
            rawFp.isNotBlank() -> rawFp
            globalClientFingerprint.isNotBlank() && (tls || realityOpts != null || type == "trojan") -> globalClientFingerprint
            realityOpts != null -> "chrome"
            else -> ""
        }
        val alpn = asStringList(m["alpn"])

        val config = when (type) {
            "vless" -> ProxyConfig(
                protocol = ProxyProtocol.VLESS,
                vlessEncryption = m["encryption"]?.toString().orEmpty(),
                server = server,
                serverPort = port,
                uuid = m["uuid"]?.toString()?.trim() ?: return null,
                flow = normalizeVlessFlow(m["flow"]?.toString().orEmpty()),
                packetEncoding = firstString(m["packet-encoding"]) ?: "xudp",
                transport = network,
                transportPath = path,
                transportHost = wsHost,
                transportHeaders = extraHeaders,
                httpMethod = firstString(httpOpts?.get("method")).orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = wsOpts?.get("max-early-data")?.toString()?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = wsOpts?.get("early-data-header-name")?.toString().orEmpty(),
                tlsEnabled = tls || realityOpts != null,
                sni = resolvedSni,
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
                realityEnabled = realityOpts != null,
                realityPublicKey = realityOpts?.get("public-key")?.toString()?.trim() ?: "",
                realityShortId = realityOpts?.get("short-id")?.toString()?.trim() ?: "",
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "vmess" -> ProxyConfig(
                protocol = ProxyProtocol.VMESS,
                server = server,
                serverPort = port,
                uuid = m["uuid"]?.toString()?.trim() ?: return null,
                alterId = asInt(m["alterId"]) ?: 0,
                security = m["cipher"]?.toString()?.trim()?.ifBlank { "auto" } ?: "auto",
                transport = network,
                transportPath = path,
                transportHost = wsHost,
                transportHeaders = extraHeaders,
                httpMethod = firstString(httpOpts?.get("method")).orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = wsOpts?.get("max-early-data")?.toString()?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = wsOpts?.get("early-data-header-name")?.toString().orEmpty(),
                tlsEnabled = tls || realityOpts != null,
                sni = resolvedSni,
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
                realityEnabled = realityOpts != null,
                realityPublicKey = realityOpts?.get("public-key")?.toString()?.trim() ?: "",
                realityShortId = realityOpts?.get("short-id")?.toString()?.trim() ?: "",
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "ss" -> {
                val resolvedPlugin = SubscriptionCompat.plugin(m["plugin"]?.toString().orEmpty())
                // Clash uses legacy UoT by default, native sing-box JSON uses v2.
                val uotVersion = clashUotVersion(m)
                ProxyConfig(
                    protocol = ProxyProtocol.SHADOWSOCKS,
                    server = server,
                    serverPort = port,
                    method = normalizeSsCipher(m["cipher"]?.toString() ?: "aes-256-gcm"),
                    password = m["password"]?.toString() ?: "",
                    plugin = resolvedPlugin,
                    pluginOpts = SubscriptionCompat.clashOptions(
                        resolvedPlugin, m["plugin-opts"], m["client-fingerprint"]?.toString().orEmpty(),
                    ),
                    ssUotVersion = uotVersion,
                    muxEnabled = muxEnabled,
                    muxProtocol = muxProtocol,
                    muxMaxConnections = muxMaxConns,
                    muxMinStreams = muxMinStreams,
                    muxMaxStreams = muxMaxStreams,
                    muxPadding = muxPadding,
                )
            }
            "trojan" -> ProxyConfig(
                protocol = ProxyProtocol.TROJAN,
                server = server,
                serverPort = port,
                password = m["password"]?.toString() ?: return null,
                transport = network,
                transportPath = path,
                transportHost = wsHost,
                transportHeaders = extraHeaders,
                httpMethod = firstString(httpOpts?.get("method")).orEmpty(),
                grpcServiceName = grpcService,
                xhttpMode = xhttpMode,
                xhttpExtra = xhttpExtra,
                wsEarlyData = wsOpts?.get("max-early-data")?.toString()?.toIntOrNull() ?: 0,
                wsEarlyDataHeader = wsOpts?.get("early-data-header-name")?.toString().orEmpty(),
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
                realityEnabled = realityOpts != null,
                realityPublicKey = realityOpts?.get("public-key")?.toString()?.trim() ?: "",
                realityShortId = realityOpts?.get("short-id")?.toString()?.trim() ?: "",
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
                muxEnabled = muxEnabled,
                muxProtocol = muxProtocol,
                muxMaxConnections = muxMaxConns,
                muxMinStreams = muxMinStreams,
                muxMaxStreams = muxMaxStreams,
                muxPadding = muxPadding,
            )
            "hysteria2" -> ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA2,
                server = server,
                serverPort = port,
                password = m["password"]?.toString() ?: return null,
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                obfsType = SubscriptionCompat.hysteria2Obfs(m["obfs"]?.toString() ?: ""),
                obfsPassword = m["obfs-password"]?.toString() ?: "",
                upMbps = parseMbps(m["up"], 0),
                downMbps = parseMbps(m["down"], 0),
                serverPorts = firstString(m["ports"])?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
                hopInterval = firstString(m["hop-interval"]) ?: "",
            )
            "hysteria" -> ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA,
                server = server,
                serverPort = port,
                password = m["auth-str"]?.toString() ?: m["auth_str"]?.toString() ?: m["auth"]?.toString() ?: "",
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                obfsPassword = m["obfs"]?.toString()?.trim() ?: "",
                upMbps = parseMbps(m["up"] ?: m["up-speed"], 50).coerceAtLeast(1),
                downMbps = parseMbps(m["down"] ?: m["down-speed"], 100).coerceAtLeast(1),
                serverPorts = firstString(m["ports"])?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
                hopInterval = firstString(m["hop-interval"]) ?: "",
            )
            "anytls" -> ProxyConfig(
                protocol = ProxyProtocol.ANYTLS,
                server = server,
                serverPort = port,
                password = m["password"]?.toString() ?: "",
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
                idleSessionCheckInterval = firstString(m["idle-session-check-interval"]) ?: "",
                idleSessionTimeout = firstString(m["idle-session-timeout"]) ?: "",
                minIdleSession = asInt(m["min-idle-session"]) ?: 0,
            )
            "shadowtls", "shadow-tls" -> ProxyConfig(
                protocol = ProxyProtocol.SHADOWTLS,
                server = server,
                serverPort = port,
                protocolVersion = asInt(m["version"])?.takeIf { it in 1..3 } ?: 3,
                password = m["password"]?.toString() ?: "",
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
            )
            "ssh" -> ProxyConfig(
                protocol = ProxyProtocol.SSH,
                server = server,
                serverPort = port,
                username = firstString(m["username"]) ?: firstString(m["user"]) ?: "root",
                password = m["password"]?.toString() ?: "",
                sshPrivateKey = m["private-key"]?.toString() ?: m["private_key"]?.toString() ?: "",
                sshPrivateKeyPassphrase = m["private-key-passphrase"]?.toString() ?: m["private_key_passphrase"]?.toString() ?: "",
                sshHostKey = asStringList(m["host-key"]),
                sshClientVersion = firstString(m["client-version"]) ?: "",
            )
            "snell" -> {
                @Suppress("UNCHECKED_CAST")
                val obfsOpts = m["obfs-opts"] as? Map<String, Any?>
                ProxyConfig(
                    protocol = ProxyProtocol.SNELL,
                    server = server,
                    serverPort = port,
                    protocolVersion = if (asInt(m["version"]) == 6) 6 else 4,
                    password = m["psk"]?.toString() ?: "",
                    snellUserKey = firstString(m["userkey"]) ?: "",
                    snellReuse = asBool(m["reuse"], false),
                    obfsType = firstString(obfsOpts?.get("mode")) ?: "",
                    transportHost = firstString(obfsOpts?.get("host")) ?: "",
                    snellMode = firstString(m["mode"]) ?: "",
                )
            }
            "tuic" -> {
                val explicitIp = firstString(m["ip"])
                val connectHost = explicitIp ?: server
                val tuicSni = explicitSni.ifBlank {
                    if (!isIpLiteral(server)) server else ""
                }
                ProxyConfig(
                    protocol = ProxyProtocol.TUIC,
                    server = connectHost,
                    serverPort = port,
                    uuid = m["uuid"]?.toString()?.trim() ?: return null,
                    password = m["password"]?.toString() ?: "",
                    tlsEnabled = true,
                    sni = tuicSni,
                    alpn = alpn,
                    allowInsecure = insecure,
                    congestionControl = firstString(m["congestion-controller"]) ?: firstString(m["congestion-control"]) ?: "bbr",
                    udpRelayMode = firstString(m["udp-relay-mode"]) ?: "native",
                    zeroRttHandshake = asBool(m["reduce-rtt"], false),
                )
            }
            "wireguard" -> {
                val ip = firstString(m["ip"])
                val ipv6 = firstString(m["ipv6"])
                val addrs = buildList {
                    if (!ip.isNullOrBlank()) add(if (ip.contains("/")) ip else "$ip/32")
                    if (!ipv6.isNullOrBlank()) add(if (ipv6.contains("/")) ipv6 else "$ipv6/128")
                }.ifEmpty { listOf("10.0.0.2/32") }
                val reserved = (m["reserved"] as? List<*>)?.mapNotNull { asInt(it) } ?: emptyList()
                val (wgAmnezia, awgOk) = parseClashAmnezia(m["amnezia-wg-option"])
                if (!awgOk) return null
                ProxyConfig(
                    protocol = ProxyProtocol.WIREGUARD,
                    server = server,
                    serverPort = port,
                    wgAmnezia = wgAmnezia,
                    wgPrivateKey = m["private-key"]?.toString()?.trim() ?: return null,
                    wgPeerPublicKey = m["public-key"]?.toString()?.trim() ?: return null,
                    wgPreSharedKey = m["pre-shared-key"]?.toString()?.trim() ?: "",
                    wgLocalAddresses = addrs,
                    wgReserved = reserved,
                    wgMtu = asInt(m["mtu"]) ?: 1280,
                )
            }
            "naive" -> {
                val version = if (asBool(m["udp"], false)) clashUotVersion(m) else 0
                ProxyConfig(
                    protocol = ProxyProtocol.NAIVE,
                    server = server,
                    serverPort = port,
                    username = m["username"]?.toString() ?: "",
                    password = m["password"]?.toString() ?: "",
                    naiveQuic = asBool(m["quic"], false),
                    naiveUot = version in 1..2,
                    naiveUotVersion = version.takeIf { it in 1..2 } ?: 0,
                    naiveInsecureConcurrency = asInt(m["insecure-concurrency"])?.coerceAtLeast(0) ?: 0,
                    tlsEnabled = true,
                    sni = resolvedSni.ifBlank { server },
                    alpn = alpn,
                    allowInsecure = insecure,
                    utlsFingerprint = resolvedFp,
                    echEnabled = echEnabled,
                    echConfig = echConfig,
                    echQueryServerName = echQueryServerName,
                )
            }
            "ssr", "shadowsocksr" -> ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKSR,
                server = server,
                serverPort = port,
                method = (m["cipher"] ?: m["method"])?.toString()?.trim()?.ifBlank { "aes-256-cfb" } ?: "aes-256-cfb",
                password = m["password"]?.toString() ?: "",
                ssrProtocol = m["protocol"]?.toString()?.trim()?.ifBlank { "origin" } ?: "origin",
                ssrProtocolParam = m["protocol-param"]?.toString()?.trim().orEmpty(),
                ssrObfs = m["obfs"]?.toString()?.trim()?.ifBlank { "plain" } ?: "plain",
                ssrObfsParam = m["obfs-param"]?.toString()?.trim().orEmpty(),
            )
            "juicity" -> ProxyConfig(
                protocol = ProxyProtocol.JUICITY,
                server = server,
                serverPort = port,
                uuid = m["uuid"]?.toString()?.trim().orEmpty(),
                password = m["password"]?.toString() ?: "",
                congestionControl = m["congestion-control"]?.toString()?.trim()?.ifBlank { "bbr" } ?: "bbr",
                juicityPinnedCertSha256 = m["pinned-certchain-sha256"]?.toString()?.trim().orEmpty(),
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
            )
            "mieru" -> ProxyConfig(
                protocol = ProxyProtocol.MIERU,
                server = server,
                serverPort = port,
                mieruPortRange = m["port-range"]?.toString()?.trim().orEmpty(),
                mieruTransport = m["transport"]?.toString()?.trim()?.uppercase()?.ifBlank { "TCP" } ?: "TCP",
                username = m["username"]?.toString() ?: "",
                password = m["password"]?.toString() ?: "",
                mieruMultiplexing = m["multiplexing"]?.toString()?.trim().orEmpty(),
                mieruHandshakeMode = m["handshake-mode"]?.toString()?.trim().orEmpty(),
                mieruTrafficPattern = m["traffic-pattern"]?.toString()?.trim().orEmpty(),
                mieruMtu = asInt(m["mtu"]) ?: 0,
            )
            "trusttunnel" -> ProxyConfig(
                protocol = ProxyProtocol.TRUSTTUNNEL,
                server = server,
                serverPort = port,
                username = m["username"]?.toString() ?: "",
                password = m["password"]?.toString() ?: "",
                trustTunnelQuic = asBool(m["quic"], false),
                trustTunnelHealthCheck = asBool(m["health-check"], false),
                congestionControl = (m["congestion-controller"] ?: m["quic-congestion-controller"] ?: m["congestion-control"])?.toString()?.trim()?.ifBlank { "bbr" } ?: "bbr",
                tlsEnabled = true,
                sni = resolvedSni.ifBlank { server },
                alpn = alpn,
                allowInsecure = insecure,
                utlsFingerprint = resolvedFp,
                echEnabled = echEnabled,
                echConfig = echConfig,
                echQueryServerName = echQueryServerName,
            )
            "masque" -> {
                val ip = m["ip"]?.toString()?.trim()
                val ipv6 = m["ipv6"]?.toString()?.trim()
                val addrs = buildList {
                    if (!ip.isNullOrBlank()) add(if (ip.contains("/")) ip else "$ip/32")
                    if (!ipv6.isNullOrBlank()) add(if (ipv6.contains("/")) ipv6 else "$ipv6/128")
                    addAll(asStringList(m["local-address"]))
                    addAll(asStringList(m["local_address"]))
                }.ifEmpty { listOf("172.16.0.2/32") }
                ProxyConfig(
                    protocol = ProxyProtocol.MASQUE,
                    server = server,
                    serverPort = port,
                    masquePrivateKey = (m["private-key"] ?: m["private_key"])?.toString()?.trim().orEmpty(),
                    masquePublicKey = (m["public-key"] ?: m["public_key"])?.toString()?.trim().orEmpty(),
                    masqueLocalAddresses = addrs,
                    masqueUri = m["uri"]?.toString()?.trim()?.ifBlank { "https://cloudflareaccess.com" } ?: "https://cloudflareaccess.com",
                    masqueMtu = asInt(m["mtu"]) ?: 1280,
                    masqueNetwork = ShareLinkParser.normalizeMasqueNetwork(
                        (m["network"] ?: m["transport"])?.toString(),
                    ),
                    congestionControl = (m["congestion-controller"] ?: m["congestion-control"])?.toString()?.trim()?.ifBlank { null } ?: "bbr",
                    tlsEnabled = true,
                    sni = resolvedSni,
                    allowInsecure = insecure,
                )
            }
            "socks5", "socks4", "socks4a", "socks" -> ProxyConfig(
                protocol = ProxyProtocol.SOCKS5,
                socksVersion = when (type) {
                    "socks4" -> "4"
                    "socks4a" -> "4a"
                    else -> firstString(m["version"]) ?: "5"
                },
                server = server,
                serverPort = port,
                username = m["username"]?.toString() ?: "",
                password = m["password"]?.toString() ?: "",
            )
            "http" -> ProxyConfig(
                protocol = ProxyProtocol.HTTP,
                server = server,
                serverPort = port,
                username = m["username"]?.toString() ?: "",
                password = m["password"]?.toString() ?: "",
                tlsEnabled = tls,
                sni = resolvedSni,
                allowInsecure = insecure,
            )
            else -> return null
        }
        val matchedServerDns = resolveClashProxyServerDns(config.server, clashDns)
        return ParsedProxy(
            name = name,
            config = config.copy(
                tcpOnly = !asBool(m["udp"], default = true),
                serverDns = matchedServerDns.firstOrNull() ?: config.serverDns,
                serverDnsFallbacks = if (matchedServerDns.isEmpty()) config.serverDnsFallbacks else matchedServerDns.drop(1),
            ),
        )
    }
}
