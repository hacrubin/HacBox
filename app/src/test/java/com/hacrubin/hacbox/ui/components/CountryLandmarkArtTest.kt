package com.hacrubin.hacbox.ui.components

import androidx.compose.ui.graphics.vector.PathParser
import org.junit.Assert.assertEquals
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
}
