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
import com.noop.data.WhoopRepository
import com.noop.ingest.CpapParsers
import java.util.Locale

/**
 * noopCPAP fork (Android-only): loads every imported CPAP value, grouped as wake day → (key → value).
 * One full-range read per key; the CPAP history is a few hundred rows at most.
 */
internal suspend fun loadCpapByDay(repo: WhoopRepository): Map<String, Map<String, Double>> {
    val out = HashMap<String, HashMap<String, Double>>()
    for (key in CpapParsers.ALL_KEYS) {
        for (row in repo.metricSeries(CpapParsers.SOURCE_ID, key, "0000-00-00", "9999-99-99")) {
            out.getOrPut(row.day) { HashMap() }[key] = row.value
        }
    }
    return out
}

/** Tone of a CPAP value against its usual therapy target. Pure, so the thresholds are unit-testable. */
internal enum class CpapTone { GOOD, WARN, NEUTRAL }

internal fun cpapAhiTone(ahi: Double?): CpapTone = when {
    ahi == null -> CpapTone.NEUTRAL
    ahi < 5.0 -> CpapTone.GOOD
    else -> CpapTone.WARN
}

internal fun cpapLeakTone(leak95Lpm: Double?): CpapTone = when {
    leak95Lpm == null -> CpapTone.NEUTRAL
    leak95Lpm > CpapParsers.LEAK_THRESHOLD_LPM -> CpapTone.WARN
    else -> CpapTone.GOOD
}

/**
 * The Sleep tab's CPAP card for the selected night: AHI headline, usage, central / obstructive /
 * hypopnea indices, leak and pressure, with a one-line hint when AHI or leak is out of range.
 * [values] is the night's key → value map from [loadCpapByDay]; null renders an honest empty state.
 */
@Composable
internal fun CpapNightCard(values: Map<String, Double>?) {
    NoopCard(padding = Metrics.cardPadding, tint = Palette.restColor) {
        Column(verticalArrangement = Arrangement.spacedBy(Metrics.space14)) {
            val ahi = values?.get(CpapParsers.KEY_AHI)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Overline(uiString(R.string.cpap_overline))
                    Text(uiString(R.string.cpap_section_title), style = NoopType.headline, color = Palette.textPrimary)
                }
                if (ahi != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        Overline("AHI", color = Palette.textTertiary)
                        Text(
                            String.format(Locale.US, "%.1f", ahi),
                            style = NoopType.chartValue,
                            color = toneColor(cpapAhiTone(ahi)),
                        )
                    }
                }
            }

            if (values == null) {
                Text(uiString(R.string.cpap_no_night), style = NoopType.caption, color = Palette.textSecondary)
                return@Column
            }

            fun perHour(key: String): String =
                values[key]?.let { uiString(R.string.cpap_per_hour, String.format(Locale.US, "%.1f", it)) } ?: "—"

            SleepHairline()
            CpapStatRow(
                listOf(
                    Triple(uiString(R.string.cpap_usage), values[CpapParsers.KEY_USAGE_H]?.let { durationText(it * 60.0) } ?: "—", CpapTone.NEUTRAL),
                    Triple(uiString(R.string.cpap_central), perHour(CpapParsers.KEY_CAI), CpapTone.NEUTRAL),
                    Triple(uiString(R.string.cpap_obstructive), perHour(CpapParsers.KEY_OAI), CpapTone.NEUTRAL),
                ),
            )
            val leak = values[CpapParsers.KEY_LEAK95]
            val pressure = values[CpapParsers.KEY_PRESS_MED]
            CpapStatRow(
                listOf(
                    Triple(uiString(R.string.cpap_hypopneas), perHour(CpapParsers.KEY_HI), CpapTone.NEUTRAL),
                    Triple(uiString(R.string.cpap_leak95), leak?.let { String.format(Locale.US, "%.0f L/min", it) } ?: "—", cpapLeakTone(leak)),
                    Triple(uiString(R.string.cpap_pressure), pressure?.let { String.format(Locale.US, "%.1f cmH₂O", it) } ?: "—", CpapTone.NEUTRAL),
                ),
            )

            val hints = listOfNotNull(
                if (cpapAhiTone(ahi) == CpapTone.WARN) uiString(R.string.cpap_ahi_high) else null,
                if (cpapLeakTone(leak) == CpapTone.WARN) uiString(R.string.cpap_leak_warning) else null,
            )
            hints.forEach { Text(it, style = NoopType.caption, color = Palette.statusWarning) }
        }
    }
}

@Composable
private fun CpapStatRow(cells: List<Triple<String, String, CpapTone>>) {
    Row(modifier = Modifier.fillMaxWidth()) {
        cells.forEach { (label, value, tone) ->
            Column(modifier = Modifier.weight(1f)) {
                Overline(label, color = Palette.textTertiary)
                Text(value, style = NoopType.captionNumber, color = toneColor(tone))
            }
        }
    }
}

@Composable
private fun toneColor(tone: CpapTone) = when (tone) {
    CpapTone.GOOD -> Palette.statusPositive
    CpapTone.WARN -> Palette.statusWarning
    CpapTone.NEUTRAL -> Palette.textPrimary
}
