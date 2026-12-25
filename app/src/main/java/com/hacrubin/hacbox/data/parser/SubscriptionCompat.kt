package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.service.CoreBridge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Normalize subscription transports, plugin options and UDP settings before node selection. */
internal object SubscriptionCompat {
    private val supportedTransports = setOf("tcp", "ws", "grpc", "http", "httpupgrade", "quic", "xhttp")
    private val realityKey = Regex("[A-Za-z0-9_-]{43}")
    private val realityShortId = Regex("(?:[0-9a-fA-F]{2}){0,8}")

    fun hysteria2Obfs(value: String): String = when (val name = value.trim().lowercase()) {
        "", "none" -> ""
        else -> name
    }

    fun transport(value: String): String = when (val name = value.trim().lowercase()) {
        "", "none", "raw" -> "tcp"
        "websocket" -> "ws"
        "gun" -> "grpc"
        "h2" -> "http"
        "splithttp" -> "xhttp"
        else -> name
    }

    // Android uses the exact same node checks as desktop and the topology compiler.
    // Standalone JVM consumers of the parser may not have a native core to load.
    fun canSelect(config: ProxyConfig): Boolean = try {
        CoreBridge.isCompatibleProxy(config)
    } catch (err: LinkageError) {
        if (System.getProperty("java.vm.name") == "Dalvik") throw err
        canSelectWithoutCore(config)
    }

    private fun canSelectWithoutCore(config: ProxyConfig): Boolean = when (config.protocol) {
        ProxyProtocol.SHADOWSOCKS -> validPlugin(config) && config.ssUotVersion in 0..2 && validShadowsocksKey(config)
        ProxyProtocol.HYSTERIA2 -> {
            val obfs = hysteria2Obfs(config.obfsType)
            obfs.isEmpty() || (obfs in setOf("salamander", "gecko") && config.obfsPassword.isNotEmpty())
        }
        ProxyProtocol.TUIC -> runCatching { java.util.UUID.fromString(config.uuid) }.isSuccess
        ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.TROJAN ->
            transport(config.transport) in supportedTransports && (!config.realityEnabled ||
                (realityKey.matches(config.realityPublicKey) && realityShortId.matches(config.realityShortId)))
        else -> true
    }

    private fun validPlugin(config: ProxyConfig): Boolean {
        val name = plugin(config.plugin)
        when (name) {
            "", "v2ray-plugin" -> return true
            "obfs-local" -> return config.plugin != "obfs" || config.pluginOpts.isNotBlank()
            "shadow-tls", "gost-plugin", "restls" -> Unit
            else -> return false
        }
        val args = parseOptions(config.pluginOpts) ?: return false
        if (listOf("unsupported-options", "certificate", "private-key", "ech-opts").any { it in args }) {
            return false
        }
        val pin = args["fingerprint"]?.replace(":", "")
        if (pin != null && (pin.length != 64 || pin.any { it.digitToIntOrNull(16) == null })) return false
        if (name == "gost-plugin") {
            val secure = args["tls"]?.lowercase() in listOf("true", "yes", "on", "1", "t")
            if (!secure && (pin != null || "name-cert-verify" in args)) return false
            return args["mode"]?.lowercase() in listOf(null, "ws", "websocket")
        }
        if (args["host"].isNullOrBlank()) return false
        if (name == "shadow-tls") {
            val version = args["version"] ?: "2"
            return version == "1" || (version in listOf("2", "3") && !args["password"].isNullOrEmpty())
        }
        return !args["password"].isNullOrEmpty() && args["version-hint"]?.lowercase() in listOf(null, "tls12", "tls13")
    }

    // SIP003 permits escaped semicolons inside passwords, paths and headers.
    private fun parseOptions(raw: String): Map<String, String>? {
        val result = mutableMapOf<String, String>()
        val field = StringBuilder()
        var escaped = false
        for (ch in raw + ";") {
            when {
                escaped -> {
                    field.append(ch)
                    escaped = false
                }
                ch == '\\' -> escaped = true
                ch != ';' -> field.append(ch)
                field.isNotEmpty() -> {
                    val part = field.toString()
                    result.putIfAbsent(part.substringBefore('='), part.substringAfter('=', "1"))
                    field.clear()
                }
            }
        }
        return result.takeIf { field.isEmpty() }
    }

    private fun validShadowsocksKey(config: ProxyConfig): Boolean {
        val length = when (cipher(config.method)) {
            "2022-blake3-aes-128-gcm" -> 16
            "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305" -> 32
            else -> return true
        }
        return config.password.split(':').all { key ->
            runCatching { java.util.Base64.getDecoder().decode(key).size == length }.getOrDefault(false)
        }
    }

    fun cipher(value: String): String = when (val name = value.trim().lowercase()) {
        "" -> "aes-256-gcm"
        "dummy" -> "none"
        "chacha20-poly1305" -> "chacha20-ietf-poly1305"
        else -> name
    }

    fun plugin(value: String): String = when (val name = value.trim().lowercase()) {
        "obfs", "simple-obfs" -> "obfs-local"
        "shadowtls" -> "shadow-tls"
        else -> name
    }

    private fun muxValue(value: String): String = when (value.lowercase()) {
        "true", "yes", "on" -> "8"
        "false", "no", "off" -> "0"
        else -> value
    }

    fun pluginOptions(name: String, value: String): String {
        if (name != "v2ray-plugin" || "mux=" !in value) return value
        return buildString {
            var start = 0
            var escaped = false
            for (i in 0..value.length) {
                if (i < value.length && (value[i] != ';' || escaped)) {
                    escaped = !escaped && value[i] == '\\'
                    continue
                }
                val part = value.substring(start, i)
                if (part.startsWith("mux=")) append("mux=" + muxValue(part.substring(4))) else append(part)
                if (i < value.length) append(';')
                start = i + 1
            }
        }
    }

    fun clashOptions(plugin: String, raw: Any?, clientFingerprint: String = ""): String {
        if (raw !is Map<*, *>) return pluginOptions(plugin, raw?.toString()?.trim().orEmpty())
        fun field(key: String) = raw[key]?.toString()?.trim().orEmpty()
        return buildList {
            fun option(key: String, value: String) {
                if (value.isEmpty()) return
                val escaped = buildString {
                    value.forEach { ch ->
                        if (ch in "\\;=:") append('\\')
                        append(ch)
                    }
                }
                add("$key=$escaped")
            }
            when (plugin) {
                "shadow-tls", "gost-plugin", "restls" -> {
                    option("host", field("host"))
                    for (key in listOf("skip-cert-verify", "fingerprint", "name-cert-verify")) {
                        option(key, field(key))
                    }
                    if (listOf("certificate", "private-key", "ech-opts").any { raw[it] != null }) {
                        option("unsupported-options", "1")
                    }
                    if (plugin == "gost-plugin") {
                        for (key in listOf("mode", "tls", "path", "mux")) option(key, field(key))
                        val headers = raw["headers"]
                        if (headers is Map<*, *>) {
                            val encoded = buildJsonObject {
                                headers.entries.sortedBy { it.key.toString() }.forEach { (key, value) ->
                                    put(key.toString(), value?.toString().orEmpty())
                                }
                            }
                            option("headers", encoded.toString())
                        } else if (headers != null) {
                            option("unsupported-options", "1")
                        }
                    } else {
                        option("password", raw["password"]?.toString().orEmpty())
                        option("client-fingerprint", field("client-fingerprint").ifBlank { clientFingerprint })
                        if (plugin == "shadow-tls") {
                            option("version", field("version"))
                            val alpn = raw["alpn"]
                            if (alpn != null) {
                                val protocols = if (alpn is List<*>) {
                                    alpn.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }.joinToString(",")
                                } else {
                                    alpn.toString().trim()
                                }
                                if (protocols.isEmpty()) add("alpn=") else option("alpn", protocols)
                            }
                        } else {
                            for (key in listOf("version-hint", "restls-script", "force-tls12")) option(key, field(key))
                        }
                    }
                }
                "obfs-local" -> {
                    option("obfs", field("mode").ifBlank { field("obfs") }.lowercase())
                    option("obfs-host", field("host").ifBlank { field("obfs-host") })
                }
                "v2ray-plugin" -> {
                    val mode = field("mode").lowercase()
                    option("mode", if (mode == "ws") "websocket" else mode)
                    if (field("tls").lowercase() in listOf("true", "yes", "1", "on")) add("tls")
                    option("host", field("host"))
                    option("path", field("path"))
                    option("mux", muxValue(field("mux")))
                }
            }
        }.joinToString(";")
    }

    fun JsonObject.hopInterval(): String {
        val min = (get("hop_interval") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val max = (get("hop_interval_max") as? JsonPrimitive)?.contentOrNull.orEmpty()
        return if (min.isNotEmpty() && max.isNotEmpty()) "$min-$max" else min
    }

    fun uotVersion(ob: JsonObject): Int {
        val value = ob["udp_over_tcp"]
        if (value is JsonPrimitive && value.booleanOrNull == true) return 2
        if (value !is JsonObject || (value["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return 0
        return (value["version"] as? JsonPrimitive)?.intOrNull?.takeIf { it != 0 } ?: 2
    }
}
