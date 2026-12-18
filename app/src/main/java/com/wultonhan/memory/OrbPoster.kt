package com.wultonhan.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class OrbCover(val eyes: Bitmap? = null, val loading: Boolean = false, val stereo: Boolean = true)
private val emptyCover = OrbCover()

/** Only borrow an image owned by a consumer or the small prefetch window. The 128 slots
 * cover the visible rail positions plus the hand, projection and scrolling lips.
 * Use separate caches for single-eye thumbnails and packed stereo posters. */
internal class PosterCache<T: Any>(private val capacity: Int = 128, private val usable: (T) -> Boolean) {
    private class Entry<T: Any>(val item: MemoryItem, val image: WeakReference<T>)
    private val entries = LinkedHashMap<String,Entry<T>>(capacity, .75f, true)

    private fun cacheable(item: MemoryItem) =
        !item.missing && (item.builtin || !item.contentHash.isNullOrBlank())

    @Synchronized fun get(item: MemoryItem): T? {
        if (!cacheable(item)) return null
        val entry = entries[item.source] ?: return null
        val old = entry.item
        if (old.layout != item.layout || old.isPhoto != item.isPhoto || old.builtin != item.builtin ||
            old.sizeBytes != item.sizeBytes ||
            old.contentHash != item.contentHash || old.coverPath != item.coverPath) return null
        val image = entry.image.get()
        if (image != null && usable(image)) return image
        entries.remove(item.source)
        return null
    }

    @Synchronized fun put(item: MemoryItem, value: T?) {
        if (value == null || !cacheable(item) || !usable(value)) return
        entries[item.source] = Entry(item, WeakReference(value))
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }
}

/** The stage owns the queue. Only the active decode enters blocking provider/codec
 * calls. Leaving the window cancels waiters before they can occupy IO threads. */
internal class RailPosterQueue<T : Any>(
    private val bytes: (T) -> Int,
    private val budget: Int = 16 * 1024 * 1024,
    private val decode: suspend (MemoryItem) -> T?
) {
    private val background = Mutex()
    private val warm = mutableMapOf<MemoryItem, T>()

    suspend fun load(item: MemoryItem, priority: Boolean): T? {
        if (item.missing) return null
        // Never put a newly held or projected item behind a whole screen of thumbnails.
        if (priority) return decode(item)
        // Filter out items that only pass through during a fast scrub. A warmed
        // item still goes through the normal permission and revision checks.
        if (item !in warm) delay(42)
        return background.withLock { decode(item) }
    }

    suspend fun prefetch(neighbours: List<MemoryItem>) {
        // Never schedule speculative work while the window is changing rapidly.
        delay(120)
        warm.keys.retainAll(neighbours.toSet())
        var remaining = budget - warm.values.sumOf(bytes)
        for (item in neighbours) {
            if (remaining <= 0) break
            if (item in warm) continue
            val value = background.withLock { decode(item) } ?: continue
            val cost = bytes(value)
            if (cost > remaining) break
            warm[item] = value
            remaining -= cost
        }
    }
}

private val stereoPosters = PosterCache<Bitmap> { !it.isRecycled }
private val stillDecoder = Mutex()
private val assetDecoder = Mutex()
internal val MemoryItem.hasReelPair: Boolean
    get() = builtin && !isPhoto && (starter || (layout == Layout.SBS &&
        source.startsWith("asset:///showcase/") && source.removePrefix("asset:///showcase/") in AppleShowcase.reels))
private val MemoryItem.hasMoviePair: Boolean
    get() = hasReelPair || (builtin && layout == Layout.MULTIVIEW && source == AppleShowcase.source("IMG_5888.mov"))

/** Packed L/R only. The single-eye album thumbnail must never enter this path. */
internal suspend fun loadOrbStereo(app: Context, item: MemoryItem): Bitmap? {
    if (item.missing || (!item.spatialPhoto && !item.hasMoviePair)) return null
    return withContext(Dispatchers.IO) {
        try {
            val cached = stereoPosters.get(item)
            if (cached != null) {
                // Permission or the file can disappear between album scans.
                // Validate access, without reading or decoding both eyes again.
                val sameSize = item.builtin || openMemoryAsset(app,item.source).use { fd ->
                    item.sizeBytes <= 0 || fd.length == item.sizeBytes
                }
                if (sameSize) return@withContext cached
                // Decode a replacement as usual without assigning the bytes
                // of a new file to the old content hash.
                return@withContext stillDecoder.withLock { StereoPhotos.decode(app, item, maxEdge = 640) }
            }
            // A grab can request the pair while the shelf is decoding it.
            // Recheck inside the lock. Waiting for HEIC remains cancellable.
            val decoder = if (item.builtin) assetDecoder else stillDecoder
            decoder.withLock {
                stereoPosters.get(item) ?: when {
                    item.hasReelPair -> StereoPhotos.preview(app, item)
                    item.hasMoviePair -> app.assets.open("showcase/IMG_5888-sbs.jpg").use {
                        BitmapFactory.decodeStream(it)?.takeIf { pair -> pair.width == 1536 && pair.height == 432 }
                    }
                    else -> StereoPhotos.preview(app, item) ?: StereoPhotos.decode(app, item, maxEdge = 640)
                }.also { stereoPosters.put(item, it) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            Log.w("MemoryStage", "Orb stereo poster unavailable: " + e.javaClass.simpleName)
            null
        }
    }
}

@Composable
internal fun rememberOrbCover(item: MemoryItem): OrbCover {
    if (item.missing || (!item.spatialPhoto && !item.hasMoviePair)) return emptyCover
    val app = LocalContext.current.applicationContext
    var cover by remember(item.source, item.layout, item.coverPath, item.contentHash) {
        mutableStateOf(OrbCover(loading = true))
    }
    LaunchedEffect(item.source, item.layout, item.coverPath, item.contentHash) {
        cover = OrbCover(loadOrbStereo(app, item))
    }
    return cover
}

@Composable
internal fun rememberOrbStereo(item: MemoryItem): Bitmap? = rememberOrbCover(item).eyes
