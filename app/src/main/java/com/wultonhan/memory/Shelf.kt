package com.wultonhan.memory

import java.util.Locale

const val PAGE_SIZE = 6
const val ALL = "全部"
val moods = listOf("开心", "平静", "想念", "激动", "未标记")

/** Selection is independent from playback. A filter can hide the playing item. */
data class Shelf(val filter: String = ALL, val page: Int = 0, val selected: String? = null) {
    fun normalized(matching: List<String>, focus: String? = selected): Shelf {
        val i = matching.indexOf(focus)
        val p = if (i >= 0) i / PAGE_SIZE else page.coerceIn(0, lastPage(matching.size))
        return copy(page = p, selected = if (i >= 0) focus else matching.getOrNull(p * PAGE_SIZE))
    }
    fun turn(delta: Int, matching: List<String>) =
        copy(page = page + delta, selected = null).normalized(matching)
}

fun lastPage(count: Int) = (count - 1).coerceAtLeast(0) / PAGE_SIZE

fun clock(ms: Long): String {
    val t = ms.coerceAtLeast(0) / 1000
    return if (t >= 3600) String.format(Locale.ROOT,"%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
        else String.format(Locale.ROOT,"%02d:%02d", t / 60, t % 60)
}
