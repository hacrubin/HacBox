package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ExpandedProtocolsTest {
    @Test
    fun shareLinksParseAndRoundTrip() {
        fun b64u(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

        val ssrBody = "198.51.100.10:8388:auth_aes128_md5:aes-256-cfb:tls1.2_ticket_auth:${b64u("ssrpass")}" +
            "/?obfsparam=${b64u("cdn.example.com")}&protoparam=${b64u("42:upass")}&remarks=${b64u("SSR-Node")}"
        val ssr = ShareLinkParser.parseLine("ssr://${b64u(ssrBody)}")
        assertNotNull(ssr)
        assertEquals(ProxyProtocol.SHADOWSOCKSR, ssr!!.config.protocol)
        assertEquals("SSR-Node", ssr.name)
        assertEquals("auth_aes128_md5", ssr.config.ssrProtocol)
        assertEquals("cdn.example.com", ssr.config.ssrObfsParam)
        val ssrRe = ShareLinkParser.parseLine(ShareLinkParser.exportLink(ssr.name, ssr.config))
        assertEquals("auth_aes128_md5", ssrRe!!.config.ssrProtocol)

        val juicity = ShareLinkParser.parseLine(
            "juicity://11111111-2222-3333-4444-555555555555:jpass@198.51.100.11:8443?congestion_control=bbr&sni=j.example&pinned_certchain_sha256=deadbeef#J1",
        )
        assertNotNull(juicity)
        assertEquals(ProxyProtocol.JUICITY, juicity!!.config.protocol)
        assertEquals("deadbeef", juicity.config.juicityPinnedCertSha256)
        assertEquals("deadbeef", ShareLinkParser.parseLine(ShareLinkParser.exportLink(juicity.name, juicity.config))!!.config.juicityPinnedCertSha256)

        val mieru = ShareLinkParser.parseLine(
            "mierus://alice:msecret@198.51.100.12?port=2012-2022&protocol=UDP&multiplexing=MULTIPLEXING_HIGH&mtu=1380#M1",
        )
        assertNotNull(mieru)
        assertEquals(ProxyProtocol.MIERU, mieru!!.config.protocol)
        assertEquals("2012-2022", mieru.config.mieruPortRange)
        assertEquals("UDP", mieru.config.mieruTransport)
        assertEquals("2012-2022", ShareLinkParser.parseLine(ShareLinkParser.exportLink(mieru.name, mieru.config))!!.config.mieruPortRange)

        val tt = ShareLinkParser.parseLine(
            "trusttunnel://bob:ttpass@198.51.100.13:443?quic=1&sni=tt.example&cc=bbr&fp=chrome&health_check=1#TT1",
        )
        assertNotNull(tt)
        assertEquals(ProxyProtocol.TRUSTTUNNEL, tt!!.config.protocol)
        assertTrue(tt.config.trustTunnelQuic)
        assertTrue(tt.config.trustTunnelHealthCheck)
        assertTrue(ShareLinkParser.parseLine(ShareLinkParser.exportLink(tt.name, tt.config))!!.config.trustTunnelQuic)

        val masque = ShareLinkParser.parseLine(
            "masque://198.51.100.14:2408?private_key=PRIV&public_key=PUB&address=172.16.0.2/32,2606:4700:110::2/128&mtu=1280#MQ1",
        )
        assertNotNull(masque)
        assertEquals(ProxyProtocol.MASQUE, masque!!.config.protocol)
        assertEquals("PUB", masque.config.masquePublicKey)
        assertEquals(2, masque.config.masqueLocalAddresses.size)
        assertEquals("PUB", ShareLinkParser.parseLine(ShareLinkParser.exportLink(masque.name, masque.config))!!.config.masquePublicKey)
    }

    @Test
    fun ovpnClashYamlAndSingBoxBuilder() {
        val ovpnRaw = """
            client
            dev tun
            proto udp
            remote 198.51.100.15 1194
            cipher AES-256-GCM
            auth SHA256
            key-direction 1
            verify-x509-name vpn.example name
            <ca>
            -----BEGIN CERTIFICATE-----
            TESTCA
            -----END CERTIFICATE-----
            </ca>
            <tls-crypt>
            -----BEGIN OpenVPN Static key V1-----
            TESTKEY
            -----END OpenVPN Static key V1-----
            </tls-crypt>
        """.trimIndent()
        val ovpnList = SubscriptionParser.parseContent(ovpnRaw)
        assertEquals(1, ovpnList.size)
        assertEquals(ProxyProtocol.OPENVPN, ovpnList[0].config.protocol)
        assertEquals("tls_crypt", ovpnList[0].config.ovpnTlsCryptType)
        assertEquals("client", ovpnList[0].config.ovpnKeyDirection)
        assertTrue(ovpnList[0].config.ovpnCaCert.contains("TESTCA"))

        val clashYaml = """
            proxies:
              - name: C-SSR
                type: ssr
                server: 198.51.100.20
                port: 8388
                cipher: chacha20-ietf
                password: pass
                protocol: auth_chain_a
                obfs: tls1.2_ticket_auth
              - name: C-Juicity
                type: juicity
                server: 198.51.100.21
                port: 8443
                uuid: 11111111-2222-3333-4444-555555555555
                password: jpass
              - name: C-Mieru
                type: mieru
                server: 198.51.100.22
                port-range: 2012-2022
                transport: TCP
                username: alice
                password: secret
              - name: C-TT
                type: trusttunnel
                server: 198.51.100.23
                port: 443
                username: bob
                password: secret
                quic: true
              - name: C-Masque
                type: masque
                server: 198.51.100.24
                port: 2408
                private-key: PRIV
                public-key: PUB
                ip: 172.16.0.2
        """.trimIndent()
        val clashList = SubscriptionParser.parseContent(clashYaml)
        assertEquals(5, clashList.size)

        val entries = clashList.mapIndexed { idx, p -> "n-$idx" to p.config } + ("n-ovpn" to ovpnList[0].config)
        val batchJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(entries, AppSettings())
        val root = Json.parseToJsonElement(batchJson).jsonObject
        val endpoints = root["endpoints"]!!.jsonArray
        assertEquals(1, endpoints.size)
        assertEquals("openvpn-client", endpoints[0].jsonObject["type"]!!.jsonPrimitive.content)
        val obTypes = root["outbounds"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content }.toSet()
        for (want in listOf("shadowsocksr", "juicity", "mieru", "trusttunnel", "masque")) {
            assertTrue("missing outbound type $want in $obTypes", want in obTypes)
        }
    }
}
