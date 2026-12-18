package com.wultonhan.memory

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hand.HandJoint.Index
import com.pico.spatial.tracking.hand.HandPinch
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider

internal const val HAND_PERMISSION = "com.picovr.permission.HAND_TRACKING"

@Composable
internal fun rememberGripTracking(): GripTracking {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tracking = remember(app, lifecycle) { GripTracking(app, lifecycle) }
    DisposableEffect(tracking) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) tracking.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            tracking.stop()
        }
    }
    return tracking
}

/** Main-thread providers for grip, palette and rail gestures. The
 * short lease also covers a transition from direct detection to a grip. */
internal class GripTracking(private val app: Context, private val lifecycle: Lifecycle) {
    private val handler = Handler(Looper.getMainLooper())
    private var hmd: HMDTrackingProvider? = null
    private var hands: HandTrackingProvider? = null
    private var deadline = 0L
    private val expire = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() >= deadline) stop()
            else handler.postAtTime(this, deadline)
        }
    }

    fun stop() {
        handler.removeCallbacks(expire)
        deadline = 0L
        runCatching { hands?.stop() }
        runCatching { hmd?.stop() }
        hands = null
        hmd = null
    }

    private fun acquire(root: Entity): Boolean {
        if (!root.valid || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val first = deadline == 0L
        deadline = SystemClock.uptimeMillis() + 400L
        if (first) {
            val allowed = app.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
            handler.postAtTime(expire, deadline)
            hmd = runCatching { HMDTrackingProvider().apply { start() } }.getOrNull()
            if (allowed) {
                hands = runCatching { HandTrackingProvider().apply { start() } }.getOrNull()
            }
        }
        return true
    }

    private fun view(root: Entity): GripView = runCatching {
        val pose = hmd?.takeIf { it.state == DataProvider.State.STARTED }?.latestData?.hmdPose
            ?: return@runCatching null
        if (!pose.position.isFinite() || pose.position == Vector3.ZERO) return@runCatching null
        val eye = root.convertPositionFrom(pose.position, null)
        val rotation = root.convertRotationFrom(pose.rotation, null)
        if (!eye.isFinite() || !rotation.isFinite() || rotation.length() < .5f) return@runCatching null
        val q = rotation.normalize()
        GripView(eye.point(1000f), q.rotateVector(X).point(1f), q.rotateVector(Y).point(1f))
    }.getOrNull() ?: GripView.DEFAULT

    private fun latest() = runCatching {
        hands?.takeIf { it.state == DataProvider.State.STARTED }?.latestData
    }.getOrNull()

    fun sample(root: Entity) = read(root,false)

    // Only fingertip pairs are needed to detect a pinch. Defer full joint
    // conversion and headset orientation to acquisition and held frames.
    fun tips(root: Entity) = read(root,true)

    // One joint snapshot for direct pinch and brushing. Device-space gaze
    // and head rotation are unnecessary for a physical touch on the socket.
    fun brush(root: Entity) = read(root, tipsOnly = false, brush = true)

    // Palm alignment, direct pinch and a nudge must all use the same hand frame.
    fun controls(root: Entity) = read(root, tipsOnly = false, brush = true, withView = true)

    private fun read(root: Entity, tipsOnly: Boolean, brush: Boolean = false,
                     withView: Boolean = !tipsOnly && !brush): GripSample {
        if (!acquire(root)) return GripSample()
        val view = if (withView) view(root) else GripView.DEFAULT
        val data = latest() ?: return GripSample(view)
        return runCatching {
            // No fingertip closure can be detected without actual joints.
            // Avoid four native space conversions for an empty provider frame.
            if (data.left == null && data.right == null &&
                (tipsOnly || (data.leftPinch?.isReady != true && data.rightPinch?.isReady != true)))
                return GripSample(view)
            val space = HandSpace(root)
            GripSample(view, space.grip(data.left, data.leftPinch, tipsOnly, brush),
                space.grip(data.right, data.rightPinch, tipsOnly, brush))
        }.getOrElse { GripSample(view) }
    }
}

private val X = Vector3(1f, 0f, 0f)
private val Y = Vector3(0f, 1f, 0f)
private val Z = Vector3(0f, 0f, 1f)
private fun Vector3.point(scale: Float) = StagePoint(x * scale, y * scale, z * scale)

/** Snapshot the affine Stage-to-gallery mapping once for both hands. The
 * gallery root already includes the initial eye height. Four ECS calls
 * suffice regardless of the number of joints reported by the device. */
private class HandSpace(root: Entity) {
    private val o = root.convertPositionFrom(Vector3.ZERO, null)
    private val x = root.convertPositionFrom(X, null) - o
    private val y = root.convertPositionFrom(Y, null) - o
    private val z = root.convertPositionFrom(Z, null) - o

    private fun local(p: Vector3): StagePoint? {
        if (!p.isFinite() || p == Vector3.ZERO) return null
        return StagePoint(
            (o.x + x.x*p.x + y.x*p.y + z.x*p.z) * 1000f,
            (o.y + x.y*p.x + y.y*p.y + z.y*p.z) * 1000f,
            (o.z + x.z*p.x + y.z*p.y + z.z*p.z) * 1000f
        ).takeIf { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
    }

    fun grip(hand: HandPose?, gesture: HandPinch?, tipsOnly: Boolean, brush: Boolean): TrackedGrip? {
        val pinch = gesture?.takeIf { it.isReady }
        if (hand == null && pinch == null) return null
        var palm: StagePoint? = null
        var wrist: StagePoint? = null
        var thumb: StagePoint? = null
        var index: StagePoint? = null
        var indexBase: StagePoint? = null
        var littleBase: StagePoint? = null
        val fingers = ArrayList<StagePoint>(if (tipsOnly) 0 else 24)
        val fingertips = if (!tipsOnly) ArrayList<StagePoint>(4) else null
        for (joint in hand?.handJoints.orEmpty()) {
            if (tipsOnly && joint.index != Index.THUMB_TIP && joint.index != Index.INDEX_TIP) continue
            when (joint.index) {
                Index.PALM -> palm = local(joint.position)
                Index.WRIST -> wrist = local(joint.position)
                // The curved distal phalanges often project farther into
                // the picture than the thumb/index tips at the pinch.
                else -> {
                    val p = local(joint.position) ?: continue
                    if (joint.index == Index.THUMB_TIP) thumb = p
                    if (joint.index == Index.INDEX_TIP) index = p
                    if (!tipsOnly) when (joint.index) {
                        Index.THUMB_METACARPAL, Index.THUMB_PROXIMAL, Index.THUMB_DISTAL,
                        Index.THUMB_TIP -> if (brush) continue
                        Index.INDEX_PROXIMAL -> indexBase = p
                        Index.LITTLE_PROXIMAL -> littleBase = p
                        Index.INDEX_TIP, Index.MIDDLE_TIP, Index.RING_TIP, Index.LITTLE_TIP ->
                            fingertips?.add(p)
                        else -> Unit
                    }
                    if (!tipsOnly) fingers.add(p)
                }
            }
        }
        val middle = if (thumb != null && index != null) thumb.interpolate(index, .5f) else null
        if (brush && middle == null && index != null) {
            // A pointing finger often hides its thumb. Keep just the tip
            // for the other hand’s keys, with no pinch or brush authority.
            return TrackedGrip(index,false,null,null,emptyList(),index)
        }
        if ((tipsOnly || brush) && middle == null) return null
        val apart = if (thumb != null && index != null) StageGeometry.distanceSquared(thumb, index)
            else Float.POSITIVE_INFINITY
        // The system pinch strength can dip while rolling a wrist. Prefer
        // the same physical fingertip midpoint throughout a closed pinch.
        val closed = apart <= 30f * 30f
        val active = closed || (pinch?.pinchValue ?: 0f) >= .70f
        val point = if (middle != null && apart <= 44f * 44f) middle
            else pinch?.let { local(it.pinchPose.position) } ?: middle ?: index ?: return null
        return TrackedGrip(point, active, palm, wrist, fingers, index,
            if (middle == null) null else kotlin.math.sqrt(apart), fingertips.orEmpty(),
            indexBase, littleBase)
    }
}
