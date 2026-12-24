package com.hacrubin.hacbox.data.model

import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunNetworkUtilsTest {

    @Test
    fun parseTunInet4And6ValidateAndDerivePeerDns() {
        val v4 = TunNetworkUtils.parseTunInet4("172.19.0.1/30")
        assertNotNull(v4)
        assertEquals("172.19.0.1", v4!!.hostAddress)
        assertEquals(30, v4.prefixLen)
        assertEquals("172.19.0.2", v4.dnsServer)
        assertEquals("172.19.0.0/30", v4.networkPrefix.cidrText)

        val customV4 = TunNetworkUtils.parseTunInet4("10.88.0.2/30")
        assertNotNull(customV4)
        assertEquals("10.88.0.1", customV4!!.dnsServer)

        // Invalid IPv4 TUN addresses
        for (bad in listOf("", "172.19.0.1", "172.19.0.0/30", "172.19.0.3/30", "172.19.0.1/31", "172.19.0.1/7", "127.0.0.1/24", "224.0.0.1/24", "0.0.0.1/24", "not-an-ip/30")) {
            assertNull("expected invalid TUN IPv4: $bad", TunNetworkUtils.parseTunInet4(bad))
        }

        val v6 = TunNetworkUtils.parseTunInet6("fdfe:dcba:9876::1/126")
        assertNotNull(v6)
        assertEquals(126, v6!!.prefixLen)
        assertEquals("fdfe:dcba:9876::2", v6.dnsServer)

        // Invalid IPv6 TUN addresses
        for (bad in listOf("", "::/126", "::1/126", "ff02::1/126", "fdfe:dcba:9876::/126", "fdfe:dcba:9876::1/127", "fdfe:dcba:9876::1/48")) {
            assertNull("expected invalid TUN IPv6: $bad", TunNetworkUtils.parseTunInet6(bad))
        }
    }

    @Test
    fun bypassRoutePlanCarvesTunFakeIpAndTailscaleExactly() {
        val tunV4 = TunNetworkUtils.resolveTunInet4("172.19.0.1/30")
        val tunV6 = TunNetworkUtils.resolveTunInet6("fdfe:dcba:9876::1/126")

        // Include FakeIP (198.18.0.0/15, fc00::/7) and Tailscale (100.64.0.0/10) aggressively in user list
        val aggressive = "10.0.0.0/8, 100.64.0.0/10, 172.16.0.0/12, 192.168.0.0/16, 198.18.0.0/15, fc00::/7, fe80::/10"

        val planTsOn = TunNetworkUtils.buildBypassRoutePlan(
            rawCidrs = aggressive,
            tunV4 = tunV4,
            tunV6 = tunV6,
            tailscaleEnabled = true,
            computeLegacyComplementV4 = true,
        )

        // Verify exact IPv4 space partition: excluded + complement == 2^32 and zero overlap!
        val excludedCount = planTsOn.excludeV4.sumOf { 1L shl (32 - it.prefixLen) }
        val complementCount = planTsOn.complementRoutesV4.sumOf { 1L shl (32 - it.prefixLen) }
        assertEquals(1L shl 32, excludedCount + complementCount)

        fun containsV4(prefixes: List<TunNetworkUtils.Ipv4Prefix>, ipStr: String): Boolean {
            val parts = ipStr.split('.').map { it.toLong() }
            val ip = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
            return prefixes.any { p ->
                val mask = if (p.prefixLen == 0) 0L else (0xFFFF_FFFFL shl (32 - p.prefixLen)) and 0xFFFF_FFFFL
                (ip and mask) == p.network
            }
        }

        // Protected IPv4 addresses MUST NOT be excluded
        assertFalse(containsV4(planTsOn.excludeV4, "172.19.0.1"))
        assertFalse(containsV4(planTsOn.excludeV4, "172.19.0.2"))
        assertFalse(containsV4(planTsOn.excludeV4, "198.18.0.1"))
        assertFalse(containsV4(planTsOn.excludeV4, "100.100.100.100"))
        // And MUST be present in Android < 13 complement TUN routes
        assertTrue(containsV4(planTsOn.complementRoutesV4, "172.19.0.1"))
        assertTrue(containsV4(planTsOn.complementRoutesV4, "172.19.0.2"))
        assertTrue(containsV4(planTsOn.complementRoutesV4, "198.18.0.1"))
        assertTrue(containsV4(planTsOn.complementRoutesV4, "100.100.100.100"))
        assertTrue(containsV4(planTsOn.complementRoutesV4, "8.8.8.8"))

        // Non-protected private IPs MUST be excluded
        assertTrue(containsV4(planTsOn.excludeV4, "10.0.0.1"))
        assertTrue(containsV4(planTsOn.excludeV4, "172.16.0.1"))
        assertTrue(containsV4(planTsOn.excludeV4, "172.20.0.1"))
        assertTrue(containsV4(planTsOn.excludeV4, "192.168.1.1"))

        // When Tailscale is OFF, 100.64.0.0/10 IS excluded
        val planTsOff = TunNetworkUtils.buildBypassRoutePlan(
            rawCidrs = aggressive,
            tunV4 = tunV4,
            tunV6 = tunV6,
            tailscaleEnabled = false,
            computeLegacyComplementV4 = false,
        )
        assertTrue(containsV4(planTsOff.excludeV4, "100.64.0.5"))
    }

    @Test
    fun singBoxBuilderUsesCustomTunAddressesAndTunIpv6Toggle() {
        val cfg = ProxyConfig(protocol = ProxyProtocol.VLESS, server = "1.1.1.1", serverPort = 443, uuid = "00000000-0000-0000-0000-000000000001")
        val customSettings = AppSettings(
            serviceMode = ServiceMode.VPN,
            ipv6Mode = Ipv6Mode.ENABLE,
            tunIpv6Enabled = true,
            tunInet4Address = "10.99.0.1/30",
            tunInet6Address = "fd00:1234:5678::1/126",
            tunMtu = 1500,
        )
        val builtWithV6 = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(cfg, customSettings, emptyList(), underlyingIpv6Available = true),
        ).jsonObject
        val tunIn = builtWithV6["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "tun-in" }.jsonObject
        val addrs = tunIn["address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("10.99.0.1/30", "fd00:1234:5678::1/126"), addrs)
        assertEquals("1500", tunIn["mtu"]!!.jsonPrimitive.content)

        val builtNoTunV6 = Json.parseToJsonElement(
            SingBoxConfigBuilder.buildRuntimeConfig(
                cfg,
                customSettings.copy(tunIpv6Enabled = false),
                emptyList(),
                underlyingIpv6Available = true,
            ),
        ).jsonObject
        val tunInNoV6 = builtNoTunV6["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "tun-in" }.jsonObject
        val addrsNoV6 = tunInNoV6["address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("10.99.0.1/30"), addrsNoV6)
    }
}
