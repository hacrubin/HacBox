package com.hacrubin.hacbox.ui.screens

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.ThemeMode
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.DashboardRuntimeProvider
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import com.hacrubin.hacbox.ui.theme.HacBoxTheme
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated `:dashboard` process Activity hosting the sing-box Dashboard WebView.
 *
 * Isolating Chromium into its own short-lived process prevents the main/VPN process from
 * permanently retaining ~130–200 MB of WebView native heap and sandboxed renderer processes
 * after the user exits the dashboard.
 */
class SingBoxDashboardActivity : ComponentActivity() {

    internal data class RuntimeSnapshot(
        val enabled: Boolean,
        val isRunning: Boolean,
        val isTransitioning: Boolean,
        val runtimeReady: Boolean,
        val missingBundleOnly: Boolean,
        val port: Int,
        val secret: String,
        val runEpoch: Long,
        val credentialVersion: Long = 0L,
        val processToken: String,
        val processStartElapsedMs: Long,
        val snapshotSeq: Long,
    ) {
        internal fun toBundle(): Bundle = Bundle().apply {
            putBoolean(EXTRA_ENABLED, enabled)
            putBoolean(EXTRA_IS_RUNNING, isRunning)
            putBoolean(EXTRA_IS_TRANSITIONING, isTransitioning)
            putBoolean(EXTRA_RUNTIME_READY, runtimeReady)
            putBoolean(EXTRA_MISSING_BUNDLE_ONLY, missingBundleOnly)
            putInt(EXTRA_PORT, port)
            putString(EXTRA_SECRET, secret)
            putLong(EXTRA_RUN_EPOCH, runEpoch)
            putLong(EXTRA_CREDENTIAL_VERSION, credentialVersion)
            putString(EXTRA_PROCESS_TOKEN, processToken)
            putLong(EXTRA_PROCESS_START_ELAPSED_MS, processStartElapsedMs)
            putLong(EXTRA_SNAPSHOT_SEQ, snapshotSeq)
        }

        internal fun putIntoIntent(intent: Intent): Intent = intent
            .putExtra(EXTRA_ENABLED, enabled)
            .putExtra(EXTRA_IS_RUNNING, isRunning)
            .putExtra(EXTRA_IS_TRANSITIONING, isTransitioning)
            .putExtra(EXTRA_RUNTIME_READY, runtimeReady)
            .putExtra(EXTRA_MISSING_BUNDLE_ONLY, missingBundleOnly)
            .putExtra(EXTRA_PORT, port)
            .putExtra(EXTRA_SECRET, secret)
            .putExtra(EXTRA_RUN_EPOCH, runEpoch)
            .putExtra(EXTRA_CREDENTIAL_VERSION, credentialVersion)
            .putExtra(EXTRA_PROCESS_TOKEN, processToken)
            .putExtra(EXTRA_PROCESS_START_ELAPSED_MS, processStartElapsedMs)
            .putExtra(EXTRA_SNAPSHOT_SEQ, snapshotSeq)
    }

    /** Non-secret, snapshotSeq-free identity governing when the embedded WebView must be recreated. */
    internal data class WebViewSessionKey(
        val processToken: String,
        val port: Int,
        val runEpoch: Long,
        val credentialVersion: Long,
        val reloadNonce: Int,
    )

    internal sealed interface ProviderSyncResult {
        data class Ready(val snapshot: RuntimeSnapshot) : ProviderSyncResult
        data object WarmingUp : ProviderSyncResult
        data object Failed : ProviderSyncResult
    }

    internal sealed interface DashboardSyncState {
        data object Syncing : DashboardSyncState
        data class Synced(val snapshot: RuntimeSnapshot) : DashboardSyncState
        data object Failed : DashboardSyncState
    }

    private var syncState by mutableStateOf<DashboardSyncState>(DashboardSyncState.Syncing)
    private var syncGeneration = 0L
    private var syncInFlight = false
    private var pendingBroadcast: RuntimeSnapshot? = null

    private var webViewAlive = false
    private var receiverRegistered = false

    private val runtimeUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_RUNTIME_UPDATE) return
            val incoming = readRuntimeSnapshot(intent) ?: return
            when (val current = syncState) {
                is DashboardSyncState.Synced -> {
                    if (shouldAcceptRuntimeUpdate(current.snapshot, incoming)) {
                        syncState = DashboardSyncState.Synced(incoming)
                    }
                }
                DashboardSyncState.Syncing,
                DashboardSyncState.Failed,
                -> {
                    // Never trust a queued broadcast prior to an authoritative provider sync;
                    // only stage broadcasts received while a sync call is actively in flight so
                    // they can be strictly ordered against the provider's response.
                    if (syncInFlight) {
                        val existing = pendingBroadcast
                        if (existing == null || shouldAcceptRuntimeUpdate(existing, incoming)) {
                            pendingBroadcast = incoming
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cancelPendingProcessExit()
        activeInstanceCount.incrementAndGet()

        enableEdgeToEdge()
        syncState = DashboardSyncState.Syncing

        val themeMode = runCatching {
            ThemeMode.valueOf(intent.getStringExtra(EXTRA_THEME_MODE) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        val dynamicColor = intent.getBooleanExtra(EXTRA_DYNAMIC_COLOR, false)
        val pureBlackDark = intent.getBooleanExtra(EXTRA_PURE_BLACK_DARK, false)
        val seedColorIndex = intent.getIntExtra(EXTRA_SEED_COLOR_INDEX, 0)
        val language = runCatching {
            AppLanguage.valueOf(intent.getStringExtra(EXTRA_LANGUAGE) ?: AppLanguage.SYSTEM.name)
        }.getOrDefault(AppLanguage.SYSTEM)

        ContextCompat.registerReceiver(
            this,
            runtimeUpdateReceiver,
            IntentFilter(ACTION_RUNTIME_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true

        val strings = resolveStrings(language)
        setContent {
            CompositionLocalProvider(
                LocalStrings provides strings,
                LocalOverscrollConfiguration provides null,
            ) {
                HacBoxTheme(
                    themeMode = themeMode,
                    dynamicColor = dynamicColor,
                    pureBlackDark = pureBlackDark,
                    seedColorIndex = seedColorIndex,
                ) {
                    val surfaces = LocalPrismSurfaces.current
                    val isDark = surfaces.isDark
                    val view = LocalView.current
                    SideEffect {
                        window.setBackgroundDrawable(ColorDrawable(surfaces.page.toArgb()))
                        val controller = WindowCompat.getInsetsController(window, view)
                        controller.isAppearanceLightStatusBars = !isDark
                        controller.isAppearanceLightNavigationBars = !isDark
                    }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = surfaces.page,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        IsolatedSingBoxDashboardContent(
                            syncState = syncState,
                            onRetrySync = { requestRuntimeSync(forceSyncingState = true) },
                            onWebViewLifecycle = { alive ->
                                webViewAlive = alive
                            },
                            onWebViewDestroyed = {
                                webViewAlive = false
                                if (!isChangingConfigurations && isFinishing && activeInstanceCount.get() == 0) {
                                    scheduleProcessExit(PROCESS_EXIT_GRACE_MS)
                                }
                            },
                            onStartCore = {
                                setResult(RESULT_ACTION_START_CORE)
                                finish()
                            },
                            onOpenSettings = {
                                setResult(RESULT_ACTION_OPEN_SETTINGS)
                                finish()
                            },
                            onBack = { finish() },
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        requestRuntimeSync(forceSyncingState = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestRuntimeSync(forceSyncingState = false)
    }

    private fun requestRuntimeSync(forceSyncingState: Boolean) {
        val reqGen = ++syncGeneration
        syncInFlight = true
        pendingBroadcast = null
        if (forceSyncingState || syncState !is DashboardSyncState.Synced) {
            syncState = DashboardSyncState.Syncing
        }
        lifecycleScope.launch {
            val result = executeBoundedProviderSync(timeoutMs = SYNC_TIMEOUT_MS) {
                parseProviderBundle(
                    runCatching {
                        contentResolver.call(
                            DashboardRuntimeProvider.authorityUri(this@SingBoxDashboardActivity),
                            DashboardRuntimeProvider.METHOD_GET_RUNTIME_SNAPSHOT,
                            null,
                            null,
                        )
                    }.getOrNull(),
                )
            }
            if (reqGen != syncGeneration) return@launch
            syncInFlight = false
            val buffered = pendingBroadcast
            pendingBroadcast = null
            when (result) {
                is ProviderSyncResult.Ready -> {
                    val resolved = mergeSyncAndPendingBroadcast(result.snapshot, buffered)
                    val current = syncState
                    if (
                        current !is DashboardSyncState.Synced ||
                        shouldAcceptRuntimeUpdate(current.snapshot, resolved)
                    ) {
                        syncState = DashboardSyncState.Synced(resolved)
                    }
                }
                ProviderSyncResult.WarmingUp,
                ProviderSyncResult.Failed,
                -> {
                    syncGeneration++
                    syncState = DashboardSyncState.Failed
                }
            }
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(runtimeUpdateReceiver) }
            receiverRegistered = false
        }
        val remaining = activeInstanceCount.decrementAndGet().coerceAtLeast(0)
        super.onDestroy()
        if (!isChangingConfigurations && remaining == 0) {
            // If WebView async localStorage scrub + destroy is still in flight, give it a
            // bounded ceiling; onWebViewDestroyed tightens this as soon as scrub finishes.
            val delayMs = if (webViewAlive) PROCESS_EXIT_SCRUB_CEILING_MS else PROCESS_EXIT_GRACE_MS
            scheduleProcessExit(delayMs)
        }
    }

    @Composable
    private fun IsolatedSingBoxDashboardContent(
        syncState: DashboardSyncState,
        onRetrySync: () -> Unit,
        onWebViewLifecycle: (Boolean) -> Unit,
        onWebViewDestroyed: () -> Unit,
        onStartCore: () -> Unit,
        onOpenSettings: () -> Unit,
        onBack: () -> Unit,
    ) {
        val strings = LocalStrings.current
        val surfaces = LocalPrismSurfaces.current
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val headerHazeState = remember { HazeState() }
        val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        val snapshot = (syncState as? DashboardSyncState.Synced)?.snapshot
        val origin = if (snapshot != null && snapshot.port > 0) "http://127.0.0.1:${snapshot.port}" else ""
        val dashboardUrl = if (origin.isNotEmpty()) "$origin/dashboard/" else ""

        var reloadNonce by remember { mutableIntStateOf(0) }
        var webViewRef by remember { mutableStateOf<WebView?>(null) }

        val runtimeReady = snapshot?.runtimeReady == true
        val port = snapshot?.port ?: 0
        val runEpoch = snapshot?.runEpoch ?: 0L
        val credentialVersion = snapshot?.credentialVersion ?: 0L
        val secret = snapshot?.secret.orEmpty()
        val sessionKey = if (snapshot != null && runtimeReady) {
            WebViewSessionKey(
                processToken = snapshot.processToken,
                port = port,
                runEpoch = runEpoch,
                credentialVersion = credentialVersion,
                reloadNonce = reloadNonce,
            )
        } else {
            null
        }

        var viewState by remember(origin, sessionKey) {
            mutableStateOf<DashboardViewState>(DashboardViewState.Loading)
        }
        var canGoBack by remember(origin, sessionKey) {
            mutableStateOf(false)
        }

        BackHandler(enabled = runtimeReady && viewState == DashboardViewState.Ready && canGoBack) {
            webViewRef?.goBack()
        }

        DisposableEffect(lifecycleOwner, webViewRef) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> webViewRef?.onResume()
                    Lifecycle.Event.ON_PAUSE -> webViewRef?.onPause()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaces.page),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        top = statusBarTop + PrismHeaderDefaults.ContentHeight,
                        bottom = navBarBottom,
                    )
                    .imePadding(),
            ) {
                when {
                    syncState is DashboardSyncState.Syncing -> {
                        DashboardProgressCard(text = strings.sbDashLoading)
                    }

                    syncState is DashboardSyncState.Failed || snapshot == null -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Info,
                            title = strings.controllerOpenError,
                            description = strings.sbDashInactiveDesc,
                            primaryLabel = strings.sbDashRetry,
                            onPrimary = onRetrySync,
                        )
                    }

                    !snapshot.enabled -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Code,
                            title = strings.sbDashOffTitle,
                            description = strings.sbDashOffDesc,
                            primaryLabel = strings.sbDashOpenSettings,
                            onPrimary = onOpenSettings,
                        )
                    }

                    snapshot.isTransitioning -> {
                        DashboardProgressCard(text = strings.sbDashLoading)
                    }

                    !snapshot.isRunning -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Play,
                            title = strings.sbDashStoppedTitle,
                            description = strings.sbDashStoppedDesc,
                            primaryLabel = strings.sbDashConnect,
                            onPrimary = onStartCore,
                        )
                    }

                    !snapshot.runtimeReady -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Info,
                            title = if (snapshot.missingBundleOnly) strings.sbDashMissingTitle else strings.sbDashInactiveTitle,
                            description = if (snapshot.missingBundleOnly) strings.sbDashMissingDesc else strings.sbDashInactiveDesc,
                            primaryLabel = strings.sbDashOpenSettings,
                            onPrimary = onOpenSettings,
                        )
                    }

                    else -> {
                        EmbeddedSingBoxWebView(
                            origin = origin,
                            dashboardUrl = dashboardUrl,
                            hostPort = "127.0.0.1:$port",
                            secret = secret,
                            port = port,
                            sessionKey = sessionKey!!,
                            isDark = surfaces.isDark,
                            onWebViewCreated = { view ->
                                webViewRef = view
                                onWebViewLifecycle(view != null)
                            },
                            onWebViewDisposed = {
                                if (webViewRef === it) webViewRef = null
                                canGoBack = false
                            },
                            onWebViewDestroyCompleted = onWebViewDestroyed,
                            onCanGoBackChanged = { canGoBack = it },
                            onStateChanged = { viewState = it },
                        )

                        when (val state = viewState) {
                            DashboardViewState.Loading -> DashboardProgressCard(text = strings.sbDashLoading)
                            DashboardViewState.Ready -> Unit
                            is DashboardViewState.Missing -> DashboardMessageCard(
                                glyph = HacGlyph.Info,
                                title = strings.sbDashMissingTitle,
                                description = state.detail ?: strings.sbDashMissingDesc,
                                primaryLabel = strings.sbDashRetry,
                                onPrimary = { reloadNonce++ },
                            )
                            DashboardViewState.NoWebView -> DashboardMessageCard(
                                glyph = HacGlyph.Info,
                                title = strings.controllerOpenError,
                                description = strings.sbDashNoWebViewDesc,
                                primaryLabel = strings.sbDashRetry,
                                onPrimary = { reloadNonce++ },
                            )
                            is DashboardViewState.OldWebView -> DashboardMessageCard(
                                glyph = HacGlyph.Info,
                                title = strings.sbDashOldWebViewTitle,
                                description = strings.sbDashOldWebViewDesc(MIN_CHROMIUM_VERSION, state.detectedVersion),
                                primaryLabel = strings.sbDashUpdateWebView,
                                onPrimary = { openWebViewStore(context) },
                                secondaryLabel = strings.sbDashOpenAnyway,
                                onSecondary = {
                                    oldWebViewAcceptedInSession = true
                                    reloadNonce++
                                },
                            )
                            is DashboardViewState.Error -> DashboardMessageCard(
                                glyph = HacGlyph.Info,
                                title = strings.controllerOpenError,
                                description = state.detail,
                                primaryLabel = strings.sbDashRetry,
                                onPrimary = { reloadNonce++ },
                            )
                        }
                    }
                }
            }

            PrismSecondaryHeader(
                title = strings.singBoxDashboardTitle,
                hazeState = headerHazeState,
                blurAllowed = false,
                onBack = onBack,
                modifier = Modifier.align(Alignment.TopCenter),
                actions = {
                    if (runtimeReady) {
                        PrismTopIconButton(
                            glyph = HacGlyph.Sync,
                            contentDescription = strings.sbDashReload,
                            onClick = { reloadNonce++ },
                        )
                    }
                },
            )
        }
    }

    companion object {
        const val RESULT_ACTION_START_CORE = Activity.RESULT_FIRST_USER + 1
        const val RESULT_ACTION_OPEN_SETTINGS = Activity.RESULT_FIRST_USER + 2

        private const val ACTION_RUNTIME_UPDATE = "com.hacrubin.hacbox.internal.DASHBOARD_RUNTIME_UPDATE"
        private const val EXTRA_ENABLED = "enabled"
        private const val EXTRA_IS_RUNNING = "is_running"
        private const val EXTRA_IS_TRANSITIONING = "is_transitioning"
        private const val EXTRA_RUNTIME_READY = "runtime_ready"
        private const val EXTRA_MISSING_BUNDLE_ONLY = "missing_bundle_only"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_SECRET = "secret"
        private const val EXTRA_RUN_EPOCH = "run_epoch"
        private const val EXTRA_CREDENTIAL_VERSION = "credential_version"
        private const val EXTRA_PROCESS_TOKEN = "process_token"
        private const val EXTRA_PROCESS_START_ELAPSED_MS = "process_start_elapsed_ms"
        private const val EXTRA_SNAPSHOT_SEQ = "snapshot_seq"
        private const val EXTRA_WARMING_UP = "warming_up"
        private const val EXTRA_THEME_MODE = "theme_mode"
        private const val EXTRA_DYNAMIC_COLOR = "dynamic_color"
        private const val EXTRA_PURE_BLACK_DARK = "pure_black_dark"
        private const val EXTRA_SEED_COLOR_INDEX = "seed_color_index"
        private const val EXTRA_LANGUAGE = "language"

        private const val SYNC_TIMEOUT_MS = 4_000L
        private const val WARMING_RETRY_DELAY_MS = 150L
        private const val PROCESS_EXIT_GRACE_MS = 300L
        private const val PROCESS_EXIT_SCRUB_CEILING_MS = 650L

        private val activeInstanceCount = AtomicInteger(0)
        private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
        private var pendingExitRunnable: Runnable? = null

        private val syncWorkerCounter = AtomicInteger(0)
        private val syncExecutor: Executor by lazy {
            ThreadPoolExecutor(
                0,
                2,
                15L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
            ) { runnable ->
                Thread(runnable, "hacbox-dash-sync-${syncWorkerCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }
        }

        internal fun buildWarmingUpBundle(): Bundle = Bundle().apply {
            putBoolean(EXTRA_WARMING_UP, true)
        }

        internal fun parseProviderBundle(bundle: Bundle?): ProviderSyncResult {
            if (bundle == null) return ProviderSyncResult.Failed
            if (bundle.getBoolean(EXTRA_WARMING_UP, false)) return ProviderSyncResult.WarmingUp
            val snapshot = fromBundle(bundle) ?: return ProviderSyncResult.Failed
            return ProviderSyncResult.Ready(snapshot)
        }

        /**
         * Enforces a true caller-side deadline over a synchronous blocking ContentProvider call.
         *
         * Because Binder `contentResolver.call()` cannot be interrupted by coroutine cancellation,
         * the blocking probe runs on a bounded detached worker and completes a [CompletableDeferred]
         * that the UI coroutine awaits under [withTimeoutOrNull]. Timed-out probes are discarded
         * immediately without waiting for the blocked worker to return.
         */
        internal suspend fun executeBoundedProviderSync(
            timeoutMs: Long,
            warmingRetryDelayMs: Long = WARMING_RETRY_DELAY_MS,
            executor: Executor = syncExecutor,
            clockMs: () -> Long = SystemClock::elapsedRealtime,
            probe: () -> ProviderSyncResult,
        ): ProviderSyncResult {
            if (timeoutMs <= 0L) return ProviderSyncResult.Failed
            val deadlineMs = clockMs() + timeoutMs
            while (true) {
                val remainingMs = deadlineMs - clockMs()
                if (remainingMs <= 0L) return ProviderSyncResult.Failed
                val deferred = CompletableDeferred<ProviderSyncResult>()
                val submitted = runCatching {
                    executor.execute {
                        val outcome = runCatching { probe() }.getOrDefault(ProviderSyncResult.Failed)
                        deferred.complete(outcome)
                    }
                }.isSuccess
                if (!submitted) return ProviderSyncResult.Failed
                val outcome = withTimeoutOrNull(remainingMs) { deferred.await() }
                    ?: return ProviderSyncResult.Failed
                if (outcome is ProviderSyncResult.WarmingUp) {
                    val afterMs = deadlineMs - clockMs()
                    if (afterMs <= warmingRetryDelayMs) return ProviderSyncResult.Failed
                    delay(warmingRetryDelayMs)
                    continue
                }
                return outcome
            }
        }

        private fun cancelPendingProcessExit() {
            pendingExitRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingExitRunnable = null
        }

        private fun scheduleProcessExit(delayMs: Long) {
            cancelPendingProcessExit()
            val task = Runnable {
                pendingExitRunnable = null
                if (activeInstanceCount.get() == 0) {
                    Process.killProcess(Process.myPid())
                }
            }
            pendingExitRunnable = task
            mainHandler.postDelayed(task, delayMs)
        }

        internal fun buildRuntimeSnapshot(
            persistedDashboardEnabled: Boolean,
            coreState: CoreState,
            appliedNative: CoreController.AppliedNativeController,
            processToken: String,
            processStartElapsedMs: Long,
            snapshotSeq: Long,
        ): RuntimeSnapshot {
            val isRunning = coreState == CoreState.RUNNING
            val isTransitioning = coreState == CoreState.STARTING || coreState == CoreState.STOPPING
            val appliedActive = isRunning && appliedNative.active && appliedNative.port > 0
            val runtimeReady = persistedDashboardEnabled && appliedActive && appliedNative.dashboardReady
            val missingBundleOnly = persistedDashboardEnabled && appliedActive && !appliedNative.dashboardReady
            return RuntimeSnapshot(
                enabled = persistedDashboardEnabled,
                isRunning = isRunning,
                isTransitioning = isTransitioning,
                runtimeReady = runtimeReady,
                missingBundleOnly = missingBundleOnly,
                port = if (runtimeReady) appliedNative.port else 0,
                secret = if (runtimeReady) appliedNative.secret else "",
                runEpoch = if (appliedActive) appliedNative.runEpoch else 0L,
                credentialVersion = if (runtimeReady) appliedNative.credentialVersion else 0L,
                processToken = processToken,
                processStartElapsedMs = processStartElapsedMs,
                snapshotSeq = snapshotSeq,
            )
        }

        internal fun shouldAcceptRuntimeUpdate(
            current: RuntimeSnapshot,
            incoming: RuntimeSnapshot,
        ): Boolean {
            if (incoming.processToken.isBlank() || incoming.snapshotSeq <= 0L) return false
            if (incoming.processToken == current.processToken) {
                return incoming.snapshotSeq > current.snapshotSeq
            }
            return incoming.processStartElapsedMs > current.processStartElapsedMs
        }

        internal fun mergeSyncAndPendingBroadcast(
            synced: RuntimeSnapshot,
            pendingBroadcast: RuntimeSnapshot?,
        ): RuntimeSnapshot {
            if (pendingBroadcast != null && shouldAcceptRuntimeUpdate(synced, pendingBroadcast)) {
                return pendingBroadcast
            }
            return synced
        }

        private fun readRuntimeSnapshot(src: Intent): RuntimeSnapshot? {
            val token = src.getStringExtra(EXTRA_PROCESS_TOKEN).orEmpty()
            val seq = src.getLongExtra(EXTRA_SNAPSHOT_SEQ, 0L)
            if (token.isBlank() || seq <= 0L) return null
            return RuntimeSnapshot(
                enabled = src.getBooleanExtra(EXTRA_ENABLED, false),
                isRunning = src.getBooleanExtra(EXTRA_IS_RUNNING, false),
                isTransitioning = src.getBooleanExtra(EXTRA_IS_TRANSITIONING, false),
                runtimeReady = src.getBooleanExtra(EXTRA_RUNTIME_READY, false),
                missingBundleOnly = src.getBooleanExtra(EXTRA_MISSING_BUNDLE_ONLY, false),
                port = src.getIntExtra(EXTRA_PORT, 0),
                secret = src.getStringExtra(EXTRA_SECRET).orEmpty(),
                runEpoch = src.getLongExtra(EXTRA_RUN_EPOCH, 0L),
                credentialVersion = src.getLongExtra(EXTRA_CREDENTIAL_VERSION, 0L),
                processToken = token,
                processStartElapsedMs = src.getLongExtra(EXTRA_PROCESS_START_ELAPSED_MS, 0L),
                snapshotSeq = seq,
            )
        }

        internal fun fromBundle(bundle: Bundle?): RuntimeSnapshot? {
            if (bundle == null) return null
            val token = bundle.getString(EXTRA_PROCESS_TOKEN).orEmpty()
            val seq = bundle.getLong(EXTRA_SNAPSHOT_SEQ, 0L)
            if (token.isBlank() || seq <= 0L) return null
            return RuntimeSnapshot(
                enabled = bundle.getBoolean(EXTRA_ENABLED, false),
                isRunning = bundle.getBoolean(EXTRA_IS_RUNNING, false),
                isTransitioning = bundle.getBoolean(EXTRA_IS_TRANSITIONING, false),
                runtimeReady = bundle.getBoolean(EXTRA_RUNTIME_READY, false),
                missingBundleOnly = bundle.getBoolean(EXTRA_MISSING_BUNDLE_ONLY, false),
                port = bundle.getInt(EXTRA_PORT, 0),
                secret = bundle.getString(EXTRA_SECRET).orEmpty(),
                runEpoch = bundle.getLong(EXTRA_RUN_EPOCH, 0L),
                credentialVersion = bundle.getLong(EXTRA_CREDENTIAL_VERSION, 0L),
                processToken = token,
                processStartElapsedMs = bundle.getLong(EXTRA_PROCESS_START_ELAPSED_MS, 0L),
                snapshotSeq = seq,
            )
        }

        fun isRuntimeReady(
            settings: AppSettings,
            coreState: CoreState,
            activeControllerStatus: ActiveControllerStatus,
        ): Boolean {
            val native = settings.externalController.native
            return native.enabled &&
                native.dashboard &&
                coreState == CoreState.RUNNING &&
                activeControllerStatus.nativeActive &&
                activeControllerStatus.nativeDashboardReady &&
                activeControllerStatus.nativePort == native.port
        }

        /**
         * Creates a visual-only launch Intent. Runtime state, live port, and controller secret
         * are never placed in launch Intent extras so Activity recreation after process death
         * always queries authoritative state from [DashboardRuntimeProvider].
         */
        fun createIntent(
            context: Context,
            settings: AppSettings,
        ): Intent = Intent(context, SingBoxDashboardActivity::class.java)
            .putExtra(EXTRA_THEME_MODE, settings.themeMode.name)
            .putExtra(EXTRA_DYNAMIC_COLOR, settings.dynamicColor)
            .putExtra(EXTRA_PURE_BLACK_DARK, settings.pureBlackDark)
            .putExtra(EXTRA_SEED_COLOR_INDEX, settings.seedColorIndex)
            .putExtra(EXTRA_LANGUAGE, settings.language.name)

        internal fun broadcastRuntimeUpdate(
            context: Context,
            snapshot: RuntimeSnapshot,
        ) {
            val updateIntent = snapshot.putIntoIntent(
                Intent(ACTION_RUNTIME_UPDATE).setPackage(context.packageName),
            )
            runCatching { context.sendBroadcast(updateIntent) }
        }
    }
}
