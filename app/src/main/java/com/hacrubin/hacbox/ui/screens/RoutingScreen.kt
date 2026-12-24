package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismBarIconButton
import com.hacrubin.hacbox.ui.components.PrismConfirmDialog
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismSwitch
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.StateFlow

@Composable
fun RoutingScreen(
    rulesFlow: StateFlow<List<RoutingRuleEntity>>,
    routingProfiles: List<RoutingProfileEntity> = emptyList(),
    activeRoutingProfileId: String = RoutingProfileEntity.DEFAULT_ID,
    boundRoutingProfileId: String = "",
    activeOriginGroupId: Long = 0L,
    profiles: List<com.hacrubin.hacbox.data.db.ProxyProfileEntity> = emptyList(),
    stripGroupEmojis: Boolean = true,
    policyGroupsEnabled: Boolean = false,
    isEnglish: Boolean = false,
    onSelectRoutingProfile: (String) -> Unit = {},
    onSaveRoutingProfile: (RoutingProfileEntity, Boolean) -> Unit = { _, _ -> },
    onDuplicateRoutingProfile: (String, String) -> Unit = { _, _ -> },
    onDeleteRoutingProfile: (String) -> Unit = {},
    onToggleRule: (Long, Boolean) -> Unit,
    onAddRule: (String) -> Unit,
    onEditRule: (RoutingRuleEntity) -> Unit,
    onDeleteRule: (RoutingRuleEntity) -> Unit,
    onReorderRules: (List<RoutingRuleEntity>, List<Long>) -> Unit = { _, _ -> },
    onOpenRuleSets: () -> Unit = {},
    onOpenOverrides: () -> Unit = {},
    onUpdateRuleSets: () -> Unit,
    onResetDefaultRules: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val allRules by rulesFlow.collectAsStateWithLifecycle()

    val effectiveProfiles = remember(routingProfiles) {
        if (routingProfiles.isEmpty()) {
            listOf(RoutingProfileEntity(RoutingProfileEntity.DEFAULT_ID, "Default", "proxy", 0, 0L))
        } else {
            routingProfiles
        }
    }
    val boundProfile = remember(effectiveProfiles, boundRoutingProfileId) {
        boundRoutingProfileId.trim().takeIf { it.isNotEmpty() }?.let { bid ->
            effectiveProfiles.firstOrNull { it.id == bid }
        }
    }
    var viewedProfileId by remember(boundProfile?.id) { mutableStateOf<String?>(null) }
    val effectiveDefaultId = boundProfile?.id ?: activeRoutingProfileId
    val currentProfile = remember(effectiveProfiles, viewedProfileId, effectiveDefaultId) {
        val targetId = viewedProfileId ?: effectiveDefaultId
        effectiveProfiles.firstOrNull { it.id == targetId }
            ?: effectiveProfiles.firstOrNull { it.id == RoutingProfileEntity.DEFAULT_ID }
            ?: effectiveProfiles.first()
    }
    val isFullSubOwned = remember(allRules, activeOriginGroupId) {
        activeOriginGroupId > 0L && allRules.any { it.originGroupId == activeOriginGroupId }
    }
    val rules = remember(allRules, activeOriginGroupId, isFullSubOwned, currentProfile.id) {
        if (isFullSubOwned) {
            allRules.filter { it.originGroupId == activeOriginGroupId }
        } else {
            allRules.filter { r ->
                r.originGroupId == 0L &&
                    r.profileId.ifBlank { RoutingProfileEntity.DEFAULT_ID } == currentProfile.id
            }
        }
    }
    val ruleCountByProfile = remember(allRules) {
        allRules.filter { it.originGroupId == 0L }
            .groupingBy { it.profileId.ifBlank { RoutingProfileEntity.DEFAULT_ID } }
            .eachCount()
    }
    val hasNodeOutbound = remember(rules) { rules.any { it.outbound.startsWith("node:") } }
    val profileById = remember(profiles, hasNodeOutbound) {
        if (hasNodeOutbound) profiles.associateBy { it.id } else emptyMap()
    }
    var menuExpanded by remember { mutableStateOf(false) }
    var profileMenuExpanded by remember { mutableStateOf(false) }
    var manageProfilesOpen by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<RoutingProfileEntity?>(null) }
    var pendingDeleteProfile by remember { mutableStateOf<RoutingProfileEntity?>(null) }
    var pendingDeleteRule by remember { mutableStateOf<RoutingRuleEntity?>(null) }
    var reorderMode by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val orderedRules = remember { mutableStateListOf<RoutingRuleEntity>() }
    val latestRules by androidx.compose.runtime.rememberUpdatedState(rules)
    var dragBase by remember { mutableStateOf<List<RoutingRuleEntity>>(emptyList()) }
    var draggedRuleId by remember { mutableStateOf<Long?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var orderDirty by remember { mutableStateOf(false) }
    val rowHeights = remember { mutableStateMapOf<Long, Float>() }

    LaunchedEffect(rules, reorderMode) {
        val sameScope = dragBase.firstOrNull()?.let { original ->
            val first = rules.firstOrNull()
            first != null && first.originGroupId == original.originGroupId &&
                (original.originGroupId > 0L || first.profileId == original.profileId)
        } ?: true
        if (!reorderMode || !sameScope) {
            draggedRuleId = null
            dragOffsetY = 0f
            dragBase = emptyList()
        }
        if (draggedRuleId == null) {
            orderedRules.clear()
            orderedRules.addAll(rules)
            orderDirty = false
        }
    }
    LaunchedEffect(rules.size) {
        if (rules.size < 2 && reorderMode) {
            reorderMode = false
        }
    }

    fun displayProfileName(rp: RoutingProfileEntity): String =
        if (rp.id == RoutingProfileEntity.DEFAULT_ID && rp.name.equals("Default", ignoreCase = true)) {
            strings.routingProfileDefaultName
        } else {
            rp.name
        }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val ruleTopShape = remember { RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) }
    val ruleBottomShape = remember { RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp) }
    val ruleFullShape = remember { RoundedCornerShape(22.dp) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaces.page)
                .hazeSource(state = headerHazeState),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .prismVerticalOverscroll(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 10.dp,
                    bottom = navBarBottom + 32.dp,
                ),
            ) {
            if (!isFullSubOwned) {
                item(key = "routing_profile_switcher") {
                    PrismGroupedCard(modifier = Modifier.padding(bottom = 12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                PrismDropdownRow(
                                    title = if (boundProfile != null) {
                                        if (currentProfile.id == boundProfile.id) {
                                            if (isEnglish) "${strings.routingProfileLabel} (Sub)" else "${strings.routingProfileLabel}（订阅绑定）"
                                        } else {
                                            if (isEnglish) "Active: ${displayProfileName(boundProfile)}" else "生效：${displayProfileName(boundProfile)}"
                                        }
                                    } else {
                                        strings.routingProfileLabel
                                    },
                                    valueText = displayProfileName(currentProfile),
                                    expanded = profileMenuExpanded,
                                    onExpandedChange = { profileMenuExpanded = it },
                                    actions = {
                                        effectiveProfiles.map { rp ->
                                            PrismMenuAction(
                                                title = displayProfileName(rp),
                                                selected = rp.id == currentProfile.id,
                                                onClick = {
                                                    if (boundProfile != null) {
                                                        viewedProfileId = if (rp.id == boundProfile.id) null else rp.id
                                                    } else {
                                                        viewedProfileId = null
                                                        onSelectRoutingProfile(rp.id)
                                                    }
                                                },
                                            )
                                        }
                                    },
                                )
                            }
                            PrismBarIconButton(onClick = { manageProfilesOpen = true }) {
                                HacIcon(
                                    glyph = HacGlyph.Tune,
                                    size = 18.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            if (reorderMode && orderedRules.size > 1) {
                item(key = "reorder_hint") {
                    Text(
                        text = strings.routingReorderHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 10.dp),
                    )
                }
            }
            val displayRules = if (reorderMode) orderedRules else rules
            if (displayRules.isNotEmpty() && !reorderMode) {
                // Virtualized LazyColumn items for normal viewing so 500-rule subscriptions open at 120fps.
                itemsIndexed(
                    items = displayRules,
                    key = { _, rule -> "rule:${rule.id}" },
                    contentType = { _, _ -> "routing_rule" },
                ) { idx, rule ->
                    val shape = when {
                        displayRules.size <= 1 -> ruleFullShape
                        idx == 0 -> ruleTopShape
                        idx == displayRules.lastIndex -> ruleBottomShape
                        else -> RectangleShape
                    }
                    val actionColor = when (rule.outbound.lowercase()) {
                        "direct" -> MaterialTheme.colorScheme.onSurfaceVariant
                        "block" -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
                        else -> primary
                    }
                    val actionText = when {
                        rule.outbound.equals("direct", ignoreCase = true) -> strings.outboundDirectLabel
                        rule.outbound.equals("block", ignoreCase = true) -> strings.outboundBlockLabel
                        rule.outbound.equals("proxy", ignoreCase = true) -> strings.outboundProxyLabel
                        rule.outbound.equals("tailscale", ignoreCase = true) -> strings.tailscaleOutboundLabel
                        rule.outbound.startsWith("pg:") -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(
                            rule.outbound.removePrefix("pg:"),
                            stripGroupEmojis,
                        )
                        rule.outbound.startsWith("node:") -> {
                            val pid = rule.outbound.removePrefix("node:").toLongOrNull()
                            pid?.let { profileById[it]?.name }
                                ?.let { com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(it, stripGroupEmojis) }
                                ?: "已失效节点"
                        }
                        else -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(rule.outbound, stripGroupEmojis)
                    }
                    val summary = remember(rule) {
                        buildList {
                            if (rule.ruleSets.isNotBlank()) add("ruleset: ${rule.ruleSets}")
                            if (rule.domainSuffixes.isNotBlank()) add("suffix: ${rule.domainSuffixes}")
                            if (rule.domains.isNotBlank()) add("domain: ${rule.domains}")
                            if (rule.domainKeywords.isNotBlank()) add("keyword: ${rule.domainKeywords}")
                            if (rule.ipCidrs.isNotBlank()) add("cidr: ${rule.ipCidrs}")
                            if (rule.ports.isNotBlank()) add("port: ${rule.ports}")
                            if (rule.network.isNotBlank()) add("net: ${rule.network}")
                            if (rule.packages.isNotBlank()) add("pkg: ${rule.packages}")
                        }.joinToString(", ")
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(surfaces.card, shape),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .prismRowClickable { onEditRule(rule) }
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = strings.presetRuleDisplayName(rule.name),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (rule.enabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = actionText,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = if (rule.enabled) actionColor else actionColor.copy(alpha = 0.55f),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                if (summary.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = summary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PrismBarIconButton(onClick = { pendingDeleteRule = rule }) {
                                    HacIcon(
                                        glyph = HacGlyph.Delete,
                                        size = 18.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                    )
                                }
                                PrismSwitch(
                                    checked = rule.enabled,
                                    onCheckedChange = { onToggleRule(rule.id, it) },
                                )
                            }
                        }
                        if (idx < displayRules.lastIndex) {
                            PrismHairlineDivider()
                        }
                    }
                }
            } else if (displayRules.isNotEmpty()) {
                item {
                    PrismGroupedCard {
                    displayRules.forEachIndexed { idx, rule ->
                        key(rule.id) {
                        val isDragging = draggedRuleId == rule.id
                        val actionColor = when (rule.outbound.lowercase()) {
                            "direct" -> MaterialTheme.colorScheme.onSurfaceVariant
                            "block" -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
                            else -> primary
                        }
                        val actionText = when {
                            rule.outbound.equals("direct", ignoreCase = true) -> strings.outboundDirectLabel
                            rule.outbound.equals("block", ignoreCase = true) -> strings.outboundBlockLabel
                            rule.outbound.equals("proxy", ignoreCase = true) -> strings.outboundProxyLabel
                            rule.outbound.equals("tailscale", ignoreCase = true) -> strings.tailscaleOutboundLabel
                            rule.outbound.startsWith("pg:") -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(
                                rule.outbound.removePrefix("pg:"),
                                stripGroupEmojis,
                            )
                            rule.outbound.startsWith("node:") -> {
                                val pid = rule.outbound.removePrefix("node:").toLongOrNull()
                                pid?.let { profileById[it]?.name }
                                    ?.let { com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(it, stripGroupEmojis) }
                                    ?: "已失效节点"
                            }
                            else -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(rule.outbound, stripGroupEmojis)
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer {
                                    if (isDragging) {
                                        translationY = dragOffsetY
                                        alpha = 0.94f
                                    }
                                }
                                .onGloballyPositioned { coords ->
                                    rowHeights[rule.id] = coords.size.height.toFloat().coerceAtLeast(1f)
                                }
                                .then(
                                    if (!reorderMode) {
                                        Modifier.prismRowClickable { onEditRule(rule) }
                                    } else {
                                        Modifier
                                    },
                                )
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = strings.presetRuleDisplayName(rule.name),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (rule.enabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = actionText,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = if (rule.enabled) actionColor else actionColor.copy(alpha = 0.55f),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                val summary = buildList {
                                    if (rule.ruleSets.isNotBlank()) add("ruleset: ${rule.ruleSets}")
                                    if (rule.domainSuffixes.isNotBlank()) add("suffix: ${rule.domainSuffixes}")
                                    if (rule.domains.isNotBlank()) add("domain: ${rule.domains}")
                                    if (rule.domainKeywords.isNotBlank()) add("keyword: ${rule.domainKeywords}")
                                    if (rule.ipCidrs.isNotBlank()) add("cidr: ${rule.ipCidrs}")
                                    if (rule.ports.isNotBlank()) add("port: ${rule.ports}")
                                    if (rule.network.isNotBlank()) add("net: ${rule.network}")
                                    if (rule.packages.isNotBlank()) add("pkg: ${rule.packages}")
                                }.joinToString(", ")
                                if (summary.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = summary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Spacer(Modifier.width(8.dp))
                            if (reorderMode) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .pointerInput(rule.id) {
                                            detectDragGestures(
                                                onDragStart = {
                                                    dragBase = orderedRules.toList()
                                                    draggedRuleId = rule.id
                                                    dragOffsetY = 0f
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                },
                                                onDragEnd = {
                                                    draggedRuleId = null
                                                    dragOffsetY = 0f
                                                    val moved = orderedRules.map { it.id }
                                                    if (latestRules != dragBase) {
                                                        orderedRules.clear()
                                                        orderedRules.addAll(latestRules)
                                                    }
                                                    if (orderDirty && dragBase.isNotEmpty()) onReorderRules(dragBase, moved)
                                                    orderDirty = false
                                                    dragBase = emptyList()
                                                },
                                                onDragCancel = {
                                                    draggedRuleId = null
                                                    dragOffsetY = 0f
                                                    orderDirty = false
                                                    dragBase = emptyList()
                                                    orderedRules.clear()
                                                    orderedRules.addAll(latestRules)
                                                },
                                                onDrag = { change, dragAmount ->
                                                    if (draggedRuleId != rule.id) return@detectDragGestures
                                                    change.consume()
                                                    dragOffsetY += dragAmount.y
                                                    val curIdx = orderedRules.indexOfFirst { it.id == rule.id }
                                                    if (curIdx == -1) return@detectDragGestures

                                                    if (dragOffsetY > 0f && curIdx < orderedRules.lastIndex) {
                                                        val nextId = orderedRules[curIdx + 1].id
                                                        val step = rowHeights[nextId] ?: 140f
                                                        if (dragOffsetY > step * 0.55f) {
                                                            val moved = orderedRules.removeAt(curIdx)
                                                            orderedRules.add(curIdx + 1, moved)
                                                            dragOffsetY -= step
                                                            orderDirty = true
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                    } else if (dragOffsetY < 0f && curIdx > 0) {
                                                        val prevId = orderedRules[curIdx - 1].id
                                                        val step = rowHeights[prevId] ?: 140f
                                                        if (dragOffsetY < -step * 0.55f) {
                                                            val moved = orderedRules.removeAt(curIdx)
                                                            orderedRules.add(curIdx - 1, moved)
                                                            dragOffsetY += step
                                                            orderDirty = true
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
                                        tint = if (isDragging) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    )
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    PrismBarIconButton(onClick = { pendingDeleteRule = rule }) {
                                        HacIcon(
                                            glyph = HacGlyph.Delete,
                                            size = 18.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                        )
                                    }
                                    PrismSwitch(
                                        checked = rule.enabled,
                                        onCheckedChange = { onToggleRule(rule.id, it) },
                                    )
                                }
                            }
                        }

                        if (idx < displayRules.lastIndex) {
                            PrismHairlineDivider()
                        }
                        }
                    }
                }
                }
            }
        }
        }

        PrismSecondaryHeader(
            title = strings.routingRulesPageTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                if (rules.size > 1) {
                    PrismTopIconButton(
                        glyph = if (reorderMode) HacGlyph.Check else HacGlyph.Sort,
                        contentDescription = if (reorderMode) strings.routingReorderDone else strings.routingReorderTitle,
                        tint = if (reorderMode) primary else MaterialTheme.colorScheme.onSurface,
                        highlighted = reorderMode,
                        onClick = { reorderMode = !reorderMode },
                    )
                }
                if (!reorderMode) {
                    PrismTopIconButton(
                        glyph = HacGlyph.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        onClick = { onAddRule(currentProfile.id) },
                    )
                    Box {
                        PrismTopIconButton(
                            glyph = HacGlyph.More,
                            contentDescription = null,
                            highlighted = menuExpanded,
                            onClick = { menuExpanded = true },
                        )
                    if (menuExpanded) {
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { menuExpanded = false },
                            offset = IntOffset(-8, 120),
                            minWidth = 172.dp,
                            maxWidth = 236.dp,
                            actions = buildList {
                                add(
                                    PrismMenuAction(
                                        title = strings.ruleSetsManagerTitle,
                                        glyph = HacGlyph.RuleSets,
                                        onClick = onOpenRuleSets,
                                    ),
                                )
                                if (policyGroupsEnabled) {
                                    add(
                                        PrismMenuAction(
                                            title = if (isEnglish) "Overrides" else "配置覆写",
                                            glyph = HacGlyph.Tune,
                                            onClick = onOpenOverrides,
                                        ),
                                    )
                                }
                                add(
                                    PrismMenuAction(
                                        title = strings.updateRuleSets,
                                        glyph = HacGlyph.Sync,
                                        onClick = onUpdateRuleSets,
                                    ),
                                )
                                if (!isFullSubOwned) {
                                    add(
                                        PrismMenuAction(
                                            title = strings.resetDefaultRules,
                                            glyph = HacGlyph.Reset,
                                            onClick = { onResetDefaultRules(currentProfile.id) },
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
                }
            },
        )
    }

    pendingDeleteRule?.let { target ->
        val targetColor = when (target.outbound.lowercase()) {
            "direct" -> MaterialTheme.colorScheme.onSurfaceVariant
            "block" -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
            else -> primary
        }
        val targetActionText = when {
            target.outbound.equals("direct", ignoreCase = true) -> strings.outboundDirectLabel
            target.outbound.equals("block", ignoreCase = true) -> strings.outboundBlockLabel
            target.outbound.equals("proxy", ignoreCase = true) -> strings.outboundProxyLabel
            target.outbound.equals("tailscale", ignoreCase = true) -> strings.tailscaleOutboundLabel
            target.outbound.startsWith("pg:") -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(
                target.outbound.removePrefix("pg:"),
                stripGroupEmojis,
            )
            target.outbound.startsWith("node:") -> {
                val pid = target.outbound.removePrefix("node:").toLongOrNull()
                pid?.let { profileById[it]?.name }
                    ?.let { com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(it, stripGroupEmojis) }
                    ?: if (isEnglish) "Missing node" else "已失效节点"
            }
            else -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(target.outbound, stripGroupEmojis)
        }
        val targetSummary = buildList {
            if (target.ruleSets.isNotBlank()) add("ruleset: ${target.ruleSets}")
            if (target.domainSuffixes.isNotBlank()) add("suffix: ${target.domainSuffixes}")
            if (target.domains.isNotBlank()) add("domain: ${target.domains}")
            if (target.domainKeywords.isNotBlank()) add("keyword: ${target.domainKeywords}")
            if (target.ipCidrs.isNotBlank()) add("cidr: ${target.ipCidrs}")
            if (target.ports.isNotBlank()) add("port: ${target.ports}")
            if (target.network.isNotBlank()) add("net: ${target.network}")
            if (target.packages.isNotBlank()) add("pkg: ${target.packages}")
        }.joinToString(", ")

        PrismConfirmDialog(
            title = strings.deleteRuleConfirmTitle,
            glyph = HacGlyph.Delete,
            confirmText = strings.delete,
            cancelText = strings.cancel,
            destructive = true,
            hint = strings.deleteRuleConfirmHint,
            onDismiss = { pendingDeleteRule = null },
            onConfirm = {
                onDeleteRule(target)
                pendingDeleteRule = null
            },
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = surfaces.block,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.presetRuleDisplayName(target.name),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = targetActionText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = targetColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    if (targetSummary.isNotBlank()) {
                        Spacer(Modifier.height(5.dp))
                        Text(
                            text = targetSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (manageProfilesOpen) {
        PrismDialog(
            title = strings.routingProfileManageTitle,
            onDismiss = { manageProfilesOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CLOSE,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (boundProfile != null) {
                    Text(
                        text = if (isEnglish) {
                            "Tap a profile to set the global default for unbound subscriptions. Subscription binding is configured in Profiles."
                        } else {
                            "点击方案可更改未绑定订阅的全局默认方案；当前订阅的独立绑定请在订阅编辑中修改。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = surfaces.block,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        effectiveProfiles.forEachIndexed { idx, rp ->
                            val isGlobalActive = rp.id == activeRoutingProfileId
                            val isBoundHere = boundProfile?.id == rp.id
                            val isHighlighted = isGlobalActive || isBoundHere
                            val isDefault = rp.id == RoutingProfileEntity.DEFAULT_ID
                            val fallbackText = if (rp.defaultOutbound.equals("direct", ignoreCase = true)) {
                                strings.outboundDirectLabel
                            } else {
                                strings.outboundProxyLabel
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .prismRowClickable {
                                        onSelectRoutingProfile(rp.id)
                                        manageProfilesOpen = false
                                    }
                                    .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = displayProfileName(rp),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (isHighlighted) primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (isBoundHere) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = primary.copy(alpha = 0.14f),
                                            ) {
                                                Text(
                                                    text = if (isEnglish) "Sub bound" else "订阅绑定",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                    color = primary,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                        if (isGlobalActive && boundProfile != null) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = primary.copy(alpha = 0.10f),
                                            ) {
                                                Text(
                                                    text = if (isEnglish) "Global" else "全局默认",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                    color = primary,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = surfaces.card,
                                        ) {
                                            Text(
                                                text = fallbackText,
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = strings.routingProfileRuleCount(ruleCountByProfile[rp.id] ?: 0),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    PrismBarIconButton(onClick = { editingProfile = rp }) {
                                        HacIcon(
                                            glyph = HacGlyph.Edit,
                                            size = 16.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    PrismBarIconButton(
                                        onClick = {
                                            onDuplicateRoutingProfile(rp.id, "${displayProfileName(rp)} 2")
                                        },
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.Copy,
                                            size = 16.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (!isDefault) {
                                        PrismBarIconButton(onClick = { pendingDeleteProfile = rp }) {
                                            HacIcon(
                                                glyph = HacGlyph.Delete,
                                                size = 16.dp,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                            if (idx < effectiveProfiles.lastIndex) {
                                PrismHairlineDivider(startIndent = 14.dp, endIndent = 14.dp)
                            }
                        }
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .prismPressable(scaleDown = 0.97f) {
                            editingProfile = RoutingProfileEntity(id = "", name = "", defaultOutbound = "proxy")
                        },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = strings.routingProfileNewTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
            }
        }
    }

    val editTargetProfile = editingProfile
    if (editTargetProfile != null) {
        val isNew = editTargetProfile.id.isBlank()
        var rpName by remember(editTargetProfile.id) {
            mutableStateOf(if (isNew) "" else displayProfileName(editTargetProfile))
        }
        var rpFallback by remember(editTargetProfile.id) {
            mutableStateOf(
                if (editTargetProfile.defaultOutbound.equals("direct", ignoreCase = true)) "direct" else "proxy",
            )
        }
        var seedDefaults by remember(editTargetProfile.id) { mutableStateOf(isNew) }
        PrismDialog(
            title = if (isNew) strings.routingProfileNewTitle else strings.routingProfileEditTitle,
            onDismiss = { editingProfile = null },
            confirmEnabled = rpName.trim().isNotEmpty(),
            onConfirm = {
                onSaveRoutingProfile(
                    editTargetProfile.copy(
                        name = rpName.trim(),
                        defaultOutbound = rpFallback,
                    ),
                    isNew && seedDefaults,
                )
                editingProfile = null
            },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PrismTextField(
                    value = rpName,
                    onValueChange = { rpName = it },
                    label = strings.nameLabel,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = strings.routingProfileDefaultOutbound,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PrismSegmentedControl(
                        options = listOf("proxy", "direct"),
                        selected = rpFallback,
                        labelOf = { if (it == "direct") strings.outboundDirectLabel else strings.outboundProxyLabel },
                        onSelect = { rpFallback = it },
                    )
                }
                if (isNew) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = surfaces.block,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        PrismSwitchRow(
                            title = strings.resetDefaultRules,
                            checked = seedDefaults,
                            onCheckedChange = { seedDefaults = it },
                        )
                    }
                }
            }
        }
    }

    val delProfile = pendingDeleteProfile
    if (delProfile != null) {
        PrismConfirmDialog(
            title = strings.routingProfileDeleteTitle,
            confirmText = strings.delete,
            cancelText = strings.cancel,
            hint = strings.routingProfileDeleteHint,
            onConfirm = {
                if (viewedProfileId == delProfile.id) {
                    viewedProfileId = null
                }
                onDeleteRoutingProfile(delProfile.id)
                pendingDeleteProfile = null
            },
            onDismiss = { pendingDeleteProfile = null },
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = surfaces.block,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    Text(
                        text = displayProfileName(delProfile),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = strings.routingProfileRuleCount(ruleCountByProfile[delProfile.id] ?: 0),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
