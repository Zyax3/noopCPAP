package com.noop.data

import android.content.Context
import com.noop.analytics.MealStats
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** One logged meal, snack or drink. Nutrients are estimates and may be missing. */
data class Meal(
    val epochSec: Long,
    val title: String,
    val details: String? = null,
    val carbsG: Double? = null,
    val proteinG: Double? = null,
    val fatG: Double? = null,
    val kcal: Double? = null,
    val note: String? = null,
)

/**
 * The meal log (noopCPAP fork, Android-only): `noop-meals.json` in the [SyncFolder], written on the
 * computer from meal photos. That file is the only source: every change to it replaces the copy NOOP
 * keeps in its private storage, so a corrected or deleted meal is corrected or deleted here too.
 *
 * Format: `{"schema":1,"meals":[{"time":"2026-01-31T12:30:00+01:00","title":"…","details":"…",
 * "carbs_g":60,"protein_g":20,"fat_g":15,"kcal":480,"note":"…"}],"complete_days":["2026-01-31"]}`.
 * Only `time` and `title` are required. `complete_days` lists the days on which everything eaten was logged;
 * only those get daily sums in Explore and Compare (see [MealStats]).
 */
object MealLog {

    const val FILE_NAME = "noop-meals.json"
    /** Renamed whenever [refresh] starts storing something new, so a file it already saw is read once more. */
    private const val PREF_SEEN_MS = "meals_seen_ms_v2"

    /** What the file holds; [meals] oldest first. */
    data class Contents(val meals: List<Meal> = emptyList(), val completeDays: Set<LocalDate> = emptySet())

    private val refreshing = Mutex()
    @Volatile private var cached: Contents? = null

    /**
     * Take over a changed file from the sync folder and store its daily sums. Call off the main thread.
     * False when the folder holds a changed file that could not be read.
     */
    suspend fun refresh(context: Context, repo: WhoopRepository): Boolean = refreshing.withLock {
        val prefs = context.applicationContext.getSharedPreferences("noop_meals", Context.MODE_PRIVATE)
        val entry = SyncFolder.find(context, FILE_NAME) ?: return@withLock true
        if (entry.lastModifiedMs == prefs.getLong(PREF_SEEN_MS, -1L)) return@withLock true
        val text = SyncFolder.readText(context, entry) ?: return@withLock false
        val contents = parse(text) ?: return@withLock false   // half-written or not ours: keep what we have, retry next time
        localFile(context).writeText(text)
        cached = contents
        for (key in MealStats.KEYS) repo.deleteMetricSeries(MealStats.SOURCE_ID, key)
        val rows = MealStats.dailyRows(contents.meals, contents.completeDays, ZoneId.systemDefault())
        if (rows.isNotEmpty()) {
            repo.upsertDevice(MealStats.SOURCE_ID, name = "Meal log")
            repo.upsertMetricSeries(rows)
        }
        prefs.edit().putLong(PREF_SEEN_MS, entry.lastModifiedMs).apply()
        true
    }

    /** Everything logged. Blocking on first use. */
    fun contents(context: Context): Contents = cached ?: synchronized(this) {
        cached ?: (runCatching { parse(localFile(context).readText()) }.getOrNull() ?: Contents()).also { cached = it }
    }

    fun between(context: Context, fromSec: Long, toSec: Long): List<Meal> =
        contents(context).meals.filter { it.epochSec in fromSec..toSec }

    /** Null when [text] is not a meal log. Single entries without a valid time or title are skipped. */
    internal fun parse(text: String): Contents? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val meals = root.optJSONArray("meals") ?: return null
        val days = root.optJSONArray("complete_days")
        return Contents(
            meals = meals.objects().mapNotNull(::meal).sortedBy { it.epochSec },
            completeDays = (0 until (days?.length() ?: 0))
                .mapNotNull { i -> runCatching { LocalDate.parse(days!!.getString(i)) }.getOrNull() }.toSet(),
        )
    }

    private fun meal(o: JSONObject): Meal? {
        val time = runCatching { OffsetDateTime.parse(o.getString("time")).toEpochSecond() }.getOrNull() ?: return null
        val title = o.text("title") ?: return null
        return Meal(
            epochSec = time,
            title = title,
            details = o.text("details"),
            carbsG = o.amount("carbs_g"),
            proteinG = o.amount("protein_g"),
            fatG = o.amount("fat_g"),
            kcal = o.amount("kcal"),
            note = o.text("note"),
        )
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).trim().ifEmpty { null }

    private fun JSONObject.amount(key: String): Double? =
        optDouble(key, Double.NaN).takeIf { it.isFinite() && it >= 0 }

    private fun localFile(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)
}
