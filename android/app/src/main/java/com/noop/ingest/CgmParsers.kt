package com.noop.ingest

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure parsers for continuous-glucose (CGM) exports (noopCPAP fork, Android-only).
 *
 * Understood inputs, all yielding [Reading]s in mg/dL:
 *  - **LibreView CSV** (FreeStyle Libre 2/3/3 Plus): one or two preamble lines ("Glucose Data,Generated
 *    on,…" / patient line), then a header containing `Device Timestamp`, `Record Type` and
 *    `Historic Glucose mg/dL` / `Scan Glucose mg/dL` (or the `mmol/L` variants). Record type 0 is the
 *    periodic historic value, 1 a scan; other types (notes, insulin, food) are skipped.
 *  - **Generic CSV / TSV** (Juggluco, xDrip+, spreadsheets): the first line holding a time-like column
 *    (`time`, `timestamp`, `date`, `datetime`, `zeit`, `datum`) and a glucose-like column (`glucose`,
 *    `mg/dl`, `mmol`, `value`, `sgv`, `glukose`). Unix seconds / milliseconds are accepted too.
 *
 * Units: a column header naming mmol/L wins; otherwise a column whose median is below 35 is taken to be
 * mmol/L (no plausible mg/dL glucose median is that low). Values are converted with 18.0 mg/dL per mmol/L.
 * Readings outside 20–600 mg/dL (sensor error codes, typos) are dropped.
 *
 * Timestamps without a zone are local wall-clock time and are resolved with the passed [ZoneId].
 */
object CgmParsers {

    data class Reading(val epochSec: Long, val mgdl: Double)

    const val MMOL_TO_MGDL = 18.0
    const val MIN_MGDL = 20.0
    const val MAX_MGDL = 600.0

    private val TIME_HEADERS = listOf("device timestamp", "timestamp", "datetime", "date time", "time", "date", "zeit", "datum", "uhrzeit")
    private val GLUCOSE_HEADERS = listOf("glucose", "glukose", "mg/dl", "mmol", "sgv", "value", "wert")

    /** Columns that mention a glucose-like word but are not CGM readings (LibreView strip/ketone/etc.). */
    private val EXCLUDED_HEADERS = listOf("strip", "ketone", "insulin", "carb", "food", "note", "record type")

    private val FORMATS: List<DateTimeFormatter> = listOf(
        "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
        "MM-dd-yyyy hh:mm a", "MM-dd-yyyy HH:mm", "MM/dd/yyyy hh:mm a", "MM/dd/yyyy HH:mm",
        "dd-MM-yyyy HH:mm", "dd.MM.yyyy HH:mm", "dd.MM.yyyy HH:mm:ss", "dd/MM/yyyy HH:mm",
        "yyyy/MM/dd HH:mm", "yyyy/MM/dd HH:mm:ss",
    ).map { DateTimeFormatter.ofPattern(it, Locale.US) }

    fun parse(text: String, zone: ZoneId): List<Reading> {
        val lines = text.trimStart('﻿').lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val headerIdx = lines.indexOfFirst { line ->
            val cells = split(line, delimiterOf(line)).map { it.lowercase() }
            cells.any { c -> TIME_HEADERS.any { c.contains(it) } } && cells.any { c -> GLUCOSE_HEADERS.any { c.contains(it) } }
        }.takeIf { it in 0..5 } ?: return emptyList()
        val delim = delimiterOf(lines[headerIdx])
        val header = split(lines[headerIdx], delim).map { it.trim().lowercase() }

        val iTime = TIME_HEADERS.firstNotNullOfOrNull { h -> header.indexOfFirst { it == h }.takeIf { it >= 0 } }
            ?: header.indexOfFirst { c -> TIME_HEADERS.any { c.contains(it) } }
        val iType = header.indexOfFirst { it == "record type" }
        // LibreView has Historic + Scan columns; generic exports have one glucose column.
        val glucoseCols = header.withIndex()
            .filter { (_, c) -> GLUCOSE_HEADERS.any { c.contains(it) } && EXCLUDED_HEADERS.none { c.contains(it) } }
            .map { it.index }
            .filter { it != iTime }
        if (iTime < 0 || glucoseCols.isEmpty()) return emptyList()

        val rows = lines.drop(headerIdx + 1).map { split(it, delim) }
        val mmolByHeader = glucoseCols.associateWith { header[it].contains("mmol") }
        val mmolByValue = glucoseCols.associateWith { col ->
            val vals = rows.mapNotNull { r -> r.getOrNull(col)?.let(::number) }.sorted()
            vals.isNotEmpty() && vals[vals.size / 2] < 35.0
        }

        val out = LinkedHashMap<Long, Reading>()
        for (r in rows) {
            if (iType >= 0) {
                val type = r.getOrNull(iType)?.trim()
                if (type != "0" && type != "1") continue
            }
            val ts = r.getOrNull(iTime)?.let { parseTime(it.trim(), zone) } ?: continue
            val raw = glucoseCols.firstNotNullOfOrNull { c -> r.getOrNull(c)?.let(::number)?.let { c to it } } ?: continue
            val (col, v) = raw
            val mgdl = if (mmolByHeader[col] == true || (mmolByHeader[col] == false && mmolByValue[col] == true)) v * MMOL_TO_MGDL else v
            if (mgdl < MIN_MGDL || mgdl > MAX_MGDL) continue
            out[ts] = Reading(ts, mgdl)
        }
        return out.values.sortedBy { it.epochSec }
    }

    internal fun parseTime(s: String, zone: ZoneId): Long? {
        if (s.isEmpty()) return null
        s.toLongOrNull()?.let { n ->
            return when {
                n > 100_000_000_000L -> n / 1000   // epoch milliseconds
                n > 1_000_000_000L -> n            // epoch seconds
                else -> null
            }
        }
        runCatching { return java.time.OffsetDateTime.parse(s).toEpochSecond() }
        runCatching { return java.time.Instant.parse(s).epochSecond }
        val t = s.replace(Regex("\\s+"), " ")
        for (f in FORMATS) {
            val ldt = runCatching { LocalDateTime.parse(t, f) }.getOrNull() ?: continue
            return ldt.atZone(zone).toEpochSecond()
        }
        return null
    }

    private fun number(s: String): Double? {
        val t = s.trim().trim('"')
        if (t.isEmpty()) return null
        return (t.toDoubleOrNull() ?: t.replace(',', '.').toDoubleOrNull())?.takeIf { it.isFinite() }
    }

    private fun delimiterOf(line: String): Char = when {
        line.count { it == '\t' } > 0 -> '\t'
        line.count { it == ';' } > line.count { it == ',' } -> ';'
        else -> ','
    }

    /** Minimal CSV split honouring double quotes (LibreView quotes the notes column). */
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
