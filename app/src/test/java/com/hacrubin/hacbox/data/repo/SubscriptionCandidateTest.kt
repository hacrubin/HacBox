package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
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
}
