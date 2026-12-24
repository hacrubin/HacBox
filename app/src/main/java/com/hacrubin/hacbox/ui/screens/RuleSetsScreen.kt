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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.service.FormatUtils
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismBarIconButton
import com.hacrubin.hacbox.ui.components.PrismConfirmDialog
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSegmentedControl
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RuleSetsScreen(
    customRuleSetsFlow: Flow<List<CustomRuleSetEntity>>,
    settings: AppSettings,
    onSaveAndDownload: suspend (CustomRuleSetEntity) -> Result<CustomRuleSetEntity>,
    onDeleteCustom: suspend (String) -> Result<Unit>,
    onUpdateAll: () -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val primary = MaterialTheme.colorScheme.primary

    val customEntries by customRuleSetsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val fileRevision by RuleSetManager.revisionFlow.collectAsStateWithLifecycle()
    val installedCustomTags = remember(customEntries) { customEntries.map { it.tag }.toSet() }

    var fileRefreshTick by remember { mutableIntStateOf(0) }
    var busyTags by remember { mutableStateOf<Set<String>>(emptySet()) }
    var catalogQuery by remember { mutableStateOf("") }
    var addDialogOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CustomRuleSetEntity?>(null) }

    // Inspect local .srs/.json files strictly off the main thread so screen entry stays 120fps.
    var fileStatusByKey by remember { mutableStateOf<Map<String, Pair<Long, Boolean>>>(emptyMap()) }
    LaunchedEffect(context, customEntries, fileRefreshTick, fileRevision) {
        fileStatusByKey = withContext(Dispatchers.IO) {
            val out = HashMap<String, Pair<Long, Boolean>>(RuleSetManager.ALL_BUNDLED_TAGS.size + customEntries.size)
            for (tag in RuleSetManager.ALL_BUNDLED_TAGS) {
                out["bundled:$tag"] = RuleSetManager.inspectLocalFileReadOnly(context, tag, "binary")
            }
            for (entry in customEntries) {
                out["custom:${entry.tag}"] = RuleSetManager.inspectLocalFileReadOnly(context, entry.tag, entry.format)
            }
            out
        }
    }

    val bundledTags = RuleSetManager.ALL_BUNDLED_TAGS
    val totalInstalledCount = bundledTags.size + customEntries.size
    val cardTopShape = remember { RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) }
    val cardBottomShape = remember { RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp) }
    val cardFullShape = remember { RoundedCornerShape(22.dp) }
    fun sliceShape(index: Int, total: Int) = when {
        total <= 1 -> cardFullShape
        index == 0 -> cardTopShape
        index == total - 1 -> cardBottomShape
        else -> RectangleShape
    }

    val filteredCatalog = remember(catalogQuery) {
        val q = catalogQuery.trim().lowercase()
        if (q.isEmpty()) {
            RuleSetManager.RECOMMENDED_CATALOG
        } else {
            RuleSetManager.RECOMMENDED_CATALOG.filter {
                it.tag.lowercase().contains(q) ||
                    it.name.lowercase().contains(q) ||
                    it.category.lowercase().contains(q)
            }
        }
    }

    fun runDownload(entry: CustomRuleSetEntity) {
        if (entry.tag in busyTags) return
        busyTags = busyTags + entry.tag
        scope.launch {
            val res = onSaveAndDownload(entry)
            busyTags = busyTags - entry.tag
            fileRefreshTick++
            res.fold(
                onSuccess = { onShowMessage(strings.ruleSetsDownloaded(it.tag)) },
                onFailure = { onShowMessage(it.message ?: strings.ruleSetsMissingTag) },
            )
        }
    }

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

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
                // Section 1: Installed (Bundled + Custom) - virtualized card slices
                item(key = "installed_header") {
                    PrismGroupLabel(strings.ruleSetsInstalledSection)
                }
                itemsIndexed(
                    items = bundledTags,
                    key = { _, tag -> "bundled:$tag" },
                    contentType = { _, _ -> "rs_bundled" },
                ) { idx, tag ->
                    val info = fileStatusByKey["bundled:$tag"]
                    val sizeBytes = info?.first ?: 0L
                    val ready = info?.second == true
                    val shape = sliceShape(idx, totalInstalledCount)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(surfaces.card, shape),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    RuleSetBadge(
                                        text = strings.ruleSetsBundledTag,
                                        bg = surfaces.block,
                                        fg = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (ready && sizeBytes > 0L) {
                                    Spacer(Modifier.height(3.dp))
                                    Text(
                                        text = FormatUtils.formatBytes(sizeBytes),
                                        style = MonoMetricStyle.copy(fontSize = 11.sp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (info != null) {
                                if (ready) {
                                    RuleSetReadyIndicator()
                                } else {
                                    RuleSetBadge(
                                        text = strings.ruleSetsMissingTag,
                                        bg = surfaces.block,
                                        fg = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (idx < bundledTags.lastIndex || customEntries.isNotEmpty()) {
                            PrismHairlineDivider()
                        }
                    }
                }
                itemsIndexed(
                    items = customEntries,
                    key = { _, entry -> "custom:${entry.tag}" },
                    contentType = { _, _ -> "rs_custom" },
                ) { idx, entry ->
                    val info = fileStatusByKey["custom:${entry.tag}"]
                    val sizeBytes = info?.first ?: entry.fileSizeBytes
                    val ready = info?.second ?: (entry.fileSizeBytes > 0L)
                    val isBusy = entry.tag in busyTags
                    val globalIdx = bundledTags.size + idx
                    val shape = sliceShape(globalIdx, totalInstalledCount)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(surfaces.card, shape),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Text(
                                        text = entry.name.ifBlank { entry.tag },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    RuleSetBadge(
                                        text = if (entry.format == "source") "JSON" else "SRS",
                                        bg = primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.10f),
                                        fg = primary,
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                val subText = buildString {
                                    append(entry.tag)
                                    if (ready && sizeBytes > 0L) {
                                        append("   ")
                                        append(FormatUtils.formatBytes(sizeBytes))
                                    }
                                }
                                Text(
                                    text = subText,
                                    style = MonoMetricStyle.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        modifier = Modifier
                                            .padding(horizontal = 8.dp)
                                            .size(16.dp),
                                    )
                                } else {
                                    PrismBarIconButton(onClick = { runDownload(entry) }) {
                                        HacIcon(
                                            glyph = HacGlyph.Sync,
                                            size = 17.dp,
                                            tint = primary,
                                        )
                                    }
                                }
                                PrismBarIconButton(onClick = { pendingDelete = entry }) {
                                    HacIcon(
                                        glyph = HacGlyph.Delete,
                                        size = 17.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    )
                                }
                            }
                        }
                        if (idx < customEntries.lastIndex) {
                            PrismHairlineDivider()
                        }
                    }
                }

                // Section 2: Recommended Catalog (1-Tap Download) - virtualized card slices
                item(key = "catalog_header") {
                    Column(
                        modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PrismGroupLabel(strings.ruleSetsCatalogSection)
                        PrismSearchBar(
                            value = catalogQuery,
                            onValueChange = { catalogQuery = it },
                            placeholder = strings.filterNodesPlaceholder,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                itemsIndexed(
                    items = filteredCatalog,
                    key = { _, cat -> "cat:${cat.tag}" },
                    contentType = { _, _ -> "rs_catalog" },
                ) { idx, cat ->
                    val installed = cat.tag in installedCustomTags
                    val isBusy = cat.tag in busyTags
                    val shape = sliceShape(idx, filteredCatalog.size)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(surfaces.card, shape),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Text(
                                        text = cat.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    RuleSetBadge(
                                        text = cat.category,
                                        bg = surfaces.block,
                                        fg = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = cat.tag,
                                    style = MonoMetricStyle.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            if (isBusy) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier
                                        .padding(horizontal = 10.dp)
                                        .size(18.dp),
                                )
                            } else if (installed) {
                                RuleSetReadyIndicator()
                            } else {
                                Surface(
                                    shape = CircleShape,
                                    color = primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.11f),
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .prismPressable(scaleDown = 0.94f) {
                                            HacHaptics.actionConfirm(view)
                                            runDownload(
                                                CustomRuleSetEntity(
                                                    tag = cat.tag,
                                                    name = cat.name,
                                                    sourceType = "CATALOG",
                                                    format = "binary",
                                                    mirrorAware = true,
                                                ),
                                            )
                                        },
                                ) {
                                    Text(
                                        text = strings.ruleSetsDownloadBtn,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = primary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                        if (idx < filteredCatalog.lastIndex) {
                            PrismHairlineDivider()
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.ruleSetsManagerTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Sync,
                    contentDescription = strings.updateRuleSets,
                    onClick = onUpdateAll,
                )
                PrismTopIconButton(
                    glyph = HacGlyph.Add,
                    contentDescription = strings.ruleSetsAddCustom,
                    tint = primary,
                    onClick = { addDialogOpen = true },
                )
            },
        )
    }

    if (addDialogOpen) {
        var tagInput by remember { mutableStateOf("") }
        var nameInput by remember { mutableStateOf("") }
        var urlInput by remember { mutableStateOf("") }
        var format by remember { mutableStateOf("binary") }
        var formatTouched by remember { mutableStateOf(false) }
        var submitting by remember { mutableStateOf(false) }
        var errorText by remember { mutableStateOf<String?>(null) }

        val validTag = RuleSetManager.validateTag(tagInput)
        val canConfirm = !submitting && validTag != null && !RuleSetManager.isBundledTag(validTag) &&
            (urlInput.trim().startsWith("https://", ignoreCase = true) ||
                urlInput.trim().startsWith("http://", ignoreCase = true))

        PrismDialog(
            title = strings.ruleSetsAddCustom,
            onDismiss = { if (!submitting) addDialogOpen = false },
            confirmEnabled = canConfirm,
            onConfirm = {
                val safeTag = validTag ?: return@PrismDialog
                submitting = true
                errorText = null
                scope.launch {
                    val res = onSaveAndDownload(
                        CustomRuleSetEntity(
                            tag = safeTag,
                            name = nameInput.trim().ifBlank { safeTag },
                            sourceType = "REMOTE_URL",
                            format = format,
                            url = urlInput.trim(),
                            mirrorAware = false,
                        ),
                    )
                    submitting = false
                    fileRefreshTick++
                    res.fold(
                        onSuccess = {
                            addDialogOpen = false
                            onShowMessage(strings.ruleSetsDownloaded(it.tag))
                        },
                        onFailure = { err ->
                            errorText = err.message ?: strings.ruleSetsMissingTag
                        },
                    )
                }
            },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PrismTextField(
                    value = tagInput,
                    onValueChange = {
                        tagInput = it
                        errorText = null
                    },
                    placeholder = "my-custom-rules",
                    label = strings.ruleSetsCustomTagLabel,
                )
                PrismTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    placeholder = "My Custom Rules",
                    label = strings.ruleSetsCustomNameLabel,
                )
                PrismTextField(
                    value = urlInput,
                    onValueChange = { next ->
                        urlInput = next
                        errorText = null
                        if (!formatTouched) {
                            format = RuleSetManager.normalizeFormat("", next)
                        }
                    },
                    placeholder = "https://.../rules.srs",
                    label = strings.ruleSetsCustomUrlLabel,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = strings.ruleSetsCustomFormatLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PrismSegmentedControl(
                        options = listOf("binary", "source"),
                        selected = format,
                        labelOf = { if (it == "binary") "SRS (.srs)" else "JSON (.json)" },
                        onSelect = {
                            format = it
                            formatTouched = true
                        },
                    )
                }
                if (submitting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                        Text(
                            text = strings.updatingRuleSets,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    val targetDelete = pendingDelete
    if (targetDelete != null) {
        PrismConfirmDialog(
            title = strings.ruleSetsDeleteTitle,
            confirmText = strings.delete,
            cancelText = strings.cancel,
            hint = strings.ruleSetsDeleteHint,
            onConfirm = {
                val tag = targetDelete.tag
                pendingDelete = null
                scope.launch {
                    val res = onDeleteCustom(tag)
                    fileRefreshTick++
                    res.fold(
                        onSuccess = { onShowMessage(strings.ruleSetsDeleted(tag)) },
                        onFailure = { onShowMessage(it.message ?: strings.ruleSetsMissingTag) },
                    )
                }
            },
            onDismiss = { pendingDelete = null },
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = surfaces.block,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    Text(
                        text = targetDelete.name.ifBlank { targetDelete.tag },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = targetDelete.tag,
                        style = MonoMetricStyle.copy(fontSize = 11.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun RuleSetReadyIndicator() {
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        HacIcon(
            glyph = HacGlyph.Check,
            size = 12.dp,
            tint = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
private fun RuleSetBadge(
    text: String,
    bg: Color,
    fg: Color,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = bg,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
