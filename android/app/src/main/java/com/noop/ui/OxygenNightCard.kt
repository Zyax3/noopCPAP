package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.R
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
 * the figure to read. [night] comes prepared from [rememberOxygenNight]; null renders an empty state.
 */
@Composable
internal fun OxygenNightCard(night: OxygenNight?, hadCpap: Boolean = false) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricCyan) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space14)) {
            val summary = night?.summary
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
            if (night == null || summary == null) {
                Text(uiString(R.string.spo2_no_night), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }

            ThresholdSparkline(night.chart, line = Palette.metricCyan)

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
