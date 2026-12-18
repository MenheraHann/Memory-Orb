package com.wultonhan.memory

import androidx.compose.ui.input.pointer.PointerId
import com.pico.spatial.core.ecs.*
import com.pico.spatial.core.ecs.resource.*
import com.pico.spatial.core.math.Vector3

/** Top to bottom, beside the little finger. */
internal enum class PalmKey { LOAD, SHUFFLE, PLAYER, GUIDE }

/** One contact owner, shared by the joint stream and the system pointer.
 * Keep the latch until the fingertip has cleared the whole bank of buttons. */
internal class PalmPress {
    var key: PalmKey? = null
        private set
    var pointer: PointerId? = null
        private set
    private var began = 0L
    private var clearAfter = 0L
    private var held: RailRefresh? = null
    private var fingerDown = false
    private var lastFingerAt = 0L
    val busy get() = key != null
    var detailsEnabled = false
        set(value) {
            field = value
            // A seat change during a press must not open a different ball.
            // Keep the finger latch until the actual fingertip leaves.
            if (!value && key == PalmKey.PLAYER) {
                key = null
                pointer = null
            }
        }

    fun enabled(button: PalmKey) = button != PalmKey.PLAYER || detailsEnabled

    fun reset() {
        key = null
        pointer = null
        held = null
        fingerDown = false
    }

    fun start(button: PalmKey, id: PointerId?, now: Long): Boolean {
        if (!enabled(button) || busy || now < clearAfter || id != null && fingerDown) return false
        began = now
        key = button
        pointer = id
        if (button == PalmKey.LOAD) held = RailRefresh(now)
        return true
    }

    fun progress(now: Long) = held?.progress(now) ?: 0f

    fun finish(now: Long, released: Boolean, fire: (PalmKey, Boolean) -> Unit) {
        val current = key ?: return
        val action = held?.poll(now, released)
        if (!released && action == null) return
        val managed = action == RailRefresh.Action.MANAGE
        key = null
        held = null
        pointer = null
        clearAfter = now + 220L
        if (current != PalmKey.LOAD || action != null) fire(current, managed)
    }

    fun sample(now: Long, placement: PalmPlacement, tip: StagePoint?, fire: (PalmKey, Boolean) -> Unit): Boolean {
        var distance = Float.POSITIVE_INFINITY
        var closest = 0
        if (tip != null) {
            lastFingerAt = now
            for ((i, center) in placement.centers.withIndex()) {
                val d = StageGeometry.distanceSquared(center, tip)
                if (d < distance) { closest = i; distance = d }
            }
        }
        val near = distance <= 24f*24f
        val touching = distance <= PalmPlacement.HIT_MM * PalmPlacement.HIT_MM
        if (!near && (tip != null || now-lastFingerAt > 85L)) fingerDown = false
        if (busy) {
            when {
                pointer != null && now - began > 2500L -> reset()
                pointer == null && tip == null && !fingerDown -> reset()
                pointer == null && (distance > 23f*23f || closest != key?.ordinal) && tip != null ->
                    finish(now,true,fire)
                else -> finish(now,false,fire)
            }
        } else if (touching && !fingerDown) {
            start(PalmKey.entries[closest],null,now)
            fingerDown = true
        }
        if (busy && touching) fingerDown = true
        return busy || near || now < clearAfter
    }
}

/** Native, viewer-facing lenses. Their physics spheres keep a fixed size
 * even as their artwork recedes under the finger. No textures per frame. */
internal class PalmKeys(group: Entity, private val finish: RailGlass) {
    private companion object { const val DIM = .22f }
    private val root = Entity().apply {
        group.addChild(this)
        components.set(TransformComponent())
        enabled = false
    }
    private val shape = ShapeResource.createSphere(PalmPlacement.HIT_MM * .001f)
    private val physics = PhysicsMaterialResource()
    private val meshes = mutableListOf<MeshResource>()
    private val faces = mutableListOf<Entity>()
    private val visuals = mutableListOf<TransformComponent>()
    private val keys = mutableListOf<Entity>()

    init {
        try {
            for (key in PalmKey.entries) mount(key)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun setInteractive(hit: Entity, enabled: Boolean) {
        if (enabled) {
            hit.components.set(CollisionComponent(collisionShape = listOf(shape), physicsMaterial = physics))
            hit.components.set(InteractableComponent())
            hit.components.set(HoverEffectComponent())
        } else {
            hit.components.remove(HoverEffectComponent::class.java)
            hit.components.remove(InteractableComponent::class.java)
            hit.components.remove(CollisionComponent::class.java)
        }
    }

    private fun mount(key: PalmKey) {
        val hit = Entity()
        root.addChild(hit)
        hit.components.set(TransformComponent())
        if (key != PalmKey.PLAYER) setInteractive(hit,true)
        hit.faceViewer()
        val face = Entity()
        hit.addChild(face)
        face.components.set(TransformComponent())
        val mesh = MeshResource.createWithMeshModel(palmKeyMesh(key), name = "Palm$key")
        meshes.add(mesh)
        val glass = finish.acquire(face)
        faces.add(face)
        face.components.set(ModelComponent(mesh, glass))
        if (key == PalmKey.PLAYER) face.components.set(OpacityControllerComponent(DIM))
        visuals.add(checkNotNull(face.components[TransformComponent::class.java]))
        keys.add(hit)
    }

    var placement: PalmPlacement? = null
        private set
    val press = PalmPress()
    val pose = PalmPose()
    fun target(key: PalmKey) = if (placement == null) null else keys[key.ordinal]
    fun mounted() = keys.size == PalmKey.entries.size && meshes.all { it.valid } &&
        faces.all { it.valid && it.components[ModelComponent::class.java] != null }
    fun find(hit: Entity?): PalmKey? {
        if (placement == null || hit == null) return null
        return PalmKey.entries.firstOrNull {
            press.enabled(it) && (keys[it.ordinal].id == hit.id || faces[it.ordinal].id == hit.id)
        }
    }

    fun hide() {
        pose.reset()
        draw(null,0L,detailsEnabled = false)
    }

    fun draw(value: PalmPlacement?, now: Long, detailsEnabled: Boolean) {
        if (value == null) {
            if (placement != null) root.enabled = false
            placement = null
            press.reset()
            return
        }
        if (placement?.side != value.side) press.reset()
        if (detailsEnabled != press.detailsEnabled) {
            press.detailsEnabled = detailsEnabled
            val index = PalmKey.PLAYER.ordinal
            setInteractive(keys[index],detailsEnabled)
            faces[index].components.set(OpacityControllerComponent(if (detailsEnabled) 1f else DIM))
        }
        for ((i, p) in value.centers.withIndex()) {
            val t = checkNotNull(keys[i].components[TransformComponent::class.java])
            t.setPosition(Vector3(p.x*.001f, p.y*.001f, p.z*.001f))
            val scale = if (press.key?.ordinal == i) .82f + .17f*press.progress(now) else 1f
            visuals[i].setScaleVector(Vector3(scale,scale,scale))
        }
        if (placement == null) root.enabled = true
        placement = value
    }

    fun close() {
        placement = null
        press.reset()
        if (root.valid) root.destroy(true)
        meshes.forEach { if (it.valid) it.close() }
        faces.forEach { finish.release(it) }
        meshes.clear()
        faces.clear()
        visuals.clear()
        keys.clear()
        if (shape.valid) shape.close()
        if (physics.valid) physics.close()
    }
}
