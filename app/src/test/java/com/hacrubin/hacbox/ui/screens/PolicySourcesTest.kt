package com.hacrubin.hacbox.ui.screens

import com.hacrubin.hacbox.data.model.PolicyGroupDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PolicySourcesTest {
    @Test fun mixedSourcesRoundTripWithoutCollapsingToActive() {
        for (ids in listOf(listOf(-1L, 42L), listOf(42L, -1L), listOf(42L))) {
            for (all in listOf(false, true)) {
                val group = PolicyGroupDto(id = 1, includeAllNodes = all, sourceGroupIds = ids)
                assertEquals("subs", policySourceMode(group))
                assertEquals(all to ids, policySources("subs", ids, group))
                assertNull(policySources("subs", emptyList(), group))
                assertEquals(true to listOf(-1L), policySources("active", ids, group))
                assertEquals(false to emptyList<Long>(), policySources("manual", ids, group))
                assertEquals(
                    "HK" to "expire",
                    policyRegexesForSave(all, ids, " HK ", " expire "),
                )
            }
        }
        assertEquals("" to "", policyRegexesForSave(false, emptyList(), "HK", "expire"))
        assertEquals("HK" to "expire", policyRegexesForSave(true, emptyList(), "HK", "expire"))
    }
}
