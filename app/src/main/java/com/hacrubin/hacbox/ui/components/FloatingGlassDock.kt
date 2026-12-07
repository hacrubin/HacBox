package com.hacrubin.hacbox.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

@Immutable
data class GlassDockItem(
    val key: String,
    val label: String,
    val glyph: HacGlyph,
)

/**
 * Native Jetpack Compose recreation of FlClash v0.9.5 prism_ui `NavigationDock`:
 * - Floating pill bar hovering above content (64dp tall, 20dp horizontal inset)
 * - Real-time GPU backdrop blur via Haze (RenderEffect on Android 12+)
 * - 45° liquid-glass specular rim gradient & subtle inner sheen
 * - Spring-animated sliding translucent glass lens behind the active destination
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
    val view = LocalView.current
    val primary = MaterialTheme.colorScheme.primary
    val inactiveColor = if (surfaces.isDark) {
        Color(0xFF98989D)
    } else {
        Color(0xFF646670)
    }

    val glassStyle = remember(surfaces) {
        HazeStyle(
            backgroundColor = surfaces.card,
            tint = HazeTint(surfaces.glassFill),
            fallbackTint = HazeTint(
                if (surfaces.isDark) Color(0xF2262628) else surfaces.card.copy(alpha = 0.93f),
            ),
            blurRadius = 24.dp,
            noiseFactor = 0f,
        )
    }

    val topSheenBrush = remember(surfaces) {
        Brush.verticalGradient(
            colors = if (surfaces.isDark) {
                listOf(Color.White.copy(alpha = 0.04f), Color.Transparent)
            } else {
                listOf(Color.White.copy(alpha = 0.52f), Color.White.copy(alpha = 0.06f))
            },
        )
    }

    val lensBrush = remember(surfaces, primary) {
        Brush.verticalGradient(
            colors = if (surfaces.isDark) {
                listOf(
                    primary.copy(alpha = 0.16f),
                    primary.copy(alpha = 0.09f),
                )
            } else {
                listOf(
                    primary.copy(alpha = 0.15f),
                    primary.copy(alpha = 0.09f),
                )
            },
        )
    }

    val bottomBackdropFade = remember(surfaces) {
        Brush.verticalGradient(
            0.00f to Color.Transparent,
            0.48f to surfaces.page.copy(alpha = if (surfaces.isDark) 0.76f else 0.52f),
            1.00f to surfaces.page,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(bottomBackdropFade)
            .navigationBarsPadding()
            .padding(horizontal = 22.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .shadow(
                    elevation = if (surfaces.isDark) 22.dp else 16.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.52f else 0.07f),
                    spotColor = Color.Black.copy(alpha = if (surfaces.isDark) 0.65f else 0.12f),
                )
                .clip(CircleShape)
                .hazeEffect(state = hazeState, style = glassStyle) {
                    this.blurEnabled = blurEnabled
                    this.inputScale = HazeInputScale.Fixed(0.4f)
                    if (activeHazeKey != null) {
                        this.canDrawArea = { area -> area.key == activeHazeKey }
                    }
                }
                .background(topSheenBrush)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .then(
                    if (surfaces.isDark) {
                        Modifier
                    } else {
                        Modifier.border(
                            width = 0.5.dp,
                            color = Color.Black.copy(alpha = 0.055f),
                            shape = CircleShape,
                        )
                    },
                )
                .padding(3.5.dp),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val density = LocalDensity.current
                val count = items.size.coerceAtLeast(1)
                val slotWidth = maxWidth / count
                val slotWidthPx = with(density) { slotWidth.toPx() }
                val safeIndex = selectedIndex.coerceIn(0, count - 1)

                val lensOffsetPx = animateFloatAsState(
                    targetValue = slotWidthPx * safeIndex,
                    animationSpec = PrismMotion.DockLensSpring,
                    label = "glassLensOffsetPx",
                )

                // Pure-GPU sliding liquid-glass pill lens (reads state strictly in graphicsLayer)
                Box(
                    modifier = Modifier
                        .graphicsLayer { translationX = lensOffsetPx.value }
                        .width(slotWidth)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(lensBrush),
                )

                Row(modifier = Modifier.fillMaxSize()) {
                    items.forEachIndexed { index, item ->
                        val isSelected = index == safeIndex
                        val tint by animateColorAsState(
                            targetValue = if (isSelected) primary else inactiveColor,
                            animationSpec = tween(180),
                            label = "dockTint",
                        )
                        val interactionSource = remember { MutableInteractionSource() }
                        val pressed by interactionSource.collectIsPressedAsState()
                        val pressScale = animateFloatAsState(
                            targetValue = if (pressed) 0.92f else 1f,
                            animationSpec = PrismMotion.PressSpring,
                            label = "dockItemPressScale",
                        )

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .graphicsLayer {
                                    val s = pressScale.value
                                    scaleX = s
                                    scaleY = s
                                }
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = interactionSource,
                                    indication = null,
                                    onClick = {
                                        if (!isSelected) {
                                            if (hapticsEnabled) {
                                                HacHaptics.tabTick(view)
                                            }
                                            onSelect(index)
                                        }
                                    },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            HacIcon(
                                glyph = item.glyph,
                                size = 21.dp,
                                tint = tint,
                                filled = isSelected,
                                animatePop = true,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = item.label,
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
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
