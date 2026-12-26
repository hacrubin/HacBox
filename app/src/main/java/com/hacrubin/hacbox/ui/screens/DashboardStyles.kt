package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.repo.EgressIpInspector
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.CountryFlagIcon
import com.hacrubin.hacbox.ui.components.CountryLandmarkArt
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PulsingStatusDot
import com.hacrubin.hacbox.ui.components.QuietLatencyText
import com.hacrubin.hacbox.ui.components.TrafficBeatChart
import com.hacrubin.hacbox.ui.components.inferCountryCodeFromNodeName
import com.hacrubin.hacbox.ui.components.resolveLandmarkCountryCode
import com.hacrubin.hacbox.ui.components.stripMatchingLeadingTwFlag
import com.hacrubin.hacbox.ui.components.prismCombinedPressable
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import kotlinx.coroutines.delay

@Composable
internal fun rememberDashboardElapsedMs(
    coreState: CoreState,
    connectedSinceMs: Long,
    isActiveTab: Boolean,
): Long {
    val lifecycleOwner = LocalLifecycleOwner.current
    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(coreState, connectedSinceMs, isActiveTab, lifecycleOwner) {
        if (coreState == CoreState.RUNNING && connectedSinceMs > 0L && isActiveTab) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    elapsedMs = (System.currentTimeMillis() - connectedSinceMs).coerceAtLeast(0L)
                    delay(1000L)
                }
            }
        } else if (coreState == CoreState.STOPPED || connectedSinceMs <= 0L) {
            elapsedMs = 0L
        }
    }
    return elapsedMs
}

// =================================================================================================
// Style 2: LANDMARK — Full-Bleed Architectural Skyline + Single Continuous Calm Sheet (Cardless)
// =================================================================================================

@Composable
internal fun LandmarkDashboardBody(
    listState: LazyListState,
    topPadding: Dp,
    bottomPadding: Dp,
    lastError: String?,
    coreController: CoreController,
    settings: AppSettings,
    selectedProfile: ProxyProfileEntity?,
    policyModels: List<PolicyGroupDisplayModel>,
    isActiveTab: Boolean,
    onToggleCore: () -> Unit,
    onSelectOutboundMode: (OutboundMode) -> Unit,
    onTestSelectedProfile: (ProxyProfileEntity) -> Unit,
    onOpenPolicyGroup: ((String) -> Unit)?,
    onTestPolicyGroup: ((String) -> Unit)?,
    onCopyIp: (String) -> Unit,
    onOpenProxies: () -> Unit,
    onOpenTrafficStats: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenLocalProxy: () -> Unit,
    onDismissError: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val view = LocalView.current

    val coreState by coreController.coreState.collectAsStateWithLifecycle()
    val connectedSinceMs by coreController.connectedSinceMs.collectAsStateWithLifecycle()
    val egressState by coreController.egressIpState.collectAsStateWithLifecycle()
    val trafficSample by coreController.trafficSample.collectAsStateWithLifecycle()
    val trafficHistory by coreController.trafficHistory.collectAsStateWithLifecycle()
    val stats by coreController.stats.collectAsStateWithLifecycle()
    val testingProfileIds by coreController.testingProfileIds.collectAsStateWithLifecycle()
    val testingGroupTags by coreController.testingGroupTags.collectAsStateWithLifecycle()
    val egressTargetTag by coreController.egressTargetGroupTag.collectAsStateWithLifecycle()
    val lastDirectCountry by coreController.lastDirectCountryCode.collectAsStateWithLifecycle()

    var ipRevealed by rememberSaveable { mutableStateOf(false) }
    var groupMenuOpen by remember { mutableStateOf(false) }

    val elapsedMs = rememberDashboardElapsedMs(coreState, connectedSinceMs, isActiveTab)
    val isRunning = coreState == CoreState.RUNNING
    val isStopping = coreState == CoreState.STOPPING
    val isTransitioning = coreState == CoreState.STARTING || isStopping
    val visualConnected = isRunning || isStopping
    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
    val activePolicyGroup = remember(policyModels, egressTargetTag) {
        policyModels.firstOrNull { it.tag == egressTargetTag } ?: policyModels.firstOrNull()
    }

    val exitName = activePolicyGroup?.resolvedName ?: selectedProfile?.name
    val activeGroupIsDirect = settings.policyGroupsEnabled && activePolicyGroup?.isResolvedDirect == true
    val useProxyExit = visualConnected && !isDirectMode && !activeGroupIsDirect
    val resolvedCountryCode = remember(egressState.info, exitName, useProxyExit, lastDirectCountry) {
        resolveLandmarkCountryCode(
            egressInfo = egressState.info,
            exitNodeName = exitName,
            useProxyExit = useProxyExit,
            lastDirectCountryCode = lastDirectCountry,
        )
    }

    val skyTopTarget = if (surfaces.isDark) {
        lerp(surfaces.page, primary, if (visualConnected) 0.16f else 0.06f)
    } else {
        lerp(Color(0xFFF6F8FC), primary, if (visualConnected) 0.10f else 0.04f)
    }
    val skyBottomTarget = if (surfaces.isDark) {
        lerp(surfaces.page, primary, if (visualConnected) 0.07f else 0.02f)
    } else {
        lerp(Color(0xFFF8FAFE), primary, if (visualConnected) 0.04f else 0.015f)
    }
    val skyTop by animateColorAsState(
        targetValue = skyTopTarget,
        animationSpec = tween(280),
        label = "landmarkSkyTop",
    )
    val skyBottom by animateColorAsState(
        targetValue = skyBottomTarget,
        animationSpec = tween(280),
        label = "landmarkSkyBottom",
    )
    val skyBrush = remember(skyTop, skyBottom) {
        Brush.verticalGradient(colors = listOf(skyTop, skyBottom))
    }

    val headlineTitle = when {
        isDirectMode -> strings.modeDirect
        settings.policyGroupsEnabled && activePolicyGroup != null -> activePolicyGroup.displayName
        selectedProfile != null -> selectedProfile.name
        else -> statusText(coreState, strings)
    }
    val protocolShort = when {
        isDirectMode -> strings.modeDirect
        settings.policyGroupsEnabled && activePolicyGroup != null -> activePolicyGroup.resolvedProtocol
        selectedProfile?.protocolEnum == ProxyProtocol.CHAIN -> "CHAIN"
        selectedProfile != null -> selectedProfile.protocolEnum.shortTag
        else -> "--"
    }
    val activeLatency = when {
        isDirectMode -> -1
        settings.policyGroupsEnabled && activePolicyGroup != null -> activePolicyGroup.resolvedLatencyMs
        selectedProfile != null -> selectedProfile.latencyMs
        else -> -1
    }
    val isTestingLatency = when {
        settings.policyGroupsEnabled && activePolicyGroup != null -> testingGroupTags.contains(activePolicyGroup.tag)
        selectedProfile != null -> testingProfileIds.contains(selectedProfile.id)
        else -> false
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.card)
            .prismVerticalOverscroll(),
        contentPadding = PaddingValues(top = 0.dp),
    ) {
        // Full-bleed Atmospheric Sky + Seamless Panoramic Landmark overlapping the rounded sheet
        item(key = "landmark_hero_and_sheet") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(skyBrush)
                    .padding(top = topPadding),
            ) {
                if (!lastError.isNullOrBlank()) {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        DashboardErrorBanner(error = lastError, onDismiss = onDismissError)
                    }
                }

                // Airy Hero Row: Node/Region Headline + Latency on left, Pill Power Button on right
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .prismPressable(scaleDown = 0.97f) {
                                    if (settings.policyGroupsEnabled && policyModels.size > 1) {
                                        groupMenuOpen = true
                                    } else if (settings.policyGroupsEnabled && activePolicyGroup != null && onOpenPolicyGroup != null) {
                                        onOpenPolicyGroup(activePolicyGroup.tag)
                                    } else {
                                        onOpenProxies()
                                    }
                                }
                                .padding(vertical = 2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                FlagSafeText(
                                    text = headlineTitle,
                                    style = MaterialTheme.typography.headlineMedium.copy(
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = (-0.5).sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                HacIcon(
                                    glyph = HacGlyph.ChevronRight,
                                    size = 16.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                )
                            }
                            Spacer(Modifier.height(5.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PulsingStatusDot(active = false, color = statusDotColor(coreState))
                                Text(
                                    text = statusText(coreState, strings),
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (!isDirectMode && (selectedProfile != null || activePolicyGroup != null)) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .prismPressable(scaleDown = 0.90f) {
                                                HacHaptics.actionConfirm(view)
                                                if (settings.policyGroupsEnabled && activePolicyGroup != null) {
                                                    onTestPolicyGroup?.invoke(activePolicyGroup.tag)
                                                } else if (selectedProfile != null) {
                                                    onTestSelectedProfile(selectedProfile)
                                                }
                                            }
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    ) {
                                        QuietLatencyText(
                                            latencyMs = activeLatency,
                                            testing = isTestingLatency,
                                            timeoutLabel = strings.timeout,
                                            fallbackText = "--",
                                            fontSizeSp = 12f,
                                        )
                                    }
                                }
                            }
                        }

                        if (groupMenuOpen && settings.policyGroupsEnabled && policyModels.size > 1) {
                            PrismPopoverMenu(
                                expanded = true,
                                onDismissRequest = { groupMenuOpen = false },
                                actions = policyModels.map { m ->
                                    PrismMenuAction(
                                        title = m.displayName,
                                        selected = m.tag == activePolicyGroup?.tag,
                                        onClick = { coreController.setEgressTargetGroup(m.tag) },
                                    )
                                },
                            )
                        }
                    }

                    Spacer(Modifier.width(12.dp))

                    // Crisp floating pill connect/disconnect toggle
                    Surface(
                        shape = CircleShape,
                        color = if (isRunning || isTransitioning) surfaces.card else primary,
                        border = if (isRunning || isTransitioning) {
                            BorderStroke(
                                width = 0.8.dp,
                                color = if (surfaces.isDark) {
                                    Color.White.copy(alpha = 0.09f)
                                } else {
                                    primary.copy(alpha = 0.14f)
                                },
                            )
                        } else {
                            null
                        },
                        shadowElevation = if ((isRunning || isTransitioning) && !surfaces.isDark) 2.dp else 0.dp,
                        modifier = Modifier
                            .clip(CircleShape)
                            .prismPressable(scaleDown = 0.94f) {
                                HacHaptics.actionConfirm(view)
                                onToggleCore()
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            if (isTransitioning) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = primary,
                                )
                            } else {
                                HacIcon(
                                    glyph = if (isRunning) HacGlyph.Stop else HacGlyph.Play,
                                    size = 13.dp,
                                    tint = if (isRunning) primary else MaterialTheme.colorScheme.onPrimary,
                                    filled = true,
                                )
                            }
                            Text(
                                text = if (isRunning || isStopping) strings.dashboardActionDisconnect else strings.dashboardActionConnect,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (isRunning || isTransitioning) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onPrimary
                                },
                            )
                        }
                    }
                }

                // Layered Scenic Overlap: 184.dp panoramic skyline tucks 30.dp BEHIND the 28.dp rounded sheet!
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                ) {
                    CountryLandmarkArt(
                        countryCode = resolvedCountryCode,
                        resolving = egressState.loading,
                        accentColor = primary,
                        isDark = surfaces.isDark,
                        connected = visualConnected,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(184.dp)
                            .align(Alignment.TopCenter),
                    )

                    // Single Seamless Full-Width Sheet rising cleanly over the skyline base (zero gap)
                    Surface(
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                        color = surfaces.card,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 154.dp),
                    ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = bottomPadding),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        // 3-column borderless typographic telemetry header
                        val intakeLabel = if (isDirectMode) {
                            strings.modeDirect
                        } else {
                            strings.serviceModeLabel(settings.serviceMode)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            LandmarkStatColumn(
                                label = strings.dashboardDurationLabel,
                                value = if (visualConnected) FormatUtils.formatDuration(elapsedMs) else "--:--:--",
                                mono = true,
                                modifier = Modifier.weight(1.1f),
                            )
                            LandmarkStatColumn(
                                label = strings.dashboardIntakeLabel,
                                value = intakeLabel,
                                onClick = onOpenLocalProxy,
                                modifier = Modifier.weight(1.1f),
                            )
                            LandmarkStatColumn(
                                label = strings.dashboardProtocolLabel,
                                value = protocolShort,
                                mono = true,
                                modifier = Modifier.weight(0.85f),
                            )
                        }

                        PrismHairlineDivider(startIndent = 0.dp, endIndent = 0.dp)

                        // Seamless Egress IP + Expandable Org/ASN drawer
                        EgressRowSection(
                            egressState = egressState,
                            ipRevealed = ipRevealed,
                            onToggleIpMask = { ipRevealed = !ipRevealed },
                            onCopyIp = onCopyIp,
                            onRefreshIp = { coreController.refreshEgressIp(force = true) },
                        )

                        // Native Prism Segmented Control
                        PrismSegmentedControl(
                            options = OutboundMode.entries,
                            selected = settings.outboundMode,
                            labelOf = { strings.outboundModeLabel(it) },
                            onSelect = onSelectOutboundMode,
                        )

                        // Borderless Horizontal Speed + Live Sparkline
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(0.92f),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                LandmarkSpeedReadout(
                                    glyph = HacGlyph.ArrowDown,
                                    label = strings.trafficDownloadLabel,
                                    value = FormatUtils.formatSpeed(trafficSample.downlinkRate),
                                    tint = primary,
                                )
                                LandmarkSpeedReadout(
                                    glyph = HacGlyph.ArrowUp,
                                    label = strings.trafficUploadLabel,
                                    value = FormatUtils.formatSpeed(trafficSample.uplinkRate),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TrafficBeatChart(
                                history = trafficHistory,
                                height = 78.dp,
                                downloadColor = primary,
                                uploadColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                modifier = Modifier.weight(1.15f),
                            )
                        }

                        PrismHairlineDivider(startIndent = 0.dp, endIndent = 0.dp)

                        // Clean 2-item Footer Bar: Session Traffic | Active Connections
                        val totalSession = stats.downlinkTotal + stats.uplinkTotal
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LandmarkFooterLink(
                                label = strings.sessionTraffic,
                                value = FormatUtils.formatBytes(totalSession),
                                onClick = onOpenTrafficStats,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .width(0.8.dp)
                                    .height(18.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                            )
                            LandmarkFooterLink(
                                label = strings.connections,
                                value = "${stats.activeConnections}",
                                onClick = onOpenConnections,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun LandmarkStatColumn(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .prismPressable(scaleDown = 0.96f, onClick = onClick)
                } else {
                    Modifier
                },
            ),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = if (mono) {
                MonoMetricStyle.copy(fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            } else {
                MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            },
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LandmarkSpeedReadout(
    glyph: HacGlyph,
    label: String,
    value: String,
    tint: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HacIcon(glyph = glyph, size = 14.dp, tint = tint)
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MonoMetricStyle.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun LandmarkFooterLink(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .prismPressable(scaleDown = 0.96f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = value,
                style = MonoMetricStyle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HacIcon(
            glyph = HacGlyph.ChevronRight,
            size = 13.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
        )
    }
}

// =================================================================================================
// Style 3: FOCUS — Immersive Giant Prism Power Button + Elevated Lower Telemetry Deck
// =================================================================================================

@Composable
internal fun FocusDashboardBody(
    listState: LazyListState,
    topPadding: Dp,
    bottomPadding: Dp,
    lastError: String?,
    coreController: CoreController,
    settings: AppSettings,
    selectedProfile: ProxyProfileEntity?,
    policyModels: List<PolicyGroupDisplayModel>,
    isActiveTab: Boolean,
    onToggleCore: () -> Unit,
    onSelectOutboundMode: (OutboundMode) -> Unit,
    onTestSelectedProfile: (ProxyProfileEntity) -> Unit,
    onOpenPolicyGroup: ((String) -> Unit)?,
    onTestPolicyGroup: ((String) -> Unit)?,
    onCopyIp: (String) -> Unit,
    onOpenProxies: () -> Unit,
    onOpenTrafficStats: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenLocalProxy: () -> Unit,
    onDismissError: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val view = LocalView.current

    val coreState by coreController.coreState.collectAsStateWithLifecycle()
    val connectedSinceMs by coreController.connectedSinceMs.collectAsStateWithLifecycle()
    val egressState by coreController.egressIpState.collectAsStateWithLifecycle()
    val trafficSample by coreController.trafficSample.collectAsStateWithLifecycle()
    val trafficHistory by coreController.trafficHistory.collectAsStateWithLifecycle()
    val stats by coreController.stats.collectAsStateWithLifecycle()
    val testingProfileIds by coreController.testingProfileIds.collectAsStateWithLifecycle()
    val testingGroupTags by coreController.testingGroupTags.collectAsStateWithLifecycle()
    val egressTargetTag by coreController.egressTargetGroupTag.collectAsStateWithLifecycle()

    var ipRevealed by rememberSaveable { mutableStateOf(false) }
    var groupMenuOpen by remember { mutableStateOf(false) }

    val elapsedMs = rememberDashboardElapsedMs(coreState, connectedSinceMs, isActiveTab)
    val isRunning = coreState == CoreState.RUNNING
    val isTransitioning = coreState == CoreState.STARTING || coreState == CoreState.STOPPING
    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
    val activePolicyGroup = remember(policyModels, egressTargetTag) {
        policyModels.firstOrNull { it.tag == egressTargetTag } ?: policyModels.firstOrNull()
    }
    val nodeCountryCode = remember(
        egressState.info?.countryCode,
        settings.policyGroupsEnabled,
        activePolicyGroup?.resolvedName,
        selectedProfile?.name,
    ) {
        egressState.info?.countryCode?.takeIf { it.length == 2 }
            ?: inferCountryCodeFromNodeName(
                if (settings.policyGroupsEnabled && activePolicyGroup != null) {
                    activePolicyGroup.resolvedName
                } else {
                    selectedProfile?.name
                },
            )
    }

    val upperBg = if (surfaces.isDark) surfaces.page else Color.White
    val lowerDeckBg = if (surfaces.isDark) surfaces.card else Color(0xFFF1F3F8)

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(lowerDeckBg)
            .prismVerticalOverscroll(),
        contentPadding = PaddingValues(top = 0.dp),
    ) {
        // Upper Airy Hero Centerpiece (continuous upper surface extending under translucent header)
        item(key = "focus_hero") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(upperBg)
                    .padding(top = topPadding)
                    .padding(horizontal = 22.dp)
                    .padding(top = 8.dp, bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!lastError.isNullOrBlank()) {
                    Box(modifier = Modifier.padding(bottom = 10.dp)) {
                        DashboardErrorBanner(error = lastError, onDismiss = onDismissError)
                    }
                }
                Text(
                    text = statusText(coreState, strings),
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontSize = 23.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.2).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (isRunning) FormatUtils.formatDuration(elapsedMs) else "00:00:00",
                    style = MonoMetricStyle.copy(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.8).sp,
                    ),
                    color = if (isRunning) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                    },
                )

                Spacer(Modifier.height(14.dp))

                FocusPrismPowerHeroButton(
                    isRunning = isRunning,
                    isTransitioning = isTransitioning,
                    onClick = {
                        HacHaptics.actionConfirm(view)
                        onToggleCore()
                    },
                )

                Spacer(Modifier.height(10.dp))

                Text(
                    text = if (isRunning) strings.tapToDisconnect else strings.tapToConnect,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                )

                Spacer(Modifier.height(22.dp))

                val modeLabel = if (isDirectMode) {
                    strings.outboundModeLabel(settings.outboundMode)
                } else {
                    strings.serviceModeLabel(settings.serviceMode)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .prismPressable(scaleDown = 0.96f, onClick = onOpenLocalProxy)
                            .padding(horizontal = 4.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = ":${settings.mixedPort}",
                            style = MonoMetricStyle.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val info = egressState.info
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .prismCombinedPressable(
                                    enabled = info != null || egressState.error != null,
                                    scaleDown = 0.96f,
                                    onLongClick = { info?.ip?.let(onCopyIp) },
                                    onClick = {
                                        if (info != null) ipRevealed = !ipRevealed
                                        else coreController.refreshEgressIp(force = true)
                                    },
                                )
                                .padding(horizontal = 4.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = when {
                                    info != null -> if (ipRevealed) info.ip else EgressIpInspector.maskIp(info.ip)
                                    egressState.loading -> strings.egressDetecting
                                    else -> "--"
                                },
                                style = MonoMetricStyle.copy(
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IpRefreshMiniButton(
                            loading = egressState.loading,
                            onClick = { coreController.refreshEgressIp(force = true) },
                        )
                    }
                }
            }
        }

        // Lower Elevated Rounded Telemetry Sheet
        item(key = "focus_deck") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(upperBg),
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
                    color = lowerDeckBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = bottomPadding),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    AnimatedVisibility(
                        visible = !isDirectMode,
                        enter = PrismMotion.expandEnter,
                        exit = PrismMotion.shrinkExit,
                    ) {
                        val pillCardColor = if (surfaces.isDark) surfaces.block else Color.White
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = pillCardColor,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (settings.policyGroupsEnabled && activePolicyGroup != null) {
                                val isTesting = testingGroupTags.contains(activePolicyGroup.tag)
                                val canSwitch = policyModels.size > 1
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Box(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .prismPressable(scaleDown = 0.98f) {
                                                    if (canSwitch) groupMenuOpen = true
                                                    else onOpenPolicyGroup?.invoke(activePolicyGroup.tag) ?: onOpenProxies()
                                                },
                                        ) {
                                            CountryFlagIcon(
                                                countryCode = nodeCountryCode,
                                                width = 28.dp,
                                                height = 19.dp,
                                                cornerRadius = 4.dp,
                                            )
                                            FlagSafeText(
                                                text = stripMatchingLeadingTwFlag(activePolicyGroup.displayName, nodeCountryCode),
                                                style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.5.sp),
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            FlagSafeText(
                                                text = stripMatchingLeadingTwFlag(activePolicyGroup.resolvedName, nodeCountryCode),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (groupMenuOpen && canSwitch) {
                                            PrismPopoverMenu(
                                                expanded = true,
                                                onDismissRequest = { groupMenuOpen = false },
                                                actions = policyModels.map { m ->
                                                    PrismMenuAction(
                                                        title = m.displayName,
                                                        selected = m.tag == activePolicyGroup.tag,
                                                        onClick = { coreController.setEgressTargetGroup(m.tag) },
                                                    )
                                                },
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .prismPressable(scaleDown = 0.90f) {
                                                    HacHaptics.actionConfirm(view)
                                                    onTestPolicyGroup?.invoke(activePolicyGroup.tag)
                                                }
                                                .padding(horizontal = 4.dp, vertical = 3.dp),
                                        ) {
                                            QuietLatencyText(
                                                latencyMs = activePolicyGroup.resolvedLatencyMs,
                                                testing = isTesting,
                                                timeoutLabel = strings.timeout,
                                                fallbackText = "--",
                                                fontSizeSp = 12.5f,
                                            )
                                        }
                                        HacIcon(
                                            glyph = HacGlyph.ChevronRight,
                                            size = 14.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                        )
                                    }
                                }
                            } else {
                                val isTesting = selectedProfile != null && testingProfileIds.contains(selectedProfile.id)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .prismPressable(scaleDown = 0.985f, onClick = onOpenProxies)
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        CountryFlagIcon(
                                            countryCode = nodeCountryCode,
                                            width = 28.dp,
                                            height = 19.dp,
                                            cornerRadius = 4.dp,
                                        )
                                        FlagSafeText(
                                            text = stripMatchingLeadingTwFlag(
                                                selectedProfile?.name ?: strings.noNodeSelectedHint,
                                                nodeCountryCode,
                                            ),
                                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.5.sp),
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (selectedProfile != null) {
                                            val protoTag = if (selectedProfile.protocolEnum == ProxyProtocol.CHAIN) {
                                                "CHAIN"
                                            } else {
                                                selectedProfile.protocolEnum.shortTag
                                            }
                                            Text(
                                                text = protoTag,
                                                style = MonoMetricStyle.copy(
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (selectedProfile != null) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .prismPressable(scaleDown = 0.90f) {
                                                        HacHaptics.actionConfirm(view)
                                                        onTestSelectedProfile(selectedProfile)
                                                    }
                                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                                            ) {
                                                QuietLatencyText(
                                                    latencyMs = selectedProfile.latencyMs,
                                                    testing = isTesting,
                                                    timeoutLabel = strings.timeout,
                                                    fallbackText = "--",
                                                    fontSizeSp = 12.5f,
                                                )
                                            }
                                        }
                                        HacIcon(
                                            glyph = HacGlyph.ChevronRight,
                                            size = 14.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    PrismSegmentedControl(
                        options = OutboundMode.entries,
                        selected = settings.outboundMode,
                        labelOf = { strings.outboundModeLabel(it) },
                        onSelect = onSelectOutboundMode,
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FocusSpeedMetric(
                            glyph = HacGlyph.ArrowDown,
                            speedText = FormatUtils.formatSpeed(trafficSample.downlinkRate),
                            iconTint = primary,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(24.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                        )
                        FocusSpeedMetric(
                            glyph = HacGlyph.ArrowUp,
                            speedText = FormatUtils.formatSpeed(trafficSample.uplinkRate),
                            iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    TrafficBeatChart(
                        history = trafficHistory,
                        height = 84.dp,
                        downloadColor = primary,
                        uploadColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f),
                    )

                    PrismHairlineDivider(startIndent = 0.dp, endIndent = 0.dp)

                    val totalSessionBytes = stats.downlinkTotal + stats.uplinkTotal
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LandmarkFooterLink(
                            label = strings.sessionTraffic,
                            value = FormatUtils.formatBytes(totalSessionBytes),
                            onClick = onOpenTrafficStats,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .width(0.8.dp)
                                .height(18.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                        )
                        LandmarkFooterLink(
                            label = strings.connections,
                            value = "${stats.activeConnections}",
                            onClick = onOpenConnections,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun FocusPrismPowerHeroButton(
    isRunning: Boolean,
    isTransitioning: Boolean,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val isDark = surfaces.isDark

    val backBase by animateColorAsState(
        targetValue = if (isRunning || isTransitioning) {
            primary
        } else {
            if (isDark) Color(0xFF3A3A3E) else Color(0xFFBAC3D2)
        },
        animationSpec = tween(320),
        label = "focusPowerBack",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (isRunning) (if (isDark) 0.34f else 0.24f) else 0.05f,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "focusPowerGlow",
    )

    val cubeTop = lerp(backBase, Color.White, if (isDark) 0.22f else 0.30f)
    val cubeBottom = lerp(backBase, Color.Black, if (isDark) 0.20f else 0.16f)
    val glassFill = if (isDark) {
        lerp(surfaces.card, Color.White, 0.24f).copy(alpha = 0.78f)
    } else {
        Color.White.copy(alpha = 0.84f)
    }
    val glassRim = if (isDark) {
        Color.White.copy(alpha = 0.40f)
    } else {
        Color.White.copy(alpha = 0.96f)
    }
    val glyphTint = if (isRunning || isTransitioning) primary else MaterialTheme.colorScheme.onSurfaceVariant

    Box(
        modifier = Modifier
            .size(164.dp)
            .prismPressable(scaleDown = 0.93f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val u = minOf(w, h) / 164f

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = glowAlpha), Color.Transparent),
                    center = Offset(w * 0.50f, h * 0.50f),
                    radius = w * 0.50f,
                ),
                radius = w * 0.50f,
                center = Offset(w * 0.50f, h * 0.50f),
            )

            val backSize = 86f * u
            val backLeft = 56f * u
            val backTop = 24f * u
            drawRoundRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.0f to cubeTop,
                        0.55f to backBase,
                        1.0f to cubeBottom,
                    ),
                    start = Offset(backLeft, backTop),
                    end = Offset(backLeft + backSize, backTop + backSize),
                ),
                topLeft = Offset(backLeft, backTop),
                size = Size(backSize, backSize),
                cornerRadius = CornerRadius(24f * u, 24f * u),
            )

            val frontSize = 82f * u
            val frontLeft = 28f * u
            val frontTop = 50f * u
            drawRoundRect(
                color = (if (isRunning) primary else Color.Black).copy(alpha = if (isDark) 0.28f else 0.12f),
                topLeft = Offset(frontLeft, frontTop + 5f * u),
                size = Size(frontSize, frontSize),
                cornerRadius = CornerRadius(23f * u, 23f * u),
            )

            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        glassFill,
                        lerp(glassFill, if (isRunning) primary else Color.White, if (isDark) 0.14f else 0.10f),
                    ),
                    start = Offset(frontLeft, frontTop),
                    end = Offset(frontLeft + frontSize, frontTop + frontSize),
                ),
                topLeft = Offset(frontLeft, frontTop),
                size = Size(frontSize, frontSize),
                cornerRadius = CornerRadius(23f * u, 23f * u),
            )

            drawRoundRect(
                color = glassRim,
                topLeft = Offset(frontLeft + 1f * u, frontTop + 1f * u),
                size = Size(frontSize - 2f * u, frontSize - 2f * u),
                cornerRadius = CornerRadius(22f * u, 22f * u),
                style = Stroke(width = 1.8f * u),
            )
        }

        Box(
            modifier = Modifier
                .offset(x = (-13).dp, y = 9.dp)
                .size(44.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isTransitioning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.4.dp,
                    color = primary,
                )
            } else {
                HacIcon(
                    glyph = if (isRunning) HacGlyph.Stop else HacGlyph.Play,
                    size = 24.dp,
                    tint = glyphTint,
                    filled = true,
                    animatePop = true,
                )
            }
        }
    }
}

@Composable
private fun FocusSpeedMetric(
    glyph: HacGlyph,
    speedText: String,
    iconTint: Color,
    modifier: Modifier = Modifier,
) {
    val parts = remember(speedText) {
        val idx = speedText.indexOf(' ')
        if (idx > 0) speedText.substring(0, idx) to speedText.substring(idx + 1)
        else speedText to ""
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        HacIcon(glyph = glyph, size = 16.dp, tint = iconTint)
        Spacer(Modifier.width(6.dp))
        Text(
            text = parts.first,
            style = MonoMetricStyle.copy(fontSize = 21.sp, fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        if (parts.second.isNotEmpty()) {
            Spacer(Modifier.width(4.dp))
            Text(
                text = parts.second,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

// =================================================================================================
// Style 4: COMPACT (Minimal List) — Pure Cardless Swiss Typography & Full-Bleed Wave Instrument
// =================================================================================================

@Composable
internal fun CompactDashboardBody(
    listState: LazyListState,
    topPadding: Dp,
    bottomPadding: Dp,
    lastError: String?,
    coreController: CoreController,
    settings: AppSettings,
    selectedProfile: ProxyProfileEntity?,
    policyModels: List<PolicyGroupDisplayModel>,
    isActiveTab: Boolean,
    onToggleCore: () -> Unit,
    onSelectOutboundMode: (OutboundMode) -> Unit,
    onTestSelectedProfile: (ProxyProfileEntity) -> Unit,
    onOpenPolicyGroup: ((String) -> Unit)?,
    onTestPolicyGroup: ((String) -> Unit)?,
    onCopyIp: (String) -> Unit,
    onOpenProxies: () -> Unit,
    onOpenTrafficStats: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenLocalProxy: () -> Unit,
    onDismissError: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val view = LocalView.current

    val coreState by coreController.coreState.collectAsStateWithLifecycle()
    val connectedSinceMs by coreController.connectedSinceMs.collectAsStateWithLifecycle()
    val egressState by coreController.egressIpState.collectAsStateWithLifecycle()
    val trafficSample by coreController.trafficSample.collectAsStateWithLifecycle()
    val trafficHistory by coreController.trafficHistory.collectAsStateWithLifecycle()
    val stats by coreController.stats.collectAsStateWithLifecycle()
    val testingProfileIds by coreController.testingProfileIds.collectAsStateWithLifecycle()
    val testingGroupTags by coreController.testingGroupTags.collectAsStateWithLifecycle()
    val egressTargetTag by coreController.egressTargetGroupTag.collectAsStateWithLifecycle()

    var ipRevealed by rememberSaveable { mutableStateOf(false) }
    val elapsedMs = rememberDashboardElapsedMs(coreState, connectedSinceMs, isActiveTab)
    val isRunning = coreState == CoreState.RUNNING
    val isTransitioning = coreState == CoreState.STARTING || coreState == CoreState.STOPPING
    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
    val activePolicyGroup = remember(policyModels, egressTargetTag) {
        policyModels.firstOrNull { it.tag == egressTargetTag } ?: policyModels.firstOrNull()
    }
    val canvasBg = if (surfaces.isDark) surfaces.page else Color.White

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .prismVerticalOverscroll(),
        contentPadding = PaddingValues(top = topPadding, bottom = bottomPadding),
    ) {
        if (!lastError.isNullOrBlank()) {
            item(key = "error") {
                Box(modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                    DashboardErrorBanner(error = lastError, onDismiss = onDismissError)
                }
            }
        }

        // Bold Swiss Typographic Header + Live Throughput + Circular Power Action
        item(key = "minimal_hero") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp)
                    .padding(top = 12.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PulsingStatusDot(active = false, color = statusDotColor(coreState))
                        Text(
                            text = statusText(coreState, strings),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (isRunning) {
                            Text(
                                text = FormatUtils.formatDuration(elapsedMs),
                                style = MonoMetricStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        HacIcon(
                            glyph = HacGlyph.ArrowDown,
                            size = 17.dp,
                            tint = primary,
                        )
                        Text(
                            text = FormatUtils.formatSpeed(trafficSample.downlinkRate),
                            style = MonoMetricStyle.copy(
                                fontSize = 31.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.8).sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.padding(start = 2.dp),
                    ) {
                        HacIcon(
                            glyph = HacGlyph.ArrowUp,
                            size = 12.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = FormatUtils.formatSpeed(trafficSample.uplinkRate),
                            style = MonoMetricStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(
                            if (isRunning || isTransitioning) {
                                primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.11f)
                            } else {
                                primary
                            },
                        )
                        .then(
                            if (isRunning || isTransitioning) {
                                Modifier.border(
                                    width = 1.dp,
                                    color = primary.copy(alpha = if (surfaces.isDark) 0.32f else 0.22f),
                                    shape = CircleShape,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .prismPressable(scaleDown = 0.90f) {
                            HacHaptics.actionConfirm(view)
                            onToggleCore()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isTransitioning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = primary,
                        )
                    } else {
                        HacIcon(
                            glyph = if (isRunning) HacGlyph.Stop else HacGlyph.Play,
                            size = 20.dp,
                            tint = if (isRunning) primary else MaterialTheme.colorScheme.onPrimary,
                            filled = true,
                        )
                    }
                }
            }
        }

        // Full-bleed edge-to-edge wave (zero bounding box)
        item(key = "minimal_wave") {
            TrafficBeatChart(
                history = trafficHistory,
                height = 84.dp,
                downloadColor = primary,
                uploadColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
            )
        }

        // Inline Outbound Mode Segmented Control
        item(key = "minimal_mode") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 12.dp),
            ) {
                PrismSegmentedControl(
                    options = OutboundMode.entries,
                    selected = settings.outboundMode,
                    labelOf = { strings.outboundModeLabel(it) },
                    onSelect = onSelectOutboundMode,
                )
            }
        }

        // Hairline Instrument Rows (Zero Cards)
        item(key = "minimal_rows") {
            val info = egressState.info
            val totalSession = stats.downlinkTotal + stats.uplinkTotal
            Column(modifier = Modifier.fillMaxWidth()) {
                PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)

                // Node / Policy Group Row
                if (!isDirectMode) {
                    val nodeTitle = when {
                        settings.policyGroupsEnabled && activePolicyGroup != null -> activePolicyGroup.displayName
                        selectedProfile != null -> selectedProfile.name
                        else -> strings.noNodeSelectedHint
                    }
                    val nodeLatency = when {
                        settings.policyGroupsEnabled && activePolicyGroup != null -> activePolicyGroup.resolvedLatencyMs
                        selectedProfile != null -> selectedProfile.latencyMs
                        else -> -1
                    }
                    val nodeTesting = when {
                        settings.policyGroupsEnabled && activePolicyGroup != null -> testingGroupTags.contains(activePolicyGroup.tag)
                        selectedProfile != null -> testingProfileIds.contains(selectedProfile.id)
                        else -> false
                    }
                    val nodeCountry = info?.countryCode?.takeIf { it.length == 2 }
                        ?: inferCountryCodeFromNodeName(
                            if (settings.policyGroupsEnabled && activePolicyGroup != null) {
                                activePolicyGroup.resolvedName
                            } else {
                                selectedProfile?.name
                            },
                        )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .prismRowClickable {
                                if (settings.policyGroupsEnabled && activePolicyGroup != null && onOpenPolicyGroup != null) {
                                    onOpenPolicyGroup(activePolicyGroup.tag)
                                } else {
                                    onOpenProxies()
                                }
                            }
                            .padding(horizontal = 22.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.dashboardNodeRowLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(start = 16.dp),
                        ) {
                            if (nodeCountry.length == 2) {
                                CountryFlagIcon(
                                    countryCode = nodeCountry,
                                    width = 22.dp,
                                    height = 15.dp,
                                    cornerRadius = 3.dp,
                                )
                            }
                            FlagSafeText(
                                text = stripMatchingLeadingTwFlag(nodeTitle, nodeCountry),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (selectedProfile != null || activePolicyGroup != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .prismPressable(scaleDown = 0.90f) {
                                            HacHaptics.actionConfirm(view)
                                            if (settings.policyGroupsEnabled && activePolicyGroup != null) {
                                                onTestPolicyGroup?.invoke(activePolicyGroup.tag)
                                            } else if (selectedProfile != null) {
                                                onTestSelectedProfile(selectedProfile)
                                            }
                                        },
                                ) {
                                    QuietLatencyText(
                                        latencyMs = nodeLatency,
                                        testing = nodeTesting,
                                        timeoutLabel = strings.timeout,
                                        fallbackText = "--",
                                        fontSizeSp = 12f,
                                    )
                                }
                            }
                            HacIcon(
                                glyph = HacGlyph.ChevronRight,
                                size = 14.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            )
                        }
                    }
                    PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)
                }

                // Egress IP Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .prismCombinedPressable(
                            enabled = info != null || egressState.error != null,
                            scaleDown = 0.99f,
                            onLongClick = { info?.ip?.let(onCopyIp) },
                            onClick = {
                                if (info != null) ipRevealed = !ipRevealed
                                else coreController.refreshEgressIp(force = true)
                            },
                        )
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = strings.dashboardEgressRowLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val ipCountry = info?.countryCode.orEmpty().trim().uppercase()
                        if (ipCountry.length == 2) {
                            CountryFlagIcon(
                                countryCode = ipCountry,
                                width = 20.dp,
                                height = 14.dp,
                                cornerRadius = 3.dp,
                            )
                        }
                        Text(
                            text = when {
                                info != null -> if (ipRevealed) info.ip else EgressIpInspector.maskIp(info.ip)
                                egressState.loading -> strings.egressDetecting
                                else -> "--"
                            },
                            style = MonoMetricStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        IpRefreshMiniButton(
                            loading = egressState.loading,
                            onClick = { coreController.refreshEgressIp(force = true) },
                        )
                    }
                }

                PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)
                MinimalInstrumentRow(
                    label = strings.sessionTraffic,
                    value = FormatUtils.formatBytes(totalSession),
                    onClick = onOpenTrafficStats,
                )
                PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)
                MinimalInstrumentRow(
                    label = strings.connections,
                    value = "${stats.activeConnections}",
                    onClick = onOpenConnections,
                )
                PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)
                MinimalInstrumentRow(
                    label = strings.coreMemory,
                    value = FormatUtils.formatBytes(stats.memoryBytes),
                    onClick = null,
                )
                PrismHairlineDivider(startIndent = 22.dp, endIndent = 22.dp)
                MinimalInstrumentRow(
                    label = strings.localProxy,
                    value = ":${settings.mixedPort}",
                    onClick = onOpenLocalProxy,
                )
            }
        }
    }
}

@Composable
private fun MinimalInstrumentRow(
    label: String,
    value: String,
    onClick: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.prismRowClickable(onClick = onClick) else Modifier,
            )
            .padding(horizontal = 22.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = value,
                style = MonoMetricStyle.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (onClick != null) {
                HacIcon(
                    glyph = HacGlyph.ChevronRight,
                    size = 14.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                )
            }
        }
    }
}

// =================================================================================================
// Home Style Picker Bottom Sheet (2x2 Live Miniature Vector Layout Previews)
// =================================================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DashboardStylePickerSheet(
    currentStyle: DashboardStyle,
    onSelect: (DashboardStyle) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val view = LocalView.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = surfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
        contentWindowInsets = { WindowInsets(0) },
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = strings.dashboardStyleTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            val rows = listOf(
                listOf(DashboardStyle.LANDMARK, DashboardStyle.CLASSIC),
                listOf(DashboardStyle.FOCUS, DashboardStyle.COMPACT),
            )
            rows.forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    pair.forEach { style ->
                        DashboardStylePreviewTile(
                            style = style,
                            label = strings.dashboardStyleLabel(style),
                            selected = style == currentStyle,
                            accentColor = primary,
                            isDark = surfaces.isDark,
                            onClick = {
                                HacHaptics.selectTick(view)
                                onSelect(style)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardStylePreviewTile(
    style: DashboardStyle,
    label: String,
    selected: Boolean,
    accentColor: Color,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unselectedBorder = if (isDark) {
        Color.White.copy(alpha = 0.14f)
    } else {
        Color(0xFFD5DCE8)
    }
    val borderColorState = animateColorAsState(
        targetValue = if (selected) accentColor else unselectedBorder,
        animationSpec = tween(200),
        label = "styleTileBorder",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(200),
        label = "styleTileLabel",
    )
    val bg = if (isDark) Color(0xFF141416) else Color(0xFFEEF1F7)
    val softLightCanvas = if (isDark) Color(0xFF121214) else Color(0xFFF9FAFD)
    val card = if (isDark) Color(0xFF232326) else Color.White
    val lineSoft = if (isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.085f)
    val accentSoft = accentColor.copy(alpha = if (isDark) 0.24f else 0.15f)

    Column(
        modifier = modifier.prismPressable(scaleDown = 0.96f, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(106.dp)
                .clip(RoundedCornerShape(18.dp))
                .drawWithContent {
                    drawContent()
                    val strokeColor = borderColorState.value
                    val sw = if (selected) 2.dp.toPx() else 1.dp.toPx()
                    val half = sw / 2f
                    val r = (18.dp.toPx() - half).coerceAtLeast(0f)
                    drawRoundRect(
                        color = strokeColor,
                        topLeft = Offset(half, half),
                        size = Size(size.width - sw, size.height - sw),
                        cornerRadius = CornerRadius(r, r),
                        style = Stroke(width = sw),
                    )
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val p = 9.dp.toPx()
                val gap = 5.dp.toPx()
                drawRect(bg)

                when (style) {
                    DashboardStyle.CLASSIC -> {
                        val r = CornerRadius(7.dp.toPx(), 7.dp.toPx())
                        val innerW = w - p * 2
                        drawRoundRect(card, Offset(p, p), Size(innerW, h * 0.27f), r)
                        drawRoundRect(accentColor, Offset(w - p - 24.dp.toPx(), p + 6.dp.toPx()), Size(18.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx(), 5.dp.toPx()))
                        drawRoundRect(lineSoft, Offset(p + 7.dp.toPx(), p + 7.dp.toPx()), Size(innerW * 0.34f, 4.dp.toPx()), CornerRadius(2f, 2f))

                        val y2 = p + h * 0.27f + gap
                        drawRoundRect(card, Offset(p, y2), Size(innerW, h * 0.22f), r)
                        val wave = Path().apply {
                            moveTo(p + 8.dp.toPx(), y2 + h * 0.16f)
                            cubicTo(p + innerW * 0.3f, y2 + h * 0.04f, p + innerW * 0.6f, y2 + h * 0.18f, w - p - 8.dp.toPx(), y2 + h * 0.08f)
                        }
                        drawPath(wave, accentColor, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round))

                        val y3 = y2 + h * 0.22f + gap
                        val tileW = (innerW - gap) / 2f
                        val tileH = (h - y3 - p).coerceAtLeast(10f)
                        drawRoundRect(card, Offset(p, y3), Size(tileW, tileH), r)
                        drawRoundRect(card, Offset(p + tileW + gap, y3), Size(tileW, tileH), r)
                    }

                    DashboardStyle.LANDMARK -> {
                        // Full-bleed panoramic sky + rich layered mountain/skyline overlapping the sheet below
                        drawRect(brush = Brush.verticalGradient(listOf(accentSoft, bg)))
                        val sheetY = h * 0.50f
                        // Distant mountain ridge extending down behind the rounded sheet corners
                        val mountain = Path().apply {
                            moveTo(0f, sheetY + 12.dp.toPx())
                            lineTo(0f, sheetY - 4.dp.toPx())
                            lineTo(w * 0.28f, sheetY - 9.dp.toPx())
                            lineTo(w * 0.62f, sheetY - 24.dp.toPx())
                            lineTo(w * 0.88f, sheetY - 7.dp.toPx())
                            lineTo(w, sheetY - 10.dp.toPx())
                            lineTo(w, sheetY + 12.dp.toPx())
                            close()
                        }
                        drawPath(mountain, accentColor.copy(alpha = 0.22f))
                        // Foreground skyline towers + spire overlapping sheet edge
                        val tower = Path().apply {
                            moveTo(w * 0.16f, sheetY + 8.dp.toPx())
                            lineTo(w * 0.22f, sheetY - 23.dp.toPx())
                            lineTo(w * 0.28f, sheetY + 8.dp.toPx())
                            close()
                        }
                        drawPath(tower, accentColor.copy(alpha = 0.56f))
                        drawRect(accentColor.copy(alpha = 0.42f), Offset(w * 0.36f, sheetY - 11.dp.toPx()), Size(10.dp.toPx(), 18.dp.toPx()))
                        drawRect(accentColor.copy(alpha = 0.36f), Offset(w * 0.72f, sheetY - 13.dp.toPx()), Size(11.dp.toPx(), 20.dp.toPx()))
                        drawCircle(
                            Color.White.copy(alpha = if (isDark) 0.22f else 0.78f),
                            radius = 5.dp.toPx(),
                            center = Offset(w * 0.76f, sheetY - 23.dp.toPx()),
                        )
                        drawRoundRect(lineSoft, Offset(p, p + 2.dp.toPx()), Size(w * 0.32f, 5.dp.toPx()), CornerRadius(2.5f, 2.5f))
                        drawRoundRect(card, Offset(w - p - 24.dp.toPx(), p), Size(24.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx(), 5.dp.toPx()))

                        drawRoundRect(card, Offset(0f, sheetY), Size(w, h - sheetY + 8.dp.toPx()), CornerRadius(12.dp.toPx(), 12.dp.toPx()))
                        drawRoundRect(lineSoft, Offset(p, sheetY + 9.dp.toPx()), Size(w - p * 2, 3.dp.toPx()), CornerRadius(2f, 2f))
                        drawRoundRect(accentSoft, Offset(p, sheetY + 19.dp.toPx()), Size(w - p * 2, 9.dp.toPx()), CornerRadius(4.5.dp.toPx(), 4.5.dp.toPx()))
                        val wave = Path().apply {
                            moveTo(w * 0.48f, h - 9.dp.toPx())
                            cubicTo(w * 0.62f, h - 18.dp.toPx(), w * 0.76f, h - 6.dp.toPx(), w - p, h - 14.dp.toPx())
                        }
                        drawPath(wave, accentColor, style = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round))
                    }

                    DashboardStyle.FOCUS -> {
                        drawRect(softLightCanvas)
                        val cx = w * 0.5f
                        val cy = h * 0.33f
                        drawCircle(accentSoft, radius = 22.dp.toPx(), center = Offset(cx, cy))
                        drawRoundRect(accentColor, Offset(cx - 4.dp.toPx(), cy - 13.dp.toPx()), Size(17.dp.toPx(), 17.dp.toPx()), CornerRadius(5.dp.toPx(), 5.dp.toPx()))
                        drawRoundRect(
                            if (isDark) Color(0xCC2C2C30) else Color(0xE6FFFFFF),
                            Offset(cx - 13.dp.toPx(), cy - 6.dp.toPx()),
                            Size(16.dp.toPx(), 16.dp.toPx()),
                            CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                        )
                        drawRoundRect(
                            accentColor.copy(alpha = 0.6f),
                            Offset(cx - 13.dp.toPx(), cy - 6.dp.toPx()),
                            Size(16.dp.toPx(), 16.dp.toPx()),
                            CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                            style = Stroke(1.dp.toPx()),
                        )

                        val sheetY = h * 0.60f
                        drawRoundRect(bg, Offset(0f, sheetY), Size(w, h - sheetY + 8.dp.toPx()), CornerRadius(12.dp.toPx(), 12.dp.toPx()))
                        drawRoundRect(card, Offset(p, sheetY + 6.dp.toPx()), Size(w - p * 2, 10.dp.toPx()), CornerRadius(4.dp.toPx(), 4.dp.toPx()))
                        val wave = Path().apply {
                            moveTo(p + 4.dp.toPx(), h - 7.dp.toPx())
                            cubicTo(w * 0.35f, h - 18.dp.toPx(), w * 0.65f, h - 4.dp.toPx(), w - p - 4.dp.toPx(), h - 14.dp.toPx())
                        }
                        drawPath(wave, accentColor, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
                    }

                    DashboardStyle.COMPACT -> {
                        // Pure cardless Swiss editorial list + full-bleed wave
                        drawRect(softLightCanvas)
                        drawRoundRect(lineSoft, Offset(p, p + 2.dp.toPx()), Size(w * 0.34f, 4.dp.toPx()), CornerRadius(2f, 2f))
                        drawRoundRect(accentColor.copy(alpha = 0.8f), Offset(p, p + 10.dp.toPx()), Size(w * 0.44f, 8.dp.toPx()), CornerRadius(3f, 3f))
                        drawCircle(accentColor, radius = 8.dp.toPx(), center = Offset(w - p - 8.dp.toPx(), p + 12.dp.toPx()))

                        val wave = Path().apply {
                            moveTo(0f, h * 0.46f)
                            cubicTo(w * 0.28f, h * 0.30f, w * 0.56f, h * 0.52f, w, h * 0.36f)
                        }
                        drawPath(wave, accentColor, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))

                        // Hairline instrument rows
                        listOf(0.58f, 0.72f, 0.86f).forEach { yFrac ->
                            val y = h * yFrac
                            drawLine(lineSoft, Offset(p, y), Offset(w - p, y), 0.9.dp.toPx())
                            drawRoundRect(lineSoft, Offset(p, y + 4.dp.toPx()), Size(w * 0.24f, 3.dp.toPx()), CornerRadius(1.5f, 1.5f))
                            drawRoundRect(lineSoft, Offset(w - p - w * 0.22f, y + 4.dp.toPx()), Size(w * 0.22f, 3.dp.toPx()), CornerRadius(1.5f, 1.5f))
                        }
                    }
                }
            }

            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                    contentAlignment = Alignment.Center,
                ) {
                    HacIcon(
                        glyph = HacGlyph.Check,
                        size = 11.dp,
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }

        Spacer(Modifier.height(7.dp))

        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = labelColor,
            maxLines = 1,
        )
    }
}
