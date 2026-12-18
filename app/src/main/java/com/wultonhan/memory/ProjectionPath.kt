package com.wultonhan.memory

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.sqrt
import com.pico.spatial.core.math.Vector4

/** The held preview and the committed screen have independent lifetimes.
 * Only a complete push or a deliberate drop changes the wall selection. */
internal class ProjectionPath {
    val railGlass = RailGlass()
    val photos = PhotoFrames()
    val controls = PlayerControls()
    var mounted by mutableStateOf(false)
    var gripActive by mutableStateOf(false)
    var previewId by mutableStateOf<String?>(null)
        private set
    var pose: StagePoint? = null
        private set
    var hasPose by mutableStateOf(false)
        private set
    var reveal by mutableFloatStateOf(1f)
        private set
    // Keep the shelf artwork until a real filtered frame can replace it.
    var showMovie: ((String, Boolean) -> Unit)? = null
    var poster: ((String) -> OrbPicture?)? = null
    var animateMovie: ((String, Vector4) -> Unit)? = null
    var muteMovie: ((Boolean) -> Unit)? = null
    var movieAudio: ((MemoryItem?, Long) -> Unit)? = null
    // A change of pressure must never resize the film or restart a decoder.
    // Key the dimmer to the outgoing image: it can stay on screen briefly
    // while its successor starts up, but the next image is always at full gain.
    private var fadingId: String? = null
    private var opacity = 1f
    var onWallFade: (() -> Unit)? = null
    fun wallOpacity(id: String?) = if (id != null && id == fadingId) opacity else 1f
    fun dimWall(id: String?, alpha: Float = 1f) {
        val value = if (id == null) 1f else alpha.coerceIn(0f,1f)
        val key = id.takeIf { value < 1f }
        if (fadingId == key && opacity == value) return
        fadingId = key
        opacity = value
        onWallFade?.invoke()
    }

    var verifyWall: ((String, Optics) -> Boolean)? = null
    var verifyDock: ((String) -> Boolean)? = null
    // The gallery and decoder can mount in either order. Reconcile both when
    // a physical seat changes, without adding frame-by-frame pose observers.
    var dockChanged: (() -> Unit)? = null
    private var seatId by mutableStateOf<String?>(null)
    private var glass: OrbGlass? = null
    fun seat(id: String?, target: OrbGlass?) {
        if (id == seatId && target === glass) return
        glass = target
        seatId = id.takeIf { target != null }
        dockChanged?.invoke()
    }

    fun seated(id: String) = glass?.takeIf { id == seatId }

    // The selected album item can change before its orb reaches the projector.
    // Use the physical seat and the completed reveal for all input paths.
    fun detailsReady(id: String?) = id != null && seatId == id && previewId == null &&
        !gripActive && reveal == 1f

    fun toggleDetails(id: String?, socket: StagePoint): Boolean {
        if (controls.center != null) controls.hide()
        else if (detailsReady(id)) controls.showAt(socket)
        else return false
        return true
    }

    var verifyBacking: ((Float?) -> Boolean)? = null
    var readPalmGlass: (() -> Boolean)? = null
    var readCinema: (() -> CinemaReadback)? = null
    var verifySlot: ((String, CabinetSlot) -> Boolean)? = null
    var verifyGlass: ((String, Optics) -> Boolean)? = null
    // Main-thread readback for the on-device scene test. Never sampled by
    // the renderer and contains only virtual objects, no hand or gaze data.
    var readForeground: (() -> List<StagePoint>)? = null
    private var follower: ((String, StagePoint) -> Unit)? = null

    // Move the preview in the same UI-thread callback as the physical sphere.
    // A move never waits for Compose, recreates the video player or samples HMD data.
    fun follow(id: String, update: (StagePoint) -> Unit): () -> Unit {
        val listener: (String, StagePoint) -> Unit = { key, value ->
            if (key == id) update(value)
        }
        follower = listener
        if (id == previewId) pose?.let(update)
        return { if (follower === listener) follower = null }
    }

    fun take(id: String, point: StagePoint?, keepWall: Boolean = false) {
        if (!mounted) return
        if (previewId != id) {
            pose = null
            hasPose = false
        }
        previewId = id
        if (point != null) move(id, point)
        if (!keepWall) reveal = 0f
    }

    fun move(id: String, point: StagePoint) {
        if (id != previewId) return
        pose = point
        hasPose = true
        follower?.invoke(id, point)
    }

    fun open(progress: Float = 1f) {
        previewId = null
        pose = null
        hasPose = false
        animateReveal(progress)
    }

    // The light animation may still be running when a second ball is picked up.
    fun animateReveal(progress: Float) { reveal = progress.coerceIn(0f, 1f) }
}

internal data class LightCue(val ray: Float, val core: Float, val fan: Float, val film: Float) {
    // Scale only the outgoing volume, including its opening pulse and push fade.
    fun coneEnergy(pressure: Float) = ProjectionOptics.CONE_GAIN * fan * (1f + .46f * (core - .52f)) * pressure
}

/** All lengths here are in millimetres relative to the initial eye position. */
internal object ProjectionOptics {
    const val SCREEN_Y_MM = 140f
    const val SCREEN_Z_MM = -2800f
    val screen = StagePoint(0f, SCREEN_Y_MM, SCREEN_Z_MM)
    const val EMITTER_DISTANCE = 268f
    const val CONE_GAIN = .5f
    // Relative to the glass arriving at the socket, not to the pinch release.
    const val EXIT_MS = 142
    const val VISIBLE_MS = EXIT_MS + 150
    const val DURATION_MS = 425 // Only the brief light pulse continues past VISIBLE_MS.

    fun range(p: StagePoint): Float {
        val dx = screen.x - p.x
        val dy = screen.y - p.y
        val dz = screen.z - p.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun emitter(p: StagePoint) = p.interpolate(screen, -EMITTER_DISTANCE / range(p))

    fun cue(ms: Int): LightCue {
        fun between(start: Int, end: Int): Float {
            val t = ((ms - start).toFloat() / (end - start)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        // The ray strikes the near surface at 106 ms. After the glass lights
        // up, the stationary cone and the full-size image appear together.
        return LightCue(
            ray = between(0, 106),
            core = .52f * between(91, 110) + .48f * between(104, 166) * (1f - between(166, DURATION_MS)),
            fan = between(EXIT_MS, EXIT_MS + 114),
            film = between(EXIT_MS, VISIBLE_MS)
        )
    }
}
