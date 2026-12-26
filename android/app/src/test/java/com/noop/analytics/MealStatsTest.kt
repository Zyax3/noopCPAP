package com.noop.analytics

import com.noop.data.Meal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class MealStatsTest {
    private val day = LocalDate.of(2026, 1, 2)
    private fun at(hour: Int, plusDays: Long = 0) = day.plusDays(plusDays).atTime(hour, 0).toEpochSecond(ZoneOffset.UTC)

    private val breakfast = Meal(at(8), "Breakfast", carbsG = 60.0, proteinG = 20.0)
    private val dinner = Meal(at(19), "Dinner", carbsG = 80.0)
    private val nextDay = Meal(at(9, 1), "Porridge", carbsG = 50.0)

    @Test
    fun onlyCompleteDaysAndCompleteNutrientsAreSummed() {
        val rows = MealStats.dailyRows(listOf(breakfast, dinner, nextDay), setOf(day, day.plusDays(5)), ZoneOffset.UTC)
        val row = rows.single()   // protein is missing for dinner, the next day isn't complete
        assertEquals("carbs_g", row.key)
        assertEquals("2026-01-02", row.day)
        assertEquals(140.0, row.value, 1e-9)
        assertEquals(MealStats.SOURCE_ID, row.deviceId)
    }

    @Test
    fun eachNutrientKeepsItsOwnKey() {
        val meal = Meal(at(12), "Lunch", carbsG = 1.0, proteinG = 2.0, fatG = 3.0, kcal = 4.0)
        val rows = MealStats.dailyRows(listOf(meal), setOf(day), ZoneOffset.UTC).associate { it.key to it.value }
        assertEquals(mapOf("carbs_g" to 1.0, "protein_g" to 2.0, "fat_g" to 3.0, "calories_in" to 4.0), rows)
        assertNull(MealStats.total(emptyList()))
    }

    @Test
    fun lastMealBeforeANightOrWorkout() {
        val meals = listOf(breakfast, dinner, nextDay)
        assertEquals(dinner, MealStats.lastBefore(meals, at(23)))
        assertEquals(breakfast, MealStats.lastBefore(meals, breakfast.epochSec))
        assertNull(MealStats.lastBefore(meals, at(7)))        // nothing earlier
        assertNull(MealStats.lastBefore(meals, at(23, 1) + 2 * 3600))   // 16 hours back
    }
}
