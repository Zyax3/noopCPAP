package com.noop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class MealLogTest {

    @Test
    fun readsMealsInTimeOrderWithOptionalFields() {
        val meals = MealLog.parse(
            """{"schema":1,"meals":[
              {"time":"2026-01-02T19:00:00+01:00","title":"Dinner","carbs_g":80.5,"details":"Rice","note":" "},
              {"time":"2026-01-02T07:30:00+01:00","title":"Breakfast","carbs_g":60,"protein_g":20,"fat_g":12,"kcal":430}
            ]}""",
        )!!.meals
        assertEquals(listOf("Breakfast", "Dinner"), meals.map { it.title })
        assertEquals(1767335400L, meals[0].epochSec)
        assertEquals(60.0, meals[0].carbsG!!, 0.0)
        assertEquals(430.0, meals[0].kcal!!, 0.0)
        assertEquals("Rice", meals[1].details)
        assertNull(meals[1].proteinG)
        assertNull(meals[1].note)   // blank text counts as missing
    }

    @Test
    fun skipsBrokenEntriesAndRejectsOtherFiles() {
        val meals = MealLog.parse(
            """{"meals":[{"time":"yesterday","title":"x"},{"time":"2026-01-02T07:30:00Z"},7,
              {"time":"2026-01-02T07:30:00Z","title":"Tea","carbs_g":-4}]}""",
        )!!.meals
        assertEquals(listOf("Tea"), meals.map { it.title })
        assertNull(meals[0].carbsG)
        assertNull(MealLog.parse("""{"glucose":[]}"""))
        assertNull(MealLog.parse("""{"meals":[{"time":"2026-01"""))   // half-written
        assertEquals(MealLog.Contents(), MealLog.parse("""{"meals":[]}"""))
        assertEquals(
            setOf(LocalDate.of(2026, 1, 2)),
            MealLog.parse("""{"meals":[],"complete_days":["2026-01-02","soon"]}""")!!.completeDays,
        )
    }
}
