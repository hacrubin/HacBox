package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismCheckbox
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
import com.hacrubin.hacbox.ui.components.PrismGroupedTextFieldRow
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.ScreenPointPopupPositionProvider
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlin.math.roundToInt

/**
 * Mirrors FlClash v0.9.5 ProfilesView + NekoBox subscription telemetry:
 * - Top bar: Sync All + Manage/Reorder Drawer icon + compact "+" Popover
 * - Cards: clean Sync action on right (no delete clutter), rich NekoBox used/remaining/expiry + always-visible updated time
 * - Long-press card: context Popover menu anchored at exact touch point (Update / Copy URL / Rename / Delete)
 * - Manage & Sort Drawer: bottom sheet with system-style "Checkbox + 全选", clean trash icon, and drag-to-reorder handles
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfilesScreen(
    groups: List<ProxyGroupEntity>,
    fileActions: GroupFileActions,
    routingProfiles: List<RoutingProfileEntity> = emptyList(),
    selectedGroupId: Long,
    nodeCountByGroup: Map<Long, Int>,
    refreshingGroupIds: Set<Long>,
    expandedGroupIds: Set<Long> = emptySet(),
    isDirectMode: Boolean = false,
    hazeState: HazeState = remember { HazeState() },
    hazeSourceKey: Any? = "tab_profiles",
    isActiveTab: Boolean = true,
    onToggleGroupExpanded: (Long) -> Unit = {},
    onDirectModeTapHint: () -> Unit = {},
    onSelectGroup: (Long) -> Unit,
    onRefreshGroup: (ProxyGroupEntity) -> Unit,
    onRefreshAllSubscriptions: () -> Unit,
    onDeleteGroup: (ProxyGroupEntity) -> Unit,
    onDeleteGroups: (List<ProxyGroupEntity>) -> Unit,
    onReorderGroups: (List<Long>) -> Unit,
    onEditGroup: (
        group: ProxyGroupEntity,
        name: String,
        subscriptionUrl: String,
        userAgent: String,
        autoUpdate: Boolean,
        autoUpdateIntervalHours: Int,
        importMode: String,
        routingProfileId: String,
    ) -> Unit,
    onCopySubscriptionUrl: (ProxyGroupEntity) -> Unit,
    onAddSubscription: (
        name: String,
        url: String,
        importMode: String,
        autoUpdate: Boolean,
        autoUpdateIntervalHours: Int,
    ) -> Unit,
    onAddManualGroup: (name: String) -> Unit,
    onImportRawConfig: (name: String, rawContent: String, importMode: String) -> Unit = { _, _, _ -> },
    onOpenOverrides: () -> Unit = {},
    policyGroupsEnabled: Boolean = false,
    isEnglish: Boolean = false,
    onImportFromClipboard: (groupId: Long) -> Unit,
    onScanQrCode: (groupId: Long) -> Unit = {},
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current

    var addMenuExpanded by remember { mutableStateOf(false) }
    var manageSheetOpen by remember { mutableStateOf(false) }
    var dialogMode by remember { mutableStateOf<String?>(null) } // "url" | "group" | "raw"
    var editingGroup by remember { mutableStateOf<ProxyGroupEntity?>(null) }
    var inputName by remember { mutableStateOf("") }
    var inputUrl by remember { mutableStateOf("") }
    var inputImportMode by remember { mutableStateOf("NODES_ONLY") }
    var inputAutoUpdate by remember { mutableStateOf(false) }
    var inputAutoUpdateHoursText by remember { mutableStateOf("24") }

    // Long-press touch-anchored context menu state
    var contextMenuTarget by remember { mutableStateOf<Pair<ProxyGroupEntity, IntOffset>?>(null) }

    val hasSubscriptions = groups.any { it.groupType == GroupType.SUBSCRIPTION }
    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { androidx.compose.runtime.derivedStateOf { listState.canScrollBackward } }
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            if (groups.isEmpty()) {
            item(key = "empty") {
                FlCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp),
                    cornerRadius = 26.dp,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 36.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = surfaces.block,
                            modifier = Modifier.size(52.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                HacIcon(
                                    glyph = HacGlyph.Profiles,
                                    size = 24.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = strings.noProfilesYet,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = strings.noProfilesHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(20.dp))
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .prismPressable(scaleDown = 0.94f) {
                                        inputName = ""
                                        inputUrl = ""
                                        dialogMode = "url"
                                    },
                            ) {
                                Text(
                                    text = strings.addSubscriptionTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = surfaces.block,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .prismPressable(scaleDown = 0.94f) {
                                            onScanQrCode(selectedGroupId)
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.QrCode,
                                            size = 16.dp,
                                            tint = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = strings.scanQrCode,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = surfaces.block,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .prismPressable(scaleDown = 0.94f) {
                                            onImportFromClipboard(selectedGroupId)
                                        },
                                ) {
                                    Text(
                                        text = strings.clipboardBtn,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        items(groups, key = { it.id }, contentType = { "profile_group" }) { group ->
            val latestGroup by rememberUpdatedState(group)
            val isSelected = !isDirectMode && group.id == selectedGroupId
            val isRefreshing = refreshingGroupIds.contains(group.id)
            val isExpanded = expandedGroupIds.contains(group.id)
            val count = nodeCountByGroup[group.id] ?: 0
            val isSub = group.groupType == GroupType.SUBSCRIPTION
            var cardWindowPos by remember { mutableStateOf(Offset.Zero) }
            var cardPressed by remember { mutableStateOf(false) }
            val cardPressScaleState = animateFloatAsState(
                targetValue = if (cardPressed) 0.975f else 1f,
                animationSpec = PrismMotion.PressSpring,
                label = "profileCardPressScale",
            )
            val chevronRotationState = animateFloatAsState(
                targetValue = if (isExpanded) 180f else 0f,
                animationSpec = PrismMotion.PressSpring,
                label = "profileExpandChevron",
            )

            FlCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val s = cardPressScaleState.value
                        scaleX = s
                        scaleY = s
                        alpha = if (isDirectMode) 0.72f else 1f
                    }
                    .onGloballyPositioned { coords ->
                        cardWindowPos = coords.positionInWindow()
                    }
                    .clip(RoundedCornerShape(24.dp))
                    .pointerInput(group.id, isDirectMode, isSelected, isSub) {
                        detectTapGestures(
                            onPress = {
                                cardPressed = true
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    cardPressed = false
                                }
                            },
                            onTap = {
                                HacHaptics.selectTick(view)
                                when {
                                    isDirectMode -> onDirectModeTapHint()
                                    isSelected && isSub -> onToggleGroupExpanded(group.id)
                                    else -> onSelectGroup(group.id)
                                }
                            },
                            onLongPress = { localOffset ->
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                contextMenuTarget = latestGroup to IntOffset(
                                    x = (cardWindowPos.x + localOffset.x).roundToInt(),
                                    y = (cardWindowPos.y + localOffset.y).roundToInt(),
                                )
                            },
                        )
                    },
                cornerRadius = 24.dp,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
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
                        val primary = MaterialTheme.colorScheme.primary
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = surfaces.block,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                HacIcon(
                                    glyph = if (isSub) HacGlyph.Cloud else HacGlyph.Folder,
                                    size = 20.dp,
                                    tint = if (isSelected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    filled = isSelected,
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            FlagSafeText(
                                text = group.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = strings.nodesCount(count),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = surfaces.block,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                ) {
                                    Text(
                                        text = if (isSub) strings.subscriptionTag else strings.localGroupTag,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                if (isSub && group.autoUpdate) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(
                                            alpha = if (surfaces.isDark) 0.16f else 0.10f,
                                        ),
                                        modifier = Modifier.align(Alignment.CenterVertically),
                                    ) {
                                        Text(
                                            text = strings.autoUpdateBadge(group.autoUpdateIntervalHours.coerceIn(1, 720)),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Fixed right-aligned column: active badge stacked neatly above Sync button
                    if (isSelected || isSub) {
                        val primary = MaterialTheme.colorScheme.primary
                        val onPrimary = MaterialTheme.colorScheme.onPrimary
                        Spacer(Modifier.width(10.dp))
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (isSelected) {
                                Surface(
                                    shape = CircleShape,
                                    color = primary,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.Check,
                                            size = 10.dp,
                                            tint = onPrimary,
                                        )
                                        Text(
                                            text = strings.activeProfileBadge,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = onPrimary,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                            if (isSub) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    IconButton(
                                        onClick = {
                                            HacHaptics.selectTick(view)
                                            onToggleGroupExpanded(group.id)
                                        },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.ChevronDown,
                                            size = 16.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.graphicsLayer {
                                                rotationZ = chevronRotationState.value
                                            },
                                        )
                                    }
                                    IconButton(
                                        onClick = { if (!isRefreshing) onRefreshGroup(group) },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        if (isRefreshing) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                            )
                                        } else {
                                            HacIcon(
                                                glyph = HacGlyph.Sync,
                                                size = 18.dp,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (isSub) {
                    AnimatedVisibility(
                        visible = isExpanded,
                        enter = PrismMotion.expandEnter,
                        exit = PrismMotion.shrinkExit,
                    ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                    val primary = MaterialTheme.colorScheme.primary
                    val used = (group.uploadBytes.coerceAtLeast(0L) + group.downloadBytes.coerceAtLeast(0L))
                    val hasQuota = group.totalBytes > 0L
                    val remainingBytes = (group.totalBytes - used).coerceAtLeast(0L)
                    val ratio = if (hasQuota) (used.toFloat() / group.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                    val dateStr = if (group.lastUpdatedMs <= 0L) strings.never else FormatUtils.formatDate(group.lastUpdatedMs)
                    val expireText = if (group.expireTimestampMs > 0L) {
                        "${strings.expirePrefix}${FormatUtils.formatDate(group.expireTimestampMs).substringBefore(" ")}"
                    } else {
                        strings.neverExpire
                    }

                    Spacer(Modifier.height(12.dp))

                    // Clean 7dp full-capsule traffic bar: primary accent when active, calm grayscale tones when inactive
                    ProfileTrafficBar(
                        hasQuota = hasQuota,
                        ratio = ratio,
                        active = isSelected,
                        accentColor = primary,
                    )

                    Spacer(Modifier.height(10.dp))

                    // Primary telemetry row (Fig. 1 & Fig. 2)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (hasQuota) {
                                "${strings.usedLabel}${FormatUtils.formatBytes(used)} / ${FormatUtils.formatBytes(group.totalBytes)}"
                            } else {
                                "${strings.usedLabel}${FormatUtils.formatBytes(used)}"
                            },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.80f)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (hasQuota) {
                                "${strings.remainingLabel}${FormatUtils.formatBytes(remainingBytes)}"
                            } else {
                                strings.unlimitedTraffic
                            },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.5.sp,
                                fontWeight = if (hasQuota) FontWeight.Medium else FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = when {
                                !hasQuota && isSelected -> primary
                                !hasQuota -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.64f)
                                isSelected -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                                else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.56f)
                            },
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    Spacer(Modifier.height(4.dp))

                    // Secondary timestamp & expiry row (Fig. 1 & Fig. 2)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${strings.updatedPrefix}$dateStr",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Normal,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (isSelected) 0.85f else 0.74f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = expireText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Normal,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (isSelected) 0.85f else 0.74f),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    }
                    }
                }
            }
        }
        }
        }

        // Unified progressive frosted-blur header for Profiles screen
        PrismFloatingHeader(
            hazeState = headerHazeState,
            hazeSourceKey = hazeSourceKey,
            blurAllowed = isActiveTab && headerNeedsBlur,
            modifier = Modifier.align(Alignment.TopCenter),
            leading = {
                Text(
                    text = strings.profilesTitle,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            actions = {
                if (hasSubscriptions) {
                    PrismTopIconButton(
                        glyph = HacGlyph.Sync,
                        contentDescription = strings.updateSubscription,
                        onClick = {
                            HacHaptics.actionConfirm(view)
                            onRefreshAllSubscriptions()
                        },
                    )
                }

                if (policyGroupsEnabled) {
                    PrismTopIconButton(
                        glyph = HacGlyph.Tune,
                        contentDescription = if (isEnglish) "Overrides" else "配置覆写",
                        onClick = onOpenOverrides,
                    )
                }

                if (groups.isNotEmpty()) {
                    PrismTopIconButton(
                        glyph = HacGlyph.Sort,
                        contentDescription = strings.manageAndSortTitle,
                        highlighted = manageSheetOpen,
                        onClick = { manageSheetOpen = true },
                    )
                }

                Box {
                    PrismTopIconButton(
                        glyph = HacGlyph.Add,
                        contentDescription = strings.addSubscriptionTitle,
                        tint = MaterialTheme.colorScheme.primary,
                        highlighted = addMenuExpanded,
                        onClick = { addMenuExpanded = true },
                    )
                    if (addMenuExpanded) {
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { addMenuExpanded = false },
                            offset = IntOffset(0, 124),
                            actions = buildList {
                                add(
                                    PrismMenuAction(
                                        title = strings.addSubscriptionTitle,
                                        glyph = HacGlyph.Link,
                                        onClick = {
                                            inputName = ""
                                            inputUrl = ""
                                            inputImportMode = "NODES_ONLY"
                                            inputAutoUpdate = false
                                            inputAutoUpdateHoursText = "24"
                                            dialogMode = "url"
                                        },
                                    ),
                                )
                                add(
                                    PrismMenuAction(
                                        title = strings.importMenuTitle,
                                        glyph = HacGlyph.Download,
                                        subActions = buildList {
                                            add(fileActions.importAction(strings, importAsNewGroup = true))
                                            add(
                                                PrismMenuAction(
                                                    title = strings.scanQrCode,
                                                    glyph = HacGlyph.QrCode,
                                                    onClick = { onScanQrCode(selectedGroupId) },
                                                ),
                                            )
                                            add(
                                                PrismMenuAction(
                                                    title = strings.importFromClipboard,
                                                    glyph = HacGlyph.Clipboard,
                                                    onClick = { onImportFromClipboard(selectedGroupId) },
                                                ),
                                            )
                                            if (policyGroupsEnabled) {
                                                add(
                                                    PrismMenuAction(
                                                        title = if (isEnglish) "Paste Full Config" else "粘贴完整配置",
                                                        glyph = HacGlyph.Code,
                                                        onClick = {
                                                            inputName = ""
                                                            inputUrl = ""
                                                            inputImportMode = "FULL_CONFIG"
                                                            dialogMode = "raw"
                                                        },
                                                    ),
                                                )
                                            }
                                        },
                                    ),
                                )
                                add(
                                    PrismMenuAction(
                                        title = strings.newLocalGroupTitle,
                                        glyph = HacGlyph.Folder,
                                        onClick = {
                                            inputName = ""
                                            dialogMode = "group"
                                        },
                                    ),
                                )
                            },
                        )
                    }
                }
            },
        )
    }

    // Touch-position anchored context menu on long-press (FlClash style)
    contextMenuTarget?.let { (targetGroup, screenPt) ->
        val isSub = targetGroup.groupType == GroupType.SUBSCRIPTION
        val actions = buildList {
            if (isSub) {
                add(
                    PrismMenuAction(
                        title = strings.updateSubscription,
                        glyph = HacGlyph.Sync,
                        onClick = { onRefreshGroup(targetGroup) },
                    ),
                )
            }
            if (isSub && targetGroup.subscriptionUrl.isNotBlank()) {
                add(
                    PrismMenuAction(
                        title = strings.copySubLink,
                        glyph = HacGlyph.Copy,
                        onClick = { onCopySubscriptionUrl(targetGroup) },
                    ),
                )
            }
            addAll(
                fileActions.menuItems(
                    strings,
                    targetGroup,
                    includePolicies = targetGroup.importMode.equals("FULL_CONFIG", ignoreCase = true),
                ),
            )
            add(
                PrismMenuAction(
                    title = strings.edit,
                    glyph = HacGlyph.Edit,
                    immediate = true,
                    onClick = {
                        editingGroup = targetGroup
                    },
                ),
            )
            add(
                PrismMenuAction(
                    title = strings.delete,
                    glyph = HacGlyph.Delete,
                    destructive = true,
                    onClick = { onDeleteGroup(targetGroup) },
                ),
            )
        }
        PrismPopoverMenu(
            expanded = true,
            onDismissRequest = { contextMenuTarget = null },
            positionProvider = ScreenPointPopupPositionProvider(screenPt),
            origin = TransformOrigin(0.5f, 0.0f),
            actions = actions,
        )
    }

    // FlClash-inspired Bottom Sheet for combined Global Management & Drag-to-Reorder
    if (manageSheetOpen && groups.isNotEmpty()) {
        ManageAndReorderProfilesSheet(
            groups = groups,
            nodeCountByGroup = nodeCountByGroup,
            onReorder = onReorderGroups,
            onDeleteGroups = onDeleteGroups,
            onDismiss = { manageSheetOpen = false },
        )
    }

    if (dialogMode == "url") {
        val addIntervalPresets = remember { listOf(1, 6, 12, 24, 72, 168) }
        val parsedAddHours = inputAutoUpdateHoursText.trim().toIntOrNull()?.coerceIn(1, 720) ?: 24
        PrismDialog(
            title = strings.addSubscriptionTitle,
            onDismiss = { dialogMode = null },
            confirmText = strings.fetchAndAdd,
            cancelText = strings.cancel,
            confirmEnabled = inputUrl.isNotBlank(),
            onConfirm = {
                onAddSubscription(
                    inputName,
                    inputUrl,
                    if (policyGroupsEnabled) inputImportMode else "NODES_ONLY",
                    inputAutoUpdate,
                    parsedAddHours,
                )
                dialogMode = null
            },
        ) {
            PrismTextField(
                value = inputName,
                onValueChange = { inputName = it },
                label = strings.nameLabel,
                placeholder = strings.nameLabel,
            )
            Spacer(Modifier.height(12.dp))
            PrismTextField(
                value = inputUrl,
                onValueChange = { inputUrl = it },
                label = strings.subUrlLabel,
                placeholder = "https://...",
                singleLine = false,
                minLines = 2,
                maxLines = 4,
            )
            if (policyGroupsEnabled) {
                Spacer(Modifier.height(12.dp))
                ImportModeSelector(
                    mode = inputImportMode,
                    isEnglish = isEnglish,
                    onChange = { inputImportMode = it },
                )
            }
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = surfaces.block,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    PrismSwitchRow(
                        title = strings.autoUpdateTitle,
                        checked = inputAutoUpdate,
                        onCheckedChange = { inputAutoUpdate = it },
                    )
                    AnimatedVisibility(visible = inputAutoUpdate) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PrismHairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                addIntervalPresets.forEach { preset ->
                                    val selected = inputAutoUpdateHoursText.trim().toIntOrNull() == preset
                                    val label = if (preset >= 24 && preset % 24 == 0) "${preset / 24}d" else "${preset}h"
                                    Surface(
                                        shape = CircleShape,
                                        color = if (selected) MaterialTheme.colorScheme.primary else surfaces.card,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .clickable { inputAutoUpdateHoursText = preset.toString() },
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                            PrismTextField(
                                value = inputAutoUpdateHoursText,
                                onValueChange = { raw ->
                                    inputAutoUpdateHoursText = raw.filter { it.isDigit() }.take(3)
                                },
                                label = strings.autoUpdateIntervalLabel,
                                placeholder = strings.autoUpdateIntervalHint,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            )
                        }
                    }
                }
            }
        }
    } else if (dialogMode == "raw" && policyGroupsEnabled) {
        PrismDialog(
            title = if (isEnglish) "Import Full Config" else "导入完整配置 (YAML / JSON)",
            onDismiss = { dialogMode = null },
            confirmText = strings.createBtn,
            cancelText = strings.cancel,
            confirmEnabled = inputUrl.isNotBlank(),
            onConfirm = {
                onImportRawConfig(inputName, inputUrl, inputImportMode)
                dialogMode = null
            },
        ) {
            PrismTextField(
                value = inputName,
                onValueChange = { inputName = it },
                label = strings.nameLabel,
                placeholder = if (isEnglish) "Optional profile name" else "可选配置名称",
            )
            Spacer(Modifier.height(12.dp))
            PrismTextField(
                value = inputUrl,
                onValueChange = { inputUrl = it },
                label = if (isEnglish) "Mihomo YAML / sing-box JSON" else "Mihomo YAML 或 sing-box JSON",
                placeholder = "proxies: ...\nproxy-groups: ...\nrules: ...",
                singleLine = false,
                minLines = 4,
                maxLines = 8,
            )
            Spacer(Modifier.height(12.dp))
            ImportModeSelector(
                mode = inputImportMode,
                isEnglish = isEnglish,
                onChange = { inputImportMode = it },
            )
        }
    } else if (dialogMode == "group") {
        PrismDialog(
            title = strings.newLocalGroupTitle,
            onDismiss = { dialogMode = null },
            confirmText = strings.createBtn,
            cancelText = strings.cancel,
            onConfirm = {
                onAddManualGroup(inputName)
                dialogMode = null
            },
        ) {
            PrismTextField(
                value = inputName,
                onValueChange = { inputName = it },
                label = strings.nameLabel,
                placeholder = strings.nameLabel,
            )
        }
    }

    editingGroup?.let { group ->
        EditProfileGroupSheet(
            group = group,
            routingProfiles = routingProfiles,
            policyGroupsEnabled = policyGroupsEnabled,
            isEnglish = isEnglish,
            onSave = { name, url, ua, autoUpdate, intervalHours, mode, routingProfileId ->
                onEditGroup(group, name, url, ua, autoUpdate, intervalHours, mode, routingProfileId)
                editingGroup = null
            },
            onDismiss = { editingGroup = null },
        )
    }
}

@Composable
private fun ImportModeSelector(
    mode: String,
    isEnglish: Boolean,
    onChange: (String) -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (isEnglish) "Import Mode" else "导入模式",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                "NODES_ONLY" to (if (isEnglish) "Nodes Only" else "仅导入节点"),
                "FULL_CONFIG" to (if (isEnglish) "Full Config" else "完整配置 (组+规则)"),
            ).forEach { (value, label) ->
                val selected = mode.equals(value, ignoreCase = true)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) primary.copy(alpha = if (surfaces.isDark) 0.24f else 0.14f) else surfaces.block,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .prismPressable(scaleDown = 0.96f) { onChange(value) },
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileTrafficBar(
    hasQuota: Boolean,
    ratio: Float,
    active: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    val animatedRatio = animateFloatAsState(
        targetValue = ratio.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 320),
        label = "profileTrafficRatio",
    )
    val trackColor = if (surfaces.isDark) {
        surfaces.inset
    } else {
        if (active) Color(0xFFF0F2F6) else Color(0xFFECEEF3)
    }
    val inactiveFillColor = if (surfaces.isDark) {
        Color(0xFF6E6E73)
    } else {
        Color(0xFF8E929E)
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(7.dp),
    ) {
        val radius = size.height / 2f
        val corner = CornerRadius(radius, radius)
        // Base clean rounded-capsule track
        drawRoundRect(
            color = trackColor,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = corner,
        )
        if (hasQuota) {
            val r = animatedRatio.value
            if (r > 0.001f) {
                val fillWidth = (size.width * r).coerceAtLeast(size.height)
                drawRoundRect(
                    color = if (active) accentColor else inactiveFillColor,
                    topLeft = Offset.Zero,
                    size = Size(fillWidth.coerceAtMost(size.width), size.height),
                    cornerRadius = corner,
                )
            }
        } else if (active) {
            // Active unlimited plan: silk-aurora gradient ribbon in primary accent
            val baseTint = accentColor.copy(alpha = if (surfaces.isDark) 0.16f else 0.11f)
            drawRoundRect(
                color = baseTint,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = corner,
            )
            val auroraBrush = Brush.horizontalGradient(
                0.00f to accentColor.copy(alpha = if (surfaces.isDark) 0.14f else 0.12f),
                0.28f to accentColor.copy(alpha = if (surfaces.isDark) 0.56f else 0.48f),
                0.50f to accentColor.copy(alpha = if (surfaces.isDark) 0.88f else 0.78f),
                0.72f to accentColor.copy(alpha = if (surfaces.isDark) 0.56f else 0.48f),
                1.00f to accentColor.copy(alpha = if (surfaces.isDark) 0.14f else 0.12f),
            )
            drawRoundRect(
                brush = auroraBrush,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = corner,
            )
        } else {
            // Inactive unlimited plan: refined grayscale tonal ribbon (zero blue)
            val monoBrush = if (surfaces.isDark) {
                Brush.horizontalGradient(
                    0.00f to Color(0xFF3A3A3C),
                    0.28f to Color(0xFF5C5C60),
                    0.50f to Color(0xFF7A7A80),
                    0.72f to Color(0xFF5C5C60),
                    1.00f to Color(0xFF3A3A3C),
                )
            } else {
                Brush.horizontalGradient(
                    0.00f to Color(0xFFDCE0E8),
                    0.28f to Color(0xFFAAB0BC),
                    0.50f to Color(0xFF8C919E),
                    0.72f to Color(0xFFAAB0BC),
                    1.00f to Color(0xFFDCE0E8),
                )
            }
            drawRoundRect(
                brush = monoBrush,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = corner,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManageAndReorderProfilesSheet(
    groups: List<ProxyGroupEntity>,
    nodeCountByGroup: Map<Long, Int>,
    onReorder: (List<Long>) -> Unit,
    onDeleteGroups: (List<ProxyGroupEntity>) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val haptic = LocalHapticFeedback.current
    // Starts cleanly at half-height (PartiallyExpanded) and smoothly drags all the way up to Expanded like FlClash
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    val orderedGroups = remember { mutableStateListOf<ProxyGroupEntity>().apply { addAll(groups) } }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var orderChanged by remember { mutableStateOf(false) }

    // Keep local list synced if groups change externally (e.g. after batch delete)
    LaunchedEffect(groups) {
        val byId = groups.associateBy { it.id }
        val kept = orderedGroups.mapNotNull { byId[it.id] }
        val existingIds = kept.mapTo(HashSet()) { it.id }
        val added = groups.filter { !existingIds.contains(it.id) }
        orderedGroups.clear()
        orderedGroups.addAll(kept)
        orderedGroups.addAll(added)
        selectedIds = selectedIds.intersect(byId.keys)
        if (orderedGroups.isEmpty()) {
            onDismiss()
        }
    }

    var draggedId by remember { mutableStateOf<Long?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val itemHeights = remember { mutableStateMapOf<Long, Float>() }

    val allSelected = orderedGroups.isNotEmpty() && selectedIds.size == orderedGroups.size
    val deleteEnabled = selectedIds.isNotEmpty()
    val destructiveTint = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFFF3B30)

    fun commitOrderAndDismiss() {
        if (orderChanged) {
            onReorder(orderedGroups.map { it.id })
        }
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = { commitOrderAndDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = surfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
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
                .fillMaxHeight(0.90f)
                .navigationBarsPadding(),
        ) {
            // Sheet Top Bar: Title + clean Delete Icon + Done Check Icon
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = strings.manageAndSortTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        enabled = deleteEnabled,
                        onClick = {
                            val targets = orderedGroups.filter { selectedIds.contains(it.id) }
                            if (targets.isNotEmpty()) {
                                onDeleteGroups(targets)
                                selectedIds = emptySet()
                            }
                        },
                    ) {
                        HacIcon(
                            glyph = HacGlyph.Delete,
                            size = 20.dp,
                            tint = if (deleteEnabled) destructiveTint else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f),
                        )
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .prismPressable(scaleDown = 0.85f) { commitOrderAndDismiss() },
                    ) {
                        HacIcon(
                            glyph = HacGlyph.Check,
                            size = 20.dp,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            // System-style Select All bar: Checkbox + "全选" label (no clunky button)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        selectedIds = if (allSelected) {
                            emptySet()
                        } else {
                            orderedGroups.mapTo(HashSet()) { it.id }
                        }
                    }
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PrismCheckbox(
                        checked = allSelected,
                        onCheckedChange = { checked ->
                            selectedIds = if (checked) orderedGroups.mapTo(HashSet()) { it.id } else emptySet()
                        },
                    )
                    Text(
                        text = strings.selectAll,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (selectedIds.isNotEmpty()) {
                    Text(
                        text = strings.selectedCountLabel(selectedIds.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            PrismHairlineDivider(startIndent = 20.dp, endIndent = 20.dp)

            // Reorderable + Checkable Profile List (expands cleanly as user pulls sheet up)
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(orderedGroups, key = { it.id }) { group ->
                    val isChecked = selectedIds.contains(group.id)
                    val isDragging = draggedId == group.id
                    val isSub = group.groupType == GroupType.SUBSCRIPTION
                    val count = nodeCountByGroup[group.id] ?: 0
                    val rowShape = RoundedCornerShape(16.dp)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .zIndex(if (isDragging) 2f else 0f)
                            .onGloballyPositioned { coords ->
                                itemHeights[group.id] = coords.size.height.toFloat()
                            }
                            .graphicsLayer {
                                if (isDragging) {
                                    translationY = dragOffsetY
                                    scaleX = 1.02f
                                    scaleY = 1.02f
                                    shadowElevation = 18f
                                }
                            }
                            .clip(rowShape)
                            .background(if (isDragging) surfaces.block else Color.Transparent)
                            .clickable {
                                selectedIds = if (isChecked) selectedIds - group.id else selectedIds + group.id
                            }
                            .padding(start = 8.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PrismCheckbox(
                            checked = isChecked,
                            onCheckedChange = { checked ->
                                selectedIds = if (checked) selectedIds + group.id else selectedIds - group.id
                            },
                        )
                        Spacer(Modifier.width(12.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = surfaces.block,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                HacIcon(
                                    glyph = if (isSub) HacGlyph.Cloud else HacGlyph.Folder,
                                    size = 17.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.width(11.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            FlagSafeText(
                                text = group.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = strings.nodesCount(count),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = surfaces.block,
                                ) {
                                    Text(
                                        text = if (isSub) strings.subscriptionTag else strings.localGroupTag,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }

                        // Dedicated drag handle for smooth live vertical reordering
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .pointerInput(group.id) {
                                    detectDragGestures(
                                        onDragStart = {
                                            draggedId = group.id
                                            dragOffsetY = 0f
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDragEnd = {
                                            draggedId = null
                                            dragOffsetY = 0f
                                            if (orderChanged) {
                                                onReorder(orderedGroups.map { it.id })
                                            }
                                        },
                                        onDragCancel = {
                                            draggedId = null
                                            dragOffsetY = 0f
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            dragOffsetY += dragAmount.y
                                            val curIdx = orderedGroups.indexOfFirst { it.id == group.id }
                                            if (curIdx == -1) return@detectDragGestures

                                            if (dragOffsetY > 0f && curIdx < orderedGroups.lastIndex) {
                                                val nextId = orderedGroups[curIdx + 1].id
                                                val step = (itemHeights[nextId] ?: 140f)
                                                if (dragOffsetY > step * 0.55f) {
                                                    val item = orderedGroups.removeAt(curIdx)
                                                    orderedGroups.add(curIdx + 1, item)
                                                    dragOffsetY -= step
                                                    orderChanged = true
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                            } else if (dragOffsetY < 0f && curIdx > 0) {
                                                val prevId = orderedGroups[curIdx - 1].id
                                                val step = (itemHeights[prevId] ?: 140f)
                                                if (dragOffsetY < -step * 0.55f) {
                                                    val item = orderedGroups.removeAt(curIdx)
                                                    orderedGroups.add(curIdx - 1, item)
                                                    dragOffsetY += step
                                                    orderChanged = true
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                            }
                                        },
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            HacIcon(
                                glyph = HacGlyph.DragHandle,
                                size = 19.dp,
                                tint = if (isDragging) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditProfileGroupSheet(
    group: ProxyGroupEntity,
    routingProfiles: List<RoutingProfileEntity> = emptyList(),
    policyGroupsEnabled: Boolean = false,
    isEnglish: Boolean = false,
    onSave: (
        name: String,
        subscriptionUrl: String,
        userAgent: String,
        autoUpdate: Boolean,
        autoUpdateIntervalHours: Int,
        importMode: String,
        routingProfileId: String,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val isSub = group.groupType == GroupType.SUBSCRIPTION
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val maxSheetHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.90f)
    val formScrollState = rememberScrollState()

    var name by remember(group.id) { mutableStateOf(group.name) }
    var subUrl by remember(group.id) { mutableStateOf(group.subscriptionUrl) }
    var userAgent by remember(group.id) {
        mutableStateOf(HacBoxRepository.normalizeStoredUserAgent(group.userAgent))
    }
    var autoUpdate by remember(group.id) { mutableStateOf(group.autoUpdate) }
    var intervalHoursText by remember(group.id) {
        mutableStateOf(group.autoUpdateIntervalHours.coerceIn(1, 720).toString())
    }
    var importMode by remember(group.id) {
        mutableStateOf(if (group.importMode.equals("FULL_CONFIG", ignoreCase = true)) "FULL_CONFIG" else "NODES_ONLY")
    }
    var routingProfileId by remember(group.id) { mutableStateOf(group.routingProfileId) }
    var routingMenuOpen by remember { mutableStateOf(false) }
    var importModeMenuOpen by remember { mutableStateOf(false) }
    var uaMenuOpen by remember { mutableStateOf(false) }

    val intervalPresets = remember { listOf(1, 6, 12, 24, 72, 168) }
    val uaPresets = remember(strings.defaultOption) {
        listOf(
            strings.defaultOption to "",
            "Clash Verge" to "clash-verge/v2.0.0",
            "NekoBox" to "NekoBox/Android/1.3.8 (Prefer ClashMeta Format)",
            "sing-box" to "sing-box/1.14.6",
        )
    }
    var customUaMode by remember(group.id) {
        mutableStateOf(userAgent.isNotEmpty() && uaPresets.none { it.second == userAgent })
    }

    val effectiveProfiles = remember(routingProfiles) {
        if (routingProfiles.isEmpty()) {
            listOf(RoutingProfileEntity(RoutingProfileEntity.DEFAULT_ID, "Default", "proxy", 0, 0L))
        } else {
            routingProfiles
        }
    }
    fun rpDisplayName(rp: RoutingProfileEntity): String =
        if (rp.id == RoutingProfileEntity.DEFAULT_ID && rp.name.equals("Default", ignoreCase = true)) {
            strings.routingProfileDefaultName
        } else {
            rp.name
        }
    val selectedRoutingLabel = if (routingProfileId.isBlank()) {
        strings.routingProfileFollowGlobal
    } else {
        effectiveProfiles.firstOrNull { it.id == routingProfileId }?.let(::rpDisplayName)
            ?: strings.routingProfileFollowGlobal
    }

    val parsedHours = intervalHoursText.trim().toIntOrNull()?.coerceIn(1, 720)
        ?: group.autoUpdateIntervalHours.coerceIn(1, 720)
    val canSave = name.trim().isNotEmpty() && (!isSub || subUrl.trim().isNotEmpty())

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
                .heightIn(max = maxSheetHeight)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (isSub) strings.editSubscriptionTitle else strings.editGroupTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .prismPressable(enabled = canSave, scaleDown = 0.85f) {
                            onSave(
                                name.trim(),
                                subUrl.trim(),
                                userAgent.trim(),
                                autoUpdate,
                                parsedHours,
                                importMode,
                                routingProfileId,
                            )
                        },
                ) {
                    HacIcon(
                        glyph = HacGlyph.Check,
                        size = 20.dp,
                        tint = if (canSave) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.34f)
                        },
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            PrismHairlineDivider(startIndent = 20.dp, endIndent = 20.dp)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(formScrollState)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Unified Prism grouped identity card matching the settings card below
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = surfaces.block,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        PrismGroupedTextFieldRow(
                            value = name,
                            onValueChange = { name = it },
                            label = strings.nameLabel,
                        )

                        if (isSub) {
                            PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                            PrismGroupedTextFieldRow(
                                value = subUrl,
                                onValueChange = { subUrl = it },
                                label = strings.subUrlLabel,
                                singleLine = false,
                                minLines = 2,
                                maxLines = 4,
                                mono = true,
                            )
                        }
                    }
                }

                // Unified Prism settings card for Routing Profile, Import Mode, Auto-Update, and User-Agent
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = surfaces.block,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        PrismDropdownRow(
                            title = strings.subRoutingProfileLabel,
                            valueText = selectedRoutingLabel,
                            expanded = routingMenuOpen,
                            onExpandedChange = { routingMenuOpen = it },
                            actions = {
                                listOf(
                                    PrismMenuAction(
                                        title = strings.routingProfileFollowGlobal,
                                        selected = routingProfileId.isBlank(),
                                        onClick = { routingProfileId = "" },
                                    ),
                                ) + effectiveProfiles.map { rp ->
                                    PrismMenuAction(
                                        title = rpDisplayName(rp),
                                        selected = routingProfileId == rp.id,
                                        onClick = { routingProfileId = rp.id },
                                    )
                                }
                            },
                        )

                        if (isSub && policyGroupsEnabled) {
                            PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                            PrismDropdownRow(
                                title = if (isEnglish) "Import Mode" else "导入模式",
                                valueText = if (importMode == "FULL_CONFIG") {
                                    if (isEnglish) "Full Config" else "完整配置"
                                } else {
                                    if (isEnglish) "Nodes Only" else "仅节点"
                                },
                                expanded = importModeMenuOpen,
                                onExpandedChange = { importModeMenuOpen = it },
                                actions = {
                                    listOf(
                                        PrismMenuAction(
                                            title = if (isEnglish) "Nodes Only" else "仅节点",
                                            selected = importMode != "FULL_CONFIG",
                                            onClick = { importMode = "NODES_ONLY" },
                                        ),
                                        PrismMenuAction(
                                            title = if (isEnglish) "Full Config" else "完整配置",
                                            selected = importMode == "FULL_CONFIG",
                                            onClick = { importMode = "FULL_CONFIG" },
                                        ),
                                    )
                                },
                            )
                        }

                        if (isSub) {
                            PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                            PrismSwitchRow(
                                title = strings.autoUpdateTitle,
                                checked = autoUpdate,
                                onCheckedChange = { autoUpdate = it },
                            )
                            AnimatedVisibility(visible = autoUpdate) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        intervalPresets.forEach { preset ->
                                            val selected = parsedHours == preset && intervalHoursText.trim().toIntOrNull() == preset
                                            val label = if (preset >= 24 && preset % 24 == 0) "${preset / 24}d" else "${preset}h"
                                            Surface(
                                                shape = CircleShape,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    surfaces.card
                                                },
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .clickable { intervalHoursText = preset.toString() },
                                            ) {
                                                Text(
                                                    text = label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = if (selected) {
                                                        MaterialTheme.colorScheme.onPrimary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface
                                                    },
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                )
                                            }
                                        }
                                    }
                                    PrismTextField(
                                        value = intervalHoursText,
                                        onValueChange = { raw ->
                                            intervalHoursText = raw.filter { it.isDigit() }.take(3)
                                        },
                                        label = strings.autoUpdateIntervalLabel,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    )
                                }
                            }

                            PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                            val uaValueText = when {
                                customUaMode -> if (isEnglish) "Custom" else "自定义"
                                else -> uaPresets.firstOrNull { it.second == userAgent.trim() }?.first
                                    ?: (if (isEnglish) "Custom" else "自定义")
                            }
                            PrismDropdownRow(
                                title = "User-Agent",
                                valueText = uaValueText,
                                expanded = uaMenuOpen,
                                onExpandedChange = { uaMenuOpen = it },
                                actions = {
                                    uaPresets.map { (label, presetVal) ->
                                        PrismMenuAction(
                                            title = label,
                                            selected = !customUaMode && userAgent.trim() == presetVal,
                                            onClick = {
                                                customUaMode = false
                                                userAgent = presetVal
                                            },
                                        )
                                    } + PrismMenuAction(
                                        title = if (isEnglish) "Custom" else "自定义",
                                        selected = customUaMode,
                                        onClick = { customUaMode = true },
                                    )
                                },
                            )
                            AnimatedVisibility(visible = customUaMode) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                ) {
                                    PrismTextField(
                                        value = userAgent,
                                        onValueChange = { userAgent = it },
                                        label = strings.customUserAgentLabel,
                                        mono = true,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(20.dp))
            }
        }
    }
}
