package com.wultonhan.memory

import kotlin.math.sqrt

/** Require a new pinch at the glass, independently for each anatomical hand.
 * A hand already closed on entering the scene, or closing in empty space,
 * cannot collect a ball just by crossing it. */
internal class DirectPinch {
    private var armed = false

    fun reset() { armed = false }

    fun close(hand: TrackedGrip?, sdkPinch: Boolean = false): Boolean {
        if (hand == null) {
            reset()
            return false
        }
        val gap = hand.tipGap
        if (!hand.active) {
            if (gap == null || gap >= 38f) armed = true
            return false
        }
        // The native pinch can arrive a sample ahead of fingertip closure.
        if (gap != null && gap > (if (sdkPinch) 36f else 26f)) return false
        val fresh = armed
        reset()
        return fresh
    }

    companion object {
        // Permit fingertip pads just outside the physical glass. Always
        // choose the nearest centre if two adjacent shells are in range.
        const val TOUCH = StageGeometry.RADIUS + 9f
    }
}

/** No pointer Up is guaranteed for a pinch acquired from joints alone. */
internal class DirectRelease(private val down: Long, private val tapMs: Long) {
    private var missing: Long? = null
    private var opened: Long? = null
    val short get() = opened?.let { it - down < tapMs } == true

    fun step(now: Long, active: Boolean?): GripRelease.Decision {
        if (active == null) {
            opened = null
            val lost = missing ?: now.also { missing = it }
            return if (now-lost >= 250L) GripRelease.Decision.CANCEL else GripRelease.Decision.KEEP
        }
        missing = null
        if (active) opened = null else {
            val first = opened ?: now.also { opened = it }
            if (now-first >= 70L) return GripRelease.Decision.DROP
        }
        return GripRelease.Decision.KEEP
    }
}

/** A near grip beside a packed rack must clear both the bead above and
 * its destination as the gap closes. Pull along the eye-to-pinch line
 * first, extending along the same diagonal only when a bead blocks it. */
internal class RackClearance {
    private val neighbours = ArrayList<StagePoint>(12)

    fun begin() = neighbours.clear()

    fun include(p: StagePoint, grip: StagePoint) {
        if (StageGeometry.distanceSquared(p,grip) < 450f*450f) neighbours.add(p)
    }

    fun adjust(center: StagePoint, grip: RimContact): StagePoint {
        if (neighbours.isEmpty() || neighbours.none { touches(it,center) }) return center
        val hand = grip.anchor
        val eye = grip.view.eye
        val distance = sqrt(StageGeometry.distanceSquared(hand,eye))
        if (distance < 1f) return center
        val x = (eye.x-hand.x)/distance
        val y = (eye.y-hand.y)/distance
        val z = (eye.z-hand.z)/distance
        val maximum = minOf(205f,(distance-225f).coerceAtLeast(0f))
        val reach = sqrt(StageGeometry.distanceSquared(hand,center)).coerceAtLeast(1f)
        var extra = 0f
        while (reach + extra <= 200f) {
            val origin = if (extra == 0f) center else hand.interpolate(center,1f + extra/reach)
            var pull = 0f
            // The near boundary of a sphere swept along this ray. Recheck
            // previously cleared spheres if another one pushes us nearer.
            for (pass in 0..neighbours.size) {
                val before = pull
                for (i in neighbours.indices) {
                    val b = neighbours[i]
                    val dx = b.x - origin.x
                    val dy = b.y - origin.y
                    val dz = b.z - origin.z
                    val along = x*dx+y*dy+z*dz
                    val delta = D*D - (dx*dx+dy*dy+dz*dz - along*along)
                    if (delta > 0f && (along-pull)*(along-pull) < delta)
                        pull = along + sqrt(delta) + .5f
                }
                if (pull == before || pull > maximum) break
            }
            if (pull <= maximum) {
                val p = StagePoint(origin.x+pull*x,origin.y+pull*y,origin.z+pull*z)
                if (RimGrip.rimVisible(hand,p,grip.view) && RimGrip.handClear(p,grip.body,grip.view))
                    return p
            }
            extra += 5f
        }
        return center
    }

    companion object {
        private const val D = 2f * StageGeometry.RADIUS + 3f
        private const val R = GlassRailGeometry.RANGE
        fun nearRack(p: StagePoint) = p.x*p.x+p.z*p.z in (R-D)*(R-D)..(R+D)*(R+D)
        private fun touches(a: StagePoint,b: StagePoint) = StageGeometry.distanceSquared(a,b) < D*D
    }
}
