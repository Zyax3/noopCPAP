package com.noop.ingest

import android.content.Context
import android.net.Uri
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.noop.analytics.CgmStats
import com.noop.data.CgmStore
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository
import java.time.Instant
import java.time.ZoneId

/**
 * CGM ingest (noopCPAP fork, Android-only) for the FreeStyle Libre 3 Plus and similar sensors.
 *
 * Two routes in:
 *  - [importFile]: a LibreView CSV, or a CSV/TSV export from Juggluco / xDrip+ (see [CgmParsers]).
 *  - [syncHealthConnect]: reads `BloodGlucoseRecord`s that a CGM app (e.g. Juggluco with its Health
 *    Connect option on) wrote to Health Connect, incrementally from the newest stored reading.
 *
 * Raw readings go to [CgmStore]; the touched days' roll-ups are recomputed from the store (so a partial
 * day completed by a later sync is summarised over ALL its readings) and upserted to `metricSeries`.
 */
object CgmImporter {

    const val SOURCE_LABEL = "CGM"
    private const val MAX_BYTES = 64L shl 20

    /** The one Health Connect permission this needs (also declared in the manifest). */
    val HC_PERMISSIONS: Set<String> = setOf(HealthPermission.getReadPermission(BloodGlucoseRecord::class))

    /** First Health Connect sync reaches back this far. */
    private const val FIRST_SYNC_DAYS = 30L

    /** Later syncs re-read this far before the newest reading: after a phone restart or a day out of range,
     *  Juggluco delivers the sensor's stored readings only once it is back, after newer live ones. */
    private const val OVERLAP_SEC = 86_400L

    suspend fun importFile(context: Context, uri: Uri, repo: WhoopRepository): ImportSummary {
        val text = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > MAX_BYTES) throw IllegalStateException("File is too large for a CGM export.")
                String(bytes, Charsets.UTF_8)
            } ?: return ImportSummary.failure(SOURCE_LABEL, "Couldn't open the selected file.")
        } catch (e: Exception) {
            return ImportSummary.failure(SOURCE_LABEL, e.message ?: "Couldn't read the file.")
        }
        val zone = ZoneId.systemDefault()
        val readings = CgmParsers.parse(text, zone)
        if (readings.isEmpty()) {
            return ImportSummary.failure(SOURCE_LABEL, "No glucose readings found. Use a LibreView or Juggluco/xDrip+ CSV export.")
        }
        return persist(context, repo, readings, "file", zone)
    }

    suspend fun syncHealthConnect(context: Context, repo: WhoopRepository): ImportSummary {
        if (HealthConnectImporter.sdkStatus(context) != androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect is not available on this phone.")
        }
        val client = HealthConnectImporter.client(context)
        val store = CgmStore.get(context)
        val from = store.latestTs()?.let { Instant.ofEpochSecond(it - OVERLAP_SEC) }
            ?: Instant.now().minusSeconds(FIRST_SYNC_DAYS * 86_400)
        val readings = ArrayList<CgmParsers.Reading>()
        try {
            var token: String? = null
            do {
                val resp = client.readRecords(
                    ReadRecordsRequest(
                        recordType = BloodGlucoseRecord::class,
                        timeRangeFilter = TimeRangeFilter.after(from),
                        pageSize = 1000,
                        pageToken = token,
                    ),
                )
                for (r in resp.records) {
                    val mgdl = r.level.inMilligramsPerDeciliter
                    if (mgdl in CgmParsers.MIN_MGDL..CgmParsers.MAX_MGDL) {
                        readings.add(CgmParsers.Reading(r.time.epochSecond, mgdl))
                    }
                }
                token = resp.pageToken
            } while (token != null)
        } catch (e: SecurityException) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect glucose access not granted.")
        } catch (e: Exception) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect read failed: ${e.message}")
        }
        if (readings.isEmpty()) {
            // A read that worked and found nothing: a zero count, unlike the empty counts of a failure.
            return ImportSummary(
                source = SOURCE_LABEL,
                counts = mapOf("cgmReading" to 0),
                message = "No new glucose readings in Health Connect. Turn on Health Connect in Juggluco's settings.",
            )
        }
        return persist(context, repo, readings, "health-connect", ZoneId.systemDefault())
    }

    private suspend fun persist(
        context: Context,
        repo: WhoopRepository,
        readings: List<CgmParsers.Reading>,
        source: String,
        zone: ZoneId,
    ): ImportSummary {
        val store = CgmStore.get(context)
        store.upsert(readings, source)

        // Re-summarise every touched local day over everything stored for it.
        val days = readings.map { Instant.ofEpochSecond(it.epochSec).atZone(zone).toLocalDate() }.toSortedSet()
        val fromSec = days.first().atStartOfDay(zone).toEpochSecond()
        val toSec = days.last().plusDays(1).atStartOfDay(zone).toEpochSecond() - 1
        val rows = CgmStats.dailyRows(store.range(fromSec, toSec), zone)
        if (rows.isNotEmpty()) {
            repo.upsertDevice(CgmStats.SOURCE_ID, name = "CGM")
            repo.upsertMetricSeries(rows)
        }
        val first = days.first().toString()
        val last = days.last().toString()
        return ImportSummary(
            source = SOURCE_LABEL,
            counts = linkedMapOf("cgmReading" to readings.size, "metricSeries" to rows.size),
            firstDay = first,
            lastDay = last,
            message = "Imported ${readings.size} glucose readings ($first → $last).",
        )
    }
}
