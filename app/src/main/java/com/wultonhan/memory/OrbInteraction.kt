package com.wultonhan.memory

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** All positions are in the album root's local millimetres, including the eyes. */
internal data class GripView(val eye: StagePoint, val right: StagePoint, val up: StagePoint) {
    // Safety limits are relative to the wearer. After walking over to
    // a rail the initial stage bounds may be behind the entire hand.
    fun place(hand: StagePoint, dx: Float, dy: Float, dz: Float): StagePoint {
        if (this === DEFAULT) return StageGeometry.moved(hand,dx,dy,dz)
        val x = hand.x+dx-eye.x
        val y = hand.y+dy-eye.y
        val z = hand.z+dz-eye.z
        val bx = right.y*up.z - right.z*up.y
        val by = right.z*up.x - right.x*up.z
        val bz = right.x*up.y - right.y*up.x
        val local = StagePoint(x*right.x+y*right.y+z*right.z,
            x*up.x+y*up.y+z*up.z, x*bx+y*by+z*bz)
        val bounded = StageGeometry.moved(local,0f,0f,0f)
        if (local == bounded) return StagePoint(hand.x+dx,hand.y+dy,hand.z+dz)
        return StagePoint(eye.x + right.x*bounded.x + up.x*bounded.y + bx*bounded.z,
            eye.y + right.y*bounded.x + up.y*bounded.y + by*bounded.z,
            eye.z + right.z*bounded.x + up.z*bounded.y + bz*bounded.z)
    }

    companion object {
        val DEFAULT = GripView(StagePoint(0f,0f,0f), StagePoint(1f,0f,0f), StagePoint(0f,1f,0f))
    }
}

internal data class TrackedGrip(
    val pinch: StagePoint, val active: Boolean, val palm: StagePoint?,
    val wrist: StagePoint?, val fingers: List<StagePoint>, val indexTip: StagePoint? = null,
    val tipGap: Float? = null,
    // Non-thumb tips separate a Poke from a four-finger brush. A pointer pose alone cannot push a ball.
    val fingertips: List<StagePoint> = emptyList(),
    val indexBase: StagePoint? = null, val littleBase: StagePoint? = null,
) {
    // On a brief joint dropout keep the same hand envelope, in the same
    // pose relative to the pinch. Never borrow the other hand's joints.
    fun at(point: StagePoint): TrackedGrip {
        if (point == pinch) return this
        fun move(p: StagePoint) = StagePoint(p.x + (point.x-pinch.x),
            p.y + (point.y-pinch.y),p.z + (point.z-pinch.z))
        return copy(pinch = point, palm = palm?.let(::move), wrist = wrist?.let(::move),
            fingers = fingers.map(::move), indexTip = indexTip?.let(::move),
            fingertips = fingertips.map(::move), indexBase = indexBase?.let(::move),
            littleBase = littleBase?.let(::move))
    }
}

internal data class GripSample(
    val view: GripView = GripView.DEFAULT, val left: TrackedGrip? = null, val right: TrackedGrip? = null
) {
    fun hand(side: Float) = if (side < 0f) left else right

    // An indirect pointer can report a distant proxy on the opposite side.
    // A unique active skeleton is authoritative even for crossed arms.
    fun match(pose: StagePoint?): Float? {
        val lActive = left?.active == true
        val rActive = right?.active == true
        if (lActive != rActive) {
            val side = if (lActive) -1f else 1f
            // PICO's pointer Down can lead the matching joint closure by a
            // frame. A resting pinch across the body must not lock ownership
            // while the fingers next to the pointer are still closing.
            val closing = hand(-side)
            if (pose != null && closing != null && (closing.tipGap ?: Float.MAX_VALUE) <= 44f &&
                StageGeometry.distanceSquared(closing.pinch,pose) < 60f*60f &&
                StageGeometry.distanceSquared(checkNotNull(hand(side)).pinch,pose) > 100f*100f) return null
            return side
        }
        if (pose == null || !lActive || right == null) return null
        val l = StageGeometry.distanceSquared(left.pinch, pose)
        val r = StageGeometry.distanceSquared(right.pinch, pose)
        if (min(l,r) > 150f*150f || l == r) return null
        return if (l < r) -1f else 1f
    }
}

/** A gesture owns one hand until release, even when it crosses the midline.
 * Track drag intent from physical travel, never from the automatic grip offset. */
internal class RimContact(
    private val down: StagePoint, private val initial: StagePoint,
    device: StagePoint?, first: GripSample, physicalSide: Float? = null
) {
    private var deviceStart = device
    private var raw = device
    private var fallback = initial
    private var confirmed = physicalSide ?: first.match(device)
    private var firstPinch: StagePoint? = null
    private var reach = RimGrip.OFFSET
    private var clearMs = 0f
    private var stable: StagePoint? = null
    private var lastNanos = 0L
    private var missingMs = 0f
    private var noJointsMs = 0f
    private var fallbackOrigin: StagePoint? = null
    private var fallbackBase: StagePoint? = null
    private var side = confirmed ?: RimGrip.side(device ?: initial, first.view)
    val handSide: Float get() = side
    val lockedSide: Float? get() = confirmed
    var view = first.view
        private set
    var body: TrackedGrip? = null
        private set
    var anchor = device ?: initial
        private set
    var target = initial
        private set
    var dragged = false
        private set
    val tracked get() = deviceStart != null || confirmed != null

    init { resolve(first) }

    private fun travel(at: StagePoint, start: StagePoint): Boolean {
        val distance = StageGeometry.distanceSquared(at, start)
        if (distance >= 22f*22f) dragged = true
        return distance >= 8f*8f
    }

    fun input(pointer: StagePoint?, device: StagePoint?): Boolean {
        if (device != null) {
            if (deviceStart == null) {
                deviceStart = device
                if (confirmed == null) side = RimGrip.side(device, view)
            }
            raw = device
            // Wrist pose changes are not drag intent once the fingers own the gesture.
            if (confirmed != null) return StageGeometry.distanceSquared(device, checkNotNull(deviceStart)) >= 8f*8f
            return travel(device, checkNotNull(deviceStart))
        }
        if (pointer == null || tracked) return false
        fallback = StagePoint(initial.x+pointer.x-down.x, initial.y+pointer.y-down.y, initial.z+pointer.z-down.z)
        return travel(pointer, down)
    }

    private fun stabilize(at: StagePoint, dtMs: Float): StagePoint {
        val previous = stable ?: return at
        val distance = sqrt(StageGeometry.distanceSquared(previous, at))
        if (distance <= 2.25f) return previous
        if (distance >= 12f) return at
        // Stationary tremor is heavily damped. Intentional motion gets a much
        // shorter time constant and a bounded lag, regardless of frame rate.
        val u = (distance-2.25f)/9.75f
        val tau = 65f*(1f-u)*(1f-u)
        val alpha = max(1f - 3.5f/distance, dtMs/(dtMs+tau))
        return previous.interpolate(at, alpha)
    }

    fun resolve(sample: GripSample, nowNanos: Long = System.nanoTime()) {
        val dtMs = if (lastNanos == 0L) 11f else ((nowNanos-lastNanos)*1e-6f).coerceIn(8f, 34f)
        lastNanos = nowNanos
        if (sample.view !== GripView.DEFAULT) view = sample.view
        if (confirmed == null) sample.match(raw)?.let {
            confirmed = it
            side = it
            stable = null
        }
        val current = confirmed?.let { sample.hand(it) }?.takeIf { it.active }
        if (current != null) {
            noJointsMs = if (current.fingers.isEmpty() && current.palm == null) noJointsMs + dtMs else 0f
            body = if (noJointsMs > 0f && noJointsMs < 55f)
                body?.at(current.pinch) ?: current else current
            missingMs = 0f
            fallbackOrigin = null
            anchor = current.pinch
        } else if (firstPinch == null) {
            anchor = raw ?: fallback
        } else {
            // Brief occlusion: retain the last skeleton, contact and clearance.
            // On prolonged loss, follow fresh *deltas* without snapping to
            // the wrist, the gaze hit or the other hand's colour selection.
            missingMs += dtMs
            val device = raw
            if (missingMs < 110f || device == null) return
            if (fallbackOrigin == null) {
                fallbackOrigin = device
                fallbackBase = anchor
            }
            val origin = checkNotNull(fallbackOrigin)
            val base = checkNotNull(fallbackBase)
            if (device == origin && anchor == base) return
            anchor = StagePoint(base.x+device.x-origin.x, base.y+device.y-origin.y, base.z+device.z-origin.z)
            body = body?.at(anchor)
        }
        val pinned = stabilize(anchor,dtMs)
        stable = pinned
        if (confirmed != null) {
            val start = firstPinch
            if (start == null) firstPinch = pinned else travel(pinned, start)
        }

        val desired = RimGrip.center(pinned, side, view, body)
        val required = sqrt(StageGeometry.distanceSquared(pinned,desired)).coerceIn(RimGrip.OFFSET,194f)
        // Clear a newly raised finger immediately. Keep a few mm of reserve
        // before relaxing inward so noisy finger joints cannot pump the ball.
        clearMs = if (required > RimGrip.OFFSET + .01f) 0f else clearMs + dtMs
        reach = when {
            required > reach + .01f -> min(194f,required + 3.5f)
            clearMs < 70f && reach-required < 7f -> reach
            else -> max(required,reach - .52f*dtMs)
        }
        val next = if (reach-required <= .01f) desired else RimGrip.center(pinned,side,view,body,reach)
        target = if (RimGrip.rimVisible(anchor,next,view) && RimGrip.handClear(next,body,view)) next
            else RimGrip.center(anchor,side,view,body,reach)
    }
}

/** A single contact rule for near touch and remote summon. */
internal object RimGrip {
    // Keep the base pose independent of when the SDK starts reporting
    // fingertips. The extra millimetre covers binocular parallax at pinch.
    private const val FINGER_PAD = 16f
    const val OFFSET = StageGeometry.RADIUS + FINGER_PAD + 1f
    const val CLEARANCE = StageGeometry.RADIUS + 6f

    fun side(hand: StagePoint, view: GripView = GripView.DEFAULT) =
        if ((hand.x-view.eye.x)*view.right.x + (hand.y-view.eye.y)*view.right.y +
            (hand.z-view.eye.z)*view.right.z < 0f) -1f else 1f

    fun center(hand: StagePoint, side: Float, view: GripView = GripView.DEFAULT,
               body: TrackedGrip? = null, reach: Float = OFFSET): StagePoint {
        val x = hand.x - view.eye.x
        val y = hand.y - view.eye.y
        val z = hand.z - view.eye.z
        val d2 = max(1f, x*x + y*y + z*z)
        // Project the headset's diagonal on the sightline tangent. In
        // perspective this keeps the projected contact at 4:30 or 7:30.
        // Wrist rotation never rotates this basis or the video.
        fun candidate(horizontal: Float, vertical: Float, radius: Float): StagePoint {
            val ax = horizontal*view.right.x + vertical*view.up.x
            val ay = horizontal*view.right.y + vertical*view.up.y
            val az = horizontal*view.right.z + vertical*view.up.z
            val k = (x*ax + y*ay + z*az) / d2
            val dx = ax - x*k
            val dy = ay - y*k
            val dz = az - z*k
            val amount = radius / max(.001f, sqrt(dx*dx + dy*dy + dz*dz))
            return view.place(hand, dx*amount, dy*amount, dz*amount)
        }
        fun safe(c: StagePoint) = rimVisible(hand, c, view) && handClear(c, body, view)
        // First keep the same diagonal. A turned palm may protrude farther
        // than the two finger pads, so slide outward just enough to clear it.
        var radius = reach.coerceIn(OFFSET, 194f)
        val contact = candidate(-side, 1f, radius)
        if (safe(contact)) return contact
        while (radius < 194f) {
            var lo = radius
            radius = min(radius + 6f, 194f)
            val p = candidate(-side, 1f, radius)
            if (safe(p)) {
                // Refine the last step so an extended fingertip does not
                // quantize the apparent distance in visible 6 mm jumps.
                var hi = radius
                repeat(5) {
                    val mid = (lo+hi)*.5f
                    if (safe(candidate(-side,1f,mid))) hi = mid else lo = mid
                }
                return candidate(-side,1f,hi)
            }
        }
        // Prefer the same lower quadrant when the face/ear limits or a
        // raised finger prevent a diagonal contact.
        for (v in 0..1) {
            for (r in 0..8) {
                val p = candidate(if (v == 0) -side else -.3f*side, if (v == 0) .3f else 1f, OFFSET + 12f*r)
                if (safe(p)) return p
            }
        }
        // Outside the playable volume the head clearance limit wins.
        if (rimVisible(hand,contact,view)) return contact
        for (i in 0..3) {
            val p = view.place(hand, 0f, (if (i%2 == 0) 1 else -1)*OFFSET*(1+i/2), 0f)
            if (rimVisible(hand,p,view)) return p
        }
        return view.place(hand, 0f, if (hand.y > 0f) -OFFSET else OFFSET, 0f)
    }

    // The distance from the centre to each eye's finger ray must exceed
    // the ball radius plus the projected thickness of the finger or palm.
    private fun clear(point: StagePoint, center: StagePoint, view: GripView, pad: Float): Boolean {
        val dx = center.x - point.x
        val dy = center.y - point.y
        val dz = center.z - point.z
        val dist2 = dx*dx + dy*dy + dz*dz
        val physical = StageGeometry.RADIUS + pad
        if (dist2 < physical*physical) return false
        fun eye(offset: Float): Boolean {
            val x = point.x - view.eye.x - offset*view.right.x
            val y = point.y - view.eye.y - offset*view.right.y
            val z = point.z - view.eye.z - offset*view.right.z
            val d2 = max(1f, x*x+y*y+z*z)
            val dot = dx*x + dy*y + dz*z
            val radius = StageGeometry.RADIUS + pad * max(1f, 1f + dot/d2)
            return dist2 - dot*dot/d2 >= radius*radius
        }
        return eye(-32f) && eye(32f)
    }

    internal fun handClear(center: StagePoint, body: TrackedGrip?, view: GripView): Boolean {
        if (body == null) return true
        // The native hand cutout includes the skin outside the joint
        // centres. Reserve a small margin for occlusion and tracking lag.
        if (body.palm != null && !clear(body.palm,center,view,45f)) return false
        if (body.wrist != null && !clear(body.wrist,center,view,35f)) return false
        if (body.indexTip != null && !clear(body.indexTip,center,view,FINGER_PAD)) return false
        for (i in body.fingers.indices) if (!clear(body.fingers[i],center,view,FINGER_PAD)) return false
        return true
    }

    internal fun rimVisible(hand: StagePoint, center: StagePoint, view: GripView) =
        clear(hand, center, view, 6f)

    /** Route the last part of the flight past the fingers on the contact
     * side. This also limits the spring overshoot when the hand moves. */
    fun flight(from: StagePoint, hand: StagePoint, target: StagePoint, fraction: Float,
               view: GripView = GripView.DEFAULT, body: TrackedGrip? = null): StagePoint {
        val p = StageGeometry.summon(from, target, fraction)
        if (fraction <= 0f) return from
        if (fraction >= 1f) return target
        fun clear(q: StagePoint) = rimVisible(hand,q,view) && handClear(q,body,view)
        if (clear(p)) return p
        if (fraction >= .78f) return target

        // A ball leaving the right rail can cross the right hand's
        // silhouette while still far behind it. Route around the projected
        // hand along the normal to the flight plane, towards the grip rim.
        val hx = hand.x-view.eye.x
        val hy = hand.y-view.eye.y
        val hz = hand.z-view.eye.z
        val dx = from.x-target.x
        val dy = from.y-target.y
        val dz = from.z-target.z
        var nx = hy*dz-hz*dy
        var ny = hz*dx-hx*dz
        var nz = hx*dy-hy*dx
        var len = sqrt(nx*nx+ny*ny+nz*nz)
        if (len < 1f) {
            nx = view.up.x; ny = view.up.y; nz = view.up.z
            len = 1f
        }
        if ((target.x-hand.x)*nx+(target.y-hand.y)*ny+(target.z-hand.z)*nz < 0f) len = -len
        fun shifted(push: Float): StagePoint {
            val k = push/len
            return p.copy(x=p.x+nx*k, y=p.y+ny*k, z=p.z+nz*k)
        }
        // Keep the launch continuous even if the pinch starts directly
        // over the ball. Refine only the obstructed part of the path.
        val limit = min(264f, fraction*790f)
        var low = 0f
        while (low < limit) {
            var high = min(limit,low+14f)
            if (clear(shifted(high))) {
                repeat(5) {
                    val mid = (low+high)*.5f
                    if (clear(shifted(mid))) high = mid else low = mid
                }
                return shifted(high)
            }
            low = high
        }
        val edge = shifted(limit)
        return if (StageGeometry.distanceSquared(edge, hand) >= CLEARANCE*CLEARANCE) edge else target
    }
}

/** Keeps the foreground grip exact. A ball behind it yields visually instead
 * of pulling the user's fingers out of place or changing its cabinet address. */
internal object OrbSpacing {
    private const val R = StageGeometry.RADIUS
    private const val GAP = 2f
    private const val FADE = 12f
    private const val EYE = 32f
    private const val D = 2f*R + GAP

    private fun projectedGap(a: StagePoint, b: StagePoint, eyeX: Float): Float {
        // Compare the two tangent cones about one eye. At contact their
        // half-angles add. Use the cosine sum directly, avoiding acos/asin.
        val ax = a.x - eyeX
        val bx = b.x - eyeX
        val dot = ax*bx + a.y*b.y + a.z*b.z
        if (dot <= 0f) return FADE
        val ta = sqrt(max(0f, ax*ax + a.y*a.y + a.z*a.z - R*R))
        val tb = sqrt(max(0f, bx*bx + b.y*b.y + b.z*b.z - R*R))
        val margin = ta*tb - R*R - dot
        if (margin <= 0f) return 0f
        return margin * (2f/R) * (ta*tb) / max(1f, (ta+tb)*(ta+tb))
    }

    fun opacity(a: StagePoint, b: StagePoint): Float {
        val distance = StageGeometry.distanceSquared(a,b)
        if (distance <= D*D) return 0f
        val physical = if (distance >= (D+FADE)*(D+FADE)) FADE else sqrt(distance)-D
        val gap = min(physical, min(projectedGap(a,b,-EYE), projectedGap(a,b,EYE)))
        val t = (gap / FADE).coerceIn(0f, 1f)
        return t*t*(3f - 2f*t)
    }
}

/**
 * A PICO pointer stream can end when the other index finger starts poking.
 * From that moment follow only the original skeleton, never the new pointer.
 * A single-hand release without secondary input still ends via the pointer.
 */
internal class GripRelease {
    enum class Decision { KEEP, DROP, CANCEL }
    private var ended: Long? = null
    private var pending = Decision.DROP
    private var otherUntil = -1L
    private var twoHands = false
    private var opened: Long? = null
    private var missing: Long? = null
    val detached get() = ended != null

    fun otherTouch(now: Long) {
        otherUntil = now + 350L
        if (detached) twoHands = true
    }

    fun end(now: Long, released: Boolean, confirmed: Boolean, active: Boolean?): Decision {
        if (detached) return Decision.KEEP
        pending = if (released) Decision.DROP else Decision.CANCEL
        if (!confirmed || (active == false && now > otherUntil)) return pending
        ended = now
        twoHands = now <= otherUntil
        return step(now, active)
    }

    // null means the confirmed hand is temporarily lost, not open.
    fun step(now: Long, active: Boolean?): Decision {
        val start = ended
        if (start == null) {
            // A re-grab can lose its Up when the active pointer changes.
            // Only a continuously tracked, open owner can end it this way.
            if (active != false) {
                opened = null
                return Decision.KEEP
            }
            val openAt = opened ?: now.also { opened = it }
            return if (now - openAt >= 120L) Decision.DROP else Decision.KEEP
        }
        if (active == null) {
            opened = null
            val lostAt = missing ?: now.also { missing = it }
            return if (now-lostAt >= 250L) Decision.CANCEL else Decision.KEEP
        }
        missing = null
        if (!twoHands && now-start >= 100L) return pending
        if (active) opened = null else {
            val openAt = opened ?: now.also { opened = it }
            if (now-openAt >= 65L) return if (twoHands) Decision.DROP else pending
        }
        return Decision.KEEP
    }
}
