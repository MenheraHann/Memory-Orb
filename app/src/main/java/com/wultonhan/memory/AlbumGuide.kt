package com.wultonhan.memory

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** The current page survives Home. Only closing the guide dismisses the first-run offer. */
internal class AlbumGuide(private var seen: Boolean, private val markSeen: () -> Unit) {
    var page by mutableIntStateOf(-1)
        private set
    val visible get() = page >= 0
    var onLayout: ((android.view.View, androidx.compose.ui.geometry.Rect) -> Unit)? = null

    fun offer() {
        if (!seen && !visible) open()
    }

    fun open() { page = 0 }

    fun move(next: Int) {
        if (visible && next in 0..4) page = next
    }

    fun close() {
        if (!visible) return
        page = -1
        if (!seen) {
            seen = true
            markSeen()
        }
    }
}
