package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.model.ActiveConnection
import com.hacrubin.hacbox.data.model.AppTrafficDelta
import com.hacrubin.hacbox.data.model.CoreLogEntry
import com.hacrubin.hacbox.data.model.CoreStatsSnapshot
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.FullSubscriptionBundleDto
import com.hacrubin.hacbox.data.model.GroupFileExport
import com.hacrubin.hacbox.data.model.GroupYamlRequest
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.ParsedFullProxyDto
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.TopologyCompileRequestDto
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.libcore.AndroidPlatform
import com.hacrubin.hacbox.libcore.Libcore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Typed Kotlin wrapper around the gomobile-compiled sing-box Go libcore.aar.
 *
 * Loading `libhacboxcore.so` (~59 MB) is deferred until the first active Go core call via
 * [configurePaths] + [ensureInitialized] so opening the UI while VPN is off avoids mapping
 * the native shared library and Go runtime into memory.
 */
object CoreBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private data class CorePaths(
        val baseDir: String,
        val workingDir: String,
        val tempDir: String,
    )

    private data class DefaultInterfaceSnapshot(
        val name: String,
        val index: Int,
        val mtu: Int,
        val prefixesCsv: String,
    )

    private const val MAX_PRE_INIT_LOGS = 64

    private val setupLock = Any()
    private val preInitLogsLock = Any()
    private val preInitLogs = ArrayDeque<CoreLogEntry>(MAX_PRE_INIT_LOGS)
    private var preInitLogSeq = 0L
    private var logClearGen = 0L
    private var libcoreNativeReady = false

    @Volatile
    private var configuredPaths: CorePaths? = null

    @Volatile
    private var pendingDefaultInterface: DefaultInterfaceSnapshot? = null

    @Volatile
    private var libcoreInitialized = false

    @Volatile
    private var desiredLogStreamEnabled = false

    @Volatile
    internal var preInitLogListener: ((level: Int, message: String) -> Unit)? = null

    fun isLoaded(): Boolean = libcoreInitialized

    internal fun preInitLogCount(): Int = synchronized(preInitLogsLock) { preInitLogs.size }

    /**
     * Transfers buffered pre-init logs into native Libcore before publishing [libcoreInitialized].
     *
     * Never holds [preInitLogsLock] across native calls or UI listeners, and tracks [logClearGen]
     * so a concurrent [clearLogs] during handoff wipes any in-flight native write instead of
     * allowing pre-clear messages to reappear.
     */
    internal fun runPreInitLogHandoff(
        appendNative: (Int, String) -> Unit,
        clearNative: () -> Unit,
        onPublished: () -> Unit = {},
    ) {
        synchronized(preInitLogsLock) {
            libcoreNativeReady = true
        }
        while (true) {
            val (startGen, batch) = synchronized(preInitLogsLock) {
                if (preInitLogs.isEmpty()) {
                    libcoreInitialized = true
                    return@synchronized logClearGen to null
                }
                logClearGen to ArrayList(preInitLogs)
            }
            if (batch == null) {
                onPublished()
                return
            }
            var clearedMidBatch = false
            var lastFlushedId = 0L
            for (entry in batch) {
                if (synchronized(preInitLogsLock) { logClearGen != startGen }) {
                    clearedMidBatch = true
                    break
                }
                runCatching { appendNative(entry.level, entry.message) }
                lastFlushedId = entry.id
                if (synchronized(preInitLogsLock) { logClearGen != startGen }) {
                    clearedMidBatch = true
                    break
                }
            }
            if (clearedMidBatch) {
                runCatching { clearNative() }
                continue
            }
            val (published, clearedBeforePublish) = synchronized(preInitLogsLock) {
                if (logClearGen != startGen) {
                    false to true
                } else {
                    while (preInitLogs.isNotEmpty() && preInitLogs.first().id <= lastFlushedId) {
                        preInitLogs.removeFirst()
                    }
                    if (preInitLogs.isEmpty()) {
                        libcoreInitialized = true
                        true to false
                    } else {
                        false to false
                    }
                }
            }
            if (published) {
                onPublished()
                return
            }
            if (clearedBeforePublish) {
                runCatching { clearNative() }
            }
        }
    }

    internal fun clearLogsWithNative(clearNative: () -> Unit) {
        val shouldClearNative = synchronized(preInitLogsLock) {
            logClearGen++
            preInitLogs.clear()
            libcoreNativeReady
        }
        if (shouldClearNative) {
            runCatching { clearNative() }
        }
    }

    internal fun resetInitializationForTest() {
        synchronized(preInitLogsLock) {
            libcoreInitialized = false
            libcoreNativeReady = false
            logClearGen = 0L
            preInitLogs.clear()
            preInitLogSeq = 0L
        }
    }

    /**
     * Records sing-box working directories without eagerly loading `libhacboxcore.so`.
     */
    fun configurePaths(baseDir: String, workingDir: String, tempDir: String) {
        configuredPaths = CorePaths(baseDir, workingDir, tempDir)
    }

    fun setup(baseDir: String, workingDir: String, tempDir: String) {
        configurePaths(baseDir, workingDir, tempDir)
        ensureInitialized()
    }

    private fun ensureInitialized() {
        if (libcoreInitialized) return
        synchronized(setupLock) {
            if (libcoreInitialized) return
            val paths = configuredPaths
            if (paths != null) {
                File(paths.baseDir).mkdirs()
                File(paths.workingDir).mkdirs()
                File(paths.tempDir).mkdirs()
                Libcore.setup(paths.baseDir, paths.workingDir, paths.tempDir)
            } else {
                Libcore.touch()
            }
            runPreInitLogHandoff(
                appendNative = { level, message -> Libcore.appendLog(level, message) },
                clearNative = { Libcore.clearLogs() },
                onPublished = {
                    pendingDefaultInterface?.let { snap ->
                        runCatching {
                            Libcore.setDefaultInterfaceDetails(
                                snap.name,
                                snap.index,
                                snap.mtu,
                                snap.prefixesCsv,
                            )
                        }
                    }
                    if (desiredLogStreamEnabled) {
                        runCatching { Libcore.setLogStreamEnabled(true) }
                    }
                },
            )
        }
    }

    fun version(): String {
        if (!libcoreInitialized) return "sing-box ${BuildConfig.SING_BOX_VERSION}"
        return runCatching { Libcore.version() }.getOrDefault("sing-box ${BuildConfig.SING_BOX_VERSION}")
    }

    fun singBoxVersion(): String {
        if (!libcoreInitialized) return BuildConfig.SING_BOX_VERSION
        return runCatching { Libcore.singBoxVersion() }.getOrDefault(BuildConfig.SING_BOX_VERSION)
    }

    fun setPlatform(platform: AndroidPlatform?) {
        if (platform == null && !libcoreInitialized) return
        ensureInitialized()
        Libcore.setPlatform(platform)
    }

    fun isCompatibleProxy(config: ProxyConfig): Boolean {
        ensureInitialized()
        return Libcore.isCompatibleProxyJson(json.encodeToString(config))
    }

    fun hasSubscriptionPolicies(rawContent: String): Boolean {
        ensureInitialized()
        return Libcore.hasSubscriptionPolicies(rawContent)
    }

    fun subscriptionValidationReason(error: Throwable): String {
        ensureInitialized()
        return Libcore.subscriptionValidationReason(error.message.orEmpty())
    }

    fun checkConfig(configJson: String): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.checkConfig(configJson)
    }

    fun start(
        configJson: String,
        tunFd: Int,
        platform: AndroidPlatform,
        externalController: ExternalControllerSettings,
        activeProfileId: Long,
        profileNames: Map<String, String>,
    ): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.startWithProfiles(
            configJson, tunFd, platform, json.encodeToString(externalController), activeProfileId,
            if (externalController.enabled) json.encodeToString(profileNames) else "",
        )
    }

    fun stop(): Result<Unit> = runCatching {
        RemoteMcp.stopped()
        if (!libcoreInitialized) return@runCatching
        Libcore.stop()
    }

    fun isRunning(): Boolean {
        if (!libcoreInitialized) return false
        return runCatching { Libcore.isRunning() }.getOrDefault(false)
    }

    fun resetNetwork() {
        if (!libcoreInitialized) return
        runCatching { Libcore.resetNetwork() }
    }

    fun closeIdleConnections() {
        if (!libcoreInitialized) return
        runCatching { Libcore.closeIdleConnections() }
    }

    fun devicePause() {
        if (!libcoreInitialized) return
        runCatching { Libcore.devicePause() }
    }

    fun deviceWake() {
        if (!libcoreInitialized) return
        runCatching { Libcore.deviceWake() }
    }

    fun networkPause() {
        if (!libcoreInitialized) return
        runCatching { Libcore.networkPause() }
    }

    fun networkWake() {
        if (!libcoreInitialized) return
        runCatching { Libcore.networkWake() }
    }

    fun setDefaultInterface(
        name: String,
        index: Int,
        mtu: Int = 0,
        prefixesCsv: String = "",
    ) {
        pendingDefaultInterface = DefaultInterfaceSnapshot(name, index, mtu, prefixesCsv)
        if (!libcoreInitialized) return
        runCatching { Libcore.setDefaultInterfaceDetails(name, index, mtu, prefixesCsv) }
    }

    fun setPhysicalDnsServers(handle: Long, serversCsv: String) {
        if (!libcoreInitialized) return
        runCatching { Libcore.setPhysicalDnsServers(handle, serversCsv) }
    }

    fun setDirectIpv6Enabled(enabled: Boolean) {
        if (!libcoreInitialized) return
        runCatching { Libcore.setDirectIpv6Enabled(enabled) }
    }

    fun closeDirectIpv6Connections(): Int {
        if (!libcoreInitialized) return 0
        return runCatching { Libcore.closeDirectIpv6Connections() }.getOrDefault(0)
    }

    fun droppedTunSubnetUdpCount(): Long {
        if (!libcoreInitialized) return 0L
        return runCatching { Libcore.droppedTunSubnetUdpCount() }.getOrDefault(0L)
    }

    fun trimMemory() {
        if (!libcoreInitialized) return
        runCatching { Libcore.trimMemory() }
    }

    fun checkMemoryPressure() {
        if (!libcoreInitialized) return
        runCatching { Libcore.checkMemoryPressure() }
    }

    fun setLogStreamEnabled(enabled: Boolean) {
        desiredLogStreamEnabled = enabled
        if (!libcoreInitialized) return
        runCatching { Libcore.setLogStreamEnabled(enabled) }
    }

    fun setEagerConnectionOwnerLookup(enabled: Boolean) {
        if (!libcoreInitialized) return
        runCatching { Libcore.setEagerConnectionOwnerLookup(enabled) }
    }

    fun appendLog(level: Int, message: String) {
        appendLogInternal(level, message)
    }

    /**
     * Appends a log line to Libcore if loaded, or to the bounded pre-init ring otherwise.
     * Returns `true` when forwarded to Libcore (so callers know whether the pre-init listener handled it).
     */
    internal fun appendLogInternal(level: Int, message: String): Boolean {
        val clean = message.trim()
        if (clean.isEmpty()) return libcoreInitialized
        if (libcoreInitialized) {
            runCatching { Libcore.appendLog(level, clean) }
            return true
        }
        val buffered = synchronized(preInitLogsLock) {
            if (libcoreInitialized) {
                false
            } else {
                if (preInitLogs.size >= MAX_PRE_INIT_LOGS) {
                    preInitLogs.removeFirst()
                }
                preInitLogs.addLast(
                    CoreLogEntry(
                        id = ++preInitLogSeq,
                        timestampMs = System.currentTimeMillis(),
                        level = level,
                        message = clean,
                    ),
                )
                true
            }
        }
        if (buffered) {
            preInitLogListener?.invoke(level, clean)
            return false
        }
        runCatching { Libcore.appendLog(level, clean) }
        return true
    }

    fun getStats(): CoreStatsSnapshot {
        if (!libcoreInitialized) return CoreStatsSnapshot()
        return runCatching {
            json.decodeFromString<CoreStatsSnapshot>(Libcore.getStatsJson())
        }.getOrDefault(CoreStatsSnapshot())
    }

    fun getTailscaleStatus(): com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot {
        if (!libcoreInitialized) return com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot()
        return runCatching {
            json.decodeFromString<com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot>(
                Libcore.getTailscaleStatusJson(),
            )
        }.getOrDefault(com.hacrubin.hacbox.data.model.TailscaleStatusSnapshot())
    }

    fun setTailscaleExitNode(stableId: String): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.setTailscaleExitNode(stableId.trim())
    }

    fun pingTailscalePeer(peerIp: String, timeoutMs: Int = 8000): Result<com.hacrubin.hacbox.data.model.TailscalePingResult> =
        runCatching {
            ensureInitialized()
            val raw = Libcore.pingTailscalePeerJson(peerIp.trim(), timeoutMs)
            json.decodeFromString<com.hacrubin.hacbox.data.model.TailscalePingResult>(raw)
        }

    fun logoutTailscale(): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.logoutTailscale()
    }

    fun getConnections(): List<ActiveConnection> {
        if (!libcoreInitialized) return emptyList()
        return runCatching {
            json.decodeFromString<List<ActiveConnection>>(Libcore.getConnectionsJson())
        }.getOrDefault(emptyList())
    }

    fun drainAppTraffic(): List<AppTrafficDelta> {
        if (!libcoreInitialized) return emptyList()
        return runCatching {
            json.decodeFromString<List<AppTrafficDelta>>(Libcore.drainAppTrafficJson())
        }.getOrDefault(emptyList())
    }

    fun drainDomainTraffic(): List<com.hacrubin.hacbox.data.model.DomainTrafficDelta> {
        if (!libcoreInitialized) return emptyList()
        return runCatching {
            json.decodeFromString<List<com.hacrubin.hacbox.data.model.DomainTrafficDelta>>(Libcore.drainDomainTrafficJson())
        }.getOrDefault(emptyList())
    }

    fun closeConnection(id: String): Boolean {
        if (!libcoreInitialized) return false
        return runCatching { Libcore.closeConnection(id) }.getOrDefault(false)
    }

    fun closeAllConnections() {
        if (!libcoreInitialized) return
        runCatching { Libcore.closeAllConnections() }
    }

    fun getRecentLogs(): List<CoreLogEntry> {
        if (!libcoreInitialized) {
            return synchronized(preInitLogsLock) { ArrayList(preInitLogs) }
        }
        return runCatching {
            json.decodeFromString<List<CoreLogEntry>>(Libcore.getRecentLogsJson())
        }.getOrDefault(emptyList())
    }

    fun clearLogs() {
        clearLogsWithNative { Libcore.clearLogs() }
    }

    /**
     * Performs a real end-to-end RTT URL test through a standalone lightweight sing-box instance.
     * Returns Result containing latency in ms (> 0) on success, or failure with diagnostic error.
     */
    fun urlTestDetailed(
        configJson: String,
        outboundTag: String = "proxy",
        testUrl: String = "https://www.google.com/generate_204",
        timeoutMs: Int = 8000,
    ): Result<Int> = runCatching {
        ensureInitialized()
        val ms = Libcore.urlTest(configJson, outboundTag, testUrl, timeoutMs)
        if (ms > 0) ms else throw IllegalStateException("timeout")
    }

    fun urlTest(
        configJson: String,
        outboundTag: String = "proxy",
        testUrl: String = "https://www.google.com/generate_204",
        timeoutMs: Int = 8000,
    ): Int = urlTestDetailed(configJson, outboundTag, testUrl, timeoutMs).getOrDefault(0)

    /**
     * Runs batch URL tests for multiple outbounds inside ONE shared sing-box instance
     * (shared DNS cache + staggered workers + automatic low-concurrency retry on timeout).
     */
    fun urlTestBatch(
        configJson: String,
        tagsCsv: String,
        testUrl: String = "https://www.google.com/generate_204",
        concurrency: Int = 20,
        timeoutMs: Int = 8000,
        onResult: (tag: String, latencyMs: Int, errMsg: String) -> Unit,
    ): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.urlTestBatch(
            configJson,
            tagsCsv,
            testUrl,
            concurrency,
            timeoutMs,
        ) { tag, latencyMs, errMsg ->
            onResult(tag.orEmpty(), latencyMs, errMsg.orEmpty())
        }
    }

    fun cancelUrlTestBatch() {
        if (!libcoreInitialized) return
        runCatching { Libcore.cancelUrlTestBatch() }
    }

    fun compileTopology(request: TopologyCompileRequestDto): Result<TopologyCompileResultDto> = runCatching {
        ensureInitialized()
        val raw = Libcore.compileTopologyJson(json.encodeToString(request))
        json.decodeFromString<TopologyCompileResultDto>(raw)
    }

    fun compileUrlTestTopology(
        request: TopologyCompileRequestDto,
        profileId: Long,
        targetTag: String = "proxy",
    ): Result<TopologyCompileResultDto> = runCatching {
        ensureInitialized()
        val raw = Libcore.compileUrlTestTopologyJson(json.encodeToString(request), profileId, targetTag)
        json.decodeFromString<TopologyCompileResultDto>(raw)
    }

    fun defaultPolicyGroups(language: String): List<PolicyGroupDto> = runCatching {
        ensureInitialized()
        json.decodeFromString<List<PolicyGroupDto>>(Libcore.defaultPolicyGroupsJson(language))
    }.getOrDefault(emptyList())

    fun applyOutboundSelections(selections: Map<String, String>) {
        if (selections.isEmpty() || !libcoreInitialized) return
        runCatching {
            Libcore.applyOutboundSelectionsJson(json.encodeToString(selections))
        }
    }

    fun selectOutbound(groupTag: String, targetTag: String): Result<Unit> = runCatching {
        ensureInitialized()
        Libcore.selectOutbound(groupTag, targetTag)
    }

    fun getOutboundGroups(): List<OutboundGroupSnapshot> {
        if (!libcoreInitialized) return emptyList()
        return runCatching {
            json.decodeFromString<List<OutboundGroupSnapshot>>(Libcore.getOutboundGroupsJson())
        }.getOrDefault(emptyList())
    }

    fun testOutboundGroupStream(
        generation: Long,
        groupTag: String,
        testUrl: String,
        concurrency: Int = 24,
        timeoutMs: Int = 5000,
        onResult: (tag: String, delayMs: Int, errMsg: String) -> Unit,
    ): Result<Map<String, Int>> = runCatching {
        ensureInitialized()
        val raw = Libcore.testOutboundGroupStreamForGenJson(
            generation,
            groupTag,
            testUrl,
            concurrency,
            timeoutMs,
        ) { tag, delayMs, errMsg ->
            onResult(tag.orEmpty(), delayMs, errMsg.orEmpty())
        }
        json.decodeFromString<Map<String, Int>>(raw)
    }

    /**
     * Probes a single outbound directly inside the live running sing-box instance,
     * immediately updating URLTest HistoryStorage. Returns null if the tag is not in the live box.
     */
    fun testSingleOutbound(
        generation: Long,
        outboundTag: String,
        testUrl: String,
        timeoutMs: Int = 5000,
    ): Result<Int?> = runCatching {
        if (!libcoreInitialized) return@runCatching null
        val ms = Libcore.testSingleOutboundForGen(generation, outboundTag, testUrl, timeoutMs)
        if (ms == -2) null else ms.coerceAtLeast(0)
    }

    fun getCoreInstanceGen(): Long {
        if (!libcoreInitialized) return 0L
        return runCatching { Libcore.getCoreInstanceGen() }.getOrDefault(0L)
    }

    fun setOutboundDelay(outboundTag: String, delayMs: Int) {
        if (!libcoreInitialized) return
        runCatching { Libcore.setOutboundDelay(outboundTag, delayMs) }
    }

    fun setOutboundDelayForGen(expectedCoreGen: Long, outboundTag: String, delayMs: Int): Boolean {
        if (!libcoreInitialized || expectedCoreGen <= 0L) return false
        return runCatching { Libcore.setOutboundDelayForGen(expectedCoreGen, outboundTag, delayMs) }
            .getOrDefault(false)
    }

    internal fun exportGroupYaml(request: GroupYamlRequest): GroupFileExport {
        ensureInitialized()
        return json.decodeFromString<GroupFileExport>(Libcore.exportGroupYamlJson(json.encodeToString(request)))
    }

    internal fun parseGroupNodes(rawContent: String): List<ParsedFullProxyDto> {
        ensureInitialized()
        return json.decodeFromString<List<ParsedFullProxyDto>>(Libcore.parseGroupNodesJson(rawContent))
    }

    fun parseFullSubscription(
        rawContent: String,
        proxyPort: Int = 0,
        userAgent: String = "",
        cached: List<com.hacrubin.hacbox.data.model.TopologyProfileInputDto> = emptyList(),
    ): Result<FullSubscriptionBundleDto> = runCatching {
        ensureInitialized()
        val raw = if (cached.isEmpty()) {
            Libcore.parseFullSubscriptionWithProvidersJson(rawContent, proxyPort, userAgent)
        } else {
            Libcore.parseFullSubscriptionWithCacheJson(rawContent, proxyPort, userAgent, json.encodeToString(cached))
        }
        json.decodeFromString<FullSubscriptionBundleDto>(raw)
    }

    @Serializable
    private data class DynamicFilterProfileInputDto(
        val id: Long,
        val groupId: Long,
        val name: String,
        val sourceName: String = "",
    )

    @Serializable
    private data class DynamicFilterSignatureResultDto(
        val signatures: Map<String, String> = emptyMap(),
    )

    fun evaluateDynamicFilterSignatures(
        profiles: List<ProxyProfileEntity>,
        decodedConfigs: Map<Long, ProxyConfig>,
        policyGroups: List<PolicyGroupDto>,
        overrideJson: String,
    ): Map<Long, String>? {
        if (profiles.isEmpty()) return emptyMap()
        return runCatching {
            ensureInitialized()
            val inputs = profiles.map { p ->
                DynamicFilterProfileInputDto(
                    id = p.id,
                    groupId = p.groupId,
                    name = p.name,
                    sourceName = decodedConfigs[p.id]?.sourceName.orEmpty(),
                )
            }
            val raw = Libcore.evaluateDynamicFilterSignaturesJson(
                json.encodeToString(inputs),
                json.encodeToString(policyGroups),
                overrideJson,
            )
            val decoded = json.decodeFromString<DynamicFilterSignatureResultDto>(raw)
            decoded.signatures.mapNotNull { (k, v) -> k.toLongOrNull()?.let { it to v } }.toMap()
        }.getOrNull()
    }

    fun applyPolicyGroupOverrides(
        policyGroups: List<PolicyGroupDto>,
        overrideJson: String,
    ): List<PolicyGroupDto> {
        if (policyGroups.isEmpty() || overrideJson.isBlank()) return policyGroups
        return runCatching {
            ensureInitialized()
            val raw = Libcore.applyPolicyGroupOverridesJson(json.encodeToString(policyGroups), overrideJson)
            json.decodeFromString<List<PolicyGroupDto>>(raw)
        }.getOrDefault(policyGroups)
    }

    fun overrideRuleSets(settings: com.hacrubin.hacbox.data.model.AppSettings): List<String> {
        if (!settings.policyGroupsEnabled || settings.overrideJson.isBlank() ||
            settings.outboundMode != com.hacrubin.hacbox.data.model.OutboundMode.RULE) return emptyList()
        ensureInitialized()
        return json.decodeFromString(Libcore.overrideRuleSetsJson(settings.overrideJson))
    }

    fun overrideRuleSetsIgnoringMode(overrideJson: String): List<String> {
        if (overrideJson.isBlank()) return emptyList()
        ensureInitialized()
        return json.decodeFromString(Libcore.overrideRuleSetsJson(overrideJson))
    }

    fun applyConfigOverride(
        configJson: String,
        overrideJson: String,
        subHostsJson: String = "",
        primaryTag: String = "proxy",
        mode: String,
        warnings: MutableList<String>? = null,
        allowMissingNodeTargets: Boolean = false,
    ): Result<String> = runCatching {
        if (overrideJson.isBlank() && subHostsJson.isBlank()) return@runCatching configJson
        ensureInitialized()
        if (warnings == null) {
            if (allowMissingNodeTargets) {
                try {
                    Libcore.applyConfigOverrideModeRuntimeJson(configJson, overrideJson, subHostsJson, primaryTag, mode)
                } catch (_: LinkageError) {
                    Libcore.applyConfigOverrideModeJson(configJson, overrideJson, subHostsJson, primaryTag, mode)
                }
            } else {
                Libcore.applyConfigOverrideModeJson(configJson, overrideJson, subHostsJson, primaryTag, mode)
            }
        } else {
            val candidate = Libcore.agentApplyOverride(configJson, overrideJson, subHostsJson, primaryTag, mode)
            warnings.addAll(json.decodeFromString<List<String>>(candidate.warningsJson))
            candidate.config
        }
    }

    fun checkGroupInjections(configJson: String, overrideJson: String) {
        if (overrideJson.isBlank()) return
        ensureInitialized()
        Libcore.checkGroupInjections(configJson, overrideJson)
    }

    fun isOutboundDirect(outboundTag: String): Boolean {
        if (!libcoreInitialized) return false
        return runCatching { Libcore.isOutboundDirect(outboundTag) }.getOrDefault(false)
    }

    fun httpGetViaOutbound(
        outboundTag: String,
        url: String,
        timeoutMs: Int = 5000,
    ): Result<String> = runCatching {
        ensureInitialized()
        Libcore.httpGetViaOutbound(outboundTag, url, timeoutMs)
    }
}
