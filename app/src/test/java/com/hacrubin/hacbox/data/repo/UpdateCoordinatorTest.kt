package com.hacrubin.hacbox.data.repo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class UpdateCoordinatorTest {

    private fun successResult(version: String = "9.9.9"): Result<AppUpdateResult> = Result.success(
        AppUpdateResult(
            checkedAt = "2026-12-18T12:00:00Z",
            app = AppReleaseInfo(
                latestTag = "v$version",
                latestVersion = version,
                versionCode = 99999,
            ),
        ),
    )

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }

    @Test
    fun evaluateAutoCheck_enforcesCooldownsBackoffClockRollbackAndBusyGuards() {
        val hour = 60L * 60L * 1000L
        val minute = 60L * 1000L
        val base = 100 * hour

        // Within 12h success cooldown -> every auto trigger is skipped
        for (trigger in AutoCheckTrigger.entries) {
            val decision = UpdateCoordinator.evaluateAutoCheck(
                trigger = trigger,
                proxyPort = 7890,
                nowMs = base + 11 * hour,
                lastSuccessAtMs = base,
                lastAutoAttemptAtMs = base,
                lastAutoFailed = false,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = false,
            )
            assertFalse(decision.shouldStart)
            assertFalse(decision.queueProxyRetry)
        }

        // After 12h -> foreground trigger runs
        assertTrue(
            UpdateCoordinator.evaluateAutoCheck(
                trigger = AutoCheckTrigger.FOREGROUND,
                proxyPort = null,
                nowMs = base + 12 * hour,
                lastSuccessAtMs = base,
                lastAutoAttemptAtMs = base,
                lastAutoFailed = false,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = false,
            ).shouldStart,
        )

        // Clock rollback must not permanently suppress auto checks
        assertTrue(
            UpdateCoordinator.evaluateAutoCheck(
                trigger = AutoCheckTrigger.FOREGROUND,
                proxyPort = null,
                nowMs = base - hour,
                lastSuccessAtMs = base,
                lastAutoAttemptAtMs = base,
                lastAutoFailed = false,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = false,
            ).shouldStart,
        )

        // After unproxied failure: FOREGROUND backs off for 10m, but PROXY_CONNECTED fires immediately
        assertFalse(
            UpdateCoordinator.evaluateAutoCheck(
                trigger = AutoCheckTrigger.FOREGROUND,
                proxyPort = null,
                nowMs = base + 3 * minute,
                lastSuccessAtMs = 0L,
                lastAutoAttemptAtMs = base,
                lastAutoFailed = true,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = false,
            ).shouldStart,
        )
        assertTrue(
            UpdateCoordinator.evaluateAutoCheck(
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                proxyPort = 7890,
                nowMs = base + 5_000L,
                lastSuccessAtMs = 0L,
                lastAutoAttemptAtMs = base,
                lastAutoFailed = true,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = false,
            ).shouldStart,
        )

        // Active download blocks all auto checks
        assertFalse(
            UpdateCoordinator.evaluateAutoCheck(
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                proxyPort = 7890,
                nowMs = base + 20 * hour,
                lastSuccessAtMs = 0L,
                lastAutoAttemptAtMs = 0L,
                lastAutoFailed = true,
                lastProxyRetryAtMs = 0L,
                proxyRetryUsedSinceLastSuccess = false,
                checking = false,
                activeCheckUsedProxy = false,
                downloadActive = true,
            ).shouldStart,
        )
    }

    @Test
    fun proxyConnectedRetriesImmediatelyAfterUnproxiedFailureAndRespectsCooldownAfterSuccess() = runBlocking {
        val dir = Files.createTempDirectory("hacbox-update-coord-1").toFile()
        try {
            val clock = AtomicLong(1_000_000_000L)
            val ports = CopyOnWriteArrayList<Int?>()
            val coordinator = UpdateCoordinator(
                dir = dir,
                checker = { port ->
                    ports.add(port)
                    if (port == null) Result.failure(IOException("direct blocked")) else successResult("2.3.4")
                },
                nowMs = { clock.get() },
            )

            // 1) Initial startup check without proxy fails
            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.STARTUP)
            waitUntil { ports.size == 1 && !coordinator.checking.value }
            assertEquals(listOf<Int?>(null), ports.toList())
            assertEquals(0L, coordinator.state.value.checkedAt)

            // 2) Rapid foreground return within 10m is throttled
            clock.addAndGet(30_000L)
            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.FOREGROUND)
            delay(80L)
            assertEquals(1, ports.size)

            // 3) Proxy connects 5 seconds later -> retries immediately via proxy and succeeds
            clock.addAndGet(5_000L)
            coordinator.checkAutoIfDue(proxyPort = 7890, trigger = AutoCheckTrigger.PROXY_CONNECTED)
            waitUntil { ports.size == 2 && !coordinator.checking.value }
            assertEquals(listOf(null, 7890), ports.toList())
            assertEquals("2.3.4", coordinator.state.value.result?.app?.latestVersion)
            assertEquals(clock.get(), coordinator.state.value.checkedAt)

            // 4) Subsequent triggers within 12h are skipped
            clock.addAndGet(6L * 60L * 60L * 1000L)
            coordinator.checkAutoIfDue(proxyPort = 7890, trigger = AutoCheckTrigger.FOREGROUND)
            coordinator.checkAutoIfDue(proxyPort = 7890, trigger = AutoCheckTrigger.PROXY_CONNECTED)
            delay(80L)
            assertEquals(2, ports.size)

            // 5) After 12h -> foreground check runs again
            clock.addAndGet(6L * 60L * 60L * 1000L)
            coordinator.checkAutoIfDue(proxyPort = 7890, trigger = AutoCheckTrigger.FOREGROUND)
            waitUntil { ports.size == 3 && !coordinator.checking.value }
            assertEquals(listOf(null, 7890, 7890), ports.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun proxyConnectedQueuesFollowUpWhileUnproxiedStartupCheckIsStillInFlight() = runBlocking {
        val dir = Files.createTempDirectory("hacbox-update-coord-2").toFile()
        try {
            val clock = AtomicLong(2_000_000_000L)
            val startedDirect = CompletableDeferred<Unit>()
            val releaseDirect = CompletableDeferred<Unit>()
            val ports = CopyOnWriteArrayList<Int?>()

            val coordinator = UpdateCoordinator(
                dir = dir,
                checker = { port ->
                    ports.add(port)
                    if (port == null) {
                        startedDirect.complete(Unit)
                        releaseDirect.await()
                        Result.failure(IOException("direct timeout"))
                    } else {
                        successResult("3.0.0")
                    }
                },
                nowMs = { clock.get() },
            )

            // Direct startup check stalls in flight
            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.STARTUP)
            withTimeout(2_000L) { startedDirect.await() }

            // User connects VPN while direct startup check is still timing out
            clock.addAndGet(3_000L)
            coordinator.checkAutoIfDue(proxyPort = 2080, trigger = AutoCheckTrigger.PROXY_CONNECTED)
            assertEquals(1, ports.size)

            // Once direct startup fails, queued proxy retry automatically runs and succeeds
            releaseDirect.complete(Unit)
            waitUntil { ports.size == 2 && !coordinator.checking.value }
            assertEquals(listOf(null, 2080), ports.toList())
            assertEquals("3.0.0", coordinator.state.value.result?.app?.latestVersion)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun disablingAutoCheckCancelsQueuedProxyFollowUp() = runBlocking {
        val dir = Files.createTempDirectory("hacbox-update-coord-3").toFile()
        try {
            val clock = AtomicLong(3_000_000_000L)
            val startedDirect = CompletableDeferred<Unit>()
            val releaseDirect = CompletableDeferred<Unit>()
            val allowAuto = AtomicBoolean(true)
            val ports = CopyOnWriteArrayList<Int?>()

            val coordinator = UpdateCoordinator(
                dir = dir,
                checker = { port ->
                    ports.add(port)
                    if (port == null) {
                        startedDirect.complete(Unit)
                        releaseDirect.await()
                        Result.failure(IOException("direct timeout"))
                    } else {
                        successResult("3.1.0")
                    }
                },
                nowMs = { clock.get() },
            )

            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.STARTUP)
            withTimeout(2_000L) { startedDirect.await() }
            coordinator.checkAutoIfDue(
                proxyPort = 2080,
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                canAutoCheck = { allowAuto.get() },
            )

            // User turns off autoCheckUpdate before direct request settles
            allowAuto.set(false)
            coordinator.clearPendingAutoRetries()
            releaseDirect.complete(Unit)
            waitUntil { !coordinator.checking.value }
            delay(100L)
            assertEquals(listOf<Int?>(null), ports.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun queuedProxyFollowUpReadsLivePortAndCancelsOnDisconnectOrDirect() = runBlocking {
        val dir = Files.createTempDirectory("hacbox-update-coord-4").toFile()
        try {
            val clock = AtomicLong(4_000_000_000L)
            val startedDirect = CompletableDeferred<Unit>()
            val releaseDirect = CompletableDeferred<Unit>()
            val livePort = AtomicLong(2080L)
            val ports = CopyOnWriteArrayList<Int?>()

            val coordinator = UpdateCoordinator(
                dir = dir,
                checker = { port ->
                    ports.add(port)
                    if (port == null) {
                        startedDirect.complete(Unit)
                        releaseDirect.await()
                        Result.failure(IOException("direct blocked"))
                    } else {
                        successResult("4.0.0")
                    }
                },
                nowMs = { clock.get() },
            )

            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.STARTUP)
            withTimeout(2_000L) { startedDirect.await() }
            coordinator.checkAutoIfDue(
                proxyPort = 2080,
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                resolveProxyPort = { livePort.get().toInt().takeIf { it > 0 } },
            )

            // Disconnect before the in-flight direct check finishes -> queued proxy retry must abort without calling stale port 2080.
            livePort.set(0L)
            releaseDirect.complete(Unit)
            waitUntil { !coordinator.checking.value }
            delay(100L)
            assertEquals(listOf<Int?>(null), ports.toList())

            // Reconnecting later on a different port (7890) still has its retry slot available and uses 7890.
            livePort.set(7890L)
            coordinator.checkAutoIfDue(
                proxyPort = 7890,
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                resolveProxyPort = { livePort.get().toInt().takeIf { it > 0 } },
            )
            waitUntil { ports.size == 2 && !coordinator.checking.value }
            assertEquals(listOf(null, 7890), ports.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun silentCheckDoesNotBlockPrepareAndInstallingSkipsAutoChecks(): Unit = runBlocking {
        val dir = Files.createTempDirectory("hacbox-update-coord-5").toFile()
        try {
            val clock = AtomicLong(5_000_000_000L)
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val calls = CopyOnWriteArrayList<Int?>()

            val coordinator = UpdateCoordinator(
                dir = dir,
                checker = { port ->
                    calls.add(port)
                    started.complete(Unit)
                    gate.await()
                    successResult("5.0.0")
                },
                nowMs = { clock.get() },
            )

            // Installing skips auto checks completely.
            coordinator.setInstalling(true)
            coordinator.checkAutoIfDue(proxyPort = 7890, trigger = AutoCheckTrigger.STARTUP)
            delay(80L)
            assertTrue(calls.isEmpty())
            coordinator.setInstalling(false)

            // Silent check in flight must not block user-initiated download preparation.
            coordinator.checkAutoIfDue(proxyPort = null, trigger = AutoCheckTrigger.STARTUP)
            withTimeout(2_000L) { started.await() }
            val apk = ApkAssetInfo(
                assetId = "99",
                name = "HacBox-v5.0.0-arm64-v8a.apk",
                size = 1024L,
                downloadUrl = "https://github.com/hacrubin/HacBox/releases/download/v5.0.0/HacBox-v5.0.0-arm64-v8a.apk",
                sha256 = "a".repeat(64),
            )
            coordinator.prepare(apk)
            assertFalse(coordinator.checking.value)
            assertEquals(DownloadPhase.PAUSED, coordinator.state.value.download.phase)
            gate.complete(Unit)
        } finally {
            dir.deleteRecursively()
        }
    }
}
