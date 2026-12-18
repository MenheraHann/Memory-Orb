package com.wultonhan.memory

/** One palm key press owns one action. An Up can arrive before the final frame,
 * so also check the elapsed time when releasing the button. */
internal class RailRefresh(private val started: Long) {
    enum class Action { RELOAD, MANAGE }
    companion object { const val HOLD_MS = 900 }
    private var consumed = false

    fun progress(now: Long) = ((now - started) / HOLD_MS.toFloat()).coerceIn(0f, 1f)

    fun poll(now: Long, released: Boolean): Action? {
        if (consumed) return null
        val long = now - started >= HOLD_MS
        if (!long && !released) return null
        consumed = true
        return if (long) Action.MANAGE else Action.RELOAD
    }
}
