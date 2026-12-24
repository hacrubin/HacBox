package com.hacrubin.hacbox.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.model.TailscalePeerStatus
import com.hacrubin.hacbox.data.model.TailscalePingResult
import com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismConfirmDialog
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitch
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

private enum class TailscaleEditField { HOSTNAME, CONTROL_URL, AUTH_KEY }
private const val TS_ONLINE_DEFAULT_LIMIT = 10
private const val TS_OFFLINE_PAGE_SIZE = 20
private const val TS_SEARCH_THRESHOLD = 8

private fun peerDisplayName(peer: TailscalePeerStatus, suffix: String): String {
    val host = peer.hostName.trim()
    if (host.isNotEmpty()) return host
    val dns = peer.dnsName.trimEnd('.').trim()
    if (suffix.isNotBlank() && dns.endsWith(".$suffix")) {
        return dns.removeSuffix(".$suffix").ifEmpty { dns }
    }
    return dns.ifEmpty { peer.tailscaleIps.firstOrNull() ?: peer.stableId }
}

private fun formatUnixSeconds(sec: Long): String {
    if (sec <= 0L) return ""
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sec * 1000L))
    }.getOrDefault("")
}

private fun compactControlUrl(url: String, officialLabel: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return officialLabel
    return runCatching {
        val parsed = Uri.parse(trimmed)
        parsed.host?.takeIf { it.isNotBlank() } ?: trimmed
    }.getOrDefault(trimmed)
}

@Composable
fun TailscaleScreen(
    settings: AppSettings,
    coreState: CoreState,
    tailscaleStatusFlow: StateFlow<TailscaleStatusSnapshot>,
    onRefreshStatus: () -> Unit,
    onSaveTailscaleConfig: suspend ((TailscaleConfig) -> TailscaleConfig, Boolean) -> Result<Unit>,
    onSetExitNode: suspend (stableId: String, exitNodeValue: String) -> Result<Unit>,
    onPingPeer: suspend (peerIp: String) -> Result<TailscalePingResult>,
    onLogout: suspend () -> Result<Unit>,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tsStatus by tailscaleStatusFlow.collectAsStateWithLifecycle()
    val tsCfg = settings.tailscale
    val latestTsCfg by rememberUpdatedState(tsCfg)
    val coreRunning = coreState == CoreState.RUNNING
    val primary = MaterialTheme.colorScheme.primary
    val errColor = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)

    var saving by remember { mutableStateOf(false) }
    var retryingLogin by remember { mutableStateOf(false) }
    var autoOpenBrowserWhenReady by remember { mutableStateOf(false) }
    var exitMenuOpen by remember { mutableStateOf(false) }
    var detourMenuOpen by remember { mutableStateOf(false) }
    var signOutConfirmOpen by remember { mutableStateOf(false) }
    var editingField by remember { mutableStateOf<TailscaleEditField?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var showAuthKeyInDialog by remember { mutableStateOf(false) }

    var selectedPeerId by remember { mutableStateOf<String?>(null) }
    var pinging by remember { mutableStateOf(false) }
    var pingResult by remember { mutableStateOf<TailscalePingResult?>(null) }
    var pingError by remember { mutableStateOf("") }
    var peerQuery by rememberSaveable { mutableStateOf("") }
    var onlineLimit by rememberSaveable { mutableIntStateOf(TS_ONLINE_DEFAULT_LIMIT) }
    var offlineExpanded by rememberSaveable { mutableStateOf(false) }
    var offlineLimit by rememberSaveable { mutableIntStateOf(TS_OFFLINE_PAGE_SIZE) }

    // CoreController owns the single foreground Tailscale status watcher; trigger one refresh on entry/toggle.
    LaunchedEffect(coreRunning, tsCfg.enabled) {
        onRefreshStatus()
    }

    fun copyToClipboard(text: String) {
        if (text.isBlank()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Tailscale", text))
        onShowMessage(strings.copiedToClipboard)
    }

    fun openExternalUrl(url: String) {
        if (url.isBlank()) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            copyToClipboard(url)
        }
    }

    LaunchedEffect(autoOpenBrowserWhenReady, tsStatus.authUrl, tsStatus.backendState) {
        if (autoOpenBrowserWhenReady && tsStatus.authUrl.isNotBlank()) {
            autoOpenBrowserWhenReady = false
            openExternalUrl(tsStatus.authUrl)
        } else if (autoOpenBrowserWhenReady && tsStatus.backendState == "Running") {
            autoOpenBrowserWhenReady = false
        }
    }

    fun updateConfig(
        transform: (TailscaleConfig) -> TailscaleConfig,
        reloadIfRunning: Boolean,
        notifySaved: Boolean = false,
        onSuccess: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null,
    ) {
        if (saving) return
        scope.launch {
            saving = true
            try {
                onSaveTailscaleConfig(transform, reloadIfRunning).onSuccess {
                    if (notifySaved) onShowMessage(strings.tailscaleSettingsSaved)
                    onSuccess?.invoke()
                }.onFailure { err ->
                    onFailure?.invoke()
                    onShowMessage(err.message ?: strings.tailscaleFailed)
                }
            } finally {
                saving = false
            }
        }
    }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val hazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val headerHeightDp = if (headerHeightPx > 0) {
        with(density) { headerHeightPx.toDp() }
    } else {
        statusBarTop + PrismHeaderDefaults.ContentHeight
    }

    val peers = tsStatus.peers
    val onlinePeers = remember(peers) { peers.filter { it.online } }
    val offlinePeers = remember(peers) { peers.filter { !it.online } }
    val peerSearchTrimmed = peerQuery.trim()
    val filteredOnlinePeers = remember(onlinePeers, peerSearchTrimmed, tsStatus.magicDnsSuffix) {
        if (peerSearchTrimmed.isEmpty()) onlinePeers
        else onlinePeers.filter { p ->
            peerDisplayName(p, tsStatus.magicDnsSuffix).contains(peerSearchTrimmed, ignoreCase = true) ||
                p.dnsName.contains(peerSearchTrimmed, ignoreCase = true) ||
                p.os.contains(peerSearchTrimmed, ignoreCase = true) ||
                p.tailscaleIps.any { it.contains(peerSearchTrimmed, ignoreCase = true) }
        }
    }
    val filteredOfflinePeers = remember(offlinePeers, peerSearchTrimmed, tsStatus.magicDnsSuffix) {
        if (peerSearchTrimmed.isEmpty()) offlinePeers
        else offlinePeers.filter { p ->
            peerDisplayName(p, tsStatus.magicDnsSuffix).contains(peerSearchTrimmed, ignoreCase = true) ||
                p.dnsName.contains(peerSearchTrimmed, ignoreCase = true) ||
                p.os.contains(peerSearchTrimmed, ignoreCase = true) ||
                p.tailscaleIps.any { it.contains(peerSearchTrimmed, ignoreCase = true) }
        }
    }
    val cardTopShape = remember { RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) }
    val cardBottomShape = remember { RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp) }
    val cardFullShape = remember { RoundedCornerShape(22.dp) }
    fun sliceShape(index: Int, total: Int) = when {
        total <= 1 -> cardFullShape
        index == 0 -> cardTopShape
        index == total - 1 -> cardBottomShape
        else -> RectangleShape
    }
    val exitCandidates = remember(peers) {
        peers.filter { it.exitNodeOption && it.online && it.tailscaleIps.isNotEmpty() }
    }
    val selectedPeer = remember(peers, selectedPeerId) {
        selectedPeerId?.let { id -> peers.firstOrNull { it.stableId == id } }
    }

    val phase = remember(tsCfg.enabled, coreRunning, tsStatus.running, tsStatus.endpointActive, tsStatus.backendState, tsStatus.error) {
        when {
            !tsCfg.enabled -> "off"
            !coreRunning -> "idle"
            tsStatus.running && !tsStatus.endpointActive && tsStatus.error.isBlank() -> "inactive"
            tsStatus.backendState == "Running" -> "connected"
            tsStatus.backendState == "NeedsLogin" -> "needsLogin"
            tsStatus.backendState == "NeedsMachineAuth" -> "needsApproval"
            tsStatus.error.isNotBlank() -> "failed"
            else -> "connecting"
        }
    }

    val statusText = when (phase) {
        "off" -> strings.tailscaleOff
        "idle" -> strings.tailscaleIdle
        "inactive" -> strings.tailscaleNotLoadedInConfig
        "connecting" -> strings.tailscaleConnecting
        "needsLogin" -> strings.tailscaleNeedsLogin
        "needsApproval" -> strings.tailscaleNeedsApproval
        "failed" -> strings.tailscaleFailed
        else -> if (peers.isNotEmpty()) {
            "${strings.tailscaleConnected}  ${strings.tailscaleOnlineSection(onlinePeers.size)}"
        } else {
            strings.tailscaleConnected
        }
    }
    val statusColor = when (phase) {
        "connected", "needsLogin", "needsApproval" -> primary
        "failed" -> errColor
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val isProxyDetour = tsCfg.detourMode.equals("PROXY", ignoreCase = true)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaces.page)
                .hazeSource(state = hazeState),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .prismVerticalOverscroll(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = headerHeightDp + 10.dp,
                    bottom = navBarBottom + 36.dp,
                ),
            ) {
                // 1. Unified compact status + master switch card
                item(key = "status_card") {
                    PrismGroupedCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(
                                        if (phase == "failed") {
                                            errColor.copy(alpha = 0.12f)
                                        } else {
                                            primary.copy(alpha = if (tsCfg.enabled) 0.13f else 0.08f)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (phase == "connecting") {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.2.dp,
                                        color = primary,
                                    )
                                } else {
                                    HacIcon(
                                        glyph = HacGlyph.Tailscale,
                                        size = 21.dp,
                                        tint = if (phase == "failed") errColor else primary,
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (phase == "connected" && tsStatus.networkName.isNotBlank()) {
                                        tsStatus.networkName
                                    } else {
                                        strings.tailscaleTitle
                                    },
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                                    color = statusColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            PrismSwitch(
                                checked = tsCfg.enabled,
                                onCheckedChange = { enabled ->
                                    updateConfig(
                                        transform = { it.copy(enabled = enabled) },
                                        reloadIfRunning = true,
                                    )
                                },
                            )
                        }

                        if (phase == "needsLogin") {
                            PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                            if (tsStatus.authUrl.isNotBlank()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = primary,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .prismPressable { openExternalUrl(tsStatus.authUrl) },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = strings.tailscaleOpenBrowserLogin,
                                                style = MaterialTheme.typography.labelLarge.copy(
                                                    fontSize = 13.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = surfaces.block,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .prismPressable { copyToClipboard(tsStatus.authUrl) },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = strings.tailscaleCopyLoginLink,
                                                style = MaterialTheme.typography.labelLarge.copy(
                                                    fontSize = 13.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    val hintText = when {
                                        tsCfg.authKey.isNotBlank() -> strings.tailscaleAuthKeyWaitingHint
                                        !isProxyDetour -> strings.tailscaleDirectDetourHint
                                        else -> strings.tailscaleFetchingAuthUrlHint
                                    }
                                    Text(
                                        text = hintText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        if (tsCfg.authKey.isNotBlank()) {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = primary,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(40.dp)
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .prismPressable(enabled = !saving) {
                                                        autoOpenBrowserWhenReady = true
                                                        updateConfig(
                                                            transform = { it.copy(authKey = "") },
                                                            reloadIfRunning = true,
                                                            onFailure = { autoOpenBrowserWhenReady = false },
                                                        )
                                                    },
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        if (saving) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(14.dp),
                                                                strokeWidth = 1.8.dp,
                                                                color = MaterialTheme.colorScheme.onPrimary,
                                                            )
                                                        }
                                                        Text(
                                                            text = strings.tailscaleUseBrowserLogin,
                                                            style = MaterialTheme.typography.labelLarge.copy(
                                                                fontSize = 13.5.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                            ),
                                                            color = MaterialTheme.colorScheme.onPrimary,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = primary,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(40.dp)
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .prismPressable(enabled = !saving) {
                                                        autoOpenBrowserWhenReady = true
                                                        scope.launch {
                                                            saving = true
                                                            retryingLogin = true
                                                            try {
                                                                val out = onLogout()
                                                                if (out.isFailure) {
                                                                    val reload = onSaveTailscaleConfig({ it }, true)
                                                                    if (reload.isFailure) {
                                                                        onShowMessage(
                                                                            reload.exceptionOrNull()?.message
                                                                                ?: out.exceptionOrNull()?.message
                                                                                ?: strings.tailscaleFailed,
                                                                        )
                                                                    }
                                                                }
                                                                onRefreshStatus()
                                                                for (attempt in 0 until 10) {
                                                                    delay(300L)
                                                                    onRefreshStatus()
                                                                    val latest = tailscaleStatusFlow.value
                                                                    if (latest.authUrl.isNotBlank() ||
                                                                        latest.backendState == "Running"
                                                                    ) {
                                                                        break
                                                                    }
                                                                }
                                                                val latest = tailscaleStatusFlow.value
                                                                if (latest.authUrl.isBlank() &&
                                                                    latest.backendState == "NeedsLogin"
                                                                ) {
                                                                    val errMsg = latest.error.takeIf { it.isNotBlank() }
                                                                        ?: if (!isProxyDetour) {
                                                                            strings.tailscaleDirectDetourHint
                                                                        } else {
                                                                            strings.tailscaleFetchingAuthUrlHint
                                                                        }
                                                                    onShowMessage(errMsg)
                                                                }
                                                            } finally {
                                                                if (tailscaleStatusFlow.value.authUrl.isBlank()) {
                                                                    autoOpenBrowserWhenReady = false
                                                                }
                                                                retryingLogin = false
                                                                saving = false
                                                            }
                                                        }
                                                    },
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        if (retryingLogin) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(14.dp),
                                                                strokeWidth = 1.8.dp,
                                                                color = MaterialTheme.colorScheme.onPrimary,
                                                            )
                                                        }
                                                        Text(
                                                            text = strings.tailscaleRetryLogin,
                                                            style = MaterialTheme.typography.labelLarge.copy(
                                                                fontSize = 13.5.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                            ),
                                                            color = MaterialTheme.colorScheme.onPrimary,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        if (!isProxyDetour) {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = surfaces.block,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(40.dp)
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .prismPressable(enabled = !saving) {
                                                        updateConfig(
                                                            transform = { it.copy(detourMode = "PROXY") },
                                                            reloadIfRunning = true,
                                                        )
                                                    },
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(
                                                        text = strings.tailscaleSwitchToProxyDetour,
                                                        style = MaterialTheme.typography.labelLarge.copy(
                                                            fontSize = 13.5.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (phase == "inactive") {
                            PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                            Text(
                                text = strings.tailscaleNotLoadedDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                            )
                        } else if (phase == "failed" && tsStatus.error.isNotBlank()) {
                            PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                            Text(
                                text = tsStatus.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = errColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                            )
                        }
                    }
                }

                // 2. Exit Node & This Device (when connected, or saved exit node clear when disconnected)
                if (phase == "connected") {
                    item(key = "exit_and_self") {
                        val activeExit = tsStatus.exitNode
                        val activeExitLabel = when {
                            activeExit != null -> peerDisplayName(activeExit, tsStatus.magicDnsSuffix)
                            exitCandidates.isEmpty() -> strings.tailscaleExitNodeNoneAvailable
                            else -> strings.tailscaleExitNodeNone
                        }
                        val own = tsStatus.self
                        Column(modifier = Modifier.padding(top = 14.dp)) {
                            PrismGroupLabel(strings.tailscaleThisDevice)
                            PrismGroupedCard {
                                if (exitCandidates.isEmpty() && activeExit == null) {
                                    PrismSettingRow(
                                        title = strings.tailscaleExitNodeLabel,
                                        glyph = HacGlyph.Route,
                                        valueText = strings.tailscaleExitNodeNoneAvailable,
                                        showChevron = false,
                                    )
                                } else {
                                    PrismDropdownRow(
                                        title = strings.tailscaleExitNodeLabel,
                                        glyph = HacGlyph.Route,
                                        valueText = activeExitLabel,
                                        expanded = exitMenuOpen,
                                        onExpandedChange = { exitMenuOpen = it },
                                        actions = {
                                            buildList {
                                                add(
                                                    PrismMenuAction(
                                                        title = strings.tailscaleExitNodeNone,
                                                        selected = activeExit == null,
                                                        onClick = {
                                                            scope.launch {
                                                                onSetExitNode("", "").onFailure {
                                                                    onShowMessage(it.message ?: strings.tailscaleFailed)
                                                                }
                                                            }
                                                        },
                                                    ),
                                                )
                                                exitCandidates.forEach { peer ->
                                                    val label = peerDisplayName(peer, tsStatus.magicDnsSuffix)
                                                    val value = peer.tailscaleIps.firstOrNull() ?: peer.hostName
                                                    add(
                                                        PrismMenuAction(
                                                            title = label,
                                                            selected = activeExit?.stableId == peer.stableId,
                                                            onClick = {
                                                                scope.launch {
                                                                    onSetExitNode(peer.stableId, value).onFailure {
                                                                        onShowMessage(it.message ?: strings.tailscaleFailed)
                                                                    }
                                                                }
                                                            },
                                                        ),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }
                                if (own != null) {
                                    val ownName = peerDisplayName(own, tsStatus.magicDnsSuffix)
                                    PrismHairlineDivider(startIndent = 18.dp)
                                    TailscaleCopyRow(
                                        title = strings.tailscaleDeviceName,
                                        value = ownName,
                                        mono = false,
                                        onCopy = { copyToClipboard(ownName) },
                                    )
                                    own.tailscaleIps.forEach { ip ->
                                        PrismHairlineDivider(startIndent = 18.dp)
                                        TailscaleCopyRow(
                                            title = if (':' in ip) "IPv6" else "IPv4",
                                            value = ip,
                                            mono = true,
                                            onCopy = { copyToClipboard(ip) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 3. Peers (virtualized Online + collapsible & paginated Offline so 100+ devices stay instant)
                    if (peers.isEmpty()) {
                        item(key = "peers_empty") {
                            PrismGroupedCard(modifier = Modifier.padding(top = 14.dp)) {
                                Text(
                                    text = strings.tailscaleNoPeers,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 18.dp, horizontal = 16.dp),
                                )
                            }
                        }
                    } else {
                        if (peers.size >= TS_SEARCH_THRESHOLD || peerSearchTrimmed.isNotEmpty()) {
                            item(key = "peers_search") {
                                PrismSearchBar(
                                    value = peerQuery,
                                    onValueChange = { peerQuery = it },
                                    placeholder = strings.tailscaleSearchPeersHint,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 14.dp),
                                )
                            }
                        }
                        val isSearchingPeers = peerSearchTrimmed.isNotEmpty()
                        if (isSearchingPeers && filteredOnlinePeers.isEmpty() && filteredOfflinePeers.isEmpty()) {
                            item(key = "peers_no_match") {
                                PrismGroupedCard(modifier = Modifier.padding(top = 12.dp)) {
                                    Text(
                                        text = strings.tailscaleNoMatchingPeers,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 18.dp, horizontal = 16.dp),
                                    )
                                }
                            }
                        }
                        if (filteredOnlinePeers.isNotEmpty()) {
                            val visibleOnline = if (isSearchingPeers || filteredOnlinePeers.size <= onlineLimit) {
                                filteredOnlinePeers
                            } else {
                                filteredOnlinePeers.take(onlineLimit)
                            }
                            val onlineRemaining = (filteredOnlinePeers.size - visibleOnline.size).coerceAtLeast(0)
                            val showOnlineFooter = !isSearchingPeers && filteredOnlinePeers.size > TS_ONLINE_DEFAULT_LIMIT
                            val onlineTotalRows = visibleOnline.size + if (showOnlineFooter) 1 else 0
                            item(key = "online_peers_header") {
                                Box(modifier = Modifier.padding(top = 14.dp)) {
                                    PrismGroupLabel(strings.tailscaleOnlineSection(filteredOnlinePeers.size))
                                }
                            }
                            itemsIndexed(
                                items = visibleOnline,
                                key = { _, peer -> "ts_on:${peer.stableId}" },
                                contentType = { _, _ -> "ts_peer" },
                            ) { idx, peer ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(surfaces.card, sliceShape(idx, onlineTotalRows)),
                                ) {
                                    TailscalePeerRow(
                                        peer = peer,
                                        suffix = tsStatus.magicDnsSuffix,
                                        isCurrentExit = peer.exitNode || tsStatus.exitNode?.stableId == peer.stableId,
                                        onClick = {
                                            selectedPeerId = peer.stableId
                                            pingResult = null
                                            pingError = ""
                                            pinging = false
                                        },
                                    )
                                    if (idx < onlineTotalRows - 1) {
                                        PrismHairlineDivider(startIndent = 38.dp)
                                    }
                                }
                            }
                            if (showOnlineFooter) {
                                item(key = "online_peers_footer") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(surfaces.card, cardBottomShape)
                                            .prismRowClickable {
                                                onlineLimit = if (onlineRemaining > 0) {
                                                    onlineLimit + TS_OFFLINE_PAGE_SIZE
                                                } else {
                                                    TS_ONLINE_DEFAULT_LIMIT
                                                }
                                            }
                                            .padding(horizontal = 18.dp, vertical = 12.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (onlineRemaining > 0) {
                                                strings.tailscaleShowMorePeers(onlineRemaining)
                                            } else {
                                                strings.tailscaleCollapsePeers
                                            },
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Medium,
                                            color = primary,
                                        )
                                    }
                                }
                            }
                        }
                        if (filteredOfflinePeers.isNotEmpty()) {
                            val effectiveOfflineOpen = isSearchingPeers || offlineExpanded
                            val visibleOffline = if (!effectiveOfflineOpen) {
                                emptyList()
                            } else if (filteredOfflinePeers.size <= offlineLimit) {
                                filteredOfflinePeers
                            } else {
                                filteredOfflinePeers.take(offlineLimit)
                            }
                            val offlineRemaining = (filteredOfflinePeers.size - visibleOffline.size).coerceAtLeast(0)
                            val showOfflineMore = effectiveOfflineOpen && offlineRemaining > 0
                            item(key = "offline_peers_header") {
                                val chevronRot by animateFloatAsState(
                                    targetValue = if (effectiveOfflineOpen) 180f else 0f,
                                    animationSpec = PrismMotion.PressSpring,
                                    label = "tsOfflineChevron",
                                )
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 14.dp)
                                        .background(
                                            surfaces.card,
                                            if (effectiveOfflineOpen) cardTopShape else cardFullShape,
                                        ),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .prismRowClickable(enabled = !isSearchingPeers) {
                                                offlineExpanded = !offlineExpanded
                                                if (!offlineExpanded) offlineLimit = TS_OFFLINE_PAGE_SIZE
                                            }
                                            .padding(horizontal = 18.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = strings.tailscaleOfflineSection(filteredOfflinePeers.size),
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontSize = 14.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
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
                                    if (effectiveOfflineOpen) {
                                        PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                                    }
                                }
                            }
                            if (effectiveOfflineOpen) {
                                itemsIndexed(
                                    items = visibleOffline,
                                    key = { _, peer -> "ts_off:${peer.stableId}" },
                                    contentType = { _, _ -> "ts_peer" },
                                ) { idx, peer ->
                                    val isLastRow = (idx == visibleOffline.lastIndex) && !showOfflineMore
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(
                                                surfaces.card,
                                                if (isLastRow) cardBottomShape else RectangleShape,
                                            ),
                                    ) {
                                        TailscalePeerRow(
                                            peer = peer,
                                            suffix = tsStatus.magicDnsSuffix,
                                            isCurrentExit = peer.exitNode || tsStatus.exitNode?.stableId == peer.stableId,
                                            onClick = {
                                                selectedPeerId = peer.stableId
                                                pingResult = null
                                                pingError = ""
                                                pinging = false
                                            },
                                        )
                                        if (!isLastRow) {
                                            PrismHairlineDivider(startIndent = 38.dp)
                                        }
                                    }
                                }
                                if (showOfflineMore) {
                                    item(key = "offline_peers_more") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(surfaces.card, cardBottomShape)
                                                .prismRowClickable { offlineLimit += TS_OFFLINE_PAGE_SIZE }
                                                .padding(horizontal = 18.dp, vertical = 12.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = strings.tailscaleShowMorePeers(offlineRemaining),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                                color = primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (tsCfg.exitNode.isNotBlank()) {
                    item(key = "saved_exit") {
                        PrismGroupedCard(modifier = Modifier.padding(top = 14.dp)) {
                            PrismSettingRow(
                                title = strings.tailscaleExitNodeLabel,
                                glyph = HacGlyph.Route,
                                showChevron = false,
                                trailing = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = tsCfg.exitNode,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 13.5.sp,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 160.dp),
                                        )
                                        HacIcon(
                                            glyph = HacGlyph.Close,
                                            size = 14.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                        )
                                    }
                                },
                                onClick = {
                                    scope.launch {
                                        onSetExitNode("", "").onFailure {
                                            onShowMessage(it.message ?: strings.tailscaleFailed)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }

                // 4. Network & Routing options (instant apply, zero clutter)
                item(key = "network_options") {
                    Column(modifier = Modifier.padding(top = 14.dp)) {
                        PrismGroupLabel(strings.tailscaleNetworkSection)
                        PrismGroupedCard {
                            PrismDropdownRow(
                                title = strings.tailscaleDetourSection,
                                valueText = if (isProxyDetour) strings.tailscaleDetourProxy else strings.tailscaleDetourDirect,
                                expanded = detourMenuOpen,
                                onExpandedChange = { detourMenuOpen = it },
                                actions = {
                                    listOf(
                                        "DIRECT" to strings.tailscaleDetourDirect,
                                        "PROXY" to strings.tailscaleDetourProxy,
                                    ).map { (mode, label) ->
                                        PrismMenuAction(
                                            title = label,
                                            selected = (mode == "PROXY") == isProxyDetour,
                                            onClick = {
                                                updateConfig(
                                                    transform = { it.copy(detourMode = mode) },
                                                    reloadIfRunning = latestTsCfg.enabled,
                                                )
                                            },
                                        )
                                    }
                                },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.tailscaleAcceptRoutesLabel,
                                checked = tsCfg.acceptRoutes,
                                onCheckedChange = { checked ->
                                    updateConfig(
                                        transform = { it.copy(acceptRoutes = checked) },
                                        reloadIfRunning = latestTsCfg.enabled,
                                    )
                                },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.tailscaleExitLanLabel,
                                checked = tsCfg.exitNodeAllowLanAccess,
                                onCheckedChange = { checked ->
                                    updateConfig(
                                        transform = { it.copy(exitNodeAllowLanAccess = checked) },
                                        reloadIfRunning = latestTsCfg.enabled,
                                    )
                                },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.tailscaleEphemeralLabel,
                                checked = tsCfg.ephemeral,
                                onCheckedChange = { checked ->
                                    updateConfig(
                                        transform = { it.copy(ephemeral = checked) },
                                        reloadIfRunning = latestTsCfg.enabled,
                                    )
                                },
                            )
                        }
                    }
                }

                // 5. Device & Server (modal edit dialogs, clean single-line rows)
                item(key = "advanced_options") {
                    Column(modifier = Modifier.padding(top = 14.dp)) {
                        PrismGroupLabel(strings.tailscaleAdvancedSection)
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = strings.tailscaleHostnameLabel,
                                valueText = tsCfg.hostname.ifBlank { strings.tailscaleAutoValue },
                                onClick = {
                                    editDraft = tsCfg.hostname
                                    editingField = TailscaleEditField.HOSTNAME
                                },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = strings.tailscaleControlUrlLabel,
                                valueText = compactControlUrl(tsCfg.controlUrl, strings.tailscaleOfficialServer),
                                onClick = {
                                    editDraft = tsCfg.controlUrl
                                    editingField = TailscaleEditField.CONTROL_URL
                                },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = strings.tailscaleAuthKeyLabel,
                                valueText = if (tsCfg.authKey.isNotBlank()) {
                                    strings.tailscaleConfiguredValue
                                } else {
                                    strings.tailscaleNotSetValue
                                },
                                onClick = {
                                    editDraft = tsCfg.authKey
                                    showAuthKeyInDialog = false
                                    editingField = TailscaleEditField.AUTH_KEY
                                },
                            )
                        }
                    }
                }

                // 6. Sign Out / Reset Login (when connected, pending approval, or stuck in NeedsLogin)
                if (tsCfg.enabled && coreRunning && tsStatus.endpointActive &&
                    (tsStatus.backendState == "Running" || tsStatus.backendState == "NeedsMachineAuth" || phase == "needsLogin")
                ) {
                    item(key = "ts_signout") {
                        PrismGroupedCard(modifier = Modifier.padding(top = 14.dp)) {
                            PrismSettingRow(
                                title = if (tsStatus.backendState == "Running") {
                                    strings.tailscaleSignOutBtn
                                } else {
                                    strings.tailscaleResetLoginBtn
                                },
                                glyph = HacGlyph.Logout,
                                showChevron = false,
                                onClick = { signOutConfirmOpen = true },
                            )
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.tailscaleTitle,
            hazeState = hazeState,
            onBack = onBack,
            blurAllowed = headerNeedsBlur,
            onHeaderHeightChanged = { headerHeightPx = it },
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    // Modal edit dialogs for Hostname / Control Server / Auth Key
    editingField?.let { field ->
        val title = when (field) {
            TailscaleEditField.HOSTNAME -> strings.tailscaleHostnameLabel
            TailscaleEditField.CONTROL_URL -> strings.tailscaleControlUrlLabel
            TailscaleEditField.AUTH_KEY -> strings.tailscaleAuthKeyLabel
        }
        val isUrl = field == TailscaleEditField.CONTROL_URL
        val isKey = field == TailscaleEditField.AUTH_KEY
        val urlValid = !isUrl || SingBoxConfigBuilder.isValidTailscaleControlUrl(editDraft)

        PrismDialog(
            title = title,
            onDismiss = { editingField = null },
            confirmEnabled = urlValid && !saving,
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            onConfirm = {
                if (!urlValid) {
                    onShowMessage(strings.tailscaleControlUrlInvalid)
                    return@PrismDialog
                }
                val trimmed = editDraft.trim()
                updateConfig(
                    transform = { cfg ->
                        when (field) {
                            TailscaleEditField.HOSTNAME -> cfg.copy(hostname = trimmed)
                            TailscaleEditField.CONTROL_URL -> cfg.copy(controlUrl = trimmed)
                            TailscaleEditField.AUTH_KEY -> cfg.copy(authKey = trimmed)
                        }
                    },
                    reloadIfRunning = latestTsCfg.enabled,
                    notifySaved = true,
                    onSuccess = { editingField = null },
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrismTextField(
                    value = editDraft,
                    onValueChange = { editDraft = it },
                    singleLine = true,
                    mono = isUrl || isKey,
                    visualTransformation = if (isKey && !showAuthKeyInDialog) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    trailing = if (isKey) {
                        {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .prismRowClickable { showAuthKeyInDialog = !showAuthKeyInDialog }
                                    .padding(6.dp),
                            ) {
                                HacIcon(
                                    glyph = if (showAuthKeyInDialog) HacGlyph.EyeOff else HacGlyph.Eye,
                                    size = 18.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        null
                    },
                )
                if (isUrl && !urlValid) {
                    Text(
                        text = strings.tailscaleControlUrlInvalid,
                        style = MaterialTheme.typography.bodySmall,
                        color = errColor,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }

    // Peer Detail Dialog
    selectedPeer?.let { peer ->
        val peerName = peerDisplayName(peer, tsStatus.magicDnsSuffix)
        val firstIp = peer.tailscaleIps.firstOrNull().orEmpty()
        PrismDialog(
            title = peerName,
            onDismiss = { selectedPeerId = null },
            actionMode = PrismDialogActionMode.HEADER_CLOSE,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                PrismGroupedCard {
                    TailscaleCopyRow(
                        title = strings.tailscaleDeviceName,
                        value = peerName,
                        mono = false,
                        onCopy = { copyToClipboard(peerName) },
                    )
                    if (peer.exitNodeOption || peer.exitNode) {
                        PrismHairlineDivider(startIndent = 18.dp)
                        PrismSettingRow(
                            title = strings.tailscaleExitNodeLabel,
                            valueText = if (peer.exitNode) strings.tailscaleCurrentExitBadge else strings.tailscaleExitOptionBadge,
                            showChevron = false,
                        )
                    }
                    peer.tailscaleIps.forEach { ip ->
                        PrismHairlineDivider(startIndent = 18.dp)
                        TailscaleCopyRow(
                            title = if (':' in ip) "IPv6" else "IPv4",
                            value = ip,
                            mono = true,
                            onCopy = { copyToClipboard(ip) },
                        )
                    }
                    if (peer.dnsName.isNotBlank()) {
                        PrismHairlineDivider(startIndent = 18.dp)
                        TailscaleCopyRow(
                            title = strings.tailscaleMagicDnsLabel,
                            value = peer.dnsName,
                            mono = true,
                            onCopy = { copyToClipboard(peer.dnsName) },
                        )
                    }
                    if (peer.os.isNotBlank()) {
                        PrismHairlineDivider(startIndent = 18.dp)
                        PrismSettingRow(
                            title = strings.tailscalePeerOsLabel,
                            valueText = peer.os,
                            showChevron = false,
                        )
                    }
                    if (!peer.online && peer.lastSeen > 0L) {
                        PrismHairlineDivider(startIndent = 18.dp)
                        PrismSettingRow(
                            title = strings.tailscalePeerLastSeenLabel,
                            valueText = formatUnixSeconds(peer.lastSeen),
                            showChevron = false,
                        )
                    }
                    if (peer.keyExpiry > 0L) {
                        PrismHairlineDivider(startIndent = 18.dp)
                        PrismSettingRow(
                            title = strings.tailscalePeerKeyExpiryLabel,
                            valueText = formatUnixSeconds(peer.keyExpiry),
                            showChevron = false,
                        )
                    }
                }

                if (peer.online && firstIp.isNotBlank()) {
                    val pingLabel = when {
                        pinging -> strings.tailscalePinging
                        pingError.isNotBlank() -> pingError
                        pingResult != null -> {
                            val r = pingResult!!
                            val ms = r.latencyMs.roundToInt()
                            if (r.isDirect) {
                                strings.tailscalePingDirect(ms)
                            } else {
                                strings.tailscalePingRelayed(r.derpRegionCode.ifBlank { r.peerRelay }, ms)
                            }
                        }
                        else -> ""
                    }
                    PrismGroupedCard {
                        PrismSettingRow(
                            title = strings.tailscalePingBtn,
                            glyph = HacGlyph.Speed,
                            showChevron = false,
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (pingLabel.isNotBlank()) {
                                        Text(
                                            text = pingLabel,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (pingError.isNotBlank()) errColor else primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 160.dp),
                                        )
                                    }
                                    if (pinging) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = primary,
                                        )
                                    }
                                }
                            },
                            onClick = {
                                if (pinging) return@PrismSettingRow
                                scope.launch {
                                    pinging = true
                                    pingError = ""
                                    try {
                                        onPingPeer(firstIp).fold(
                                            onSuccess = { res ->
                                                if (res.error.isNotBlank()) {
                                                    pingResult = null
                                                    pingError = res.error
                                                } else {
                                                    pingResult = res
                                                }
                                            },
                                            onFailure = { err ->
                                                pingResult = null
                                                pingError = err.message ?: strings.tailscaleFailed
                                            },
                                        )
                                    } finally {
                                        pinging = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (signOutConfirmOpen) {
        PrismConfirmDialog(
            title = strings.tailscaleSignOutTitle,
            confirmText = if (tsStatus.backendState == "Running") strings.tailscaleSignOutBtn else strings.tailscaleResetLoginBtn,
            cancelText = strings.cancel,
            hint = strings.tailscaleSignOutHint,
            onDismiss = { signOutConfirmOpen = false },
            onConfirm = {
                signOutConfirmOpen = false
                scope.launch {
                    val hadKey = latestTsCfg.authKey.isNotBlank()
                    val res = onLogout()
                    if (res.isSuccess) {
                        onShowMessage(strings.tailscaleSignOutDone)
                    } else if (hadKey) {
                        onSaveTailscaleConfig({ it.copy(authKey = "") }, true).fold(
                            onSuccess = { onShowMessage(strings.tailscaleSignOutDone) },
                            onFailure = { err -> onShowMessage(err.message ?: strings.tailscaleFailed) },
                        )
                    } else {
                        onShowMessage(res.exceptionOrNull()?.message ?: strings.tailscaleFailed)
                    }
                }
            },
        )
    }
}

@Composable
private fun TailscaleCopyRow(
    title: String,
    value: String,
    mono: Boolean,
    onCopy: () -> Unit,
) {
    PrismSettingRow(
        title = title,
        showChevron = false,
        onClick = onCopy,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = value,
                    style = if (mono) {
                        MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.5.sp,
                        )
                    } else {
                        MaterialTheme.typography.bodyMedium
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 175.dp),
                )
                HacIcon(
                    glyph = HacGlyph.Copy,
                    size = 14.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }
        },
    )
}

@Composable
private fun TailscalePeerRow(
    peer: TailscalePeerStatus,
    suffix: String,
    isCurrentExit: Boolean,
    onClick: () -> Unit,
) {
    val strings = LocalStrings.current
    val primary = MaterialTheme.colorScheme.primary
    val name = peerDisplayName(peer, suffix)
    val ip = peer.tailscaleIps.firstOrNull().orEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .prismRowClickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(
                    if (peer.online) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f),
                ),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (ip.isNotBlank()) {
                Spacer(Modifier.height(1.dp))
                Text(
                    text = ip,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isCurrentExit) {
            Text(
                text = strings.tailscaleCurrentExitBadge,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = primary,
                maxLines = 1,
            )
        }
        HacIcon(
            glyph = HacGlyph.ChevronRight,
            size = 16.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
        )
    }
}
