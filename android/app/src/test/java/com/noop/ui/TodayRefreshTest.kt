package com.noop.ui

import com.noop.update.ForkUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class TodayRefreshTest {

    private fun check(
        supported: Boolean = true,
        enabled: Boolean = true,
        permitted: Boolean = true,
        connected: Boolean = false,
        bonded: Boolean = false,
        backfilling: Boolean = false,
        historyReady: Boolean = false,
    ) = bluetoothCheck(supported, enabled, permitted, connected, bonded, backfilling, historyReady)

    @Test
    fun noConnectedStrapIsANormalState() {
        assertEquals(BluetoothCheck.ON_NO_STRAP, check())
        assertFalse(BluetoothCheck.ON_NO_STRAP.isProblem)
    }

    @Test
    fun theBluetoothBlockerIsNamed() {
        assertEquals(BluetoothCheck.UNSUPPORTED, check(supported = false, enabled = false))
        assertEquals(BluetoothCheck.OFF, check(enabled = false, permitted = false))
        assertEquals(BluetoothCheck.NO_PERMISSION, check(permitted = false))
    }

    @Test
    fun aSyncIsRequestedOnlyWhenTheStrapCanTakeIt() {
        assertEquals(BluetoothCheck.CONNECTED, check(connected = true))
        assertEquals(BluetoothCheck.CONNECTED, check(connected = true, bonded = true))
        assertEquals(BluetoothCheck.SYNC_READY, check(connected = true, bonded = true, historyReady = true))
        assertEquals(
            BluetoothCheck.SYNC_RUNNING,
            check(connected = true, bonded = true, historyReady = true, backfilling = true),
        )
    }

    @Test
    fun healthOutcomesMerge() {
        assertEquals(HealthStatus.DONE, mergeHealthStatus(HealthStatus.DONE, null))
        assertEquals(HealthStatus.DONE, mergeHealthStatus(HealthStatus.NO_ACCESS, HealthStatus.DONE))
        assertEquals(HealthStatus.DONE, mergeHealthStatus(HealthStatus.DONE, HealthStatus.NO_ACCESS))
        assertEquals(HealthStatus.NO_ACCESS, mergeHealthStatus(HealthStatus.NO_ACCESS, null))
        assertEquals(HealthStatus.FAILED, mergeHealthStatus(HealthStatus.DONE, HealthStatus.FAILED))
        assertEquals(HealthStatus.UNAVAILABLE, mergeHealthStatus(HealthStatus.UNAVAILABLE, HealthStatus.UNAVAILABLE))
    }

    @Test
    fun onlyThingsToActOnKeepTheCardOpen() {
        val fine = TodayRefreshState(
            running = false,
            health = HealthRefresh(HealthStatus.DONE),
            folder = FolderRefresh(chosen = true, exported = true),
            update = ForkUpdate.Check.UpToDate,
            bluetooth = BluetoothCheck.ON_NO_STRAP,
        )
        assertFalse(fine.needsAttention)
        assertTrue(fine.copy(bluetooth = BluetoothCheck.OFF).needsAttention)
        assertTrue(fine.copy(update = ForkUpdate.Check.Failed).needsAttention)
        assertTrue(fine.copy(update = ForkUpdate.Check.Available(release(2))).needsAttention)
        assertTrue(fine.copy(folder = FolderRefresh(chosen = false)).needsAttention)
        assertTrue(fine.copy(folder = FolderRefresh(chosen = true, exported = true, mealLogReadable = false)).needsAttention)
        assertTrue(fine.copy(health = HealthRefresh(HealthStatus.NO_ACCESS)).needsAttention)
    }

    @Test
    fun anUpdateCheckTellsNothingNewerFromNoAnswer() {
        assertEquals(ForkUpdate.Check.Failed, ForkUpdate.classify(null, 15))
        assertEquals(ForkUpdate.Check.UpToDate, ForkUpdate.classify(release(15), 15))
        assertEquals(ForkUpdate.Check.UpToDate, ForkUpdate.classify(release(14), 15))
        assertEquals(ForkUpdate.Check.Available(release(16)), ForkUpdate.classify(release(16), 15))
    }

    @Test
    fun timesCarryTheirDateOnlyWhenNotFromToday() {
        val today = LocalDate.of(2026, 1, 31)
        val at = today.atTime(16, 5).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals("16:05", refreshTimeLabel(at, today, ZoneOffset.UTC, is24h = true))
        val older = refreshTimeLabel(at, today.plusDays(1), ZoneOffset.UTC, is24h = true)
        assertTrue(older, older.startsWith("31 ") && older.endsWith(", 16:05"))
    }

    private fun release(build: Int) = ForkUpdate.Release(build, "Build $build", "", null, "")
}
