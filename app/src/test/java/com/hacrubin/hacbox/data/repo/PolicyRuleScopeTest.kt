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
}
