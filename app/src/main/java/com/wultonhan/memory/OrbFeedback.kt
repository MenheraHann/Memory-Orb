package com.wultonhan.memory

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.withFrameNanos
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.*
import com.pico.spatial.core.math.*
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One animation clock for both materials, independent of the decoder's frame rate. */
internal class OrbFeedback(
    private val scope: CoroutineScope, private val path: ProjectionPath, private val context: Context
) {
    private var audio: OrbAudio? = null
    private var crystals: Entity? = null
    private var light: UnlitMaterial? = null
    private var mesh: MeshResource? = null
    private var held: String? = null
    private var emitter: Entity? = null
    private var cover: OrbGlass? = null
    private var clock: Job? = null
    private var impact = 0L

    fun mount(group: Entity, muted: Boolean = false) {
        audio = OrbAudio(scope, context, testMuted = muted)
        path.movieAudio = { item, time ->
            val source = emitter
            if (item != null && item.id == held && source?.valid == true) audio?.movie(source, item, time)
            else audio?.stopMovie()
        }
        runCatching {
            val ice = crystalMesh().also { mesh = it }
            val material = UnlitMaterial.create(BlendingMode.ADD).apply {
                setDepthWrite(false)
                setCullingMode(MaterialCullingMode.NONE)
            }.also { light = it }
            crystals = Entity().also {
                it.enabled = false
                it.components.set(TransformComponent())
                it.components.set(ModelComponent(ice, material))
                group.addChild(it)
            }
        }.onFailure { Log.w("MemoryStage", "Ice mesh unavailable", it) }
    }

    fun grab(id: String, root: Entity, glass: OrbGlass, indirect: Boolean) {
        if (held == id && emitter === root) pin() else release()
        held = id
        emitter = root
        cover = glass
        audio?.grab(root, indirect)
        val start = SystemClock.uptimeMillis()
        impact = if (indirect) 0L else start
        clock = scope.launch {
            var last = 0L
            var burstDone = !indirect
            while (held == id) {
                withFrameNanos { }
                val now = SystemClock.uptimeMillis()
                if (now - last < 20L) continue
                last = now
                val t = if (impact == 0L) 1f else ((now - impact) / 440f).coerceIn(0f, 1f)
                val value = Vector4((now - start) * .001f, 1f, t, if (indirect) 1f else 0f)
                try {
                    glass.animate(value)
                    path.animateMovie?.invoke(id, value)
                    if (!burstDone && impact != 0L) {
                        shimmer(t)
                        burstDone = t >= 1f
                    }
                } catch (e: Exception) {
                    Log.w("MemoryStage", "Grab highlight unavailable", e)
                    break
                }
            }
        }
    }

    // A whole column can settle in the same frame. Use one soft impact
    // at the leading contact, never a stack of coincident audio sources.
    private var contactAfter = 0L
    fun contact(root: Entity) {
        val now = SystemClock.uptimeMillis()
        if (now < contactAfter) return
        audio?.contact(root, lighter = now < contactAfter + 200L)
        contactAfter = now + 175L
    }

    // Traversal callbacks arrive in order, starting with the leading bead.
    // Play one short grain for the whole train. When the train stops, the
    // last tapered sample dies naturally with no running loop to tear down.
    private var rollAfter = 0L
    fun roll(root: Entity, body: RailBody) {
        val speed = body.rollSpeed
        if (speed < 4f) return
        val now = SystemClock.uptimeMillis()
        if (now < rollAfter) return
        val energy = (speed / 15f).coerceAtMost(1f)
        rollAfter = now + (190f - 54f * energy).toLong()
        audio?.roll(root, TimeRail.slope(body.position) > .32f, .24f + .71f * energy)
    }

    fun arrive(id: String) {
        if (held != id || impact != 0L) return
        impact = SystemClock.uptimeMillis()
        emitter?.let { audio?.arrive(it) }
    }

    private fun shimmer(t: Float) {
        val burst = crystals ?: return
        if (t >= 1f) {
            if (burst.selfEnabled) burst.enabled = false
            return
        }
        val p = path.pose ?: return
        val energy = (1f - t) * (1f - t)
        val size = p.scale * (1f + .56f * (1f - energy))
        burst.components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(p.x * .001f, p.y * .001f, p.z * .001f))
            setScaleVector(Vector3(size, size, size))
            setEulerAngles(EulerAngles(-7f * t, 26f * t, 9f * t))
        }
        light?.setBaseColor(Color4(.37f * energy, .82f * energy, energy, 1f))
        if (!burst.selfEnabled) burst.enabled = true
    }

    // Editing ends the gesture only. Keep the PCM stream, movie clock,
    // and its emitter attached to the now stationary glass.
    fun pin() {
        clock?.cancel()
        clock = null
        val rest = Vector4(0f, 0f, 1f, 0f)
        runCatching { cover?.animate(rest) }
        held?.let { runCatching { path.animateMovie?.invoke(it, rest) } }
        crystals?.takeIf { it.valid }?.enabled = false
    }

    fun release() {
        pin()
        held = null
        emitter = null
        cover = null
        audio?.release()
    }

    fun verifiedMovie(id: String) = held == id && emitter?.let { audio?.verified(it) } == true

    fun clear() {
        release()
        path.movieAudio = null
        audio?.close()
        audio = null
        crystals?.takeIf { it.valid }?.destroy(true)
        crystals = null
        runCatching { light?.close() }
        runCatching { mesh?.close() }
        light = null
        mesh = null
    }

    // 27 tapered, radial ice facets in one draw, distributed in depth, never a flat halo.
    private fun crystalMesh(): MeshResource {
        val verts = mutableListOf<Vector3>()
        val indices = mutableListOf<Int>()
        repeat(27) { i ->
            val y = (i + .5f) * 2f / 27f - 1f
            val r = sqrt(1f - y * y)
            val a = 2.399963f * i
            val c = cos(a)
            val s = sin(a)
            val radius = OrbGeometry.RADIUS + .004f + (i * 7 % 11) * .0012f
            val length = .003f + (i * 5 % 7) * .0011f
            val w = .24f * length
            fun point(h: Float, u: Float, v: Float) = Vector3(
                h*r*c - u*s - v*y*c, h*y + v*r, h*r*s + u*c - v*y*s)
            val b = verts.size
            verts += point(radius + length, 0f, 0f)
            verts += point(radius - length*.52f, 0f, 0f)
            verts += point(radius, w, 0f)
            verts += point(radius, 0f, w)
            verts += point(radius, -w, 0f)
            verts += point(radius, 0f, -w)
            for (k in 0..3) {
                val u = b + 2 + k
                val v = b + 2 + (k+1)%4
                indices += listOf(b, u, v, b+1, v, u)
            }
        }
        return MeshResource.createWithMeshModel(MeshModel(verts, indices), name = "memory_ice")
    }
}
