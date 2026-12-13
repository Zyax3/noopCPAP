package com.noop.strength

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small per-device settings for the Strength Trainer (noopCPAP fork): the equipment the user has (shown
 * in the coach export so Claude can plan around it) and instructions that came with workout files for
 * exercises the built-in library does not know.
 */
object StrengthPrefs {
    private const val FILE = "noop_strength"
    private fun p(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun equipment(c: Context): Set<Equipment> =
        p(c).getStringSet("equipment", emptySet()).orEmpty().mapNotNull { n -> Equipment.values().firstOrNull { it.name == n } }.toSet()

    fun setEquipment(c: Context, set: Set<Equipment>) =
        p(c).edit().putStringSet("equipment", set.map { it.name }.toSet()).apply()

    private fun instructionsJson(c: Context): JSONObject =
        runCatching { JSONObject(p(c).getString("instructions", "{}") ?: "{}") }.getOrDefault(JSONObject())

    fun customInstructions(c: Context, exercise: String): List<String> =
        instructionsJson(c).optJSONArray(exercise)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()

    fun saveInstructions(c: Context, exercise: String, steps: List<String>) {
        if (steps.isEmpty()) return
        val o = instructionsJson(c)
        o.put(exercise, JSONArray(steps))
        p(c).edit().putString("instructions", o.toString()).apply()
    }
}

/** Import a workout file (or pasted text) into the Strength Trainer. Call off the main thread. */
object WorkoutImport {
    data class Outcome(val programIds: List<String>, val names: List<String>, val warnings: List<String>)

    fun import(context: Context, text: String): Outcome {
        val parsed = WorkoutFile.parse(text)
        val store = LiftStore.of(context)
        val ids = parsed.workouts.map { w ->
            w.items.forEach { StrengthPrefs.saveInstructions(context, it.name, it.instructions) }
            store.insertProgram(w)
        }
        return Outcome(ids, parsed.workouts.map { it.name }, parsed.warnings)
    }
}
