package com.noop.ingest

import com.noop.ui.CpapTone
import com.noop.ui.cpapAhiTone
import com.noop.ui.cpapLeakTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate

/** noopCPAP fork: pins the OSCAR summary CSV and ResMed STR.edf parsers on synthetic inputs. */
class CpapParsersTest {

    private val oscarCsv = """
        Date,Session Count,Start,End,Total Time,Apnoea Hypopnea Index,CA Count,A Count,OA Count,H Count,UA Count,VS Count,VS2 Count,RE Count,FL Count,SA Count,NR Count,EP Count,LF Count,UF1 Count,UF2 Count,PP Count,Median Pressure,Median Pressure Set,Median IPAP,Median IPAP Set,Median EPAP,Median EPAP Set,Median Flow Limit.,95% Pressure
        2026-02-17,1,2026-02-18T11:37:09,2026-02-18T11:37:09,00:00:00,nan,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0
        2026-02-18,4,2026-02-18T21:38:34,2026-02-19T07:49:28,10:00:00,3.500,23,0,11,1,0,0,0,1,0,0,0,0,0,0,0,0,10,0,0,0,7,0,0,10.5
        2026-02-19,1,2026-02-19T21:37:19,2026-02-20T07:33:19,08:00:00,1.250,4,0,2,4,0,0,0,0,0,0,0,0,0,0,0,0,10,0,0,0,7,0,0,10
    """.trimIndent()

    @Test
    fun detectsTheThreeFormats() {
        assertEquals(CpapParsers.Format.OSCAR_SUMMARY_CSV, CpapParsers.detect(oscarCsv.toByteArray()))
        assertEquals(
            CpapParsers.Format.OSCAR_DETAILS_CSV,
            CpapParsers.detect("DateTime,Session,Event,Data/Duration\n2026-02-18T22:08:04,1,ClearAirway,38.00\n".toByteArray()),
        )
        assertEquals(CpapParsers.Format.RESMED_STR_EDF, CpapParsers.detect(strEdf(emptyList())))
        assertEquals(CpapParsers.Format.UNKNOWN, CpapParsers.detect("hello,world\n1,2\n".toByteArray()))
    }

    @Test
    fun oscarSummary_skipsEmptyNights_andKeysByWakeDay() {
        val nights = CpapParsers.parseOscarSummaryCsv(oscarCsv)
        assertEquals(listOf("2026-02-19", "2026-02-20"), nights.map { it.day })

        val first = nights[0]
        assertEquals(10.0, first.usageHours, 1e-9)
        assertEquals(3.5, first.ahi!!, 1e-9)
        assertEquals(2.3, first.cai!!, 1e-9)   // 23 central apneas / 10 h
        assertEquals(1.1, first.oai!!, 1e-9)   // 11 / 10 h
        assertEquals(0.1, first.hi!!, 1e-9)    // 1 / 10 h
        assertEquals(10.0, first.pressureMedian!!, 1e-9)
        assertEquals(10.5, first.pressure95!!, 1e-9)
        assertNull("the OSCAR summary export carries no leak", first.leak95Lpm)

        assertEquals(0.5, nights[1].cai!!, 1e-9) // 4 / 8 h
    }

    @Test
    fun oscarSummary_acceptsUsSpellingAndBom() {
        val us = "﻿" + oscarCsv.replace("Apnoea Hypopnea Index", "Apnea Hypopnea Index")
        assertEquals(CpapParsers.Format.OSCAR_SUMMARY_CSV, CpapParsers.detect(us.toByteArray()))
        assertEquals(3.5, CpapParsers.parseOscarSummaryCsv(us).first().ahi!!, 1e-9)
    }

    @Test
    fun strEdf_scalesSignals_convertsLeak_andKeysByWakeDay() {
        val start = LocalDate.of(2026, 11, 30)
        val epochDay = start.toEpochDay().toInt()
        val bytes = strEdf(
            listOf(
                // date, minutes, AHI*100, CAI*100, Leak.95 in 1/10000 L/s
                intArrayOf(epochDay, 480, 152, 76, 3633),   // 0.3633 L/s = 21.798 L/min
                intArrayOf(epochDay + 1, 0, 0, 0, 0),       // no therapy → skipped
                intArrayOf(epochDay + 2, 2, 0, 0, 0),       // 2 min → below the minimum, skipped
                intArrayOf(epochDay + 3, 420, 210, 117, 9000), // 54 L/min → large leak
            ),
        )
        val nights = CpapParsers.parseResmedStrEdf(bytes)
        assertEquals(listOf(start.plusDays(1).toString(), start.plusDays(4).toString()), nights.map { it.day })

        val a = nights[0]
        assertEquals(8.0, a.usageHours, 1e-9)
        assertEquals(1.52, a.ahi!!, 1e-6)
        assertEquals(0.76, a.cai!!, 1e-6)
        assertEquals(21.798, a.leak95Lpm!!, 1e-6)
        assertEquals(CpapTone.GOOD, cpapLeakTone(a.leak95Lpm))

        assertEquals(54.0, nights[1].leak95Lpm!!, 1e-6)
        assertEquals(CpapTone.WARN, cpapLeakTone(nights[1].leak95Lpm))
    }

    @Test
    fun toRows_writesOnlyPresentValuesUnderTheCpapSource() {
        val night = CpapParsers.CpapNight(day = "2026-12-01", usageHours = 7.5, ahi = 1.2, cai = 0.8)
        val rows = night.toRows()
        assertEquals(setOf(CpapParsers.KEY_USAGE_H, CpapParsers.KEY_AHI, CpapParsers.KEY_CAI), rows.map { it.key }.toSet())
        assertTrue(rows.all { it.deviceId == CpapParsers.SOURCE_ID && it.day == "2026-12-01" })
    }

    @Test
    fun tonesFollowTherapyTargets() {
        assertEquals(CpapTone.NEUTRAL, cpapAhiTone(null))
        assertEquals(CpapTone.GOOD, cpapAhiTone(4.9))
        assertEquals(CpapTone.WARN, cpapAhiTone(5.0))
        assertEquals(CpapTone.GOOD, cpapLeakTone(24.0))
        assertEquals(CpapTone.WARN, cpapLeakTone(24.1))
    }

    @Test
    fun parseHms_handlesLongNights() {
        assertEquals(10.5, CpapParsers.parseHms("10:30:00")!!, 1e-9)
        assertEquals(25.0, CpapParsers.parseHms("25:00:00")!!, 1e-9)
        assertNull(CpapParsers.parseHms("nan"))
    }

    /**
     * A minimal STR.edf-shaped EDF: five one-sample signals per daily record. AHI/CAI are stored in
     * hundredths and Leak.95 in ten-thousandths of a L/s, the way ResMed scales them via the
     * physical/digital ranges.
     */
    private fun strEdf(records: List<IntArray>): ByteArray {
        data class Sig(val label: String, val physMax: String, val digMax: String)
        val sigs = listOf(
            Sig("Date", "32767", "32767"),
            Sig("Duration", "32767", "32767"),
            Sig("AHI", "327.67", "32767"),
            Sig("CAI", "327.67", "32767"),
            Sig("Leak.95", "3.2767", "32767"),
        )
        val ns = sigs.size
        val sb = StringBuilder()
        fun pad(s: String, w: Int) { sb.append(s.padEnd(w, ' ').take(w)) }
        pad("0", 8); pad("", 80); pad("", 80); pad("01.01.26", 8); pad("00.00.00", 8)
        pad((256 + 256 * ns).toString(), 8); pad("", 44); pad(records.size.toString(), 8); pad("86400", 8); pad(ns.toString(), 4)
        sigs.forEach { pad(it.label, 16) }
        repeat(ns) { pad("", 80) }
        repeat(ns) { pad("", 8) }
        repeat(ns) { pad("0", 8) }               // physical min
        sigs.forEach { pad(it.physMax, 8) }       // physical max
        repeat(ns) { pad("0", 8) }               // digital min
        sigs.forEach { pad(it.digMax, 8) }        // digital max
        repeat(ns) { pad("", 80) }
        repeat(ns) { pad("1", 8) }               // samples per record
        repeat(ns) { pad("", 32) }
        val header = sb.toString().toByteArray(Charsets.US_ASCII)
        val data = ByteBuffer.allocate(records.size * ns * 2).order(ByteOrder.LITTLE_ENDIAN)
        records.forEach { r -> r.forEach { data.putShort(it.toShort()) } }
        return header + data.array()
    }
}
