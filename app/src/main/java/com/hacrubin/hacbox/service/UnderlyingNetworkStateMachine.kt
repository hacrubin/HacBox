package com.hacrubin.hacbox.service

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal enum class PhysicalTransport {
    ETHERNET,
    WIFI,
    CELLULAR,
    OTHER,
}

internal data class PhysicalNetworkCandidate(
    val handle: Long,
    val transport: PhysicalTransport,
    val validated: Boolean,
    val captivePortal: Boolean = false,
    val notMetered: Boolean = false,
    val ipv4Addresses: List<String> = emptyList(),
    val globalIpv6Addresses: List<String> = emptyList(),
)

/**
 * Selects the single best physical underlying network across all Android versions and OEMs.
 *
 * When multiple physical networks coexist (e.g., Wi-Fi + secondary cellular keep-alive, or
 * captive/bad Wi-Fi + cellular fallback), a zero-packet kernel route probe (`kernelDefaultLocalAddr`)
 * disambiguates the exact network Android's `netd` default routing table uses. When unavailable,
 * falls back to deterministic capability + transport ranking with tie stability on `preferredHandle`.
 */
internal fun selectBestPhysicalCandidate(
    candidates: List<PhysicalNetworkCandidate>,
    kernelDefaultLocalAddr: String? = null,
    preferredHandle: Long? = null,
): PhysicalNetworkCandidate? {
    if (candidates.isEmpty()) return null
    if (candidates.size == 1) return candidates[0]

    fun score(c: PhysicalNetworkCandidate): Int {
        var s = 0
        if (c.validated) s += 1000
        if (!c.captivePortal) s += 200
        s += when (c.transport) {
            PhysicalTransport.ETHERNET -> 40
            PhysicalTransport.WIFI -> 30
            PhysicalTransport.CELLULAR -> 20
            PhysicalTransport.OTHER -> 10
        }
        if (c.notMetered) s += 5
        if (preferredHandle != null && c.handle == preferredHandle) s += 1
        return s
    }

    val normalizedProbe = kernelDefaultLocalAddr?.trim()?.substringBefore('%')?.lowercase().orEmpty()
    if (normalizedProbe.isNotEmpty()) {
        val routeMatches = candidates.filter { c ->
            c.ipv4Addresses.any { it.equals(normalizedProbe, ignoreCase = true) } ||
                c.globalIpv6Addresses.any { it.equals(normalizedProbe, ignoreCase = true) }
        }
        if (routeMatches.isNotEmpty()) {
            return routeMatches.maxByOrNull { score(it) }
        }
    }

    return candidates.maxByOrNull { score(it) }
}

internal data class UnderlyingNetworkSnapshot(
    val handle: Long,
    val interfaceName: String = "",
    val dnsServers: List<String> = emptyList(),
    val hasLinkProperties: Boolean = false,
    val ipv4Addresses: List<String> = emptyList(),
    val globalIpv6Addresses: List<String> = emptyList(),
)

internal data class UnderlyingNetworkDecision(
    val adoptNetwork: Boolean = false,
    val clearUnderlying: Boolean = false,
    val shouldWakeNetwork: Boolean = false,
    val shouldPauseNetwork: Boolean = false,
    val shouldResetCore: Boolean = false,
    val notifyHostReason: String? = null,
    val syncInterfaceAndDns: Boolean = false,
    val transitionLog: String? = null,
)

/** Tracks the physical network by handle across callbacks and wake-up reconciliation. */
internal class UnderlyingNetworkStateMachine {
    private var activeHandle: Long? = null
    private var hasObservedBaseline: Boolean = false
    private var hasBeenOffline: Boolean = false
    private var lastInterfaceName: String = ""
    private var lastDnsServers: List<String> = emptyList()
    private var lastIpv4Addresses: List<String> = emptyList()
    private var lastGlobalIpv6Addresses: List<String> = emptyList()

    fun currentHandle(): Long? = activeHandle

    fun currentDnsServers(): List<String> = lastDnsServers

    fun reset() {
        activeHandle = null
        hasObservedBaseline = false
        hasBeenOffline = false
        lastInterfaceName = ""
        lastDnsServers = emptyList()
        lastIpv4Addresses = emptyList()
        lastGlobalIpv6Addresses = emptyList()
    }

    fun seedInitial(snapshot: UnderlyingNetworkSnapshot?) {
        if (snapshot != null) {
            activeHandle = snapshot.handle
            hasObservedBaseline = true
            hasBeenOffline = false
            lastInterfaceName = snapshot.interfaceName
            lastDnsServers = if (snapshot.hasLinkProperties) snapshot.dnsServers else emptyList()
            lastIpv4Addresses = if (snapshot.hasLinkProperties) snapshot.ipv4Addresses else emptyList()
            lastGlobalIpv6Addresses = if (snapshot.hasLinkProperties) snapshot.globalIpv6Addresses else emptyList()
        } else {
            activeHandle = null
            hasObservedBaseline = false
            hasBeenOffline = true
            lastInterfaceName = ""
            lastDnsServers = emptyList()
            lastIpv4Addresses = emptyList()
            lastGlobalIpv6Addresses = emptyList()
        }
    }

    fun onPhysicalNetworkUpdate(
        snapshot: UnderlyingNetworkSnapshot,
        source: String,
    ): UnderlyingNetworkDecision {
        val prevHandle = activeHandle
        if (prevHandle == snapshot.handle) {
            var changedMeta = false
            var addressReplaced = false
            if (snapshot.interfaceName.isNotEmpty() && snapshot.interfaceName != lastInterfaceName) {
                lastInterfaceName = snapshot.interfaceName
                changedMeta = true
            }
            if (snapshot.hasLinkProperties) {
                if (snapshot.dnsServers != lastDnsServers) {
                    lastDnsServers = snapshot.dnsServers
                    changedMeta = true
                }
                val prevV4 = lastIpv4Addresses
                val prevV6 = lastGlobalIpv6Addresses
                val curV4 = snapshot.ipv4Addresses
                val curV6 = snapshot.globalIpv6Addresses
                // Detect in-place IP replacement/removal on the same Network handle (e.g., DHCP IP
                // change or cellular PDP re-addressing without changing netId). Ignore additive
                // secondary IPv4 aliases or SLAAC IPv6 RA additions while existing addresses remain valid.
                val ipv4Replaced = prevV4.any { it !in curV4 }
                val ipv6OnlyReplaced = prevV4.isEmpty() && curV4.isEmpty() &&
                    prevV6.isNotEmpty() && curV6.isNotEmpty() &&
                    curV6.none { it in prevV6 }
                if (ipv4Replaced || ipv6OnlyReplaced) {
                    addressReplaced = true
                }
                if (curV4 != prevV4) {
                    lastIpv4Addresses = curV4
                }
                if (curV6 != prevV6) {
                    lastGlobalIpv6Addresses = curV6
                }
            }
            return UnderlyingNetworkDecision(
                syncInterfaceAndDns = changedMeta || addressReplaced,
                shouldResetCore = addressReplaced,
                notifyHostReason = if (addressReplaced) "vpn-underlying-ip-change" else null,
                transitionLog = when {
                    addressReplaced ->
                        "network: underlying address changed (handle=${snapshot.handle}, iface=${lastInterfaceName.ifEmpty { "?" }}, " +
                            "v4=${lastIpv4Addresses.size}, v6=${lastGlobalIpv6Addresses.size}, via=$source)"
                    changedMeta ->
                        "network: underlying metadata updated (handle=${snapshot.handle}, iface=${lastInterfaceName.ifEmpty { "?" }}, dns=${lastDnsServers.size}, via=$source)"
                    else -> null
                },
            )
        }

        val wasOffline = hasBeenOffline || prevHandle == null
        val shouldReset = hasObservedBaseline || hasBeenOffline
        activeHandle = snapshot.handle
        hasObservedBaseline = true
        hasBeenOffline = false
        lastInterfaceName = snapshot.interfaceName
        lastDnsServers = if (snapshot.hasLinkProperties) snapshot.dnsServers else emptyList()
        lastIpv4Addresses = if (snapshot.hasLinkProperties) snapshot.ipv4Addresses else emptyList()
        lastGlobalIpv6Addresses = if (snapshot.hasLinkProperties) snapshot.globalIpv6Addresses else emptyList()

        return UnderlyingNetworkDecision(
            adoptNetwork = true,
            shouldWakeNetwork = true,
            shouldResetCore = shouldReset,
            notifyHostReason = if (shouldReset) "vpn-underlying-switch" else null,
            syncInterfaceAndDns = true,
            transitionLog = "network: underlying switched (${prevHandle ?: "none"} -> ${snapshot.handle}, " +
                "iface=${snapshot.interfaceName.ifEmpty { "?" }}, dns=${lastDnsServers.size}, " +
                "offlineRecovery=$wasOffline, via=$source)",
        )
    }

    fun onNetworkLost(lostHandle: Long): UnderlyingNetworkDecision {
        if (activeHandle != lostHandle) {
            return UnderlyingNetworkDecision()
        }
        activeHandle = null
        hasBeenOffline = true
        lastInterfaceName = ""
        lastDnsServers = emptyList()
        lastIpv4Addresses = emptyList()
        lastGlobalIpv6Addresses = emptyList()
        return UnderlyingNetworkDecision(
            clearUnderlying = true,
            shouldPauseNetwork = true,
            shouldResetCore = true,
            notifyHostReason = "vpn-underlying-lost",
            syncInterfaceAndDns = true,
            transitionLog = "network: underlying lost (handle=$lostHandle)",
        )
    }
}

// These addresses belong to the VPN interface, not its underlying network.
internal val tunExcludedAddresses: Set<InetAddress> = (0..3).flatMap { host ->
    listOf(
        InetAddress.getByName("172.19.0.$host"),
        InetAddress.getByName("fdfe:dcba:9876::$host"),
    )
}.toSet()

internal fun isUsablePhysicalIpv4(addr: InetAddress?): Boolean {
    if (addr !is Inet4Address) return false
    if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
        return false
    }
    return addr !in tunExcludedAddresses
}

internal fun extractUsablePhysicalAddresses(
    addresses: List<InetAddress>,
    isGlobalIpv6: (InetAddress?) -> Boolean,
): Pair<List<String>, List<String>> {
    val v4 = ArrayList<String>(2)
    val v6 = ArrayList<String>(2)
    for (addr in addresses) {
        when {
            isUsablePhysicalIpv4(addr) -> addr.hostAddress?.substringBefore('%')?.let { v4.add(it) }
            isGlobalIpv6(addr) && addr !in tunExcludedAddresses ->
                addr.hostAddress?.substringBefore('%')?.lowercase()?.let { v6.add(it) }
        }
    }
    return v4.distinct().sorted() to v6.distinct().sorted()
}

internal fun filterPhysicalDnsServers(
    addresses: List<InetAddress>,
    allowIpv6: Boolean,
    preferIpv4First: Boolean = true,
): List<String> {
    val usable = addresses.filterNot { addr ->
        addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isMulticastAddress ||
            addr in tunExcludedAddresses ||
            (addr is Inet6Address && addr.isLinkLocalAddress && addr.scopeId == 0 && addr.scopedInterface == null)
    }
    val (ipv4, ipv6) = usable.partition { it is Inet4Address }
    val ordered = when {
        !allowIpv6 && ipv4.isNotEmpty() -> ipv4
        preferIpv4First -> ipv4 + ipv6
        else -> ipv6 + ipv4
    }
    return ordered.mapNotNull { addr ->
        addr.hostAddress?.let { if (addr.isLinkLocalAddress) it else it.substringBefore('%') }
    }.distinct()
}

internal fun selectResolvedPhysicalCandidate(
    candidates: List<PhysicalNetworkCandidate>,
    kernelDefaultLocalAddr: String?,
    bestMatchingMode: Boolean,
    activeBestHandle: Long?,
    preferredHandle: Long?,
): PhysicalNetworkCandidate? {
    if (candidates.isEmpty()) return null
    val normalizedKernelAddr = kernelDefaultLocalAddr?.trim()?.substringBefore('%')?.lowercase().orEmpty()
    val kernelMatchesCandidate = normalizedKernelAddr.isNotEmpty() && candidates.any { cand ->
        cand.ipv4Addresses.any { it.equals(normalizedKernelAddr, ignoreCase = true) } ||
            cand.globalIpv6Addresses.any { it.equals(normalizedKernelAddr, ignoreCase = true) }
    }
    if (!kernelMatchesCandidate && bestMatchingMode && activeBestHandle != null) {
        val cbCand = candidates.firstOrNull { it.handle == activeBestHandle }
        if (cbCand != null && cbCand.validated) {
            return cbCand
        }
    }
    return selectBestPhysicalCandidate(
        candidates = candidates,
        kernelDefaultLocalAddr = if (kernelMatchesCandidate) normalizedKernelAddr else null,
        preferredHandle = preferredHandle ?: activeBestHandle,
    )
}

/**
 * Pure-Kotlin state tracker for API 31+ `registerBestMatchingNetworkCallback`.
 *
 * Per AOSP CTS (`NetworkAgentTest`), `LISTEN_FOR_BEST` notifies `onAvailable(newBest)` when a
 * higher-ranked network takes over without delivering `onLost(oldBest)` when the replaced network
 * later disconnects. Evicting the previous handle on best-handle replacement prevents unbounded
 * accumulation of stale handles across long-lived VPN sessions.
 */
internal class BestMatchingHandleTracker<T> {
    private val observed = LinkedHashMap<Long, T>()
    private val rankKeys = HashMap<Long, Int>()

    var activeHandle: Long? = null
        private set

    var activeNetwork: T? = null
        private set

    fun onBestUpdate(handle: Long, network: T, rankKey: Int?): Boolean {
        val sameBest = activeHandle == handle
        val sameRank = rankKey != null && rankKeys[handle] == rankKey
        if (!sameBest) {
            observed.clear()
            rankKeys.clear()
        }
        observed[handle] = network
        if (rankKey != null) {
            rankKeys[handle] = rankKey
        }
        activeHandle = handle
        activeNetwork = network
        return sameBest && sameRank
    }

    fun onLost(handle: Long): Boolean {
        observed.remove(handle)
        rankKeys.remove(handle)
        if (activeHandle == handle) {
            activeHandle = null
            activeNetwork = null
            return true
        }
        return false
    }

    fun clear() {
        observed.clear()
        rankKeys.clear()
        activeHandle = null
        activeNetwork = null
    }

    fun snapshot(): List<T> = observed.values.toList()
    fun size(): Int = observed.size
}
