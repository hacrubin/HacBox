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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CloudSyncProvider
import com.hacrubin.hacbox.data.sync.CloudRemoteMeta
import com.hacrubin.hacbox.data.sync.RemoteModuleInfo
import com.hacrubin.hacbox.data.sync.SyncModuleIds
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitch
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.HacBoxStrings
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val WebDavPresets = listOf(
    "坚果云" to "https://dav.jianguoyun.com/dav/HacBox/",
    "Nextcloud" to "https://your-host/remote.php/dav/files/user/HacBox/",
    "Alist" to "https://your-host/dav/HacBox/",
)

private fun moduleMetaUi(id: String, strings: HacBoxStrings): Pair<HacGlyph, String> = when (id) {
    SyncModuleIds.SUBSCRIPTIONS -> HacGlyph.Proxies to strings.syncModSubscriptions
    SyncModuleIds.POLICY_GROUPS -> HacGlyph.Grid to strings.syncModPolicyGroups
    SyncModuleIds.ROUTING -> HacGlyph.Route to strings.syncModRouting
    SyncModuleIds.CUSTOM_RULESETS -> HacGlyph.RuleSets to strings.syncModCustomRuleSets
    SyncModuleIds.PROXY_NETWORK -> HacGlyph.Tune to strings.syncModProxyNetwork
    SyncModuleIds.PER_APP -> HacGlyph.Apps to strings.syncModPerApp
    SyncModuleIds.APPEARANCE -> HacGlyph.Layout to strings.syncModAppearance
    else -> HacGlyph.Cloud to strings.cloudSyncTitle
}

@Composable
fun CloudSyncScreen(
    settings: AppSettings,
    onUpdateUiSettings: ((AppSettings) -> AppSettings) -> Unit,
    onReloadCoreIfRunning: () -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val context = LocalContext.current
    val app = context.applicationContext as HacBoxApp
    val scope = rememberCoroutineScope()

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val isEn = settings.language == AppLanguage.EN ||
        (settings.language == AppLanguage.SYSTEM && Locale.getDefault().language.startsWith("en"))
    val isTw = settings.language == AppLanguage.ZH_TW ||
        (settings.language == AppLanguage.SYSTEM && Locale.getDefault().let {
            it.language.equals("zh", ignoreCase = true) && (it.country.equals("TW", ignoreCase = true) || it.country.equals("HK", ignoreCase = true) || it.script.equals("Hant", ignoreCase = true))
        })
    fun tr(en: String, zhCn: String, zhTw: String): String = when {
        isEn -> en
        isTw -> zhTw
        else -> zhCn
    }

    var busyAction by remember { mutableStateOf<String?>(null) }
    var remoteMeta by remember { mutableStateOf<CloudRemoteMeta?>(null) }
    var autoInspectedUrl by remember { mutableStateOf("") }

    var showPullConfirm by remember { mutableStateOf(false) }
    var showPassDialog by remember { mutableStateOf(false) }
    var passDraft by remember { mutableStateOf("") }
    var showSyncPass by remember { mutableStateOf(false) }
    var showFileDialog by remember { mutableStateOf(false) }
    var fileDraft by remember { mutableStateOf("") }
    var showWebDavDialog by remember { mutableStateOf(false) }
    var davUrlDraft by remember { mutableStateOf("") }
    var davUserDraft by remember { mutableStateOf("") }
    var davPassDraft by remember { mutableStateOf("") }
    var showDavPass by remember { mutableStateOf(false) }
    var testingWebDav by remember { mutableStateOf(false) }

    val webdavReady = settings.webdavUrl.isNotBlank()
    val canSync = webdavReady
    val selectedModules = remember(settings.syncModules) {
        SyncModuleIds.normalize(settings.syncModules)
    }
    val selectedSet = remember(selectedModules) { selectedModules.toSet() }
    val isPartial = selectedModules.size < SyncModuleIds.ALL.size

    // Silently inspect when WebDAV endpoint, credentials, or encryption passphrase change.
    LaunchedEffect(
        settings.webdavUrl,
        settings.webdavUsername,
        settings.webdavPassword,
        settings.syncFileName,
        settings.syncEncryptionPassword,
    ) {
        val key = "${settings.webdavUrl}|${settings.webdavUsername}|${settings.webdavPassword.hashCode()}|${settings.syncFileName}|${settings.syncEncryptionPassword.hashCode()}"
        if (webdavReady && autoInspectedUrl != key && busyAction == null) {
            autoInspectedUrl = key
            runCatching { app.cloudSync.inspectRemote() }.onSuccess { meta ->
                remoteMeta = meta
            }
        }
    }

    suspend fun ensureWebDavSaved() {
        if (settings.syncProvider != CloudSyncProvider.WEBDAV) {
            app.settingsRepository.update { it.copy(syncProvider = CloudSyncProvider.WEBDAV) }
        }
    }

    fun formatSyncTime(ms: Long): String {
        if (ms <= 0L) return tr("Never", "尚未同步", "尚未同步")
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    val remoteSummary = remoteMeta?.let { meta ->
        if (!meta.exists) {
            tr("Empty", "暂无备份", "暫無備份")
        } else {
            val base = tr(
                "${meta.groupCount} groups, ${meta.profileCount} nodes",
                "${meta.groupCount} 分组，${meta.profileCount} 节点",
                "${meta.groupCount} 分組，${meta.profileCount} 節點",
            )
            val tags = buildList {
                if (meta.engineVersion >= 2) add("v2")
                if (meta.encrypted) add("AES-256")
            }
            if (tags.isNotEmpty()) "$base (${tags.joinToString(", ")})" else base
        }
    }

    val moduleInfoById = remember(remoteMeta) {
        remoteMeta?.modules?.associateBy { it.id.lowercase() }.orEmpty()
    }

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
                    bottom = navBarBottom + 36.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Card 1: WebDAV Server Row + 2-Button Primary Sync Bar
                item(key = "provider_and_actions") {
                    PrismGroupedCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(13.dp))
                                            .background(primary.copy(alpha = 0.11f)),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.Cloud,
                                            size = 20.dp,
                                            tint = primary,
                                        )
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (webdavReady && settings.webdavUsername.isNotBlank()) {
                                                settings.webdavUsername
                                            } else {
                                                "WebDAV"
                                            },
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = if (webdavReady) {
                                                settings.webdavUrl
                                            } else {
                                                tr("Not configured", "未配置服务器", "未設定伺服器")
                                            },
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontSize = 12.sp,
                                                fontFamily = if (webdavReady) FontFamily.Monospace else FontFamily.Default,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                Spacer(Modifier.width(10.dp))

                                CompactPillAction(
                                    label = if (webdavReady) {
                                        tr("Edit", "配置", "設定")
                                    } else {
                                        tr("Set Up", "配置", "設定")
                                    },
                                    bg = if (webdavReady) surfaces.block else primary,
                                    fg = if (webdavReady) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onPrimary,
                                    enabled = busyAction == null,
                                    onClick = {
                                        davUrlDraft = settings.webdavUrl
                                        davUserDraft = settings.webdavUsername
                                        davPassDraft = settings.webdavPassword
                                        showDavPass = false
                                        showWebDavDialog = true
                                    },
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val pushLabel = when {
                                    busyAction == "push" -> tr("Uploading…", "上传中…", "上傳中…")
                                    isPartial -> tr("Push (${selectedModules.size})", "上传所选 (${selectedModules.size})", "上傳所選 (${selectedModules.size})")
                                    else -> tr("Push", "上传到云端", "上傳到雲端")
                                }
                                val pullLabel = when {
                                    busyAction == "pull" -> tr("Restoring…", "恢复中…", "恢復中…")
                                    isPartial -> tr("Restore (${selectedModules.size})", "恢复所选 (${selectedModules.size})", "恢復所選 (${selectedModules.size})")
                                    else -> tr("Restore", "从云端恢复", "從雲端恢復")
                                }
                                SyncActionPill(
                                    label = pushLabel,
                                    glyph = HacGlyph.Update,
                                    loading = busyAction == "push",
                                    enabled = canSync && busyAction == null,
                                    primary = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busyAction = "push"
                                            try {
                                                ensureWebDavSaved()
                                                val res = app.cloudSync.push(selectedModules)
                                                remoteMeta = res.meta
                                                onShowMessage(
                                                    tr(
                                                        "Synced ${res.modules.size} module(s) to cloud",
                                                        "已上传 ${res.modules.size} 个模块到云端",
                                                        "已上傳 ${res.modules.size} 個模組至雲端",
                                                    ),
                                                )
                                            } catch (e: Exception) {
                                                onShowMessage(e.message ?: "Push failed")
                                            } finally {
                                                busyAction = null
                                            }
                                        }
                                    },
                                )
                                SyncActionPill(
                                    label = pullLabel,
                                    glyph = HacGlyph.Download,
                                    loading = busyAction == "pull" || busyAction == "inspect_pull",
                                    enabled = canSync && busyAction == null,
                                    primary = false,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busyAction = "inspect_pull"
                                            try {
                                                ensureWebDavSaved()
                                                val meta = app.cloudSync.inspectRemote()
                                                remoteMeta = meta
                                                if (!meta.exists) {
                                                    onShowMessage(tr("No cloud backup found", "云端暂无备份", "雲端暫無備份"))
                                                } else {
                                                    showPullConfirm = true
                                                }
                                            } catch (e: Exception) {
                                                onShowMessage(e.message ?: "Inspect failed")
                                            } finally {
                                                busyAction = null
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                // Card 2: Decoupled v2 Sync Modules (aligned with Desktop)
                item(key = "sync_modules") {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 14.dp, bottom = 6.dp, top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = strings.syncModulesSection,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (isPartial) {
                                Text(
                                    text = strings.syncSelectAll,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = primary,
                                    modifier = Modifier.prismPressable {
                                        onUpdateUiSettings { it.copy(syncModules = AppSettings.DEFAULT_SYNC_MODULES) }
                                    },
                                )
                            }
                        }
                        PrismGroupedCard {
                            SyncModuleIds.ALL.forEachIndexed { idx, modId ->
                                if (idx > 0) PrismHairlineDivider(startIndent = 52.dp)
                                val (glyph, title) = moduleMetaUi(modId, strings)
                                val checked = modId in selectedSet
                                val disableUncheck = checked && selectedModules.size <= 1
                                val info = moduleInfoById[modId]
                                val statusLabel = formatModuleStatus(info, modId, strings)
                                val statusHighlighted = info != null && info.present && info.compatible && info.changed

                                val toggle = {
                                    onUpdateUiSettings { cur ->
                                        val curSelected = SyncModuleIds.normalize(cur.syncModules).toMutableSet()
                                        if (modId in curSelected) {
                                            if (curSelected.size <= 1) return@onUpdateUiSettings cur
                                            curSelected.remove(modId)
                                        } else {
                                            curSelected.add(modId)
                                        }
                                        cur.copy(syncModules = curSelected)
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .prismRowClickable(enabled = !disableUncheck, onClick = toggle)
                                        .padding(horizontal = 18.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        HacIcon(
                                            glyph = glyph,
                                            size = 20.dp,
                                            tint = if (checked) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.width(14.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = title,
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (statusLabel.isNotEmpty()) {
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    text = statusLabel,
                                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                                    color = if (statusHighlighted) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    PrismSwitch(
                                        checked = checked,
                                        enabled = !disableUncheck,
                                        onCheckedChange = { toggle() },
                                    )
                                }
                            }
                        }
                    }
                }

                // Card 3: Sync Details & Encryption
                item(key = "sync_details") {
                    Column {
                        PrismGroupLabel(strings.syncDetailsSection)
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = tr("Last Sync", "上次同步", "上次同步"),
                                glyph = HacGlyph.Sync,
                                valueText = if (settings.syncLastAtMs > 0L) {
                                    val dev = settings.syncLastDevice.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                                    "${formatSyncTime(settings.syncLastAtMs)}$dev"
                                } else {
                                    tr("Never", "尚未同步", "尚未同步")
                                },
                                showChevron = false,
                            )
                            if (remoteSummary != null) {
                                PrismHairlineDivider(startIndent = 52.dp)
                                PrismSettingRow(
                                    title = tr("Cloud Snapshot", "云端快照", "雲端快照"),
                                    glyph = HacGlyph.Cloud,
                                    valueText = remoteSummary,
                                    showChevron = false,
                                )
                            }
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = tr("Sync Encryption", "同步加密", "同步加密"),
                                glyph = HacGlyph.Key,
                                valueText = if (settings.syncEncryptionPassword.isNotBlank()) {
                                    "AES-256"
                                } else {
                                    tr("Off", "未开启", "未開啟")
                                },
                                onClick = {
                                    passDraft = settings.syncEncryptionPassword
                                    showSyncPass = false
                                    showPassDialog = true
                                },
                            )
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = tr("Backup File", "云端文件名", "雲端檔案名稱"),
                                glyph = HacGlyph.Folder,
                                valueText = settings.syncFileName.ifBlank { AppSettings.DEFAULT_SYNC_FILE_NAME },
                                onClick = {
                                    fileDraft = settings.syncFileName.ifBlank { AppSettings.DEFAULT_SYNC_FILE_NAME }
                                    showFileDialog = true
                                },
                            )
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.cloudSyncTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Sync,
                    contentDescription = tr("Check Cloud Snapshot", "刷新云端快照", "重新整理雲端快照"),
                    tint = if (canSync) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    enabled = canSync && busyAction == null,
                    loading = busyAction == "inspect",
                    onClick = {
                        scope.launch {
                            busyAction = "inspect"
                            try {
                                ensureWebDavSaved()
                                val meta = app.cloudSync.inspectRemote()
                                remoteMeta = meta
                                val msg = if (meta.exists) {
                                    tr(
                                        "Snapshot ready (${meta.profileCount} nodes)",
                                        "已读取云端快照（${meta.profileCount} 个节点）",
                                        "已讀取雲端快照（${meta.profileCount} 個節點）",
                                    )
                                } else {
                                    tr("No cloud backup yet", "云端暂无备份", "雲端暫無備份")
                                }
                                onShowMessage(msg)
                            } catch (e: Exception) {
                                onShowMessage(e.message ?: "Inspect failed")
                            } finally {
                                busyAction = null
                            }
                        }
                    },
                )
            },
        )
    }

    // Confirm Restore Dialog (lists exact selected modules to restore)
    if (showPullConfirm) {
        val selectedNames = selectedModules.map { moduleMetaUi(it, strings).second }
        PrismDialog(
            title = tr("Restore from Cloud?", "从云端恢复配置？", "從雲端恢復設定？"),
            onDismiss = { showPullConfirm = false },
            confirmText = tr("Restore", "确认恢复", "確認恢復"),
            cancelText = strings.cancel,
            actionMode = PrismDialogActionMode.FOOTER_CONFIRM,
            onConfirm = {
                showPullConfirm = false
                scope.launch {
                    busyAction = "pull"
                    try {
                        ensureWebDavSaved()
                        val res = app.cloudSync.pull(selectedModules)
                        onReloadCoreIfRunning()
                        val refreshed = runCatching { app.cloudSync.inspectRemote() }.getOrNull()
                        if (refreshed != null) remoteMeta = refreshed
                        val warnings = buildList {
                            if (res.conflictWarning != null) {
                                add(
                                    tr(
                                        "skipped conflicting settings (${res.conflictWarning})",
                                        "部分设置因本地端口冲突已保留原配置",
                                        "部分設定因本機連接埠衝突已保留原設定",
                                    ),
                                )
                            }
                            if (res.failedRuleSets.isNotEmpty()) {
                                add(
                                    tr(
                                        "${res.failedRuleSets.size} rule-set download(s) failed",
                                        "${res.failedRuleSets.size} 个规则集下载失败",
                                        "${res.failedRuleSets.size} 個規則集下載失敗",
                                    ),
                                )
                            }
                        }
                        val msg = when {
                            res.appliedModules.isEmpty() && warnings.isEmpty() ->
                                tr(
                                    "No compatible modules found in cloud backup",
                                    "云端备份中没有可应用到本平台的模块",
                                    "雲端備份中沒有可套用到本平台的模組",
                                )
                            warnings.isNotEmpty() -> {
                                val sep = tr("; ", "；", "；")
                                tr(
                                    "Restored ${res.appliedModules.size} module(s); ${warnings.joinToString(sep)}",
                                    "已恢复 ${res.appliedModules.size} 个模块；${warnings.joinToString(sep)}",
                                    "已恢復 ${res.appliedModules.size} 個模組；${warnings.joinToString(sep)}",
                                )
                            }
                            else ->
                                tr(
                                    "Restored ${res.appliedModules.size} module(s) from cloud",
                                    "已从云端恢复 ${res.appliedModules.size} 个模块",
                                    "已從雲端恢復 ${res.appliedModules.size} 個模組",
                                )
                        }
                        onShowMessage(msg)
                    } catch (e: Exception) {
                        onShowMessage(e.message ?: "Pull failed")
                    } finally {
                        busyAction = null
                    }
                }
            },
        ) {
            Text(
                text = tr(
                    "Only the selected modules will be replaced on this device: ${selectedNames.joinToString(", ")}.",
                    "仅会使用云端数据替换以下已选模块：${selectedNames.joinToString("、")}。",
                    "僅會使用雲端資料取代以下已選模組：${selectedNames.joinToString("、")}。",
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            remoteMeta?.takeIf { it.exists }?.let { meta ->
                Spacer(Modifier.height(10.dp))
                val dev = meta.deviceName.ifBlank { meta.platform }
                Text(
                    text = tr(
                        "$dev (${meta.groupCount} groups, ${meta.profileCount} nodes)",
                        "$dev（${meta.groupCount} 分组，${meta.profileCount} 节点）",
                        "$dev（${meta.groupCount} 分組，${meta.profileCount} 節點）",
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // Sync Encryption Passphrase Dialog
    if (showPassDialog) {
        PrismDialog(
            title = tr("Sync Encryption", "同步加密口令", "同步加密口令"),
            onDismiss = { showPassDialog = false },
            confirmText = strings.save,
            cancelText = strings.cancel,
            onConfirm = {
                onUpdateUiSettings { it.copy(syncEncryptionPassword = passDraft) }
                showPassDialog = false
            },
        ) {
            PrismTextField(
                value = passDraft,
                onValueChange = { passDraft = it },
                placeholder = tr("Leave empty to disable encryption", "留空关闭加密", "留空關閉加密"),
                visualTransformation = if (showSyncPass) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .prismRowClickable { showSyncPass = !showSyncPass }
                            .padding(6.dp),
                    ) {
                        HacIcon(
                            glyph = if (showSyncPass) HacGlyph.EyeOff else HacGlyph.Eye,
                            size = 18.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        }
    }

    // Cloud Backup Filename Dialog
    if (showFileDialog) {
        PrismDialog(
            title = tr("Backup File", "云端文件名", "雲端檔案名稱"),
            onDismiss = { showFileDialog = false },
            confirmText = strings.save,
            cancelText = strings.cancel,
            onConfirm = {
                val cleaned = fileDraft.trim().ifEmpty { AppSettings.DEFAULT_SYNC_FILE_NAME }
                onUpdateUiSettings { it.copy(syncFileName = cleaned) }
                remoteMeta = null
                showFileDialog = false
            },
        ) {
            PrismTextField(
                value = fileDraft,
                onValueChange = { fileDraft = it },
                placeholder = AppSettings.DEFAULT_SYNC_FILE_NAME,
            )
        }
    }

    // Unified WebDAV Config Dialog (with Quick Presets & Connection Test)
    if (showWebDavDialog) {
        PrismDialog(
            title = "WebDAV",
            onDismiss = { if (!testingWebDav) showWebDavDialog = false },
            confirmText = strings.save,
            cancelText = strings.cancel,
            confirmEnabled = !testingWebDav,
            onConfirm = {
                val cleanUrl = davUrlDraft.trim()
                onUpdateUiSettings {
                    it.copy(
                        syncProvider = if (cleanUrl.isNotEmpty()) CloudSyncProvider.WEBDAV else CloudSyncProvider.NONE,
                        webdavUrl = cleanUrl,
                        webdavUsername = davUserDraft.trim(),
                        webdavPassword = davPassDraft,
                    )
                }
                remoteMeta = null
                autoInspectedUrl = ""
                showWebDavDialog = false
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                WebDavPresets.forEach { (label, presetUrl) ->
                    Surface(
                        shape = RoundedCornerShape(100.dp),
                        color = surfaces.block,
                        modifier = Modifier
                            .clip(RoundedCornerShape(100.dp))
                            .prismPressable { davUrlDraft = presetUrl },
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            PrismTextField(
                label = tr("Server URL", "目录地址", "目錄位址"),
                value = davUrlDraft,
                onValueChange = { davUrlDraft = it },
                placeholder = "https://dav.jianguoyun.com/dav/HacBox/",
            )
            Spacer(Modifier.height(10.dp))
            PrismTextField(
                label = tr("Username", "账号", "帳號"),
                value = davUserDraft,
                onValueChange = { davUserDraft = it },
                placeholder = "user@example.com",
            )
            Spacer(Modifier.height(10.dp))
            PrismTextField(
                label = tr("Password", "应用密码", "應用程式密碼"),
                value = davPassDraft,
                onValueChange = { davPassDraft = it },
                placeholder = "••••••••••••",
                visualTransformation = if (showDavPass) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .prismRowClickable { showDavPass = !showDavPass }
                            .padding(6.dp),
                    ) {
                        HacIcon(
                            glyph = if (showDavPass) HacGlyph.EyeOff else HacGlyph.Eye,
                            size = 18.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
            Spacer(Modifier.height(10.dp))
            CompactPillAction(
                label = if (testingWebDav) {
                    tr("Testing…", "测试中…", "測試中…")
                } else {
                    strings.syncTestConnection
                },
                bg = surfaces.block,
                fg = MaterialTheme.colorScheme.onSurface,
                enabled = davUrlDraft.isNotBlank() && !testingWebDav,
                onClick = {
                    scope.launch {
                        testingWebDav = true
                        try {
                            val cleanUrl = davUrlDraft.trim()
                            app.settingsRepository.update {
                                it.copy(
                                    syncProvider = if (cleanUrl.isNotEmpty()) CloudSyncProvider.WEBDAV else CloudSyncProvider.NONE,
                                    webdavUrl = cleanUrl,
                                    webdavUsername = davUserDraft.trim(),
                                    webdavPassword = davPassDraft,
                                )
                            }
                            app.cloudSync.testConnection()
                            onShowMessage(strings.syncConnectionOk)
                        } catch (e: Exception) {
                            onShowMessage(e.message ?: "Connection failed")
                        } finally {
                            testingWebDav = false
                        }
                    }
                },
            )
        }
    }
}

private fun formatModuleStatus(
    info: RemoteModuleInfo?,
    modId: String,
    strings: HacBoxStrings,
): String {
    val platPrefix = if (modId == SyncModuleIds.PER_APP) "Android  " else ""
    if (info == null) return platPrefix.trim()
    val countable = modId in setOf(
        SyncModuleIds.SUBSCRIPTIONS,
        SyncModuleIds.POLICY_GROUPS,
        SyncModuleIds.ROUTING,
        SyncModuleIds.CUSTOM_RULESETS,
        SyncModuleIds.PER_APP,
    )
    if (!info.present) {
        return if (countable && info.localCount > 0) {
            "${platPrefix}${strings.syncBadgeAbsent}  ${info.localCount}"
        } else {
            "${platPrefix}${strings.syncBadgeAbsent}"
        }
    }
    if (!info.compatible) {
        return "${platPrefix}${strings.syncBadgeIncompatible}"
    }
    if (info.changed) {
        return if (countable) {
            "${platPrefix}${strings.syncBadgeChanged}  ${info.localCount}/${info.itemCount}"
        } else {
            "${platPrefix}${strings.syncBadgeChanged}"
        }
    }
    return if (countable) {
        "${platPrefix}${strings.syncBadgeSynced}  ${info.itemCount}"
    } else {
        "${platPrefix}${strings.syncBadgeSynced}"
    }
}

@Composable
private fun CompactPillAction(
    label: String,
    bg: Color,
    fg: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(100.dp),
        color = if (enabled) bg else bg.copy(alpha = 0.45f),
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(100.dp))
            .prismPressable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 14.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (enabled) fg else fg.copy(alpha = 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SyncActionPill(
    label: String,
    glyph: HacGlyph,
    loading: Boolean,
    enabled: Boolean,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val bg = when {
        primary && enabled -> MaterialTheme.colorScheme.primary
        primary && !enabled -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        else -> surfaces.block
    }
    val fg = when {
        primary -> MaterialTheme.colorScheme.onPrimary
        enabled -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    Surface(
        shape = RoundedCornerShape(100.dp),
        color = bg,
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(100.dp))
            .prismPressable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 12.dp),
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 2.dp,
                    color = fg,
                )
            } else {
                HacIcon(
                    glyph = glyph,
                    size = 15.dp,
                    tint = fg,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 13.5.sp,
                    fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
