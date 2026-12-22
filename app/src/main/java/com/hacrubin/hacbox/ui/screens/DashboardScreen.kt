package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.HacBoxAppIcon
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.SectionHeader
import com.hacrubin.hacbox.ui.components.TrafficBeatChart
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

@Composable
fun DashboardScreen(
    coreController: CoreController,
    settings: AppSettings,
    selectedProfile: ProxyProfileEntity?,
    policyModels: List<PolicyGroupDisplayModel> = emptyList(),
    onOpenPolicyGroup: ((String) -> Unit)? = null,
    onTestPolicyGroup: ((String) -> Unit)? = null,
    hazeState: HazeState = remember { HazeState() },
    hazeSourceKey: Any? = "tab_dashboard",
    isActiveTab: Boolean = true,
    isHazeActive: Boolean = isActiveTab,
    onToggleCore: () -> Unit,
    onSelectOutboundMode: (OutboundMode) -> Unit,
    onTestSelectedProfile: (ProxyProfileEntity) -> Unit,
    onCopyIp: (String) -> Unit = {},
    onCopyText: (String, String) -> Unit = { _, _ -> },
    onUpdateLocalProxy: (Int, Boolean, Boolean) -> Unit = { _, _, _ -> },
    onOpenProxies: () -> Unit,
    onOpenTrafficStats: () -> Unit = {},
    onOpenConnections: () -> Unit,
    onSelectDashboardStyle: (DashboardStyle) -> Unit = {},
    onDismissError: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val lastError by coreController.lastError.collectAsStateWithLifecycle()
    val classicListState = rememberLazyListState()
    val landmarkListState = rememberLazyListState()
    val focusListState = rememberLazyListState()
    val compactListState = rememberLazyListState()
    val activeListState = when (settings.dashboardStyle) {
        DashboardStyle.CLASSIC -> classicListState
        DashboardStyle.LANDMARK -> landmarkListState
        DashboardStyle.FOCUS -> focusListState
        DashboardStyle.COMPACT -> compactListState
    }
    val headerNeedsBlur by remember(activeListState) { derivedStateOf { activeListState.canScrollBackward } }
    val headerHazeState = hazeState
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val topInset = statusBarTop + PrismHeaderDefaults.ContentHeight + 6.dp
    val bottomInset = navBarBottom + 104.dp
    var localProxyDialogOpen by remember { mutableStateOf(false) }
    var stylePickerOpen by remember { mutableStateOf(false) }

    // Own dashboard visibility across all styles so egress probes & timers stay synced.
    DisposableEffect(coreController) {
        onDispose {
            coreController.setDashboardVisible(false)
        }
    }
    LaunchedEffect(isActiveTab) {
        coreController.setDashboardVisible(isActiveTab)
    }

    val pageBackdrop = when (settings.dashboardStyle) {
        DashboardStyle.FOCUS, DashboardStyle.COMPACT -> if (surfaces.isDark) surfaces.page else Color.White
        else -> surfaces.page
    }
    val headerScrimColor = when (settings.dashboardStyle) {
        DashboardStyle.FOCUS, DashboardStyle.COMPACT -> pageBackdrop
        DashboardStyle.LANDMARK -> if (surfaces.isDark) {
            surfaces.page
        } else {
            androidx.compose.ui.graphics.lerp(Color(0xFFF6F8FC), MaterialTheme.colorScheme.primary, 0.08f)
        }
        DashboardStyle.CLASSIC -> surfaces.page
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBackdrop),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(pageBackdrop)
                .then(
                    if (isHazeActive) {
                        Modifier.hazeSource(state = headerHazeState, key = hazeSourceKey)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Crossfade(
                targetState = settings.dashboardStyle,
                animationSpec = tween(220),
                label = "dashboardStyleCrossfade",
            ) { style ->
                when (style) {
                    DashboardStyle.CLASSIC -> {
                        LazyColumn(
                            state = classicListState,
                            modifier = Modifier
                                .fillMaxSize()
                                .prismVerticalOverscroll(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = topInset,
                                bottom = bottomInset,
                            ),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            if (!lastError.isNullOrBlank()) {
                                item(key = "error") {
                                    DashboardErrorBanner(error = lastError!!, onDismiss = onDismissError)
                                }
                            }

                            item(key = "hero") {
                                FusedDashboardHeroSection(
                                    coreController = coreController,
                                    settings = settings,
                                    isActiveTab = isActiveTab,
                                    onToggleCore = onToggleCore,
                                    onCopyIp = onCopyIp,
                                )
                            }

                            item(key = "speed") {
                                NetworkSpeedCard(coreController = coreController)
                            }

                            item(key = "outbound_mode") {
                                OutboundModeAndNodeCard(
                                    coreController = coreController,
                                    outboundMode = settings.outboundMode,
                                    policyGroupsEnabled = settings.policyGroupsEnabled,
                                    policyModels = policyModels,
                                    selectedProfile = selectedProfile,
                                    onOpenPolicyGroup = onOpenPolicyGroup,
                                    onTestPolicyGroup = onTestPolicyGroup,
                                    onSelectOutboundMode = onSelectOutboundMode,
                                    onOpenProxies = onOpenProxies,
                                    onTestSelectedProfile = onTestSelectedProfile,
                                )
                            }

                            item(key = "telemetry") {
                                TelemetryMetricGrid(
                                    coreController = coreController,
                                    settings = settings,
                                    onOpenTrafficStats = onOpenTrafficStats,
                                    onOpenConnections = onOpenConnections,
                                    onOpenLocalProxy = { localProxyDialogOpen = true },
                                )
                            }
                        }
                    }

                    DashboardStyle.LANDMARK -> LandmarkDashboardBody(
                        listState = landmarkListState,
                        topPadding = topInset,
                        bottomPadding = bottomInset,
                        lastError = lastError,
                        coreController = coreController,
                        settings = settings,
                        selectedProfile = selectedProfile,
                        policyModels = policyModels,
                        isActiveTab = isActiveTab,
                        onToggleCore = onToggleCore,
                        onSelectOutboundMode = onSelectOutboundMode,
                        onTestSelectedProfile = onTestSelectedProfile,
                        onOpenPolicyGroup = onOpenPolicyGroup,
                        onTestPolicyGroup = onTestPolicyGroup,
                        onCopyIp = onCopyIp,
                        onOpenProxies = onOpenProxies,
                        onOpenTrafficStats = onOpenTrafficStats,
                        onOpenConnections = onOpenConnections,
                        onOpenLocalProxy = { localProxyDialogOpen = true },
                        onDismissError = onDismissError,
                    )

                    DashboardStyle.FOCUS -> FocusDashboardBody(
                        listState = focusListState,
                        topPadding = topInset,
                        bottomPadding = bottomInset,
                        lastError = lastError,
                        coreController = coreController,
                        settings = settings,
                        selectedProfile = selectedProfile,
                        policyModels = policyModels,
                        isActiveTab = isActiveTab,
                        onToggleCore = onToggleCore,
                        onSelectOutboundMode = onSelectOutboundMode,
                        onTestSelectedProfile = onTestSelectedProfile,
                        onOpenPolicyGroup = onOpenPolicyGroup,
                        onTestPolicyGroup = onTestPolicyGroup,
                        onCopyIp = onCopyIp,
                        onOpenProxies = onOpenProxies,
                        onOpenTrafficStats = onOpenTrafficStats,
                        onOpenConnections = onOpenConnections,
                        onOpenLocalProxy = { localProxyDialogOpen = true },
                        onDismissError = onDismissError,
                    )

                    DashboardStyle.COMPACT -> CompactDashboardBody(
                        listState = compactListState,
                        topPadding = topInset,
                        bottomPadding = bottomInset,
                        lastError = lastError,
                        coreController = coreController,
                        settings = settings,
                        selectedProfile = selectedProfile,
                        policyModels = policyModels,
                        isActiveTab = isActiveTab,
                        onToggleCore = onToggleCore,
                        onSelectOutboundMode = onSelectOutboundMode,
                        onTestSelectedProfile = onTestSelectedProfile,
                        onOpenPolicyGroup = onOpenPolicyGroup,
                        onTestPolicyGroup = onTestPolicyGroup,
                        onCopyIp = onCopyIp,
                        onOpenProxies = onOpenProxies,
                        onOpenTrafficStats = onOpenTrafficStats,
                        onOpenConnections = onOpenConnections,
                        onOpenLocalProxy = { localProxyDialogOpen = true },
                        onDismissError = onDismissError,
                    )
                }
            }
        }

        // Unified progressive frosted-blur header (top-right now switches Home Style)
        PrismFloatingHeader(
            hazeState = headerHazeState,
            hazeSourceKey = hazeSourceKey,
            blurAllowed = isHazeActive && headerNeedsBlur,
            scrimColor = headerScrimColor,
            modifier = Modifier.align(Alignment.TopCenter),
            leading = {
                HacBoxAppIcon(
                    size = 28.dp,
                    cornerRadius = 9.dp,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "HacBox",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Layout,
                    contentDescription = strings.dashboardStyleTitle,
                    onClick = { stylePickerOpen = true },
                )
            },
        )
    }

    if (stylePickerOpen) {
        DashboardStylePickerSheet(
            currentStyle = settings.dashboardStyle,
            onSelect = { chosen ->
                onSelectDashboardStyle(chosen)
                stylePickerOpen = false
            },
            onDismiss = { stylePickerOpen = false },
        )
    }

    if (localProxyDialogOpen) {
        LocalProxyQuickDialog(
            settings = settings,
            onCopyText = onCopyText,
            onSave = { port, allowLan, appendHttpProxy ->
                localProxyDialogOpen = false
                onUpdateLocalProxy(port, allowLan, appendHttpProxy)
            },
            onDismiss = { localProxyDialogOpen = false },
        )
    }
}

@Composable
internal fun DashboardErrorBanner(
    error: String,
    onDismiss: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFFFF3B30).copy(alpha = if (surfaces.isDark) 0.20f else 0.10f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onDismiss() },
    ) {
        Text(
            text = error,
            style = MaterialTheme.typography.bodySmall,
            color = if (surfaces.isDark) Color(0xFFFF8A80) else Color(0xFFD32F2F),
            modifier = Modifier.padding(14.dp),
        )
    }
}

@Composable
internal fun NetworkSpeedCard(
    coreController: CoreController,
    chartHeight: Dp = 108.dp,
) {
    val strings = LocalStrings.current
    val trafficSample by coreController.trafficSample.collectAsStateWithLifecycle()
    val trafficHistory by coreController.trafficHistory.collectAsStateWithLifecycle()

    FlCard(modifier = Modifier.fillMaxWidth()) {
        SectionHeader(
            glyph = HacGlyph.Speed,
            title = strings.networkSpeed,
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SpeedPill(
                        glyph = HacGlyph.ArrowUp,
                        text = FormatUtils.formatSpeed(trafficSample.uplinkRate),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SpeedPill(
                        glyph = HacGlyph.ArrowDown,
                        text = FormatUtils.formatSpeed(trafficSample.downlinkRate),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
        )
        Spacer(Modifier.height(10.dp))
        TrafficBeatChart(
            history = trafficHistory,
            height = chartHeight,
            downloadColor = MaterialTheme.colorScheme.primary,
            uploadColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
    }
}

@Composable
internal fun TelemetryMetricGrid(
    coreController: CoreController,
    settings: AppSettings,
    onOpenTrafficStats: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenLocalProxy: () -> Unit,
) {
    val strings = LocalStrings.current
    val stats by coreController.stats.collectAsStateWithLifecycle()
    val sessionTotal = stats.downlinkTotal + stats.uplinkTotal

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricTileCard(
                modifier = Modifier
                    .weight(1f)
                    .prismPressable(onClick = onOpenTrafficStats),
                glyph = HacGlyph.Traffic,
                title = strings.sessionTraffic,
                primaryValue = FormatUtils.formatBytes(sessionTotal),
                interactive = true,
            )
            MetricTileCard(
                modifier = Modifier
                    .weight(1f)
                    .prismPressable(onClick = onOpenConnections),
                glyph = HacGlyph.Connections,
                title = strings.connections,
                primaryValue = "${stats.activeConnections}",
                interactive = true,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricTileCard(
                modifier = Modifier.weight(1f),
                glyph = HacGlyph.Memory,
                title = strings.coreMemory,
                primaryValue = FormatUtils.formatBytes(stats.memoryBytes),
            )
            MetricTileCard(
                modifier = Modifier
                    .weight(1f)
                    .prismPressable(onClick = onOpenLocalProxy),
                glyph = HacGlyph.LocalProxy,
                title = strings.localProxy,
                primaryValue = ":${settings.mixedPort}",
                inlineTag = if (settings.allowLan) "LAN" else null,
                interactive = true,
            )
        }
    }
}

@Composable
private fun SpeedPill(
    glyph: HacGlyph,
    text: String,
    color: Color,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        HacIcon(
            glyph = glyph,
            size = 13.dp,
            tint = color,
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = text,
            style = MonoMetricStyle.copy(fontSize = 12.sp),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun MetricTileCard(
    glyph: HacGlyph,
    title: String,
    primaryValue: String,
    modifier: Modifier = Modifier,
    inlineTag: String? = null,
    interactive: Boolean = false,
) {
    FlCard(
        modifier = modifier,
        cornerRadius = 22.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                HacIcon(
                    glyph = glyph,
                    size = 15.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (interactive) {
                HacIcon(
                    glyph = HacGlyph.ChevronRight,
                    size = 12.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                )
            }
        }
        Spacer(Modifier.height(11.dp))
        Row(
            modifier = Modifier.heightIn(min = 26.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = primaryValue,
                style = MonoMetricStyle.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!inlineTag.isNullOrBlank()) {
                TinyTagPill(text = inlineTag, accentTint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun LocalProxyQuickDialog(
    settings: AppSettings,
    onCopyText: (String, String) -> Unit,
    onSave: (port: Int, allowLan: Boolean, appendHttpProxy: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    var portInput by remember(settings.mixedPort) { mutableStateOf(settings.mixedPort.toString()) }
    var allowLan by remember(settings.allowLan) { mutableStateOf(settings.allowLan) }
    var appendHttpProxy by remember(settings.appendHttpProxy) { mutableStateOf(settings.appendHttpProxy) }

    val parsedPort = portInput.trim().toIntOrNull()
    val validPort = parsedPort != null && parsedPort in 1024..65535
    val hasConflict = remember(parsedPort, allowLan, settings) {
        if (!validPort) {
            false
        } else {
            val port = parsedPort!!
            settings.externalController.usesPort(port) ||
                ExternalControllerSettings.effectiveSettingsConflictError(
                    mcpPort = settings.remoteMcp.loopbackPort,
                    overrideJson = settings.overrideJson,
                    policyGroupsEnabled = settings.policyGroupsEnabled,
                    mixedPort = port,
                    allowLan = allowLan,
                    external = settings.externalController,
                ) != null
        }
    }
    val errorText = when {
        !validPort -> strings.controllerPortError
        hasConflict -> strings.controllerConflict
        else -> null
    }
    val displayPort = parsedPort?.takeIf { it in 1024..65535 } ?: settings.mixedPort

    PrismDialog(
        title = strings.localProxyDialogTitle,
        onDismiss = onDismiss,
        confirmEnabled = errorText == null,
        actionMode = PrismDialogActionMode.HEADER_CHECK,
        onConfirm = {
            if (errorText == null && parsedPort != null) {
                onSave(parsedPort, allowLan, appendHttpProxy)
            }
        },
    ) {
        PrismTextField(
            value = portInput,
            onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
            label = strings.mixedProxyPort,
            placeholder = "2080",
            mono = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )

        if (errorText != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = errorText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        Spacer(Modifier.height(12.dp))

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = surfaces.block,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                PrismSwitchRow(
                    title = strings.allowLanTitle,
                    checked = allowLan,
                    onCheckedChange = { allowLan = it },
                )
                PrismHairlineDivider()
                PrismSwitchRow(
                    title = strings.appendHttpProxyTitle,
                    checked = appendHttpProxy,
                    onCheckedChange = { appendHttpProxy = it },
                )
                PrismHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .prismRowClickable {
                            onCopyText("HTTP Proxy", "http://127.0.0.1:$displayPort")
                        }
                        .padding(horizontal = 18.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "HTTP",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "127.0.0.1:$displayPort",
                            style = MonoMetricStyle.copy(fontSize = 12.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HacIcon(
                            glyph = HacGlyph.Copy,
                            size = 14.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                }
                PrismHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .prismRowClickable {
                            onCopyText("SOCKS5 Proxy", "socks5://127.0.0.1:$displayPort")
                        }
                        .padding(horizontal = 18.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "SOCKS5",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "127.0.0.1:$displayPort",
                            style = MonoMetricStyle.copy(fontSize = 12.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HacIcon(
                            glyph = HacGlyph.Copy,
                            size = 14.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                }
            }
        }
    }
}
