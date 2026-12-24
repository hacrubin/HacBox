package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.StartCoreDecision
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.NativeApiSettings
import com.hacrubin.hacbox.data.repo.sameProbeTarget
import com.hacrubin.hacbox.decideStartCoreAction
import com.hacrubin.hacbox.ui.screens.TrafficQuery
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardActivity
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class MemoryOptimizationTest {

    @Test
    fun lastGoodRuntimeGzipRoundtripCompressesLargeConfigLosslessly() {
        val sb = StringBuilder()
        sb.append("{\"outbounds\":[")
        repeat(250) { idx ->
            if (idx > 0) sb.append(',')
            sb.append("{\"tag\":\"node_").append(idx)
                .append("\",\"type\":\"vless\",\"server\":\"edge-").append(idx)
                .append(".example.invalid\",\"server_port\":443,\"remark\":\"日本节点 ").append(idx).append("\"}")
        }
        sb.append("]}")
        val original = sb.toString()

        val compressed = HacBoxVpnService.compressUtf8Gzip(original)
        assertTrue(
            "Expected GZIP payload (${compressed.size}B) to be much smaller than raw UTF-8 (${original.toByteArray().size}B)",
            compressed.size < original.toByteArray().size / 5,
        )
        assertEquals(original, HacBoxVpnService.decompressUtf8Gzip(compressed))
    }

    @Test
    fun coreBridgePassiveCallsStayLazyWithoutLoadingNativeLib() {
        CoreBridge.clearLogs()
        assertFalse(CoreBridge.isLoaded())
        assertEquals(BuildConfig.SING_BOX_VERSION, CoreBridge.singBoxVersion())
        assertTrue(CoreBridge.version().contains(BuildConfig.SING_BOX_VERSION))
        assertFalse(CoreBridge.isRunning())
        assertTrue(CoreBridge.getConnections().isEmpty())
        assertTrue(CoreBridge.getOutboundGroups().isEmpty())
        assertTrue(CoreBridge.getRecentLogs().isEmpty())
        CoreBridge.trimMemory()
        CoreBridge.checkMemoryPressure()
        assertFalse("Passive calls must not eagerly load libhacboxcore.so", CoreBridge.isLoaded())
    }

    @Test
    fun coreBridgePreInitLogHandoffDiscardsClearedLogsAndPreservesPostClearLogs() {
        val prevListener = CoreBridge.preInitLogListener
        try {
            CoreBridge.resetInitializationForTest()
            val observed = mutableListOf<Pair<Int, String>>()
            CoreBridge.preInitLogListener = { level, msg -> observed.add(level to msg) }

            repeat(70) { idx ->
                CoreBridge.appendLog(2, "pre-init-error-$idx")
            }
            assertFalse("Pre-init logging must not load libhacboxcore.so", CoreBridge.isLoaded())
            val recent = CoreBridge.getRecentLogs()
            assertEquals(64, recent.size)
            assertEquals("pre-init-error-6", recent.first().message)
            assertEquals("pre-init-error-69", recent.last().message)
            assertEquals(64, CoreBridge.preInitLogCount())
            assertEquals(70, observed.size)

            CoreBridge.clearLogs()
            assertTrue(CoreBridge.getRecentLogs().isEmpty())
            assertEquals(0, CoreBridge.preInitLogCount())

            // Scenario A: clearLogs() mid-handoff must prevent pre-clear entries from reappearing
            // while preserving post-clear entries appended during handoff.
            CoreBridge.appendLog(2, "first")
            CoreBridge.appendLog(2, "second")
            val nativeLines = CopyOnWriteArrayList<String>()
            val firstWriteStarted = CountDownLatch(1)
            val allowFirstWriteToFinish = CountDownLatch(1)
            val initThread = Thread {
                CoreBridge.runPreInitLogHandoff(
                    appendNative = { _, msg ->
                        if (msg == "first") {
                            firstWriteStarted.countDown()
                            assertTrue(allowFirstWriteToFinish.await(5, TimeUnit.SECONDS))
                        }
                        nativeLines.add(msg)
                    },
                    clearNative = { nativeLines.clear() },
                )
            }
            initThread.start()
            assertTrue(firstWriteStarted.await(5, TimeUnit.SECONDS))
            try {
                assertFalse("Must not publish loaded before handoff completes", CoreBridge.isLoaded())
                assertEquals(2, CoreBridge.getRecentLogs().size)
                CoreBridge.clearLogsWithNative { nativeLines.clear() }
                assertEquals(0, CoreBridge.getRecentLogs().size)
                CoreBridge.appendLog(2, "after-clear")
                assertEquals(1, CoreBridge.getRecentLogs().size)
            } finally {
                allowFirstWriteToFinish.countDown()
            }
            initThread.join(5_000L)
            assertFalse(initThread.isAlive)
            assertTrue(CoreBridge.isLoaded())
            assertEquals(listOf("after-clear"), nativeLines.toList())
        } finally {
            CoreBridge.resetInitializationForTest()
            CoreBridge.preInitLogListener = prevListener
        }
    }

    @Test
    fun boundedProviderSyncEnforcesDeadlineOverBlockingCallAndRetriesWarmingUp() = runBlocking {
        // 1. A 700ms blocking call must time out near 150ms without waiting for the blocked thread.
        val blockedReleased = CountDownLatch(1)
        val elapsedMs = measureTimeMillis {
            val res = SingBoxDashboardActivity.executeBoundedProviderSync(
                timeoutMs = 150L,
                clockMs = System::currentTimeMillis,
            ) {
                Thread.sleep(700L)
                blockedReleased.countDown()
                SingBoxDashboardActivity.ProviderSyncResult.Ready(
                    SingBoxDashboardActivity.buildRuntimeSnapshot(
                        persistedDashboardEnabled = true,
                        coreState = CoreState.RUNNING,
                        appliedNative = CoreController.AppliedNativeController(
                            active = true,
                            port = 9091,
                            dashboardReady = true,
                            secret = "late",
                            runEpoch = 1L,
                            credentialVersion = 1L,
                        ),
                        processToken = "proc-slow",
                        processStartElapsedMs = 100L,
                        snapshotSeq = 1L,
                    ),
                )
            }
            assertEquals(SingBoxDashboardActivity.ProviderSyncResult.Failed, res)
        }
        assertTrue("Expected caller deadline ~150ms, waited ${elapsedMs}ms", elapsedMs < 450L)
        assertEquals(1L, blockedReleased.count)

        // 2. WarmingUp responses retry within deadline and succeed once main process is ready.
        val attempts = AtomicInteger(0)
        val expected = SingBoxDashboardActivity.buildRuntimeSnapshot(
            persistedDashboardEnabled = true,
            coreState = CoreState.STOPPED,
            appliedNative = CoreController.AppliedNativeController(),
            processToken = "proc-ready",
            processStartElapsedMs = 200L,
            snapshotSeq = 1L,
        )
        val warmed = SingBoxDashboardActivity.executeBoundedProviderSync(
            timeoutMs = 1_000L,
            warmingRetryDelayMs = 20L,
            clockMs = System::currentTimeMillis,
        ) {
            if (attempts.incrementAndGet() < 3) {
                SingBoxDashboardActivity.ProviderSyncResult.WarmingUp
            } else {
                SingBoxDashboardActivity.ProviderSyncResult.Ready(expected)
            }
        }
        assertEquals(SingBoxDashboardActivity.ProviderSyncResult.Ready(expected), warmed)
        assertEquals(3, attempts.get())
    }

    @Test
    fun startCoreDecisionNeverStopsRunningOrStartingCore() {
        assertEquals(StartCoreDecision.START_NOW, decideStartCoreAction(CoreState.STOPPED, needsVpnPermission = false))
        assertEquals(StartCoreDecision.REQUEST_VPN_PERMISSION, decideStartCoreAction(CoreState.STOPPED, needsVpnPermission = true))
        assertEquals(StartCoreDecision.IGNORE_ALREADY_ACTIVE, decideStartCoreAction(CoreState.STARTING, needsVpnPermission = false))
        assertEquals(StartCoreDecision.IGNORE_ALREADY_ACTIVE, decideStartCoreAction(CoreState.STARTING, needsVpnPermission = true))
        assertEquals(StartCoreDecision.IGNORE_ALREADY_ACTIVE, decideStartCoreAction(CoreState.RUNNING, needsVpnPermission = false))
        assertEquals(StartCoreDecision.IGNORE_ALREADY_ACTIVE, decideStartCoreAction(CoreState.RUNNING, needsVpnPermission = true))
        assertEquals(StartCoreDecision.WAIT_FOR_STOP, decideStartCoreAction(CoreState.STOPPING, needsVpnPermission = false))
        assertEquals(StartCoreDecision.WAIT_FOR_STOP, decideStartCoreAction(CoreState.STOPPING, needsVpnPermission = true))
    }

    @Test
    fun dashboardRuntimeSnapshotUsesAppliedInstanceOnlyAndRejectsStaleUpdates() {
        val appliedEpoch1 = CoreController.AppliedNativeController(
            active = true,
            port = 9091,
            dashboardReady = true,
            secret = "applied-secret-1",
            runEpoch = 1L,
        )
        val live1 = SingBoxDashboardActivity.buildRuntimeSnapshot(
            persistedDashboardEnabled = true,
            coreState = CoreState.RUNNING,
            appliedNative = appliedEpoch1,
            processToken = "proc-A",
            processStartElapsedMs = 1_000L,
            snapshotSeq = 10L,
        )
        assertTrue(live1.runtimeReady)
        assertEquals(9091, live1.port)
        assertEquals("applied-secret-1", live1.secret)
        assertEquals(1L, live1.runEpoch)

        // Stopped / starting snapshots never expose port or secret.
        val stopped = SingBoxDashboardActivity.buildRuntimeSnapshot(
            persistedDashboardEnabled = true,
            coreState = CoreState.STOPPED,
            appliedNative = appliedEpoch1,
            processToken = "proc-A",
            processStartElapsedMs = 1_000L,
            snapshotSeq = 11L,
        )
        assertFalse(stopped.runtimeReady)
        assertEquals(0, stopped.port)
        assertEquals("", stopped.secret)

        // Missing bundle hides secret while reporting missingBundleOnly.
        val missingBundle = SingBoxDashboardActivity.buildRuntimeSnapshot(
            persistedDashboardEnabled = true,
            coreState = CoreState.RUNNING,
            appliedNative = appliedEpoch1.copy(dashboardReady = false),
            processToken = "proc-A",
            processStartElapsedMs = 1_000L,
            snapshotSeq = 12L,
        )
        assertFalse(missingBundle.runtimeReady)
        assertTrue(missingBundle.missingBundleOnly)
        assertEquals(0, missingBundle.port)
        assertEquals("", missingBundle.secret)

        // Same process ordering: strictly monotonic snapshotSeq.
        assertFalse(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(stopped, live1))
        assertFalse(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(stopped, stopped))
        assertTrue(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(live1, stopped))

        // Main process restart: newer processStartElapsedMs supersedes older process even with seq=1.
        val restartedMain = SingBoxDashboardActivity.buildRuntimeSnapshot(
            persistedDashboardEnabled = true,
            coreState = CoreState.STOPPED,
            appliedNative = CoreController.AppliedNativeController(),
            processToken = "proc-B",
            processStartElapsedMs = 5_000L,
            snapshotSeq = 1L,
        )
        assertTrue(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(stopped, restartedMain))
        // Stale delayed broadcast from dead proc-A must be rejected after proc-B sync.
        assertFalse(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(restartedMain, stopped))

        // Merging sync response with staged mid-sync broadcast preserves newer updates and drops stale ones.
        assertEquals(stopped, SingBoxDashboardActivity.mergeSyncAndPendingBroadcast(synced = live1, pendingBroadcast = stopped))
        assertEquals(stopped, SingBoxDashboardActivity.mergeSyncAndPendingBroadcast(synced = stopped, pendingBroadcast = live1))
        assertEquals(restartedMain, SingBoxDashboardActivity.mergeSyncAndPendingBroadcast(synced = restartedMain, pendingBroadcast = stopped))

        // Unified ordering rejects a late sync response from dead proc-A after proc-B was already synced.
        val lateFromProcA = live1.copy(snapshotSeq = 99L)
        assertFalse(SingBoxDashboardActivity.shouldAcceptRuntimeUpdate(restartedMain, lateFromProcA))

        // Session key stays stable across resyncs (snapshotSeq excluded) and distinguishes process restarts & credential changes.
        val keyA1 = SingBoxDashboardActivity.WebViewSessionKey("proc-A", 9091, 1L, 1L, 0)
        val keyA1Same = SingBoxDashboardActivity.WebViewSessionKey("proc-A", 9091, 1L, 1L, 0)
        val keyB1 = SingBoxDashboardActivity.WebViewSessionKey("proc-B", 9091, 1L, 1L, 0)
        val keyA1Cred2 = SingBoxDashboardActivity.WebViewSessionKey("proc-A", 9091, 1L, 2L, 0)
        assertEquals(keyA1, keyA1Same)
        assertNotEquals(keyA1, keyB1)
        assertNotEquals(keyA1, keyA1Cred2)
    }

    @Test
    fun singBoxDashboardRuntimeReadyMatchesActiveNativeController() {
        val settings = AppSettings(
            externalController = ExternalControllerSettings(
                native = NativeApiSettings(enabled = true, dashboard = true, port = 9091, secret = "s3cr3t"),
            ),
        )
        val readyStatus = ActiveControllerStatus(
            nativeActive = true,
            nativePort = 9091,
            nativeDashboardReady = true,
            runEpoch = 3L,
        )
        assertTrue(SingBoxDashboardActivity.isRuntimeReady(settings, CoreState.RUNNING, readyStatus))
        assertFalse(SingBoxDashboardActivity.isRuntimeReady(settings, CoreState.STOPPED, readyStatus))
        assertFalse(
            SingBoxDashboardActivity.isRuntimeReady(
                settings,
                CoreState.RUNNING,
                readyStatus.copy(nativePort = 9092),
            ),
        )
        assertFalse(
            SingBoxDashboardActivity.isRuntimeReady(
                settings,
                CoreState.RUNNING,
                readyStatus.copy(nativeDashboardReady = false),
            ),
        )
    }

    @Test
    fun profileTestTrackerIsolatesOverlappingTasks() {
        val tracker = ProfileTestTracker()
        val taskA = tracker.start(listOf(1L, 2L, 3L))
        val taskB = tracker.start(listOf(2L, 4L))
        assertEquals(setOf(1L, 2L, 3L, 4L), tracker.testingProfileIds.value)

        // Marking node 2 done in taskA must not clear node 2 while taskB still owns it.
        tracker.markDone(taskA, listOf(1L, 2L))
        assertEquals(setOf(2L, 3L, 4L), tracker.testingProfileIds.value)

        // Finishing taskA must keep taskB's nodes active.
        tracker.finish(taskA)
        assertEquals(setOf(2L, 4L), tracker.testingProfileIds.value)

        tracker.markDone(taskB, listOf(2L))
        assertEquals(setOf(4L), tracker.testingProfileIds.value)

        tracker.finish(taskB)
        assertEquals(emptySet<Long>(), tracker.testingProfileIds.value)
    }

    @Test
    fun consumeBatchedChannelDrainsAllResultsWithoutLossAndCommitsBeforeSpinnerClear() = runBlocking {
        val tracker = ProfileTestTracker()
        val total = 64
        val ids = (1L..total.toLong()).toList()
        val taskId = tracker.start(ids)
        val channel = Channel<Pair<Long, Int>>(Channel.UNLIMITED)
        val committed = HashMap<Long, Int>()
        val orderViolations = AtomicInteger(0)

        val consumer = launch {
            consumeBatchedChannel(channel, windowMs = 30L) { batch ->
                // Simulate async Room commit taking longer than one window.
                delay(20L)
                for ((id, ms) in batch) {
                    // Spinner must still be active until DB commit completes.
                    if (id !in tracker.testingProfileIds.value) {
                        orderViolations.incrementAndGet()
                    }
                    committed[id] = ms
                }
                tracker.markDone(taskId, batch.keys)
            }
        }

        // Emit rapid bursts and immediately close while a commit is in flight.
        for (id in ids) {
            channel.trySend(id to (id.toInt() * 5))
            if (id % 17L == 0L) delay(5L)
        }
        channel.close()
        consumer.join()
        tracker.finish(taskId)

        assertEquals(0, orderViolations.get())
        assertEquals(total, committed.size)
        for (id in ids) {
            assertEquals(id.toInt() * 5, committed[id])
        }
        assertEquals(emptySet<Long>(), tracker.testingProfileIds.value)
    }

    @Test
    fun probeWindowBoundaryDoesNotConsumeAndDiscardTheNextSample() = runBlocking {
        val channel = Channel<Pair<Int, Int>>(Channel.UNLIMITED)
        val result = mutableListOf<Int>()
        val consumer = launch {
            consumeBatchedChannel(channel, windowMs = 2) { batch ->
                delay(1)
                result.addAll(batch.values)
            }
        }
        for (i in 1..160) {
            channel.send(i to i)
            if (i % 2 == 0) delay(2) else kotlinx.coroutines.yield()
        }
        channel.close()
        consumer.join()
        assertEquals((1..160).toList(), result)
    }

    @Test
    fun probeFailureRetriesBeforeClearingOnlyTheCompletedChild() = runBlocking {
        val tracker = ProfileTestTracker()
        val task = tracker.start(listOf(1L, 2L))
        var attempts = 0
        commitProbeBatch({
            assertEquals(setOf(1L, 2L), tracker.testingProfileIds.value)
            if (++attempts < 3) throw java.io.IOException()
        }, { throw it }) { tracker.markDone(task, listOf(1L)) }
        assertEquals(3, attempts)
        assertEquals(setOf(2L), tracker.testingProfileIds.value)
        var failures = 0
        attempts = 0
        commitProbeBatch({
            attempts++
            throw java.io.IOException()
        }, { failures++ }) { error("failed write acknowledged") }
        assertEquals(3, attempts)
        assertEquals(1, failures)
        tracker.finish(task)
        assertTrue(tracker.testingProfileIds.value.isEmpty())
    }

    @Test
    fun cancelledProducerDrainsAlreadyQueuedProbeResults() = runBlocking {
        val channel = Channel<Pair<Int, Int>>(Channel.UNLIMITED)
        val delivered = mutableListOf<Int>()
        val queued = kotlinx.coroutines.CompletableDeferred<Unit>()
        val consumer = launch {
            consumeBatchedChannel(channel) { batch ->
                delay(5L)
                delivered.addAll(batch.values)
            }
        }
        val producer = launch {
            try {
                repeat(80) { channel.send(it to it) }
                queued.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            } finally {
                channel.close()
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { consumer.join() }
            }
        }
        queued.await()
        producer.cancel()
        producer.join()
        assertEquals((0 until 80).toList(), delivered)
    }

    @Test
    fun sameTagFromRestartCannotBeReleasedByTheOldPolicyTask() {
        val tracker = PolicyTestTracker()
        val old = checkNotNull(tracker.start("A"))
        assertEquals(null, tracker.start("A"))
        tracker.reset()
        val fresh = checkNotNull(tracker.start("A"))
        tracker.finish("A", old)
        assertEquals(setOf("A"), tracker.tags.value)
        tracker.finish("A", fresh)
        assertTrue(tracker.tags.value.isEmpty())
    }

    @Test
    fun liveProbeAndRoomIdentityAgreeAfterEditsAndIdReuse() {
        val node = ProxyProfileEntity(id = 3, name = "n", groupId = 1, server = "a.invalid", latencyMs = 0)
        val run = ProbeRun(17, mapOf(node.id to node.probeIdentity()), node.id)
        val metadata = node.copy(name = "rename", latencyMs = 42, uplinkBytes = 8, orderIndex = 7)
        assertTrue(run.matches(metadata))
        assertTrue(node.sameProbeTarget(metadata))
        for (edited in listOf(
            node.copy(id = 4), node.copy(groupId = 2), node.copy(server = "b.invalid"),
            node.copy(serverPort = 8443), node.copy(protocol = "CUSTOM"), node.copy(configJson = """{"changed":true}"""),
        )) {
            assertFalse(run.matches(edited))
            assertFalse(node.sameProbeTarget(edited))
        }
    }

    @Test
    fun trafficQueryInvalidatesOverviewWhenHistoryIsClearedOrTheRangeChanges() {
        val day = TrafficQuery("2025-04-07", "2025-04-07", true, true, 0L, true)
        assertNotEquals(day, day.copy(from = "2025-04-01"))
        assertNotEquals(day, day.copy(through = "2025-04-08"))
        assertNotEquals(day, day.copy(hasHistory = false))
        assertNotEquals(day, day.copy(minBytes = 100))
        assertNotEquals(day, day.copy(direct = false))
        assertNotEquals(day, day.copy(proxy = false))
    }

    @Test
    fun rollbackDoesNotReviveDeletedOrRemappedNodesOrClobberANewerMode() {
        val old = AppSettings(
            selectedProfileId = 21L, selectedGroupId = 1L, lastProfileByGroup = mapOf(1L to 21L),
            outboundMode = OutboundMode.GLOBAL,
            overrideJson = """{"enabled":true,"appendRules":["MATCH,node:21"]}""",
        )
        val next = old.copy(
            selectedProfileId = 22L, selectedGroupId = 2L, lastProfileByGroup = mapOf(2L to 22L),
            outboundMode = OutboundMode.RULE, overrideJson = old.overrideJson.replace("21", "22"),
        )
        val nodes = mapOf(22L to 2L)
        val restored = next.copy(outboundMode = old.outboundMode)
        assertEquals(restored, rollbackRuntimeSelection(next, next, old, nodes, setOf(2L)))
        assertEquals(old, rollbackRuntimeSelection(next, next, old, nodes + (21L to 1L), setOf(1L, 2L)))
        val manual = next.copy(outboundMode = OutboundMode.DIRECT)
        assertEquals(manual, rollbackRuntimeSelection(manual, next, old, nodes, setOf(2L)))
        val synced = next.copy(lastAppliedSyncTxId = "new")
        assertEquals(synced, rollbackRuntimeSelection(synced, next, old, nodes, setOf(2L)))
        assertEquals(synced.copy(outboundMode = old.outboundMode),
            rollbackRuntimeSelection(synced, synced, old, nodes + (21L to 1L), setOf(1L, 2L)))
    }

    @Test
    fun probeBatchTouchesOnlyMatchingMembersAndResolvedChains() {
        val members = (1..1500).map { "node_$it" }
        val direct = OutboundGroupSnapshot(tag = "direct-only", all = listOf("direct"), delayMs = 7)
        val chain = OutboundGroupSnapshot(tag = "chain", all = listOf("group"), resolved = "node_4")
        val group = OutboundGroupSnapshot(tag = "group", all = members, resolved = "node_1")
        val batch = members.mapIndexed { i, tag -> tag to i + 10 }.toMap()
        val out = mergeProbeDelays(listOf(direct, chain, group), batch)
        assertTrue(direct === out[0])
        assertEquals(mapOf("node_4" to 13), out[1].delays)
        assertEquals(13, out[1].delayMs)
        assertEquals(10, out[2].delayMs)
        assertEquals(batch, out[2].delays)
        assertTrue(group.delays.isEmpty())
    }

    @Test
    fun slowTimeoutOrRetryCannotOverwriteANewerProbeSuccess() {
        val tracker = ProfileTestTracker()
        val slow = tracker.start(listOf(1L, 2L))
        assertTrue(tracker.canWrite(slow, 1L))
        val fresh = tracker.start(listOf(1L))
        assertFalse(tracker.canWrite(slow, 1L))
        assertTrue(tracker.canWrite(fresh, 1L))
        assertTrue(tracker.canWrite(slow, 2L))
        tracker.markDone(fresh, listOf(1L))
        tracker.finish(fresh)
        assertFalse(tracker.canWrite(slow, 1L))
        assertFalse(tracker.canWrite(fresh, 1L))
        tracker.finish(slow)
        assertFalse(tracker.canWrite(slow, 2L))
        assertTrue(tracker.testingProfileIds.value.isEmpty())
    }
}
