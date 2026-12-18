package com.hacrubin.hacbox.ui.screens

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.repo.ApkAssetInfo
import com.hacrubin.hacbox.data.repo.DownloadPhase
import com.hacrubin.hacbox.data.repo.DownloadProgress
import com.hacrubin.hacbox.data.repo.InstallLaunchResult
import com.hacrubin.hacbox.data.repo.UpdateManager
import com.hacrubin.hacbox.data.repo.UpdateNetwork
import com.hacrubin.hacbox.data.repo.isAppUpdateAvailable
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.service.UpdateDownloadService
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.MarkdownReleaseNotes
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class UpdateTab {
    APP,
    CORE,
}

@Composable
fun UpdateScreen(
    settings: AppSettings,
    singBoxVersion: String,
    initialTab: UpdateTab = UpdateTab.APP,
    onUpdateRuleSets: suspend () -> Result<Int>,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val app = context.applicationContext as HacBoxApp
    val updater = app.updates
    val persisted by updater.state.collectAsStateWithLifecycle()
    val checking by updater.checking.collectAsStateWithLifecycle()
    val checkError by updater.error.collectAsStateWithLifecycle()
    val speed by updater.speed.collectAsStateWithLifecycle()
    val updateInfo = persisted.result
    val download = persisted.download
    val downloadProgress = if (download.asset != null && download.phase != DownloadPhase.READY) {
        DownloadProgress(download.bytes, download.total, speed)
    } else null
    val downloadedApk = updater.readyFileFor(download)?.takeIf {
        download.testDownload || updateInfo?.app?.apk == null || download.asset == updateInfo.app.apk
    }
    val shaVerified = downloadedApk != null && download.asset?.sha256?.isNotBlank() == true

    val tabs = remember { UpdateTab.entries }
    val pagerState = rememberPagerState(
        initialPage = initialTab.ordinal,
        pageCount = { tabs.size },
    )
    LaunchedEffect(initialTab) {
        if (pagerState.currentPage != initialTab.ordinal) {
            pagerState.scrollToPage(initialTab.ordinal)
        }
    }
    val activeTab = tabs[pagerState.currentPage.coerceIn(0, tabs.lastIndex)]

    var errorMessage by remember { mutableStateOf<String?>(null) }
    val visibleError = errorMessage ?: checkError ?: download.error
    var updatingRuleSets by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }

    fun runCheck() {
        errorMessage = null
        val proxyPort = UpdateNetwork.proxyPort(settings, app.coreController.coreState.value)
        updater.check(proxyPort)
    }

    fun launchInstall(file: File) {
        if (installing) return
        installing = true
        updater.setInstalling(true)
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { UpdateManager.installApk(context, file) }
            } finally {
                installing = false
                updater.setInstalling(false)
            }
            result.fold(
                onSuccess = { outcome ->
                    if (outcome == InstallLaunchResult.NEED_UNKNOWN_SOURCES_PERMISSION) {
                        onShowMessage(strings.installPermissionHint)
                    }
                },
                onFailure = { err ->
                    onShowMessage(err.message ?: "Install failed")
                },
            )
        }
    }

    fun startDownload(apk: ApkAssetInfo, testDownload: Boolean = false) {
        if (download.active) return
        errorMessage = null
        val isTest = testDownload || (download.testDownload && download.asset == apk)
        try {
            updater.prepare(apk, isTest)
        } catch (err: IllegalStateException) {
            errorMessage = err.message ?: "Download failed"
            return
        }
        runCatching {
            UpdateDownloadService.resume(context)
        }.onFailure { err ->
            val message = err.message ?: "Download failed"
            errorMessage = message
            updater.fail(message)
        }
    }

    val appInfo = updateInfo?.app
    val hasNewApp = isAppUpdateAvailable(appInfo, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)

    val headerHazeState = remember { HazeState() }
    val backdropHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val contentTopPadding = if (headerHeightPx > 0) {
        with(density) { headerHeightPx.toDp() } + 6.dp
    } else {
        statusBarTop + PrismHeaderDefaults.ContentHeight + 68.dp
    }

    val verifiedGreen = if (surfaces.isDark) Color(0xFF38D160) else Color(0xFF1F9D45)
    val displayVersionNumber = remember {
        val parts = BuildConfig.VERSION_NAME.substringBefore('-').split('.')
        if (parts.size >= 2) "${parts[0]}.${parts[1]}" else BuildConfig.VERSION_NAME
    }
    val appListState = rememberLazyListState()
    val coreListState = rememberLazyListState()
    val headerNeedsBlur by remember(pagerState, appListState, coreListState) {
        derivedStateOf {
            if (pagerState.currentPage == 0) appListState.canScrollBackward else coreListState.canScrollBackward
        }
    }
    var glassBounceSeq by remember { mutableIntStateOf(0) }
    val appHeroChecking = checking || download.phase == DownloadPhase.VERIFYING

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
            // Full-screen plush glass canvas spanning BOTH APP and CORE tabs:
            // simple, volumetric frosted glass forms with Q-elastic buoyancy & tab-swipe parallax.
            FullScreenPlushGlassBackdrop(
                animate = isResumed,
                checking = appHeroChecking,
                bounceSeq = glassBounceSeq,
                pagerPositionProvider = {
                    pagerState.currentPage + pagerState.currentPageOffsetFraction
                },
                scrollOffsetProvider = {
                    val activeState = if (pagerState.currentPage == 0) appListState else coreListState
                    if (activeState.firstVisibleItemIndex == 0) {
                        activeState.firstVisibleItemScrollOffset.toFloat()
                    } else {
                        720f
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(state = backdropHazeState),
            )

            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                key = { idx -> tabs[idx].name },
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val tab = tabs[page]
                LazyColumn(
                    state = if (tab == UpdateTab.APP) appListState else coreListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .prismVerticalOverscroll(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = contentTopPadding,
                        bottom = navBarBottom + 36.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (!visibleError.isNullOrBlank()) {
                        item(key = "error_banner") {
                            UpdateFloatingGlassPanel(
                                hazeState = backdropHazeState,
                                cornerRadius = 20.dp,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                tintOverride = Color(0xFFFF3B30).copy(alpha = if (surfaces.isDark) 0.24f else 0.14f),
                            ) {
                                Text(
                                    text = visibleError,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (surfaces.isDark) Color(0xFFFF8A80) else Color(0xFFD32F2F),
                                )
                            }
                        }
                    }

                    if (tab == UpdateTab.APP) {
                        item(key = "app_hero_stage") {
                            val appHeroTitle = when {
                                download.phase == DownloadPhase.READY -> if (download.testDownload) strings.updateTestReady else strings.updateReady
                                download.phase == DownloadPhase.DOWNLOADING -> strings.downloadingUpdate
                                download.phase == DownloadPhase.PAUSED -> strings.updatePaused
                                download.phase == DownloadPhase.VERIFYING -> strings.updateVerifying
                                download.phase == DownloadPhase.FAILED -> strings.updateRetry
                                checking -> strings.checkingUpdates
                                hasNewApp -> strings.newVersionAvailable(appInfo!!.latestVersion)
                                appInfo != null -> strings.upToDateTitle
                                else -> "HacBox v${BuildConfig.VERSION_NAME}"
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 20.dp, bottom = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                HacBoxBouncyAssemblyEmblem(
                                    animate = isResumed && pagerState.currentPage == UpdateTab.APP.ordinal,
                                    checking = appHeroChecking,
                                    externalBounceSeq = glassBounceSeq,
                                    onTapBounce = { glassBounceSeq++ },
                                )

                                Spacer(Modifier.height(18.dp))

                                HacBoxArtWordmark(
                                    versionDisplay = displayVersionNumber,
                                    newVersionBadge = if (hasNewApp) "v${appInfo!!.latestVersion}" else null,
                                )

                                Spacer(Modifier.height(10.dp))

                                Text(
                                    text = appHeroTitle,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = (-0.2).sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center,
                                )

                                Spacer(Modifier.height(4.dp))

                                val compactSubline = remember(
                                    persisted.checkedAt,
                                    hasNewApp,
                                    appInfo?.apk?.size,
                                    download.phase,
                                ) {
                                    buildList {
                                        add("v${BuildConfig.VERSION_NAME}")
                                        if ((hasNewApp || download.phase != DownloadPhase.IDLE) && appInfo?.apk != null) {
                                            add(FormatUtils.formatBytes(appInfo.apk.size))
                                        } else if (persisted.checkedAt > 0L) {
                                            add(FormatUtils.formatDate(persisted.checkedAt))
                                        }
                                    }.joinToString(" · ")
                                }

                                Text(
                                    text = compactSubline,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )

                                downloadProgress?.let { prog ->
                                    Spacer(Modifier.height(16.dp))
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp),
                                    ) {
                                        UpdateProgressCapsule(progress = prog.fraction, accentColor = primary)
                                        Spacer(Modifier.height(6.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = if (prog.totalBytes > 0L) {
                                                    "${FormatUtils.formatBytes(prog.downloadedBytes)} / ${FormatUtils.formatBytes(prog.totalBytes)}"
                                                } else {
                                                    FormatUtils.formatBytes(prog.downloadedBytes)
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = if (download.phase == DownloadPhase.PAUSED) {
                                                    strings.updatePaused
                                                } else {
                                                    val routeLabel = if (download.viaProxy) strings.updateViaProxy else strings.updateViaDirect
                                                    "$routeLabel · ${FormatUtils.formatSpeed(prog.speedBytesPerSec)}"
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                                color = primary,
                                            )
                                        }
                                    }
                                }

                                if (downloadedApk != null && shaVerified) {
                                    Spacer(Modifier.height(12.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        HacIcon(glyph = HacGlyph.Check, size = 14.dp, tint = verifiedGreen)
                                        Text(
                                            text = strings.sha256Verified,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = verifiedGreen,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(22.dp))

                                val heroCtaModifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp)

                                when {
                                    download.phase == DownloadPhase.DOWNLOADING -> {
                                        UpdateActionButton(
                                            label = strings.updatePause,
                                            filled = false,
                                            shape = CircleShape,
                                            onClick = {
                                                runCatching { UpdateDownloadService.pause(context) }
                                                    .onFailure { errorMessage = it.message }
                                            },
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    download.phase == DownloadPhase.VERIFYING -> {
                                        UpdateActionButton(
                                            label = strings.updateVerifying,
                                            enabled = false,
                                            shape = CircleShape,
                                            onClick = {},
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    (download.phase == DownloadPhase.PAUSED || download.phase == DownloadPhase.FAILED) &&
                                        download.asset != null -> {
                                        UpdateActionButton(
                                            label = strings.updateResume,
                                            enabled = !checking,
                                            glyph = HacGlyph.Download,
                                            shape = CircleShape,
                                            onClick = { startDownload(download.asset) },
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    downloadedApk != null && download.testDownload && hasNewApp && appInfo?.apk != null -> {
                                        UpdateActionButton(
                                            label = strings.downloadAndInstallBtn,
                                            enabled = !checking,
                                            glyph = HacGlyph.Download,
                                            shape = CircleShape,
                                            onClick = { startDownload(appInfo.apk) },
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    downloadedApk != null -> {
                                        UpdateActionButton(
                                            label = if (download.testDownload) strings.updateTestReady else strings.installDownloadedBtn,
                                            glyph = HacGlyph.Download,
                                            filled = true,
                                            enabled = !checking && !installing && !download.testDownload,
                                            shape = CircleShape,
                                            onClick = { launchInstall(downloadedApk) },
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    hasNewApp && appInfo?.apk != null -> {
                                        UpdateActionButton(
                                            label = strings.downloadAndInstallBtn,
                                            enabled = !checking,
                                            glyph = HacGlyph.Download,
                                            filled = true,
                                            shape = CircleShape,
                                            onClick = {
                                                HacHaptics.actionConfirm(view)
                                                glassBounceSeq++
                                                startDownload(appInfo.apk)
                                            },
                                            modifier = heroCtaModifier,
                                        )
                                    }

                                    else -> {
                                        UpdateActionButton(
                                            label = if (checking) strings.checkingUpdates else strings.checkNowBtn,
                                            glyph = HacGlyph.Sync,
                                            filled = true,
                                            enabled = !checking && !download.active && !installing,
                                            shape = CircleShape,
                                            onClick = {
                                                HacHaptics.actionConfirm(view)
                                                glassBounceSeq++
                                                runCheck()
                                            },
                                            modifier = heroCtaModifier,
                                        )
                                    }
                                }
                            }
                        }

                        if (BuildConfig.DEBUG &&
                            !hasNewApp &&
                            appInfo?.apk != null &&
                            (download.phase == DownloadPhase.IDLE || download.phase == DownloadPhase.READY)
                        ) {
                            item(key = "debug_download_test") {
                                UpdateActionButton(
                                    label = strings.updateTestDownload,
                                    enabled = !checking,
                                    filled = false,
                                    shape = CircleShape,
                                    onClick = { startDownload(appInfo.apk, testDownload = true) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 24.dp),
                                )
                            }
                        }

                        if (!appInfo?.releaseNotes.isNullOrBlank()) {
                            item(key = "release_notes") {
                                UpdateFloatingGlassPanel(
                                    hazeState = backdropHazeState,
                                    cornerRadius = 26.dp,
                                    contentPadding = PaddingValues(20.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = strings.releaseNotesLabel,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        val noteVersion = appInfo?.latestVersion?.takeIf { it.isNotBlank() }
                                            ?: BuildConfig.VERSION_NAME
                                        UpdateFrostedChip(text = "v$noteVersion")
                                    }
                                    Spacer(Modifier.height(14.dp))
                                    MarkdownReleaseNotes(appInfo!!.releaseNotes.trim())
                                }
                            }
                        }
                    } else {
                        // CORE & RULE-SETS TAB — matching floating frosted-glass panels over the unified glass canvas
                        item(key = "core_status_card") {
                            UpdateFloatingGlassPanel(
                                hazeState = backdropHazeState,
                                cornerRadius = 26.dp,
                                contentPadding = PaddingValues(20.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(15.dp),
                                        color = primary.copy(alpha = if (surfaces.isDark) 0.20f else 0.12f),
                                        modifier = Modifier.size(46.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            HacIcon(
                                                glyph = HacGlyph.Memory,
                                                size = 22.dp,
                                                tint = primary,
                                                filled = true,
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(13.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.coreUpdateCardTitle,
                                            style = MaterialTheme.typography.titleMedium.copy(
                                                fontSize = 17.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "sing-box v$singBoxVersion · 16 KB ELF",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(16.dp))

                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = if (surfaces.isDark) {
                                        Color.White.copy(alpha = 0.06f)
                                    } else {
                                        Color.White.copy(alpha = 0.56f)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 13.dp),
                                        verticalArrangement = Arrangement.spacedBy(9.dp),
                                    ) {
                                        CoreVersionMetricRow(
                                            label = strings.currentVersionLabel,
                                            value = "v$singBoxVersion",
                                            highlighted = true,
                                        )
                                    }
                                }
                            }
                        }

                        item(key = "ruleset_hot_update") {
                            UpdateFloatingGlassPanel(
                                hazeState = backdropHazeState,
                                cornerRadius = 26.dp,
                                contentPadding = PaddingValues(20.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (surfaces.isDark) {
                                            Color.White.copy(alpha = 0.08f)
                                        } else {
                                            primary.copy(alpha = 0.10f)
                                        },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            HacIcon(
                                                glyph = HacGlyph.RuleSets,
                                                size = 18.dp,
                                                tint = primary,
                                            )
                                        }
                                    }
                                    Text(
                                        text = strings.ruleSetHotUpdateTitle,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                Spacer(Modifier.height(14.dp))
                                UpdateActionButton(
                                    label = if (updatingRuleSets) strings.updatingRuleSets else strings.updateRuleSetsNowBtn,
                                    glyph = HacGlyph.Sync,
                                    filled = false,
                                    enabled = !updatingRuleSets,
                                    shape = CircleShape,
                                    onClick = {
                                        HacHaptics.actionConfirm(view)
                                        glassBounceSeq++
                                        updatingRuleSets = true
                                        scope.launch {
                                            val res = onUpdateRuleSets()
                                            updatingRuleSets = false
                                            val msg = res.fold(
                                                onSuccess = { strings.ruleSetsUpdated(it) },
                                                onFailure = { strings.ruleSetsUpdateFailed(it.message ?: "") },
                                            )
                                            onShowMessage(msg)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }

        val tabTrackColor = if (surfaces.isDark) {
            Color.White.copy(alpha = 0.09f)
        } else {
            Color.White.copy(alpha = 0.56f)
        }
        val tabIndicatorColor = if (surfaces.isDark) {
            Color.White.copy(alpha = 0.17f)
        } else {
            Color.White.copy(alpha = 0.94f)
        }
        val tabBorderBrush = remember(surfaces.isDark) {
            Brush.verticalGradient(
                colors = if (surfaces.isDark) {
                    listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.03f))
                } else {
                    listOf(Color.White.copy(alpha = 0.90f), Color.White.copy(alpha = 0.25f))
                },
            )
        }

        PrismSecondaryHeader(
            title = strings.updateCenterTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            onHeaderHeightChanged = { headerHeightPx = it },
            actions = {
                // Open public GitHub Releases page directly
                PrismTopIconButton(
                    glyph = HacGlyph.Link,
                    contentDescription = strings.openGithubReleases,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = {
                        HacHaptics.selectTick(view)
                        val targetUrl = appInfo?.htmlUrl?.takeIf { it.isNotBlank() }
                            ?: UpdateManager.GITHUB_RELEASES_URL
                        runCatching { uriHandler.openUri(targetUrl) }
                    },
                )
                PrismTopIconButton(
                    glyph = HacGlyph.Sync,
                    contentDescription = null,
                    tint = primary,
                    enabled = !checking && !download.active && !installing,
                    loading = checking,
                    onClick = {
                        HacHaptics.actionConfirm(view)
                        glassBounceSeq++
                        runCheck()
                    },
                )
            },
            subHeader = {
                PrismSegmentedControl(
                    options = tabs,
                    selected = activeTab,
                    labelOf = { tab ->
                        when (tab) {
                            UpdateTab.APP -> strings.updateTabApp
                            UpdateTab.CORE -> strings.updateTabCore
                        }
                    },
                    onSelect = { target ->
                        scope.launch {
                            pagerState.animateScrollToPage(
                                page = target.ordinal,
                                animationSpec = spring(dampingRatio = 0.90f, stiffness = 420f),
                            )
                        }
                    },
                    trackColor = tabTrackColor,
                    indicatorColor = tabIndicatorColor,
                    trackBorderBrush = tabBorderBrush,
                    pagePositionProvider = {
                        pagerState.currentPage + pagerState.currentPageOffsetFraction
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            },
        )
    }
}

/**
 * Derives an analogous companion color strictly from HacBox's live `primary` theme color
 * via HSL hue rotation, preserving pure monochrome palettes when saturation is near zero.
 */
private fun deriveAnalogousColor(
    base: Color,
    hueShiftDeg: Float,
    lightnessDelta: Float,
    saturationScale: Float = 1f,
): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(base.toArgb(), hsl)
    if (hsl[1] < 0.08f) {
        hsl[2] = (hsl[2] + lightnessDelta).coerceIn(0.08f, 0.94f)
        return Color(ColorUtils.HSLToColor(hsl))
    }
    hsl[0] = ((hsl[0] + hueShiftDeg) % 360f + 360f) % 360f
    hsl[1] = (hsl[1] * saturationScale).coerceIn(0.18f, 0.96f)
    hsl[2] = (hsl[2] + lightnessDelta).coerceIn(0.16f, 0.88f)
    return Color(ColorUtils.HSLToColor(hsl))
}

private data class UpdateGlassPalette(
    val primary: Color,
    val analogBright: Color,
    val analogDeep: Color,
    val isDark: Boolean,
)

@Composable
private fun rememberUpdateGlassPalette(): UpdateGlassPalette {
    val primary = MaterialTheme.colorScheme.primary
    val isDark = LocalPrismSurfaces.current.isDark
    return remember(primary, isDark) {
        UpdateGlassPalette(
            primary = primary,
            analogBright = deriveAnalogousColor(
                base = primary,
                hueShiftDeg = 20f,
                lightnessDelta = if (isDark) 0.11f else 0.07f,
                saturationScale = 1.04f,
            ),
            analogDeep = deriveAnalogousColor(
                base = primary,
                hueShiftDeg = -18f,
                lightnessDelta = if (isDark) -0.06f else -0.08f,
                saturationScale = 0.96f,
            ),
            isDark = isDark,
        )
    }
}

/**
 * Full-screen simple volumetric frosted-glass studio backdrop:
 * - Zero thin flowing lines, zero particles, zero wireframe rings.
 * - Three large, clean, sculptural rounded-squircle glass volumes tinted strictly from HacBox's
 *   active theme palette (Light / Dark / Pure-Black & dynamic accent adaptive).
 * - Pure GPU `graphicsLayer` transforms (volume-preserving Q-elastic squash-stretch breathing,
 *   tactile spring bounce on interaction, smooth horizontal parallax across APP <-> CORE tabs)
 *   so frame times stay locked well inside 120Hz budget.
 */
@Composable
private fun FullScreenPlushGlassBackdrop(
    animate: Boolean,
    checking: Boolean,
    bounceSeq: Int,
    pagerPositionProvider: () -> Float,
    scrollOffsetProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    val palette = rememberUpdateGlassPalette()
    val primary = palette.primary
    val analogBright = palette.analogBright
    val analogDeep = palette.analogDeep
    val isDark = palette.isDark

    // Calm volume-preserving buoyancy cycle (auto-paused when screen is not resumed)
    val floatPhaseState = if (animate) {
        val transition = rememberInfiniteTransition(label = "plushGlassFloat")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = if (checking) 3600 else 8600,
                    easing = LinearEasing,
                ),
                repeatMode = RepeatMode.Restart,
            ),
            label = "plushFloatPhase",
        )
    } else null

    // Tactile Q-elastic spring recoil across the large glass volumes on tap / check / action
    val bounceAnim = remember { Animatable(0f) }
    LaunchedEffect(bounceSeq) {
        if (bounceSeq > 0) {
            bounceAnim.snapTo(0f)
            bounceAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 120, easing = FastOutSlowInEasing),
            )
            bounceAnim.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = 0.36f,
                    stiffness = 210f,
                ),
            )
        }
    }

    val washBrush = remember(primary, analogBright, analogDeep, isDark) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to primary.copy(alpha = if (isDark) 0.18f else 0.11f),
                0.42f to analogBright.copy(alpha = if (isDark) 0.08f else 0.05f),
                0.82f to analogDeep.copy(alpha = if (isDark) 0.05f else 0.03f),
                1.00f to Color.Transparent,
            ),
        )
    }

    BoxWithConstraints(
        modifier = modifier
            .clipToBounds()
            .background(washBrush),
    ) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }
        val hPx = with(density) { maxHeight.toPx() }

        // Large Volumetric Glass Block 1 — Upper-Left plush translucent squircle
        PlushGlassVolumeBlock(
            size = 264.dp,
            cornerRadius = 74.dp,
            bodyTopLeft = analogBright.copy(alpha = if (isDark) 0.30f else 0.24f),
            bodyBottomRight = primary.copy(alpha = if (isDark) 0.10f else 0.08f),
            rimHighlight = if (isDark) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.82f),
            modifier = Modifier.graphicsLayer {
                val p = floatPhaseState?.value ?: 0f
                val b = bounceAnim.value
                val pager = pagerPositionProvider().coerceIn(0f, 1f)
                val scroll = (scrollOffsetProvider() * 0.18f).coerceIn(0f, 180f)
                val breath = sin(p)
                translationX = -wPx * 0.22f + cos(p) * 10.dp.toPx() - pager * wPx * 0.16f
                translationY = hPx * 0.04f + breath * 12.dp.toPx() - scroll - b * 10.dp.toPx()
                rotationZ = -14f + sin(p + 0.6f) * 2.8f - b * 3.5f
                scaleX = 1f + breath * 0.032f + b * 0.075f
                scaleY = 1f - breath * 0.025f - b * 0.055f
            },
        )

        // Large Volumetric Glass Block 2 — Mid-Right sculptural accent glass pillow (glows through floating cards!)
        PlushGlassVolumeBlock(
            size = 296.dp,
            cornerRadius = 88.dp,
            bodyTopLeft = primary.copy(alpha = if (isDark) 0.34f else 0.26f),
            bodyBottomRight = analogDeep.copy(alpha = if (isDark) 0.12f else 0.09f),
            rimHighlight = if (isDark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.80f),
            modifier = Modifier.graphicsLayer {
                val p = floatPhaseState?.value ?: 0f
                val b = bounceAnim.value
                val pager = pagerPositionProvider().coerceIn(0f, 1f)
                val scroll = (scrollOffsetProvider() * 0.22f).coerceIn(0f, 220f)
                val breath = cos(p + 0.8f)
                translationX = wPx * 0.56f + sin(p) * 11.dp.toPx() - pager * wPx * 0.24f
                translationY = hPx * 0.34f + breath * 14.dp.toPx() - scroll + b * 12.dp.toPx()
                rotationZ = 18f + cos(p) * 3.2f + b * 4.2f
                scaleX = 1f - breath * 0.030f - b * 0.050f
                scaleY = 1f + breath * 0.036f + b * 0.078f
            },
        )

        // Large Volumetric Glass Block 3 — Lower-Left frosted glass block anchoring the floating Release Notes / Core panels
        PlushGlassVolumeBlock(
            size = 252.dp,
            cornerRadius = 72.dp,
            bodyTopLeft = analogBright.copy(alpha = if (isDark) 0.26f else 0.20f),
            bodyBottomRight = primary.copy(alpha = if (isDark) 0.09f else 0.07f),
            rimHighlight = if (isDark) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.78f),
            modifier = Modifier.graphicsLayer {
                val p = floatPhaseState?.value ?: 0f
                val b = bounceAnim.value
                val pager = pagerPositionProvider().coerceIn(0f, 1f)
                val scroll = (scrollOffsetProvider() * 0.14f).coerceIn(0f, 150f)
                val breath = sin(p + 2.1f)
                translationX = -wPx * 0.16f + sin(p + 1.2f) * 9.dp.toPx() + pager * wPx * 0.18f
                translationY = hPx * 0.65f + breath * 11.dp.toPx() - scroll - b * 8.dp.toPx()
                rotationZ = 24f + sin(p + 1.5f) * 2.5f - b * 3.0f
                scaleX = 1f + breath * 0.028f + b * 0.062f
                scaleY = 1f - breath * 0.022f - b * 0.044f
            },
        )
    }
}

/**
 * Single large static volumetric frosted-glass rounded squircle rendered once into a GPU layer.
 * Zero per-frame redraw — animated purely via parent `graphicsLayer` transforms.
 */
@Composable
private fun PlushGlassVolumeBlock(
    size: Dp,
    cornerRadius: Dp,
    bodyTopLeft: Color,
    bodyBottomRight: Color,
    rimHighlight: Color,
    modifier: Modifier = Modifier,
) {
    val bodyBrush = remember(bodyTopLeft, bodyBottomRight) {
        Brush.linearGradient(
            colors = listOf(bodyTopLeft, bodyBottomRight),
            start = Offset.Zero,
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
        )
    }
    val innerGlossBrush = remember(rimHighlight) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.0f to rimHighlight.copy(alpha = rimHighlight.alpha * 0.42f),
                0.42f to Color.Transparent,
                1.0f to Color.Transparent,
            ),
            start = Offset.Zero,
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
        )
    }
    val rimBrush = remember(rimHighlight) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.0f to rimHighlight,
                0.48f to rimHighlight.copy(alpha = rimHighlight.alpha * 0.16f),
                1.0f to Color.Transparent,
            ),
            start = Offset.Zero,
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
        )
    }

    Box(
        modifier = modifier
            .size(size)
            .drawBehind {
                val r = cornerRadius.toPx()
                val cr = CornerRadius(r, r)
                drawRoundRect(brush = bodyBrush, cornerRadius = cr)
                drawRoundRect(brush = innerGlossBrush, cornerRadius = cr)
                drawRoundRect(
                    brush = rimBrush,
                    cornerRadius = cr,
                    style = Stroke(width = 1.25.dp.toPx()),
                )
            },
    )
}

/**
 * HacBox's signature dual rounded-square brand mark brought to life with Q-elastic assembly motion:
 * - Two sculptural overlapping rounded squares (back plush theme-accent square + front frosted-glass square)
 * - Bounces cleanly from subtle anticipation into the assembled HacBox logo on entry, tap, or update check
 * - Pure GPU `graphicsLayer` motion + subtle glass specular sheen sweep on snap-together.
 */
@Composable
private fun HacBoxBouncyAssemblyEmblem(
    animate: Boolean,
    checking: Boolean,
    externalBounceSeq: Int,
    onTapBounce: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val palette = rememberUpdateGlassPalette()
    val primary = palette.primary
    val analogBright = palette.analogBright
    val analogDeep = palette.analogDeep
    val isDark = palette.isDark
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    // Assembly progress per block: 1f = separated anticipation, 0f = cleanly assembled final HacBox icon
    val backSplit = remember { Animatable(1f) }
    val frontSplit = remember { Animatable(1f) }
    val tapSquash = remember { Animatable(0f) }
    val glassSheen = remember { Animatable(2f) }

    suspend fun playAssembleSnap(fromEntry: Boolean) {
        if (!fromEntry) {
            // Brief Q-elastic anticipation hop before snapping back together
            scope.launch {
                tapSquash.animateTo(1f, tween(95, easing = FastOutSlowInEasing))
                tapSquash.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = 290f))
            }
            scope.launch {
                backSplit.animateTo(0.72f, tween(110, easing = FastOutSlowInEasing))
                backSplit.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = 270f))
            }
            scope.launch {
                frontSplit.animateTo(0.78f, tween(120, easing = FastOutSlowInEasing))
                delay(45)
                frontSplit.animateTo(0f, spring(dampingRatio = 0.38f, stiffness = 250f))
            }
            scope.launch {
                delay(140)
                glassSheen.snapTo(-0.35f)
                glassSheen.animateTo(1.35f, tween(560, easing = FastOutSlowInEasing))
                glassSheen.snapTo(2f)
            }
        } else {
            backSplit.snapTo(1f)
            frontSplit.snapTo(1f)
            delay(60)
            scope.launch {
                backSplit.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 260f))
            }
            delay(75)
            scope.launch {
                frontSplit.animateTo(0f, spring(dampingRatio = 0.40f, stiffness = 240f))
            }
            delay(180)
            glassSheen.snapTo(-0.35f)
            glassSheen.animateTo(1.35f, tween(600, easing = FastOutSlowInEasing))
            glassSheen.snapTo(2f)
        }
    }

    // Play Q-elastic assembly on first appearance
    LaunchedEffect(Unit) {
        playAssembleSnap(fromEntry = true)
    }

    // Replay Q-elastic bounce assembly whenever triggered externally (e.g. Check Updates button)
    var lastHandledSeq by remember { mutableIntStateOf(externalBounceSeq) }
    LaunchedEffect(externalBounceSeq) {
        if (externalBounceSeq > lastHandledSeq) {
            lastHandledSeq = externalBounceSeq
            playAssembleSnap(fromEntry = false)
        }
    }

    // While actively checking updates, gently bounce-assemble every ~1.25s
    LaunchedEffect(animate, checking) {
        if (animate && checking) {
            while (true) {
                delay(1250)
                playAssembleSnap(fromEntry = false)
            }
        }
    }

    // Ultra-calm idle breathing keeping both squares cleanly assembled
    val idleBreathState = if (animate) {
        val transition = rememberInfiniteTransition(label = "emblemIdleBreath")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "emblemBreathPhase",
        )
    } else null

    val cubeTop = remember(analogBright, isDark) {
        lerp(analogBright, Color.White, if (isDark) 0.22f else 0.28f)
    }
    val cubeBottom = remember(analogDeep, isDark) {
        lerp(analogDeep, Color.Black, if (isDark) 0.14f else 0.18f)
    }
    val backCubeBrush = remember(cubeTop, primary, cubeBottom) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.0f to cubeTop,
                0.55f to primary,
                1.0f to cubeBottom,
            ),
            start = Offset.Zero,
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
        )
    }
    val frontGlassFill = if (isDark) {
        lerp(surfaces.card, Color.White, 0.36f).copy(alpha = 0.58f)
    } else {
        Color.White.copy(alpha = 0.64f)
    }
    val frontGlassRim = remember(isDark) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.0f to Color.White.copy(alpha = if (isDark) 0.72f else 0.98f),
                0.55f to Color.White.copy(alpha = if (isDark) 0.26f else 0.65f),
                1.0f to Color.White.copy(alpha = if (isDark) 0.10f else 0.40f),
            ),
            start = Offset.Zero,
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
        )
    }
    val pedestalGlow = remember(primary, analogBright, isDark) {
        Brush.radialGradient(
            colorStops = arrayOf(
                0.0f to primary.copy(alpha = if (isDark) 0.32f else 0.18f),
                0.55f to analogBright.copy(alpha = if (isDark) 0.10f else 0.06f),
                1.0f to Color.Transparent,
            ),
        )
    }
    val sheenPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
        }
    }
    val sheenMatrix = remember { android.graphics.Matrix() }
    val sheenCache = remember(isDark) {
        object {
            var dim = -1f
            var shader: android.graphics.LinearGradient? = null
        }
    }

    Box(
        modifier = Modifier
            .size(124.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    HacHaptics.selectTick(view)
                    onTapBounce()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        // Soft luminous ambient cushion beneath the assembled icon
        Box(
            modifier = Modifier
                .size(116.dp)
                .graphicsLayer {
                    val breath = sin(idleBreathState?.value ?: 0f)
                    val s = 1f + breath * 0.03f
                    scaleX = s
                    scaleY = s
                }
                .background(pedestalGlow, CircleShape),
        )

        // Rounded Square 1 (Back-Right): Plush theme-primary rounded square
        Box(
            modifier = Modifier
                .size(66.dp)
                .graphicsLayer {
                    val split = backSplit.value
                    val sq = tapSquash.value
                    val breath = sin(idleBreathState?.value ?: 0f)
                    // Final assembled offset sits upper-right (+10dp, -10dp), matching ic_launcher_foreground
                    translationX = (10f + split * 15f).dp.toPx()
                    translationY = (-10f - split * 12f + breath * 1.4f - sq * 4f).dp.toPx()
                    rotationZ = split * 11f + breath * 0.9f
                    scaleX = (1f - split * 0.12f) * (1f + sq * 0.07f + breath * 0.012f)
                    scaleY = (1f - split * 0.12f) * (1f - sq * 0.06f - breath * 0.008f)
                }
                .shadow(
                    elevation = 14.dp,
                    shape = RoundedCornerShape(18.dp),
                    clip = false,
                    ambientColor = primary.copy(alpha = if (isDark) 0.45f else 0.24f),
                    spotColor = primary.copy(alpha = if (isDark) 0.55f else 0.30f),
                )
                .clip(RoundedCornerShape(18.dp))
                .background(backCubeBrush)
                .drawBehind {
                    // Subtle upper-left jelly specular rim
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(Color.White.copy(alpha = 0.44f), Color.Transparent),
                            start = Offset.Zero,
                            end = Offset(size.width * 0.7f, size.height * 0.7f),
                        ),
                        cornerRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx()),
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                },
        )

        // Rounded Square 2 (Front-Left): True translucent frosted glass — naturally reveals soft tinted
        // light-blue ONLY where it physically overlaps Square 1, staying pure glass when separated.
        Box(
            modifier = Modifier
                .size(58.dp)
                .graphicsLayer {
                    val split = frontSplit.value
                    val sq = tapSquash.value
                    val breath = sin(idleBreathState?.value ?: 0f)
                    // Final assembled offset sits lower-left (-11dp, +10dp), overlapping Square 1 cleanly
                    translationX = (-11f - split * 16f).dp.toPx()
                    translationY = (10f + split * 13f - breath * 1.4f - sq * 2f).dp.toPx()
                    rotationZ = -split * 12f - breath * 0.8f
                    scaleX = (1f - split * 0.12f) * (1f + sq * 0.08f - breath * 0.008f)
                    scaleY = (1f - split * 0.12f) * (1f - sq * 0.07f + breath * 0.012f)
                }
                .shadow(
                    elevation = if (isDark) 12.dp else 10.dp,
                    shape = RoundedCornerShape(16.dp),
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = if (isDark) 0.36f else 0.08f),
                    spotColor = Color.Black.copy(alpha = if (isDark) 0.44f else 0.12f),
                )
                .clip(RoundedCornerShape(16.dp))
                .background(frontGlassFill)
                .drawBehind {
                    val w = size.width
                    val h = size.height
                    val cr = CornerRadius(16.dp.toPx(), 16.dp.toPx())

                    // Subtle diagonal frosted-glass surface luster (no static inner tint block)
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = if (isDark) 0.22f else 0.34f),
                                Color.Transparent,
                            ),
                            start = Offset.Zero,
                            end = Offset(w * 0.85f, h * 0.85f),
                        ),
                        cornerRadius = cr,
                    )

                    // Crisp glass sheen sweep upon snap-assembly
                    val sheenPos = glassSheen.value
                    if (sheenPos in -0.35f..1.35f) {
                        if (sheenCache.dim != w || sheenCache.shader == null) {
                            sheenCache.dim = w
                            val band = w * 0.34f
                            sheenCache.shader = android.graphics.LinearGradient(
                                -band,
                                0f,
                                band,
                                h,
                                intArrayOf(
                                    Color.Transparent.toArgb(),
                                    Color.White.copy(alpha = if (isDark) 0.46f else 0.78f).toArgb(),
                                    Color.Transparent.toArgb(),
                                ),
                                floatArrayOf(0f, 0.5f, 1f),
                                android.graphics.Shader.TileMode.CLAMP,
                            )
                        }
                        drawIntoCanvas { canvas ->
                            sheenMatrix.setTranslate(w * sheenPos, 0f)
                            sheenCache.shader?.setLocalMatrix(sheenMatrix)
                            sheenPaint.shader = sheenCache.shader
                            canvas.nativeCanvas.drawRect(0f, 0f, w, h, sheenPaint)
                        }
                    }

                    // Crisp luminous inner frosted-glass rim
                    drawRoundRect(
                        brush = frontGlassRim,
                        cornerRadius = cr,
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                },
        )
    }
}

/**
 * Bespoke stylized HacBox wordmark harmonized with the dual-squircle frosted-glass aesthetic:
 * - Sculpted two-tone gradient lettering ("Hac" deep architectural ink + "Box" plush prism accent)
 * - Paired with a sleek floating frosted-glass version squircle tag ("0.2").
 */
@Composable
private fun HacBoxArtWordmark(
    versionDisplay: String,
    newVersionBadge: String?,
) {
    val palette = rememberUpdateGlassPalette()
    val primary = palette.primary
    val analogBright = palette.analogBright
    val analogDeep = palette.analogDeep
    val isDark = palette.isDark

    val hacInkBrush = remember(primary, analogBright, analogDeep, isDark) {
        Brush.verticalGradient(
            colors = if (isDark) {
                listOf(Color.White, lerp(Color.White, analogBright, 0.30f))
            } else {
                listOf(lerp(Color(0xFF101522), analogDeep, 0.28f), lerp(Color(0xFF28344E), primary, 0.44f))
            },
        )
    }
    val boxPrismBrush = remember(primary, analogBright, analogDeep, isDark) {
        Brush.linearGradient(
            colors = if (isDark) {
                listOf(lerp(analogBright, Color.White, 0.26f), primary, analogDeep)
            } else {
                listOf(analogBright, primary, analogDeep)
            },
        )
    }

    val wordmarkText = remember(hacInkBrush, boxPrismBrush, primary, isDark) {
        buildAnnotatedString {
            withStyle(
                SpanStyle(
                    brush = hacInkBrush,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-1.1).sp,
                    shadow = Shadow(
                        color = primary.copy(alpha = if (isDark) 0.22f else 0.14f),
                        offset = Offset(0f, 3f),
                        blurRadius = 10f,
                    ),
                ),
            ) {
                append("Hac")
            }
            withStyle(
                SpanStyle(
                    brush = boxPrismBrush,
                    fontWeight = FontWeight.Black,
                    letterSpacing = (-0.9).sp,
                    shadow = Shadow(
                        color = primary.copy(alpha = if (isDark) 0.42f else 0.24f),
                        offset = Offset(0f, 4f),
                        blurRadius = 14f,
                    ),
                ),
            ) {
                append("Box")
            }
        }
    }

    val badgeShape = RoundedCornerShape(10.dp)
    val badgeBg = if (isDark) {
        Color.White.copy(alpha = 0.12f)
    } else {
        Color.White.copy(alpha = 0.74f)
    }
    val badgeRim = remember(primary, isDark) {
        Brush.verticalGradient(
            colors = if (isDark) {
                listOf(Color.White.copy(alpha = 0.28f), primary.copy(alpha = 0.24f))
            } else {
                listOf(Color.White.copy(alpha = 0.96f), primary.copy(alpha = 0.24f))
            },
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = wordmarkText,
            style = MaterialTheme.typography.headlineLarge.copy(
                fontSize = 35.sp,
                lineHeight = 40.sp,
            ),
        )

        Box(
            modifier = Modifier
                .clip(badgeShape)
                .background(badgeBg)
                .border(0.9.dp, badgeRim, badgeShape)
                .padding(horizontal = 9.dp, vertical = 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = versionDisplay,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                    fontFeatureSettings = "tnum",
                ),
                color = if (isDark) lerp(analogBright, Color.White, 0.28f) else primary,
            )
        }

        if (!newVersionBadge.isNullOrBlank()) {
            Surface(
                shape = CircleShape,
                color = primary.copy(alpha = if (isDark) 0.24f else 0.14f),
            ) {
                Text(
                    text = "NEW $newVersionBadge",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = primary,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                )
            }
        }
    }
}

/**
 * Floating frosted-glass panel hovering over the full-screen plush glass canvas.
 * Uses real `hazeEffect` blur on Android 12+ (with clean luminous frosted fallback on older APIs),
 * soft airy elevation shadow, and a whisper-thin top light-catch specular edge.
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
private fun UpdateFloatingGlassPanel(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 26.dp,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    tintOverride: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val isDark = surfaces.isDark
    val shape = RoundedCornerShape(cornerRadius)
    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val glassTint = tintOverride ?: if (isDark) {
        surfaces.card.copy(alpha = if (blurSupported) 0.56f else 0.86f)
    } else {
        Color.White.copy(alpha = if (blurSupported) 0.68f else 0.90f)
    }

    val glassHazeStyle = remember(glassTint) {
        HazeStyle(
            backgroundColor = Color.Transparent,
            tint = HazeTint(glassTint),
            blurRadius = 26.dp,
            noiseFactor = 0f,
        )
    }

    val specularRimBrush = remember(isDark) {
        Brush.verticalGradient(
            colorStops = if (isDark) {
                arrayOf(
                    0.0f to Color.White.copy(alpha = 0.16f),
                    0.35f to Color.White.copy(alpha = 0.05f),
                    1.0f to Color.Transparent,
                )
            } else {
                arrayOf(
                    0.0f to Color.White.copy(alpha = 0.92f),
                    0.45f to Color.White.copy(alpha = 0.36f),
                    1.0f to Color.White.copy(alpha = 0.12f),
                )
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = if (isDark) 16.dp else 12.dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = if (isDark) 0.30f else 0.05f),
                spotColor = Color.Black.copy(alpha = if (isDark) 0.38f else 0.08f),
            )
            .clip(shape)
            .hazeEffect(state = hazeState, style = glassHazeStyle) {
                blurEnabled = blurSupported
                inputScale = HazeInputScale.Fixed(0.35f)
            }
            .then(
                if (!blurSupported) Modifier.background(glassTint) else Modifier,
            )
            .border(0.9.dp, specularRimBrush, shape)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
private fun UpdateFrostedChip(
    text: String,
) {
    val surfaces = LocalPrismSurfaces.current
    val isDark = surfaces.isDark
    val chipBg = if (isDark) {
        Color.White.copy(alpha = 0.09f)
    } else {
        Color.White.copy(alpha = 0.68f)
    }
    val chipRim = remember(isDark) {
        Brush.verticalGradient(
            colors = if (isDark) {
                listOf(Color.White.copy(alpha = 0.16f), Color.Transparent)
            } else {
                listOf(Color.White.copy(alpha = 0.92f), Color.White.copy(alpha = 0.25f))
            },
        )
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(chipBg)
            .border(0.75.dp, chipRim, CircleShape)
            .padding(horizontal = 11.dp, vertical = 4.5.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CoreVersionMetricRow(
    label: String,
    value: String,
    highlighted: Boolean,
) {
    val primary = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = if (highlighted) primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun UpdateProgressCapsule(
    progress: Float,
    accentColor: Color,
) {
    val surfaces = LocalPrismSurfaces.current
    val animated = animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(180),
        label = "updateDownloadProgress",
    )
    val track = if (surfaces.isDark) Color.White.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.65f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(7.dp),
    ) {
        val r = size.height / 2f
        val corner = CornerRadius(r, r)
        drawRoundRect(color = track, topLeft = Offset.Zero, size = size, cornerRadius = corner)
        val frac = animated.value
        if (frac > 0.001f) {
            val w = (size.width * frac).coerceAtLeast(size.height).coerceAtMost(size.width)
            drawRoundRect(color = accentColor, topLeft = Offset.Zero, size = Size(w, size.height), cornerRadius = corner)
        }
    }
}

@Composable
private fun UpdateActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: HacGlyph? = null,
    filled: Boolean = true,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(14.dp),
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val bg = if (filled) {
        if (enabled) primary else primary.copy(alpha = 0.45f)
    } else if (surfaces.isDark) {
        Color.White.copy(alpha = 0.10f)
    } else {
        Color.White.copy(alpha = 0.72f)
    }
    val fg = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface

    Surface(
        shape = shape,
        color = bg,
        modifier = modifier
            .height(48.dp)
            .clip(shape)
            .prismPressable(enabled = enabled, scaleDown = 0.96f, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (glyph != null) {
                HacIcon(glyph = glyph, size = 16.dp, tint = fg)
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
