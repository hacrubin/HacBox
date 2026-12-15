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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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

/**
 * Full-page secondary Routing Rule editor mirroring [ProfileEditorScreen]:
 * PrismGroupedCard + PrismDropdownRow selectors, labeled PrismTextFields inside FlCard,
 * zero segmented tab clutter, and unified white-circle primary Check button.
 */
@Composable
fun RuleEditorScreen(
    initial: RoutingRuleEntity,
    settings: AppSettings,
    policyGroups: List<PolicyGroupDto>,
    profiles: List<ProxyProfileEntity>,
    onSave: (RoutingRuleEntity) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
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
                                    policyGroups.forEach { pg ->
                                        val ref = "pg:${pg.tag}"
                                        add(
                                            PrismMenuAction(
                                                title = stripLeadingGroupEmoji(pg.tag, stripEmojis),
                                                selected = outbound == ref || outbound == pg.tag,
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

                item(key = "rulesets") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Rule Sets" else "规则集")
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = if (isEnglish) "Bundled Rule Sets" else "内置规则集",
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
            title = if (isEnglish) "Bundled Rule Sets" else "内置规则集",
            onDismiss = { ruleSetPickerOpen = false },
            onConfirm = { ruleSetPickerOpen = false },
            actionMode = PrismDialogActionMode.HEADER_CHECK,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RuleSetManager.ALL_BUNDLED_TAGS.forEach { tag ->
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
}
