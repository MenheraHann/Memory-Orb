package com.wultonhan.memory

internal const val PHONE_FOLDER = "primary:DCIM/FromPicoApp"

// Each grant is separate. Keep the original preference key so a 0.18 phone
// subscription remains usable without reauthorising or granting DCIM.
internal enum class InboxFolder(val root: String, val key: String, val label: String) {
    PHONE(PHONE_FOLDER, "active", "手机传输"),
    CAMERA("primary:DCIM/Camera", "camera_active", "头显相机");

    val path = root.removePrefix("primary:")
    val relativePath = "$path/"

    fun owns(documentId: String): Boolean {
        val name = documentId.substringAfterLast('/')
        return documentId == "$root/$name" && name.isNotBlank() && !name.startsWith('.') &&
            '\\' !in name && name.none { it.isISOControl() } && !encodedPath.containsMatchIn(name)
    }

    private companion object {
        val encodedPath = Regex("""%2f|%5c|%00|^%2e""", RegexOption.IGNORE_CASE)
    }
}

internal data class InboxEntry(
    val documentId: String,
    val mime: String,
    val size: Long,
    val modified: Long,
    val partial: Boolean = false,
    val folder: InboxFolder = InboxFolder.PHONE,
    // The same file has the same logical document ID and receipt on both providers.
    val mediaUri: String? = null,
    val takenMs: Long = 0L
) {
    val name = documentId.substringAfterLast('/')
    val stamp = "$documentId:$size:$modified"

    // Provider filtering, album mode and the stability queue all validate the
    // same immutable row. Parse its path and media type once per observation.
    private enum class Kind { PHOTO, VIDEO }
    private val kind = classify()
    val eligible get() = kind != null
    fun allowed(includeVideo: Boolean) = eligible && (includeVideo || kind == Kind.PHOTO)

    private fun classify(): Kind? {
        if (partial || size <= 0L || !folder.owns(documentId)) return null
        if (name.startsWith('~') || unsafe.containsMatchIn(name)) return null
        val type = mime.substringBefore(';').trim().lowercase()
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            type.startsWith("image/") -> if ('.' !in name || ext in photos) Kind.PHOTO else null
            type.startsWith("video/") -> if ('.' !in name || ext in videos) Kind.VIDEO else null
            type.isNotEmpty() && type != "application/octet-stream" -> null
            ext in photos -> Kind.PHOTO
            ext in videos -> Kind.VIDEO
            else -> null
        }
    }

    companion object {
        private val unsafe = Regex("""\.(tmp|temp|part|partial|pending|download|crdownload)\.""",
            RegexOption.IGNORE_CASE)
        val photos = setOf("jpg", "jpeg", "jfif", "jpe", "ico", "heic", "heif", "png", "webp", "avif", "bmp", "gif")
        private val videos = setOf("mov", "mp4", "m4v", "mkv", "webm", "3gp", "3gpp", "avi")
    }
}

/** Single worker. Each observation is a full snapshot with persisted successes omitted.
 * All times are monotonic milliseconds. Keep retry state only while the version is present. */
internal class InboxQueue {
    private class Candidate(val entry: InboxEntry, var readyAt: Long, var failures: Int = 0)
    private val pending = mutableMapOf<String, Candidate>()
    val onlyBackoff get() = pending.isNotEmpty() && pending.values.all { it.failures >= 3 }
    var nextDelay: Long = IDLE
        private set

    fun observe(entries: List<InboxEntry>, now: Long): List<InboxEntry> {
        val snapshot = entries.associateBy { it.documentId }
        pending.keys.retainAll(snapshot.keys)
        nextDelay = IDLE
        val ready = mutableListOf<InboxEntry>()
        for ((id, entry) in snapshot) {
            if (!entry.eligible) {
                pending.remove(id)
                continue
            }
            val previous = pending[id]
            val candidate = if (previous != null && previous.entry == entry) previous else {
                Candidate(entry, now + STABILITY).also { pending[id] = it }
            }
            if (now >= candidate.readyAt && ready.size < BATCH) {
                ready += entry
            } else {
                // Keep tracking the tail of large batches while the first six are processed.
                nextDelay = minOf(nextDelay, (candidate.readyAt - now).coerceAtLeast(MIN_DELAY))
            }
        }
        return ready
    }

    /** Report a persistent failure once per file version. Other files keep progressing. */
    fun failed(entry: InboxEntry, now: Long): Boolean {
        val candidate = pending[entry.documentId] ?: return false
        if (candidate.entry != entry) return false
        val delay = when (++candidate.failures) {
            1 -> 2_000L
            2 -> 4_000L
            else -> 60_000L
        }
        candidate.readyAt = now + delay
        nextDelay = minOf(nextDelay, delay)
        return candidate.failures == 3
    }

    private companion object {
        const val STABILITY = 1_200L
        const val IDLE = 2_000L
        const val MIN_DELAY = 200L
        const val BATCH = 6
    }
}

/** Hash streaming bytes only once per unseen version. Never retain a full video in memory. */
internal fun contentDigest(input: java.io.InputStream, expected: Long, checkActive: () -> Unit): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var count = 0L
    while (true) {
        checkActive()
        val n = input.read(buffer)
        if (n < 0) break
        count += n
        check(count <= expected)
        digest.update(buffer, 0, n)
    }
    check(count == expected && count > 0L)
    return digest.digest().hexDigest()
}

internal fun ByteArray.hexDigest(): String {
    val digits = "0123456789abcdef"
    return buildString(size * 2) {
        for (byte in this@hexDigest) {
            val n = byte.toInt() and 255
            append(digits[n ushr 4])
            append(digits[n and 15])
        }
    }
}
