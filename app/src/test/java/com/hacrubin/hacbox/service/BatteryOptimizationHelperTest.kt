package com.hacrubin.hacbox.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryOptimizationHelperTest {

    @Test
    fun xiaomiDeviceDetectionMatchesXiaomiBrands() {
        assertTrue(BatteryOptimizationHelper.isXiaomiDevice(manufacturer = "Xiaomi", brand = "Xiaomi"))
        assertTrue(BatteryOptimizationHelper.isXiaomiDevice(manufacturer = "Xiaomi", brand = "Redmi"))
        assertTrue(BatteryOptimizationHelper.isXiaomiDevice(manufacturer = "XIAOMI", brand = "POCO"))
        assertFalse(BatteryOptimizationHelper.isXiaomiDevice(manufacturer = "Google", brand = "google"))
        assertFalse(BatteryOptimizationHelper.isXiaomiDevice(manufacturer = "samsung", brand = "samsung"))
    }

    @Test
    fun parseNoRestrictionPackagesTrimsAndDeduplicates() {
        val parsed = BatteryOptimizationHelper.parseNoRestrictionPackages(
            " com.example.a , com.hacrubin.hacbox, ,com.example.b ",
        )
        assertEquals(setOf("com.example.a", "com.hacrubin.hacbox", "com.example.b"), parsed)
        assertTrue(BatteryOptimizationHelper.parseNoRestrictionPackages(null).isEmpty())
        assertTrue(BatteryOptimizationHelper.parseNoRestrictionPackages("   ").isEmpty())
    }

    @Test
    fun resolveIgnoredStateRespectsPowerKeeperWhenPresentAndFallsBackOnAosp() {
        // Standard Android follows PowerManager
        assertTrue(
            BatteryOptimizationHelper.resolveIgnoredState(
                xiaomiDevice = false,
                xiaomiNoRestrictRaw = null,
                packageName = "com.hacrubin.hacbox",
                powerManagerIgnored = true,
            ),
        )
        assertFalse(
            BatteryOptimizationHelper.resolveIgnoredState(
                xiaomiDevice = false,
                xiaomiNoRestrictRaw = "com.hacrubin.hacbox",
                packageName = "com.hacrubin.hacbox",
                powerManagerIgnored = false,
            ),
        )

        // Xiaomi MIUI/HyperOS with PowerKeeper setting present trusts MILLET_NO_RESTRICT_APP
        assertFalse(
            BatteryOptimizationHelper.resolveIgnoredState(
                xiaomiDevice = true,
                xiaomiNoRestrictRaw = "com.other.app",
                packageName = "com.hacrubin.hacbox",
                powerManagerIgnored = true,
            ),
        )
        assertTrue(
            BatteryOptimizationHelper.resolveIgnoredState(
                xiaomiDevice = true,
                xiaomiNoRestrictRaw = "com.other.app,com.hacrubin.hacbox",
                packageName = "com.hacrubin.hacbox",
                powerManagerIgnored = false,
            ),
        )

        // Xiaomi hardware running AOSP ROM (MILLET_NO_RESTRICT_APP == null) falls back to PowerManager
        assertTrue(
            BatteryOptimizationHelper.resolveIgnoredState(
                xiaomiDevice = true,
                xiaomiNoRestrictRaw = null,
                packageName = "com.hacrubin.hacbox",
                powerManagerIgnored = true,
            ),
        )
    }

    @Test
    fun plannedLaunchOrderFollowsOemAndCurrentExemptionState() {
        assertEquals(
            listOf(
                BatteryOptimizationHelper.LaunchTarget.REQUEST_EXEMPTION_DIALOG,
                BatteryOptimizationHelper.LaunchTarget.OPTIMIZATION_LIST,
                BatteryOptimizationHelper.LaunchTarget.APP_DETAILS,
            ),
            BatteryOptimizationHelper.plannedLaunchOrder(xiaomiDevice = false, currentlyIgnored = false),
        )
        assertEquals(
            listOf(
                BatteryOptimizationHelper.LaunchTarget.OPTIMIZATION_LIST,
                BatteryOptimizationHelper.LaunchTarget.APP_DETAILS,
            ),
            BatteryOptimizationHelper.plannedLaunchOrder(xiaomiDevice = false, currentlyIgnored = true),
        )
        assertEquals(
            listOf(
                BatteryOptimizationHelper.LaunchTarget.XIAOMI_POWERKEEPER,
                BatteryOptimizationHelper.LaunchTarget.REQUEST_EXEMPTION_DIALOG,
                BatteryOptimizationHelper.LaunchTarget.OPTIMIZATION_LIST,
                BatteryOptimizationHelper.LaunchTarget.APP_DETAILS,
            ),
            BatteryOptimizationHelper.plannedLaunchOrder(xiaomiDevice = true, currentlyIgnored = false),
        )
        assertEquals(
            listOf(
                BatteryOptimizationHelper.LaunchTarget.XIAOMI_POWERKEEPER,
                BatteryOptimizationHelper.LaunchTarget.OPTIMIZATION_LIST,
                BatteryOptimizationHelper.LaunchTarget.APP_DETAILS,
            ),
            BatteryOptimizationHelper.plannedLaunchOrder(xiaomiDevice = true, currentlyIgnored = true),
        )
    }
}
