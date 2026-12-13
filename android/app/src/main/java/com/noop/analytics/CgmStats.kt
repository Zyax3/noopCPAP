package com.noop.analytics

import com.noop.data.MetricSeriesRow
import com.noop.ingest.CgmParsers.Reading
import java.time.Instant
import java.time.ZoneId
import kotlin.math.sqrt

/**
 * Glucose summary statistics (noopCPAP fork, Android-only). Pure: no Android, no storage.
 *
 * Time-weighting: CGM readings arrive every 1–15 min, and an import can mix a 1-min live stream with
 * 15-min historic values. Each reading is therefore weighted by the gap to the next one (capped at
 * [MAX_GAP_SEC], so a sensor gap never inflates one value), which makes "time in range" a true share
 * of covered time rather than a share of readings.
 */
object CgmStats {

    /** metricSeries source id for the daily CGM roll-ups. */
    const val SOURCE_ID = "noop-cgm"

    const val KEY_MEAN = "cgm_mean"
    const val KEY_MIN = "cgm_min"
    const val KEY_MAX = "cgm_max"
    const val KEY_CV = "cgm_cv_pct"
    const val KEY_TIR = "cgm_tir_70_140_pct"
    const val KEY_LOW = "cgm_below70_pct"
    const val KEY_HOURS = "cgm_hours"

    /** Readings further apart than this are treated as a gap. */
    const val MAX_GAP_SEC = 20L * 60
    const val LOW_MGDL = 70.0
    const val HIGH_MGDL = 140.0

    data class Summary(
        val mean: Double,
        val min: Double,
        val max: Double,
        /** Coefficient of variation, % (SD / mean × 100). */
        val cvPct: Double,
        /** Share of covered time within 70–140 mg/dL, %. */
        val tirPct: Double,
        /** Share of covered time below 70 mg/dL, %. */
        val belowPct: Double,
        /** Covered time, hours. */
        val hours: Double,
        val count: Int,
    )

    /** Summary over [readings] (any order). Null when nothing is covered. */
    fun summarize(readings: List<Reading>): Summary? {
        val r = readings.sortedBy { it.epochSec }
        if (r.isEmpty()) return null
        val w = DoubleArray(r.size) { i ->
            val next = r.getOrNull(i + 1)?.epochSec
            val gap = if (next == null) 5L * 60 else (next - r[i].epochSec)
            gap.coerceIn(60L, MAX_GAP_SEC).toDouble()
        }
        val total = w.sum()
        if (total <= 0.0) return null
        val mean = r.indices.sumOf { r[it].mgdl * w[it] } / total
        val variance = r.indices.sumOf { (r[it].mgdl - mean).let { d -> d * d } * w[it] } / total
        val inRange = r.indices.filter { r[it].mgdl in LOW_MGDL..HIGH_MGDL }.sumOf { w[it] }
        val below = r.indices.filter { r[it].mgdl < LOW_MGDL }.sumOf { w[it] }
        return Summary(
            mean = mean,
            min = r.minOf { it.mgdl },
            max = r.maxOf { it.mgdl },
            cvPct = if (mean > 0) sqrt(variance) / mean * 100.0 else 0.0,
            tirPct = inRange / total * 100.0,
            belowPct = below / total * 100.0,
            hours = total / 3600.0,
            count = r.size,
        )
    }

    /** Mean of the readings in the [windowSec] before [endSec] (e.g. the half hour before waking). */
    fun meanBefore(readings: List<Reading>, endSec: Long, windowSec: Long = 30L * 60): Double? {
        val w = readings.filter { it.epochSec in (endSec - windowSec)..endSec }
        return if (w.isEmpty()) null else w.sumOf { it.mgdl } / w.size
    }

    /** Daily roll-ups by LOCAL calendar day, as metricSeries rows under [SOURCE_ID]. Days with < 4 h are skipped. */
    fun dailyRows(readings: List<Reading>, zone: ZoneId): List<MetricSeriesRow> =
        readings.groupBy { Instant.ofEpochSecond(it.epochSec).atZone(zone).toLocalDate().toString() }
            .flatMap { (day, rs) ->
                val s = summarize(rs) ?: return@flatMap emptyList()
                if (s.hours < 4.0) return@flatMap emptyList()
                listOf(
                    KEY_MEAN to s.mean, KEY_MIN to s.min, KEY_MAX to s.max, KEY_CV to s.cvPct,
                    KEY_TIR to s.tirPct, KEY_LOW to s.belowPct, KEY_HOURS to s.hours,
                ).map { (k, v) -> MetricSeriesRow(deviceId = SOURCE_ID, day = day, key = k, value = v) }
            }
}
