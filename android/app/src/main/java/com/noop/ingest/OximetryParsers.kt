package com.noop.ingest

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Overnight pulse-oximetry parsers (noopCPAP fork, Android-only) for the Viatom / Wellue Checkme O2 Max
 * and its siblings (O2Ring, SleepU, Checkme O2).
 *
 * Two inputs:
 *  - **Viatom binary session file** — what O2 Insight Pro downloads over USB and ViHealth keeps per
 *    recording. Layout as read by OSCAR's `viatom_loader.cpp`: a 40-byte header (u16 LE version 3 or 5,
 *    u16 LE year, month, day, hour, minute, second, u24 LE file size, …, u16 LE duration in seconds at
 *    13, a vendor summary at 17–25) followed by 5-byte records (SpO2 %, pulse bpm, invalid flag 0xFF,
 *    motion, vibration). Version 3 files at a 2 s spacing report every 4 s sample twice; version 5
 *    (Checkme O2 Max) is a true 2 s rate. The file name usually carries the local start time
 *    (`20261214013015` or `2026-12-14 01:30:15`), which OSCAR prefers over the header — so do we.
 *  - **CSV** from ViHealth / O2 Insight / other oximeter apps: a time column plus SpO2 and pulse columns,
 *    found by header words in English or German.
 *
 * Pure functions over bytes/text so they are JVM-testable (OximetryParsersTest).
 */
object OximetryParsers {

    /** One oximeter sample. [spo2]/[hr] are null when the device flagged the sample invalid
     *  (finger out, motion) — kept so gaps stay visible. */
    data class Sample(val epochSec: Long, val spo2: Int?, val hr: Int?, val motion: Int?)

    /** Vendor summary stored in a Viatom header, kept to cross-check our own numbers. */
    data class DeviceSummary(
        val spo2Avg: Int,
        val spo2Min: Int,
        val drops3: Int,
        val drops4: Int,
        val under90Sec: Int,
    )

    data class Session(
        val startEpochSec: Long,
        val stepSec: Int,
        val samples: List<Sample>,
        val format: String,
        val device: DeviceSummary? = null,
    )

    const val MIN_SPO2 = 50
    const val MAX_SPO2 = 100
    const val MIN_HR = 25
    const val MAX_HR = 250

    private const val VIATOM_HEADER = 40
    private const val VIATOM_RECORD = 5

    /** Parse whichever format [bytes] holds; null when neither fits. */
    fun parse(bytes: ByteArray, fileName: String?, zone: ZoneId): Session? =
        parseViatom(bytes, fileName, zone) ?: parseCsv(String(bytes, Charsets.UTF_8), zone)

    // ── Viatom binary ────────────────────────────────────────────────────────────────────────

    fun parseViatom(bytes: ByteArray, fileName: String?, zone: ZoneId): Session? {
        if (bytes.size < VIATOM_HEADER + VIATOM_RECORD) return null
        fun u8(i: Int) = bytes[i].toInt() and 0xFF
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        val version = u16(0)
        if (version != 3 && version != 5) return null
        val year = u16(2)
        val month = u8(4)
        val day = u8(5)
        val hour = u8(6)
        val minute = u8(7)
        val second = u8(8)
        if (year !in 2015..2059 || month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return null
        val headerStart = runCatching { LocalDateTime.of(year, month, day, hour, minute, second) }.getOrNull() ?: return null
        val start = (fileNameTime(fileName) ?: headerStart).atZone(zone).toEpochSecond()

        val duration = u16(13)
        val count = (bytes.size - VIATOM_HEADER) / VIATOM_RECORD
        if (count <= 0 || duration <= 0) return null

        data class Rec(val spo2: Int, val hr: Int, val invalid: Int, val motion: Int, val vib: Int)
        var recs = (0 until count).map { i ->
            val o = VIATOM_HEADER + i * VIATOM_RECORD
            Rec(u8(o), u8(o + 1), u8(o + 2), u8(o + 3), u8(o + 4))
        }
        // Older (version 3) files at a nominal 2 s report each 4 s sample twice — collapse the pairs.
        if (version == 3 && duration / count == 2 && count % 2 == 0 &&
            (0 until count step 2).all { recs[it] == recs[it + 1] }
        ) {
            recs = recs.filterIndexed { i, _ -> i % 2 == 0 }
        }
        val step = (duration.toDouble() / recs.size).let { Math.round(it).toInt() }.coerceIn(1, 8)

        val samples = recs.mapIndexed { i, r ->
            val invalid = r.invalid == 0xFF
            Sample(
                epochSec = start + i.toLong() * step,
                spo2 = r.spo2.takeIf { !invalid && it in MIN_SPO2..MAX_SPO2 },
                hr = r.hr.takeIf { !invalid && it in MIN_HR..MAX_HR },
                motion = r.motion,
            )
        }
        val device = DeviceSummary(
            spo2Avg = u8(17),
            spo2Min = u8(18),
            drops3 = u8(19),
            drops4 = u8(20),
            under90Sec = u16(22),
        ).takeIf { it.spo2Avg in MIN_SPO2..MAX_SPO2 }
        return Session(start, step, samples, "viatom-v$version", device)
    }

    private val FILE_TS_COMPACT = Regex("(20\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})")
    private val FILE_TS_DASHED = Regex("(20\\d{2})-(\\d{2})-(\\d{2})[ _T](\\d{2})[:.\\-](\\d{2})[:.\\-](\\d{2})")

    /** Local start time encoded in a Viatom file name, if any. */
    internal fun fileNameTime(fileName: String?): LocalDateTime? {
        if (fileName.isNullOrBlank()) return null
        val m = FILE_TS_COMPACT.find(fileName) ?: FILE_TS_DASHED.find(fileName) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        return runCatching {
            LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), s.toInt())
        }.getOrNull()
    }

    // ── CSV ──────────────────────────────────────────────────────────────────────────────────

    private val TIME_HEADERS = listOf("time", "zeit", "date", "datum", "timestamp", "uhrzeit")
    private val SPO2_HEADERS = listOf("spo2", "sp02", "oxygen", "sauerstoff", "o2 level", "o2-level", "sättigung")
    private val HR_HEADERS = listOf("pulse", "puls", "pr(", "pr ", "heart", "herz", "bpm", "hr")
    private val MOTION_HEADERS = listOf("motion", "bewegung", "movement")
    private val REMINDER_WORDS = listOf("reminder", "alarm", "erinnerung", "warn")

    private val CSV_FORMATS: List<DateTimeFormatter> = listOf(
        "HH:mm:ss MMM dd, yyyy", "hh:mm:ss a MMM dd, yyyy", "hh:mm:ssa MMM dd, yyyy", "HH:mm:ss MMM d, yyyy",
        "MMM dd, yyyy HH:mm:ss", "MMM d, yyyy HH:mm:ss", "MMM dd, yyyy hh:mm:ss a",
        "HH:mm:ss dd/MM/yyyy", "HH:mm:ss MM/dd/yyyy", "HH:mm:ss dd.MM.yyyy", "HH:mm:ss yyyy-MM-dd",
        "dd/MM/yyyy HH:mm:ss", "MM/dd/yyyy HH:mm:ss", "MM/dd/yyyy hh:mm:ss a", "dd.MM.yyyy HH:mm:ss",
        "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss", "yyyyMMddHHmmss",
    ).flatMap { p -> listOf(Locale.US, Locale.GERMAN).map { DateTimeFormatter.ofPattern(p, it) } }

    fun parseCsv(text: String, zone: ZoneId): Session? {
        val lines = text.trimStart('﻿').lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.size < 2) return null
        val headerIdx = lines.take(6).indexOfFirst { line ->
            val cells = split(line, delimiterOf(line)).map { it.trim().lowercase() }
            cells.any { c -> TIME_HEADERS.any { c.contains(it) } } && cells.any { c -> SPO2_HEADERS.any { c.contains(it) } }
        }
        if (headerIdx < 0) return null
        val delim = delimiterOf(lines[headerIdx])
        val header = split(lines[headerIdx], delim).map { it.trim().lowercase() }
        fun col(words: List<String>, exclude: Set<Int> = emptySet()) = header.indices.firstOrNull { i ->
            i !in exclude && words.any { header[i].contains(it) } && REMINDER_WORDS.none { header[i].contains(it) }
        } ?: -1
        val iSpo2 = col(SPO2_HEADERS)
        val iTime = col(TIME_HEADERS, setOf(iSpo2))
        val iHr = col(HR_HEADERS, setOf(iSpo2, iTime))
        val iMotion = col(MOTION_HEADERS, setOf(iSpo2, iTime, iHr))
        if (iTime < 0 || iSpo2 < 0) return null

        val byTs = java.util.TreeMap<Long, Sample>()
        for (line in lines.drop(headerIdx + 1)) {
            val cells = split(line, delim)
            // An unquoted "Dec 13, 2026" in a comma file spills into the next cell: rejoin it.
            val extra = (cells.size - header.size).coerceAtLeast(0)
            var ts = parseTime(cells.getOrNull(iTime)?.trim().orEmpty(), zone)
            var shift = 0
            if (ts == null && extra > 0) {
                ts = parseTime(cells.subList(iTime, iTime + 1 + extra).joinToString(",").trim(), zone)
                shift = extra
            }
            if (ts == null) continue
            fun cell(i: Int) = if (i < 0) null else cells.getOrNull(if (i > iTime) i + shift else i)
            val spo2 = int(cell(iSpo2))?.takeIf { it in MIN_SPO2..MAX_SPO2 }
            val hr = int(cell(iHr))?.takeIf { it in MIN_HR..MAX_HR }
            byTs[ts] = Sample(ts, spo2, hr, int(cell(iMotion)))
        }
        if (byTs.size < 2) return null
        val samples = byTs.values.toList()
        val diffs = samples.zipWithNext { a, b -> b.epochSec - a.epochSec }.filter { it > 0 }.sorted()
        val step = (diffs.getOrNull(diffs.size / 2) ?: 4L).toInt().coerceIn(1, 60)
        return Session(samples.first().epochSec, step, samples, "csv")
    }

    internal fun parseTime(s: String, zone: ZoneId): Long? {
        if (s.isEmpty()) return null
        // A compact local stamp (yyyyMMddHHmmss) would otherwise read as epoch milliseconds.
        if (s.length == 14 && s.startsWith("20") && s.all { it.isDigit() }) {
            return fileNameTime(s)?.atZone(zone)?.toEpochSecond()
        }
        CgmParsers.parseTime(s, zone)?.let { return it }
        val t = s.trim().trim('"').replace(Regex("\\s+"), " ")
        for (f in CSV_FORMATS) {
            val ldt = runCatching { LocalDateTime.parse(t, f) }.getOrNull() ?: continue
            return ldt.atZone(zone).toEpochSecond()
        }
        return null
    }

    private fun int(s: String?): Int? {
        val t = s?.trim()?.trim('"')?.removeSuffix("%")?.trim() ?: return null
        if (t.isEmpty() || t == "--") return null
        return (t.toIntOrNull() ?: t.replace(',', '.').toDoubleOrNull()?.let { Math.round(it).toInt() })
    }

    private fun delimiterOf(line: String): Char = when {
        line.contains('\t') -> '\t'
        line.count { it == ';' } > line.count { it == ',' } -> ';'
        else -> ','
    }

    private fun split(line: String, delim: Char): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        for (ch in line) {
            when {
                ch == '"' -> quoted = !quoted
                ch == delim && !quoted -> { out.add(sb.toString()); sb.clear() }
                else -> sb.append(ch)
            }
        }
        out.add(sb.toString())
        return out
    }
}
