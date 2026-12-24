package com.hacrubin.hacbox.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Unified Q-bouncy rounded custom glyph system inspired by FlClash (prism_ui/lib/icons/glyph.dart).
 * Every glyph is drawn on a 24x24 normalized canvas with plush rounded corners, bold 2.15u round-capped
 * strokes, and soft filled active states for cohesive visual weight across the entire app.
 */
enum class HacGlyph {
    Dashboard,
    Proxies,
    Profiles,
    Tools,
    Settings,
    Sync,
    Add,
    Search,
    Bolt,
    Grid,
    Cols2,
    List,
    More,
    Play,
    Stop,
    Speed,
    Tune,
    Traffic,
    Connections,
    Memory,
    LocalProxy,
    Logs,
    Route,
    Apps,
    Link,
    Clipboard,
    Folder,
    Cloud,
    Edit,
    Copy,
    Delete,
    Back,
    ChevronRight,
    ChevronDown,
    Close,
    Check,
    Sort,
    Code,
    ArrowUp,
    ArrowDown,
    DragHandle,
    Info,
    Brand,
    Update,
    Download,
    Key,
    QrCode,
    Gallery,
    Flash,
    Monitor,
    Eye,
    EyeOff,
    Layout,
    RuleSets,
    Filter,
    Reset,
    BarChart,
    Export,
    Deduplicate,
    Tailscale,
    Mcp,
    Logout,
}

@Composable
fun HacIcon(
    glyph: HacGlyph,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = LocalContentColor.current,
    filled: Boolean = false,
    animatePop: Boolean = false,
) {
    // Only allocate an animation coroutine for interactive glyphs (e.g. dock tabs, toggle pills)
    // so static icons across settings/list screens have zero Frame-0 overhead.
    val popScaleState = if (animatePop) {
        animateFloatAsState(
            targetValue = if (filled) 1.06f else 1f,
            animationSpec = spring(
                dampingRatio = 0.62f,
                stiffness = Spring.StiffnessMedium,
            ),
            label = "glyphPop",
        )
    } else {
        null
    }

    Canvas(
        modifier = modifier
            .size(size)
            .then(
                if (popScaleState != null) {
                    Modifier.graphicsLayer {
                        val s = popScaleState.value
                        scaleX = s
                        scaleY = s
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        val u = this.size.minDimension / 24f
        val stroke = Stroke(
            width = 2.15f * u,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val softFill = tint.copy(alpha = if (filled) 0.22f else 0.10f)
        drawGlyph(glyph, u, tint, softFill, stroke, filled)
    }
}

private fun DrawScope.drawGlyph(
    glyph: HacGlyph,
    u: Float,
    tint: Color,
    softFill: Color,
    stroke: Stroke,
    filled: Boolean,
) {
    fun rRect(x: Float, y: Float, w: Float, h: Float, r: Float, fillActive: Boolean = filled) {
        val tl = Offset(x * u, y * u)
        val sz = Size(w * u, h * u)
        val cr = CornerRadius(r * u, r * u)
        if (fillActive) {
            drawRoundRect(color = tint, topLeft = tl, size = sz, cornerRadius = cr, style = Fill)
        } else {
            drawRoundRect(color = softFill, topLeft = tl, size = sz, cornerRadius = cr, style = Fill)
            drawRoundRect(color = tint, topLeft = tl, size = sz, cornerRadius = cr, style = stroke)
        }
    }

    when (glyph) {
        HacGlyph.Dashboard -> {
            rRect(3.2f, 3.2f, 7.6f, 9.2f, 2.8f)
            rRect(13.2f, 3.2f, 7.6f, 6.2f, 2.8f)
            rRect(3.2f, 14.6f, 7.6f, 6.2f, 2.8f)
            rRect(13.2f, 11.6f, 7.6f, 9.2f, 2.8f)
        }

        HacGlyph.Proxies -> {
            val c = Offset(12f * u, 12f * u)
            val rad = 8.6f * u
            drawCircle(color = if (filled) tint.copy(alpha = 0.20f) else softFill, radius = rad, center = c)
            drawCircle(color = tint, radius = rad, center = c, style = stroke)
            // Soft rounded meridian ellipse
            drawOval(
                color = tint,
                topLeft = Offset(8.2f * u, 3.4f * u),
                size = Size(7.6f * u, 17.2f * u),
                style = Stroke(width = 1.9f * u, cap = StrokeCap.Round),
            )
            drawLine(tint, Offset(4.1f * u, 12f * u), Offset(19.9f * u, 12f * u), strokeWidth = 1.9f * u, cap = StrokeCap.Round)
            if (filled) {
                drawCircle(tint, radius = 2.2f * u, center = c)
            }
        }

        HacGlyph.Profiles -> {
            // Soft layered rounded cards
            drawRoundRect(
                color = tint.copy(alpha = if (filled) 0.35f else 0.14f),
                topLeft = Offset(5.6f * u, 3.2f * u),
                size = Size(12.8f * u, 5f * u),
                cornerRadius = CornerRadius(2.4f * u, 2.4f * u),
            )
            if (filled) {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(3.5f * u, 6.6f * u),
                    size = Size(17f * u, 14.2f * u),
                    cornerRadius = CornerRadius(4.2f * u, 4.2f * u),
                )
                drawLine(Color.White.copy(alpha = 0.9f), Offset(7.8f * u, 11.8f * u), Offset(16.2f * u, 11.8f * u), 2.1f * u, StrokeCap.Round)
                drawLine(Color.White.copy(alpha = 0.7f), Offset(7.8f * u, 15.8f * u), Offset(13.5f * u, 15.8f * u), 2.1f * u, StrokeCap.Round)
            } else {
                drawRoundRect(
                    color = softFill,
                    topLeft = Offset(3.5f * u, 6.6f * u),
                    size = Size(17f * u, 14.2f * u),
                    cornerRadius = CornerRadius(4.2f * u, 4.2f * u),
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(3.5f * u, 6.6f * u),
                    size = Size(17f * u, 14.2f * u),
                    cornerRadius = CornerRadius(4.2f * u, 4.2f * u),
                    style = stroke,
                )
                drawLine(tint, Offset(7.8f * u, 11.8f * u), Offset(16.2f * u, 11.8f * u), 1.9f * u, StrokeCap.Round)
                drawLine(tint, Offset(7.8f * u, 15.6f * u), Offset(13.2f * u, 15.6f * u), 1.9f * u, StrokeCap.Round)
            }
        }

        HacGlyph.Tools -> {
            // Distinct plush rounded toolbox icon (handle + body + clasp) clearly separated from Dashboard's 2x2 grid
            val handle = Path().apply {
                moveTo(8.5f * u, 7.6f * u)
                lineTo(8.5f * u, 5.6f * u)
                cubicTo(8.5f * u, 4.3f * u, 9.4f * u, 3.6f * u, 10.6f * u, 3.6f * u)
                lineTo(13.4f * u, 3.6f * u)
                cubicTo(14.6f * u, 3.6f * u, 15.5f * u, 4.3f * u, 15.5f * u, 5.6f * u)
                lineTo(15.5f * u, 7.6f * u)
            }
            drawPath(handle, tint, style = stroke)
            rRect(3.2f, 7.6f, 17.6f, 12.6f, 3.8f)
            if (filled) {
                drawLine(
                    color = Color.White.copy(alpha = 0.85f),
                    start = Offset(9.2f * u, 13.0f * u),
                    end = Offset(14.8f * u, 13.0f * u),
                    strokeWidth = 2.0f * u,
                    cap = StrokeCap.Round,
                )
            } else {
                drawLine(tint, Offset(3.8f * u, 12.6f * u), Offset(20.2f * u, 12.6f * u), 1.8f * u, StrokeCap.Round)
                drawLine(tint, Offset(10.2f * u, 12.6f * u), Offset(13.8f * u, 12.6f * u), 2.8f * u, StrokeCap.Round)
            }
        }

        HacGlyph.Settings -> {
            val c = Offset(12f * u, 12f * u)
            drawCircle(softFill, radius = 6.8f * u, center = c)
            drawCircle(tint, radius = 6.8f * u, center = c, style = stroke)
            drawCircle(tint, radius = 2.6f * u, center = c, style = if (filled) Fill else stroke)
            val ticks = listOf(
                Offset(12f, 2.8f) to Offset(12f, 4.8f),
                Offset(12f, 19.2f) to Offset(12f, 21.2f),
                Offset(2.8f, 12f) to Offset(4.8f, 12f),
                Offset(19.2f, 12f) to Offset(21.2f, 12f),
                Offset(5.5f, 5.5f) to Offset(6.9f, 6.9f),
                Offset(17.1f, 17.1f) to Offset(18.5f, 18.5f),
                Offset(18.5f, 5.5f) to Offset(17.1f, 6.9f),
                Offset(6.9f, 17.1f) to Offset(5.5f, 18.5f),
            )
            ticks.forEach { (a, b) ->
                drawLine(tint, Offset(a.x * u, a.y * u), Offset(b.x * u, b.y * u), 2.3f * u, StrokeCap.Round)
            }
        }

        HacGlyph.Sync -> {
            // Exact trigonometric alignment: circle center (12,12), radius 7.4u
            // Top arc: -150° to -25° -> end at (18.71, 8.87)
            // Bottom arc: 30° to 155° -> end at (5.29, 15.13)
            val rect = Rect(4.6f * u, 4.6f * u, 19.4f * u, 19.4f * u)
            drawArc(tint, startAngle = -150f, sweepAngle = 125f, useCenter = false, topLeft = rect.topLeft, size = rect.size, style = stroke)
            drawArc(tint, startAngle = 30f, sweepAngle = 125f, useCenter = false, topLeft = rect.topLeft, size = rect.size, style = stroke)
            val topArrow = Path().apply {
                moveTo(19.1f * u, 5.2f * u)
                lineTo(18.7f * u, 8.9f * u)
                lineTo(15.2f * u, 8.4f * u)
            }
            val bottomArrow = Path().apply {
                moveTo(4.9f * u, 18.8f * u)
                lineTo(5.3f * u, 15.1f * u)
                lineTo(8.8f * u, 15.6f * u)
            }
            drawPath(topArrow, tint, style = stroke)
            drawPath(bottomArrow, tint, style = stroke)
        }

        HacGlyph.Add -> {
            drawLine(tint, Offset(12f * u, 5.2f * u), Offset(12f * u, 18.8f * u), 2.5f * u, StrokeCap.Round)
            drawLine(tint, Offset(5.2f * u, 12f * u), Offset(18.8f * u, 12f * u), 2.5f * u, StrokeCap.Round)
        }

        HacGlyph.Search -> {
            drawCircle(softFill, radius = 6.6f * u, center = Offset(10.6f * u, 10.6f * u))
            drawCircle(tint, radius = 6.6f * u, center = Offset(10.6f * u, 10.6f * u), style = stroke)
            drawLine(tint, Offset(15.7f * u, 15.7f * u), Offset(20.0f * u, 20.0f * u), 2.5f * u, StrokeCap.Round)
        }

        HacGlyph.Bolt -> {
            val path = Path().apply {
                moveTo(13.6f * u, 3.0f * u)
                lineTo(6.0f * u, 13.0f * u)
                lineTo(11.6f * u, 13.0f * u)
                lineTo(10.4f * u, 21.0f * u)
                lineTo(18.0f * u, 11.0f * u)
                lineTo(12.4f * u, 11.0f * u)
                close()
            }
            drawPath(path, color = tint.copy(alpha = 0.20f), style = Fill)
            drawPath(path, color = tint, style = stroke)
        }

        HacGlyph.Grid -> {
            rRect(3.6f, 3.6f, 7.0f, 7.0f, 2.4f, false)
            rRect(13.4f, 3.6f, 7.0f, 7.0f, 2.4f, false)
            rRect(3.6f, 13.4f, 7.0f, 7.0f, 2.4f, false)
            rRect(13.4f, 13.4f, 7.0f, 7.0f, 2.4f, false)
        }

        HacGlyph.Cols2 -> {
            rRect(3.6f, 4.0f, 7.0f, 16.0f, 2.6f, false)
            rRect(13.4f, 4.0f, 7.0f, 16.0f, 2.6f, false)
        }

        HacGlyph.List -> {
            rRect(3.6f, 4.4f, 16.8f, 6.2f, 2.6f, false)
            rRect(3.6f, 13.4f, 16.8f, 6.2f, 2.6f, false)
        }

        HacGlyph.More -> {
            drawCircle(tint, radius = 1.9f * u, center = Offset(6.2f * u, 12f * u))
            drawCircle(tint, radius = 1.9f * u, center = Offset(12f * u, 12f * u))
            drawCircle(tint, radius = 1.9f * u, center = Offset(17.8f * u, 12f * u))
        }

        HacGlyph.Play -> {
            val path = Path().apply {
                moveTo(7.4f * u, 5.4f * u)
                lineTo(18.8f * u, 12.0f * u)
                lineTo(7.4f * u, 18.6f * u)
                close()
            }
            drawPath(path, tint, style = Fill)
            drawPath(path, tint, style = Stroke(width = 2.6f * u, join = StrokeJoin.Round, cap = StrokeCap.Round))
        }

        HacGlyph.Stop -> {
            drawRoundRect(
                color = tint,
                topLeft = Offset(6.0f * u, 6.0f * u),
                size = Size(12.0f * u, 12.0f * u),
                cornerRadius = CornerRadius(3.8f * u, 3.8f * u),
            )
        }

        HacGlyph.Speed -> {
            val p = Path().apply {
                moveTo(3.2f * u, 14.8f * u)
                cubicTo(6.0f * u, 14.8f * u, 6.8f * u, 7.0f * u, 9.8f * u, 7.0f * u)
                cubicTo(12.6f * u, 7.0f * u, 13.2f * u, 16.8f * u, 16.0f * u, 16.8f * u)
                cubicTo(18.2f * u, 16.8f * u, 18.8f * u, 11.4f * u, 20.8f * u, 11.4f * u)
            }
            drawPath(p, tint, style = stroke)
        }

        HacGlyph.Tune -> {
            drawLine(tint, Offset(4f * u, 8.2f * u), Offset(20f * u, 8.2f * u), 2.1f * u, StrokeCap.Round)
            drawLine(tint, Offset(4f * u, 15.8f * u), Offset(20f * u, 15.8f * u), 2.1f * u, StrokeCap.Round)
            drawCircle(tint, radius = 2.7f * u, center = Offset(9.2f * u, 8.2f * u))
            drawCircle(tint, radius = 2.7f * u, center = Offset(14.8f * u, 15.8f * u))
        }

        HacGlyph.Traffic -> {
            drawLine(tint, Offset(8.2f * u, 18.2f * u), Offset(8.2f * u, 6.2f * u), 2.1f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(5.0f * u, 9.2f * u)
                lineTo(8.2f * u, 5.8f * u)
                lineTo(11.4f * u, 9.2f * u)
            }, tint, style = stroke)
            drawLine(tint, Offset(15.8f * u, 5.8f * u), Offset(15.8f * u, 17.8f * u), 2.1f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(12.6f * u, 14.8f * u)
                lineTo(15.8f * u, 18.2f * u)
                lineTo(19.0f * u, 14.8f * u)
            }, tint, style = stroke)
        }

        HacGlyph.Connections -> {
            val a = Offset(12f * u, 5.8f * u)
            val b = Offset(6.2f * u, 17.2f * u)
            val c = Offset(17.8f * u, 17.2f * u)
            drawLine(tint, a, b, 2.0f * u, StrokeCap.Round)
            drawLine(tint, a, c, 2.0f * u, StrokeCap.Round)
            drawLine(tint, b, c, 2.0f * u, StrokeCap.Round)
            listOf(a, b, c).forEach { pt ->
                drawCircle(tint, radius = 2.7f * u, center = pt)
            }
        }

        HacGlyph.Memory -> {
            rRect(5.6f, 5.6f, 12.8f, 12.8f, 3.4f, false)
            rRect(9.2f, 9.2f, 5.6f, 5.6f, 1.8f, true)
            for (v in listOf(9.5f, 14.5f)) {
                drawLine(tint, Offset(v * u, 3.0f * u), Offset(v * u, 5.2f * u), 2.0f * u, StrokeCap.Round)
                drawLine(tint, Offset(v * u, 18.8f * u), Offset(v * u, 21.0f * u), 2.0f * u, StrokeCap.Round)
                drawLine(tint, Offset(3.0f * u, v * u), Offset(5.2f * u, v * u), 2.0f * u, StrokeCap.Round)
                drawLine(tint, Offset(18.8f * u, v * u), Offset(21.0f * u, v * u), 2.0f * u, StrokeCap.Round)
            }
        }

        HacGlyph.LocalProxy -> {
            rRect(3.6f, 4.4f, 16.8f, 6.2f, 2.8f, false)
            rRect(3.6f, 13.4f, 16.8f, 6.2f, 2.8f, false)
            drawCircle(tint, 1.3f * u, Offset(7.2f * u, 7.5f * u))
            drawCircle(tint, 1.3f * u, Offset(7.2f * u, 16.5f * u))
        }

        HacGlyph.Logs -> {
            rRect(3.4f, 4.2f, 17.2f, 15.6f, 4.2f, false)
            drawPath(Path().apply {
                moveTo(7.4f * u, 9.6f * u)
                lineTo(10.6f * u, 12.2f * u)
                lineTo(7.4f * u, 14.8f * u)
            }, tint, style = stroke)
            drawLine(tint, Offset(12.6f * u, 14.8f * u), Offset(16.6f * u, 14.8f * u), 2.1f * u, StrokeCap.Round)
        }

        HacGlyph.Route -> {
            drawCircle(tint, 2.3f * u, Offset(6.5f * u, 6.5f * u))
            drawCircle(tint, 2.3f * u, Offset(17.5f * u, 17.5f * u))
            val p = Path().apply {
                moveTo(6.5f * u, 9.0f * u)
                cubicTo(6.5f * u, 14.5f * u, 17.5f * u, 9.5f * u, 17.5f * u, 15.0f * u)
            }
            drawPath(p, tint, style = stroke)
        }

        HacGlyph.Apps -> {
            rRect(3.8f, 3.8f, 6.8f, 6.8f, 2.6f, false)
            rRect(13.4f, 3.8f, 6.8f, 6.8f, 2.6f, false)
            rRect(3.8f, 13.4f, 6.8f, 6.8f, 2.6f, false)
            rRect(13.4f, 13.4f, 6.8f, 6.8f, 2.6f, false)
        }

        HacGlyph.Link -> {
            drawRoundRect(tint, Offset(3.4f * u, 8.2f * u), Size(9.4f * u, 7.6f * u), CornerRadius(3.8f * u, 3.8f * u), style = stroke)
            drawRoundRect(tint, Offset(11.2f * u, 8.2f * u), Size(9.4f * u, 7.6f * u), CornerRadius(3.8f * u, 3.8f * u), style = stroke)
        }

        HacGlyph.Clipboard -> {
            rRect(5.2f, 5.2f, 13.6f, 15.6f, 3.6f, false)
            rRect(8.6f, 3.2f, 6.8f, 3.8f, 1.8f, true)
            drawLine(tint, Offset(8.6f * u, 11.8f * u), Offset(15.4f * u, 11.8f * u), 2.0f * u, StrokeCap.Round)
            drawLine(tint, Offset(8.6f * u, 15.6f * u), Offset(13.4f * u, 15.6f * u), 2.0f * u, StrokeCap.Round)
        }

        HacGlyph.Folder -> {
            val p = Path().apply {
                moveTo(3.6f * u, 7.2f * u)
                quadraticTo(3.6f * u, 4.8f * u, 6.0f * u, 4.8f * u)
                lineTo(9.4f * u, 4.8f * u)
                lineTo(11.4f * u, 7.2f * u)
                lineTo(18.0f * u, 7.2f * u)
                quadraticTo(20.4f * u, 7.2f * u, 20.4f * u, 9.6f * u)
                lineTo(20.4f * u, 16.8f * u)
                quadraticTo(20.4f * u, 19.2f * u, 18.0f * u, 19.2f * u)
                lineTo(6.0f * u, 19.2f * u)
                quadraticTo(3.6f * u, 19.2f * u, 3.6f * u, 16.8f * u)
                close()
            }
            drawPath(p, softFill, style = Fill)
            drawPath(p, tint, style = stroke)
        }

        HacGlyph.Cloud -> {
            val p = Path().apply {
                moveTo(7.4f * u, 17.6f * u)
                lineTo(17.2f * u, 17.6f * u)
                cubicTo(20.0f * u, 17.6f * u, 20.8f * u, 13.6f * u, 18.2f * u, 12.2f * u)
                cubicTo(18.4f * u, 8.2f * u, 14.0f * u, 5.8f * u, 10.6f * u, 7.8f * u)
                cubicTo(7.2f * u, 7.4f * u, 4.4f * u, 10.4f * u, 5.2f * u, 13.4f * u)
                cubicTo(3.4f * u, 14.6f * u, 4.4f * u, 17.6f * u, 7.4f * u, 17.6f * u)
                close()
            }
            drawPath(p, softFill, style = Fill)
            drawPath(p, tint, style = stroke)
        }

        HacGlyph.Edit -> {
            val p = Path().apply {
                moveTo(4.8f * u, 19.2f * u)
                lineTo(9.0f * u, 18.2f * u)
                lineTo(18.8f * u, 8.4f * u)
                quadraticTo(20.2f * u, 7.0f * u, 18.8f * u, 5.6f * u)
                lineTo(18.4f * u, 5.2f * u)
                quadraticTo(17.0f * u, 3.8f * u, 15.6f * u, 5.2f * u)
                lineTo(5.8f * u, 15.0f * u)
                close()
            }
            drawPath(p, softFill, style = Fill)
            drawPath(p, tint, style = stroke)
        }

        HacGlyph.Copy -> {
            rRect(8.4f, 8.4f, 11.4f, 11.4f, 3.0f, false)
            drawRoundRect(
                tint,
                Offset(4.2f * u, 4.2f * u),
                Size(11.4f * u, 11.4f * u),
                CornerRadius(3.0f * u, 3.0f * u),
                style = stroke,
            )
        }

        HacGlyph.Delete -> {
            drawLine(tint, Offset(4.5f * u, 7.0f * u), Offset(19.5f * u, 7.0f * u), 2.1f * u, StrokeCap.Round)
            drawRoundRect(tint, Offset(9.2f * u, 3.8f * u), Size(5.6f * u, 3.0f * u), CornerRadius(1.5f * u, 1.5f * u), style = stroke)
            rRect(6.4f, 7.4f, 11.2f, 12.8f, 3.0f, false)
            drawLine(tint, Offset(10.0f * u, 11.2f * u), Offset(10.0f * u, 16.4f * u), 1.9f * u, StrokeCap.Round)
            drawLine(tint, Offset(14.0f * u, 11.2f * u), Offset(14.0f * u, 16.4f * u), 1.9f * u, StrokeCap.Round)
        }

        HacGlyph.Back -> {
            drawPath(Path().apply {
                moveTo(14.8f * u, 6.0f * u)
                lineTo(8.8f * u, 12.0f * u)
                lineTo(14.8f * u, 18.0f * u)
            }, tint, style = Stroke(width = 2.4f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.ChevronRight -> {
            drawPath(Path().apply {
                moveTo(9.4f * u, 6.4f * u)
                lineTo(15.0f * u, 12.0f * u)
                lineTo(9.4f * u, 17.6f * u)
            }, tint, style = Stroke(width = 2.3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.ChevronDown -> {
            drawPath(Path().apply {
                moveTo(6.4f * u, 9.4f * u)
                lineTo(12.0f * u, 15.0f * u)
                lineTo(17.6f * u, 9.4f * u)
            }, tint, style = Stroke(width = 2.3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.Close -> {
            drawLine(tint, Offset(6.5f * u, 6.5f * u), Offset(17.5f * u, 17.5f * u), 2.4f * u, StrokeCap.Round)
            drawLine(tint, Offset(17.5f * u, 6.5f * u), Offset(6.5f * u, 17.5f * u), 2.4f * u, StrokeCap.Round)
        }

        HacGlyph.Check -> {
            drawPath(Path().apply {
                moveTo(5.6f * u, 12.4f * u)
                lineTo(10.2f * u, 17.0f * u)
                lineTo(18.6f * u, 7.6f * u)
            }, tint, style = Stroke(width = 2.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.Sort -> {
            // Dual vertical up/down arrows for clear sort affordance
            val sw = stroke.width
            drawLine(tint, Offset(8.2f * u, 18.2f * u), Offset(8.2f * u, 5.8f * u), sw, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(5.0f * u, 9.0f * u)
                lineTo(8.2f * u, 5.8f * u)
                lineTo(11.4f * u, 9.0f * u)
            }, tint, style = stroke)
            drawLine(tint, Offset(15.8f * u, 5.8f * u), Offset(15.8f * u, 18.2f * u), sw, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(12.6f * u, 15.0f * u)
                lineTo(15.8f * u, 18.2f * u)
                lineTo(19.0f * u, 15.0f * u)
            }, tint, style = stroke)
        }

        HacGlyph.Code -> {
            drawPath(Path().apply {
                moveTo(8.8f * u, 7.2f * u)
                lineTo(4.2f * u, 12.0f * u)
                lineTo(8.8f * u, 16.8f * u)
            }, tint, style = stroke)
            drawPath(Path().apply {
                moveTo(15.2f * u, 7.2f * u)
                lineTo(19.8f * u, 12.0f * u)
                lineTo(15.2f * u, 16.8f * u)
            }, tint, style = stroke)
        }

        HacGlyph.ArrowUp -> {
            drawLine(tint, Offset(12f * u, 18.2f * u), Offset(12f * u, 6.2f * u), 2.3f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(7.4f * u, 10.6f * u)
                lineTo(12f * u, 5.8f * u)
                lineTo(16.6f * u, 10.6f * u)
            }, tint, style = stroke)
        }

        HacGlyph.ArrowDown -> {
            drawLine(tint, Offset(12f * u, 5.8f * u), Offset(12f * u, 17.8f * u), 2.3f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(7.4f * u, 13.4f * u)
                lineTo(12f * u, 18.2f * u)
                lineTo(16.6f * u, 13.4f * u)
            }, tint, style = stroke)
        }

        HacGlyph.DragHandle -> {
            drawLine(tint, Offset(5.2f * u, 8.2f * u), Offset(18.8f * u, 8.2f * u), 2.1f * u, StrokeCap.Round)
            drawLine(tint, Offset(5.2f * u, 12.0f * u), Offset(18.8f * u, 12.0f * u), 2.1f * u, StrokeCap.Round)
            drawLine(tint, Offset(5.2f * u, 15.8f * u), Offset(18.8f * u, 15.8f * u), 2.1f * u, StrokeCap.Round)
        }

        HacGlyph.Info -> {
            drawCircle(
                color = tint.copy(alpha = if (filled) 0.16f else 1f),
                radius = 8.4f * u,
                center = Offset(12f * u, 12f * u),
                style = if (filled) Fill else stroke,
            )
            drawCircle(tint, radius = 1.25f * u, center = Offset(12f * u, 8.2f * u))
            drawLine(tint, Offset(12f * u, 11.4f * u), Offset(12f * u, 16.0f * u), 2.1f * u, StrokeCap.Round)
        }

        HacGlyph.Brand -> {
            // Minimal geometric prism cube / network core mark for HacBox brand header
            val hex = Path().apply {
                moveTo(12f * u, 3.6f * u)
                lineTo(19.2f * u, 7.8f * u)
                lineTo(19.2f * u, 16.2f * u)
                lineTo(12f * u, 20.4f * u)
                lineTo(4.8f * u, 16.2f * u)
                lineTo(4.8f * u, 7.8f * u)
                close()
            }
            if (filled) {
                drawPath(hex, tint.copy(alpha = 0.16f), style = Fill)
            }
            drawPath(hex, tint, style = Stroke(width = 2.0f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawLine(tint, Offset(12f * u, 12f * u), Offset(12f * u, 20.0f * u), 1.9f * u, StrokeCap.Round)
            drawLine(tint, Offset(12f * u, 12f * u), Offset(18.8f * u, 8.1f * u), 1.9f * u, StrokeCap.Round)
            drawLine(tint, Offset(12f * u, 12f * u), Offset(5.2f * u, 8.1f * u), 1.9f * u, StrokeCap.Round)
        }

        HacGlyph.Update -> {
            // Rounded circular upgrade badge with upward arrow
            drawCircle(
                color = tint.copy(alpha = if (filled) 0.18f else 1f),
                radius = 8.6f * u,
                center = Offset(12f * u, 12f * u),
                style = if (filled) Fill else stroke,
            )
            drawLine(tint, Offset(12f * u, 15.8f * u), Offset(12f * u, 8.4f * u), 2.2f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(8.6f * u, 11.4f * u)
                lineTo(12f * u, 8.0f * u)
                lineTo(15.4f * u, 11.4f * u)
            }, tint, style = Stroke(width = 2.2f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.Download -> {
            drawLine(tint, Offset(12f * u, 4.8f * u), Offset(12f * u, 15.2f * u), 2.2f * u, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(8.0f * u, 11.6f * u)
                lineTo(12f * u, 15.6f * u)
                lineTo(16.0f * u, 11.6f * u)
            }, tint, style = stroke)
            drawPath(Path().apply {
                moveTo(5.4f * u, 17.6f * u)
                lineTo(5.4f * u, 18.4f * u)
                quadraticTo(5.4f * u, 19.6f * u, 6.8f * u, 19.6f * u)
                lineTo(17.2f * u, 19.6f * u)
                quadraticTo(18.6f * u, 19.6f * u, 18.6f * u, 18.4f * u)
                lineTo(18.6f * u, 17.6f * u)
            }, tint, style = stroke)
        }

        HacGlyph.Key -> {
            drawCircle(
                color = tint,
                radius = 4.0f * u,
                center = Offset(8.4f * u, 12f * u),
                style = stroke,
            )
            drawLine(tint, Offset(12.4f * u, 12f * u), Offset(19.6f * u, 12f * u), 2.2f * u, StrokeCap.Round)
            drawLine(tint, Offset(16.6f * u, 12f * u), Offset(16.6f * u, 15.2f * u), 2.1f * u, StrokeCap.Round)
            drawLine(tint, Offset(19.2f * u, 12f * u), Offset(19.2f * u, 14.5f * u), 2.1f * u, StrokeCap.Round)
        }

        HacGlyph.QrCode -> {
            // Three finder squares + crisp data dots
            rRect(3.6f, 3.6f, 6.4f, 6.4f, 1.8f, false)
            rRect(14.0f, 3.6f, 6.4f, 6.4f, 1.8f, false)
            rRect(3.6f, 14.0f, 6.4f, 6.4f, 1.8f, false)
            drawCircle(tint, 1.15f * u, Offset(6.8f * u, 6.8f * u))
            drawCircle(tint, 1.15f * u, Offset(17.2f * u, 6.8f * u))
            drawCircle(tint, 1.15f * u, Offset(6.8f * u, 17.2f * u))
            rRect(14.0f, 14.0f, 2.5f, 2.5f, 0.8f, true)
            rRect(18.0f, 14.0f, 2.4f, 2.4f, 0.8f, true)
            rRect(14.0f, 18.0f, 2.4f, 2.4f, 0.8f, true)
            rRect(17.6f, 17.6f, 2.8f, 2.8f, 0.9f, true)
        }

        HacGlyph.Gallery -> {
            // Rounded photo frame with sun dot & mountain ridge
            rRect(3.6f, 4.6f, 16.8f, 14.8f, 3.2f, false)
            drawCircle(tint, 1.55f * u, Offset(8.6f * u, 9.4f * u))
            drawPath(Path().apply {
                moveTo(4.6f * u, 17.0f * u)
                lineTo(9.4f * u, 12.6f * u)
                lineTo(12.6f * u, 15.4f * u)
                lineTo(15.6f * u, 11.8f * u)
                lineTo(19.6f * u, 16.6f * u)
            }, tint, style = Stroke(width = 2.0f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        HacGlyph.Flash -> {
            // Rounded flashlight / torch beam glyph
            val path = Path().apply {
                moveTo(13.4f * u, 3.4f * u)
                lineTo(6.2f * u, 13.0f * u)
                lineTo(11.6f * u, 13.0f * u)
                lineTo(10.6f * u, 20.6f * u)
                lineTo(17.8f * u, 11.0f * u)
                lineTo(12.4f * u, 11.0f * u)
                close()
            }
            if (filled) {
                drawPath(path, tint, style = Fill)
            } else {
                drawPath(path, tint, style = Stroke(width = 2.0f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }

        HacGlyph.Monitor -> {
            // Rounded telemetry monitor frame with live pulse waveform & sleek stand
            rRect(2.8f, 3.8f, 18.4f, 12.6f, 3.2f, filled)
            val pulseColor = if (filled) Color.White else tint
            val pulsePath = Path().apply {
                moveTo(6.6f * u, 10.6f * u)
                lineTo(9.1f * u, 10.6f * u)
                lineTo(10.6f * u, 7.8f * u)
                lineTo(12.7f * u, 13.0f * u)
                lineTo(14.3f * u, 9.8f * u)
                lineTo(17.4f * u, 9.8f * u)
            }
            drawPath(
                pulsePath,
                pulseColor,
                style = Stroke(width = 1.85f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            drawLine(tint, Offset(9.2f * u, 20.0f * u), Offset(14.8f * u, 20.0f * u), stroke.width, StrokeCap.Round)
            drawLine(tint, Offset(12.0f * u, 16.4f * u), Offset(12.0f * u, 20.0f * u), stroke.width, StrokeCap.Round)
        }

        HacGlyph.Eye -> {
            val eyePath = Path().apply {
                moveTo(2.8f * u, 12f * u)
                cubicTo(4.9f * u, 7.8f * u, 8.2f * u, 6.0f * u, 12.0f * u, 6.0f * u)
                cubicTo(15.8f * u, 6.0f * u, 19.1f * u, 7.8f * u, 21.2f * u, 12.0f * u)
                cubicTo(19.1f * u, 16.2f * u, 15.8f * u, 18.0f * u, 12.0f * u, 18.0f * u)
                cubicTo(8.2f * u, 18.0f * u, 4.9f * u, 16.2f * u, 2.8f * u, 12.0f * u)
                close()
            }
            drawPath(eyePath, softFill, style = Fill)
            drawPath(eyePath, tint, style = stroke)
            drawCircle(tint, 2.8f * u, Offset(12f * u, 12f * u), style = stroke)
        }

        HacGlyph.EyeOff -> {
            val topArc = Path().apply {
                moveTo(9.9f * u, 6.3f * u)
                cubicTo(10.6f * u, 6.1f * u, 11.3f * u, 6.0f * u, 12.0f * u, 6.0f * u)
                cubicTo(15.8f * u, 6.0f * u, 19.1f * u, 7.8f * u, 21.2f * u, 12.0f * u)
                cubicTo(20.4f * u, 13.6f * u, 19.4f * u, 14.9f * u, 18.2f * u, 15.9f * u)
            }
            val bottomArc = Path().apply {
                moveTo(14.3f * u, 17.7f * u)
                cubicTo(13.5f * u, 17.9f * u, 12.8f * u, 18.0f * u, 12.0f * u, 18.0f * u)
                cubicTo(8.2f * u, 18.0f * u, 4.9f * u, 16.2f * u, 2.8f * u, 12.0f * u)
                cubicTo(3.9f * u, 9.8f * u, 5.4f * u, 8.2f * u, 7.1f * u, 7.2f * u)
            }
            drawPath(topArc, tint, style = stroke)
            drawPath(bottomArc, tint, style = stroke)
            drawLine(tint, Offset(4.2f * u, 4.2f * u), Offset(19.8f * u, 19.8f * u), stroke.width, StrokeCap.Round)
        }

        HacGlyph.Layout -> {
            // Crisp Prism dashboard-layout switcher glyph (top banner + two bottom cards)
            rRect(3.2f, 3.4f, 17.6f, 7.0f, 2.8f, filled)
            rRect(3.2f, 12.8f, 7.6f, 7.8f, 2.6f, filled)
            rRect(13.2f, 12.8f, 7.6f, 7.8f, 2.6f, false)
        }

        HacGlyph.RuleSets -> {
            // Three stacked isometric layers representing rule-set bundles
            val topPlane = Path().apply {
                moveTo(12.0f * u, 3.6f * u)
                lineTo(20.2f * u, 8.1f * u)
                lineTo(12.0f * u, 12.6f * u)
                lineTo(3.8f * u, 8.1f * u)
                close()
            }
            drawPath(topPlane, if (filled) tint else softFill, style = Fill)
            drawPath(topPlane, tint, style = stroke)
            val midLayer = Path().apply {
                moveTo(4.0f * u, 12.4f * u)
                lineTo(12.0f * u, 16.7f * u)
                lineTo(20.0f * u, 12.4f * u)
            }
            drawPath(midLayer, tint, style = stroke)
            val botLayer = Path().apply {
                moveTo(4.0f * u, 16.4f * u)
                lineTo(12.0f * u, 20.6f * u)
                lineTo(20.0f * u, 16.4f * u)
            }
            drawPath(botLayer, tint, style = stroke)
        }

        HacGlyph.Filter -> {
            // Rounded funnel for traffic/list filtering
            val funnel = Path().apply {
                moveTo(3.8f * u, 5.2f * u)
                lineTo(20.2f * u, 5.2f * u)
                lineTo(14.1f * u, 12.2f * u)
                lineTo(14.1f * u, 17.6f * u)
                lineTo(9.9f * u, 19.6f * u)
                lineTo(9.9f * u, 12.2f * u)
                close()
            }
            drawPath(funnel, if (filled) tint else softFill, style = Fill)
            drawPath(funnel, tint, style = stroke)
        }

        HacGlyph.Reset -> {
            // Counterclockwise restore arc with crisp arrowhead
            drawArc(
                color = tint,
                startAngle = -145f,
                sweepAngle = 295f,
                useCenter = false,
                topLeft = Offset(4.8f * u, 4.8f * u),
                size = Size(14.4f * u, 14.4f * u),
                style = stroke,
            )
            val head = Path().apply {
                moveTo(4.6f * u, 4.6f * u)
                lineTo(4.6f * u, 9.2f * u)
                lineTo(9.2f * u, 9.2f * u)
            }
            drawPath(head, tint, style = stroke)
        }

        HacGlyph.BarChart -> {
            // Three ascending capsule bars matching Prism Traffic Stats chart
            rRect(4.2f, 12.6f, 3.8f, 7.6f, 1.9f, filled)
            rRect(10.1f, 4.2f, 3.8f, 16.0f, 1.9f, filled)
            rRect(16.0f, 8.8f, 3.8f, 11.4f, 1.9f, filled)
        }

        HacGlyph.Export -> {
            val sw = stroke.width
            drawLine(tint, Offset(12.0f * u, 14.5f * u), Offset(12.0f * u, 4.6f * u), sw, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(8.2f * u, 8.4f * u)
                lineTo(12.0f * u, 4.6f * u)
                lineTo(15.8f * u, 8.4f * u)
            }, tint, style = stroke)
            drawPath(Path().apply {
                moveTo(5.0f * u, 13.8f * u)
                lineTo(5.0f * u, 16.8f * u)
                cubicTo(5.0f * u, 18.4f * u, 6.1f * u, 19.5f * u, 7.7f * u, 19.5f * u)
                lineTo(16.3f * u, 19.5f * u)
                cubicTo(17.9f * u, 19.5f * u, 19.0f * u, 18.4f * u, 19.0f * u, 16.8f * u)
                lineTo(19.0f * u, 13.8f * u)
            }, tint, style = stroke)
        }

        HacGlyph.Deduplicate -> {
            val sw = stroke.width
            drawPath(Path().apply {
                moveTo(8.5f * u, 7.4f * u)
                lineTo(8.5f * u, 5.9f * u)
                cubicTo(8.5f * u, 4.7f * u, 9.4f * u, 3.8f * u, 10.6f * u, 3.8f * u)
                lineTo(18.1f * u, 3.8f * u)
                cubicTo(19.3f * u, 3.8f * u, 20.2f * u, 4.7f * u, 20.2f * u, 5.9f * u)
                lineTo(20.2f * u, 13.4f * u)
                cubicTo(20.2f * u, 14.6f * u, 19.3f * u, 15.5f * u, 18.1f * u, 15.5f * u)
                lineTo(16.6f * u, 15.5f * u)
            }, tint.copy(alpha = 0.65f), style = stroke)
            rRect(3.8f, 8.5f, 11.7f, 11.7f, 2.8f, filled)
            drawLine(
                color = if (filled) Color.White else tint,
                start = Offset(7.2f * u, 14.35f * u),
                end = Offset(12.1f * u, 14.35f * u),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }

        HacGlyph.Tailscale -> {
            val dimTint = tint.copy(alpha = 0.28f)
            val rDim = 2.0f * u
            val rSolid = 2.1f * u
            drawCircle(dimTint, rDim, Offset(6.2f * u, 6.2f * u))
            drawCircle(dimTint, rDim, Offset(12.0f * u, 6.2f * u))
            drawCircle(dimTint, rDim, Offset(17.8f * u, 6.2f * u))
            drawCircle(tint, rSolid, Offset(6.2f * u, 12.0f * u))
            drawCircle(tint, rSolid, Offset(12.0f * u, 12.0f * u))
            drawCircle(tint, rSolid, Offset(17.8f * u, 12.0f * u))
            drawCircle(dimTint, rDim, Offset(6.2f * u, 17.8f * u))
            drawCircle(tint, rSolid, Offset(12.0f * u, 17.8f * u))
            drawCircle(dimTint, rDim, Offset(17.8f * u, 17.8f * u))
        }

        HacGlyph.Mcp -> {
            val mcpStroke = Stroke(
                width = 2.05f * u,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            )
            // First connector arch + center diagonal rail
            drawPath(
                Path().apply {
                    moveTo(4.2f * u, 12.3f * u)
                    lineTo(11.8f * u, 4.7f * u)
                    arcTo(
                        rect = Rect(
                            left = (13.6f - 2.55f) * u,
                            top = (6.5f - 2.55f) * u,
                            right = (13.6f + 2.55f) * u,
                            bottom = (6.5f + 2.55f) * u,
                        ),
                        startAngleDegrees = -135f,
                        sweepAngleDegrees = 180f,
                        forceMoveTo = false,
                    )
                    lineTo(7.8f * u, 15.9f * u)
                },
                tint,
                style = mcpStroke,
            )
            // Second linked connector arch + plug tail
            drawPath(
                Path().apply {
                    moveTo(15.4f * u, 8.3f * u)
                    arcTo(
                        rect = Rect(
                            left = (17.2f - 2.55f) * u,
                            top = (10.1f - 2.55f) * u,
                            right = (17.2f + 2.55f) * u,
                            bottom = (10.1f + 2.55f) * u,
                        ),
                        startAngleDegrees = -135f,
                        sweepAngleDegrees = 180f,
                        forceMoveTo = false,
                    )
                    lineTo(13.5f * u, 17.4f * u)
                    quadraticTo(12.8f * u, 18.1f * u, 13.5f * u, 18.8f * u)
                    lineTo(14.8f * u, 20.1f * u)
                },
                tint,
                style = mcpStroke,
            )
        }

        HacGlyph.Logout -> {
            val sw = stroke.width
            drawPath(Path().apply {
                moveTo(10.2f * u, 4.6f * u)
                lineTo(6.8f * u, 4.6f * u)
                cubicTo(5.4f * u, 4.6f * u, 4.4f * u, 5.6f * u, 4.4f * u, 7.0f * u)
                lineTo(4.4f * u, 17.0f * u)
                cubicTo(4.4f * u, 18.4f * u, 5.4f * u, 19.4f * u, 6.8f * u, 19.4f * u)
                lineTo(10.2f * u, 19.4f * u)
            }, tint, style = stroke)
            drawLine(tint, Offset(10.4f * u, 12.0f * u), Offset(19.6f * u, 12.0f * u), sw, StrokeCap.Round)
            drawPath(Path().apply {
                moveTo(16.0f * u, 8.4f * u)
                lineTo(19.6f * u, 12.0f * u)
                lineTo(16.0f * u, 15.6f * u)
            }, tint, style = stroke)
        }
    }
}
