package com.wultonhan.memory

import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns

/** Scoped read-only discovery. The provider also enforces the user's selected-photo subset. */
internal object DeviceGallery {
    val permissions get() = arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)

    private fun Context.granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    fun canRead(context: Context) = permissions.any { context.granted(it) }
    fun canReadAll(context: Context) = context.granted(READ_MEDIA_IMAGES) && context.granted(READ_MEDIA_VIDEO)

    // This is only a URI format check. Membership in a permitted folder is checked by query().
    private val itemUri = Regex("""content://media/external_primary/(images|video)/media/[1-9][0-9]*""")
    private fun photo(source: String) = itemUri.matchEntire(source)?.groupValues?.get(1)?.let { it == "images" }
    private fun Context.mayQuery(photo: Boolean) =
        granted(if (photo) READ_MEDIA_IMAGES else READ_MEDIA_VIDEO) || granted(READ_MEDIA_VISUAL_USER_SELECTED)
    fun isChild(uri: Uri): Boolean = itemUri.matches(uri.toString())

    private val columns = arrayOf(
        BaseColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.MIME_TYPE, MediaColumns.SIZE,
        MediaColumns.DATE_MODIFIED, MediaColumns.RELATIVE_PATH, MediaColumns.IS_PENDING,
        MediaColumns.IS_TRASHED, MediaColumns.DATE_TAKEN
    )
    private const val selection = "${MediaColumns.RELATIVE_PATH} = ? AND " +
        "${MediaColumns.IS_PENDING} = 0 AND ${MediaColumns.IS_TRASHED} = 0"

    fun entries(context: Context, folder: InboxFolder): List<InboxEntry> {
        val result = ArrayList<InboxEntry>()
        var failure: RuntimeException? = null
        for (photo in listOf(true, false)) {
            if (!context.mayQuery(photo)) continue
            // A revoked class or an OEM denying one collection should not block the other.
            try {
                result += query(context, folder, photo)
            } catch (e: RuntimeException) {
                failure = e
            }
        }
        if (result.isEmpty() && failure != null) throw failure
        return result
    }

    /** Revalidate the individual row, including its path, after a long read. */
    fun matches(context: Context, entry: InboxEntry): Boolean {
        val source = entry.mediaUri ?: return false
        val photo = photo(source) ?: return false
        if (!context.mayQuery(photo)) return false
        return query(context, entry.folder, photo, Uri.parse(source)).singleOrNull() == entry
    }

    fun readable(context: Context, uri: Uri): Boolean {
        val photo = photo(uri.toString()) ?: return false
        if (!context.mayQuery(photo)) return false
        return InboxFolder.entries.any { folder ->
            query(context, folder, photo, uri).singleOrNull()?.mediaUri == uri.toString()
        }
    }

    /** Instrumentation can verify a single self-published fixture without requesting user access. */
    internal fun ownedEntry(context: Context, folder: InboxFolder, uri: Uri): InboxEntry? {
        val photo = photo(uri.toString()) ?: return null
        return query(context, folder, photo, uri, owned = true).singleOrNull()
            ?.takeIf { it.mediaUri == uri.toString() }
    }

    private fun query(
        context: Context, folder: InboxFolder, photo: Boolean, item: Uri? = null, owned: Boolean = false
    ): List<InboxEntry> {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = if (photo) MediaStore.Images.Media.getContentUri(volume)
            else MediaStore.Video.Media.getContentUri(volume)
        val path = folder.relativePath
        val projection = if (owned) columns + MediaColumns.OWNER_PACKAGE_NAME else columns
        return checkNotNull(context.contentResolver.query(item ?: collection, projection, selection,
            arrayOf(path), null)).use { cursor ->
            buildList {
                val col = projection.map(cursor::getColumnIndexOrThrow)
                while (cursor.moveToNext()) {
                    if (owned && cursor.getString(col.last()) != context.packageName) continue
                    val source = ContentUris.withAppendedId(collection, cursor.getLong(col[0])).toString()
                    val entry = row(folder, source, cursor.getString(col[1]), cursor.getString(col[2]),
                        cursor.getLong(col[3]), cursor.getLong(col[4]), cursor.getString(col[5]),
                        cursor.getInt(col[6]) != 0, cursor.getInt(col[7]) != 0, cursor.getLong(col[8]))
                    if (entry != null) add(entry)
                }
            }
        }
    }

    // Some providers disregard selection arguments. Validate every returned row again.
    internal fun row(
        folder: InboxFolder, source: String, name: String?, mime: String?, size: Long,
        modifiedSeconds: Long, path: String?, pending: Boolean, trashed: Boolean, taken: Long = 0L
    ): InboxEntry? {
        if (pending || trashed || path != folder.relativePath || name.isNullOrBlank()) return null
        val photo = photo(source) ?: return null
        if (modifiedSeconds !in 0L..Long.MAX_VALUE / 1000L) return null
        val type = mime.orEmpty().substringBefore(';').trim().lowercase()
        val entry = InboxEntry(folder.root + "/" + name, type, size, modifiedSeconds * 1000L,
            folder = folder, mediaUri = source, takenMs = taken.coerceAtLeast(0L))
        if (!entry.eligible || entry.allowed(false) != photo) return null
        return entry
    }
}
