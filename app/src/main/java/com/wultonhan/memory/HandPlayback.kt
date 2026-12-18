package com.wultonhan.memory

/** Applied once when the movie playing in the hand is placed on the projector.
 * Compare the current lap's media time, never grip time or a saved bookmark. */
internal object HandPlayback {
    const val RESUME_PERCENT = 5

    fun shouldResume(positionMs: Long, durationMs: Long): Boolean {
        if (positionMs <= 0L || positionMs >= durationMs) return false
        // Floor the threshold, not the current percentage. Split before
        // multiplying to keep the comparison exact even for large timestamps.
        val threshold = durationMs / 100 * RESUME_PERCENT + durationMs % 100 * RESUME_PERCENT / 100
        return positionMs > threshold
    }
}
