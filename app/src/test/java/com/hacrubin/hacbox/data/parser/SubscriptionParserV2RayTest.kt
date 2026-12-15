package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    @Test
    fun nodesOnlySubscriptionRetriesRoutingOnlySingBox() {
        val emptyGroups = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["auto"] },
                { "type": "urltest", "tag": "auto", "outbounds": [] },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val encoded = java.util.Base64.getEncoder().encodeToString(emptyGroups.toByteArray())
        for (payload in listOf(emptyGroups, encoded)) {
            assertTrue(SubscriptionParser.parseContent(payload, nodesOnly = true).isEmpty())
            assertEquals(ProxyProtocol.CUSTOM, SubscriptionParser.parseContent(payload).single().config.protocol)
        }

        val clash = """
            proxies:
              - { name: first, type: anytls, server: first.example, port: 443, password: test }
              - { name: second, type: anytls, server: second.example, port: 443, password: test }
        """.trimIndent()
        val nodes = SubscriptionParser.parseContent(clash, nodesOnly = true)
        assertEquals(listOf("first", "second"), nodes.map { it.name })
        assertTrue(nodes.all { it.config.protocol == ProxyProtocol.ANYTLS })
    }

    @Test
    fun nodesOnlySubscriptionPreservesCustomOutboundsAndEndpoints() {
        val customOutbound = """{"outbounds":[{"type":"tor","tag":"proxy"}]}"""
        val customEndpoint = """{"outbounds":[{"type":"direct"}],"endpoints":[{"type":"tailscale"}]}"""
        for (payload in listOf(customOutbound, customEndpoint)) {
            val node = SubscriptionParser.parseContent(payload, nodesOnly = true).single()
            assertEquals(ProxyProtocol.CUSTOM, node.config.protocol)
            assertEquals(payload, node.config.rawSingBoxJson)
        }
    }

    @Test
    fun dohBackupsStayWithinTheMatchingPolicy() {
        val nodes = SubscriptionParser.parseContent(
            """
            dns:
              proxy-server-nameserver: [https://other.example/dns-query, https://other2.example/dns-query]
              proxy-server-nameserver-policy:
                "+.carrier.example":
                  - https://one.example/query#DIRECT
                  - https://one.example/query
                  - 192.0.2.1
                  - https://two.example:8443/query?profile=A
            proxies:
              - { name: Entry, type: anytls, server: a.carrier.example, port: 443, password: pw }
            """.trimIndent(),
            nodesOnly = true,
        )
        val config = nodes.single().config
        assertEquals("https://one.example/query", config.serverDns)
        assertEquals(listOf("https://two.example:8443/query?profile=A"), config.serverDnsFallbacks)
        val runtime = Json.parseToJsonElement(SingBoxConfigBuilder.buildUrlTestConfig(config, AppSettings())).jsonObject
        val servers = runtime["dns"]!!.jsonObject["servers"]!!.jsonArray.associate {
            it.jsonObject["tag"]!!.jsonPrimitive.content to it.jsonObject
        }
        assertEquals("hacbox-doh-fallback", servers["dns-node"]!!["type"]!!.jsonPrimitive.content)
        assertEquals(2, servers["dns-node"]!!["servers"]!!.jsonArray.size)
        assertEquals("/query?profile=A", servers["dns-node-doh-1"]!!["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun clashProxyServerNameserverAndXhttpExtraAndJsonArray() {
        val clash = """
            dns:
              proxy-server-nameserver:
                - system
                - https://doh-entry.example:44443/dns-query/tok?v=1#DIRECT
              proxy-server-nameserver-policy:
                "+.special.example": "h3://special-doh.example/dns-query"
              nameserver-policy:
                "+.mid.example": "quic://mid-doq.example:853"
            proxies:
              - { name: DefaultNode, type: anytls, server: a.carrier.example, port: 443, password: pw }
              - { name: SpecialNode, type: anytls, server: s.special.example, port: 443, password: pw }
              - { name: MidNode, type: anytls, server: m.mid.example, port: 443, password: pw }
              - { name: IpNode, type: anytls, server: 198.51.100.12, port: 443, password: pw }
              - name: XhttpNode
                type: vless
                server: xh.carrier.example
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                xhttp-opts:
                  path: /xtest
                  mode: stream-one
                  headers:
                    Host: cdn.carrier.example
                    X-Custom: abc
                  x-padding-bytes: "80-160"
                  no-grpc-header: true
        """.trimIndent()
        val parsed = SubscriptionParser.parseContent(clash, nodesOnly = true)
        assertEquals(5, parsed.size)
        assertEquals("https://doh-entry.example:44443/dns-query/tok?v=1", parsed[0].config.serverDns)
        assertEquals("h3://special-doh.example/dns-query", parsed[1].config.serverDns)
        assertEquals("quic://mid-doq.example:853", parsed[2].config.serverDns)
        assertEquals("", parsed[3].config.serverDns)

        val xh = parsed[4].config
        assertEquals("xhttp", xh.transport)
        assertEquals("/xtest", xh.transportPath)
        assertEquals("cdn.carrier.example", xh.transportHost)
        assertEquals("stream-one", xh.xhttpMode)
        assertTrue(xh.xhttpExtra.contains("xPaddingBytes"))
        assertTrue(xh.xhttpExtra.contains("noGRPCHeader"))

        // Verify SingBoxConfigBuilder emits dns-node preserving port & query string + domain_resolver
        val runtime = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildUrlTestConfig(parsed[0].config, AppSettings()),
        ).jsonObject
        val dnsNode = runtime["dns"]!!.jsonObject["servers"]!!.jsonArray
            .first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-node" }.jsonObject
        assertEquals("https", dnsNode["type"]!!.jsonPrimitive.content)
        assertEquals("doh-entry.example", dnsNode["server"]!!.jsonPrimitive.content)
        assertEquals("44443", dnsNode["server_port"]!!.jsonPrimitive.content)
        assertEquals("/dns-query/tok?v=1", dnsNode["path"]!!.jsonPrimitive.content)
        assertEquals("dns-node-default", dnsNode["domain_resolver"]!!.jsonPrimitive.content)

        // Verify h3:// and quic:// DNS types
        val h3Runtime = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildUrlTestConfig(parsed[1].config, AppSettings()),
        ).jsonObject
        val h3Dns = h3Runtime["dns"]!!.jsonObject["servers"]!!.jsonArray
            .first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-node" }.jsonObject
        assertEquals("h3", h3Dns["type"]!!.jsonPrimitive.content)

        val quicRuntime = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildUrlTestConfig(parsed[2].config, AppSettings()),
        ).jsonObject
        val quicDns = quicRuntime["dns"]!!.jsonObject["servers"]!!.jsonArray
            .first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-node" }.jsonObject
        assertEquals("quic", quicDns["type"]!!.jsonPrimitive.content)

        // Verify 3x-ui /json/ style V2Ray config array extraction
        val arrJson = """
            [
              {"outbounds":[{"tag":"x1","protocol":"vless","settings":{"vnext":[{"address":"v1.example","port":443,"users":[{"id":"11111111-2222-3333-4444-555555555555"}]}]},"streamSettings":{"network":"xhttp","security":"tls","xhttpSettings":{"path":"/p1","mode":"auto"}}}]},
              {"outbounds":[{"tag":"s2","protocol":"shadowsocks","settings":{"servers":[{"address":"s2.example","port":8188,"method":"aes-256-gcm","password":"pw"}]}}]}
            ]
        """.trimIndent()
        val arrNodes = SubscriptionParser.parseContent(arrJson, nodesOnly = true)
        assertEquals(2, arrNodes.size)
        assertEquals("xhttp", arrNodes[0].config.transport)
        assertEquals(ProxyProtocol.SHADOWSOCKS, arrNodes[1].config.protocol)

        // Legacy default UAs containing sing-box upgrade to empty (new default), custom UAs are preserved
        assertEquals("", HacBoxRepository.normalizeStoredUserAgent("HacBox/0.2.5 (Prefer ClashMeta Format; clash-verge; sing-box/1.14)"))
        assertEquals("sing-box/1.14.6", HacBoxRepository.normalizeStoredUserAgent("sing-box/1.14.6"))
    }
}
