package com.noop.analytics

import com.noop.data.Meal
import com.noop.data.MetricSeriesRow
import com.noop.ingest.NutritionCsvImporter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Sums and look-ups over the meal log (noopCPAP fork, Android-only). Pure: no Android, no storage. */
object MealStats {

    /** metricSeries source id for the daily sums. Its own id, so a nutrition CSV import stays untouched. */
    const val SOURCE_ID = "noop-meals"

    /** The nutrition keys of the CSV importer: Explore and Compare already know their names and units. */
    val KEYS = listOf(
        NutritionCsvImporter.KEY_CALORIES_IN,
        NutritionCsvImporter.KEY_PROTEIN_G,
        NutritionCsvImporter.KEY_CARBS_G,
        NutritionCsvImporter.KEY_FAT_G,
    )

    /** The last meal says little about a night or a workout once it is this long ago. */
    private const val LOOK_BACK_SEC = 14 * 3600L

    /** What [meals] add up to. A nutrient missing from any of them is left out: its sum would be too low. */
    fun total(meals: List<Meal>): Meal? {
        if (meals.isEmpty()) return null
        fun sum(of: (Meal) -> Double?): Double? = meals.map(of).takeIf { null !in it }?.sumOf { it!! }
        return Meal(
            epochSec = meals.first().epochSec,
            title = "",
            carbsG = sum { it.carbsG },
            proteinG = sum { it.proteinG },
            fatG = sum { it.fatG },
            kcal = sum { it.kcal },
        )
    }

    /** Daily sums as metricSeries rows. Only [completeDays]: half a day's meals would read as a diet. */
    fun dailyRows(meals: List<Meal>, completeDays: Set<LocalDate>, zone: ZoneId): List<MetricSeriesRow> =
        meals.groupBy { Instant.ofEpochSecond(it.epochSec).atZone(zone).toLocalDate() }
            .filterKeys { it in completeDays }
            .flatMap { (day, ofDay) ->
                val t = total(ofDay) ?: return@flatMap emptyList()
                KEYS.zip(listOf(t.kcal, t.proteinG, t.carbsG, t.fatG)).mapNotNull { (key, value) ->
                    value?.let { MetricSeriesRow(deviceId = SOURCE_ID, day = day.toString(), key = key, value = it) }
                }
            }

    /** The last meal at or before [sec], unless it is more than 14 hours back. [meals] oldest first. */
    fun lastBefore(meals: List<Meal>, sec: Long): Meal? =
        meals.lastOrNull { it.epochSec <= sec }?.takeIf { sec - it.epochSec <= LOOK_BACK_SEC }
}
