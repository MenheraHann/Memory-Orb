package com.wultonhan.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import java.io.IOException
import java.io.DataInputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

internal val MemoryItem.spatialPhoto get() = isPhoto && layout == Layout.MULTIVIEW

/** A positive Apple adjustment moves the left image left and the right image right.
 * Crop to their common window and preserve aspect. Units are 1/10000 of one eye. */
internal data class StereoCrop(val leftX: Int, val rightX: Int, val y: Int, val width: Int, val height: Int)

internal fun stereoCrop(w: Int, h: Int, disparity: Int): StereoCrop {
    require(w > 0 && h > 0)
    val delta = (w * (disparity.coerceIn(-500, 500) / 10000.0)).roundToInt()
    val width = w - abs(delta)
    val height = (width.toDouble() * h / w).roundToInt().coerceAtLeast(1)
    return StereoCrop(maxOf(delta, 0), maxOf(-delta, 0), (h - height) / 2, width, height)
}

internal object StereoPhotos {
    // The exact asset slice matters for an APK or a DocumentsProvider with a nonzero offset.
    fun read(app: Context, source: String): AppleStereoHeif? =
        openMemoryAsset(app, source).use { fd ->
            if (fd.length !in 16L..AppleStereoHeif.MAX_BYTES.toLong()) return null
            val length = fd.length.toInt()
            val bytes = DataInputStream(fd.createInputStream()).use { stream ->
                // Don't allocate a second copy of a large JPEG/PNG on ordinary imports.
                val header = ByteArray(12).also { stream.readFully(it) }
                if (String(header, 4, 4, Charsets.US_ASCII) != "ftyp") return null
                ByteArray(length).also {
                    header.copyInto(it)
                    stream.readFully(it, header.size, length - header.size)
                }
            }
            AppleStereoHeif.parse(bytes)
        }

    // Single-eye posters are kept separate from the small stereo image used while lifting a ball.
    fun preview(app: Context, item: MemoryItem): Bitmap? {
        if (!item.starter && (!item.builtin || !item.source.startsWith("asset:///showcase/"))) return null
        // Read transparent artwork from the original. A JPEG would flatten its alpha.
        if (item.starter && (item.transparent || item.animated)) return null
        val path = if (item.starter) "starter/covers/" + item.source.substringAfterLast('/').substringBeforeLast('.') + ".jpg"
            else item.source.removePrefix("asset:///").substringBeforeLast('.') + ".jpg"
        return try { app.assets.open(path).use { BitmapFactory.decodeStream(it) } }
        catch (_: IOException) { null }
    }

    // Limit concurrent HEVC decodes during rapid switches. Hold only one decoded eye at a time.
    @Synchronized
    fun decode(app: Context, item: MemoryItem, maxEdge: Int = 2048): Bitmap {
        require(item.spatialPhoto && !item.missing)
        val pair = read(app, item.source) ?: throw IOException("Missing HEIF stereo pair")
        val factor = minOf(1.0, maxEdge.coerceIn(1, 2048).toDouble() / maxOf(pair.width, pair.height))
        val w = (pair.width * factor).roundToInt().coerceAtLeast(1)
        val h = (pair.height * factor).roundToInt().coerceAtLeast(1)
        val output = Bitmap.createBitmap(w * 2, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val crop = stereoCrop(w, h, pair.disparityAdjustment)
        try {
            for (eye in 0..1) {
                val data = if (eye == 0) pair.left() else pair.right()
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
                    // Reject a decoder silently returning the 2D primary image.
                    if (info.size.width != pair.width || info.size.height != pair.height) {
                        throw IOException("Unexpected HEIF eye dimensions")
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                    decoder.setTargetSize(w, h)
                }
                try {
                    val x = if (eye == 0) crop.leftX else crop.rightX
                    val src = Rect(x, crop.y, x + crop.width, crop.y + crop.height)
                    canvas.drawBitmap(bitmap, src, Rect(eye * w, 0, (eye + 1) * w, h), paint)
                } finally { bitmap.recycle() }
            }
            return output
        } catch (error: Exception) {
            output.recycle()
            throw error
        }
    }
}
