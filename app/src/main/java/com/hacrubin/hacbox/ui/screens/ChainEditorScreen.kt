package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.LatencyBadge
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.ProtocolBadge
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

// Horizontal center of the vertical chain track: matches FlCard start padding (16.dp) + badge radius (14.dp) = 30.dp.
private val ChainTrackColumnWidth = 60.dp

/**
 * Dedicated minimalist visual Chain Builder (Local -> Entry -> Relays -> Exit -> Internet).
 * Continuous edge-to-edge track axis, inline relay insertion (no ghost slots on cancel),
 * always-deletable extra hops, zero Material ripples, and zero explanatory clutter.
 */
@Composable
fun ChainEditorScreen(
    initialId: Long,
    initialName: String,
    initialHops: List<String>,
    activeSubGroupId: Long,
    settings: AppSettings,
    subscriptionGroups: List<ProxyGroupEntity>,
    allProfiles: List<ProxyProfileEntity>,
    policyGroups: List<PolicyGroupDto>,
    onValidateChain: ((id: Long, name: String, config: ProxyConfig) -> Result<Unit>)? = null,
    onSave: (id: Long, name: String, config: ProxyConfig) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val isEnglish = isEnglishLanguage(settings.language)
    val stripEmojis = settings.stripGroupEmojis

    var name by remember { mutableStateOf(initialName) }
    var slots by remember {
        val cleaned = initialHops.map { it.trim() }.filter { it.isNotEmpty() }
        val init = when {
            cleaned.size >= 2 -> cleaned
            cleaned.size == 1 -> listOf(cleaned[0], "")
            else -> listOf("", "")
        }
        mutableStateOf(init)
    }

    // pickingSlotIndex >= 0 edits that slot; insertingRelay = true inserts before exit ONLY on selection.
    var pickingSlotIndex by remember { mutableIntStateOf(-1) }
    var insertingRelay by remember { mutableStateOf(false) }
    var pickerSearch by remember { mutableStateOf("") }
    var pickerScope by remember { mutableStateOf("all") }
    var errorText by remember { mutableStateOf<String?>(null) }

    val profileById = remember(allProfiles) { allProfiles.associateBy { it.id } }
    val selectableNodes = remember(allProfiles, initialId) {
        allProfiles.filter {
            it.id != initialId &&
                it.protocolEnum != ProxyProtocol.CUSTOM
        }
    }
    val defaultPickerScope = remember(activeSubGroupId, selectableNodes) {
        if (activeSubGroupId > 0L && selectableNodes.any { it.groupId == activeSubGroupId }) {
            "sub:$activeSubGroupId"
        } else {
            "all"
        }
    }
    fun isMissingNodeRef(ref: String): Boolean {
        val t = ref.trim()
        if (!t.startsWith("node:")) return false
        val pid = t.removePrefix("node:").toLongOrNull() ?: return true
        return profileById[pid] == null
    }
    val filledHops = remember(slots) { slots.filter { it.isNotBlank() } }
    val chainReady = filledHops.size >= 2 && filledHops.none(::isMissingNodeRef)

    fun displayNameForRef(ref: String): String {
        val t = ref.trim()
        return when {
            t.startsWith("node:") -> {
                val p = t.removePrefix("node:").toLongOrNull()?.let { profileById[it] }
                p?.let { stripLeadingGroupEmoji(it.name, stripEmojis) }
                    ?: (if (isEnglish) "Missing node (tap to replace)" else "节点已失效（点击重选）")
            }
            t.startsWith("pg:") -> stripLeadingGroupEmoji(t.removePrefix("pg:"), stripEmojis)
            else -> t
        }
    }

    fun openPickerForSlot(index: Int) {
        HacHaptics.selectTick(view)
        pickerSearch = ""
        pickerScope = defaultPickerScope
        insertingRelay = false
        pickingSlotIndex = index
    }

    fun openPickerForRelayInsert() {
        HacHaptics.tabTick(view)
        pickerSearch = ""
        pickerScope = defaultPickerScope
        pickingSlotIndex = -1
        insertingRelay = true
    }

    fun closePicker() {
        pickingSlotIndex = -1
        insertingRelay = false
    }

    fun trySave() {
        val cleanHops = slots.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanHops.size < 2) {
            errorText = if (isEnglish) "Select at least 2 hops" else "请至少选择 2 跳节点"
            return
        }
        if (cleanHops.any(::isMissingNodeRef)) {
            errorText = if (isEnglish) "Replace missing node hops before saving" else "存在已失效节点，请先点击重新选择"
            return
        }
        val finalName = name.trim().ifBlank {
            "${displayNameForRef(cleanHops.first())} → ${displayNameForRef(cleanHops.last())}"
        }
        val cfg = ProxyConfig(
            protocol = ProxyProtocol.CHAIN,
            server = "",
            serverPort = 0,
            chainHops = cleanHops,
        )
        if (onValidateChain != null) {
            val res = onValidateChain(initialId, finalName, cfg)
            if (res.isFailure) {
                errorText = res.exceptionOrNull()?.message
                    ?: (if (isEnglish) "Invalid chain topology" else "链路校验失败")
                return
            }
        }
        errorText = null
        HacHaptics.actionConfirm(view)
        onSave(initialId, finalName, cfg)
    }

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val stemColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (surfaces.isDark) 0.28f else 0.20f)
    val activeStemColor = primary.copy(alpha = if (surfaces.isDark) 0.55f else 0.42f)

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
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 12.dp,
                    bottom = navBarBottom + 44.dp,
                ),
            ) {
                item(key = "name") {
                    FlCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        PrismTextField(
                            value = name,
                            onValueChange = {
                                name = it
                                errorText = null
                            },
                            placeholder = if (isEnglish) "Auto-named from entry → exit" else "留空按 入口 → 出口 命名",
                            label = if (isEnglish) "Name" else "名称",
                        )
                    }
                    Spacer(Modifier.height(22.dp))
                }

                if (!errorText.isNullOrBlank()) {
                    item(key = "error") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xFFFF3B30).copy(alpha = if (surfaces.isDark) 0.18f else 0.09f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 14.dp),
                        ) {
                            Text(
                                text = errorText.orEmpty(),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (surfaces.isDark) Color(0xFFFF8A80) else Color(0xFFD32F2F),
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                item(key = "chain_start") {
                    val firstActive = slots.firstOrNull()?.isNotBlank() == true
                    ChainStartAnchor(
                        label = if (isEnglish) "Local" else "本机",
                        dotColor = if (firstActive) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        stemColor = if (firstActive) activeStemColor else stemColor,
                    )
                }

                items(slots.size, key = { idx -> "hop_${idx}_${slots[idx]}" }) { idx ->
                    val ref = slots[idx]
                    val isFirst = idx == 0
                    val isLast = idx == slots.lastIndex
                    val roleText = when {
                        isFirst -> if (isEnglish) "Entry" else "入口"
                        isLast -> if (isEnglish) "Exit" else "出口"
                        else -> if (isEnglish) "Relay" else "中继"
                    }
                    val profile = ref.takeIf { it.startsWith("node:") }
                        ?.removePrefix("node:")
                        ?.toLongOrNull()
                        ?.let { profileById[it] }
                    val isGroupRef = ref.startsWith("pg:")
                    val isFilled = ref.isNotBlank()

                    ChainHopCard(
                        index = idx,
                        total = slots.size,
                        roleText = roleText,
                        isExit = isLast,
                        isFilled = isFilled,
                        displayName = if (isFilled) {
                            displayNameForRef(ref)
                        } else {
                            when {
                                isFirst -> if (isEnglish) "Select entry" else "选择入口"
                                isLast -> if (isEnglish) "Select exit" else "选择出口"
                                else -> if (isEnglish) "Select relay" else "选择中继"
                            }
                        },
                        profile = profile,
                        isGroupRef = isGroupRef,
                        isEnglish = isEnglish,
                        onTapPick = { openPickerForSlot(idx) },
                        onMoveUp = if (idx > 0 && isFilled) {
                            {
                                HacHaptics.tabTick(view)
                                val next = slots.toMutableList()
                                val tmp = next[idx - 1]; next[idx - 1] = next[idx]; next[idx] = tmp
                                slots = next
                                errorText = null
                            }
                        } else null,
                        onMoveDown = if (idx < slots.lastIndex && isFilled) {
                            {
                                HacHaptics.tabTick(view)
                                val next = slots.toMutableList()
                                val tmp = next[idx + 1]; next[idx + 1] = next[idx]; next[idx] = tmp
                                slots = next
                                errorText = null
                            }
                        } else null,
                        // Always allow removing extra hops (slots.size > 2), even if empty,
                        // and clearing entry/exit when filled.
                        onRemove = if (slots.size > 2 || isFilled) {
                            {
                                HacHaptics.tabTick(view)
                                slots = if (slots.size > 2) {
                                    slots.toMutableList().apply { removeAt(idx) }
                                } else {
                                    slots.toMutableList().apply { set(idx, "") }
                                }
                                errorText = null
                            }
                        } else null,
                        modifier = Modifier.animateItem(),
                    )

                    if (!isLast) {
                        val nextFilled = slots.getOrNull(idx + 1)?.isNotBlank() == true
                        val segColor = if (isFilled && nextFilled) activeStemColor else stemColor
                        if (idx == slots.lastIndex - 1) {
                            // Inline relay insertion node right ON the vertical axis before Exit
                            ChainInsertRelayRow(
                                label = if (isEnglish) "Add relay" else "添加中继",
                                stemColor = segColor,
                                onClick = ::openPickerForRelayInsert,
                            )
                        } else {
                            ChainConnectorStem(
                                color = segColor,
                                height = 22.dp,
                                showArrow = true,
                            )
                        }
                    }
                }

                item(key = "chain_end") {
                    val lastActive = slots.lastOrNull()?.isNotBlank() == true
                    ChainEndAnchor(
                        label = if (isEnglish) "Internet" else "目标网络",
                        dotColor = if (chainReady) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                        stemColor = if (lastActive && chainReady) activeStemColor else stemColor,
                    )
                }
            }
        }

        PrismSecondaryHeader(
            title = if (isEnglish) "Chain Proxy" else "链式代理",
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Check,
                    contentDescription = strings.save,
                    tint = primary,
                    enabled = chainReady,
                    onClick = ::trySave,
                )
            },
        )
    }

    val pickerOpen = insertingRelay || pickingSlotIndex in slots.indices
    if (pickerOpen) {
        // Policy groups are strictly hidden in Nodes mode (!settings.policyGroupsEnabled).
        val allowGroup = !insertingRelay && pickingSlotIndex == 0 && settings.policyGroupsEnabled && policyGroups.isNotEmpty()
        val currentRef = if (!insertingRelay && pickingSlotIndex in slots.indices) slots[pickingSlotIndex] else ""
        val q = pickerSearch.trim().lowercase()
        val effectiveScope = if (!allowGroup && pickerScope == "groups") "all" else pickerScope
        val showGroups = allowGroup && (effectiveScope == "all" || effectiveScope == "groups")
        val showNodes = effectiveScope != "groups"
        val subFilterId = effectiveScope.takeIf { it.startsWith("sub:") }?.removePrefix("sub:")?.toLongOrNull()

        val matchedGroups = if (showGroups) {
            policyGroups.filter { q.isEmpty() || it.tag.lowercase().contains(q) }
        } else {
            emptyList()
        }
        val matchedNodes = if (showNodes) {
            selectableNodes.filter { node ->
                (subFilterId == null || node.groupId == subFilterId) &&
                    (q.isEmpty() || node.name.lowercase().contains(q) || node.server.lowercase().contains(q))
            }
        } else {
            emptyList()
        }

        fun commitSelection(ref: String) {
            HacHaptics.selectTick(view)
            slots = if (insertingRelay) {
                val insertAt = slots.lastIndex.coerceAtLeast(1)
                slots.toMutableList().apply { add(insertAt, ref) }
            } else {
                slots.toMutableList().apply { set(pickingSlotIndex, ref) }
            }
            errorText = null
            closePicker()
        }

        PrismDialog(
            title = when {
                insertingRelay -> if (isEnglish) "Add Relay" else "添加中继"
                pickingSlotIndex == 0 -> if (isEnglish) "Entry" else "选择入口"
                pickingSlotIndex == slots.lastIndex -> if (isEnglish) "Exit" else "选择出口"
                else -> if (isEnglish) "Relay" else "选择中继"
            },
            onDismiss = ::closePicker,
            actionMode = PrismDialogActionMode.HEADER_CLOSE,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrismTextField(
                    value = pickerSearch,
                    onValueChange = { pickerSearch = it },
                    placeholder = strings.search,
                )
                if (subscriptionGroups.size > 1 || allowGroup) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        subscriptionGroups.forEach { sg ->
                            val key = "sub:${sg.id}"
                            SelectChip(
                                label = sg.name,
                                selected = effectiveScope == key,
                                onClick = { pickerScope = key },
                            )
                        }
                        if (allowGroup) {
                            SelectChip(
                                label = if (isEnglish) "Groups" else "策略组",
                                selected = effectiveScope == "groups",
                                onClick = { pickerScope = "groups" },
                            )
                        }
                        SelectChip(
                            label = if (isEnglish) "All" else "全部",
                            selected = effectiveScope == "all",
                            onClick = { pickerScope = "all" },
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    matchedGroups.forEach { pg ->
                        val ref = "pg:${pg.tag}"
                        ChainPickerItemRow(
                            title = stripLeadingGroupEmoji(pg.tag, stripEmojis),
                            active = currentRef == ref,
                            badge = {
                                TinyPolicyPill(
                                    text = if (isEnglish) "GROUP" else "策略组",
                                    tone = PillTone.PRIMARY,
                                )
                            },
                            latencyMs = -1,
                            onClick = { commitSelection(ref) },
                        )
                    }
                    matchedNodes.forEach { node ->
                        val ref = "node:${node.id}"
                        ChainPickerItemRow(
                            title = stripLeadingGroupEmoji(node.name, stripEmojis),
                            active = currentRef == ref,
                            badge = {
                                if (node.protocolEnum == ProxyProtocol.CHAIN) {
                                    TinyPolicyPill(text = "CHAIN", tone = PillTone.PRIMARY)
                                } else {
                                    ProtocolBadge(protocol = node.protocolEnum)
                                }
                            },
                            latencyMs = node.latencyMs,
                            onClick = { commitSelection(ref) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Draws the start hollow ring and connects its bottom edge flush into the first hop card (zero vertical gap).
 */
@Composable
private fun ChainStartAnchor(
    label: String,
    dotColor: Color,
    stemColor: Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Canvas(
            modifier = Modifier
                .width(ChainTrackColumnWidth)
                .height(34.dp),
        ) {
            val cx = size.width / 2f
            val r = 5.dp.toPx()
            val stroke = 2.dp.toPx()
            val cy = 11.dp.toPx()
            drawCircle(
                color = dotColor,
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = stroke),
            )
            drawLine(
                color = stemColor,
                start = Offset(cx, cy + r + stroke * 0.4f),
                end = Offset(cx, size.height),
                strokeWidth = 2.dp.toPx(),
            )
        }
        Box(
            modifier = Modifier.height(22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = dotColor,
            )
        }
    }
}

/**
 * Draws the incoming stem flush from the last hop card straight down into the terminal dot (zero vertical gap).
 */
@Composable
private fun ChainEndAnchor(
    label: String,
    dotColor: Color,
    stemColor: Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Canvas(
            modifier = Modifier
                .width(ChainTrackColumnWidth)
                .height(38.dp),
        ) {
            val cx = size.width / 2f
            val r = 5.5.dp.toPx()
            val cy = size.height - 11.dp.toPx()
            drawLine(
                color = stemColor,
                start = Offset(cx, 0f),
                end = Offset(cx, cy - r),
                strokeWidth = 2.dp.toPx(),
            )
            val ay = (cy - r) * 0.54f
            val arm = 3.4.dp.toPx()
            drawLine(
                color = stemColor,
                start = Offset(cx - arm, ay - arm),
                end = Offset(cx, ay),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = stemColor,
                start = Offset(cx + arm, ay - arm),
                end = Offset(cx, ay),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = dotColor,
                radius = r,
                center = Offset(cx, cy),
            )
        }
        Box(
            modifier = Modifier.height(22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = dotColor,
            )
        }
    }
}

/**
 * Places the compact circular `+` node directly ON the continuous `x = 30.dp` vertical track between hops.
 */
@Composable
private fun ChainInsertRelayRow(
    label: String,
    stemColor: Color,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .prismPressable(scaleDown = 0.97f, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(ChainTrackColumnWidth)
                .height(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                drawLine(
                    color = stemColor,
                    start = Offset(cx, 0f),
                    end = Offset(cx, size.height),
                    strokeWidth = 2.dp.toPx(),
                )
            }
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(surfaces.card),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(surfaces.block),
                    contentAlignment = Alignment.Center,
                ) {
                    HacIcon(
                        glyph = HacGlyph.Add,
                        size = 11.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        )
    }
}

@Composable
private fun ChainConnectorStem(
    color: Color,
    height: Dp,
    showArrow: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(height),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(
            modifier = Modifier
                .width(ChainTrackColumnWidth)
                .height(height),
        ) {
            val cx = size.width / 2f
            drawLine(
                color = color,
                start = Offset(cx, 0f),
                end = Offset(cx, size.height),
                strokeWidth = 2.dp.toPx(),
            )
            if (showArrow) {
                val ay = size.height * 0.58f
                val arm = 3.4.dp.toPx()
                drawLine(
                    color = color,
                    start = Offset(cx - arm, ay - arm),
                    end = Offset(cx, ay),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = color,
                    start = Offset(cx + arm, ay - arm),
                    end = Offset(cx, ay),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun ChainHopCard(
    index: Int,
    total: Int,
    roleText: String,
    isExit: Boolean,
    isFilled: Boolean,
    displayName: String,
    profile: ProxyProfileEntity?,
    isGroupRef: Boolean,
    isEnglish: Boolean,
    onTapPick: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val badgeBg = when {
        isFilled && isExit -> primary
        isFilled -> primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.12f)
        else -> surfaces.block
    }
    val badgeFg = when {
        isFilled && isExit -> MaterialTheme.colorScheme.onPrimary
        isFilled -> primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    FlCard(
        modifier = modifier
            .fillMaxWidth()
            .prismPressable(scaleDown = 0.985f, onClick = onTapPick),
        cornerRadius = 22.dp,
        contentPadding = PaddingValues(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${index + 1}",
                    style = MonoMetricStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Bold),
                    color = badgeFg,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                FlagSafeText(
                    text = displayName,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 14.5.sp,
                        fontWeight = if (isFilled) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (isFilled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TinyPolicyPill(
                        text = roleText,
                        tone = if (isFilled && isExit) PillTone.PRIMARY else PillTone.NEUTRAL,
                    )
                    if (isGroupRef) {
                        TinyPolicyPill(
                            text = if (isEnglish) "GROUP" else "策略组",
                            tone = PillTone.INSET,
                        )
                    } else if (profile != null) {
                        if (profile.protocolEnum == ProxyProtocol.CHAIN) {
                            TinyPolicyPill(text = "CHAIN", tone = PillTone.INSET)
                        } else {
                            ProtocolBadge(protocol = profile.protocolEnum)
                        }
                        if (profile.latencyMs > 0) {
                            Text(
                                text = "${profile.latencyMs}ms",
                                style = MonoMetricStyle.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (!isFilled) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(surfaces.block),
                        contentAlignment = Alignment.Center,
                    ) {
                        HacIcon(
                            glyph = HacGlyph.Add,
                            size = 14.dp,
                            tint = primary,
                        )
                    }
                } else {
                    if (onMoveUp != null && total > 1) {
                        ChainIconAction(glyph = HacGlyph.ArrowUp, onClick = onMoveUp)
                    }
                    if (onMoveDown != null && total > 1) {
                        ChainIconAction(glyph = HacGlyph.ArrowDown, onClick = onMoveDown)
                    }
                }
                if (onRemove != null) {
                    ChainIconAction(glyph = HacGlyph.Close, onClick = onRemove)
                }
            }
        }
    }
}

@Composable
private fun ChainIconAction(
    glyph: HacGlyph,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .prismPressable(scaleDown = 0.84f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        HacIcon(
            glyph = glyph,
            size = 14.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.80f),
        )
    }
}

@Composable
private fun ChainPickerItemRow(
    title: String,
    active: Boolean,
    badge: @Composable () -> Unit,
    latencyMs: Int,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (active) {
            primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.10f)
        } else {
            surfaces.block
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .prismPressable(scaleDown = 0.98f, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                badge()
                FlagSafeText(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 13.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (active) primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (latencyMs > 0) {
                Spacer(Modifier.width(8.dp))
                LatencyBadge(latencyMs = latencyMs, testing = false)
            }
        }
    }
}
