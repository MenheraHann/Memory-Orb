package com.wultonhan.memory

import android.graphics.Bitmap
import android.util.Log
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.ecs.video.VideoTextureSampleMode
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.core.math.Vector4

/** Scale the unit quad by SCALE times the intended image size. wall.glsl
 * reserves the same margin for the light that falls outside the image. */
internal object WallOptics {
    const val SCALE = 1.24f
    fun fit(aspect: Float) = Vector2(maxOf(aspect, 1f), maxOf(1f / aspect, 1f))

    // Actual image coordinates come from object position. Encode the film in
    // one UV corner, outside the sphere's inscribed disk even after a V flip.
    // This lets both surfaces reuse the existing glass mesh on handoff.
    fun videoUV() = listOf(Vector2(0f, 0f), Vector2(.0625f, 0f),
        Vector2(.0625f, .0625f), Vector2(0f, .0625f))

    // All three projection shaders use local positions. The backing retains
    // the plate for the lifetime of the deck, including between two videos.
    private var quad: MeshResource? = null
    fun mesh(): MeshResource = quad?.takeIf { it.valid } ?: MeshResource.createWithMeshModel(
        MeshModel(
            positions = listOf(Vector3(-.5f, -.5f, 0f), Vector3(.5f, -.5f, 0f),
                Vector3(.5f, .5f, 0f), Vector3(-.5f, .5f, 0f)),
            triangleIndices = listOf(0, 1, 2, 0, 2, 3),
            normals = List(4) { Vector3(0f, 0f, 1f) },
            uv0 = videoUV()
        ),
        BoundingBox(Vector3.ZERO, Vector3(.5f, .5f, .001f)), "memory_wall"
    ).also { quad = it }
}

/** Each decoder or photo plane owns a distinct set of uniforms. */
internal class WallGraph(kind: String) {
    private val bundle = AssetBundle.load("asset://wall-${kind.lowercase()}.bundle")
    val shader = try {
        ShaderGraphMaterial.loadFromAssetBundle(bundle, "Scenes/Wall$kind/Root/MemoryWall$kind")
            .also { check(it.valid) { "Invalid MemoryWall$kind material" } }
    } catch (e: Exception) {
        bundle.close()
        throw e
    }
    private var params: Optics? = null
    private var aspect = 0f
    private var fit: Vector2? = null
    private var opacity = 1f

    fun dim(value: Float) {
        if (value == opacity) return
        shader.setParameter("wallOpacity", value)
        opacity = value
    }

    fun update(p: Optics, eyeAspect: Float) {
        if (p == params && aspect == eyeAspect) return
        require(eyeAspect.isFinite() && eyeAspect > 0f)
        p.publishChanges(params) { key, value -> shader.setParameter(key, value) }
        if (aspect != eyeAspect) {
            val size = WallOptics.fit(eyeAspect)
            shader.setParameter("fit", size)
            fit = size
        }
        params = p
        aspect = eyeAspect
    }

    fun verified(p: Optics, active: ShaderGraphMaterial = shader): Boolean =
        active.valid && p == params &&
            active.getParameter("wallOpacity", Float::class.javaObjectType) == opacity &&
            active.getParameter("knobs", Vector4::class.java) == p.knobs &&
            active.getParameter("accent", Vector4::class.java) == p.accent &&
            active.getParameter("fit", Vector2::class.java) == fit

    fun close() {
        runCatching { if (shader.valid) shader.close() }
        runCatching { bundle.close() }
    }
}

internal class WallVideo(private val video: VideoMaterial) {
    private var graph: WallGraph? = null
    private var player: VideoPlayerComponent? = null
    private var lake: TextureResource? = null
    private var dock: OrbGlass? = null
    private var cover: OrbPicture? = null
    private var weight = 1f
    private val transition get() = Vector2(if (cover?.stereo == true) 1f else 0f, weight)

    fun setPoster(picture: OrbPicture?) {
        if (picture == null || picture == cover || !picture.texture.valid) return
        graph?.shader?.setParameter("poster", picture.texture)
        cover = picture
        graph?.shader?.setParameter("transition", transition)
    }

    fun dim(value: Float) { graph?.dim(value) }
    fun measuredOpacity() = graph?.shader?.getParameter("wallOpacity", Float::class.javaObjectType)

    fun fade(value: Float) {
        if (weight == value) return
        weight = value
        if (cover != null) graph?.shader?.setParameter("transition", transition)
    }

    fun animate(value: Vector4) { graph?.shader?.setParameter("touch", value) }

    fun verifiedPoster(): Boolean {
        val shader = graph?.shader ?: return false
        val texture = cover?.texture ?: return false
        return texture.valid && shader.getParameter("poster", TextureResource::class.java) == texture &&
            shader.getParameter("transition", Vector2::class.java) == transition
    }

    fun bind(component: VideoPlayerComponent, p: Optics, aspect: Float, prepared: WallGraph?) {
        check(graph == null)
        val binding = prepared ?: WallGraph("Video")
        graph = binding
        try {
            binding.update(p, aspect)
            binding.shader.configureOrbDepth()
            lake = OrbLake.bind(binding.shader)
            video.setDepthTest(true)
            video.setDepthWrite(false)
            check(video.attachShaderGraphMaterial(binding.shader)) { "Cannot attach MemoryWallVideo" }
            player = component
            component.setTextureSampleMode(VideoTextureSampleMode.RAW)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun update(p: Optics, aspect: Float) = checkNotNull(graph).update(p, aspect)

    fun project(target: OrbGlass?) {
        if (dock === target) return
        dock?.detachDock()
        dock = null
        if (target == null) return
        // A missing orb surface must leave the wall and the still cover intact.
        runCatching { target.attachDock(video, checkNotNull(graph).shader, checkNotNull(player).getDisplayMode()) }
            .onSuccess { dock = target }
            .onFailure { Log.e("MemoryOptics", "Could not share the wall frame with the glass", it) }
    }

    fun verifiedDock(): Boolean = runCatching {
        val component = player ?: return false
        val active = component.getVideoMaterial() ?: return false
        val shader = active.getShaderGraphMaterial() ?: return false
        val expected = if (video.getDimensionMode() == VideoDimensionMode.MONO) DisplayMode.MONO else DisplayMode.STEREO
        active == video && component.getTextureSampleMode() == VideoTextureSampleMode.RAW &&
            component.getDisplayMode() == expected && OrbLake.verified(shader, lake) &&
            dock?.verifiedDock(active, expected) == true
    }.onFailure { Log.e("MemoryOptics", "Dock readback failed", it) }.getOrDefault(false)

    fun verified(p: Optics): Boolean = runCatching {
        val component = player ?: return false
        val active = component.getVideoMaterial()?.getShaderGraphMaterial() ?: return false
        component.getTextureSampleMode() == VideoTextureSampleMode.RAW && graph?.verified(p, active) == true
    }.onFailure { Log.e("MemoryOptics", "Projection video readback failed", it) }.getOrDefault(false)

    fun close() {
        project(null)
        player?.let {
            runCatching { it.setTextureSampleMode(VideoTextureSampleMode.NONE) }
            runCatching { video.detachShaderGraphMaterial() }
        }
        player = null
        OrbLake.release(graph?.shader)
        lake = null
        graph?.close()
        graph = null
        cover = null
    }
}

internal class WallPhoto(private val parent: Entity) {
    private var graph: WallGraph? = null
    private var surface: Entity? = null
    private var source: Bitmap? = null
    private var packed = false
    private var picture: TextureResource? = null

    private var sampler: PhotoSampler? = null
    private var cutout = false
    fun currentFrame() = sampler?.current()
    fun dim(value: Float) { graph?.dim(value) }
    fun measuredOpacity() = graph?.shader?.getParameter("wallOpacity", Float::class.javaObjectType)
    fun poster() = picture?.takeIf { it.valid }?.let { OrbPicture(it, packed) }

    fun replace(bitmap: Bitmap, stereo: Boolean, p: Optics, item: MemoryItem? = null,
                frames: PhotoFrames? = null, prepared: TextureResource? = null) {
        require(!bitmap.isRecycled)
        val binding = graph ?: WallGraph("Photo").also { graph = it }
        val aspect = bitmap.width * (if (stereo) .5f else 1f) / bitmap.height
        binding.update(p, aspect)
        if (source !== bitmap || picture?.valid != true || packed != stereo) {
            // Still posters share their live orb's upload. A GIF fallback is
            // explicitly pinned and released by its own PhotoSampler.
            val texture = prepared ?: orbTexture(bitmap, shared = item?.animated != true)
            check(texture.valid)
            val slot = sampler ?: PhotoSampler(binding.shader).also { sampler = it }
            slot.bind(texture, frames, item?.takeIf { it.animated }?.id)
            cutout = item?.transparent == true
            binding.shader.setParameter("cutout", if (cutout) 1f else 0f)
            binding.shader.setParameter("stereo", if (stereo) 1f else 0f)
            picture = texture
            packed = stereo
            source = bitmap
        }
        // Attach only after the texture is ready. Replacing a preview with
        // a full-resolution pair changes the sampler on the same draw call.
        if (surface == null) {
            val child = Entity()
            surface = child
            child.components.set(TransformComponent())
            child.components.set(ModelComponent(WallOptics.mesh(), binding.shader))
            parent.addChild(child)
        }
    }

    fun verified(p: Optics): Boolean = runCatching {
        val child = surface ?: return false
        val binding = graph ?: return false
        val stereo = if (packed) 1f else 0f
        child.valid && child.selfEnabled && child.components[ModelComponent::class.java]?.mesh?.valid == true &&
            picture?.valid == true && binding.verified(p) &&
            binding.shader.getParameter("stereo", Float::class.javaObjectType) == stereo &&
            binding.shader.getParameter("cutout", Float::class.javaObjectType) == (if (cutout) 1f else 0f) &&
            sampler?.verified() == true
    }.onFailure { Log.e("MemoryOptics", "Projection photo readback failed", it) }.getOrDefault(false)

    fun close() {
        sampler?.detach()
        sampler = null
        surface?.takeIf { it.valid }?.destroy(true)
        surface = null
        graph?.close()
        graph = null
        picture = null
        source = null
    }
}
