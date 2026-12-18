package com.wultonhan.memory

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LookAtComponent
import com.pico.spatial.core.ecs.LookAtForwardDirection
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3

/** The runtime tracks the centre of the headset, including between input events.
 * The +Z axis centres the image in the sphere. Each eye traces its own ray.
 * Locking the up axis would prevent pitch when a sphere is below eye height.
 */
internal fun Entity.faceViewer() {
    // On Space Pro 6.3 the target setter is an immediate native command.
    // Calling it on an unattached component silently discards the viewer target.
    components.set(LookAtComponent())
    val look = checkNotNull(components[LookAtComponent::class.java])
    look.alignLocalUpToWorldUp = false
    look.lookAtForwardDirection = LookAtForwardDirection.POSITIVE_Z
    look.setViewerAsTarget()
    if (Log.isLoggable("MemoryStage",Log.DEBUG))
        Log.d("MemoryStage", "Facing target=${look.getLookAtTargetType()} axis=${look.lookAtForwardDirection} locked=${look.alignLocalUpToWorldUp}")
}

// The film's pivot is in a separate SpatialView. Its origin, uniform scale and
// target match the orb's root. The local video depth is therefore radial, even
// after a side step. Never turn the large screen to follow a moving viewer.
internal fun Entity.placeInHand(point: StagePoint, eyeHeight: Float,
                                attached: TransformComponent? = null, previousScale: Float = Float.NaN): TransformComponent? {
    if (!valid) return null
    // Only the owning lane passes the transform, and only for one continuous
    // handoff. The pivot and its viewer target remain attached between poses.
    val configure = attached == null && components[LookAtComponent::class.java] == null
    val transform = attached ?: components[TransformComponent::class.java] ?: return null
    transform.apply {
        setPosition(Vector3(point.x * .001f, eyeHeight + point.y * .001f, point.z * .001f))
        // A grab at the upper rail lip can begin below full size. Follow
        // every change until the flight reaches the held sphere's radius.
        if (attached == null || previousScale != point.scale)
            setScaleVector(Vector3(point.scale, point.scale, point.scale))
    }
    if (configure) faceViewer()
    return transform
}

internal fun Entity.placeOnWall(center: Vector3) {
    components[LookAtComponent::class.java]?.let {
        it.clearTarget()
        components.remove(LookAtComponent::class.java)
    }
    components[TransformComponent::class.java]?.apply {
        setPosition(center)
        setScaleVector(Vector3(1f, 1f, 1f))
        setEulerAngles(EulerAngles(0f, 0f, 0f))
    }
}
