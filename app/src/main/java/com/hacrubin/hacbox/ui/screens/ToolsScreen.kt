package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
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

@Composable
fun ToolsScreen(
    activeConnectionCountFlow: StateFlow<Int>,
    logCountFlow: StateFlow<Int>,
    rulesFlow: StateFlow<List<RoutingRuleEntity>>,
    settings: AppSettings,
    coreState: CoreState = CoreState.STOPPED,
    activeControllerStatus: ActiveControllerStatus = ActiveControllerStatus(),
    coreVersion: String,
    hazeState: HazeState = remember { HazeState() },
    hazeSourceKey: Any? = "tab_tools",
    isActiveTab: Boolean = true,
    onOpenConnections: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSingBoxDashboard: () -> Unit = {},
    onOpenRouting: () -> Unit,
    onOpenAppProxy: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenCloudSync: () -> Unit = {},
    onOpenAppUpdates: () -> Unit = {},
    onOpenCoreUpdates: () -> Unit = {},
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val rules by rulesFlow.collectAsStateWithLifecycle()
    val enabledRuleCount = remember(rules) { rules.count { it.enabled } }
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
            item(key = "diagnostics") {
                val nativePort = settings.externalController.native.port
                val nativeLive = coreState == CoreState.RUNNING &&
                    activeControllerStatus.nativeActive &&
                    activeControllerStatus.nativeDashboardReady &&
                    activeControllerStatus.nativePort == nativePort
                LiveDiagnosticsCard(
                    activeConnectionCountFlow = activeConnectionCountFlow,
                    logCountFlow = logCountFlow,
                    showSingBoxDashboard = settings.externalController.native.enabled &&
                        settings.externalController.native.dashboard,
                    isCoreRunning = coreState == CoreState.RUNNING,
                    isSingBoxDashboardLive = nativeLive,
                    onOpenConnections = onOpenConnections,
                    onOpenLogs = onOpenLogs,
                    onOpenSingBoxDashboard = onOpenSingBoxDashboard,
                )
            }

            item(key = "routing_and_settings") {
                val perAppValue = if (!settings.perAppEnabled) {
                    strings.perAppDisabledSub
                } else if (settings.perAppBypassMode) {
                    strings.perAppBypassSub(settings.perAppPackages.size)
                } else {
                    strings.perAppAllowSub(settings.perAppPackages.size)
                }

                PrismGroupedCard {
                    PrismSettingRow(
                        title = strings.routingRulesTitle,
                        glyph = HacGlyph.Route,
                        valueText = strings.routingRulesSub(enabledRuleCount, ""),
                        onClick = onOpenRouting,
                    )
                    PrismHairlineDivider(startIndent = 52.dp)
                    PrismSettingRow(
                        title = strings.perAppProxyTitle,
                        glyph = HacGlyph.Apps,
                        valueText = perAppValue,
                        onClick = onOpenAppProxy,
                    )
                    PrismHairlineDivider(startIndent = 52.dp)
                    PrismSettingRow(
                        title = strings.settingsAppearanceTitle,
                        glyph = HacGlyph.Settings,
                        onClick = onOpenSettings,
                    )
                }
            }

            item(key = "updates_and_core") {
                val syncStatus = if (settings.webdavUrl.isNotBlank()) {
                    strings.cloudSyncProviderWebDav
                } else {
                    strings.cloudSyncProviderNone
                }
                PrismGroupedCard {
                    PrismSettingRow(
                        title = strings.cloudSyncTitle,
                        glyph = HacGlyph.Cloud,
                        valueText = syncStatus,
                        onClick = onOpenCloudSync,
                    )
                    PrismHairlineDivider(startIndent = 52.dp)
                    PrismSettingRow(
                        title = strings.appVersionTitle,
                        glyph = HacGlyph.Update,
                        valueText = "v${BuildConfig.VERSION_NAME}",
                        onClick = onOpenAppUpdates,
                    )
                    PrismHairlineDivider(startIndent = 52.dp)
                    PrismSettingRow(
                        title = strings.coreRuntimeTitle,
                        glyph = HacGlyph.Memory,
                        valueText = coreVersion.substringBefore(" ("),
                        onClick = onOpenCoreUpdates,
                    )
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
    activeConnectionCountFlow: StateFlow<Int>,
    logCountFlow: StateFlow<Int>,
    showSingBoxDashboard: Boolean,
    isCoreRunning: Boolean,
    isSingBoxDashboardLive: Boolean,
    onOpenConnections: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSingBoxDashboard: () -> Unit,
) {
    val strings = LocalStrings.current
    val activeConnectionCount by activeConnectionCountFlow.collectAsStateWithLifecycle()
    val logCount by logCountFlow.collectAsStateWithLifecycle()

    PrismGroupedCard {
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
                glyph = HacGlyph.Dashboard,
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
