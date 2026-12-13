package com.noop.analytics

import com.noop.data.MetricSeriesRow
import com.noop.ingest.OximetryParsers.DeviceSummary
import com.noop.ingest.OximetryParsers.Sample
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Overnight oximetry roll-ups (noopCPAP fork, Android-only) for the Checkme O2 Max and similar
 * recorders: time-weighted mean SpO2, the lowest value, time below 90 % / 88 %, oxygen desaturation
 * indices (3 % and 4 %), mean pulse, and valid recording time.
 *
 * The desaturation counter is a plain, documented approximation — not the vendor's or a sleep lab's
 * scorer: the baseline is the mean of the previous [BASELINE_SEC] seconds of non-event samples, an event
 * starts when SpO2 falls at least k points below it, continues while it stays within one point of that
 * threshold, and counts when it lasted at least [MIN_EVENT_SEC]. Viatom files also carry the device's
 * own counts; those are stored next to ours ("spo2_dev_*") so the two can be compared night by night.
 *
 * Nights are keyed like the rest of NOOP's sleep data, by the wake day: a sample belongs to day D when
 * its local time falls between 18:00 on D-1 and 18:00 on D.
 */
object OximetryStats {

    const val SOURCE_ID = "noop-oximetry"

    const val KEY_MEAN = "spo2_mean"
    const val KEY_MIN = "spo2_min"
    const val KEY_T90 = "spo2_t90_min"
    const val KEY_T88 = "spo2_t88_min"
    const val KEY_ODI3 = "spo2_odi3"
    const val KEY_ODI4 = "spo2_odi4"
    const val KEY_HR_MEAN = "spo2_hr_mean"
    const val KEY_HOURS = "spo2_hours"
    const val KEY_DEV_MEAN = "spo2_dev_mean"
    const val KEY_DEV_MIN = "spo2_dev_min"
    const val KEY_DEV_DROPS3 = "spo2_dev_drops3"
    const val KEY_DEV_DROPS4 = "spo2_dev_drops4"
    const val KEY_DEV_T90 = "spo2_dev_t90_min"

    val ALL_KEYS = listOf(
        KEY_MEAN, KEY_MIN, KEY_T90, KEY_T88, KEY_ODI3, KEY_ODI4, KEY_HR_MEAN, KEY_HOURS,
        KEY_DEV_MEAN, KEY_DEV_MIN, KEY_DEV_DROPS3, KEY_DEV_DROPS4, KEY_DEV_T90,
    )

    const val BASELINE_SEC = 120L
    const val MIN_EVENT_SEC = 10L
    /** A gap longer than this between samples is a break (finger out, device off). */
    const val MAX_GAP_SEC = 30L
    /** Less valid data than this in a night produces no daily rows. */
    const val MIN_VALID_SEC = 30 * 60L
    /** The hour that splits one night from the next (local time). */
    private const val NIGHT_SPLIT_HOUR = 18L

    data class Summary(
        val startSec: Long,
        val endSec: Long,
        val validHours: Double,
        val spo2Mean: Double,
        val spo2Min: Int,
        val t90Min: Double,
        val t88Min: Double,
        val events3: Int,
        val events4: Int,
        val odi3: Double,
        val odi4: Double,
        val hrMean: Double?,
    )

    /** The wake-day key ("yyyy-MM-dd") a sample at [epochSec] belongs to. */
    fun nightDay(epochSec: Long, zone: ZoneId): String =
        Instant.ofEpochSecond(epochSec).atZone(zone).plusHours(24 - NIGHT_SPLIT_HOUR).toLocalDate().toString()

    /** Inclusive epoch-second bounds of the night keyed [day]. */
    fun nightBounds(day: String, zone: ZoneId): Pair<Long, Long> {
        val d = java.time.LocalDate.parse(day)
        val from = d.minusDays(1).atTime(NIGHT_SPLIT_HOUR.toInt(), 0).atZone(zone).toEpochSecond()
        val to = d.atTime(NIGHT_SPLIT_HOUR.toInt(), 0).atZone(zone).toEpochSecond() - 1
        return from to to
    }

    /** Seconds each sample stands for: the gap to the next one, or the typical step across breaks. */
    internal fun durations(samples: List<Sample>): LongArray {
        val diffs = samples.zipWithNext { a, b -> b.epochSec - a.epochSec }.filter { it in 1..MAX_GAP_SEC }.sorted()
        val step = diffs.getOrNull(diffs.size / 2) ?: 4L
        return LongArray(samples.size) { i ->
            val next = samples.getOrNull(i + 1)?.epochSec?.minus(samples[i].epochSec)
            if (next != null && next in 1..MAX_GAP_SEC) next else step
        }
    }

    fun summarize(samples: List<Sample>): Summary? {
        val sorted = samples.sortedBy { it.epochSec }
        if (sorted.size < 2) return null
        val dur = durations(sorted)
        var validSec = 0L
        var weighted = 0.0
        var min = Int.MAX_VALUE
        var t90 = 0L
        var t88 = 0L
        var hrSum = 0.0
        var hrSec = 0L
        for ((i, s) in sorted.withIndex()) {
            val d = dur[i]
            s.hr?.let { hrSum += it * d.toDouble(); hrSec += d }
            val v = s.spo2 ?: continue
            validSec += d
            weighted += v * d.toDouble()
            if (v < min) min = v
            if (v < 90) t90 += d
            if (v < 88) t88 += d
        }
        if (validSec < 600) return null
        val hours = validSec / 3600.0
        val e3 = desaturations(sorted, 3)
        val e4 = desaturations(sorted, 4)
        return Summary(
            startSec = sorted.first().epochSec,
            endSec = sorted.last().epochSec,
            validHours = hours,
            spo2Mean = weighted / validSec,
            spo2Min = min,
            t90Min = t90 / 60.0,
            t88Min = t88 / 60.0,
            events3 = e3,
            events4 = e4,
            odi3 = e3 / hours,
            odi4 = e4 / hours,
            hrMean = if (hrSec > 0) hrSum / hrSec else null,
        )
    }

    /** Count desaturations of at least [k] points (see the class comment for the rule). */
    internal fun desaturations(samples: List<Sample>, k: Int): Int {
        val step = samples.zipWithNext { a, b -> b.epochSec - a.epochSec }.filter { it in 1..MAX_GAP_SEC }
            .sorted().let { it.getOrNull(it.size / 2) ?: 4L }
        val window = ArrayDeque<Pair<Long, Int>>()
        var windowSum = 0L
        var count = 0
        var eventStart = -1L
        var eventLast = -1L
        var threshold = 0.0
        var prevTs = Long.MIN_VALUE

        fun closeEvent() {
            if (eventStart >= 0 && eventLast - eventStart + step >= MIN_EVENT_SEC) count++
            eventStart = -1L
        }

        for (s in samples) {
            val v = s.spo2
            if (v == null) continue
            val t = s.epochSec
            if (prevTs != Long.MIN_VALUE && t - prevTs > MAX_GAP_SEC) {
                // A break: close any event and restart the baseline.
                closeEvent()
                window.clear(); windowSum = 0
            }
            prevTs = t
            while (window.isNotEmpty() && window.first().first <= t - BASELINE_SEC) {
                windowSum -= window.removeFirst().second
            }
            if (eventStart >= 0) {
                if (v <= threshold + 1) { eventLast = t; continue }
                closeEvent()
            }
            val baselineReady = window.isNotEmpty() && t - window.first().first >= BASELINE_SEC / 2
            if (baselineReady) {
                val base = windowSum.toDouble() / window.size
                if (v <= base - k) {
                    eventStart = t; eventLast = t; threshold = base - k
                    continue
                }
            }
            window.addLast(t to v); windowSum += v
        }
        closeEvent()
        return count
    }

    /** One point per minute (the minute's lowest valid SpO2) for the night sparkline. */
    fun perMinuteLow(samples: List<Sample>): List<Pair<Long, Int>> =
        samples.filter { it.spo2 != null }
            .groupBy { it.epochSec / 60 }
            .toSortedMap()
            .map { (minute, list) -> minute * 60 to list.minOf { it.spo2!! } }

    /** Daily rows for the night keyed [day]; empty when the night has too little valid data. */
    fun nightRows(day: String, samples: List<Sample>): List<MetricSeriesRow> {
        val s = summarize(samples) ?: return emptyList()
        if (s.validHours * 3600 < MIN_VALID_SEC) return emptyList()
        fun row(key: String, v: Double) = MetricSeriesRow(SOURCE_ID, day, key, v)
        return listOfNotNull(
            row(KEY_MEAN, round1(s.spo2Mean)),
            row(KEY_MIN, s.spo2Min.toDouble()),
            row(KEY_T90, round1(s.t90Min)),
            row(KEY_T88, round1(s.t88Min)),
            row(KEY_ODI3, round1(s.odi3)),
            row(KEY_ODI4, round1(s.odi4)),
            s.hrMean?.let { row(KEY_HR_MEAN, round1(it)) },
            row(KEY_HOURS, round2(s.validHours)),
        )
    }

    /** The vendor's own summary for the night keyed [day], merged over that night's files. */
    fun deviceRows(day: String, parts: List<Pair<DeviceSummary, Long>>): List<MetricSeriesRow> {
        if (parts.isEmpty()) return emptyList()
        val totalSec = parts.sumOf { it.second }.coerceAtLeast(1)
        fun row(key: String, v: Double) = MetricSeriesRow(SOURCE_ID, day, key, v)
        return listOf(
            row(KEY_DEV_MEAN, round1(parts.sumOf { it.first.spo2Avg * it.second.toDouble() } / totalSec)),
            row(KEY_DEV_MIN, parts.minOf { it.first.spo2Min }.toDouble()),
            row(KEY_DEV_DROPS3, parts.sumOf { it.first.drops3 }.toDouble()),
            row(KEY_DEV_DROPS4, parts.sumOf { it.first.drops4 }.toDouble()),
            row(KEY_DEV_T90, round1(parts.sumOf { it.first.under90Sec } / 60.0)),
        )
    }

    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0
    private fun round2(v: Double) = (v * 100).roundToInt() / 100.0
}
