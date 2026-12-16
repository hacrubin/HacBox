package com.hacrubin.hacbox

import com.hacrubin.hacbox.data.db.NodeTrafficDailyEntity
import com.hacrubin.hacbox.ui.screens.NodeTrafficTotal
import com.hacrubin.hacbox.ui.screens.rankNodeTraffic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeTrafficTest {
    @Test
    fun rankingAppliesWindowBeforeSummingAndThresholdAfterSumming() {
        val rows = listOf(
            NodeTrafficDailyEntity("2026-01-31", 1, 500, 900),
            NodeTrafficDailyEntity("2026-02-01", 1, 10, 40),
            NodeTrafficDailyEntity("2026-02-02", 1, 20, 30),
            NodeTrafficDailyEntity("2026-02-02", 2, 90, 1),
            NodeTrafficDailyEntity("2026-02-03", 2, 800, 900),
        )
        val from = "2026-02-01"
        val to = "2026-02-02"
        assertEquals(listOf(NodeTrafficTotal(1, 30, 70)), rankNodeTraffic(rows, from, to, true, 100))
        assertEquals(listOf(2L, 1L), rankNodeTraffic(rows, to, to, true, 0).map { it.profileId })
        assertTrue(rankNodeTraffic(rows, from, to, false, 0).isEmpty())
    }
}
