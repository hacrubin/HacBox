package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.TunNetworkUtils
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismConfirmDialog
import com.hacrubin.hacbox.ui.components.PrismDialog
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
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

private enum class TunEditField {
    MTU,
    PRIVATE_CIDRS,
    INET4,
    INET6,
}

@Composable
fun TunSettingsScreen(
    settings: AppSettings,
    onUpdateCoreSettings: ((AppSettings) -> AppSettings) -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val hazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var stackMenuOpen by remember { mutableStateOf(false) }
    var editingField by remember { mutableStateOf<TunEditField?>(null) }
    var draftValue by remember { mutableStateOf("") }
    var draftError by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }

    val effectiveTunIpv6 = settings.tunIpv6Enabled && settings.ipv6Mode != Ipv6Mode.DISABLE
    val privateCidrsSummary = settings.bypassLanCidrs.trim().ifEmpty { strings.tunPrivateCidrsEmpty }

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
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 10.dp,
                    bottom = navBarBottom + 36.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 1. Core TUN parameters (Stack, MTU, TUN IPv6)
                item(key = "tun_basic") {
                    PrismGroupedCard {
                        PrismDropdownRow(
                            title = strings.tunStackLabel,
                            valueText = settings.tunStack,
                            expanded = stackMenuOpen,
                            onExpandedChange = { stackMenuOpen = it },
                            actions = {
                                listOf("gvisor", "system", "mixed").map { stack ->
                                    PrismMenuAction(
                                        title = stack,
                                        selected = settings.tunStack == stack,
                                        onClick = { onUpdateCoreSettings { it.copy(tunStack = stack) } },
                                    )
                                }
                            },
                        )
                        PrismHairlineDivider()
                        PrismSettingRow(
                            title = strings.tunMtuLabel,
                            valueText = "${settings.tunMtu}",
                            onClick = {
                                draftValue = settings.tunMtu.toString()
                                draftError = null
                                editingField = TunEditField.MTU
                            },
                        )
                        PrismHairlineDivider()
                        PrismSwitchRow(
                            title = strings.tunIpv6Title,
                            checked = effectiveTunIpv6,
                            onCheckedChange = { checked ->
                                onUpdateCoreSettings { cur ->
                                    if (checked) {
                                        val nextMode = if (cur.ipv6Mode == Ipv6Mode.DISABLE) {
                                            Ipv6Mode.ENABLE
                                        } else {
                                            cur.ipv6Mode
                                        }
                                        cur.copy(tunIpv6Enabled = true, ipv6Mode = nextMode)
                                    } else {
                                        val nextMode = if (cur.ipv6Mode == Ipv6Mode.ONLY) {
                                            Ipv6Mode.ENABLE
                                        } else {
                                            cur.ipv6Mode
                                        }
                                        cur.copy(tunIpv6Enabled = false, ipv6Mode = nextMode)
                                    }
                                }
                            },
                        )
                    }
                }

                // 2. TUN Routing (Bypass private subnets, custom private CIDRs, In-core bypass, Strict route, Allow bypass VPN)
                item(key = "tun_routing") {
                    Column {
                        PrismGroupLabel(strings.tunRoutingSection)
                        PrismGroupedCard {
                            PrismSwitchRow(
                                title = strings.tunBypassPrivateTitle,
                                checked = settings.bypassLan,
                                onCheckedChange = { checked ->
                                    onUpdateCoreSettings { it.copy(bypassLan = checked) }
                                },
                            )
                            if (settings.bypassLan) {
                                PrismHairlineDivider()
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .prismRowClickable {
                                            draftValue = settings.bypassLanCidrs
                                            draftError = null
                                            editingField = TunEditField.PRIVATE_CIDRS
                                        }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                ) {
                                    Text(
                                        text = strings.tunPrivateCidrsTitle,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = privateCidrsSummary,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.bypassLanInCoreTitle,
                                checked = settings.bypassLanInCore,
                                onCheckedChange = { checked ->
                                    onUpdateCoreSettings { it.copy(bypassLanInCore = checked) }
                                },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.strictRouteTitle,
                                checked = settings.strictRoute,
                                onCheckedChange = { checked ->
                                    onUpdateCoreSettings { it.copy(strictRoute = checked) }
                                },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = strings.tunAllowBypassVpnTitle,
                                checked = settings.allowBypassVpn,
                                onCheckedChange = { checked ->
                                    onUpdateCoreSettings { it.copy(allowBypassVpn = checked) }
                                },
                            )
                        }
                    }
                }

                // 3. TUN Addresses (IPv4 CIDR & IPv6 CIDR)
                item(key = "tun_addresses") {
                    Column {
                        PrismGroupLabel(strings.tunAddressSection)
                        PrismGroupedCard {
                            PrismSettingRow(
                                title = strings.tunInet4Title,
                                valueText = settings.tunInet4Address,
                                onClick = {
                                    draftValue = settings.tunInet4Address
                                    draftError = null
                                    editingField = TunEditField.INET4
                                },
                            )
                            PrismHairlineDivider()
                            PrismSettingRow(
                                title = strings.tunInet6Title,
                                valueText = settings.tunInet6Address,
                                onClick = {
                                    draftValue = settings.tunInet6Address
                                    draftError = null
                                    editingField = TunEditField.INET6
                                },
                            )
                        }
                    }
                }
            }
        }

        PrismSecondaryHeader(
            title = strings.tunSettingsTitle,
            hazeState = hazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Reset,
                    contentDescription = strings.tunResetDefaultsTitle,
                    onClick = { confirmReset = true },
                )
            },
        )
    }

    editingField?.let { field ->
        val title = when (field) {
            TunEditField.MTU -> strings.tunMtuLabel
            TunEditField.PRIVATE_CIDRS -> strings.tunPrivateCidrsTitle
            TunEditField.INET4 -> strings.tunInet4Title
            TunEditField.INET6 -> strings.tunInet6Title
        }
        val placeholder = when (field) {
            TunEditField.MTU -> "9000"
            TunEditField.PRIVATE_CIDRS -> TunNetworkUtils.DEFAULT_BYPASS_LAN_CIDRS
            TunEditField.INET4 -> TunNetworkUtils.DEFAULT_TUN_INET4
            TunEditField.INET6 -> TunNetworkUtils.DEFAULT_TUN_INET6
        }
        val multiline = field == TunEditField.PRIVATE_CIDRS
        PrismDialog(
            title = title,
            onDismiss = { editingField = null },
            confirmText = strings.save,
            cancelText = strings.cancel,
            onConfirm = {
                when (field) {
                    TunEditField.MTU -> {
                        val parsed = draftValue.trim().toIntOrNull()
                        if (parsed == null || parsed !in 1280..9000) {
                            draftError = strings.tunMtuInvalid
                        } else {
                            onUpdateCoreSettings { it.copy(tunMtu = parsed) }
                            editingField = null
                        }
                    }
                    TunEditField.PRIVATE_CIDRS -> {
                        val normalized = TunNetworkUtils.normalizeBypassCidrsOrNull(draftValue)
                        if (normalized == null) {
                            draftError = strings.tunCidrInvalid
                        } else {
                            onUpdateCoreSettings { it.copy(bypassLanCidrs = normalized) }
                            editingField = null
                        }
                    }
                    TunEditField.INET4 -> {
                        val parsed = TunNetworkUtils.parseTunInet4(draftValue)
                        if (parsed == null) {
                            draftError = strings.tunInet4Invalid
                        } else {
                            onUpdateCoreSettings { it.copy(tunInet4Address = parsed.cidr) }
                            editingField = null
                        }
                    }
                    TunEditField.INET6 -> {
                        val parsed = TunNetworkUtils.parseTunInet6(draftValue)
                        if (parsed == null) {
                            draftError = strings.tunInet6Invalid
                        } else {
                            onUpdateCoreSettings { it.copy(tunInet6Address = parsed.cidr) }
                            editingField = null
                        }
                    }
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrismTextField(
                    value = draftValue,
                    onValueChange = {
                        draftValue = it
                        draftError = null
                    },
                    placeholder = placeholder,
                    singleLine = !multiline,
                    minLines = if (multiline) 3 else 1,
                    maxLines = if (multiline) 6 else 1,
                    mono = true,
                    keyboardOptions = if (field == TunEditField.MTU) {
                        KeyboardOptions(keyboardType = KeyboardType.Number)
                    } else {
                        KeyboardOptions.Default
                    },
                )
                draftError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    if (confirmReset) {
        PrismConfirmDialog(
            title = strings.tunResetDefaultsTitle,
            glyph = HacGlyph.Reset,
            hint = strings.tunResetDefaultsHint,
            confirmText = strings.tunResetDefaultsConfirm,
            cancelText = strings.cancel,
            destructive = true,
            onDismiss = { confirmReset = false },
            onConfirm = {
                confirmReset = false
                onUpdateCoreSettings { cur ->
                    cur.copy(
                        tunStack = "gvisor",
                        tunMtu = 9000,
                        tunIpv6Enabled = true,
                        bypassLan = true,
                        bypassLanCidrs = TunNetworkUtils.DEFAULT_BYPASS_LAN_CIDRS,
                        bypassLanInCore = true,
                        strictRoute = true,
                        allowBypassVpn = false,
                        tunInet4Address = TunNetworkUtils.DEFAULT_TUN_INET4,
                        tunInet6Address = TunNetworkUtils.DEFAULT_TUN_INET6,
                    )
                }
                onShowMessage(strings.tunDefaultsRestored)
            },
        )
    }
}
