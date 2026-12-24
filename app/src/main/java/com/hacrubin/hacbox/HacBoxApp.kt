package com.hacrubin.hacbox

import android.app.Application
import android.content.ComponentCallbacks2
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.webkit.WebView
import com.hacrubin.hacbox.data.db.HacBoxDatabase
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.prefs.SettingsRepository
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.SharedHttpClients
import com.hacrubin.hacbox.data.repo.UpdateCoordinator
import com.hacrubin.hacbox.data.sync.CloudSyncManager
import com.hacrubin.hacbox.service.AppShortcutsManager
import com.hacrubin.hacbox.service.CoreBridge
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.ui.components.clearCountryLandmarkCache
import com.hacrubin.hacbox.ui.screens.InstalledAppsCache
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class HacBoxApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastAutoUpdateCheckMs = AtomicLong(0L)
    private val lastCoreTrimElapsedMs = AtomicLong(0L)
    private val dashboardSessionActive = AtomicBoolean(false)
    private val dashboardSnapshotLock = Any()
    private val dashboardSnapshotSeq = AtomicLong(0L)
    private val processToken: String = UUID.randomUUID().toString()
    private val processStartElapsedMs: Long = SystemClock.elapsedRealtime()
    private val startupRecoveryDone = CompletableDeferred<Unit>()

    suspend fun awaitStartupRecovery() {
        startupRecoveryDone.await()
    }

    @Volatile
    private var latestNativeDashboardEnabled: Boolean? = null

    @Volatile
    private var mainProcessInitialized: Boolean = false

    @Volatile
    private var isDashboardProcess: Boolean = false

    lateinit var database: HacBoxDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var repository: HacBoxRepository
        private set
    lateinit var coreController: CoreController
        private set
    lateinit var updates: UpdateCoordinator
        private set
    lateinit var cloudSync: CloudSyncManager
        private set

    override fun onCreate() {
        super.onCreate()
        isDashboardProcess = currentProcessName().endsWith(":dashboard")
        if (isDashboardProcess) {
            // `:dashboard` is the sole process allowed to host WebView, so it exclusively uses the
            // default WebView data directory (preserving pre-upgrade user servers & preferences)
            // while skipping all heavy Room / DataStore / Go core / OkHttp initialization.
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Enforce single-process WebView ownership at the framework level so the main process
            // can never accidentally initialize WebView or contend for the default data directory.
            runCatching { WebView.disableWebView() }
        }

        val baseDir = File(filesDir, "sing-box")
        val workDir = File(noBackupFilesDir, "sing-box")
        val tempDir = File(cacheDir, "sing-box")
        CoreBridge.configurePaths(baseDir.absolutePath, workDir.absolutePath, tempDir.absolutePath)

        database = HacBoxDatabase.build(this)
        settingsRepository = SettingsRepository(this)
        updates = UpdateCoordinator(this)
        repository = HacBoxRepository(this, database, settingsRepository)
        coreController = CoreController(repository)
        coreController.bindNetworkMonitor(this)
        cloudSync = CloudSyncManager(this, repository, settingsRepository, coreController)
        mainProcessInitialized = true

        appScope.launch {
            try {
                RuleSetManager.ensureBundledRuleSets(this@HacBoxApp)
                runCatching { cloudSync.recoverInterruptedSync() }.onFailure { err ->
                    android.util.Log.e("HacBoxApp", "Startup cloud sync recovery failed", err)
                }
                repository.ensureDefaults()
            } finally {
                startupRecoveryDone.complete(Unit)
            }
        }

        // Keep launcher App Shortcuts synchronized with live VPN state and in-app language.
        appScope.launch {
            combine(
                coreController.coreState.map { it == CoreState.RUNNING || it == CoreState.STARTING }.distinctUntilChanged(),
                settingsRepository.settingsFlow.map { it.language }.distinctUntilChanged(),
            ) { isActive, language ->
                isActive to language
            }.distinctUntilChanged().collect { (isActive, language) ->
                AppShortcutsManager.sync(this@HacBoxApp, isActive, language)
            }
        }

        // Propagate authoritative live controller state & applied secrets to `:dashboard`
        // even while MainActivity is STOPPED behind SingBoxDashboardActivity. Never combine
        // unapplied persisted port/secret values with an older running instance.
        appScope.launch {
            combine(
                coreController.coreState,
                coreController.appliedNativeController,
                settingsRepository.settingsFlow
                    .map { it.externalController.native.enabled && it.externalController.native.dashboard }
                    .distinctUntilChanged(),
            ) { state, appliedNative, persistedEnabled ->
                Triple(state, appliedNative, persistedEnabled)
            }.distinctUntilChanged().collect { (_, _, persistedEnabled) ->
                latestNativeDashboardEnabled = persistedEnabled
                if (dashboardSessionActive.get()) {
                    val snapshot = captureDashboardRuntimeSnapshot(persistedEnabled)
                    SingBoxDashboardActivity.broadcastRuntimeUpdate(
                        context = this@HacBoxApp,
                        snapshot = snapshot,
                    )
                }
            }
        }

        // Periodic subscription auto-update ticker (skips screen-off wakeups; foreground resume
        // via triggerDueSubscriptionAutoUpdate() catches up immediately whenever the user opens the app).
        appScope.launch {
            delay(4_000L)
            while (isActive) {
                val pm = getSystemService(PowerManager::class.java)
                if (pm == null || pm.isInteractive) {
                    runAutoUpdateCheckInternal()
                }
                delay(30L * 60L * 1000L)
            }
        }
    }

    fun setDashboardSessionActive(active: Boolean) {
        dashboardSessionActive.set(active)
    }

    internal fun queryDashboardRuntimeBundle(): Bundle {
        if (!mainProcessInitialized) {
            return SingBoxDashboardActivity.buildWarmingUpBundle()
        }
        dashboardSessionActive.set(true)
        val persistedEnabled = latestNativeDashboardEnabled ?: runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1_500L) {
                    val native = settingsRepository.current().externalController.native
                    native.enabled && native.dashboard
                }
            }
        }.getOrNull()?.also { latestNativeDashboardEnabled = it }
            ?: return SingBoxDashboardActivity.buildWarmingUpBundle()
        return captureDashboardRuntimeSnapshot(persistedEnabled).toBundle()
    }

    private fun captureDashboardRuntimeSnapshot(persistedEnabled: Boolean): SingBoxDashboardActivity.RuntimeSnapshot =
        synchronized(dashboardSnapshotLock) {
            SingBoxDashboardActivity.buildRuntimeSnapshot(
                persistedDashboardEnabled = persistedEnabled,
                coreState = coreController.coreState.value,
                appliedNative = coreController.appliedNativeController.value,
                processToken = processToken,
                processStartElapsedMs = processStartElapsedMs,
                snapshotSeq = dashboardSnapshotSeq.incrementAndGet(),
            )
        }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (isDashboardProcess) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val uiHiddenOrBg = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
            val aggressiveVisuals = uiHiddenOrBg || level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            appScope.launch(Dispatchers.IO) {
                InstalledAppsCache.trimMemory(clearAppList = uiHiddenOrBg)
                if (aggressiveVisuals) {
                    clearCountryLandmarkCache()
                }
                SharedHttpClients.evictIdleConnections()
                coreController.trimUiCaches(aggressive = uiHiddenOrBg)
                runCatching { SQLiteDatabase.releaseMemory() }
                requestCoreTrimMemory()
            }
        }
    }

    /**
     * Deduplicates Go/Scudo trim calls across Application.onTrimMemory and HacBoxVpnService.onTrimMemory
     * and avoids loading `libhacboxcore.so` when the core has never been started.
     */
    fun requestCoreTrimMemory() {
        if (isDashboardProcess || !CoreBridge.isLoaded()) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastCoreTrimElapsedMs.get()
        if (now - prev < CORE_TRIM_COOLDOWN_MS) return
        if (!lastCoreTrimElapsedMs.compareAndSet(prev, now)) return
        CoreBridge.trimMemory()
    }

    /**
     * Triggered when the UI returns to foreground (throttled to at most once every 5 minutes)
     * so overdue subscriptions refresh automatically even when VPN was off overnight.
     */
    fun triggerDueSubscriptionAutoUpdate() {
        val now = System.currentTimeMillis()
        val prev = lastAutoUpdateCheckMs.get()
        if (now - prev < 5L * 60L * 1000L) return
        if (!lastAutoUpdateCheckMs.compareAndSet(prev, now)) return
        appScope.launch {
            runAutoUpdateCheckInternal()
        }
    }

    private suspend fun runAutoUpdateCheckInternal() {
        lastAutoUpdateCheckMs.set(System.currentTimeMillis())
        runCatching {
            repository.checkAndAutoUpdateDueSubscriptions {
                coreController.reloadIfRunning(this@HacBoxApp)
            }
        }
    }

    private fun currentProcessName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching { Application.getProcessName() }.getOrDefault("")
        }
        return runCatching {
            File("/proc/self/cmdline").readBytes()
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
                .trim()
        }.getOrDefault("")
    }

    companion object {
        private const val CORE_TRIM_COOLDOWN_MS = 3_000L
    }
}
