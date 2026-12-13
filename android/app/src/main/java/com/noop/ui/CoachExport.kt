package com.noop.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.noop.BuildConfig
import com.noop.ai.AiCoach
import com.noop.analytics.CgmStats
import com.noop.analytics.LabMarkerCategory
import com.noop.analytics.OximetryStats
import com.noop.data.CgmStore
import com.noop.data.DailyMetric
import com.noop.data.OximetryStore
import com.noop.data.WhoopRepository
import com.noop.ingest.BloodPressureImporter
import com.noop.ingest.CgmImporter
import com.noop.ingest.CpapParsers
import com.noop.ingest.HealthConnectImporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Coach export (noopCPAP fork, Android-only): one JSON file with everything a coach needs — daily
 * scores, recent nights, workouts, journal, CPAP, glucose, blood pressure and oximetry — written into a
 * folder the user picks. That folder is meant to be shared to the user's own computer by a sync app
 * such as Syncthing; NOOP itself only ever writes a local file (no account, no network).
 *
 * The file is overwritten in place ([FILE_NAME]); the sync app keeps any history. It is refreshed when
 * the app comes to the foreground (after first pulling new glucose and blood-pressure readings from
 * Health Connect, if those permissions were granted), again [DELAYED_MIN] minutes later so a strap sync
 * that finished in the meantime is included, and every [PERIOD_H] hours in the background.
 */
object CoachExport {

    const val FILE_NAME = "noop-coach-export.json"
    private const val MIME = "application/json"
    private const val SCHEMA = 1

    private const val DAILY_DAYS = 120L
    private const val DETAIL_DAYS = 30L
    private const val RAW_DAYS = 14L
    private const val PERIOD_H = 3L
    private const val DELAYED_MIN = 10L
    private const val FOREGROUND_THROTTLE_MS = 15L * 60_000L

    private const val WORK_PERIODIC = "noop-coach-export"
    private const val WORK_DELAYED = "noop-coach-export-delayed"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var lastForegroundMs = 0L

    private fun activeId(context: Context): String =
        (context.applicationContext as? com.noop.NoopApplication)?.activeDeviceId?.ifEmpty { null }
            ?: WhoopRepository.WHOOP_SOURCE

    // ── Triggers ─────────────────────────────────────────────────────────────────────────────

    /** App came to the foreground: pull Health Connect, export now, and once more a little later. */
    fun onForeground(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (now - lastForegroundMs < FOREGROUND_THROTTLE_MS) return
        lastForegroundMs = now
        scope.launch {
            runCatching { syncHealthConnect(app) }
            if (CoachExportPrefs.treeUri(app) == null) return@launch
            runCatching { exportNow(app) }
            runCatching {
                WorkManager.getInstance(app).enqueueUniqueWork(
                    WORK_DELAYED,
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<CoachExportWorker>().setInitialDelay(DELAYED_MIN, TimeUnit.MINUTES).build(),
                )
            }
        }
    }

    /** Self-heal the periodic export (no-op without a folder). */
    fun reschedule(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        if (CoachExportPrefs.treeUri(context) == null) {
            wm.cancelUniqueWork(WORK_PERIODIC)
            return
        }
        wm.enqueueUniquePeriodicWork(
            WORK_PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CoachExportWorker>(PERIOD_H, TimeUnit.HOURS).build(),
        )
    }

    /** New glucose / blood-pressure readings from Health Connect, for whichever access was granted. */
    private suspend fun syncHealthConnect(context: Context) {
        if (HealthConnectImporter.sdkStatus(context) != androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE) return
        val granted = runCatching {
            HealthConnectImporter.client(context).permissionController.getGrantedPermissions()
        }.getOrDefault(emptySet())
        val repo = WhoopRepository.from(context)
        if (granted.containsAll(CgmImporter.HC_PERMISSIONS)) runCatching { CgmImporter.syncHealthConnect(context, repo) }
        if (granted.containsAll(BloodPressureImporter.HC_PERMISSIONS)) {
            runCatching { BloodPressureImporter.syncHealthConnect(context, repo) }
        }
    }

    // ── Sharing ──────────────────────────────────────────────────────────────────────────────

    /**
     * A fresh export as a file in the app cache (`exports/`, served by the app's FileProvider), for the
     * "Send to Claude" button: pull Health Connect first, refresh the folder copy too when one is set, and
     * return the file to hand to Android's share sheet.
     */
    suspend fun writeShareFile(context: Context): java.io.File {
        runCatching { syncHealthConnect(context) }
        if (CoachExportPrefs.treeUri(context) != null) runCatching { exportNow(context) }
        val json = buildJson(context).toString(1)
        val dir = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
        dir.listFiles { f -> f.name.startsWith("noop-coach-export") }?.forEach { it.delete() }
        val name = "noop-coach-export-" + LocalDate.now().toString() + ".json"
        return java.io.File(dir, name).apply { writeText(json, Charsets.UTF_8) }
    }

    /** The share intent for [file]: plain text so any chat app (the Claude app included) can take it. */
    fun shareIntent(context: Context, file: java.io.File): android.content.Intent {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            putExtra(android.content.Intent.EXTRA_SUBJECT, file.name)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return android.content.Intent.createChooser(send, null)
    }

    // ── Writing ──────────────────────────────────────────────────────────────────────────────

    /** Build and write the export into the chosen folder. False when no folder is set or writing failed. */
    suspend fun exportNow(context: Context): Boolean = mutex.withLock {
        val tree = CoachExportPrefs.treeUri(context) ?: return false
        val json = buildJson(context).toString(1)
        val ok = runCatching { writeToTree(context, tree, json.toByteArray(Charsets.UTF_8)) }.getOrDefault(false)
        if (ok) CoachExportPrefs.setLastExportMs(context, System.currentTimeMillis())
        ok
    }

    private fun writeToTree(context: Context, treeUri: Uri, bytes: ByteArray): Boolean {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val existing = resolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId),
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            var found: Uri? = null
            while (c.moveToNext()) {
                if (c.getString(1) == FILE_NAME) {
                    found = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                    break
                }
            }
            found
        }
        val target = existing ?: DocumentsContract.createDocument(
            resolver,
            DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId),
            MIME,
            FILE_NAME,
        ) ?: return false
        resolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: return false
        return true
    }

    // ── Content ──────────────────────────────────────────────────────────────────────────────

    suspend fun buildJson(context: Context): JSONObject {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val nowSec = now.toEpochSecond()
        val today = now.toLocalDate()
        val repo = WhoopRepository.from(context)
        val active = activeId(context)
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        fun t(sec: Long) = Instant.ofEpochSecond(sec).atZone(zone).format(iso)
        val dailyFrom = today.minusDays(DAILY_DAYS).toString()

        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("generatedAt", now.format(iso))
        root.put("timezone", zone.id)
        root.put("appVersion", BuildConfig.VERSION_NAME)
        root.put("activeDevice", active)

        // Daily scores and vitals (merged imported + on-device), oldest first.
        val days: List<DailyMetric> = runCatching { repo.daysMerged(active) }.getOrDefault(emptyList())
        root.put("daily", JSONArray().apply {
            days.filter { it.day >= dailyFrom }.forEach { put(dailyJson(it)) }
        })
        root.put("coachContext", runCatching { AiCoach(repo, { active }).buildContext(days) }.getOrDefault(""))

        // Recent nights with stage data.
        val detailFrom = nowSec - DETAIL_DAYS * 86_400
        root.put("sleeps", JSONArray().apply {
            runCatching { repo.sleepSessionsMerged(active, detailFrom, nowSec) }.getOrDefault(emptyList()).forEach { s ->
                put(JSONObject().apply {
                    put("start", t(s.startTsAdjusted ?: s.startTs))
                    put("end", t(s.endTs))
                    put("device", s.deviceId)
                    s.efficiency?.let { put("efficiency", r1(it)) }
                    s.restingHr?.let { put("restingHr", it) }
                    s.avgHrv?.let { put("hrv", r1(it)) }
                    s.stagesJSON?.let { put("stages", it) }
                })
            }
        })

        root.put("workouts", JSONArray().apply {
            runCatching { AiCoach(repo, { active }).visibleWorkoutRows(detailFrom, nowSec) }.getOrDefault(emptyList()).forEach { w ->
                put(JSONObject().apply {
                    put("start", t(w.startTs))
                    put("end", t(w.endTs))
                    put("sport", w.sport)
                    put("source", w.source)
                    w.durationS?.let { put("durationMin", r1(it / 60.0)) }
                    w.energyKcal?.let { put("kcal", it.roundToInt()) }
                    w.avgHr?.let { put("avgHr", it) }
                    w.maxHr?.let { put("maxHr", it) }
                    w.strain?.let { put("strain", r1(it)) }
                    w.distanceM?.let { put("distanceKm", r2(it / 1000.0)) }
                    w.notes?.let { put("notes", it) }
                })
            }
        })

        val journalFrom = today.minusDays(60).toString()
        root.put("journal", JSONArray().apply {
            listOf(WhoopRepository.WHOOP_SOURCE, "noop-journal").forEach { id ->
                runCatching { repo.journal(id, journalFrom, today.toString()) }.getOrDefault(emptyList()).forEach { j ->
                    put(JSONObject().apply {
                        put("day", j.day)
                        put("question", j.question)
                        put("yes", j.answeredYes)
                        j.notes?.let { put("notes", it) }
                    })
                }
            }
        })

        // Daily series from the fork's sources and NOOP's own computed scores.
        val seriesSources = linkedSetOf(
            CpapParsers.SOURCE_ID, CgmStats.SOURCE_ID, OximetryStats.SOURCE_ID,
            "$active-noop", "${WhoopRepository.WHOOP_SOURCE}-noop",
        )
        root.put("series", JSONObject().apply {
            for (source in seriesSources) {
                val keys = runCatching { repo.metricKeys(source) }.getOrDefault(emptyList())
                if (keys.isEmpty()) continue
                put(source, JSONObject().apply {
                    for (key in keys) {
                        val rows = runCatching { repo.metricSeries(source, key, dailyFrom, "9999-12-31") }.getOrDefault(emptyList())
                        if (rows.isEmpty()) continue
                        put(key, JSONObject().apply { rows.forEach { put(it.day, it.value) } })
                    }
                })
            }
        })

        // Lab Book: blood pressure (incl. OMRON via Health Connect), body measurements, blood panel.
        root.put("labMarkers", JSONArray().apply {
            val seen = HashSet<String>()
            for (id in linkedSetOf(active, WhoopRepository.WHOOP_SOURCE)) {
                for (cat in LabMarkerCategory.values()) {
                    runCatching { repo.labMarkersByCategory(id, cat.raw) }.getOrDefault(emptyList()).forEach { m ->
                        if (!seen.add(m.id)) return@forEach
                        put(JSONObject().apply {
                            put("marker", m.markerKey)
                            put("category", m.category)
                            put("takenAt", t(m.takenAt))
                            m.value?.let { put("value", it) }
                            m.valueText?.let { put("text", it) }
                            put("unit", m.unit)
                            put("source", m.source)
                            m.note?.let { put("note", it) }
                        })
                    }
                }
            }
        })

        // Raw glucose, last two weeks: [epochSec, mg/dL].
        val rawFrom = nowSec - RAW_DAYS * 86_400
        root.put("glucose", JSONArray().apply {
            runCatching { CgmStore.get(context).range(rawFrom, nowSec) }.getOrDefault(emptyList()).forEach {
                put(JSONArray().put(it.epochSec).put(r1(it.mgdl)))
            }
        })

        // Oximetry per minute, last two weeks: [minuteEpochSec, lowest SpO2, mean SpO2, mean pulse].
        root.put("oximetryPerMinute", JSONArray().apply {
            val samples = runCatching { OximetryStore.get(context).range(rawFrom, nowSec) }.getOrDefault(emptyList())
            samples.groupBy { it.epochSec / 60 }.toSortedMap().forEach { (minute, list) ->
                val spo2 = list.mapNotNull { it.spo2 }
                if (spo2.isEmpty()) return@forEach
                val hr = list.mapNotNull { it.hr }
                put(JSONArray().put(minute * 60).put(spo2.min()).put(r1(spo2.average()))
                    .put(if (hr.isEmpty()) JSONObject.NULL else r1(hr.average())))
            }
        })
        // Strength Trainer: equipment, saved workouts, and the last 60 days of sessions with every set.
        root.put("strength", runCatching {
            val store = com.noop.strength.LiftStore.of(context)
            JSONObject().apply {
                put("equipment", JSONArray(com.noop.strength.StrengthPrefs.equipment(context).map { it.label }))
                put("workouts", JSONArray().apply {
                    store.programs().forEach { p ->
                        put(JSONObject().apply {
                            put("name", p.name)
                            put("lastUsed", t(p.updatedAt))
                            put("exercises", JSONArray().apply {
                                store.items(p.id).forEach { i ->
                                    put(JSONObject().apply {
                                        put("name", i.exercise)
                                        i.targetSets?.let { put("sets", it) }
                                        i.targetRepsLow?.let { put("repsLow", it) }
                                        i.targetRepsHigh?.let { put("repsHigh", it) }
                                        i.targetWeightKg?.let { put("weightKg", it) }
                                        i.restSec?.let { put("restSec", it) }
                                    })
                                }
                            })
                        })
                    }
                })
                put("sessions", JSONArray().apply {
                    store.sessionsBetween(nowSec - 60L * 86_400, nowSec).forEach { s ->
                        put(JSONObject().apply {
                            put("start", t(s.startTs))
                            s.endTs?.let { put("durationMin", (it - s.startTs) / 60) }
                            s.programName?.let { put("workout", it) }
                            s.sessionRpe?.let { put("rpe", it) }
                            put("sets", JSONArray().apply {
                                store.sets(s.id).forEach { x ->
                                    put(JSONArray().put(x.exercise).put(x.setIndex)
                                        .put(x.weightKg ?: JSONObject.NULL).put(x.reps ?: JSONObject.NULL))
                                }
                            })
                        })
                    }
                })
            }
        }.getOrDefault(JSONObject()))
        return root
    }

    private fun dailyJson(d: DailyMetric) = JSONObject().apply {
        put("day", d.day)
        d.recovery?.let { put("recovery", r1(it)) }
        d.strain?.let { put("strain", r1(it)) }
        d.totalSleepMin?.let { put("sleepMin", r1(it)) }
        d.efficiency?.let { put("efficiency", r1(it)) }
        d.deepMin?.let { put("deepMin", r1(it)) }
        d.remMin?.let { put("remMin", r1(it)) }
        d.lightMin?.let { put("lightMin", r1(it)) }
        d.disturbances?.let { put("disturbances", it) }
        d.restingHr?.let { put("restingHr", it) }
        d.avgHrv?.let { put("hrv", r1(it)) }
        d.avgSdnn?.let { put("sdnn", r1(it)) }
        d.spo2Pct?.let { put("spo2", r1(it)) }
        d.respRateBpm?.let { put("respRate", r1(it)) }
        d.skinTempDevC?.let { put("skinTempDev", r2(it)) }
        d.skinTempC?.let { put("skinTempC", r2(it)) }
        d.steps?.let { put("steps", it) }
        d.activeKcalEst?.let { put("kcalEst", it.roundToInt()) }
        d.exerciseCount?.let { put("workouts", it) }
    }

    private fun r1(v: Double) = (v * 10).roundToInt() / 10.0
    private fun r2(v: Double) = (v * 100).roundToInt() / 100.0

    /** Today's date in the device zone (for the UI's "last export" line). */
    fun describeLast(context: Context): String? {
        val ms = CoachExportPrefs.lastExportMs(context).takeIf { it > 0 } ?: return null
        val z = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        val day = if (z.toLocalDate() == LocalDate.now()) "" else z.format(DateTimeFormatter.ofPattern("dd.MM. "))
        return day + z.format(DateTimeFormatter.ofPattern("HH:mm"))
    }
}

/** One background export (periodic or the delayed follow-up after foregrounding). */
class CoachExportWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (CoachExportPrefs.treeUri(applicationContext) == null) return Result.success()
        return if (CoachExport.exportNow(applicationContext)) Result.success() else Result.retry()
    }
}

/** The chosen export folder and the last successful export time. */
object CoachExportPrefs {
    private const val FILE = "noop_coach_export"
    private fun p(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun treeUri(c: Context): Uri? = p(c).getString("tree_uri", null)?.let(Uri::parse)
    fun setTreeUri(c: Context, uri: Uri?) = p(c).edit().putString("tree_uri", uri?.toString()).apply()
    fun lastExportMs(c: Context): Long = p(c).getLong("last_ms", 0L)
    fun setLastExportMs(c: Context, ms: Long) = p(c).edit().putLong("last_ms", ms).apply()
}
