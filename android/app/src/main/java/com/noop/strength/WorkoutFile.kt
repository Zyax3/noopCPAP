package com.noop.strength

import com.noop.data.LiftMuscle
import org.json.JSONArray
import org.json.JSONObject

/**
 * The workout file Claude writes for the Strength Trainer (noopCPAP fork). JSON, either one workout or
 * `{"programs": [...]}`; a pasted chat answer with a ```json fence around it is accepted too.
 *
 * ```
 * {
 *   "noopWorkout": 1,
 *   "name": "Oberkörper – Kurzhanteln 45 min",
 *   "note": "Warm-up: 5 min Seilspringen",
 *   "exercises": [
 *     { "name": "Kurzhantel-Bankdrücken", "libraryId": "db_bench_press",
 *       "sets": 3, "reps": "8-10", "weightKg": 12.5, "restSec": 90, "rpe": 8,
 *       "note": "letzter Satz 1-2 Wdh. vor Versagen",
 *       "primaryMuscle": "chest", "secondaryMuscles": ["triceps", "frontDelts"],
 *       "instructions": ["…", "…"] }
 *   ]
 * }
 * ```
 * Only `name` and `exercises[].name` are required. Muscles use NOOP's `LiftMuscle` tokens; when absent
 * they come from the built-in library. `instructions` is only needed for exercises the library lacks.
 * Pure (org.json only), so it is JVM-testable.
 */
object WorkoutFile {

    data class Item(
        val name: String,
        val sets: Int?,
        val repsLow: Int?,
        val repsHigh: Int?,
        val weightKg: Double?,
        val restSec: Int?,
        val rpe: Double?,
        val note: String?,
        val primary: LiftMuscle?,
        val secondary: List<LiftMuscle>,
        val instructions: List<String>,
    )

    data class Workout(val name: String, val note: String?, val items: List<Item>)

    data class Result(val workouts: List<Workout>, val warnings: List<String>)

    fun parse(text: String): Result {
        val warnings = ArrayList<String>()
        val start = text.indexOfFirst { it == '{' || it == '[' }
        val end = text.lastIndexOfAny(charArrayOf('}', ']'))
        if (start < 0 || end <= start) return Result(emptyList(), listOf("Kein Workout gefunden."))
        val body = text.substring(start, end + 1)
        val roots: List<JSONObject> = runCatching {
            if (body.trimStart().startsWith("[")) {
                val a = JSONArray(body); (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            } else {
                val o = JSONObject(body)
                o.optJSONArray("programs")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
                    ?: o.optJSONArray("workouts")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
                    ?: listOf(o)
            }
        }.getOrElse { return Result(emptyList(), listOf("Das ist kein gültiges JSON: ${it.message}")) }

        val workouts = roots.mapNotNull { o ->
            val name = o.optString("name").trim()
            val arr = o.optJSONArray("exercises") ?: o.optJSONArray("items")
            if (name.isEmpty() || arr == null || arr.length() == 0) {
                warnings += "Workout ohne Namen oder Übungen übersprungen."
                return@mapNotNull null
            }
            val items = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { item(it, warnings) } }
            if (items.isEmpty()) null else Workout(name, o.optString("note").trim().ifEmpty { null }, items)
        }
        return Result(workouts, warnings)
    }

    private fun item(o: JSONObject, warnings: MutableList<String>): Item? {
        val name = o.optString("name").trim()
        if (name.isEmpty()) { warnings += "Übung ohne Namen übersprungen."; return null }
        val lib = ExerciseLibrary.find(o.optString("libraryId").ifEmpty { null }) ?: ExerciseLibrary.find(name)
        val (low, high) = reps(o.opt("reps"))
        val primary = LiftMuscle.fromRaw(o.optString("primaryMuscle").ifEmpty { null }) ?: lib?.primary
        val secondary = o.optJSONArray("secondaryMuscles")?.let { a ->
            (0 until a.length()).mapNotNull { LiftMuscle.fromRaw(a.optString(it)) }
        } ?: lib?.secondary.orEmpty()
        val instructions = o.optJSONArray("instructions")?.let { a ->
            (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }
        }.orEmpty()
        if (lib == null && instructions.isEmpty()) warnings += "„$name“ ist nicht in der Bibliothek und hat keine Anleitung."
        return Item(
            name = lib?.name ?: name,
            sets = o.optInt("sets", 0).takeIf { it > 0 },
            repsLow = low,
            repsHigh = high,
            weightKg = o.optDouble("weightKg", Double.NaN).takeIf { !it.isNaN() && it >= 0 },
            restSec = o.optInt("restSec", 0).takeIf { it > 0 },
            rpe = o.optDouble("rpe", Double.NaN).takeIf { !it.isNaN() && it in 1.0..10.0 },
            note = o.optString("note").trim().ifEmpty { null },
            primary = primary,
            secondary = secondary.filter { it != primary }.distinct(),
            instructions = instructions,
        )
    }

    /** "8-10", "8–10", "10", 10, "30s" → (low, high). */
    internal fun reps(v: Any?): Pair<Int?, Int?> {
        if (v == null || v == JSONObject.NULL) return null to null
        if (v is Number) return v.toInt() to v.toInt()
        val nums = Regex("\\d+").findAll(v.toString()).map { it.value.toInt() }.toList()
        return when (nums.size) {
            0 -> null to null
            1 -> nums[0] to nums[0]
            else -> minOf(nums[0], nums[1]) to maxOf(nums[0], nums[1])
        }
    }
}
