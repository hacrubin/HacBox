package com.hacrubin.hacbox.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class UnderlyingNetworkRecoveryTest {

    @Test
    fun selectBestPhysicalCandidateUsesKernelFibToDisambiguateCoexistingNetworks() {
        val wifi = PhysicalNetworkCandidate(
            handle = 1029L,
            transport = PhysicalTransport.WIFI,
            validated = true,
            captivePortal = false,
            notMetered = true,
            ipv4Addresses = listOf("192.0.2.10"),
            globalIpv6Addresses = listOf("2001:db8:1::1"),
        )
        val cell = PhysicalNetworkCandidate(
            handle = 1025L,
            transport = PhysicalTransport.CELLULAR,
            validated = true,
            captivePortal = false,
            notMetered = false,
            ipv4Addresses = listOf("198.51.100.20"),
            globalIpv6Addresses = emptyList(),
        )

        // Normal dual-active handover: Android default FIB points to Wi-Fi -> selects Wi-Fi.
        assertEquals(
            1029L,
            selectBestPhysicalCandidate(
                candidates = listOf(cell, wifi),
                kernelDefaultLocalAddr = "192.0.2.10",
                preferredHandle = 1025L,
            )?.handle,
        )

        // Bad Wi-Fi / OEM Smart Link fallback: both appear validated, but kernel default FIB routes
        // through cellular -> kernel match overrides static Wi-Fi transport bias!
        assertEquals(
            1025L,
            selectBestPhysicalCandidate(
                candidates = listOf(wifi, cell),
                kernelDefaultLocalAddr = "198.51.100.20",
                preferredHandle = 1029L,
            )?.handle,
        )

        // IPv6-only kernel FIB match selects Wi-Fi by normalized global IPv6 address.
        assertEquals(
            1029L,
            selectBestPhysicalCandidate(
                candidates = listOf(cell, wifi),
                kernelDefaultLocalAddr = "2001:DB8:1::1",
                preferredHandle = 1025L,
            )?.handle,
        )
    }

    @Test
    fun selectBestPhysicalCandidateDemotesUnvalidatedOrCaptiveWifiAndPreventsTieFlapping() {
        val captiveWifi = PhysicalNetworkCandidate(
            handle = 2001L,
            transport = PhysicalTransport.WIFI,
            validated = false,
            captivePortal = true,
            notMetered = true,
            ipv4Addresses = listOf("192.168.1.50"),
        )
        val validatedCell = PhysicalNetworkCandidate(
            handle = 2002L,
            transport = PhysicalTransport.CELLULAR,
            validated = true,
            captivePortal = false,
            notMetered = false,
            ipv4Addresses = listOf("10.88.1.5"),
        )

        // Without kernel probe, validated 5G beats captive/unvalidated Wi-Fi.
        assertEquals(
            2002L,
            selectBestPhysicalCandidate(
                candidates = listOf(captiveWifi, validatedCell),
                kernelDefaultLocalAddr = null,
                preferredHandle = 2001L,
            )?.handle,
        )

        // Equal-score dual-SIM cellular networks stay pinned to preferredHandle (no tie flapping).
        val sim1 = PhysicalNetworkCandidate(
            handle = 3001L,
            transport = PhysicalTransport.CELLULAR,
            validated = true,
            captivePortal = false,
            notMetered = false,
            ipv4Addresses = listOf("10.1.1.1"),
        )
        val sim2 = PhysicalNetworkCandidate(
            handle = 3002L,
            transport = PhysicalTransport.CELLULAR,
            validated = true,
            captivePortal = false,
            notMetered = false,
            ipv4Addresses = listOf("10.2.2.2"),
        )
        assertEquals(
            3002L,
            selectBestPhysicalCandidate(
                candidates = listOf(sim1, sim2),
                kernelDefaultLocalAddr = null,
                preferredHandle = 3002L,
            )?.handle,
        )
        assertEquals(
            3001L,
            selectBestPhysicalCandidate(
                candidates = listOf(sim2, sim1),
                kernelDefaultLocalAddr = null,
                preferredHandle = 3001L,
            )?.handle,
        )

        // Single candidate returns even when unvalidated (e.g. offline/restricted campus network).
        assertEquals(
            2001L,
            selectBestPhysicalCandidate(
                candidates = listOf(captiveWifi),
                kernelDefaultLocalAddr = null,
                preferredHandle = null,
            )?.handle,
        )
        assertNull(selectBestPhysicalCandidate(emptyList(), null, null))
    }

    @Test
    fun stateMachineDetectsInPlaceIpv4ReplacementWithoutSpuriousSlaacIpv6Resets() {
        val sm = UnderlyingNetworkStateMachine()

        // 1. Seed initial dual-stack Wi-Fi network 1011.
        sm.seedInitial(
            UnderlyingNetworkSnapshot(
                handle = 1011L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.10"),
                globalIpv6Addresses = listOf("2001:db8:1::10"),
            ),
        )

        // 2. Harmless SLAAC privacy IPv6 rotation on same handle while IPv4 is unchanged -> NO reset!
        val slaacUpdate = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 1011L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.10"),
                globalIpv6Addresses = listOf("2001:db8:1::10", "2001:db8:1::99"),
            ),
            source = "best-link-properties",
        )
        assertFalse(slaacUpdate.shouldResetCore)
        assertFalse(slaacUpdate.adoptNetwork)
        assertNull(slaacUpdate.notifyHostReason)

        // 3. DHCP lease rebind / roaming replaces IPv4 in place on same handle -> MUST reset core!
        val dhcpRebind = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 1011L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.42"),
                globalIpv6Addresses = listOf("2001:db8:1::10", "2001:db8:1::99"),
            ),
            source = "best-link-properties",
        )
        assertTrue(dhcpRebind.shouldResetCore)
        assertTrue(dhcpRebind.syncInterfaceAndDns)
        assertEquals("vpn-underlying-ip-change", dhcpRebind.notifyHostReason)

        // 4. Repeat reconcile with the new IPv4 is a clean no-op.
        val repeatReconcile = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 1011L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.42"),
                globalIpv6Addresses = listOf("2001:db8:1::10", "2001:db8:1::99"),
            ),
            source = "periodic-reconcile",
        )
        assertFalse(repeatReconcile.shouldResetCore)
        assertFalse(repeatReconcile.syncInterfaceAndDns)
    }

    @Test
    fun stateMachineHandlesInitialEmptyIpThenFirstIpAndIpv6OnlyReplacement() {
        val sm = UnderlyingNetworkStateMachine()

        // Network initially discovered before LinkProperties arrived (empty IPs).
        val firstSeen = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 4001L,
                interfaceName = "",
                dnsServers = emptyList(),
                hasLinkProperties = false,
            ),
            source = "best-available",
        )
        assertTrue(firstSeen.adoptNetwork)
        assertFalse(firstSeen.shouldResetCore) // first startup network

        // First LinkProperties populates IPv4 -> must NOT count as an IP replacement reset.
        val firstLp = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 4001L,
                interfaceName = "rmnet_data0",
                dnsServers = listOf("198.51.100.53"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("198.51.100.20"),
            ),
            source = "best-link-properties",
        )
        assertFalse(firstLp.shouldResetCore)
        assertTrue(firstLp.syncInterfaceAndDns)

        // IPv6-only network switches completely to a new prefix (zero overlap) -> MUST reset core.
        val smV6Only = UnderlyingNetworkStateMachine()
        smV6Only.seedInitial(
            UnderlyingNetworkSnapshot(
                handle = 5001L,
                interfaceName = "rmnet_data2",
                dnsServers = listOf("2001:db8:53::1"),
                hasLinkProperties = true,
                ipv4Addresses = emptyList(),
                globalIpv6Addresses = listOf("2001:db8:2::1"),
            ),
        )
        val v6Replaced = smV6Only.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 5001L,
                interfaceName = "rmnet_data2",
                dnsServers = listOf("2001:db8:53::1"),
                hasLinkProperties = true,
                ipv4Addresses = emptyList(),
                globalIpv6Addresses = listOf("2001:db8:3::1"),
            ),
            source = "best-link-properties",
        )
        assertTrue(v6Replaced.shouldResetCore)
        assertEquals("vpn-underlying-ip-change", v6Replaced.notifyHostReason)
    }

    @Test
    fun extractUsablePhysicalAddressesFiltersTunnelLoopbackLinkLocalAndUla() {
        val (v4, v6) = extractUsablePhysicalAddresses(
            addresses = listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("0.0.0.0"),
                InetAddress.getByName("169.254.1.2"),
                InetAddress.getByName("172.19.0.1"),
                InetAddress.getByName("172.19.0.2"),
                InetAddress.getByName("192.0.2.10"),
                InetAddress.getByName("192.0.2.10"),
                InetAddress.getByName("::1"),
                InetAddress.getByName("fe80::1"),
                InetAddress.getByName("fc00::1"),
                InetAddress.getByName("fdfe:dcba:9876::1"),
                InetAddress.getByName("2001:db8:1::1"),
            ),
            isGlobalIpv6 = HacBoxVpnService::isGlobalUnicastIpv6,
        )
        assertEquals(listOf("192.0.2.10"), v4)
        assertEquals(1, v6.size)
        assertEquals(
            InetAddress.getByName("2001:db8:1::1"),
            InetAddress.getByName(v6[0]),
        )
    }

    @Test
    fun additiveSecondaryIpv4AliasDoesNotTriggerGlobalCoreReset() {
        val sm = UnderlyingNetworkStateMachine()
        sm.seedInitial(
            UnderlyingNetworkSnapshot(
                handle = 6001L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.10"),
                globalIpv6Addresses = listOf("2001:db8:1::1"),
            ),
        )

        // Adding a secondary IPv4 alias while primary 192.0.2.10 stays intact must NOT reset core.
        val addedAlias = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 6001L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.10", "192.0.2.11"),
                globalIpv6Addresses = listOf("2001:db8:1::1"),
            ),
            source = "best-link-properties",
        )
        assertFalse(addedAlias.shouldResetCore)
        assertNull(addedAlias.notifyHostReason)

        // Removing or replacing any existing IPv4 address MUST still trigger core reset.
        val replaced = sm.onPhysicalNetworkUpdate(
            UnderlyingNetworkSnapshot(
                handle = 6001L,
                interfaceName = "wlan0",
                dnsServers = listOf("192.0.2.1"),
                hasLinkProperties = true,
                ipv4Addresses = listOf("192.0.2.11", "192.0.2.42"),
                globalIpv6Addresses = listOf("2001:db8:1::1"),
            ),
            source = "best-link-properties",
        )
        assertTrue(replaced.shouldResetCore)
        assertEquals("vpn-underlying-ip-change", replaced.notifyHostReason)
    }

    @Test
    fun unmatchedKernelProbePreservesValidatedBestMatchingCellularOverWifi() {
        val wifi = PhysicalNetworkCandidate(
            handle = 7001L,
            transport = PhysicalTransport.WIFI,
            validated = true,
            captivePortal = false,
            notMetered = true,
            ipv4Addresses = listOf("203.0.113.50"),
            globalIpv6Addresses = listOf("2001:db8:1::1"),
        )
        val cell = PhysicalNetworkCandidate(
            handle = 7002L,
            transport = PhysicalTransport.CELLULAR,
            validated = true,
            captivePortal = false,
            notMetered = false,
            ipv4Addresses = emptyList(),
            globalIpv6Addresses = listOf("2001:db8:2::2"),
        )

        // Android LISTEN_FOR_BEST selected validated 5G (7002) while Wi-Fi (7001) coexists, and kernel
        // probe returned CLAT address 192.0.0.4 (absent from LinkProperties). Must keep 5G, NOT fall back to Wi-Fi!
        assertEquals(
            7002L,
            selectResolvedPhysicalCandidate(
                candidates = listOf(wifi, cell),
                kernelDefaultLocalAddr = "192.0.0.4",
                bestMatchingMode = true,
                activeBestHandle = 7002L,
                preferredHandle = 7001L,
            )?.handle,
        )

        // When kernel probe genuinely matches Wi-Fi's local address (203.0.113.50), Wi-Fi wins.
        assertEquals(
            7001L,
            selectResolvedPhysicalCandidate(
                candidates = listOf(wifi, cell),
                kernelDefaultLocalAddr = "203.0.113.50",
                bestMatchingMode = true,
                activeBestHandle = 7002L,
                preferredHandle = 7002L,
            )?.handle,
        )
    }

    @Test
    fun bestMatchingHandleTrackerEvictsReplacedNetworksWithoutOnLost() {
        val tracker = BestMatchingHandleTracker<String>()
        val sequence = listOf(
            1001L to "wifi-1",
            1002L to "cell-1",
            1003L to "wifi-2",
            1004L to "cell-2",
            1005L to "wifi-3",
        )
        for ((handle, label) in sequence) {
            assertFalse(tracker.onBestUpdate(handle, label, rankKey = 100))
            assertEquals(1, tracker.size())
            assertEquals(handle, tracker.activeHandle)
            assertEquals(label, tracker.activeNetwork)
            assertEquals(listOf(label), tracker.snapshot())
        }

        // Duplicate update with identical handle + rankKey is deduplicated without growing the map.
        assertTrue(tracker.onBestUpdate(1005L, "wifi-3", rankKey = 100))
        assertEquals(1, tracker.size())

        // Delayed onLost for an already-evicted handle must NOT disturb the active handle.
        assertFalse(tracker.onLost(1002L))
        assertEquals(1, tracker.size())
        assertEquals(1005L, tracker.activeHandle)

        // Updating rankKey on active handle updates in place without eviction or growth.
        assertFalse(tracker.onBestUpdate(1005L, "wifi-3-updated", rankKey = 101))
        assertEquals(1, tracker.size())
        assertEquals(listOf("wifi-3-updated"), tracker.snapshot())

        // onLost on the active handle clears cleanly.
        assertTrue(tracker.onLost(1005L))
        assertEquals(0, tracker.size())
        assertNull(tracker.activeHandle)
        assertNull(tracker.activeNetwork)
        assertTrue(tracker.snapshot().isEmpty())
    }

    @Test
    fun dualStackRenumberingIgnoresPrivacyRotationButDetectsPrefixLoss() {
        val sm = UnderlyingNetworkStateMachine()
        val dual = UnderlyingNetworkSnapshot(
            handle = 10L,
            interfaceName = "cell0",
            hasLinkProperties = true,
            ipv4Addresses = listOf("192.0.2.10"),
            globalIpv6Addresses = listOf("2001:db8:1:1::1"),
        )
        sm.seedInitial(dual)
        fun change(vararg addresses: String) =
            sm.onPhysicalNetworkUpdate(dual.copy(globalIpv6Addresses = addresses.toList()), "test")

        val rotation = change("2001:db8:1:1::2")
        assertFalse(rotation.shouldResetCore)
        assertTrue(rotation.syncInterfaceAndDns)
        assertFalse(change("2001:db8:1:1::2", "2001:db8:1:2::3").shouldResetCore)
        assertFalse(change("2001:db8:1:1::2").shouldResetCore)
        assertFalse(change("2001:db8:1:1::2", "2001:db8:1:2::3").shouldResetCore)
        assertTrue(change("2001:db8:1:2::3").shouldResetCore)
        assertFalse(change("2001:db8:1:2::3").shouldResetCore)
        assertTrue(change("2001:db8:1:3::1").shouldResetCore)
        val partial = dual.copy(hasLinkProperties = false, globalIpv6Addresses = emptyList())
        assertFalse(sm.onPhysicalNetworkUpdate(partial, "capabilities").shouldResetCore)
        assertTrue(change().shouldResetCore)
        assertFalse(change().shouldResetCore)
        assertFalse(change("2001:db8:1:4::1").shouldResetCore)
    }

    @Test
    fun sameHandleCellularResumeOnlyReleasesIdleSocketsOnce() {
        val sm = UnderlyingNetworkStateMachine()
        val cell = UnderlyingNetworkSnapshot(
            handle = 11L,
            interfaceName = "cell0",
            hasLinkProperties = true,
            ipv4Addresses = listOf("192.0.2.11"),
            cellularSuspended = false,
        )
        sm.seedInitial(cell)
        fun event(snapshot: UnderlyingNetworkSnapshot) = sm.onPhysicalNetworkUpdate(snapshot, "capabilities")
        assertFalse(event(cell).closeIdleConnections)
        assertFalse(event(cell.copy(cellularSuspended = true)).shouldResetCore)
        assertFalse(event(cell.copy(cellularSuspended = null)).closeIdleConnections)
        val resumed = event(cell)
        assertTrue(resumed.closeIdleConnections)
        assertFalse(resumed.shouldResetCore)
        assertFalse(resumed.adoptNetwork)
        assertFalse(event(cell).closeIdleConnections)

        event(cell.copy(cellularSuspended = true))
        val changed = event(cell.copy(ipv4Addresses = listOf("192.0.2.12")))
        assertTrue(changed.shouldResetCore)
        assertFalse(changed.closeIdleConnections)
        event(cell.copy(cellularSuspended = true))
        val replacement = event(cell.copy(handle = 12L))
        assertTrue(replacement.shouldResetCore)
        assertFalse(replacement.closeIdleConnections)
    }
}
