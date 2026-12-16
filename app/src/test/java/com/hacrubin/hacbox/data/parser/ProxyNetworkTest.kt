package com.hacrubin.hacbox.data.parser

import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyNetworkTest {
    @Test
    fun clashTransportDoesNotDisableUdpByItself() {
        val yaml = """
            proxies:
              - {name: A, type: socks5, server: 127.0.0.1, port: 1081, udp: false}
              - {name: B, type: socks5, server: 127.0.0.1, port: 1082, network: tcp}
        """.trimIndent()
        val nodes = SubscriptionParser.parseContent(yaml, nodesOnly = true)
        assertEquals(listOf(true, false), nodes.map { it.config.tcpOnly })
    }
}
