package com.wultonhan.memory

import androidx.compose.runtime.withFrameNanos
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Millimetres in the album root. The arc lies in the plane tangent to the
 * sightline at the held orb. Rolling the wrist cannot put it over the film. */
internal class PaletteArc(val center: StagePoint, side: Float, view: GripView) {
    companion object {
        const val ORBIT = 124f
        const val RADIUS = 15f
        const val HIT = 20f
        const val OPEN_MS = 210
        const val CLOSE_MS = 155
        private val offsets = MemoryTone.entries.map { tone ->
            val angle = (72f - 144f * tone.ordinal / (MemoryTone.entries.size - 1)) * PI / 180
            cos(angle).toFloat() to sin(angle).toFloat()
        }

        // Run this same short timeline backwards when the editor folds up.
        // The two beads closest to the middle lead the fan by a few frames.
        fun progress(tone: MemoryTone, elapsed: Float): Float {
            val delay = (abs(tone.ordinal - 3.5f) - .5f) * 9f
            return cardProgress(elapsed - delay)
        }

        fun cardProgress(elapsed: Float): Float {
            val t = (elapsed / (OPEN_MS - 27f)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }

    private val across = if (side < 0f) 1f else -1f
    private val right: StagePoint
    private val up: StagePoint

    init {
        fun cross(a: StagePoint, b: StagePoint) =
            StagePoint(a.y*b.z-a.z*b.y, a.z*b.x-a.x*b.z, a.x*b.y-a.y*b.x)
        fun unit(a: StagePoint, fallback: StagePoint): StagePoint {
            val length = sqrt(a.x*a.x + a.y*a.y + a.z*a.z)
            return if (length < .001f) fallback else StagePoint(a.x/length, a.y/length, a.z/length)
        }
        val sight = unit(StagePoint(center.x-view.eye.x, center.y-view.eye.y, center.z-view.eye.z),
            cross(view.up,view.right))
        val vertical = unit(cross(view.right,sight), view.up)
        right = unit(cross(sight,vertical), view.right)
        up = unit(cross(right,sight), view.up)
    }

    // The anchored card and the swatches share the
    // eye tangent plane sampled at the instant of the tap.
    private fun offset(x: Float, y: Float) = StagePoint(
        center.x + across*x*right.x + y*up.x, center.y + across*x*right.y + y*up.y,
        center.z + across*x*right.z + y*up.z)

    fun card() = offset(251f, 35f)

    fun point(tone: MemoryTone, progress: Float = 1f, origin: StagePoint = center): StagePoint {
        val (x,y) = offsets[tone.ordinal]
        return origin.interpolate(offset(ORBIT * x, ORBIT * y), progress)
    }
}

private const val BEAD_RADIUS = PaletteArc.RADIUS * .001f

/** Channel dye with a translucent finish over a solid colour core. The face tracks the
 * viewer, so the radial UV profile rolls off at the visible silhouette. */
internal fun paletteShell(tone: MemoryTone): MeshModel {
    val sphere = OrbGeometry.shell(BEAD_RADIUS, rings = 15, sectors = 32)
    val normals = requireNotNull(sphere.normals)
    val dye = (40.5f + tone.ordinal) / 64f
    return MeshModel(sphere.positions, sphere.triangleIndices, normals = normals,
        uv0 = normals.map { n -> Vector2(dye, .5f + .5f*sqrt(n.x*n.x+n.y*n.y)) },
        tangents = normals.map(::railTangent))
}

/** The shell owns the only hit target. A smaller opaque centre keeps each
 * colour readable against both a bright room and the dark lake. */
internal class OrbPalette(
    group: Entity, private val scope: CoroutineScope, private val finish: RailGlass
) {
    private val root = child(group).apply { enabled = false }
    private val core = MeshResource.createSphere(BEAD_RADIUS * .82f)
    private val shells = mutableListOf<MeshResource>()
    private var shape = ShapeResource.createSphere(PaletteArc.HIT * .001f)
    private var physics = PhysicsMaterialResource()
    private val paints = MemoryTone.entries.map { tone ->
        fun channel(bit: Int): Float {
            val c = (tone.argb ushr bit and 255) / 255f
            return c*c
        }
        val r = channel(16)
        val g = channel(8)
        val b = channel(0)
        PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(r,g,b,1f))
            setEmissiveColor(Color4(.48f*r,.48f*g,.48f*b,1f))
            setRoughness(.36f)
        }
    }
    private val beads = MemoryTone.entries.map { child(root) }
    // A full back-facing sphere would shine white through the transparent
    // glass. The ring is open and lies outside the shell after scaling.
    private val ring = MeshResource.createTorus(BEAD_RADIUS, BEAD_RADIUS * .915f)
    private val silver = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
        setBaseColor(Color4(.96f,.98f,1f,1f))
    }
    private val edge = child(root).apply {
        enabled = false
        faceViewer()
        child(this).apply {
            components[TransformComponent::class.java]?.setEulerAngles(EulerAngles(90f,0f,0f))
            components.set(ModelComponent(ring,silver))
        }
    }
    private val positions = arrayOfNulls<StagePoint>(beads.size)
    private val scales = FloatArray(beads.size)
    private var selected: MemoryTone? = null
    private var arc: PaletteArc? = null
    private var motion: Job? = null
    private var elapsed = 0f
    var interactive = false
        private set
    private var closed = false
    var visible = false
        private set

    init {
        val glass = finish.acquire()
        try {
            for (tone in MemoryTone.entries) {
                val mesh = MeshResource.createWithMeshModel(paletteShell(tone),name = "PaletteGlass$tone")
                shells.add(mesh)
                val bead = beads[tone.ordinal]
                bead.faceViewer()
                bead.components.set(ModelComponent(mesh,glass))
                bead.components.set(InteractableComponent())
                bead.components.set(HoverEffectComponent())
                child(bead).components.set(ModelComponent(core,paints[tone.ordinal]))
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun child(parent: Entity) = Entity().also {
        parent.addChild(it)
        it.components.set(TransformComponent())
    }

    fun show(center: StagePoint, side: Float, view: GripView, selected: MemoryTone?) =
        show(PaletteArc(center,side,view),selected)

    fun show(orbit: PaletteArc, selected: MemoryTone?) {
        if (closed) return
        arc = orbit
        this.selected = selected
        edge.enabled = selected != null
        if (visible) layout() else transition(true)
    }

    // A shrinking visual must not steal a poke or pinch from the keyboard.
    // The SDK collider and our direct-finger path use the same latch.
    private fun targets(active: Boolean) {
        if (interactive == active) return
        // Removing the last collider may close both shared native resources
        // on PICO. A later reveal must not attach a retired material.
        if (active) {
            if (!shape.valid) shape = ShapeResource.createSphere(PaletteArc.HIT * .001f)
            if (!physics.valid) physics = PhysicsMaterialResource()
        }
        interactive = active
        for (bead in beads) {
            if (active) bead.components.set(CollisionComponent(collisionShape = listOf(shape), physicsMaterial = physics))
            else bead.components.remove(CollisionComponent::class.java)
        }
    }

    fun editing(active: Boolean) = transition(!active)

    private fun transition(open: Boolean, collectAt: (() -> StagePoint)? = null) {
        if (closed || arc == null || visible == open) return
        motion?.cancel()
        visible = open
        targets(false)
        val from = elapsed
        val end = if (open) PaletteArc.OPEN_MS.toFloat() else 0f
        val rate = if (open) 1f else -PaletteArc.OPEN_MS.toFloat() / PaletteArc.CLOSE_MS
        layout()
        root.enabled = true
        motion = scope.launch {
            if (from != end) {
                val start = withFrameNanos { it }
                while (elapsed != end) {
                    val dt = (withFrameNanos { it } - start) / 1_000_000f
                    elapsed = (from + rate * dt).coerceIn(0f, PaletteArc.OPEN_MS.toFloat())
                    layout(collectAt?.invoke())
                }
            }
            if (open) targets(true) else root.enabled = false
        }
    }

    fun select(tone: MemoryTone?) {
        selected = tone
        edge.enabled = tone != null
        layout()
    }

    private fun layout(origin: StagePoint? = null) {
        val current = arc ?: return
        for (tone in MemoryTone.entries) {
            val i = tone.ordinal
            val progress = PaletteArc.progress(tone,elapsed)
            val position = current.point(tone,progress,origin ?: current.center)
            val scale = progress.coerceAtLeast(.001f)
            val changed = scale != scales[i]
            if (changed || positions[i] != position) {
                beads[i].place(position,scale,changed)
                positions[i] = position
                scales[i] = scale
            }
            if (tone == selected) edge.place(position,scale * 1.14f,true)
        }
    }

    private fun Entity.place(point: StagePoint, size: Float, resize: Boolean) {
        components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(point.x*.001f, point.y*.001f, point.z*.001f))
            if (resize) setScaleVector(Vector3(size,size,size))
        }
    }

    fun find(hit: Entity?): MemoryTone? {
        if (!interactive || hit == null) return null
        return MemoryTone.entries.firstOrNull { beads[it.ordinal].id == hit.id }
    }

    fun near(p: StagePoint): MemoryTone? {
        if (!interactive) return null
        for (tone in MemoryTone.entries) {
            val i = tone.ordinal
            val point = positions[i] ?: continue
            val radius = PaletteArc.HIT * scales[i]
            if (StageGeometry.distanceSquared(point,p) <= radius*radius) return tone
        }
        return null
    }

    fun hide(collectAt: (() -> StagePoint)? = null) = transition(false,collectAt)

    fun close() {
        if (closed) return
        closed = true
        motion?.cancel()
        visible = false
        interactive = false
        if (root.valid) root.destroy(true)
        finish.release()
        paints.forEach { if (it.valid) it.close() }
        shells.forEach { if (it.valid) it.close() }
        if (silver.valid) silver.close()
        if (ring.valid) ring.close()
        if (core.valid) core.close()
        if (shape.valid) shape.close()
        if (physics.valid) physics.close()
    }
}
