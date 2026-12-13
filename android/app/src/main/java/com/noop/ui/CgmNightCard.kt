package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.noop.R
import com.noop.analytics.CgmStats
import com.noop.ingest.CgmParsers.Reading
import java.util.Locale
import kotlin.math.roundToInt

/**
 * noopCPAP fork (Android-only): glucose during the selected night's sleep window — a sparkline with the
 * 70 and 140 mg/dL guides, the window's mean / range / time in range / variability, and the mean of the
 * half hour before waking. [readings] are the window's readings (already sliced to the night); null or
 * empty renders an honest empty state.
 */
@Composable
internal fun CgmNightCard(readings: List<Reading>?, wakeSec: Long?) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricPurple) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space14)) {
            val summary = readings?.let { CgmStats.summarize(it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Overline(uiString(R.string.cgm_overline))
                    Text(uiString(R.string.cgm_section_title), style = NoopType.headline, color = Palette.textPrimary)
                }
                if (summary != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        Overline(uiString(R.string.cgm_mean), color = Palette.textTertiary)
                        Text("${summary.mean.roundToInt()} mg/dl", style = NoopType.chartValue, color = Palette.metricPurple)
                    }
                }
            }
            if (readings.isNullOrEmpty() || summary == null) {
                Text(uiString(R.string.cgm_no_night), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }

            GlucoseSparkline(readings)

            SleepHairline()
            val beforeWake = wakeSec?.let { CgmStats.meanBefore(readings, it) }
            Row(modifier = Modifier.fillMaxWidth()) {
                listOf(
                    uiString(R.string.cgm_range) to "${summary.min.roundToInt()}–${summary.max.roundToInt()}",
                    uiString(R.string.cgm_in_range) to "${summary.tirPct.roundToInt()} %",
                    uiString(R.string.cgm_variability) to String.format(Locale.US, "%.0f %%", summary.cvPct),
                    uiString(R.string.cgm_before_waking) to (beforeWake?.let { "${it.roundToInt()}" } ?: "—"),
                ).forEach { (label, value) ->
                    Column(modifier = Modifier.weight(1f)) {
                        Overline(label, color = Palette.textTertiary)
                        Text(value, style = NoopType.captionNumber, color = Palette.textPrimary)
                    }
                }
            }
            if (summary.belowPct > 0.0) {
                Text(uiString(R.string.cgm_low_hint), style = NoopType.caption, color = Palette.statusWarning)
            }
        }
    }
}

@Composable
private fun GlucoseSparkline(readings: List<Reading>) {
    val line = Palette.metricPurple
    val guide = Palette.textTertiary
    val low = Palette.statusWarning
    Canvas(modifier = Modifier.fillMaxWidth().height(72.dp)) {
        val t0 = readings.first().epochSec
        val t1 = readings.last().epochSec.coerceAtLeast(t0 + 1)
        val lo = minOf(60.0, readings.minOf { it.mgdl } - 5)
        val hi = maxOf(160.0, readings.maxOf { it.mgdl } + 5)
        fun x(t: Long) = ((t - t0).toFloat() / (t1 - t0)) * size.width
        fun y(v: Double) = (size.height * (1 - (v - lo) / (hi - lo))).toFloat()
        val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
        for (g in listOf(CgmStats.LOW_MGDL, CgmStats.HIGH_MGDL)) {
            drawLine(guide, Offset(0f, y(g)), Offset(size.width, y(g)), strokeWidth = 1f, pathEffect = dash)
        }
        val path = Path()
        var prev: Reading? = null
        for (r in readings) {
            val gap = prev?.let { r.epochSec - it.epochSec > CgmStats.MAX_GAP_SEC } ?: true
            if (gap) path.moveTo(x(r.epochSec), y(r.mgdl)) else path.lineTo(x(r.epochSec), y(r.mgdl))
            prev = r
        }
        drawPath(path, line, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
        readings.filter { it.mgdl < CgmStats.LOW_MGDL }.forEach {
            drawCircle(low, radius = 2.5.dp.toPx(), center = Offset(x(it.epochSec), y(it.mgdl)))
        }
    }
}
