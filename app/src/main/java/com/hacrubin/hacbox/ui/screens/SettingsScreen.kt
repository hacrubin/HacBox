package com.hacrubin.hacbox.ui.screens

import android.os.Build
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.service.BatteryOptimizationHelper
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.data.model.ThemeMode
import com.hacrubin.hacbox.data.repo.isAppUpdateAvailable
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismMotion
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.HacBoxPalettes
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

/**
 * Mirrors FlClash v0.9.5 settings & theme view design:
 * - Visual mini-screen ThemeMode cards (Light / Dark / System split preview)
 * - FlClash `_ColorSwatches` card with 32dp dots, animated 2.5dp standoff outer ring, spring check,
 *   and integrated System Dynamic swatch (no redundant switch)
 * - Instant UI setting updates (never restarts active VPN tunnel) vs core tunnel setting reloads
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    coreVersion: String,
    onUpdateUiSettings: ((AppSettings) -> AppSettings) -> Unit,
    onUpdateCoreSettings: ((AppSettings) -> AppSettings) -> Unit,
    onSaveAndAwaitCoreSettings: suspend (
        com.hacrubin.hacbox.data.model.ControllerExpectation?,
        (AppSettings) -> AppSettings,
    ) -> com.hacrubin.hacbox.data.model.ControllerApplyOutcome = { _, transform ->
        onUpdateCoreSettings(transform)
        com.hacrubin.hacbox.data.model.ControllerApplyOutcome.SAVED_STOPPED
    },
    onSetPolicyGroupsEnabled: (Boolean) -> Unit = {},
    onOpenTunSettings: () -> Unit = {},
    onOpenUpdates: () -> Unit = {},
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val updateSnapshot by (context.applicationContext as HacBoxApp).updates.state.collectAsStateWithLifecycle()

    val batteryOptSupported = remember { BatteryOptimizationHelper.isSupported() }
    var batteryOptIgnored by remember {
        mutableStateOf(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }
    val batteryOptLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        batteryOptIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
    }
    DisposableEffect(lifecycleOwner, context, batteryOptSupported) {
        if (!batteryOptSupported) {
            onDispose {}
        } else {
            val refresh = {
                batteryOptIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
            }
            val lifecycleObserver = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    refresh()
                }
            }
            lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
            val disposeSystemObservers = BatteryOptimizationHelper.observeChanges(context, refresh)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
                disposeSystemObservers()
            }
        }
    }

    var langMenuOpen by remember { mutableStateOf(false) }
    var proxyArchMenuOpen by remember { mutableStateOf(false) }
    var serviceModeMenuOpen by remember { mutableStateOf(false) }
    val isEnglish = isEnglishLanguage(settings.language)
    var ipv6MenuOpen by remember { mutableStateOf(false) }
    var ruleSourceMenuOpen by remember { mutableStateOf(false) }
    var remoteStrategyMenuOpen by remember { mutableStateOf(false) }
    var directStrategyMenuOpen by remember { mutableStateOf(false) }
    var serverStrategyMenuOpen by remember { mutableStateOf(false) }

    var textDialogTitle by remember { mutableStateOf<String?>(null) }
    var textDialogPlaceholder by remember { mutableStateOf("") }
    var textDialogValue by remember { mutableStateOf("") }
    var textDialogApply by remember { mutableStateOf<((String) -> Unit)?>(null) }

    fun openTextEditor(
        title: String,
        initial: String,
        placeholder: String = title,
        onApply: (String) -> Unit,
    ) {
        textDialogTitle = title
        textDialogPlaceholder = placeholder
        textDialogValue = initial
        textDialogApply = onApply
    }

    val systemSwatchColor = remember(surfaces.isDark) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (surfaces.isDark) dynamicDarkColorScheme(context).primary
            else dynamicLightColorScheme(context).primary
        } else {
            HacBoxPalettes.first().primaryLight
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
            // LazyColumn composes only visible setting sections on Frame 0 so push/pop transitions
            // stay locked at 120fps without composing all 35+ controls eagerly.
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
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
            // 1. Appearance & Theme Mode (FlClash mini-screen cards)
            item(key = "appearance") {
                Column {
                    PrismGroupLabel(strings.appearanceSection)
                    FlCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                        contentPadding = PaddingValues(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ThemeModePreviewTile(
                                mode = ThemeMode.LIGHT,
                                label = strings.themeLight,
                                selected = settings.themeMode == ThemeMode.LIGHT,
                                accentColor = MaterialTheme.colorScheme.primary,
                                pureBlack = settings.pureBlackDark,
                                onClick = { onUpdateUiSettings { it.copy(themeMode = ThemeMode.LIGHT) } },
                                modifier = Modifier.weight(1f),
                            )
                            ThemeModePreviewTile(
                                mode = ThemeMode.DARK,
                                label = strings.themeDark,
                                selected = settings.themeMode == ThemeMode.DARK,
                                accentColor = MaterialTheme.colorScheme.primary,
                                pureBlack = settings.pureBlackDark,
                                onClick = { onUpdateUiSettings { it.copy(themeMode = ThemeMode.DARK) } },
                                modifier = Modifier.weight(1f),
                            )
                            ThemeModePreviewTile(
                                mode = ThemeMode.SYSTEM,
                                label = strings.themeSystem,
                                selected = settings.themeMode == ThemeMode.SYSTEM,
                                accentColor = MaterialTheme.colorScheme.primary,
                                pureBlack = settings.pureBlackDark,
                                onClick = { onUpdateUiSettings { it.copy(themeMode = ThemeMode.SYSTEM) } },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // 2. FlClash _ColorSwatches Card (standoff ring + spring check + integrated System swatch)
            item(key = "accent_and_ui") {
                Column {
                    val activeColorLabel = if (settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        strings.followSystemColor
                    } else {
                        val idx = settings.seedColorIndex.coerceIn(0, HacBoxPalettes.lastIndex)
                        strings.accentColorNames.getOrElse(idx) { HacBoxPalettes[idx].name }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 6.dp, top = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.themeAccentLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = activeColorLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    FlCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                    ) {
                        // Build unified swatch list: [System (Android 12+), 8 FlClash palettes]
                        val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        val swatchItems = remember(supportsDynamic) {
                            buildList<Int?> {
                                if (supportsDynamic) add(null)
                                HacBoxPalettes.indices.forEach { add(it) }
                            }
                        }
                        val columns = if (supportsDynamic) 5 else 4
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            swatchItems.chunked(columns).forEach { rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    rowItems.forEach { idx ->
                                        val isSystem = idx == null
                                        val selected = if (isSystem) {
                                            settings.dynamicColor
                                        } else {
                                            !settings.dynamicColor && settings.seedColorIndex == idx
                                        }
                                        val dotColor = if (isSystem) {
                                            systemSwatchColor
                                        } else {
                                            val p = HacBoxPalettes[idx!!]
                                            if (surfaces.isDark) p.primaryDark else p.primaryLight
                                        }
                                        Box(
                                            modifier = Modifier.weight(1f),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            FlClashColorSwatch(
                                                color = dotColor,
                                                isSystemBadge = isSystem,
                                                selected = selected,
                                                onClick = {
                                                    if (isSystem) {
                                                        onUpdateUiSettings { it.copy(dynamicColor = true) }
                                                    } else {
                                                        onUpdateUiSettings {
                                                            it.copy(dynamicColor = false, seedColorIndex = idx!!)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    repeat(columns - rowItems.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    PrismGroupedCard {
                        PrismSwitchRow(
                            title = strings.pureBlackTitle,
                            checked = settings.pureBlackDark,
                            onCheckedChange = { v -> onUpdateUiSettings { it.copy(pureBlackDark = v) } },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.navBarHapticsTitle,
                            checked = settings.navBarHapticsEnabled,
                            onCheckedChange = { v -> onUpdateUiSettings { it.copy(navBarHapticsEnabled = v) } },
                        )
                        PrismHairlineDivider()
                        Box {
                            PrismSettingRow(
                                title = strings.languageLabel,
                                valueText = strings.languageOptionLabel(settings.language),
                                onClick = { langMenuOpen = true },
                            )
                            if (langMenuOpen) {
                                PrismPopoverMenu(
                                    expanded = true,
                                    onDismissRequest = { langMenuOpen = false },
                                    offset = IntOffset(-16, 124),
                                    actions = AppLanguage.entries.map { lang ->
                                        PrismMenuAction(
                                            title = strings.languageOptionLabel(lang),
                                            selected = settings.language == lang,
                                            onClick = { onUpdateUiSettings { it.copy(language = lang) } },
                                        )
                                    },
                                )
                            }
                        }
                        if (batteryOptSupported) {
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = strings.ignoreBatteryOptimizationTitle,
                                subtitle = strings.ignoreBatteryOptimizationSub,
                                valueText = if (batteryOptIgnored) {
                                    strings.batteryOptimizationEnabled
                                } else {
                                    strings.batteryOptimizationDisabled
                                },
                                onClick = {
                                    val launched = BatteryOptimizationHelper.launchSettings(
                                        context = context,
                                        launcher = batteryOptLauncher,
                                        currentlyIgnored = batteryOptIgnored,
                                    )
                                    if (!launched) {
                                        Toast.makeText(context, strings.batterySettingsUnavailable, Toast.LENGTH_LONG).show()
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // 3. Inbound Settings (NekoBox-aligned: Service Mode, TUN Stack/MTU/StrictRoute, Mixed Port, Append HTTP Proxy, Allow LAN)
            item(key = "inbound") {
                Column {
                    PrismGroupLabel(strings.inboundSection)
                    PrismGroupedCard {
                        PrismDropdownRow(
                            title = if (isEnglish) "Proxy Mode" else "代理模式",
                            valueText = if (settings.policyGroupsEnabled) {
                                if (isEnglish) "Policy Groups" else "策略组模式"
                            } else {
                                if (isEnglish) "Nodes" else "节点模式"
                            },
                            expanded = proxyArchMenuOpen,
                            onExpandedChange = { proxyArchMenuOpen = it },
                            actions = {
                                listOf(
                                    false to (if (isEnglish) "Nodes" else "节点模式"),
                                    true to (if (isEnglish) "Policy Groups" else "策略组模式"),
                                ).map { (enabled, label) ->
                                    PrismMenuAction(
                                        title = label,
                                        selected = settings.policyGroupsEnabled == enabled,
                                        onClick = { onSetPolicyGroupsEnabled(enabled) },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.serviceModeLabelTitle,
                            valueText = strings.serviceModeLabel(settings.serviceMode),
                            expanded = serviceModeMenuOpen,
                            onExpandedChange = { serviceModeMenuOpen = it },
                            actions = {
                                ServiceMode.entries.map { m ->
                                    PrismMenuAction(
                                        title = strings.serviceModeLabel(m),
                                        selected = settings.serviceMode == m,
                                        onClick = { onUpdateCoreSettings { it.copy(serviceMode = m) } },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.tunSettingsTitle,
                            valueText = "${settings.tunStack}  ${settings.tunMtu}",
                            onClick = onOpenTunSettings,
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.mixedProxyPort,
                            valueText = "${settings.mixedPort}",
                            onClick = {
                                openTextEditor(strings.mixedProxyPort, settings.mixedPort.toString()) { raw ->
                                    raw.toIntOrNull()?.coerceIn(1024, 65535)?.let { port ->
                                        val conflict = settings.externalController.usesPort(port) ||
                                            com.hacrubin.hacbox.data.model.ExternalControllerSettings.effectiveSettingsConflictError(
                                                mcpPort = settings.remoteMcp.loopbackPort,
                                                overrideJson = settings.overrideJson,
                                                policyGroupsEnabled = settings.policyGroupsEnabled,
                                                mixedPort = port,
                                                allowLan = settings.allowLan,
                                                external = settings.externalController,
                                            ) != null
                                        if (conflict) {
                                            Toast.makeText(context, strings.controllerConflict, Toast.LENGTH_SHORT).show()
                                        } else {
                                            onUpdateCoreSettings { it.copy(mixedPort = port) }
                                        }
                                    }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.appendHttpProxyTitle,
                            checked = settings.appendHttpProxy,
                            onCheckedChange = { v -> onUpdateCoreSettings { it.copy(appendHttpProxy = v) } },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.allowLanTitle,
                            checked = settings.allowLan,
                            onCheckedChange = { v ->
                                val conflict = v &&
                                    com.hacrubin.hacbox.data.model.ExternalControllerSettings.effectiveSettingsConflictError(
                                        mcpPort = settings.remoteMcp.loopbackPort,
                                        overrideJson = settings.overrideJson,
                                        policyGroupsEnabled = settings.policyGroupsEnabled,
                                        mixedPort = settings.mixedPort,
                                        allowLan = true,
                                        external = settings.externalController,
                                    ) != null
                                if (conflict) {
                                    Toast.makeText(context, strings.controllerConflict, Toast.LENGTH_SHORT).show()
                                } else {
                                    onUpdateCoreSettings { it.copy(allowLan = v) }
                                }
                            },
                        )
                    }
                }
            }

            // 4. Route Settings (NekoBox-aligned: Sniff, Resolve Destination, IPv6 Mode, Rule-Set Source)
            item(key = "route") {
                Column {
                    PrismGroupLabel(strings.routeSection)
                    PrismGroupedCard {
                        PrismSwitchRow(
                            title = strings.trafficSniffTitle,
                            checked = settings.sniffEnabled,
                            onCheckedChange = { v -> onUpdateCoreSettings { it.copy(sniffEnabled = v) } },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.resolveDestinationTitle,
                            checked = settings.resolveDestination,
                            onCheckedChange = { v -> onUpdateCoreSettings { it.copy(resolveDestination = v) } },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.ipv6ModeLabel,
                            valueText = strings.ipv6ModeOptionLabel(settings.ipv6Mode),
                            expanded = ipv6MenuOpen,
                            onExpandedChange = { ipv6MenuOpen = it },
                            actions = {
                                Ipv6Mode.entries.map { mode ->
                                    PrismMenuAction(
                                        title = strings.ipv6ModeOptionLabel(mode),
                                        selected = settings.ipv6Mode == mode,
                                        onClick = {
                                            onUpdateCoreSettings { cur ->
                                                cur.copy(
                                                    ipv6Mode = mode,
                                                    tunIpv6Enabled = if (mode == Ipv6Mode.ONLY) true else cur.tunIpv6Enabled,
                                                )
                                            }
                                        },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.ruleSetSourceLabel,
                            valueText = strings.ruleSetSourceOptionLabel(settings.ruleSetSource),
                            expanded = ruleSourceMenuOpen,
                            onExpandedChange = { ruleSourceMenuOpen = it },
                            actions = {
                                RuleSetSource.entries.map { src ->
                                    PrismMenuAction(
                                        title = strings.ruleSetSourceOptionLabel(src),
                                        selected = settings.ruleSetSource == src,
                                        onClick = { onUpdateUiSettings { it.copy(ruleSetSource = src) } },
                                    )
                                }
                            },
                        )
                    }
                }
            }

            // 5. DNS Settings (NekoBox-aligned: Remote DNS & Strategy, Direct DNS & Strategy, Server Domain Strategy, DNS Routing, FakeDNS)
            item(key = "dns") {
                Column {
                    PrismGroupLabel(strings.dnsSection)
                    PrismGroupedCard {
                        PrismSettingRow(
                            title = strings.remoteDnsLabel,
                            valueText = settings.remoteDns,
                            onClick = {
                                openTextEditor(strings.remoteDnsLabel, settings.remoteDns) { v ->
                                    if (v.isNotBlank()) onUpdateCoreSettings { it.copy(remoteDns = v.trim()) }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.remoteDnsStrategyLabel,
                            valueText = strings.domainStrategyLabel(settings.remoteDnsStrategy),
                            expanded = remoteStrategyMenuOpen,
                            onExpandedChange = { remoteStrategyMenuOpen = it },
                            actions = {
                                DomainStrategyOption.entries.map { opt ->
                                    PrismMenuAction(
                                        title = strings.domainStrategyLabel(opt),
                                        selected = settings.remoteDnsStrategy == opt,
                                        onClick = { onUpdateCoreSettings { it.copy(remoteDnsStrategy = opt) } },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.directDnsLabel,
                            valueText = settings.directDns,
                            onClick = {
                                openTextEditor(strings.directDnsLabel, settings.directDns) { v ->
                                    if (v.isNotBlank()) onUpdateCoreSettings { it.copy(directDns = v.trim()) }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.directDnsStrategyLabel,
                            valueText = strings.domainStrategyLabel(settings.directDnsStrategy),
                            expanded = directStrategyMenuOpen,
                            onExpandedChange = { directStrategyMenuOpen = it },
                            actions = {
                                DomainStrategyOption.entries.map { opt ->
                                    PrismMenuAction(
                                        title = strings.domainStrategyLabel(opt),
                                        selected = settings.directDnsStrategy == opt,
                                        onClick = { onUpdateCoreSettings { it.copy(directDnsStrategy = opt) } },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.localDnsSuffixesLabel,
                            valueText = settings.localDnsDomainSuffixes.trim().ifEmpty { strings.localDnsSuffixesNotSet },
                            onClick = {
                                openTextEditor(
                                    title = strings.localDnsSuffixesLabel,
                                    initial = settings.localDnsDomainSuffixes,
                                    placeholder = strings.localDnsSuffixesPlaceholder,
                                ) { v ->
                                    onUpdateCoreSettings { it.copy(localDnsDomainSuffixes = v.trim()) }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismDropdownRow(
                            title = strings.serverDomainStrategyLabel,
                            valueText = strings.domainStrategyLabel(settings.serverDomainStrategy),
                            expanded = serverStrategyMenuOpen,
                            onExpandedChange = { serverStrategyMenuOpen = it },
                            actions = {
                                DomainStrategyOption.entries.map { opt ->
                                    PrismMenuAction(
                                        title = strings.domainStrategyLabel(opt),
                                        selected = settings.serverDomainStrategy == opt,
                                        onClick = { onUpdateCoreSettings { it.copy(serverDomainStrategy = opt) } },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.enableDnsRoutingTitle,
                            checked = settings.enableDnsRouting,
                            onCheckedChange = { v -> onUpdateCoreSettings { it.copy(enableDnsRouting = v) } },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.enableFakeDnsTitle,
                            checked = settings.enableFakeDns,
                            onCheckedChange = { v -> onUpdateCoreSettings { it.copy(enableFakeDns = v) } },
                        )
                    }
                }
            }

            // 6. URL Test Settings
            item(key = "url_test") {
                Column {
                    PrismGroupLabel(strings.urlTestSection)
                    PrismGroupedCard {
                        PrismSettingRow(
                            title = strings.urlTestEndpointLabel,
                            valueText = settings.urlTestUrl,
                            onClick = {
                                openTextEditor(strings.urlTestEndpointLabel, settings.urlTestUrl) { v ->
                                    if (v.isNotBlank()) onUpdateUiSettings { it.copy(urlTestUrl = v.trim()) }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.testConcurrencyLabel,
                            valueText = strings.workersSuffix(settings.urlTestConcurrency),
                            onClick = {
                                openTextEditor(strings.testConcurrencyLabel, settings.urlTestConcurrency.toString()) { v ->
                                    v.toIntOrNull()?.coerceIn(1, 64)?.let { c ->
                                        onUpdateUiSettings { it.copy(urlTestConcurrency = c) }
                                    }
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.proxyFloatingTestFabTitle,
                            checked = settings.proxyFloatingTestFab,
                            onCheckedChange = { v -> onUpdateUiSettings { it.copy(proxyFloatingTestFab = v) } },
                        )
                    }
                }
            }

            // 7. External Control
            item(key = "externalControl") {
                ExternalControllerRows(
                    settings = settings,
                    onUpdate = onUpdateCoreSettings,
                    onSaveAndAwaitReload = onSaveAndAwaitCoreSettings,
                )
            }

            // 8. About & Updates
            item(key = "about") {
                Column {
                    PrismGroupLabel(strings.aboutSection)
                    PrismGroupedCard {
                        PrismSettingRow(
                            title = "HacBox",
                            valueText = "v${BuildConfig.VERSION_NAME}",
                            showChevron = false,
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.coreRuntimeTitle,
                            valueText = coreVersion.substringBefore(" ("),
                            showChevron = false,
                        )
                        PrismHairlineDivider()
                        val updateStatusText = when {
                            isAppUpdateAvailable(
                                updateSnapshot.result?.app,
                                BuildConfig.VERSION_NAME,
                                BuildConfig.VERSION_CODE,
                            ) -> strings.newVersionAvailable(updateSnapshot.result!!.app!!.latestVersion)
                            updateSnapshot.checkedAt > 0L -> strings.upToDateTitle
                            else -> strings.checkUpdatesShort
                        }
                        PrismSettingRow(
                            title = strings.updateCenterTitle,
                            valueText = updateStatusText,
                            onClick = onOpenUpdates,
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.autoCheckUpdateTitle,
                            checked = settings.autoCheckUpdate,
                            onCheckedChange = { v -> onUpdateUiSettings { it.copy(autoCheckUpdate = v) } },
                        )
                    }
                }
            }
        }
        }

        PrismSecondaryHeader(
            title = strings.settingsTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    textDialogTitle?.let { title ->
        PrismDialog(
            title = title,
            onDismiss = { textDialogTitle = null },
            confirmText = strings.save,
            cancelText = strings.cancel,
            onConfirm = {
                textDialogApply?.invoke(textDialogValue)
                textDialogTitle = null
            },
        ) {
            PrismTextField(
                value = textDialogValue,
                onValueChange = { textDialogValue = it },
                placeholder = textDialogPlaceholder.ifBlank { title },
            )
            Spacer(Modifier.height(2.dp))
        }
    }
}

/**
 * Miniature FlClash-inspired Theme Mode preview tile (Light / Dark / Split System).
 */
@Composable
private fun ThemeModePreviewTile(
    mode: ThemeMode,
    label: String,
    selected: Boolean,
    accentColor: Color,
    pureBlack: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColorState = animateColorAsState(
        targetValue = if (selected) accentColor else Color.Transparent,
        animationSpec = tween(200),
        label = "themeTileBorder",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(200),
        label = "themeTileLabel",
    )

    Column(
        modifier = modifier.prismPressable(scaleDown = 0.95f, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(14.dp))
                .drawWithContent {
                    drawContent()
                    val strokeColor = borderColorState.value
                    if (strokeColor.alpha > 0.01f) {
                        val strokePx = 2.dp.toPx()
                        val half = strokePx / 2f
                        val radius = (14.dp.toPx() - half).coerceAtLeast(0f)
                        drawRoundRect(
                            color = strokeColor,
                            topLeft = Offset(half, half),
                            size = Size(size.width - strokePx, size.height - strokePx),
                            cornerRadius = CornerRadius(radius, radius),
                            style = Stroke(width = strokePx),
                        )
                    }
                },
        ) {
            when (mode) {
                ThemeMode.LIGHT -> drawMiniScreenHalf(
                    left = 0f,
                    width = size.width,
                    isDark = false,
                    pureBlack = false,
                    accentColor = accentColor,
                )
                ThemeMode.DARK -> drawMiniScreenHalf(
                    left = 0f,
                    width = size.width,
                    isDark = true,
                    pureBlack = pureBlack,
                    accentColor = accentColor,
                )
                ThemeMode.SYSTEM -> {
                    val half = size.width * 0.5f
                    drawMiniScreenHalf(left = 0f, width = half, isDark = false, pureBlack = false, accentColor = accentColor)
                    drawMiniScreenHalf(left = half, width = size.width - half, isDark = true, pureBlack = pureBlack, accentColor = accentColor)
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun DrawScope.drawMiniScreenHalf(
    left: Float,
    width: Float,
    isDark: Boolean,
    pureBlack: Boolean,
    accentColor: Color,
) {
    val bg = when {
        !isDark -> Color(0xFFE5E7EE)
        pureBlack -> Color.Black
        else -> Color(0xFF0A0A0B)
    }
    val card = when {
        !isDark -> Color.White
        pureBlack -> Color(0xFF1A1A1A)
        else -> Color(0xFF1C1C1E)
    }
    drawRect(color = bg, topLeft = Offset(left, 0f), size = Size(width, size.height))
    val pad = 7.dp.toPx()
    val innerW = (width - pad * 2f).coerceAtLeast(0f)
    if (innerW <= 1f) return

    val topCardH = 15.dp.toPx()
    val r5 = CornerRadius(5.dp.toPx(), 5.dp.toPx())
    drawRoundRect(color = card, topLeft = Offset(left + pad, pad), size = Size(innerW, topCardH), cornerRadius = r5)

    val dotRadius = 4.dp.toPx()
    drawCircle(
        color = accentColor,
        radius = dotRadius,
        center = Offset(left + pad + innerW - 4.dp.toPx() - dotRadius, pad + topCardH * 0.5f),
    )

    val subH = 9.dp.toPx()
    val subTop = pad + topCardH + 4.dp.toPx()
    val r4 = CornerRadius(4.dp.toPx(), 4.dp.toPx())
    drawRoundRect(color = card, topLeft = Offset(left + pad, subTop), size = Size(innerW * 0.75f, subH), cornerRadius = r4)

    val dockH = 11.dp.toPx()
    val dockTop = size.height - pad - dockH
    val dockR = CornerRadius(dockH * 0.5f, dockH * 0.5f)
    drawRoundRect(color = card, topLeft = Offset(left + pad, dockTop), size = Size(innerW, dockH), cornerRadius = dockR)

    val pillPad = 2.dp.toPx()
    val pillH = (dockH - pillPad * 2f).coerceAtLeast(0f)
    val pillW = ((innerW - pillPad * 2f) * 0.35f).coerceAtLeast(0f)
    drawRoundRect(
        color = accentColor.copy(alpha = 0.28f),
        topLeft = Offset(left + pad + pillPad, dockTop + pillPad),
        size = Size(pillW, pillH),
        cornerRadius = CornerRadius(pillH * 0.5f, pillH * 0.5f),
    )
}

/**
 * Faithful Compose recreation of FlClash `_ColorSwatch`:
 * 44dp touch cell, 32dp solid dot, animated 2.4dp standoff outer ring, spring pop-in checkmark,
 * and optional subtle system badge for Material You dynamic color.
 * Ring and dot draw in a single `drawBehind` pass so scrolling back to top incurs minimal layout work.
 */
@Composable
private fun FlClashColorSwatch(
    color: Color,
    isSystemBadge: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val selectionProgressState = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = PrismMotion.DialogSpring,
        label = "swatchSelection",
    )
    val checkTint = if (color.luminance() > 0.52f) Color(0xFF1C1C1E) else Color.White

    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .prismPressable(scaleDown = 0.88f, onClick = onClick)
            .drawBehind {
                val progress = selectionProgressState.value.coerceIn(0f, 1f)
                if (progress > 0.01f) {
                    val strokePx = 2.4.dp.toPx()
                    drawCircle(
                        color = color.copy(alpha = progress),
                        radius = (size.minDimension - strokePx) * 0.5f,
                        style = Stroke(width = strokePx),
                    )
                }
                drawCircle(
                    color = color,
                    radius = 16.dp.toPx(),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        HacIcon(
            glyph = HacGlyph.Check,
            size = 16.dp,
            tint = checkTint,
            modifier = Modifier.graphicsLayer {
                val s = selectionProgressState.value.coerceAtLeast(0f)
                alpha = s.coerceIn(0f, 1f)
                scaleX = s
                scaleY = s
            },
        )
        if (isSystemBadge) {
            Surface(
                shape = CircleShape,
                color = surfaces.card,
                border = BorderStroke(1.2.dp, surfaces.card),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(18.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(surfaces.block),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "A",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}
