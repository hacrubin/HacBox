package com.hacrubin.hacbox.data.model

import com.hacrubin.hacbox.data.db.PolicyGroupEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyTemplateTest {
    private val original = PolicyGroupEntity(id = 8L, tag = "custom", selected = "direct")
    private val defaults = listOf(PolicyGroupDto(tag = "AI"))
    private val template = PolicyTemplate(2L, defaults, listOf(original))

    @Test
    fun previewOnlyReplacesGlobalGroupsAndEligibleRuleTargets() {
        val owned = PolicyGroupDto(tag = "subscription", originGroupId = 9L)
        val preview = template.allGroups(listOf(PolicyGroupDto(tag = original.tag), owned))
        assertEquals(listOf(owned, defaults.single()), preview)

        val rule = RoutingRuleEntity(
            name = "AI",
            ruleSets = "geosite-category-ai-!cn",
            outbound = "proxy",
        )
        assertEquals("pg:AI", template.bindRule(rule).outbound)
        assertEquals("proxy", template.bindRule(rule.copy(originGroupId = 9L)).outbound)
        assertEquals("direct", template.bindRule(rule.copy(outbound = "direct")).outbound)
        assertEquals("proxy", rule.outbound)
    }

    @Test
    fun failedReloadDoesNotPublishAndLateCallbacksCannotClaimTheNextRequest() = runBlocking {
        val pending = PendingPolicyTemplate()
        val failure = runCatching {
            pending.stage(template) {
                assertSame(template, pending.forRevision(2L))
                assertNull(pending.forRevision(1L))
                error("late bind failure")
            }
        }
        assertEquals("late bind failure", failure.exceptionOrNull()?.message)
        assertNull(pending.forRevision(2L))
        assertFalse(pending.claim(template))

        val retry = PolicyTemplate(3L, defaults, listOf(original))
        pending.stage(retry) {
            assertFalse(pending.claim(template))
            assertSame(retry, pending.forRevision(3L))
            assertTrue(pending.claim(retry))
            assertFalse(pending.claim(retry))
        }
        assertNull(pending.forRevision(3L))
    }

    @Test
    fun rejectedOrExpiredReloadDiscardsTheUncommittedTemplate() = runBlocking {
        val pending = PendingPolicyTemplate()
        val result = pending.stage(template) { ControllerApplyOutcome.DEGRADED_OR_FAILED }
        assertEquals(ControllerApplyOutcome.DEGRADED_OR_FAILED, result)
        assertNull(pending.forRevision(template.revision))
        assertFalse(pending.claim(template))
    }
}
