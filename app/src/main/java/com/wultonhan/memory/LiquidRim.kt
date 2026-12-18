package com.wultonhan.memory

import com.pico.spatial.core.ecs.DrawOrderGroup
import com.pico.spatial.core.ecs.DrawOrderGroupComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Front at z=0. Sweep a rolled profile along a rounded rectangle, including
 * the stadium and circular cases. One front cap carries the blur,
 * separated from the transparent attachment containing the text and hit plane. */
internal fun liquidRimMesh(width: Float, height: Float, radius: Float, depth: Float): MeshModel {
    require(listOf(width,height,radius,depth).all { it.isFinite() && it > 0f })
    val r = minOf(radius, width*.5f, height*.5f)
    val halfX = width*.5f-r
    val halfY = height*.5f-r
    val fillet = minOf(depth*.37f,r*.48f)
    val arcSteps = 12
    val profileSteps = 4
    val positions = ArrayList<Vector3>()
    val normals = ArrayList<Vector3>()
    val uv = ArrayList<Vector2>()
    val faces = ArrayList<Int>()
    // A short lip just beyond the image leaves the shoulder visible at
    // normal incidence. The rear roll is revealed by binocular parallax.
    fun ring(radial: Float, z: Float, normalOut: Float, normalZ: Float) {
        val start = positions.size
        for (quarter in 0..3) {
            val cx = if (quarter == 0 || quarter == 3) halfX else -halfX
            val cy = if (quarter < 2) halfY else -halfY
            val straight = if (quarter%2 == 0) halfX else halfY
            // Omit the repeated endpoint when a tangent has zero length.
            for (step in 0..arcSteps) {
                if (step == arcSteps && straight < .000001f) continue
                val angle = (quarter + step.toDouble()/arcSteps) * PI*.5
                val x = cos(angle).toFloat()
                val y = sin(angle).toFloat()
                positions.add(Vector3(cx + x*radial,cy + y*radial,z))
                normals.add(Vector3(x*normalOut,y*normalOut,normalZ))
                uv.add(Vector2(60.5f/64f, .5f + .5f*normalOut))
            }
        }
        if (start == 0) return
        val count = positions.size - start
        for (i in 0 until count) {
            val a = start+i
            val b = start+(i+1)%count
            faces.add(a-count); faces.add(a); faces.add(b)
            faces.add(a-count); faces.add(b); faces.add(b-count)
        }
    }
    for (back in listOf(false,true)) {
        for (step in 0..profileSteps) {
            val theta = (if (back) profileSteps-step else step) * PI / (2*profileSteps)
            val out = sin(theta).toFloat()
            val front = cos(theta).toFloat()
            val inset = fillet * (1f-front)
            ring(r+fillet*(out-.48f), if (back) inset-depth else -inset,
                out, if (back) -front else front)
        }
    }
    val count = positions.size / (2*(profileSteps+1))
    val centre = positions.size
    positions.add(Vector3(0f,0f,0f))
    normals.add(Vector3(0f,0f,1f))
    uv.add(Vector2(60.5f/64f,.5f))
    for (i in 0 until count) {
        faces.add(centre)
        faces.add(i)
        faces.add((i+1)%count)
    }
    return MeshModel(positions,faces,normals=normals,uv0=uv,tangents=normals.map(::railTangent))
}

/** The attachment owns input, the shared rail material owns its backdrop. */
internal class LiquidRim(
    parent: Entity, private val finish: RailGlass, width: Float, height: Float, radius: Float, depth: Float,
    separation: Float
) : AutoCloseable {
    // Sorting by centre distance can put the plate in front of off-axis keys.
    // One group per attachment preserves the order without affecting the scene.
    val order = DrawOrderGroup.create()
    private val mesh = MeshResource.createWithMeshModel(
        liquidRimMesh(width,height,radius,depth), name = "MemoryLiquidPlate")
    private val child = Entity().apply {
        parent.addChild(this)
        components.set(TransformComponent().apply { setPosition(Vector3(0f,0f,-separation)) })
        components.set(ModelComponent(mesh,finish.acquire()))
        components.set(DrawOrderGroupComponent(order,0))
    }

    override fun close() {
        if (child.valid) child.destroy(true)
        if (mesh.valid) mesh.close()
        finish.release()
    }
}
