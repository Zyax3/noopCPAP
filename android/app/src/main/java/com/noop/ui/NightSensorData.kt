package com.noop.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.noop.analytics.CgmStats
import com.noop.analytics.MealStats
import com.noop.analytics.OximetryStats
import com.noop.data.CgmStore
import com.noop.data.Meal
import com.noop.data.MealLog
import com.noop.data.OximetryStore
import com.noop.ingest.CgmParsers.Reading
import com.noop.ingest.OximetryParsers.Sample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * What a sensor card of the Sleep tab shows (noopCPAP fork). [available] is whether the sensor has any data
 * at all (the card is hidden otherwise); [night] is the selected night, null when it has none.
 */
internal data class NightSensor<T>(val available: Boolean = false, val night: T? = null)

/** Glucose of one night, ready to draw. */
internal data class GlucoseNight(
    val summary: CgmStats.Summary,
    val beforeWake: Double?,
    val chart: SeriesChart,
    /** The last logged meal before falling asleep. */
    val lastMeal: MealBefore? = null,
)

/** A meal and how long it was before something else (falling asleep, a workout). */
internal data class MealBefore(val meal: Meal, val minutesBefore: Int) {
    companion object {
        fun of(meals: List<Meal>, sec: Long): MealBefore? =
            MealStats.lastBefore(meals, sec)?.let { MealBefore(it, ((sec - it.epochSec) / 60).toInt()) }
    }
}

/** Overnight oximetry of one night, ready to draw. */
internal data class OxygenNight(val summary: OximetryStats.Summary, val chart: SeriesChart)

/** The night's glucose between [onsetSec] and [wakeSec], read and summarised off the main thread. */
@Composable
internal fun rememberGlucoseNight(onsetSec: Long?, wakeSec: Long?): State<NightSensor<GlucoseNight>> {
    val context = LocalContext.current.applicationContext
    return produceState(NightSensor(), onsetSec, wakeSec) {
        value = withContext(Dispatchers.IO) { runCatching { loadGlucoseNight(context, onsetSec, wakeSec) }.getOrDefault(NightSensor()) }
    }
}

/** The oximeter recording of the night keyed [day] (wake day), read and scored off the main thread. */
@Composable
internal fun rememberOxygenNight(day: String?): State<NightSensor<OxygenNight>> {
    val context = LocalContext.current.applicationContext
    return produceState(NightSensor(), day) {
        value = withContext(Dispatchers.IO) { runCatching { loadOxygenNight(context, day) }.getOrDefault(NightSensor()) }
    }
}

private fun loadGlucoseNight(context: Context, onsetSec: Long?, wakeSec: Long?): NightSensor<GlucoseNight> {
    val store = CgmStore.get(context)
    if (store.isEmpty()) return NightSensor()
    if (onsetSec == null || wakeSec == null) return NightSensor(available = true)
    val meals = MealLog.contents(context).meals
    val night = glucoseNight(store.range(onsetSec, wakeSec), wakeSec)?.let { n ->
        n.copy(
            lastMeal = MealBefore.of(meals, onsetSec),
            chart = n.chart.copy(marks = meals.map { it.epochSec }.filter { it in n.chart.fromSec..n.chart.toSec }),
        )
    }
    return NightSensor(available = true, night = night)
}

private fun loadOxygenNight(context: Context, day: String?): NightSensor<OxygenNight> {
    val store = OximetryStore.get(context)
    if (store.isEmpty()) return NightSensor()
    if (day == null) return NightSensor(available = true)
    val (from, to) = OximetryStats.nightBounds(day, ZoneId.systemDefault())
    return NightSensor(available = true, night = oxygenNight(store.range(from, to)))
}

internal fun glucoseNight(readings: List<Reading>, wakeSec: Long): GlucoseNight? {
    val summary = CgmStats.summarize(readings) ?: return null
    return GlucoseNight(
        summary = summary,
        beforeWake = CgmStats.meanBefore(readings, wakeSec),
        chart = SeriesChart(
            points = readings.map { ChartPoint(it.epochSec, it.mgdl) },
            fromSec = readings.first().epochSec,
            toSec = readings.last().epochSec,
            yMin = minOf(60.0, summary.min - 5),
            yMax = maxOf(160.0, summary.max + 5),
            guides = listOf(CgmStats.LOW_MGDL, CgmStats.HIGH_MGDL),
            warnBelow = CgmStats.LOW_MGDL,
            maxGapSec = CgmStats.MAX_GAP_SEC,
        ),
    )
}

internal fun oxygenNight(samples: List<Sample>): OxygenNight? {
    val summary = OximetryStats.summarize(samples) ?: return null
    val minutes = OximetryStats.perMinuteLow(samples)
    return OxygenNight(
        summary = summary,
        chart = SeriesChart(
            points = minutes.map { (t, v) -> ChartPoint(t, v.toDouble()) },
            fromSec = minutes.first().first,
            toSec = minutes.last().first,
            yMin = minOf(85, summary.spo2Min - 1).toDouble(),
            yMax = 100.0,
            guides = listOf(90.0),
            warnBelow = 90.0,
            maxGapSec = 3 * 60,
        ),
    )
}
