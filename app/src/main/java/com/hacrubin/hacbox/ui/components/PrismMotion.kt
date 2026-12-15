package com.hacrubin.hacbox.ui.components

import android.os.Build
import android.view.RoundedCorner
import android.view.View
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exposes whether the current navigation destination has finished its horizontal slide transition
 * so expensive backdrop blurs can pause seamlessly during page motion without recomposing children.
 */
val LocalPrismPageSettledState = staticCompositionLocalOf<State<Boolean>> {
    mutableStateOf(true)
}

/**
 * Physical display corner radii (in raw pixels) read dynamically from the current window/display.
 */
@Immutable
data class ScreenCornerRadiiPx(
    val topLeft: Float = 0f,
    val topRight: Float = 0f,
    val bottomRight: Float = 0f,
    val bottomLeft: Float = 0f,
) {
    val hasRoundedCorners: Boolean
        get() = topLeft > 0f || topRight > 0f || bottomRight > 0f || bottomLeft > 0f
}

private fun readScreenCornerRadiiPx(view: View): ScreenCornerRadiiPx {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val insets = view.rootWindowInsets
        if (insets != null) {
            return ScreenCornerRadiiPx(
                topLeft = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f,
                topRight = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius?.toFloat() ?: 0f,
                bottomRight = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius?.toFloat() ?: 0f,
                bottomLeft = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat() ?: 0f,
            )
        }
    }
    // Dynamic system dimension fallback for Android 8-11 (returns 0 on flat/square displays)
    val res = view.resources
    val id = res.getIdentifier("rounded_corner_radius", "dimen", "android")
    val px = if (id > 0) res.getDimensionPixelSize(id).toFloat() else 0f
    return ScreenCornerRadiiPx(topLeft = px, topRight = px, bottomRight = px, bottomLeft = px)
}

/**
 * Returns a Compose [Shape] matching the exact physical rounded corners of the current device
 * display (read dynamically from `WindowInsets.getRoundedCorner` on Android 12+, never hardcoded).
 */
@Composable
fun rememberScreenCornerShape(): Shape {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val layoutDirection = LocalLayoutDirection.current

    var radii by remember(view, configuration) {
        mutableStateOf(readScreenCornerRadiiPx(view))
    }
    LaunchedEffect(view, configuration) {
        val latest = readScreenCornerRadiiPx(view)
        if (latest != radii) {
            radii = latest
        }
    }

    return remember(radii, layoutDirection) {
        if (!radii.hasRoundedCorners) {
            RectangleShape
        } else if (layoutDirection == LayoutDirection.Rtl) {
            RoundedCornerShape(
                topStart = CornerSize(radii.topRight),
                topEnd = CornerSize(radii.topLeft),
                bottomEnd = CornerSize(radii.bottomLeft),
                bottomStart = CornerSize(radii.bottomRight),
            )
        } else {
            RoundedCornerShape(
                topStart = CornerSize(radii.topLeft),
                topEnd = CornerSize(radii.topRight),
                bottomEnd = CornerSize(radii.bottomRight),
                bottomStart = CornerSize(radii.bottomLeft),
            )
        }
    }
}

/**
 * Unified spring physics motion system for HacBox (`stiffness = 350f`, `dampingRatio = 1.0f`,
 * `-30%` background parallax, and dynamic screen rounded-corner clipping during transitions).
 */
object PrismMotion {
    val PageEasing = CubicBezierEasing(0.30f, 0.10f, 0.30f, 1.0f)
    val SmoothOutEasing = CubicBezierEasing(0.18f, 0.90f, 0.28f, 1.0f)

    // Critically damped page transition spring: stiffness 350f, -30% parallax
    const val PageSpringStiffness = 350f
    const val PageSettleBufferMs = 460L
    const val PageParallaxFraction = 0.30f

    const val TabEnterDurationMs = 225
    const val TabEnterDelayMs = 65
    const val TabExitDurationMs = 90

    const val RowPressInMs = 45
    const val RowPressOutMs = 180

    val PressSpring = spring<Float>(
        dampingRatio = 0.74f,
        stiffness = 720f,
    )

    val DockLensSpring = spring<Float>(
        dampingRatio = 0.82f,
        stiffness = 440f,
    )

    val SegmentedSpring = spring<Float>(
        dampingRatio = 0.80f,
        stiffness = 480f,
    )

    val SwitchSpring = spring<Float>(
        dampingRatio = 0.68f,
        stiffness = 460f,
    )

    val DialogSpring = spring<Float>(
        dampingRatio = 0.82f,
        stiffness = 560f,
    )

    val PopoverOpenSpring = spring<Float>(
        dampingRatio = 0.72f,
        stiffness = 460f,
    )

    val PopoverCornerSpring = spring<Float>(
        dampingRatio = 0.78f,
        stiffness = 380f,
    )

    // Critically damped spring (stiffness = 350f, dampingRatio = 1.0f) for smooth high-refresh-rate
    // deceleration, zero overshoot, and 1:1 velocity continuity with Predictive Back gestures.
    val pageEnterSpec = spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = PageSpringStiffness,
        visibilityThreshold = IntOffset(1, 1),
    )

    val pagePopSpec = spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = PageSpringStiffness,
        visibilityThreshold = IntOffset(1, 1),
    )

    val pageScrimSpec = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = PageSpringStiffness,
        visibilityThreshold = 0.002f,
    )

    fun pageEnterTransition(): EnterTransition = slideInHorizontally(
        initialOffsetX = { it },
        animationSpec = pageEnterSpec,
    )

    fun pageExitTransition(): ExitTransition = slideOutHorizontally(
        targetOffsetX = { -(it * PageParallaxFraction).roundToInt() },
        animationSpec = pageEnterSpec,
    )

    fun pagePopEnterTransition(): EnterTransition = slideInHorizontally(
        initialOffsetX = { -(it * PageParallaxFraction).roundToInt() },
        animationSpec = pagePopSpec,
    )

    fun pagePopExitTransition(): ExitTransition = slideOutHorizontally(
        targetOffsetX = { it },
        animationSpec = pagePopSpec,
    )

    // Silky zero-ghost fade-through with subtle 1.5% depth lift for top-level navigation tabs:
    // outgoing tab dissolves smoothly before incoming tab glides into focus (~290ms total).
    fun tabEnterTransition(forward: Boolean = true): EnterTransition =
        fadeIn(
            tween(
                durationMillis = TabEnterDurationMs,
                delayMillis = TabEnterDelayMs,
                easing = SmoothOutEasing,
            ),
        ) + scaleIn(
            initialScale = 0.985f,
            transformOrigin = TransformOrigin(0.5f, 0.35f),
            animationSpec = tween(
                durationMillis = TabEnterDurationMs + 25,
                delayMillis = TabEnterDelayMs,
                easing = SmoothOutEasing,
            ),
        )

    fun tabExitTransition(forward: Boolean = true): ExitTransition =
        fadeOut(
            tween(
                durationMillis = TabExitDurationMs,
                easing = FastOutSlowInEasing,
            ),
        )

    val expandEnter: EnterTransition =
        expandVertically(animationSpec = tween<IntSize>(220, easing = SmoothOutEasing)) +
            fadeIn(animationSpec = tween(160, easing = SmoothOutEasing))

    val shrinkExit: ExitTransition =
        shrinkVertically(animationSpec = tween<IntSize>(180, easing = FastOutSlowInEasing)) +
            fadeOut(animationSpec = tween(120, easing = FastOutSlowInEasing))
}

/**
 * Wraps the root "home" destination inside NavHost to provide a zero-recomposition GPU depth scrim
 * synchronized with both push/pop spring transitions and interactive Predictive Back edge-swipes.
 * Also reports [isSettled] so expensive backdrop blurs can pause cleanly during horizontal motion.
 */
@Composable
fun AnimatedContentScope.PrismHomeDepthContainer(
    modifier: Modifier = Modifier,
    content: @Composable (isSettledState: State<Boolean>) -> Unit,
) {
    val isDark = LocalPrismSurfaces.current.isDark
    val targetDim = if (isDark) 0.38f else 0.18f
    val scrimAlphaState = transition.animateFloat(
        transitionSpec = { PrismMotion.pageScrimSpec },
        label = "homeDepthScrim",
    ) { state ->
        if (state == EnterExitState.Visible) 0f else targetDim
    }
    val isSettledState = remember(transition) {
        derivedStateOf {
            transition.currentState == EnterExitState.Visible &&
                transition.targetState == EnterExitState.Visible
        }
    }

    CompositionLocalProvider(LocalPrismPageSettledState provides isSettledState) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    val alpha = scrimAlphaState.value
                    if (alpha > 0.003f) {
                        drawRect(color = Color.Black.copy(alpha = alpha))
                    }
                },
        ) {
            content(isSettledState)
        }
    }
}

/**
 * Wraps secondary NavHost destinations with spatial sheet transitions:
 * - While sliding in or out as the foreground page (including interactive Predictive Back), clips
 *   the page dynamically to the device's physical screen rounded corners ([rememberScreenCornerShape])
 *   and casts a shape-conforming GPU elevation shadow with zero offscreen cost once settled.
 * - When pushed behind a child secondary page (e.g. Settings -> Update Center), switches cleanly
 *   to the synchronized depth dim scrim.
 */
@Composable
fun AnimatedContentScope.PrismSecondaryPageContainer(
    modifier: Modifier = Modifier,
    isBehindChild: Boolean = false,
    content: @Composable () -> Unit,
) {
    val isDark = LocalPrismSurfaces.current.isDark
    val screenCornerShape = rememberScreenCornerShape()

    var hasEnteredOnce by remember { mutableStateOf(false) }
    val currentState = transition.currentState
    val targetState = transition.targetState
    SideEffect {
        if (currentState == EnterExitState.Visible && !hasEnteredOnce) {
            hasEnteredOnce = true
        }
    }

    val isTransitioning = currentState != EnterExitState.Visible || targetState != EnterExitState.Visible
    val isBackgroundTransition = isTransitioning && (
        isBehindChild || (hasEnteredOnce && currentState == EnterExitState.PreEnter)
    )
    val isForegroundTransition = isTransitioning && !isBackgroundTransition

    val shadowVisibilityState = animateFloatAsState(
        targetValue = if (isForegroundTransition) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (isForegroundTransition) 60 else 150,
            easing = FastOutSlowInEasing,
        ),
        label = "secondarySheetShadow",
    )

    val targetDim = if (isDark) 0.38f else 0.18f
    val scrimAlphaState = transition.animateFloat(
        transitionSpec = { PrismMotion.pageScrimSpec },
        label = "secondaryDepthScrim",
    ) { state ->
        if (state != EnterExitState.Visible && isBackgroundTransition) targetDim else 0f
    }

    val isSettledState = remember(transition) {
        derivedStateOf {
            transition.currentState == EnterExitState.Visible &&
                transition.targetState == EnterExitState.Visible
        }
    }

    val maxElevationDp = if (isDark) 26.dp else 20.dp
    val ambientShadow = Color.Black.copy(alpha = if (isDark) 0.52f else 0.20f)
    val spotShadow = Color.Black.copy(alpha = if (isDark) 0.65f else 0.28f)

    CompositionLocalProvider(LocalPrismPageSettledState provides isSettledState) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer {
                    val clipActive = isForegroundTransition
                    shape = if (clipActive) screenCornerShape else RectangleShape
                    clip = clipActive
                    val shadowVis = shadowVisibilityState.value
                    shadowElevation = if (clipActive && shadowVis > 0.004f) {
                        maxElevationDp.toPx() * shadowVis
                    } else {
                        0f
                    }
                    ambientShadowColor = ambientShadow
                    spotShadowColor = spotShadow
                }
                .drawWithContent {
                    drawContent()
                    val dimAlpha = scrimAlphaState.value
                    if (dimAlpha > 0.003f) {
                        drawRect(color = Color.Black.copy(alpha = dimAlpha))
                    }
                },
        ) {
            content()
        }
    }
}

private object PrismRowIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PrismRowIndicationNode(interactionSource)

    override fun equals(other: Any?): Boolean = other === this
    override fun hashCode(): Int = 0x51A2B3C4
}

private class PrismRowIndicationNode(
    private val interactionSource: InteractionSource,
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var highlightAlpha = 0f
    private var animJob: Job? = null

    override fun onAttach() {
        coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                val wasPressed = pressCount > 0
                when (interaction) {
                    is PressInteraction.Press -> pressCount++
                    is PressInteraction.Release, is PressInteraction.Cancel ->
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                }
                val isPressed = pressCount > 0
                if (isPressed != wasPressed) {
                    animJob?.cancel()
                    animJob = coroutineScope.launch {
                        animate(
                            initialValue = highlightAlpha,
                            targetValue = if (isPressed) 1f else 0f,
                            animationSpec = tween(
                                durationMillis = if (isPressed) PrismMotion.RowPressInMs else PrismMotion.RowPressOutMs,
                                easing = FastOutSlowInEasing,
                            ),
                        ) { value, _ ->
                            highlightAlpha = value
                            invalidateDraw()
                        }
                    }
                }
            }
        }
    }

    override fun onDetach() {
        animJob = null
        highlightAlpha = 0f
    }

    override fun ContentDrawScope.draw() {
        if (highlightAlpha > 0.002f) {
            val isDark = currentValueOf(LocalPrismSurfaces).isDark
            val tint = if (isDark) {
                Color.White.copy(alpha = 0.085f * highlightAlpha)
            } else {
                Color.Black.copy(alpha = 0.055f * highlightAlpha)
            }
            drawRect(tint)
        }
        drawContent()
    }
}

internal data class PrismScaleIndication(
    val scaleDown: Float,
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PrismScaleIndicationNode(interactionSource, scaleDown)
}

private class PrismScaleIndicationNode(
    private val interactionSource: InteractionSource,
    private val scaleDown: Float,
) : Modifier.Node(), DrawModifierNode {
    private var currentScale = 1f
    private var animJob: Job? = null

    override fun onAttach() {
        coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                val wasPressed = pressCount > 0
                when (interaction) {
                    is PressInteraction.Press -> pressCount++
                    is PressInteraction.Release, is PressInteraction.Cancel ->
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                }
                val isPressed = pressCount > 0
                if (isPressed != wasPressed) {
                    animJob?.cancel()
                    animJob = coroutineScope.launch {
                        animate(
                            initialValue = currentScale,
                            targetValue = if (isPressed) scaleDown else 1f,
                            animationSpec = PrismMotion.PressSpring,
                        ) { value, _ ->
                            currentScale = value
                            invalidateDraw()
                        }
                    }
                }
            }
        }
    }

    override fun onDetach() {
        animJob = null
        currentScale = 1f
    }

    override fun ContentDrawScope.draw() {
        val s = currentScale
        if (abs(s - 1f) > 0.0005f) {
            scale(s, s) {
                this@draw.drawContent()
            }
        } else {
            drawContent()
        }
    }
}

/**
 * Instant soft press highlight for list rows (replaces harsh M3 ripple).
 * Implemented via Compose 1.7 [IndicationNodeFactory] for zero subcomposition and zero idle animation overhead.
 */
fun Modifier.prismRowClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = this.clickable(
    interactionSource = null,
    indication = PrismRowIndication,
    enabled = enabled,
    onClick = onClick,
)

/**
 * Spring press scale feedback for combined tap + long-press cards (e.g., Proxies node grid).
 * Implemented via Compose 1.7 [IndicationNodeFactory] so idle cards allocate zero subcompositions or render layers.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.prismCombinedPressable(
    enabled: Boolean = true,
    scaleDown: Float = 0.968f,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = this.combinedClickable(
    interactionSource = null,
    indication = PrismScaleIndication(scaleDown),
    enabled = enabled,
    onClick = onClick,
    onLongClick = onLongClick,
)

/**
 * Unified TopAppBar navigation/action icon button for secondary screens:
 * crisp GPU spring press scale + subtle circular press tint matching PrismTopIconButton.
 */
@Composable
fun PrismBarIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val isDark = LocalPrismSurfaces.current.isDark
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (pressed && enabled) 0.86f else 1f,
        animationSpec = PrismMotion.PressSpring,
        label = "barBtnScale",
    )
    val bgTintState = animateColorAsState(
        targetValue = if (pressed && enabled) {
            if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(if (pressed) PrismMotion.RowPressInMs else PrismMotion.RowPressOutMs),
        label = "barBtnTint",
    )

    Box(
        modifier = modifier
            .size(40.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
                alpha = if (enabled) 1f else 0.45f
            }
            .clip(CircleShape)
            .drawBehind {
                val c = bgTintState.value
                if (c.alpha > 0.002f) {
                    drawCircle(c)
                }
            }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
