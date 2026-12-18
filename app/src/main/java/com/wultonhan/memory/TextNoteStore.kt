package com.wultonhan.memory

import android.content.Context

/** Each media id is shared by the two rails. Keep the existing preference file
 * so upgrading from a dictated note does not require migrating the library. */
internal class TextNoteStore(context: Context) {
    private val prefs = context.getSharedPreferences("memory_voice_v1", Context.MODE_PRIVATE)

    fun get(id: String): String? = try {
        decodeTextNote(prefs.getString(id, null))
    } catch (_: ClassCastException) {
        null
    }

    fun save(id: String, text: String): Boolean {
        if (id.isBlank()) return false
        val value = encodeTextNote(text, System.currentTimeMillis()) ?: return false
        prefs.edit().putString(id, value).apply()
        return true
    }

    fun remove(id: String) {
        prefs.edit().remove(id).apply()
    }
}

// Existing values have a timestamp, a line of text, and up to four legacy tags.
// A multi-line paste must never accidentally add a tag to the on-disk value.
internal fun decodeTextNote(raw: String?): String? {
    val fields = raw?.split('\n', limit = 7) ?: return null
    if (fields.size !in 2..6 || fields.any { it.isBlank() || '\r' in it }) return null
    if (fields.first().toLongOrNull()?.let { it >= 0L } != true) return null
    return fields[1]
}

internal fun encodeTextNote(text: String, timestamp: Long): String? {
    if (timestamp < 0L) return null
    val line = text.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
    if (line.isBlank() || line.any { it.isISOControl() && it != '\t' }) return null
    return "$timestamp\n$line"
}
