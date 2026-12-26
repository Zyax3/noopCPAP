package com.noop.ui

import com.noop.data.Meal
import com.noop.ingest.CgmParsers.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class GlucoseDayTest {
    private val from = 1_800_000_000L
    private val to = from + 86_399

    private fun day(readings: List<Reading>, meals: List<Meal>) =
        glucoseDay(LocalDate.of(2027, 1, 15), from, to, readings, meals) { "t" }

    @Test
    fun lateDinnerUsesReadingsAfterMidnightButTheDayDoesNot() {
        val readings = (0..(27 * 60)).map { Reading(from + it * 60L, if (it > 24 * 60) 200.0 else 100.0) }
        val dinner = Meal(from + 23 * 3600L, "Dinner")
        val nightSnack = Meal(from + 25 * 3600L, "Snack")
        val d = day(readings, listOf(dinner, nightSnack))

        assertEquals(100.0, d.summary!!.max, 1e-9)
        assertEquals(listOf("Dinner"), d.meals.map { it.meal.title })
        assertEquals(200.0, d.meals.single().response!!.peak, 1e-9)
        assertEquals(listOf(dinner.epochSec), d.chart.marks)
    }

    @Test
    fun aDayWithoutReadingsStillListsMeals() {
        val d = day(emptyList(), listOf(Meal(from + 3600, "Tea")))
        assertNull(d.summary)
        assertNull(d.latest)
        assertEquals(1, d.meals.size)
        assertNull(d.meals.single().response)
    }

    @Test
    fun nightCardsArePreparedOrEmpty() {
        assertNull(glucoseNight(emptyList(), to))
        assertNull(oxygenNight(emptyList()))
        val night = glucoseNight((0..60).map { Reading(from + it * 60L, 80.0 + it) }, from + 3600)
        assertNotNull(night)
        assertEquals(61, night!!.chart.points.size)
        assertEquals(125.0, night.beforeWake!!, 1e-9)
    }
}
