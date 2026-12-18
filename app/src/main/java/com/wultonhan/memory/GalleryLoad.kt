package com.wultonhan.memory

/** A request for more access differs from loading the already authorized subset. */
internal enum class GalleryPanel { CLOSED, SOURCES, LOAD, AUTHORIZE }

internal fun galleryPanelForTap(
    manage: Boolean, showingSamples: Boolean, canLoad: Boolean
): GalleryPanel = when {
    manage -> GalleryPanel.SOURCES
    showingSamples || !canLoad -> GalleryPanel.LOAD
    else -> GalleryPanel.CLOSED
}

/** An OS grant alone (for example one set in Settings) must not silently replace
 * a fresh starter album. Existing personal libraries retain their sync behavior. */
internal fun allowGalleryDiscovery(confirmed: Boolean, hasPersonal: Boolean) =
    confirmed || hasPersonal

internal fun leaveStarterAfterLoad(manual: Boolean, rows: List<MemoryItem>) =
    manual && rows.any { !it.builtin && !it.missing }

internal fun galleryLoadMessage(showingSamples: Boolean, limited: Boolean): String {
    val source = if (limited) "只载入你已授权的照片和视频。"
        else "将同步手机传入和头显拍摄的照片与视频。"
    return if (showingSamples)
        "$source\n载入成功后，预载示例会隐藏，只显示你的内容。\n设备原件不会删除，可随时切回「体验相册」。"
    else "$source\n设备原件不会被修改或删除。"
}
