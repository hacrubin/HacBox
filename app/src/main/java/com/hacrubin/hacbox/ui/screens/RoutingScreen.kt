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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismBarIconButton
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDialogActionMode
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismPopoverMenu
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSwitch
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.StateFlow

@Composable
fun RoutingScreen(
    rulesFlow: StateFlow<List<RoutingRuleEntity>>,
    activeOriginGroupId: Long = 0L,
    profiles: List<com.hacrubin.hacbox.data.db.ProxyProfileEntity> = emptyList(),
    stripGroupEmojis: Boolean = true,
    policyGroupsEnabled: Boolean = false,
    isEnglish: Boolean = false,
    onToggleRule: (Long, Boolean) -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (RoutingRuleEntity) -> Unit,
    onDeleteRule: (RoutingRuleEntity) -> Unit,
    onOpenOverrides: () -> Unit = {},
    onUpdateRuleSets: () -> Unit,
    onResetDefaultRules: () -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val allRules by rulesFlow.collectAsStateWithLifecycle()
    val rules = remember(allRules, activeOriginGroupId) {
        if (activeOriginGroupId > 0L) {
            val owned = allRules.filter { it.originGroupId == activeOriginGroupId }
            if (owned.isNotEmpty()) owned else allRules.filter { it.originGroupId == 0L }
        } else {
            allRules.filter { it.originGroupId == 0L }
        }
    }
    val profileById = remember(profiles) { profiles.associateBy { it.id } }
    var menuExpanded by remember { mutableStateOf(false) }
    var pendingDeleteRule by remember { mutableStateOf<RoutingRuleEntity?>(null) }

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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            if (rules.isNotEmpty()) {
                item {
                    PrismGroupedCard {
                    rules.forEachIndexed { idx, rule ->
                        val actionColor = when (rule.outbound.lowercase()) {
                            "direct" -> if (surfaces.isDark) Color(0xFF38D160) else Color(0xFF1F9D45)
                            "block" -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
                            else -> MaterialTheme.colorScheme.primary
                        }
                        val actionText = when {
                            rule.outbound.equals("direct", ignoreCase = true) -> strings.outboundDirectLabel
                            rule.outbound.equals("block", ignoreCase = true) -> strings.outboundBlockLabel
                            rule.outbound.equals("proxy", ignoreCase = true) -> strings.outboundProxyLabel
                            rule.outbound.startsWith("pg:") -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(
                                rule.outbound.removePrefix("pg:"),
                                stripGroupEmojis,
                            )
                            rule.outbound.startsWith("node:") -> {
                                val pid = rule.outbound.removePrefix("node:").toLongOrNull()
                                pid?.let { profileById[it]?.name }
                                    ?.let { com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(it, stripGroupEmojis) }
                                    ?: "已失效节点"
                            }
                            else -> com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(rule.outbound, stripGroupEmojis)
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .prismRowClickable { onEditRule(rule) }
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = strings.presetRuleDisplayName(rule.name),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = actionColor.copy(alpha = 0.12f),
                                    ) {
                                        Text(
                                            text = actionText,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = actionColor,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                                val summary = buildList {
                                    if (rule.ruleSets.isNotBlank()) add("ruleset: ${rule.ruleSets}")
                                    if (rule.domainSuffixes.isNotBlank()) add("suffix: ${rule.domainSuffixes}")
                                    if (rule.domains.isNotBlank()) add("domain: ${rule.domains}")
                                    if (rule.domainKeywords.isNotBlank()) add("keyword: ${rule.domainKeywords}")
                                    if (rule.ipCidrs.isNotBlank()) add("cidr: ${rule.ipCidrs}")
                                    if (rule.ports.isNotBlank()) add("port: ${rule.ports}")
                                    if (rule.network.isNotBlank()) add("net: ${rule.network}")
                                    if (rule.packages.isNotBlank()) add("pkg: ${rule.packages}")
                                }.joinToString(", ")
                                if (summary.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = summary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Spacer(Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PrismBarIconButton(onClick = { pendingDeleteRule = rule }) {
                                    HacIcon(
                                        glyph = HacGlyph.Delete,
                                        size = 18.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                    )
                                }
                                PrismSwitch(
                                    checked = rule.enabled,
                                    onCheckedChange = { onToggleRule(rule.id, it) },
                                )
                            }
                        }

                        if (idx < rules.lastIndex) {
                            PrismHairlineDivider()
                        }
                    }
                }
                }
            }
        }
        }

        PrismSecondaryHeader(
            title = strings.routingRulesPageTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Add,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    onClick = onAddRule,
                )
                Box {
                    PrismTopIconButton(
                        glyph = HacGlyph.More,
                        contentDescription = null,
                        highlighted = menuExpanded,
                        onClick = { menuExpanded = true },
                    )
                    if (menuExpanded) {
                        PrismPopoverMenu(
                            expanded = true,
                            onDismissRequest = { menuExpanded = false },
                            offset = IntOffset(-8, 120),
                            minWidth = 172.dp,
                            maxWidth = 236.dp,
                            actions = buildList {
                                if (policyGroupsEnabled) {
                                    add(
                                        PrismMenuAction(
                                            title = if (isEnglish) "Overrides" else "配置覆写",
                                            glyph = HacGlyph.Tune,
                                            onClick = onOpenOverrides,
                                        ),
                                    )
                                }
                                add(
                                    PrismMenuAction(
                                        title = strings.updateRuleSets,
                                        glyph = HacGlyph.Sync,
                                        onClick = onUpdateRuleSets,
                                    ),
                                )
                                add(
                                    PrismMenuAction(
                                        title = strings.resetDefaultRules,
                                        glyph = HacGlyph.Route,
                                        onClick = onResetDefaultRules,
                                    ),
                                )
                            },
                        )
                    }
                }
            },
        )
    }

    pendingDeleteRule?.let { target ->
        PrismDialog(
            title = strings.deleteRuleConfirmTitle,
            onDismiss = { pendingDeleteRule = null },
            confirmText = strings.delete,
            cancelText = strings.cancel,
            actionMode = PrismDialogActionMode.FOOTER_CONFIRM,
            confirmDestructive = true,
            onConfirm = {
                onDeleteRule(target)
                pendingDeleteRule = null
            },
        ) {
            Text(
                text = strings.deleteRuleConfirmDesc(strings.presetRuleDisplayName(target.name)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
