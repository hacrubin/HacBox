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

    @Test
    fun globalModeCandidatesNormalizeToRuleSoOverrideRulesAreValidated() {
        val globalCurrent = current.copy(
            policyGroupsEnabled = true,
            outboundMode = OutboundMode.GLOBAL,
        )
        val targets = HacBoxRepository.subscriptionCandidates(
            current = globalCurrent,
            groupId = incoming.groupId,
            incoming = incoming,
            active = active,
            checkDependencies = false,
            remap = mapOf(11L to incoming.id),
        )
        assertEquals(listOf(21L, 31L), targets.map { it.selectedProfileId })
        for (candidate in targets) {
            assertEquals(OutboundMode.RULE, candidate.outboundMode)
        }
    }

    @Test
    fun deletionGuardsAllEnabledOverrideTargetsIncludingCascadedRows() {
        val removed = setOf(10L, 11L, 12L)
        for (content in listOf(
            """"prependRules":["MATCH, node:11"]""",
            """"appendRules":["FINAL,node:12"]""",
            """"appendRules":["IP-CIDR,192.0.2.0/24,node:10,no-resolve"]""",
            """"appendNodeGroups":[{"targetGroupTag":"*","memberRefs":["pg:a","node:11"]}]""",
        )) {
            val enabled = """{"enabled":true,$content}"""
            val failure = runCatching { checkOverrideNodeRemoval(enabled, removed) }.exceptionOrNull()
            assertEquals(true, failure is IllegalStateException)
            checkOverrideNodeRemoval(enabled, setOf(111L))
            checkOverrideNodeRemoval(enabled.replace("true", "false"), removed)
        }
        checkOverrideNodeRemoval(
            """{"enabled":true,"appendRules":["# MATCH,node:11","DOMAIN-KEYWORD,node:12,proxy"]}""",
            removed,
        )
    }

    @Test
    fun ruleCandidateChecksEffectiveRuleEvenWhenActiveModeSkipsRoutes() = kotlinx.coroutines.runBlocking {
        val raw = """{"enabled":true,"appendRules":["MATCH,node:11"]}"""
        for (mode in listOf(OutboundMode.DIRECT, OutboundMode.GLOBAL, OutboundMode.RULE)) {
            val candidate = current.copy(outboundMode = mode, policyGroupsEnabled = true, overrideJson = raw)
            var compiled = 0
            var checked = 0
            checkRuleCandidate(candidate, mode.name, { json, override ->
                assertEquals("RULE", json)
                assertEquals(raw, override)
                checked++
            }) {
                assertEquals(candidate.copy(outboundMode = OutboundMode.RULE), it)
                compiled++
                "RULE"
            }
            assertEquals(1, checked)
            assertEquals(if (mode == OutboundMode.RULE) 0 else 1, compiled)
            val invalid = runCatching {
                checkRuleCandidate(candidate, mode.name, { _, _ -> error("invalid injection") }) { "RULE" }
            }
            assertEquals("invalid injection", invalid.exceptionOrNull()?.message)
            if (mode != OutboundMode.RULE) {
                val missing = runCatching {
                    checkRuleCandidate(candidate, mode.name, { _, _ -> error("unexpected") }) { error("missing node") }
                }
                assertEquals("missing node", missing.exceptionOrNull()?.message)
            }
            for (disabled in listOf(candidate.copy(policyGroupsEnabled = false), candidate.copy(overrideJson = "{}"))) {
                checkRuleCandidate(disabled, mode.name, { _, _ -> error("unexpected") }) { error("unexpected") }
            }
        }
    }

    @Test
    fun partialCustomPullMustPreserveExactOverrideDependencies() {
        val required = listOf("QA-Deny", "qa-keep")
        checkOverrideRuleSets(required, listOf("qa-deny", "QA-KEEP"))
        checkOverrideRuleSets(emptyList(), emptyList())
        val failure = runCatching { checkOverrideRuleSets(required, listOf("qa-deny-2", "qa-keep")) }
        assertEquals(true, failure.exceptionOrNull()?.message?.contains("QA-Deny"))
    }

    @Test
    fun routingReorderNeedsTheExactRowsAndPermutationFromDragStart() {
        val rules = (1L..3L).map { RoutingRuleEntity(id = it, name = "r$it") }
        val order = listOf(2L, 3L, 1L)
        assertEquals(true, validRoutingReorder(rules, rules, order))
        for (changed in listOf(
            rules.reversed(), rules.drop(1),
            rules.map { it.copy(originGroupId = 2L) },
            rules.map { it.copy(enabled = false) },
        )) assertEquals(false, validRoutingReorder(changed, rules, order))
        for (bad in listOf(order.drop(1), listOf(1L, 2L, 2L), listOf(2L, 3L, 4L))) {
            assertEquals(false, validRoutingReorder(rules, rules, bad))
        }
    }

    @Test
    fun deferredRuleSetsParticipateInValidationWithoutShadowingInstalledFiles() {
        val json = buildZeroNodeCandidateBaseJson(
            "127.0.0.1", 10808, listOf("one", "two"), mapOf("one" to "one.json"), setOf("one", "TWO"),
        )
        assertEquals(true, json.contains(""""path":"one.json""""))
        assertEquals(true, json.contains(""""tag":"two""""))
        assertEquals(true, json.contains(""""type":"inline""""))
        assertEquals(false, json.contains(""""path":"""""))
    }

    @Test
    fun zeroNodeCandidateBaseMountsLocallyAvailableOverrideRuleSetsOnly() {
        val withLocal = buildZeroNodeCandidateBaseJson(
            listenAddr = "127.0.0.1",
            mixedPort = 10808,
            overrideRuleSets = listOf("QA-Deny", "missing-rs", "geosite-cn"),
            ruleSetPaths = mapOf(
                "qa-deny" to "/data/rulesets/qa-deny.json",
                "geosite-cn" to "/data/rulesets/geosite-cn.srs",
            ),
        )
        assertEquals(true, withLocal.contains(""""tag":"qa-deny""""))
        assertEquals(true, withLocal.contains(""""format":"source""""))
        assertEquals(true, withLocal.contains(""""tag":"geosite-cn""""))
        assertEquals(true, withLocal.contains(""""format":"binary""""))
        assertEquals(false, withLocal.contains("missing-rs"))

        val withoutSets = buildZeroNodeCandidateBaseJson("127.0.0.1", 10808, emptyList(), emptyMap())
        assertEquals(false, withoutSets.contains("rule_set"))
    }

    @Test
    fun nodeRemovalOnlyTriggersRuntimeReloadWhenActivePathIsAffected() {
        val ruleSettings = AppSettings(
            selectedProfileId = 10L,
            selectedGroupId = 1L,
            outboundMode = OutboundMode.RULE,
            policyGroupsEnabled = false,
        )
        val plainConfig = com.hacrubin.hacbox.data.model.ProxyConfig()
        val unrelatedRule = RoutingRuleEntity(id = 1L, name = "r1", enabled = true, outbound = "node:99")
        val directRule = RoutingRuleEntity(id = 2L, name = "r2", enabled = true, outbound = "direct")

        // Empty deletion, DIRECT mode, or deleting an unrelated spare node in node mode never reloads VPN.
        assertEquals(false, nodeRemovalAffectsActiveRuntime(emptySet(), ruleSettings, plainConfig, listOf(directRule), "proxy"))
        assertEquals(false, nodeRemovalAffectsActiveRuntime(setOf(10L), ruleSettings.copy(outboundMode = OutboundMode.DIRECT), plainConfig, listOf(directRule), "proxy"))
        assertEquals(false, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig, listOf(unrelatedRule, directRule), "proxy"))
        // Disabled rule referencing removed node does not affect live runtime either.
        assertEquals(false, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig, listOf(RoutingRuleEntity(id = 3L, name = "r3", enabled = false, outbound = "node:42")), "proxy"))

        // Selected node, policy mode, active chain/detour, or enabled rule/final ref must trigger reload.
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(10L), ruleSettings, plainConfig, listOf(directRule), "proxy"))
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings.copy(policyGroupsEnabled = true), plainConfig, listOf(directRule), "proxy"))
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig.copy(detourRef = "node:99"), listOf(directRule), "proxy"))
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig, listOf(RoutingRuleEntity(id = 4L, name = "r4", enabled = true, outbound = "node:42")), "proxy"))
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig, emptyList(), "node:42"))
        // Enabled rule pointing to a chained node conservatively triggers reload.
        assertEquals(true, nodeRemovalAffectsActiveRuntime(setOf(42L), ruleSettings, plainConfig, listOf(unrelatedRule), "proxy") { it == 99L })
    }
}
