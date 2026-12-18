package com.wultonhan.memory

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import kotlinx.coroutines.*

internal const val SCREEN_WIDTH = 3.2f
internal const val SCREEN_HEIGHT = 1.8f
internal const val FILM_CORNER = .065f
private const val SCREEN_Z = ProjectionOptics.SCREEN_Z_MM / 1000f

internal data class CinemaReadback(
    val wallId: String?, val wallPositionMs: Long, val wallPlaying: Boolean, val wallGain: Float,
    val handId: String?, val handPositionMs: Long, val handPlaying: Boolean,
    val wallCount: Int, val poster: Boolean, val muted: Boolean, val wallAudioOk: Boolean,
    val wallDecoder: Long?, val handDecoder: Long?,
    val wallDurationMs: Long, val wallCompleted: Boolean,
    val warmDecoder: Long?, val handShader: Int?, val wallShader: Int?,
    val handCoverBound: Boolean, val wallCoverBound: Boolean,
    val samplingCount: Int,
)

private val MemoryItem.monoVideo get() = !isPhoto && (layout == Layout.MONO || layout == Layout.UNKNOWN)

internal object CinemaMix {
    // Exactly one idle lane may warm. All other videos start preparing on pickup.
    fun standby(items: List<MemoryItem>): MemoryItem? = items.asSequence()
        .filter { it.monoVideo && !it.missing && !it.builtin }
        .maxByOrNull { it.addedMs.takeIf { time -> time > 0 } ?: it.dateMs }
        ?: items.firstOrNull { !it.isPhoto && !it.missing && it.builtin }

    fun gain(wall: String?, hand: String?, pending: Boolean): Float = when {
        wall == null || wall == hand -> 0f
        hand != null || pending -> .25f
        else -> 1f
    }

    fun <T> visible(previous: T?, requested: T?, ready: Boolean, reveal: Float = 1f): T? = when {
        requested == null || ready -> requested
        // Once a new light cue has hidden the outgoing frame, retire it.
        // It must never reappear in the new cone if a cold poster is late.
        reveal == 0f && requested !== previous -> null
        else -> previous
    }
}

private fun pivot() = Entity().apply { components.set(TransformComponent()) }

@Composable
fun CinemaWindow(c: AlbumController, eyeHeight: Float, labItem: MemoryItem? = null) {
    if (labItem != null) {
        CinemaLab(c, labItem, eyeHeight)
        return
    }
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val deck = remember(c) { CinemaDeck(context, c, scope) }
    val hand = c.preview
    val wall = c.playing?.takeUnless { it.id == hand?.id }
    val standby = remember(c.items) { CinemaMix.standby(c.items) }
    val warm = standby.takeIf { hand == null && wall?.isPhoto != false }
    val request = CinemaRequest(wall, hand, warm, eyeHeight, c.reveal, c.path.hasPose,
        wall?.let { c.orbOptics(it.id) }, (hand ?: warm)?.let { c.orbOptics(it.id) })
    DisposableEffect(deck, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> deck.visibility(true)
                Lifecycle.Event.ON_PAUSE -> deck.visibility(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        deck.connect()
        onDispose {
            lifecycle.removeObserver(observer)
            deck.close()
        }
    }
    LaunchedEffect(deck) {
        // Changes to a decoder's clock alone require no ECS transform writes.
        snapshotFlow { deck.status() }.collect { deck.render() }
    }
    SpatialView(initial = { content, _ -> deck.mount(content) }, update = { _, _ -> })
    SideEffect { deck.submit(request) }
}

internal data class CinemaRequest(
    val wall: MemoryItem?, val hand: MemoryItem?, val warm: MemoryItem?,
    val eyeHeight: Float, val reveal: Float, val hasPose: Boolean,
    val wallOptics: Optics?, val handOptics: Optics?,
) {
    val center get() = Vector3(0f, eyeHeight + ProjectionOptics.SCREEN_Y_MM / 1000f, SCREEN_Z)
}

private enum class Role { WARM, HAND, WALL }
internal data class PlayerStatus(
    val started: String?, val spherical: Boolean, val ready: Boolean, val playing: Boolean,
    val usingGraph: Boolean, val filtered: Boolean, val aspect: Float, val muted: Boolean,
)

/** Keep the same decoder and texture on pickup and placement. The hand's
 * current frame or the opening frame waits behind the light cue. */
private class CinemaLane(
    private val app: Context, private val c: AlbumController,
    private val scope: CoroutineScope, private val redraw: () -> Unit,
) {
    val engine = CinemaEngine(app)
    val screen = pivot().apply { enabled = false }
    val origin = pivot().apply { addChild(screen) }
    val photo = pivot().apply { enabled = false }
    private val plane = WallPhoto(photo)
    private var handTransform: TransformComponent? = null
    private var handScale = Float.NaN
    private var handVisible: Boolean? = null
    private var wallCenter: Vector3? = null
    private var wallTarget: Entity? = null
    private var wallWidth = 0f
    private var wallHeight = 0f
    private var wallMargin = 0f
    private var coverJob: Job? = null
    private var fullJob: Job? = null
    private var retirement: Job? = null
    private var bitmap: Bitmap? = null
    private var packed = false
    private var role: Role? = null
    private var optics = Optics()
    var item: MemoryItem? = null
        private set
    val id get() = item?.id
    val videoReady get() = id != null && engine.startedId == id && !engine.spherical
    val available get() = videoReady || bitmap != null
    val wallCount get() = (if (photo.selfEnabled) 1 else 0) +
        (if (screen.selfEnabled && !engine.spherical) 1 else 0)

    fun status() = PlayerStatus(engine.startedId, engine.spherical, engine.state.ready,
        engine.state.playing, engine.usingGraph, engine.wallFiltered, engine.aspect, engine.state.muted)

    fun matches(next: MemoryItem) = id == next.id && item?.source == next.source &&
        item?.layout == next.layout && item?.contentHash == next.contentHash

    fun select(next: MemoryItem, mode: Role, params: Optics, waitForScreen: Boolean = false) {
        val changed = !matches(next)
        // A different standby clip is never urgent during the return flight.
        if (mode == Role.WARM && changed && item != null) {
            idle()
            return
        }
        if (waitForScreen) engine.awaitScreen(true)
        if (retirement != null) {
            retirement?.cancel()
            retirement = null
            if (!changed && mode == role && !next.isPhoto && mode != Role.WARM) engine.restartFromHead()
        }
        if (changed || mode != role) {
            hide()
            engine.mix(0f)
            if (changed) {
                clearImage()
                item = next
            }
            role = mode
            if (next.isPhoto) engine.close()
            else engine.present(screen, c, next, mode != Role.WALL, standby = mode == Role.WARM,
                fallbackPoster = plane::poster)
            if ((mode != Role.WARM || !next.builtin) && coverJob == null) loadCover(next)
            if (next.isPhoto && !next.animated && mode == Role.WALL && fullJob == null) loadFull(next)
        }
        if (!waitForScreen) engine.awaitScreen(false)
        if (optics != params || changed) {
            optics = params
            engine.applyOptics(params)
            bitmap?.let { plane.replace(it, packed, params, item, c.path.photos) }
        }
    }

    private fun install(image: Bitmap, stereo: Boolean, prepared: TextureResource? = null): Boolean {
        return runCatching { plane.replace(image, stereo, optics, item, c.path.photos, prepared) }.onSuccess {
            bitmap = image
            packed = stereo
            if (item?.isPhoto == false) engine.wallVideo?.setPoster(plane.poster())
        }.onFailure { Log.w("MemoryOptics", "Projection poster unavailable", it) }.isSuccess
    }

    // Stage the small stereo poster while the fingers are still closed.
    // It bridges proxy -> MOV and the much slower full-size photo decode.
    private fun loadCover(next: MemoryItem) {
        coverJob = scope.launch {
            val pair = loadOrbStereo(app, next)
            val image = pair ?: withContext(Dispatchers.IO) { runCatching { c.poster(next) }.getOrNull() }
            ensureActive()
            if (image != null && bitmap == null && matches(next) && install(image, pair != null)) redraw()
        }
    }

    private fun loadFull(next: MemoryItem) {
        fullJob = scope.launch {
            val image = withContext(Dispatchers.IO) {
                runCatching { if (next.spatialPhoto) StereoPhotos.decode(app, next) else c.photo(next) }.getOrNull()
            }
            ensureActive()
            if (image == null || !matches(next)) return@launch
            // The full-size photo is private to this lane. Upload it with
            // the same off-Stage API as animated frames without touching the
            // shared poster cache. Keep the live poster until the swap.
            val accepted = try {
                uploadPhoto({
                    TextureResource.create(image, TextureCreateOption().apply {
                        mipmapMode = TextureMipmapMode.GENERATE_ALL
                    })
                }) { texture ->
                    matches(next) && texture.valid && install(image, next.spatialPhoto, texture)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Log.w("MemoryOptics", "Retrying full photo on Stage", e)
                false
            }
            ensureActive()
            if (accepted || (matches(next) && install(image, next.spatialPhoto))) redraw()
        }
    }

    private var fallbackOpacity = 1f
    private var backed: Boolean? = null

    // Only the wall branch of the shared material fades. Leave its opaque
    // plate off during both ignition and a push, until the wall is solid.
    fun dimWall(alpha: Float, backing: ScreenBacking) {
        val target = wallTarget ?: return
        val center = wallCenter ?: return
        if (target === photo) plane.dim(alpha)
        else engine.wallVideo?.dim(alpha)
        val fallback = if (target === screen && !engine.wallFiltered) alpha else 1f
        if (fallback != fallbackOpacity) {
            screen.components.set(OpacityControllerComponent(fallback))
            fallbackOpacity = fallback
        }
        val solid = alpha == 1f && !(target === photo && item?.transparent == true)
        if (solid != backed) {
            if (solid) backing.show(center, wallWidth, wallHeight) else backing.hide()
            backed = solid
        }
    }

    fun drawWall(center: Vector3) {
        val video = videoReady
        // Even a low-resolution movie poster uses the film's eye aspect.
        // Rounding its thumbnail pixels must not move the edges at handoff.
        val aspect = if (item?.isPhoto == false) engine.aspect else bitmap?.let {
            it.width * (if (packed) .5f else 1f) / it.height
        } ?: return
        val width = minOf(SCREEN_WIDTH, SCREEN_HEIGHT * aspect)
        val height = width / aspect
        val extra = if (video && !engine.wallFiltered) 1f else WallOptics.SCALE
        val target = if (video) screen else photo
        // Fading the film never writes a transform.
        val place = wallTarget !== target || wallCenter != center
        if (!place && wallWidth == width && wallHeight == height && wallMargin == extra) return
        if (place && video) {
            handTransform = null
            origin.placeOnWall(center)
        }
        target.components[TransformComponent::class.java]?.apply {
            if (place && !video) setPosition(center)
            setScaleVector(Vector3(width * extra, height * extra, 1f))
        }
        // Placement changed. Reconcile the depth plate even when alpha did not.
        backed = null
        if (place) {
            if (video) photo.enabled = false else screen.enabled = false
            target.enabled = true
            wallTarget = target
            wallCenter = center
        }
        wallWidth = width
        wallHeight = height
        wallMargin = extra
    }

    fun currentFrame() = if (photo.selfEnabled) plane.currentFrame() else null

    fun moveHand(point: StagePoint, eyeHeight: Float) {
        handTransform = origin.placeInHand(point, eyeHeight, handTransform, handScale)
        handScale = point.scale
    }

    fun drawHand(enabled: Boolean) {
        if (enabled == handVisible) return
        if (handVisible == null) screen.components[TransformComponent::class.java]?.setScaleVector(Vector3(1f, 1f, 1f))
        screen.enabled = enabled
        handVisible = enabled
    }

    private fun fullSize(): Boolean {
        val target = wallTarget ?: return false
        val scale = target.components[TransformComponent::class.java]?.scaleVector ?: return false
        return scale.x == wallWidth * wallMargin && scale.y == wallHeight * wallMargin &&
            (wallWidth == SCREEN_WIDTH || kotlin.math.abs(wallHeight - SCREEN_HEIGHT) <= .00001f)
    }

    // Read the actual visible shader, including the brief poster before
    // native seek completion. This is only used by the detached scene test.
    fun measuredExposure(): Float? {
        check(wallCount == 1 && fullSize())
        return if (photo.selfEnabled) plane.measuredOpacity() else engine.wallVideo?.measuredOpacity()
    }

    fun verified(center: Vector3, params: Optics): Boolean {
        val still = item?.isPhoto == true
        val root = if (still) photo else origin
        val p = root.components[TransformComponent::class.java]?.position ?: return false
        if (!fullSize()) return false
        return p.x == center.x && p.y == center.y && p.z == center.z &&
            if (still) photo.selfEnabled && plane.verified(params)
            else screen.selfEnabled && videoReady && engine.verifiedWall(params)
    }

    fun hide() {
        if (fallbackOpacity != 1f) {
            screen.components.set(OpacityControllerComponent(1f))
            fallbackOpacity = 1f
        }
        handTransform = null
        handVisible = null
        wallCenter = null
        wallTarget = null
        screen.enabled = false
        photo.enabled = false
    }

    private fun clearImage() {
        coverJob?.cancel()
        fullJob?.cancel()
        coverJob = null
        fullJob = null
        plane.close()
        bitmap = null
    }

    // Stop sound and rendering immediately. The native codec teardown and
    // texture disposal can block the main thread, so keep them off the
    // return animation's critical path. A quick re-grab can reuse this lane.
    fun idle() {
        if (item == null || retirement != null) return
        hide()
        engine.mix(0f)
        engine.pause()
        retirement = scope.launch {
            delay(680L)
            retirement = null
            retire()
            redraw()
        }
    }

    private fun retire() {
        if (item == null) return
        hide()
        clearImage()
        engine.close()
        item = null
        role = null
    }

    fun close() {
        retirement?.cancel()
        retirement = null
        retire()
        if (photo.valid) photo.destroy(true)
        if (origin.valid) origin.destroy(true)
    }
}

internal class CinemaDeck(context: Context, private val c: AlbumController, private val scope: CoroutineScope) {
    private val lanes = List(2) { CinemaLane(context, c, scope, ::render) }
    private val backing = ScreenBacking()
    private var front: CinemaLane? = null
    private var hand: CinemaLane? = null
    private var request: CinemaRequest? = null
    private var mounted = false
    private var closed = false
    private var muted = false
    private var visible = true
    private var follower: (() -> Unit)? = null
    private var following: String? = null
    private var visiblePreview: String? = null
    private var audio: Job? = null
    private var audioId: String? = null

    fun status() = lanes.map { it.status() }
    fun projectedFrame() = front?.currentFrame()
    fun measuredExposure() = front?.measuredExposure()
    fun measuredHandScale() = hand?.origin?.components?.get(TransformComponent::class.java)?.scaleVector

    fun mount(content: SpatialViewContent? = null) {
        for (lane in lanes) {
            content?.addEntity(lane.origin)
            content?.addEntity(lane.photo)
        }
        content?.addEntity(backing.entity)
        mounted = true
        render()
    }

    fun connect() {
        c.path.animateMovie = { id, touch -> hand?.engine?.animate(id, touch) }
        c.path.dockChanged = ::syncDock
        c.path.onWallFade = ::applyWallFade
        c.path.verifyDock = { id ->
            id == request?.wall?.id && id == front?.id && front?.engine?.wallVideo?.verifiedDock() == true
        }
        c.path.muteMovie = ::mute
        c.path.readCinema = ::read
        c.path.verifyWall = { id, params ->
            val center = request?.center
            center != null && id == front?.id && lanes.sumOf { it.wallCount } == 1 &&
                front?.verified(center, c.orbOptics(id, params)) == true
        }
        c.path.verifyBacking = { aspect ->
            val current = request
            if (aspect == null) backing.hidden
            else if (current == null) false
            else {
                val width = minOf(SCREEN_WIDTH, SCREEN_HEIGHT * aspect)
                backing.verified(current.center, width, width / aspect)
            }
        }
    }

    private fun read(): CinemaReadback {
        val wall = front
        val held = hand
        val warm = request?.warm?.let { item -> lanes.firstOrNull { it.matches(item) && it.engine.state.ready } }
        return CinemaReadback(
            wall?.id, wall?.engine?.nativePosition ?: 0L, wall?.engine?.state?.playing == true,
            wall?.engine?.gain ?: 0f, held?.id, held?.engine?.nativePosition ?: 0L,
            held?.engine?.state?.playing == true, lanes.sumOf { it.wallCount },
            wall?.photo?.selfEnabled == true && wall.item?.isPhoto == false, muted,
            wall?.engine?.let { it.verifiedWallAudio(it.state.playing) } == true,
            wall?.engine?.decoderId, held?.engine?.decoderId,
            wall?.engine?.state?.durationMs ?: 0L, wall?.engine?.state?.completed == true,
            warm?.engine?.decoderId, held?.engine?.wallVideo?.let(System::identityHashCode),
            wall?.engine?.wallVideo?.let(System::identityHashCode),
            held?.engine?.wallVideo?.verifiedPoster() == true, wall?.engine?.wallVideo?.verifiedPoster() == true,
            lanes.count { it.engine.sampling },
        )
    }

    private fun mute(next: Boolean) {
        if (muted == next) return
        muted = next
        lanes.forEach { it.engine.setMuted(next) }
        if (next) updateAudio(null) else if (visible) render()
    }

    fun visibility(active: Boolean) {
        visible = active
        if (!active) updateAudio(null)
        lanes.forEach { it.engine.visibility(active) }
        if (active) render()
    }

    fun submit(value: CinemaRequest) {
        if (request == value) return
        request = value
        render()
    }

    // The glass retains its cover until both views can share a live frame.
    private fun syncDock() {
        val id = request?.wall?.id
        for (lane in lanes) {
            val film = lane.engine.wallVideo ?: continue
            val selected = id != null && lane === front && lane.id == id && lane.videoReady
            film.project(if (selected) c.path.seated(checkNotNull(id)) else null)
        }
    }

    private fun applyWallFade() {
        val r = request ?: return
        val lane = front ?: return
        if (closed || !mounted || r.reveal <= 0f) return
        val pressure = c.path.wallOpacity(lane.id)
        lane.dimWall(pressure * r.reveal, backing)
        lane.engine.mix(CinemaMix.gain(lane.id, r.hand?.id, lane.id != r.wall?.id) * pressure)
    }

    fun render() {
        val r = request ?: return
        if (closed || !mounted) return
        if (hand?.id != r.hand?.id) stopHand()
        // Keep the previous wall and its decoder alive until a live frame
        // or a stereo poster is ready. Never assign this lane to a new hand.
        val incoming = r.wall?.let { item ->
            val next = lanes.firstOrNull { it.matches(item) } ?: lanes.first { it !== front }
            next.select(item, Role.WALL, checkNotNull(r.wallOptics), waitForScreen = r.reveal <= 0f)
            next
        }
        val next = CinemaMix.visible(front, incoming, incoming?.available == true, r.reveal)
        if (next !== front) {
            front?.engine?.mix(0f)
            front?.hide()
            front = next
            // Once the previous image is retired its fade must not survive
            // a future re-grab of the same album item.
            if (c.path.wallOpacity(next?.id) == 1f) c.path.dimWall(null)
        }
        val controlled = incoming?.takeIf { r.wall?.isPhoto == false && r.hand == null }
        c.path.controls.bind(controlled?.id, controlled?.engine)
        syncDock()
        if (next != null && r.reveal > 0f) {
            next.drawWall(r.center)
            applyWallFade()
        } else {
            next?.hide()
            next?.engine?.mix(0f)
            backing.hide()
        }

        val other = r.hand ?: r.warm
        val spare = if (other == null) null else lanes.filter { it !== incoming && it !== next }
            .let { free -> free.firstOrNull { it.matches(other) } ?: free.firstOrNull() }
        // A very fast third pickup may find both lanes switching. The ball
        // keeps its glass cover until the outgoing lane is returned here.
        if (spare != null && other != null) {
            spare.select(other, if (r.hand == null) Role.WARM else Role.HAND, checkNotNull(r.handOptics))
        }
        hand = if (r.hand != null) spare else null
        if (r.hand != null && spare != null && !r.hand.isPhoto) {
            val id = r.hand.id
            if (following != id) {
                follower?.invoke()
                following = id
                follower = c.path.follow(id) { point ->
                    spare.moveHand(point, request?.eyeHeight ?: r.eyeHeight)
                }
            }
            val engine = spare.engine
            val ready = r.hasPose && engine.startedId == id && engine.spherical && engine.usingGraph
            spare.drawHand(ready)
            showPreview(if (ready) id else null)
            updateAudio(spare.takeIf { ready && engine.state.playing && !muted && visible })
        } else {
            showPreview(null)
            updateAudio(null)
        }
        for (lane in lanes) {
            if (lane !== next && lane !== incoming && lane !== spare) lane.idle()
        }
    }

    private fun showPreview(id: String?) {
        if (visiblePreview == id) return
        visiblePreview?.let { c.path.showMovie?.invoke(it, false) }
        visiblePreview = id
        id?.let { c.path.showMovie?.invoke(it, true) }
    }

    private fun updateAudio(lane: CinemaLane?) {
        if (audioId == lane?.id) return
        audio?.cancel()
        audio = null
        if (audioId != null) c.path.movieAudio?.invoke(null, 0L)
        audioId = lane?.id
        if (lane != null) {
            val item = checkNotNull(lane.item)
            audio = scope.launch {
                while (isActive && hand === lane && audioId == item.id) {
                    val position = lane.engine.nativePosition
                    c.path.movieAudio?.invoke(item, position)
                    // Sample just over the loop boundary. A fixed slow tick
                    // could discard the first half second of each new lap.
                    val length = lane.engine.state.durationMs
                    delay(if (length > 0L) (length - position + 4L).coerceIn(16L, 480L) else 90L)
                }
            }
        }
    }

    private fun stopHand() {
        showPreview(null)
        updateAudio(null)
        follower?.invoke()
        follower = null
        following = null
        hand?.hide()
        hand = null
    }

    fun close() {
        if (closed) return
        closed = true
        stopHand()
        c.path.controls.bind(null,null)
        c.path.dockChanged = null
        c.path.onWallFade = null
        c.path.verifyDock = null
        c.path.animateMovie = null
        c.path.muteMovie = null
        c.path.readCinema = null
        c.path.verifyWall = null
        c.path.verifyBacking = null
        lanes.forEach { it.close() }
        backing.close()
    }
}

@Composable
private fun CinemaLab(c: AlbumController, item: MemoryItem, eyeHeight: Float) {
    val context = LocalContext.current
    val request = OrbLab.tuning
    val engine = remember { CinemaEngine(context) }
    val screen = remember { pivot().apply { enabled = false } }
    val origin = remember { pivot().apply { addChild(screen) } }
    val pair = rememberOrbStereo(item)
    val glass = remember(origin) { OrbGlass(origin, null, false, request.params) }
    val filtered = !item.isPhoto && engine.startedId == item.id && engine.spherical && engine.usingGraph
    val ready by remember { derivedStateOf { engine.state.ready } }
    DisposableEffect(glass) {
        c.path.poster = { glass.poster() }
        onDispose {
            c.path.poster = null
            glass.close()
            if (origin.valid) origin.destroy(true)
        }
    }
    SpatialView(initial = { content, _ -> content.addEntity(origin) }, update = { _, _ -> })
    SideEffect {
        origin.placeInHand(StagePoint(0f, 0f, -660f, 2.12f), eyeHeight)
        glass.replacePicture(pair, pair != null)
        glass.tune(request.params)
        glass.showMovie(filtered)
        screen.enabled = filtered
    }
    LaunchedEffect(request, pair, engine.spherical, ready, engine.usingGraph) {
        if (item.isPhoto && pair == null) return@LaunchedEffect
        if (!item.isPhoto && (!engine.spherical || !ready || !engine.usingGraph)) return@LaunchedEffect
        delay(50)
        val verified = if (item.isPhoto) glass.verified(request.params)
            else engine.verified(item.id, request.params)
        if (verified) OrbLab.acknowledge(context, request, OrbLab.RENDERER)
        else Log.w("MemoryOptics", "No material readback for revision ${request.revision}")
    }
    BindProjection(engine, screen, c, item, true, optics = request.params)
}
