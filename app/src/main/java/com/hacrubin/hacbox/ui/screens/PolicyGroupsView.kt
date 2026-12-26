package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.prismCombinedPressable
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

data class PolicyCandidateUi(
    val targetTag: String,
    val displayName: String,
    val badgeText: String,
    val badgeTone: PillTone,
    val subLine: String,
    val latencyMs: Int,
    val isBuiltIn: Boolean,
    val isDirect: Boolean,
    val isBlock: Boolean,
    val profile: ProxyProfileEntity? = null,
)

enum class PillTone {
    NEUTRAL,
    INSET,
    PRIMARY,
    GREEN,
    RED,
}

data class PolicyGroupDisplayModel(
    val tag: String,
    val displayName: String,
    val type: String, // selector | urltest | fallback
    val typePillText: String,
    val selectable: Boolean,
    val selectedTag: String,
    val resolvedName: String,
    val resolvedProtocol: String = "--",
    val chainText: String,
    val dotTone: PillTone,
    val resolvedLatencyMs: Int,
    val candidates: List<PolicyCandidateUi>,
    val persisted: PolicyGroupDto?,
    val isPrimary: Boolean = false,
    val ruleCount: Int = 0,
    val isResolvedDirect: Boolean = false,
)

@Composable
internal fun TinyPolicyPill(
    text: String,
    tone: PillTone = PillTone.NEUTRAL,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val (bg, fg) = when (tone) {
        PillTone.PRIMARY -> primary.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f) to primary
        PillTone.GREEN -> {
            val c = if (surfaces.isDark) Color(0xFF4CD964) else Color(0xFF1F9D45)
            c.copy(alpha = if (surfaces.isDark) 0.18f else 0.10f) to c
        }
        PillTone.RED -> {
            val c = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
            c.copy(alpha = if (surfaces.isDark) 0.18f else 0.10f) to c
        }
        PillTone.INSET -> surfaces.inset to MaterialTheme.colorScheme.onSurfaceVariant
        PillTone.NEUTRAL -> surfaces.block to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = bg,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.15.sp,
            ),
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

internal fun isEnglishLanguage(language: AppLanguage): Boolean =
    language == AppLanguage.EN

// Traffic is persisted on the same rows as latency and configuration. Only the
// latter affect the policy view. Profile actions look up the current row by ID.
internal fun samePolicyProfiles(
    previous: List<ProxyProfileEntity>,
    current: List<ProxyProfileEntity>,
): Boolean = previous.size == current.size && previous.indices.all { index ->
    val old = previous[index]
    val new = current[index]
    old == new || old.copy(uplinkBytes = new.uplinkBytes, downlinkBytes = new.downlinkBytes) == new
}

@Composable
internal fun rememberPolicyGroupModels(
    persistedGroups: List<PolicyGroupDto>,
    runtimeGroups: List<OutboundGroupSnapshot>,
    profiles: List<ProxyProfileEntity>,
    decodeConfig: (ProxyProfileEntity) -> ProxyConfig,
    stripEmojis: Boolean,
    isEnglish: Boolean,
    activeSubGroupId: Long,
    ruleCountByGroupTag: Map<String, Int> = emptyMap(),
    includeCandidates: Boolean = true,
): List<PolicyGroupDisplayModel>? {
    if (persistedGroups.isEmpty() && runtimeGroups.isEmpty()) return emptyList()

    // Keep the current list during latency updates, but never show another
    // subscription's candidates while its replacement is being built.
    var models by remember(activeSubGroupId, persistedGroups.firstOrNull()?.originGroupId) {
        mutableStateOf<List<PolicyGroupDisplayModel>?>(null, referentialEqualityPolicy())
    }
    val latestProfiles by rememberUpdatedState(profiles)
    LaunchedEffect(
        activeSubGroupId,
        persistedGroups,
        runtimeGroups,
        stripEmojis,
        isEnglish,
        includeCandidates,
        decodeConfig,
    ) {
        snapshotFlow { latestProfiles }
            .distinctUntilChanged(::samePolicyProfiles)
            .flowOn(Dispatchers.Default)
            .collectLatest { rows ->
                models = withContext(Dispatchers.Default) {
                    buildPolicyGroupDisplayModels(
                        persistedGroups = persistedGroups,
                        runtimeGroups = runtimeGroups,
                        profiles = rows,
                        decodeConfig = decodeConfig,
                        stripEmojis = stripEmojis,
                        isEnglish = isEnglish,
                        activeSubGroupId = activeSubGroupId,
                        includeCandidates = includeCandidates,
                        checkActive = { ensureActive() },
                    )
                }
            }
    }
    // Rule counts follow the selected tab and do not affect membership.
    val built = models ?: return null
    if (ruleCountByGroupTag.isEmpty()) return built
    return remember(built, ruleCountByGroupTag) {
        built.map { group -> group.copy(ruleCount = ruleCountByGroupTag[group.tag] ?: 0) }
    }
}

internal fun buildPolicyGroupDisplayModels(
    persistedGroups: List<PolicyGroupDto>,
    runtimeGroups: List<OutboundGroupSnapshot>,
    profiles: List<ProxyProfileEntity>,
    decodeConfig: (ProxyProfileEntity) -> ProxyConfig,
    stripEmojis: Boolean,
    isEnglish: Boolean,
    activeSubGroupId: Long,
    ruleCountByGroupTag: Map<String, Int> = emptyMap(),
    includeCandidates: Boolean = true,
    checkActive: () -> Unit = {},
): List<PolicyGroupDisplayModel> {
    val profileById = HashMap<Long, ProxyProfileEntity>(profiles.size)
    val profilesByGroup = HashMap<Long, ArrayList<ProxyProfileEntity>>()
    for (p in profiles) {
        profileById[p.id] = p
        profilesByGroup.getOrPut(p.groupId) { ArrayList() }.add(p)
    }
    val persistedByTag = persistedGroups.associateBy { it.tag }
    val runtimeByTag = runtimeGroups.associateBy { it.tag }
    val sourceNameById = HashMap<Long, String>()
    val resolvedChains = HashMap<String, Pair<List<String>, Int>>()
    val baseNodeCandidates = HashMap<Long, PolicyCandidateUi>()

    val hiddenTags = persistedGroups.filter { it.hidden }.mapTo(HashSet()) { it.tag }
    val orderedTags = linkedSetOf<String>()
    runtimeGroups.forEach { if (it.tag !in hiddenTags) orderedTags += it.tag }
    persistedGroups.filterNot { it.hidden }.forEach { orderedTags += it.tag }

    fun displayTag(raw: String): String = when (raw.lowercase()) {
        "direct" -> if (isEnglish) "Direct" else "直连"
        "block", "reject" -> if (isEnglish) "Reject" else "拦截"
        else -> stripLeadingGroupEmoji(raw, stripEmojis)
    }

    fun refToTag(ref: String): String {
        val r = ref.trim()
        return when {
            r.equals("direct", true) -> "direct"
            r.equals("block", true) || r.equals("reject", true) -> "block"
            r.startsWith("pg:") -> r.removePrefix("pg:").trim()
            r.startsWith("node:") -> r.removePrefix("node:").trim().toLongOrNull()?.let { "node_$it" } ?: r
            else -> r
        }
    }

    // Several selectors can point at the same filtered group. Scope both
    // caches to this build so a refresh or a new subscription starts clean.
    val offlineMembers = HashMap<String, List<String>>()
    val offlineSelections = HashMap<String, String>()

    fun expandOfflineMembers(dto: PolicyGroupDto): List<String> = offlineMembers.getOrPut(dto.tag) {
        checkActive()
        val out = linkedSetOf<String>()
        dto.memberRefs.forEach { ref ->
            val tag = refToTag(ref)
            if (tag.isNotBlank() && tag != dto.tag) {
                if (tag.startsWith("node_")) {
                    val pid = tag.removePrefix("node_").toLongOrNull()
                    if (pid != null && profileById.containsKey(pid)) out += tag
                } else {
                    out += tag
                }
            }
        }
        if (dto.includeAllNodes || dto.sourceGroupIds.isNotEmpty()) {
            val incRe = dto.includeRegex.trim().takeIf { it.isNotEmpty() }?.let {
                HacBoxRepository.compileGoRe2ForJvm(it).first
            }
            val excRe = dto.excludeRegex.trim().takeIf { it.isNotEmpty() }?.let {
                HacBoxRepository.compileGoRe2ForJvm(it).first
            }
            val allowedGroups = dto.sourceGroupIds.mapNotNull { gid ->
                when {
                    gid == -1L && activeSubGroupId > 0L -> activeSubGroupId
                    gid > 0L -> gid
                    else -> null
                }
            }.toSet()
            val isImported = dto.originGroupId > 0L
            val needsRegex = incRe != null || excRe != null
            fun visitProfile(p: ProxyProfileEntity) {
                if (p.protocolEnum == ProxyProtocol.CUSTOM) return
                if (needsRegex) {
                    val matchName = if (isImported) {
                        sourceNameById.getOrPut(p.id) { decodeConfig(p).sourceName.trim() }.ifEmpty { p.name }
                    } else {
                        p.name
                    }
                    if (incRe != null && !incRe.containsMatchIn(matchName)) return
                    if (excRe != null && excRe.containsMatchIn(matchName)) return
                }
                out += "node_${p.id}"
            }
            if (allowedGroups.isNotEmpty()) {
                for (gid in allowedGroups.sorted()) {
                    profilesByGroup[gid]?.forEach(::visitProfile)
                }
            } else {
                profiles.forEach(::visitProfile)
            }
        }
        out.toList()
    }

    fun nameForCompiledTag(tag: String): String {
        if (tag.equals("direct", true) || tag.equals("block", true)) return displayTag(tag)
        val pid = tag.removePrefix("node_").toLongOrNull()
        if (pid != null) {
            val p = profileById[pid]
            if (p != null) return stripLeadingGroupEmoji(p.name, stripEmojis)
        }
        return displayTag(tag)
    }

    fun formatChainSummary(cfg: ProxyConfig): String {
        if (cfg.chainHops.isEmpty()) return ""
        val missing = if (isEnglish) "Missing node" else "已失效节点"
        return cfg.chainHops.joinToString(" → ") { hop ->
            val t = hop.trim()
            when {
                t.startsWith("node:") -> t.removePrefix("node:").toLongOrNull()
                    ?.let { profileById[it]?.name }
                    ?.let { stripLeadingGroupEmoji(it, stripEmojis) }
                    ?: missing
                t.startsWith("pg:") -> displayTag(t.removePrefix("pg:"))
                else -> displayTag(t)
            }
        }
    }

    fun cachedDelayForMember(memberTag: String): Int {
        val pid = memberTag.removePrefix("node_").toLongOrNull() ?: return -1
        return profileById[pid]?.latencyMs ?: -1
    }

    fun pickOfflineSelected(dto: PolicyGroupDto, members: List<String>): String {
        if (members.isEmpty()) return ""
        return when (dto.type.lowercase()) {
            "urltest" -> members
                .filter { cachedDelayForMember(it) > 0 }
                .minByOrNull { cachedDelayForMember(it) }
                ?: members.first()
            "fallback" -> members.firstOrNull { cachedDelayForMember(it) > 0 }
                ?: members.first()
            else -> refToTag(dto.selected).takeIf { it.isNotBlank() && it in members }
                ?: members.first()
        }
    }

    fun offlineSelection(dto: PolicyGroupDto): String = offlineSelections.getOrPut(dto.tag) {
        pickOfflineSelected(dto, expandOfflineMembers(dto))
    }

    fun resolveChain(startTag: String, depth: Int = 0): Pair<List<String>, Int> {
        if (depth == 0) {
            resolvedChains[startTag]?.let { return it }
        }
        if (depth > 5) return listOf(startTag) to -1
        val rt = runtimeByTag[startTag]
        val computed: Pair<List<String>, Int> = if (rt != null) {
            val chain = rt.chain.ifEmpty { listOfNotNull(rt.selected.takeIf { it.isNotBlank() }) }
            val leaf = chain.lastOrNull().orEmpty()
            val delay = if (rt.delayMs >= 0) {
                rt.delayMs
            } else {
                leaf.removePrefix("node_").toLongOrNull()?.let { profileById[it]?.latencyMs } ?: -1
            }
            chain to delay
        } else {
            val dto = persistedByTag[startTag]
            if (dto != null) {
                val chosen = offlineSelection(dto)
                if (chosen.isBlank()) {
                    emptyList<String>() to -1
                } else if (persistedByTag.containsKey(chosen) || runtimeByTag.containsKey(chosen)) {
                    val (sub, d) = resolveChain(chosen, depth + 1)
                    (listOf(chosen) + sub) to d
                } else {
                    val delay = chosen.removePrefix("node_").toLongOrNull()?.let { profileById[it]?.latencyMs } ?: -1
                    listOf(chosen) to delay
                }
            } else {
                val delay = startTag.removePrefix("node_").toLongOrNull()?.let { profileById[it]?.latencyMs } ?: -1
                listOf(startTag) to delay
            }
        }
        if (depth == 0) {
            resolvedChains[startTag] = computed
        }
        return computed
    }

    fun formatTypeLabel(type: String, intervalSec: Int): String = when (type.lowercase()) {
        "urltest" -> {
            val mins = (intervalSec.takeIf { it > 0 } ?: 600) / 60
            val base = if (isEnglish) "Auto" else "自动"
            if (mins > 0) "$base ${mins}m" else base
        }
        "fallback" -> if (isEnglish) "Fallback" else "备选"
        else -> if (isEnglish) "Manual" else "手动"
    }

    return orderedTags.mapIndexed { idx, tag ->
        checkActive()
        val rt = runtimeByTag[tag]
        val dto = persistedByTag[tag]
        val gType = (rt?.type ?: dto?.type ?: "selector").lowercase()
        val selectable = rt?.selectable ?: (gType == "selector")
        val memberTags = rt?.all ?: dto?.let(::expandOfflineMembers).orEmpty()
        val selectedTag = rt?.selected?.takeIf { it.isNotBlank() }
            ?: dto?.let { if (rt == null) offlineSelection(it) else pickOfflineSelected(it, memberTags) }
            ?: memberTags.firstOrNull().orEmpty()

        val (resolvedChainTags, resolvedDelay) = resolveChain(tag)
        val leafTag = resolvedChainTags.lastOrNull().orEmpty()
        val resolvedName = if (leafTag.isNotBlank()) nameForCompiledTag(leafTag) else (if (isEnglish) "Unassigned" else "未选择")
        val resolvedProtocol = when {
            leafTag.equals("direct", ignoreCase = true) -> displayTag("direct")
            leafTag.equals("block", ignoreCase = true) || leafTag.equals("reject", ignoreCase = true) -> displayTag("block")
            else -> {
                val leafProfile = leafTag.removePrefix("node_").toLongOrNull()?.let { profileById[it] }
                when {
                    leafProfile?.protocolEnum == ProxyProtocol.CHAIN -> "CHAIN"
                    leafProfile != null -> leafProfile.protocolEnum.shortTag
                    else -> "--"
                }
            }
        }
        // Accordion subtitle shows ONLY the group's direct selection (no redundant `→ leaf` chain).
        val directSelectedName = if (selectedTag.isNotBlank()) nameForCompiledTag(selectedTag) else resolvedName
        val chainText = directSelectedName
        val dotTone = when {
            leafTag.equals("direct", true) -> PillTone.GREEN
            leafTag.equals("block", true) -> PillTone.RED
            else -> PillTone.PRIMARY
        }

        // The dashboard uses only the resolved group and its delay.
        val candidates = if (!includeCandidates) emptyList() else memberTags.map { mTag ->
            val isDirect = mTag.equals("direct", true)
            val isBlock = mTag.equals("block", true) || mTag.equals("reject", true)
            val isSubGroup = runtimeByTag.containsKey(mTag) || persistedByTag.containsKey(mTag)
            val pid = mTag.removePrefix("node_").toLongOrNull()
            val profile = pid?.let { profileById[it] }
            val rtDelay = rt?.delays?.get(mTag)
            when {
                isDirect -> PolicyCandidateUi(
                    targetTag = "direct",
                    displayName = displayTag("direct"),
                    badgeText = "DIRECT",
                    badgeTone = PillTone.GREEN,
                    subLine = "",
                    latencyMs = -1,
                    isBuiltIn = true,
                    isDirect = true,
                    isBlock = false,
                )
                isBlock -> PolicyCandidateUi(
                    targetTag = "block",
                    displayName = displayTag("block"),
                    badgeText = "REJECT",
                    badgeTone = PillTone.RED,
                    subLine = "",
                    latencyMs = -1,
                    isBuiltIn = true,
                    isDirect = false,
                    isBlock = true,
                )
                isSubGroup -> {
                    val subRt = runtimeByTag[mTag]
                    val subDto = persistedByTag[mTag]
                    val subType = (subRt?.type ?: subDto?.type ?: "selector").lowercase()
                    val (subChain, subDelay) = resolveChain(mTag)
                    val subLeaf = subChain.lastOrNull()?.let(::nameForCompiledTag).orEmpty()
                    PolicyCandidateUi(
                        targetTag = mTag,
                        displayName = displayTag(mTag),
                        badgeText = when (subType) {
                            "urltest" -> "AUTO"
                            "fallback" -> "FALLBACK"
                            else -> "GROUP"
                        },
                        badgeTone = PillTone.NEUTRAL,
                        subLine = subLeaf,
                        latencyMs = rtDelay ?: subDelay,
                        isBuiltIn = false,
                        isDirect = false,
                        isBlock = false,
                    )
                }
                profile != null -> {
                    val base = baseNodeCandidates.getOrPut(profile.id) {
                        val isChain = profile.protocolEnum == ProxyProtocol.CHAIN
                        val cfg = if (isChain) decodeConfig(profile) else null
                        val subLine = if (isChain && cfg != null) {
                            formatChainSummary(cfg)
                        } else {
                            "${profile.server}:${profile.serverPort}"
                        }
                        PolicyCandidateUi(
                            targetTag = mTag,
                            displayName = stripLeadingGroupEmoji(profile.name, stripEmojis),
                            badgeText = if (isChain) "CHAIN" else profile.protocolEnum.shortTag,
                            badgeTone = PillTone.NEUTRAL,
                            subLine = subLine,
                            latencyMs = profile.latencyMs,
                            isBuiltIn = false,
                            isDirect = false,
                            isBlock = false,
                            profile = profile,
                        )
                    }
                    if (rtDelay != null && rtDelay != base.latencyMs) {
                        base.copy(latencyMs = rtDelay)
                    } else {
                        base
                    }
                }
                else -> PolicyCandidateUi(
                    targetTag = mTag,
                    displayName = displayTag(mTag),
                    badgeText = "OUT",
                    badgeTone = PillTone.NEUTRAL,
                    subLine = "",
                    latencyMs = rtDelay ?: -1,
                    isBuiltIn = false,
                    isDirect = false,
                    isBlock = false,
                )
            }
        }

        PolicyGroupDisplayModel(
            tag = tag,
            displayName = displayTag(tag),
            type = gType,
            typePillText = formatTypeLabel(gType, dto?.intervalSec ?: 600),
            selectable = selectable,
            selectedTag = selectedTag,
            resolvedName = resolvedName,
            resolvedProtocol = resolvedProtocol,
            chainText = chainText,
            dotTone = dotTone,
            resolvedLatencyMs = resolvedDelay,
            candidates = candidates,
            persisted = dto,
            isPrimary = idx == 0,
            ruleCount = ruleCountByGroupTag[tag] ?: 0,
            isResolvedDirect = leafTag.equals("direct", ignoreCase = true),
        )
    }
}

/**
 * Monochrome-first Accordion Policy Groups view (zero Tabs layout, zero color soup, zero ripples).
 */
@Composable
internal fun PolicyGroupsContent(
    models: List<PolicyGroupDisplayModel>?,
    profileById: Map<Long, ProxyProfileEntity>,
    onConsumeFocus: () -> Unit,
    isCoreRunning: Boolean,
    isDirectMode: Boolean,
    gridColumns: Int,
    searchQuery: String,
    testingGroupTags: Set<String>,
    testingProfileIds: Set<Long>,
    expandedGroupTags: Set<String>,
    focusedGroupTag: String?,
    contentTopPadding: Dp,
    contentBottomPadding: Dp,
    isEnglish: Boolean,
    onHeaderBlurNeededChanged: (Boolean) -> Unit,
    onToggleExpanded: (String) -> Unit,
    onSelectOutbound: (groupTag: String, targetTag: String) -> Unit,
    onTestGroup: (groupTag: String) -> Unit,
    onApplyTemplate: () -> Unit,
    onCreateGroup: () -> Unit,
    onEditGroup: (PolicyGroupDto) -> Unit,
    onDeleteGroup: (PolicyGroupDto) -> Unit,
    onTestSingleProfile: (ProxyProfileEntity) -> Unit,
    onEditProfile: (ProxyProfileEntity) -> Unit,
    onCopyShareLink: (ProxyProfileEntity) -> Unit,
    onDeleteProfile: (ProxyProfileEntity) -> Unit,
    onDirectModeTapHint: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current

    if (models == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
        }
        return
    }
    if (models.isEmpty()) {
        LaunchedEffect(focusedGroupTag) {
            onHeaderBlurNeededChanged(false)
            if (focusedGroupTag != null) onConsumeFocus()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = 24.dp,
                    end = 24.dp,
                    top = contentTopPadding + 32.dp,
                    bottom = contentBottomPadding,
                ),
            contentAlignment = Alignment.Center,
        ) {
            FlCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 26.dp,
                contentPadding = PaddingValues(24.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = surfaces.block,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            HacIcon(
                                glyph = HacGlyph.Route,
                                size = 21.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = if (isEnglish) "No Policy Groups" else "暂无策略组",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .prismPressable(scaleDown = 0.94f) {
                                    HacHaptics.actionConfirm(view)
                                    onApplyTemplate()
                                },
                        ) {
                            Text(
                                text = if (isEnglish) "Use Preset" else "启用默认模板",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = surfaces.block,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .prismPressable(scaleDown = 0.94f) {
                                    HacHaptics.selectTick(view)
                                    onCreateGroup()
                                },
                        ) {
                            Text(
                                text = if (isEnglish) "New Group" else "新建策略组",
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
        return
    }

    val query = searchQuery.trim()
    val filteredModels = if (query.isEmpty()) {
        models
    } else {
        var matches by remember { mutableStateOf<List<PolicyGroupDisplayModel>>(emptyList(), referentialEqualityPolicy()) }
        LaunchedEffect(models, query) {
            matches = withContext(Dispatchers.Default) {
                models.mapNotNull { group ->
                    ensureActive()
                    if (group.displayName.contains(query, ignoreCase = true) || group.tag.contains(query, ignoreCase = true)) {
                        group
                    } else {
                        val matched = group.candidates.filter {
                            it.displayName.contains(query, ignoreCase = true) || it.badgeText.contains(query, ignoreCase = true)
                        }
                        if (matched.isEmpty()) null else group.copy(candidates = matched)
                    }
                }
            }
        }
        matches
    }

    val effectiveCols = gridColumns.coerceIn(1, 2)
    val listState = rememberLazyListState()
    val canScrollBack by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    LaunchedEffect(canScrollBack) { onHeaderBlurNeededChanged(canScrollBack) }
    val searching = query.isNotEmpty()
    LaunchedEffect(focusedGroupTag, filteredModels.size, expandedGroupTags, effectiveCols) {
        if (!focusedGroupTag.isNullOrBlank()) {
            val index = policyHeaderIndex(filteredModels, focusedGroupTag, expandedGroupTags, effectiveCols, searching)
            if (index >= 0) listState.animateScrollToItem(index)
            onConsumeFocus()
        }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentTopPadding,
            bottom = contentBottomPadding,
        ),
        modifier = Modifier
            .fillMaxSize()
            .prismVerticalOverscroll(),
    ) {
        filteredModels.forEachIndexed { index, group ->
            val expanded = searching || group.tag in expandedGroupTags
            val isTesting = group.tag in testingGroupTags
            val rows = policyLazyRows(group.candidates.size, effectiveCols, expanded)
            val candidateRow: @Composable (Int) -> Unit = { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    repeat(effectiveCols) { column ->
                        val candidate = group.candidates.getOrNull(row * effectiveCols + column)
                        if (candidate == null) {
                            Spacer(Modifier.weight(1f))
                            return@repeat
                        }
                        val profile = candidate.profile?.let { profileById[it.id] }
                        val nodeTesting = if (profile != null) {
                            profile.id in testingProfileIds
                        } else {
                            isTesting && !candidate.isBuiltIn
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            PolicyCandidateCard(
                                candidate = candidate,
                                selected = !isDirectMode && group.selectedTag == candidate.targetTag,
                                selectable = group.selectable,
                                isTesting = nodeTesting,
                                showDetailLine = effectiveCols == 1,
                                isEnglish = isEnglish,
                                onClick = {
                                    HacHaptics.selectTick(view)
                                    if (isDirectMode) onDirectModeTapHint()
                                    else onSelectOutbound(group.tag, candidate.targetTag)
                                },
                                onTestProfile = profile?.let { p -> { onTestSingleProfile(p) } },
                                onEditProfile = profile?.let { p -> { onEditProfile(p) } },
                                onCopyShareLink = profile?.let { p -> { onCopyShareLink(p) } },
                                onDeleteProfile = profile?.let { p -> { onDeleteProfile(p) } },
                            )
                        }
                    }
                }
            }
            item(key = "group:${group.tag}", contentType = "group") {
                PolicyAccordionCard(
                    group = group,
                    expanded = expanded,
                    isTesting = isTesting,
                    isCoreRunning = isCoreRunning,
                    isDirectMode = isDirectMode,
                    columns = effectiveCols,
                    isEnglish = isEnglish,
                    modifier = Modifier
                        .animateItem(
                            fadeInSpec = tween(220),
                            fadeOutSpec = tween(160),
                            placementSpec = spring(dampingRatio = 0.88f, stiffness = 250f),
                        )
                        .padding(top = if (index == 0) 0.dp else 12.dp),
                    onToggleExpanded = { onToggleExpanded(group.tag) },
                    onTestGroup = {
                        HacHaptics.actionConfirm(view)
                        onTestGroup(group.tag)
                    },
                    onEditGroup = group.persisted?.let { dto -> { onEditGroup(dto) } },
                    onDeleteGroup = group.persisted?.let { dto -> { onDeleteGroup(dto) } },
                    candidateRow = candidateRow,
                )
            }
            items(
                count = rows,
                key = { row -> "row:$row:${group.tag}" },
                contentType = { "candidates" },
            ) { row ->
                val last = row == rows - 1
                val shape = if (last) RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp) else RectangleShape
                Column(
                    modifier = Modifier
                        .animateItem(
                            fadeInSpec = tween(160, easing = FastOutSlowInEasing),
                            fadeOutSpec = null,
                            placementSpec = null,
                        )
                        .graphicsLayer { alpha = if (isDirectMode) 0.70f else 1f }
                        .background(surfaces.card, shape)
                        .padding(horizontal = 12.dp)
                        .padding(bottom = if (last) 12.dp else 8.dp),
                ) {
                    if (row == 0) {
                        PrismHairlineDivider(startIndent = 6.dp, endIndent = 6.dp)
                        Spacer(Modifier.height(10.dp))
                    }
                    candidateRow(row)
                }
            }
        }
    }
}

// Keep short accordions animated as a single card. Long groups share the
// parent's lazy list so expanding one never composes thousands of cards.
private const val InlinePolicyRows = 6

internal fun policyLazyRows(count: Int, columns: Int, expanded: Boolean): Int =
    if (expanded && count > InlinePolicyRows * columns) (count + columns - 1) / columns else 0

internal fun policyHeaderIndex(
    groups: List<PolicyGroupDisplayModel>,
    tag: String,
    expanded: Set<String>,
    columns: Int,
    searching: Boolean,
): Int {
    var index = 0
    for (group in groups) {
        if (group.tag == tag) return index
        index += 1 + policyLazyRows(group.candidates.size, columns, searching || group.tag in expanded)
    }
    return -1
}

@Composable
private fun PolicyAccordionCard(
    group: PolicyGroupDisplayModel,
    expanded: Boolean,
    isTesting: Boolean,
    isCoreRunning: Boolean,
    isDirectMode: Boolean,
    columns: Int,
    isEnglish: Boolean,
    onToggleExpanded: () -> Unit,
    onTestGroup: () -> Unit,
    onEditGroup: (() -> Unit)?,
    onDeleteGroup: (() -> Unit)?,
    candidateRow: @Composable (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    val strings = LocalStrings.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val dotColor = when (group.dotTone) {
        PillTone.GREEN -> if (surfaces.isDark) Color(0xFF4CD964) else Color(0xFF218838)
        PillTone.RED -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFC53929)
        else -> primary
    }
    val chevronRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = PrismMotion.PressSpring,
        label = "pgChevron",
    )
    var menuOpen by remember { mutableStateOf(false) }
    val hasGroupMenu = onEditGroup != null || onDeleteGroup != null
    val hasLazyRows = policyLazyRows(group.candidates.size, columns, expanded) > 0
    val cardShape = if (hasLazyRows) {
        RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    } else {
        RoundedCornerShape(24.dp)
    }
    val cardModifier = if (!surfaces.isDark && !hasLazyRows) {
        modifier
            .fillMaxWidth()
            .shadow(
                elevation = 10.dp,
                shape = cardShape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.045f),
                spotColor = Color.Black.copy(alpha = 0.09f),
            )
    } else {
        modifier.fillMaxWidth()
    }

    Surface(
        modifier = cardModifier.graphicsLayer { alpha = if (isDirectMode) 0.70f else 1f },
        shape = cardShape,
        color = surfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds(),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .prismCombinedPressable(
                            scaleDown = 0.985f,
                            onLongClick = {
                                if (hasGroupMenu) {
                                    HacHaptics.tabTick(view)
                                    menuOpen = true
                                }
                            },
                            onClick = {
                                HacHaptics.selectTick(view)
                                onToggleExpanded()
                            },
                        )
                        .padding(start = 18.dp, end = 14.dp, top = 15.dp, bottom = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        FlagSafeText(
                            text = group.displayName,
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.5.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.5.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            FlagSafeText(
                                text = group.chainText,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Spacer(Modifier.width(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (group.dotTone == PillTone.PRIMARY) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .prismPressable(enabled = isCoreRunning || !isTesting, scaleDown = 0.90f) {
                                        onTestGroup()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            ) {
                                com.hacrubin.hacbox.ui.components.QuietLatencyText(
                                    latencyMs = group.resolvedLatencyMs,
                                    testing = isTesting,
                                    timeoutLabel = strings.timeout,
                                    fallbackText = if (isCoreRunning) "--" else "",
                                    fontSizeSp = 12f,
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer { rotationZ = chevronRot },
                            contentAlignment = Alignment.Center,
                        ) {
                            HacIcon(
                                glyph = HacGlyph.ChevronDown,
                                size = 14.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            )
                        }
                    }
                }
                if (menuOpen && hasGroupMenu) {
                    Box(modifier = Modifier.align(Alignment.TopEnd).padding(end = 14.dp)) {
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { menuOpen = false },
                            offset = IntOffset(0, 108),
                            actions = buildList {
                                add(
                                    PrismMenuAction(
                                        title = strings.testLatency,
                                        glyph = HacGlyph.Bolt,
                                        onClick = onTestGroup,
                                    ),
                                )
                                if (onEditGroup != null) {
                                    add(
                                        PrismMenuAction(
                                            title = if (isEnglish) "Edit Group" else "编辑策略组",
                                            glyph = HacGlyph.Edit,
                                            onClick = onEditGroup,
                                        ),
                                    )
                                }
                                if (onDeleteGroup != null) {
                                    add(
                                        PrismMenuAction(
                                            title = strings.delete,
                                            glyph = HacGlyph.Delete,
                                            destructive = true,
                                            onClick = onDeleteGroup,
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded && !hasLazyRows,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 220f),
                    expandFrom = Alignment.Top,
                ) + fadeIn(
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                ),
                exit = shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.92f, stiffness = 280f),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                ) {
                    PrismHairlineDivider(startIndent = 6.dp, endIndent = 6.dp)
                    Spacer(Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(minOf(InlinePolicyRows, (group.candidates.size + columns - 1) / columns)) { row ->
                            candidateRow(row)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PolicyCandidateCard(
    candidate: PolicyCandidateUi,
    selected: Boolean,
    selectable: Boolean,
    isTesting: Boolean,
    showDetailLine: Boolean,
    isEnglish: Boolean,
    onClick: () -> Unit,
    onTestProfile: (() -> Unit)?,
    onEditProfile: (() -> Unit)?,
    onCopyShareLink: (() -> Unit)?,
    onDeleteProfile: (() -> Unit)?,
) {
    val surfaces = LocalPrismSurfaces.current
    val strings = LocalStrings.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(16.dp)
    val hasProfileMenu = candidate.profile != null && onEditProfile != null
    var menuOpen by remember(candidate.targetTag) { mutableStateOf(false) }

    val bg by animateColorAsState(
        targetValue = if (selected) {
            primary.copy(alpha = if (surfaces.isDark) 0.17f else 0.09f).compositeOver(surfaces.block)
        } else {
            surfaces.block
        },
        animationSpec = tween(160),
        label = "candBg",
    )
    val titleColor by animateColorAsState(
        targetValue = if (selected) primary else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(160),
        label = "candTitle",
    )

    Box {
        Surface(
            shape = shape,
            color = bg,
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .prismCombinedPressable(
                    enabled = selectable || hasProfileMenu,
                    scaleDown = if (selectable) 0.968f else 0.985f,
                    onLongClick = {
                        if (hasProfileMenu) {
                            HacHaptics.tabTick(view)
                            menuOpen = true
                        }
                    },
                    onClick = {
                        if (selectable) onClick()
                    },
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 11.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(primary),
                            )
                        }
                        FlagSafeText(
                            text = candidate.displayName,
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (hasProfileMenu) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .prismPressable(scaleDown = 0.85f) {
                                    HacHaptics.tabTick(view)
                                    menuOpen = true
                                },
                        ) {
                            HacIcon(
                                glyph = HacGlyph.More,
                                size = 13.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.52f),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(7.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = candidate.badgeText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.2.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                            softWrap = false,
                        )
                        if (showDetailLine && candidate.subLine.isNotBlank()) {
                            Text(
                                text = candidate.subLine,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Normal,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.56f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    when {
                        candidate.isDirect -> Text(
                            text = if (isEnglish) "Local" else "本地",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
                            maxLines = 1,
                            softWrap = false,
                        )
                        candidate.isBlock -> Text(
                            text = if (isEnglish) "Drop" else "丢弃",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
                            maxLines = 1,
                            softWrap = false,
                        )
                        onTestProfile != null -> Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .prismPressable(scaleDown = 0.90f) { onTestProfile() }
                                .padding(horizontal = 2.dp, vertical = 1.dp),
                        ) {
                            com.hacrubin.hacbox.ui.components.QuietLatencyText(
                                latencyMs = candidate.latencyMs,
                                testing = isTesting,
                                timeoutLabel = strings.timeout,
                                fallbackText = "--",
                                fontSizeSp = 11f,
                            )
                        }
                        else -> com.hacrubin.hacbox.ui.components.QuietLatencyText(
                            latencyMs = candidate.latencyMs,
                            testing = isTesting,
                            timeoutLabel = strings.timeout,
                            fallbackText = "--",
                            fontSizeSp = 11f,
                        )
                    }
                }
            }
        }

        if (menuOpen && hasProfileMenu) {
            PrismPopoverMenu(
                expanded = true,
                onDismissRequest = { menuOpen = false },
                offset = IntOffset(0, 76),
                actions = buildList {
                    if (onTestProfile != null) {
                        add(
                            PrismMenuAction(
                                title = strings.testLatency,
                                glyph = HacGlyph.Bolt,
                                onClick = onTestProfile,
                            ),
                        )
                    }
                    add(
                        PrismMenuAction(
                            title = strings.editProfile,
                            glyph = HacGlyph.Edit,
                            onClick = onEditProfile!!,
                        ),
                    )
                    if (onCopyShareLink != null) {
                        add(
                            PrismMenuAction(
                                title = strings.copyShareLink,
                                glyph = HacGlyph.Copy,
                                onClick = onCopyShareLink,
                            ),
                        )
                    }
                    if (onDeleteProfile != null) {
                        add(
                            PrismMenuAction(
                                title = strings.delete,
                                glyph = HacGlyph.Delete,
                                destructive = true,
                                onClick = onDeleteProfile,
                            ),
                        )
                    }
                },
            )
        }
    }
}

@Composable
internal fun SelectChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.13f)
        } else {
            surfaces.block
        },
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .prismPressable(scaleDown = 0.94f) {
                HacHaptics.tabTick(view)
                onClick()
            },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}
