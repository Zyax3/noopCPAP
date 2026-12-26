package com.noop.analytics

import com.noop.ingest.CgmParsers.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MealResponseTest {
    private val meal = 1_800_000_000L

    /** One reading a minute from 30 minutes before the meal: 90, up to 160 at +40 min, down to 75 at +100, then 95. */
    private fun curve(untilMin: Int) = (-30..untilMin).map { m ->
        val v = when {
            m <= 0 -> 90.0
            m <= 40 -> 90 + 70 * m / 40.0
            m <= 100 -> 160 - 85 * (m - 40) / 60.0
            else -> 95.0
        }
        Reading(meal + m * 60L, v)
    }

    @Test
    fun describesAFullResponse() {
        val r = MealResponse.of(meal, curve(240))!!
        assertEquals(91.1667, r.before!!, 0.001)   // -5…+3 min, so the first rise counts in
        assertEquals(160.0, r.peak, 1e-9)
        assertEquals(40, r.minutesToPeak)
        assertEquals(75.0, r.lowAfter, 1e-9)
        assertEquals(95.0, r.after2h!!, 1e-9)
        assertFalse(r.secondMealWithin2h)
    }

    @Test
    fun stopsAtTheNextMeal() {
        val r = MealResponse.of(meal, curve(240), nextMealSec = meal + 60 * 60)!!
        assertEquals(160.0, r.peak, 1e-9)
        assertTrue(r.lowAfter > 130)            // the 75 belongs to the next meal's window
        assertTrue(r.secondMealWithin2h)
    }

    @Test
    fun needsEnoughReadings() {
        assertNull(MealResponse.of(meal, curve(20)))
        assertNull(MealResponse.of(meal, emptyList()))
        assertNull(MealResponse.of(meal, curve(60))!!.after2h)
    }
}
