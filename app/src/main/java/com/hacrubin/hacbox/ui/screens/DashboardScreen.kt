package com.hacrubin.hacbox.ui.screens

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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.HacBoxAppIcon
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.SectionHeader
import com.hacrubin.hacbox.ui.components.TrafficBeatChart
import com.hacrubin.hacbox.ui.components.prismPressable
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
    onOpenProxies: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissError: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val lastError by coreController.lastError.collectAsStateWithLifecycle()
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
                    if (isHazeActive) {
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
            // Error Banner
            if (!lastError.isNullOrBlank()) {
                item(key = "error") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFFFF3B30).copy(alpha = if (surfaces.isDark) 0.20f else 0.10f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onDismissError() },
                    ) {
                        Text(
                            text = lastError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (surfaces.isDark) Color(0xFFFF8A80) else Color(0xFFD32F2F),
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }

            // Pure Status + Live Egress IP Hero Card (seamless layout without divider)
            item(key = "hero") {
                FusedDashboardHeroSection(
                    coreController = coreController,
                    settings = settings,
                    isActiveTab = isActiveTab,
                    onToggleCore = onToggleCore,
                    onCopyIp = onCopyIp,
                )
            }

            // Traffic Beat Waveform Card (isolated collector)
            item(key = "speed") {
                NetworkSpeedCard(coreController = coreController)
            }

            // Unified Outbound Mode + Selected Outbound Node Card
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

            // 2x2 Telemetry Cards (isolated stats collector)
            item(key = "telemetry") {
                TelemetryMetricGrid(
                    coreController = coreController,
                    settings = settings,
                    onOpenConnections = onOpenConnections,
                )
            }
            }
        }

        // Unified progressive frosted-blur header (no capsule around brand title)
        PrismFloatingHeader(
            hazeState = headerHazeState,
            hazeSourceKey = hazeSourceKey,
            blurAllowed = isHazeActive && headerNeedsBlur,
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
                    glyph = HacGlyph.Settings,
                    contentDescription = strings.settingsTitle,
                    onClick = onOpenSettings,
                )
            },
        )
    }
}


@Composable
private fun NetworkSpeedCard(coreController: CoreController) {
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
            downloadColor = MaterialTheme.colorScheme.primary,
            uploadColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
    }
}


@Composable
private fun TelemetryMetricGrid(
    coreController: CoreController,
    settings: AppSettings,
    onOpenConnections: () -> Unit,
) {
    val strings = LocalStrings.current
    val stats by coreController.stats.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricTileCard(
                modifier = Modifier.weight(1f),
                glyph = HacGlyph.Traffic,
                title = strings.sessionTraffic,
                primaryValue = "↓ ${FormatUtils.formatBytes(stats.downlinkTotal)}",
                secondaryValue = "↑ ${FormatUtils.formatBytes(stats.uplinkTotal)}",
            )
            MetricTileCard(
                modifier = Modifier
                    .weight(1f)
                    .prismPressable(onClick = onOpenConnections),
                glyph = HacGlyph.Connections,
                title = strings.connections,
                primaryValue = "${stats.activeConnections}",
                secondaryValue = strings.tapToInspect,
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
                secondaryValue = "${stats.goroutines} ${strings.goroutinesSuffix}",
            )
            MetricTileCard(
                modifier = Modifier.weight(1f),
                glyph = HacGlyph.LocalProxy,
                title = strings.localProxy,
                primaryValue = ":${settings.mixedPort}",
                secondaryValue = if (settings.allowLan) strings.lanExposed else strings.localOnly,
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
    secondaryValue: String,
    modifier: Modifier = Modifier,
) {
    FlCard(
        modifier = modifier,
        cornerRadius = 24.dp,
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HacIcon(
                glyph = glyph,
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = primaryValue,
            style = MonoMetricStyle.copy(fontSize = 18.sp),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = secondaryValue,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
