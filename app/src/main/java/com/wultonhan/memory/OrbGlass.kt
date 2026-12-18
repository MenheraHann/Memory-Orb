package com.wultonhan.memory

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.WeakHashMap
import java.util.IdentityHashMap
import java.lang.ref.WeakReference
import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialTextureParameter
import com.pico.spatial.core.ecs.resource.MaterialTextureSampler
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.SamplerMinFilter
import com.pico.spatial.core.ecs.resource.SamplerWrapMode
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoTextureSampleMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector4

internal data class OrbPicture(val texture: TextureResource, val stereo: Boolean)

// Stage thread only. Two rails and the wall may display the same still.
// The SDK owns bound textures. Never keep the source bitmap or texture alive
// here and never share an animation's privately pinned fallback.
private class TextureSlot(val revision: Int, val texture: WeakReference<TextureResource>)
private val stills = WeakHashMap<Bitmap, TextureSlot>()

private fun cachedStill(bitmap: Bitmap): TextureResource? {
    val existing = stills[bitmap] ?: return null
    if (existing.revision != bitmap.generationId) return null
    return existing.texture.get()?.takeIf { it.valid }
}

private fun rememberStill(bitmap: Bitmap, texture: TextureResource) {
    // Native upload itself can advance generationId. Read it after upload.
    stills[bitmap] = TextureSlot(bitmap.generationId, WeakReference(texture))
    // A long scroll may leave many weak keys awaiting a GC. Dropping
    // a cache entry must never close a texture bound to a material.
    if (stills.size > 160) {
        val keys = stills.keys.iterator()
        if (keys.hasNext()) { keys.next(); keys.remove() }
    }
}

private fun createPoster(bitmap: Bitmap) =
    TextureResource.create(bitmap, TextureCreateOption().apply {
        mipmapMode = TextureMipmapMode.GENERATE_ALL
    })

internal fun orbTexture(bitmap: Bitmap, shared: Boolean): TextureResource {
    if (shared) cachedStill(bitmap)?.let { return it }
    return createPoster(bitmap).also { if (shared) rememberStill(bitmap, it) }
}

/** The cover and movie materials outlive each other during a handoff. Keep one
 * ordinary equirectangular texture until the last material detaches. This is
 * independent of EveningWorld's prefiltered lighting cubemap. */
internal object OrbLake {
    private var current: TextureResource? = null
    // All cover and movie graphs are owned and updated on the Stage thread.
    // Keep the current value even while the gallery is empty or changing media.
    private val bindings = IdentityHashMap<ShaderGraphMaterial,TextureResource>()
    private var room = 0f

    fun followBackdrop(opacity: Float) {
        val next = 1f - opacity.coerceIn(0f,1f)
        if (next == room) return
        room = next
        for (shader in bindings.keys) {
            if (shader.valid) shader.setParameter("roomMix",room)
        }
    }

    // Read the native uniforms, including hidden posters and standby videos.
    fun matchesBackdrop(opacity: Float, minimum: Int): Boolean =
        bindings.size >= minimum && room == 1f - opacity &&
            bindings.keys.all { it.valid && it.getParameter("roomMix", Float::class.javaObjectType) == room }

    private fun load() = runCatching {
        TextureResource.load(VirtualScene.PROBE, option = TextureCreateOption().apply {
            name = "MemoryLake2D"
            mipmapMode = TextureMipmapMode.GENERATE_ALL
        }).also { check(it.valid) }
    }.onFailure { Log.e("MemoryOptics", "Cannot load reflection map", it) }.getOrNull()

    private fun parameter(lake: TextureResource) =
        MaterialTextureParameter(lake, MaterialTextureSampler().apply {
            minFilter = SamplerMinFilter.LINEAR_MIPMAP_LINEAR
            sWrapMode = SamplerWrapMode.REPEAT
            tWrapMode = SamplerWrapMode.CLAMP_TO_EDGE
        }, 0)

    // The bundled 512 x 256 JPEG is decoded once on first use, never per frame.
    fun bind(shader: ShaderGraphMaterial): TextureResource? {
        val lake = current?.takeIf { it.valid } ?: load()?.also { current = it } ?: return null
        bindings[shader] = lake
        return try {
            shader.setParameter("roomMix",room)
            shader.setParameter("lake",parameter(lake))
            lake
        } catch (e: Exception) {
            release(shader)
            Log.e("MemoryOptics", "Cannot bind reflection map", e)
            null
        }
    }

    fun verified(shader: ShaderGraphMaterial, lake: TextureResource?): Boolean {
        val live = bindings[shader] ?: return false
        return live === lake && live === current && live.valid &&
            shader.getParameter("lake", TextureResource::class.java) == live &&
            shader.getParameter("roomMix", Float::class.javaObjectType) == room
    }

    fun release(shader: ShaderGraphMaterial?) {
        val lake = bindings.remove(shader) ?: return
        if (bindings.containsValue(lake)) return
        if (lake === current) current = null
        runCatching { if (lake.valid) lake.close() }
    }
}

/** One visible glass surface over a smaller, concentric, depth-writing core. */
internal class OrbGlass(
    private val root: Entity, cover: Bitmap?, stereo: Boolean, params: Optics,
    transparent: Boolean = false, frames: PhotoFrames? = null, motion: String? = null
) {
    // Supply the final sampler mode on the first upload. Otherwise a GIF
    // first allocates a still texture, then another private poster immediately.
    constructor(root: Entity, item: StageBall, frames: PhotoFrames, params: Optics) :
        this(root, item.cover, item.stereo, params, item.transparent, frames, item.id.takeIf { item.animated })

    // Keep the core on the physical root when the stereo movie takes over
    // the cover. Both share the same motion, scale and visibility.
    private val core = MediaBacking.innerBall(root)
    private val surface = Entity().also { root.addChild(it) }
    private val graph = runCatching {
        ShaderGraphMaterial.loadFromAssetBundle(assets(), "Scenes/Cover/Root/MemoryCover").also {
            check(it.valid)
            it.configureOrbDepth()
        }
    }.onFailure { Log.e("MemoryOptics", "Cannot open stereo cover material", it) }.getOrNull()
    private val sampler = graph?.let { PhotoSampler(it) }
    private var animationId: String? = null
    private var animationFrames: PhotoFrames? = null
    private var fitSubject = false
    private var last: Optics? = null
    private var image: Bitmap? = null
    private var revision = 0
    private var packed = false
    private var picture: TextureResource? = null
    private var crop = Vector2(1f, 1f)
    private var closed = false
    private val lake = graph?.let { OrbLake.bind(it) }
    private var handPreview = false
    private var dockSurface: Entity? = null
    private var dockShader: ShaderGraphMaterial? = null
    private var touch = Vector4(0f, 0f, 1f, 0f)

    init {
        tune(params)
        replacePicture(cover, stereo, transparent, frames, motion)
        val material = graph ?: PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(.90f, .43f, .09f, 1f))
            setRoughness(.12f)
        }
        surface.components.set(TransformComponent().apply {
            // A fallback without the custom shader has no scattering margin.
            if (graph == null) {
                val k = OrbGeometry.RADIUS / OrbGeometry.COVERAGE_RADIUS
                setScaleVector(com.pico.spatial.core.math.Vector3(k,k,k))
            }
        })
        val mesh = if (graph == null) OrbGeometry.fallbackSurface() else OrbGeometry.surface()
        surface.components.set(ModelComponent(mesh, material))
        live++
    }

    fun poster() = picture?.takeIf { !closed && image != null && it.valid }?.let { OrbPicture(it, packed) }

    fun animate(value: Vector4) {
        if (closed || value == touch) return
        if (graph?.valid == true) graph.setParameter("touch", value)
        dockShader?.setParameter("touch", value)
        touch = value
    }

    fun showMovie(active: Boolean) {
        if (closed || handPreview == active) return
        handPreview = active
        refreshCover()
    }

    private fun refreshCover() {
        val visible = !handPreview && dockSurface == null
        if (!closed && surface.valid && surface.selfEnabled != visible) surface.enabled = visible
    }

    // The socket model is a child of the physical glass. It follows the exact
    // look-at, scale and displacement of the core, even during a cancelled swap.
    // Only the wall has a VideoPlayerComponent or an audio channel.
    fun attachDock(video: VideoMaterial, shader: ShaderGraphMaterial, display: DisplayMode) {
        check(!closed && root.valid && dockSurface == null)
        val child = Entity()
        try {
            child.components.set(TransformComponent())
            // A plain model can show only the video's base colour. Give the
            // sphere its own receiver, sharing the wall's live per-eye texture
            // and display mode without opening another player or audio stream.
            val receiver = VideoComponent(OrbGeometry.surface(), video)
            child.components.set(receiver)
            receiver.setDisplayMode(display)
            receiver.setTextureSampleMode(VideoTextureSampleMode.RAW)
            check(receiver.getVideoMaterial() == video)
            shader.setParameter("touch", touch)
            root.addChild(child)
            dockSurface = child
            dockShader = shader
            refreshCover()
        } catch (e: Exception) {
            if (child.valid) child.destroy(true)
            dockSurface = null
            dockShader = null
            refreshCover()
            throw e
        }
    }

    fun detachDock() {
        val child = dockSurface ?: return
        dockShader = null
        dockSurface = null
        if (child.valid) child.destroy(true)
        refreshCover()
    }

    fun verifiedDock(video: VideoMaterial, display: DisplayMode): Boolean {
        val child = dockSurface ?: return false
        val receiver = child.components[VideoComponent::class.java] ?: return false
        if (receiver.getVideoMaterial() != video || receiver.getDisplayMode() != display ||
            receiver.getTextureSampleMode() != VideoTextureSampleMode.RAW) return false
        val mesh = receiver.getMesh()
        val shader = dockShader ?: return false
        return !closed && !surface.selfEnabled && child.selfEnabled && verifiedCore() &&
            mesh == OrbGeometry.surface() &&
            video.getShaderGraphMaterial() == shader &&
            shader.getParameter("touch", Vector4::class.java) == touch && shader.hasOrbDepth() &&
            OrbGeometry.hasRadius(mesh, OrbGeometry.COVERAGE_RADIUS)
    }

    fun tune(p: Optics) {
        if (last == p) return
        graph?.let { shader -> p.publishChanges(last) { key, value -> shader.setParameter(key, value) } }
        last = p
    }

    fun currentFrame() = sampler?.current()

    private var upload: Job? = null

    private fun cancelUpload() {
        upload?.cancel()
        upload = null
    }

    fun stopAnimation() {
        cancelUpload()
        if (animationId != null) {
            sampler?.detach()
            // detach closes the private global texture. A pooled orb must
            // never skip its next bind, even if it gets the same bitmap.
            picture = null
            image = null
        }
        animationId = null
        animationFrames = null
    }

    fun replacePicture(item: StageBall, frames: PhotoFrames) {
        cancelUpload()
        replacePicture(item.cover, item.stereo, item.transparent, frames, item.id.takeIf { item.animated })
    }

    // A newly decoded poster fills a placeholder. Never wait for the native
    // texture upload in the pointer callback or Compose's scene update.
    // Reusing this root cancels both queued and in-flight results.
    fun fillPoster(item: StageBall, frames: PhotoFrames, scope: CoroutineScope, queue: Mutex) {
        cancelUpload()
        val bitmap = item.cover ?: return
        upload = scope.launch {
            try {
                queue.withLock {
                    if (closed || bitmap.isRecycled) return@withLock
                    val motion = item.id.takeIf { item.animated }
                    if (motion == null && cachedStill(bitmap) != null) {
                        replacePicture(bitmap, item.stereo, item.transparent, frames)
                        return@withLock
                    }
                    uploadPhoto({ createPoster(bitmap) }) { texture ->
                        if (closed || bitmap.isRecycled || !texture.valid) return@uploadPhoto false
                        replacePicture(bitmap, item.stereo, item.transparent, frames, motion, texture)
                        if (picture !== texture) return@uploadPhoto false
                        if (motion == null) rememberStill(bitmap, texture)
                        true
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Log.w("MemoryOptics", "Could not upload rail poster", e)
            }
        }
    }

    fun replacePicture(cover: Bitmap?, stereo: Boolean, transparent: Boolean = false,
                       frames: PhotoFrames? = null, id: String? = null, prepared: TextureResource? = null) {
        val shader = graph ?: return
        val bitmap = cover?.takeUnless { it.isRecycled }
        val generation = bitmap?.generationId ?: 0
        val pair = bitmap != null && stereo
        val fitted = transparent && bitmap != null
        val motion = id.takeIf { bitmap != null }
        val channel = if (motion == null) null else frames
        if (image === bitmap && revision == generation && packed == pair && fitSubject == fitted &&
            animationId == motion && animationFrames === channel && picture?.valid == true) return
        try {
            val texture = prepared ?: if (bitmap != null) orbTexture(bitmap, motion == null) else placeholder()
            val aspect = if (bitmap == null) 1f else bitmap.width * (if (pair) .5f else 1f) / bitmap.height
            val (u, v) = orbCrop(aspect)
            // The transparent subject fits inside the refracted circle. Fit > 1
            // keeps the whole subject visible. Source alpha never changes the depth core.
            val fit = if (fitted) Vector2(1.58f / v, 1.58f / u) else Vector2(u, v)
            sampler?.bind(texture, channel, motion)
            if (picture == null || packed != pair) shader.setParameter("stereo", if (pair) 1f else 0f)
            if (picture == null || crop != fit) shader.setParameter("fit", fit)
            animationId = motion
            animationFrames = channel
            fitSubject = fitted
            crop = fit
            picture = texture
            image = bitmap
            revision = bitmap?.generationId ?: 0
            packed = pair
        } catch (e: Exception) {
            Log.e("MemoryOptics", "Cannot bind orb picture", e)
        }
    }

    fun verifiedCore(): Boolean = MediaBacking.verified(core) &&
        OrbGeometry.hasRadius(core.components[ModelComponent::class.java]?.mesh, OrbGeometry.CORE_RADIUS) &&
        core.components[TransformComponent::class.java]?.position == com.pico.spatial.core.math.Vector3.ZERO

    fun verified(p: Optics): Boolean {
        return runCatching {
            if (!surface.valid || !surface.selfEnabled || graph == null) return false
            val model = surface.components[ModelComponent::class.java] ?: return false
            val shader = model.materials.singleOrNull() as? ShaderGraphMaterial ?: return false
            verifiedCore() && image != null && shader.hasOrbDepth() && last == p &&
                OrbGeometry.hasRadius(model.mesh, OrbGeometry.COVERAGE_RADIUS) &&
                shader.getParameter("knobs", Vector4::class.java) == p.knobs &&
                shader.getParameter("accent", Vector4::class.java) == p.accent &&
                shader.getParameter("fit", Vector2::class.java) == crop &&
                shader.getParameter("stereo", Float::class.javaObjectType) == (if (packed) 1f else 0f) &&
                picture?.valid == true && sampler?.verified() == true &&
                OrbLake.verified(shader, lake)
        }.onFailure { Log.e("MemoryOptics", "Cover readback failed", it) }.getOrDefault(false)
    }

    fun close() {
        if (closed) return
        closed = true
        stopAnimation()
        detachDock()
        if (surface.valid) surface.destroy(true)
        if (core.valid) core.destroy(true)
        runCatching { graph?.takeIf { it.valid }?.close() }
        OrbLake.release(graph)
        if (--live == 0) {
            runCatching { bundle?.close() }
            bundle = null
        }
    }

    // Stage work runs on the UI thread. Share native geometry and the asset
    // container across the rack, never the per-ball uniforms.
    private companion object {
        var live = 0
        var bundle: AssetBundle? = null
        var empty: TextureResource? = null
        fun assets() = bundle ?: AssetBundle.load("asset://orb-cover.bundle").also { bundle = it }
        fun placeholder(): TextureResource {
            empty?.takeIf { it.valid }?.let { return it }
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.eraseColor(0xff473121.toInt())
                TextureResource.create(bitmap).also { empty = it }
            } finally { bitmap.recycle() }
        }
    }
}
