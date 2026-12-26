package com.hacrubin.hacbox.ui.screens

import com.hacrubin.hacbox.data.repo.PolicyRuleEdit
import com.hacrubin.hacbox.data.repo.boundToPolicy
import com.hacrubin.hacbox.data.repo.canonicalPolicyMembers
import com.hacrubin.hacbox.data.repo.policyRuleEdits
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

private const val POLICY_DEFAULT_INFO_EXCLUDE_REGEX =
    "(?i)剩余|流量|到期|过期|重置|官网|网址|订阅|通知|公告|客服|群组|expire|traffic|reset"

internal fun policySourceMode(initial: PolicyGroupDto): String = when {
    initial.sourceGroupIds.any { it > 0L } -> "subs"
    -1L in initial.sourceGroupIds -> "active"
    !initial.includeAllNodes -> "manual"
    initial.id == 0L -> if (initial.type == "urltest" || initial.type == "fallback") "active" else "manual"
    else -> "all"
}

internal fun policySources(
    mode: String,
    ids: List<Long>,
    initial: PolicyGroupDto,
): Pair<Boolean, List<Long>>? = when (mode) {
    "active" -> {
        val unchanged = initial.id > 0 && initial.sourceGroupIds == listOf(-1L)
        (if (unchanged) initial.includeAllNodes else true) to listOf(-1L)
    }
    "subs" -> ids.filter { it > 0L || it == -1L }.distinct().takeIf { it.isNotEmpty() }?.let {
        val unchanged = initial.id > 0 && it == initial.sourceGroupIds
        (if (unchanged) initial.includeAllNodes else true) to it
    }
    "all" -> true to emptyList()
    else -> false to emptyList()
}

internal fun policyRegexesForSave(
    includeAll: Boolean,
    sourceIds: List<Long>,
    includeRegex: String,
    excludeRegex: String,
): Pair<String, String> =
    if (includeAll || sourceIds.isNotEmpty()) {
        includeRegex.trim() to excludeRegex.trim()
    } else {
        "" to ""
    }

/**
 * Full-page secondary Policy Group editor mirroring [ProfileEditorScreen]:
 * PrismGroupedCard + PrismDropdownRow (zero segmented tab clutter), labeled PrismTextField,
 * direct Routing Rule binding row, collapsed Advanced options, and white-circle primary Check button.
 */
@Composable
fun PolicyGroupEditorScreen(
    initial: PolicyGroupDto,
    settings: AppSettings,
    allPolicyGroups: List<PolicyGroupDto>,
    subscriptionGroups: List<ProxyGroupEntity>,
    allProfiles: List<ProxyProfileEntity>,
    scopedRules: List<RoutingRuleEntity>,
    onSave: (PolicyGroupDto, Map<Long, PolicyRuleEdit>) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val isEnglish = isEnglishLanguage(settings.language)
    val stripEmojis = settings.stripGroupEmojis

    var tag by remember(initial) { mutableStateOf(initial.tag) }
    var type by remember(initial) { mutableStateOf(initial.type.ifBlank { "selector" }) }
    var sourceMode by remember(initial) { mutableStateOf(policySourceMode(initial)) }
    var sourceModeTouched by remember(initial) { mutableStateOf(initial.id != 0L) }
    val selectedSourceIds = remember(initial) {
        mutableStateListOf<Long>().apply { addAll(initial.sourceGroupIds.filter { it > 0L || it == -1L }.distinct()) }
    }
    val selectedMemberRefs = remember(initial) {
        mutableStateListOf<String>().apply { addAll(canonicalPolicyMembers(initial.memberRefs)) }
    }
    val scopedPolicyGroups = remember(allPolicyGroups, initial.originGroupId) {
        allPolicyGroups.filter { it.originGroupId == initial.originGroupId }
    }
    val isPrimaryGroup = remember(initial) {
        val primary = scopedPolicyGroups.firstOrNull() ?: return@remember false
        (initial.id > 0L && primary.id == initial.id) ||
            (initial.tag.isNotBlank() && primary.tag == initial.tag)
    }
    // A Room emission during editing must not turn an unseen binding into an explicit removal.
    val editorRules = remember(initial) { scopedRules }
    val selectedRuleIds = remember(initial) {
        mutableStateListOf<Long>().apply {
            addAll(editorRules.filter { it.outbound.boundToPolicy(initial.tag.trim(), isPrimaryGroup) }.map { it.id })
        }
    }
    var includeRegex by remember(initial) { mutableStateOf(initial.includeRegex) }
    var excludeRegex by remember(initial) {
        mutableStateOf(
            if (initial.id == 0L && initial.excludeRegex.isBlank()) {
                POLICY_DEFAULT_INFO_EXCLUDE_REGEX
            } else {
                initial.excludeRegex
            },
        )
    }
    var url by remember(initial) { mutableStateOf(initial.url) }
    var intervalSec by remember(initial) { mutableStateOf((if (initial.intervalSec > 0) initial.intervalSec else 600).toString()) }
    var toleranceMs by remember(initial) { mutableStateOf((if (initial.toleranceMs > 0) initial.toleranceMs else 50).toString()) }
    var idleTimeoutSec by remember(initial) { mutableStateOf((if (initial.idleTimeoutSec > 0) initial.idleTimeoutSec else 1800).toString()) }
    var interruptExist by remember(initial) { mutableStateOf(initial.interruptExistConnections) }

    var typeMenuOpen by remember { mutableStateOf(false) }
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var subsPickerOpen by remember { mutableStateOf(false) }
    var outboundsPickerOpen by remember { mutableStateOf(false) }
    var rulesPickerOpen by remember { mutableStateOf(false) }
    var nodePickerOpen by remember { mutableStateOf(false) }
    var nodeFilter by remember { mutableStateOf("") }
    var advancedOpen by remember { mutableStateOf(false) }

    val otherGroups = remember(scopedPolicyGroups, initial.id, initial.tag) {
        scopedPolicyGroups.filter { it.id != initial.id && it.tag != initial.tag }
    }
    val extraOutboundOptions = remember(otherGroups, isEnglish, stripEmojis) {
        listOf(
            "direct" to (if (isEnglish) "Direct" else "直连"),
            "block" to (if (isEnglish) "Reject" else "拦截"),
        ) + otherGroups.map { "pg:${it.tag}" to stripLeadingGroupEmoji(it.tag, stripEmojis) }
    }
    val selectableProfiles = remember(allProfiles) {
        allProfiles.filter { it.protocolEnum != ProxyProtocol.CUSTOM }
    }
    val pinnedNodeCount = selectedMemberRefs.count { it.startsWith("node:") }
    val selectedExtraLabels = extraOutboundOptions
        .filter { (ref, _) -> ref in selectedMemberRefs }
        .map { it.second }
    val manualMembersMissing = sourceMode == "manual" && selectedMemberRefs.isEmpty()
    val canSave = tag.trim().isNotEmpty() && !manualMembersMissing &&
        (sourceMode != "subs" || selectedSourceIds.isNotEmpty())
    val advChevronRot by animateFloatAsState(
        targetValue = if (advancedOpen) 180f else 0f,
        animationSpec = PrismMotion.PressSpring,
        label = "pgAdvChevron",
    )

    fun toggleRef(ref: String) {
        if (ref in selectedMemberRefs) selectedMemberRefs.remove(ref) else selectedMemberRefs.add(ref)
        sourceModeTouched = true
    }

    fun typeDisplayLabel(t: String): String = when (t) {
        "urltest" -> if (isEnglish) "Auto (URLTest)" else "自动测速"
        "fallback" -> if (isEnglish) "Fallback" else "故障转移"
        else -> if (isEnglish) "Manual" else "手动选择"
    }

    val effectiveActiveGroupId = remember(
        initial.originGroupId,
        settings.selectedProfileId,
        settings.selectedGroupId,
        allProfiles,
    ) {
        initial.originGroupId.takeIf { it > 0L }
            ?: allProfiles.firstOrNull { it.id == settings.selectedProfileId }?.groupId
            ?: settings.selectedGroupId
    }

    fun sourceNodeCount(m: String): Int = when (m) {
        "manual" -> pinnedNodeCount
        "all" -> selectableProfiles.size
        "subs" -> {
            val targetIds = selectedSourceIds.mapTo(mutableSetOf()) { if (it == -1L) effectiveActiveGroupId else it }
            selectableProfiles.count { it.groupId in targetIds }
        }
        else -> {
            selectableProfiles.count { it.groupId == effectiveActiveGroupId }
        }
    }

    fun sourceDisplayLabel(m: String): String {
        val base = when (m) {
            "subs" -> if (isEnglish) "Selected Subs" else "指定订阅"
            "all" -> if (isEnglish) "All Subs" else "全部订阅"
            "manual" -> if (isEnglish) "Manual Nodes" else "手动节点"
            else -> if (isEnglish) "Active Sub" else "当前订阅"
        }
        val count = sourceNodeCount(m)
        return when {
            m == "manual" && count == 0 -> base
            isEnglish -> "$base · $count"
            else -> "$base · $count 个"
        }
    }

    fun submit() {
        val cleanTag = tag.trim()
        if (cleanTag.isEmpty() || (sourceMode == "manual" && selectedMemberRefs.isEmpty())) return
        val (finalIncludeAll, finalSourceIds) = policySources(sourceMode, selectedSourceIds, initial) ?: return
        val (finalIncludeRegex, finalExcludeRegex) = policyRegexesForSave(
            finalIncludeAll,
            finalSourceIds,
            includeRegex,
            excludeRegex,
        )
        HacHaptics.actionConfirm(view)
        onSave(
            initial.copy(
                tag = cleanTag,
                type = type,
                memberRefs = selectedMemberRefs.toList(),
                sourceGroupIds = finalSourceIds,
                includeAllNodes = finalIncludeAll,
                includeRegex = finalIncludeRegex,
                excludeRegex = finalExcludeRegex,
                url = url.trim(),
                intervalSec = (intervalSec.toIntOrNull() ?: 600).coerceAtLeast(30),
                toleranceMs = (toleranceMs.toIntOrNull() ?: 50).coerceAtLeast(0),
                idleTimeoutSec = (idleTimeoutSec.toIntOrNull() ?: 1800).coerceAtLeast(60),
                interruptExistConnections = interruptExist,
            ),
            policyRuleEdits(editorRules, initial.tag.trim(), isPrimaryGroup, selectedRuleIds.toSet()),
        )
    }

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }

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
                    bottom = navBarBottom + 40.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 1. Primary type & source dropdowns (matching ProfileEditorScreen top card)
                item(key = "mode_and_source") {
                    PrismGroupedCard {
                        PrismDropdownRow(
                            title = if (isEnglish) "Group Type" else "策略类型",
                            valueText = typeDisplayLabel(type),
                            expanded = typeMenuOpen,
                            onExpandedChange = { typeMenuOpen = it },
                            actions = {
                                listOf("selector", "urltest", "fallback").map { key ->
                                    PrismMenuAction(
                                        title = typeDisplayLabel(key),
                                        selected = type == key,
                                        onClick = {
                                            type = key
                                            if (!sourceModeTouched) {
                                                if (key == "selector") {
                                                    sourceMode = "manual"
                                                } else if (initial.originGroupId > 0L) {
                                                    sourceMode = "subs"
                                                    if (initial.originGroupId !in selectedSourceIds) {
                                                        selectedSourceIds.clear()
                                                        selectedSourceIds.add(initial.originGroupId)
                                                    }
                                                } else {
                                                    sourceMode = "active"
                                                }
                                            }
                                        },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = if (isEnglish) "Node Source" else "节点来源",
                            valueText = sourceDisplayLabel(sourceMode),
                            expanded = sourceMenuOpen,
                            onExpandedChange = { sourceMenuOpen = it },
                            actions = {
                                listOf("active", "subs", "all", "manual").map { key ->
                                    PrismMenuAction(
                                        title = sourceDisplayLabel(key),
                                        selected = sourceMode == key,
                                        onClick = {
                                            if (key == "subs" && sourceMode != key) selectedSourceIds.remove(-1L)
                                            sourceMode = key
                                            sourceModeTouched = true
                                        },
                                    )
                                }
                            },
                        )
                        if (sourceMode == "subs") {
                            PrismHairlineDivider()
                            val chosenNames = buildList {
                                if (-1L in selectedSourceIds) add(if (isEnglish) "Active" else "当前订阅")
                                addAll(subscriptionGroups.filter { it.id in selectedSourceIds }.map { it.name })
                            }
                            PrismSettingRow(
                                title = if (isEnglish) "Subscriptions" else "已选订阅",
                                valueText = when {
                                    chosenNames.isEmpty() -> if (isEnglish) "Select a subscription" else "请选择订阅"
                                    chosenNames.size == 1 -> chosenNames.first()
                                    else -> if (isEnglish) "${chosenNames.size} selected" else "${chosenNames.size} 个"
                                },
                                onClick = { subsPickerOpen = true },
                            )
                        }
                        if (sourceMode == "manual") {
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = if (isEnglish) "Nodes" else "已选节点",
                                valueText = if (pinnedNodeCount > 0) {
                                    if (isEnglish) "$pinnedNodeCount nodes" else "$pinnedNodeCount 个"
                                } else {
                                    if (isEnglish) "None" else "未选"
                                },
                                onClick = {
                                    nodeFilter = ""
                                    nodePickerOpen = true
                                },
                            )
                        }
                    }
                    if (manualMembersMissing) {
                        Text(
                            text = if (isEnglish) {
                                "Select at least one node or extra outbound (e.g. Direct, Reject, or another group)."
                            } else {
                                "请至少选择一个节点或附加出站（如直连、拦截或其他策略组）。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }

                // 2. Group Name
                item(key = "name") {
                    FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                        PrismTextField(
                            value = tag,
                            onValueChange = { tag = it },
                            placeholder = if (isEnglish) "e.g. AI / Media" else "如 AI 服务 / 流媒体",
                            label = if (isEnglish) "Name" else "策略组名称",
                        )
                    }
                }

                // 3. Extra Outbounds & Bound Routing Rules
                item(key = "relations") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Members & Routing" else "成员与分流")
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = if (isEnglish) "Extra Outbounds" else "附加出站",
                                valueText = when {
                                    selectedExtraLabels.isEmpty() -> if (isEnglish) "None" else "无"
                                    selectedExtraLabels.size <= 2 -> selectedExtraLabels.joinToString("、")
                                    else -> if (isEnglish) "${selectedExtraLabels.size} items" else "${selectedExtraLabels.size} 项"
                                },
                                onClick = { outboundsPickerOpen = true },
                            )
                            if (editorRules.isNotEmpty()) {
                                PrismHairlineDivider()
                                PrismSettingRow(
                                    title = if (isEnglish) "Bound Rules" else "关联路由规则",
                                    valueText = when (selectedRuleIds.size) {
                                        0 -> if (isPrimaryGroup) {
                                            if (isEnglish) "Fallback" else "默认兜底"
                                        } else {
                                            if (isEnglish) "None" else "未绑定"
                                        }
                                        1 -> {
                                            val r = editorRules.firstOrNull { it.id == selectedRuleIds.first() }
                                            r?.let { strings.presetRuleDisplayName(it.name) }
                                                ?: (if (isEnglish) "1 rule" else "1 条")
                                        }
                                        else -> if (isEnglish) "${selectedRuleIds.size} rules" else "${selectedRuleIds.size} 条"
                                    },
                                    onClick = { rulesPickerOpen = true },
                                )
                            }
                        }
                        if (isPrimaryGroup) {
                            Text(
                                text = if (isEnglish) {
                                    "Primary group automatically handles default \"Proxy\" rules and unmatched fallback traffic."
                                } else {
                                    "主策略组默认承接所有「代理」规则及未命中规则的兜底流量（保留 proxy 出站以兼容节点模式）。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                // 4. Collapsible Advanced Options
                item(key = "advanced") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Advanced" else "高级")
                        PrismGroupedCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .prismPressable(scaleDown = 0.985f) {
                                        HacHaptics.tabTick(view)
                                        advancedOpen = !advancedOpen
                                    }
                                    .padding(horizontal = 18.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (isEnglish) "Filter & Probe Options" else "筛选与测速选项",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                HacIcon(
                                    glyph = HacGlyph.ChevronDown,
                                    size = 15.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.graphicsLayer { rotationZ = advChevronRot },
                                )
                            }
                            AnimatedVisibility(
                                visible = advancedOpen,
                                enter = expandVertically(
                                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 280f),
                                    expandFrom = Alignment.Top,
                                ) + fadeIn(tween(220, easing = FastOutSlowInEasing)),
                                exit = shrinkVertically(
                                    animationSpec = spring(dampingRatio = 0.92f, stiffness = 320f),
                                    shrinkTowards = Alignment.Top,
                                ) + fadeOut(tween(160, easing = FastOutSlowInEasing)),
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    PrismHairlineDivider()
                                    if (sourceMode != "manual") {
                                        PrismSwitchRow(
                                            title = if (isEnglish) "Hide info nodes" else "过滤信息节点",
                                            checked = excludeRegex == POLICY_DEFAULT_INFO_EXCLUDE_REGEX,
                                            onCheckedChange = { checked ->
                                                excludeRegex = if (checked) POLICY_DEFAULT_INFO_EXCLUDE_REGEX else ""
                                            },
                                        )
                                        PrismHairlineDivider()
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            PrismTextField(
                                                value = includeRegex,
                                                onValueChange = { includeRegex = it },
                                                placeholder = "(?i)HK|US|JP",
                                                label = if (isEnglish) "Include Regex" else "包含正则",
                                            )
                                            PrismTextField(
                                                value = excludeRegex,
                                                onValueChange = { excludeRegex = it },
                                                placeholder = "(?i)expire|traffic",
                                                label = if (isEnglish) "Exclude Regex" else "排除正则",
                                            )
                                        }
                                        PrismHairlineDivider()
                                        PrismSettingRow(
                                            title = if (isEnglish) "Pinned Nodes" else "额外固定节点",
                                            valueText = if (pinnedNodeCount > 0) "$pinnedNodeCount" else (if (isEnglish) "None" else "无"),
                                            onClick = {
                                                nodeFilter = ""
                                                nodePickerOpen = true
                                            },
                                        )
                                        PrismHairlineDivider()
                                    }
                                    if (type == "urltest" || type == "fallback") {
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                PrismTextField(
                                                    value = intervalSec,
                                                    onValueChange = { intervalSec = it.filter(Char::isDigit) },
                                                    placeholder = "600",
                                                    label = if (isEnglish) "Interval (s)" else "周期(s)",
                                                    modifier = Modifier.weight(1f),
                                                )
                                                if (type == "urltest") {
                                                    PrismTextField(
                                                        value = toleranceMs,
                                                        onValueChange = { toleranceMs = it.filter(Char::isDigit) },
                                                        placeholder = "50",
                                                        label = if (isEnglish) "Tol (ms)" else "容差(ms)",
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                }
                                                PrismTextField(
                                                    value = idleTimeoutSec,
                                                    onValueChange = { idleTimeoutSec = it.filter(Char::isDigit) },
                                                    placeholder = "1800",
                                                    label = if (isEnglish) "Idle (s)" else "空闲(s)",
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            PrismTextField(
                                                value = url,
                                                onValueChange = { url = it },
                                                placeholder = "https://www.google.com/generate_204",
                                                label = if (isEnglish) "Probe URL" else "测速地址",
                                            )
                                        }
                                        PrismHairlineDivider()
                                    }
                                    PrismSwitchRow(
                                        title = if (isEnglish) "Interrupt old connections" else "切换断开旧连接",
                                        checked = interruptExist,
                                        onCheckedChange = { interruptExist = it },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = if (initial.id == 0L) {
                if (isEnglish) "New Group" else "新建策略组"
            } else {
                if (isEnglish) "Edit Group" else "编辑策略组"
            },
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Check,
                    contentDescription = strings.save,
                    tint = primary,
                    enabled = canSave,
                    onClick = ::submit,
                )
            },
        )
    }

    if (subsPickerOpen) {
        PrismDialog(
            title = if (isEnglish) "Select Subscriptions" else "选择订阅",
            onDismiss = { subsPickerOpen = false },
            onConfirm = { subsPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PickerCheckRow(
                    title = if (isEnglish) "Active" else "当前订阅",
                    selected = -1L in selectedSourceIds,
                    onClick = {
                        HacHaptics.tabTick(view)
                        if (!selectedSourceIds.remove(-1L)) selectedSourceIds.add(-1L)
                        sourceModeTouched = true
                    },
                )
                subscriptionGroups.forEach { sg ->
                    val on = sg.id in selectedSourceIds
                    PickerCheckRow(
                        title = sg.name,
                        selected = on,
                        onClick = {
                            HacHaptics.tabTick(view)
                            if (on) selectedSourceIds.remove(sg.id) else selectedSourceIds.add(sg.id)
                            sourceModeTouched = true
                        },
                    )
                }
            }
        }
    }

    if (outboundsPickerOpen) {
        PrismDialog(
            title = if (isEnglish) "Extra Outbounds" else "附加出站",
            onDismiss = { outboundsPickerOpen = false },
            onConfirm = { outboundsPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                extraOutboundOptions.forEach { (ref, label) ->
                    val on = ref in selectedMemberRefs
                    PickerCheckRow(
                        title = label,
                        selected = on,
                        onClick = {
                            HacHaptics.tabTick(view)
                            toggleRef(ref)
                        },
                    )
                }
            }
        }
    }

    if (rulesPickerOpen) {
        PrismDialog(
            title = if (isEnglish) "Bound Rules" else "关联路由规则",
            onDismiss = { rulesPickerOpen = false },
            onConfirm = { rulesPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 390.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isPrimaryGroup) {
                    Text(
                        text = if (isEnglish) {
                            "Default proxy rules stay mapped to \"proxy\" so Nodes mode continues to work."
                        } else {
                            "标记「默认代理」的规则会自动指向主策略组，并在切回节点模式时继续生效。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(editorRules, key = { it.id }) { r ->
                        val on = r.id in selectedRuleIds
                        val isDefaultProxy = r.outbound.equals("proxy", ignoreCase = true)
                        val curTarget = when {
                            r.outbound.equals("direct", true) -> strings.outboundDirectLabel
                            r.outbound.equals("block", true) -> strings.outboundBlockLabel
                            isDefaultProxy -> strings.outboundProxyLabel
                            r.outbound.startsWith("pg:") -> stripLeadingGroupEmoji(r.outbound.removePrefix("pg:"), stripEmojis)
                            else -> r.outbound
                        }
                        val matchSummary = remember(
                            r.ruleSets, r.domainSuffixes, r.domains, r.domainKeywords,
                            r.ipCidrs, r.ports, r.packages, r.network,
                        ) { summarizeRuleMatch(r) }
                        val targetLabel = when {
                            on && isPrimaryGroup && isDefaultProxy ->
                                if (isEnglish) "Default proxy" else "默认代理"
                            on -> null
                            else -> curTarget
                        }
                        val subtitle = listOfNotNull(
                            matchSummary.takeIf { it.isNotEmpty() },
                            targetLabel,
                        ).joinToString(" · ").takeIf { it.isNotEmpty() }
                        PickerCheckRow(
                            title = strings.presetRuleDisplayName(r.name),
                            subtitle = subtitle,
                            selected = on,
                            onClick = {
                                HacHaptics.tabTick(view)
                                if (on) selectedRuleIds.remove(r.id) else selectedRuleIds.add(r.id)
                            },
                        )
                    }
                }
            }
        }
    }

    if (nodePickerOpen) {
        val matched = remember(selectableProfiles, nodeFilter) {
            val q = nodeFilter.trim().lowercase()
            if (q.isEmpty()) selectableProfiles
            else selectableProfiles.filter { it.name.lowercase().contains(q) }
        }
        PrismDialog(
            title = if (isEnglish) "Select Nodes" else "选择节点",
            onDismiss = { nodePickerOpen = false },
            onConfirm = { nodePickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 390.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrismTextField(
                    value = nodeFilter,
                    onValueChange = { nodeFilter = it },
                    placeholder = strings.search,
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(matched, key = { it.id }) { p ->
                        val ref = "node:${p.id}"
                        val on = ref in selectedMemberRefs
                        PickerCheckRow(
                            title = stripLeadingGroupEmoji(p.name, stripEmojis),
                            subtitle = p.protocolEnum.shortTag,
                            selected = on,
                            onClick = {
                                HacHaptics.tabTick(view)
                                toggleRef(ref)
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun summarizeRuleMatch(r: RoutingRuleEntity): String {
    val parts = ArrayList<String>(3)
    fun addField(prefix: String, raw: String) {
        if (parts.size >= 3) return
        val tokens = com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder.splitTokens(raw)
        if (tokens.isEmpty()) return
        val sample = if (tokens.size <= 2) tokens.joinToString(", ") else "${tokens.first()} +${tokens.size - 1}"
        parts += if (prefix.isEmpty()) sample else "$prefix:$sample"
    }
    addField("", r.ruleSets)
    addField("suffix", r.domainSuffixes)
    addField("domain", r.domains)
    addField("kw", r.domainKeywords)
    addField("ip", r.ipCidrs)
    addField("port", r.ports)
    addField("app", r.packages)
    if (parts.size < 3 && r.network.isNotBlank()) parts += r.network.trim().uppercase()
    return parts.joinToString(" · ")
}

@Composable
private fun PickerCheckRow(
    title: String,
    selected: Boolean,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            primary.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f)
        } else {
            surfaces.block
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .prismPressable(scaleDown = 0.98f, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                FlagSafeText(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected) {
                HacIcon(glyph = HacGlyph.Check, size = 16.dp, tint = primary)
            }
        }
    }
}
