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
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.ui.components.FloatingGlassNavigationDock
import com.hacrubin.hacbox.ui.components.GlassDockItem
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismHomeDepthContainer
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSecondaryPageContainer
import com.hacrubin.hacbox.ui.components.PrismToastHost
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
import com.hacrubin.hacbox.ui.screens.SingBoxDashboardScreen
import com.hacrubin.hacbox.ui.screens.ToolsScreen
import com.hacrubin.hacbox.ui.screens.UpdateScreen
import com.hacrubin.hacbox.ui.screens.UpdateTab
import com.hacrubin.hacbox.ui.theme.HacBoxTheme
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch

private enum class TopTab {
    DASHBOARD,
    PROXIES,
    PROFILES,
    TOOLS,
}

class MainActivity : ComponentActivity() {
    private var openUpdatesRequest by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestHighestRefreshRate()
        val app = application as HacBoxApp
        if (intent.getBooleanExtra("open_updates", false)) {
            openUpdatesRequest++
        }
        setContent {
            HacBoxRoot(app = app, openUpdatesRequest = openUpdatesRequest)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_updates", false)) {
            openUpdatesRequest++
        }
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
    openUpdatesRequest: Int = 0,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val navController = rememberNavController()
    LaunchedEffect(openUpdatesRequest) {
        if (openUpdatesRequest > 0) {
            navController.navigate("updates/app") {
                launchSingleTop = true
            }
        }
    }

    // Only collect slow-changing app-wide state at root; high-frequency core telemetry
    // (stats, traffic, connections, logs) is collected locally by each screen to prevent
    // full-tree NavHost recomposition during transitions.
    val settings by app.settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = AppSettings())
    val groups by app.repository.groupsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val allProfiles by app.repository.allProfilesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val policyGroupEntities by app.repository.policyGroupsFlow.collectAsStateWithLifecycle()
    val policyGroups = remember(policyGroupEntities) {
        policyGroupEntities.map(app.repository::decodePolicyGroup)
    }
    val runtimeGroups by app.coreController.runtimeGroups.collectAsStateWithLifecycle()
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
            (policyGroups.any { it.originGroupId == grp.id } || allRules.any { it.originGroupId == grp.id })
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
    val ruleCountByGroupTag: Map<String, Int> = remember(allRules, policyGroups, activeOriginGroupId) {
        val scopedRules = if (activeOriginGroupId > 0L) {
            val owned = allRules.filter { it.originGroupId == activeOriginGroupId }
            if (owned.isNotEmpty()) owned else allRules.filter { it.originGroupId == 0L }
        } else {
            allRules.filter { it.originGroupId == 0L }
        }
        val primaryTag = policyGroups
            .filter { it.originGroupId == activeOriginGroupId && !it.hidden }
            .firstOrNull()?.tag.orEmpty()
        val counts = LinkedHashMap<String, Int>()
        scopedRules.forEach { r ->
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
    val coreStateRoot by app.coreController.coreState.collectAsStateWithLifecycle()
    val activeControllerStatusRoot by app.coreController.activeControllerStatus.collectAsStateWithLifecycle()

    // Single source of truth for all top-level tabs (mirrors FlClash's currentPageLabelProvider).
    var currentTab by rememberSaveable { mutableStateOf(TopTab.DASHBOARD) }
    val refreshingGroups by app.repository.refreshingGroupIdsFlow.collectAsStateWithLifecycle()
    var editingProfileTarget by remember { mutableStateOf<Pair<Long, ProxyProfileEntity?>?>(null) }
    var editingPolicyGroupTarget by remember { mutableStateOf<com.hacrubin.hacbox.data.model.PolicyGroupDto?>(null) }
    var editingRuleTarget by remember { mutableStateOf<com.hacrubin.hacbox.data.db.RoutingRuleEntity?>(null) }
    var editingNewProtocol by remember { mutableStateOf(com.hacrubin.hacbox.data.model.ProxyProtocol.VLESS) }
    var qrScanTargetGroupId by remember { mutableLongStateOf(-1L) }
    var focusedPolicyGroupTag by remember { mutableStateOf<String?>(null) }

    val dashboardPolicyModels: List<com.hacrubin.hacbox.ui.screens.PolicyGroupDisplayModel> = remember(
        settings.policyGroupsEnabled,
        settings.stripGroupEmojis,
        settings.language,
        resolvedDashActiveGroupId,
        activeScopedPolicyGroups,
        runtimeGroups,
        allProfiles,
    ) {
        if (!settings.policyGroupsEnabled) {
            emptyList()
        } else {
            val isEn = com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language)
            com.hacrubin.hacbox.ui.screens.buildPolicyGroupDisplayModels(
                persistedGroups = activeScopedPolicyGroups,
                runtimeGroups = runtimeGroups,
                profiles = allProfiles,
                decodeConfig = app.repository::decodeConfig,
                stripEmojis = settings.stripGroupEmojis,
                isEnglish = isEn,
                activeSubGroupId = resolvedDashActiveGroupId,
            )
        }
    }

    val strings = remember(settings.language) { resolveStrings(settings.language) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            app.coreController.start(context)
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

    fun toggleCore() {
        val state = app.coreController.coreState.value
        if (state == CoreState.RUNNING || state == CoreState.STARTING) {
            app.coreController.stop(context)
            return
        }
        if (settings.serviceMode == ServiceMode.VPN) {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
                return
            }
        }
        app.coreController.start(context)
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
                                        policyModels = dashboardPolicyModels,
                                        onOpenPolicyGroup = { rawTag ->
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
                                        onOpenProxies = {
                                            viewingGroupId = activeGroupId
                                            tabTransitionSeq++
                                            currentTab = TopTab.PROXIES
                                        },
                                        onOpenConnections = { navigateSingleTop("connections") },
                                        onOpenSettings = { navigateSingleTop("settings") },
                                        onDismissError = { app.coreController.clearError() },
                                    )

                                    TopTab.PROXIES -> ProxiesScreen(
                                        groups = groups,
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
                                            val cfg = app.repository.decodeConfig(profile)
                                            val link = ShareLinkParser.exportLink(profile.name, cfg)
                                            copyToClipboard(profile.name, link)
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
                                        onClearLatencies = { gid ->
                                            scope.launch { app.repository.clearGroupLatencies(gid) }
                                        },
                                        onRemoveFailed = { gid ->
                                            scope.launch { app.repository.removeFailedInGroup(gid) }
                                        },
                                    )

                                    TopTab.PROFILES -> ProfilesScreen(
                                        groups = groups,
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
                                            app.coreController.activateGroup(context, gid) { chosen ->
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
                                        onEditGroup = { group, newName, newUrl, newUa, autoUpdate, intervalHours, importMode ->
                                            scope.launch {
                                                val modeChanged = !group.importMode.equals(importMode, ignoreCase = true)
                                                val updated = app.repository.updateGroupInfo(
                                                    groupId = group.id,
                                                    name = newName,
                                                    subscriptionUrl = newUrl,
                                                    userAgent = newUa,
                                                    autoUpdate = autoUpdate,
                                                    autoUpdateIntervalHours = intervalHours,
                                                    importMode = importMode,
                                                )
                                                if (updated != null) {
                                                    if (modeChanged && updated.importMode.equals("FULL_CONFIG", true) && updated.subscriptionUrl.isNotBlank()) {
                                                        val refRes = app.repository.refreshSubscriptionDetailed(updated)
                                                        if (refRes.getOrNull()?.activeOutboundChanged == true || updated.id == activeGroupId) {
                                                            app.coreController.reloadIfRunning(context)
                                                        }
                                                    } else if (modeChanged && updated.id == activeGroupId) {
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
                                                        if (s.groupCount > 0 || s.ruleCount > 0) {
                                                            if (com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language)) {
                                                                "${s.groupName}: ${s.nodeCount} nodes, ${s.groupCount} groups, ${s.ruleCount} rules"
                                                            } else {
                                                                "${s.groupName}：已导入 ${s.nodeCount} 节点 / ${s.groupCount} 策略组 / ${s.ruleCount} 规则"
                                                            }
                                                        } else {
                                                            strings.subscriptionAddedNamed(s.groupName, s.nodeCount)
                                                        }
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
                                        activeConnectionCountFlow = app.coreController.activeConnectionCount,
                                        logCountFlow = app.coreController.logCount,
                                        rulesFlow = app.repository.rulesFlow,
                                        settings = settings,
                                        coreState = coreStateRoot,
                                        activeControllerStatus = activeControllerStatusRoot,
                                        coreVersion = app.coreController.coreVersion,
                                        hazeState = hazeState,
                                        hazeSourceKey = tabHazeKey,
                                        isActiveTab = isSelectedTab,
                                        onOpenConnections = { navigateSingleTop("connections") },
                                        onOpenLogs = { navigateSingleTop("logs") },
                                        onOpenSingBoxDashboard = { navigateSingleTop("singbox_dashboard") },
                                        onOpenRouting = { navigateSingleTop("routing") },
                                        onOpenAppProxy = { navigateSingleTop("app_proxy") },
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

                    composable("connections") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            ConnectionsScreen(
                                connectionsFlow = app.coreController.connections,
                                onRefreshConnections = { app.coreController.refreshConnectionsNow() },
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
                                onStartCore = ::toggleCore,
                                onOpenSettings = { navigateSingleTop("settings") },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("routing") { entry ->
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            RoutingScreen(
                                rulesFlow = app.repository.rulesFlow,
                                activeOriginGroupId = activeOriginGroupId,
                                profiles = allProfiles,
                                stripGroupEmojis = settings.stripGroupEmojis,
                                policyGroupsEnabled = settings.policyGroupsEnabled,
                                isEnglish = com.hacrubin.hacbox.ui.screens.isEnglishLanguage(settings.language),
                                onToggleRule = { id, enabled ->
                                    scope.launch {
                                        app.repository.toggleRule(id, enabled)
                                        app.coreController.reloadIfRunning(context)
                                    }
                                },
                                onAddRule = {
                                    editingRuleTarget = com.hacrubin.hacbox.data.db.RoutingRuleEntity(
                                        name = "",
                                        outbound = "direct",
                                        originGroupId = activeOriginGroupId,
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
                                onOpenOverrides = { navigateSingleTop("overrides") },
                                onUpdateRuleSets = {
                                    scope.launch {
                                        val loadingJob = launch { snackbarHostState.showSnackbar(strings.updatingRuleSets) }
                                        val res = RuleSetManager.updateAllRuleSets(context, settings.ruleSetSource)
                                        loadingJob.cancel()
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        val msg = res.fold(
                                            onSuccess = { count ->
                                                app.coreController.reloadIfRunning(context)
                                                strings.ruleSetsUpdated(count)
                                            },
                                            onFailure = { strings.ruleSetsUpdateFailed(it.message ?: "") },
                                        )
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                },
                                onResetDefaultRules = {
                                    scope.launch {
                                        app.repository.resetDefaultRules()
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
                                    val res = RuleSetManager.updateAllRuleSets(context, settings.ruleSetSource)
                                    if (res.isSuccess) {
                                        app.coreController.reloadIfRunning(context)
                                    }
                                    res
                                },
                                onShowMessage = { msg ->
                                    scope.launch { snackbarHostState.showSnackbar(msg) }
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }

                    composable("rule_editor") { entry ->
                        val initialRule = editingRuleTarget
                            ?: com.hacrubin.hacbox.data.db.RoutingRuleEntity(
                                name = "",
                                outbound = "direct",
                                originGroupId = activeOriginGroupId,
                            )
                        PrismSecondaryPageContainer(isBehindChild = isBehindChild(entry)) {
                            com.hacrubin.hacbox.ui.screens.RuleEditorScreen(
                                initial = initialRule,
                                settings = settings,
                                policyGroups = if (settings.policyGroupsEnabled) activeScopedPolicyGroups else emptyList(),
                                profiles = allProfiles,
                                onSave = { saved ->
                                    scope.launch {
                                        app.repository.saveRule(saved.copy(originGroupId = initialRule.originGroupId))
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
                                allRules = allRules,
                                onSave = { dto, boundRuleIds ->
                                    scope.launch {
                                        val res = app.repository.savePolicyGroup(dto, boundRuleIds)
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
                                    val targetId = qrScanTargetGroupId
                                    navController.popBackStack()
                                    importTextPayload(decoded, targetId, fromQr = true)
                                },
                            )
                        }
                    }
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
