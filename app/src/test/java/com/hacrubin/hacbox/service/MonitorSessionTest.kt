package com.hacrubin.hacbox.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorSessionTest {
    @Test fun closeClearAndRestartInvalidateOnlyTheirOwnSnapshots() {
        val start = MonitorStamp(1, 2, 3)
        assertTrue(start.acceptsConnections(start))
        assertFalse(start.acceptsConnections(start.copy(connections = 3)))
        assertTrue(start.acceptsLogs(start.copy(connections = 3)))
        assertFalse(start.acceptsLogs(start.copy(logs = 4)))
        assertTrue(start.acceptsConnections(start.copy(logs = 4)))
        assertFalse(start.acceptsLogs(start.copy(core = 2)))
        assertFalse(start.acceptsConnections(start.copy(core = 2)))
    }

    @Test fun cancelledFlushCannotSuppressTheLastLineOfANewSession() {
        val published = mutableListOf<String>()
        runBlocking {
            val scheduler = LogFlushScheduler(this, Any(), 1)
            scheduler.schedule { published.add("old") }
            scheduler.reset()
            scheduler.schedule { published.add("new") }
            scheduler.schedule { published.add("duplicate") }
        }
        assertEquals(listOf("new"), published)
    }
}
