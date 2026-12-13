package com.noop.analytics

import kotlin.math.exp
import kotlin.math.ln

/**
 * Biological age (noopCPAP fork, Android-only) — a WHOOP-Age-style wellness estimate from nine habits:
 * sleep duration, sleep consistency, daily steps, weekly minutes in HR zones 1-3 and 4-5, weekly strength
 * time, VO₂max, resting heart rate and lean body mass.
 *
 * FRAMEWORK, as WHOOP's Healthspan white paper (2025) describes it: each habit maps to an all-cause
 * mortality hazard ratio against a health-optimised target (meeting the target is neutral, beating it
 * subtracts years, missing it adds years); the log-hazards are summed with an overlap correction because
 * the habits are correlated; and a log-hazard converts to years through Gompertz' law with risk rising
 * about 10 % per year of age (years = ln HR / 0.1). Biological age uses a 6-month window; Pace of Aging
 * compares the last 30 days with that, projected over 6 months, on a −1x…3x scale.
 *
 * WHOOP's own weights are proprietary. The per-factor curves here come from published studies:
 *  - Moderate (zone 1-3) and vigorous (zone 4-5) minutes per week: Lee DH et al., Circulation 2022
 *    (NHS + HPFS, 116,221 adults), the hazard ratios with moderate and vigorous activity mutually adjusted.
 *  - Strength time: Momma H et al., Br J Sports Med 2022 (meta-analysis): J-shaped, lowest risk RR 0.83 at
 *    about 40 min/week, no further gain beyond; the curve here plateaus instead of modelling the J.
 *  - Body composition: WHOOP's figure of ~11 % higher mortality per 10 % more body fat, consistent with
 *    Lee DH et al., BMJ 2018 (fat mass HR 1.22 per SD above ~21 kg in men).
 *  - Resting HR 9 % per 10 bpm, VO₂max 13 % per MET, sleep < 7 h 12 % (meta-analyses as cited by WHOOP);
 *    steps keep NOOP's existing Vitality coefficient (0.064 per 1,000 steps).
 * The overlap correction is NOOP's existing constant shrink (0.75), not WHOOP's fitted SEM adjustment.
 *
 * A wellness estimate, never a clinical age. Pure: inputs in, numbers out.
 */
object BioAgeEngine {

    /** Years per unit of log-hazard: Gompertz with ~10 %/year risk growth (WHOOP white paper). */
    const val YEARS_PER_LN_HAZARD = 10.0
    const val OVERLAP_SHRINK = 0.75
    const val MIN_FACTORS = 4
    const val LONG_WINDOW_DAYS = 182
    const val SHORT_WINDOW_DAYS = 30
    const val MIN_AGE = 18.0
    const val MAX_AGE = 100.0

    data class Inputs(
        val age: Double,
        val sex: String,
        val sleepHours: Double? = null,
        val consistencyPct: Double? = null,
        val steps: Double? = null,
        val zone13MinPerWeek: Double? = null,
        val zone45MinPerWeek: Double? = null,
        val strengthMinPerWeek: Double? = null,
        val vo2max: Double? = null,
        val restingHr: Double? = null,
        val leanPct: Double? = null,
    )

    enum class Factor { SLEEP, CONSISTENCY, STEPS, ZONE13, ZONE45, STRENGTH, VO2MAX, RHR, LEAN }

    /** One habit: its current value, the neutral target, and its signed log-hazard (positive = ages). */
    data class Contribution(val factor: Factor, val value: Double, val target: Double, val lnHazard: Double) {
        /** Years this habit adds (+) or subtracts (−), after the overlap correction. */
        val years: Double get() = lnHazard * OVERLAP_SHRINK * YEARS_PER_LN_HAZARD
    }

    data class Result(
        val age: Double,
        val bioAge: Double,
        val deltaYears: Double,
        val contributions: List<Contribution>,
    )

    private fun isFemale(sex: String) = sex.equals("female", ignoreCase = true)

    // ── Targets ──────────────────────────────────────────────────────────────────────────────

    fun stepsTarget(age: Double) = if (age >= 60) 5600.0 else 8000.0
    fun rhrTarget(sex: String) = if (isFemale(sex)) 64.0 else 60.0
    /** WHOOP's example targets (30-year-old: men > 44, women > 38 ml/kg/min), declining ~0.35/yr with age. */
    fun vo2Target(age: Double, sex: String) = (if (isFemale(sex)) 38.0 else 44.0) - 0.35 * (age - 30.0)
    fun leanTarget(sex: String) = if (isFemale(sex)) 67.0 else 80.0
    const val SLEEP_TARGET_H = 7.0
    const val CONSISTENCY_TARGET = 70.0
    const val ZONE13_TARGET = 100.0
    const val ZONE45_TARGET = 10.0
    const val STRENGTH_TARGET = 40.0

    // ── Dose-response curves ─────────────────────────────────────────────────────────────────

    /** Lee 2022, moderate activity (mutually adjusted HRs at category midpoints, reference 0–19 min). */
    private val MODERATE = listOf(
        10.0 to 0.0, 47.0 to ln(0.91), 112.0 to ln(0.84), 187.0 to ln(0.80), 262.0 to ln(0.79),
        337.0 to ln(0.74), 412.0 to ln(0.74), 525.0 to ln(0.69), 700.0 to ln(0.68),
    )

    /** Lee 2022, vigorous activity (mutually adjusted HRs at category midpoints, reference 0 min). */
    private val VIGOROUS = listOf(
        0.0 to 0.0, 37.0 to ln(0.87), 112.0 to ln(0.81), 187.0 to ln(0.79), 262.0 to ln(0.77),
        337.0 to ln(0.78), 412.0 to ln(0.73), 525.0 to ln(0.76), 700.0 to ln(0.74),
    )

    /** Momma 2022: none → ~40 min/week spans ln(1/0.83); a plateau after, easing to a smaller gain past 2 h. */
    private val STRENGTH = listOf(0.0 to 0.10, 40.0 to -0.086, 120.0 to -0.086, 180.0 to -0.04)

    internal fun interpolate(points: List<Pair<Double, Double>>, x: Double): Double {
        if (x <= points.first().first) return points.first().second
        if (x >= points.last().first) return points.last().second
        for (i in 1 until points.size) {
            val (x1, y1) = points[i]
            if (x <= x1) {
                val (x0, y0) = points[i - 1]
                return y0 + (y1 - y0) * (x - x0) / (x1 - x0)
            }
        }
        return points.last().second
    }

    fun contributions(i: Inputs): List<Contribution> {
        val out = ArrayList<Contribution>()
        i.sleepHours?.let { h ->
            val ln = when {
                h < SLEEP_TARGET_H -> (SLEEP_TARGET_H - h).coerceAtMost(3.0) * ln(1.12)
                h <= 9.0 -> -0.03
                else -> 0.0
            }
            out += Contribution(Factor.SLEEP, h, SLEEP_TARGET_H, ln)
        }
        i.consistencyPct?.let { c ->
            val ln = if (c < CONSISTENCY_TARGET) (CONSISTENCY_TARGET - c).coerceAtMost(40.0) * 0.0125
            else -(c - CONSISTENCY_TARGET).coerceAtMost(20.0) * 0.005
            out += Contribution(Factor.CONSISTENCY, c, CONSISTENCY_TARGET, ln)
        }
        i.steps?.let { s ->
            val t = stepsTarget(i.age)
            val ln = if (s < t) ((t - s) / 1000.0).coerceAtMost(6.0) * 0.064
            else -((s - t) / 1000.0).coerceAtMost(2.0) * 0.02
            out += Contribution(Factor.STEPS, s, t, ln)
        }
        i.zone13MinPerWeek?.let { m ->
            out += Contribution(Factor.ZONE13, m, ZONE13_TARGET, interpolate(MODERATE, m) - interpolate(MODERATE, ZONE13_TARGET))
        }
        i.zone45MinPerWeek?.let { m ->
            out += Contribution(Factor.ZONE45, m, ZONE45_TARGET, interpolate(VIGOROUS, m) - interpolate(VIGOROUS, ZONE45_TARGET))
        }
        i.strengthMinPerWeek?.let { m ->
            out += Contribution(Factor.STRENGTH, m, STRENGTH_TARGET, interpolate(STRENGTH, m) - interpolate(STRENGTH, STRENGTH_TARGET))
        }
        i.vo2max?.let { v ->
            val t = vo2Target(i.age, i.sex)
            out += Contribution(Factor.VO2MAX, v, t, ((t - v) / 3.5 * -ln(0.87)).coerceIn(-0.3, 0.5))
        }
        i.restingHr?.let { r ->
            val t = rhrTarget(i.sex)
            out += Contribution(Factor.RHR, r, t, ((r - t) / 10.0 * ln(1.09)).coerceIn(-0.15, 0.4))
        }
        i.leanPct?.let { l ->
            val t = leanTarget(i.sex)
            val ln = if (l < t) ((t - l) / 10.0 * ln(1.11)).coerceAtMost(0.4) else -((l - t) / 10.0 * ln(1.11)).coerceAtMost(0.05)
            out += Contribution(Factor.LEAN, l, t, ln)
        }
        return out
    }

    fun compute(i: Inputs): Result? {
        if (i.age <= 0) return null
        val c = contributions(i)
        if (c.size < MIN_FACTORS) return null
        val delta = c.sumOf { it.years }
        val bio = (i.age + delta).coerceIn(MIN_AGE, MAX_AGE)
        return Result(i.age, bio, bio - i.age, c)
    }

    /**
     * Pace of Aging: how fast biological age would move over the next 6 months if the last 30 days'
     * habits continued (the 6-month window would then read like the 30-day one). 1.0 = one year per
     * year; below 1 slowing, below 0 reversing; clamped to WHOOP's −1…3 scale.
     */
    fun paceOfAging(longDelta: Double, shortDelta: Double): Double =
        (1.0 + (shortDelta - longDelta) / 0.5).coerceIn(-1.0, 3.0)

    /**
     * Nightly sleep consistency (%) from the last three nights' onset and wake times: the mean of the two
     * standard deviations (minutes), mapped 100·exp(−SD/161.3). The constant was fitted to WHOOP's own
     * consistency values from this user's export (Stage 1 of the reverse-engineering work).
     */
    fun nightlyConsistency(onsetMin: List<Double>, wakeMin: List<Double>): Double? {
        if (onsetMin.size < 3 || wakeMin.size < 3) return null
        fun sd(xs: List<Double>): Double {
            val m = xs.average()
            return kotlin.math.sqrt(xs.sumOf { (it - m) * (it - m) } / (xs.size - 1))
        }
        val s = (sd(onsetMin.takeLast(3)) + sd(wakeMin.takeLast(3))) / 2.0
        return 100.0 * exp(-s / 161.3)
    }
}
