package com.hacrubin.hacbox.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import com.hacrubin.hacbox.ui.theme.MonoMetricStyle

/**
 * Unified Prism elevated card:
 * - Large rounded corners (22-28dp) with ZERO wireframe borders in both light & dark modes
 * - Light mode: pure white surface over soft off-white backdrop with delicate ambient shadow
 * - Dark mode: crisp borderless neutral luminance step (#1C1C1E on #0A0A0B, or #1A1A1A on #000000)
 */
@Composable
fun FlCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    cornerRadius: Dp = 26.dp,
    containerColor: Color = LocalPrismSurfaces.current.card,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val surfaces = LocalPrismSurfaces.current
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val shadowMod = if (!surfaces.isDark) {
        modifier.shadow(
            elevation = 10.dp,
            shape = shape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = 0.045f),
            spotColor = Color.Black.copy(alpha = 0.09f),
        )
    } else {
        modifier
    }

    if (onClick != null) {
        Surface(
            modifier = shadowMod,
            shape = shape,
            color = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            onClick = onClick,
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    } else {
        Surface(
            modifier = shadowMod,
            shape = shape,
            color = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    }
}

@Composable
fun SectionHeader(
    glyph: HacGlyph,
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HacIcon(
                glyph = glyph,
                size = 17.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing?.invoke()
    }
}

@Composable
fun ProtocolBadge(
    protocol: ProxyProtocol,
    modifier: Modifier = Modifier,
) {
    val surfaces = LocalPrismSurfaces.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        color = surfaces.block,
    ) {
        Text(
            text = protocol.shortTag,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.2.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun LatencyBadge(
    latencyMs: Int,
    testing: Boolean,
    modifier: Modifier = Modifier,
) {
    val strings = LocalStrings.current
    val isDark = LocalPrismSurfaces.current.isDark
    if (testing) {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(9.dp),
            color = LocalPrismSurfaces.current.block,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.8.dp,
                )
            }
        }
        return
    }

    val (label, color) = when {
        latencyMs < 0 -> "--" to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        latencyMs == 0 -> strings.timeout to if (isDark) Color(0xFFFF6961) else Color(0xFFFF3B30)
        latencyMs <= 500 -> "${latencyMs}ms" to if (isDark) Color(0xFF4CD964) else Color(0xFF28A745)
        else -> "${latencyMs}ms" to if (isDark) Color(0xFFFF6961) else Color(0xFFFF3B30)
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(9.dp),
        color = color.copy(alpha = if (isDark) 0.18f else 0.11f),
    ) {
        Text(
            text = label,
            style = MonoMetricStyle.copy(fontSize = 11.sp),
            color = color,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * Shared monochrome-first plain-text latency readout used uniformly across
 * Nodes mode cards, Policy mode cards, accordion group headers, and Dashboard outbound row.
 */
@Composable
fun QuietLatencyText(
    latencyMs: Int,
    testing: Boolean,
    modifier: Modifier = Modifier,
    timeoutLabel: String = LocalStrings.current.timeout,
    fallbackText: String = "",
    fontSizeSp: Float = 11.5f,
) {
    val surfaces = LocalPrismSurfaces.current
    if (testing) {
        CircularProgressIndicator(
            modifier = modifier.size(12.dp),
            strokeWidth = 1.6.dp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val (text, color) = when {
        latencyMs > 0 && latencyMs < 350 -> "${latencyMs}ms" to (
            if (surfaces.isDark) Color(0xFF63D471) else Color(0xFF218838)
            )
        latencyMs in 350..799 -> "${latencyMs}ms" to (
            if (surfaces.isDark) Color(0xFFF5B942) else Color(0xFFB37400)
            )
        latencyMs >= 800 -> "${latencyMs}ms" to (
            if (surfaces.isDark) Color(0xFFFF7A70) else Color(0xFFC53929)
            )
        latencyMs == 0 -> timeoutLabel to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f)
        fallbackText.isNotEmpty() -> fallbackText to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f)
        else -> "" to Color.Transparent
    }
    if (text.isNotEmpty()) {
        Text(
            text = text,
            style = MonoMetricStyle.copy(
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = modifier,
        )
    }
}

@Composable
fun PulsingStatusDot(
    active: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.size(16.dp), contentAlignment = Alignment.Center) {
        if (active) {
            val transition = rememberInfiniteTransition(label = "pulse")
            val pulseScaleState = transition.animateFloat(
                initialValue = 1f,
                targetValue = 2.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1500, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "pulseScale",
            )
            val pulseAlphaState = transition.animateFloat(
                initialValue = 0.40f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1500, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "pulseAlpha",
            )
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .graphicsLayer {
                        val s = pulseScaleState.value
                        scaleX = s
                        scaleY = s
                        alpha = pulseAlphaState.value
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}
