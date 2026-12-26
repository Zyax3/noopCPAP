package com.noop.analytics

import com.noop.ingest.CgmParsers.Reading

/**
 * How glucose moved after one meal (noopCPAP fork, Android-only). Descriptive figures from raw CGM readings,
 * no diagnosis:
 *  - [before]: mean from 5 minutes before to 3 minutes after the first bite.
 *  - [peak] / [minutesToPeak]: highest reading up to 3 hours after the meal, or up to the next one.
 *  - [lowAfter]: lowest reading between the peak and that end.
 *  - [after2h]: mean of the 6 minutes around two hours. [secondMealWithin2h] says when something eaten
 *    in between makes it hard to read.
 */
data class MealResponse(
    val before: Double?,
    val peak: Double,
    val minutesToPeak: Int,
    val lowAfter: Double,
    val after2h: Double?,
    val secondMealWithin2h: Boolean,
) {
    val rise: Double? get() = before?.let { peak - it }

    companion object {
        private const val WINDOW_SEC = 3 * 3600L
        private const val TWO_HOURS = 2 * 3600L
        /** Less data than this after the meal says nothing about a peak. */
        private const val MIN_COVERED_SEC = 45 * 60L

        /** [readings] oldest first; [nextMealSec] the next logged meal, if any. Null without enough data. */
        fun of(mealSec: Long, readings: List<Reading>, nextMealSec: Long? = null): MealResponse? {
            val end = minOf(mealSec + WINDOW_SEC, nextMealSec ?: Long.MAX_VALUE)
            val window = readings.filter { it.epochSec in mealSec until end }
            if (window.isEmpty() || window.last().epochSec - mealSec < minOf(MIN_COVERED_SEC, end - mealSec - 60)) return null
            val peak = window.maxBy { it.mgdl }
            return MealResponse(
                before = mean(readings, mealSec - 300, mealSec + 180),
                peak = peak.mgdl,
                minutesToPeak = ((peak.epochSec - mealSec) / 60).toInt(),
                lowAfter = window.filter { it.epochSec >= peak.epochSec }.minOf { it.mgdl },
                after2h = mean(readings, mealSec + TWO_HOURS - 180, mealSec + TWO_HOURS + 180),
                secondMealWithin2h = nextMealSec != null && nextMealSec < mealSec + TWO_HOURS,
            )
        }

        private fun mean(readings: List<Reading>, fromSec: Long, toSec: Long): Double? =
            readings.filter { it.epochSec in fromSec..toSec }.takeIf { it.isNotEmpty() }?.let { r -> r.sumOf { it.mgdl } / r.size }
    }
}
