package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import com.hacrubin.hacbox.libcore.Libcore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

@Serializable
internal data class AgentStatus(
    val local: String = "off",
    val tailnet: String = "off",
    val funnel: String = "off",
    val domain: String = "",
    val active: Long = 0,
    val requests: Long = 0,
    val funnelAllowed: Boolean = false,
    val certDomains: List<String>? = null,
    val tailscaleRunning: Boolean = false,
)

// Only the lifecycle owner can open a new status generation. Reading the
// native status is slow, so it must happen outside the publication lock.
internal class McpStatusStore {
    private var generation = 0L
    private var polling = false
    private val state = MutableStateFlow<AgentStatus?>(null)
    val flow = state.asStateFlow()

    @Synchronized fun reset(failed: Boolean = false) {
        generation++
        polling = false
        state.value = if (failed) AgentStatus() else null
    }

    @Synchronized fun configured() {
        generation++
        polling = true
    }

    fun refresh(read: () -> AgentStatus) {
        val ticket = synchronized(this) {
            if (!polling) return
            ++generation
        }
        val snap = read()
        synchronized(this) {
            if (polling && ticket == generation) state.value = snap
        }
    }
}

internal object RemoteMcp {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    @Volatile
    private var active = false
    private var attached = false
    private val changes = kotlinx.coroutines.sync.Mutex()
    private val statuses = McpStatusStore()
    val statusFlow: StateFlow<AgentStatus?> = statuses.flow

    fun status(): AgentStatus {
        if (!CoreBridge.isLoaded()) return AgentStatus()
        return runCatching { json.decodeFromString<AgentStatus>(Libcore.getRemoteMcpStatusJson()) }
            .getOrDefault(AgentStatus())
    }

    fun refreshStatus() = statuses.refresh(::status)

    // Service teardown and UI changes share this gate. No host callback takes it.
    @Synchronized
    private fun apply(app: HacBoxApp, settings: AppSettings) {
        if (!active) return
        val options = settings.remoteMcp
        if (!options.enabled) {
            detach()
            return
        }
        options.validate(settings)
        val secrets = AgentSecretStore(app).load()
        val config = buildJsonObject {
            json.encodeToJsonElement(options).jsonObject.forEach { (key, value) -> put(key, value) }
            put("mixedPort", settings.mixedPort)
            put("controllerPort", settings.externalController.run { if (enabled) port else 0 })
            put("bearerToken", secrets.bearerToken)
            put("funnelPathSlug", secrets.funnelPathSlug)
        }
        if (!attached) {
            Libcore.setAgentHostBridge(AgentBridgeController(app))
            attached = true
        }
        statuses.reset()
        Libcore.configureRemoteMcp(config.toString())
        statuses.configured()
    }

    private suspend fun reload(app: HacBoxApp, preserveListeners: Boolean = false) {
        try {
            apply(app, app.settingsRepository.current())
            refreshStatus()
        } catch (failure: Throwable) {
            // Go binds a new port before touching existing listeners. Only a port-only
            // change may preserve them. Failed revocations and rotations must close.
            if (!preserveListeners) synchronized(this) {
                detach()
                if (active) statuses.reset(failed = true)
            }
            throw failure
        }
    }

    suspend fun started(app: HacBoxApp) {
        changes.lock()
        try {
            synchronized(this) { active = CoreBridge.isRunning() }
            runCatching { reload(app) }
        } finally {
            changes.unlock()
        }
    }

    @Synchronized
    fun stopped() {
        active = false
        detach()
    }

    private fun detach() {
        statuses.reset()
        if (!attached) return
        Libcore.closeRemoteMcp()
        Libcore.setAgentHostBridge(null)
        attached = false
    }

    fun canFunnel(port: Int): Boolean = CoreBridge.isLoaded() &&
        runCatching { Libcore.checkRemoteFunnel(port) }.getOrDefault(false)

    suspend fun change(
        app: HacBoxApp,
        rotatePath: Boolean? = null,
        transform: (RemoteMcpSettings) -> RemoteMcpSettings = { it },
    ) = withContext(Dispatchers.IO + NonCancellable) {
        changes.lock()
        try {
            if (rotatePath != null) {
                AgentSecretStore(app).rotate(rotatePath)
                reload(app)
            } else {
                changeMcpSettings(transform, app.coreController::updateSettingsSync) { reload(app, it) }
            }
        } finally {
            changes.unlock()
        }
    }
}

// Preflight while settings writes are serialized. Go performs the authoritative bind.
private fun AppSettings.checkMcpPort(port: Int) {
    require(port in 1024..65535)
    require(ExternalControllerSettings.effectiveSettingsConflictError(
        overrideJson, policyGroupsEnabled, mixedPort, allowLan, externalController, port,
    ) == null)
    try {
        ServerSocket(port, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { }
    } catch (_: IOException) {
        throw AgentFailure(AgentError.PORT_CONFLICT)
    }
}

internal suspend fun changeMcpSettings(
    transform: (RemoteMcpSettings) -> RemoteMcpSettings,
    persist: suspend ((AppSettings) -> AppSettings) -> Unit,
    reload: suspend (preserveListeners: Boolean) -> Unit,
) {
    var portEdit: Pair<RemoteMcpSettings, RemoteMcpSettings>? = null
    persist { current ->
        val previous = current.remoteMcp
        val options = transform(previous)
        if (options.localPort != previous.localPort || options.local && !previous.local) {
            current.checkMcpPort(options.localPort)
            if (options.local && previous.copy(local = true, localPort = options.localPort) == options) {
                portEdit = previous to options
            }
        }
        if (options.funnel && (!previous.funnel || options.funnelPort != previous.funnelPort)) {
            require(current.tailscale.enabled && RemoteMcp.canFunnel(options.funnelPort))
        }
        current.copy(remoteMcp = options)
    }
    try {
        reload(portEdit != null)
    } catch (failure: Throwable) {
        // A bind race may still fail after the probe. Never undo a simultaneous revocation.
        val (before, attempted) = portEdit ?: throw failure
        persist { current ->
            if (current.remoteMcp == attempted) current.copy(remoteMcp = before) else current
        }
        reload(false)
        throw failure
    }
}
