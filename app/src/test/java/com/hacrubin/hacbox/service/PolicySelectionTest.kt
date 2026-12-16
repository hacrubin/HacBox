package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicySelectionTest {
    private val group = PolicyGroupDto(tag = "Main", selected = "node:1")
    private val blocked = TopologyCompileResultDto(desiredSelections = mapOf("Main" to "block"))

    @Test
    fun rejectsFiltersThatLeaveTheSelectedNodeWithoutAReplacement() {
        assertTrue(losesSelectedProxy(group, blocked))
        assertTrue(losesSelectedProxy(group.copy(selected = "node_1"), blocked))
    }

    @Test
    fun acceptsAReplacementAndIgnoresUnrelatedGroups() {
        val compiled = blocked.copy(desiredSelections = mapOf("Main" to "node_2", "Other" to "block"))
        assertFalse(losesSelectedProxy(group, compiled))
    }

    @Test
    fun preservesInitialAndExplicitNonNodeSelections() {
        for (selection in listOf("", "direct", "block", "pg:Other")) {
            assertFalse(losesSelectedProxy(group.copy(selected = selection), blocked))
        }
    }
}
