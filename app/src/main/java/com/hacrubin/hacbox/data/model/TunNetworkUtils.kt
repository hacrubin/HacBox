package com.hacrubin.hacbox.data.model

import java.math.BigInteger

/**
 * Pure-Kotlin CIDR parsing, validation, TUN address resolution, and prefix carving utilities.
 * Keeps Android VPN route exclusion safe by always carving out the active TUN subnet,
 * FakeIP pools, and (when enabled) Tailscale CGNAT/ULA ranges.
 */
object TunNetworkUtils {
    const val DEFAULT_TUN_INET4 = "172.19.0.1/30"
    const val DEFAULT_TUN_INET6 = "fdfe:dcba:9876::1/126"

    const val DEFAULT_BYPASS_LAN_CIDRS =
        "10.0.0.0/8, 100.64.0.0/10, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, " +
            "224.0.0.0/4, 240.0.0.0/4, fe80::/10, ff00::/8"

    private const val FAKE_IP_V4_CIDR = "198.18.0.0/15"
    private const val FAKE_IP_V6_CIDR = "fc00::/18"
    private const val TAILSCALE_V4_CIDR = "100.64.0.0/10"
    private const val TAILSCALE_V6_CIDR = "fd7a:115c:a1e0::/48"

    private val IPV6_MAX = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    data class Ipv4Prefix(
        val network: Long, // unsigned 32-bit value stored in lower 32 bits
        val prefixLen: Int,
    ) {
        val addressText: String get() = formatIpv4(network)
        val cidrText: String get() = "$addressText/$prefixLen"
    }

    data class Ipv6Prefix(
        val network: BigInteger, // unsigned 128-bit value in [0, 2^128 - 1]
        val prefixLen: Int,
    ) {
        val addressBytes: ByteArray get() = bigIntToIpv6Bytes(network)
        val addressText: String get() = formatIpv6Compressed(addressBytes)
        val cidrText: String get() = "$addressText/$prefixLen"
    }

    data class TunAddressV4(
        val hostAddress: String,
        val prefixLen: Int,
        val dnsServer: String,
        val networkPrefix: Ipv4Prefix,
    ) {
        val cidr: String get() = "$hostAddress/$prefixLen"
    }

    data class TunAddressV6(
        val hostAddress: String,
        val prefixLen: Int,
        val dnsServer: String,
        val networkPrefix: Ipv6Prefix,
    ) {
        val cidr: String get() = "$hostAddress/$prefixLen"
    }

    data class BypassRoutePlan(
        val excludeV4: List<Ipv4Prefix>,
        val excludeV6: List<Ipv6Prefix>,
        val complementRoutesV4: List<Ipv4Prefix>,
    )

    data class ParsedBypassList(
        val ipv4: List<Ipv4Prefix>,
        val ipv6: List<Ipv6Prefix>,
        val invalidTokens: List<String>,
    )

    fun parseTunInet4(raw: String): TunAddressV4? {
        val trimmed = raw.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash != trimmed.lastIndexOf('/')) return null
        val ip = parseIpv4Unsigned(trimmed.substring(0, slash)) ?: return null
        val prefixLen = trimmed.substring(slash + 1).toIntOrNull() ?: return null
        if (prefixLen !in 8..30) return null

        val firstOctet = ((ip ushr 24) and 0xFFL).toInt()
        if (firstOctet == 0 || firstOctet == 127 || firstOctet >= 224) return null

        val mask = ipv4Mask(prefixLen)
        val network = ip and mask
        val broadcast = network or (mask.inv() and 0xFFFF_FFFFL)
        if (ip == network || ip == broadcast) return null

        val dns = if (ip + 1L < broadcast) ip + 1L else ip - 1L
        if (dns <= network || dns >= broadcast || dns == ip) return null

        return TunAddressV4(
            hostAddress = formatIpv4(ip),
            prefixLen = prefixLen,
            dnsServer = formatIpv4(dns),
            networkPrefix = Ipv4Prefix(network, prefixLen),
        )
    }

    fun resolveTunInet4(raw: String): TunAddressV4 =
        parseTunInet4(raw) ?: parseTunInet4(DEFAULT_TUN_INET4)!!

    fun parseTunInet6(raw: String): TunAddressV6? {
        val trimmed = raw.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash != trimmed.lastIndexOf('/')) return null
        val hostPart = trimmed.substring(0, slash)
        val prefixLen = trimmed.substring(slash + 1).toIntOrNull() ?: return null
        if (prefixLen !in 64..126) return null
        val ip = parseIpv6Unsigned(hostPart) ?: return null

        // Reject unspecified (::), loopback (::1), and multicast (ff00::/8).
        if (ip == BigInteger.ZERO || ip == BigInteger.ONE) return null
        if (ip.shiftRight(120).toInt() == 0xFF) return null

        val mask = ipv6Mask(prefixLen)
        val network = ip.and(mask)
        if (ip == network) return null
        val maxHost = network.or(IPV6_MAX.xor(mask))
        val dns = when {
            ip.add(BigInteger.ONE) <= maxHost -> ip.add(BigInteger.ONE)
            ip.subtract(BigInteger.ONE) > network -> ip.subtract(BigInteger.ONE)
            else -> return null
        }
        if (dns == ip) return null

        return TunAddressV6(
            hostAddress = formatIpv6Compressed(bigIntToIpv6Bytes(ip)),
            prefixLen = prefixLen,
            dnsServer = formatIpv6Compressed(bigIntToIpv6Bytes(dns)),
            networkPrefix = Ipv6Prefix(network, prefixLen),
        )
    }

    fun resolveTunInet6(raw: String): TunAddressV6 =
        parseTunInet6(raw) ?: parseTunInet6(DEFAULT_TUN_INET6)!!

    fun parseBypassCidrs(raw: String): ParsedBypassList {
        val v4 = mutableListOf<Ipv4Prefix>()
        val v6 = mutableListOf<Ipv6Prefix>()
        val invalid = mutableListOf<String>()
        val tokens = raw.split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        for (token in tokens) {
            val slash = token.indexOf('/')
            if (slash <= 0 || slash != token.lastIndexOf('/')) {
                invalid += token
                continue
            }
            val addrPart = token.substring(0, slash)
            val prefixLen = token.substring(slash + 1).toIntOrNull()
            if (prefixLen == null) {
                invalid += token
                continue
            }
            if (':' in addrPart) {
                val ip = if (prefixLen in 1..128) parseIpv6Unsigned(addrPart) else null
                if (ip == null) {
                    invalid += token
                } else {
                    v6 += Ipv6Prefix(ip.and(ipv6Mask(prefixLen)), prefixLen)
                }
            } else {
                val ip = if (prefixLen in 1..32) parseIpv4Unsigned(addrPart) else null
                if (ip == null) {
                    invalid += token
                } else {
                    v4 += Ipv4Prefix(ip and ipv4Mask(prefixLen), prefixLen)
                }
            }
        }
        return ParsedBypassList(
            ipv4 = v4.distinct(),
            ipv6 = v6.distinct(),
            invalidTokens = invalid,
        )
    }

    /**
     * Normalizes user-supplied private CIDRs into a canonical comma-separated string,
     * returning null if any token is malformed.
     */
    fun normalizeBypassCidrsOrNull(raw: String): String? {
        val parsed = parseBypassCidrs(raw)
        if (parsed.invalidTokens.isNotEmpty()) return null
        return (parsed.ipv4.map { it.cidrText } + parsed.ipv6.map { it.cidrText }).joinToString(", ")
    }

    /**
     * Pure-Kotlin CIDR validator (zero DNS resolution). Supports both IPv4 (/0..32)
     * and IPv6 (/0..128) literals, rejecting hostnames, zones, and malformed prefixes.
     */
    fun isValidCidr(raw: String, allowDefaultRoute: Boolean = true): Boolean {
        val trimmed = raw.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash != trimmed.lastIndexOf('/')) return false
        val addrPart = trimmed.substring(0, slash)
        val prefixPart = trimmed.substring(slash + 1)
        if (prefixPart.isEmpty() || prefixPart.length > 3 || !prefixPart.all(Char::isDigit)) return false
        val prefixLen = prefixPart.toIntOrNull() ?: return false
        val minPrefix = if (allowDefaultRoute) 0 else 1
        return if (':' in addrPart) {
            prefixLen in minPrefix..128 && parseIpv6Unsigned(addrPart) != null
        } else {
            prefixLen in minPrefix..32 && parseIpv4Unsigned(addrPart) != null
        }
    }

    /**
     * Builds the safe OS-level bypass route plan for Android VPN:
     * - Carves out the active TUN subnet, FakeIP pool, and (when enabled) Tailscale CGNAT/ULA
     *   from any overlapping user/default private CIDRs.
     * - Also computes the exact IPv4 complement routes for Android < 13 where excludeRoute is unavailable.
     */
    fun buildBypassRoutePlan(
        rawCidrs: String,
        tunV4: TunAddressV4,
        tunV6: TunAddressV6,
        tailscaleEnabled: Boolean,
        computeLegacyComplementV4: Boolean = false,
    ): BypassRoutePlan {
        val effectiveRaw = rawCidrs.trim()
        val parsed = if (effectiveRaw.isEmpty()) {
            ParsedBypassList(emptyList(), emptyList(), emptyList())
        } else {
            parseBypassCidrs(effectiveRaw)
        }

        val protectedV4 = buildList {
            add(tunV4.networkPrefix)
            parseBypassCidrs(FAKE_IP_V4_CIDR).ipv4.forEach(::add)
            if (tailscaleEnabled) {
                parseBypassCidrs(TAILSCALE_V4_CIDR).ipv4.forEach(::add)
            }
        }
        val protectedV6 = buildList {
            add(tunV6.networkPrefix)
            parseBypassCidrs(FAKE_IP_V6_CIDR).ipv6.forEach(::add)
            if (tailscaleEnabled) {
                parseBypassCidrs(TAILSCALE_V6_CIDR).ipv6.forEach(::add)
            }
        }

        var carvedV4 = parsed.ipv4
        for (prot in protectedV4) {
            carvedV4 = carvedV4.flatMap { subtractIpv4(it, prot) }
        }
        carvedV4 = carvedV4.distinct()

        var carvedV6 = parsed.ipv6
        for (prot in protectedV6) {
            carvedV6 = carvedV6.flatMap { subtractIpv6(it, prot) }
        }
        carvedV6 = carvedV6.distinct()

        val complementV4 = if (computeLegacyComplementV4) {
            var routes = listOf(Ipv4Prefix(0L, 0))
            for (ex in carvedV4) {
                routes = routes.flatMap { subtractIpv4(it, ex) }
            }
            routes.distinct()
        } else {
            emptyList()
        }

        return BypassRoutePlan(
            excludeV4 = carvedV4,
            excludeV6 = carvedV6,
            complementRoutesV4 = complementV4,
        )
    }

    internal fun subtractIpv4(base: Ipv4Prefix, remove: Ipv4Prefix): List<Ipv4Prefix> {
        if (!overlapsIpv4(base, remove)) return listOf(base)
        if (remove.prefixLen <= base.prefixLen) return emptyList()

        val out = mutableListOf<Ipv4Prefix>()
        var cur = base
        while (cur.prefixLen < remove.prefixLen) {
            val nextLen = cur.prefixLen + 1
            val bit = 1L shl (32 - nextLen)
            val left = Ipv4Prefix(cur.network, nextLen)
            val right = Ipv4Prefix(cur.network or bit, nextLen)
            if ((remove.network and bit) == 0L) {
                out += right
                cur = left
            } else {
                out += left
                cur = right
            }
        }
        return out
    }

    internal fun subtractIpv6(base: Ipv6Prefix, remove: Ipv6Prefix): List<Ipv6Prefix> {
        if (!overlapsIpv6(base, remove)) return listOf(base)
        if (remove.prefixLen <= base.prefixLen) return emptyList()

        val out = mutableListOf<Ipv6Prefix>()
        var cur = base
        while (cur.prefixLen < remove.prefixLen) {
            val nextLen = cur.prefixLen + 1
            val bitPos = 128 - nextLen
            val bit = BigInteger.ONE.shiftLeft(bitPos)
            val left = Ipv6Prefix(cur.network, nextLen)
            val right = Ipv6Prefix(cur.network.or(bit), nextLen)
            if (!remove.network.testBit(bitPos)) {
                out += right
                cur = left
            } else {
                out += left
                cur = right
            }
        }
        return out
    }

    private fun overlapsIpv4(a: Ipv4Prefix, b: Ipv4Prefix): Boolean {
        val minLen = minOf(a.prefixLen, b.prefixLen)
        val mask = ipv4Mask(minLen)
        return (a.network and mask) == (b.network and mask)
    }

    private fun overlapsIpv6(a: Ipv6Prefix, b: Ipv6Prefix): Boolean {
        val minLen = minOf(a.prefixLen, b.prefixLen)
        val mask = ipv6Mask(minLen)
        return a.network.and(mask) == b.network.and(mask)
    }

    private fun ipv4Mask(prefixLen: Int): Long =
        if (prefixLen == 0) 0L else (0xFFFF_FFFFL shl (32 - prefixLen)) and 0xFFFF_FFFFL

    private fun ipv6Mask(prefixLen: Int): BigInteger =
        if (prefixLen == 0) {
            BigInteger.ZERO
        } else {
            IPV6_MAX.shiftRight(128 - prefixLen).shiftLeft(128 - prefixLen)
        }

    private fun parseIpv4Unsigned(text: String): Long? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var acc = 0L
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all(Char::isDigit)) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            acc = (acc shl 8) or v.toLong()
        }
        return acc
    }

    private fun formatIpv4(ip: Long): String =
        "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

    private fun parseIpv6Unsigned(text: String): BigInteger? {
        if (text.isBlank() || ':' !in text || '%' in text) return null
        val doubleColonIdx = text.indexOf("::")
        if (doubleColonIdx != -1 && text.indexOf("::", doubleColonIdx + 2) != -1) return null

        fun parseSide(side: String, allowIpv4Tail: Boolean): List<Int>? {
            if (side.isEmpty()) return emptyList()
            if (side.startsWith(':') || side.endsWith(':')) return null
            val tokens = side.split(':')
            val groups = ArrayList<Int>(tokens.size + 1)
            for (i in tokens.indices) {
                val tok = tokens[i]
                if (tok.isEmpty()) return null
                if ('.' in tok) {
                    if (!allowIpv4Tail || i != tokens.lastIndex) return null
                    val v4 = parseIpv4Unsigned(tok) ?: return null
                    groups += ((v4 ushr 16) and 0xFFFFL).toInt()
                    groups += (v4 and 0xFFFFL).toInt()
                } else {
                    if (tok.length > 4 || !tok.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    val v = tok.toIntOrNull(16) ?: return null
                    if (v !in 0..0xFFFF) return null
                    groups += v
                }
            }
            return groups
        }

        val allGroups = if (doubleColonIdx == -1) {
            val g = parseSide(text, allowIpv4Tail = true) ?: return null
            if (g.size != 8) return null
            g
        } else {
            val left = parseSide(text.substring(0, doubleColonIdx), allowIpv4Tail = false) ?: return null
            val right = parseSide(text.substring(doubleColonIdx + 2), allowIpv4Tail = true) ?: return null
            val missing = 8 - left.size - right.size
            if (missing < 1) return null
            buildList(8) {
                addAll(left)
                repeat(missing) { add(0) }
                addAll(right)
            }
        }
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((allGroups[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (allGroups[i] and 0xFF).toByte()
        }
        return BigInteger(1, bytes)
    }

    private fun bigIntToIpv6Bytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(16)
        val srcStart = if (raw.size > 16) raw.size - 16 else 0
        val copyLen = minOf(raw.size, 16)
        System.arraycopy(raw, srcStart, out, 16 - copyLen, copyLen)
        return out
    }

    /** Formats a 16-byte IPv6 address in canonical RFC 5952 compressed lowercase hex form. */
    internal fun formatIpv6Compressed(bytes: ByteArray): String {
        val groups = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (groups[i] == 0) {
                if (curStart == -1) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return groups.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
            } else {
                if (sb.isNotEmpty() && sb.last() != ':') sb.append(':')
                sb.append(groups[i].toString(16))
                i++
            }
        }
        return sb.toString()
    }
}
