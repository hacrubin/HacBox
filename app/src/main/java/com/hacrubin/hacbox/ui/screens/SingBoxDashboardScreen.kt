package com.hacrubin.hacbox.ui.screens

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState

internal sealed interface DashboardViewState {
    data object Loading : DashboardViewState
    data object Ready : DashboardViewState
    data class Missing(val detail: String? = null) : DashboardViewState
    data object NoWebView : DashboardViewState
    data class OldWebView(val detectedVersion: Int) : DashboardViewState
    data class Error(val detail: String) : DashboardViewState
}

internal const val MIN_CHROMIUM_VERSION = 111
private const val CHROME_PACKAGE = "com.android.chrome"
private const val MOUNT_CHECK_INTERVAL_MS = 200L
private const val MOUNT_CHECK_TIMEOUT_MS = 8_000L

/** Session-scoped opt-in when the user chooses "Open anyway" on an older WebView. */
internal var oldWebViewAcceptedInSession = false

@Composable
fun SingBoxDashboardScreen(
    settings: AppSettings,
    coreState: CoreState,
    activeControllerStatus: ActiveControllerStatus = ActiveControllerStatus(),
    onStartCore: () -> Unit,
    onOpenSettings: () -> Unit,
    onLaunchIsolatedDashboard: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val native = settings.externalController.native
    val enabled = native.enabled && native.dashboard
    val isRunning = coreState == CoreState.RUNNING
    val isTransitioning = coreState == CoreState.STARTING || coreState == CoreState.STOPPING
    val port = native.port
    val secret = native.secret
    val runtimeReady = enabled &&
        isRunning &&
        activeControllerStatus.nativeActive &&
        activeControllerStatus.nativeDashboardReady &&
        activeControllerStatus.nativePort == port

    if (onLaunchIsolatedDashboard != null) {
        var handoffDispatched by remember { mutableStateOf(false) }
        LaunchedEffect(runtimeReady) {
            if (runtimeReady && !handoffDispatched) {
                handoffDispatched = true
                onLaunchIsolatedDashboard()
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
                    !enabled -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Code,
                            title = strings.sbDashOffTitle,
                            description = strings.sbDashOffDesc,
                            primaryLabel = strings.sbDashOpenSettings,
                            onPrimary = onOpenSettings,
                        )
                    }

                    isTransitioning || runtimeReady -> {
                        DashboardProgressCard(
                            text = if (coreState == CoreState.STARTING) strings.statusConnecting else strings.sbDashLoading,
                        )
                    }

                    !isRunning -> {
                        DashboardMessageCard(
                            glyph = HacGlyph.Play,
                            title = strings.sbDashStoppedTitle,
                            description = strings.sbDashStoppedDesc,
                            primaryLabel = strings.sbDashConnect,
                            onPrimary = onStartCore,
                        )
                    }

                    else -> {
                        val missingBundleOnly = activeControllerStatus.nativeActive &&
                            activeControllerStatus.nativePort == port &&
                            !activeControllerStatus.nativeDashboardReady
                        DashboardMessageCard(
                            glyph = HacGlyph.Info,
                            title = if (missingBundleOnly) strings.sbDashMissingTitle else strings.sbDashInactiveTitle,
                            description = if (missingBundleOnly) strings.sbDashMissingDesc else strings.sbDashInactiveDesc,
                            primaryLabel = strings.sbDashOpenSettings,
                            onPrimary = onOpenSettings,
                        )
                    }
                }
            }

            PrismSecondaryHeader(
                title = strings.singBoxDashboardTitle,
                hazeState = headerHazeState,
                blurAllowed = false,
                onBack = onBack,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
        return
    }
    val origin = "http://127.0.0.1:$port"
    val dashboardUrl = "$origin/dashboard/"

    var reloadNonce by remember { mutableIntStateOf(0) }
    var secretEpoch by remember { mutableIntStateOf(0) }
    var lastObservedSecret by remember { mutableStateOf(secret) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    // Key viewState and canGoBack directly to the current WebView session so Loading is the
    // synchronous initial state before AndroidView.factory executes — preventing a post-commit
    // LaunchedEffect from overwriting synchronous NoWebView / OldWebView states back to Loading.
    var viewState by remember(runtimeReady, origin, port, activeControllerStatus.runEpoch, secretEpoch, reloadNonce) {
        mutableStateOf<DashboardViewState>(DashboardViewState.Loading)
    }
    var canGoBack by remember(runtimeReady, origin, port, activeControllerStatus.runEpoch, secretEpoch, reloadNonce) {
        mutableStateOf(false)
    }

    LaunchedEffect(secret) {
        if (secret != lastObservedSecret) {
            lastObservedSecret = secret
            secretEpoch++
        }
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
        // Do NOT wrap AndroidView(WebView) in hazeSource: WebView is padded strictly below
        // the header, and recording a live hardware-accelerated Chromium surface into an
        // offscreen Haze GraphicsLayer causes continuous Vulkan/Skia flicker on Android.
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
                !enabled -> {
                    DashboardMessageCard(
                        glyph = HacGlyph.Code,
                        title = strings.sbDashOffTitle,
                        description = strings.sbDashOffDesc,
                        primaryLabel = strings.sbDashOpenSettings,
                        onPrimary = onOpenSettings,
                    )
                }

                isTransitioning -> {
                    DashboardProgressCard(
                        text = if (coreState == CoreState.STARTING) strings.statusConnecting else strings.sbDashLoading,
                    )
                }

                !isRunning -> {
                    DashboardMessageCard(
                        glyph = HacGlyph.Play,
                        title = strings.sbDashStoppedTitle,
                        description = strings.sbDashStoppedDesc,
                        primaryLabel = strings.sbDashConnect,
                        onPrimary = onStartCore,
                    )
                }

                !runtimeReady -> {
                    val missingBundleOnly = activeControllerStatus.nativeActive &&
                        activeControllerStatus.nativePort == port &&
                        !activeControllerStatus.nativeDashboardReady
                    DashboardMessageCard(
                        glyph = HacGlyph.Info,
                        title = if (missingBundleOnly) strings.sbDashMissingTitle else strings.sbDashInactiveTitle,
                        description = if (missingBundleOnly) strings.sbDashMissingDesc else strings.sbDashInactiveDesc,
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
                        sessionKey = Triple(activeControllerStatus.runEpoch, secretEpoch, reloadNonce),
                        isDark = surfaces.isDark,
                        onWebViewCreated = { webViewRef = it },
                        onWebViewDisposed = {
                            if (webViewRef === it) webViewRef = null
                            canGoBack = false
                        },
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun EmbeddedSingBoxWebView(
    origin: String,
    dashboardUrl: String,
    hostPort: String,
    secret: String,
    port: Int,
    sessionKey: Any,
    isDark: Boolean,
    onWebViewCreated: (WebView?) -> Unit,
    onWebViewDisposed: (WebView) -> Unit,
    onWebViewDestroyCompleted: () -> Unit = {},
    onCanGoBackChanged: (Boolean) -> Unit,
    onStateChanged: (DashboardViewState) -> Unit,
) {
    val strings = LocalStrings.current

    // Key the AndroidView composition itself on non-secret session identifiers so reload /
    // core restart / secret rotation always disposes the old WebView via onRelease and mounts
    // a newly created WebView from factory (prevents stale destroyed view white screens).
    key(origin, port, sessionKey) {
        val session = remember { WebViewSessionState() }

        AndroidView(
            factory = { ctx ->
                val webView = runCatching {
                    WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                    WebView(ctx)
                }.getOrNull()

                if (webView == null) {
                    onWebViewCreated(null)
                    onStateChanged(DashboardViewState.NoWebView)
                    return@AndroidView View(ctx)
                }

                val chromium = detectChromiumMajor(webView)
                if (!oldWebViewAcceptedInSession && chromium in 1 until MIN_CHROMIUM_VERSION) {
                    webView.destroy()
                    onWebViewCreated(null)
                    onStateChanged(DashboardViewState.OldWebView(chromium))
                    return@AndroidView View(ctx)
                }

                session.webView = webView
                onWebViewCreated(webView)

                fun isDashboardUrl(raw: String?): Boolean {
                    if (raw == null) return false
                    val parsed = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
                    if (!parsed.scheme.equals("http", ignoreCase = true)) return false
                    if (parsed.host != "127.0.0.1" || parsed.port != port) return false
                    val path = parsed.path.orEmpty()
                    return path == "/dashboard" || path.startsWith("/dashboard/")
                }

                fun cancelMountCheck(view: WebView) {
                    session.mountCheckRunnable?.let { view.removeCallbacks(it) }
                    session.mountCheckRunnable = null
                }

                fun cancelLoadTimeout(view: WebView) {
                    session.loadTimeoutRunnable?.let { view.removeCallbacks(it) }
                    session.loadTimeoutRunnable = null
                }

                fun armLoadTimeout(view: WebView) {
                    cancelLoadTimeout(view)
                    val timeout = Runnable {
                        if (session.disposed) return@Runnable
                        cancelMountCheck(view)
                        onStateChanged(DashboardViewState.Error(strings.sbDashTimeoutDesc))
                    }
                    session.loadTimeoutRunnable = timeout
                    view.postDelayed(timeout, MOUNT_CHECK_TIMEOUT_MS)
                }

                // Separate normal disposal from render-process crash cleanup: on a dead render
                // process, never call stopLoading()/loadUrl() which can throw and skip destroy().
                fun releaseWebView(view: WebView, renderProcessGone: Boolean) {
                    session.disposed = true
                    cancelMountCheck(view)
                    cancelLoadTimeout(view)
                    if (session.webView === view) {
                        session.webView = null
                    }
                    onWebViewDisposed(view)
                    runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                    if (!session.destroyed) {
                        if (!renderProcessGone) {
                            runCatching { view.stopLoading() }
                            runCatching { view.loadUrl("about:blank") }
                        }
                        runCatching { view.destroy() }.onSuccess {
                            session.destroyed = true
                        }
                        onWebViewDestroyCompleted()
                    }
                }

                fun scheduleMountCheck(view: WebView, doc: Int, startedAtMs: Long) {
                    if (session.disposed || doc != session.pageLoad) return
                    if (session.missingAsset) {
                        cancelLoadTimeout(view)
                        onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                        return
                    }
                    view.evaluateJavascript(DASHBOARD_MOUNT_CHECK_SCRIPT) { state ->
                        if (session.disposed || doc != session.pageLoad) return@evaluateJavascript
                        when (state) {
                            "\"mounted\"" -> {
                                cancelLoadTimeout(view)
                                session.activate = false
                                session.seedReloads = 0
                                // React has already loaded the server list into in-memory state;
                                // immediately scrub id="hacbox" (and its secret) from localStorage
                                // while preserving user-added servers, and guard Storage.prototype.setItem
                                // so subsequent server switches/edits never re-persist id="hacbox".
                                view.evaluateJavascript(
                                    buildDashboardScrubScript(origin, installLifecycleHooks = true),
                                ) {
                                    if (!session.disposed && doc == session.pageLoad) {
                                        onStateChanged(DashboardViewState.Ready)
                                    }
                                }
                            }
                            "\"missing_asset\"" -> {
                                cancelLoadTimeout(view)
                                onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                            }
                            else -> {
                                if (session.missingAsset) {
                                    cancelLoadTimeout(view)
                                    onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                                } else if (SystemClock.uptimeMillis() - startedAtMs >= MOUNT_CHECK_TIMEOUT_MS) {
                                    cancelLoadTimeout(view)
                                    onStateChanged(DashboardViewState.Missing(strings.sbDashTimeoutDesc))
                                } else {
                                    val next = Runnable { scheduleMountCheck(view, doc, startedAtMs) }
                                    session.mountCheckRunnable = next
                                    view.postDelayed(next, MOUNT_CHECK_INTERVAL_MS)
                                }
                            }
                        }
                    }
                }

                webView.apply {
                    setBackgroundColor(if (isDark) 0xFF1E1E1E.toInt() else 0xFFFAFAFA.toInt())
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        setSupportZoom(false)
                        builtInZoomControls = false
                        displayZoomControls = false
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val target = request.url.toString()
                            if (isDashboardUrl(target) || target.startsWith("blob:$origin/")) return false
                            // Never navigate the secret-holding WebView away from the local dashboard.
                            val scheme = request.url.scheme?.lowercase()
                            if (scheme == "https") {
                                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                            }
                            return true
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            if (session.disposed) return
                            cancelMountCheck(view)
                            session.pageLoad++
                            session.missingAsset = false
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            if (session.disposed) return
                            if (request.isForMainFrame) {
                                session.mainFrameStatus = errorResponse.statusCode
                            } else if (
                                request.url.toString().startsWith("$origin/dashboard/assets/") &&
                                errorResponse.statusCode >= 400
                            ) {
                                session.missingAsset = true
                            }
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            if (session.disposed || !request.isForMainFrame || !isDashboardUrl(request.url.toString())) {
                                return
                            }
                            val detail = error.description?.toString().orEmpty()
                            if (detail == "net::ERR_ABORTED") return
                            cancelMountCheck(view)
                            cancelLoadTimeout(view)
                            session.mainFrameStatus = -1
                            onStateChanged(DashboardViewState.Error(strings.sbDashUnreachable(port, detail)))
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            if (session.disposed) return
                            val status = session.mainFrameStatus
                            session.mainFrameStatus = 0
                            if (!isDashboardUrl(url)) return
                            if (session.clearHistory) {
                                session.clearHistory = false
                                view.clearHistory()
                            }
                            onCanGoBackChanged(view.canGoBack())
                            when (status) {
                                0 -> {
                                    if (session.missingAsset) {
                                        cancelLoadTimeout(view)
                                        onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                                        return
                                    }
                                    val doc = session.pageLoad
                                    if (session.checkedLoad == doc) return
                                    session.checkedLoad = doc
                                    view.evaluateJavascript(
                                        buildDashboardSeedScript(origin, hostPort, secret, session.activate),
                                    ) { result ->
                                        if (session.disposed || doc != session.pageLoad) return@evaluateJavascript
                                        when (result) {
                                            "\"missing\"" -> {
                                                cancelLoadTimeout(view)
                                                onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                                            }
                                            "\"untrusted\"" -> {
                                                cancelLoadTimeout(view)
                                                onStateChanged(DashboardViewState.Error(strings.sbDashInactiveDesc))
                                            }
                                            "\"seeded\"" -> {
                                                if (session.seedReloads++ < 2) {
                                                    armLoadTimeout(view)
                                                    view.reload()
                                                } else {
                                                    cancelLoadTimeout(view)
                                                    onStateChanged(DashboardViewState.Error(strings.controllerOpenError))
                                                }
                                            }
                                            "\"ok\"" -> {
                                                cancelLoadTimeout(view)
                                                scheduleMountCheck(view, doc, SystemClock.uptimeMillis())
                                            }
                                            else -> {
                                                cancelLoadTimeout(view)
                                                onStateChanged(DashboardViewState.Error(strings.controllerOpenError))
                                            }
                                        }
                                    }
                                }
                                -1 -> Unit
                                404 -> {
                                    cancelLoadTimeout(view)
                                    onStateChanged(DashboardViewState.Missing(strings.sbDashMissingDesc))
                                }
                                else -> {
                                    cancelLoadTimeout(view)
                                    onStateChanged(DashboardViewState.Error(strings.sbDashHttpError(status)))
                                }
                            }
                        }

                        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                            if (!session.disposed) onCanGoBackChanged(view.canGoBack())
                        }

                        @RequiresApi(Build.VERSION_CODES.O)
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            if (session.disposed) return true
                            releaseWebView(view, renderProcessGone = true)
                            onStateChanged(DashboardViewState.Error(strings.controllerOpenError))
                            return true
                        }
                    }
                    armLoadTimeout(this)
                    loadUrl(dashboardUrl)
                }
            },
            onRelease = { view ->
                session.disposed = true
                if (view is WebView) {
                    session.mountCheckRunnable?.let { view.removeCallbacks(it) }
                    session.mountCheckRunnable = null
                    session.loadTimeoutRunnable?.let { view.removeCallbacks(it) }
                    session.loadTimeoutRunnable = null
                    if (session.webView === view) {
                        session.webView = null
                    }
                    onWebViewDisposed(view)
                    runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                    if (!session.destroyed) {
                        val mainHandler = Handler(Looper.getMainLooper())
                        var finished = false
                        val finishDestroy = Runnable {
                            if (finished || session.destroyed) return@Runnable
                            finished = true
                            runCatching { view.stopLoading() }
                            runCatching { view.loadUrl("about:blank") }
                            runCatching { view.destroy() }.onSuccess {
                                session.destroyed = true
                            }
                            onWebViewDestroyCompleted()
                        }
                        mainHandler.postDelayed(finishDestroy, 150L)
                        runCatching {
                            view.evaluateJavascript(
                                buildDashboardScrubScript(origin, installLifecycleHooks = false),
                            ) {
                                mainHandler.removeCallbacks(finishDestroy)
                                finishDestroy.run()
                            }
                        }.onFailure {
                            mainHandler.removeCallbacks(finishDestroy)
                            finishDestroy.run()
                        }
                    }
                }
            },
            // Keep WebView free of Compose alpha/layer modifiers (DashboardProgressCard overlays
            // it opaquely until Ready) to avoid hardware compositing layer flicker on Android.
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private class WebViewSessionState {
    var webView: WebView? = null
    var pageLoad = 0
    var checkedLoad = -1
    var mainFrameStatus = 0
    var clearHistory = true
    var activate = true
    var seedReloads = 0
    var missingAsset = false
    var disposed = false
    var destroyed = false
    var mountCheckRunnable: Runnable? = null
    var loadTimeoutRunnable: Runnable? = null
}

@Composable
internal fun DashboardProgressCard(text: String) {
    val surfaces = LocalPrismSurfaces.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.6.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun DashboardMessageCard(
    glyph: HacGlyph,
    title: String,
    description: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page)
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = surfaces.card,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                ) {
                    HacIcon(
                        glyph = glyph,
                        size = 22.dp,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (secondaryLabel != null && onSecondary != null) {
                        Surface(
                            shape = RoundedCornerShape(100.dp),
                            color = surfaces.block,
                            modifier = Modifier
                                .clip(RoundedCornerShape(100.dp))
                                .prismPressable(onClick = onSecondary),
                        ) {
                            Text(
                                text = secondaryLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(100.dp),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(100.dp))
                            .prismPressable(onClick = onPrimary),
                    ) {
                        Text(
                            text = primaryLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun detectChromiumMajor(webView: WebView): Int {
    val ua = webView.settings.userAgentString.orEmpty()
    return Regex("""Chrome/(\d+)""").find(ua)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

internal fun openWebViewStore(context: Context) {
    val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WebView.getCurrentWebViewPackage()?.packageName
    } else {
        @Suppress("DEPRECATION")
        val chromeEnabled = runCatching {
            context.packageManager.getApplicationInfo(CHROME_PACKAGE, 0).enabled
        }.getOrDefault(false)
        if (chromeEnabled) CHROME_PACKAGE else null
    }
    val pkg = provider ?: "com.google.android.webview"
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
    } catch (_: ActivityNotFoundException) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")),
            )
        }
    }
}

private val DASHBOARD_MOUNT_CHECK_SCRIPT = """
    (function () {
      var root = document.getElementById("root");
      if (root && root.childElementCount > 0) return "mounted";
      try {
        var entries = performance.getEntriesByType("resource") || [];
        for (var i = 0; i < entries.length; i++) {
          var e = entries[i];
          if (e && typeof e.name === "string" && e.name.indexOf("/dashboard/assets/") >= 0 && typeof e.responseStatus === "number" && e.responseStatus >= 400) {
            return "missing_asset";
          }
        }
      } catch (err) {}
      return "pending";
    })();
""".trimIndent()

internal fun jsQuoteLiteral(value: String): String {
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (c in value) {
        when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '<' -> sb.append("\\u003c")
            '>' -> sb.append("\\u003e")
            '\u2028' -> sb.append("\\u2028")
            '\u2029' -> sb.append("\\u2029")
            else -> sb.append(c)
        }
    }
    sb.append('"')
    return sb.toString()
}

/**
 * Removes ONLY the HacBox-managed server entry (`id === "hacbox"`) from `localStorage`
 * while preserving any user-added servers and repairing `activeId` (removing the key
 * completely if no other servers remain). When [installLifecycleHooks] is true, also wraps
 * `Storage.prototype.setItem` so subsequent in-page server switches/edits/deletions strip
 * `id === "hacbox"` before writing to disk while persisting user-added servers intact.
 */
internal fun buildDashboardScrubScript(
    expectedOrigin: String,
    installLifecycleHooks: Boolean,
): String = """
    (function () {
      var expectedOrigin = ${jsQuoteLiteral(expectedOrigin)};
      var KEY = "sing-box-dashboard.servers", LEGACY_KEY = "sing-box-dashboard.server", ID = "hacbox";
      function isDashboardPage() {
        return window.location.origin === expectedOrigin && window.location.pathname.startsWith("/dashboard/");
      }
      function sanitizeRaw(raw) {
        if (raw === null || raw === undefined) return { changed: false, empty: true, value: null };
        var state = null;
        try { state = JSON.parse(String(raw)); } catch (e) {
          return { changed: true, empty: true, value: null };
        }
        if (!state || typeof state !== "object" || Array.isArray(state)) {
          return { changed: true, empty: true, value: null };
        }
        var servers = Array.isArray(state.servers) ? state.servers : [];
        var kept = [];
        var changed = false;
        for (var i = 0; i < servers.length; i++) {
          var item = servers[i];
          if (item && item.id === ID) {
            changed = true;
            continue;
          }
          kept.push(item);
        }
        var nextActive = state.activeId;
        if (nextActive === ID || !kept.some(function (s) { return s && s.id === nextActive; })) {
          nextActive = kept.length > 0 && kept[0] && typeof kept[0].id === "string" ? kept[0].id : null;
          if (nextActive !== state.activeId) changed = true;
        }
        if (kept.length === 0) {
          return { changed: true, empty: true, value: null };
        }
        if (!changed) {
          return { changed: false, empty: false, value: String(raw) };
        }
        state.servers = kept;
        state.activeId = nextActive;
        return { changed: true, empty: false, value: JSON.stringify(state) };
      }
      function scrubNow() {
        if (!isDashboardPage()) return "untrusted";
        try {
          var removed = false;
          if (localStorage.getItem(LEGACY_KEY) !== null) {
            localStorage.removeItem(LEGACY_KEY);
            removed = true;
          }
          var raw = localStorage.getItem(KEY);
          if (raw === null) return removed ? "scrubbed" : "clean";
          var sanitized = sanitizeRaw(raw);
          if (!sanitized.changed && !removed) return "clean";
          if (sanitized.empty) {
            localStorage.removeItem(KEY);
          } else {
            localStorage.setItem(KEY, sanitized.value);
          }
          return "scrubbed";
        } catch (e) {
          return "error";
        }
      }
      var res = scrubNow();
      if (${if (installLifecycleHooks) "true" else "false"}) {
        if (!window.__hacboxStorageGuarded) {
          window.__hacboxStorageGuarded = true;
          try {
            var origSetItem = Storage.prototype.setItem;
            var origRemoveItem = Storage.prototype.removeItem;
            Storage.prototype.setItem = function (k, v) {
              if (this === window.localStorage && isDashboardPage()) {
                var keyStr = String(k);
                if (keyStr === LEGACY_KEY) {
                  origRemoveItem.call(this, LEGACY_KEY);
                  return;
                }
                if (keyStr === KEY) {
                  var sanitized = sanitizeRaw(v);
                  if (sanitized.empty) {
                    origRemoveItem.call(this, KEY);
                    return;
                  }
                  return origSetItem.call(this, KEY, sanitized.value);
                }
              }
              return origSetItem.call(this, k, v);
            };
          } catch (e) {}
        }
        if (!window.__hacboxScrubBound) {
          window.__hacboxScrubBound = true;
          window.addEventListener("pagehide", scrubNow);
          window.addEventListener("beforeunload", scrubNow);
          document.addEventListener("visibilitychange", function () {
            if (document.visibilityState === "hidden") scrubNow();
          });
        }
      }
      return res;
    })();
""".trimIndent()

internal fun buildDashboardSeedScript(
    expectedOrigin: String,
    hostPort: String,
    secret: String,
    activate: Boolean,
): String = """
    (function () {
      if (document.contentType === "text/plain" && /404 page not found/i.test(document.body && document.body.innerText || "")) {
        return "missing";
      }
      if (window.location.origin !== ${jsQuoteLiteral(expectedOrigin)} || !window.location.pathname.startsWith("/dashboard/")) {
        return "untrusted";
      }
      if (document.title !== "sing-box dashboard" || !document.getElementById("root")) {
        return "untrusted";
      }
      var KEY = "sing-box-dashboard.servers", ID = "hacbox";
      var url = ${jsQuoteLiteral(hostPort)}, secret = ${jsQuoteLiteral(secret)};
      try {
        var state = null;
        try { state = JSON.parse(localStorage.getItem(KEY)); } catch (e) {}
        if (!state || typeof state !== "object" || Array.isArray(state)) state = {};
        var servers = Array.isArray(state.servers) ? state.servers : [];
        var entry = null;
        for (var i = 0; i < servers.length; i++) {
          if (servers[i] && servers[i].id === ID) { entry = servers[i]; break; }
        }
        var changed = false;
        if (!entry) {
          servers.push({ id: ID, name: "HacBox", url: url, secret: secret });
          changed = true;
        } else if (entry.url !== url || entry.secret !== secret) {
          entry.url = url;
          entry.secret = secret;
          changed = true;
        }
        var activeValid = servers.some(function (s) {
          return s && s.id === state.activeId && typeof s.url === "string" && s.url !== "";
        });
        if ($activate ? state.activeId !== ID : !activeValid) {
          state.activeId = ID;
          changed = true;
        }
        if (!changed) return "ok";
        state.servers = servers;
        localStorage.setItem(KEY, JSON.stringify(state));
        return "seeded";
      } catch (e) {
        return "error";
      }
    })();
""".trimIndent()
