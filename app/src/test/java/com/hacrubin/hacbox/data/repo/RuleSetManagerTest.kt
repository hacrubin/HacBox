package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.ui.components.inferCountryCodeFromNodeName
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleSetManagerTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun validateTagRejectsTraversalAndAcceptsOfficialTags() {
        assertNull(RuleSetManager.validateTag(""))
        assertNull(RuleSetManager.validateTag("../etc/passwd"))
        assertNull(RuleSetManager.validateTag("a/b"))
        assertNull(RuleSetManager.validateTag("a\\b"))
        assertNull(RuleSetManager.validateTag("foo..bar"))
        assertNull(RuleSetManager.validateTag("-leading"))

        assertEquals("geosite-geolocation-!cn", RuleSetManager.validateTag(" geosite-geolocation-!cn "))
        assertEquals("custom_rules.v1", RuleSetManager.validateTag("custom_rules.v1"))
        assertEquals("geosite-cn", RuleSetManager.validateTag("GEOSITE-CN"))
        assertTrue(RuleSetManager.isBundledTag("geosite-cn"))
        assertTrue(RuleSetManager.isBundledTag("GEOSITE-CN"))
        assertFalse(RuleSetManager.isBundledTag("geosite-openai"))

        // Reject spoofed SRS headers with invalid zlib payloads and unsupported versions (locked sing-box v1.14.6 supports v1..v5).
        val fakeSrs = byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 1, 0, 0, 0, 1, 9, 9)
        assertFalse(RuleSetManager.isValidSrsBytes(fakeSrs))
        assertFalse(RuleSetManager.isValidJsonRuleSetBytes("""{"version":0,"rules":[{"domain_suffix":["example.com"]}]}""".toByteArray()))
        assertFalse(RuleSetManager.isValidJsonRuleSetBytes("""{"version":6,"rules":[{"domain_suffix":["example.com"]}]}""".toByteArray()))
        assertFalse(RuleSetManager.isValidJsonRuleSetBytes("""{"version":999,"rules":[{"domain_suffix":["example.com"]}]}""".toByteArray()))
        for (v in 1..5) {
            assertTrue("JSON rule-set v$v must be accepted", RuleSetManager.isValidJsonRuleSetBytes("""{"version":$v,"rules":[{"domain_suffix":["example.com"]}]}""".toByteArray()))
        }
    }

    @Test
    fun missingRuleSetDoesNotBroadenPackageDirectRule() {
        val cfg = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "198.51.100.1",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
        )
        val settings = AppSettings(outboundMode = OutboundMode.RULE)
        val rules = listOf(
            RoutingRuleEntity(
                id = 1L,
                name = "Office Only",
                enabled = true,
                packages = "com.example.demo",
                ruleSets = "office-missing",
                outbound = "direct",
            ),
        )
        val built = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = settings,
            rules = rules,
            ruleSetPaths = emptyMap(),
        )
        val root = json.parseToJsonElement(built).jsonObject
        val routeRules = root["route"]!!.jsonObject["rules"]!!.jsonArray
        val dnsRules = root["dns"]!!.jsonObject["rules"]!!.jsonArray
        val widenedRoute = routeRules.any { elem -> elem.jsonObject["package_name"] != null }
        val widenedDns = dnsRules.any { elem -> elem.jsonObject["package_name"] != null }
        assertFalse("missing rule_set must never widen package rule in route", widenedRoute)
        assertFalse("missing rule_set must never widen package rule in dns", widenedDns)

        // Under direct fallback, missing rule_set for a proxy/non-direct rule must fail closed.
        val proxyRule = RoutingRuleEntity(
            id = 2L,
            name = "Office Proxy",
            enabled = true,
            packages = "com.example.demo",
            ruleSets = "office-missing",
            outbound = "proxy",
        )
        val rejected = runCatching {
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = cfg,
                settings = settings,
                rules = listOf(proxyRule),
                ruleSetPaths = emptyMap(),
                defaultFinalOutbound = "direct",
            )
        }.exceptionOrNull()
        assertTrue(
            "missing rule_set for proxy rule under direct fallback must be rejected",
            rejected is IllegalStateException && rejected.message.orEmpty().contains("office-missing"),
        )

        // Even under proxy fallback, missing rule_set for a proxy rule ahead of an app-wide direct rule must fail closed.
        val restDirect = RoutingRuleEntity(
            id = 3L,
            name = "Rest of App Direct",
            enabled = true,
            orderIndex = 1,
            packages = "com.example.demo",
            outbound = "direct",
        )
        val rejectedBeforeDirect = runCatching {
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = cfg,
                settings = settings,
                rules = listOf(proxyRule, restDirect),
                ruleSetPaths = emptyMap(),
                defaultFinalOutbound = "proxy",
            )
        }.exceptionOrNull()
        assertTrue(
            "missing rule_set for proxy rule ahead of direct rule must be rejected even under proxy fallback",
            rejectedBeforeDirect is IllegalStateException && rejectedBeforeDirect.message.orEmpty().contains("office-missing"),
        )

        // Disjoint network or port rules (e.g. TCP proxy missing rule-set + later UDP direct) must succeed under proxy fallback.
        val tcpOffice = RoutingRuleEntity(
            id = 4L,
            name = "Office TCP Proxy",
            enabled = true,
            orderIndex = 0,
            network = "tcp",
            ruleSets = "office-missing",
            outbound = "proxy",
        )
        val udpDirect = RoutingRuleEntity(
            id = 5L,
            name = "UDP Direct",
            enabled = true,
            orderIndex = 1,
            network = "udp",
            outbound = "direct",
        )
        val tcpDirect = RoutingRuleEntity(
            id = 6L,
            name = "TCP Direct",
            enabled = true,
            orderIndex = 1,
            network = "tcp",
            outbound = "direct",
        )
        val disjointOk = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = settings,
            rules = listOf(tcpOffice, udpDirect),
            ruleSetPaths = emptyMap(),
            defaultFinalOutbound = "proxy",
        )
        assertTrue(disjointOk.contains("\"network\": \"udp\""))
        val overlapRejected = runCatching {
            SingBoxConfigBuilder.buildRuntimeConfig(
                config = cfg,
                settings = settings,
                rules = listOf(tcpOffice, tcpDirect),
                ruleSetPaths = emptyMap(),
                defaultFinalOutbound = "proxy",
            )
        }.exceptionOrNull()
        assertTrue(
            "overlapping TCP direct rule must still reject missing TCP proxy rule-set",
            overlapRejected is IllegalStateException,
        )

        // Package-scoped UDP:443 block must not expand into a global QUIC reject in GLOBAL mode.
        val globalSettings = settings.copy(outboundMode = OutboundMode.GLOBAL)
        val pkgQuic = RoutingRuleEntity(
            id = 7L,
            name = "Single App QUIC",
            enabled = true,
            packages = "com.example.mobile",
            network = "udp",
            ports = "443",
            outbound = "block",
        )
        val globalBuilt = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = globalSettings,
            rules = listOf(pkgQuic),
            ruleSetPaths = emptyMap(),
        )
        assertFalse(
            "package-scoped UDP:443 block must not trigger global QUIC reject",
            globalBuilt.contains("\"action\": \"reject\""),
        )
    }

    @Test
    fun normalizeFormatInfersSourceFromJsonUrl() {
        assertEquals("source", RuleSetManager.normalizeFormat("", "https://example.com/list.json?v=1"))
        assertEquals("binary", RuleSetManager.normalizeFormat("", "https://example.com/list.srs"))
        assertEquals("source", RuleSetManager.normalizeFormat("source", "https://example.com/raw"))
        assertEquals("binary", RuleSetManager.normalizeFormat("binary", "https://example.com/file.json"))
    }

    @Test
    fun configBuilderEmitsSourceFormatForJsonRuleSetAndPackageNameForAppRules() {
        val cfg = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "198.51.100.1",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
        )
        val settings = AppSettings(outboundMode = OutboundMode.RULE)
        val rules = listOf(
            RoutingRuleEntity(
                id = 1L,
                name = "Custom App + JSON RuleSet",
                enabled = true,
                packages = "com.openai.chatgpt, com.termux",
                ruleSets = "custom-json, custom-srs",
                outbound = "proxy",
            ),
        )
        val built = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = settings,
            rules = rules,
            ruleSetPaths = mapOf(
                "custom-json" to "/data/rulesets/custom-json.json",
                "custom-srs" to "/data/rulesets/custom-srs.srs",
            ),
        )
        val root = json.parseToJsonElement(built).jsonObject
        val route = root["route"]!!.jsonObject
        val ruleSets = route["rule_set"]!!.jsonArray
        val byTag = ruleSets.associate { elem ->
            val obj = elem.jsonObject
            obj["tag"]!!.jsonPrimitive.content to obj
        }
        assertEquals("source", byTag["custom-json"]!!["format"]!!.jsonPrimitive.content)
        assertEquals("local", byTag["custom-json"]!!["type"]!!.jsonPrimitive.content)
        assertEquals("binary", byTag["custom-srs"]!!["format"]!!.jsonPrimitive.content)

        val routeRules = route["rules"]!!.jsonArray
        val pkgRule = routeRules.firstOrNull { elem ->
            elem.jsonObject["package_name"] != null
        }?.jsonObject
        assertNotNull(pkgRule)
        val pkgs = pkgRule!!["package_name"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("com.openai.chatgpt", "com.termux"), pkgs)
    }

    @Test
    fun routingProfileDefaultFinalOutboundAndDualPerAppLists() {
        val cfg = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "198.51.100.1",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
        )
        val settings = AppSettings(outboundMode = OutboundMode.RULE)
        val builtDirect = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = settings,
            rules = emptyList(),
            defaultFinalOutbound = "direct",
        )
        val rootDirect = json.parseToJsonElement(builtDirect).jsonObject
        assertEquals("direct", rootDirect["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)

        val builtProxy = SingBoxConfigBuilder.buildRuntimeConfig(
            config = cfg,
            settings = settings,
            rules = emptyList(),
            defaultFinalOutbound = "proxy",
        )
        val rootProxy = json.parseToJsonElement(builtProxy).jsonObject
        assertEquals("proxy", rootProxy["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)

        // Switching per-app mode preserves Bypass vs Proxy-Only lists independently.
        val s1 = AppSettings()
            .withPerAppPackages(bypassMode = true, packages = setOf("com.tencent.mm", "com.taobao.taobao"))
            .withPerAppBypassMode(bypassMode = false)
            .withPerAppPackages(bypassMode = false, packages = setOf("org.telegram.messenger"))
        assertEquals(false, s1.perAppBypassMode)
        assertEquals(setOf("org.telegram.messenger"), s1.perAppPackages)
        assertEquals(setOf("com.tencent.mm", "com.taobao.taobao"), s1.perAppBypassPackages)

        val s2 = s1.withPerAppBypassMode(bypassMode = true)
        assertEquals(true, s2.perAppBypassMode)
        assertEquals(setOf("com.tencent.mm", "com.taobao.taobao"), s2.perAppPackages)
        assertEquals(setOf("org.telegram.messenger"), s2.perAppProxyPackages)
    }

    @Test
    fun landmarkCountryInferenceAndDashboardStyleDefault() {
        assertEquals(DashboardStyle.LANDMARK, AppSettings().dashboardStyle)
        assertEquals("US", inferCountryCodeFromNodeName("[美国] Hy2"))
        assertEquals("JP", inferCountryCodeFromNodeName("🇯🇵 Tokyo 01"))
        assertEquals("HK", inferCountryCodeFromNodeName("香港 IEPL 02"))
        assertEquals("SG", inferCountryCodeFromNodeName("SG-Azure-01"))
        assertEquals("GB", inferCountryCodeFromNodeName("London UK"))
        assertEquals("", inferCountryCodeFromNodeName("Custom Node 01"))
    }

    @Test
    fun localPublishFailureAfterMoveRollsBackAllTags() = withRuleDir { dir ->
        val bundled = RuleSetManager.ALL_BUNDLED_TAGS.first()
        dir.resolve("$bundled.srs").writeText("bundled-old")
        dir.resolve("custom.srs").writeText("custom-old")
        fun staged(tag: String, format: String) = RuleSetManager.StagedRuleSet(
            CustomRuleSetEntity(tag = tag, sourceType = "REMOTE_URL", format = format, url = "https://example.test/new"),
            dir.resolve("$tag.new.tmp").apply { writeText("new") }, format,
        )
        val staged = linkedMapOf(bundled to staged(bundled, "binary"), "custom" to staged("custom", "source"))
        val failure = runCatching {
            RuleSetManager.beginBatchPublishInDir(
                dir, staged, emptyList(), emptyList(), emptyList(), emptyList(), localTags = staged.keys,
                beforeTagPublish = { tag ->
                    // Force the source stamp rename to fail AFTER the JSON has replaced the SRS.
                    if (tag == "custom") check(dir.resolve("custom.src").mkdir())
                },
            )
        }
        assertTrue(failure.isFailure)
        assertEquals("bundled-old", dir.resolve("$bundled.srs").readText())
        assertEquals("custom-old", dir.resolve("custom.srs").readText())
        assertEquals(setOf("$bundled.srs", "custom.srs"), dir.list()!!.toSet())
    }

    @Test
    fun localPublishRecoveryUsesRoomMarkerAndPreservesPinnedRuntime() = withRuleDir { dir ->
        val tag = "custom"
        val original = dir.resolve("$tag.srs").apply { writeText("old-binary") }
        dir.resolve("$tag.src").writeText("old-source")
        val pinned = java.io.File(RuleSetManager.pinRuntimeFiles(dir, mapOf(tag to original.path), null).getValue(tag))
        val entry = CustomRuleSetEntity(tag = tag, sourceType = "REMOTE_URL", format = "source", url = "https://example.test/new")
        fun publish() {
            val temp = dir.resolve("new.tmp").apply { writeText("new-json") }
            RuleSetManager.beginBatchPublishInDir(
                dir, mapOf(tag to RuleSetManager.StagedRuleSet(entry, temp, "source")),
                emptyList(), emptyList(), emptyList(), emptyList(), txId = "local", localTags = setOf(tag),
            )
        }
        publish()
        assertFalse(original.exists())
        assertTrue(RuleSetManager.recoverPendingJournalInDir(dir, emptyList(), "previous"))
        assertEquals("old-binary", original.readText())
        assertEquals("old-source", dir.resolve("$tag.src").readText())
        assertFalse(dir.resolve("$tag.json").exists())
        publish()
        assertTrue(RuleSetManager.recoverPendingJournalInDir(dir, listOf(entry), "local"))
        assertFalse(RuleSetManager.recoverPendingJournalInDir(dir, listOf(entry), "local"))
        assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(dir, entry))
        val candidate = RuleSetManager.pinRuntimeFiles(dir, mapOf(tag to dir.resolve("$tag.json").path), pinned.parentFile)
        assertEquals("old-binary", pinned.readText())
        assertEquals("new-json", java.io.File(candidate.getValue(tag)).readText())
        RuleSetManager.releaseRuntimeFiles(pinned.parentFile)
        assertFalse(pinned.exists())
    }

    @Test
    fun recoverPendingJournalCleansOrphanedBackupsOnlyWhenAuthorized() = withRuleDir { dir ->
        val live = dir.resolve("custom.srs").apply { writeText("live-binary") }
        val bakSrs = dir.resolve("custom.srs.123.bak").apply { writeText("old-binary") }
        val bakSrc = dir.resolve("custom.src.123.bak").apply { writeText("old-source") }

        assertFalse(RuleSetManager.recoverPendingJournalInDir(dir, emptyList(), cleanupOrphanedBackups = false))
        assertTrue(bakSrs.exists() && bakSrc.exists())

        assertFalse(RuleSetManager.recoverPendingJournalInDir(dir, emptyList(), cleanupOrphanedBackups = true))
        assertFalse(bakSrs.exists())
        assertFalse(bakSrc.exists())
        assertEquals("live-binary", live.readText())
    }

    private fun withRuleDir(test: (java.io.File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("rule-edit").toFile()
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
