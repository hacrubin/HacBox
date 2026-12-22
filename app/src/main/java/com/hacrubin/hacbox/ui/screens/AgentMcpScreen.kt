package com.hacrubin.hacbox.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.service.*
import com.hacrubin.hacbox.ui.components.*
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
private fun AgentChoice(title: String, selected: String, entries: Map<String, String>, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    PrismDropdownRow(
        title = title,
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

    // Only a resumed foreground page needs the countdown and request counters.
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
    val footer = MaterialTheme.colorScheme.onSurfaceVariant
    val caption = MaterialTheme.typography.bodySmall
    Box(Modifier.fillMaxSize().background(LocalPrismSurfaces.current.page)) {
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize().hazeSource(state = haze).prismVerticalOverscroll(),
            contentPadding = PaddingValues(16.dp, top + PrismHeaderDefaults.ContentHeight + 10.dp, 16.dp, bottom + 36.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (auditOnly) {
                item { PrismGroupLabel(text.snapshots) }
                if (snapshots.isEmpty()) item { PrismGroupLabel(text.empty) }
                items(snapshots, key = { it.snapshotId }) { entry ->
                    PrismGroupedCard {
                        PrismSettingRow(
                            date.format(Date(entry.timestampMs)), valueText = text.restore, glyph = HacGlyph.Reset,
                            onClick = { restore = entry },
                        )
                        Text(entry.method.removePrefix("agent/"), Modifier.padding(start = 52.dp, bottom = 14.dp), footer, style = caption)
                    }
                }
                item { PrismGroupLabel(text.audit) }
                if (audit.isEmpty()) item { PrismGroupLabel(text.empty) }
                items(audit) { entry ->
                    Column(Modifier.padding(horizontal = 14.dp)) {
                        Text(entry.method.removePrefix("agent/"), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            date.format(Date(entry.timestampMs)) + "  " + entry.scope + "  " + if (entry.success) text.success else text.rejected,
                            color = footer, style = caption,
                        )
                    }
                }
                return@LazyColumn
            }
            if (options.enabled) item {
                PrismGroupedCard {
                    PrismSettingRow(text.active, glyph = HacGlyph.Connections, valueText = status.active.toString(), showChevron = false)
                    PrismHairlineDivider()
                    PrismSettingRow(text.requests, glyph = HacGlyph.BarChart, valueText = status.requests.toString(), showChevron = false)
                }
            }
            item {
                val ports = listOf("443", "8443", "10000").associateWith { it }
                PrismGroupedCard {
                    @Composable
                    fun portRow(state: String, value: Int, select: ((Int) -> Unit)? = null) {
                        val httpsMissing = select != null && status.tailscaleRunning && status.certDomains.isNullOrEmpty()
                        val label = when {
                            !running -> text.idle
                            state == "ready" -> text.ready
                            state == "waiting" -> if (httpsMissing) text.httpsNeeded else text.waiting
                            else -> text.failed
                        }
                        if (select == null) PrismSettingRow(label, valueText = value.toString(), onClick = {
                            port = value.toString()
                            dialog = AgentDialog.Port
                        })
                        else AgentChoice(label, value.toString(), ports) { select(it.toInt()) }
                    }
                    PrismSwitchRow(text.loopback, options.local, { value -> update { it.copy(local = value) } }, glyph = HacGlyph.LocalProxy)
                    if (options.local) portRow(status.local, options.localPort)
                    else PrismSettingRow(text.port, valueText = options.localPort.toString(), onClick = {
                        port = options.localPort.toString()
                        dialog = AgentDialog.Port
                    })
                    PrismHairlineDivider()
                    PrismSwitchRow(text.tailnet, options.tailnet, { value -> update { it.copy(tailnet = value) } }, glyph = HacGlyph.Tailscale)
                    if (options.tailnet) portRow(status.tailnet, options.tailnetPort) { value -> update { it.copy(tailnetPort = value) } }
                    PrismHairlineDivider()
                    PrismSwitchRow(text.publicHttps, options.funnel, { value ->
                        if (!value) update { it.copy(funnel = false) }
                        else {
                            port = options.funnelPort.toString()
                            dialog = AgentDialog.Funnel
                        }
                    }, glyph = HacGlyph.Cloud)
                    if (options.funnel) portRow(status.funnel, options.funnelPort) { value ->
                        port = value.toString()
                        dialog = AgentDialog.Funnel
                    }
                }
            }
            item {
                PrismGroupedCard {
                    AgentChoice(
                        text.permission, options.permission,
                        mapOf("readonly" to text.reader, "control" to text.control, "admin" to text.admin),
                    ) { level -> update { it.copy(permission = level, writeLeaseUntilMs = 0) } }
                    PrismHairlineDivider()
                    val left = ((options.writeLeaseUntilMs - now + 999) / 1_000).coerceAtLeast(0)
                    if (left > 0 || options.permission != "readonly") {
                        PrismSettingRow(
                            text.revoke, destructive = true, showChevron = false,
                            valueText = if (left > 0) "%d:%02d".format(left / 60, left % 60) else null,
                            onClick = { update { it.copy(permission = "readonly", writeLeaseUntilMs = 0) } },
                        )
                    } else {
                        fun grant(minutes: Int) = update {
                            it.copy(writeLeaseLevel = "control", writeLeaseUntilMs = System.currentTimeMillis() + minutes * 60_000L)
                        }
                        PrismSettingRow(text.lease, glyph = HacGlyph.Key, onClick = { grant(15) })
                        PrismHairlineDivider()
                        PrismSettingRow(text.leaseHour, glyph = HacGlyph.Key, onClick = { grant(60) })
                    }
                    PrismHairlineDivider()
                    PrismSwitchRow(text.allowStop, options.allowRemoteStop, { value -> update { it.copy(allowRemoteStop = value) } })
                    PrismHairlineDivider()
                    PrismSwitchRow(text.notify, options.notifyOnWrite, { value -> update { it.copy(notifyOnWrite = value) } })
                }
            }
            if (options.enabled) item {
                PrismGroupLabel(text.client)
                PrismGroupedCard {
                    AgentChoice(text.transport, transport, transports) { transport = it }
                    PrismHairlineDivider()
                    PrismSettingRow(text.copyUrl, glyph = HacGlyph.Link, onClick = { copy("url") })
                    PrismSettingRow(text.copyToken, glyph = HacGlyph.Key, onClick = { copy("token") })
                    PrismSettingRow(text.copyConfig, glyph = HacGlyph.Code, onClick = { copy("config") })
                }
                Text(text.help, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), color = footer, style = caption)
            }
            item {
                PrismGroupedCard {
                    PrismSettingRow(text.audit, glyph = HacGlyph.Logs, onClick = onAudit)
                    PrismHairlineDivider()
                    PrismSettingRow(text.rotateToken, glyph = HacGlyph.Reset, onClick = { dialog = AgentDialog.Token })
                    PrismHairlineDivider()
                    PrismSettingRow(text.rotatePath, glyph = HacGlyph.Reset, onClick = { dialog = AgentDialog.Path })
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
            PrismTextField(port, { port = it.filter(Char::isDigit).take(5) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        AgentDialog.Funnel -> PrismConfirmDialog(
            title = text.publicHttps, glyph = HacGlyph.Cloud, hint = text.warning,
            confirmText = if (options.funnel) strings.save else text.enable, cancelText = strings.cancel, destructive = true,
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
                hint = text.confirmRotate, confirmText = text.rotate, cancelText = strings.cancel,
                destructive = true, onDismiss = { dialog = null },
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
            title = text.restore, hint = text.confirmRestore, destructive = true,
            confirmText = text.restore, cancelText = strings.cancel,
            onDismiss = { restore = null },
            onConfirm = {
                restore = null
                perform { AgentBridgeController(app).rollbackFromDevice(entry.snapshotId); onMessage(text.success) }
            },
        )
    }
}
