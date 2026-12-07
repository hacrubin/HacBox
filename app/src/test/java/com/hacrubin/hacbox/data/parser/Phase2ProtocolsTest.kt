package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ProxyProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2ProtocolsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun shareLinksRoundTripAndBuildSingBoxOutbounds() {
        val cases = listOf(
            "anytls://pw123@198.51.100.10:443?sni=a.example.com&fp=chrome&idle_session_check_interval=30&min_idle_session=2#AnyTLS-HK" to ProxyProtocol.ANYTLS,
            "shadowtls://stlspw@198.51.100.11:443?version=3&sni=www.bing.com&fp=chrome#STLS-JP" to ProxyProtocol.SHADOWTLS,
            "ssh://tunnel:secret@198.51.100.12:2222#SSH-US" to ProxyProtocol.SSH,
            "snell://psk-v4@198.51.100.13:8443?version=4&obfs=http&obfs-host=bing.com&reuse=1#Snell-v4" to ProxyProtocol.SNELL,
            "snell://psk-v6@198.51.100.14:8443?version=6&mode=unshaped#Snell-v6" to ProxyProtocol.SNELL,
            "hysteria://198.51.100.15:443?protocol=udp&auth=hy1pw&peer=hy.example.com&upmbps=40&downmbps=120&obfs=xplus&obfsParam=xp&mport=20000-20010#HY1-SG" to ProxyProtocol.HYSTERIA,
            "hy2://hy2pw@198.51.100.16:443?sni=hy2.example.com&mport=30000-30050&hop-interval=30s#HY2-Hop" to ProxyProtocol.HYSTERIA2,
        )
        val settings = AppSettings()
        for ((raw, expected) in cases) {
            val parsed = ShareLinkParser.parseLine(raw)
            assertNotNull("failed to parse $raw", parsed)
            assertEquals(expected, parsed!!.config.protocol)

            val exported = ShareLinkParser.exportLink(parsed.name, parsed.config)
            val reparsed = ShareLinkParser.parseLine(exported)
            assertNotNull("failed to reparse $exported", reparsed)
            assertEquals(expected, reparsed!!.config.protocol)
            assertEquals(parsed.config.server, reparsed.config.server)
            assertEquals(parsed.config.serverPort, reparsed.config.serverPort)

            val built = SingBoxConfigBuilder.buildRuntimeConfig(parsed.config, settings, emptyList())
            val root = json.parseToJsonElement(built).jsonObject
            val proxyOb = root["outbounds"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["tag"]?.jsonPrimitive?.content == "proxy" }
            when (expected) {
                ProxyProtocol.ANYTLS -> {
                    assertEquals("anytls", proxyOb["type"]?.jsonPrimitive?.content)
                    assertEquals("30s", proxyOb["idle_session_check_interval"]?.jsonPrimitive?.content)
                }
                ProxyProtocol.SHADOWTLS -> {
                    assertEquals("shadowtls", proxyOb["type"]?.jsonPrimitive?.content)
                    assertEquals("3", proxyOb["version"]?.jsonPrimitive?.content)
                }
                ProxyProtocol.SSH -> {
                    assertEquals("ssh", proxyOb["type"]?.jsonPrimitive?.content)
                    assertEquals("tunnel", proxyOb["user"]?.jsonPrimitive?.content)
                }
                ProxyProtocol.SNELL -> {
                    assertEquals("snell", proxyOb["type"]?.jsonPrimitive?.content)
                    val ver = proxyOb["version"]?.jsonPrimitive?.content
                    assertTrue(ver == "4" || ver == "6")
                }
                ProxyProtocol.HYSTERIA -> {
                    assertEquals("hysteria", proxyOb["type"]?.jsonPrimitive?.content)
                    assertEquals("20000:20010", proxyOb["server_ports"]!!.jsonArray.first().jsonPrimitive.content)
                }
                ProxyProtocol.HYSTERIA2 -> {
                    assertEquals("hysteria2", proxyOb["type"]?.jsonPrimitive?.content)
                    assertEquals("30000:30050", proxyOb["server_ports"]!!.jsonArray.first().jsonPrimitive.content)
                }
                else -> Unit
            }
        }
    }

    @Test
    fun clashYamlAndSingBoxJsonSupportPhase2Protocols() {
        val yaml = """
            proxies:
              - name: any-1
                type: anytls
                server: 198.51.100.1
                port: 443
                password: pw
                sni: example.com
              - name: stls-1
                type: shadowtls
                server: 198.51.100.2
                port: 443
                version: 3
                password: pw2
                sni: www.bing.com
              - name: ssh-1
                type: ssh
                server: 198.51.100.3
                port: 22
                username: alice
                password: secret
              - name: snell-6
                type: snell
                server: 198.51.100.4
                port: 443
                version: 6
                psk: mypsk
                mode: default
              - name: hy-1
                type: hysteria
                server: 198.51.100.5
                port: 443
                ports: 20000-20010
                auth-str: auth1
                up: 40 Mbps
                down: 200 Mbps
                obfs: xpluspw
                sni: example.com
        """.trimIndent()
        val parsedYaml = SubscriptionParser.parseContent(yaml)
        assertEquals(5, parsedYaml.size)
        assertEquals(ProxyProtocol.ANYTLS, parsedYaml[0].config.protocol)
        assertEquals(ProxyProtocol.SHADOWTLS, parsedYaml[1].config.protocol)
        assertEquals(ProxyProtocol.SSH, parsedYaml[2].config.protocol)
        assertEquals(ProxyProtocol.SNELL, parsedYaml[3].config.protocol)
        assertEquals(6, parsedYaml[3].config.protocolVersion)
        assertEquals(ProxyProtocol.HYSTERIA, parsedYaml[4].config.protocol)
        assertEquals(listOf("20000-20010"), parsedYaml[4].config.serverPorts)

        val sbJson = """{"outbounds":[
            {"type":"anytls","tag":"sb-any","server":"198.51.100.10","server_port":443,"password":"p","tls":{"enabled":true,"server_name":"ex.com"}},
            {"type":"shadowtls","tag":"sb-stls","server":"198.51.100.11","server_port":443,"version":2,"password":"p","tls":{"enabled":true,"server_name":"ex.com"}},
            {"type":"ssh","tag":"sb-ssh","server":"198.51.100.12","server_port":22,"user":"u","password":"p"},
            {"type":"snell","tag":"sb-snell","server":"198.51.100.13","server_port":443,"version":4,"psk":"p","obfs_mode":"tls","obfs_host":"bing.com"},
            {"type":"hysteria","tag":"sb-hy","server":"198.51.100.14","server_port":443,"up_mbps":50,"down_mbps":100,"auth_str":"a","tls":{"enabled":true,"server_name":"ex.com"}}
        ]}"""
        val parsedJson = SubscriptionParser.parseContent(sbJson)
        assertEquals(5, parsedJson.size)
    }
}
