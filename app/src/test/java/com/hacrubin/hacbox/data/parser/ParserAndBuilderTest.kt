package com.hacrubin.hacbox.data.parser

import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.sync.CloudSyncMapper
import com.hacrubin.hacbox.service.UnderlyingNetworkSnapshot
import com.hacrubin.hacbox.service.UnderlyingNetworkStateMachine
import com.hacrubin.hacbox.service.filterPhysicalDnsServers
import com.hacrubin.hacbox.service.urlTestFailureDetail
import java.net.InetAddress
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.hacrubin.hacbox.ui.screens.QrCodeDecoder
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserAndBuilderTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun realityTestKey(seed: Int): String = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32) { (it + seed).toByte() })

    @Test
    fun vlessEncryptionAndEarlyDataSurviveImportAndExport() {
        val link = "vless://11111111-2222-3333-4444-555555555555@example.com:443?" +
            "encryption=mlkem768x25519plus.native.1rtt.test&type=ws&path=%2Fws%3Fed%3D2048%26sig%3Da%252Fb"
        val node = ShareLinkParser.parseLine(link)!!
        val cfg = ShareLinkParser.parseLine(ShareLinkParser.exportLink(node.name, node.config))!!.config
        val raw = SingBoxConfigBuilder.buildRuntimeConfig(cfg, AppSettings(), emptyList())
        val proxy = json.parseToJsonElement(raw).jsonObject["outbounds"]!!.jsonArray
            .first { it.jsonObject["type"]?.jsonPrimitive?.content == "vless" }.jsonObject
        assertEquals("mlkem768x25519plus.native.1rtt.test", proxy["encryption"]!!.jsonPrimitive.content)
        val transport = proxy["transport"]!!.jsonObject
        assertEquals("/ws?sig=a%2Fb", transport["path"]!!.jsonPrimitive.content)
        assertEquals(2048, transport["max_early_data"]!!.jsonPrimitive.int)
        assertEquals("Sec-WebSocket-Protocol", transport["early_data_header_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun realmCredentialsAreSeparateFromNodePassword() {
        val link = "hysteria2+realm://login%3Atoken@example.com/lab?auth=p%2Bq&stun=a:3478&stun=b:3478"
        val node = ShareLinkParser.parseLine(link)!!
        val cfg = ShareLinkParser.parseLine(ShareLinkParser.exportLink(node.name, node.config))!!.config
        assertEquals("login:token", cfg.realmToken)
        assertEquals("p+q", cfg.password)
        assertEquals(listOf("a:3478", "b:3478"), cfg.realmStun)
        val raw = SingBoxConfigBuilder.buildRuntimeConfig(cfg, AppSettings(), emptyList())
        val proxy = json.parseToJsonElement(raw).jsonObject["outbounds"]!!.jsonArray
            .first { it.jsonObject["type"]?.jsonPrimitive?.content == "hysteria2" }.jsonObject
        assertEquals("lab", proxy["realm"]!!.jsonObject["realm_id"]!!.jsonPrimitive.content)
        assertFalse(proxy.containsKey("server"))
        assertFalse(proxy.containsKey("server_port"))
    }

    @Test
    fun userspaceVpnEndpointsPreserveTheirOptions() {
        val conf = """
            [Interface]
            Address = 10.0.0.2/32
            PrivateKey = private
            Jc = 4
            S4 = 8
            H1 = 10000-20000
            [Peer]
            PublicKey = peer
            Endpoint = gateway.example:51820
        """.trimIndent()
        val wg = SubscriptionParser.parseContent(conf, "AWG").single().config
        val oc = ShareLinkParser.parseLine("openconnect://a:b@gateway.example:443/group?flavor=gp&no_udp=1")!!.config
        for ((cfg, type) in listOf(wg to "amneziawg", oc to "openconnect")) {
            val raw = SingBoxConfigBuilder.buildRuntimeConfig(cfg, AppSettings(), emptyList())
            val ep = json.parseToJsonElement(raw).jsonObject["endpoints"]!!.jsonArray.single().jsonObject
            assertEquals(type, ep["type"]!!.jsonPrimitive.content)
            val imported = SubscriptionParser.parseContent(raw, nodesOnly = true).single().config
            assertEquals(cfg.wgAmnezia, imported.wgAmnezia)
            assertEquals(cfg.ocPath, imported.ocPath)
            assertEquals(cfg.ocNoUdp, imported.ocNoUdp)
        }
        assertEquals("10000-20000", wg.wgAmnezia["h1"])
        assertEquals("", ShareLinkParser.exportLink("OC", oc.copy(ocKey = "do-not-export")))
    }

    @Test
    fun reviewFixRegressionsAcrossParsersAndBuilder() {
        // 1. Invalid Realm URL, embedded userinfo, or missing realmId must return "" on export; scheme-less URL normalizes server_url.
        val badRealm = ProxyConfig(protocol = ProxyProtocol.HYSTERIA2, realmUrl = "http://bad host:443", realmId = "lab")
        assertEquals("", ShareLinkParser.exportLink("BadRealm", badRealm))
        val emptyIdRealm = ProxyConfig(protocol = ProxyProtocol.HYSTERIA2, realmUrl = "https://coord.example", realmId = "")
        assertEquals("", ShareLinkParser.exportLink("EmptyId", emptyIdRealm))
        val leakRealm = ProxyConfig(protocol = ProxyProtocol.HYSTERIA2, server = "fallback.example", realmUrl = "https://demo:synthetic@coord.example:443", realmId = "lab", realmToken = "unit")
        assertFalse(ShareLinkParser.exportLink("unit", leakRealm).contains("synthetic@"))
        val schemeLessRealm = ProxyConfig(protocol = ProxyProtocol.HYSTERIA2, server = "fallback.example", realmUrl = "coord.example:443", realmId = "lab", realmToken = "unit", password = "unit")
        val builtRealm = json.parseToJsonElement(SingBoxConfigBuilder.buildUrlTestConfig(schemeLessRealm, AppSettings())).jsonObject
        val realmOb = builtRealm["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertEquals("https://coord.example:443", realmOb["realm"]!!.jsonObject["server_url"]!!.jsonPrimitive.content)
        val v6Realm = ProxyConfig(protocol = ProxyProtocol.HYSTERIA2, realmUrl = "https://[2001:db8::1]:8443", realmId = "lab", realmToken = "tok")
        assertTrue(ShareLinkParser.exportLink("V6", v6Realm).contains("@[2001:db8::1]:8443/lab"))

        // 2. Hysteria2 peer SNI alias works; pinSHA256 links are rejected explicitly (Option A).
        val hyPeer = ShareLinkParser.parseLine("hy2://pw@hy.example:443?peer=alt.example#Peer")!!
        assertEquals("alt.example", hyPeer.config.sni)
        assertNull(ShareLinkParser.parseLine("hy2://pw@hy.example:443?insecure=1&pinSHA256=" + "11".repeat(32) + "#Pin"))

        // 3. Bare OpenConnect exports cleanly without empty ":@" or trailing "/".
        val ocBare = ShareLinkParser.parseLine("openconnect://oc.example:443?flavor=anyconnect#Bare")!!
        val exportedOc = ShareLinkParser.exportLink(ocBare.name, ocBare.config)
        assertFalse(exportedOc.contains(":@"))
        assertFalse(exportedOc.contains(":443/?"))
        assertEquals("", ShareLinkParser.parseLine(exportedOc)!!.config.ocPath)

        // 4. Negative ed is clamped to 0 without injecting default header; ed=0 without eh stays empty.
        val wsZero = ShareLinkParser.parseLine("vless://11111111-2222-3333-4444-555555555555@example.com:443?type=ws&ed=0#Zero")!!
        assertEquals(0, wsZero.config.wsEarlyData)
        assertEquals("", wsZero.config.wsEarlyDataHeader)

        // 5. Clash kebab-case xmux / download-settings normalization, conflicting TLS aliases fail closed, & amnezia-wg-option null filtering.
        val clashYaml = """
            proxies:
              - name: XH-Kebab
                type: vless
                server: up.example
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /up
                  xmux:
                    max-concurrency: "8-16"
                    c-max-reuse-times: 32
                  download-settings:
                    server: down.example
                    port: 8443
                    tls: true
                    servername: dl.example
                    tls-settings:
                      allow-insecure: false
                      skip-cert-verify: true
                      sni: secondary.example
                      server-name: primary.example
                    xhttp-opts:
                      path: /dl
              - name: XH-Conflict-Rev
                type: vless
                server: up.example
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /up
                  download-settings:
                    server: down.example
                    port: 8443
                    security: tls
                    tls-settings:
                      skip-cert-verify: true
                      allow-insecure: false
              - name: AWG-Null
                type: wireguard
                server: 198.51.100.1
                port: 51820
                private-key: PRIV
                public-key: PUB
                amnezia-wg-option:
                  jc: 5
                  jmin: null
        """.trimIndent()
        val parsed = SubscriptionParser.parseContent(clashYaml)
        assertEquals(3, parsed.size)
        val xhExtra = json.parseToJsonElement(parsed[0].config.xhttpExtra).jsonObject
        assertEquals("8-16", xhExtra["xmux"]!!.jsonObject["maxConcurrency"]!!.jsonPrimitive.content)
        val dlObj = xhExtra["downloadSettings"]!!.jsonObject
        assertEquals("down.example", dlObj["address"]!!.jsonPrimitive.content)
        assertEquals("primary.example", dlObj["tlsSettings"]!!.jsonObject["serverName"]!!.jsonPrimitive.content)
        assertFalse(dlObj["tlsSettings"]!!.jsonObject["allowInsecure"]!!.jsonPrimitive.boolean)
        assertEquals("/dl", dlObj["xhttpSettings"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        val revDl = json.parseToJsonElement(parsed[1].config.xhttpExtra).jsonObject["downloadSettings"]!!.jsonObject
        assertFalse(revDl["tlsSettings"]!!.jsonObject["allowInsecure"]!!.jsonPrimitive.boolean)
        assertEquals(mapOf("jc" to "5"), parsed[2].config.wgAmnezia)

        // 6. VLESS Encryption + XTLS Vision conflict clears flow in SingBoxConfigBuilder.
        val conflictCfg = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
            vlessEncryption = "mlkem768x25519plus.native.1rtt.test",
            flow = "xtls-rprx-vision",
            transport = "tcp",
            tlsEnabled = true,
        )
        val built = json.parseToJsonElement(SingBoxConfigBuilder.buildRuntimeConfig(conflictCfg, AppSettings(), emptyList())).jsonObject
        val vlessOb = built["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertFalse(vlessOb.containsKey("flow"))
        assertEquals("mlkem768x25519plus.native.1rtt.test", vlessOb["encryption"]!!.jsonPrimitive.content)
    }

    @Test
    fun parseVlessRealityAndBuildSingBox114Config() {
        val link = "vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com&fp=chrome&pbk=${realityTestKey(1)}&sid=abcd&type=tcp#Tokyo-Reality"
        val parsed = ShareLinkParser.parseLine(link)
        assertNotNull(parsed)
        assertEquals("Tokyo-Reality", parsed!!.name)
        assertEquals(ProxyProtocol.VLESS, parsed.config.protocol)
        assertTrue(parsed.config.realityEnabled)
        assertEquals(realityTestKey(1), parsed.config.realityPublicKey)

        val configStr = SingBoxConfigBuilder.buildRuntimeConfig(
            config = parsed.config,
            settings = AppSettings(outboundMode = OutboundMode.RULE),
            rules = listOf(RoutingRuleEntity(name = "CN", domainSuffixes = "cn, baidu.com", outbound = "direct")),
        )
        val root = json.parseToJsonElement(configStr).jsonObject
        val logObj = root["log"]!!.jsonObject
        assertEquals("info", logObj["level"]!!.jsonPrimitive.content)
        // sing-box v1.14.6 LogOptions.DisableColor is json:"-" and must NEVER appear in JSON
        assertTrue(!logObj.containsKey("disable_color"))
        assertEquals("https://www.google.com/generate_204", AppSettings().urlTestUrl)
        assertEquals(20, AppSettings().urlTestConcurrency)
        assertNotNull(root["dns"])
        assertNotNull(root["inbounds"])
        assertNotNull(root["outbounds"])
        assertNotNull(root["route"])
        val tun = root["inbounds"]!!.jsonArray.first().jsonObject
        assertEquals("tun", tun["type"]!!.jsonPrimitive.content)
        assertNotNull(tun["address"])
    }

    @Test
    fun wireGuardUsesEndpointsInSingBox114() {
        val link = "wireguard://PRIVATE_KEY_BASE64@1.2.3.4:51820?publickey=PEER_PUB_KEY&address=10.0.0.2/32&mtu=1280#WG-Node"
        val parsed = ShareLinkParser.parseLine(link)
        assertNotNull(parsed)
        assertEquals(ProxyProtocol.WIREGUARD, parsed!!.config.protocol)

        val configStr = SingBoxConfigBuilder.buildRuntimeConfig(
            config = parsed.config,
            settings = AppSettings(),
            rules = emptyList(),
        )
        val root = json.parseToJsonElement(configStr).jsonObject
        val endpoints = root["endpoints"]!!.jsonArray
        assertEquals(1, endpoints.size)
        assertEquals("wireguard", endpoints.first().jsonObject["type"]!!.jsonPrimitive.content)
        // Outbounds must only have direct (no deprecated wireguard outbound)
        val outbounds = root["outbounds"]!!.jsonArray
        assertEquals(1, outbounds.size)
        assertEquals("direct", outbounds.first().jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun hysteria2AcceptsServerPortsWithoutSinglePort() {
        val raw = """
            {"outbounds":[{"type":"hysteria2","tag":"hy","server":"hy.example",
                "server_ports":["8000:8010","443:443"],"password":"demo","tls":{"enabled":true}}]}
        """.trimIndent()
        val cfg = SubscriptionParser.parseContent(raw, nodesOnly = true).single().config
        assertEquals(8000, cfg.serverPort)
        assertEquals(listOf("8000:8010", "443:443"), cfg.serverPorts)
    }

    @Test
    fun hysteria2KeepsHoppingAndUsesQuicTls() {
        val link = "hy2://user:p%2B%2F@[2001:db8::1]:443,8000-8010/?sni=hy.example&alpn=h3#test"
        val cfg = ShareLinkParser.parseLine(link)!!.config
        assertEquals(443, cfg.serverPort)
        assertEquals("user:p+/", cfg.password)
        assertEquals(listOf("443", "8000-8010"), cfg.serverPorts)
        val exported = ShareLinkParser.exportLink("test", cfg)
        val reimported = ShareLinkParser.parseLine(exported)!!.config
        assertEquals(cfg.serverPorts, reimported.serverPorts)
        assertEquals(listOf("h3"), reimported.alpn)
        assertNull(ShareLinkParser.parseLine(link.replace("8010", "7999")))

        val raw = SingBoxConfigBuilder.buildRuntimeConfig(
            cfg.copy(utlsFingerprint = "chrome"), AppSettings(), emptyList(),
        )
        val proxy = json.parseToJsonElement(raw).jsonObject["outbounds"]!!.jsonArray
            .first { it.jsonObject["type"]?.jsonPrimitive?.content == "hysteria2" }.jsonObject
        val tls = proxy["tls"]!!.jsonObject
        assertFalse(tls.containsKey("utls"))
        assertEquals("hy.example", tls["server_name"]!!.jsonPrimitive.content)
        assertEquals(listOf("443:443", "8000:8010"), proxy["server_ports"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun parseHysteria2AndShadowsocksAndClashYaml() {
        val hy2 = ShareLinkParser.parseLine("hy2://secret@hy.example.com:8443?sni=hy.example.com&obfs=salamander&obfs-password=obfspw#HY2-JP")
        assertNotNull(hy2)
        assertEquals(ProxyProtocol.HYSTERIA2, hy2!!.config.protocol)
        assertEquals("salamander", hy2.config.obfsType)

        val clashYaml = """
            proxies:
              - name: HK-Trojan
                type: trojan
                server: hk.example.com
                port: 443
                password: mypassword
                sni: hk.example.com
              - name: SG-SS
                type: ss
                server: sg.example.com
                port: 8388
                cipher: aes-256-gcm
                password: sspw
        """.trimIndent()
        val parsed = SubscriptionParser.parseContent(clashYaml)
        assertEquals(2, parsed.size)
        assertEquals(ProxyProtocol.TROJAN, parsed[0].config.protocol)
        assertEquals(ProxyProtocol.SHADOWSOCKS, parsed[1].config.protocol)
    }

    @Test
    fun detectSubscriptionUrlsVsHttpProxyLinksAndExtractTitle() {
        val subUrl = "https://sub.airport.example/api/v1/client/subscribe?token=abc123"
        assertEquals(listOf(subUrl), SubscriptionParser.extractSubscriptionUrls(subUrl))

        val subB64 = "sub://" + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(subUrl.toByteArray(Charsets.UTF_8))
        assertEquals(listOf(subUrl), SubscriptionParser.extractSubscriptionUrls(subB64))

        // Explicit HTTP proxy with credentials & no path/query must NOT be mistaken for a subscription
        val httpProxy = "http://user:pass@1.2.3.4:8080#MyHttpProxy"
        assertTrue(SubscriptionParser.extractSubscriptionUrls(httpProxy).isEmpty())

        // Regular proxy share link must NOT be treated as a subscription URL
        val vless = "vless://11111111-2222-3333-4444-555555555555@example.com:443#Node"
        assertTrue(SubscriptionParser.extractSubscriptionUrls(vless).isEmpty())

        // Title extraction priority: profile-title (base64) > Content-Disposition > URL fragment > host
        val b64Title = "base64:" + java.util.Base64.getEncoder().encodeToString("极速机场".toByteArray(Charsets.UTF_8))
        assertEquals("极速机场", SubscriptionParser.extractSubscriptionTitle(subUrl, b64Title, null))
        assertEquals(
            "MySub",
            SubscriptionParser.extractSubscriptionTitle(subUrl, null, "attachment; filename*=UTF-8''MySub.yaml"),
        )
        assertEquals(
            "TagName",
            SubscriptionParser.extractSubscriptionTitle("$subUrl#TagName", null, null),
        )
        assertEquals(
            "sub.airport.example",
            SubscriptionParser.extractSubscriptionTitle(subUrl, null, null),
        )
    }

    @Test
    fun buildRuntimeConfigWithRuleSetsAndBatchUrlTestConfig() {
        val vless = ShareLinkParser.parseLine(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com#Node1",
        )!!
        val wg = ShareLinkParser.parseLine(
            "wireguard://PRIVATE_KEY_BASE64@1.2.3.4:51820?publickey=PEER_PUB_KEY&address=10.0.0.2/32#WG",
        )!!

        val rules = listOf(
            RoutingRuleEntity(name = "CN", ruleSets = "geosite-cn", domainSuffixes = "douyin.com, xiaohongshu.com", outbound = "direct"),
            RoutingRuleEntity(name = "CN-IP", ruleSets = "geoip-cn", outbound = "direct"),
            RoutingRuleEntity(name = "Global", ruleSets = "geosite-geolocation-!cn", outbound = "proxy"),
        )
        val ruleSetPaths = mapOf(
            "geosite-cn" to "/data/rulesets/geosite-cn.srs",
            "geoip-cn" to "/data/rulesets/geoip-cn.srs",
            "geosite-geolocation-!cn" to "/data/rulesets/geosite-geolocation-!cn.srs",
        )

        val runtimeJson = SingBoxConfigBuilder.buildRuntimeConfig(
            config = vless.config,
            settings = AppSettings(
                outboundMode = OutboundMode.RULE,
                remoteDns = "https://dns.google/dns-query",
            ),
            rules = rules,
            ruleSetPaths = ruleSetPaths,
        )
        val root = json.parseToJsonElement(runtimeJson).jsonObject
        val routeObj = root["route"]!!.jsonObject
        val ruleSetArr = routeObj["rule_set"]!!.jsonArray
        assertEquals(3, ruleSetArr.size)

        // In sing-box v1.14.6, geoip-cn is ONLY emitted in dns.rules with `match_response: true` (after `evaluate`
        // on dns-direct) so unlisted CN domains resolve to real CN IPs instead of FakeIP, while pre-query DNS
        // rules never reference geoip-cn directly.
        val dnsObj = root["dns"]!!.jsonObject
        assertEquals("true", dnsObj["reverse_mapping"]!!.jsonPrimitive.content)
        assertEquals("true", dnsObj["optimistic"]!!.jsonPrimitive.content)
        val dnsRulesArr = dnsObj["rules"]!!.jsonArray
        val dnsRulesStr = dnsRulesArr.toString()
        assertTrue(dnsRulesStr.contains("geosite-cn"))
        assertTrue(dnsRulesStr.contains("geosite-geolocation-!cn"))
        assertTrue(dnsRulesStr.contains("\"action\":\"evaluate\""))
        val geoIpDnsRules = dnsRulesArr.map { it.jsonObject }.filter { it.toString().contains("geoip-cn") }
        assertEquals(1, geoIpDnsRules.size)
        assertEquals("true", geoIpDnsRules.first()["match_response"]!!.jsonPrimitive.content)
        assertEquals("respond", geoIpDnsRules.first()["action"]!!.jsonPrimitive.content)
        // Domestic geosite-cn rule must come BEFORE any catch-all HTTPS/SVCB suppression so CN HTTP/3 stays intact
        val cnRuleIdx = dnsRulesArr.indexOfFirst { it.toString().contains("geosite-cn") }
        val globalHttpsIdx = dnsRulesArr.indexOfFirst {
            val obj = it.jsonObject
            obj["action"]?.jsonPrimitive?.content == "predefined" &&
                !obj.containsKey("rule_set") &&
                !obj.containsKey("domain") &&
                !obj.containsKey("domain_suffix") &&
                !obj.containsKey("domain_keyword")
        }
        assertTrue(cnRuleIdx >= 0 && (globalHttpsIdx == -1 || cnRuleIdx < globalHttpsIdx))
        // Hostname-based DoH server should get Android physical bootstrap domain_resolver
        val remoteDnsObj = dnsObj["servers"]!!.jsonArray.first().jsonObject
        assertEquals("dns-bootstrap", remoteDnsObj["domain_resolver"]!!.jsonPrimitive.content)

        // Default navBarHapticsEnabled must be false
        assertTrue(!AppSettings().navBarHapticsEnabled)

        // Batch URLTest config holds both standard outbound and WireGuard endpoint in one config
        val batchJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(
            entries = listOf("p_1" to vless.config, "p_2" to wg.config),
            settings = AppSettings(),
        )
        val batchRoot = json.parseToJsonElement(batchJson).jsonObject
        assertEquals(1, batchRoot["endpoints"]!!.jsonArray.size)
        // p_1 + direct
        assertEquals(2, batchRoot["outbounds"]!!.jsonArray.size)
    }

    @Test
    fun offlineTestsUseRuntimeResolverSettings() {
        val node = ProxyConfig(server = "node.example", serverDns = "local")
        val compiled = TopologyCompileResultDto()
        for (strategy in DomainStrategyOption.entries) {
            val settings = AppSettings(
                ipv6Mode = Ipv6Mode.PREFER,
                serverDomainStrategy = strategy,
                remoteDnsStrategy = DomainStrategyOption.IPV6_ONLY,
            )
            val runtime = json.parseToJsonElement(
                SingBoxConfigBuilder.buildRuntimeConfig(node, settings, emptyList()),
            ).jsonObject
            val batch = json.parseToJsonElement(
                SingBoxConfigBuilder.buildBatchUrlTestConfig(
                    listOf("one" to node, "two" to node.copy(protocol = ProxyProtocol.WIREGUARD)),
                    settings,
                ),
            ).jsonObject
            val probes = listOf(
                json.parseToJsonElement(SingBoxConfigBuilder.buildUrlTestConfig(node, settings)).jsonObject,
                batch,
                json.parseToJsonElement(
                    SingBoxConfigBuilder.buildUrlTestConfigFromTopology(compiled, settings),
                ).jsonObject,
            )
            for (probe in probes) {
                assertEquals(runtime["dns"]!!.jsonObject["strategy"], probe["dns"]!!.jsonObject["strategy"])
                assertEquals(
                    runtime["route"]!!.jsonObject["default_domain_resolver"],
                    probe["route"]!!.jsonObject["default_domain_resolver"],
                )
            }
            val singleOutbound = probes.first()["outbounds"]!!.jsonArray.first().jsonObject
            assertEquals(
                runtime["outbounds"]!!.jsonArray.first().jsonObject["domain_resolver"],
                singleOutbound["domain_resolver"],
            )
            val resolver = batch["outbounds"]!!.jsonArray.first().jsonObject["domain_resolver"]!!
            assertEquals(resolver, batch["endpoints"]!!.jsonArray.first().jsonObject["domain_resolver"])
            if (strategy == DomainStrategyOption.AUTO) {
                assertEquals("dns-node-0", resolver.jsonPrimitive.content)
            } else {
                assertEquals("dns-node-0", resolver.jsonObject["server"]!!.jsonPrimitive.content)
                assertEquals(strategy.singBoxValue, resolver.jsonObject["strategy"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun offlineTestsInheritDirectModeDnsStrategy() {
        val node = ProxyConfig(server = "node.example")
        val settings = AppSettings(
            outboundMode = OutboundMode.DIRECT,
            ipv6Mode = Ipv6Mode.PREFER,
            directDnsStrategy = DomainStrategyOption.IPV4_ONLY,
            remoteDnsStrategy = DomainStrategyOption.IPV6_ONLY,
        )
        val configs = listOf(
            SingBoxConfigBuilder.buildRuntimeConfig(node, settings, emptyList()),
            SingBoxConfigBuilder.buildUrlTestConfig(node, settings),
            SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("one" to node), settings),
            SingBoxConfigBuilder.buildUrlTestConfigFromTopology(TopologyCompileResultDto(), settings),
        )
        for (config in configs) {
            val dns = json.parseToJsonElement(config).jsonObject["dns"]!!.jsonObject
            assertEquals("ipv4_only", dns["strategy"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun urlTestLogsOnlyRecognizedDiagnostics() {
        assertEquals("DNS lookup: timeout", urlTestFailureDetail("DNS lookup: timeout"))
        assertEquals("probe failed", urlTestFailureDetail("DNS lookup: timeout at node.example"))
        assertEquals("probe failed", urlTestFailureDetail("HTTP response: failed\nexample-node 192.0.2.1"))
        assertEquals("probe failed", urlTestFailureDetail("proxy connection: unreachable [2001:db8::1]"))
        assertEquals("probe failed", urlTestFailureDetail(null))
    }

    @Test
    fun buildNekoBoxFakeIpResolveAndDomainStrategies() {
        val vless = ShareLinkParser.parseLine(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com#Node1",
        )!!
        val cfg = SingBoxConfigBuilder.buildRuntimeConfig(
            config = vless.config,
            settings = AppSettings(
                ipv6Mode = Ipv6Mode.PREFER,
                strictRoute = false,
                resolveDestination = true,
                enableFakeDns = true,
                enableDnsRouting = true,
                directDnsStrategy = DomainStrategyOption.IPV4_ONLY,
                remoteDnsStrategy = DomainStrategyOption.PREFER_IPV6,
                serverDomainStrategy = DomainStrategyOption.PREFER_IPV4,
            ),
            rules = listOf(RoutingRuleEntity(name = "CN", domainSuffixes = "cn", outbound = "direct")),
        )
        val root = json.parseToJsonElement(cfg).jsonObject
        val dns = root["dns"]!!.jsonObject
        assertTrue(dns["servers"]!!.toString().contains("\"type\":\"fakeip\""))
        assertTrue(dns["rules"]!!.toString().contains("dns-fakeip"))
        assertEquals("prefer_ipv6", dns["strategy"]!!.jsonPrimitive.content)

        val route = root["route"]!!.jsonObject
        val resolver = route["default_domain_resolver"]!!.jsonObject
        assertEquals("dns-node-default", resolver["server"]!!.jsonPrimitive.content)
        assertEquals("prefer_ipv4", resolver["strategy"]!!.jsonPrimitive.content)
        assertEquals("false", root["inbounds"]!!.jsonArray.first().jsonObject["strict_route"]!!.jsonPrimitive.content)
    }

    @Test
    fun parseClashYamlWithFlagEmojisAt1024BoundaryAndPluginOpts() {
        // Place flag emojis across the exact 1024-char StreamReader boundary that crashes SnakeYAML 2.3
        for (padLen in 1018..1028) {
            val commentPad = "# " + "a".repeat(padLen - 2)
            val yaml = buildString {
                appendLine(commentPad)
                appendLine("proxies:")
                appendLine("  - {name: 🇭🇰 香港A01 | IEPL, server: hk.example.com, port: 443, type: ss, cipher: aes-256-gcm, password: secret, plugin: obfs, plugin-opts: {mode: tls, host: cdn.example.com}, udp: true}")
                appendLine("  - {name: 🇯🇵 日本A01 | x0.8, server: jp.example.com, port: 8443, type: vmess, uuid: 11111111-2222-3333-4444-555555555555, alterId: 0, cipher: auto, tls: false, network: ws, ws-opts: {path: /ws, headers: {Host: ws.example.com}}, udp: true}")
                appendLine("rules:")
                appendLine("  - MATCH,DIRECT")
            }
            val parsed = SubscriptionParser.parseContent(yaml)
            assertEquals("Failed at padLen=$padLen", 2, parsed.size)
            assertEquals("obfs-local", parsed[0].config.plugin)
            assertEquals("obfs=tls;obfs-host=cdn.example.com", parsed[0].config.pluginOpts)
            assertEquals("/ws", parsed[1].config.transportPath)
            assertEquals("ws.example.com", parsed[1].config.transportHost)
        }
    }

    @Test
    fun pickDefaultProfilePrefersRememberedThenFastestHealthyThenRealNode() {
        val infoNode = ProxyProfileEntity(id = 1L, groupId = 2L, name = "剩余流量：163 GB", protocol = "SHADOWSOCKS", server = "1.2.3.4", serverPort = 443, configJson = "{}", latencyMs = -1)
        val timedOutNode = ProxyProfileEntity(id = 2L, groupId = 2L, name = "香港 01", protocol = "SHADOWSOCKS", server = "hk1.example.com", serverPort = 443, configJson = "{}", latencyMs = 0)
        val slowNode = ProxyProfileEntity(id = 3L, groupId = 2L, name = "日本 01", protocol = "SHADOWSOCKS", server = "jp1.example.com", serverPort = 443, configJson = "{}", latencyMs = 180)
        val fastNode = ProxyProfileEntity(id = 4L, groupId = 2L, name = "新加坡 01", protocol = "SHADOWSOCKS", server = "sg1.example.com", serverPort = 443, configJson = "{}", latencyMs = 52)
        val list = listOf(infoNode, timedOutNode, slowNode, fastNode)

        // 1. Remembered node wins
        assertEquals(3L, HacBoxRepository.pickDefaultProfile(list, preferredProfileId = 3L)?.id)
        // 2. Otherwise lowest-latency healthy non-info node wins
        assertEquals(4L, HacBoxRepository.pickDefaultProfile(list, preferredProfileId = null)?.id)
        // 3. When no node has been tested yet, skip info banner & timed-out node
        val untested = listOf(
            infoNode,
            timedOutNode,
            slowNode.copy(latencyMs = -1),
            fastNode.copy(latencyMs = -1),
        )
        assertEquals(3L, HacBoxRepository.pickDefaultProfile(untested, preferredProfileId = null)?.id)
    }

    @Test
    fun parseClashEdgeCasesAlignedWithNekoBoxAndFlClash() {
        val yaml = buildString {
            appendLine("global-client-fingerprint: firefox")
            appendLine("proxies:")
            // Control char 0x07 inside name + httpupgrade + SNI fallback from ws host + vision-udp443
            appendLine("  - {name: \"HK\u0007 Upgrade\", type: vless, server: 104.18.1.1, port: 443, uuid: 11111111-2222-3333-4444-555555555555, flow: xtls-rprx-vision-udp443, tls: true, network: ws, ws-opts: {path: /up, v2ray-http-upgrade: true, headers: {Host: cdn.example.com}}}")
            // h2 transport normalization + http-opts headers Host list
            appendLine("  - {name: \"JP H2\", type: vmess, server: jp.example.com, port: 443, uuid: 11111111-2222-3333-4444-555555555555, tls: true, network: h2, h2-opts: {path: /h2, host: [h2.example.com]}}")
            // Hysteria2 ports range without single port + Mbps bandwidth strings
            appendLine("  - {name: \"SG Hy2\", type: hysteria2, server: sg.example.com, ports: 20000-50000, password: pw, up: \"100 Mbps\", down: \"500 Mbps\"}")
            // TUIC ip override preserving domain as SNI + reduce-rtt
            appendLine("  - {name: \"US TUIC\", type: tuic, server: us.example.com, ip: 1.2.3.4, port: 8443, uuid: 11111111-2222-3333-4444-555555555555, password: pw, reduce-rtt: true}")
            // SS cipher dummy -> none + duplicate name test
            appendLine("  - {name: \"US TUIC\", type: ss, server: ss.example.com, port: 8388, cipher: dummy, password: pw}")
            appendLine("---")
            appendLine("rules:")
            appendLine("  - MATCH,DIRECT")
        }
        val parsed = SubscriptionParser.parseContent(yaml)
        assertEquals(5, parsed.size)
        // VLESS httpupgrade + SNI fallback + global fingerprint + vision flow normalized
        assertEquals("httpupgrade", parsed[0].config.transport)
        assertEquals("cdn.example.com", parsed[0].config.sni)
        assertEquals("firefox", parsed[0].config.utlsFingerprint)
        assertEquals("xtls-rprx-vision", parsed[0].config.flow)
        // VMess h2 -> http
        assertEquals("http", parsed[1].config.transport)
        assertEquals("h2.example.com", parsed[1].config.transportHost)
        // Hysteria2 port range fallback + Mbps parse
        assertEquals(20000, parsed[2].config.serverPort)
        assertEquals(100, parsed[2].config.upMbps)
        assertEquals(500, parsed[2].config.downMbps)
        // TUIC ip override + domain SNI + 0-RTT
        assertEquals("1.2.3.4", parsed[3].config.server)
        assertEquals("us.example.com", parsed[3].config.sni)
        assertTrue(parsed[3].config.zeroRttHandshake)
        // SS cipher dummy -> none + duplicate name deduplicated cleanly
        assertEquals("none", parsed[4].config.method)
        assertEquals("US TUIC (2)", parsed[4].name)
    }

    @Test
    fun parseShareLinkUriBoundaryCasesAndWireGuardConfAndSingBoxJson() {
        // 1. Bare %, brackets, pipe, braces in fragment + plus sign preserved in WireGuard Base64 key
        val wg = ShareLinkParser.parseLine("wireguard://abc+def/ghi=@1.2.3.4:51820?publickey=xyz+123=&address=10.0.0.2/32#[HK|50%折扣]{WG+1}")
        assertNotNull(wg)
        assertEquals("abc+def/ghi=", wg!!.config.wgPrivateKey)
        assertEquals("xyz+123=", wg.config.wgPeerPublicKey)
        assertEquals("[HK|50%折扣]{WG+1}", wg.name)

        // 2. Hysteria2 port-hopping URI + slash/plus in password + underscore hostname
        val hy2 = ShareLinkParser.parseLine("hy2://pass/word+1@hy_node.example.com:20000-50000/?up=100%20Mbps&down=300%20Mbps&sni=hy.example.com#Hy2+Hop")
        assertNotNull(hy2)
        assertEquals("hy_node.example.com", hy2!!.config.server)
        assertEquals(20000, hy2.config.serverPort)
        assertEquals("pass/word+1", hy2.config.password)
        assertEquals(100, hy2.config.upMbps)
        assertEquals(300, hy2.config.downMbps)

        // 2b. Trojan password containing `@`, `/`, `+`, and bare `%` + underscore hostname + IPv6 VLESS
        val trojan = ShareLinkParser.parseLine("trojan://p@ss/50%off+1@hk_01.example.com:443/ws?sni=hk_01.example.com#Trojan")
        assertNotNull(trojan)
        assertEquals("hk_01.example.com", trojan!!.config.server)
        assertEquals("p@ss/50%off+1", trojan.config.password)

        val vlessV6 = ShareLinkParser.parseLine("vless://11111111-2222-3333-4444-555555555555@[2001:db8::1]:443?security=tls&sni=v6.example.com#IPv6")
        assertNotNull(vlessV6)
        assertEquals("2001:db8::1", vlessV6!!.config.server)
        assertEquals(443, vlessV6.config.serverPort)

        // 3. Sing-box JSON multi-outbound subscription extracts individual nodes
        val singBoxSub = """
            {
              "outbounds": [
                {"type": "selector", "tag": "proxy", "outbounds": ["HK-1", "JP-1"]},
                {"type": "shadowsocks", "tag": "HK-1", "server": "hk.example.com", "server_port": 8388, "method": "aes-256-gcm", "password": "pw1"},
                {"type": "vless", "tag": "JP-1", "server": "jp.example.com", "server_port": 443, "uuid": "11111111-2222-3333-4444-555555555555", "tls": {"enabled": true, "server_name": "jp.example.com"}},
                {"type": "direct", "tag": "direct"}
              ]
            }
        """.trimIndent()
        val sbNodes = SubscriptionParser.parseContent(singBoxSub)
        assertEquals(2, sbNodes.size)
        assertEquals("HK-1", sbNodes[0].name)
        assertEquals("JP-1", sbNodes[1].name)

        // 4. WireGuard .conf import
        val wgConf = """
            [Interface]
            PrivateKey = PRIV+KEY=
            Address = 10.7.0.2/32, fd00::2/128
            MTU = 1360

            [Peer]
            PublicKey = PUB+KEY=
            Endpoint = wg.example.com:51820
        """.trimIndent()
        val wgConfNodes = SubscriptionParser.parseContent(wgConf, "MyWG")
        assertEquals(1, wgConfNodes.size)
        assertEquals("PRIV+KEY=", wgConfNodes[0].config.wgPrivateKey)
        assertEquals("PUB+KEY=", wgConfNodes[0].config.wgPeerPublicKey)
        assertEquals(1360, wgConfNodes[0].config.wgMtu)
    }

    @Test
    fun clashNameserverPolicyHysteria2BbrAndDefaultFakeDnsIpv6QuicBlock() {
        // 1. Clash `dns.nameserver-policy` attaches per-node entry DNS to matching nodes
        val clashYaml = """
            dns:
              enable: true
              nameserver-policy:
                +.provider-5.example.org: tcp://resolver.example.net:8080
            proxies:
              - {name: "HK IEPL", type: ss, server: hk01.entry.provider-5.example.org, port: 19275, cipher: aes-256-gcm, password: pw}
              - {name: "JP HY2", type: hysteria2, server: jp.example.com, port: 443, password: pw}
        """.trimIndent()
        val parsed = SubscriptionParser.parseContent(clashYaml)
        assertEquals(2, parsed.size)
        assertEquals(
            "tcp://resolver.example.net:8080",
            parsed[0].config.serverDns,
        )
        assertEquals("", parsed[1].config.serverDns)
        // Hysteria2 without explicit up/down stays 0/0 (BBR) instead of forcing Brutal 50/200
        assertEquals(0, parsed[1].config.upMbps)
        assertEquals(0, parsed[1].config.downMbps)

        // Share link Hysteria2 without up/down also defaults to BBR (0/0)
        val hy2Link = ShareLinkParser.parseLine("hy2://secret@jp.example.com:443?sni=jp.example.com#JP-HY2")!!
        assertEquals(0, hy2Link.config.upMbps)
        assertEquals(0, hy2Link.config.downMbps)

        // 2. Defaults: IPv6 enabled (prefer_ipv4), FakeDNS enabled, Block QUIC on 443 enabled
        val defaultSettings = AppSettings()
        assertEquals(Ipv6Mode.ENABLE, defaultSettings.ipv6Mode)
        assertTrue(defaultSettings.ipv6Enabled)
        assertTrue(defaultSettings.enableFakeDns)
        val defaultRules = com.hacrubin.hacbox.data.repo.RuleSetManager.defaultRoutingRules()
        val quicRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_BLOCK_QUIC }
        val cnDomainRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_CN_DOMAINS }
        val cnIpRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_CN_IPS }
        val tgRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_TELEGRAM }
        val aiRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_AI }
        val nonCnRule = defaultRules.first { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_NON_CN_DOMAINS }
        assertTrue(quicRule.enabled)
        // Plan B ordering: China Domains & China IPs BEFORE Block QUIC (native domestic HTTP/3 intact),
        // and Block QUIC BEFORE Telegram / AI / Global Non-CN (overseas QUIC cleanly controlled by toggle).
        assertTrue(quicRule.orderIndex > cnDomainRule.orderIndex)
        assertTrue(quicRule.orderIndex > cnIpRule.orderIndex)
        assertTrue(quicRule.orderIndex < tgRule.orderIndex)
        assertTrue(quicRule.orderIndex < aiRule.orderIndex)
        assertTrue(quicRule.orderIndex < nonCnRule.orderIndex)

        // 3. Runtime config includes cache_file (store_fakeip + store_rdrc, store_dns disabled to avoid per-query bbolt fdatasync),
        //    optimistic DNS, scoped HTTPS/SVCB NOERROR, dns-node, and omits Hysteria2 up_mbps/down_mbps
        val ssRuntime = SingBoxConfigBuilder.buildRuntimeConfig(
            config = parsed[0].config,
            settings = defaultSettings,
            rules = defaultRules,
        )
        val ssRoot = json.parseToJsonElement(ssRuntime).jsonObject
        val cacheFile = ssRoot["experimental"]!!.jsonObject["cache_file"]!!.jsonObject
        assertEquals("true", cacheFile["store_fakeip"]!!.jsonPrimitive.content)
        assertEquals("false", cacheFile["store_dns"]!!.jsonPrimitive.content)
        assertEquals("true", ssRoot["dns"]!!.jsonObject["optimistic"]!!.jsonPrimitive.content)
        val dnsServers = ssRoot["dns"]!!.jsonObject["servers"]!!.toString()
        assertTrue(dnsServers.contains("\"tag\":\"dns-node\""))
        assertTrue(dnsServers.contains("\"type\":\"tcp\""))
        assertTrue(dnsServers.contains("\"server_port\":8080"))
        val dnsRules = ssRoot["dns"]!!.jsonObject["rules"]!!.toString()
        assertTrue(dnsRules.contains("HTTPS"))
        assertTrue(dnsRules.contains("predefined"))
        val proxyOutbound = ssRoot["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("dns-node", proxyOutbound["domain_resolver"]!!.jsonPrimitive.content)

        val hy2Runtime = SingBoxConfigBuilder.buildRuntimeConfig(
            config = hy2Link.config,
            settings = defaultSettings.copy(outboundMode = OutboundMode.GLOBAL),
            rules = defaultRules,
        )
        val hy2Root = json.parseToJsonElement(hy2Runtime).jsonObject
        val hy2Out = hy2Root["outbounds"]!!.jsonArray.first().jsonObject
        assertTrue(!hy2Out.containsKey("up_mbps"))
        assertTrue(!hy2Out.containsKey("down_mbps"))
        // Even in GLOBAL mode, enabled Block QUIC rule rejects UDP 443 cleanly
        val globalRulesStr = hy2Root["route"]!!.jsonObject["rules"]!!.toString()
        assertTrue(globalRulesStr.contains("\"network\":\"udp\"") && globalRulesStr.contains("\"action\":\"reject\""))
    }

    @Test
    fun subscriptionAutoUpdateDueEvaluationAndUserAgentNormalization() {
        val now = 1_800_000_000_000L
        val hourMs = 3_600_000L
        val baseSub = com.hacrubin.hacbox.data.db.ProxyGroupEntity(
            id = 10L,
            name = "MySub",
            type = com.hacrubin.hacbox.data.model.GroupType.SUBSCRIPTION.name,
            subscriptionUrl = "https://sub.example.com/link",
            lastUpdatedMs = now - 25L * hourMs,
            autoUpdate = true,
            autoUpdateIntervalHours = 24,
        )
        // Due when elapsed >= interval
        assertTrue(HacBoxRepository.isGroupDueForAutoUpdate(baseSub, nowMs = now))
        // Not due when autoUpdate is disabled
        assertTrue(!HacBoxRepository.isGroupDueForAutoUpdate(baseSub.copy(autoUpdate = false), nowMs = now))
        // Not due when updated recently
        assertTrue(!HacBoxRepository.isGroupDueForAutoUpdate(baseSub.copy(lastUpdatedMs = now - 2L * hourMs), nowMs = now))
        // Respects failure backoff within 15 minutes
        assertTrue(!HacBoxRepository.isGroupDueForAutoUpdate(baseSub, nowMs = now, lastAttemptMs = now - 5L * 60_000L))
        // Eligible again after backoff expires
        assertTrue(HacBoxRepository.isGroupDueForAutoUpdate(baseSub, nowMs = now, lastAttemptMs = now - 20L * 60_000L))
        // Manual groups never auto-update
        assertTrue(
            !HacBoxRepository.isGroupDueForAutoUpdate(
                baseSub.copy(type = com.hacrubin.hacbox.data.model.GroupType.MANUAL.name),
                nowMs = now,
            ),
        )
        // Legacy default UA normalizes cleanly to empty (default) while custom UA is preserved
        assertEquals("", HacBoxRepository.normalizeStoredUserAgent("HacBox/1.0 sing-box/1.14"))
        assertEquals("", HacBoxRepository.normalizeStoredUserAgent("   "))
        assertEquals("clash-verge/v2.0.0", HacBoxRepository.normalizeStoredUserAgent(" clash-verge/v2.0.0 "))
    }

    @Test
    fun singBoxConfigBuilderMatrixCoversProxyOnlyDirectFakeDnsOffIpv6OffAndNoGeoIp() {
        val vless = ShareLinkParser.parseLine(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com#Node1",
        )!!.config
        val rules = com.hacrubin.hacbox.data.repo.RuleSetManager.defaultRoutingRules()
        val fullPaths = mapOf(
            "geosite-private" to "/p/private.srs",
            "geosite-cn" to "/p/cn.srs",
            "geoip-cn" to "/p/geoip-cn.srs",
            "geosite-telegram" to "/p/tg.srs",
            "geosite-category-ai-!cn" to "/p/ai.srs",
            "geosite-geolocation-!cn" to "/p/non-cn.srs",
        )

        // 1. ServiceMode.PROXY_ONLY: no tun inbound, no cache_file, no optimistic, no fakeip
        val proxyOnlyRoot = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(serviceMode = com.hacrubin.hacbox.data.model.ServiceMode.PROXY_ONLY),
                rules = rules,
                ruleSetPaths = fullPaths,
            ),
        ).jsonObject
        assertTrue(!proxyOnlyRoot.containsKey("experimental"))
        assertTrue(!proxyOnlyRoot["dns"]!!.jsonObject.containsKey("optimistic"))
        assertTrue(!proxyOnlyRoot["dns"]!!.jsonObject["servers"]!!.toString().contains("fakeip"))
        assertEquals(1, proxyOnlyRoot["inbounds"]!!.jsonArray.size)
        assertEquals("mixed", proxyOnlyRoot["inbounds"]!!.jsonArray.first().jsonObject["type"]!!.jsonPrimitive.content)

        // 2. OutboundMode.DIRECT in VPN mode: optimistic DNS enabled, cache_file omitted (no FakeIP / no bbolt flash churn)
        val directVpnRoot = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(outboundMode = OutboundMode.DIRECT),
                rules = rules,
                ruleSetPaths = fullPaths,
            ),
        ).jsonObject
        assertTrue(!directVpnRoot.containsKey("experimental"))
        assertEquals("true", directVpnRoot["dns"]!!.jsonObject["optimistic"]!!.jsonPrimitive.content)
        assertEquals("dns-direct", directVpnRoot["dns"]!!.jsonObject["final"]!!.jsonPrimitive.content)

        // 3. FakeDNS OFF + IPv6 DISABLE: evaluate/match_response still active, no fakeip server, no AAAA logical guard
        val noFakeNoV6Root = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(enableFakeDns = false, ipv6Mode = Ipv6Mode.DISABLE),
                rules = rules,
                ruleSetPaths = fullPaths,
            ),
        ).jsonObject
        val dnsNoFake = noFakeNoV6Root["dns"]!!.jsonObject
        assertTrue(!dnsNoFake["servers"]!!.toString().contains("fakeip"))
        assertTrue(dnsNoFake["rules"]!!.toString().contains("\"action\":\"evaluate\""))
        assertTrue(!dnsNoFake["rules"]!!.toString().contains("\"type\":\"logical\""))

        // 4. geoip-cn disabled (and bypassLanInCore = false): no evaluate or geoip-cn match_response emitted
        val rulesNoGeoIp = rules.filterNot { it.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_CN_IPS }
        val noGeoIpRoot = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(bypassLanInCore = false),
                rules = rulesNoGeoIp,
                ruleSetPaths = fullPaths - "geoip-cn",
            ),
        ).jsonObject
        val dnsRulesNoGeoIp = noGeoIpRoot["dns"]!!.jsonObject["rules"]!!.toString()
        assertTrue(!dnsRulesNoGeoIp.contains("geoip-cn"))
        assertTrue(!dnsRulesNoGeoIp.contains("\"action\":\"evaluate\""))
    }

    @Test
    fun ruleModeHardeningAndProfileIdRemapAcrossRefresh() {
        // Default directDns upgraded to AliDNS DoH over IP literal (aligned with NekoBox)
        assertEquals("https://223.5.5.5/dns-query", AppSettings().directDns)

        val vless = ShareLinkParser.parseLine(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com#Node1",
        )!!.config
        val rules = com.hacrubin.hacbox.data.repo.RuleSetManager.defaultRoutingRules().map { r ->
            if (r.name == com.hacrubin.hacbox.data.repo.RuleSetManager.PRESET_BLOCK_ADS) r.copy(enabled = true) else r
        }
        val paths = com.hacrubin.hacbox.data.repo.RuleSetManager.ALL_BUNDLED_TAGS.associateWith { "/p/$it.srs" }
        val cfg = SingBoxConfigBuilder.buildRuntimeConfig(
            config = vless,
            settings = AppSettings(outboundMode = OutboundMode.RULE, ipv6Mode = Ipv6Mode.ENABLE),
            rules = rules,
            ruleSetPaths = paths,
        )
        val root = json.parseToJsonElement(cfg).jsonObject
        val routeRules = root["route"]!!.jsonObject["rules"]!!.jsonArray
        // port 53 hijack precedes sniff
        val firstRoute = routeRules.first().jsonObject
        assertEquals("hijack-dns", firstRoute["action"]!!.jsonPrimitive.content)
        assertTrue(firstRoute["port"]!!.toString().contains("53"))
        // reject rules emit no_drop=true so sing-box does not silently drop after 50 pkts/30s
        val rejectRules = routeRules.map { it.jsonObject }.filter { it["action"]?.jsonPrimitive?.content == "reject" }
        assertTrue(rejectRules.isNotEmpty() && rejectRules.all { it["no_drop"]?.jsonPrimitive?.content == "true" })
        // FakeIP omits inet6_range under default ENABLE (prefer_ipv4)
        val fakeServer = root["dns"]!!.jsonObject["servers"]!!.jsonArray
            .map { it.jsonObject }.first { it["type"]?.jsonPrimitive?.content == "fakeip" }
        assertTrue(!fakeServer.containsKey("inet6_range"))
        // Enabled Block Ads rule emits DNS predefined NOERROR fast-reject
        val dnsRulesStr = root["dns"]!!.jsonObject["rules"]!!.toString()
        assertTrue(dnsRulesStr.contains("geosite-category-ads-all"))
        assertTrue(dnsRulesStr.contains("\"timeout\":\"2s\""))

        // Profile ID remap across subscription refresh: exact -> same name -> same endpoint
        val oldList = listOf(
            ProxyProfileEntity(id = 239L, groupId = 2L, name = "[美国] SS", protocol = "SHADOWSOCKS", server = "us.example.com", serverPort = 8388, configJson = "{}"),
            ProxyProfileEntity(id = 241L, groupId = 2L, name = "[大阪] VMess", protocol = "VMESS", server = "osaka.example.com", serverPort = 443, configJson = "{}"),
            ProxyProfileEntity(id = 242L, groupId = 2L, name = "HK Old Name", protocol = "VLESS", server = "hk.example.com", serverPort = 443, configJson = "{}"),
        )
        val newList = listOf(
            ProxyProfileEntity(id = 501L, groupId = 2L, name = "[美国] SS", protocol = "SHADOWSOCKS", server = "us.example.com", serverPort = 8388, configJson = "{}"),
            ProxyProfileEntity(id = 502L, groupId = 2L, name = "[大阪] VMess", protocol = "VMESS", server = "osaka-v2.example.com", serverPort = 443, configJson = "{}"),
            ProxyProfileEntity(id = 503L, groupId = 2L, name = "HK Renamed", protocol = "VLESS", server = "hk.example.com", serverPort = 443, configJson = "{}"),
        )
        val remap = HacBoxRepository.buildProfileIdRemap(oldList, newList)
        assertEquals(501L, remap[239L])
        assertEquals(502L, remap[241L])
        assertEquals(503L, remap[242L])
    }

    @Test
    fun ipv6AdaptsToIpv4OnlyUnderlyingNetwork() {
        val vless = ShareLinkParser.parseLine(
            "vless://11111111-2222-3333-4444-555555555555@v6node.example.com:443?security=tls&sni=v6node.example.com#V6Node",
        )!!.config
        val rules = com.hacrubin.hacbox.data.repo.RuleSetManager.defaultRoutingRules()
        val paths = com.hacrubin.hacbox.data.repo.RuleSetManager.ALL_BUNDLED_TAGS.associateWith { "/p/$it.srs" }

        // 1. ENABLE on IPv4-only physical network: TUN omits IPv6, client AAAA short-circuited via inbound rule,
        // direct outbound resolver uses ipv4_only, HTTPS/SVCB suppressed for direct domains, no AAAA evaluate guard.
        val enableNoV6 = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(outboundMode = OutboundMode.RULE, ipv6Mode = Ipv6Mode.ENABLE),
                rules = rules,
                ruleSetPaths = paths,
                underlyingIpv6Available = false,
            ),
        ).jsonObject
        val tunAddrs = enableNoV6["inbounds"]!!.jsonArray
            .map { it.jsonObject }.first { it["type"]?.jsonPrimitive?.content == "tun" }["address"]!!.toString()
        assertTrue(tunAddrs.contains("172.19.0.1/30"))
        assertTrue(!tunAddrs.contains("fdfe:"))
        val dnsRules = enableNoV6["dns"]!!.jsonObject["rules"]!!.jsonArray
        val firstDnsRule = dnsRules.first().jsonObject
        assertEquals("predefined", firstDnsRule["action"]!!.jsonPrimitive.content)
        assertEquals("NOERROR", firstDnsRule["rcode"]!!.jsonPrimitive.content)
        assertTrue(firstDnsRule["inbound"]!!.toString().contains("tun-in"))
        assertTrue(firstDnsRule["query_type"]!!.toString().contains("AAAA"))
        val directOb = enableNoV6["outbounds"]!!.jsonArray
            .map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "direct" }
        assertEquals("ipv4_only", directOb["domain_resolver"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
        assertEquals("dns-direct", directOb["domain_resolver"]!!.jsonObject["server"]!!.jsonPrimitive.content)
        assertTrue(!dnsRules.toString().contains("\"type\":\"logical\""))
        assertEquals("dns-node-default", enableNoV6["route"]!!.jsonObject["default_domain_resolver"]!!.jsonPrimitive.content)

        // 2. PREFER on IPv4-only physical network: TUN keeps IPv6 for proxied FakeIPv6, direct resolver uses ipv4_only
        val preferNoV6 = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = vless,
                settings = AppSettings(outboundMode = OutboundMode.RULE, ipv6Mode = Ipv6Mode.PREFER),
                rules = rules,
                ruleSetPaths = paths,
                underlyingIpv6Available = false,
            ),
        ).jsonObject
        val preferTunAddrs = preferNoV6["inbounds"]!!.jsonArray
            .map { it.jsonObject }.first { it["type"]?.jsonPrimitive?.content == "tun" }["address"]!!.toString()
        assertTrue(preferTunAddrs.contains("fdfe:dcba:9876::1/126"))
        val preferDirectOb = preferNoV6["outbounds"]!!.jsonArray
            .map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "direct" }
        assertEquals("ipv4_only", preferDirectOb["domain_resolver"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)

        // 3. Global unicast IPv6 classifier rejects ULA (IMS fc00:: / TUN fdfe::), link-local, Teredo, IPv4
        assertTrue(com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("2001:db8:85a3::1")))
        assertTrue(com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("2606:4700:4700::1111")))
        assertTrue(!com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("fc00:1234:5678::12")))
        assertTrue(!com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("fdfe:dcba:9876::1")))
        assertTrue(!com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("fe80::1")))
        assertTrue(!com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("2001:0:4136:e378::1")))
        assertTrue(!com.hacrubin.hacbox.service.HacBoxVpnService.isGlobalUnicastIpv6(java.net.InetAddress.getByName("192.0.2.1")))
    }

    @Test
    fun crossSubscriptionSwitchReloadsWhileStartingWithoutResurrectingStopped() {
        assertTrue(
            com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.STARTING,
                isRunningNow = false,
            ),
        )
        assertTrue(
            com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.RUNNING,
                isRunningNow = true,
            ),
        )
        // User stopped VPN while saving subscription -> state is STOPPED and core is not running -> MUST NOT reload.
        assertTrue(
            !com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.STOPPED,
                isRunningNow = false,
            ),
        )
        assertTrue(
            !com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.STOPPING,
                isRunningNow = true,
            ),
        )
        assertTrue(
            !com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.STOPPING,
                isRunningNow = false,
            ),
        )
        // If CoreBridge is actively running right now without STOPPING, allow reload.
        assertTrue(
            com.hacrubin.hacbox.service.CoreController.shouldReloadAfterCrossSubscriptionSwitch(
                coreState = com.hacrubin.hacbox.data.model.CoreState.STOPPED,
                isRunningNow = true,
            ),
        )
    }

    @Test
    fun startupSelectionCoordinatorSerializesFinalizationAndLiveSwitch() {
        val coord = com.hacrubin.hacbox.service.StartupSelectionCoordinator()
        coord.onStarting()

        // 1. Live switch racing WHILE applyStartupSelections is executing stale node_1 -> must end on node_2.
        val liveOutbound = java.util.concurrent.atomic.AtomicReference("node_1")
        val enteredApply = java.util.concurrent.CountDownLatch(1)
        val releaseApply = java.util.concurrent.CountDownLatch(1)
        val switchFinished = java.util.concurrent.CountDownLatch(1)
        val switchResult = java.util.concurrent.atomic.AtomicReference<Result<Boolean>>()

        val startupThread = Thread {
            coord.applyStartupSelections(mapOf("Proxy" to "node_1")) { map ->
                enteredApply.countDown()
                releaseApply.await(5, java.util.concurrent.TimeUnit.SECONDS)
                map["Proxy"]?.let { liveOutbound.set(it) }
            }
        }
        startupThread.start()
        assertTrue(enteredApply.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val switchThread = Thread {
            val res = coord.trySelectLiveBeforePersist(
                groupTag = "Proxy",
                targetTag = "node_2",
                coreState = { com.hacrubin.hacbox.data.model.CoreState.STARTING },
                isRunning = { true },
                selectLive = { _, target ->
                    liveOutbound.set(target)
                    Result.success(Unit)
                },
            )
            switchResult.set(res)
            switchFinished.countDown()
        }
        switchThread.start()
        // Switch MUST wait until startup apply releases the coordinator lock.
        assertTrue(!switchFinished.await(80, java.util.concurrent.TimeUnit.MILLISECONDS))

        releaseApply.countDown()
        startupThread.join(5000)
        switchThread.join(5000)

        assertEquals(Result.success(true), switchResult.get())
        assertEquals("node_2", liveOutbound.get())
        assertTrue(coord.pendingSnapshot().isEmpty())

        // 2. Live switch completing AFTER isRunning=true but BEFORE applyStartupSelections -> stale node_1 must NOT overwrite node_2.
        coord.onStarting()
        liveOutbound.set("node_1")
        val pre = coord.trySelectLiveBeforePersist(
            groupTag = "Proxy",
            targetTag = "node_2",
            coreState = { com.hacrubin.hacbox.data.model.CoreState.STARTING },
            isRunning = { true },
            selectLive = { _, target ->
                liveOutbound.set(target)
                Result.success(Unit)
            },
        )
        assertEquals(Result.success(true), pre)
        coord.applyStartupSelections(mapOf("Proxy" to "node_1")) { map ->
            map["Proxy"]?.let { liveOutbound.set(it) }
        }
        assertEquals("node_2", liveOutbound.get())
        assertTrue(coord.pendingSnapshot().isEmpty())

        // 3. Switch while core is STARTING and isRunning=false -> queued in pending and merged at startup finalization.
        coord.onStarting()
        liveOutbound.set("node_1")
        val preNotRunning = coord.trySelectLiveBeforePersist(
            groupTag = "Proxy",
            targetTag = "node_3",
            coreState = { com.hacrubin.hacbox.data.model.CoreState.STARTING },
            isRunning = { false },
            selectLive = { _, _ -> Result.failure(AssertionError("must not call selectLive when stopped")) },
        )
        assertEquals(Result.success(false), preNotRunning)
        val postQueued = coord.recordPendingOrSelectLiveAfterPersist(
            groupTag = "Proxy",
            targetTag = "node_3",
            coreState = { com.hacrubin.hacbox.data.model.CoreState.STARTING },
            isRunning = { false },
            selectLive = { _, _ -> Result.failure(AssertionError("must not call selectLive when stopped")) },
        )
        assertEquals(Result.success(false), postQueued)
        coord.applyStartupSelections(mapOf("Proxy" to "node_1")) { map ->
            map["Proxy"]?.let { liveOutbound.set(it) }
        }
        assertEquals("node_3", liveOutbound.get())
        assertTrue(coord.pendingSnapshot().isEmpty())

        // 4. onStopped() clears pending selections.
        coord.onStarting()
        coord.recordPendingOrSelectLiveAfterPersist(
            groupTag = "Proxy",
            targetTag = "node_4",
            coreState = { com.hacrubin.hacbox.data.model.CoreState.STARTING },
            isRunning = { false },
            selectLive = { _, _ -> Result.success(Unit) },
        )
        assertEquals(mapOf("Proxy" to "node_4"), coord.pendingSnapshot())
        coord.onStopped()
        assertTrue(coord.pendingSnapshot().isEmpty())
    }

    @Test
    fun underlyingNetworkStateMachineHandlesCellularRebuildDelayedOnLostAndWakeReconcile() {
        val sm = UnderlyingNetworkStateMachine()

        // 1. Seed startup baseline on cellular network 948 -> initial callbacks for 948 must NOT reset core.
        sm.seedInitial(
            UnderlyingNetworkSnapshot(
                handle = 948L,
                interfaceName = "rmnet_data1",
                dnsServers = listOf("10.0.0.53"),
                hasLinkProperties = true,
            ),
        )
        val initialAvail = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 948L,
                interfaceName = "rmnet_data1",
                dnsServers = listOf("10.0.0.53"),
                hasLinkProperties = true,
            ),
            source = "available",
        )
        assertTrue(!initialAvail.shouldResetCore)
        assertTrue(!initialAvail.adoptNetwork)
        assertEquals(948L, sm.currentHandle())

        // 2. Overnight cellular rebuild 948 -> 952 with identical interface name `rmnet_data1`.
        val switched = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 952L,
                interfaceName = "rmnet_data1",
                dnsServers = emptyList(),
                hasLinkProperties = false,
            ),
            source = "capabilities",
        )
        assertTrue(switched.adoptNetwork)
        assertTrue(switched.shouldWakeNetwork)
        assertTrue(switched.shouldResetCore)
        assertEquals("vpn-underlying-switch", switched.notifyHostReason)
        assertEquals(952L, sm.currentHandle())

        // Follow-up LinkProperties for 952 updates physical DNS without redundant core reset.
        val lpUpdate = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 952L,
                interfaceName = "rmnet_data1",
                dnsServers = listOf("198.51.100.53"),
                hasLinkProperties = true,
            ),
            source = "link-properties",
        )
        assertTrue(!lpUpdate.shouldResetCore)
        assertTrue(!lpUpdate.adoptNetwork)
        assertTrue(lpUpdate.syncInterfaceAndDns)
        assertEquals(listOf("198.51.100.53"), sm.currentDnsServers())

        // 3. Delayed onLost(948) arriving AFTER 952 is active MUST be ignored.
        val staleLost = sm.onNetworkLost(948L)
        assertTrue(!staleLost.clearUnderlying)
        assertTrue(!staleLost.shouldPauseNetwork)
        assertTrue(!staleLost.shouldResetCore)
        assertEquals(952L, sm.currentHandle())
        assertEquals(listOf("198.51.100.53"), sm.currentDnsServers())

        // 4. Repeated screen-on reconciliation on unchanged 952 MUST NOT reset active connections/audio.
        val screenOnSame = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 952L,
                interfaceName = "rmnet_data1",
                dnsServers = listOf("198.51.100.53"),
                hasLinkProperties = true,
            ),
            source = "screen-on",
        )
        assertTrue(!screenOnSame.shouldResetCore)
        assertTrue(!screenOnSame.adoptNetwork)
        assertTrue(!screenOnSame.syncInterfaceAndDns)

        // 5. Doze exit discovers missed switch 952 -> 960 -> adopts 960 and resets core.
        val dozeExitChanged = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 960L,
                interfaceName = "wlan0",
                dnsServers = listOf("10.0.0.1"),
                hasLinkProperties = true,
            ),
            source = "doze-exit",
        )
        assertTrue(dozeExitChanged.adoptNetwork)
        assertTrue(dozeExitChanged.shouldResetCore)
        assertEquals(960L, sm.currentHandle())
        assertEquals(listOf("10.0.0.1"), sm.currentDnsServers())

        // 6. Genuine onLost(960) pauses and resets; subsequent recovery on 965 wakes and resets.
        val realLost = sm.onNetworkLost(960L)
        assertTrue(realLost.clearUnderlying)
        assertTrue(realLost.shouldPauseNetwork)
        assertTrue(realLost.shouldResetCore)
        assertEquals("vpn-underlying-lost", realLost.notifyHostReason)
        assertEquals(null, sm.currentHandle())

        val recovered = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 965L,
                interfaceName = "rmnet_data1",
                dnsServers = listOf("198.51.100.54"),
                hasLinkProperties = true,
            ),
            source = "available",
        )
        assertTrue(recovered.adoptNetwork)
        assertTrue(recovered.shouldWakeNetwork)
        assertTrue(recovered.shouldResetCore)
        assertEquals(965L, sm.currentHandle())

    }

    @Test
    fun physicalDnsFiltersTunnelAndUnusableAddresses() {
        val filteredV4Only = filterPhysicalDnsServers(
            addresses = listOf(
                InetAddress.getByName("172.19.0.2"),
                InetAddress.getByName("172.19.0.1"),
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("0.0.0.0"),
                InetAddress.getByName("fdfe:dcba:9876::2"),
                InetAddress.getByName("::1"),
                InetAddress.getByName("fe80::1"),
                InetAddress.getByName("2001:db8::53"),
                InetAddress.getByName("10.0.0.53"),
                InetAddress.getByName("10.0.0.53"),
            ),
            allowIpv6 = false,
            preferIpv4First = true,
        )
        assertEquals(listOf("10.0.0.53"), filteredV4Only)

        val filteredDualStack = filterPhysicalDnsServers(
            addresses = listOf(
                InetAddress.getByName("2001:db8::53"),
                InetAddress.getByName("10.0.0.53"),
                InetAddress.getByName("172.19.0.2"),
            ),
            allowIpv6 = true,
            preferIpv4First = true,
        )
        assertEquals(2, filteredDualStack.size)
        assertEquals("10.0.0.53", filteredDualStack[0])
        assertEquals(
            InetAddress.getByName("2001:db8::53"),
            InetAddress.getByName(filteredDualStack[1]),
        )
    }

    @Test
    fun directDnsHostnameBootstrapsIndependentlyOfLocalSuffixes() {
        val node = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "node.example", serverPort = 1080)
        val settings = AppSettings(directDns = "https://resolver.example/dns-query")
        val configs = listOf(
            SingBoxConfigBuilder.buildRuntimeConfig(node, settings, emptyList()),
            SingBoxConfigBuilder.buildRuntimeConfig(node, settings.copy(localDnsDomainSuffixes = "lan.example"), emptyList()),
            SingBoxConfigBuilder.buildUrlTestConfig(node, settings),
            SingBoxConfigBuilder.buildBatchUrlTestConfig(listOf("test" to node), settings),
        )
        for (config in configs) {
            val dns = json.parseToJsonElement(config).jsonObject["dns"]!!.jsonObject
            val servers = dns["servers"]!!.jsonArray.associate { it.jsonObject["tag"]!!.jsonPrimitive.content to it.jsonObject }
            assertEquals("android-physical", servers.getValue("dns-bootstrap")["type"]!!.jsonPrimitive.content)
            for (tag in listOf("dns-direct", "dns-node-default", "dns-direct-eval")) {
                if (tag == "dns-direct-eval" && tag !in servers) continue
                assertEquals("dns-bootstrap", servers.getValue(tag)["domain_resolver"]!!.jsonPrimitive.content)
            }
            assertFalse(dns["rules"].toString().contains("dns-bootstrap"))
            assertFalse(dns["final"]!!.jsonPrimitive.content == "dns-bootstrap")
        }
        val literal = SingBoxConfigBuilder.buildUrlTestConfig(node, settings.copy(directDns = "https://[2001:db8::1]/dns-query"))
        assertFalse(literal.contains("dns-bootstrap"))
    }

    @Test
    fun localDnsDomainSuffixesRoutesToPhysicalDnsWhilePreservingDefaultDirectDns() {
        val link = "vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none&security=tls&type=tcp#Node"
        val parsed = ShareLinkParser.parseLine(link)!!

        // 1. Default settings: empty localDnsDomainSuffixes, default directDns (Alibaba DoH) untouched, no dns-physical DNS rule.
        val defaultSettings = AppSettings(outboundMode = OutboundMode.RULE)
        assertEquals("", defaultSettings.localDnsDomainSuffixes)
        val defaultJson = SingBoxConfigBuilder.buildRuntimeConfig(parsed.config, defaultSettings, emptyList())
        val defaultRoot = json.parseToJsonElement(defaultJson).jsonObject
        val defaultServers = defaultRoot["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        assertTrue(defaultServers.none { it["tag"]?.jsonPrimitive?.content == "dns-physical" })
        val directServer = defaultServers.first { it["tag"]?.jsonPrimitive?.content == "dns-direct" }
        assertEquals("https", directServer["type"]!!.jsonPrimitive.content)
        assertEquals("223.5.5.5", directServer["server"]!!.jsonPrimitive.content)
        val defaultDnsRules = defaultRoot["dns"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(defaultDnsRules.none { it["server"]?.jsonPrimitive?.content == "dns-physical" })

        // 2. Configured suffixes in RULE mode: placed before dns-direct/evaluate/dns-fakeip and emits route resolve rule.
        val suffixSettings = defaultSettings.copy(
            localDnsDomainSuffixes = " .Campus.Example , corp.local\ncampus.example ",
            enableFakeDns = true,
        )
        val directRule = RoutingRuleEntity(
            name = "Campus Direct",
            domainSuffixes = "campus.example",
            outbound = "direct",
        )
        val ruleJson = SingBoxConfigBuilder.buildRuntimeConfig(
            parsed.config,
            suffixSettings,
            listOf(directRule),
            underlyingIpv6Available = false,
        )
        val ruleRoot = json.parseToJsonElement(ruleJson).jsonObject
        val configuredServers = ruleRoot["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        assertTrue(configuredServers.any {
            it["tag"]?.jsonPrimitive?.content == "dns-physical" && it["type"]?.jsonPrimitive?.content == "android-physical"
        })
        val dnsRules = ruleRoot["dns"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val localDnsIdx = dnsRules.indexOfFirst { it["server"]?.jsonPrimitive?.content == "dns-physical" }
        val directDnsIdx = dnsRules.indexOfFirst { it["server"]?.jsonPrimitive?.content == "dns-direct" }
        val fakeIpIdx = dnsRules.indexOfFirst { it["server"]?.jsonPrimitive?.content == "dns-fakeip" }
        assertTrue(localDnsIdx >= 0)
        assertTrue(localDnsIdx < directDnsIdx)
        assertTrue(localDnsIdx < fakeIpIdx)
        assertEquals(
            listOf("campus.example", "corp.local"),
            dnsRules[localDnsIdx]["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val routeRules = ruleRoot["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val resolveIdx = routeRules.indexOfFirst {
            it["action"]?.jsonPrimitive?.content == "resolve" &&
                it["server"]?.jsonPrimitive?.content == "dns-physical"
        }
        val privateIdx = routeRules.indexOfFirst { it["ip_is_private"]?.jsonPrimitive?.content == "true" }
        assertTrue(resolveIdx >= 0 && resolveIdx < privateIdx)
        assertEquals("ipv4_only", routeRules[resolveIdx]["strategy"]!!.jsonPrimitive.content)

        // 3. DIRECT mode also applies localDnsDomainSuffixes to dns-physical.
        val directModeJson = SingBoxConfigBuilder.buildRuntimeConfig(
            parsed.config,
            suffixSettings.copy(outboundMode = OutboundMode.DIRECT),
            emptyList(),
        )
        val directModeDnsRules = json.parseToJsonElement(directModeJson).jsonObject["dns"]!!
            .jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(directModeDnsRules.any {
            it["server"]?.jsonPrimitive?.content == "dns-physical" &&
                it["domain_suffix"]?.jsonArray?.map { s -> s.jsonPrimitive.content } == listOf("campus.example", "corp.local")
        })

        // 4. GLOBAL mode does not divert localDnsDomainSuffixes to private local DNS (consistent with bypassLanInCore).
        val globalModeJson = SingBoxConfigBuilder.buildRuntimeConfig(
            parsed.config,
            suffixSettings.copy(outboundMode = OutboundMode.GLOBAL),
            emptyList(),
        )
        val globalDnsRules = json.parseToJsonElement(globalModeJson).jsonObject["dns"]!!
            .jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(globalDnsRules.none { it["server"]?.jsonPrimitive?.content == "dns-physical" })

        // 5. CloudSync round-trip preserves localDnsDomainSuffixes and legacy null does not clobber local value.
        val payload = CloudSyncMapper.buildPayload(
            settings = suffixSettings,
            groups = emptyList(),
            profiles = emptyList(),
            rules = emptyList(),
            deviceName = "Test",
        )
        assertEquals(suffixSettings.localDnsDomainSuffixes, payload.sharedSettings.localDnsDomainSuffixes)
        val mergedLegacy = CloudSyncMapper.mergePayloadIntoSettings(
            local = suffixSettings,
            payload = payload.copy(sharedSettings = payload.sharedSettings.copy(localDnsDomainSuffixes = null)),
        )
        assertEquals(suffixSettings.localDnsDomainSuffixes, mergedLegacy.localDnsDomainSuffixes)
    }

    @Test
    fun parseAndBuildXhttpNaiveSocks4EchAndMultiplex() {
        // 1. VLESS + XHTTP + REALITY + ECH share-link -> sing-box config -> export round-trip
        val xhttpLink = "vless://11111111-2222-3333-4444-555555555555@xhttp.example.com:443?" +
            "type=xhttp&mode=packet-up&path=%2Fsplit&host=cdn.example.com&security=reality&sni=www.example.com" +
            "&fp=chrome&pbk=${realityTestKey(1)}&sid=12ab&flow=xtls-rprx-vision&ech=TEST_ECH_CONFIG#XHTTP-Node"
        val parsedXhttp = ShareLinkParser.parseLine(xhttpLink)
        assertNotNull(parsedXhttp)
        assertEquals("xhttp", parsedXhttp!!.config.transport)
        assertEquals("packet-up", parsedXhttp.config.xhttpMode)
        assertEquals("/split", parsedXhttp.config.transportPath)
        assertEquals("cdn.example.com", parsedXhttp.config.transportHost)
        assertTrue(parsedXhttp.config.echEnabled)
        assertEquals("TEST_ECH_CONFIG", parsedXhttp.config.echConfig)

        val xhttpOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                parsedXhttp.config.copy(muxEnabled = true, muxProtocol = "h2mux", muxMaxConnections = 4),
                AppSettings(),
                emptyList(),
            ),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        // XHTTP must NOT carry XTLS Vision flow
        assertNull(xhttpOut["flow"])
        val tr = xhttpOut["transport"]!!.jsonObject
        assertEquals("xhttp", tr["type"]!!.jsonPrimitive.content)
        assertEquals("packet-up", tr["mode"]!!.jsonPrimitive.content)
        assertEquals("/split", tr["path"]!!.jsonPrimitive.content)
        assertEquals("cdn.example.com", tr["host"]!!.jsonPrimitive.content)
        val echObj = xhttpOut["tls"]!!.jsonObject["ech"]!!.jsonObject
        assertTrue(echObj["enabled"]!!.jsonPrimitive.boolean)
        // Because XHTTP strips XTLS Vision flow, multiplex is permitted on VLESS+XHTTP
        assertTrue(xhttpOut["multiplex"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        // Conversely, TCP VLESS with active XTLS Vision flow must omit multiplex
        val visionTcpOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                parsedXhttp.config.copy(transport = "tcp", muxEnabled = true, muxProtocol = "h2mux"),
                AppSettings(),
                emptyList(),
            ),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertEquals("xtls-rprx-vision", visionTcpOut["flow"]!!.jsonPrimitive.content)
        assertNull(visionTcpOut["multiplex"])
        val exportedXhttp = ShareLinkParser.exportLink(parsedXhttp.name, parsedXhttp.config)
        assertTrue(exportedXhttp.contains("type=xhttp"))
        assertTrue(exportedXhttp.contains("mode=packet-up"))
        assertTrue(exportedXhttp.contains("ech=TEST_ECH_CONFIG"))

        // 2. NaiveProxy (HTTP/2 & HTTP/3 QUIC + UoT)
        val naiveLink = "naive+quic://alice:s3cr3t@naive.example.com:443?sni=naive.example.com&uot=1&insecure-concurrency=2#Naive-H3"
        val parsedNaive = ShareLinkParser.parseLine(naiveLink)
        assertNotNull(parsedNaive)
        assertEquals(ProxyProtocol.NAIVE, parsedNaive!!.config.protocol)
        assertTrue(parsedNaive.config.naiveQuic)
        assertTrue(parsedNaive.config.naiveUot)
        assertEquals(2, parsedNaive.config.naiveInsecureConcurrency)
        val naiveOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(parsedNaive.config, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertEquals("naive", naiveOut["type"]!!.jsonPrimitive.content)
        assertEquals("alice", naiveOut["username"]!!.jsonPrimitive.content)
        assertEquals("s3cr3t", naiveOut["password"]!!.jsonPrimitive.content)
        assertTrue(naiveOut["quic"]!!.jsonPrimitive.boolean)
        assertTrue(naiveOut["udp_over_tcp"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertTrue(naiveOut["tls"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        val exportedNaive = ShareLinkParser.exportLink(parsedNaive.name, parsedNaive.config)
        assertTrue(exportedNaive.startsWith("naive+quic://"))
        assertTrue(exportedNaive.contains("insecure-concurrency=2"))
        assertTrue(ShareLinkParser.exportLink(parsedNaive.name, parsedNaive.config.copy(naiveUot = false)).contains("uot=0"))

        // 3. SOCKS4 & SOCKS4a + Multiplex on VMess
        val socks4a = ShareLinkParser.parseLine("socks4a://user1@socks.example.com:1080#S4A")
        assertNotNull(socks4a)
        assertEquals(ProxyProtocol.SOCKS5, socks4a!!.config.protocol)
        assertEquals("4a", socks4a.config.socksVersion)
        val socks4aOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(socks4a.config, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertEquals("socks", socks4aOut["type"]!!.jsonPrimitive.content)
        assertEquals("4a", socks4aOut["version"]!!.jsonPrimitive.content)
        assertTrue(ShareLinkParser.exportLink(socks4a.name, socks4a.config).startsWith("socks4a://"))

        val vmessMux = ProxyConfig(
            protocol = ProxyProtocol.VMESS,
            server = "vmess.example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
            tlsEnabled = true,
            muxEnabled = true,
            muxProtocol = "smux",
            muxMaxConnections = 2,
            muxMinStreams = 4,
            muxPadding = true,
        )
        val vmessOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(vmessMux, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        val muxObj = vmessOut["multiplex"]!!.jsonObject
        assertTrue(muxObj["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("smux", muxObj["protocol"]!!.jsonPrimitive.content)
        assertEquals(2, muxObj["max_connections"]!!.jsonPrimitive.int)
        assertEquals(4, muxObj["min_streams"]!!.jsonPrimitive.int)
        assertTrue(muxObj["padding"]!!.jsonPrimitive.boolean)

        // 4. Topology URLTest config enables auto_detect_interface so VpnService.protect works while VPN is active
        val topoJson = SingBoxConfigBuilder.buildUrlTestConfigFromTopology(
            compiled = TopologyCompileResultDto(
                outbounds = listOf(json.parseToJsonElement("""{"type":"direct","tag":"proxy"}""").jsonObject),
                primaryTag = "proxy",
                finalOutbound = "proxy",
            ),
            settings = AppSettings(),
        )
        val topoRoute = json.parseToJsonElement(topoJson).jsonObject["route"]!!.jsonObject
        assertTrue(topoRoute["auto_detect_interface"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun qrCodeDecoderAndDeepLinkSubscriptionExtraction() {
        val samplePayload = "vless://11111111-2222-3333-4444-555555555555@qr.example.com:443?type=xhttp&mode=auto#QR-Test"
        val size = 320
        val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4)
        val matrix = QRCodeWriter().encode(samplePayload, BarcodeFormat.QR_CODE, size, size, hints)

        // Normal black-on-white ARGB QR
        val normalPixels = IntArray(size * size)
        val invertedPixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val black = matrix.get(x, y)
                normalPixels[y * size + x] = if (black) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                invertedPixels[y * size + x] = if (black) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            }
        }
        assertEquals(samplePayload, QrCodeDecoder.decodeArgbPixels(normalPixels, size, size))
        // Dark-mode inverted white-on-black QR
        assertEquals(samplePayload, QrCodeDecoder.decodeArgbPixels(invertedPixels, size, size))

        // CameraX YUV plane with padded rowStride > width (e.g. Qualcomm/MediaTek alignment)
        val rowStride = size + 32
        val paddedYuv = ByteArray(rowStride * (size - 1) + size) // omit trailing padding on last row like Android ImageProxy
        for (y in 0 until size) {
            for (x in 0 until size) {
                paddedYuv[y * rowStride + x] = if (matrix.get(x, y)) 0x10.toByte() else 0xF0.toByte()
            }
        }
        val tightlyPacked = QrCodeDecoder.extractLuminancePlane(
            buffer = ByteBuffer.wrap(paddedYuv),
            width = size,
            height = size,
            rowStride = rowStride,
            pixelStride = 1,
        )
        assertEquals(size * size, tightlyPacked.size)
        assertEquals(samplePayload, QrCodeDecoder.decodeYuvLuminance(tightlyPacked, size, size))

        // Subscription QR deep-link schemes (clash:// & sing-box://)
        val clashQr = "clash://install-config?url=https%3A%2F%2Fsub.example.com%2Fapi%2Fv1%2Fclient%2Fsubscribe%3Ftoken%3Dabc"
        val singBoxQr = "sing-box://import-remote-profile?url=https%3A%2F%2Fsub.example.com%2Fsb.json#MySub"
        assertEquals(
            listOf("https://sub.example.com/api/v1/client/subscribe?token=abc"),
            SubscriptionParser.extractSubscriptionUrls(clashQr),
        )
        assertEquals(
            listOf("https://sub.example.com/sb.json"),
            SubscriptionParser.extractSubscriptionUrls(singBoxQr),
        )
        // Non-QR noise returns null cleanly
        assertNull(QrCodeDecoder.decodeArgbPixels(IntArray(64 * 64) { 0xFFFFFFFF.toInt() }, 64, 64))
        assertFalse(QrCodeDecoder.computeSampleSize(4032, 3024, 1600) < 2)
    }

    @Test
    fun vmessShareLinkRoundTripAndTuicAlpnPreservation() {
        // 1. VMess Base64 JSON with allowInsecure=1, mode, JSON-object extra, alpn, ech
        val rawVmessJson = """{"v":"2","ps":"VM-XHTTP-Strict","add":"198.51.100.60","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","scy":"aes-128-gcm","net":"xhttp","path":"/vm","host":"cdn.example","mode":"stream-one","extra":{"noGRPCHeader":true},"tls":"tls","sni":"vm.example","alpn":"h2","allowInsecure":"1","ech":"VMECH"}"""
        val vmessLink = "vmess://" + java.util.Base64.getEncoder().encodeToString(rawVmessJson.toByteArray(Charsets.UTF_8))
        val parsed = ShareLinkParser.parseLine(vmessLink)
        assertNotNull(parsed)
        assertEquals("xhttp", parsed!!.config.transport)
        assertEquals("stream-one", parsed.config.xhttpMode)
        assertEquals("""{"noGRPCHeader":true}""", parsed.config.xhttpExtra)
        assertTrue(parsed.config.allowInsecure)
        assertEquals(listOf("h2"), parsed.config.alpn)
        assertTrue(parsed.config.echEnabled)
        assertEquals("VMECH", parsed.config.echConfig)

        // Round-trip export must preserve mode, extra, alpn, ech, and explicit allowInsecure
        val reExported = ShareLinkParser.exportLink(parsed.name, parsed.config)
        val reparsed = ShareLinkParser.parseLine(reExported)
        assertNotNull(reparsed)
        assertEquals("stream-one", reparsed!!.config.xhttpMode)
        assertEquals("""{"noGRPCHeader":true}""", reparsed.config.xhttpExtra)
        assertTrue(reparsed.config.allowInsecure)
        assertEquals(listOf("h2"), reparsed.config.alpn)
        assertTrue(reparsed.config.echEnabled)
        assertEquals("VMECH", reparsed.config.echConfig)

        // Strict default: exporting with allowInsecure=false must NOT set allowInsecure
        val safeExported = ShareLinkParser.exportLink("VM-Safe", parsed.config.copy(allowInsecure = false))
        val safeReparsed = ShareLinkParser.parseLine(safeExported)
        assertNotNull(safeReparsed)
        assertFalse(safeReparsed!!.config.allowInsecure)

        // 2. TUIC sing-box JSON, Clash YAML, and share link without ALPN must NOT force "h3"
        val tuicJson = """{"outbounds":[{"type":"tuic","tag":"TUIC-NoAlpn","server":"198.51.100.70","server_port":8443,"uuid":"11111111-2222-3333-4444-555555555555","password":"pw","tls":{"enabled":true,"server_name":"tuic.example"}}]}"""
        val tuicFromJson = SubscriptionParser.parseContent(tuicJson)
        assertEquals(1, tuicFromJson.size)
        assertTrue(tuicFromJson[0].config.alpn.isEmpty())
        val tuicRuntimeOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(tuicFromJson[0].config, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertNull(tuicRuntimeOut["tls"]!!.jsonObject["alpn"])

        val tuicWithH3Json = """{"outbounds":[{"type":"tuic","tag":"TUIC-H3","server":"198.51.100.70","server_port":8443,"uuid":"11111111-2222-3333-4444-555555555555","password":"pw","tls":{"enabled":true,"server_name":"tuic.example","alpn":["h3"]}}]}"""
        val tuicH3Parsed = SubscriptionParser.parseContent(tuicWithH3Json)
        assertEquals(listOf("h3"), tuicH3Parsed[0].config.alpn)

        val tuicYaml = "proxies:\n  - {name: \"TUIC-Y\", type: tuic, server: tuic.example, port: 8443, uuid: 11111111-2222-3333-4444-555555555555, password: pw}\n"
        val tuicFromYaml = SubscriptionParser.parseContent(tuicYaml)
        assertEquals(1, tuicFromYaml.size)
        assertTrue(tuicFromYaml[0].config.alpn.isEmpty())

        val tuicFromLink = ShareLinkParser.parseLine("tuic://11111111-2222-3333-4444-555555555555:pw@tuic.example:8443?sni=tuic.example#TUIC-L")
        assertNotNull(tuicFromLink)
        assertTrue(tuicFromLink!!.config.alpn.isEmpty())

        // 3. Android VMess URI form with tls=tls&alpn=h2 must preserve TLS and ALPN in final runtime config
        val vmessUri = "vmess://11111111-2222-3333-4444-555555555555@vm-uri.example.com:443?type=xhttp&path=%2Fvm&mode=stream-one&tls=tls&sni=vm-uri.example.com&alpn=h2&fp=chrome#VM-URI"
        val vmessUriParsed = ShareLinkParser.parseLine(vmessUri)
        assertNotNull(vmessUriParsed)
        assertTrue(vmessUriParsed!!.config.tlsEnabled)
        assertEquals(listOf("h2"), vmessUriParsed.config.alpn)
        assertEquals("stream-one", vmessUriParsed.config.xhttpMode)
        val vmessUriRuntime = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(vmessUriParsed.config, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        val vmessUriTls = vmessUriRuntime["tls"]!!.jsonObject
        assertTrue(vmessUriTls["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("h2"), vmessUriTls["alpn"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 4. Android VMess REALITY round-trip through exportLink -> parseLine
        val vmRealCfg = vmessUriParsed.config.copy(
            realityEnabled = true,
            realityPublicKey = "ANDROID_PUBKEY",
            realityShortId = "12ab",
        )
        val vmRealReparsed = ShareLinkParser.parseLine(ShareLinkParser.exportLink("VM-Real", vmRealCfg))
        assertNotNull(vmRealReparsed)
        assertTrue(vmRealReparsed!!.config.tlsEnabled)
        assertTrue(vmRealReparsed.config.realityEnabled)
        assertEquals("ANDROID_PUBKEY", vmRealReparsed.config.realityPublicKey)
        assertEquals("12ab", vmRealReparsed.config.realityShortId)

        // 5. Mixed Naive + SOCKS sing-box JSON with udp_over_tcp={"version":2} (omitting enabled) must NOT crash
        //    and must match Windows/sing-box default (naiveUot=false when omitted or enabled omitted).
        val mixedNaiveJson = """{"outbounds":[
            {"type":"naive","tag":"Naive-Ver2Only","server":"198.51.100.80","server_port":443,"username":"u","password":"p","udp_over_tcp":{"version":2},"tls":{"enabled":true,"server_name":"n1.example"}},
            {"type":"naive","tag":"Naive-NoUot","server":"198.51.100.81","server_port":443,"username":"u","password":"p","tls":{"enabled":true,"server_name":"n2.example"}},
            {"type":"naive","tag":"Naive-UotObjOn","server":"198.51.100.82","server_port":443,"username":"u","password":"p","udp_over_tcp":{"enabled":true,"version":2},"tls":{"enabled":true,"server_name":"n3.example"}},
            {"type":"naive","tag":"Naive-UotBoolOn","server":"198.51.100.83","server_port":443,"username":"u","password":"p","udp_over_tcp":true,"tls":{"enabled":true,"server_name":"n4.example"}},
            {"type":"socks","tag":"Socks-Sibling","server":"198.51.100.84","server_port":1080,"version":"4a"}
        ]}"""
        val mixedNaive = SubscriptionParser.parseContent(mixedNaiveJson)
        assertEquals(5, mixedNaive.size)
        assertEquals(ProxyProtocol.NAIVE, mixedNaive[0].config.protocol)
        assertFalse(mixedNaive[0].config.naiveUot)
        assertFalse(mixedNaive[1].config.naiveUot)
        assertTrue(mixedNaive[2].config.naiveUot)
        assertTrue(mixedNaive[3].config.naiveUot)
        assertEquals(ProxyProtocol.SOCKS5, mixedNaive[4].config.protocol)
        assertEquals("4a", mixedNaive[4].config.socksVersion)

        // Clash YAML Naive omitting udp also defaults naiveUot to false (consistent with Windows).
        val naiveYaml = "proxies:\n  - {name: \"Naive-Y\", type: naive, server: n.example, port: 443, username: u, password: p}\n"
        val naiveFromYaml = SubscriptionParser.parseContent(naiveYaml)
        assertEquals(1, naiveFromYaml.size)
        assertFalse(naiveFromYaml[0].config.naiveUot)

        // 6. Android VMess REALITY imported from sing-box JSON, V2Ray JSON, and Clash YAML must all retain
        //    REALITY in final SingBoxConfigBuilder runtime JSON.
        val sbVmessReality = """{"outbounds":[{"type":"vmess","tag":"SB-VM-Real","server":"198.51.100.90","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555","security":"aes-128-gcm","tls":{"enabled":true,"server_name":"real.example","utls":{"enabled":true,"fingerprint":"chrome"},"reality":{"enabled":true,"public_key":"${realityTestKey(2)}","short_id":"ab12"}}}]}"""
        val v2VmessReality = """{"outbounds":[{"protocol":"vmess","tag":"V2-VM-Real","settings":{"vnext":[{"address":"198.51.100.91","port":443,"users":[{"id":"11111111-2222-3333-4444-555555555555","security":"aes-128-gcm"}]}]},"streamSettings":{"network":"tcp","security":"reality","realitySettings":{"serverName":"real2.example","fingerprint":"chrome","publicKey":"${realityTestKey(3)}","shortId":"cd34"}}}]}"""
        val yamlVmessReality = "proxies:\n  - {name: \"Y-VM-Real\", type: vmess, server: 198.51.100.92, port: 443, uuid: 11111111-2222-3333-4444-555555555555, alterId: 0, cipher: aes-128-gcm, tls: true, servername: real3.example, client-fingerprint: chrome, reality-opts: {public-key: ${realityTestKey(4)}, short-id: ef56}}\n"

        listOf(
            Triple(sbVmessReality, realityTestKey(2), "ab12"),
            Triple(v2VmessReality, realityTestKey(3), "cd34"),
            Triple(yamlVmessReality, realityTestKey(4), "ef56"),
        ).forEach { (payload, wantPbk, wantSid) ->
            val items = SubscriptionParser.parseContent(payload)
            assertEquals(1, items.size)
            assertTrue(items[0].config.tlsEnabled)
            assertTrue(items[0].config.realityEnabled)
            assertEquals(wantPbk, items[0].config.realityPublicKey)
            assertEquals(wantSid, items[0].config.realityShortId)
            val rtOut = json.parseToJsonElement(
                SingBoxConfigBuilder.buildRuntimeConfig(items[0].config, AppSettings(), emptyList()),
            ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
            val rtReality = rtOut["tls"]!!.jsonObject["reality"]!!.jsonObject
            assertTrue(rtReality["enabled"]!!.jsonPrimitive.boolean)
            assertEquals(wantPbk, rtReality["public_key"]!!.jsonPrimitive.content)
            assertEquals(wantSid, rtReality["short_id"]!!.jsonPrimitive.content)
        }

        // 7. Android VMess gRPC share-link round-trip must preserve service_name in both parsed config and runtime JSON.
        val vmGrpcJson = """{"outbounds":[{"type":"vmess","tag":"VM-gRPC","server":"198.51.100.93","server_port":443,"uuid":"11111111-2222-3333-4444-555555555555","security":"aes-128-gcm","transport":{"type":"grpc","service_name":"android-grpc-svc"}}]}"""
        val vmGrpcInitial = SubscriptionParser.parseContent(vmGrpcJson)
        assertEquals(1, vmGrpcInitial.size)
        assertEquals("android-grpc-svc", vmGrpcInitial[0].config.grpcServiceName)
        val vmGrpcReparsed = ShareLinkParser.parseLine(ShareLinkParser.exportLink(vmGrpcInitial[0].name, vmGrpcInitial[0].config))
        assertNotNull(vmGrpcReparsed)
        assertEquals("grpc", vmGrpcReparsed!!.config.transport)
        assertEquals("android-grpc-svc", vmGrpcReparsed.config.grpcServiceName)
        val vmGrpcRtOut = json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(vmGrpcReparsed.config, AppSettings(), emptyList()),
        ).jsonObject["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }.jsonObject
        assertEquals("android-grpc-svc", vmGrpcRtOut["transport"]!!.jsonObject["service_name"]!!.jsonPrimitive.content)

        // 8. Conflicting certificate-verification aliases must fail closed (allowInsecure == false) regardless of order.
        val conflictLinks = listOf(
            "vmess://11111111-2222-3333-4444-555555555555@198.51.100.94:443?tls=tls&allowInsecure=0&skip-cert-verify=true#C1",
            "vmess://11111111-2222-3333-4444-555555555555@198.51.100.94:443?tls=tls&allowInsecure=1&skip-cert-verify=false#C2",
            "vless://11111111-2222-3333-4444-555555555555@198.51.100.94:443?security=tls&allowInsecure=0&insecure=1#C3",
            "vless://11111111-2222-3333-4444-555555555555@198.51.100.94:443?security=tls&allowInsecure=1&insecure=0#C4",
            "tuic://11111111-2222-3333-4444-555555555555:pw@198.51.100.94:443?allow_insecure=0&insecure=1#C5",
        )
        conflictLinks.forEach { raw ->
            val p = ShareLinkParser.parseLine(raw)
            assertNotNull(p)
            assertFalse(p!!.config.allowInsecure)
        }
        val conflictB64 = "vmess://" + java.util.Base64.getEncoder().encodeToString(
            """{"v":"2","ps":"ConflictB64","add":"198.51.100.94","port":"443","id":"11111111-2222-3333-4444-555555555555","tls":"tls","allowInsecure":"0","skip-cert-verify":"true"}""".toByteArray(Charsets.UTF_8),
        )
        assertFalse(ShareLinkParser.parseLine(conflictB64)!!.config.allowInsecure)
        assertTrue(ShareLinkParser.parseLine("vmess://11111111-2222-3333-4444-555555555555@198.51.100.94:443?tls=tls&skip-cert-verify=true#SingleTrue")!!.config.allowInsecure)
    }

    @Test
    fun parseClashXhttpExtraMergesSiblingFieldsAndRejectsRoutingOnlyInSubscriptionFetch() {
        val yaml = """
            proxies:
              - name: XHTTP-Merge-Map
                type: vless
                server: xh.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /xh
                  mode: packet-up
                  x-padding-bytes: "100-200"
                  no-grpc-header: true
                  headers:
                    Host: cdn.example.com
                    X-Sibling: keep-me
                    X-Overlap: from-sibling
                  extra:
                    scMaxEachPostBytes: "500000"
                    headers:
                      X-Overlap: from-extra
                      X-Extra-Only: extra-val
              - name: XHTTP-Merge-JsonString
                type: vless
                server: xh2.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /xh2
                  x-padding-bytes: "200-400"
                  headers:
                    Host: cdn2.example.com
                    X-Custom: hello
                  extra: '{"scMinPostsIntervalMs":"30"}'
        """.trimIndent()
        val parsed = SubscriptionParser.parseContent(yaml)
        assertEquals(2, parsed.size)
        assertEquals("cdn.example.com", parsed[0].config.transportHost)
        val ex1 = json.parseToJsonElement(parsed[0].config.xhttpExtra).jsonObject
        assertEquals("100-200", ex1["xPaddingBytes"]!!.jsonPrimitive.content)
        assertEquals("true", ex1["noGRPCHeader"]!!.jsonPrimitive.content)
        assertEquals("500000", ex1["scMaxEachPostBytes"]!!.jsonPrimitive.content)
        val hdrs1 = ex1["headers"]!!.jsonObject
        assertEquals("keep-me", hdrs1["X-Sibling"]!!.jsonPrimitive.content)
        assertEquals("from-extra", hdrs1["X-Overlap"]!!.jsonPrimitive.content)
        assertEquals("extra-val", hdrs1["X-Extra-Only"]!!.jsonPrimitive.content)
        assertFalse(hdrs1.containsKey("Host"))

        val ex2 = json.parseToJsonElement(parsed[1].config.xhttpExtra).jsonObject
        assertEquals("200-400", ex2["xPaddingBytes"]!!.jsonPrimitive.content)
        assertEquals("30", ex2["scMinPostsIntervalMs"]!!.jsonPrimitive.content)
        assertEquals("hello", ex2["headers"]!!.jsonObject["X-Custom"]!!.jsonPrimitive.content)

        // Routing-only sing-box JSON is rejected when nodesOnly=true (used by subscription fetch),
        // while manual custom config import (nodesOnly=false) still allows importing it.
        val routingOnly = """{"outbounds":[{"type":"selector","tag":"proxy","outbounds":["auto"]},{"type":"direct","tag":"direct"}]}"""
        assertTrue(SubscriptionParser.parseContent(routingOnly, "Sub", nodesOnly = true).isEmpty())
        val manual = SubscriptionParser.parseContent(routingOnly, "Custom", nodesOnly = false)
        assertEquals(1, manual.size)
        assertEquals(ProxyProtocol.CUSTOM, manual[0].config.protocol)
    }

    @Test
    fun r2SecurityAndNormalizationGuards() {
        // 1. Duplicate pinSHA256 query parameters must reject regardless of parameter order or case.
        val pin = "11".repeat(32)
        val pinBase = "hy2://pw@hy.example:443?insecure=1&"
        assertNull(ShareLinkParser.parseLine(pinBase + "pinSHA256=&pinSHA256=$pin"))
        assertNull(ShareLinkParser.parseLine(pinBase + "pinSHA256=$pin&pinSHA256="))
        assertNull(ShareLinkParser.parseLine(pinBase + "PINSHA256=$pin&pinsha256="))

        // 2. Invalid Realm URLs must never be copied raw into runtime JSON; gateway paths refuse lossy export.
        for (badUrl in listOf("https://demo:synthetic@coord.example:443", "ftp://coord.example:443", "https://coord.example:70000")) {
            val badCfg = ProxyConfig(
                protocol = ProxyProtocol.HYSTERIA2,
                server = "fallback.example",
                realmUrl = badUrl,
                realmId = "lab",
                realmToken = "unit",
                password = "unit",
            )
            assertNull(SingBoxConfigBuilder.normalizeRealmUrl(badUrl))
            assertEquals("", ShareLinkParser.exportLink("r", badCfg))
            val built = SingBoxConfigBuilder.buildUrlTestConfig(badCfg, AppSettings())
            assertFalse("invalid URL $badUrl leaked into runtime config", built.contains(badUrl))
            assertFalse("raw userinfo leaked into runtime config", built.contains("synthetic@"))
            val ob = json.parseToJsonElement(built).jsonObject["outbounds"]!!.jsonArray
                .map { it.jsonObject }.first { it["type"]?.jsonPrimitive?.content == "hysteria2" }
            assertEquals("", ob["realm"]!!.jsonObject["server_url"]!!.jsonPrimitive.content)
        }
        val pathRealmCfg = ProxyConfig(
            protocol = ProxyProtocol.HYSTERIA2,
            server = "coord.example",
            realmUrl = "https://coord.example/gateway",
            realmId = "lab",
            realmToken = "unit",
            password = "unit",
        )
        assertEquals("", ShareLinkParser.exportLink("r", pathRealmCfg))
        val rootSlashRealm = ShareLinkParser.exportLink("r", pathRealmCfg.copy(realmUrl = "https://coord.example/"))
        assertTrue(rootSlashRealm.startsWith("hysteria2+realm://unit@coord.example/lab?"))

        // 3. Cross-layer XHTTP download-settings TLS flags merge fail-closed across all 4 combinations.
        for ((outer, inner) in listOf(false to true, true to false, false to false, true to true)) {
            val yaml = """
                proxies:
                  - name: sample
                    type: vless
                    server: up.example
                    port: 443
                    uuid: 11111111-2222-3333-4444-555555555555
                    tls: true
                    network: xhttp
                    xhttp-opts:
                      path: /up
                      download-settings:
                        server: down.example
                        port: 8443
                        tls: true
                        skip-cert-verify: $outer
                        tls-settings:
                          allow-insecure: $inner
            """.trimIndent()
            val extra = SubscriptionParser.parseContent(yaml).single().config.xhttpExtra
            val dl = json.parseToJsonElement(extra).jsonObject["downloadSettings"]!!.jsonObject
            assertEquals(
                "outer=$outer inner=$inner",
                outer && inner,
                dl["tlsSettings"]!!.jsonObject["allowInsecure"]!!.jsonPrimitive.boolean,
            )
        }

        // 4. AWG case-insensitive duplicate keys and malformed JSON/URI must be rejected cleanly without throwing.
        assertNull(ShareLinkParser.parseLine("wireguard://PRIV@198.51.100.1:51820?publickey=PUB&amnezia=%7B%22Jc%22%3A4%2C%22jc%22%3A5%7D"))
        assertNull(ShareLinkParser.parseLine("wireguard://PRIV@198.51.100.1:51820?publickey=PUB&amnezia=not-json"))
        val mixedJson = """
            {
              "endpoints": [
                {"type":"amneziawg","tag":"dup","private_key":"PRIV","amnezia":{"Jc":"4","jc":"5"},"peers":[{"address":"198.51.100.1","port":51820,"public_key":"PUB"}]},
                {"type":"openconnect","tag":"bad-oc","server":"https://bad host/path"}
              ],
              "outbounds": [
                {"type":"hysteria2","tag":"bad-realm","password":"pw","realm":{"server_url":"https://user:pass@coord.example","realm_id":"lab"}},
                {"type":"socks","tag":"ok","server":"198.51.100.2","server_port":1080}
              ]
            }
        """.trimIndent()
        val mixedParsed = SubscriptionParser.parseContent(mixedJson, nodesOnly = true)
        assertEquals(listOf("ok"), mixedParsed.map { it.name })
        assertTrue(
            SubscriptionParser.parseContent(
                "proxies:\n  - name: dup\n    type: wireguard\n    server: 198.51.100.1\n    port: 51820\n    private-key: PRIV\n    public-key: PUB\n    amnezia-wg-option:\n      Jc: 4\n      jc: 5\n",
            ).isEmpty(),
        )
        assertTrue(
            SubscriptionParser.parseContent(
                "[Interface]\nPrivateKey = PRIV\nJc = 4\njc = 5\n[Peer]\nPublicKey = PUB\nEndpoint = 198.51.100.1:51820\n",
            ).isEmpty(),
        )
    }

    @Test
    fun r3DependencyIntegrityCustomFallbackAndAwgBlankTemplate() {
        // 1. Invalid-only sing-box JSON must NEVER fall back to CUSTOM in either nodesOnly or default mode.
        val badRealmOnly = """{"outbounds":[{"type":"hysteria2","tag":"bad","password":"pw","realm":{"server_url":"https://demo:synthetic@coord.example","realm_id":"lab","stun_servers":["stun.example:3478"]},"tls":{"enabled":true}}]}"""
        val badAwgOnly = """{"endpoints":[{"type":"amneziawg","tag":"dup","private_key":"PRIV","amnezia":{"Jc":"4","jc":"5"},"peers":[{"address":"198.51.100.1","port":51820,"public_key":"PUB"}]}]}"""
        for (raw in listOf(badRealmOnly, badAwgOnly)) {
            assertTrue(SubscriptionParser.isRejectedOnlySingBoxJson(raw))
            assertTrue(SubscriptionParser.parseContent(raw, nodesOnly = true).isEmpty())
            assertTrue(SubscriptionParser.parseContent(raw, nodesOnly = false).isEmpty())
        }
        // Unknown native sing-box types (tor/tailscale) keep CUSTOM fallback.
        val customTor = """{"outbounds":[{"type":"tor","tag":"proxy"}]}"""
        assertFalse(SubscriptionParser.isRejectedOnlySingBoxJson(customTor))
        assertEquals(ProxyProtocol.CUSTOM, SubscriptionParser.parseContent(customTor, nodesOnly = true).single().config.protocol)

        // 2. AWG .conf omits empty optional I1-I5 templates while still rejecting duplicate I1/i1 and blank Jc.
        val blankI1Conf = "[Interface]\nPrivateKey = PRIV\nJc = 4\nJmin = 12\nJmax = 42\nI1 =\n[Peer]\nPublicKey = PUB\nEndpoint = 198.51.100.1:51820\n"
        val awgCfg = SubscriptionParser.parseContent(blankI1Conf, nodesOnly = true).single().config
        assertFalse(awgCfg.wgAmnezia.containsKey("i1"))
        assertEquals("4", awgCfg.wgAmnezia["jc"])
        assertEquals("42", awgCfg.wgAmnezia["jmax"])

        val dupI1Conf = "[Interface]\nPrivateKey = PRIV\nJc = 4\nI1 =\ni1 = <c>\n[Peer]\nPublicKey = PUB\nEndpoint = 198.51.100.1:51820\n"
        assertTrue(SubscriptionParser.parseContent(dupI1Conf, nodesOnly = true).isEmpty())
        val blankJcConf = "[Interface]\nPrivateKey = PRIV\nJc =\n[Peer]\nPublicKey = PUB\nEndpoint = 198.51.100.1:51820\n"
        assertTrue(SubscriptionParser.parseContent(blankJcConf, nodesOnly = true).isEmpty())

        // 3. Full-config detour dependency validator catches missing entries, broken groups, and cycles before DB write.
        val validProxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "entry"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "mid", dialerProxyName = "entry"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "exit", dialerProxyName = "mid"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "via-group", dialerProxyName = "entry-group"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "direct-hop", dialerProxyName = "DIRECT"),
        )
        val validGroups = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("entry")),
        )
        assertNull(HacBoxRepository.validateBundleDependencies(validProxies, validGroups))

        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                listOf(com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "office", dialerProxyName = "missing-entry")),
                emptyList(),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                listOf(com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "office", dialerProxyName = "entry-group")),
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("dropped-entry"))),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                listOf(
                    com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "a", dialerProxyName = "b"),
                    com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "b", dialerProxyName = "a"),
                ),
                emptyList(),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                listOf(com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "office", dialerProxyName = "self-group")),
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "self-group", members = listOf("office"))),
            ),
        )
    }

    @Test
    fun r4RefreshZeroNodeBridgeCyclesAndRegexGuards() {
        // 1. CoreBridge JSON decoder must decode both [] and legacy null slices without JsonDecodingException.
        val decoderField = com.hacrubin.hacbox.service.CoreBridge::class.java.getDeclaredField("json")
        decoderField.isAccessible = true
        val bridgeJson = decoderField.get(com.hacrubin.hacbox.service.CoreBridge) as kotlinx.serialization.json.Json
        for (raw in listOf(
            """{"format":"clash_yaml","proxies":null,"policyGroups":[{"tag":"picker","type":"selector","members":["entry"],"intervalSec":600,"toleranceMs":50}],"warnings":["skipped invalid socks5 proxy \"entry\""]}""",
            """{"format":"clash_yaml","proxies":[],"policyGroups":[{"tag":"picker","type":"selector","members":["entry"],"intervalSec":600,"toleranceMs":50}],"warnings":["skipped invalid socks5 proxy \"entry\""]}""",
        )) {
            val dto = bridgeJson.decodeFromString(com.hacrubin.hacbox.data.model.FullSubscriptionBundleDto.serializer(), raw)
            assertEquals(0, dto.proxies.size)
            assertEquals(1, dto.warnings.size)
        }

        // 2. Valid sibling in a policy group MUST NOT mask an explicit proxy cycle or selector self-cycle.
        val proxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "entry"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "office", dialerProxyName = "entry-group"),
        )
        assertNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("entry"))),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("entry", "office"))),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("office", "entry"))),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", members = listOf("entry", "entry-group"))),
            ),
        )

        // 3. Invalid includeRegex / excludeRegex must be rejected upfront, while unfiltered dynamic group still passes.
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", includeAllNodes = true, includeRegex = "[")),
            ),
        )
        assertNotNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", includeAllNodes = true, excludeRegex = "(")),
            ),
        )
        assertNull(
            HacBoxRepository.validateBundleDependencies(
                proxies,
                listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry-group", includeAllNodes = true)),
            ),
        )
    }

    @Test
    fun r5GoRe2FilterParityAndBridgeValidation() {
        val proxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "TW01"),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "office", dialerProxyName = "pool"),
        )
        for (validRe in listOf(
            "^TW01$",
            "(?i)TW|SG",
            "(?-i:TW)",
            "(?:TW|UK)",
            "(?P<region>TW)",
            "^(?<region>TW)[0-9]+$",
            "^TW[[:digit:]]+$",
            "^\\124W01$",
            "\\QTW01\\E",
        )) {
            assertNull(
                "valid Go RE2 pattern $validRe rejected or failed to match TW01",
                HacBoxRepository.validateBundleDependencies(
                    proxies,
                    listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "pool", includeAllNodes = true, includeRegex = validRe)),
                ),
            )
        }
        for (invalidRe2 in listOf(
            "^(?!office).*",
            "(?=TW01)",
            "(?<=a)b",
            "(?<!a)b",
            "(?>foo)",
            "(a)\\1",
            "a++",
            "(?x)foo",
            "(?i-)foo",
            "TW01\\Z",
            "[a-z&&[^bc]]",
            "^TW[[:bogus:]]+$",
        )) {
            assertNotNull(
                "RE2-incompatible pattern $invalidRe2 was accepted on JVM",
                HacBoxRepository.validateBundleDependencies(
                    proxies,
                    listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "pool", includeAllNodes = true, includeRegex = invalidRe2)),
                ),
            )
        }
    }

    @Test
    fun r7StableProfileIdRemapAcrossCollisionsAndAccounts() {
        // 1. Legacy empty configJson with swapped "(2)" suffix still preserves exact host identity.
        val oldSwap = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 1L, groupId = 8L, name = "Berlin01", protocol = "SOCKS5", server = "a.example", serverPort = 1080, configJson = "{}"),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 2L, groupId = 8L, name = "Berlin01 (2)", protocol = "SOCKS5", server = "b.example", serverPort = 1080, configJson = "{}"),
        )
        val newSwap = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 3L, groupId = 8L, name = "Berlin01", protocol = "SOCKS5", server = "b.example", serverPort = 1080, configJson = "{}"),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 4L, groupId = 8L, name = "Berlin01 (2)", protocol = "SOCKS5", server = "a.example", serverPort = 1080, configJson = "{}"),
        )
        val swapMap = HacBoxRepository.buildProfileIdRemap(oldSwap, newSwap)
        assertEquals(4L, swapMap[1L])
        assertEquals(3L, swapMap[2L])

        // 2. Shared host with two distinct accounts keeps accounts separate even after rename.
        val oldShared = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 10L, groupId = 8L, name = "A1", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"u1","password":"p1"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 11L, groupId = 8L, name = "A2", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"u2","password":"p2"}"""),
        )
        val newShared = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 20L, groupId = 8L, name = "A2-new", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"u2","password":"p2"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 21L, groupId = 8L, name = "A1-new", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"u1","password":"p1"}"""),
        )
        val sharedMap = HacBoxRepository.buildProfileIdRemap(oldShared, newShared)
        assertEquals(21L, sharedMap[10L])
        assertEquals(20L, sharedMap[11L])

        // 3. Same-provider IP rotation stays bound to that provider even when a new inline node takes its name.
        val oldProv = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 30L, groupId = 8L, name = "Berlin01", protocol = "SOCKS5", server = "a1.example", serverPort = 1080, configJson = """{"sourceProvider":"a","sourceName":"Berlin01"}"""),
        )
        val newProv = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 40L, groupId = 8L, name = "Berlin01", protocol = "SOCKS5", server = "inline.example", serverPort = 1080, configJson = """{"sourceProvider":"","sourceName":"Berlin01"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 41L, groupId = 8L, name = "Berlin01 (2)", protocol = "SOCKS5", server = "a2.example", serverPort = 1080, configJson = """{"sourceProvider":"a","sourceName":"Berlin01"}"""),
        )
        val provMap = HacBoxRepository.buildProfileIdRemap(oldProv, newProv)
        assertEquals(41L, provMap[30L])

        // 4. Concrete providerMemberIndices resolves a provider node named "Other" or "Direct" as a node, not group/builtin.
        val concreteProxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "Other", dialerProxyName = "A-only"),
        )
        val cyclicGroups = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "A-only", members = listOf("Other"), providerMemberIndices = listOf(0)),
            com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "Other", members = listOf("DIRECT")),
        )
        assertNotNull(
            "concrete provider node named Other forming a cycle must not be masked by policy group Other",
            HacBoxRepository.validateBundleDependencies(concreteProxies, cyclicGroups),
        )
    }

    @Test
    fun r8RenumberedProviderAccountsAndDetourIndexParity() {
        val old = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 1L, groupId = 1L, name = "Seat1", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-one","sourceProvider":"b","sourceName":"Seat1"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 2L, groupId = 1L, name = "Seat2", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-two","sourceProvider":"b","sourceName":"Seat2"}"""),
        )
        // 1. Reused label Seat1->Seat2, Seat2->Seat3 must stay bound to account-two.
        val reused = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 3L, groupId = 1L, name = "Seat2", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-one","sourceProvider":"b","sourceName":"Seat2"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 4L, groupId = 1L, name = "Seat3", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-two","sourceProvider":"b","sourceName":"Seat3"}"""),
        )
        val reusedMap = HacBoxRepository.buildProfileIdRemap(old, reused)
        assertEquals(3L, reusedMap[1L])
        assertEquals(4L, reusedMap[2L])

        // 2. Paired swap Seat1<->Seat2 on same provider keeps exact accounts.
        val swapped = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 5L, groupId = 1L, name = "Seat2", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-one","sourceProvider":"b","sourceName":"Seat2"}"""),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 6L, groupId = 1L, name = "Seat1", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-two","sourceProvider":"b","sourceName":"Seat1"}"""),
        )
        val swappedMap = HacBoxRepository.buildProfileIdRemap(old, swapped)
        assertEquals(5L, swappedMap[1L])
        assertEquals(6L, swappedMap[2L])

        // 3. Different non-empty providers sharing the same host+account must NOT be treated as equivalent.
        val otherProv = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(id = 7L, groupId = 1L, name = "Seat2", protocol = "SOCKS5", server = "shared.example", serverPort = 1080, configJson = """{"username":"account-two","sourceProvider":"other-prov","sourceName":"Seat2"}"""),
        )
        assertNull(HacBoxRepository.buildProfileIdRemap(old, otherProv)[2L])

        // 4. Pre-resolved dialerProxyIndex binds exit directly to same-provider entry even under display name collision.
        val detourProxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "entry", dialerProxyName = "exit"), // cyclic inline entry
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "entry (2)"),                       // clean provider entry
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(name = "exit", dialerProxyName = "entry", dialerProxyIndex = 1),
        )
        assertNull(
            "exit bound via dialerProxyIndex=1 to clean provider entry should not collide with cyclic inline entry",
            HacBoxRepository.validateBundleDependencies(detourProxies, emptyList()),
        )
    }

    @Test
    fun r9OfflinePolicyGroupSourceNameParityAndRefreshDetourStability() {
        val decode: (com.hacrubin.hacbox.data.db.ProxyProfileEntity) -> ProxyConfig = { entity ->
            runCatching { json.decodeFromString<ProxyConfig>(entity.configJson) }.getOrElse { ProxyConfig() }
        }
        val profiles = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 1L, groupId = 1L, name = "Berlin01", protocol = "SOCKS5", server = "a.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"a.example","serverPort":1080,"sourceProvider":"a","sourceName":"Berlin01"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 2L, groupId = 1L, name = "Berlin01 (2)", protocol = "SOCKS5", server = "b.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"b.example","serverPort":1080,"sourceProvider":"b","sourceName":"Berlin01"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 3L, groupId = 1L, name = "Safe", protocol = "SOCKS5", server = "safe.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"safe.example","serverPort":1080,"sourceProvider":"b","sourceName":"Safe"}""",
            ),
        )

        // 1. Imported dynamic groups filter against original sourceName (matching Go runtime),
        // while manual dynamic groups (originGroupId == 0L) continue filtering display name.
        val groups = listOf(
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "imp-inc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                includeRegex = "^Berlin01$", originGroupId = 1L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "imp-exc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                excludeRegex = "^Berlin01$", originGroupId = 1L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "imp-re2", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                includeRegex = "(?i)^(?P<city>berlin01)$", originGroupId = 1L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "man-inc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                includeRegex = "^Berlin01$", originGroupId = 0L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "man-exc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                excludeRegex = "^Berlin01$", originGroupId = 0L,
            ),
        )
        val offlineModels = com.hacrubin.hacbox.ui.screens.buildPolicyGroupDisplayModels(
            persistedGroups = groups,
            runtimeGroups = emptyList(),
            profiles = profiles,
            decodeConfig = decode,
            stripEmojis = false,
            isEnglish = true,
            activeSubGroupId = 1L,
        ).associate { it.tag to it.candidates.map { c -> c.targetTag } }

        assertEquals(listOf("node_1", "node_2"), offlineModels["imp-inc"])
        assertEquals(listOf("node_3"), offlineModels["imp-exc"])
        assertEquals(listOf("node_1", "node_2"), offlineModels["imp-re2"])
        assertEquals(listOf("node_1"), offlineModels["man-inc"])
        assertEquals(listOf("node_2", "node_3"), offlineModels["man-exc"])

        // Runtime snapshot matches offline candidates identically on toggle.
        val runtimeSnapshots = listOf(
            com.hacrubin.hacbox.data.model.OutboundGroupSnapshot(tag = "imp-inc", type = "selector", selected = "node_1", all = listOf("node_1", "node_2")),
            com.hacrubin.hacbox.data.model.OutboundGroupSnapshot(tag = "imp-exc", type = "selector", selected = "node_3", all = listOf("node_3")),
        )
        val onlineModels = com.hacrubin.hacbox.ui.screens.buildPolicyGroupDisplayModels(
            persistedGroups = groups,
            runtimeGroups = runtimeSnapshots,
            profiles = profiles,
            decodeConfig = decode,
            stripEmojis = false,
            isEnglish = true,
            activeSubGroupId = 1L,
        ).associate { it.tag to it.candidates.map { c -> c.targetTag } }
        assertEquals(onlineModels["imp-inc"], offlineModels["imp-inc"])
        assertEquals(onlineModels["imp-exc"], offlineModels["imp-exc"])

        // 2. Refresh detour stability blocks silent cross-provider & node<->group shifts while allowing legitimate refreshes.
        val existing = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 10L, groupId = 1L, name = "entry", protocol = "SOCKS5", server = "a.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"a.example","serverPort":1080,"sourceProvider":"a","sourceName":"entry"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 11L, groupId = 1L, name = "entry (2)", protocol = "SOCKS5", server = "b.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"b.example","serverPort":1080,"sourceProvider":"b","sourceName":"entry"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 12L, groupId = 1L, name = "office", protocol = "SOCKS5", server = "office.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"office.example","serverPort":1080,"detourRef":"node:11","sourceProvider":"b","sourceName":"office"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 13L, groupId = 1L, name = "gw-office", protocol = "SOCKS5", server = "gwoffice.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"gwoffice.example","serverPort":1080,"detourRef":"pg:gateway","sourceProvider":"b","sourceName":"gw-office"}""",
            ),
        )
        // Cross-provider hijack (b's entry disappeared, fallback resolved to a's entry at idx 0) -> REJECT
        val shiftedToA = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "entry", providerName = "a",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "a.example", serverPort = 1080, sourceProvider = "a", sourceName = "entry"),
            ),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "office", providerName = "b", dialerProxyName = "entry", dialerProxyIndex = 0,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "office.example", serverPort = 1080, sourceProvider = "b", sourceName = "office"),
            ),
        )
        assertNotNull(HacBoxRepository.validateRefreshDetourStability(existing, shiftedToA, emptyList()))

        // Node -> new policy group of same name -> REJECT
        val shiftedNodeToPg = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "office", providerName = "b", dialerProxyName = "entry", dialerProxyIndex = null,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "office.example", serverPort = 1080, sourceProvider = "b", sourceName = "office"),
            ),
        )
        val entryGroup = listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry", members = listOf("DIRECT")))
        assertNotNull(HacBoxRepository.validateRefreshDetourStability(existing, shiftedNodeToPg, entryGroup))

        // Policy group removed -> falls back to same-named node -> REJECT
        val shiftedPgToNode = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "gateway", providerName = "b",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "new.example", serverPort = 1080, sourceProvider = "b", sourceName = "gateway"),
            ),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "gw-office", providerName = "b", dialerProxyName = "gateway", dialerProxyIndex = 0,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "gwoffice.example", serverPort = 1080, sourceProvider = "b", sourceName = "gw-office"),
            ),
        )
        assertNotNull(HacBoxRepository.validateRefreshDetourStability(existing, shiftedPgToNode, emptyList()))

        // Same-provider IP rotation (b -> b) -> ALLOW
        val rotatedB = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "entry", providerName = "b",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "b2.example", serverPort = 1080, sourceProvider = "b", sourceName = "entry"),
            ),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "office", providerName = "b", dialerProxyName = "entry", dialerProxyIndex = 0,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "office.example", serverPort = 1080, sourceProvider = "b", sourceName = "office"),
            ),
        )
        assertNull(HacBoxRepository.validateRefreshDetourStability(existing, rotatedB, emptyList()))

        // Explicit target rename (entry -> alt) -> ALLOW
        val renamedDetour = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "alt", providerName = "a",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "alt.example", serverPort = 1080, sourceProvider = "a", sourceName = "alt"),
            ),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "office", providerName = "b", dialerProxyName = "alt", dialerProxyIndex = 0,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "office.example", serverPort = 1080, sourceProvider = "b", sourceName = "office"),
            ),
        )
        assertNull(HacBoxRepository.validateRefreshDetourStability(existing, renamedDetour, emptyList()))
    }

    @Test
    fun r10UnicodeRegexExplicitSuffixEditAndFixedGroupMemberStability() {
        val decode: (com.hacrubin.hacbox.data.db.ProxyProfileEntity) -> ProxyConfig = { entity ->
            runCatching { json.decodeFromString<ProxyConfig>(entity.configJson) }.getOrElse { ProxyConfig() }
        }
        val profiles = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 1L, groupId = 1L, name = "Berlin01", protocol = "SOCKS5", server = "a.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"a.example","serverPort":1080,"sourceProvider":"a","sourceName":"Berlin01"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 2L, groupId = 1L, name = "Berlin01 (2)", protocol = "SOCKS5", server = "b.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"b.example","serverPort":1080,"sourceProvider":"b","sourceName":"Berlin01"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 3L, groupId = 1L, name = "Safe", protocol = "SOCKS5", server = "safe.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"safe.example","serverPort":1080,"sourceProvider":"b","sourceName":"Safe"}""",
            ),
        )

        // 1. Unicode property classes followed by `+` must compile cleanly (not misclassified as possessive `}+`),
        // while true possessive repetition `{1,3}+` must still be rejected.
        assertNotNull(HacBoxRepository.compileGoRe2ForJvm("""^\p{L}+[0-9]+$""").first)
        assertNotNull(HacBoxRepository.compileGoRe2ForJvm("""^Berlin\p{Nd}+$""").first)
        assertNotNull(HacBoxRepository.compileGoRe2ForJvm("""^\QBerlin01\E$""").first)
        assertNull(HacBoxRepository.compileGoRe2ForJvm("""^a{1,3}+$""").first)
        assertNull(HacBoxRepository.compileGoRe2ForJvm("""^\p{L}++$""").first)

        val groups = listOf(
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "imp-unicode-inc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                includeRegex = """^\p{L}+[0-9]+$""", originGroupId = 1L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "imp-nd-exc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                excludeRegex = """^Berlin\p{Nd}+$""", originGroupId = 1L,
            ),
            com.hacrubin.hacbox.data.model.PolicyGroupDto(
                tag = "man-unicode-inc", type = "selector", includeAllNodes = true, sourceGroupIds = listOf(1L),
                includeRegex = """^\p{L}+[0-9]+$""", originGroupId = 0L,
            ),
        )
        val offline = com.hacrubin.hacbox.ui.screens.buildPolicyGroupDisplayModels(
            persistedGroups = groups,
            runtimeGroups = emptyList(),
            profiles = profiles,
            decodeConfig = decode,
            stripEmojis = false,
            isEnglish = true,
            activeSubGroupId = 1L,
        ).associate { it.tag to it.candidates.map { c -> c.targetTag } }

        assertEquals(listOf("node_1", "node_2"), offline["imp-unicode-inc"])
        assertEquals(listOf("node_3"), offline["imp-nd-exc"])
        assertEquals(listOf("node_1"), offline["man-unicode-inc"])

        // 2. Explicit edit from "entry" to newly created policy group "entry (2)" must NOT be falsely rejected.
        val existing = listOf(
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 10L, groupId = 1L, name = "entry", protocol = "SOCKS5", server = "a.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"a.example","serverPort":1080,"sourceProvider":"a","sourceName":"entry"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 11L, groupId = 1L, name = "entry (2)", protocol = "SOCKS5", server = "b.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"b.example","serverPort":1080,"sourceProvider":"b","sourceName":"entry"}""",
            ),
            com.hacrubin.hacbox.data.db.ProxyProfileEntity(
                id = 12L, groupId = 1L, name = "office", protocol = "SOCKS5", server = "office.example", serverPort = 1080,
                configJson = """{"protocol":"SOCKS5","server":"office.example","serverPort":1080,"detourRef":"node:11","sourceProvider":"b","sourceName":"office"}""",
            ),
        )
        val explicitSuffixEdit = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "office", providerName = "b", dialerProxyName = "entry (2)", dialerProxyIndex = null,
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "office.example", serverPort = 1080, sourceProvider = "b", sourceName = "office"),
            ),
        )
        val suffixGroup = listOf(com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "entry (2)", members = listOf("DIRECT")))
        assertNull(HacBoxRepository.validateRefreshDetourStability(existing, explicitSuffixEdit, suffixGroup))

        // 3. Fixed policy group member `proxies: [entry]` shifting from provider b -> provider a must be rejected.
        val existingGateway = listOf(
            com.hacrubin.hacbox.data.model.PolicyGroupDto(tag = "gateway", type = "selector", memberRefs = listOf("node:11"), originGroupId = 1L),
        )
        val incomingCollisionProxies = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "entry", providerName = "a",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "a.example", serverPort = 1080, sourceProvider = "a", sourceName = "entry"),
            ),
            com.hacrubin.hacbox.data.model.ParsedFullProxyDto(
                name = "entry (2)", providerName = "b",
                config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "b.example", serverPort = 1080, sourceProvider = "b", sourceName = "entry"),
            ),
        )
        val incomingGateway = listOf(
            com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto(tag = "gateway", members = listOf("entry")),
        )
        assertNotNull(
            HacBoxRepository.validateRefreshDetourStability(existing, incomingCollisionProxies, incomingGateway, existingGateway),
        )
    }
}
