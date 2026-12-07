package com.hacrubin.hacbox.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hacrubin.hacbox.data.model.TrafficSample

/**
 * Smooth dual-curve cubic Bezier live traffic graph inspired by FlClash's TrafficBeat widget.
 * Reuses pre-allocated Path and Brush instances to avoid per-tick GC churn.
 */
@Composable
fun TrafficBeatChart(
    history: List<TrafficSample>,
    modifier: Modifier = Modifier,
    height: Dp = 108.dp,
    downloadColor: Color = MaterialTheme.colorScheme.primary,
    uploadColor: Color = MaterialTheme.colorScheme.tertiary,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val downStrokePath = remember { Path() }
    val downFillPath = remember { Path() }
    val upStrokePath = remember { Path() }
    val upFillPath = remember { Path() }

    val downBrush = remember(downloadColor) {
        Brush.verticalGradient(
            colors = listOf(downloadColor.copy(alpha = 0.28f), downloadColor.copy(alpha = 0.01f)),
        )
    }
    val upBrush = remember(uploadColor) {
        Brush.verticalGradient(
            colors = listOf(uploadColor.copy(alpha = 0.20f), uploadColor.copy(alpha = 0.01f)),
        )
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
    ) {
        val w = size.width
        val h = size.height
        val count = history.size
        if (w <= 0f || h <= 0f || count < 2) return@Canvas

        val gridStrokePx = 1.dp.toPx()
        for (i in 1..2) {
            val y = h * (i / 3f)
            drawLine(
                color = gridColor,
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = gridStrokePx,
            )
        }

        var maxRate = 16L * 1024L
        for (i in 0 until count) {
            val s = history[i]
            if (s.downlinkRate > maxRate) maxRate = s.downlinkRate
            if (s.uplinkRate > maxRate) maxRate = s.uplinkRate
        }
        val maxVal = maxRate.toFloat()
        val stepX = w / (count - 1).coerceAtLeast(1)
        val usableH = h * 0.86f
        val bottomPad = h * 0.06f

        fun populateCurve(
            strokePath: Path,
            fillPath: Path,
            isDownlink: Boolean,
        ) {
            strokePath.reset()
            fillPath.reset()
            var prevX = 0f
            val firstVal = if (isDownlink) history[0].downlinkRate.toFloat() else history[0].uplinkRate.toFloat()
            var prevY = h - ((firstVal / maxVal).coerceIn(0f, 1f) * usableH) - bottomPad
            strokePath.moveTo(prevX, prevY)
            fillPath.moveTo(prevX, h)
            fillPath.lineTo(prevX, prevY)

            for (i in 1 until count) {
                val x = i * stepX
                val v = if (isDownlink) history[i].downlinkRate.toFloat() else history[i].uplinkRate.toFloat()
                val y = h - ((v / maxVal).coerceIn(0f, 1f) * usableH) - bottomPad
                val midX = (prevX + x) * 0.5f
                strokePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
                prevX = x
                prevY = y
            }
            fillPath.lineTo(prevX, h)
            fillPath.close()
        }

        populateCurve(downStrokePath, downFillPath, isDownlink = true)
        populateCurve(upStrokePath, upFillPath, isDownlink = false)

        drawPath(path = downFillPath, brush = downBrush)
        drawPath(
            path = downStrokePath,
            color = downloadColor,
            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        drawPath(path = upFillPath, brush = upBrush)
        drawPath(
            path = upStrokePath,
            color = uploadColor,
            style = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
