package com.hacrubin.hacbox

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import android.graphics.drawable.ColorDrawable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.data.parser.ShareLinkParser
import com.hacrubin.hacbox.data.parser.SubscriptionParser
import com.hacrubin.hacbox.data.repo.AutoCheckTrigger
import com.hacrubin.hacbox.data.repo.DownloadPhase
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.UpdateNetwork
import com.hacrubin.hacbox.data.repo.belongsToPolicyScope
import com.hacrubin.hacbox.data.repo.isAppUpdateAvailable
import com.hacrubin.hacbox.data.repo.resolveRoutingProfileId
import com.hacrubin.hacbox.data.repo.validateCandidateConfig
import com.hacrubin.hacbox.ui.components.FloatingGlassNavigationDock
import com.hacrubin.hacbox.ui.components.GlassDockItem
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismHomeDepthContainer
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSecondaryPageContainer
import com.hacrubin.hacbox.ui.components.PrismToastHost
import com.hacrubin.hacbox.ui.components.StartupUpdatePromptDialog
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import com.hacrubin.hacbox.ui.screens.AppProxyScreen
import com.hacrubin.hacbox.ui.screens.CloudSyncScreen
import com.hacrubin.hacbox.ui.screens.ConnectionsScreen
import com.hacrubin.hacbox.ui.screens.DashboardScreen
import com.hacrubin.hacbox.ui.screens.LogsScreen
import com.hacrubin.hacbox.ui.screens.ProfileEditorScreen
import com.hacrubin.hacbox.ui.screens.ProfilesScreen
import com.hacrubin.hacbox.ui.screens.ProxiesScreen
import com.hacrubin.hacbox.ui.screens.QrScannerScreen
import com.hacrubin.hacbox.ui.screens.RoutingScreen
import com.hacrubin.hacbox.ui.screens.SettingsScreen
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardActivity
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardScreen
import com.hacrubin.hacbox.ui.screens.ToolsScreen
import com.hacrubin.hacbox.ui.screens.TrafficStatsScreen
import com.hacrubin.hacbox.ui.screens.UpdateScreen
import com.hacrubin.hacbox.ui.screens.UpdateTab
import com.hacrubin.hacbox.ui.screens.isEnglishLanguage
import com.hacrubin.hacbox.ui.screens.rememberGroupFileActions
import com.hacrubin.hacbox.ui.screens.rememberPolicyGroupModels
import com.hacrubin.hacbox.ui.theme.HacBoxTheme
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class StartCoreDecision {
    START_NOW,
    REQUEST_VPN_PERMISSION,
    WAIT_FOR_STOP,
    IGNORE_ALREADY_ACTIVE,
}

internal fun decideStartCoreAction(
    state: CoreState,
    needsVpnPermission: Boolean,
): StartCoreDecision = when (state) {
    CoreState.RUNNING,
    CoreState.STARTING,
    -> StartCoreDecision.IGNORE_ALREADY_ACTIVE
    CoreState.STOPPING -> StartCoreDecision.WAIT_FOR_STOP
    CoreState.STOPPED -> if (needsVpnPermission) {
        StartCoreDecision.REQUEST_VPN_PERMISSION
    } else {
        StartCoreDecision.START_NOW
    }
}

private enum class TopTab {
    DASHBOARD,
    PROXIES,
    PROFILES,
    TOOLS,
}

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_AGENT_AUDIT = "com.hacrubin.hacbox.AGENT_AUDIT"
        const val ACTION_SHORTCUT_SCAN_QR = "com.hacrubin.hacbox.ACTION_SHORTCUT_SCAN_QR"
        const val ACTION_SHORTCUT_CONNECTIONS = "com.hacrubin.hacbox.ACTION_SHORTCUT_CONNECTIONS"
    }

    private var openAgentAuditRequest by mutableStateOf(0)
    private var openUpdatesRequest by mutableStateOf(0)
    private var openScanQrRequest by mutableStateOf(0)
    private var openConnectionsRequest by mutableStateOf(0)

    private fun consumeIntentShortcut(incoming: Intent?) {
        if (incoming == null) return
        if (incoming.getBooleanExtra("open_updates", false)) {
            incoming.removeExtra("open_updates")
            openUpdatesRequest++
        }
        when (incoming.action) {
            ACTION_AGENT_AUDIT -> {
                incoming.action = null
                openAgentAuditRequest++
            }
            ACTION_SHORTCUT_SCAN_QR -> {
                incoming.action = null
                openScanQrRequest++
            }
            ACTION_SHORTCUT_CONNECTIONS -> {
                incoming.action = null
                openConnectionsRequest++
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestHighestRefreshRate()
        val app = application as HacBoxApp
        if (savedInstanceState == null) {
            consumeIntentShortcut(intent)
        }
        setContent {
            HacBoxRoot(
                app = app,
                openAgentAuditRequest = openAgentAuditRequest,
                openUpdatesRequest = openUpdatesRequest,
                openScanQrRequest = openScanQrRequest,
                openConnectionsRequest = openConnectionsRequest,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntentShortcut(intent)
    }

    override fun onResume() {
        super.onResume()
        requestHighestRefreshRate()
        (application as? HacBoxApp)?.let { app ->
            app.coreController.setAppForeground(true)
            app.triggerDueSubscriptionAutoUpdate()
        }
    }

    override fun onPause() {
        (application as? HacBoxApp)?.coreController?.setAppForeground(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            requestHighestRefreshRate()
        }
    }

    /**
     * Requests the highest refresh rate supported at the user's current screen resolution
     * without altering display resolution.
     */
    private fun requestHighestRefreshRate() {
        val powerManager = getSystemService(android.os.PowerManager::class.java)
        if (powerManager?.isPowerSaveMode == true) {
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != 0f) {
                lp.preferredDisplayModeId = 0
                lp.preferredRefreshRate = 0f
                window.attributes = lp
            }
            return
        }
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return
        val currentMode = currentDisplay.mode
        val bestMode = currentDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate } ?: return
        val lp = window.attributes
        if (lp.preferredDisplayModeId != bestMode.modeId || lp.preferredRefreshRate != bestMode.refreshRate) {
            lp.preferredDisplayModeId = bestMode.modeId
            lp.preferredRefreshRate = bestMode.refreshRate
            window.attributes = lp
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HacBoxRoot(
    app: HacBoxApp,
    openAgentAuditRequest: Int = 0,
    openUpdatesRequest: Int = 0,
    openScanQrRequest: Int = 0,
    openConnectionsRequest: Int = 0,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val navController = rememberNavController()
    LaunchedEffect(openAgentAuditRequest) {
        if (openAgentAuditRequest > 0) navController.navigate("agent-audit") { launchSingleTop = true }
    }
    LaunchedEffect(openUpdatesRequest) {
        if (openUpdatesRequest > 0) {
            navController.navigate("updates/app") {
                launchSingleTop = true
            }
        }
    }
    LaunchedEffect(openConnectionsRequest) {
        if (openConnectionsRequest > 0) {
            navController.navigate("connections") {
                launchSingleTop = true
            }
        }
    }

    // Only collect slow-changing app-wide state at root; high-frequency core telemetry
    // (stats, traffic, connections, logs) is collected locally by each screen to prevent
    // full-tree NavHost recomposition during transitions.
    val settings by app.settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = AppSettings())
    val groups by app.repository.groupsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val routingProfiles by app.repository.routingProfilesFlow.collectAsStateWithLifecycle()
    val allProfiles by app.repository.allProfilesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val policyGroupEntities by app.repository.policyGroupsFlow.collectAsStateWithLifecycle()
    val policyGroups = remember(policyGroupEntities) {
        policyGroupEntities.map(app.repository::decodePolicyGroup)
    }
    val allRules by app.repository.rulesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val resolvedDashActiveGroupId = remember(groups, allProfiles, settings.selectedProfileId, settings.selectedGroupId) {
        val outboundGroup = allProfiles.firstOrNull { it.id == settings.selectedProfileId }
            ?.groupId
            ?.takeIf { gid -> groups.any { it.id == gid } }
        outboundGroup
            ?: settings.selectedGroupId.takeIf { gid -> groups.any { it.id == gid } }
            ?: groups.firstOrNull()?.id
            ?: -1L
    }
    val activeOriginGroupId = remember(settings.policyGroupsEnabled, groups, policyGroups, allRules, resolvedDashActiveGroupId) {
        if (!settings.policyGroupsEnabled) return@remember 0L
        val grp = groups.firstOrNull { it.id == resolvedDashActiveGroupId }
        if (grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true) &&
            (policyGroups.any { it.originGroupId == grp.id } || allRules.any { it.originGroupId == grp.id } || grp.finalOutbound.isNotBlank())
        ) {
            grp.id
        } else {
            0L
        }
    }
    val activeRuleOriginGroupId = remember(settings.policyGroupsEnabled, groups, allRules, resolvedDashActiveGroupId) {
        if (!settings.policyGroupsEnabled) return@remember 0L
        val grp = groups.firstOrNull { it.id == resolvedDashActiveGroupId }
        if (grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true) &&
            (allRules.any { it.originGroupId == grp.id } || grp.finalOutbound.isNotBlank())
        ) {
            grp.id
        } else {
            0L
        }
    }
    val activeScopedPolicyGroups = remember(settings.policyGroupsEnabled, policyGroups, activeOriginGroupId) {
        if (!settings.policyGroupsEnabled) return@remember emptyList()
        if (activeOriginGroupId > 0L) {
            val owned = policyGroups.filter { it.originGroupId == activeOriginGroupId }
            if (owned.isNotEmpty()) owned else policyGroups.filter { it.originGroupId == 0L }
        } else {
            policyGroups.filter { it.originGroupId == 0L }
        }
    }
    val coreStateRoot by app.coreController.coreState.collectAsStateWithLifecycle()
    val activeControllerStatusRoot by app.coreController.activeControllerStatus.collectAsStateWithLifecycle()
    val updateSnapshotRoot by app.updates.state.collectAsStateWithLifecycle()
    var settingsLoaded by remember { mutableStateOf(false) }
    var sessionDismissedUpdateVersion by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val loaded = app.settingsRepository.current()
        settingsLoaded = true
        if (loaded.autoCheckUpdate) {
            delay(2_500L)
            val latest = app.settingsRepository.current()
            if (latest.autoCheckUpdate) {
                val proxyPort = UpdateNetwork.proxyPort(latest, app.coreController.coreState.value)
                app.updates.checkAutoIfDue(
                    proxyPort = proxyPort,
                    trigger = AutoCheckTrigger.STARTUP,
                    canAutoCheck = { app.settingsRepository.current().autoCheckUpdate },
                )
            }
        }
    }

    LaunchedEffect(settingsLoaded, settings.autoCheckUpdate) {
        if (settingsLoaded && !settings.autoCheckUpdate) {
            app.updates.clearPendingAutoRetries()
        }
    }

    // Retry silently once after proxy connects if the initial unproxied startup check failed or is overdue.
    LaunchedEffect(settingsLoaded, settings.autoCheckUpdate, coreStateRoot, settings.outboundMode, settings.mixedPort) {
        if (!settingsLoaded || !settings.autoCheckUpdate) return@LaunchedEffect
        if (coreStateRoot != CoreState.RUNNING || settings.outboundMode == OutboundMode.DIRECT) {
            app.updates.clearPendingAutoRetries()
            return@LaunchedEffect
        }
        delay(3_000L)
        val latest = app.settingsRepository.current()
        val proxyPort = UpdateNetwork.proxyPort(latest, app.coreController.coreState.value)
        if (latest.autoCheckUpdate && proxyPort != null) {
            app.updates.checkAutoIfDue(
                proxyPort = proxyPort,
                trigger = AutoCheckTrigger.PROXY_CONNECTED,
                resolveProxyPort = {
                    val liveSettings = app.settingsRepository.current()
                    if (!liveSettings.autoCheckUpdate) {
                        null
                    } else {
                        UpdateNetwork.proxyPort(liveSettings, app.coreController.coreState.value)
                    }
                },
            )
        }
    }

    // Re-check with 12h success cooldown / 10m failure backoff whenever the app returns to foreground.
    val rootLifecycleOwner = LocalLifecycleOwner.current
    val rootCreatedElapsedMs = remember { SystemClock.elapsedRealtime() }
    DisposableEffect(rootLifecycleOwner, app) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                SystemClock.elapsedRealtime() - rootCreatedElapsedMs >= 5_000L
            ) {
                scope.launch {
                    val latest = app.settingsRepository.current()
                    if (!latest.autoCheckUpdate) return@launch
                    val proxyPort = UpdateNetwork.proxyPort(latest, app.coreController.coreState.value)
                    app.updates.checkAutoIfDue(
                        proxyPort = proxyPort,
                        trigger = AutoCheckTrigger.FOREGROUND,
                        canAutoCheck = { app.settingsRepository.current().autoCheckUpdate },
                    )
                }
            }
        }
        rootLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { rootLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Single source of truth for all top-level tabs (mirrors FlClash's currentPageLabelProvider).
    var currentTab by rememberSaveable { mutableStateOf(TopTab.DASHBOARD) }
    val refreshingGroups by app.repository.refreshingGroupIdsFlow.collectAsStateWithLifecycle()
    var editingProfileTarget by remember { mutableStateOf<Pair<Long, ProxyProfileEntity?>?>(null) }
    var editingPolicyGroupTarget by remember { mutableStateOf<com.hacrubin.hacbox.data.model.PolicyGroupDto?>(null) }
    var editingRuleTarget by remember { mutableStateOf<com.hacrubin.hacbox.data.db.RoutingRuleEntity?>(null) }
    var editingNewProtocol by remember { mutableStateOf(com.hacrubin.hacbox.data.model.ProxyProtocol.VLESS) }
    var qrScanTargetGroupId by remember { mutableLongStateOf(-1L) }
    var focusedPolicyGroupTag by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(openScanQrRequest) {
        if (openScanQrRequest > 0) {
            qrScanTargetGroupId = resolvedDashActiveGroupId
            navController.navigate("qr_scanner") {
                launchSingleTop = true
            }
        }
    }

    val strings = remember(settings.language) { resolveStrings(settings.language) }

    val groupFileActions = rememberGroupFileActions(
        app.repository, settings.policyGroupsEnabled, strings, snackbarHostState,
    ) { groupId ->
        val affectsLiveGroups = activeScopedPolicyGroups.any { policy ->
            val sources = policy.sourceGroupIds
            (sources.isEmpty() && policy.includeAllNodes) ||
                groupId in sources || (-1L in sources && resolvedDashActiveGroupId == groupId)
        }
        if (affectsLiveGroups) app.coreController.reloadIfRunning(context)
    }
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (app.coreController.coreState.value == CoreState.STOPPED) {
                app.coreController.start(context)
            }
        } else {
            scope.launch { snackbarHostState.showSnackbar(strings.vpnPermissionDenied) }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun navigateSingleTop(route: String) {
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    fun startCoreIfStopped() {
        fun tryStartFromCurrentState() {
            val state = app.coreController.coreState.value
            val prepareIntent = if (state == CoreState.STOPPED && settings.serviceMode == ServiceMode.VPN) {
                VpnService.prepare(context)
            } else {
                null
            }
            when (decideStartCoreAction(state, prepareIntent != null)) {
                StartCoreDecision.START_NOW -> app.coreController.start(context)
                StartCoreDecision.REQUEST_VPN_PERMISSION -> prepareIntent?.let { vpnPermissionLauncher.launch(it) }
                StartCoreDecision.IGNORE_ALREADY_ACTIVE -> Unit
                StartCoreDecision.WAIT_FOR_STOP -> {
                    scope.launch {
                        val settled = withTimeoutOrNull(3_000L) {
                            app.coreController.coreState.first { it != CoreState.STOPPING }
                        }
                        if (settled == CoreState.STOPPED) {
                            val retryPrepare = if (settings.serviceMode == ServiceMode.VPN) {
                                VpnService.prepare(context)
                            } else {
                                null
                            }
                            when (decideStartCoreAction(app.coreController.coreState.value, retryPrepare != null)) {
                                StartCoreDecision.START_NOW -> app.coreController.start(context)
                                StartCoreDecision.REQUEST_VPN_PERMISSION -> retryPrepare?.let { vpnPermissionLauncher.launch(it) }
                                StartCoreDecision.IGNORE_ALREADY_ACTIVE,
                                StartCoreDecision.WAIT_FOR_STOP,
                                -> Unit
                            }
                        }
                    }
                }
            }
        }
        tryStartFromCurrentState()
    }

    fun toggleCore() {
        val state = app.coreController.coreState.value
        if (state == CoreState.RUNNING || state == CoreState.STARTING) {
            app.coreController.stop(context)
            return
        }
        startCoreIfStopped()
    }

    val singBoxDashboardLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        app.setDashboardSessionActive(false)
        when (result.resultCode) {
            SingBoxDashboardActivity.RESULT_ACTION_START_CORE -> startCoreIfStopped()
            SingBoxDashboardActivity.RESULT_ACTION_OPEN_SETTINGS -> navigateSingleTop("settings")
        }
    }

    fun launchIsolatedSingBoxDashboard() {
        app.setDashboardSessionActive(true)
        singBoxDashboardLauncher.launch(
            SingBoxDashboardActivity.createIntent(
                context = context,
                settings = settings,
            ),
        )
    }

    fun importTextPayload(rawText: String, groupId: Long, fromQr: Boolean = false) {
        val text = rawText.trim()
        if (text.isBlank()) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    if (fromQr) strings.qrNoValidNodes else strings.clipboardEmpty,
                )
            }
            return
        }
        scope.launch {
            // NekoBox-aligned behavior: if payload contains subscription URL(s) (or clash:// / sing-box:// / sub://),
            // automatically fetch & create subscription group(s) instead of adding an HTTP proxy node.
            val subUrls = SubscriptionParser.extractSubscriptionUrls(text)
            if (subUrls.isNotEmpty()) {
                val toastJob = launch {
                    snackbarHostState.showSnackbar(
                        message = if (fromQr) strings.importingScannedSubscription else strings.importingSubscription,
                        duration = androidx.compose.material3.SnackbarDuration.Indefinite,
                    )
                }
                var totalNodes = 0
                var lastSubName = ""
                var lastError: String? = null
                for (subUrl in subUrls) {
                    val res = app.repository.createAndFetchSubscriptionDetailed("", subUrl)
                    res.fold(
                        onSuccess = { (name, count) ->
                            lastSubName = name
                            totalNodes += count
                        },
                        onFailure = { err ->
                            lastError = err.message ?: ""
                        },
                    )
                }
                toastJob.cancel()
                snackbarHostState.currentSnackbarData?.dismiss()
                val msg = when {
                    totalNodes > 0 && subUrls.size == 1 -> strings.subscriptionAddedNamed(lastSubName, totalNodes)
                    totalNodes > 0 -> strings.subscriptionAdded(totalNodes)
                    else -> strings.subscriptionFailed(lastError.orEmpty())
                }
                snackbarHostState.showSnackbar(msg)
                return@launch
            }

            val count = app.repository.importFromText(text, groupId)
            val msg = when {
                count > 0 -> strings.importedNodes(count)
                fromQr -> strings.qrNoValidNodes
                else -> strings.noValidNodesInClipboard
            }
            snackbarHostState.showSnackbar(msg)
        }
    }

    fun importClipboard(groupId: Long) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        importTextPayload(clipText, groupId, fromQr = false)
    }

    fun openQrScanner(groupId: Long) {
        qrScanTargetGroupId = groupId
        navigateSingleTop("qr_scanner")
    }

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        scope.launch { snackbarHostState.showSnackbar(strings.copiedToClipboard) }
    }

    val selectedProfile = remember(allProfiles, settings.selectedProfileId) {
        allProfiles.firstOrNull { it.id == settings.selectedProfileId }
    }
    // Active subscription/group strictly tied to the current outbound's group (used by Profiles ✓ 当前)
    val activeGroupId = remember(groups, selectedProfile, settings.selectedGroupId) {
        val outboundGroup = selectedProfile?.groupId?.takeIf { gid -> groups.any { it.id == gid } }
        outboundGroup
            ?: settings.selectedGroupId.takeIf { gid -> groups.any { it.id == gid } }
            ?: groups.firstOrNull()?.id
            ?: -1L
    }
    // Local browsing tab state for Proxies screen: switching tabs in Proxies ONLY changes what is
    // viewed there and NEVER triggers active subscription switching or outbound changes.
    var viewingGroupId by rememberSaveable { mutableLongStateOf(-1L) }
    val effectiveViewingGroupId = remember(groups, viewingGroupId, activeGroupId) {
        when {
            groups.any { it.id == viewingGroupId } -> viewingGroupId
            groups.any { it.id == activeGroupId } -> activeGroupId
            else -> groups.firstOrNull()?.id ?: -1L
        }
    }
    val viewingGroup = groups.firstOrNull { it.id == effectiveViewingGroupId }
    val viewingFullConfig = viewingGroup?.importMode.equals("FULL_CONFIG", ignoreCase = true)
    val bindingProfileId = resolveRoutingProfileId(
        routingProfiles,
        viewingGroup?.routingProfileId,
        settings.activeRoutingProfileId,
    )
    val bindingOriginId = remember(allRules, viewingFullConfig, effectiveViewingGroupId) {
        if (viewingFullConfig && allRules.any { it.originGroupId == effectiveViewingGroupId }) {
            effectiveViewingGroupId
        } else {
            0L
        }
    }
    val bindingRules = remember(allRules, bindingOriginId, bindingProfileId) {
        allRules.filter { it.belongsToPolicyScope(bindingOriginId, bindingProfileId) }
    }
    val ruleCountByGroupTag = remember(bindingRules, policyGroups, viewingFullConfig, effectiveViewingGroupId, bindingOriginId) {
        val groupOrigin = if (viewingFullConfig && policyGroups.any { it.originGroupId == effectiveViewingGroupId }) {
            effectiveViewingGroupId
        } else {
            0L
        }
        if (groupOrigin != bindingOriginId) return@remember emptyMap<String, Int>()
        val primaryTag = policyGroups.firstOrNull { it.originGroupId == groupOrigin }?.tag.orEmpty()
        val counts = LinkedHashMap<String, Int>()
        bindingRules.forEach { r ->
            if (!r.enabled) return@forEach
            val ob = r.outbound.trim()
            val tag = when {
                ob.startsWith("pg:") -> ob.removePrefix("pg:").trim()
                ob.equals("proxy", true) -> primaryTag
                ob.equals("direct", true) || ob.equals("block", true) || ob.startsWith("node:") -> ""
                else -> ob
            }
            if (tag.isNotEmpty()) {
                counts[tag] = (counts[tag] ?: 0) + 1
            }
        }
        counts
    }
    val nodeCountByGroup = remember(allProfiles) {
        allProfiles.groupingBy { it.groupId }.eachCount()
    }

    CompositionLocalProvider(
        LocalStrings provides strings,
        // Disable default stretch EdgeEffect overscroll app-wide so custom spring overscroll stays consistent.
        LocalOverscrollConfiguration provides null,
    ) {
        HacBoxTheme(
            themeMode = settings.themeMode,
            dynamicColor = settings.dynamicColor,
            pureBlackDark = settings.pureBlackDark,
            seedColorIndex = settings.seedColorIndex,
        ) {
            val surfaces = LocalPrismSurfaces.current
            val isDark = surfaces.isDark
            val view = LocalView.current
            SideEffect {
                val window = (view.context as? Activity)?.window ?: return@SideEffect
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
            Box(modifier = Modifier.fillMaxSize()) {
                val currentNavEntry by navController.currentBackStackEntryAsState()
                fun isBehindChild(entry: NavBackStackEntry): Boolean {
                    return currentNavEntry != null &&
                        navController.previousBackStackEntry?.id == entry.id
                }

                // Unified spatial page transitions (spring slide, -30% parallax,
                // GPU depth scrim, dynamic screen rounded-corner clip, and native Predictive Back).
                NavHost(
                    navController = navController,
                    startDestination = "home",
                    enterTransition = { PrismMotion.pageEnterTransition() },
                    exitTransition = { PrismMotion.pageExitTransition() },
                    popEnterTransition = { PrismMotion.pagePopEnterTransition() },
                    popExitTransition = { PrismMotion.pagePopExitTransition() },
                ) {
                    composable("home") { entry ->
                        val hazeState = remember { HazeState() }
                        val isHomeTop = !isBehindChild(entry)
                        val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
                        var tabTransitionSeq by remember { mutableIntStateOf(0) }
                        val showDirectModeHint: () -> Unit = {
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(strings.directModeLockedHint)
                            }
                        }
                        val dockItems = remember(strings) {
                            listOf(
                                GlassDockItem(
                                    key = "dashboard",
                                    label = strings.tabDashboard,
                                    glyph = HacGlyph.Dashboard,
                                ),
                                GlassDockItem(
                                    key = "proxies",
                                    label = strings.tabProxies,
                                    glyph = HacGlyph.Proxies,
                                ),
                                GlassDockItem(
                                    key = "profiles",
                                    label = strings.tabProfiles,
                                    glyph = HacGlyph.Profiles,
                                ),
                                GlassDockItem(
                                    key = "tools",
                                    label = strings.tabTools,
                                    glyph = HacGlyph.Tools,
                                ),
                            )
                        }

                        PrismHomeDepthContainer { isHomeSettledState ->
                            // Single shared HazeState across all home tabs with strict per-tab HazeArea
                            // keys & canDrawArea filtering + zero-overlap fade-through (zero ghosting).
                            AnimatedContent(
                                targetState = currentTab,
                                transitionSpec = {
                                    ContentTransform(
                                        targetContentEnter = PrismMotion.tabEnterTransition(),
                                        initialContentExit = PrismMotion.tabExitTransition(),
                                        targetContentZIndex = tabTransitionSeq.toFloat(),
                                    )
                                },
                                modifier = Modifier.fillMaxSize(),
                                label = "topTabTransition",
                            ) { tab ->
                                val isSelectedTab = tab == currentTab
                                val isActiveTab = isSelectedTab && isHomeTop
                                val tabHazeKey = tab.name
                                when (tab) {
                                    TopTab.DASHBOARD -> DashboardScreen(
                                        coreController = app.coreController,
                                        settings = settings,
                                        selectedProfile = selectedProfile,
                                        policyModels = if (settings.policyGroupsEnabled) {
                                            rememberPolicyGroupModels(
                                                persistedGroups = activeScopedPolicyGroups,
                                                runtimeGroups = app.coreController.runtimeGroups.collectAsStateWithLifecycle().value,
                                                profiles = allProfiles,
                                                decodeConfig = app.repository::decodeConfig,
                                                stripEmojis = settings.stripGroupEmojis,
                                                isEnglish = isEnglishLanguage(settings.language),
                                                activeSubGroupId = resolvedDashActiveGroupId,
                                                includeCandidates = false,
                                            ).orEmpty()
                                        } else {
                                            emptyList()
                                        },
                                        onOpenPolicyGroup = { rawTag ->
                                            viewingGroupId = activeGroupId
                                            focusedPolicyGroupTag = rawTag
                                            tabTransitionSeq++
                                            currentTab = TopTab.PROXIES
                                        },
                                        onTestPolicyGroup = { gTag ->
                                            if (coreStateRoot == com.hacrubin.hacbox.data.model.CoreState.RUNNING) {
                                                app.coreController.testPolicyGroup(gTag)
                                            } else {
                                                app.coreController.testGroupProfiles(effectiveViewingGroupId)
                                            }
                                        },
                                        hazeState = hazeState,
                                        hazeSourceKey = tabHazeKey,
                                        isActiveTab = isActiveTab,
                                        isHazeActive = isSelectedTab,
                                        onToggleCore = ::toggleCore,
                                        onSelectOutboundMode = { mode -> app.coreController.setOutboundMode(context, mode) },
                                        onTestSelectedProfile = { app.coreController.testSingleProfile(it) },
                                        onCopyIp = { ip -> copyToClipboard("Egress IP", ip) },
                                        onCopyText = { label, text -> copyToClipboard(label, text) },
                                        onUpdateLocalProxy = { port, allowLan, appendHttpProxy ->
                                            app.coreController.updateSettingsAndReload(context) {
                                                it.copy(
                                                    mixedPort = port,
                                                    allowLan = allowLan,
                                                    appendHttpProxy = appendHttpProxy,
                                                )
                                            }
                                            scope.launch {
                                                snackbarHostState.currentSnackbarData?.dismiss()
                                                snackbarHostState.showSnackbar(strings.localProxySaved)
                                            }
                                        },
                                        onOpenProxies = {
                                            viewingGroupId = activeGroupId
                                            tabTransitionSeq++
                                            currentTab = TopTab.PROXIES
                                        },
                                        onOpenTrafficStats = { navigateSingleTop("traffic_stats") },
                                        onOpenConnections = { navigateSingleTop("connections") },
                                        onSelectDashboardStyle = { style ->
                                            scope.launch {
                                                app.settingsRepository.update { it.copy(dashboardStyle = style) }
                                            }
                                        },
                                        onDismissError = { app.coreController.clearError() },
                                    )

                                    TopTab.PROXIES -> ProxiesScreen(
                                        groups = groups,
                                        fileActions = groupFileActions,
                                        selectedGroupId = effectiveViewingGroupId,
                                        activeSubGroupId = activeGroupId,
                                        profiles = allProfiles,
                                        selectedProfileId = settings.selectedProfileId,
                                        testingProfileIdsFlow = app.coreController.testingProfileIds,
                                        gridColumns = settings.proxyGridColumns,
                                        sortMode = settings.proxySortMode,
                                        showFloatingTestFab = settings.proxyFloatingTestFab,
                                        isDirectMode = isDirectMode,
                                        hazeState = hazeState,
                                        hazeSourceKey = tabHazeKey,
                                        isActiveTab = isSelectedTab,
                                        policyGroupsEnabled = settings.policyGroupsEnabled,
                                        stripGroupEmojis = settings.stripGroupEmojis,
                                        language = settings.language,
                                        isCoreRunning = coreStateRoot == com.hacrubin.hacbox.data.model.CoreState.RUNNING,
                                        policyGroups = policyGroups,
                                        ruleCountByGroupTag = ruleCountByGroupTag,
                                        runtimeGroupsFlow = app.coreController.runtimeGroups,
                                        testingGroupTagsFlow = app.coreController.testingGroupTags,
                                        focusedPolicyGroupTag = focusedPolicyGroupTag,
                                        onConsumeFocusedPolicyGroup = { focusedPolicyGroupTag = null },
                                        decodeConfig = app.repository::decodeConfig,
                                        onToggleStripGroupEmojis = {
                                            scope.launch {
                                                app.settingsRepository.update { it.copy(stripGroupEmojis = !it.stripGroupEmojis) }
                                            }
                                        },
                                        onSelectPolicyOutbound = { gTag, targetTag, subGroupId ->
                                            scope.launch {
                                                val res = app.coreController.selectPolicyOutbound(
                                                    groupTag = gTag,
                                                    targetTag = targetTag,
                                                    subGroupId = subGroupId,
                                                    context = context,
                                                )
                                                if (res.isFailure) {
                                                    snackbarHostState.showSnackbar(res.exceptionOrNull()?.message ?: "Switch failed")
                                                }
                                            }
                                        },
                                        onTestPolicyGroup = { gTag ->
                                            if (coreStateRoot == com.hacrubin.hacbox.data.model.CoreState.RUNNING &&
                                                effectiveViewingGroupId == activeGroupId
                                            ) {
                                                app.coreController.testPolicyGroup(gTag)
                                            } else {
                                                app.coreController.testGroupProfiles(effectiveViewingGroupId)
                                            }
                                        },
                                        onApplyPolicyTemplate = {
                                            scope.launch {
                                                val res = app.coreController.applyDefaultPolicyTemplateAndReload(context)
                                                if (res.isFailure) {
                                                    snackbarHostState.showSnackbar(
                                                        res.exceptionOrNull()?.message ?: "Failed to apply default policy groups",
                                                    )
                                                }
                                            }
                                        },
                                        onOpenPolicyGroupEditor = { dto ->
                                            editingPolicyGroupTarget = dto
                                            navigateSingleTop("policy_group_editor")
                                        },
                                        onDeletePolicyGroup = { dto ->
                                            scope.launch {
                                                app.repository.deletePolicyGroup(dto.id)
                                                app.coreController.reloadIfRunning(context)
                                            }
                                        },
                                        onCreateNewChainProfile = { gid ->
                                            editingProfileTarget = gid to null
                                            navigateSingleTop("chain_editor")
                                        },
                                        onDirectModeTapHint = showDirectModeHint,
                                        onSelectGroup = { gid ->
                                            viewingGroupId = gid
                                        },
                                        onSelectSortMode = { mode ->
                                            scope.launch { app.settingsRepository.update { it.copy(proxySortMode = mode) } }
                                        },
                                        onSelectProfile = { profile ->
                                            app.coreController.selectProfile(context, profile.id, profile.groupId)
                                        },
                                        onTestSingle = { app.coreController.testSingleProfile(it) },
                                        onTestAllInGroup = { app.coreController.testGroupProfiles(it) },
                                        onEditProfile = { profile ->
                                            editingProfileTarget = profile.groupId to profile
                                            if (profile.protocolEnum == com.hacrubin.hacbox.data.model.ProxyProtocol.CHAIN) {
                                                navigateSingleTop("chain_editor")
                                            } else {
                                                editingNewProtocol = profile.protocolEnum
                                                navigateSingleTop("editor")
                                            }
                                        },
                                        onCreateNewProfile = { gid ->
                                            editingNewProtocol = com.hacrubin.hacbox.data.model.ProxyProtocol.VLESS
                                            editingProfileTarget = gid to null
                                            navigateSingleTop("editor")
                                        },
                                        onImportClipboard = ::importClipboard,
                                        onScanQrCode = ::openQrScanner,
                                        onCopyShareLink = { profile ->
                                            val cfg = app.repository.decodeConfigOrNull(profile)
                                            val link = cfg?.let { ShareLinkParser.exportLink(profile.name, it).trim() }.orEmpty()
                                            if (link.isEmpty()) {
                                                scope.launch { snackbarHostState.showSnackbar(strings.exportNoNodes) }
                                            } else {
                                                copyToClipboard(profile.name, link)
                                            }
                                        },
                                        onDeleteProfile = { profile ->
                                            scope.launch { app.repository.deleteProfile(profile) }
                                        },
                                        onToggleGridColumns = {
                                            scope.launch {
                                                app.settingsRepository.update {
                                                    it.copy(proxyGridColumns = if (it.proxyGridColumns == 2) 1 else 2)
                                                }
                                            }
                                        },
                                        onExportAllNodes = { gid ->
                                            scope.launch {
                                                val res = app.repository.exportGroupShareLinks(gid)
                                                if (res.exported <= 0 || res.links.isBlank()) {
                                                    snackbarHostState.showSnackbar(strings.exportNoNodes)
                                                } else {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                    cm?.setPrimaryClip(ClipData.newPlainText("HacBox Nodes", res.links))
                                                    snackbarHostState.showSnackbar(strings.exportedAllNodes(res.exported, res.skipped))
                                                }
                                            }
                                        },
                                        onDeduplicateNodes = { gid ->
                                            scope.launch {
                                                val res = app.repository.deduplicateGroupProfiles(gid)
                                                if (res.removed > 0 && res.needsReload) {
                                                    app.coreController.reloadIfRunning(context)
                                                }
                                                snackbarHostState.showSnackbar(strings.deduplicatedNodes(res.removed))
                                            }
                                        },
                                        onClearLatencies = { gid ->
                                            scope.launch { app.repository.clearGroupLatencies(gid) }
                                        },
                                        onRemoveFailed = { gid ->
                                            scope.launch { app.repository.removeFailedInGroup(gid) }
                                        },
                                    )

                                    TopTab.PROFILES -> ProfilesScreen(
                                        groups = groups,
                                        fileActions = groupFileActions,
                                        routingProfiles = routingProfiles,
                                        selectedGroupId = activeGroupId,
                                        nodeCountByGroup = nodeCountByGroup,
                                        refreshingGroupIds = refreshingGroups,
                                        expandedGroupIds = settings.expandedProfileGroupIds,
                                        isDirectMode = isDirectMode,
                                        hazeState = hazeState,
                                        hazeSourceKey = tabHazeKey,
                                        isActiveTab = isSelectedTab,
                                        onToggleGroupExpanded = { gid ->
                                            scope.launch {
                                                app.settingsRepository.update { cur ->
                                                    val next = if (gid in cur.expandedProfileGroupIds) {
                                                        cur.expandedProfileGroupIds - gid
                                                    } else {
                                                        cur.expandedProfileGroupIds + gid
                                                    }
                                                    cur.copy(expandedProfileGroupIds = next)
                                                }
                                            }
                                        },
                                        onDirectModeTapHint = showDirectModeHint,
                                        onSelectGroup = { gid ->
                                            if (gid == activeGroupId && selectedProfile?.groupId == gid) {
                                                return@ProfilesScreen
                                            }
                                            app.coreController.activateGroup(
                                                context = context,
                                                groupId = gid,
                                                onError = { errMsg ->
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar(errMsg)
                                                    }
                                                },
                                            ) { chosen ->
                                                scope.launch {
                                                    if (chosen != null) {
                                                        viewingGroupId = gid
                                                    } else {
                                                        snackbarHostState.showSnackbar(strings.noNodesYet)
                                                    }
                                                }
                                            }
                                        },
                                        onRefreshGroup = { group ->
                                            scope.launch {
                                                val res = app.repository.refreshSubscriptionDetailed(group)
                                                res.onSuccess { outcome ->
                                                    if (outcome.activeOutboundChanged) {
                                                        app.coreController.reloadIfRunning(context)
                                                    }
                                                }
                                                val msg = res.fold(
                                                    onSuccess = { strings.subscriptionUpdated(group.name, it.nodeCount) },
                                                    onFailure = { strings.subscriptionFailed(it.message ?: "") },
                                                )
                                                snackbarHostState.showSnackbar(msg)
                                            }
                                        },
                                        onRefreshAllSubscriptions = {
                                            scope.launch {
                                                val subs = groups.filter { it.groupType == GroupType.SUBSCRIPTION }
                                                var updatedNodes = 0
                                                var shouldReload = false
                                                for (sub in subs) {
                                                    app.repository.refreshSubscriptionDetailed(sub).onSuccess { outcome ->
                                                        updatedNodes += outcome.nodeCount
                                                        if (outcome.activeOutboundChanged) shouldReload = true
                                                    }
                                                }
                                                if (shouldReload) {
                                                    app.coreController.reloadIfRunning(context)
                                                }
                                                if (subs.isNotEmpty()) {
                                                    snackbarHostState.showSnackbar(strings.importedNodes(updatedNodes))
                                                }
                                            }
                                        },
                                        onDeleteGroup = { group ->
                                            scope.launch {
                                                app.repository.deleteGroup(group)
                                                app.settingsRepository.update { cur ->
                                                    cur.copy(expandedProfileGroupIds = cur.expandedProfileGroupIds - group.id)
                                                }
                                            }
                                        },
                                        onDeleteGroups = { targets ->
                                            scope.launch {
                                                val deletedIds = targets.map { it.id }.toSet()
                                                app.repository.deleteGroups(targets)
                                                app.settingsRepository.update { cur ->
                                                    cur.copy(expandedProfileGroupIds = cur.expandedProfileGroupIds - deletedIds)
                                                }
                                            }
                                        },
                                        onReorderGroups = { orderedIds ->
                                            scope.launch { app.repository.reorderGroups(orderedIds) }
                                        },
                                        onEditGroup = { group, newName, newUrl, newUa, autoUpdate, intervalHours, importMode, routingProfileId ->
                                            scope.launch {
                                                val modeChanged = !group.importMode.equals(importMode, ignoreCase = true)
                                                val routingChanged = group.routingProfileId != routingProfileId
                                                val updated = app.repository.updateGroupInfo(
                                                    groupId = group.id,
                                                    name = newName,
                                                    subscriptionUrl = newUrl,
                                                    userAgent = newUa,
                                                    autoUpdate = autoUpdate,
                                                    autoUpdateIntervalHours = intervalHours,
                                                    importMode = importMode,
                                                    routingProfileId = routingProfileId,
                                                )
                                                if (updated != null) {
                                                    if (modeChanged && updated.importMode.equals("FULL_CONFIG", true) && updated.subscriptionUrl.isNotBlank()) {
                                                        val refRes = app.repository.refreshSubscriptionDetailed(updated)
                                                        if (refRes.getOrNull()?.activeOutboundChanged == true || updated.id == activeGroupId) {
                                                            app.coreController.reloadIfRunning(context)
                                                        }
                                                    } else if ((modeChanged || routingChanged) && updated.id == activeGroupId) {
                                                        app.coreController.reloadIfRunning(context)
                                                    }
                                                    snackbarHostState.showSnackbar(strings.groupSavedMsg)
                                                }
                                            }
                                        },
                                        onCopySubscriptionUrl = { group ->
                                            if (group.subscriptionUrl.isNotBlank()) {
                                                copyToClipboard(group.name, group.subscriptionUrl)
                                            }
                                        },
                                        onAddSubscription = { name, url, importMode, autoUpdate, intervalHours ->
                                            scope.launch {
                                                val res = app.repository.createAndFetchSubscriptionDetailed(
                                                    name = name,
                                                    url = url,
                                                    importMode = importMode,
                                                    autoUpdate = autoUpdate,
                                                    autoUpdateIntervalHours = intervalHours,
                                                )
                                                val msg = res.fold(
                                                    onSuccess = { (resolvedName, count) ->
                                                        strings.subscriptionAddedNamed(resolvedName, count)
                                                    },
                                                    onFailure = { strings.subscriptionFailed(it.message ?: "") },
                                                )
                                                snackbarHostState.showSnackbar(msg)
                                            }
                                        },
                                        onAddManualGroup = { name ->
                                            scope.launch {
                                                app.repository.createManualGroup(name)
                                                snackbarHostState.showSnackbar(strings.groupCreated)
                                            }
                                        },
                                        onImportRawConfig = { name, rawContent, importMode ->
                                            scope.launch {
                                                val res = app.repository.importRawFullConfig(name, rawContent, importMode)
                                                val msg = res.fold(
                                                    onSuccess = { s ->
                                                        strings.groupFileImported(s.nodeCount, s.groupCount, s.ruleCount)
                                                    },
                                                    onFailure = { strings.subscriptionFailed(it.message ?: "") },
                                                )
                                                snackbarHostState.showSnackbar(msg)
                                            }
                                        },
                                        onOpenOverrides = { navigateSingleTop("overrides") },
                                        policyGroupsEnabled = settings.policyGroupsEnabled,
                                        isEnglish = com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language),
                                        onImportFromClipboard = ::importClipboard,
                                        onScanQrCode = ::openQrScanner,
                                    )

                                    TopTab.TOOLS -> ToolsScreen(
                                        repository = app.repository,
                                        activeConnectionCountFlow = app.coreController.activeConnectionCount,
                                        logCountFlow = app.coreController.logCount,
                                        rulesFlow = app.repository.rulesFlow,
                                        settings = settings,
                                        coreState = coreStateRoot,
                                        activeControllerStatus = activeControllerStatusRoot,
                                        tailscaleStatus = app.coreController.tailscaleStatus.collectAsStateWithLifecycle().value,
                                        coreVersion = app.coreController.coreVersion,
                                        hasAppUpdate = updateSnapshotRoot.result?.app?.let { info ->
                                            isAppUpdateAvailable(
                                                info = info,
                                                versionName = BuildConfig.VERSION_NAME,
                                                versionCode = BuildConfig.VERSION_CODE,
                                            )
                                        } == true,
                                        hazeState = hazeState,
                                        hazeSourceKey = tabHazeKey,
                                        isActiveTab = isSelectedTab,
                                        onOpenTrafficStats = { navigateSingleTop("traffic_stats") },
                                        onOpenConnections = { navigateSingleTop("connections") },
                                        onOpenLogs = { navigateSingleTop("logs") },
                                        onOpenSingBoxDashboard = {
                                            if (SingBoxDashboardActivity.isRuntimeReady(settings, coreStateRoot, activeControllerStatusRoot)) {
                                                launchIsolatedSingBoxDashboard()
                                            } else {
                                                navigateSingleTop("singbox_dashboard")
                                            }
                                        },
                                        onOpenRouting = { navigateSingleTop("routing") },
                                        onOpenRuleSets = { navigateSingleTop("rule_sets") },
                                        onOpenAppProxy = { navigateSingleTop("app_proxy") },
                                        onOpenAgent = { navigateSingleTop("agent") },
                                        onOpenTailscale = { navigateSingleTop("tailscale") },
                                        onOpenSettings = { navigateSingleTop("settings") },
                                        onOpenCloudSync = { navigateSingleTop("cloud_sync") },
                                        onOpenAppUpdates = { navigateSingleTop("updates/app") },
                                        onOpenCoreUpdates = { navigateSingleTop("updates/core") },
                                    )
                                }
                            }

                            // FlClash-inspired Liquid Glass Floating Pill Navigation Dock
                            // Keep blurEnabled constant across home->child transitions so Haze never snaps
                            // to fallbackTint and flashes when entering a secondary screen.
                            FloatingGlassNavigationDock(
                                items = dockItems,
                                selectedIndex = currentTab.ordinal,
                                hazeState = hazeState,
                                activeHazeKey = currentTab.name,
                                onSelect = { idx ->
                                    val next = TopTab.entries[idx.coerceIn(0, TopTab.entries.lastIndex)]
                                    if (next != currentTab) {
                                        tabTransitionSeq++
                                        currentTab = next
                                    }
                                },
                                hapticsEnabled = settings.navBarHapticsEnabled,
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }

                    composable("traffic_stats") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            TrafficStatsScreen(
                                coreController = app.coreController,
                                repository = app.repository,
                                settings = settings,
                                profiles = allProfiles,
                                onUpdateTrafficFilters = { includeProxy, includeDirect, minBytes ->
                                    scope.launch {
                                        app.settingsRepository.update { cur ->
                                            cur.copy(
                                                trafficIncludeProxy = includeProxy,
                                                trafficIncludeDirect = includeDirect,
                                                trafficMinBytes = minBytes.coerceAtLeast(0L),
                                            )
                                        }
                                    }
                                },
                                onClearAllTraffic = {
                                    scope.launch {
                                        app.coreController.trafficDbMutex.withLock {
                                            app.coreController.notifyAppTrafficCleared()
                                            app.repository.clearAllAppTraffic()
                                            app.repository.resetAllProfileTraffic()
                                        }
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(strings.trafficClearAllDone)
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("connections") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            ConnectionsScreen(
                                connectionsFlow = app.coreController.connections,
                                policyGroups = if (settings.policyGroupsEnabled) activeScopedPolicyGroups else emptyList(),
                                stripGroupEmojis = settings.stripGroupEmojis,
                                onRefreshConnections = { app.coreController.refreshConnectionsNow() },
                                onQuickRoute = { req ->
                                    scope.launch {
                                        val activeGrp = groups.firstOrNull { it.id == activeGroupId }
                                        val targetProfileId = if (activeRuleOriginGroupId > 0L) {
                                            com.hacrubin.hacbox.data.db.RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
                                        } else {
                                            activeGrp?.routingProfileId?.takeIf { it.isNotBlank() }
                                                ?: settings.activeRoutingProfileId.ifBlank { "default" }
                                        }
                                        val existing = app.repository.getAllRules()
                                            .filter {
                                                it.originGroupId == activeRuleOriginGroupId &&
                                                    (activeRuleOriginGroupId > 0L || it.profileId.ifBlank { "default" } == targetProfileId)
                                            }
                                        val topOrder = (existing.minOfOrNull { it.orderIndex } ?: 1) - 1
                                        val rule = com.hacrubin.hacbox.data.db.RoutingRuleEntity(
                                            name = req.ruleName,
                                            enabled = true,
                                            orderIndex = topOrder,
                                            packages = if (req.matchByApp) req.matchValue else "",
                                            domains = if (!req.matchByApp) req.matchValue else "",
                                            outbound = req.outbound,
                                            originGroupId = activeRuleOriginGroupId,
                                            profileId = targetProfileId,
                                        )
                                        app.repository.saveRule(rule)
                                        app.coreController.reloadIfRunning(context)
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(strings.connRouteAdded(req.ruleName))
                                    }
                                },
                                onCloseConnection = { app.coreController.closeConnection(it) },
                                onCloseAll = { app.coreController.closeAllConnections() },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("logs") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            LogsScreen(
                                logsFlow = app.coreController.logs,
                                onAttachLogs = { app.coreController.attachLogObserver() },
                                onDetachLogs = { app.coreController.detachLogObserver() },
                                onClearLogs = { app.coreController.clearLogs() },
                                onCopyLogs = { dump -> copyToClipboard("HacBox Logs", dump) },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("singbox_dashboard") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            SingBoxDashboardScreen(
                                settings = settings,
                                coreState = coreStateRoot,
                                activeControllerStatus = activeControllerStatusRoot,
                                onStartCore = ::startCoreIfStopped,
                                onOpenSettings = { navigateSingleTop("settings") },
                                onLaunchIsolatedDashboard = {
                                    navController.popBackStack()
                                    launchIsolatedSingBoxDashboard()
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    listOf("agent", "agent-audit").forEach { route ->
                        composable(route) { entry ->
                            PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                                com.hacrubin.hacbox.ui.screens.AgentMcpScreen(
                                    app, settings.remoteMcp, coreStateRoot, route == "agent-audit",
                                    onAudit = { navigateSingleTop("agent-audit") },
                                    onMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                                    onBack = { navController.popBackStack() },
                                )
                            }
                        }
                    }
                    composable("tailscale") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.TailscaleScreen(
                                settings = settings,
                                coreState = coreStateRoot,
                                tailscaleStatusFlow = app.coreController.tailscaleStatus,
                                onRefreshStatus = { app.coreController.refreshTailscaleStatus() },
                                onSaveTailscaleConfig = { transformTs, reloadIfRunning ->
                                    val liveSettings = app.repository.settings.current()
                                    val nextTs = transformTs(liveSettings.tailscale)
                                    val candidate = liveSettings.copy(tailscale = nextTs)
                                    val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                        app.coreController.coreState.value == CoreState.STARTING
                                    if (nextTs.enabled || nextTs.controlUrl.isNotBlank() || (isRunning && reloadIfRunning)) {
                                        val check = app.repository.validateCandidateConfig(context, candidate)
                                        if (check.isFailure) {
                                            return@TailscaleScreen check.map { }
                                        }
                                    }
                                    if (isRunning && reloadIfRunning) {
                                        val outcome = app.coreController.updateSettingsAndAwaitReload(context) {
                                            it.copy(tailscale = transformTs(it.tailscale))
                                        }
                                        if (outcome == com.hacrubin.hacbox.data.model.ControllerApplyOutcome.DEGRADED_OR_FAILED) {
                                            Result.failure(
                                                IllegalStateException(
                                                    app.coreController.lastError.value?.takeIf { it.isNotBlank() }
                                                        ?: strings.tailscaleFailed,
                                                ),
                                            )
                                        } else {
                                            Result.success(Unit)
                                        }
                                    } else {
                                        app.coreController.updateSettingsSync {
                                            it.copy(tailscale = transformTs(it.tailscale))
                                        }
                                        Result.success(Unit)
                                    }
                                },
                                onSetExitNode = { stableId, exitNodeVal ->
                                    app.coreController.setTailscaleExitNode(stableId, exitNodeVal)
                                },
                                onPingPeer = { peerIp ->
                                    app.coreController.pingTailscalePeer(peerIp)
                                },
                                onLogout = {
                                    app.coreController.logoutTailscale()
                                },
                                onShowMessage = { msg ->
                                    scope.launch { snackbarHostState.showSnackbar(msg) }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("routing") { entry ->
                        val activeSubGroup = groups.firstOrNull { it.id == resolvedDashActiveGroupId }
                        val boundProfileId = activeSubGroup?.routingProfileId?.trim().orEmpty()
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            RoutingScreen(
                                rulesFlow = app.repository.rulesFlow,
                                routingProfiles = routingProfiles,
                                activeRoutingProfileId = settings.activeRoutingProfileId.ifBlank { "default" },
                                boundRoutingProfileId = boundProfileId,
                                activeOriginGroupId = activeRuleOriginGroupId,
                                profiles = allProfiles,
                                stripGroupEmojis = settings.stripGroupEmojis,
                                policyGroupsEnabled = settings.policyGroupsEnabled,
                                isEnglish = com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language),
                                onSelectRoutingProfile = { profileId ->
                                    scope.launch {
                                        val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                            app.coreController.coreState.value == CoreState.STARTING
                                        if (isRunning) {
                                            val check = app.repository.validateCandidateConfig(
                                                context,
                                                settings.copy(activeRoutingProfileId = profileId),
                                            )
                                            if (check.isFailure) {
                                                snackbarHostState.showSnackbar(
                                                    check.exceptionOrNull()?.message ?: "Routing profile validation failed",
                                                )
                                                return@launch
                                            }
                                        }
                                        app.coreController.updateSettingsAndReload(context) {
                                            it.copy(activeRoutingProfileId = profileId)
                                        }
                                    }
                                },
                                onSaveRoutingProfile = { rp, seedDefaults ->
                                    scope.launch {
                                        val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                            app.coreController.coreState.value == CoreState.STARTING
                                        if (isRunning && rp.id.isNotBlank()) {
                                            val resolvedGrpId = selectedProfile?.groupId?.takeIf { it > 0L }
                                                ?: settings.selectedGroupId.takeIf { it > 0L }
                                                ?: groups.firstOrNull()?.id
                                                ?: 0L
                                            val activeGrp = if (resolvedGrpId > 0L) app.repository.getGroup(resolvedGrpId) else null
                                            val effectiveProfileId = activeGrp?.routingProfileId?.trim()?.takeIf { it.isNotEmpty() }
                                                ?: settings.activeRoutingProfileId.ifBlank { "default" }
                                            if (rp.id == effectiveProfileId && activeRuleOriginGroupId == 0L) {
                                                val (curRules, _) = app.repository.effectiveRoutingForGroup(
                                                    subGroupId = resolvedGrpId,
                                                    policyMode = settings.policyGroupsEnabled,
                                                    globalProfileId = settings.activeRoutingProfileId,
                                                )
                                                val nextOut = if (rp.defaultOutbound.equals("direct", ignoreCase = true)) "direct" else "proxy"
                                                val check = app.repository.validateCandidateConfig(
                                                    context = context,
                                                    settings = settings,
                                                    overrideRouting = curRules to nextOut,
                                                )
                                                if (check.isFailure) {
                                                    snackbarHostState.showSnackbar(
                                                        check.exceptionOrNull()?.message ?: "Routing profile validation failed",
                                                    )
                                                    return@launch
                                                }
                                            }
                                        }
                                        val saved = app.repository.saveRoutingProfile(rp, seedDefaults)
                                        if (rp.id.isBlank()) {
                                            app.coreController.updateSettingsAndReload(context) {
                                                it.copy(activeRoutingProfileId = saved.id)
                                            }
                                        } else {
                                            app.coreController.reloadIfRunning(context)
                                        }
                                    }
                                },
                                onDuplicateRoutingProfile = { sourceId, newName ->
                                    scope.launch {
                                        val created = app.repository.duplicateRoutingProfile(sourceId, newName)
                                        app.coreController.updateSettingsAndReload(context) {
                                            it.copy(activeRoutingProfileId = created.id)
                                        }
                                    }
                                },
                                onDeleteRoutingProfile = { profileId ->
                                    scope.launch {
                                        app.repository.deleteRoutingProfile(profileId)
                                        app.coreController.reloadIfRunning(context)
                                    }
                                },
                                onToggleRule = { id, enabled ->
                                    scope.launch {
                                        val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                            app.coreController.coreState.value == CoreState.STARTING
                                        if (isRunning) {
                                            val all = app.repository.getAllRules()
                                            val target = all.firstOrNull { it.id == id }
                                            if (target != null) {
                                                val resolvedGrpId = selectedProfile?.groupId?.takeIf { it > 0L }
                                                    ?: settings.selectedGroupId.takeIf { it > 0L }
                                                    ?: groups.firstOrNull()?.id
                                                    ?: 0L
                                                val activeGrp = if (resolvedGrpId > 0L) app.repository.getGroup(resolvedGrpId) else null
                                                val effectiveProfileId = activeGrp?.routingProfileId?.trim()?.takeIf { it.isNotEmpty() }
                                                    ?: settings.activeRoutingProfileId.ifBlank { "default" }
                                                val isFullSubOwnedNow = settings.policyGroupsEnabled &&
                                                    activeGrp?.importMode.equals("FULL_CONFIG", ignoreCase = true) == true &&
                                                    all.any { it.originGroupId == resolvedGrpId }
                                                val affectsActive = if (target.originGroupId > 0L) {
                                                    isFullSubOwnedNow && target.originGroupId == resolvedGrpId
                                                } else {
                                                    !isFullSubOwnedNow && target.profileId.ifBlank { "default" } == effectiveProfileId
                                                }
                                                if (affectsActive) {
                                                    val (activeRules, defaultOut) = app.repository.effectiveRoutingForGroup(
                                                        subGroupId = resolvedGrpId,
                                                        policyMode = settings.policyGroupsEnabled,
                                                        globalProfileId = settings.activeRoutingProfileId,
                                                    )
                                                    val candidateRules = if (enabled) {
                                                        val toggled = target.copy(enabled = true)
                                                        val merged = activeRules.filterNot { it.id == id } + toggled
                                                        merged.sortedWith(compareBy({ it.orderIndex }, { it.id }))
                                                    } else {
                                                        activeRules.filterNot { it.id == id }
                                                    }
                                                    val check = app.repository.validateCandidateConfig(
                                                        context = context,
                                                        settings = settings,
                                                        overrideRouting = candidateRules to defaultOut,
                                                    )
                                                    if (check.isFailure) {
                                                        snackbarHostState.showSnackbar(
                                                            check.exceptionOrNull()?.message ?: "Rule validation failed",
                                                        )
                                                        return@launch
                                                    }
                                                }
                                            }
                                        }
                                        app.repository.toggleRule(id, enabled)
                                        app.coreController.reloadIfRunning(context)
                                    }
                                },
                                onAddRule = { targetProfileId ->
                                    editingRuleTarget = com.hacrubin.hacbox.data.db.RoutingRuleEntity(
                                        name = "",
                                        outbound = "direct",
                                        originGroupId = activeRuleOriginGroupId,
                                        profileId = if (activeRuleOriginGroupId > 0L) {
                                            com.hacrubin.hacbox.data.db.RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
                                        } else {
                                            targetProfileId.ifBlank { "default" }
                                        },
                                    )
                                    navigateSingleTop("rule_editor")
                                },
                                onEditRule = { rule ->
                                    editingRuleTarget = rule
                                    navigateSingleTop("rule_editor")
                                },
                                onDeleteRule = { rule ->
                                    scope.launch {
                                        app.repository.deleteRule(rule)
                                        app.coreController.reloadIfRunning(context)
                                    }
                                },
                                onOpenRuleSets = { navigateSingleTop("rule_sets") },
                                onOpenOverrides = { navigateSingleTop("overrides") },
                                onUpdateRuleSets = {
                                    scope.launch {
                                        val loadingJob = launch { snackbarHostState.showSnackbar(strings.updatingRuleSets) }
                                        val finalRes = run {
                                            val customList = app.repository.getAllCustomRuleSets()
                                            val tags = (RuleSetManager.ALL_BUNDLED_TAGS + customList.map { it.tag }).distinct()
                                            val backups = mutableListOf<RuleSetManager.RuleSetFileBackup>()
                                            var backupFailure: Throwable? = null
                                            for (t in tags) {
                                                val bk = RuleSetManager.backupLocalFiles(context, t)
                                                if (bk.isFailure) {
                                                    backupFailure = bk.exceptionOrNull()
                                                    break
                                                }
                                                backups += bk.getOrThrow()
                                            }
                                            if (backupFailure != null) {
                                                backups.forEach { RuleSetManager.cleanupBackup(it) }
                                                Result.failure(backupFailure)
                                            } else {
                                                val failedTags = mutableListOf<String>()
                                                val res = RuleSetManager.updateAllRuleSets(
                                                    context = context,
                                                    source = settings.ruleSetSource,
                                                    customEntries = customList,
                                                    onCustomUpdated = { app.repository.saveCustomRuleSet(it) },
                                                    failedTagsOut = failedTags,
                                                )
                                                val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                                    app.coreController.coreState.value == CoreState.STARTING
                                                val check = if (res.isSuccess && isRunning) {
                                                    app.repository.validateCandidateConfig(context, settings)
                                                } else {
                                                    Result.success("")
                                                }
                                                val reloadOk = if (res.isSuccess && check.isSuccess && isRunning) {
                                                    app.coreController.reloadAndAwaitIfRunning(context)
                                                } else {
                                                    true
                                                }
                                                if (res.isFailure || check.isFailure || !reloadOk) {
                                                    val primaryErr = res.exceptionOrNull() ?: check.exceptionOrNull()
                                                        ?: IllegalStateException(app.coreController.lastError.value ?: "Updated rule-sets failed live reload")
                                                    val rbErrs = mutableListOf<String>()
                                                    backups.forEach { bk ->
                                                        RuleSetManager.restoreLocalFiles(context, bk).exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                    }
                                                    customList.forEach { prev ->
                                                        runCatching { app.repository.saveCustomRuleSet(prev) }.exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                    }
                                                    if (!reloadOk) {
                                                        app.coreController.reloadIfRunning(context)
                                                    }
                                                    if (rbErrs.isNotEmpty()) {
                                                        Result.failure(IllegalStateException("${primaryErr.message} (rollback issues: ${rbErrs.joinToString("; ")})", primaryErr))
                                                    } else {
                                                        Result.failure(primaryErr)
                                                    }
                                                } else {
                                                    backups.forEach { RuleSetManager.cleanupBackup(it) }
                                                    Result.success(res.getOrThrow() to failedTags.size)
                                                }
                                            }
                                        }
                                        loadingJob.cancel()
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        val msg = finalRes.fold(
                                            onSuccess = { (count, failCount) ->
                                                if (failCount > 0) {
                                                    val suffix = if (com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language)) {
                                                        " ($failCount failed)"
                                                    } else {
                                                        "（$failCount 项失败）"
                                                    }
                                                    strings.ruleSetsUpdated(count) + suffix
                                                } else {
                                                    strings.ruleSetsUpdated(count)
                                                }
                                            },
                                            onFailure = { strings.ruleSetsUpdateFailed(it.message ?: "") },
                                        )
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                },
                                onResetDefaultRules = { targetProfileId ->
                                    scope.launch {
                                        app.repository.resetDefaultRules(targetProfileId)
                                        app.coreController.reloadIfRunning(context)
                                        snackbarHostState.showSnackbar(strings.defaultRulesRestored)
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("app_proxy") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            AppProxyScreen(
                                settings = settings,
                                onUpdateSettingsOnly = { transform ->
                                    app.coreController.updateSettingsQueued(transform)
                                },
                                onReloadCoreIfRunning = {
                                    app.coreController.reloadAfterSettingsCommit(context)
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("settings") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            SettingsScreen(
                                settings = settings,
                                coreVersion = app.coreController.coreVersion,
                                onUpdateUiSettings = { transform ->
                                    scope.launch {
                                        app.settingsRepository.update(transform)
                                    }
                                },
                                onUpdateCoreSettings = { transform ->
                                    app.coreController.updateSettingsAndReload(context, transform)
                                },
                                onSaveAndAwaitCoreSettings = { expectation, transform ->
                                    app.coreController.updateSettingsAndAwaitReload(context, expectation, transform)
                                },
                                onSetPolicyGroupsEnabled = { enabled ->
                                    scope.launch {
                                        val res = app.coreController.setPolicyGroupsEnabledAndReload(context, enabled)
                                        if (res.isFailure) {
                                            snackbarHostState.showSnackbar(
                                                res.exceptionOrNull()?.message ?: "Failed to update policy groups mode",
                                            )
                                        }
                                    }
                                },
                                onOpenUpdates = { navigateSingleTop("updates/app") },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("cloud_sync") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            CloudSyncScreen(
                                settings = settings,
                                onUpdateUiSettings = { transform ->
                                    scope.launch {
                                        app.settingsRepository.update(transform)
                                    }
                                },
                                onReloadCoreIfRunning = {
                                    app.coreController.reloadIfRunning(context)
                                },
                                onShowMessage = { msg ->
                                    scope.launch { snackbarHostState.showSnackbar(msg) }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("updates/{tab}") { backStackEntry ->
                        val initialTab = if (backStackEntry.arguments?.getString("tab") == "core") {
                            UpdateTab.CORE
                        } else {
                            UpdateTab.APP
                        }
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(backStackEntry)) {
                            UpdateScreen(
                                settings = settings,
                                singBoxVersion = app.coreController.singBoxVersion,
                                initialTab = initialTab,
                                onUpdateRuleSets = {
                                    val backups = mutableListOf<RuleSetManager.RuleSetFileBackup>()
                                    var backupFailure: Throwable? = null
                                    for (t in RuleSetManager.ALL_BUNDLED_TAGS) {
                                        val bk = RuleSetManager.backupLocalFiles(context, t)
                                        if (bk.isFailure) {
                                            backupFailure = bk.exceptionOrNull()
                                            break
                                        }
                                        backups += bk.getOrThrow()
                                    }
                                    if (backupFailure != null) {
                                        backups.forEach { RuleSetManager.cleanupBackup(it) }
                                        Result.failure(backupFailure)
                                    } else {
                                        val res = RuleSetManager.updateAllRuleSets(context, settings.ruleSetSource)
                                        val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                            app.coreController.coreState.value == CoreState.STARTING
                                        val check = if (res.isSuccess && isRunning) {
                                            app.repository.validateCandidateConfig(context, settings)
                                        } else {
                                            Result.success("")
                                        }
                                        val reloadOk = if (res.isSuccess && check.isSuccess && isRunning) {
                                            app.coreController.reloadAndAwaitIfRunning(context)
                                        } else {
                                            true
                                        }
                                        if (res.isFailure || check.isFailure || !reloadOk) {
                                            val primaryErr = res.exceptionOrNull() ?: check.exceptionOrNull()
                                                ?: IllegalStateException(app.coreController.lastError.value ?: "Updated rule-sets failed live reload")
                                            val rbErrs = backups.mapNotNull { bk ->
                                                RuleSetManager.restoreLocalFiles(context, bk).exceptionOrNull()?.message
                                            }
                                            if (!reloadOk) {
                                                app.coreController.reloadIfRunning(context)
                                            }
                                            if (rbErrs.isNotEmpty()) {
                                                Result.failure(IllegalStateException("${primaryErr.message} (rollback issues: ${rbErrs.joinToString("; ")})", primaryErr))
                                            } else {
                                                Result.failure(primaryErr)
                                            }
                                        } else {
                                            backups.forEach { RuleSetManager.cleanupBackup(it) }
                                            res
                                        }
                                    }
                                },
                                onShowMessage = { msg ->
                                    scope.launch { snackbarHostState.showSnackbar(msg) }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("rule_sets") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.RuleSetsScreen(
                                customRuleSetsFlow = app.repository.customRuleSetsFlow,
                                settings = settings,
                                onSaveAndDownload = { rsEntry ->
                                    val normalizedTag = RuleSetManager.validateTag(rsEntry.tag) ?: rsEntry.tag.trim().lowercase()
                                    val backupRes = RuleSetManager.backupLocalFiles(context, normalizedTag)
                                    if (backupRes.isFailure) {
                                        Result.failure(backupRes.exceptionOrNull() ?: IllegalStateException("Rule-set backup failed"))
                                    } else {
                                        val backup = backupRes.getOrThrow()
                                        val prevEntry = app.repository.getAllCustomRuleSets()
                                            .firstOrNull { it.tag.equals(normalizedTag, ignoreCase = true) }
                                        val res = RuleSetManager.downloadCustomRuleSet(
                                            context = context,
                                            entry = rsEntry,
                                            source = settings.ruleSetSource,
                                        )
                                        if (res.isSuccess) {
                                            val saved = res.getOrThrow()
                                            val commitResult = runCatching {
                                                app.repository.saveCustomRuleSet(saved)
                                                val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                                    app.coreController.coreState.value == CoreState.STARTING
                                                if (isRunning) {
                                                    app.repository.validateCandidateConfig(context, settings).getOrThrow()
                                                    if (!app.coreController.reloadAndAwaitIfRunning(context)) {
                                                        error(app.coreController.lastError.value ?: "Rule-set live reload failed")
                                                    }
                                                }
                                                saved
                                            }
                                            if (commitResult.isFailure) {
                                                val primaryErr = commitResult.exceptionOrNull()
                                                    ?: IllegalStateException("Rule-set commit failed")
                                                val rbErrs = mutableListOf<String>()
                                                RuleSetManager.restoreLocalFiles(context, backup).exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                if (prevEntry != null) {
                                                    runCatching { app.repository.saveCustomRuleSet(prevEntry) }.exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                } else {
                                                    runCatching { app.repository.deleteCustomRuleSet(normalizedTag) }.exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                }
                                                app.coreController.reloadIfRunning(context)
                                                if (rbErrs.isNotEmpty()) {
                                                    Result.failure(IllegalStateException("${primaryErr.message} (rollback issues: ${rbErrs.joinToString("; ")})", primaryErr))
                                                } else {
                                                    Result.failure(primaryErr)
                                                }
                                            } else {
                                                RuleSetManager.cleanupBackup(backup)
                                                commitResult
                                            }
                                        } else {
                                            RuleSetManager.cleanupBackup(backup)
                                            res
                                        }
                                    }
                                },
                                onDeleteCustom = { tag ->
                                    val normalizedTag = RuleSetManager.validateTag(tag) ?: tag.trim().lowercase()
                                    val referencingRules = app.repository.getAllRules().filter { rule ->
                                        rule.ruleSets
                                            .split(',', ';', '\n', '\r')
                                            .any { it.trim().equals(normalizedTag, ignoreCase = true) }
                                    }
                                    if (referencingRules.isNotEmpty()) {
                                        val names = referencingRules.take(3).joinToString(", ") {
                                            it.name.ifBlank { "#${it.id}" }
                                        }
                                        scope.launch {
                                            snackbarHostState.showSnackbar("规则集 $normalizedTag 仍被路由规则引用：$names")
                                        }
                                    } else {
                                        val delRes = RuleSetManager.deleteLocalRuleSet(context, normalizedTag)
                                        if (delRes.isFailure) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar(
                                                    delRes.exceptionOrNull()?.message ?: "Failed to delete rule-set file",
                                                )
                                            }
                                        } else {
                                            app.repository.deleteCustomRuleSet(normalizedTag)
                                            app.coreController.reloadIfRunning(context)
                                        }
                                    }
                                },
                                onUpdateAll = {
                                    scope.launch {
                                        val loadingJob = launch { snackbarHostState.showSnackbar(strings.updatingRuleSets) }
                                        val finalRes = run {
                                            val customList = app.repository.getAllCustomRuleSets()
                                            val tags = (RuleSetManager.ALL_BUNDLED_TAGS + customList.map { it.tag }).distinct()
                                            val backups = mutableListOf<RuleSetManager.RuleSetFileBackup>()
                                            var backupFailure: Throwable? = null
                                            for (t in tags) {
                                                val bk = RuleSetManager.backupLocalFiles(context, t)
                                                if (bk.isFailure) {
                                                    backupFailure = bk.exceptionOrNull()
                                                    break
                                                }
                                                backups += bk.getOrThrow()
                                            }
                                            if (backupFailure != null) {
                                                backups.forEach { RuleSetManager.cleanupBackup(it) }
                                                Result.failure(backupFailure)
                                            } else {
                                                val failedTags = mutableListOf<String>()
                                                val res = RuleSetManager.updateAllRuleSets(
                                                    context = context,
                                                    source = settings.ruleSetSource,
                                                    customEntries = customList,
                                                    onCustomUpdated = { app.repository.saveCustomRuleSet(it) },
                                                    failedTagsOut = failedTags,
                                                )
                                                val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                                    app.coreController.coreState.value == CoreState.STARTING
                                                val check = if (res.isSuccess && isRunning) {
                                                    app.repository.validateCandidateConfig(context, settings)
                                                } else {
                                                    Result.success("")
                                                }
                                                val reloadOk = if (res.isSuccess && check.isSuccess && isRunning) {
                                                    app.coreController.reloadAndAwaitIfRunning(context)
                                                } else {
                                                    true
                                                }
                                                if (res.isFailure || check.isFailure || !reloadOk) {
                                                    val primaryErr = res.exceptionOrNull() ?: check.exceptionOrNull()
                                                        ?: IllegalStateException(app.coreController.lastError.value ?: "Updated rule-sets failed live reload")
                                                    val rbErrs = mutableListOf<String>()
                                                    backups.forEach { bk ->
                                                        RuleSetManager.restoreLocalFiles(context, bk).exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                    }
                                                    customList.forEach { prev ->
                                                        runCatching { app.repository.saveCustomRuleSet(prev) }.exceptionOrNull()?.let { rbErrs += it.message.orEmpty() }
                                                    }
                                                    if (!reloadOk) {
                                                        app.coreController.reloadIfRunning(context)
                                                    }
                                                    if (rbErrs.isNotEmpty()) {
                                                        Result.failure(IllegalStateException("${primaryErr.message} (rollback issues: ${rbErrs.joinToString("; ")})", primaryErr))
                                                    } else {
                                                        Result.failure(primaryErr)
                                                    }
                                                } else {
                                                    backups.forEach { RuleSetManager.cleanupBackup(it) }
                                                    Result.success(res.getOrThrow() to failedTags.size)
                                                }
                                            }
                                        }
                                        loadingJob.cancel()
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        val msg = finalRes.fold(
                                            onSuccess = { (count, failCount) ->
                                                if (failCount > 0) {
                                                    val suffix = if (com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language)) {
                                                        " ($failCount failed)"
                                                    } else {
                                                        "（$failCount 项失败）"
                                                    }
                                                    strings.ruleSetsUpdated(count) + suffix
                                                } else {
                                                    strings.ruleSetsUpdated(count)
                                                }
                                            },
                                            onFailure = { strings.ruleSetsUpdateFailed(it.message ?: "") },
                                        )
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                },
                                onShowMessage = { msg ->
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("rule_editor") { entry ->
                        val customRuleSets by app.repository.customRuleSetsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
                        val availableRuleSetTags = remember(customRuleSets) {
                            (RuleSetManager.ALL_BUNDLED_TAGS + customRuleSets.map { it.tag }).distinct()
                        }
                        val initialRule = editingRuleTarget
                            ?: com.hacrubin.hacbox.data.db.RoutingRuleEntity(
                                name = "",
                                outbound = "direct",
                                originGroupId = activeRuleOriginGroupId,
                                profileId = if (activeRuleOriginGroupId > 0L) {
                                    com.hacrubin.hacbox.data.db.RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
                                } else {
                                    "default"
                                },
                            )
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.RuleEditorScreen(
                                initial = initialRule,
                                settings = settings,
                                policyGroups = if (settings.policyGroupsEnabled) activeScopedPolicyGroups else emptyList(),
                                profiles = allProfiles,
                                availableRuleSetTags = availableRuleSetTags,
                                onRemoveFromPerAppBypass = { pkgs ->
                                    scope.launch {
                                        app.repository.settings.update { cur ->
                                            cur.withPerAppPackages(
                                                bypassMode = true,
                                                packages = cur.perAppBypassPackages - pkgs.toSet(),
                                            )
                                        }
                                        app.coreController.reloadIfRunning(context)
                                    }
                                },
                                onSave = { saved ->
                                    scope.launch {
                                        val candidate = saved.copy(
                                            originGroupId = initialRule.originGroupId,
                                            profileId = initialRule.profileId.ifBlank { "default" },
                                        )
                                        val isRunning = app.coreController.coreState.value == CoreState.RUNNING ||
                                            app.coreController.coreState.value == CoreState.STARTING
                                        if (isRunning) {
                                            val resolvedGrpId = selectedProfile?.groupId?.takeIf { it > 0L }
                                                ?: settings.selectedGroupId.takeIf { it > 0L }
                                                ?: groups.firstOrNull()?.id
                                                ?: 0L
                                            val activeGrp = if (resolvedGrpId > 0L) app.repository.getGroup(resolvedGrpId) else null
                                            val effectiveProfileId = activeGrp?.routingProfileId?.trim()?.takeIf { it.isNotEmpty() }
                                                ?: settings.activeRoutingProfileId.ifBlank { "default" }
                                            val isFullSubOwnedNow = settings.policyGroupsEnabled &&
                                                activeGrp?.importMode.equals("FULL_CONFIG", ignoreCase = true) == true &&
                                                app.repository.getAllRules().any { it.originGroupId == resolvedGrpId }
                                            val affectsActive = if (candidate.originGroupId > 0L) {
                                                isFullSubOwnedNow && candidate.originGroupId == resolvedGrpId
                                            } else {
                                                !isFullSubOwnedNow && candidate.profileId.ifBlank { "default" } == effectiveProfileId
                                            }
                                            if (affectsActive) {
                                                val (activeRules, defaultOut) = app.repository.effectiveRoutingForGroup(
                                                    subGroupId = resolvedGrpId,
                                                    policyMode = settings.policyGroupsEnabled,
                                                    globalProfileId = settings.activeRoutingProfileId,
                                                )
                                                val withoutPrev = if (candidate.id > 0L) activeRules.filterNot { it.id == candidate.id } else activeRules
                                                val merged = if (candidate.enabled) {
                                                    (withoutPrev + candidate).sortedWith(compareBy({ it.orderIndex }, { it.id }))
                                                } else {
                                                    withoutPrev
                                                }
                                                val check = app.repository.validateCandidateConfig(
                                                    context = context,
                                                    settings = settings,
                                                    overrideRouting = merged to defaultOut,
                                                )
                                                if (check.isFailure) {
                                                    snackbarHostState.showSnackbar(
                                                        check.exceptionOrNull()?.message ?: "Rule validation failed",
                                                    )
                                                    return@launch
                                                }
                                            }
                                        }
                                        app.repository.saveRule(candidate)
                                        app.coreController.reloadIfRunning(context)
                                        navController.popBackStack()
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("overrides") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.OverrideScreen(
                                settings = settings,
                                groups = groups,
                                policyGroups = activeScopedPolicyGroups,
                                allProfiles = allProfiles,
                                onValidateAndPreview = { candidateJson ->
                                    app.coreController.previewConfigWithOverride(context, candidateJson)
                                },
                                onCopyText = ::copyToClipboard,
                                onSave = { savedJson ->
                                    val res = app.coreController.saveOverrideAndReload(context, savedJson)
                                    if (res.isFailure) {
                                        snackbarHostState.showSnackbar(
                                            res.exceptionOrNull()?.message ?: "Override validation failed",
                                        )
                                    } else {
                                        navController.popBackStack()
                                    }
                                    res
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("policy_group_editor") { entry ->
                        val initialDto = editingPolicyGroupTarget ?: com.hacrubin.hacbox.data.model.PolicyGroupDto(
                            type = "selector",
                            sourceGroupIds = listOf(-1L),
                            includeAllNodes = true,
                        )
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.PolicyGroupEditorScreen(
                                initial = initialDto,
                                settings = settings,
                                allPolicyGroups = policyGroups,
                                subscriptionGroups = groups,
                                allProfiles = allProfiles,
                                scopedRules = if (initialDto.originGroupId == bindingOriginId) bindingRules else emptyList(),
                                onSave = { dto, boundRuleIds ->
                                    scope.launch {
                                        val check = app.coreController.validatePolicyGroupEdit(context, dto)
                                        if (check.isFailure) {
                                            snackbarHostState.showSnackbar(check.exceptionOrNull()?.message ?: "Invalid policy group")
                                            return@launch
                                        }
                                        val res = app.repository.savePolicyGroup(
                                            dto, boundRuleIds, bindingOriginId, bindingProfileId,
                                        )
                                        if (res.isSuccess) {
                                            app.coreController.reloadIfRunning(context)
                                            navController.popBackStack()
                                        } else {
                                            snackbarHostState.showSnackbar(res.exceptionOrNull()?.message ?: "Save failed")
                                        }
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("chain_editor") { entry ->
                        val target = editingProfileTarget
                        val targetGroupId = target?.first ?: activeGroupId
                        val existing = target?.second
                        val initialHops = remember(existing) {
                            existing?.let { app.repository.decodeConfig(it).chainHops } ?: emptyList()
                        }
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.ChainEditorScreen(
                                initialId = existing?.id ?: 0L,
                                initialName = existing?.name ?: "",
                                initialHops = initialHops,
                                activeSubGroupId = targetGroupId,
                                settings = settings,
                                subscriptionGroups = groups,
                                allProfiles = allProfiles,
                                policyGroups = policyGroups,
                                onValidateChain = { editId, editName, cfg ->
                                    val tempId = if (editId > 0L) editId else 999_999_999L
                                    val inputs = allProfiles.filter { it.id != editId }.map { p ->
                                        com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                                            id = p.id,
                                            groupId = p.groupId,
                                            name = p.name,
                                            protocol = p.protocol,
                                            config = app.repository.decodeConfig(p),
                                            orderIndex = p.orderIndex,
                                        )
                                    } + com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                                        id = tempId,
                                        groupId = targetGroupId,
                                        name = editName.ifBlank { "Chain" },
                                        protocol = cfg.protocol.name,
                                        config = cfg,
                                    )
                                    val fullSubIds = groups.filter { it.importMode.equals("FULL_CONFIG", ignoreCase = true) }.mapTo(HashSet()) { it.id }
                                    val allEffectivePolicyGroups = policyGroups.filter { it.originGroupId == 0L || it.originGroupId in fullSubIds }
                                    val scopedPolicyGroups = run {
                                        val owned = if (targetGroupId in fullSubIds) {
                                            policyGroups.filter { it.originGroupId == targetGroupId }
                                        } else {
                                            emptyList()
                                        }
                                        owned.ifEmpty { policyGroups.filter { it.originGroupId == 0L } }
                                    }
                                    com.hacrubin.hacbox.service.CoreBridge.compileUrlTestTopology(
                                        request = com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                                            activeProfileId = tempId,
                                            activeGroupId = targetGroupId,
                                            profiles = inputs,
                                            policyGroups = scopedPolicyGroups,
                                            allPolicyGroups = allEffectivePolicyGroups,
                                            policyGroupsEnabled = false,
                                            serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                                            defaultUrlTestUrl = settings.urlTestUrl,
                                            outboundMode = "RULE",
                                        ),
                                        profileId = tempId,
                                        targetTag = "proxy",
                                    ).map { }
                                },
                                onSave = { id, name, cfg ->
                                    scope.launch {
                                        app.repository.saveProfile(id, targetGroupId, name, cfg)
                                        if (settings.policyGroupsEnabled || (id > 0L && id == settings.selectedProfileId)) {
                                            app.coreController.reloadIfRunning(context)
                                        }
                                        navController.popBackStack()
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("editor") { entry ->
                        val target = editingProfileTarget
                        val targetGroupId = target?.first ?: activeGroupId
                        val existing = target?.second
                        val initialConfig = remember(existing, editingNewProtocol) {
                            if (existing != null) app.repository.decodeConfig(existing) else ProxyConfig(protocol = editingNewProtocol)
                        }
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            ProfileEditorScreen(
                                initialId = existing?.id ?: 0L,
                                initialName = existing?.name ?: "",
                                initialConfig = initialConfig,
                                settings = settings,
                                allProfiles = allProfiles,
                                policyGroups = policyGroups,
                                onValidateConfig = { editId, editName, cfg ->
                                    val tempId = if (editId > 0L) editId else 999_999_999L
                                    val inputs = allProfiles.filter { it.id != editId }.map { p ->
                                        com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                                            id = p.id,
                                            groupId = p.groupId,
                                            name = p.name,
                                            protocol = p.protocol,
                                            config = app.repository.decodeConfig(p),
                                            orderIndex = p.orderIndex,
                                        )
                                    } + com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                                        id = tempId,
                                        groupId = targetGroupId,
                                        name = editName.ifBlank { "Preview" },
                                        protocol = cfg.protocol.name,
                                        config = cfg,
                                    )
                                    val fullSubIds = groups.filter { it.importMode.equals("FULL_CONFIG", ignoreCase = true) }.mapTo(HashSet()) { it.id }
                                    val allEffectivePolicyGroups = policyGroups.filter { it.originGroupId == 0L || it.originGroupId in fullSubIds }
                                    val scopedPolicyGroups = run {
                                        val owned = if (targetGroupId in fullSubIds) {
                                            policyGroups.filter { it.originGroupId == targetGroupId }
                                        } else {
                                            emptyList()
                                        }
                                        owned.ifEmpty { policyGroups.filter { it.originGroupId == 0L } }
                                    }
                                    val comp = com.hacrubin.hacbox.service.CoreBridge.compileUrlTestTopology(
                                        request = com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                                            activeProfileId = tempId,
                                            activeGroupId = targetGroupId,
                                            profiles = inputs,
                                            policyGroups = scopedPolicyGroups,
                                            allPolicyGroups = allEffectivePolicyGroups,
                                            policyGroupsEnabled = false,
                                            serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                                            defaultUrlTestUrl = settings.urlTestUrl,
                                            outboundMode = "RULE",
                                        ),
                                        profileId = tempId,
                                        targetTag = "proxy",
                                    )
                                    comp.fold(
                                        onSuccess = { res ->
                                            val built = com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
                                                res,
                                                settings,
                                                emptyList(),
                                            )
                                            built to app.coreController.checkSingBoxConfig(built)
                                        },
                                        onFailure = { err ->
                                            "{}" to Result.failure(err)
                                        },
                                    )
                                },
                                onValidateJson = { app.coreController.checkSingBoxConfig(it) },
                                onSave = { id, name, cfg ->
                                    scope.launch {
                                        app.repository.saveProfile(id, targetGroupId, name, cfg)
                                        if (settings.policyGroupsEnabled || (id > 0L && id == settings.selectedProfileId)) {
                                            app.coreController.reloadIfRunning(context)
                                        }
                                        navController.popBackStack()
                                    }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("qr_scanner") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            QrScannerScreen(
                                onBack = { navController.popBackStack() },
                                onQrDecoded = { decoded ->
                                    val targetId = qrScanTargetGroupId.takeIf { it > 0L } ?: activeGroupId
                                    navController.popBackStack()
                                    importTextPayload(decoded, targetId, fromQr = true)
                                },
                            )
                        }
                    }
                }

                val currentRoute = currentNavEntry?.destination?.route.orEmpty()
                val startupRelease = updateSnapshotRoot.result?.app
                val updateDownloadPhase = updateSnapshotRoot.download.phase
                val showStartupUpdatePrompt = settingsLoaded &&
                    settings.autoCheckUpdate &&
                    !currentRoute.startsWith("updates/") &&
                    currentRoute != "qr_scanner" &&
                    updateDownloadPhase != DownloadPhase.DOWNLOADING &&
                    updateDownloadPhase != DownloadPhase.VERIFYING &&
                    startupRelease != null &&
                    isAppUpdateAvailable(
                        info = startupRelease,
                        versionName = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE,
                    ) &&
                    startupRelease.latestVersion.isNotBlank() &&
                    startupRelease.latestVersion != settings.dismissedUpdateVersion &&
                    startupRelease.latestVersion != sessionDismissedUpdateVersion

                if (showStartupUpdatePrompt) {
                    val release = startupRelease!!
                    StartupUpdatePromptDialog(
                        currentVersion = BuildConfig.VERSION_NAME,
                        latestVersion = release.latestVersion,
                        releaseNotes = release.releaseNotes,
                        isReadyToInstall = updateDownloadPhase == DownloadPhase.READY &&
                            app.updates.readyFileFor(updateSnapshotRoot.download) != null,
                        onUpdateNow = {
                            sessionDismissedUpdateVersion = release.latestVersion
                            navigateSingleTop("updates/app")
                        },
                        onLater = {
                            sessionDismissedUpdateVersion = release.latestVersion
                        },
                        onSkipVersion = {
                            sessionDismissedUpdateVersion = release.latestVersion
                            scope.launch {
                                app.settingsRepository.update {
                                    it.copy(dismissedUpdateVersion = release.latestVersion)
                                }
                            }
                        },
                    )
                }

                PrismToastHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 86.dp),
                )
            }
            }
        }
    }
}
