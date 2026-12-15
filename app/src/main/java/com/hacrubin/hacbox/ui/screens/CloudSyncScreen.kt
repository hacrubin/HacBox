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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CloudSyncProvider
import com.hacrubin.hacbox.data.sync.CloudRemoteMeta
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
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
    val context = LocalContext.current
    val app = context.applicationContext as HacBoxApp
    val scope = rememberCoroutineScope()

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val isEn = settings.language == AppLanguage.EN ||
        (settings.language == AppLanguage.SYSTEM && Locale.getDefault().language.startsWith("en"))

    var busyAction by remember { mutableStateOf<String?>(null) }
    var remoteMeta by remember { mutableStateOf<CloudRemoteMeta?>(null) }

    var showPullConfirm by remember { mutableStateOf(false) }
    var showPassDialog by remember { mutableStateOf(false) }
    var passDraft by remember { mutableStateOf("") }
    var showFileDialog by remember { mutableStateOf(false) }
    var fileDraft by remember { mutableStateOf("") }
    var showWebDavDialog by remember { mutableStateOf(false) }
    var davUrlDraft by remember { mutableStateOf("") }
    var davUserDraft by remember { mutableStateOf("") }
    var davPassDraft by remember { mutableStateOf("") }

    val webdavReady = settings.webdavUrl.isNotBlank()
    val canSync = webdavReady

    suspend fun ensureWebDavSaved() {
        if (settings.syncProvider != CloudSyncProvider.WEBDAV) {
            app.settingsRepository.update { it.copy(syncProvider = CloudSyncProvider.WEBDAV) }
        }
    }

    fun formatSyncTime(ms: Long): String {
        if (ms <= 0L) return if (isEn) "Never" else "尚未同步"
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    val remoteSummary = remoteMeta?.let { meta ->
        if (!meta.exists) {
            if (isEn) "Empty" else "暂无备份"
        } else {
            val base = if (isEn) {
                "${meta.groupCount} groups, ${meta.profileCount} nodes"
            } else {
                "${meta.groupCount} 分组，${meta.profileCount} 节点"
            }
            if (meta.encrypted) "$base (AES-256)" else base
        }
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
                    bottom = navBarBottom + 32.dp,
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
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.11f)),
                                    ) {
                                        HacIcon(
                                            glyph = HacGlyph.Cloud,
                                            size = 20.dp,
                                            tint = MaterialTheme.colorScheme.primary,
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
                                                if (isEn) "Not configured" else "未配置服务器"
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
                                    label = if (isEn) {
                                        if (webdavReady) "Edit" else "Set Up"
                                    } else {
                                        "配置"
                                    },
                                    bg = if (webdavReady) surfaces.block else MaterialTheme.colorScheme.primary,
                                    fg = if (webdavReady) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onPrimary,
                                    enabled = busyAction == null,
                                    onClick = {
                                        davUrlDraft = settings.webdavUrl
                                        davUserDraft = settings.webdavUsername
                                        davPassDraft = settings.webdavPassword
                                        showWebDavDialog = true
                                    },
                                )
                            }

                            // Clean 2-Button Primary Sync Bar
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                SyncActionPill(
                                    label = if (busyAction == "push") {
                                        if (isEn) "Uploading…" else "上传中…"
                                    } else {
                                        if (isEn) "Push" else "上传到云端"
                                    },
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
                                                val res = app.cloudSync.push()
                                                remoteMeta = res.meta
                                                onShowMessage(if (isEn) "Synced to cloud" else "已上传到云端")
                                            } catch (e: Exception) {
                                                onShowMessage(e.message ?: "Push failed")
                                            } finally {
                                                busyAction = null
                                            }
                                        }
                                    },
                                )
                                SyncActionPill(
                                    label = if (busyAction == "pull") {
                                        if (isEn) "Restoring…" else "恢复中…"
                                    } else {
                                        if (isEn) "Restore" else "从云端恢复"
                                    },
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
                                                    onShowMessage(if (isEn) "No cloud backup found" else "云端暂无备份")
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

                // Card 2: Sync Details & Encryption
                item(key = "sync_details") {
                    PrismGroupedCard {
                        PrismSettingRow(
                            title = if (isEn) "Last Sync" else "上次同步",
                            glyph = HacGlyph.Sync,
                            valueText = if (settings.syncLastAtMs > 0L) {
                                val dev = settings.syncLastDevice.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                                "${formatSyncTime(settings.syncLastAtMs)}$dev"
                            } else {
                                if (isEn) "Never" else "尚未同步"
                            },
                            showChevron = false,
                        )
                        if (remoteSummary != null) {
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(
                                title = if (isEn) "Cloud Snapshot" else "云端快照",
                                glyph = HacGlyph.Cloud,
                                valueText = remoteSummary,
                                showChevron = false,
                            )
                        }
                        PrismHairlineDivider(startIndent = 52.dp)
                        PrismSettingRow(
                            title = if (isEn) "Sync Encryption" else "同步加密",
                            glyph = HacGlyph.Key,
                            valueText = if (settings.syncEncryptionPassword.isNotBlank()) {
                                "AES-256"
                            } else {
                                if (isEn) "Off" else "未开启"
                            },
                            onClick = {
                                passDraft = settings.syncEncryptionPassword
                                showPassDialog = true
                            },
                        )
                        PrismHairlineDivider(startIndent = 52.dp)
                        PrismSettingRow(
                            title = if (isEn) "Backup File" else "云端文件名",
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

        PrismSecondaryHeader(
            title = strings.cloudSyncTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Sync,
                    contentDescription = if (isEn) "Check Cloud Snapshot" else "刷新云端快照",
                    tint = if (canSync) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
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
                                    if (isEn) "Snapshot ready (${meta.profileCount} nodes)" else "已读取云端快照（${meta.profileCount} 个节点）"
                                } else {
                                    if (isEn) "No cloud backup yet" else "云端暂无备份"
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

    // Confirm Restore Dialog
    if (showPullConfirm) {
        PrismDialog(
            title = if (isEn) "Restore from Cloud?" else "从云端恢复配置？",
            onDismiss = { showPullConfirm = false },
            confirmText = if (isEn) "Restore" else "确认恢复",
            cancelText = strings.cancel,
            actionMode = com.hacrubin.hacbox.ui.components.PrismDialogActionMode.FOOTER_CONFIRM,
            onConfirm = {
                showPullConfirm = false
                scope.launch {
                    busyAction = "pull"
                    try {
                        ensureWebDavSaved()
                        app.cloudSync.pull()
                        onReloadCoreIfRunning()
                        onShowMessage(if (isEn) "Restored from cloud" else "已从云端恢复")
                    } catch (e: Exception) {
                        onShowMessage(e.message ?: "Pull failed")
                    } finally {
                        busyAction = null
                    }
                }
            },
        ) {
            Text(
                text = if (isEn) {
                    "Local groups, nodes, and routing rules will be replaced by the cloud snapshot."
                } else {
                    "将使用云端快照替换本机订阅分组、节点与分流规则。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            remoteMeta?.takeIf { it.exists }?.let { meta ->
                Spacer(Modifier.height(10.dp))
                val dev = meta.deviceName.ifBlank { meta.platform }
                Text(
                    text = if (isEn) {
                        "$dev (${meta.groupCount} groups, ${meta.profileCount} nodes)"
                    } else {
                        "$dev（${meta.groupCount} 分组，${meta.profileCount} 节点）"
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // Sync Encryption Passphrase Dialog
    if (showPassDialog) {
        PrismDialog(
            title = if (isEn) "Sync Encryption" else "同步加密口令",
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
                placeholder = if (isEn) "Leave empty to disable encryption" else "留空关闭加密",
            )
        }
    }

    // Cloud Backup Filename Dialog
    if (showFileDialog) {
        PrismDialog(
            title = if (isEn) "Backup File" else "云端文件名",
            onDismiss = { showFileDialog = false },
            confirmText = strings.save,
            cancelText = strings.cancel,
            onConfirm = {
                val cleaned = fileDraft.trim().ifEmpty { AppSettings.DEFAULT_SYNC_FILE_NAME }
                onUpdateUiSettings { it.copy(syncFileName = cleaned) }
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

    // Unified WebDAV Config Dialog (with Quick Presets)
    if (showWebDavDialog) {
        PrismDialog(
            title = "WebDAV",
            onDismiss = { showWebDavDialog = false },
            confirmText = strings.save,
            cancelText = strings.cancel,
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
                label = if (isEn) "Server URL" else "目录地址",
                value = davUrlDraft,
                onValueChange = { davUrlDraft = it },
                placeholder = "https://dav.jianguoyun.com/dav/HacBox/",
            )
            Spacer(Modifier.height(10.dp))
            PrismTextField(
                label = if (isEn) "Username" else "账号",
                value = davUserDraft,
                onValueChange = { davUserDraft = it },
                placeholder = "user@example.com",
            )
            Spacer(Modifier.height(10.dp))
            PrismTextField(
                label = if (isEn) "Password" else "应用密码",
                value = davPassDraft,
                onValueChange = { davPassDraft = it },
                placeholder = "••••••••••••",
            )
        }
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
