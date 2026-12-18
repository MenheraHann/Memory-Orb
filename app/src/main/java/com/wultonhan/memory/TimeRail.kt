package com.wultonhan.memory

import com.wultonhan.memory.GlassRailGeometry as G
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** One continuous S, unrolled in lengths of one bead pitch. A sphere
 * constrains the sphere behind it by their 3-D chord, not by arc length.
 * Only the end stop fixes a centre. No turn has an assigned capacity. */
internal object TimeRail {
    private const val UNIT = G.BALL_STEP.toDouble()
    private const val RADIUS = G.ROW_STEP / (2 * UNIT)
    private val straight = G.TIME_STEP / UNIT
    private val run = (RailWindows.ACROSS - 1) * straight
    private val span = run + PI * RADIUS
    private val cylinder = G.RANGE / UNIT
    private val start = run - straight

    // The contact distance is periodic, including at mirrored turns. Solve
    // only around one bend, then interpolate without allocating during a
    // substep. Both ends are straight tangencies with a continuous slope.
    private const val SAMPLES = 512
    private val rate = SAMPLES / (span - start)
    private val pitch = DoubleArray(SAMPLES + 1) { i ->
        val s = start + i / rate
        val a = ((s - run) / RADIUS).coerceIn(0.0, PI)
        val x0 = minOf(s, run) + RADIUS * sin(a)
        val y0 = RADIUS * (1 - cos(a))
        var lo = 1.0
        var hi = PI * RADIUS
        repeat(24) {
            val d = (lo + hi) * .5
            val b = ((s + d - run) / RADIUS).coerceIn(0.0,PI)
            val x = minOf(run, s+d) + RADIUS * sin(b) - maxOf(0.0, s + d - span)
            val y = RADIUS * (1 - cos(b))
            val chord = 2 * cylinder * sin((x-x0) / (2 * cylinder))
            if (chord*chord + (y-y0)*(y-y0) < 1.0) lo = d else hi = d
        }
        hi
    }

    private fun phase(s: Double) = s - floor(s / span) * span
    private fun next(s: Double): Double {
        val u = phase(s)
        if (u <= start) return s + straight
        val f = (u-start) * rate
        val i = minOf(f.toInt(), SAMPLES-1)
        return s + pitch[i] + (pitch[i+1]-pitch[i])*(f-i)
    }

    // Cache only distances and row boundaries, never album or texture data.
    // All calls are on the stage thread. Keep global distances in double
    // precision so a large album has the same clearance on its last page.
    private var stops = DoubleArray(64)
    private var starts = IntArray(16)
    private var last = 0
    private var lastRow = 0
    private fun extend() {
        val s = next(stops[last])
        if (++last == stops.size) stops = stops.copyOf(2*last)
        stops[last] = s
        if (s >= (lastRow+1)*span - PI*RADIUS*.5) {
            if (++lastRow == starts.size) starts = starts.copyOf(2*lastRow)
            starts[lastRow] = last
        }
    }

    /** Split a turn at its crest for paging only. Both sides still share
     * one uninterrupted chain of contacts, even across page boundaries. */
    fun first(row: Int): Int {
        while (lastRow < row) extend()
        return starts[row]
    }
    fun row(index: Int): Int {
        while (last < index) extend()
        return floor((stops[index] + PI*RADIUS*.5) / span).toInt()
    }
    fun stop(slot: Int, firstRow: Int): Float {
        val index = first(firstRow) + slot
        while (last < index) extend()
        return (stops[index] - firstRow * span).toFloat()
    }

    fun contact(s: Float) = next(s.toDouble()).toFloat()

    // The derivative of the contact constraint maps the leading bead's
    // speed to the trailing tangent. It is one on a straight, but can be
    // different when one bead is turning and its neighbour is not.
    fun contactRatio(s: Float): Float {
        val u = phase(s.toDouble())
        if (u <= start) return 1f
        val i = minOf(((u-start)*rate).toInt(), SAMPLES-1)
        return (1 + (pitch[i+1]-pitch[i])*rate).toFloat()
    }
    fun slope(s: Float): Float {
        val u = phase(s.toDouble())
        return if (u <= run) 0f else sin((u-run)/RADIUS).toFloat()
    }

    private fun elevation(s: Double, line: Double): Double {
        val u = s - line*span
        return if (u <= run) line else line + .5*(1 - cos((u-run) / RADIUS))
    }
    fun height(s: Float, slide: Float): Float =
        G.rowY(elevation(s.toDouble(), floor(s/span)).toFloat() - slide)

    // A handoff can restart between contacts. Recover its local distance
    // along this turn, including short straight approaches at either end.
    class Turn(fromArc: Float, fromY: Float, toArc: Float, toY: Float) {
        private val base = floor(((fromY + toY) * .5f - G.TIME_BOTTOM) / G.ROW_STEP)
        private val swapped = fromArc < 0f
        private val right = fromArc + toArc > G.timeArc(0,swapped) + G.timeArc(RailWindows.ACROSS-1,swapped)
        private val edge = G.timeArc(if (right) RailWindows.ACROSS-1 else 0,swapped)
        private fun at(arc: Float, y: Float): Float {
            val outward = if (right) arc - edge else edge - arc
            val down = G.rowY(base + .5f) - y
            return when {
                outward > 0f -> run + RADIUS * atan2(outward,down)
                down > 0f -> run + outward / UNIT
                else -> span - outward / UNIT
            }.toFloat()
        }
        private val a = at(fromArc,fromY)
        private val b = at(toArc,toY)
        fun sample(t: Float) = point(a + (b-a)*t,right,swapped,-base)
    }

    fun point(s: Float, odd: Boolean, swapped: Boolean, slide: Float = 0f): StagePoint {
        val line = floor(s / span)
        val u = s - line*span
        val right = (line.toInt() % 2 != 0) xor odd
        val offset = if (u <= run) u else run + RADIUS * sin((u-run)/RADIUS)
        val arc = G.timeArc(if (right) 0 else RailWindows.ACROSS-1,swapped) +
            (if (right) 1f else -1f) * (offset * UNIT).toFloat()
        return G.point(arc, G.rowY(elevation(s.toDouble(),line).toFloat() - slide))
    }
}
