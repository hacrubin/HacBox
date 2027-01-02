package com.hacrubin.hacbox.service

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Cross-version, OEM-agnostic physical internet network monitor.
 *
 * Why NOT `ConnectivityManager.registerDefaultNetworkCallback()`:
 * Inside a `VpnService` app, `Vpn`'s `NetworkCapabilities` carries `OwnerUid = vpnAppUid`, so
 * Android's `ConnectivityService` matches `registerDefaultNetworkCallback()` (which omits
 * `NET_CAPABILITY_NOT_VPN`) to the app's OWN VPN network even when `addDisallowedApplication(packageName)`
 * is configured. That blinds the VPN app to all underlying Wi-Fi <-> Cellular transitions.
 *
 * Instead, this monitor explicitly requests `NET_CAPABILITY_INTERNET + NET_CAPABILITY_NOT_RESTRICTED +
 * NET_CAPABILITY_NOT_VPN`:
 * - API 31+ (Android 12+): uses `registerBestMatchingNetworkCallback` (`LISTEN_FOR_BEST`), delegating
 *   ranking (Wi-Fi/Cellular/Ethernet, bad-Wi-Fi fallback, captive portal demotion) to Android itself.
 * - API 26-30 (or ROM fallback if API 31+ registration throws): uses `registerNetworkCallback` (`LISTEN`)
 *   and tracks all live physical networks, selecting a single deterministic winner via
 *   [selectBestPhysicalCandidate] + zero-packet kernel FIB route disambiguation when multiple networks
 *   coexist so secondary keep-alive links never cause flapping.
 */
internal class PhysicalNetworkMonitor(
    private val cm: ConnectivityManager,
    private val dispatch: (() -> Unit) -> Unit,
    private val probeKernelDefaultLocalAddr: (() -> String?)? = null,
    private val onBestNetworkChanged: (Network, LinkProperties?, NetworkCapabilities?, String) -> Unit,
    private val onBestNetworkLost: (lostNetwork: Network) -> Unit,
) {
    private val lock = Any()
    private val bestTracker = BestMatchingHandleTracker<Network>()
    private val observedNetworks = LinkedHashMap<Long, Network>()
    private val observedRankKeys = HashMap<Long, Int>()
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var bestMatchingMode: Boolean = false
    @Volatile
    private var activeBestNetwork: Network? = null
    @Volatile
    private var unregistered: Boolean = false

    fun register(initialNetwork: Network? = null): Boolean {
        synchronized(lock) {
            if (registeredCallback != null) return true
            unregistered = false
            bestTracker.clear()
            observedNetworks.clear()
            observedRankKeys.clear()
            if (initialNetwork != null) {
                val initCaps = runCatching { cm.getNetworkCapabilities(initialNetwork) }.getOrNull()
                if (isPhysicalInternetCapabilities(initCaps)) {
                    val rank = initCaps?.let(::capabilityRankKey)
                    bestTracker.onBestUpdate(initialNetwork.networkHandle, initialNetwork, rank)
                    observedNetworks[initialNetwork.networkHandle] = initialNetwork
                    rank?.let { observedRankKeys[initialNetwork.networkHandle] = it }
                    activeBestNetwork = initialNetwork
                }
            }
        }
        val request = buildPhysicalInternetRequest()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val bestCb = createBestMatchingCallback()
            val ok = runCatching {
                cm.registerBestMatchingNetworkCallback(
                    request,
                    bestCb,
                    Handler(Looper.getMainLooper()),
                )
                true
            }.getOrDefault(false)
            if (ok) {
                synchronized(lock) {
                    if (unregistered) {
                        runCatching { cm.unregisterNetworkCallback(bestCb) }
                        return false
                    }
                    registeredCallback = bestCb
                    bestMatchingMode = true
                }
                return true
            }
        }

        val listenCb = createListenAllCallback()
        val ok = runCatching {
            cm.registerNetworkCallback(request, listenCb)
            true
        }.getOrDefault(false)
        if (ok) {
            synchronized(lock) {
                if (unregistered) {
                    runCatching { cm.unregisterNetworkCallback(listenCb) }
                    return false
                }
                registeredCallback = listenCb
                bestMatchingMode = false
            }
        }
        return ok
    }

    fun unregister() {
        val cb = synchronized(lock) {
            unregistered = true
            bestTracker.clear()
            observedNetworks.clear()
            observedRankKeys.clear()
            activeBestNetwork = null
            bestMatchingMode = false
            val existing = registeredCallback
            registeredCallback = null
            existing
        }
        if (cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    fun isUsingBestMatchingCallback(): Boolean = bestMatchingMode

    fun lastCallbackNetwork(): Network? = activeBestNetwork

    fun observedNetworksSnapshot(): List<Network> = synchronized(lock) {
        if (bestMatchingMode) bestTracker.snapshot() else observedNetworks.values.toList()
    }

    /**
     * Resolves Android's active physical internet network by combining system queries, observed
     * callback networks, and (when multiple physical networks coexist) a zero-packet kernel FIB
     * route lookup via [probeKernelDefaultLocalAddr].
     */
    fun resolveBestPhysicalNetwork(
        excludeHandle: Long? = null,
        preferredHandle: Long? = null,
    ): Network? = resolvePhysicalNetwork(
        cm = cm,
        activeBestNetwork = activeBestNetwork,
        observedNetworks = observedNetworksSnapshot(),
        bestMatchingMode = bestMatchingMode,
        excludeHandle = excludeHandle,
        preferredHandle = preferredHandle,
        probeKernelDefaultLocalAddr = probeKernelDefaultLocalAddr,
    )

    private fun createBestMatchingCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                dispatch {
                    if (unregistered) return@dispatch
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    if (!isPhysicalInternetCapabilities(caps)) return@dispatch
                    synchronized(lock) {
                        bestTracker.onBestUpdate(network.networkHandle, network, caps?.let(::capabilityRankKey))
                        activeBestNetwork = bestTracker.activeNetwork
                    }
                    onBestNetworkChanged(network, null, caps, "best-available")
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isPhysicalInternetCapabilities(networkCapabilities)) return
                val rankKey = capabilityRankKey(networkCapabilities)
                dispatch {
                    if (unregistered) return@dispatch
                    val skipNoOp = synchronized(lock) {
                        val noOp = bestTracker.onBestUpdate(network.networkHandle, network, rankKey)
                        activeBestNetwork = bestTracker.activeNetwork
                        noOp
                    }
                    if (skipNoOp) return@dispatch
                    onBestNetworkChanged(network, null, networkCapabilities, "best-capabilities")
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                dispatch {
                    if (unregistered) return@dispatch
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    if (!isPhysicalInternetCapabilities(caps)) return@dispatch
                    synchronized(lock) {
                        bestTracker.onBestUpdate(network.networkHandle, network, caps?.let(::capabilityRankKey))
                        activeBestNetwork = bestTracker.activeNetwork
                    }
                    onBestNetworkChanged(network, linkProperties, caps, "best-link-properties")
                }
            }

            override fun onLost(network: Network) {
                dispatch {
                    if (unregistered) return@dispatch
                    synchronized(lock) {
                        bestTracker.onLost(network.networkHandle)
                        activeBestNetwork = bestTracker.activeNetwork
                    }
                    onBestNetworkLost(network)
                }
            }
        }

    private fun pruneDeadObservedNetworks(keepHandle: Long) {
        val snapshot = synchronized(lock) { observedNetworks.entries.map { it.key to it.value } }
        if (snapshot.size <= 1) return
        val dead = snapshot.mapNotNull { (h, net) ->
            if (h == keepHandle) {
                null
            } else {
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
                if (!isPhysicalInternetCapabilities(caps)) h else null
            }
        }
        if (dead.isNotEmpty()) {
            synchronized(lock) {
                dead.forEach { h ->
                    observedNetworks.remove(h)
                    observedRankKeys.remove(h)
                }
            }
        }
    }

    private fun createListenAllCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                dispatch {
                    if (unregistered) return@dispatch
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    if (!isPhysicalInternetCapabilities(caps)) return@dispatch
                    synchronized(lock) {
                        observedNetworks[network.networkHandle] = network
                        caps?.let { observedRankKeys[network.networkHandle] = capabilityRankKey(it) }
                    }
                    pruneDeadObservedNetworks(network.networkHandle)
                    emitWinnerInListenMode(
                        triggerNetwork = network,
                        knownLinkProperties = null,
                        knownCapabilities = caps,
                        source = "listen-available",
                    )
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isPhysicalInternetCapabilities(networkCapabilities)) return
                val rankKey = capabilityRankKey(networkCapabilities)
                dispatch {
                    if (unregistered) return@dispatch
                    val skipNoOp: Boolean
                    synchronized(lock) {
                        val known = observedNetworks.containsKey(network.networkHandle)
                        val sameRank = observedRankKeys[network.networkHandle] == rankKey
                        observedNetworks[network.networkHandle] = network
                        observedRankKeys[network.networkHandle] = rankKey
                        skipNoOp = known && sameRank
                    }
                    if (skipNoOp) return@dispatch
                    emitWinnerInListenMode(
                        triggerNetwork = network,
                        knownLinkProperties = null,
                        knownCapabilities = networkCapabilities,
                        source = "listen-capabilities",
                    )
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                dispatch {
                    if (unregistered) return@dispatch
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    if (!isPhysicalInternetCapabilities(caps)) return@dispatch
                    synchronized(lock) {
                        observedNetworks[network.networkHandle] = network
                        caps?.let { observedRankKeys[network.networkHandle] = capabilityRankKey(it) }
                    }
                    emitWinnerInListenMode(
                        triggerNetwork = network,
                        knownLinkProperties = linkProperties,
                        knownCapabilities = caps,
                        source = "listen-link-properties",
                    )
                }
            }

            override fun onLost(network: Network) {
                dispatch {
                    if (unregistered) return@dispatch
                    val wasBest: Boolean
                    val hasOtherBest: Boolean
                    synchronized(lock) {
                        observedNetworks.remove(network.networkHandle)
                        observedRankKeys.remove(network.networkHandle)
                        wasBest = activeBestNetwork?.networkHandle == network.networkHandle
                        if (wasBest) {
                            activeBestNetwork = null
                        }
                        hasOtherBest = activeBestNetwork != null
                    }
                    if (!wasBest && hasOtherBest) {
                        return@dispatch
                    }
                    val replacement = resolveBestPhysicalNetwork(excludeHandle = network.networkHandle)
                    if (replacement != null) {
                        activeBestNetwork = replacement
                        onBestNetworkChanged(replacement, null, null, "listen-lost-replacement")
                    } else if (wasBest) {
                        onBestNetworkLost(network)
                    }
                }
            }
        }

    private fun emitWinnerInListenMode(
        triggerNetwork: Network,
        knownLinkProperties: LinkProperties?,
        knownCapabilities: NetworkCapabilities?,
        source: String,
    ) {
        val prevBestHandle = activeBestNetwork?.networkHandle
        val winner = resolveBestPhysicalNetwork(preferredHandle = prevBestHandle) ?: return
        activeBestNetwork = winner
        // Only emit if the winner changed OR this event belongs to the current winning network.
        if (winner.networkHandle != prevBestHandle || winner.networkHandle == triggerNetwork.networkHandle) {
            val lp = if (winner.networkHandle == triggerNetwork.networkHandle) knownLinkProperties else null
            val caps = knownCapabilities.takeIf { winner.networkHandle == triggerNetwork.networkHandle }
            onBestNetworkChanged(winner, lp, caps, source)
        }
    }

    companion object {
        private val PROBE_V4_ADDR: InetAddress = InetAddress.getByAddress(byteArrayOf(223.toByte(), 5, 5, 5))
        private val PROBE_V6_ADDR: InetAddress = InetAddress.getByAddress(
            byteArrayOf(
                0x24, 0x00, 0x32, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ),
        )

        fun buildPhysicalInternetRequest(): NetworkRequest =
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

        fun isPhysicalInternetCapabilities(caps: NetworkCapabilities?): Boolean {
            if (caps == null) return false
            return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        }

        fun isPhysicalInternetNetwork(cm: ConnectivityManager?, network: Network?): Boolean {
            if (cm == null || network == null) return false
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            return isPhysicalInternetCapabilities(caps)
        }

        // Null identifies a non-cellular or unknown network. API 26–27 do not expose suspension.
        fun cellularSuspended(caps: NetworkCapabilities?): Boolean? {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) != true) return null
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        }

        fun capabilityRankKey(caps: NetworkCapabilities): Int {
            var key = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) key = key or 1
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) key = key or 2
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) key = key or 4
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) key = key or 8
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) key = key or 16
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) key = key or 32
            if (cellularSuspended(caps) == true) key = key or 64
            return key
        }

        @Suppress("DEPRECATION")
        fun resolvePhysicalNetwork(
            cm: ConnectivityManager?,
            activeBestNetwork: Network? = null,
            observedNetworks: List<Network> = emptyList(),
            bestMatchingMode: Boolean = false,
            excludeHandle: Long? = null,
            preferredHandle: Long? = null,
            probeKernelDefaultLocalAddr: (() -> String?)? = null,
        ): Network? {
            if (cm == null) return null
            val byHandle = LinkedHashMap<Long, Network>()
            fun consider(net: Network?) {
                if (net == null) return
                val handle = net.networkHandle
                if (excludeHandle != null && handle == excludeHandle) return
                if (byHandle.containsKey(handle)) return
                if (isPhysicalInternetNetwork(cm, net)) {
                    byHandle[handle] = net
                }
            }

            val activeNet = runCatching { cm.activeNetwork }.getOrNull()
            consider(activeNet)
            consider(activeBestNetwork)
            observedNetworks.forEach(::consider)
            runCatching { cm.allNetworks }.getOrNull()?.forEach(::consider)

            if (byHandle.isEmpty()) return null
            if (byHandle.size == 1) return byHandle.values.first()

            // If Android's own activeNetwork is already a physical network (e.g. VPN not established
            // or proxy-only mode), trust it directly.
            if (activeNet != null && byHandle.containsKey(activeNet.networkHandle)) {
                return activeNet
            }

            val candidateList = byHandle.values.map { net ->
                buildCandidate(cm, net)
            }
            val kernelLocalAddr = runCatching { probeKernelDefaultLocalAddr?.invoke() }.getOrNull()
            val winner = selectResolvedPhysicalCandidate(
                candidates = candidateList,
                kernelDefaultLocalAddr = kernelLocalAddr,
                bestMatchingMode = bestMatchingMode,
                activeBestHandle = activeBestNetwork?.networkHandle,
                preferredHandle = preferredHandle,
            )
            return winner?.let { byHandle[it.handle] }
        }

        fun buildCandidate(cm: ConnectivityManager, network: Network): PhysicalNetworkCandidate {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
            val transport = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> PhysicalTransport.ETHERNET
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> PhysicalTransport.WIFI
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> PhysicalTransport.CELLULAR
                else -> PhysicalTransport.OTHER
            }
            val (v4, v6) = extractUsablePhysicalAddresses(
                addresses = lp?.linkAddresses?.mapNotNull { it.address }.orEmpty(),
                isGlobalIpv6 = HacBoxVpnService::isGlobalUnicastIpv6,
            )
            return PhysicalNetworkCandidate(
                handle = network.networkHandle,
                transport = transport,
                validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                captivePortal = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
                notMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
                ipv4Addresses = v4,
                globalIpv6Addresses = v6,
            )
        }

        /**
         * Zero-packet kernel FIB route lookup to determine the local source IP of Android's
         * current default physical routing table (matching `VpnService.protect()` outbound sockets).
         * Returns a usable IPv4 or global IPv6 address string, or null if offline / unavailable.
         */
        fun probeDefaultPhysicalLocalAddress(
            protectSocket: ((DatagramSocket) -> Boolean)? = null,
        ): String? {
            probeUdpLocalAddress(PROBE_V4_ADDR, ipv6 = false, protectSocket = protectSocket)?.let { return it }
            return probeUdpLocalAddress(PROBE_V6_ADDR, ipv6 = true, protectSocket = protectSocket)
        }

        private fun probeUdpLocalAddress(
            target: InetAddress,
            ipv6: Boolean,
            protectSocket: ((DatagramSocket) -> Boolean)?,
        ): String? {
            var sock: DatagramSocket? = null
            return try {
                sock = DatagramSocket(null)
                val bindAddr = if (ipv6) InetAddress.getByAddress(ByteArray(16)) else InetAddress.getByAddress(ByteArray(4))
                sock.bind(InetSocketAddress(bindAddr, 0))
                if (protectSocket != null && !protectSocket(sock)) {
                    return null
                }
                sock.connect(InetSocketAddress(target, 53))
                if (!sock.isConnected) return null
                val local = sock.localAddress ?: return null
                when {
                    ipv6 && local is Inet6Address && HacBoxVpnService.isGlobalUnicastIpv6(local) && local !in tunExcludedAddresses ->
                        local.hostAddress?.substringBefore('%')?.lowercase()
                    !ipv6 && local is Inet4Address && isUsablePhysicalIpv4(local) ->
                        local.hostAddress?.substringBefore('%')
                    else -> null
                }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { sock?.close() }
            }
        }
    }
}
