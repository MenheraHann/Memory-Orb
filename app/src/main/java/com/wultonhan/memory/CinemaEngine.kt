package com.wultonhan.memory

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import com.pico.spatial.core.math.Vector4
import kotlinx.coroutines.ensureActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.ecs.ChannelAudioComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.audio.AudioPlayerController
import com.pico.spatial.core.ecs.resource.AudioResource
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.CypressMediaPlayer
import com.pico.spatial.core.ecs.video.CypressMediaPlayerCallback
import com.pico.spatial.core.ecs.video.CypressMediaPlayerErrorCode
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CinemaState(
    val loading: Boolean = false,
    val ready: Boolean = false,
    val playing: Boolean = false,
    val completed: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
    val seekHint: String? = null,
    val muted: Boolean = false,
    val looping: Boolean = false,
    val speed: Float = 1f,
) {
    internal fun seekTarget(ms: Long) =
        if (ready && durationMs > 0L) ms.coerceIn(0L, durationMs - 1L) else null

    // Reopening a completed movie keeps the selection. close() resets it
    // before the lane can be reused for a different movie.
    internal fun preparing() = CinemaState(loading = true, muted = muted, looping = looping, speed = speed)
}

private fun videoMode(layout: String) = when (layout.uppercase()) {
    "SBS", "SIDE_BY_SIDE" -> VideoDimensionMode.SIDE_BY_SIDE
    "TOP_BOTTOM", "TOP_AND_DOWN" -> VideoDimensionMode.TOP_AND_DOWN
    "MULTIVIEW", "MULTIPLE_VIEW", "MV-HEVC" -> VideoDimensionMode.MULTIPLE_VIEW
    else -> VideoDimensionMode.MONO
}

// A packed frame describes BOTH eyes. MV-HEVC dimensions already describe one eye.
internal fun cinemaEyeAspect(layout: String, width: Int, height: Int): Float {
    if (width <= 0 || height <= 0) return 16f / 9f
    val packed = width.toFloat() / height
    return when (videoMode(layout)) {
        VideoDimensionMode.SIDE_BY_SIDE -> packed * .5f
        VideoDimensionMode.TOP_AND_DOWN -> packed * 2f
        else -> packed
    }
}

/** Extent of the centred square crop, in a single eye's normalised coordinates. */
internal fun orbCrop(aspect: Float): Pair<Float, Float> =
    minOf(1f, 1f / aspect) to minOf(1f, aspect)

// Only substitute the known private demo, never a similarly named user import.
// Both streams start at zero and share a timeline. The wall always opens the MOV.
internal fun MemoryItem.playbackAsset(preview: Boolean): MemoryItem {
    if (!preview || !builtin || isPhoto || layout != Layout.MULTIVIEW ||
        source != AppleShowcase.source("IMG_5888.mov")) return this
    return copy(source = AppleShowcase.source("IMG_5888-preview.mp4"), layout = Layout.SBS,
        width = 1024, height = 288, codec = "H.264")
}

// Only the calibrated, extremely quiet iPhone recording has a stereo
// replacement. Cabinet copies share its source. All other movies keep their
// own embedded mix, even if the display name or cabinet slot is identical.
internal fun wallStereoAsset(builtin: Boolean, path: String): String? =
    if (builtin && path == AppleShowcase.source("IMG_5888.mov"))
        "showcase/IMG_5888-wall.wav" else null

internal enum class FilmSound(val embedded: Float, val stereo: Float) {
    SILENT(0f, 0f), EMBEDDED(1f, 0f), STEREO(0f, 1f);

    companion object {
        fun route(preview: Boolean, muted: Boolean, hasStereo: Boolean) = when {
            preview || muted -> SILENT
            hasStereo -> STEREO
            else -> EMBEDDED
        }
    }
}

/** Each lane owns one decoder. A live preview can move to the wall in place. */
class CinemaEngine(context: Context) : Closeable {
    private val app = context.applicationContext
    val speedOptions = PlaybackRate.options
    var state by mutableStateOf(CinemaState())
        private set
    var aspect by mutableStateOf(16f / 9f)
        private set
    var spherical by mutableStateOf(false)
        private set
    var startedId by mutableStateOf<String?>(null)
        private set

    internal var usingGraph by mutableStateOf(false)
        private set

    private var optics = OrbLab.tuning.params

    internal fun applyOptics(params: Optics) {
        optics = params
        current?.applyOptics(params)
    }

    internal var wallFiltered by mutableStateOf(false)
        private set
    internal var gain = 1f
        private set
    internal val decoderId get() = current?.number
    internal val sampling get() = current?.positionClock?.isActive == true
    internal val nativePosition get() = runCatching {
        current?.player?.takeIf { state.ready }?.getCurrentPosition()?.takeIf { it >= 0 }
    }.getOrNull() ?: state.positionMs
    internal val nativeSpeed get() = runCatching {
        current?.player?.takeIf { state.ready }?.getPlaybackSpeed()
    }.getOrNull()

    internal fun mix(level: Float) {
        require(level in 0f..1f)
        if (gain == level) return
        gain = level
        if (state.ready) current?.guard { applyVolume() }
    }

    internal fun verifiedWall(p: Optics) = !spherical && wallFiltered && current?.wall?.verified(p) == true
    internal val wallVideo get() = current?.wall
    internal fun verifiedWallAudio(playing: Boolean = true) = !previewing && state.ready &&
        state.playing == playing && current?.verifiedAudio() == true

    internal fun animate(id: String, touch: Vector4) {
        if (previewing && source?.id == id) {
            current?.graph?.animate(touch)
            current?.wall?.animate(touch)
        }
    }

    internal fun verified(id: String, p: Optics): Boolean =
        current?.input?.id == id && state.ready && usingGraph && spherical && runCatching {
            (current?.graph?.verify(p) == true || current?.wall?.verified(p) == true) &&
                OrbGeometry.hasRadius(current?.video?.getMesh(), OrbGeometry.COVERAGE_RADIUS)
        }.onFailure { android.util.Log.e("MemoryOptics", "Readback failed", it) }.getOrDefault(false)

    private data class Source(
        val screen: Entity,
        val id: String,
        val original: String,
        val originalLayout: Layout,
        val contentHash: String?,
        val path: String,
        val stereoAsset: String?,
        val layout: String,
        val width: Int,
        val height: Int,
        val poster: () -> OrbPicture?,
    )

    private var source: Source? = null
    private var current: Session? = null
    private var visible = false
    private var previewing = false
    private var parked = false
    private var awaitingScreen = false

    // Hold the chosen frame while the orb seats and the projector lights up.
    // The film clock starts when the fixed-size screen begins to fade in.
    internal fun awaitScreen(wait: Boolean) {
        if (awaitingScreen == wait) return
        awaitingScreen = wait
        if (!wait) current?.guard { startIfReady() }
    }

    internal val activeAsset get() = source?.path
    internal fun present(screen: Entity, c: AlbumController, item: MemoryItem, preview: Boolean,
                         standby: Boolean = false, fallbackPoster: () -> OrbPicture? = { null }) {
        // Hand off the parked decoder only for identical demo media.
        if (preview && previewing && (standby || parked) && item.builtin && !item.isPhoto) {
            val cached = source
            if (cached != null && cached.id != item.id && cached.original == item.source &&
                cached.screen === screen && cached.originalLayout == item.layout && current != null) {
                val copy = cached.copy(id = item.id, poster = { c.path.poster?.invoke(item.id) ?: fallbackPoster() })
                current?.input = copy
                source = copy
            }
        }
        val previous = source
        val sameClip = previous?.id == item.id && previous.original == item.source
        val sameInput = sameClip && previous?.originalLayout == item.layout &&
            previous.contentHash == item.contentHash && !item.isPhoto
        require(!standby || preview)
        if (sameInput && previewing == preview) {
            if (parked == standby) return
            parked = standby
            if (standby) restartFromHead()
            else {
                current?.guard { resetPreview() }
                play()
            }
            return
        }
        // A returned or preloaded lane is silent and paused. Only a running
        // preview of this exact movie can supply a position for the wall.
        // Sample the decoder once, before seating, not the throttled UI clock.
        val resumeAt = if (sameInput && previewing && !parked && !preview &&
            state.ready && state.playing && !state.completed) {
            val duration = state.durationMs.takeIf { it > 0L } ?: item.durationMs
            nativePosition.takeIf { HandPlayback.shouldResume(it, duration) } ?: 0L
        } else 0L
        parked = standby
        val media = item.playbackAsset(preview)
        val path = media.source
        val uri = if (path.startsWith('/')) Uri.fromFile(File(path)).toString() else path
        fun input() = Source(screen, item.id, item.source, item.layout, item.contentHash, uri, wallStereoAsset(item.builtin, uri),
            media.layout.name, media.width, media.height, { c.path.poster?.invoke(item.id) ?: fallbackPoster() })
        if (sameInput && previous?.path == uri) {
            // A lifted film shares its decoder with the hand preview. The
            // preview's separate spatial audio always runs at normal speed.
            if (preview && state.speed != 1f) {
                state = state.copy(speed = 1f, seekHint = null)
                if (state.playing) current?.guard { applySpeed() }
            }
            previewing = preview
            if (!preview || standby) {
                preparePlayback(keepFrame = resumeAt > 0L)
            } else {
                current?.guard {
                    if (state.ready) {
                        pauseStereo()
                        applyVolume()
                        player?.setLoop(true)
                    }
                    if (current === this) updateMesh()
                }
                play()
            }
            return
        }

        // The calibrated proxy and its original MOV share a timeline, but
        // need different decoders. Lifting always keeps the current position.
        val startAt = if (sameInput && preview && !standby && !state.completed) nativePosition else resumeAt
        close()
        previewing = preview
        if (item.isPhoto) return
        source = input()
        start(true, startAt)
    }

    internal fun restartFromHead() = preparePlayback(keepFrame = false)

    private fun preparePlayback(keepFrame: Boolean) {
        pause()
        val session = current
        if (session == null || state.completed || (session.startMs != 0L && !state.ready)) {
            start(true, 0L)
            return
        }
        session.guard {
            if (!keepFrame) resetPreview()
            updateMesh()
            if (keepFrame) {
                // Keep the decoded frame on both surfaces. A seek here can
                // jump to a nearby keyframe or flash the cover while seating.
                wall?.animate(Vector4(0f, 0f, 1f, 0f))
                if (startedId == input.id) wall?.fade(1f)
            }
            playRequested = !parked
            if (!state.ready) return@guard
            player?.setLoop(previewing || state.looping)
            applyVolume()
            if (current !== this) return@guard
            if (!keepFrame && (hasStarted || startMs > 0L)) rewind() else startIfReady()
        }
    }

    internal fun visibility(active: Boolean) {
        visible = active
        if (!active) {
            val resume = current?.playRequested == true || state.playing
            pause()
            if (resume && !parked) current?.playRequested = true
        } else if (state.ready && current?.playRequested == true && !state.playing) play()
    }

    private fun start(autoPlay: Boolean, startMs: Long) {
        val input = source ?: return
        release()
        aspect = cinemaEyeAspect(input.layout, input.width, input.height)
        state = state.preparing()
        val session = Session(input, autoPlay && !parked, if (parked && input.path.startsWith("asset:")) 0L else startMs)
        current = session
        session.open()
    }

    fun retry() = start(true, 0L)

    fun play() {
        if (state.completed || state.error != null) retry()
        else current?.guard { playRequested = true; startIfReady() }
    }

    fun pause() {
        current?.guard {
            playRequested = false
            pauseStereo()
            if (state.ready && state.playing) {
                val p = requireNotNull(player)
                if (!p.pause() && p.isPlaying()) {
                    fail("未能暂停放映，请重新打开视频")
                } else {
                    stopSampling()
                    updatePosition()
                }
            }
        }
    }

    fun toggle() = if (state.playing) pause() else play()

    fun seekTo(ms: Long) {
        val target = state.seekTarget(ms) ?: return
        if (state.completed) {
            start(false, target)
        } else current?.guard {
            if (runCatching { player?.seekTo(target) == true }.getOrDefault(false)) {
                state = state.copy(positionMs = target, seekHint = null)
                // Don't keep playing the external recording at the old time.
                pauseStereo()
            } else state = state.copy(seekHint = "这段视频暂时无法跳转")
        }
    }

    fun setSpeed(speed: Float) {
        if (!state.ready || previewing || speed !in speedOptions || speed == state.speed) return
        current?.guard {
            state = state.copy(speed = speed, seekHint = null)
            // A paused or completed player must not start on a speed tap.
            if (state.playing) {
                applySpeed()
                updatePosition()
            }
        }
    }

    fun clearHint() { state = state.copy(seekHint = null) }

    fun setMuted(muted: Boolean) {
        state = state.copy(muted = muted)
        if (state.ready) current?.guard { applyVolume() }
    }

    fun setLooping(looping: Boolean) {
        state = state.copy(looping = looping)
        if (state.ready) current?.guard { player?.setLoop(previewing || looping) }
    }

    private fun release() {
        // Invalidate the generation before calling the native player; stop can send callbacks.
        val old = current
        current = null
        startedId = null
        spherical = false
        usingGraph = false
        wallFiltered = false
        old?.dispose()
    }

    override fun close() {
        source = null
        release()
        state = CinemaState(muted = state.muted, looping = state.looping)
    }

    /** A separate callback and coroutine scope prevent old clips from starting over a new clip. */
    private inner class Session(
        var input: Source,
        var playRequested: Boolean,
        val startMs: Long,
    ) : CypressMediaPlayerCallback {
        val number = SystemClock.elapsedRealtimeNanos()
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var player: CypressMediaPlayer? = null
        private var fallbackPanel: MeshResource? = null
        private var stagedFilm: WallGraph? = null
        var video: VideoPlayerComponent? = null
        var material: VideoMaterial? = null
        var hasStarted = false
        var positionClock: Job? = null
            private set
        var graph: OrbGraph? = null
        var wall: WallVideo? = null
        private var recording: AudioResource? = null
        private var stereo: AudioPlayerController? = null
        private var stereoStarted = false
        private val videoRate = PlaybackRate()
        private val clockCheck = PlaybackClockCheck()
        private val stereoRate = PlaybackRate()
        private var firstTick = -1L
        private var fadeAt = 0L
        private var blended = false
        private var rewindTimeout: Job? = null
        private val rewinding get() = rewindTimeout != null

        fun resetPreview() {
            startedId = null
            firstTick = -1L
            blended = false
            graph?.animate(Vector4(0f, 0f, 1f, 0f))
            graph?.setPoster(input.poster())
            wall?.apply {
                animate(Vector4(0f, 0f, 1f, 0f))
                setPoster(input.poster())
                fade(0f)
            }
        }

        fun applyOptics(params: Optics) {
            runCatching {
                graph?.update(params, aspect)
                wall?.update(params, aspect)
            }
                .onFailure { android.util.Log.e("MemoryOptics", "Parameter update failed", it) }
        }

        private fun attachGraph() {
            val binding = OrbGraph(checkNotNull(material))
            try {
                binding.bind(optics, aspect, input.poster())
                graph = binding
            } catch (e: Exception) {
                android.util.Log.e("MemoryOptics", "Cannot bind MemoryOrb, keeping original image", e)
                binding.close()
            }
        }

        private fun bindOptics(component: VideoPlayerComponent) {
            if (!previewing || !spherical) {
                graph?.close()
                graph = null
                usingGraph = false
                return
            }
            val binding = graph ?: return
            try {
                binding.update(optics, aspect)
                binding.activate(component)
                usingGraph = true
            } catch (e: Exception) {
                android.util.Log.e("MemoryOptics", "Cannot activate MemoryOrb", e)
                binding.close()
                graph = null
                usingGraph = false
            }
        }

        private fun activatePreview(component: VideoPlayerComponent) {
            bindOptics(component)
            // If both graphs failed, keep the original high-density sphere.
            // Only the analytic shader can reconstruct a smooth outline.
            if (graph == null) component.setMesh(OrbGeometry.fallbackSurface())
        }

        // The native bundle loader can stall for seconds on a cold shader.
        // Prepare the resource away from the UI. All entity changes, uniforms
        // and transfer of ownership to the live decoder stay on the main thread.
        private suspend fun prepareFilm() {
            val prepared = try {
                WallGraph("Video")
            } catch (e: Exception) {
                android.util.Log.w("MemoryOptics", "Will retry shader at projection", e)
                return
            }
            withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                if (current === this@Session && wall == null && stagedFilm == null) {
                    stagedFilm = prepared
                } else prepared.close()
            }
        }

        fun open() {
            jobs.launch {
                delay(15_000)
                if (current === this@Session && state.loading) fail("视频准备超时，请检查原片或重试")
            }
            // Keep the descriptor within use{} even when the UI is disposed during provider I/O.
            val preload = input.path.takeIf { parked && it.startsWith("asset:///") }
                ?.removePrefix("asset:///")
            val prefetchBytes = if (parked) 1024 * 1024 else 256 * 1024
            jobs.launch(Dispatchers.IO) {
                var pending: AudioResource? = null
                try {
                    prepareFilm()
                    // Warm the compressed demo through the OS page cache. Keep the decoder
                    // prepared and paused, without retaining full-resolution frame buffers.
                    if (preload != null) app.assets.open(preload).use { stream ->
                        val chunk = ByteArray(65536)
                        var total = 0
                        while (total < 2 * 1024 * 1024) {
                            ensureActive()
                            val bytes = stream.read(chunk)
                            if (bytes <= 0) break
                            total += bytes
                        }
                        android.util.Log.i("MemoryOptics", "Preloaded preview bytes=$total")
                    }
                    input.stereoAsset?.let { file ->
                        try {
                            pending = AudioResource.load("wall-5888", "asset://$file", LoadType.FROM_ASSETS)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            android.util.Log.w("MemoryAudio", "Stereo asset unavailable, using original audio")
                        }
                    }
                    openMemoryAsset(app, input.path).use { descriptor ->
                        // Read only the selected clip's header and initial compressed
                        // packets. pread respects provider slices and leaves the
                        // decoder's file position unchanged. Some providers decline it.
                        if (preload == null) {
                            val size = minOf(prefetchBytes.toLong(), descriptor.length).toInt()
                            if (size > 0) runCatching {
                                Os.pread(descriptor.fileDescriptor, ByteArray(size), 0, size, descriptor.startOffset)
                            }
                        }
                        withContext(Dispatchers.Main) {
                            guard {
                                recording = pending
                                pending = null
                                bind(descriptor)
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    post { fail("无法读取原片，请重新选择文件") }
                } finally {
                    runCatching { pending?.close() }
                }
            }
        }

        fun bind(descriptor: AssetFileDescriptor) {
            val screen = input.screen
            check(screen.valid)
            val p = CypressMediaPlayer().also { player = it }
            check(p.valid)
            p.registerCypressMediaPlayerCallback(this)
            if (!p.setDataSource(descriptor)) return fail("无法打开视频，请检查文件或重新关联")
            val mode = videoMode(input.layout)
            val initialMesh = if (previewing) OrbGeometry.surface() else WallOptics.mesh()
            val texture = VideoMaterial(BlendingMode.TRANSPARENT, mode, MaterialCullingMode.BACK)
                .also { material = it }
            check(initialMesh.valid && texture.valid)
            val component = VideoPlayerComponent(p, initialMesh, texture)
            spherical = previewing
            video = component
            screen.components.set(component)
            recording?.let { clip ->
                runCatching {
                    check(clip.valid)
                    screen.components.set(ChannelAudioComponent(1f))
                    stereo = screen.prepareAudio(clip)
                    check(stereo?.valid == true)
                }.onFailure { closeStereo() }
            }
            component.setDisplayMode(if (mode == VideoDimensionMode.MONO) DisplayMode.MONO else DisplayMode.STEREO)
            updateMesh()
            if (!p.prepareAsync()) fail("播放器无法准备视频，请检查编码或切换播放模式")
        }

        fun updateMesh() {
            val component = video ?: return
            // Both 2D and stereo use a native video texture in the hand and
            // on the dock. Reuse its material and eye mode across mesh changes.
            if (previewing && graph != null) {
                if (!spherical) {
                    component.setMesh(OrbGeometry.surface())
                    spherical = true
                }
                activatePreview(component)
                return
            }
            if (!previewing) bindOptics(component)
            if (spherical != previewing) {
                component.setMesh(if (previewing) OrbGeometry.surface() else WallOptics.mesh())
                spherical = previewing
            }
            if (wall != null) {
                if (previewing) wall?.project(null)
                wall?.update(optics, aspect)
                usingGraph = previewing
                wallFiltered = !previewing
                return
            }
            val binding = WallVideo(checkNotNull(material))
            try {
                val prepared = stagedFilm
                stagedFilm = null
                binding.bind(component, optics, aspect, prepared)
                binding.setPoster(input.poster())
                binding.fade(0f)
                wall = binding
                usingGraph = previewing
                wallFiltered = !previewing
            } catch (e: Exception) {
                binding.close()
                if (previewing) {
                    android.util.Log.w("MemoryOptics", "Using separate preview material", e)
                    attachGraph()
                    activatePreview(component)
                    return
                }
                android.util.Log.e("MemoryOptics", "Using plain film surface", e)
                val panel = fallbackPanel?.takeIf { it.valid }
                    ?: MeshResource.createVideoPanel(1f, 1f, FILM_CORNER).also { fallbackPanel = it }
                component.setMesh(panel)
            }
        }

        private fun sizeFromDecoder(width: Int, height: Int) {
            // Imported metadata accounts for display rotation. Prefer it over the coded raster.
            if (input.width > 0 && input.height > 0 || width <= 0 || height <= 0) return
            val corrected = cinemaEyeAspect(input.layout, width, height)
            if (aspect == corrected) return
            aspect = corrected
            updateMesh()
        }

        fun applySpeed() {
            clockCheck.reset()
            val p = requireNotNull(player)
            if (!videoRate.apply(state.speed, p::setPlaybackSpeed, p::getPlaybackSpeed)) {
                state = state.copy(speed = videoRate.applied, seekHint = "这段视频暂不支持该倍速")
            }
        }

        fun applyVolume() {
            val mode = FilmSound.route(previewing, state.muted, stereo != null)
            // Mute the embedded track before opening the calibrated channel.
            // Never play both, even if the native decoder rejects a mute.
            val p = requireNotNull(player)
            val embedded = mode.embedded * gain
            if (!p.setVolume(embedded) && p.getVolume() != embedded) {
                if (mode == FilmSound.STEREO) return fallbackAudio()
                return fail(if (mode == FilmSound.SILENT) "无法静音，放映已停止" else "无法恢复放映声音")
            }
            val channel = stereo ?: return
            if (!runCatching { channel.setVolume(mode.stereo * gain) }.getOrDefault(false)) fallbackAudio()
        }

        // The video clock is authoritative across a pickup, resume, seek or
        // loop. A brief pause never hands sound back to the embedded player.
        private fun syncStereo(position: Long) {
            val channel = stereo ?: return
            if (previewing || !visible || !playRequested || !state.playing) return
            runCatching {
                val duration = channel.getDuration()
                if (duration > 0 && position >= duration - 50L) return
                val start = !channel.isPlaying()
                if (start) {
                    check((stereoStarted && channel.resume()) || channel.play())
                    stereoStarted = true
                }
                if (start || stereoRate.applied != state.speed) {
                    // If the external track cannot follow the movie, use the
                    // decoder's own synchronized track via fallbackAudio().
                    check(stereoRate.apply(state.speed, channel::setPlaybackSpeed, channel::getPlaybackSpeed))
                }
                if (abs(channel.getCurrentPosition() - position) > (if (start) 25L else 120L)) {
                    check(channel.seekTo(position))
                }
            }.onFailure { fallbackAudio() }
        }

        fun pauseStereo() {
            clockCheck.reset()
            val channel = stereo ?: return
            runCatching {
                if (channel.isPlaying()) check(channel.pause())
            }.onFailure { fallbackAudio() }
        }

        private fun fallbackAudio() {
            closeStereo()
            android.util.Log.w("MemoryAudio", "Stereo channel unavailable, using original audio")
            applyVolume()
        }

        private fun closeStereo() {
            val clip = recording ?: return
            recording = null
            stereo?.let { channel ->
                runCatching { channel.stop() }
                runCatching { channel.close() }
            }
            stereo = null
            runCatching {
                if (input.screen.valid) input.screen.components.remove(ChannelAudioComponent::class.java)
            }
            runCatching { clip.close() }
        }

        fun verifiedAudio(): Boolean = runCatching {
            val decoder = checkNotNull(player)
            val mode = FilmSound.route(previewing, state.muted, input.stereoAsset != null)
            check(decoder.isPlaying() == state.playing && decoder.getVolume() == mode.embedded * gain)
            if (input.stereoAsset == null) return@runCatching stereo == null
            val channel = checkNotNull(stereo)
            val position = channel.getCurrentPosition()
            channel.valid && channel.entity?.id == input.screen.id && channel.isPlaying() == state.playing &&
                channel.getVolume() == mode.stereo * gain && position > 0L &&
                abs(position - decoder.getCurrentPosition()) < 180L
        }.getOrDefault(false)

        // seekTo is asynchronous. Keep the preview silent and the poster
        // visible until the native player has actually returned to the head.
        fun rewind() {
            // Rapid re-grabs can request the same seek before its callback.
            // Keep a single outstanding seek and retire its watchdog on success.
            if (rewinding) return
            val p = checkNotNull(player)
            rewindTimeout = jobs.launch {
                delay(1200L)
                if (current === this@Session && rewinding) start(true, 0L)
            }
            if (!p.seekTo(0L)) return start(true, 0L)
            state = state.copy(positionMs = 0L, completed = false, seekHint = null)
        }

        fun startIfReady() {
            if (rewinding || awaitingScreen || parked || !visible || !playRequested || state.playing || !state.ready) return
            val p = requireNotNull(player)
            val started = if (hasStarted) p.resume() || p.play() else p.play()
            if (!started) return fail("视频未能开始播放，请重试")
            hasStarted = true
            applySpeed()
            startSampling()
        }

        // Both the synchronous play request and its native callback can
        // report the start. Keep one ticker only while the movie is running.
        // A paused or prewarmed decoder no longer wakes the UI every 90 ms.
        private fun startSampling() {
            state = state.copy(playing = true, completed = false)
            if (positionClock?.isActive == true) return
            positionClock = jobs.launch {
                while (current === this@Session && state.playing && !state.completed) {
                    delay(if (!blended) 25L else 180L)
                    if (state.playing) guard { updatePosition() }
                }
            }
        }

        fun stopSampling(atEnd: Boolean = false) {
            positionClock?.cancel()
            positionClock = null
            state = if (atEnd) state.copy(playing = false, completed = true, positionMs = state.durationMs)
                else state.copy(playing = false)
        }

        fun updatePosition() {
            val p = player ?: return
            if (rewinding || !state.ready || state.completed) return
            val duration = state.durationMs.takeIf { it > 0 } ?: p.getDuration().coerceAtLeast(0L)
            val pos = p.getCurrentPosition().takeIf { it >= 0 } ?: state.positionMs
            if (state.playing && state.speed != 1f &&
                clockCheck.ignored(SystemClock.uptimeMillis(),pos,state.speed)) {
                state = state.copy(speed=1f, seekHint="这段视频仅支持原速播放")
                applySpeed()
            }
            if (stereo != null && p.isPlaying()) syncStereo(pos)
            if (current !== this) return
            if (!parked && state.playing && !blended && p.isPlaying()) {
                if (firstTick < 0L || pos < firstTick) firstTick = pos
                val now = SystemClock.uptimeMillis()
                // A start callback may precede the first texture. Keep the
                // previous picture until the playback clock advances.
                if (startedId == null && pos - firstTick >= (if (previewing) 85L else 65L)) {
                    if (previewing) graph?.setPoster(input.poster())
                    wall?.setPoster(input.poster())
                    startedId = input.id
                    fadeAt = now
                }
                if (startedId == input.id) {
                    val weight = if (previewing) ((now - fadeAt) / 150f).coerceIn(0f, 1f) else 1f
                    graph?.fade(weight)
                    wall?.fade(weight)
                    blended = weight >= 1f
                }
            }
            state = state.copy(positionMs = if (duration > 0) minOf(pos, duration) else pos, durationMs = duration)
        }

        fun guard(block: Session.() -> Unit) {
            if (current !== this) return
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                fail("无法读取视频，请重新选择文件")
            } catch (e: Exception) {
                android.util.Log.w("MemoryOptics", "Video session interrupted", e)
                fail("放映中断，请重试或切换为平面播放")
            }
        }

        private fun post(block: Session.() -> Unit) {
            jobs.launch { guard(block) }
        }

        override fun onPrepared() = post {
            if (state.ready) return@post
            val p = requireNotNull(player)
            sizeFromDecoder(p.getVideoWidth(), p.getVideoHeight())
            val duration = p.getDuration().coerceAtLeast(0L)
            p.setLoop(previewing || state.looping)
            applyVolume()
            if (current !== this) return@post
            val seek = if (startMs in 1L until duration && p.seekTo(startMs)) startMs else 0L
            state = state.copy(loading = false, ready = true, durationMs = duration, positionMs = seek,
                seekHint = if (startMs > 0 && seek == 0L) "无法续播，已回到片头" else null)
            startIfReady()
        }

        override fun onVideoSizeChanged(width: Int, height: Int) = post { sizeFromDecoder(width, height) }
        override fun onSeekToCompleted() = post {
            if (rewinding) {
                rewindTimeout?.cancel()
                rewindTimeout = null
                if (requireNotNull(player).getCurrentPosition() > 120L) return@post start(true, 0L)
                startIfReady()
            } else if (state.playing && state.speed != 1f) applySpeed()
            updatePosition()
        }
        override fun onStarted() = post {
            if (rewinding || awaitingScreen || !playRequested || !visible) {
                if (player?.isPlaying() == true && player?.pause() != true) fail("播放已中止")
            } else {
                startSampling()
                if (stereo != null) updatePosition()
            }
        }

        override fun onPaused() = post {
            if (player?.isPlaying() != true) {
                pauseStereo()
                stopSampling()
                updatePosition()
            }
        }

        override fun onStopped() = post {
            pauseStereo()
            stopSampling()
        }

        override fun onCompleted() = post {
            if (rewinding || awaitingScreen) return@post
            if ((previewing || state.looping) && playRequested && visible) {
                if (player?.isPlaying() != true) start(true, 0L)
                else state = state.copy(positionMs = 0L)
            } else {
                playRequested = false
                pauseStereo()
                stopSampling(atEnd = true)
            }
        }

        override fun onError(error: CypressMediaPlayerErrorCode) = post {
            val reason = when (error) {
                CypressMediaPlayerErrorCode.ERROR_IO -> "无法读取原片，请重新关联文件"
                CypressMediaPlayerErrorCode.ERROR_NO_MEMORY -> "内存不足，请关闭其他内容后重试"
                CypressMediaPlayerErrorCode.ERROR_AUDIO -> "无法播放此音轨，请尝试其他视频"
                CypressMediaPlayerErrorCode.ERROR_DECODER, CypressMediaPlayerErrorCode.ERROR_VIDEO ->
                    "视频解码失败，请尝试平面模式或其他片源"
                else -> "此文件暂时无法播放，请重试或更换片源"
            }
            fail(reason)
        }

        fun fail(reason: String) {
            if (current !== this) return
            release()
            state = CinemaState(error = reason, muted = state.muted, looping = state.looping, speed = state.speed)
        }

        fun dispose() {
            jobs.cancel()
            closeStereo()
            val p = player
            wall?.close()
            wall = null
            stagedFilm?.close()
            stagedFilm = null
            graph?.close()
            graph = null
            runCatching { p?.unregisterCypressMediaPlayerCallback() }
            runCatching { if (p?.valid == true && state.ready) p.stop() }
            runCatching {
                if (input.screen.valid) input.screen.components.remove(VideoPlayerComponent::class.java)
            }
            runCatching { if (fallbackPanel?.valid == true) fallbackPanel?.close() }
            runCatching { if (material?.valid == true) material?.close() }
            runCatching { p?.close() }
            player = null
        }
    }
}

/** Pose changes and the handoff to the screen must not participate in source identity. */
@Composable
internal fun BindProjection(
    engine: CinemaEngine,
    screen: Entity,
    c: AlbumController,
    item: MemoryItem,
    preview: Boolean,
    standby: Boolean = false,
    optics: Optics = OrbLab.tuning.params,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(engine, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> engine.visibility(true)
                Lifecycle.Event.ON_PAUSE -> engine.visibility(false)
                Lifecycle.Event.ON_DESTROY -> engine.close()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            engine.close()
        }
    }
    SideEffect {
        engine.present(screen, c, item, preview, standby)
        engine.applyOptics(optics)
    }
}
