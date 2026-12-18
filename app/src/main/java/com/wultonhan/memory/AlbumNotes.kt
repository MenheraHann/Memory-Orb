package com.wultonhan.memory

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A single text editor for both appearances of the same memory. The card
 * is anchored once, independently of text focus, the keyboard and the hands. */
internal class AlbumNotes(
    private val path: ProjectionPath,
    private val store: TextNoteStore
) : AutoCloseable {
    var pinnedId by mutableStateOf<String?>(null)
        private set
    private var orbit by mutableStateOf<PaletteArc?>(null)
    val cardPoint get() = orbit?.card()
    var railSource: StagePoint? = null
    val cardSource get() = orbit?.center ?: railSource
    private var typing: ((Boolean) -> Unit)? = null
    fun returnPoint(id: String) = path.pose?.takeIf { id == path.previewId }
    var editingId by mutableStateOf<String?>(null)
        private set
    var editedText by mutableStateOf("")
    var revision by mutableIntStateOf(0)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var closed = false

    fun get(id: String) = store.get(id)

    // A real pickup commits a typed note just like picking up a floating orb.
    // A failed write leaves the editor intact so the user can try again.
    fun finishPanel(id: String): Boolean {
        if (pinnedId != null) return true
        if (editingId == id && editedText.isNotBlank()) return save(id)
        dismiss(id)
        return true
    }

    fun pin(id: String, arc: PaletteArc, onTyping: ((Boolean) -> Unit)? = null) {
        if (closed || pinnedId == id) return
        editingId?.let(::dismiss)
        orbit = arc
        typing = onTyping
        pinnedId = id
    }

    fun beginEdit(id: String) {
        if (closed || editingId == id || pinnedId?.let { it != id } == true) return
        error = null
        editedText = get(id).orEmpty()
        editingId = id
        typing?.invoke(true)
    }

    fun save(id: String): Boolean {
        if (closed || editingId != id) return false
        if (editedText.isBlank()) {
            error = "输入描述后按回车"
            return false
        }
        if (!store.save(id,editedText)) {
            error = "暂时无法保存，请重试"
            return false
        }
        revision++
        dismiss(id)
        return true
    }

    // Picking up the floating orb also commits a non-empty edit. Releasing
    // the original pinch and losing keyboard focus never commit anything.
    fun takeBack(id: String): Boolean {
        if (pinnedId != id) return false
        val onTyping = typing
        typing = null // The same pinch is closing the whole editor, not just the keyboard.
        if (editingId == id && editedText.isNotBlank() && !save(id)) {
            typing = onTyping
            return false
        }
        dismiss(id)
        return true
    }

    fun dismiss(id: String) {
        if (editingId == id) {
            editingId = null
            editedText = ""
            error = null
            typing?.invoke(false)
        }
    }

    fun unpin(id: String) {
        if (pinnedId != id) return
        typing = null
        dismiss(id)
        pinnedId = null
        orbit = null
    }

    fun remove(id: String) {
        dismiss(id)
        store.remove(id)
        revision++
    }

    override fun close() {
        closed = true
        pinnedId?.let(::unpin)
        editingId?.let(::dismiss)
    }
}
