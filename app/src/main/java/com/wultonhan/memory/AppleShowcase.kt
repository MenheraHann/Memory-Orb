package com.wultonhan.memory

/** Private demo assets live only under src/debug. The fourth photo is opt-in. */
internal object AppleShowcase {
    const val extra = "IMG_5887.heic"
    val defaults = listOf("IMG_5888.mov", "IMG_5884.heic", "IMG_5885.heic", "IMG_5886.heic")
    // Optional test footage. Keep the original four IDs and archive marks
    // intact, and only index a local reel if that build actually contains it.
    val reels = linkedMapOf(
        "LOCAL_rowing-sbs.mp4" to "湖上划艇",
        "LOCAL_8620-sbs.mp4" to "iPhone · 8620",
        "LOCAL_1421-sbs.mp4" to "花园 · iPhone",
        "LOCAL_0050-sbs.mp4" to "花园 · Vision Pro",
        "LOCAL_cats-sbs.mp4" to "猫咪",
        "LOCAL_snow-sbs.mp4" to "落雪",
        "LOCAL_lighthouse-sbs.mp4" to "灯塔、花与海浪"
    )
    val all = defaults + reels.keys
    fun id(file: String) = if (file in reels) "local-" + file.removePrefix("LOCAL_").removeSuffix("-sbs.mp4")
        else "apple-" + file.substringBeforeLast('.').substringAfterLast('_')
    fun source(file: String) = "asset:///showcase/$file"
}
