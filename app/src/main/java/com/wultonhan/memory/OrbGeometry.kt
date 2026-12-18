package com.wultonhan.memory

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Native Spatial SDK geometry is in metres. Keep both eye views inside the glass. */
internal object OrbGeometry {
    const val RADIUS = .06625f
    // The proxy includes a transparent scattering region outside the
    // analytic sphere. Collision, layout, sound and the glass stay at RADIUS.
    const val COVERAGE_RADIUS = RADIUS * 1.32f
    // The tangent AA band is at most .06 * .62 radii in orb.glsl.
    // Keep the depth-writing core entirely inside the solid glass.
    const val CORE_RADIUS = RADIUS * .96f
    const val UV_RADIUS = .5f
    // The shader reconstructs the sphere and media coordinates from the eye
    // ray. Only the transparent proxy needs tessellation: every triangle's
    // plane must be farther than the glow cutoff (1.305 * RADIUS).
    const val SHELL_RINGS = 19
    const val SHELL_SECTORS = 40

    // The SDK invalidates the handle when its last model goes away. The
    // decoder must never close it while another cover still uses it.
    private var shared: MeshResource? = null
    private var core: MeshResource? = null
    private var fallback: MeshResource? = null
    fun surface(): MeshResource = shared?.takeIf { it.valid } ?: MeshResource.createWithMeshModel(
        shell(COVERAGE_RADIUS), BoundingBox(Vector3.ZERO, Vector3(COVERAGE_RADIUS, COVERAGE_RADIUS, COVERAGE_RADIUS)), "memory_glass_sphere"
    ).also { shared = it }

    // A plain material has no analytic silhouette. Keep the denser mesh
    // for the exceptional case in which a shader bundle failed to load.
    fun fallbackSurface(): MeshResource = fallback?.takeIf { it.valid } ?: MeshResource.createWithMeshModel(
        shell(COVERAGE_RADIUS, rings = 31, sectors = 64),
        BoundingBox(Vector3.ZERO, Vector3(COVERAGE_RADIUS, COVERAGE_RADIUS, COVERAGE_RADIUS)),
        "memory_glass_fallback"
    ).also { fallback = it }

    fun innerSphere(): MeshResource = core?.takeIf { it.valid } ?: MeshResource.createWithMeshModel(
        shell(CORE_RADIUS, rings = 15, sectors = 32),
        BoundingBox(Vector3.ZERO, Vector3(CORE_RADIUS, CORE_RADIUS, CORE_RADIUS)), "memory_opaque_core"
    ).also { core = it }

    // Read the bounds back from the bound native model, including its depth.
    fun hasRadius(mesh: MeshResource?, radius: Float): Boolean {
        val bounds = mesh?.takeIf { it.valid }?.getBoundingBox() ?: return false
        fun near(x: Float, y: Float) = kotlin.math.abs(x - y) < .00001f
        val c = bounds.center
        val r = bounds.halfExtent
        return near(c.x, 0f) && near(c.y, 0f) && near(c.z, 0f) &&
            near(r.x, radius) && near(r.y, radius) && near(r.z, radius)
    }

    // The video and still use exactly this mesh. Only its front-facing surface
    // is shaded. The UV disk also identifies the shared sphere in wall-video.glsl.
    fun shell(radius: Float = RADIUS, rings: Int = SHELL_RINGS, sectors: Int = SHELL_SECTORS): MeshModel {
        val normals = ArrayList<Vector3>(2 + rings * sectors)
        val indices = ArrayList<Int>(6 * rings * sectors)
        val x = FloatArray(sectors) { cos(it * 2 * PI / sectors).toFloat() }
        val y = FloatArray(sectors) { sin(it * 2 * PI / sectors).toFloat() }
        normals.add(Vector3(0f, 0f, 1f))
        for (i in 1..rings) {
            val angle = i * PI / (rings + 1)
            val r = sin(angle).toFloat()
            val z = cos(angle).toFloat()
            val row = normals.size
            for (j in 0 until sectors) {
                normals.add(Vector3(r * x[j], r * y[j], z))
                val p = row + j
                val q = row + (j + 1) % sectors
                indices.add(if (i == 1) 0 else p - sectors)
                indices.add(p)
                indices.add(q)
                if (i > 1) {
                    indices.add(p - sectors)
                    indices.add(q)
                    indices.add(q - sectors)
                }
            }
        }
        val back = normals.size
        normals.add(Vector3(0f, 0f, -1f))
        for (j in 0 until sectors) {
            indices.add(back)
            indices.add(back - sectors + (j + 1) % sectors)
            indices.add(back - sectors + j)
        }
        return MeshModel(
            positions = normals.map { Vector3(it.x * radius, it.y * radius, it.z * radius) },
            triangleIndices = indices,
            normals = normals,
            uv0 = normals.map { Vector2(.5f + UV_RADIUS * it.x, .5f + UV_RADIUS * it.y) }
        )
    }
}
