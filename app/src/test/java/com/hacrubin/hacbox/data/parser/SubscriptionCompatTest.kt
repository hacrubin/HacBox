package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ProxyConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SubscriptionCompatTest {
    private fun clash(body: String): ProxyConfig = SubscriptionParser.parseContent(
        "proxies:\n  - {name: Edge, server: 192.0.2.8, port: 12345, $body}",
        nodesOnly = true,
    ).single().config

    private fun outbound(config: ProxyConfig): JsonObject {
        val raw = SingBoxConfigBuilder.buildRuntimeConfig(config, AppSettings(), emptyList())
        return Json.parseToJsonElement(raw).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
    }

    @Test
    fun shadowsocksPluginSurvivesSharingAndSIP008() {
        val c = clash("type: ss, cipher: chacha20-poly1305, password: 00123456, plugin: obfs, " +
            "plugin-opts: {mode: tls, host: cdn.example.org}, udp-over-tcp: true")
        assertEquals("00123456", c.password)
        assertEquals("chacha20-ietf-poly1305", c.method)
        assertEquals("obfs-local", c.plugin)
        assertEquals("obfs=tls;obfs-host=cdn.example.org", c.pluginOpts)
        assertEquals("1", outbound(c)["udp_over_tcp"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        // SIP002 share links cannot represent Shadowsocks UDP-over-TCP losslessly.
        assertEquals("", ShareLinkParser.exportLink("Edge", c))
        val link = ShareLinkParser.exportLink("Edge", c.copy(ssUotVersion = 0))
        val back = ShareLinkParser.parseLine(link)!!.config
        assertEquals(c.serverPort, back.serverPort)
        assertEquals(c.plugin, back.plugin)
        assertEquals(c.pluginOpts, back.pluginOpts)
        val bare = ShareLinkParser.parseLine(link.substringBefore("?") + "?plugin=v2ray-plugin")!!.config
        assertEquals("v2ray-plugin", bare.plugin)
        val sip = """{"version":1,"servers":[{"server":"192.0.2.8","server_port":12345,"method":"chacha20-poly1305","password":"sample","plugin":"obfs","plugin_opts":"obfs=http"}]}"""
        val parsed = SubscriptionParser.parseContent(sip, nodesOnly = true).single().config
        assertEquals("obfs-local", parsed.plugin)
        assertEquals(c.method, parsed.method)
    }

    @Test
    fun pluginOptionsAndUnsupportedTransportsNeverDisappear() {
        val ss = "type: ss, cipher: aes-128-gcm, password: sample, plugin: "
        val ws = clash(ss + "v2ray-plugin, plugin-opts: {mode: websocket, tls: true, host: cdn.example.org, path: '/edge;a=b', mux: false}")
        assertEquals("mode=websocket;tls;host=cdn.example.org;path=/edge\\;a\\=b;mux=0", ws.pluginOpts)
        val wrapped = clash(ss + "shadow-tls, plugin-opts: {version: 3}")
        assertEquals("shadow-tls", wrapped.plugin)
        assertFalse(SubscriptionCompat.canSelect(wrapped))
        val kcp = clash("type: vless, uuid: 11111111-2222-3333-4444-555555555555, network: kcp")
        assertFalse(SubscriptionCompat.canSelect(kcp))
        val link = "vless://11111111-2222-3333-4444-555555555555@192.0.2.8:443?type=kcp"
        val unsupported = ShareLinkParser.parseLine(link)!!.config
        assertEquals("kcp", unsupported.transport)
        assertFalse(SubscriptionCompat.canSelect(unsupported))
        assertFalse(SubscriptionCompat.canSelect(kcp.copy(transport = "ws", realityEnabled = true, realityPublicKey = "invalid")))
        assertNull(ShareLinkParser.parseLine("ss://YWVzLTEyOC1nY206c2FtcGxl@192.0.2.8:70000/"))
    }

    @Test
    fun streamPluginsRoundTripThroughRuntimeAndLinks() {
        val ss = "type: ss, cipher: aes-128-gcm, password: sample, client-fingerprint: chrome, plugin: "
        val nodes = listOf(
            clash(ss + "shadow-tls, plugin-opts: {host: cdn.example.org, version: 3, password: 'a;b=c', alpn: [h2, http/1.1]}"),
            clash(ss + "gost-plugin, plugin-opts: {mode: websocket, host: cdn.example.org, path: /test, tls: true, " +
                "mux: false, headers: {X-Test: 'a;b=c'}}"),
            clash(ss + "restls, plugin-opts: {host: cdn.example.org, password: 00123456, version-hint: tls13, " +
                "restls-script: '300?100<1,400~100'}"),
        )
        assertTrue(nodes[0].pluginOpts.contains("password=a\\;b\\=c"))
        assertTrue(nodes[0].pluginOpts.contains("alpn=h2,http/1.1"))
        assertTrue(nodes[1].pluginOpts.contains("mux=false"))
        assertTrue(nodes[1].pluginOpts.contains("X-Test"))
        assertTrue(nodes[2].pluginOpts.contains("password=00123456"))
        assertTrue(nodes[2].pluginOpts.contains("client-fingerprint=chrome"))
        for (c in nodes) {
            assertTrue(SubscriptionCompat.canSelect(c))
            val ob = outbound(c)
            assertEquals(c.plugin, ob["plugin"]!!.jsonPrimitive.content)
            assertEquals(c.pluginOpts, ob["plugin_opts"]!!.jsonPrimitive.content)
            val back = ShareLinkParser.parseLine(ShareLinkParser.exportLink("Edge", c))!!.config
            assertEquals(c.pluginOpts, back.pluginOpts)
            assertEquals(c.password, back.password)
            val native = SubscriptionParser.parseContent("""{"outbounds":[$ob]}""", nodesOnly = true).single().config
            assertEquals(c.pluginOpts, native.pluginOpts)
        }
        assertFalse(SubscriptionCompat.canSelect(nodes[2].copy(pluginOpts = "")))
        assertFalse(SubscriptionCompat.canSelect(nodes[1].copy(pluginOpts = "mode=quic")))
    }

    @Test
    fun udpOverTcpDefaultsFollowTheSourceFormat() {
        val ss = "type: ss, cipher: aes-128-gcm, password: sample, udp-over-tcp: true"
        assertEquals(1, clash(ss).ssUotVersion)
        assertEquals(2, clash("$ss, udp-over-tcp-version: 2").ssUotVersion)
        val raw = """{"outbounds":[{"type":"shadowsocks","server":"192.0.2.8","server_port":12345,"method":"aes-128-gcm","password":"sample","udp_over_tcp":true}]}"""
        assertEquals(2, SubscriptionParser.parseContent(raw, nodesOnly = true).single().config.ssUotVersion)
    }

    @Test
    fun shadowsocksUotWinsOverMuxAndPluginDefaultsAreUsable() {
        val cfg = clash("type: ss, cipher: aes-128-gcm, password: sample, plugin: gost-plugin, udp-over-tcp: true")
            .copy(muxEnabled = true)
        assertTrue(SubscriptionCompat.canSelect(cfg))
        assertNull(outbound(cfg)["multiplex"])
        assertEquals("1", outbound(cfg)["udp_over_tcp"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        assertTrue("multiplex" in outbound(cfg.copy(ssUotVersion = 0)))
    }

    @Test
    fun sip008DoesNotShadowOutboundsAndBothFormatsNormalizePluginOptions() {
        val server = """{"server":"192.0.2.8","server_port":443,"method":"aes-128-gcm","password":"sample","plugin":"v2ray-plugin","plugin_opts":"mux=false"}"""
        val outbound = server.replaceFirst("{", """{"type":"shadowsocks","tag":"Edge",""")
        val doc = """{"servers":[],"outbounds":[$outbound]}"""
        for (raw in listOf(doc, """{"servers":[$server]}""")) {
            val config = SubscriptionParser.parseContent(raw, nodesOnly = true).single().config
            assertEquals("mux=0", config.pluginOpts)
            assertEquals("mux=0", ShareLinkParser.parseLine(ShareLinkParser.exportLink("Edge", config))!!.config.pluginOpts)
        }
    }

    @Test
    fun rejectMissingHopMinimumAndFilterEmptyValues() {
        val hy = clash("type: hysteria2, password: sample, ports: '20000-20100'")
        assertTrue(runCatching { outbound(hy.copy(hopInterval = "-5s")) }.isFailure)
        val options = SubscriptionCompat.clashOptions("shadow-tls", mapOf("alpn" to listOf(null, " h2 ", "", "http/1.1")))
        assertEquals("alpn=h2,http/1.1", options)
        val raw = """{"outbounds":[{"type":"vless","tag":"Edge","server":"192.0.2.8","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555","transport":{"type":"ws","headers":{"X-Empty":[]}}}]}"""
        assertTrue(SubscriptionParser.parseContent(raw, nodesOnly = true).single().config.transportHeaders.isEmpty())
    }

    @Test
    fun hopRangeAndTransportFieldsSurviveConversion() {
        val hy = clash("type: hysteria2, password: sample, ports: '20000-20100', hop-interval: 15-30")
        val ob = outbound(hy)
        assertEquals("15s", ob["hop_interval"]!!.jsonPrimitive.content)
        assertEquals("30s", ob["hop_interval_max"]!!.jsonPrimitive.content)
        val doc = """{"outbounds":[$ob]}"""
        val imported = SubscriptionParser.parseContent(doc, nodesOnly = true).single().config
        assertEquals("30s", outbound(imported)["hop_interval_max"]!!.jsonPrimitive.content)
        val vless = "type: vless, uuid: 11111111-2222-3333-4444-555555555555, "
        assertEquals("00123456", clash(vless + "reality-opts: {short-id: 00123456}").realityShortId)
        val http = clash(vless + "network: http, http-opts: {method: GET, path: [/edge], headers: {Host: [cdn.example.org], X-Test: [a, b]}}")
        val tr = outbound(http)["transport"]!!.jsonObject
        assertEquals("GET", tr["method"]!!.jsonPrimitive.content)
        assertEquals("cdn.example.org", tr["host"]!!.jsonArray.first().jsonPrimitive.content)
        assertEquals(2, tr["headers"]!!.jsonObject["X-Test"]!!.jsonArray.size)
        val raw = "proxies:\n - {name: Edge, type: ss, server: 192.0.2.8, port: 443, cipher: aes-128-gcm, password: sample}"
        val base64 = Base64.getEncoder().encodeToString(raw.toByteArray())
        assertEquals(raw, SubscriptionParser.unwrapSubscription(base64))
    }
}
