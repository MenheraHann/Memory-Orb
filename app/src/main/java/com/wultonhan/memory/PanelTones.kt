package com.wultonhan.memory

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp

internal fun MemoryTone?.panelName() = this?.title ?: "白色 · 未分类"

private val panelTones = listOf<MemoryTone?>(null) + MemoryTone.entries

@Composable
internal fun PanelChevron(up: Boolean) {
    Canvas(Modifier.size(16.dp)) {
        val d = if (up) 1f else -1f
        val dy = d * size.height * .14f
        val tip = center.copy(y = center.y - dy)
        for (side in listOf(-1f, 1f)) {
            drawLine(Color.White.copy(.86f), tip,
                Offset(center.x + side * size.width * .30f, center.y + dy),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

/** The pale bead is the unlabelled column, not a ninth stored colour. */
@Composable
private fun ToneBead(tone: MemoryTone?, selected: Boolean, diameter: Int, modifier: Modifier = Modifier) {
    val hue = Color(tone?.argb ?: MemoryTone.CLEAR)
    val milk = lerp(hue, Color.White, .52f)
    val deep = lerp(hue, Color(0xff171438), .48f)
    Canvas(modifier.size(diameter.dp)) {
        val radius = size.minDimension * .39f
        drawCircle(Brush.radialGradient(
            0f to milk, .34f to hue, .83f to deep, 1f to hue,
            center = center - Offset(.15f, .2f) * radius, radius = radius * 1.17f
        ), radius)
        drawCircle(Brush.radialGradient(
            .54f to Color.Transparent, .91f to hue.copy(.42f), 1f to milk,
            center = center, radius = radius
        ), radius)
        drawOval(Color.White.copy(.86f), center - Offset(.53f, .63f) * radius,
            Size(radius * .42f, radius * .23f))
        drawCircle(Color.White.copy(.75f), radius * .07f, center - Offset(.62f, .22f) * radius)
        drawArc(milk, 61f, 66f, false, center - Offset(.81f, .81f) * radius,
            Size(radius * 1.62f, radius * 1.62f), style = Stroke(radius * .09f, cap = StrokeCap.Round))
        if (selected) drawCircle(Color.White, radius * 1.2f, style = Stroke(2.dp.toPx()))
    }
}

@Composable
internal fun ToneToggle(
    tone: MemoryTone?, expanded: Boolean, enabled: Boolean = true, onPress: () -> Unit
) {
    Row(Modifier.size(78.dp,54.dp)
        .cabinetTap("选择颜色，当前${tone.panelName()}", onPress, enabled, selectedTone = expanded),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        ToneBead(tone, false, 42)
        PanelChevron(expanded)
    }
}

@Composable
internal fun ToneChoices(tone: MemoryTone?, onChoose: (MemoryTone?) -> Unit) {
    Row(Modifier.fillMaxWidth().height(62.dp), verticalAlignment = Alignment.CenterVertically) {
        for (candidate in panelTones) {
            val selected = candidate == tone
            Box(Modifier.weight(1f).fillMaxHeight()
                .cabinetTap(candidate.panelName(), { onChoose(candidate) },
                    selectedTone = selected, raised = false),
                contentAlignment = Alignment.Center) {
                ToneBead(candidate, selected, 51, Modifier.glassKey(false))
            }
        }
    }
}
