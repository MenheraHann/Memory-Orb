package com.wultonhan.memory

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.FileObserver
import android.util.Log
import androidx.compose.runtime.*
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.VideoTextureSampleMode
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector4
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Optics(
    val media: Int = 5888, val width: Int = 55, val blur: Int = 100, val glow: Int = 59,
    val rim: Int = 100, val glint: Int = 100, val tone: Int = 0, val lab: Int = 0,
    val labelColor: Int? = null
) {
    val color get() = labelColor ?: when (tone) { 1 -> 0xff47c3ff; 2 -> 0xffb885ff; else -> 0xffffa83e }.toInt()
    val knobs get() = Vector4(width * .01f, blur * .01f, glow * .01f, rim * .01f)
    val accent get() = Vector4((color shr 16 and 255)/255f, (color shr 8 and 255)/255f,
        (color and 255)/255f, glint * .01f)

    fun showcase(): MemoryItem {
        val movie = media == 5888
        val name = "IMG_$media." + if (movie) "mov" else "heic"
        return MemoryItem(AppleShowcase.id(name), name, AppleShowcase.source(name),
            isPhoto = !movie, layout = Layout.MULTIVIEW, width = if (movie) 1920 else 2688,
            height = if (movie) 1080 else 2016, builtin = true)
    }

    fun json(): JSONObject = JSONObject().put("media",media).put("width",width).put("blur",blur)
        .put("glow",glow).put("rim",rim).put("glint",glint).put("tone",tone).put("lab",lab)

    companion object {
        fun parse(p: JSONObject): Optics {
            fun field(key: String, range: IntRange = 0..100) =
                (p.get(key) as Int).also { require(it in range) }
            return Optics(field("media", 5884..5888).also { require(it != 5887) }, field("width",0..55),
                field("blur"), field("glow"), field("rim"), field("glint"), field("tone",0..2), field("lab",0..1))
        }
    }
}

internal data class Tuning(val revision: Long = 0, val params: Optics = Optics())

// Labels change the accent only. A new media ID or lab revision need not
// allocate vectors or cross the native material boundary at all.
internal inline fun Optics.publishChanges(previous: Optics?, write: (String,Vector4) -> Unit) {
    if (previous == null || previous.width != width || previous.blur != blur ||
        previous.glow != glow || previous.rim != rim) write("knobs", knobs)
    if (previous == null || previous.glint != glint || previous.color != color) write("accent", accent)
}

// Private files only. The debug bridge requires an already authorized USB debugging host.
internal object OrbLab {
    var tuning by mutableStateOf(Tuning())
        private set
    const val RENDERER = "ShaderGraphMaterial · Orb Surface"
    private const val IN = "optics.json"
    private const val OUT = "optics-applied.json"
    @Volatile private var stamp: String? = null

    private fun shaderStamp(app: Context): String {
        stamp?.let { return it }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (asset in listOf("orb.glsl", "orb-glass.bundle", "orb-cover.bundle")) {
            app.assets.open(asset).use { digest.update(it.readBytes()) }
        }
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }.also { stamp = it }
    }

    @Composable
    fun Observe(app: Context) {
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val dir = app.filesDir
        LaunchedEffect(dir) {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val watcher = object : FileObserver(dir, MOVED_TO or CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == IN) changes.trySend(Unit)
                }
            }
            watcher.startWatching()
            try {
                changes.trySend(Unit)
                var first = true
                for (ignored in changes) {
                    val next = withContext(Dispatchers.IO) {
                        File(dir, OUT).delete()
                        val request = File(dir, IN)
                        if (request.length() !in 1..4096L) return@withContext null
                        runCatching {
                            val data = JSONObject(request.readText())
                            val params = Optics.parse(data.getJSONObject("params"))
                            // Don't trap a user in the lab after a disconnected cold start.
                            if (first && params.lab == 1 && System.currentTimeMillis() - request.lastModified() > 60_000)
                                Tuning(0, params.copy(lab = 0))
                            else Tuning(data.getLong("revision").also { require(it > 0) }, params)
                        }.getOrNull()
                    }
                    first = false
                    if (next != null) tuning = next
                }
            } finally {
                watcher.stopWatching()
                changes.close()
                File(dir, OUT).delete()
            }
        }
        val request = tuning
        LaunchedEffect(request) {
            if (request.params.lab == 0 && request.revision != 0L) {
                acknowledge(app, request, "Album")
            }
        }
    }

    suspend fun acknowledge(app: Context, request: Tuning, renderer: String) {
        if (request != tuning || request.revision == 0L) return
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = app.filesDir
                val identity = if (request.params.lab == 1) "$renderer · ${shaderStamp(app)}" else renderer
                val result = JSONObject().put("revision", request.revision)
                    .put("params", request.params.json()).put("renderer", identity)
                val temp = File(dir, "$OUT.tmp")
                temp.writeText(result.toString())
                if (request == tuning) check(temp.renameTo(File(dir, OUT)))
            }.onFailure { Log.w("MemoryOptics", "Could not write tuning response", it) }
        }
    }
}

// The cover and video share a mesh larger than the physical glass. Test
// against nearer scene geometry, but let only the opaque core write depth.
// Otherwise even the transparent scattering margin can occlude the scene.
internal fun ShaderGraphMaterial.configureOrbDepth() {
    setDepthTest(true)
    setDepthWrite(false)
}

internal fun ShaderGraphMaterial.hasOrbDepth() =
    valid && getBlendingMode() == BlendingMode.TRANSPARENT && getDepthTest() && !getDepthWrite()

/** The spherical graph and the projection graph never own the decoder simultaneously. */
internal class OrbGraph(private val video: VideoMaterial) {
    private var player: VideoPlayerComponent? = null
    private var bundle: AssetBundle? = null
    private var graph: ShaderGraphMaterial? = null
    private var lake: TextureResource? = null
    private var last: Optics? = null
    private var crop: Vector2? = null
    private var eyeAspect = Float.NaN

    private var cover: OrbPicture? = null
    private var weight = -1f
    private data class VideoDepth(val test: Boolean, val write: Boolean)
    private var previousDepth: VideoDepth? = null

    fun setPoster(picture: OrbPicture?) {
        if (picture != null && picture != cover) {
            graph?.setParameter("poster", picture.texture)
            cover = picture
            weight = -1f
        }
        fade(0f)
    }

    fun fade(progress: Float) {
        val pair = cover
        val value = if (pair == null) 1f else progress
        if (value == weight) return
        val packing = if (pair == null) -1f else if (pair.stereo) 1f else 0f
        graph?.setParameter("transition", Vector2(packing, value))
        weight = value
    }

    fun animate(value: Vector4) { graph?.setParameter("touch", value) }

    fun bind(p: Optics, aspect: Float, picture: OrbPicture? = null) {
        val asset = AssetBundle.load("asset://orb-glass.bundle").also { bundle = it }
        val shader = runCatching {
            ShaderGraphMaterial.loadFromAssetBundle(asset, "Scenes/Orb/Root/MemoryOrb")
        }.getOrElse { ShaderGraphMaterial.loadFromAssetBundle(asset, "Orb/Root/MemoryOrb") }
        graph = shader
        check(shader.valid)
        shader.configureOrbDepth()
        lake = OrbLake.bind(shader)
        update(p, aspect)
        setPoster(picture)
        // A live decoder can switch meshes without replacing VideoMaterial.
        // Capture its original state before attaching the spherical graph.
        previousDepth = VideoDepth(video.getDepthTest(), video.getDepthWrite())
        video.setDepthTest(true)
        video.setDepthWrite(false)
        check(video.attachShaderGraphMaterial(shader)) { "Attach failed" }
    }

    fun activate(component: VideoPlayerComponent) {
        player = component
        // Gaussian offsets are evaluated in each eye, before SBS/MV packing.
        component.setTextureSampleMode(VideoTextureSampleMode.RAW)
    }

    fun update(p: Optics, aspect: Float) {
        val shader = checkNotNull(graph)
        if (last == p && aspect == eyeAspect) return
        p.publishChanges(last) { key, value -> shader.setParameter(key, value) }
        if (eyeAspect != aspect) {
            val (u, v) = orbCrop(aspect)
            val fit = Vector2(u, v)
            if (crop != fit) shader.setParameter("fit", fit)
            crop = fit
            eyeAspect = aspect
        }
        last = p
    }

    fun verify(p: Optics): Boolean {
        val component = player ?: return false
        val active = component.getVideoMaterial() ?: return false
        val shader = active.getShaderGraphMaterial() ?: return false
        return active.getDepthTest() && !active.getDepthWrite() && shader.hasOrbDepth() && p == last &&
            component.getTextureSampleMode() == VideoTextureSampleMode.RAW &&
            shader.getParameter("knobs", Vector4::class.java) == p.knobs &&
            shader.getParameter("accent", Vector4::class.java) == p.accent &&
            shader.getParameter("fit", Vector2::class.java) == crop &&
            OrbLake.verified(shader, lake)
    }

    fun close() {
        runCatching { player?.setTextureSampleMode(VideoTextureSampleMode.NONE) }
        runCatching { video.detachShaderGraphMaterial() }
        previousDepth?.let { state ->
            previousDepth = null
            runCatching {
                if (video.valid) {
                    video.setDepthTest(state.test)
                    video.setDepthWrite(state.write)
                }
            }.onFailure { Log.w("MemoryOptics", "Unable to restore video depth after orb preview", it) }
        }
        runCatching { graph?.takeIf { it.valid }?.close() }
        OrbLake.release(graph)
        lake = null
        runCatching { bundle?.close() }
    }
}
