package com.hacrubin.hacbox.ui.components

import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

@Immutable
data class GlassDockItem(
    val key: String,
    val label: String,
    val glyph: HacGlyph,
)

private const val COLOR_OS_CAPSULE_RIM_AGSL = """
uniform float2 uSize;
uniform float uEdgeWidth;
uniform float uEdgeAlpha;
uniform float uShadowFadeIn;

half4 main(float2 fragCoord) {
    float2 halfSize = uSize * 0.5;
    float r = min(halfSize.x, halfSize.y);
    if (r <= 1.0) {
        return half4(0.0, 0.0, 0.0, 0.0);
    }

    float2 p = fragCoord - halfSize;
    float hx = max(halfSize.x - r, 0.0);
    float2 q = abs(p) - float2(hx, 0.0);
    float sdf = length(max(q, float2(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;

    float insideAA = 1.0 - smoothstep(-0.5, 0.5, sdf);
    if (insideAA <= 0.001) {
        return half4(0.0, 0.0, 0.0, 0.0);
    }
    float dIn = max(-sdf, 0.0);

    float halfPerim = 2.0 * hx + 3.14159265 * r;
    float ax = abs(p.x);
    float distFromTop = 0.0;
    if (ax <= hx) {
        distFromTop = (p.y <= 0.0) ? ax : (halfPerim - ax);
    } else {
        float2 v = float2(ax - hx, p.y);
        float theta = (length(v) > 0.0001) ? atan(v.x, -v.y) : 1.5707963;
        distFromTop = hx + theta * r;
    }
    float tTop = clamp(distFromTop / max(halfPerim, 1.0), 0.0, 1.0);
    float tBot = 1.0 - tTop;

    float topFade = 1.0 - smoothstep(0.15, 0.50, tTop);
    float topWidth = mix(0.625, 0.25, smoothstep(0.0, 0.50, tTop)) * uEdgeWidth;
    float sTop = clamp(1.0 - dIn / max(topWidth, 0.5), 0.0, 1.0);
    float sTop2 = sTop * sTop;
    float topProfile = 0.8 * (sTop2 * sTop2) + 0.2 * sTop;
    float topRim = uEdgeAlpha * topFade * topProfile;

    float botFade = 1.0 - smoothstep(0.20, 0.60, tBot);
    float botWidth = mix(1.00, 0.25, smoothstep(0.0, 0.60, tBot)) * uEdgeWidth;
    float sBot = clamp(1.0 - dIn / max(botWidth, 0.5), 0.0, 1.0);
    float sBot2 = sBot * sBot;
    float botProfile = 0.8 * (sBot2 * sBot2) + 0.2 * sBot;
    float botRim = (0.7 * uEdgeAlpha) * botFade * botProfile;

    float bevelDepth = max(r * 0.55, 1.0);
    float sBevel = clamp(1.0 - dIn / bevelDepth, 0.0, 1.0);
    float sBevel2 = sBevel * sBevel;
    float bevelProfile = 0.9 * (sBevel2 * sBevel2) + 0.1 * sBevel;
    float yNorm = clamp((p.y / r) * 0.5 + 0.5, 0.0, 1.0);
    float bevelBias = mix(0.90, 1.12, yNorm);
    float innerBevel = uShadowFadeIn * bevelProfile * bevelBias;

    float alpha = clamp(topRim + botRim + innerBevel, 0.0, 1.0) * insideAA;
    if (alpha > 0.002) {
        float noise = fract(sin(dot(fragCoord, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
        alpha = clamp(alpha + 0.01 * noise, 0.0, 1.0);
    }

    half a = half(alpha);
    return half4(a, a, a, a);
}
"""

/**
 * API-26-safe abstraction for creating the capsule rim [Brush] so [FloatingGlassNavigationDock]
 * never references `android.graphics.RuntimeShader` or any `@RequiresApi(33)` type in `remember`
 * slots or bytecode `check-cast` instructions.
 */
internal interface CapsuleRimBrushFactory {
    fun create(edgeWidthPx: Float, edgeAlpha: Float, shadowFadeIn: Float): Brush?
}

internal object FallbackCapsuleRimBrushFactory : CapsuleRimBrushFactory {
    override fun create(edgeWidthPx: Float, edgeAlpha: Float, shadowFadeIn: Float): Brush? = null
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class ColorOsCapsuleRimBrush(
    private val shader: RuntimeShader,
    private val edgeWidthPx: Float,
    private val edgeAlpha: Float,
    private val shadowFadeIn: Float,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        shader.setFloatUniform("uSize", size.width, size.height)
        shader.setFloatUniform("uEdgeWidth", edgeWidthPx)
        shader.setFloatUniform("uEdgeAlpha", edgeAlpha)
        shader.setFloatUniform("uShadowFadeIn", shadowFadeIn)
        return shader
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class Api33CapsuleRimBrushFactory(
    private val shader: RuntimeShader,
) : CapsuleRimBrushFactory {
    override fun create(edgeWidthPx: Float, edgeAlpha: Float, shadowFadeIn: Float): Brush =
        ColorOsCapsuleRimBrush(
            shader = shader,
            edgeWidthPx = edgeWidthPx,
            edgeAlpha = edgeAlpha,
            shadowFadeIn = shadowFadeIn,
        )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33CapsuleRimFactory {
    fun create(): CapsuleRimBrushFactory =
        runCatching { Api33CapsuleRimBrushFactory(RuntimeShader(COLOR_OS_CAPSULE_RIM_AGSL)) }
            .getOrDefault(FallbackCapsuleRimBrushFactory)
}

internal fun createCapsuleRimBrushFactory(): CapsuleRimBrushFactory =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Api33CapsuleRimFactory.create()
    } else {
        FallbackCapsuleRimBrushFactory
    }

private fun couiRubberBand(x: Float, c: Float, d: Float): Float {
    if (d <= 0f || c <= 0f || x == 0f) return 0f
    val ax = abs(x)
    val mag = d * (1f - 1f / (ax * c / d + 1f))
    return if (x < 0f) -mag else mag
}

private fun applyEdgeRubberBand(rawOffset: Float, maxOffset: Float, limit: Float): Float {
    if (limit <= 0f) return rawOffset.coerceIn(0f, maxOffset)
    return when {
        rawOffset < 0f -> couiRubberBand(rawOffset, 0.55f, limit)
        rawOffset > maxOffset -> maxOffset + couiRubberBand(rawOffset - maxOffset, 0.55f, limit)
        else -> rawOffset
    }
}

/**
 * ColorOS 17 Gallery Fluid Cloud floating liquid-glass navigation dock:
 * - Real-time GPU backdrop blur via Haze dual-layer ColorDodge/Overlay + Luminosity tints
 * - Exact concentric 56dp/48dp capsule geometry (4dp inset on all 4 sides) with pixel-locked slots
 * - Pure-white dual-arc AGSL capsule rim + inner bevel glow on API 33+ (symmetric Canvas fallback < 33)
 * - Velocity-coupled volume-conserving liquid stretch/squish strictly inside `graphicsLayer`
 * - Unified press-and-drag scrub gesture: lifts lens on press/drag, previews tabs with haptic
 *   ticks on slot boundaries WITHOUT switching pages mid-drag, and commits on pointer release
 * - Zero idle GPU wakeups, zero cold-start slide, full TalkBack & RTL support
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
fun FloatingGlassNavigationDock(
    items: List<GlassDockItem>,
    selectedIndex: Int,
    hazeState: HazeState,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    activeHazeKey: Any? = null,
    hapticsEnabled: Boolean = false,
    blurEnabledState: State<Boolean>? = null,
) {
    val blurEnabled = blurEnabledState?.value ?: true
    val surfaces = LocalPrismSurfaces.current
    val density = LocalDensity.current
    val view = LocalView.current
    val layoutDirection = LocalLayoutDirection.current
    val isRtl = layoutDirection == LayoutDirection.Rtl
    val primary = MaterialTheme.colorScheme.primary
    val inactiveColor = if (surfaces.isDark) {
        Color(0xADFFFFFF)
    } else {
        Color(0xA614151A)
    }

    val glassStyle = remember(surfaces) {
        if (surfaces.isDark) {
            HazeStyle(
                backgroundColor = surfaces.page,
                tints = listOf(
                    HazeTint(Color(0x80666666), BlendMode.Overlay),
                    HazeTint(Color(0xB3262626), BlendMode.Luminosity),
                ),
                fallbackTint = HazeTint(surfaces.glassFill),
                blurRadius = 22.dp,
                noiseFactor = 0f,
            )
        } else {
            HazeStyle(
                backgroundColor = surfaces.page,
                tints = listOf(
                    HazeTint(Color(0xB3666666), BlendMode.ColorDodge),
                    HazeTint(Color(0x99F5F5F5), BlendMode.Luminosity),
                ),
                fallbackTint = HazeTint(surfaces.glassFill),
                blurRadius = 22.dp,
                noiseFactor = 0f,
            )
        }
    }

    val agslRimFactory: CapsuleRimBrushFactory = remember {
        createCapsuleRimBrushFactory()
    }

    val agslRimBrush: Brush? = remember(agslRimFactory, surfaces.isDark, density) {
        val edgeWidthPx = with(density) { 2.0.dp.toPx() }
        val edgeAlpha = if (surfaces.isDark) 0.24f else 0.80f
        val shadowFadeIn = if (surfaces.isDark) 0.02f else 0.10f
        agslRimFactory.create(
            edgeWidthPx = edgeWidthPx,
            edgeAlpha = edgeAlpha,
            shadowFadeIn = shadowFadeIn,
        )
    }

    val fallbackOuterRimBrush = remember(surfaces.isDark) {
        if (surfaces.isDark) {
            Brush.verticalGradient(
                0.00f to Color.White.copy(alpha = 0.26f),
                0.50f to Color.White.copy(alpha = 0.08f),
                1.00f to Color.White.copy(alpha = 0.18f),
            )
        } else {
            Brush.verticalGradient(
                0.00f to Color.White.copy(alpha = 0.85f),
                0.50f to Color.White.copy(alpha = 0.20f),
                1.00f to Color.White.copy(alpha = 0.60f),
            )
        }
    }

    val lightOuterContrastColor = remember { Color(0xFF0F172A).copy(alpha = 0.08f) }

    val lensFillColor = remember(surfaces.isDark, primary) {
        if (surfaces.isDark) {
            primary.copy(alpha = 0.14f).compositeOver(Color.White.copy(alpha = 0.11f))
        } else {
            primary.copy(alpha = 0.09f).compositeOver(Color.White.copy(alpha = 0.72f))
        }
    }

    val lensRimBrush = remember(surfaces.isDark) {
        if (surfaces.isDark) {
            Brush.verticalGradient(
                0.00f to Color.White.copy(alpha = 0.24f),
                0.50f to Color.White.copy(alpha = 0.06f),
                1.00f to Color.White.copy(alpha = 0.16f),
            )
        } else {
            Brush.verticalGradient(
                0.00f to Color.White.copy(alpha = 0.90f),
                0.50f to Color.White.copy(alpha = 0.35f),
                1.00f to Color.White.copy(alpha = 0.72f),
            )
        }
    }

    val bottomBackdropFade = remember(surfaces) {
        Brush.verticalGradient(
            0.00f to Color.Transparent,
            0.36f to Color.Transparent,
            0.74f to surfaces.page.copy(alpha = if (surfaces.isDark) 0.40f else 0.34f),
            1.00f to surfaces.page.copy(alpha = 0.64f),
        )
    }

    val dockLabelStyle = remember {
        TextStyle(
            fontSize = 10.sp,
            lineHeight = 12.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.Both,
            ),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(bottomBackdropFade)
            .navigationBarsPadding()
            .padding(horizontal = 28.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Untransformed outer capsule bounds own pointerInput so whole-dock graphicsLayer
        // translation/breath on the visual child never triggers inverse pointer oscillation.
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = 304.dp)
                .fillMaxWidth()
                .height(58.dp),
        ) {
            val scope = rememberCoroutineScope()
            val count = items.size.coerceAtLeast(1)
            val innerPadDp = 4.dp
            val innerPadPxInt = with(density) { innerPadDp.roundToPx() }
            val innerPadPx = innerPadPxInt.toFloat()
            val innerWidthPx = (constraints.maxWidth - innerPadPxInt * 2).coerceAtLeast(0)
            val slotWidthPx = innerWidthPx.toFloat() / count
            val pillWidthDp = with(density) { slotWidthPx.roundToInt().toDp() }
            val maxOffsetPx = slotWidthPx * (count - 1).coerceAtLeast(0)
            val safeIndex = selectedIndex.coerceIn(0, count - 1)
            val maxFollowPx = with(density) { 3.5.dp.toPx() }
            val maxEdgeTotalPx = with(density) { 6.dp.toPx() }

            fun slotPhysicalLeft(index: Int): Float {
                val clamped = index.coerceIn(0, count - 1)
                val physicalSlot = if (isRtl) (count - 1 - clamped) else clamped
                return physicalSlot * slotWidthPx
            }

            fun slotIndexForPhysicalX(x: Float): Int {
                if (slotWidthPx <= 0f) return 0
                val physicalSlot = floor(x / slotWidthPx).toInt().coerceIn(0, count - 1)
                return if (isRtl) (count - 1 - physicalSlot) else physicalSlot
            }

            fun slotIndexForLensLeft(lensLeft: Float): Int =
                slotIndexForPhysicalX(lensLeft + slotWidthPx * 0.5f)

            val lensOffsetAnim = remember { Animatable(0f) }
            val lensLiftAnim = remember { Animatable(0f) }
            val dockBreathAnim = remember { Animatable(0f) }
            val dockTranslateXAnim = remember { Animatable(0f) }
            val dockEdgePushRatio = remember { mutableFloatStateOf(0f) }
            val dragVelocityState = remember { mutableFloatStateOf(0f) }
            val isDraggingState = remember { mutableStateOf(false) }
            val pressedSlotState = remember { mutableStateOf<Int?>(null) }
            var previewIndex by remember { mutableStateOf<Int?>(null) }

            var hasMeasured by remember { mutableStateOf(false) }
            var lastMeasuredCount by remember { mutableStateOf(count) }
            var lastMeasuredSlotPx by remember { mutableFloatStateOf(0f) }
            var lastMeasuredRtl by remember { mutableStateOf(isRtl) }
            var settledDragTarget by remember { mutableStateOf<Int?>(null) }
            var lensAnimJob by remember { mutableStateOf<Job?>(null) }
            var liftAnimJob by remember { mutableStateOf<Job?>(null) }
            var breathAnimJob by remember { mutableStateOf<Job?>(null) }
            var dockFollowAnimJob by remember { mutableStateOf<Job?>(null) }

            val latestSelectedIndex by rememberUpdatedState(safeIndex)
            val latestOnSelect by rememberUpdatedState(onSelect)
            val latestHapticsEnabled by rememberUpdatedState(hapticsEnabled)

            fun launchLiftTo(target: Float) {
                liftAnimJob?.cancel()
                liftAnimJob = scope.launch {
                    lensLiftAnim.animateTo(target, PrismMotion.DockLensLiftSpring)
                }
            }

            fun launchBreathTo(target: Float) {
                breathAnimJob?.cancel()
                breathAnimJob = scope.launch {
                    dockBreathAnim.animateTo(target, PrismMotion.DockShellBreathSpring)
                }
            }

            fun launchDockFollowReset() {
                dockEdgePushRatio.floatValue = 0f
                dockFollowAnimJob?.cancel()
                dockFollowAnimJob = scope.launch {
                    dockTranslateXAnim.animateTo(0f, PrismMotion.DockShellFollowSpring)
                }
            }

            fun updateDockDragFollow(deltaX: Float, rawOffset: Float) {
                if (slotWidthPx <= 0f) return
                val baseFollow = couiRubberBand(deltaX, 0.05f, maxFollowPx)
                val edgeExtra = when {
                    rawOffset < 0f -> couiRubberBand(rawOffset, 0.14f, maxEdgeTotalPx)
                    rawOffset > maxOffsetPx -> couiRubberBand(rawOffset - maxOffsetPx, 0.14f, maxEdgeTotalPx)
                    else -> 0f
                }
                val targetX = (baseFollow + edgeExtra).coerceIn(-maxEdgeTotalPx, maxEdgeTotalPx)
                val nextX = dockTranslateXAnim.value + (targetX - dockTranslateXAnim.value) * 0.35f
                dockEdgePushRatio.floatValue = if (maxEdgeTotalPx > 0f) {
                    (abs(edgeExtra) / maxEdgeTotalPx).coerceIn(0f, 1f)
                } else {
                    0f
                }
                dockFollowAnimJob?.cancel()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    dockTranslateXAnim.snapTo(nextX)
                }
            }

            // Cold-start snap (zero slide from X=0) + resize snap + external tab-switch glide
            LaunchedEffect(safeIndex, count, slotWidthPx, isRtl) {
                if (slotWidthPx <= 0f) return@LaunchedEffect
                val target = slotPhysicalLeft(safeIndex)
                val geometryChanged = !hasMeasured ||
                    lastMeasuredCount != count ||
                    abs(lastMeasuredSlotPx - slotWidthPx) > 0.5f ||
                    lastMeasuredRtl != isRtl
                if (geometryChanged) {
                    hasMeasured = true
                    lastMeasuredCount = count
                    lastMeasuredSlotPx = slotWidthPx
                    lastMeasuredRtl = isRtl
                    pressedSlotState.value = null
                    isDraggingState.value = false
                    dragVelocityState.floatValue = 0f
                    previewIndex = null
                    settledDragTarget = null
                    lensAnimJob?.cancel()
                    liftAnimJob?.cancel()
                    breathAnimJob?.cancel()
                    dockFollowAnimJob?.cancel()
                    dockEdgePushRatio.floatValue = 0f
                    lensLiftAnim.snapTo(0f)
                    dockBreathAnim.snapTo(0f)
                    dockTranslateXAnim.snapTo(0f)
                    lensOffsetAnim.snapTo(target)
                } else if (!isDraggingState.value) {
                    if (settledDragTarget == safeIndex) {
                        settledDragTarget = null
                    } else {
                        settledDragTarget = null
                        lensAnimJob?.cancel()
                        lensAnimJob = launch {
                            lensOffsetAnim.animateTo(target, PrismMotion.DockLensGlideSpring)
                        }
                    }
                }
            }

            val visualActiveIndex = previewIndex ?: safeIndex
            val tapVerticalTolerancePx = with(density) { 20.dp.toPx() }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(count, slotWidthPx, isRtl) {
                        if (slotWidthPx <= 0f) return@pointerInput
                        val touchSlop = viewConfiguration.touchSlop
                        val rubberLimit = slotWidthPx * 0.22f

                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val pointerId = down.id
                            val downPos = down.position
                            val downInnerX = downPos.x - innerPadPx
                            val downSlot = slotIndexForPhysicalX(downInnerX)
                            val startedOnActive = downSlot == latestSelectedIndex

                            var completedNormally = false
                            try {
                                pressedSlotState.value = downSlot
                                launchBreathTo(0.45f)
                                if (startedOnActive) {
                                    launchLiftTo(1f)
                                }

                                var dragging = false
                                var aborted = false
                                var cancelled = false
                                var grabOffset = slotWidthPx * 0.5f
                                var lastHovered = latestSelectedIndex
                                var prevInnerX = downInnerX
                                var prevTimeMs = down.uptimeMillis
                                var lastMoveTimeMs = down.uptimeMillis
                                var emaVel = 0f
                                var lastPos = downPos

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: continue
                                    lastPos = change.position

                                    if (!change.pressed) {
                                        if (!change.changedToUp()) {
                                            cancelled = true
                                        } else if (dragging || !aborted) {
                                            change.consume()
                                        }
                                        break
                                    }

                                    if (change.isConsumed) {
                                        cancelled = true
                                        break
                                    }

                                    val curInnerX = change.position.x - innerPadPx
                                    val dxTotal = change.position.x - downPos.x
                                    val dyTotal = change.position.y - downPos.y

                                    if (!dragging) {
                                        if (abs(dyTotal) > touchSlop && abs(dyTotal) > abs(dxTotal)) {
                                            aborted = true
                                            break
                                        }
                                        val engageThreshold = touchSlop * if (startedOnActive) 0.45f else 0.9f
                                        if (abs(dxTotal) > engageThreshold && abs(dxTotal) >= abs(dyTotal)) {
                                            dragging = true
                                            isDraggingState.value = true
                                            settledDragTarget = null
                                            lensAnimJob?.cancel()
                                            launchLiftTo(1f)
                                            launchBreathTo(1.0f)
                                            grabOffset = if (startedOnActive) {
                                                (downInnerX - lensOffsetAnim.value).coerceIn(0f, slotWidthPx)
                                            } else {
                                                slotWidthPx * 0.5f
                                            }
                                            prevInnerX = curInnerX
                                            prevTimeMs = change.uptimeMillis
                                            lastMoveTimeMs = change.uptimeMillis
                                            emaVel = 0f
                                            change.consume()

                                            val raw = curInnerX - grabOffset
                                            val rubber = applyEdgeRubberBand(raw, maxOffsetPx, rubberLimit)
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                lensOffsetAnim.snapTo(rubber)
                                            }
                                            updateDockDragFollow(dxTotal, raw)
                                            val initialHover = slotIndexForLensLeft(rubber)
                                            lastHovered = initialHover
                                            previewIndex = initialHover
                                            if (initialHover != latestSelectedIndex && latestHapticsEnabled) {
                                                HacHaptics.tabTick(view)
                                            }
                                        }
                                    } else {
                                        change.consume()
                                        // Smoothly center off-center grabs toward the pill center while scrubbing
                                        grabOffset += (slotWidthPx * 0.5f - grabOffset) * 0.18f

                                        val dtMs = (change.uptimeMillis - prevTimeMs).coerceAtLeast(1L)
                                        val stepDx = curInnerX - prevInnerX
                                        if (abs(stepDx) > 0.25f) {
                                            val instantVel = (stepDx / (dtMs / 1000f)).coerceIn(-4500f, 4500f)
                                            emaVel = emaVel * 0.55f + instantVel * 0.45f
                                            lastMoveTimeMs = change.uptimeMillis
                                        } else if (change.uptimeMillis - lastMoveTimeMs > 60L) {
                                            emaVel *= 0.4f
                                        }
                                        prevInnerX = curInnerX
                                        prevTimeMs = change.uptimeMillis
                                        dragVelocityState.floatValue = emaVel

                                        val raw = curInnerX - grabOffset
                                        val rubber = applyEdgeRubberBand(raw, maxOffsetPx, rubberLimit)
                                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            lensOffsetAnim.snapTo(rubber)
                                        }
                                        updateDockDragFollow(dxTotal, raw)

                                        val hovered = slotIndexForLensLeft(rubber)
                                        if (hovered != lastHovered) {
                                            lastHovered = hovered
                                            previewIndex = hovered
                                            if (latestHapticsEnabled) {
                                                HacHaptics.tabTick(view)
                                            }
                                        }
                                    }
                                }

                                completedNormally = true
                                // Pointer finished (release, vertical abort, or system cancel)
                                pressedSlotState.value = null
                                isDraggingState.value = false
                                dragVelocityState.floatValue = 0f
                                launchLiftTo(0f)
                                launchBreathTo(0f)
                                launchDockFollowReset()

                                when {
                                    cancelled || aborted -> {
                                        previewIndex = null
                                        settledDragTarget = null
                                        val restoreTarget = slotPhysicalLeft(latestSelectedIndex)
                                        lensAnimJob?.cancel()
                                        lensAnimJob = scope.launch {
                                            lensOffsetAnim.animateTo(restoreTarget, PrismMotion.DockLensSnapSpring)
                                        }
                                    }
                                    dragging -> {
                                        val settledIndex = previewIndex ?: slotIndexForPhysicalX(lastPos.x - innerPadPx)
                                        val releaseVel = if (prevTimeMs - lastMoveTimeMs > 80L) {
                                            0f
                                        } else {
                                            emaVel.coerceIn(-2200f, 2200f)
                                        }
                                        val targetOffset = slotPhysicalLeft(settledIndex)
                                        previewIndex = null
                                        settledDragTarget = if (settledIndex != latestSelectedIndex) settledIndex else null
                                        lensAnimJob?.cancel()
                                        lensAnimJob = scope.launch {
                                            lensOffsetAnim.animateTo(
                                                targetValue = targetOffset,
                                                animationSpec = PrismMotion.DockLensSnapSpring,
                                                initialVelocity = releaseVel,
                                            )
                                            if (settledDragTarget == settledIndex) {
                                                settledDragTarget = null
                                                if (latestSelectedIndex != settledIndex) {
                                                    lensOffsetAnim.animateTo(
                                                        slotPhysicalLeft(latestSelectedIndex),
                                                        PrismMotion.DockLensSnapSpring,
                                                    )
                                                }
                                            }
                                        }
                                        if (settledIndex != latestSelectedIndex) {
                                            latestOnSelect(settledIndex)
                                        }
                                    }
                                    else -> {
                                        // Simple tap
                                        previewIndex = null
                                        val withinBounds = lastPos.x in -8f..(size.width + 8f) &&
                                            lastPos.y in -tapVerticalTolerancePx..(size.height + tapVerticalTolerancePx)
                                        if (withinBounds) {
                                            val tapIndex = slotIndexForPhysicalX(lastPos.x - innerPadPx)
                                            if (tapIndex != latestSelectedIndex) {
                                                if (latestHapticsEnabled) {
                                                    HacHaptics.tabTick(view)
                                                }
                                                latestOnSelect(tapIndex)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (!completedNormally) {
                                    pressedSlotState.value = null
                                    isDraggingState.value = false
                                    dragVelocityState.floatValue = 0f
                                    previewIndex = null
                                    settledDragTarget = null
                                    dockEdgePushRatio.floatValue = 0f
                                    launchLiftTo(0f)
                                    launchBreathTo(0f)
                                    launchDockFollowReset()
                                    val restoreTarget = slotPhysicalLeft(latestSelectedIndex)
                                    lensAnimJob?.cancel()
                                    lensAnimJob = scope.launch {
                                        lensOffsetAnim.animateTo(restoreTarget, PrismMotion.DockLensSnapSpring)
                                    }
                                }
                            }
                        }
                    },
            ) {
                // Visual frosted-glass capsule child: receives whole-dock fluid breath/follow/edge-squish
                // strictly inside graphicsLayer (zero recomposition, zero idle GPU wake).
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val breath = dockBreathAnim.value.coerceIn(0f, 1.2f)
                            val edgeFrac = dockEdgePushRatio.floatValue.coerceIn(0f, 1f)
                            translationX = dockTranslateXAnim.value
                            scaleX = 1f + 0.020f * breath + 0.010f * edgeFrac
                            scaleY = 1f + 0.018f * breath - 0.008f * edgeFrac
                        }
                        .shadow(
                            elevation = 12.dp,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = if (surfaces.isDark) {
                                Color.Black.copy(alpha = 0.38f)
                            } else {
                                Color.Black.copy(alpha = 0.12f)
                            },
                            spotColor = if (surfaces.isDark) {
                                Color.Black.copy(alpha = 0.48f)
                            } else {
                                Color.Black.copy(alpha = 0.22f)
                            },
                        )
                        .clip(CircleShape)
                        .hazeEffect(state = hazeState, style = glassStyle) {
                            this.blurEnabled = blurEnabled
                            this.inputScale = HazeInputScale.Fixed(0.4f)
                            if (activeHazeKey != null) {
                                this.canDrawArea = { area -> area.key == activeHazeKey }
                            }
                        }
                        .drawWithContent {
                            drawContent()
                            if (agslRimBrush != null) {
                                drawRect(
                                    brush = agslRimBrush,
                                    blendMode = BlendMode.SrcOver,
                                )
                            } else {
                                val rimStroke = 1.0.dp.toPx()
                                val rimInset = rimStroke * 0.5f
                                val rimW = (size.width - rimInset * 2f).coerceAtLeast(0f)
                                val rimH = (size.height - rimInset * 2f).coerceAtLeast(0f)
                                val rimR = rimH * 0.5f
                                drawRoundRect(
                                    brush = fallbackOuterRimBrush,
                                    topLeft = Offset(rimInset, rimInset),
                                    size = Size(rimW, rimH),
                                    cornerRadius = CornerRadius(rimR, rimR),
                                    style = Stroke(width = rimStroke),
                                )
                            }
                            if (!surfaces.isDark) {
                                val contrastStroke = 0.5.dp.toPx()
                                val contrastInset = contrastStroke * 0.5f
                                val contrastW = (size.width - contrastInset * 2f).coerceAtLeast(0f)
                                val contrastH = (size.height - contrastInset * 2f).coerceAtLeast(0f)
                                val contrastR = contrastH * 0.5f
                                drawRoundRect(
                                    color = lightOuterContrastColor,
                                    topLeft = Offset(contrastInset, contrastInset),
                                    size = Size(contrastW, contrastH),
                                    cornerRadius = CornerRadius(contrastR, contrastR),
                                    style = Stroke(width = contrastStroke),
                                )
                            }
                        }
                        .padding(innerPadDp),
                ) {
                    // Pure-GPU sliding liquid-glass lens pill (all physics read strictly in graphicsLayer/drawBehind)
                    Box(
                        modifier = Modifier
                            .graphicsLayer {
                                val rawVel = if (isDraggingState.value) {
                                    dragVelocityState.floatValue
                                } else {
                                    lensOffsetAnim.velocity
                                }
                                val stretch = (abs(rawVel) / 2600f).coerceIn(0f, 0.14f)
                                val lift = lensLiftAnim.value.coerceIn(0f, 1.25f)
                                val baseScale = 1f + 0.055f * lift
                                translationX = if (isRtl) {
                                    lensOffsetAnim.value - maxOffsetPx
                                } else {
                                    lensOffsetAnim.value
                                }
                                scaleX = baseScale * (1f + stretch)
                                scaleY = (baseScale * (1f - stretch * 0.42f)).coerceAtMost(1.04f)
                            }
                            .width(pillWidthDp)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(lensFillColor)
                            .drawBehind {
                                val lift = lensLiftAnim.value.coerceIn(0f, 1f)
                                if (lift > 0.01f) {
                                    val vel = if (isDraggingState.value) {
                                        dragVelocityState.floatValue
                                    } else {
                                        lensOffsetAnim.velocity
                                    }
                                    val cx = size.width * (0.5f - (vel / 6000f).coerceIn(-0.25f, 0.25f))
                                    val radialAlpha = if (surfaces.isDark) 0.14f * lift else 0.24f * lift
                                    drawRect(
                                        brush = Brush.radialGradient(
                                            colors = listOf(
                                                Color.White.copy(alpha = radialAlpha),
                                                Color.Transparent,
                                            ),
                                            center = Offset(cx, size.height * 0.50f),
                                            radius = size.width * 0.65f,
                                        ),
                                    )
                                }
                            }
                            .border(
                                width = 0.6.dp,
                                brush = lensRimBrush,
                                shape = CircleShape,
                            ),
                    )

                    Row(modifier = Modifier.fillMaxSize()) {
                        items.forEachIndexed { index, item ->
                            val isSelected = index == safeIndex
                            val isVisuallyActive = index == visualActiveIndex
                            val itemPhysicalLeft = slotPhysicalLeft(index)
                            val tint by animateColorAsState(
                                targetValue = if (isVisuallyActive) primary else inactiveColor,
                                animationSpec = tween(160),
                                label = "dockTint",
                            )

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .graphicsLayer {
                                        val isTapPressed = pressedSlotState.value == index && !isDraggingState.value
                                        val s = if (isTapPressed) {
                                            0.93f
                                        } else {
                                            val lift = lensLiftAnim.value.coerceIn(0f, 1.2f)
                                            if (lift > 0.005f && slotWidthPx > 0f) {
                                                val distSlots = abs(lensOffsetAnim.value - itemPhysicalLeft) / slotWidthPx
                                                val focus = (1f - distSlots).coerceIn(0f, 1f)
                                                1f + 0.040f * focus * lift
                                            } else {
                                                1f
                                            }
                                        }
                                        scaleX = s
                                        scaleY = s
                                    }
                                    .clip(CircleShape)
                                    .semantics {
                                        role = Role.Tab
                                        selected = isSelected
                                        contentDescription = item.label
                                        onClick {
                                            if (!isSelected) {
                                                if (latestHapticsEnabled) {
                                                    HacHaptics.tabTick(view)
                                                }
                                                latestOnSelect(index)
                                            }
                                            true
                                        }
                                    },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                HacIcon(
                                    glyph = item.glyph,
                                    size = 22.dp,
                                    tint = tint,
                                    filled = isVisuallyActive,
                                    animatePop = true,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = item.label,
                                    style = dockLabelStyle,
                                    fontWeight = if (isVisuallyActive) FontWeight.SemiBold else FontWeight.Medium,
                                    color = tint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
