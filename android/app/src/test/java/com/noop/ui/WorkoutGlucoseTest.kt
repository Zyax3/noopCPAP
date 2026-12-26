package com.noop.ui

import com.noop.data.Meal
import com.noop.ingest.CgmParsers.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkoutGlucoseTest {
    private val start = 1_800_000_000L
    private val end = start + 40 * 60

    @Test
    fun figuresCoverTheWorkoutAndTheChartItsSurroundings() {
        // Falls by 1 mg/dl a minute from 150 half an hour before the start until an hour after the end.
        val readings = (-30..100).map { Reading(start + it * 60L, 120.0 - it) }
        val g = workoutGlucose(start, end, readings)!!
        assertEquals(120.0, g.atStart!!, 1e-9)
        assertEquals(80.0, g.atEnd!!, 1e-9)
        assertEquals(80.0, g.low, 1e-9)
        assertEquals(120.0, g.high, 1e-9)
        assertEquals(131, g.chart.points.size)
        assertEquals(listOf(SeriesBand(start, end)), g.chart.bands)
    }

    @Test
    fun missingEdgesStayEmptyAndNoDataMeansNoSection() {
        val middle = listOf(Reading(start + 15 * 60, 100.0), Reading(start + 20 * 60, 95.0))
        val g = workoutGlucose(start, end, middle)!!
        assertNull(g.atStart)
        assertNull(g.atEnd)
        assertNull(workoutGlucose(start, end, listOf(Reading(start - 60, 100.0), Reading(end + 60, 100.0))))
    }

    @Test
    fun startIsNeverAboveTheHighest() {
        val g = workoutGlucose(start, end, listOf(Reading(start - 20, 108.0), Reading(start + 100, 106.0), Reading(end - 60, 93.0)))!!
        assertEquals(108.0, g.atStart!!, 1e-9)
        assertEquals(108.0, g.high, 1e-9)
    }

    @Test
    fun mealBeforeCountsMinutes() {
        assertEquals(90, MealBefore.of(listOf(Meal(start - 90 * 60, "Lunch")), start)!!.minutesBefore)
        assertNull(MealBefore.of(emptyList(), start))
    }
}
