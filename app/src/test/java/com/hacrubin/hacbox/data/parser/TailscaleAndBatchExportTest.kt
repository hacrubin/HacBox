package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleAndBatchExportTest {

    private val sampleVless = ProxyConfig(
        protocol = ProxyProtocol.VLESS,
        server = "203.0.113.5",
        serverPort = 443,
        uuid = "11111111-1111-1111-1111-111111111111",
        tlsEnabled = true,
        sni = "example.com",
    )

    @Test
    fun tailscaleDisabledOmitsEndpointAndSkipsTailscaleRules() {
        val settings = AppSettings(
            outboundMode = OutboundMode.RULE,
            tailscale = TailscaleConfig(enabled = false),
        )
        val rules = listOf(
            RoutingRuleEntity(
                id = 1L,
                name = "Corp via TS",
                enabled = true,
                domainSuffixes = "corp.example",
                outbound = "tailscale",
            ),
        )
        val json = SingBoxConfigBuilder.buildRuntimeConfig(sampleVless, settings, rules)
        assertFalse(json.contains("\"tailscale\""))
        assertFalse(json.contains("dns-tailscale"))
        assertFalse(json.contains("corp.example"))
    }

    @Test
    fun tailscaleEnabledInjectsEndpointDnsRouteAndPreservesTailscaleRule() {
        val settings = AppSettings(
            outboundMode = OutboundMode.RULE,
            tailscale = TailscaleConfig(
                enabled = true,
                hostname = "pixel-test",
                controlUrl = "https://headscale.example.com",
                authKey = "example-local-auth-key",
                ephemeral = true,
                acceptRoutes = true,
                exitNode = "100.64.0.5",
                exitNodeAllowLanAccess = true,
                detourMode = "PROXY",
            ),
        )
        val rules = listOf(
            RoutingRuleEntity(
                id = 1L,
                name = "Corp via TS",
                enabled = true,
                domainSuffixes = "corp.example",
                outbound = "tailscale",
            ),
        )
        val json = SingBoxConfigBuilder.buildRuntimeConfig(sampleVless, settings, rules)
        assertTrue(json.contains("\"type\": \"tailscale\""))
        assertTrue(json.contains("\"tag\": \"tailscale\""))
        assertTrue(json.contains("\"detour\": \"proxy\""))
        assertTrue(json.contains("\"preferred_by\": \"dns-tailscale\""))
        assertTrue(json.contains("\"preferred_by\": \"tailscale\""))
        assertTrue(json.contains("corp.example"))

        // URL test config must NOT include dns-tailscale or tailscale endpoint.
        val urlTestJson = SingBoxConfigBuilder.buildUrlTestConfig(sampleVless, settings)
        assertFalse(urlTestJson.contains("dns-tailscale"))
        assertFalse(urlTestJson.contains("\"type\": \"tailscale\""))
    }

    private fun assertTailscaleRoutes(raw: String, endpointTag: String) {
        val route = Json.parseToJsonElement(raw).jsonObject["route"]!!.jsonObject
        val rules = route["rules"]!!.jsonArray.map { it.jsonObject }
        val index = rules.indexOfFirst { it["preferred_by"]?.jsonPrimitive?.content == endpointTag }
        assertTrue(index > 0)
        val local = rules[index - 1]
        assertEquals(listOf(endpointTag), local["inbound"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals(listOf("127.0.0.1/32", "::1/128"), local["ip_cidr"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals("route", local["action"]!!.jsonPrimitive.content)
        assertEquals("direct", local["outbound"]!!.jsonPrimitive.content)
        assertEquals(endpointTag, rules[index]["outbound"]!!.jsonPrimitive.content)
    }

    @Test
    fun tailscaleLocalRouteWorksWithoutLanBypassAndUsesResolvedEndpointTag() {
        val settings = AppSettings(
            outboundMode = OutboundMode.GLOBAL,
            bypassLanInCore = false,
            tailscale = TailscaleConfig(enabled = true),
        )
        val raw = SingBoxConfigBuilder.buildRuntimeConfig(sampleVless, settings, emptyList())
        assertTailscaleRoutes(raw, "tailscale")

        val compiled = TopologyCompileResultDto(
            outbounds = listOf(Json.parseToJsonElement("""{"type":"direct","tag":"tailscale"}""").jsonObject),
            primaryTag = "tailscale",
            finalOutbound = "tailscale",
        )
        val topology = SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
            compiled, settings.copy(outboundMode = OutboundMode.RULE), emptyList(),
        )
        assertTailscaleRoutes(topology, "__hacbox_tailscale")
    }

    @Test
    fun tailscaleDirectModeOmitsProxyDetourAndKeepsDnsRule() {
        val settings = AppSettings(
            outboundMode = OutboundMode.DIRECT,
            tailscale = TailscaleConfig(
                enabled = true,
                detourMode = "PROXY",
            ),
        )
        val json = SingBoxConfigBuilder.buildRuntimeConfig(sampleVless, settings, emptyList())
        assertTrue(json.contains("\"tag\": \"tailscale\""))
        assertFalse(json.contains("\"detour\": \"proxy\""))
        assertTrue(json.contains("\"preferred_by\": \"dns-tailscale\""))
    }

    @Test
    fun tailscaleControlUrlValidationRejectsBadSchemes() {
        assertTrue(SingBoxConfigBuilder.isValidTailscaleControlUrl(""))
        assertTrue(SingBoxConfigBuilder.isValidTailscaleControlUrl("https://headscale.example.com"))
        assertTrue(SingBoxConfigBuilder.isValidTailscaleControlUrl("http://192.168.1.2:8080"))
        assertFalse(SingBoxConfigBuilder.isValidTailscaleControlUrl("ftp://bad.example.com"))
        assertFalse(SingBoxConfigBuilder.isValidTailscaleControlUrl("not-a-url"))
        assertFalse(SingBoxConfigBuilder.isValidTailscaleControlUrl("https://"))
    }

    @Test
    fun shareLinkExportSupportsVlessAndSkipsNonPortableConfigs() {
        val vlessLink = ShareLinkParser.exportLink("Node 1", sampleVless)
        assertTrue(vlessLink.startsWith("vless://"))
        val reparsed = ShareLinkParser.parseLine(vlessLink)?.config
        assertEquals(sampleVless.server, reparsed?.server)
        assertEquals("", reparsed?.detourRef)

        val chainLink = ShareLinkParser.exportLink(
            "My Chain",
            ProxyConfig(protocol = ProxyProtocol.CHAIN, chainHops = listOf("node:1", "node:2")),
        )
        assertEquals("", chainLink)

        val detourLink = ShareLinkParser.exportLink(
            "Detour VLESS",
            sampleVless.copy(detourRef = "node:2"),
        )
        assertEquals("", detourLink)

        val ocBlocked = ShareLinkParser.exportLink(
            "OC",
            ProxyConfig(protocol = ProxyProtocol.OPENCONNECT, server = "vpn.example.com", serverPort = 443, ocCookie = "tok"),
        )
        assertEquals("", ocBlocked)
    }

    @Test
    fun tailscaleTagAllocationAvoidsPolicyGroupCollision() {
        assertEquals("tailscale", SingBoxConfigBuilder.resolveTailscaleEndpointTag(setOf("direct", "block", "proxy")))
        assertEquals("__hacbox_tailscale", SingBoxConfigBuilder.resolveTailscaleEndpointTag(setOf("direct", "tailscale")))
        assertEquals(
            "__hacbox_tailscale_2",
            SingBoxConfigBuilder.resolveTailscaleEndpointTag(setOf("tailscale", "__hacbox_tailscale")),
        )
        assertEquals("dns-tailscale", SingBoxConfigBuilder.resolveTailscaleDnsTag(setOf("dns-direct")))
        assertEquals("__hacbox_dns_tailscale", SingBoxConfigBuilder.resolveTailscaleDnsTag(setOf("dns-tailscale")))
    }

    @Test
    fun vpnServiceSanitizeTailscaleJsonStripsAuthKeyAndUpdatesExitNode() {
        val raw = """{"endpoints":[{"type":"tailscale","tag":"__hacbox_tailscale","auth_key":"secret-k","exit_node":"100.64.0.1"},{"type":"wireguard","tag":"wg0"}]}"""
        val loggedOut = com.hacrubin.hacbox.service.HacBoxVpnService.sanitizeTailscaleSingBoxJson(
            rawJson = raw,
            stripAuthKey = true,
            replaceExitNode = "",
        )
        assertTrue(loggedOut != null)
        assertFalse(loggedOut!!.contains("secret-k"))
        assertFalse(loggedOut.contains("exit_node"))
        assertTrue(loggedOut.contains("wg0"))

        val switchedExit = com.hacrubin.hacbox.service.HacBoxVpnService.sanitizeTailscaleSingBoxJson(
            rawJson = raw,
            stripAuthKey = false,
            replaceExitNode = "100.64.0.9",
        )
        assertTrue(switchedExit != null)
        assertTrue(switchedExit!!.contains("secret-k"))
        assertTrue(switchedExit.contains("100.64.0.9"))
        assertFalse(switchedExit.contains("100.64.0.1"))
    }

    @Test
    fun exportLinkSkipsLossyTransportHeadersSsUotTcpOnlyAndMux() {
        val base = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "edge.example.com",
            serverPort = 443,
            uuid = "11111111-1111-1111-1111-111111111111",
            tlsEnabled = true,
            sni = "edge.example.com",
        )
        assertTrue(ShareLinkParser.exportLink("Plain", base).startsWith("vless://"))

        val wsCustom = base.copy(
            transport = "ws",
            transportPath = "/demo",
            transportHeaders = mapOf("X-Route" to listOf("blue")),
        )
        assertEquals("", ShareLinkParser.exportLink("WSCustom", wsCustom))

        val ssUot = ProxyConfig(
            protocol = ProxyProtocol.SHADOWSOCKS,
            server = "edge.example.com",
            serverPort = 443,
            method = "aes-256-gcm",
            password = "fixture",
            ssUotVersion = 2,
        )
        assertEquals("", ShareLinkParser.exportLink("SSUot", ssUot))
        assertTrue(ShareLinkParser.exportLink("SSPlain", ssUot.copy(ssUotVersion = 0)).startsWith("ss://"))

        assertEquals("", ShareLinkParser.exportLink("TCPOnly", base.copy(tcpOnly = true)))
        assertEquals("", ShareLinkParser.exportLink("MuxOn", base.copy(muxEnabled = true)))
    }

    @Test
    fun remapOverrideJsonDeduplicatesAndUnparseableOverrideProtectsNodes() {
        val raw = """{"enabled":false,"futureKey":"keep","appendNodeGroups":[{"targetGroupTag":"Pinned","memberRefs":["node:1","node:2","direct"]}]}"""
        val remapped = com.hacrubin.hacbox.data.repo.HacBoxRepository.remapOverrideJson(raw, mapOf(2L to 1L))
        assertTrue(remapped.contains("\"futureKey\":\"keep\""))
        assertFalse(remapped.contains("node:2"))
        assertEquals(1, Regex("\"node:1\"").findAll(remapped).count())

        assertTrue(com.hacrubin.hacbox.data.repo.HacBoxRepository.unparseableOverrideProtectedNodeIds(raw).isEmpty())
        val broken = """{"appendNodeGroups":[{"memberRefs":["node:42","node:7"]"""
        assertEquals(setOf(42L, 7L), com.hacrubin.hacbox.data.repo.HacBoxRepository.unparseableOverrideProtectedNodeIds(broken))
    }
}
