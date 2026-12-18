package com.wultonhan.memory

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun MemoryItem.whenLabel() = when {
    starter -> "体验相册  ·  $starterType"
    builtin -> if (isPhoto) "iPhone  ·  空间照片 HEIC" else "iPhone  ·  空间视频 MV-HEVC"
    dateMs<=0 -> "本地导入"
    else -> (if(isImportedDate) "导入于 " else "拍摄于 ") +
        SimpleDateFormat("yyyy.MM.dd  HH:mm",Locale.CHINA).format(Date(dateMs))
}

@Composable
fun Inspector(c:AlbumController,item:MemoryItem?,cover:Bitmap?) {
    Column(Modifier.width(324.dp).fillMaxHeight().surface(29).padding(19.dp)
        .verticalScroll(rememberScrollState())) {
        when (c.panel) {
            Panel.CLOSED, Panel.COVERS -> Unit
            Panel.GUIDE -> Guide(c)
            Panel.IMPORT -> ImportPanel(c)
            Panel.REMOVE -> if (item!=null) RemovePanel(c,item)
            Panel.FORMAT -> if (item!=null) FormatPanel(c,item)
            Panel.DETAILS -> if (item==null) ImportPanel(c) else DetailPanel(c,item,cover)
        }
    }
}

@Composable
private fun PanelTitle(c:AlbumController,title:String,canClose:Boolean=true) {
    Row(Modifier.fillMaxWidth().height(52.dp),verticalAlignment=Alignment.CenterVertically) {
        Words(title,24,Paper,true,Modifier.weight(1f))
        if(canClose) SymbolButton("close","返回回忆详情"){ c.panel=Panel.DETAILS }
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun ColumnScope.DetailPanel(c:AlbumController,item:MemoryItem,bmp:Bitmap?) {
    val context=LocalContext.current
    val busy=c.busy
    val now=c.playingId==item.id
    val tint=hue(item.mood)
    Artwork(item,bmp,Modifier.fillMaxWidth().height(157.dp))
    Spacer(Modifier.height(11.dp))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Words(item.title,24,Paper,true,Modifier.weight(1f))
        if(now) Words("放映中",15,tint,true)
    }
    Spacer(Modifier.height(2.dp))
    Words(item.whenLabel(),16,Muted)
    Spacer(Modifier.height(13.dp))
    Row(Modifier.fillMaxWidth().height(52.dp)
        .background(Tint,RoundedCornerShape(14.dp))
        .action("画面格式",!item.isPhoto && !item.missing,14){ c.panel=Panel.FORMAT }
        .padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
        Mark(if(item.isPhoto)"photo" else "format",Muted)
        Spacer(Modifier.width(9.dp))
        Words(if(item.spatialPhoto)"空间照片" else if(item.isPhoto)"照片" else "画面格式",16,Muted)
        Spacer(Modifier.weight(1f))
        Words(when {
            item.missing -> "失去访问权限"
            item.spatialPhoto -> "每眼 ${item.width} × ${item.height}"
            item.isPhoto -> if(item.width>0) "${item.width} × ${item.height}" else "平面"
            else -> item.layout.label
        },16,if(item.missing) Coral else Paper,true)
        if(!item.isPhoto && !item.missing) Mark("next",Muted,18)
    }
    Spacer(Modifier.height(15.dp))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Words("此刻心情",17,Paper,true)
        Spacer(Modifier.weight(1f))
        Words(if(item.mood=="未标记") "未标记" else "再点一次清除",14,Muted)
    }
    Spacer(Modifier.height(7.dp))
    for(row in moods.take(4).chunked(2)) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for(m in row) {
                val tagged=item.mood==m
                val color=hue(m)
                Row(Modifier.weight(1f).height(49.dp)
                    .background(color.copy(if(tagged) .21f else .065f),RoundedCornerShape(16.dp))
                    .border(1.dp,if(tagged) color.copy(.65f) else Line,RoundedCornerShape(16.dp))
                    .action(if(tagged)"清除心情" else "标记为"+m,!busy,16) {
                        c.mood(item.id,if(tagged)"未标记" else m)
                    },verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
                    Mark(m,color,21)
                    Words("  "+m,17,if(tagged)color else Paper,tagged)
                    if(tagged) {Spacer(Modifier.width(6.dp));Mark("check",color,16)}
                }
            }
        }
        Spacer(Modifier.height(7.dp))
    }
    Spacer(Modifier.weight(1f))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        ButtonChip(when {
            item.missing -> "重新关联"
            now -> "取出记忆球"
            item.isPhoto -> "展示照片"
            else -> "开始放映"
        },when {item.missing -> "plus";now -> "eject";else -> "play"},Modifier.weight(1f),
            color=if(item.mood=="未标记") Gold else tint,primary=true,large=true) {
            when {
                item.missing -> c.pick(context,item.isPhoto,item.id)
                now -> c.eject()
                else -> c.play(item.id)
            }
        }
        SymbolButton("trash","从相册移除",enabled=!busy){c.panel=Panel.REMOVE}
    }
}

@Composable
private fun ColumnScope.ImportPanel(c:AlbumController) {
    val ctx=LocalContext.current
    PanelTitle(c,"导入回忆",c.selected!=null)
    Words("从头显选择一段原片或一张照片。也可以在系统相册里尝试分享到 ${c.productName}。",18,Muted,lines=3)
    Spacer(Modifier.height(24.dp))
    ButtonChip("选择视频","play",Modifier.fillMaxWidth(),primary=true,large=true,enabled=!c.busy){
        c.pick(ctx,false)
    }
    Spacer(Modifier.height(12.dp))
    ButtonChip("选择照片","photo",Modifier.fillMaxWidth(),large=true,enabled=!c.busy){c.pick(ctx,true)}
    Spacer(Modifier.height(26.dp))
    Words("保留立体效果",17,Gold,true)
    Spacer(Modifier.height(6.dp))
    Words("支持 iPhone 空间照片 HEIC 和空间视频 MOV。请选择原件，转发的副本可能只保留单眼画面。",16,Muted,lines=4)
    Spacer(Modifier.height(16.dp))
    Words("只读取你选中的文件。需要在设备上另存副本时会先询问。",16,Muted,lines=3)
    Spacer(Modifier.weight(1f))
    if (c.hasExtra && c.items.none { it.id == AppleShowcase.id(AppleShowcase.extra) }) {
        ButtonChip("加入备用照片 IMG_5887","photo",Modifier.fillMaxWidth(),enabled=!c.busy){c.addExtra()}
        Spacer(Modifier.height(10.dp))
    }
    if (c.hasShowcase) ButtonChip("恢复三张照片和视频","loop",Modifier.fillMaxWidth(),enabled=!c.busy){c.restore()}
}

@Composable
private fun ColumnScope.RemovePanel(c:AlbumController,item:MemoryItem) {
    var removeCopy by remember(item.id) { mutableStateOf(false) }
    PanelTitle(c,"移除这段回忆？")
    Words(item.title,21,Paper,true,lines=2)
    Spacer(Modifier.height(20.dp))
    Words(when {
        item.id == AppleShowcase.id(AppleShowcase.extra) -> "这会清除这颗球的心情标记。可从导入菜单重新加入备用照片。"
        item.builtin -> "这会清除这颗球的心情标记。你可以随时从导入菜单恢复内置样片。"
        else -> "将移除记忆球、标签和缓存封面。系统相册里的原件会保留。"
    },18,Muted,lines=5)
    if(item.isPrivateCopy){
        Spacer(Modifier.height(20.dp))
        ButtonChip("同时清理应用内副本",if(removeCopy)"check" else "ring",Modifier.fillMaxWidth(),
            color=Coral,active=removeCopy){removeCopy=!removeCopy}
        Spacer(Modifier.height(10.dp))
        Words(if(removeCopy) "副本删除后无法恢复。请先确认其他位置还有原件。" else
            "不勾选会继续占用本机空间。再次导入相同内容时可复用。",16,if(removeCopy)Coral else Muted,lines=4)
    }
    Spacer(Modifier.weight(1f))
    ButtonChip(if(removeCopy)"移除并删除副本" else "确认移除","trash",Modifier.fillMaxWidth(),primary=true,color=Coral,enabled=!c.busy) {
        c.remove(item.id,removeCopy)
    }
    Spacer(Modifier.height(12.dp))
    ButtonChip("取消",modifier=Modifier.fillMaxWidth()){c.panel=Panel.DETAILS}
}

private fun Layout.hint() = when(this) {
    Layout.MONO -> "普通视频，双眼看到相同画面"
    Layout.SBS -> "画面左右各一幅，左眼在前"
    Layout.TOP_BOTTOM -> "画面上下各一幅，左眼在上"
    Layout.MULTIVIEW -> "原片含左右眼视图，如 MV-HEVC"
    Layout.UNKNOWN -> "先以平面播放"
}

@Composable
private fun ColumnScope.FormatPanel(c:AlbumController,item:MemoryItem) {
    PanelTitle(c,"画面格式")
    Words(item.title,18,Paper,true)
    val videoInfo = listOfNotNull(item.codec.takeIf { it.isNotEmpty() },
        if (item.width>0 && item.height>0) "${item.width} × ${item.height}" else null,
        if (item.sizeBytes>0) String.format(Locale.ROOT,"%.1f MB",item.sizeBytes/1e6) else null)
    Words(videoInfo.joinToString("   ·   ").ifEmpty { "未识别视频参数" },15,Muted)
    Spacer(Modifier.height(14.dp))
    for(layout in listOf(Layout.MONO, Layout.SBS, Layout.TOP_BOTTOM, Layout.MULTIVIEW)) {
        val active=item.layout==layout
        Row(Modifier.fillMaxWidth().height(76.dp).background(if(active) Gold.copy(.15f) else Tint,RoundedCornerShape(17.dp))
            .border(1.dp, if(active) Gold.copy(.6f) else Line,RoundedCornerShape(17.dp))
            .action("选择"+layout.label,!c.busy,17){c.layout(item.id,layout)}
            .padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Words(layout.label,18,if(active)Gold else Paper,true)
                Words(layout.hint(),14,Muted,lines=2)
            }
            if(active) Mark("check",Gold,20)
        }
        Spacer(Modifier.height(8.dp))
    }
    Spacer(Modifier.weight(1f))
    Words(if(item.layout==Layout.UNKNOWN) "暂时按平面播放。只有原件保留了双目画面，才能还原立体效果。"
        else "选择后立即保存，正在放映的片段会重新加载。画面重叠时请切回平面。",16,Muted,lines=4)
}

@Composable
private fun ColumnScope.Guide(c:AlbumController) {
    PanelTitle(c,"第一次放映")
    listOf(
        "选一段回忆" to "捏起球，看里面的影像。把球放进光圈，松手后看光束穿过它。",
        "留下心情" to "为记忆球选一种颜色。点对应的心情图标找回它。",
        "换到另一侧" to "点「放左边」或「放右边」，让投影仪靠近习惯用的手。",
        "调节沉浸度" to "转动头显皇冠键，在星湖和房间之间过渡。长按可重新定位。",
        "检查立体画面" to "捏起空间照片，交替闭眼看近处和远处的相对位置，再在幕布上对照。"
    ).forEachIndexed { i,(title,body) ->
        Words("0${i+1}   "+title,18,Gold,true)
        Spacer(Modifier.height(3.dp))
        Words(body,16,Muted,lines=3)
        Spacer(Modifier.height(15.dp))
    }
    Spacer(Modifier.weight(1f))
    ButtonChip("回到相册",modifier=Modifier.fillMaxWidth(),primary=true){c.panel=Panel.CLOSED}
}
