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
import com.noop.analytics.OximetryStats
import com.noop.ingest.OximetryParsers.Sample
import java.util.Locale
import kotlin.math.roundToInt

/** Thresholds for the card's colouring. Pure, so they are unit-testable. */
internal enum class OxygenTone { GOOD, WARN, NEUTRAL }

/** ODI (events per hour): under 5 is the usual "normal" cut-off for an overnight oximetry screen. */
internal fun oxygenOdiTone(odi: Double?): OxygenTone = when {
    odi == null -> OxygenTone.NEUTRAL
    odi < 5.0 -> OxygenTone.GOOD
    else -> OxygenTone.WARN
}

/** Minutes below 90 %: anything beyond a few minutes is worth a look. */
internal fun oxygenT90Tone(t90Min: Double?): OxygenTone = when {
    t90Min == null -> OxygenTone.NEUTRAL
    t90Min <= 5.0 -> OxygenTone.GOOD
    else -> OxygenTone.WARN
}

/**
 * noopCPAP fork (Android-only): the night's overnight oximetry (Checkme O2 Max and similar) — a
 * per-minute SpO2 sparkline with the 90 % guide, then mean / lowest / time below 90 % / desaturation
 * index (3 %) and mean pulse, the dips' hypoxic burden, and — only on a night without CPAP data
 * ([hadCpap] false) — Lapat's rough AHI estimate with its caveat; on a CPAP night the machine's own AHI is
 * the figure to read. [samples] are the night's samples; null or empty renders an empty state.
 */
@Composable
internal fun OxygenNightCard(samples: List<Sample>?, hadCpap: Boolean = false) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricCyan) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space14)) {
            val summary = samples?.let { OximetryStats.summarize(it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Overline(uiString(R.string.spo2_overline))
                    Text(uiString(R.string.spo2_section_title), style = NoopType.headline, color = Palette.textPrimary)
                }
                if (summary != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        Overline(uiString(R.string.spo2_mean), color = Palette.textTertiary)
                        Text(
                            String.format(Locale.US, "%.1f %%", summary.spo2Mean),
                            style = NoopType.chartValue,
                            color = Palette.metricCyan,
                        )
                    }
                }
            }
            if (samples.isNullOrEmpty() || summary == null) {
                Text(uiString(R.string.spo2_no_night), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }

            Spo2Sparkline(OximetryStats.perMinuteLow(samples))

            SleepHairline()
            fun toneColor(t: OxygenTone) = when (t) {
                OxygenTone.GOOD -> Palette.textPrimary
                OxygenTone.WARN -> Palette.statusWarning
                OxygenTone.NEUTRAL -> Palette.textPrimary
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                listOf(
                    Triple(uiString(R.string.spo2_lowest), "${summary.spo2Min} %", Palette.textPrimary),
                    Triple(
                        uiString(R.string.spo2_below90),
                        "${summary.t90Min.roundToInt()} min",
                        toneColor(oxygenT90Tone(summary.t90Min)),
                    ),
                    Triple(
                        uiString(R.string.spo2_odi),
                        String.format(Locale.US, "%.1f/h", summary.odi3),
                        toneColor(oxygenOdiTone(summary.odi3)),
                    ),
                    Triple(
                        uiString(R.string.spo2_pulse),
                        summary.hrMean?.let { "${it.roundToInt()}" } ?: "—",
                        Palette.textPrimary,
                    ),
                ).forEach { (label, value, color) ->
                    Column(modifier = Modifier.weight(1f)) {
                        Overline(label, color = Palette.textTertiary)
                        Text(value, style = NoopType.captionNumber, color = color)
                    }
                }
            }
            summary.burden?.let {
                Text(
                    uiString(R.string.spo2_burden_line, String.format(Locale.US, "%.1f %%·min/h", it)),
                    style = NoopType.caption,
                    color = Palette.textSecondary,
                )
            }
            if (!hadCpap) summary.lapatAhi?.let {
                Text(
                    uiString(R.string.spo2_lapat_estimate, String.format(Locale.US, "%.0f", it)),
                    style = NoopType.caption,
                    color = Palette.textSecondary,
                )
            }
            Text(
                uiString(R.string.spo2_recorded_hours, String.format(Locale.US, "%.1f", summary.validHours)),
                style = NoopType.caption,
                color = Palette.textSecondary,
            )
        }
    }
}

@Composable
private fun Spo2Sparkline(points: List<Pair<Long, Int>>) {
    if (points.size < 2) return
    val line = Palette.metricCyan
    val guide = Palette.textTertiary
    val low = Palette.statusWarning
    Canvas(modifier = Modifier.fillMaxWidth().height(72.dp)) {
        val t0 = points.first().first
        val t1 = points.last().first.coerceAtLeast(t0 + 1)
        val lo = minOf(85, points.minOf { it.second } - 1).toDouble()
        val hi = 100.0
        fun x(t: Long) = ((t - t0).toFloat() / (t1 - t0)) * size.width
        fun y(v: Int) = (size.height * (1 - (v - lo) / (hi - lo))).toFloat()
        val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
        drawLine(guide, Offset(0f, y(90)), Offset(size.width, y(90)), strokeWidth = 1f, pathEffect = dash)
        val path = Path()
        var prev: Long? = null
        for ((t, v) in points) {
            val gap = prev?.let { t - it > 3 * 60 } ?: true
            if (gap) path.moveTo(x(t), y(v)) else path.lineTo(x(t), y(v))
            prev = t
        }
        drawPath(path, line, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
        points.filter { it.second < 90 }.forEach { (t, v) ->
            drawCircle(low, radius = 2.5.dp.toPx(), center = Offset(x(t), y(v)))
        }
    }
}
