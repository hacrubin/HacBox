package com.hacrubin.hacbox.ui.components

import androidx.compose.ui.graphics.vector.PathParser
import com.hacrubin.hacbox.data.repo.EgressIpInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CountryLandmarkArtTest {
    @Test
    fun equivalentRegionsShareTheSameSceneKey() {
        assertEquals("GB", panoramicSceneKey(" uk "))
        assertEquals("WORLD", panoramicSceneKey(""))
        assertEquals("WORLD", panoramicSceneKey("ZZ"))
        ALL_PANORAMIC_SCENES.forEach { (region, scene) ->
            assertEquals(scene.key, panoramicSceneKey(region))
        }
    }


    @Test
    fun allPanoramicSceneSvgPathsParseCleanly() {
        assertTrue(ALL_PANORAMIC_SCENES.size >= 20)
        for ((code, spec) in ALL_PANORAMIC_SCENES) {
            val layers = listOf(
                "clouds" to spec.clouds,
                "far" to spec.far,
                "snow" to spec.snow,
                "mid" to spec.mid,
                "front" to spec.front,
                "detail" to spec.detail,
                "accent" to spec.accent,
            )
            for ((layerName, d) in layers) {
                if (d.isBlank()) continue
                val nodes = PathParser().parsePathString(d).toNodes()
                assertTrue("Scene $code layer $layerName parsed empty", nodes.isNotEmpty())
            }
        }
    }

    @Test
    fun countryCodeResolutionAndNameInferenceWork() {
        assertEquals("JP", panoramicSceneFor("JP").key)
        assertEquals("HK", panoramicSceneFor("HK").key)
        assertEquals("GB", panoramicSceneFor("UK").key)
        assertEquals("SE", panoramicSceneFor("SE").key)
        assertEquals("TH", panoramicSceneFor("TH").key)
        assertEquals("WORLD", panoramicSceneFor("NO").key)
        assertEquals("WORLD", panoramicSceneFor("VN").key)
        assertEquals("WORLD", panoramicSceneFor("ZZ").key)
        assertEquals("JP", inferCountryCodeFromNodeName("[日本] VMess"))
        assertEquals("HK", inferCountryCodeFromNodeName("🇭🇰 香港 IPLC"))
        assertEquals("SG", inferCountryCodeFromNodeName("Singapore 01"))
    }

    @Test
    fun resolveLandmarkCountryCodePreventsProxyBleedOnDisconnect() {
        val hkProxy = EgressIpInfo(ip = "198.51.100.1", countryCode = "HK", isDirect = false)
        val cnDirect = EgressIpInfo(ip = "203.0.113.2", countryCode = "CN", isDirect = true)

        // Connected via proxy: live proxy country wins, otherwise infer from active exit node name.
        assertEquals("HK", resolveLandmarkCountryCode(hkProxy, "香港A01", useProxyExit = true, lastDirectCountryCode = "CN"))
        assertEquals("JP", resolveLandmarkCountryCode(null, "东京 01", useProxyExit = true, lastDirectCountryCode = "CN"))
        // Connected via proxy while stale direct IP is still present: ignore stale direct, infer proxy node.
        assertEquals("HK", resolveLandmarkCountryCode(cnDirect, "香港A01", useProxyExit = true, lastDirectCountryCode = "CN"))

        // Disconnected / direct mode: never fall back to proxy node name or stale proxy IP.
        assertEquals("CN", resolveLandmarkCountryCode(null, "香港A01", useProxyExit = false, lastDirectCountryCode = "CN"))
        assertEquals("CN", resolveLandmarkCountryCode(hkProxy, "香港A01", useProxyExit = false, lastDirectCountryCode = "CN"))
        assertEquals("CN", resolveLandmarkCountryCode(cnDirect, "香港A01", useProxyExit = false, lastDirectCountryCode = ""))
        // Cold-start disconnected with no known direct country yet stays blank instead of showing proxy node.
        assertEquals("", resolveLandmarkCountryCode(null, "香港A01", useProxyExit = false, lastDirectCountryCode = ""))
    }

    @Test
    fun taiwanUsesNeutralBadgeWhileKeepingLandmarkInference() {
        assertFalse("TW must render as neutral region badge, not vector flag", "TW" in VECTOR_FLAG_CODES)
        assertEquals("TW", isoToFlagEmoji("TW"))
        assertEquals("TW", isoToFlagEmoji(" tw "))
        assertEquals("TW", inferCountryCodeFromNodeName("${TW_FLAG_EMOJI} 专线 01"))
        assertEquals("TW", panoramicSceneFor("TW").key)

        assertEquals("🇭🇰 香港 01", neutralizeRegionFlagsForDisplay("🇭🇰 香港 01"))
        assertEquals("TW 台湾 01", neutralizeRegionFlagsForDisplay("${TW_FLAG_EMOJI} 台湾 01"))
        assertEquals("TW 台湾01", neutralizeRegionFlagsForDisplay("${TW_FLAG_EMOJI}台湾01"))
        assertEquals("🇭🇰→TW 专线", neutralizeRegionFlagsForDisplay("🇭🇰→${TW_FLAG_EMOJI} 专线"))
        assertEquals("台湾 01", stripMatchingLeadingTwFlag("${TW_FLAG_EMOJI} 台湾 01", "TW"))
        assertEquals("${TW_FLAG_EMOJI} 台湾 01", stripMatchingLeadingTwFlag("${TW_FLAG_EMOJI} 台湾 01", "HK"))
    }
}
