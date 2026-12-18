package com.wultonhan.memory

import android.content.Context
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale
import kotlin.math.abs

/** Read only the held item's authorized original. Coordinates never enter the catalog. */
internal data class CardMetadata(
    val added: String? = null,
    val captured: String? = null,
    val location: String? = null
) {
    companion object {
        private val display = DateTimeFormatter.ofPattern("uuuu.MM.dd HH:mm", Locale.ROOT)

        suspend fun load(context: Context, item: MemoryItem): CardMetadata = withContext(Dispatchers.IO) {
            val known = fromCatalog(item)
            if (item.missing) return@withContext known
            try {
                openMemoryAsset(context, item.source).use { file ->
                    if (item.isPhoto) {
                        file.createInputStream().use { input ->
                            val exif = ExifInterface(input)
                            val time = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                            val gps = FloatArray(2)
                            // Keep the camera's wall time even if the viewer is in a different zone.
                            known.copy(
                                captured = CaptureFields.photoTime(time)?.format(display) ?: known.captured,
                                location = if (exif.getLatLong(gps))
                                    CaptureFields.coordinates(gps[0].toDouble(), gps[1].toDouble()) else null
                            )
                        }
                    } else MediaMetadataRetriever().use { reader ->
                        reader.setDataSource(file.fileDescriptor, file.startOffset, file.length)
                        val time = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                        val gps = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
                        known.copy(
                            captured = CaptureFields.videoTime(time)?.let { format(it, ZoneId.systemDefault()) }
                                ?: known.captured,
                            location = CaptureFields.videoLocation(gps)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A revoked grant or unreadable header must not break the note editor.
                known
            }
        }

        private fun format(ms: Long, zone: ZoneId): String? =
            if (ms > 0) Instant.ofEpochMilli(ms).atZone(zone).format(display) else null

        internal fun fromCatalog(item: MemoryItem, zone: ZoneId = ZoneId.systemDefault()) = CardMetadata(
            added = if (item.builtin) null else format(item.addedMs, zone),
            captured = if (item.isImportedDate) null else format(item.dateMs, zone)
        )
    }
}

internal object CaptureFields {
    private val photoFormat = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val movieFormat = DateTimeFormatterBuilder().appendPattern("uuuuMMdd'T'HHmmss")
        .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
        .optionalStart().appendOffsetId().optionalEnd()
        .parseDefaulting(ChronoField.OFFSET_SECONDS, 0)
        .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)

    fun photoTime(value: String?): LocalDateTime? = try {
        value?.let { LocalDateTime.parse(it.trim(), photoFormat) }?.takeIf { it.year > 0 }
    } catch (_: DateTimeException) { null }

    fun videoTime(value: String?): Long? = try {
        value?.trim()?.let {
            val format = if (it.getOrNull(4) == '-') DateTimeFormatter.ISO_OFFSET_DATE_TIME else movieFormat
            OffsetDateTime.parse(it, format).toInstant().toEpochMilli()
        }?.takeIf { it in 1..System.currentTimeMillis() + 86_400_000L }
    } catch (_: DateTimeException) { null }
      catch (_: ArithmeticException) { null }

    // ISO 6709 signed decimal degrees, with optional altitude and terminating slash.
    private val iso6709 = Regex("""([+-]\d{2}(?:\.\d+)?)([+-]\d{3}(?:\.\d+)?)(?:[+-]\d+(?:\.\d+)?)?/?""")

    fun videoLocation(value: String?): String? {
        val match = iso6709.matchEntire(value?.trim() ?: return null) ?: return null
        return coordinates(match.groupValues[1].toDouble(), match.groupValues[2].toDouble())
    }

    fun coordinates(lat: Double, lon: Double): String? {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return null
        return String.format(Locale.ROOT, "%.3f°%s  %.3f°%s",
            abs(lat), if (lat < 0) "S" else "N", abs(lon), if (lon < 0) "W" else "E")
    }
}
