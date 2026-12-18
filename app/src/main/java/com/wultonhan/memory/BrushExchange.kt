package com.wultonhan.memory

import kotlin.math.sqrt

internal val BrushDirection.horizontal get() = this == BrushDirection.LEFT || this == BrushDirection.RIGHT
internal val BrushDirection.newer get() = this == BrushDirection.RIGHT || this == BrushDirection.UP

/**
 * Leave the real orb on its seat until the hand commits. Its first part of
 * the trip follows the stroke. The existing rack animation takes over once
 * the old picture is dark. No second clock or decoder owns the outgoing film.
 */
internal class BrushExchange(
    val outgoing: String, val incoming: String, val lane: Int,
    direction: BrushDirection, private val from: StagePoint, socket: StagePoint,
    private val initialOpacity: Float = 1f,
) {
    private val sign = if (direction.newer) 1f else -1f
    private val end = socket.copy(
        x = socket.x + if (direction.horizontal) sign * 168f else 0f,
        y = socket.y + if (direction.horizontal) 0f else sign * 168f,
        z = socket.z - 48f,
    )
    private var t = 0f
    val opacity get() = initialOpacity * (1f - t*t*(3f - 2f*t))
    val complete get() = t >= 1f

    fun advance(dt: Float): StagePoint {
        t = (t + dt.coerceIn(0f, 32f) / 160f).coerceAtMost(1f)
        // Initial momentum from the hand, then brake before turning for the rack.
        val u = t*(1.45f + t*(.1f - .55f*t))
        return from.interpolate(end,u)
    }

    /** Bow the new ball away from the departing one, perpendicular to
     * its own route. The path is mirrored with the two racks. */
    fun approach(origin: StagePoint, socket: StagePoint): StagePoint {
        val dx = origin.x - socket.x
        val dy = origin.y - socket.y
        val dz = origin.z - socket.z
        // At the crossing the outgoing ball is already climbing the
        // rack's return arc. Include that lift even for a horizontal stroke.
        val ox = end.x - socket.x
        val oy = end.y - socket.y + 64f
        val oz = end.z - socket.z
        val along = (ox*dx + oy*dy + oz*dz) / (dx*dx + dy*dy + dz*dz).coerceAtLeast(1f)
        val x = along*dx - ox
        val y = along*dy - oy
        val z = along*dz - oz
        val length = sqrt(x*x + y*y + z*z)
        if (length < 1f) return StagePoint(0f, -225f, 0f)
        val scale = 225f / length
        return StagePoint(x*scale, y*scale, z*scale)
    }
}

// The short pre-commit stroke reaches at most 28 mm. A timid push should
// already be visible, without blacking the wall out before the switch.
internal fun nudgeOpacity(point: StagePoint, socket: StagePoint): Float {
    val travel = sqrt(StageGeometry.distanceSquared(point, socket))
    return 1f - .45f * (travel / 28f).coerceIn(0f,1f)
}
