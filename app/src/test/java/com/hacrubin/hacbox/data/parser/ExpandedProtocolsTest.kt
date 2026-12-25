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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class ExpandedProtocolsTest {
    @Test
    fun masqueScalarAddressAndNaiveUdpFlags() {
        val node = SubscriptionParser.parseContent(
            """{"outbounds":[{"type":"masque","server":"proxy.example","server_port":2408,"local_address":"10.20.30.40/32","transport":"h2"}]}""",
        ).single()
        assertEquals(listOf("10.20.30.40/32"), node.config.masqueLocalAddresses)
        assertEquals("h2", node.config.masqueNetwork)
        for ((flags, expected) in listOf(
            "udp: true" to false, "udp: true, udp-over-tcp: false" to false,
            "udp: false, udp-over-tcp: true" to false, "udp: true, udp-over-tcp: true" to true,
        )) {
            val yaml = "proxies:\n  - {name: N, type: naive, server: n.example, port: 443, username: u, password: p, $flags}\n"
            assertEquals(flags, expected, SubscriptionParser.parseContent(yaml).single().config.naiveUot)
        }
    }

    @Test
    fun naiveUotWireVersionSurvivesShareAndBuild() {
        val clash = "proxies:\n  - {name: N, type: naive, server: n.example, port: 443, username: u, password: p, insecure-concurrency: 3, udp: true, udp-over-tcp: true"
        val native = """{"outbounds":[{"type":"naive","server":"n.example","server_port":443,"username":"u","password":"p","insecure_concurrency":3,"udp_over_tcp":"""
        for ((raw, version) in listOf(
            "$clash}" to "1",
            "$clash, udp-over-tcp-version: 2}" to "2",
            "${native}true}]}" to "2",
            """$native{"enabled":true,"version":1}}]}""" to "1",
        )) {
            val p = SubscriptionParser.parseContent(raw).single()
            val link = ShareLinkParser.exportLink(p.name, p.config)
            val roundTrip = ShareLinkParser.parseLine(link)!!.config
            for (cfg in listOf(p.config, roundTrip)) {
                val built = SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("node" to cfg), AppSettings())
                val outbounds = Json.parseToJsonElement(built).jsonObject["outbounds"]!!.jsonArray
                val ob = outbounds.first { it.jsonObject["type"]!!.jsonPrimitive.content == "naive" }.jsonObject
                assertEquals(3, cfg.naiveInsecureConcurrency)
                assertEquals("3", ob["insecure_concurrency"]!!.jsonPrimitive.content)
                assertEquals(version, ob["udp_over_tcp"]!!.jsonObject["version"]!!.jsonPrimitive.content)
            }
        }
    }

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
            "masque://198.51.100.14:2408?private_key=PRIV&public_key=PUB&address=172.16.0.2/32,2606:4700:110::2/128&mtu=1280&network=h2&congestion-controller=cubic#MQ1",
        )
        assertNotNull(masque)
        assertEquals(ProxyProtocol.MASQUE, masque!!.config.protocol)
        assertEquals("PUB", masque.config.masquePublicKey)
        assertEquals(2, masque.config.masqueLocalAddresses.size)
        assertEquals("h2", masque.config.masqueNetwork)
        assertEquals("cubic", masque.config.congestionControl)
        assertEquals("", masque.config.sni)
        val masqueRe = ShareLinkParser.parseLine(ShareLinkParser.exportLink(masque.name, masque.config))!!
        assertEquals("PUB", masqueRe.config.masquePublicKey)
        assertEquals("h2", masqueRe.config.masqueNetwork)
        assertEquals("", masqueRe.config.sni)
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
                network: h2
                congestion-controller: cubic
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
        val masqueOb = root["outbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "masque" }.jsonObject
        assertEquals("h2", masqueOb["transport"]!!.jsonPrimitive.content)
        assertNull(masqueOb["tls"]!!.jsonObject["server_name"])
    }

    private fun ByteArrayOutputStream.writeQuicVarInt(v: Long) {
        when {
            v < (1L shl 6) -> write(v.toInt())
            v < (1L shl 14) -> {
                write((0x40 or ((v shr 8).toInt() and 0x3F)))
                write((v and 0xFF).toInt())
            }
            else -> {
                write((0x80 or ((v shr 24).toInt() and 0x3F)))
                write(((v shr 16) and 0xFF).toInt())
                write(((v shr 8) and 0xFF).toInt())
                write((v and 0xFF).toInt())
            }
        }
    }

    private fun ByteArrayOutputStream.writeTTTLV(tag: Long, value: ByteArray) {
        writeQuicVarInt(tag)
        writeQuicVarInt(value.size.toLong())
        write(value)
    }

    private fun ByteArrayOutputStream.writeProtoVarint(vInit: Long) {
        var v = vInit
        while (v >= 0x80L) {
            write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        write(v.toInt())
    }

    private fun ByteArrayOutputStream.writeProtoBytes(fieldNum: Int, value: ByteArray) {
        writeProtoVarint(((fieldNum.toLong() shl 3) or 2L))
        writeProtoVarint(value.size.toLong())
        write(value)
    }

    private fun ByteArrayOutputStream.writeProtoVarintField(fieldNum: Int, value: Long) {
        writeProtoVarint(fieldNum.toLong() shl 3)
        writeProtoVarint(value)
    }

    @Test
    fun protocolReviewRegressionCases() {
        // 1. Mieru multi-port first-pair parity, profile= export, and official mieru:// protobuf import.
        val multiMieru = ShareLinkParser.parseLine(
            "mierus://u+1:p+1%2520x@198.51.100.12?port=8000&protocol=TCP&port=9000&protocol=UDP&profile=p1#MieruMulti",
        )
        assertNotNull(multiMieru)
        assertEquals("u+1", multiMieru!!.config.username)
        assertEquals("p+1%20x", multiMieru.config.password)
        assertEquals(8000, multiMieru.config.serverPort)
        assertEquals("TCP", multiMieru.config.mieruTransport)
        val exportedMieru = ShareLinkParser.exportLink("MyProfile", multiMieru.config)
        assertTrue("exported mierus:// must carry profile=: $exportedMieru", exportedMieru.contains("profile=MyProfile"))
        val reMieru = ShareLinkParser.parseLine(exportedMieru)
        assertEquals("p+1%20x", reMieru!!.config.password)

        val userPb = ByteArrayOutputStream().apply {
            writeProtoBytes(1, "alice".toByteArray())
            writeProtoBytes(2, "p+2%20pass".toByteArray())
        }.toByteArray()
        val bindingPb = ByteArrayOutputStream().apply {
            writeProtoVarintField(2, 1L) // UDP
            writeProtoBytes(3, "2012-2022".toByteArray())
        }.toByteArray()
        val srvPb = ByteArrayOutputStream().apply {
            writeProtoBytes(2, "mieru.example".toByteArray())
            writeProtoBytes(3, bindingPb)
        }.toByteArray()
        val muxPb = ByteArrayOutputStream().apply {
            writeProtoVarintField(1, 4L) // MULTIPLEXING_HIGH
        }.toByteArray()
        val p1 = ByteArrayOutputStream().apply { writeProtoBytes(1, "inactive".toByteArray()) }.toByteArray()
        val p2 = ByteArrayOutputStream().apply {
            writeProtoBytes(1, "active-node".toByteArray())
            writeProtoBytes(2, userPb)
            writeProtoBytes(3, srvPb)
            writeProtoVarintField(4, 1380L)
            writeProtoBytes(5, muxPb)
            writeProtoVarintField(6, 2L) // HANDSHAKE_NO_WAIT
        }.toByteArray()
        val cfgPb = ByteArrayOutputStream().apply {
            writeProtoBytes(1, p1)
            writeProtoBytes(1, p2)
            writeProtoBytes(2, "active-node".toByteArray())
        }.toByteArray()
        val mieruPb = ShareLinkParser.parseLine("mieru://${Base64.getEncoder().encodeToString(cfgPb)}")
        assertNotNull(mieruPb)
        assertEquals("active-node", mieruPb!!.name)
        assertEquals("mieru.example", mieruPb.config.server)
        assertEquals(2012, mieruPb.config.serverPort)
        assertEquals("2012-2022", mieruPb.config.mieruPortRange)
        assertEquals("UDP", mieruPb.config.mieruTransport)
        assertEquals("p+2%20pass", mieruPb.config.password)
        assertEquals("MULTIPLEXING_HIGH", mieruPb.config.mieruMultiplexing)
        assertEquals("HANDSHAKE_NO_WAIT", mieruPb.config.mieruHandshakeMode)
        assertEquals(1380, mieruPb.config.mieruMtu)

        // 1b. Mieru protobuf with ClientDialer (field 8) preserves front-proxy end-to-end and fails closed on invalid dialer.
        val dialerAuthPb = ByteArrayOutputStream().apply {
            writeProtoBytes(1, "frontuser".toByteArray())
            writeProtoBytes(2, "frontpass+1".toByteArray())
        }.toByteArray()
        val dialerPb = ByteArrayOutputStream().apply {
            writeProtoVarintField(1, 1L) // SOCKS5_PROXY_PROTOCOL
            writeProtoBytes(2, "198.51.100.88".toByteArray())
            writeProtoVarintField(3, 1080L)
            writeProtoVarintField(4, 1L) // socks5UDPAssociate = true
            writeProtoBytes(5, dialerAuthPb)
        }.toByteArray()
        val pDialer = ByteArrayOutputStream().apply {
            writeProtoBytes(1, "mieru-chained".toByteArray())
            writeProtoBytes(2, userPb)
            writeProtoBytes(3, srvPb)
            writeProtoBytes(8, dialerPb)
        }.toByteArray()
        val cfgDialerPb = ByteArrayOutputStream().apply {
            writeProtoBytes(1, pDialer)
            writeProtoBytes(2, "mieru-chained".toByteArray())
        }.toByteArray()
        val mieruDialer = ShareLinkParser.parseLine("mieru://${Base64.getEncoder().encodeToString(cfgDialerPb)}")
        assertNotNull(mieruDialer)
        assertEquals("socks5", mieruDialer!!.config.mieruDialerProtocol)
        assertEquals("198.51.100.88", mieruDialer.config.mieruDialerHost)
        assertEquals(1080, mieruDialer.config.mieruDialerPort)
        assertTrue(mieruDialer.config.mieruDialerUdpAssociate)
        assertEquals("frontuser", mieruDialer.config.mieruDialerUsername)
        assertEquals("frontpass+1", mieruDialer.config.mieruDialerPassword)
        val exportedDialerLink = ShareLinkParser.exportLink(mieruDialer.name, mieruDialer.config)
        assertTrue("Mieru with front-proxy dialer must export as mieru:// protobuf", exportedDialerLink.startsWith("mieru://"))
        val reDialer = ShareLinkParser.parseLine(exportedDialerLink)
        assertNotNull(reDialer)
        assertEquals("198.51.100.88", reDialer!!.config.mieruDialerHost)
        assertEquals(1080, reDialer.config.mieruDialerPort)
        assertTrue(reDialer.config.mieruDialerUdpAssociate)
        assertEquals("frontuser", reDialer.config.mieruDialerUsername)
        assertEquals("frontpass+1", reDialer.config.mieruDialerPassword)
        val mieruDialerJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("n-md" to mieruDialer.config), AppSettings())
        val reParsedMieruJson = SubscriptionParser.parseContent(mieruDialerJson)
        assertEquals(1, reParsedMieruJson.size)
        assertEquals("socks5", reParsedMieruJson[0].config.mieruDialerProtocol)
        assertEquals("198.51.100.88", reParsedMieruJson[0].config.mieruDialerHost)
        assertEquals(1080, reParsedMieruJson[0].config.mieruDialerPort)
        assertTrue(reParsedMieruJson[0].config.mieruDialerUdpAssociate)

        val badDialerPb = ByteArrayOutputStream().apply {
            writeProtoVarintField(1, 2L) // unsupported protocol
            writeProtoBytes(2, "198.51.100.88".toByteArray())
            writeProtoVarintField(3, 1080L)
        }.toByteArray()
        val pBadDialer = ByteArrayOutputStream().apply {
            writeProtoBytes(1, "bad-dialer".toByteArray())
            writeProtoBytes(2, userPb)
            writeProtoBytes(3, srvPb)
            writeProtoBytes(8, badDialerPb)
        }.toByteArray()
        val cfgBadDialerPb = ByteArrayOutputStream().apply { writeProtoBytes(1, pBadDialer) }.toByteArray()
        assertNull(ShareLinkParser.parseLine("mieru://${Base64.getEncoder().encodeToString(cfgBadDialerPb)}"))

        // 2. Official TrustTunnel deep link (tt://?<base64url-TLV>) + strict version & tls_profile checks.
        val tlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x01))
            writeTTTLV(0x01, "vpn.example.com".toByteArray())
            writeTTTLV(0x02, "198.51.100.30:8443".toByteArray())
            writeTTTLV(0x02, "[2001:db8::30]:8443".toByteArray())
            writeTTTLV(0x03, "cdn.example.org".toByteArray())
            writeTTTLV(0x05, "premium".toByteArray())
            writeTTTLV(0x06, "s3cret+Pass%20!".toByteArray())
            writeTTTLV(0x07, byteArrayOf(0x01))
            writeTTTLV(0x09, byteArrayOf(0x02))
            writeTTTLV(0x0C, "TT-Official-QR".toByteArray())
            writeTTTLV(0x10, byteArrayOf(0x03)) // firefox
            writeTTTLV(0x3E, "unknown-future-tag".toByteArray())
        }.toByteArray()
        val ttQr = ShareLinkParser.parseLine("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(tlv)}")
        assertNotNull(ttQr)
        assertEquals("TT-Official-QR", ttQr!!.name)
        assertEquals("198.51.100.30", ttQr.config.server)
        assertEquals(8443, ttQr.config.serverPort)
        assertEquals("cdn.example.org", ttQr.config.sni)
        assertEquals("premium", ttQr.config.username)
        assertEquals("s3cret+Pass%20!", ttQr.config.password)
        assertTrue(ttQr.config.allowInsecure)
        assertTrue(ttQr.config.trustTunnelQuic)
        assertEquals("firefox", ttQr.config.utlsFingerprint)

        val badProfileTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x01, "vpn.example.com".toByteArray())
            writeTTTLV(0x02, "198.51.100.30:443".toByteArray())
            writeTTTLV(0x05, "u".toByteArray())
            writeTTTLV(0x06, "p".toByteArray())
            writeTTTLV(0x10, byteArrayOf(0x99.toByte()))
        }.toByteArray()
        assertNull(ShareLinkParser.parseLine("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(badProfileTlv)}"))

        // 2b. TrustTunnel tag 0x08 (DER cert pinning), QUIC+uTLS builder safety, and tag 0x0E v2 pure-subscription QR.
        // Synthetic self-signed test-only CN=tt.example X.509 DER certificate (no private key).
        val testCertDer = Base64.getDecoder().decode(
            "MIIBVTCB/aADAgECAgEBMAoGCCqGSM49BAMCMBUxEzARBgNVBAMTCnR0LmV4YW1wbGUwHhcNMjUwMTAxMDAwMDAwWhcNMzUwMTAxMDAwMDAw" +
                "WjAVMRMwEQYDVQQDEwp0dC5leGFtcGxlMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEX4quj9XgS6wB8lPT11euo5xbbmv/vOx5pXmWjBZac0m2" +
                "PMYQqYriivSUIt2zy/lT6+6cRz5CxzojppuaUu86/6M+MDwwDgYDVR0PAQH/BAQDAgeAMBMGA1UdJQQMMAoGCCsGAQUFBwMBMBUGA1UdEQQOMAyC" +
                "CnR0LmV4YW1wbGUwCgYIKoZIzj0EAwIDRwAwRAIgBchnu+SHpVFWaN1iFhG+xl/ZEu4fsKu4IMrIM9zo05YCIGK6bUugZ+wxI4/lmRA0568cqfLE" +
                "/Axqk7uzLEhlBw35",
        )
        val ttWithCertTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x01))
            writeTTTLV(0x01, "tt.example".toByteArray())
            writeTTTLV(0x02, "198.51.100.31:443".toByteArray())
            writeTTTLV(0x05, "alice".toByteArray())
            writeTTTLV(0x06, "secret".toByteArray())
            writeTTTLV(0x08, testCertDer)
            writeTTTLV(0x09, byteArrayOf(0x02)) // http3 (QUIC)
            writeTTTLV(0x10, byteArrayOf(0x03)) // firefox
        }.toByteArray()
        val ttCertNode = ShareLinkParser.parseLine("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(ttWithCertTlv)}")
        assertNotNull(ttCertNode)
        assertTrue(ttCertNode!!.config.tlsCertificate.contains("-----BEGIN CERTIFICATE-----"))
        val ttBuiltJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("n-tt" to ttCertNode.config), AppSettings())
        val ttOb = Json.parseToJsonElement(ttBuiltJson).jsonObject["outbounds"]!!.jsonArray
            .first { it.jsonObject["type"]?.jsonPrimitive?.content == "trusttunnel" }.jsonObject
        val ttTls = ttOb["tls"]!!.jsonObject
        val ttCertArr = ttTls["certificate"]!!.jsonArray
        assertEquals(1, ttCertArr.size)
        assertTrue(ttCertArr[0].jsonPrimitive.content.contains("-----BEGIN CERTIFICATE-----"))
        assertNull("QUIC TrustTunnel builder must omit tls.utls", ttTls["utls"])

        val badCertTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x01, "tt.example".toByteArray())
            writeTTTLV(0x02, "198.51.100.31:443".toByteArray())
            writeTTTLV(0x05, "u".toByteArray())
            writeTTTLV(0x06, "p".toByteArray())
            writeTTTLV(0x08, byteArrayOf(0x30, 0x03, 0x01, 0x02, 0x03))
        }.toByteArray()
        assertNull(ShareLinkParser.parseLine("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(badCertTlv)}"))
        assertNull(ShareLinkParser.parseLine("trusttunnel://u:p@198.51.100.31:443?cert=NOT_VALID_CERT"))
        assertNull(
            ShareLinkParser.parseLine(
                "trusttunnel://u:p@198.51.100.31:443?cert=-----BEGIN%20CERTIFICATE-----%0AINVALID%0A-----END%20CERTIFICATE-----",
            ),
        )
        val validPem = "-----BEGIN CERTIFICATE-----\n${Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(testCertDer)}\n-----END CERTIFICATE-----"
        val ttValidCertLink = ShareLinkParser.parseLine(
            "trusttunnel://u:p@198.51.100.31:443?cert=${Base64.getUrlEncoder().withoutPadding().encodeToString(validPem.toByteArray())}",
        )
        assertNotNull(ttValidCertLink)
        assertTrue(ttValidCertLink!!.config.tlsCertificate.contains("-----BEGIN CERTIFICATE-----"))

        // Partially corrupt PEM (corrupt block before valid block) MUST fail closed.
        val mixedCorruptPem = "-----BEGIN CERTIFICATE-----\n!!!CORRUPT-BASE64!!!\n-----END CERTIFICATE-----\n$validPem"
        assertNull(
            ShareLinkParser.parseLine(
                "trusttunnel://u:p@198.51.100.31:443?cert=${Base64.getUrlEncoder().withoutPadding().encodeToString(mixedCorruptPem.toByteArray())}",
            ),
        )

        // Official TrustTunnel SubscriptionResponse JSON parsing (raw whitespace credentials + fail-closed bad/array cert).
        val ttSubJson = """
            {
              "version": 1,
              "hostname": "vpn.example.com",
              "address": "198.51.100.32:8443",
              "username": "  alice  ",
              "password": "  secret+1  ",
              "has_ipv6": true,
              "upstream_protocol": "http3",
              "anti_dpi": false,
              "skip_verification": false,
              "certificate": ${Json.encodeToString(kotlinx.serialization.serializer<String>(), validPem)},
              "custom_sni": "cdn.example.org",
              "tls_profile": "firefox",
              "name": "TT-Sub-JSON",
              "dns_upstreams": ["1.1.1.1"]
            }
        """.trimIndent()
        val ttSubNodes = SubscriptionParser.parseContent(ttSubJson)
        assertEquals(1, ttSubNodes.size)
        assertEquals("TT-Sub-JSON", ttSubNodes[0].name)
        assertEquals(ProxyProtocol.TRUSTTUNNEL, ttSubNodes[0].config.protocol)
        assertEquals("198.51.100.32", ttSubNodes[0].config.server)
        assertEquals(8443, ttSubNodes[0].config.serverPort)
        assertEquals("  alice  ", ttSubNodes[0].config.username)
        assertEquals("  secret+1  ", ttSubNodes[0].config.password)
        assertEquals("cdn.example.org", ttSubNodes[0].config.sni)
        assertTrue(ttSubNodes[0].config.trustTunnelQuic)
        assertEquals("firefox", ttSubNodes[0].config.utlsFingerprint)
        assertTrue(ttSubNodes[0].config.tlsCertificate.contains("-----BEGIN CERTIFICATE-----"))

        val badTtSubJson = """
            {
              "version": 1,
              "hostname": "vpn.example.com",
              "address": "198.51.100.32:8443",
              "username": "alice",
              "password": "secret",
              "upstream_protocol": "http2",
              "certificate": ${Json.encodeToString(kotlinx.serialization.serializer<String>(), mixedCorruptPem)}
            }
        """.trimIndent()
        assertTrue(SubscriptionParser.parseContent(badTtSubJson).isEmpty())

        val arrayCertTtSubJson = """
            {
              "version": 1,
              "hostname": "vpn.example.com",
              "address": "198.51.100.32:8443",
              "username": "alice",
              "password": "secret",
              "upstream_protocol": "http2",
              "certificate": [${Json.encodeToString(kotlinx.serialization.serializer<String>(), validPem)}]
            }
        """.trimIndent()
        assertTrue(SubscriptionParser.parseContent(arrayCertTtSubJson).isEmpty())

        val ttSubUrl = "https://ttuser:ttpass@sub.example.com/"
        val v2SubTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x02))
            writeTTTLV(0x0E, ttSubUrl.toByteArray())
        }.toByteArray()
        val v2SubLink = "tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(v2SubTlv)}"
        assertEquals(listOf(ttSubUrl), SubscriptionParser.extractSubscriptionUrls(v2SubLink))
        assertEquals(ttSubUrl, SubscriptionParser.extractSingleSubscriptionUrl(v2SubLink))
        assertNull(ShareLinkParser.parseLine(v2SubLink))

        val v1HybridTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x01))
            writeTTTLV(0x01, "tt.example".toByteArray())
            writeTTTLV(0x02, "198.51.100.31:443".toByteArray())
            writeTTTLV(0x05, "alice".toByteArray())
            writeTTTLV(0x06, "secret".toByteArray())
            writeTTTLV(0x0E, "https://sub.example.com/feed".toByteArray())
        }.toByteArray()
        val v1HybridLink = "tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(v1HybridTlv)}"
        assertEquals(listOf("https://sub.example.com/feed"), SubscriptionParser.extractSubscriptionUrls(v1HybridLink))
        assertNotNull(ShareLinkParser.parseLine(v1HybridLink))

        val httpSubTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x02))
            writeTTTLV(0x0E, "http://sub.example.com/insecure".toByteArray())
        }.toByteArray()
        assertTrue(SubscriptionParser.extractSubscriptionUrls("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(httpSubTlv)}").isEmpty())

        val v3SubTlv = ByteArrayOutputStream().apply {
            writeTTTLV(0x00, byteArrayOf(0x03))
            writeTTTLV(0x0E, ttSubUrl.toByteArray())
        }.toByteArray()
        assertTrue(SubscriptionParser.extractSubscriptionUrls("tt://?${Base64.getUrlEncoder().withoutPadding().encodeToString(v3SubTlv)}").isEmpty())

        // 3. OpenVPN <auth-user-pass> + <peer-fingerprint> + peer-fingerprint + sing-box JSON round-trip.
        val fp1 = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        val fp2 = "11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF:11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF"
        val normFp1 = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"
        val normFp2 = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff"
        val ovpnInline = """
            client
            dev tun
            proto udp
            remote 198.51.100.40 1194
            peer-fingerprint sha256:$fp1
            <peer-fingerprint>
            $fp2
            </peer-fingerprint>
            <auth-user-pass>
            ovpn-user+1
            ovpn-pass+2%20
            </auth-user-pass>
        """.trimIndent()
        val parsedOvpn = SubscriptionParser.parseContent(ovpnInline)
        assertEquals(1, parsedOvpn.size)
        val oc = parsedOvpn[0].config
        assertEquals("ovpn-user+1", oc.username)
        assertEquals("ovpn-pass+2%20", oc.password)
        // Inline <peer-fingerprint> XML blocks are extracted before line-by-line directives -> normalized [normFp2, normFp1].
        assertEquals(listOf(normFp2, normFp1), oc.ovpnPeerFingerprints)

        val ovpnRe = ShareLinkParser.parseLine(ShareLinkParser.exportLink(parsedOvpn[0].name, oc))
        assertNotNull(ovpnRe)
        assertEquals("ovpn-pass+2%20", ovpnRe!!.config.password)
        assertEquals(listOf(normFp2, normFp1), ovpnRe.config.ovpnPeerFingerprints)

        val rawFpConfig = oc.copy(ovpnPeerFingerprints = listOf(fp2, "SHA-256:$fp1", fp2))
        val builtJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("n-ovpn" to rawFpConfig), AppSettings())
        val ep = Json.parseToJsonElement(builtJson).jsonObject["endpoints"]!!.jsonArray[0].jsonObject
        val builtFps = ep["tls"]!!.jsonObject["peer_fingerprint"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf(normFp2, normFp1), builtFps)

        val reParsedFromJson = SubscriptionParser.parseContent(builtJson)
        assertEquals(1, reParsedFromJson.size)
        assertEquals(listOf(normFp2, normFp1), reParsedFromJson[0].config.ovpnPeerFingerprints)
    }
}
