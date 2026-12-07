package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.ProxyProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionParserV2RayTest {

    @Test
    fun extractsV2RayXrayOutboundsInsteadOfBrokenCustomSingBox() {
        val xrayJson = """
            {
              "log": { "loglevel": "warning" },
              "inbounds": [{ "protocol": "socks", "port": 10808 }],
              "outbounds": [
                {
                  "tag": "us-reality",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [{
                      "address": "us.example.com",
                      "port": 443,
                      "users": [{ "id": "11111111-2222-3333-4444-555555555555", "flow": "xtls-rprx-vision" }]
                    }]
                  },
                  "streamSettings": {
                    "network": "tcp",
                    "security": "reality",
                    "realitySettings": {
                      "serverName": "www.microsoft.com",
                      "fingerprint": "chrome",
                      "publicKey": "PUBKEY123",
                      "shortId": "abcd"
                    }
                  }
                },
                { "tag": "direct", "protocol": "freedom" }
              ],
              "routing": { "rules": [] }
            }
        """.trimIndent()

        val nodes = SubscriptionParser.parseContent(xrayJson)
        assertEquals(1, nodes.size)
        val n = nodes.first()
        assertEquals("us-reality", n.name)
        assertEquals(ProxyProtocol.VLESS, n.config.protocol)
        assertTrue(n.config.realityEnabled)
        assertEquals("PUBKEY123", n.config.realityPublicKey)
        assertEquals("abcd", n.config.realityShortId)
        assertEquals("www.microsoft.com", n.config.sni)
        assertEquals("xtls-rprx-vision", n.config.flow)
    }

    @Test
    fun rejectsIncompatibleV2RayJsonWithNoProxyOutbounds() {
        val v2rayOnlyDirect = """
            {
              "log": { "loglevel": "warning" },
              "inbounds": [{ "protocol": "socks", "port": 10808 }],
              "outbounds": [{ "tag": "direct", "protocol": "freedom" }],
              "routing": { "rules": [] }
            }
        """.trimIndent()

        val nodes = SubscriptionParser.parseContent(v2rayOnlyDirect)
        assertTrue("Must not wrap incompatible V2Ray JSON as Custom sing-box", nodes.isEmpty())
    }

    @Test
    fun keepsValidSingBoxJsonCustomFallback() {
        val singBoxJson = """
            {
              "log": { "level": "warn" },
              "inbounds": [{ "type": "mixed", "listen": "127.0.0.1", "listen_port": 2080 }],
              "outbounds": [{ "type": "direct", "tag": "direct" }],
              "route": { "final": "direct" }
            }
        """.trimIndent()

        val nodes = SubscriptionParser.parseContent(singBoxJson)
        assertEquals(1, nodes.size)
        assertEquals(ProxyProtocol.CUSTOM, nodes.first().config.protocol)
    }
}
