package com.wultonhan.memory

import kotlin.math.abs
import kotlin.math.sqrt

internal enum class BrushDirection { LEFT, RIGHT, UP, DOWN }

/** Millimetres in Stage space. Only the physical hand can push the projected ball.
 * The socket stays fixed while the visible ball yields under the hand. */
internal class OrbBrush {
    private val left = Stroke()
    private val right = Stroke()
    private var blockedUntil = 0L
    var offset = ZERO
        private set

    fun reset() {
        left.clear()
        right.clear()
        offset = ZERO
        blockedUntil = 0L
    }

    fun update(now: Long, sample: GripSample, center: StagePoint): BrushDirection? {
        offset = ZERO
        if (now < blockedUntil) return null
        val a = left.step(now, sample.left, center)
        val b = right.step(now, sample.right, center)
        offset = if (a != null || (b == null && left.pressure >= right.pressure))
            left.offset else right.offset
        val direction = a ?: b ?: return null
        // One exchange, even when both hands were in contact. A second stroke
        // needs another approach from outside, including after a tracking loss.
        left.clear()
        right.clear()
        blockedUntil = now + 280L
        return direction
    }

    private class Stroke {
        private var previous: StagePoint? = null
        private var lastAt = 0L
        private var armed = false
        private var contact: StagePoint? = null
        private var began = 0L
        var offset = ZERO
            private set
        val pressure get() = offset.x*offset.x + offset.y*offset.y + offset.z*offset.z

        fun clear() {
            previous = null
            armed = false
            contact = null
            offset = ZERO
        }

        // The nearest finger changes as the hand turns edge-on. Use a stable
        // point between the palm and four tips for travel, never the pinch ray
        // or a difference between two possibly unrelated contact joints.
        private fun anchor(hand: TrackedGrip, palm: StagePoint): StagePoint? {
            if (hand.active || (hand.tipGap ?: 0f) < 38f || hand.fingertips.size < 3) return null
            var extended = 0
            var x = 0f
            var y = 0f
            var z = 0f
            for (tip in hand.fingertips) {
                val length = StageGeometry.distanceSquared(palm, tip)
                if (length > 170f*170f) return null
                if (length >= 65f*65f && (hand.wrist == null ||
                    StageGeometry.distanceSquared(hand.wrist, tip) >= 112f*112f)) extended++
                x += tip.x - palm.x
                y += tip.y - palm.y
                z += tip.z - palm.z
            }
            if (extended < 3) return null
            val weight = .5f / hand.fingertips.size
            return StagePoint(palm.x + x*weight, palm.y + y*weight, palm.z + z*weight)
        }

        fun step(now: Long, hand: TrackedGrip?, center: StagePoint): BrushDirection? {
            val palm = hand?.palm
            val point = if (palm != null) anchor(hand, palm) else null
            if (palm == null || point == null || (contact != null && now - began > 260L)) {
                clear()
                return null
            }
            val from = previous
            val elapsed = now - lastAt
            val movement = if (from == null) 0f else sqrt(StageGeometry.distanceSquared(from, point))
            // A skeleton discontinuity or stale frame is not a fast brush.
            if (elapsed !in 0L..90L || movement > minOf(205f, 12f + maxOf(20L, elapsed)*3.8f))
                clear()
            previous = point
            lastAt = now
            if (!armed) {
                armed = StageGeometry.distanceSquared(palm, center) > sq(PALM + 12f) &&
                    hand.fingers.none { StageGeometry.distanceSquared(it, center) <= sq(FINGER + 12f) }
                return null
            }
            // Display refresh can run faster than the hand provider. Keep the
            // displacement through duplicate samples to avoid visible chatter.
            if (from == null || movement < .001f) return null
            val dx = (point.x - from.x) / movement
            val dy = (point.y - from.y) / movement
            val dz = (point.z - from.z) / movement

            // Sweep each pad along the hand's motion. Count only travel inside
            // the spherical shell, including a complete crossing between frames.
            // Distances run backwards from this sample along the unit vector.
            var entry = -1f
            var exit = movement
            fun pad(at: StagePoint, radius: Float) {
                val x = at.x - center.x
                val y = at.y - center.y
                val z = at.z - center.z
                val along = x*dx + y*dy + z*dz
                val chord = radius*radius - (x*x + y*y + z*z - along*along)
                if (chord < 0f) return
                val half = sqrt(chord)
                if (along + half < 0f || along - half > movement) return
                entry = maxOf(entry, minOf(movement, along + half))
                exit = minOf(exit, maxOf(0f, along - half))
            }
            pad(palm, PALM)
            for (finger in hand.fingers) pad(finger, FINGER)
            if (entry < 0f) {
                if (contact != null) clear()
                return null
            }
            val start = contact ?: StagePoint(point.x - dx*entry, point.y - dy*entry,
                point.z - dz*entry).also { contact = it; began = now }
            val x = point.x - dx*exit - start.x
            val y = point.y - dy*exit - start.y
            val z = point.z - dz*exit - start.z
            val major = maxOf(abs(x), abs(y))
            val minor = minOf(abs(x), abs(y))
            val scale = minOf(.8f, 28f / sqrt(x*x + y*y + z*z).coerceAtLeast(1f))
            offset = StagePoint(x*scale, y*scale, z*scale*.35f)
            if (major >= 32f && major >= maxOf(minor, abs(z))*1.25f) {
                return if (abs(x) > abs(y)) {
                    if (x > 0) BrushDirection.RIGHT else BrushDirection.LEFT
                } else if (y > 0) BrushDirection.UP else BrushDirection.DOWN
            }
            if (exit > 0f || abs(z) > 36f) clear()
            return null
        }
    }

    companion object {
        private val ZERO = StagePoint(0f, 0f, 0f)
        private const val FINGER = StageGeometry.RADIUS + 10f
        private const val PALM = StageGeometry.RADIUS + 17f
        private fun sq(mm: Float) = mm*mm
    }
}
