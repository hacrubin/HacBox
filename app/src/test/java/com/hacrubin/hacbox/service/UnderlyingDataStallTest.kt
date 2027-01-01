package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.model.CoreLogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException

class UnderlyingDataStallTest {

    @Test
    fun normalProxyFailureWhileDirectHealthyNeverReportsConnectivityBad() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 1001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        // Recent downlink rules out a stall based on proxy errors alone.
        val (recover0, probe0) = detector.onTrafficTick(nowMs = 2_000L, totalUpDelta = 4_096L, totalDownDelta = 8_192L)
        assertNull(recover0)
        assertNull(probe0)
        for (i in 0 until 6) {
            val req = detector.onLogLine(
                level = 2,
                message = "open connection to www.google.com:443 using outbound/smart[proxy]: dial tcp 1.2.3.4:443: i/o timeout",
                entryWallMs = 2_100L + i * 100L,
                nowMs = 2_100L + i * 100L,
            )
            assertNull("recent downlink progress must suppress proxy-only stall probes", req)
        }

        // After a quiet interval, a successful cellular handshake still rules out a stall.
        val proxyRequests = mutableListOf<StallProbeRequest>()
        for (i in 0 until 4) {
            detector.onLogLine(
                level = 2,
                message = "open connection to api.openai.com:443 using outbound/vless[node_1]: i/o timeout",
                entryWallMs = 10_000L + i * 100L,
                nowMs = 10_000L + i * 100L,
            )?.let(proxyRequests::add)
        }
        assertEquals(1, proxyRequests.size)
        val report = detector.onCorroborationResult(
            request = proxyRequests.single(),
            outcome = CorroborationOutcome.REACHABLE,
            nowMs = 10_500L,
        )
        assertNull("healthy physical network must never report connectivity=false", report)
        assertFalse(detector.snapshot().reportedBad)
        assertEquals(0, detector.snapshot().reportsOnOutage)
    }

    @Test
    fun repeatedDirectTimeoutsAndCorroborationFailureReportsBadOnceThenHonorsCooldownAndCap() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 2001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        // 1st & 2nd direct timeout below threshold (3).
        assertNull(
            detector.onLogLine(
                level = 2,
                message = "open connection to 110.242.68.66:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 10_000L,
                nowMs = 10_000L,
            ),
        )
        assertNull(
            detector.onLogLine(
                level = 2,
                message = "process DNS packet: exchange failed: i/o timeout",
                entryWallMs = 11_000L,
                nowMs = 11_000L,
            ),
        )
        // 3rd direct timeout triggers corroboration probe.
        val req1 = detector.onLogLine(
            level = 2,
            message = "open connection to 39.156.66.10:443 using outbound/direct[direct]: i/o timeout",
            entryWallMs = 12_000L,
            nowMs = 12_000L,
        )
        assertNotNull(req1)
        assertEquals(2001L, req1!!.handle)

        // While probe is in flight, additional timeouts do not spawn duplicate probes.
        assertNull(
            detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 12_200L,
                nowMs = 12_200L,
            ),
        )

        val action1 = detector.onCorroborationResult(req1, CorroborationOutcome.UNREACHABLE, nowMs = 14_500L)
        assertNotNull(action1)
        assertEquals(2001L, action1!!.handle)
        assertFalse(action1.hasConnectivity)
        assertEquals(1, action1.reportCount)
        assertTrue(detector.snapshot().reportedBad)

        for (i in 0 until 5) {
            val blocked = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 30_000L + i * 500L,
                nowMs = 30_000L + i * 500L,
            )
            assertNull("cooldown must suppress repeated probes/reports", blocked)
        }

        // The limit applies to consecutive failures on the same network.
        var req2: StallProbeRequest? = null
        for (i in 0 until 3) {
            req2 = detector.onLogLine(
                level = 2,
                message = "open connection to 119.29.29.29:53 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 60_000L + i * 200L,
                nowMs = 60_000L + i * 200L,
            )
        }
        assertNotNull(req2)
        val action2 = detector.onCorroborationResult(req2!!, CorroborationOutcome.UNREACHABLE, nowMs = 62_500L)
        assertNotNull(action2)
        assertEquals(2, action2!!.reportCount)

        var req3: StallProbeRequest? = null
        for (i in 0 until 3) {
            req3 = detector.onLogLine(
                level = 2,
                message = "open connection to 119.29.29.29:53 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 108_000L + i * 200L,
                nowMs = 108_000L + i * 200L,
            )
        }
        assertNotNull(req3)
        val action3 = detector.onCorroborationResult(req3!!, CorroborationOutcome.UNREACHABLE, nowMs = 110_500L)
        assertNotNull(action3)
        assertEquals(3, action3!!.reportCount)

        // 4th attempt even long after cooldown is suppressed by maxReportsPerOutage=3 cap.
        for (i in 0 until 4) {
            assertNull(
                detector.onLogLine(
                    level = 2,
                    message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                    entryWallMs = 200_000L + i * 200L,
                    nowMs = 200_000L + i * 200L,
                ),
            )
        }
    }

    @Test
    fun networkHandleSwitchResetsCooldownAndDiscardsStaleInFlightProbe() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 3001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        var oldReq: StallProbeRequest? = null
        for (i in 0 until 3) {
            oldReq = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 5_000L + i * 100L,
                nowMs = 5_000L + i * 100L,
            )
        }
        assertNotNull(oldReq)
        assertEquals(3001L, oldReq!!.handle)

        // The physical network changes while the previous probe is in flight.
        detector.onActiveNetworkChanged(handle = 3002L, cellularSuspended = false, nowMs = 6_000L, wallNowMs = 6_000L)

        // A delayed result belongs to the previous network.
        assertNull(
            "stale probe for old handle must never report connectivity=false after switch",
            detector.onCorroborationResult(oldReq, CorroborationOutcome.UNREACHABLE, nowMs = 7_500L),
        )
        assertFalse(detector.snapshot().reportedBad)
        assertEquals(3002L, detector.snapshot().activeHandle)

        // Discard buffered entries from before the network switch.
        val staleBatch = listOf(
            CoreLogEntry(timestampMs = 5_100L, level = 2, message = "using outbound/direct[direct]: i/o timeout"),
            CoreLogEntry(timestampMs = 5_200L, level = 2, message = "using outbound/direct[direct]: i/o timeout"),
            CoreLogEntry(timestampMs = 5_300L, level = 2, message = "using outbound/direct[direct]: i/o timeout"),
        )
        assertNull(detector.onRecentLogBatch(staleBatch, wallNowMs = 7_600L, nowMs = 7_600L))

        var newReq: StallProbeRequest? = null
        for (i in 0 until 3) {
            newReq = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 8_000L + i * 100L,
                nowMs = 8_000L + i * 100L,
            )
        }
        assertNotNull(newReq)
        assertEquals(3002L, newReq!!.handle)
        assertTrue(newReq.generation > oldReq.generation)
    }

    @Test
    fun recoveryAfterReportingBadReportsTrueOnceAndResetsState() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 4001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        // Simulate sustained uploads with no downlink.
        assertNull(detector.onTrafficTick(nowMs = 10_000L, totalUpDelta = 1_024L, totalDownDelta = 0L).second)
        assertNull(detector.onTrafficTick(nowMs = 15_000L, totalUpDelta = 1_024L, totalDownDelta = 0L).second)
        val (_, stallReq) = detector.onTrafficTick(nowMs = 20_500L, totalUpDelta = 1_024L, totalDownDelta = 0L)
        assertNotNull(stallReq)

        val badReport = detector.onCorroborationResult(stallReq!!, CorroborationOutcome.UNREACHABLE, nowMs = 23_000L)
        assertNotNull(badReport)
        assertFalse(badReport!!.hasConnectivity)
        assertTrue(detector.snapshot().reportedBad)

        // The first downlink on the same network ends the outage.
        val (recover1, probe1) = detector.onTrafficTick(nowMs = 28_000L, totalUpDelta = 512L, totalDownDelta = 2_048L)
        assertNull(probe1)
        assertNotNull(recover1)
        assertEquals(4001L, recover1!!.handle)
        assertTrue(recover1.hasConnectivity)
        assertFalse(detector.snapshot().reportedBad)
        assertEquals(0, detector.snapshot().reportsOnOutage)

        // Subsequent downlink ticks must not repeat reportNetworkConnectivity(true).
        val (recover2, _) = detector.onTrafficTick(nowMs = 29_000L, totalUpDelta = 512L, totalDownDelta = 4_096L)
        assertNull(recover2)

        assertFalse(detector.isCurrent(badReport))
        assertTrue(detector.isCurrent(recover1))
        // Downlink progress doesn't shorten the 45-second negative report interval.
        repeat(3) {
            val ms = 40_000L + it * 100L
            assertNull(detector.onLogLine(2, timeout(ms).message, ms, ms))
        }

        var reqAgain: StallProbeRequest? = null
        for (i in 0 until 3) {
            reqAgain = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 70_000L + i * 100L,
                nowMs = 70_000L + i * 100L,
            )
        }
        assertNotNull(reqAgain)
        val badAgain = detector.onCorroborationResult(reqAgain!!, CorroborationOutcome.UNREACHABLE, nowMs = 72_000L)
        assertNotNull(badAgain)
        assertFalse(badAgain!!.hasConnectivity)

        // A successful probe can also end the outage.
        var reqRecoverProbe: StallProbeRequest? = null
        for (i in 0 until 3) {
            reqRecoverProbe = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 120_000L + i * 100L,
                nowMs = 120_000L + i * 100L,
            )
        }
        assertNotNull(reqRecoverProbe)
        val goodReport = detector.onCorroborationResult(reqRecoverProbe!!, CorroborationOutcome.REACHABLE, nowMs = 121_000L)
        assertNotNull(goodReport)
        assertTrue(goodReport!!.hasConnectivity)
        assertFalse(detector.snapshot().reportedBad)
    }

    @Test
    fun cellularSuspendedInconclusiveProbeAndDownlinkDuringProbeSuppressFalseReports() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 5001L, cellularSuspended = true, nowMs = 1_000L, wallNowMs = 1_000L)

        // While cellular is already suspended by Android (e.g. voice call), never probe or report bad.
        for (i in 0 until 5) {
            assertNull(
                detector.onLogLine(
                    level = 2,
                    message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                    entryWallMs = 5_000L + i * 100L,
                    nowMs = 5_000L + i * 100L,
                ),
            )
        }

        // After suspension, a local bind failure cannot establish loss of connectivity.
        detector.onActiveNetworkChanged(5001L, false, 6_000L, 6_000L)
        var req: StallProbeRequest? = null
        for (i in 0 until 3) {
            req = detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 10_000L + i * 100L,
                nowMs = 10_000L + i * 100L,
            )
        }
        assertNotNull(req)
        assertNull(detector.onCorroborationResult(req!!, CorroborationOutcome.INCONCLUSIVE, nowMs = 11_000L))
        assertFalse(detector.snapshot().reportedBad)

        val req2List = mutableListOf<StallProbeRequest>()
        for (i in 0 until 3) {
            detector.onLogLine(
                level = 2,
                message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout",
                entryWallMs = 30_000L + i * 100L,
                nowMs = 30_000L + i * 100L,
            )?.let(req2List::add)
        }
        assertEquals(1, req2List.size)
        // Downlink progress invalidates the pending probe.
        detector.onTrafficTick(nowMs = 31_000L, totalUpDelta = 100L, totalDownDelta = 500L)
        assertNull(detector.onCorroborationResult(req2List.single(), CorroborationOutcome.UNREACHABLE, nowMs = 32_000L))
        assertFalse(detector.snapshot().reportedBad)
    }

    @Test
    fun recentLogBatchHandlesSameMillisecondEntriesWithoutDoubleCounting() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 6001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        // Two identical-timestamp direct timeout entries in poll 1 (< threshold 3).
        val poll1 = listOf(
            CoreLogEntry(timestampMs = 10_000L, level = 2, message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout"),
            CoreLogEntry(timestampMs = 10_000L, level = 2, message = "open connection to 223.5.5.5:443 using outbound/direct[direct]: i/o timeout"),
        )
        assertNull(detector.onRecentLogBatch(poll1, wallNowMs = 10_500L, nowMs = 10_500L))

        // Reading the same ring entries twice must not double-count them.
        assertNull(detector.onRecentLogBatch(poll1, wallNowMs = 12_000L, nowMs = 12_000L))

        // Distinct entries can share a timestamp.
        val poll3 = poll1 + CoreLogEntry(
            timestampMs = 10_000L,
            level = 2,
            message = "open connection to 119.29.29.29:53 using outbound/direct[direct]: i/o timeout",
        )
        val req = detector.onRecentLogBatch(poll3, wallNowMs = 12_500L, nowMs = 12_500L)
        assertNotNull(req)
        assertEquals(6001L, req!!.handle)
    }

    @Test
    fun corroborationTargetSelectionAndOutcomeAggregationRules() {
        val v4Targets = selectCorroborationTargets(hasIpv4 = true, hasGlobalIpv6 = false)
        assertEquals(3, v4Targets.size)
        assertTrue(v4Targets.all { it.address.address.size == 4 })

        val v6Targets = selectCorroborationTargets(hasIpv4 = false, hasGlobalIpv6 = true)
        assertEquals(3, v6Targets.size)
        assertTrue(v6Targets.all { it.address.address.size == 16 })

        val dualTargets = selectCorroborationTargets(hasIpv4 = true, hasGlobalIpv6 = true)
        assertEquals(4, dualTargets.size)
        assertTrue(dualTargets.any { it.address.address.size == 4 })
        assertTrue(dualTargets.any { it.address.address.size == 16 })

        // A refused connection still received a response.
        assertEquals(CorroborationOutcome.REACHABLE, classifyConnectThrowable(ConnectException("failed to connect: ECONNREFUSED")))
        assertEquals(CorroborationOutcome.UNREACHABLE, classifyConnectThrowable(SocketTimeoutException("connect timed out")))

        assertEquals(
            CorroborationOutcome.REACHABLE,
            aggregateCorroborationOutcomes(listOf(CorroborationOutcome.UNREACHABLE, CorroborationOutcome.REACHABLE)),
        )
        assertEquals(
            CorroborationOutcome.INCONCLUSIVE,
            aggregateCorroborationOutcomes(listOf(CorroborationOutcome.UNREACHABLE, CorroborationOutcome.INCONCLUSIVE)),
        )
        assertEquals(
            CorroborationOutcome.INCONCLUSIVE,
            aggregateCorroborationOutcomes(emptyList()),
        )
        assertEquals(
            CorroborationOutcome.UNREACHABLE,
            aggregateCorroborationOutcomes(listOf(CorroborationOutcome.UNREACHABLE, CorroborationOutcome.UNREACHABLE)),
        )
    }

    @Test
    fun recentLogPollingAvoidsRedundantJniReadsAndThrottlesWhenRingIsFull() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(handle = 7001L, cellularSuspended = false, nowMs = 1_000L, wallNowMs = 1_000L)

        assertFalse(detector.shouldPollRecentLogs(nowMs = 10_000L, logCount = 0, hasActivity = true))
        assertFalse(detector.shouldPollRecentLogs(nowMs = 4_000L, logCount = 50, hasActivity = true))

        assertTrue(detector.shouldPollRecentLogs(nowMs = 10_000L, logCount = 50, hasActivity = true))
        assertFalse(detector.shouldPollRecentLogs(nowMs = 15_000L, logCount = 55, hasActivity = true))
        // An unchanged count below capacity means there are no new entries.
        assertFalse(detector.shouldPollRecentLogs(nowMs = 20_000L, logCount = 50, hasActivity = true))
        assertTrue(detector.shouldPollRecentLogs(nowMs = 20_000L, logCount = 55, hasActivity = true))

        // A full ring can change without growing. Poll it less often when idle.
        assertTrue(detector.shouldPollRecentLogs(nowMs = 30_000L, logCount = 1000, hasActivity = true))
        assertFalse(detector.shouldPollRecentLogs(nowMs = 40_000L, logCount = 1000, hasActivity = false))
        assertTrue(detector.shouldPollRecentLogs(nowMs = 50_000L, logCount = 1000, hasActivity = false))
    }

    private fun timeout(ms: Long) = CoreLogEntry(
        timestampMs = ms,
        level = 2,
        message = "using outbound/direct[direct]: dial tcp: i/o timeout",
    )

    @Test
    fun oldTimeoutsCannotCrossRecoveryOrExtendTheirLifetime() {
        val detector = UnderlyingDataStallDetector()
        val offset = 1_700_000_000_000L
        detector.onActiveNetworkChanged(1L, false, 1_000L, offset + 1_000L)
        detector.onTrafficTick(8_000L, 0L, 1_000L)
        val old = listOf(3_000L, 4_000L, 5_000L).map { timeout(offset + it) }
        assertNull(detector.onRecentLogBatch(old, offset + 14_000L, 14_000L))
        val batch = listOf(timeout(offset + 9_000L), timeout(offset + 10_000L))
        assertNull(detector.onRecentLogBatch(batch, offset + 20_000L, 20_000L))
        assertNull(detector.onRecentLogBatch(batch + timeout(offset + 31_000L), offset + 31_000L, 31_000L))
    }

    @Test
    fun idleTicksAndInconclusiveResultsCannotReuseUplinkBursts() {
        val detector = UnderlyingDataStallDetector()
        detector.onActiveNetworkChanged(1L, false, 1_000L, 1_000L)
        for (ms in 2_000L..4_000L step 1_000L) {
            assertNull(detector.onTrafficTick(ms, 1_000L, 0L).second)
        }
        // Even a burst near the threshold needs a fresh upload to trigger a check.
        assertNull(detector.onTrafficTick(7_000L, 1_000L, 0L).second)
        assertNull(detector.onTrafficTick(12_000L, 0L, 0L).second)
        assertNull(detector.onTrafficTick(28_000L, 1_000L, 0L).second)
        assertNull(detector.onTrafficTick(33_000L, 1_000L, 0L).second)
        val probe = requireNotNull(detector.onTrafficTick(38_000L, 1_000L, 0L).second)
        assertNull(detector.onCorroborationResult(probe, CorroborationOutcome.INCONCLUSIVE, 39_000L))
        assertNull(detector.onTrafficTick(60_000L, 0L, 0L).second)
    }

    @Test
    fun nonCellularNetworkCannotStartProbesAndSameHandleResetInvalidatesQueuedReport() {
        val detector = UnderlyingDataStallDetector()
        val entries = listOf(timeout(5_000L), timeout(6_000L), timeout(7_000L))
        detector.onActiveNetworkChanged(1L, null, 1_000L, 1_000L)
        assertFalse(detector.shouldPollRecentLogs(8_000L, 3, true))
        assertNull(detector.onRecentLogBatch(entries, 8_000L, 8_000L))

        detector.onActiveNetworkChanged(2L, false, 2_000L, 2_000L)
        val probe = requireNotNull(detector.onRecentLogBatch(entries, 8_000L, 8_000L))
        assertTrue(detector.isCurrent(probe))
        val report = requireNotNull(detector.onCorroborationResult(probe, CorroborationOutcome.UNREACHABLE, 10_500L))
        assertFalse(detector.isCurrent(probe))
        assertTrue(detector.isCurrent(report))
        detector.onActiveNetworkChanged(2L, false, 11_000L, 11_000L, reset = true)
        assertFalse(detector.isCurrent(report))
        assertFalse(detector.shouldPollRecentLogs(30_000L, 6, true))
    }

    @Test
    fun lateCompletionCannotConsumePendingProbeAfterNetworkChange() {
        val detector = UnderlyingDataStallDetector()
        fun startProbe(handle: Long, start: Long): StallProbeRequest {
            detector.onActiveNetworkChanged(handle, false, start, start)
            val logs = (1L..3L).map { timeout(start + it * 100L) }
            return requireNotNull(detector.onRecentLogBatch(logs, start + 400L, start + 400L))
        }

        val old = startProbe(1L, 1_000L)
        val current = startProbe(2L, 2_000L)
        assertNull(detector.onCorroborationResult(old, CorroborationOutcome.UNREACHABLE, 3_000L))
        assertTrue(detector.isCurrent(current))
        val report = requireNotNull(detector.onCorroborationResult(current, CorroborationOutcome.UNREACHABLE, 4_900L))
        assertEquals(2L, report.handle)
        assertFalse(report.hasConnectivity)
    }

    @Test
    fun localSocketFailureIsNotCellularOutageEvidence() {
        assertEquals(CorroborationOutcome.INCONCLUSIVE, classifyConnectThrowable(SocketException("EPERM")))
        assertEquals(CorroborationOutcome.INCONCLUSIVE, classifyConnectThrowable(ConnectException("EACCES")))
        assertTrue(selectCorroborationTargets(hasIpv4 = false, hasGlobalIpv6 = false).isEmpty())
    }
}
