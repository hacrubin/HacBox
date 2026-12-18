package com.hacrubin.hacbox.ui.screens

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class InstalledAppsCacheTest {

    @Before
    fun setUp() {
        InstalledAppsCache.trimMemory(clearAppList = true)
    }

    @After
    fun tearDown() {
        InstalledAppsCache.trimMemory(clearAppList = true)
    }

    @Test
    fun incrementalRefreshPicksUpNewlyInstalledUpdatedAndUninstalledApps() = runBlocking {
        val initial = listOf(
            InstalledAppItem(label = "Existing App", packageName = "com.example.existing", isSystem = false, lastUpdateTime = 100L),
            InstalledAppItem(label = "Old Name", packageName = "com.example.updated", isSystem = false, lastUpdateTime = 200L),
            InstalledAppItem(label = "Removed App", packageName = "com.example.removed", isSystem = false, lastUpdateTime = 300L),
            InstalledAppItem(label = "System Settings", packageName = "com.android.settings", isSystem = true, lastUpdateTime = 400L),
        )
        InstalledAppsCache.publishSnapshot(initial)

        val resolvedPackages = CopyOnWriteArrayList<String>()
        val progressiveCalls = CopyOnWriteArrayList<List<InstalledAppItem>>()
        val evictedIcons = CopyOnWriteArrayList<String>()
        val persisted = CopyOnWriteArrayList<List<InstalledAppItem>>()
        val appsAtEvictTime = CopyOnWriteArrayList<List<InstalledAppItem>?>()
        val iconGenBefore = InstalledAppsCache.currentIconGeneration()

        val currentSnapshots = listOf(
            InstalledPackageSnapshot("com.example.existing", isSystem = false, lastUpdateTime = 100L),
            InstalledPackageSnapshot("com.example.updated", isSystem = false, lastUpdateTime = 250L),
            InstalledPackageSnapshot("com.example.newapp", isSystem = false, lastUpdateTime = 500L),
            InstalledPackageSnapshot("com.android.settings", isSystem = true, lastUpdateTime = 400L),
        )

        val result = InstalledAppsCache.refreshWithPackages(
            priorList = initial,
            packages = currentSnapshots,
            permDenied = false,
            forceFullRelabel = false,
            resolveLabel = { snap ->
                resolvedPackages.add(snap.packageName)
                when (snap.packageName) {
                    "com.example.updated" -> "Renamed App"
                    "com.example.newapp" -> "Brand New App"
                    else -> snap.packageName
                }
            },
            onProgressiveUpdate = { progressiveCalls.add(it) },
            onPersist = { persisted.add(it) },
            onEvictStaleIcons = { pkgs ->
                // Eviction must happen BEFORE the new snapshot is published to appsFlow.
                appsAtEvictTime.add(InstalledAppsCache.appsFlow.value)
                evictedIcons.addAll(pkgs)
            },
        )

        assertFalse(result.likelyRestricted)
        // Unchanged apps must reuse cached labels without invoking label resolver.
        assertEquals(setOf("com.example.updated", "com.example.newapp"), resolvedPackages.toSet())
        // Warm refresh must NOT flash a partial user-only list.
        assertTrue(progressiveCalls.isEmpty())
        assertEquals(1, persisted.size)
        // Newly installed & renamed apps are present; uninstalled app is gone.
        assertEquals(
            listOf("Brand New App", "Existing App", "Renamed App", "System Settings"),
            result.apps.map { it.label },
        )
        assertEquals(result.apps, InstalledAppsCache.apps)
        assertEquals(result.apps, InstalledAppsCache.appsFlow.value)
        // Updated and uninstalled packages must evict stale icons BEFORE publishing the new snapshot.
        assertEquals(setOf("com.example.updated", "com.example.removed"), evictedIcons.toSet())
        assertEquals(listOf(initial), appsAtEvictTime.toList())
        assertTrue(InstalledAppsCache.currentIconGeneration() > iconGenBefore)
    }

    @Test
    fun coldStartEmitsProgressiveUserAppsWithoutPublishingIncompleteSharedCacheOnCancel() = runBlocking {
        val snapshots = listOf(
            InstalledPackageSnapshot("com.example.alpha", isSystem = false, lastUpdateTime = 10L),
            InstalledPackageSnapshot("com.android.sys", isSystem = true, lastUpdateTime = 20L),
        )

        // Cancelling immediately upon receiving the first-frame user-only list must leave
        // the global shared cache empty rather than publishing a partial user-only list.
        val progressiveObserved = CopyOnWriteArrayList<List<InstalledAppItem>>()
        val cancelledJob = launch {
            InstalledAppsCache.refreshWithPackages(
                priorList = emptyList(),
                packages = snapshots,
                permDenied = false,
                forceFullRelabel = false,
                resolveLabel = { snap ->
                    if (snap.packageName == "com.example.alpha") "Alpha" else "System"
                },
                onProgressiveUpdate = { partial ->
                    progressiveObserved.add(partial)
                    assertNull("Shared cache must stay null during progressive emit", InstalledAppsCache.apps)
                    cancel()
                },
            )
        }
        cancelledJob.join()
        assertTrue(cancelledJob.isCancelled)
        assertEquals(1, progressiveObserved.size)
        assertEquals(listOf("com.example.alpha"), progressiveObserved.first().map { it.packageName })
        assertNull("Cancelled partial scan must not poison global cache", InstalledAppsCache.apps)
        assertNull(InstalledAppsCache.appsFlow.value)

        // When allowed to finish, full merged list is published cleanly.
        val result = InstalledAppsCache.refreshWithPackages(
            priorList = emptyList(),
            packages = snapshots,
            permDenied = false,
            forceFullRelabel = false,
            resolveLabel = { snap ->
                if (snap.packageName == "com.example.alpha") "Alpha" else "System"
            },
        )
        assertFalse(result.likelyRestricted)
        assertEquals(listOf("Alpha", "System"), result.apps.map { it.label })
        assertEquals(result.apps, InstalledAppsCache.appsFlow.value)
    }

    @Test
    fun trimMemoryDuringInFlightRefreshPreventsStaleRepopulationButAllowsSubsequentRefresh() = runBlocking {
        val packages = listOf(
            InstalledPackageSnapshot("com.example.app", isSystem = false, lastUpdateTime = 1L),
            InstalledPackageSnapshot("com.android.sys", isSystem = true, lastUpdateTime = 2L),
        )
        val enteredSystemPhase = CountDownLatch(1)
        val releaseScan = CountDownLatch(1)
        val persisted = CopyOnWriteArrayList<List<InstalledAppItem>>()

        val job = launch(Dispatchers.IO) {
            InstalledAppsCache.refreshWithPackages(
                priorList = emptyList(),
                packages = packages,
                permDenied = false,
                forceFullRelabel = false,
                resolveLabel = { snap ->
                    if (snap.isSystem) {
                        enteredSystemPhase.countDown()
                        assertTrue(releaseScan.await(5, TimeUnit.SECONDS))
                    }
                    snap.packageName
                },
                onPersist = { persisted.add(it) },
            )
        }

        assertTrue(enteredSystemPhase.await(5, TimeUnit.SECONDS))
        InstalledAppsCache.trimMemory(clearAppList = true)
        assertNull(InstalledAppsCache.apps)
        releaseScan.countDown()
        job.join()

        // In-flight scan started before trimMemory must NOT repopulate RAM cache.
        assertNull("Pre-trim scan must not repopulate cleared RAM cache", InstalledAppsCache.apps)
        assertNull(InstalledAppsCache.appsFlow.value)
        // Disk persistence of the completed snapshot is still safe and free of RAM retention.
        assertEquals(1, persisted.size)

        // A new refresh started after trimMemory populates RAM cache normally.
        val fresh = InstalledAppsCache.refreshWithPackages(
            priorList = emptyList(),
            packages = packages,
            permDenied = false,
            forceFullRelabel = false,
            resolveLabel = { it.packageName },
        )
        assertEquals(2, fresh.apps.size)
        assertEquals(fresh.apps, InstalledAppsCache.apps)
    }

    @Test
    fun restrictedSnapshotPreservesExistingCacheAndSkipsPersistence() = runBlocking {
        val goodCache = listOf(
            InstalledAppItem(label = "Keep Me", packageName = "com.example.keep", isSystem = false, lastUpdateTime = 100L),
        )
        InstalledAppsCache.publishSnapshot(goodCache)

        val persisted = CopyOnWriteArrayList<List<InstalledAppItem>>()
        val evictedIcons = CopyOnWriteArrayList<String>()
        val progressiveCalls = CopyOnWriteArrayList<List<InstalledAppItem>>()

        val result = InstalledAppsCache.refreshWithPackages(
            priorList = goodCache,
            packages = listOf(InstalledPackageSnapshot("com.android.sys", isSystem = true, lastUpdateTime = 1L)),
            permDenied = true,
            forceFullRelabel = false,
            resolveLabel = { "System" },
            onProgressiveUpdate = { progressiveCalls.add(it) },
            onPersist = { persisted.add(it) },
            onEvictStaleIcons = { evictedIcons.addAll(it) },
        )

        assertTrue(result.likelyRestricted)
        assertTrue(persisted.isEmpty())
        assertTrue(evictedIcons.isEmpty())
        assertTrue(progressiveCalls.isEmpty())
        assertEquals(goodCache, InstalledAppsCache.apps)
        assertEquals(goodCache, InstalledAppsCache.appsFlow.value)
    }

    @Test
    fun hydrateIfEmptyRespectsTrimGenAndNeverOverwritesLiveSnapshot() {
        val disk = listOf(InstalledAppItem("Disk App", "com.example.disk", isSystem = false, lastUpdateTime = 1L))
        val live = listOf(InstalledAppItem("Live App", "com.example.live", isSystem = false, lastUpdateTime = 2L))

        val genBeforeTrim = InstalledAppsCache.currentTrimGeneration()
        InstalledAppsCache.trimMemory(clearAppList = true)
        // Disk read started before trimMemory must not repopulate RAM cache.
        InstalledAppsCache.hydrateIfEmpty(disk, expectedTrimGen = genBeforeTrim)
        assertNull(InstalledAppsCache.apps)

        assertEquals(disk, InstalledAppsCache.hydrateIfEmpty(disk))
        assertEquals(disk, InstalledAppsCache.appsFlow.value)

        InstalledAppsCache.publishSnapshot(live)
        // Late disk read must never clobber newer live snapshot.
        assertEquals(live, InstalledAppsCache.hydrateIfEmpty(disk))
        assertEquals(live, InstalledAppsCache.appsFlow.value)

        // Non-clear trimMemory preserves app list while bumping iconGeneration.
        val iconGenBefore = InstalledAppsCache.currentIconGeneration()
        InstalledAppsCache.trimMemory(clearAppList = false)
        assertEquals(live, InstalledAppsCache.appsFlow.value)
        assertTrue(InstalledAppsCache.currentIconGeneration() > iconGenBefore)

        InstalledAppsCache.trimMemory(clearAppList = true)
        assertNull(InstalledAppsCache.apps)
        assertNull(InstalledAppsCache.appsFlow.value)
    }

    @Test
    fun trimMemoryBeforeRefreshWithPackagesBeginsPreventsRamRefillWhenEntryGenPassed() = runBlocking {
        val packages = listOf(
            InstalledPackageSnapshot("com.example.early", isSystem = false, lastUpdateTime = 1L),
            InstalledPackageSnapshot("com.android.sys", isSystem = true, lastUpdateTime = 2L),
        )
        // Simulate refreshIncremental capturing trimGen at entry BEFORE getInstalledPackages blocks.
        val entryTrimGen = InstalledAppsCache.currentTrimGeneration()
        InstalledAppsCache.trimMemory(clearAppList = true)
        assertNull(InstalledAppsCache.apps)

        val persisted = CopyOnWriteArrayList<List<InstalledAppItem>>()
        val result = InstalledAppsCache.refreshWithPackages(
            priorList = emptyList(),
            packages = packages,
            permDenied = false,
            forceFullRelabel = false,
            resolveLabel = { it.packageName },
            onPersist = { persisted.add(it) },
            expectedTrimGen = entryTrimGen,
        )

        assertEquals(2, result.apps.size)
        assertEquals(1, persisted.size)
        assertNull("Pre-trim refresh must not refill RAM even when trim happened during package enumeration", InstalledAppsCache.apps)
        assertNull(InstalledAppsCache.appsFlow.value)
    }
}
