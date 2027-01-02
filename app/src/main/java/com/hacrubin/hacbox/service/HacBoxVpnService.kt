package com.hacrubin.hacbox.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.MainActivity
import com.hacrubin.hacbox.R
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.model.ActiveControllerStatus
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.parser.MissingRuleSetsException
import com.hacrubin.hacbox.ui.components.neutralizeRegionFlagsForDisplay
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.checkOverrideRuleSets
import com.hacrubin.hacbox.data.repo.SingBoxDashboardAssets
import com.hacrubin.hacbox.data.repo.isTopologyTarget
import com.hacrubin.hacbox.data.repo.forEachOverrideNode
import com.hacrubin.hacbox.data.repo.routingTargets
import com.hacrubin.hacbox.libcore.AndroidPlatform
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.IOException
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

// A missing notification (for example, permission denied) does not establish demotion.
internal inline fun recoverForegroundIfDemoted(
    eligible: () -> Boolean,
    notificationFlags: () -> Int?,
    promote: () -> Unit,
    onFailure: (String, Exception) -> Unit,
) {
    if (!eligible()) return
    val flags = try {
        notificationFlags()
    } catch (e: Exception) {
        onFailure("query", e)
        return
    } ?: return
    if (flags and Notification.FLAG_FOREGROUND_SERVICE != 0 || !eligible()) return
    try {
        promote()
    } catch (e: Exception) {
        onFailure("promote", e)
    }
}

// A late rejection can follow a successful subscription refresh or deletion.
// The old live core can be restored, but its numeric IDs may no longer exist in Room.
internal fun rollbackRuntimeSelection(
    current: AppSettings,
    attempted: AppSettings,
    previous: AppSettings,
    nodeGroups: Map<Long, Long>,
    groups: Set<Long>,
): AppSettings {
    if (current.lastAppliedSyncTxId != attempted.lastAppliedSyncTxId) return current
    var next = if (current.outboundMode == attempted.outboundMode) {
        current.copy(outboundMode = previous.outboundMode)
    } else current
    if (current.lastAppliedSyncTxId != previous.lastAppliedSyncTxId) return next
    if (current.smartMode == attempted.smartMode && previous.smartMode != attempted.smartMode) {
        next = next.copy(smartMode = previous.smartMode)
    }
    if (current.overrideJson == attempted.overrideJson && previous.overrideJson != attempted.overrideJson) {
        val valid = runCatching { forEachOverrideNode(previous.overrideJson) { check(it in nodeGroups) } }
        if (valid.isSuccess) next = next.copy(overrideJson = previous.overrideJson)
    }
    if (current.selectedProfileId == attempted.selectedProfileId && current.selectedGroupId == attempted.selectedGroupId &&
        (previous.selectedProfileId <= 0 || previous.selectedProfileId in nodeGroups) &&
        (previous.selectedGroupId <= 0 || previous.selectedGroupId in groups)
    ) {
        next = next.copy(selectedProfileId = previous.selectedProfileId, selectedGroupId = previous.selectedGroupId)
    }
    if (current.lastProfileByGroup == attempted.lastProfileByGroup && previous.lastProfileByGroup != attempted.lastProfileByGroup) {
        val prior = previous.lastProfileByGroup.filter { (group, id) -> nodeGroups[id] == group }
        if (prior.size == previous.lastProfileByGroup.size) next = next.copy(lastProfileByGroup = prior)
    }
    return next
}

// A settings writer may already own the MCP gate while waiting for this mutex.
// Start listeners only after publishing the new (or restored) core and releasing the lock.
internal suspend inline fun Mutex.publishCoreSnapshot(
    generation: () -> Long,
    onNewGeneration: () -> Unit,
    publish: () -> Unit,
) {
    val before = generation()
    withLock { publish() }
    val after = generation()
    if (after > 0 && after != before) onNewGeneration()
}

internal data class EffectiveRuntimeFingerprint(
    val canonicalConfigSha256Hex: String,
    val serviceMode: ServiceMode,
    val tunMtu: Int,
    val tunInet4: String,
    val tunInet6: String,
    val tunIpv6Enabled: Boolean,
    val tunIpv6DnsOnly: Boolean,
    val allowBypassVpn: Boolean,
    val bypassLan: Boolean,
    val bypassLanCidrs: String,
    val bypassLanTailscale: Boolean,
    val appendHttpProxy: Boolean,
    val appendHttpProxyPort: Int,
    val perAppEnabled: Boolean,
    val perAppBypassMode: Boolean,
    val effectivePerAppPackages: Set<String>,
    val directIpv6: Boolean,
    val clashActive: Boolean,
    val clashHost: String,
    val clashPort: Int,
    val clashSecret: String,
    val clashPanelOrigin: String,
    val clashProfileNames: Map<String, String>,
    val nativeActive: Boolean,
    val nativePort: Int,
    val nativeSecret: String,
    val nativeDashboard: Boolean,
    val desiredSelections: Map<String, String>,
    val activeProfileId: Long,
    val policyGroupsEnabled: Boolean,
    val ruleSetSnapshotHashes: Map<String, String>,
) {
    /**
     * Returns true when every Android VpnService.Builder parameter is identical,
     * allowing an in-place core reload to keep the existing tunPfd open so Android
     * does not tear down tun0 or emit NETWORK_LOST to on-device apps/MCP clients.
     */
    fun matchesTunInterface(other: EffectiveRuntimeFingerprint): Boolean =
        serviceMode == ServiceMode.VPN &&
            other.serviceMode == ServiceMode.VPN &&
            tunMtu == other.tunMtu &&
            tunInet4 == other.tunInet4 &&
            tunInet6 == other.tunInet6 &&
            tunIpv6Enabled == other.tunIpv6Enabled &&
            tunIpv6DnsOnly == other.tunIpv6DnsOnly &&
            allowBypassVpn == other.allowBypassVpn &&
            bypassLan == other.bypassLan &&
            bypassLanCidrs == other.bypassLanCidrs &&
            bypassLanTailscale == other.bypassLanTailscale &&
            appendHttpProxy == other.appendHttpProxy &&
            appendHttpProxyPort == other.appendHttpProxyPort &&
            perAppEnabled == other.perAppEnabled &&
            perAppBypassMode == other.perAppBypassMode &&
            effectivePerAppPackages == other.effectivePerAppPackages
}

internal fun computeEffectiveRuntimeFingerprint(
    singBoxJson: String,
    ruleSetSnapshotDir: java.io.File?,
    ruleSetPaths: Map<String, String>,
    effectiveSettings: AppSettings,
    tunIpv6Enabled: Boolean,
    directIpv6: Boolean,
    validAllowedPackages: List<String>,
    controller: ExternalControllerSettings,
    assetsReady: Boolean,
    profileNames: Map<String, String>,
    desiredSelections: Map<String, String>,
    activeProfileId: Long,
): EffectiveRuntimeFingerprint {
    val normalizedJson = if (ruleSetSnapshotDir != null) {
        val rawDir = ruleSetSnapshotDir.absolutePath
        val jsonEscapedDir = JsonPrimitive(rawDir).toString().removeSurrounding("\"")
        singBoxJson
            .replace(jsonEscapedDir, "__RULESET_RUNTIME_DIR__")
            .replace(rawDir, "__RULESET_RUNTIME_DIR__")
    } else {
        singBoxJson
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val configHash = digest.digest(normalizedJson.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val ruleSetHashes = sortedMapOf<String, String>()
    for ((tag, path) in ruleSetPaths) {
        val file = java.io.File(path)
        val fileHash = runCatching {
            digest.reset()
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            "${file.extension.lowercase()}:${digest.digest().joinToString("") { "%02x".format(it) }}"
        }.getOrElse { "err:${file.name}:${file.length()}" }
        ruleSetHashes[tag] = fileHash
    }
    val isVpn = effectiveSettings.serviceMode == ServiceMode.VPN
    val tunV4 = if (isVpn) com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet4(effectiveSettings.tunInet4Address).let { "${it.hostAddress}/${it.prefixLen}:${it.dnsServer}" } else ""
    val tunV6 = if (isVpn && tunIpv6Enabled) com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet6(effectiveSettings.tunInet6Address).let { "${it.hostAddress}/${it.prefixLen}:${it.dnsServer}" } else ""
    val effectivePerApp = when {
        !isVpn || !effectiveSettings.perAppEnabled -> emptySet()
        effectiveSettings.perAppBypassMode -> effectiveSettings.perAppPackages
        else -> validAllowedPackages.toSet()
    }
    return EffectiveRuntimeFingerprint(
        canonicalConfigSha256Hex = configHash,
        serviceMode = effectiveSettings.serviceMode,
        tunMtu = if (isVpn) effectiveSettings.tunMtu.coerceIn(1280, 9000) else 0,
        tunInet4 = tunV4,
        tunInet6 = tunV6,
        tunIpv6Enabled = isVpn && tunIpv6Enabled,
        tunIpv6DnsOnly = isVpn && tunIpv6Enabled && effectiveSettings.ipv6Mode == Ipv6Mode.ONLY,
        allowBypassVpn = isVpn && effectiveSettings.allowBypassVpn,
        bypassLan = isVpn && effectiveSettings.bypassLan,
        bypassLanCidrs = if (isVpn && effectiveSettings.bypassLan) effectiveSettings.bypassLanCidrs.trim() else "",
        bypassLanTailscale = isVpn && effectiveSettings.bypassLan && effectiveSettings.tailscale.enabled,
        appendHttpProxy = isVpn && effectiveSettings.appendHttpProxy,
        appendHttpProxyPort = if (isVpn && effectiveSettings.appendHttpProxy) effectiveSettings.mixedPort else 0,
        perAppEnabled = isVpn && effectiveSettings.perAppEnabled,
        perAppBypassMode = isVpn && effectiveSettings.perAppEnabled && effectiveSettings.perAppBypassMode,
        effectivePerAppPackages = effectivePerApp,
        directIpv6 = directIpv6,
        clashActive = controller.enabled,
        clashHost = if (controller.enabled) controller.effectiveHost else "",
        clashPort = if (controller.enabled) controller.port else 0,
        clashSecret = if (controller.enabled) controller.secret else "",
        clashPanelOrigin = if (controller.enabled) {
            ExternalControllerSettings.canonicalPanelOrigin(controller.panelUrl).orEmpty()
        } else {
            ""
        },
        clashProfileNames = if (controller.enabled) profileNames else emptyMap(),
        nativeActive = controller.native.enabled,
        nativePort = if (controller.native.enabled) controller.native.port else 0,
        nativeSecret = if (controller.native.enabled) controller.native.secret else "",
        nativeDashboard = controller.native.enabled && controller.native.dashboard && assetsReady,
        desiredSelections = desiredSelections,
        activeProfileId = activeProfileId,
        policyGroupsEnabled = effectiveSettings.policyGroupsEnabled,
        ruleSetSnapshotHashes = ruleSetHashes,
    )
}

class HacBoxVpnService : VpnService(), AndroidPlatform {

    companion object {
        const val ACTION_START = "com.hacrubin.hacbox.ACTION_START"
        const val ACTION_STOP = "com.hacrubin.hacbox.ACTION_STOP"
        const val ACTION_RELOAD = "com.hacrubin.hacbox.ACTION_RELOAD"

        private const val CHANNEL_ID = "hacbox_vpn_channel"
        private const val NOTIFICATION_ID = 1001
        private const val FG_POLL_INTERVAL_MS = 1000L
        private const val FG_NOTIFICATION_MIN_INTERVAL_MS = 2500L
        private const val BG_SCREEN_ON_POLL_INTERVAL_MS = 2000L
        private const val BG_NOTIFICATION_MIN_INTERVAL_MS = 4000L
        private const val SCREEN_OFF_HEARTBEAT_MS = 60_000L
        private const val SCREEN_OFF_TRIM_DELAY_MS = 30_000L
        private const val TRAFFIC_DB_FLUSH_INTERVAL_MS = 60_000L
        private const val TRAFFIC_DB_FLUSH_BYTES = 1_048_576L
        private const val NETWORK_RECONCILE_INTERVAL_MS = 15_000L
        private const val STALL_CORROBORATION_TIMEOUT_MS = 2_500

        internal fun compressUtf8Gzip(text: String): ByteArray {
            val out = ByteArrayOutputStream((text.length / 4).coerceAtLeast(256))
            GZIPOutputStream(out).use { gz ->
                gz.write(text.toByteArray(Charsets.UTF_8))
            }
            return out.toByteArray()
        }

        internal fun decompressUtf8Gzip(compressed: ByteArray): String =
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gz ->
                gz.readBytes().toString(Charsets.UTF_8)
            }

        internal fun isGlobalUnicastIpv6(addr: InetAddress?): Boolean {
            if (addr !is Inet6Address) return false
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return false
            }
            val b = addr.address
            if (b.size != 16) return false
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            // Exclude Unique Local IPv6 (fc00::/7, including carrier IMS fc00:: and TUN fdfe::)
            if ((b0 and 0xFE) == 0xFC) return false
            // Exclude Teredo (2001::/32) and 6to4 (2002::/16) transition prefixes
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
            if (b0 == 0x20 && b1 == 0x02) return false
            // Exclude IPv4-mapped (::ffff:0:0/96)
            val isV4Mapped = (0..9).all { b[it].toInt() == 0 } &&
                (b[10].toInt() and 0xFF) == 0xFF &&
                (b[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) return false
            return true
        }

        internal fun hasGlobalIpv6Connectivity(lp: LinkProperties?): Boolean {
            if (lp == null) return false
            val hasGlobalAddr = lp.linkAddresses.any { isGlobalUnicastIpv6(it.address) }
            if (!hasGlobalAddr) return false
            // Do not require hasGateway(): cellular point-to-point IPv6 links advertise `::/0 -> :: ccmni*`.
            return lp.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address }
        }

        // Aligned with FlClash defaultBypassDomain so Android System WebView (JD / Zhihu / LAN)
        // never breaks when user opts into `appendHttpProxy`.
        private val DEFAULT_HTTP_PROXY_BYPASS_DOMAINS: List<String> = listOf(
            "*jd.com",
            "*360buyimg.com",
            "*zhihu.com",
            "*zhimg.com",
            "100ime-iat-api.xfyun.cn",
            "localhost",
            "*.local",
            "127.*",
            "10.*",
            "172.16.*",
            "172.17.*",
            "172.18.*",
            "172.19.*",
            "172.20.*",
            "172.21.*",
            "172.22.*",
            "172.23.*",
            "172.24.*",
            "172.25.*",
            "172.26.*",
            "172.27.*",
            "172.28.*",
            "172.29.*",
            "172.30.*",
            "172.31.*",
            "192.168.*",
        )

        @Volatile
        private var activeInstance: HacBoxVpnService? = null

        suspend fun notifyTailscaleLoggedOut() {
            activeInstance?.syncTailscaleLogoutOnLastGood()
        }

        suspend fun notifyTailscaleExitNodeChanged(exitNodeValue: String) {
            activeInstance?.syncTailscaleExitNodeOnLastGood(exitNodeValue)
        }

        /**
         * Updates or strips sensitive/mutable Tailscale fields (`auth_key`, `exit_node`) from a cached
         * sing-box runtime JSON snapshot so a later rollback can never resurrect cleared credentials
         * or a stale exit node. Returns `null` if the JSON cannot be safely parsed.
         */
        internal fun sanitizeTailscaleSingBoxJson(
            rawJson: String,
            stripAuthKey: Boolean,
            replaceExitNode: String? = null,
        ): String? = runCatching {
            val root = Json.parseToJsonElement(rawJson).jsonObject
            val endpoints = root["endpoints"] as? JsonArray ?: return@runCatching rawJson
            var changed = false
            val updatedEndpoints = endpoints.map { el ->
                val obj = el as? JsonObject ?: return@map el
                val type = (obj["type"] as? JsonPrimitive)?.content
                if (type != "tailscale") return@map el
                val map = obj.toMutableMap()
                if (stripAuthKey && map.remove("auth_key") != null) {
                    changed = true
                }
                if (replaceExitNode != null) {
                    val trimmed = replaceExitNode.trim()
                    if (trimmed.isEmpty()) {
                        if (map.remove("exit_node") != null) changed = true
                    } else {
                        val prev = (map["exit_node"] as? JsonPrimitive)?.content
                        if (prev != trimmed) {
                            map["exit_node"] = JsonPrimitive(trimmed)
                            changed = true
                        }
                    }
                }
                JsonObject(map)
            }
            if (!changed) return@runCatching rawJson
            val updatedRoot = root.toMutableMap()
            updatedRoot["endpoints"] = JsonArray(updatedEndpoints)
            Json.encodeToString(JsonObject.serializer(), JsonObject(updatedRoot))
        }.getOrNull()

        fun startService(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, HacBoxVpnService::class.java).apply {
                this.action = action
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, HacBoxVpnService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }.onFailure { context.stopService(intent) }
        }

        /**
         * Restores foreground service promotion if an OEM ROM (e.g. ColorOS / Android 17)
         * stripped `FLAG_FOREGROUND_SERVICE` while MainActivity was in the foreground.
         * Called synchronously from MainActivity.onPause() before returning to the launcher.
         */
        fun ensureForegroundOnActivityPause() {
            activeInstance?.ensureForegroundIfDemoted()
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val networkEventDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val networkCallbackGeneration = AtomicLong(0L)
    private val networkStateLock = Any()
    private val networkStateMachine = UnderlyingNetworkStateMachine()
    private val dataStallDetector = UnderlyingDataStallDetector()
    private val coreOpMutex = Mutex()
    private var startJob: Job? = null
    private val reloads = SupervisorJob(serviceScope.coroutineContext[Job])
    @Volatile private var bootstrapping = false
    private val monitorWakeSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null
    private var monitorJob: Job? = null
    private val isCoreDevicePaused = AtomicBoolean(false)
    @Volatile
    private var networkMonitoringActive: Boolean = false
    private var screenOffTrimJob: Job? = null
    private var physicalNetworkMonitor: PhysicalNetworkMonitor? = null
    private var powerReceiver: BroadcastReceiver? = null
    private var cachedConnectivityManager: ConnectivityManager? = null
    private var cachedNotificationManager: NotificationManager? = null
    private var cachedPowerManager: PowerManager? = null
    private var cachedOpenPendingIntent: PendingIntent? = null
    private var cachedStopPendingIntent: PendingIntent? = null
    private data class LastGoodRuntime(
        val singBoxJsonGzip: ByteArray,
        val runtimeFingerprint: EffectiveRuntimeFingerprint? = null,
        val profileNames: Map<String, String>,
        val activeController: ExternalControllerSettings,
        val assetsReady: Boolean,
        val desiredSelections: Map<String, String>,
        val activeProfileId: Long,
        val probeIdentities: Map<Long, ByteArray>,
        val sessionTitle: String,
        val serviceMode: ServiceMode,
        val tunIpv6Enabled: Boolean,
        val directIpv6: Boolean,
        val validAllowedPackages: List<String>,
        val settings: AppSettings,
        val settingsRevision: Long,
        val tailscaleAuthEpoch: Long = 0L,
        val tailscaleExitEpoch: Long = 0L,
    ) {
        fun decompressSingBoxJson(): String = decompressUtf8Gzip(singBoxJsonGzip)
    }

    @Volatile
    private var lastGoodRuntime: LastGoodRuntime? = null
    private var activeRuleFiles: java.io.File? = null
    private var candidateRuleFiles: java.io.File? = null
    @Volatile
    private var isScreenInteractive: Boolean = true
    @Volatile
    private var activeUnderlyingNetwork: Network? = null
    @Volatile
    private var lastUnderlyingIpv6: Boolean = true
    @Volatile
    private var activeCoreIpv6Mode: Ipv6Mode = Ipv6Mode.ENABLE
    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val foregroundEligible = AtomicBoolean(false)
    @Volatile private var activeNotificationTitle: String = "HacBox"
    @Volatile private var lastNotifProxyLineCached: String = ""
    @Volatile private var lastNotifDirectLineCached: String = ""
    @Volatile private var lastNotifTotalSubCached: String = ""
    private var cachedProxyLabel: String = "Proxy"
    private var cachedDirectLabel: String = "Direct"
    private var cachedDisconnectLabel: String = "Disconnect"

    private val app: HacBoxApp
        get() = application as HacBoxApp

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        cachedConnectivityManager = getSystemService(ConnectivityManager::class.java)
        cachedNotificationManager = getSystemService(NotificationManager::class.java)
        cachedPowerManager = getSystemService(PowerManager::class.java)
        isScreenInteractive = cachedPowerManager?.isInteractive != false
        cachedOpenPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        cachedStopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HacBoxVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        createNotificationChannel()
        registerPowerReceiver()
        app.coreController.setMonitorWakeCallback {
            monitorWakeSignal.trySend(Unit)
            if (app.coreController.isAppForeground()) {
                syncPowerStateFromManager("app-foreground")
                scheduleUnderlyingNetworkReconcile("app-foreground")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                foregroundEligible.set(false)
                startJob?.cancel()
                reloads.cancelChildren()
                serviceScope.launch {
                    stopCoreAndSelf()
                }
            }
            ACTION_RELOAD -> {
                val reloadTitle = if (CoreBridge.isRunning() && lastGoodRuntime != null) {
                    activeNotificationTitle
                } else {
                    "Starting sing-box…"
                }
                foregroundEligible.set(true)
                promoteToForeground(reloadTitle)
                serviceScope.launch(reloads) {
                    try {
                        startOrReloadCore(isReloadOnly = true)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        app.coreController.onServiceError("VPN reload failed: ${t.message ?: t.javaClass.simpleName}")
                        if (!CoreBridge.isRunning()) {
                            stopCoreAndSelf()
                        }
                    }
                }
            }
            ACTION_START, null -> {
                foregroundEligible.set(true)
                promoteToForeground("Starting sing-box…")
                if (startJob?.isActive == true) return START_STICKY
                startJob = serviceScope.launch {
                    try {
                        startOrReloadCore(isReloadOnly = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        app.coreController.onServiceError("VPN start failed: ${t.message ?: t.javaClass.simpleName}")
                        stopCoreAndSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        foregroundEligible.set(false)
        startJob?.cancel()
        reloads.cancelChildren()
        serviceScope.launch {
            stopCoreAndSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        foregroundEligible.set(false)
        val wasActive = activeInstance === this
        if (wasActive) activeInstance = null
        serviceScope.cancel()
        app.coreController.setMonitorWakeCallback(null)
        unregisterPowerReceiver()
        unregisterNetworkCallback()
        screenOffTrimJob?.cancel()
        screenOffTrimJob = null
        monitorJob?.cancel()
        CoreBridge.setScreenInteractive(true)
        if (wasActive) {
            runCatching { CoreBridge.stop() }
            CoreBridge.setPlatform(null)
        }
        runCatching { tunPfd?.close() }
        tunPfd = null
        uidPackageCache.clear()
        app.coreController.onServiceStopped()
        super.onDestroy()
    }

    private fun scheduleScreenOffGraceJob() {
        if (screenOffTrimJob?.isActive == true) return
        screenOffTrimJob = serviceScope.launch {
            delay(SCREEN_OFF_TRIM_DELAY_MS)
            val stillScreenOff = cachedPowerManager?.isInteractive == false
            if (stillScreenOff && CoreBridge.isRunning()) {
                CoreBridge.setScreenInteractive(false)
                CoreBridge.trimMemory()
            }
        }
    }

    private fun registerPowerReceiver() {
        unregisterPowerReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenInteractive = false
                        monitorWakeSignal.trySend(Unit)
                        screenOffTrimJob?.cancel()
                        screenOffTrimJob = null
                        scheduleScreenOffGraceJob()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenInteractive = true
                        screenOffTrimJob?.cancel()
                        screenOffTrimJob = null
                        CoreBridge.setScreenInteractive(true)
                        monitorWakeSignal.trySend(Unit)
                        syncPowerStateFromManager("screen-on")
                        scheduleUnderlyingNetworkReconcile("screen-on")
                    }
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                        syncPowerStateFromManager("idle-broadcast", force = true)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            powerReceiver = receiver
        }
    }

    private fun unregisterPowerReceiver() {
        screenOffTrimJob?.cancel()
        screenOffTrimJob = null
        val receiver = powerReceiver ?: return
        runCatching { unregisterReceiver(receiver) }
        powerReceiver = null
    }

    /**
     * OEM ROMs (ColorOS, MIUI/HyperOS, EMUI/HarmonyOS, etc.) may defer or skip
     * `ACTION_DEVICE_IDLE_MODE_CHANGED` broadcasts when exiting Doze. Poll `PowerManager`
     * directly so sing-box is never stranded in `DevicePause()` after wake.
     */
    private fun syncPowerStateFromManager(reason: String, force: Boolean = false) {
        val pm = cachedPowerManager ?: return
        if (!force && isScreenInteractive && !isCoreDevicePaused.get()) return
        val gen = networkCallbackGeneration.get()
        // Serialize pause/wake with handoffs. Read the current state when this
        // event runs so a delayed idle broadcast cannot pause an awake device.
        serviceScope.launch(networkEventDispatcher) {
            if (!networkMonitoringActive || networkCallbackGeneration.get() != gen || !CoreBridge.isRunning()) return@launch
            val idle = runCatching { pm.isDeviceIdleMode }.getOrNull() ?: return@launch
            if (isCoreDevicePaused.getAndSet(idle) == idle) return@launch
            if (idle) {
                CoreBridge.devicePause()
            } else {
                CoreBridge.deviceWake()
                CoreBridge.appendLog(4, "[Power] Resumed from Doze via $reason")
                monitorWakeSignal.trySend(Unit)
                scheduleUnderlyingNetworkReconcile("$reason-doze-wake")
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val uiHidden = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
            serviceScope.launch {
                if (uiHidden) {
                    uidPackageCache.clear()
                }
                app.requestCoreTrimMemory()
            }
        }
    }

    private fun syncDefaultInterfaceToCore(
        cm: ConnectivityManager?,
        network: Network?,
        knownLinkProperties: LinkProperties? = null,
    ) {
        if (network == null) {
            CoreBridge.setDefaultInterface("", 0, 0, "")
            return
        }
        val lp = knownLinkProperties ?: runCatching { cm?.getLinkProperties(network) }.getOrNull()
        val ifName = lp?.interfaceName?.trim().orEmpty()
        if (ifName.isEmpty()) {
            return
        }
        val netIf = runCatching { NetworkInterface.getByName(ifName) }.getOrNull()
        val idx = runCatching { Os.if_nametoindex(ifName) }.getOrDefault(0).takeIf { it > 0 }
            ?: netIf?.index?.takeIf { it > 0 }
            ?: 1
        val lpMtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) lp?.mtu ?: 0 else 0
        val mtu = lpMtu.takeIf { it > 0 }
            ?: runCatching { netIf?.mtu ?: 0 }.getOrDefault(0).takeIf { it > 0 }
            ?: 1500
        val prefixes = LinkedHashSet<String>()
        lp?.linkAddresses?.forEach { la ->
            val addr = la.address ?: return@forEach
            if (addr.isLoopbackAddress || addr.isAnyLocalAddress) return@forEach
            val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
            if (host.isNotEmpty() && la.prefixLength > 0) {
                prefixes.add("$host/${la.prefixLength}")
            }
        }
        if (prefixes.isEmpty()) {
            runCatching { netIf?.interfaceAddresses }.getOrNull()?.forEach { ia ->
                val addr = ia.address ?: return@forEach
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress) return@forEach
                val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                val prefixLen = ia.networkPrefixLength.toInt()
                if (host.isNotEmpty() && prefixLen > 0) {
                    prefixes.add("$host/$prefixLen")
                }
            }
        }
        CoreBridge.setDefaultInterface(ifName, idx, mtu, prefixes.joinToString(","))
    }

    private fun extractPhysicalDnsServers(lp: LinkProperties?, allowIpv6: Boolean = lastUnderlyingIpv6): List<String> {
        val raw = lp?.dnsServers ?: return emptyList()
        return filterPhysicalDnsServers(
            addresses = raw,
            allowIpv6 = allowIpv6,
            preferIpv4First = activeCoreIpv6Mode != Ipv6Mode.PREFER && activeCoreIpv6Mode != Ipv6Mode.ONLY,
        )
    }

    private fun buildUnderlyingSnapshot(
        cm: ConnectivityManager?,
        network: Network,
        knownLinkProperties: LinkProperties? = null,
        allowIpv6: Boolean = lastUnderlyingIpv6,
        knownCapabilities: NetworkCapabilities? = null,
    ): Pair<UnderlyingNetworkSnapshot, LinkProperties?> {
        val lp = knownLinkProperties ?: runCatching { cm?.getLinkProperties(network) }.getOrNull()
        val ifName = lp?.interfaceName?.trim().orEmpty()
        val dnsServers = if (lp != null) extractPhysicalDnsServers(lp, allowIpv6) else emptyList()
        val (ipv4Addresses, globalIpv6Addresses) = extractUsablePhysicalAddresses(
            addresses = lp?.linkAddresses?.mapNotNull { it.address }.orEmpty(),
            isGlobalIpv6 = ::isGlobalUnicastIpv6,
        )
        return UnderlyingNetworkSnapshot(
            handle = network.networkHandle,
            interfaceName = ifName,
            dnsServers = dnsServers,
            hasLinkProperties = lp != null,
            ipv4Addresses = ipv4Addresses,
            globalIpv6Addresses = globalIpv6Addresses,
            cellularSuspended = PhysicalNetworkMonitor.cellularSuspended(
                knownCapabilities ?: runCatching { cm?.getNetworkCapabilities(network) }.getOrNull(),
            ),
        ) to lp
    }

    private data class RuleSetBootstrap(
        val json: String,
        val port: Int,
        val profileId: Long,
        val entries: List<CustomRuleSetEntity>,
        val source: RuleSetSource,
    )

    private suspend fun startOrReloadCore(isReloadOnly: Boolean = false) {
        var plan: RuleSetBootstrap? = null
        coreOpMutex.withLock {
            if (isReloadOnly && bootstrapping) return
            val canBootstrap = !isReloadOnly && !CoreBridge.isRunning()
            publishConfiguration(isReloadOnly, if (canBootstrap) ({ plan = it }) else null)
            bootstrapping = plan != null
            if (bootstrapping) app.coreController.onServiceStarting()
        }
        val pending = plan ?: return
        // A rule-set writer may itself be waiting for a reload. Release both
        // runtime and configuration locks before entering its publish queue.
        try {
            withTimeoutOrNull(45_000L) {
                app.cloudSync.refreshLocalRuleSets(
                    pending.entries, pending.source, awaitReload = false, allowPartial = true,
                    withDownloadProxy = { download ->
                        coreOpMutex.withLock {
                            currentCoroutineContext().ensureActive()
                            CoreBridge.start(
                                pending.json, -1, this@HacBoxVpnService, ExternalControllerSettings(),
                                pending.profileId, emptyMap(),
                            ).getOrThrow()
                            try {
                                download(pending.port)
                            } finally {
                                CoreBridge.stop().getOrThrow()
                            }
                        }
                    },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreBridge.appendLog(3, "Rule-set bootstrap failed (${e.javaClass.simpleName})")
        } finally {
            bootstrapping = false
        }
        currentCoroutineContext().ensureActive()
        // Re-read the selection, settings and file snapshot. Never reuse the
        // pre-download configuration or recursively retry a missing dependency.
        coreOpMutex.withLock { publishConfiguration(isReloadOnly = false, scheduleBootstrap = null) }
    }

    private suspend fun publishConfiguration(
        isReloadOnly: Boolean,
        scheduleBootstrap: ((RuleSetBootstrap) -> Unit)?,
    ) {
        val controller = app.coreController
        val repo = app.repository
        if (isReloadOnly) {
            val st = controller.coreState.value
            if (st == CoreState.STOPPING || (st == CoreState.STOPPED && !CoreBridge.isRunning())) {
                stopCoreAndSelfLocked()
                return
            }
        }
        // Ensure any cold-start crash recovery of rule-set journals / pending sync settings
        // completes before VPN reads settings or rule-set files (P1-02 / T17).
        app.awaitStartupRecovery()
        repo.configurationMutex.publishCoreSnapshot(
            generation = CoreBridge::getCoreInstanceGen,
            onNewGeneration = { RemoteMcp.started(app) },
        ) {
            try {
                app.cloudSync.recoverUnderConfigurationLock()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                controller.onServiceError(e.message ?: "Cloud sync recovery failed")
                if (!CoreBridge.isRunning()) stopCoreAndSelfLocked()
                return
            }
            try {
                startWithRecoveredConfiguration(isReloadOnly, scheduleBootstrap)
            } finally {
                RuleSetManager.releaseRuntimeFiles(candidateRuleFiles)
                candidateRuleFiles = null
            }
        }
    }

    private suspend fun startWithRecoveredConfiguration(
        isReloadOnly: Boolean,
        scheduleBootstrap: ((RuleSetBootstrap) -> Unit)?,
    ) {
        val controller = app.coreController
        val repo = app.repository
        // Capture settingsCommitSeq BEFORE reading DataStore so settingsRevision >= targetRev
        // establishes a strict happens-before guarantee that settings reflects that commit.
        // Build and validate the full candidate config BEFORE stopping the live core so any
        // config compilation, missing rule-set, or override error preserves the running tunnel.
        val observedSettingsRev = controller.currentSettingsRevision()
        val observedTailscaleAuthEpoch = controller.currentTailscaleAuthEpoch()
        val observedTailscaleExitEpoch = controller.currentTailscaleExitEpoch()
        val trafficEpoch = repo.currentTrafficRemapEpoch()
        val template = controller.pendingPolicyTemplate.forRevision(observedSettingsRev)
        val storedSettings = repo.settings.current()
        val settings = if (template == null) storedSettings else storedSettings.copy(policyGroupsEnabled = true)
        val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
        val profile = if (isDirectMode) null else repo.getProfile(settings.selectedProfileId)
        if (!isDirectMode && profile == null) {
            handlePreStopFailureLocked(
                isReloadOnly = isReloadOnly,
                attemptedSettings = settings,
                observedSettingsRev = observedSettingsRev,
                failureMessage = "No proxy node selected. Please select or add a node first.",
            )
            return
        }

        val strings = resolveStrings(settings.language)
        val sessionTitle = if (isDirectMode) strings.modeDirect else profile!!.name
        val activeProfileId = if (isDirectMode) -1L else profile!!.id
        val config = if (isDirectMode) ProxyConfig() else repo.decodeConfig(profile!!)
        val resolvedActiveGroupId = profile?.groupId?.takeIf { it > 0L }
            ?: settings.selectedGroupId.takeIf { it > 0L }
            ?: repo.getAllGroups().firstOrNull()?.id
            ?: 0L
        val policyMode = settings.policyGroupsEnabled
        val (baseRules, defaultFinalOutbound) = repo.effectiveRoutingForGroup(
            subGroupId = resolvedActiveGroupId,
            policyMode = policyMode,
            globalProfileId = settings.activeRoutingProfileId,
        )
        val rules = template?.let { baseRules.map(it::bindRule) } ?: baseRules
        val hasPackageRules = rules.any { SingBoxConfigBuilder.splitTokens(it.packages).isNotEmpty() }
        val overrideRuleSets = CoreBridge.overrideRuleSets(settings)
        val requestedTags = rules.flatMap { SingBoxConfigBuilder.splitTokens(it.ruleSets) } + overrideRuleSets
        val ruleSetPaths = try {
            RuleSetManager.fileMutex.withLock {
                val paths = RuleSetManager.resolveRuleSetPaths(this, requestedTags, repo.getAllCustomRuleSets())
                RuleSetManager.pinRuntimeFiles(RuleSetManager.rulesetDir(this), paths, activeRuleFiles)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handlePreStopFailureLocked(isReloadOnly, settings, observedSettingsRev, e.message ?: "Rule-set snapshot failed")
            return
        }
        candidateRuleFiles = ruleSetPaths.values.firstOrNull()?.let { java.io.File(it).parentFile }

        // In "Proxy Selected Only" (allowlist) mode with 0 valid installed apps selected,
        // skip creating TUN altogether so zero apps (including Douyin/WeChat) are hijacked
        // and HacBox's own networking / OEM acceleration remain completely unaffected.
        val validAllowedPackages = if (settings.perAppEnabled && !settings.perAppBypassMode) {
            settings.perAppPackages.filter { pkg ->
                pkg != packageName && runCatching { packageManager.getPackageUid(pkg, 0) }.isSuccess
            }
        } else {
            emptyList()
        }
        val emptyAllowlistMode = settings.serviceMode == ServiceMode.VPN &&
            settings.perAppEnabled &&
            !settings.perAppBypassMode &&
            validAllowedPackages.isEmpty()
        val effectiveSettings = if (emptyAllowlistMode) {
            settings.copy(serviceMode = ServiceMode.PROXY_ONLY)
        } else {
            settings
        }
        val policyGroups = if (policyMode) {
            val (existing, isSubOwned) = repo.effectivePolicyGroupsForSub(resolvedActiveGroupId)
            val groups = if (isSubOwned) existing else template?.groups ?: existing
            CoreBridge.applyPolicyGroupOverrides(groups, effectiveSettings.overrideJson)
        } else if (!isDirectMode && (config.protocol == com.hacrubin.hacbox.data.model.ProxyProtocol.CHAIN || config.detourRef.isNotBlank())) {
            // Keep PolicyGroupsEnabled=false while supplying scoped groups for explicit pg:<tag> detours.
            repo.effectivePolicyGroupsForSub(resolvedActiveGroupId).first
        } else {
            emptyList()
        }
        val usePolicyGroups = !isDirectMode && policyMode && policyGroups.isNotEmpty()
        val targets = routingTargets(rules, defaultFinalOutbound, settings.outboundMode, if (policyMode) settings.overrideJson else "")
        val hasCustomRuleTargets = targets.any { it.isTopologyTarget() }
        val smart = if (isDirectMode) null else settings.smartMode.forGroup(resolvedActiveGroupId, policyMode)
        val needsTopologyCompiler = !isDirectMode && (
            smart != null || usePolicyGroups ||
                config.protocol == com.hacrubin.hacbox.data.model.ProxyProtocol.CHAIN ||
                config.detourRef.isNotBlank() ||
                hasCustomRuleTargets
            )

        val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java)
        val initialUnderlyingNet = resolvePhysicalInternetNetwork(cm)
        val initialLinkProperties = initialUnderlyingNet?.let {
            runCatching { cm?.getLinkProperties(it) }.getOrNull()
        }
        val underlyingIpv6Available = probeUnderlyingIpv6(cm, initialUnderlyingNet, initialLinkProperties)
        // Keep TUN dual-stack for the entire session in ENABLE/PREFER/ONLY modes (only DISABLE omits
        // TUN IPv6) and gate direct/physical AAAA+HTTPS+SVCB dynamically in libcore via
        // CoreBridge.setDirectIpv6Enabled() so Wi-Fi <-> 5G transitions never tear down TUN,
        // never reconnect the VPN, and never reset the session timer.
        val configUnderlyingIpv6 = effectiveSettings.ipv6Mode != Ipv6Mode.DISABLE
        val tunIpv6Enabled = SingBoxConfigBuilder.effectiveTunIpv6Enabled(
            effectiveSettings.ipv6Mode,
            configUnderlyingIpv6,
            effectiveSettings.tunIpv6Enabled,
        )
        val initialDirectIpv6 = SingBoxConfigBuilder.effectiveDirectIpv6Enabled(
            effectiveSettings.ipv6Mode,
            underlyingIpv6Available,
        )

        val profileNames = mutableMapOf<String, String>()
        var compiledProfileIds: Collection<Long> = emptyList()
        val probeDigest = java.security.MessageDigest.getInstance("SHA-256")
        val probeIdentities = mutableMapOf<Long, ByteArray>()
        if (!needsTopologyCompiler && profile != null) probeIdentities[profile.id] = profile.probeIdentity(probeDigest)
        if (effectiveSettings.externalController.enabled && !usePolicyGroups && profile != null) {
            profileNames["proxy"] = profile.name
        }
        var desiredSelections: Map<String, String> = emptyMap()
        var primaryTag = "proxy"
        var compiledTopology: com.hacrubin.hacbox.data.model.TopologyCompileResultDto? = null
        suspend fun buildBaseConfig(paths: Map<String, String>): String = if (needsTopologyCompiler) {
            val compiled = compiledTopology ?: run {
                val allProfiles = repo.topologyProfiles { row ->
                    probeIdentities[row.id] = row.probeIdentity(probeDigest)
                }
                val existingGroups = repo.allEffectivePolicyGroups()
                val allPolicyGroups = template?.allGroups(existingGroups) ?: existingGroups
                val compiledRes = CoreBridge.compileTopology(
                    com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                        activeProfileId = activeProfileId,
                        activeGroupId = resolvedActiveGroupId,
                        profiles = allProfiles,
                        policyGroups = policyGroups,
                        allPolicyGroups = allPolicyGroups,
                        policyGroupsEnabled = usePolicyGroups,
                        smart = smart,
                        ruleOutbounds = targets,
                        serverDomainStrategy = effectiveSettings.serverDomainStrategy.singBoxValue,
                        defaultUrlTestUrl = effectiveSettings.urlTestUrl,
                        outboundMode = effectiveSettings.outboundMode.name,
                    ),
                )
                if (compiledRes.isFailure) {
                    throw compiledRes.exceptionOrNull() ?: IllegalStateException("Topology compile failed")
                }
                val c = compiledRes.getOrThrow()
                compiledProfileIds = c.tagToProfileId.values
                val compiledSet = HashSet<Long>(compiledProfileIds.size + 1).apply {
                    addAll(compiledProfileIds)
                    if (activeProfileId > 0L) add(activeProfileId)
                }
                probeIdentities.keys.retainAll(compiledSet)
                val byId = allProfiles.associateBy { it.id }
                c.tagToProfileId.forEach { (tag, id) ->
                    byId[id]?.let { profileNames[tag] = it.name }
                }
                desiredSelections = c.desiredSelections
                primaryTag = c.primaryTag.ifBlank { "proxy" }
                c.warnings.forEach { w -> CoreBridge.appendLog(3, "topology warning: $w") }
                compiledTopology = c
                c
            }
            SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
                compiled,
                effectiveSettings,
                rules,
                paths,
                underlyingIpv6Available = configUnderlyingIpv6,
                defaultFinalOutbound = defaultFinalOutbound,
                overrideRuleSets = overrideRuleSets,
            )
        } else {
            SingBoxConfigBuilder.buildRuntimeConfig(
                config,
                effectiveSettings,
                rules,
                paths,
                underlyingIpv6Available = configUnderlyingIpv6,
                defaultFinalOutbound = defaultFinalOutbound,
                overrideRuleSets = overrideRuleSets,
            )
        }

        val baseSingBoxJson = try {
            val json = buildBaseConfig(ruleSetPaths)
            checkOverrideRuleSets(overrideRuleSets, ruleSetPaths.keys)
            json
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (scheduleBootstrap != null && e is MissingRuleSetsException &&
                effectiveSettings.outboundMode == OutboundMode.RULE &&
                config.protocol != com.hacrubin.hacbox.data.model.ProxyProtocol.CUSTOM
            ) {
                val required = (rules.filter { it.enabled }.flatMap { SingBoxConfigBuilder.splitTokens(it.ruleSets) } +
                    overrideRuleSets).mapTo(hashSetOf()) { it.trim().lowercase() }
                val pending = repo.getAllCustomRuleSets().filter { entry ->
                    entry.tag.lowercase() in required && entry.lastUpdatedMs == 0L &&
                        !RuleSetManager.isBundledTag(entry.tag) && entry.tag !in ruleSetPaths
                }
                if (pending.isNotEmpty()) {
                    val bootstrapPort = java.net.ServerSocket(0).use { it.localPort }
                    val tempSettings = effectiveSettings.copy(
                        serviceMode = ServiceMode.PROXY_ONLY,
                        outboundMode = OutboundMode.GLOBAL,
                        mixedPort = bootstrapPort,
                        allowLan = false,
                        externalController = ExternalControllerSettings(),
                        overrideJson = "",
                        policyGroupsEnabled = false,
                        perAppEnabled = false,
                        tailscale = effectiveSettings.tailscale.copy(enabled = false),
                    )
                    // Compile the selected node and its required chain only.
                    // The normal GLOBAL selector can default to DIRECT.
                    val tempJson = if (needsTopologyCompiler) {
                        val bootstrapTopology = CoreBridge.compileTopology(
                            com.hacrubin.hacbox.data.model.TopologyCompileRequestDto(
                                activeProfileId = activeProfileId,
                                activeGroupId = resolvedActiveGroupId,
                                profiles = repo.topologyProfiles(),
                                smart = smart,
                                policyGroups = repo.effectivePolicyGroupsForSub(resolvedActiveGroupId).first,
                                allPolicyGroups = repo.allEffectivePolicyGroups(),
                                serverDomainStrategy = tempSettings.serverDomainStrategy.singBoxValue,
                                defaultUrlTestUrl = tempSettings.urlTestUrl,
                                outboundMode = OutboundMode.GLOBAL.name,
                            ),
                        ).getOrThrow()
                        SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
                            bootstrapTopology,
                            tempSettings,
                            emptyList(),
                            emptyMap(),
                            underlyingIpv6Available = configUnderlyingIpv6,
                            defaultFinalOutbound = defaultFinalOutbound,
                        )
                    } else {
                        SingBoxConfigBuilder.buildRuntimeConfig(
                            config,
                            tempSettings,
                            emptyList(),
                            emptyMap(),
                            underlyingIpv6Available = configUnderlyingIpv6,
                            defaultFinalOutbound = defaultFinalOutbound,
                        )
                    }
                    scheduleBootstrap(RuleSetBootstrap(tempJson, bootstrapPort, activeProfileId, pending, effectiveSettings.ruleSetSource))
                    return
                }
            }
            handlePreStopFailureLocked(
                isReloadOnly, effectiveSettings, observedSettingsRev,
                "Config build failed: ${e.message ?: "Config build error"}",
            )
            return
        }

        val singBoxJson = if (policyMode) {
            val activeGroupEntity = if (resolvedActiveGroupId > 0L) repo.getGroup(resolvedActiveGroupId) else null
            val subHostsJson = if (activeGroupEntity?.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
                activeGroupEntity?.hostsJson.orEmpty()
            } else {
                ""
            }
            val overrideRes = CoreBridge.applyConfigOverride(
                configJson = baseSingBoxJson,
                overrideJson = effectiveSettings.overrideJson,
                subHostsJson = subHostsJson,
                primaryTag = primaryTag,
                mode = effectiveSettings.outboundMode.name,
                allowMissingNodeTargets = true,
            )
            if (overrideRes.isFailure) {
                val msg = overrideRes.exceptionOrNull()?.message ?: "Override apply error"
                handlePreStopFailureLocked(
                    isReloadOnly = isReloadOnly,
                    attemptedSettings = effectiveSettings,
                    observedSettingsRev = observedSettingsRev,
                    failureMessage = "Config override failed: $msg",
                )
                return
            }
            overrideRes.getOrThrow()
        } else {
            baseSingBoxJson
        }

        // On live reloads, validate candidate JSON before tearing down the active tunnel.
        // On cold start (core already stopped), CoreBridge.start() performs the same validation
        // directly, avoiding double box.New() compilation of large Smart/rule-set configs.
        if (isReloadOnly || CoreBridge.isRunning()) {
            val checkRes = CoreBridge.checkConfig(singBoxJson)
            if (checkRes.isFailure) {
                val msg = checkRes.exceptionOrNull()?.message ?: "Config validation error"
                handlePreStopFailureLocked(
                    isReloadOnly = isReloadOnly,
                    attemptedSettings = effectiveSettings,
                    observedSettingsRev = observedSettingsRev,
                    failureMessage = "Config validation failed: $msg",
                )
                return
            }
        }

        val safeController = effectiveSettings.externalController.withoutConflictingPort(effectiveSettings.mixedPort)
        val requestedDash = safeController.native.enabled && safeController.native.dashboard
        val assetsReady = if (requestedDash) SingBoxDashboardAssets.ensureInstalled(this) else false
        val initialController = if (requestedDash && !assetsReady) {
            CoreBridge.appendLog(3, "sing-box dashboard assets missing or incomplete; disabling built-in dashboard for this session")
            safeController.copy(native = safeController.native.copy(dashboard = false))
        } else {
            safeController
        }

        val candidateFingerprint = computeEffectiveRuntimeFingerprint(
            singBoxJson = singBoxJson,
            ruleSetSnapshotDir = candidateRuleFiles,
            ruleSetPaths = ruleSetPaths,
            effectiveSettings = effectiveSettings,
            tunIpv6Enabled = tunIpv6Enabled,
            directIpv6 = initialDirectIpv6,
            validAllowedPackages = validAllowedPackages,
            controller = initialController,
            assetsReady = assetsReady,
            profileNames = profileNames,
            desiredSelections = desiredSelections,
            activeProfileId = activeProfileId,
        )

        val prevGood = lastGoodRuntime
        val tunIntact = effectiveSettings.serviceMode != ServiceMode.VPN || tunPfd != null
        if (isReloadOnly && template == null && CoreBridge.isRunning() && tunIntact &&
            prevGood != null && prevGood.runtimeFingerprint == candidateFingerprint
        ) {
            // Effective runtime config, TUN parameters, active controller, and rule-set bytes are
            // identical to the running instance: skip stop/TUN-teardown/restart so live sessions stay up.
            cachedProxyLabel = strings.outboundProxyLabel
            cachedDirectLabel = strings.outboundDirectLabel
            cachedDisconnectLabel = strings.dashboardActionDisconnect
            activeCoreIpv6Mode = effectiveSettings.ipv6Mode
            CoreBridge.setEagerConnectionOwnerLookup(hasPackageRules)
            val updatedController = prevGood.activeController.copy(panelUrl = initialController.panelUrl)
            val appliedClashOrigin = if (updatedController.enabled) {
                ExternalControllerSettings.canonicalPanelOrigin(updatedController.panelUrl).orEmpty()
            } else {
                ""
            }
            val nativeDashLive = updatedController.native.enabled && updatedController.native.dashboard && prevGood.assetsReady
            if (profileNames != prevGood.profileNames) CoreBridge.updateProfileNames(profileNames)
            lastGoodRuntime = prevGood.copy(
                profileNames = profileNames,
                activeController = updatedController,
                probeIdentities = probeIdentities,
                sessionTitle = sessionTitle,
                settings = effectiveSettings,
                settingsRevision = observedSettingsRev,
                tailscaleAuthEpoch = observedTailscaleAuthEpoch,
                tailscaleExitEpoch = observedTailscaleExitEpoch,
            )
            val activeCtrlStatus = ActiveControllerStatus(
                clashActive = updatedController.enabled,
                clashHost = if (updatedController.enabled) updatedController.effectiveHost else "",
                clashPort = if (updatedController.enabled) updatedController.port else 0,
                clashPanelOrigin = appliedClashOrigin,
                nativeActive = updatedController.native.enabled,
                nativePort = if (updatedController.native.enabled) updatedController.native.port else 0,
                nativeDashboardReady = nativeDashLive,
                settingsRevision = observedSettingsRev,
                warning = controller.activeControllerStatus.value.warning,
            )
            controller.onReloadNoOp(
                profileId = activeProfileId,
                probeIdentities = probeIdentities,
                profileName = sessionTitle,
                policyMode = effectiveSettings.policyGroupsEnabled,
                controllerStatus = activeCtrlStatus,
                appliedNativeSecret = if (updatedController.native.enabled) updatedController.native.secret else "",
            )
            activeNotificationTitle = runCatching { controller.activeOutboundTitle.first() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: neutralizeRegionFlagsForDisplay(sessionTitle)
            HacBoxTileService.requestTileRefresh(this)
            return
        }

        // Candidate config is verified valid: now transition out of any previous live run.
        val canReuseTun = isReloadOnly &&
            effectiveSettings.serviceMode == ServiceMode.VPN &&
            tunPfd != null &&
            prevGood?.runtimeFingerprint?.matchesTunInterface(candidateFingerprint) == true
        if (controller.coreState.value != CoreState.STARTING) controller.onServiceStarting()
        unregisterNetworkCallback()
        screenOffTrimJob?.cancel()
        screenOffTrimJob = null
        CoreBridge.setScreenInteractive(true)
        isCoreDevicePaused.set(false)
        // Drain the previous monitor before replacing its tracker and ID mapping.
        monitorJob?.cancelAndJoin()
        monitorJob = null
        if (isReloadOnly) {
            CoreBridge.stopForReload()
        } else {
            CoreBridge.stop()
        }
        if (!canReuseTun) {
            runCatching { tunPfd?.close() }
            tunPfd = null
        }

        cachedProxyLabel = strings.outboundProxyLabel
        cachedDirectLabel = strings.outboundDirectLabel
        cachedDisconnectLabel = strings.dashboardActionDisconnect
        activeNotificationTitle = neutralizeRegionFlagsForDisplay(sessionTitle)
        lastUnderlyingIpv6 = underlyingIpv6Available
        activeCoreIpv6Mode = effectiveSettings.ipv6Mode
        val logDisabled = com.hacrubin.hacbox.data.model.normalizeCoreLogLevel(effectiveSettings.coreLogLevel) == "disabled"
        CoreBridge.setScreenInteractive(true)
        CoreBridge.setEagerConnectionOwnerLookup(hasPackageRules)
        if (logDisabled) {
            controller.clearLogs()
            CoreBridge.setLogStreamEnabled(false)
        } else {
            CoreBridge.setLogStreamEnabled(controller.hasLogObservers())
        }

        var tunFd = -1
        if (effectiveSettings.serviceMode == ServiceMode.VPN) {
            val pfd = tunPfd ?: buildTunInterface(effectiveSettings, sessionTitle, validAllowedPackages, tunIpv6Enabled)
            if (pfd == null) {
                if (isReloadOnly && tryRollbackToLastGoodLocked(cm, effectiveSettings, observedSettingsRev, "Failed to establish Android VPN TUN interface")) return
                controller.onServiceError("Failed to establish Android VPN TUN interface. Please grant VPN permission.")
                stopCoreAndSelfLocked()
                return
            }
            tunPfd = pfd
            tunFd = pfd.fd
            if (initialUnderlyingNet != null) {
                activeUnderlyingNetwork = initialUnderlyingNet
                runCatching { setUnderlyingNetworks(arrayOf(initialUnderlyingNet)) }
            }
        }
        val initialSnapshot = initialUnderlyingNet?.let {
            buildUnderlyingSnapshot(cm, it, initialLinkProperties, underlyingIpv6Available).first
        }
        syncDefaultInterfaceToCore(cm, initialUnderlyingNet, initialLinkProperties)
        CoreBridge.setDirectIpv6Enabled(initialDirectIpv6)
        CoreBridge.setPhysicalDnsServers(
            initialSnapshot?.handle ?: 0L,
            initialSnapshot?.dnsServers?.joinToString(",").orEmpty(),
        )
        CoreBridge.appendLog(
            4,
            "network: underlying IPv6=$underlyingIpv6Available (mode=${effectiveSettings.ipv6Mode}, " +
                "tunV6=$tunIpv6Enabled, directV6=$initialDirectIpv6, handle=${initialSnapshot?.handle ?: "none"}, " +
                "iface=${initialSnapshot?.interfaceName?.ifEmpty { "?" } ?: "none"}, " +
                "physDns=${initialSnapshot?.dnsServers?.size ?: 0})",
        )

        var activeController = initialController
        var controllerWarning: String? = null
        var startRes = CoreBridge.start(singBoxJson, tunFd, this, activeController, activeProfileId, profileNames)
        if (startRes.isFailure && activeController.hasAnyEnabled) {
            val firstMsg = startRes.exceptionOrNull()?.message.orEmpty()
            val fallbacks = ExternalControllerSettings.buildFallbackPlan(activeController, firstMsg)
            for (candidate in fallbacks) {
                CoreBridge.appendLog(
                    3,
                    "external controller start failed ($firstMsg); retrying with clash=${candidate.enabled}, native=${candidate.native.enabled}",
                )
                val retryRes = CoreBridge.start(singBoxJson, tunFd, this, candidate, activeProfileId, profileNames)
                if (retryRes.isSuccess) {
                    activeController = candidate
                    controllerWarning = when {
                        candidate.enabled && !candidate.native.enabled ->
                            "sing-box API disabled for this session: $firstMsg"
                        !candidate.enabled && candidate.native.enabled ->
                            "Clash API disabled for this session: $firstMsg"
                        else ->
                            "External API disabled for this session: $firstMsg"
                    }
                    startRes = retryRes
                    break
                }
            }
        }
        if (startRes.isSuccess && template != null) {
            // Do not publish RUNNING until the matching preset has also committed.
            try {
                check(controller.pendingPolicyTemplate.claim(template)) { "Policy template request expired" }
                repo.applyDefaultPolicyGroups(template)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isReloadOnly) CoreBridge.stopForReload() else CoreBridge.stop()
                startRes = Result.failure(e)
            }
        }
        if (startRes.isFailure) {
            val msg = startRes.exceptionOrNull()?.message ?: "Unknown sing-box start error"
            if (isReloadOnly && tryRollbackToLastGoodLocked(cm, effectiveSettings, observedSettingsRev, "sing-box start failed: $msg")) {
                return
            }
            controller.onServiceError("sing-box start failed: $msg")
            stopCoreAndSelfLocked()
            return
        }
        CoreBridge.setDirectIpv6Enabled(initialDirectIpv6)
        controller.applyStartupSelections(desiredSelections)

        val appliedClashOrigin = if (activeController.enabled) {
            ExternalControllerSettings.canonicalPanelOrigin(activeController.panelUrl).orEmpty()
        } else {
            ""
        }
        val nativeDashLive = activeController.native.enabled && activeController.native.dashboard && assetsReady
        RuleSetManager.releaseRuntimeFiles(activeRuleFiles)
        activeRuleFiles = candidateRuleFiles
        candidateRuleFiles = null
        val effectiveFingerprint = if (activeController == initialController) {
            candidateFingerprint
        } else {
            computeEffectiveRuntimeFingerprint(
                singBoxJson = singBoxJson,
                ruleSetSnapshotDir = activeRuleFiles,
                ruleSetPaths = ruleSetPaths,
                effectiveSettings = effectiveSettings,
                tunIpv6Enabled = tunIpv6Enabled,
                directIpv6 = initialDirectIpv6,
                validAllowedPackages = validAllowedPackages,
                controller = activeController,
                assetsReady = assetsReady,
                profileNames = profileNames,
                desiredSelections = desiredSelections,
                activeProfileId = activeProfileId,
            )
        }
        lastGoodRuntime = LastGoodRuntime(
            singBoxJsonGzip = compressUtf8Gzip(singBoxJson),
            runtimeFingerprint = effectiveFingerprint,
            profileNames = profileNames,
            activeController = activeController,
            assetsReady = assetsReady,
            desiredSelections = desiredSelections,
            activeProfileId = activeProfileId,
            probeIdentities = probeIdentities,
            sessionTitle = sessionTitle,
            serviceMode = effectiveSettings.serviceMode,
            tunIpv6Enabled = tunIpv6Enabled,
            directIpv6 = initialDirectIpv6,
            validAllowedPackages = validAllowedPackages,
            settings = effectiveSettings,
            settingsRevision = observedSettingsRev,
            tailscaleAuthEpoch = observedTailscaleAuthEpoch,
            tailscaleExitEpoch = observedTailscaleExitEpoch,
        )
        val activeCtrlStatus = ActiveControllerStatus(
            clashActive = activeController.enabled,
            clashHost = if (activeController.enabled) activeController.effectiveHost else "",
            clashPort = if (activeController.enabled) activeController.port else 0,
            clashPanelOrigin = appliedClashOrigin,
            nativeActive = activeController.native.enabled,
            nativePort = if (activeController.native.enabled) activeController.native.port else 0,
            nativeDashboardReady = nativeDashLive,
            settingsRevision = observedSettingsRev,
            warning = controllerWarning,
        )
        registerNetworkCallback(initialUnderlyingNet, initialSnapshot)
        repo.beginTrafficSession(trafficEpoch, activeProfileId, compiledProfileIds)
        val initialStats = CoreBridge.getStats()
        val initialRuntimeGroups = runCatching { CoreBridge.getOutboundGroups() }.getOrDefault(emptyList())
        controller.onServiceStarted(
            profileId = activeProfileId,
            probeIdentities = probeIdentities,
            profileName = sessionTitle,
            policyMode = effectiveSettings.policyGroupsEnabled,
            controllerStatus = activeCtrlStatus,
            initialRuntimeGroups = initialRuntimeGroups,
            appliedNativeSecret = if (activeController.native.enabled) activeController.native.secret else "",
            initialGroupsRevision = initialStats.groupsRevision,
            initialSmartLeaf = initialStats.smartLeaf,
        )
        controllerWarning?.let { controller.onServiceError(it) }
        activeNotificationTitle = runCatching { controller.activeOutboundTitle.first() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: neutralizeRegionFlagsForDisplay(sessionTitle)
        updateTrafficNotification(0L, 0L, 0L, 0L, 0L, 0L)
        startMonitoringLoop(if (smart != null) 0L else activeProfileId)
        HacBoxTileService.requestTileRefresh(this)
    }

    /**
     * Handles candidate config build/validation failures BEFORE tearing down the live core.
     * On live reload, keeps the running VPN uninterrupted, CAS-reverts only the failed attempt's
     * runtime fields, and publishes the rejected revision so awaiting callers unblock immediately.
     */
    private suspend fun handlePreStopFailureLocked(
        isReloadOnly: Boolean,
        attemptedSettings: AppSettings,
        observedSettingsRev: Long,
        failureMessage: String,
    ) {
        val controller = app.coreController
        val lastGood = lastGoodRuntime
        if (isReloadOnly && CoreBridge.isRunning() && lastGood != null) {
            val effectiveLastGoodSettings = if (lastGood.tailscaleAuthEpoch != controller.currentTailscaleAuthEpoch()) {
                lastGood.settings.copy(tailscale = lastGood.settings.tailscale.copy(authKey = "", exitNode = ""))
            } else {
                lastGood.settings
            }
            revertAttemptedSettingsLocked(effectiveLastGoodSettings, attemptedSettings)
            val appliedClashOrigin = if (lastGood.activeController.enabled) {
                ExternalControllerSettings.canonicalPanelOrigin(lastGood.activeController.panelUrl).orEmpty()
            } else {
                ""
            }
            val nativeDashLive = lastGood.activeController.native.enabled &&
                lastGood.activeController.native.dashboard &&
                lastGood.assetsReady
            val restoredStatus = ActiveControllerStatus(
                clashActive = lastGood.activeController.enabled,
                clashHost = if (lastGood.activeController.enabled) lastGood.activeController.effectiveHost else "",
                clashPort = if (lastGood.activeController.enabled) lastGood.activeController.port else 0,
                clashPanelOrigin = appliedClashOrigin,
                nativeActive = lastGood.activeController.native.enabled,
                nativePort = if (lastGood.activeController.native.enabled) lastGood.activeController.native.port else 0,
                nativeDashboardReady = nativeDashLive,
                settingsRevision = lastGood.settingsRevision,
                rejectedRevision = observedSettingsRev,
                warning = failureMessage,
            )
            controller.onReloadRejected(
                restoredStatus = restoredStatus,
                failureMessage = failureMessage,
                appliedNativeSecret = if (lastGood.activeController.native.enabled) lastGood.activeController.native.secret else "",
            )
            return
        }
        controller.onServiceError(failureMessage)
        stopCoreAndSelfLocked()
    }

    private suspend fun revertAttemptedSettingsLocked(
        lastGoodSettings: AppSettings,
        attemptedSettings: AppSettings,
    ) {
        // Field-level CAS rollback: revert only runtime fields changed by attemptedSettings
        // that still hold attemptedSettings's value so independent commits stay intact.
        val topologyChanged = lastGoodSettings.selectedProfileId != attemptedSettings.selectedProfileId ||
            lastGoodSettings.selectedGroupId != attemptedSettings.selectedGroupId ||
            lastGoodSettings.lastProfileByGroup != attemptedSettings.lastProfileByGroup ||
            lastGoodSettings.overrideJson != attemptedSettings.overrideJson
        val nodes = if (topologyChanged) app.repository.getAllProfiles().associate { it.id to it.groupId } else emptyMap()
        val groups = if (topologyChanged) app.repository.getAllGroups().mapTo(HashSet()) { it.id } else emptySet()
        app.repository.settings.update { cur ->
            if (cur.lastAppliedSyncTxId != attemptedSettings.lastAppliedSyncTxId) return@update cur
            var next = rollbackRuntimeSelection(cur, attemptedSettings, lastGoodSettings, nodes, groups)
            if (cur.lastAppliedSyncTxId != lastGoodSettings.lastAppliedSyncTxId) return@update next
            if (lastGoodSettings.policyGroupsEnabled != attemptedSettings.policyGroupsEnabled && cur.policyGroupsEnabled == attemptedSettings.policyGroupsEnabled) {
                next = next.copy(policyGroupsEnabled = lastGoodSettings.policyGroupsEnabled)
            }
            if (lastGoodSettings.coreLogLevel != attemptedSettings.coreLogLevel && cur.coreLogLevel == attemptedSettings.coreLogLevel) {
                next = next.copy(coreLogLevel = lastGoodSettings.coreLogLevel)
            }
            if (lastGoodSettings.mixedPort != attemptedSettings.mixedPort && cur.mixedPort == attemptedSettings.mixedPort) {
                next = next.copy(mixedPort = lastGoodSettings.mixedPort)
            }
            if (lastGoodSettings.externalController != attemptedSettings.externalController && cur.externalController == attemptedSettings.externalController) {
                next = next.copy(externalController = lastGoodSettings.externalController)
            }
            if (lastGoodSettings.activeRoutingProfileId != attemptedSettings.activeRoutingProfileId && cur.activeRoutingProfileId == attemptedSettings.activeRoutingProfileId) {
                next = next.copy(activeRoutingProfileId = lastGoodSettings.activeRoutingProfileId)
            }
            if (lastGoodSettings.tailscale != attemptedSettings.tailscale) {
                val lgTs = lastGoodSettings.tailscale
                val attTs = attemptedSettings.tailscale
                var nextTs = cur.tailscale
                if (lgTs.enabled != attTs.enabled && nextTs.enabled == attTs.enabled) nextTs = nextTs.copy(enabled = lgTs.enabled)
                if (lgTs.hostname != attTs.hostname && nextTs.hostname == attTs.hostname) nextTs = nextTs.copy(hostname = lgTs.hostname)
                if (lgTs.controlUrl != attTs.controlUrl && nextTs.controlUrl == attTs.controlUrl) nextTs = nextTs.copy(controlUrl = lgTs.controlUrl)
                // Never resurrect a non-empty authKey over a cleared/empty authKey (e.g., concurrent logout),
                // and never roll back exitNode (managed out-of-band via setTailscaleExitNode / logoutTailscale).
                if (lgTs.authKey != attTs.authKey && attTs.authKey.isNotEmpty() && nextTs.authKey == attTs.authKey) {
                    nextTs = nextTs.copy(authKey = lgTs.authKey)
                }
                if (lgTs.ephemeral != attTs.ephemeral && nextTs.ephemeral == attTs.ephemeral) nextTs = nextTs.copy(ephemeral = lgTs.ephemeral)
                if (lgTs.acceptRoutes != attTs.acceptRoutes && nextTs.acceptRoutes == attTs.acceptRoutes) nextTs = nextTs.copy(acceptRoutes = lgTs.acceptRoutes)
                if (lgTs.exitNodeAllowLanAccess != attTs.exitNodeAllowLanAccess && nextTs.exitNodeAllowLanAccess == attTs.exitNodeAllowLanAccess) {
                    nextTs = nextTs.copy(exitNodeAllowLanAccess = lgTs.exitNodeAllowLanAccess)
                }
                if (lgTs.detourMode != attTs.detourMode && nextTs.detourMode == attTs.detourMode) nextTs = nextTs.copy(detourMode = lgTs.detourMode)
                if (nextTs != cur.tailscale) {
                    next = next.copy(tailscale = nextTs)
                }
            }
            next
        }
    }

    private suspend fun syncTailscaleLogoutOnLastGood() {
        coreOpMutex.withLock {
            val cur = lastGoodRuntime ?: return@withLock
            val sanitized = sanitizeTailscaleSingBoxJson(
                rawJson = cur.decompressSingBoxJson(),
                stripAuthKey = true,
                replaceExitNode = "",
            )
            if (sanitized == null) {
                // Fail closed: never retain a cached rollback snapshot that may still contain a cleared auth_key.
                lastGoodRuntime = null
                return@withLock
            }
            lastGoodRuntime = cur.copy(
                singBoxJsonGzip = compressUtf8Gzip(sanitized),
                runtimeFingerprint = null,
                settings = cur.settings.copy(
                    tailscale = cur.settings.tailscale.copy(authKey = "", exitNode = ""),
                ),
                tailscaleAuthEpoch = app.coreController.currentTailscaleAuthEpoch(),
                tailscaleExitEpoch = app.coreController.currentTailscaleExitEpoch(),
            )
        }
    }

    private suspend fun syncTailscaleExitNodeOnLastGood(exitNodeValue: String) {
        val trimmed = exitNodeValue.trim()
        coreOpMutex.withLock {
            val cur = lastGoodRuntime ?: return@withLock
            val sanitized = sanitizeTailscaleSingBoxJson(
                rawJson = cur.decompressSingBoxJson(),
                stripAuthKey = false,
                replaceExitNode = trimmed,
            )
            if (sanitized == null) {
                lastGoodRuntime = null
                return@withLock
            }
            lastGoodRuntime = cur.copy(
                singBoxJsonGzip = compressUtf8Gzip(sanitized),
                runtimeFingerprint = null,
                settings = cur.settings.copy(
                    tailscale = cur.settings.tailscale.copy(exitNode = trimmed),
                ),
                tailscaleExitEpoch = app.coreController.currentTailscaleExitEpoch(),
            )
        }
    }

    /**
     * When a live reload fails after tearing down the previous instance (e.g. late runtime bind
     * conflict on a custom override listener), rolls back ONLY the changed runtime config fields
     * that still hold the attempted values and restores the last known good sing-box instance.
     */
    private suspend fun tryRollbackToLastGoodLocked(
        cm: ConnectivityManager?,
        attemptedSettings: AppSettings,
        observedSettingsRev: Long,
        failureMessage: String,
    ): Boolean {
        val lastGood = lastGoodRuntime ?: return false
        val controller = app.coreController
        // The attempted interface may have different routes, allowed apps or MTU.
        runCatching { tunPfd?.close() }
        tunPfd = null
        var rollbackTunFd = -1
        if (lastGood.serviceMode == ServiceMode.VPN) {
            val pfd = buildTunInterface(
                lastGood.settings,
                lastGood.sessionTitle,
                lastGood.validAllowedPackages,
                lastGood.tunIpv6Enabled,
            ) ?: return false
            tunPfd = pfd
            rollbackTunFd = pfd.fd
        }
        val initialUnderlyingNet = resolvePhysicalInternetNetwork(cm)
        val initialLinkProperties = initialUnderlyingNet?.let { runCatching { cm?.getLinkProperties(it) }.getOrNull() }
        val initialSnapshot = initialUnderlyingNet?.let {
            buildUnderlyingSnapshot(cm, it, initialLinkProperties, lastUnderlyingIpv6).first
        }
        if (initialUnderlyingNet != null && lastGood.serviceMode == ServiceMode.VPN) {
            activeUnderlyingNetwork = initialUnderlyingNet
            runCatching { setUnderlyingNetworks(arrayOf(initialUnderlyingNet)) }
        }
        syncDefaultInterfaceToCore(cm, initialUnderlyingNet, initialLinkProperties)
        CoreBridge.setDirectIpv6Enabled(lastGood.directIpv6)
        CoreBridge.setPhysicalDnsServers(
            initialSnapshot?.handle ?: 0L,
            initialSnapshot?.dnsServers?.joinToString(",").orEmpty(),
        )
        val currentSettings = app.repository.settings.current()
        val authEpochChanged = lastGood.tailscaleAuthEpoch != controller.currentTailscaleAuthEpoch()
        val exitEpochChanged = lastGood.tailscaleExitEpoch != controller.currentTailscaleExitEpoch()
        var rollbackJson = lastGood.decompressSingBoxJson()
        if (authEpochChanged || exitEpochChanged || (currentSettings.tailscale.authKey.isBlank() && rollbackJson.contains("\"auth_key\""))) {
            rollbackJson = sanitizeTailscaleSingBoxJson(
                rawJson = rollbackJson,
                stripAuthKey = authEpochChanged || currentSettings.tailscale.authKey.isBlank(),
                replaceExitNode = currentSettings.tailscale.exitNode,
            ) ?: return false
        }
        val restoreRes = CoreBridge.start(
            rollbackJson, rollbackTunFd, this, lastGood.activeController,
            lastGood.activeProfileId, lastGood.profileNames,
        )
        if (restoreRes.isFailure) {
            return false
        }
        CoreBridge.setScreenInteractive(true)
        val effectiveLastGoodSettings = if (authEpochChanged) {
            lastGood.settings.copy(tailscale = lastGood.settings.tailscale.copy(authKey = "", exitNode = ""))
        } else {
            lastGood.settings
        }
        revertAttemptedSettingsLocked(effectiveLastGoodSettings, attemptedSettings)
        CoreBridge.setDirectIpv6Enabled(lastGood.directIpv6)
        controller.applyStartupSelections(lastGood.desiredSelections)
        val appliedClashOrigin = if (lastGood.activeController.enabled) {
            ExternalControllerSettings.canonicalPanelOrigin(lastGood.activeController.panelUrl).orEmpty()
        } else {
            ""
        }
        val nativeDashLive = lastGood.activeController.native.enabled && lastGood.activeController.native.dashboard && lastGood.assetsReady
        val restoredStatus = ActiveControllerStatus(
            clashActive = lastGood.activeController.enabled,
            clashHost = if (lastGood.activeController.enabled) lastGood.activeController.effectiveHost else "",
            clashPort = if (lastGood.activeController.enabled) lastGood.activeController.port else 0,
            clashPanelOrigin = appliedClashOrigin,
            nativeActive = lastGood.activeController.native.enabled,
            nativePort = if (lastGood.activeController.native.enabled) lastGood.activeController.native.port else 0,
            nativeDashboardReady = nativeDashLive,
            settingsRevision = lastGood.settingsRevision,
            rejectedRevision = observedSettingsRev,
            warning = failureMessage,
        )
        registerNetworkCallback(initialUnderlyingNet, initialSnapshot)
        val restoredStats = CoreBridge.getStats()
        val restoredRuntimeGroups = runCatching { CoreBridge.getOutboundGroups() }.getOrDefault(emptyList())
        controller.onServiceStarted(
            profileId = lastGood.activeProfileId,
            probeIdentities = lastGood.probeIdentities,
            profileName = lastGood.sessionTitle,
            policyMode = lastGood.settings.policyGroupsEnabled,
            controllerStatus = restoredStatus,
            initialRuntimeGroups = restoredRuntimeGroups,
            appliedNativeSecret = if (lastGood.activeController.native.enabled) lastGood.activeController.native.secret else "",
            initialGroupsRevision = restoredStats.groupsRevision,
            initialSmartLeaf = restoredStats.smartLeaf,
        )
        controller.onServiceError(failureMessage)
        activeNotificationTitle = runCatching { controller.activeOutboundTitle.first() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: neutralizeRegionFlagsForDisplay(lastGood.sessionTitle)
        updateTrafficNotification(0L, 0L, 0L, 0L, 0L, 0L)
        startMonitoringLoop(if (restoredRuntimeGroups.any { it.type == "smart" }) 0L else lastGood.activeProfileId)
        HacBoxTileService.requestTileRefresh(this)
        return true
    }

    private fun buildTunInterface(
        settings: AppSettings,
        sessionName: String,
        validAllowedPackages: List<String> = emptyList(),
        tunIpv6Enabled: Boolean = settings.ipv6Enabled,
    ): ParcelFileDescriptor? {
        val tunV4 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet4(settings.tunInet4Address)
        val tunV6 = com.hacrubin.hacbox.data.model.TunNetworkUtils.resolveTunInet6(settings.tunInet6Address)
        val builder = Builder()
            .setSession("HacBox - $sessionName")
            .setMtu(settings.tunMtu.coerceIn(1280, 9000))
            .addAddress(tunV4.hostAddress, tunV4.prefixLen)
            .addDnsServer(tunV4.dnsServer)

        if (settings.allowBypassVpn) {
            builder.allowBypass()
        }

        if (settings.bypassLan) {
            val useNativeExclude = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            val plan = com.hacrubin.hacbox.data.model.TunNetworkUtils.buildBypassRoutePlan(
                rawCidrs = settings.bypassLanCidrs,
                tunV4 = tunV4,
                tunV6 = tunV6,
                tailscaleEnabled = settings.tailscale.enabled,
                computeLegacyComplementV4 = !useNativeExclude,
            )
            if (useNativeExclude) {
                builder.addRoute("0.0.0.0", 0)
                plan.excludeV4.forEach { prefix ->
                    runCatching { builder.excludeRoute(IpPrefix(InetAddress.getByName(prefix.addressText), prefix.prefixLen)) }
                }
            } else if (plan.complementRoutesV4.isNotEmpty()) {
                plan.complementRoutesV4.forEach { prefix ->
                    runCatching { builder.addRoute(prefix.addressText, prefix.prefixLen) }
                }
            } else {
                builder.addRoute("0.0.0.0", 0)
            }
            if (tunIpv6Enabled) {
                builder.addAddress(tunV6.hostAddress, tunV6.prefixLen)
                builder.addRoute("::", 0)
                if (useNativeExclude) {
                    plan.excludeV6.forEach { prefix ->
                        runCatching { builder.excludeRoute(IpPrefix(InetAddress.getByAddress(prefix.addressBytes), prefix.prefixLen)) }
                    }
                }
                if (settings.ipv6Mode == Ipv6Mode.ONLY) {
                    builder.addDnsServer(tunV6.dnsServer)
                }
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
            if (tunIpv6Enabled) {
                builder.addAddress(tunV6.hostAddress, tunV6.prefixLen)
                builder.addRoute("::", 0)
                if (settings.ipv6Mode == Ipv6Mode.ONLY) {
                    builder.addDnsServer(tunV6.dnsServer)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (settings.appendHttpProxy) {
                runCatching {
                    // Bypass domestic apps/WebViews (aligned with FlClash defaultBypassDomain) & LAN ranges
                    // so Android System WebView (e.g. JD / Zhihu) never breaks behind local HTTP proxy.
                    builder.setHttpProxy(
                        ProxyInfo.buildDirectProxy(
                            "127.0.0.1",
                            settings.mixedPort,
                            DEFAULT_HTTP_PROXY_BYPASS_DOMAINS,
                        ),
                    )
                }
            }
        }

        // Per-app proxy logic (NekoBox-compatible bypass & allowlist modes)
        if (settings.perAppEnabled) {
            if (settings.perAppBypassMode) {
                // Bypass selected apps + always bypass HacBox itself
                runCatching { builder.addDisallowedApplication(packageName) }
                settings.perAppPackages.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            } else {
                // Proxy ONLY validated installed apps (empty list handled before TUN creation)
                validAllowedPackages.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                }
            }
        } else {
            runCatching { builder.addDisallowedApplication(packageName) }
        }

        return runCatching { builder.establish() }.getOrNull()
    }

    private fun startMonitoringLoop(profileId: Long) {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            launch {
                app.coreController.activeOutboundTitle.collect { title ->
                    if (title.isNotBlank() && activeNotificationTitle != title) {
                        activeNotificationTitle = title
                        HacBoxTileService.requestTileRefresh(this@HacBoxVpnService)
                        monitorWakeSignal.trySend(Unit)
                    }
                }
            }
            var lastProxyUp = 0L
            var lastProxyDown = 0L
            var lastDirectUp = 0L
            var lastDirectDown = 0L
            var lastUpdaterDirectDown = app.updates.directDownloadBytes.get()
            var lastTickMs = SystemClock.elapsedRealtime()
            var lastDbFlushMs = lastTickMs
            var pendingProfileUp = 0L
            var pendingProfileDown = 0L
            var appDrainTickCount = 0
            val pendingAppMap = LinkedHashMap<Pair<String, Long>, LongArray>() // [pu, pd, du, dd]
            val pendingDomainMap = LinkedHashMap<String, LongArray>() // [pu, pd, du, dd]

            fun bufferAppDeltas(deltas: List<com.hacrubin.hacbox.data.model.AppTrafficDelta>) {
                for (d in deltas) {
                    val pu = d.proxyUp.coerceAtLeast(0L)
                    val pd = d.proxyDown.coerceAtLeast(0L)
                    val du = d.directUp.coerceAtLeast(0L)
                    val dd = d.directDown.coerceAtLeast(0L)
                    if (pu == 0L && pd == 0L && du == 0L && dd == 0L) continue
                    val acc = pendingAppMap.getOrPut(d.app.trim() to d.profileId) { LongArray(4) }
                    acc[0] += pu
                    acc[1] += pd
                    acc[2] += du
                    acc[3] += dd
                }
            }

            fun bufferDomainDeltas(deltas: List<com.hacrubin.hacbox.data.model.DomainTrafficDelta>) {
                for (d in deltas) {
                    val pu = d.proxyUp.coerceAtLeast(0L)
                    val pd = d.proxyDown.coerceAtLeast(0L)
                    val du = d.directUp.coerceAtLeast(0L)
                    val dd = d.directDown.coerceAtLeast(0L)
                    val dom = d.domain.trim().lowercase()
                    if (dom.isEmpty() || (pu == 0L && pd == 0L && du == 0L && dd == 0L)) continue
                    val acc = pendingDomainMap.getOrPut(dom) { LongArray(4) }
                    acc[0] += pu
                    acc[1] += pd
                    acc[2] += du
                    acc[3] += dd
                }
            }

            suspend fun flushPendingAppTraffic(expectedGen: Long) {
                if (pendingAppMap.isEmpty() && pendingDomainMap.isEmpty()) return
                app.coreController.trafficDbMutex.withLock {
                    if (app.coreController.appTrafficResetGen.get() != expectedGen ||
                        app.coreController.consumeAppTrafficClearRequest()
                    ) {
                        pendingAppMap.clear()
                        pendingDomainMap.clear()
                        return
                    }
                    if (pendingAppMap.isNotEmpty()) {
                        val snapshot = pendingAppMap.entries.map { (appKey, arr) ->
                            com.hacrubin.hacbox.data.model.AppTrafficDelta(
                                app = appKey.first,
                                profileId = appKey.second,
                                proxyUp = arr[0],
                                proxyDown = arr[1],
                                directUp = arr[2],
                                directDown = arr[3],
                            )
                        }
                        if (runCatching { app.repository.recordAppTrafficDeltas(snapshot) }.isSuccess) {
                            pendingAppMap.clear()
                        }
                    }
                    if (pendingDomainMap.isNotEmpty()) {
                        val domSnapshot = pendingDomainMap.entries.map { (domKey, arr) ->
                            com.hacrubin.hacbox.data.model.DomainTrafficDelta(
                                domain = domKey,
                                proxyUp = arr[0],
                                proxyDown = arr[1],
                                directUp = arr[2],
                                directDown = arr[3],
                            )
                        }
                        if (runCatching { app.repository.recordDomainTrafficDeltas(domSnapshot) }.isSuccess) {
                            pendingDomainMap.clear()
                        }
                    }
                }
            }
            var lastNotifTitle = activeNotificationTitle
            var lastNotifProxyLine: String? = null
            var lastNotifDirectLine: String? = null
            var lastNotifTotalSub: String? = null
            var lastNotifPostMs = 0L
            var lastReconcileMs = lastTickMs
            var wasScreenInteractive = cachedPowerManager?.isInteractive ?: isScreenInteractive
            isScreenInteractive = wasScreenInteractive
            if (!wasScreenInteractive) {
                scheduleScreenOffGraceJob()
            }
            try {
                while (isActive) {
                    val interactive = cachedPowerManager?.isInteractive ?: isScreenInteractive
                    isScreenInteractive = interactive
                    if (!interactive) {
                        // Screen is off: flush pending SQLite traffic strictly ONCE on the
                        // interactive -> screen-off transition (not every 60s heartbeat).
                        if (wasScreenInteractive) {
                            wasScreenInteractive = false
                            scheduleScreenOffGraceJob()
                            val genBeforeOff = app.coreController.appTrafficResetGen.get()
                            if (app.coreController.consumeAppTrafficClearRequest()) {
                                pendingAppMap.clear()
                                pendingDomainMap.clear()
                                pendingProfileUp = 0L
                                pendingProfileDown = 0L
                                CoreBridge.drainAppTraffic()
                                CoreBridge.drainDomainTraffic()
                            } else {
                                if (profileId > 0L && (pendingProfileUp > 0L || pendingProfileDown > 0L)) {
                                    app.coreController.trafficDbMutex.withLock {
                                        if (app.coreController.appTrafficResetGen.get() == genBeforeOff) {
                                            if (runCatching {
                                                    app.repository.addTrafficToProfile(profileId, pendingProfileUp, pendingProfileDown)
                                                }.isSuccess
                                            ) {
                                                pendingProfileUp = 0L
                                                pendingProfileDown = 0L
                                                lastDbFlushMs = SystemClock.elapsedRealtime()
                                            }
                                        } else {
                                            pendingProfileUp = 0L
                                            pendingProfileDown = 0L
                                        }
                                    }
                                }
                                bufferAppDeltas(CoreBridge.drainAppTraffic())
                                bufferDomainDeltas(CoreBridge.drainDomainTraffic())
                                flushPendingAppTraffic(genBeforeOff)
                            }
                        } else if (app.coreController.consumeAppTrafficClearRequest()) {
                            pendingAppMap.clear()
                            pendingDomainMap.clear()
                            pendingProfileUp = 0L
                            pendingProfileDown = 0L
                            CoreBridge.drainAppTraffic()
                            CoreBridge.drainDomainTraffic()
                        }
                        withTimeoutOrNull(SCREEN_OFF_HEARTBEAT_MS) {
                            monitorWakeSignal.receive()
                        }
                        if (!CoreBridge.isRunning()) {
                            break
                        }
                        val postInteractive = cachedPowerManager?.isInteractive ?: isScreenInteractive
                        isScreenInteractive = postInteractive
                        // Sync Doze state (which reconciles automatically on Doze exit) and check
                        // Go memory pressure, but skip periodic underlying network / IPv6 UDP probes
                        // while screen remains off unless a real ConnectivityManager / Doze change occurs.
                        syncPowerStateFromManager(if (postInteractive) "screen-wake-poll" else "heartbeat")
                        if (!postInteractive) {
                            CoreBridge.checkMemoryPressure()
                        }
                        continue
                    }

                    if (!wasScreenInteractive) {
                        // Screen just woke up (via broadcast or PowerManager polling when OEM skips
                        // ACTION_SCREEN_ON): restore screen-interactive probes, reset dt baseline,
                        // recover Doze/network state, and refresh UI.
                        wasScreenInteractive = true
                        screenOffTrimJob?.cancel()
                        screenOffTrimJob = null
                        CoreBridge.setScreenInteractive(true)
                        syncPowerStateFromManager("interactive-poll")
                        scheduleUnderlyingNetworkReconcile("interactive-poll")
                        lastReconcileMs = SystemClock.elapsedRealtime()
                        val wakeStamp = app.coreController.monitorStamp()
                        val wakeStats = CoreBridge.getStats()
                        if (wakeStats.running) {
                            app.coreController.pollActiveGroups(wakeStats)
                            val offProxyUp = (wakeStats.proxyUplinkTotal - lastProxyUp).coerceAtLeast(0L)
                            val offProxyDown = (wakeStats.proxyDownlinkTotal - lastProxyDown).coerceAtLeast(0L)
                            val offDirectUp = (wakeStats.directUplinkTotal - lastDirectUp).coerceAtLeast(0L)
                            val offDirectDown = (wakeStats.directDownlinkTotal - lastDirectDown).coerceAtLeast(0L)
                            if (profileId > 0L && (offProxyUp > 0L || offProxyDown > 0L)) {
                                pendingProfileUp += offProxyUp
                                pendingProfileDown += offProxyDown
                            }
                            lastProxyUp = wakeStats.proxyUplinkTotal
                            lastProxyDown = wakeStats.proxyDownlinkTotal
                            lastDirectUp = wakeStats.directUplinkTotal
                            lastDirectDown = wakeStats.directDownlinkTotal
                            lastUpdaterDirectDown = app.updates.directDownloadBytes.get()
                            lastTickMs = SystemClock.elapsedRealtime()
                            if (tunPfd != null && networkMonitoringActive && (offProxyDown > 0L || offDirectDown > 0L)) {
                                val (wakeRecover, _) = dataStallDetector.onTrafficTick(
                                    nowMs = lastTickMs,
                                    totalUpDelta = offProxyUp + offDirectUp,
                                    totalDownDelta = offProxyDown + offDirectDown,
                                )
                                wakeRecover?.let { reportUnderlyingConnectivity(it, networkCallbackGeneration.get()) }
                            }
                            val wakeConns = if (app.coreController.hasConnectionObservers()) {
                                CoreBridge.getConnections()
                            } else {
                                null
                            }
                            app.coreController.onMonitorTick(
                                stamp = wakeStamp,
                                stats = wakeStats,
                                proxyUpRate = 0L,
                                proxyDownRate = 0L,
                                directUpRate = 0L,
                                directDownRate = 0L,
                                connections = wakeConns,
                            )
                            val wakeNotifTotalDown = wakeStats.downlinkTotal + lastUpdaterDirectDown
                            val pLine = "$cachedProxyLabel  ↑ ${FormatUtils.formatSpeed(0L)}  ↓ ${FormatUtils.formatSpeed(0L)}"
                            val dLine = "$cachedDirectLabel  ↑ ${FormatUtils.formatSpeed(0L)}  ↓ ${FormatUtils.formatSpeed(0L)}"
                            val tSub = "↑ ${FormatUtils.formatBytes(wakeStats.uplinkTotal)}  ↓ ${FormatUtils.formatBytes(wakeNotifTotalDown)}"
                            if (lastNotifTitle != activeNotificationTitle || pLine != lastNotifProxyLine || dLine != lastNotifDirectLine || tSub != lastNotifTotalSub) {
                                lastNotifTitle = activeNotificationTitle
                                lastNotifProxyLine = pLine
                                lastNotifDirectLine = dLine
                                lastNotifTotalSub = tSub
                                lastNotifPostMs = lastTickMs
                                postTrafficNotification(pLine, dLine, tSub)
                            }
                        }
                    }

                    val inForeground = app.coreController.isAppForeground()
                    if (inForeground) {
                        delay(FG_POLL_INTERVAL_MS)
                    } else {
                        // Background with screen on: 2s cadence cuts wakeups & IPC in half while
                        // still waking instantly when returning to foreground or turning screen off.
                        withTimeoutOrNull(BG_SCREEN_ON_POLL_INTERVAL_MS) {
                            monitorWakeSignal.receive()
                        }
                    }
                    val stillInteractive = cachedPowerManager?.isInteractive ?: isScreenInteractive
                    isScreenInteractive = stillInteractive
                    if (!stillInteractive) {
                        continue
                    }
                    if (!CoreBridge.isRunning()) {
                        break
                    }
                    syncPowerStateFromManager("monitor")
                    val nowReconcileMs = SystemClock.elapsedRealtime()
                    if (nowReconcileMs - lastReconcileMs >= NETWORK_RECONCILE_INTERVAL_MS) {
                        lastReconcileMs = nowReconcileMs
                        scheduleUnderlyingNetworkReconcile("periodic-reconcile")
                    }
                    val monitorStamp = app.coreController.monitorStamp()
                    val stats = CoreBridge.getStats()
                    // Guard against transient empty/default snapshots so last* counters never reset to 0 and spike.
                    if (!stats.running) {
                        continue
                    }
                    app.coreController.pollActiveGroups(stats)
                    val nowMs = SystemClock.elapsedRealtime()
                    val dtMs = (nowMs - lastTickMs).coerceAtLeast(100L)
                    lastTickMs = nowMs

                    val updaterDirectDown = app.updates.directDownloadBytes.get()
                    val updaterDirectDelta = (updaterDirectDown - lastUpdaterDirectDown).coerceAtLeast(0L)
                    lastUpdaterDirectDown = updaterDirectDown

                    val proxyUpDelta = (stats.proxyUplinkTotal - lastProxyUp).coerceAtLeast(0L)
                    val proxyDownDelta = (stats.proxyDownlinkTotal - lastProxyDown).coerceAtLeast(0L)
                    val directUpDelta = (stats.directUplinkTotal - lastDirectUp).coerceAtLeast(0L)
                    val directDownDelta = (stats.directDownlinkTotal - lastDirectDown).coerceAtLeast(0L)
                    lastProxyUp = stats.proxyUplinkTotal
                    lastProxyDown = stats.proxyDownlinkTotal
                    lastDirectUp = stats.directUplinkTotal
                    lastDirectDown = stats.directDownlinkTotal

                    if (tunPfd != null && networkMonitoringActive) {
                        val totalUpDelta = proxyUpDelta + directUpDelta
                        val totalDownDelta = proxyDownDelta + directDownDelta
                        val tickNetGen = networkCallbackGeneration.get()
                        val (recoverAction, trafficProbeReq) = dataStallDetector.onTrafficTick(
                            nowMs = nowMs,
                            totalUpDelta = totalUpDelta,
                            totalDownDelta = totalDownDelta,
                        )
                        if (recoverAction != null) {
                            reportUnderlyingConnectivity(recoverAction, tickNetGen)
                        }
                        if (trafficProbeReq != null) {
                            triggerStallCorroboration(trafficProbeReq)
                        } else if (totalDownDelta == 0L && !app.coreController.hasLogObservers()) {
                            val hasActivity = totalUpDelta > 0L || stats.activeConnections > 0
                            if (dataStallDetector.shouldPollRecentLogs(nowMs, stats.logCount, hasActivity)) {
                                val recentLogs = CoreBridge.getRecentLogs()
                                dataStallDetector.onRecentLogBatch(
                                    entries = recentLogs,
                                    wallNowMs = System.currentTimeMillis(),
                                    nowMs = SystemClock.elapsedRealtime(),
                                )?.let(::triggerStallCorroboration)
                            }
                        }
                    }

                    val proxyUpRate = (proxyUpDelta * 1000L) / dtMs
                    val proxyDownRate = (proxyDownDelta * 1000L) / dtMs
                    val directUpRate = (directUpDelta * 1000L) / dtMs
                    val directDownRate = (directDownDelta * 1000L) / dtMs
                    val updaterDirectRate = (updaterDirectDelta * 1000L) / dtMs

                    // Only marshal full connection snapshots across Go/JNI when Connections UI is open.
                    val conns = if (app.coreController.hasConnectionObservers()) {
                        CoreBridge.getConnections()
                    } else {
                        null
                    }
                    app.coreController.onMonitorTick(
                        stamp = monitorStamp,
                        stats = stats,
                        proxyUpRate = proxyUpRate,
                        proxyDownRate = proxyDownRate,
                        directUpRate = directUpRate,
                        directDownRate = directDownRate,
                        connections = conns,
                    )

                    val tickResetGen = app.coreController.appTrafficResetGen.get()
                    if (app.coreController.consumeAppTrafficClearRequest()) {
                        pendingAppMap.clear()
                        pendingDomainMap.clear()
                        pendingProfileUp = 0L
                        pendingProfileDown = 0L
                        CoreBridge.drainAppTraffic()
                        CoreBridge.drainDomainTraffic()
                        lastDbFlushMs = nowMs
                    } else {
                        val forcedFlush = app.coreController.consumeAppTrafficFlushRequest()
                        appDrainTickCount++
                        if (forcedFlush || appDrainTickCount % 3 == 0) {
                            bufferAppDeltas(CoreBridge.drainAppTraffic())
                            bufferDomainDeltas(CoreBridge.drainDomainTraffic())
                        }
                        if (profileId > 0L) {
                            pendingProfileUp += proxyUpDelta
                            pendingProfileDown += proxyDownDelta
                        }
                        val pendingTotal = pendingProfileUp + pendingProfileDown
                        val pendingAppTotal = pendingAppMap.values.sumOf { it[0] + it[1] + it[2] + it[3] } +
                            pendingDomainMap.values.sumOf { it[0] + it[1] + it[2] + it[3] }
                        if ((pendingTotal > 0L || pendingAppTotal > 0L) &&
                            (forcedFlush || nowMs - lastDbFlushMs >= TRAFFIC_DB_FLUSH_INTERVAL_MS || pendingTotal + pendingAppTotal >= TRAFFIC_DB_FLUSH_BYTES)
                        ) {
                            if (profileId > 0L && pendingTotal > 0L) {
                                app.coreController.trafficDbMutex.withLock {
                                    if (app.coreController.appTrafficResetGen.get() == tickResetGen) {
                                        if (runCatching {
                                                app.repository.addTrafficToProfile(profileId, pendingProfileUp, pendingProfileDown)
                                            }.isSuccess
                                        ) {
                                            pendingProfileUp = 0L
                                            pendingProfileDown = 0L
                                        }
                                    } else {
                                        pendingProfileUp = 0L
                                        pendingProfileDown = 0L
                                    }
                                }
                            }
                            flushPendingAppTraffic(tickResetGen)
                            lastDbFlushMs = nowMs
                        }
                    }

                    val notifDirectDown = directDownRate + updaterDirectRate
                    val notifTotalDown = stats.downlinkTotal + updaterDirectDown
                    val proxyLine = "$cachedProxyLabel  ↑ ${FormatUtils.formatSpeed(proxyUpRate)}  ↓ ${FormatUtils.formatSpeed(proxyDownRate)}"
                    val directLine = "$cachedDirectLabel  ↑ ${FormatUtils.formatSpeed(directUpRate)}  ↓ ${FormatUtils.formatSpeed(notifDirectDown)}"
                    val totalSub = "↑ ${FormatUtils.formatBytes(stats.uplinkTotal)}  ↓ ${FormatUtils.formatBytes(notifTotalDown)}"
                    val titleChanged = lastNotifTitle != activeNotificationTitle
                    val contentChanged = titleChanged || proxyLine != lastNotifProxyLine ||
                        directLine != lastNotifDirectLine ||
                        totalSub != lastNotifTotalSub
                    val notifMinInterval = if (inForeground) FG_NOTIFICATION_MIN_INTERVAL_MS else BG_NOTIFICATION_MIN_INTERVAL_MS
                    if (contentChanged && (titleChanged || nowMs - lastNotifPostMs >= notifMinInterval)) {
                        lastNotifTitle = activeNotificationTitle
                        lastNotifProxyLine = proxyLine
                        lastNotifDirectLine = directLine
                        lastNotifTotalSub = totalSub
                        lastNotifPostMs = nowMs
                        postTrafficNotification(proxyLine, directLine, totalSub)
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    val exitGen = app.coreController.appTrafficResetGen.get()
                    if (app.coreController.consumeAppTrafficClearRequest()) {
                        pendingAppMap.clear()
                        pendingDomainMap.clear()
                        pendingProfileUp = 0L
                        pendingProfileDown = 0L
                        CoreBridge.drainAppTraffic()
                        CoreBridge.drainDomainTraffic()
                    } else {
                        if (profileId > 0L) {
                            val finalStats = runCatching { CoreBridge.getStats() }.getOrNull()
                            if (finalStats != null) {
                                val tailUp = (finalStats.uplinkTotal - lastProxyUp).coerceAtLeast(0L)
                                val tailDown = (finalStats.downlinkTotal - lastProxyDown).coerceAtLeast(0L)
                                if (tailUp > 0L) pendingProfileUp += tailUp
                                if (tailDown > 0L) pendingProfileDown += tailDown
                            }
                            if (pendingProfileUp > 0L || pendingProfileDown > 0L) {
                                app.coreController.trafficDbMutex.withLock {
                                    if (app.coreController.appTrafficResetGen.get() == exitGen) {
                                        runCatching {
                                            app.repository.addTrafficToProfile(profileId, pendingProfileUp, pendingProfileDown)
                                        }
                                    }
                                }
                            }
                        }
                        bufferAppDeltas(CoreBridge.drainAppTraffic())
                        bufferDomainDeltas(CoreBridge.drainDomainTraffic())
                        flushPendingAppTraffic(exitGen)
                    }
                }
            }
        }
    }

    private suspend fun stopCoreAndSelf() = coreOpMutex.withLock {
        stopCoreAndSelfLocked()
    }

    private suspend fun stopCoreAndSelfLocked() {
        foregroundEligible.set(false)
        unregisterNetworkCallback()
        screenOffTrimJob?.cancel()
        screenOffTrimJob = null
        CoreBridge.setScreenInteractive(true)
        isCoreDevicePaused.set(false)
        monitorJob?.cancelAndJoin()
        monitorJob = null
        lastGoodRuntime = null
        val stopResetGen = app.coreController.appTrafficResetGen.get()
        val finalAppDeltas = CoreBridge.drainAppTraffic()
        val finalDomainDeltas = CoreBridge.drainDomainTraffic()
        if ((finalAppDeltas.isNotEmpty() || finalDomainDeltas.isNotEmpty()) &&
            !app.coreController.consumeAppTrafficClearRequest()
        ) {
            withContext(NonCancellable) {
                app.coreController.trafficDbMutex.withLock {
                    if (app.coreController.appTrafficResetGen.get() != stopResetGen ||
                        app.coreController.consumeAppTrafficClearRequest()
                    ) {
                        return@withLock
                    }
                    if (finalAppDeltas.isNotEmpty()) {
                        runCatching { app.repository.recordAppTrafficDeltas(finalAppDeltas) }
                    }
                    if (finalDomainDeltas.isNotEmpty()) {
                        runCatching { app.repository.recordDomainTrafficDeltas(finalDomainDeltas) }
                    }
                }
            }
        }
        CoreBridge.stop()
        RuleSetManager.releaseRuntimeFiles(activeRuleFiles)
        activeRuleFiles = null
        CoreBridge.setPlatform(null)
        runCatching { tunPfd?.close() }
        tunPfd = null
        app.coreController.onServiceStopped()
        HacBoxTileService.requestTileRefresh(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isPhysicalInternetCapabilities(caps: NetworkCapabilities?): Boolean =
        PhysicalNetworkMonitor.isPhysicalInternetCapabilities(caps)

    private fun isPhysicalInternetNetwork(cm: ConnectivityManager?, network: Network?): Boolean =
        PhysicalNetworkMonitor.isPhysicalInternetNetwork(cm, network)

    private fun probeDefaultPhysicalLocalAddr(): String? =
        PhysicalNetworkMonitor.probeDefaultPhysicalLocalAddress(
            protectSocket = { sock ->
                val pfd = tunPfd
                pfd == null || protect(sock)
            },
        )

    /**
     * Resolves Android's current system physical default network without preferring stale cached
     * state, using [PhysicalNetworkMonitor] + zero-packet kernel FIB disambiguation when multiple
     * physical networks (e.g. Wi-Fi + Cellular keep-alive) coexist.
     */
    private fun resolvePhysicalInternetNetwork(
        cm: ConnectivityManager?,
        excludeHandle: Long? = null,
    ): Network? {
        if (cm == null) return null
        val preferredHandle = synchronized(networkStateLock) { networkStateMachine.currentHandle() }
        val monitor = physicalNetworkMonitor
        if (monitor != null) {
            return monitor.resolveBestPhysicalNetwork(
                excludeHandle = excludeHandle,
                preferredHandle = preferredHandle,
            )
        }
        return PhysicalNetworkMonitor.resolvePhysicalNetwork(
            cm = cm,
            activeBestNetwork = activeUnderlyingNetwork,
            excludeHandle = excludeHandle,
            preferredHandle = preferredHandle,
            probeKernelDefaultLocalAddr = ::probeDefaultPhysicalLocalAddr,
        )
    }

    /**
     * Zero-packet kernel IPv6 route lookup using the exact VpnService.protect() + target.bindSocket()
     * path so the probe inspects [target]'s per-network FIB even before setUnderlyingNetworks()
     * switches the VPN default network (e.g. IPv4-only Wi-Fi -> dual-stack 5G handoff).
     */
    private fun canRouteProtectedIpv6(target: Network?, vpnActive: Boolean): Boolean {
        var sock: DatagramSocket? = null
        return try {
            sock = DatagramSocket(null)
            sock.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            if (vpnActive && !protect(sock)) {
                return false
            }
            if (target != null) {
                target.bindSocket(sock)
            }
            sock.connect(InetSocketAddress(InetAddress.getByName("2400:3200::1"), 53))
            sock.isConnected && isGlobalUnicastIpv6(sock.localAddress)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun probeUnderlyingIpv6(
        cm: ConnectivityManager?,
        network: Network?,
        knownLinkProperties: LinkProperties? = null,
    ): Boolean {
        val target = network?.takeIf { isPhysicalInternetNetwork(cm, it) }
            ?: resolvePhysicalInternetNetwork(cm)
            ?: return false
        val lp = knownLinkProperties ?: runCatching { cm?.getLinkProperties(target) }.getOrNull()
        if (!hasGlobalIpv6Connectivity(lp)) return false
        return canRouteProtectedIpv6(target = target, vpnActive = tunPfd != null)
    }

    private fun scheduleUnderlyingNetworkReconcile(reason: String) {
        val gen = networkCallbackGeneration.get()
        if (!networkMonitoringActive || gen == 0L) return
        serviceScope.launch(networkEventDispatcher) {
            if (!networkMonitoringActive || networkCallbackGeneration.get() != gen || !CoreBridge.isRunning()) return@launch
            val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return@launch
            val latest = resolvePhysicalInternetNetwork(cm)
            if (latest == null) {
                activeUnderlyingNetwork?.let { handlePhysicalNetworkLost(cm, it, gen) }
                return@launch
            }
            val caps = runCatching { cm.getNetworkCapabilities(latest) }.getOrNull()
            if (!isPhysicalInternetCapabilities(caps)) return@launch
            handlePhysicalNetworkCandidate(cm, latest, null, reason, gen, caps)
        }
    }

    private fun handlePhysicalNetworkCandidate(
        cm: ConnectivityManager,
        network: Network,
        knownLinkProperties: LinkProperties?,
        source: String,
        expectedGen: Long,
        knownCapabilities: NetworkCapabilities? = null,
    ) {
        if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen || !CoreBridge.isRunning()) return
        val resolvedLp = knownLinkProperties ?: runCatching { cm.getLinkProperties(network) }.getOrNull()
        val mode = activeCoreIpv6Mode
        val adaptiveIpv6 = mode == Ipv6Mode.ENABLE || mode == Ipv6Mode.PREFER
        val handleChanged = synchronized(networkStateLock) {
            networkStateMachine.currentHandle() != network.networkHandle
        }
        val prevIpv6 = lastUnderlyingIpv6
        val probedIpv6 = if (adaptiveIpv6 && (handleChanged || !source.endsWith("capabilities"))) {
            probeUnderlyingIpv6(cm, network, resolvedLp)
        } else {
            prevIpv6
        }
        if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen || !CoreBridge.isRunning()) return
        val directIpv6Changed = adaptiveIpv6 && probedIpv6 != prevIpv6
        if (directIpv6Changed) {
            lastUnderlyingIpv6 = probedIpv6
            val effectiveDirectIpv6 = SingBoxConfigBuilder.effectiveDirectIpv6Enabled(mode, probedIpv6)
            CoreBridge.setDirectIpv6Enabled(effectiveDirectIpv6)
            CoreBridge.appendLog(
                4,
                "network: underlying IPv6 changed $prevIpv6 -> $probedIpv6, hot-switched directV6=$effectiveDirectIpv6 (seamless)",
            )
        }

        val (snapshot, lp) = buildUnderlyingSnapshot(
            cm = cm,
            network = network,
            knownLinkProperties = resolvedLp,
            allowIpv6 = probedIpv6,
            knownCapabilities = knownCapabilities,
        )
        if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen || !CoreBridge.isRunning()) return
        val decision = synchronized(networkStateLock) {
            if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen) return
            networkStateMachine.onPhysicalNetworkUpdate(snapshot, source)
        }
        applyUnderlyingDecision(cm, network, lp, snapshot, decision, expectedGen)

        // A failed route probe alone does not justify interrupting unrelated streams.
        if (directIpv6Changed && !probedIpv6 && !decision.shouldResetCore) {
            CoreBridge.closeDirectIpv6Connections()
        }
    }

    private fun handlePhysicalNetworkLost(cm: ConnectivityManager, lostNetwork: Network, expectedGen: Long) {
        if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen || !CoreBridge.isRunning()) return
        val lostHandle = lostNetwork.networkHandle
        val decision = synchronized(networkStateLock) {
            if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen) return
            networkStateMachine.onNetworkLost(lostHandle)
        }
        if (!decision.clearUnderlying) return

        // If Android already switched to a live replacement physical network before delivering
        // the old network's onLost callback, adopt the replacement directly instead of pausing.
        val replacement = resolvePhysicalInternetNetwork(cm, excludeHandle = lostHandle)
            ?.takeIf { it.networkHandle != lostHandle }
        if (replacement != null) {
            handlePhysicalNetworkCandidate(cm, replacement, knownLinkProperties = null, source = "lost-replacement", expectedGen = expectedGen)
            return
        }

        applyUnderlyingDecision(cm, network = null, lp = null, snapshot = null, decision = decision, expectedGen = expectedGen)
    }

    private fun applyUnderlyingDecision(
        cm: ConnectivityManager,
        network: Network?,
        lp: LinkProperties?,
        snapshot: UnderlyingNetworkSnapshot?,
        decision: UnderlyingNetworkDecision,
        expectedGen: Long,
    ) {
        if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedGen || !CoreBridge.isRunning()) {
            return
        }
        decision.transitionLog?.let { CoreBridge.appendLog(4, it) }

        if (decision.adoptNetwork || decision.clearUnderlying) {
            activeUnderlyingNetwork = network
            if (tunPfd != null) {
                runCatching { setUnderlyingNetworks(network?.let { arrayOf(it) }) }
            }
        }
        updateStallNetwork(snapshot, decision.shouldResetCore)

        if (decision.syncInterfaceAndDns) {
            if (network != null) {
                syncDefaultInterfaceToCore(cm, network, lp)
                val dnsList = synchronized(networkStateLock) { networkStateMachine.currentDnsServers() }
                if (snapshot?.hasLinkProperties == true || decision.adoptNetwork) {
                    CoreBridge.setPhysicalDnsServers(network.networkHandle, dnsList.joinToString(","))
                }
            } else {
                CoreBridge.setDefaultInterface("", 0)
                CoreBridge.setPhysicalDnsServers(0L, "")
            }
        }

        if (decision.shouldWakeNetwork) {
            CoreBridge.networkWake()
        } else if (decision.shouldPauseNetwork) {
            CoreBridge.networkPause()
        }

        if (decision.shouldResetCore) {
            CoreBridge.resetNetwork()
        } else if (decision.closeIdleConnections) {
            CoreBridge.closeIdleConnections()
        }

        decision.notifyHostReason?.let { reason ->
            app.coreController.onHostNetworkChanged(reason)
        }
    }

    private fun registerNetworkCallback(
        initialNetwork: Network? = null,
        initialSnapshot: UnderlyingNetworkSnapshot? = null,
    ) {
        unregisterNetworkCallback(clearPhysicalDns = false)
        val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return
        val gen = networkCallbackGeneration.incrementAndGet()
        synchronized(networkStateLock) {
            networkStateMachine.seedInitial(initialSnapshot)
        }
        activeUnderlyingNetwork = initialNetwork
        updateStallNetwork(initialSnapshot)
        networkMonitoringActive = true

        val monitor = PhysicalNetworkMonitor(
            cm = cm,
            dispatch = { block ->
                serviceScope.launch(networkEventDispatcher) {
                    if (!networkMonitoringActive || networkCallbackGeneration.get() != gen || !CoreBridge.isRunning()) {
                        return@launch
                    }
                    block()
                }
            },
            probeKernelDefaultLocalAddr = ::probeDefaultPhysicalLocalAddr,
            onBestNetworkChanged = { network, knownLp, knownCaps, source ->
                handlePhysicalNetworkCandidate(cm, network, knownLp, source, gen, knownCaps)
            },
            onBestNetworkLost = { lostNetwork ->
                handlePhysicalNetworkLost(cm, lostNetwork, expectedGen = gen)
            },
        )
        if (monitor.register(initialNetwork)) {
            physicalNetworkMonitor = monitor
            app.coreController.setVpnNetworkMonitoringActive(true)
            val mode = if (monitor.isUsingBestMatchingCallback()) "best-matching" else "listen-all"
            CoreBridge.appendLog(4, "[UnderlyingNW] Monitor registered (mode=$mode)")
        } else {
            CoreBridge.appendLog(3, "[UnderlyingNW] Failed to register physical network monitor; relying on reconcile fallback")
        }
        syncPowerStateFromManager("core-start", force = true)
    }

    private fun unregisterNetworkCallback(clearPhysicalDns: Boolean = true) {
        networkMonitoringActive = false
        networkCallbackGeneration.incrementAndGet()
        val monitor = physicalNetworkMonitor
        physicalNetworkMonitor = null
        monitor?.unregister()
        app.coreController.setVpnNetworkMonitoringActive(false)
        synchronized(networkStateLock) {
            networkStateMachine.reset()
        }
        updateStallNetwork(null)
        activeUnderlyingNetwork = null
        if (clearPhysicalDns) {
            CoreBridge.setPhysicalDnsServers(0L, "")
        }
    }

    private fun updateStallNetwork(snapshot: UnderlyingNetworkSnapshot?, reset: Boolean = false) {
        dataStallDetector.onActiveNetworkChanged(
            handle = snapshot?.handle,
            cellularSuspended = snapshot?.cellularSuspended,
            nowMs = SystemClock.elapsedRealtime(),
            wallNowMs = System.currentTimeMillis(),
            reset = reset,
        )
    }

    private fun isActiveCellularNetwork(cm: ConnectivityManager?, network: Network): Boolean {
        val caps = runCatching { cm?.getNetworkCapabilities(network) }.getOrNull()
        return isPhysicalInternetCapabilities(caps) && PhysicalNetworkMonitor.cellularSuspended(caps) == false
    }

    // Establish TCP only. Never send a DNS question or user data on the protected socket.
    private fun probeSinglePhysicalTcpTarget(network: Network, target: InetSocketAddress): CorroborationOutcome =
        try {
            Socket().use { socket ->
                val size = if (target.address is Inet6Address) 16 else 4
                socket.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(size)), 0))
                if (tunPfd == null || !protect(socket)) return@use CorroborationOutcome.INCONCLUSIVE
                network.bindSocket(socket)
                try {
                    socket.connect(target, STALL_CORROBORATION_TIMEOUT_MS)
                    CorroborationOutcome.REACHABLE
                } catch (e: IOException) {
                    classifyConnectThrowable(e)
                }
            }
        } catch (_: IOException) {
            CorroborationOutcome.INCONCLUSIVE
        } catch (_: SecurityException) {
            CorroborationOutcome.INCONCLUSIVE
        }

    private suspend fun probePhysicalNetworkCorroboration(
        network: Network,
        linkProperties: LinkProperties?,
    ): CorroborationOutcome {
        val (v4, v6) = extractUsablePhysicalAddresses(
            addresses = linkProperties?.linkAddresses?.mapNotNull { it.address }.orEmpty(),
            isGlobalIpv6 = ::isGlobalUnicastIpv6,
        )
        val targets = selectCorroborationTargets(
            hasIpv4 = v4.isNotEmpty(),
            hasGlobalIpv6 = v6.isNotEmpty(),
        )
        if (targets.isEmpty()) return CorroborationOutcome.INCONCLUSIVE
        return coroutineScope {
            val results = targets.map { target ->
                async(Dispatchers.IO) { probeSinglePhysicalTcpTarget(network, target) }
            }.awaitAll()
            aggregateCorroborationOutcomes(results)
        }
    }

    private fun triggerStallCorroboration(request: StallProbeRequest) {
        val expectedNetGen = networkCallbackGeneration.get()
        // Each request belongs to a network generation. A late callback cannot cancel its successor.
        serviceScope.launch {
            val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java)
            val network = activeUnderlyingNetwork
            val outcome = try {
                if (networkMonitoringActive && networkCallbackGeneration.get() == expectedNetGen &&
                    tunPfd != null && CoreBridge.isRunning() && network != null &&
                    network.networkHandle == request.handle && isActiveCellularNetwork(cm, network) &&
                    dataStallDetector.isCurrent(request)
                ) {
                    probePhysicalNetworkCorroboration(network, cm?.getLinkProperties(network))
                } else {
                    CorroborationOutcome.INCONCLUSIVE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                CorroborationOutcome.INCONCLUSIVE
            }
            dataStallDetector.onCorroborationResult(request, outcome, SystemClock.elapsedRealtime())
                ?.let { reportUnderlyingConnectivity(it, expectedNetGen) }
        }
    }

    private fun reportUnderlyingConnectivity(action: StallReportAction, expectedNetGen: Long) {
        serviceScope.launch(networkEventDispatcher) {
            if (!networkMonitoringActive || networkCallbackGeneration.get() != expectedNetGen ||
                tunPfd == null || !CoreBridge.isRunning()
            ) {
                return@launch
            }
            val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return@launch
            val targetNet = activeUnderlyingNetwork?.takeIf { it.networkHandle == action.handle } ?: return@launch
            if (!isActiveCellularNetwork(cm, targetNet) || !dataStallDetector.isCurrent(action)) return@launch
            try {
                cm.reportNetworkConnectivity(targetNet, action.hasConnectivity)
                CoreBridge.appendLog(
                    if (action.hasConnectivity) 4 else 3,
                    "[UnderlyingNW] Reported connectivity=${action.hasConnectivity} to Android " +
                        "(handle=${action.handle}, count=${action.reportCount}, reason=${action.reason})",
                )
            } catch (e: RuntimeException) {
                CoreBridge.appendLog(3, "[UnderlyingNW] reportNetworkConnectivity failed: ${e.javaClass.simpleName}")
            }
        }
    }

    // ---- AndroidPlatform callbacks from Go libcore ----

    override fun protectFd(fd: Int): Boolean = tunPfd == null || protect(fd)

    override fun bindPhysicalSocket(fd: Int, networkHandle: Long): Boolean = runCatching {
        if (tunPfd != null && !protect(fd)) return false
        val network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Network.fromNetworkHandle(networkHandle)
        } else {
            activeUnderlyingNetwork?.takeIf { it.networkHandle == networkHandle } ?: return false
        }
        ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) }
        true
    }.getOrDefault(false)

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return runCatching {
            val cm = cachedConnectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return -1
            cm.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort),
            )
        }.getOrDefault(-1)
    }

    override fun packageNameByUid(uid: Int): String {
        if (uid < 0) return ""
        uidPackageCache[uid]?.let { return it }
        val resolved = runCatching {
            packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty()
        }.getOrDefault("")
        if (uidPackageCache.size > 256) {
            uidPackageCache.clear()
        }
        if (resolved.isNotEmpty()) {
            uidPackageCache[uid] = resolved
        }
        return resolved
    }

    override fun onLog(level: Int, message: String) {
        if (tunPfd != null && networkMonitoringActive) {
            dataStallDetector.onLogLine(
                level = level,
                message = message,
                entryWallMs = System.currentTimeMillis(),
                nowMs = SystemClock.elapsedRealtime(),
            )?.let(::triggerStallCorroboration)
        }
        app.coreController.appendLog(level, message)
    }

    // ---- Foreground Notification ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                description = "Persistent status notification for HacBox VPN tunnel"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        title: String,
        contentText: String,
        bigText: String? = null,
        subText: String? = null,
    ): Notification {
        val openIntent = cachedOpenPendingIntent ?: PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).also { cachedOpenPendingIntent = it }
        val stopIntent = cachedStopPendingIntent ?: PendingIntent.getService(
            this,
            1,
            Intent(this, HacBoxVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ).also { cachedStopPendingIntent = it }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setColor(0xFF007AFF.toInt())
            .setContentTitle(title)
            .setContentText(contentText)
            .apply {
                if (!bigText.isNullOrBlank()) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
                }
                if (!subText.isNullOrBlank()) {
                    setSubText(subText)
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(0, cachedDisconnectLabel, stopIntent)
            .build()
    }

    private fun promoteToForeground(text: String) {
        promoteToForegroundNotification(buildNotification(title = "HacBox", contentText = text))
    }

    private fun promoteToForegroundNotification(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureForegroundIfDemoted() {
        recoverForegroundIfDemoted(
            eligible = { foregroundEligible.get() && CoreBridge.isRunning() },
            notificationFlags = {
                val manager = cachedNotificationManager ?: getSystemService(NotificationManager::class.java)
                manager?.activeNotifications?.firstOrNull { it.id == NOTIFICATION_ID }?.notification?.flags
            },
            promote = { restoreForegroundNotification() },
            onFailure = { step, error ->
                android.util.Log.w("HacBoxVpnService", "Foreground $step failed (${error.javaClass.simpleName})")
            },
        )
    }

    private fun restoreForegroundNotification() {
        val proxyLine = lastNotifProxyLineCached
        val directLine = lastNotifDirectLineCached
        val totalSub = lastNotifTotalSubCached
        val notif = if (proxyLine.isNotBlank()) {
            val detail = if (directLine.isNotBlank()) "$proxyLine\n$directLine" else proxyLine
            buildNotification(
                title = activeNotificationTitle,
                contentText = proxyLine,
                bigText = detail,
                subText = totalSub.ifBlank { null },
            )
        } else {
            buildNotification(title = activeNotificationTitle, contentText = cachedProxyLabel)
        }
        if (!foregroundEligible.get() || !CoreBridge.isRunning()) return
        promoteToForegroundNotification(notif)
    }

    /**
     * NekoBox-aligned live notification showing both Proxy & Direct uplink/downlink speeds
     * plus total session traffic in subText.
     */
    private fun updateTrafficNotification(
        proxyUpRate: Long,
        proxyDownRate: Long,
        directUpRate: Long,
        directDownRate: Long,
        totalUp: Long,
        totalDown: Long,
    ) {
        val proxyLine = "$cachedProxyLabel  ↑ ${FormatUtils.formatSpeed(proxyUpRate)}  ↓ ${FormatUtils.formatSpeed(proxyDownRate)}"
        val directLine = "$cachedDirectLabel  ↑ ${FormatUtils.formatSpeed(directUpRate)}  ↓ ${FormatUtils.formatSpeed(directDownRate)}"
        val totalSub = "↑ ${FormatUtils.formatBytes(totalUp)}  ↓ ${FormatUtils.formatBytes(totalDown)}"
        postTrafficNotification(proxyLine, directLine, totalSub)
    }

    private fun postTrafficNotification(
        proxyLine: String,
        directLine: String,
        totalSub: String,
    ) {
        lastNotifProxyLineCached = proxyLine
        lastNotifDirectLineCached = directLine
        lastNotifTotalSubCached = totalSub
        val detail = "$proxyLine\n$directLine"
        val nm = cachedNotificationManager ?: getSystemService(NotificationManager::class.java) ?: return
        nm.notify(
            NOTIFICATION_ID,
            buildNotification(
                title = activeNotificationTitle,
                contentText = proxyLine,
                bigText = detail,
                subText = totalSub,
            ),
        )
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        super.dump(fd, writer, args)
        if (!BuildConfig.DEBUG || writer == null) return
        val stats = CoreBridge.getStats()
        val conns = CoreBridge.getConnections()
        val logs = CoreBridge.getRecentLogs()
        val groups = app.coreController.runtimeGroups.value
        writer.println("=== HacBoxVpnService Debug Dump ===")
        writer.println(
            "stats: running=${stats.running} activeConns=${stats.activeConnections} " +
                "snapshotConns=${conns.size} memMB=${"%.2f".format(stats.memoryBytes / (1024.0 * 1024.0))} " +
                "goroutines=${stats.goroutines} logCount=${stats.logCount} " +
                "droppedTunSubnetUdp=${CoreBridge.droppedTunSubnetUdpCount()} " +
                "proxyUp=${stats.proxyUplinkTotal} proxyDown=${stats.proxyDownlinkTotal} " +
                "directUp=${stats.directUplinkTotal} directDown=${stats.directDownlinkTotal}",
        )
        val monitorMode = when {
            physicalNetworkMonitor == null -> "none"
            physicalNetworkMonitor?.isUsingBestMatchingCallback() == true -> "best-matching"
            else -> "listen-all"
        }
        val underlyingHandle = synchronized(networkStateLock) { networkStateMachine.currentHandle() }
        val effectiveDirectV6 = SingBoxConfigBuilder.effectiveDirectIpv6Enabled(activeCoreIpv6Mode, lastUnderlyingIpv6)
        val stallSnap = dataStallDetector.snapshot()
        writer.println(
            "network: monitor=$monitorMode underlyingHandle=$underlyingHandle " +
                "lastUnderlyingIpv6=$lastUnderlyingIpv6 directV6=$effectiveDirectV6 " +
                "interactive=$isScreenInteractive devicePaused=${isCoreDevicePaused.get()} " +
                "stallReportedBad=${stallSnap.reportedBad} stallReports=${stallSnap.reportsOnOutage} " +
                "stallProbeInFlight=${stallSnap.probeInFlight}",
        )
        writer.println("runtimeGroups(${groups.size}): " + groups.joinToString { "${it.tag}[${it.type}:${it.all.size}->${it.resolved}]" })
        writer.println("--- Connections by network/outbound/rule (top 20) ---")
        conns.groupingBy { "${it.network}|${it.outbound}|${it.rule}" }.eachCount()
            .entries.sortedByDescending { it.value }.take(20)
            .forEach { (k, v) -> writer.println("  $v\t$k") }
        writer.println("--- Connections by process (top 20) ---")
        conns.groupingBy { it.process.ifBlank { "<unknown>" } }.eachCount()
            .entries.sortedByDescending { it.value }.take(20)
            .forEach { (k, v) -> writer.println("  $v\t$k") }
        writer.println("--- Connections by displayHost (top 25) ---")
        conns.groupingBy { "${it.network}|${it.protocol.ifBlank { "-" }}|${it.outbound}|${it.displayHost}" }.eachCount()
            .entries.sortedByDescending { it.value }.take(25)
            .forEach { (k, v) -> writer.println("  $v\t$k") }
        writer.println("--- Sample active connections (first 30) ---")
        conns.take(30).forEach { c ->
            writer.println("  [${c.id}] ${c.network} ${c.protocol} ${c.source} -> ${c.destination} (${c.domain}) out=${c.outbound} rule=${c.rule} proc=${c.process} up=${c.upload} down=${c.download}")
        }
        val byLevel = logs.groupingBy { it.levelTag }.eachCount()
        writer.println("--- Logs (${logs.size}): $byLevel ---")
        writer.println("--- ERROR/WARN logs (last 80) ---")
        logs.filter { it.level <= 3 }.takeLast(80).forEach { e ->
            writer.println("  [${e.levelTag}] ${e.message}")
        }
        writer.println("--- Recent logs (last 40) ---")
        logs.takeLast(40).forEach { e ->
            writer.println("  [${e.levelTag}] ${e.message}")
        }
        writer.flush()
    }
}
