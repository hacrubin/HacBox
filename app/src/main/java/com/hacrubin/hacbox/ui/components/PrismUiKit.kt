package com.hacrubin.hacbox.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Refined, Apple/FlClash-style subtle tactile haptic cues using native Android haptic constants.
 */
object HacHaptics {
    // Platform linear-motor edge bounce haptic code (gracefully falls back to standard constants)
    private const val EDGE_BOUNCE_HAPTIC_ID = 307

    fun tabTick(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    fun selectTick(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    fun actionConfirm(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        view.performHapticFeedback(code)
    }

    fun overscrollEdge(view: View) {
        if (view.performHapticFeedback(EDGE_BOUNCE_HAPTIC_ID)) return
        val fallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(fallback)
    }
}

/**
 * Tactile press scale spring feedback via Compose 1.7 [IndicationNodeFactory]
 * (zero subcomposition, zero relayout, zero idle layer allocation).
 */
fun Modifier.prismPressable(
    enabled: Boolean = true,
    scaleDown: Float = 0.968f,
    onClick: () -> Unit,
): Modifier = this.clickable(
    interactionSource = null,
    indication = PrismScaleIndication(scaleDown),
    enabled = enabled,
    onClick = onClick,
)

/**
 * Plush Q-bouncy liquid-capsule switch matching prism_ui/lib/switch.dart:
 * - Solid filled track, zero M3 ripple rings
 * - Jelly horizontal elongation sin(pi * t) + press lift + haptic tick
 */
@Composable
fun PrismSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val surfaces = LocalPrismSurfaces.current
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = PrismMotion.SwitchSpring,
        label = "switchProgress",
    )

    val trackColor by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.primary
        } else {
            if (surfaces.isDark) Color(0xFF3A3A3C) else Color(0xFFE0E0E6)
        },
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "switchTrack",
    )

    val density = LocalDensity.current
    val trackWidth = 52.dp
    val trackHeight = 31.dp
    val thumbHeight = 25.dp
    val pad = 3.dp

    val clamped = progress.coerceIn(0f, 1f)
    val midStretch = sin(PI * clamped).toFloat() * 7.0f
    val pressStretch = if (pressed) 4.5f else 0f
    val thumbWidth = thumbHeight + (midStretch + pressStretch).dp
    val maxTravelPx = with(density) { (trackWidth - pad * 2 - thumbWidth).coerceAtLeast(0.dp).toPx() }
    val padPx = with(density) { pad.toPx() }

    Box(
        modifier = modifier
            .size(width = trackWidth, height = trackHeight)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(!checked)
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset((padPx + maxTravelPx * clamped).roundToInt(), 0) }
                .size(width = thumbWidth, height = thumbHeight)
                .shadow(
                    elevation = if (pressed) 6.dp else 3.5.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = 0.14f),
                    spotColor = Color.Black.copy(alpha = 0.24f),
                )
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/**
 * Q-bouncy circular checkbox replacing clunky native Material Checkbox.
 */
@Composable
fun PrismCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val surfaces = LocalPrismSurfaces.current
    val haptics = LocalHapticFeedback.current
    val bounceScale by animateFloatAsState(
        targetValue = if (checked) 1f else 0.92f,
        animationSpec = spring(
            dampingRatio = 0.48f,
            stiffness = 500f,
        ),
        label = "checkboxBounce",
    )
    val fillColor by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(180),
        label = "checkboxFill",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.primary
        } else {
            if (surfaces.isDark) Color(0xFF5C5C60) else Color(0xFFC8C8D0)
        },
        animationSpec = tween(180),
        label = "checkboxBorder",
    )

    Box(
        modifier = modifier
            .size(24.dp)
            .graphicsLayer {
                scaleX = bounceScale
                scaleY = bounceScale
            }
            .clip(CircleShape)
            .background(fillColor)
            .border(width = 1.8.dp, color = borderColor, shape = CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(!checked)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            HacIcon(
                glyph = HacGlyph.Check,
                size = 14.dp,
                tint = MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
}

@Composable
fun PrismGroupedCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    FlCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = cornerRadius,
        contentPadding = PaddingValues(0.dp),
        content = content,
    )
}

@Composable
fun PrismHairlineDivider(
    startIndent: Dp = 18.dp,
    endIndent: Dp = 0.dp,
) {
    val surfaces = LocalPrismSurfaces.current
    HorizontalDivider(
        modifier = Modifier.padding(start = startIndent, end = endIndent),
        thickness = 0.5.dp,
        color = if (surfaces.isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.06f),
    )
}

@Composable
fun PrismGroupLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 14.dp, bottom = 6.dp, top = 4.dp),
    )
}

@Composable
fun PrismSettingRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    glyph: HacGlyph? = null,
    valueText: String? = null,
    showChevron: Boolean = true,
    destructive: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    val textColor = if (destructive) Color(0xFFFF3B30) else MaterialTheme.colorScheme.onSurface
    val iconTint = if (destructive) Color(0xFFFF3B30) else MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.prismRowClickable(onClick = onClick) else Modifier)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            if (glyph != null) {
                HacIcon(
                    glyph = glyph,
                    size = 20.dp,
                    tint = iconTint,
                )
                Spacer(Modifier.width(14.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!valueText.isNullOrBlank()) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = valueText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 175.dp),
                    )
                }
                if (showChevron && onClick != null) {
                    Spacer(Modifier.width(4.dp))
                    HacIcon(
                        glyph = HacGlyph.ChevronRight,
                        size = 16.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = if (surfaces.isDark) 0.72f else 0.58f,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
fun PrismSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    glyph: HacGlyph? = null,
) {
    PrismSettingRow(
        title = title,
        glyph = glyph,
        showChevron = false,
        onClick = { onCheckedChange(!checked) },
        modifier = modifier,
        trailing = {
            PrismSwitch(checked = checked, onCheckedChange = onCheckedChange)
        },
    )
}

@Composable
fun PrismDropdownRow(
    title: String,
    valueText: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    actions: () -> List<PrismMenuAction>,
    modifier: Modifier = Modifier,
    glyph: HacGlyph? = null,
) {
    Box(modifier = modifier.fillMaxWidth()) {
        PrismSettingRow(
            title = title,
            glyph = glyph,
            showChevron = false,
            onClick = { onExpandedChange(true) },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val chevronRotation by animateFloatAsState(
                        targetValue = if (expanded) 180f else 0f,
                        animationSpec = PrismMotion.SegmentedSpring,
                        label = "dropdown_chevron",
                    )
                    Text(
                        text = valueText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 185.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    HacIcon(
                        glyph = HacGlyph.ChevronDown,
                        size = 16.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = if (LocalPrismSurfaces.current.isDark) 0.78f else 0.65f,
                        ),
                        modifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
                    )
                }
            },
        )
        if (expanded) {
            val density = LocalDensity.current
            val menuOffset = remember(density) {
                with(density) { IntOffset((-8).dp.roundToPx(), 48.dp.roundToPx()) }
            }
            PrismPopoverMenu(
                expanded = true,
                onDismissRequest = { onExpandedChange(false) },
                offset = menuOffset,
                minWidth = 168.dp,
                maxWidth = 248.dp,
                actions = actions(),
            )
        }
    }
}

/**
 * Renders the HacBox dual-squircle refraction brand mark dynamically tinted to the current
 * theme accent color (`MaterialTheme.colorScheme.primary`, including Material You dynamic color)
 * and Light / Dark / Pure-Black surface palette — matching the exact 72/108 adaptive-icon geometry.
 */
@Composable
fun HacBoxAppIcon(
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
    cornerRadius: Dp = 9.dp,
    showBorder: Boolean = true,
) {
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val isDark = surfaces.isDark
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val borderColor = if (isDark) {
        Color.White.copy(alpha = 0.06f)
    } else {
        Color.Black.copy(alpha = 0.08f)
    }

    val bgStart = if (isDark) {
        lerp(surfaces.block, primary, 0.08f)
    } else {
        Color.White
    }
    val bgEnd = if (isDark) {
        lerp(surfaces.card, primary, 0.14f)
    } else {
        lerp(Color(0xFFF3F5FA), primary, 0.07f)
    }
    val cubeTop = lerp(primary, Color.White, if (isDark) 0.24f else 0.30f)
    val cubeMid = primary
    val cubeBottom = lerp(primary, Color.Black, if (isDark) 0.18f else 0.22f)
    val glassFill = if (isDark) {
        lerp(surfaces.card, Color.White, 0.20f).copy(alpha = 0.72f)
    } else {
        Color.White.copy(alpha = 0.84f)
    }
    val glassStroke = if (isDark) {
        Color.White.copy(alpha = 0.38f)
    } else {
        Color.White.copy(alpha = 0.96f)
    }
    val coreDotColor = primary.copy(alpha = if (isDark) 0.44f else 0.25f)

    Box(
        modifier = modifier
            .size(size)
            .clip(shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Map adaptive-icon 72x72 safe zone (viewport coords 18..90) onto canvas 0..w
            val s = this.size.minDimension / 72f
            fun cx(v: Float) = (v - 18f) * s
            fun cy(v: Float) = (v - 18f) * s
            fun dim(v: Float) = v * s

            // 1. Theme-adaptive canvas backdrop
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(bgStart, bgEnd),
                    start = Offset(0f, 0f),
                    end = Offset(this.size.width, this.size.height),
                ),
            )

            // 2. Primary plush accent jelly squircle (gradient derived live from theme primary)
            drawRoundRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.0f to cubeTop,
                        0.55f to cubeMid,
                        1.0f to cubeBottom,
                    ),
                    start = Offset(cx(34f), cy(30f)),
                    end = Offset(cx(78f), cy(75f)),
                ),
                topLeft = Offset(cx(33f), cy(30f)),
                size = Size(dim(45f), dim(45f)),
                cornerRadius = CornerRadius(dim(11f), dim(11f)),
            )

            // 3. Overlapping frosted glass refraction squircle
            drawRoundRect(
                color = glassFill,
                topLeft = Offset(cx(27f), cy(42f)),
                size = Size(dim(39f), dim(39f)),
                cornerRadius = CornerRadius(dim(10f), dim(10f)),
            )
            drawRoundRect(
                color = glassStroke,
                topLeft = Offset(cx(27.8f), cy(42.8f)),
                size = Size(dim(37.4f), dim(37.4f)),
                cornerRadius = CornerRadius(dim(9.5f), dim(9.5f)),
                style = Stroke(width = dim(1.6f)),
            )

            // 4. Soft translucent accent core dot inside glass overlap
            drawRoundRect(
                color = coreDotColor,
                topLeft = Offset(cx(37f), cy(49f)),
                size = Size(dim(25f), dim(25f)),
                cornerRadius = CornerRadius(dim(6f), dim(6f)),
            )
        }
        if (showBorder && !isDark) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(width = 0.6.dp, color = borderColor, shape = shape),
            )
        }
    }
}

/**
 * Unified progressive frosted-blur header:
 * - Hardware-accelerated progressive vertical blur (`HazeProgressive.verticalGradient`) layered
 *   with a monotone-curved page-color fade and a soft bottom feather skirt (zero hard seam).
 * - Leading title/brand sits directly on the frosted backdrop with NO capsule pill wrapper.
 * - Optional [subHeader] slot (e.g. search bar or group tabs) shares the same progressive frost.
 */
object PrismHeaderDefaults {
    val ContentHeight = 54.dp
    val BlurSkirtHeight = 14.dp
}

@OptIn(ExperimentalHazeApi::class)
@Composable
fun PrismFloatingHeader(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    hazeSourceKey: Any? = null,
    blurAllowed: Boolean = true,
    scrimColor: Color = LocalPrismSurfaces.current.page,
    onHeaderHeightChanged: ((Int) -> Unit)? = null,
    leading: @Composable RowScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    subHeader: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    val pageSettledState = LocalPrismPageSettledState.current
    val headerHazeStyle = remember(scrimColor) {
        HazeStyle(
            backgroundColor = scrimColor,
            tints = emptyList(),
            // Keep fallback tint transparent so our monotone vertical fadeBrush handles
            // transitions cleanly with zero rectangular flash when blur pauses mid-slide.
            fallbackTint = HazeTint(Color.Transparent),
            blurRadius = 20.dp,
            noiseFactor = 0f,
        )
    }
    // Monotone-curved vertical fade (light: 0.94 -> 0.66 -> 0.0)
    val fadeBrush = remember(surfaces.isDark, scrimColor) {
        if (surfaces.isDark) {
            Brush.verticalGradient(
                0.00f to scrimColor.copy(alpha = 0.92f),
                0.30f to scrimColor.copy(alpha = 0.80f),
                0.60f to scrimColor.copy(alpha = 0.56f),
                0.82f to scrimColor.copy(alpha = 0.24f),
                1.00f to scrimColor.copy(alpha = 0.00f),
            )
        } else {
            Brush.verticalGradient(
                0.00f to scrimColor.copy(alpha = 0.94f),
                0.30f to scrimColor.copy(alpha = 0.84f),
                0.60f to scrimColor.copy(alpha = 0.66f),
                0.82f to scrimColor.copy(alpha = 0.30f),
                1.00f to scrimColor.copy(alpha = 0.00f),
            )
        }
    }

    val backdropAlphaState = animateFloatAsState(
        targetValue = if (blurAllowed) 1f else 0f,
        animationSpec = tween(160),
        label = "headerBackdropAlpha",
    )

    Box(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer { alpha = backdropAlphaState.value }
                .hazeEffect(state = hazeState, style = headerHazeStyle) {
                    blurEnabled = pageSettledState.value && blurAllowed
                    inputScale = HazeInputScale.Fixed(0.4f)
                    if (hazeSourceKey != null) {
                        canDrawArea = { area -> area.key == hazeSourceKey }
                    }
                    progressive = HazeProgressive.verticalGradient(
                        easing = FastOutSlowInEasing,
                        startIntensity = 1f,
                        endIntensity = 0f,
                        preferPerformance = true,
                    )
                }
                .background(fadeBrush),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = PrismHeaderDefaults.BlurSkirtHeight)
                .onSizeChanged { size -> onHeaderHeightChanged?.invoke(size.height) }
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PrismHeaderDefaults.ContentHeight)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = leading,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = actions,
                )
            }
            subHeader?.invoke(this)
        }
    }
}

/**
 * Unified frosted header for all secondary screens:
 * circular elevated Back button + crisp title directly on progressive frosted blur + circular actions.
 */
@Composable
fun PrismSecondaryHeader(
    title: String,
    hazeState: HazeState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    hazeSourceKey: Any? = null,
    blurAllowed: Boolean = true,
    onHeaderHeightChanged: ((Int) -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    subHeader: (@Composable ColumnScope.() -> Unit)? = null,
) {
    PrismFloatingHeader(
        hazeState = hazeState,
        modifier = modifier,
        hazeSourceKey = hazeSourceKey,
        blurAllowed = blurAllowed,
        onHeaderHeightChanged = onHeaderHeightChanged,
        leading = {
            PrismTopIconButton(
                glyph = HacGlyph.Back,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                onClick = onBack,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = actions,
        subHeader = subHeader,
    )
}

@Immutable
data class PrismTabItem<T>(
    val value: T,
    val label: String,
    val badge: String? = null,
)

/**
 * Unified horizontal scrollable capsule Tab Bar with continuous 120Hz liquid sliding indicator:
 * - When [pagePositionProvider] is supplied (e.g. from HorizontalPager's `currentPage + offsetFraction`),
 *   the solid primary capsule glides and morphs width 1:1 with the user's finger in real time on GPU.
 * - Falls back to silky spring animation when used standalone without a pager.
 * - Automatically scrolls the active tab smoothly into the comfortable center band.
 */
@Composable
fun <T> PrismScrollableTabBar(
    items: List<PrismTabItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
    pagePositionProvider: (() -> Float)? = null,
) {
    if (items.isEmpty()) return
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val inactiveTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    val view = LocalView.current
    val scrollState = rememberScrollState()

    val selectedIndex = remember(items, selected) {
        items.indexOfFirst { it.value == selected }.coerceAtLeast(0)
    }
    val fallbackPosition = if (pagePositionProvider == null) {
        animateFloatAsState(
            targetValue = selectedIndex.toFloat(),
            animationSpec = PrismMotion.DockLensSpring,
            label = "scrollTabFallbackPos",
        )
    } else {
        null
    }

    // Exact measured (leftPx, widthPx) of every tab inside the inner Row coordinate space
    val tabBounds = remember { mutableStateMapOf<Int, Pair<Float, Float>>() }
    var viewportWidthPx by remember { mutableIntStateOf(0) }

    // Smoothly scroll the tab strip so the active capsule stays comfortably centered
    LaunchedEffect(selectedIndex, viewportWidthPx, tabBounds.size) {
        val bounds = tabBounds[selectedIndex] ?: return@LaunchedEffect
        if (viewportWidthPx <= 0) return@LaunchedEffect
        val tabCenter = bounds.first + bounds.second * 0.5f
        val targetScroll = (tabCenter - viewportWidthPx * 0.5f)
            .roundToInt()
            .coerceIn(0, scrollState.maxValue)
        scrollState.animateScrollTo(
            value = targetScroll,
            animationSpec = tween(durationMillis = 280, easing = PrismMotion.SmoothOutEasing),
        )
    }

    val lastIdx = (items.size - 1).coerceAtLeast(0)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { viewportWidthPx = it.width },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(contentPadding)
                .drawBehind {
                    val corner = CornerRadius(size.height / 2f, size.height / 2f)

                    // 1. Draw crisp borderless inactive capsule backgrounds
                    tabBounds.forEach { (idx, pair) ->
                        if (idx <= lastIdx) {
                            drawRoundRect(
                                color = surfaces.card,
                                topLeft = Offset(pair.first, 0f),
                                size = Size(pair.second, size.height),
                                cornerRadius = corner,
                            )
                        }
                    }

                    // 2. Draw continuous 1:1 finger-tracked primary sliding capsule on top
                    val rawPos = (pagePositionProvider?.invoke() ?: fallbackPosition?.value ?: selectedIndex.toFloat())
                        .coerceIn(0f, lastIdx.toFloat())
                    val fromIdx = floor(rawPos).toInt().coerceIn(0, lastIdx)
                    val toIdx = ceil(rawPos).toInt().coerceIn(0, lastIdx)
                    val frac = (rawPos - fromIdx).coerceIn(0f, 1f)
                    val b0 = tabBounds[fromIdx]
                    val b1 = tabBounds[toIdx] ?: b0
                    if (b0 != null && b1 != null) {
                        val curLeft = b0.first + (b1.first - b0.first) * frac
                        val curWidth = b0.second + (b1.second - b0.second) * frac
                        drawRoundRect(
                            color = primary,
                            topLeft = Offset(curLeft, 0f),
                            size = Size(curWidth, size.height),
                            cornerRadius = corner,
                        )
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val baseLabelStyle = MaterialTheme.typography.labelLarge.copy(
                fontSize = 13.sp,
                letterSpacing = (-0.1).sp,
            )
            val baseBadgeStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)

            items.forEachIndexed { index, item ->
                val isBold by remember(index, pagePositionProvider, lastIdx) {
                    derivedStateOf {
                        val pos = (pagePositionProvider?.invoke() ?: fallbackPosition?.value ?: selectedIndex.toFloat())
                            .coerceIn(0f, lastIdx.toFloat())
                        (1f - abs(pos - index)) > 0.5f
                    }
                }
                val labelColorProducer = remember(index, pagePositionProvider, lastIdx, inactiveTextColor, onPrimary, fallbackPosition) {
                    ColorProducer {
                        val pos = (pagePositionProvider?.invoke() ?: fallbackPosition?.value ?: selectedIndex.toFloat())
                            .coerceIn(0f, lastIdx.toFloat())
                        val p = (1f - abs(pos - index)).coerceIn(0f, 1f)
                        lerp(inactiveTextColor, onPrimary, p)
                    }
                }
                val badgeColorProducer = remember(index, pagePositionProvider, lastIdx, inactiveTextColor, onPrimary, fallbackPosition) {
                    ColorProducer {
                        val pos = (pagePositionProvider?.invoke() ?: fallbackPosition?.value ?: selectedIndex.toFloat())
                            .coerceIn(0f, lastIdx.toFloat())
                        val p = (1f - abs(pos - index)).coerceIn(0f, 1f)
                        lerp(inactiveTextColor.copy(alpha = 0.65f), onPrimary.copy(alpha = 0.85f), p)
                    }
                }

                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .onGloballyPositioned { coords ->
                            val x = coords.positionInParent().x
                            val w = coords.size.width.toFloat()
                            val prev = tabBounds[index]
                            if (prev == null || abs(prev.first - x) > 0.5f || abs(prev.second - w) > 0.5f) {
                                tabBounds[index] = x to w
                            }
                        }
                        .clip(CircleShape)
                        .prismPressable(scaleDown = 0.94f) {
                            if (index != selectedIndex) {
                                HacHaptics.tabTick(view)
                                onSelect(item.value)
                            }
                        }
                        .padding(horizontal = 15.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        BasicText(
                            text = item.label,
                            style = baseLabelStyle.copy(
                                fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = labelColorProducer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!item.badge.isNullOrBlank()) {
                            BasicText(
                                text = item.badge,
                                style = baseBadgeStyle,
                                color = badgeColorProducer,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun <T> PrismSegmentedControl(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trackColor: Color = LocalPrismSurfaces.current.block,
    indicatorColor: Color = if (LocalPrismSurfaces.current.isDark) LocalPrismSurfaces.current.inset else Color.White,
    trackBorderBrush: Brush? = null,
    pagePositionProvider: (() -> Float)? = null,
) {
    if (options.isEmpty()) return
    val surfaces = LocalPrismSurfaces.current
    val primary = MaterialTheme.colorScheme.primary
    val inactiveTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    val view = LocalView.current
    val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
    val lastIdx = (options.size - 1).coerceAtLeast(0)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(CircleShape)
            .background(trackColor)
            .then(
                if (trackBorderBrush != null) {
                    Modifier.border(0.8.dp, trackBorderBrush, CircleShape)
                } else {
                    Modifier
                },
            )
            .padding(3.5.dp),
    ) {
        val density = LocalDensity.current
        val count = options.size.coerceAtLeast(1)
        val slotWidth = maxWidth / count
        val slotWidthPx = with(density) { slotWidth.toPx() }
        val fallbackOffsetPx = if (pagePositionProvider == null) {
            animateFloatAsState(
                targetValue = slotWidthPx * selectedIndex,
                animationSpec = PrismMotion.SegmentedSpring,
                label = "segmentedOffsetPx",
            )
        } else {
            null
        }

        Box(
            modifier = Modifier
                .graphicsLayer {
                    val livePos = pagePositionProvider?.invoke()
                    translationX = if (livePos != null) {
                        slotWidthPx * livePos.coerceIn(0f, lastIdx.toFloat())
                    } else {
                        fallbackOffsetPx?.value ?: (slotWidthPx * selectedIndex)
                    }
                }
                .width(slotWidth)
                .fillMaxHeight()
                .then(
                    if (!surfaces.isDark) {
                        Modifier.shadow(
                            elevation = 5.dp,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = Color.Black.copy(alpha = 0.05f),
                            spotColor = Color.Black.copy(alpha = 0.10f),
                        )
                    } else {
                        Modifier
                    },
                )
                .clip(CircleShape)
                .background(indicatorColor),
        )

        val labelFontSize = if (count >= 5) 12.sp else 13.sp
        val baseLabelStyle = MaterialTheme.typography.labelLarge.copy(
            fontSize = labelFontSize,
            letterSpacing = (-0.1).sp,
        )

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { index, item ->
                val isSelected = item == selected
                val isBold = if (pagePositionProvider != null) {
                    val boldState by remember(index, pagePositionProvider, lastIdx) {
                        derivedStateOf {
                            val pos = pagePositionProvider().coerceIn(0f, lastIdx.toFloat())
                            (1f - abs(pos - index)) > 0.5f
                        }
                    }
                    boldState
                } else {
                    isSelected
                }
                val fallbackColorState = if (pagePositionProvider == null) {
                    animateColorAsState(
                        targetValue = if (isSelected) primary else inactiveTextColor,
                        animationSpec = tween(180),
                        label = "segText",
                    )
                } else {
                    null
                }
                val textColorProducer = remember(index, pagePositionProvider, lastIdx, inactiveTextColor, primary, fallbackColorState) {
                    ColorProducer {
                        if (pagePositionProvider != null) {
                            val pos = pagePositionProvider().coerceIn(0f, lastIdx.toFloat())
                            val p = (1f - abs(pos - index)).coerceIn(0f, 1f)
                            lerp(inactiveTextColor, primary, p)
                        } else {
                            fallbackColorState?.value ?: if (isSelected) primary else inactiveTextColor
                        }
                    }
                }
                val interactionSource = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable(
                            enabled = enabled,
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = {
                                if (!isSelected) {
                                    HacHaptics.tabTick(view)
                                    onSelect(item)
                                }
                            },
                        )
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = labelOf(item),
                        style = baseLabelStyle.copy(
                            fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = textColorProducer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun PrismTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    modifier: Modifier = Modifier,
    label: String? = null,
    keepPlaceholder: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 6,
    enabled: Boolean = true,
    mono: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val imeVisible = WindowInsets.isImeVisible
    val borderColor by animateColorAsState(
        targetValue = if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(160),
        label = "inputBorder",
    )

    // Trigger bringIntoView only when IME opens on a focused field (never per-pixel during IME hide/swipe-back).
    LaunchedEffect(focused, imeVisible) {
        if (focused && imeVisible) {
            delay(80L)
            runCatching { bringIntoViewRequester.bringIntoView() }
        }
    }

    Column(modifier = modifier.bringIntoViewRequester(bringIntoViewRequester)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (surfaces.isDark) surfaces.block else Color(0xFFEBECEF))
                .then(
                    if (focused || borderColor.alpha > 0.01f) {
                        Modifier.border(1.3.dp, borderColor, RoundedCornerShape(14.dp))
                    } else {
                        Modifier
                    },
                )
                .padding(
                    start = 14.dp,
                    end = if (trailing != null) 8.dp else 14.dp,
                    top = 12.dp,
                    bottom = 12.dp,
                ),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty() && (label.isNullOrBlank() || keepPlaceholder)) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.34f),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = singleLine,
                    minLines = minLines,
                    maxLines = maxLines,
                    keyboardOptions = keyboardOptions,
                    visualTransformation = visualTransformation,
                    interactionSource = interactionSource,
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (trailing != null) {
                Spacer(Modifier.width(6.dp))
                trailing()
            }
        }
    }
}

/**
 * Seamless inset text field designed to sit inside a Prism grouped card (`surfaces.block` / `surfaces.card`)
 * separated by hairline dividers — matches native Prism dropdown/switch rows with zero nested box clutter.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun PrismGroupedTextFieldRow(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 4,
    enabled: Boolean = true,
    mono: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val imeVisible = WindowInsets.isImeVisible
    val labelColor by animateColorAsState(
        targetValue = if (focused) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.82f)
        },
        animationSpec = tween(160),
        label = "groupedInputLabel",
    )

    LaunchedEffect(focused, imeVisible) {
        if (focused && imeVisible) {
            delay(80L)
            runCatching { bringIntoViewRequester.bringIntoView() }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoViewRequester)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = labelColor,
        )
        Spacer(Modifier.height(4.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            keyboardOptions = keyboardOptions,
            interactionSource = interactionSource,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = if (mono) 13.5.sp else 15.sp,
                lineHeight = if (mono) 19.sp else 21.sp,
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * High-legibility FlClash / Apple Spotlight-style floating pill search bar:
 * Crisp hairline border even when unfocused so it never blends into light dialog surfaces;
 * pass [tonal] = true inside dialogs/sheets whose backdrop is `surfaces.card`.
 */
@Composable
fun PrismSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    tonal: Boolean = false,
    enabled: Boolean = true,
) {
    val surfaces = LocalPrismSurfaces.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val unfocusedBorder = if (surfaces.isDark) {
        Color.White.copy(alpha = if (tonal) 0.11f else 0.08f)
    } else {
        Color.Black.copy(alpha = if (tonal) 0.09f else 0.07f)
    }
    val borderColor by animateColorAsState(
        targetValue = if (focused) MaterialTheme.colorScheme.primary else unfocusedBorder,
        animationSpec = tween(160),
        label = "searchBorder",
    )
    val borderWidth = if (focused) 1.35.dp else 0.9.dp
    val shape = RoundedCornerShape(16.dp)
    val fill = if (tonal) surfaces.block else surfaces.card

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (!surfaces.isDark && !tonal) {
                    Modifier.shadow(
                        elevation = 5.dp,
                        shape = shape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.035f),
                        spotColor = Color.Black.copy(alpha = 0.07f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .background(fill)
            .border(borderWidth, borderColor, shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HacIcon(
            glyph = HacGlyph.Search,
            size = 17.dp,
            tint = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        )
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                interactionSource = interactionSource,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty() && enabled) {
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(surfaces.block)
                    .clickable { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                HacIcon(
                    glyph = HacGlyph.Close,
                    size = 11.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

data class PrismMenuAction(
    val title: String,
    val glyph: HacGlyph? = null,
    val selected: Boolean = false,
    val destructive: Boolean = false,
    val immediate: Boolean = false,
    val subActions: List<PrismMenuAction> = emptyList(),
    val onClick: () -> Unit = {},
)

/**
 * Waterdrop-waterfall Q-bouncy glass popover menu inspired by FlClash prism_ui/lib/popup.dart:
 *  1) Dual-spring waterdrop morph: an opening spring stretches from the anchor button corner
 *     with juicy overshoot, while a 55ms delayed corner spring relaxes the droplet capsule (42dp -> 22dp).
 *  2) Staggered waterfall row reveal: each action cascades down smoothly in 26ms steps.
 *  3) Collapses back into the waterdrop anchor smoothly before unmounting.
 */
class ScreenPointPopupPositionProvider(
    private val screenPoint: IntOffset,
    private val marginPx: Int = 28,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val x = (screenPoint.x - popupContentSize.width / 2).coerceIn(marginPx, maxX)
        val preferBelowY = screenPoint.y + 18
        val maxY = (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx)
        val y = if (preferBelowY + popupContentSize.height + marginPx <= windowSize.height) {
            preferBelowY
        } else {
            (screenPoint.y - popupContentSize.height - 18).coerceIn(marginPx, maxY)
        }
        return IntOffset(x, y)
    }
}

@Composable
fun PrismPopoverMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    actions: List<PrismMenuAction>,
    alignment: Alignment = Alignment.TopEnd,
    offset: IntOffset = IntOffset(0, 120),
    origin: TransformOrigin = TransformOrigin(0.90f, 0.0f),
    positionProvider: PopupPositionProvider? = null,
    minWidth: Dp = 132.dp,
    maxWidth: Dp = 224.dp,
) {
    if (!expanded) return

    val surfaces = LocalPrismSurfaces.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val scrollState = rememberScrollState()

    val openProgress = remember { Animatable(0f) }
    val cornerProgress = remember { Animatable(0f) }
    val subOpenProgress = remember { Animatable(0f) }
    var expandedSubmenuIdx by remember { mutableIntStateOf(-1) }
    var displayedSubmenuIdx by remember { mutableIntStateOf(-1) }
    val submenuRowTopsPx = remember { mutableStateMapOf<Int, Int>() }
    val selectedIndex = remember(actions) { actions.indexOfFirst { it.selected } }
    val hasAnySubmenus = remember(actions) { actions.any { it.subActions.isNotEmpty() } }
    val maxSubmenuCount = remember(actions) { actions.maxOfOrNull { it.subActions.size } ?: 0 }
    val placeSubmenuOnLeft = alignment == Alignment.TopEnd ||
        alignment == Alignment.BottomEnd ||
        alignment == Alignment.CenterEnd

    // ColorOS-inspired critically-smooth fluid expansion (zero harsh rubber overshoot)
    val fluidOpenSpec = remember {
        spring<Float>(dampingRatio = 0.86f, stiffness = 460f)
    }
    val submenuOpenSpec = remember {
        spring<Float>(dampingRatio = 0.92f, stiffness = 540f)
    }

    LaunchedEffect(Unit) {
        // Center currently selected option immediately for long scrollable dropdowns (e.g. 16 protocols)
        if (selectedIndex > 3) {
            val estRowPx = with(density) { 44.dp.toPx() }
            val estViewportPx = with(density) { 336.dp.toPx() }
            val targetPx = (selectedIndex * estRowPx - estViewportPx * 0.35f).toInt().coerceAtLeast(0)
            scrollState.scrollTo(targetPx)
        }
        launch {
            openProgress.animateTo(
                targetValue = 1f,
                animationSpec = fluidOpenSpec,
            )
        }
        launch {
            delay(30L)
            cornerProgress.animateTo(
                targetValue = 1f,
                animationSpec = PrismMotion.PopoverCornerSpring,
            )
        }
    }

    LaunchedEffect(expandedSubmenuIdx) {
        if (expandedSubmenuIdx >= 0) {
            displayedSubmenuIdx = expandedSubmenuIdx
            subOpenProgress.snapTo(0f)
            subOpenProgress.animateTo(
                targetValue = 1f,
                animationSpec = submenuOpenSpec,
            )
        } else if (displayedSubmenuIdx >= 0) {
            subOpenProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(110, easing = FastOutSlowInEasing),
            )
            displayedSubmenuIdx = -1
        }
    }

    fun dismissWithMorph(after: (() -> Unit)? = null) {
        scope.launch {
            launch { subOpenProgress.animateTo(0f, tween(85)) }
            launch { cornerProgress.animateTo(0f, tween(90)) }
            openProgress.animateTo(0f, tween(115, easing = FastOutSlowInEasing))
            after?.invoke()
            onDismissRequest()
        }
    }

    val p = openProgress.value.coerceAtLeast(0f)
    val c = cornerProgress.value.coerceIn(0f, 1f)
    val cornerDp = (28f - 8f * c).dp
    val shape = RoundedCornerShape(cornerDp)
    val surfaceColor = if (surfaces.isDark) Color(0xFF282A2E) else Color.White
    val borderColor = if (surfaces.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)

    val topFadeAlpha by animateFloatAsState(
        targetValue = if (scrollState.canScrollBackward) 1f else 0f,
        animationSpec = tween(160),
        label = "menu_top_fade",
    )
    val bottomFadeAlpha by animateFloatAsState(
        targetValue = if (scrollState.canScrollForward) 1f else 0f,
        animationSpec = tween(160),
        label = "menu_bottom_fade",
    )
    val scrollbarAlpha by animateFloatAsState(
        targetValue = when {
            scrollState.maxValue <= 0 -> 0f
            scrollState.isScrollInProgress -> 0.45f
            else -> 0.16f
        },
        animationSpec = tween(if (scrollState.isScrollInProgress) 120 else 420),
        label = "menu_scrollbar_alpha",
    )
    val thumbColor = MaterialTheme.colorScheme.onSurfaceVariant
    val activeSubActions = actions.getOrNull(displayedSubmenuIdx)?.subActions.orEmpty()
    val screenWidthPx = with(density) { configuration.screenWidthDp.dp.roundToPx() }
    val gapPx = with(density) { 8.dp.roundToPx() }
    val screenMarginPx = with(density) { 24.dp.roundToPx() }
    val reservedSubWidthPx = with(density) { 188.dp.roundToPx() }
    val reservedSubHeightPx = with(density) { (maxSubmenuCount * 46 + 16).dp.roundToPx() }

    val popupContent: @Composable () -> Unit = {
        Layout(
            modifier = Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                dismissWithMorph()
            },
            content = {
                // Child 0: Primary popover menu surface
                Surface(
                    shape = shape,
                    color = surfaceColor,
                    modifier = Modifier
                        .graphicsLayer {
                            transformOrigin = origin
                            scaleX = 0.84f + 0.16f * p
                            scaleY = 0.74f + 0.26f * p
                            translationY = (-10f * (1f - p).coerceAtLeast(0f)) * this.density
                            alpha = (p * 1.5f).coerceIn(0f, 1f)
                        }
                        .shadow(
                            elevation = if (surfaces.isDark) 26.dp else 20.dp,
                            shape = shape,
                            clip = false,
                            ambientColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.58f else 0.08f),
                            spotColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.74f else 0.15f),
                        )
                        .border(0.8.dp, borderColor, shape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                ) {
                    Box(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .widthIn(min = minWidth, max = maxWidth)
                            .heightIn(max = 336.dp)
                            .drawWithContent {
                                drawContent()
                                // Sleek floating ColorOS-style pill scrollbar for long lists
                                if (scrollState.maxValue > 0 && scrollbarAlpha > 0.01f) {
                                    val totalContent = size.height + scrollState.maxValue
                                    val thumbH = ((size.height / totalContent) * size.height)
                                        .coerceIn(24.dp.toPx(), size.height * 0.55f)
                                    val trackPad = 10.dp.toPx()
                                    val trackTravel = (size.height - thumbH - trackPad * 2f).coerceAtLeast(0f)
                                    val progress = (scrollState.value.toFloat() / scrollState.maxValue.toFloat()).coerceIn(0f, 1f)
                                    val thumbW = 3.dp.toPx()
                                    drawRoundRect(
                                        color = thumbColor.copy(alpha = scrollbarAlpha),
                                        topLeft = Offset(size.width - thumbW - 3.dp.toPx(), trackPad + trackTravel * progress),
                                        size = Size(thumbW, thumbH),
                                        cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f),
                                    )
                                }
                            },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .prismVerticalOverscroll()
                                .verticalScroll(scrollState)
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                        ) {
                            actions.forEachIndexed { idx, action ->
                                val rowAnim = remember { Animatable(if (idx > 7) 1f else 0f) }
                                LaunchedEffect(Unit) {
                                    if (idx <= 7) {
                                        delay(idx * 12L)
                                        rowAnim.animateTo(
                                            targetValue = 1f,
                                            animationSpec = fluidOpenSpec,
                                        )
                                    }
                                }
                                val rp = rowAnim.value.coerceIn(0f, 1.05f)
                                val hasSubActions = action.subActions.isNotEmpty()
                                val isSubExpanded = hasSubActions && expandedSubmenuIdx == idx
                                val fg = when {
                                    action.destructive -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFFF3B30)
                                    action.selected || isSubExpanded -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                val rowShape = RoundedCornerShape(13.dp)
                                val rowHighlight by animateColorAsState(
                                    targetValue = if (isSubExpanded) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = if (surfaces.isDark) 0.16f else 0.09f)
                                    } else {
                                        Color.Transparent
                                    },
                                    animationSpec = tween(140),
                                    label = "menu_sub_highlight_$idx",
                                )

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (hasSubActions) {
                                                Modifier.onGloballyPositioned { coords ->
                                                    submenuRowTopsPx[idx] = coords.positionInParent().y.toInt()
                                                }
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .graphicsLayer {
                                            alpha = rp.coerceIn(0f, 1f)
                                            translationY = (-4f * (1f - rp)) * this.density
                                            val s = 0.97f + 0.03f * rp
                                            scaleX = s
                                            scaleY = s
                                        }
                                        .clip(rowShape)
                                        .background(rowHighlight)
                                        .prismRowClickable {
                                            HacHaptics.selectTick(view)
                                            if (hasSubActions) {
                                                expandedSubmenuIdx = if (isSubExpanded) -1 else idx
                                            } else if (action.immediate) {
                                                onDismissRequest()
                                                action.onClick()
                                            } else {
                                                dismissWithMorph(after = action.onClick)
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 10.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f, fill = false),
                                    ) {
                                        if (action.glyph != null) {
                                            HacIcon(
                                                glyph = action.glyph,
                                                size = 18.dp,
                                                tint = fg.copy(alpha = if (action.destructive || action.selected || isSubExpanded) 1f else 0.82f),
                                            )
                                            Spacer(Modifier.width(10.dp))
                                        }
                                        FlagSafeText(
                                            text = action.title,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontSize = 14.sp,
                                                fontWeight = if (action.selected) FontWeight.SemiBold else FontWeight.Normal,
                                            ),
                                            color = fg,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (hasSubActions) {
                                        Spacer(Modifier.width(12.dp))
                                        HacIcon(
                                            glyph = HacGlyph.ChevronRight,
                                            size = 15.dp,
                                            tint = if (isSubExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else if (action.selected) {
                                        Spacer(Modifier.width(12.dp))
                                        HacIcon(
                                            glyph = HacGlyph.Check,
                                            size = 15.dp,
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                if (idx < actions.lastIndex) {
                                    val hideDivider = action.selected || actions[idx + 1].selected ||
                                        isSubExpanded || idx + 1 == expandedSubmenuIdx
                                    Box(
                                        modifier = Modifier.graphicsLayer {
                                            alpha = if (hideDivider) 0f else 1f
                                        },
                                    ) {
                                        PrismHairlineDivider(startIndent = 12.dp, endIndent = 12.dp)
                                    }
                                }
                            }
                        }

                        // Dynamic ColorOS top & bottom fading edge masks
                        if (topFadeAlpha > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .align(Alignment.TopCenter)
                                    .graphicsLayer { alpha = topFadeAlpha }
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(surfaceColor, surfaceColor.copy(alpha = 0f)),
                                        ),
                                    ),
                            )
                        }
                        if (bottomFadeAlpha > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .align(Alignment.BottomCenter)
                                    .graphicsLayer { alpha = bottomFadeAlpha }
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(surfaceColor.copy(alpha = 0f), surfaceColor),
                                        ),
                                    ),
                            )
                        }
                    }
                }

                // Child 1 (optional): Independent floating cascading submenu popup card
                if (activeSubActions.isNotEmpty()) {
                    val sp = subOpenProgress.value.coerceAtLeast(0f)
                    val subShape = RoundedCornerShape(20.dp)
                    Surface(
                        shape = subShape,
                        color = surfaceColor,
                        modifier = Modifier
                            .graphicsLayer {
                                transformOrigin = TransformOrigin(if (placeSubmenuOnLeft) 1.0f else 0.0f, 0.08f)
                                scaleX = 0.92f + 0.08f * sp
                                scaleY = 0.90f + 0.10f * sp
                                translationX = (if (placeSubmenuOnLeft) 6f else -6f) * (1f - sp).coerceAtLeast(0f) * this.density
                                alpha = (sp * 1.45f).coerceIn(0f, 1f)
                            }
                            .shadow(
                                elevation = if (surfaces.isDark) 28.dp else 22.dp,
                                shape = subShape,
                                clip = false,
                                ambientColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.62f else 0.09f),
                                spotColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.78f else 0.17f),
                            )
                            .border(0.8.dp, borderColor, subShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {},
                    ) {
                        Column(
                            modifier = Modifier
                                .width(IntrinsicSize.Max)
                                .widthIn(min = 128.dp, max = 188.dp)
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                        ) {
                            activeSubActions.forEachIndexed { subIdx, sub ->
                                val subFg = when {
                                    sub.destructive -> if (surfaces.isDark) Color(0xFFFF6961) else Color(0xFFFF3B30)
                                    sub.selected -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(13.dp))
                                        .prismRowClickable {
                                            HacHaptics.selectTick(view)
                                            if (sub.immediate) {
                                                onDismissRequest()
                                                sub.onClick()
                                            } else {
                                                dismissWithMorph(after = sub.onClick)
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = sub.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontSize = 14.sp,
                                            fontWeight = if (sub.selected) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                        color = subFg,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (sub.selected) {
                                        Spacer(Modifier.width(12.dp))
                                        HacIcon(
                                            glyph = HacGlyph.Check,
                                            size = 15.dp,
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                if (subIdx < activeSubActions.lastIndex && !sub.selected && !activeSubActions[subIdx + 1].selected) {
                                    PrismHairlineDivider(startIndent = 12.dp, endIndent = 12.dp)
                                }
                            }
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val mainPlaceable = measurables[0].measure(loose)
            val subPlaceable = measurables.getOrNull(1)?.measure(loose)
            if (!hasAnySubmenus) {
                layout(mainPlaceable.width, mainPlaceable.height) {
                    mainPlaceable.placeRelative(0, 0)
                }
            } else {
                // Keep Popup canvas dimensions constant from Frame 0 so WindowManager never
                // resizes or shifts the primary menu when submenus open, switch, or close.
                val maxPopupW = (screenWidthPx - screenMarginPx).coerceAtLeast(mainPlaceable.width)
                val fixedW = (mainPlaceable.width + gapPx + reservedSubWidthPx).coerceAtMost(maxPopupW)
                val fixedH = maxOf(mainPlaceable.height, reservedSubHeightPx)
                val mainX = if (placeSubmenuOnLeft) (fixedW - mainPlaceable.width).coerceAtLeast(0) else 0
                layout(fixedW, fixedH) {
                    mainPlaceable.placeRelative(mainX, 0, zIndex = 1f)
                    if (subPlaceable != null) {
                        val rawTriggerY = (submenuRowTopsPx[displayedSubmenuIdx] ?: 0) - scrollState.value
                        val maxSubY = (fixedH - subPlaceable.height).coerceAtLeast(0)
                        val subY = rawTriggerY.coerceIn(0, maxSubY)
                        val subX = if (placeSubmenuOnLeft) {
                            (mainX - gapPx - subPlaceable.width).coerceAtLeast(0)
                        } else {
                            (mainPlaceable.width + gapPx).coerceAtMost((fixedW - subPlaceable.width).coerceAtLeast(0))
                        }
                        subPlaceable.placeRelative(subX, subY, zIndex = 2f)
                    }
                }
            }
        }
    }

    if (positionProvider != null) {
        Popup(
            popupPositionProvider = positionProvider,
            onDismissRequest = { dismissWithMorph() },
            properties = PopupProperties(focusable = true),
            content = popupContent,
        )
    } else {
        Popup(
            alignment = alignment,
            offset = offset,
            onDismissRequest = { dismissWithMorph() },
            properties = PopupProperties(focusable = true),
            content = popupContent,
        )
    }
}

@Composable
fun PrismTopIconButton(
    glyph: HacGlyph,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    highlighted: Boolean = false,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    val surfaces = LocalPrismSurfaces.current
    val buttonBg = when {
        highlighted -> MaterialTheme.colorScheme.primary
        surfaces.isDark -> surfaces.block
        else -> surfaces.card.copy(alpha = 0.96f)
    }
    Surface(
        shape = CircleShape,
        color = buttonBg,
        modifier = modifier
            .size(39.dp)
            .graphicsLayer { alpha = if (enabled || loading) 1f else 0.45f }
            .then(
                if (!surfaces.isDark) {
                    Modifier.shadow(
                        elevation = 6.dp,
                        shape = CircleShape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.04f),
                        spotColor = Color.Black.copy(alpha = 0.09f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(CircleShape)
            .prismPressable(enabled = enabled && !loading, scaleDown = 0.88f, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(17.dp),
                    strokeWidth = 2.dp,
                    color = if (highlighted) MaterialTheme.colorScheme.onPrimary else tint,
                )
            } else {
                HacIcon(
                    glyph = glyph,
                    size = 19.dp,
                    tint = if (highlighted) MaterialTheme.colorScheme.onPrimary else tint,
                    filled = highlighted,
                    animatePop = true,
                )
            }
        }
    }
}

enum class PrismDialogActionMode {
    /** Title + compact top-right ✓ confirm button; tap backdrop or Back to dismiss. */
    HEADER_CHECK,
    /** Title + compact top-right × close button; ideal for single-tap pickers & read-only previews. */
    HEADER_CLOSE,
    /** Explicit dual bottom buttons reserved for destructive or system-permission confirmations. */
    FOOTER_CONFIRM,
}

@Composable
fun PrismDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmText: String = "",
    cancelText: String = "",
    onConfirm: () -> Unit = onDismiss,
    confirmEnabled: Boolean = true,
    confirmDestructive: Boolean = false,
    actionMode: PrismDialogActionMode = PrismDialogActionMode.HEADER_CHECK,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val shape = RoundedCornerShape(26.dp)
    val maxDialogHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.86f)

    // Edge-to-edge dialog window avoids legacy WindowManager snap relayouts so imePadding()
    // tracks native 120Hz WindowInsetsAnimation smoothly during keyboard open & swipe-back dismiss.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val enterProgress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            enterProgress.animateTo(1f, animationSpec = PrismMotion.DialogSpring)
        }
        val backdropInteraction = remember { MutableInteractionSource() }
        val cardInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(interactionSource = backdropInteraction, indication = null, onClick = onDismiss)
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = shape,
                color = if (surfaces.isDark) Color(0xFF222224) else surfaces.card,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxDialogHeight)
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .graphicsLayer {
                        val p = enterProgress.value
                        val s = 0.93f + 0.07f * p
                        scaleX = s
                        scaleY = s
                        alpha = (p * 1.35f).coerceIn(0f, 1f)
                        translationY = (12f * (1f - p).coerceAtLeast(0f)) * density
                    }
                    .shadow(
                        elevation = 24.dp,
                        shape = shape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.14f),
                        spotColor = Color.Black.copy(alpha = 0.22f),
                    ),
            ) {
            Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    when (actionMode) {
                        PrismDialogActionMode.HEADER_CHECK -> {
                            Spacer(Modifier.width(8.dp))
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .prismPressable(enabled = confirmEnabled, scaleDown = 0.85f) {
                                        HacHaptics.actionConfirm(view)
                                        onConfirm()
                                    },
                            ) {
                                HacIcon(
                                    glyph = HacGlyph.Check,
                                    size = 20.dp,
                                    tint = if (confirmEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.34f)
                                    },
                                )
                            }
                        }
                        PrismDialogActionMode.HEADER_CLOSE -> {
                            Spacer(Modifier.width(8.dp))
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .prismPressable(scaleDown = 0.85f) {
                                        HacHaptics.tabTick(view)
                                        onDismiss()
                                    },
                            ) {
                                HacIcon(
                                    glyph = HacGlyph.Close,
                                    size = 18.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.82f),
                                )
                            }
                        }
                        PrismDialogActionMode.FOOTER_CONFIRM -> Unit
                    }
                }
                Spacer(Modifier.height(14.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .let { base ->
                            if (scrollable) base.verticalScroll(rememberScrollState()) else base
                        },
                ) {
                    content()
                }
                if (actionMode == PrismDialogActionMode.FOOTER_CONFIRM) {
                    Spacer(Modifier.height(20.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = surfaces.block,
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .prismPressable(onClick = onDismiss),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = cancelText,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        val confirmBaseColor = MaterialTheme.colorScheme.primary
                        val confirmOnColor = MaterialTheme.colorScheme.onPrimary
                        Surface(
                            shape = CircleShape,
                            color = if (confirmEnabled) {
                                confirmBaseColor
                            } else {
                                confirmBaseColor.copy(alpha = 0.35f)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .prismPressable(enabled = confirmEnabled, onClick = onConfirm),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = confirmText,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = confirmOnColor,
                                )
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

/**
 * Clean, understated Prism confirmation dialog aligned with the app's primary accent palette:
 * crisp left-aligned title, optional structured preview block, calm hint line, and twin full-pill
 * actions using the active theme's primary color instead of jarring red blocks.
 */
@Composable
fun PrismConfirmDialog(
    title: String,
    glyph: HacGlyph? = null,
    confirmText: String,
    cancelText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    hint: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val surfaces = LocalPrismSurfaces.current
    val view = LocalView.current
    val shape = RoundedCornerShape(26.dp)
    val confirmBg = MaterialTheme.colorScheme.primary
    val confirmFg = MaterialTheme.colorScheme.onPrimary

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val enterProgress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            enterProgress.animateTo(1f, animationSpec = PrismMotion.DialogSpring)
        }
        val backdropInteraction = remember { MutableInteractionSource() }
        val cardInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(interactionSource = backdropInteraction, indication = null, onClick = onDismiss)
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = shape,
                color = if (surfaces.isDark) Color(0xFF222224) else surfaces.card,
                modifier = Modifier
                    .widthIn(max = 368.dp)
                    .fillMaxWidth()
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .graphicsLayer {
                        val p = enterProgress.value
                        val s = 0.93f + 0.07f * p
                        scaleX = s
                        scaleY = s
                        alpha = (p * 1.35f).coerceIn(0f, 1f)
                        translationY = (12f * (1f - p).coerceAtLeast(0f)) * density
                    }
                    .shadow(
                        elevation = 24.dp,
                        shape = shape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.14f),
                        spotColor = Color.Black.copy(alpha = 0.22f),
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (content != null) {
                        Spacer(Modifier.height(14.dp))
                        Column(modifier = Modifier.fillMaxWidth()) {
                            content()
                        }
                    }
                    if (!hint.isNullOrBlank()) {
                        Spacer(Modifier.height(if (content != null) 10.dp else 8.dp))
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = surfaces.block,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(CircleShape)
                                .prismPressable(onClick = onDismiss),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = cancelText,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Surface(
                            shape = CircleShape,
                            color = confirmBg,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(CircleShape)
                                .prismPressable {
                                    HacHaptics.actionConfirm(view)
                                    onConfirm()
                                },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = confirmText,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = confirmFg,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Unified theme-aligned floating info banner replacing Material3's glaring white dark-mode Snackbar.
 */
@Composable
fun PrismToastHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    SnackbarHost(
        hostState = hostState,
        modifier = modifier,
    ) { data ->
        val enterAnim = remember(data) { Animatable(0f) }
        LaunchedEffect(data) {
            enterAnim.animateTo(1f, animationSpec = PrismMotion.DialogSpring)
        }
        val shape = RoundedCornerShape(18.dp)
        val container = if (surfaces.isDark) Color(0xFF2A2A2C) else surfaces.card
        Surface(
            shape = shape,
            color = container,
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .graphicsLayer {
                    val p = enterAnim.value
                    val s = 0.94f + 0.06f * p
                    scaleX = s
                    scaleY = s
                    alpha = (p * 1.4f).coerceIn(0f, 1f)
                    translationY = (14f * (1f - p).coerceAtLeast(0f)) * density
                }
                .shadow(
                    elevation = if (surfaces.isDark) 18.dp else 14.dp,
                    shape = shape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.40f else 0.08f),
                    spotColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.50f else 0.14f),
                ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HacIcon(
                    glyph = HacGlyph.Info,
                    size = 18.dp,
                    tint = MaterialTheme.colorScheme.primary,
                    filled = true,
                )
                Text(
                    text = data.visuals.message,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
