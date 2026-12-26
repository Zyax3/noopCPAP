package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.R
import kotlin.math.roundToInt

/**
 * noopCPAP fork (Android-only): glucose during the selected night's sleep window — a sparkline with the
 * 70 and 140 mg/dL guides, the window's mean / range / time in range / variability, and the mean of the
 * half hour before waking, and how long before falling asleep the last logged meal was. [night] comes prepared from [rememberGlucoseNight]; null renders an empty state.
 */
@Composable
internal fun CgmNightCard(night: GlucoseNight?) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.metricPurple) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space14)) {
            val summary = night?.summary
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
            if (night == null || summary == null) {
                Text(uiString(R.string.cgm_no_night), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }

            ThresholdSparkline(night.chart, line = Palette.metricPurple, mark = Palette.metricAmber)

            SleepHairline()
            FigureRow(
                uiString(R.string.cgm_range) to "${summary.min.roundToInt()}–${summary.max.roundToInt()}",
                uiString(R.string.cgm_in_range) to "${summary.tirPct.roundToInt()} %",
                uiString(R.string.cgm_variability) to "${summary.cvPct.roundToInt()} %",
                uiString(R.string.cgm_before_waking) to (night.beforeWake?.let { "${it.roundToInt()}" } ?: "—"),
            )
            night.lastMeal?.let {
                Text(
                    uiString(R.string.cgm_last_meal, durationText(it.minutesBefore.toDouble()), it.meal.title),
                    style = NoopType.caption,
                    color = Palette.textSecondary,
                )
            }
            if (summary.belowPct > 0.0) {
                Text(uiString(R.string.cgm_low_hint), style = NoopType.caption, color = Palette.statusWarning)
            }
        }
    }
}
