package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.sync.PreservedNodeReconciliation
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionCandidateTest {
    private val incoming = ProxyProfileEntity(id = 21, groupId = 1, name = "Incoming")
    private val active = ProxyProfileEntity(id = 31, groupId = 2, name = "Active")
    private val overrides = """{"appendNodeGroups":[{"memberRefs":["node:11","pg:Other","node:12"],"extra":true}],"future":3}"""
    private val current = AppSettings(
        selectedProfileId = active.id,
        selectedGroupId = active.groupId,
        outboundMode = OutboundMode.DIRECT,
        overrideJson = overrides,
    )

    @Test
    fun policyAndChainDependenciesCheckBothGroupsWithStagedOverrides() {
        fun candidates(policy: Boolean, chain: Boolean) = HacBoxRepository.subscriptionCandidates(
            current.copy(policyGroupsEnabled = policy),
            incoming.groupId,
            incoming,
            active,
            chain,
            mapOf(11L to incoming.id),
        )

        assertEquals(listOf(21L), candidates(policy = false, chain = false).map { it.selectedProfileId })
        for (targets in listOf(candidates(true, false), candidates(false, true), candidates(true, true))) {
            assertEquals(listOf(21L, 31L), targets.map { it.selectedProfileId })
            assertEquals(listOf(1L, 2L), targets.map { it.selectedGroupId })
            for (candidate in targets) {
                assertEquals(OutboundMode.RULE, candidate.outboundMode)
                assertEquals(overrides.replace("node:11", "node:21"), candidate.overrideJson)
            }
        }
        assertEquals(overrides, current.overrideJson)
        assertEquals(OutboundMode.DIRECT, current.outboundMode)
    }

    @Test
    fun unrelatedOrInvalidOverridesArePreservedVerbatim() {
        for (raw in listOf("  $overrides ", "{}", "invalid")) {
            assertEquals(raw, HacBoxRepository.remapOverrideJson(raw, mapOf(99L to 100L)))
        }
    }
    @Test
    fun overrideNodesAreRemappedOnlyInTargetFields() {
        val raw = """{"enabled":true,"prependRules":["DOMAIN-REGEX,node:2, node:2 ,no-resolve","# MATCH,node:2"],"appendRules":["MATCH,node:2"],"future":"node:2"}"""
        val expected = raw.replace(" node:2 ,", " node:3 ,").replace("\"MATCH,node:2\"", "\"MATCH,node:3\"")
        val map = mapOf(2L to 3L)
        assertEquals(expected, HacBoxRepository.remapOverrideJson(raw, map))
        val sync = PreservedNodeReconciliation(map, map, emptySet(), setOf(3L))
        assertEquals(expected, sync.reconcileOverrideJson(raw))
        assertEquals(expected.replace("node:3", "REJECT"), sync.copy(confirmed = emptyMap()).reconcileOverrideJson(raw))
        assertEquals(listOf("node:3", "node:3"), routingTargets(emptyList(), "", OutboundMode.RULE, expected))
        assertEquals(emptyList<String>(), routingTargets(emptyList(), "", OutboundMode.GLOBAL, expected))
    }

    @Test
    fun refreshKeepsLocalExceptionsBehindTheirSubscriptionAnchors() {
        val reject = RoutingRuleEntity(id = 9, name = "provider", domains = "qa.test", outbound = "block")
        val local = reject.copy(id = 13, orderIndex = 1, outbound = "direct", profileId = "__user__")
        val changed = reject.copy(id = 0, name = "renamed")
        val extra = changed.copy(domains = "other.test")
        val old = listOf(local, reject)
        val merged = mergeSubscriptionRules(old, listOf(extra, changed))
        assertEquals(listOf("block", "block", "direct"), merged.map { it.outbound })
        assertEquals(listOf(0, 1, 2), merged.map { it.orderIndex })
        assertEquals(13L, merged.last().id)
        assertEquals(local, mergeSubscriptionRules(old, listOf(extra)).last())
        assertEquals(13L, mergeSubscriptionRules(listOf(local.copy(orderIndex = 0)), listOf(extra)).first().id)
        val duplicate = reject.copy(id = 11, orderIndex = 1)
        assertEquals(13L, mergeSubscriptionRules(listOf(reject, duplicate, local.copy(orderIndex = 2)),
            listOf(changed, changed)).last().id)
    }

    @Test
    fun localInjectionsFollowTheCompiledSelectorScope() {
        val raw = """{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"GA","memberRefs":["node:15"]},{"targetGroupTag":"*","memberRefs":["node:16","node:15"]}]}"""
        assertEquals(setOf(15L, 16L), injectedNodeIds(raw, "GA", "selector"))
        assertEquals(setOf(15L, 16L), injectedNodeIds(raw, "GB", "selector"))
        assertEquals(emptySet<Long>(), injectedNodeIds(raw, "Auto", "urltest"))
        assertEquals(emptySet<Long>(), injectedNodeIds(raw.replace("true", "false"), "GA", "selector"))
    }
}
