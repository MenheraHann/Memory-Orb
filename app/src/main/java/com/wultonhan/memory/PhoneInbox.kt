package com.wultonhan.memory

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import androidx.core.content.edit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

internal enum class InboxMode(val button: String) {
    OFF("选择文件夹"), ACTIVE("同步已开"), PAUSED("继续同步"), LOST("重新授权"), ERROR("检查同步")
}

/** Independent read-only SAF grants. Never query DCIM itself or any sibling directories. */
internal object PhoneInbox {
    private const val AUTHORITY = "com.android.externalstorage.documents"
    fun initial(folder: InboxFolder): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, folder.root)
    fun tree(folder: InboxFolder): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, folder.root)
    private fun children(folder: InboxFolder): Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(tree(folder), folder.root)
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

    fun document(entry: InboxEntry): Uri {
        require(entry.eligible)
        return DocumentsContract.buildDocumentUriUsingTree(tree(entry.folder), entry.documentId)
    }

    // Require an exact canonical match between tree, document ID, and URI,
    // including when a saved row is reopened after a restart.
    fun parentTree(uri: Uri): Uri? {
        if (uri.scheme != "content" || uri.authority != AUTHORITY) return null
        val parts = uri.pathSegments
        if (parts.size != 4 || parts[0] != "tree" || parts[2] != "document") return null
        val folder = InboxFolder.entries.find { it.root == parts[1] && it.owns(parts[3]) } ?: return null
        return tree(folder).takeIf { uri == DocumentsContract.buildDocumentUriUsingTree(it, parts[3]) }
    }

    fun isChild(uri: Uri) = parentTree(uri) != null

    // The single-file picker may expose the very same document without the tree prefix.
    fun alternate(uri: Uri): Uri? {
        if (uri.scheme != "content" || uri.authority != AUTHORITY) return null
        if (isChild(uri)) return DocumentsContract.buildDocumentUri(AUTHORITY, uri.lastPathSegment!!)
        val parts = uri.pathSegments
        if (parts.size != 2 || parts[0] != "document" ||
            uri != DocumentsContract.buildDocumentUri(AUTHORITY, parts[1])) return null
        val folder = InboxFolder.entries.find { it.owns(parts[1]) } ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(tree(folder), parts[1])
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences("phone_inbox", Context.MODE_PRIVATE)

    fun includesVideos(context: Context) = preferences(context).getBoolean("with_videos",true)
    fun hasConfiguredFolder(context: Context) = InboxFolder.entries.any { preferences(context).contains(it.key) }

    fun paused(context: Context, folder: InboxFolder) = !preferences(context).getBoolean(folder.key, true)

    fun setVideoSync(context: Context, enabled: Boolean) {
        preferences(context).edit { putBoolean("with_videos",enabled) }
    }

    fun setActive(context: Context, folder: InboxFolder, active: Boolean) {
        preferences(context).edit { putBoolean(folder.key, active) }
    }

    fun modes(context: Context): Map<InboxFolder, InboxMode> {
        val prefs = preferences(context)
        val reads = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.mapTo(hashSetOf()) { it.uri }
        return InboxFolder.entries.associateWith { folder ->
            when {
                !prefs.contains(folder.key) -> InboxMode.OFF
                tree(folder) !in reads -> InboxMode.LOST
                prefs.getBoolean(folder.key, false) -> InboxMode.ACTIVE
                else -> InboxMode.PAUSED
            }
        }
    }

    fun entries(
        resolver: ContentResolver, folder: InboxFolder, at: Uri = children(folder)
    ): List<InboxEntry> {
        require(at == children(folder) || parentTree(at) == tree(folder))
        return checkNotNull(resolver.query(at, columns, null, null, null)).use { cursor ->
            val indexes = columns.map { cursor.getColumnIndexOrThrow(it) }
            buildList {
                while (cursor.moveToNext()) {
                    val entry = InboxEntry(
                        cursor.getString(indexes[0]).orEmpty(), cursor.getString(indexes[1]).orEmpty(),
                        cursor.getLong(indexes[2]), cursor.getLong(indexes[3]),
                        cursor.getInt(indexes[4]) and Document.FLAG_PARTIAL != 0, folder
                    )
                    if (entry.eligible) add(entry)
                }
            }
        }
    }

    // Treat system notifications only as wake-ups. Do not query the rest of the gallery.
    // A provider can omit notifications, so always keep the bounded foreground fallback.
    suspend fun watch(resolver: ContentResolver, folders: Set<InboxFolder>, events: Channel<Unit>,
                      poll: suspend () -> Long) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { events.trySend(Unit) }
        }
        try {
            for (uri in folders.map(::children) + folders.map(::tree) + listOf(
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))) {
                try { resolver.registerContentObserver(uri, true, observer) }
                catch (_: RuntimeException) { /* Restricted providers still work by timer. */ }
            }
            while (true) {
                val wait = poll()
                if (wait <= 0) return
                // Coalesce write notifications without adding delay to the
                // stability timer or restarting the current import batch.
                if (withTimeoutOrNull(wait) { events.receive() } != null) {
                    kotlinx.coroutines.delay(120)
                }
            }
        } finally {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }
}
