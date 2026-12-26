package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.GroupNodeAppendDto
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OverrideConfigDto
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismCheckbox
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val overrideJsonCodec = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
}

private val ipv4LiteralRegex = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

private fun looksLikeIpLiteral(token: String): Boolean {
    val t = token.trim()
    if (ipv4LiteralRegex.matches(t)) {
        return t.split('.').all { (it.toIntOrNull() ?: -1) in 0..255 }
    }
    return t.contains(':') && t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
}

/**
 * Supports all three standard Hosts line styles uniformly with Desktop & core-shared:
 *   - `domain = ip1, ip2`
 *   - `domain ip1 ip2`
 *   - `ip domain1 domain2`
 */
private fun parseHostsLines(text: String): Map<String, List<String>> {
    val out = LinkedHashMap<String, MutableList<String>>()
    text.lineSequence().forEach { rawLine ->
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) return@forEach
        val eqIdx = line.indexOf('=')
        if (eqIdx > 0) {
            val host = line.substring(0, eqIdx).trim()
            val ips = line.substring(eqIdx + 1).split(Regex("[,\\s]+")).map { it.trim() }.filter(::looksLikeIpLiteral)
            if (host.isNotEmpty() && ips.isNotEmpty()) {
                out.getOrPut(host) { mutableListOf() }.addAll(ips)
            }
            return@forEach
        }
        val tokens = line.split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.size < 2) return@forEach
        if (looksLikeIpLiteral(tokens[0])) {
            val ip = tokens[0]
            tokens.drop(1).filter { !looksLikeIpLiteral(it) }.forEach { host ->
                out.getOrPut(host) { mutableListOf() }.add(ip)
            }
        } else {
            val host = tokens[0]
            val ips = tokens.drop(1).filter(::looksLikeIpLiteral)
            if (ips.isNotEmpty()) {
                out.getOrPut(host) { mutableListOf() }.addAll(ips)
            }
        }
    }
    return out.mapValues { (_, list) -> list.distinct() }
}

private fun formatHostsLines(hosts: Map<String, List<String>>): String {
    if (hosts.isEmpty()) return ""
    return hosts.entries.joinToString("\n") { (domain, ips) ->
        "$domain ${ips.joinToString(" ")}"
    }
}

private fun splitNonEmptyLines(text: String): List<String> =
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()

private enum class OverrideEditorKind {
    PREPEND,
    APPEND,
    HOSTS,
    DNS,
    PATCH,
}

/**
 * Restrained Prism Config Overrides screen:
 * replaces raw inline textarea walls with compact summary rows inside two clean cards;
 * tapping any row opens a focused single-purpose dialog with a borderless header check.
 */
@Composable
fun OverrideScreen(
    settings: AppSettings,
    groups: List<ProxyGroupEntity>,
    policyGroups: List<PolicyGroupDto>,
    allProfiles: List<ProxyProfileEntity>,
    onValidateAndPreview: suspend (overrideJson: String) -> Result<String>,
    onCopyText: (label: String, text: String) -> Unit,
    onSave: suspend (overrideJson: String) -> Result<Unit>,
    onBack: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    val isEnglish = isEnglishLanguage(settings.language)
    val stripEmojis = settings.stripGroupEmojis
    val showNodeInject = settings.policyGroupsEnabled

    // Initialize form fields once when entering the screen so failed saves or background
    // settings updates never discard an active user draft.
    val initial = remember {
        if (settings.overrideJson.isBlank()) {
            OverrideConfigDto()
        } else {
            runCatching { overrideJsonCodec.decodeFromString<OverrideConfigDto>(settings.overrideJson) }
                .getOrDefault(OverrideConfigDto())
        }
    }

    var enabled by remember { mutableStateOf(initial.enabled) }
    var prependText by remember { mutableStateOf(initial.prependRules.joinToString("\n")) }
    var appendText by remember { mutableStateOf(initial.appendRules.joinToString("\n")) }
    var hostsText by remember { mutableStateOf(formatHostsLines(initial.hosts)) }
    var directDns by remember { mutableStateOf(initial.directDns) }
    var remoteDns by remember { mutableStateOf(initial.remoteDns) }
    var jsonMergePatch by remember { mutableStateOf(initial.jsonMergePatch) }
    val appendNodeGroups = remember {
        mutableStateListOf<GroupNodeAppendDto>().apply { addAll(initial.appendNodeGroups) }
    }
    var saving by remember { mutableStateOf(false) }

    var activeEditor by remember { mutableStateOf<OverrideEditorKind?>(null) }
    var draftText by remember { mutableStateOf("") }
    var draftText2 by remember { mutableStateOf("") }
    var draftError by remember { mutableStateOf<String?>(null) }

    var injectDialogOpen by remember { mutableStateOf(false) }
    var injectTargetTag by remember { mutableStateOf("*") }
    val injectSelectedRefs = remember { mutableStateListOf<String>() }
    var injectNodeFilter by remember { mutableStateOf("") }

    var previewOpen by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewJson by remember { mutableStateOf("") }
    var previewError by remember { mutableStateOf<String?>(null) }

    val manualGroupIds = remember(groups) {
        groups.filter { it.groupType == GroupType.MANUAL }.mapTo(HashSet()) { it.id }
    }
    val orderedProfiles = remember(allProfiles, manualGroupIds) {
        allProfiles
            .filter { it.protocolEnum != ProxyProtocol.CUSTOM }
            .sortedWith(
                compareByDescending<ProxyProfileEntity> {
                    it.protocolEnum == ProxyProtocol.CHAIN || it.groupId in manualGroupIds
                }.thenBy { it.groupId }.thenBy { it.orderIndex }.thenBy { it.id },
            )
    }
    val targetGroupTags = remember(policyGroups) {
        listOf("*") + policyGroups.filter { !it.hidden && it.type.equals("selector", true) }
            .map { it.tag }
            .distinct()
    }

    val prependCount = remember(prependText) { splitNonEmptyLines(prependText).size }
    val appendCount = remember(appendText) { splitNonEmptyLines(appendText).size }
    val hostsCount = remember(hostsText) { parseHostsLines(hostsText).size }
    val dnsCount = (if (directDns.isNotBlank()) 1 else 0) + (if (remoteDns.isNotBlank()) 1 else 0)
    val injectedNodeCount = appendNodeGroups.sumOf { it.memberRefs.size }

    val noneLabel = if (isEnglish) "None" else "未配置"
    fun countLabel(n: Int): String = when {
        n <= 0 -> noneLabel
        isEnglish -> "$n"
        else -> "$n 条"
    }

    fun buildOverrideJson(): String {
        val dto = OverrideConfigDto(
            enabled = enabled,
            prependRules = splitNonEmptyLines(prependText),
            appendRules = splitNonEmptyLines(appendText),
            hosts = parseHostsLines(hostsText),
            directDns = directDns.trim(),
            remoteDns = remoteDns.trim(),
            appendNodeGroups = appendNodeGroups.filter { it.targetGroupTag.isNotBlank() && it.memberRefs.isNotEmpty() },
            jsonMergePatch = jsonMergePatch.trim(),
        )
        val isEmpty = !dto.enabled &&
            dto.prependRules.isEmpty() &&
            dto.appendRules.isEmpty() &&
            dto.hosts.isEmpty() &&
            dto.directDns.isEmpty() &&
            dto.remoteDns.isEmpty() &&
            dto.appendNodeGroups.isEmpty() &&
            dto.jsonMergePatch.isEmpty()
        return if (isEmpty) "" else overrideJsonCodec.encodeToString(dto)
    }

    fun openTextEditor(kind: OverrideEditorKind) {
        draftError = null
        when (kind) {
            OverrideEditorKind.PREPEND -> draftText = prependText
            OverrideEditorKind.APPEND -> draftText = appendText
            OverrideEditorKind.HOSTS -> draftText = hostsText
            OverrideEditorKind.DNS -> {
                draftText = directDns
                draftText2 = remoteDns
            }
            OverrideEditorKind.PATCH -> draftText = jsonMergePatch
        }
        activeEditor = kind
    }

    fun commitTextEditor() {
        when (activeEditor) {
            OverrideEditorKind.PREPEND -> prependText = draftText
            OverrideEditorKind.APPEND -> appendText = draftText
            OverrideEditorKind.HOSTS -> hostsText = draftText
            OverrideEditorKind.DNS -> {
                directDns = draftText.trim()
                remoteDns = draftText2.trim()
            }
            OverrideEditorKind.PATCH -> {
                val trimmed = draftText.trim()
                if (trimmed.isNotEmpty()) {
                    val ok = runCatching { overrideJsonCodec.parseToJsonElement(trimmed) is JsonObject }.getOrDefault(false)
                    if (!ok) {
                        draftError = if (isEnglish) "Must be a valid JSON object" else "请输入合法的 JSON 对象"
                        return
                    }
                }
                jsonMergePatch = trimmed
            }
            null -> Unit
        }
        activeEditor = null
    }

    fun openInjectEditor(targetTag: String = "*") {
        injectTargetTag = targetTag
        injectSelectedRefs.clear()
        appendNodeGroups.firstOrNull { it.targetGroupTag == targetTag }?.memberRefs?.let {
            injectSelectedRefs.addAll(it)
        }
        injectNodeFilter = ""
        injectDialogOpen = true
    }

    fun saveInjectEditor() {
        val refs = injectSelectedRefs.distinct()
        val idx = appendNodeGroups.indexOfFirst { it.targetGroupTag == injectTargetTag }
        if (refs.isEmpty()) {
            if (idx >= 0) appendNodeGroups.removeAt(idx)
        } else {
            val item = GroupNodeAppendDto(targetGroupTag = injectTargetTag, memberRefs = refs)
            if (idx >= 0) appendNodeGroups[idx] = item else appendNodeGroups.add(item)
        }
        injectDialogOpen = false
    }

    val hazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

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
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 6.dp,
                    bottom = navBarBottom + 36.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item(key = "status") {
                    PrismGroupedCard {
                        PrismSwitchRow(
                            title = if (isEnglish) "Enable Overrides" else "启用覆写",
                            checked = enabled,
                            onCheckedChange = { enabled = it },
                        )
                    }
                }

                item(key = "rows") {
                    Box(modifier = Modifier.alpha(if (enabled) 1f else 0.56f)) {
                        PrismGroupedCard {
                            if (showNodeInject) {
                                PrismSettingRow(
                                    title = if (isEnglish) "Inject Nodes" else "注入节点",
                                    valueText = if (injectedNodeCount <= 0) {
                                        noneLabel
                                    } else if (isEnglish) {
                                        "$injectedNodeCount"
                                    } else {
                                        "$injectedNodeCount 个"
                                    },
                                    onClick = {
                                        val firstTag = appendNodeGroups.firstOrNull()?.targetGroupTag ?: "*"
                                        openInjectEditor(firstTag)
                                    },
                                )
                                PrismHairlineDivider()
                            }
                            PrismSettingRow(
                                title = if (isEnglish) "Prepend Rules" else "前置规则",
                                valueText = countLabel(prependCount),
                                onClick = { openTextEditor(OverrideEditorKind.PREPEND) },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = if (isEnglish) "Append Rules" else "后置规则",
                                valueText = countLabel(appendCount),
                                onClick = { openTextEditor(OverrideEditorKind.APPEND) },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = if (isEnglish) "Static Hosts" else "静态 Hosts",
                                valueText = countLabel(hostsCount),
                                onClick = { openTextEditor(OverrideEditorKind.HOSTS) },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = if (isEnglish) "DNS Override" else "DNS 覆写",
                                valueText = when (dnsCount) {
                                    0 -> if (isEnglish) "Default" else "默认"
                                    else -> if (isEnglish) "$dnsCount set" else "$dnsCount 项"
                                },
                                onClick = { openTextEditor(OverrideEditorKind.DNS) },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = if (isEnglish) "JSON Patch" else "JSON 补丁",
                                valueText = if (jsonMergePatch.isBlank()) {
                                    noneLabel
                                } else {
                                    if (isEnglish) "Set" else "已配置"
                                },
                                onClick = { openTextEditor(OverrideEditorKind.PATCH) },
                            )
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = if (isEnglish) "Overrides" else "配置覆写",
            hazeState = hazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Code,
                    contentDescription = if (isEnglish) "Validate & Preview" else "校验预览",
                    onClick = {
                        HacHaptics.tabTick(view)
                        previewOpen = true
                        previewLoading = true
                        previewError = null
                        previewJson = ""
                        val candidateJson = buildOverrideJson()
                        scope.launch {
                            val res = onValidateAndPreview(candidateJson)
                            res.fold(
                                onSuccess = {
                                    previewJson = it
                                    previewError = null
                                },
                                onFailure = {
                                    previewError = it.message ?: "Validation failed"
                                },
                            )
                            previewLoading = false
                        }
                    },
                )
                PrismTopIconButton(
                    glyph = HacGlyph.Check,
                    contentDescription = if (isEnglish) "Save" else "保存",
                    tint = primary,
                    onClick = {
                        if (saving) return@PrismTopIconButton
                        HacHaptics.actionConfirm(view)
                        saving = true
                        val candidateJson = buildOverrideJson()
                        scope.launch {
                            try {
                                onSave(candidateJson)
                            } finally {
                                saving = false
                            }
                        }
                    },
                )
            },
        )
    }

    activeEditor?.let { kind ->
        val dialogTitle = when (kind) {
            OverrideEditorKind.PREPEND -> if (isEnglish) "Prepend Rules" else "前置规则"
            OverrideEditorKind.APPEND -> if (isEnglish) "Append Rules" else "后置规则"
            OverrideEditorKind.HOSTS -> if (isEnglish) "Static Hosts" else "静态 Hosts"
            OverrideEditorKind.DNS -> if (isEnglish) "DNS Override" else "DNS 覆写"
            OverrideEditorKind.PATCH -> if (isEnglish) "JSON Patch" else "JSON 补丁"
        }
        val errColor = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
        PrismDialog(
            title = dialogTitle,
            onDismiss = { activeEditor = null },
            onConfirm = { commitTextEditor() },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (kind == OverrideEditorKind.DNS) {
                    PrismTextField(
                        value = draftText,
                        onValueChange = { draftText = it },
                        label = if (isEnglish) "Direct DNS" else "直连 DNS",
                        placeholder = "https://223.5.5.5/dns-query",
                    )
                    PrismTextField(
                        value = draftText2,
                        onValueChange = { draftText2 = it },
                        label = if (isEnglish) "Remote DNS" else "远程 DNS",
                        placeholder = "https://1.1.1.1/dns-query",
                    )
                } else {
                    val hint = when (kind) {
                        OverrideEditorKind.PREPEND -> "DOMAIN-SUFFIX,openai.com,AI 服务"
                        OverrideEditorKind.APPEND -> "DOMAIN-KEYWORD,example,DIRECT"
                        OverrideEditorKind.HOSTS -> "nas.lan 192.168.1.10"
                        OverrideEditorKind.PATCH -> "{\"log\":{\"level\":\"warn\"}}"
                        OverrideEditorKind.DNS -> ""
                    }
                    PrismTextField(
                        value = draftText,
                        onValueChange = {
                            draftText = it
                            draftError = null
                        },
                        placeholder = hint,
                        singleLine = false,
                        minLines = if (kind == OverrideEditorKind.PATCH) 6 else 5,
                        maxLines = 10,
                    )
                }
                if (draftError != null) {
                    Text(
                        text = draftError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = errColor,
                    )
                }
            }
        }
    }

    if (injectDialogOpen && showNodeInject) {
        val q = injectNodeFilter.trim().lowercase()
        val matched = orderedProfiles.filter {
            q.isEmpty() || it.name.lowercase().contains(q) || it.server.lowercase().contains(q)
        }
        PrismDialog(
            title = if (isEnglish) "Inject Nodes" else "注入节点",
            onDismiss = { injectDialogOpen = false },
            onConfirm = { saveInjectEditor() },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    targetGroupTags.forEach { t ->
                        val selected = injectTargetTag == t
                        val label = if (t == "*") {
                            if (isEnglish) "All" else "全部"
                        } else {
                            stripLeadingGroupEmoji(t, stripEmojis)
                        }
                        Surface(
                            shape = CircleShape,
                            color = if (selected) primary else surfaces.block,
                            modifier = Modifier
                                .clip(CircleShape)
                                .prismPressable(scaleDown = 0.94f) {
                                    HacHaptics.tabTick(view)
                                    injectTargetTag = t
                                    injectSelectedRefs.clear()
                                    appendNodeGroups.firstOrNull { it.targetGroupTag == t }?.memberRefs?.let {
                                        injectSelectedRefs.addAll(it)
                                    }
                                },
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
                PrismTextField(
                    value = injectNodeFilter,
                    onValueChange = { injectNodeFilter = it },
                    placeholder = if (isEnglish) "Search nodes" else "搜索节点",
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    matched.forEach { p ->
                        val ref = "node:${p.id}"
                        val checked = ref in injectSelectedRefs
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (checked) primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.08f) else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .prismPressable(scaleDown = 0.98f) {
                                    HacHaptics.tabTick(view)
                                    if (checked) injectSelectedRefs.remove(ref) else injectSelectedRefs.add(ref)
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                PrismCheckbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        if (checked) injectSelectedRefs.remove(ref) else injectSelectedRefs.add(ref)
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    FlagSafeText(
                                        text = p.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = p.protocolEnum.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (previewOpen) {
        val okColor = if (surfaces.isDark) Color(0xFF32D74B) else Color(0xFF1F9D55)
        val errColor = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
        PrismDialog(
            title = if (isEnglish) "Config Preview" else "配置校验与预览",
            onDismiss = { previewOpen = false },
            onConfirm = { previewOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    previewLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.4.dp)
                        }
                    }
                    previewError != null -> {
                        Text(
                            text = previewError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = errColor,
                        )
                    }
                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (isEnglish) "CheckConfig passed" else "校验通过",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = okColor,
                            )
                            Surface(
                                shape = CircleShape,
                                color = surfaces.block,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .prismPressable(scaleDown = 0.94f) {
                                        onCopyText("sing-box.json", previewJson)
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    HacIcon(glyph = HacGlyph.Copy, size = 14.dp, tint = primary)
                                    Text(
                                        text = if (isEnglish) "Copy" else "复制",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = primary,
                                    )
                                }
                            }
                        }
                        val shown = if (previewJson.length > 18_000) {
                            previewJson.take(18_000) + "\n… (${previewJson.length} chars)"
                        } else {
                            previewJson
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = surfaces.block,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                        ) {
                            Text(
                                text = shown,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
