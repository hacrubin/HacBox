package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Base64

data class ParsedProxy(
    val name: String,
    val config: ProxyConfig,
)

object ShareLinkParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseLine(rawLine: String): ParsedProxy? {
        val line = rawLine.trim()
        if (line.isBlank() || line.startsWith("#")) return null
        val lower = line.lowercase()
        return runCatching {
            when {
                lower.startsWith("vless://") -> parseVless(line)
                lower.startsWith("vmess://") -> parseVmess(line)
                lower.startsWith("ss://") -> parseShadowsocks(line)
                lower.startsWith("trojan://") -> parseTrojan(line)
                lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> parseHysteria2(line)
                lower.startsWith("hysteria://") || lower.startsWith("hy://") -> parseHysteria(line)
                lower.startsWith("tuic://") -> parseTuic(line)
                lower.startsWith("anytls://") -> parseAnyTls(line)
                lower.startsWith("shadowtls://") -> parseShadowTls(line)
                lower.startsWith("ssh://") -> parseSsh(line)
                lower.startsWith("snell://") -> parseSnell(line)
                lower.startsWith("wireguard://") || lower.startsWith("wg://") -> parseWireGuard(line)
                lower.startsWith("naive+https://") || lower.startsWith("naive+quic://") || lower.startsWith("naive://") -> parseNaive(line)
                lower.startsWith("socks://") || lower.startsWith("socks5://") || lower.startsWith("socks5h://") || lower.startsWith("socks4a://") || lower.startsWith("socks4://") -> parseSocks(line)
                lower.startsWith("http://") || lower.startsWith("https://") -> parseHttp(line)
                else -> null
            }
        }.getOrNull()
    }

    private fun parseVless(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val uuid = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }

        val security = query["security"]?.lowercase() ?: "none"
        val tlsEnabled = security == "tls" || security == "reality"
        val realityEnabled = security == "reality"
        val type = (query["type"] ?: query["net"] ?: query["network"])?.lowercase() ?: "tcp"
        val rawFlow = query["flow"] ?: ""
        val normalizedFlow = if (rawFlow.contains("xtls-rprx-vision", ignoreCase = true)) "xtls-rprx-vision" else rawFlow

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.VLESS,
                server = host,
                serverPort = port,
                uuid = uuid,
                flow = normalizedFlow,
                packetEncoding = query["packetEncoding"] ?: "xudp",
                transport = normalizeTransport(type),
                transportPath = query["path"] ?: "",
                transportHost = query["host"] ?: "",
                grpcServiceName = query["serviceName"] ?: "",
                xhttpMode = query["mode"] ?: "",
                xhttpExtra = query["extra"] ?: "",
                tlsEnabled = tlsEnabled,
                sni = query["sni"] ?: query["peer"] ?: "",
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["allowInsecure"], query["insecure"], query["allow_insecure"], query["skip-cert-verify"]),
                utlsFingerprint = query["fp"] ?: if (realityEnabled) "chrome" else "",
                realityEnabled = realityEnabled,
                realityPublicKey = query["pbk"] ?: "",
                realityShortId = query["sid"] ?: "",
                echEnabled = !query["ech"].isNullOrBlank(),
                echConfig = query["ech"] ?: "",
            ),
        )
    }

    private fun parseVmess(link: String): ParsedProxy? {
        val bodyWithFrag = link.substringAfter("://").trim()
        val fragIdx = bodyWithFrag.indexOf('#')
        val body = if (fragIdx >= 0) bodyWithFrag.substring(0, fragIdx).trim() else bodyWithFrag
        val fallbackName = if (fragIdx >= 0) percentDecode(bodyWithFrag.substring(fragIdx + 1)) else ""
        val decoded = decodeBase64Flexible(body)
        if (decoded != null && decoded.trimStart().startsWith("{")) {
            val obj = json.parseToJsonElement(decoded) as? JsonObject ?: return null
            val server = obj.str("add") ?: return null
            val port = obj.str("port")?.toIntOrNull() ?: 443
            val uuid = obj.str("id") ?: return null
            val alterId = obj.str("aid")?.toIntOrNull() ?: 0
            val scy = obj.str("scy").orEmpty().ifBlank { "auto" }
            val net = obj.str("net").orEmpty().ifBlank { "tcp" }
            val host = obj.str("host").orEmpty()
            val path = obj.str("path").orEmpty()
            val tlsRaw = obj.str("tls").orEmpty().trim().lowercase()
            val reality = tlsRaw == "reality"
            val tls = reality || tlsRaw == "tls" || tlsRaw == "1" || tlsRaw == "true"
            val sni = obj.str("sni").orEmpty().ifBlank { host }
            val fp = obj.str("fp").orEmpty()
            val alpn = splitCsv(obj.str("alpn"))
            val name = obj.str("ps").orEmpty().ifBlank { fallbackName }.ifBlank { "$server:$port" }

            return ParsedProxy(
                name = name,
                config = ProxyConfig(
                    protocol = ProxyProtocol.VMESS,
                    server = server,
                    serverPort = port,
                    uuid = uuid,
                    alterId = alterId,
                    security = scy,
                    transport = normalizeTransport(net),
                    transportPath = path,
                    transportHost = host,
                    grpcServiceName = if (net.equals("grpc", true)) path.ifBlank { obj.str("serviceName").orEmpty() } else "",
                    xhttpMode = obj.str("mode").orEmpty(),
                    xhttpExtra = obj.strOrJson("extra").orEmpty(),
                    tlsEnabled = tls,
                    sni = sni,
                    alpn = alpn,
                    utlsFingerprint = fp,
                    realityEnabled = reality,
                    realityPublicKey = if (reality) obj.str("pbk").orEmpty() else "",
                    realityShortId = if (reality) obj.str("sid").orEmpty() else "",
                    allowInsecure = resolveAllowInsecure(obj.str("skip-cert-verify"), obj.str("allowInsecure"), obj.str("insecure"), obj.str("allow_insecure")),
                    echEnabled = !obj.str("ech").isNullOrBlank(),
                    echConfig = obj.str("ech").orEmpty(),
                ),
            )
        }
        // Fallback standard URI form: vmess://uuid@host:port?params#name
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }
        val isReality = query["security"]?.equals("reality", true) == true ||
            query["tls"]?.equals("reality", true) == true
        val tlsEnabled = isReality ||
            query["tls"]?.equals("tls", true) == true ||
            isTruthy(query["tls"]) ||
            query["security"]?.equals("tls", true) == true
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.VMESS,
                server = host,
                serverPort = port,
                uuid = percentDecode(uri.rawUserInfo),
                security = query["encryption"] ?: "auto",
                transport = normalizeTransport(query["type"] ?: query["net"] ?: query["network"] ?: "tcp"),
                transportPath = query["path"] ?: "",
                transportHost = query["host"] ?: "",
                grpcServiceName = query["serviceName"] ?: query["service_name"] ?: "",
                xhttpMode = query["mode"] ?: "",
                xhttpExtra = query["extra"] ?: "",
                tlsEnabled = tlsEnabled,
                sni = query["sni"] ?: "",
                alpn = splitCsv(query["alpn"]),
                utlsFingerprint = query["fp"] ?: query["fingerprint"] ?: "",
                realityEnabled = isReality,
                realityPublicKey = if (isReality) query["pbk"] ?: "" else "",
                realityShortId = if (isReality) query["sid"] ?: "" else "",
                allowInsecure = resolveAllowInsecure(query["allowInsecure"], query["insecure"], query["allow_insecure"], query["skip-cert-verify"]),
                echEnabled = !query["ech"].isNullOrBlank(),
                echConfig = query["ech"] ?: "",
            ),
        )
    }

    private fun parseShadowsocks(link: String): ParsedProxy? {
        val withoutScheme = link.substringAfter("://")
        val fragmentSplit = withoutScheme.split("#", limit = 2)
        val mainPart = fragmentSplit[0]
        val rawName = if (fragmentSplit.size > 1) percentDecode(fragmentSplit[1]) else ""

        val querySplit = mainPart.split("?", limit = 2)
        val authorityPart = querySplit[0]
        var query = if (querySplit.size > 1) parseQuery(querySplit[1]) else emptyMap()

        val method: String
        val password: String
        val host: String
        val port: Int

        if (authorityPart.contains("@")) {
            val userInfoRaw = authorityPart.substringBeforeLast("@")
            val hostPort = authorityPart.substringAfterLast("@")
            val userInfoDecoded = if (userInfoRaw.contains(":")) {
                percentDecode(userInfoRaw)
            } else {
                decodeBase64Flexible(userInfoRaw) ?: percentDecode(userInfoRaw)
            }
            method = userInfoDecoded.substringBefore(":")
            password = userInfoDecoded.substringAfter(":", "")
            val parsedHostPort = splitHostPort(hostPort) ?: return null
            host = parsedHostPort.first
            port = parsedHostPort.second
        } else {
            val decoded = decodeBase64Flexible(authorityPart.trimEnd('/')) ?: return null
            val innerSplit = decoded.split("?", limit = 2)
            val innerAuth = innerSplit[0]
            if (query.isEmpty() && innerSplit.size > 1) {
                query = parseQuery(innerSplit[1])
            }
            val userInfo = innerAuth.substringBeforeLast("@")
            val hostPort = innerAuth.substringAfterLast("@")
            method = userInfo.substringBefore(":")
            password = userInfo.substringAfter(":", "")
            val parsedHostPort = splitHostPort(hostPort) ?: return null
            host = parsedHostPort.first
            port = parsedHostPort.second
        }

        val pluginRaw = query["plugin"] ?: ""
        val rawPluginName = pluginRaw.substringBefore(";", "").trim()
        val pluginName = when (rawPluginName.lowercase()) {
            "obfs", "obfs-local" -> "obfs-local"
            "v2ray-plugin" -> "v2ray-plugin"
            else -> rawPluginName
        }
        val pluginOpts = if (pluginRaw.contains(";")) pluginRaw.substringAfter(";") else ""
        val normalizedMethod = if (method.equals("dummy", ignoreCase = true)) "none" else method

        return ParsedProxy(
            name = rawName.ifBlank { "$host:$port" },
            config = ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKS,
                server = host,
                serverPort = port,
                method = normalizedMethod,
                password = password,
                plugin = pluginName,
                pluginOpts = pluginOpts,
            ),
        )
    }

    private fun parseTrojan(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val password = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }
        val security = query["security"]?.lowercase() ?: "tls"

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.TROJAN,
                server = host,
                serverPort = port,
                password = password,
                transport = normalizeTransport(query["type"] ?: query["net"] ?: query["network"] ?: "tcp"),
                transportPath = query["path"] ?: "",
                transportHost = query["host"] ?: "",
                grpcServiceName = query["serviceName"] ?: "",
                xhttpMode = query["mode"] ?: "",
                xhttpExtra = query["extra"] ?: "",
                tlsEnabled = security != "none",
                sni = query["sni"] ?: query["peer"] ?: host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["allowInsecure"], query["insecure"], query["allow_insecure"], query["skip-cert-verify"]),
                utlsFingerprint = query["fp"] ?: "",
                realityEnabled = security == "reality",
                realityPublicKey = query["pbk"] ?: "",
                realityShortId = query["sid"] ?: "",
                echEnabled = !query["ech"].isNullOrBlank(),
                echConfig = query["ech"] ?: "",
            ),
        )
    }

    private fun parseHysteria2(link: String): ParsedProxy? {
        val normalized = if (link.startsWith("hy2://", true)) {
            "hysteria2://" + link.substring(6)
        } else {
            link
        }
        // Handle port-hopping authorities such as hy2://pass@host:20000-50000/?sni=... or host:443,20000-50000
        val uri = parseUri(normalized, normalizePortRange = true) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val password = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA2,
                server = host,
                serverPort = port,
                password = password,
                tlsEnabled = true,
                sni = query["sni"] ?: host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["insecure"], query["allowInsecure"], query["allow_insecure"], query["skip-cert-verify"]),
                obfsType = query["obfs"] ?: "",
                obfsPassword = query["obfs-password"] ?: "",
                upMbps = parseMbps(query["upmbps"] ?: query["up"], 0),
                downMbps = parseMbps(query["downmbps"] ?: query["down"], 0),
                serverPorts = splitCsv(query["mport"] ?: query["ports"]),
                hopInterval = query["hop-interval"] ?: query["hop_interval"] ?: "",
            ),
        )
    }

    private fun parseHysteria(link: String): ParsedProxy? {
        val normalized = if (link.startsWith("hy://", true)) {
            "hysteria://" + link.substring(5)
        } else {
            link
        }
        val uri = parseUri(normalized, normalizePortRange = true) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val auth = query["auth"] ?: query["auth_str"] ?: query["password"] ?: percentDecode(uri.rawUserInfo)
        val name = uri.fragment.ifBlank { "HY1 $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA,
                server = host,
                serverPort = port,
                password = auth,
                tlsEnabled = true,
                sni = query["peer"] ?: query["sni"] ?: host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["insecure"], query["allowInsecure"], query["allow_insecure"], query["skip-cert-verify"]),
                obfsType = query["obfs"] ?: "",
                obfsPassword = query["obfsParam"] ?: query["obfs-password"] ?: "",
                upMbps = parseMbps(query["upmbps"] ?: query["up"], 50).coerceAtLeast(1),
                downMbps = parseMbps(query["downmbps"] ?: query["down"], 100).coerceAtLeast(1),
                serverPorts = splitCsv(query["mport"] ?: query["ports"]),
                hopInterval = query["hop-interval"] ?: query["hop_interval"] ?: "",
            ),
        )
    }

    private fun parseAnyTls(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val password = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "AnyTLS $host:$port" }
        val pbk = query["pbk"] ?: ""
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.ANYTLS,
                server = host,
                serverPort = port,
                password = password,
                tlsEnabled = true,
                sni = query["sni"] ?: query["peer"] ?: host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["insecure"], query["allowInsecure"], query["allow_insecure"], query["skip-cert-verify"]),
                utlsFingerprint = query["fp"] ?: query["fingerprint"] ?: "",
                realityEnabled = pbk.isNotBlank(),
                realityPublicKey = pbk,
                realityShortId = query["sid"] ?: "",
                idleSessionCheckInterval = query["idle_session_check_interval"] ?: query["idle-session-check-interval"] ?: "",
                idleSessionTimeout = query["idle_session_timeout"] ?: query["idle-session-timeout"] ?: "",
                minIdleSession = (query["min_idle_session"] ?: query["min-idle-session"])?.toIntOrNull() ?: 0,
            ),
        )
    }

    private fun parseShadowTls(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        var ver = (query["version"] ?: query["v"])?.toIntOrNull() ?: 3
        var password = query["password"] ?: query["pass"] ?: ""
        var sni = query["sni"] ?: query["host"] ?: query["peer"] ?: ""
        val rawUser = percentDecode(uri.rawUserInfo)
        if (rawUser.isNotBlank()) {
            val decoded = runCatching { decodeBase64Flexible(rawUser) }.getOrNull()?.trim().orEmpty()
            if (decoded.startsWith("{")) {
                runCatching {
                    val obj = json.parseToJsonElement(decoded).jsonObject
                    obj["version"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..3 }?.let { ver = it }
                    obj["password"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { password = it }
                    val h = obj["host"]?.jsonPrimitive?.contentOrNull ?: obj["sni"]?.jsonPrimitive?.contentOrNull
                    if (!h.isNullOrBlank() && sni.isBlank()) sni = h
                }
            } else if (password.isBlank()) {
                password = rawUser
            }
        }
        val name = uri.fragment.ifBlank { "ShadowTLS $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.SHADOWTLS,
                server = host,
                serverPort = port,
                protocolVersion = ver.takeIf { it in 1..3 } ?: 3,
                password = password,
                tlsEnabled = true,
                sni = sni.ifBlank { host },
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["insecure"], query["allowInsecure"], query["allow_insecure"], query["skip-cert-verify"]),
                utlsFingerprint = query["fp"] ?: query["fingerprint"] ?: "",
            ),
        )
    }

    private fun parseSsh(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 22
        val query = parseQuery(uri.rawQuery)
        val rawUser = uri.rawUserInfo
        val colon = rawUser.indexOf(':')
        val user = (if (colon >= 0) percentDecode(rawUser.substring(0, colon)) else percentDecode(rawUser))
            .ifBlank { "root" }
        val pass = (if (colon >= 0) percentDecode(rawUser.substring(colon + 1)) else "")
            .ifBlank { query["password"] ?: "" }
        var pk = query["pk"] ?: query["private_key"] ?: query["private-key"] ?: ""
        if (pk.isNotBlank() && !pk.contains("PRIVATE KEY")) {
            val dec = runCatching { decodeBase64Flexible(pk) }.getOrNull().orEmpty()
            if (dec.contains("PRIVATE KEY")) pk = dec
        }
        val name = uri.fragment.ifBlank { "SSH $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.SSH,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                sshPrivateKey = pk,
                sshPrivateKeyPassphrase = query["passphrase"] ?: query["private_key_passphrase"] ?: "",
                sshHostKey = splitCsv(query["hk"] ?: query["host_key"]),
                sshClientVersion = query["client_version"] ?: query["client-version"] ?: "",
            ),
        )
    }

    private fun parseSnell(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val psk = query["psk"] ?: query["password"] ?: percentDecode(uri.rawUserInfo)
        val ver = if ((query["version"] ?: query["v"])?.toIntOrNull() == 6) 6 else 4
        val name = uri.fragment.ifBlank { "Snell $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.SNELL,
                server = host,
                serverPort = port,
                protocolVersion = ver,
                password = psk,
                snellUserKey = query["userkey"] ?: query["user_key"] ?: "",
                snellReuse = isTruthy(query["reuse"]),
                obfsType = query["obfs"] ?: query["obfs_mode"] ?: query["obfs-mode"] ?: "",
                transportHost = query["obfs-host"] ?: query["obfs_host"] ?: query["host"] ?: "",
                snellMode = query["mode"] ?: "",
            ),
        )
    }

    private fun parseTuic(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val rawUser = percentDecode(uri.rawUserInfo)
        val uuid = rawUser.substringBefore(":")
        val password = rawUser.substringAfter(":", "")
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.TUIC,
                server = host,
                serverPort = port,
                uuid = uuid,
                password = password,
                tlsEnabled = true,
                sni = query["sni"] ?: host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["allow_insecure"], query["insecure"], query["allowInsecure"], query["skip-cert-verify"]),
                congestionControl = query["congestion_control"] ?: "bbr",
                udpRelayMode = query["udp_relay_mode"] ?: "native",
                zeroRttHandshake = isTruthy(query["reduce_rtt"]) || isTruthy(query["zero_rtt_handshake"]),
            ),
        )
    }

    private fun parseWireGuard(link: String): ParsedProxy? {
        val normalized = if (link.startsWith("wg://", true)) {
            "wireguard://" + link.substring(5)
        } else {
            link
        }
        val uri = parseUri(normalized) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 51820
        val privateKey = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "WG $host:$port" }
        val addresses = splitCsv(query["address"]).ifEmpty { listOf("10.0.0.2/32") }
        val reserved = splitCsv(query["reserved"]).mapNotNull { it.toIntOrNull() }

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.WIREGUARD,
                server = host,
                serverPort = port,
                wgPrivateKey = privateKey,
                wgPeerPublicKey = query["publickey"] ?: query["public_key"] ?: "",
                wgPreSharedKey = query["presharedkey"] ?: query["pre_shared_key"] ?: "",
                wgLocalAddresses = addresses,
                wgReserved = reserved,
                wgMtu = query["mtu"]?.toIntOrNull() ?: 1280,
            ),
        )
    }

    private fun parseNaive(link: String): ParsedProxy? {
        val lower = link.lowercase()
        val isQuic = lower.startsWith("naive+quic://")
        val normalized = when {
            lower.startsWith("naive+https://") -> "https://" + link.substring("naive+https://".length)
            lower.startsWith("naive+quic://") -> "https://" + link.substring("naive+quic://".length)
            lower.startsWith("naive://") -> "https://" + link.substring("naive://".length)
            else -> link
        }
        val uri = parseUri(normalized) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val userInfo = percentDecode(uri.rawUserInfo)
        val user = if (userInfo.contains(":")) userInfo.substringBefore(":") else userInfo
        val pass = if (userInfo.contains(":")) userInfo.substringAfter(":") else ""
        val query = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "Naive $host:$port" }
        val uotRaw = query["uot"]
        val uotEnabled = uotRaw == null || (!uotRaw.equals("0", true) && !uotRaw.equals("false", true))

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.NAIVE,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                naiveQuic = isQuic || isTruthy(query["quic"]),
                naiveUot = uotEnabled,
                naiveInsecureConcurrency = (query["insecure-concurrency"] ?: query["insecure_concurrency"])?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                tlsEnabled = true,
                sni = query["sni"] ?: query["peer"] ?: host,
                allowInsecure = resolveAllowInsecure(query["allowInsecure"], query["insecure"], query["allow_insecure"], query["skip-cert-verify"]),
                utlsFingerprint = query["fp"] ?: "",
                echEnabled = !query["ech"].isNullOrBlank(),
                echConfig = query["ech"] ?: "",
            ),
        )
    }

    private fun parseSocks(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 1080
        val rawUser = percentDecode(uri.rawUserInfo)
        val userInfo = if (rawUser.isNotBlank() && !rawUser.contains(":")) {
            decodeBase64Flexible(rawUser)?.takeIf { it.contains(":") } ?: rawUser
        } else {
            rawUser
        }
        val user = if (userInfo.contains(":")) userInfo.substringBefore(":") else userInfo
        val pass = if (userInfo.contains(":")) userInfo.substringAfter(":") else ""
        val ver = when (uri.scheme.lowercase()) {
            "socks4" -> "4"
            "socks4a" -> "4a"
            else -> "5"
        }
        val name = uri.fragment.ifBlank { "SOCKS$ver $host:$port" }

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.SOCKS5,
                socksVersion = ver,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
            ),
        )
    }

    private fun parseHttp(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val isHttps = uri.scheme.equals("https", true)
        val port = if (uri.port > 0) uri.port else if (isHttps) 443 else 8080
        val userInfo = percentDecode(uri.rawUserInfo)
        val user = if (userInfo.contains(":")) userInfo.substringBefore(":") else userInfo
        val pass = if (userInfo.contains(":")) userInfo.substringAfter(":") else ""
        val name = uri.fragment.ifBlank { "HTTP $host:$port" }

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.HTTP,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                tlsEnabled = isHttps,
                sni = if (isHttps) host else "",
            ),
        )
    }

    fun exportLink(name: String, config: ProxyConfig): String {
        val frag = encodeUrl(name)
        val host = if (config.server.contains(":")) "[${config.server}]" else config.server
        return when (config.protocol) {
            ProxyProtocol.VLESS -> {
                val params = linkedMapOf<String, String>()
                params["encryption"] = "none"
                params["type"] = config.transport
                if (config.flow.isNotBlank()) params["flow"] = config.flow
                if (config.realityEnabled) {
                    params["security"] = "reality"
                    if (config.realityPublicKey.isNotBlank()) params["pbk"] = config.realityPublicKey
                    if (config.realityShortId.isNotBlank()) params["sid"] = config.realityShortId
                } else if (config.tlsEnabled) {
                    params["security"] = "tls"
                } else {
                    params["security"] = "none"
                }
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.transportPath.isNotBlank()) params["path"] = config.transportPath
                if (config.transportHost.isNotBlank()) params["host"] = config.transportHost
                if (config.grpcServiceName.isNotBlank()) params["serviceName"] = config.grpcServiceName
                if (config.transport.equals("xhttp", true) && config.xhttpMode.isNotBlank()) params["mode"] = config.xhttpMode
                if (config.transport.equals("xhttp", true) && config.xhttpExtra.isNotBlank()) params["extra"] = config.xhttpExtra
                if (config.echEnabled && config.echConfig.isNotBlank()) params["ech"] = config.echConfig
                if (config.allowInsecure) params["allowInsecure"] = "1"
                "vless://${encodeUrl(config.uuid)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.VMESS -> {
                val tlsField = when {
                    config.realityEnabled -> "reality"
                    config.tlsEnabled -> "tls"
                    else -> ""
                }
                val exportedPath = if (config.transport.equals("grpc", true) && config.grpcServiceName.isNotBlank()) {
                    config.grpcServiceName
                } else {
                    config.transportPath
                }
                val payload = buildString {
                    append("""{"v":"2","ps":"${escapeJson(name)}","add":"${escapeJson(config.server)}","port":"${config.serverPort}",""")
                    append(""""id":"${escapeJson(config.uuid)}","aid":"${config.alterId}","scy":"${escapeJson(config.security)}",""")
                    append(""""net":"${escapeJson(config.transport)}","type":"none","host":"${escapeJson(config.transportHost)}",""")
                    append(""""path":"${escapeJson(exportedPath)}","tls":"$tlsField",""")
                    append(""""sni":"${escapeJson(config.sni)}","fp":"${escapeJson(config.utlsFingerprint)}"""")
                    if (config.realityEnabled) {
                        if (config.realityPublicKey.isNotBlank()) {
                            append(""","pbk":"${escapeJson(config.realityPublicKey)}"""")
                        }
                        if (config.realityShortId.isNotBlank()) {
                            append(""","sid":"${escapeJson(config.realityShortId)}"""")
                        }
                    }
                    if (config.alpn.isNotEmpty()) {
                        append(""","alpn":"${escapeJson(config.alpn.joinToString(","))}"""")
                    }
                    if (config.transport.equals("xhttp", true)) {
                        if (config.xhttpMode.isNotBlank()) {
                            append(""","mode":"${escapeJson(config.xhttpMode)}"""")
                        }
                        if (config.xhttpExtra.isNotBlank()) {
                            append(""","extra":"${escapeJson(config.xhttpExtra)}"""")
                        }
                    }
                    if (config.echEnabled && config.echConfig.isNotBlank()) {
                        append(""","ech":"${escapeJson(config.echConfig)}"""")
                    }
                    if (config.allowInsecure) {
                        append(""","allowInsecure":"1","skip-cert-verify":"true"""")
                    }
                    append("}")
                }
                "vmess://" + Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
            }
            ProxyProtocol.SHADOWSOCKS -> {
                val userInfo = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("${config.method}:${config.password}".toByteArray(Charsets.UTF_8))
                "ss://$userInfo@$host:${config.serverPort}#$frag"
            }
            ProxyProtocol.TROJAN -> {
                val params = linkedMapOf<String, String>()
                if (config.realityEnabled) {
                    params["security"] = "reality"
                    if (config.realityPublicKey.isNotBlank()) params["pbk"] = config.realityPublicKey
                    if (config.realityShortId.isNotBlank()) params["sid"] = config.realityShortId
                }
                params["type"] = config.transport
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.transportPath.isNotBlank()) params["path"] = config.transportPath
                if (config.transportHost.isNotBlank()) params["host"] = config.transportHost
                if (config.grpcServiceName.isNotBlank()) params["serviceName"] = config.grpcServiceName
                if (config.transport.equals("xhttp", true)) {
                    if (config.xhttpMode.isNotBlank()) params["mode"] = config.xhttpMode
                    if (config.xhttpExtra.isNotBlank()) params["extra"] = config.xhttpExtra
                }
                if (config.echEnabled && config.echConfig.isNotBlank()) params["ech"] = config.echConfig
                if (config.allowInsecure) params["allowInsecure"] = "1"
                "trojan://${encodeUrl(config.password)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.HYSTERIA2 -> {
                val params = linkedMapOf<String, String>()
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                if (config.obfsType.isNotBlank()) {
                    params["obfs"] = config.obfsType
                    params["obfs-password"] = config.obfsPassword
                }
                if (config.serverPorts.isNotEmpty()) params["mport"] = config.serverPorts.joinToString(",")
                if (config.hopInterval.isNotBlank()) params["hop-interval"] = config.hopInterval
                "hysteria2://${encodeUrl(config.password)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.HYSTERIA -> {
                val params = linkedMapOf<String, String>()
                params["protocol"] = "udp"
                if (config.password.isNotBlank()) params["auth"] = config.password
                if (config.sni.isNotBlank()) params["peer"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                params["upmbps"] = (if (config.upMbps > 0) config.upMbps else 50).toString()
                params["downmbps"] = (if (config.downMbps > 0) config.downMbps else 100).toString()
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.obfsPassword.isNotBlank()) {
                    params["obfs"] = "xplus"
                    params["obfsParam"] = config.obfsPassword
                }
                if (config.serverPorts.isNotEmpty()) params["mport"] = config.serverPorts.joinToString(",")
                if (config.hopInterval.isNotBlank()) params["hop-interval"] = config.hopInterval
                "hysteria://$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.ANYTLS -> {
                val params = linkedMapOf<String, String>()
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.allowInsecure) params["insecure"] = "1"
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.idleSessionCheckInterval.isNotBlank()) params["idle_session_check_interval"] = config.idleSessionCheckInterval
                if (config.idleSessionTimeout.isNotBlank()) params["idle_session_timeout"] = config.idleSessionTimeout
                if (config.minIdleSession > 0) params["min_idle_session"] = config.minIdleSession.toString()
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "anytls://${encodeUrl(config.password)}@$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.SHADOWTLS -> {
                val ver = config.protocolVersion.takeIf { it in 1..3 } ?: 3
                val params = linkedMapOf("version" to ver.toString())
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.allowInsecure) params["insecure"] = "1"
                val auth = if (config.password.isNotEmpty()) "${encodeUrl(config.password)}@" else ""
                "shadowtls://$auth$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.SSH -> {
                val params = linkedMapOf<String, String>()
                if (config.sshPrivateKey.isNotBlank()) {
                    params["pk"] = java.util.Base64.getEncoder().encodeToString(config.sshPrivateKey.toByteArray(Charsets.UTF_8))
                }
                if (config.sshPrivateKeyPassphrase.isNotBlank()) params["passphrase"] = config.sshPrivateKeyPassphrase
                if (config.sshHostKey.isNotEmpty()) params["hk"] = config.sshHostKey.joinToString(",")
                if (config.sshClientVersion.isNotBlank()) params["client_version"] = config.sshClientVersion
                val user = config.username.ifBlank { "root" }
                val auth = if (config.password.isNotEmpty()) "${encodeUrl(user)}:${encodeUrl(config.password)}" else encodeUrl(user)
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "ssh://$auth@$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.SNELL -> {
                val ver = if (config.protocolVersion == 6) 6 else 4
                val params = linkedMapOf("version" to ver.toString())
                if (config.snellUserKey.isNotBlank()) params["userkey"] = config.snellUserKey
                if (config.snellReuse) params["reuse"] = "1"
                if (ver == 4) {
                    if (config.obfsType.isNotBlank()) params["obfs"] = config.obfsType
                    if (config.transportHost.isNotBlank()) params["obfs-host"] = config.transportHost
                } else if (config.snellMode.isNotBlank()) {
                    params["mode"] = config.snellMode
                }
                "snell://${encodeUrl(config.password)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.TUIC -> {
                val params = linkedMapOf<String, String>()
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                params["congestion_control"] = config.congestionControl
                params["udp_relay_mode"] = config.udpRelayMode
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.allowInsecure) params["allow_insecure"] = "1"
                "tuic://${encodeUrl(config.uuid)}:${encodeUrl(config.password)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.WIREGUARD -> {
                val params = linkedMapOf<String, String>()
                params["publickey"] = config.wgPeerPublicKey
                if (config.wgPreSharedKey.isNotBlank()) params["presharedkey"] = config.wgPreSharedKey
                params["address"] = config.wgLocalAddresses.joinToString(",")
                params["mtu"] = config.wgMtu.toString()
                if (config.wgReserved.isNotEmpty()) params["reserved"] = config.wgReserved.joinToString(",")
                "wireguard://${encodeUrl(config.wgPrivateKey)}@$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.NAIVE -> {
                val scheme = if (config.naiveQuic) "naive+quic" else "naive+https"
                val auth = if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    "${encodeUrl(config.username)}:${encodeUrl(config.password)}@"
                } else {
                    ""
                }
                val params = linkedMapOf<String, String>()
                if (config.sni.isNotBlank() && config.sni != config.server) params["sni"] = config.sni
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.allowInsecure) params["insecure"] = "1"
                if (!config.naiveUot) params["uot"] = "0"
                if (config.naiveInsecureConcurrency > 0) params["insecure-concurrency"] = config.naiveInsecureConcurrency.toString()
                if (config.echEnabled && config.echConfig.isNotBlank()) params["ech"] = config.echConfig
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "$scheme://$auth$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.SOCKS5 -> {
                val ver = config.socksVersion.trim().lowercase().takeIf { it in listOf("4", "4a", "5") } ?: "5"
                val scheme = "socks$ver"
                val auth = if (config.username.isNotBlank()) "${encodeUrl(config.username)}:${encodeUrl(config.password)}@" else ""
                "$scheme://$auth$host:${config.serverPort}#$frag"
            }
            ProxyProtocol.HTTP -> {
                val scheme = if (config.tlsEnabled) "https" else "http"
                val auth = if (config.username.isNotBlank()) "${encodeUrl(config.username)}:${encodeUrl(config.password)}@" else ""
                "$scheme://$auth$host:${config.serverPort}#$frag"
            }
            ProxyProtocol.CHAIN -> "hacbox-chain://${encodeUrl(name)}?hops=${encodeUrl(config.chainHops.joinToString(","))}"
            ProxyProtocol.CUSTOM -> config.rawSingBoxJson
        }
    }

    private fun normalizeTransport(raw: String): String = when (raw.lowercase()) {
        "ws", "websocket" -> "ws"
        "grpc" -> "grpc"
        "http", "h2" -> "http"
        "httpupgrade" -> "httpupgrade"
        "xhttp", "splithttp" -> "xhttp"
        "quic" -> "quic"
        else -> "tcp"
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else percentDecode(pair.substring(0, idx)) to percentDecode(pair.substring(idx + 1))
        }.toMap()
    }

    private fun buildQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) -> "${encodeUrl(k)}=${encodeUrl(v)}" }

    private fun splitCsv(raw: String?): List<String> =
        raw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    private fun isTruthy(raw: String?): Boolean {
        val v = raw?.trim()?.lowercase() ?: return false
        return v == "1" || v == "true" || v == "yes" || v == "on"
    }

    /**
     * Fail-closed resolution across insecure-TLS parameter aliases (allowInsecure, insecure,
     * allow_insecure, skip-cert-verify): if any present alias explicitly disables insecure mode
     * ("0"/"false"/"no"/"off"), certificate verification is preserved regardless of alias order.
     */
    private fun resolveAllowInsecure(vararg values: String?): Boolean {
        var sawTrue = false
        for (raw in values) {
            val v = raw?.trim()?.lowercase() ?: continue
            if (v.isEmpty()) continue
            when (v) {
                "0", "false", "no", "off" -> return false
                "1", "true", "yes", "on" -> sawTrue = true
            }
        }
        return sawTrue
    }

    private fun parseMbps(raw: String?, default: Int): Int {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return default
        val digits = s.takeWhile { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it > 0 } ?: default
    }

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val clean = hostPort.substringBefore("/")
        return if (clean.startsWith("[")) {
            val end = clean.indexOf(']')
            if (end <= 0) return null
            val host = clean.substring(1, end)
            val port = clean.substring(end + 1).removePrefix(":").toIntOrNull() ?: return null
            host to port
        } else {
            val idx = clean.lastIndexOf(':')
            if (idx <= 0) return null
            val host = clean.substring(0, idx)
            val port = clean.substring(idx + 1).toIntOrNull() ?: return null
            host to port
        }
    }

    private data class ParsedUri(
        val scheme: String,
        val rawUserInfo: String,
        val host: String,
        val port: Int,
        val rawQuery: String,
        val fragment: String,
    )

    /**
     * Tolerant proxy URI parser modeled after NekoBox/Mihomo that avoids `java.net.URI`'s strict
     * RFC-2396 failures on:
     * - arbitrary fragment chars (`[HK]`, `50%折扣`, `{v2}`, `|`, emojis, spaces)
     * - unescaped `/` or `@` inside userInfo (e.g. Base64 WireGuard keys `abc+def/ghi=` or passwords)
     * - underscores (`_`) in hostnames (which cause `java.net.URI.host` to silently return `null`)
     * - Hysteria2 port-hopping authorities (`host:20000-50000` or `host:443,20000-50000`).
     */
    private fun parseUri(rawLink: String, normalizePortRange: Boolean = false): ParsedUri? {
        val hashIdx = rawLink.indexOf('#')
        val withoutFragment = if (hashIdx >= 0) rawLink.substring(0, hashIdx) else rawLink
        val fragment = if (hashIdx >= 0) percentDecode(rawLink.substring(hashIdx + 1)) else ""

        val schemeIdx = withoutFragment.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = withoutFragment.substring(0, schemeIdx).lowercase()
        val afterScheme = withoutFragment.substring(schemeIdx + 3)

        val qIdx = afterScheme.indexOf('?')
        val beforeQuery = if (qIdx >= 0) afterScheme.substring(0, qIdx) else afterScheme
        val rawQuery = if (qIdx >= 0) afterScheme.substring(qIdx + 1) else ""

        val atIdx = findAuthorityAtIndex(beforeQuery, normalizePortRange)
        val rawUserInfo = if (atIdx >= 0) beforeQuery.substring(0, atIdx) else ""
        val hostPortAndPath = if (atIdx >= 0) beforeQuery.substring(atIdx + 1) else beforeQuery
        val authorityHostPort = hostPortAndPath.substringBefore('/')
        val (host, port) = parseAuthorityHostPort(authorityHostPort, normalizePortRange) ?: return null

        return ParsedUri(
            scheme = scheme,
            rawUserInfo = rawUserInfo,
            host = host,
            port = port,
            rawQuery = rawQuery,
            fragment = fragment,
        )
    }

    private fun findAuthorityAtIndex(beforeQuery: String, allowPortRange: Boolean): Int {
        var bestWithPort = -1
        var bestBareHost = -1
        var idx = beforeQuery.indexOf('@')
        while (idx >= 0) {
            val firstSeg = beforeQuery.substring(idx + 1).substringBefore('/')
            val parsed = parseAuthorityHostPort(firstSeg, allowPortRange)
            if (parsed != null) {
                if (parsed.second > 0) {
                    bestWithPort = idx
                } else {
                    bestBareHost = idx
                }
            }
            idx = beforeQuery.indexOf('@', idx + 1)
        }
        return if (bestWithPort >= 0) bestWithPort else bestBareHost
    }

    private fun parseAuthorityHostPort(segment: String, allowPortRange: Boolean): Pair<String, Int>? {
        val clean = segment.trim()
        if (clean.isEmpty() || clean.any { it.isWhitespace() || it == '@' || it == '?' || it == '#' }) {
            return null
        }
        if (clean.startsWith("[")) {
            val close = clean.indexOf(']')
            if (close <= 1) return null
            val host = clean.substring(1, close)
            val tail = clean.substring(close + 1)
            if (tail.isEmpty()) return host to -1
            if (!tail.startsWith(":")) return null
            val port = parsePortSpec(tail.substring(1), allowPortRange) ?: return null
            return host to port
        }
        val colonIdx = clean.lastIndexOf(':')
        if (colonIdx > 0) {
            val host = clean.substring(0, colonIdx)
            val portSpec = clean.substring(colonIdx + 1)
            if (host.isEmpty() || host.contains(':')) return null
            val port = parsePortSpec(portSpec, allowPortRange) ?: return null
            return host to port
        }
        if (clean.contains(':')) return null
        return clean to -1
    }

    private fun parsePortSpec(spec: String, allowPortRange: Boolean): Int? {
        if (spec.isEmpty()) return null
        if (!allowPortRange) {
            return spec.toIntOrNull()?.takeIf { it in 1..65535 }
        }
        if (spec.any { !it.isDigit() && it != '-' && it != ',' }) return null
        val first = spec.split(',', '-').firstOrNull()?.trim()?.toIntOrNull() ?: return null
        return first.takeIf { it in 1..65535 }
    }

    /**
     * Strict RFC-3986 percent-decoder that preserves literal `+` (critical for WireGuard Base64 keys,
     * Trojan/Hysteria2 passwords, and node names) and safely tolerates bare `%` characters.
     */
    private fun percentDecode(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun encodeUrl(raw: String): String =
        URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.strOrJson(key: String): String? {
        val elem = this[key] ?: return null
        return if (elem is JsonPrimitive) elem.contentOrNull else elem.toString()
    }

    fun decodeBase64Flexible(input: String): String? {
        val raw = input.removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) return null
        val maybeUnescaped = if (raw.contains("%2B", true) || raw.contains("%2F", true) || raw.contains("%3D", true)) {
            percentDecode(raw)
        } else {
            raw
        }
        val clean = maybeUnescaped.filterNot { it.isWhitespace() }.trimEnd('=')
        if (clean.isEmpty() || clean.length % 4 == 1) return null
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        return runCatching {
            val std = padded.replace('-', '+').replace('_', '/')
            String(Base64.getDecoder().decode(std), Charsets.UTF_8)
        }.getOrNull()
    }
}
