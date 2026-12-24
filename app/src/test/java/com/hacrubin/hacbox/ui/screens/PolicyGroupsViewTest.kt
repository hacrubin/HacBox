package com.hacrubin.hacbox.ui.screens

import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyGroupsViewTest {
    private val first = ProxyProfileEntity(id = 1, groupId = 1, name = "A", latencyMs = 30)
    private val second = first.copy(id = 2, name = "B", latencyMs = 10)
    private val profiles = listOf(first, second)
    private val region = PolicyGroupDto(
        tag = "Region",
        type = "urltest",
        sourceGroupIds = listOf(-1L),
        includeAllNodes = true,
    )
    private val selector = PolicyGroupDto(tag = "Select", memberRefs = listOf("pg:Region", "direct"))

    private fun models(
        groups: List<PolicyGroupDto> = listOf(selector, region),
        runtime: List<OutboundGroupSnapshot> = emptyList(),
        nodes: List<ProxyProfileEntity> = profiles,
        subscription: Long = 1L,
        candidates: Boolean = true,
    ) = buildPolicyGroupDisplayModels(
        persistedGroups = groups,
        runtimeGroups = runtime,
        profiles = nodes,
        decodeConfig = { ProxyConfig() },
        stripEmojis = true,
        isEnglish = true,
        activeSubGroupId = subscription,
        includeCandidates = candidates,
    )

    @Test
    fun sharedGroupsScanProfilesOncePerBuild() {
        var reads = 0
        val nodes = object : AbstractList<ProxyProfileEntity>() {
            override val size = profiles.size
            override fun get(index: Int): ProxyProfileEntity {
                reads++
                return profiles[index]
            }
        }
        val groups = List(40) { selector.copy(tag = "Service$it") } + region
        val built = models(groups, nodes = nodes)
        // Single pass builds both profileById and profilesByGroup; scoped dynamic groups read from the index.
        assertEquals(profiles.size, reads)
        assertEquals(41, built.size)
        assertTrue(built.all { it.resolvedName == "B" && it.resolvedLatencyMs == 10 })
        assertEquals(listOf("node_1", "node_2"), built.last().candidates.map { it.targetTag })
    }

    @Test
    fun scopeFiltersLatencyAndSelectionAreNotCachedAcrossBuilds() {
        val nodes = profiles + first.copy(id = 3, name = "C", groupId = 2)
        assertEquals("C", models(nodes = nodes, subscription = 2).first().resolvedName)
        assertEquals("B", models(nodes = nodes).first().resolvedName)
        assertEquals("A", models(nodes = listOf(first, second.copy(latencyMs = 0))).first().resolvedName)
        assertEquals("A", models(listOf(selector, region.copy(excludeRegex = "^B"))).first().resolvedName)
        assertTrue(models(listOf(selector.copy(selected = "direct"), region)).first().isResolvedDirect)
    }

    @Test
    fun dashboardMatchesPageWithoutAllocatingCandidates() {
        val live = OutboundGroupSnapshot(
            tag = "Region",
            type = "urltest",
            selected = "node_1",
            all = listOf("node_1"),
            chain = listOf("node_1"),
            delayMs = 42,
        )
        for (runtime in listOf(emptyList(), listOf(live))) {
            val page = models(runtime = runtime)
            val dashboard = models(runtime = runtime, candidates = false)
            assertEquals(page.map { it.copy(candidates = emptyList()) }, dashboard)
            assertEquals(if (runtime.isEmpty()) 10 else 42, dashboard.first { it.tag == "Select" }.resolvedLatencyMs)
        }
    }

    @Test
    fun trafficAloneDoesNotInvalidateDisplay() {
        fun same(row: ProxyProfileEntity) = samePolicyProfiles(profiles, listOf(row, second))
        assertTrue(same(first.copy(uplinkBytes = 1024, downlinkBytes = 2048)))
        assertFalse(same(first.copy(latencyMs = 9)))
        assertFalse(same(first.copy(downlinkBytes = 2048, configJson = """{"sourceName":"New"}""")))
        assertFalse(same(first.copy(name = "Renamed")))
        assertFalse(same(first.copy(groupId = 2)))
        assertFalse(samePolicyProfiles(profiles, profiles.reversed()))
        assertFalse(samePolicyProfiles(profiles, listOf(first)))
    }

    @Test
    fun largeImportedGroupsReuseSourceNamesAndIndexLazyRows() {
        val rows = List(1500) { first.copy(id = it + 1L, name = "Renamed $it") }
        val groups = List(20) {
            region.copy(tag = "Region $it", originGroupId = 1, includeRegex = "^edge-", excludeRegex = "expired")
        }
        var decodes = 0
        val models = buildPolicyGroupDisplayModels(
            persistedGroups = groups,
            runtimeGroups = emptyList(),
            profiles = rows + first.copy(id = 1501, groupId = 2),
            decodeConfig = {
                decodes++
                ProxyConfig(sourceName = "edge-" + it.id)
            },
            stripEmojis = false,
            isEnglish = true,
            activeSubGroupId = 1,
        )
        assertEquals(rows.size, decodes)
        assertEquals(30_000, models.sumOf { it.candidates.size })
        val expanded = groups.mapTo(mutableSetOf()) { it.tag }
        assertEquals(19 * 751, policyHeaderIndex(models, groups.last().tag, expanded, 2, false))
        assertTrue(samePolicyProfiles(rows, rows.map { it.copy(uplinkBytes = 500) }))
    }

    @Test
    fun focusSkipsExpandedRowsInBothLayouts() {
        val page = models()
        val longGroup = page.first().copy(candidates = List(301) { page.first().candidates.first() })
        val groups = listOf(longGroup, page.last())
        assertEquals(0, policyLazyRows(2, 2, true))
        assertEquals(0, policyLazyRows(301, 2, false))
        assertEquals(1, policyHeaderIndex(groups, "Region", emptySet(), 2, false))
        assertEquals(152, policyHeaderIndex(groups, "Region", setOf("Select"), 2, false))
        assertEquals(302, policyHeaderIndex(groups, "Region", emptySet(), 1, true))
        assertEquals(-1, policyHeaderIndex(groups, "Missing", emptySet(), 1, true))
    }

    @Test
    fun resolvedProtocolReflectsLeafNodeProtocolInsteadOfNodeName() {
        val vmessNode = first.copy(id = 1, name = "[Tokyo] VMess", protocol = "VMESS", latencyMs = 50)
        val ssNode = first.copy(id = 2, name = "[Tokyo] SS", protocol = "SHADOWSOCKS", latencyMs = 20)
        val chainNode = first.copy(id = 3, name = "Relay Chain", protocol = "CHAIN", latencyMs = 15)

        val offline = models(nodes = listOf(vmessNode, ssNode))
        assertEquals("[Tokyo] SS", offline.first().resolvedName)
        assertEquals("SS", offline.first().resolvedProtocol)

        val onlineVmess = OutboundGroupSnapshot(
            tag = "Select",
            type = "selector",
            selected = "Region",
            all = listOf("Region", "direct"),
            chain = listOf("Region", "node_1"),
            delayMs = 50,
        )
        val onlineModels = models(
            runtime = listOf(onlineVmess),
            nodes = listOf(vmessNode, ssNode, chainNode),
        )
        assertEquals("[Tokyo] VMess", onlineModels.first().resolvedName)
        assertEquals("VMess", onlineModels.first().resolvedProtocol)

        val directModels = models(
            groups = listOf(selector.copy(selected = "direct"), region),
            nodes = listOf(vmessNode, ssNode),
        )
        assertEquals("Direct", directModels.first().resolvedProtocol)

        val chainModels = models(
            nodes = listOf(vmessNode, ssNode, chainNode),
        )
        assertEquals("CHAIN", chainModels.first().resolvedProtocol)
    }

    @Test
    fun largeSubscriptionPolicyStressReusesCandidatesAndSkipsUnusedConfigDecode() {
        val nodeCount = 1500
        val rows = List(nodeCount) { idx ->
            first.copy(
                id = idx + 1L,
                groupId = 1L,
                name = "JP-${idx + 1}",
                server = "node${idx + 1}.example.test",
                serverPort = 443,
                latencyMs = 20 + (idx % 200),
            )
        }
        val extraOtherSub = List(500) { idx ->
            first.copy(id = 10_000L + idx, groupId = 2L, name = "Other-$idx")
        }
        val allNodes = rows + extraOtherSub
        val autoGroup = PolicyGroupDto(
            tag = "AutoAll",
            type = "urltest",
            sourceGroupIds = listOf(1L),
            includeAllNodes = true,
            originGroupId = 1L,
        )
        val selectors = List(29) { idx ->
            PolicyGroupDto(
                tag = "Group-$idx",
                type = "selector",
                memberRefs = listOf("pg:AutoAll", "direct"),
                sourceGroupIds = listOf(1L),
                includeAllNodes = true,
                originGroupId = 1L,
            )
        }
        var decodes = 0
        val startNs = System.nanoTime()
        val built = buildPolicyGroupDisplayModels(
            persistedGroups = selectors + autoGroup,
            runtimeGroups = emptyList(),
            profiles = allNodes,
            decodeConfig = {
                decodes++
                ProxyConfig(sourceName = it.name)
            },
            stripEmojis = true,
            isEnglish = true,
            activeSubGroupId = 1L,
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(30, built.size)
        // Non-regex dynamic groups must never JSON-decode 1,500 configs.
        assertEquals(0, decodes)
        // 29 selectors (1502 each) + 1 autoGroup (1500) = 45,058 candidate slots
        assertEquals(29 * (nodeCount + 2) + nodeCount, built.sumOf { it.candidates.size })
        // Shared node candidate instances are reused across groups instead of re-allocated 30x.
        val firstNodeInG0 = built[0].candidates.first { it.targetTag == "node_1" }
        val firstNodeInG1 = built[1].candidates.first { it.targetTag == "node_1" }
        assertTrue(firstNodeInG0 === firstNodeInG1)
        assertTrue("Expected fast large-subscription build, took ${elapsedMs}ms", elapsedMs < 3000L)
    }

    @Test
    fun multiSourceOfflineOrderMatchesGoCompilerAndHiddenRuntimeGroupsStayHidden() {
        val g1Node = first.copy(id = 1, groupId = 1, name = "Sub1-A", latencyMs = 20)
        val g2Node = first.copy(id = 2, groupId = 2, name = "Sub2-A", latencyMs = 30)
        val multiSource = PolicyGroupDto(
            tag = "Multi",
            type = "selector",
            sourceGroupIds = listOf(2L, 1L), // Reverse order; Go sorts by GroupID ASC.
            includeAllNodes = true,
        )
        val hiddenGroup = PolicyGroupDto(
            tag = "InternalHidden",
            type = "urltest",
            sourceGroupIds = listOf(1L),
            includeAllNodes = true,
            hidden = true,
        )
        val runtimeHidden = OutboundGroupSnapshot(
            tag = "InternalHidden",
            type = "urltest",
            selected = "node_1",
            all = listOf("node_1"),
            chain = listOf("node_1"),
            delayMs = 20,
        )
        val built = models(
            groups = listOf(multiSource, hiddenGroup),
            runtime = listOf(runtimeHidden),
            nodes = listOf(g1Node, g2Node),
            subscription = 1L,
        )
        assertEquals(listOf("Multi"), built.map { it.tag })
        assertEquals(listOf("node_1", "node_2"), built.single().candidates.map { it.targetTag })
    }
}
