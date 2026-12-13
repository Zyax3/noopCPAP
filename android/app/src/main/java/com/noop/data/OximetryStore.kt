package com.noop.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.noop.ingest.OximetryParsers.Sample

/**
 * Raw overnight oximetry samples (noopCPAP fork, Android-only) — Checkme O2 Max and similar.
 *
 * Its own small SQLite file (`noop_oximetry.db`), like [CgmStore]: no Room migration, no change to the
 * upstream schema or the `.noopbak` contract. One row per sample keyed by epoch second; a re-import
 * overwrites in place. SpO2/pulse are NULL for samples the device flagged invalid, so gaps survive.
 * Nightly roll-ups go to `metricSeries` (see OximetryStats). Not part of NOOP's backup file.
 */
class OximetryStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE spo2 (ts INTEGER PRIMARY KEY NOT NULL, spo2 INTEGER, hr INTEGER, motion INTEGER, " +
                "source TEXT NOT NULL)",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun upsert(samples: List<Sample>, source: String): Int {
        if (samples.isEmpty()) return 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues(5)
            for (s in samples) {
                cv.clear()
                cv.put("ts", s.epochSec)
                if (s.spo2 != null) cv.put("spo2", s.spo2) else cv.putNull("spo2")
                if (s.hr != null) cv.put("hr", s.hr) else cv.putNull("hr")
                if (s.motion != null) cv.put("motion", s.motion) else cv.putNull("motion")
                cv.put("source", source)
                db.insertWithOnConflict("spo2", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return samples.size
    }

    /** Samples with fromSec ≤ ts ≤ toSec, oldest first. */
    fun range(fromSec: Long, toSec: Long): List<Sample> {
        val out = ArrayList<Sample>()
        readableDatabase.rawQuery(
            "SELECT ts, spo2, hr, motion FROM spo2 WHERE ts BETWEEN ? AND ? ORDER BY ts",
            arrayOf(fromSec.toString(), toSec.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Sample(
                        epochSec = c.getLong(0),
                        spo2 = if (c.isNull(1)) null else c.getInt(1),
                        hr = if (c.isNull(2)) null else c.getInt(2),
                        motion = if (c.isNull(3)) null else c.getInt(3),
                    ),
                )
            }
        }
        return out
    }

    fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM spo2", null)
        .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    companion object {
        private const val DB_NAME = "noop_oximetry.db"
        private const val DB_VERSION = 1

        @Volatile private var instance: OximetryStore? = null

        fun get(context: Context): OximetryStore =
            instance ?: synchronized(this) { instance ?: OximetryStore(context).also { instance = it } }
    }
}
