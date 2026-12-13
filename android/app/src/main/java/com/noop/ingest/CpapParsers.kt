package com.noop.ingest

import com.noop.data.MetricSeriesRow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate

/**
 * Pure parsers for CPAP therapy summaries (fork-only, Android-only — no Swift twin).
 *
 * Two inputs are understood, both producing one [CpapNight] per therapy night:
 *
 *  - **OSCAR summary CSV** ("File → Export CSV → Summary"): header row starting with `Date`, one row per
 *    night. Columns are located by name; OSCAR spells the AHI column "Apnoea Hypopnea Index" (en-GB) or
 *    "Apnea Hypopnea Index" (en-US). Event indices are derived as count / usage hours. The summary export
 *    carries no leak figure.
 *  - **ResMed `STR.edf`** (the daily summary file on the AirSense SD card, also kept in OSCAR's profile
 *    backup): one EDF data record per day with signals such as `Date`, `Duration`, `AHI`, `CAI`, `OAI`,
 *    `HI`, `UAI`, `Leak.50`, `Leak.95` (L/s), `MaskPress.50`, `MaskPress.95`.
 *
 * Day convention: both sources date a night by the day it STARTED (noon-split). NOOP keys sleep by the
 * day the night ENDS (the session's wake day), so every night is stored under start day + 1. That lines a
 * CPAP night up with the sleep session and the recovery score of the same morning.
 *
 * Everything here is free of Android APIs so it runs under plain JVM unit tests.
 */
object CpapParsers {

    /** metricSeries source id (deviceId column) for every CPAP row. */
    const val SOURCE_ID = "noop-cpap"

    const val KEY_USAGE_H = "cpap_usage_h"
    const val KEY_AHI = "cpap_ahi"
    const val KEY_CAI = "cpap_cai"
    const val KEY_OAI = "cpap_oai"
    const val KEY_HI = "cpap_hi"
    const val KEY_UAI = "cpap_uai"
    const val KEY_LEAK50 = "cpap_leak50_lpm"
    const val KEY_LEAK95 = "cpap_leak95_lpm"
    const val KEY_PRESS_MED = "cpap_press_median"
    const val KEY_PRESS95 = "cpap_press95"

    /** Every key a night can carry, in display order. */
    val ALL_KEYS = listOf(
        KEY_USAGE_H, KEY_AHI, KEY_CAI, KEY_OAI, KEY_HI, KEY_UAI,
        KEY_LEAK50, KEY_LEAK95, KEY_PRESS_MED, KEY_PRESS95,
    )

    /** Nights shorter than this (mask on for a moment, a test start) are skipped. */
    const val MIN_USAGE_HOURS = 5.0 / 60.0

    /** ResMed's large-leak threshold, L/min (95th percentile above this = mask leak). */
    const val LEAK_THRESHOLD_LPM = 24.0

    enum class Format { OSCAR_SUMMARY_CSV, OSCAR_DETAILS_CSV, RESMED_STR_EDF, UNKNOWN }

    data class CpapNight(
        /** Wake day ("YYYY-MM-DD") — the night's start day + 1. */
        val day: String,
        val usageHours: Double,
        val ahi: Double? = null,
        val cai: Double? = null,
        val oai: Double? = null,
        val hi: Double? = null,
        val uai: Double? = null,
        val leak50Lpm: Double? = null,
        val leak95Lpm: Double? = null,
        val pressureMedian: Double? = null,
        val pressure95: Double? = null,
    ) {
        fun toRows(deviceId: String = SOURCE_ID): List<MetricSeriesRow> = listOfNotNull(
            KEY_USAGE_H to usageHours,
            ahi?.let { KEY_AHI to it },
            cai?.let { KEY_CAI to it },
            oai?.let { KEY_OAI to it },
            hi?.let { KEY_HI to it },
            uai?.let { KEY_UAI to it },
            leak50Lpm?.let { KEY_LEAK50 to it },
            leak95Lpm?.let { KEY_LEAK95 to it },
            pressureMedian?.let { KEY_PRESS_MED to it },
            pressure95?.let { KEY_PRESS95 to it },
        ).map { (k, v) -> MetricSeriesRow(deviceId = deviceId, day = day, key = k, value = v) }
    }

    // ------------------------------------------------------------------------
    // Format detection
    // ------------------------------------------------------------------------

    fun detect(head: ByteArray): Format {
        // EDF: the 8-byte version field is "0" padded with spaces; the header is plain ASCII.
        if (head.size >= 256 && head[0] == '0'.code.toByte() &&
            (1 until 8).all { head[it] == ' '.code.toByte() }
        ) return Format.RESMED_STR_EDF
        val text = String(head, Charsets.UTF_8).trimStart('﻿').trimStart()
        val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
        return when {
            firstLine.startsWith("Date,", ignoreCase = true) &&
                firstLine.contains("Hypopnea Index", ignoreCase = true) -> Format.OSCAR_SUMMARY_CSV
            firstLine.startsWith("DateTime,Session,Event", ignoreCase = true) -> Format.OSCAR_DETAILS_CSV
            else -> Format.UNKNOWN
        }
    }

    // ------------------------------------------------------------------------
    // OSCAR summary CSV
    // ------------------------------------------------------------------------

    fun parseOscarSummaryCsv(text: String): List<CpapNight> {
        val lines = text.trimStart('﻿').lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return emptyList()
        val header = lines.first().split(',').map { it.trim().lowercase() }
        fun col(vararg names: String): Int = names.firstNotNullOfOrNull { n ->
            header.indexOf(n.lowercase()).takeIf { it >= 0 }
        } ?: -1

        val iDate = col("date")
        val iTotal = col("total time")
        val iAhi = col("apnoea hypopnea index", "apnea hypopnea index", "ahi")
        val iCa = col("ca count")
        val iOa = col("oa count")
        val iH = col("h count")
        val iUa = col("ua count")
        val iPMed = col("median pressure")
        val iP95 = col("95% pressure")
        if (iDate < 0 || iTotal < 0) return emptyList()

        val out = LinkedHashMap<String, CpapNight>()
        for (line in lines.drop(1)) {
            val f = line.split(',')
            fun cell(i: Int): String? = if (i in f.indices) f[i].trim() else null
            fun num(i: Int): Double? = cell(i)?.let(::parseNumber)
            val start = cell(iDate)?.let(::parseIsoDate) ?: continue
            val hours = cell(iTotal)?.let(::parseHms) ?: continue
            if (hours < MIN_USAGE_HOURS) continue
            fun perHour(i: Int): Double? = num(i)?.let { it / hours }
            val night = CpapNight(
                day = start.plusDays(1).toString(),
                usageHours = hours,
                ahi = num(iAhi),
                cai = perHour(iCa),
                oai = perHour(iOa),
                hi = perHour(iH),
                uai = perHour(iUa),
                pressureMedian = num(iPMed)?.takeIf { it > 0.0 },
                pressure95 = num(iP95)?.takeIf { it > 0.0 },
            )
            out[night.day] = night
        }
        return out.values.toList()
    }

    // ------------------------------------------------------------------------
    // ResMed STR.edf
    // ------------------------------------------------------------------------

    private class EdfSignal(
        val label: String,
        val physMin: Double,
        val physMax: Double,
        val digMin: Double,
        val digMax: Double,
        val samples: Int,
    ) {
        fun scale(raw: Int): Double {
            val span = digMax - digMin
            return if (span == 0.0) raw.toDouble() else (raw - digMin) * (physMax - physMin) / span + physMin
        }
    }

    fun parseResmedStrEdf(bytes: ByteArray): List<CpapNight> {
        if (bytes.size < 256) return emptyList()
        fun ascii(off: Int, len: Int) = String(bytes, off, len, Charsets.US_ASCII).trim()
        val headerBytes = ascii(184, 8).toIntOrNull() ?: return emptyList()
        val ns = ascii(252, 4).toIntOrNull() ?: return emptyList()
        if (ns <= 0 || headerBytes != 256 + 256 * ns || bytes.size < headerBytes) return emptyList()

        var off = 256
        fun fields(width: Int): List<String> = List(ns) { i -> ascii(off + i * width, width) }.also { off += width * ns }
        val labels = fields(16)
        fields(80) // transducer
        fields(8) // physical dimension
        val physMin = fields(8)
        val physMax = fields(8)
        val digMin = fields(8)
        val digMax = fields(8)
        fields(80) // prefiltering
        val nSamples = fields(8)

        val signals = List(ns) { i ->
            EdfSignal(
                label = labels[i],
                physMin = physMin[i].toDoubleOrNull() ?: 0.0,
                physMax = physMax[i].toDoubleOrNull() ?: 0.0,
                digMin = digMin[i].toDoubleOrNull() ?: 0.0,
                digMax = digMax[i].toDoubleOrNull() ?: 0.0,
                samples = nSamples[i].toIntOrNull() ?: 0,
            )
        }
        val perRecord = signals.sumOf { it.samples }
        if (perRecord <= 0) return emptyList()
        val records = (bytes.size - headerBytes) / (perRecord * 2)
        val bb = ByteBuffer.wrap(bytes, headerBytes, bytes.size - headerBytes).order(ByteOrder.LITTLE_ENDIAN)

        // First-sample offset of each signal within a record.
        val firstSample = IntArray(ns).also { arr ->
            var acc = 0
            for (i in 0 until ns) { arr[i] = acc; acc += signals[i].samples }
        }
        val idx = labels.withIndex().associate { (i, l) -> l to i }
        fun value(rec: Int, label: String): Double? {
            val i = idx[label] ?: return null
            if (signals[i].samples <= 0) return null
            val pos = headerBytes + (rec * perRecord + firstSample[i]) * 2
            return signals[i].scale(bb.getShort(pos).toInt())
        }

        val epoch = LocalDate.of(1970, 1, 1)
        val out = LinkedHashMap<String, CpapNight>()
        for (r in 0 until records) {
            val dateDays = value(r, "Date") ?: continue
            val minutes = value(r, "Duration") ?: continue
            if (dateDays < 0 || minutes / 60.0 < MIN_USAGE_HOURS) continue
            fun nonNeg(label: String) = value(r, label)?.takeIf { it >= 0.0 }
            fun lpm(label: String) = nonNeg(label)?.let { it * 60.0 }
            val night = CpapNight(
                day = epoch.plusDays(dateDays.toLong() + 1).toString(),
                usageHours = minutes / 60.0,
                ahi = nonNeg("AHI"),
                cai = nonNeg("CAI"),
                oai = nonNeg("OAI"),
                hi = nonNeg("HI"),
                uai = nonNeg("UAI"),
                leak50Lpm = lpm("Leak.50"),
                leak95Lpm = lpm("Leak.95"),
                pressureMedian = nonNeg("MaskPress.50")?.takeIf { it > 0.0 },
                pressure95 = nonNeg("MaskPress.95")?.takeIf { it > 0.0 },
            )
            out[night.day] = night
        }
        return out.values.toList()
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    private fun parseNumber(s: String): Double? {
        if (s.isEmpty() || s.equals("nan", ignoreCase = true)) return null
        return s.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun parseIsoDate(s: String): LocalDate? = runCatching { LocalDate.parse(s.take(10)) }.getOrNull()

    /** "HH:MM:SS" (hours may exceed 24) → hours. */
    internal fun parseHms(s: String): Double? {
        val p = s.split(':')
        if (p.size != 3) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        val sec = p[2].toDoubleOrNull() ?: return null
        return h + m / 60.0 + sec / 3600.0
    }
}
