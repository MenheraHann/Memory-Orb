package com.wultonhan.memory

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Callable
import kotlin.math.max
import kotlin.math.roundToInt

data class MemoryItem(
    val id: String,
    val title: String,
    val source: String,
    val isPhoto: Boolean = false,
    val layout: Layout = Layout.UNKNOWN,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
    val dateMs: Long = 0,
    val mood: String = "未标记",
    val coverPath: String? = null,
    val builtin: Boolean = false,
    val missing: Boolean = false,
    val isImportedDate: Boolean = false,
    val codec: String = "",
    val sizeBytes: Long = -1,
    val isPrivateCopy: Boolean = false,
    val contentHash: String? = null,
    val animated: Boolean = false,
    val transparent: Boolean = false,
    // Catalog insertion time. The built-in samples use the database column for ranks.
    val addedMs: Long = 0
)

// Only messages created in the library are shown to users. Provider exceptions can contain URIs.
class LibraryProblem(val description: String, cause: Throwable? = null) : IOException(description, cause)

class NeedsCopyException(val sizeBytes: Long) : IOException("此文件无法长期读取。可以将副本保存到应用内。")

private fun AssetFileDescriptor.seekable(): Boolean = try {
    length > 0 && Os.lseek(fileDescriptor, 0, OsConstants.SEEK_CUR) >= 0
} catch (_: Exception) {
    false
}

/** MediaStore may offer a compatible transcode. Prefer its original only for whole files. */
private fun openContent(context: Context, uri: Uri): AssetFileDescriptor {
    val supplied = context.contentResolver.openAssetFileDescriptor(uri, "r")
        ?: throw LibraryProblem("文件暂时无法读取")
    if (supplied.startOffset != 0L || (uri.authority != MediaStore.AUTHORITY &&
            uri.authority != "com.android.providers.media.documents")) return supplied

    val original = try {
        MediaStore.getOriginalMediaFormatFileDescriptor(context, supplied.parcelFileDescriptor)
    } catch (_: Exception) {
        return supplied
    }
    if (original === supplied.parcelFileDescriptor) return supplied
    val raw = AssetFileDescriptor(original, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    if (raw.seekable()) {
        supplied.close()
        return raw
    }
    raw.close()
    return supplied
}

/** Caller owns this descriptor. Always pass its startOffset + length to a decoder. */
internal fun openMemoryAsset(context: Context, source: String): AssetFileDescriptor {
    val uri = Uri.parse(source)
    val fd = when (uri.scheme) {
        "asset" -> context.assets.openFd(uri.path.orEmpty().trimStart('/'))
        "content" -> openContent(context, uri)
        "file" -> context.contentResolver.openAssetFileDescriptor(uri, "r")
        else -> null
    } ?: throw LibraryProblem("无法打开媒体文件")
    if (!fd.seekable()) {
        val size = fd.length
        fd.close()
        throw NeedsCopyException(size)
    }
    return fd
}

/** All public methods are blocking. Use one application-scoped instance from a worker thread. */
class MediaLibrary(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val index = Catalog(app, ::showcaseItem)
    // Public assets live outside the personal SQLite catalogue. This also
    // gives existing installs the new album without a schema migration.
    private val starter by lazy {
        if ("IMG_5888.mov" in app.assets.list("showcase").orEmpty()) emptyList()
        else app.assets.open("starter/index.tsv").bufferedReader().useLines(StarterAlbum::parse)
    }
    private val covers = File(app.cacheDir, "memory-covers")
    private val railPosters = PosterCache<Bitmap> { !it.isRecycled }
    private val validId = Regex("[A-Za-z0-9-]+")
    private val validDigest = Regex("[0-9a-f]{64}")
    private val copies = File(app.noBackupFilesDir, "originals")
    private val readGrant = Intent.FLAG_GRANT_READ_URI_PERMISSION

    @Synchronized
    fun list(): List<MemoryItem> {
        // 'picked' stores a provider-independent path for inbox rows. It already
        // contains the tree URI on versions which supported SAF alone.
        val aliases = mutableMapOf<String, Uri>()
        val items = index.readableDatabase.query(
            "items", null, null, null, null, null, "builtin ASC, added DESC, rowid DESC"
        ).use { rows ->
            val picked = rows.getColumnIndexOrThrow("picked")
            buildList {
                while (rows.moveToNext()) {
                    val row = rows.item()
                    add(row)
                    if (!row.builtin && !row.isPrivateCopy) {
                        val pickedUri = rows.getString(picked)?.toUri()
                        if (pickedUri != null && PhoneInbox.parentTree(pickedUri) != null) aliases[row.id] = pickedUri
                    }
                }
            }
        }
        // A binder call per item would repeatedly read the user's entire grant list.
        val grants = if (items.any { !it.builtin && !it.isPrivateCopy }) {
            try {
                resolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(hashSetOf()) { it.uri }
            } catch (_: SecurityException) { emptySet() }
        } else emptySet()
        val active = if (items.any { !it.builtin }) items.filterNot { it.builtin } else items
        // Only query folders needed by stored rows, once per folder. Selected
        // media access can change even when the permission bit stays granted.
        val gallery = mutableMapOf<InboxFolder, Map<String,InboxEntry>>()
        val readableUris = grants.toMutableSet()
        return active.map { row ->
            var item = row
            val alias = aliases[row.id]
            if (alias != null) {
                val treeGranted = PhoneInbox.parentTree(alias) in grants
                if (!treeGranted || row.source != alias.toString()) {
                    val id = checkNotNull(alias.lastPathSegment)
                    val folder = InboxFolder.entries.first { it.owns(id) }
                    val media = gallery.getOrPut(folder) {
                        try { DeviceGallery.entries(app, folder).associateBy { it.documentId } }
                        catch (_: Exception) { emptyMap() }
                    }[id]
                    val candidate = when {
                        media?.mediaUri == row.source -> row.source
                        treeGranted -> alias.toString()
                        else -> media?.mediaUri
                    }
                    // A matching receipt normally prevents reimport. Repair the
                    // reference here so changing grants does not orphan the note.
                    if (candidate == null) return@map unavailable(row)
                    if (candidate != row.source) item = reconnect(row, candidate) ?: return@map unavailable(row)
                    if (candidate != alias.toString()) readableUris.add(candidate.toUri())
                }
            }
            if (item.isPhoto && item.layout == Layout.UNKNOWN && readable(item, readableUris)) {
                val fresh = try { inspectPhoto(item) } catch (_: Exception) { null }
                if (fresh != null) {
                    update(row.id, fresh.values())
                    item = fresh
                }
            }
            decorate(item, readableUris)
        } + starter
    }

    /** Never attach an old orb to an unrelated file reusing the same path. */
    private fun reconnect(row: MemoryItem, source: String): MemoryItem? {
        val digest = row.contentHash ?: return null
        if (find("source", source) != null) return null
        return try {
            openMemoryAsset(app, source).use { fd ->
                if (fd.length != row.sizeBytes) return null
                if (fd.createInputStream().use { contentDigest(it, fd.length) {} } != digest) return null
            }
            update(row.id, ContentValues().apply { put("source", source) })
            row.copy(source = source)
        } catch (_: Exception) { null }
    }

    @Synchronized
    fun restoreDemos() {
        val db = index.writableDatabase
        db.beginTransaction()
        try {
            index.addDemos(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun addExtraPhoto() = index.addDemos(index.writableDatabase, listOf(AppleShowcase.extra))

    @Synchronized
    fun setMood(id: String, mood: String): MemoryItem {
        val item = requireItem(id)
        val value = mood.trim().ifEmpty { "未标记" }.take(32)
        update(id, ContentValues().apply { put("mood", value) })
        return decorate(item.copy(mood = value))
    }

    @Synchronized
    fun setLayout(id: String, layout: Layout): MemoryItem {
        val item = requireItem(id)
        update(id, ContentValues().apply { put("layout", layout.name) })
        if (item.layout != layout) cacheFile(item).delete()
        return decorate(item.copy(layout = layout))
    }

    /** The optional removal applies only to a verified private copy, never to its source. */
    @Synchronized
    fun remove(id: String, deletePrivateCopy: Boolean = false) {
        val item = find("id", id) ?: return
        val db = index.writableDatabase
        val owned = if (deletePrivateCopy && item.isPrivateCopy && !item.builtin) {
            val hash = db.query("items", arrayOf("digest"), "id = ?", arrayOf(id), null, null, null)
                .use { if (it.moveToFirst()) it.getString(0) else null }
            if (hash == null || !validDigest.matches(hash)) throw LibraryProblem("无法确认副本位置")
            val file = File(copies, hash + if (item.isPhoto) ".image" else ".video")
            if (item.source != Uri.fromFile(file).toString() || file.canonicalFile.parentFile != copies.canonicalFile) {
                throw LibraryProblem("副本位置不匹配，已停止清理")
            }
            file
        } else null
        // UNIQUE(source) and UNIQUE(digest) ensure there can be no other reference.
        db.beginTransaction()
        try {
            if (db.delete("items", "id = ?", arrayOf(id)) == 1 && owned != null &&
                owned.exists() && (!owned.isFile || !owned.delete())) throw LibraryProblem("副本未能清理")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        cacheFile(item).delete()
        releaseIfUnused(item.source)
    }

    /**
     * The default path persists read access, never silently copies a large video.
     * For a temporary grant/pipe the UI must confirm storage use, then call again with copy=true.
     */
    @Synchronized
    fun importUri(uri: Uri, copy: Boolean = false, replaceId: String? = null): MemoryItem {
        if (uri.scheme != "content") throw LibraryProblem("请从系统文件选择器中选择照片或视频")
        val key = uri.toString()
        val old = replaceId?.let(::requireItem)
        if (old?.builtin == true) throw LibraryProblem("内置回忆不能重新关联")
        val known = find("picked", key) ?: find("source", key)
            ?: PhoneInbox.alternate(uri)?.let { find("picked", it.toString()) }
        if (known != null && old != null && old.id != known.id) throw LibraryProblem("此文件已在相册中")
        if (known != null && old == null && (known.isPrivateCopy || (!copy && (known.source != key || DeviceGallery.isChild(uri)))) &&
            readable(known)) return decorate(known)

        val info = describe(uri)
        // A direct picker result needs its own persisted grant. A runtime
        // media permission could disappear without a corresponding tree alias.
        val hadGrant = hasGrant(uri, allowGallery = false)
        var held = hadGrant
        if (!copy && !hadGrant) {
            held = try {
                resolver.takePersistableUriPermission(uri, readGrant)
                hasGrant(uri, allowGallery = false)
            } catch (_: Exception) {
                false
            }
            if (!held) throw NeedsCopyException(info.bytes)
        }

        // Commit the replacement only after opening and inspecting it successfully.
        var staged: File? = null
        var committed = false
        try {
            if (known != null && old == null && !copy && readable(known)) {
                committed = true
                return decorate(known)
            }
            var previous = old ?: known
            val saved = if (copy) {
                val temp = stage(uri, info.bytes)
                staged = temp.file
                val duplicate = find("digest", temp.digest)
                if (duplicate != null && duplicate.id != previous?.id) {
                    if (previous != null) throw LibraryProblem("这段内容已在相册中")
                    if (readable(duplicate)) return decorate(duplicate)
                    // The digest identifies a missing copy even if a different picker
                    // returned a new URI. Repair its record and keep the mood.
                    previous = duplicate
                }
                temp
            } else null
            val now = System.currentTimeMillis()
            val source = saved?.let { Uri.fromFile(it.file).toString() } ?: key
            val media = inspect(source, info, now)
            // A system picker and the synced directory need not issue the same URI.
            // Hash stills here too, so a second path cannot create a second ball.
            val digest = saved?.digest ?: if (media.isPhoto) openMemoryAsset(app,source).use { fd ->
                fd.createInputStream().use { contentDigest(it,fd.length) { } }
            } else null
            if (saved == null && digest != null) {
                val same = find("digest",digest)
                if (same != null && same.id != previous?.id) {
                    if (previous != null) throw LibraryProblem("这张照片已在相册中")
                    if (readable(same)) return decorate(same)
                    previous = same
                }
            }
            if (previous != null && previous.isPhoto != media.isPhoto) {
                throw LibraryProblem(if (previous.isPhoto) "请重新选择一张照片" else "请重新选择一段视频")
            }
            val path = if (saved != null) {
                val file = File(copies, saved.digest + if (media.isPhoto) ".image" else ".video")
                if (!file.isFile || file.length() != saved.file.length()) {
                    if (!saved.file.renameTo(file)) throw LibraryProblem("副本保存失败，请检查可用空间")
                }
                Uri.fromFile(file).toString()
            } else key
            val item = media.copy(
                id = previous?.id ?: media.id, source = path, isPrivateCopy = saved != null,
                mood = previous?.mood ?: media.mood, contentHash = digest,
                addedMs = previous?.addedMs ?: now
            )
            val values = item.values().apply {
                put("picked", key)
                put("digest", digest)
            }
            if (previous != null) {
                update(previous.id, values)
            } else {
                values.put("added", now)
                index.writableDatabase.insertOrThrow("items", null, values)
            }
            committed = true
            if (previous != null) {
                cacheFile(previous).delete()
                if (previous.source != item.source) releaseIfUnused(previous.source)
            }
            return decorate(item)
        } catch (e: SecurityException) {
            throw LibraryProblem("无法读取所选文件，请重新选择并授权", e)
        } finally {
            staged?.delete()
            if (!committed && held && !hadGrant) releaseIfUnused(key)
        }
    }

    /** Reference an authorised original without persisting a separate grant or a private copy.
     * Return a changed row only if the album actually needs refreshing. */
    @Synchronized
    internal fun receive(entry: InboxEntry, checkActive: () -> Unit): MemoryItem? {
        val alias = PhoneInbox.document(entry)
        val uri = entry.mediaUri?.toUri() ?: alias
        val source = uri.toString()
        if (entry.mediaUri != null) {
            if (!DeviceGallery.matches(app, entry)) throw SecurityException()
        } else if (!hasGrant(uri)) throw SecurityException()
        val current = find("source", source) ?: find("picked", alias.toString())
        val manual = PhoneInbox.alternate(alias)?.let { find("picked", it.toString()) }
        if (current == null && manual != null && readable(manual)) return null
        val hash = openMemoryAsset(app, source).use { fd ->
            check(fd.length == entry.size)
            fd.createInputStream().use { contentDigest(it, entry.size, checkActive) }
        }
        checkActive()
        val duplicate = find("digest", hash)
        if (duplicate != null && readable(duplicate)) return null
        val previous = current ?: duplicate ?: manual
        val now = System.currentTimeMillis()
        val raw = inspect(source, Selection(entry.name, entry.size, entry.mime.lowercase(), entry.takenMs), now)
        check(raw.sizeBytes == entry.size)
        if (entry.mediaUri != null) check(DeviceGallery.matches(app, entry))
        else check(PhoneInbox.entries(resolver, entry.folder, uri).singleOrNull() == entry)
        checkActive()
        val item = raw.copy(id = previous?.id ?: raw.id, mood = previous?.mood ?: raw.mood,
            contentHash = hash, addedMs = previous?.addedMs ?: now)
        val values = item.values().apply {
            put("picked", alias.toString())
            put("digest", hash)
        }
        if (previous != null) {
            update(previous.id, values)
            cacheFile(previous).delete()
            if (previous.source != source) releaseIfUnused(previous.source)
        } else {
            values.put("added", now)
            index.writableDatabase.insertOrThrow("items", null, values)
        }
        return item
    }

    private fun hasGrant(uri: Uri, grants: Set<Uri>? = null, allowGallery: Boolean = true): Boolean {
        val required = PhoneInbox.parentTree(uri) ?: uri
        if (grants != null) return required in grants
        if (resolver.persistedUriPermissions.any { it.uri == required && it.isReadPermission }) return true
        return allowGallery && DeviceGallery.isChild(uri) && DeviceGallery.readable(app, uri)
    }

    private fun releaseIfUnused(source: String) {
        val uri = source.toUri()
        if (uri.scheme == "content" && !PhoneInbox.isChild(uri) && find("source", source) == null) {
            try { resolver.releasePersistableUriPermission(uri, readGrant) }
            catch (_: Exception) { /* Already expired or revoked. */ }
        }
    }

    private fun available(item: MemoryItem, grants: Set<Uri>? = null): Boolean = when {
        item.builtin -> true
        item.isPrivateCopy -> File(item.source.toUri().path.orEmpty()).isFile
        else -> hasGrant(item.source.toUri(), grants)
    }

    private fun readable(item: MemoryItem, grants: Set<Uri>? = null): Boolean = try {
        available(item, grants) && openMemoryAsset(app, item.source).use { true }
    } catch (_: Exception) { false }

    private fun unavailable(item: MemoryItem): MemoryItem {
        cacheFile(item).delete()
        return item.copy(missing = true, coverPath = null)
    }

    private fun decorate(item: MemoryItem, grants: Set<Uri>? = null): MemoryItem {
        val cover = cacheFile(item)
        if (!readable(item, grants)) return unavailable(item)
        val ready = cover.isFile || run {
            loadPoster(item, 1024, cover)?.recycle()
            cover.isFile
        }
        return item.copy(missing = false, coverPath = if (ready) cover.absolutePath else null)
    }

    private data class Selection(val name: String, val bytes: Long, val mime: String, val taken: Long)
    private fun describe(uri: Uri): Selection {
        var name = ""
        var size = -1L
        var taken = 0L
        try {
            resolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    fun column(key: String): String? = it.getColumnIndex(key).takeIf { n -> n >= 0 }?.let(it::getString)
                    name = column(OpenableColumns.DISPLAY_NAME).orEmpty()
                    size = column(OpenableColumns.SIZE)?.toLongOrNull() ?: -1L
                    taken = column(MediaStore.MediaColumns.DATE_TAKEN)?.toLongOrNull() ?: 0L
                }
            }
        } catch (_: Exception) { /* Some DocumentsProviders expose only a descriptor. */ }
        val type = try { resolver.getType(uri).orEmpty() } catch (_: Exception) { "" }
        return Selection(name, size, type, taken)
    }

    private data class Staged(val file: File, val digest: String)
    private fun stage(uri: Uri, expected: Long): Staged {
        copies.mkdirs()
        // Only one import runs at a time. Discard incomplete writes left by process death.
        copies.listFiles { _, name -> name.startsWith("import-") && name.endsWith(".part") }
            ?.forEach { it.delete() }
        val reserve = 16L * 1024 * 1024
        if (expected > 0 && expected > copies.usableSpace - reserve) throw LibraryProblem("头显可用空间不足")
        val file = File.createTempFile("import-", ".part", copies)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            openContent(app, uri).use { fd ->
                val length = fd.length
                fd.createInputStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var checkAt = 0L
                        var count = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw LibraryProblem("导入已取消")
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (count >= checkAt) {
                                if (copies.usableSpace <= reserve) throw LibraryProblem("头显可用空间不足")
                                checkAt += 8L * 1024 * 1024
                            }
                            digest.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                            count += n
                        }
                        if (count == 0L || (length > 0 && count != length)) throw LibraryProblem("副本不完整，请重试")
                        output.fd.sync()
                    }
                }
            }
            return Staged(file, digest.digest().hexDigest())
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun inspect(source: String, info: Selection, now: Long): MemoryItem {
        val id = UUID.randomUUID().toString()
        val isPhoto = info.mime.startsWith("image/") ||
            info.name.substringAfterLast('.').lowercase() in InboxEntry.photos
        val rawTitle = info.name.substringBeforeLast('.').replace(Regex("[\\p{Cntrl}]"), " ").trim()
        val title = if (rawTitle.isEmpty() || rawTitle.matches(Regex("[0-9a-fA-F]{32,}"))) {
            if (isPhoto) "我的照片" else "我的影片"
        } else rawTitle.take(80)
        val knownDate = info.taken.takeIf { it in 1..now + 86400000L }
        val item = MemoryItem(id, title, source, isPhoto = isPhoto, dateMs = knownDate ?: now,
            isImportedDate = knownDate == null, sizeBytes = info.bytes)
        try {
            return if (isPhoto) inspectPhoto(item) else inspectVideo(item, info.name)
        } catch (e: NeedsCopyException) {
            throw NeedsCopyException(if (e.sizeBytes > 0) e.sizeBytes else info.bytes)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw LibraryProblem(if (isPhoto) "这张照片无法解码，请尝试 JPEG 或 PNG" else "无法读取影片，请选择可播放的本地视频", e)
        }
    }

    // Share the same media probes for built-ins, persisted grants and app-private copies.
    private fun showcaseItem(file: String): MemoryItem {
        val id = AppleShowcase.id(file)
        val item = MemoryItem(id, AppleShowcase.reels[file] ?: file.substringBeforeLast('.'), AppleShowcase.source(file),
            isPhoto = file.endsWith(".heic"), builtin = true)
        return if (item.isPhoto) inspectPhoto(item) else inspectVideo(item, file)
    }

    private fun inspectPhoto(item: MemoryItem): MemoryItem {
        var width = 0
        var height = 0
        var codec = ""
        val length = openMemoryAsset(app, item.source).use { it.length }
        var animated = false
        var transparent = false
        val pair = StereoPhotos.read(app, item.source)
        if (pair != null) {
            width = pair.width
            height = pair.height
            codec = "HEIC"
        } else {
            decodePhoto(item, 128) { info ->
                width = info.size.width
                height = info.size.height
                codec = info.mimeType.substringAfter('/').uppercase()
                animated = info.isAnimated
            }.let { sample ->
                try {
                    // A PNG container can have an entirely opaque alpha plane.
                    // Keep the normal projection matte in that case.
                    if (sample.hasAlpha()) {
                        val pixels = IntArray(sample.width * sample.height)
                        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
                        transparent = pixels.any { (it ushr 24) < 255 }
                    }
                } finally { sample.recycle() }
            }
        }
        val captured = if (item.isImportedDate) try {
            openMemoryAsset(app, item.source).use { file ->
                file.createInputStream().use {
                    val stamp = ExifInterface(it).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    CaptureFields.photoTime(stamp)?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
                }
            }
        } catch (_: Exception) { null } else null
        return item.copy(layout = if (pair == null) Layout.MONO else Layout.MULTIVIEW,
            width = width, height = height, codec = codec, animated = animated, transparent = transparent,
            sizeBytes = length, dateMs = captured ?: item.dateMs, isImportedDate = item.isImportedDate && captured == null)
    }

    private fun inspectVideo(item: MemoryItem, name: String): MemoryItem {
        return openMemoryAsset(app, item.source).use { fd ->
            val signal = MediaProbe.inspect(fd.length) { pos, n ->
                val buffer = ByteArray(n)
                try {
                    if (Os.pread(fd.fileDescriptor, buffer, 0, n, fd.startOffset + pos) == n) buffer else byteArrayOf()
                } catch (e: android.system.ErrnoException) { throw IOException(e) }
            }
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                fun extract(key: Int) = reader.extractMetadata(key)
                val rotated = extract(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { it % 180 != 0 } == true
                val w = extract(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = extract(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (w <= 0 || h <= 0) throw LibraryProblem("没有视频画面")
                val duration = extract(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val captured = if (item.isImportedDate) {
                    CaptureFields.videoTime(extract(MediaMetadataRetriever.METADATA_KEY_DATE))
                } else null
                item.copy(
                    layout = MediaProbe.suggest(signal, name, w, h),
                    width = if (rotated) h else w, height = if (rotated) w else h,
                    durationMs = duration, codec = signal.codec, sizeBytes = fd.length,
                    dateMs = captured ?: item.dateMs, isImportedDate = item.isImportedDate && captured == null
                )
            }
        }
    }

    private fun decodePhoto(
        item: MemoryItem,
        size: Int,
        onHeader: (ImageDecoder.ImageInfo) -> Unit = {}
    ) = decodeSized(ImageDecoder.createSource(Callable { openMemoryAsset(app, item.source) }), size, onHeader)

    private fun decodeSized(
        data: ImageDecoder.Source,
        size: Int,
        onHeader: (ImageDecoder.ImageInfo) -> Unit = {}
    ): Bitmap {
        return ImageDecoder.decodeBitmap(data) { decoder, info, _ ->
            onHeader(info)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val ratio = size.coerceIn(1, 4096).toDouble() / max(info.size.width, info.size.height)
            if (ratio < 1) decoder.setTargetSize(
                (ratio * info.size.width).roundToInt().coerceAtLeast(1),
                (ratio * info.size.height).roundToInt().coerceAtLeast(1)
            )
        }
    }

    fun photo(item: MemoryItem, maxSize: Int = 2048): Bitmap? = try {
        if (!item.isPhoto || item.missing || !available(item)) null else decodePhoto(item, maxSize)
    } catch (_: Exception) { null }

    private fun movieFrame(item: MemoryItem): Bitmap? = openMemoryAsset(app, item.source).use { fd ->
        MediaMetadataRetriever().use { reader ->
            reader.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
            val at = minOf(1_300L, item.durationMs.coerceAtLeast(0) / 3) * 1000
            // Request a bounded frame even for 8K sources. Avoid a black opening frame.
            val w = if (item.layout == Layout.SBS) 2048 else 1024
            val h = if (item.layout == Layout.TOP_BOTTOM) 2048 else 1024
            val frame = reader.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST, w, h)
                ?: reader.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
                ?: return@use null
            val cw = if (item.layout == Layout.SBS) (frame.width / 2).coerceAtLeast(1) else frame.width
            val ch = if (item.layout == Layout.TOP_BOTTOM) (frame.height / 2).coerceAtLeast(1) else frame.height
            Bitmap.createBitmap(frame, 0, 0, cw, ch).also { if (it !== frame) frame.recycle() }
        }
    }

    private fun cacheFile(item: MemoryItem): File {
        require(validId.matches(item.id))
        // The phone can replace an original at the same URI. Also invalidate Compose's cover key.
        val revision = item.contentHash?.takeIf { !item.isPrivateCopy && validDigest.matches(it) }
            ?.let { "-" + it.take(16) }.orEmpty()
        val ext = if (item.transparent || item.animated) "png" else "jpg"
        val slot = "${item.id}-${item.layout.name}$revision.$ext"
        return File(covers, slot)
    }

    private fun makePoster(item: MemoryItem): Bitmap? {
        val preview = StereoPhotos.preview(app, item)
        if (preview != null) {
            if (!item.spatialPhoto && !item.hasReelPair) return preview
            return Bitmap.createBitmap(preview, 0, 0, preview.width / 2, preview.height)
                .also { preview.recycle() }
        }
        return if (item.isPhoto) photo(item, 1024) else movieFrame(item)
    }

    private fun cachePoster(file: File, image: Bitmap) {
        covers.mkdirs()
        val temp = File.createTempFile("cover-", ".tmp", covers)
        try {
            val format = if (file.extension == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            if (temp.outputStream().use { image.compress(format, 88, it) }) {
                temp.renameTo(file)
            }
        } finally { temp.delete() }
    }

    /** Single eye only, suitable for thumbnails. Never use this as a stereo image. */
    @Synchronized
    fun poster(item: MemoryItem, maxSize: Int = 1024): Bitmap? =
        if (item.missing || !readable(item)) null else loadPoster(item, maxSize)

    /** Read-only 512 px image shared by the ball and wall. Keep the owning
     * poster() API separate: callers of that API can recycle their result.
     * A cache hit still has to pass the current grant and open checks. */
    internal fun sharedPoster(item: MemoryItem): Bitmap? {
        if (item.missing) return null
        railPosters.get(item)?.let { return it.takeIf { readable(item) } }
        return synchronized(this) {
            if (!readable(item)) null else
                railPosters.get(item) ?: loadPoster(item,512)?.also { railPosters.put(item,it) }
        }
    }

    private fun loadPoster(item: MemoryItem, maxSize: Int, file: File = cacheFile(item)): Bitmap? {
        return try {
            // Rail thumbnails can decode the on-disk JPEG at half resolution
            // directly instead of allocating a 1024px image and rescaling it.
            val cached = if (file.isFile) try {
                decodeSized(ImageDecoder.createSource(file), maxSize)
            } catch (_: IOException) { null } else null
            val bitmap = cached ?: makePoster(item)?.also {
                try { cachePoster(file, it) } catch (_: IOException) { /* A full cache cannot block playback. */ }
            } ?: return null
            val ratio = maxSize.coerceIn(1, 4096).toDouble() / max(bitmap.width, bitmap.height)
            if (ratio >= 1) bitmap else Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * ratio).roundToInt().coerceAtLeast(1),
                (bitmap.height * ratio).roundToInt().coerceAtLeast(1), true
            ).also { if (it !== bitmap) bitmap.recycle() }
        } catch (_: Exception) { null }
    }

    private fun update(id: String, changes: ContentValues) {
        if (index.writableDatabase.update("items", changes, "id = ?", arrayOf(id)) == 0) {
            throw LibraryProblem("这段记忆已移除")
        }
    }

    private fun find(column: String, value: String): MemoryItem? = index.readableDatabase.query(
        "items", null, "$column = ?", arrayOf(value), null, null, null, "1"
    ).use { if (it.moveToFirst()) it.item() else null }

    private fun requireItem(id: String) = find("id", id) ?: throw LibraryProblem("这段记忆已移除")
}

private fun MemoryItem.values() = ContentValues().apply {
    put("id", id)
    put("title", title)
    put("source", source)
    put("is_photo", isPhoto)
    put("layout", layout.name)
    put("width", width)
    put("height", height)
    put("duration_ms", durationMs)
    put("date_ms", dateMs)
    put("mood", mood)
    put("builtin", builtin)
    put("is_imported_date", isImportedDate)
    put("codec", codec)
    put("size_bytes", sizeBytes)
    put("copied", isPrivateCopy)
    put("animated", animated)
    put("transparent", transparent)
}

private fun Cursor.item(): MemoryItem {
    fun text(name: String): String = getString(getColumnIndexOrThrow(name))
    fun number(name: String): Long = getLong(getColumnIndexOrThrow(name))
    val layout = text("layout")
    val builtin = number("builtin") != 0L
    return MemoryItem(
        id = text("id"), title = text("title"), source = text("source"),
        isPhoto = number("is_photo") != 0L,
        layout = Layout.entries.find { it.name == layout } ?: Layout.UNKNOWN,
        width = number("width").toInt(), height = number("height").toInt(),
        durationMs = number("duration_ms"), dateMs = number("date_ms"),
        mood = text("mood"), builtin = builtin,
        isImportedDate = number("is_imported_date") != 0L, codec = text("codec"),
        sizeBytes = number("size_bytes"), isPrivateCopy = number("copied") != 0L,
        contentHash = getString(getColumnIndexOrThrow("digest")),
        animated = number("animated") != 0L, transparent = number("transparent") != 0L,
        addedMs = if (!builtin) number("added") else 0L
    )
}

private class Catalog(
    private val context: Context,
    private val inspectDemo: (String) -> MemoryItem
) : SQLiteOpenHelper(context, "memory.db", null, 4) {
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // This device can be upgraded from a showcase build without a schema
        // change. Retire only discontinued bundled rows, never a user file.
        val shipped = context.assets.list("showcase").orEmpty()
        if (!db.isReadOnly && "IMG_5888.mov" !in shipped) {
            val obsolete = if ("IMG_5884.heic" in shipped)
                "builtin=1 AND id!='apple-5884'" else "builtin=1"
            val old = db.query("items", arrayOf("id"), obsolete, null,null,null,null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            if (old.isNotEmpty()) {
                db.delete("items",obsolete,null)
                File(context.cacheDir,"memory-covers").listFiles()?.forEach { cover ->
                    if (old.any { id -> cover.name.startsWith("$id-") } && cover.extension == "jpg")
                        cover.delete()
                }
            }
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE items (
                id TEXT PRIMARY KEY, title TEXT NOT NULL, source TEXT UNIQUE NOT NULL,
                picked TEXT UNIQUE, digest TEXT UNIQUE, added INTEGER NOT NULL,
                is_photo INTEGER NOT NULL, layout TEXT NOT NULL, width INTEGER NOT NULL,
                height INTEGER NOT NULL, duration_ms INTEGER NOT NULL, date_ms INTEGER NOT NULL,
                mood TEXT NOT NULL, builtin INTEGER NOT NULL, is_imported_date INTEGER NOT NULL,
                codec TEXT NOT NULL, size_bytes INTEGER NOT NULL, copied INTEGER NOT NULL,
                animated INTEGER NOT NULL DEFAULT 0, transparent INTEGER NOT NULL DEFAULT 0
            )"""
        )
        addDemos(db)
    }

    fun addDemos(db: SQLiteDatabase, files: List<String> = AppleShowcase.all) {
        val available = context.assets.list("showcase").orEmpty().toSet()
        for (file in files) {
            if (file !in available) continue
            val item = inspectDemo(file)
            // The original shelf uses ranks 4..1 and the optional photo uses 0.
            val rank = when (file) {
                in AppleShowcase.defaults -> AppleShowcase.defaults.size - AppleShowcase.defaults.indexOf(file)
                in AppleShowcase.reels -> -1 - AppleShowcase.reels.keys.indexOf(file)
                else -> 0
            }
            db.insertWithOnConflict("items", null, item.values().apply { put("added", rank) },
                SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Add columns before addDemos() can insert any rows. Re-inspect old flat
        // images once, including private copies whose filename ends in .image.
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE items ADD COLUMN animated INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE items ADD COLUMN transparent INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE items SET layout='UNKNOWN' WHERE builtin=0 AND is_photo=1 AND layout='MONO' AND codec NOT IN ('JPEG','HEIC','HEIF')")
        }
        if (oldVersion < 2) {
            // Replace only the old test reels. Preserve imported rows, copies, labels and grants.
            db.delete("items", "builtin = 1 AND id IN ('sunset','aurora','eyes')", null)
            // Older versions marked all photos as flat. Schedule one inspection after migration.
            db.execSQL("""UPDATE items SET layout='UNKNOWN' WHERE builtin=0 AND is_photo=1
                AND layout='MONO' AND codec IN ('HEIF','HEIC')""")
            addDemos(db, AppleShowcase.defaults)
        }
        if (oldVersion < 3) addDemos(db, AppleShowcase.reels.keys.toList())
    }
}
