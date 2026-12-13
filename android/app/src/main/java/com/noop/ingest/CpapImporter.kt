package com.noop.ingest

import android.content.Context
import android.net.Uri
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository

/**
 * Imports CPAP therapy summaries (fork-only, Android-only): an OSCAR summary CSV export or the ResMed
 * `STR.edf` daily summary from the AirSense SD card. Parsing lives in [CpapParsers]; this object only
 * reads the picked document and persists the nightly values as `metricSeries` rows under
 * [CpapParsers.SOURCE_ID], keyed by wake day. Re-importing overwrites per (day, key), so importing both
 * formats merges them (the CSV adds nothing STR.edf lacks except when STR.edf is unavailable; STR.edf
 * adds the leak figures the OSCAR summary export does not carry).
 */
object CpapImporter {

    const val SOURCE_LABEL = "CPAP"

    /** STR.edf grows ~100 KB per year of nights; an OSCAR summary CSV is far smaller. */
    private const val MAX_BYTES = 32L shl 20

    suspend fun importFile(context: Context, uri: Uri, repo: WhoopRepository): ImportSummary {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw IllegalStateException("File is too large for a CPAP summary.")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return ImportSummary.failure(SOURCE_LABEL, "Couldn't open the selected file.")
        } catch (e: Exception) {
            return ImportSummary.failure(SOURCE_LABEL, e.message ?: "Couldn't read the file.")
        }

        val nights = when (CpapParsers.detect(bytes.copyOf(minOf(bytes.size, 4096)))) {
            CpapParsers.Format.RESMED_STR_EDF -> CpapParsers.parseResmedStrEdf(bytes)
            CpapParsers.Format.OSCAR_SUMMARY_CSV -> CpapParsers.parseOscarSummaryCsv(String(bytes, Charsets.UTF_8))
            CpapParsers.Format.OSCAR_DETAILS_CSV -> return ImportSummary.failure(
                SOURCE_LABEL,
                "That is OSCAR's Details export. Export the Summary CSV instead, or pick STR.edf.",
            )
            CpapParsers.Format.UNKNOWN -> return ImportSummary.failure(
                SOURCE_LABEL,
                "Not a CPAP file. Pick an OSCAR Summary CSV or the ResMed STR.edf.",
            )
        }
        if (nights.isEmpty()) {
            return ImportSummary.failure(SOURCE_LABEL, "No therapy nights found in that file.")
        }

        val rows = nights.flatMap { it.toRows() }
        repo.upsertDevice(CpapParsers.SOURCE_ID, name = "CPAP")
        repo.upsertMetricSeries(rows)

        val firstDay = nights.minOf { it.day }
        val lastDay = nights.maxOf { it.day }
        val withLeak = nights.count { it.leak95Lpm != null }
        return ImportSummary(
            source = SOURCE_LABEL,
            counts = linkedMapOf("metricSeries" to rows.size),
            firstDay = firstDay,
            lastDay = lastDay,
            message = buildString {
                append("Imported ${nights.size} CPAP night")
                if (nights.size != 1) append("s")
                append(" ($firstDay → $lastDay)")
                if (withLeak == 0) append(". No leak data in this file — import STR.edf for leak.")
                else append(".")
            },
        )
    }
}
