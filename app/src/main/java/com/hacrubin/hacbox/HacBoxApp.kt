package com.hacrubin.hacbox

import android.app.Application
import android.os.PowerManager
import com.hacrubin.hacbox.data.db.HacBoxDatabase
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.prefs.SettingsRepository
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.SingBoxDashboardAssets
import com.hacrubin.hacbox.data.repo.UpdateCoordinator
import com.hacrubin.hacbox.data.sync.CloudSyncManager
import com.hacrubin.hacbox.service.AppShortcutsManager
import com.hacrubin.hacbox.service.CoreBridge
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.ui.screens.InstalledAppsCache
import com.hacrubin.hacbox.ui.screens.InstalledAppsPermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class HacBoxApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastAutoUpdateCheckMs = AtomicLong(0L)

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
        val baseDir = File(filesDir, "sing-box").apply { mkdirs() }
        val workDir = File(noBackupFilesDir, "sing-box").apply { mkdirs() }
        val tempDir = File(cacheDir, "sing-box").apply { mkdirs() }
        runCatching {
            CoreBridge.setup(baseDir.absolutePath, workDir.absolutePath, tempDir.absolutePath)
        }

        database = HacBoxDatabase.build(this)
        settingsRepository = SettingsRepository(this)
        updates = UpdateCoordinator(this)
        repository = HacBoxRepository(this, database, settingsRepository)
        coreController = CoreController(repository)
        coreController.bindNetworkMonitor(this)
        cloudSync = CloudSyncManager(repository, settingsRepository, coreController)

        appScope.launch {
            RuleSetManager.ensureBundledRuleSets(this@HacBoxApp)
            SingBoxDashboardAssets.ensureInstalled(this@HacBoxApp)
            repository.ensureDefaults()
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

        // Low-priority background prewarm ONLY when app-list permission is already granted or cached
        // (avoids silently triggering OEM GET_INSTALLED_APPS prompts at launch)
        appScope.launch {
            delay(500L)
            if (InstalledAppsPermission.canPrewarmSilently(this@HacBoxApp)) {
                InstalledAppsCache.prewarm(this@HacBoxApp)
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
}
