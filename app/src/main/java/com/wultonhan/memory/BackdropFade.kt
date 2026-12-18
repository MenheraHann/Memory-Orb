package com.wultonhan.memory

/** The crown changes the OS blend for the whole Stage. Two adjacent levels
 * are the smallest usable interval. Animate scenery locally between them. */
internal object BackdropFade {
    const val FULL = 100
    const val ROOM = FULL - 1
    const val DURATION_MS = 460

    fun opacity(level: Int): Float = if (level <= ROOM) 0f else 1f

    // Without an actual passthrough surface a transparent Progressive Stage
    // can reveal a black clear colour. Keep the old OS blend in that case.
    fun resolve(opacity: Float, hasPortal: Boolean): Float =
        if (hasPortal) opacity.coerceIn(0f, 1f) else 1f
}

internal data class BackdropReadback(
    val level: Int,
    val minLevel: Int,
    val maxLevel: Int,
    val opacity: Float,
    val sceneryEnabled: Boolean,
    val portalReady: Boolean,
    val portalEnabled: Boolean,
    val lightingReady: Boolean,
)
