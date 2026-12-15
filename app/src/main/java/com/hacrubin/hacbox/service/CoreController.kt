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
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.PendingPolicyTemplate
import com.hacrubin.hacbox.data.model.PolicyTemplate
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TrafficSample
import com.hacrubin.hacbox.data.model.awaitControllerReloadOutcome
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.repo.EgressIpInspector
import com.hacrubin.hacbox.data.repo.EgressIpUiState
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val urlTestFailurePattern = Regex(
    "(configuration|core setup|core startup|outbound selection|test URL|DNS lookup|" +
        "proxy setup|proxy connection|proxy handshake|QUIC setup|target TLS|HTTP request|HTTP response): " +
        "(failed|timeout|cancelled|connection refused|unreachable|certificate rejected|connection closed)",
)

internal fun urlTestFailureDetail(message: String?): String =
    message?.takeIf(urlTestFailurePattern::matches) ?: "probe failed"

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
    internal val pendingPolicyTemplate = PendingPolicyTemplate()

    internal fun currentSettingsRevision(): Long = settingsCommitSeq.get()

    private val _coreState = MutableStateFlow(CoreState.STOPPED)
    val coreState: StateFlow<CoreState> = _coreState.asStateFlow()

    private val _activeControllerStatus = MutableStateFlow(ActiveControllerStatus())
    val activeControllerStatus: StateFlow<ActiveControllerStatus> = _activeControllerStatus.asStateFlow()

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

    private val logLock = Any()
    private val logRing = ArrayDeque<CoreLogEntry>(MAX_LOG_ENTRIES)
    private val logSeq = AtomicLong(0L)
    private val logFlushScheduled = AtomicBoolean(false)
    private val logObserverCount = AtomicInteger(0)

    @Volatile
    private var monitorWakeCallback: (() -> Unit)? = null

    @Volatile
    private var linkChangeDebounceJob: Job? = null

    private val _testingProfileIds = MutableStateFlow<Set<Long>>(emptySet())
    val testingProfileIds: StateFlow<Set<Long>> = _testingProfileIds.asStateFlow()

    private val _runtimeGroups = MutableStateFlow<List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>>(emptyList())
    val runtimeGroups: StateFlow<List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>> = _runtimeGroups.asStateFlow()

    private val _testingGroupTags = MutableStateFlow<Set<String>>(emptySet())
    val testingGroupTags: StateFlow<Set<String>> = _testingGroupTags.asStateFlow()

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

    @Volatile
    private var groupTestJob: Job? = null

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _egressIpState = MutableStateFlow(EgressIpUiState())
    val egressIpState: StateFlow<EgressIpUiState> = _egressIpState.asStateFlow()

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
    private val appForeground = AtomicBoolean(true)
    private val dashboardVisible = AtomicBoolean(false)
    private val pendingEgressResync = AtomicBoolean(false)
    private val networkMonitorBound = AtomicBoolean(false)
    private val networkBaselineSeen = AtomicBoolean(false)
    private val selectionCoordinator = StartupSelectionCoordinator()

    val coreVersion: String by lazy { CoreBridge.version() }
    val singBoxVersion: String by lazy { CoreBridge.singBoxVersion() }

    fun bindNetworkMonitor(context: Context) {
        if (!networkMonitorBound.compareAndSet(false, true)) return
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val monitor = PhysicalNetworkMonitor(
            cm = cm,
            dispatch = { block ->
                scope.launch(networkEventDispatcher) { block() }
            },
            probeKernelDefaultLocalAddr = { PhysicalNetworkMonitor.probeDefaultPhysicalLocalAddress() },
            onBestNetworkChanged = { network, knownLp, source ->
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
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

    fun attachLogObserver() {
        val count = logObserverCount.incrementAndGet()
        if (count == 1) {
            scope.launch {
                val buffered = CoreBridge.getRecentLogs()
                if (!hasLogObservers()) return@launch
                val snapshot = synchronized(logLock) {
                    if (!hasLogObservers()) return@launch
                    logRing.clear()
                    for (entry in buffered) {
                        if (logRing.size >= MAX_LOG_ENTRIES) {
                            logRing.removeFirst()
                        }
                        logRing.addLast(
                            CoreLogEntry(
                                id = logSeq.incrementAndGet(),
                                timestampMs = entry.timestampMs,
                                level = entry.level,
                                message = entry.message,
                            ),
                        )
                    }
                    CoreBridge.setLogStreamEnabled(true)
                    ArrayList(logRing)
                }
                _logs.value = snapshot
                _logCount.value = snapshot.size
            }
        }
    }

    fun detachLogObserver() {
        val count = logObserverCount.decrementAndGet()
        if (count <= 0) {
            logObserverCount.set(0)
            synchronized(logLock) {
                if (!hasLogObservers()) {
                    CoreBridge.setLogStreamEnabled(false)
                    logRing.clear()
                }
            }
            if (!hasLogObservers()) {
                _logs.value = emptyList()
            }
        }
    }

    fun setAppForeground(foreground: Boolean) {
        val prev = appForeground.getAndSet(foreground)
        if (foreground && !prev) {
            monitorWakeCallback?.invoke()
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

    fun hasConnectionObservers(): Boolean = _connections.subscriptionCount.value > 0

    fun refreshConnectionsNow() {
        if (_coreState.value != CoreState.RUNNING) return
        scope.launch {
            val conns = CoreBridge.getConnections()
            _connections.value = conns
            _activeConnectionCount.value = conns.size
        }
    }

    fun selectProfile(context: Context, profileId: Long, groupId: Long) {
        scope.launch {
            val cur = repository.settings.current()
            if (cur.outboundMode == OutboundMode.DIRECT) return@launch
            repository.settings.update {
                it.copy(
                    selectedProfileId = profileId,
                    selectedGroupId = groupId,
                    lastProfileByGroup = it.lastProfileByGroup + (groupId to profileId),
                )
            }
            routeEpoch.incrementAndGet()
            val curState = _coreState.value
            if (curState == CoreState.RUNNING) {
                val target = repository.getProfile(profileId)
                val hotSwitched = target != null && tryHotSwitchPrimaryNode(target)
                if (!hotSwitched) {
                    HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_RELOAD)
                }
            } else if (curState == CoreState.STARTING) {
                HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_RELOAD)
            }
        }
    }

    /**
     * Activates a subscription/group from the Profiles page and binds the current outbound
     * using smart default selection (remembered node -> lowest-latency healthy node -> first real node).
     * Reloads the running tunnel if the active outbound changed.
     */
    fun activateGroup(
        context: Context,
        groupId: Long,
        onResult: (ProxyProfileEntity?) -> Unit = {},
    ) {
        scope.launch {
            val cur = repository.settings.current()
            if (cur.outboundMode == OutboundMode.DIRECT) return@launch
            val profiles = repository.getProfilesInGroup(groupId)
            if (profiles.isEmpty()) {
                onResult(null)
                return@launch
            }
            val chosen = HacBoxRepository.pickDefaultProfile(profiles, cur.lastProfileByGroup[groupId])
                ?: profiles.first()
            val outboundChanged = cur.selectedProfileId != chosen.id || cur.selectedGroupId != groupId
            repository.settings.update {
                it.copy(
                    selectedProfileId = chosen.id,
                    selectedGroupId = groupId,
                    lastProfileByGroup = it.lastProfileByGroup + (groupId to chosen.id),
                )
            }
            if (outboundChanged) {
                routeEpoch.incrementAndGet()
            }
            if (outboundChanged && (_coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING)) {
                HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_RELOAD)
            }
            onResult(chosen)
        }
    }

    fun setOutboundMode(context: Context, mode: OutboundMode) {
        scope.launch {
            val prev = repository.settings.current().outboundMode
            repository.settings.update { it.copy(outboundMode = mode) }
            if (prev != mode) {
                routeEpoch.incrementAndGet()
            }
            if (_coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING) {
                HacBoxVpnService.startService(context, HacBoxVpnService.ACTION_RELOAD)
            } else if (prev != mode) {
                refreshEgressIp(force = false, delayMs = 0L)
            }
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
        val probeKey = buildString {
            append(if (useProxy) "proxy" else "direct")
            append(':').append(settings.outboundMode.name)
            append(':').append(if (settings.policyGroupsEnabled) "pg:${chosenGroupTag.orEmpty()}" else "node:${if (useProxy) settings.selectedProfileId else -1L}")
            append(':').append(settings.mixedPort)
            append(":c").append(coreEpoch.get())
            append(":h").append(hostEpoch.get())
            append(":r").append(routeEpoch.get())
        }
        val existing = _egressIpState.value
        val pathFlipped = existing.info != null && existing.info.isDirect == useProxy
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
        _egressIpState.value = EgressIpUiState(
            info = if (clearStaleInfo) null else existing.info,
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
                        lastEgressProbeKey = probeKey
                        lastEgressSuccessMs = System.currentTimeMillis()
                        _egressIpState.value = EgressIpUiState(info = info, loading = false, error = null)
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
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
        scope.launch {
            runUrlTestForProfile(profile, retryOnceOnFail = false)
        }
    }

    fun testGroupProfiles(groupId: Long) {
        groupTestJob?.cancel()
        CoreBridge.cancelUrlTestBatch()
        groupTestJob = scope.launch {
            val profiles = repository.getProfilesInGroup(groupId)
            if (profiles.isEmpty()) return@launch
            val settings = repository.settings.current()
            val concurrency = settings.urlTestConcurrency.coerceIn(1, 64)
            val allIds = profiles.map { it.id }.toSet()
            _testingProfileIds.update { it + allIds }

            val completedIds = ConcurrentHashMap.newKeySet<Long>()
            try {
                val decodedList = profiles.map { it to repository.decodeConfig(it) }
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
                    val tagToProfile = LinkedHashMap<String, ProxyProfileEntity>(chunk.size)
                    val batchEntries = chunk.map { (profile, cfg) ->
                        val tag = "p_${profile.id}"
                        tagToProfile[tag] = profile
                        tag to cfg
                    }
                    val batchJson = SingBoxConfigBuilder.buildBatchUrlTestConfig(batchEntries, settings)
                    val tagsCsv = batchEntries.joinToString(",") { it.first }
                    val pendingUpdates = mutableListOf<Job>()

                    val batchRes = CoreBridge.urlTestBatch(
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
                        if (CoreBridge.isRunning()) {
                            CoreBridge.setOutboundDelay("node_${profile.id}", normalized)
                        }
                        _testingProfileIds.update { it - profile.id }
                        pendingUpdates += scope.launch {
                            repository.updateLatency(profile.id, normalized)
                        }
                    }

                    pendingUpdates.forEach { it.join() }

                    // If one malformed node made the shared batch box fail to initialize, gracefully
                    // fall back to isolated per-node testing for any uncompleted nodes in this chunk.
                    if (batchRes.isFailure) {
                        val remaining = chunk.map { it.first }.filter { it.id !in completedIds }
                        if (remaining.isNotEmpty()) {
                            val detail = urlTestFailureDetail(batchRes.exceptionOrNull()?.message)
                            recordLocalLog(3, "Batch URLTest fallback: $detail")
                            val fallbackSem = Semaphore(concurrency.coerceAtMost(4))
                            remaining.map { profile ->
                                async {
                                    fallbackSem.withPermit {
                                        runUrlTestForProfile(profile, retryOnceOnFail = true)
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }

                // Custom raw sing-box JSON profiles have standalone configs and are tested individually.
                if (customProfiles.isNotEmpty()) {
                    val sem = Semaphore(concurrency.coerceAtMost(3))
                    customProfiles.map { profile ->
                        async {
                            sem.withPermit {
                                runUrlTestForProfile(profile, retryOnceOnFail = true)
                            }
                        }
                    }.awaitAll()
                }
            } catch (e: CancellationException) {
                CoreBridge.cancelUrlTestBatch()
                throw e
            } finally {
                _testingProfileIds.update { it - allIds }
                if (CoreBridge.isRunning()) {
                    _runtimeGroups.value = CoreBridge.getOutboundGroups()
                }
            }
        }
    }

    private suspend fun runUrlTestForProfile(
        profile: ProxyProfileEntity,
        retryOnceOnFail: Boolean = false,
    ) {
        _testingProfileIds.update { it + profile.id }
        try {
            val settings = repository.settings.current()
            val running = CoreBridge.isRunning()
            val nodeTag = "node_${profile.id}"

            // Fast path: when core is running and node_<id> is loaded in the live sing-box instance,
            // probe directly inside the live box so URLTest HistoryStorage refreshes immediately with zero box.New() churn.
            if (running) {
                var liveMs = CoreBridge.testSingleOutbound(nodeTag, settings.urlTestUrl, 5000).getOrNull()
                if (liveMs == null &&
                    !settings.policyGroupsEnabled &&
                    settings.outboundMode != OutboundMode.DIRECT &&
                    profile.id == settings.selectedProfileId
                ) {
                    liveMs = CoreBridge.testSingleOutbound("proxy", settings.urlTestUrl, 5000).getOrNull()
                }
                if (liveMs != null) {
                    if (liveMs == 0) {
                        recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: live probe failed")
                    }
                    repository.updateLatency(profile.id, liveMs)
                    _runtimeGroups.value = CoreBridge.getOutboundGroups()
                    return
                }
            }

            val config = repository.decodeConfig(profile)
            val testJson = if (config.protocol == ProxyProtocol.CHAIN || config.detourRef.isNotBlank()) {
                val allProfiles = repository.getAllProfiles().map { p ->
                    com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                        id = p.id,
                        groupId = p.groupId,
                        name = p.name,
                        protocol = p.protocol,
                        config = repository.decodeConfig(p),
                        orderIndex = p.orderIndex,
                    )
                }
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
                    repository.updateLatency(profile.id, 0)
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
            repository.updateLatency(profile.id, latency)
            if (CoreBridge.isRunning()) {
                CoreBridge.setOutboundDelay(nodeTag, latency)
                _runtimeGroups.value = CoreBridge.getOutboundGroups()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            recordLocalLog(3, "URLTest [${profile.protocolEnum.shortTag}]: probe failed")
            runCatching { repository.updateLatency(profile.id, 0) }
        } finally {
            _testingProfileIds.update { it - profile.id }
        }
    }

    fun closeConnection(id: String) {
        scope.launch {
            CoreBridge.closeConnection(id)
            val updated = CoreBridge.getConnections()
            _connections.value = updated
            _activeConnectionCount.value = updated.size
        }
    }

    fun closeAllConnections() {
        scope.launch {
            CoreBridge.closeAllConnections()
            _connections.value = emptyList()
            _activeConnectionCount.value = 0
        }
    }

    fun clearLogs() {
        CoreBridge.clearLogs()
        synchronized(logLock) {
            logRing.clear()
        }
        _logs.value = emptyList()
        _logCount.value = 0
    }

    fun checkSingBoxConfig(json: String): Result<Unit> = CoreBridge.checkConfig(json)

    /**
     * Single unified candidate config compiler & validator shared by Override Preview,
     * Override Save, and Policy-Groups Enable so all three paths enforce the exact same
     * override syntax, sing-box CheckConfig, and post-Apply TCP listener conflict rules.
     */
    private suspend fun validateAndBuildCandidateConfig(
        context: Context,
        candidateSettings: com.hacrubin.hacbox.data.model.AppSettings,
        requireNodeForPreview: Boolean = false,
        template: PolicyTemplate? = null,
    ): Result<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            com.hacrubin.hacbox.data.model.ExternalControllerSettings
                .validateOverrideStructure(candidateSettings.overrideJson)
                ?.let { error(it) }

            val settings = candidateSettings
            val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
            val profile = if (isDirectMode) {
                null
            } else {
                repository.getProfile(settings.selectedProfileId)
                    ?: repository.getAllProfiles().firstOrNull()
            }
            if (!isDirectMode && profile == null && requireNodeForPreview) {
                error("No proxy node available to validate config")
            }

            val policyMode = settings.policyGroupsEnabled
            val baseJson: String
            val primaryTag: String
            val subHostsJson: String

            if (!isDirectMode && profile == null) {
                // No proxy node imported yet: still validate override merge + mixed-in + managed
                // external controller collisions against a minimal valid sing-box config.
                val listenAddr = if (settings.allowLan) "0.0.0.0" else "127.0.0.1"
                baseJson = """{"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"$listenAddr","listen_port":${settings.mixedPort}}],"outbounds":[{"type":"direct","tag":"direct"}]}"""
                primaryTag = "direct"
                subHostsJson = ""
            } else {
                val activeProfileId = if (isDirectMode) -1L else profile!!.id
                val resolvedActiveGroupId = profile?.groupId?.takeIf { it > 0L }
                    ?: settings.selectedGroupId.takeIf { it > 0L }
                    ?: repository.getAllGroups().firstOrNull()?.id
                    ?: 0L
                val baseRules = repository.effectiveEnabledRulesForSub(if (policyMode) resolvedActiveGroupId else 0L)
                val rules = template?.let { baseRules.map(it::bindRule) } ?: baseRules
                val requestedTags = rules.flatMap { SingBoxConfigBuilder.splitTokens(it.ruleSets) }
                val ruleSetPaths = com.hacrubin.hacbox.data.repo.RuleSetManager.resolveRuleSetPaths(context, requestedTags)
                val config = if (isDirectMode) com.hacrubin.hacbox.data.model.ProxyConfig() else repository.decodeConfig(profile!!)
                val policyGroups = if (policyMode) {
                    val (existingPolicyGroups, isSubOwned) = repository.effectivePolicyGroupsForSub(resolvedActiveGroupId)
                    val rawPolicyGroups = if (isSubOwned) {
                        existingPolicyGroups
                    } else {
                        template?.groups ?: existingPolicyGroups
                    }
                    CoreBridge.applyPolicyGroupOverrides(rawPolicyGroups, settings.overrideJson)
                } else if (!isDirectMode && (config.protocol == ProxyProtocol.CHAIN || config.detourRef.isNotBlank())) {
                    // Keep PolicyGroupsEnabled=false while supplying scoped groups for explicit pg:<tag> detours.
                    repository.effectivePolicyGroupsForSub(resolvedActiveGroupId).first
                } else {
                    emptyList()
                }
                val usePolicyGroups = !isDirectMode && policyMode && policyGroups.isNotEmpty()
                val hasCustomRuleTargets = rules.any { r ->
                    val ob = r.outbound.trim().lowercase()
                    ob.startsWith("pg:") || ob.startsWith("node:")
                }
                val needsTopologyCompiler = !isDirectMode && (
                    usePolicyGroups ||
                        config.protocol == ProxyProtocol.CHAIN ||
                        config.detourRef.isNotBlank() ||
                        hasCustomRuleTargets
                    )
                var resolvedPrimaryTag = "proxy"
                baseJson = if (needsTopologyCompiler) {
                    val allProfiles = repository.getAllProfiles().map { p ->
                        com.hacrubin.hacbox.data.model.TopologyProfileInputDto(
                            id = p.id,
                            groupId = p.groupId,
                            name = p.name,
                            protocol = p.protocol,
                            config = repository.decodeConfig(p),
                            orderIndex = p.orderIndex,
                        )
                    }
                    val existingAllPolicyGroups = repository.allEffectivePolicyGroups()
                    val allPolicyGroups = template?.allGroups(existingAllPolicyGroups) ?: existingAllPolicyGroups
                    val compiled = CoreBridge.compileTopology(
                        com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                            activeProfileId = activeProfileId,
                            activeGroupId = resolvedActiveGroupId,
                            profiles = allProfiles,
                            policyGroups = policyGroups,
                            allPolicyGroups = allPolicyGroups,
                            policyGroupsEnabled = usePolicyGroups,
                            ruleOutbounds = rules.map { it.outbound },
                            serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                            defaultUrlTestUrl = settings.urlTestUrl,
                            outboundMode = settings.outboundMode.name,
                        ),
                    ).getOrThrow()
                    resolvedPrimaryTag = compiled.primaryTag.ifBlank { "proxy" }
                    SingBoxConfigBuilder.buildRuntimeConfigFromTopology(compiled, settings, rules, ruleSetPaths)
                } else {
                    SingBoxConfigBuilder.buildRuntimeConfig(config, settings, rules, ruleSetPaths)
                }
                primaryTag = resolvedPrimaryTag
                val activeGrp = if (policyMode && resolvedActiveGroupId > 0L) repository.getGroup(resolvedActiveGroupId) else null
                subHostsJson = if (activeGrp?.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
                    activeGrp?.hostsJson.orEmpty()
                } else {
                    ""
                }
            }

            val finalJson = if (policyMode) {
                CoreBridge.applyConfigOverride(baseJson, settings.overrideJson, subHostsJson, primaryTag).getOrThrow()
            } else {
                baseJson
            }
            CoreBridge.checkConfig(finalJson).getOrThrow()
            com.hacrubin.hacbox.data.model.ExternalControllerSettings
                .validateCandidateConfig(settings, finalJson)
                ?.let { conflictMsg -> error(conflictMsg) }
            finalJson
        }
    }

    /**
     * Compiles the effective sing-box runtime config with [overrideJson] layered on top
     * and validates it against the real embedded sing-box v1.14.6 engine and managed controllers.
     */
    suspend fun previewConfigWithOverride(
        context: Context,
        overrideJson: String,
    ): Result<String> {
        val candidate = repository.settings.current().copy(overrideJson = overrideJson)
        return validateAndBuildCandidateConfig(context, candidate, requireNodeForPreview = true)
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
        val commit = settingsWriteMutex.withLock {
            startEpoch = _activeControllerStatus.value.runEpoch
            wasRunning = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
            val current = repository.settings.current()
            val candidate = current.copy(overrideJson = overrideJson)
            val check = validateAndBuildCandidateConfig(appCtx, candidate, requireNodeForPreview = false)
            if (check.isFailure) return@withLock check.map { 0L }
            repository.settings.update { it.copy(overrideJson = overrideJson) }
            Result.success(settingsCommitSeq.incrementAndGet())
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

    private suspend fun changePolicyMode(
        context: Context,
        enabled: Boolean,
        resetTemplate: Boolean,
    ): Result<Unit> = settingsWriteMutex.withLock {
        val appCtx = context.applicationContext
        val current = repository.settings.current()
        val groups = if (enabled) repository.getAllPolicyGroups() else emptyList()
        val template = if (enabled && (resetTemplate || groups.isEmpty())) {
            val defaults = CoreBridge.defaultPolicyGroups(current.language.name)
            if (defaults.isEmpty()) {
                return@withLock Result.failure(IllegalStateException("Default policy groups unavailable"))
            }
            PolicyTemplate(settingsCommitSeq.get() + 1, defaults, groups.filter { it.originGroupId == 0L })
        } else {
            null
        }
        if (enabled) {
            val check = validateAndBuildCandidateConfig(
                context = appCtx,
                candidateSettings = current.copy(policyGroupsEnabled = true),
                template = template,
            )
            if (check.isFailure) return@withLock check.map { }
        }

        val running = _coreState.value == CoreState.RUNNING || _coreState.value == CoreState.STARTING
        if (template == null) {
            repository.settings.update { it.copy(policyGroupsEnabled = enabled) }
        } else if (!running) {
            try {
                repository.applyDefaultPolicyGroups(template)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock Result.failure(e)
            }
        }

        // Keep the old Room rows and rule targets intact until the VPN has bound its listeners.
        val result = if (!running) {
            settingsCommitSeq.incrementAndGet()
            Result.success(Unit)
        } else if (template != null) {
            pendingPolicyTemplate.stage(template) { reloadPolicyMode(appCtx) }
        } else {
            reloadPolicyMode(appCtx)
        }
        if (result.isSuccess) setEgressTargetGroup(null)
        result
    }

    private suspend fun reloadPolicyMode(context: Context): Result<Unit> {
        val startEpoch = _activeControllerStatus.value.runEpoch
        val targetRevision = settingsCommitSeq.incrementAndGet()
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
        scope.launch {
            _runtimeGroups.value = if (CoreBridge.isRunning()) {
                CoreBridge.getOutboundGroups()
            } else {
                emptyList()
            }
        }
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
    ): Result<Unit> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val persistedRef = when {
            targetTag.startsWith("node_") -> targetTag.removePrefix("node_").toLongOrNull()?.let { "node:$it" } ?: targetTag
            targetTag.equals("direct", true) -> "direct"
            targetTag.equals("block", true) -> "block"
            targetTag.startsWith("pg:") || targetTag.startsWith("node:") -> targetTag
            else -> "pg:$targetTag"
        }
        val curSettings = repository.settings.current()
        val activeSubId = if (curSettings.selectedProfileId > 0L) {
            repository.getProfile(curSettings.selectedProfileId)?.groupId ?: curSettings.selectedGroupId
        } else {
            curSettings.selectedGroupId
        }
        val targetSubId = if (subGroupId > 0L) subGroupId else activeSubId
        val originId = repository.effectiveOriginGroupIdForSub(targetSubId)

        // Browsing a different subscription -> activate that subscription and reload core with new selection.
        if (subGroupId > 0L && subGroupId != activeSubId) {
            repository.updatePolicyGroupSelection(groupTag, persistedRef, originId)
            val profiles = repository.getProfilesInGroup(subGroupId)
            val explicitPid = persistedRef.takeIf { it.startsWith("node:") }
                ?.removePrefix("node:")?.toLongOrNull()
            val chosen = explicitPid?.let { pid -> profiles.firstOrNull { it.id == pid } }
                ?: HacBoxRepository.pickDefaultProfile(profiles, curSettings.lastProfileByGroup[subGroupId])
                ?: profiles.firstOrNull()
            if (chosen != null) {
                repository.settings.update {
                    it.copy(
                        selectedProfileId = chosen.id,
                        selectedGroupId = subGroupId,
                        lastProfileByGroup = it.lastProfileByGroup + (subGroupId to chosen.id),
                    )
                }
            } else {
                repository.settings.update { it.copy(selectedGroupId = subGroupId) }
            }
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

        val preRes = selectionCoordinator.trySelectLiveBeforePersist(
            groupTag = groupTag,
            targetTag = targetTag,
            coreState = { _coreState.value },
            isRunning = CoreBridge::isRunning,
            selectLive = CoreBridge::selectOutbound,
        )
        if (preRes.isFailure) {
            return@withContext Result.failure(preRes.exceptionOrNull() ?: IllegalStateException("selectOutbound failed"))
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
                return@withContext Result.failure(postRes.exceptionOrNull() ?: IllegalStateException("selectOutbound failed"))
            }
            appliedLive = postRes.getOrDefault(false)
        }
        if (appliedLive) {
            val snaps = CoreBridge.getOutboundGroups()
            _runtimeGroups.value = snaps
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
     * Fast-path 0ms hot-switch when selecting a node from Nodes view while policy groups are active
     * and the node is already a member of the primary selector group.
     */
    suspend fun tryHotSwitchPrimaryNode(profile: ProxyProfileEntity): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (!CoreBridge.isRunning()) return@withContext false
        val settings = repository.settings.current()
        if (!settings.policyGroupsEnabled) return@withContext false
        val (effectiveGroups, _) = repository.effectivePolicyGroupsForSub(profile.groupId)
        val primary = effectiveGroups.firstOrNull { !it.hidden } ?: effectiveGroups.firstOrNull() ?: return@withContext false
        if (!primary.type.equals("selector", ignoreCase = true)) return@withContext false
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
            _runtimeGroups.value = CoreBridge.getOutboundGroups()
            refreshEgressIp(force = true, delayMs = 200L, evictPools = true)
        }
        ok
    }

    /**
     * Probes all candidate outbounds inside groupTag through the live running core with high concurrency,
     * strict 5s per-node timeout, and real-time streaming updates into Room + live runtime group snapshots.
     */
    fun testPolicyGroup(groupTag: String, onDone: ((Int) -> Unit)? = null) {
        if (_testingGroupTags.value.contains(groupTag)) return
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
            _testingGroupTags.update { it + groupTag }
            if (leafIds.isNotEmpty()) {
                _testingProfileIds.update { it + leafIds }
            }
            val pendingUpdates = java.util.Collections.synchronizedList(mutableListOf<Job>())
            val lastSnapRefreshMs = AtomicLong(0L)
            try {
                val settings = repository.settings.current()
                val concurrency = settings.urlTestConcurrency.coerceIn(1, 64).coerceAtLeast(16)
                val res = CoreBridge.testOutboundGroupStream(
                    groupTag = groupTag,
                    testUrl = settings.urlTestUrl,
                    concurrency = concurrency,
                    timeoutMs = 5000,
                ) { tag, ms, _ ->
                    val normalized = if (ms > 0) ms else 0
                    val pid = tag.removePrefix("node_").toLongOrNull()
                    if (tag.isNotBlank()) {
                        _runtimeGroups.update { list ->
                            var changed = false
                            val next = list.map { rg ->
                                val hasMember = rg.all.contains(tag)
                                val hasDelay = rg.delays.containsKey(tag)
                                if (!hasMember && !hasDelay && rg.resolved != tag) {
                                    rg
                                } else {
                                    changed = true
                                    val nextDelays = LinkedHashMap(rg.delays)
                                    nextDelays[tag] = normalized
                                    rg.copy(
                                        delays = nextDelays,
                                        delayMs = if (rg.resolved == tag) normalized else rg.delayMs,
                                    )
                                }
                            }
                            if (changed) next else list
                        }
                    }
                    if (pid != null && pid > 0L) {
                        _testingProfileIds.update { it - pid }
                        pendingUpdates += scope.launch {
                            repository.updateLatency(pid, normalized)
                        }
                    }
                    val now = System.currentTimeMillis()
                    val prev = lastSnapRefreshMs.get()
                    if (now - prev >= 250L && lastSnapRefreshMs.compareAndSet(prev, now)) {
                        scope.launch {
                            if (CoreBridge.isRunning()) {
                                _runtimeGroups.value = CoreBridge.getOutboundGroups()
                            }
                        }
                    }
                }
                val delays = res.getOrElse {
                    recordLocalLog(3, "Group URLTest: live group probe failed")
                    emptyMap()
                }
                pendingUpdates.toList().forEach { it.join() }
                if (CoreBridge.isRunning()) {
                    _runtimeGroups.value = CoreBridge.getOutboundGroups()
                }
                onDone?.invoke(delays.size)
            } finally {
                _testingGroupTags.update { it - groupTag }
                if (leafIds.isNotEmpty()) {
                    _testingProfileIds.update { it - leafIds }
                }
            }
        }
    }

    // ---- Callbacks from HacBoxVpnService ----

    internal fun applyStartupSelections(desiredSelections: Map<String, String>) {
        selectionCoordinator.applyStartupSelections(desiredSelections, CoreBridge::applyOutboundSelections)
    }

    internal fun onServiceStarting() {
        selectionCoordinator.onStarting()
        _activeControllerStatus.value = ActiveControllerStatus()
        _coreState.value = CoreState.STARTING
    }

    internal fun onServiceStarted(
        profileId: Long,
        profileName: String,
        controllerStatus: ActiveControllerStatus = ActiveControllerStatus(),
    ) {
        val epoch = coreEpoch.incrementAndGet()
        _activeControllerStatus.value = controllerStatus.copy(runEpoch = epoch)
        _coreState.value = CoreState.RUNNING
        _activeProfileId.value = profileId
        _activeProfileName.value = profileName
        _connectedSinceMs.value = System.currentTimeMillis()
        _lastError.value = null
        recordLocalLog(4, "HacBox started with profile: $profileName")
        refreshEgressIp(force = false, delayMs = 350L, evictPools = true)
    }

    internal fun onServiceError(message: String) {
        _lastError.value = message
        recordLocalLog(2, message)
    }

    private fun recordLocalLog(level: Int, message: String) {
        CoreBridge.appendLog(level, message)
        if (!hasLogObservers()) {
            _logCount.update { (it + 1).coerceAtMost(MAX_LOG_ENTRIES) }
        }
    }

    internal fun onServiceStopped() {
        selectionCoordinator.onStopped()
        val wasAlreadyStopped = _coreState.value == CoreState.STOPPED
        _activeControllerStatus.value = ActiveControllerStatus()
        _coreState.value = CoreState.STOPPED
        _activeProfileName.value = ""
        _connectedSinceMs.value = 0L
        _stats.value = CoreStatsSnapshot()
        _trafficSample.value = TrafficSample()
        _connections.value = emptyList()
        _activeConnectionCount.value = 0
        _runtimeGroups.value = emptyList()
        _testingGroupTags.value = emptySet()
        _trafficHistory.value = List(40) { TrafficSample() }
        if (!wasAlreadyStopped) {
            coreEpoch.incrementAndGet()
            refreshEgressIp(force = false, delayMs = 450L, evictPools = true)
        }
    }

    internal fun onMonitorTick(
        stats: CoreStatsSnapshot,
        proxyUpRate: Long,
        proxyDownRate: Long,
        directUpRate: Long,
        directDownRate: Long,
        connections: List<ActiveConnection>?,
    ) {
        _stats.value = stats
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
        if (connections != null) {
            _connections.value = connections
            _activeConnectionCount.value = connections.size
        } else {
            _activeConnectionCount.value = stats.activeConnections
        }
        if (stats.logCount > 0 || !hasLogObservers()) {
            _logCount.value = stats.logCount
        }
    }

    companion object {
        private const val MAX_LOG_ENTRIES = 1000
        private const val EGRESS_CONFIRM_RETRY_MS = 1200L
        private const val EGRESS_RESUME_STALE_MS = 60_000L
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
        if (!hasLogObservers()) return
        val clean = message.trim()
        if (clean.isEmpty()) return
        val entry = CoreLogEntry(
            id = logSeq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            message = clean,
        )
        var immediateSnapshot: List<CoreLogEntry>? = null
        val newSize: Int
        synchronized(logLock) {
            if (logRing.size >= MAX_LOG_ENTRIES) {
                logRing.removeFirst()
            }
            logRing.addLast(entry)
            newSize = logRing.size
            if (_logs.value.isEmpty()) {
                immediateSnapshot = ArrayList(logRing)
            }
        }
        _logCount.value = newSize
        if (immediateSnapshot != null) {
            _logs.value = immediateSnapshot!!
        } else if (logFlushScheduled.compareAndSet(false, true)) {
            scope.launch {
                delay(180L)
                logFlushScheduled.set(false)
                if (!hasLogObservers()) return@launch
                val snapshot = synchronized(logLock) { ArrayList(logRing) }
                _logs.value = snapshot
                _logCount.value = snapshot.size
            }
        }
    }
}
