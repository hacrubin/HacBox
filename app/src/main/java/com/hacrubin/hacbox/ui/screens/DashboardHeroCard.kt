package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.repo.EgressIpInfo
import com.hacrubin.hacbox.data.repo.EgressIpInspector
import com.hacrubin.hacbox.data.repo.EgressIpType
import com.hacrubin.hacbox.data.repo.EgressIpUiState
import com.hacrubin.hacbox.data.repo.EgressQualityGrade
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.CountryFlagIcon
import com.hacrubin.hacbox.ui.components.FlCard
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
import com.hacrubin.hacbox.ui.components.SectionHeader
import com.hacrubin.hacbox.ui.components.prismCombinedPressable
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.i18n.HacBoxStrings
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import kotlinx.coroutines.delay

/**
 * Unified Prism Dashboard Hero Card (pure elevated surface, seamless single-zone flow):
 * - Top bar: connection status + concise mode/uptime meta (omits VPN tag in Direct mode) + capsule power switch
 * - Egress zone (no harsh horizontal divider): crisp rectangular flag + masked/revealable IP
 *   + type/quality pills + full-width expandable organization/ASN/region detail drawer
 */
@Composable
fun FusedDashboardHeroSection(
    coreController: CoreController,
    settings: AppSettings,
    isActiveTab: Boolean = true,
    onToggleCore: () -> Unit,
    onCopyIp: (String) -> Unit,
) {
    val strings = LocalStrings.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coreState by coreController.coreState.collectAsStateWithLifecycle()
    val connectedSinceMs by coreController.connectedSinceMs.collectAsStateWithLifecycle()
    val egressState by coreController.egressIpState.collectAsStateWithLifecycle()

    var ipRevealed by rememberSaveable { mutableStateOf(false) }

    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(coreState, connectedSinceMs, isActiveTab, lifecycleOwner) {
        if (coreState == CoreState.RUNNING && connectedSinceMs > 0L && isActiveTab) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    elapsedMs = (System.currentTimeMillis() - connectedSinceMs).coerceAtLeast(0L)
                    delay(1000L)
                }
            }
        } else if (coreState != CoreState.RUNNING || connectedSinceMs <= 0L) {
            elapsedMs = 0L
        }
    }

    val isRunning = coreState == CoreState.RUNNING
    val isTransitioning = coreState == CoreState.STARTING || coreState == CoreState.STOPPING
    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
    val onRefreshIp = { coreController.refreshEgressIp(force = true) }

    // Play the lively comet/pulse animation briefly right after connecting, then settle into
    // a crisp static luminous active rim so idle Dashboard doesn't invalidate Haze at high refresh rates
    // or keep LTPO displays pinned continuously.
    var introMotionActive by remember { mutableStateOf(false) }
    LaunchedEffect(isRunning, connectedSinceMs, isActiveTab, lifecycleOwner) {
        if (isRunning && connectedSinceMs > 0L && isActiveTab) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val elapsed = (System.currentTimeMillis() - connectedSinceMs).coerceAtLeast(0L)
                val remaining = 5_500L - elapsed
                if (remaining > 0L) {
                    introMotionActive = true
                    try {
                        delay(remaining)
                    } finally {
                        introMotionActive = false
                    }
                } else {
                    introMotionActive = false
                }
            }
        } else {
            introMotionActive = false
        }
    }

    FlCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 28.dp,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Top bar: Status + concise mode/uptime subtitle + sleek Capsule Power Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PulsingStatusDot(
                            active = isRunning && introMotionActive,
                            color = statusDotColor(coreState),
                        )
                        Text(
                            text = statusText(coreState, strings),
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    val modeLabel = if (isDirectMode) {
                        strings.outboundModeLabel(settings.outboundMode)
                    } else {
                        strings.serviceModeLabel(settings.serviceMode)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(start = 24.dp),
                    ) {
                        TinyTagPill(text = modeLabel)
                        if (isRunning) {
                            Text(
                                text = FormatUtils.formatDuration(elapsedMs),
                                style = MonoMetricStyle.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Spacer(Modifier.width(12.dp))

                HeroPowerCapsuleButton(
                    isRunning = isRunning,
                    isTransitioning = isTransitioning,
                    animate = isRunning && introMotionActive,
                    contentDescription = statusText(coreState, strings),
                    onClick = {
                        HacHaptics.actionConfirm(view)
                        onToggleCore()
                    },
                )
            }

            Spacer(Modifier.height(16.dp))

            // Seamless Egress IP + Flag + IP Type / Quality + Expandable Organization zone
            // Identical in Nodes & Policy modes (group switching is synced from OutboundMode card below).
            EgressRowSection(
                egressState = egressState,
                ipRevealed = ipRevealed,
                onToggleIpMask = { ipRevealed = !ipRevealed },
                onCopyIp = onCopyIp,
                onRefreshIp = onRefreshIp,
            )
        }
    }
}

@Composable
internal fun EgressRowSection(
    egressState: EgressIpUiState,
    ipRevealed: Boolean,
    onToggleIpMask: () -> Unit,
    onCopyIp: (String) -> Unit,
    onRefreshIp: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val info = egressState.info
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    val chevronRotationState = animateFloatAsState(
        targetValue = if (detailsExpanded) 180f else 0f,
        animationSpec = PrismMotion.PressSpring,
        label = "egressDetailChevron",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        // Primary row: Flag + IP + Type/Quality pills on left, Refresh on top-right
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CountryFlagIcon(
                    countryCode = info?.countryCode.orEmpty(),
                    width = 36.dp,
                    height = 24.dp,
                    cornerRadius = 5.dp,
                )

                Column(modifier = Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .prismCombinedPressable(
                                enabled = info != null || egressState.error != null,
                                scaleDown = 0.97f,
                                onLongClick = { info?.ip?.let(onCopyIp) },
                                onClick = {
                                    if (info != null) onToggleIpMask() else onRefreshIp()
                                },
                            ),
                    ) {
                        Text(
                            text = when {
                                info != null -> if (ipRevealed) info.ip else EgressIpInspector.maskIp(info.ip)
                                egressState.loading -> strings.egressDetecting
                                egressState.error != null -> strings.egressTapToRetry
                                else -> "--"
                            },
                            style = if (info != null) {
                                MonoMetricStyle.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            } else {
                                MaterialTheme.typography.bodySmall
                            },
                            color = if (info != null) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    val typeText = info?.ipType?.let { ipTypeLabel(it, strings) }.orEmpty()
                    val quality = info?.quality ?: EgressQualityGrade.UNKNOWN
                    if (typeText.isNotEmpty() || quality != EgressQualityGrade.UNKNOWN) {
                        Spacer(Modifier.height(5.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            if (typeText.isNotEmpty()) {
                                TinyTagPill(text = typeText)
                            }
                            if (quality != EgressQualityGrade.UNKNOWN) {
                                TinyTagPill(
                                    text = "${strings.ipQualityPrefix}${qualityLabel(quality, strings)}",
                                    accentTint = qualityColor(quality, surfaces.isDark),
                                )
                            }
                        }
                    } else if (info == null && egressState.loading) {
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .width(116.dp)
                                .height(14.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (surfaces.isDark) 0.14f else 0.08f)),
                        )
                    }
                }
            }

            Spacer(Modifier.width(8.dp))
            IpRefreshMiniButton(loading = egressState.loading, onClick = onRefreshIp)
        }

        // Dedicated full-width Organization row (generous width + tap to expand complete IP/Org/ASN/Region info)
        val orgText = formatOrgText(info)
        if (info != null && orgText.isNotEmpty()) {
            Spacer(Modifier.height(9.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .prismPressable(scaleDown = 0.985f) {
                        HacHaptics.selectTick(view)
                        detailsExpanded = !detailsExpanded
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = strings.orgLabel,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = orgText,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Spacer(Modifier.width(6.dp))
                HacIcon(
                    glyph = HacGlyph.ChevronDown,
                    size = 13.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                        alpha = if (surfaces.isDark) 0.76f else 0.60f,
                    ),
                    modifier = Modifier.graphicsLayer {
                        rotationZ = chevronRotationState.value
                    },
                )
            }

            // Tap-to-expand complete untruncated egress details (full multi-line Org, ASN, Region, Full IP copy)
            AnimatedVisibility(
                visible = detailsExpanded,
                enter = PrismMotion.expandEnter,
                exit = PrismMotion.shrinkExit,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PrismHairlineDivider(startIndent = 0.dp, endIndent = 0.dp)
                    Spacer(Modifier.height(2.dp))
                    EgressDetailRow(
                        label = strings.orgLabel,
                        value = info.org.ifBlank { "--" },
                        multiLine = true,
                    )
                    if (info.asn.isNotBlank()) {
                        EgressDetailRow(
                            label = "ASN",
                            value = info.asn,
                            mono = true,
                        )
                    }
                    val locationText = buildList {
                        if (info.country.isNotBlank()) add(info.country)
                        else if (info.countryCode.isNotBlank()) add(info.countryCode)
                        if (info.city.isNotBlank() && !info.city.equals(info.country, ignoreCase = true)) {
                            add(info.city)
                        }
                    }.joinToString(", ")
                    if (locationText.isNotEmpty()) {
                        EgressDetailRow(
                            label = strings.egressLocationLabel,
                            value = locationText,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        EgressDetailRow(
                            label = strings.egressFullIpLabel,
                            value = info.ip,
                            mono = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(
                                    if (surfaces.isDark) Color.White.copy(alpha = 0.08f)
                                    else Color.Black.copy(alpha = 0.05f),
                                )
                                .prismPressable(scaleDown = 0.88f) {
                                    HacHaptics.actionConfirm(view)
                                    onCopyIp(info.ip)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            HacIcon(
                                glyph = HacGlyph.Copy,
                                size = 13.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (info.source.isNotBlank()) {
                        EgressDetailRow(
                            label = strings.egressSourceLabel,
                            value = info.source,
                            mono = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EgressDetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    multiLine: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = if (multiLine) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            maxLines = 1,
            modifier = Modifier.width(52.dp),
        )
        Text(
            text = value,
            style = if (mono) {
                MonoMetricStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium)
            } else {
                MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            },
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = if (multiLine) 4 else 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Unified Outbound Mode + Selected Outbound Node Card:
 * - Upper section: Outbound mode header + spring-gliding PrismSegmentedControl (Rule / Global / Direct)
 * - Lower section (Rule & Global only): seamlessly reveals the selected proxy outbound with protocol,
 *   server address, tappable single-node latency test pill, and 1-tap navigation to Proxies.
 */
@Composable
fun OutboundModeAndNodeCard(
    coreController: CoreController,
    outboundMode: OutboundMode,
    policyGroupsEnabled: Boolean = false,
    policyModels: List<PolicyGroupDisplayModel> = emptyList(),
    selectedProfile: ProxyProfileEntity?,
    onOpenPolicyGroup: ((String) -> Unit)? = null,
    onTestPolicyGroup: ((String) -> Unit)? = null,
    onSelectOutboundMode: (OutboundMode) -> Unit,
    onOpenProxies: () -> Unit,
    onTestSelectedProfile: (ProxyProfileEntity) -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val testingProfileIds by coreController.testingProfileIds.collectAsStateWithLifecycle()
    val testingGroupTags by coreController.testingGroupTags.collectAsStateWithLifecycle()
    val egressTargetTag by coreController.egressTargetGroupTag.collectAsStateWithLifecycle()
    val isTestingSelected = selectedProfile != null && testingProfileIds.contains(selectedProfile.id)
    val isDirectMode = outboundMode == OutboundMode.DIRECT
    val activePolicyGroup = remember(policyModels, egressTargetTag) {
        policyModels.firstOrNull { it.tag == egressTargetTag } ?: policyModels.firstOrNull()
    }
    var groupMenuOpen by remember { mutableStateOf(false) }

    FlCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                SectionHeader(glyph = HacGlyph.Tune, title = strings.outboundMode)
                Spacer(Modifier.height(12.dp))
                PrismSegmentedControl(
                    options = OutboundMode.entries,
                    selected = outboundMode,
                    labelOf = { strings.outboundModeLabel(it) },
                    onSelect = onSelectOutboundMode,
                )
            }

            AnimatedVisibility(
                visible = !isDirectMode,
                enter = PrismMotion.expandEnter,
                exit = PrismMotion.shrinkExit,
            ) {
                if (policyGroupsEnabled && activePolicyGroup != null) {
                    val isTestingActive = testingGroupTags.contains(activePolicyGroup.tag)
                    val dotColor = when (activePolicyGroup.dotTone) {
                        PillTone.GREEN -> if (surfaces.isDark) Color(0xFF4CD964) else Color(0xFF1F9D45)
                        PillTone.RED -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
                        else -> MaterialTheme.colorScheme.primary
                    }
                    val canSwitchGroup = policyModels.size > 1
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 12.dp, top = 0.dp, bottom = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .prismPressable(scaleDown = 0.98f) {
                                        if (canSwitchGroup) {
                                            HacHaptics.tabTick(view)
                                            groupMenuOpen = true
                                        } else if (onOpenPolicyGroup != null) {
                                            onOpenPolicyGroup(activePolicyGroup.tag)
                                        } else {
                                            onOpenProxies()
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(
                                            MaterialTheme.colorScheme.primary.copy(
                                                alpha = if (surfaces.isDark) 0.16f else 0.09f,
                                            ),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    HacIcon(
                                        glyph = HacGlyph.Route,
                                        size = 18.dp,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Spacer(Modifier.width(11.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        FlagSafeText(
                                            text = activePolicyGroup.displayName,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontSize = 14.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (canSwitchGroup) {
                                            HacIcon(
                                                glyph = HacGlyph.ChevronDown,
                                                size = 13.dp,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                    alpha = if (surfaces.isDark) 0.78f else 0.62f,
                                                ),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(3.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(5.5.dp)
                                                .clip(CircleShape)
                                                .background(dotColor),
                                        )
                                        FlagSafeText(
                                            text = activePolicyGroup.resolvedName,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            if (groupMenuOpen && canSwitchGroup) {
                                PrismPopoverMenu(
                                    expanded = true,
                                    onDismissRequest = { groupMenuOpen = false },
                                    offset = androidx.compose.ui.unit.IntOffset(0, 96),
                                    minWidth = 176.dp,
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
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (activePolicyGroup.dotTone == PillTone.PRIMARY) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .prismPressable(scaleDown = 0.90f) {
                                            HacHaptics.actionConfirm(view)
                                            onTestPolicyGroup?.invoke(activePolicyGroup.tag)
                                        }
                                        .padding(horizontal = 6.dp, vertical = 5.dp),
                                ) {
                                    QuietLatencyText(
                                        latencyMs = activePolicyGroup.resolvedLatencyMs,
                                        testing = isTestingActive,
                                        timeoutLabel = strings.timeout,
                                        fallbackText = "--",
                                        fontSizeSp = 12f,
                                    )
                                }
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .prismPressable(scaleDown = 0.86f) {
                                        HacHaptics.selectTick(view)
                                        if (onOpenPolicyGroup != null) {
                                            onOpenPolicyGroup(activePolicyGroup.tag)
                                        } else {
                                            onOpenProxies()
                                        }
                                    },
                            ) {
                                HacIcon(
                                    glyph = HacGlyph.ChevronRight,
                                    size = 15.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                        alpha = if (surfaces.isDark) 0.75f else 0.55f,
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .prismPressable(scaleDown = 0.985f) { onOpenProxies() }
                            .padding(start = 18.dp, end = 18.dp, top = 0.dp, bottom = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        if (!policyGroupsEnabled && selectedProfile != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(
                                            MaterialTheme.colorScheme.primary.copy(
                                                alpha = if (surfaces.isDark) 0.16f else 0.09f,
                                            ),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    HacIcon(
                                        glyph = HacGlyph.Proxies,
                                        size = 18.dp,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Spacer(Modifier.width(11.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    FlagSafeText(
                                        text = selectedProfile.name,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontSize = 14.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    val isChain = selectedProfile.protocolEnum == com.hacrubin.hacbox.data.model.ProxyProtocol.CHAIN
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        TinyTagPill(
                                            text = if (isChain) "CHAIN" else selectedProfile.protocolEnum.shortTag,
                                            accentTint = MaterialTheme.colorScheme.primary,
                                        )
                                        if (!isChain) {
                                            Text(
                                                text = "${selectedProfile.server}:${selectedProfile.serverPort}",
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .prismPressable(scaleDown = 0.90f) {
                                            HacHaptics.actionConfirm(view)
                                            onTestSelectedProfile(selectedProfile)
                                        }
                                        .padding(horizontal = 6.dp, vertical = 5.dp),
                                ) {
                                    QuietLatencyText(
                                        latencyMs = selectedProfile.latencyMs,
                                        testing = isTestingSelected,
                                        timeoutLabel = strings.timeout,
                                        fallbackText = "--",
                                        fontSizeSp = 12f,
                                    )
                                }
                                HacIcon(
                                    glyph = HacGlyph.ChevronRight,
                                    size = 15.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                        alpha = if (surfaces.isDark) 0.75f else 0.55f,
                                    ),
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(surfaces.block),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    HacIcon(
                                        glyph = HacGlyph.Proxies,
                                        size = 17.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(11.dp))
                                Text(
                                    text = strings.noNodeSelectedHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            HacIcon(
                                glyph = HacGlyph.ChevronRight,
                                size = 15.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                    alpha = if (surfaces.isDark) 0.75f else 0.55f,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TinyTagPill(
    text: String,
    accentTint: Color? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    val bg = accentTint?.copy(alpha = if (surfaces.isDark) 0.20f else 0.12f)
        ?: if (surfaces.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.055f)
    val fg = accentTint ?: MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = bg,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.5.sp,
                fontWeight = if (accentTint != null) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
        )
    }
}

@Composable
internal fun IpRefreshMiniButton(
    loading: Boolean,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(if (surfaces.isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.045f))
            .prismPressable(enabled = !loading, scaleDown = 0.88f) {
                HacHaptics.selectTick(view)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 1.7.dp,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            HacIcon(
                glyph = HacGlyph.Sync,
                size = 14.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Theme-unified Capsule Power Switch:
 * - Stopped: solid theme accent CTA with crisp onPrimary Play glyph.
 * - Running: morphs into a soft theme-tinted glass pill wrapped by a continuously orbiting
 *   theme-accent luminous comet border + gentle ambient breathing wash (GPU-only draw pass,
 *   zero recompositions, auto-paused when off-tab) so active state is conveyed through fluid
 *   motion rather than a clashing hardcoded green color.
 */
@Composable
internal fun HeroPowerCapsuleButton(
    isRunning: Boolean,
    isTransitioning: Boolean,
    animate: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary

    val runningFill = accent.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f)
    val transitioningFill = accent.copy(alpha = if (surfaces.isDark) 0.18f else 0.10f)
    val targetBg = when {
        isRunning -> runningFill
        isTransitioning -> transitioningFill
        else -> accent
    }
    val buttonBg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = tween(260),
        label = "heroCapsulePowerBg",
    )
    val iconTint by animateColorAsState(
        targetValue = if (isRunning || isTransitioning) accent else onAccent,
        animationSpec = tween(220),
        label = "heroCapsulePowerIcon",
    )
    val shadowElevation by animateDpAsState(
        targetValue = if (isRunning || isTransitioning) 0.dp else 7.dp,
        animationSpec = tween(240),
        label = "heroCapsulePowerShadow",
    )

    // Keep continuous animation strictly in draw phase (zero Compose recompositions per frame)
    // and tear down infinite transition cleanly whenever stopped or off-tab.
    val orbitAngleState = if (animate) {
        val transition = rememberInfiniteTransition(label = "heroRunningOrbit")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "orbitAngle",
        )
    } else {
        null
    }
    val breatheState = if (animate) {
        val transition = rememberInfiniteTransition(label = "heroRunningBreathe")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "breatheAlpha",
        )
    } else {
        null
    }

    val orbitMatrix = remember { android.graphics.Matrix() }
    val baseRingPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
        }
    }
    val cometRingPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
    }
    val washPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
        }
    }
    val cachedShaderHolder = remember(accent, surfaces.isDark) {
        object {
            var width = -1f
            var height = -1f
            var shader: android.graphics.SweepGradient? = null
        }
    }

    Box(
        modifier = Modifier
            .height(39.dp)
            .width(64.dp)
            .semantics {
                this.role = Role.Button
                this.contentDescription = contentDescription
            }
            .prismPressable(
                enabled = !isTransitioning,
                scaleDown = 0.92f,
                onClick = onClick,
            )
            .then(
                if (shadowElevation > 0.dp) {
                    Modifier.shadow(
                        elevation = shadowElevation,
                        shape = CircleShape,
                        ambientColor = accent.copy(alpha = 0.24f),
                        spotColor = accent.copy(alpha = 0.34f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(CircleShape)
            .background(buttonBg)
            .drawBehind {
                if (isRunning || isTransitioning) {
                    val w = size.width
                    val h = size.height
                    val cx = w / 2f
                    val cy = h / 2f
                    val baseStroke = 1.35.dp.toPx()
                    val cometStroke = 2.0.dp.toPx()

                    // Soft breathing ambient wash inside the running capsule
                    val breathe = breatheState?.value ?: 0.5f
                    if (isRunning) {
                        val washAlpha = (if (surfaces.isDark) 0.03f else 0.02f) +
                            breathe * (if (surfaces.isDark) 0.09f else 0.065f)
                        washPaint.color = accent.copy(alpha = washAlpha).toArgb()
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, washPaint)
                        }
                    }

                    // Crisp static subtle track ring (slightly brighter once settled so active state stays vivid)
                    val baseInset = baseStroke / 2f
                    val baseRadius = (h - baseStroke) / 2f
                    baseRingPaint.strokeWidth = baseStroke
                    baseRingPaint.color = accent.copy(
                        alpha = when {
                            isRunning && !animate -> if (surfaces.isDark) 0.52f else 0.40f
                            else -> if (surfaces.isDark) 0.26f else 0.18f
                        },
                    ).toArgb()
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawRoundRect(
                            baseInset,
                            baseInset,
                            w - baseInset,
                            h - baseInset,
                            baseRadius,
                            baseRadius,
                            baseRingPaint,
                        )
                    }

                    // Orbiting luminous comet sweep along the capsule rim while introMotionActive is on
                    if (isRunning && animate) {
                        val shader = if (cachedShaderHolder.shader != null &&
                            cachedShaderHolder.width == w &&
                            cachedShaderHolder.height == h
                        ) {
                            cachedShaderHolder.shader!!
                        } else {
                            val colors = intArrayOf(
                                Color.Transparent.toArgb(),
                                accent.copy(alpha = 0.06f).toArgb(),
                                accent.copy(alpha = if (surfaces.isDark) 0.45f else 0.35f).toArgb(),
                                accent.copy(alpha = 0.96f).toArgb(),
                                accent.copy(alpha = if (surfaces.isDark) 0.35f else 0.25f).toArgb(),
                                Color.Transparent.toArgb(),
                                Color.Transparent.toArgb(),
                            )
                            val positions = floatArrayOf(0.0f, 0.48f, 0.68f, 0.84f, 0.92f, 0.98f, 1.0f)
                            android.graphics.SweepGradient(cx, cy, colors, positions).also {
                                cachedShaderHolder.width = w
                                cachedShaderHolder.height = h
                                cachedShaderHolder.shader = it
                            }
                        }
                        orbitMatrix.setRotate(orbitAngleState?.value ?: 0f, cx, cy)
                        shader.setLocalMatrix(orbitMatrix)
                        cometRingPaint.strokeWidth = cometStroke
                        cometRingPaint.shader = shader

                        val inset = cometStroke / 2f
                        val radius = (h - cometStroke) / 2f
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawRoundRect(
                                inset,
                                inset,
                                w - inset,
                                h - inset,
                                radius,
                                radius,
                                cometRingPaint,
                            )
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (isTransitioning) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.2.dp,
                color = iconTint,
            )
        } else {
            HacIcon(
                glyph = if (isRunning) HacGlyph.Stop else HacGlyph.Play,
                size = 18.dp,
                tint = iconTint,
                filled = true,
                animatePop = true,
            )
        }
    }
}

@Composable
internal fun statusDotColor(coreState: CoreState): Color = when (coreState) {
    CoreState.RUNNING -> MaterialTheme.colorScheme.primary
    CoreState.STARTING, CoreState.STOPPING -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
    CoreState.STOPPED -> MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
}

internal fun statusText(coreState: CoreState, strings: HacBoxStrings): String = when (coreState) {
    CoreState.RUNNING -> strings.statusConnected
    CoreState.STARTING -> strings.statusConnecting
    CoreState.STOPPING -> strings.statusStopping
    CoreState.STOPPED -> strings.statusStandby
}

internal fun ipTypeLabel(type: EgressIpType, strings: HacBoxStrings): String = when (type) {
    EgressIpType.RESIDENTIAL -> strings.ipTypeResidential
    EgressIpType.BUSINESS -> strings.ipTypeBusiness
    EgressIpType.EDUCATION -> strings.ipTypeEducation
    EgressIpType.DATACENTER -> strings.ipTypeDatacenter
    EgressIpType.UNKNOWN -> ""
}

internal fun qualityLabel(grade: EgressQualityGrade, strings: HacBoxStrings): String = when (grade) {
    EgressQualityGrade.EXCELLENT -> strings.ipQualityExcellent
    EgressQualityGrade.GOOD -> strings.ipQualityGood
    EgressQualityGrade.FAIR -> strings.ipQualityFair
    EgressQualityGrade.RISK -> strings.ipQualityRisk
    EgressQualityGrade.UNKNOWN -> ""
}

internal fun qualityColor(grade: EgressQualityGrade, isDark: Boolean): Color = when (grade) {
    EgressQualityGrade.EXCELLENT -> if (isDark) Color(0xFF34D399) else Color(0xFF15803D)
    EgressQualityGrade.GOOD -> if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
    EgressQualityGrade.FAIR -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    EgressQualityGrade.RISK -> if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
    EgressQualityGrade.UNKNOWN -> Color.Gray
}

internal fun formatOrgText(info: EgressIpInfo?): String {
    if (info == null) return ""
    return info.org.ifBlank { info.asn }
}
