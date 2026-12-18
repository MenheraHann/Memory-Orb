package com.wultonhan.memory

import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** The white artwork is drawn after the lens in the same draw call. It follows
 * the viewer-facing model without a second, independently moving XR panel. */
internal fun palmKeyMesh(key: PalmKey): MeshModel {
    val diameter = PalmPlacement.DIAMETER_MM * .001f
    val lens = railKeyMesh(diameter, diameter, diameter*.5f, .004f, overPanel = false)
    val points = lens.positions.toMutableList()
    val triangles = lens.triangleIndices.toMutableList()
    val normals = requireNotNull(lens.normals).toMutableList()
    val uv = requireNotNull(lens.uv0).toMutableList()
    val white = Vector2(29.5f / 64f, .5f) // The same unlit finish as the rail arrows.
    val front = Vector3(0f, 0f, 1f)

    // Match the preview icons' 24 × 24 coordinate system. +Z faces the wearer.
    val scale = diameter / 36f
    fun vertex(x: Float, y: Float): Int {
        points.add(Vector3((x-12f)*scale, (12f-y)*scale, .0006f))
        normals.add(front)
        uv.add(white)
        return points.lastIndex
    }
    fun dot(x: Float, y: Float, radius: Float = 1f) {
        val center = vertex(x,y)
        for (i in 0..7) {
            val a = i * PI / 4
            vertex(x + radius*cos(a).toFloat(), y - radius*sin(a).toFloat())
        }
        for (i in 0..7) triangles.addAll(listOf(center, center+1+i, center+1+(i+1)%8))
    }
    fun stroke(vararg path: Float) {
        for (i in path.indices step 2) {
            val x = path[i]
            val y = path[i+1]
            dot(x,y)
            if (i == 0) continue
            val dx = x - path[i-2]
            val dy = y - path[i-1]
            val length = hypot(dx,dy)
            val nx = -dy/length
            val ny = dx/length
            val a = vertex(path[i-2]+nx, path[i-1]+ny)
            val b = vertex(x+nx,y+ny)
            val c = vertex(x-nx,y-ny)
            val d = vertex(path[i-2]-nx, path[i-1]-ny)
            triangles.addAll(listOf(a,b,c, a,c,d))
        }
    }
    fun arc(x: Float, y: Float, radius: Float, start: Int, sweep: Int, steps: Int) {
        stroke(*FloatArray((steps+1)*2) { i ->
            val a = (start + sweep * (i/2).toDouble()/steps) * PI/180
            if (i%2 == 0) x + radius*cos(a).toFloat() else y + radius*sin(a).toFloat()
        })
    }
    when (key) {
        PalmKey.LOAD -> {
            arc(12f,12f,8.6f,-20,-312,32)
            stroke(20.5f,3.8f,20.5f,9.3f,14.9f,9.3f)
        }
        PalmKey.SHUFFLE -> {
            stroke(3f,6f,5f,6f,7f,6.5f,9f,8.2f,14.2f,15.7f,16.2f,17.5f,18.3f,18f,21.4f,18f)
            stroke(18f,14.7f,21.4f,18f,18f,21.3f)
            stroke(3f,18f,5f,18f,7f,17.5f,8.5f,16.3f,9.6f,14.7f)
            stroke(14f,9.1f,15.2f,7.5f,16.6f,6.5f,18.6f,6f,21.4f,6f)
            stroke(18f,2.7f,21.4f,6f,18f,9.3f)
        }
        PalmKey.PLAYER -> {
            stroke(3f,6f,21f,6f)
            stroke(3f,12f,21f,12f)
            stroke(3f,18f,21f,18f)
        }
        PalmKey.GUIDE -> {
            arc(12f,8f,5f,-170,223,24)
            stroke(15f,12f,13.1f,13.35f,12.35f,14f,12f,14.7f,12f,15.6f)
            dot(12f,20.3f,1.5f)
        }
    }
    return MeshModel(points,triangles,normals=normals,uv0=uv,tangents=normals.map(::railTangent))
}
