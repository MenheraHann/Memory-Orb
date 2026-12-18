package com.wultonhan.memory

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3

/** Black geometry in the opaque pass. No decoder, lights or input targets. */
internal object MediaBacking {
    private var sharedBlack: UnlitMaterial? = null

    private fun black() = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
        setBaseColor(Color4(0f, 0f, 0f, 1f))
        setDepthTest(true)
        setDepthWrite(true)
    }

    fun innerBall(root: Entity): Entity {
        val material = sharedBlack?.takeIf { it.valid } ?: black().also { sharedBlack = it }
        return Entity().also {
            it.components.set(TransformComponent())
            it.components.set(ModelComponent(OrbGeometry.innerSphere(), material))
            root.addChild(it)
        }
    }

    fun verified(entity: Entity): Boolean {
        if (!entity.valid || !entity.selfEnabled) return false
        val model = entity.components[ModelComponent::class.java] ?: return false
        val material = model.materials.singleOrNull() as? UnlitMaterial ?: return false
        val color = material.getBaseColor()
        return model.mesh.valid && material.valid && material.getBlendingMode() == BlendingMode.OPAQUE &&
            material.getDepthWrite() && material.getDepthTest() &&
            color.red == 0f && color.green == 0f && color.blue == 0f && color.alpha == 1f
    }
}

/** Same coordinate system as the film, including the scattering margin. */
internal data class PlateSize(val width: Float, val height: Float) {
    val fit get() = WallOptics.fit(width / height)
    companion object {
        const val DEPTH = .004f

        fun forImage(width: Float, height: Float): PlateSize? {
            if (!width.isFinite() || !height.isFinite()) return null
            val short = minOf(width, height)
            // Degenerate or extremely thin media must not leave a depth plate.
            if (short < .05f) return null
            return PlateSize(width * WallOptics.SCALE, height * WallOptics.SCALE)
        }
    }
}

/** The opaque pass writes full depth in the centre and progressively less
 * coverage near the rim. The film itself carries the smooth Gaussian matte. */
internal class ScreenBacking {
    private val graph = runCatching { WallGraph("Backing") }
        .onFailure { Log.e("MemoryOptics", "Cannot load opaque projection mask", it) }.getOrNull()
    private var fit: Vector2? = null
    val entity = Entity().apply {
        enabled = false
        components.set(TransformComponent())
        graph?.shader?.let {
            it.setBlendingMode(BlendingMode.OPAQUE)
            it.setCullingMode(MaterialCullingMode.NONE)
            it.setDepthTest(true)
            it.setDepthWrite(true)
            components.set(ModelComponent(WallOptics.mesh(), it))
        }
    }
    val hidden get() = !entity.selfEnabled && !entity.enabledInHierarchy

    fun hide() {
        if (entity.valid && entity.selfEnabled) entity.enabled = false
    }

    fun show(center: Vector3, width: Float, height: Float) {
        val size = PlateSize.forImage(width, height) ?: return hide()
        val transform = entity.components[TransformComponent::class.java] ?: return hide()
        val nextFit = size.fit
        if (fit != nextFit) {
            graph?.shader?.setParameter("fit", nextFit)
            fit = nextFit
        }
        transform.setPosition(Vector3(center.x, center.y, center.z - PlateSize.DEPTH))
        transform.setScaleVector(Vector3(size.width, size.height, 1f))
        if (!entity.selfEnabled) entity.enabled = true
    }

    fun verified(center: Vector3, width: Float, height: Float): Boolean {
        val size = PlateSize.forImage(width, height) ?: return hidden
        val transform = entity.components[TransformComponent::class.java] ?: return false
        val pos = transform.position
        val scale = transform.scaleVector
        val model = entity.components[ModelComponent::class.java] ?: return false
        val shader = model.materials.singleOrNull() as? ShaderGraphMaterial ?: return false
        return entity.selfEnabled && entity.enabledInHierarchy && model.mesh.valid && shader.valid &&
            shader.getBlendingMode() == BlendingMode.OPAQUE && shader.getDepthTest() && shader.getDepthWrite() &&
            shader.getParameter("fit", Vector2::class.java) == size.fit &&
            pos.x == center.x && pos.y == center.y &&
            pos.z == center.z - PlateSize.DEPTH && scale.x == size.width && scale.y == size.height
    }

    fun close() {
        if (entity.valid) entity.destroy(true)
        graph?.close()
    }
}
