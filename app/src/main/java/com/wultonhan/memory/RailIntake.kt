package com.wultonhan.memory

import kotlin.math.abs

/** A single refresh. During the first phase translate the loaded rack and
 * suppress the new suffix. In the second phase feed it down the same physical
 * rail as a normal removal. At most one visible window is ever simulated. */
internal class RailIntake {
    private class Lane(val channel: Int, val from: Float, val top: Int, val base: Int,
                       val first: Int, val mouth: Int)
    private val lanes = arrayOfNulls<Lane>(RailWindows.TIME + 1)
    // Decode only the visible arrivals while the older page makes room.
    // Their actual entities stay out of the scene until the rail stops.
    val covers = linkedSetOf<String>()
    private var elapsed = 0f
    private var duration = 105f

    fun add(channel: Int, from: Float, top: Int, base: Int, first: Int, mouth: Int) {
        lanes[channel] = Lane(channel, from, top, base, first, mouth)
        val shift = abs(top-from)
        if (shift > .001f) duration = maxOf(duration, 250f + 74f*minOf(shift,5f))
    }

    // Never scrub through thousands of unseen rows on a large import.
    // Approach the newest page from at most one window below.
    fun advance(dt: Float, move: (Int,Float) -> Unit): Boolean {
        elapsed += dt
        val u = (elapsed/duration).coerceIn(0f,1f)
        val t = u*u*(3f-2f*u)
        for (lane in lanes) if (lane != null && lane.from != lane.top.toFloat()) {
            val height = if (lane.channel == RailWindows.TIME) RailWindows.ROWS else RailWindows.HEIGHT
            // In a multi-page transfer let the old page roll completely
            // out before skipping the hidden, all-new middle pages.
            val replacingPage = lane.first <= lane.base && lane.top-lane.from > height
            val start = if (replacingPage) lane.from else maxOf(lane.from, (lane.top-height).toFloat())
            val end = if (replacingPage && u < 1f) start+height else lane.top.toFloat()
            move(lane.channel,start+(end-start)*t)
        }
        return u == 1f
    }

    fun pending(spot: RailSpot): Boolean {
        val lane = lanes[spot.lane] ?: return false
        val first = if (spot.lane == RailWindows.TIME) TimeRail.first(spot.firstRow) else spot.firstRow
        return first + spot.slot >= lane.first
    }

    fun body(spot: RailSpot): RailBody? {
        val lane = lanes[spot.lane] ?: return null
        val index = spot.slot - maxOf(0,lane.first-lane.base)
        if (spot.firstRow != lane.top || index < 0) return null
        // Queue the hidden part outside the opening at actual contact spacing.
        // One physical collision solver handles the whole train.
        return RailBody(spot.key,spot.lane,lane.mouth+index,spot.firstRow).also {
            it.feedThrough(lane.mouth)
        }
    }
}
