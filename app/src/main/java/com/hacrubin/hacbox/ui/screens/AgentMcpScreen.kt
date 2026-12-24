package com.hacrubin.hacbox.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.service.AgentAction
import com.hacrubin.hacbox.service.AgentAuditStore
import com.hacrubin.hacbox.service.AgentBridgeController
import com.hacrubin.hacbox.service.AgentSecretStore
import com.hacrubin.hacbox.service.AgentSecrets
import com.hacrubin.hacbox.service.AgentStatus
import com.hacrubin.hacbox.service.RemoteMcp
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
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
import com.hacrubin.hacbox.ui.components.PrismSwitch
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.prismRowClickable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.text.DateFormat
import java.util.Date

private enum class AgentDialog { Funnel, Port, Token, Path }

internal fun agentClientValue(
    action: String,
    transport: String,
    options: RemoteMcpSettings,
    status: AgentStatus,
    secrets: AgentSecrets,
): String {
    if (action == "token") return secrets.bearerToken
    val url = if (transport == "local") {
        require(options.local)
        "http://127.0.0.1:" + options.localPort + "/mcp"
    } else {
        val domain = status.domain.trimEnd('.')
        require(domain.isNotBlank() && domain.matches(Regex("[a-zA-Z0-9.-]+")))
        val funnel = transport == "funnel"
        require(if (funnel) options.funnel else options.tailnet)
        val port = if (funnel) options.funnelPort else options.tailnetPort
        "https://" + domain + (if (port == 443) "" else ":$port") + "/mcp" +
            (if (funnel) "/" + secrets.funnelPathSlug else "")
    }
    if (action == "url") return url
    return buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("hacbox") {
                put("type", "streamable-http")
                put("url", url)
                putJsonObject("headers") { put("Authorization", "Bearer " + secrets.bearerToken) }
            }
        }
    }.toString()
}

@Composable
private fun AgentChoice(
    title: String,
    selected: String,
    entries: Map<String, String>,
    glyph: HacGlyph? = null,
    change: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    PrismDropdownRow(
        title = title,
        glyph = glyph,
        valueText = entries[selected].orEmpty(),
        expanded = expanded,
        onExpandedChange = { expanded = it },
        actions = {
            entries.map { (id, label) ->
                PrismMenuAction(title = label, selected = selected == id) { change(id) }
            }
        },
    )
}

@Composable
internal fun AgentMcpScreen(
    app: HacBoxApp,
    options: RemoteMcpSettings,
    coreState: CoreState,
    auditOnly: Boolean,
    onAudit: () -> Unit,
    onMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val errColor = if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFD93025)
    val text = strings.mcp
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var status by remember { mutableStateOf(AgentStatus()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var working by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<AgentDialog?>(null) }
    var port by remember { mutableStateOf("") }
    var audit by remember { mutableStateOf<List<AgentAction>>(emptyList()) }
    var snapshots by remember { mutableStateOf<List<AgentAction>>(emptyList()) }
    var restore by remember { mutableStateOf<AgentAction?>(null) }
    var leaseMenuOpen by remember { mutableStateOf(false) }

    val running = coreState == CoreState.RUNNING
    val history = remember { AgentAuditStore(app.noBackupFilesDir) }
    val haze = remember { HazeState() }
    val list = rememberLazyListState()
    val blurred by remember { derivedStateOf { list.canScrollBackward } }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val transports = buildMap {
        if (options.local) put("local", text.loopback)
        if (options.tailnet) put("tailnet", text.tailnet)
        if (options.funnel) put("funnel", text.publicHttps)
    }
    var transport by remember(transports) { mutableStateOf(transports.keys.firstOrNull().orEmpty()) }

    LaunchedEffect(lifecycle, options, running, auditOnly) {
        if (auditOnly) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            do {
                now = System.currentTimeMillis()
                status = if (running && options.enabled) withContext(Dispatchers.IO) { RemoteMcp.status() } else AgentStatus()
                if ((!running || !options.enabled) && options.writeLeaseUntilMs <= now) break
                delay(1_000)
            } while (true)
        }
    }
    LaunchedEffect(auditOnly, working) {
        if (auditOnly && !working) {
            audit = withContext(Dispatchers.IO) { history.audit() }
            snapshots = withContext(Dispatchers.IO) { history.list("device") }
        }
    }

    fun perform(block: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch {
            try {
                block()
            } catch (_: IllegalArgumentException) {
                onMessage(text.failed)
            } catch (_: Exception) {
                onMessage(text.failure)
            } finally {
                working = false
            }
        }
    }

    fun update(transform: (RemoteMcpSettings) -> RemoteMcpSettings) = perform {
        RemoteMcp.change(app, transform = transform)
    }

    fun copy(action: String) = perform {
        val value = withContext(Dispatchers.IO) {
            agentClientValue(action, transport, options, status, AgentSecretStore(app).load())
        }
        val clip = ClipData.newPlainText("MCP", value)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        onMessage(strings.copiedToClipboard)
    }

    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Box(Modifier.fillMaxSize().background(surfaces.page)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(surfaces.page)
                .hazeSource(state = haze),
        ) {
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().prismVerticalOverscroll(),
                contentPadding = PaddingValues(16.dp, top + PrismHeaderDefaults.ContentHeight + 10.dp, 16.dp, bottom + 36.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (auditOnly) {
                    // Snapshots card
                    item(key = "audit_snapshots") {
                        Column {
                            PrismGroupLabel(text.snapshots)
                            PrismGroupedCard {
                                if (snapshots.isEmpty()) {
                                    Text(
                                        text = text.empty,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = muted,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 18.dp, vertical = 22.dp),
                                    )
                                } else {
                                    snapshots.forEachIndexed { idx, entry ->
                                        if (idx > 0) PrismHairlineDivider(startIndent = 52.dp)
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .prismRowClickable { restore = entry }
                                                .padding(horizontal = 18.dp, vertical = 14.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                HacIcon(
                                                    glyph = HacGlyph.Reset,
                                                    size = 19.dp,
                                                    tint = muted,
                                                )
                                                Spacer(Modifier.width(14.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = entry.method.removePrefix("agent/"),
                                                        style = MaterialTheme.typography.bodyLarge,
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Spacer(Modifier.height(2.dp))
                                                    Text(
                                                        text = date.format(Date(entry.timestampMs)),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = muted,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.width(10.dp))
                                            Text(
                                                text = text.restore,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                                color = primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Audit records card
                    item(key = "audit_records") {
                        Column {
                            PrismGroupLabel(text.audit)
                            PrismGroupedCard {
                                if (audit.isEmpty()) {
                                    Text(
                                        text = text.empty,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = muted,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 18.dp, vertical = 22.dp),
                                    )
                                } else {
                                    audit.forEachIndexed { idx, entry ->
                                        if (idx > 0) PrismHairlineDivider()
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 18.dp, vertical = 13.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = entry.method.removePrefix("agent/"),
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    text = "${date.format(Date(entry.timestampMs))}  ${entry.scope}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = muted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            Text(
                                                text = if (entry.success) text.success else text.rejected,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = if (entry.success) muted else errColor,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    return@LazyColumn
                }

                // 1. Unified Hero Status + Master Toggle Card (Prism style matching TailscaleScreen)
                item(key = "mcp_hero") {
                    val statusSubtitle = when {
                        !options.enabled -> text.off
                        !running -> text.idle
                        else -> text.statusRunning(status.active.toInt())
                    }
                    val statusColor = when {
                        !options.enabled -> muted
                        running -> primary
                        else -> muted
                    }
                    PrismGroupedCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(primary.copy(alpha = if (options.enabled) 0.13f else 0.08f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                HacIcon(
                                    glyph = HacGlyph.Mcp,
                                    size = 21.dp,
                                    tint = if (options.enabled) primary else muted,
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = text.title,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = statusSubtitle,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                                    color = statusColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            PrismSwitch(
                                checked = options.enabled,
                                enabled = !working,
                                onCheckedChange = { enable ->
                                    if (enable) {
                                        update { it.copy(local = true) }
                                    } else {
                                        update { it.copy(local = false, tailnet = false, funnel = false) }
                                    }
                                },
                            )
                        }
                        if (options.enabled && running) {
                            PrismHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${text.active}  ${status.active}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = muted,
                                )
                                Text(
                                    text = "${text.requests}  ${status.requests}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = muted,
                                )
                            }
                        }
                    }
                }

                // 2. Transports Section
                item(key = "mcp_transports") {
                    val ports = listOf("443", "8443", "10000").associateWith { it }
                    Column {
                        PrismGroupLabel(text.transportsSection)
                        PrismGroupedCard {
                            @Composable
                            fun portRow(state: String, value: Int, select: ((Int) -> Unit)? = null) {
                                val httpsMissing = select != null && status.tailscaleRunning && status.certDomains.isNullOrEmpty()
                                val label = when {
                                    !running -> text.port
                                    state == "ready" -> "${text.port}  ${text.ready}"
                                    state == "waiting" -> if (httpsMissing) text.httpsNeeded else text.waiting
                                    else -> text.failed
                                }
                                PrismHairlineDivider(startIndent = 52.dp)
                                if (select == null) {
                                    PrismSettingRow(
                                        title = label,
                                        valueText = value.toString(),
                                        onClick = {
                                            port = value.toString()
                                            dialog = AgentDialog.Port
                                        },
                                    )
                                } else {
                                    AgentChoice(label, value.toString(), ports) { select(it.toInt()) }
                                }
                            }

                            PrismSwitchRow(
                                title = text.loopback,
                                checked = options.local,
                                onCheckedChange = { value -> update { it.copy(local = value) } },
                                glyph = HacGlyph.LocalProxy,
                            )
                            if (options.local) {
                                portRow(status.local, options.localPort)
                            }
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSwitchRow(
                                title = text.tailnet,
                                checked = options.tailnet,
                                onCheckedChange = { value -> update { it.copy(tailnet = value) } },
                                glyph = HacGlyph.Tailscale,
                            )
                            if (options.tailnet) {
                                portRow(status.tailnet, options.tailnetPort) { value ->
                                    update { it.copy(tailnetPort = value) }
                                }
                            }
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSwitchRow(
                                title = text.publicHttps,
                                checked = options.funnel,
                                onCheckedChange = { value ->
                                    if (!value) {
                                        update { it.copy(funnel = false) }
                                    } else {
                                        port = options.funnelPort.toString()
                                        dialog = AgentDialog.Funnel
                                    }
                                },
                                glyph = HacGlyph.Cloud,
                            )
                            if (options.funnel) {
                                portRow(status.funnel, options.funnelPort) { value ->
                                    port = value.toString()
                                    dialog = AgentDialog.Funnel
                                }
                            }
                        }
                    }
                }

                // 3. Permissions & Safety Section
                item(key = "mcp_permissions") {
                    val left = ((options.writeLeaseUntilMs - now + 999) / 1_000).coerceAtLeast(0)
                    Column {
                        PrismGroupLabel(text.permissionsSection)
                        PrismGroupedCard {
                            AgentChoice(
                                title = text.permission,
                                selected = options.permission,
                                entries = mapOf("readonly" to text.reader, "control" to text.control, "admin" to text.admin),
                            ) { level -> update { it.copy(permission = level, writeLeaseUntilMs = 0) } }
                            PrismHairlineDivider()
                            if (options.permission == "readonly" && left == 0L) {
                                PrismDropdownRow(
                                    title = text.tempLeaseLabel,
                                    valueText = text.tempLeaseOff,
                                    expanded = leaseMenuOpen,
                                    onExpandedChange = { leaseMenuOpen = it },
                                    actions = {
                                        listOf(
                                            0 to text.tempLeaseOff,
                                            15 to text.tempLease15m,
                                            60 to text.tempLease60m,
                                        ).map { (minutes, label) ->
                                            PrismMenuAction(
                                                title = label,
                                                selected = minutes == 0,
                                                onClick = {
                                                    if (minutes > 0) {
                                                        update {
                                                            it.copy(
                                                                writeLeaseLevel = "control",
                                                                writeLeaseUntilMs = System.currentTimeMillis() + minutes * 60_000L,
                                                            )
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    },
                                )
                            } else {
                                PrismSettingRow(
                                    title = text.revoke,
                                    destructive = true,
                                    showChevron = false,
                                    valueText = if (left > 0) "%d:%02d".format(left / 60, left % 60) else null,
                                    onClick = { update { it.copy(permission = "readonly", writeLeaseUntilMs = 0) } },
                                )
                            }
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = text.allowStop,
                                checked = options.allowRemoteStop,
                                onCheckedChange = { value -> update { it.copy(allowRemoteStop = value) } },
                            )
                            PrismHairlineDivider()
                            PrismSwitchRow(
                                title = text.notify,
                                checked = options.notifyOnWrite,
                                onCheckedChange = { value -> update { it.copy(notifyOnWrite = value) } },
                            )
                        }
                    }
                }

                // 4. Client Setup (only when at least one transport is active)
                if (options.enabled) {
                    item(key = "mcp_client") {
                        Column {
                            PrismGroupLabel(text.client)
                            PrismGroupedCard {
                                if (transports.size > 1) {
                                    AgentChoice(text.transport, transport, transports) { transport = it }
                                    PrismHairlineDivider()
                                }
                                PrismSettingRow(text.copyUrl, glyph = HacGlyph.Link, showChevron = false, onClick = { copy("url") })
                                PrismHairlineDivider(startIndent = 52.dp)
                                PrismSettingRow(text.copyToken, glyph = HacGlyph.Key, showChevron = false, onClick = { copy("token") })
                                PrismHairlineDivider(startIndent = 52.dp)
                                PrismSettingRow(text.copyConfig, glyph = HacGlyph.Code, showChevron = false, onClick = { copy("config") })
                            }
                            Text(
                                text = text.help,
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                // 5. Audit & Credentials
                item(key = "mcp_security") {
                    Column {
                        PrismGroupLabel(text.securitySection)
                        PrismGroupedCard {
                            PrismSettingRow(text.audit, glyph = HacGlyph.Logs, onClick = onAudit)
                            PrismHairlineDivider(startIndent = 52.dp)
                            PrismSettingRow(text.rotateToken, glyph = HacGlyph.Reset, onClick = { dialog = AgentDialog.Token })
                            if (options.funnel) {
                                PrismHairlineDivider(startIndent = 52.dp)
                                PrismSettingRow(text.rotatePath, glyph = HacGlyph.Reset, onClick = { dialog = AgentDialog.Path })
                            }
                        }
                    }
                }
            }
        }
        PrismSecondaryHeader(
            title = if (auditOnly) text.audit else text.title,
            hazeState = haze,
            onBack = onBack,
            blurAllowed = blurred,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    when (dialog) {
        AgentDialog.Port -> PrismDialog(
            title = text.port,
            onDismiss = { dialog = null },
            confirmEnabled = port.toIntOrNull() in 1024..65535,
            onConfirm = { dialog = null; update { it.copy(localPort = port.toInt()) } },
        ) {
            PrismTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit).take(5) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                mono = true,
            )
        }
        AgentDialog.Funnel -> PrismConfirmDialog(
            title = text.publicHttps,
            glyph = HacGlyph.Cloud,
            hint = text.warning,
            confirmText = if (options.funnel) strings.save else text.enable,
            cancelText = strings.cancel,
            destructive = true,
            onDismiss = { dialog = null },
            onConfirm = {
                dialog = null
                val selectedPort = port.toInt()
                perform {
                    val allowed = withContext(Dispatchers.IO) { running && RemoteMcp.canFunnel(selectedPort) }
                    if (!allowed) onMessage(text.prerequisite)
                    else RemoteMcp.change(app) { it.copy(funnel = true, funnelPort = selectedPort) }
                }
            },
        ) {
            AgentChoice(text.port, port, listOf("443", "8443", "10000").associateWith { it }) { port = it }
        }
        AgentDialog.Token, AgentDialog.Path -> {
            val path = dialog == AgentDialog.Path
            PrismConfirmDialog(
                title = if (path) text.rotatePath else text.rotateToken,
                hint = text.confirmRotate,
                confirmText = text.rotate,
                cancelText = strings.cancel,
                destructive = true,
                onDismiss = { dialog = null },
                onConfirm = {
                    dialog = null
                    perform { RemoteMcp.change(app, rotatePath = path); onMessage(text.success) }
                },
            )
        }
        null -> Unit
    }
    restore?.let { entry ->
        PrismConfirmDialog(
            title = text.restore,
            hint = text.confirmRestore,
            destructive = true,
            confirmText = text.restore,
            cancelText = strings.cancel,
            onDismiss = { restore = null },
            onConfirm = {
                restore = null
                perform { AgentBridgeController(app).rollbackFromDevice(entry.snapshotId); onMessage(text.success) }
            },
        )
    }
}
