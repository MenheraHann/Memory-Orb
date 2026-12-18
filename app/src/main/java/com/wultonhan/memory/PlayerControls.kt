package com.wultonhan.memory

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.sqrt
import kotlin.random.Random

internal enum class Pick { EARLIER, RANDOM, LATER }

/** Rotate the socket 28 degrees to stage left on the same reach arc.
 * Both projector layouts leave the ball clear of the 348 mm wide plate.
 * Head pose, the activating hand and the media dimensions never move it. */
internal fun playerCenter(socket: StagePoint): StagePoint {
    val angle = (28.0 * kotlin.math.PI / 180.0).toFloat()
    val c = kotlin.math.cos(angle)
    val s = kotlin.math.sin(angle)
    return StagePoint(socket.x*c + socket.z*s, socket.y, socket.z*c - socket.x*s)
}

internal data class PanelFacing(val pitch: Float, val yaw: Float)

internal fun panelFacing(eye: StagePoint, center: StagePoint): PanelFacing {
    val x = eye.x-center.x
    val z = eye.z-center.z
    val degrees = 180f / kotlin.math.PI.toFloat()
    return PanelFacing(-kotlin.math.atan2(eye.y-center.y,sqrt(x*x+z*z))*degrees,
        kotlin.math.atan2(x,z)*degrees)
}

/** Selection belongs to the physical rails. Transport belongs to the actual
 * wall lane. Never hand a preview or preloaded decoder to a panel click. */
internal class PlayerControls {
    var center by mutableStateOf<StagePoint?>(null)
        private set
    // Optional readback for a mounted attachment. No media or joint data.
    var onPanelLayout: ((String?,Int,Int) -> Unit)? = null
    var pick: ((Pick) -> Unit)? = null
    var driver by mutableStateOf<SimulatorInput?>(null)
    private var wall by mutableStateOf<Pair<String,CinemaEngine>?>(null)

    var facing by mutableStateOf(PanelFacing(0f,0f))
        private set
    fun showAt(socket: StagePoint) {
        val point = playerCenter(socket)
        facing = panelFacing(GripView.DEFAULT.eye,point)
        center = point
    }
    fun hide() { center = null }
    fun bind(id: String?, engine: CinemaEngine?) {
        wall = if (id != null && engine != null) id to engine else null
    }
    fun engineFor(id: String): CinemaEngine? = wall?.takeIf { it.first == id }?.second
}

/** Shuffle without replacement. A relabel or a cover decode is not a new
 * album. Never draw the currently seated ball, even on a cycle boundary. */
internal class ShuffleBag(private val random: Random = Random.Default) {
    private val bag = mutableListOf<String>()
    private var snapshot: List<StageBall>? = null
    fun take(items: List<StageBall>, seated: String?): String? {
        if (items !== snapshot) {
            val prior = snapshot
            if (prior == null || prior.size != items.size || items.indices.any {
                prior[it].id != items[it].id || prior[it].missing != items[it].missing
            }) bag.clear()
            snapshot = items
        }
        repeat(2) {
            if (bag.isEmpty()) {
                for (item in items) if (!item.missing && item.id != seated) bag.add(item.id)
                bag.shuffle(random)
            }
            while (bag.isNotEmpty()) {
                val next = bag.removeAt(bag.lastIndex)
                if (next != seated) return next
            }
        }
        return null
    }
}


// Active only during an explicit review session in the PICO emulator.
internal interface SimulatorInput {
    val emptyStage: Boolean
    val sample: GripSample?
    fun panel(view: android.view.View?, bounds: androidx.compose.ui.geometry.Rect?)
    suspend fun run(scene: GalleryScene, socket: StagePoint, path: ProjectionPath, notes: AlbumNotes)
}
