package com.wultonhan.memory

import kotlin.math.sqrt

/** Resolve a rank or an in-between sample on the continuous path. */
@JvmOverloads internal fun railPoint(lane: Int, position: Float, oddFirstRow: Boolean, swapped: Boolean,
                       firstRow: Int = 0, slide: Float = 0f): StagePoint {
    if (lane != RailWindows.TIME) return GlassRailGeometry.column(lane, position-slide, swapped)
    val index = position.toInt()
    val start = TimeRail.stop(index, firstRow)
    val s = if (position == index.toFloat()) start else
        start + (TimeRail.stop(index+1, firstRow)-start)*(position-index)
    return TimeRail.point(s,oddFirstRow,swapped,slide)
}

/** One constrained bead. The head of an unsupported run falls first.
 * Positions stay continuous across metadata updates and mid-fall reversals. */
internal class RailBody @JvmOverloads constructor(val key: String, val lane: Int, start: Int, val firstRow: Int = 0) {
    private val time = lane == RailWindows.TIME
    private fun rest(i: Int) = if (time) TimeRail.stop(i,firstRow) else i.toFloat()
    private var targetDistance = rest(start)
    // Integrate along the path in physical pitch lengths. Around a bend
    // the arc travelled by each bead can differ even for a single removal.
    var slot = start
        private set
    var position = targetDistance
        private set
    private var speed = 0f
    private var wait = 0f
    private var pushTime = 0f
    private var pushFrom = 0f
    private var fromAbove = false
    private var inlet = Float.NaN
    private var released = false

    fun feedThrough(mouth: Int) {
        inlet = rest(mouth)
        released = false
    }

    private var falling = false
    private var landed = false
    private var clearance = 0f
    val moving get() = falling || pushTime > 0f
    // Forward travel in pitches/s. A rebound, a deliberate gap opening or
    // a vertical free fall should not sound like sustained rolling.
    val rollSpeed get() = if (time && falling && !landed) (-speed).coerceAtLeast(0f) else 0f

    fun aim(target: Int, followers: Int, entering: Boolean = false) {
        if (slot == target) return
        slot = target
        targetDistance = rest(target)
        landed = false
        fromAbove = entering
        pushTime = 0f
        if (position > targetDistance) {
            // Leave 0.04 mm of the 0.2 mm contact tolerance for rounding.
            val endStop = target == 0
            clearance = if (followers == 0 && !endStop)
                1f - (2f * StageGeometry.RADIUS + .04f) / GlassRailGeometry.BALL_STEP else 0f
            // Let the pinched ball clear the rail. A short release wave
            // travels up the stack, even if two rows are joined by a bend.
            if (!falling) wait = if (inlet.isFinite()) .01f + followers*.019f
                else .020f + minOf(4,followers)*.009f + (followers-4).coerceAtLeast(0)*(if (time) .0015f else .002f)
            falling = true
        } else {
            speed = 0f
            falling = false
            if (position < targetDistance) {
                pushFrom = position
                pushTime = PUSH_SECONDS
            }
        }
    }

    @JvmOverloads fun point(odd: Boolean, swapped: Boolean, slide: Float = 0f): StagePoint {
        val p = if (time) TimeRail.point(position, odd, swapped, slide)
            else GlassRailGeometry.column(lane,position-slide,swapped)
        if (inlet.isFinite() && falling && !released) {
            val progress = ((inlet-position)/.68f).coerceIn(0f,1f)
            return p.copy(scale = progress.coerceAtLeast(.001f))
        }
        if (!fromAbove) return p
        // Reach full size before impact so the rebound cannot shrink it.
        return p.copy(scale = ((1f - (position-targetDistance) / (rest(slot+1)-targetDistance)) / .75f).coerceIn(.02f,1f))
    }

    /** Return the speed of a first hard impact, for positional sound. */
    fun step(dt: Float, ahead: RailBody?): Float {
        if (pushTime > 0f) {
            pushTime = (pushTime - dt).coerceAtLeast(0f)
            val t = 1f - pushTime / PUSH_SECONDS
            position = if (pushTime == 0f) targetDistance else
                pushFrom + (targetDistance-pushFrom) * (t*t*t*(10f + t*(-15f + 6f*t)))
            // The lower neighbour can reach a bend before this one.
            // Resolve the true chord during insertion as well as during a fall.
            if (time && ahead != null && pushTime > 0f)
                position = maxOf(position, TimeRail.contact(ahead.position))
            return 0f
        }
        if (!falling) return 0f
        if (wait > 0f) {
            wait -= dt
            return 0f
        }
        // ~8.7 m/s² in a column. The time rail carries the drive along
        // horizontal spans and accelerates through the steep part of a turn.
        val gravity = if (time) 64f + 12f * TimeRail.slope(position) else 64f
        speed -= gravity * dt
        // A long refresh must not gain a whole page of rebound energy.
        if (inlet.isFinite()) speed = speed.coerceAtLeast(if (time) -15f else -12f)
        position += speed * dt
        if (inlet.isFinite() && position <= inlet-.68f) released = true
        // A parked ball (or the end stop) is fixed. Two moving neighbours
        // exchange normal momentum instead, with inelastic restitution.
        val support = ahead?.takeIf { it.falling }
        val floor = when {
            support != null -> if (time) TimeRail.contact(support.position) else support.position + 1f
            !landed || speed > 0f -> targetDistance - clearance
            else -> targetDistance
        }
        if (position > floor) return 0f
        position = floor
        if (support != null) {
            val ratio = if (time) TimeRail.contactRatio(support.position) else 1f
            val following = ratio * support.speed
            val closing = following - speed
            if (support.landed && closing > 0f) {
                // A collision against a rebounding stack can lift the next
                // bead clear. Only the closing velocity supplies separation.
                // Limit the outgoing speed by the incoming energy so a long
                // stack never amplifies its leading impulse.
                val potential = 2f * gravity * maxOf(0f,position-targetDistance)
                val e = if (landed) .445f else .395f
                val available = (speed*speed + potential)*e*e - potential
                val rebound = if (available > 0f && speed < 0f) sqrt(available) else 0f
                speed = if (closing < SETTLE_SPEED || rebound <= following) following
                    else minOf(following + closing * .34f, rebound)
                landed = true
            } else if (closing > 0f) {
                val impulse = (1f + .24f) * closing / (1f + ratio*ratio)
                speed += impulse
                support.speed -= ratio * impulse
            }
            return 0f
        }
        landed = true
        val impact = -speed
        if (impact < (if (time) 2.65f else SETTLE_SPEED)) {
            position = targetDistance
            falling = false
            speed = 0f
            fromAbove = false
            inlet = Float.NaN
        } else {
            // A hard hit loses more energy than a soft tap. Keep the
            // release height consistent across the changing local slope.
            val elasticity = if (impact < 6f) .48f else .37f
            val rebound = impact * elasticity
            speed = sqrt(rebound*rebound + 2f*gravity*(targetDistance-floor))
        }
        return impact
    }

    private companion object {
        const val PUSH_SECONDS = .24f
        const val SETTLE_SPEED = 2.3f
    }
}

/** Bodies are queued in the same bottom-up order as RailWindows.visible.
 * Only moving neighbours are solved. No pairwise tests against other lanes. */
internal class RailDynamics {
    private val bodies = ArrayList<RailBody>()
    private var remainder = 0f
    private var followers = 0
    val active get() = bodies.isNotEmpty()

    fun begin() {
        bodies.clear()
        followers = 0
    }

    // Scrubbing owns just this channel. Other lanes can continue falling.
    fun stopLane(lane: Int) {
        if (bodies.isNotEmpty()) bodies.removeAll { it.lane == lane }
    }

    fun add(body: RailBody, slot: Int, entering: Boolean = false) {
        val prior = bodies.lastOrNull()
        if (prior == null || prior.lane != body.lane || prior.slot + 1 != slot) followers = 0
        body.aim(slot, followers, entering)
        if (body.moving) {
            bodies.add(body)
            followers++
        }
    }

    fun advance(milliseconds: Float, apply: (RailBody) -> Unit, contact: (String) -> Unit) {
        if (!active || !milliseconds.isFinite() || milliseconds <= 0f) return
        remainder += milliseconds.coerceAtMost(32f)
        var hit: String? = null
        while (remainder >= 2f) {
            remainder -= 2f
            var prior: RailBody? = null
            for (body in bodies) {
                val ahead = prior?.takeIf { it.lane == body.lane && it.slot + 1 == body.slot }
                if (body.step(.002f, ahead) > 7f && hit == null) hit = body.key
                prior = body
            }
        }
        for (body in bodies) apply(body)
        bodies.removeAll { !it.moving }
        if (hit != null) contact(hit)
    }
}
