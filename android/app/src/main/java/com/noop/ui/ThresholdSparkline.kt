package com.noop.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One value of a time series, for the fork's line charts. */
internal data class SeriesPoint(val epochSec: Long, val value: Double)

/** A shaded stretch of time behind the line (a workout, say). */
internal data class SeriesBand(val fromSec: Long, val toSec: Long)

/** What a fork line chart shows. Prepared off the main thread and handed to [ThresholdSparkline] as is. */
internal data class SeriesChart(
    val points: List<SeriesPoint>,
    val fromSec: Long,
    val toSec: Long,
    val yMin: Double,
    val yMax: Double,
    /** Dashed horizontal guides. */
    val guides: List<Double>,
    /** Values below this get a warning dot. */
    val warnBelow: Double,
    /** Longer gaps than this break the line. */
    val maxGapSec: Long,
    val bands: List<SeriesBand> = emptyList(),
    /** Vertical event lines, e.g. meals. */
    val marks: List<Long> = emptyList(),
)

/**
 * The line chart behind the fork's glucose and oxygen cards. The path is built once per size and data set
 * ([drawWithCache]), so scrolling only replays it.
 */
@Composable
internal fun ThresholdSparkline(chart: SeriesChart, line: Color, mark: Color = line, height: Dp = 72.dp) {
    if (chart.points.size < 2) return
    val guide = Palette.textTertiary
    val warn = Palette.statusWarning
    val band = Palette.effortColor.copy(alpha = 0.18f)
    Spacer(
        Modifier.fillMaxWidth().height(height).drawWithCache {
            val span = (chart.toSec - chart.fromSec).coerceAtLeast(1)
            val range = (chart.yMax - chart.yMin).coerceAtLeast(1.0)
            fun x(t: Long) = (t - chart.fromSec).toFloat() / span * size.width
            fun y(v: Double) = (size.height * (1 - (v - chart.yMin) / range)).toFloat()
            val path = Path()
            val low = ArrayList<Offset>()
            var prev: Long? = null
            for (p in chart.points) {
                val at = Offset(x(p.epochSec), y(p.value))
                if (prev == null || p.epochSec - prev > chart.maxGapSec) path.moveTo(at.x, at.y) else path.lineTo(at.x, at.y)
                if (p.value < chart.warnBelow) low += at
                prev = p.epochSec
            }
            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
            val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            onDrawBehind {
                for (b in chart.bands) {
                    drawRect(band, Offset(x(b.fromSec), 0f), Size((x(b.toSec) - x(b.fromSec)).coerceAtLeast(1f), size.height))
                }
                for (g in chart.guides) {
                    drawLine(guide, Offset(0f, y(g)), Offset(size.width, y(g)), strokeWidth = 1f, pathEffect = dash)
                }
                for (m in chart.marks) {
                    drawLine(mark, Offset(x(m), 0f), Offset(x(m), size.height), strokeWidth = 1.5.dp.toPx())
                }
                drawPath(path, line, style = stroke)
                drawPoints(low, PointMode.Points, warn, strokeWidth = 5.dp.toPx(), cap = StrokeCap.Round)
            }
        },
    )
}
