package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.CoreLogEntry
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
fun LogsScreen(
    logsFlow: StateFlow<List<CoreLogEntry>>,
    onAttachLogs: () -> Unit = {},
    onDetachLogs: () -> Unit = {},
    onClearLogs: () -> Unit,
    onCopyLogs: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val levels = remember { listOf("ALL", "ERROR", "WARN", "INFO", "DEBUG") }
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { levels.size },
    )
    val selectedLevel = levels[pagerState.currentPage.coerceIn(0, levels.lastIndex)]

    // Hydrate from Go's O(1) ring buffer & subscribe immediately while foregrounded
    // without blocking initial display on the 460ms page settle delay.
    var logs by remember { mutableStateOf(logsFlow.value) }
    LaunchedEffect(logsFlow, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            onAttachLogs()
            try {
                logsFlow.collect { logs = it }
            } finally {
                onDetachLogs()
            }
        }
    }

    // Pre-bucket reversed log lists once per snapshot so swiping across tabs is O(1)
    val logsByLevel = remember(logs) {
        val reversedAll = logs.asReversed()
        val grouped = reversedAll.groupBy { it.levelTag }
        levels.associateWith { level ->
            if (level == "ALL") reversedAll else grouped[level].orEmpty()
        }
    }
    val activeCount = logsByLevel[selectedLevel]?.size ?: 0

    val headerHazeState = remember { HazeState() }
    var headerNeedsBlur by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val contentTopPadding = if (headerHeightPx > 0) {
        with(density) { headerHeightPx.toDp() } + 8.dp
    } else {
        statusBarTop + PrismHeaderDefaults.ContentHeight + 68.dp
    }
    val cardShape = remember { RoundedCornerShape(14.dp) }
    val badgeShape = remember { RoundedCornerShape(5.dp) }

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
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                key = { idx -> levels[idx] },
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val level = levels[page]
                val pageLogs = logsByLevel[level].orEmpty()
                val pageListState = rememberLazyListState()
                LaunchedEffect(page, pagerState.currentPage, pageLogs.isEmpty(), pageListState) {
                    if (page == pagerState.currentPage) {
                        if (pageLogs.isEmpty()) {
                            headerNeedsBlur = false
                        } else {
                            snapshotFlow { pageListState.canScrollBackward }.collect { headerNeedsBlur = it }
                        }
                    }
                }
                if (pageLogs.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = contentTopPadding, bottom = navBarBottom + 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = strings.noLogOutput,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = pageListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .prismVerticalOverscroll(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = contentTopPadding,
                            bottom = navBarBottom + 28.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(pageLogs, key = { it.id }, contentType = { "log" }) { entry ->
                            val color = when (entry.levelTag) {
                                "ERROR" -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
                                "WARN" -> if (surfaces.isDark) Color(0xFFFFAA33) else Color(0xFFD97706)
                                "DEBUG", "TRACE" -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.primary
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(cardShape)
                                    .background(surfaces.card)
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .background(
                                                color.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f),
                                                badgeShape,
                                            )
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            text = entry.levelTag,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 10.sp,
                                            color = color,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = FormatUtils.formatTime(entry.timestampMs),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = entry.message,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = "${strings.coreLogsPageTitle} ($activeCount)",
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            onHeaderHeightChanged = { headerHeightPx = it },
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Copy,
                    contentDescription = null,
                    enabled = logs.isNotEmpty(),
                    onClick = {
                        val dump = logs.joinToString("\n") {
                            "[${FormatUtils.formatTime(it.timestampMs)}] [${it.levelTag}] ${it.message}"
                        }
                        onCopyLogs(dump)
                    },
                )
                PrismTopIconButton(
                    glyph = HacGlyph.Delete,
                    contentDescription = null,
                    enabled = logs.isNotEmpty(),
                    onClick = onClearLogs,
                )
            },
            subHeader = {
                PrismSegmentedControl(
                    options = levels,
                    selected = selectedLevel,
                    labelOf = { if (it == "ALL") strings.levelAll else it },
                    onSelect = { level ->
                        val target = levels.indexOf(level).coerceAtLeast(0)
                        scope.launch {
                            pagerState.animateScrollToPage(
                                page = target,
                                animationSpec = spring(dampingRatio = 0.90f, stiffness = 420f),
                            )
                        }
                    },
                    trackColor = if (surfaces.isDark) surfaces.block else surfaces.inset,
                    pagePositionProvider = {
                        pagerState.currentPage + pagerState.currentPageOffsetFraction
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            },
        )
    }
}
