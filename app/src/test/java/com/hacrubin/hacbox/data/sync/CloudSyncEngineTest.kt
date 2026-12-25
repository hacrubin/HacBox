package com.hacrubin.hacbox.data.sync

import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.model.ThemeMode
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.parser.SubscriptionParser
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.RuleSetManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CloudSyncEngineTest {
    @Test
    fun masqueIdentityUsesEffectiveTransport() {
        fun identity(network: String, uri: String = "") = HacBoxRepository.accountIdentityDigest(
            ProxyConfig(
                protocol = ProxyProtocol.MASQUE, server = "edge.example", serverPort = 2408,
                masquePrivateKey = "test-key", masqueNetwork = network, masqueUri = uri,
            ),
        )
        val defaultId = identity("")
        for (alias in listOf("h3", "http3", "quic")) {
            assertEquals(defaultId, identity(alias, "https://cloudflareaccess.com"))
        }
        assertEquals(identity("h2"), identity("http2"))
        assertFalse(defaultId == identity("h2"))
    }

    @Test
    fun clashNaiveSubscriptionDigest() {
        val yaml = "proxies:\n  - {name: N, type: naive, server: n.example, port: 443, username: u, password: p, insecure-concurrency: 3, udp: true, udp-over-tcp: true}"
        val cfg = SubscriptionParser.parseContent(yaml).single().config
        val state = comparisonState(1, 10)
        fun digest(config: ProxyConfig): String {
            val profile = state.profiles.single().copy(
                configJson = CloudSyncCompactJson.encodeToString(ProxyConfig.serializer(), config),
            )
            val (payload, _) = CloudSyncEngine.composePushPayload(
                state.copy(profiles = listOf(profile)), null, listOf(SyncModuleIds.SUBSCRIPTIONS), "Android",
            )
            return payload.modules.getValue(SyncModuleIds.SUBSCRIPTIONS).hash
        }
        // Same vector as TestClashNaiveSubscriptionDigest in the desktop engine.
        val expected = "9b9732959d698e1a"
        assertEquals(expected, digest(cfg))
        assertEquals(expected, digest(cfg.copy(sni = "")))
        assertFalse(digest(cfg.copy(sni = "other.example")) == expected)
        assertFalse(digest(cfg.copy(naiveInsecureConcurrency = 2)) == expected)
    }

    private fun comparisonState(gid: Long, id: Long): AndroidSyncState {
        val ref = "node:$id"
        val settings = AppSettings(
            outboundMode = OutboundMode.RULE,
            proxyGridColumns = 2,
            proxySortMode = com.hacrubin.hacbox.data.model.ProxySortMode.DEFAULT,
            overrideJson = """{"appendRules":["DOMAIN,example.test,$ref"],"appendNodeGroups":[{"tag":"extra","memberRefs":["$ref"]}]}""",
        )
        val group = ProxyGroupEntity(
            id = gid, type = "SUBSCRIPTION", name = "S", subscriptionUrl = "https://sub.example/test",
            lastUpdatedMs = 999, uploadBytes = 123, downloadBytes = 456, totalBytes = 9999, expireTimestampMs = 12345,
        )
        val profile = ProxyProfileEntity(
            id = id, groupId = gid, name = "N", protocol = "NAIVE", server = "n.example", serverPort = 443,
            configJson = """{"protocol":"NAIVE","server":"n.example","serverPort":443,"username":"u","password":"p","naiveUot":false}""",
            latencyMs = 35, uplinkBytes = 123, downlinkBytes = 456, createdAtMs = 889,
        )
        val policy = PolicyGroupDto(
            id = 1, tag = "Choice", type = "selector", selected = ref,
            memberRefs = listOf(ref, "direct"), sourceGroupIds = listOf(gid),
        )
        return AndroidSyncState(
            settings = settings, groups = listOf(group), profiles = listOf(profile), policyGroups = listOf(policy),
            rules = listOf(RoutingRuleEntity(id = 1, name = "R", enabled = true, orderIndex = 0, domainSuffixes = "example.test", outbound = ref, profileId = "default")),
            routingProfiles = emptyList(), customRuleSets = emptyList(),
        )
    }

    @Test
    fun compareReferencesWithoutRestoreFallbacks() {
        fun check(remote: AndroidSyncState, local: AndroidSyncState, changed: Boolean) {
            val (payload, _) = CloudSyncEngine.composePushPayload(remote, null, SyncModuleIds.ALL, "Desktop")
            val raw = CloudSyncCrypto.encodeEnvelope(payload, "")
            val modules = CloudSyncEngine.inspectWithLocal(raw, "", local).modules
            for (id in listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS, SyncModuleIds.PROXY_NETWORK)) {
                val info = modules.single { it.id == id }
                assertTrue(id, info.compatible)
                assertEquals(id, changed, info.changed)
            }
        }
        val remote = comparisonState(1, 10)
        val other = remote.profiles.single()
        val collision = remote.copy(
            groups = listOf(remote.groups.single().copy(subscriptionUrl = "https://other.example/test")),
            profiles = listOf(other.copy(
                server = "other.example", name = "other",
                configJson = other.configJson.replace("n.example", "other.example"),
            )),
        )
        check(remote, collision, true)
        check(remote, comparisonState(50, 1).copy(profiles = emptyList()), true)

        val orphan = remote.copy(
            rules = listOf(remote.rules.single().copy(outbound = "node:999")),
            policyGroups = listOf(remote.policyGroups.single().copy(memberRefs = listOf("node:999", "direct"))),
            settings = remote.settings.copy(overrideJson = """{"appendRules":["MATCH,node:999"]}"""),
        )
        val local = comparisonState(50, 100)
        val fallback = local.copy(
            rules = listOf(local.rules.single().copy(outbound = "proxy")),
            policyGroups = listOf(local.policyGroups.single().copy(memberRefs = listOf("direct"))),
            settings = local.settings.copy(overrideJson = """{"appendRules":["MATCH,REJECT"]}"""),
        )
        check(orphan, fallback, true)
        val unrelated = fallback.copy(policyGroups = listOf(fallback.policyGroups.single().copy(sourceGroupIds = emptyList())))
        check(unrelated, unrelated.copy(profiles = emptyList()), false)
        val literal = remote.copy(settings = remote.settings.copy(
            overrideJson = """{"appendNodeGroups":[{"tag":"extra","memberRefs":["node_10","node_10"]}]}""",
        ))
        check(literal, literal, false)
    }

    @Test
    fun restoreDynamicChoiceUsesTargetFilters() {
        val base = comparisonState(1, 10)
        val local = comparisonState(50, 100)
        for (filter in listOf("^N$", "^other$")) {
            val pg = base.policyGroups.single().copy(
                memberRefs = listOf("block"), selected = "block", includeRegex = filter,
            )
            val remote = base.copy(policyGroups = listOf(pg))
            val (payload, _) = CloudSyncEngine.composePushPayload(remote, null, SyncModuleIds.ALL, "Desktop")
            for (ids in listOf(SyncModuleIds.ALL, listOf(SyncModuleIds.POLICY_GROUPS))) {
                val result = CloudSyncEngine.applyPullPayload(
                    localSettings = local.settings, remote = payload, selectedModules = ids,
                    localProfiles = local.profiles, localGroups = local.groups, localRules = local.rules,
                    localPolicyGroups = local.policyGroups,
                )
                val mapped = if (SyncModuleIds.SUBSCRIPTIONS in ids) "node:10" else "node:100"
                val expected = if (filter == "^N$") mapped else "block"
                assertEquals(filter, expected, result.policyGroups!!.single().selected)
            }
        }
    }

    @Test
    fun restoreKeepsRemoteChoiceWhenLocalChoiceIsInvalid() {
        val base = comparisonState(1, 10)
        val remote = base.copy(policyGroups = listOf(base.policyGroups.single().copy(sourceGroupIds = emptyList())))
        val (payload, _) = CloudSyncEngine.composePushPayload(remote, null, SyncModuleIds.ALL, "Desktop")
        val local = comparisonState(50, 100)
        for (selection in listOf("", "node:999", "removed-group")) {
            for (ids in listOf(SyncModuleIds.ALL, listOf(SyncModuleIds.POLICY_GROUPS))) {
                val result = CloudSyncEngine.applyPullPayload(
                    localSettings = local.settings, remote = payload, selectedModules = ids,
                    localProfiles = local.profiles, localGroups = local.groups, localRules = local.rules,
                    localPolicyGroups = listOf(local.policyGroups.single().copy(selected = selection)),
                )
                val expected = if (SyncModuleIds.SUBSCRIPTIONS in ids) "node:10" else "node:100"
                assertEquals(selection, expected, result.policyGroups!!.single().selected)
            }
        }
    }

    @Test
    fun restoreKeepsDeviceStateAcrossRenumbering() {
        val local = comparisonState(50, 100)
        val base = comparisonState(1, 10)
        val remote = base.copy(
            settings = base.settings.copy(
                outboundMode = OutboundMode.DIRECT, proxyGridColumns = 4,
                proxySortMode = com.hacrubin.hacbox.data.model.ProxySortMode.LATENCY_ASC,
            ),
            policyGroups = listOf(base.policyGroups.single().copy(selected = "direct")),
        )
        val (payload, _) = CloudSyncEngine.composePushPayload(remote, null, SyncModuleIds.ALL, "Desktop")
        // Shared with TestRestoreKeepsDeviceStateAcrossRenumbering in the desktop engine.
        assertEquals("24a04d05481a4af2", payload.modules[SyncModuleIds.SUBSCRIPTIONS]?.hash)
        val raw = CloudSyncCrypto.encodeEnvelope(payload, "")
        val modules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS, SyncModuleIds.PROXY_NETWORK)
        fun changes(input: AndroidSyncState) = CloudSyncEngine.inspectWithLocal(raw, "", input).modules
            .filter { it.compatible }.associate { it.id to it.changed }
        val same = changes(local)
        for (id in modules + listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.APPEARANCE)) {
            assertEquals(id, false, same[id])
        }
        val changed = changes(local.copy(
            rules = listOf(local.rules.single().copy(outbound = "direct")),
            settings = local.settings.copy(overrideJson = """{"appendRules":["DOMAIN,example.test,REJECT"]}"""),
            policyGroups = listOf(local.policyGroups.single().copy(memberRefs = listOf("direct"))),
        ))
        for (id in modules) assertEquals(id, true, changed[id])

        fun restore(input: AndroidSyncState, ids: Collection<String>) = CloudSyncEngine.applyPullPayload(
            localSettings = input.settings, remote = payload, selectedModules = ids,
            localProfiles = input.profiles, localGroups = input.groups, localRules = input.rules,
            localPolicyGroups = input.policyGroups,
        )
        val full = restore(local, SyncModuleIds.ALL)
        val partial = restore(local, modules + SyncModuleIds.APPEARANCE)
        for (result in listOf(full, partial)) {
            assertEquals(OutboundMode.RULE, result.settings.outboundMode)
            assertEquals(2, result.settings.proxyGridColumns)
            assertEquals(local.settings.proxySortMode, result.settings.proxySortMode)
        }
        assertEquals("node:10", full.policyGroups!!.single().selected)
        assertEquals("node:100", partial.policyGroups!!.single().selected)
        for (result in listOf(full, restore(local, listOf(SyncModuleIds.SUBSCRIPTIONS)))) {
            val (groups, profiles) = result.groupsAndProfiles!!
            val p = profiles.single()
            val g = groups.single()
            assertEquals(35, p.latencyMs)
            assertEquals(123L, p.uplinkBytes)
            assertEquals(456L, p.downlinkBytes)
            assertEquals(889L, p.createdAtMs)
            assertEquals(999L, g.lastUpdatedMs)
            assertEquals(123L, g.uploadBytes)
            assertEquals(456L, g.downloadBytes)
            assertEquals(9999L, g.totalBytes)
            assertEquals(12345L, g.expireTimestampMs)
        }
        val old = base.profiles.single()
        val other = base.copy(profiles = listOf(old.copy(configJson = old.configJson.replace("\"p\"", "\"different\""))))
        val fresh = restore(other, listOf(SyncModuleIds.SUBSCRIPTIONS)).groupsAndProfiles!!.second.single()
        assertEquals(0L, fresh.uplinkBytes)
        assertEquals(-1, fresh.latencyMs)
        val legacy = CloudSyncCompactJson.decodeFromString(
            SyncProfileDto.serializer(),
            """{"protocol":"NAIVE","config":{"protocol":"NAIVE","server":"n.example","serverPort":443}}""",
        )
        assertFalse(legacy.config.naiveUot)
    }


    private fun sampleLocalState(): AndroidSyncState = AndroidSyncState(
        settings = AppSettings(
            themeMode = ThemeMode.DARK,
            pureBlackDark = true,
            seedColorIndex = 3,
            language = AppLanguage.ZH_CN,
            perAppEnabled = true,
            perAppBypassMode = true,
            perAppPackages = setOf("com.example.a", "com.example.b"),
            perAppBypassPackages = setOf("com.example.a", "com.example.b"),
            remoteMcp = RemoteMcpSettings(local = true, permission = "admin"),
            webdavPassword = "secret-webdav-pass",
            tailscale = TailscaleConfig(authKey = "tskey-auth-secret"),
            externalController = ExternalControllerSettings(secret = "secret-ctrl"),
        ),
        groups = listOf(ProxyGroupEntity(id = 1L, name = "Main", type = "MANUAL", orderIndex = 0)),
        profiles = listOf(
            ProxyProfileEntity(
                id = 10L,
                groupId = 1L,
                name = "SG-1",
                protocol = "VLESS",
                server = "example.com",
                serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"example.com","serverPort":443}""",
            ),
        ),
        rules = listOf(
            RoutingRuleEntity(
                id = 100L,
                name = "Direct CN",
                enabled = true,
                orderIndex = 0,
                domainSuffixes = "cn",
                outbound = "direct",
                profileId = "default",
            ),
        ),
        routingProfiles = listOf(RoutingProfileEntity("default", "Default", "proxy", 0, 0L)),
        policyGroups = listOf(PolicyGroupDto(tag = "Auto", type = "urltest", includeAllNodes = true)),
        customRuleSets = listOf(
            CustomRuleSetEntity(
                tag = "my-custom",
                name = "My Custom",
                sourceType = "REMOTE_URL",
                format = "binary",
                url = "https://example.com/custom.srs",
            ),
        ),
    )

    @Test
    fun v2PartialPushPreservesUnselectedModulesUnknownV3DesktopRulesAndWindowsPerApp() {
        val windowsPerApp = buildJsonObject {
            put("perAppEnabled", true)
            put("perAppBypassMode", false)
        }
        val desktopProcessRule = SyncRoutingRuleDto(
            id = 77L,
            name = "Windows Steam",
            processNames = "steam.exe",
            outbound = "direct",
        )
        val futureMod = ModuleEnvelopeDto(
            version = 3,
            scope = "shared",
            updatedAtMs = 999L,
            deviceName = "FutureBox",
            platform = "windows",
            hash = "deadbeef",
            itemCount = 1,
            data = JsonObject(mapOf("quantum" to JsonPrimitive(true))),
        )
        val prevRemote = SyncPayloadDto(
            schemaVersion = SYNC_SCHEMA_VERSION,
            engineVersion = SYNC_ENGINE_VERSION,
            updatedAtMs = 1000L,
            deviceName = "WinPC",
            platform = "windows",
            groups = listOf(SyncGroupDto(id = 5L, name = "RemoteSub")),
            profiles = listOf(SyncProfileDto(id = 55L, groupId = 5L, name = "RemoteNode")),
            rules = listOf(desktopProcessRule),
            platformSnapshots = mapOf("windows" to windowsPerApp),
            modules = mapOf(
                "future_v3_mod" to futureMod,
                SyncModuleIds.SUBSCRIPTIONS to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_SHARED,
                    updatedAtMs = 1000L,
                    deviceName = "WinPC",
                    platform = "windows",
                    itemCount = 1,
                    data = CloudSyncCompactJson.encodeToJsonElement(
                        SubscriptionsModuleData.serializer(),
                        SubscriptionsModuleData(
                            groups = listOf(SyncGroupDto(id = 5L, name = "RemoteSub")),
                            profiles = listOf(SyncProfileDto(id = 55L, groupId = 5L, name = "RemoteNode")),
                        ),
                    ),
                ),
                SyncModuleIds.PER_APP to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_PLATFORM,
                    updatedAtMs = 1000L,
                    deviceName = "WinPC",
                    platform = "windows",
                    data = CloudSyncCompactJson.encodeToJsonElement(
                        PerAppModuleData.serializer(),
                        PerAppModuleData(byPlatform = mapOf("windows" to windowsPerApp)),
                    ),
                ),
            ),
        )

        val local = sampleLocalState()
        // Push ONLY routing + per_app + appearance (leaving subscriptions untouched!)
        val (pushed, pushedIds) = CloudSyncEngine.composePushPayload(
            local = local,
            prevRemote = prevRemote,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.PER_APP, SyncModuleIds.APPEARANCE),
            deviceName = "Pixel-Test",
            nowMs = 2000L,
        )

        assertEquals(listOf(SyncModuleIds.ROUTING, SyncModuleIds.PER_APP, SyncModuleIds.APPEARANCE), pushedIds)
        assertEquals(SYNC_ENGINE_VERSION, pushed.engineVersion)
        // Unselected subscriptions kept remote data
        assertEquals("RemoteNode", pushed.profiles.single().name)
        // Unknown future v3 module preserved verbatim
        assertEquals(futureMod, pushed.modules["future_v3_mod"])
        // Desktop-only process rule preserved alongside Android rule
        assertTrue(pushed.rules.any { it.processNames == "steam.exe" })
        assertTrue(pushed.rules.any { it.domainSuffixes == "cn" })
        // Both windows and android slices preserved in per_app module and top-level v1 projection
        assertTrue("windows" in pushed.platformSnapshots)
        assertTrue("android" in pushed.platformSnapshots)

        // Encode encrypted + inspect verifies moduleMetas.per_app.platforms contains both OSes without leaking secrets
        val encoded = CloudSyncCrypto.encodeEnvelope(pushed, "my-sync-pass")
        val rawText = encoded.toString(Charsets.UTF_8)
        for (secret in listOf("secret-webdav-pass", "tskey-auth-secret", "secret-ctrl", "remoteMcp")) {
            assertFalse("envelope leaked $secret", rawText.contains(secret))
        }

        val metaWithoutPass = CloudSyncEngine.inspectWithLocal(encoded, "", local)
        val perAppNoPass = metaWithoutPass.modules.first { it.id == SyncModuleIds.PER_APP }
        assertTrue(perAppNoPass.present)
        assertTrue(perAppNoPass.compatible)

        val metaWithPass = CloudSyncEngine.inspectWithLocal(encoded, "my-sync-pass", local)
        assertFalse(metaWithPass.modules.first { it.id == SyncModuleIds.APPEARANCE }.changed)
        assertFalse(metaWithPass.modules.first { it.id == SyncModuleIds.PER_APP }.changed)
        assertTrue(metaWithPass.modules.first { it.id == SyncModuleIds.SUBSCRIPTIONS }.changed)
    }

    @Test
    fun selectivePullOnlyMutatesChosenModulesAndSkipsForeignPerApp() {
        val local = sampleLocalState()
        val (fullRemote, _) = CloudSyncEngine.composePushPayload(
            local = local.copy(
                settings = local.settings.copy(themeMode = ThemeMode.LIGHT, seedColorIndex = 7),
            ),
            prevRemote = null,
            selectedModules = SyncModuleIds.ALL,
            deviceName = "OtherAndroid",
            nowMs = 3000L,
        )

        // Pull ONLY appearance + custom_rulesets -> subscriptions/rules/policyGroups stay null (untouched!)
        val partialOutcome = CloudSyncEngine.applyPullPayload(
            localSettings = local.settings,
            remote = fullRemote,
            selectedModules = listOf(SyncModuleIds.APPEARANCE, SyncModuleIds.CUSTOM_RULESETS),
            nowMs = 4000L,
        )
        assertEquals(listOf(SyncModuleIds.CUSTOM_RULESETS, SyncModuleIds.APPEARANCE), partialOutcome.appliedModules)
        assertEquals(ThemeMode.LIGHT, partialOutcome.settings.themeMode)
        assertEquals(7, partialOutcome.settings.seedColorIndex)
        assertNull(partialOutcome.groupsAndProfiles)
        assertNull(partialOutcome.rules)
        assertNull(partialOutcome.policyGroups)
        assertNotNull(partialOutcome.customRuleSets)
        assertEquals("my-custom", partialOutcome.customRuleSets!!.single().tag)

        // Windows-only per_app backup must be skipped safely on Android without wiping local packages
        val winOnlyRemote = SyncPayloadDto(
            schemaVersion = SYNC_SCHEMA_VERSION,
            engineVersion = SYNC_ENGINE_VERSION,
            deviceName = "WinPC",
            platform = "windows",
            modules = mapOf(
                SyncModuleIds.PER_APP to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_PLATFORM,
                    platform = "windows",
                    data = CloudSyncCompactJson.encodeToJsonElement(
                        PerAppModuleData.serializer(),
                        PerAppModuleData(byPlatform = mapOf("windows" to buildJsonObject { put("perAppEnabled", false) })),
                    ),
                ),
            ),
        )
        val foreignPull = CloudSyncEngine.applyPullPayload(
            localSettings = local.settings,
            remote = winOnlyRemote,
            selectedModules = listOf(SyncModuleIds.PER_APP),
            nowMs = 5000L,
        )
        assertTrue(foreignPull.appliedModules.isEmpty())
        assertEquals(local.settings.perAppPackages, foreignPull.settings.perAppPackages)
        assertTrue(foreignPull.settings.perAppEnabled)
    }

    @Test
    fun selectiveRoutingAndPolicyPullWithoutSubscriptionsKeepsOnlyGlobalItems() {
        val local = sampleLocalState()
        val withFullSub = local.copy(
            rules = local.rules + RoutingRuleEntity(
                id = 200L,
                name = "Sub Imported Rule",
                enabled = true,
                orderIndex = 1,
                originGroupId = 99L,
                domainSuffixes = "sub.example",
                outbound = "direct",
                profileId = "default",
            ),
            policyGroups = local.policyGroups + PolicyGroupDto(
                tag = "Sub Group",
                type = "selector",
                originGroupId = 99L,
            ),
        )
        val (remote, _) = CloudSyncEngine.composePushPayload(
            local = withFullSub,
            prevRemote = null,
            selectedModules = SyncModuleIds.ALL,
            deviceName = "OtherDevice",
            nowMs = 6000L,
        )

        // Pulling routing + policy_groups WITHOUT subscriptions must preserve local full-sub items by only replacing global (originGroupId == 0) items.
        val selective = CloudSyncEngine.applyPullPayload(
            localSettings = local.settings,
            remote = remote,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            nowMs = 6100L,
        )
        assertTrue(selective.globalRulesOnly)
        assertTrue(selective.globalPolicyGroupsOnly)
        assertEquals(listOf(0L), selective.rules!!.map { it.originGroupId })
        assertEquals(listOf(0L), selective.policyGroups!!.map { it.originGroupId })

        // Pulling WITH subscriptions restores full-subscription rules and policy groups as well.
        val full = CloudSyncEngine.applyPullPayload(
            localSettings = local.settings,
            remote = remote,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            nowMs = 6200L,
        )
        assertFalse(full.globalRulesOnly)
        assertFalse(full.globalPolicyGroupsOnly)
        assertEquals(2, full.rules!!.size)
        assertEquals(2, full.policyGroups!!.size)
    }

    @Test
    fun proxyNetworkHashMatchesGoDesktopCanonicalJsonWhenLocalDnsSuffixesEmpty() {
        val local = sampleLocalState()
        val s = local.settings
        // Exact JSON shape emitted by Go core-daemon/internal/cloudsync/engine.go proxyNetworkData
        // (omits localDnsDomainSuffixes, overrideJson when empty, and legacyV1 when false).
        val goRawJson = """
            {"outboundMode":"${s.outboundMode.name}","allowLan":${s.allowLan},"strictRoute":${s.strictRoute},"ipv6Mode":"${s.ipv6Mode.name}","tunMtu":${s.tunMtu},"tunStack":"${s.tunStack}","sniffEnabled":${s.sniffEnabled},"resolveDestination":${s.resolveDestination},"bypassLan":${s.bypassLan},"bypassLanInCore":${s.bypassLanInCore},"remoteDns":"${s.remoteDns}","remoteDnsStrategy":"${s.remoteDnsStrategy.name}","directDns":"${s.directDns}","directDnsStrategy":"${s.directDnsStrategy.name}","serverDomainStrategy":"${s.serverDomainStrategy.name}","enableDnsRouting":${s.enableDnsRouting},"enableFakeDns":${s.enableFakeDns},"urlTestUrl":"${s.urlTestUrl}","urlTestConcurrency":${s.urlTestConcurrency}}
        """.trimIndent()
        val goCanonicalSparse = """
            {"bypassLan":true,"bypassLanInCore":true,"directDns":"${s.directDns}","directDnsStrategy":"${s.directDnsStrategy.name}","enableDnsRouting":true,"enableFakeDns":true,"ipv6Mode":"${s.ipv6Mode.name}","remoteDns":"${s.remoteDns}","remoteDnsStrategy":"${s.remoteDnsStrategy.name}","serverDomainStrategy":"${s.serverDomainStrategy.name}","sniffEnabled":true,"strictRoute":true,"tunMtu":${s.tunMtu},"tunStack":"${s.tunStack}","urlTestConcurrency":${s.urlTestConcurrency},"urlTestUrl":"${s.urlTestUrl}"}
        """.trimIndent()
        val goHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(goCanonicalSparse.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }

        val desktopPayload = SyncPayloadDto(
            schemaVersion = SYNC_SCHEMA_VERSION,
            engineVersion = SYNC_ENGINE_VERSION,
            updatedAtMs = 7000L,
            deviceName = "WinPC",
            platform = "windows",
            modules = mapOf(
                SyncModuleIds.PROXY_NETWORK to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_SHARED,
                    updatedAtMs = 7000L,
                    deviceName = "WinPC",
                    platform = "windows",
                    hash = goHash,
                    itemCount = 1,
                    data = CloudSyncCompactJson.parseToJsonElement(goRawJson),
                ),
            ),
        )
        val raw = CloudSyncCrypto.encodeEnvelope(desktopPayload, "sync-pass")
        // Both metadata-only (no passphrase) and decrypted inspect must report changed == false!
        val metaNoPass = CloudSyncEngine.inspectWithLocal(raw, "", local)
        val modNoPass = metaNoPass.modules.first { it.id == SyncModuleIds.PROXY_NETWORK }
        assertTrue(modNoPass.present)
        assertFalse("encrypted meta hash diverged from Go proxyNetworkData", modNoPass.changed)

        val metaDecrypted = CloudSyncEngine.inspectWithLocal(raw, "sync-pass", local)
        val modDecrypted = metaDecrypted.modules.first { it.id == SyncModuleIds.PROXY_NETWORK }
        assertFalse("decrypted hash diverged from Go proxyNetworkData", modDecrypted.changed)
    }

    @Test
    fun validateCandidateSettingsRejectsMalformedOverrideJsonAndPortConflicts() {
        val base = AppSettings(
            policyGroupsEnabled = true,
            mixedPort = 2080,
            remoteMcp = RemoteMcpSettings(local = true, localPort = 19890),
        )
        assertNull(CloudSyncEngine.validateCandidateSettings(base))
        assertNotNull(CloudSyncEngine.validateCandidateSettings(base.copy(overrideJson = "{broken-json")))
        assertNotNull(CloudSyncEngine.validateCandidateSettings(base.copy(overrideJson = "[1,2,3]")))
        assertNotNull(
            CloudSyncEngine.validateCandidateSettings(
                base.copy(overrideJson = """{"enabled":true,"jsonMergePatch":"not-an-object"}"""),
            ),
        )
        // Port conflict between synced override clash_api and local Remote MCP loopback port must be rejected pre-commit.
        val conflictingOverride = """{"enabled":true,"jsonMergePatch":"{\"experimental\":{\"clash_api\":{\"external_controller\":\"127.0.0.1:19890\"}}}"}"""
        assertNotNull(CloudSyncEngine.validateCandidateSettings(base.copy(overrideJson = conflictingOverride)))
    }

    @Test
    fun firstPartialV2PushNeverSynthesizesOrWipesUnuploadedModulesOnFullPull() {
        val deviceA = sampleLocalState().copy(
            settings = AppSettings(themeMode = ThemeMode.LIGHT, seedColorIndex = 5),
        )
        // Device A pushes ONLY appearance to an empty WebDAV (prevRemote = null).
        val (partialBackup, pushedIds) = CloudSyncEngine.composePushPayload(
            local = deviceA,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.APPEARANCE),
            deviceName = "Phone-A",
            nowMs = 8000L,
        )
        assertEquals(listOf(SyncModuleIds.APPEARANCE), pushedIds)
        assertEquals(setOf(SyncModuleIds.APPEARANCE), partialBackup.modules.keys)

        // Device B (with full local data) restores with default ALL modules selected.
        val deviceB = sampleLocalState()
        val outcome = CloudSyncEngine.applyPullPayload(
            localSettings = deviceB.settings,
            remote = partialBackup,
            selectedModules = SyncModuleIds.ALL,
            nowMs = 8100L,
        )
        // Only appearance must be applied; subscriptions, rules, policyGroups, customRuleSets stay null (untouched)!
        assertEquals(listOf(SyncModuleIds.APPEARANCE), outcome.appliedModules)
        assertEquals(ThemeMode.LIGHT, outcome.settings.themeMode)
        assertEquals(5, outcome.settings.seedColorIndex)
        assertNull(outcome.groupsAndProfiles)
        assertNull(outcome.rules)
        assertNull(outcome.policyGroups)
        assertNull(outcome.customRuleSets)
        assertNull(outcome.routingProfiles)

        // Inspect on Device B must report only appearance as present.
        val encoded = CloudSyncCrypto.encodeEnvelope(partialBackup, "")
        // P0-01 fail-closed check: partial-only v2 backup MUST encode schemaVersion = 0 so legacy v0.2.x clients refuse it!
        val rawEnv = CloudSyncCrypto.parseRawEnvelope(encoded)
        assertEquals(0, rawEnv.schemaVersion)
        assertEquals(SYNC_ENGINE_VERSION, rawEnv.engineVersion)
        val encodedEnc = CloudSyncCrypto.encodeEnvelope(partialBackup, "sync-pass")
        assertEquals(0, CloudSyncCrypto.parseRawEnvelope(encodedEnc).schemaVersion)
        assertEquals(SYNC_ENGINE_VERSION, CloudSyncCrypto.decodeEnvelope(encodedEnc, "sync-pass").engineVersion)

        val meta = CloudSyncEngine.inspectWithLocal(encoded, "", deviceB)
        assertTrue(meta.modules.first { it.id == SyncModuleIds.APPEARANCE }.present)
        assertFalse(meta.modules.first { it.id == SyncModuleIds.SUBSCRIPTIONS }.present)
        assertFalse(meta.modules.first { it.id == SyncModuleIds.ROUTING }.present)

        // Once subscriptions + routing are pushed, schemaVersion automatically upgrades to 1 for v0.2.x compatibility.
        val (completed, _) = CloudSyncEngine.composePushPayload(
            local = deviceB,
            prevRemote = partialBackup,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING),
            deviceName = "Phone-B",
            nowMs = 8200L,
        )
        assertEquals(SYNC_SCHEMA_VERSION, CloudSyncCrypto.parseRawEnvelope(CloudSyncCrypto.encodeEnvelope(completed, "")).schemaVersion)
    }

    @Test
    fun unsupportedModuleVersionsArePreservedOnPushAndNeverTriggerFullRoutingOverwrite() {
        val local = sampleLocalState()
        val futureSubs = ModuleEnvelopeDto(
            version = 2,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 9500L,
            deviceName = "FutureBox",
            platform = "windows",
            itemCount = 3,
            data = buildJsonObject { put("v2Field", true) },
        )
        val futureNet = ModuleEnvelopeDto(
            version = 2,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 9500L,
            deviceName = "FutureBox",
            platform = "windows",
            itemCount = 1,
            data = buildJsonObject { put("quantumDns", true) },
        )
        val (base, _) = CloudSyncEngine.composePushPayload(
            local = local.copy(
                rules = local.rules + RoutingRuleEntity(
                    id = 201L,
                    name = "SubRule",
                    originGroupId = 55L,
                    domainSuffixes = "sub.test",
                    outbound = "direct",
                ),
            ),
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            deviceName = "Other",
            nowMs = 9400L,
        )
        val mixedRemote = base.copy(
            modules = base.modules + mapOf(
                SyncModuleIds.SUBSCRIPTIONS to futureSubs,
                SyncModuleIds.PROXY_NETWORK to futureNet,
            ),
        )

        // P1-01: subscriptions v2 is skipped -> includeSubscriptions MUST be false -> globalRulesOnly & globalPolicyGroupsOnly MUST be true!
        val pulled = CloudSyncEngine.applyPullPayload(
            localSettings = local.settings,
            remote = mixedRemote,
            selectedModules = SyncModuleIds.ALL,
            nowMs = 9600L,
        )
        assertNull(pulled.groupsAndProfiles)
        assertTrue(pulled.globalRulesOnly)
        assertTrue(pulled.globalPolicyGroupsOnly)
        assertEquals(listOf(0L), pulled.rules!!.map { it.originGroupId })

        // P1-02: pushing ALL modules must preserve future v2 modules intact and omit them from pushedIds;
        // encrypted metadata inspect must report them as incompatible (compatible = false).
        val (rePushed, pushedIds) = CloudSyncEngine.composePushPayload(
            local = local,
            prevRemote = mixedRemote,
            selectedModules = SyncModuleIds.ALL,
            deviceName = "Phone",
            nowMs = 9700L,
        )
        assertEquals(futureSubs, rePushed.modules[SyncModuleIds.SUBSCRIPTIONS])
        assertEquals(futureNet, rePushed.modules[SyncModuleIds.PROXY_NETWORK])
        assertFalse(SyncModuleIds.SUBSCRIPTIONS in pushedIds)
        assertFalse(SyncModuleIds.PROXY_NETWORK in pushedIds)
        val enc = CloudSyncCrypto.encodeEnvelope(rePushed, "pw")
        val metaNoPass = CloudSyncEngine.inspectWithLocal(enc, "", local)
        assertFalse(metaNoPass.modules.first { it.id == SyncModuleIds.SUBSCRIPTIONS }.compatible)
        assertFalse(metaNoPass.modules.first { it.id == SyncModuleIds.PROXY_NETWORK }.compatible)

        // P2-01: explicit engineVersion=2 with empty modules must NEVER synthesize v1 modules.
        val emptyV2 = SyncPayloadDto(
            schemaVersion = 0,
            engineVersion = SYNC_ENGINE_VERSION,
            modules = emptyMap(),
        )
        val emptyOutcome = CloudSyncEngine.applyPullPayload(local.settings, emptyV2, SyncModuleIds.ALL)
        assertTrue(emptyOutcome.appliedModules.isEmpty())
        assertNull(emptyOutcome.groupsAndProfiles)
        assertNull(emptyOutcome.rules)
    }

    @Test
    fun goNullSlicesAndLowercaseDashboardStyleDecodeCleanlyOnAndroid() {
        val goLegacyWithNullSlices = """
            {
              "schemaVersion": 1,
              "engineVersion": 2,
              "updatedAtMs": 9000,
              "deviceName": "WinPC",
              "platform": "windows",
              "groups": null,
              "profiles": null,
              "rules": null,
              "routingProfiles": null,
              "policyGroups": [{"tag":"Auto","type":"urltest","memberRefs":null,"sourceGroupIds":null}],
              "customRuleSets": null,
              "modules": {
                "appearance": {
                  "version": 1,
                  "scope": "shared",
                  "updatedAtMs": 9000,
                  "deviceName": "WinPC",
                  "platform": "windows",
                  "data": {"themeMode":"DARK","dashboardStyle":"classic"}
                },
                "routing": {
                  "version": 1,
                  "scope": "shared",
                  "updatedAtMs": 9000,
                  "deviceName": "WinPC",
                  "platform": "windows",
                  "data": {"rules":null,"routingProfiles":null}
                }
              }
            }
        """.trimIndent()
        val decoded = CloudSyncCompactJson.decodeFromString(SyncPayloadDto.serializer(), goLegacyWithNullSlices)
        assertTrue(decoded.groups.isEmpty())
        assertTrue(decoded.rules.isEmpty())
        val outcome = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = decoded,
            selectedModules = listOf(SyncModuleIds.APPEARANCE, SyncModuleIds.ROUTING),
            nowMs = 9100L,
        )
        assertEquals(com.hacrubin.hacbox.data.model.DashboardStyle.CLASSIC, outcome.settings.dashboardStyle)
        assertTrue(outcome.rules!!.isEmpty())

        // P2-03: lowercase Desktop "classic" must hash identically to Android DashboardStyle.CLASSIC (zero false drift).
        val desktopAppearance = localStateWithStyle(com.hacrubin.hacbox.data.model.DashboardStyle.CLASSIC)
        val raw = CloudSyncCrypto.encodeEnvelope(
            decoded.copy(
                modules = mapOf(
                    SyncModuleIds.APPEARANCE to ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = 9000L,
                        deviceName = "WinPC",
                        platform = "windows",
                        data = CloudSyncCompactJson.encodeToJsonElement(
                            AppearanceModuleData.serializer(),
                            AppearanceModuleData(
                                themeMode = desktopAppearance.settings.themeMode.name,
                                pureBlackDark = desktopAppearance.settings.pureBlackDark,
                                seedColorIndex = desktopAppearance.settings.seedColorIndex,
                                language = desktopAppearance.settings.language.name,
                                proxySortMode = desktopAppearance.settings.proxySortMode.name,
                                dashboardStyle = "classic",
                                proxyGridColumns = desktopAppearance.settings.proxyGridColumns,
                            ),
                        ),
                    ),
                ),
            ),
            "",
        )
        val meta = CloudSyncEngine.inspectWithLocal(raw, "", desktopAppearance)
        assertFalse("lowercase classic diverged from Android CLASSIC hash", meta.modules.first { it.id == SyncModuleIds.APPEARANCE }.changed)
    }

    private fun localStateWithStyle(style: com.hacrubin.hacbox.data.model.DashboardStyle): AndroidSyncState =
        sampleLocalState().let { it.copy(settings = it.settings.copy(dashboardStyle = style)) }

    @Test
    fun preservedNodeFingerprintGuardRemapsMovedNodesAndPreventsCollidingIdHijack() {
        val oldProfiles = listOf(
            ProxyProfileEntity(id = 10L, groupId = 1L, name = "JP-Same", protocol = "VLESS", server = "jp.example.test", serverPort = 443),
            ProxyProfileEntity(id = 42L, groupId = 1L, name = "SG-Moved", protocol = "TROJAN", server = "sg.example.test", serverPort = 443),
            ProxyProfileEntity(id = 55L, groupId = 1L, name = "HK-Deleted", protocol = "SHADOWSOCKS", server = "hk.example.test", serverPort = 8388),
        )
        val newProfiles = listOf(
            // ID 10 still refers to the same node.
            ProxyProfileEntity(id = 10L, groupId = 1L, name = "JP-Same", protocol = "VLESS", server = "jp.example.test", serverPort = 443),
            // ID 42 is now hijacked by a DIFFERENT US node, while original SG-Moved now lives at ID 88!
            ProxyProfileEntity(id = 42L, groupId = 1L, name = "US-Different", protocol = "VLESS", server = "us.example.test", serverPort = 443),
            ProxyProfileEntity(id = 88L, groupId = 1L, name = "SG-Moved", protocol = "TROJAN", server = "sg.example.test", serverPort = 443),
            // ID 55 is hijacked by a DIFFERENT EU node, and HK-Deleted no longer exists at all!
            ProxyProfileEntity(id = 55L, groupId = 1L, name = "EU-Different", protocol = "HYSTERIA2", server = "eu.example.test", serverPort = 443),
        )
        val rec = CloudSyncEngine.reconcilePreservedNodeRefs(oldProfiles, newProfiles)

        // Same node at ID 10 stays untouched.
        assertEquals("node:10", rec.reconcileRuleOutbound("node:10"))
        // Moved node at colliding ID 42 remaps cleanly to ID 88 instead of hijacking to US-Different!
        assertEquals("node:88", rec.reconcileRuleOutbound("node:42"))
        // Deleted node at colliding ID 55 falls back safely to "proxy" instead of routing via EU-Different!
        assertEquals("proxy", rec.reconcileRuleOutbound("node:55"))
        // Non-node outbounds stay untouched.
        assertEquals("direct", rec.reconcileRuleOutbound("direct"))
        assertEquals("pg:Auto", rec.reconcileRuleOutbound("pg:Auto"))

        val pg = PolicyGroupDto(
            tag = "Manual",
            type = "selector",
            memberRefs = listOf("node:10", "node:42", "node:55", "direct"),
            selected = "node:55",
        )
        val reconciledPg = rec.reconcilePolicyGroup(pg)
        assertEquals(listOf("node:10", "node:88", "direct"), reconciledPg.memberRefs)
        assertEquals("", reconciledPg.selected)

        val movedSelectedPg = pg.copy(selected = "node:42")
        assertEquals("node:88", rec.reconcilePolicyGroup(movedSelectedPg).selected)

        // P1-01: reconcileSelectedSettings must migrate selectedProfileId & lastProfileByGroup
        // from colliding ID 42 -> 88 instead of staying hijacked on US-Different (42)!
        val oldGroups = listOf(ProxyGroupEntity(id = 1L, name = "Main", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"))
        val newGroups = listOf(ProxyGroupEntity(id = 1L, name = "Main", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"))
        val groupRec = CloudSyncEngine.reconcilePreservedGroupRefs(oldGroups, newGroups)
        val curSettings = AppSettings(
            selectedGroupId = 1L,
            selectedProfileId = 42L,
            lastProfileByGroup = mapOf(1L to 42L),
        )
        val updatedSettings = CloudSyncEngine.reconcileSelectedSettings(
            cur = curSettings,
            nodeRec = rec,
            groupRec = groupRec,
            insertedGroupIds = listOf(1L),
            insertedProfileByGroup = mapOf(1L to listOf(10L, 42L, 88L, 55L)),
        )
        assertEquals(88L, updatedSettings.selectedProfileId)
        assertEquals(1L, updatedSettings.selectedGroupId)
        assertEquals(88L, updatedSettings.lastProfileByGroup[1L])

        // Deleted colliding node 55 must NOT remain selected on EU-Different (55)!
        val deletedCur = curSettings.copy(selectedProfileId = 55L, lastProfileByGroup = mapOf(1L to 55L))
        val deletedUpdated = CloudSyncEngine.reconcileSelectedSettings(
            cur = deletedCur,
            nodeRec = rec,
            groupRec = groupRec,
            insertedGroupIds = listOf(1L),
            insertedProfileByGroup = mapOf(1L to listOf(10L, 42L, 88L, 55L)),
        )
        assertEquals(10L, deletedUpdated.selectedProfileId)
        assertNull(deletedUpdated.lastProfileByGroup[1L])
    }

    @Test
    fun nodeFingerprintRejectsCrossAccountAndCrossProtocolHijack() {
        val oldProfiles = listOf(
            ProxyProfileEntity(
                id = 10L, groupId = 1L, name = "A-Line", protocol = "VLESS",
                server = "shared.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"shared.example.test","serverPort":443,"uuid":"11111111-1111-1111-1111-111111111111"}""",
            ),
            ProxyProfileEntity(
                id = 20L, groupId = 1L, name = "B-Line", protocol = "VLESS",
                server = "shared.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"shared.example.test","serverPort":443,"uuid":"22222222-2222-2222-2222-222222222222"}""",
            ),
            ProxyProfileEntity(
                id = 30L, groupId = 1L, name = "SwapName", protocol = "VLESS",
                server = "swap.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"swap.example.test","serverPort":443,"uuid":"33333333-3333-3333-3333-333333333333"}""",
            ),
        )
        val newProfiles = listOf(
            // A-Line deleted; only B-Line remains on shared.example.test:443 -> A must NOT map to B!
            ProxyProfileEntity(
                id = 20L, groupId = 1L, name = "B-Line", protocol = "VLESS",
                server = "shared.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"shared.example.test","serverPort":443,"uuid":"22222222-2222-2222-2222-222222222222"}""",
            ),
            // Same display name, different protocol -> must NOT map across protocols!
            ProxyProfileEntity(
                id = 30L, groupId = 1L, name = "SwapName", protocol = "HYSTERIA2",
                server = "other.example.test", serverPort = 443,
                configJson = """{"protocol":"HYSTERIA2","server":"other.example.test","serverPort":443,"password":"pw"}""",
            ),
        )
        val rec = CloudSyncEngine.reconcilePreservedNodeRefs(oldProfiles, newProfiles)
        assertEquals("proxy", rec.reconcileRuleOutbound("node:10"))
        assertEquals("node:20", rec.reconcileRuleOutbound("node:20"))
        assertEquals("proxy", rec.reconcileRuleOutbound("node:30"))
        assertNull(rec.reconcileProfileId(10L))
        assertEquals(20L, rec.reconcileProfileId(20L))
        assertNull(rec.reconcileProfileId(30L))
    }

    @Test
    fun routingOnlyPullReconcilesRemoteNodeRefsAgainstLocalProfiles() {
        val deviceA = AndroidSyncState(
            settings = AppSettings(),
            groups = listOf(ProxyGroupEntity(id = 1L, name = "Sub", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/x")),
            profiles = listOf(
                ProxyProfileEntity(
                    id = 42L, groupId = 1L, name = "SG", protocol = "TROJAN",
                    server = "sg.example.test", serverPort = 443,
                    configJson = """{"protocol":"TROJAN","server":"sg.example.test","serverPort":443,"password":"sg-pw"}""",
                ),
            ),
            rules = listOf(
                RoutingRuleEntity(id = 1L, name = "SG Rule", enabled = true, orderIndex = 0, domainSuffixes = "sg.test", outbound = "node:42", profileId = "default"),
            ),
            policyGroups = listOf(
                PolicyGroupDto(tag = "Manual", type = "selector", memberRefs = listOf("node:42", "direct"), selected = "node:42"),
            ),
            routingProfiles = emptyList(),
            customRuleSets = emptyList(),
        )
        val deviceBProfiles = listOf(
            ProxyProfileEntity(
                id = 42L, groupId = 1L, name = "US", protocol = "VLESS",
                server = "us.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"us.example.test","serverPort":443,"uuid":"us-uuid"}""",
            ),
            ProxyProfileEntity(
                id = 88L, groupId = 1L, name = "SG", protocol = "TROJAN",
                server = "sg.example.test", serverPort = 443,
                configJson = """{"protocol":"TROJAN","server":"sg.example.test","serverPort":443,"password":"sg-pw"}""",
            ),
        )
        // Backup has both subscriptions + routing + policy_groups; Device B pulls ONLY routing + policy_groups.
        val (fullBackup, _) = CloudSyncEngine.composePushPayload(
            local = deviceA,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            deviceName = "DevA",
        )
        val outcome = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = fullBackup,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            localProfiles = deviceBProfiles,
        )
        assertEquals("node:88", outcome.rules?.single()?.outbound)
        assertEquals(listOf("node:88", "direct"), outcome.policyGroups?.single()?.memberRefs)
        assertEquals("node:88", outcome.policyGroups?.single()?.selected)

        // When backup has ONLY routing (no subscriptions snapshot to verify node identity), fail closed!
        val (routingOnlyBackup, _) = CloudSyncEngine.composePushPayload(
            local = deviceA,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.ROUTING),
            deviceName = "DevA",
        )
        val failClosed = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = routingOnlyBackup,
            selectedModules = listOf(SyncModuleIds.ROUTING),
            localProfiles = deviceBProfiles,
        )
        assertEquals("proxy", failClosed.rules?.single()?.outbound)
    }

    @Test
    fun groupReconciliationDropsCollidingSubscriptionGroupAndRemapsSourceGroupIds() {
        val oldGroups = listOf(
            ProxyGroupEntity(id = 7L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"),
            ProxyGroupEntity(id = 9L, name = "SubKeep", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/keep"),
        )
        val newGroups = listOf(
            // Group 7 is now a completely different subscription B!
            ProxyGroupEntity(id = 7L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b"),
            // SubKeep moved from 9 -> 19.
            ProxyGroupEntity(id = 19L, name = "SubKeep", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/keep"),
        )
        val groupRec = CloudSyncEngine.reconcilePreservedGroupRefs(oldGroups, newGroups)
        assertNull(groupRec.remapOriginGroupId(7L))
        assertEquals(19L, groupRec.remapOriginGroupId(9L))
        assertEquals(listOf(19L) to false, groupRec.reconcileSourceGroupIds(listOf(7L, 9L)))
    }

    @Test
    fun mixedFutureVersionBackupEmitsSchemaZeroAndNormalizesHashesAndRuleSetTags() {
        val local = sampleLocalState()
        val (routingBackup, _) = CloudSyncEngine.composePushPayload(
            local = local,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.ROUTING),
            deviceName = "DevA",
        )
        val futureSubs = ModuleEnvelopeDto(
            version = 2,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 9999L,
            deviceName = "Future",
            platform = "android",
            data = buildJsonObject { put("future", true) },
        )
        val mixedRemote = routingBackup.copy(
            modules = routingBackup.modules + (SyncModuleIds.SUBSCRIPTIONS to futureSubs),
        )
        val (repushed, _) = CloudSyncEngine.composePushPayload(
            local = local,
            prevRemote = mixedRemote,
            selectedModules = SyncModuleIds.ALL,
            deviceName = "DevA",
        )
        // P1-05: Because subscriptions is v2 (unprojectable), schemaVersion MUST be 0 so legacy v0.2.x rejects it!
        assertEquals(0, repushed.schemaVersion)
        val encoded = CloudSyncCrypto.encodeEnvelope(repushed, "pw")
        val meta = CloudSyncCrypto.parseRemoteMeta(encoded)
        assertEquals(0, meta.schemaVersion)
        assertEquals(SYNC_ENGINE_VERSION, meta.engineVersion)

        // P2-02: Different local DB auto-increment IDs on identical rules / policy_groups must produce identical hashes!
        val stateA = local.copy(
            rules = listOf(RoutingRuleEntity(id = 3L, name = "R", enabled = true, orderIndex = 0, domainSuffixes = "cn", outbound = "direct", profileId = "default")),
            policyGroups = listOf(PolicyGroupDto(id = 5L, tag = "Auto", type = "urltest", memberRefs = listOf("direct"))),
        )
        val stateB = local.copy(
            rules = listOf(RoutingRuleEntity(id = 107L, name = "R", enabled = true, orderIndex = 0, domainSuffixes = "cn", outbound = "direct", profileId = "default")),
            policyGroups = listOf(PolicyGroupDto(id = 999L, tag = "Auto", type = "urltest", memberRefs = listOf("direct"))),
        )
        val (pushedA, _) = CloudSyncEngine.composePushPayload(stateA, null, listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS), "A")
        val rawA = CloudSyncCrypto.encodeEnvelope(pushedA, "")
        val inspectOnB = CloudSyncEngine.inspectWithLocal(rawA, "", stateB)
        assertFalse(inspectOnB.modules.first { it.id == SyncModuleIds.ROUTING }.changed)
        assertFalse(inspectOnB.modules.first { it.id == SyncModuleIds.POLICY_GROUPS }.changed)

        // P2-04: Custom rule-set tag normalization & bundled-tag rejection
        assertNull(CloudSyncMapper.fromSyncRuleSetEntry(SyncRuleSetEntryDto(tag = "geosite-cn", url = "https://example.com/cn.srs")))
        assertNull(CloudSyncMapper.fromSyncRuleSetEntry(SyncRuleSetEntryDto(tag = "../escape", url = "https://example.com/bad.srs")))
        val normalized = CloudSyncMapper.fromSyncRuleSetEntry(SyncRuleSetEntryDto(tag = "My_Custom-List", url = "https://example.com/list.srs"))
        assertNotNull(normalized)
        assertEquals("my_custom-list", normalized!!.tag)
    }

    @Test
    fun round4SplitPushKeepsCloudReferencesConsistentAndOrphanIdsFailClosed() {
        val subGroup = ProxyGroupEntity(id = 1L, name = "Sub", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
        val initialSG = ProxyProfileEntity(
            id = 42L, groupId = 1L, name = "SG", protocol = "TROJAN",
            server = "sg.example.test", serverPort = 443,
            configJson = """{"protocol":"TROJAN","server":"sg.example.test","serverPort":443,"password":"sg-pw"}""",
        )
        val initialState = AndroidSyncState(
            settings = AppSettings(
                overrideJson = """{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42","direct"]}],"customFutureField":"keep"}""",
            ),
            groups = listOf(subGroup),
            profiles = listOf(initialSG),
            rules = listOf(
                RoutingRuleEntity(id = 1L, name = "SG-Route", enabled = true, orderIndex = 0, domainSuffixes = "sg.test", outbound = "node:42", profileId = "default"),
            ),
            policyGroups = listOf(
                PolicyGroupDto(tag = "Manual", type = "selector", memberRefs = listOf("node:42", "direct"), selected = "node:42"),
            ),
            routingProfiles = emptyList(),
            customRuleSets = emptyList(),
        )
        // 1. Full push: 42 = SG, routing & policy_groups & overrideJson point to node:42
        val (fullBackup, _) = CloudSyncEngine.composePushPayload(
            local = initialState,
            prevRemote = null,
            selectedModules = listOf(
                SyncModuleIds.SUBSCRIPTIONS,
                SyncModuleIds.ROUTING,
                SyncModuleIds.POLICY_GROUPS,
                SyncModuleIds.PROXY_NETWORK,
            ),
            deviceName = "DevA",
        )
        // 2. Local refresh re-assigns 42 = US, 88 = SG; user pushes ONLY subscriptions!
        val refreshedState = initialState.copy(
            profiles = listOf(
                ProxyProfileEntity(
                    id = 42L, groupId = 1L, name = "US", protocol = "VLESS",
                    server = "us.example.test", serverPort = 443,
                    configJson = """{"protocol":"VLESS","server":"us.example.test","serverPort":443,"uuid":"us-uuid"}""",
                ),
                initialSG.copy(id = 88L),
            ),
        )
        val (splitBackup, _) = CloudSyncEngine.composePushPayload(
            local = refreshedState,
            prevRemote = fullBackup,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS),
            deviceName = "DevA",
        )
        // 3. Another device performs a full pull: preserved routing/policy/override MUST point to 88, NOT colliding 42 (US)!
        val pulled = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = splitBackup,
            selectedModules = SyncModuleIds.ALL,
        )
        assertEquals("node:88", pulled.rules?.single()?.outbound)
        assertEquals(listOf("node:88", "direct"), pulled.policyGroups?.single()?.memberRefs)
        assertEquals("node:88", pulled.policyGroups?.single()?.selected)
        assertTrue(pulled.settings.overrideJson.contains("node:88"))
        assertFalse(pulled.settings.overrideJson.contains("node:42"))
        assertTrue(pulled.settings.overrideJson.contains("customFutureField"))

        // P1-01 orphan ID check: node:99 absent from source profiles must NEVER pass even if target has id=99!
        val rec = CloudSyncEngine.reconcilePreservedNodeRefs(
            previousProfiles = listOf(initialSG),
            newProfiles = listOf(
                initialSG.copy(id = 88L),
                ProxyProfileEntity(id = 99L, groupId = 1L, name = "Local99", protocol = "VLESS", server = "l99.test", serverPort = 443),
            ),
        )
        assertEquals("proxy", rec.reconcileRuleOutbound("node:99"))
        assertNull(rec.reconcileProfileId(99L))
    }

    @Test
    fun round4DynamicGroupLostLastSourceFailsClosedAndCrossSubSameNameRejected() {
        // P1-02: Dynamic group losing its last explicit sourceGroupId MUST disable includeAllNodes (never widen to all nodes!).
        val oldGroups = listOf(ProxyGroupEntity(id = 7L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"))
        val newGroups = listOf(ProxyGroupEntity(id = 7L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b"))
        val groupRec = CloudSyncEngine.reconcilePreservedGroupRefs(oldGroups, newGroups)
        val emptyNodeRec = CloudSyncEngine.reconcilePreservedNodeRefs(emptyList(), emptyList(), groupRec, oldGroups, newGroups)
        val dynRestricted = PolicyGroupDto(
            tag = "AutoA",
            type = "urltest",
            includeAllNodes = true,
            sourceGroupIds = listOf(7L),
        )
        val reconciled = emptyNodeRec.reconcilePolicyGroup(dynRestricted, groupRec)
        assertFalse("losing last allowed group must disable includeAllNodes", reconciled.includeAllNodes)
        assertTrue(reconciled.sourceGroupIds.isEmpty())

        // Sentinel -1 (active group) must be preserved without disabling includeAllNodes.
        val dynActive = PolicyGroupDto(tag = "AutoActive", type = "urltest", includeAllNodes = true, sourceGroupIds = listOf(-1L))
        val recActive = emptyNodeRec.reconcilePolicyGroup(dynActive, groupRec)
        assertTrue(recActive.includeAllNodes)
        assertEquals(listOf(-1L), recActive.sourceGroupIds)

        // P1-02 reverse direction: pulling ONLY policy_groups remaps remote group 7 (SubA) -> local group 9 (SubA) even when local 7 is SubB!
        val remoteDev = AndroidSyncState(
            settings = AppSettings(),
            groups = listOf(ProxyGroupEntity(id = 7L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")),
            profiles = emptyList(),
            rules = emptyList(),
            policyGroups = listOf(PolicyGroupDto(tag = "AutoA", type = "urltest", includeAllNodes = true, sourceGroupIds = listOf(7L))),
            routingProfiles = emptyList(),
            customRuleSets = emptyList(),
        )
        val (remotePayload, _) = CloudSyncEngine.composePushPayload(
            local = remoteDev,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.POLICY_GROUPS),
            deviceName = "DevA",
        )
        val localGroups = listOf(
            ProxyGroupEntity(id = 7L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b"),
            ProxyGroupEntity(id = 9L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"),
        )
        val pullOnlyPG = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = remotePayload,
            selectedModules = listOf(SyncModuleIds.POLICY_GROUPS),
            localProfiles = emptyList(),
            localGroups = localGroups,
        )
        assertTrue(pullOnlyPG.policyGroups?.single()?.includeAllNodes == true)
        assertEquals(listOf(9L), pullOnlyPG.policyGroups?.single()?.sourceGroupIds)

        // P1-04: Same display name "香港01", different server, different UUID, different subscriptions -> REJECTED!
        val subAOld = ProxyGroupEntity(id = 1L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
        val subBNew = ProxyGroupEntity(id = 2L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b")
        val nodeOld = ProxyProfileEntity(
            id = 10L, groupId = 1L, name = "香港01", protocol = "VLESS",
            server = "a.example.test", serverPort = 443,
            configJson = """{"protocol":"VLESS","server":"a.example.test","serverPort":443,"uuid":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"}""",
        )
        val nodeNew = ProxyProfileEntity(
            id = 20L, groupId = 2L, name = "香港01", protocol = "VLESS",
            server = "b.example.test", serverPort = 443,
            configJson = """{"protocol":"VLESS","server":"b.example.test","serverPort":443,"uuid":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"}""",
        )
        val crossSubGroupRec = CloudSyncEngine.reconcilePreservedGroupRefs(listOf(subAOld), listOf(subBNew))
        val crossSubNodeRec = CloudSyncEngine.reconcilePreservedNodeRefs(
            previousProfiles = listOf(nodeOld),
            newProfiles = listOf(nodeNew),
            groupRec = crossSubGroupRec,
            previousGroups = listOf(subAOld),
            newGroups = listOf(subBNew),
        )
        assertNull("same generic name across different sub/server/UUID must be rejected", crossSubNodeRec.reconcileProfileId(10L))
        assertEquals("proxy", crossSubNodeRec.reconcileRuleOutbound("node:10"))

        // P1-03: proxy_network-only pull reconciles overrideJson node refs & drops stale deleted nodes!
        val proxyNetDev = AndroidSyncState(
            settings = AppSettings(
                overrideJson = """{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42","node:55","direct"]}]}""",
            ),
            groups = listOf(ProxyGroupEntity(id = 1L, name = "Sub", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")),
            profiles = listOf(
                ProxyProfileEntity(id = 42L, groupId = 1L, name = "SG", protocol = "TROJAN", server = "sg.test", serverPort = 443, configJson = """{"protocol":"TROJAN","server":"sg.test","serverPort":443,"password":"p1"}"""),
                ProxyProfileEntity(id = 55L, groupId = 1L, name = "HK", protocol = "TROJAN", server = "hk.test", serverPort = 443, configJson = """{"protocol":"TROJAN","server":"hk.test","serverPort":443,"password":"p2"}"""),
            ),
            rules = emptyList(),
            policyGroups = emptyList(),
            routingProfiles = emptyList(),
            customRuleSets = emptyList(),
        )
        val (netBackup, _) = CloudSyncEngine.composePushPayload(
            local = proxyNetDev,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.PROXY_NETWORK),
            deviceName = "DevA",
        )
        val localTargetProfiles = listOf(
            ProxyProfileEntity(id = 88L, groupId = 1L, name = "SG", protocol = "TROJAN", server = "sg.test", serverPort = 443, configJson = """{"protocol":"TROJAN","server":"sg.test","serverPort":443,"password":"p1"}"""),
            ProxyProfileEntity(id = 55L, groupId = 1L, name = "EU-Colliding", protocol = "VLESS", server = "eu.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"eu.test","serverPort":443,"uuid":"eu-uuid"}"""),
        )
        val pulledNet = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = netBackup,
            selectedModules = listOf(SyncModuleIds.PROXY_NETWORK),
            localProfiles = localTargetProfiles,
            localGroups = proxyNetDev.groups,
        )
        assertTrue(pulledNet.settings.overrideJson.contains("node:88"))
        assertFalse("colliding deleted node:55 must be dropped from overrideJson", pulledNet.settings.overrideJson.contains("node:55"))
        assertTrue(pulledNet.settings.overrideJson.contains("direct"))
    }

    @Test
    fun round4IncompleteSubscriptionsRejectedAndCanonicalHashMatchesCrossPlatformVector() {
        // P1-08: Structurally incomplete subscriptions ({}, itemCount=20) must throw INVALID_DATA before DB wipe!
        val malformed = SyncPayloadDto(
            schemaVersion = 0,
            engineVersion = SYNC_ENGINE_VERSION,
            modules = mapOf(
                SyncModuleIds.SUBSCRIPTIONS to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_SHARED,
                    updatedAtMs = 1000L,
                    deviceName = "Broken",
                    platform = "android",
                    itemCount = 20,
                    data = buildJsonObject {},
                ),
            ),
        )
        var threw = false
        try {
            CloudSyncEngine.applyPullPayload(AppSettings(), malformed, listOf(SyncModuleIds.SUBSCRIPTIONS))
        } catch (e: CloudSyncException) {
            threw = e.code == CloudSyncErrorCode.INVALID_DATA
        }
        assertTrue("expected INVALID_DATA for empty subscriptions.data={}", threw)
        val encMalformed = CloudSyncCrypto.encodeEnvelope(malformed, "")
        val inspectMalformed = CloudSyncEngine.inspectWithLocal(encMalformed, "", sampleLocalState())
        assertFalse(inspectMalformed.modules.first { it.id == SyncModuleIds.SUBSCRIPTIONS }.compatible)

        // P2-01: Shared cross-platform canonical hash vector (hardcoded digests verified identical in Go TestRound4!).
        val vectorState = AndroidSyncState(
            settings = AppSettings(
                activeRoutingProfileId = "default",
                ruleSetSource = com.hacrubin.hacbox.data.model.RuleSetSource.JSDELIVR_FIRST,
                stripGroupEmojis = true,
            ),
            groups = emptyList(),
            profiles = emptyList(),
            rules = emptyList(),
            routingProfiles = emptyList(),
            policyGroups = listOf(
                PolicyGroupDto(
                    id = 42L,
                    tag = "Auto",
                    type = "selector",
                    memberRefs = listOf("direct"),
                    intervalSec = 600,
                    toleranceMs = 50,
                    idleTimeoutSec = 1800,
                ),
            ),
            customRuleSets = emptyList(),
        )
        val (vecPayload, _) = CloudSyncEngine.composePushPayload(
            local = vectorState,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS),
            deviceName = "Vec",
        )
        assertEquals("b55fbecb971cc917", vecPayload.modules[SyncModuleIds.ROUTING]?.hash)
        assertEquals("d720a1d185185a2e", vecPayload.modules[SyncModuleIds.POLICY_GROUPS]?.hash)
    }

    @Test
    fun round5DesktopProcessRulesSplitProvenanceCrossSubBlockFallbackAndStrictValidation() {
        // P1-01: Desktop uploaded 42=SG, 88=US with a Desktop-only process rule targeting node:42.
        // Android has swapped IDs (42=US, 88=SG) and an Android rule targeting node:88.
        val sub = ProxyGroupEntity(id = 1L, name = "Sub", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
        val deskState = AndroidSyncState(
            settings = AppSettings(),
            groups = listOf(sub),
            profiles = listOf(
                ProxyProfileEntity(id = 42L, groupId = 1L, name = "SG", protocol = "TROJAN", server = "sg.test", serverPort = 443, configJson = """{"protocol":"TROJAN","server":"sg.test","serverPort":443,"password":"sg-pw"}"""),
                ProxyProfileEntity(id = 88L, groupId = 1L, name = "US", protocol = "VLESS", server = "us.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"us.test","serverPort":443,"uuid":"us-uuid"}"""),
            ),
            rules = emptyList(),
            routingProfiles = emptyList(),
            policyGroups = emptyList(),
            customRuleSets = emptyList(),
        )
        val (deskBase, _) = CloudSyncEngine.composePushPayload(deskState, null, listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING), "WinPC")
        val deskRoutingWithProc = RoutingModuleData(
            routingProfiles = listOf(SyncRoutingProfileDto("default", "Default", "proxy", 0)),
            rules = listOf(
                SyncRoutingRuleDto(id = 1L, name = "DeskProc", enabled = true, processNames = "example.exe", outbound = "node:42"),
            ),
            activeRoutingProfileId = "default",
            ruleSetSource = "JSDELIVR_FIRST",
        )
        val remoteWithDeskProc = deskBase.copy(
            modules = deskBase.modules + (
                SyncModuleIds.ROUTING to deskBase.modules[SyncModuleIds.ROUTING]!!.copy(
                    data = CloudSyncCompactJson.encodeToJsonElement(RoutingModuleData.serializer(), deskRoutingWithProc),
                )
                ),
        )

        val androidSwapped = AndroidSyncState(
            settings = AppSettings(),
            groups = listOf(sub),
            profiles = listOf(
                ProxyProfileEntity(id = 42L, groupId = 1L, name = "US", protocol = "VLESS", server = "us.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"us.test","serverPort":443,"uuid":"us-uuid"}"""),
                ProxyProfileEntity(id = 88L, groupId = 1L, name = "SG", protocol = "TROJAN", server = "sg.test", serverPort = 443, configJson = """{"protocol":"TROJAN","server":"sg.test","serverPort":443,"password":"sg-pw"}"""),
            ),
            rules = listOf(
                RoutingRuleEntity(id = 2L, name = "AndroidSG", enabled = true, orderIndex = 0, domainSuffixes = "sg.example", outbound = "node:88", profileId = "default"),
            ),
            routingProfiles = emptyList(),
            policyGroups = emptyList(),
            customRuleSets = emptyList(),
        )
        // Case A: Android pushes BOTH subscriptions + routing -> Desktop process rule MUST remap 42 -> 88, Android rule stays 88!
        val (pushedBoth, _) = CloudSyncEngine.composePushPayload(
            local = androidSwapped,
            prevRemote = remoteWithDeskProc,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING),
            deviceName = "Phone",
        )
        val bothRules = CloudSyncCompactJson.decodeFromJsonElement(
            RoutingModuleData.serializer(),
            pushedBoth.modules[SyncModuleIds.ROUTING]!!.data,
        ).rules
        assertEquals("node:88", bothRules.first { it.name == "DeskProc" }.outbound)
        assertEquals("node:88", bothRules.first { it.name == "AndroidSG" }.outbound)

        // Case B: Android pushes ONLY routing -> Desktop process rule stays 42 (NOT double-mapped!), Android rule remaps 88 -> 42!
        val (pushedRoutingOnly, _) = CloudSyncEngine.composePushPayload(
            local = androidSwapped,
            prevRemote = remoteWithDeskProc,
            selectedModules = listOf(SyncModuleIds.ROUTING),
            deviceName = "Phone",
        )
        val routingOnlyRules = CloudSyncCompactJson.decodeFromJsonElement(
            RoutingModuleData.serializer(),
            pushedRoutingOnly.modules[SyncModuleIds.ROUTING]!!.data,
        ).rules
        assertEquals("node:42", routingOnlyRules.first { it.name == "DeskProc" }.outbound)
        assertEquals("node:42", routingOnlyRules.first { it.name == "AndroidSG" }.outbound)

        // P1-02: Dynamic policy group losing its last explicit subscription must fail closed with explicit ["block"]!
        val gOld = listOf(ProxyGroupEntity(id = 7L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a"))
        val gNew = listOf(ProxyGroupEntity(id = 8L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b"))
        val gRec = CloudSyncEngine.reconcilePreservedGroupRefs(gOld, gNew)
        val nRec = CloudSyncEngine.reconcilePreservedNodeRefs(emptyList(), emptyList(), gRec, gOld, gNew)
        val closedPg = nRec.reconcilePolicyGroup(
            PolicyGroupDto(tag = "AutoA", type = "urltest", includeAllNodes = true, sourceGroupIds = listOf(7L)),
            gRec,
        )
        assertFalse(closedPg.includeAllNodes)
        assertTrue(closedPg.sourceGroupIds.isEmpty())
        assertEquals(listOf("block"), closedPg.memberRefs)

        // P1-03 Scenario A (same endpoint, different sub URL & UUID) & Scenario B (different sub URL, same sourceProvider="default")
        val subA = ProxyGroupEntity(id = 1L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
        val subB = ProxyGroupEntity(id = 2L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b")
        val crossGr = CloudSyncEngine.reconcilePreservedGroupRefs(listOf(subA), listOf(subB))
        val scenAOld = ProxyProfileEntity(id = 10L, groupId = 1L, name = "香港01", protocol = "VLESS", server = "same.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"same.example.test","serverPort":443,"uuid":"uuid-a"}""")
        val scenANew = ProxyProfileEntity(id = 20L, groupId = 2L, name = "香港01", protocol = "VLESS", server = "same.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"same.example.test","serverPort":443,"uuid":"uuid-b"}""")
        val scenARec = CloudSyncEngine.reconcilePreservedNodeRefs(listOf(scenAOld), listOf(scenANew), crossGr, listOf(subA), listOf(subB))
        assertNull("same server but different sub URL & UUID must be rejected", scenARec.reconcileProfileId(10L))

        val scenBOld = ProxyProfileEntity(id = 11L, groupId = 1L, name = "香港01", protocol = "VLESS", server = "a.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"a.example.test","serverPort":443,"uuid":"uuid-a","sourceProvider":"default"}""")
        val scenBNew = ProxyProfileEntity(id = 21L, groupId = 2L, name = "香港01", protocol = "VLESS", server = "b.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"b.example.test","serverPort":443,"uuid":"uuid-b","sourceProvider":"default"}""")
        val scenBRec = CloudSyncEngine.reconcilePreservedNodeRefs(listOf(scenBOld), listOf(scenBNew), crossGr, listOf(subA), listOf(subB))
        assertNull("same sourceProvider label across different sub URLs must be rejected", scenBRec.reconcileProfileId(11L))

        // P1-05 & P1-06: Truncated subscriptions with dummy Default group + itemCount=20 rejected AND stays schemaVersion=0 through encodeEnvelope!
        val truncatedSubs = ModuleEnvelopeDto(
            version = 1,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 5000L,
            deviceName = "Broken",
            platform = "android",
            itemCount = 20,
            data = CloudSyncCompactJson.encodeToJsonElement(
                SubscriptionsModuleData.serializer(),
                SubscriptionsModuleData(groups = listOf(SyncGroupDto(id = 1L, name = "Default", type = "MANUAL")), profiles = emptyList()),
            ),
        )
        val brokenPayload = deskBase.copy(
            modules = deskBase.modules + (SyncModuleIds.SUBSCRIPTIONS to truncatedSubs),
        )
        var rejectedTruncated = false
        try {
            CloudSyncEngine.applyPullPayload(AppSettings(), brokenPayload, listOf(SyncModuleIds.SUBSCRIPTIONS))
        } catch (e: CloudSyncException) {
            rejectedTruncated = e.code == CloudSyncErrorCode.INVALID_DATA
        }
        assertTrue("truncated subscriptions with Default group and itemCount=20 must fail", rejectedTruncated)
        val (repushedAppearance, _) = CloudSyncEngine.composePushPayload(
            local = androidSwapped,
            prevRemote = brokenPayload,
            selectedModules = listOf(SyncModuleIds.APPEARANCE),
            deviceName = "Phone",
        )
        assertEquals(0, repushedAppearance.schemaVersion)
        val encodedBroken = CloudSyncCrypto.encodeEnvelope(repushedAppearance, "")
        assertEquals("encodeEnvelope must never re-promote schemaVersion=0 back to 1", 0, CloudSyncCrypto.parseRawEnvelope(encodedBroken).schemaVersion)

        // P2-01: Subscription-owned rule (originGroupId=7) produces identical canonical hash regardless of profileId="" vs "default"
        val subRuleState = androidSwapped.copy(
            rules = listOf(
                RoutingRuleEntity(id = 99L, name = "R", enabled = true, orderIndex = 0, domainSuffixes = "a.test", outbound = "direct", originGroupId = 7L, profileId = "default"),
            ),
        )
        val (subRulePush, _) = CloudSyncEngine.composePushPayload(subRuleState, null, listOf(SyncModuleIds.ROUTING), "Phone")
        val subRuleHash = subRulePush.modules[SyncModuleIds.ROUTING]!!.hash
        val goLikeSubRuleData = RoutingModuleData(
            routingProfiles = listOf(SyncRoutingProfileDto("default", "Default", "proxy", 0)),
            rules = listOf(
                SyncRoutingRuleDto(id = 1L, name = "R", enabled = true, orderIndex = 0, domainSuffixes = "a.test", outbound = "direct", originGroupId = 7L, profileId = ""),
            ),
            activeRoutingProfileId = "default",
            ruleSetSource = "JSDELIVR_FIRST",
        )
        val goSubRulePayload = subRulePush.copy(
            modules = mapOf(
                SyncModuleIds.ROUTING to subRulePush.modules[SyncModuleIds.ROUTING]!!.copy(
                    data = CloudSyncCompactJson.encodeToJsonElement(RoutingModuleData.serializer(), goLikeSubRuleData),
                ),
            ),
        )
        val inspected = CloudSyncEngine.inspectWithLocal(CloudSyncCrypto.encodeEnvelope(goSubRulePayload, ""), "", subRuleState)
        assertFalse("subscription-owned rule hash diverged on profileId empty vs default", inspected.modules.first { it.id == SyncModuleIds.ROUTING }.changed)
        assertTrue(subRuleHash.isNotEmpty())
    }

    @Test
    fun round6RuleSetUpgradeLegacyBatchRollbackCrashRecoveryAndPendingSettingsT01ToT04AndT14() = runBlocking {
        val tempRoot = Files.createTempDirectory("hacbox-sync-r6-").toFile()
        try {
            val rsDir = File(tempRoot, "rulesets").apply { mkdirs() }
            val jsonA = """{"version":2,"rules":[{"domain_suffix":["source-a.test"]}]}"""
            val jsonB = """{"version":2,"rules":[{"domain_suffix":["source-b.test"]}]}"""
            val jsonA2 = """{"version":2,"rules":[{"domain_suffix":["source-a2.test"]}]}"""
            val jsonB2 = """{"version":2,"rules":[{"domain_suffix":["source-b2.test"]}]}"""

            // T01: Legacy upgrading user has valid `critical-rs.json` WITHOUT `.src` stamp, unchanged URL.
            val legacyEntry = CustomRuleSetEntity(
                tag = "critical-rs",
                name = "Critical RS",
                sourceType = "REMOTE_URL",
                format = "source",
                url = "https://rules.example.test/a.json",
            )
            File(rsDir, "critical-rs.json").writeText(jsonA, Charsets.UTF_8)
            assertEquals(
                RuleSetManager.LocalSourceStatus.LEGACY_UNKNOWN,
                RuleSetManager.inspectLocalSourceInDir(rsDir, legacyEntry),
            )
            val planT01 = CloudSyncPendingCommitStore.classifyCustomRuleSetPull(
                prev = legacyEntry,
                entry = legacyEntry,
                fileReady = true,
                sourceStatus = RuleSetManager.LocalSourceStatus.LEGACY_UNKNOWN,
            )
            assertFalse("T01: unchanged legacy file must NOT force redownload or risk deletion", planT01.mustRedownload)
            assertFalse("T01: unchanged legacy file must NOT be marked stale on failure", planT01.explicitlyStaleOnFailure)
            assertTrue("T01: unchanged legacy file must schedule .src backfill", planT01.backfillLegacyStamp)

            val backfillHandle = RuleSetManager.beginBatchPublishInDir(
                dir = rsDir,
                stagedByTag = emptyMap(),
                removeTags = emptyList(),
                staleFailedTags = emptyList(),
                backfillStamps = listOf(legacyEntry),
                expectedFinalEntries = listOf(legacyEntry),
            )
            RuleSetManager.commitBatchPublishInDir(backfillHandle)
            assertEquals(
                RuleSetManager.LocalSourceStatus.MATCHED,
                RuleSetManager.inspectLocalSourceInDir(rsDir, legacyEntry),
            )
            val resolvedT01 = RuleSetManager.resolveRuleSetPathsInDir(rsDir, listOf("critical-rs"), listOf(legacyEntry))
            assertTrue("T01: legacy rule-set remains startable for VPN", resolvedT01.containsKey("critical-rs"))
            val criticalBlockRule = RoutingRuleEntity(
                id = 1L,
                name = "Block Critical",
                enabled = true,
                ruleSets = "critical-rs",
                outbound = "block",
            )
            SingBoxConfigBuilder.validateRuleSetDependencies(
                enabledRules = listOf(criticalBlockRule),
                availableRuleSets = resolvedT01.keys,
                finalOutbound = "proxy",
            )
            // Companion check: if DB source URL changes and download fails, validateRuleSetDependencies rejects!
            val changedUrlEntry = legacyEntry.copy(url = "https://rules.example.test/broken-404.json")
            val planChanged = CloudSyncPendingCommitStore.classifyCustomRuleSetPull(
                prev = legacyEntry,
                entry = changedUrlEntry,
                fileReady = true,
                sourceStatus = RuleSetManager.inspectLocalSourceInDir(rsDir, changedUrlEntry),
            )
            assertTrue(planChanged.mustRedownload && planChanged.explicitlyStaleOnFailure)
            assertEquals(
                "T01/P1-02: VPN resolver must refuse file whose .src mismatches DB",
                emptyMap<String, String>(),
                RuleSetManager.resolveRuleSetPathsInDir(rsDir, listOf("critical-rs"), listOf(changedUrlEntry)),
            )
            var depFailed = false
            try {
                SingBoxConfigBuilder.validateRuleSetDependencies(
                    enabledRules = listOf(criticalBlockRule),
                    availableRuleSets = RuleSetManager.ALL_BUNDLED_TAGS.toSet(),
                    finalOutbound = "proxy",
                )
            } catch (_: IllegalStateException) {
                depFailed = true
            }
            assertTrue("T01: required rule-set missing after changed-URL download failure must reject sync", depFailed)

            // T02: Two rule-sets rs-a & rs-b; rs-a publishes OK, rs-b fails mid-batch -> BOTH files & .src roll back!
            val entryA1 = CustomRuleSetEntity(tag = "rs-a", name = "A", sourceType = "REMOTE_URL", format = "source", url = "https://rules.example.test/a1.json")
            val entryB1 = CustomRuleSetEntity(tag = "rs-b", name = "B", sourceType = "REMOTE_URL", format = "source", url = "https://rules.example.test/b1.json")
            val entryA2 = entryA1.copy(url = "https://rules.example.test/a2.json")
            val entryB2 = entryB1.copy(url = "https://rules.example.test/b2.json")
            File(rsDir, "rs-a.json").writeText(jsonA, Charsets.UTF_8)
            RuleSetManager.writeSourceStampInDir(rsDir, "rs-a", "REMOTE_URL", "source", entryA1.url)
            File(rsDir, "rs-b.json").writeText(jsonB, Charsets.UTF_8)
            RuleSetManager.writeSourceStampInDir(rsDir, "rs-b", "REMOTE_URL", "source", entryB1.url)

            val tmpA2 = File(rsDir, "rs-a.t02.json.tmp").apply { writeText(jsonA2, Charsets.UTF_8) }
            val tmpB2 = File(rsDir, "rs-b.t02.json.tmp").apply { writeText(jsonB2, Charsets.UTF_8) }
            var batchFailed = false
            try {
                RuleSetManager.beginBatchPublishInDir(
                    dir = rsDir,
                    stagedByTag = linkedMapOf(
                        "rs-a" to RuleSetManager.StagedRuleSet(entryA2, tmpA2, "source"),
                        "rs-b" to RuleSetManager.StagedRuleSet(entryB2, tmpB2, "source"),
                    ),
                    removeTags = emptyList(),
                    staleFailedTags = emptyList(),
                    backfillStamps = emptyList(),
                    expectedFinalEntries = listOf(entryA2, entryB2),
                    beforeTagPublish = { tag -> if (tag == "rs-b") throw java.io.IOException("simulated disk full on rs-b") },
                )
            } catch (_: java.io.IOException) {
                batchFailed = true
            }
            assertTrue("T02: second tag publish fault must abort batch", batchFailed)
            assertEquals("T02: rs-a content must roll back to A1", jsonA, File(rsDir, "rs-a.json").readText())
            assertEquals("T02: rs-b content must stay B1", jsonB, File(rsDir, "rs-b.json").readText())
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryA1))
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryB1))
            assertFalse("T02: journal must be cleaned on rollback", File(rsDir, ".publish-journal.json").exists())

            // T03: Both files published, Room write fails -> rollbackBatchPublishInDir restores ALL files & .src!
            val tmpA3 = File(rsDir, "rs-a.t03.json.tmp").apply { writeText(jsonA2, Charsets.UTF_8) }
            val tmpB3 = File(rsDir, "rs-b.t03.json.tmp").apply { writeText(jsonB2, Charsets.UTF_8) }
            val handleT03 = RuleSetManager.beginBatchPublishInDir(
                dir = rsDir,
                stagedByTag = linkedMapOf(
                    "rs-a" to RuleSetManager.StagedRuleSet(entryA2, tmpA3, "source"),
                    "rs-b" to RuleSetManager.StagedRuleSet(entryB2, tmpB3, "source"),
                ),
                removeTags = emptyList(),
                staleFailedTags = emptyList(),
                backfillStamps = emptyList(),
                expectedFinalEntries = listOf(entryA2, entryB2),
            )
            assertEquals(jsonA2, File(rsDir, "rs-a.json").readText())
            assertEquals(jsonB2, File(rsDir, "rs-b.json").readText())
            // Simulated Room transaction failure:
            assertTrue(RuleSetManager.rollbackBatchPublishInDir(handleT03).isSuccess)
            assertEquals("T03: rs-a restored after Room failure", jsonA, File(rsDir, "rs-a.json").readText())
            assertEquals("T03: rs-b restored after Room failure", jsonB, File(rsDir, "rs-b.json").readText())
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryA1))
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryB1))

            // T04: Files published & journal on disk, process killed BEFORE Room commits -> cold-start recovery rolls back!
            val tmpA4 = File(rsDir, "rs-a.t04.json.tmp").apply { writeText(jsonA2, Charsets.UTF_8) }
            val tmpB4 = File(rsDir, "rs-b.t04.json.tmp").apply { writeText(jsonB2, Charsets.UTF_8) }
            RuleSetManager.beginBatchPublishInDir(
                dir = rsDir,
                stagedByTag = linkedMapOf(
                    "rs-a" to RuleSetManager.StagedRuleSet(entryA2, tmpA4, "source"),
                    "rs-b" to RuleSetManager.StagedRuleSet(entryB2, tmpB4, "source"),
                ),
                removeTags = emptyList(),
                staleFailedTags = emptyList(),
                backfillStamps = emptyList(),
                expectedFinalEntries = listOf(entryA2, entryB2),
            )
            // Crash happens here (neither commit nor rollback ran); Room still has entryA1, entryB1.
            assertTrue(File(rsDir, ".publish-journal.json").isFile)
            assertTrue(RuleSetManager.recoverPendingJournalInDir(rsDir, listOf(entryA1, entryB1)))
            assertEquals("T04-pre-commit-crash: rs-a rolled back", jsonA, File(rsDir, "rs-a.json").readText())
            assertEquals("T04-pre-commit-crash: rs-b rolled back", jsonB, File(rsDir, "rs-b.json").readText())
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryA1))
            assertFalse(File(rsDir, ".publish-journal.json").exists())

            // T04-forward: Process killed AFTER Room commits -> cold-start recovery commits forward cleanly!
            val tmpA4f = File(rsDir, "rs-a.t04f.json.tmp").apply { writeText(jsonA2, Charsets.UTF_8) }
            RuleSetManager.beginBatchPublishInDir(
                dir = rsDir,
                stagedByTag = linkedMapOf("rs-a" to RuleSetManager.StagedRuleSet(entryA2, tmpA4f, "source")),
                removeTags = emptyList(),
                staleFailedTags = emptyList(),
                backfillStamps = emptyList(),
                expectedFinalEntries = listOf(entryA2, entryB1),
            )
            assertTrue(RuleSetManager.recoverPendingJournalInDir(rsDir, listOf(entryA2, entryB1)))
            assertEquals("T04-post-commit-crash: rs-a kept at A2", jsonA2, File(rsDir, "rs-a.json").readText())
            assertEquals(RuleSetManager.LocalSourceStatus.MATCHED, RuleSetManager.inspectLocalSourceInDir(rsDir, entryA2))
            assertFalse(File(rsDir, ".publish-journal.json").exists())

            // T14: Process killed AFTER Room committed subscriptions (SG 42 -> 88) & BEFORE DataStore updated!
            val intentFile = File(tempRoot, CloudSyncPendingCommitStore.PENDING_SETTINGS_FILE)
            val grpOld = ProxyGroupEntity(id = 1L, name = "Main", type = "MANUAL")
            val sgOld = ProxyProfileEntity(id = 42L, groupId = 1L, name = "SG", protocol = "VLESS", server = "sg.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"sg.example.test","serverPort":443,"uuid":"uuid-sg"}""")
            val usOld = ProxyProfileEntity(id = 10L, groupId = 1L, name = "US", protocol = "VLESS", server = "us.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"us.example.test","serverPort":443,"uuid":"uuid-us"}""")
            val sgNew = sgOld.copy(id = 88L)
            val usNew = usOld.copy(id = 42L) // ID 42 reused by US!
            val remoteStateT14 = AndroidSyncState(
                settings = AppSettings(policyGroupsEnabled = true),
                groups = listOf(grpOld),
                profiles = listOf(usNew, sgNew),
                rules = emptyList(),
                routingProfiles = listOf(RoutingProfileEntity("default", "Default", "proxy", 0)),
                policyGroups = emptyList(),
                customRuleSets = emptyList(),
            )
            val (payloadT14, _) = CloudSyncEngine.composePushPayload(
                local = remoteStateT14,
                prevRemote = null,
                selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.POLICY_GROUPS),
                deviceName = "Desktop",
            )
            val postSnap = HacBoxRepository.SyncDbSnapshot(
                groups = listOf(grpOld),
                profiles = listOf(usNew, sgNew),
                rules = emptyList(),
                routingProfiles = listOf(RoutingProfileEntity("default", "Default", "proxy", 0)),
                policyGroups = emptyList(),
                customRuleSets = emptyList(),
            )
            val committedSig = HacBoxRepository.computeSyncDbSignature(postSnap)
            val intent = PendingSyncSettingsIntent(
                txId = "tx-t14",
                expectedDbSignature = committedSig,
                remotePayloadJson = CloudSyncCompactJson.encodeToString(SyncPayloadDto.serializer(), payloadT14),
                selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.POLICY_GROUPS),
                nowMs = 9999L,
                localProfilesBeforeCommit = listOf(usOld, sgOld).map(CloudSyncMapper::toSyncProfile),
                localGroupsBeforeCommit = listOf(grpOld).map(CloudSyncMapper::toSyncGroup),
                insertedGroupIds = listOf(1L),
                insertedProfileByGroup = mapOf(1L to listOf(42L, 88L)),
                insertedGroups = listOf(grpOld).map(CloudSyncMapper::toSyncGroup),
                insertedProfiles = listOf(usNew, sgNew).map(CloudSyncMapper::toSyncProfile),
                subsApplied = true,
            )
            CloudSyncPendingCommitStore.writeIntent(intentFile, intent)
            var persistedSettings = AppSettings(
                selectedGroupId = 1L,
                selectedProfileId = 42L, // was SG before sync
                lastProfileByGroup = mapOf(1L to 42L),
                overrideJson = """{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42"]}]}""",
                policyGroupsEnabled = false,
            )
            // First verify crash-before-commit mismatch (Room txId != intent.txId) leaves DataStore untouched:
            assertTrue(
                CloudSyncPendingCommitStore.reconcilePendingSettings(
                    intentFile = intentFile,
                    lastCommittedRoomTxId = "different-pre-commit-tx",
                    updateSettings = { fn -> persistedSettings = fn(persistedSettings) },
                ),
            )
            assertEquals("T14-pre-commit: DataStore untouched", 42L, persistedSettings.selectedProfileId)
            assertFalse(persistedSettings.policyGroupsEnabled)
            assertFalse(intentFile.exists())

            // Now verify crash-after-commit replays exact settings atomically:
            CloudSyncPendingCommitStore.writeIntent(intentFile, intent)
            assertTrue(
                CloudSyncPendingCommitStore.reconcilePendingSettings(
                    intentFile = intentFile,
                    lastCommittedRoomTxId = "tx-t14",
                    updateSettings = { fn -> persistedSettings = fn(persistedSettings) },
                ),
            )
            assertEquals("T14-post-commit: selectedProfileId remapped SG 42->88", 88L, persistedSettings.selectedProfileId)
            assertEquals("T14-post-commit: lastProfileByGroup remapped 42->88", 88L, persistedSettings.lastProfileByGroup[1L])
            assertTrue("T14-post-commit: overrideJson remapped 42->88", persistedSettings.overrideJson.contains("node:88") && !persistedSettings.overrideJson.contains("node:42"))
            assertTrue("T14-post-commit: policyGroupsEnabled applied", persistedSettings.policyGroupsEnabled)
            assertEquals("tx-t14", persistedSettings.lastAppliedSyncTxId)
            assertFalse(intentFile.exists())

            // T15 & T16: Crash AFTER DataStore committed & BEFORE intent cleared + 3x repeated recovery
            // MUST be strictly idempotent — NEVER re-applying relative mapping to corrupt 88 -> 42 / []!
            repeat(3) { iter ->
                CloudSyncPendingCommitStore.writeIntent(intentFile, intent)
                assertTrue(
                    CloudSyncPendingCommitStore.reconcilePendingSettings(
                        intentFile = intentFile,
                        lastCommittedRoomTxId = "tx-t14",
                        updateSettings = { fn -> persistedSettings = fn(persistedSettings) },
                    ),
                )
                assertEquals("T15/T16 iter=$iter: selectedProfileId MUST stay 88 (SG), NOT revert to 42 (US)", 88L, persistedSettings.selectedProfileId)
                assertEquals("T15/T16 iter=$iter: lastProfileByGroup MUST stay 88", 88L, persistedSettings.lastProfileByGroup[1L])
                assertTrue("T15/T16 iter=$iter: overrideJson MUST retain node:88", persistedSettings.overrideJson.contains("node:88"))
                assertFalse(intentFile.exists())
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun round6PolicyGroupFailClosedWireGuardIdentityLiveRemapAndStrictModuleValidationT07ToT12() {
        // T07: includeAllNodes = FALSE with explicit sourceGroupIds = [7] loses sub 7 -> fail closed to ["block"]!
        val gA = ProxyGroupEntity(id = 7L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
        val gB = ProxyGroupEntity(id = 8L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b")
        val gRec = CloudSyncEngine.reconcilePreservedGroupRefs(listOf(gA), listOf(gB))
        val nRec = CloudSyncEngine.reconcilePreservedNodeRefs(emptyList(), emptyList(), gRec, listOf(gA), listOf(gB))
        val restrictedFalse = nRec.reconcilePolicyGroup(
            PolicyGroupDto(
                tag = "Restricted",
                type = "urltest",
                includeAllNodes = false,
                sourceGroupIds = listOf(7L),
                memberRefs = emptyList(),
                selected = "",
            ),
            gRec,
        )
        assertFalse(restrictedFalse.includeAllNodes)
        assertTrue(restrictedFalse.sourceGroupIds.isEmpty())
        assertEquals("T07: includeAllNodes=false losing last explicit source must fail closed to [block]", listOf("block"), restrictedFalse.memberRefs)

        // T08: Concurrent subscription refresh moves local SG 42 -> 44 during pre-download;
        // live re-computation against post-refresh (liveGroups, liveProfiles) binds route & override to node:44!
        val subG = ProxyGroupEntity(id = 1L, name = "Sub", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/main")
        val sgBefore = ProxyProfileEntity(id = 42L, groupId = 1L, name = "SG", protocol = "VLESS", server = "sg.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"sg.example.test","serverPort":443,"uuid":"uuid-sg"}""")
        val usNode = ProxyProfileEntity(id = 43L, groupId = 1L, name = "US", protocol = "VLESS", server = "us.example.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"us.example.test","serverPort":443,"uuid":"uuid-us"}""")
        val sgAfterRefresh = sgBefore.copy(id = 44L)
        val remoteRoutingBackup = CloudSyncEngine.composePushPayload(
            local = AndroidSyncState(
                settings = AppSettings(overrideJson = """{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"Auto","memberRefs":["node:42"]}]}"""),
                groups = listOf(subG),
                profiles = listOf(sgBefore, usNode),
                rules = listOf(RoutingRuleEntity(id = 1L, name = "SG Rule", enabled = true, domainSuffixes = "sg.test", outbound = "node:42")),
                routingProfiles = listOf(RoutingProfileEntity("default", "Default", "proxy", 0)),
                policyGroups = emptyList(),
                customRuleSets = emptyList(),
            ),
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING, SyncModuleIds.PROXY_NETWORK),
            deviceName = "Desktop",
        ).first
        // Recompute inside commit phase against LIVE post-refresh profiles (SG=44, US=43):
        val liveOutcomeT08 = CloudSyncEngine.applyPullPayload(
            localSettings = AppSettings(),
            remote = remoteRoutingBackup,
            selectedModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.PROXY_NETWORK),
            localProfiles = listOf(sgAfterRefresh, usNode),
            localGroups = listOf(subG),
        )
        assertEquals("T08: route must map to refreshed live node:44, NOT stale node:42", "node:44", liveOutcomeT08.rules!!.first().outbound)
        assertTrue("T08: override must map to live node:44", liveOutcomeT08.settings.overrideJson.contains("node:44"))

        // T09: WireGuard (same server, port, peerPublicKey, sourceProvider, name; different privateKey / localAddresses)
        // + MASQUE + OpenVPN + SSH + secret-less SOCKS5 across different subscriptions MUST all be rejected!
        val wgA = ProxyProfileEntity(
            id = 10L, groupId = 7L, name = "WG-01", protocol = "WIREGUARD", server = "wg.example.test", serverPort = 51820,
            configJson = """{"protocol":"WIREGUARD","server":"wg.example.test","serverPort":51820,"wgPeerPublicKey":"peer-shared","wgPrivateKey":"priv-account-A","wgLocalAddresses":["10.0.0.2/32"],"sourceProvider":"wgprov"}""",
        )
        val wgB = ProxyProfileEntity(
            id = 20L, groupId = 8L, name = "WG-01", protocol = "WIREGUARD", server = "wg.example.test", serverPort = 51820,
            configJson = """{"protocol":"WIREGUARD","server":"wg.example.test","serverPort":51820,"wgPeerPublicKey":"peer-shared","wgPrivateKey":"priv-account-B","wgLocalAddresses":["10.0.0.3/32"],"sourceProvider":"wgprov"}""",
        )
        val wgRec = CloudSyncEngine.reconcilePreservedNodeRefs(listOf(wgA), listOf(wgB), gRec, listOf(gA), listOf(gB))
        assertNull("T09: WireGuard with different wgPrivateKey/wgLocalAddresses must NOT cross-match", wgRec.reconcileProfileId(10L))

        val masqA = ProxyProfileEntity(id = 11L, groupId = 7L, name = "MQ-01", protocol = "MASQUE", server = "mq.example.test", serverPort = 443, configJson = """{"protocol":"MASQUE","server":"mq.example.test","serverPort":443,"masquePublicKey":"pub","masquePrivateKey":"mq-priv-A"}""")
        val masqB = ProxyProfileEntity(id = 21L, groupId = 8L, name = "MQ-01", protocol = "MASQUE", server = "mq.example.test", serverPort = 443, configJson = """{"protocol":"MASQUE","server":"mq.example.test","serverPort":443,"masquePublicKey":"pub","masquePrivateKey":"mq-priv-B"}""")
        assertNull("T09: MASQUE different privateKey must NOT cross-match", CloudSyncEngine.reconcilePreservedNodeRefs(listOf(masqA), listOf(masqB), gRec, listOf(gA), listOf(gB)).reconcileProfileId(11L))

        val socksA = ProxyProfileEntity(id = 12L, groupId = 7L, name = "Socks-01", protocol = "SOCKS5", server = "sk.example.test", serverPort = 1080, configJson = """{"protocol":"SOCKS5","server":"sk.example.test","serverPort":1080}""")
        val socksB = ProxyProfileEntity(id = 22L, groupId = 8L, name = "Socks-01", protocol = "SOCKS5", server = "sk.example.test", serverPort = 1080, configJson = """{"protocol":"SOCKS5","server":"sk.example.test","serverPort":1080}""")
        assertNull("T09: unauthenticated SOCKS5 across different subscriptions must NOT cross-match", CloudSyncEngine.reconcilePreservedNodeRefs(listOf(socksA), listOf(socksB), gRec, listOf(gA), listOf(gB)).reconcileProfileId(12L))

        // T10: Corrupted remote routing `{itemCount: 5, data: {}}` MUST fail selective subscriptions push (never laundered into empty valid routing!)
        val validBase = remoteRoutingBackup
        val corruptedRoutingEnv = ModuleEnvelopeDto(
            version = 1,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 5000L,
            deviceName = "Broken",
            platform = "android",
            itemCount = 5,
            data = buildJsonObject { },
        )
        val remoteWithCorruptRouting = validBase.copy(
            modules = validBase.modules + (SyncModuleIds.ROUTING to corruptedRoutingEnv),
        )
        var pushRejectedCorrupt = false
        try {
            CloudSyncEngine.composePushPayload(
                local = sampleLocalState(),
                prevRemote = remoteWithCorruptRouting,
                selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS),
                deviceName = "Phone",
            )
        } catch (e: CloudSyncException) {
            pushRejectedCorrupt = e.code == CloudSyncErrorCode.INVALID_DATA
        }
        assertTrue("T10: pushing subscriptions with corrupted remote routing MUST fail instead of laundering into valid empty routing", pushRejectedCorrupt)

        // T11: Non-empty truncated subscriptions (itemCount = 100, profiles = 1) MUST be rejected!
        val nonEmptyTruncSubs = ModuleEnvelopeDto(
            version = 1,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 6000L,
            deviceName = "Trunc",
            platform = "android",
            itemCount = 100,
            data = CloudSyncCompactJson.encodeToJsonElement(
                SubscriptionsModuleData.serializer(),
                SubscriptionsModuleData(
                    groups = listOf(CloudSyncMapper.toSyncGroup(subG)),
                    profiles = listOf(CloudSyncMapper.toSyncProfile(sgBefore)),
                ),
            ),
        )
        assertNotNull("T11: itemCount=100 with 1 profile must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, nonEmptyTruncSubs))
        val truncPayload = validBase.copy(modules = validBase.modules + (SyncModuleIds.SUBSCRIPTIONS to nonEmptyTruncSubs))
        assertFalse("T11: truncated subscriptions must disallow v1 projection", CloudSyncEngine.canProjectV1(truncPayload.modules))
        var pullRejectedT11 = false
        try {
            CloudSyncEngine.applyPullPayload(AppSettings(), truncPayload, listOf(SyncModuleIds.SUBSCRIPTIONS))
        } catch (e: CloudSyncException) {
            pullRejectedT11 = e.code == CloudSyncErrorCode.INVALID_DATA
        }
        assertTrue("T11: pull of non-empty truncated subscriptions must fail", pullRejectedT11)

        // T12: groups=[] with profile referencing positive groupId=7 MUST be rejected!
        val orphanGroupSubs = ModuleEnvelopeDto(
            version = 1,
            scope = SyncModuleIds.SCOPE_SHARED,
            updatedAtMs = 7000L,
            deviceName = "Orphan",
            platform = "android",
            itemCount = 1,
            data = CloudSyncCompactJson.encodeToJsonElement(
                SubscriptionsModuleData.serializer(),
                SubscriptionsModuleData(
                    groups = emptyList(),
                    profiles = listOf(CloudSyncMapper.toSyncProfile(sgBefore.copy(groupId = 7L))),
                ),
            ),
        )
        assertNotNull("T12: groups=[] with positive profile.groupId=7 must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, orphanGroupSubs))
        // Legitimate legacy ungrouped profile (groupId = 0) with groups = [] remains allowed:
        val legacyUngroupedSubs = orphanGroupSubs.copy(
            data = CloudSyncCompactJson.encodeToJsonElement(
                SubscriptionsModuleData.serializer(),
                SubscriptionsModuleData(
                    groups = emptyList(),
                    profiles = listOf(CloudSyncMapper.toSyncProfile(sgBefore.copy(groupId = 0L))),
                ),
            ),
        )
        assertNull("T12: legacy ungrouped profile (groupId=0) stays valid", CloudSyncEngine.validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, legacyUngroupedSubs))
    }

    @Test
    fun round7RealConcurrencyTxIdIsolationLiveSettingsFullConfigSplitManualPgMieruAndValidationT17ToT30() = runBlocking {
        val tempRoot = Files.createTempDirectory("hacbox-sync-r7-").toFile()
        try {
            val rsDir = File(tempRoot, "rulesets").apply { mkdirs() }
            val jsonA = """{"version":2,"rules":[{"domain_suffix":["orig-a.test"]}]}"""
            val jsonB = """{"version":2,"rules":[{"domain_suffix":["next-b.test"]}]}"""
            val entryA = CustomRuleSetEntity(tag = "rs-live", name = "Live", sourceType = "REMOTE_URL", format = "source", url = "https://rules.example.test/a.json")
            val entryB = entryA.copy(url = "https://rules.example.test/b.json")
            File(rsDir, "rs-live.json").writeText(jsonA, Charsets.UTF_8)
            RuleSetManager.writeSourceStampInDir(rsDir, "rs-live", "REMOTE_URL", "source", entryA.url)

            // T17 & T18: Real multi-coroutine concurrency — in-flight sync publish under `fileMutex`
            // vs concurrent read-only MCP route preview (T18) & concurrent VPN startup waiting on `fileMutex` (T17).
            val publishMidFlight = CompletableDeferred<Unit>()
            val readOnlyChecked = CompletableDeferred<Unit>()
            val committedDbRuleSets = AtomicReference<List<CustomRuleSetEntity>>(listOf(entryA))
            val committedTxId = AtomicReference("")

            val syncJob = async(Dispatchers.Default) {
                RuleSetManager.fileMutex.withLock {
                    val tmpB = File(rsDir, "rs-live.t17.json.tmp").apply { writeText(jsonB, Charsets.UTF_8) }
                    val handle = RuleSetManager.beginBatchPublishInDir(
                        dir = rsDir,
                        stagedByTag = mapOf("rs-live" to RuleSetManager.StagedRuleSet(entryB, tmpB, "source")),
                        removeTags = emptyList(),
                        staleFailedTags = emptyList(),
                        backfillStamps = emptyList(),
                        expectedFinalEntries = listOf(entryB),
                        txId = "tx-t17",
                    )
                    publishMidFlight.complete(Unit)
                    readOnlyChecked.await()
                    // Commit Room + journal before releasing fileMutex:
                    committedDbRuleSets.set(listOf(entryB))
                    committedTxId.set("tx-t17")
                    RuleSetManager.commitBatchPublishInDir(handle)
                }
            }
            val vpnJob = async(Dispatchers.Default) {
                publishMidFlight.await()
                // T18: Read-only preview (MCP `route/explain`) runs WITHOUT fileMutex while journal is active:
                val previewPaths = RuleSetManager.resolveRuleSetPathsInDir(rsDir, listOf("rs-live"), listOf(entryA))
                assertTrue("T18: read-only preview must refuse mismatched file B under old DB A", previewPaths.isEmpty())
                assertTrue("T18: read-only preview MUST NOT delete in-flight publish journal", File(rsDir, ".publish-journal.json").isFile)
                assertEquals("T18: read-only preview MUST NOT roll back live file B to A", jsonB, File(rsDir, "rs-live.json").readText())
                readOnlyChecked.complete(Unit)

                // T17: VPN startup acquires fileMutex, waits for sync commit, and observes atomic post-sync B!
                RuleSetManager.fileMutex.withLock {
                    val vpnPaths = RuleSetManager.resolveRuleSetPathsInDir(rsDir, listOf("rs-live"), committedDbRuleSets.get())
                    assertTrue("T17: VPN sees committed rs-live after fileMutex handoff", vpnPaths.containsKey("rs-live"))
                    assertEquals("T17: VPN reads committed content B", jsonB, File(vpnPaths.getValue("rs-live")).readText())
                }
            }
            syncJob.await()
            vpnJob.await()
            assertFalse(File(rsDir, ".publish-journal.json").exists())

            // T19: Two DB states differing ONLY in a rule's domainSuffixes; crash BEFORE Room commits `tx-t19`
            // -> exact txId check proves Room did NOT commit, so journal rolls back and DataStore stays untouched!
            val tmpA19 = File(rsDir, "rs-live.t19.json.tmp").apply { writeText(jsonA, Charsets.UTF_8) }
            RuleSetManager.beginBatchPublishInDir(
                dir = rsDir,
                stagedByTag = mapOf("rs-live" to RuleSetManager.StagedRuleSet(entryA, tmpA19, "source")),
                removeTags = emptyList(),
                staleFailedTags = emptyList(),
                backfillStamps = emptyList(),
                expectedFinalEntries = listOf(entryA),
                txId = "tx-t19",
            )
            // Room STILL has `lastCommittedTxId = "tx-t17"` (NOT "tx-t19")!
            assertTrue(RuleSetManager.recoverPendingJournalInDir(rsDir, listOf(entryB), lastCommittedTxId = "tx-t17"))
            assertEquals("T19: pre-commit crash must roll back rule-set file to B by exact txId", jsonB, File(rsDir, "rs-live.json").readText())

            // T20 & T21: Live settings switched to Group B (or policy_groups-only enabling policyGroupsEnabled=true)
            // exposes a required rule-set missing from availableTags -> validateRuleSetDependencies rejects!
            val rsXRule = RoutingRuleEntity(id = 1L, name = "Need X", enabled = true, ruleSets = "rs-x", outbound = "block", originGroupId = 2L)
            var t20Rejected = false
            try {
                SingBoxConfigBuilder.validateRuleSetDependencies(
                    enabledRules = listOf(rsXRule),
                    availableRuleSets = RuleSetManager.ALL_BUNDLED_TAGS.toSet(),
                    finalOutbound = "proxy",
                )
            } catch (_: IllegalStateException) {
                t20Rejected = true
            }
            assertTrue("T20/T21: live Group B / policyGroupsEnabled activation missing rs-x MUST reject", t20Rejected)

            // T23: FULL_CONFIG split-module pull (subscriptions ONLY, then routing ONLY) + real SingBoxConfigBuilder!
            val fcGroup = ProxyGroupEntity(
                id = 7L, name = "FullSub", type = "SUBSCRIPTION",
                subscriptionUrl = "https://sub.example/full",
                importMode = "FULL_CONFIG", finalOutbound = "direct",
            )
            val fcNode = ProxyProfileEntity(
                id = 10L, groupId = 7L, name = "FC-Node", protocol = "VLESS",
                server = "fc.example.test", serverPort = 443,
                configJson = """{"protocol":"VLESS","server":"fc.example.test","serverPort":443,"uuid":"11111111-1111-1111-1111-111111111111"}""",
            )
            val fcProxyRule = RoutingRuleEntity(id = 1L, name = "Proxy Target", enabled = true, domainSuffixes = "proxy.test", outbound = "proxy", originGroupId = 7L)
            val fcBlockRule = RoutingRuleEntity(id = 2L, name = "Block Ads", enabled = true, domainSuffixes = "ads.test", outbound = "block", originGroupId = 7L)
            val remoteFullState = AndroidSyncState(
                settings = AppSettings(outboundMode = OutboundMode.RULE, policyGroupsEnabled = true),
                groups = listOf(fcGroup),
                profiles = listOf(fcNode),
                rules = listOf(fcProxyRule, fcBlockRule),
                routingProfiles = listOf(RoutingProfileEntity("default", "Default", "proxy", 0)),
                policyGroups = emptyList(),
                customRuleSets = emptyList(),
            )
            val (remoteFullPayload, _) = CloudSyncEngine.composePushPayload(
                local = remoteFullState,
                prevRemote = null,
                selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS, SyncModuleIds.ROUTING),
                deviceName = "Desktop",
            )
            val localGlobalRule = RoutingRuleEntity(id = 99L, name = "Global Proxy", enabled = true, domainSuffixes = "global.test", outbound = "proxy", originGroupId = 0L)
            val step1SubsOnly = CloudSyncEngine.applyPullPayload(
                localSettings = AppSettings(outboundMode = OutboundMode.RULE, policyGroupsEnabled = true),
                remote = remoteFullPayload,
                selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS),
                localGroups = emptyList(),
                localProfiles = emptyList(),
                localRules = listOf(localGlobalRule),
            )
            val importedGroupStep1 = step1SubsOnly.groupsAndProfiles!!.first.single()
            assertEquals("T23 step1: unmatched FULL_CONFIG must demote to NODES_ONLY", "NODES_ONLY", importedGroupStep1.importMode)
            assertEquals("T23 step1: unmatched FULL_CONFIG must clear finalOutbound", "", importedGroupStep1.finalOutbound)
            val step1Config = SingBoxConfigBuilder.buildRuntimeConfig(
                ProxyConfig(protocol = ProxyProtocol.VLESS, server = "fc.example.test", serverPort = 443, uuid = "11111111-1111-1111-1111-111111111111"),
                AppSettings(outboundMode = OutboundMode.RULE, policyGroupsEnabled = true),
                listOf(localGlobalRule),
                emptyMap(),
                defaultFinalOutbound = "proxy",
            )
            val step1RouteFinal = Json.parseToJsonElement(step1Config).jsonObject["route"]?.jsonObject?.get("final")?.jsonPrimitive?.content
            assertEquals("T23 step1: real route.final uses global proxy instead of direct bypass", "proxy", step1RouteFinal)
            assertTrue("T23 step1: real config contains global rule", step1Config.contains("global.test"))

            // Step 2: Now pull `routing` ONLY onto the device holding the demoted group (e.g. renumbered to id=50):
            val demotedLocalGroup = importedGroupStep1.copy(id = 50L)
            val demotedLocalNode = step1SubsOnly.groupsAndProfiles!!.second.single().copy(id = 500L, groupId = 50L)
            val step2RoutingOnly = CloudSyncEngine.applyPullPayload(
                localSettings = AppSettings(outboundMode = OutboundMode.RULE, policyGroupsEnabled = true),
                remote = remoteFullPayload,
                selectedModules = listOf(SyncModuleIds.ROUTING),
                localGroups = listOf(demotedLocalGroup),
                localProfiles = listOf(demotedLocalNode),
                localRules = listOf(localGlobalRule),
            )
            assertEquals("T23 step2: demoted group upgraded to FULL_CONFIG", 1, step2RoutingOnly.groupMetadataUpgrades.size)
            assertEquals("FULL_CONFIG", step2RoutingOnly.groupMetadataUpgrades.single().importMode)
            assertEquals("direct", step2RoutingOnly.groupMetadataUpgrades.single().finalOutbound)
            assertTrue("T23 step2: exclusive rules restored onto local group id 50", step2RoutingOnly.restoredSubRuleGroupIds.contains(50L))
            val subRulesStep2 = step2RoutingOnly.rules!!.filter { it.originGroupId == 50L }
            assertEquals(2, subRulesStep2.size)
            val step2Config = SingBoxConfigBuilder.buildRuntimeConfig(
                ProxyConfig(protocol = ProxyProtocol.VLESS, server = "fc.example.test", serverPort = 443, uuid = "11111111-1111-1111-1111-111111111111"),
                AppSettings(outboundMode = OutboundMode.RULE, policyGroupsEnabled = true),
                subRulesStep2,
                emptyMap(),
                defaultFinalOutbound = step2RoutingOnly.groupMetadataUpgrades.single().finalOutbound,
            )
            val step2RouteFinal = Json.parseToJsonElement(step2Config).jsonObject["route"]?.jsonObject?.get("final")?.jsonPrimitive?.content
            assertEquals("T23 step2: real route.final restored to direct", "direct", step2RouteFinal)
            assertTrue("T23 step2: real config has restored proxy & block rules", step2Config.contains("proxy.test") && step2Config.contains("ads.test"))

            // T24: Pure manual policy group losing its last explicit member MUST fail closed to ["block"]!
            val manualEmptyRec = CloudSyncEngine.reconcilePreservedNodeRefs(
                previousProfiles = listOf(fcNode),
                newProfiles = emptyList(),
            )
            val manualClosed = manualEmptyRec.reconcilePolicyGroup(
                PolicyGroupDto(
                    tag = "RestrictedManual",
                    type = "selector",
                    includeAllNodes = false,
                    sourceGroupIds = emptyList(),
                    memberRefs = listOf("node:10"),
                    selected = "node:10",
                ),
            )
            assertEquals("T24: pure manual group losing last explicit member must fail closed to [block]", listOf("block"), manualClosed.memberRefs)
            assertEquals("", manualClosed.selected)

            // T25: Mieru same main account but different upstream dialer + VLESS with different resolved detourRef!
            val gSubA = ProxyGroupEntity(id = 1L, name = "SubA", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a")
            val gSubB = ProxyGroupEntity(id = 2L, name = "SubB", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/b")
            val crossGr = CloudSyncEngine.reconcilePreservedGroupRefs(listOf(gSubA), listOf(gSubB))
            val mieruA = ProxyProfileEntity(
                id = 10L, groupId = 1L, name = "M-01", protocol = "MIERU", server = "m.example.test", serverPort = 443,
                configJson = """{"protocol":"MIERU","server":"m.example.test","serverPort":443,"username":"u","password":"p","mieruDialerProtocol":"socks5","mieruDialerHost":"hop-a.test","mieruDialerPort":1080,"mieruDialerPassword":"pw-a"}""",
            )
            val mieruB = ProxyProfileEntity(
                id = 20L, groupId = 2L, name = "M-01", protocol = "MIERU", server = "m.example.test", serverPort = 443,
                configJson = """{"protocol":"MIERU","server":"m.example.test","serverPort":443,"username":"u","password":"p","mieruDialerProtocol":"socks5","mieruDialerHost":"hop-b.test","mieruDialerPort":1080,"mieruDialerPassword":"pw-b"}""",
            )
            assertNull("T25: Mieru different dialer identity must NOT cross-match", CloudSyncEngine.reconcilePreservedNodeRefs(listOf(mieruA), listOf(mieruB), crossGr, listOf(gSubA), listOf(gSubB)).reconcileProfileId(10L))

            val upA = ProxyProfileEntity(id = 5L, groupId = 1L, name = "UpA", protocol = "VLESS", server = "up-a.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"up-a.test","serverPort":443,"uuid":"u-up-a"}""")
            val upB = ProxyProfileEntity(id = 6L, groupId = 2L, name = "UpB", protocol = "VLESS", server = "up-b.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"up-b.test","serverPort":443,"uuid":"u-up-b"}""")
            val detA = ProxyProfileEntity(id = 15L, groupId = 1L, name = "Exit", protocol = "VLESS", server = "exit.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"exit.test","serverPort":443,"uuid":"u-shared","detourRef":"node:5"}""")
            val detB = ProxyProfileEntity(id = 25L, groupId = 2L, name = "Exit", protocol = "VLESS", server = "exit.test", serverPort = 443, configJson = """{"protocol":"VLESS","server":"exit.test","serverPort":443,"uuid":"u-shared","detourRef":"node:6"}""")
            assertNull("T25: differing resolved detourRef upstream identity must NOT cross-match", CloudSyncEngine.reconcilePreservedNodeRefs(listOf(upA, detA), listOf(upB, detB), crossGr, listOf(gSubA), listOf(gSubB)).reconcileProfileId(15L))

            // T26: Legacy v1 missing core fields `{"schemaVersion":1,"encrypted":false,"payload":{}}` MUST be rejected!
            var t26Rejected = false
            try {
                CloudSyncCrypto.decodeEnvelope("""{"schemaVersion":1,"encrypted":false,"payload":{}}""".toByteArray(), "")
            } catch (e: CloudSyncException) {
                t26Rejected = e.code == CloudSyncErrorCode.INVALID_DATA
            }
            assertTrue("T26: legacy v1 payload={} missing groups/profiles/rules MUST fail decode", t26Rejected)

            // T27: Duplicate rule IDs, duplicate policy group (tag, originGroupId), invalid custom rule-set entry, empty proxy_network: {}!
            val dupRulesEnv = ModuleEnvelopeDto(
                version = 1, itemCount = 2,
                data = CloudSyncCompactJson.encodeToJsonElement(
                    RoutingModuleData.serializer(),
                    RoutingModuleData(
                        rules = listOf(
                            SyncRoutingRuleDto(id = 12L, name = "Block", outbound = "block"),
                            SyncRoutingRuleDto(id = 12L, name = "Direct", outbound = "direct"),
                        ),
                    ),
                ),
            )
            assertNotNull("T27: duplicate rule IDs must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.ROUTING, dupRulesEnv))
            val dupPgEnv = ModuleEnvelopeDto(
                version = 1, itemCount = 2,
                data = CloudSyncCompactJson.encodeToJsonElement(
                    PolicyGroupsModuleData.serializer(),
                    PolicyGroupsModuleData(
                        policyGroups = listOf(
                            PolicyGroupDto(tag = "Auto", originGroupId = 0L),
                            PolicyGroupDto(tag = "Auto", originGroupId = 0L),
                        ),
                    ),
                ),
            )
            assertNotNull("T27: duplicate policy group (tag, origin) must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.POLICY_GROUPS, dupPgEnv))
            val invalidRsEnv = ModuleEnvelopeDto(
                version = 1, itemCount = 1,
                data = CloudSyncCompactJson.encodeToJsonElement(
                    CustomRuleSetsModuleData.serializer(),
                    CustomRuleSetsModuleData(customRuleSets = listOf(SyncRuleSetEntryDto(tag = "", url = "https://x.test/a.json"))),
                ),
            )
            assertNotNull("T27: invalid custom rule-set entry must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.CUSTOM_RULESETS, invalidRsEnv))
            assertNotNull("T27: empty proxy_network {} must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.PROXY_NETWORK, ModuleEnvelopeDto(version = 1, data = buildJsonObject { })))
            assertNotNull("T27: empty appearance {} must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.APPEARANCE, ModuleEnvelopeDto(version = 1, data = buildJsonObject { })))
            assertNotNull("T27: empty per_app {} must fail validation", CloudSyncEngine.validateModuleStructure(SyncModuleIds.PER_APP, ModuleEnvelopeDto(version = 1, data = buildJsonObject { })))

            // T30: Malformed encrypted backup (bad nonce length / bad salt / huge iterations) returns DECRYPT_FAILED cleanly!
            for (badJson in listOf(
                """{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","nonce":"AAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":120000}""",
                """{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"","nonce":"AAAAAAAAAAAAAAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":120000}""",
                """{"schemaVersion":1,"engineVersion":2,"encrypted":true,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","nonce":"AAAAAAAAAAAAAAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA==","iterations":999999999}""",
            )) {
                var gotDecryptErr = false
                try {
                    CloudSyncCrypto.decodeEnvelope(badJson.toByteArray(), "secret")
                } catch (e: CloudSyncException) {
                    gotDecryptErr = e.code == CloudSyncErrorCode.DECRYPT_FAILED
                }
                assertTrue("T30: malformed encrypted backup must fail cleanly with DECRYPT_FAILED", gotDecryptErr)
            }

            // T29: Real local HTTP WebDAV server enforcing ETag / If-Match / If-None-Match: * returning 412!
            val serverBody = AtomicReference<ByteArray?>(null)
            val serverEtag = AtomicReference("\"v0\"")
            val putCount = AtomicInteger(0)
            val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val serverThread = Thread {
                fun readLineAscii(inp: BufferedInputStream): String? {
                    val buf = ByteArrayOutputStream()
                    while (true) {
                        val b = inp.read()
                        if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
                        if (b == '\n'.code) break
                        if (b != '\r'.code) buf.write(b)
                    }
                    return buf.toString("UTF-8")
                }
                while (!serverSocket.isClosed) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: Throwable) {
                        break
                    }
                    try {
                        sock.use { s ->
                            val inp = BufferedInputStream(s.getInputStream())
                            val reqLine = readLineAscii(inp) ?: return@use
                            val method = reqLine.substringBefore(' ').uppercase()
                            val headers = linkedMapOf<String, String>()
                            while (true) {
                                val line = readLineAscii(inp) ?: break
                                if (line.isEmpty()) break
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    headers[line.substring(0, idx).trim().lowercase()] =
                                        line.substring(idx + 1).trim()
                                }
                            }
                            val contentLen = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                            val body = ByteArray(contentLen)
                            var read = 0
                            while (read < contentLen) {
                                val n = inp.read(body, read, contentLen - read)
                                if (n <= 0) break
                                read += n
                            }
                            val out = s.getOutputStream()
                            fun writeResp(status: String, etag: String? = null, respBody: ByteArray = ByteArray(0)) {
                                val sb = StringBuilder()
                                sb.append("HTTP/1.1 ").append(status).append("\r\n")
                                sb.append("Connection: close\r\n")
                                if (etag != null) sb.append("ETag: ").append(etag).append("\r\n")
                                sb.append("Content-Length: ").append(respBody.size).append("\r\n\r\n")
                                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                                if (respBody.isNotEmpty()) out.write(respBody)
                                out.flush()
                            }
                            when (method) {
                                "MKCOL" -> writeResp("201 Created")
                                "GET" -> {
                                    val b = serverBody.get()
                                    if (b == null) {
                                        writeResp("404 Not Found")
                                    } else {
                                        writeResp("200 OK", etag = serverEtag.get(), respBody = b)
                                    }
                                }
                                "PUT" -> {
                                    val ifMatch = headers["if-match"]
                                    val ifNoneMatch = headers["if-none-match"]
                                    val exists = serverBody.get() != null
                                    if ((ifNoneMatch == "*" && exists) || (ifMatch != null && ifMatch != serverEtag.get())) {
                                        writeResp("412 Precondition Failed")
                                    } else {
                                        val ver = putCount.incrementAndGet()
                                        serverBody.set(body)
                                        serverEtag.set("\"v$ver\"")
                                        writeResp("201 Created", etag = serverEtag.get())
                                    }
                                }
                                else -> writeResp("405 Method Not Allowed")
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                val client = OkHttpClient()
                val cfg = WebDavConfig("http://127.0.0.1:${serverSocket.localPort}/dav", "", "", "hacbox-sync-v1.json")
                CloudSyncTransport.webDavUploadConditional(client, cfg, """{"v":1}""".toByteArray(), expectedETag = null, createOnly = true)
                val dl = CloudSyncTransport.webDavDownloadWithMeta(client, cfg)
                assertEquals("\"v1\"", dl.etag)
                // Second device pushes concurrently, advancing server to "v2":
                CloudSyncTransport.webDavUploadConditional(client, cfg, """{"v":2}""".toByteArray(), expectedETag = "\"v1\"", createOnly = false)
                // First device attempts stale PUT with If-Match: "v1" -> MUST fail with CONFLICT (HTTP 412)!
                var gotConflict = false
                try {
                    CloudSyncTransport.webDavUploadConditional(client, cfg, """{"v":3}""".toByteArray(), expectedETag = "\"v1\"", createOnly = false)
                } catch (e: CloudSyncException) {
                    gotConflict = e.code == CloudSyncErrorCode.CONFLICT
                }
                assertTrue("T29: stale ETag PUT must return CloudSyncErrorCode.CONFLICT", gotConflict)
                // Retrying with fresh ETag "v2" succeeds:
                CloudSyncTransport.webDavUploadConditional(client, cfg, """{"v":3}""".toByteArray(), expectedETag = "\"v2\"", createOnly = false)
                assertEquals("""{"v":3}""", CloudSyncTransport.webDavDownloadWithMeta(client, cfg).bytes.toString(Charsets.UTF_8))
            } finally {
                serverSocket.close()
                serverThread.join(1000)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun splitRoutingKeepsItsOwnerAndRemapsFinalAndPolicyMembers() {
        val base = sampleLocalState()
        val group = base.groups.single().copy(
            type = "SUBSCRIPTION", subscriptionUrl = "https://example.test/sub",
            importMode = "FULL_CONFIG", finalOutbound = "node:10",
        )
        val full = base.copy(
            groups = listOf(group),
            rules = listOf(base.rules.single().copy(originGroupId = 1L)),
            policyGroups = listOf(PolicyGroupDto(tag = "Owned", originGroupId = 1L, memberRefs = listOf("node:10"))),
        )
        val sub = SyncModuleIds.SUBSCRIPTIONS
        val route = SyncModuleIds.ROUTING
        val policy = SyncModuleIds.POLICY_GROUPS
        fun push(s: AndroidSyncState, prev: SyncPayloadDto?, vararg ids: String) =
            CloudSyncEngine.composePushPayload(s, prev, ids.toList(), "test").first
        fun pull(s: AndroidSyncState, payload: SyncPayloadDto, vararg ids: String) =
            CloudSyncEngine.applyPullPayload(
                s.settings, payload, ids.toList(), localProfiles = s.profiles, localGroups = s.groups, localRules = s.rules,
            )

        val empty = base.copy(groups = emptyList(), profiles = emptyList(), rules = emptyList(), policyGroups = emptyList())
        val direct = full.copy(groups = listOf(group.copy(finalOutbound = "direct")))
        val legacyProjection = push(direct, null, sub).groups.single()
        assertEquals("NODES_ONLY", legacyProjection.importMode)
        assertEquals("", legacyProjection.finalOutbound)
        val split = push(direct, push(base, null, route), sub)
        val demoted = pull(empty, split, sub, route).groupsAndProfiles!!.first.single()
        assertEquals("NODES_ONLY", demoted.importMode)
        assertEquals("", demoted.finalOutbound)
        val matchOnly = push(direct.copy(rules = emptyList()), null, sub, route)
        assertEquals("direct", pull(empty, matchOnly, sub, route).groupsAndProfiles!!.first.single().finalOutbound)

        val remote = push(full, null, sub, route, policy)
        val first = pull(empty, remote, sub).groupsAndProfiles!!
        val pending = first.first.single()
        assertTrue(pending.pendingSyncRouting)
        assertEquals(setOf(pending.id), HacBoxRepository.ownedPolicyScopes(listOf(pending)))
        assertTrue(HacBoxRepository.ownedPolicyScopes(listOf(pending.copy(pendingSyncRouting = false))).isEmpty())
        val node = first.second.single()
        val other = node.copy(
            name = "Other", server = "other.example.test",
            configJson = node.configJson.replace("example.com", "other.example.test"),
        )
        val local = empty.copy(groups = first.first, profiles = listOf(node.copy(id = 88L), other))
        val relayed = pull(empty, push(local, null, sub), sub).groupsAndProfiles!!.first.single()
        assertTrue(relayed.pendingSyncRouting)
        assertEquals(setOf(relayed.id), HacBoxRepository.ownedPolicyScopes(listOf(relayed)))
        val restored = pull(local, remote, route, policy)
        assertEquals("node:88", restored.groupMetadataUpgrades.single().finalOutbound)
        assertFalse(restored.groupMetadataUpgrades.single().pendingSyncRouting)
        assertEquals(listOf("node:88"), restored.policyGroups!!.single().memberRefs)
        val deliberate = local.copy(groups = listOf(pending.copy(pendingSyncRouting = false)))
        assertTrue(pull(deliberate, remote, route).groupMetadataUpgrades.isEmpty())
        val replacement = push(full.copy(profiles = local.profiles), null, sub)
        assertEquals("node:88", pull(full, replacement, sub).groupsAndProfiles!!.first.single().finalOutbound)
    }

    @Test
    fun detourReconciliationChecksTheWholeChain() {
        val base = sampleLocalState().profiles.single()
        fun node(id: Long, host: String, via: String = "") = base.copy(
            id = id, name = host, server = host,
            configJson = """{"protocol":"VLESS","server":"$host","serverPort":443,"uuid":"$host","detourRef":"$via"}""",
        )
        val before = listOf(node(1, "a", "node:2"), node(2, "b", "node:3"), node(3, "c"))
        val after = listOf(node(4, "a", "node:5"), node(5, "b", "node:6"), node(6, "c"))
        fun resolve(profiles: List<ProxyProfileEntity>) =
            CloudSyncEngine.reconcilePreservedNodeRefs(before, profiles).reconcileProfileId(1)
        assertEquals(4L, resolve(after))
        assertNull(resolve(after.take(2) + node(6, "changed")))
        assertNull(resolve(after.take(2) + node(6, "c", "node:4")))
    }

    @Test
    fun rejectsTruncatedModulesAndUnsafeWebDavValidators() {
        val cases = listOf(
            SyncModuleIds.POLICY_GROUPS to """{"policyGroups":[{"id":1,"tag":"A"},{"id":1,"tag":"B"}]}""",
            SyncModuleIds.PROXY_NETWORK to """{"outboundMode":"RULE"}""",
            SyncModuleIds.PER_APP to """{"byPlatform":{"windows":{}}}""",
            SyncModuleIds.PER_APP to """{"byPlatform":{"android":{}}}""",
            SyncModuleIds.SUBSCRIPTIONS to """{"profiles":[{}],"groups":[]}""",
            SyncModuleIds.ROUTING to """{"rules":[],"routingProfiles":[{"id":" "}]}""",
            SyncModuleIds.ROUTING to """{"rules":[{"domainSuffixes":"example.test"}]}""",
            SyncModuleIds.ROUTING to """{"rules":[{"outbound":" "}]}""",
            SyncModuleIds.ROUTING to """{"rules":[{"outbound":null}]}""",
        )
        for ((id, data) in cases) {
            val env = ModuleEnvelopeDto(data = Json.parseToJsonElement(data))
            assertNotNull(id, CloudSyncEngine.validateModuleStructure(id, env))
        }
        val truncated = """{"schemaVersion":1,"profileCount":2,"payload":{"groups":[],"profiles":[],"rules":[]}}"""
        assertTrue(runCatching { CloudSyncCrypto.decodeEnvelope(truncated.toByteArray(), "") }.isFailure)
        assertTrue(CloudSyncTransport.strongETag("\"v1\""))
        for (invalid in listOf("", "*", "W/\"v1\"", "\"a\",\"b\"", "\"a b\"")) {
            assertFalse(CloudSyncTransport.strongETag(invalid))
        }
    }

    @Test
    fun interruptedRollbackCanBeReplayedAndCorruptIntentIsRetained() {
        val dir = Files.createTempDirectory("sync-replay").toFile()
        try {
            val tags = listOf("rs-a", "rs-b")
            for (tag in tags) File(dir, "$tag.json").writeText(tag)
            val handle = RuleSetManager.beginBatchPublishInDir(
                dir, emptyMap(), tags, emptyList(), emptyList(), emptyList(), "rollback",
            )
            val backup = (handle.backups.last().jsonState as RuleSetManager.FileBackupState.Present).backupFile
            val hidden = File(dir, "offline")
            assertTrue(backup.renameTo(hidden))
            fun replay() = RuleSetManager.recoverPendingJournalInDir(dir, emptyList(), "")
            assertTrue(runCatching { replay() }.isFailure)
            assertTrue(backup.isFile || hidden.renameTo(backup))
            assertTrue(replay())
            for (tag in tags) assertEquals(tag, File(dir, "$tag.json").readText())
            assertFalse(replay())
            val intent = File(dir, "pending.json").apply { writeText("{") }
            assertTrue(runCatching { CloudSyncPendingCommitStore.readIntent(intent) }.isFailure)
            assertTrue(intent.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ownedRuleAndFinalWaitForTheirOwnPolicy() {
        val target = "pg:shared"
        assertEquals("block", HacBoxRepository.resolveOwnedTarget(target, emptySet()))
        assertEquals("block", HacBoxRepository.resolveOwnedTarget(" pg:shared ", setOf("other")))
        assertEquals(target, HacBoxRepository.resolveOwnedTarget(target, setOf("shared")))
        assertEquals("direct", HacBoxRepository.resolveOwnedTarget("direct", emptySet()))
    }

    @Test
    fun webDavPropfindETagExtractionAndStrongValidation() {
        val url = "https://example.test/dav/a.json"
        fun dav(href: String, tag: String, code: Int = 200) =
            """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$href</D:href><D:propstat><D:status>HTTP/1.1 $code</D:status><D:prop><D:getetag>$tag</D:getetag></D:prop></D:propstat></D:response></D:multistatus>"""
        val xml = dav("/dav/a.json", "&quot;v2&quot;")
        assertEquals("\"v2\"", CloudSyncTransport.extractPropfindETag(xml, url))
        assertNull(CloudSyncTransport.extractPropfindETag(dav("/other", "\"v2\""), url))
        assertNull(CloudSyncTransport.extractPropfindETag(dav(url, "\"v2\"", 404), url))
        assertNull(CloudSyncTransport.extractPropfindETag(dav(url, "W/\"v2\""), url))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when {
                req.method == "PROPFIND" -> xml
                req.header("If-Match") == "\"v2\"" -> "new"
                else -> "old"
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val dl = CloudSyncTransport.webDavDownloadWithMeta(client, WebDavConfig(url, "", "", ""))
        assertEquals("new", dl.bytes.decodeToString())
        assertEquals("\"v2\"", dl.etag)
    }

    @Test
    fun conditionalReadRejectsChangedVersionAndPlainReadSkipsProbes() {
        for (code in listOf(200, 412)) {
            var probes = 0
            val cfg = WebDavConfig("https://example.test/dav/a.json", "", "", "")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.method == "PROPFIND") {
                    probes++
                    """<multistatus xmlns="DAV:"><response><href>/dav/a.json</href><propstat><status>HTTP/1.1 200 OK</status><prop><getetag>"v$probes"</getetag></prop></propstat></response></multistatus>"""
                } else "body"
                okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(if (req.header("If-Match") == null) 200 else code)
                    .message("test").body(body.toResponseBody()).build()
            }.build()
            assertEquals("body", CloudSyncTransport.webDavDownload(client, cfg).decodeToString())
            assertEquals(0, probes)
            val failure = runCatching { CloudSyncTransport.webDavDownloadWithMeta(client, cfg) }.exceptionOrNull()
            assertEquals(CloudSyncErrorCode.CONFLICT, (failure as? CloudSyncException)?.code)
        }
    }

    @Test
    fun chainNodeReconcilesAcrossRenumberedHopsAndRejectsMutatedHop() {
        val manualGroup = ProxyGroupEntity(id = 1L, name = "Manual", type = GroupType.MANUAL.name)
        fun hop(id: Long, name: String, host: String, uuid: String) = ProxyProfileEntity(
            id = id,
            groupId = 1L,
            name = name,
            protocol = ProxyProtocol.VLESS.name,
            server = host,
            serverPort = 443,
            configJson = """{"protocol":"VLESS","server":"$host","serverPort":443,"uuid":"$uuid"}""",
        )
        fun chain(id: Long, vararg hops: String) = ProxyProfileEntity(
            id = id,
            groupId = 1L,
            name = "HK->JP Chain",
            protocol = ProxyProtocol.CHAIN.name,
            server = "",
            serverPort = 0,
            configJson = """{"protocol":"CHAIN","chainHops":[${hops.joinToString(",") { "\"$it\"" }}]}""",
        )

        val before = listOf(
            hop(10L, "HK", "hk.example.test", "uuid-hk"),
            hop(20L, "JP", "jp.example.test", "uuid-jp"),
            chain(30L, "node:10", "node:20"),
        )
        val after = listOf(
            hop(100L, "HK", "hk.example.test", "uuid-hk"),
            hop(200L, "JP", "jp.example.test", "uuid-jp"),
            chain(300L, "node:100", "node:200"),
        )
        val gRec = CloudSyncEngine.reconcilePreservedGroupRefs(listOf(manualGroup), listOf(manualGroup))
        val oldMore = before + listOf(chain(31, "node:20", "node:10"), chain(32, "node:30", "node:31"))
        val swapped = listOf(chain(310, "node:200", "node:100"), chain(320, "node:300", "node:310")) + after
        val pairs = CloudSyncEngine.reconcilePreservedNodeRefs(oldMore, swapped, gRec, listOf(manualGroup), listOf(manualGroup))
        assertEquals(300L, pairs.reconcileProfileId(30))
        assertEquals(310L, pairs.reconcileProfileId(31))
        assertEquals(320L, pairs.reconcileProfileId(32))
        assertEquals("node:300", pairs.reconcileRuleOutbound("node:30"))
        val nRec = CloudSyncEngine.reconcilePreservedNodeRefs(before, after, gRec, listOf(manualGroup), listOf(manualGroup))
        assertEquals(300L, nRec.reconcileProfileId(30L))

        val mutated = listOf(
            hop(100L, "HK", "hk.example.test", "uuid-hk"),
            hop(200L, "JP", "evil.example.test", "uuid-evil"),
            chain(300L, "node:100", "node:200"),
        )
        val nRecBad = CloudSyncEngine.reconcilePreservedNodeRefs(before, mutated, gRec, listOf(manualGroup), listOf(manualGroup))
        assertNull(nRecBad.reconcileProfileId(30L))
    }

    @Test
    fun androidPerAppPullToleratesLegacyForeignPlatformSlice() {
        val local = sampleLocalState()
        val payload = SyncPayloadDto(
            schemaVersion = 0,
            engineVersion = SYNC_ENGINE_VERSION,
            modules = mapOf(
                SyncModuleIds.PER_APP to ModuleEnvelopeDto(
                    version = 1,
                    scope = SyncModuleIds.SCOPE_PLATFORM,
                    data = Json.parseToJsonElement(
                        """{"byPlatform":{"windows":{},"android":{"perAppEnabled":true,"perAppBypassMode":false,"perAppPackages":["com.example.app"],"perAppBypassPackages":[],"perAppProxyPackages":["com.example.app"]}}}""",
                    ),
                ),
            ),
        )
        val outcome = CloudSyncEngine.applyPullPayload(local.settings, payload, listOf(SyncModuleIds.PER_APP))
        assertTrue(SyncModuleIds.PER_APP in outcome.appliedModules)
        assertTrue(outcome.settings.perAppEnabled)
        assertFalse(outcome.settings.perAppBypassMode)
        assertEquals(setOf("com.example.app"), outcome.settings.perAppProxyPackages)
    }

    @Test
    fun extractPropfindETagHandlesEncodedUnescapedAndDefaultPortHrefs() {
        val fileUrl = "https://dav.example.com:443/dav/%E5%90%8C%E6%AD%A5%201.json"
        fun davXml(href: String, etag: String) =
            """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$href</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>$etag</D:getetag></D:prop></D:propstat></D:response></D:multistatus>"""

        assertEquals(
            "\"v-low\"",
            CloudSyncTransport.extractPropfindETag(davXml("/dav/%e5%90%8c%e6%ad%a5%201.json", "\"v-low\""), fileUrl),
        )
        assertEquals(
            "\"v-raw\"",
            CloudSyncTransport.extractPropfindETag(davXml("/dav/同步 1.json", "\"v-raw\""), fileUrl),
        )
        assertEquals(
            "\"v-port\"",
            CloudSyncTransport.extractPropfindETag(
                davXml("https://DAV.EXAMPLE.COM/dav/%E5%90%8C%E6%AD%A5%201.json", "\"v-port\""),
                fileUrl,
            ),
        )
        assertNull(
            CloudSyncTransport.extractPropfindETag(davXml("/dav/other.json", "\"wrong\""), fileUrl),
        )
        assertNull(
            CloudSyncTransport.extractPropfindETag(
                davXml("https://evil.example.com/dav/%E5%90%8C%E6%AD%A5%201.json", "\"wrong\""),
                fileUrl,
            ),
        )
    }

    @Test
    fun webDavPushFallsBackToUnconditionalPutWithoutStrongETag() {
        val url = "https://dav.example.com/dav/hacbox-sync-v1.json"
        val cases = listOf(
            Triple<String?, String?, Int>(null, null, 207),
            Triple("W/\"weak-v1\"", "W/\"weak-v1\"", 207),
            Triple("bare-hash-123", "bare-hash-123", 207),
            Triple(null, null, 405),
            Triple("W/\"weak-v1\"", "\"strong-v1\"", 501),
        )
        for ((getETag, propETag, modeCode) in cases) {
            var putIfMatchHeader: String? = "UNSET"
            var putIfNoneMatchHeader: String? = "UNSET"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val respBuilder = okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                when (req.method) {
                    "MKCOL" -> respBuilder.code(405).message("Method Not Allowed").body("".toResponseBody()).build()
                    "PROPFIND" -> {
                        if (modeCode == 405) {
                            respBuilder.code(405).message("Method Not Allowed").body("".toResponseBody()).build()
                        } else {
                            val xml = if (propETag != null) {
                                """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/hacbox-sync-v1.json</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status><D:prop><D:getetag>$propETag</D:getetag></D:prop></D:propstat></D:response></D:multistatus>"""
                            } else {
                                """<D:multistatus xmlns:D="DAV:"></D:multistatus>"""
                            }
                            respBuilder.code(207).message("Multi-Status").body(xml.toResponseBody()).build()
                        }
                    }
                    "GET" -> {
                        if (modeCode == 501 && req.header("If-Match") != null) {
                            respBuilder.code(501).message("Not Implemented").body("".toResponseBody()).build()
                        } else {
                            if (getETag != null) respBuilder.header("ETag", getETag)
                            respBuilder.code(200).message("OK").body("""{"schemaVersion":2}""".toResponseBody()).build()
                        }
                    }
                    "PUT" -> {
                        putIfMatchHeader = req.header("If-Match")
                        putIfNoneMatchHeader = req.header("If-None-Match")
                        respBuilder.code(204).message("No Content").body("".toResponseBody()).build()
                    }
                    else -> respBuilder.code(405).message("Method Not Allowed").body("".toResponseBody()).build()
                }
            }.build()

            val cfg = WebDavConfig(url, "", "", "")
            val dl = CloudSyncTransport.webDavDownloadWithMeta(client, cfg)
            assertEquals("""{"schemaVersion":2}""", dl.bytes.decodeToString())
            val expectedETag = CloudSyncTransport.resolveReplaceETag(dl.etag)
            assertNull("Expected graceful null ETag fallback for ($getETag, $propETag, $modeCode)", expectedETag)
            CloudSyncTransport.webDavUploadConditional(
                client = client,
                cfg = cfg,
                data = """{"schemaVersion":2,"updated":true}""".toByteArray(),
                expectedETag = expectedETag,
                createOnly = false,
            )
            assertNull("Must not send If-Match without strong ETag", putIfMatchHeader)
            assertNull("Replace PUT must not send If-None-Match", putIfNoneMatchHeader)
        }
    }

    @Test
    fun webDavRechecksDigestBeforeRetryAfterConflict() {
        var reads = 0
        var writes = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("test").body("".toResponseBody())
            when (req.method) {
                "GET" -> response.code(200).body((if (++reads == 1) "old" else "changed").toResponseBody())
                "PUT" -> {
                    writes++
                    response.code(409)
                }
                "MKCOL" -> response.code(201)
                else -> response.code(405)
            }.build()
        }.build()
        val failure = runCatching {
            CloudSyncTransport.webDavUploadConditional(
                client, WebDavConfig("https://example.test/dav/", "", "", ""), "new".toByteArray(),
                baseDigest = java.security.MessageDigest.getInstance("SHA-256").digest("old".toByteArray()),
            )
        }.exceptionOrNull()
        assertEquals(CloudSyncErrorCode.CONFLICT, (failure as? CloudSyncException)?.code)
        assertEquals(1, writes)
    }

    @Test
    fun webDavMkcol403And501FallBackToPropfindBeforePut() {
        val url = "https://dav.example.test/dav/"
        for (mkcolStatus in listOf(403, 501)) {
            var propfindHits = 0
            var putHits = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val respBuilder = okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                when (req.method) {
                    "MKCOL" -> respBuilder.code(mkcolStatus).message("Denied").body("".toResponseBody()).build()
                    "PROPFIND" -> {
                        propfindHits++
                        respBuilder.code(207).message("Multi-Status").body("<D:multistatus/>".toResponseBody()).build()
                    }
                    "PUT" -> {
                        putHits++
                        respBuilder.code(201).message("Created").body("".toResponseBody()).build()
                    }
                    else -> respBuilder.code(405).message("Method Not Allowed").body("".toResponseBody()).build()
                }
            }.build()

            CloudSyncTransport.webDavUploadConditional(
                client = client,
                cfg = WebDavConfig(url, "", "", ""),
                data = """{"schemaVersion":2}""".toByteArray(),
                expectedETag = null,
                createOnly = true,
            )
            assertTrue("Expected PROPFIND fallback for MKCOL $mkcolStatus", propfindHits > 0)
            assertEquals("Expected PUT to succeed after PROPFIND 207 for MKCOL $mkcolStatus", 1, putHits)
        }
    }

    @Test
    fun webDavRecursiveMkcol409Then403FallsBackToPropfindAndValidEmptyRuleSetAccepted() {
        var leafHits = 0
        var propfindHits = 0
        var putHits = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val respBuilder = okhttp3.Response.Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
            when (req.method) {
                "MKCOL" -> {
                    if (req.url.encodedPath.endsWith("/nested/dav/")) {
                        leafHits++
                        if (leafHits == 1) {
                            respBuilder.code(409).message("Conflict").body("".toResponseBody()).build()
                        } else {
                            respBuilder.code(403).message("Forbidden").body("".toResponseBody()).build()
                        }
                    } else {
                        respBuilder.code(201).message("Created").body("".toResponseBody()).build()
                    }
                }
                "PROPFIND" -> {
                    propfindHits++
                    respBuilder.code(207).message("Multi-Status").body("<D:multistatus/>".toResponseBody()).build()
                }
                "PUT" -> {
                    putHits++
                    respBuilder.code(201).message("Created").body("".toResponseBody()).build()
                }
                else -> respBuilder.code(405).message("Method Not Allowed").body("".toResponseBody()).build()
            }
        }.build()

        CloudSyncTransport.webDavUploadConditional(
            client = client,
            cfg = WebDavConfig("https://dav.example.test/nested/dav/", "", "", ""),
            data = """{"schemaVersion":2}""".toByteArray(),
            expectedETag = null,
            createOnly = true,
        )
        assertEquals(2, leafHits)
        assertTrue(propfindHits > 0)
        assertEquals(1, putHits)

        // P2-01: Android RuleSetManager accepts valid empty sing-box JSON rule-set and rejects {}.
        assertTrue(
            com.hacrubin.hacbox.data.repo.RuleSetManager.isValidJsonRuleSetBytes("""{"version":2,"rules":[]}""".toByteArray()),
        )
        assertFalse(
            com.hacrubin.hacbox.data.repo.RuleSetManager.isValidJsonRuleSetBytes("""{}""".toByteArray()),
        )
    }

    @Test
    fun dirtyDetectionIgnoresRuntimeTelemetryAndDetectsRealConfigChanges() {
        val baseSettings = AppSettings(
            outboundMode = OutboundMode.RULE,
            proxySortMode = com.hacrubin.hacbox.data.model.ProxySortMode.DEFAULT,
            proxyGridColumns = 2,
            overrideJson = """{"enabled":true,"appendRules":["DOMAIN,example.com,DIRECT"]}""",
            perAppEnabled = true,
            perAppBypassMode = true,
            perAppPackages = setOf("com.example.b", "com.example.a"),
            perAppBypassPackages = setOf("com.example.b", "com.example.a"),
            perAppProxyPackages = emptySet(),
        )
        val base = AndroidSyncState(
            settings = baseSettings,
            groups = listOf(
                ProxyGroupEntity(id = 1L, name = "Airport", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a", autoUpdate = true, autoUpdateIntervalHours = 24, orderIndex = 0),
                ProxyGroupEntity(id = 2L, name = "Manual", type = "MANUAL", orderIndex = 1),
            ),
            profiles = listOf(
                ProxyProfileEntity(
                    id = 10L, groupId = 1L, name = "HK-01", protocol = "VLESS",
                    server = "hk.example.test", serverPort = 443, orderIndex = 0, latencyMs = -1,
                    configJson = """{"protocol":"VLESS","server":"hk.example.test","serverPort":443,"uuid":"uuid-hk"}""",
                ),
                ProxyProfileEntity(
                    id = 11L, groupId = 2L, name = "Chain-Exit", protocol = "TROJAN",
                    server = "exit.example.test", serverPort = 443, orderIndex = 0, latencyMs = -1,
                    configJson = """{"protocol":"TROJAN","server":"exit.example.test","serverPort":443,"password":"pw","detourRef":"node:10"}""",
                ),
            ),
            policyGroups = listOf(
                PolicyGroupDto(id = 1L, tag = "Auto", type = "urltest", selected = "node:10", includeAllNodes = true, sourceGroupIds = listOf(2L, 1L)),
            ),
            rules = listOf(
                RoutingRuleEntity(id = 1L, name = "DirectCN", enabled = true, orderIndex = 0, domainSuffixes = "cn", outbound = "direct", profileId = "default"),
            ),
            routingProfiles = emptyList(),
            customRuleSets = listOf(
                com.hacrubin.hacbox.data.db.CustomRuleSetEntity(
                    tag = "my-list", name = "MyList", sourceType = "REMOTE_URL", format = "binary",
                    url = "https://example.test/list.srs", mirrorAware = true, autoUpdateIntervalHours = 24,
                    fileSizeBytes = 2048L, lastUpdatedMs = 1000L, lastError = "old timeout",
                ),
            ),
        )

        val (pushed, _) = CloudSyncEngine.composePushPayload(base, null, SyncModuleIds.ALL, "PhoneA")
        // Verify Export strips runtime telemetry from subscriptions & custom_rulesets payloads.
        val exportedSubs = CloudSyncCompactJson.decodeFromJsonElement(
            SubscriptionsModuleData.serializer(),
            pushed.modules[SyncModuleIds.SUBSCRIPTIONS]!!.data,
        )
        assertTrue(exportedSubs.profiles.all { it.latencyMs == -1 && it.txBytes == 0L && it.rxBytes == 0L && it.createdAt == 0L })
        val exportedRs = CloudSyncCompactJson.decodeFromJsonElement(
            CustomRuleSetsModuleData.serializer(),
            pushed.modules[SyncModuleIds.CUSTOM_RULESETS]!!.data,
        )
        assertTrue(exportedRs.customRuleSets.all { !it.ready && it.fileSizeBytes == 0L && it.lastError.isEmpty() })

        val rawEnv = CloudSyncCrypto.encodeEnvelope(pushed, "")

        // Simulate speed test latency, traffic, policy group selection switch, sort-by-latency, grid columns,
        // GLOBAL mode toggle, reformatted override JSON, subscription refresh bumping DB IDs + reordered slices,
        // and Go-minimal ProxyConfig JSON (without Kotlin's non-zero irrelevant defaults).
        val afterUsage = base.copy(
            settings = baseSettings.copy(
                outboundMode = OutboundMode.GLOBAL,
                proxySortMode = com.hacrubin.hacbox.data.model.ProxySortMode.LATENCY_ASC,
                proxyGridColumns = 3,
                overrideJson = "{\n  \"appendRules\": [\"DOMAIN,example.com,DIRECT\"],\n  \"enabled\": true\n}",
                perAppPackages = setOf("com.example.a", "com.example.b"),
                perAppBypassPackages = setOf("com.example.a", "com.example.b"),
            ),
            groups = listOf(
                ProxyGroupEntity(id = 60L, name = "Manual", type = "MANUAL", orderIndex = 1, importMode = "NODES_ONLY", autoUpdateIntervalHours = 24),
                ProxyGroupEntity(id = 50L, name = "Airport", type = "SUBSCRIPTION", subscriptionUrl = "https://sub.example/a", autoUpdate = true, autoUpdateIntervalHours = 24, orderIndex = 0, lastUpdatedMs = 999999L, uploadBytes = 500L, downloadBytes = 9000L, totalBytes = 100000L, expireTimestampMs = 1899999999L),
            ),
            profiles = listOf(
                ProxyProfileEntity(
                    id = 110L, groupId = 60L, name = "Chain-Exit", protocol = "TROJAN",
                    server = "exit.example.test", serverPort = 443, orderIndex = 0, latencyMs = 42, uplinkBytes = 12345L, downlinkBytes = 67890L, createdAtMs = 88888L,
                    configJson = """{"protocol":"TROJAN","server":"exit.example.test","serverPort":443,"password":"pw","detourRef":"node:100"}""",
                ),
                ProxyProfileEntity(
                    id = 100L, groupId = 50L, name = "HK-01", protocol = "VLESS",
                    server = "hk.example.test", serverPort = 443, orderIndex = 0, latencyMs = 0, uplinkBytes = 999L, downlinkBytes = 888L, createdAtMs = 77777L,
                    configJson = """{"protocol":"VLESS","server":"hk.example.test","serverPort":443,"uuid":"uuid-hk"}""",
                ),
            ),
            policyGroups = listOf(
                PolicyGroupDto(id = 77L, tag = "Auto", type = "urltest", selected = "node:110", includeAllNodes = true, sourceGroupIds = listOf(50L, 60L)),
            ),
            customRuleSets = listOf(
                com.hacrubin.hacbox.data.db.CustomRuleSetEntity(
                    tag = "my-list", name = "MyList", sourceType = "REMOTE_URL", format = "binary",
                    url = "https://example.test/list.srs", mirrorAware = true, autoUpdateIntervalHours = 24,
                    fileSizeBytes = 0L, lastUpdatedMs = 999999L, lastError = "dns failed",
                ),
            ),
        )

        val metaUsage = CloudSyncEngine.inspectWithLocal(rawEnv, "", afterUsage)
        for (mod in metaUsage.modules) {
            assertFalse("module ${mod.id} falsely reported changed=true after runtime usage", mod.changed)
        }

        // Verify real declarative config edits still report changed=true on every affected module.
        val realEdit = afterUsage.copy(
            settings = afterUsage.settings.copy(
                remoteDns = "https://8.8.8.8/dns-query",
                themeMode = ThemeMode.DARK,
                perAppPackages = setOf("com.example.a", "com.example.b", "com.example.c"),
            ),
            profiles = listOf(
                afterUsage.profiles[0],
                afterUsage.profiles[1].copy(
                    configJson = """{"protocol":"VLESS","server":"hk.example.test","serverPort":443,"uuid":"uuid-hk-v2"}""",
                ),
            ),
            policyGroups = listOf(afterUsage.policyGroups[0].copy(includeRegex = "HK|SG")),
            rules = listOf(afterUsage.rules[0].copy(outbound = "proxy")),
            customRuleSets = listOf(afterUsage.customRuleSets[0].copy(url = "https://example.test/list-v2.srs")),
        )
        val metaEdit = CloudSyncEngine.inspectWithLocal(rawEnv, "", realEdit)
        for (mod in metaEdit.modules) {
            assertTrue("module ${mod.id} missed real declarative config edit", mod.changed)
        }

        // Fixed cross-platform subscriptions canonical hash vector (hardcoded digest verified identical in Go cloudsync_test.go!).
        val crossState = AndroidSyncState(
            settings = AppSettings(),
            groups = listOf(
                ProxyGroupEntity(
                    id = 99L,
                    name = "MainSub",
                    type = "SUBSCRIPTION",
                    subscriptionUrl = "https://sub.example/main",
                    autoUpdate = true,
                    autoUpdateIntervalHours = 24,
                ),
            ),
            profiles = listOf(
                ProxyProfileEntity(
                    id = 888L,
                    groupId = 99L,
                    name = "VLESS-HK",
                    protocol = "VLESS",
                    server = "hk.example.test",
                    serverPort = 443,
                    orderIndex = 0,
                    latencyMs = 55,
                    uplinkBytes = 4096L,
                    downlinkBytes = 8192L,
                    configJson = CloudSyncCompactJson.encodeToString(
                        ProxyConfig.serializer(),
                        ProxyConfig(
                            protocol = ProxyProtocol.VLESS,
                            server = "hk.example.test",
                            serverPort = 443,
                            uuid = "11111111-2222-3333-4444-555555555555",
                        ),
                    ),
                ),
            ),
            rules = emptyList(),
            routingProfiles = emptyList(),
            policyGroups = emptyList(),
            customRuleSets = emptyList(),
        )
        val (crossPayload, _) = CloudSyncEngine.composePushPayload(
            local = crossState,
            prevRemote = null,
            selectedModules = listOf(SyncModuleIds.SUBSCRIPTIONS),
            deviceName = "VecAndroid",
        )
        assertEquals("f732755c732e7a0d", crossPayload.modules[SyncModuleIds.SUBSCRIPTIONS]?.hash)
    }
}
