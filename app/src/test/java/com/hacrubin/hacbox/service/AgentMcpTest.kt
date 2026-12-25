package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.NativeApiSettings
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.repo.effectiveOverrideCandidate
import com.hacrubin.hacbox.data.repo.renamePolicyTarget
import com.hacrubin.hacbox.data.repo.renamePolicyRef
import com.hacrubin.hacbox.data.repo.rewriteOverrideTargets
import com.hacrubin.hacbox.data.sync.publishableRuleSetTags
import com.hacrubin.hacbox.data.sync.CloudSyncMapper
import com.hacrubin.hacbox.data.sync.sameRuleSetSource
import com.hacrubin.hacbox.ui.screens.McpHeroState
import com.hacrubin.hacbox.ui.screens.agentClientValue
import com.hacrubin.hacbox.ui.screens.mcpHeroState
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
    @Test fun sourceUrisRejectInvalidSyntaxWithoutEchoingInput() {
        for (url in listOf("https://example.test/bad path", "https://example.test:65536", "file://example.test")) {
            val failure = runCatching { requireAgentSourceUrl(url) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("""{"_agentError":"invalid_parameters"}""", agentErrorJson(failure as Exception))
        }
        requireAgentSourceUrl("http://127.0.0.1:8080/source")
        requireAgentSourceUrl("https://example.test/source")
    }

    @Test fun overridePatchErrorsMapInvalidParamsVsCorruptStore() {
        val emptyPatchErr = runCatching {
            patchAgentOverride("""{"enabled":true}""", JsonObject(emptyMap()), false) { _, _, _ ->
                throw Exception("invalid remote configuration")
            }
        }.exceptionOrNull()
        assertEquals("""{"_agentError":"invalid_parameters"}""", agentErrorJson(emptyPatchErr as Exception))

        val corruptStoreErr = runCatching {
            patchAgentOverride("not-json", buildJsonObject { put("enabled", true) }, false) { _, _, _ ->
                throw Exception("invalid remote configuration")
            }
        }.exceptionOrNull()
        assertEquals("""{"_agentError":"operation_failed"}""", agentErrorJson(corruptStoreErr as Exception))
    }

    @Test fun regexCommasDoNotHideNodeTargets() {
        val rule = "DOMAIN-REGEX,^[a-z]{2,4}\\.example\\.test$,node:7,no-resolve"
        val root = buildJsonObject { putJsonArray("appendRules") { add(rule) } }
        val next = rewriteOverrideTargets(root) { if (it == 7L) "node:8" else null }
        assertEquals(rule.replace("node:7", "node:8"), next.getValue("appendRules").jsonArray.single().jsonPrimitive.content)
    }

    @Test fun policyRenameIsScopedToTheOwningGraph() {
        val cfg = com.hacrubin.hacbox.data.model.ProxyConfig(
            detourRef = "pg:demo", chainHops = listOf("node:4", "pg:demo", "pg:demo2"),
        )
        val owned = setOf(2L, 3L)
        val global = cfg.renamePolicyTarget(1L, owned, 0L, "demo", "next")
        assertEquals("pg:next", global.detourRef)
        assertEquals(listOf("node:4", "pg:next", "pg:demo2"), global.chainHops)
        assertSame(cfg, cfg.renamePolicyTarget(2L, owned, 0L, "demo", "next"))
        assertSame(cfg, cfg.renamePolicyTarget(3L, owned, 2L, "demo", "next"))
        assertEquals(global, cfg.renamePolicyTarget(2L, owned, 2L, "demo", "next"))
        assertEquals("proxy", renamePolicyRef("proxy", "proxy", "next"))
        assertEquals("node:4", renamePolicyRef("node:4", "node:4", "next"))
    }

    @Test fun partialRefreshSkipsStaleSuccessesAndFailuresButAtomicRefreshRejects() {
        val old = listOf("keep", "edited", "deleted", "renamed").associateWith {
            com.hacrubin.hacbox.data.db.CustomRuleSetEntity(it, url = "https://example.test/$it")
        }
        val live = old.toMutableMap().apply {
            remove("deleted")
            this["edited"] = getValue("edited").copy(url = "https://example.test/next")
            this["renamed"] = getValue("renamed").copy(name = "new")
        }
        assertEquals(setOf("keep"), publishableRuleSetTags(old.keys, old, live, true))
        assertTrue(publishableRuleSetTags(old.keys - "keep", old, live, true).isEmpty())
        assertTrue(runCatching { publishableRuleSetTags(old.keys, old, live, false) }.isFailure)
        assertEquals(setOf("keep"), publishableRuleSetTags(setOf("keep"), old, live, false))
    }

    @Test fun lateRuleSetDownloadsCheckSourceOnly() {
        val entry = com.hacrubin.hacbox.data.db.CustomRuleSetEntity("demo", url = "https://example.test/rules")
        assertTrue(sameRuleSetSource(entry, entry.copy(lastUpdatedMs = 42, fileSizeBytes = 1234)))
        assertFalse(sameRuleSetSource(entry, null))
        assertFalse(sameRuleSetSource(null, entry))
        assertFalse(sameRuleSetSource(entry, entry.copy(url = "https://example.test/other")))
        assertFalse(sameRuleSetSource(entry, entry.copy(format = "source")))
    }

    @Test fun dormantOverrideDoesNotBlockCandidateOrEraseSavedText() {
        val saved = AppSettings().copy(policyGroupsEnabled = false, overrideJson = "{")
        assertEquals("", saved.effectiveOverrideCandidate().overrideJson)
        assertNull(ExternalControllerSettings.validateCandidateConfig(saved.effectiveOverrideCandidate(), null))
        val enabled = saved.copy(policyGroupsEnabled = true)
        assertNotNull(ExternalControllerSettings.validateCandidateConfig(enabled.effectiveOverrideCandidate(), null))
        assertEquals("{", saved.overrideJson)
    }

    @Test fun actionPayloadsAndRuleEditingPreserveIdentityAndScope() {
        val chain = Json.decodeFromString<AgentParams>(
            """{"scope":"control","groupId":3,"hops":["pg:demo","node:42"],"dryRun":true}""",
        )
        assertEquals(listOf("pg:demo", "node:42"), chain.hops)
        assertTrue(chain.dryRun)
        val old = RoutingRuleEntity(12, "demo", false, 7, domains = "example.test", originGroupId = 3, profileId = "local")
        val edit = AgentParams("control", name = "updated", enabled = true)
        assertEquals(old.copy(name = "updated", enabled = true), edit.editRule(old))
        val changed = edit.copy(matchType = "domain-suffix", value = "example.com", outbound = "direct").editRule(old)
        assertEquals(12L, changed.id)
        assertEquals(7, changed.orderIndex)
        assertEquals("local", changed.profileId)
        assertEquals(3L, changed.originGroupId)
        assertTrue(changed.domains.isEmpty())
        assertEquals("example.com", changed.domainSuffixes)
        assertTrue(runCatching { edit.copy(outbound = "unknown").editRule(old) }.isFailure)
    }

    @Test fun policyPatchDoesNotResetMembershipOrMoveOrigin() {
        val old = com.hacrubin.hacbox.data.model.PolicyGroupDto(
            id = 8, tag = "demo", memberRefs = listOf("node:42"), originGroupId = 3, includeRegex = "example",
        )
        val patch = AgentParams("control", tag = "demo", hidden = true)
        assertEquals(old.copy(hidden = true), patch.policy(old))
        assertTrue(runCatching { patch.copy(originGroupId = 0).policy(old) }.isFailure)
        assertTrue(runCatching { patch.copy(memberRefs = listOf("pg:demo")).policy(old) }.isFailure)
        assertTrue(runCatching { patch.copy(type = "unsupported").policy(old) }.isFailure)
        assertTrue(
            runCatching {
                AgentParams("control", tag = "empty").policy(com.hacrubin.hacbox.data.model.PolicyGroupDto())
            }.isFailure,
        )
        assertEquals(
            listOf("direct"),
            AgentParams("control", tag = "direct-only", memberRefs = listOf("direct"))
                .policy(com.hacrubin.hacbox.data.model.PolicyGroupDto())
                .memberRefs,
        )
    }

    @Test fun policyMemberAliasesAreCanonicalButRuleOnlyProxyIsRejected() {
        val old = com.hacrubin.hacbox.data.model.PolicyGroupDto()
        fun save(vararg refs: String) = AgentParams("control", tag = "Pool", memberRefs = refs.toList()).policy(old)
        assertEquals(listOf("direct", "block", "pg:PROXY", "pg:Proxy"),
            save("DIRECT", "direct", "Reject", "BLOCK", "pg:PROXY", "pg:Proxy").memberRefs)
        for (invalid in listOf("proxy", "PROXY", "  ")) {
            assertTrue(runCatching { save(invalid) }.isFailure)
        }
    }

    @Test fun historyTotalsAreNotDoubleCountedAndRanksAreBounded() {
        val p = AgentParams("readonly", period = "week", tab = "domains", limit = 1)
        val apps = listOf(com.hacrubin.hacbox.data.db.AppTrafficDailyEntity("day", "demo", 2, 3, 4, 5))
        val rows = listOf(
            com.hacrubin.hacbox.data.db.DomainTrafficDailyEntity("day", "example.test", 1),
            com.hacrubin.hacbox.data.db.DomainTrafficDailyEntity("day", "example.com", 2),
            com.hacrubin.hacbox.data.db.DomainTrafficDailyEntity("prior", "example.com", 3),
        )
        val view = agentTrafficView(p, apps, rows, emptyList())
        assertEquals(14L, view.getValue("totalBytes").jsonPrimitive.long)
        val item = view.getValue("items").jsonArray.single().jsonObject
        assertEquals(5L, item.getValue("totalBytes").jsonPrimitive.long)
        assertEquals("example.com", item.getValue("name").jsonPrimitive.content)
        assertEquals(7L, agentTrafficDays(p.period))
        assertTrue(runCatching { agentTrafficDays("invalid") }.isFailure)
        assertTrue(runCatching { agentTrafficView(p.copy(limit = 51), apps, rows, emptyList()) }.isFailure)
    }

    @Test fun graphAndOverrideSnapshotsRetainTheirAuthorityAndRoutingProfiles() {
        val store = AgentAuditStore(temp.root)
        val snapshot = AgentSnapshot(
            graph = true, groups = emptyList(), nodes = emptyList(), policies = emptyList(), rules = emptyList(),
            profiles = listOf(com.hacrubin.hacbox.data.db.RoutingProfileEntity("demo", "demo")),
        )
        val id = store.save("agent/routing/profileCreate", "control", snapshot)
        assertEquals(snapshot, store.load(id, "control"))
        val raw = AgentSnapshot(example.agentBackup(setOf("override")), adminOnly = true, overrideEdit = true)
        assertTrue(runCatching { store.save("agent/override/set", "control", raw) }.isFailure)
        val admin = store.save("agent/override/set", "admin", raw)
        assertTrue(runCatching { store.load(admin, "control") }.isFailure)
    }

    @Test
    fun policyVisibilityAndDryRunRequireReachableLeaves() {
        val child = com.hacrubin.hacbox.data.model.OutboundGroupSnapshot(tag = "Child",
            all = listOf("node_2"), selected = "node_2", resolved = "node_2", chain = listOf("node_2"))
        val parent = child.copy(tag = "Parent", all = listOf("Child", "direct"))
        val row = agentPolicyRow(child, hidden = true)
        assertTrue(row.getValue("hidden").jsonPrimitive.boolean)
        assertEquals("node_2", row.getValue("resolved").jsonPrimitive.content)
        assertTrue(hasProbeTarget(listOf(child, parent), "Parent"))
        assertFalse(hasProbeTarget(listOf(child), "unknown"))
        assertFalse(hasProbeTarget(listOf(parent, child.copy(all = listOf("Parent", "block"))), "Parent"))
        assertFalse(hasProbeTarget(listOf(parent.copy(all = listOf("direct"))), "Parent"))
    }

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
        store.clearAudit()
        assertTrue(store.audit().isEmpty())
        assertEquals(20, store.list("control").size)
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
        for (value in listOf(
            "HongKong-Premium-IPLC-Streaming-01",
            "geosite-category-games-cn-extras",
            "Example@2.5Gbps",
            "香港 01 @IPLC",
            "日本 @1.5x",
            "香港 倍率=2x",
            "geosite-apple@cn",
        )) {
            assertEquals(value, agentLabel(value))
        }
        assertEquals("geosite-apple@cn", ruleSetLabel("geosite-apple@cn"))
        for (value in listOf(
            "name@example.test",
            "user:pass@proxy.local",
            "token=secret123",
            "auth=shortdemo",
            "passwd=sample",
            "a=1&b=2",
            "SGVsbG8gd29ybGQgMTIzNA==",
            "tskey-example",
            "hb_mcp_example",
            "a".repeat(32),
            "x".repeat(40),
        )) {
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

    @Test fun onlySafeDnsResolversAreReadableAndWritable() {
        for (value in listOf(
            "local", "192.0.2.1", "2001:db8::1", "https://resolver.example.test/dns-query",
            "tls://[2001:db8::1]:853", "quic://resolver.example.test", "udp://192.0.2.1:53",
            "tcp://resolver.example.test", "h3://resolver.example.test/dns-query",
            "https://example.test/",
        )) assertEquals(value, agentDns(value))
        for (value in listOf(
            "dhcp://auto", "http://resolver.example.test", "tls://user@resolver.example.test", "udp://example.test:0",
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
        // Safe DNS URLs can be written and rolled back (including restoring a user's pre-existing custom URL).
        val patch = buildJsonObject {
            put("remoteDns", "https://8.8.8.8/dns-query")
            put("directDns", "https://223.5.5.5/dns-query")
        }
        val updated = settings.patchAgentSettings(patch)
        assertEquals("https://8.8.8.8/dns-query", updated.remoteDns)
        assertEquals("https://223.5.5.5/dns-query", updated.directDns)
        assertEquals(settings, updated.restoreAgentBackup(settings.agentBackup(patch.keys)))
        // Custom-path DoH URLs (NextDNS / Control D / AliDNS) are writable via MCP while still redacted on read.
        for (customDoh in listOf("https://dns.nextdns.io/a1b2c3", "https://freedns.controld.com/p2", "https://dns.alidns.com/resolve")) {
            assertEquals("[redacted]", agentDns(customDoh))
            val customUpdated = settings.patchAgentSettings(buildJsonObject { put("remoteDns", customDoh) })
            assertEquals(customDoh, customUpdated.remoteDns)
            assertEquals("[redacted]", customUpdated.agentSettingsView().getValue("remoteDns").jsonPrimitive.content)
        }
        // Unsafe or empty DNS URLs remain strictly rejected.
        for (bad in listOf("", "   ", "https://user:pw@resolver.example.test", "https://example.test/dns-query?k=v", "https://example.test/../secret", "http://1.1.1.1", "tcp://example.test/resolve")) {
            assertTrue(runCatching { settings.patchAgentSettings(buildJsonObject { put("remoteDns", bad) }) }.isFailure)
            assertTrue(runCatching { settings.patchAgentSettings(buildJsonObject { put("directDns", bad) }) }.isFailure)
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

    @Test fun extendedNetworkTunAndTailscaleSettingsPatchAndRollback() {
        val patch = buildJsonObject {
            put("allowLan", true)
            put("appendHttpProxy", true)
            put("tunIpv6Enabled", false)
            put("allowBypassVpn", true)
            put("bypassLanCidrs", "10.0.0.0/8, 192.168.0.0/16, fe80::/10")
            put("tunInet4Address", "172.20.0.1/30")
            put("tunInet6Address", "fd00:1234::1/126")
            put("localDnsDomainSuffixes", ".office.example.test, CORP.LOCAL, office.example.test")
            put("ruleSetSource", "GITHUB_FIRST")
            put("tailscaleDetourMode", "PROXY")
            put("tailscaleAcceptRoutes", true)
            put("tailscaleExitNodeAllowLanAccess", true)
        }
        val next = example.patchAgentSettings(patch)
        assertTrue(next.allowLan)
        assertTrue(next.appendHttpProxy)
        assertFalse(next.tunIpv6Enabled)
        assertTrue(next.allowBypassVpn)
        assertEquals("10.0.0.0/8, 192.168.0.0/16, fe80::/10", next.bypassLanCidrs)
        assertEquals("172.20.0.1/30", next.tunInet4Address)
        assertEquals("fd00:1234::1/126", next.tunInet6Address)
        assertEquals("office.example.test, corp.local", next.localDnsDomainSuffixes)
        assertEquals(RuleSetSource.GITHUB_FIRST, next.ruleSetSource)
        assertEquals("PROXY", next.tailscale.detourMode)
        assertTrue(next.tailscale.acceptRoutes)
        assertTrue(next.tailscale.exitNodeAllowLanAccess)
        // Sensitive Tailscale fields must stay untouched and absent from MCP view.
        assertEquals("sample-auth", next.tailscale.authKey)
        assertFalse(next.agentSettingsView().toString().contains("sample-auth"))
        assertFalse(next.agentSettingsView().containsKey("tailscaleAuthKey"))
        assertFalse(next.agentSettingsView().containsKey("tailscaleEnabled"))
        // Rollback must restore every changed field, including safe Tailscale fields.
        assertEquals(example, next.restoreAgentBackup(example.agentBackup(patch.keys)))
        // Clearing list fields to empty string works cleanly.
        val cleared = next.patchAgentSettings(buildJsonObject {
            put("localDnsDomainSuffixes", "")
            put("bypassLanCidrs", "")
        })
        assertEquals("", cleared.localDnsDomainSuffixes)
        assertEquals("", cleared.bypassLanCidrs)
        // Invalid values are strictly rejected.
        for (bad in listOf(
            buildJsonObject { put("localDnsDomainSuffixes", "https://evil.invalid/a") },
            buildJsonObject { put("localDnsDomainSuffixes", "bad domain") },
            buildJsonObject { put("bypassLanCidrs", "999.999.999.999/99") },
            buildJsonObject { put("tunInet4Address", "127.0.0.1/30") },
            buildJsonObject { put("tunInet6Address", "::1/126") },
            buildJsonObject { put("tailscaleDetourMode", "INVALID") },
            buildJsonObject { put("ruleSetSource", "UNKNOWN") },
            buildJsonObject { put("tunIpv6Enabled", false); put("ipv6Mode", "ONLY") },
        )) {
            assertTrue(runCatching { example.patchAgentSettings(bad) }.isFailure)
        }
        // Enabling IPv6-only while TUN IPv6 is disabled (or disabling TUN IPv6 while IPv6-only) must fail closed.
        val ipv6Only = example.patchAgentSettings(buildJsonObject { put("tunIpv6Enabled", true); put("ipv6Mode", "ONLY") })
        assertEquals(Ipv6Mode.ONLY, ipv6Only.ipv6Mode)
        val disableTunOnOnly = runCatching {
            ipv6Only.patchAgentSettings(buildJsonObject { put("tunIpv6Enabled", false) })
        }.exceptionOrNull() as Exception
        assertEquals("invalid_parameters", Json.parseToJsonElement(agentErrorJson(disableTunOnOnly)).jsonObject.getValue("_agentError").jsonPrimitive.content)
        val enableOnlyOnDisabledTun = runCatching {
            example.copy(tunIpv6Enabled = false).patchAgentSettings(buildJsonObject { put("ipv6Mode", "ONLY") })
        }.exceptionOrNull() as Exception
        assertEquals("invalid_parameters", Json.parseToJsonElement(agentErrorJson(enableOnlyOnDisabledTun)).jsonObject.getValue("_agentError").jsonPrimitive.content)
    }

    @Test fun invalidCidrRuleReturnsInvalidParametersWithoutDnsLookup() {
        val base = AgentParams(scope = "control", matchType = "cidr", outbound = "direct")
        for (valid in listOf("0.0.0.0/0", "10.0.0.0/8", "192.0.2.1/32", "::/0", "2001:db8::/32", "::ffff:192.0.2.1/128")) {
            assertEquals(valid, base.copy(value = valid).rule(0, "default", 0).ipCidrs)
        }
        for (bad in listOf(
            "999.999.999.999/99", "10.0.0.1/33", "10.0.0.1/-1", "10.0.0.1/+8",
            "2001:db8:::1/64", "2001:db8::1/129", "example.invalid/24", "10.0.0.1", "fe80::1%eth0/64",
        )) {
            val ex = runCatching { base.copy(value = bad).rule(0, "default", 0) }.exceptionOrNull() as Exception
            val wire = Json.parseToJsonElement(agentErrorJson(ex)).jsonObject
            assertEquals("invalid_parameters", wire.getValue("_agentError").jsonPrimitive.content)
        }
    }

    @Test fun ruleOrderSnapshotRoundTripsWithoutAdminScope() {
        val store = AgentAuditStore(temp.root)
        val snap = AgentSnapshot(ruleOrders = listOf(AgentRuleOrder(1L, 0), AgentRuleOrder(2L, 1)))
        val id = store.save("agent/routing/ruleMove", "control", snap)
        assertEquals(snap, store.load(id, "control"))
    }

    @Test fun ruleSetSnapshotPreservesAndRestoresSourceStamp() {
        val store = AgentAuditStore(temp.root)
        val ruleDir = File(temp.root, "rulesets").apply { mkdirs() }
        val jsonFile = File(ruleDir, "custom-a.json").apply { writeText("""{"version":2,"rules":[]}""") }
        val srcFile = File(ruleDir, "custom-a.src").apply { writeText("REMOTE_URL\nsource\nhttps://example.test/a.json") }
        val snap = AgentSnapshot(tags = listOf("custom-a"), adminOnly = true)
        val id = store.save("agent/ruleset/update", "admin", snap, ruleDir)

        jsonFile.writeText("""{"version":2,"rules":[{"domain":["changed.test"]}]}""")
        srcFile.writeText("REMOTE_URL\nsource\nhttps://example.test/b.json")

        store.restoreFiles(id, snap, ruleDir)
        assertEquals("""{"version":2,"rules":[]}""", jsonFile.readText())
        assertEquals("REMOTE_URL\nsource\nhttps://example.test/a.json", srcFile.readText())
    }

    @Test fun auditVersionBumpsAndClearAuditFailsOnUndeletableJournal() {
        val store = AgentAuditStore(temp.root)
        val v0 = AgentAuditStore.versionFlow.value
        store.record(AgentAction("agent/diag/closeConnection", "control", true))
        val v1 = AgentAuditStore.versionFlow.value
        assertTrue(v1 > v0)

        store.clearAudit()
        val v2 = AgentAuditStore.versionFlow.value
        assertTrue(v2 > v1)
        assertTrue(store.audit().isEmpty())

        // Non-empty directory at journal path cannot be removed by File.delete(); must throw instead of silently succeeding.
        val blockerDir = temp.root.resolve("agent-audit.jsonl").apply { mkdirs() }
        blockerDir.resolve("nested").writeText("keep")
        assertTrue(runCatching { store.clearAudit() }.isFailure)
        blockerDir.deleteRecursively()
    }

    @Test
    fun stoppedOrFailedMcpCannotPublishPollsFromAnOlderListener() {
        val store = McpStatusStore()
        val ready = AgentStatus(local = "ready")
        store.refresh { error("stopped") }
        store.configured()
        store.refresh { ready }
        assertEquals(ready, store.flow.value)
        store.refresh {
            store.reset()
            store.configured()
            store.refresh { AgentStatus(tailnet = "ready") }
            ready
        }
        assertEquals("off", store.flow.value?.local)
        assertEquals("ready", store.flow.value?.tailnet)
        store.refresh {
            store.reset(failed = true)
            ready
        }
        assertEquals(AgentStatus(), store.flow.value)
        store.refresh { error("failed rebind should not poll") }
        store.reset()
        assertNull(store.flow.value)
    }

    @Test
    fun latestMcpPollWinsEvenWhenAReadFinishesOutOfOrder() {
        val store = McpStatusStore()
        store.configured()
        store.refresh {
            store.refresh { AgentStatus(requests = 42L) }
            AgentStatus(requests = 41L)
        }
        assertEquals(42L, store.flow.value?.requests)
    }

    @Test
    fun mcpStartHappensAfterConfigurationUnlockAndOnlyForChangedLiveGenerations() = runBlocking {
        val configuration = kotlinx.coroutines.sync.Mutex()
        var generation = 0L
        val starts = mutableListOf<Long>()
        suspend fun publish(next: Long) {
            configuration.publishCoreSnapshot({ generation }, {
                assertTrue(configuration.tryLock())
                configuration.unlock()
                starts.add(generation)
            }) {
                assertTrue(configuration.isLocked)
                generation = next
            }
        }
        publish(1L)
        publish(1L) // rejected reload
        publish(3L) // restored last-good configuration in a new core
        publish(0L)
        publish(4L)
        assertEquals(listOf(1L, 3L, 4L), starts)
    }

    @Test
    fun heroDistinguishesInitialLoadRebindingAndFailureFromReady() {
        val options = RemoteMcpSettings(local = true)
        val live = AgentStatus(local = "ready")
        assertEquals(McpHeroState.OFF, mcpHeroState(RemoteMcpSettings(), true, live, false))
        assertEquals(McpHeroState.IDLE, mcpHeroState(options, false, live, false))
        assertEquals(McpHeroState.WAITING, mcpHeroState(options, true, null, false))
        assertEquals(McpHeroState.WAITING, mcpHeroState(options, true, live, true))
        assertEquals(McpHeroState.READY, mcpHeroState(options, true, live, false))
        assertEquals(McpHeroState.FAILED, mcpHeroState(options, true, AgentStatus(tailnet = "ready"), false))
        assertEquals(McpHeroState.FAILED, mcpHeroState(options, true, AgentStatus(local = "error"), false))
    }
}
