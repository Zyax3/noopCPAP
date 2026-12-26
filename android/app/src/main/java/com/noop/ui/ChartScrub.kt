package com.noop.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerInputScope
import kotlin.math.abs

/** Whose drag it is once a finger that landed on a chart starts moving. */
internal enum class DragOwner { UNDECIDED, CHART, PAGE }

/** Sideways scrubs the chart, up or down scrolls the page; within [slop] pixels it is still open. */
internal fun dragOwner(dx: Float, dy: Float, slop: Float): DragOwner = when {
    abs(dx) <= slop && abs(dy) <= slop -> DragOwner.UNDECIDED
    abs(dx) > abs(dy) -> DragOwner.CHART
    else -> DragOwner.PAGE
}

/**
 * Touch-and-scrub for a chart inside a scrolling page. The first touch already reads out ([onScrub] with
 * the finger's x), a sideways drag follows the finger, and an up or down drag is left to the page. Charts
 * that consumed every move instead held the whole page still whenever a scroll happened to start on them.
 *
 * [onEnd] runs once per gesture; `scrolled` is true when the page took over, so nothing was meant to be read.
 */
internal suspend fun PointerInputScope.chartScrubGestures(onScrub: (Float) -> Unit, onEnd: (scrolled: Boolean) -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var owner = DragOwner.UNDECIDED
        onScrub(down.position.x)
        try {
            while (true) {
                val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (owner == DragOwner.UNDECIDED) {
                    val moved = pointer.position - down.position
                    owner = if (pointer.isConsumed) DragOwner.PAGE else dragOwner(moved.x, moved.y, viewConfiguration.touchSlop)
                }
                if (owner == DragOwner.PAGE) break
                if (owner == DragOwner.CHART) onScrub(pointer.position.x)
                // Unclaimed moves stay visible to the page, which needs them to notice its own scroll.
                if (owner == DragOwner.CHART || !pointer.pressed) pointer.consume()
                if (!pointer.pressed) break
            }
        } finally {
            onEnd(owner == DragOwner.PAGE)
        }
    }
}
