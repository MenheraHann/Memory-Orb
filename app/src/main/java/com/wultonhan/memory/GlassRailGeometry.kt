package com.wultonhan.memory

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

/** One eye-relative cylinder in millimetres for the rails, the balls and the hit targets.
 * Arc length increases left-to-right on both sides. Swapping does not reverse the colours. */
internal object GlassRailGeometry {
    const val RANGE = 1400f
    const val COLUMN_STEP = 166f
    // Pack the actual glass, not its transparent glow. The time rack lies
    // on a cylinder, so its arc must be a little longer than the chord.
    const val BALL_STEP = 2f * StageGeometry.RADIUS + .2f
    val TIME_STEP = 2f * RANGE * asin(BALL_STEP / (2f * RANGE))
    // Leave room for the queue to roll around an 82 mm bend without
    // touching unrelated beads on the straight above or below.
    const val ROW_STEP = 164f
    const val BOTTOM = -690f
    const val TOP = BOTTOM + (RailWindows.HEIGHT - 1) * BALL_STEP
    private const val REEL_HALF = (RailWindows.ROWS - 1) * ROW_STEP * .5f
    const val TIME_TOP = -110f + REEL_HALF
    const val TIME_BOTTOM = -110f - REEL_HALF
    const val PAGE_RANGE = 850f
    const val PAGE_RADIUS = 32f
    const val THUMB_RADIUS = 11f
    // Keep at least a page button's diameter available for a pinch.
    const val MIN_THUMB_LENGTH = 2f * PAGE_RADIUS
    const val SLOT_MARGIN = 56f
    const val SLOT_HALF_WIDTH = 12f
    const val COLUMN_HIT_HALF = 64f
    const val CHANNEL_INNER = 71.5f
    const val CHANNEL_OUTER = 77.5f
    // Once the last half ball exits the viewport the continuation is fully
    // exposed. Use absolute ranks so a tiny fraction on a long album still
    // opens the lane by the correct physical distance.
    const val OUTLET = BALL_STEP * .5f
    fun outletTravel(first: Float) = (first * BALL_STEP).coerceIn(0f, OUTLET)
    fun cupOpacity(travel: Float): Float {
        val f = (travel / OUTLET).coerceIn(0f, 1f)
        return 1f - f*f*(3f - 2f*f)
    }

    // rails.glsl masks the entire cross section when the spine drops below
    // -524 mm. Only then may the periodic lower return replace the end cup.
    fun timeHasFoot(firstRow: Float) = firstRow * ROW_STEP < TIME_BOTTOM + 524f + 2f
    // Reference width retained for the earlier flat collision replay.
    const val RUNNER_OFFSET = 52f
    private const val DEGREE = (PI / 180.0).toFloat() * RANGE

    // Nine centres span 54.35°. Keep the inner slider outside the film
    // and the outermost bead centre just in front of the viewer's ear.
    fun columnArc(index: Int, swapped: Boolean): Float =
        (if (swapped) 62.8f else -62.8f) * DEGREE + (index - RailWindows.WHITE * .5f) * COLUMN_STEP

    fun timeArc(col: Int, swapped: Boolean): Float =
        (if (swapped) -58f else 58f) * DEGREE + (col - 2.5f) * TIME_STEP

    // Slots are always on the inward side of their lane, including after a swap.
    fun slideArc(channel: Int, swapped: Boolean): Float = if (channel == RailWindows.TIME) {
        if (swapped) timeArc(5,true) + 175f else timeArc(0,false) - 175f
    } else columnArc(channel,swapped) + (if (swapped) -.5f else .5f) * COLUMN_STEP

    fun handleBottom(channel: Int) = if (channel == RailWindows.TIME) TIME_BOTTOM else BOTTOM
    fun handleTop(channel: Int) = if (channel == RailWindows.TIME) TIME_TOP else TOP

    private fun unit(value: Float) = if (value.isFinite()) value.coerceIn(0f,1f) else 0f

    fun slotLength(channel: Int) = handleTop(channel) - handleBottom(channel) + 2f*SLOT_MARGIN

    // maximum counts the rows outside the viewport, including any pinned end.
    fun handleLength(channel: Int, maximum: Int): Float {
        val span = slotLength(channel)
        if (maximum <= 0) return span
        val visible = if (channel == RailWindows.TIME) RailWindows.ROWS else RailWindows.HEIGHT
        return (span * visible / (visible.toFloat() + maximum)).coerceAtLeast(MIN_THUMB_LENGTH)
    }

    fun handleTravel(channel: Int, maximum: Int) = slotLength(channel) - handleLength(channel,maximum)

    private fun handleCentre(channel: Int) = (handleBottom(channel) + handleTop(channel)) * .5f

    // Only the centre travels. Both rounded ends remain inside the fixed guide.
    fun handleY(channel: Int, fraction: Float, maximum: Int) =
        handleCentre(channel) + (unit(fraction)-.5f)*handleTravel(channel,maximum)

    fun handleFraction(channel: Int, y: Float, maximum: Int): Float {
        val travel = handleTravel(channel,maximum)
        return if (travel > 0f) unit(.5f + (y-handleCentre(channel))/travel) else 0f
    }

    // The Java model exporter uses one minimum-size mesh for every lane.
    @JvmOverloads fun handle(channel: Int, fraction: Float, swapped: Boolean, maximum: Int = Int.MAX_VALUE) =
        point(slideArc(channel,swapped),handleY(channel,fraction,maximum))

    // Just outside the screen's 29.75 degree half angle, inside the time slider.
    fun pageArc(swapped: Boolean) = (if (swapped) -32.1f else 32.1f) * DEGREE
    fun pageY(up: Boolean) = if (up) -24f else -118f
    fun pageVisible(up: Boolean, fraction: Float, scrollable: Boolean) =
        scrollable && (if (up) fraction < 1f else fraction > 0f)

    fun rowY(row: Float) = TIME_BOTTOM + row * ROW_STEP
    fun timelineTravel(firstRow: Float) = -(firstRow.coerceAtLeast(0f) % 2f) * ROW_STEP

    // Positive depth is behind the glass, negative is closer to the user.
    fun point(arc: Float, height: Float, depth: Float = 0f): StagePoint {
        val theta = arc / RANGE
        return StagePoint(sin(theta) * (RANGE + depth), height, -cos(theta) * (RANGE + depth))
    }

    fun onRail(p: StagePoint) = abs(p.x*p.x + p.z*p.z - RANGE*RANGE) < 2f*RANGE

    /** Enter from the open face of the channel, clear of the solid back.
     * The depth allows both centres to clear even half-way through the push. */
    fun entry(target: StagePoint, rejoining: Boolean): StagePoint {
        val k = 1f - 3f * StageGeometry.RADIUS / RANGE
        return target.copy(x = target.x*k, z = target.z*k,
            y = if (rejoining) target.y else target.y-116f,
            scale = if (rejoining) .08f else .52f)
    }

    /** Approach and depart perpendicular to the rack. Only steer laterally
     * once the centre clears adjacent glass by a full diameter. The time
     * fall-back also joins smoothly to a hand held very close to the rail. */
    fun clearNeighbours(anchor: StagePoint, p: StagePoint, away: Float): StagePoint {
        val depth = RANGE - (p.x*anchor.x + p.z*anchor.z) / RANGE
        val u = maxOf((abs(depth) - 2f*StageGeometry.RADIUS) / 260f, 2f*away-1f).coerceIn(0f,1f)
        if (u == 1f) return p
        val k = 1f - depth/RANGE
        val clear = StagePoint(anchor.x*k,anchor.y,anchor.z*k,p.scale)
        return clear.interpolate(p,u*u*(3f-2f*u))
    }

    fun column(index: Int, position: Float, swapped: Boolean) =
        point(columnArc(index, swapped), BOTTOM + position * BALL_STEP)

    fun timeline(row: Float, col: Int, swapped: Boolean) =
        point(timeArc(col, swapped), rowY(row))
}
