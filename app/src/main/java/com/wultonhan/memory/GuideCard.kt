package com.wultonhan.memory

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The artwork includes its type. Keep equivalent text for accessibility and
// for the fallback if a device cannot decode one of the packaged images.
private val guideText = listOf(
    "两种方式捏起回忆球。间接交互，眼手协同。注视远处的球，亮起后隔空捏住，保持捏合，等球飞到手边。" +
        "直接交互，伸手捏取。张开拇指和食指，靠近球，指尖碰到球时捏合。捏住后，球会跟着你的手移动。",
    "把回忆放上大屏。把球移到放映架的光柱里再松手。照片会在眼前展开，视频会自动播放。把另一颗球放上去就能换片。",
    "在轨道上翻找。左侧按颜色分类，右侧按时间排列。捏住滑块，上推看新加入的回忆，下拉找更早的回忆。慢推逐格看，快推可以跨过多格。",
    "写下这一刻。轻点放映架上的球，再点铅笔。用键盘写下备注，按回车或点对勾保存。点标题旁的色珠，可以给回忆分类。",
    "翻掌打开菜单。手心朝上，张开手指。小指旁依次是载入、随机和播放面板。点手腕旁的问号，随时重看教程。"
)

private data class GuideFrame(val index: Int, val image: ImageBitmap?)

private fun AssetManager.guideImage(index: Int): ImageBitmap? = try {
    open("guide/0${index + 1}.webp").use { input ->
        BitmapFactory.decodeStream(input)?.apply { prepareToDraw() }?.asImageBitmap()
    }
} catch (_: IOException) {
    null
}

@Composable
internal fun GuideCard(
    page: Int, onPage: (Int) -> Unit, onClose: () -> Unit,
    onLayout: ((View, Rect) -> Unit)? = null
) {
    val assets = LocalContext.current.assets
    val index = page.coerceIn(guideText.indices)
    // Keep the visible page while its replacement decodes, and only warm the
    // next one. The two-image cache belongs to this open panel.
    val cache = remember(assets) { LruCache<Int, ImageBitmap>(2) }
    val frame by produceState<GuideFrame?>(null, cache, index) {
        suspend fun load(i: Int) = cache.get(i) ?: withContext(Dispatchers.IO) {
            assets.guideImage(i)?.also { cache.put(i, it) }
        }
        value = GuideFrame(index, load(index))
        if (index < guideText.lastIndex) load(index + 1)
    }

    val radius = (LocalLiquidPanel.current?.radius ?: 44f).dp
    // The exported layout has fixed physical left/right positions.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxSize().clip(RoundedCornerShape(radius)).background(Color(0xff0a1229))) {
            val current = frame
            val image = current?.image
            if (current == null) {
                Words("Memory Orb · 新手引导", 25, modifier = Modifier.align(Alignment.Center))
            } else if (image == null) {
                Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    Words("Memory Orb · 新手引导  ${index + 1} / 5", 24, bold = true)
                    Words(guideText[index], 22, lines = 7)
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        ButtonChip("关闭教程", onClick = onClose)
                        if (index > 0) ButtonChip("上一页") { onPage(index - 1) }
                        ButtonChip(if (index == guideText.lastIndex) "完成" else "下一页", primary = true) {
                            if (index == guideText.lastIndex) onClose() else onPage(index + 1)
                        }
                    }
                }
            } else {
                key(current.index) {
                    val view = LocalView.current
                    Image(image, "第${current.index + 1}页，${guideText[current.index]}",
                        Modifier.fillMaxSize().onGloballyPositioned {
                            if (current.index == index) onLayout?.invoke(view, it.boundsInWindow())
                        }, contentScale = ContentScale.FillBounds)
                }
                if (current.index == index) {
                    for (i in guideText.indices) {
                        guideButton("第${i + 1}页，${guideText[i].substringBefore('。')}",
                            115.6f + 46.45f * i, 946.6f, 46.45f, 86f, selected = i == index) { onPage(i) }
                    }
                    if (index > 0) guideButton("上一页", 413f, 946.6f, 92f, 92f) { onPage(index - 1) }
                    if (index == guideText.lastIndex) {
                        guideButton("完成", 587f, 946.6f, 226f, 92f, click = onClose)
                        guideButton("点掌边问号重看教程", 1045f, 783f, 151f, 151f) { onPage(0) }
                    } else {
                        guideButton("下一页", if (index == 0) 484f else 588.5f, 946.6f, 229f, 92f) {
                            onPage(index + 1)
                        }
                    }
                }
                guideButton("关闭教程", 1826f, 91.4f, 96f, 96f, click = onClose)
            }
        }
    }
}

// Centres measured in tools/guide/guide.html at 1920 × 1080. Scale them with
// the rendered image, including the shifted Next button on the first page.
@Composable
private fun BoxWithConstraintsScope.guideButton(
    label: String, cx: Float, cy: Float, width: Float, height: Float,
    selected: Boolean? = null, click: () -> Unit
) {
    val dx = maxWidth / 1920f
    val dy = maxHeight / 1080f
    Box(Modifier.offset(dx * (cx - width / 2f), dy * (cy - height / 2f))
        .size(dx * width, dy * height)
        .cabinetTap(label, click, selectedTone = selected, raised = false))
}
