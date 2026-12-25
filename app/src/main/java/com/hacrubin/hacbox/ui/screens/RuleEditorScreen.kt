package com.hacrubin.hacbox.ui.screens

import com.hacrubin.hacbox.data.repo.referencesPolicy
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacHaptics
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismSearchBar
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Full-page secondary Routing Rule editor mirroring [ProfileEditorScreen]:
 * PrismGroupedCard + PrismDropdownRow selectors, labeled PrismTextFields inside FlCard,
 * zero segmented tab clutter, and unified white-circle primary Check button.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RuleEditorScreen(
    initial: RoutingRuleEntity,
    settings: AppSettings,
    policyGroups: List<PolicyGroupDto>,
    profiles: List<ProxyProfileEntity>,
    availableRuleSetTags: List<String> = RuleSetManager.ALL_BUNDLED_TAGS,
    onRemoveFromPerAppBypass: ((List<String>) -> Unit)? = null,
    onSave: (RoutingRuleEntity) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val isEnglish = isEnglishLanguage(settings.language)
    val stripEmojis = settings.stripGroupEmojis

    val initialDisplayName = remember(initial.id, initial.name, strings) {
        if (initial.id > 0L) strings.presetRuleDisplayName(initial.name) else initial.name
    }
    var name by remember(initial) { mutableStateOf(initialDisplayName) }
    var outbound by remember(initial) { mutableStateOf(initial.outbound.ifBlank { "direct" }) }
    var ruleSets by remember(initial) { mutableStateOf(initial.ruleSets) }
    var packages by remember(initial) { mutableStateOf(initial.packages) }
    var domainSuffixes by remember(initial) { mutableStateOf(initial.domainSuffixes) }
    var domains by remember(initial) { mutableStateOf(initial.domains) }
    var domainKeywords by remember(initial) { mutableStateOf(initial.domainKeywords) }
    var ipCidrs by remember(initial) { mutableStateOf(initial.ipCidrs) }
    var ports by remember(initial) { mutableStateOf(initial.ports) }
    var network by remember(initial) { mutableStateOf(initial.network.trim().lowercase()) }
    var enabled by remember(initial) { mutableStateOf(initial.enabled) }

    var outboundMenuOpen by remember { mutableStateOf(false) }
    var networkMenuOpen by remember { mutableStateOf(false) }
    var ruleSetPickerOpen by remember { mutableStateOf(false) }
    var appPickerOpen by remember { mutableStateOf(false) }

    val selectedPackageList = remember(packages) {
        SingBoxConfigBuilder.splitTokens(packages).distinct()
    }
    val selectedPackageSet = remember(selectedPackageList) { selectedPackageList.toSet() }
    val bypassedSelectedPackages = remember(selectedPackageList, settings.perAppEnabled, settings.perAppBypassMode, settings.perAppPackages) {
        if (settings.perAppEnabled && settings.perAppBypassMode) {
            selectedPackageList.filter { it in settings.perAppPackages }
        } else {
            emptyList()
        }
    }

    val sharedInstalledApps by InstalledAppsCache.appsFlow.collectAsState()
    var installedApps by remember { mutableStateOf(InstalledAppsCache.apps ?: emptyList()) }
    var fallbackAppLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var appsLoading by remember { mutableStateOf(false) }
    var appsRefreshing by remember { mutableStateOf(false) }
    var pickerRefreshRequest by remember { mutableStateOf(AppListRefreshRequest()) }
    var appsPermissionDenied by remember { mutableStateOf(false) }
    var promptedPermThisPickerOpen by remember { mutableStateOf(false) }
    var pendingSettingsReturn by remember { mutableStateOf(false) }
    var pickerPausedWhileOpen by remember { mutableStateOf(false) }

    val appListPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            appsPermissionDenied = false
            pickerRefreshRequest = AppListRefreshRequest(
                seq = pickerRefreshRequest.seq + 1,
                forceFullRelabel = true,
            )
        } else {
            appsPermissionDenied = true
        }
    }

    fun requestAppListPermissionInPicker() {
        if (InstalledAppsPermission.isRomRuntimePermissionDeclared(context)) {
            runCatching {
                appListPermissionLauncher.launch(InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS)
            }.onFailure {
                appsPermissionDenied = true
            }
        } else {
            appsPermissionDenied = true
        }
    }

    LaunchedEffect(sharedInstalledApps, appsPermissionDenied) {
        val latest = sharedInstalledApps
        if (latest != null && !appsPermissionDenied) {
            installedApps = latest
        }
    }

    LaunchedEffect(context) {
        if (installedApps.isEmpty()) {
            val disk = withContext(Dispatchers.IO) { InstalledAppsCache.readDiskCache(context) }
            if (!disk.isNullOrEmpty()) installedApps = disk
        }
    }

    LaunchedEffect(context, selectedPackageList, installedApps) {
        if (selectedPackageList.isEmpty()) return@LaunchedEffect
        val known = HashMap<String, String>(installedApps.size + fallbackAppLabels.size)
        fallbackAppLabels.forEach { (k, v) -> known[k] = v }
        installedApps.forEach { known[it.packageName] = it.label }
        val extra = InstalledAppsCache.resolvePackageLabels(context, selectedPackageList, known)
        if (extra.isNotEmpty()) {
            fallbackAppLabels = fallbackAppLabels + extra
        }
    }

    DisposableEffect(lifecycleOwner, appPickerOpen) {
        if (!appPickerOpen) {
            pickerPausedWhileOpen = false
            return@DisposableEffect onDispose {}
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    pickerPausedWhileOpen = true
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (pendingSettingsReturn || appsPermissionDenied) {
                        pendingSettingsReturn = false
                        pickerPausedWhileOpen = false
                        pickerRefreshRequest = AppListRefreshRequest(
                            seq = pickerRefreshRequest.seq + 1,
                            forceFullRelabel = true,
                        )
                    } else if (pickerPausedWhileOpen) {
                        pickerPausedWhileOpen = false
                        pickerRefreshRequest = AppListRefreshRequest(
                            seq = pickerRefreshRequest.seq + 1,
                            forceFullRelabel = false,
                        )
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Stale-while-revalidate: opening the picker displays cached apps immediately and runs a
    // fast incremental diff so newly installed/updated/uninstalled apps appear without extra navigation.
    LaunchedEffect(context, appPickerOpen, pickerRefreshRequest) {
        if (!appPickerOpen) {
            promptedPermThisPickerOpen = false
            if (pickerRefreshRequest.forceFullRelabel) {
                pickerRefreshRequest = pickerRefreshRequest.copy(forceFullRelabel = false)
            }
            appsLoading = false
            appsRefreshing = false
            return@LaunchedEffect
        }
        if (installedApps.isEmpty()) {
            val disk = withContext(Dispatchers.IO) { InstalledAppsCache.readDiskCache(context) }
            if (!disk.isNullOrEmpty()) installedApps = disk
        }
        appsLoading = installedApps.isEmpty()
        appsRefreshing = true
        try {
            val res = InstalledAppsCache.refreshIncremental(
                context = context,
                forceFullRelabel = pickerRefreshRequest.forceFullRelabel,
                onProgressiveUpdate = { partial ->
                    installedApps = partial
                    appsLoading = false
                },
            )
            installedApps = res.apps
            if (res.likelyRestricted) {
                appsPermissionDenied = true
                if (!promptedPermThisPickerOpen) {
                    promptedPermThisPickerOpen = true
                    requestAppListPermissionInPicker()
                }
            } else {
                appsPermissionDenied = false
            }
        } finally {
            appsLoading = false
            appsRefreshing = false
        }
    }

    val appLabelByPkg = remember(installedApps, fallbackAppLabels) {
        val map = HashMap<String, String>(installedApps.size + fallbackAppLabels.size)
        fallbackAppLabels.forEach { (k, v) -> map[k] = v }
        installedApps.forEach { map[it.packageName] = it.label }
        map
    }
    val appUpdateTimeByPkg = remember(installedApps) {
        installedApps.associate { it.packageName to it.lastUpdateTime }
    }
    val canRequestRuntimeAppListPerm = remember(context) {
        InstalledAppsPermission.isRomRuntimePermissionDeclared(context)
    }

    val profileById = remember(profiles) { profiles.associateBy { it.id } }
    val chainProfiles = remember(profiles) {
        profiles.filter { it.protocolEnum == ProxyProtocol.CHAIN }
    }
    val selectedTagSet = remember(ruleSets) {
        SingBoxConfigBuilder.splitTokens(ruleSets).toSet()
    }

    fun outboundDisplayLabel(raw: String): String {
        val t = raw.trim()
        return when {
            t.equals("direct", ignoreCase = true) -> strings.outboundDirectLabel
            t.equals("block", ignoreCase = true) -> strings.outboundBlockLabel
            t.equals("proxy", ignoreCase = true) -> strings.outboundProxyLabel
            t.equals("tailscale", ignoreCase = true) -> strings.tailscaleOutboundLabel
            t.startsWith("pg:") -> stripLeadingGroupEmoji(t.removePrefix("pg:"), stripEmojis)
            t.startsWith("node:") -> {
                val pid = t.removePrefix("node:").toLongOrNull()
                pid?.let { profileById[it]?.name }
                    ?.let { stripLeadingGroupEmoji(it, stripEmojis) }
                    ?: (if (isEnglish) "Missing node" else "已失效节点")
            }
            else -> stripLeadingGroupEmoji(t, stripEmojis).ifBlank { strings.outboundProxyLabel }
        }
    }

    fun networkDisplayLabel(raw: String): String = when (raw.lowercase()) {
        "tcp" -> "TCP"
        "udp" -> "UDP"
        else -> strings.networkAny
    }

    fun ruleSetSummary(): String {
        val tags = SingBoxConfigBuilder.splitTokens(ruleSets)
        return when {
            tags.isEmpty() -> if (isEnglish) "None" else "未选"
            tags.size == 1 -> tags.first()
            else -> if (isEnglish) "${tags.size} selected" else "已选 ${tags.size} 项"
        }
    }

    fun submit() {
        val savedName = if (initial.id > 0L && name.trim() == initialDisplayName) {
            initial.name
        } else {
            name.trim().ifBlank { strings.unnamedRule }
        }
        HacHaptics.actionConfirm(view)
        onSave(
            initial.copy(
                name = savedName,
                outbound = outbound,
                ruleSets = ruleSets.trim(),
                packages = packages.trim(),
                domainSuffixes = domainSuffixes.trim(),
                domains = domains.trim(),
                domainKeywords = domainKeywords.trim(),
                ipCidrs = ipCidrs.trim(),
                ports = ports.trim(),
                network = network,
                enabled = enabled,
            ),
        )
    }

    val headerHazeState = remember { HazeState() }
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
                    bottom = navBarBottom + 40.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item(key = "action_and_net") {
                    PrismGroupedCard {
                        PrismDropdownRow(
                            title = if (isEnglish) "Outbound" else "出站动作",
                            valueText = outboundDisplayLabel(outbound),
                            expanded = outboundMenuOpen,
                            onExpandedChange = { outboundMenuOpen = it },
                            actions = {
                                buildList {
                                    add(
                                        PrismMenuAction(
                                            title = strings.outboundDirectLabel,
                                            selected = outbound.equals("direct", true),
                                            onClick = { outbound = "direct" },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.outboundProxyLabel,
                                            selected = outbound.equals("proxy", true),
                                            onClick = { outbound = "proxy" },
                                        ),
                                    )
                                    add(
                                        PrismMenuAction(
                                            title = strings.outboundBlockLabel,
                                            selected = outbound.equals("block", true),
                                            onClick = { outbound = "block" },
                                        ),
                                    )
                                    if (settings.tailscale.enabled || outbound.equals("tailscale", true)) {
                                        add(
                                            PrismMenuAction(
                                                title = strings.tailscaleOutboundLabel,
                                                selected = outbound.equals("tailscale", true),
                                                onClick = { outbound = "tailscale" },
                                            ),
                                        )
                                    }
                                    policyGroups.forEach { pg ->
                                        val ref = "pg:${pg.tag}"
                                        add(
                                            PrismMenuAction(
                                                title = stripLeadingGroupEmoji(pg.tag, stripEmojis),
                                                selected = outbound.referencesPolicy(pg.tag),
                                                onClick = { outbound = ref },
                                            ),
                                        )
                                    }
                                    chainProfiles.take(16).forEach { node ->
                                        val ref = "node:${node.id}"
                                        add(
                                            PrismMenuAction(
                                                title = "[CHAIN] " + stripLeadingGroupEmoji(node.name, stripEmojis),
                                                selected = outbound == ref,
                                                onClick = { outbound = ref },
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = if (isEnglish) "Network" else "网络协议",
                            valueText = networkDisplayLabel(network),
                            expanded = networkMenuOpen,
                            onExpandedChange = { networkMenuOpen = it },
                            actions = {
                                listOf(
                                    "" to strings.networkAny,
                                    "tcp" to "TCP",
                                    "udp" to "UDP",
                                ).map { (key, label) ->
                                    PrismMenuAction(
                                        title = label,
                                        selected = network == key,
                                        onClick = { network = key },
                                    )
                                }
                            },
                        )
                    }
                }

                item(key = "basic") {
                    FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                        PrismTextField(
                            value = name,
                            onValueChange = { name = it },
                            placeholder = if (isEnglish) "e.g. AI Services / Direct" else "如 AI 分流 / 国内直连",
                            label = strings.ruleNameLabel,
                        )
                    }
                }

                item(key = "apps") {
                    Column {
                        PrismGroupLabel(strings.ruleAppsSection)
                        PrismGroupedCard {
                            val appSummary = if (selectedPackageList.isEmpty()) {
                                strings.ruleNoAppsSelected
                            } else {
                                strings.ruleSelectedAppsCount(selectedPackageList.size)
                            }
                            PrismSettingRow(
                                title = strings.ruleSelectApps,
                                valueText = appSummary,
                                onClick = { appPickerOpen = true },
                            )
                            if (selectedPackageList.isNotEmpty()) {
                                PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    selectedPackageList.forEach { pkg ->
                                        val label = appLabelByPkg[pkg] ?: pkg
                                        val chipUpdateTime = appUpdateTimeByPkg[pkg] ?: 0L
                                        var chipIcon by remember(pkg, chipUpdateTime) {
                                            mutableStateOf<ImageBitmap?>(InstalledAppsCache.icons.get(pkg))
                                        }
                                        LaunchedEffect(pkg, chipUpdateTime) {
                                            val cached = InstalledAppsCache.icons.get(pkg)
                                            chipIcon = cached ?: InstalledAppsCache.loadIcon(context, pkg)
                                        }
                                        val pillShape = RoundedCornerShape(12.dp)
                                        val pillBorder = if (surfaces.isDark) {
                                            Color.White.copy(alpha = 0.08f)
                                        } else {
                                            Color.Black.copy(alpha = 0.06f)
                                        }
                                        Surface(
                                            shape = pillShape,
                                            color = surfaces.block,
                                            modifier = Modifier
                                                .clip(pillShape)
                                                .border(0.7.dp, pillBorder, pillShape)
                                                .prismPressable(scaleDown = 0.95f) {
                                                    HacHaptics.tabTick(view)
                                                    packages = selectedPackageList
                                                        .filterNot { it == pkg }
                                                        .joinToString(", ")
                                                },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(start = 6.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(22.dp)
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(surfaces.card),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    val bmp = chipIcon
                                                    if (bmp != null) {
                                                        Image(
                                                            bitmap = bmp,
                                                            contentDescription = null,
                                                            modifier = Modifier.fillMaxSize(),
                                                        )
                                                    } else {
                                                        HacIcon(
                                                            glyph = HacGlyph.Apps,
                                                            size = 13.dp,
                                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                                Text(
                                                    text = label,
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        fontSize = 12.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Box(
                                                    modifier = Modifier
                                                        .size(16.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                                alpha = if (surfaces.isDark) 0.16f else 0.10f,
                                                            ),
                                                        ),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    HacIcon(
                                                        glyph = HacGlyph.Close,
                                                        size = 9.dp,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (bypassedSelectedPackages.isNotEmpty() && onRemoveFromPerAppBypass != null) {
                                PrismHairlineDivider(startIndent = 16.dp, endIndent = 16.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = strings.ruleAppBypassWarning,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.12f),
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .prismPressable(scaleDown = 0.95f) {
                                                HacHaptics.actionConfirm(view)
                                                onRemoveFromPerAppBypass(bypassedSelectedPackages)
                                            },
                                    ) {
                                        Text(
                                            text = strings.ruleRemoveFromBypass,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = primary,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "rulesets") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Rule Sets" else "规则集")
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = strings.ruleSetsManagerTitle,
                                valueText = ruleSetSummary(),
                                onClick = { ruleSetPickerOpen = true },
                            )
                            PrismHairlineDivider()
                            Column(modifier = Modifier.padding(16.dp)) {
                                PrismTextField(
                                    value = ruleSets,
                                    onValueChange = { ruleSets = it },
                                    placeholder = "geosite-cn, geoip-cn",
                                    label = strings.ruleSetsLabel,
                                )
                            }
                        }
                    }
                }

                item(key = "domains") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Domain Match" else "域名匹配")
                        FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                            PrismTextField(
                                value = domainSuffixes,
                                onValueChange = { domainSuffixes = it },
                                placeholder = "example.com, cn",
                                label = strings.domainSuffixesLabel,
                            )
                            Spacer(Modifier.height(10.dp))
                            PrismTextField(
                                value = domains,
                                onValueChange = { domains = it },
                                placeholder = "api.example.com",
                                label = strings.exactDomainsLabel,
                            )
                            Spacer(Modifier.height(10.dp))
                            PrismTextField(
                                value = domainKeywords,
                                onValueChange = { domainKeywords = it },
                                placeholder = "openai, google",
                                label = strings.domainKeywordsLabel,
                            )
                        }
                    }
                }

                item(key = "ip_port") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "IP & Port" else "IP 与端口")
                        FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                            PrismTextField(
                                value = ipCidrs,
                                onValueChange = { ipCidrs = it },
                                placeholder = "192.168.0.0/16, 1.1.1.1/32",
                                label = strings.ipCidrsLabel,
                            )
                            Spacer(Modifier.height(10.dp))
                            PrismTextField(
                                value = ports,
                                onValueChange = { ports = it },
                                placeholder = "80, 443",
                                label = strings.portsLabel,
                            )
                        }
                    }
                }

                item(key = "state") {
                    PrismGroupedCard {
                        PrismSwitchRow(
                            title = if (isEnglish) "Enable Rule" else "启用此规则",
                            checked = enabled,
                            onCheckedChange = { enabled = it },
                        )
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = if (initial.id == 0L) strings.newRoutingRule else strings.editRoutingRule,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Check,
                    contentDescription = strings.save,
                    tint = primary,
                    onClick = ::submit,
                )
            },
        )
    }

    if (ruleSetPickerOpen) {
        PrismDialog(
            title = strings.ruleSetsManagerTitle,
            onDismiss = { ruleSetPickerOpen = false },
            onConfirm = { ruleSetPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                availableRuleSetTags.forEach { tag ->
                    val on = tag in selectedTagSet
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (on) {
                            primary.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f)
                        } else {
                            surfaces.block
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .prismPressable(scaleDown = 0.98f) {
                                HacHaptics.tabTick(view)
                                val next = if (on) {
                                    SingBoxConfigBuilder.splitTokens(ruleSets).filterNot { it == tag }
                                } else {
                                    SingBoxConfigBuilder.splitTokens(ruleSets) + tag
                                }
                                ruleSets = next.joinToString(", ")
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (on) primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (on) {
                                HacIcon(glyph = HacGlyph.Check, size = 16.dp, tint = primary)
                            }
                        }
                    }
                }
            }
        }
    }

    if (appPickerOpen) {
        var appQuery by remember { mutableStateOf("") }
        var showSystemApps by remember { mutableStateOf(false) }
        val filteredApps = remember(installedApps, appQuery, showSystemApps, selectedPackageSet) {
            val q = appQuery.trim().lowercase()
            installedApps
                .filter { app ->
                    (showSystemApps || !app.isSystem || app.packageName in selectedPackageSet) &&
                        (q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q))
                }
                .sortedWith(
                    compareByDescending<InstalledAppItem> { it.packageName in selectedPackageSet }
                        .thenBy { it.label.lowercase() },
                )
        }
        PrismDialog(
            title = strings.ruleSelectApps,
            onDismiss = { appPickerOpen = false },
            onConfirm = { appPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrismSearchBar(
                    value = appQuery,
                    onValueChange = { appQuery = it },
                    placeholder = strings.searchAppsPlaceholder,
                    tonal = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (selectedPackageList.isEmpty()) {
                            strings.ruleNoAppsSelected
                        } else {
                            strings.ruleSelectedAppsCount(selectedPackageList.size)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val sysBorder = when {
                        showSystemApps -> primary.copy(alpha = if (surfaces.isDark) 0.50f else 0.38f)
                        surfaces.isDark -> Color.White.copy(alpha = 0.14f)
                        else -> Color.Black.copy(alpha = 0.10f)
                    }
                    val refreshBorder = if (surfaces.isDark) {
                        Color.White.copy(alpha = 0.14f)
                    } else {
                        Color.Black.copy(alpha = 0.10f)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (showSystemApps) {
                                primary.copy(alpha = if (surfaces.isDark) 0.22f else 0.11f)
                            } else {
                                surfaces.block
                            },
                            modifier = Modifier
                                .clip(CircleShape)
                                .border(0.9.dp, sysBorder, CircleShape)
                                .prismPressable(scaleDown = 0.94f) { showSystemApps = !showSystemApps },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 8.dp, end = 11.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(13.dp)
                                        .clip(CircleShape)
                                        .background(if (showSystemApps) primary else Color.Transparent)
                                        .border(
                                            width = 1.2.dp,
                                            color = if (showSystemApps) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                            shape = CircleShape,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (showSystemApps) {
                                        HacIcon(
                                            glyph = HacGlyph.Check,
                                            size = 8.5.dp,
                                            tint = MaterialTheme.colorScheme.onPrimary,
                                        )
                                    }
                                }
                                Text(
                                    text = strings.showSystemApps,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (showSystemApps) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (showSystemApps) primary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        Surface(
                            shape = CircleShape,
                            color = surfaces.block,
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .border(0.9.dp, refreshBorder, CircleShape)
                                .prismPressable(enabled = !appsRefreshing, scaleDown = 0.92f) {
                                    HacHaptics.tabTick(view)
                                    pickerRefreshRequest = AppListRefreshRequest(
                                        seq = pickerRefreshRequest.seq + 1,
                                        forceFullRelabel = true,
                                    )
                                },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (appsRefreshing) {
                                    CircularProgressIndicator(
                                        strokeWidth = 1.8.dp,
                                        modifier = Modifier.size(12.dp),
                                    )
                                } else {
                                    HacIcon(
                                        glyph = HacGlyph.Sync,
                                        size = 13.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                if (appsPermissionDenied && !appsLoading) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = surfaces.block,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = strings.appListPermTitle,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = strings.appListPermDesc,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (canRequestRuntimeAppListPerm) {
                                    Surface(
                                        shape = RoundedCornerShape(11.dp),
                                        color = surfaces.card,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(36.dp)
                                            .clip(RoundedCornerShape(11.dp))
                                            .prismPressable { requestAppListPermissionInPicker() },
                                    ) {
                                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                                            Text(
                                                text = strings.appListPermRequestBtn,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(11.dp),
                                    color = primary,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .prismPressable {
                                            pendingSettingsReturn = true
                                            InstalledAppsPermission.openAppPermissionSettings(context)
                                        },
                                ) {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                                        Text(
                                            text = strings.appListPermSettingsBtn,
                                            style = MaterialTheme.typography.labelMedium,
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
                if ((appsLoading && installedApps.isEmpty()) || (appsRefreshing && filteredApps.isEmpty())) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.5.dp, modifier = Modifier.size(26.dp))
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 340.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filteredApps, key = { it.packageName }) { app ->
                            val selected = app.packageName in selectedPackageSet
                            var iconBmp by remember(app.packageName, app.lastUpdateTime) {
                                mutableStateOf<ImageBitmap?>(InstalledAppsCache.icons.get(app.packageName))
                            }
                            LaunchedEffect(app.packageName, app.lastUpdateTime) {
                                val cached = InstalledAppsCache.icons.get(app.packageName)
                                iconBmp = cached ?: InstalledAppsCache.loadIcon(context, app.packageName)
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) {
                                    primary.copy(alpha = if (surfaces.isDark) 0.20f else 0.11f)
                                } else {
                                    surfaces.block
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .prismPressable(scaleDown = 0.98f) {
                                        HacHaptics.tabTick(view)
                                        val next = if (selected) {
                                            selectedPackageList.filterNot { it == app.packageName }
                                        } else {
                                            selectedPackageList + app.packageName
                                        }
                                        packages = next.joinToString(", ")
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(surfaces.card),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val bmp = iconBmp
                                        if (bmp != null) {
                                            Image(
                                                bitmap = bmp,
                                                contentDescription = null,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            HacIcon(
                                                glyph = HacGlyph.Apps,
                                                size = 16.dp,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (selected) {
                                        HacIcon(glyph = HacGlyph.Check, size = 16.dp, tint = primary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
