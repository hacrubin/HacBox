package com.hacrubin.hacbox.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.ActiveConnection
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.ControllerApplyOutcome
import com.hacrubin.hacbox.data.model.CoreLogEntry
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.CoreStatsSnapshot
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.PendingPolicyTemplate
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.PolicyTemplate
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.data.model.TrafficSample
import com.hacrubin.hacbox.data.model.awaitControllerReloadOutcome
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.parser.SubscriptionCompat
import com.hacrubin.hacbox.data.repo.EgressIpInfo
import com.hacrubin.hacbox.data.repo.EgressIpInspector
import com.hacrubin.hacbox.data.repo.EgressIpUiState
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.sameProbeTarget
import com.hacrubin.hacbox.data.repo.validateCandidateConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// Captured before the first native read on both monitor paths.
internal data class MonitorStamp(val core: Long, val connections: Long, val logs: Long) {
    fun acceptsConnections(now: MonitorStamp) = core == now.core && connections == now.connections
    fun acceptsLogs(now: MonitorStamp) = core == now.core && logs == now.logs
}

// Both ownership changes and publishing run under the ring lock. A cancelled
// worker which already passed delay() cannot clear the next session's job.
internal class LogFlushScheduler(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val waitMs: Long = 180L,
) {
    private var pending: Job? = null

    fun reset() = synchronized(lock) {
        pending?.cancel()
        pending = null
    }

    fun schedule(publish: () -> Unit) = synchronized(lock) {
        if (pending != null) return@synchronized
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            delay(waitMs)
            synchronized(lock) {
                if (pending === coroutineContext[Job]) {
                    pending = null
                    publish()
                }
            }
        }
        pending = job
        job.start()
        Unit
    }
}

private val urlTestFailurePattern = Regex(
    "(configuration|core setup|core startup|outbound selection|test URL|DNS lookup|" +
        "proxy setup|proxy connection|proxy handshake|QUIC setup|target TLS|HTTP request|HTTP response): " +
        "(failed|timeout|cancelled|connection refused|unreachable|certificate rejected|connection closed)",
)

internal fun urlTestFailureDetail(message: String?): String =
    message?.takeIf(urlTestFailurePattern::matches) ?: "probe failed"

// The compiler blocks an orphaned node at runtime. Reject the edit while the
// user can still change the filter, without rejecting a deliberate block.
internal fun losesSelectedProxy(group: PolicyGroupDto, compiled: TopologyCompileResultDto): Boolean {
    val selected = group.selected.trim()
    return (selected.startsWith("node:") || selected.startsWith("node_")) &&
        compiled.desiredSelections[group.tag.trim()] == "block"
}

internal class StartupSelectionCoordinator {
    private val lock = Any()
    private val pending = LinkedHashMap<String, String>()
    private var startupSelectionsApplied = false

    fun onStarting() {
        synchronized(lock) {
            pending.clear()
            startupSelectionsApplied = false
        }
    }

    fun onStopped() {
        synchronized(lock) {
            pending.clear()
            startupSelectionsApplied = false
        }
    }

    fun applyStartupSelections(
        desiredSelections: Map<String, String>,
        apply: (Map<String, String>) -> Unit,
    ) {
        synchronized(lock) {
            val effective = if (pending.isEmpty()) {
                desiredSelections
            } else {
                desiredSelections + pending
            }
            pending.clear()
            try {
                if (effective.isNotEmpty()) {
                    apply(effective)
                }
            } finally {
                startupSelectionsApplied = true
            }
        }
    }

    fun trySelectLiveBeforePersist(
        groupTag: String,
        targetTag: String,
        coreState: () -> CoreState,
        isRunning: () -> Boolean,
        selectLive: (String, String) -> Result<Unit>,
    ): Result<Boolean> = synchronized(lock) {
        if (!isRunning()) {
            return Result.success(false)
        }
        val res = selectLive(groupTag, targetTag)
        if (res.isFailure) {
            return Result.failure(res.exceptionOrNull() ?: IllegalStateException("selectOutbound failed"))
        }
        if (coreState() == CoreState.STARTING && !startupSelectionsApplied) {
            pending[groupTag] = targetTag
        }
        Result.success(true)
    }

    fun recordPendingOrSelectLiveAfterPersist(
        groupTag: String,
        targetTag: String,
        coreState: () -> CoreState,
        isRunning: () -> Boolean,
        selectLive: (String, String) -> Result<Unit>,
    ): Result<Boolean> = synchronized(lock) {
        if (isRunning()) {
            val res = selectLive(groupTag, targetTag)
            if (res.isFailure) {
                return Result.failure(res.exceptionOrNull() ?: IllegalStateException("selectOutbound failed"))
            }
            if (coreState() == CoreState.STARTING && !startupSelectionsApplied) {
                pending[groupTag] = targetTag
            }
            return Result.success(true)
        }
        if (coreState() == CoreState.STARTING && !startupSelectionsApplied) {
            pending[groupTag] = targetTag
        }
        Result.success(false)
    }

    internal fun pendingSnapshot(): Map<String, String> = synchronized(lock) {
        LinkedHashMap(pending)
    }
}

internal class ProfileTestTracker {
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val activeTasks = HashMap<Long, MutableSet<Long>>()
    // An older slow timeout must not overwrite a new success, even after the
    // newer task finishes. Removing its owner never revives an earlier one.
    private val writers = HashMap<Long, Long>()

    fun canWrite(taskId: Long, profileId: Long): Boolean = synchronized(lock) {
        writers[profileId] == taskId
    }
    private val _testingProfileIds = MutableStateFlow<Set<Long>>(emptySet())
    val testingProfileIds: StateFlow<Set<Long>> = _testingProfileIds.asStateFlow()

    private fun publishLocked() {
        if (activeTasks.isEmpty()) {
            _testingProfileIds.value = emptySet()
            return
        }
        val union = HashSet<Long>()
        for (ids in activeTasks.values) {
            union.addAll(ids)
        }
        _testingProfileIds.value = union
    }

    fun start(ids: Collection<Long>): Long = synchronized(lock) {
        val taskId = seq.incrementAndGet()
        if (ids.isNotEmpty()) {
            activeTasks[taskId] = HashSet(ids)
            ids.forEach { writers[it] = taskId }
            publishLocked()
        }
        taskId
    }

    fun markDone(taskId: Long, doneIds: Collection<Long>) {
        if (doneIds.isEmpty()) return
        synchronized(lock) {
            val cur = activeTasks[taskId] ?: return
            var removed = false
            for (id in doneIds) {
                if (cur.remove(id)) removed = true
            }
            if (cur.isEmpty()) activeTasks.remove(taskId)
            if (removed) publishLocked()
        }
    }

    fun finish(taskId: Long) = synchronized(lock) {
        writers.entries.removeAll { it.value == taskId }
        if (activeTasks.remove(taskId) != null) {
            publishLocked()
        }
    }
}

// Keep the O(groups * members) copy outside the lifecycle lock. Only touch
// groups that contain the probed outbound or resolve through that outbound.
internal fun mergeProbeDelays(
    groups: List<OutboundGroupSnapshot>,
    batch: Map<String, Int>,
): List<OutboundGroupSnapshot> {
    if (batch.isEmpty()) return groups
    return groups.map { group ->
        var delays: MutableMap<String, Int>? = null
        fun apply(tag: String) {
            val value = batch[tag] ?: return
            if (group.delays[tag] == value) return
            val target = delays ?: LinkedHashMap(group.delays).also { delays = it }
            target[tag] = value
        }
        group.all.forEach(::apply)
        group.delays.keys.forEach(::apply)
        apply(group.resolved)
        val resolved = batch[group.resolved] ?: group.delayMs
        if (delays == null && resolved == group.delayMs) group
        else group.copy(delays = delays ?: group.delays, delayMs = resolved)
    }
}

internal class PolicyTestTracker {
    private val owners = mutableMapOf<String, Any>()
    private val _tags = MutableStateFlow<Set<String>>(emptySet())
    val tags = _tags.asStateFlow()

    @Synchronized fun start(tag: String): Any? {
        if (tag in owners) return null
        val owner = Any()
        owners[tag] = owner
        _tags.value = owners.keys.toSet()
        return owner
    }

    @Synchronized fun finish(tag: String, owner: Any) {
        if (owners[tag] !== owner) return
        owners.remove(tag)
        _tags.value = owners.keys.toSet()
    }

    @Synchronized fun reset() {
        owners.clear()
        _tags.value = emptySet()
    }
}

// The service computes these from the exact rows used to build the running box.
// Keep only digests here, not a second long-lived copy of connection credentials.
internal fun ProxyProfileEntity.probeIdentity(
    digest: java.security.MessageDigest = java.security.MessageDigest.getInstance("SHA-256"),
): ByteArray {
    digest.reset()
    for (part in listOf(groupId.toString(), protocol, server, serverPort.toString(), configJson)) {
        digest.update(part.toByteArray())
        digest.update(0.toByte())
    }
    return digest.digest()
}

internal class ProbeRun(
    val generation: Long,
    val identities: Map<Long, ByteArray>,
    val activeId: Long,
) {
    fun matches(profile: ProxyProfileEntity): Boolean =
        identities[profile.id]?.contentEquals(profile.probeIdentity()) == true
}

internal suspend fun commitProbeBatch(
    persist: suspend () -> Unit,
    onFailure: suspend (Exception) -> Unit,
    onCommitted: () -> Unit,
) {
    repeat(3) { attempt ->
        try {
            persist()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (attempt == 2) return onFailure(failure)
            delay(30L * (attempt + 1))
            return@repeat
        }
        return onCommitted()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun <K, V> consumeBatchedChannel(
    channel: Channel<Pair<K, V>>,
    windowMs: Long = 150L,
    onBatch: suspend (Map<K, V>) -> Unit,
) {
    while (true) {
        val first = channel.receiveCatching().getOrNull() ?: return
        val batch = linkedMapOf(first)
        val start = System.nanoTime()
        while (true) {
            val remaining = windowMs - (System.nanoTime() - start) / 1_000_000L
            if (remaining <= 0L) break
            // Selection is atomic. Never cancel a receive after it has claimed a result.
            val next = select<Pair<K, V>?> {
                channel.onReceiveCatching { it.getOrNull() }
                onTimeout(remaining) { null }
            } ?: break
            batch[next.first] = next.second
        }
        withContext(NonCancellable) { onBatch(batch) }
    }
}

class CoreController(
    private val repository: HacBoxRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settingsWriteDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val egressScheduler = Dispatchers.IO.limitedParallelism(1)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val networkEventDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val settingsWriteMutex = Mutex()
    private val settingsCommitSeq = AtomicLong(0L)
    private val tailscaleAuthEpoch = AtomicLong(0L)
    private val tailscaleExitEpoch = AtomicLong(0L)
    internal val pendingPolicyTemplate = PendingPolicyTemplate()

    internal fun currentSettingsRevision(): Long = settingsCommitSeq.get()
    internal fun currentTailscaleAuthEpoch(): Long = tailscaleAuthEpoch.get()
    internal fun currentTailscaleExitEpoch(): Long = tailscaleExitEpoch.get()

    private val _coreState = MutableStateFlow(CoreState.STOPPED)
    val coreState: StateFlow<CoreState> = _coreState.asStateFlow()

    private val _activeControllerStatus = MutableStateFlow(ActiveControllerStatus())
    val activeControllerStatus: StateFlow<ActiveControllerStatus> = _activeControllerStatus.asStateFlow()

    private val _tailscaleStatus = MutableStateFlow(com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot())
    val tailscaleStatus: StateFlow<com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot> = _tailscaleStatus.asStateFlow()

    internal data class AppliedNativeController(
        val active: Boolean = false,
        val port: Int = 0,
        val dashboardReady: Boolean = false,
        val secret: String = "",
        val runEpoch: Long = 0L,
        val credentialVersion: Long = 0L,
    )

    private val nativeCredentialSeq = AtomicLong(0L)
    private val _appliedNativeController = MutableStateFlow(AppliedNativeController())
    internal val appliedNativeController: StateFlow<AppliedNativeController> = _appliedNativeController.asStateFlow()

    init {
        CoreBridge.preInitLogListener = { level, message ->
            if (hasLogObservers()) {
                appendLog(level, message)
            } else {
                synchronized(logLock) {
                    if (!hasLogObservers()) _logCount.value = CoreBridge.preInitLogCount()
                }
            }
        }
    }

    private val _activeProfileId = MutableStateFlow(-1L)
    val activeProfileId: StateFlow<Long> = _activeProfileId.asStateFlow()

    private val _activeProfileName = MutableStateFlow("")
    val activeProfileName: StateFlow<String> = _activeProfileName.asStateFlow()

    private val _connectedSinceMs = MutableStateFlow(0L)
    val connectedSinceMs: StateFlow<Long> = _connectedSinceMs.asStateFlow()

    private val _stats = MutableStateFlow(CoreStatsSnapshot())
    val stats: StateFlow<CoreStatsSnapshot> = _stats.asStateFlow()

    private val _trafficSample = MutableStateFlow(TrafficSample())
    val trafficSample: StateFlow<TrafficSample> = _trafficSample.asStateFlow()

    private val _trafficHistory = MutableStateFlow<List<TrafficSample>>(List(40) { TrafficSample() })
    val trafficHistory: StateFlow<List<TrafficSample>> = _trafficHistory.asStateFlow()

    private val _connections = MutableStateFlow<List<ActiveConnection>>(emptyList())
    val connections: StateFlow<List<ActiveConnection>> = _connections.asStateFlow()

    private val _activeConnectionCount = MutableStateFlow(0)
    val activeConnectionCount: StateFlow<Int> = _activeConnectionCount.asStateFlow()

    private val _logs = MutableStateFlow<List<CoreLogEntry>>(emptyList())
    val logs: StateFlow<List<CoreLogEntry>> = _logs.asStateFlow()

    private val _logCount = MutableStateFlow(0)
    val logCount: StateFlow<Int> = _logCount.asStateFlow()

    private val connectionsLock = Any()
    private val connectionsEpoch = AtomicLong(0L)

    private val logLock = Any()
    private val logRing = ArrayDeque<CoreLogEntry>(MAX_LOG_ENTRIES)
    private val logSeq = AtomicLong(0L)
    private val logSessionGen = AtomicLong(0L)
    private val logFlush = LogFlushScheduler(scope, logLock)
    private val logObserverCount = AtomicInteger(0)

    @Volatile
    private var monitorWakeCallback: (() -> Unit)? = null

    @Volatile
    private var linkChangeDebounceJob: Job? = null

    @Volatile
    private var tailscalePollJob: Job? = null
    private val tailscaleWatcherLock = Any()
    private val tailscaleReadMutex = Mutex()

    private val profileTestTracker = ProfileTestTracker()
    val testingProfileIds: StateFlow<Set<Long>> = profileTestTracker.testingProfileIds

    private val _runtimeGroups = MutableStateFlow<List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>>(emptyList())
    val runtimeGroups: StateFlow<List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>> = _runtimeGroups.asStateFlow()

    private val policyTests = PolicyTestTracker()
    val testingGroupTags = policyTests.tags
    private val probeLock = Any()
    @Volatile private var probeRun: ProbeRun? = null

    private fun invalidateProbes() = synchronized(probeLock) {
        probeRun = null
        policyTests.reset()
    }

    private fun isCurrent(run: ProbeRun?) =
        run != null && run === probeRun && _coreState.value == CoreState.RUNNING

    private fun refreshProbeGroups(run: ProbeRun?) {
        if (!isCurrent(run)) return
        val fresh = CoreBridge.getOutboundGroups()
        synchronized(probeLock) {
            if (isCurrent(run)) _runtimeGroups.value = fresh
        }
    }

    private suspend fun reportProbeStoreFailure(e: Exception) {
        val lang = runCatching { repository.settings.current().language }
            .getOrDefault(com.hacrubin.hacbox.data.model.AppLanguage.SYSTEM)
        val strings = com.hacrubin.hacbox.ui.i18n.resolveStrings(lang)
        onServiceError(strings.probeStoreFailed(e.javaClass.simpleName))
    }

    private suspend fun reportProbeFailure(e: Exception) {
        val lang = runCatching { repository.settings.current().language }
            .getOrDefault(com.hacrubin.hacbox.data.model.AppLanguage.SYSTEM)
        val strings = com.hacrubin.hacbox.ui.i18n.resolveStrings(lang)
        onServiceError(strings.probeTaskFailed(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName))
    }

    private suspend fun persistProbes(
        taskId: Long,
        entries: List<Pair<ProxyProfileEntity, Int>>,
    ) = commitProbeBatch(
        persist = { repository.updateLatencies(entries) { profileTestTracker.canWrite(taskId, it) } },
        onFailure = ::reportProbeStoreFailure,
        onCommitted = { profileTestTracker.markDone(taskId, entries.map { it.first.id }) },
    )

    private val _egressTargetGroupTag = MutableStateFlow<String?>(null)
    val egressTargetGroupTag: StateFlow<String?> = _egressTargetGroupTag.asStateFlow()

    fun setEgressTargetGroup(tag: String?) {
        val clean = tag?.trim()?.takeIf { it.isNotEmpty() }
        if (_egressTargetGroupTag.value != clean) {
            _egressTargetGroupTag.value = clean
            routeEpoch.incrementAndGet()
            refreshEgressIp(force = true, delayMs = 0L, evictPools = true)
        }
    }

    private val groupTestLock = Any()
    private val groupTestExecMutex = Mutex()
    @Volatile
    private var groupTestJob: Job? = null

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _egressIpState = MutableStateFlow(EgressIpUiState())
    val egressIpState: StateFlow<EgressIpUiState> = _egressIpState.asStateFlow()

    private val _lastDirectCountryCode = MutableStateFlow("")
    val lastDirectCountryCode: StateFlow<String> = _lastDirectCountryCode.asStateFlow()

    private data class CachedEgressEntry(
        val info: EgressIpInfo,
        val storedAtMs: Long,
    )

    private val egressCache = ConcurrentHashMap<String, CachedEgressEntry>()

    @Volatile
    private var egressIpJob: Job? = null

    @Volatile
    private var egressRetryJob: Job? = null

    @Volatile
    private var lastEgressProbeKey: String? = null

    @Volatile
    private var inFlightProbeKey: String? = null

    @Volatile
    private var lastEgressSuccessMs: Long = 0L

    @Volatile
    private var lastNetworkSignature: String? = null

    @Volatile
    private var physicalNetworkMonitor: PhysicalNetworkMonitor? = null

    private val egressProbeSeq = AtomicLong(0L)
    private val coreEpoch = AtomicLong(0L)
    private val hostEpoch = AtomicLong(0L)
    private val routeEpoch = AtomicLong(0L)
    private val appForeground = AtomicBoolean(false)
    private val dashboardVisible = AtomicBoolean(false)
    private val pendingEgressResync = AtomicBoolean(false)
    private val networkMonitorBound = AtomicBoolean(false)
    private val networkBaselineSeen = AtomicBoolean(false)
    private val selectionCoordinator = StartupSelectionCoordinator()

    val coreVersion: String get() = CoreBridge.version()
    val singBoxVersion: String get() = CoreBridge.singBoxVersion()

    /**
     * Releases non-essential UI memory caches on system trim signals without clearing
     * currently displayed state (e.g. visible egress IP card). Safe to call off main thread.
     */
    fun trimUiCaches(aggressive: Boolean) {
        synchronized(connectionsLock) {
            if (!hasConnectionObservers()) _connections.value = emptyList()
        }
        synchronized(logLock) {
            if (!hasLogObservers()) {
                logRing.clear()
                _logs.value = emptyList()
            }
        }
        val now = System.currentTimeMillis()
        val keepKey = lastEgressProbeKey
        val iter = egressCache.entries.iterator()
        while (iter.hasNext()) {
            val (key, entry) = iter.next()
            val expired = now - entry.storedAtMs >= EGRESS_CACHE_TTL_MS
            if (expired || (aggressive && key != keepKey)) {
                iter.remove()
            }
        }
    }

    fun bindNetworkMonitor(context: Context) {
        if (!networkMonitorBound.compareAndSet(false, true)) return
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val monitor = PhysicalNetworkMonitor(
            cm = cm,
            dispatch = { block ->
                scope.launch(networkEventDispatcher) { block() }
            },
            probeKernelDefaultLocalAddr = { PhysicalNetworkMonitor.probeDefaultPhysicalLocalAddress() },
            onBestNetworkChanged = { network, knownLp, knownCaps, source ->
                val caps = knownCaps ?: runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                if (!PhysicalNetworkMonitor.isPhysicalInternetCapabilities(caps)) return@PhysicalNetworkMonitor
                val lp = knownLp ?: runCatching { cm.getLinkProperties(network) }.getOrNull()
                val sig = buildNetworkSignature(network, caps, lp)
                val prev = lastNetworkSignature
                lastNetworkSignature = sig
                val hadBaseline = networkBaselineSeen.getAndSet(true)
                if (hadBaseline && prev != sig) {
                    if (source.endsWith("link-properties")) {
                        // Debounce transient 5G/IPv6 RA link-property bursts before probing external IP endpoints
                        linkChangeDebounceJob?.cancel()
                        linkChangeDebounceJob = scope.launch {
                            delay(LINK_CHANGE_DEBOUNCE_MS)
                            onHostNetworkChanged("link-changed")
                        }
                    } else {
                        linkChangeDebounceJob?.cancel()
                        linkChangeDebounceJob = null
                        onHostNetworkChanged(source)
                    }
                }
            },
            onBestNetworkLost = { network ->
                val prev = lastNetworkSignature ?: return@PhysicalNetworkMonitor
                if (prev.startsWith("${network.networkHandle}:")) {
                    lastNetworkSignature = null
                    onHostNetworkChanged("lost")
                }
            },
        )
        val initialNet = monitor.resolveBestPhysicalNetwork()
        if (monitor.register(initialNet)) {
            physicalNetworkMonitor = monitor
        } else {
            networkMonitorBound.set(false)
        }
    }

    private fun buildNetworkSignature(
        network: Network,
        caps: NetworkCapabilities?,
        lp: LinkProperties?,
    ): String {
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cell"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "eth"
            else -> "other"
        }
        val addrs = lp?.linkAddresses
            ?.mapNotNull { it.address?.hostAddress?.substringBefore('%') }
            ?.filterNot { it.startsWith("fe80:", ignoreCase = true) || it == "127.0.0.1" || it == "::1" }
            ?.sorted()
            ?.joinToString(",")
            .orEmpty()
        return "${network.networkHandle}:$transport:$addrs"
    }

    /**
     * FlClash-aligned host network epoch bump (Wi-Fi <-> 5G / link IP / hotspot changes).
     */
    fun onHostNetworkChanged(@Suppress("UNUSED_PARAMETER") reason: String) {
        hostEpoch.incrementAndGet()
        egressCache.clear()
        _lastDirectCountryCode.value = ""
        EgressIpInspector.evictConnections()
        if (appForeground.get() && dashboardVisible.get()) {
            refreshEgressIp(force = false, delayMs = 600L, evictPools = true)
        } else {
            pendingEgressResync.set(true)
        }
    }

    /**
     * Mirrors FlClash's appVisibleProvider + markResumed():
     * pauses retry timers in background and refreshes automatically on foreground resume
     * when route/network moved, previous probe failed, or cached IP is stale (> 60s).
     */
    fun setMonitorWakeCallback(callback: (() -> Unit)?) {
        monitorWakeCallback = callback
    }

    fun isAppForeground(): Boolean = appForeground.get()

    fun hasLogObservers(): Boolean = logObserverCount.get() > 0

    private fun nextLogSessionLocked(): Long {
        logFlush.reset()
        return logSessionGen.incrementAndGet()
    }

    fun attachLogObserver() {
        val gen = synchronized(logLock) {
            if (logObserverCount.incrementAndGet() != 1) return
            nextLogSessionLocked()
        }
        scope.launch {
            val buffered = CoreBridge.getRecentLogs()
            synchronized(logLock) {
                if (!hasLogObservers() || logSessionGen.get() != gen) return@launch
                logRing.clear()
                for (entry in buffered) {
                    if (logRing.size >= MAX_LOG_ENTRIES) logRing.removeFirst()
                    logRing.addLast(entry.copy(id = logSeq.incrementAndGet()))
                }
                CoreBridge.setLogStreamEnabled(true)
                _logs.value = ArrayList(logRing)
                _logCount.value = logRing.size
            }
        }
    }

    fun detachLogObserver() {
        synchronized(logLock) {
            if (!hasLogObservers() || logObserverCount.decrementAndGet() != 0) return
            nextLogSessionLocked()
            CoreBridge.setLogStreamEnabled(false)
            logRing.clear()
            _logs.value = emptyList()
        }
    }

    fun setAppForeground(foreground: Boolean) {
        val prev = appForeground.getAndSet(foreground)
        if (foreground && !prev) {
            monitorWakeCallback?.invoke()
        }
        if (foreground && _coreState.value == CoreState.RUNNING) {
            syncTailscaleWatcher()
        } else if (!foreground) {
            stopTailscaleWatcher()
        }
        scope.launch(egressScheduler) {
            if (!foreground) {
                egressRetryJob?.cancel()
                egressRetryJob = null
                return@launch
            }
            if (!prev) {
                refreshEgressIpIfNeededLocked(onResume = true)
            }
        }
    }

    /**
     * Mirrors FlClash's RoutedProbe watch/unwatch on the Dashboard IP card.
     */
    fun setDashboardVisible(visible: Boolean) {
        val prev = dashboardVisible.getAndSet(visible)
        if (visible && !prev) {
            monitorWakeCallback?.invoke()
        }
        scope.launch(egressScheduler) {
            if (!visible) {
                egressRetryJob?.cancel()
                egressRetryJob = null
                return@launch
            }
            if (!prev || pendingEgressResync.get()) {
                refreshEgressIpIfNeededLocked(onResume = false)
            }
        }
    }

    private suspend fun refreshEgressIpIfNeededLocked(onResume: Boolean) {
        val existing = _egressIpState.value
        val isStale = lastEgressSuccessMs > 0L &&
            (System.currentTimeMillis() - lastEgressSuccessMs) >= EGRESS_RESUME_STALE_MS
        val staleOnResume = onResume && isStale
        if (!dashboardVisible.get()) {
            if (staleOnResume || existing.info == null || existing.error != null) {
                pendingEgressResync.set(true)
            }
            return
        }
        val wasPending = pendingEgressResync.getAndSet(false)
        val forceStale = (onResume || wasPending) && isStale
        val needsResync = wasPending ||
            existing.info == null ||
            existing.error != null ||
            staleOnResume
        if (needsResync) {
            scheduleEgressIpProbeLocked(
                force = forceStale || existing.error != null,
                delayMs = if (onResume) 180L else 0L,
                evictPools = forceStale || existing.error != null,
                retryStep = 0,
            )
        } else {
            // Still verify against current route stamp (detects profile/mode/network changes while off-tab)
            scheduleEgressIpProbeLocked(force = false, delayMs = 0L, evictPools = false, retryStep = 0)
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    fun start(context: Context) {
        _lastError.value = null
        HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_START)
    }

    fun stop(context: Context) {
        _coreState.value = CoreState.STOPPING
        HacBoxVpnService.stopService(context)
    }

    fun reloadIfRunning(context: Context) {
        routeEpoch.incrementAndGet()
        if (_coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING) {
            HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_RELOAD)
        }
    }

    /**
     * Triggers a live reload when the VPN service is active and waits for the service to confirm
     * the new runtime epoch (or report rejection/stop) before callers release file backups.
     */
    suspend fun reloadAndAwaitIfRunning(context: Context): Boolean {
        val appCtx = context.applicationContext
        val wasRunning = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
        if (!wasRunning) return true
        val startEpoch = _activeControllerStatus.value.runEpoch
        val targetRevision = settingsWriteMutex.withLock {
            settingsCommitSeq.incrementAndGet()
        }
        reloadIfRunning(appCtx)
        val outcome = com.hacrubin.hacbox.data.model.awaitControllerReloadOutcome(
            activeControllerStatusFlow = _activeControllerStatus,
            coreStateFlow = _coreState,
            startEpoch = startEpoch,
            targetRevision = targetRevision,
            expectation = null,
        )
        return outcome == com.hacrubin.hacbox.data.model.ControllerApplyOutcome.APPLIED_LIVE
    }

    /**
     * Serializes rapid UI settings updates (e.g. toggling multiple Per-App checkboxes)
     * on a single-lane FIFO dispatcher so writes never reorder ahead of or behind a subsequent VPN reload.
     */
    fun updateSettingsQueued(transform: (com.hacrubin.hacbox.data.model.AppSettings) -> com.hacrubin.hacbox.data.model.AppSettings) {
        scope.launch(settingsWriteDispatcher) {
            settingsWriteMutex.withLock {
                repository.settings.update(transform)
                settingsCommitSeq.incrementAndGet()
            }
        }
    }

    /**
     * Serializes a core-affecting settings update under [settingsWriteMutex], bumps the monotonic
     * commit revision, and reloads the running VPN so runtime rollback tracking always distinguishes
     * prior revisions from subsequent attempts.
     */
    fun updateSettingsAndReload(
        context: Context,
        transform: (com.hacrubin.hacbox.data.model.AppSettings) -> com.hacrubin.hacbox.data.model.AppSettings,
    ) {
        val appCtx = context.applicationContext
        scope.launch(settingsWriteDispatcher) {
            settingsWriteMutex.withLock {
                repository.settings.update(transform)
                settingsCommitSeq.incrementAndGet()
            }
            reloadIfRunning(appCtx)
        }
    }

    /**
     * Waits for any queued settings writes to commit to DataStore in strict FIFO order, then reloads the running tunnel.
     */
    fun reloadAfterSettingsCommit(context: Context) {
        val appCtx = context.applicationContext
        scope.launch(settingsWriteDispatcher) {
            settingsWriteMutex.withLock {
                reloadIfRunning(appCtx)
            }
        }
    }

    suspend fun updateSettingsSync(
        transform: (com.hacrubin.hacbox.data.model.AppSettings) -> com.hacrubin.hacbox.data.model.AppSettings,
    ) {
        settingsWriteMutex.withLock {
            repository.settings.update(transform)
            settingsCommitSeq.incrementAndGet()
        }
    }

    /**
     * Persists a settings update and, if the core is running/starting, reloads it and waits until
     * the VPN service publishes a newer runtime epoch at or after this commit revision AND confirms
     * the expected controller endpoint/origin is actually active (never mistaking fallback/degraded
     * VPN startup for a live endpoint).
     */
    suspend fun updateSettingsAndAwaitReload(
        context: Context,
        expectation: com.hacrubin.hacbox.data.model.ControllerExpectation? = null,
        transform: (com.hacrubin.hacbox.data.model.AppSettings) -> com.hacrubin.hacbox.data.model.AppSettings,
    ): com.hacrubin.hacbox.data.model.ControllerApplyOutcome {
        val startEpoch = _activeControllerStatus.value.runEpoch
        val wasRunning = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
        val targetRevision = settingsWriteMutex.withLock {
            repository.settings.update(transform)
            settingsCommitSeq.incrementAndGet()
        }
        if (!wasRunning) return com.hacrubin.hacbox.data.model.ControllerApplyOutcome.SAVED_STOPPED
        reloadIfRunning(context)
        return com.hacrubin.hacbox.data.model.awaitControllerReloadOutcome(
            activeControllerStatusFlow = _activeControllerStatus,
            coreStateFlow = _coreState,
            startEpoch = startEpoch,
            targetRevision = targetRevision,
            expectation = expectation,
        )
    }

    // Both the Tools badge and dashboard stats consume the same accepted count.
    private fun publishConnectionCountLocked(count: Int, stats: CoreStatsSnapshot = _stats.value) {
        _activeConnectionCount.value = count
        _stats.value = if (stats.activeConnections == count) stats else stats.copy(activeConnections = count)
    }

    private fun beginCoreEpoch(): Long = synchronized(connectionsLock) {
        _connections.value = emptyList()
        publishConnectionCountLocked(0)
        coreEpoch.incrementAndGet()
    }

    fun hasConnectionObservers(): Boolean = _connections.subscriptionCount.value > 0

    suspend fun refreshConnectionsSuspend(): List<ActiveConnection> {
        if (_coreState.value != CoreState.RUNNING) return emptyList()
        val startCoreEpoch = coreEpoch.get()
        val startConnEpoch = connectionsEpoch.get()
        val conns = withContext(Dispatchers.IO) { CoreBridge.getConnections() }
        synchronized(connectionsLock) {
            if (_coreState.value != CoreState.RUNNING ||
                coreEpoch.get() != startCoreEpoch ||
                connectionsEpoch.get() != startConnEpoch
            ) {
                return emptyList()
            }
            if (hasConnectionObservers()) {
                _connections.value = conns
            }
            publishConnectionCountLocked(conns.size)
        }
        return conns
    }

    fun refreshConnectionsNow() {
        if (_coreState.value != CoreState.RUNNING) return
        scope.launch { refreshConnectionsSuspend() }
    }

    private val appTrafficFlushRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val appTrafficClearRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    internal val appTrafficResetGen = java.util.concurrent.atomic.AtomicLong(0L)
    internal val trafficDbMutex = kotlinx.coroutines.sync.Mutex()

    fun flushAppTrafficNow() {
        if (_coreState.value != CoreState.RUNNING) return
        appTrafficFlushRequested.set(true)
    }

    internal fun consumeAppTrafficFlushRequest(): Boolean =
        appTrafficFlushRequested.getAndSet(false)

    fun notifyAppTrafficCleared() {
        appTrafficResetGen.incrementAndGet()
        appTrafficClearRequested.set(true)
    }

    internal fun consumeAppTrafficClearRequest(): Boolean =
        appTrafficClearRequested.getAndSet(false)

    // Every operation that reads a node and publishes its identity must exclude
    // subscription replacement and deletion until commit. Wait for reload outside.
    private suspend fun <T> withConfigurationWrite(action: suspend () -> T): T =
        settingsWriteMutex.withLock { repository.configurationMutex.withLock { action() } }

    internal suspend fun applyAgentSettings(
        context: Context,
        expected: AppSettings,
        next: AppSettings,
        dryRun: Boolean,
        backup: () -> Unit,
        authorize: () -> Unit,
        overrideWarnings: MutableList<String>? = null,
    ) = withConfigurationWrite {
        repository.settings.withWriteLock { live, publish ->
            check(live == expected)
            // An override can be edited while dormant. Validate its future RULE
            // graph under the same locks as the live candidate and publication.
            if (live.overrideJson != next.overrideJson || overrideWarnings != null) {
                repository.validateCandidateConfig(
                    context, next.copy(policyGroupsEnabled = true, outboundMode = OutboundMode.RULE),
                    verifyPolicy = true, overrideWarnings = overrideWarnings, allowMissingOverrideNodes = false,
                ).checkedAgentConfig()
            }
            repository.validateCandidateConfig(
                context, next, requireNodeForPreview = true,
                verifyPolicy = next.policyGroupsEnabled && (
                    !live.policyGroupsEnabled || live.outboundMode != next.outboundMode ||
                        live.activeRoutingProfileId != next.activeRoutingProfileId
                ),
            ).checkedAgentConfig()
            backup()
            if (!dryRun) {
                authorize()
                publish(next)
                settingsCommitSeq.incrementAndGet()
            }
            Unit
        }
    }

    internal suspend fun selectAgentNode(
        context: Context,
        expected: com.hacrubin.hacbox.data.model.AppSettings,
        target: ProxyProfileEntity,
        dryRun: Boolean,
        authorize: () -> Unit,
        beforeCommit: suspend (Triple<String, String, Long>?) -> Unit,
    ): Boolean = withConfigurationWrite {
        val current = repository.settings.current()
        require(current == expected && current.outboundMode != OutboundMode.DIRECT)
        require(repository.getProfile(target.id)?.sameProbeTarget(target) == true)
        val candidate = current.copy(
            selectedProfileId = target.id,
            selectedGroupId = target.groupId,
            lastProfileByGroup = current.lastProfileByGroup + (target.groupId to target.id),
        )
        val sync = resolvePrimarySelectorSyncTarget(candidate, target, target.groupId, forceSelect = true).getOrThrow()
        val group = repository.getProfile(current.selectedProfileId)?.groupId ?: current.selectedGroupId
        val canSwitch = group == target.groupId && sync != null &&
            CoreBridge.getOutboundGroups().any { it.tag == sync.first && "node_${target.id}" in it.all }
        if (!canSwitch) {
            validateAndBuildCandidateConfig(
                context, candidate, requireNodeForPreview = true, overridePolicySelection = sync,
            ).checkedAgentConfig()
        }
        if (dryRun) return@withConfigurationWrite !canSwitch
        beforeCommit(sync)
        if (canSwitch) check(tryHotSwitchPrimaryNode(target, group, authorize))
        else if (sync != null) repository.updatePolicyGroupSelection(sync.first, sync.second, sync.third)
        repository.settings.update { latest ->
            latest.copy(
                selectedProfileId = target.id,
                selectedGroupId = target.groupId,
                lastProfileByGroup = latest.lastProfileByGroup + (target.groupId to target.id),
            )
        }
        settingsCommitSeq.incrementAndGet()
        !canSwitch
    }

    fun selectProfile(context: Context, profileId: Long, groupId: Long) {
        val appCtx = context.applicationContext
        scope.launch(settingsWriteDispatcher) {
            var needsReload = false
            val committed = withConfigurationWrite {
                val latest = repository.settings.current()
                if (latest.outboundMode == OutboundMode.DIRECT) return@withConfigurationWrite false
                val prevProfile = if (latest.selectedProfileId > 0L) repository.getProfile(latest.selectedProfileId) else null
                val prevGroupId = prevProfile?.groupId?.takeIf { it > 0L } ?: latest.selectedGroupId
                val target = repository.getProfile(profileId) ?: return@withConfigurationWrite false
                val targetGroupId = target.groupId.takeIf { it > 0L } ?: groupId
                val sameGroup = prevGroupId > 0L && prevGroupId == targetGroupId

                // 0ms selector hot-switch is evaluated strictly under settingsWriteMutex so overlapping
                // switch requests never reuse a stale active subscription ID.
                if (_coreState.value == CoreState.RUNNING && sameGroup && tryHotSwitchPrimaryNode(target, prevGroupId)) {
                    repository.settings.update {
                        it.copy(
                            selectedProfileId = profileId,
                            selectedGroupId = targetGroupId,
                            lastProfileByGroup = it.lastProfileByGroup + (targetGroupId to profileId),
                        )
                    }
                    settingsCommitSeq.incrementAndGet()
                    needsReload = false
                    return@withConfigurationWrite true
                }

                val candidate = latest.copy(
                    selectedProfileId = profileId,
                    selectedGroupId = targetGroupId,
                    lastProfileByGroup = latest.lastProfileByGroup + (targetGroupId to profileId),
                )
                val selectorSyncRes = if (latest.policyGroupsEnabled) {
                    resolvePrimarySelectorSyncTarget(candidate, target, targetGroupId, forceSelect = true)
                } else {
                    Result.success(null)
                }
                if (selectorSyncRes.isFailure) {
                    onServiceError(selectorSyncRes.exceptionOrNull()?.message ?: "Node is excluded by policy group")
                    return@withConfigurationWrite false
                }
                val selectorSync = selectorSyncRes.getOrNull()
                val live = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
                if (live) {
                    val check = validateAndBuildCandidateConfig(
                        context = appCtx,
                        candidateSettings = candidate,
                        requireNodeForPreview = false,
                        overridePolicySelection = selectorSync,
                    )
                    if (check.isFailure) {
                        onServiceError(check.exceptionOrNull()?.message ?: "Failed to switch node")
                        return@withConfigurationWrite false
                    }
                }
                repository.settings.update {
                    it.copy(
                        selectedProfileId = profileId,
                        selectedGroupId = targetGroupId,
                        lastProfileByGroup = it.lastProfileByGroup + (targetGroupId to profileId),
                    )
                }
                if (selectorSync != null) {
                    repository.updatePolicyGroupSelection(selectorSync.first, selectorSync.second, selectorSync.third)
                }
                settingsCommitSeq.incrementAndGet()
                needsReload = true
                true
            }
            if (!committed) return@launch
            routeEpoch.incrementAndGet()
            val curState = _coreState.value
            if (needsReload && (curState == CoreState.RUNNING || curState == CoreState.STARTING)) {
                HacBoxVpnService.startService(appCtx, HacBoxVpnService.ACTION_RELOAD)
            }
        }
    }

    /**
     * Activates a subscription/group from the Profiles page and binds the current outbound
     * using smart default selection (remembered node -> lowest-latency healthy node -> first real node).
     * Pre-validates the target group's effective config before persisting or reloading a running tunnel.
     */
    fun activateGroup(
        context: Context,
        groupId: Long,
        onError: ((String) -> Unit)? = null,
        onResult: (ProxyProfileEntity?) -> Unit = {},
    ) {
        val appCtx = context.applicationContext
        scope.launch(settingsWriteDispatcher) {
            var chosenProfile: ProxyProfileEntity? = null
            var outboundChanged = false
            var validationError: String? = null
            val committed = withConfigurationWrite {
                val profiles = repository.getProfilesInGroup(groupId)
                if (profiles.isEmpty()) return@withConfigurationWrite false
                val cur = repository.settings.current()
                if (cur.outboundMode == OutboundMode.DIRECT) return@withConfigurationWrite false
                val chosen = HacBoxRepository.pickDefaultProfile(profiles, cur.lastProfileByGroup[groupId])
                    ?: profiles.first()
                chosenProfile = chosen
                outboundChanged = cur.selectedProfileId != chosen.id || cur.selectedGroupId != groupId
                val candidate = cur.copy(
                    selectedProfileId = chosen.id,
                    selectedGroupId = groupId,
                    lastProfileByGroup = cur.lastProfileByGroup + (groupId to chosen.id),
                )
                val selectorSync = if (outboundChanged && cur.policyGroupsEnabled) {
                    resolvePrimarySelectorSyncTarget(candidate, chosen, groupId, forceSelect = false).getOrNull()
                } else {
                    null
                }
                val live = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
                if (outboundChanged && live) {
                    val check = validateAndBuildCandidateConfig(
                        context = appCtx,
                        candidateSettings = candidate,
                        requireNodeForPreview = false,
                        overridePolicySelection = selectorSync,
                    )
                    if (check.isFailure) {
                        val msg = check.exceptionOrNull()?.message ?: "Failed to activate subscription"
                        validationError = msg
                        onServiceError(msg)
                        return@withConfigurationWrite false
                    }
                }
                repository.settings.update {
                    it.copy(
                        selectedProfileId = chosen.id,
                        selectedGroupId = groupId,
                        lastProfileByGroup = it.lastProfileByGroup + (groupId to chosen.id),
                    )
                }
                if (selectorSync != null) {
                    repository.updatePolicyGroupSelection(selectorSync.first, selectorSync.second, selectorSync.third)
                }
                settingsCommitSeq.incrementAndGet()
                true
            }
            if (!committed) {
                validationError?.let { onError?.invoke(it) }
                if (validationError == null) {
                    onResult(null)
                }
                return@launch
            }
            if (outboundChanged) {
                routeEpoch.incrementAndGet()
            }
            if (outboundChanged && (_coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING)) {
                HacBoxVpnService.startService(appCtx, HacBoxVpnService.ACTION_RELOAD)
            }
            onResult(chosenProfile)
        }
    }

    fun setOutboundMode(context: Context, mode: OutboundMode) {
        val appCtx = context.applicationContext
        scope.launch(settingsWriteDispatcher) {
            // Keep stopped-mode switches native-free (avoid eagerly mapping libhacboxcore.so)
            // and avoid duplicate full topology compiles while running; HacBoxVpnService validates
            // pre-stop and CAS-rolls back outboundMode on live rejection.
            val changed = settingsWriteMutex.withLock {
                var updated = false
                repository.settings.update { cur ->
                    if (cur.outboundMode == mode) {
                        cur
                    } else {
                        updated = true
                        cur.copy(outboundMode = mode)
                    }
                }
                if (updated) settingsCommitSeq.incrementAndGet()
                updated
            }
            if (!changed) return@launch
            reloadIfRunning(appCtx)
            if (_coreState.value == CoreState.STOPPED) refreshEgressIp(force = false, delayMs = 0L)
        }
    }

    /**
     * FlClash-aligned egress IP & quality probe:
     * - Stamps every answer against (useProxy, outboundMode, profileId, mixedPort, coreEpoch, hostEpoch, routeEpoch)
     * - Evicts stale OkHttp keep-alive pools on route/network moves or forced refreshes
     * - Silently confirms transient route-settle failures once after 1.2s before surfacing error UI
     * - Schedules foreground-only backoff rechecks (15s -> 45s) while Dashboard is visible
     */
    fun refreshEgressIp(
        force: Boolean = false,
        delayMs: Long = 0L,
        evictPools: Boolean = force,
        retryStep: Int = 0,
    ) {
        scope.launch(egressScheduler) {
            scheduleEgressIpProbeLocked(
                force = force,
                delayMs = delayMs,
                evictPools = evictPools,
                retryStep = retryStep,
            )
        }
    }

    private suspend fun resolveEgressRouteDescriptor(
        settings: com.hacrubin.hacbox.data.model.AppSettings,
        useProxy: Boolean,
        snaps: List<OutboundGroupSnapshot>,
        chosenGroupTag: String?,
        probeHostEpoch: Long,
    ): Triple<String?, Boolean, String> {
        if (!useProxy) {
            return Triple("direct:h$probeHostEpoch", true, "direct")
        }
        if (settings.policyGroupsEnabled) {
            val chosenSnap = chosenGroupTag?.let { tag -> snaps.firstOrNull { it.tag == tag } }
            val leafTag = chosenSnap?.chain?.lastOrNull()?.ifBlank { null }
                ?: chosenSnap?.resolved?.ifBlank { null }
                ?: chosenSnap?.selected?.ifBlank { null }
                ?: ""
            if (leafTag.equals("direct", ignoreCase = true)) {
                return Triple("direct:h$probeHostEpoch", true, "direct")
            }
            if (leafTag.startsWith("node_")) {
                val pid = leafTag.removePrefix("node_").toLongOrNull()
                val profile = pid?.let { repository.getProfile(it) }
                if (profile != null) {
                    val key = "proxy:${settings.outboundMode.name}:node:${profile.id}:${profile.protocol}:${profile.server}:${profile.serverPort}:${profile.configJson.hashCode()}:h$probeHostEpoch"
                    return Triple(key, false, leafTag)
                }
            }
            return Triple(null, false, leafTag)
        }
        val profile = repository.getProfile(settings.selectedProfileId)
        val key = profile?.let {
            "proxy:${settings.outboundMode.name}:node:${it.id}:${it.protocol}:${it.server}:${it.serverPort}:${it.configJson.hashCode()}:h$probeHostEpoch"
        }
        return Triple(key, false, if (profile != null) "node_${profile.id}" else "")
    }

    private fun getFreshEgressCache(
        key: String,
        nowMs: Long,
        expectedDirect: Boolean,
    ): EgressIpInfo? {
        val entry = egressCache[key] ?: return null
        if (nowMs - entry.storedAtMs > EGRESS_CACHE_TTL_MS || entry.info.isDirect != expectedDirect) {
            egressCache.remove(key, entry)
            return null
        }
        return entry.info
    }

    private fun putEgressCache(key: String, info: EgressIpInfo, nowMs: Long) {
        if (egressCache.size >= MAX_EGRESS_CACHE_ENTRIES && !egressCache.containsKey(key)) {
            val oldest = egressCache.entries.minByOrNull { it.value.storedAtMs }?.key
            if (oldest != null) egressCache.remove(oldest)
        }
        egressCache[key] = CachedEgressEntry(info = info, storedAtMs = nowMs)
    }

    private suspend fun scheduleEgressIpProbeLocked(
        force: Boolean,
        delayMs: Long,
        evictPools: Boolean,
        retryStep: Int,
    ) {
        val settings = repository.settings.current()
        val state = _coreState.value
        val useProxy = state == CoreState.RUNNING && settings.outboundMode != OutboundMode.DIRECT
        val snaps = if (useProxy && settings.policyGroupsEnabled) _runtimeGroups.value else emptyList()
        val chosenGroupTag = if (useProxy && settings.policyGroupsEnabled) {
            val wanted = _egressTargetGroupTag.value
            when {
                !wanted.isNullOrBlank() && snaps.any { it.tag == wanted } -> wanted
                snaps.isNotEmpty() -> snaps.first().tag
                else -> {
                    val activeSubId = repository.getProfile(settings.selectedProfileId)?.groupId ?: settings.selectedGroupId
                    repository.effectivePolicyGroupsForSub(activeSubId).first.firstOrNull()?.tag
                }
            }
        } else {
            null
        }
        val probeHostEpoch = hostEpoch.get()
        val (cacheKey, expectedDirect, resolvedLeafTag) = resolveEgressRouteDescriptor(
            settings = settings,
            useProxy = useProxy,
            snaps = snaps,
            chosenGroupTag = chosenGroupTag,
            probeHostEpoch = probeHostEpoch,
        )
        val probeKey = buildString {
            append(if (useProxy) "proxy" else "direct")
            append(':').append(settings.outboundMode.name)
            append(':').append(if (settings.policyGroupsEnabled) "pg:${chosenGroupTag.orEmpty()}:$resolvedLeafTag" else "node:${if (useProxy) settings.selectedProfileId else -1L}")
            append(':').append(settings.mixedPort)
            append(":c").append(coreEpoch.get())
            append(":h").append(probeHostEpoch)
            append(":r").append(routeEpoch.get())
        }
        val existing = _egressIpState.value
        val pathFlipped = existing.info != null && existing.info.isDirect != expectedDirect
        val routeChanged = lastEgressProbeKey != null && lastEgressProbeKey != probeKey

        // Never fire non-forced background or off-tab probes; defer cleanly until Dashboard is visible
        if (!force && (!appForeground.get() || !dashboardVisible.get())) {
            pendingEgressResync.set(true)
            if (pathFlipped) {
                _egressIpState.value = EgressIpUiState(info = null, loading = false, error = null)
            }
            return
        }

        if (!force) {
            if (existing.loading && probeKey == inFlightProbeKey && egressIpJob?.isActive == true) {
                return
            }
            if (!existing.loading && probeKey == lastEgressProbeKey && existing.info != null && existing.error == null) {
                return
            }
        }

        egressRetryJob?.cancel()
        egressRetryJob = null
        egressIpJob?.cancel()
        val seq = egressProbeSeq.incrementAndGet()
        inFlightProbeKey = probeKey
        pendingEgressResync.set(false)
        val clearStaleInfo = pathFlipped || (routeChanged && useProxy)
        val cachedPreview = if (clearStaleInfo && cacheKey != null) {
            getFreshEgressCache(cacheKey, System.currentTimeMillis(), expectedDirect)
        } else {
            null
        }
        _egressIpState.value = EgressIpUiState(
            info = if (clearStaleInfo) cachedPreview else existing.info,
            loading = true,
            error = null,
        )

        egressIpJob = scope.launch {
            try {
                if (delayMs > 0L) {
                    delay(delayMs)
                }
                if (egressProbeSeq.get() != seq) return@launch
                if (evictPools || routeChanged || pathFlipped) {
                    EgressIpInspector.evictConnections()
                }
                val proxyPort = if (useProxy) settings.mixedPort.coerceIn(1024, 65535) else null
                val runInspect: suspend () -> Result<com.hacrubin.hacbox.data.repo.EgressIpInfo> = {
                    if (useProxy && !chosenGroupTag.isNullOrBlank()) {
                        val isDir = CoreBridge.isOutboundDirect(chosenGroupTag)
                        EgressIpInspector.inspect(
                            proxyPort = null,
                            isDirectOverride = isDir,
                            outboundFetcher = { url -> CoreBridge.httpGetViaOutbound(chosenGroupTag, url, 5000) },
                        )
                    } else {
                        EgressIpInspector.inspect(proxyPort = proxyPort)
                    }
                }
                var res = runInspect()

                // FlClash RoutedProbe two-stage failure confirmation:
                // a fast failure right after VPN toggle / Wi-Fi handoff may be route settling —
                // silently confirm once after 1.2s before showing error UI.
                if (res.isFailure && !force && retryStep == 0 && egressProbeSeq.get() == seq) {
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    delay(EGRESS_CONFIRM_RETRY_MS)
                    if (egressProbeSeq.get() != seq) return@launch
                    EgressIpInspector.evictConnections()
                    res = runInspect()
                }

                if (egressProbeSeq.get() != seq) return@launch
                res.fold(
                    onSuccess = { info ->
                        val nowMs = System.currentTimeMillis()
                        lastEgressProbeKey = probeKey
                        lastEgressSuccessMs = nowMs
                        if (hostEpoch.get() == probeHostEpoch) {
                            if (cacheKey != null && info.isDirect == expectedDirect) {
                                putEgressCache(cacheKey, info, nowMs)
                            }
                            if (info.isDirect) {
                                val cc = info.countryCode.trim().uppercase()
                                if (cc.length == 2) {
                                    _lastDirectCountryCode.value = cc
                                }
                            }
                        }
                        _egressIpState.value = EgressIpUiState(info = info, loading = false, error = null)
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        if (clearStaleInfo && cacheKey != null) {
                            egressCache.remove(cacheKey)
                        }
                        _egressIpState.update { curState ->
                            curState.copy(
                                info = if (clearStaleInfo) null else curState.info,
                                loading = false,
                                error = err.message ?: "Inspection failed",
                            )
                        }
                        scheduleForegroundRecheck(seq = seq, nextStep = retryStep + 1)
                    },
                )
            } finally {
                if (egressProbeSeq.get() == seq) {
                    inFlightProbeKey = null
                    if (_egressIpState.value.loading) {
                        _egressIpState.update { it.copy(loading = false) }
                    }
                }
            }
        }
    }

    private fun scheduleForegroundRecheck(seq: Long, nextStep: Int) {
        scope.launch(egressScheduler) {
            if (egressProbeSeq.get() != seq) return@launch
            if (!appForeground.get() || !dashboardVisible.get()) return@launch
            val delayMs = EGRESS_RECHECK_DELAYS_MS.getOrNull(nextStep - 1) ?: return@launch
            egressRetryJob?.cancel()
            egressRetryJob = scope.launch {
                delay(delayMs)
                if (egressProbeSeq.get() != seq) return@launch
                if (!appForeground.get() || !dashboardVisible.get()) return@launch
                refreshEgressIp(force = false, delayMs = 0L, evictPools = true, retryStep = nextStep)
            }
        }
    }

    fun testSingleProfile(profile: ProxyProfileEntity) {
        val run = probeRun
        scope.launch {
            val current = repository.getProfile(profile.id) ?: return@launch
            if (!current.sameProbeTarget(profile)) return@launch
            val taskId = profileTestTracker.start(listOf(profile.id))
            try {
                repository.prepareProbes(listOf(current))
                runUrlTestForProfile(current, run, taskId, retryOnceOnFail = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportProbeFailure(e)
            } finally {
                profileTestTracker.finish(taskId)
            }
        }
    }

    fun testGroupProfiles(groupId: Long?) {
        synchronized(groupTestLock) {
            val prevJob = groupTestJob
            prevJob?.cancel()
            CoreBridge.cancelUrlTestBatch()
            groupTestJob = scope.launch {
                prevJob?.cancelAndJoin()
                groupTestExecMutex.withLock {
                    ensureActive()
                    runGroupProfilesTest(groupId)
                }
            }
        }
    }

    private suspend fun runGroupProfilesTest(groupId: Long?) {
        val run = probeRun
        val profiles = if (groupId == null) repository.getAllProfiles() else repository.getProfilesInGroup(groupId)
        if (profiles.isEmpty()) return
        val settings = repository.settings.current()
        val concurrency = settings.urlTestConcurrency.coerceIn(1, 64)
        val allIds = profiles.map { it.id }.toSet()
        val taskId = profileTestTracker.start(allIds)

        val completedIds = ConcurrentHashMap.newKeySet<Long>()
        var ranStandaloneProbes = false
        try {
            repository.prepareProbes(profiles)
            // Do not let a known unsupported entry invalidate the whole shared test instance.
            val decodedList = profiles.mapNotNull { profile ->
                currentCoroutineContext().ensureActive()
                val config = repository.decodeConfig(profile)
                if (SubscriptionCompat.canSelect(config)) {
                    profile to config
                } else {
                    persistProbes(taskId, listOf(profile to 0))
                    null
                }
            }
            val customProfiles = decodedList.filter { (_, cfg) ->
                cfg.protocol == ProxyProtocol.CUSTOM ||
                    cfg.protocol == ProxyProtocol.CHAIN ||
                    cfg.detourRef.isNotBlank()
            }.map { it.first }
            val standardPairs = decodedList.filter { (_, cfg) ->
                cfg.protocol != ProxyProtocol.CUSTOM &&
                    cfg.protocol != ProxyProtocol.CHAIN &&
                    cfg.detourRef.isBlank()
            }

            // Test standard nodes in chunks of up to 64 inside ONE shared sing-box instance per chunk
            // (shared DNS cache + zero repeated box.New/Close churn + Go-side low-concurrency retry).
            for (chunk in standardPairs.chunked(64)) {
                currentCoroutineContext().ensureActive()
                val tagToProfile = LinkedHashMap<String, ProxyProfileEntity>(chunk.size)
                val batchEntries = chunk.map { (profile, cfg) ->
                    val tag = "p_${profile.id}"
                    tagToProfile[tag] = profile
                    tag to cfg
                }
                val batchJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(batchEntries, settings)
                val tagsCsv = batchEntries.joinToString(",") { it.first }
                val resultChannel = Channel<Pair<Long, Pair<ProxyProfileEntity, Int>>>(Channel.UNLIMITED)

                val consumer = scope.launch {
                    consumeBatchedChannel(resultChannel, windowMs = 150L) { batch ->
                        persistProbes(taskId, batch.values.toList())
                    }
                }

                val batchRes = try {
                    CoreBridge.urlTestBatch(
                        configJson = batchJson,
                        tagsCsv = tagsCsv,
                        testUrl = settings.urlTestUrl,
                        concurrency = concurrency,
                        timeoutMs = 5000,
                    ) { tag, latencyMs, errMsg ->
                        val profile = tagToProfile[tag] ?: return@urlTestBatch
                        completedIds.add(profile.id)
                        val normalized = if (latencyMs > 0) latencyMs else 0
                        if (normalized == 0) {
                            recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: ${urlTestFailureDetail(errMsg)}")
                        }
                    if (run != null && isCurrent(run) && profileTestTracker.canWrite(taskId, profile.id) && run.matches(profile)) {
                        CoreBridge.setOutboundDelayForGen(run.generation, "node_${profile.id}", normalized)
                    }
                        resultChannel.trySend(profile.id to (profile to normalized))
                    }
                } finally {
                    resultChannel.close()
                    withContext(NonCancellable) {
                        consumer.join()
                    }
                }

                // If one malformed node made the shared batch box fail to initialize, gracefully
                // fall back to isolated per-node testing for any uncompleted nodes in this chunk.
                if (batchRes.isFailure) {
                    currentCoroutineContext().ensureActive()
                    val remaining = chunk.map { it.first }.filter { it.id !in completedIds }
                    if (remaining.isNotEmpty()) {
                        ranStandaloneProbes = true
                        val detail = urlTestFailureDetail(batchRes.exceptionOrNull()?.message)
                        recordLocalLog(3, "Batch URLTest fallback: $detail")
                        val fallbackSem = Semaphore(concurrency.coerceAtMost(4))
                        coroutineScope {
                            remaining.map { profile ->
                                async {
                                    fallbackSem.withPermit {
                                        runUrlTestForProfile(profile, run, taskId, retryOnceOnFail = true)
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }
            }

            // Custom raw sing-box JSON profiles have standalone configs and are tested individually.
            if (customProfiles.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                ranStandaloneProbes = true
                val sem = Semaphore(concurrency.coerceAtMost(3))
                coroutineScope {
                    customProfiles.map { profile ->
                        async {
                            sem.withPermit {
                                runUrlTestForProfile(profile, run, taskId, retryOnceOnFail = true)
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (e: CancellationException) {
            CoreBridge.cancelUrlTestBatch()
            throw e
        } catch (e: Exception) {
            reportProbeFailure(e)
        } finally {
            profileTestTracker.finish(taskId)
            refreshProbeGroups(run)
            if (ranStandaloneProbes) {
                CoreBridge.trimMemory()
            }
        }
    }

    private suspend fun runUrlTestForProfile(
        profile: ProxyProfileEntity,
        run: ProbeRun?,
        taskId: Long,
        retryOnceOnFail: Boolean,
    ) {
        try {
            val settings = repository.settings.current()
            val running = run != null && isCurrent(run) && run.matches(profile)
            val nodeTag = "node_${profile.id}"

            // Fast path: when core is running and node_<id> is loaded in the live sing-box instance,
            // probe directly inside the live box so URLTest HistoryStorage refreshes immediately with zero box.New() churn.
            if (running) {
                var liveMs = CoreBridge.testSingleOutbound(run.generation, nodeTag, settings.urlTestUrl, 5000).getOrNull()
                if (liveMs == null &&
                    !settings.policyGroupsEnabled &&
                    settings.outboundMode != OutboundMode.DIRECT &&
                    profile.id == run.activeId && profile.id == settings.selectedProfileId && isCurrent(run)
                ) {
                    liveMs = CoreBridge.testSingleOutbound(run.generation, "proxy", settings.urlTestUrl, 5000).getOrNull()
                }
                if (liveMs != null) {
                    if (liveMs == 0) {
                        recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: live probe failed")
                    }
                    if (!isCurrent(run)) return
                    persistProbes(taskId, listOf(profile to liveMs))
                    refreshProbeGroups(run)
                    return
                }
            }

            val config = repository.decodeConfig(profile)
            val testJson = if (config.protocol == ProxyProtocol.CHAIN || config.detourRef.isNotBlank()) {
                var sameTarget = false
                val allProfiles = repository.topologyProfiles { row ->
                    if (row.id == profile.id) sameTarget = row.sameProbeTarget(profile)
                }
                if (!sameTarget) return
                val (policyGroups, _) = repository.effectivePolicyGroupsForSub(profile.groupId)
                val allPolicyGroups = repository.allEffectivePolicyGroups()
                val compiledRes = CoreBridge.compileUrlTestTopology(
                    request = com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                        activeProfileId = profile.id,
                        activeGroupId = profile.groupId.takeIf { it > 0L } ?: settings.selectedGroupId,
                        profiles = allProfiles,
                        policyGroups = policyGroups,
                        allPolicyGroups = allPolicyGroups,
                        policyGroupsEnabled = false,
                        serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                        defaultUrlTestUrl = settings.urlTestUrl,
                        outboundMode = "RULE",
                    ),
                    profileId = profile.id,
                    targetTag = "proxy",
                )
                val compiled = compiledRes.getOrElse {
                    recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: topology compilation failed")
                    profileTestTracker.markDone(taskId, listOf(profile.id))
                    return
                }
                SingBoxConfigBuilder.buildUrlTestConfigFromTopology(compiled, settings)
            } else {
                SingBoxConfigBuilder.buildUrlTestConfig(config, settings)
            }
            var testRes = CoreBridge.urlTestDetailed(
                configJson = testJson,
                outboundTag = "proxy",
                testUrl = settings.urlTestUrl,
                timeoutMs = 5000,
            )
            if (testRes.isFailure && retryOnceOnFail) {
                delay(250L)
                testRes = CoreBridge.urlTestDetailed(
                    configJson = testJson,
                    outboundTag = "proxy",
                    testUrl = settings.urlTestUrl,
                    timeoutMs = 6000,
                )
            }
            val latency = testRes.getOrElse { err ->
                recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: ${urlTestFailureDetail(err.message)}")
                0
            }
            persistProbes(taskId, listOf(profile to latency))
            if (run != null && running && isCurrent(run) && profileTestTracker.canWrite(taskId, profile.id) &&
                CoreBridge.setOutboundDelayForGen(run.generation, nodeTag, latency)
            ) {
                refreshProbeGroups(run)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: probe failed")
            // Infrastructure errors are not node timeouts. Never make the row eligible for deletion.
            profileTestTracker.markDone(taskId, listOf(profile.id))
        }
    }

    fun closeConnection(id: String) {
        val startCoreEpoch = coreEpoch.get()
        scope.launch {
            if (coreEpoch.get() != startCoreEpoch || _coreState.value != CoreState.RUNNING) return@launch
            CoreBridge.closeConnection(id)
            val afterCloseEpoch = synchronized(connectionsLock) {
                if (coreEpoch.get() != startCoreEpoch) return@launch
                connectionsEpoch.incrementAndGet()
            }
            val updated = CoreBridge.getConnections()
            synchronized(connectionsLock) {
                if (_coreState.value != CoreState.RUNNING ||
                    coreEpoch.get() != startCoreEpoch ||
                    connectionsEpoch.get() != afterCloseEpoch
                ) {
                    return@launch
                }
                if (hasConnectionObservers()) {
                    _connections.value = updated
                }
                publishConnectionCountLocked(updated.size)
            }
        }
    }

    fun closeAllConnections() {
        val startCoreEpoch = coreEpoch.get()
        scope.launch {
            if (coreEpoch.get() != startCoreEpoch || _coreState.value != CoreState.RUNNING) return@launch
            CoreBridge.closeAllConnections()
            synchronized(connectionsLock) {
                if (coreEpoch.get() != startCoreEpoch) return@launch
                connectionsEpoch.incrementAndGet()
                _connections.value = emptyList()
                publishConnectionCountLocked(0)
            }
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            nextLogSessionLocked()
            CoreBridge.clearLogs()
            logRing.clear()
            if (hasLogObservers()) CoreBridge.setLogStreamEnabled(true)
            _logs.value = emptyList()
            _logCount.value = 0
        }
    }

    fun checkSingBoxConfig(json: String): Result<Unit> = CoreBridge.checkConfig(json)

    private suspend fun validateAndBuildCandidateConfig(
        context: Context,
        candidateSettings: com.hacrubin.hacbox.data.model.AppSettings,
        requireNodeForPreview: Boolean = false,
        template: PolicyTemplate? = null,
        overridePolicySelection: Triple<String, String, Long>? = null,
        overridePolicyGroup: PolicyGroupDto? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        repository.validateCandidateConfig(
            context = context,
            settings = candidateSettings,
            requireNodeForPreview = requireNodeForPreview,
            template = template,
            verifyPolicy = true,
            overridePolicySelection = overridePolicySelection,
            overridePolicyGroup = overridePolicyGroup,
        )
    }

    /**
     * Validates a candidate policy-group edit against the Go RE2 topology compiler (and the full
     * runtime config when the VPN is running) BEFORE persisting to Room.
     */
    suspend fun validatePolicyGroupEdit(
        context: Context,
        dto: PolicyGroupDto,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val settings = repository.settings.current()
        val allProfiles = repository.topologyProfiles()
        val activeProfile = repository.getProfile(settings.selectedProfileId) ?: repository.getAllProfiles().firstOrNull()
        val activeGroupId = activeProfile?.groupId?.takeIf { it > 0L } ?: settings.selectedGroupId
        val editOrigin = dto.originGroupId.coerceAtLeast(0L)
        val scopedBase = repository.getAllPolicyGroups()
            .map(repository::decodePolicyGroup)
            .filter { it.originGroupId == editOrigin }
        val editedScoped = scopedBase.toMutableList().apply {
            val idx = if (dto.id > 0L) indexOfFirst { it.id == dto.id } else -1
            if (idx >= 0) this[idx] = dto else add(dto)
        }
        val allExisting = repository.allEffectivePolicyGroups().toMutableList().apply {
            val idx = if (dto.id > 0L) indexOfFirst { it.id == dto.id } else -1
            if (idx >= 0) this[idx] = dto else add(dto)
        }
        // Always compile in RULE mode for regex & topology validation so editing a policy group
        // while in DIRECT mode cannot bypass Go RE2 regex checks (topology.Compile early-returns on DIRECT).
        val topoRes = CoreBridge.compileTopology(
            com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                activeProfileId = activeProfile?.id ?: -1L,
                activeGroupId = if (editOrigin > 0L) editOrigin else activeGroupId,
                profiles = allProfiles,
                policyGroups = editedScoped,
                allPolicyGroups = allExisting,
                policyGroupsEnabled = true,
                serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                defaultUrlTestUrl = settings.urlTestUrl,
                outboundMode = "RULE",
            ),
        )
        val compiled = topoRes.getOrElse { return@withContext Result.failure(it) }
        if (losesSelectedProxy(dto, compiled)) {
            return@withContext Result.failure(
                IllegalStateException("No selectable proxy node remains in policy group \"${dto.tag}\""),
            )
        }
        val live = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
        if (live && settings.policyGroupsEnabled) {
            val check = validateAndBuildCandidateConfig(
                context = appCtx,
                candidateSettings = settings,
                requireNodeForPreview = false,
                overridePolicyGroup = dto,
            )
            if (check.isFailure) {
                return@withContext Result.failure(check.exceptionOrNull() ?: IllegalStateException("Policy group validation failed"))
            }
        }
        Result.success(Unit)
    }

    /**
     * Compiles the effective sing-box runtime config with [overrideJson] layered on top
     * and validates it against the real embedded sing-box v1.14.6 engine and managed controllers.
     */
    suspend fun previewConfigWithOverride(
        context: Context,
        overrideJson: String,
    ): Result<String> {
        val cur = repository.settings.current()
        val candidate = cur.copy(
            overrideJson = overrideJson,
            tailscale = cur.tailscale.copy(authKey = ""),
        )
        return withContext(Dispatchers.IO) {
            repository.validateCandidateConfig(
                context, candidate, requireNodeForPreview = true, verifyPolicy = true, allowMissingOverrideNodes = false,
            )
        }
    }

    /**
     * Validates [overrideJson] through the exact same final-config pipeline as Preview BEFORE
     * persisting to DataStore or reloading the running VPN. When the core is running, awaits the
     * reload result so a late runtime bind failure and rollback surfaces as [Result.failure]
     * (keeping the override editor open with the user's draft intact).
     */
    suspend fun saveOverrideAndReload(
        context: Context,
        overrideJson: String,
    ): Result<Unit> {
        val appCtx = context.applicationContext
        var startEpoch = 0L
        var wasRunning = false
        val commit = withContext(Dispatchers.IO) {
            withConfigurationWrite {
                repository.settings.withWriteLock { current, publish ->
                    startEpoch = _activeControllerStatus.value.runEpoch
                    wasRunning = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
                    val candidate = current.copy(overrideJson = overrideJson)
                    repository.validateCandidateConfig(
                        appCtx, candidate, verifyPolicy = true, allowMissingOverrideNodes = false,
                    ).mapCatching {
                        publish(candidate)
                        settingsCommitSeq.incrementAndGet()
                    }
                }
            }
        }
        if (commit.isFailure) return commit.map { }
        if (!wasRunning) return Result.success(Unit)
        val targetRevision = commit.getOrThrow()
        reloadIfRunning(appCtx)
        val outcome = com.hacrubin.hacbox.data.model.awaitControllerReloadOutcome(
            activeControllerStatusFlow = _activeControllerStatus,
            coreStateFlow = _coreState,
            startEpoch = startEpoch,
            targetRevision = targetRevision,
            expectation = null,
        )
        return if (outcome == com.hacrubin.hacbox.data.model.ControllerApplyOutcome.APPLIED_LIVE) {
            Result.success(Unit)
        } else {
            val detail = _activeControllerStatus.value.warning
                ?: _lastError.value
                ?: "Failed to apply override to running core"
            Result.failure(IllegalStateException(detail))
        }
    }

    suspend fun setPolicyGroupsEnabledAndReload(context: Context, enabled: Boolean): Result<Unit> =
        changePolicyMode(context, enabled, resetTemplate = false)

    suspend fun applyDefaultPolicyTemplateAndReload(context: Context): Result<Unit> =
        changePolicyMode(context, enabled = true, resetTemplate = true)

    private val policyModeMutex = Mutex()

    private suspend fun changePolicyMode(
        context: Context,
        enabled: Boolean,
        resetTemplate: Boolean,
    ): Result<Unit> = policyModeMutex.withLock {
        val appCtx = context.applicationContext
        try {
            // Only policy requests serialize through the acknowledgement. Release
            // both writer locks before the service acquires its configuration snapshot.
            val (template, revision, running) = withContext(Dispatchers.IO) {
                withConfigurationWrite {
                    val current = repository.settings.current()
                    val groups = if (enabled) repository.getAllPolicyGroups() else emptyList()
                    val preset = if (enabled && (resetTemplate || groups.isEmpty())) {
                        val defaults = CoreBridge.defaultPolicyGroups(current.language.name)
                        check(defaults.isNotEmpty()) { "Default policy groups unavailable" }
                        PolicyTemplate(settingsCommitSeq.get() + 1, defaults, groups.filter { it.originGroupId == 0L })
                    } else null
                    if (enabled) {
                        repository.validateCandidateConfig(
                            appCtx, current.copy(policyGroupsEnabled = true), template = preset, verifyPolicy = true,
                        ).getOrThrow()
                    }
                    val live = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
                    if (preset == null) {
                        repository.settings.update { it.copy(policyGroupsEnabled = enabled) }
                    } else if (!live) {
                        repository.applyDefaultPolicyGroups(preset)
                    }
                    Triple(preset, settingsCommitSeq.incrementAndGet(), live)
                }
            }
            val result = when {
                !running -> Result.success(Unit)
                template == null -> reloadPolicyMode(appCtx, revision)
                else -> pendingPolicyTemplate.stage(template) {
                    val applied = reloadPolicyMode(appCtx, revision)
                    if (applied.isSuccess && pendingPolicyTemplate.forRevision(revision) != null) {
                        Result.failure(IllegalStateException("Policy template superseded before reload"))
                    } else applied
                }
            }
            if (result.isSuccess) setEgressTargetGroup(null)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun reloadPolicyMode(context: Context, targetRevision: Long): Result<Unit> {
        val startEpoch = _activeControllerStatus.value.runEpoch
        reloadIfRunning(context)
        val outcome = awaitControllerReloadOutcome(
            activeControllerStatusFlow = _activeControllerStatus,
            coreStateFlow = _coreState,
            startEpoch = startEpoch,
            targetRevision = targetRevision,
            expectation = null,
        )
        return if (outcome == ControllerApplyOutcome.APPLIED_LIVE) {
            Result.success(Unit)
        } else {
            val detail = _activeControllerStatus.value.warning
                ?: _lastError.value
                ?: "Failed to apply policy groups mode to running core"
            Result.failure(IllegalStateException(detail))
        }
    }

    fun refreshRuntimeGroups() {
        val run = probeRun ?: return
        scope.launch { refreshProbeGroups(run) }
    }

    /**
     * Switches a selector policy group in 0ms on the active subscription without restarting sing-box / TUN,
     * OR atomically activates [subGroupId] + persists the chosen candidate when tapping inside a browsed non-active subscription.
     */
    suspend fun selectPolicyOutbound(
        groupTag: String,
        targetTag: String,
        subGroupId: Long = -1L,
        context: Context? = null,
        beforeCommit: () -> Unit = {},
    ): Result<Unit> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val persistedRef = when {
            targetTag.startsWith("node_") -> targetTag.removePrefix("node_").toLongOrNull()?.let { "node:$it" } ?: targetTag
            targetTag.equals("direct", true) -> "direct"
            targetTag.equals("block", true) -> "block"
            targetTag.startsWith("pg:") || targetTag.startsWith("node:") -> targetTag
            else -> "pg:$targetTag"
        }
        // Keep both cross-subscription and same-subscription selection+persistence inside the
        // SAME settingsWriteMutex acquisition so concurrent same-group selects can never interleave
        // their live CoreBridge.selectOutbound and Room updatePolicyGroupSelection writes.
        var didCrossSubSwitch = false
        var sameSubAppliedLive = false
        var opError: Throwable? = null
        withConfigurationWrite {
            val latest = repository.settings.current()
            val activeSubId = if (latest.selectedProfileId > 0L) {
                repository.getProfile(latest.selectedProfileId)?.groupId ?: latest.selectedGroupId
            } else {
                latest.selectedGroupId
            }
            val targetSubId = if (subGroupId > 0L) subGroupId else activeSubId
            val originId = repository.effectiveOriginGroupIdForSub(targetSubId)
            if (subGroupId > 0L && subGroupId != activeSubId) {
                val profiles = repository.getProfilesInGroup(subGroupId)
                if (profiles.isEmpty()) {
                    opError = IllegalStateException("Selected subscription has no nodes")
                    return@withConfigurationWrite
                }
                val explicitPid = persistedRef.takeIf { it.startsWith("node:") }
                    ?.removePrefix("node:")?.toLongOrNull()
                val chosen = explicitPid?.let { pid -> profiles.firstOrNull { it.id == pid } }
                    ?: HacBoxRepository.pickDefaultProfile(profiles, latest.lastProfileByGroup[subGroupId])
                    ?: profiles.first()
                val candidate = latest.copy(
                    selectedProfileId = chosen.id,
                    selectedGroupId = subGroupId,
                    lastProfileByGroup = latest.lastProfileByGroup + (subGroupId to chosen.id),
                )
                // Verify targetTag is actually a compiled member of groupTag under the target subscription.
                if (latest.policyGroupsEnabled) {
                    val memberCheck = verifyCompiledPolicyGroupMember(candidate, chosen.id, subGroupId, groupTag, targetTag)
                    if (memberCheck.isFailure) {
                        opError = memberCheck.exceptionOrNull()
                            ?: IllegalStateException("Target $targetTag is not a member of policy group $groupTag")
                        onServiceError(opError!!.message ?: "Target is excluded by policy group")
                        return@withConfigurationWrite
                    }
                }
                val live = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
                if (live && context != null) {
                    val check = validateAndBuildCandidateConfig(
                        context = context.applicationContext ?: context,
                        candidateSettings = candidate,
                        requireNodeForPreview = false,
                        overridePolicySelection = Triple(groupTag, persistedRef, originId),
                    )
                    if (check.isFailure) {
                        opError = check.exceptionOrNull() ?: IllegalStateException("Failed to switch subscription")
                        onServiceError(opError!!.message ?: "Failed to switch subscription")
                        return@withConfigurationWrite
                    }
                }
                repository.updatePolicyGroupSelection(groupTag, persistedRef, originId)
                repository.settings.update {
                    it.copy(
                        selectedProfileId = chosen.id,
                        selectedGroupId = subGroupId,
                        lastProfileByGroup = it.lastProfileByGroup + (subGroupId to chosen.id),
                    )
                }
                settingsCommitSeq.incrementAndGet()
                didCrossSubSwitch = true
                return@withConfigurationWrite
            }

            beforeCommit()
            // Same-subscription selection serialized inside settingsWriteMutex:
            val preRes = selectionCoordinator.trySelectLiveBeforePersist(
                groupTag = groupTag,
                targetTag = targetTag,
                coreState = { _coreState.value },
                isRunning = CoreBridge::isRunning,
                selectLive = CoreBridge::selectOutbound,
            )
            if (preRes.isFailure) {
                opError = preRes.exceptionOrNull() ?: IllegalStateException("selectOutbound failed")
                return@withConfigurationWrite
            }
            var appliedLive = preRes.getOrDefault(false)
            repository.updatePolicyGroupSelection(groupTag, persistedRef, originId)
            if (!appliedLive) {
                val postRes = selectionCoordinator.recordPendingOrSelectLiveAfterPersist(
                    groupTag = groupTag,
                    targetTag = targetTag,
                    coreState = { _coreState.value },
                    isRunning = CoreBridge::isRunning,
                    selectLive = CoreBridge::selectOutbound,
                )
                if (postRes.isFailure) {
                    opError = postRes.exceptionOrNull() ?: IllegalStateException("selectOutbound failed")
                    return@withConfigurationWrite
                }
                appliedLive = postRes.getOrDefault(false)
            }
            sameSubAppliedLive = appliedLive
        }
        opError?.let { return@withContext Result.failure(it) }
        if (didCrossSubSwitch) {
            routeEpoch.incrementAndGet()
            val shouldReload = shouldReloadAfterCrossSubscriptionSwitch(
                coreState = _coreState.value,
                isRunningNow = CoreBridge.isRunning(),
            )
            if (shouldReload && context != null) {
                HacBoxVpnService.startService(context.applicationContext ?: context, HacBoxVpnService.ACTION_RELOAD)
            }
            return@withContext Result.success(Unit)
        }
        if (sameSubAppliedLive) {
            val run = probeRun
            refreshProbeGroups(run)
            val snaps = _runtimeGroups.value
            val targetTagToWatch = _egressTargetGroupTag.value
                ?.takeIf { wanted -> snaps.any { it.tag == wanted } }
                ?: snaps.firstOrNull()?.tag
            val watchedSnap = snaps.firstOrNull { it.tag == targetTagToWatch }
            val affectsWatched = targetTagToWatch != null && (
                groupTag == targetTagToWatch ||
                    watchedSnap?.selected == groupTag ||
                    (watchedSnap?.chain?.contains(groupTag) == true)
                )
            if (affectsWatched) {
                refreshEgressIp(force = true, delayMs = 200L, evictPools = true)
            }
        }
        Result.success(Unit)
    }

    /**
     * Verifies via the shared Go topology compiler (`CoreBridge.compileTopology` in RULE mode)
     * that [targetTag] is an effective compiled member of [groupTag] under [targetGroupId].
     */
    private suspend fun verifyCompiledPolicyGroupMember(
        candidateSettings: com.hacrubin.hacbox.data.model.AppSettings,
        activeProfileId: Long,
        targetGroupId: Long,
        groupTag: String,
        targetTag: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val (effectiveGroups, _) = repository.effectivePolicyGroupsForSub(targetGroupId)
        if (effectiveGroups.isEmpty()) return@withContext Result.success(Unit)
        val groupsWithOverrides = CoreBridge.applyPolicyGroupOverrides(effectiveGroups, candidateSettings.overrideJson)
        val allProfiles = repository.topologyProfiles()
        val compiledRes = CoreBridge.compileTopology(
            com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                activeProfileId = activeProfileId,
                activeGroupId = targetGroupId,
                profiles = allProfiles,
                policyGroups = groupsWithOverrides,
                allPolicyGroups = repository.allEffectivePolicyGroups(),
                policyGroupsEnabled = true,
                serverDomainStrategy = candidateSettings.serverDomainStrategy.singBoxValue,
                defaultUrlTestUrl = candidateSettings.urlTestUrl,
                outboundMode = "RULE",
            ),
        )
        if (compiledRes.isFailure) {
            return@withContext Result.failure(compiledRes.exceptionOrNull() ?: IllegalStateException("Topology compile failed"))
        }
        val compiled = compiledRes.getOrThrow()
        val grpOb = compiled.outbounds.firstOrNull { ob ->
            ob["tag"]?.jsonPrimitive?.contentOrNull == groupTag
        } ?: return@withContext Result.failure(IllegalStateException("Policy group \"$groupTag\" not found"))
        val members = grpOb["outbounds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (targetTag !in members) {
            return@withContext Result.failure(IllegalStateException("Target \"$targetTag\" is not a member of policy group \"$groupTag\""))
        }
        Result.success(Unit)
    }

    /**
     * Uses the shared Go topology compiler (`CoreBridge.compileTopology`) so member resolution
     * (including `sourceGroupIds = [-1]`, explicit source lists, `dynamicFilterName` regexes,
     * cycle skips, and overrides) is 100% identical to runtime sing-box config generation.
     * When [forceSelect] is true (explicit profile selection), rejects nodes excluded by the primary selector.
     */
    private suspend fun resolvePrimarySelectorSyncTarget(
        candidateSettings: com.hacrubin.hacbox.data.model.AppSettings,
        target: ProxyProfileEntity,
        targetGroupId: Long,
        forceSelect: Boolean,
    ): Result<Triple<String, String, Long>?> = withContext(Dispatchers.IO) {
        if (!candidateSettings.policyGroupsEnabled) return@withContext Result.success(null)
        val (effectiveGroups, isSubOwned) = repository.effectivePolicyGroupsForSub(targetGroupId)
        if (effectiveGroups.isEmpty()) return@withContext Result.success(null)
        val groupsWithOverrides = CoreBridge.applyPolicyGroupOverrides(effectiveGroups, candidateSettings.overrideJson)
        val allProfiles = repository.topologyProfiles()
        val compiledRes = CoreBridge.compileTopology(
            com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                activeProfileId = target.id,
                activeGroupId = targetGroupId,
                profiles = allProfiles,
                policyGroups = groupsWithOverrides,
                allPolicyGroups = repository.allEffectivePolicyGroups(),
                policyGroupsEnabled = true,
                serverDomainStrategy = candidateSettings.serverDomainStrategy.singBoxValue,
                defaultUrlTestUrl = candidateSettings.urlTestUrl,
                outboundMode = "RULE",
            ),
        )
        if (compiledRes.isFailure) {
            return@withContext Result.failure(compiledRes.exceptionOrNull() ?: IllegalStateException("Topology compile failed"))
        }
        val compiled = compiledRes.getOrThrow()

        val primaryTag = compiled.primaryTag
        val nodeTag = "node_${target.id}"
        val primaryOb = compiled.outbounds.firstOrNull { ob ->
            ob["tag"]?.jsonPrimitive?.contentOrNull == primaryTag &&
                ob["type"]?.jsonPrimitive?.contentOrNull.equals("selector", ignoreCase = true)
        } ?: return@withContext Result.success(null)
        val members = primaryOb["outbounds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (nodeTag !in members) {
            return@withContext if (forceSelect) {
                Result.failure(IllegalStateException("Node \"${target.name}\" is excluded by policy group \"$primaryTag\""))
            } else {
                Result.success(null)
            }
        }
        val primary = effectiveGroups.firstOrNull { it.tag == primaryTag } ?: return@withContext Result.success(null)
        if (!primary.type.equals("selector", ignoreCase = true)) return@withContext Result.success(null)
        if (!forceSelect) {
            if (isSubOwned) return@withContext Result.success(null)
            if (primary.selected.trim().startsWith("pg:")) return@withContext Result.success(null)
        }
        Result.success(Triple(primary.tag, "node:${target.id}", primary.originGroupId))
    }

    /**
     * Fast-path 0ms hot-switch when selecting a node from Nodes view while policy groups are active,
     * staying within the same active subscription/group, and the node is a member of the primary selector.
     */
    suspend fun tryHotSwitchPrimaryNode(
        profile: ProxyProfileEntity,
        expectedActiveGroupId: Long = profile.groupId,
        beforeCommit: () -> Unit = {},
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val run = probeRun ?: return@withContext false
        if (!isCurrent(run) || !run.matches(profile) || !CoreBridge.isRunning()) return@withContext false
        if (expectedActiveGroupId <= 0L || profile.groupId != expectedActiveGroupId) return@withContext false
        val settings = repository.settings.current()
        if (!settings.policyGroupsEnabled) return@withContext false
        val (effectiveGroups, _) = repository.effectivePolicyGroupsForSub(profile.groupId)
        // Match topology.Compile's exact primary group (first group in (orderIndex, id) order,
        // NEVER skipping hidden groups, and matching the running runtimeGroups[0] when present).
        val runningPrimaryTag = CoreBridge.getOutboundGroups().firstOrNull()?.tag
            ?: _runtimeGroups.value.firstOrNull()?.tag
        val primary = if (!runningPrimaryTag.isNullOrBlank()) {
            effectiveGroups.firstOrNull { it.tag == runningPrimaryTag }
        } else {
            effectiveGroups.minWithOrNull(compareBy({ it.orderIndex }, { it.id }))
        } ?: return@withContext false
        if (!primary.type.equals("selector", ignoreCase = true)) return@withContext false
        beforeCommit()
        val ok = selectionCoordinator.trySelectLiveBeforePersist(
            groupTag = primary.tag,
            targetTag = "node_${profile.id}",
            coreState = { _coreState.value },
            isRunning = CoreBridge::isRunning,
            selectLive = CoreBridge::selectOutbound,
        ).getOrDefault(false)
        if (ok) {
            repository.updatePolicyGroupSelection(primary.tag, "node:${profile.id}", primary.originGroupId)
            _activeProfileId.value = profile.id
            _activeProfileName.value = profile.name
            refreshProbeGroups(run)
            refreshEgressIp(force = true, delayMs = 200L, evictPools = true)
        }
        ok
    }

    /**
     * Probes all candidate outbounds inside groupTag through the live running core with high concurrency,
     * strict 5s per-node timeout, and real-time streaming updates into Room + live runtime group snapshots.
     */
    fun testPolicyGroup(groupTag: String, onDone: ((Int) -> Unit)? = null) {
        val run = probeRun ?: return
        val owner = synchronized(probeLock) {
            if (!isCurrent(run)) return
            policyTests.start(groupTag) ?: return
        }
        scope.launch {
            // Seed reachable leaf profile IDs into _testingProfileIds so each node stops spinning
            // and reveals its fresh latency the instant its streamed callback arrives.
            val snapsByTag = _runtimeGroups.value.associateBy { it.tag }
            val visited = HashSet<String>()
            val leafIds = HashSet<Long>()
            fun collectLeaves(tag: String) {
                if (!visited.add(tag)) return
                val g = snapsByTag[tag] ?: return
                g.all.forEach { m ->
                    if (snapsByTag.containsKey(m)) {
                        collectLeaves(m)
                    } else if (m.startsWith("node_")) {
                        m.removePrefix("node_").toLongOrNull()?.takeIf { it > 0L }?.let(leafIds::add)
                    }
                }
            }
            collectLeaves(groupTag)
            val taskId = synchronized(probeLock) {
                if (!isCurrent(run)) {
                    policyTests.finish(groupTag, owner)
                    return@launch
                }
                profileTestTracker.start(leafIds)
            }
            var lastSnapRefreshMs = 0L
            try {
                val expected = repository.getAllProfiles().filter { it.id in leafIds && run.matches(it) }.associateBy { it.id }
                if (!isCurrent(run)) return@launch
                repository.prepareProbes(expected.values)
                val settings = repository.settings.current()
                val concurrency = settings.urlTestConcurrency.coerceIn(1, 64)

                fun isSameLiveCore() = isCurrent(run)

                val resultChannel = Channel<Pair<String, Pair<Int, ProxyProfileEntity?>>>(Channel.UNLIMITED)
                val consumer = scope.launch {
                    consumeBatchedChannel(resultChannel, windowMs = 150L) { batch ->
                        if (!isSameLiveCore()) return@consumeBatchedChannel
                        val dbBatch = ArrayList<Pair<ProxyProfileEntity, Int>>()
                        val tagBatch = HashMap<String, Int>(batch.size)
                        for ((tag, pair) in batch) {
                            val (delayMs, profile) = pair
                            if (profile != null && !profileTestTracker.canWrite(taskId, profile.id)) continue
                            tagBatch[tag] = delayMs
                            if (profile != null) {
                                dbBatch.add(profile to delayMs)
                            }
                        }
                        if (dbBatch.isNotEmpty() && isSameLiveCore()) {
                            persistProbes(taskId, dbBatch)
                        }
                        while (isSameLiveCore() && tagBatch.isNotEmpty()) {
                            val current = _runtimeGroups.value
                            val next = mergeProbeDelays(current, tagBatch)
                            val done = synchronized(probeLock) {
                                !isSameLiveCore() || _runtimeGroups.compareAndSet(current, next)
                            }
                            if (done) break
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastSnapRefreshMs >= 400L && isSameLiveCore()) {
                            lastSnapRefreshMs = now
                            refreshProbeGroups(run)
                        }
                    }
                }

                val res = try {
                    CoreBridge.testOutboundGroupStream(
                        generation = run.generation,
                        groupTag = groupTag,
                        testUrl = settings.urlTestUrl,
                        concurrency = concurrency,
                        timeoutMs = 5000,
                    ) { tag, ms, _ ->
                        if (!isSameLiveCore()) return@testOutboundGroupStream
                        val normalized = if (ms > 0) ms else 0
                        val pid = tag.removePrefix("node_").toLongOrNull()
                        val profile = if (pid != null && pid > 0L) expected[pid] else null
                    if (tag.startsWith("node_") && profile == null) return@testOutboundGroupStream
                        if (tag.isNotBlank()) {
                            resultChannel.trySend(tag to (normalized to profile))
                        }
                    }
                } finally {
                    resultChannel.close()
                    withContext(NonCancellable) {
                        consumer.join()
                    }
                }
                val delays = res.getOrElse {
                    recordLocalLog(3, "Group URLTest: live group probe failed")
                    emptyMap()
                }
                refreshProbeGroups(run)
                if (isCurrent(run)) onDone?.invoke(delays.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportProbeFailure(e)
            } finally {
                policyTests.finish(groupTag, owner)
                profileTestTracker.finish(taskId)
            }
        }
    }

    // ---- Callbacks from HacBoxVpnService ----

    internal fun applyStartupSelections(desiredSelections: Map<String, String>) {
        selectionCoordinator.applyStartupSelections(desiredSelections, CoreBridge::applyOutboundSelections)
    }

    internal fun onServiceStarting() {
        invalidateProbes()
        stopTailscaleWatcher()
        selectionCoordinator.onStarting()
        _appliedNativeController.value = AppliedNativeController()
        _activeControllerStatus.value = ActiveControllerStatus()
        _coreState.value = CoreState.STARTING
    }

    internal fun onServiceStarted(
        profileId: Long,
        probeIdentities: Map<Long, ByteArray>,
        profileName: String,
        controllerStatus: ActiveControllerStatus = ActiveControllerStatus(),
        initialRuntimeGroups: List<OutboundGroupSnapshot>? = null,
        appliedNativeSecret: String = "",
    ) {
        invalidateProbes()
        val epoch = beginCoreEpoch()
        val generation = CoreBridge.getCoreInstanceGen()
        if (initialRuntimeGroups != null) {
            _runtimeGroups.value = initialRuntimeGroups
        }
        val stampedStatus = controllerStatus.copy(runEpoch = epoch)
        val credVer = if (stampedStatus.nativeActive) nativeCredentialSeq.incrementAndGet() else 0L
        _appliedNativeController.value = AppliedNativeController(
            active = stampedStatus.nativeActive,
            port = stampedStatus.nativePort,
            dashboardReady = stampedStatus.nativeDashboardReady,
            secret = if (stampedStatus.nativeActive) appliedNativeSecret else "",
            runEpoch = epoch,
            credentialVersion = credVer,
        )
        _activeControllerStatus.value = stampedStatus
        probeRun = ProbeRun(generation, probeIdentities, profileId)
        _coreState.value = CoreState.RUNNING
        _activeProfileId.value = profileId
        _activeProfileName.value = profileName
        _connectedSinceMs.value = System.currentTimeMillis()
        _lastError.value = null
        recordLocalLog(4, "HacBox started with profile: $profileName")
        refreshTailscaleStatus()
        refreshEgressIp(force = false, delayMs = 80L, evictPools = true)
    }

    private fun stopTailscaleWatcher() {
        synchronized(tailscaleWatcherLock) {
            tailscalePollJob?.cancel()
            tailscalePollJob = null
        }
    }

    private fun syncTailscaleWatcher(forceRead: Boolean = false) {
        synchronized(tailscaleWatcherLock) {
            tailscalePollJob?.cancel()
            tailscalePollJob = null
            if (_coreState.value != CoreState.RUNNING || (!forceRead && !appForeground.get())) return
            val startEpoch = coreEpoch.get()
            tailscalePollJob = scope.launch {
                val owner = currentCoroutineContext()[Job]
                while (true) {
                    // A native read may finish after cancellation. Never hold the
                    // lifecycle monitor over JNI, or publish from a replaced job.
                    val snap = tailscaleReadMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        CoreBridge.getTailscaleStatus()
                    }
                    synchronized(tailscaleWatcherLock) {
                        if (owner !== tailscalePollJob || owner?.isActive != true ||
                            coreEpoch.get() != startEpoch || _coreState.value != CoreState.RUNNING
                        ) return@launch
                        _tailscaleStatus.value = snap
                    }
                    if (!appForeground.get() || !snap.running || !snap.endpointActive) break
                    delay(if (snap.backendState == "Running") 3_000L else 1_000L)
                }
            }
        }
    }

    fun refreshTailscaleStatus() = syncTailscaleWatcher(forceRead = true)

    suspend fun setTailscaleExitNode(stableId: String, exitNodeValue: String, beforeCommit: () -> Unit = {}): Result<Unit> =
        withContext(Dispatchers.IO) {
            val status = CoreBridge.getTailscaleStatus()
            beforeCommit()
            if (status.running && status.endpointActive) {
                val live = CoreBridge.setTailscaleExitNode(stableId)
                if (live.isFailure) return@withContext live
            }
            val persistedValue = if (stableId.isBlank()) "" else exitNodeValue.trim()
            withContext(NonCancellable) {
                tailscaleExitEpoch.incrementAndGet()
                settingsWriteMutex.withLock {
                    repository.settings.update { cur ->
                        cur.copy(tailscale = cur.tailscale.copy(exitNode = persistedValue))
                    }
                    settingsCommitSeq.incrementAndGet()
                }
                HacBoxVpnService.notifyTailscaleExitNodeChanged(persistedValue)
                refreshTailscaleStatus()
            }
            Result.success(Unit)
        }

    suspend fun pingTailscalePeer(
        peerIp: String,
        timeoutMs: Int = 8000,
    ): Result<com.hacrubin.hacbox.data.model.TailscalePingResult> = withContext(Dispatchers.IO) {
        CoreBridge.pingTailscalePeer(peerIp, timeoutMs)
    }

    suspend fun logoutTailscale(): Result<Unit> = withContext(Dispatchers.IO) {
        val res = CoreBridge.logoutTailscale()
        if (res.isFailure) return@withContext res
        withContext(NonCancellable) {
            tailscaleAuthEpoch.incrementAndGet()
            tailscaleExitEpoch.incrementAndGet()
            settingsWriteMutex.withLock {
                repository.settings.update { cur ->
                    cur.copy(tailscale = cur.tailscale.copy(authKey = "", exitNode = ""))
                }
                settingsCommitSeq.incrementAndGet()
            }
            HacBoxVpnService.notifyTailscaleLoggedOut()
            refreshTailscaleStatus()
        }
        Result.success(Unit)
    }

    internal fun onReloadRejected(
        restoredStatus: ActiveControllerStatus,
        failureMessage: String,
        appliedNativeSecret: String = "",
    ) {
        synchronized(probeLock) {
            probeRun = probeRun?.let { ProbeRun(it.generation, it.identities, it.activeId) }
            policyTests.reset()
        }
        val epoch = beginCoreEpoch()
        val stampedStatus = restoredStatus.copy(runEpoch = epoch)
        val credVer = if (stampedStatus.nativeActive) nativeCredentialSeq.incrementAndGet() else 0L
        _appliedNativeController.value = AppliedNativeController(
            active = stampedStatus.nativeActive,
            port = stampedStatus.nativePort,
            dashboardReady = stampedStatus.nativeDashboardReady,
            secret = if (stampedStatus.nativeActive) appliedNativeSecret else "",
            runEpoch = epoch,
            credentialVersion = credVer,
        )
        _activeControllerStatus.value = stampedStatus
        _coreState.value = CoreState.RUNNING
        syncTailscaleWatcher()
        onServiceError(failureMessage)
    }

    internal fun onServiceError(message: String) {
        _lastError.value = message
        recordLocalLog(2, message)
    }

    private fun recordLocalLog(level: Int, message: String) {
        val forwardedToLibcore = CoreBridge.appendLogInternal(level, message)
        if (forwardedToLibcore) synchronized(logLock) {
            if (!hasLogObservers()) _logCount.update { (it + 1).coerceAtMost(MAX_LOG_ENTRIES) }
        }
    }

    internal fun onServiceStopped() {
        invalidateProbes()
        stopTailscaleWatcher()
        selectionCoordinator.onStopped()
        val wasAlreadyStopped = _coreState.value == CoreState.STOPPED
        _appliedNativeController.value = AppliedNativeController()
        _activeControllerStatus.value = ActiveControllerStatus()
        synchronized(tailscaleWatcherLock) {
            _coreState.value = CoreState.STOPPED
            _tailscaleStatus.value = com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot()
        }
        _activeProfileName.value = ""
        _connectedSinceMs.value = 0L
        _trafficSample.value = TrafficSample()
        synchronized(connectionsLock) {
            connectionsEpoch.incrementAndGet()
            if (!wasAlreadyStopped) coreEpoch.incrementAndGet()
            _connections.value = emptyList()
            publishConnectionCountLocked(0, CoreStatsSnapshot())
        }
        _runtimeGroups.value = emptyList()
        _trafficHistory.value = List(40) { TrafficSample() }
        if (!wasAlreadyStopped) {
            refreshEgressIp(force = false, delayMs = 120L, evictPools = true)
        }
    }

    internal fun monitorStamp() = MonitorStamp(coreEpoch.get(), connectionsEpoch.get(), logSessionGen.get())

    internal fun onMonitorTick(
        stamp: MonitorStamp,
        stats: CoreStatsSnapshot,
        proxyUpRate: Long,
        proxyDownRate: Long,
        directUpRate: Long,
        directDownRate: Long,
        connections: List<ActiveConnection>?,
    ) {
        synchronized(connectionsLock) {
            if (_coreState.value != CoreState.RUNNING || !stamp.acceptsConnections(monitorStamp())) return
            if (!hasConnectionObservers()) {
                _connections.value = emptyList()
            } else if (connections != null) {
                _connections.value = connections
            }
            publishConnectionCountLocked(connections?.size ?: stats.activeConnections, stats)
        }
        val sample = TrafficSample(
            uplinkRate = proxyUpRate + directUpRate,
            downlinkRate = proxyDownRate + directDownRate,
            proxyUpRate = proxyUpRate,
            proxyDownRate = proxyDownRate,
            directUpRate = directUpRate,
            directDownRate = directDownRate,
            uplinkTotal = stats.uplinkTotal,
            downlinkTotal = stats.downlinkTotal,
        )
        _trafficSample.value = sample
        _trafficHistory.update { list ->
            val isZero = sample.uplinkRate == 0L && sample.downlinkRate == 0L
            if (isZero && list.all { it.uplinkRate == 0L && it.downlinkRate == 0L }) {
                list
            } else {
                list.drop(1) + sample
            }
        }
        synchronized(logLock) {
            if (!hasLogObservers() && _coreState.value == CoreState.RUNNING && stamp.acceptsLogs(monitorStamp())) {
                _logCount.value = stats.logCount
            }
        }
    }

    companion object {
        private const val MAX_LOG_ENTRIES = 1000
        private const val EGRESS_CONFIRM_RETRY_MS = 1200L
        private const val EGRESS_RESUME_STALE_MS = 60_000L
        private const val EGRESS_CACHE_TTL_MS = 5 * 60_000L
        private const val MAX_EGRESS_CACHE_ENTRIES = 32
        private const val LINK_CHANGE_DEBOUNCE_MS = 1_200L
        private val EGRESS_RECHECK_DELAYS_MS = longArrayOf(15_000L, 45_000L)

        internal fun shouldReloadAfterCrossSubscriptionSwitch(
            coreState: CoreState,
            isRunningNow: Boolean,
        ): Boolean = coreState == CoreState.RUNNING ||
            coreState == CoreState.STARTING ||
            (coreState != CoreState.STOPPING && isRunningNow)
    }

    internal fun appendLog(level: Int, message: String) {
        val gen = logSessionGen.get()
        if (!hasLogObservers()) return
        val clean = message.trim()
        if (clean.isEmpty()) return
        val entry = CoreLogEntry(
            id = logSeq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            message = clean,
        )
        synchronized(logLock) {
            if (!hasLogObservers() || logSessionGen.get() != gen) return
            if (logRing.size >= MAX_LOG_ENTRIES) {
                logRing.removeFirst()
            }
            logRing.addLast(entry)
            _logCount.value = logRing.size
            if (_logs.value.isEmpty()) {
                _logs.value = ArrayList(logRing)
            } else {
                logFlush.schedule {
                    if (hasLogObservers() && logSessionGen.get() == gen) {
                        _logs.value = ArrayList(logRing)
                        _logCount.value = logRing.size
                    }
                }
            }
        }
    }
}
