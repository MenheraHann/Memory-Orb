package com.wultonhan.memory

import kotlin.math.exp
import kotlin.math.sqrt

/** Round lenses in gallery-local millimetres, ordered from top to bottom. */
internal data class PalmPlacement(val side: Float, val centers: List<StagePoint>) {
    companion object {
        const val DIAMETER_MM = 26f
        const val STEP_MM = 32f
        const val HIT_MM = 15f

        // System pointers have no hand anchor when joint permission was declined.
        val pointerOnly by lazy {
            PalmPlacement(0f, PalmKey.entries.map { StagePoint(-230f,-185f-it.ordinal*STEP_MM,-480f) })
        }
    }
}

/** The wrist and two knuckles form a stable triangle even when the fingers curl.
 * Use stage up for the gesture, so looking down is optional. */
internal class PalmPose {
    private data class Pose(val side: Float, val center: StagePoint, val vertical: StagePoint,
                            val normal: StagePoint, val facing: Float)

    private var previous: Pose? = null
    private var filtered: Pose? = null
    private var last = 0L
    private var since = 0L

    fun reset() {
        previous = null
        filtered = null
    }

    fun update(now: Long, data: GripSample): PalmPlacement? {
        val elapsed = now - last
        last = now
        if (elapsed !in 0L..150L) reset()
        val from = previous
        // The pointing hand cannot steal the menu while reaching over to tap.
        val pose = if (from != null) {
            measure(data, from.side, filtered != null)
        } else {
            val left = measure(data, -1f, false)
            val right = measure(data, 1f, false)
            if (left != null && left.facing >= (right?.facing ?: 0f)) left else right
        }
        if (pose == null) {
            reset()
            return null
        }
        // Never interpolate a clickable column across a tracking jump or a sweep.
        val maxTravel = minOf(90f, 10f + maxOf(16L, elapsed) * 1.1f)
        if (from == null || StageGeometry.distanceSquared(from.center, pose.center) > maxTravel * maxTravel ||
            from.normal.dot(pose.normal) < .94f || from.vertical.dot(pose.vertical) < .94f) {
            reset()
            since = now
        }
        previous = pose
        if (now - since < 100L) return null

        // Filter the rigid column, never the individual hit targets.
        val old = filtered
        val row = if (old == null || old == pose) pose else {
            val moving = StageGeometry.distanceSquared(old.center, pose.center) > 10f * 10f
            val weight = 1f - exp(-elapsed / (if (moving) 18f else 45f))
            pose.copy(center = old.center.interpolate(pose.center, weight),
                vertical = old.vertical.interpolate(pose.vertical, weight).unit() ?: pose.vertical)
        }
        filtered = row
        // Keep shuffle anchored beside the palm. Guide extends the column
        // toward the wrist without shifting any of the original touch targets.
        return PalmPlacement(row.side, PalmKey.entries.map { key ->
            row.center + row.vertical * ((PalmKey.SHUFFLE.ordinal - key.ordinal) * PalmPlacement.STEP_MM)
        })
    }

    private fun measure(sample: GripSample, side: Float, visible: Boolean): Pose? {
        val hand = sample.hand(side) ?: return null
        if (hand.active || (hand.tipGap ?: 0f) < (if (visible) 32f else 38f)) return null
        val palm = hand.palm ?: return null
        val wrist = hand.wrist ?: return null
        val index = hand.indexBase ?: return null
        val little = hand.littleBase ?: return null
        val knuckles = index.interpolate(little, .5f)
        val along = (knuckles - wrist).unit(40f, 150f) ?: return null
        val span = little - index
        // Remove the small height difference between index and little knuckles.
        val out = (span - along * span.dot(along)).unit(26f, 100f) ?: return null
        val normal = along.cross(out) * side
        val view = sample.view
        val toEye = (view.eye - palm).unit(165f, 950f) ?: return null
        val facing = normal.dot(toEye)
        // A flat hand in a seated lap can be nearly edge-on to the eye.
        // A lower exit threshold prevents flickering while the other hand taps.
        if (normal.y < (if (visible) .42f else .60f) || facing < (if (visible) -.05f else .05f) ||
            view.right.cross(view.up).dot(toEye) < .5f) return null
        // A relaxed hand is fine, a fist or a solitary pointing finger is not.
        val open = if (hand.fingertips.isEmpty()) {
            hand.indexTip?.let { (it - knuckles).dot(along) > 20f } == true
        } else hand.fingertips.count { (it - knuckles).dot(along) > 20f } >= 2
        if (!open) return null
        // Midway down the fifth metacarpal, outside the hypothenar pad.
        // "out" points to the left on the upturned right hand and mirrors on the left.
        val length = (little - wrist).dot(along)
        if (length !in 32f..150f) return null
        val pad = little - along * (.5f * length)
        // Seen obliquely, the farther pinky projects towards the top lens.
        // Allow for that parallax using the stable knuckles, not a moving tip.
        val clearance = (toEye.dot(out) * length * .70f).coerceIn(0f,18f)
        val center = pad + out * (32f + clearance) + normal * 16f
        // The finger direction points away when the palm is flat. Use the
        // viewer's vertical in the plane of the keys, keeping all round
        // touch regions separate even at a shallow viewing angle.
        val sight = (view.eye - center).unit(95f,1100f) ?: return null
        val vertical = (view.up - sight * view.up.dot(sight)).unit() ?: return null
        return Pose(side,center,vertical,normal,facing)
    }

    private operator fun StagePoint.plus(b: StagePoint) = StagePoint(x+b.x, y+b.y, z+b.z)
    private operator fun StagePoint.minus(b: StagePoint) = StagePoint(x-b.x, y-b.y, z-b.z)
    private operator fun StagePoint.times(k: Float) = StagePoint(x*k, y*k, z*k)
    private fun StagePoint.dot(b: StagePoint) = x*b.x + y*b.y + z*b.z
    private fun StagePoint.cross(b: StagePoint) = StagePoint(y*b.z-z*b.y, z*b.x-x*b.z, x*b.y-y*b.x)
    private fun StagePoint.unit(min: Float = .001f, max: Float = 2f): StagePoint? {
        val n = sqrt(dot(this))
        return if (n in min..max) this * (1f / n) else null
    }
}
