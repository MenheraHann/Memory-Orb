package com.wultonhan.memory

import android.graphics.Bitmap
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Layout and hit testing share one eye-relative cylinder, measured in millimetres. */
internal object CabinetGeometry {
    const val RANGE = 1100f
    const val ROW_PITCH = 225f
    const val FIRST_Y = 285f
    const val TARGET = 88f
    private const val DEGREE = (PI / 180).toFloat()
    private val angles = intArrayOf(-73, -62, -51, -40, 40, 51, 62, 73)
    val slots = List(24) { CabinetSlot(it / 3, it % 3) }
    private val points = slots.map {
        val a = angles[it.column] * DEGREE
        StagePoint(RANGE * sin(a), FIRST_Y - ROW_PITCH * it.row, -RANGE * cos(a))
    }

    fun center(slot: CabinetSlot) = points[slot.column * 3 + slot.row]
    fun arc(column: Int) = RANGE * (angles[column] * DEGREE)

    /** Direct placement needs actual proximity. A distant pinch can point at a cell
     * from the near drag plane, but must leave the hand first. Never catch a socket
     * drag or extend the ray behind the viewer. */
    fun nearby(p: StagePoint, allowRay: Boolean): CabinetSlot? {
        if (!p.x.isFinite() || !p.y.isFinite() || !p.z.isFinite() || p.z >= 0f) return null
        val distance = sqrt(p.x * p.x + p.z * p.z)
        if (distance !in 500f..1240f || !allowRay && abs(distance - RANGE) > 100f) return null
        val k = if (allowRay) RANGE / distance else 1f
        val x = p.x * k
        val y = p.y * k
        val z = p.z * k
        // 100 mm < half the 211 mm column spacing and half the row pitch.
        for (i in points.indices) {
            val q = points[i]
            val dx = x - q.x
            val dy = y - q.y
            val dz = z - q.z
            if (dx * dx + dy * dy + dz * dz <= 10000f) return slots[i]
        }
        return null
    }
}

/**
 * The room has two curved vitrines, a single mesh per finish across both wings.
 * All art is modelled in mm on the same cylinder as the actual orbs. Tangents
 * and normals turn with the panels, so the specular highlights move in stereo.
 */
private class CabinetMesh {
    val points = ArrayList<Vector3>()
    val normals = ArrayList<Vector3>()
    val indices = ArrayList<Int>()
    val uv = ArrayList<Vector2>()

    fun model() = MeshModel(points, indices, normals = normals, uv0 = uv.takeIf { it.isNotEmpty() })

    // u runs along the arc, h is height and d is distance behind a ball.
    fun vertex(u: Float, h: Float, d: Float, nu: Float, nh: Float, nd: Float) {
        val a = u / CabinetGeometry.RANGE
        val s = sin(a)
        val c = cos(a)
        val r = (CabinetGeometry.RANGE + d) * .001f
        points.add(Vector3(s * r, h * .001f, -c * r))
        normals.add(Vector3(c * nu + s * nd, nh, s * nu - c * nd))
    }

    fun quad(a: Int, b: Int, c: Int, d: Int) {
        indices.add(a); indices.add(b); indices.add(c)
        indices.add(c); indices.add(d); indices.add(a)
    }

    // A continuous rounded perimeter, including samples on the long horizontal
    // edges. Connecting the ends with one straight chord would cut into the orbs.
    private fun outline(w: Float, h: Float, corner: Float,
                        point: (Float, Float, Float, Float) -> Unit) {
        for (i in 0..3) {
            val x = if (i == 0 || i == 3) w - corner else corner - w
            val y = if (i < 2) h - corner else corner - h
            for (j in 0..6) {
                val a = (i * 6 + j) * (PI / 12).toFloat()
                val nx = cos(a)
                val ny = sin(a)
                point(x + corner * nx, y + corner * ny, nx, ny)
            }
            if (i % 2 == 0) for (j in 1 until 24) {
                val sign = if (i == 0) 1f else -1f
                point(x * (1f - j / 12f), sign * h, 0f, sign)
            }
        }
    }

    // Form a rounded rectangle in the upright plane or lay it down as a shelf.
    // The main sheet has a rolled edge. The separate metal inlay is a swept tube.
    fun frame(arc: Float, height: Float, depth: Float, upright: Boolean, wire: Boolean) {
        val halfWidth = if (upright) 415f else 423f
        val halfHeight = if (upright) 337.5f else 110f
        val bend = if (upright) 60f else 43f
        val gauge = if (upright) 5f else 1.65f
        val thickness = if (upright) 3f else 6f
        val first = points.size
        val count = if (wire) 8 else 6
        fun add(u: Float, v: Float, w: Float, x: Float, y: Float, z: Float) {
            if (upright) vertex(arc + u, height + v, depth - w, x, y, -z)
            else vertex(arc + u, height + w, depth + v, x, z, y)
        }
        outline(halfWidth, halfHeight, bend) { u, v, x, y ->
            if (wire) {
                for (i in 0 until count) {
                    val a = (2.0 * PI * i / count).toFloat()
                    val c = cos(a)
                    val s = sin(a)
                    add(u + gauge*c*x, v + gauge*c*y, gauge*s, c*x, c*y, s)
                }
            } else {
                // A six-point bevel takes light on both faces of the glass.
                val edge = .55f * thickness
                fun bevel(inset: Float, w: Float, along: Float, normal: Float) =
                    add(u - inset*x, v - inset*y, w, along*x, along*y, normal)
                bevel(edge, -thickness, 0f, -1f)
                bevel(edge*.23f, -.87f*thickness, .707107f, -.707107f)
                bevel(0f, edge - thickness, 1f, 0f)
                bevel(0f, thickness - edge, 1f, 0f)
                bevel(edge*.23f, .87f*thickness, .707107f, .707107f)
                bevel(edge, thickness, 0f, 1f)
            }
        }
        val length = (points.size - first) / count
        for (i in 0 until length) {
            val a = first + i * count
            val b = first + (i + 1) % length * count
            for (j in 0 until if (wire) count else count - 1) {
                val k = (j+1) % count
                quad(a+j, b+j, b+k, a+k)
            }
        }
        if (!wire) {
            // Pair the top and bottom half-contours at matching u values.
            // Their first and last samples bridge the straight end faces.
            for (i in 0 until length/2 - 1) {
                val a = first + i * count
                val b = first + (length - 1 - i) * count
                quad(a, b, b-count, a+count)
                val f = count - 1
                quad(a+f, a+count+f, b-count+f, b+f)
            }
        }
    }

    // A shallow spun recess, its base hidden beneath the smoked glass deck.
    fun socket(slot: CabinetSlot) {
        val u = CabinetGeometry.arc(slot.column)
        val y = CabinetGeometry.center(slot).y
        val start = points.size
        for (i in 0 until 32) {
            val angle = (2 * PI * i / 32).toFloat()
            val c = cos(angle)
            val s = sin(angle)
            fun ring(r: Float, h: Float, nr: Float, ny: Float) =
                vertex(u+r*c, y+h, r*s, nr*c, ny, nr*s)
            ring(18f, -80f, -.18f, .98367f)
            ring(38f, -76f, -.37f, .92903f)
            ring(47f, -71f, -.42f, .90752f)
            ring(50f, -70f, 0f, 1f)
            ring(53f, -71.5f, .64f, .768375f)
            ring(57f, -80f, .92f, .391918f)
        }
        for (i in 0 until 32) {
            val a = start + i*6
            val b = start + ((i+1)%32)*6
            for (j in 0..4) quad(a+j, a+j+1, b+j+1, b+j)
        }
    }
    /** One continuous soft pool behind the target, one light inside the milled
     * recess and one slim index in the rolled front edge. UV x selects the seat;
     * UV y selects irradiance along the profile, independent of the eye. */
    fun lamp(index: Int, slot: CabinetSlot) {
        val u = CabinetGeometry.arc(slot.column)
        val y = CabinetGeometry.center(slot).y
        val x = (index + .5f) / CabinetGeometry.slots.size
        fun emit(s: Float, h: Float, d: Float, energy: Float) {
            vertex(u+s, y+h, d, 0f, 1f, 0f)
            uv.add(Vector2(x, (.5f + 31f*energy) / 64f))
        }
        val first = points.size
        for (i in 0 until 24) {
            val a = (2 * PI * i / 24).toFloat()
            val c = cos(a)
            val s = sin(a)
            // Rear glass sits 97 mm beyond the origin of the recess.
            emit(c*1.2f, -9f + s, 92f, .31f)
            emit(c*31f, -13f + s*26f, 92f, .17f)
            emit(c*90f, -4f + s*76f, 92f, 0f)
            emit(c*2f, -76f, s*2f, .06f)
            emit(c*39f, -72f, s*39f, .19f)
            emit(c*47f, -68f, s*47f, 1f)
            emit(c*50f, -68f, s*50f, .60f)
            emit(c*76f, -76f, s*76f, 0f)
        }
        for (i in 0 until 24) {
            val a = first + i*8
            val b = first + ((i+1)%24)*8
            for (k in 0..6) if (k != 2) quad(a+k, b+k, b+k+1, a+k+1)
        }
        for (i in -2..2) {
            val e = when (abs(i)) { 0 -> 1f; 1 -> .78f; else -> 0f }
            val start = points.size
            emit(i*22f, -83f, -113f, 0f)
            emit(i*22f, -84.8f, -113f, e)
            emit(i*22f, -87.2f, -113f, e)
            emit(i*22f, -89f, -113f, 0f)
            if (i > -2) for (j in 0..2) {
                val a = start+j
                quad(a-4, a, a+1, a-3)
            }
        }
    }
}

/** Each physical finish is submitted only once across the 24 spaces. */
internal object CabinetForms {
    fun sheets(upright: Boolean, wire: Boolean): MeshModel {
        val mesh = CabinetMesh()
        for (wing in listOf(0, 4)) {
            val a = (CabinetGeometry.arc(wing) + CabinetGeometry.arc(wing+3)) * .5f
            if (upright) mesh.frame(a, 91.5f, 100f, true, wire)
            else for (i in -1..2) {
                val h = CabinetGeometry.FIRST_Y - CabinetGeometry.ROW_PITCH*i - 86f
                mesh.frame(a, h, 0f, false, wire)
            }
        }
        return mesh.model()
    }

    fun seats() = CabinetMesh().apply { CabinetGeometry.slots.forEach(::socket) }.model()
    fun lights() = CabinetMesh().apply { CabinetGeometry.slots.forEachIndexed(::lamp) }.model()
}

internal class MemoryCabinet(group: Entity) {
    private val root = child(group)
    private val targets = mutableListOf<Entity>()
    private val hitMap = HashMap<Long, CabinetSlot>()
    private val illumination = UnlitMaterial.create(BlendingMode.ADD).apply {
        setCullingMode(MaterialCullingMode.NONE)
        setDepthWrite(false)
        setBaseColor(Color4.WHITE)
    }
    private var texture: TextureResource? = null
    private var lastMask = -1
    private var lastChoosing = false
    private var lastHover: CabinetSlot? = null
    private var lastSelected: CabinetSlot? = null
    private var closed = false

    init {
        // Reflective smoked surfaces keep the cabinet readable against bright
        // room passthrough. Light pools and the edge inlays remain separate.
        val glass = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(.10f, .15f, .20f, 1f))
            setRoughness(.14f)
            setMetallic(.13f)
            setEmissiveColor(Color4(.018f, .027f, .034f, 1f))
        }
        val smoke = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(.028f, .051f, .090f, 1f))
            setRoughness(.38f)
        }
        val titanium = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(.66f, .54f, .392f, 1f))
            setEmissiveColor(Color4(.067f, .048f, .028f, 1f))
            setMetallic(.78f)
            setRoughness(.245f)
        }
        val graphite = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(.13f, .17f, .20f, 1f))
            setRoughness(.28f)
            setMetallic(.67f)
        }
        val shape = ShapeResource.createSphere(CabinetGeometry.TARGET * .001f)
        val physics = PhysicsMaterialResource()
        for (slot in CabinetGeometry.slots) {
            val p = CabinetGeometry.center(slot)
            val target = child(root)
            target.components[TransformComponent::class.java]?.setPosition(Vector3(p.x*.001f, p.y*.001f, p.z*.001f))
            target.components.set(CollisionComponent(collisionShape = listOf(shape), physicsMaterial = physics))
            target.components.set(InteractableComponent())
            hitMap[target.id] = slot
            targets += target
        }
        update(emptySet(), choosing = false, hover = null, selected = null)
        draw("Backing", CabinetForms.sheets(true, false), smoke)
        draw("Decks", CabinetForms.sheets(false, false), glass)
        draw("Spines", CabinetForms.sheets(true, true), titanium)
        draw("Inlay", CabinetForms.sheets(false, true), titanium)
        draw("Sockets", CabinetForms.seats(), graphite)
        draw("Lamps", CabinetForms.lights(), illumination)
    }

    private fun child(parent: Entity) = Entity().also {
        parent.addChild(it)
        it.components.set(TransformComponent())
    }

    private fun draw(name: String, data: MeshModel, material: Material) {
        val mesh = MeshResource.createWithMeshModel(data, name = "MemoryCabinet$name")
        child(root).components.set(ModelComponent(mesh, material))
    }

    fun find(hit: Entity?): CabinetSlot? {
        if (closed || hit == null) return null
        val slot = hitMap[hit.id] ?: return null
        return slot.takeIf { lastMask and (1 shl (slot.column*3 + slot.row)) == 0 }
    }

    /** Change only the tiny light palette when the selection changes. Occupied
     * targets are physically disabled so they cannot steal a ball's pinch. */
    fun update(occupied: Set<CabinetSlot>, choosing: Boolean, hover: CabinetSlot?, selected: CabinetSlot?) {
        if (closed) return
        var mask = 0
        for (slot in occupied) if (slot.valid) mask = mask or (1 shl (slot.column*3 + slot.row))
        if (mask == lastMask && choosing == lastChoosing && hover == lastHover && selected == lastSelected) return
        val slots = CabinetGeometry.slots
        val pixels = IntArray(slots.size * 64)
        for ((i, slot) in slots.withIndex()) {
            val free = mask and (1 shl i) == 0
            if (targets[i].selfEnabled != free) targets[i].enabled = free
            val power = when {
                slot == hover -> 1f
                slot == selected -> .87f
                !free -> .24f
                choosing -> .62f
                else -> .36f
            }
            val tint = MemoryTone.entries[slot.column].argb
            for (j in 0..31) {
                val energy = sqrt(power * j / 31f)
                val white = if (slot == hover) .52f * energy*energy else .09f * energy
                fun channel(bit: Int): Int {
                    val c = tint shr bit and 255
                    return ((c + white*(255-c))*energy).toInt() shl bit
                }
                val color = 0xff000000.toInt() or channel(16) or channel(8) or channel(0)
                // Mirrored across the texture midpoint for both SDK UV conventions.
                pixels[j * slots.size + i] = color
                pixels[(63-j) * slots.size + i] = color
            }
        }
        val bmp = Bitmap.createBitmap(pixels, slots.size, 64, Bitmap.Config.ARGB_8888)
        val map = try { TextureResource.create(bmp, TextureCreateOption().apply {
            mipmapMode = TextureMipmapMode.NONE
        }) } finally { bmp.recycle() }
        illumination.setBaseColorTexture(map)
        val old = texture
        texture = map
        if (old?.valid == true) old.close()
        lastMask = mask
        lastChoosing = choosing
        lastHover = hover
        lastSelected = selected
    }

    fun close() {
        if (closed) return
        closed = true
        hitMap.clear()
        targets.clear()
        if (root.valid) root.destroy(true)
        texture?.takeIf { it.valid }?.close()
        texture = null
    }
}
