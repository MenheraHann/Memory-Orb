package com.wultonhan.memory

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import kotlin.math.pow
import kotlin.math.cos
import kotlin.math.sin
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.ecs.PointLightComponent
import com.pico.spatial.ui.foundation.gesture.data.InteractionKind
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.ui.platform.LocalSpatialContainerRecenterManager
import com.pico.spatial.ui.platform.SpatialContainerRecenterListener
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.SpatialPointerInfo
import com.pico.spatial.ui.foundation.gesture.detectSpatialPointerEvent
import com.pico.spatial.ui.geometry.Offset3D
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlin.math.min
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A stereo cover packs left then right. Regular album thumbnails remain mono. */
internal data class StageBall(
    val id: String, val argb: Int, val cover: Bitmap? = null, val stereo: Boolean = false,
    val slot: CabinetSlot? = null,
    val animated: Boolean = false, val transparent: Boolean = false, val missing: Boolean = false,
)

internal data class StageShelf(
    val page: List<StageBall>,
    val stored: List<StageBall>,
    val choosing: Boolean,
    val selected: String?,
    val docked: String?,
    val extra: StageBall?,
    val optics: Optics,
    val eyeHeight: Float,
    val tracks: Boolean = false,
    val swapped: Boolean = false,
    // Only visible covers change during a scroll. Keep them separate from
    // the ordered album snapshot so decoding a poster never reindexes it.
    val covered: Map<String,StageBall> = emptyMap(),
    val incoming: Set<String> = emptySet(),
    val allowBrush: Boolean = true,
    val pointerOnly: Boolean = false,
    val guideOpen: Boolean = false,
)

@Composable
internal fun MemoryStage(
    path: ProjectionPath,
    notes: AlbumNotes,
    balls: List<StageBall>,
    stored: List<StageBall>,
    playingId: String?,
    eyeHeight: Float,
    leftHand: Boolean,
    onSelect: (String) -> Unit,
    onTap: (String) -> Unit,
    onHeldTone: (String, MemoryTone) -> Boolean,
    onReload: () -> Unit,
    onManage: () -> Unit = {},
    onGuide: () -> Unit,
    guideOpen: Boolean,
    onWindow: (Set<String>) -> Unit,
    onPrefetch: (Set<String>) -> Unit = {},
    onHint: (String) -> Unit,
    onPlay: (String) -> Boolean,
    onEject: () -> Unit,
    modifier: Modifier = Modifier,
    dockedBall: StageBall? = null,
    onUnavailable: () -> Unit = {},
    covered: Map<String,StageBall> = emptyMap(),
    incoming: Set<String> = emptySet(),
    allowBrush: Boolean = true,
    pointerOnly: Boolean = false,
) {
    val context = LocalContext.current
    val tracking = rememberGripTracking()
    val select by rememberUpdatedState(onSelect)
    val tap by rememberUpdatedState(onTap)
    val labelHeld by rememberUpdatedState(onHeldTone)
    val reload by rememberUpdatedState(onReload)
    val manage by rememberUpdatedState(onManage)
    val guide by rememberUpdatedState(onGuide)
    val window by rememberUpdatedState(onWindow)
    val prefetch by rememberUpdatedState(onPrefetch)
    val hint by rememberUpdatedState(onHint)
    val play by rememberUpdatedState(onPlay)
    val eject by rememberUpdatedState(onEject)
    val unavailable by rememberUpdatedState(onUnavailable)
    val state by rememberUpdatedState(StageShelf(
        balls, stored, false, null, playingId, dockedBall?.takeIf { it.id == playingId },
        OrbLab.tuning.params, eyeHeight, tracks = true, covered = covered, incoming = incoming,
        allowBrush = allowBrush && !guideOpen, pointerOnly = pointerOnly, guideOpen = guideOpen
    ))
    key(leftHand, tracking) {
        val scope = rememberCoroutineScope()
        val scene = remember {
            GalleryScene(
                RailWindows.socket(leftHand), scope, path, context.applicationContext,
                { path.controls.driver?.sample ?: tracking.sample(it) },
                { select(it) }, { tap(it) }, { id, tone -> labelHeld(id,tone) },
                { _, _ -> false }, { play(it) }, { eject() }, { unavailable() },
                onReload = { reload() }, onManage = { manage() }, onGuide = { guide() },
                onWindow = { window(it) }, onHint = { hint(it) }, notes = notes,
                onPrefetch = { prefetch(it) }
            )
        }
        DisposableEffect(scene) { onDispose { scene.dispose() } }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val recenter = LocalSpatialContainerRecenterManager.current
        DisposableEffect(lifecycle, recenter, scene) {
            val listener = object : SpatialContainerRecenterListener {
                override fun onRecenter() = scene.interruptHands()
            }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME)
                    scene.interruptHands(event == Lifecycle.Event.ON_PAUSE)
            }
            recenter.register(listener)
            lifecycle.addObserver(observer)
            onDispose {
                recenter.unregister(listener)
                lifecycle.removeObserver(observer)
            }
        }
        val driver = path.controls.driver
        LaunchedEffect(scene,driver) {
            if (driver != null) {
                while (!path.mounted ||
                    (!driver.emptyStage && (state.docked == null || path.reveal < 1f))) delay(50)
                delay(3000)
                driver.run(scene,RailWindows.socket(leftHand),path,notes)
            }
        }
        // Fingertip contacts can occur inside a shell without a pointer event.
        LaunchedEffect(scene,lifecycle,tracking) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    scene.guard { pollDirect(tracking) }
                    delay(if (state.pointerOnly) 60L else if (state.docked != null) 16L else 25L)
                }
            }
        }
        SpatialView(
            modifier = modifier.pointerInput(context, scene) {
                // One pointer owns the grip. The second can only touch the
                // held ball or a colour bead and can never release the owner.
                try {
                    detectSpatialPointerEvent(
                        context, targetedToEntity = TargetEntity.any { scene.accepts(it) }
                    ) { events ->
                        scene.guard {
                            // Capture an opposing touch before a same-batch synthetic Up.
                            if (heldByPointer) {
                                events.forEach { if (it.isDownEvent()) pointer(it) }
                                events.forEach { if (!it.isDownEvent()) pointer(it) }
                            } else events.forEach { pointer(it) }
                        }
                        true
                    }
                } finally {
                    scene.guard { cancelPointer() }
                }
            },
            initial = { content, _ -> scene.guard { mount(content,state) } },
            update = { _, _ -> scene.guard { sync(state) } },
        )
    }
}

internal data class StagePoint(val x: Float, val y: Float, val z: Float, val scale: Float = 1f) {
    fun interpolate(to: StagePoint, f: Float) = StagePoint(
        x + (to.x - x) * f, y + (to.y - y) * f, z + (to.z - z) * f,
        scale + (to.scale - scale) * f,
    )
}

// Positions are millimetres from the wearer's initial eye line. Forward on Stage is -Z.
internal object StageGeometry {
    const val RADIUS = OrbGeometry.RADIUS * 1000f
    fun spring(t: Float): Float {
        val k = t.coerceIn(0f, 1f) - 1f
        return 1f + 1.6f * k * k * k + .6f * k * k
    }

    fun socket(left: Boolean) = StagePoint(if (left) -420f else 420f, -280f, -470f)

    fun shelfY(watching: Boolean) = if (watching) -452f else -212f

    fun home(index: Int, count: Int, watching: Boolean): StagePoint {
        val order = index - (count - 1) / 2f
        // Slightly wider outer pitches compensate for perspective. During
        // projection the outermost ball must also clear the near socket.
        val arc = order * order / 6.25f
        val x = order * (157f + 9f * arc)
        return StagePoint(x, shelfY(watching), (if (watching) -776f else -692f) + 30f * arc)
    }

    // Direct grabs use a physical radius. A distant pinch can travel at fixed depth:
    // project that ray onto the socket plane, not a slab running through the whole shelf.
    fun catches(point: StagePoint, socket: StagePoint, wasInside: Boolean, allowRay: Boolean = true,
                wide: Boolean = false): Boolean {
        if (point.z !in -1020f..-260f) return false
        val radius = if (wide) (if (wasInside) 177f else 150f) else if (wasInside) 115f else 94f
        val k = socket.z / point.z
        val dx = point.x * k - socket.x
        val dy = point.y * k - socket.y
        val sx = point.x - socket.x
        val sy = point.y - socket.y
        val sz = point.z - socket.z
        return (allowRay && dx * dx + dy * dy <= radius * radius) ||
            sx * sx + sy * sy + sz * sz <= radius * radius
    }

    fun inHand(p: StagePoint, indirect: Boolean): StagePoint {
        if (indirect && abs(p.x) > 500f) {
            // Distant side columns may already be near the eye's Z plane.
            return StageGeometry.moved(StagePoint(p.x.coerceIn(-260f,260f), p.y * .4f, -345f), 0f, 0f, 0f)
        }
        val k = if (indirect && p.z < -390f) -390f / p.z else 1f
        return StagePoint(p.x * k, p.y * k, p.z * k)
    }

    // The destination follows the hand throughout flight. Briefly travel at
    // most 9 mm past the pinch before settling; never grow or flatten the glass.
    fun summon(from: StagePoint, target: StagePoint, fraction: Float): StagePoint {
        if (fraction <= 0f) return from
        if (fraction >= 1f) return target
        val t = fraction.coerceAtMost(.78f) / .78f
        val travel = t * t * (3f - 2f * t)
        val lift = 28f * 4f * travel * (1f - travel)
        val length = sqrt(distanceSquared(from, target)).coerceAtLeast(1f)
        val impact = ((fraction - .78f) / .22f).coerceIn(0f, 1f)
        val overshoot = min(.025f, 9f / length) * sin(impact * Math.PI).toFloat()
        val p = from.interpolate(target, travel + overshoot)
        if (GlassRailGeometry.onRail(from))
            return GlassRailGeometry.clearNeighbours(from,p.copy(y = p.y + lift),t)
        // The outermost rail lies beyond the bounds for a tracked wrist.
        // Clamping it to hand reach at launch would skip up to 30 cm.
        return if (abs(p.x) > 1100f || p.y + lift > 340f || p.z < -1100f)
            p.copy(y = p.y + lift) else moved(p, 0f, lift, 0f)
    }

    fun distanceSquared(a: StagePoint, b: StagePoint): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return dx * dx + dy * dy + dz * dz
    }

    // Use the same eye-relative coordinates as the stage. Keep the centre at
    // least 215 mm forward over the eyes, easing to 35 mm at either ear.
    // A planar limit here would keep the sound source in front of the listener.
    fun moved(p: StagePoint, dx: Float, dy: Float, dz: Float): StagePoint {
        val x = (p.x + dx).coerceIn(-1100f, 1100f)
        val side = ((abs(x) - 60f) / 140f).coerceIn(0f, 1f)
        val nearest = -215f + 180f * side * side * (3f - 2f * side)
        return StagePoint(x, (p.y + dy).coerceIn(-710f, 340f), (p.z + dz).coerceIn(-1100f, nearest))
    }

    fun trackedDevice(p: StagePoint): StagePoint? {
        if (p.x !in -1000f..1000f || p.y !in -950f..550f || p.z !in -1100f..100f) return null
        // A real hand beside the ear can be at or just behind the eye plane.
        if (p.z > -50f && abs(p.x) < 120f) return null
        return p
    }

    fun reachableDevice(p: StagePoint) = trackedDevice(p)?.let { moved(it, 0f, 0f, 0f) }
}

private class Orb(
    var item: StageBall,
    val root: Entity,
    val glass: OrbGlass,
    var point: StagePoint,
) {
    // Motion may advance an entire lane in one frame. Retain the native
    // component instead of looking it up on every intermediate position.
    val transform = checkNotNull(root.components[TransformComponent::class.java])
    var channel = -1
    var rail: RailBody? = null
    var home = point
    var returning: OrbReturn? = null
    var opacity = 1f
        private set

    // Native scene readback only. Recycled orbs retain the same input and highlight.
    fun hasHitTarget() = root.components[CollisionComponent::class.java] != null &&
        root.components[InteractableComponent::class.java] != null &&
        root.components[HoverEffectComponent::class.java] != null

    fun visibility(value: Float) {
        if (opacity == value) return
        // A fully occluded ball must not receive gaze or pinch events.
        if (value == 0f) root.enabled = false
        else {
            root.components.set(OpacityControllerComponent(value))
            if (opacity == 0f) root.enabled = true
        }
        opacity = value
    }
}

private val InteractionKind.isOrbPinch: Boolean
    get() = this == InteractionKind.DirectPinch || this == InteractionKind.GazePinch

private class Pinch(
    val id: PointerId?,
    val ball: Orb,
    val indirect: Boolean,
    val contact: RimContact,
    val directRelease: DirectRelease? = null,
    val tapUntil: Long = 0L,
) {
    var pending: Job? = null
    var firstPoint: StagePoint? = null
    var usesDevice = false
    val tap = OffhandTap()
    val release = GripRelease()
    var from = ball.point
    var travelMs = 0f
    var arrived = !indirect
}

internal class GalleryScene(
    private val socket: StagePoint,
    private val scope: CoroutineScope,
    private val path: ProjectionPath,
    context: Context,
    private val tracking: (Entity) -> GripSample,
    private val onSelect: (String) -> Unit,
    private val onTap: (String) -> Unit,
    private val onHeldTone: (String, MemoryTone) -> Boolean,
    private val onPlace: (String, CabinetSlot) -> Boolean,
    private val onPlay: (String) -> Boolean,
    private val onEject: () -> Unit,
    private val onUnavailable: () -> Unit,
    private val timeMs: () -> Long = SystemClock::uptimeMillis,
    private val onReload: () -> Unit = {},
    private val onManage: () -> Unit = {},
    private val onWindow: (Set<String>) -> Unit = {},
    private val onHint: (String) -> Unit = {},
    private val notes: AlbumNotes? = null,
    private val onPrefetch: (Set<String>) -> Unit = {},
    private val onGuide: () -> Unit = {},
) {
    private val feedback = OrbFeedback(scope, path, context.applicationContext)
    private var pinch: Pinch? = null
    private val leftPinch = DirectPinch()
    private val rightPinch = DirectPinch()
    private val rackClearance = RackClearance()
    private var paused = false
    val heldByPointer get() = held != null && pinch != null
    val paletteVisible get() = palette?.visible == true
    private var palette: OrbPalette? = null
    // "held" keeps the same mesh, preview and reserved slot while the hands
    // are free. Only "pinch" authorizes motion or a drop on the projector.
    private var floating: FloatingSelection? = null
    private val projectorTap = ProjectorTap()
    internal val floatingId get() = floating?.id
    internal fun verifiedPreviewAudio(id: String) = feedback.verifiedMovie(id)
    private var exchange: SocketExchange? = null
    private val brush = OrbBrush()
    private var nudge: Orb? = null
    private var swipe: BrushExchange? = null
    private var brushAfter = 0L
    private var springBack: Orb? = null
    private val obscured get() = nudge != null || springBack != null || swipe != null
    private val projectionGain get() = if (obscured) 0f else exchange?.opacity ?: 1f
    private var motionClock: Job? = null
    private var cabinet: MemoryCabinet? = null
    private val windows = RailWindows()
    private var reserving: RailIntake? = null
    private val dynamics = RailDynamics()
    private var tracks: GlassRails? = null
    private var railPress: RailPress? = null
    private var palm: PalmKeys? = null
    private val keyDown get() = palm?.press?.busy == true
    private val shuffle = ShuffleBag()
    private var scrolling: Job? = null
    private var pagingTo: Float? = null
    private var railStep: RailStep? = null
    private var priorWindow = emptySet<String>()
    private val spare = ArrayDeque<Orb>()
    private var createdOrbs = 0
    // Exchange roots in one layout pass. A single fast seek can replace 40+
    // addresses. Keep only the few unmatched ones in the persistent pool.
    private val transfers = ArrayDeque<Orb>()
    private val movingSpots = LinkedHashMap<String, RailSpot>()
    private var prefetchLane = RailWindows.TIME
    private val byEntity = HashMap<Long, Orb>()
    private val returningOrbs = linkedSetOf<Orb>()
    private val departing = mutableSetOf<Orb>()
    private val slidingOrbs = ArrayList<Orb>(TimeRail.first(RailWindows.ROWS + 1) + 1)
    private var slidingLane = -1
    private class RailPress(val pointer: PointerId, val scrub: RailDrag, val deviceOffset: Float?)
    private val desired = LinkedHashMap<String, RailSpot>()
    private fun media(id: String) = orbs[id] ?: orbs[RailSpot.colourKey(id)]
    private var slotPress: Pair<PointerId, CabinetSlot>? = null
    private var hover: CabinetSlot? = null
    private val unit = .001f
    private lateinit var beam: Entity
    private var beamBundle: AssetBundle? = null
    private var beamLight: ShaderGraphMaterial? = null
    private var beamMesh: MeshResource? = null
    private lateinit var ray: Entity
    private lateinit var filament: UnlitMaterial
    private lateinit var spill: Entity
    private lateinit var light: PointLightComponent
    private var projection: Job? = null
    private var cue = ProjectionOptics.cue(0)
    private var content: SpatialViewContent? = null
    private var root: Entity? = null
    private lateinit var guide: Entity
    private lateinit var guideLight: UnlitMaterial
    private var closed = false
    private var shelf: StageShelf? = null
    private val orbs = linkedMapOf<String, Orb>()
    private val inFront = ArrayList<Orb>(30)
    private var held: Orb? = null
    private var inside = false

    fun guard(block: GalleryScene.() -> Unit) {
        if (closed) return
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MemoryStage", "Spatial shelf unavailable", e)
            dispose()
            onUnavailable()
        }
    }

    // A detached scene uses the same entities and gestures, with muted audio.
    fun mount(view: SpatialViewContent?, state: StageShelf) {
        if (root != null && content === view) return
        if (root != null) clear()
        content = view
        val group = Entity()
        root = group
        view?.addEntity(group)
        feedback.mount(group, muted = view == null)
        palette = runCatching { OrbPalette(group, scope, path.railGlass) }
            .onFailure { Log.w("MemoryStage", "Colour arc unavailable", it) }.getOrNull()
        if (state.tracks) {
            palm = runCatching { PalmKeys(group,path.railGlass) }
                .onFailure { Log.e("MemoryStage","Palm keys unavailable",it) }.getOrNull()
            path.readPalmGlass = { palm?.mounted() == true }
            path.controls.pick = ::pick
        } else {
            cabinet = runCatching { MemoryCabinet(group) }
                .onFailure { Log.e("MemoryStage", "Cabinet mount failed", it) }.getOrNull()
        }
        cue = ProjectionOptics.cue(0)
        lightPath(group)
        path.poster = { id -> media(id)?.glass?.poster() }
        path.showMovie = { id, active ->
            guard {
                media(id)?.glass?.showMovie(active)
                // A video may stop one render pass after the held colour
                // root has moved back under its secondary display key.
                if (!active) orbs[RailSpot.colourKey(id)]?.glass?.showMovie(false)
            }
        }
        path.verifyGlass = { id, optics ->
            media(id)?.let {
                it.hasHitTarget() &&
                    it.glass.verified(optics.copy(labelColor = it.item.argb))
            } == true
        }
        path.verifySlot = { id, slot ->
            val orb = orbs[id]
            cabinet != null && orb != null && orb.item.slot == slot &&
                StageGeometry.distanceSquared(orb.point, CabinetGeometry.center(slot)) < 1f
        }
        path.readForeground = {
            fun location(entity: Entity): StagePoint {
                check(entity.valid && entity.selfEnabled)
                val opacity = entity.components[OpacityControllerComponent::class.java]?.opacity ?: 1f
                check(opacity == 1f) { "Foreground entity ${entity.id} faded to $opacity" }
                val p = entity.transform.position
                return StagePoint(p.x / unit, p.y / unit, p.z / unit)
            }
            buildList {
                add(location(group))
                add(location(guide))
                for (ball in orbs.values) {
                    check(ball.hasHitTarget()) { "Invalid orb hit target for ${ball.item.id}" }
                    check(ball.glass.verifiedCore()) { "Incorrect glass core for ${ball.item.id}" }
                    add(location(ball.root))
                }
            }
        }
        path.mounted = true
        sync(state)
    }

    fun sync(next: StageShelf) {
        val group = root ?: return
        if (shelf == next) return
        val prior = shelf
        if (prior != null && next.tracks && prior.page === next.page && prior.stored === next.stored &&
            prior.copy(covered = next.covered) == next) {
            // An async poster completed. Preserve flight state and video
            // ownership, updating only the affected renderers on both rails.
            shelf = next
            for ((id,item) in next.covered) if (item != prior.covered[id]) {
                updateCover(id,item)
                updateCover(RailSpot.colourKey(id),item)
            }
            for (id in prior.covered.keys) if (id !in next.covered) {
                updateCover(id,desired[id]?.ball ?: windows.item(id) ?: next.extra?.takeIf { it.id == id })
                val twin = RailSpot.colourKey(id)
                updateCover(twin,desired[twin]?.ball)
            }
            return
        }
        val emptyWhileHeld = prior?.docked != null && next.docked == null &&
            held != null && held?.item?.id != prior.docked && path.previewId == held?.item?.id
        val handoff = swipe?.takeIf { it.incoming == next.docked && it.outgoing == prior?.docked }
        if (prior?.docked != next.docked) {
            prior?.docked?.let { if (path.controls.center != null) notes?.finishPanel(it) }
            projectorTap.reset(timeMs())
            if (next.docked == null) path.controls.hide()
            path.seat(null, null)
            contactPoint = null
            brush.reset()
            springBack = null
            nudge = null
            if (swipe != null) {
                swipe = null
                path.gripActive = false
                if (handoff != null) startHandoff(handoff)
            }
        } else if (prior?.allowBrush == true && !next.allowBrush) {
            resetBrush()
        }
        if (!next.allowBrush || prior?.pointerOnly != next.pointerOnly) palm?.hide()
        if (!next.choosing || next.selected != prior?.selected) slotPress = null
        shelf = next
        if (prior?.eyeHeight != next.eyeHeight) group.transform.setPosition(Vector3(0f, next.eyeHeight, 0f))
        if (next.tracks) {
            val swapped = prior == null || prior.swapped != next.swapped
            if (swapped) {
                palm?.hide()
                finishScroll()
                tracks?.close()
                tracks = GlassRails(group, next.swapped, path.railGlass)
            }
            val changed = prior?.docked != next.docked
            val interrupted = (held ?: pinch?.ball)?.let { active ->
                next.extra?.id != active.item.id && if (prior?.page === next.page)
                    windows.item(active.item.id) == null else next.page.none { it.id == active.item.id }
            } == true
            if (changed) exchange = null
            if (interrupted || (changed && !emptyWhileHeld && pinch != null)) forgetPinch()
            val batch = if (prior != null && prior.incoming != next.incoming)
                next.incoming else emptySet()
            if (batch.isNotEmpty()) finishScroll()
            if (swapped) reserving = null
            val open = prior?.page.isNullOrEmpty() && next.page.isNotEmpty() && batch.isEmpty()
            layoutTracks(snapAll = swapped || open, open = open, incoming = batch, handoff = handoff)
            if (changed || interrupted) {
                val active = orbs[next.docked]
                if (active != null && changed) project(active)
                else restoreProjection()
            }
            illuminate()
            return
        }
        val page = next.page
        val visible = (page + next.stored).distinctBy { it.id }.toMutableList()
        next.docked?.let { id ->
            if (visible.none { it.id == id }) visible += next.extra ?: StageBall(id, MemoryTone.CLEAR)
        }
        val changedFilm = prior == null || prior.docked != next.docked
        val grabbed = held ?: pinch?.ball
        val interrupted = grabbed != null && visible.none { it.id == grabbed.item.id }
        if (changedFilm) exchange = null
        if ((changedFilm && !emptyWhileHeld) || interrupted) forgetPinch()
        orbs.keys.filter { id -> visible.none { it.id == id } }.forEach { id ->
            orbs.remove(id)?.apply {
                byEntity.remove(root.id)
                cancelReturn(this)
                glass.close()
                root.destroy(true)
            }
        }
        visible.forEachIndexed { index, item ->
            val home = item.slot?.let { CabinetGeometry.center(it) }
                ?: if (index < page.size) StageGeometry.home(index, page.size, next.docked != null)
                else orbs[item.id]?.home ?: StageGeometry.home(0, 1, true)
            val goal = if (item.id == next.docked) socket else home
            val optics = next.optics.copy(labelColor = item.argb)
            val ball = orbs.getOrPut(item.id) { sphere(group, item, goal, optics) }
            ball.glass.tune(optics)
            ball.glass.replacePicture(item, path.photos)
            ball.item = item
            ball.home = home
            if (ball != held && exchange?.id != item.id) settle(ball, goal)
        }
        if (changedFilm || interrupted) {
            val active = orbs[next.docked]
            if (active != null && changedFilm) project(active)
            else restoreProjection()
        }
        separate()
        arrangeCabinet()
        illuminate()
    }

    private val posterUploads = Mutex()
    private fun updateCover(key: String, item: StageBall?) {
        val ball = orbs[key] ?: return
        if (item == null || ball.item == item) return
        if (ball.item.cover == null && item.cover != null && ball !== held && item.id != shelf?.docked)
            ball.glass.fillPoster(item, path.photos, scope, posterUploads)
        else ball.glass.replacePicture(item, path.photos)
        ball.item = item
    }

    // The same source can have a timeline model and a tagged model. Only the
    // one selected by the pointer can become a video/audio owner. Other roots
    // are reusable cover renderers, never copies of a track or a decoder.
    private fun retire(ball: Orb) {
        ball.rail = null
        cancelReturn(ball)
        if (spare.size < 8) {
            ball.glass.stopAnimation()
            ball.visibility(0f)
            ball.glass.showMovie(false)
            ball.glass.animate(Vector4(0f,0f,1f,0f))
            spare.addLast(ball)
        } else {
            byEntity.remove(ball.root.id)
            ball.glass.close()
            ball.root.destroy(true)
        }
    }

    private fun layoutTracks(snapAll: Boolean = false, moving: Int = -1, open: Boolean = false,
                             incoming: Set<String> = emptySet(), launch: RailIntake? = null,
                             handoff: BrushExchange? = null) {
        val state = shelf ?: return
        val group = root ?: return
        val art = tracks ?: return
        // A rebind can replace or recycle any orb. Never reuse a pre-bind
        // batch for an animation, a dock exchange or another lane's drag.
        slidingOrbs.clear()
        slidingLane = if (exchange == null && held == null) moving else -1
        val inHand = held?.item?.id
        val playing = state.docked
        // A partial push is local to the socket. Open the rail slot only
        // after ejection, so a tentative touch cannot move either queue.
        if (moving < 0) {
            windows.bind(state.page, state.stored, inHand, playing)
            if (open) windows.openLatest()
            if (launch == null) windows.intake(incoming)?.let {
                reserving = it
                scheduleMotion()
            }
        }
        val spots = if (moving < 0) desired else movingSpots
        spots.clear()
        val channels = if (moving < 0) 0..RailWindows.TIME else moving..moving
        for (channel in channels) {
            windows.visible(channel) { spot ->
                if (reserving?.pending(spot) != true) spots[spot.key] = spot
            }
            art.update(channel, windows.fraction(channel), windows.maximum(channel), windows.position(channel))
        }
        if (moving < 0 || moving == RailWindows.TIME) art.orientTime(windows.position(RailWindows.TIME))
        if (moving >= 0) {
            // Keep address and cover ownership on the other nine lanes intact.
            desired.entries.removeAll { it.value.lane == moving }
            desired.putAll(spots)
            dynamics.stopLane(moving)
            prefetchLane = moving
        }
        // A returning colour grab should fly to the side from which it came.
        // A newly tagged timeline grab still goes to its original time slot.
        if (moving < 0) for ((key, orb) in orbs.toList()) {
            val id = orb.item.id
            if (id == playing || id == inHand || key != id || orb.channel !in 0 until RailWindows.TIME) continue
            val other = RailSpot.colourKey(id)
            if (other in desired && other !in orbs) {
                orbs.remove(id)
                orb.glass.showMovie(false)
                orbs[other] = orb
            }
        }
        val stale = orbs.keys.filter { it != inHand && it != playing && it !in desired }
        for (key in stale) {
            val ball = orbs.remove(key) ?: continue
            if (handoff != null && key == handoff.outgoing) {
                // At a wrap both copies may be off the visible page. Let the
                // outgoing glass travel to the rack before recycling its root.
                val entry = ball.home.takeIf { GlassRailGeometry.onRail(it) }
                    ?: GlassRailGeometry.column(RailWindows.WHITE,0f,state.swapped)
                ball.rail = null
                byEntity.remove(ball.root.id)
                departing.add(ball)
                settle(ball, GlassRailGeometry.entry(entry, true).copy(scale = .001f))
            } else if (moving >= 0) {
                cancelReturn(ball)
                ball.rail = null
                ball.glass.stopAnimation()
                transfers.addLast(ball)
            } else retire(ball)
        }
        fun ensure(key: String, source: StageBall, point: StagePoint, lane: Int): Orb {
            val item = state.covered[source.id] ?: source
            val existing = orbs[key]
            if (existing != null && existing.item == item && moving >= 0) return existing
            val params = state.optics.copy(labelColor = item.argb)
            val orb = existing ?: ((transfers.removeFirstOrNull() ?: spare.removeFirstOrNull())?.also {
                it.item = item
                it.channel = lane
                put(it,point)
            } ?: sphere(group, item, point, params)).also { orbs[key] = it }
            orb.glass.tune(params)
            if (orb.item != item || existing == null) orb.glass.replacePicture(item, path.photos)
            orb.item = item
            return orb
        }
        if (moving < 0) dynamics.begin()
        val odd = windows.position(RailWindows.TIME).toInt() % 2 != 0
        for ((key, spot) in spots) {
            val p = spot.point(state.swapped)
            val fresh = !snapAll && moving < 0 && key !in orbs
            val drop = launch?.body(spot)
            val above = drop == null && fresh && windows.entersAbove(spot)
            // A newly exposed upper ball starts one pitch outside the
            // window. Its predecessor is still sitting in the last slot.
            val entry = when {
                drop != null -> drop.point(odd,state.swapped).copy(scale=.001f)
                above -> railPoint(spot.lane,spot.slot+1f,odd,state.swapped,spot.firstRow,spot.slide).copy(scale=.02f)
                // The other rack's copy enters from the front as the row
                // opens. Do not spawn it inside the bead occupying its slot.
                fresh && windows.rejoining(spot) -> GlassRailGeometry.entry(p,rejoining=true)
                else -> p
            }
            val ball = ensure(key,spot.ball,entry,spot.lane)
            if (spot.lane == slidingLane) slidingOrbs.add(ball)
            val previous = ball.rail?.takeIf {
                it.lane == spot.lane && it.key == key &&
                    (it.lane != RailWindows.TIME || it.firstRow == spot.firstRow)
            }
            ball.channel = spot.lane
            ball.home = p
            val snap = snapAll || moving == spot.lane
            // A returning hand/seat model can still be airborne when
            // another bead is pulled. Retarget its flight from its actual
            // pose, never substitute a rail slot for its physical location.
            val body = drop ?: if (!snap && previous != null && ball.returning == null) previous else
                RailBody(key,spot.lane,spot.slot + (if (above) 1 else 0),spot.firstRow)
            ball.rail = body
            if (drop != null) put(ball,entry)
            if (snap) {
                cancelReturn(ball)
                put(ball,p)
            } else {
                dynamics.add(body, spot.slot, above)
                if (body.moving) cancelReturn(ball)
                else if (moving < 0 && ball !== pinch?.ball) settle(ball,p)
            }
        }
        while (transfers.isNotEmpty()) retire(transfers.removeLast())
        if (dynamics.active) scheduleMotion()
        if (moving < 0) for (key in listOfNotNull(inHand, playing).distinct()) {
            val item = windows.item(key) ?: state.extra?.takeIf { it.id == key }
                ?: orbs[key]?.item ?: continue
            val ball = ensure(key,item,socket,-1)
            ball.rail = null
            if (ball !== held && ball !== nudge && exchange?.id != key && swipe?.outgoing != key && moving < 0)
                settle(ball,socket, handoff?.takeIf { it.incoming == key }?.approach(ball.point,socket))
        }
        val window = orbs.values.mapTo(linkedSetOf()) { it.item.id }
        reserving?.let { window.addAll(it.covers) }
        if (window != priorWindow) {
            priorWindow = window
            onWindow(window)
        }
        onPrefetch(windows.neighbours(prefetchLane))
        if (moving < 0 || slidingLane < 0) separate()
        else for (orb in slidingOrbs) orb.visibility(1f)
    }

    private fun beginScroll(event: SpatialPointerInfo, channel: Int, at: StagePoint,
                            device: Boolean, thumb: Boolean = false, slotY: Float? = null,
                            down: StagePoint = at): RailPress {
        resetBrush()
        finishScroll()
        val slider = thumb || slotY != null
        val limit = if (channel <= RailWindows.TIME) windows.maximum(channel) else 0
        if (slotY != null && limit > 0) {
            scrub(channel,RailDrag.slot(channel,slotY,limit))
        }
        val origin = if (limit > 0) windows.position(channel) else 0f
        val indirect = device && event.kind == InteractionKind.GazePinch
        val drag = RailDrag.begin(channel,origin,limit,down,indirect,slider,
            if (indirect) sample().view.eye else GripView.DEFAULT.eye)
        // Use the same coordinate origin throughout a stroke. A hand crossing
        // 40 cm in height must not have the eye height subtracted mid-drag.
        val offset = if (device) at.y - event.inputDevicePose.rawPosition.y / unit else null
        val press = RailPress(event.pointerId,drag,offset)
        railPress = press
        path.gripActive = true
        return press
    }

    // Only crossing a detent starts a step. Repeated samples within it must
    // never restart the transition. A fast seek drops intermediate steps.
    internal fun dragRail(drag: RailDrag, y: Float) {
        val lane = drag.channel
        val target = drag.target(y).coerceIn(0f,windows.maximum(lane).toFloat())
        val step = railStep
        if (step?.lane == lane && step.target == target) return
        if (step != null && step.lane != lane || pagingTo != null) finishScroll()
        val from = windows.position(lane)
        railStep = null
        val distance = abs(target-from)
        if (distance < .002f || distance > 1.001f || paused) {
            scrub(lane,target)
        } else {
            railStep = RailStep(lane,from,target)
            scheduleMotion()
        }
    }

    internal fun scrub(channel: Int, position: Float) {
        val art = tracks ?: return
        val before = windows.position(channel)
        if (!windows.move(channel,position)) return
        if (slidingLane != channel || !windows.sameRows(channel,before)) {
            layoutTracks(moving = channel)
            return
        }
        // Membership, the selected media, covers, and all other lanes stay
        // unchanged between row boundaries. Keep independent falls running.
        art.update(channel,windows.fraction(channel),windows.maximum(channel), windows.position(channel))
        if (channel == RailWindows.TIME) art.orientTime(windows.position(channel))
        for (i in slidingOrbs.indices) {
            val ball = slidingOrbs[i]
            val p = windows.shifted(channel,checkNotNull(ball.rail).slot,ball.home)
            ball.home = p
            put(ball,p)
        }
    }

    private fun advanceIntake(dt: Float) {
        val batch = reserving ?: return
        if (!batch.advance(dt, ::scrub)) return
        reserving = null
        layoutTracks(launch = batch)
    }

    private fun finishScroll() {
        if (reserving != null) advanceIntake(Float.MAX_VALUE)
        // A lost pointer or a new grip finishes only the selected step.
        // Interrupting a five-row page stops at the nearest visible row.
        railStep?.let {
            railStep = null
            scrub(it.lane,it.target)
        }
        scrolling?.cancel()
        scrolling = null
        if (pagingTo != null) {
            pagingTo = null
            scrub(RailWindows.TIME,windows.position(RailWindows.TIME).roundToInt().toFloat())
        }
    }

    // Read native positions for detached PICO integration checks.
    internal fun projectionCue(expectedArgb: Int): LightCue {
        if (obscured) {
            check(!beam.selfEnabled && !ray.selfEnabled && !guide.selfEnabled)
            return LightCue(0f,0f,0f,cue.film)
        }
        check(ray.selfEnabled == (cue.ray > 0f) && beam.selfEnabled == (cue.fan > 0f))
        if (cue.ray > 0f) {
            val laser = filament.getBaseColor()
            check(laser.red == laser.green && laser.red == laser.blue)
        }
        val scale = beam.transform.scaleVector
        check(scale.x == 1f && scale.y == 1f && scale.z == 1f)
        if (cue.fan > 0f) {
            val graph = checkNotNull(beamLight)
            check(graph.valid && graph.getBlendingMode() == BlendingMode.ADD && !graph.getDepthWrite())
            check(graph.getParameter("energy", Float::class.javaObjectType) == fanAlpha)
            check(graph.getParameter("tint", Vector3::class.java) == ProjectionBeam.tint(expectedArgb))
            check(beamMesh?.valid == true)
        }
        return cue
    }

    internal fun railPosition(channel: Int) = windows.position(channel)
    internal fun railMaximum(channel: Int) = windows.maximum(channel)
    internal fun railAllocatedCount() = orbs.size + spare.size
    internal fun railCreatedCount() = createdOrbs
    internal fun railHasBottom(channel: Int) = checkNotNull(tracks).hasBottomAtRest(channel)

    internal fun railOpacity(key: String): Float? = orbs[key]?.let { ball ->
        if (!ball.root.selfEnabled) 0f else
            ball.root.components[OpacityControllerComponent::class.java]?.opacity ?: 1f
    }

    internal fun railSnapshot(): Map<String, StagePoint> {
        check(tracks != null && !closed)
        return orbs.mapValues { (_, ball) ->
            check(ball.root.valid)
            val p = ball.root.transform.position
            StagePoint(p.x / unit, p.y / unit, p.z / unit, ball.point.scale)
        }
    }

    internal fun turnTime(older: Boolean) {
        if (tracks == null || pinch != null || keyDown || swipe != null || paused) return
        val lane = RailWindows.TIME
        val prior = pagingTo
        if (prior == null) finishScroll() else scrolling?.cancel()
        val from = windows.position(lane)
        val target = windows.pageTarget(!older,prior ?: from)
        if (abs(target-from) < .002f) {
            pagingTo = null
            scrub(lane,target)
            onHint(windows.describe(lane))
            return
        }
        pagingTo = target
        scrolling = scope.launch {
            animateStage(380) { ms ->
                guard {
                    val t = (ms/380f).coerceIn(0f,1f)
                    scrub(lane,if (t >= 1f) target else from+(target-from)*t*t*(3f-2f*t))
                }
            }
            pagingTo = null
            onHint(windows.describe(lane))
        }
    }

    private fun available() = !closed && !paused && tracks != null && shelf?.allowBrush == true &&
        pinch == null && held == null && floating == null && railPress == null &&
        exchange == null && swipe == null && path.previewId == null && shelf?.choosing == false

    internal fun reviewDocked(): StageBall? = shelf?.docked?.let { id ->
        windows.item(id) ?: shelf?.extra?.takeIf { it.id == id }
    }

    internal fun palmTarget(key: PalmKey) = palm?.target(key)
    internal val palmPlacement get() = palm?.placement

    private fun activate(key: PalmKey, manage: Boolean) {
        if (!available()) return
        resetBrush()
        finishScroll()
        when (key) {
            PalmKey.LOAD -> {
                if (path.controls.center != null && !togglePlayer()) return
                if (manage) onManage() else onReload()
            }
            PalmKey.SHUFFLE -> pick(Pick.RANDOM)
            PalmKey.PLAYER -> togglePlayer()
            PalmKey.GUIDE -> {
                if (path.controls.center != null && !togglePlayer()) return
                onGuide()
            }
        }
    }

    /** Prefer physical joint contacts over a delayed Poke from the SDK.
     * The same latch owns a gaze pinch through its matching release. */
    internal fun startKey(hit: Entity?, pointer: PointerId, kind: InteractionKind) {
        if (!available() || (!kind.isOrbPinch && kind != InteractionKind.Poke)) return
        val keys = palm ?: return
        val key = keys.find(hit) ?: return
        if (keys.press.start(key,pointer,timeMs())) {
            resetBrush()
            resetDirect()
        }
    }

    internal fun endKey(pointer: PointerId, released: Boolean) {
        val press = palm?.press ?: return
        if (press.pointer != pointer) return
        if (released) press.finish(timeMs(),true,::activate) else press.reset()
    }

    internal fun controlSample(data: GripSample): Boolean {
        val keys = palm ?: return false
        if (!available()) {
            keys.hide()
            return false
        }
        val now = timeMs()
        val placement = if (shelf?.pointerOnly == true) PalmPlacement.pointerOnly else keys.pose.update(now,data)
        keys.draw(placement,now,path.detailsReady(shelf?.docked))
        if (placement == null) return false
        val tip = if (placement.side == 0f) null else data.hand(-placement.side)?.indexTip
        if (!keys.press.sample(now,placement,tip,::activate)) return false
        resetBrush()
        resetDirect()
        return true
    }

    private fun pick(mode: Pick) {
        val state = shelf ?: return
        if (!available() || keyDown) return
        if (reserving != null) {
            onHint("等新球落稳后再选")
            return
        }
        val id = state.docked
        val next = when {
            mode == Pick.RANDOM -> shuffle.take(state.page,id)?.let(windows::item)
            id != null -> windows.neighbour(id,true,mode == Pick.LATER)
            mode == Pick.LATER -> state.page.lastOrNull { !it.missing }
            else -> state.page.firstOrNull { !it.missing }
        }
        if (next == null) {
            onHint(if (id == null) "暂时没有可放映的回忆，先载入照片和视频" else "相册里只有这一颗可放映的球")
            return
        }
        resetBrush()
        finishNudge()
        finishScroll()
        val lane = RailWindows.TIME
        if (id == null) {
            // Expose the real rail entity before seating the first selection.
            if (windows.reveal(next.id,lane)) layoutTracks(moving = lane)
            onPlay(next.id)
        } else {
            val seated = orbs[id] ?: return
            cancelReturn(seated)
            beginSwap(seated,next,lane,if (mode == Pick.EARLIER) BrushDirection.LEFT else BrushDirection.RIGHT)
        }
    }

    // Priority is independent of the traversal order of animation callbacks.
    // A returning orb must not blink behind a stationary neighbour halfway
    // home. Only the hand and projector get priority over a moving orb.
    private fun separate(refreshRack: Boolean = true) {
        positionsChanged = false
        val active = held ?: pinch?.ball
        val seated = orbs[shelf?.docked]
        inFront.clear()
        if (tracks != null) {
            // A travelling hand can cross several silhouettes in a single
            // frame. The glass depth cores occlude the rack naturally. Never
            // disable a neighbour just because its projection touches the hand.
            active?.visibility(1f)
            if (seated != null && seated !== active)
                // The depth cores resolve contact. Fading the old sphere on
                // silhouette overlap would make it vanish before the push.
                seated.visibility(1f)
            // Only layout changes can introduce a recycled (hidden) root
            // or change seat ownership. During motion only the seat can fade.
            if (refreshRack) for (orb in orbs.values)
                if (orb !== seated && orb !== active) orb.visibility(if (orb.point.scale < .002f) 0f else 1f)
            return
        }
        if (active != null) {
            active.visibility(1f)
            inFront.add(active)
        }
        if (seated != null && seated !== active) yieldToFront(seated)
        for (orb in orbs.values) if (orb !== active && orb !== seated && orb.returning != null) yieldToFront(orb)
        for (orb in orbs.values) if (orb !== active && orb !== seated && orb.returning == null) yieldToFront(orb)
        inFront.clear()
    }

    private fun yieldToFront(orb: Orb) {
        var opacity = 1f
        for (i in inFront.indices) {
            opacity = min(opacity, OrbSpacing.opacity(orb.point, inFront[i].point))
            if (opacity == 0f) break
        }
        orb.visibility(opacity)
        if (opacity > 0f) inFront.add(orb)
    }

    private fun arrangeCabinet() {
        val state = shelf ?: return
        cabinet?.update(state.stored.mapNotNullTo(mutableSetOf()) { it.slot },
            state.choosing || held != null, hover, orbs[state.selected]?.item?.slot)
    }

    private fun illuminate() {
        val state = shelf ?: return
        val seated = orbs[state.docked]?.takeUnless { it === held }
        path.seat(seated?.item?.id, seated?.glass)
        val tone = held?.item?.argb ?: orbs[state.docked]?.item?.argb
            ?: orbs[state.selected]?.item?.argb ?: 0xffe5ae72.toInt()
        val active = held ?: orbs[state.docked]
        // The luminous column itself is the only drop affordance.
        guide.zoom(if (inside) .91f else 1f)
        guideLight.setBaseColor(rgb(when {
            inside -> 0xd7ffff
            held != null -> 0x78ecff
            else -> 0x69cfe8
        }, when {
            inside -> 1.0f
            held != null -> .68f
            active != null -> .29f
            else -> .42f
        }))
        spill.enabled = active != null
        if (active != null) {
            light.color = rgb(tone)
            val p = active.point
            spill.transform.setPosition(v(p.x, p.y, p.z))
        }
        display(cue)
    }

    private var litOrb: Orb? = null
    private var transmission = 0f
    private var fanAlpha = -1f
    private var beamTone: Int? = null
    private var rayAlpha = -1f

    private fun transmit(value: LightCue) {
        val amount = value.core
        val seated = orbs[shelf?.docked]?.takeIf {
            amount > 0f && it !== held && exchange?.ejected != true
        }
        if (seated !== litOrb) {
            val rest = Vector4(0f, 0f, 1f, 0f)
            litOrb?.let {
                it.glass.animate(rest)
                path.animateMovie?.invoke(it.item.id, rest)
            }
            litOrb = seated
            transmission = 0f
        }
        val glow = amount * projectionGain
        if (seated != null && glow != transmission) {
            val light = Vector4(0f, -glow, 1f, 0f)
            seated.glass.animate(light)
            path.animateMovie?.invoke(seated.item.id, light)
            transmission = glow
        }
    }

    private fun display(value: LightCue) {
        transmit(value)
        val previous = cue
        cue = value
        // The cone is cut to the stationary glass. Suppress its actual
        // volumes on the very frame the sphere moves, not just the tint.
        val hidden = obscured
        val f = if (hidden) 0f else value.ray
        val pressure = projectionGain
        if (guide.selfEnabled == hidden) guide.enabled = !hidden
        if (ray.selfEnabled != (f > 0f)) ray.enabled = f > 0f
        if (f > 0f && f != previous.ray) ray.zoom(f.coerceAtLeast(.001f))
        val strength = if (f > 0f) pressure * (.78f + .18f * value.core) else 0f
        if (f > 0f && strength != rayAlpha) filament.setBaseColor(rgb(0xffffff, strength))
        rayAlpha = strength
        // Let the filament and the point light illuminate the slot. A persistent
        // camera-facing flare would cover the shell and flatten its reflections.
        if (spill.selfEnabled) light.intensity = if (hidden) 0f else if (held != null) 14f else 10f + 48f * value.core * pressure
        val fan = !hidden && value.fan > 0f
        if (beam.selfEnabled != fan) beam.enabled = fan
        if (fan) {
            // A second ball can be in the hand while the old film fades.
            // Only the seated glass filters the outgoing light.
            val tone = orbs[shelf?.docked]?.item?.argb ?: MemoryTone.CLEAR
            if (tone != beamTone) {
                beamLight?.setParameter("tint", ProjectionBeam.tint(tone))
                beamTone = tone
            }
            // The whole volume lights at once. No expanding mesh or contact
            // with the image plane, even during a partial replacement.
            val alpha = value.coneEnergy(pressure)
            if (alpha != fanAlpha) {
                beamLight?.setParameter("energy", alpha)
                fanAlpha = alpha
            }
        } else fanAlpha = -1f
    }

    private fun restoreProjection() {
        projection?.cancel()
        if (shelf?.docked == null && held != null && held?.item?.id == path.previewId)
            path.animateReveal(0f)
        else path.open()
        display(ProjectionOptics.cue(if (shelf?.docked == null) 0 else ProjectionOptics.DURATION_MS))
    }

    // A suspended Stage can stop its Compose frame clock in the middle of a drop.
    // Commit the final pose even when the last frame never arrives. A cancelled
    // grab still cancels its job and must never change a newer selection.
    private suspend fun animateStage(duration: Int, draw: (Int) -> Unit) {
        val started = SystemClock.uptimeMillis()
        withTimeoutOrNull(duration + 120L) {
            while (!closed) {
                withFrameNanos { }
                val elapsed = SystemClock.uptimeMillis() - started
                if (elapsed >= duration) break
                draw(elapsed.toInt())
            }
        }
        if (!closed) draw(duration)
    }

    private fun project(ball: Orb) {
        projection?.cancel()
        val id = ball.item.id
        path.animateReveal(0f)
        display(ProjectionOptics.cue(0))
        projection = scope.launch {
            // Seating distance varies. Start the 292 ms reveal on physical
            // arrival, with no fixed pause for a drop right at the socket.
            withTimeoutOrNull(420L) {
                while (ball.returning?.to == socket && !closed) withFrameNanos { }
            }
            animateStage(ProjectionOptics.DURATION_MS) { ms ->
                if (shelf?.docked == id && held !== ball) {
                    val value = ProjectionOptics.cue(ms)
                    guard {
                        display(value)
                        if (value.film > 0f) path.animateReveal(value.film)
                    }
                }
            }
        }
    }

    private fun find(hit: Entity?): Orb? = if (closed || hit == null) null else
        byEntity[hit.id]?.takeIf { it.opacity > 0f }

    fun accepts(hit: Entity?): Boolean = when {
        shelf?.guideOpen == true -> false
        // Leave the card and keyboard free to receive taps, even when a
        // shelf or another orb is directly behind the panel.
        floating != null -> palette?.find(hit) != null || (held != null && find(hit) === held)
        shelf?.choosing == true -> cabinet?.find(hit) != null
        else -> palm?.find(hit) != null || find(hit) != null || palette?.find(hit) != null || tracks?.hit(hit) != null
    }

    private fun sample() = root?.let(tracking) ?: GripSample()

    private fun resetDirect() {
        leftPinch.reset()
        rightPinch.reset()
    }

    fun pollDirect(provider: GripTracking) {
        val group = root ?: return
        if (paused || tracks == null || held != null || shelf?.guideOpen == true) {
            palm?.hide()
            return
        }
        // Without joint permission use only the same native pointer
        // targets. Do not request hand data or render a second button bar.
        if (shelf?.pointerOnly == true) {
            controlSample(GripSample())
            return
        }
        val actual = provider.controls(group)
        // A replay supplies joints only. Preserve the real viewer for hand tracking.
        val data = path.controls.driver?.sample?.copy(view=actual.view) ?: actual
        if (swipe != null) {
            // Keep the menu attached while a random selection is in flight.
            // No second selection can be captured before the handoff.
            palm?.let { keys ->
                val now = timeMs()
                keys.draw(keys.pose.update(now,data),now,detailsEnabled = false)
            }
            return
        }
        if (controlSample(data) || orbs.isEmpty()) return
        val canBrush = brushTarget() != null
        // Let a closing thumb and forefinger take ownership before evaluating
        // the trajectory. An open palm needs neither a gaze hit nor a Poke.
        if (!directSample(data) && canBrush && !projectorSample(data)) brushSample(data)
    }

    // Both entry points use the same world-locked surface. No second orbit,
    // attachment, media player or input owner is created over the socket.
    private fun togglePlayer(): Boolean {
        if (path.controls.center != null) {
            val id = shelf?.docked
            if (id != null && notes?.finishPanel(id) == false) return false
        }
        return path.toggleDetails(shelf?.docked,socket)
    }

    private fun openProjectedEditor(ball: Orb): Boolean {
        if (ball !== brushTarget() || nudge != null || keyDown) return false
        resetBrush()
        projectorTap.reset(timeMs(),350L)
        return togglePlayer()
    }

    internal fun projectorSample(data: GripSample): Boolean {
        if (closed || paused || notes == null || swipe != null) return false
        val ball = brushTarget() ?: return false
        return projectorTap.touch(data,socket,timeMs()) && openProjectedEditor(ball)
    }

    private fun brushTarget(): Orb? {
        val state = shelf ?: return null
        if (paused || closed || !state.tracks || !state.allowBrush || state.choosing ||
            held != null || pinch != null || floating != null || exchange != null ||
            swipe != null || railPress != null || keyDown || path.previewId != null ||
            cue.film < 1f || timeMs() < brushAfter) return null
        return orbs[state.docked]?.takeIf { it.returning == null }
    }

    private fun resetBrush() {
        brush.reset()
        val displaced = nudge
        nudge = null
        if (displaced != null && displaced === orbs[shelf?.docked]) {
            settle(displaced,socket)
            springBack = displaced.takeIf { it.returning != null }
            if (springBack == null) path.dimWall(null)
            display(cue)
        }
    }

    private fun finishNudge() {
        if (springBack == null) return
        springBack = null
        path.dimWall(null)
        display(cue)
    }

    internal fun brushSample(data: GripSample) {
        val seated = brushTarget() ?: return
        val now = timeMs()
        val stroke = brush.update(now,data,socket)
        val shift = brush.offset
        if (shift.x != 0f || shift.y != 0f || shift.z != 0f) {
            nudge = seated
            put(seated,StagePoint(socket.x+shift.x,socket.y+shift.y,socket.z+shift.z))
        } else if (nudge != null && stroke == null) {
            resetBrush()
        }
        if (nudge != null) {
            path.dimWall(seated.item.id,nudgeOpacity(seated.point,socket))
            display(cue)
        }
        if (stroke == null) return
        val id = seated.item.id
        val next = windows.neighbour(id,stroke.horizontal,stroke.newer)
        if (next == null) {
            resetBrush()
            onHint(if (stroke.horizontal) "相册里只有这一颗可放映的球" else "这一列只有一颗可放映的球，试试左右拨")
            return
        }
        val lane = if (stroke.horizontal) RailWindows.TIME else windows.colourLane(next)
        beginSwap(seated,next,lane,stroke)
    }

    private fun beginSwap(seated: Orb, next: StageBall, lane: Int, stroke: BrushDirection) {
        val id = seated.item.id
        projection?.cancel()
        brushAfter = timeMs() + 660L
        nudge = null
        swipe = BrushExchange(id,next.id,lane,stroke,seated.point,socket,path.wallOpacity(id))
        display(cue)
        path.gripActive = true
        resetDirect()
        feedback.contact(seated.root)
        finishScroll()
        if (windows.reveal(next.id,lane)) layoutTracks(moving = lane)
        scheduleMotion()
    }

    private fun advanceBrush(dt: Float) {
        val swap = swipe ?: return
        val ball = orbs[swap.outgoing] ?: return
        if (swap.complete) return // Waiting for the committed Compose snapshot.
        put(ball,swap.advance(dt))
        path.dimWall(swap.outgoing,swap.opacity)
        display(cue)
        if (!swap.complete) return
        if (windows.item(swap.incoming)?.missing != false || !onPlay(swap.incoming)) cancelBrush()
    }

    private fun cancelBrush() {
        resetBrush()
        val swap = swipe ?: return
        swipe = null
        path.gripActive = false
        path.dimWall(null)
        orbs[swap.outgoing]?.let { settle(it,socket) }
        display(cue)
    }

    // Transfer the actual model from the requested rack to the decoder key.
    // Keep the other copy a poster throughout. No simulated grip or preview.
    private fun startHandoff(swap: BrushExchange) {
        val id = swap.incoming
        val colour = RailSpot.colourKey(id)
        val source = if (swap.lane == RailWindows.TIME) id else colour
        val ball = orbs[source] ?: media(id) ?: return
        cancelReturn(ball)
        orbs.remove(id)?.takeIf { it !== ball }?.let(::retire)
        orbs.remove(colour)?.takeIf { it !== ball }?.let(::retire)
        orbs[id] = ball
        ball.rail = null
        orbs[swap.outgoing]?.let { old ->
            old.glass.showMovie(false)
            old.channel = swap.lane
        }
    }

    private fun nearestBall(point: StagePoint): Pair<String,Float>? {
        var best = DirectPinch.TOUCH * DirectPinch.TOUCH
        var key: String? = null
        for ((address,ball) in orbs) {
            if (floating != null && ball !== held) continue
            if (ball.opacity <= 0f || ball.point.scale < .95f) continue
            val d = StageGeometry.distanceSquared(point,ball.point)
            if (d < best) {
                best = d
                key = address
            }
        }
        return key?.let { it to best }
    }

    // This path never requires gaze, a hit on a particular entity, or a
    // pointer Up. Only a fresh closing edge within one ball is eligible.
    internal fun directSample(data: GripSample, sdkPinch: Boolean = false): Boolean {
        if (paused || closed || tracks == null || swipe != null || (held != null && floating == null)) return false
        val left = leftPinch.close(data.left,sdkPinch)
        val right = rightPinch.close(data.right,sdkPinch)
        if (!left && !right) return false
        if (railPress != null || keyDown || shelf?.choosing == true ||
            floating?.ready(timeMs()) == false) return false
        val a = if (left) data.left?.let { nearestBall(it.pinch) } else null
        val b = if (right) data.right?.let { nearestBall(it.pinch) } else null
        val (address,side) = when {
            a == null && b == null -> return false
            a != null && (b == null || a.second <= b.second) -> a.first to -1f
            else -> checkNotNull(b).first to 1f
        }
        val hand = data.hand(side) ?: return false
        // A gaze event may have started the tap timer a frame before the
        // fingers met. It cannot own a second ball or start scrolling now.
        if (pinch != null) forgetPinch()
        pressBall(address,null,InteractionKind.DirectPinch,hand.pinch,hand.pinch,side)
        return pinch?.directRelease != null
    }

    fun interruptHands(suspended: Boolean = paused) {
        resetDirect()
        paused = suspended
        projectorTap.reset(timeMs(),260L)
        path.controls.hide()
        cancelBrush()
        cancelPointer()
        if (!paused && root != null) scheduleMotion()
    }

    fun pointer(event: SpatialPointerInfo) {
        if (paused || swipe != null || shelf?.guideOpen == true) return
        if (keyDown || palm?.find(event.targetedEntity) != null) {
            if (event.isDownEvent()) startKey(event.targetedEntity,event.pointerId,event.kind)
            else if (!event.pressed) endKey(event.pointerId,event.isUpEvent())
            return
        }
        if (event.isDownEvent() && event.kind.isOrbPinch && pinch == null &&
            railPress == null && !keyDown && tracks != null &&
            palette?.find(event.targetedEntity) == null && directSample(sample(),sdkPinch = true)) return
        if (floating != null) {
            // Ignore both the old hand's Up and the pointer that opened the
            // palette. Only a fresh pinch on this exact sphere can resume it.
            if (event.isDownEvent() && (event.kind.isOrbPinch || event.kind == InteractionKind.Poke)) {
                val tone = palette?.find(event.targetedEntity)
                if (tone != null) selectFloating(tone)
                else if (event.kind.isOrbPinch && find(event.targetedEntity) === held) {
                    val ball = held ?: return
                    pressBall(ball.item.id,event.pointerId,event.kind,
                        localPoint(event.position3D) ?: ball.point,device(event))
                }
            }
            return
        }
        val drag = railPress
        if (drag != null) {
            if (event.pointerId != drag.pointer) return
            val channel = drag.scrub.channel
            if (!event.pressed) {
                railPress = null
                path.gripActive = false
                if (channel >= RailWindows.PAGE_UP) {
                    if (event.isUpEvent()) turnTime(channel == RailWindows.PAGE_DOWN)
                } else if (event.isUpEvent()) {
                    // No inertial travel after release, even on a fast flick.
                    onHint(windows.describe(channel,railStep?.target ?: windows.position(channel)))
                } else {
                    finishScroll()
                }
            } else if (channel < RailWindows.PAGE_UP) {
                val y = if (drag.deviceOffset == null) localPoint(event.position3D)?.y else {
                    val raw = event.inputDevicePose.rawPosition
                    if (raw == Offset3D.Zero) null else raw.y / unit + drag.deviceOffset
                }
                if (y != null && y.isFinite()) dragRail(drag.scrub,y)
            }
            return
        }
        val owner = pinch
        if (owner != null && event.isDownEvent()) {
            if (event.kind == InteractionKind.Poke && find(event.targetedEntity) === owner.ball)
                checkOffhandTap(owner, sample())
            return
        }
        // A Poke Up may reuse the pointer ID of a still-closed pinch.
        if (owner != null && (event.kind == InteractionKind.Poke ||
            event.pointerId != owner.id || owner.release.detached)) return
        slotPress?.let { (id, slot) ->
            if (event.pointerId == id && !event.pressed) {
                slotPress = null
                val state = shelf
                if (event.isUpEvent() && state?.choosing == true && state.selected != null)
                    onPlace(state.selected, slot)
            }
            return
        }
        if (event.isDownEvent()) {
            if (pinch != null) return
            if (shelf?.choosing == true) {
                cabinet?.find(event.targetedEntity)?.let { slot -> slotPress = event.pointerId to slot }
                return
            }
            val channel = tracks?.hit(event.targetedEntity)
            val raw = device(event)
            if (channel != null) {
                if (!event.kind.isOrbPinch && (event.kind != InteractionKind.Poke || channel < RailWindows.PAGE_UP)) return
                val intersection = localPoint(event.position3D)
                val slot = tracks?.isSlot(event.targetedEntity) == true
                val handle = tracks?.isHandle(event.targetedEntity) == true
                // A transparent runner has a wide drag collider behind the
                // glass. A native direct hit inside a bead takes precedence,
                // even if no skeleton is available. Leave handles alone.
                if (event.kind == InteractionKind.DirectPinch && !slot && !handle &&
                    channel in 0..RailWindows.TIME) {
                    val at = raw ?: intersection
                    val near = at?.let(::nearestBall)
                    if (near != null) {
                        pressBall(near.first,event.pointerId,event.kind,at,raw)
                        return
                    }
                }
                val p = raw ?: intersection ?: if (channel >= RailWindows.PAGE_UP) socket else return
                beginScroll(event,channel,p,raw != null,thumb = handle || slot,
                    slotY = if (slot) intersection?.y else null)
                return
            }
            val ball = find(event.targetedEntity) ?: return
            val down = localPoint(event.position3D) ?: ball.point
            val address = if (ball.channel in 0 until RailWindows.TIME && ball.item.id != shelf?.docked) RailSpot.colourKey(ball.item.id) else ball.item.id
            pressBall(address,event.pointerId,event.kind,down,raw)
            return
        }
        val grab = pinch?.takeIf { it.id == event.pointerId } ?: return
        if (!event.pressed) {
            endPress(event.pointerId,event.isUpEvent())
            return
        }
        if (!event.kind.isOrbPinch) return
        val hand = device(event)
        val current = if (hand == null && !grab.contact.tracked) localPoint(event.position3D) else null
        // During the short pinch threshold a vertical motion scrolls just
        // the targeted lane. Direct grips always keep their original target.
        val lane = grab.ball.channel
        val canScroll = held == null && grab.indirect && lane in 0..RailWindows.TIME &&
            grab.ball.item.id != shelf?.docked && windows.maximum(lane) > 0
        if (canScroll) {
            val at = if (grab.usesDevice) hand else localPoint(event.position3D)
            val origin = grab.firstPoint
            if (origin != null && at != null) {
                val dy = abs(at.y-origin.y)
                val dxz = abs(at.x-origin.x) + abs(at.z-origin.z)
                if (dy > (if (grab.usesDevice) 15f else 28f) && dy > 1.22f*dxz) {
                    forgetPinch()
                    val press = beginScroll(event,lane,at,grab.usesDevice,down=origin)
                    dragRail(press.scrub,at.y)
                    return
                }
            }
        }
        val moved = grab.contact.input(current, hand)
        if (canScroll) return
        if (held == null && moved) start(grab)
    }

    fun pressBall(id: String, pointer: PointerId, kind: InteractionKind, down: StagePoint, raw: StagePoint?) =
        pressBall(id,pointer,kind,down,raw,null)

    private fun pressBall(id: String, pointer: PointerId?, kind: InteractionKind, down: StagePoint,
                          raw: StagePoint?, physicalSide: Float?) {
        if (closed || paused || swipe != null) return
        if (railPress != null || keyDown) return
        if (tracks != null) finishScroll()
        val ball = orbs[id] ?: return
        if (kind == InteractionKind.Poke && id == shelf?.docked && ball === brushTarget()) {
            val hands = sample()
            if (projectorTap.poke(hands,socket,timeMs())) openProjectedEditor(ball)
            return
        }
        val frozen = floating
        if (frozen != null) {
            if (!kind.isOrbPinch || ball !== held || !frozen.ready(timeMs())) return
            if (notes?.takeBack(frozen.id) == false) return
            notes?.unpin(frozen.id)
            floating = null
            palette?.hide { ball.point }
            val indirect = kind == InteractionKind.GazePinch
            val contact = RimContact(down, if (indirect) StageGeometry.inHand(ball.point,true) else down,
                raw, sample(),physicalSide)
            val next = Pinch(pointer,ball,indirect,contact,
                physicalSide?.let { DirectRelease(timeMs(),0L) })
            next.from = ball.point
            next.usesDevice = raw != null
            next.firstPoint = raw ?: down
            pinch = next
            path.gripActive = true
            if (!indirect) moveHeld(next, contact.target)
            feedback.grab(id,ball.root,ball.glass,indirect)
            illuminate()
            scheduleMotion()
            return
        }
        pinch?.let {
            if (it.ball === ball && kind == InteractionKind.Poke) checkOffhandTap(it, sample())
            return
        }
        // Only a pinch can own a ball. Poking with the free hand remains
        // available for the colour palette of an already held ball.
        if (!kind.isOrbPinch) return
        palm?.hide()
        resetBrush()
        finishNudge()
        val indirect = kind == InteractionKind.GazePinch
        val initial = if (indirect) StageGeometry.inHand(ball.point, true) else down
        val tapMs = if (ball.item.id == shelf?.docked) 205L else 185L
        val instant = !indirect && tracks != null
        val grab = Pinch(pointer,ball,indirect,RimContact(down,initial,raw,sample(),physicalSide),
            physicalSide?.let { DirectRelease(timeMs(),tapMs) },
            if (instant && pointer != null) timeMs()+tapMs else 0L)
        grab.usesDevice = raw != null
        grab.firstPoint = raw ?: down
        pinch = grab
        path.gripActive = true
        if (instant) {
            start(grab)
            return
        }
        grab.pending = scope.launch {
            delay(tapMs)
            guard { if (pinch === grab && held == null && !paused) start(grab) }
        }
    }

    // Both a PICO poke and the per-frame fingertip sample use this gate.
    // A new Pinch always starts with an empty approach history.
    private fun checkOffhandTap(grab: Pinch, data: GripSample) {
        if (grab !== pinch || !grab.arrived || held !== grab.ball || floating != null) return
        val arc = palette ?: return
        val ball = grab.ball
        val grip = grab.contact
        if (!grab.tap.touches(grip.lockedSide, data, ball.point, timeMs())) return
        val id = ball.item.id
        // Capture this pose before releasing either pointer, including cases
        // where PICO reports both hands with one pointer id.
        val selected = MemoryTone.entries.firstOrNull { it.argb == ball.item.argb }
        val orbit = PaletteArc(ball.point,grip.handSide,grip.view)
        resetDirect()
        floating = FloatingSelection(id,timeMs())
        grab.pending?.cancel()
        pinch = null
        path.gripActive = false
        inside = false
        hover = null
        contactPoint = null
        cancelReturn(ball)
        feedback.pin()
        arc.show(orbit,selected)
        notes?.pin(id,orbit,arc::editing)
        illuminate()
    }

    private fun selectFloating(tone: MemoryTone) {
        val frozen = floating ?: return
        if (notes?.editingId == frozen.id) return
        if (frozen.choose(timeMs()) && onHeldTone(frozen.id,tone)) palette?.select(tone)
    }

    private fun updateFloating() {
        val frozen = floating ?: return
        val arc = palette ?: return
        val hands = sample()
        if (directSample(hands)) return
        val left = hands.left?.indexTip
        val right = hands.right?.indexTip
        val key = frozen.contact(left?.let(arc::near), right?.let(arc::near), arc.interactive)
        if (key != null) selectFloating(key)
    }

    private fun ownerActive(grab: Pinch, data: GripSample, now: Long): Boolean? {
        val side = grab.contact.lockedSide ?: return null
        val other = data.hand(-side)?.indexTip
        if (paletteVisible || (other != null && StageGeometry.distanceSquared(other,grab.ball.point) < 155f * 155f))
            grab.release.otherTouch(now)
        return data.hand(side)?.active
    }

    fun endPress(pointer: PointerId, released: Boolean) {
        val grab = pinch?.takeIf { it.id == pointer } ?: return
        if (held == null) {
            forgetPinch()
            if (released) {
                if (grab.ball.item.id == shelf?.docked) {
                    // Gaze is the remote equivalent of an index tap. A
                    // direct short pinch still ejects the projected ball.
                    if (grab.indirect && notes != null) openProjectedEditor(grab.ball)
                    else onEject()
                } else {
                    notes?.railSource = grab.ball.point
                    onTap(grab.ball.item.id)
                }
            }
            return
        }
        val now = timeMs()
        val active = ownerActive(grab, sample(), now)
        if (released && now < grab.tapUntil && active != true && !grab.contact.dragged) {
            shortDirectTap(grab)
            return
        }
        finishGrip(grab.release.end(now, released, grab.contact.lockedSide != null, active))
    }

    // Direct pinches clear the hand immediately. Keep the old short-tap
    // command only when the fingers open quickly without moving the grip.
    private fun shortDirectTap(grab: Pinch) {
        val id = grab.ball.item.id
        if (id == shelf?.docked) {
            forgetPinch()
            onEject()
        } else {
            notes?.railSource = grab.from
            release(cancel = true)
            onTap(id)
        }
    }

    private fun finishGrip(decision: GripRelease.Decision) {
        if (decision != GripRelease.Decision.KEEP) release(cancel = decision == GripRelease.Decision.CANCEL)
    }

    private fun localPoint(raw: Offset3D): StagePoint? {
        val view = content ?: return null
        val height = shelf?.eyeHeight ?: return null
        if (!raw.x.isFinite() || !raw.y.isFinite() || !raw.z.isFinite()) return null
        val p = view.convertPosition(Vector3(raw.x, raw.y, raw.z),
            ViewCoordinateSpace.Local, view.localSpatialCoordinateSpace)
        if (!p.x.isFinite() || !p.y.isFinite() || !p.z.isFinite()) return null
        return StagePoint(p.x / unit, (p.y - height) / unit, p.z / unit)
    }

    private fun device(event: SpatialPointerInfo): StagePoint? {
        val raw = event.inputDevicePose.rawPosition
        if (raw == Offset3D.Zero) return null
        val height = shelf?.eyeHeight ?: return null
        // A missing pose is zero. Accept metre positions in the reachable
        // stage volume or a valid pose converted from view coordinates.
        val p = if (raw.z in -1.1f.. .10f && abs(raw.x) <= 1f) {
            val y = if (raw.y > .4f) raw.y - height else raw.y
            StagePoint(raw.x / unit, y / unit, raw.z / unit)
        } else localPoint(raw) ?: return null
        // Only limit the centre after constructing the tangent offset.
        return StageGeometry.trackedDevice(p)
    }

    private fun start(grab: Pinch) {
        grab.pending?.cancel()
        val ball = grab.ball
        if (path.controls.center != null) {
            val id = shelf?.docked
            if (id != null && notes?.finishPanel(id) == false) {
                forgetPinch()
                return
            }
            path.controls.hide()
            projectorTap.reset(timeMs(),350L)
        }
        held = ball
        if (tracks != null) {
            val id = ball.item.id
            val twin = RailSpot.colourKey(id)
            // The object that was actually pinched becomes the media owner.
            // Remove the other representation before handing its ID to the decoder.
            orbs.remove(id)?.takeIf { it !== ball }?.let(::retire)
            orbs.remove(twin)?.takeIf { it !== ball }?.let(::retire)
            orbs[id] = ball
            layoutTracks()
        }
        inside = ball.item.id == shelf?.docked
        cancelReturn(ball)
        val keepFilm = shelf?.docked != null && !inside
        if (!keepFilm) {
            projection?.cancel()
            display(ProjectionOptics.cue(0))
        }
        onSelect(ball.item.id)
        arrangeCabinet()
        val grip = grab.contact
        grip.resolve(sample())
        grab.from = ball.point
        if (!grab.indirect) moveHeld(grab, grip.target)
        // Begin decoding on acquisition, even during the flight to the fingers.
        path.take(ball.item.id, ball.point, keepWall = keepFilm)
        feedback.grab(ball.item.id, ball.root, ball.glass, grab.indirect)
        separate()
        illuminate()
        scheduleMotion()
    }

    private fun moveHeld(grab: Pinch, targetPoint: StagePoint) {
        val point = if (!grab.indirect && tracks != null && RackClearance.nearRack(targetPoint)) {
            rackClearance.begin()
            for (other in orbs.values) {
                if (other === grab.ball || other.rail == null) continue
                rackClearance.include(other.point,targetPoint)
                if (other.home != other.point) rackClearance.include(other.home,targetPoint)
            }
            rackClearance.adjust(targetPoint,grab.contact)
        } else targetPoint
        put(grab.ball, point)
        val canPlace = grab.contact.dragged
        val ray = grab.indirect && !grab.contact.tracked
        val caught = if (!canPlace) grab.ball.item.id == shelf?.docked
            else StageGeometry.catches(point, socket, inside, allowRay = ray, wide = tracks != null)
        val target = if (tracks != null || caught || !canPlace) null else CabinetGeometry.nearby(point, grab.indirect)
            ?.takeIf { slot -> shelf?.stored?.none { it.slot == slot && it.id != grab.ball.item.id } == true }
        if (hover != target) {
            hover = target
            arrangeCabinet()
        }
        if (caught != inside) {
            inside = caught
            illuminate()
        }
        val seated = orbs[shelf?.docked] ?: return
        if (seated === grab.ball || seated.returning != null) return
        contactPoint = SocketExchange.contact(point, socket, canPlace, ray)
        if (contactPoint != null && exchange == null) {
            exchange = SocketExchange(seated.item.id, socket)
            feedback.contact(seated.root)
        }
    }

    private var contactPoint: StagePoint? = null

    private fun updateMotion(dt: Float) {
        if (paused) return
        advanceIntake(dt)
        railStep?.let { step ->
            scrub(step.lane,step.advance(dt))
            if (step.complete) railStep = null
        }
        if (dynamics.active) {
            val odd = windows.position(RailWindows.TIME).toInt() % 2 != 0
            val swapped = shelf?.swapped == true
            dynamics.advance(dt, { body ->
                val ball = orbs[body.key]
                if (ball?.rail === body) {
                    val p = if (body.moving) body.point(odd,swapped,windows.slide(body.lane)) else ball.home
                    put(ball,p)
                    if (body.moving && p.scale > .5f && body.lane == RailWindows.TIME)
                        feedback.roll(ball.root, body)
                    ball.visibility(if (p.scale < .002f) 0f else 1f)
                }
            }, { key -> orbs[key]?.let { feedback.contact(it.root) } })
        }
        val grab = pinch
        if (grab != null && held === grab.ball) updateGrab(grab,dt)
        else if (floating != null) updateFloating()
        exchange?.let { flight ->
            val old = orbs[flight.id]
            if (old == null || old === held || flight.id != shelf?.docked) {
                exchange = null
            } else if (!flight.ejected) {
                put(old, flight.advance(contactPoint, dt))
                path.dimWall(flight.id, flight.opacity)
                if (flight.atRest) exchange = null
                display(cue)
                if (flight.ejected) {
                    // Latch before notifying the owner: sync may run now or
                    // on the next Compose frame. Never release the new grip.
                    projection?.cancel()
                    contactPoint = null
                    path.animateReveal(0f)
                    onEject()
                }
            }
        }
        advanceBrush(dt)
        if (returningOrbs.isNotEmpty()) {
            val pending = returningOrbs.iterator()
            while (pending.hasNext()) {
                val ball = pending.next()
                val flight = checkNotNull(ball.returning)
                put(ball, flight.advance(dt))
                if (ball === springBack) {
                    if (flight.complete) finishNudge()
                    else path.dimWall(ball.item.id,nudgeOpacity(ball.point,socket))
                }
                if (flight.complete) {
                    pending.remove()
                    ball.returning = null
                    if (departing.remove(ball)) {
                        byEntity[ball.root.id] = ball
                        retire(ball)
                    } else if (tracks != null && (flight.to != socket || flight.approach != null) && ball !== held)
                        feedback.contact(ball.root)
                }
            }
        }
        if (positionsChanged) separate(refreshRack=false)
    }

    private fun updateGrab(grab: Pinch, dt: Float) {
        val data = sample()
        val now = timeMs()
        val active = ownerActive(grab,data,now)
        val direct = grab.directRelease
        val action = direct?.step(now,active) ?: grab.release.step(now,active)
        if (action != GripRelease.Decision.KEEP) {
            if (action == GripRelease.Decision.DROP && direct?.short == true && !grab.contact.dragged) {
                shortDirectTap(grab)
                return
            }
            finishGrip(action)
            return
        }
        val grip = grab.contact
        grip.resolve(data)
        grab.travelMs += dt
        val t = if (grab.indirect) (grab.travelMs / 232f).coerceAtMost(1f) else 1f
        val p = if (t >= 1f) grip.target else
            RimGrip.flight(grab.from, grip.anchor, grip.target, t, grip.view, grip.body)
        if (t < .78f) put(grab.ball, p) else {
            moveHeld(grab, p)
            if (!grab.arrived) {
                grab.arrived = true
                feedback.arrive(grab.ball.item.id)
            }
            checkOffhandTap(grab, data)
        }
    }

    private var positionsChanged = false

    // Independent coroutines used to solve all pairwise collisions once for
    // EACH returning ball. Apply every transform first, then resolve once.
    private fun scheduleMotion() {
        if (motionClock?.isActive == true) return
        motionClock = scope.launch {
            val frame = ShelfClock()
            while (!closed && !paused && (held != null || exchange != null || swipe != null || reserving != null ||
                railStep != null || dynamics.active || returningOrbs.isNotEmpty())) {
                val dt = withFrameNanos { frame.step(it) }
                guard { updateMotion(dt) }
            }
        }
    }

    private fun forgetPinch(commit: Boolean = false) {
        resetDirect()
        floating?.let { notes?.unpin(it.id) }
        floating = null
        pinch?.pending?.cancel()
        pinch = null
        path.gripActive = false
        palette?.hide()
        if (held != null) feedback.release()
        held = null
        inside = false
        hover = null
        slotPress = null
        contactPoint = null
        if (commit) {
            // The rail will assign the outgoing ball its current slot in
            // sync(). Start from the real contact pose, even on a half push.
            exchange = null
        }
        if (!closed) separate()
        arrangeCabinet()
    }

    fun cancelPointer() {
        palm?.hide()
        railPress = null
        finishScroll()
        if (floating != null) return
        if (held == null) forgetPinch() else release(cancel = true)
    }

    private fun release(cancel: Boolean) {
        val ball = held ?: return
        val state = shelf ?: return
        val docked = ball.item.id == state.docked
        val drop = if (cancel) docked else inside || (contactPoint != null && exchange != null)
        val destination = hover?.takeUnless { cancel || drop || it == ball.item.slot }
        val replace = drop && !docked && onPlay(ball.item.id)
        forgetPinch(commit = replace)
        if (replace) {
            settle(ball, socket)
            illuminate()
            return
        }
        if (destination != null && onPlace(ball.item.id, destination)) {
            if (docked) onEject() else path.open(path.reveal)
            illuminate()
            return
        }
        if (!drop && docked) {
            onEject()
            return
        }
        if (tracks != null) layoutTracks() else settle(ball, if (docked) socket else ball.home)
        if (docked && !cancel) {
            // Lifting and reseating the same ball doesn't change the shelf ID.
            path.open(0f)
            project(ball)
        } else if (docked) restoreProjection() else path.open(path.reveal)
        illuminate()
    }

    private fun put(ball: Orb, point: StagePoint) {
        if (point == ball.point) return
        ball.transform.apply {
            setPosition(v(point.x, point.y, point.z))
            if (point.scale != ball.point.scale) setScaleVector(Vector3(point.scale, point.scale, point.scale))
        }
        ball.point = point
        positionsChanged = true
        if (ball === held) path.move(ball.item.id, point)
        if (ball == held || (held == null && ball.item.id == shelf?.docked)) {
            spill.transform.setPosition(v(point.x, point.y, point.z))
        }
    }

    private fun cancelReturn(ball: Orb) {
        if (ball.returning == null) return
        ball.returning = null
        returningOrbs.remove(ball)
    }

    private fun settle(ball: Orb, target: StagePoint, approach: StagePoint? = null) {
        if (ball.returning?.to == target) return
        if (ball.point == target) return cancelReturn(ball)
        ball.returning = OrbReturn(ball.point, target, target == socket,
            lane = if (tracks != null) ball.channel else -1, approach = approach)
        returningOrbs.add(ball)
        scheduleMotion()
    }

    fun dispose() {
        closed = true
        clear()
    }

    private fun clear() {
        path.controls.hide()
        path.readPalmGlass = null
        path.controls.pick = null
        palm?.close()
        palm = null
        path.seat(null, null)
        scrolling?.cancel()
        scrolling = null
        pagingTo = null
        railStep = null
        railPress = null
        tracks?.close()
        tracks = null
        reserving = null
        priorWindow = emptySet()
        slidingLane = -1
        slidingOrbs.clear()
        returningOrbs.clear()
        departing.forEach { it.glass.close(); it.root.destroy(true) }
        departing.clear()
        nudge = null
        springBack = null
        swipe = null
        brush.reset()
        brushAfter = 0L
        byEntity.clear()
        dynamics.begin()
        desired.clear()
        movingSpots.clear()
        transfers.forEach { it.glass.close(); it.root.destroy(true) }
        transfers.clear()
        spare.forEach { it.glass.close(); it.root.destroy(true) }
        spare.clear()
        projection?.cancel()
        motionClock?.cancel()
        motionClock = null
        exchange = null
        path.dimWall(null)
        forgetPinch()
        palette?.close()
        palette = null
        feedback.clear()
        cabinet?.close()
        cabinet = null
        path.verifySlot = null
        litOrb = null
        transmission = 0f
        path.poster = null
        path.showMovie = null
        path.verifyGlass = null
        path.readForeground = null
        path.mounted = false
        path.open()
        orbs.values.forEach { it.glass.close() }
        orbs.clear()
        inFront.clear()
        shelf = null
        root?.let { entity ->
            runCatching { entity.destroy(true) }
                .onFailure { Log.w("MemoryStage", "Shelf was already released", it) }
        }
        root = null
        content = null
        beamMesh?.takeIf { it.valid }?.close()
        beamLight?.takeIf { it.valid }?.close()
        beamBundle?.takeIf { it.valid }?.close()
        beamLight = null
        beamTone = null
        beamBundle = null
        beamMesh = null
        fanAlpha = -1f
        rayAlpha = -1f
    }

    private fun sphere(group: Entity, item: StageBall, initial: StagePoint, optics: Optics): Orb {
        val root = group.child(initial.x, initial.y, initial.z)
        if (initial.scale != 1f) root.zoom(initial.scale)
        root.faceViewer()
        val shape = ShapeResource.createSphere(unit * StageGeometry.RADIUS)
        root.components.set(CollisionComponent(collisionShape = listOf(shape), physicsMaterial = PhysicsMaterialResource()))
        root.components.set(InteractableComponent())
        // Keep the original per-orb hover response and the glass rim.
        root.components.set(HoverEffectComponent())
        createdOrbs++
        val ball = Orb(item, root, OrbGlass(root, item, path.photos, optics), initial)
        byEntity[root.id] = ball
        put(ball, initial)
        return ball
    }

    // The guide is just light. No solid support, lens, collider, or hover UI.
    // The column, laser and cone each use a single indexed draw.
    private fun lightPath(group: Entity) {
        guide = group.child(socket.x, socket.y, socket.z)
        guideLight = glow { x, t ->
            val fade = smooth(0f, .53f, t) * (1f - smooth(.70f, 1f, t))
            val ripple = .86f + .08f * cos(18f * x) + .06f * cos(37f * x)
            val waist = smooth(.47f, .72f, t) * (1f - smooth(.72f, .88f, t))
            fade * ripple * (.34f + .40f * waist) * (1f - x * x).pow(2f)
        }
        guide.model(bundle("MemoryColumn") { t, u, w ->
            val radius = StageGeometry.RADIUS * (2.23f + .27f * (1f - t))
            v(u * radius, -360f + 492f * t, w * radius)
        }, guideLight)

        val optics = ProjectionBeam(socket)
        val source = optics.source
        filament = glow { x, t ->
            val x2 = x * x
            val core = .95f * kotlin.math.exp(-430f * x2)
            val halo = .26f * kotlin.math.exp(-27f * x2) + .066f * (1f - x2).pow(3f)
            val lens = .66f * kotlin.math.exp(-6f * x2 - 280f * t * t)
            (core + halo + lens) * smooth(0f, .018f, t)
        }
        ray = group.child(source.x, source.y, source.z).apply { enabled = false }
        ray.model(bundle("MemoryFilament", optics::laser), filament)

        spill = group.child().apply { enabled = false }
        light = PointLightComponent(Color4.WHITE, 14f, .34f)
        spill.components.set(light)
        beam = group.child(socket.x, socket.y, socket.z).apply { enabled = false }
        // Keep the film and laser operational if the device rejects this
        // optional material. Never fall back to the old stack of shells.
        runCatching {
            val assets = AssetBundle.load("asset://cone.bundle").also { beamBundle = it }
            val graph = ShaderGraphMaterial.loadFromAssetBundle(assets, "Scenes/Cone/Root/MemoryCone")
            check(graph.valid)
            beamLight = graph
            graph.setBlendingMode(BlendingMode.ADD)
            graph.setCullingMode(MaterialCullingMode.BACK)
            graph.setDepthWrite(false)
            graph.setDepthTest(true)
            graph.setParameter("axis", optics.axis)
            graph.setParameter("energy", 0f)
            val mesh = MeshResource.createWithMeshModel(optics.proxy(), name = "MemoryLightVolume")
            beamMesh = mesh
            beam.model(mesh, graph)
        }.onFailure { Log.e("MemoryStage", "Cannot load the light volume", it) }
    }

    private fun bundle(name: String, point: (Float, Float, Float) -> Vector3): MeshResource {
        val positions = mutableListOf<Vector3>()
        val uv = mutableListOf<Vector2>()
        val indices = mutableListOf<Int>()
        for (sheet in 0..3) {
            val angle = (sheet + .5) * Math.PI / 4.0
            val u = cos(angle).toFloat()
            val w = sin(angle).toFloat()
            val base = positions.size
            for (i in 0..24) {
                val t = i / 24f
                positions += point(t, -u, -w)
                positions += point(t, u, w)
                uv += Vector2(0f, t)
                uv += Vector2(1f, t)
                if (i > 0) {
                    val a = base + 2 * (i - 1)
                    indices += listOf(a, a + 1, a + 2, a + 2, a + 1, a + 3)
                }
            }
        }
        return MeshResource.createWithMeshModel(MeshModel(positions, indices, uv0 = uv), name = name)
    }

    private fun smooth(start: Float, end: Float, t: Float): Float {
        val k = ((t - start) / (end - start)).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    private fun glow(intensity: (Float, Float) -> Float) = additive { u, t ->
        val luma = (255f * sqrt(intensity(2f * u - 1f, t).coerceIn(0f, 1f))).toInt()
        0xff000000.toInt() or (luma * 0x010101)
    }

    private fun additive(pixel: (Float, Float) -> Int): UnlitMaterial {
        val n = 128
        val pixels = IntArray(n * n) { i ->
            pixel((i % n).toFloat() / (n - 1), (i / n).toFloat() / (n - 1))
        }
        val image = Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888)
        val texture = try { TextureResource.create(image) } finally { image.recycle() }
        return UnlitMaterial.create(BlendingMode.ADD).apply {
            setCullingMode(MaterialCullingMode.NONE)
            setDepthTest(true)
            setDepthWrite(false)
            setBaseColorTexture(texture)
        }
    }

    private val Entity.transform: TransformComponent
        get() = components[TransformComponent::class.java] ?: TransformComponent().also { components.set(it) }

    private fun v(x: Float, y: Float, z: Float) = Vector3(x * unit, y * unit, z * unit)

    private fun Entity.child(x: Float = 0f, y: Float = 0f, z: Float = 0f): Entity {
        val e = Entity()
        addChild(e)
        e.transform.setPosition(v(x, y, z))
        return e
    }

    private fun Entity.zoom(s: Float) {
        transform.setScaleVector(Vector3(s, s, s))
    }

    private fun Entity.model(mesh: MeshResource, material: Material) {
        components.set(ModelComponent(mesh, material))
    }

    private fun rgb(argb: Int, amount: Float = 1f) = Color4(
        ((argb ushr 16) and 255) * amount / 255f,
        ((argb ushr 8) and 255) * amount / 255f,
        (argb and 255) * amount / 255f,
        1f,
    )
}
