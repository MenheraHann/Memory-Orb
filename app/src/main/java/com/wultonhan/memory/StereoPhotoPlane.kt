package com.wultonhan.memory

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.stereoImage.DeviceCrop
import com.pico.spatial.ui.design.stereoImage.StereoImage
import com.pico.spatial.ui.design.stereoImage.TextureLayout

private const val PANEL_WIDTH = 1600f
private const val PANEL_HEIGHT = 900f

/** One eye's fit inside the attachment. Both views must be upright and equally sized. */
private fun Bitmap.eyeFrame(): Rect {
    val aspect = width * .5f / height
    val w = minOf(PANEL_WIDTH, PANEL_HEIGHT * aspect)
    val h = w / aspect
    return Rect((PANEL_WIDTH - w) / 2, (PANEL_HEIGHT - h) / 2,
        (PANEL_WIDTH + w) / 2, (PANEL_HEIGHT + h) / 2)
}

private fun Rect.photoCrop() = DeviceCrop(
    cornerBounds = this, clipBounds = this, radius = (minOf(width, height) * FILM_CORNER).dp
)

/**
 * Inside a SpatialView attachment. The caller owns one full SBS bitmap, left
 * eye first. asImageBitmap wraps those pixels. The device crops each eye in
 * the displayed image's coordinates, never the middle of a two-eye atlas.
 */
@Composable
internal fun StereoPhotoPlane(sbs: Bitmap?) {
    Box(Modifier.size(PANEL_WIDTH.dp, PANEL_HEIGHT.dp), contentAlignment = Alignment.Center) {
        if (sbs == null || sbs.isRecycled || sbs.width % 2 != 0) return@Box
        val image = remember(sbs) { sbs.asImageBitmap() }
        val fit = remember(sbs) { sbs.eyeFrame() }
        val density = LocalDensity.current
        var frame by remember(fit, density) { mutableStateOf(fit) }
        StereoImage(
            bitmap = image,
            textureLayout = TextureLayout.SideBySide,
            deviceCrop = remember(frame) { frame.photoCrop() },
            modifier = Modifier.size(fit.width.dp, fit.height.dp).onGloballyPositioned { coordinates ->
                // PICO expects bounds in the attachment window's dp, not world metres.
                val pixels = coordinates.boundsInWindow()
                if (!pixels.isEmpty) with(density) {
                    frame = Rect(pixels.left.toDp().value, pixels.top.toDp().value,
                        pixels.right.toDp().value, pixels.bottom.toDp().value)
                }
            }
        )
    }
}

/** The wall lives in stage coordinates independently of the moving video sphere. */
internal fun Entity.placeStereoPhoto(
    sbs: Bitmap?,
    panelScale: Float,
    reveal: Float,
    visible: Boolean,
    center: Vector3
) {
    if (!visible || sbs == null || sbs.isRecycled || sbs.width % 2 != 0 || reveal <= 0f) {
        enabled = false
        return
    }
    val scale = panelScale * reveal
    val transform = components[TransformComponent::class.java] ?: return
    transform.setPosition(center)
    transform.setScaleVector(Vector3(scale, scale, scale))
    enabled = true
}
