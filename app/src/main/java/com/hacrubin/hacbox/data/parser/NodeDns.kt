package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.ProxyConfig

// Keep the first resolver compatible with saved profiles. Never downgrade a
// subscription's encrypted lookup to plaintext when a DoH server fails.
internal fun nodeDnsResolvers(addresses: List<String>): List<String> {
    fun isDoh(value: String) = value.startsWith("https://", ignoreCase = true) ||
        value.startsWith("h3://", ignoreCase = true)

    val primary = addresses.firstOrNull()?.trim().orEmpty()
    if (primary.isEmpty()) return emptyList()
    if (!isDoh(primary)) return listOf(primary)
    return addresses.asSequence().map { it.trim() }.filter(::isDoh).distinct().take(8).toList()
}

internal fun ProxyConfig.nodeDnsResolvers(): List<String> =
    nodeDnsResolvers(listOf(serverDns) + serverDnsFallbacks)
