package com.wultonhan.memory

import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A closed glass key in metres. The label sits above the front plane (z=0).
 * Sweep concentric rounded rectangles around the centres of the four corners.
 * For a capsule these centres collapse to a line, for a circle to a point. */
internal fun railKeyMesh(width: Float, height: Float, radius: Float, depth: Float,
                         overPanel: Boolean = true): MeshModel {
    require(listOf(width,height,radius,depth).all { it.isFinite() && it > 0f })
    val r = minOf(radius,width*.5f,height*.5f)
    // A diameter converted from dp may differ from twice its radius by one ulp.
    fun straight(half: Float) = (half-r).takeIf { it > r*1e-6f } ?: 0f
    val x = straight(width*.5f)
    val y = straight(height*.5f)
    val roll = minOf(depth*.38f,r*.45f)
    val positions = ArrayList<Vector3>()
    val normals = ArrayList<Vector3>()
    val uv = ArrayList<Vector2>()
    val faces = ArrayList<Int>()
    // 39 is a free-standing lens. 49 lets the filtered panel beneath it show through.
    val finish = if (overPanel) 49.5f else 39.5f
    fun vertex(px: Float, py: Float, z: Float, normal: Vector3, profile: Float): Int {
        positions.add(Vector3(px,py,z))
        normals.add(normal)
        uv.add(Vector2(finish/64f,.5f + .5f*profile))
        return positions.lastIndex
    }
    fun triangle(a: Int, b: Int, c: Int, back: Boolean) {
        faces.add(a)
        faces.add(if (back) c else b)
        faces.add(if (back) b else c)
    }

    val cx = floatArrayOf(x,-x,-x,x)
    val cy = floatArrayOf(y,y,-y,-y)
    val corner = ArrayList<Int>()
    val outward = ArrayList<Vector2>()
    val steps = 12
    for (q in 0..3) {
        val length = if (q%2 == 0) x else y
        // Zero-length tangents share one vertex across adjacent quadrants.
        for (i in 0..steps) {
            if (i == steps && length == 0f) continue
            val angle = (q + i.toDouble()/steps)*PI*.5
            corner.add(q)
            outward.add(Vector2(cos(angle).toFloat(),sin(angle).toFloat()))
        }
    }

    fun join(inner: IntArray, outer: IntArray, back: Boolean) {
        for (i in outer.indices) {
            val j = (i+1)%outer.size
            triangle(inner[i],outer[i],outer[j],back)
            // Around each corner the very first strip is a triangle fan.
            if (inner[i] != inner[j]) triangle(inner[i],outer[j],inner[j],back)
        }
    }
    fun cap(back: Boolean): IntArray {
        val sign = if (back) -1f else 1f
        val z = if (back) -depth else 0f
        val centre = IntArray(4)
        for (q in 0..3) {
            val shared = (0 until q).firstOrNull { cx[it] == cx[q] && cy[it] == cy[q] }
            centre[q] = if (shared == null) vertex(cx[q],cy[q],z,Vector3(0f,0f,sign),0f)
                else centre[shared]
        }
        if (x > 0f && y > 0f) {
            triangle(centre[0],centre[1],centre[2],back)
            triangle(centre[0],centre[2],centre[3],back)
        }
        var inside = IntArray(corner.size) { centre[corner[it]] }
        for (step in 0..4) {
            val theta = step*PI/8
            val out = sin(theta).toFloat()
            val axial = cos(theta).toFloat()
            val radial = r - roll*(1f-out)
            val plane = z - sign*roll*(1f-axial)
            val outside = IntArray(corner.size) { i ->
                val q = corner[i]
                val n = outward[i]
                vertex(cx[q]+radial*n.x, cy[q]+radial*n.y, plane,
                    Vector3(n.x*out,n.y*out,sign*axial), radial/r)
            }
            join(inside,outside,back)
            inside = outside
        }
        return inside
    }
    join(cap(false),cap(true),false)
    return MeshModel(positions,faces,normals=normals,uv0=uv,tangents=normals.map(::railTangent))
}
