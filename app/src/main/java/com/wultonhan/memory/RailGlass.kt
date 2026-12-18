package com.wultonhan.memory

import android.util.Log
import androidx.compose.runtime.staticCompositionLocalOf
import com.pico.spatial.core.ecs.DrawOrderGroup
import com.pico.spatial.core.ecs.DrawOrderGroupComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.core.math.Vector4
import kotlin.math.sqrt

// UV0 encodes the dye and cross-section, not a texture parameterization.
internal fun railTangent(n: Vector3): Vector4 {
    return if (n.y*n.y < .81f) {
        val r = 1f / sqrt(n.x*n.x+n.z*n.z)
        Vector4(n.z*r,0f,-n.x*r,1f)
    } else {
        val r = 1f / sqrt(n.y*n.y+n.z*n.z)
        Vector4(0f,n.z*r,-n.y*r,1f)
    }
}

internal val LocalRailGlass = staticCompositionLocalOf<RailGlass> { error("Missing album glass") }

/** One Stage-thread material for the rails and every key. A panel can outlive
 * a rail rebuild, and the palm keys may mount before the rails. Only finish
 * 58 reads the moving reel's travel uniform. Plates do not count as buttons. */
internal class RailGlass {
    private val buttons = mutableSetOf<Entity>()
    private var users = 0
    private var bundle: AssetBundle? = null
    private var lake: TextureResource? = null
    private var material: Material? = null
    val graph get() = material as? ShaderGraphMaterial

    private fun load(): Material {
        var shader: ShaderGraphMaterial? = null
        return try {
            val pack = AssetBundle.load("asset://glass-rails.bundle").also { bundle = it }
            shader = ShaderGraphMaterial.loadFromAssetBundle(pack, "Scenes/Rails/Root/GlassRails")
            check(shader.valid)
            lake = checkNotNull(OrbLake.bind(shader))
            shader
        } catch (e: Exception) {
            OrbLake.release(shader)
            shader?.takeIf { it.valid }?.close()
            bundle?.takeIf { it.valid }?.close()
            bundle = null
            Log.e("MemoryRails","Glass material unavailable",e)
            PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(.66f,.77f,.89f,.28f))
                setRoughness(.36f)
            }
        }
    }

    fun acquire(button: Entity? = null): Material {
        val surface = material ?: load().also { material = it }
        if (button != null) buttons.add(button)
        users++
        return surface
    }

    fun release(button: Entity? = null) {
        if (button != null) buttons.remove(button)
        check(users > 0)
        if (--users > 0) return
        OrbLake.release(graph)
        material?.takeIf { it.valid }?.close()
        bundle?.takeIf { it.valid }?.close()
        material = null
        bundle = null
        lake = null
    }

    // On-device check of the actual model bindings, including hidden palm keys.
    fun verifiedButtonCount(): Int {
        val surface = graph ?: return -1
        if (!surface.valid || !OrbLake.verified(surface,lake)) return -1
        return if (buttons.all { it.valid &&
            it.components[ModelComponent::class.java]?.materials?.singleOrNull() == surface
        }) buttons.size else -1
    }
}

/** The compositor owns the glyph and touch surface, the mesh owns the glass.
 * In particular this entity never gets an input or collision component. */
internal class RailKey(parent: Entity, private val finish: RailGlass, order: DrawOrderGroup,
                       width: Float, height: Float, corner: Float, depth: Float) : AutoCloseable {
    private val mesh = MeshResource.createWithMeshModel(
        railKeyMesh(width,height,corner,depth), name = "MemoryRailKey")
    private val node = Entity().apply {
        parent.addChild(this)
        components.set(TransformComponent())
        components.set(ModelComponent(mesh,finish.acquire(this)))
        components.set(DrawOrderGroupComponent(order,1))
    }
    private var closed = false

    fun move(x: Float, y: Float, z: Float) {
        node.components[TransformComponent::class.java]?.setPosition(Vector3(x,y,z))
    }

    override fun close() {
        if (closed) return
        closed = true
        if (node.valid) node.destroy(true)
        if (mesh.valid) mesh.close()
        finish.release(node)
    }
}
