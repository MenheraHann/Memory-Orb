package com.wultonhan.memory

import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A short, circular light volume in the socket's own coordinates. The
 * screen supplies a direction only. The light never touches its surface. */
internal class ProjectionBeam(socket: StagePoint) {
    val source = ProjectionOptics.emitter(socket)
    private val dx = (socket.x - source.x) / ProjectionOptics.EMITTER_DISTANCE
    private val dy = (socket.y - source.y) / ProjectionOptics.EMITTER_DISTANCE
    private val dz = (socket.z - source.z) / ProjectionOptics.EMITTER_DISTANCE
    val axis = Vector3(dx, dy, dz)
    private val horizontal = sqrt(dx * dx + dz * dz)

    // Axis and two perpendicular unit vectors. Same basis for both eyes,
    // including when the projector is moved to the left of the viewer.
    private fun local(distance: Float, u: Float, v: Float) = Vector3(
        (dx * distance + (-dz * u - dx * dy * v) / horizontal) * .001f,
        (dy * distance + horizontal * v) * .001f,
        (dz * distance + (dx * u - dz * dy * v) / horizontal) * .001f
    )

    fun laser(t: Float, u: Float, v: Float): Vector3 {
        val radius = 18f - 4f * t
        // End just inside the glass. The orb shader supplies the caustic.
        return local(t * (ProjectionOptics.EMITTER_DISTANCE - .90f * StageGeometry.RADIUS),
            radius * u, radius * v)
    }

    fun cone(t: Float, u: Float, v: Float): Vector3 {
        val distance = LENGTH * t
        val radius = (.27f + SLOPE * distance) * StageGeometry.RADIUS
        return local(distance * StageGeometry.RADIUS, radius * u, radius * v)
    }

    // One watertight convex proxy, culled on its back faces. The shader
    // integrates through the volume once per eye ray. The extra 4% on
    // the radius places all polygon edges beyond the density cutoff.
    fun proxy(): MeshModel {
        val segments = 16
        val positions = ArrayList<Vector3>(2 * segments + 2)
        val indices = ArrayList<Int>(12 * segments)
        for (i in 0 until segments) {
            val angle = i * 2 * PI / segments
            val u = 1.04f * cos(angle).toFloat()
            val v = 1.04f * sin(angle).toFloat()
            positions += cone(0f, u, v)
            positions += cone(1f, u, v)
        }
        val near = positions.size
        positions += cone(0f, 0f, 0f)
        positions += cone(1f, 0f, 0f)
        for (i in 0 until segments) {
            val a = 2 * i
            val b = 2 * ((i + 1) % segments)
            indices += listOf(a, a + 1, b, b, a + 1, b + 1)
            indices += listOf(near, a, b, near + 1, b + 1, a + 1)
        }
        return MeshModel(positions, indices)
    }

    companion object {
        const val LENGTH = 3.05f // radii from the ball centre
        private const val SLOPE = .57735026f // tan(30 degrees)

        // Palette colours are sRGB. The ADD material accumulates linear light.
        // Clear glass has a cool rim but transmits a neutral white beam.
        fun tint(argb: Int): Vector3 {
            if (argb == MemoryTone.CLEAR) return Vector3(1f, 1f, 1f)
            fun linear(shift: Int): Float {
                val s = ((argb ushr shift) and 255) / 255f
                return if (s <= .04045f) s / 12.92f else ((s + .055f) / 1.055f).pow(2.4f)
            }
            return Vector3(linear(16), linear(8), linear(0))
        }
    }
}
