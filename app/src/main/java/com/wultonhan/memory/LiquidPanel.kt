package com.wultonhan.memory

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.ui.foundation.layout.offset as spatialOffset

internal val LocalLiquidPanel = staticCompositionLocalOf<LiquidPanel?> { null }

/** Render the plate and its raised controls in the attachment's local space.
 * Use measured coordinates so text, photo and speed layouts can all reflow
 * without maintaining a second copy of the UI or any extra hit targets. */
internal class LiquidPanel(
    private val width: Int, private val height: Int, private val metrePerDp: Float,
    private val finish: RailGlass
) : AutoCloseable {
    private class Key(val corner: Float, val lift: Float) {
        var coordinates: LayoutCoordinates? = null
        var lens: RailKey? = null
        var previousSize = Size.Zero
        var previousCenter = Offset.Unspecified
    }

    private val keys = mutableMapOf<Any,Key>()
    private var parent: Entity? = null
    private var edge: LiquidRim? = null
    private var face: LayoutCoordinates? = null
    private var closed = false
    val radius = minOf(44f,height*.5f)

    fun bind(node: Entity) {
        if (closed || parent?.id == node.id) return
        release()
        parent = node
        edge = LiquidRim(node, finish, width*metrePerDp, height*metrePerDp,
            radius*metrePerDp, minOf(height*.14f,12f)*metrePerDp, 1.3f*metrePerDp)
        keys.values.forEach(::place)
    }

    fun layout(root: LayoutCoordinates) {
        if (closed) return
        face = root
        keys.values.forEach(::place)
    }

    fun place(token: Any, corner: Float, lift: Float, coord: LayoutCoordinates) {
        if (closed) return
        val key = keys.getOrPut(token) { Key(corner,lift) }
        key.coordinates = coord
        place(key)
    }

    private fun place(key: Key) {
        val node = parent?.takeIf { it.valid } ?: return
        val order = edge?.order ?: return
        val root = face?.takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 } ?: return
        val c = key.coordinates?.takeIf { it.isAttached } ?: return
        val px = width * metrePerDp / root.size.width
        val bounds = Size(c.size.width*px, c.size.height*px)
        if (bounds.minDimension <= 0f) return
        val center = root.localPositionOf(c, Offset(c.size.width*.5f,c.size.height*.5f))
        if (!center.x.isFinite() || !center.y.isFinite()) return
        if (key.lens == null || key.previousSize != bounds) {
            key.lens?.close()
            // Leave a small gap on either side of the glass between
            // the attachment plane and the raised text.
            key.lens = RailKey(node,finish,order,bounds.width,bounds.height,key.corner*metrePerDp,
                (key.lift - 2.6f)*metrePerDp)
            key.previousSize = bounds
        } else if (center == key.previousCenter) return
        key.previousCenter = center
        key.lens?.move((center.x - root.size.width*.5f)*px,
            (root.size.height*.5f-center.y)*px,(key.lift - 1.3f)*metrePerDp)
    }

    fun forget(token: Any) {
        keys.remove(token)?.lens?.close()
    }

    private fun release() {
        edge?.close()
        edge = null
        keys.values.forEach { it.lens?.close(); it.lens = null }
        parent = null
    }

    override fun close() {
        closed = true
        release()
        keys.clear()
        face = null
    }
}

private val pearl = Color(0xffd8efff)

/** The rail shader diffuses the background. The crisp labels
 * are painted last. Narrow, feathered light bands describe the curved edge
 * without applying noise or a translucent white wash over the centre. */
private fun Modifier.facet(
    tint: Color, corner: Float, key: Boolean,
    left: Boolean = true, recessed: Boolean = false
) = drawWithCache {
    val r = minOf(corner.dp.toPx(),size.minDimension*.5f)
    val near = if (left) 0f else size.width
    val far = size.width - near
    val colour = lerp(pearl,tint,.44f)
    val base = when {
        recessed -> Brush.verticalGradient(listOf(Color(0x54061321),Color(0x39071421),Color(0x25102233)))
        key -> Brush.verticalGradient(listOf(Color(0x2ff3faff),Color(0x0be6f5ff),Color(0x0f9abbcf)))
        else -> Brush.verticalGradient(
            0f to Color(0x20516c83),.17f to Color(0x151a3044),
            .7f to Color(0x16172536),1f to Color(0x20465f76)
        )
    }
    val sheen = Brush.radialGradient(
        listOf(colour.copy(if (recessed) .04f else .10f),colour.copy(0f)),
        Offset(near,size.height*.12f), maxOf(1f,size.width*.68f))
    val reflection = Brush.linearGradient(
        0f to Color.White.copy(.92f),.27f to colour.copy(.19f),
        .48f to Color.White.copy(.06f),.71f to colour.copy(.21f),1f to Color.White.copy(.79f),
        start = Offset(near,if (recessed) size.height else 0f),
        end = Offset(far,if (recessed) 0f else size.height)
    )
    val wall = Brush.verticalGradient(
        0f to Color.White.copy(if (recessed) .06f else .24f),
        .34f to Color.Transparent, .74f to Color.Transparent,
        1f to colour.copy(if (recessed) .32f else .15f)
    )
    val line = if (key) 1.1.dp.toPx() else 1.5.dp.toPx()
    val shoulder = if (key) 3.4.dp.toPx() else 6.8.dp.toPx()
    onDrawBehind {
        drawRect(base)
        drawRect(sheen)
        fun roll(paint: Brush, thickness: Float, opacity: Float) {
            val inset = thickness*.5f
            if (size.minDimension <= thickness) return
            drawRoundRect(paint,Offset(inset,inset),Size(size.width-thickness,size.height-thickness),
                CornerRadius((r-inset).coerceAtLeast(0f)),alpha=opacity,style=Stroke(thickness))
        }
        roll(wall,shoulder*1.6f,.28f)
        roll(wall,shoulder,.62f)
        roll(reflection,line,if (recessed) .48f else if (key) .72f else 1f)
    }
}

// Match the native clip to the rolled edge behind the attachment.
internal fun Modifier.noteGlass(tint: Color, lightOnLeft: Boolean): Modifier =
    clip(RoundedCornerShape(44.dp)).facet(tint,44f,key=false,left=lightOnLeft)

// Keep the editable well in the plate, with no second overlapping backdrop.
internal fun Modifier.glassWell(radius: Float = 26f): Modifier =
    clip(RoundedCornerShape(radius.dp))
        .facet(pearl,radius,key=true,recessed=true)

@Composable
internal fun Modifier.glassKey(primary: Boolean): Modifier {
    val panel = LocalLiquidPanel.current
    val lift = if (primary) 8f else 6f
    val corner = if (primary) 35f else 29f
    val token = remember(panel,primary) { Any() }
    DisposableEffect(panel,token) { onDispose { panel?.forget(token) } }
    return onGloballyPositioned { panel?.place(token,corner,lift,it) }
        .spatialOffset(z=lift.dp)
        .clip(RoundedCornerShape(corner.dp))
        .facet(pearl,corner,key=true)
}
