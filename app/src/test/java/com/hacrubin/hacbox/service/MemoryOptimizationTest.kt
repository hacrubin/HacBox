package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.StartCoreDecision
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.NativeApiSettings
import com.hacrubin.hacbox.decideStartCoreAction
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardActivity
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
}
