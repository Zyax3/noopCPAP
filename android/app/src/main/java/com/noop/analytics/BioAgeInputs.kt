package com.noop.analytics

import com.noop.data.DailyMetric
import com.noop.data.SleepSession
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Builds [BioAgeEngine.Inputs] for one window of days from what NOOP stores (noopCPAP fork). Pure: the
 * caller loads the rows once, then asks for any window, so the weekly history costs no extra reads.
 */
class BioAgeInputs(
    private val age: Double,
    private val sex: String,
    private val hrMax: Double,
    private val daily: List<DailyMetric>,
    private val sleeps: List<SleepSession>,
    private val workouts: List<WorkoutRow>,
    /** Strength sessions logged in NOOP's Strength Trainer: (startTs, endTs) in epoch seconds. */
    private val liftSessions: List<Pair<Long, Long>>,
    /** WHOOP's own nightly consistency (%) by wake day, when imported. */
    private val importedConsistency: Map<String, Double>,
    /** VO₂max estimates by day. */
    private val vo2ByDay: Map<String, Double>,
    /** Body-fat readings (%) by day, from the Lab Book or Health Connect. */
    private val bodyFatByDay: Map<String, Double>,
    private val zone: ZoneId,
) {

    /** Days with any tracked daily data in the window; below [MIN_TRACKED_DAYS] the activity factors are omitted. */
    fun trackedDays(end: LocalDate, days: Int): Int {
        val from = end.minusDays(days.toLong() - 1).toString(); val to = end.toString()
        return daily.count { it.day in from..to && (it.totalSleepMin != null || it.restingHr != null || it.strain != null) }
    }

    fun inputs(end: LocalDate, days: Int): BioAgeEngine.Inputs {
        val from = end.minusDays(days.toLong() - 1)
        val fromKey = from.toString(); val toKey = end.toString()
        val window = daily.filter { it.day in fromKey..toKey }
        val tracked = trackedDays(end, days)
        // Per-week rates over the days actually tracked, so a window that reaches back before the
        // first synced day is not diluted by weeks with no data at all.
        val weeks = tracked.coerceAtLeast(1) / 7.0

        val sleepH = window.mapNotNull { it.totalSleepMin }.filter { it > 0 }.map { it / 60.0 }
        val rhr = window.mapNotNull { it.restingHr }.map { it.toDouble() }
        val steps = window.mapNotNull { it.steps }.filter { it > 0 }.map { it.toDouble() }

        // Consistency: WHOOP's own nightly value when imported, else computed from onset/wake times.
        val imported = importedConsistency.filterKeys { it in fromKey..toKey }.values
        val consistency = if (imported.size >= MIN_NIGHTS) imported.average() else computedConsistency(from, end)

        val fromSec = from.atStartOfDay(zone).toEpochSecond()
        val toSec = end.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val inWindow = workouts.filter { it.startTs in fromSec until toSec }
        var z13 = 0.0; var z45 = 0.0; var strength = 0.0
        for (w in inWindow) {
            val minutes = ((w.durationS ?: (w.endTs - w.startTs).toDouble()) / 60.0).coerceAtLeast(0.0)
            if (isStrength(w.sport)) strength += minutes
            val pct = com.noop.ingest.WhoopCsvExporter.zonePercents(w.zonesJSON)
            if (pct != null) {
                val scale = if (pct.sum() > 1.5) 100.0 else 1.0   // percents or fractions
                z13 += minutes * (pct[0] + pct[1] + pct[2]) / scale
                z45 += minutes * (pct[3] + pct[4]) / scale
            } else {
                val avg = w.avgHr
                if (avg != null && hrMax > 0) {
                    val frac = avg / hrMax
                    if (frac >= 0.8) z45 += minutes else if (frac >= 0.5) z13 += minutes
                }
            }
        }
        // Strength sessions with no matching workout row (logged without the strap) still count.
        for ((s, e) in liftSessions) {
            if (s !in fromSec until toSec) continue
            val matched = inWindow.any { kotlin.math.abs(it.startTs - s) < 120 && isStrength(it.sport) }
            if (!matched) strength += ((e - s) / 60.0).coerceAtLeast(0.0)
        }
        val activityKnown = tracked >= MIN_TRACKED_DAYS

        val vo2 = vo2ByDay.filterKeys { it <= toKey }.maxByOrNull { it.key }?.value
        val fat = bodyFatByDay.filterKeys { it <= toKey }.maxByOrNull { it.key }?.value

        return BioAgeEngine.Inputs(
            age = age,
            sex = sex,
            sleepHours = sleepH.takeIf { it.size >= MIN_NIGHTS }?.average(),
            consistencyPct = consistency,
            steps = steps.takeIf { it.size >= MIN_NIGHTS }?.average(),
            zone13MinPerWeek = if (activityKnown) z13 / weeks else null,
            zone45MinPerWeek = if (activityKnown) z45 / weeks else null,
            strengthMinPerWeek = if (activityKnown) strength / weeks else null,
            vo2max = vo2,
            restingHr = rhr.takeIf { it.size >= MIN_NIGHTS }?.average(),
            leanPct = fat?.let { 100.0 - it },
        )
    }

    private fun computedConsistency(from: LocalDate, end: LocalDate): Double? {
        // Main sleep per wake day (the longest), oldest first; three nights back from each night.
        val mains = sleeps.groupBy { Instant.ofEpochSecond(it.endTs).atZone(zone).toLocalDate() }
            .mapValues { (_, list) -> list.maxByOrNull { it.endTs - (it.startTsAdjusted ?: it.startTs) }!! }
            .toSortedMap()
        val keys = mains.keys.toList()
        val vals = ArrayList<Double>()
        for ((idx, day) in keys.withIndex()) {
            if (day < from || day > end || idx < 2) continue
            val trio = keys.subList(idx - 2, idx + 1).map { mains[it]!! }
            val onsets = trio.map { s ->
                val t = Instant.ofEpochSecond(s.startTsAdjusted ?: s.startTs).atZone(zone)
                ((t.hour * 60 + t.minute - 12 * 60 + 1440) % 1440).toDouble()   // minutes after noon
            }
            val wakes = trio.map { s ->
                val t = Instant.ofEpochSecond(s.endTs).atZone(zone)
                (t.hour * 60 + t.minute).toDouble()
            }
            BioAgeEngine.nightlyConsistency(onsets, wakes)?.let { vals += it }
        }
        return vals.takeIf { it.size >= MIN_NIGHTS }?.average()
    }

    companion object {
        const val MIN_NIGHTS = 5
        const val MIN_TRACKED_DAYS = 7

        private val STRENGTH_WORDS = listOf(
            "strength", "weight", "lift", "functional", "calisthen", "bodybuild", "powerlift", "crossfit",
            "kettlebell", "kraft", "hantel",
        )

        fun isStrength(sport: String): Boolean = sport.lowercase().let { s -> STRENGTH_WORDS.any { s.contains(it) } }
    }
}
