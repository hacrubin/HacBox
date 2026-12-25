package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyRuleScopeTest {
    @Test
    fun subscriptionBindingTakesPrecedenceAndDoesNotLeakAcrossProfiles() {
        val profiles = listOf(
            RoutingProfileEntity(RoutingProfileEntity.DEFAULT_ID, "Default"),
            RoutingProfileEntity("work", "Work"),
            RoutingProfileEntity("home", "Home"),
        )
        val active = resolveRoutingProfileId(profiles, "work", "home")
        assertEquals("work", active)
        assertEquals("home", resolveRoutingProfileId(profiles, "missing", "home"))
        assertEquals(RoutingProfileEntity.DEFAULT_ID, resolveRoutingProfileId(profiles, null, "missing"))

        val rule = RoutingRuleEntity(name = "App", profileId = "work")
        assertTrue(rule.belongsToPolicyScope(0, active))
        assertFalse(rule.copy(profileId = "home").belongsToPolicyScope(0, active))
        assertTrue(rule.copy(profileId = "").belongsToPolicyScope(0, RoutingProfileEntity.DEFAULT_ID))
        val imported = rule.copy(originGroupId = 7)
        assertFalse(imported.belongsToPolicyScope(0, active))
        assertFalse(imported.belongsToPolicyScope(8, active))
        assertTrue(imported.belongsToPolicyScope(7, active))
    }

    @Test
    fun packageOnlyRulesCanTargetDifferentGroups() {
        val compiled = TopologyCompileResultDto(
            primaryTag = "Main",
            finalOutbound = "Main",
            multiGroupMode = true,
            ruleOutboundMap = mapOf("pg:Work" to "Work", "pg:Media" to "Media"),
        )
        val raw = SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
            compiled = compiled,
            settings = AppSettings(policyGroupsEnabled = true),
            rules = listOf(
                RoutingRuleEntity(name = "Work", packages = "org.example.work", outbound = "pg:Work"),
                RoutingRuleEntity(name = "Media", packages = "org.example.media", outbound = "pg:Media"),
            ),
        )
        val route = Json.parseToJsonElement(raw).jsonObject.getValue("route").jsonObject
        val targets = route.getValue("rules").jsonArray.mapNotNull { item ->
            val rule = item.jsonObject
            val pkg = rule["package_name"]?.jsonArray?.singleOrNull() ?: return@mapNotNull null
            pkg.jsonPrimitive.content to rule.getValue("outbound").jsonPrimitive.content
        }
        assertEquals(listOf("org.example.work" to "Work", "org.example.media" to "Media"), targets)
    }

    @Test
    fun newFirstPrimaryPolicyGroupNeverUnbindsExistingProxyRulesToDirect() {
        val rule = RoutingRuleEntity(id = 1, name = "default", outbound = "proxy")
        assertEquals(emptyMap<Long, PolicyRuleEdit>(), policyRuleEdits(listOf(rule), "", false, emptySet()))
        val bind = policyRuleEdits(listOf(rule), "", false, setOf(1L)).getValue(1L)
        assertEquals("proxy", bind.resolve("proxy", null, "Main", true))
        assertEquals("pg:Main", bind.resolve("proxy", null, "Main", false))
        val direct = rule.copy(outbound = "direct")
        val attach = policyRuleEdits(listOf(direct), "", false, setOf(1L)).getValue(1L)
        assertEquals("pg:Main", attach.resolve("direct", null, "Main", true))
        val remove = policyRuleEdits(listOf(rule), "Main", true, emptySet()).getValue(1L)
        assertEquals("direct", remove.resolve("proxy", "Main", "Main", true))
        val secondary = rule.copy(outbound = "pg:AI")
        val detach = policyRuleEdits(listOf(secondary), "AI", false, emptySet()).getValue(1L)
        assertEquals("proxy", detach.resolve("pg:AI", "AI", "AI", false))
    }

    @Test
    fun policyEditsOnlyTouchExplicitChangesAndRejectStaleBindings() {
        val rules = listOf("node:42", "proxy", "pg:Pool", "block").mapIndexed { i, ob ->
            RoutingRuleEntity(id = i + 1L, name = "test", outbound = ob)
        }
        val edits = policyRuleEdits(rules, "Pool", true, setOf(2L, 3L, 4L))
        assertEquals(setOf(4L), edits.keys)
        val edit = edits.getValue(4L)
        assertEquals("pg:PROXY", edit.resolve("block", "Pool", "PROXY", true))
        assertEquals(true, runCatching { edit.resolve("proxy", "Pool", "New", true) }.isFailure)
        assertEquals(true, runCatching { edit.resolve("block", "Changed", "New", true) }.isFailure)
        assertEquals(true, runCatching { edit.resolve("block", "Pool", "New", false) }.isFailure)
        assertEquals(null, edits[5L]) // Concurrent insertion was never in the editor.
        for (tag in listOf("node:42", "pg:Pool", "tailscale", "node_42", "BLOCK")) {
            assertEquals(true, reservedPolicyTag(tag))
            assertEquals(tag, renamePolicyRef(tag, tag, "New"))
        }
        assertEquals("PROXY", renamePolicyRef("PROXY", "PROXY", "New"))
        assertEquals("pg:New", renamePolicyRef("pg:PROXY", "PROXY", "New"))
        assertEquals(
            listOf("direct", "block", "pg:PROXY"),
            canonicalPolicyMembers(listOf("", "   ", "DIRECT", "direct", "Reject", "BLOCK", "pg:PROXY")),
        )
    }
}
