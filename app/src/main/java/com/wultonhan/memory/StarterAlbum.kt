package com.wultonhan.memory

/** The index and covers are generated from the final, packaged files. A first launch
 * never needs to copy a movie, open a video decoder per thumbnail or scan MediaStore. */
internal object StarterAlbum {
    const val PREFIX = "asset:///starter/"

    fun parse(lines: Sequence<String>): List<MemoryItem> = lines.map { line ->
        val fields = line.split('\t')
        val file = fields[0]
        val extension = file.substringAfterLast('.')
        val type = when (extension) {
            "mov" -> Layout.MULTIVIEW to "MV-HEVC"
            "heic" -> Layout.MULTIVIEW to "HEIC"
            // Six-column legacy albums used MP4 for side-by-side video.
            "mp4" -> when (fields.getOrNull(6)) {
                "MV-HEVC" -> Layout.MULTIVIEW to "MV-HEVC"
                null, "H.264" -> Layout.SBS to "H.264"
                else -> error("Unexpected MP4 codec")
            }
            "jpg" -> Layout.MONO to "JPEG"
            "gif" -> Layout.MONO to "GIF"
            "png" -> Layout.MONO to "PNG"
            else -> error("Unexpected starter media")
        }
        MemoryItem(
            id = "demo-" + file.substringBeforeLast('.'), title = fields[1], source = PREFIX + file,
            isPhoto = extension != "mov" && extension != "mp4",
            animated = extension == "gif", transparent = extension == "gif" || extension == "png",
            width = fields[2].toInt(), height = fields[3].toInt(), durationMs = fields[4].toLong(),
            sizeBytes = fields[5].toLong(), builtin = true, layout = type.first, codec = type.second
        )
    }.toList()
}

internal val MemoryItem.starter get() = builtin && source.startsWith(StarterAlbum.PREFIX)
internal val MemoryItem.starterType get() = when {
    spatialPhoto -> "空间照片"
    animated -> "GIF 动图"
    isPhoto && transparent -> "透明图片"
    isPhoto -> "2D 图片"
    layout == Layout.MULTIVIEW -> "空间视频"
    else -> "3D 视频"
}
