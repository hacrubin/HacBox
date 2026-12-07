package com.hacrubin.hacbox.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Crisp 3:2 rectangular rounded country flag icon drawn cleanly via GPU Canvas for 33 common
 * global & proxy regions (zero font/ROM rendering gaps or emoji padding), falling back smoothly
 * to the native regional indicator flag emoji for any other valid ISO-3166 alpha-2 code.
 */
@Composable
fun CountryFlagIcon(
    countryCode: String,
    modifier: Modifier = Modifier,
    width: Dp = 36.dp,
    height: Dp = 24.dp,
    cornerRadius: Dp = 5.dp,
) {
    val surfaces = LocalPrismSurfaces.current
    val code = remember(countryCode) { countryCode.trim().uppercase() }
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }

    Box(
        modifier = modifier
            .size(width = width, height = height)
            .clip(shape)
            .background(surfaces.block)
            .then(
                if (!surfaces.isDark) {
                    Modifier.border(
                        width = 0.6.dp,
                        color = Color.Black.copy(alpha = 0.10f),
                        shape = shape,
                    )
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            code.length != 2 -> {
                HacIcon(
                    glyph = HacGlyph.Proxies,
                    size = height * 0.62f,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }

            code in VECTOR_FLAG_CODES -> {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawVectorFlag(code)
                }
            }

            else -> {
                Text(
                    text = isoToFlagEmoji(code),
                    fontSize = (height.value * 0.72f).sp,
                    maxLines = 1,
                )
            }
        }
    }
}

private val VECTOR_FLAG_CODES = setOf(
    "CN", "HK", "MO", "TW", "JP", "KR", "SG", "US", "GB", "DE",
    "FR", "NL", "IT", "RU", "CA", "AU", "CH", "SE", "NO", "FI",
    "PL", "UA", "TR", "IN", "VN", "TH", "ID", "MY", "AE", "LU",
    "IE", "ES", "BR",
)

private fun isoToFlagEmoji(code: String): String {
    if (code.length != 2) return ""
    val a = code[0]
    val b = code[1]
    if (a !in 'A'..'Z' || b !in 'A'..'Z') return code
    val first = Character.toChars(0x1F1E6 + (a - 'A'))
    val second = Character.toChars(0x1F1E6 + (b - 'A'))
    return String(first) + String(second)
}

private fun DrawScope.drawVectorFlag(code: String) {
    val w = size.width
    val h = size.height

    when (code) {
        "CN" -> {
            val red = Color(0xFFDE2910)
            val yellow = Color(0xFFFFDE00)
            drawRect(red)
            drawFivePointStar(Offset(w * 0.167f, h * 0.25f), h * 0.145f, yellow)
            drawFivePointStar(Offset(w * 0.333f, h * 0.11f), h * 0.048f, yellow, rotationDeg = 23f)
            drawFivePointStar(Offset(w * 0.400f, h * 0.21f), h * 0.048f, yellow, rotationDeg = 45f)
            drawFivePointStar(Offset(w * 0.400f, h * 0.34f), h * 0.048f, yellow, rotationDeg = 0f)
            drawFivePointStar(Offset(w * 0.333f, h * 0.44f), h * 0.048f, yellow, rotationDeg = 20f)
        }

        "HK" -> {
            drawRect(Color(0xFFDE2910))
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = h * 0.24f
            for (i in 0 until 5) {
                val angle = -90.0 + i * 72.0
                val rad = angle * PI / 180.0
                val px = cx + (r * 0.72f * cos(rad)).toFloat()
                val py = cy + (r * 0.72f * sin(rad)).toFloat()
                drawCircle(Color.White, radius = h * 0.105f, center = Offset(px, py))
            }
            drawCircle(Color(0xFFDE2910), radius = h * 0.065f, center = Offset(cx, cy))
        }

        "MO" -> {
            drawRect(Color(0xFF00785E))
            val cx = w * 0.5f
            val cy = h * 0.56f
            // Stylized 3-petal lotus + 5 stars arc
            drawCircle(Color.White, radius = h * 0.14f, center = Offset(cx, cy - h * 0.04f))
            drawCircle(Color.White, radius = h * 0.11f, center = Offset(cx - h * 0.16f, cy + h * 0.04f))
            drawCircle(Color.White, radius = h * 0.11f, center = Offset(cx + h * 0.16f, cy + h * 0.04f))
            drawFivePointStar(Offset(cx, h * 0.19f), h * 0.065f, Color(0xFFFFDE00))
            drawFivePointStar(Offset(cx - h * 0.18f, h * 0.24f), h * 0.042f, Color(0xFFFFDE00))
            drawFivePointStar(Offset(cx + h * 0.18f, h * 0.24f), h * 0.042f, Color(0xFFFFDE00))
        }

        "TW" -> {
            drawRect(Color(0xFFFE0000))
            drawRect(Color(0xFF000095), size = Size(w * 0.5f, h * 0.5f))
            val cx = w * 0.25f
            val cy = h * 0.25f
            drawMultiRayStar(Offset(cx, cy), h * 0.155f, h * 0.085f, 12, Color.White)
            drawCircle(Color(0xFF000095), radius = h * 0.082f, center = Offset(cx, cy))
            drawCircle(Color.White, radius = h * 0.068f, center = Offset(cx, cy))
        }

        "JP" -> {
            drawRect(Color.White)
            drawCircle(Color(0xFFBC002D), radius = h * 0.30f, center = Offset(w * 0.5f, h * 0.5f))
        }

        "KR" -> {
            drawRect(Color.White)
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = h * 0.26f
            drawArc(
                color = Color(0xFFCD2E3A),
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = true,
                topLeft = Offset(cx - r, cy - r),
                size = Size(r * 2, r * 2),
            )
            drawArc(
                color = Color(0xFF0047A0),
                startAngle = 0f,
                sweepAngle = 180f,
                useCenter = true,
                topLeft = Offset(cx - r, cy - r),
                size = Size(r * 2, r * 2),
            )
            drawCircle(Color(0xFFCD2E3A), radius = r * 0.5f, center = Offset(cx - r * 0.5f, cy))
            drawCircle(Color(0xFF0047A0), radius = r * 0.5f, center = Offset(cx + r * 0.5f, cy))
            // Four corner trigram strokes
            val barColor = Color(0xFF111111)
            val strokeW = h * 0.042f
            val corners = listOf(
                Triple(w * 0.20f, h * 0.24f, -35f),
                Triple(w * 0.80f, h * 0.24f, 35f),
                Triple(w * 0.20f, h * 0.76f, 35f),
                Triple(w * 0.80f, h * 0.76f, -35f),
            )
            corners.forEach { (x, y, deg) ->
                rotate(deg, pivot = Offset(x, y)) {
                    val bw = w * 0.14f
                    drawLine(barColor, Offset(x - bw / 2, y - strokeW * 1.5f), Offset(x + bw / 2, y - strokeW * 1.5f), strokeW)
                    drawLine(barColor, Offset(x - bw / 2, y), Offset(x + bw / 2, y), strokeW)
                    drawLine(barColor, Offset(x - bw / 2, y + strokeW * 1.5f), Offset(x + bw / 2, y + strokeW * 1.5f), strokeW)
                }
            }
        }

        "SG" -> {
            drawRect(Color(0xFFEF3340), size = Size(w, h * 0.5f))
            drawRect(Color.White, topLeft = Offset(0f, h * 0.5f), size = Size(w, h * 0.5f))
            // Crescent + 5 stars in upper-left canton
            drawCircle(Color.White, radius = h * 0.17f, center = Offset(w * 0.20f, h * 0.25f))
            drawCircle(Color(0xFFEF3340), radius = h * 0.155f, center = Offset(w * 0.25f, h * 0.25f))
            val scx = w * 0.30f
            val scy = h * 0.25f
            val sr = h * 0.088f
            for (i in 0 until 5) {
                val a = (-90.0 + i * 72.0) * PI / 180.0
                drawFivePointStar(
                    Offset(scx + (sr * cos(a)).toFloat(), scy + (sr * sin(a)).toFloat()),
                    h * 0.032f,
                    Color.White,
                )
            }
        }

        "US" -> {
            drawRect(Color.White)
            val stripeH = h / 13f
            val red = Color(0xFFB22234)
            for (i in 0 until 13 step 2) {
                drawRect(red, topLeft = Offset(0f, i * stripeH), size = Size(w, stripeH + 0.5f))
            }
            val cw = w * 0.42f
            val ch = stripeH * 7f
            drawRect(Color(0xFF3C3B6E), size = Size(cw, ch))
            // Clean crisp star dot matrix
            val dotR = h * 0.025f
            for (row in 0 until 4) {
                for (col in 0 until 5) {
                    val x = cw * (0.14f + col * 0.18f)
                    val y = ch * (0.18f + row * 0.21f)
                    drawCircle(Color.White, radius = dotR, center = Offset(x, y))
                }
            }
        }

        "GB" -> {
            drawUnionJack(Offset.Zero, Size(w, h))
        }

        "AU" -> {
            drawRect(Color(0xFF012169))
            drawUnionJack(Offset.Zero, Size(w * 0.5f, h * 0.5f))
            drawFivePointStar(Offset(w * 0.25f, h * 0.74f), h * 0.105f, Color.White)
            drawFivePointStar(Offset(w * 0.76f, h * 0.22f), h * 0.055f, Color.White)
            drawFivePointStar(Offset(w * 0.66f, h * 0.44f), h * 0.055f, Color.White)
            drawFivePointStar(Offset(w * 0.85f, h * 0.39f), h * 0.055f, Color.White)
            drawFivePointStar(Offset(w * 0.76f, h * 0.78f), h * 0.060f, Color.White)
        }

        "CA" -> {
            val red = Color(0xFFD80621)
            drawRect(Color.White)
            drawRect(red, size = Size(w * 0.25f, h))
            drawRect(red, topLeft = Offset(w * 0.75f, 0f), size = Size(w * 0.25f, h))
            // Stylized geometric maple leaf silhouette
            val leaf = Path().apply {
                moveTo(w * 0.50f, h * 0.15f)
                lineTo(w * 0.55f, h * 0.34f)
                lineTo(w * 0.65f, h * 0.31f)
                lineTo(w * 0.60f, h * 0.48f)
                lineTo(w * 0.68f, h * 0.52f)
                lineTo(w * 0.56f, h * 0.68f)
                lineTo(w * 0.52f, h * 0.68f)
                lineTo(w * 0.52f, h * 0.85f)
                lineTo(w * 0.48f, h * 0.85f)
                lineTo(w * 0.48f, h * 0.68f)
                lineTo(w * 0.44f, h * 0.68f)
                lineTo(w * 0.32f, h * 0.52f)
                lineTo(w * 0.40f, h * 0.48f)
                lineTo(w * 0.35f, h * 0.31f)
                lineTo(w * 0.45f, h * 0.34f)
                close()
            }
            drawPath(leaf, red, style = Fill)
        }

        "DE" -> drawHorizontalTriband(Color(0xFF111111), Color(0xFFDD0000), Color(0xFFFFCE00))
        "NL" -> drawHorizontalTriband(Color(0xFFAE1C28), Color.White, Color(0xFF21468B))
        "LU" -> drawHorizontalTriband(Color(0xFFEF3340), Color.White, Color(0xFF00A3E0))
        "RU" -> drawHorizontalTriband(Color.White, Color(0xFF0039A6), Color(0xFFD52B1E))
        "IN" -> {
            drawHorizontalTriband(Color(0xFFFF9933), Color.White, Color(0xFF138808))
            drawCircle(Color(0xFF000080), radius = h * 0.12f, center = Offset(w * 0.5f, h * 0.5f))
        }

        "FR" -> drawVerticalTriband(Color(0xFF002395), Color.White, Color(0xFFED2939))
        "IT" -> drawVerticalTriband(Color(0xFF009246), Color.White, Color(0xFFCE2B37))
        "IE" -> drawVerticalTriband(Color(0xFF169B62), Color.White, Color(0xFFFF883E))

        "PL" -> {
            drawRect(Color.White, size = Size(w, h * 0.5f))
            drawRect(Color(0xFFDC143C), topLeft = Offset(0f, h * 0.5f), size = Size(w, h * 0.5f))
        }

        "ID" -> {
            drawRect(Color(0xFFCE1126), size = Size(w, h * 0.5f))
            drawRect(Color.White, topLeft = Offset(0f, h * 0.5f), size = Size(w, h * 0.5f))
        }

        "UA" -> {
            drawRect(Color(0xFF0057B7), size = Size(w, h * 0.5f))
            drawRect(Color(0xFFFFD700), topLeft = Offset(0f, h * 0.5f), size = Size(w, h * 0.5f))
        }

        "CH" -> {
            drawRect(Color(0xFFD52B1E))
            val armW = h * 0.20f
            val armL = h * 0.60f
            drawRect(Color.White, topLeft = Offset((w - armW) / 2f, (h - armL) / 2f), size = Size(armW, armL))
            drawRect(Color.White, topLeft = Offset((w - armL) / 2f, (h - armW) / 2f), size = Size(armL, armW))
        }

        "SE" -> {
            drawRect(Color(0xFF006AA7))
            val cw = h * 0.20f
            drawRect(Color(0xFFFECC00), topLeft = Offset(w * 0.30f, 0f), size = Size(cw, h))
            drawRect(Color(0xFFFECC00), topLeft = Offset(0f, (h - cw) / 2f), size = Size(w, cw))
        }

        "NO" -> {
            drawRect(Color(0xFFBA0C2F))
            val outer = h * 0.25f
            val inner = h * 0.13f
            drawRect(Color.White, topLeft = Offset(w * 0.28f, 0f), size = Size(outer, h))
            drawRect(Color.White, topLeft = Offset(0f, (h - outer) / 2f), size = Size(w, outer))
            drawRect(Color(0xFF00205B), topLeft = Offset(w * 0.28f + (outer - inner) / 2f, 0f), size = Size(inner, h))
            drawRect(Color(0xFF00205B), topLeft = Offset(0f, (h - inner) / 2f), size = Size(w, inner))
        }

        "FI" -> {
            drawRect(Color.White)
            val cw = h * 0.24f
            drawRect(Color(0xFF003580), topLeft = Offset(w * 0.28f, 0f), size = Size(cw, h))
            drawRect(Color(0xFF003580), topLeft = Offset(0f, (h - cw) / 2f), size = Size(w, cw))
        }

        "VN" -> {
            drawRect(Color(0xFFDA251D))
            drawFivePointStar(Offset(w * 0.5f, h * 0.5f), h * 0.29f, Color(0xFFFFFF00))
        }

        "TR" -> {
            drawRect(Color(0xFFE30A17))
            drawCircle(Color.White, radius = h * 0.24f, center = Offset(w * 0.38f, h * 0.5f))
            drawCircle(Color(0xFFE30A17), radius = h * 0.195f, center = Offset(w * 0.44f, h * 0.5f))
            drawFivePointStar(Offset(w * 0.61f, h * 0.5f), h * 0.105f, Color.White, rotationDeg = -18f)
        }

        "TH" -> {
            val s = h / 6f
            drawRect(Color(0xFFA51931), size = Size(w, s))
            drawRect(Color.White, topLeft = Offset(0f, s), size = Size(w, s))
            drawRect(Color(0xFF2D2A4A), topLeft = Offset(0f, s * 2f), size = Size(w, s * 2f))
            drawRect(Color.White, topLeft = Offset(0f, s * 4f), size = Size(w, s))
            drawRect(Color(0xFFA51931), topLeft = Offset(0f, s * 5f), size = Size(w, s + 1f))
        }

        "MY" -> {
            drawRect(Color.White)
            val sh = h / 14f
            for (i in 0 until 14 step 2) {
                drawRect(Color(0xFFCC0001), topLeft = Offset(0f, i * sh), size = Size(w, sh + 0.5f))
            }
            val cw = w * 0.50f
            val ch = sh * 8f
            drawRect(Color(0xFF010066), size = Size(cw, ch))
            drawCircle(Color(0xFFFFCC00), radius = ch * 0.34f, center = Offset(cw * 0.38f, ch * 0.5f))
            drawCircle(Color(0xFF010066), radius = ch * 0.28f, center = Offset(cw * 0.46f, ch * 0.5f))
            drawMultiRayStar(Offset(cw * 0.66f, ch * 0.5f), ch * 0.26f, ch * 0.13f, 10, Color(0xFFFFCC00))
        }

        "AE" -> {
            drawHorizontalTriband(Color(0xFF00732F), Color.White, Color(0xFF111111))
            drawRect(Color(0xFFFF0000), size = Size(w * 0.26f, h))
        }

        "ES" -> {
            drawRect(Color(0xFFAA151B), size = Size(w, h * 0.25f))
            drawRect(Color(0xFFF1BF00), topLeft = Offset(0f, h * 0.25f), size = Size(w, h * 0.50f))
            drawRect(Color(0xFFAA151B), topLeft = Offset(0f, h * 0.75f), size = Size(w, h * 0.25f))
            drawCircle(Color(0xFFAA151B), radius = h * 0.11f, center = Offset(w * 0.32f, h * 0.5f))
        }

        "BR" -> {
            drawRect(Color(0xFF009C3B))
            val diamond = Path().apply {
                moveTo(w * 0.5f, h * 0.12f)
                lineTo(w * 0.86f, h * 0.5f)
                lineTo(w * 0.5f, h * 0.88f)
                lineTo(w * 0.14f, h * 0.5f)
                close()
            }
            drawPath(diamond, Color(0xFFFFDF00), style = Fill)
            drawCircle(Color(0xFF002776), radius = h * 0.22f, center = Offset(w * 0.5f, h * 0.5f))
        }
    }
}

private fun DrawScope.drawHorizontalTriband(top: Color, mid: Color, bot: Color) {
    val sh = size.height / 3f
    drawRect(top, size = Size(size.width, sh + 0.5f))
    drawRect(mid, topLeft = Offset(0f, sh), size = Size(size.width, sh + 0.5f))
    drawRect(bot, topLeft = Offset(0f, sh * 2f), size = Size(size.width, sh + 1f))
}

private fun DrawScope.drawVerticalTriband(left: Color, mid: Color, right: Color) {
    val sw = size.width / 3f
    drawRect(left, size = Size(sw + 0.5f, size.height))
    drawRect(mid, topLeft = Offset(sw, 0f), size = Size(sw + 0.5f, size.height))
    drawRect(right, topLeft = Offset(sw * 2f, 0f), size = Size(sw + 1f, size.height))
}

private fun DrawScope.drawUnionJack(topLeft: Offset, sz: Size) {
    val x0 = topLeft.x
    val y0 = topLeft.y
    val w = sz.width
    val h = sz.height
    drawRect(Color(0xFF012169), topLeft = topLeft, size = sz)
    val whiteDiag = h * 0.20f
    val redDiag = h * 0.10f
    drawLine(Color.White, Offset(x0, y0), Offset(x0 + w, y0 + h), strokeWidth = whiteDiag)
    drawLine(Color.White, Offset(x0 + w, y0), Offset(x0, y0 + h), strokeWidth = whiteDiag)
    drawLine(Color(0xFFC8102E), Offset(x0, y0), Offset(x0 + w, y0 + h), strokeWidth = redDiag)
    drawLine(Color(0xFFC8102E), Offset(x0 + w, y0), Offset(x0, y0 + h), strokeWidth = redDiag)
    val whiteCross = h * 0.30f
    val redCross = h * 0.18f
    drawRect(Color.White, topLeft = Offset(x0 + (w - whiteCross) / 2f, y0), size = Size(whiteCross, h))
    drawRect(Color.White, topLeft = Offset(x0, y0 + (h - whiteCross) / 2f), size = Size(w, whiteCross))
    drawRect(Color(0xFFC8102E), topLeft = Offset(x0 + (w - redCross) / 2f, y0), size = Size(redCross, h))
    drawRect(Color(0xFFC8102E), topLeft = Offset(x0, y0 + (h - redCross) / 2f), size = Size(w, redCross))
}

private fun DrawScope.drawFivePointStar(
    center: Offset,
    outerRadius: Float,
    color: Color,
    rotationDeg: Float = 0f,
) {
    drawMultiRayStar(center, outerRadius, outerRadius * 0.382f, 5, color, rotationDeg)
}

private fun DrawScope.drawMultiRayStar(
    center: Offset,
    outerRadius: Float,
    innerRadius: Float,
    points: Int,
    color: Color,
    rotationDeg: Float = 0f,
) {
    val path = Path()
    val step = PI / points
    val startRad = (-90.0 + rotationDeg) * PI / 180.0
    for (i in 0 until points * 2) {
        val r = if (i % 2 == 0) outerRadius else innerRadius
        val angle = startRad + i * step
        val x = center.x + (r * cos(angle)).toFloat()
        val y = center.y + (r * sin(angle)).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    drawPath(path, color = color, style = Fill)
}
