package com.hacrubin.hacbox.ui.components

import android.util.LruCache
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import com.hacrubin.hacbox.data.repo.EgressIpInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Resolves the landmark country code for the active route:
 * - Uses live egress country when it matches the current proxy/direct route.
 * - Falls back to proxy node name ONLY while actually routing via a proxy exit.
 * - Falls back to the last verified direct country while disconnected or in direct mode,
 *   so disconnecting never keeps the previous proxy landmark frozen until direct IP probe returns.
 */
internal fun resolveLandmarkCountryCode(
    egressInfo: EgressIpInfo?,
    exitNodeName: String?,
    useProxyExit: Boolean,
    lastDirectCountryCode: String,
): String {
    val live = egressInfo?.countryCode.orEmpty().trim().uppercase()
    val liveMatchesRoute = egressInfo != null && egressInfo.isDirect == !useProxyExit
    val cachedDirect = lastDirectCountryCode.trim().uppercase()
    return when {
        liveMatchesRoute && live.length == 2 -> live
        useProxyExit -> inferCountryCodeFromNodeName(exitNodeName)
        cachedDirect.length == 2 -> cachedDirect
        else -> ""
    }
}

/**
 * Full-width multi-layer panoramic architectural skyline renderer on a normalized 420x180 canvas.
 * Bottom y=150..180 forms a continuous foundation band designed to overlap smoothly behind the
 * rounded 28.dp top sheet of LandmarkDashboardBody with zero visual gap.
 * Adapts seamlessly to all 8 Prism accent themes, Material You, Light, Dark, and Pure Black OLED.
 */
@Composable
fun CountryLandmarkArt(
    countryCode: String,
    resolving: Boolean,
    accentColor: Color,
    isDark: Boolean,
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    val code = countryCode.trim().uppercase()
    val key = panoramicSceneKey(code)
    val holdWhileResolving = resolving && code.isBlank()
    var lastDisplayed by remember { mutableStateOf<CompiledPanoramicScene?>(null) }
    // Synchronous cache lookup eliminates the 1-2 frame async lag when switching between cached cities.
    val syncHit = if (code.isBlank() && lastDisplayed != null) {
        null
    } else {
        sceneCache.get(key)
    }
    val asyncCompiled by produceState(
        initialValue = syncHit ?: lastDisplayed,
        key1 = key,
        key2 = holdWhileResolving,
    ) {
        if (holdWhileResolving && value != null) return@produceState
        if (value?.scene?.key == key) return@produceState
        if (value != null && code.isBlank()) {
            delay(240L)
        }
        value = sceneCache.get(key) ?: withContext(Dispatchers.Default) {
            compileScene(panoramicSceneFor(key)).also { sceneCache.put(key, it) }
        }
    }
    val current = when {
        holdWhileResolving && lastDisplayed != null -> lastDisplayed
        syncHit != null -> syncHit
        asyncCompiled?.scene?.key == key -> asyncCompiled
        else -> lastDisplayed ?: asyncCompiled
    } ?: return
    if (current !== lastDisplayed) {
        SideEffect { lastDisplayed = current }
    }
    val connectedIntensity by animateFloatAsState(
        targetValue = if (connected) 1f else 0.78f,
        animationSpec = tween(280),
        label = "landmarkConnectedIntensity",
    )
    Crossfade(
        targetState = current,
        modifier = modifier,
        animationSpec = tween(280),
        label = "panoramicLandmarkCrossfade",
    ) { compiled ->
        LandmarkCanvas(compiled, accentColor, isDark, connectedIntensity)
    }
}

@Composable
private fun LandmarkCanvas(
    compiled: CompiledPanoramicScene,
    accentColor: Color,
    isDark: Boolean,
    connectedIntensity: Float,
) {
    val scene = compiled.scene

    val glowColor = accentColor.copy(alpha = (if (isDark) 0.22f else 0.13f) * connectedIntensity)
    val sunColor = if (isDark) Color(0xFFBBD9FF).copy(alpha = 0.24f) else Color.White.copy(alpha = 0.84f)
    val cloudColor = if (isDark) Color.White.copy(alpha = 0.11f) else Color.White.copy(alpha = 0.72f)
    val farColor = accentColor.copy(alpha = (if (isDark) 0.16f else 0.12f) * connectedIntensity)
    val midColor = accentColor.copy(alpha = (if (isDark) 0.28f else 0.22f) * connectedIntensity)
    val frontColor = accentColor.copy(alpha = (if (isDark) 0.60f else 0.50f) * connectedIntensity)
    val detailColor = if (isDark) Color(0xFFDCEEFF).copy(alpha = 0.54f) else Color.White.copy(alpha = 0.80f)
    val starColor = Color.White.copy(alpha = 0.28f)

    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f) return@Canvas

        // Bottom-aligned aspect-fill ("xMidYMax slice") so the skyline always spans full width
        // and anchors directly to y=h (overlapping cleanly behind the rounded sheet corners).
        val s = maxOf(w / 420f, h / 180f)
        val dx = (w - 420f * s) * 0.5f
        val dy = h - 180f * s

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glowColor, Color.Transparent),
                center = Offset(w * 0.50f, h * 0.44f),
                radius = maxOf(w * 0.52f, h * 0.85f),
            ),
            radius = maxOf(w * 0.52f, h * 0.85f),
            center = Offset(w * 0.50f, h * 0.44f),
        )

        withTransform({
            translate(left = dx, top = dy)
            scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
        }) {
            if (isDark) {
                drawCircle(starColor, radius = 1.2f, center = Offset(52f, 20f))
                drawCircle(starColor, radius = 0.9f, center = Offset(112f, 14f))
                drawCircle(starColor, radius = 1.1f, center = Offset(198f, 22f))
                drawCircle(starColor, radius = 0.9f, center = Offset(264f, 16f))
                drawCircle(starColor, radius = 1.2f, center = Offset(382f, 24f))
            }

            // Soft celestial disc + atmospheric outer halo
            val sunCenter = Offset(scene.sunX, scene.sunY)
            drawCircle(sunColor.copy(alpha = sunColor.alpha * 0.30f), radius = scene.sunR * 1.9f, center = sunCenter)
            drawCircle(sunColor, radius = scene.sunR, center = sunCenter)

            // Stylized architectural sky clouds
            compiled.clouds?.let { drawPath(it, cloudColor, style = Fill) }

            // Layer 1: Distant geographic terrain (mountains, bays, ridges)
            drawPath(compiled.far, farColor, style = Fill)
            compiled.snow?.let { drawPath(it, detailColor.copy(alpha = (detailColor.alpha * 1.15f).coerceAtMost(0.95f)), style = Fill) }

            // Layer 2: Midground city skyline silhouettes
            drawPath(compiled.mid, midColor, style = Fill)

            // Layer 3: Foreground hero architectural landmarks & waterfront skyline
            drawPath(compiled.front, frontColor, style = Fill)

            // Layer 4: Illuminated windows, structural lattice cutouts, arches & facade lines
            compiled.detail?.let { drawPath(it, detailColor, style = Fill) }

            // Optional crisp dark-on-light foreground accent (e.g. Big Ben clock hands)
            compiled.accent?.let { drawPath(it, frontColor, style = Fill) }
        }
    }
}

internal data class PanoramicSceneSpec(
    val key: String,
    val sunX: Float,
    val sunY: Float,
    val sunR: Float,
    val clouds: String,
    val far: String,
    val snow: String = "",
    val mid: String,
    val front: String,
    val detail: String = "",
    val accent: String = "",
)

private val sceneCache = LruCache<String, CompiledPanoramicScene>(3)

internal fun clearCountryLandmarkCache() {
    sceneCache.evictAll()
}

private class CompiledPanoramicScene(
    val scene: PanoramicSceneSpec,
    val clouds: Path?,
    val far: Path,
    val snow: Path?,
    val mid: Path,
    val front: Path,
    val detail: Path?,
    val accent: Path?,
)

private fun parseSvgPath(data: String, evenOdd: Boolean = false): Path {
    val path = PathParser().parsePathString(data).toPath()
    if (evenOdd) path.fillType = PathFillType.EvenOdd
    return path
}

private fun compileScene(spec: PanoramicSceneSpec): CompiledPanoramicScene = CompiledPanoramicScene(
    scene = spec,
    clouds = spec.clouds.takeIf { it.isNotBlank() }?.let { parseSvgPath(it) },
    far = parseSvgPath(spec.far),
    snow = spec.snow.takeIf { it.isNotBlank() }?.let { parseSvgPath(it) },
    mid = parseSvgPath(spec.mid, evenOdd = true),
    front = parseSvgPath(spec.front),
    detail = spec.detail.takeIf { it.isNotBlank() }?.let { parseSvgPath(it) },
    accent = spec.accent.takeIf { it.isNotBlank() }?.let { parseSvgPath(it) },
)

private fun winGrid(
    x: Float,
    y: Float,
    cols: Int,
    rows: Int,
    ww: Float,
    wh: Float,
    gx: Float,
    gy: Float,
): String = buildString {
    for (r in 0 until rows) {
        for (c in 0 until cols) {
            val px = x + c * (ww + gx)
            val py = y + r * (wh + gy)
            append("M").append(px).append(",").append(py)
                .append("h").append(ww).append("v").append(wh).append("h-").append(ww).append("z ")
        }
    }
}

private fun archRow(xs: IntArray, y: Float, rx: Float, ry: Float, bottomY: Float): String = buildString {
    val w = rx * 2f
    for (x in xs) {
        append("M").append(x).append(",").append(y)
            .append("A").append(rx).append(",").append(ry).append(" 0 0 1 ")
            .append(x + w).append(",").append(y)
            .append("V").append(bottomY).append("H").append(x).append("Z ")
    }
}

private const val CLOUDS_A =
    "M26,38h44a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -14,-3a6,6 0 0 0 -12,3h-10a4.5,4.5 0 0 0 0,9z " +
        "M272,28h38a4,4 0 0 0 0,-8h-6a6,6 0 0 0 -12,-3a5,5 0 0 0 -10,3h-10a4,4 0 0 0 0,8z"

private const val CLOUDS_B =
    "M118,32h46a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -15,-3a6,6 0 0 0 -12,3h-11a4.5,4.5 0 0 0 0,9z " +
        "M326,44h42a4,4 0 0 0 0,-8h-7a6.5,6.5 0 0 0 -13,-3a5.5,5.5 0 0 0 -11,3h-11a4,4 0 0 0 0,8z"

internal val ALL_PANORAMIC_SCENES: Map<String, PanoramicSceneSpec> by lazy {
    mapOf(
        // JP — Tokyo Tower, Mount Fuji with snowcap, Tokyo Skytree & Shinjuku skyline
        "JP" to PanoramicSceneSpec(
            key = "JP",
            sunX = 332f, sunY = 42f, sunR = 15f,
            clouds = "M24,42h46a5,5 0 0 0 0,-10h-8a8,8 0 0 0 -15,-4a7,7 0 0 0 -13,4h-10a5,5 0 0 0 0,10z " +
                "M170,28h36a4,4 0 0 0 0,-8h-6a6,6 0 0 0 -12,-3a5,5 0 0 0 -9,3h-9a4,4 0 0 0 0,8z " +
                "M356,56h42a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -13,-3a6,6 0 0 0 -11,3h-10a4.5,4.5 0 0 0 0,9z",
            far = "M0,180 L0,118 Q55,98 118,116 Q165,104 218,86 L252,48 Q266,34 278,34 L290,34 Q302,34 316,48 L368,104 Q396,108 420,100 L420,180 Z",
            snow = "M262,40 L278,34 L290,34 L306,40 L318,56 L305,52 L296,60 L285,51 L274,60 L264,51 L252,56 Z",
            mid = "M0,180 L0,132 L14,132 L14,116 L32,116 L32,126 L44,126 L44,104 L58,104 L58,122 L76,122 L76,112 L94,112 L94,128 L128,128 L128,114 L148,114 L148,100 L166,100 L166,118 L188,118 L188,126 L216,126 L216,112 L238,112 L238,128 L266,128 L266,116 L286,116 L286,126 L316,126 L316,110 L338,110 L338,124 L352,124 L356,74 L359,74 L359,46 L361,46 L361,74 L364,74 L368,124 L388,124 L388,108 L408,108 L408,122 L420,122 L420,180 Z",
            front = "M0,180 L0,144 L18,144 L18,128 L40,128 L40,140 L52,140 L52,180 Z " +
                "M138,180 L138,136 L154,136 L154,112 L174,112 L174,130 L194,130 L194,120 L214,120 L214,138 L244,138 L244,144 L274,144 L274,132 L294,132 L294,122 L316,122 L316,136 L340,136 L340,144 L376,144 L376,126 L398,126 L398,138 L420,138 L420,180 Z " +
                "M92.5,20 L95.5,20 L96.2,48 L99,48 L99,54 L97,54 L100.5,82 L106,82 L106,90 L103,90 C106.5,114 114,138 124,160 L124,180 L108,180 L108,158 C105,142 100,132 94,132 C88,132 83,142 80,158 L80,180 L64,180 L64,160 C74,138 81.5,114 85,90 L82,90 L82,82 L87.5,82 L91,54 L89,54 L89,48 L91.8,48 Z " +
                "M0,152 L420,152 L420,180 L0,180 Z",
            detail = "M92.5,58 L95.5,58 L97,78 L91,78 Z M89,94 L99,94 L102,118 L86,118 Z " +
                winGrid(22f, 133f, 3, 4, 3f, 2f, 2.5f, 3f) +
                winGrid(158f, 117f, 3, 6, 3f, 2.2f, 2.5f, 3.2f) +
                winGrid(198f, 125f, 3, 5, 3f, 2f, 2.5f, 3f) +
                winGrid(298f, 127f, 3, 5, 3.2f, 2f, 2.5f, 3f) +
                winGrid(380f, 131f, 3, 4, 3.2f, 2f, 2.5f, 3f),
        ),

        // HK — Victoria Peak, Bank of China Tower, IFC Two, ICC & Victoria Harbour
        "HK" to PanoramicSceneSpec(
            key = "HK",
            sunX = 342f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,104 Q56,74 128,88 Q186,62 252,78 Q318,68 378,94 L420,108 L420,180 Z",
            mid = "M0,180 L0,122 L20,122 L20,96 L38,96 L38,118 L54,118 L54,84 L74,84 L74,112 L94,112 L94,94 L112,94 L112,120 L146,120 L146,72 L152,72 L152,58 L155,58 L155,44 L157,44 L157,58 L160,58 L160,72 L166,72 L166,118 L244,118 L244,86 L264,86 L264,110 L282,110 L282,66 L306,66 L306,104 L326,104 L326,90 L346,90 L346,114 L368,114 L368,100 L392,100 L392,118 L420,118 L420,180 Z",
            front = "M0,180 L0,136 L26,136 L26,112 L52,112 L52,128 L78,128 L78,102 L104,102 L104,132 L134,132 L134,120 L158,120 L158,140 L176,140 L176,180 Z " +
                "M180,180 L180,98 L197,81 L197,56 L214,39 L231,26 L231,180 Z " +
                "M207,44 L207,18 L209.2,18 L209.2,44 Z M221,34 L221,13 L223.2,13 L223.2,34 Z " +
                "M252,180 L252,48 L258,48 L258,40 L264,40 L264,34 L278,34 L278,40 L284,40 L284,48 L290,48 L290,180 Z " +
                "M302,180 L302,118 L328,118 L328,104 L354,104 L354,132 Q374,122 394,132 L394,116 L420,116 L420,180 Z " +
                "M0,152 L420,152 L420,180 L0,180 Z",
            detail = "M182,100 L196,114 L196,116.5 L182,102.5 Z M196,100 L182,114 L182,116.5 L196,102.5 Z " +
                "M198,82 L213,97 L213,99.5 L198,84.5 Z M213,82 L198,97 L198,99.5 L213,84.5 Z " +
                "M198,102 L213,117 L213,119.5 L198,104.5 Z M213,102 L198,117 L198,119.5 L213,104.5 Z " +
                "M215,58 L229,72 L229,74.5 L215,60.5 Z M229,58 L215,72 L215,74.5 L229,60.5 Z " +
                "M215,82 L229,96 L229,98.5 L215,84.5 Z M229,82 L215,96 L215,98.5 L229,84.5 Z " +
                "M215,102 L229,116 L229,118.5 L215,104.5 Z M229,102 L215,116 L215,118.5 L229,104.5 Z " +
                "M196,56 h1.8 v94 h-1.8 z M213,39 h1.8 v111 h-1.8 z " +
                "M260,52 h2.2 v96 h-2.2 z M268,42 h2.2 v106 h-2.2 z M276,42 h2.2 v106 h-2.2 z M283,52 h2.2 v96 h-2.2 z " +
                winGrid(30f, 118f, 3, 5, 3.5f, 2.2f, 3f, 3.5f) +
                winGrid(82f, 108f, 3, 6, 3.5f, 2.2f, 3f, 3.5f) +
                winGrid(332f, 110f, 3, 6, 3.5f, 2.2f, 3f, 3.5f),
        ),

        // US — Golden Gate Bridge, Marin Headlands, Transamerica Pyramid & SF Bay skyline
        "US" to PanoramicSceneSpec(
            key = "US",
            sunX = 68f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,96 Q48,74 108,94 Q170,114 238,104 Q312,86 380,104 L420,112 L420,180 Z",
            mid = "M0,180 L0,134 Q60,126 120,136 L252,136 L252,114 L272,114 L272,126 L286,126 L296,46 L306,126 L318,126 L318,100 L338,100 L338,118 L348,118 L348,66 Q358,52 368,66 L368,116 L382,116 L382,94 L402,94 L402,116 L420,116 L420,180 Z",
            front = "M100,156 L100,48 L104,48 L104,40 L108,40 L108,156 Z M116,156 L116,40 L120,40 L120,48 L124,48 L124,156 Z " +
                "M104,54 H120 V61 H104 Z M102,74 H122 V82 H102 Z M101,96 H123 V104 H101 Z M96,144 H128 V158 H96 Z " +
                "M268,156 L268,48 L272,48 L272,40 L276,40 L276,156 Z M284,156 L284,40 L288,40 L288,48 L292,48 L292,156 Z " +
                "M272,54 H288 V61 H272 Z M270,74 H290 V82 H270 Z M269,96 H291 V104 H269 Z M264,144 H296 V158 H264 Z " +
                "M0,126 H420 V135 H0 Z " +
                "M0,121 Q58,114 108,45 L114,47 Q62,120 0,126 Z " +
                "M114,47 Q196,140 278,47 L282,45 Q196,148 110,45 Z " +
                "M282,45 Q346,114 420,121 L420,126 Q342,120 278,47 Z " +
                "M32,115 h2 v14 h-2 z M52,106 h2 v23 h-2 z M72,92 h2 v37 h-2 z M90,72 h2 v57 h-2 z " +
                "M138,76 h2 v53 h-2 z M158,96 h2 v33 h-2 z M178,108 h2 v21 h-2 z M196,112 h2 v17 h-2 z M214,108 h2 v21 h-2 z M234,96 h2 v33 h-2 z M254,76 h2 v53 h-2 z " +
                "M306,72 h2 v57 h-2 z M324,92 h2 v37 h-2 z M344,106 h2 v23 h-2 z M366,115 h2 v14 h-2 z " +
                "M0,150 L420,150 L420,180 L0,180 Z",
            detail = winGrid(10f, 129f, 28, 1, 7f, 2.5f, 7.5f, 0f) +
                winGrid(322f, 106f, 3, 4, 3f, 2f, 2.5f, 3f) +
                winGrid(353f, 72f, 3, 8, 2.8f, 2f, 2.4f, 3.5f) +
                winGrid(386f, 100f, 3, 4, 3f, 2f, 2.5f, 3f),
        ),

        // SG — Marina Bay Sands, ArtScience Museum, Supertrees & Singapore Flyer
        "SG" to PanoramicSceneSpec(
            key = "SG",
            sunX = 348f, sunY = 36f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,132 Q110,118 220,128 Q325,118 420,130 L420,180 Z",
            mid = "M0,180 L0,114 L20,114 L20,94 L40,94 L40,108 L56,108 L56,74 L78,74 L78,104 L96,104 L96,88 L114,88 L114,122 L320,122 L320,130 L420,130 L420,180 Z " +
                "M372,60 A33,33 0 1,0 372,126 A33,33 0 1,0 372,60 Z M372,65.5 A27.5,27.5 0 1,1 372,120.5 A27.5,27.5 0 1,1 372,65.5 Z M358,148 L372,93 L386,148 Z",
            front = "M108,50 L264,50 Q280,50 288,43 Q282,59 264,60 L122,60 Q112,60 108,50 Z " +
                "M130,59 L154,59 L158,158 L122,158 Z M178,59 L202,59 L206,158 L170,158 Z M226,59 L250,59 L254,158 L218,158 Z " +
                "M52,154 L40,126 L64,138 L60,112 L78,132 L86,108 L92,134 L112,122 L100,154 Z " +
                "M298,154 L300,116 Q286,112 280,102 L304,108 L326,102 Q320,112 306,116 L308,154 Z " +
                "M332,154 L334,126 Q324,122 320,115 L337,119 L352,115 Q348,122 338,126 L340,154 Z M0,150 H420 V180 H0 Z",
            detail = "M140,66 h2.5 v82 h-2.5 z M188,66 h2.5 v82 h-2.5 z M236,66 h2.5 v82 h-2.5 z " +
                winGrid(131f, 72f, 2, 10, 3f, 2f, 13f, 5.5f) +
                winGrid(179f, 72f, 2, 10, 3f, 2f, 13f, 5.5f) +
                winGrid(227f, 72f, 2, 10, 3f, 2f, 13f, 5.5f) +
                winGrid(60f, 80f, 3, 6, 3.2f, 2f, 2.5f, 3.5f) +
                winGrid(24f, 100f, 3, 5, 3f, 2f, 2.5f, 3.2f),
        ),

        // TW — Taipei 101, Nan Shan Plaza, Yangmingshan & Xinyi skyline
        "TW" to PanoramicSceneSpec(
            key = "TW",
            sunX = 330f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,108 Q64,82 140,100 Q220,76 300,96 Q364,84 420,102 L420,180 Z",
            mid = "M0,180 L0,130 L24,130 L24,110 L46,110 L46,124 L68,124 L68,96 L92,96 L92,118 L116,118 L116,104 L140,104 L140,126 L266,126 L266,94 L290,94 L290,116 L312,116 L312,102 L338,102 L338,122 L364,122 L364,108 L392,108 L392,126 L420,126 L420,180 Z",
            front = "M0,180 L0,140 L28,140 L28,120 L56,120 L56,134 L86,134 L86,114 L118,114 L118,136 L148,136 L148,180 Z " +
                "M208.5,14 L211.5,14 L212.5,32 L216,32 L217,38 L203,38 L204,32 L207.5,32 Z " +
                "M199,39 L221,39 L219,50 L201,50 Z M198,50 L222,50 L220,61 L200,61 Z " +
                "M197,61 L223,61 L221,72 L199,72 Z M196,72 L224,72 L222,83 L198,83 Z " +
                "M195,83 L225,83 L223,94 L197,94 Z M194,94 L226,94 L224,105 L196,105 Z " +
                "M193,105 L227,105 L225,116 L195,116 Z M192,116 L228,116 L226,127 L194,127 Z " +
                "M186,127 L234,127 L238,162 L182,162 Z " +
                "M258,180 L258,86 L278,66 L292,86 L292,180 Z " +
                "M306,180 L306,122 L336,122 L336,110 L366,110 L366,132 L396,132 L396,122 L420,122 L420,180 Z " +
                "M0,152 L420,152 L420,180 L0,180 Z",
            detail = "M201,49.5 h18 v1.5 h-18 z M200,60.5 h20 v1.5 h-20 z M199,71.5 h22 v1.5 h-22 z " +
                "M198,82.5 h24 v1.5 h-24 z M197,93.5 h26 v1.5 h-26 z M196,104.5 h28 v1.5 h-28 z M195,115.5 h30 v1.5 h-30 z " +
                "M206,120 a4,4 0 1,0 8,0 a4,4 0 1,0 -8,0 z " +
                "M266,86 h2 v60 h-2 z M274,76 h2 v70 h-2 z M282,86 h2 v60 h-2 z " +
                winGrid(90f, 120f, 4, 5, 3.2f, 2f, 2.8f, 3.2f) +
                winGrid(340f, 116f, 4, 6, 3.2f, 2f, 2.8f, 3.2f),
        ),

        // GB — Big Ben, Palace of Westminster, The Shard, Gherkin, Tower Bridge & London Eye
        "GB" to PanoramicSceneSpec(
            key = "GB",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,128 Q115,116 230,126 Q335,116 420,126 L420,180 Z",
            mid = "M0,180 L0,124 L26,124 L26,104 L52,104 L52,122 L176,122 L192,36 L208,122 L236,122 L236,104 Q248,74 260,104 L260,122 L386,122 L386,106 L420,106 L420,180 Z " +
                "M324,52 A38,38 0 1,0 324,128 A38,38 0 1,0 324,52 Z M324,58 A32,32 0 1,1 324,122 A32,32 0 1,1 324,58 Z " +
                "M323,58 h2 v64 h-2 z M292,89 h64 v2 h-64 z M304,154 L324,90 L344,154 Z",
            front = "M0,180 L0,132 L20,132 L20,118 L74,118 L74,154 L0,154 Z " +
                "M100.5,20 L103.5,20 L105,36 L111,50 L118,56 L118,62 L120,62 L120,158 L84,158 L84,62 L86,62 L86,56 L93,50 L99,36 Z " +
                "M120,158 L120,114 L126,104 L132,114 L148,114 L154,96 L160,114 L176,114 L182,104 L188,114 L206,114 L206,158 Z " +
                "M214,136 H420 V143 H214 Z M234,154 L234,98 L242,84 L250,98 L250,154 Z M296,154 L296,98 L304,84 L312,98 L312,154 Z M248,100 H298 V106 H248 Z " +
                "M0,152 H420 V180 H0 Z",
            detail = "M102,68 A10,10 0 1,0 102,88 A10,10 0 1,0 102,68 Z " +
                winGrid(90f, 96f, 4, 6, 3f, 5f, 3f, 3.5f) +
                winGrid(126f, 120f, 9, 3, 4f, 5f, 4.5f, 4f) +
                winGrid(26f, 124f, 5, 3, 4f, 4f, 4.5f, 4f),
            accent = "M101,71 h2 v7 h5 v2 h-7 z",
        ),

        // FR — Grand Eiffel Tower, Arc de Triomphe, Sacre-Coeur & Haussmann Paris rooftops
        "FR" to PanoramicSceneSpec(
            key = "FR",
            sunX = 344f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,126 Q90,114 195,124 Q310,110 420,124 L420,180 Z",
            mid = "M0,180 L0,124 L18,124 L24,114 L46,114 L52,124 L84,124 L84,116 L114,116 L114,128 L272,128 L272,116 L282,116 Q296,94 310,116 L320,116 L320,124 L350,124 L356,114 L384,114 L390,124 L420,124 L420,180 Z",
            front = "M0,180 L0,136 L14,126 L38,126 L44,136 L54,136 L54,106 L52,106 L52,102 L110,102 L110,106 L108,106 L108,156 L92,156 L92,134 A11,13 0 0 0 70,134 L70,156 L54,156 L54,180 Z " +
                "M208.8,16 L211.2,16 L212,32 L215.5,32 L215.5,37 L213.2,37 C215,62 219,86 226,104 L231,104 L231,110 L228.5,110 C235,126 244,142 256,158 L256,180 L234,180 L234,156 C230,141 221,132 210,132 C199,132 190,141 186,156 L186,180 L164,180 L164,158 C176,142 185,126 191.5,110 L189,110 L189,104 L194,104 C201,86 205,62 206.8,37 L204.5,37 L204.5,32 L208,32 Z " +
                "M278,180 L278,132 L286,124 L312,124 L318,132 L334,132 L334,106 L346,106 L346,118 L358,118 L358,106 L370,106 L370,132 L384,132 L390,124 L414,124 L420,132 L420,180 Z " +
                "M0,152 L420,152 L420,180 L0,180 Z",
            detail = "M207,46 L213,46 L216,74 L204,74 Z M202,82 L218,82 L222,102 L198,102 Z M195,112 L225,112 L229,124 L191,124 Z " +
                "M56,112 H106 V114.5 H56 Z " +
                winGrid(14f, 134f, 4, 3, 3f, 3.5f, 3f, 3f) +
                winGrid(288f, 132f, 4, 3, 3f, 3.5f, 3f, 3f) +
                winGrid(390f, 132f, 4, 3, 3f, 3.5f, 3f, 3f),
        ),

        // DE — Brandenburg Gate, Fernsehturm Berlin TV Tower & Reichstag Dome
        "DE" to PanoramicSceneSpec(
            key = "DE",
            sunX = 74f, sunY = 40f, sunR = 14f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,126 Q120,116 240,124 Q340,114 420,124 L420,180 Z",
            mid = "M0,180 L0,124 L20,124 L20,106 L32,106 L32,100 Q54,72 76,100 L76,106 L88,106 L88,124 L134,124 L134,108 L168,108 L168,124 L288,124 L288,106 L316,106 L316,124 L374,124 L374,104 L402,104 L402,122 L420,122 L420,180 Z " +
                "M336.8,14 H339.2 V46 H336.8 Z M338,45 A13,13 0 1,0 338,71 A13,13 0 1,0 338,45 Z M334,70 L342,70 L346,158 L330,158 Z",
            front = "M0,180 L0,132 L28,132 L28,122 L66,122 L66,136 L112,136 L112,180 Z " +
                "M122,82 H276 V94 H122 Z M168,68 H230 V82 H168 Z " +
                "M184,68 L188,54 L194,60 L199,50 L204,60 L210,54 L214,68 Z " +
                "M128,94 H140 V156 H128 Z M152,94 H164 V156 H152 Z M176,94 H188 V156 H176 Z M210,94 H222 V156 H210 Z M234,94 H246 V156 H234 Z M258,94 H270 V156 H258 Z " +
                "M296,180 L296,130 L322,130 L322,118 L368,118 L368,132 L396,132 L396,120 L420,120 L420,180 Z M0,152 H420 V180 H0 Z",
            detail = "M126,86 H272 V88.5 H126 Z M172,73 H226 V75.5 H172 Z " +
                "M329,56 H347 V58.5 H329 Z M332,51 H344 V53 H332 Z M332,63 H344 V65 H332 Z " +
                winGrid(32f, 128f, 5, 3, 3.5f, 3f, 3f, 3.5f) +
                winGrid(374f, 126f, 4, 3, 3.5f, 3f, 3f, 3.5f),
        ),

        // KR — Gyeongbokgung Palace, Namsan N Seoul Tower & Lotte World Tower
        "KR" to PanoramicSceneSpec(
            key = "KR",
            sunX = 340f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,118 Q62,92 128,74 Q188,58 242,88 Q314,108 420,102 L420,180 Z",
            mid = "M158,18 L160,18 L161,42 L166,42 L168,48 L150,48 L152,42 L157,42 Z M155,48 H163 V90 H155 Z " +
                "M0,180 L0,128 L28,128 L28,112 L52,112 L52,126 L108,126 L108,110 L132,110 L132,126 L212,126 L212,108 L240,108 L240,124 L268,124 L268,96 L292,96 L292,120 L364,120 L364,106 L392,106 L392,124 L420,124 L420,180 Z",
            front = "M32,124 Q86,108 140,124 L132,130 H40 Z M46,108 Q86,94 126,108 L118,116 H54 Z M48,130 H124 V156 H48 Z " +
                "M168,180 L168,122 L198,122 L198,134 L224,134 L224,114 L254,114 L254,132 L286,132 L286,180 Z " +
                "M318,16 L328,16 L342,158 L304,158 Z " +
                "M358,180 L358,122 L386,122 L386,132 L420,132 L420,180 Z M0,152 H420 V180 H0 Z",
            detail = "M58,134 H66 V152 H58 Z M76,134 H96 V152 H76 Z M106,134 H114 V152 H106 Z " +
                "M322,22 h2 v130 h-2 z M314,66 H332 V68 H314 Z M312,92 H334 V94 H312 Z M310,118 H336 V120 H310 Z " +
                winGrid(172f, 128f, 4, 4, 3.2f, 2.2f, 3f, 3.2f) +
                winGrid(228f, 120f, 4, 5, 3.2f, 2.2f, 3f, 3.2f),
        ),

        // CN — Lujiazui Quartet: Oriental Pearl, Jin Mao, Shanghai Tower & SWFC
        "CN" to PanoramicSceneSpec(
            key = "CN",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,134 Q140,122 280,132 Q360,126 420,132 L420,180 Z",
            mid = "M0,180 L0,124 L26,124 L26,104 L52,104 L52,122 L76,122 L76,92 L102,92 L102,118 L296,118 L296,94 L322,94 L322,116 L354,116 L354,100 L384,100 L384,120 L420,120 L420,180 Z",
            front = "M0,180 L0,134 L34,134 L34,118 L72,118 L72,136 L102,136 L102,180 Z " +
                "M134.8,16 H137.2 V48 H134.8 Z M136,48 A9.5,9.5 0 1,0 136,67 A9.5,9.5 0 1,0 136,48 Z " +
                "M132,66 H140 V92 H132 Z M136,89 A14.5,14.5 0 1,0 136,118 A14.5,14.5 0 1,0 136,89 Z " +
                "M126,114 L112,158 H120 L132,118 Z M146,114 L160,158 H152 L140,118 Z M133,116 H139 V158 H133 Z " +
                "M198.5,38 L201.5,38 L204,52 L209,52 L211,64 L214,64 L216,158 L184,158 L186,64 L189,64 L191,52 L196,52 Z " +
                "M234,158 C236,104 242,56 254,18 L266,28 C272,72 272,116 270,158 Z " +
                "M290,34 L318,34 L322,158 L286,158 Z " +
                "M342,180 L342,116 L374,116 L374,130 L402,130 L402,118 L420,118 L420,180 Z M0,152 H420 V180 H0 Z",
            detail = "M295,43 H313 L315,57 H293 Z " +
                "M246,152 C249,108 254,68 261,32 L263.5,34 C256.5,70 251.5,110 248.5,152 Z " +
                "M192,70 H208 V72 H192 Z M190,84 H210 V86 H190 Z M189,98 H211 V100 H189 Z M188,112 H212 V114 H188 Z " +
                winGrid(38f, 124f, 5, 4, 3.2f, 2.2f, 3f, 3.2f) +
                winGrid(346f, 122f, 4, 5, 3.2f, 2.2f, 3f, 3.2f),
        ),

        // AU — Sydney Opera House & Sydney Harbour Bridge
        "AU" to PanoramicSceneSpec(
            key = "AU",
            sunX = 74f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,126 Q110,114 235,122 Q340,112 420,124 L420,180 Z",
            mid = "M0,180 L0,130 L42,130 L42,96 L56,96 L56,130 L216,130 L216,96 L230,96 L230,130 L294,130 L294,92 L318,92 L318,114 L338,114 L338,76 L362,76 L362,108 L382,108 L382,94 L406,94 L406,118 L420,118 L420,180 Z " +
                "M52,118 Q136,42 220,118 L214,124 Q136,56 58,124 Z M42,118 H230 V125 H42 Z " +
                "M74,102 h2 v18 h-2 z M94,88 h2 v32 h-2 z M114,78 h2 v42 h-2 z M135,74 h2 v46 h-2 z M156,78 h2 v42 h-2 z M176,88 h2 v32 h-2 z M196,102 h2 v18 h-2 z",
            front = "M138,148 Q144,104 176,88 Q166,116 174,148 Z " +
                "M168,148 Q174,80 220,56 Q204,102 218,148 Z " +
                "M208,148 Q214,90 256,68 Q242,108 254,148 Z " +
                "M248,148 Q258,108 286,94 Q276,122 284,148 Z " +
                "M290,148 Q302,110 330,96 Q316,124 328,148 Z " +
                "M324,148 Q336,122 356,114 Q346,132 354,148 Z " +
                "M118,144 H374 V156 H118 Z M0,152 H420 V180 H0 Z",
            detail = "M184,142 Q188,98 214,72 Q202,104 206,142 Z M222,142 Q226,104 250,82 Q240,110 244,142 Z M298,142 Q306,118 324,104 Q316,124 320,142 Z " +
                winGrid(342f, 84f, 3, 7, 3.2f, 2.2f, 2.8f, 3.4f) +
                winGrid(298f, 98f, 3, 5, 3f, 2f, 2.8f, 3.2f),
        ),

        // CA — CN Tower, Rogers Centre & Toronto skyline
        "CA" to PanoramicSceneSpec(
            key = "CA",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,132 Q140,122 280,132 Q360,126 420,132 L420,180 Z",
            mid = "M0,180 L0,122 L28,122 L28,102 L54,102 L54,118 L82,118 L82,88 L110,88 L110,116 L248,116 L248,84 L276,84 L276,108 L302,108 L302,94 L330,94 L330,116 L362,116 L362,102 L392,102 L392,122 L420,122 L420,180 Z",
            front = "M0,180 L0,134 L34,134 L34,112 L68,112 L68,128 L104,128 L104,180 Z " +
                "M154.8,12 H157.2 V42 H154.8 Z M151,42 H161 V47 H151 Z M153.5,47 H158.5 V56 H153.5 Z " +
                "M141,56 L171,56 L168,66 L144,66 Z M148,66 L164,66 L162,72 L150,72 Z M151,72 L161,72 L166,158 L146,158 Z " +
                "M176,154 V134 Q216,100 256,134 V154 Z " +
                "M268,180 L268,94 L298,94 L298,74 L330,74 L330,108 L360,108 L360,96 L390,96 L390,122 L420,122 L420,180 Z M0,152 H420 V180 H0 Z",
            detail = "M145,59.5 H167 V62.5 H145 Z M190,136 H242 V139 H190 Z M196,126 H236 V128.5 H196 Z " +
                winGrid(38f, 118f, 4, 5, 3.5f, 2.2f, 3f, 3.2f) +
                winGrid(302f, 82f, 4, 9, 3.5f, 2.2f, 3f, 3.8f) +
                winGrid(272f, 102f, 4, 7, 3.2f, 2.2f, 2.8f, 3.5f),
        ),

        // NL — Amsterdam Gabled Canal Houses & Dutch Windmill
        "NL" to PanoramicSceneSpec(
            key = "NL",
            sunX = 74f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,130 Q140,122 280,130 Q360,124 420,130 L420,180 Z",
            mid = "M0,180 L0,120 L24,120 L34,104 L44,120 L76,120 L76,106 L104,106 L104,122 L284,122 L284,106 L312,106 L312,122 L420,122 L420,180 Z",
            front = "M8,156 V108 H16 V100 H24 V92 H34 V100 H42 V108 H50 V156 Z " +
                "M52,156 V104 Q66,84 80,104 V156 Z " +
                "M82,156 V106 L100,86 L118,106 V156 Z " +
                "M120,156 V100 H128 V92 H144 V100 H152 V156 Z " +
                "M154,156 V108 Q162,92 172,88 Q182,92 190,108 V156 Z " +
                "M192,156 V102 L210,84 L228,102 V156 Z " +
                "M230,156 V110 H238 V102 H254 V110 H262 V156 Z " +
                "M314,158 L322,82 Q334,70 346,82 L354,158 Z " +
                "M334,82 L292,40 L297,35 L334,76 L371,35 L376,40 L338,82 L376,120 L371,125 L334,88 L297,125 L292,120 Z " +
                "M0,152 H420 V180 H0 Z",
            detail = winGrid(16f, 114f, 3, 4, 5f, 6f, 4.5f, 4f) +
                winGrid(58f, 112f, 2, 4, 6f, 6f, 5f, 4f) +
                winGrid(89f, 112f, 3, 4, 5f, 6f, 4f, 4f) +
                winGrid(126f, 108f, 3, 4, 5f, 6f, 4f, 4f) +
                winGrid(161f, 114f, 3, 4, 5f, 6f, 4f, 4f) +
                winGrid(199f, 110f, 3, 4, 5f, 6f, 4f, 4f) +
                "M329,134 A5,7 0 0 1 339,134 V152 H329 Z M330,104 H338 V114 H330 Z",
        ),

        // RU — St. Basil's Cathedral & Kremlin Spasskaya Clock Tower
        "RU" to PanoramicSceneSpec(
            key = "RU",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,128 Q130,118 260,126 Q350,118 420,126 L420,180 Z",
            mid = "M0,180 L0,122 L34,122 L34,104 L62,104 L62,122 L322,122 L322,88 L342,88 L342,104 L358,104 L358,72 L380,72 L380,106 L404,106 L404,120 L420,120 L420,180 Z",
            front = "M0,154 V126 H12 V132 H24 V126 H36 V132 H48 V126 H60 V132 H72 V126 H80 V154 Z " +
                "M98,28 L100,28 L101,44 L108,68 L114,74 V156 H84 V74 L90,68 L97,44 Z " +
                "M224,20 L228,20 L229,34 L240,78 H212 L223,34 Z " +
                "M176,72 C164,84 164,96 176,102 C188,96 188,84 176,72 Z M168,100 H184 V156 H168 Z " +
                "M200,56 C187,70 187,84 200,90 C213,84 213,70 200,56 Z M190,88 H210 V156 H190 Z " +
                "M252,56 C239,70 239,84 252,90 C265,84 265,70 252,56 Z M242,88 H262 V156 H242 Z " +
                "M276,72 C264,84 264,96 276,102 C288,96 288,84 276,72 Z M268,100 H284 V156 H268 Z " +
                "M162,118 H290 V156 H162 Z " +
                "M306,154 V126 H318 V132 H330 V126 H342 V132 H354 V126 H366 V132 H378 V126 H420 V154 Z M0,152 H420 V180 H0 Z",
            detail = "M99,82 A7,7 0 1,0 99,96 A7,7 0 1,0 99,82 Z " +
                "M216,136 A10,12 0 0 1 236,136 V152 H216 Z M172,138 A5,6 0 0 1 182,138 V152 H172 Z M270,138 A5,6 0 0 1 280,138 V152 H270 Z " +
                "M195,98 H205 V108 H195 Z M247,98 H257 V108 H247 Z M221,84 H231 V98 H221 Z",
        ),

        // CH — Matterhorn Swiss Alps & Zurich Grossmunster twin towers
        "CH" to PanoramicSceneSpec(
            key = "CH",
            sunX = 342f, sunY = 36f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,114 L46,78 L88,106 L140,66 L192,102 L248,30 L276,42 L316,96 L364,74 L420,108 L420,180 Z",
            snow = "M248,30 L276,42 L292,66 L274,60 L262,72 L248,58 L234,68 L224,58 Z M140,66 L158,80 L146,78 L138,85 L128,78 Z",
            mid = "M0,180 L0,126 Q72,106 154,124 Q246,104 340,122 L420,116 L420,180 Z",
            front = "M18,154 L26,124 L34,154 Z M36,154 L42,132 L48,154 Z " +
                "M68,156 V120 L92,106 L116,120 V156 Z " +
                "M150,156 V84 Q158,72 166,84 V156 Z M184,156 V84 Q192,72 200,84 V156 Z M164,116 H186 V156 H164 Z " +
                "M234,156 V128 L256,114 L278,128 V156 Z M294,156 V132 L314,120 L334,132 V156 Z " +
                "M356,154 L364,122 L372,154 Z M378,154 L388,116 L398,154 Z M0,150 H420 V180 H0 Z",
            detail = "M154,96 H162 V108 H154 Z M188,96 H196 V108 H188 Z M154,118 H162 V130 H154 Z M188,118 H196 V130 H188 Z " +
                winGrid(76f, 126f, 4, 2, 5f, 5f, 4f, 4f) +
                winGrid(242f, 132f, 4, 2, 4.5f, 4.5f, 3.5f, 3.5f),
        ),

        // IT — Roman Colosseum, St. Peter's Basilica Dome & Mediterranean cypresses
        "IT" to PanoramicSceneSpec(
            key = "IT",
            sunX = 344f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,124 Q110,108 220,122 Q330,106 420,120 L420,180 Z",
            mid = "M0,180 L0,126 L26,126 L26,112 H44 Q64,74 84,112 H102 V126 L420,126 L420,180 Z M62,74 H66 V86 H62 Z",
            front = "M22,154 Q28,104 34,154 Z M42,154 Q46,118 50,154 Z " +
                "M108,156 V66 Q162,56 232,62 L242,84 Q280,84 312,92 V156 Z " +
                "M340,154 Q346,108 352,154 Z M362,154 Q366,120 370,154 Z M382,154 Q388,112 394,154 Z M0,150 H420 V180 H0 Z",
            detail = archRow(intArrayOf(120, 142, 164, 186, 208, 230, 252, 274, 294), 134f, 6f, 7f, 148f) +
                archRow(intArrayOf(120, 142, 164, 186, 208, 230, 252, 274, 294), 108f, 6f, 7f, 122f) +
                archRow(intArrayOf(120, 142, 164, 186, 208), 82f, 6f, 7f, 96f),
        ),

        // TR — Blue Mosque, Galata Tower & Bosphorus Bridge
        "TR" to PanoramicSceneSpec(
            key = "TR",
            sunX = 344f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,126 Q115,112 240,122 Q340,110 420,124 L420,180 Z",
            mid = "M0,180 L0,130 H248 V122 H420 V180 Z " +
                "M268,144 V78 H276 V144 Z M372,144 V78 H380 V144 Z " +
                "M234,122 Q256,112 272,82 Q324,126 376,82 Q398,112 420,122 L420,126 Q396,116 376,87 Q324,132 272,87 Q254,116 234,126 Z",
            front = "M26,156 V96 L36,78 L46,96 V156 Z " +
                "M138,108 Q178,54 218,108 Z M112,126 Q142,92 172,126 Z M184,126 Q214,92 244,126 Z M106,122 H250 V156 H106 Z " +
                "M90,156 V56 L94,38 L98,56 V156 Z M122,156 V48 L126,30 L130,48 V156 Z " +
                "M226,156 V48 L230,30 L234,48 V156 Z M258,156 V56 L262,38 L266,56 V156 Z M0,150 H420 V180 H0 Z",
            detail = "M166,138 A12,13 0 0 1 190,138 V152 H166 Z M136,138 A8,9 0 0 1 152,138 V152 H136 Z M204,138 A8,9 0 0 1 220,138 V152 H204 Z " +
                winGrid(146f, 108f, 6, 1, 6f, 6f, 4.5f, 0f),
        ),

        // IN — Taj Mahal & Minarets
        "IN" to PanoramicSceneSpec(
            key = "IN",
            sunX = 344f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,130 Q140,120 280,128 Q360,120 420,128 L420,180 Z",
            mid = "M0,180 L0,132 L32,132 Q48,112 64,132 L356,132 Q372,112 388,132 L420,132 L420,180 Z",
            front = "M74,154 V66 L78,56 L82,66 V154 Z M112,154 V80 L115.5,72 L119,80 V154 Z " +
                "M301,154 V80 L304.5,72 L308,80 V154 Z M338,154 V66 L342,56 L346,66 V154 Z " +
                "M208.5,24 H211.5 V40 H208.5 Z M210,38 C184,56 184,78 190,88 H230 C236,78 236,56 210,38 Z " +
                "M164,74 C154,82 154,90 158,96 H170 C174,90 174,82 164,74 Z M256,74 C246,82 246,90 250,96 H262 C266,90 266,82 256,74 Z " +
                "M132,154 V96 H184 V86 H236 V96 H288 V154 Z M60,148 H360 V156 H60 Z M0,152 H420 V180 H0 Z",
            detail = "M194,150 V118 Q210,96 226,118 V150 Z M150,150 V132 Q160,120 170,132 V150 Z M250,150 V132 Q260,120 270,132 V150 Z " +
                "M150,122 V108 Q160,100 170,108 V122 Z M250,122 V108 Q260,100 270,108 V122 Z",
        ),

        // AE — Burj Khalifa, Burj Al Arab & Museum of the Future
        "AE" to PanoramicSceneSpec(
            key = "AE",
            sunX = 74f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,134 Q140,124 280,132 Q360,126 420,132 L420,180 Z",
            mid = "M0,180 L0,124 L24,124 L24,96 L48,96 L48,118 L72,118 L72,84 L96,84 L96,116 L278,116 L278,86 L304,86 L304,114 L330,114 L330,96 L358,96 L358,120 L420,120 L420,180 Z",
            front = "M84,156 V56 H90 V156 Z M90,62 C124,72 136,110 124,156 H90 Z M78,80 H108 V84 H78 Z " +
                "M212.8,8 H215.2 V34 H212.8 Z M210,34 H218 V52 H210 Z M206,52 H222 V72 H206 Z M201,72 H227 V96 H201 Z M195,96 H233 V122 H195 Z M188,122 H240 V158 H188 Z " +
                "M291,112 A20,22 0 1,0 291,156 A20,22 0 1,0 291,112 Z " +
                "M334,180 V94 L354,78 L368,94 V180 Z M380,180 V106 H408 V180 Z M0,152 H420 V180 H0 Z",
            detail = "M291,122 A10,12 0 1,0 291,146 A10,12 0 1,0 291,122 Z " +
                "M213,54 h2 v96 h-2 z M206,76 h2 v74 h-2 z M220,76 h2 v74 h-2 z " +
                "M92,98 H122 V101 H92 Z M92,116 H124 V119 H92 Z M92,134 H122 V137 H92 Z " +
                winGrid(340f, 102f, 4, 7, 3.2f, 2.2f, 3f, 3.8f),
        ),

        // MY — Petronas Twin Towers & Menara KL
        "MY" to PanoramicSceneSpec(
            key = "MY",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,126 Q120,114 240,124 Q340,114 420,124 L420,180 Z",
            mid = "M0,180 L0,122 L28,122 L28,98 L56,98 L56,118 L86,118 L86,104 L112,104 L112,124 L298,124 L298,96 L326,96 L326,118 L384,118 L384,102 L420,102 L420,180 Z " +
                "M346,38 H348 V64 H346 Z M336,64 H358 L354,74 H340 Z M344,74 H350 V152 H344 Z",
            front = "M0,180 V134 H44 V118 H78 V136 H112 V180 Z " +
                "M172.8,14 H175.2 V34 H172.8 Z M169,34 H179 V46 H169 Z M164,46 H184 V62 H164 Z M159,62 H189 V84 H159 Z M155,84 H193 V158 H155 Z " +
                "M244.8,14 H247.2 V34 H244.8 Z M241,34 H251 V46 H241 Z M236,46 H256 V62 H236 Z M231,62 H261 V84 H231 Z M227,84 H265 V158 H227 Z " +
                "M192,98 H228 V105 H192 Z M193,124 L210,104 L227,124 L223,126 L210,110 L197,126 Z " +
                "M288,180 V120 H324 V134 H378 V122 H420 V180 Z M0,152 H420 V180 H0 Z",
            detail = winGrid(161f, 68f, 4, 10, 3.2f, 2.2f, 3f, 5.2f) +
                winGrid(233f, 68f, 4, 10, 3.2f, 2.2f, 3f, 5.2f) +
                winGrid(48f, 124f, 4, 4, 3.2f, 2.2f, 3f, 3.2f),
        ),

        // BR — Corcovado Christ the Redeemer & Sugarloaf Mountain
        "BR" to PanoramicSceneSpec(
            key = "BR",
            sunX = 78f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_B,
            far = "M0,180 L0,126 Q56,112 108,74 Q146,48 184,82 Q232,118 286,98 Q336,50 378,94 L420,122 L420,180 Z",
            mid = "M0,180 L0,136 Q120,122 240,134 Q330,124 420,134 L420,180 Z",
            front = "M143,24 A3,3 0 1,0 149,24 A3,3 0 1,0 143,24 Z M122,30 H170 V35 H151 L153,66 H139 L141,35 H122 Z M134,64 H158 V74 H134 Z " +
                "M40,180 Q96,86 146,72 Q196,86 244,180 Z " +
                "M0,180 V132 H34 V120 H66 V136 H94 V180 Z " +
                "M242,180 V128 H274 V114 H306 V130 H340 V120 H376 V134 H420 V180 Z M0,152 H420 V180 H0 Z",
            detail = winGrid(278f, 120f, 4, 4, 3.2f, 2.2f, 3f, 3.2f) +
                winGrid(344f, 126f, 4, 4, 3.2f, 2.2f, 3f, 3.2f) +
                winGrid(38f, 126f, 4, 3, 3.2f, 2.2f, 3f, 3.2f),
        ),

        // ES — Sagrada Familia & Torre Glories Barcelona skyline
        "ES" to PanoramicSceneSpec(
            key = "ES",
            sunX = 344f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,124 Q108,104 220,118 Q330,104 420,120 L420,180 Z",
            mid = "M0,180 L0,124 L42,124 L42,110 L86,110 L86,124 L298,124 L298,84 Q314,56 330,84 V124 L366,124 L366,110 L420,110 L420,180 Z",
            front = "M0,180 V132 H48 V122 H102 V134 H134 V180 Z " +
                "M168,156 L176,42 L184,156 Z M188,156 L196,30 L204,156 Z M202,156 L210,16 L218,156 Z M216,156 L224,30 L232,156 Z M236,156 L244,42 L252,156 Z " +
                "M158,108 H262 V156 H158 Z " +
                "M296,180 V128 H344 V118 H392 V130 H420 V180 Z M0,152 H420 V180 H0 Z",
            detail = "M194,148 V126 Q210,108 226,126 V148 Z M172,148 V132 Q180,122 188,132 V148 Z M232,148 V132 Q240,122 248,132 V148 Z " +
                "M206,102 A4,4 0 1,0 214,102 A4,4 0 1,0 206,102 Z " +
                winGrid(52f, 128f, 6, 3, 3.5f, 3f, 3.5f, 3.5f) +
                winGrid(348f, 124f, 5, 3, 3.5f, 3f, 3.5f, 3.5f),
        ),

        // SE — Nordic Fjord, Stockholm City Hall Spire & Oslo Opera House
        "SE" to PanoramicSceneSpec(
            key = "SE",
            sunX = 344f, sunY = 38f, sunR = 14f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,118 Q64,88 142,108 Q226,82 314,106 Q374,92 420,110 L420,180 Z",
            mid = "M0,180 L0,128 L34,128 L34,112 L72,112 L72,126 L268,126 L268,110 L316,110 L316,124 L420,124 L420,180 Z",
            front = "M16,154 L24,124 L32,154 Z M48,156 V112 L68,98 L88,112 V156 Z M90,156 V116 L108,104 L126,116 V156 Z " +
                "M156,156 V110 H214 V44 L222,22 L230,44 V156 Z " +
                "M254,154 L292,118 L352,118 L384,154 Z M386,154 L394,122 L402,154 Z M0,150 H420 V180 H0 Z",
            detail = archRow(intArrayOf(162, 174, 186, 198), 134f, 4f, 5f, 148f) +
                "M219,52 H225 V62 H219 Z M219,70 H225 V80 H219 Z " +
                winGrid(56f, 118f, 3, 4, 4f, 4.5f, 4.5f, 4f) +
                winGrid(96f, 120f, 3, 3, 4f, 4.5f, 4f, 4f),
        ),

        // TH — Southeast Asian Wat Arun Stepped Temple Spire & Tropical Skyline
        "TH" to PanoramicSceneSpec(
            key = "TH",
            sunX = 344f, sunY = 38f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,126 Q110,108 220,122 Q330,108 420,122 L420,180 Z",
            mid = "M0,180 L0,124 L34,124 L34,102 L68,102 L68,122 L292,122 L292,92 L326,92 L326,114 L358,114 L358,98 L392,98 L392,122 L420,122 L420,180 Z",
            front = "M0,180 V132 H48 V118 H88 V134 H116 V180 Z " +
                "M208,16 L212,16 L216,46 L224,62 L230,84 L238,110 L246,156 H174 L182,110 L190,84 L196,62 L204,46 Z " +
                "M142,156 L154,108 L164,86 L174,108 L184,156 Z M236,156 L246,108 L256,86 L266,108 L278,156 Z " +
                "M304,180 V120 H340 V106 H376 V128 H420 V180 Z M0,152 H420 V180 H0 Z",
            detail = "M200,148 V126 Q210,112 220,126 V148 Z M198,94 H222 V97 H198 Z M202,76 H218 V79 H202 Z " +
                winGrid(52f, 124f, 4, 4, 3.2f, 2.2f, 3f, 3.2f) +
                winGrid(344f, 112f, 4, 6, 3.2f, 2.2f, 3f, 3.5f),
        ),

        // WORLD — Cosmopolitan Metropolis Skyline Fallback
        "WORLD" to PanoramicSceneSpec(
            key = "WORLD",
            sunX = 338f, sunY = 40f, sunR = 15f,
            clouds = CLOUDS_A,
            far = "M0,180 L0,122 Q105,98 210,112 Q315,96 420,116 L420,180 Z",
            mid = "M0,180 L0,126 L26,126 L26,106 L54,106 L54,122 L84,122 L84,96 L112,96 L112,118 L156,118 L156,104 L186,104 L186,120 L254,120 L254,94 L286,94 L286,116 L326,116 L326,102 L360,102 L360,120 L420,120 L420,180 Z",
            front = "M0,180 V134 H36 V116 H70 V132 H108 V104 H144 V126 H178 V86 L196,68 L214,86 V122 H248 V102 H286 V128 H328 V112 H368 V130 H420 V180 Z M0,152 H420 V180 H0 Z",
            detail = winGrid(114f, 110f, 4, 6, 3.2f, 2.2f, 3f, 3.5f) +
                winGrid(184f, 92f, 4, 8, 3.2f, 2.2f, 3f, 3.8f) +
                winGrid(254f, 108f, 4, 6, 3.2f, 2.2f, 3f, 3.5f) +
                winGrid(334f, 118f, 4, 4, 3.2f, 2.2f, 3f, 3.2f),
        ),
    )
}

internal fun panoramicSceneKey(countryCode: String): String =
    when (val code = countryCode.trim().uppercase()) {
        "JP", "HK", "US", "SG", "TW", "FR", "DE", "KR", "CN", "AU", "CA", "NL", "RU", "CH", "IT", "TR", "IN", "AE", "MY", "BR", "ES", "GB", "SE", "TH" -> code
        "UK" -> "GB"
        else -> "WORLD"
    }

internal fun panoramicSceneFor(countryCode: String): PanoramicSceneSpec =
    ALL_PANORAMIC_SCENES.getValue(panoramicSceneKey(countryCode))

/**
 * Best-effort region code extraction from node name (flag emoji, ISO token, or common city/country keywords)
 * used before live Egress IP detection finishes so the Landmark header greets the user immediately.
 */
fun inferCountryCodeFromNodeName(name: String?): String {
    if (name.isNullOrBlank()) return ""
    var i = 0
    while (i < name.length) {
        val cp1 = name.codePointAt(i)
        val step1 = Character.charCount(cp1)
        if (cp1 in 0x1F1E6..0x1F1FF && i + step1 < name.length) {
            val cp2 = name.codePointAt(i + step1)
            if (cp2 in 0x1F1E6..0x1F1FF) {
                val a = ('A'.code + (cp1 - 0x1F1E6)).toChar()
                val b = ('A'.code + (cp2 - 0x1F1E6)).toChar()
                return "$a$b"
            }
        }
        i += step1
    }

    val lower = name.lowercase()
    return when {
        listOf("香港", "hong kong", "hongkong").any { it in lower } || Regex("""\bhk\b""").containsMatchIn(lower) -> "HK"
        listOf("台湾", "台灣", "台北", "taiwan", "taipei").any { it in lower } || Regex("""\btw\b""").containsMatchIn(lower) -> "TW"
        listOf("日本", "东京", "東京", "大阪", "名古屋", "japan", "tokyo", "osaka").any { it in lower } || Regex("""\bjp\b""").containsMatchIn(lower) -> "JP"
        listOf("新加坡", "狮城", "singapore").any { it in lower } || Regex("""\bsg\b""").containsMatchIn(lower) -> "SG"
        listOf("美国", "美國", "洛杉矶", "硅谷", "圣何塞", "纽约", "西雅图", "芝加哥", "达拉斯", "旧金山", "united states", "america", "los angeles", "san jose", "san francisco", "seattle", "new york", "oregon").any { it in lower } || Regex("""\bus\b|\busa\b""").containsMatchIn(lower) -> "US"
        listOf("英国", "英國", "伦敦", "london", "united kingdom", "britain").any { it in lower } || Regex("""\buk\b|\bgb\b""").containsMatchIn(lower) -> "GB"
        listOf("法国", "法國", "巴黎", "france", "paris").any { it in lower } || Regex("""\bfr\b""").containsMatchIn(lower) -> "FR"
        listOf("德国", "德國", "法兰克福", "柏林", "germany", "frankfurt", "berlin").any { it in lower } || Regex("""\bde\b""").containsMatchIn(lower) -> "DE"
        listOf("韩国", "韓國", "首尔", "首爾", "korea", "seoul").any { it in lower } || Regex("""\bkr\b""").containsMatchIn(lower) -> "KR"
        listOf("荷兰", "荷蘭", "阿姆斯特丹", "netherlands", "amsterdam").any { it in lower } || Regex("""\bnl\b""").containsMatchIn(lower) -> "NL"
        listOf("加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver").any { it in lower } || Regex("""\bca\b""").containsMatchIn(lower) -> "CA"
        listOf("澳大利亚", "澳洲", "悉尼", "australia", "sydney", "melbourne").any { it in lower } || Regex("""\bau\b""").containsMatchIn(lower) -> "AU"
        listOf("俄罗斯", "俄羅斯", "莫斯科", "russia", "moscow").any { it in lower } || Regex("""\bru\b""").containsMatchIn(lower) -> "RU"
        listOf("瑞士", "苏黎世", "switzerland", "zurich", "bern").any { it in lower } || Regex("""\bch\b""").containsMatchIn(lower) -> "CH"
        listOf("意大利", "義大利", "米兰", "罗马", "italy", "milan", "rome").any { it in lower } || Regex("""\bit\b""").containsMatchIn(lower) -> "IT"
        listOf("土耳其", "伊斯坦布尔", "turkey", "istanbul").any { it in lower } || Regex("""\btr\b""").containsMatchIn(lower) -> "TR"
        listOf("印度", "孟买", "新德里", "india", "mumbai", "delhi").any { it in lower } || Regex("""\bin\b""").containsMatchIn(lower) -> "IN"
        listOf("阿联酋", "迪拜", "dubai", "uae").any { it in lower } || Regex("""\bae\b""").containsMatchIn(lower) -> "AE"
        listOf("马来", "馬來", "吉隆坡", "malaysia", "kuala lumpur").any { it in lower } || Regex("""\bmy\b""").containsMatchIn(lower) -> "MY"
        listOf("巴西", "圣保罗", "里约", "brazil", "sao paulo", "rio").any { it in lower } || Regex("""\bbr\b""").containsMatchIn(lower) -> "BR"
        listOf("西班牙", "马德里", "巴塞罗那", "spain", "madrid", "barcelona").any { it in lower } || Regex("""\bes\b""").containsMatchIn(lower) -> "ES"
        listOf("芬兰", "芬蘭", "赫尔辛基", "finland", "helsinki").any { it in lower } || Regex("""\bfi\b""").containsMatchIn(lower) -> "FI"
        listOf("挪威", "奥斯陆", "norway", "oslo").any { it in lower } || Regex("""\bno\b""").containsMatchIn(lower) -> "NO"
        listOf("波兰", "波蘭", "华沙", "poland", "warsaw").any { it in lower } || Regex("""\bpl\b""").containsMatchIn(lower) -> "PL"
        listOf("爱尔兰", "愛爾蘭", "都柏林", "ireland", "dublin").any { it in lower } || Regex("""\bie\b""").containsMatchIn(lower) -> "IE"
        listOf("奥地利", "奧地利", "维也纳", "austria", "vienna").any { it in lower } || Regex("""\bat\b""").containsMatchIn(lower) -> "AT"
        listOf("希腊", "希臘", "雅典", "greece", "athens").any { it in lower } || Regex("""\bgr\b""").containsMatchIn(lower) -> "GR"
        listOf("越南", "河内", "胡志明", "vietnam", "hanoi").any { it in lower } || Regex("""\bvn\b""").containsMatchIn(lower) -> "VN"
        listOf("菲律宾", "菲律賓", "马尼拉", "philippines", "manila").any { it in lower } || Regex("""\bph\b""").containsMatchIn(lower) -> "PH"
        listOf("印尼", "印度尼西亚", "雅加达", "巴厘", "indonesia", "jakarta", "bali").any { it in lower } || Regex("""\bid\b""").containsMatchIn(lower) -> "ID"
        listOf("泰国", "泰國", "曼谷", "thailand", "bangkok").any { it in lower } || Regex("""\bth\b""").containsMatchIn(lower) -> "TH"
        listOf("瑞典", "斯德哥尔摩", "sweden", "stockholm").any { it in lower } || Regex("""\bse\b""").containsMatchIn(lower) -> "SE"
        listOf("中国", "中國", "北京", "上海", "广州", "深圳", "china", "shanghai", "beijing").any { it in lower } || Regex("""\bcn\b""").containsMatchIn(lower) -> "CN"
        else -> ""
    }
}
