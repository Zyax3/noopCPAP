package com.noop.ingest

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.noop.analytics.LabBookProjection
import com.noop.analytics.LabMarkerCategory
import com.noop.data.ImportSummary
import com.noop.data.LabMarkerRow
import com.noop.data.WhoopRepository
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Blood pressure from Health Connect (noopCPAP fork, Android-only) — e.g. an OMRON X7 Smart synced by the
 * OMRON connect app, which writes each reading as a `BloodPressureRecord` and its pulse as a
 * `HeartRateRecord` at the same instant.
 *
 * Readings land in the Lab Book's existing blood-pressure markers (bp_systolic / bp_diastolic /
 * resting_pulse) under the canonical strap id, exactly where a hand-entered reading goes, so the Lab
 * Book list, its trend and the coach all see them. Pulse is matched from the SAME app's heart-rate data
 * within [PULSE_MATCH_SEC] of the reading, so NOOP's own strap heart rate is never mistaken for it.
 * Re-syncing is idempotent: the row key is (marker, instant, source).
 */
object BloodPressureImporter {

    const val SOURCE_ID = "health-connect-bp"
    const val SOURCE_LABEL = "Blood pressure"
    private const val DEVICE_ID = "my-whoop"
    private const val FIRST_SYNC_DAYS = 365L
    const val PULSE_MATCH_SEC = 120L

    val HC_PERMISSIONS: Set<String> = setOf(
        HealthPermission.getReadPermission(BloodPressureRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
    )

    data class Reading(val epochSec: Long, val systolic: Int, val diastolic: Int, val pulse: Int?, val app: String)

    /** Pure: the pulse sample closest to [atSec] within [PULSE_MATCH_SEC], or null. */
    fun matchPulse(atSec: Long, pulses: List<Pair<Long, Int>>): Int? =
        pulses.filter { abs(it.first - atSec) <= PULSE_MATCH_SEC }
            .minByOrNull { abs(it.first - atSec) }?.second

    /** Pure: the Lab Book rows for one reading (two or three markers sharing one instant). */
    fun rowsFor(r: Reading, zone: ZoneId): List<LabMarkerRow> {
        val day = Instant.ofEpochSecond(r.epochSec).atZone(zone).toLocalDate().toString()
        val note = appLabel(r.app)
        fun row(key: String, value: Int, unit: String) = LabMarkerRow(
            id = "$key-${r.epochSec}-hc",
            deviceId = DEVICE_ID,
            markerKey = key,
            category = LabMarkerCategory.BLOOD_PRESSURE.raw,
            day = day,
            takenAt = r.epochSec,
            value = value.toDouble(),
            valueText = null,
            unit = unit,
            source = SOURCE_ID,
            note = note,
            referenceText = null,
        )
        return listOfNotNull(
            row(LabBookProjection.BP_SYSTOLIC_KEY, r.systolic, "mmHg"),
            row(LabBookProjection.BP_DIASTOLIC_KEY, r.diastolic, "mmHg"),
            r.pulse?.let { row("resting_pulse", it, "bpm") },
        )
    }

    fun appLabel(pkg: String): String = when {
        pkg.contains("omron", ignoreCase = true) -> "OMRON connect"
        pkg.isBlank() -> "Health Connect"
        else -> pkg
    }

    suspend fun syncHealthConnect(context: Context, repo: WhoopRepository): ImportSummary {
        if (HealthConnectImporter.sdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect is not available on this phone.")
        }
        val client = HealthConnectImporter.client(context)
        val latest = repo.labMarkersByKey(DEVICE_ID, LabBookProjection.BP_SYSTOLIC_KEY)
            .filter { it.source == SOURCE_ID }.maxOfOrNull { it.takenAt }
        val from = latest?.let { Instant.ofEpochSecond(it - 86_400) }
            ?: Instant.now().minusSeconds(FIRST_SYNC_DAYS * 86_400)

        val bp = ArrayList<BloodPressureRecord>()
        try {
            var token: String? = null
            do {
                val resp = client.readRecords(
                    ReadRecordsRequest(
                        recordType = BloodPressureRecord::class,
                        timeRangeFilter = TimeRangeFilter.after(from),
                        pageSize = 1000,
                        pageToken = token,
                    ),
                )
                bp += resp.records
                token = resp.pageToken
            } while (token != null)
        } catch (e: SecurityException) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect blood-pressure access not granted.")
        } catch (e: Exception) {
            return ImportSummary.failure(SOURCE_LABEL, "Health Connect read failed: ${e.message}")
        }
        if (bp.isEmpty()) {
            // A read that worked and found nothing: a zero count, unlike the empty counts of a failure.
            return ImportSummary(
                source = SOURCE_LABEL,
                counts = mapOf("labMarker" to 0),
                message = "No new blood-pressure readings in Health Connect. In OMRON connect, turn on Health Connect sharing.",
            )
        }

        // Pulse from the same apps that wrote the readings, around the readings' time span.
        val origins = bp.map { it.metadata.dataOrigin.packageName }.filter { it.isNotBlank() }.toSet()
        val pulsesByApp = HashMap<String, MutableList<Pair<Long, Int>>>()
        if (origins.isNotEmpty()) {
            runCatching {
                val start = bp.minOf { it.time }.minusSeconds(PULSE_MATCH_SEC)
                val end = bp.maxOf { it.time }.plusSeconds(PULSE_MATCH_SEC)
                var token: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = HeartRateRecord::class,
                            timeRangeFilter = TimeRangeFilter.between(start, end),
                            dataOriginFilter = origins.map { DataOrigin(it) }.toSet(),
                            pageSize = 1000,
                            pageToken = token,
                        ),
                    )
                    for (rec in resp.records) {
                        val list = pulsesByApp.getOrPut(rec.metadata.dataOrigin.packageName) { ArrayList() }
                        rec.samples.forEach { s -> list += s.time.epochSecond to s.beatsPerMinute.toInt() }
                    }
                    token = resp.pageToken
                } while (token != null)
            }
        }

        val zone = ZoneId.systemDefault()
        val readings = bp.mapNotNull { r ->
            val sys = r.systolic.inMillimetersOfMercury.roundToInt()
            val dia = r.diastolic.inMillimetersOfMercury.roundToInt()
            if (sys !in 50..300 || dia !in 20..200) return@mapNotNull null
            val app = r.metadata.dataOrigin.packageName
            val t = r.time.epochSecond
            Reading(t, sys, dia, matchPulse(t, pulsesByApp[app].orEmpty())?.takeIf { it in 25..250 }, app)
        }
        val rows = readings.flatMap { rowsFor(it, zone) }
        repo.upsertLabMarkers(rows)
        val days = readings.map { Instant.ofEpochSecond(it.epochSec).atZone(zone).toLocalDate().toString() }.sorted()
        return ImportSummary(
            source = SOURCE_LABEL,
            counts = linkedMapOf("labMarker" to rows.size),
            firstDay = days.firstOrNull(),
            lastDay = days.lastOrNull(),
            message = "Imported ${readings.size} blood-pressure reading${if (readings.size == 1) "" else "s"}" +
                (if (days.isNotEmpty()) " (${days.first()} → ${days.last()})." else "."),
        )
    }
}
