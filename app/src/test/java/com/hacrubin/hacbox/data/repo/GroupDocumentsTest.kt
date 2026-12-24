package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.FullSubscriptionBundleDto
import com.hacrubin.hacbox.data.model.GroupFileExport
import com.hacrubin.hacbox.data.model.GroupYamlRequest
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto
import com.hacrubin.hacbox.data.model.ParsedFullProxyDto
import com.hacrubin.hacbox.data.model.ParsedFullRuleDto
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.data.model.TopologyProfileInputDto
import com.hacrubin.hacbox.data.parser.ShareLinkParser
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.parser.SubscriptionParser
import com.hacrubin.hacbox.data.sync.CloudSyncMapper
import com.hacrubin.hacbox.data.sync.SyncGroupDto
import com.hacrubin.hacbox.ui.i18n.StringsEn
import com.hacrubin.hacbox.ui.i18n.StringsZhCn
import com.hacrubin.hacbox.ui.i18n.StringsZhTw
import com.hacrubin.hacbox.ui.screens.GroupFileActions
import com.hacrubin.hacbox.ui.screens.PendingGroupExport
import com.hacrubin.hacbox.ui.screens.groupDocumentMimeTypes
import com.hacrubin.hacbox.ui.screens.groupFileFailure
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64

class GroupDocumentsTest {
    @Test
    fun pickerActionsUseTheRequestedGroupAndFormat() {
        assertArrayEquals(
            arrayOf("text/plain", "application/x-yaml", "text/yaml", "application/json", "application/octet-stream", "*/*"),
            groupDocumentMimeTypes(),
        )
        val group = ProxyGroupEntity(id = 19L, name = "Local")
        for (strings in listOf(StringsZhCn, StringsZhTw, StringsEn)) {
            val opened = mutableListOf<Long>()
            val saved = mutableListOf<Triple<Long, Boolean, Boolean>>()
            val actions = GroupFileActions(
                open = { opened.add(it) },
                save = { target, yaml, policies -> saved.add(Triple(target.id, yaml, policies)) },
            )
            actions.menuItems(strings).single().onClick()
            val groupItems = actions.menuItems(strings, group, includePolicies = false)
            assertEquals(
                listOf(strings.importFileToGroup, strings.exportMenuTitle),
                groupItems.map { it.title },
            )
            assertEquals(
                listOf(strings.exportTxtFile, strings.exportYamlFile),
                groupItems[1].subActions.map { it.title },
            )
            groupItems[0].onClick()
            groupItems[1].subActions.forEach { it.onClick() }
            val policyViewItems = actions.menuItems(strings, group, includePolicies = true, importAsNewGroup = true)
            assertEquals(
                listOf(strings.importLocalFile, strings.exportMenuTitle),
                policyViewItems.map { it.title },
            )
            assertEquals(
                listOf(strings.exportTxtFile, strings.exportYamlFile),
                policyViewItems[1].subActions.map { it.title },
            )
            policyViewItems[0].onClick()
            policyViewItems[1].subActions.forEach { it.onClick() }
            assertEquals(listOf(0L, 19L, 0L), opened)
            assertEquals(
                listOf(
                    Triple(19L, false, false),
                    Triple(19L, true, false),
                    Triple(19L, false, false),
                    Triple(19L, true, true),
                ),
                saved,
            )
            assertTrue(strings.groupFileExported(8, 3).let { "8" in it && "3" in it })
        }
    }

    @Test
    fun displayNameAndSuggestedNameDoNotEscapeTheDocument() {
        assertEquals("group.test", groupDocumentName("folder/group.test.yaml"))
        assertEquals("例", groupDocumentName("folder\\例.conf"))
        assertEquals("_NUL.txt", groupFileName("NUL", false))
        assertEquals("HacBox.yaml", groupFileName("..", true))
        assertEquals("a_b_c_.yaml", groupFileName("a:b/c?", true))
        val name = "a".repeat(79)
        assertEquals("$name.txt", groupFileName(name + "😀", false))
    }

    @Test
    fun localDetoursUseOnlyTheNewRows() {
        val ids = listOf(42L, 68L)
        val exit = ParsedFullProxyDto(name = "exit", dialerProxyName = "entry", dialerProxyIndex = 1)
        assertEquals("node:68", exit.localDetourRef(ids))
        assertEquals("", ParsedFullProxyDto(dialerProxyName = "direct").localDetourRef(ids))
        assertThrows(InvalidGroupDependency::class.java) { exit.copy(dialerProxyIndex = null).localDetourRef(ids) }
        assertThrows(InvalidGroupDependency::class.java) { exit.copy(dialerProxyIndex = 2).localDetourRef(ids) }
    }

    @Test
    fun importedNamesCannotReferToRowsInOtherGroups() {
        val tags = setOf("Choose", "pg:Nested", "Nested", "Proxy")
        val ids = mapOf("node:7" to 42L, "pg:Proxy" to 68L)
        fun resolve(name: String) = normalizeImportedTargetRef(name, tags, ids)

        assertEquals("node:42", resolve("node:7"))
        assertEquals("node:68", resolve("pg:Proxy"))
        assertEquals("pg:pg:Nested", resolve("pg:Nested"))
        assertEquals("pg:Choose", resolve("Choose"))
        assertEquals("pg:Choose", resolve("pg:Choose"))
        assertEquals("direct", resolve("DIRECT"))
        assertEquals("block", resolve("REJECT"))
        assertEquals("block", resolve("node:68"))
        assertEquals("block", resolve("pg:Unknown"))
    }

    @Test
    fun selectorKeepsTheFirstChoiceIncludingReject() {
        val selector = ParsedFullPolicyGroupDto(tag = "Select", type = "selector")
        val refs = listOf("block", "direct", "node:23")
        assertEquals("block", selector.initialSelection(refs))
        assertEquals("node:23", selector.initialSelection(refs.reversed()))
        assertEquals("", selector.initialSelection(emptyList()))
        assertEquals("", selector.copy(type = "urltest").initialSelection(refs))
        assertEquals("", selector.copy(type = "fallback").initialSelection(refs))
    }

    @Test
    fun matchOnlyDocumentOwnsItsRoutingAndSurvivesSync() {
        val tags = setOf("Last")
        val ids = mapOf("Exit" to 19L)
        fun resolve(name: String) = normalizeImportedTargetRef(name, tags, ids, isFinal = true)

        assertFalse(FullSubscriptionBundleDto().hasFullConfig)
        assertTrue(FullSubscriptionBundleDto(finalOutbound = "Last").hasFullConfig)
        assertEquals("", resolve(""))
        assertEquals("direct", resolve("DIRECT"))
        assertEquals("block", resolve("REJECT"))
        assertEquals("block", resolve("Missing"))
        assertEquals("proxy", resolve("PROXY"))
        assertEquals("pg:Last", resolve("Last"))
        assertEquals("node:19", resolve("Exit"))
        assertEquals("", CloudSyncMapper.fromSyncGroup(Json.decodeFromString<SyncGroupDto>("{}")).finalOutbound)
        val group = ProxyGroupEntity(name = "Document", importMode = "FULL_CONFIG", finalOutbound = resolve("Exit"))
        val encoded = Json.encodeToString(CloudSyncMapper.toSyncGroup(group))
        assertEquals("node:19", CloudSyncMapper.fromSyncGroup(Json.decodeFromString<SyncGroupDto>(encoded)).finalOutbound)
    }

    @Test
    fun matchTargetsAreCompiledEvenWithoutOtherRules() {
        val compiled = TopologyCompileResultDto(
            primaryTag = "Main",
            finalOutbound = "Default",
            ruleOutboundMap = mapOf("pg:Last" to "Last", "node:19" to "node_19", "node:58" to "Main"),
            tagToProfileId = mapOf("node_19" to 19L),
        )
        fun route(target: String, mode: OutboundMode = OutboundMode.RULE) = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
                compiled, AppSettings(outboundMode = mode), emptyList(), defaultFinalOutbound = target,
            ),
        ).jsonObject.getValue("route").jsonObject

        assertEquals(listOf("node:19"), routingTargets(emptyList(), "node:19", OutboundMode.RULE))
        assertEquals(listOf("pg:Last"), routingTargets(emptyList(), "pg:Last", OutboundMode.RULE))
        assertTrue(routingTargets(emptyList(), "pg:Last", OutboundMode.GLOBAL).isEmpty())
        assertEquals("Last", route("pg:Last").getValue("final").jsonPrimitive.content)
        assertEquals("node_19", route("node:19").getValue("final").jsonPrimitive.content)
        assertEquals("direct", route("direct").getValue("final").jsonPrimitive.content)
        assertEquals("Default", route("").getValue("final").jsonPrimitive.content)
        assertEquals("Default", route("pg:Last", OutboundMode.GLOBAL).getValue("final").jsonPrimitive.content)
        assertEquals("direct", route("pg:Last", OutboundMode.DIRECT).getValue("final").jsonPrimitive.content)
        for (target in listOf("block", "pg:Missing", "node:58")) {
            val rules = route(target).getValue("rules").jsonArray
            assertEquals("reject", rules.last().jsonObject.getValue("action").jsonPrimitive.content)
        }
    }

    @Test
    fun rejectIsLastInSingleNodeRuleModeOnly() {
        val config = ProxyConfig(protocol = ProxyProtocol.SOCKS5, server = "edge.test", serverPort = 1080)
        val explicit = RoutingRuleEntity(name = "Exception", domains = "edge.test", outbound = "direct")
        fun rules(mode: OutboundMode) = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                config, AppSettings(outboundMode = mode), listOf(explicit), defaultFinalOutbound = "block",
            ),
        ).jsonObject.getValue("route").jsonObject.getValue("rules").jsonArray

        val ordered = rules(OutboundMode.RULE)
        assertEquals("direct", ordered[ordered.lastIndex - 1].jsonObject.getValue("outbound").jsonPrimitive.content)
        val reject = ordered.last().jsonObject
        assertEquals("reject", reject.getValue("action").jsonPrimitive.content)
        assertEquals("true", reject.getValue("no_drop").jsonPrimitive.content)
        assertFalse("network" in reject)
        for (mode in listOf(OutboundMode.GLOBAL, OutboundMode.DIRECT)) {
            assertTrue(rules(mode).none { it.jsonObject["action"]?.jsonPrimitive?.content == "reject" })
        }
    }

    @Test
    fun readsOnlyBoundedUtf8() {
        assertEquals("示例", readGroupDocument("\uFEFF示例".byteInputStream()))
        for (bytes in listOf(byteArrayOf(0), byteArrayOf(0xC3.toByte(), 0x28), " \n\r".encodeToByteArray())) {
            assertThrows(InvalidGroupText::class.java) { readGroupDocument(bytes.inputStream()) }
        }
        val max = MAX_SUBSCRIPTION_BYTES.toInt()
        val bytes = ByteArray(max + 4) { 'x'.code.toByte() }
        val longInput = bytes.inputStream()
        assertThrows(GroupFileTooLarge::class.java) { readGroupDocument(longInput) }
        assertEquals(3, longInput.available())
        assertEquals(max, readGroupDocument(ByteArrayInputStream(bytes, 0, max)).length)
    }

    @Test
    fun unsupportedYamlRuleHasLocalizedErrorAndOtherFailuresHideDetails() {
        val unsupported = Exception("unsupported routing condition for YAML export")
        for (strings in listOf(StringsZhCn, StringsZhTw, StringsEn)) {
            val message = strings.groupFileFailure(unsupported, strings.groupExportFailed)
            assertEquals(strings.groupYamlUnsupportedRule, message)
            assertTrue("YAML" in message)
            assertEquals(strings.groupExportFailed, strings.groupFileFailure(Exception("internal"), strings.groupExportFailed))
        }
    }

    @Test
    fun oversizedExportDoesNotOpenOrTruncateTheDestination() {
        val result = GroupFileExport("汉".repeat(MAX_SUBSCRIPTION_BYTES.toInt() / 3 + 1), 1, 0)
        assertThrows(GroupFileTooLarge::class.java) {
            PreparedGroupDocument(result)
        }
    }

    @Test
    fun nodeOnlyYamlNeverInheritsPoliciesFromFullConfig() {
        val nodes = ProxyGroupEntity(id = 1L, name = "Local")
        val full = nodes.copy(importMode = "FULL_CONFIG", finalOutbound = "block", hostsJson = "{}")
        assertEquals(YamlPolicyScope.NONE, nodes.yamlPolicyScope(false))
        assertEquals(YamlPolicyScope.NONE, full.yamlPolicyScope(false))
        assertEquals(YamlPolicyScope.ACTIVE, nodes.yamlPolicyScope(true))
        assertEquals(YamlPolicyScope.OWNED, full.yamlPolicyScope(true))
        val saved = mutableListOf<YamlPolicyScope>()
        val actions = GroupFileActions(
            open = { },
            save = { group, _, include -> saved.add(group.yamlPolicyScope(include)) },
        )
        actions.menuItems(StringsEn, full, includePolicies = false).last().subActions.last().onClick()
        actions.menuItems(StringsEn, full, includePolicies = true).last().subActions.last().onClick()
        assertEquals(listOf(YamlPolicyScope.NONE, YamlPolicyScope.OWNED), saved)
    }

    @Test
    fun rejectedTruncateModeFallsBackToWriteOnlyOnOpen() {
        val output = ByteArrayOutputStream()
        val modes = mutableListOf<String>()
        val result = GroupFileExport("example", 1, 0)
        PreparedGroupDocument(result).writeTo({ 0L }, { error("unexpected cleanup") }) { mode ->
            modes.add(mode)
            if (mode == "wt") throw UnsupportedOperationException()
            output
        }
        assertEquals(listOf("wt", "w"), modes)
        assertEquals(result.content, output.toString("UTF-8"))
        modes.clear()
        val broken = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray) = throw UnsupportedOperationException()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            PreparedGroupDocument(result).writeTo({ null }, { error("unexpected cleanup") }) { mode ->
                modes.add(mode)
                broken
            }
        }
        assertEquals(listOf("wt"), modes)
    }

    @Test
    fun failedWriteCleansOnlyConfirmedEmptyPlaceholders() {
        for ((before, after) in listOf(0L to 0L, 0L to 3L, null to 0L, 5L to 0L, 0L to null)) {
            val sizes = listOf(before, after).iterator()
            var deleted = false
            val result = GroupFileExport("example", 1, 0)
            val error = assertThrows(IOException::class.java) {
                PreparedGroupDocument(result).writeTo(
                    size = { sizes.next() },
                    deleteEmpty = {
                        deleted = true
                        throw UnsupportedOperationException()
                    },
                    open = { throw IOException("not writable") },
                )
            }
            assertEquals("not writable", error.message)
            assertEquals(before == 0L && after == 0L, deleted)
        }
    }

    @Test
    fun emptyAndFailedExportsNeverCreateDocuments() = runBlocking {
        val pending = PendingGroupExport()
        var launches = 0
        suspend fun prepare(result: GroupFileExport) = pending.request(StringsEn, { result }) { launches++ }
        assertEquals(StringsEn.exportNoNodes, prepare(GroupFileExport("", 0, 0)))
        assertEquals(StringsEn.groupFileExported(0, 2), prepare(GroupFileExport("proxies: []", 0, 2)))
        val failure = runCatching { pending.request(StringsEn, { throw IOException() }) { launches++ } }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(0, launches)
    }

    @Test
    fun pickerUsesOnlyTheOriginalSnapshotAndReleasesItAfterCancelOrFailure() = runBlocking {
        val pending = PendingGroupExport()
        var launches = 0
        suspend fun prepare(text: String) = pending.request(StringsEn, { GroupFileExport(text, 1, 0) }) { launches++ }
        prepare("cancel")
        pending.discard()
        val unavailable = runCatching {
            pending.request(StringsEn, { GroupFileExport("unavailable", 1, 0) }) { throw IOException() }
        }
        assertTrue(unavailable.exceptionOrNull() is IOException)
        prepare("original")
        prepare("extra")
        assertEquals(2, launches)
        val output = ByteArrayOutputStream()
        pending.save(StringsEn) { it.writeTo({ 0L }, {}) { output } }
        assertEquals("original", output.toString("UTF-8"))
        var cleanedOnMissing = 0
        val duplicate = runCatching {
            pending.save(StringsEn, onMissing = { cleanedOnMissing++ }) { }
        }
        assertTrue(duplicate.exceptionOrNull() is IllegalStateException)
        assertEquals(1, cleanedOnMissing)
        prepare("after")
        assertEquals(3, launches)
        pending.discard()
    }

    @Test
    fun emptyOrSkippedExportCannotOpenDestination() {
        for (skipped in listOf(0, 2)) {
            val document = PreparedGroupDocument(GroupFileExport("proxies: []", 0, skipped))
            assertEquals(0, document.exported)
            assertEquals(skipped, document.skipped)
            var opened = false
            assertThrows(IllegalStateException::class.java) {
                document.writeTo({ null }, {}) {
                    opened = true
                    ByteArrayOutputStream()
                }
            }
            assertFalse(opened)
        }
        assertThrows(IllegalStateException::class.java) { PreparedGroupDocument(GroupFileExport("", 1, 0)) }
    }

    @Test
    fun sharedYamlResultAndTxtLinksRoundTripViaDocumentStreams() {
        val socks = ProxyConfig(ProxyProtocol.SOCKS5, "edge.test", 1080)
        val http = ProxyConfig(ProxyProtocol.HTTP, "web.test", 8080)
        val request = GroupYamlRequest(
            profiles = listOf(
                TopologyProfileInputDto(7, 2, "alpha", "SOCKS5", socks),
                TopologyProfileInputDto(8, 2, "alpha", "HTTP", http),
                TopologyProfileInputDto(9, 2, "unsupported", "CUSTOM", ProxyConfig(protocol = ProxyProtocol.CUSTOM)),
            ),
            policyGroups = listOf(PolicyGroupDto(tag = "Choose", memberRefs = listOf("node:7", "node:8"))),
            rules = listOf(ParsedFullRuleDto(name = "example", domainSuffixes = "example.test", outbound = "pg:Choose")),
            finalOutbound = "proxy",
        )
        val json = Json { encodeDefaults = true }
        val encoded = json.parseToJsonElement(json.encodeToString(request)).jsonObject
        assertEquals(3, encoded.getValue("profiles").jsonArray.size)
        assertEquals("Choose", encoded.getValue("policyGroups").jsonArray.single().jsonObject.getValue("tag").jsonPrimitive.content)
        assertEquals("pg:Choose", encoded.getValue("rules").jsonArray.single().jsonObject.getValue("outbound").jsonPrimitive.content)

        // Result of ExportGroupYamlJson for this request. The Android .so cannot load in a host JVM.
        val result = json.decodeFromString<GroupFileExport>(
            """{"content":"proxies:\n    - name: alpha\n      port: 1080\n      server: edge.test\n      type: socks5\n      udp: true\n    - name: alpha (2)\n      port: 8080\n      server: web.test\n      type: http\n      udp: true\nproxy-groups:\n    - name: Choose\n      proxies:\n        - alpha\n        - alpha (2)\n      type: select\nrules:\n    - DOMAIN-SUFFIX,example.test,Choose\n    - MATCH,Choose\n","exported":2,"skipped":1}""",
        )
        fun roundTrip(file: GroupFileExport): String {
            val output = ByteArrayOutputStream()
            PreparedGroupDocument(file).writeTo({ 0L }, { error("unexpected cleanup") }) { output }
            return readGroupDocument(output.toByteArray().inputStream())
        }
        assertEquals(2, result.exported)
        assertEquals(1, result.skipped)
        val yaml = roundTrip(result)
        assertTrue("MATCH,Choose" in yaml)
        val parsed = SubscriptionParser.parseContent(yaml, nodesOnly = true)
        assertEquals(listOf("alpha", "alpha (2)"), parsed.map { it.name })
        assertEquals(listOf(ProxyProtocol.SOCKS5, ProxyProtocol.HTTP), parsed.map { it.config.protocol })
        val links = parsed.joinToString("\n") { ShareLinkParser.exportLink(it.name, it.config) }
        val txt = roundTrip(GroupFileExport(links, 2, 0))
        assertEquals(2, txt.lines().size)
        assertTrue('\r' !in txt)
        for (body in listOf(txt, Base64.getEncoder().encodeToString(txt.encodeToByteArray()))) {
            val reimported = SubscriptionParser.parseContent(body, nodesOnly = true)
            assertEquals(parsed.map { it.name }, reimported.map { it.name })
            assertEquals(parsed.map { it.config.server }, reimported.map { it.config.server })
            assertEquals(parsed.map { it.config.serverPort }, reimported.map { it.config.serverPort })
        }
    }
}
