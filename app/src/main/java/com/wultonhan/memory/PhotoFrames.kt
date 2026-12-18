package com.wultonhan.memory

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import android.os.SystemClock
import com.pico.spatial.core.ecs.resource.MaterialTextureParameter
import com.pico.spatial.core.ecs.resource.MaterialTextureSampler
import com.pico.spatial.core.ecs.resource.SamplerMinFilter
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
import com.pico.spatial.core.ecs.resource.TextureResource
import java.io.Closeable

// Only the first five distinct animations can play. Keep the hand and
// projection first, in album order, even when they arrive at the very end.
internal fun activeAnimations(visible: List<MemoryItem>, held: String?, wall: String?): List<MemoryItem> {
    val limit = 5
    val priorityCount = (if (held != null) 1 else 0) + (if (wall != null && wall != held) 1 else 0)
    var priority = 0
    val selected = ArrayList<MemoryItem>(limit)
    for (item in visible) {
        if (!item.isPhoto || !item.animated || item.missing) continue
        val active = item.id == held || item.id == wall
        if (!active && selected.size == limit) continue
        if (selected.any { it.id == item.id }) continue
        if (active) {
            if (selected.size == limit) selected.removeAt(limit - 1)
            selected.add(priority++, item)
        } else selected.add(item)
        if (selected.size == limit && priority == priorityCount) break
    }
    return selected
}

/** Do not consume the start of a short animation during the projector's
 * light cue. Lifting the seated orb arms a new start for the same file. */
internal class PhotoProjection {
    var id: String? = null
        private set

    fun enter(held: String?, playing: String?, revealed: Boolean): String? {
        val wall = playing?.takeUnless { it == held }
        if (wall == id) return null
        id = wall?.takeIf { revealed }
        return id
    }
}

/** Create an unbound resource on IO. A cancellation on the dispatch back to
 * Stage can discard withContext's result, so the caller must own the pending
 * handle even in that gap. Only a successful bind transfers ownership. */
internal suspend inline fun <T : Closeable> uploadPhoto(
    crossinline create: () -> T,
    bind: (T) -> Boolean,
): Boolean {
    var pending: T? = null
    try {
        withContext(Dispatchers.IO) { pending = create() }
        currentCoroutineContext().ensureActive()
        if (!bind(checkNotNull(pending))) return false
        pending = null
        return true
    } finally {
        pending?.close()
    }
}

/** The same image can occupy two rails and the projector. On the Stage thread,
 * publish one native texture to all its samplers before releasing the old one. */
internal class PhotoFrames {
    private val frames = mutableMapOf<String, MaterialTextureParameter>()
    private val listeners = mutableMapOf<String, MutableSet<PhotoSampler>>()
    private val owners = mutableMapOf<String, AnimatedPhoto>()
    private var held: String? = null
    private val projection = PhotoProjection()

    fun sync(held: String?, playing: String?, revealed: Boolean) {
        this.held = held
        val id = projection.enter(held, playing, revealed) ?: return
        val player = owners[id] ?: return // A newly visible item starts at zero already.
        player.restart()
        // Rebind the still first frame to every consumer together while the
        // decoder opens. Never let the held playhead flash on the wall.
        publish(id, null)
    }

    fun attach(id: String, target: PhotoSampler) {
        listeners.getOrPut(id) { mutableSetOf() }.add(target)
        target.draw(frames[id])
    }

    fun detach(id: String, target: PhotoSampler) {
        listeners[id]?.let {
            it.remove(target)
            if (it.isEmpty()) listeners.remove(id)
        }
    }

    fun start(app: Context, item: MemoryItem): Closeable {
        val id = item.id
        var uploaded = 0L
        val player = AnimatedPhoto(app, item, 768) { bitmap ->
            val now = SystemClock.uptimeMillis()
            // Drop intermediate shelf uploads, never advance a GIF by counting
            // render frames. Picking up a preview preserves the decoder clock.
            if (listeners.containsKey(id) && (held == id || projection.id == id || now - uploaded >= 80)) {
                // Texture creation synchronizes with the PICO render service. In
                // particular, its idle tick can take much longer than a frame.
                // Never block gestures on that wait. Borrow the decoder's output
                // until upload completes and discard it if the item left the rail.
                uploadPhoto({
                    TextureResource.create(bitmap, TextureCreateOption().apply {
                        mipmapMode = TextureMipmapMode.NONE
                    })
                }) { texture ->
                    if (!listeners.containsKey(id) || !texture.valid) return@uploadPhoto false
                    texture.toGlobal()
                    publish(id, texture)
                    uploaded = now
                    true
                }
            }
        }
        owners.put(id, player)?.close()
        player.start()
        return Closeable {
            player.close()
            if (owners.remove(id, player)) publish(id, null)
        }
    }

    private fun publish(id: String, next: TextureResource?) {
        // A frame has one immutable sampling configuration, independent of
        // how many surfaces point at it. Bind every consumer before releasing.
        val parameter = next?.let { MaterialTextureParameter(it, motionFilter, 0) }
        val old = if (parameter == null) frames.remove(id) else frames.put(id, parameter)
        listeners[id]?.forEach { it.draw(parameter) }
        old?.texture?.let { if (it.valid) it.close() }
    }

    private val motionFilter by lazy(LazyThreadSafetyMode.NONE) {
        MaterialTextureSampler().apply { minFilter = SamplerMinFilter.LINEAR }
    }
}

/** Owns the sampler binding, never the shared texture. Rebind the poster on
 * pause and unsubscribe pooled glass before it can represent another item. */
internal class PhotoSampler(private val shader: ShaderGraphMaterial) {
    private var fallback: TextureResource? = null
    private var channel: PhotoFrames? = null
    private var key: String? = null
    private var bound: TextureResource? = null

    fun bind(texture: TextureResource, frames: PhotoFrames?, id: String?) {
        detach()
        // By default the SDK releases an unbound sampler immediately. Only
        // animation slots own a dedicated, reusable poster. Pin it until detach.
        if (frames != null && id != null) texture.toGlobal()
        fallback = texture
        if (frames != null && id != null) {
            channel = frames
            key = id
            // Attach binds either the live frame or its fallback in one write.
            frames.attach(id, this)
        } else draw(null)
    }

    fun detach() {
        key?.let {
            channel?.detach(it, this)
            fallback?.takeIf { poster -> poster.valid }?.close()
        }
        channel = null
        key = null
        bound = null
        fallback = null
    }

    fun draw(frame: MaterialTextureParameter?) {
        val texture = frame?.texture ?: fallback ?: return
        if (bound === texture || !shader.valid) return
        shader.setParameter("picture", frame ?: MaterialTextureParameter(texture, stillFilter, 0))
        bound = texture
    }

    private companion object {
        val stillFilter = MaterialTextureSampler().apply { minFilter = SamplerMinFilter.LINEAR_MIPMAP_LINEAR }
    }

    fun verified() = bound?.valid == true && shader.getParameter("picture", TextureResource::class.java) == bound
    fun current() = bound?.takeIf { it !== fallback && verified() }
}
