package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
fun ToolsScreen(
    repository: HacBoxRepository,
    activeConnectionCountFlow: StateFlow<Int>,
    logCountFlow: StateFlow<Int>,
    rulesFlow: StateFlow<List<RoutingRuleEntity>>,
    settings: AppSettings,
    coreState: CoreState = CoreState.STOPPED,
    activeControllerStatus: ActiveControllerStatus = ActiveControllerStatus(),
    tailscaleStatusFlow: StateFlow<com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot>,
    coreVersion: String,
    hasAppUpdate: Boolean = false,
    hazeState: HazeState = remember { HazeState() },
    hazeSourceKey: Any? = "tab_tools",
    isActiveTab: Boolean = true,
    onOpenTrafficStats: () -> Unit = {},
    onOpenConnections: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSingBoxDashboard: () -> Unit = {},
    onOpenRouting: () -> Unit,
    onOpenRuleSets: () -> Unit = {},
    onOpenAppProxy: () -> Unit,
    onOpenTailscale: () -> Unit = {},
    onOpenAgent: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenCloudSync: () -> Unit = {},
    onOpenAppUpdates: () -> Unit = {},
    onOpenCoreUpdates: () -> Unit = {},
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val rules by rulesFlow.collectAsStateWithLifecycle()
    val customRuleSets by repository.customRuleSetsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeProfileId = settings.activeRoutingProfileId.ifBlank { "default" }
    val enabledRuleCount = remember(rules, activeProfileId) {
        rules.count { it.originGroupId == 0L && it.profileId == activeProfileId && it.enabled }
    }
    val totalRuleSetsCount = remember(customRuleSets) {
        (RuleSetManager.ALL_BUNDLED_TAGS + customRuleSets.map { it.tag }).distinct().size
    }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val headerHazeState = hazeState
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaces.page)
                .then(
                    if (isActiveTab) {
                        Modifier.hazeSource(state = headerHazeState, key = hazeSourceKey)
                    } else {
                        Modifier
                    },
                ),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .prismVerticalOverscroll(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 6.dp,
                    bottom = navBarBottom + 104.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Group 1: Live Observation (Traffic Stats, Active Connections, Logs, optional sing-box Dashboard)
                item(key = "diagnostics") {
                    val nativePort = settings.externalController.native.port
                    val nativeLive = coreState == CoreState.RUNNING &&
                        activeControllerStatus.nativeActive &&
                        activeControllerStatus.nativeDashboardReady &&
                        activeControllerStatus.nativePort == nativePort
                    LiveDiagnosticsCard(
                        repository = repository,
                        activeConnectionCountFlow = activeConnectionCountFlow,
                        logCountFlow = logCountFlow,
                        showSingBoxDashboard = settings.externalController.native.enabled &&
                            settings.externalController.native.dashboard,
                        isCoreRunning = coreState == CoreState.RUNNING,
                        isSingBoxDashboardLive = nativeLive,
                        onOpenTrafficStats = onOpenTrafficStats,
                        onOpenConnections = onOpenConnections,
                        onOpenLogs = onOpenLogs,
                        onOpenSingBoxDashboard = onOpenSingBoxDashboard,
                    )
                }

                // Group 2: Routing & Split Tunneling (Routing Rules, Rule Sets, Per-App Proxy)
                item(key = "routing_control") {
                    val perAppValue = if (!settings.perAppEnabled) {
                        strings.perAppDisabledSub
                    } else if (settings.perAppBypassMode) {
                        strings.perAppBypassSub(settings.perAppPackages.size)
                    } else {
                        strings.perAppAllowSub(settings.perAppPackages.size)
                    }

                    Column {
                        PrismGroupLabel(strings.toolsRoutingSection)
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = strings.routingRulesTitle,
                                glyph = HacGlyph.Route,
                                valueText = strings.routingRulesSub(enabledRuleCount, ""),
                                onClick = onOpenRouting,
                            )
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = strings.toolsRuleSetsTitle,
                                glyph = HacGlyph.RuleSets,
                                valueText = strings.toolsRuleSetsCount(totalRuleSetsCount),
                                onClick = onOpenRuleSets,
                            )
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = strings.perAppProxyTitle,
                                glyph = HacGlyph.Apps,
                                valueText = perAppValue,
                                onClick = onOpenAppProxy,
                            )
                        }
                    }
                }

                // Group 3: Network & Services (Tailscale, MCP Service)
                item(key = "network_services") {
                    NetworkServicesCard(
                        settings = settings,
                        coreState = coreState,
                        tailscaleStatusFlow = tailscaleStatusFlow,
                        onOpenTailscale = onOpenTailscale,
                        onOpenAgent = onOpenAgent,
                    )
                }

                // Group 4: App & Data (Settings, Cloud Sync, App & Core Updates)
                item(key = "settings_and_updates") {
                    val syncStatus = if (settings.webdavUrl.isNotBlank()) {
                        strings.cloudSyncProviderWebDav
                    } else {
                        strings.cloudSyncProviderNone
                    }
                    val updateValue = if (hasAppUpdate) {
                        "NEW v${BuildConfig.VERSION_NAME}"
                    } else {
                        "v${BuildConfig.VERSION_NAME}"
                    }
                    Column {
                        PrismGroupLabel(strings.toolsSystemSection)
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = strings.settingsAppearanceTitle,
                                glyph = HacGlyph.Settings,
                                onClick = onOpenSettings,
                            )
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = strings.cloudSyncTitle,
                                glyph = HacGlyph.Cloud,
                                valueText = syncStatus,
                                onClick = onOpenCloudSync,
                            )
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = strings.toolsUpdatesTitle,
                                glyph = HacGlyph.Update,
                                valueText = updateValue,
                                onClick = onOpenAppUpdates,
                            )
                        }
                    }
                }
            }
        }

        PrismFloatingHeader(
            hazeState = headerHazeState,
            hazeSourceKey = hazeSourceKey,
            blurAllowed = isActiveTab && headerNeedsBlur,
            modifier = Modifier.align(Alignment.TopCenter),
            leading = {
                Text(
                    text = strings.toolsTitle,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
        )
    }
}

@Composable
private fun LiveDiagnosticsCard(
    repository: HacBoxRepository,
    activeConnectionCountFlow: StateFlow<Int>,
    logCountFlow: StateFlow<Int>,
    showSingBoxDashboard: Boolean,
    isCoreRunning: Boolean,
    isSingBoxDashboardLive: Boolean,
    onOpenTrafficStats: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSingBoxDashboard: () -> Unit,
) {
    val strings = LocalStrings.current
    val todayKey = remember { LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE) }
    val todayRows by remember(repository, todayKey) {
        repository.observeAppTrafficDailySince(todayKey)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val todayTotalBytes = remember(todayRows, todayKey) {
        todayRows
            .filter { it.dayKey == todayKey }
            .sumOf { it.proxyUp + it.proxyDown + it.directUp + it.directDown }
    }
    val activeConnectionCount by activeConnectionCountFlow.collectAsStateWithLifecycle()
    val logCount by logCountFlow.collectAsStateWithLifecycle()

    PrismGroupedCard {
        PrismSettingRow(
            title = strings.trafficStatsTitle,
            glyph = HacGlyph.BarChart,
            valueText = FormatUtils.formatBytes(todayTotalBytes),
            onClick = onOpenTrafficStats,
        )
        PrismHairlineDivider(startIndent = 52.dp)
        PrismSettingRow(
            title = strings.activeConnectionsTitle,
            glyph = HacGlyph.Connections,
            valueText = strings.activeConnectionsSub(activeConnectionCount),
            onClick = onOpenConnections,
        )
        PrismHairlineDivider(startIndent = 52.dp)
        PrismSettingRow(
            title = strings.coreLogsTitle,
            glyph = HacGlyph.Logs,
            valueText = strings.coreLogsSub(logCount),
            onClick = onOpenLogs,
        )
        if (showSingBoxDashboard) {
            PrismHairlineDivider(startIndent = 52.dp)
            PrismSettingRow(
                title = strings.singBoxDashboardTitle,
                glyph = HacGlyph.Monitor,
                valueText = when {
                    !isCoreRunning -> strings.sbDashStoppedTag
                    isSingBoxDashboardLive -> strings.sbDashRunningTag
                    else -> strings.sbDashDegradedTag
                },
                onClick = onOpenSingBoxDashboard,
            )
        }
    }
}

@Composable
private fun NetworkServicesCard(
    settings: AppSettings,
    coreState: CoreState,
    tailscaleStatusFlow: StateFlow<com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot>,
    onOpenTailscale: () -> Unit,
    onOpenAgent: () -> Unit,
) {
    val strings = LocalStrings.current
    val tailscaleStatus by tailscaleStatusFlow.collectAsStateWithLifecycle()
    val tailscaleSummary = when {
        !settings.tailscale.enabled -> strings.tailscaleOff
        coreState != CoreState.RUNNING -> strings.tailscaleIdle
        tailscaleStatus.running && !tailscaleStatus.endpointActive && tailscaleStatus.error.isBlank() -> strings.tailscaleNotLoadedInConfig
        tailscaleStatus.backendState == "Running" -> strings.tailscaleConnected
        tailscaleStatus.backendState == "NeedsLogin" -> strings.tailscaleNeedsLogin
        tailscaleStatus.backendState == "NeedsMachineAuth" -> strings.tailscaleNeedsApproval
        tailscaleStatus.error.isNotBlank() -> strings.tailscaleFailed
        else -> strings.tailscaleConnecting
    }
    val mcpSummary = when {
        !settings.remoteMcp.enabled -> strings.mcp.off
        coreState != CoreState.RUNNING -> strings.mcp.idle
        else -> strings.mcp.statusReady
    }

    Column {
        PrismGroupLabel(strings.toolsServicesSection)
        PrismGroupedCard {
            PrismSettingRow(
                title = strings.tailscaleTitle,
                glyph = HacGlyph.Tailscale,
                valueText = tailscaleSummary,
                onClick = onOpenTailscale,
            )
            PrismHairlineDivider(startIndent = 52.dp)
            PrismSettingRow(
                title = strings.mcp.title,
                glyph = HacGlyph.Mcp,
                valueText = mcpSummary,
                onClick = onOpenAgent,
            )
        }
    }
}
