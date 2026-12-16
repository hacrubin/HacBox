package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.model.ActiveConnection
import com.hacrubin.hacbox.data.model.AppTrafficDelta
import com.hacrubin.hacbox.data.model.CoreLogEntry
import com.hacrubin.hacbox.data.model.CoreStatsSnapshot
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.FullSubscriptionBundleDto
import com.hacrubin.hacbox.data.model.OutboundGroupSnapshot
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.TopologyCompileRequestDto
import com.hacrubin.hacbox.data.model.TopologyCompileResultDto
import com.hacrubin.hacbox.libcore.AndroidPlatform
import com.hacrubin.hacbox.libcore.Libcore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Typed Kotlin wrapper around the gomobile-compiled sing-box v1.14.6 Go libcore.aar.
 */
object CoreBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        coerceInputValues = true
    }

    fun version(): String = runCatching { Libcore.version() }.getOrDefault("sing-box v1.14.6")

    fun singBoxVersion(): String = runCatching { Libcore.singBoxVersion() }.getOrDefault("1.14.6")

    fun setup(baseDir: String, workingDir: String, tempDir: String) {
        Libcore.setup(baseDir, workingDir, tempDir)
    }

    fun setPlatform(platform: AndroidPlatform?) {
        Libcore.setPlatform(platform)
    }

    fun isCompatibleProxy(config: ProxyConfig): Boolean =
        Libcore.isCompatibleProxyJson(json.encodeToString(config))

    fun hasSubscriptionPolicies(rawContent: String): Boolean =
        Libcore.hasSubscriptionPolicies(rawContent)

    fun subscriptionValidationReason(error: Throwable): String =
        Libcore.subscriptionValidationReason(error.message.orEmpty())

    fun checkConfig(configJson: String): Result<Unit> = runCatching {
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
        Libcore.startWithProfiles(
            configJson, tunFd, platform, json.encodeToString(externalController), activeProfileId,
            if (externalController.enabled) json.encodeToString(profileNames) else "",
        )
    }

    fun stop(): Result<Unit> = runCatching {
        Libcore.stop()
    }

    fun isRunning(): Boolean = runCatching { Libcore.isRunning() }.getOrDefault(false)

    fun resetNetwork() {
        runCatching { Libcore.resetNetwork() }
    }

    fun devicePause() {
        runCatching { Libcore.devicePause() }
    }

    fun deviceWake() {
        runCatching { Libcore.deviceWake() }
    }

    fun networkPause() {
        runCatching { Libcore.networkPause() }
    }

    fun networkWake() {
        runCatching { Libcore.networkWake() }
    }

    fun setDefaultInterface(name: String, index: Int) {
        runCatching { Libcore.setDefaultInterface(name, index) }
    }

    fun setPhysicalDnsServers(handle: Long, serversCsv: String) {
        runCatching { Libcore.setPhysicalDnsServers(handle, serversCsv) }
    }

    fun setDirectIpv6Enabled(enabled: Boolean) {
        runCatching { Libcore.setDirectIpv6Enabled(enabled) }
    }

    fun closeDirectIpv6Connections(): Int = runCatching {
        Libcore.closeDirectIpv6Connections()
    }.getOrDefault(0)

    fun droppedTunSubnetUdpCount(): Long = runCatching {
        Libcore.droppedTunSubnetUdpCount()
    }.getOrDefault(0L)

    fun trimMemory() {
        runCatching { Libcore.trimMemory() }
    }

    fun setLogStreamEnabled(enabled: Boolean) {
        runCatching { Libcore.setLogStreamEnabled(enabled) }
    }

    fun setEagerConnectionOwnerLookup(enabled: Boolean) {
        runCatching { Libcore.setEagerConnectionOwnerLookup(enabled) }
    }

    fun appendLog(level: Int, message: String) {
        runCatching { Libcore.appendLog(level, message) }
    }

    fun getStats(): CoreStatsSnapshot = runCatching {
        json.decodeFromString<CoreStatsSnapshot>(Libcore.getStatsJson())
    }.getOrDefault(CoreStatsSnapshot())

    fun getConnections(): List<ActiveConnection> = runCatching {
        json.decodeFromString<List<ActiveConnection>>(Libcore.getConnectionsJson())
    }.getOrDefault(emptyList())

    fun drainAppTraffic(): List<AppTrafficDelta> = runCatching {
        json.decodeFromString<List<AppTrafficDelta>>(Libcore.drainAppTrafficJson())
    }.getOrDefault(emptyList())

    fun drainDomainTraffic(): List<com.hacrubin.hacbox.data.model.DomainTrafficDelta> = runCatching {
        json.decodeFromString<List<com.hacrubin.hacbox.data.model.DomainTrafficDelta>>(Libcore.drainDomainTrafficJson())
    }.getOrDefault(emptyList())

    fun closeConnection(id: String): Boolean = runCatching {
        Libcore.closeConnection(id)
    }.getOrDefault(false)

    fun closeAllConnections() {
        runCatching { Libcore.closeAllConnections() }
    }

    fun getRecentLogs(): List<CoreLogEntry> = runCatching {
        json.decodeFromString<List<CoreLogEntry>>(Libcore.getRecentLogsJson())
    }.getOrDefault(emptyList())

    fun clearLogs() {
        runCatching { Libcore.clearLogs() }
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
        runCatching { Libcore.cancelUrlTestBatch() }
    }

    fun compileTopology(request: TopologyCompileRequestDto): Result<TopologyCompileResultDto> = runCatching {
        val raw = Libcore.compileTopologyJson(json.encodeToString(request))
        json.decodeFromString<TopologyCompileResultDto>(raw)
    }

    fun compileUrlTestTopology(
        request: TopologyCompileRequestDto,
        profileId: Long,
        targetTag: String = "proxy",
    ): Result<TopologyCompileResultDto> = runCatching {
        val raw = Libcore.compileUrlTestTopologyJson(json.encodeToString(request), profileId, targetTag)
        json.decodeFromString<TopologyCompileResultDto>(raw)
    }

    fun defaultPolicyGroups(language: String): List<PolicyGroupDto> = runCatching {
        json.decodeFromString<List<PolicyGroupDto>>(Libcore.defaultPolicyGroupsJson(language))
    }.getOrDefault(emptyList())

    fun applyOutboundSelections(selections: Map<String, String>) {
        if (selections.isEmpty()) return
        runCatching {
            Libcore.applyOutboundSelectionsJson(json.encodeToString(selections))
        }
    }

    fun selectOutbound(groupTag: String, targetTag: String): Result<Unit> = runCatching {
        Libcore.selectOutbound(groupTag, targetTag)
    }

    fun getOutboundGroups(): List<OutboundGroupSnapshot> = runCatching {
        json.decodeFromString<List<OutboundGroupSnapshot>>(Libcore.getOutboundGroupsJson())
    }.getOrDefault(emptyList())

    fun testOutboundGroupStream(
        groupTag: String,
        testUrl: String,
        concurrency: Int = 24,
        timeoutMs: Int = 5000,
        onResult: (tag: String, delayMs: Int, errMsg: String) -> Unit,
    ): Result<Map<String, Int>> = runCatching {
        val raw = Libcore.testOutboundGroupStreamJson(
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
        outboundTag: String,
        testUrl: String,
        timeoutMs: Int = 5000,
    ): Result<Int?> = runCatching {
        val ms = Libcore.testSingleOutbound(outboundTag, testUrl, timeoutMs)
        if (ms == -2) null else ms.coerceAtLeast(0)
    }

    fun setOutboundDelay(outboundTag: String, delayMs: Int) {
        runCatching { Libcore.setOutboundDelay(outboundTag, delayMs) }
    }

    fun parseFullSubscription(
        rawContent: String,
        proxyPort: Int = 0,
        userAgent: String = "",
    ): Result<FullSubscriptionBundleDto> = runCatching {
        val raw = Libcore.parseFullSubscriptionWithProvidersJson(rawContent, proxyPort, userAgent)
        json.decodeFromString<FullSubscriptionBundleDto>(raw)
    }

    fun applyPolicyGroupOverrides(
        policyGroups: List<PolicyGroupDto>,
        overrideJson: String,
    ): List<PolicyGroupDto> {
        if (policyGroups.isEmpty() || overrideJson.isBlank()) return policyGroups
        return runCatching {
            val raw = Libcore.applyPolicyGroupOverridesJson(json.encodeToString(policyGroups), overrideJson)
            json.decodeFromString<List<PolicyGroupDto>>(raw)
        }.getOrDefault(policyGroups)
    }

    fun applyConfigOverride(
        configJson: String,
        overrideJson: String,
        subHostsJson: String = "",
        primaryTag: String = "proxy",
    ): Result<String> = runCatching {
        if (overrideJson.isBlank() && subHostsJson.isBlank()) return@runCatching configJson
        Libcore.applyConfigOverrideJson(configJson, overrideJson, subHostsJson, primaryTag)
    }

    fun isOutboundDirect(outboundTag: String): Boolean = runCatching {
        Libcore.isOutboundDirect(outboundTag)
    }.getOrDefault(false)

    fun httpGetViaOutbound(
        outboundTag: String,
        url: String,
        timeoutMs: Int = 5000,
    ): Result<String> = runCatching {
        Libcore.httpGetViaOutbound(outboundTag, url, timeoutMs)
    }
}
