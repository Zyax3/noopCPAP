package com.noop.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.noop.R
import com.noop.analytics.CgmStats
import com.noop.data.CgmStore
import com.noop.data.MealLog
import com.noop.ingest.CgmParsers.Reading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Glucose around one workout: the figures cover the workout itself, the chart also what surrounds it. */
internal data class WorkoutGlucose(
    val atStart: Double?,
    val low: Double,
    val high: Double,
    val atEnd: Double?,
    val chart: SeriesChart,
    val lastMeal: MealBefore? = null,
)

private const val BEFORE_SEC = 30 * 60L
private const val AFTER_SEC = 60 * 60L
/** A reading further from the start or end than this doesn't stand for it. */
private const val NEAREST_SEC = 10 * 60L

internal fun workoutGlucose(startSec: Long, endSec: Long, readings: List<Reading>): WorkoutGlucose? {
    val shown = readings.filter { it.epochSec in (startSec - BEFORE_SEC)..(endSec + AFTER_SEC) }
    val during = shown.filter { it.epochSec in startSec..endSec }
    if (during.size < 2) return null
    fun near(sec: Long) = shown.minBy { abs(it.epochSec - sec) }.takeIf { abs(it.epochSec - sec) <= NEAREST_SEC }?.mgdl
    val atStart = near(startSec)
    val atEnd = near(endSec)
    // The readings that stand for start and end can lie just outside the workout. They count for the
    // extremes too, or the start could read higher than the highest value next to it.
    val all = during.map { it.mgdl } + listOfNotNull(atStart, atEnd)
    return WorkoutGlucose(
        atStart = atStart,
        low = all.min(),
        high = all.max(),
        atEnd = atEnd,
        chart = SeriesChart(
            points = shown.map { ChartPoint(it.epochSec, it.mgdl) },
            fromSec = startSec - BEFORE_SEC,
            toSec = endSec + AFTER_SEC,
            yMin = minOf(60.0, shown.minOf { it.mgdl } - 5),
            yMax = maxOf(160.0, shown.maxOf { it.mgdl } + 5),
            guides = listOf(CgmStats.LOW_MGDL, CgmStats.HIGH_MGDL),
            warnBelow = CgmStats.LOW_MGDL,
            maxGapSec = CgmStats.MAX_GAP_SEC,
            bands = listOf(SeriesBand(startSec, endSec)),
        ),
    )
}

private fun loadWorkoutGlucose(context: Context, startSec: Long, endSec: Long): WorkoutGlucose? {
    val glucose = workoutGlucose(startSec, endSec, CgmStore.get(context).range(startSec - BEFORE_SEC, endSec + AFTER_SEC)) ?: return null
    val meals = MealLog.contents(context).meals
    return glucose.copy(
        lastMeal = MealBefore.of(meals, startSec),
        chart = glucose.chart.copy(marks = meals.map { it.epochSec }.filter { it in glucose.chart.fromSec..glucose.chart.toSec }),
    )
}

/** Workout detail section (noopCPAP fork): glucose around the session and the last meal before it. Hidden without CGM data. */
@Composable
internal fun WorkoutGlucoseSection(startSec: Long, endSec: Long) {
    val context = LocalContext.current.applicationContext
    val glucose by produceState<WorkoutGlucose?>(null, startSec, endSec) {
        value = withContext(Dispatchers.IO) { runCatching { loadWorkoutGlucose(context, startSec, endSec) }.getOrNull() }
    }
    val g = glucose ?: return
    Column(verticalArrangement = Arrangement.spacedBy(Metrics.space12)) {
        SleepHairline()
        Overline(uiString(R.string.workout_glucose_title))
        ThresholdSparkline(g.chart, line = Palette.metricPurple, mark = Palette.metricAmber)
        FigureRow(
            uiString(R.string.workout_glucose_start) to (g.atStart?.let { "${it.roundToInt()}" } ?: "—"),
            uiString(R.string.workout_glucose_low) to "${g.low.roundToInt()}",
            uiString(R.string.workout_glucose_high) to "${g.high.roundToInt()}",
            uiString(R.string.workout_glucose_end) to (g.atEnd?.let { "${it.roundToInt()}" } ?: "—"),
        )
        g.lastMeal?.let {
            Text(
                uiString(R.string.workout_last_meal, durationText(it.minutesBefore.toDouble()), it.meal.title),
                style = NoopType.caption,
                color = Palette.textSecondary,
            )
        }
        Text(uiString(R.string.workout_glucose_note), style = NoopType.footnote, color = Palette.textTertiary)
    }
}
