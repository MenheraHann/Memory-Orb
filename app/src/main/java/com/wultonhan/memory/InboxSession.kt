package com.wultonhan.memory

import java.util.concurrent.CancellationException

/** A new arrival can appear during a movie. If it would replace the playing
 * source (including the sole fallback still), wait for its release. */
internal fun canPublishInbox(
    rows: List<MemoryItem>, playing: MemoryItem?, gripping: Boolean, preview: String?
): Boolean {
    if (gripping || preview != null) return false
    if (playing == null) return true
    if (playing.builtin && rows.any { !it.builtin }) return false
    return rows.any { it.id == playing.id && !it.missing && it.source == playing.source &&
        it.layout == playing.layout && it.contentHash == playing.contentHash }
}

/** A first read is the persisted catalogue, not a transfer. Reconcile
 * committed rows after an interrupted scan and carry over any IDs not
 * yet shown. The device catalogue has already removed aliases and copies. */
internal fun MemoryArchive.pendingArrivals(
    previous: MemoryArchive?, waiting: Set<String>
): Set<String> {
    if (previous == null) return emptySet()
    return buildSet {
        for (row in items) if (!row.builtin && !row.missing &&
            (row.id in waiting || previous.item(row.id) == null)) add(row.id)
    }
}

/** The receipt outlives removal from the album so an unchanged file stays removed.
 * Source or digest duplicates are successful receipts too, but emit no arrival. */
internal class InboxSession {
    private val queue = InboxQueue()
    val nextDelay get() = queue.nextDelay
    val onlyBackoff get() = queue.onlyBackoff

    data class Changes(val ids: Set<String>, val failed: Boolean, val pending: Boolean,
                       val draining: Boolean) {
        // InboxQueue limits disk work per poll, not the visible arrival
        // count. If the remaining files are unstable or failed, release
        // the completed part rather than blocking on their retry timers.
        fun shouldPublish(committed: Boolean, manual: Boolean) =
            committed && !draining || manual && !pending
    }

    fun collect(
        entries: List<InboxEntry>, now: () -> Long,
        seen: (String) -> String?, record: (InboxEntry) -> Unit,
        receive: (InboxEntry) -> String?
    ): Changes {
        val remaining = entries.filter { seen(it.documentId) != it.stamp }.sortedBy { it.modified }
        val changed = mutableSetOf<String>()
        var accepted = 0
        var failed = false
        for (entry in queue.observe(remaining, now())) {
            try {
                receive(entry)?.let { changed.add(it) }
                record(entry)
                accepted++
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (queue.failed(entry, now())) failed = true
            }
        }
        val pending = accepted < remaining.size
        return Changes(changed, failed, pending, pending && accepted > 0 && !failed)
    }
}
