package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxySortMode
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismFloatingHeader
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismScrollableTabBar
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismTabItem
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismCombinedPressable
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

private fun policyOriginId(group: ProxyGroupEntity?, policies: List<PolicyGroupDto>): Long {
    if (group == null || !group.importMode.equals("FULL_CONFIG", ignoreCase = true)) return 0L
    return if (policies.any { it.originGroupId == group.id }) group.id else 0L
}

@Composable
fun ProxiesScreen(
    groups: List<ProxyGroupEntity>,
    fileActions: GroupFileActions,
    selectedGroupId: Long,
    activeSubGroupId: Long = selectedGroupId,
    profiles: List<ProxyProfileEntity>,
    selectedProfileId: Long,
    testingProfileIdsFlow: StateFlow<Set<Long>>,
    gridColumns: Int,
    sortMode: ProxySortMode,
    showFloatingTestFab: Boolean,
    isDirectMode: Boolean = false,
    hazeState: HazeState = remember { HazeState() },
    hazeSourceKey: Any? = "tab_proxies",
    isActiveTab: Boolean = true,
    policyGroupsEnabled: Boolean = false,
    stripGroupEmojis: Boolean = true,
    language: com.hacrubin.hacbox.data.model.AppLanguage = com.hacrubin.hacbox.data.model.AppLanguage.SYSTEM,
    isCoreRunning: Boolean = false,
    policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto> = emptyList(),
    ruleCountByGroupTag: Map<String, Int> = emptyMap(),
    runtimeGroupsFlow: StateFlow<List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>>? = null,
    testingGroupTagsFlow: StateFlow<Set<String>>? = null,
    focusedPolicyGroupTag: String? = null,
    onConsumeFocusedPolicyGroup: () -> Unit = {},
    decodeConfig: (ProxyProfileEntity) -> com.hacrubin.hacbox.data.model.ProxyConfig = { com.hacrubin.hacbox.data.model.ProxyConfig() },
    onToggleStripGroupEmojis: () -> Unit = {},
    onSelectPolicyOutbound: (groupTag: String, targetTag: String, subGroupId: Long) -> Unit = { _, _, _ -> },
    onTestPolicyGroup: (groupTag: String) -> Unit = {},
    onApplyPolicyTemplate: () -> Unit = {},
    onOpenPolicyGroupEditor: (com.hacrubin.hacbox.data.model.PolicyGroupDto) -> Unit = {},
    onDeletePolicyGroup: (com.hacrubin.hacbox.data.model.PolicyGroupDto) -> Unit = {},
    onCreateNewChainProfile: (Long) -> Unit = {},
    onDirectModeTapHint: () -> Unit = {},
    onSelectGroup: (Long) -> Unit,
    onSelectSortMode: (ProxySortMode) -> Unit,
    onSelectProfile: (ProxyProfileEntity) -> Unit,
    onTestSingle: (ProxyProfileEntity) -> Unit,
    onTestAllInGroup: (Long) -> Unit,
    onEditProfile: (ProxyProfileEntity) -> Unit,
    onCreateNewProfile: (Long) -> Unit,
    onImportClipboard: (Long) -> Unit,
    onScanQrCode: (Long) -> Unit = {},
    onCopyShareLink: (ProxyProfileEntity) -> Unit,
    onDeleteProfile: (ProxyProfileEntity) -> Unit,
    onToggleGridColumns: () -> Unit,
    onExportAllNodes: (Long) -> Unit = {},
    onDeduplicateNodes: (Long) -> Unit = {},
    onClearLatencies: (Long) -> Unit,
    onRemoveFailed: (Long) -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val isEnglish = isEnglishLanguage(language)
    val isZhTw = language == com.hacrubin.hacbox.data.model.AppLanguage.ZH_TW ||
        (language == com.hacrubin.hacbox.data.model.AppLanguage.SYSTEM && java.util.Locale.getDefault().let {
            it.language.equals("zh", ignoreCase = true) && (it.country.equals("TW", ignoreCase = true) || it.country.equals("HK", ignoreCase = true) || it.script.equals("Hant", ignoreCase = true))
        })
    val testingProfileIds by testingProfileIdsFlow.collectAsStateWithLifecycle()
    val runtimeGroups = if (policyGroupsEnabled) {
        runtimeGroupsFlow?.collectAsStateWithLifecycle()?.value.orEmpty()
    } else {
        emptyList()
    }
    val testingGroupTags = testingGroupTagsFlow?.collectAsStateWithLifecycle()?.value.orEmpty()

    var searchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var overflowExpanded by remember { mutableStateOf(false) }
    var policyHeaderNeedsBlur by remember { mutableStateOf(false) }
    var nodesHeaderNeedsBlur by remember { mutableStateOf(false) }
    var expandedPolicyTags by remember { mutableStateOf<Set<String>>(emptySet()) }

    val isViewingActiveGroup = selectedGroupId == activeSubGroupId
    val isPolicyView = policyGroupsEnabled

    // The toolbar needs only the primary tag. Each visible page owns its
    // display models, including the no-subscription case below.
    val viewedOriginId = remember(isPolicyView, groups, selectedGroupId, policyGroups) {
        if (isPolicyView) policyOriginId(groups.firstOrNull { it.id == selectedGroupId }, policyGroups) else 0L
    }
    val primaryPolicyTag = if (isPolicyView) {
        runtimeGroups.firstOrNull()?.tag.takeIf { isViewingActiveGroup }
            ?: policyGroups.firstOrNull { it.originGroupId == viewedOriginId && !it.hidden }?.tag
    } else {
        null
    }
    LaunchedEffect(primaryPolicyTag) {
        if (primaryPolicyTag != null && expandedPolicyTags.isEmpty()) {
            expandedPolicyTags = setOf(primaryPolicyTag)
        }
    }
    LaunchedEffect(focusedPolicyGroupTag) {
        if (!focusedPolicyGroupTag.isNullOrBlank()) {
            expandedPolicyTags = expandedPolicyTags + focusedPolicyGroupTag
        }
    }
    val profileById = remember(profiles) { profiles.associateBy { it.id } }

    val profilesByGroup = remember(profiles, isPolicyView) {
        if (isPolicyView) emptyMap() else profiles.groupBy { it.groupId }
    }

    val groupTabItems = remember(groups) {
        groups.map { PrismTabItem(value = it.id, label = it.name) }
    }

    val selectedGroupIndex = remember(groups, selectedGroupId) {
        groups.indexOfFirst { it.id == selectedGroupId }.coerceAtLeast(0)
    }

    val pagerState = rememberPagerState(
        initialPage = selectedGroupIndex,
        pageCount = { groups.size.coerceAtLeast(1) },
    )
    var pendingTargetPage by remember { mutableStateOf<Int?>(null) }
    val latestGroups by rememberUpdatedState(groups)
    val latestSelectedGroupId by rememberUpdatedState(selectedGroupId)
    val latestOnSelectGroup by rememberUpdatedState(onSelectGroup)

    // Sync user horizontal swipe -> top tab bar selection (ignoring intermediate programmatic pages)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            if (pendingTargetPage != null) return@collect
            val targetGroup = latestGroups.getOrNull(page) ?: return@collect
            if (targetGroup.id != latestSelectedGroupId) {
                latestOnSelectGroup(targetGroup.id)
            }
        }
    }

    // Single source of truth for programmatic group jumps (top tab tap, Dashboard jump, group delete)
    LaunchedEffect(selectedGroupIndex, groups.size) {
        if (groups.isNotEmpty() && selectedGroupIndex in groups.indices) {
            if (pagerState.currentPage != selectedGroupIndex) {
                pendingTargetPage = selectedGroupIndex
                try {
                    val dist = abs(pagerState.currentPage - selectedGroupIndex)
                    if (dist <= 3) {
                        pagerState.animateScrollToPage(
                            page = selectedGroupIndex,
                            animationSpec = spring(dampingRatio = 0.90f, stiffness = 420f),
                        )
                    } else {
                        pagerState.scrollToPage(selectedGroupIndex)
                    }
                } finally {
                    pendingTargetPage = null
                }
            }
        }
    }

    val headerHazeState = hazeState
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val showGroupTabBar = if (isPolicyView) groupTabItems.size > 1 else groupTabItems.isNotEmpty()
    val fallbackHeaderTop = statusBarTop + PrismHeaderDefaults.ContentHeight +
        (if (showGroupTabBar) 46.dp else 0.dp) +
        (if (searchVisible) 54.dp else 0.dp)
    val contentTopPadding = if (headerHeightPx > 0) {
        with(density) { headerHeightPx.toDp() } + 4.dp
    } else {
        fallbackHeaderTop + 4.dp
    }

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
            if (groups.isEmpty()) {
                if (isPolicyView) {
                    PolicyGroupsContent(
                        models = rememberPolicyGroupModels(
                            persistedGroups = policyGroups.filter { it.originGroupId == 0L },
                            runtimeGroups = if (isViewingActiveGroup) runtimeGroups else emptyList(),
                            profiles = profiles,
                            decodeConfig = decodeConfig,
                            stripEmojis = stripGroupEmojis,
                            isEnglish = isEnglish,
                            activeSubGroupId = selectedGroupId,
                            ruleCountByGroupTag = ruleCountByGroupTag,
                        ),
                        profileById = profileById,
                        onConsumeFocus = onConsumeFocusedPolicyGroup,
                        isCoreRunning = isCoreRunning,
                        isDirectMode = isDirectMode,
                        gridColumns = 2,
                        searchQuery = searchQuery,
                        testingGroupTags = testingGroupTags,
                        testingProfileIds = testingProfileIds,
                        expandedGroupTags = expandedPolicyTags,
                        focusedGroupTag = focusedPolicyGroupTag,
                        contentTopPadding = contentTopPadding,
                        contentBottomPadding = navBarBottom + if (showFloatingTestFab) 148.dp else 104.dp,
                        isEnglish = isEnglish,
                        onHeaderBlurNeededChanged = { policyHeaderNeedsBlur = it },
                        onToggleExpanded = { tag ->
                            expandedPolicyTags = if (tag in expandedPolicyTags) {
                                expandedPolicyTags - tag
                            } else {
                                expandedPolicyTags + tag
                            }
                        },
                        onSelectOutbound = { gTag, targetTag -> onSelectPolicyOutbound(gTag, targetTag, -1L) },
                        onTestGroup = onTestPolicyGroup,
                        onApplyTemplate = onApplyPolicyTemplate,
                        onCreateGroup = {
                            onOpenPolicyGroupEditor(
                                com.hacrubin.hacbox.data.model.PolicyGroupDto(
                                    type = "selector",
                                    sourceGroupIds = listOf(-1L),
                                    includeAllNodes = true,
                                ),
                            )
                        },
                        onEditGroup = { onOpenPolicyGroupEditor(it) },
                        onDeleteGroup = onDeletePolicyGroup,
                        onTestSingleProfile = onTestSingle,
                        onEditProfile = onEditProfile,
                        onCopyShareLink = onCopyShareLink,
                        onDeleteProfile = onDeleteProfile,
                        onDirectModeTapHint = onDirectModeTapHint,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = 32.dp,
                                end = 32.dp,
                                top = contentTopPadding + 48.dp,
                                bottom = navBarBottom + 104.dp,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = strings.noNodesYet,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = strings.noNodesHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            )
                        }
                    }
                }
            } else {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    userScrollEnabled = groups.size > 1,
                    key = { page -> groups.getOrNull(page)?.id ?: page.toLong() },
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val pageGroup = groups.getOrNull(page)
                    val pageGroupId = pageGroup?.id ?: -1L
                    if (isPolicyView) {
                        // Only compose the current page at rest. Keep the outgoing
                        // page through the spring's last few pixels of movement.
                        val visible by remember(pagerState, page) {
                            derivedStateOf {
                                page == pagerState.currentPage || (pagerState.isScrollInProgress &&
                                    (page == pagerState.settledPage ||
                                        pagerState.layoutInfo.visiblePagesInfo.any { it.index == page }))
                            }
                        }
                        if (!visible) return@HorizontalPager
                        val isPageActive = pageGroupId == activeSubGroupId
                        val pageOriginId = remember(pageGroup, policyGroups) {
                            policyOriginId(pageGroup, policyGroups)
                        }
                        val pageScopedGroups = remember(policyGroups, pageOriginId) {
                            policyGroups.filter { it.originGroupId == pageOriginId }
                        }
                        PolicyGroupsContent(
                            models = rememberPolicyGroupModels(
                                persistedGroups = pageScopedGroups,
                                runtimeGroups = if (isPageActive) runtimeGroups else emptyList(),
                                profiles = profiles,
                                decodeConfig = decodeConfig,
                                stripEmojis = stripGroupEmojis,
                                isEnglish = isEnglish,
                                activeSubGroupId = pageGroupId,
                                ruleCountByGroupTag = if (pageGroupId == selectedGroupId) ruleCountByGroupTag else emptyMap(),
                            ),
                            profileById = profileById,
                            onConsumeFocus = onConsumeFocusedPolicyGroup,
                            isCoreRunning = isCoreRunning && isPageActive,
                            isDirectMode = isDirectMode,
                            gridColumns = 2,
                            searchQuery = searchQuery,
                            testingGroupTags = if (isPageActive) testingGroupTags else emptySet(),
                            testingProfileIds = testingProfileIds,
                            expandedGroupTags = expandedPolicyTags,
                            focusedGroupTag = focusedPolicyGroupTag?.takeIf {
                                pageGroupId == selectedGroupId && page == pagerState.currentPage
                            },
                            contentTopPadding = contentTopPadding,
                            contentBottomPadding = navBarBottom + if (showFloatingTestFab) 148.dp else 104.dp,
                            isEnglish = isEnglish,
                            onHeaderBlurNeededChanged = { needed ->
                                if (page == pagerState.currentPage) policyHeaderNeedsBlur = needed
                            },
                            onToggleExpanded = { tag ->
                                expandedPolicyTags = if (tag in expandedPolicyTags) {
                                    expandedPolicyTags - tag
                                } else {
                                    expandedPolicyTags + tag
                                }
                            },
                            onSelectOutbound = { gTag, targetTag ->
                                onSelectPolicyOutbound(gTag, targetTag, pageGroupId)
                            },
                            onTestGroup = { gTag ->
                                if (isPageActive && isCoreRunning) {
                                    onTestPolicyGroup(gTag)
                                } else if (pageGroupId > 0L) {
                                    onTestAllInGroup(pageGroupId)
                                }
                            },
                            onApplyTemplate = onApplyPolicyTemplate,
                            onCreateGroup = {
                                onOpenPolicyGroupEditor(
                                    com.hacrubin.hacbox.data.model.PolicyGroupDto(
                                        type = "selector",
                                        sourceGroupIds = listOf(if (pageOriginId > 0L) pageOriginId else -1L),
                                        includeAllNodes = true,
                                        originGroupId = pageOriginId,
                                    ),
                                )
                            },
                            onEditGroup = { onOpenPolicyGroupEditor(it) },
                            onDeleteGroup = onDeletePolicyGroup,
                            onTestSingleProfile = onTestSingle,
                            onEditProfile = onEditProfile,
                            onCopyShareLink = onCopyShareLink,
                            onDeleteProfile = onDeleteProfile,
                            onDirectModeTapHint = onDirectModeTapHint,
                        )
                    } else {
                    val pageRawProfiles = remember(profilesByGroup, pageGroup?.id) {
                        if (pageGroup != null) profilesByGroup[pageGroup.id].orEmpty() else emptyList()
                    }
                    val displayedProfiles = remember(pageRawProfiles, searchQuery, sortMode) {
                        val filtered = if (searchQuery.isBlank()) {
                            pageRawProfiles
                        } else {
                            val q = searchQuery.trim().lowercase()
                            pageRawProfiles.filter {
                                it.name.lowercase().contains(q) ||
                                    it.server.lowercase().contains(q) ||
                                    it.protocolEnum.displayName.lowercase().contains(q)
                            }
                        }
                        when (sortMode) {
                            ProxySortMode.DEFAULT -> filtered
                            ProxySortMode.LATENCY_ASC -> filtered.sortedBy {
                                when {
                                    it.latencyMs > 0 -> it.latencyMs
                                    it.latencyMs < 0 -> Int.MAX_VALUE - 1
                                    else -> Int.MAX_VALUE
                                }
                            }
                            ProxySortMode.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
                        }
                    }

                    val gridState = rememberLazyGridState()
                    LaunchedEffect(page, pagerState.currentPage, displayedProfiles.isEmpty(), gridState) {
                        if (page == pagerState.currentPage) {
                            if (displayedProfiles.isEmpty()) {
                                nodesHeaderNeedsBlur = false
                            } else {
                                snapshotFlow { gridState.canScrollBackward }.collect { nodesHeaderNeedsBlur = it }
                            }
                        }
                    }

                    if (displayedProfiles.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    start = 32.dp,
                                    end = 32.dp,
                                    top = contentTopPadding + 48.dp,
                                    bottom = navBarBottom + 104.dp,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = strings.noNodesYet,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = strings.noNodesHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                )
                            }
                        }
                    } else {
                        val cardShape = remember { RoundedCornerShape(20.dp) }
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(gridColumns.coerceIn(1, 2)),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = contentTopPadding,
                                bottom = navBarBottom + if (showFloatingTestFab) 148.dp else 104.dp,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .prismVerticalOverscroll(),
                        ) {
                        items(displayedProfiles, key = { it.id }) { profile ->
                    var menuOpen by remember { mutableStateOf(false) }
                    val isSelected = !isDirectMode && profile.id == selectedProfileId
                    val isTesting = testingProfileIds.contains(profile.id)

                    val cardBg by animateColorAsState(
                        targetValue = if (isSelected) {
                            MaterialTheme.colorScheme.primary.copy(
                                alpha = if (surfaces.isDark) 0.15f else 0.10f,
                            ).compositeOver(surfaces.card)
                        } else {
                            surfaces.card
                        },
                        animationSpec = tween(180),
                        label = "proxyCardBg",
                    )
                    val titleColor by animateColorAsState(
                        targetValue = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        animationSpec = tween(180),
                        label = "proxyTitle",
                    )

                    Box {
                        Surface(
                            shape = cardShape,
                            color = cardBg,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    alpha = if (isDirectMode) 0.66f else 1f
                                }
                                .then(
                                    if (!surfaces.isDark) {
                                        Modifier.shadow(
                                            elevation = 7.dp,
                                            shape = cardShape,
                                            clip = false,
                                            ambientColor = Color.Black.copy(alpha = 0.04f),
                                            spotColor = Color.Black.copy(alpha = 0.08f),
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .clip(cardShape)
                                .prismCombinedPressable(
                                    scaleDown = if (isDirectMode) 0.985f else 0.968f,
                                    onLongClick = { menuOpen = true },
                                    onClick = {
                                        if (isDirectMode) {
                                            HacHaptics.selectTick(view)
                                            onDirectModeTapHint()
                                        } else {
                                            if (!isSelected) {
                                                HacHaptics.selectTick(view)
                                            }
                                            onSelectProfile(profile)
                                        }
                                    },
                                ),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (isSelected) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.primary),
                                            )
                                        }
                                        Text(
                                            text = profile.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = titleColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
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

                                val isChainProfile = profile.protocolEnum == com.hacrubin.hacbox.data.model.ProxyProtocol.CHAIN
                                val chainCfg = remember(profile.id, profile.configJson, isChainProfile) {
                                    if (isChainProfile) decodeConfig(profile) else null
                                }
                                val missingLabel = if (isEnglish) "Missing node" else "已失效节点"
                                val hasMissingHop = isChainProfile && chainCfg != null && chainCfg.chainHops.any { hop ->
                                    val t = hop.trim()
                                    t.startsWith("node:") && t.removePrefix("node:").toLongOrNull()?.let { profileById[it] } == null
                                }
                                val chainSubText = if (isChainProfile && chainCfg != null && chainCfg.chainHops.isNotEmpty()) {
                                    chainCfg.chainHops.joinToString(" → ") { hop ->
                                        val t = hop.trim()
                                        when {
                                            t.startsWith("node:") -> t.removePrefix("node:").toLongOrNull()
                                                ?.let { profileById[it]?.name }
                                                ?.let { com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(it, stripGroupEmojis) }
                                                ?: missingLabel
                                            t.startsWith("pg:") -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(
                                                t.removePrefix("pg:"),
                                                stripGroupEmojis,
                                            )
                                            else -> t
                                        }
                                    }
                                } else {
                                    ""
                                }
                                if (gridColumns == 1 || isChainProfile) {
                                    val subText = if (isChainProfile) chainSubText else "${profile.server}:${profile.serverPort}"
                                    if (subText.isNotBlank()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = subText,
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                                            color = if (hasMissingHop) {
                                                if (surfaces.isDark) Color(0xFFFF7A70) else Color(0xFFC53929)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (isChainProfile) "CHAIN" else profile.protocolEnum.shortTag,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            letterSpacing = 0.2.sp,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .prismPressable(scaleDown = 0.90f) {
                                                HacHaptics.actionConfirm(view)
                                                onTestSingle(profile)
                                            }
                                            .padding(horizontal = 2.dp, vertical = 1.dp),
                                    ) {
                                        com.hacrubin.hacbox.ui.components.QuietLatencyText(
                                            latencyMs = profile.latencyMs,
                                            testing = isTesting,
                                            timeoutLabel = strings.timeout,
                                            fallbackText = "--",
                                            fontSizeSp = 11f,
                                        )
                                    }
                                }
                            }
                        }

                        if (menuOpen) {
                            PrismPopoverMenu(
                                expanded = true,
                                onDismissRequest = { menuOpen = false },
                                offset = IntOffset(0, 96),
                                actions = listOf(
                                    PrismMenuAction(
                                        title = strings.testLatency,
                                        glyph = HacGlyph.Bolt,
                                        onClick = { onTestSingle(profile) },
                                    ),
                                    PrismMenuAction(
                                        title = strings.editProfile,
                                        glyph = HacGlyph.Edit,
                                        onClick = { onEditProfile(profile) },
                                    ),
                                    PrismMenuAction(
                                        title = strings.copyShareLink,
                                        glyph = HacGlyph.Copy,
                                        onClick = { onCopyShareLink(profile) },
                                    ),
                                    PrismMenuAction(
                                        title = strings.delete,
                                        glyph = HacGlyph.Delete,
                                        destructive = true,
                                        onClick = { onDeleteProfile(profile) },
                                    ),
                                ),
                            )
                        }
                    }
                }
                    }
                    }
                }
            }
        }
        }

        // Progressive frosted-blur header + expandable search & group tabs
        PrismFloatingHeader(
            hazeState = headerHazeState,
            hazeSourceKey = hazeSourceKey,
            blurAllowed = isActiveTab && (if (isPolicyView) policyHeaderNeedsBlur else nodesHeaderNeedsBlur),
            modifier = Modifier.align(Alignment.TopCenter),
            onHeaderHeightChanged = { headerHeightPx = it },
            leading = {
                Text(
                    text = strings.proxiesTitle,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                )
            },
            actions = {
                PrismTopIconButton(
                    glyph = if (searchVisible) HacGlyph.Close else HacGlyph.Search,
                    contentDescription = strings.search,
                    highlighted = searchVisible,
                    onClick = {
                        searchVisible = !searchVisible
                        if (!searchVisible) searchQuery = ""
                    },
                )
                if (!isPolicyView) {
                    PrismTopIconButton(
                        glyph = if (gridColumns <= 1) HacGlyph.List else HacGlyph.Cols2,
                        contentDescription = null,
                        onClick = onToggleGridColumns,
                    )
                }
                if (!showFloatingTestFab) {
                    PrismTopIconButton(
                        glyph = HacGlyph.Bolt,
                        contentDescription = strings.testLatency,
                        tint = MaterialTheme.colorScheme.primary,
                        onClick = {
                            HacHaptics.actionConfirm(view)
                            if (isPolicyView && isViewingActiveGroup && isCoreRunning) {
                                primaryPolicyTag?.let(onTestPolicyGroup)
                                    ?: onTestAllInGroup(selectedGroupId)
                            } else {
                                onTestAllInGroup(selectedGroupId)
                            }
                        },
                    )
                }
                Box {
                    PrismTopIconButton(
                        glyph = HacGlyph.More,
                        contentDescription = null,
                        highlighted = overflowExpanded,
                        onClick = { overflowExpanded = true },
                    )
                    if (overflowExpanded) {
                        val activeGroup = groups.firstOrNull { it.id == selectedGroupId }
                        val importFileItem = fileActions.importAction(
                            strings,
                            activeGroup,
                            importAsNewGroup = isPolicyView || activeGroup == null,
                        )
                        val exportSubItems = activeGroup?.let { grp ->
                            buildList {
                                if (!isPolicyView) {
                                    add(
                                        PrismMenuAction(
                                            title = strings.exportAllNodes,
                                            glyph = HacGlyph.Copy,
                                            onClick = { onExportAllNodes(selectedGroupId) },
                                        ),
                                    )
                                }
                                addAll(fileActions.exportSubActions(strings, grp, includePolicies = isPolicyView))
                            }
                        }.orEmpty()
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { overflowExpanded = false },
                            offset = IntOffset(0, 126),
                            actions = if (isPolicyView) {
                                buildList {
                                    add(
                                        PrismMenuAction(
                                            title = when {
                                                isEnglish -> "New Policy Group"
                                                isZhTw -> "新建策略組"
                                                else -> "新建策略组"
                                            },
                                            glyph = HacGlyph.Add,
                                            onClick = {
                                                onOpenPolicyGroupEditor(
                                                    com.hacrubin.hacbox.data.model.PolicyGroupDto(
                                                        type = "selector",
                                                        sourceGroupIds = listOf(if (viewedOriginId > 0L) viewedOriginId else -1L),
                                                        includeAllNodes = true,
                                                        originGroupId = viewedOriginId,
                                                    ),
                                                )
                                            },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.newNodeTitle,
                                            glyph = HacGlyph.Edit,
                                            onClick = { onCreateNewProfile(selectedGroupId) },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = when {
                                                isEnglish -> "New Chain Proxy"
                                                isZhTw -> "新建鏈式代理"
                                                else -> "新建链式代理"
                                            },
                                            glyph = HacGlyph.Link,
                                            onClick = { onCreateNewChainProfile(selectedGroupId) },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.importMenuTitle,
                                            glyph = HacGlyph.Download,
                                            subActions = listOf(
                                                PrismMenuAction(
                                                    title = strings.scanQrCode,
                                                    glyph = HacGlyph.QrCode,
                                                    onClick = { onScanQrCode(selectedGroupId) },
                                                ),
                                                importFileItem,
                                            ),
                                        ),
                                    )
                                    if (exportSubItems.isNotEmpty()) {
                                        add(
                                            PrismMenuAction(
                                                title = strings.exportMenuTitle,
                                                glyph = HacGlyph.Export,
                                                subActions = exportSubItems,
                                            ),
                                        )
                                    }
                                    add(
                                        PrismMenuAction(
                                            title = when {
                                                isEnglish -> "Hide Leading Emoji"
                                                isZhTw -> "淨化組名 Emoji"
                                                else -> "净化组名 Emoji"
                                            },
                                            glyph = HacGlyph.Check,
                                            selected = stripGroupEmojis,
                                            onClick = onToggleStripGroupEmojis,
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = when {
                                                isEnglish -> "Reset Preset"
                                                isZhTw -> "恢復預設範本"
                                                else -> "恢复默认模板"
                                            },
                                            glyph = HacGlyph.Sync,
                                            onClick = onApplyPolicyTemplate,
                                        ),
                                    )
                                }
                            } else {
                                buildList {
                                    add(
                                        PrismMenuAction(
                                            title = strings.sortMenuTitle,
                                            glyph = HacGlyph.Sort,
                                            subActions = listOf(
                                                PrismMenuAction(
                                                    title = strings.defaultOrder,
                                                    selected = sortMode == ProxySortMode.DEFAULT,
                                                    onClick = { onSelectSortMode(ProxySortMode.DEFAULT) },
                                                ),
                                                PrismMenuAction(
                                                    title = strings.sortByLatency,
                                                    selected = sortMode == ProxySortMode.LATENCY_ASC,
                                                    onClick = { onSelectSortMode(ProxySortMode.LATENCY_ASC) },
                                                ),
                                                PrismMenuAction(
                                                    title = strings.sortByName,
                                                    selected = sortMode == ProxySortMode.NAME_ASC,
                                                    onClick = { onSelectSortMode(ProxySortMode.NAME_ASC) },
                                                ),
                                            ),
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.nodeManageMenuTitle,
                                            glyph = HacGlyph.Tune,
                                            subActions = listOf(
                                                PrismMenuAction(
                                                    title = strings.deduplicateNodes,
                                                    onClick = { onDeduplicateNodes(selectedGroupId) },
                                                ),
                                                PrismMenuAction(
                                                    title = strings.clearTestResults,
                                                    onClick = { onClearLatencies(selectedGroupId) },
                                                ),
                                                PrismMenuAction(
                                                    title = strings.deleteTimedOutNodes,
                                                    onClick = { onRemoveFailed(selectedGroupId) },
                                                ),
                                            ),
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.newNodeTitle,
                                            glyph = HacGlyph.Add,
                                            onClick = { onCreateNewProfile(selectedGroupId) },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = when {
                                                isEnglish -> "New Chain Proxy"
                                                isZhTw -> "新建鏈式代理"
                                                else -> "新建链式代理"
                                            },
                                            glyph = HacGlyph.Link,
                                            onClick = { onCreateNewChainProfile(selectedGroupId) },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.importMenuTitle,
                                            glyph = HacGlyph.Download,
                                            subActions = listOf(
                                                PrismMenuAction(
                                                    title = strings.scanQrCode,
                                                    glyph = HacGlyph.QrCode,
                                                    onClick = { onScanQrCode(selectedGroupId) },
                                                ),
                                                PrismMenuAction(
                                                    title = strings.importFromClipboard,
                                                    glyph = HacGlyph.Clipboard,
                                                    onClick = { onImportClipboard(selectedGroupId) },
                                                ),
                                                importFileItem,
                                            ),
                                        ),
                                    )
                                    if (exportSubItems.isNotEmpty()) {
                                        add(
                                            PrismMenuAction(
                                                title = strings.exportMenuTitle,
                                                glyph = HacGlyph.Export,
                                                subActions = exportSubItems,
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            },
            subHeader = {
                AnimatedVisibility(
                    visible = searchVisible,
                    enter = PrismMotion.expandEnter,
                    exit = PrismMotion.shrinkExit,
                ) {
                    PrismSearchBar(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = strings.filterNodesPlaceholder,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                if (showGroupTabBar) {
                    PrismScrollableTabBar(
                        items = groupTabItems,
                        selected = selectedGroupId,
                        pagePositionProvider = {
                            pagerState.currentPage + pagerState.currentPageOffsetFraction
                        },
                        onSelect = onSelectGroup,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            },
        )

        if (showFloatingTestFab) {
            val isTestingAny = testingGroupTags.isNotEmpty() || testingProfileIds.isNotEmpty()
            val primary = MaterialTheme.colorScheme.primary
            val onPrimary = MaterialTheme.colorScheme.onPrimary
            Surface(
                shape = CircleShape,
                color = primary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 20.dp, bottom = 86.dp)
                    .size(50.dp)
                    .shadow(
                        elevation = if (surfaces.isDark) 8.dp else 12.dp,
                        shape = CircleShape,
                        clip = false,
                        ambientColor = primary.copy(alpha = 0.24f),
                        spotColor = primary.copy(alpha = 0.36f),
                    )
                    .clip(CircleShape)
                    .prismPressable(scaleDown = 0.90f) {
                        HacHaptics.actionConfirm(view)
                        if (isPolicyView && isViewingActiveGroup && isCoreRunning) {
                            primaryPolicyTag?.let(onTestPolicyGroup)
                                ?: onTestAllInGroup(selectedGroupId)
                        } else {
                            onTestAllInGroup(selectedGroupId)
                        }
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isTestingAny) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = onPrimary,
                        )
                    } else {
                        HacIcon(
                            glyph = HacGlyph.Bolt,
                            size = 22.dp,
                            tint = onPrimary,
                            filled = true,
                        )
                    }
                }
            }
        }
    }
}
