package com.hacrubin.hacbox.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ControllerApplyOutcome
import com.hacrubin.hacbox.data.model.ControllerEndpointKind
import com.hacrubin.hacbox.data.model.ControllerExpectation
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.service.CoreBridge
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.HacIcon
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismSettingRow
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ControllerField { PORT, SECRET, PANEL }

@Composable
internal fun ExternalControllerRows(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onSaveAndAwaitReload: suspend (ControllerExpectation?, (AppSettings) -> AppSettings) -> ControllerApplyOutcome = { _, transform ->
        onUpdate(transform)
        ControllerApplyOutcome.SAVED_STOPPED
    },
) {
    Column {
        PrismGroupLabel(LocalStrings.current.controllerTitle)
        PrismGroupedCard {
            ApiSection(
                settings = settings,
                native = false,
                onUpdate = onUpdate,
                onSaveAndAwaitReload = onSaveAndAwaitReload,
            )
            PrismHairlineDivider()
            ApiSection(
                settings = settings,
                native = true,
                onUpdate = onUpdate,
                onSaveAndAwaitReload = onSaveAndAwaitReload,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiSection(
    settings: AppSettings,
    native: Boolean,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onSaveAndAwaitReload: suspend (ControllerExpectation?, (AppSettings) -> AppSettings) -> ControllerApplyOutcome,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val control = settings.externalController
    val enabled = if (native) control.native.enabled else control.enabled
    val host = if (native) ExternalControllerSettings.DEFAULT_HOST else control.effectiveHost
    val port = if (native) control.native.port else control.port
    val secret = if (native) control.native.secret else control.secret
    val address = ExternalControllerSettings.formatHostPort(host, port)
    val name = if (native) "sing-box API" else "Clash API"

    var editor by remember { mutableStateOf<ControllerField?>(null) }
    var checking by remember { mutableStateOf(false) }
    var busyEndpoint by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var unavailableHost by remember { mutableStateOf<String?>(null) }

    fun conflict(value: Int, targetHost: String): Boolean {
        if (value == settings.mixedPort) return true
        val otherPort = if (native) control.port.takeIf { control.enabled }
        else control.native.port.takeIf { control.native.enabled }
        if (value == otherPort) {
            val clashHost = if (native) control.effectiveHost else targetHost
            return ExternalControllerSettings.addressesOverlap(clashHost, ExternalControllerSettings.DEFAULT_HOST)
        }
        return false
    }

    fun candidateFor(turnOn: Boolean, newPort: Int, newHost: String = host): ExternalControllerSettings = if (native) {
        val key = if (turnOn && secret.isEmpty()) ExternalControllerSettings.newSecret() else secret
        control.copy(native = control.native.copy(enabled = turnOn, port = newPort, secret = key))
    } else {
        control.copy(enabled = turnOn, host = newHost, port = newPort).withSecret()
    }

    fun effectiveConflict(next: ExternalControllerSettings): String? =
        ExternalControllerSettings.effectiveSettingsConflictError(
            mcpPort = settings.remoteMcp.loopbackPort,
            overrideJson = settings.overrideJson,
            policyGroupsEnabled = settings.policyGroupsEnabled,
            mixedPort = settings.mixedPort,
            allowLan = settings.allowLan,
            external = next,
        )

    fun buildUpdateTransform(next: ExternalControllerSettings): (AppSettings) -> AppSettings = { current ->
        // Keep a nearly simultaneous update to the other switch.
        val updated = if (native) current.externalController.copy(native = next.native)
        else next.copy(native = current.externalController.native)
        current.copy(externalController = updated)
    }

    fun save(next: ExternalControllerSettings) {
        editor = null
        busyEndpoint = null
        unavailableHost = null
        if (control == next) return
        onUpdate(buildUpdateTransform(next))
    }

    suspend fun saveAndAwait(
        next: ExternalControllerSettings,
        expectation: ControllerExpectation?,
    ): ControllerApplyOutcome {
        if (control == next) {
            editor = null
            busyEndpoint = null
            unavailableHost = null
            return ControllerApplyOutcome.APPLIED_LIVE
        }
        checking = true
        val outcome = try {
            onSaveAndAwaitReload(expectation, buildUpdateTransform(next))
        } finally {
            checking = false
        }
        if (outcome != ControllerApplyOutcome.DEGRADED_OR_FAILED) {
            editor = null
            busyEndpoint = null
            unavailableHost = null
        }
        return outcome
    }

    fun setListener(
        turnOn: Boolean,
        newPort: Int,
        newHost: String = host,
        awaitReload: Boolean = false,
        expectation: ControllerExpectation? = null,
        onAppliedLive: (() -> Unit)? = null,
    ) {
        if (checking) return
        val targetHost = if (native) ExternalControllerSettings.DEFAULT_HOST else {
            ExternalControllerSettings.normalizeHost(newHost) ?: run {
                editor = ControllerField.PORT
                return
            }
        }
        val next = candidateFor(turnOn, newPort, targetHost)
        fun commit() {
            if (awaitReload) {
                scope.launch {
                    when (saveAndAwait(next, expectation)) {
                        ControllerApplyOutcome.APPLIED_LIVE -> onAppliedLive?.invoke()
                        ControllerApplyOutcome.SAVED_STOPPED ->
                            Toast.makeText(context, strings.controllerSavedPendingStart, Toast.LENGTH_SHORT).show()
                        ControllerApplyOutcome.DEGRADED_OR_FAILED ->
                            Toast.makeText(context, strings.controllerOpenError, Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                save(next)
                onAppliedLive?.invoke()
            }
        }
        if (!turnOn) {
            if (effectiveConflict(next) != null) {
                Toast.makeText(context, strings.controllerConflict, Toast.LENGTH_SHORT).show()
                return
            }
            commit()
            return
        }
        val heldByOwnRunning = CoreBridge.isRunning() &&
            enabled &&
            newPort == port &&
            ExternalControllerSettings.addressesOverlap(host, targetHost)
        val heldByOwnOverride = CoreBridge.isRunning() &&
            settings.policyGroupsEnabled &&
            (native || !control.enabled) &&
            ExternalControllerSettings.overrideDeclaresSameKindPort(settings.overrideJson, newPort, native, targetHost)
        if (enabled && newPort == port && targetHost == host) {
            if (effectiveConflict(next) != null) {
                busyEndpoint = targetHost to newPort
                editor = ControllerField.PORT
            } else {
                commit()
            }
        } else if (conflict(newPort, targetHost)) {
            editor = ControllerField.PORT
        } else if (effectiveConflict(next) != null) {
            busyEndpoint = targetHost to newPort
            editor = ControllerField.PORT
        } else if (heldByOwnRunning || heldByOwnOverride) {
            // Re-binding or taking over a same-API address already held by this running core.
            commit()
        } else {
            checking = true
            scope.launch {
                val probeErr = withContext(Dispatchers.IO) {
                    runCatching {
                        ServerSocket(newPort, 1, InetAddress.getByName(targetHost)).use { }
                    }.exceptionOrNull()
                }
                checking = false
                if (probeErr == null) {
                    if (awaitReload) {
                        when (saveAndAwait(next, expectation)) {
                            ControllerApplyOutcome.APPLIED_LIVE -> onAppliedLive?.invoke()
                            ControllerApplyOutcome.SAVED_STOPPED ->
                                Toast.makeText(context, strings.controllerSavedPendingStart, Toast.LENGTH_SHORT).show()
                            ControllerApplyOutcome.DEGRADED_OR_FAILED ->
                                Toast.makeText(context, strings.controllerOpenError, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        save(next)
                        onAppliedLive?.invoke()
                    }
                } else {
                    val errMsg = probeErr.message.orEmpty().lowercase()
                    if ("cannot assign requested address" in errMsg || "eaddrnotavail" in errMsg) {
                        busyEndpoint = null
                        unavailableHost = targetHost
                    } else {
                        unavailableHost = null
                        busyEndpoint = targetHost to newPort
                    }
                    editor = ControllerField.PORT
                }
            }
        }
    }

    PrismSwitchRow(
        title = name,
        checked = enabled,
        onCheckedChange = { setListener(it, port) },
    )
    AnimatedVisibility(
        visible = enabled,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = surfaces.block,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        ) {
            Column {
                PrismSettingRow(
                    title = if (native) strings.controllerPort else strings.controllerAddress,
                    valueText = address,
                    onClick = { editor = ControllerField.PORT },
                )
                PrismHairlineDivider(startIndent = 16.dp)
                PrismSettingRow(
                    title = strings.controllerSecret,
                    valueText = "••••••••",
                    onClick = { editor = ControllerField.SECRET },
                )
                PrismHairlineDivider(startIndent = 16.dp)
                if (native) {
                    PrismSwitchRow(
                        title = strings.controllerNativePanel,
                        checked = control.native.dashboard,
                        onCheckedChange = { save(control.copy(native = control.native.copy(dashboard = it))) },
                    )
                } else {
                    PrismSettingRow(
                        title = strings.controllerPanel,
                        valueText = ExternalControllerSettings.panelDisplayHost(control.panelUrl)
                            ?: strings.controllerEmpty,
                        onClick = { editor = ControllerField.PANEL },
                    )
                }
            }
        }
    }

    val field = editor ?: return
    val title = when (field) {
        ControllerField.PORT -> if (native) strings.controllerPort else strings.controllerAddress
        ControllerField.SECRET -> strings.controllerSecret
        ControllerField.PANEL -> strings.controllerPanel
    }
    var hostDraft by remember(field) { mutableStateOf(host) }
    var draft by remember(field) {
        mutableStateOf(
            when (field) {
                ControllerField.PORT -> port.toString()
                ControllerField.SECRET -> secret
                ControllerField.PANEL -> control.panelUrl
            },
        )
    }
    var visible by remember(field) { mutableStateOf(false) }
    val normalizedHost = if (native) ExternalControllerSettings.DEFAULT_HOST else ExternalControllerSettings.normalizeHost(hostDraft)
    val candidate = draft.toIntOrNull() ?: 0
    val url = draft.trim().substringBefore('#')
    val error = when (field) {
        ControllerField.PORT -> when {
            normalizedHost == null -> strings.controllerHostError
            !native && unavailableHost == normalizedHost -> strings.controllerHostUnavailable
            candidate !in 1024..65535 -> strings.controllerPortError
            conflict(candidate, normalizedHost) -> strings.controllerConflict
            effectiveConflict(candidateFor(turnOn = true, newPort = candidate, newHost = normalizedHost)) != null -> strings.controllerBusy
            busyEndpoint == (normalizedHost to candidate) -> strings.controllerBusy
            else -> null
        }
        ControllerField.SECRET -> if (ExternalControllerSettings.isValidSecret(draft)) null else strings.controllerSecretError
        ControllerField.PANEL -> when {
            !ExternalControllerSettings.isValidPanelUrl(url) -> strings.controllerUrlError
            url.isNotEmpty() && ExternalControllerSettings.canonicalPanelOrigin(url) == ExternalControllerSettings.localOriginFor(host, port) ->
                strings.controllerSameUrl
            else -> null
        }
    }
    val portDirty = field == ControllerField.PORT && (!enabled || candidate != port || (!native && normalizedHost != host))
    val secretDirty = field == ControllerField.SECRET && draft != secret
    val panelDirty = field == ControllerField.PANEL && url != control.panelUrl

    fun copy(text: String) {
        val clip = ClipData.newPlainText("HacBox", text)
        if (field == ControllerField.SECRET && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(clip)
        // Some devices hide the system clipboard confirmation, even for addresses.
        Toast.makeText(context, strings.copiedToClipboard, Toast.LENGTH_SHORT).show()
    }

    PrismDialog(
        title = title,
        onDismiss = {
            if (!checking) {
                editor = null
                busyEndpoint = null
                unavailableHost = null
            }
        },
        confirmEnabled = !checking && error == null,
        onConfirm = {
            when (field) {
                ControllerField.PORT -> setListener(true, candidate, normalizedHost ?: ExternalControllerSettings.DEFAULT_HOST)
                ControllerField.SECRET -> if (native) {
                    save(control.copy(native = control.native.copy(secret = draft)))
                } else {
                    save(control.copy(secret = draft))
                }
                ControllerField.PANEL -> save(control.copy(panelUrl = url))
            }
        },
    ) {
        if (field == ControllerField.PORT && !native) {
            PrismTextField(
                value = hostDraft,
                onValueChange = { value ->
                    if (!checking) {
                        hostDraft = value
                        busyEndpoint = null
                        unavailableHost = null
                    }
                },
                placeholder = strings.controllerHost,
                enabled = !checking,
                mono = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf("127.0.0.1", "0.0.0.0", "::1").forEach { preset ->
                    DialogActionChip(
                        label = preset,
                        enabled = !checking,
                        onClick = {
                            hostDraft = preset
                            busyEndpoint = null
                            unavailableHost = null
                        },
                    )
                }
            }
            if (normalizedHost != null && normalizedHost != "127.0.0.1" && normalizedHost != "::1") {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = strings.controllerNonLoopbackHint,
                    color = androidx.compose.ui.graphics.Color(if (surfaces.isDark) 0xFFFFB340 else 0xFFB25E09),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        PrismTextField(
            value = draft,
            onValueChange = { value ->
                if (!checking && (field != ControllerField.PORT || (value.length <= 5 && value.all { it in '0'..'9' }))) {
                    draft = value
                    busyEndpoint = null
                }
            },
            placeholder = when (field) {
                ControllerField.PORT -> strings.controllerPort
                ControllerField.PANEL -> strings.controllerEmpty
                ControllerField.SECRET -> title
            },
            enabled = !checking,
            mono = true,
            visualTransformation = if (field == ControllerField.SECRET && !visible) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = when (field) {
                    ControllerField.PORT -> KeyboardType.Number
                    ControllerField.SECRET -> KeyboardType.Password
                    ControllerField.PANEL -> KeyboardType.Uri
                },
            ),
            trailing = if (field == ControllerField.SECRET) {
                {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .prismPressable(scaleDown = 0.88f) { visible = !visible },
                    ) {
                        HacIcon(
                            glyph = if (visible) HacGlyph.EyeOff else HacGlyph.Eye,
                            size = 17.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                null
            },
        )
        if (error != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = error,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            when (field) {
                ControllerField.PORT -> {
                    val isWildcard = !native && (normalizedHost == "0.0.0.0" || normalizedHost == "::")
                    DialogActionChip(
                        label = when {
                            portDirty -> strings.controllerSaveAndCopy
                            isWildcard -> strings.controllerCopyLocalAddress
                            else -> strings.controllerCopyAddress
                        },
                        enabled = !checking && error == null,
                        onClick = {
                            val submittedHost = normalizedHost ?: ExternalControllerSettings.DEFAULT_HOST
                            val submittedPort = candidate
                            val copyUrl = ExternalControllerSettings.localOriginFor(submittedHost, submittedPort)
                            if (portDirty) {
                                val expectation = ControllerExpectation(
                                    kind = if (native) ControllerEndpointKind.NATIVE else ControllerEndpointKind.CLASH,
                                    port = submittedPort,
                                    host = if (native) null else submittedHost,
                                )
                                setListener(
                                    turnOn = true,
                                    newPort = submittedPort,
                                    newHost = submittedHost,
                                    awaitReload = true,
                                    expectation = expectation,
                                    onAppliedLive = { copy(copyUrl) },
                                )
                            } else {
                                copy(copyUrl)
                            }
                        },
                    )
                }
                ControllerField.SECRET -> {
                    DialogActionChip(
                        label = strings.controllerGenerate,
                        enabled = !checking,
                        onClick = { draft = ExternalControllerSettings.newSecret() },
                    )
                    DialogActionChip(
                        label = if (secretDirty) strings.controllerSaveAndCopy else strings.controllerCopy,
                        enabled = !checking && error == null,
                        onClick = {
                            val submittedSecret = draft
                            val expectedPort = port
                            if (secretDirty) {
                                val next = if (native) {
                                    control.copy(native = control.native.copy(secret = submittedSecret))
                                } else {
                                    control.copy(secret = submittedSecret)
                                }
                                val expectation = ControllerExpectation(
                                    kind = if (native) ControllerEndpointKind.NATIVE else ControllerEndpointKind.CLASH,
                                    port = expectedPort,
                                )
                                scope.launch {
                                    when (saveAndAwait(next, expectation)) {
                                        ControllerApplyOutcome.APPLIED_LIVE -> copy(submittedSecret)
                                        ControllerApplyOutcome.SAVED_STOPPED ->
                                            Toast.makeText(context, strings.controllerSavedPendingStart, Toast.LENGTH_SHORT).show()
                                        ControllerApplyOutcome.DEGRADED_OR_FAILED ->
                                            Toast.makeText(context, strings.controllerOpenError, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            } else {
                                copy(submittedSecret)
                            }
                        },
                    )
                }
                ControllerField.PANEL -> {
                    DialogActionChip(
                        label = "MetaCubeXD",
                        enabled = !checking,
                        onClick = { draft = ExternalControllerSettings.DEFAULT_PANEL },
                    )
                    DialogActionChip(
                        label = strings.controllerNone,
                        enabled = !checking,
                        onClick = { draft = "" },
                    )
                    if (url.isNotEmpty() && error == null) {
                        DialogActionChip(
                            label = if (panelDirty) strings.controllerSaveAndOpen else strings.controllerOpen,
                            enabled = !checking,
                            onClick = {
                                val submittedUrl = url
                                val expectedPort = port
                                val expectedOrigin = ExternalControllerSettings.canonicalPanelOrigin(submittedUrl).orEmpty()
                                val shouldSave = panelDirty
                                scope.launch {
                                    if (shouldSave) {
                                        val expectation = ControllerExpectation(
                                            kind = ControllerEndpointKind.CLASH,
                                            port = expectedPort,
                                            panelOrigin = expectedOrigin,
                                        )
                                        when (saveAndAwait(control.copy(panelUrl = submittedUrl), expectation)) {
                                            ControllerApplyOutcome.APPLIED_LIVE -> Unit
                                            ControllerApplyOutcome.SAVED_STOPPED -> {
                                                Toast.makeText(context, strings.controllerSavedPendingStart, Toast.LENGTH_SHORT).show()
                                                return@launch
                                            }
                                            ControllerApplyOutcome.DEGRADED_OR_FAILED -> {
                                                Toast.makeText(context, strings.controllerOpenError, Toast.LENGTH_SHORT).show()
                                                return@launch
                                            }
                                        }
                                    }
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(submittedUrl)))
                                    }.onFailure {
                                        Toast.makeText(context, strings.controllerOpenError, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun DialogActionChip(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    Surface(
        shape = RoundedCornerShape(100.dp),
        color = surfaces.block,
        modifier = Modifier
            .clip(RoundedCornerShape(100.dp))
            .prismPressable(enabled = enabled, scaleDown = 0.94f, onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            },
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
        )
    }
}
