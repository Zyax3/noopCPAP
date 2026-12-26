package com.noop.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ChartScrubTest {
    @Test
    fun aScrollThatStartsOnAChartBelongsToThePage() {
        assertEquals(DragOwner.PAGE, dragOwner(dx = 3f, dy = -40f, slop = 18f))
        assertEquals(DragOwner.PAGE, dragOwner(dx = 20f, dy = 30f, slop = 18f))
        assertEquals(DragOwner.PAGE, dragOwner(dx = 25f, dy = 25f, slop = 18f))   // a tie never blocks scrolling
    }

    @Test
    fun aSidewaysDragScrubsAndATapStaysOpen() {
        assertEquals(DragOwner.CHART, dragOwner(dx = -40f, dy = 10f, slop = 18f))
        assertEquals(DragOwner.UNDECIDED, dragOwner(dx = 5f, dy = -18f, slop = 18f))
    }
}
