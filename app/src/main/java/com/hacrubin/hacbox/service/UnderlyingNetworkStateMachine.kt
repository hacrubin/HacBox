package com.hacrubin.hacbox.service

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal data class UnderlyingNetworkSnapshot(
    val handle: Long,
    val interfaceName: String = "",
    val dnsServers: List<String> = emptyList(),
    val hasLinkProperties: Boolean = false,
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

    fun currentHandle(): Long? = activeHandle

    fun currentDnsServers(): List<String> = lastDnsServers

    fun reset() {
        activeHandle = null
        hasObservedBaseline = false
        hasBeenOffline = false
        lastInterfaceName = ""
        lastDnsServers = emptyList()
    }

    fun seedInitial(snapshot: UnderlyingNetworkSnapshot?) {
        if (snapshot != null) {
            activeHandle = snapshot.handle
            hasObservedBaseline = true
            hasBeenOffline = false
            lastInterfaceName = snapshot.interfaceName
            lastDnsServers = if (snapshot.hasLinkProperties) snapshot.dnsServers else emptyList()
        } else {
            activeHandle = null
            hasObservedBaseline = false
            hasBeenOffline = true
            lastInterfaceName = ""
            lastDnsServers = emptyList()
        }
    }

    fun onPhysicalNetworkUpdate(
        snapshot: UnderlyingNetworkSnapshot,
        source: String,
    ): UnderlyingNetworkDecision {
        val prevHandle = activeHandle
        if (prevHandle == snapshot.handle) {
            var changedMeta = false
            if (snapshot.interfaceName.isNotEmpty() && snapshot.interfaceName != lastInterfaceName) {
                lastInterfaceName = snapshot.interfaceName
                changedMeta = true
            }
            if (snapshot.hasLinkProperties && snapshot.dnsServers != lastDnsServers) {
                lastDnsServers = snapshot.dnsServers
                changedMeta = true
            }
            return UnderlyingNetworkDecision(
                syncInterfaceAndDns = changedMeta,
                transitionLog = if (changedMeta) {
                    "network: underlying metadata updated (handle=${snapshot.handle}, iface=${lastInterfaceName.ifEmpty { "?" }}, dns=${lastDnsServers.size}, via=$source)"
                } else {
                    null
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
private val tunAddresses = (0..3).flatMap { host ->
    listOf(
        InetAddress.getByName("172.19.0.$host"),
        InetAddress.getByName("fdfe:dcba:9876::$host"),
    )
}.toSet()

internal fun filterPhysicalDnsServers(
    addresses: List<InetAddress>,
    allowIpv6: Boolean,
    preferIpv4First: Boolean = true,
): List<String> {
    val usable = addresses.filterNot { addr ->
        addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isMulticastAddress ||
            addr in tunAddresses ||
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
