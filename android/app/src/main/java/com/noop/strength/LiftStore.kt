package com.noop.strength

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.noop.data.LiftMuscle
import com.noop.data.LiftProgramItemRow
import com.noop.data.LiftProgramRow
import com.noop.data.LiftSessionRow
import com.noop.data.LiftSetEntity
import com.noop.data.WhoopDatabase
import java.util.UUID

/**
 * Reads and writes the Lift Log tables that already exist in NOOP's Room schema (liftProgram,
 * liftProgramItem, liftSession, liftSet, liftExercise) for the fork's Strength Trainer. Plain SQL through
 * Room's open helper, so the fork adds no DAO and no migration; the rows keep the shape Apple's Lift Log
 * writes, so a `.noopbak` carries them across. Call off the main thread.
 */
class LiftStore private constructor(private val db: SupportSQLiteDatabase) {

    companion object {
        const val DEVICE = "my-whoop"
        const val SPORT = "Strength"

        fun of(context: Context) = LiftStore(WhoopDatabase.get(context).openHelper.writableDatabase)

        fun newId(): String = UUID.randomUUID().toString()
    }

    // ── Programs ─────────────────────────────────────────────────────────────────────────────

    fun programs(): List<LiftProgramRow> = query(
        "SELECT id, deviceId, name, note, createdAt, updatedAt, archived FROM liftProgram " +
            "WHERE deviceId = ? AND archived = 0 ORDER BY updatedAt DESC", DEVICE,
    ) { c ->
        LiftProgramRow(c.getString(0), c.getString(1), c.getString(2), c.str(3), c.getLong(4), c.getLong(5), c.getInt(6) != 0)
    }

    fun program(id: String): LiftProgramRow? = programs().firstOrNull { it.id == id }

    fun items(programId: String): List<LiftProgramItemRow> = query(
        "SELECT id, deviceId, programId, ord, exercise, targetSets, targetRepsLow, targetRepsHigh, targetRpe, " +
            "targetWeightKg, restSec, note FROM liftProgramItem WHERE programId = ? ORDER BY ord", programId,
    ) { c ->
        LiftProgramItemRow(
            id = c.getString(0), deviceId = c.getString(1), programId = c.getString(2), ord = c.getInt(3),
            exercise = c.getString(4), targetSets = c.int(5), targetRepsLow = c.int(6), targetRepsHigh = c.int(7),
            targetRpe = c.dbl(8), targetWeightKg = c.dbl(9), restSec = c.int(10), note = c.str(11),
        )
    }

    /** Write a workout from a [WorkoutFile] as a new program, with its exercises; returns the program id. */
    fun insertProgram(w: WorkoutFile.Workout, nowSec: Long = System.currentTimeMillis() / 1000): String {
        val pid = newId()
        db.beginTransaction()
        try {
            db.insert("liftProgram", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
                put("id", pid); put("deviceId", DEVICE); put("name", w.name); put("note", w.note)
                put("createdAt", nowSec); put("updatedAt", nowSec); put("archived", 0)
            })
            w.items.forEachIndexed { i, it ->
                db.insert("liftProgramItem", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
                    put("id", newId()); put("deviceId", DEVICE); put("programId", pid); put("ord", i)
                    put("exercise", it.name); put("targetSets", it.sets); put("targetRepsLow", it.repsLow)
                    put("targetRepsHigh", it.repsHigh); put("targetRpe", it.rpe); put("targetWeightKg", it.weightKg)
                    put("restSec", it.restSec); put("note", it.note)
                })
                upsertExercise(it.name, it.primary, it.secondary, nowSec)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return pid
    }

    fun archiveProgram(id: String) {
        db.update("liftProgram", SQLiteDatabase.CONFLICT_NONE, ContentValues().apply { put("archived", 1) }, "id = ?", arrayOf(id))
    }

    fun touchProgram(id: String, nowSec: Long) {
        db.update("liftProgram", SQLiteDatabase.CONFLICT_NONE, ContentValues().apply { put("updatedAt", nowSec) }, "id = ?", arrayOf(id))
    }

    // ── Exercises ────────────────────────────────────────────────────────────────────────────

    /** The muscles stored for [name] (from a workout file), if any. */
    fun exerciseMuscles(name: String): Pair<LiftMuscle?, List<LiftMuscle>>? = query(
        "SELECT primaryMuscle, secondaryMuscles FROM liftExercise WHERE deviceId = ? AND name = ?", DEVICE, name,
    ) { c -> LiftMuscle.fromRaw(c.str(0)) to LiftMuscle.decodeList(c.str(1)) }.firstOrNull()

    private fun upsertExercise(name: String, primary: LiftMuscle?, secondary: List<LiftMuscle>, nowSec: Long) {
        val existing = query("SELECT id FROM liftExercise WHERE deviceId = ? AND name = ?", DEVICE, name) { it.getString(0) }.firstOrNull()
        val cv = ContentValues().apply {
            put("deviceId", DEVICE); put("name", name); put("primaryMuscle", primary?.name)
            put("secondaryMuscles", LiftMuscle.encodeList(secondary, primary)); put("lastUsedTs", nowSec)
        }
        if (existing == null) {
            cv.put("id", newId()); cv.put("createdAt", nowSec)
            db.insert("liftExercise", SQLiteDatabase.CONFLICT_IGNORE, cv)
        } else {
            db.update("liftExercise", SQLiteDatabase.CONFLICT_NONE, cv, "id = ?", arrayOf(existing))
        }
    }

    // ── Sessions and sets ────────────────────────────────────────────────────────────────────

    private val sessionCols = "id, deviceId, startTs, endTs, sport, programId, programName, sessionRpe, note"
    private fun session(c: Cursor) = LiftSessionRow(
        c.getString(0), c.getString(1), c.getLong(2), c.long(3), c.getString(4), c.str(5), c.str(6), c.dbl(7), c.str(8),
    )

    fun startSession(startTs: Long, program: LiftProgramRow?): LiftSessionRow {
        val row = LiftSessionRow(newId(), DEVICE, startTs, null, SPORT, program?.id, program?.name)
        db.insert("liftSession", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("id", row.id); put("deviceId", DEVICE); put("startTs", startTs); putNull("endTs")
            put("sport", SPORT); put("programId", row.programId); put("programName", row.programName)
        })
        program?.let { touchProgram(it.id, startTs) }
        return row
    }

    fun runningSession(): LiftSessionRow? =
        query("SELECT $sessionCols FROM liftSession WHERE deviceId = ? AND endTs IS NULL ORDER BY startTs DESC LIMIT 1", DEVICE, map = ::session).firstOrNull()

    fun finishSession(id: String, endTs: Long, rpe: Double?) {
        db.update("liftSession", SQLiteDatabase.CONFLICT_NONE, ContentValues().apply {
            put("endTs", endTs); put("sessionRpe", rpe)
        }, "id = ?", arrayOf(id))
    }

    fun deleteSession(id: String) {
        db.delete("liftSet", "sessionId = ?", arrayOf(id))
        db.delete("liftSession", "id = ?", arrayOf(id))
    }

    fun recentSessions(limit: Int = 30): List<LiftSessionRow> =
        query("SELECT $sessionCols FROM liftSession WHERE deviceId = ? AND endTs IS NOT NULL ORDER BY startTs DESC LIMIT $limit", DEVICE, map = ::session)

    fun sessionsBetween(fromSec: Long, toSec: Long): List<LiftSessionRow> =
        query("SELECT $sessionCols FROM liftSession WHERE deviceId = ? AND endTs IS NOT NULL AND startTs BETWEEN ? AND ? ORDER BY startTs",
            DEVICE, fromSec.toString(), toSec.toString(), map = ::session)

    private val setCols = "id, deviceId, sessionId, ord, exercise, primaryMuscle, secondaryMuscles, setIndex, weightKg, reps, rpe, isWarmup, startTs, endTs, restSec, note"
    private fun setRow(c: Cursor) = LiftSetEntity(
        id = c.getString(0), deviceId = c.getString(1), sessionId = c.getString(2), ord = c.getInt(3), exercise = c.getString(4),
        primaryMuscle = c.str(5), secondaryMuscles = c.str(6), setIndex = c.getInt(7), weightKg = c.dbl(8), reps = c.int(9),
        rpe = c.dbl(10), isWarmup = c.getInt(11) != 0, startTs = c.long(12), endTs = c.long(13), restSec = c.int(14), note = c.str(15),
    )

    fun sets(sessionId: String): List<LiftSetEntity> =
        query("SELECT $setCols FROM liftSet WHERE sessionId = ? ORDER BY ord", sessionId, map = ::setRow)

    fun insertSet(s: LiftSetEntity) {
        db.insert("liftSet", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("id", s.id); put("deviceId", s.deviceId); put("sessionId", s.sessionId); put("ord", s.ord)
            put("exercise", s.exercise); put("primaryMuscle", s.primaryMuscle); put("secondaryMuscles", s.secondaryMuscles)
            put("setIndex", s.setIndex); put("weightKg", s.weightKg); put("reps", s.reps); put("rpe", s.rpe)
            put("isWarmup", if (s.isWarmup) 1 else 0); put("startTs", s.startTs); put("endTs", s.endTs)
            put("restSec", s.restSec); put("note", s.note)
        })
    }

    fun deleteSet(id: String) { db.delete("liftSet", "id = ?", arrayOf(id)) }

    /** The sets of [exercise] from the most recent finished session before [beforeTs]. */
    fun lastPerformance(exercise: String, beforeTs: Long): List<LiftSetEntity> {
        val sid = query(
            "SELECT s.sessionId FROM liftSet s JOIN liftSession x ON x.id = s.sessionId " +
                "WHERE s.deviceId = ? AND s.exercise = ? AND x.endTs IS NOT NULL AND x.startTs < ? ORDER BY x.startTs DESC LIMIT 1",
            DEVICE, exercise, beforeTs.toString(),
        ) { it.getString(0) }.firstOrNull() ?: return emptyList()
        return sets(sid).filter { it.exercise == exercise }
    }

    /** Every logged set of [exercise], oldest first (for bests and history). */
    fun history(exercise: String): List<LiftSetEntity> =
        query("SELECT $setCols FROM liftSet WHERE deviceId = ? AND exercise = ? ORDER BY COALESCE(endTs, 0)", DEVICE, exercise, map = ::setRow)

    // ── Cursor helpers ───────────────────────────────────────────────────────────────────────

    private fun <T> query(sql: String, vararg args: String, map: (Cursor) -> T): List<T> {
        val out = ArrayList<T>()
        db.query(sql, args).use { c -> while (c.moveToNext()) out += map(c) }
        return out
    }

    private fun Cursor.str(i: Int): String? = if (isNull(i)) null else getString(i)
    private fun Cursor.int(i: Int): Int? = if (isNull(i)) null else getInt(i)
    private fun Cursor.long(i: Int): Long? = if (isNull(i)) null else getLong(i)
    private fun Cursor.dbl(i: Int): Double? = if (isNull(i)) null else getDouble(i)
}
