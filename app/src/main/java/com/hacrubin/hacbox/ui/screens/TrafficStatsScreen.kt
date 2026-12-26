package com.hacrubin.hacbox.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.hacrubin.hacbox.data.db.AppTrafficDailyEntity
import com.hacrubin.hacbox.data.db.DomainTrafficDailyEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.TrafficHourlyEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.service.CoreController
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.LocalPrismPageSettledState
import com.hacrubin.hacbox.ui.components.PrismConfirmDialog
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

private enum class TrafficPeriod { DAY, WEEK, MONTH }
private enum class TrafficRankTab { APPS, DOMAINS, NODES }

internal data class TrafficQuery(
    val from: String,
    val through: String,
    val proxy: Boolean,
    val direct: Boolean,
    val minBytes: Long,
    val hasHistory: Boolean,
)

private data class TrafficOverviewState(
    val proxyTotal: Long = 0L,
    val directTotal: Long = 0L,
    val downTotal: Long = 0L,
    val upTotal: Long = 0L,
    val periodTotal: Long = 0L,
    val buckets: List<ChartBucket> = emptyList(),
    val appRanking: List<AppTrafficAgg> = emptyList(),
    val maxAppBytes: Long = 1L,
)

private data class ChartBucket(
    val key: String,
    val label: String,
    val proxyBytes: Long,
    val directBytes: Long,
) {
    val totalBytes: Long get() = proxyBytes + directBytes
}

private data class AppTrafficAgg(
    val packageName: String,
    val proxyUp: Long,
    val proxyDown: Long,
    val directUp: Long,
    val directDown: Long,
) {
    val proxyTotal: Long get() = proxyUp + proxyDown
    val directTotal: Long get() = directUp + directDown
    val downTotal: Long get() = proxyDown + directDown
    val upTotal: Long get() = proxyUp + directUp
    val totalBytes: Long get() = proxyTotal + directTotal
}

private data class DomainTrafficAgg(
    val domain: String,
    val proxyUp: Long,
    val proxyDown: Long,
    val directUp: Long,
    val directDown: Long,
) {
    val proxyTotal: Long get() = proxyUp + proxyDown
    val directTotal: Long get() = directUp + directDown
    val downTotal: Long get() = proxyDown + directDown
    val upTotal: Long get() = proxyUp + directUp
    val totalBytes: Long get() = proxyTotal + directTotal
}

// Each range owns its own state. A previous collector cannot publish into the
// next range, and a null result means Room has not delivered the first rows yet.
@Composable
private fun <T> Flow<List<T>>.collectTrafficRows(): List<T>? {
    val owner = LocalLifecycleOwner.current
    val source = this
    val rows = remember(source) { mutableStateOf<List<T>?>(null) }
    LaunchedEffect(source, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            source.collect { rows.value = it }
        }
    }
    return rows.value
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrafficStatsScreen(
    coreController: CoreController,
    repository: HacBoxRepository,
    settings: AppSettings,
    profiles: List<ProxyProfileEntity>,
    onUpdateTrafficFilters: (includeProxy: Boolean, includeDirect: Boolean, minBytes: Long) -> Unit = { _, _, _ -> },
    onClearAllTraffic: () -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val primary = MaterialTheme.colorScheme.primary
    // Soft tonal tint derived from active theme primary (monochrome Prism harmony across all palettes)
    val directAccent = if (surfaces.isDark) {
        lerp(primary, surfaces.block, 0.44f)
    } else {
        lerp(primary, Color.White, 0.54f)
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    val includeProxy = settings.trafficIncludeProxy || !settings.trafficIncludeDirect
    val includeDirect = settings.trafficIncludeDirect || !settings.trafficIncludeProxy
    val minBytesThreshold = settings.trafficMinBytes.coerceAtLeast(0L)

    val coreState by coreController.coreState.collectAsStateWithLifecycle()

    var period by remember { mutableStateOf(TrafficPeriod.DAY) }
    var rankTab by remember { mutableStateOf(TrafficRankTab.APPS) }
    var expandedKey by remember { mutableStateOf<String?>(null) }
    var selectedBarIdx by remember { mutableStateOf<Int?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var thresholdDialogOpen by remember { mutableStateOf(false) }
    var clearConfirmOpen by remember { mutableStateOf(false) }

    // Keep date key fresh even if the screen stays open across midnight.
    // Defer the initial forced DB flush past the page slide transition so Room doesn't double-emit mid-animation.
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(coreController, lifecycleOwner, coreState) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(PrismMotion.PageSettleBufferMs)
            while (true) {
                val nowDate = LocalDate.now()
                if (nowDate != today) today = nowDate
                if (coreState == CoreState.RUNNING) {
                    coreController.flushAppTrafficNow()
                }
                delay(5000L)
            }
        }
    }

    val isoFmt = DateTimeFormatter.ISO_LOCAL_DATE
    val shortDateFmt = remember { DateTimeFormatter.ofPattern("M/d") }
    val todayKey = remember(today) { today.format(isoFmt) }
    val weekStartKey = remember(today) { today.minusDays(6).format(isoFmt) }
    val monthStartKey = remember(today) { today.minusDays(29).format(isoFmt) }
    val startKey = when (period) {
        TrafficPeriod.DAY -> todayKey
        TrafficPeriod.WEEK -> weekStartKey
        TrafficPeriod.MONTH -> monthStartKey
    }

    // Keep the three rankings warm for this range. Tabs only select which rows to render.
    val dailyRows = remember(repository, startKey) {
        repository.observeAppTrafficDailySince(startKey)
    }.collectTrafficRows()
    val domainDailyRows = remember(repository, startKey) {
        repository.observeDomainTrafficDailySince(startKey)
    }.collectTrafficRows()
    val nodeDailyRows = remember(repository, startKey) {
        repository.observeNodeTrafficDailySince(startKey)
    }.collectTrafficRows()
    val hourlyRows = if (period == TrafficPeriod.DAY) {
        remember(repository, todayKey) {
            repository.observeTrafficHourlyForDay(todayKey)
        }.collectTrafficRows()
    } else {
        emptyList()
    }

    val hasAnyHistory by remember(repository) {
        repository.observeHasAnyTrafficHistory()
    }.collectAsStateWithLifecycle(initialValue = null)

    LaunchedEffect(period) {
        selectedBarIdx = null
        expandedKey = null
    }

    // Only a confirmed clear invalidates all rankings. Initial history detection
    // need not block a table that has already emitted its own rows.
    val query = TrafficQuery(startKey, todayKey, includeProxy, includeDirect, minBytesThreshold, hasAnyHistory != false)
    var overviewResult by remember(period, query) { mutableStateOf<TrafficOverviewState?>(null) }
    LaunchedEffect(period, query, dailyRows, hourlyRows) {
        if (!query.hasHistory || dailyRows == null || hourlyRows == null) return@LaunchedEffect
        overviewResult = withContext(Dispatchers.Default) {
            ensureActive()
            val activeDaily = dailyRows.filter { it.dayKey in startKey..todayKey }
            var totalProxyUp = 0L
            var totalProxyDown = 0L
            var totalDirectUp = 0L
            var totalDirectDown = 0L
            val grouped = LinkedHashMap<String, LongArray>()
            for (row in activeDaily) {
                val acc = grouped.getOrPut(row.packageName) { LongArray(4) }
                if (includeProxy) {
                    totalProxyUp += row.proxyUp
                    totalProxyDown += row.proxyDown
                    acc[0] += row.proxyUp
                    acc[1] += row.proxyDown
                }
                if (includeDirect) {
                    totalDirectUp += row.directUp
                    totalDirectDown += row.directDown
                    acc[2] += row.directUp
                    acc[3] += row.directDown
                }
            }
            val proxyTotal = totalProxyUp + totalProxyDown
            val directTotal = totalDirectUp + totalDirectDown
            val downTotal = totalProxyDown + totalDirectDown
            val upTotal = totalProxyUp + totalDirectUp
            val periodTotal = proxyTotal + directTotal

            val buckets = when (period) {
                TrafficPeriod.DAY -> {
                    val byHour = hourlyRows.associateBy { it.hour }
                    (0..23).map { h ->
                        val row: TrafficHourlyEntity? = byHour[h]
                        ChartBucket(
                            key = "%02d:00".format(h),
                            label = "%02d".format(h),
                            proxyBytes = if (includeProxy) (row?.proxyUp ?: 0L) + (row?.proxyDown ?: 0L) else 0L,
                            directBytes = if (includeDirect) (row?.directUp ?: 0L) + (row?.directDown ?: 0L) else 0L,
                        )
                    }
                }
                TrafficPeriod.WEEK, TrafficPeriod.MONTH -> {
                    val days = if (period == TrafficPeriod.WEEK) 7 else 30
                    val byDay = HashMap<String, Pair<Long, Long>>(days)
                    for (row: AppTrafficDailyEntity in activeDaily) {
                        val cur = byDay[row.dayKey]
                        val p = (cur?.first ?: 0L) + if (includeProxy) row.proxyUp + row.proxyDown else 0L
                        val d = (cur?.second ?: 0L) + if (includeDirect) row.directUp + row.directDown else 0L
                        byDay[row.dayKey] = p to d
                    }
                    (days - 1 downTo 0).map { offset ->
                        val date = today.minusDays(offset.toLong())
                        val key = date.format(isoFmt)
                        val pair = byDay[key]
                        ChartBucket(
                            key = date.format(shortDateFmt),
                            label = date.format(shortDateFmt),
                            proxyBytes = pair?.first ?: 0L,
                            directBytes = pair?.second ?: 0L,
                        )
                    }
                }
            }

            val ranking = grouped.entries
                .map { (pkg, v) ->
                    AppTrafficAgg(
                        packageName = pkg,
                        proxyUp = v[0],
                        proxyDown = v[1],
                        directUp = v[2],
                        directDown = v[3],
                    )
                }
                .filter { it.totalBytes > 0L && it.totalBytes >= minBytesThreshold }
                .sortedByDescending { it.totalBytes }
            val maxAppBytes = ranking.firstOrNull()?.totalBytes?.coerceAtLeast(1L) ?: 1L
            TrafficOverviewState(
                proxyTotal = proxyTotal,
                directTotal = directTotal,
                downTotal = downTotal,
                upTotal = upTotal,
                periodTotal = periodTotal,
                buckets = buckets,
                appRanking = ranking,
                maxAppBytes = maxAppBytes,
            )
        }
    }
    val overview = overviewResult ?: TrafficOverviewState()
    val proxyTotal = overview.proxyTotal
    val directTotal = overview.directTotal
    val downTotal = overview.downTotal
    val upTotal = overview.upTotal
    val periodTotal = overview.periodTotal
    val buckets = overview.buckets
    val appRanking = overview.appRanking
    val maxAppBytes = overview.maxAppBytes

    var domainResult by remember(query) { mutableStateOf<List<DomainTrafficAgg>?>(null) }
    LaunchedEffect(query, domainDailyRows) {
        if (!query.hasHistory || domainDailyRows == null) return@LaunchedEffect
        domainResult = withContext(Dispatchers.Default) {
            ensureActive()
            val grouped = LinkedHashMap<String, LongArray>()
            for (row: DomainTrafficDailyEntity in domainDailyRows) {
                if (row.dayKey !in startKey..todayKey) continue
                val acc = grouped.getOrPut(row.domain) { LongArray(4) }
                if (includeProxy) {
                    acc[0] += row.proxyUp
                    acc[1] += row.proxyDown
                }
                if (includeDirect) {
                    acc[2] += row.directUp
                    acc[3] += row.directDown
                }
            }
            grouped.entries
                .map { (dom, v) ->
                    DomainTrafficAgg(
                        domain = dom,
                        proxyUp = v[0],
                        proxyDown = v[1],
                        directUp = v[2],
                        directDown = v[3],
                    )
                }
                .filter { it.totalBytes > 0L && it.totalBytes >= minBytesThreshold }
                .sortedByDescending { it.totalBytes }
                .take(50)
        }
    }
    val domainRanking = domainResult.orEmpty()
    val maxDomainBytes = remember(domainRanking) {
        domainRanking.firstOrNull()?.totalBytes?.coerceAtLeast(1L) ?: 1L
    }

    // Profile counters and latency change independently of the ranked daily totals.
    var nodeResult by remember(query) { mutableStateOf<List<NodeTrafficTotal>?>(null) }
    LaunchedEffect(query, nodeDailyRows) {
        if (!query.hasHistory || nodeDailyRows == null) return@LaunchedEffect
        nodeResult = withContext(Dispatchers.Default) {
            rankNodeTraffic(nodeDailyRows, startKey, todayKey, includeProxy, minBytesThreshold).take(20)
        }
    }
    val displayedNodes = nodeResult.orEmpty()
    val maxNodeBytes = displayedNodes.firstOrNull()?.let { (it.uplinkBytes + it.downlinkBytes).coerceAtLeast(1L) } ?: 1L
    val rankedProfiles = remember(profiles, displayedNodes) {
        val ids = displayedNodes.mapTo(HashSet()) { it.profileId }
        profiles.asSequence().filter { it.id in ids }.take(ids.size).associateBy { it.id }
    }

    // Resolve friendly app names off main thread without blocking frame 0,
    // staying synchronized whenever another screen refreshes InstalledAppsCache.
    val sharedInstalledApps by InstalledAppsCache.appsFlow.collectAsStateWithLifecycle()
    val appUpdateTimeByPkg = remember(sharedInstalledApps) {
        sharedInstalledApps?.associate { it.packageName to it.lastUpdateTime }.orEmpty()
    }
    var appLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val pageSettled = LocalPrismPageSettledState.current.value
    LaunchedEffect(context, appRanking, sharedInstalledApps, pageSettled) {
        val cached = sharedInstalledApps ?: withContext(Dispatchers.IO) {
            InstalledAppsCache.readDiskCache(context)
        }
        val base = cached?.associate { it.packageName to it.label }.orEmpty()
        if (base.isNotEmpty() && appLabels.isEmpty()) {
            appLabels = base
        }
        if (!pageSettled && appRanking.isNotEmpty()) return@LaunchedEffect
        val extra = InstalledAppsCache.resolvePackageLabels(
            context = context,
            packageNames = appRanking.map { it.packageName },
            knownLabels = base,
        )
        appLabels = if (extra.isEmpty()) base else base + extra
    }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val rankTopShape = remember { RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp) }
    val rankBottomShape = remember { RoundedCornerShape(bottomStart = 26.dp, bottomEnd = 26.dp) }
    val rankFullShape = remember { RoundedCornerShape(26.dp) }
    val rankingLoading = query.hasHistory && when (rankTab) {
        TrafficRankTab.APPS -> overviewResult == null
        TrafficRankTab.DOMAINS -> domainResult == null
        TrafficRankTab.NODES -> nodeResult == null
    }
    val activeRankingEmpty = when (rankTab) {
        TrafficRankTab.APPS -> appRanking.isEmpty()
        TrafficRankTab.DOMAINS -> domainRanking.isEmpty()
        TrafficRankTab.NODES -> displayedNodes.isEmpty()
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
                // Range Selector
                item(key = "period_selector") {
                    PrismSegmentedControl(
                        options = listOf(TrafficPeriod.DAY, TrafficPeriod.WEEK, TrafficPeriod.MONTH),
                        selected = period,
                        labelOf = {
                            when (it) {
                                TrafficPeriod.DAY -> strings.trafficRangeDay
                                TrafficPeriod.WEEK -> strings.trafficRangeWeek
                                TrafficPeriod.MONTH -> strings.trafficRangeMonth
                            }
                        },
                        onSelect = { period = it },
                    )
                }

                // Card 1: Clean Total + Stacked Trend Bar Chart
                item(key = "overview_chart") {
                    val activeBucket = selectedBarIdx?.let { buckets.getOrNull(it) }
                    FlCard(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = FormatUtils.formatBytes(periodTotal),
                                style = MonoMetricStyle.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .padding(end = if (activeBucket != null) 10.dp else 0.dp),
                            )
                            if (activeBucket != null) {
                                Surface(
                                    shape = CircleShape,
                                    color = surfaces.block,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = activeBucket.key,
                                            style = MonoMetricStyle.copy(fontSize = 11.5.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                        Text(
                                            text = FormatUtils.formatBytes(activeBucket.totalBytes),
                                            style = MonoMetricStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(6.dp))

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (includeProxy) {
                                SplitDotLegend(
                                    dotColor = primary,
                                    label = strings.outboundProxyLabel,
                                    value = FormatUtils.formatBytes(proxyTotal),
                                )
                            }
                            if (includeDirect) {
                                SplitDotLegend(
                                    dotColor = directAccent,
                                    label = strings.outboundDirectLabel,
                                    value = FormatUtils.formatBytes(directTotal),
                                )
                            }
                        }

                        Spacer(Modifier.height(18.dp))

                        TrafficBarChart(
                            buckets = buckets,
                            period = period,
                            selectedIdx = selectedBarIdx,
                            primaryColor = primary,
                            directColor = directAccent,
                            trackColor = surfaces.block,
                            onSelectBar = { idx ->
                                selectedBarIdx = if (selectedBarIdx == idx) null else idx
                            },
                        )

                        Spacer(Modifier.height(14.dp))
                        PrismHairlineDivider(startIndent = 0.dp, endIndent = 0.dp)
                        Spacer(Modifier.height(11.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = strings.trafficDownloadLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = FormatUtils.formatBytes(downTotal),
                                    style = MonoMetricStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = strings.trafficUploadLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = FormatUtils.formatBytes(upTotal),
                                    style = MonoMetricStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }

                // Card 2: Ranking Header (Apps | Domains | Nodes) + virtualized LazyColumn items
                item(key = "ranking_header") {
                    Column(modifier = Modifier.padding(top = 14.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PrismGroupLabel(strings.trafficRankHeader)
                                if (rankTab == TrafficRankTab.NODES) {
                                    Text(
                                        text = strings.trafficNodeScopeHint,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(surfaces.block)
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (minBytesThreshold > 0L) {
                                Text(
                                    text = "≥ ${FormatUtils.formatBytes(minBytesThreshold)}",
                                    style = MonoMetricStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = primary,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { thresholdDialogOpen = true }
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = if (activeRankingEmpty) rankFullShape else rankTopShape,
                            color = surfaces.card,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 14.dp, bottom = if (activeRankingEmpty) 6.dp else 10.dp),
                            ) {
                                Box(modifier = Modifier.padding(horizontal = 14.dp)) {
                                    PrismSegmentedControl(
                                        options = listOf(TrafficRankTab.APPS, TrafficRankTab.DOMAINS, TrafficRankTab.NODES),
                                        selected = rankTab,
                                        labelOf = {
                                            when (it) {
                                                TrafficRankTab.APPS -> strings.trafficTabApps
                                                TrafficRankTab.DOMAINS -> strings.trafficTabDomains
                                                TrafficRankTab.NODES -> strings.trafficTabNodes
                                            }
                                        },
                                        onSelect = {
                                            rankTab = it
                                            expandedKey = null
                                        },
                                    )
                                }
                                if (activeRankingEmpty) {
                                    Spacer(Modifier.height(10.dp))
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 20.dp, vertical = 28.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (rankingLoading) {
                                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        } else {
                                            Text(
                                                text = when (rankTab) {
                                                    TrafficRankTab.APPS -> strings.trafficAppEmpty
                                                    TrafficRankTab.DOMAINS -> strings.trafficDomainEmpty
                                                    TrafficRankTab.NODES -> strings.trafficNodeHistoryEmpty
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                when (rankTab) {
                    TrafficRankTab.APPS -> {
                        itemsIndexed(
                            items = appRanking,
                            key = { _, item -> "app:${item.packageName}" },
                            contentType = { _, _ -> "app_row" },
                        ) { index, item ->
                            val isLast = index == appRanking.lastIndex
                            val rowKey = "app:${item.packageName}"
                            val expanded = expandedKey == rowKey
                            val displayName = if (item.packageName.isBlank()) {
                                strings.trafficOtherApps
                            } else {
                                appLabels[item.packageName] ?: item.packageName
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(surfaces.card, if (isLast) rankBottomShape else RectangleShape)
                                    .padding(bottom = if (isLast) 6.dp else 0.dp),
                            ) {
                                AppTrafficRow(
                                    item = item,
                                    displayName = displayName,
                                    appUpdateTime = appUpdateTimeByPkg[item.packageName] ?: 0L,
                                    maxBytes = maxAppBytes,
                                    expanded = expanded,
                                    primaryColor = primary,
                                    directColor = directAccent,
                                    pageSettled = pageSettled,
                                    onToggle = {
                                        expandedKey = if (expanded) null else rowKey
                                    },
                                )
                                if (!isLast) {
                                    PrismHairlineDivider(startIndent = 64.dp, endIndent = 18.dp)
                                }
                            }
                        }
                    }
                    TrafficRankTab.DOMAINS -> {
                        itemsIndexed(
                            items = domainRanking,
                            key = { _, item -> "dom:${item.domain}" },
                            contentType = { _, _ -> "dom_row" },
                        ) { index, item ->
                            val isLast = index == domainRanking.lastIndex
                            val rowKey = "dom:${item.domain}"
                            val expanded = expandedKey == rowKey
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(surfaces.card, if (isLast) rankBottomShape else RectangleShape)
                                    .padding(bottom = if (isLast) 6.dp else 0.dp),
                            ) {
                                DomainTrafficRow(
                                    item = item,
                                    maxBytes = maxDomainBytes,
                                    expanded = expanded,
                                    primaryColor = primary,
                                    directColor = directAccent,
                                    onToggle = {
                                        expandedKey = if (expanded) null else rowKey
                                    },
                                )
                                if (!isLast) {
                                    PrismHairlineDivider(startIndent = 64.dp, endIndent = 18.dp)
                                }
                            }
                        }
                    }
                    TrafficRankTab.NODES -> {
                        itemsIndexed(
                            items = displayedNodes,
                            key = { _, node -> "node:${node.profileId}" },
                            contentType = { _, _ -> "node_row" },
                        ) { index, node ->
                            val profile = rankedProfiles[node.profileId]
                            val isLast = index == displayedNodes.lastIndex
                            val rowKey = "node:${node.profileId}"
                            val expanded = expandedKey == rowKey
                            val nodeTotal = node.uplinkBytes + node.downlinkBytes
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(surfaces.card, if (isLast) rankBottomShape else RectangleShape)
                                    .padding(bottom = if (isLast) 6.dp else 0.dp),
                            ) {
                                NodeTrafficRow(
                                    name = stripLeadingGroupEmoji(profile?.name ?: "#${node.profileId}", settings.stripGroupEmojis),
                                    protocolTag = profile?.protocolEnum?.shortTag.orEmpty(),
                                    totalBytes = nodeTotal,
                                    downBytes = node.downlinkBytes,
                                    upBytes = node.uplinkBytes,
                                    maxBytes = maxNodeBytes,
                                    expanded = expanded,
                                    primaryColor = primary,
                                    onToggle = {
                                        expandedKey = if (expanded) null else rowKey
                                    },
                                )
                                if (!isLast) {
                                    PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                                }
                            }
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.trafficStatsTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                Box {
                    PrismTopIconButton(
                        glyph = HacGlyph.More,
                        contentDescription = null,
                        highlighted = menuExpanded,
                        onClick = { menuExpanded = true },
                    )
                    if (menuExpanded) {
                        val minLabel = if (minBytesThreshold > 0L) {
                            "${strings.trafficFilterMinTitle} (≥ ${FormatUtils.formatBytes(minBytesThreshold)})"
                        } else {
                            strings.trafficFilterMinTitle
                        }
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { menuExpanded = false },
                            offset = IntOffset(-8, 120),
                            minWidth = 188.dp,
                            maxWidth = 260.dp,
                            actions = buildList {
                                add(
                                    PrismMenuAction(
                                        title = strings.trafficFilterProxy,
                                        selected = includeProxy,
                                        onClick = {
                                            val nextProxy = !includeProxy
                                            if (nextProxy || includeDirect) {
                                                onUpdateTrafficFilters(nextProxy, includeDirect, minBytesThreshold)
                                            }
                                        },
                                    ),
                                )
                                add(
                                    PrismMenuAction(
                                        title = strings.trafficFilterDirect,
                                        selected = includeDirect,
                                        onClick = {
                                            val nextDirect = !includeDirect
                                            if (includeProxy || nextDirect) {
                                                onUpdateTrafficFilters(includeProxy, nextDirect, minBytesThreshold)
                                            }
                                        },
                                    ),
                                )
                                add(
                                    PrismMenuAction(
                                        title = minLabel,
                                        glyph = HacGlyph.Filter,
                                        selected = minBytesThreshold > 0L,
                                        onClick = { thresholdDialogOpen = true },
                                    ),
                                )
                                if (hasAnyHistory == true) {
                                    add(
                                        PrismMenuAction(
                                            title = strings.trafficResetHistoryBtn,
                                            glyph = HacGlyph.Delete,
                                            onClick = { clearConfirmOpen = true },
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            },
        )
    }

    if (thresholdDialogOpen) {
        TrafficMinThresholdDialog(
            currentMinBytes = minBytesThreshold,
            onSave = { nextBytes ->
                thresholdDialogOpen = false
                onUpdateTrafficFilters(includeProxy, includeDirect, nextBytes)
            },
            onDismiss = { thresholdDialogOpen = false },
        )
    }

    if (clearConfirmOpen) {
        PrismConfirmDialog(
            title = strings.trafficClearAllTitle,
            confirmText = strings.trafficResetHistoryBtn,
            cancelText = strings.cancel,
            hint = strings.trafficClearAllHint,
            onConfirm = {
                clearConfirmOpen = false
                onClearAllTraffic()
            },
            onDismiss = { clearConfirmOpen = false },
        )
    }
}

@Composable
private fun TrafficMinThresholdDialog(
    currentMinBytes: Long,
    onSave: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val presets = remember(strings.trafficFilterUnlimited) {
        listOf(
            strings.trafficFilterUnlimited to 0L,
            "100 KB" to 100L * 1024L,
            "1 MB" to 1024L * 1024L,
            "10 MB" to 10L * 1024L * 1024L,
            "100 MB" to 100L * 1024L * 1024L,
        )
    }
    val initialUnitAndVal = remember(currentMinBytes) {
        when {
            currentMinBytes <= 0L -> "MB" to ""
            currentMinBytes >= 1024L * 1024L * 1024L && currentMinBytes % (1024L * 1024L * 1024L) == 0L ->
                "GB" to (currentMinBytes / (1024L * 1024L * 1024L)).toString()
            currentMinBytes >= 1024L * 1024L ->
                "MB" to (currentMinBytes.toDouble() / (1024.0 * 1024.0)).let { v ->
                    if (v % 1.0 == 0.0) v.toLong().toString() else "%.1f".format(v)
                }
            else ->
                "KB" to ((currentMinBytes + 512L) / 1024L).coerceAtLeast(1L).toString()
        }
    }
    var unit by remember(currentMinBytes) { mutableStateOf(initialUnitAndVal.first) }
    var amountText by remember(currentMinBytes) { mutableStateOf(initialUnitAndVal.second) }

    fun computeBytes(): Long {
        val raw = amountText.trim().toDoubleOrNull() ?: return 0L
        if (raw <= 0.0) return 0L
        val mul = when (unit) {
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "MB" -> 1024.0 * 1024.0
            else -> 1024.0
        }
        return (raw * mul).toLong().coerceAtLeast(0L)
    }

    PrismDialog(
        title = strings.trafficFilterMinTitle,
        onDismiss = onDismiss,
        onConfirm = { onSave(computeBytes()) },
        actionMode = PrismDialogActionMode.HEADER_CHECK,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val currentComputed = computeBytes()
                presets.forEach { (label, bytes) ->
                    val active = currentComputed == bytes
                    Surface(
                        shape = CircleShape,
                        color = if (active) primary else surfaces.block,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable {
                                if (bytes == 0L) {
                                    amountText = ""
                                } else if (bytes >= 1024L * 1024L) {
                                    unit = "MB"
                                    amountText = (bytes / (1024L * 1024L)).toString()
                                } else {
                                    unit = "KB"
                                    amountText = (bytes / 1024L).toString()
                                }
                            },
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            PrismSegmentedControl(
                options = listOf("KB", "MB", "GB"),
                selected = unit,
                labelOf = { it },
                onSelect = { unit = it },
            )

            PrismTextField(
                value = amountText,
                onValueChange = { raw ->
                    val filtered = raw.filter { it.isDigit() || it == '.' }
                    if (filtered.count { it == '.' } <= 1) amountText = filtered.take(8)
                },
                label = "${strings.trafficFilterCustomValue} ($unit)",
                mono = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
    }
}

@Composable
private fun SplitDotLegend(
    dotColor: Color,
    label: String,
    value: String,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            style = MonoMetricStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TrafficBarChart(
    buckets: List<ChartBucket>,
    period: TrafficPeriod,
    selectedIdx: Int?,
    primaryColor: Color,
    directColor: Color,
    trackColor: Color,
    onSelectBar: (Int) -> Unit,
) {
    val maxVal = remember(buckets) {
        buckets.maxOfOrNull { it.totalBytes }?.coerceAtLeast(1L) ?: 1L
    }
    val hasData = remember(buckets) { buckets.any { it.totalBytes > 0L } }

    Column(modifier = Modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .pointerInput(buckets) {
                    detectTapGestures { offset ->
                        if (buckets.isEmpty() || size.width <= 0) return@detectTapGestures
                        val idx = ((offset.x / size.width.toFloat()) * buckets.size)
                            .toInt()
                            .coerceIn(0, buckets.lastIndex)
                        onSelectBar(idx)
                    }
                },
        ) {
            val count = buckets.size.coerceAtLeast(1)
            val slotW = size.width / count
            val barW = when (period) {
                TrafficPeriod.WEEK -> (slotW * 0.44f).coerceAtMost(24.dp.toPx())
                TrafficPeriod.DAY -> (slotW * 0.56f).coerceAtMost(10.dp.toPx())
                TrafficPeriod.MONTH -> (slotW * 0.58f).coerceAtMost(8.dp.toPx())
            }.coerceAtLeast(3.dp.toPx())
            val radius = CornerRadius(barW / 2f, barW / 2f)
            val stubH = 3.dp.toPx()
            val maxBarH = (size.height - 4.dp.toPx()).coerceAtLeast(8.dp.toPx())

            buckets.forEachIndexed { idx, b ->
                val x = idx * slotW + (slotW - barW) / 2f
                val dimmed = selectedIdx != null && selectedIdx != idx
                val alphaMul = if (dimmed) 0.32f else 1f
                if (!hasData || b.totalBytes <= 0L) {
                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset(x, size.height - stubH),
                        size = Size(barW, stubH),
                        cornerRadius = radius,
                    )
                } else {
                    val totalH = ((b.totalBytes.toFloat() / maxVal.toFloat()) * maxBarH)
                        .coerceAtLeast(barW)
                    val hasDirect = b.directBytes > 0L
                    val hasProxy = b.proxyBytes > 0L

                    if (hasDirect && hasProxy) {
                        // Two independent full-rounded capsules stacked tip-to-tip (endpoints touching, zero concave bite).
                        val minSegH = barW.coerceAtMost(maxBarH * 0.5f)
                        val effTotalH = totalH.coerceAtLeast(minSegH * 2f).coerceAtMost(maxBarH)
                        val proxyRatio = (b.proxyBytes.toFloat() / b.totalBytes.toFloat()).coerceIn(0f, 1f)
                        val proxyH = (effTotalH * proxyRatio).coerceIn(minSegH, effTotalH - minSegH)
                        val directH = (effTotalH - proxyH).coerceAtLeast(minSegH)
                        val splitY = size.height - proxyH
                        val topCapY = (splitY - directH).coerceAtLeast(0f)

                        drawRoundRect(
                            color = directColor.copy(alpha = alphaMul),
                            topLeft = Offset(x, topCapY),
                            size = Size(barW, splitY - topCapY),
                            cornerRadius = radius,
                        )
                        drawRoundRect(
                            color = primaryColor.copy(alpha = alphaMul),
                            topLeft = Offset(x, splitY),
                            size = Size(barW, proxyH),
                            cornerRadius = radius,
                        )
                    } else {
                        val color = if (b.proxyBytes >= b.directBytes) primaryColor else directColor
                        val topY = size.height - totalH
                        drawRoundRect(
                            color = color.copy(alpha = alphaMul),
                            topLeft = Offset(x, topY),
                            size = Size(barW, totalH),
                            cornerRadius = radius,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        val axisLabels: List<String> = remember(buckets, period) {
            when (period) {
                TrafficPeriod.DAY -> listOf("00", "06", "12", "18", "23")
                TrafficPeriod.WEEK -> buckets.map { it.label }
                TrafficPeriod.MONTH -> listOf(0, 7, 14, 21, 29).mapNotNull { buckets.getOrNull(it)?.label }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            axisLabels.forEach { text ->
                Text(
                    text = text,
                    style = MonoMetricStyle.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
            }
        }
    }
}

@Composable
private fun AppTrafficRow(
    item: AppTrafficAgg,
    displayName: String,
    appUpdateTime: Long,
    maxBytes: Long,
    expanded: Boolean,
    primaryColor: Color,
    directColor: Color,
    pageSettled: Boolean,
    onToggle: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current

    var iconBitmap by remember(item.packageName, appUpdateTime) {
        mutableStateOf<ImageBitmap?>(
            if (item.packageName.isNotBlank()) InstalledAppsCache.icons.get(item.packageName) else null,
        )
    }
    LaunchedEffect(item.packageName, appUpdateTime, pageSettled) {
        if (item.packageName.isNotBlank()) {
            val cached = InstalledAppsCache.icons.get(item.packageName)
            if (cached != null) {
                iconBitmap = cached
            } else if (pageSettled) {
                iconBitmap = InstalledAppsCache.loadIcon(context, item.packageName)
            }
        }
    }

    val totalFraction = (item.totalBytes.toFloat() / maxBytes.toFloat()).coerceIn(0.04f, 1f)
    val proxyShare = if (item.totalBytes > 0L) {
        (item.proxyTotal.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .prismRowClickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(surfaces.block),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = iconBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    HacIcon(
                        glyph = HacGlyph.Apps,
                        size = 18.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = FormatUtils.formatBytes(item.totalBytes),
                        style = MonoMetricStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Spacer(Modifier.height(7.dp))

                DualCapsuleProgressBar(
                    totalFraction = totalFraction,
                    proxyShare = proxyShare,
                    primaryColor = primaryColor,
                    directColor = directColor,
                    trackColor = surfaces.block,
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            ExpandedTrafficGrid(
                proxyBytes = item.proxyTotal,
                directBytes = item.directTotal,
                downBytes = item.downTotal,
                upBytes = item.upTotal,
                modifier = Modifier.padding(start = 48.dp, top = 10.dp),
            )
        }
    }
}

@Composable
private fun DomainTrafficRow(
    item: DomainTrafficAgg,
    maxBytes: Long,
    expanded: Boolean,
    primaryColor: Color,
    directColor: Color,
    onToggle: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val totalFraction = (item.totalBytes.toFloat() / maxBytes.toFloat()).coerceIn(0.04f, 1f)
    val proxyShare = if (item.totalBytes > 0L) {
        (item.proxyTotal.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .prismRowClickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(surfaces.block),
                contentAlignment = Alignment.Center,
            ) {
                HacIcon(
                    glyph = HacGlyph.Proxies,
                    size = 18.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item.domain,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = FormatUtils.formatBytes(item.totalBytes),
                        style = MonoMetricStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Spacer(Modifier.height(7.dp))

                DualCapsuleProgressBar(
                    totalFraction = totalFraction,
                    proxyShare = proxyShare,
                    primaryColor = primaryColor,
                    directColor = directColor,
                    trackColor = surfaces.block,
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            ExpandedTrafficGrid(
                proxyBytes = item.proxyTotal,
                directBytes = item.directTotal,
                downBytes = item.downTotal,
                upBytes = item.upTotal,
                modifier = Modifier.padding(start = 48.dp, top = 10.dp),
            )
        }
    }
}

@Composable
private fun DualCapsuleProgressBar(
    totalFraction: Float,
    proxyShare: Float,
    primaryColor: Color,
    directColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(5.dp),
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val r = CornerRadius(h / 2f, h / 2f)

        drawRoundRect(
            color = trackColor,
            topLeft = Offset.Zero,
            size = Size(w, h),
            cornerRadius = r,
        )

        val hasProxy = proxyShare > 0.005f
        val hasDirect = (1f - proxyShare) > 0.005f
        if (hasProxy && hasDirect) {
            val minSegW = h.coerceAtMost(w * 0.5f)
            val fillW = (w * totalFraction).coerceAtLeast(minSegW * 2f).coerceAtMost(w)
            val proxyW = (fillW * proxyShare).coerceIn(minSegW, fillW - minSegW)
            val directW = (fillW - proxyW).coerceAtLeast(minSegW)
            drawRoundRect(
                color = primaryColor,
                topLeft = Offset.Zero,
                size = Size(proxyW, h),
                cornerRadius = r,
            )
            drawRoundRect(
                color = directColor,
                topLeft = Offset(proxyW, 0f),
                size = Size(directW, h),
                cornerRadius = r,
            )
        } else {
            val fillW = (w * totalFraction).coerceAtLeast(h).coerceAtMost(w)
            drawRoundRect(
                color = if (hasProxy) primaryColor else directColor,
                topLeft = Offset.Zero,
                size = Size(fillW, h),
                cornerRadius = r,
            )
        }
    }
}

@Composable
private fun ExpandedTrafficGrid(
    proxyBytes: Long,
    directBytes: Long,
    downBytes: Long,
    upBytes: Long,
    modifier: Modifier = Modifier,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = surfaces.block,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DetailKV(strings.outboundProxyLabel, FormatUtils.formatBytes(proxyBytes), Modifier.weight(1f))
                DetailKV(strings.outboundDirectLabel, FormatUtils.formatBytes(directBytes), Modifier.weight(1f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DetailKV(strings.trafficDownloadLabel, FormatUtils.formatBytes(downBytes), Modifier.weight(1f))
                DetailKV(strings.trafficUploadLabel, FormatUtils.formatBytes(upBytes), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun NodeTrafficRow(
    name: String,
    protocolTag: String,
    totalBytes: Long,
    downBytes: Long,
    upBytes: Long,
    maxBytes: Long,
    expanded: Boolean,
    primaryColor: Color,
    onToggle: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val barFraction = (totalBytes.toFloat() / maxBytes.toFloat()).coerceIn(0.04f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .prismRowClickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlagSafeText(
                    text = name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (protocolTag.isNotEmpty()) {
                    Spacer(Modifier.width(7.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = surfaces.block,
                    ) {
                        Text(
                            text = protocolTag,
                            style = MonoMetricStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = FormatUtils.formatBytes(totalBytes),
                style = MonoMetricStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Spacer(Modifier.height(7.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(surfaces.block),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(barFraction)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(primaryColor),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                DetailKV(strings.trafficDownloadLabel, FormatUtils.formatBytes(downBytes))
                DetailKV(strings.trafficUploadLabel, FormatUtils.formatBytes(upBytes))
            }
        }
    }
}

@Composable
private fun DetailKV(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = value,
            style = MonoMetricStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}
