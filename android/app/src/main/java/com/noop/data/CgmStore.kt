package com.noop.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.noop.ingest.CgmParsers.Reading

/**
 * Raw CGM readings (noopCPAP fork, Android-only).
 *
 * Kept in its OWN small SQLite file (`noop_cgm.db`) instead of the Room [WhoopDatabase], so the fork
 * adds no Room migration and never touches the upstream schema or the `.noopbak` contract. One row per
 * reading, keyed by epoch second; re-importing the same export or re-syncing Health Connect overwrites
 * in place. Daily roll-ups go to the shared `metricSeries` table separately (see CgmStats).
 * Note: these raw readings are not part of NOOP's backup file.
 */
class CgmStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE glucose (ts INTEGER PRIMARY KEY NOT NULL, mgdl REAL NOT NULL, source TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Insert or overwrite [readings]; returns how many rows were written. */
    fun upsert(readings: List<Reading>, source: String): Int {
        if (readings.isEmpty()) return 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues(3)
            for (r in readings) {
                cv.clear()
                cv.put("ts", r.epochSec)
                cv.put("mgdl", r.mgdl)
                cv.put("source", source)
                db.insertWithOnConflict("glucose", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return readings.size
    }

    /** Readings with fromSec ≤ ts ≤ toSec, oldest first. */
    fun range(fromSec: Long, toSec: Long): List<Reading> {
        val out = ArrayList<Reading>()
        readableDatabase.rawQuery(
            "SELECT ts, mgdl FROM glucose WHERE ts BETWEEN ? AND ? ORDER BY ts",
            arrayOf(fromSec.toString(), toSec.toString()),
        ).use { c -> while (c.moveToNext()) out.add(Reading(c.getLong(0), c.getDouble(1))) }
        return out
    }

    fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM glucose", null)
        .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun isEmpty(): Boolean = readableDatabase.rawQuery("SELECT 1 FROM glucose LIMIT 1", null).use { !it.moveToFirst() }

    /** Newest reading time (epoch s), or null when empty. */
    fun latestTs(): Long? = readableDatabase.rawQuery("SELECT MAX(ts) FROM glucose", null)
        .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }

    companion object {
        private const val DB_NAME = "noop_cgm.db"
        private const val DB_VERSION = 1

        @Volatile private var instance: CgmStore? = null

        fun get(context: Context): CgmStore =
            instance ?: synchronized(this) { instance ?: CgmStore(context).also { instance = it } }
    }
}
