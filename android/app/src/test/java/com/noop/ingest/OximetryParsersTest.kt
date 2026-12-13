package com.noop.ingest

import com.noop.analytics.OximetryStats
import com.noop.ingest.OximetryParsers.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class OximetryParsersTest {

    private val zone = ZoneId.of("Europe/Berlin")

    /** A Viatom session file: 40-byte header + 5-byte records, as OSCAR's loader reads it. */
    private fun viatom(
        version: Int,
        start: LocalDateTime,
        records: List<IntArray>,
        durationSec: Int,
        summary: IntArray = intArrayOf(96, 91, 4, 2),
        under90Sec: Int = 30,
    ): ByteArray {
        val b = ByteArray(40 + records.size * 5)
        fun u16(i: Int, v: Int) { b[i] = (v and 0xFF).toByte(); b[i + 1] = ((v shr 8) and 0xFF).toByte() }
        u16(0, version)
        u16(2, start.year)
        b[4] = start.monthValue.toByte(); b[5] = start.dayOfMonth.toByte()
        b[6] = start.hour.toByte(); b[7] = start.minute.toByte(); b[8] = start.second.toByte()
        val size = b.size
        b[9] = (size and 0xFF).toByte(); b[10] = ((size shr 8) and 0xFF).toByte(); b[11] = ((size shr 16) and 0xFF).toByte()
        u16(13, durationSec)
        b[17] = summary[0].toByte(); b[18] = summary[1].toByte(); b[19] = summary[2].toByte(); b[20] = summary[3].toByte()
        u16(22, under90Sec)
        records.forEachIndexed { i, r -> for (j in 0 until 5) b[40 + i * 5 + j] = r[j].toByte() }
        return b
    }

    @Test
    fun viatomVersion5_isATrueTwoSecondRate_withInvalidSamplesKeptAsGaps() {
        val start = LocalDateTime.of(2026, 12, 14, 1, 30, 0)
        val recs = (0 until 1800).map { i ->
            if (i in 100..104) intArrayOf(0xFF, 0xFF, 0xFF, 0, 0) else intArrayOf(96, 58 + i % 3, 0, 1, 0)
        }
        val s = OximetryParsers.parseViatom(viatom(5, start, recs, 3600), "20261214013000", zone)
        assertNotNull(s)
        s!!
        assertEquals("viatom-v5", s.format)
        assertEquals(2, s.stepSec)
        assertEquals(1800, s.samples.size)
        assertEquals(start.atZone(zone).toEpochSecond(), s.startEpochSec)
        assertEquals(s.startEpochSec + 2 * 1799, s.samples.last().epochSec)
        assertNull(s.samples[102].spo2)
        assertNull(s.samples[102].hr)
        assertEquals(96, s.samples[0].spo2)
        assertEquals(4, s.device!!.drops3)
        assertEquals(30, s.device!!.under90Sec)
    }

    @Test
    fun viatomVersion3_collapsesDoubleReportedSamplesToFourSeconds() {
        val start = LocalDateTime.of(2026, 12, 14, 0, 0, 0)
        val distinct = (0 until 450).map { i -> intArrayOf(95 + i % 2, 60, 0, 0, 0) }
        val recs = distinct.flatMap { listOf(it, it.copyOf()) }
        val s = OximetryParsers.parseViatom(viatom(3, start, recs, 1800), null, zone)!!
        assertEquals(450, s.samples.size)
        assertEquals(4, s.stepSec)
    }

    @Test
    fun fileNameTimeWinsOverTheHeader() {
        val header = LocalDateTime.of(2026, 12, 14, 1, 0, 0)
        val recs = (0 until 30).map { intArrayOf(97, 60, 0, 0, 0) }
        val s = OximetryParsers.parseViatom(viatom(5, header, recs, 60), "O2Max_2026-12-14 01:05:30.dat", zone)!!
        assertEquals(LocalDateTime.of(2026, 12, 14, 1, 5, 30).atZone(zone).toEpochSecond(), s.startEpochSec)
    }

    @Test
    fun unknownBytesAreNotViatom_andTextFallsBackToCsv() {
        assertNull(OximetryParsers.parseViatom("hello world, this is not a session file at all".toByteArray(), null, zone))
        val csv = "Time,Oxygen Level,Pulse Rate,Motion\n" +
            "23:30:00 Dec 13, 2026,95,61,0\n" +
            "23:30:04 Dec 13, 2026,--,--,3\n" +
            "23:30:08 Dec 13, 2026,94,62,0\n"
        val s = OximetryParsers.parse(csv.toByteArray(), "export.csv", zone)
        assertNotNull(s)
        s!!
        assertEquals("csv", s.format)
        assertEquals(3, s.samples.size)
        assertEquals(4, s.stepSec)
        assertEquals(LocalDateTime.of(2026, 12, 13, 23, 30, 0).atZone(zone).toEpochSecond(), s.samples[0].epochSec)
        assertEquals(95, s.samples[0].spo2)
        assertEquals(61, s.samples[0].hr)
        assertNull(s.samples[1].spo2)
        assertEquals(3, s.samples[1].motion)
    }

    @Test
    fun germanSemicolonCsv() {
        val csv = "Uhrzeit;SpO2(%);Puls(bpm)\n" +
            "14.12.2026 01:00:00;96;55\n" +
            "14.12.2026 01:00:02;95;56\n"
        val s = OximetryParsers.parseCsv(csv, zone)!!
        assertEquals(2, s.samples.size)
        assertEquals(2, s.stepSec)
        assertEquals(56, s.samples[1].hr)
        assertEquals(LocalDateTime.of(2026, 12, 14, 1, 0, 2).atZone(zone).toEpochSecond(), s.samples[1].epochSec)
    }

    @Test
    fun compactTimestampIsLocalTimeNotEpochMillis() {
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 1, 30, 15).atZone(zone).toEpochSecond(),
            OximetryParsers.parseTime("20261214013015", zone),
        )
    }

    // ── OximetryStats ────────────────────────────────────────────────────────────────────────

    /** A synthetic 2 s night at a 96 % baseline with injected 4-point and 3-point dips, dips too short
     *  to count, and optionally one long 3-minute dip to 87 %. */
    private fun night(dips4: Int, dips3: Int, shortDips: Int, long87: Boolean): List<Sample> {
        val out = ArrayList<Sample>()
        var t = 1_797_000_000L
        fun run(v: Int, sec: Int) { repeat(sec / 2) { out += Sample(t, v, 60, 0); t += 2 } }
        run(96, 600)
        repeat(dips4) { run(92, 20); run(96, 300) }
        repeat(dips3) { run(93, 20); run(96, 300) }
        repeat(shortDips) { run(91, 6); run(96, 300) }
        if (long87) { run(87, 180); run(96, 300) }
        run(96, 600)
        return out
    }

    @Test
    fun desaturationCountTracksTheInjectedEvents_acrossDifferentNights() {
        // Values from an independent Python twin of the same rule (desat_twin.py), which agrees with the
        // counts by construction: every 4-point dip counts at 3 % and 4 %, every 3-point dip only at 3 %.
        val a = night(10, 5, 4, true)
        assertEquals(16, OximetryStats.desaturations(a, 3))
        assertEquals(11, OximetryStats.desaturations(a, 4))
        val b = night(25, 12, 7, false)
        assertEquals(37, OximetryStats.desaturations(b, 3))
        assertEquals(25, OximetryStats.desaturations(b, 4))
        val c = night(0, 0, 3, false)
        assertEquals(0, OximetryStats.desaturations(c, 3))
    }

    @Test
    fun summaryTimesBelowThresholdsAndMeans() {
        val s = OximetryStats.summarize(night(10, 5, 4, true))!!
        assertEquals(3.0, s.t90Min, 0.01)   // the 3-minute dip to 87 %
        assertEquals(3.0, s.t88Min, 0.01)
        assertEquals(87, s.spo2Min)
        assertEquals(60.0, s.hrMean!!, 0.001)
        assertEquals(16, s.events3)
        assertEquals(s.events3 / s.validHours, s.odi3, 1e-9)
        assertTrue(s.spo2Mean in 95.0..96.0)
    }

    @Test
    fun nightKeyIsTheWakeDay_splitAtSixInTheEvening() {
        fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toEpochSecond()
        assertEquals("2026-12-14", OximetryStats.nightDay(at(2026, 12, 13, 23, 30), zone))
        assertEquals("2026-12-14", OximetryStats.nightDay(at(2026, 12, 14, 9, 0), zone))
        assertEquals("2026-12-15", OximetryStats.nightDay(at(2026, 12, 14, 18, 30), zone))
        val (from, to) = OximetryStats.nightBounds("2026-12-14", zone)
        assertEquals(at(2026, 12, 13, 18, 0), from)
        assertEquals(at(2026, 12, 14, 18, 0) - 1, to)
    }

    @Test
    fun shortRecordingsProduceNoNightRows() {
        val tooShort = (0 until 600).map { Sample(1_797_000_000L + it * 2L, 96, 60, 0) } // 20 min
        assertTrue(OximetryStats.nightRows("2026-12-14", tooShort).isEmpty())
        val rows = OximetryStats.nightRows("2026-12-14", night(2, 0, 0, false))
        assertEquals(OximetryStats.SOURCE_ID, rows.first().deviceId)
        assertEquals(2.0, rows.first { it.key == OximetryStats.KEY_ODI4 }.value * rows.first { it.key == OximetryStats.KEY_HOURS }.value, 0.05)
    }

    @Test
    fun bloodPressurePulseMatchesTheNearestSampleWithinTwoMinutes() {
        val pulses = listOf(1000L to 70, 1090L to 72, 1300L to 90)
        assertEquals(72, BloodPressureImporter.matchPulse(1100L, pulses))
        assertNull(BloodPressureImporter.matchPulse(1500L, pulses))
        val rows = BloodPressureImporter.rowsFor(
            BloodPressureImporter.Reading(1_797_000_000L, 108, 70, 71, "jp.co.omron.healthcare.omron_connect"),
            zone,
        )
        assertEquals(listOf("bp_systolic", "bp_diastolic", "resting_pulse"), rows.map { it.markerKey })
        assertEquals("OMRON connect", rows.first().note)
        assertEquals(BloodPressureImporter.SOURCE_ID, rows.first().source)
    }
}
