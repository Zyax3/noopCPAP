package com.noop.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime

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
 * "carbs_g":60,"protein_g":20,"fat_g":15,"kcal":480,"note":"…"}]}`. Only `time` and `title` are required.
 */
object MealLog {

    const val FILE_NAME = "noop-meals.json"
    private const val PREF_SEEN_MS = "meals_seen_ms"

    @Volatile private var cached: List<Meal>? = null

    /** Take over a changed file from the sync folder. Blocking; call off the main thread. True when it changed. */
    @Synchronized
    fun sync(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences("noop_meals", Context.MODE_PRIVATE)
        val entry = SyncFolder.find(context, FILE_NAME) ?: return false
        if (entry.lastModifiedMs == prefs.getLong(PREF_SEEN_MS, -1L)) return false
        val text = SyncFolder.readText(context, entry) ?: return false
        val meals = parse(text) ?: return false   // half-written or not ours: keep what we have, retry next time
        localFile(context).writeText(text)
        cached = meals
        prefs.edit().putLong(PREF_SEEN_MS, entry.lastModifiedMs).apply()
        return true
    }

    /** Every logged meal, oldest first. Blocking on first use. */
    fun all(context: Context): List<Meal> = cached ?: synchronized(this) {
        cached ?: (runCatching { parse(localFile(context).readText()) }.getOrNull() ?: emptyList()).also { cached = it }
    }

    fun between(context: Context, fromSec: Long, toSec: Long): List<Meal> =
        all(context).filter { it.epochSec in fromSec..toSec }

    /** Null when [text] is not a meal log. Single entries without a valid time or title are skipped. */
    internal fun parse(text: String): List<Meal>? {
        val array = runCatching { JSONObject(text).getJSONArray("meals") }.getOrNull() ?: return null
        return array.objects().mapNotNull(::meal).sortedBy { it.epochSec }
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
