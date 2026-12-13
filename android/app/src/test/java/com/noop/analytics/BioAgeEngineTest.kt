package com.noop.analytics

import com.noop.analytics.BioAgeEngine.Factor
import com.noop.strength.ExerciseLibrary
import com.noop.strength.WorkoutFile
import com.noop.data.LiftMuscle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

class BioAgeEngineTest {

    private fun onTarget(age: Double = 30.0, sex: String = "male") = BioAgeEngine.Inputs(
        age = age, sex = sex,
        sleepHours = 7.0, consistencyPct = 70.0, steps = 8000.0,
        zone13MinPerWeek = 100.0, zone45MinPerWeek = 10.0, strengthMinPerWeek = 40.0,
        vo2max = BioAgeEngine.vo2Target(age, sex), restingHr = BioAgeEngine.rhrTarget(sex), leanPct = BioAgeEngine.leanTarget(sex),
    )

    @Test
    fun everyHabitOnTarget_isNeutral_exceptSleepsSmallBonus() {
        val r = BioAgeEngine.compute(onTarget())!!
        assertEquals(9, r.contributions.size)
        r.contributions.filter { it.factor != Factor.SLEEP }.forEach { assertEquals(it.factor.name, 0.0, it.lnHazard, 1e-9) }
        // 7–9 h of sleep is a small reduction (−0.03 log-hazard → −0.225 years after the shrink).
        assertEquals(-0.225, r.deltaYears, 1e-9)
    }

    @Test
    fun yearsFollowGompertzTenPercentPerYear_withOverlapShrink() {
        val c = BioAgeEngine.Contribution(Factor.RHR, 70.0, 60.0, ln(1.09))
        assertEquals(ln(1.09) * 0.75 * 10, c.years, 1e-12)
    }

    @Test
    fun activityCurvesFollowLee2022_andMomma2022() {
        val none = BioAgeEngine.contributions(onTarget().copy(zone13MinPerWeek = 0.0, zone45MinPerWeek = 0.0, strengthMinPerWeek = 0.0))
            .associateBy { it.factor }
        // Moderate: 0 min vs the 100-min target spans the interpolated Lee 2022 curve (≈ +0.16).
        assertEquals(0.1596, none[Factor.ZONE13]!!.lnHazard, 0.001)
        // Vigorous: 0 vs 10 min/week (≈ +0.038).
        assertEquals(0.0377, none[Factor.ZONE45]!!.lnHazard, 0.001)
        // Strength: none vs 40 min/week spans ln(1/0.83) from Momma 2022.
        assertEquals(ln(1 / 0.83), none[Factor.STRENGTH]!!.lnHazard, 0.001)

        val lots = BioAgeEngine.contributions(onTarget().copy(zone13MinPerWeek = 600.0, zone45MinPerWeek = 150.0))
            .associateBy { it.factor }
        assertTrue(lots[Factor.ZONE13]!!.lnHazard < -0.2)
        assertTrue(lots[Factor.ZONE45]!!.lnHazard < -0.15)
    }

    @Test
    fun betterHabitsReadYounger_worseOlder() {
        val good = BioAgeEngine.compute(onTarget().copy(steps = 10000.0, zone13MinPerWeek = 300.0, restingHr = 52.0, vo2max = 52.0))!!
        val bad = BioAgeEngine.compute(onTarget().copy(sleepHours = 5.5, consistencyPct = 45.0, steps = 3000.0, restingHr = 75.0))!!
        assertTrue(good.bioAge < 30.0)
        assertTrue(bad.bioAge > 30.0)
    }

    @Test
    fun needsFourFactors() {
        assertNull(BioAgeEngine.compute(BioAgeEngine.Inputs(age = 22.0, sex = "male", sleepHours = 7.5, restingHr = 58.0, steps = 9000.0)))
        assertNotNull(BioAgeEngine.compute(BioAgeEngine.Inputs(age = 22.0, sex = "male", sleepHours = 7.5, restingHr = 58.0, steps = 9000.0, consistencyPct = 70.0)))
    }

    @Test
    fun paceOfAging_onWhoopsScale() {
        assertEquals(1.0, BioAgeEngine.paceOfAging(-1.0, -1.0), 1e-12)
        assertEquals(0.0, BioAgeEngine.paceOfAging(-1.0, -1.5), 1e-12)
        assertEquals(3.0, BioAgeEngine.paceOfAging(0.0, 5.0), 1e-12)
        assertEquals(-1.0, BioAgeEngine.paceOfAging(0.0, -5.0), 1e-12)
    }

    @Test
    fun consistencyFromBedAndWakeTimes() {
        assertEquals(100.0, BioAgeEngine.nightlyConsistency(listOf(720.0, 720.0, 720.0), listOf(480.0, 480.0, 480.0))!!, 1e-9)
        // SD 60 min on both → 100·exp(−60/161.3)
        val c = BioAgeEngine.nightlyConsistency(listOf(660.0, 720.0, 780.0), listOf(420.0, 480.0, 540.0))!!
        assertEquals(100 * kotlin.math.exp(-60 / 161.3), c, 1e-6)
        assertNull(BioAgeEngine.nightlyConsistency(listOf(1.0, 2.0), listOf(1.0, 2.0)))
    }

    // ── Strength Trainer workout file and library ───────────────────────────────────────────

    @Test
    fun workoutFile_parsesClaudesAnswerWithFence_andResolvesTheLibrary() {
        val text = """
            Hier ist dein Workout:
            ```json
            {"noopWorkout": 1, "name": "Oberkörper KH", "note": "Aufwärmen 5 min",
             "exercises": [
               {"name": "Dumbbell Bench Press", "sets": 3, "reps": "8-10", "weightKg": 12.5, "restSec": 90, "rpe": 8},
               {"name": "Klimmzug", "sets": 4, "reps": 6},
               {"name": "Turkish Get-up", "sets": 2, "reps": "3", "primaryMuscle": "abs",
                "instructions": ["Auf den Rücken legen", "Aufstehen"]}
             ]}
            ```
            Viel Spaß!
        """.trimIndent()
        val r = WorkoutFile.parse(text)
        assertEquals(1, r.workouts.size)
        val w = r.workouts[0]
        assertEquals("Oberkörper KH", w.name)
        assertEquals("Aufwärmen 5 min", w.note)
        assertEquals(3, w.items.size)
        val bench = w.items[0]
        assertEquals("Kurzhantel-Bankdrücken", bench.name)           // alias → library name
        assertEquals(8, bench.repsLow); assertEquals(10, bench.repsHigh)
        assertEquals(12.5, bench.weightKg!!, 1e-9)
        assertEquals(LiftMuscle.chest, bench.primary)
        assertEquals("Klimmzug", w.items[1].name)
        assertEquals(6, w.items[1].repsLow)
        val tgu = w.items[2]
        assertEquals("Turkish Get-up", tgu.name)
        assertEquals(LiftMuscle.abs, tgu.primary)
        assertEquals(2, tgu.instructions.size)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun workoutFile_multiplePrograms_andBadInput() {
        val r = WorkoutFile.parse("""{"programs":[{"name":"A","exercises":[{"name":"Plank"}]},{"name":"B","exercises":[{"name":"Goblet Squat","reps":"12–15"}]}]}""")
        assertEquals(listOf("A", "B"), r.workouts.map { it.name })
        assertEquals(12, r.workouts[1].items[0].repsLow)
        assertEquals(15, r.workouts[1].items[0].repsHigh)
        assertTrue(WorkoutFile.parse("kein json hier").workouts.isEmpty())
        assertTrue(WorkoutFile.parse("""{"name":"leer","exercises":[]}""").workouts.isEmpty())
    }

    @Test
    fun library_findIgnoresCaseSpacingAndUmlauts_andIdsAreUnique() {
        assertEquals("db_bench_press", ExerciseLibrary.find("kurzhantel bankdruecken")?.id)
        assertEquals("pull_up", ExerciseLibrary.find("Pull-Up")?.id)
        assertEquals("kb_swing", ExerciseLibrary.find("kb_swing")?.id)
        assertNull(ExerciseLibrary.find("Unbekannte Übung"))
        val ids = ExerciseLibrary.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        ExerciseLibrary.all.forEach { e ->
            assertTrue(e.id, e.steps.size >= 3)
            assertTrue(e.id, e.primary !in e.secondary)
        }
    }
}
