package com.wultonhan.memory

/** Only a leading index finger opens the card. A spread hand moving
 * sideways over the same glass must remain a brush, including on Poke. */
internal class ProjectorTap {
    private val left = Finger()
    private val right = Finger()
    private var after = 0L

    fun reset(now: Long, delay: Long = 0L) {
        left.outside = null
        right.outside = null
        after = now + delay
    }

    fun touch(hands: GripSample, center: StagePoint, now: Long): Boolean {
        if (now < after) return false
        val contact = left.step(hands.left,center,now) || right.step(hands.right,center,now)
        if (contact) reset(now,350L)
        return contact
    }

    fun poke(hands: GripSample, center: StagePoint, now: Long): Boolean {
        if (now < after) return false
        // A native fingertip event needs no second contact. With joints,
        // disambiguate the closest hand from a flat swipe or closing pinch.
        val hand = listOfNotNull(hands.left,hands.right).filter { it.indexTip != null }
            .minByOrNull { StageGeometry.distanceSquared(checkNotNull(it.indexTip),center) }
        if (hand != null && !pointing(hand,center)) return false
        reset(now,350L)
        return true
    }

    private class Finger {
        var outside: Long? = null
        fun step(hand: TrackedGrip?, center: StagePoint, now: Long): Boolean {
            val tip = hand?.indexTip
            if (tip == null || hand.active) {
                outside = null
                return false
            }
            val d = StageGeometry.distanceSquared(tip,center)
            if (d >= CLEAR*CLEAR) outside = now
            if (d > TOUCH*TOUCH) return false
            val from = outside ?: return false
            outside = null
            return now-from in 0..450L && pointing(hand,center)
        }
    }

    companion object {
        private const val TOUCH = StageGeometry.RADIUS + 7f
        private const val CLEAR = StageGeometry.RADIUS + 23f

        internal fun pointing(hand: TrackedGrip, center: StagePoint): Boolean {
            val tip = hand.indexTip ?: return false
            if (hand.active || (hand.tipGap ?: 60f) < 36f) return false
            val palm = hand.palm ?: return hand.fingertips.isEmpty()
            if (StageGeometry.distanceSquared(palm,center) < 103f*103f) return false
            if (hand.fingertips.size < 3) return true
            val dx = tip.x - palm.x
            val dy = tip.y - palm.y
            val dz = tip.z - palm.z
            val reach = dx*dx + dy*dy + dz*dz
            if (reach < 62f*62f) return false
            // Require the index to lead along the hand's own pointing axis,
            // even when the little finger is nearer a side of the sphere.
            val margin = 15f * kotlin.math.sqrt(reach)
            var beside = 0
            for (p in hand.fingertips) {
                if (p == tip) continue
                val projection = (p.x-palm.x)*dx + (p.y-palm.y)*dy + (p.z-palm.z)*dz
                if (projection >= reach - margin) beside++
            }
            return beside == 0
        }
    }
}
