package com.hacrubin.hacbox.ui.screens

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismCheckbox
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
internal data class InstalledAppItem(
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
    val lastUpdateTime: Long = 0L,
)

internal object InstalledAppsPermission {
    const val PERMISSION_GET_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"

    enum class State { GRANTED, DENIED, UNKNOWN }

    private val RESTRICTIVE_OEM_BRANDS = setOf(
        "oppo", "oneplus", "realme", "xiaomi", "redmi", "poco",
        "vivo", "iqoo", "huawei", "honor", "meizu", "nubia",
    )

    fun isRomRuntimePermissionDeclared(context: Context): Boolean =
        runCatching {
            context.packageManager.getPermissionInfo(PERMISSION_GET_INSTALLED_APPS, 0) != null
        }.getOrDefault(false)

    private fun checkAppOpsState(context: Context): State {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return State.UNKNOWN
        val uid = Process.myUid()
        val pkg = context.packageName

        fun evalMode(mode: Int): State = when (mode) {
            AppOpsManager.MODE_ALLOWED -> State.GRANTED
            AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_DEFAULT -> State.DENIED
            else -> State.UNKNOWN
        }

        val candidateOps = buildList {
            runCatching { AppOpsManager.permissionToOp(PERMISSION_GET_INSTALLED_APPS) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { add(it) }
            add("android:get_installed_apps")
            add("GET_INSTALLED_APPS")
        }.distinct()

        for (opStr in candidateOps) {
            val mode = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(opStr, uid, pkg)
                } else {
                    @Suppress("DEPRECATION")
                    appOps.checkOpNoThrow(opStr, uid, pkg)
                }
            }.getOrNull() ?: continue
            val st = evalMode(mode)
            if (st != State.UNKNOWN) return st
        }

        // Reflection fallback for OEMs exposing OP_GET_INSTALLED_APPS integer code
        val reflectedMode = runCatching {
            val field = AppOpsManager::class.java.getDeclaredField("OP_GET_INSTALLED_APPS")
            field.isAccessible = true
            val opCode = field.getInt(null)
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            method.invoke(appOps, opCode, uid, pkg) as? Int
        }.getOrNull()
        if (reflectedMode != null) {
            val st = evalMode(reflectedMode)
            if (st != State.UNKNOWN) return st
        }
        return State.UNKNOWN
    }

    fun checkState(context: Context): State {
        val opState = checkAppOpsState(context)
        if (opState != State.UNKNOWN) return opState
        if (isRomRuntimePermissionDeclared(context)) {
            return if (ContextCompat.checkSelfPermission(context, PERMISSION_GET_INSTALLED_APPS) == PackageManager.PERMISSION_GRANTED) {
                State.GRANTED
            } else {
                State.DENIED
            }
        }
        return State.UNKNOWN
    }

    /**
     * Prevents cold-start Application.onCreate() prewarm from silently triggering
     * OEM GET_INSTALLED_APPS prompts before the user opens Per-App Proxy.
     */
    fun canPrewarmSilently(context: Context): Boolean {
        if (InstalledAppsCache.hasDiskCache(context)) return true
        return when (checkState(context)) {
            State.GRANTED -> true
            State.DENIED -> false
            State.UNKNOWN -> {
                val brand = (Build.BRAND ?: "").lowercase()
                val mfr = (Build.MANUFACTURER ?: "").lowercase()
                brand !in RESTRICTIVE_OEM_BRANDS && mfr !in RESTRICTIVE_OEM_BRANDS
            }
        }
    }

    fun openAppPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}

internal data class InstalledAppsRefreshResult(
    val apps: List<InstalledAppItem>,
    val likelyRestricted: Boolean,
)

/**
 * Multi-tier installed-app cache designed for instant (<10ms) cold-start opens matching system App Manager:
 *  1) RAM cache for 0ms re-opens.
 *  2) Persistent JSON disk cache in cacheDir keyed by (packageName, lastUpdateTime) so cold starts
 *     display the full list immediately without calling PackageManager.getApplicationLabel() on 400+ APKs.
 *  3) Incremental diff refresh: reuses cached labels whenever PackageInfo.lastUpdateTime is unchanged,
 *     and resolves only newly installed / updated packages in parallel (user apps prioritized first).
 *  4) Background prewarm triggered from HacBoxApp.onCreate() ONLY when permission is already granted.
 */
internal object InstalledAppsCache {
    private const val CACHE_FILE = "installed_apps_cache_v1.json"
    private const val ICON_SIZE_PX = 72
    private const val ICON_CACHE_MAX_KB = 1536
    private val json = Json { ignoreUnknownKeys = true }
    private val refreshMutex = Mutex()

    @Volatile
    var apps: List<InstalledAppItem>? = null

    val icons = object : LruCache<String, ImageBitmap>(ICON_CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            ((value.width.toLong() * value.height.toLong() * 4L) / 1024L).toInt().coerceAtLeast(1)
    }
    private val iconDecodeSemaphore = Semaphore(6)

    fun trimMemory(clearAppList: Boolean) {
        icons.evictAll()
        if (clearAppList) {
            apps = null
        }
    }

    private fun cacheFile(context: Context): File = File(context.cacheDir, CACHE_FILE)

    fun hasDiskCache(context: Context): Boolean = cacheFile(context).let { it.exists() && it.length() > 16L }

    fun readDiskCache(context: Context): List<InstalledAppItem>? {
        apps?.let { return it }
        val file = cacheFile(context)
        if (!file.exists()) return null
        val parsed = runCatching {
            json.decodeFromString<List<InstalledAppItem>>(file.readText())
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        if (apps == null) {
            apps = parsed
        }
        return apps
    }

    private fun writeDiskCache(context: Context, items: List<InstalledAppItem>) {
        runCatching {
            val file = cacheFile(context)
            val tmp = File(context.cacheDir, "$CACHE_FILE.tmp")
            tmp.writeText(json.encodeToString(items))
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    suspend fun prewarm(context: Context) {
        withContext(Dispatchers.IO) {
            readDiskCache(context)
            refreshIncremental(context, forceFullRelabel = false, onProgressiveUpdate = null)
        }
    }

    suspend fun refreshIncremental(
        context: Context,
        forceFullRelabel: Boolean = false,
        onProgressiveUpdate: ((List<InstalledAppItem>) -> Unit)? = null,
    ): InstalledAppsRefreshResult = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val existingByPkg = if (forceFullRelabel) {
                emptyMap()
            } else {
                (apps ?: readDiskCache(context)).orEmpty().associateBy { it.packageName }
            }

            val pm = context.packageManager
            val packages: List<PackageInfo> = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0)
                }
            }.getOrDefault(emptyList())
                .filter { it.packageName != context.packageName && it.applicationInfo != null }

            val (userPkgs, systemPkgs) = packages.partition { pkg ->
                val info = pkg.applicationInfo!!
                (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0
            }

            val permDenied = InstalledAppsPermission.checkState(context) == InstalledAppsPermission.State.DENIED
            val likelyRestricted = permDenied || userPkgs.isEmpty()

            suspend fun resolveBucket(bucket: List<PackageInfo>): List<InstalledAppItem> = coroutineScope {
                if (bucket.isEmpty()) return@coroutineScope emptyList()
                val workers = 6.coerceAtMost(bucket.size)
                val chunkSize = (bucket.size + workers - 1) / workers
                bucket.chunked(chunkSize).map { chunk ->
                    async(Dispatchers.IO) {
                        chunk.map { pkg ->
                            val info = pkg.applicationInfo!!
                            val cached = existingByPkg[pkg.packageName]
                            val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                            if (cached != null && cached.lastUpdateTime == pkg.lastUpdateTime && cached.isSystem == isSys) {
                                cached
                            } else {
                                val label = info.nonLocalizedLabel?.toString()?.takeIf { it.isNotBlank() }
                                    ?: runCatching { pm.getApplicationLabel(info).toString() }
                                        .getOrDefault(pkg.packageName)
                                InstalledAppItem(
                                    label = label,
                                    packageName = pkg.packageName,
                                    isSystem = isSys,
                                    lastUpdateTime = pkg.lastUpdateTime,
                                )
                            }
                        }
                    }
                }.awaitAll().flatten()
            }

            // Fast path: resolve user apps FIRST so even a first-ever cold start shows user apps in ~150ms!
            val userItems = resolveBucket(userPkgs).sortedBy { it.label.lowercase() }
            if (existingByPkg.isEmpty() && userItems.isNotEmpty()) {
                apps = userItems
                onProgressiveUpdate?.invoke(userItems)
            }

            // Resolve system apps (near-instant when cached via lastUpdateTime match)
            val systemItems = resolveBucket(systemPkgs)
            val merged = (userItems + systemItems).sortedBy { it.label.lowercase() }
            // Never overwrite cache with a permission-blocked / 0-user-apps snapshot
            if (!likelyRestricted && userItems.isNotEmpty()) {
                apps = merged
                writeDiskCache(context, merged)
            }
            InstalledAppsRefreshResult(
                apps = merged,
                likelyRestricted = likelyRestricted,
            )
        }
    }

    suspend fun loadIcon(context: Context, packageName: String): ImageBitmap? {
        icons.get(packageName)?.let { return it }
        return iconDecodeSemaphore.withPermit {
            icons.get(packageName)?.let { return@withPermit it }
            withContext(Dispatchers.IO) {
                runCatching {
                    context.packageManager
                        .getApplicationIcon(packageName)
                        .toBitmap(ICON_SIZE_PX, ICON_SIZE_PX)
                        .asImageBitmap()
                }.getOrNull()?.also { bmp ->
                    icons.put(packageName, bmp)
                }
            }
        }
    }
}

@Composable
fun AppProxyScreen(
    settings: AppSettings,
    onUpdateSettingsOnly: ((AppSettings) -> AppSettings) -> Unit,
    onReloadCoreIfRunning: () -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val initialCached = remember { InstalledAppsCache.apps }
    var apps by remember { mutableStateOf(initialCached ?: emptyList()) }
    var loading by remember { mutableStateOf(initialCached == null) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var showSystem by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var settingsDirty by remember { mutableStateOf(false) }

    // Per-visit permission state (deliberately NOT persisted once per app lifetime so re-opening
    // this screen without permission prompts again on ROMs enforcing GET_INSTALLED_APPS)
    var permissionDenied by remember { mutableStateOf(false) }
    var showPermissionDialog by remember { mutableStateOf(false) }
    var promptedThisEntry by remember { mutableStateOf(false) }
    var pendingSettingsReturn by remember { mutableStateOf(false) }
    var lastRuntimeRequestAtMs by remember { mutableLongStateOf(0L) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            permissionDenied = false
            showPermissionDialog = false
            refreshTrigger++
        } else {
            permissionDenied = true
            val elapsed = SystemClock.elapsedRealtime() - lastRuntimeRequestAtMs
            // If the system suppressed the runtime prompt (previously denied / "don't ask again" / AppOp-only),
            // immediately present our in-app guidance dialog with one-tap navigation to App Permission Settings.
            if (elapsed < 450L || apps.none { !it.isSystem }) {
                showPermissionDialog = true
            }
        }
    }

    fun requestAppListPermissionNow() {
        if (InstalledAppsPermission.isRomRuntimePermissionDeclared(context)) {
            lastRuntimeRequestAtMs = SystemClock.elapsedRealtime()
            runCatching {
                permissionLauncher.launch(InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS)
            }.onFailure {
                showPermissionDialog = true
            }
        } else {
            // Some OEM ROMs enforce GET_INSTALLED_APPS via AppOps without registering a standard
            // runtime permission; show the prompt dialog so the user can grant it in System Settings.
            showPermissionDialog = true
        }
    }

    // Freeze selection ordering per mode so checking an app doesn't jump under the finger,
    // while switching Bypass <-> Allowlist cleanly re-sorts the newly active mode's apps to top.
    val initialSelectedPackages = remember(settings.perAppBypassMode) { settings.perAppPackages }

    // Reload VPN tunnel both on screen exit (Back) AND when backgrounded (Home / Recents switch to WeChat/Douyin)
    // so per-app bypass/allowlist edits take effect immediately without requiring Back navigation.
    fun flushReloadIfDirty() {
        if (settingsDirty) {
            settingsDirty = false
            onReloadCoreIfRunning()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            flushReloadIfDirty()
        }
    }

    // Auto-recheck app list on return from System Settings + flush pending per-app VPN reload on ON_STOP
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (pendingSettingsReturn || permissionDenied) {
                        pendingSettingsReturn = false
                        refreshTrigger++
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    flushReloadIfDirty()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(refreshTrigger) {
        val force = refreshTrigger > 0
        if (!force && apps.isEmpty()) {
            // Instant (<5ms) disk cache read before touching PackageManager IPC
            val disk = withContext(Dispatchers.IO) { InstalledAppsCache.readDiskCache(context) }
            if (!disk.isNullOrEmpty()) {
                apps = disk
                loading = false
            }
        }

        if (force) {
            refreshing = true
            if (apps.isEmpty()) loading = true
        } else if (apps.isNotEmpty()) {
            // Let the page push transition finish cleanly at 120fps before background diffing
            delay(PrismMotion.PageSettleBufferMs)
        }

        val result = InstalledAppsCache.refreshIncremental(
            context = context,
            forceFullRelabel = force,
            onProgressiveUpdate = { partial ->
                apps = partial
                loading = false
            },
        )
        apps = result.apps
        loading = false
        refreshing = false

        if (result.likelyRestricted) {
            permissionDenied = true
            if (!promptedThisEntry) {
                promptedThisEntry = true
                requestAppListPermissionNow()
            }
        } else {
            permissionDenied = false
            showPermissionDialog = false
        }
    }

    if (showPermissionDialog) {
        PrismDialog(
            title = strings.appListPermTitle,
            onDismiss = { showPermissionDialog = false },
            confirmText = strings.appListPermSettingsBtn,
            cancelText = strings.appListPermLaterBtn,
            actionMode = com.hacrubin.hacbox.ui.components.PrismDialogActionMode.FOOTER_CONFIRM,
            onConfirm = {
                showPermissionDialog = false
                pendingSettingsReturn = true
                InstalledAppsPermission.openAppPermissionSettings(context)
            },
        ) {
            Text(
                text = strings.appListPermDesc,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val sortedApps = remember(apps, initialSelectedPackages) {
        apps.sortedWith(
            compareByDescending<InstalledAppItem> { initialSelectedPackages.contains(it.packageName) }
                .thenBy { it.label.lowercase() },
        )
    }

    val filtered = remember(sortedApps, showSystem, query) {
        val q = query.trim().lowercase()
        sortedApps.filter { app ->
            (showSystem || !app.isSystem) && (
                q.isEmpty() ||
                    app.label.lowercase().contains(q) ||
                    app.packageName.lowercase().contains(q)
                )
        }
    }

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val selectionEnabled = settings.perAppEnabled
    val selectionAlpha by animateFloatAsState(
        targetValue = if (selectionEnabled) 1f else 0.38f,
        animationSpec = tween(200),
        label = "perAppSelectionAlpha",
    )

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
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 6.dp,
                    bottom = navBarBottom + 32.dp,
                ),
            ) {
                item(key = "per_app_toggle") {
                    PrismGroupedCard(
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        PrismSwitchRow(
                            title = strings.enablePerAppRouting,
                            checked = settings.perAppEnabled,
                            onCheckedChange = { enabled ->
                                settingsDirty = true
                                onUpdateSettingsOnly { it.copy(perAppEnabled = enabled) }
                            },
                        )
                    }
                }

                item(key = "per_app_mode") {
                    PrismSegmentedControl(
                        options = listOf(true, false),
                        selected = settings.perAppBypassMode,
                        enabled = selectionEnabled,
                        labelOf = { if (it) strings.bypassSelected else strings.proxySelectedOnly },
                        onSelect = { bypass ->
                            if (selectionEnabled && bypass != settings.perAppBypassMode) {
                                settingsDirty = true
                                onUpdateSettingsOnly { cur ->
                                    cur.withPerAppBypassMode(bypass)
                                }
                            }
                        },
                        modifier = Modifier
                            .padding(bottom = 12.dp)
                            .graphicsLayer { alpha = selectionAlpha },
                    )
                }

                item(key = "app_search") {
                    val primary = MaterialTheme.colorScheme.primary
                    val sysBorder = when {
                        showSystem -> primary.copy(alpha = if (surfaces.isDark) 0.50f else 0.38f)
                        surfaces.isDark -> Color.White.copy(alpha = 0.14f)
                        else -> Color.Black.copy(alpha = 0.10f)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                            .graphicsLayer { alpha = selectionAlpha },
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PrismSearchBar(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = strings.searchAppsPlaceholder,
                            enabled = selectionEnabled,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = strings.appsSelectedCount(settings.perAppPackages.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                shape = CircleShape,
                                color = if (showSystem) {
                                    primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.11f)
                                } else {
                                    surfaces.card
                                },
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .border(0.9.dp, sysBorder, CircleShape)
                                    .prismPressable(enabled = selectionEnabled, scaleDown = 0.94f) {
                                        showSystem = !showSystem
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 8.dp, end = 11.dp, top = 5.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(14.dp)
                                            .clip(CircleShape)
                                            .background(if (showSystem) primary else Color.Transparent)
                                            .border(
                                                width = 1.3.dp,
                                                color = if (showSystem) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                                shape = CircleShape,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (showSystem) {
                                            HacIcon(
                                                glyph = HacGlyph.Check,
                                                size = 9.dp,
                                                tint = MaterialTheme.colorScheme.onPrimary,
                                            )
                                        }
                                    }
                                    Text(
                                        text = strings.showSystemApps,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (showSystem) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (showSystem) primary else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }

                if (permissionDenied && !loading) {
                    item(key = "permission_card") {
                        PrismGroupedCard(
                            modifier = Modifier.padding(bottom = 12.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                            ) {
                                Text(
                                    text = strings.appListPermTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = strings.appListPermDesc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = surfaces.block,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .prismPressable(onClick = { requestAppListPermissionNow() }),
                                    ) {
                                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                                            Text(
                                                text = strings.appListPermRequestBtn,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .prismPressable(onClick = {
                                                pendingSettingsReturn = true
                                                InstalledAppsPermission.openAppPermissionSettings(context)
                                            }),
                                    ) {
                                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                                            Text(
                                                text = strings.appListPermSettingsBtn,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (loading) {
                    item(key = "loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.4.dp)
                        }
                    }
                } else {
                    itemsIndexed(
                        items = filtered,
                        key = { _, app -> app.packageName },
                        contentType = { _, _ -> "app_row" },
                    ) { idx, app ->
                        val checked = settings.perAppPackages.contains(app.packageName)
                        val isFirst = idx == 0
                        val isLast = idx == filtered.lastIndex
                        val itemShape = RoundedCornerShape(
                            topStart = if (isFirst) 22.dp else 0.dp,
                            topEnd = if (isFirst) 22.dp else 0.dp,
                            bottomStart = if (isLast) 22.dp else 0.dp,
                            bottomEnd = if (isLast) 22.dp else 0.dp,
                        )

                        val appIcon by produceState<ImageBitmap?>(
                            initialValue = InstalledAppsCache.icons.get(app.packageName),
                            key1 = app.packageName,
                        ) {
                            if (value == null) {
                                value = InstalledAppsCache.loadIcon(context, app.packageName)
                            }
                        }

                        Surface(
                            shape = itemShape,
                            color = surfaces.card,
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer { alpha = selectionAlpha },
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .prismRowClickable(enabled = selectionEnabled) {
                                            settingsDirty = true
                                            val willCheck = !checked
                                            onUpdateSettingsOnly { cur ->
                                                val next = if (willCheck) cur.perAppPackages + app.packageName else cur.perAppPackages - app.packageName
                                                cur.withPerAppPackages(cur.perAppBypassMode, next)
                                            }
                                        }
                                        .padding(horizontal = 16.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        if (appIcon != null) {
                                            Image(
                                                bitmap = appIcon!!,
                                                contentDescription = app.label,
                                                modifier = Modifier
                                                    .size(40.dp)
                                                    .clip(RoundedCornerShape(11.dp)),
                                            )
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .size(40.dp)
                                                    .clip(RoundedCornerShape(11.dp))
                                                    .background(surfaces.block),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                HacIcon(
                                                    glyph = HacGlyph.Apps,
                                                    size = 18.dp,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(13.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                text = app.packageName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    PrismCheckbox(
                                        checked = checked,
                                        enabled = selectionEnabled,
                                        onCheckedChange = { isChecked ->
                                            settingsDirty = true
                                            onUpdateSettingsOnly { cur ->
                                                val next = if (isChecked) cur.perAppPackages + app.packageName else cur.perAppPackages - app.packageName
                                                cur.withPerAppPackages(cur.perAppBypassMode, next)
                                            }
                                        },
                                    )
                                }
                                if (!isLast) {
                                    PrismHairlineDivider(startIndent = 69.dp)
                                }
                            }
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.perAppPageTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Sync,
                    contentDescription = null,
                    enabled = !loading && !refreshing,
                    loading = refreshing,
                    onClick = { refreshTrigger++ },
                )
            },
        )
    }
}
