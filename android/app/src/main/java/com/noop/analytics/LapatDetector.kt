package com.noop.analytics

import com.noop.ingest.OximetryParsers.Sample
import kotlin.math.ceil
import kotlin.math.expm1
import kotlin.math.ln1p

/**
 * Oxygen-desaturation detector and AHI band estimate of the Lapat study (noopCPAP fork, Android-only).
 *
 * Ported from `apnoea/estimator/est.py` and `fit.py` of Lapat (github.com/Plantucha/lapat, commit 83fe101;
 * Copyright 2026 Michal Planicka; doi:10.5281/zenodo.25344371). The original code is licensed under the
 * Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0) and its formulas under CC BY 4.0; this
 * port is a modified translation to Kotlin (Python → Kotlin, 2 s → 1 s expansion added). The detector:
 * a baseline that is the 90th centile of the measured values of the 300 s before each second (none after a
 * gap leaves fewer than 60 measured seconds in a full window); a dip opens at baseline − drop, closes when the
 * value rises above it, and counts with at least 10 measured seconds. Rates are per hour of measured oximetry,
 * rounded half-up to one decimal as Lapat publishes them. No artifact gate (the study found the gate removed
 * real dips). The kept estimate is Lapat's recommended "refitted dip count":
 * `AHI ≈ exp(0.6433 + 0.8761·ln(1 + d3)) − 1` (arm A2a), d3 = ungated 3 % dips per hour, needing ≥ 2 h of oximetry.
 *
 * Caveats the study states: fitted and tested on clinic finger oximeters at 1 Hz, adults only; reads high in
 * mild nights (bias +4.8 / h with a reference under 5); no figure is for a ring or
 * wrist device. The Checkme O2 Max stores a value every 2 s; [toSeconds] holds each stored value for the
 * seconds it stands for, which is this fork's adaptation, not part of the study. Verified against est.py by
 * oracle (OximetryParsersTest).
 */
object LapatDetector {

    const val WIN = 300
    const val PCT = 90
    const val MIN_FILL = 60
    const val MIN_SEC = 10
    const val MIN_MEASURED = 60
    const val ESTIMATE_MIN_HOURS = 2.0
    /** Longest gap a stored sample may cover when it is spread over seconds. */
    const val MAX_HOLD_SEC = 8L

    /** One-second series from oximeter samples: value or −1 (missing), plus the epoch second of index 0. */
    data class Seconds(val startSec: Long, val values: IntArray)

    fun toSeconds(samples: List<Sample>): Seconds? {
        val sorted = samples.sortedBy { it.epochSec }
        if (sorted.isEmpty()) return null
        val start = sorted.first().epochSec
        val end = sorted.last().epochSec
        val diffs = sorted.zipWithNext { a, b -> b.epochSec - a.epochSec }.filter { it in 1..MAX_HOLD_SEC }.sorted()
        val step = (diffs.getOrNull(diffs.size / 2) ?: 1L).coerceIn(1L, MAX_HOLD_SEC)
        val n = (end - start + step).toInt()
        if (n <= 0 || n > 3 * 86_400) return null
        val out = IntArray(n) { -1 }
        for ((i, s) in sorted.withIndex()) {
            val v = s.spo2?.takeIf { it in 50..100 } ?: continue
            val next = sorted.getOrNull(i + 1)?.epochSec
            val span = if (next != null && next - s.epochSec in 1..MAX_HOLD_SEC) next - s.epochSec else step
            val from = (s.epochSec - start).toInt()
            for (k in 0 until span.toInt()) if (from + k < n) out[from + k] = v
        }
        return Seconds(start, out)
    }

    /** bl[i] = 90th centile of the measured values in s[max(0,i−300) .. i−1]; −1 where there is none. */
    fun ceilingBaseline(s: IntArray, win: Int = WIN, pct: Int = PCT): IntArray {
        val n = s.size
        val bl = IntArray(n) { -1 }
        val hist = IntArray(101)
        var cnt = 0
        var nul = 0
        for (i in 0 until n) {
            if (i > 0) {
                val prev = s[i - 1]
                if (prev in 0..100) { hist[prev]++; cnt++ } else nul++
            }
            if (i > win) {
                val old = s[i - win - 1]
                if (old in 0..100) { hist[old]--; cnt-- } else nul--
            }
            if (cnt > 0 && nul > 0 && i > win && cnt < MIN_FILL) {
                bl[i] = -1
            } else if (cnt > 0) {
                val target = maxOf(1, ceil((pct / 100.0) * cnt).toInt())
                var acc = 0
                var v = 100
                for (b in 0..100) {
                    acc += hist[b]
                    if (acc >= target) { v = b; break }
                }
                bl[i] = v
            }
        }
        return bl
    }

    data class Event(val start: Int, val endRaw: Int, val baseline: Int, val nadir: Int, val durSec: Int)

    /** Dips that open at value ≤ baseline − drop and close at value > baseline − drop. */
    fun detectEvents(s: IntArray, bl: IntArray, drop: Int, minSec: Int = MIN_SEC): List<Event> {
        val n = s.size
        val events = ArrayList<Event>()
        var inEv = false
        var start = 0; var nadir = 0; var base = 0; var miss = 0
        fun push(endRaw: Int) {
            val dur = endRaw - start - miss
            if (dur >= minSec) events += Event(start, endRaw, base, nadir, dur)
        }
        for (i in 0 until n) {
            val v = s[i]; val b = bl[i]
            if (v < 0 || b < 0) { if (inEv) miss++; continue }
            if (!inEv) {
                if (v <= b - drop) { inEv = true; start = i; nadir = v; base = b; miss = 0 }
            } else {
                if (v < nadir) nadir = v
                if (v > b - drop) { push(i); inEv = false }
            }
        }
        if (inEv) push(n)
        return events
    }

    /** Lapat's published rate: count per measured hour (hours floored at 0.01), half-up to one decimal. */
    fun rate(count: Int, measuredSec: Int): Double = toFixed1(count / maxOf(measuredSec / 3600.0, 0.01))

    /** Hypoxic burden of the dips: Σ(baseline − value)⁺ over their seconds, in %·min per measured hour. */
    fun hypoxicBurden(s: IntArray, bl: IntArray, events: List<Event>, measuredSec: Int): Double? {
        if (measuredSec < MIN_MEASURED) return null
        var tot = 0L
        for (e in events) for (i in e.start until e.endRaw) {
            if (s[i] < 0 || bl[i] < 0) continue
            val d = e.baseline - s[i]
            if (d > 0) tot += d
        }
        return (tot / 60.0) / (measuredSec / 3600.0)
    }

    /** Arm A2a's fitted coefficients, bit-exact from `apnoea/objects/A2a.json` (0.6433, 0.8761 rounded). */
    private val A2A_INTERCEPT = java.lang.Double.parseDouble("0x1.495cc11383285p-1")
    private val A2A_SLOPE = java.lang.Double.parseDouble("0x1.c095151507081p-1")

    /** Lapat's recommended estimate from the ungated 3 % dip rate, as `fit.predict`: expm1(a + b·log1p(d3)), ≥ 0. */
    fun estimateAhi(d3: Double): Double = maxOf(0.0, expm1(A2A_INTERCEPT + A2A_SLOPE * ln1p(d3)))

    data class Result(
        val measuredSec: Int,
        val events3: Int,
        val events4: Int,
        val odi3: Double?,
        val odi4: Double?,
        val burden: Double?,
        val t90Pct: Double?,
        /** Null under [ESTIMATE_MIN_HOURS] of measured oximetry. */
        val ahiEstimate: Double?,
    )

    fun analyze(s: IntArray): Result {
        val measured = s.count { it >= 0 }
        val bl = ceilingBaseline(s)
        val ev3 = detectEvents(s, bl, 3)
        val ev4 = detectEvents(s, bl, 4)
        val ok = measured >= MIN_MEASURED
        val odi3 = if (ok) rate(ev3.size, measured) else null
        val t90 = if (ok) 100.0 * s.count { it in 0..89 } / measured else null
        return Result(
            measuredSec = measured,
            events3 = ev3.size,
            events4 = ev4.size,
            odi3 = odi3,
            odi4 = if (ok) rate(ev4.size, measured) else null,
            burden = hypoxicBurden(s, bl, ev3, measured),
            t90Pct = t90,
            ahiEstimate = if (odi3 != null && measured >= ESTIMATE_MIN_HOURS * 3600) estimateAhi(odi3) else null,
        )
    }

    fun analyze(samples: List<Sample>): Result? = toSeconds(samples)?.let { analyze(it.values) }

    /** JavaScript toFixed(1) on the exact double: nearest, ties to the larger value. */
    internal fun toFixed1(x: Double): Double =
        java.math.BigDecimal(x).setScale(1, java.math.RoundingMode.HALF_UP).toDouble()
}
