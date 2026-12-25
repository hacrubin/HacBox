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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.security.cert.CertificateFactory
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
                lower.startsWith("hysteria2://") || lower.startsWith("hy2://") ||
                    lower.startsWith("hysteria2+realm://") || lower.startsWith("hysteria2+realm+http://") -> parseHysteria2(line)
                lower.startsWith("openconnect://") -> parseOpenConnectLink(line)
                lower.startsWith("hysteria://") || lower.startsWith("hy://") -> parseHysteria(line)
                lower.startsWith("tuic://") -> parseTuic(line)
                lower.startsWith("anytls://") -> parseAnyTls(line)
                lower.startsWith("shadowtls://") -> parseShadowTls(line)
                lower.startsWith("ssh://") -> parseSsh(line)
                lower.startsWith("snell://") -> parseSnell(line)
                lower.startsWith("wireguard://") || lower.startsWith("wg://") -> parseWireGuard(line)
                lower.startsWith("naive+https://") || lower.startsWith("naive+quic://") || lower.startsWith("naive://") -> parseNaive(line)
                lower.startsWith("ssr://") -> parseShadowsocksR(line)
                lower.startsWith("juicity://") -> parseJuicity(line)
                lower.startsWith("mierus://") || lower.startsWith("mieru://") -> parseMieru(line)
                lower.startsWith("trusttunnel://") || lower.startsWith("tt://") -> parseTrustTunnel(line)
                lower.startsWith("masque://") -> parseMasque(line)
                lower.startsWith("openvpn://") || lower.startsWith("ovpn://") -> parseOpenVpnLink(line)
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

        val wsEd = (query["ed"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val wsEh = query["eh"] ?: if (wsEd > 0 && "eh" !in query) "Sec-WebSocket-Protocol" else ""

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.VLESS,
                vlessEncryption = query["encryption"].orEmpty(),
                server = host,
                serverPort = port,
                uuid = uuid,
                flow = normalizedFlow,
                packetEncoding = query["packetEncoding"] ?: "xudp",
                transport = SubscriptionCompat.transport(type),
                transportPath = query["path"] ?: "",
                wsEarlyData = wsEd,
                wsEarlyDataHeader = wsEh,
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

            val wsEd = (obj["ed"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
            val wsEh = if (obj.containsKey("eh")) {
                obj["eh"]?.jsonPrimitive?.contentOrNull.orEmpty()
            } else if (wsEd > 0) {
                "Sec-WebSocket-Protocol"
            } else {
                ""
            }

            return ParsedProxy(
                name = name,
                config = ProxyConfig(
                    protocol = ProxyProtocol.VMESS,
                    server = server,
                    serverPort = port,
                    uuid = uuid,
                    alterId = alterId,
                    security = scy,
                    transport = SubscriptionCompat.transport(net),
                    transportPath = path,
                    transportHost = host,
                    grpcServiceName = if (net.equals("grpc", true)) path.ifBlank { obj.str("serviceName").orEmpty() } else "",
                    xhttpMode = obj.str("mode").orEmpty(),
                    xhttpExtra = obj.strOrJson("extra").orEmpty(),
                    wsEarlyData = wsEd,
                    wsEarlyDataHeader = wsEh,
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
        val wsEdUri = (query["ed"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val wsEhUri = query["eh"] ?: if (wsEdUri > 0 && "eh" !in query) "Sec-WebSocket-Protocol" else ""
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.VMESS,
                server = host,
                serverPort = port,
                uuid = percentDecode(uri.rawUserInfo),
                security = query["encryption"] ?: "auto",
                transport = SubscriptionCompat.transport(query["type"] ?: query["net"] ?: query["network"] ?: "tcp"),
                transportPath = query["path"] ?: "",
                wsEarlyData = wsEdUri,
                wsEarlyDataHeader = wsEhUri,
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
        if (port !in 1..65535 || host.isBlank() || method.isBlank()) return null
        val pluginName = SubscriptionCompat.plugin(pluginRaw.substringBefore(";"))
        val pluginOpts = SubscriptionCompat.pluginOptions(pluginName, pluginRaw.substringAfter(";", ""))
        val normalizedMethod = SubscriptionCompat.cipher(method)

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

        val wsEd = (query["ed"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val wsEh = query["eh"] ?: if (wsEd > 0 && "eh" !in query) "Sec-WebSocket-Protocol" else ""

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.TROJAN,
                server = host,
                serverPort = port,
                password = password,
                transport = SubscriptionCompat.transport(query["type"] ?: query["net"] ?: query["network"] ?: "tcp"),
                transportPath = query["path"] ?: "",
                wsEarlyData = wsEd,
                wsEarlyDataHeader = wsEh,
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

    private fun validHysteriaPort(entry: String): Boolean {
        val first = entry.substringBefore('-').toIntOrNull() ?: return false
        val last = entry.substringAfter('-').toIntOrNull() ?: return false
        return first in 1..65535 && last in first..65535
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
        val realm = uri.scheme.startsWith("hysteria2+realm")
        val http = uri.scheme.endsWith("+http")
        val realmId = if (realm) percentDecode(uri.rawPath.removePrefix("/")) else ""
        if (realm && realmId.isBlank()) return null
        val gateway = normalized.substringAfter("://").substringBefore('?').substringBefore('#')
            .substringAfterLast('@').substringBefore('/')
        val port = if (uri.port > 0) uri.port else if (http) 80 else 443
        // Keep the full authority list. parseUri returns only the first port for display.
        val hopping = gateway.substringAfterLast(']').substringAfterLast(':', "")
            .takeIf { !realm && (',' in it || '-' in it) }
        if (hopping != null && !hopping.split(',').all(::validHysteriaPort)) return null
        val password = percentDecode(uri.rawUserInfo)
        val query = parseQuery(uri.rawQuery)
        val multiQuery = parseQueryMulti(uri.rawQuery)
        val name = uri.fragment.ifBlank { "$host:$port" }

        val hasPin = multiQuery.any { (k, vals) ->
            k.equals("pinsha256", ignoreCase = true) && vals.any { it.isNotBlank() }
        }
        if (hasPin) {
            // Full X.509 DER certificate pinSHA256 is not natively supported by sing-box TLS.
            // Reject explicitly instead of silently dropping the certificate pin.
            return null
        }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA2,
                server = host,
                serverPort = port,
                password = if (realm) query["auth"].orEmpty() else password,
                realmId = realmId,
                realmUrl = if (realm) (if (http) "http://" else "https://") + gateway else "",
                realmToken = if (realm) password else "",
                realmStun = if (realm) multiQuery["stun"].orEmpty() else emptyList(),
                realmIpVersion = (query["ip_version"]?.toIntOrNull() ?: 0).coerceAtLeast(0),
                tlsEnabled = true,
                sni = query["sni"] ?: query["peer"] ?: if (realm) "" else host,
                alpn = splitCsv(query["alpn"]),
                allowInsecure = resolveAllowInsecure(query["insecure"], query["allowInsecure"], query["allow_insecure"], query["skip-cert-verify"]),
                obfsType = SubscriptionCompat.hysteria2Obfs(query["obfs"] ?: ""),
                obfsPassword = query["obfs-password"] ?: "",
                upMbps = parseMbps(query["upmbps"] ?: query["up"], 0),
                downMbps = parseMbps(query["downmbps"] ?: query["down"], 0),
                serverPorts = splitCsv(query["mport"] ?: query["ports"] ?: hopping),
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

    private fun parseAmneziaJson(raw: String): Map<String, String>? {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val seen = hashSetOf<String>()
        val out = linkedMapOf<String, String>()
        for ((rawKey, el) in obj) {
            val k = rawKey.trim().lowercase()
            if (k.isEmpty()) continue
            if (!seen.add(k)) return null
            if (el is kotlinx.serialization.json.JsonNull) continue
            val prim = el as? JsonPrimitive ?: return null
            val v = prim.content.trim()
            if (v.isNotEmpty()) out[k] = v
        }
        return out.takeIf { it.isNotEmpty() }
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
        val wgAmnezia = query["amnezia"]?.takeIf { it.isNotBlank() }?.let { raw ->
            parseAmneziaJson(raw) ?: return null
        }.orEmpty()

        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.WIREGUARD,
                server = host,
                serverPort = port,
                wgPrivateKey = privateKey,
                wgAmnezia = wgAmnezia,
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
                naiveUotVersion = if (uotEnabled && query["uot-version"] == "1") 1 else 0,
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

    private fun parseShadowsocksR(link: String): ParsedProxy? {
        val decoded = decodeBase64Flexible(link.substring(6).trim()) ?: return null
        val qIdx = decoded.indexOf("/?").takeIf { it >= 0 } ?: decoded.indexOf('?')
        val mainPart = if (qIdx >= 0) decoded.substring(0, qIdx) else decoded
        val queryPart = if (qIdx >= 0) decoded.substring(if (decoded.startsWith("/?", qIdx)) qIdx + 2 else qIdx + 1) else ""

        val parts = arrayOfNulls<String>(6)
        var rem = mainPart
        for (i in 5 downTo 1) {
            val idx = rem.lastIndexOf(':')
            if (idx < 0) return null
            parts[i] = rem.substring(idx + 1)
            rem = rem.substring(0, idx)
        }
        parts[0] = rem.trim().removePrefix("[").removeSuffix("]")
        val server = parts[0]?.trim().orEmpty()
        val port = parts[1]?.trim()?.toIntOrNull() ?: return null
        if (server.isEmpty() || port !in 1..65535) return null
        val password = decodeBase64Flexible(parts[5].orEmpty()) ?: parts[5].orEmpty()
        val query = parseQuery(queryPart)
        val obfsParam = query["obfsparam"]?.let { decodeBase64Flexible(it) ?: it }.orEmpty()
        val protoParam = query["protoparam"]?.let { decodeBase64Flexible(it) ?: it }.orEmpty()
        val remarks = query["remarks"]?.let { decodeBase64Flexible(it) ?: it }?.trim().orEmpty()
        return ParsedProxy(
            name = remarks.ifBlank { "SSR $server:$port" },
            config = ProxyConfig(
                protocol = ProxyProtocol.SHADOWSOCKSR,
                server = server,
                serverPort = port,
                method = parts[3].orEmpty().ifBlank { "aes-256-cfb" },
                password = password,
                ssrProtocol = parts[2].orEmpty().ifBlank { "origin" },
                ssrProtocolParam = protoParam,
                ssrObfs = parts[4].orEmpty().ifBlank { "plain" },
                ssrObfsParam = obfsParam,
            ),
        )
    }

    private fun parseJuicity(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val userInfo = percentDecode(uri.rawUserInfo)
        val uuid = userInfo.substringBefore(":").trim()
        val pass = if (userInfo.contains(":")) userInfo.substringAfter(":") else ""
        if (uuid.isEmpty()) return null
        val q = parseQuery(uri.rawQuery)
        val name = uri.fragment.ifBlank { "Juicity $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.JUICITY,
                server = host,
                serverPort = port,
                uuid = uuid,
                password = pass,
                congestionControl = q["congestion_control"]?.ifBlank { null } ?: q["cc"]?.ifBlank { null } ?: "bbr",
                juicityPinnedCertSha256 = q["pinned_certchain_sha256"]?.ifBlank { null } ?: q["pin"].orEmpty(),
                tlsEnabled = true,
                sni = q["sni"]?.ifBlank { null } ?: host,
                alpn = splitCsv(q["alpn"]),
                allowInsecure = resolveAllowInsecure(q["allowInsecure"], q["insecure"], q["allow_insecure"], q["skip-cert-verify"]),
            ),
        )
    }

    private fun decodeBase64BytesFlexible(raw: String): ByteArray? {
        val cleaned = raw.trim().substringBefore('#').trim()
        if (cleaned.isEmpty()) return null
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull()
            ?: runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
    }

    private fun readProtoVarint(b: ByteArray, start: Int): Pair<Long, Int>? {
        var v = 0L
        var shift = 0
        var pos = start
        while (pos < b.size && shift < 64) {
            val c = b[pos++].toInt() and 0xFF
            v = v or ((c and 0x7F).toLong() shl shift)
            if ((c and 0x80) == 0) return v to pos
            shift += 7
        }
        return null
    }

    private fun skipProtoField(b: ByteArray, pos: Int, wireType: Int): Int? = when (wireType) {
        0 -> readProtoVarint(b, pos)?.second
        1 -> if (pos + 8 <= b.size) pos + 8 else null
        2 -> {
            val (l, next) = readProtoVarint(b, pos) ?: return null
            if (l < 0 || l > (b.size - next).toLong()) null else next + l.toInt()
        }
        5 -> if (pos + 4 <= b.size) pos + 4 else null
        else -> null
    }

    private fun parseMieruProtobuf(rawPayload: String): ParsedProxy? {
        val hashIdx = rawPayload.indexOf('#')
        val fragName = if (hashIdx >= 0) percentDecode(rawPayload.substring(hashIdx + 1)).trim() else ""
        val cleanPayload = if (hashIdx >= 0) rawPayload.substring(0, hashIdx) else rawPayload
        val data = decodeBase64BytesFlexible(cleanPayload) ?: return null
        if (data.isEmpty()) return null
        data class PbBinding(var port: Int = 0, var protocol: String = "", var portRange: String = "")
        data class PbServer(var ip: String = "", var domain: String = "", val bindings: MutableList<PbBinding> = mutableListOf())
        data class PbDialer(
            var set: Boolean = false,
            var protocol: String = "",
            var host: String = "",
            var port: Int = 0,
            var udpAssociate: Boolean = false,
            var username: String = "",
            var password: String = "",
        )
        data class PbProfile(
            var name: String = "",
            var user: String = "",
            var pass: String = "",
            val servers: MutableList<PbServer> = mutableListOf(),
            var mtu: Int = 0,
            var multiplexing: String = "",
            var handshakeMode: String = "",
            var trafficPattern: String = "",
            var dialer: PbDialer = PbDialer(),
        )

        fun parseDialer(b: ByteArray): PbDialer? {
            val res = PbDialer(set = true)
            var hasAuth = false
            var pos = 0
            while (pos < b.size) {
                val (key, next) = readProtoVarint(b, pos) ?: return null
                pos = next
                val fn = (key ushr 3).toInt()
                val wt = (key and 0x07).toInt()
                when {
                    fn == 1 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        if (v != 1L) return null // Only SOCKS5_PROXY_PROTOCOL (1) is supported.
                        res.protocol = "socks5"
                        pos = n2
                    }
                    fn == 2 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        res.host = String(b, n2, l.toInt(), Charsets.UTF_8).trim()
                        pos = n2 + l.toInt()
                    }
                    fn == 3 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        if (v !in 1L..65535L) return null
                        res.port = v.toInt()
                        pos = n2
                    }
                    fn == 4 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        if (v != 0L && v != 1L) return null
                        res.udpAssociate = v == 1L
                        pos = n2
                    }
                    fn == 5 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        hasAuth = true
                        val ab = b.copyOfRange(n2, n2 + l.toInt())
                        var ap = 0
                        while (ap < ab.size) {
                            val (ak, an) = readProtoVarint(ab, ap) ?: return null
                            ap = an
                            val afn = (ak ushr 3).toInt()
                            val awt = (ak and 0x07).toInt()
                            if ((afn == 1 || afn == 2) && awt == 2) {
                                val (al, an2) = readProtoVarint(ab, ap) ?: return null
                                if (al < 0 || al > (ab.size - an2).toLong()) return null
                                val sv = String(ab, an2, al.toInt(), Charsets.UTF_8)
                                if (afn == 1) res.username = sv else res.password = sv
                                ap = an2 + al.toInt()
                            } else {
                                return null
                            }
                        }
                        pos = n2 + l.toInt()
                    }
                    else -> return null // Fail closed on unknown ClientDialer fields.
                }
            }
            if (res.protocol != "socks5" || res.host.isEmpty() || res.port !in 1..65535) return null
            if (hasAuth && (res.username.isEmpty() || res.password.isEmpty())) return null
            return res
        }

        fun parseBinding(b: ByteArray): PbBinding? {
            val res = PbBinding()
            var pos = 0
            while (pos < b.size) {
                val (key, next) = readProtoVarint(b, pos) ?: return null
                pos = next
                val fn = (key ushr 3).toInt()
                val wt = (key and 0x07).toInt()
                when {
                    fn == 1 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        res.port = v.toInt()
                        pos = n2
                    }
                    fn == 2 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        res.protocol = when (v) {
                            1L -> "UDP"
                            2L -> "TCP"
                            else -> res.protocol
                        }
                        pos = n2
                    }
                    fn == 3 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        res.portRange = String(b, n2, l.toInt(), Charsets.UTF_8).trim()
                        pos = n2 + l.toInt()
                    }
                    else -> pos = skipProtoField(b, pos, wt) ?: return null
                }
            }
            return res
        }

        fun parseServer(b: ByteArray): PbServer? {
            val srv = PbServer()
            var pos = 0
            while (pos < b.size) {
                val (key, next) = readProtoVarint(b, pos) ?: return null
                pos = next
                val fn = (key ushr 3).toInt()
                val wt = (key and 0x07).toInt()
                when {
                    fn == 1 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        srv.ip = String(b, n2, l.toInt(), Charsets.UTF_8).trim()
                        pos = n2 + l.toInt()
                    }
                    fn == 2 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        srv.domain = String(b, n2, l.toInt(), Charsets.UTF_8).trim()
                        pos = n2 + l.toInt()
                    }
                    fn == 3 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        val binding = parseBinding(b.copyOfRange(n2, n2 + l.toInt())) ?: return null
                        srv.bindings += binding
                        pos = n2 + l.toInt()
                    }
                    else -> pos = skipProtoField(b, pos, wt) ?: return null
                }
            }
            return srv
        }

        fun parseProfile(b: ByteArray): PbProfile? {
            val p = PbProfile()
            var pos = 0
            while (pos < b.size) {
                val (key, next) = readProtoVarint(b, pos) ?: return null
                pos = next
                val fn = (key ushr 3).toInt()
                val wt = (key and 0x07).toInt()
                when {
                    fn == 1 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        p.name = String(b, n2, l.toInt(), Charsets.UTF_8).trim()
                        pos = n2 + l.toInt()
                    }
                    fn == 2 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        val ub = b.copyOfRange(n2, n2 + l.toInt())
                        var up = 0
                        while (up < ub.size) {
                            val (uk, un) = readProtoVarint(ub, up) ?: return null
                            up = un
                            val ufn = (uk ushr 3).toInt()
                            val uwt = (uk and 0x07).toInt()
                            if ((ufn == 1 || ufn == 2) && uwt == 2) {
                                val (ul, un2) = readProtoVarint(ub, up) ?: return null
                                if (ul < 0 || ul > (ub.size - un2).toLong()) return null
                                val sv = String(ub, un2, ul.toInt(), Charsets.UTF_8)
                                if (ufn == 1) p.user = sv else p.pass = sv
                                up = un2 + ul.toInt()
                            } else {
                                up = skipProtoField(ub, up, uwt) ?: return null
                            }
                        }
                        pos = n2 + l.toInt()
                    }
                    fn == 3 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        val srv = parseServer(b.copyOfRange(n2, n2 + l.toInt())) ?: return null
                        p.servers += srv
                        pos = n2 + l.toInt()
                    }
                    fn == 4 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        p.mtu = v.toInt()
                        pos = n2
                    }
                    fn == 5 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        val mb = b.copyOfRange(n2, n2 + l.toInt())
                        var mp = 0
                        while (mp < mb.size) {
                            val (mk, mn) = readProtoVarint(mb, mp) ?: return null
                            mp = mn
                            val mfn = (mk ushr 3).toInt()
                            val mwt = (mk and 0x07).toInt()
                            if (mfn == 1 && mwt == 0) {
                                val (mv, mn2) = readProtoVarint(mb, mp) ?: return null
                                p.multiplexing = when (mv) {
                                    1L -> "MULTIPLEXING_OFF"
                                    2L -> "MULTIPLEXING_LOW"
                                    3L -> "MULTIPLEXING_MIDDLE"
                                    4L -> "MULTIPLEXING_HIGH"
                                    else -> p.multiplexing
                                }
                                mp = mn2
                            } else {
                                mp = skipProtoField(mb, mp, mwt) ?: return null
                            }
                        }
                        pos = n2 + l.toInt()
                    }
                    fn == 6 && wt == 0 -> {
                        val (v, n2) = readProtoVarint(b, pos) ?: return null
                        p.handshakeMode = when (v) {
                            1L -> "HANDSHAKE_STANDARD"
                            2L -> "HANDSHAKE_NO_WAIT"
                            else -> p.handshakeMode
                        }
                        pos = n2
                    }
                    fn == 7 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        if (l > 0) {
                            p.trafficPattern = Base64.getEncoder().encodeToString(b.copyOfRange(n2, n2 + l.toInt()))
                        }
                        pos = n2 + l.toInt()
                    }
                    fn == 8 && wt == 2 -> {
                        val (l, n2) = readProtoVarint(b, pos) ?: return null
                        if (l < 0 || l > (b.size - n2).toLong()) return null
                        p.dialer = parseDialer(b.copyOfRange(n2, n2 + l.toInt())) ?: return null
                        pos = n2 + l.toInt()
                    }
                    fn == 8 -> return null
                    else -> pos = skipProtoField(b, pos, wt) ?: return null
                }
            }
            return p
        }

        val profiles = mutableListOf<PbProfile>()
        var activeName = ""
        var pos = 0
        while (pos < data.size) {
            val (key, next) = readProtoVarint(data, pos) ?: return null
            pos = next
            val fn = (key ushr 3).toInt()
            val wt = (key and 0x07).toInt()
            when {
                fn == 1 && wt == 2 -> {
                    val (l, n2) = readProtoVarint(data, pos) ?: return null
                    if (l < 0 || l > (data.size - n2).toLong()) return null
                    val p = parseProfile(data.copyOfRange(n2, n2 + l.toInt())) ?: return null
                    profiles += p
                    pos = n2 + l.toInt()
                }
                fn == 2 && wt == 2 -> {
                    val (l, n2) = readProtoVarint(data, pos) ?: return null
                    if (l < 0 || l > (data.size - n2).toLong()) return null
                    activeName = String(data, n2, l.toInt(), Charsets.UTF_8).trim()
                    pos = n2 + l.toInt()
                }
                else -> pos = skipProtoField(data, pos, wt) ?: return null
            }
        }
        val chosen = if (activeName.isNotEmpty()) {
            profiles.firstOrNull { it.name == activeName } ?: return null
        } else {
            profiles.firstOrNull() ?: return null
        }
        if (chosen.user.isEmpty() || chosen.pass.isEmpty() || chosen.servers.isEmpty()) return null
        val srv = chosen.servers[0]
        val host = srv.domain.ifBlank { srv.ip }
        if (host.isEmpty() || srv.bindings.isEmpty()) return null
        val binding = srv.bindings[0]
        if (binding.protocol != "TCP" && binding.protocol != "UDP") return null
        val portRange = binding.portRange
        val port = if (portRange.isNotBlank()) {
            portRange.substringBefore("-").trim().toIntOrNull() ?: return null
        } else {
            binding.port
        }
        if (port !in 1..65535) return null
        val tr = binding.protocol
        val name = fragName.ifBlank { chosen.name }.ifBlank { "Mieru $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.MIERU,
                server = host,
                serverPort = port,
                username = chosen.user,
                password = chosen.pass,
                mieruPortRange = portRange,
                mieruTransport = tr,
                mieruMultiplexing = chosen.multiplexing,
                mieruHandshakeMode = chosen.handshakeMode,
                mieruTrafficPattern = chosen.trafficPattern,
                mieruMtu = if (chosen.mtu >= 576) chosen.mtu else 0,
                mieruDialerProtocol = if (chosen.dialer.set) chosen.dialer.protocol else "",
                mieruDialerHost = if (chosen.dialer.set) chosen.dialer.host else "",
                mieruDialerPort = if (chosen.dialer.set) chosen.dialer.port else 0,
                mieruDialerUdpAssociate = if (chosen.dialer.set) chosen.dialer.udpAssociate else false,
                mieruDialerUsername = if (chosen.dialer.set) chosen.dialer.username else "",
                mieruDialerPassword = if (chosen.dialer.set) chosen.dialer.password else "",
            ),
        )
    }

    private fun writeProtoVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }

    private fun writeProtoVarintField(out: ByteArrayOutputStream, fieldNum: Int, value: Long) {
        writeProtoVarint(out, ((fieldNum.toLong() shl 3) or 0L))
        writeProtoVarint(out, value)
    }

    private fun writeProtoBytesField(out: ByteArrayOutputStream, fieldNum: Int, data: ByteArray) {
        writeProtoVarint(out, ((fieldNum.toLong() shl 3) or 2L))
        writeProtoVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun encodeMieruProtobufLink(name: String, config: ProxyConfig): String {
        val profileName = name.trim().ifBlank { "default" }
        val userBytes = ByteArrayOutputStream().apply {
            writeProtoBytesField(this, 1, config.username.toByteArray(Charsets.UTF_8))
            writeProtoBytesField(this, 2, config.password.toByteArray(Charsets.UTF_8))
        }.toByteArray()

        val bindingBytes = ByteArrayOutputStream().apply {
            if (config.mieruPortRange.isNotBlank()) {
                writeProtoBytesField(this, 3, config.mieruPortRange.trim().toByteArray(Charsets.UTF_8))
            } else {
                writeProtoVarintField(this, 1, config.serverPort.toLong())
            }
            val protoVal = if (config.mieruTransport.trim().equals("UDP", ignoreCase = true)) 1L else 2L
            writeProtoVarintField(this, 2, protoVal)
        }.toByteArray()

        val serverHost = config.server.trim()
        val isIpLiteral = serverHost.contains(':') ||
            serverHost.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull() in 0..255 } }
        val serverBytes = ByteArrayOutputStream().apply {
            writeProtoBytesField(this, if (isIpLiteral) 1 else 2, serverHost.toByteArray(Charsets.UTF_8))
            writeProtoBytesField(this, 3, bindingBytes)
        }.toByteArray()

        val profileBytes = ByteArrayOutputStream().apply {
            writeProtoBytesField(this, 1, profileName.toByteArray(Charsets.UTF_8))
            writeProtoBytesField(this, 2, userBytes)
            writeProtoBytesField(this, 3, serverBytes)
            if (config.mieruMtu >= 576) {
                writeProtoVarintField(this, 4, config.mieruMtu.toLong())
            }
            val muxLevel = when (config.mieruMultiplexing.trim().uppercase()) {
                "MULTIPLEXING_OFF", "OFF" -> 1L
                "MULTIPLEXING_LOW", "LOW" -> 2L
                "MULTIPLEXING_MIDDLE", "MIDDLE", "MEDIUM" -> 3L
                "MULTIPLEXING_HIGH", "HIGH" -> 4L
                else -> 0L
            }
            if (muxLevel > 0L) {
                val mb = ByteArrayOutputStream().apply { writeProtoVarintField(this, 1, muxLevel) }.toByteArray()
                writeProtoBytesField(this, 5, mb)
            }
            val hsMode = when (config.mieruHandshakeMode.trim().uppercase()) {
                "HANDSHAKE_STANDARD", "STANDARD" -> 1L
                "HANDSHAKE_NO_WAIT", "NO_WAIT" -> 2L
                else -> 0L
            }
            if (hsMode > 0L) {
                writeProtoVarintField(this, 6, hsMode)
            }
            if (config.mieruTrafficPattern.isNotBlank()) {
                decodeBase64BytesFlexible(config.mieruTrafficPattern)?.takeIf { it.isNotEmpty() }?.let {
                    writeProtoBytesField(this, 7, it)
                }
            }
            if (config.mieruDialerHost.isNotBlank() || config.mieruDialerProtocol.isNotBlank()) {
                val dialerBytes = ByteArrayOutputStream().apply {
                    if (config.mieruDialerProtocol.trim().equals("socks5", ignoreCase = true)) {
                        writeProtoVarintField(this, 1, 1L)
                    }
                    if (config.mieruDialerHost.isNotBlank()) {
                        writeProtoBytesField(this, 2, config.mieruDialerHost.trim().toByteArray(Charsets.UTF_8))
                    }
                    if (config.mieruDialerPort > 0) {
                        writeProtoVarintField(this, 3, config.mieruDialerPort.toLong())
                    }
                    if (config.mieruDialerUdpAssociate) {
                        writeProtoVarintField(this, 4, 1L)
                    }
                    if (config.mieruDialerUsername.isNotEmpty() || config.mieruDialerPassword.isNotEmpty()) {
                        val authBytes = ByteArrayOutputStream().apply {
                            writeProtoBytesField(this, 1, config.mieruDialerUsername.toByteArray(Charsets.UTF_8))
                            writeProtoBytesField(this, 2, config.mieruDialerPassword.toByteArray(Charsets.UTF_8))
                        }.toByteArray()
                        writeProtoBytesField(this, 5, authBytes)
                    }
                }.toByteArray()
                writeProtoBytesField(this, 8, dialerBytes)
            }
        }.toByteArray()

        val cfgBytes = ByteArrayOutputStream().apply {
            writeProtoBytesField(this, 1, profileBytes)
            writeProtoBytesField(this, 2, profileName.toByteArray(Charsets.UTF_8))
        }.toByteArray()
        return "mieru://${Base64.getEncoder().encodeToString(cfgBytes)}"
    }

    private fun parseMieru(link: String): ParsedProxy? {
        if (link.startsWith("mieru://", ignoreCase = true) && !link.contains("@")) {
            parseMieruProtobuf(link.substring("mieru://".length))?.let { return it }
        }
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val user = percentDecode(uri.rawUserInfo.substringBefore(":")).trim()
        val pass = if (uri.rawUserInfo.contains(":")) percentDecode(uri.rawUserInfo.substringAfter(":")) else ""
        if (user.isEmpty() || pass.isEmpty()) return null
        val qMulti = parseQueryMulti(uri.rawQuery)
        val ports = qMulti["port"].orEmpty()
        val protos = qMulti["protocol"].orEmpty()
        if (ports.isNotEmpty() && protos.isNotEmpty() && ports.size != protos.size && (ports.size > 1 || protos.size > 1)) {
            return null
        }
        val firstPort = ports.firstOrNull()?.ifBlank { null } ?: if (uri.port > 0) uri.port.toString() else ""
        var portRange = qMulti["port-range"]?.firstOrNull()?.ifBlank { null }
            ?: qMulti["port_range"]?.firstOrNull().orEmpty()
        if (portRange.isBlank() && firstPort.contains("-")) portRange = firstPort.trim()
        val port = if (portRange.isNotBlank()) {
            portRange.substringBefore("-").trim().toIntOrNull() ?: return null
        } else {
            firstPort.trim().toIntOrNull() ?: return null
        }
        if (port !in 1..65535) return null
        val rawTransport = (protos.firstOrNull()?.ifBlank { null }
            ?: qMulti["transport"]?.firstOrNull()?.ifBlank { null })?.trim().orEmpty()
        val tr = if (rawTransport.isEmpty()) {
            "TCP"
        } else {
            val upperTr = rawTransport.uppercase()
            if (upperTr != "TCP" && upperTr != "UDP") return null
            upperTr
        }
        val name = uri.fragment.ifBlank { qMulti["profile"]?.firstOrNull().orEmpty() }.ifBlank { "Mieru $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.MIERU,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                mieruPortRange = portRange,
                mieruTransport = tr,
                mieruMultiplexing = qMulti["multiplexing"]?.firstOrNull()?.ifBlank { null }
                    ?: qMulti["mux"]?.firstOrNull().orEmpty(),
                mieruHandshakeMode = qMulti["handshake-mode"]?.firstOrNull()?.ifBlank { null }
                    ?: qMulti["handshake_mode"]?.firstOrNull().orEmpty(),
                mieruTrafficPattern = qMulti["traffic-pattern"]?.firstOrNull()?.ifBlank { null }
                    ?: qMulti["traffic_pattern"]?.firstOrNull().orEmpty(),
                mieruMtu = qMulti["mtu"]?.firstOrNull()?.toIntOrNull()?.takeIf { it >= 576 } ?: 0,
            ),
        )
    }

    private fun readQuicVarInt(b: ByteArray, pos: Int): Pair<Long, Int>? {
        if (pos >= b.size) return null
        val first = b[pos].toInt() and 0xFF
        val size = 1 shl (first ushr 6)
        if (pos + size > b.size) return null
        var v = (first and 0x3F).toLong()
        for (i in 1 until size) {
            v = (v shl 8) or (b[pos + i].toInt() and 0xFF).toLong()
        }
        return v to (pos + size)
    }

    private data class TrustTunnelDeepLinkResult(
        val proxy: ParsedProxy?,
        val subscriptionUrl: String?,
    )

    private fun parseConcatenatedDerCertsToPem(raw: ByteArray): String? {
        if (raw.isEmpty()) return null
        val cf = runCatching { CertificateFactory.getInstance("X.509") }.getOrNull() ?: return null
        val mimeEncoder = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
        val pems = mutableListOf<String>()
        var pos = 0
        while (pos < raw.size) {
            if (pos + 2 > raw.size || (raw[pos].toInt() and 0xFF) != 0x30) return null
            val lenByte = raw[pos + 1].toInt() and 0xFF
            val headerLen: Int
            var contentLen = 0
            if (lenByte < 0x80) {
                headerLen = 2
                contentLen = lenByte
            } else {
                val numBytes = lenByte and 0x7F
                if (numBytes == 0 || numBytes > 4 || pos + 2 + numBytes > raw.size) return null
                // Reject non-canonical DER lengths (leading zero byte or length < 128 in long form).
                if ((raw[pos + 2].toInt() and 0xFF) == 0) return null
                for (i in 0 until numBytes) {
                    contentLen = (contentLen shl 8) or (raw[pos + 2 + i].toInt() and 0xFF)
                }
                if (contentLen < 0x80) return null
                headerLen = 2 + numBytes
            }
            if (contentLen < 0 || contentLen > raw.size - (pos + headerLen)) return null
            val certEnd = pos + headerLen + contentLen
            val certDer = raw.copyOfRange(pos, certEnd)
            val parsedCert = runCatching { cf.generateCertificate(ByteArrayInputStream(certDer)) }.getOrNull() ?: return null
            if (parsedCert.encoded.size != certDer.size) return null
            pems += "-----BEGIN CERTIFICATE-----\n${mimeEncoder.encodeToString(certDer)}\n-----END CERTIFICATE-----"
            pos = certEnd
        }
        return if (pems.isEmpty()) null else pems.joinToString("\n")
    }

    private fun parseStrictPemCerts(raw: String): String? {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (text.isEmpty()) return null
        val beginMarker = "-----BEGIN CERTIFICATE-----"
        val endMarker = "-----END CERTIFICATE-----"
        val cf = runCatching { CertificateFactory.getInstance("X.509") }.getOrNull() ?: return null
        val mimeEncoder = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
        val pems = mutableListOf<String>()
        var pos = 0
        while (pos < text.length) {
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length) break
            if (!text.startsWith(beginMarker, startIndex = pos)) return null
            val bodyStart = pos + beginMarker.length
            val endIdx = text.indexOf(endMarker, startIndex = bodyStart)
            if (endIdx < 0) return null
            val bodyB64 = text.substring(bodyStart, endIdx).filterNot { it.isWhitespace() }
            if (bodyB64.isEmpty()) return null
            val der = runCatching { Base64.getDecoder().decode(bodyB64) }.getOrNull() ?: return null
            if (der.isEmpty()) return null
            val parsedCert = runCatching { cf.generateCertificate(ByteArrayInputStream(der)) }.getOrNull() ?: return null
            if (parsedCert.encoded.size != der.size) return null
            pems += "$beginMarker\n${mimeEncoder.encodeToString(der)}\n$endMarker"
            pos = endIdx + endMarker.length
        }
        return if (pems.isEmpty()) null else pems.joinToString("\n")
    }

    internal fun parseStrictCertPemOrDer(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.contains("-----BEGIN")) {
            return parseStrictPemCerts(s)
        }
        val dec = decodeBase64BytesFlexible(s) ?: return null
        if (dec.isEmpty()) return null
        val asStr = String(dec, Charsets.UTF_8)
        return if (asStr.contains("-----BEGIN")) {
            parseStrictPemCerts(asStr)
        } else {
            parseConcatenatedDerCertsToPem(dec)
        }
    }

    private fun parseTrustTunnelDeepLinkPayload(rawPayload: String): TrustTunnelDeepLinkResult? {
        val cleanPayload = rawPayload.substringBefore('#')
        val data = decodeBase64BytesFlexible(cleanPayload) ?: return null
        if (data.isEmpty()) return null
        var hostname = ""
        val addresses = mutableListOf<String>()
        var customSni = ""
        var username = ""
        var password = ""
        var skipVerify = false
        var tlsCertPem = ""
        var upstreamQuic = false
        var displayName = ""
        var subUrl: String? = null
        var tlsFp = ""
        var pos = 0
        while (pos < data.size) {
            val (tag, next) = readQuicVarInt(data, pos) ?: return null
            val (length, valStart) = readQuicVarInt(data, next) ?: return null
            if (length < 0 || length > (data.size - valStart).toLong()) return null
            val lenInt = length.toInt()
            val valEnd = valStart + lenInt
            when (tag) {
                0x00L -> {
                    val (ver, endPos) = readQuicVarInt(data.copyOfRange(valStart, valEnd), 0) ?: return null
                    if (endPos != lenInt || ver > 2L) return null
                }
                0x01L -> hostname = String(data, valStart, lenInt, Charsets.UTF_8).trim()
                0x02L -> {
                    val addr = String(data, valStart, lenInt, Charsets.UTF_8).trim()
                    if (addr.isNotEmpty()) addresses += addr
                }
                0x03L -> customSni = String(data, valStart, lenInt, Charsets.UTF_8).trim()
                0x04L -> {
                    if (lenInt != 1) return null
                    val b = data[valStart].toInt() and 0xFF
                    if (b != 0 && b != 1) return null
                }
                0x05L -> username = String(data, valStart, lenInt, Charsets.UTF_8)
                0x06L -> password = String(data, valStart, lenInt, Charsets.UTF_8)
                0x07L -> {
                    if (lenInt != 1) return null
                    val b = data[valStart].toInt() and 0xFF
                    if (b != 0 && b != 1) return null
                    skipVerify = b == 1
                }
                0x08L -> {
                    val pemChain = parseConcatenatedDerCertsToPem(data.copyOfRange(valStart, valEnd)) ?: return null
                    tlsCertPem = pemChain
                }
                0x09L -> {
                    if (lenInt != 1) return null
                    when (data[valStart].toInt() and 0xFF) {
                        0x01 -> upstreamQuic = false
                        0x02 -> upstreamQuic = true
                        else -> return null
                    }
                }
                0x0AL -> {
                    if (lenInt != 1) return null
                    val b = data[valStart].toInt() and 0xFF
                    if (b != 0 && b != 1) return null
                }
                0x0CL -> displayName = String(data, valStart, lenInt, Charsets.UTF_8).trim()
                0x0EL -> {
                    val rawSub = String(data, valStart, lenInt, Charsets.UTF_8).trim()
                    if (!rawSub.startsWith("https://", ignoreCase = true)) return null
                    val uri = runCatching { URI(rawSub) }.getOrNull() ?: return null
                    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
                    subUrl = rawSub
                }
                0x10L -> {
                    if (lenInt != 1) return null
                    tlsFp = when (data[valStart].toInt() and 0xFF) {
                        0x00, 0x01 -> "chrome"
                        0x02 -> "safari"
                        0x03 -> "firefox"
                        0x04 -> "android"
                        0x05, 0x06 -> ""
                        else -> return null
                    }
                }
                else -> Unit // Ignore unknown tags for forward compatibility per TrustTunnel DEEP_LINK.md
            }
            pos = valEnd
        }
        val hasStatic = hostname.isNotEmpty() && addresses.isNotEmpty() && username.isNotEmpty() && password.isNotEmpty()
        if (!hasStatic && subUrl.isNullOrEmpty()) return null
        val proxy = if (hasStatic) {
            val firstAddr = addresses[0]
            var server = hostname
            var port = 443
            if (firstAddr.startsWith("[")) {
                val closeIdx = firstAddr.indexOf(']')
                if (closeIdx > 1) {
                    server = firstAddr.substring(1, closeIdx)
                    val rest = firstAddr.substring(closeIdx + 1)
                    if (rest.startsWith(":")) {
                        rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }?.let { port = it }
                    }
                }
            } else {
                val colonIdx = firstAddr.lastIndexOf(':')
                if (colonIdx > 0) {
                    val h = firstAddr.substring(0, colonIdx).trim()
                    val p = firstAddr.substring(colonIdx + 1).trim().toIntOrNull()
                    if (h.isNotEmpty()) server = h
                    if (p != null && p in 1..65535) port = p
                } else if (firstAddr.isNotEmpty()) {
                    server = firstAddr
                }
            }
            val name = displayName.ifBlank { hostname }.ifBlank { "TrustTunnel $server:$port" }
            ParsedProxy(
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
        } else {
            null
        }
        return TrustTunnelDeepLinkResult(proxy = proxy, subscriptionUrl = subUrl)
    }

    fun extractTrustTunnelSubscriptionUrl(rawLink: String): String? {
        val trimmed = rawLink.trim()
        if (!trimmed.startsWith("tt://?", ignoreCase = true)) return null
        return parseTrustTunnelDeepLinkPayload(trimmed.substring("tt://?".length))?.subscriptionUrl
    }

    private fun parseTrustTunnelDeepLink(rawPayload: String): ParsedProxy? {
        return parseTrustTunnelDeepLinkPayload(rawPayload)?.proxy
    }

    private fun parseTrustTunnel(link: String): ParsedProxy? {
        if (link.startsWith("tt://?", ignoreCase = true)) {
            return parseTrustTunnelDeepLink(link.substring("tt://?".length))
        }
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val user = percentDecode(uri.rawUserInfo.substringBefore(":"))
        val pass = if (uri.rawUserInfo.contains(":")) percentDecode(uri.rawUserInfo.substringAfter(":")) else ""
        val q = parseQuery(uri.rawQuery)
        val proto = q["protocol"]?.lowercase().orEmpty()
        val isQuic = isTruthy(q["quic"]) || proto == "http3" || proto == "h3"
        val ech = q["ech"]?.trim().orEmpty()
        val rawCert = (q["cert"]?.ifBlank { null } ?: q["certificate"])?.trim().orEmpty()
        val tlsCert = if (rawCert.isEmpty()) {
            ""
        } else {
            parseStrictCertPemOrDer(rawCert) ?: return null
        }
        val name = uri.fragment.ifBlank { "TrustTunnel $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.TRUSTTUNNEL,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                trustTunnelQuic = isQuic,
                trustTunnelHealthCheck = isTruthy(q["health_check"]) || isTruthy(q["health-check"]),
                congestionControl = q["congestion_control"]?.ifBlank { null } ?: q["cc"]?.ifBlank { null } ?: "bbr",
                tlsEnabled = true,
                sni = q["sni"]?.ifBlank { null } ?: host,
                alpn = splitCsv(q["alpn"]),
                tlsCertificate = tlsCert,
                utlsFingerprint = q["fp"]?.ifBlank { null } ?: q["fingerprint"].orEmpty(),
                allowInsecure = resolveAllowInsecure(q["allowInsecure"], q["insecure"], q["allow_insecure"], q["skip-cert-verify"]),
                echEnabled = ech.isNotEmpty(),
                echConfig = ech,
            ),
        )
    }

    private fun parseMasque(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 2408
        val q = parseQuery(uri.rawQuery)
        val priv = q["private_key"]?.ifBlank { null }
            ?: q["private-key"]?.ifBlank { null }
            ?: percentDecode(uri.rawUserInfo)
        val pub = q["public_key"]?.ifBlank { null } ?: q["public-key"].orEmpty()
        val addrs = splitCsv(q["address"]?.ifBlank { null } ?: q["local_address"])
            .ifEmpty { listOf("172.16.0.2/32") }
        val name = uri.fragment.ifBlank { "MASQUE $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.MASQUE,
                server = host,
                serverPort = port,
                masquePrivateKey = priv,
                masquePublicKey = pub,
                masqueLocalAddresses = addrs,
                masqueUri = q["uri"]?.ifBlank { null } ?: "https://cloudflareaccess.com",
                masqueMtu = q["mtu"]?.toIntOrNull()?.takeIf { it >= 1200 } ?: 1280,
                masqueNetwork = normalizeMasqueNetwork(q["network"]?.ifBlank { null } ?: q["transport"]),
                congestionControl = q["congestion_control"]?.ifBlank { null }
                    ?: q["congestion-controller"]?.ifBlank { null }
                    ?: q["congestion-control"]?.ifBlank { null }
                    ?: q["cc"]?.ifBlank { null }
                    ?: "bbr",
                tlsEnabled = true,
                sni = q["sni"]?.ifBlank { null } ?: q["servername"].orEmpty(),
                allowInsecure = resolveAllowInsecure(q["allowInsecure"], q["insecure"], q["allow_insecure"], q["skip-cert-verify"]),
            ),
        )
    }

    internal fun normalizeMasqueNetwork(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "h2", "http2" -> "h2"
        "h3", "http3", "quic" -> "h3"
        else -> ""
    }

    private fun parseOpenConnectLink(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val query = parseQuery(uri.rawQuery)
        return ParsedProxy(
            name = uri.fragment.ifBlank { "OpenConnect ${uri.host}" },
            config = ProxyConfig(
                protocol = ProxyProtocol.OPENCONNECT,
                server = uri.host,
                serverPort = uri.port.takeIf { it > 0 } ?: 443,
                username = percentDecode(uri.rawUserInfo.substringBefore(':')),
                password = percentDecode(uri.rawUserInfo.substringAfter(':', "")),
                ocPath = if (uri.rawPath == "/") "" else uri.rawPath,
                ocFlavor = query["flavor"] ?: "anyconnect",
                ocAuthGroup = query["auth_group"].orEmpty(),
                ocCookie = query["cookie"].orEmpty(),
                ocNoUdp = query["no_udp"] == "1",
                ocFingerprint = query["fingerprint"].orEmpty(),
                ocCa = query["ca"].orEmpty(),
                sni = query["sni"].orEmpty(),
                allowInsecure = query["insecure"] == "1",
            ),
        )
    }

    private fun parseOpenVpnLink(link: String): ParsedProxy? {
        val uri = parseUri(link) ?: return null
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 1194
        val userInfo = percentDecode(uri.rawUserInfo)
        val user = if (userInfo.contains(":")) userInfo.substringBefore(":") else userInfo
        val pass = if (userInfo.contains(":")) userInfo.substringAfter(":") else ""
        val q = parseQuery(uri.rawQuery)
        fun decPem(v: String?): String {
            val t = v?.trim().orEmpty()
            if (t.isEmpty()) return ""
            if (t.contains("-----BEGIN")) return t
            return decodeBase64Flexible(t)?.takeIf { it.isNotBlank() } ?: t
        }
        val wrapKey = decPem(q["tls_crypt"]?.ifBlank { null } ?: q["tls_auth"])
        val wrapType = q["tls_crypt_type"]?.ifBlank { null }
            ?: q["wrap_type"]?.ifBlank { null }
            ?: if (wrapKey.isNotEmpty()) {
                if (!q["tls_auth"].isNullOrBlank()) "tls_auth" else "tls_crypt"
            } else {
                ""
            }
        val name = uri.fragment.ifBlank { "OpenVPN $host:$port" }
        return ParsedProxy(
            name = name,
            config = ProxyConfig(
                protocol = ProxyProtocol.OPENVPN,
                server = host,
                serverPort = port,
                username = user,
                password = pass,
                ovpnMode = q["mode"]?.ifBlank { null } ?: "tls",
                ovpnNetwork = q["network"]?.ifBlank { null } ?: q["proto"]?.ifBlank { null } ?: "udp",
                sni = q["sni"].orEmpty(),
                allowInsecure = resolveAllowInsecure(q["allowInsecure"], q["insecure"], q["allow_insecure"], q["skip-cert-verify"]),
                ovpnCaCert = decPem(q["ca"]),
                ovpnPeerFingerprints = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprints(
                    splitCsv(q["peer_fingerprint"]?.ifBlank { null } ?: q["fingerprint"]),
                ),
                ovpnClientCert = decPem(q["cert"]),
                ovpnClientKey = decPem(q["key"]),
                ovpnStaticKey = decPem(q["static_key"]),
                ovpnTlsCryptType = wrapType,
                ovpnTlsCryptKey = wrapKey,
                ovpnKeyDirection = q["key_direction"].orEmpty(),
                ovpnCipher = q["cipher"].orEmpty(),
                ovpnDataCiphers = splitCsv(q["data_ciphers"]),
                ovpnAuth = q["auth"].orEmpty(),
                ovpnLocalAddresses = splitCsv(q["address"]),
                ovpnMtu = q["mtu"]?.toIntOrNull()?.takeIf { it >= 576 } ?: 0,
            ),
        )
    }

    fun exportLink(name: String, config: ProxyConfig): String {
        // Nodes with local detour references or local chain hops cannot round-trip faithfully
        // through standalone share URIs without silently altering proxy routing paths.
        if (config.protocol == ProxyProtocol.CHAIN || config.detourRef.isNotBlank()) {
            return ""
        }
        if (config.protocol == ProxyProtocol.CUSTOM) {
            return config.rawSingBoxJson
        }
        val link = exportLinkRaw(name, config).trim()
        if (link.isEmpty() || '\n' in link || '\r' in link) {
            return ""
        }
        val parsed = parseLine(link) ?: return ""
        return if (configsRoundTripEquivalent(config, parsed.config)) link else ""
    }

    private fun normalizeConfigForRoundTrip(c: ProxyConfig): ProxyConfig {
        val rawSrv = c.server.trim()
        val unwrappedSrv = if (rawSrv.startsWith("[") && rawSrv.endsWith("]") && rawSrv.length > 2) {
            rawSrv.substring(1, rawSrv.length - 1)
        } else {
            rawSrv
        }
        var server = unwrappedSrv.lowercase()
        var serverPort = c.serverPort
        var sni = c.sni.trim().lowercase()
        var transportHost = c.transportHost.trim().lowercase()
        var utlsFingerprint = c.utlsFingerprint.trim().lowercase()
        val transport = c.transport.trim().lowercase().ifEmpty { "tcp" }
        val isHttpFamily = transport in setOf("ws", "http", "h2", "httpupgrade", "xhttp")

        val cleanedHeaders = linkedMapOf<String, List<String>>()
        for ((k, vals) in c.transportHeaders) {
            val ck = k.trim().lowercase()
            if (ck.isEmpty()) continue
            val cleanVals = vals.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanVals.isEmpty()) continue
            if (ck == "host" && cleanVals.size == 1 && isHttpFamily) {
                val hv = cleanVals[0].lowercase()
                if (transportHost.isEmpty()) {
                    transportHost = hv
                    continue
                }
                if (transportHost == hv) {
                    continue
                }
            }
            cleanedHeaders[ck] = cleanVals
        }
        val sortedHeaders = cleanedHeaders.toSortedMap()

        var grpcServiceName = c.grpcServiceName.trim()
        var transportPath = c.transportPath.trim()
        if (transport == "grpc") {
            grpcServiceName = grpcServiceName.ifEmpty { transportPath }
            transportPath = ""
        } else if (isHttpFamily && transportPath.isEmpty()) {
            transportPath = "/"
        }

        val wsEarlyData = if (c.wsEarlyData > 0) c.wsEarlyData else 0
        val wsEarlyDataHeader = if (wsEarlyData > 0) {
            c.wsEarlyDataHeader.trim().lowercase().ifEmpty { "sec-websocket-protocol" }
        } else {
            ""
        }

        var alpn = c.alpn.map { it.trim() }.filter { it.isNotEmpty() }
        val muxProtocol = if (c.muxEnabled) c.muxProtocol.trim().lowercase().ifEmpty { "h2mux" } else ""
        val muxMaxConnections = if (c.muxEnabled) c.muxMaxConnections else 0
        val muxMinStreams = if (c.muxEnabled) c.muxMinStreams else 0
        val muxMaxStreams = if (c.muxEnabled) c.muxMaxStreams else 0
        val muxPadding = if (c.muxEnabled) c.muxPadding else false

        var echEnabled = c.echEnabled
        var echConfig = if (c.echEnabled) c.echConfig else ""
        var realityEnabled = c.realityEnabled
        var realityPublicKey = c.realityPublicKey
        var realityShortId = c.realityShortId
        var allowInsecure = c.allowInsecure
        var tlsCertificate = c.tlsCertificate
        var tlsEnabled = c.tlsEnabled || realityEnabled || c.protocol in setOf(
            ProxyProtocol.TROJAN,
            ProxyProtocol.HYSTERIA2,
            ProxyProtocol.HYSTERIA,
            ProxyProtocol.TUIC,
            ProxyProtocol.ANYTLS,
            ProxyProtocol.SHADOWTLS,
            ProxyProtocol.NAIVE,
            ProxyProtocol.JUICITY,
            ProxyProtocol.TRUSTTUNNEL,
            ProxyProtocol.MASQUE,
            ProxyProtocol.OPENCONNECT,
        )

        var method = ""
        var plugin = ""
        var pluginOpts = ""
        var ssUotVersion = 0
        var ssrProtocol = c.ssrProtocol
        var ssrObfs = c.ssrObfs
        when (c.protocol) {
            ProxyProtocol.SHADOWSOCKS -> {
                method = SubscriptionCompat.cipher(c.method)
                plugin = SubscriptionCompat.plugin(c.plugin)
                pluginOpts = if (plugin.isNotEmpty()) SubscriptionCompat.pluginOptions(plugin, c.pluginOpts) else ""
                ssUotVersion = c.ssUotVersion
                // Shadowsocks outbounds in sing-box do not read top-level TLS/uTLS fields
                // (e.g. restls carries client-fingerprint inside plugin_opts).
                tlsEnabled = false
                sni = ""
                utlsFingerprint = ""
                alpn = emptyList()
                allowInsecure = false
                tlsCertificate = ""
                echEnabled = false
                echConfig = ""
                realityEnabled = false
                realityPublicKey = ""
                realityShortId = ""
            }
            ProxyProtocol.SHADOWSOCKSR -> {
                method = c.method.trim().lowercase().ifEmpty { "aes-256-cfb" }
                ssrProtocol = c.ssrProtocol.trim().ifEmpty { "origin" }
                ssrObfs = c.ssrObfs.trim().ifEmpty { "plain" }
            }
            else -> Unit
        }

        var realmUrl = c.realmUrl
        var obfsType = c.obfsType
        var obfsPassword = c.obfsPassword
        var upMbps = c.upMbps
        var downMbps = c.downMbps
        if (c.protocol == ProxyProtocol.HYSTERIA2) {
            if (realmUrl.isNotBlank()) {
                val norm = SingBoxConfigBuilder.normalizeRealmUrl(realmUrl)
                if (norm != null) {
                    realmUrl = if (norm.path.trim('/').isEmpty()) "${norm.scheme}://${norm.authority}" else norm.url
                    server = norm.host.lowercase()
                    serverPort = norm.port
                }
            }
            obfsType = SubscriptionCompat.hysteria2Obfs(obfsType)
            if (obfsType.isEmpty()) {
                obfsPassword = ""
            }
        }
        if (c.protocol == ProxyProtocol.HYSTERIA) {
            if (upMbps <= 0) upMbps = 50
            if (downMbps <= 0) downMbps = 100
            obfsType = if (obfsPassword.isNotBlank()) "xplus" else ""
        }
        if (c.protocol in setOf(ProxyProtocol.NAIVE, ProxyProtocol.JUICITY, ProxyProtocol.TRUSTTUNNEL, ProxyProtocol.MASQUE)) {
            if (sni == server) sni = ""
        }

        val protocolVersion = when (c.protocol) {
            ProxyProtocol.SHADOWTLS -> c.protocolVersion.takeIf { it in 1..3 } ?: 3
            ProxyProtocol.SNELL -> if (c.protocolVersion == 6) 6 else 4
            else -> c.protocolVersion
        }
        val username = if (c.protocol == ProxyProtocol.SSH) c.username.ifBlank { "root" } else c.username
        val mieruTransport = if (c.protocol == ProxyProtocol.MIERU) c.mieruTransport.trim().uppercase().ifEmpty { "TCP" } else c.mieruTransport
        val mieruMtu = if (c.protocol == ProxyProtocol.MIERU && c.mieruMtu < 576) 0 else c.mieruMtu
        val ovpnPeerFingerprints = if (c.protocol == ProxyProtocol.OPENVPN) {
            SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprints(c.ovpnPeerFingerprints)
        } else {
            c.ovpnPeerFingerprints
        }
        val ovpnMode = if (c.protocol == ProxyProtocol.OPENVPN) c.ovpnMode.trim().lowercase() else c.ovpnMode
        val ovpnNetwork = if (c.protocol == ProxyProtocol.OPENVPN) c.ovpnNetwork.trim().lowercase() else c.ovpnNetwork
        val ovpnMtu = if (c.protocol == ProxyProtocol.OPENVPN && c.ovpnMtu < 576) 0 else c.ovpnMtu
        val ocFlavor = if (c.protocol == ProxyProtocol.OPENCONNECT) c.ocFlavor.trim().lowercase().ifEmpty { "anyconnect" } else c.ocFlavor
        val ocPath = if (c.protocol == ProxyProtocol.OPENCONNECT) c.ocPath.trim().trimStart('/') else c.ocPath

        val security = if (c.protocol == ProxyProtocol.VMESS) c.security.trim().lowercase().ifEmpty { "auto" } else ""
        val alterId = if (c.protocol == ProxyProtocol.VMESS) c.alterId else 0
        val vlessEncryption = if (c.protocol == ProxyProtocol.VLESS) c.vlessEncryption.trim().lowercase().ifEmpty { "none" } else ""
        val flow = if (c.protocol == ProxyProtocol.VLESS) {
            val f = c.flow.trim()
            if (f.startsWith("xtls-rprx-vision")) "xtls-rprx-vision" else f
        } else {
            ""
        }
        val packetEncoding = if (c.protocol == ProxyProtocol.VLESS || c.protocol == ProxyProtocol.VMESS) {
            c.packetEncoding.trim().lowercase().ifEmpty { "xudp" }
        } else {
            ""
        }
        val socksVersion = if (c.protocol == ProxyProtocol.SOCKS5) {
            c.socksVersion.trim().lowercase().ifEmpty { "5" }
        } else {
            ""
        }
        val congestionControl = when (c.protocol) {
            ProxyProtocol.TUIC -> c.congestionControl.trim().lowercase().ifEmpty { "bbr" }
            ProxyProtocol.JUICITY, ProxyProtocol.TRUSTTUNNEL, ProxyProtocol.MASQUE -> c.congestionControl.trim().lowercase()
            else -> ""
        }
        val udpRelayMode = if (c.protocol == ProxyProtocol.TUIC) c.udpRelayMode.trim().lowercase().ifEmpty { "native" } else ""
        val zeroRttHandshake = if (c.protocol == ProxyProtocol.TUIC) c.zeroRttHandshake else false

        val wgPrivateKey = if (c.protocol == ProxyProtocol.WIREGUARD) c.wgPrivateKey else ""
        val wgPeerPublicKey = if (c.protocol == ProxyProtocol.WIREGUARD) c.wgPeerPublicKey else ""
        val wgPreSharedKey = if (c.protocol == ProxyProtocol.WIREGUARD) c.wgPreSharedKey else ""
        val wgLocalAddresses = if (c.protocol == ProxyProtocol.WIREGUARD) {
            c.wgLocalAddresses.ifEmpty { listOf("10.0.0.2/32") }
        } else {
            emptyList()
        }
        val wgReserved = if (c.protocol == ProxyProtocol.WIREGUARD) c.wgReserved else emptyList()
        val wgMtu = if (c.protocol == ProxyProtocol.WIREGUARD) (if (c.wgMtu > 0) c.wgMtu else 1280) else 0
        val wgAmnezia = if (c.protocol == ProxyProtocol.WIREGUARD) c.wgAmnezia.toSortedMap() else emptyMap()

        val naiveQuic = if (c.protocol == ProxyProtocol.NAIVE) c.naiveQuic else false
        val naiveUot = if (c.protocol == ProxyProtocol.NAIVE) c.naiveUot else false
        val naiveInsecureConcurrency = if (c.protocol == ProxyProtocol.NAIVE) c.naiveInsecureConcurrency else 0
        val masquePrivateKey = if (c.protocol == ProxyProtocol.MASQUE) c.masquePrivateKey else ""
        val masquePublicKey = if (c.protocol == ProxyProtocol.MASQUE) c.masquePublicKey else ""
        val masqueLocalAddresses = if (c.protocol == ProxyProtocol.MASQUE) c.masqueLocalAddresses else emptyList()
        val masqueUri = if (c.protocol == ProxyProtocol.MASQUE) c.masqueUri else ""
        val masqueMtu = if (c.protocol == ProxyProtocol.MASQUE) c.masqueMtu else 0
        val masqueNetwork = if (c.protocol == ProxyProtocol.MASQUE) normalizeMasqueNetwork(c.masqueNetwork) else ""

        return c.copy(
            server = server,
            serverPort = serverPort,
            username = username,
            method = method,
            alterId = alterId,
            security = security,
            flow = flow,
            packetEncoding = packetEncoding,
            plugin = plugin,
            pluginOpts = pluginOpts,
            ssUotVersion = ssUotVersion,
            transport = transport,
            transportHeaders = sortedHeaders,
            transportPath = transportPath,
            transportHost = transportHost,
            grpcServiceName = grpcServiceName,
            vlessEncryption = vlessEncryption,
            wsEarlyData = wsEarlyData,
            wsEarlyDataHeader = wsEarlyDataHeader,
            wgAmnezia = wgAmnezia,
            realmUrl = realmUrl,
            ocFlavor = ocFlavor,
            ocPath = ocPath,
            tlsEnabled = tlsEnabled,
            sni = sni,
            alpn = alpn,
            allowInsecure = allowInsecure,
            tlsCertificate = tlsCertificate,
            utlsFingerprint = utlsFingerprint,
            realityEnabled = realityEnabled,
            realityPublicKey = realityPublicKey,
            realityShortId = realityShortId,
            echEnabled = echEnabled,
            echConfig = echConfig,
            muxProtocol = muxProtocol,
            muxMaxConnections = muxMaxConnections,
            muxMinStreams = muxMinStreams,
            muxMaxStreams = muxMaxStreams,
            muxPadding = muxPadding,
            naiveQuic = naiveQuic,
            naiveUot = naiveUot,
            naiveUotVersion = if (naiveUot && c.naiveUotVersion == 1) 1 else 0,
            naiveInsecureConcurrency = naiveInsecureConcurrency,
            socksVersion = socksVersion,
            upMbps = upMbps,
            downMbps = downMbps,
            obfsType = obfsType,
            obfsPassword = obfsPassword,
            protocolVersion = protocolVersion,
            congestionControl = congestionControl,
            udpRelayMode = udpRelayMode,
            zeroRttHandshake = zeroRttHandshake,
            wgPrivateKey = wgPrivateKey,
            wgPeerPublicKey = wgPeerPublicKey,
            wgPreSharedKey = wgPreSharedKey,
            wgLocalAddresses = wgLocalAddresses,
            wgReserved = wgReserved,
            wgMtu = wgMtu,
            ssrProtocol = ssrProtocol,
            ssrObfs = ssrObfs,
            mieruTransport = mieruTransport,
            mieruMtu = mieruMtu,
            ovpnMode = ovpnMode,
            ovpnNetwork = ovpnNetwork,
            ovpnPeerFingerprints = ovpnPeerFingerprints,
            ovpnMtu = ovpnMtu,
            masquePrivateKey = masquePrivateKey,
            masquePublicKey = masquePublicKey,
            masqueLocalAddresses = masqueLocalAddresses,
            masqueUri = masqueUri,
            masqueMtu = masqueMtu,
            masqueNetwork = masqueNetwork,
            rawSingBoxJson = "",
            sourceProvider = "",
            sourceName = "",
        )
    }

    private fun configsRoundTripEquivalent(orig: ProxyConfig, reparsed: ProxyConfig): Boolean =
        normalizeConfigForRoundTrip(orig) == normalizeConfigForRoundTrip(reparsed)

    private fun exportLinkRaw(name: String, config: ProxyConfig): String {
        val frag = encodeUrl(name)
        val host = if (config.server.contains(":")) "[${config.server}]" else config.server
        return when (config.protocol) {
            ProxyProtocol.VLESS -> {
                val params = linkedMapOf<String, String>()
                params["encryption"] = config.vlessEncryption.ifBlank { "none" }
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
                if (config.transport == "ws" && config.wsEarlyData > 0) {
                    params["ed"] = config.wsEarlyData.toString()
                    params["eh"] = config.wsEarlyDataHeader
                }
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
                    if (config.transport == "ws" && config.wsEarlyData > 0) {
                        append(""","ed":${config.wsEarlyData},"eh":"${escapeJson(config.wsEarlyDataHeader)}"""")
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
                val method = SubscriptionCompat.cipher(config.method)
                val userInfo = if (method.startsWith("2022-")) {
                    "$method:${encodeUrl(config.password)}"
                } else {
                    Base64.getUrlEncoder().withoutPadding()
                        .encodeToString("$method:${config.password}".toByteArray(Charsets.UTF_8))
                }
                val plugin = SubscriptionCompat.plugin(config.plugin)
                val query = if (plugin.isEmpty()) "" else {
                    val options = SubscriptionCompat.pluginOptions(plugin, config.pluginOpts)
                        .takeIf { it.isNotEmpty() }?.let { ";$it" }.orEmpty()
                    "/?plugin=" + encodeUrl(plugin + options)
                }
                "ss://$userInfo@$host:${config.serverPort}$query#$frag"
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
                if (config.transport == "ws" && config.wsEarlyData > 0) {
                    params["ed"] = config.wsEarlyData.toString()
                    params["eh"] = config.wsEarlyDataHeader
                }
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
                if (config.alpn.isNotEmpty()) params["alpn"] = config.alpn.joinToString(",")
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                if (config.obfsType.isNotBlank()) {
                    params["obfs"] = config.obfsType
                    params["obfs-password"] = config.obfsPassword
                }
                if (config.realmUrl.isNotBlank()) {
                    val norm = SingBoxConfigBuilder.normalizeRealmUrl(config.realmUrl)
                    if (norm == null || norm.path.trim('/').isNotEmpty() || config.realmId.isBlank()) {
                        return ""
                    }
                    val scheme = if (norm.scheme == "http") "hysteria2+realm+http" else "hysteria2+realm"
                    params["auth"] = config.password
                    if (config.realmIpVersion > 0) params["ip_version"] = config.realmIpVersion.toString()
                    val stun = config.realmStun.joinToString("") { "&stun=${encodeUrl(it)}" }
                    return "$scheme://${encodeUrl(config.realmToken)}@${norm.authority}/" +
                        "${encodeUrl(config.realmId)}?${buildQuery(params)}$stun#$frag"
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
                if (config.wgAmnezia.isNotEmpty()) {
                    params["amnezia"] = JsonObject(config.wgAmnezia.mapValues { JsonPrimitive(it.value) }).toString()
                }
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
                else if (config.naiveUotVersion == 1) params["uot-version"] = "1"
                if (config.naiveInsecureConcurrency > 0) params["insecure-concurrency"] = config.naiveInsecureConcurrency.toString()
                if (config.echEnabled && config.echConfig.isNotBlank()) params["ech"] = config.echConfig
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "$scheme://$auth$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.SHADOWSOCKSR -> {
                fun b64u(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
                val core = buildString {
                    append("${config.server}:${config.serverPort}:")
                    append("${config.ssrProtocol.ifBlank { "origin" }}:")
                    append("${config.method.ifBlank { "aes-256-cfb" }}:")
                    append("${config.ssrObfs.ifBlank { "plain" }}:")
                    append(b64u(config.password))
                    val qp = mutableListOf<String>()
                    if (config.ssrObfsParam.isNotBlank()) qp += "obfsparam=${b64u(config.ssrObfsParam)}"
                    if (config.ssrProtocolParam.isNotBlank()) qp += "protoparam=${b64u(config.ssrProtocolParam)}"
                    if (name.isNotBlank()) qp += "remarks=${b64u(name)}"
                    if (qp.isNotEmpty()) append("/?${qp.joinToString("&")}")
                }
                "ssr://${b64u(core)}"
            }
            ProxyProtocol.JUICITY -> {
                val params = linkedMapOf<String, String>()
                if (config.congestionControl.isNotBlank()) params["congestion_control"] = config.congestionControl
                if (config.sni.isNotBlank() && config.sni != config.server) params["sni"] = config.sni
                if (config.allowInsecure) params["allow_insecure"] = "1"
                if (config.juicityPinnedCertSha256.isNotBlank()) params["pinned_certchain_sha256"] = config.juicityPinnedCertSha256
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "juicity://${encodeUrl(config.uuid)}:${encodeUrl(config.password)}@$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.MIERU -> {
                if (config.mieruDialerHost.isNotBlank() || config.mieruDialerProtocol.isNotBlank()) {
                    return encodeMieruProtobufLink(name, config)
                }
                val params = linkedMapOf<String, String>()
                params["profile"] = name.trim().ifBlank { "default" }
                params["port"] = config.mieruPortRange.ifBlank { config.serverPort.toString() }
                params["protocol"] = config.mieruTransport.ifBlank { "TCP" }.uppercase()
                if (config.mieruMultiplexing.isNotBlank()) params["multiplexing"] = config.mieruMultiplexing
                if (config.mieruHandshakeMode.isNotBlank()) params["handshake-mode"] = config.mieruHandshakeMode
                if (config.mieruTrafficPattern.isNotBlank()) params["traffic-pattern"] = config.mieruTrafficPattern
                if (config.mieruMtu > 0) params["mtu"] = config.mieruMtu.toString()
                "mierus://${encodeUrl(config.username)}:${encodeUrl(config.password)}@$host?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.TRUSTTUNNEL -> {
                val auth = if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    "${encodeUrl(config.username)}:${encodeUrl(config.password)}@"
                } else {
                    ""
                }
                val params = linkedMapOf<String, String>()
                if (config.trustTunnelQuic) {
                    params["quic"] = "1"
                    if (config.congestionControl.isNotBlank()) params["cc"] = config.congestionControl
                }
                if (config.trustTunnelHealthCheck) params["health_check"] = "1"
                if (config.sni.isNotBlank() && config.sni != config.server) params["sni"] = config.sni
                if (config.utlsFingerprint.isNotBlank()) params["fp"] = config.utlsFingerprint
                if (config.allowInsecure) params["insecure"] = "1"
                if (config.tlsCertificate.isNotBlank()) {
                    params["cert"] = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(config.tlsCertificate.trim().toByteArray(Charsets.UTF_8))
                }
                if (config.echEnabled && config.echConfig.isNotBlank()) params["ech"] = config.echConfig
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "trusttunnel://$auth$host:${config.serverPort}$qs#$frag"
            }
            ProxyProtocol.MASQUE -> {
                val params = linkedMapOf<String, String>()
                if (config.masquePrivateKey.isNotBlank()) params["private_key"] = config.masquePrivateKey
                if (config.masquePublicKey.isNotBlank()) params["public_key"] = config.masquePublicKey
                if (config.masqueLocalAddresses.isNotEmpty()) params["address"] = config.masqueLocalAddresses.joinToString(",")
                if (config.masqueUri.isNotBlank()) params["uri"] = config.masqueUri
                if (config.masqueMtu > 0) params["mtu"] = config.masqueMtu.toString()
                val masqueNet = normalizeMasqueNetwork(config.masqueNetwork)
                if (masqueNet.isNotEmpty()) params["network"] = masqueNet
                if (config.congestionControl.isNotBlank()) params["cc"] = config.congestionControl
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                "masque://$host:${config.serverPort}?${buildQuery(params)}#$frag"
            }
            ProxyProtocol.OPENCONNECT -> {
                if (config.ocKey.isNotBlank() || config.ocCertificate.isNotBlank() || config.ocCookie.isNotBlank()) return ""
                val params = linkedMapOf("flavor" to config.ocFlavor.ifBlank { "anyconnect" })
                if (config.ocAuthGroup.isNotBlank()) params["auth_group"] = config.ocAuthGroup
                if (config.ocNoUdp) params["no_udp"] = "1"
                if (config.ocFingerprint.isNotBlank()) params["fingerprint"] = config.ocFingerprint
                if (config.ocCa.isNotBlank()) params["ca"] = config.ocCa
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                val auth = if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    "${encodeUrl(config.username)}:${encodeUrl(config.password)}@"
                } else {
                    ""
                }
                val trimmedPath = config.ocPath.trimStart('/')
                val path = if (trimmedPath.isNotEmpty()) "/$trimmedPath" else ""
                val qs = buildQuery(params).let { if (it.isNotEmpty()) "?$it" else "" }
                "openconnect://$auth$host:${config.serverPort}$path$qs#$frag"
            }
            ProxyProtocol.OPENVPN -> {
                fun b64u(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
                val auth = if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    "${encodeUrl(config.username)}:${encodeUrl(config.password)}@"
                } else {
                    ""
                }
                val params = linkedMapOf<String, String>()
                if (config.ovpnMode.isNotBlank()) params["mode"] = config.ovpnMode
                if (config.ovpnNetwork.isNotBlank()) params["network"] = config.ovpnNetwork
                if (config.sni.isNotBlank()) params["sni"] = config.sni
                if (config.allowInsecure) params["insecure"] = "1"
                if (config.ovpnCaCert.isNotBlank()) params["ca"] = b64u(config.ovpnCaCert)
                val normFps = SingBoxConfigBuilder.normalizeOpenVpnPeerFingerprints(config.ovpnPeerFingerprints)
                if (normFps.isNotEmpty()) params["peer_fingerprint"] = normFps.joinToString(",")
                if (config.ovpnClientCert.isNotBlank()) params["cert"] = b64u(config.ovpnClientCert)
                if (config.ovpnClientKey.isNotBlank()) params["key"] = b64u(config.ovpnClientKey)
                if (config.ovpnStaticKey.isNotBlank()) params["static_key"] = b64u(config.ovpnStaticKey)
                if (config.ovpnTlsCryptType.isNotBlank()) params["tls_crypt_type"] = config.ovpnTlsCryptType
                if (config.ovpnTlsCryptKey.isNotBlank()) params["tls_crypt"] = b64u(config.ovpnTlsCryptKey)
                if (config.ovpnKeyDirection.isNotBlank()) params["key_direction"] = config.ovpnKeyDirection
                if (config.ovpnCipher.isNotBlank()) params["cipher"] = config.ovpnCipher
                if (config.ovpnDataCiphers.isNotEmpty()) params["data_ciphers"] = config.ovpnDataCiphers.joinToString(",")
                if (config.ovpnAuth.isNotBlank()) params["auth"] = config.ovpnAuth
                if (config.ovpnLocalAddresses.isNotEmpty()) params["address"] = config.ovpnLocalAddresses.joinToString(",")
                if (config.ovpnMtu > 0) params["mtu"] = config.ovpnMtu.toString()
                "openvpn://$auth$host:${config.serverPort}?${buildQuery(params)}#$frag"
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
            ProxyProtocol.CHAIN -> ""
            ProxyProtocol.CUSTOM -> config.rawSingBoxJson
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else percentDecode(pair.substring(0, idx)) to percentDecode(pair.substring(idx + 1))
        }.toMap()
    }

    private fun parseQueryMulti(rawQuery: String?): Map<String, List<String>> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = linkedMapOf<String, MutableList<String>>()
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = percentDecode(pair.substring(0, idx))
            val v = percentDecode(pair.substring(idx + 1))
            out.getOrPut(k) { mutableListOf() }.add(v)
        }
        return out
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
        val rawPath: String,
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
            rawPath = hostPortAndPath.removePrefix(authorityHostPort),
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
