package com.wultonhan.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import java.io.Closeable
import java.util.concurrent.Callable
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One software GIF/WebP player. [onFrame] borrows the same premultiplied ARGB bitmap
 * on the main thread each time. Finish any upload before returning. Never retain or recycle it.
 * A still image leaves the existing poster in place and delivers no frames.
 */
internal class AnimatedPhoto(
    context: Context,
    private val item: MemoryItem,
    private val maxEdge: Int,
    private val onFrame: suspend (Bitmap) -> Unit,
) : Closeable {
    private val app = context.applicationContext
    private var playback = decode()
    private fun decode() = CoroutineScope(decoders).launch(start = CoroutineStart.LAZY) {
        if (!item.isPhoto || item.missing) return@launch
        try {
            // ImageDecoder transfers the descriptor to the animated drawable. Keep it
            // open for the entire loop, then release it even during rapid shelf changes.
            openMemoryAsset(app, item.source).use { fd ->
                val source = ImageDecoder.createSource(Callable { fd })
                val animation = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    ensureActive()
                    if (!info.isAnimated) throw StillImage()
                    val width = info.size.width
                    val height = info.size.height
                    // Some decoders keep a source-sized compositing surface for disposal.
                    require(width.toLong() * height in 1L..MAX_SOURCE_PIXELS)
                    val scale = maxEdge.coerceIn(1, 1024).toDouble() / maxOf(width, height)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    if (scale < 1.0) decoder.setTargetSize(
                        (width * scale).roundToInt().coerceAtLeast(1),
                        (height * scale).roundToInt().coerceAtLeast(1),
                    )
                } as? AnimatedImageDrawable ?: return@use
                ensureActive()
                val frame = Bitmap.createBitmap(
                    animation.intrinsicWidth, animation.intrinsicHeight, Bitmap.Config.ARGB_8888
                )
                try {
                    val canvas = Canvas(frame)
                    val clock = FrameClock()
                    animation.setBounds(0, 0, frame.width, frame.height)
                    animation.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    animation.callback = clock
                    animation.start()
                    while (true) {
                        clock.awaitFrame(animation)
                        ensureActive()
                        // Android composites delta frames and handles disposal internally.
                        // Clear our *output* or transparent regions preserve stale pixels.
                        frame.eraseColor(Color.TRANSPARENT)
                        animation.draw(canvas)
                        withContext(Dispatchers.Main) { onFrame(frame) }
                    }
                } finally {
                    animation.callback = null
                    animation.stop()
                    frame.recycle()
                }
            }
        } catch (_: StillImage) {
            // A single-frame WebP shares the same MIME type as animated WebP.
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w("MemoryPhoto", "Animation unavailable: ${error.javaClass.simpleName}")
        }
    }

    @MainThread fun start() { playback.start() }
    // A fresh drawable includes the original GIF/WebP disposal canvas and
    // first-frame timing. No seek support is needed from the content provider.
    @MainThread fun restart() {
        playback.cancel()
        playback = decode()
        playback.start()
    }
    @MainThread override fun close() { playback.cancel() }

    // On a software Canvas, start() invalidates immediately and each draw() schedules
    // one invalidation at an absolute uptime. Run that callback in the same coroutine
    // after upload, so a slow consumer never races a redraw or builds up a frame queue.
    private class FrameClock : Drawable.Callback {
        private var invalid = false
        private var next: Runnable? = null
        private var due = 0L

        override fun invalidateDrawable(who: Drawable) { invalid = true }
        override fun scheduleDrawable(who: Drawable, what: Runnable, whenMillis: Long) {
            next = what
            due = whenMillis
        }
        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            if (next === what) next = null
        }

        private var retryMs = 16L

        suspend fun awaitFrame(animation: AnimatedImageDrawable) {
            val tick = next
            if (!invalid && tick != null) {
                next = null
                delay(due - SystemClock.uptimeMillis())
                tick.run()
            }
            if (!invalid) {
                // The software drawable can miss the next invalidation after
                // a slow texture upload. This infinite loop ends by cancellation,
                // not by a missing callback. Retry on the same decoder clock.
                if (retryMs == 16L) Log.d("MemoryPhoto", "Recovering animation tick")
                delay(retryMs)
                retryMs = minOf(retryMs * 2L, 125L)
                if (!animation.isRunning) animation.start()
            } else retryMs = 16L
            invalid = false
        }
    }

    private class StillImage : Exception()

    private companion object {
        const val MAX_SOURCE_PIXELS = 16_777_216L
        val decoders = Dispatchers.IO.limitedParallelism(2)
    }
}
