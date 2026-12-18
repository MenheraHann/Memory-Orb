package com.wultonhan.memory

/** One per native player, including the optional calibrated audio channel. */
internal class PlaybackRate {
    companion object {
        val options = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)
    }

    var applied = 1f
        private set

    // Prepare, resume and seek can reset a native clock. Reassert a custom
    // rate on each of those boundaries, leaving ordinary playback untouched.
    fun apply(speed: Float, write: (Float) -> Boolean, read: () -> Float): Boolean {
        if (speed !in options) return false
        if (applied == 1f && speed == 1f) return true
        if (runCatching { write(speed) }.getOrDefault(false)) {
            applied = speed
        } else {
            // Some backends report no change if a rate is already active.
            // Keep the last confirmed selection when a codec rejects a rate.
            runCatching { read() }.getOrNull()?.takeIf { it in options }?.let { applied = it }
        }
        return applied == speed
    }
}

/** Some native players acknowledge a rate even when their clock stays
 * at 1x (notably files with no audio track). Confirm against media time.
 * Ignore buffering, the post-seek settling interval and discontinuities. */
internal class PlaybackClockCheck {
    private var baseline = -1L
    private var media = 0L
    private var since = -1L

    fun reset() {
        baseline = -1L
        since = -1L
    }

    fun ignored(now: Long, position: Long, requested: Float): Boolean {
        if (requested == 1f) return false
        if (since < 0L) since = now
        if (now - since < 350L) return false
        if (baseline < 0L || position < media) {
            baseline = now
            media = position
        }
        val elapsed = now - baseline
        if (elapsed < 1080L) return false
        val progressed = position - media
        baseline = now
        media = position
        return kotlin.math.abs(progressed - elapsed) < elapsed * .08f
    }
}
