package com.wultonhan.memory

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One pinch, one reference pose. Both the thumb and the ball lane drive
 * the scrollbar upwards with increasing hand height. Only their gains differ. */
internal class RailDrag private constructor(
    val channel: Int, private val base: Float, private val down: Float,
    private val pitch: Float, private val limit: Float,
) {
    private var selected = base

    fun target(y: Float): Float {
        if (!y.isFinite() || !down.isFinite() || !pitch.isFinite() || pitch <= 0f) return selected
        val row = (base + (y-down)/pitch).coerceIn(0f,limit)
        // Enter the next row at 58% and return below 42%. A noisy pose
        // around the midpoint cannot toggle the two rows on every frame.
        selected = when {
            row > selected -> maxOf(selected,floor(row + .42f))
            row < selected -> minOf(selected,ceil(row - .42f))
            else -> selected
        }
        return selected
    }

    companion object {
        fun slot(channel: Int, y: Float, maximum: Int): Float =
            (GlassRailGeometry.handleFraction(channel,y,maximum) * maximum).roundToInt().toFloat()

        fun begin(channel: Int, base: Float, maximum: Int, at: StagePoint,
                  indirect: Boolean, thumb: Boolean, eye: StagePoint = GripView.DEFAULT.eye): RailDrag {
            val travel = when {
                channel > RailWindows.TIME || maximum <= 0 -> 0f
                thumb -> GlassRailGeometry.handleTravel(channel,maximum) / maximum
                channel == RailWindows.TIME -> GlassRailGeometry.ROW_STEP
                else -> GlassRailGeometry.BALL_STEP
            }
            val reach = hypot(at.x-eye.x,at.z-eye.z)
            val ratio = if (indirect && reach.isFinite())
                (reach/GlassRailGeometry.RANGE).coerceIn(.20f,1f) else 1f
            val limit = maximum.coerceAtLeast(0).toFloat()
            return RailDrag(channel,base.coerceIn(0f,limit).roundToInt().toFloat(),at.y,travel*ratio,limit)
        }
    }
}

/** A short, decisive movement into a single detent. No overshoot or queued fling. */
internal class RailStep(val lane: Int, private val from: Float, val target: Float) {
    private var elapsed = 0f
    val complete get() = elapsed >= DURATION_MS

    fun advance(dt: Float): Float {
        if (dt.isFinite() && dt > 0f) elapsed += dt
        if (complete) return target
        val rest = 1f - elapsed/DURATION_MS
        return from + (target-from)*(1f-rest*rest*rest)
    }

    private companion object { const val DURATION_MS = 78f }
}
