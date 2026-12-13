package com.noop.ingest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.noop.analytics.OximetryStats
import com.noop.data.ImportSummary
import com.noop.data.MetricSeriesRow
import com.noop.data.OximetryStore
import com.noop.data.WhoopRepository
import java.time.ZoneId

/**
 * Oximetry ingest (noopCPAP fork, Android-only) for the Checkme O2 Max and similar overnight
 * oximeters: one or more Viatom session files or oximeter CSVs picked at once (see [OximetryParsers]).
 *
 * Samples go to [OximetryStore]; every touched night is then re-summarised over everything stored for
 * it (so two files from one interrupted night add up) and written to `metricSeries` under
 * [OximetryStats.SOURCE_ID]. Viatom files' own summaries are stored alongside as "spo2_dev_*".
 */
object OximetryImporter {

    const val SOURCE_LABEL = "Oximeter"
    private const val MAX_BYTES = 32L shl 20

    suspend fun importFiles(context: Context, uris: List<Uri>, repo: WhoopRepository): ImportSummary {
        if (uris.isEmpty()) return ImportSummary.failure(SOURCE_LABEL, "No file selected.")
        val zone = ZoneId.systemDefault()
        val sessions = ArrayList<OximetryParsers.Session>()
        var unreadable = 0
        for (uri in uris) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val b = input.readBytes()
                    if (b.size > MAX_BYTES) null else b
                }
            }.getOrNull()
            val session = bytes?.let { OximetryParsers.parse(it, displayName(context, uri), zone) }
            if (session == null) unreadable++ else sessions.add(session)
        }
        if (sessions.isEmpty()) {
            return ImportSummary.failure(
                SOURCE_LABEL,
                "No oximeter recording found. Pick the Checkme O2 Max session files or a ViHealth/O2 Insight CSV.",
            )
        }

        val store = OximetryStore.get(context)
        var sampleCount = 0
        for (s in sessions) sampleCount += store.upsert(s.samples, s.format)

        val days = sessions.flatMap { s -> s.samples.map { OximetryStats.nightDay(it.epochSec, zone) } }.toSortedSet()
        val rows = ArrayList<MetricSeriesRow>()
        for (day in days) {
            val (from, to) = OximetryStats.nightBounds(day, zone)
            rows += OximetryStats.nightRows(day, store.range(from, to))
            val deviceParts = sessions
                .filter { it.device != null && OximetryStats.nightDay(it.startEpochSec, zone) == day }
                .map { it.device!! to (it.samples.size.toLong() * it.stepSec) }
            rows += OximetryStats.deviceRows(day, deviceParts)
        }
        if (rows.isNotEmpty()) {
            repo.upsertDevice(OximetryStats.SOURCE_ID, name = "Oximeter")
            repo.upsertMetricSeries(rows)
        }
        val nights = rows.map { it.day }.distinct().size
        val first = days.first()
        val last = days.last()
        return ImportSummary(
            source = SOURCE_LABEL,
            counts = linkedMapOf("oximetrySample" to sampleCount, "metricSeries" to rows.size),
            firstDay = first,
            lastDay = last,
            message = buildString {
                append("Imported ${sessions.size} recording")
                if (sessions.size != 1) append("s")
                append(", $nights night")
                if (nights != 1) append("s")
                append(" ($first → $last).")
                if (unreadable > 0) append(" $unreadable file(s) were not oximeter data.")
            },
        )
    }

    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment
}
