package com.hacrubin.hacbox.ui.screens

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.ActiveConnection
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.prismPressable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class QuickRouteRequest(
    val matchByApp: Boolean,
    val matchValue: String,
    val ruleName: String,
    val outbound: String,
)

// Match the exact normalized host rather than guessing a 2-label suffix
// (which can collapse to public/private suffixes like com.br, co.in, or github.io).
private fun extractDefaultDomainSuffix(rawHost: String): String {
    val host = rawHost.trim().trimEnd('.').lowercase()
    if (host.isEmpty() || host.contains(':')) return ""
    val parts = host.split('.').filter { it.isNotEmpty() }
    if (parts.size < 2) return ""
    if (parts.all { it.all(Char::isDigit) }) return ""
    return host
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionsScreen(
    connectionsFlow: StateFlow<List<ActiveConnection>>,
    policyGroups: List<PolicyGroupDto> = emptyList(),
    stripGroupEmojis: Boolean = true,
    onRefreshConnections: suspend () -> Unit = {},
    onQuickRoute: ((QuickRouteRequest) -> Unit)? = null,
    onCloseConnection: (String) -> Unit,
    onCloseAll: () -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    var query by remember { mutableStateOf("") }
    var quickRouteTarget by remember { mutableStateOf<ActiveConnection?>(null) }

    // Subscribe immediately on entry (t=0ms) so hasConnectionObservers() stays true
    // and background monitor ticks cannot wipe freshly loaded connections, then fetch
    // the initial snapshot on IO without blocking on the 460ms page settle delay.
    val lifecycleOwner = LocalLifecycleOwner.current
    var connections by remember { mutableStateOf(connectionsFlow.value) }
    var initialLoading by remember { mutableStateOf(connectionsFlow.value.isEmpty()) }
    LaunchedEffect(connectionsFlow, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val collector = launch {
                connectionsFlow.collect { list ->
                    connections = list
                    if (list.isNotEmpty()) initialLoading = false
                }
            }
            try {
                onRefreshConnections()
                initialLoading = false
                collector.join()
            } finally {
                collector.cancel()
            }
        }
    }

    val filtered = remember(connections, query) {
        if (query.isBlank()) connections
        else {
            val q = query.trim().lowercase()
            connections.filter {
                it.displayHost.lowercase().contains(q) ||
                    it.outbound.lowercase().contains(q) ||
                    it.process.lowercase().contains(q) ||
                    it.network.lowercase().contains(q)
            }
        }
    }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val headerHazeState = remember { HazeState() }
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val contentTopPadding = if (headerHeightPx > 0) {
        with(density) { headerHeightPx.toDp() } + 8.dp
    } else {
        statusBarTop + PrismHeaderDefaults.ContentHeight + 58.dp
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
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = contentTopPadding, bottom = navBarBottom + 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (initialLoading && query.isBlank()) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    } else {
                        Text(
                            text = strings.noActiveConnections,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                val cardShape = RoundedCornerShape(20.dp)
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .prismVerticalOverscroll(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = contentTopPadding,
                        bottom = navBarBottom + 28.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filtered, key = { it.id }, contentType = { "conn" }) { conn ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .background(surfaces.card)
                                .padding(14.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = conn.displayHost,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                val canQuickRoute = onQuickRoute != null &&
                                    (conn.process.isNotBlank() || extractDefaultDomainSuffix(conn.domain).isNotBlank())
                                if (canQuickRoute) {
                                    IconButton(
                                        onClick = { quickRouteTarget = conn },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.Route,
                                            size = 15.dp,
                                            tint = primary,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onCloseConnection(conn.id) },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    HacIcon(
                                        glyph = HacGlyph.Close,
                                        size = 15.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TagChip(conn.network.uppercase())
                                TagChip(conn.outbound.ifBlank { "direct" })
                                if (conn.protocol.isNotBlank()) TagChip(conn.protocol)
                                if (conn.process.isNotBlank()) {
                                    Text(
                                        text = conn.process,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "${strings.rulePrefix}${conn.rule}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "↑ ${FormatUtils.formatBytes(conn.upload)}  ↓ ${FormatUtils.formatBytes(conn.download)}",
                                    style = MonoMetricStyle.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.connectionsWithCount(filtered.size),
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            onHeaderHeightChanged = { headerHeightPx = it },
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Delete,
                    contentDescription = null,
                    onClick = onCloseAll,
                )
            },
            subHeader = {
                PrismSearchBar(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = strings.filterConnectionsPlaceholder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
            },
        )
    }

    val routeConn = quickRouteTarget
    if (routeConn != null && onQuickRoute != null) {
        val pkgName = routeConn.process.trim()
        val domainSuffix = remember(routeConn.domain) { extractDefaultDomainSuffix(routeConn.domain) }
        val hasApp = pkgName.isNotBlank()
        val hasDomain = domainSuffix.isNotBlank()
        var matchByApp by remember(routeConn.id) { mutableStateOf(hasApp) }
        var selectedOutbound by remember(routeConn.id) {
            mutableStateOf(
                if (routeConn.outbound.equals("direct", ignoreCase = true)) "proxy" else "direct",
            )
        }
        var appFriendlyName by remember(pkgName) {
            mutableStateOf(
                if (pkgName.isBlank()) {
                    ""
                } else {
                    InstalledAppsCache.apps?.firstOrNull { it.packageName == pkgName }?.label ?: pkgName
                },
            )
        }
        LaunchedEffect(pkgName) {
            if (pkgName.isNotBlank() && appFriendlyName == pkgName) {
                val resolved = withContext(Dispatchers.IO) {
                    runCatching {
                        val info = context.packageManager.getApplicationInfo(pkgName, 0)
                        context.packageManager.getApplicationLabel(info)?.toString()?.takeIf { it.isNotBlank() }
                    }.getOrNull()
                }
                if (!resolved.isNullOrBlank()) {
                    appFriendlyName = resolved
                }
            }
        }
        val matchValue = if (matchByApp) pkgName else domainSuffix
        val ruleTitle = if (matchByApp) appFriendlyName else domainSuffix
        val targets = remember(policyGroups, strings, stripGroupEmojis) {
            buildList {
                add("proxy" to strings.outboundProxyLabel)
                add("direct" to strings.outboundDirectLabel)
                add("block" to strings.outboundBlockLabel)
                policyGroups.forEach { pg ->
                    add("pg:${pg.tag}" to stripLeadingGroupEmoji(pg.tag, stripGroupEmojis))
                }
            }
        }

        PrismDialog(
            title = strings.connRouteViaTitle,
            onDismiss = { quickRouteTarget = null },
            onConfirm = {
                if (matchValue.isNotBlank()) {
                    onQuickRoute(
                        QuickRouteRequest(
                            matchByApp = matchByApp,
                            matchValue = matchValue,
                            ruleName = ruleTitle,
                            outbound = selectedOutbound,
                        ),
                    )
                }
                quickRouteTarget = null
            },
            confirmEnabled = matchValue.isNotBlank(),
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (hasApp && hasDomain) {
                    PrismSegmentedControl(
                        options = listOf(true, false),
                        selected = matchByApp,
                        labelOf = { if (it) strings.connRouteByApp else strings.connRouteByDomain },
                        onSelect = { matchByApp = it },
                    )
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = surfaces.block,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                        Text(
                            text = if (matchByApp) appFriendlyName else domainSuffix,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (matchByApp && appFriendlyName != pkgName) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = pkgName,
                                style = MonoMetricStyle.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Text(
                    text = strings.connRouteTargetLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    targets.forEach { (value, label) ->
                        val active = selectedOutbound == value
                        Surface(
                            shape = CircleShape,
                            color = if (active) {
                                primary.copy(alpha = if (surfaces.isDark) 0.24f else 0.13f)
                            } else {
                                surfaces.block
                            },
                            modifier = Modifier
                                .clip(CircleShape)
                                .prismPressable(scaleDown = 0.94f) {
                                    HacHaptics.tabTick(view)
                                    selectedOutbound = value
                                },
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) primary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TagChip(text: String) {
    Box(
        modifier = Modifier
            .background(LocalPrismSurfaces.current.block, RoundedCornerShape(7.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        FlagSafeText(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}
