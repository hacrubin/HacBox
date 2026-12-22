package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.NativeApiSettings
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.sync.CloudSyncMapper
import com.hacrubin.hacbox.ui.screens.agentClientValue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class AgentMcpTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fake(c: Char) = AgentSecrets("hb_mcp_" + c.toString().repeat(64), c.toString().repeat(32))
    private val example = AppSettings(
        remoteMcp = RemoteMcpSettings(local = true, permission = "admin", writeLeaseUntilMs = 99),
        tailscale = TailscaleConfig(authKey = "sample-auth"),
        webdavPassword = "sample-sync",
        externalController = ExternalControllerSettings(secret = "sample-controller"),
    )

    @Test fun defaultsAreClosed() {
        val settings = RemoteMcpSettings()
        assertFalse(settings.enabled)
        assertFalse(settings.allowRemoteStop)
        assertEquals("readonly", settings.permission)
        assertEquals(0L, settings.writeLeaseUntilMs)
        assertFalse(Json.encodeToString(settings).contains("token", ignoreCase = true))
    }

    @Test fun listenerConflictsAreRejectedForBothLocalControllers() {
        val opts = example.remoteMcp
        val external = example.externalController.copy(
            enabled = true, native = NativeApiSettings(enabled = true),
        )
        val s = example.copy(externalController = external)
        for (port in listOf(1, s.mixedPort, external.port, external.native.port, 65536)) {
            assertTrue(runCatching { opts.copy(localPort = port).validate(s) }.isFailure)
        }
        opts.copy(tailnet = true, funnel = true).validate(s)
        assertTrue(runCatching { opts.copy(funnel = true, tailnet = true, funnelPort = 443).validate(s) }.isFailure)
        assertTrue(runCatching { opts.copy(funnelPort = 1234).validate(s) }.isFailure)
    }

    @Test fun secretsAreRotatedIndependentlyAndOnlyInThePrivateRoot() {
        val noBackup = temp.newFolder("no-backup")
        var i = 'a'
        val secrets = AgentSecretStore(noBackup) { fake(i++) }
        val first = secrets.load()
        assertEquals(first, secrets.load())
        assertFalse(first.toString().contains(first.bearerToken))
        val rotated = secrets.rotate(false)
        assertNotEquals(first.bearerToken, rotated.bearerToken)
        assertEquals(first.funnelPathSlug, rotated.funnelPathSlug)
        val path = secrets.rotate(true)
        assertEquals(rotated.bearerToken, path.bearerToken)
        assertNotEquals(rotated.funnelPathSlug, path.funnelPathSlug)
        assertEquals(path, AgentSecretStore(noBackup) { error("unexpected generation") }.load())
        val only = noBackup.listFiles()!!.single()
        assertEquals("agent_mcp_secrets.json", only.name)
        if (File.separatorChar == '/') {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(only.toPath()))
        }
        assertFalse(only.readText().contains(first.bearerToken))
        assertEquals(noBackup, temp.root.listFiles()!!.single())
        only.writeText("{}")
        assertTrue(runCatching { secrets.load() }.isFailure)
        assertNotEquals(path, secrets.rotate(false))
    }

    @Test fun atomicWriteFailurePreservesOldContents() {
        val file = temp.newFile()
        file.writeAgentPrivate { it.write("before".toByteArray()) }
        assertTrue(runCatching {
            file.writeAgentPrivate { it.write("partial".toByteArray()); error("stopped") }
        }.isFailure)
        assertEquals("before", file.readText())
        assertEquals(1, temp.root.listFiles()!!.size)
    }

    @Test fun cloudPayloadExcludesRemoteAccessAndLocalCredentials() {
        val json = Json { encodeDefaults = true }
        fun cloud(settings: AppSettings) = json.encodeToString(
            CloudSyncMapper.buildPayload(settings, emptyList(), emptyList(), emptyList(), "device", nowMs = 1),
        )
        val payload = cloud(example)
        assertEquals(cloud(example.copy(remoteMcp = RemoteMcpSettings())), payload)
        for (key in listOf("remoteMcp", "bearerToken", "funnelPathSlug", "writeLease", "sample-sync", "sample-auth", "sample-controller")) {
            assertFalse(payload.contains(key))
        }
    }

    @Test fun insecureSettingsAreDeniedAndSafePatchIsReversible() {
        val settings = example.agentSettings().toString()
        assertFalse(settings.contains("sample-"))
        for (key in listOf("webdavPassword", "remoteMcp", "tailscale", "externalController", "overrideJson", "allowRemoteStop")) {
            assertTrue(runCatching { example.patchAgentSettings(buildJsonObject { put(key, true) }) }.isFailure)
        }
        assertTrue(runCatching { example.patchAgentSettings(buildJsonObject { put("mixedPort", 19890) }) }.isFailure)
        assertTrue(runCatching { example.patchAgentSettings(buildJsonObject { put("strictRoute", "true") }) }.isFailure)
        val patch = buildJsonObject { put("strictRoute", false); put("tunMtu", 1400) }
        val next = example.patchAgentSettings(patch)
        assertFalse(next.strictRoute)
        assertEquals(1400, next.tunMtu)
        assertEquals(example, next.restoreAgentBackup(example.agentBackup(patch.keys)))
    }

    @Test fun rollbackCannotRestoreAgentAuthority() {
        val before = example.agentBackup(setOf("selection", "mode", "apps", "strictRoute", "remoteMcp", "exit"))
        assertFalse(before.toString().contains("sample-"))
        val revoked = example.copy(remoteMcp = RemoteMcpSettings())
        assertEquals(revoked, revoked.copy(selectedProfileId = 12, strictRoute = false).restoreAgentBackup(before))
    }

    @Test fun snapshotRetentionAndRuntimeOnlyJournalAreSeparate() {
        val store = AgentAuditStore(temp.root)
        repeat(25) {
            store.save("agent/mode/set", "control", AgentSnapshot(example.agentBackup(setOf("mode"))))
        }
        assertEquals(20, store.list("control").size)
        val oldest = store.list("control").last().snapshotId
        val snapshot = AgentSnapshot(ruleId = 1, rules = listOf(RoutingRuleEntity(id = 1, name = "test rule")))
        val id = store.save("agent/rollback/apply", "control", snapshot, keep = oldest)
        assertEquals(20, store.list("control").size)
        assertEquals(snapshot, store.load(id, "control"))
        assertNotNull(store.load(oldest, "control"))
        repeat(32) { store.record(AgentAction("agent/diag/closeConnection", "control", true)) }
        assertEquals(32, store.audit().size)
        assertEquals(20, store.list("control").size)
        assertFalse(temp.root.resolve("agent-audit.jsonl").readText().contains("test rule"))
    }

    @Test fun adminSnapshotsDoNotBroadenControlLease() {
        val store = AgentAuditStore(temp.root)
        val id = store.save("agent/subscription/refresh", "admin", AgentSnapshot(adminOnly = true))
        assertTrue(store.list("control").isEmpty())
        assertTrue(runCatching { store.load(id, "control") }.isFailure)
        assertTrue(runCatching { store.load("../bogus", "admin") }.isFailure)
        assertTrue(store.load(id, "device").adminOnly)
        assertTrue(runCatching { AgentAction("agent/core/reload?token", "admin", true) }.isFailure)
    }

    @Test fun clientTokenIsOnlyInAuthorizationHeader() {
        val secrets = fake('a')
        val status = AgentStatus(domain = "test.invalid.")
        val cfg = RemoteMcpSettings(local = true, funnel = true, tailnet = true)
        val url = agentClientValue("url", "funnel", cfg, status, secrets)
        assertTrue(url.endsWith("/mcp/" + secrets.funnelPathSlug))
        assertFalse(url.contains('?'))
        assertFalse(url.contains(secrets.bearerToken))
        val config = Json.parseToJsonElement(agentClientValue("config", "funnel", cfg, status, secrets))
            .jsonObject.getValue("mcpServers").jsonObject.getValue("hacbox").jsonObject
        assertEquals(url, config.getValue("url").jsonPrimitive.content)
        assertEquals("Bearer " + secrets.bearerToken, config.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content)
        assertTrue(agentClientValue("url", "local", cfg, status, secrets).endsWith(":19890/mcp"))
        assertTrue(agentClientValue("url", "tailnet", cfg, status, secrets).endsWith(".invalid/mcp"))
    }

    @Test fun labelsAndRuleParamsAreValidated() {
        for (input in listOf("subscription://dummy", "bearer example", "secret: example", fake('b').bearerToken, fake('c').funnelPathSlug)) {
            assertEquals("[redacted]", agentLabel(input))
        }
        val p = AgentParams(scope = "control", matchType = "port", value = "443", outbound = "direct")
        assertEquals("443", p.rule(0, "default", 0).ports)
        assertEquals(RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID, p.rule(3, "default", 1).profileId)
        for (bad in listOf("", "x", "0", "443,80", "443\n80")) assertTrue(runCatching { p.copy(value = bad).rule(0, "default", 0) }.isFailure)
    }

    @Test fun humanLabelsAndDomainRulesKeepTheirStructure() {
        for (value in listOf("HongKong-Premium-IPLC-Streaming-01", "geosite-category-games-cn-extras", "Example@2.5Gbps")) {
            assertEquals(value, agentLabel(value))
        }
        for (value in listOf("name@example.test", "tskey-example", "hb_mcp_example", "a".repeat(32), "x".repeat(40))) {
            assertEquals("[redacted]", agentLabel(value))
        }
        val domains = List(12) { "service$it.example.test" }
        val tags = List(12) { "geosite-category-games-cn-extras-$it" }
        val apps = List(12) { "org.example.client$it" }
        val view = RoutingRuleEntity(
            id = 7, name = "Example", domains = domains.joinToString(", "),
            domainSuffixes = "*.example.test;https://hidden.invalid;.example.test",
            domainKeywords = "one\ntwo", ruleSets = tags.joinToString("\n"),
            packages = apps.joinToString(","), ipCidrs = "192.0.2.0/24, 2001:db8::/32",
            ports = "443, 8443", network = "tcp",
        ).agentRuleView()
        fun values(key: String) = view.getValue(key).jsonArray.map { it.jsonPrimitive.content }
        assertEquals(domains, values("domains"))
        assertEquals(tags, values("ruleSets"))
        assertEquals(apps, values("packages"))
        assertEquals(apps, values("processNames"))
        assertEquals(listOf("*.example.test", "[redacted]", ".example.test"), values("domainSuffixes"))
        assertEquals(listOf("one", "two"), values("domainKeywords"))
        assertEquals(listOf("192.0.2.0/24", "2001:db8::/32"), values("ipCidrs"))
        assertEquals(listOf("443", "8443"), values("ports"))
        assertEquals("tcp", view.getValue("network").jsonPrimitive.content)
        assertFalse(view.toString().contains("hidden"))
    }

    @Test fun onlySafeDnsResolversAreReadableAndRemainReadOnly() {
        for (value in listOf(
            "local", "192.0.2.1", "2001:db8::1", "https://resolver.example.test/dns-query",
            "tls://[2001:db8::1]:853", "quic://resolver.example.test", "udp://192.0.2.1:53",
            "tcp://resolver.example.test", "dhcp://auto", "h3://resolver.example.test/dns-query",
            "https://example.test/",
        )) assertEquals(value, agentDns(value))
        for (value in listOf(
            "http://resolver.example.test", "tls://user@resolver.example.test", "udp://example.test:0",
            "https://example.test:65536", "https://example.test:", "https://example.test/dns-query?key=x",
            "https://example.test/path", "https://example.test#fragment", "https://example.test/%64ns-query",
            "https://hb_mcp_hidden.example.test", "tls://[fe80::1%25hidden]", "tcp://example.test/dns-query",
            "https://resolver.example.test?", "https://resolver.example.test#", "001.2.3.4",
        )) assertEquals(value, "[redacted]", agentDns(value))
        val settings = example.copy(remoteDns = "tls://example.test", directDns = "https://hidden.invalid/private")
        val view = settings.agentSettingsView()
        assertEquals("tls://example.test", view.getValue("remoteDns").jsonPrimitive.content)
        assertEquals("[redacted]", view.getValue("directDns").jsonPrimitive.content)
        assertFalse(view.toString().contains("hidden"))
        for (key in listOf("remoteDns", "directDns")) {
            assertTrue(runCatching { settings.patchAgentSettings(buildJsonObject { put(key, "local") }) }.isFailure)
            assertTrue(settings.agentBackup(setOf(key)).isEmpty())
        }
    }

    @Test fun bridgeErrorsUseOnlyKnownCodesAndNeverExceptionDetails() {
        fun code(block: () -> Unit): String {
            val failure = runCatching { block() }.exceptionOrNull() as Exception
            val wire = Json.parseToJsonElement(agentErrorJson(failure)).jsonObject
            assertEquals(setOf("_agentError"), wire.keys)
            return wire.getValue("_agentError").jsonPrimitive.content
        }
        assertEquals("invalid_parameters", code { require(false) { "private" } })
        assertEquals("operation_failed", code { error("private") })
        assertEquals("config_rejected", code { Result.failure<String>(Exception("private")).checkedAgentConfig() })
        assertEquals("permission_denied", code { requireAgentPermission(false) })
        assertEquals("core_stopped", code { throw AgentFailure(AgentError.CORE_STOPPED) })
        assertEquals("port_conflict", code {
            example.patchAgentSettings(buildJsonObject { put("mixedPort", example.remoteMcp.localPort) })
        })
        assertEquals("ambiguous_name", code { listOf("Example", "example").byAgentName("EXAMPLE") { it } })
        assertEquals("invalid_parameters", code { listOf("Other").byAgentName("Example") { it } })
        assertEquals("Example", listOf("Example").byAgentName("EXAMPLE") { it })
    }

    @Test fun ruleMutationsCannotAddressOtherProfilesOrSubscriptions() {
        val global = RoutingRuleEntity(id = 1, name = "Global", profileId = "one")
        val other = global.copy(id = 2, profileId = "two")
        val imported = global.copy(id = 3, originGroupId = 12)
        val rows = listOf(global, other, imported)
        assertEquals(global, rows.agentRuleInScope("1", 0, "one"))
        assertEquals(imported, rows.agentRuleInScope("3", 12, RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID))
        assertTrue(runCatching { rows.agentRuleInScope("2", 0, "one") }.isFailure)
        assertTrue(runCatching { rows.agentRuleInScope("3", 0, "one") }.isFailure)
        assertTrue(runCatching { rows.agentRuleInScope("3", 13, RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID) }.isFailure)
        assertTrue(runCatching { rows.agentRuleInScope("1", 12, "one") }.isFailure)
    }

    @Test fun occupiedLoopbackPortIsRejectedBeforeSavingOrReloading() = runBlocking {
        var current = example
        var reloads = 0
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { busy ->
            val failure = runCatching {
                changeMcpSettings(
                    transform = { it.copy(localPort = busy.localPort) },
                    persist = { current = it(current) },
                    reload = { reloads++ },
                )
            }.exceptionOrNull()
            assertEquals(AgentError.PORT_CONFLICT, (failure as AgentFailure).code)
        }
        assertEquals(example, current)
        assertEquals(0, reloads)
    }

    @Test fun bindRaceRestoresOldPortWhileRevocationStaysRevoked() = runBlocking {
        val port = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
        val initial = example.copy(remoteMcp = example.remoteMcp.copy(tailnet = true))
        var current = initial
        val attempts = mutableListOf<Int>()
        val preserved = mutableListOf<Boolean>()
        assertTrue(runCatching {
            changeMcpSettings(
                transform = { it.copy(localPort = port) },
                persist = { current = it(current) },
                reload = { preserve ->
                    preserved.add(preserve)
                    assertTrue(current.remoteMcp.tailnet)
                    attempts.add(current.remoteMcp.localPort)
                    if (attempts.size == 1) {
                        current = current.copy(tunMtu = 1400)
                        error("bind failed")
                    }
                },
            )
        }.isFailure)
        assertEquals(listOf(port, example.remoteMcp.localPort), attempts)
        assertEquals(listOf(true, false), preserved)
        assertEquals(initial.copy(tunMtu = 1400), current)
        assertTrue(runCatching {
            changeMcpSettings(
                transform = { it.copy(permission = "readonly", writeLeaseUntilMs = 0) },
                persist = { current = it(current) },
                reload = { preserve -> preserved.add(preserve); error("reload failed") },
            )
        }.isFailure)
        assertEquals(listOf(true, false, false), preserved)
        assertEquals("readonly", current.remoteMcp.permission)
        assertEquals(0, current.remoteMcp.writeLeaseUntilMs)
    }

    @Test fun effectiveOverridesAndBothEditorsRejectTheMcpPort() {
        val settings = example.copy(remoteMcp = example.remoteMcp.copy(localPort = 27112))
        val config = """{"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":27112}]}"""
        assertNotNull(ExternalControllerSettings.validateCandidateConfig(settings, config))
        assertNull(ExternalControllerSettings.validateCandidateConfig(settings.copy(remoteMcp = RemoteMcpSettings()), config))
        assertNotNull(ExternalControllerSettings.effectiveSettingsConflictError(
            "", false, 27112, false, settings.externalController, settings.remoteMcp.loopbackPort,
        ))
        assertNotNull(ExternalControllerSettings.effectiveSettingsConflictError(
            "", false, 1080, false, settings.externalController.copy(enabled = true, port = 27112), settings.remoteMcp.loopbackPort,
        ))
    }

    @Test fun narrowSnapshotsCannotReplaceUnrelatedRowsOrOverrideText() {
        assertTrue(runCatching { AgentSnapshot(policies = emptyList()) }.isFailure)
        assertTrue(runCatching { AgentSnapshot(rules = emptyList()) }.isFailure)
        assertTrue(runCatching { AgentSnapshot(settings = example.agentBackup(setOf("override"))) }.isFailure)
        assertTrue(runCatching { AgentSnapshot(ruleId = 3, rules = listOf(RoutingRuleEntity(id = 4, name = "other"))) }.isFailure)
    }

    @Test fun ruleSetBackupRestoresBothExistingAndMissingFiles() {
        val noBackup = temp.newFolder("no-backup")
        val dir = temp.newFolder("rules")
        val data = dir.resolve("sample.srs")
        data.writeText("previous")
        val store = AgentAuditStore(noBackup)
        val before = AgentSnapshot(tags = listOf("sample"), adminOnly = true)
        val id = store.save("agent/ruleset/update", "admin", before, dir)
        data.delete()
        dir.resolve("sample.json").writeText("new")
        store.restoreFiles(id, store.load(id, "admin"), dir)
        assertEquals("previous", data.readText())
        assertFalse(dir.resolve("sample.json").exists())
    }

    @Test fun appProxyListsRemainDistinct() {
        val p = AgentParams(scope = "control", action = "add", app = "org.example.client", mode = "proxy")
        val next = example.agentApps(p)
        assertTrue(next.perAppBypassPackages.isEmpty())
        assertEquals(setOf(p.app), next.perAppProxyPackages)
        val active = next.agentApps(p.copy(action = "mode-set", mode = "whitelist"))
        assertEquals(setOf(p.app), active.perAppPackages)
        assertEquals(example, active.restoreAgentBackup(example.agentBackup(setOf("apps"))))
        assertTrue(runCatching { example.agentApps(p.copy(app = "bad package")) }.isFailure)
    }
}
