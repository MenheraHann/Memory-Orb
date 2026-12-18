package com.wultonhan.memory

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

/** One frame timestamp for the whole shelf. A slow decode or a resumed
 * Stage must not skip from the first animation frame straight to the last. */
internal class ShelfClock {
    private var previous = 0L
    fun step(nanos: Long): Float {
        val elapsed = if (previous == 0L) 0f else (nanos - previous) / 1_000_000f
        previous = nanos
        return elapsed.coerceIn(0f, 32f)
    }
}

/** Return the exact glass to its assigned spot, with zero endpoint velocity. */
internal class OrbReturn(val from: StagePoint, val to: StagePoint, seating: Boolean, lane: Int = -1,
                         val approach: StagePoint? = null) {
    private val distance = sqrt(StageGeometry.distanceSquared(from, to))
    private val toRail = lane >= 0 && !seating && GlassRailGeometry.onRail(to)
    private val slide = toRail && distance <= 202f && GlassRailGeometry.onRail(from)
    private val arc = if (slide) atan2(from.x,-from.z)*GlassRailGeometry.RANGE else 0f
    private val destination = if (slide) atan2(to.x,-to.z)*GlassRailGeometry.RANGE else 0f
    private val turn = if (slide && lane == RailWindows.TIME && abs(from.y-to.y) > .001f)
        TimeRail.Turn(arc,from.y,destination,to.y) else null
    private val duration = if (approach != null) 315f else if (slide) 240f else if (seating) (138f + .42f * distance).coerceAtMost(280f)
        else (238f + .32f * distance).coerceAtMost(600f)
    private val lift = min(if (seating) 12f else 78f, distance * .115f)
    private var elapsed = 0f
    val complete get() = elapsed >= duration

    fun advance(milliseconds: Float): StagePoint {
        elapsed += milliseconds
        if (complete) return to
        if (elapsed <= 0f) return from
        val t = elapsed / duration
        val s = t*t*t*(10f + t*(-15f + 6f*t))
        val point = from.interpolate(to,s)
        if (slide) {
            val p = turn?.sample(s) ?: GlassRailGeometry.point(arc + (destination-arc)*s,point.y)
            return p.copy(scale=point.scale)
        }
        if (approach != null) {
            val arc = 4f * s * (1f-s)
            val incoming = point.copy(x = point.x + approach.x * arc, y = point.y + approach.y * arc,
                z = point.z + approach.z * arc)
            return if (GlassRailGeometry.onRail(from)) GlassRailGeometry.clearNeighbours(from,incoming,t) else incoming
        }
        val p = point.copy(y = point.y + lift*4f*s*(1f-s))
        return if (toRail) GlassRailGeometry.clearNeighbours(to,p,1f-t) else p
    }
}

/** A seated ball behaves like a short, spring-loaded detent. The broad
 * drop target is deliberately independent of this two-sphere contact.
 * All distances are in millimetres, measured at the glass, not the pinch. */
internal class SocketExchange(val id: String, private val socket: StagePoint) {
    private var direction = StagePoint(if (socket.x >= 0f) 1f else -1f, 0f, 0f)
    private var offset = 0f
    private var velocity = 0f
    val progress get() = (offset / TRAVEL).coerceIn(0f, 1f)
    val opacity get() = 1f - progress * progress * (3f - 2f * progress)
    val ejected get() = offset >= TRAVEL
    val atRest get() = offset == 0f

    /** The incoming surface is a hard constraint. The spring follows only
     * on withdrawal, so the moving glass never sinks into the seated one. */
    fun advance(contact: StagePoint?, milliseconds: Float): StagePoint {
        if (!ejected) {
            val gap = if (contact == null) DIAMETER else sqrt(StageGeometry.distanceSquared(contact,socket))
            val required = (DIAMETER - gap).coerceAtLeast(0f)
            if (required > 0f && gap > 1f && contact != null) {
                direction = StagePoint((socket.x-contact.x)/gap, (socket.y-contact.y)/gap,
                    (socket.z-contact.z)/gap)
            }
            if (required >= offset) {
                offset = required
                velocity = 0f
            } else {
                val dt = milliseconds.coerceIn(0f,32f)*.001f
                val speed = 39f
                val decay = exp(-speed * dt)
                val d = offset - required
                val v = velocity + speed*d
                offset = required + (d + v*dt)*decay
                velocity = (velocity - v*dt*speed)*decay
                if (offset-required < .08f) {
                    offset = required
                    velocity = 0f
                }
            }
        }
        if (atRest) return socket
        return socket.copy(x = socket.x + direction.x*offset, y = socket.y + direction.y*offset,
            z = socket.z + direction.z*offset)
    }

    companion object {
        const val DIAMETER = 2f * StageGeometry.RADIUS
        private const val TRAVEL = DIAMETER - 56f
        fun contact(p: StagePoint, socket: StagePoint, dragged: Boolean, ray: Boolean): StagePoint? {
            if (!dragged || p.z !in -1020f..-260f) return null
            val distance = StageGeometry.distanceSquared(p,socket)
            // With no hand tracking, the SDK supplies only a ray. In that
            // case evaluate the closest approach on the projector plane.
            if (ray) {
                val k = socket.z / p.z
                val projected = StagePoint(p.x*k,p.y*k,socket.z)
                if (StageGeometry.distanceSquared(projected,socket) < min(distance,DIAMETER*DIAMETER))
                    return projected
            }
            return p.takeIf { distance < DIAMETER*DIAMETER }
        }
    }
}

/** One approach per grip. Pointer IDs may be shared or reassigned by PICO,
 * so a pointer Down alone cannot identify a tap from the free hand. */
internal class OffhandTap {
    private var outside: StagePoint? = null
    private var outsideAt = 0L

    fun touches(owner: Float?, hands: GripSample, center: StagePoint, now: Long): Boolean {
        val free = owner?.let { hands.hand(-it) }
        val tip = free?.indexTip
        if (owner == null || hands.hand(owner)?.active != true || tip == null || free.active) {
            outside = null
            return false
        }
        val distance = StageGeometry.distanceSquared(tip, center)
        val clear = StageGeometry.RADIUS + 30f
        if (distance >= clear * clear) {
            outside = tip
            outsideAt = now
            return false
        }
        val start = outside ?: return false
        val surface = StageGeometry.RADIUS + 6f
        if (distance > surface * surface) return false
        outside = null
        // Measure both tips against the *current* centre. Moving the orb
        // into a resting finger, or a few mm of jitter, cannot count as a tap.
        return now - outsideAt in 0L..450L &&
            sqrt(StageGeometry.distanceSquared(start, center)) - sqrt(distance) >= 14f
    }
}

/** A frozen editor accepts exactly one colour change per touch. A tap
 * opening it must not also be interpreted as selecting or re-grabbing. */
internal class FloatingSelection(val id: String, private val appeared: Long) {
    private var blockedUntil = appeared + 200L
    private var lastLeft: MemoryTone? = null
    private var lastRight: MemoryTone? = null
    private var armed = true

    fun ready(now: Long) = now - appeared >= 200L
    fun choose(now: Long): Boolean {
        if (now < blockedUntil) return false
        blockedUntil = now + 200L
        return true
    }

    fun contact(left: MemoryTone?, right: MemoryTone?, interactive: Boolean = true): MemoryTone? {
        // If the keyboard leaves a fingertip over a reappearing swatch,
        // record the overlap without treating it as a new touch.
        val result = left?.takeIf { lastLeft != it } ?: right?.takeIf { lastRight != it }
        lastLeft = left
        lastRight = right
        val accept = armed && interactive
        armed = interactive
        return if (accept) result else null
    }
}
