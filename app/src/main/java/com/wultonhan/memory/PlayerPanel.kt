package com.wultonhan.memory

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

private val ice = Color(0xffbde9ff)
private val white = Color(0xfff7fbff)

internal fun transportPosition(x: Float, width: Float, duration: Long): Long =
    if (!x.isFinite() || !width.isFinite() || width <= 0f || duration <= 0L) 0L
    else (duration * (x.toDouble() / width).coerceIn(0.0,1.0)).roundToLong()

private fun speedLabel(rate: Float) = rate.toString().removeSuffix(".0") + "×"

@Composable
private fun Key(label: String, icon: String? = null, enabled: Boolean = true, primary: Boolean = false,
                width: Int = if (icon == null) 82 else 62, click: () -> Unit) {
    val ink = if (primary) ice else white
    Box(Modifier.size(width.dp, if (primary) 70.dp else 58.dp)
        .cabinetTap(label, click, enabled, primary=primary), contentAlignment = Alignment.Center) {
        if (icon != null) Mark(icon, ink, if (primary) 33 else 26)
        else Words(label,20,ink,true)
    }
}

private enum class PanelMenu { NONE, TONES, SPEEDS }

private fun MemoryItem.kind() = when {
    spatialPhoto -> "空间照片"
    animated -> "动图"
    isPhoto -> "照片"
    layout == Layout.MULTIVIEW -> "空间视频"
    layout == Layout.SBS || layout == Layout.TOP_BOTTOM -> "3D 视频"
    else -> "视频"
}

/** Keep one glass attachment. Only its contents change when a film replaces
 * a photo or when the user opens the palette or playback rate options. */
@Composable
internal fun PlayerPanel(
    album: AlbumController, eyeHeight: Float, center: StagePoint,
    onTone: (String, MemoryTone?) -> Boolean = album::label,
    notes: AlbumNotes = album.notes()
) {
    val controls = album.path.controls
    CardPanel(eyeHeight,640,320,center,center,transport=true,facing=controls.facing) {
        val view = LocalView.current
        val driver = controls.driver
        DisposableEffect(driver,view) { onDispose { driver?.panel(null,null) } }
        val item = album.playing
        val id = item?.id
        val tone = id?.let { album.mark(it)?.tone }
        val note = remember(id,notes.revision) { id?.let(notes::get)?.trim().orEmpty() }
        val editing = id != null && notes.editingId == id
        DisposableEffect(id,notes) {
            onDispose {
                if (id != null) notes.finishPanel(id)
            }
        }
        val engine = id?.let(controls::engineFor)
        val state = engine?.state
        val available = !album.path.gripActive && !album.importing && album.preview == null
        val active = available && state?.ready == true && album.reveal == 1f
        val movie = item != null && !item.isPhoto
        var menu by remember(id,editing) { mutableStateOf(PanelMenu.NONE) }
        var measured by remember { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(id,measured) {
            if (measured.width > 0) controls.onPanelLayout?.invoke(id,measured.width,measured.height)
        }
        fun sameItem() = album.playingId == id && album.preview == null && !album.path.gripActive
        fun edit() {
            if (id != null && available && sameItem()) notes.beginEdit(id)
        }
        fun pick(which: Pick) {
            if (sameItem() && available) {
                menu = PanelMenu.NONE
                controls.pick?.invoke(which)
            }
        }
        // A pointer Up can arrive after a swipe reassigned the native decoder.
        fun owner() = engine?.takeIf { sameItem() && controls.engineFor(id) === it }
        Column(Modifier.fillMaxSize().onGloballyPositioned {
            measured = it.size
            driver?.panel(view,it.boundsInWindow())
        }
            .noteGlass(tone?.let { Color(it.argb) } ?: ice,true)
            .padding(horizontal=28.dp,vertical=21.dp)) {
            Row(Modifier.fillMaxWidth().height(58.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                ToneToggle(tone,menu == PanelMenu.TONES,available && item != null) {
                    menu = if (menu == PanelMenu.TONES) PanelMenu.NONE else PanelMenu.TONES
                }
                Words(item?.title ?: "放映架",25,white,true,Modifier.weight(1f))
                if (editing) {
                    NoteEditActions(notes,id,::sameItem)
                } else {
                    if (movie) {
                        val muted = state?.muted == true
                        Key(if (muted) "打开声音" else "静音",if (muted) "muted" else "volume",
                            enabled=active,width=54) {
                            if (owner() != null) album.path.muteMovie?.invoke(!muted)
                        }
                    }
                    if (item != null) {
                        Box(Modifier.size(98.dp,38.dp).glassWell(14f), contentAlignment=Alignment.Center) {
                            Words(item.kind(),17,white)
                        }
                    }
                    Key("关闭播放面板","close",width=58) { controls.hide() }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().height(74.dp), verticalAlignment=Alignment.CenterVertically) {
                if (editing) {
                    key(id) { NoteField(notes,id) }
                } else {
                    Row(Modifier.weight(1f).fillMaxHeight().glassWell(21f)
                        .cabinetTap(if (note.isEmpty()) "填写备注" else "编辑备注，$note",::edit,
                            enabled=id != null && available, raised=false)
                        .padding(horizontal=19.dp),verticalAlignment=Alignment.CenterVertically) {
                        val placeholder = if (item == null) "选择一颗回忆球开始放映" else "添加回忆备注"
                        Words(note.ifEmpty { placeholder },20,if (note.isEmpty()) white.copy(.76f) else white,
                            modifier=Modifier.weight(1f),lines=2)
                    }
                    if (id != null) {
                        Spacer(Modifier.width(10.dp))
                        NoteEditButton(enabled=available,onPress=::edit)
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            if (menu == PanelMenu.TONES && id != null) {
                Column(Modifier.fillMaxSize(), verticalArrangement=Arrangement.Center,
                    horizontalAlignment=Alignment.CenterHorizontally) {
                    Words("颜色分类   ·   ${tone.panelName()}",17,ice)
                    Spacer(Modifier.height(8.dp))
                    ToneChoices(tone) { next ->
                        if (available && sameItem() && onTone(id,next)) menu = PanelMenu.NONE
                    }
                }
            } else if (editing) {
                Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                    NoteEditFooter(notes,id,note.isNotEmpty(),::sameItem)
                }
            } else {
                Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment=Alignment.Center) {
                    when {
                        menu == PanelMenu.SPEEDS && engine != null -> {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween) {
                                for (rate in engine.speedOptions) {
                                    val selected = rate == state?.speed
                                    Box(Modifier.size(88.dp,54.dp).cabinetTap(speedLabel(rate),{
                                        owner()?.setSpeed(rate)
                                        menu = PanelMenu.NONE
                                    },active,selectedTone=selected,primary=selected),
                                        contentAlignment=Alignment.Center) {
                                        Words(speedLabel(rate),19,if (selected) ice else white,selected)
                                    }
                                }
                            }
                        }
                        !movie -> DividerLine()
                        state?.error != null -> Words(state.error,17,Gold,lines=2)
                        state?.seekHint != null -> Words(state.seekHint,17,Gold,
                            modifier=Modifier.cabinetTap("关闭提示",{ owner()?.clearHint() },raised=false))
                        else -> key(id,engine) {
                            Timeline(state?.positionMs ?: 0L,state?.durationMs?.takeIf { it > 0L }
                                ?: item?.durationMs ?: 0L, active,::owner)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().height(70.dp),horizontalArrangement=Arrangement.SpaceBetween,
                    verticalAlignment=Alignment.CenterVertically) {
                    Key("上一项","skipBack",available) { pick(Pick.EARLIER) }
                    if (movie) {
                        fun jump(seconds: Int) {
                            owner()?.let { it.seekTo(it.nativePosition + seconds * 1000L) }
                        }
                        Key("−10s",enabled=active,width=72) { jump(-10) }
                        Key("−5s",enabled=active,width=66) { jump(-5) }
                        val playing = state?.playing == true
                        Key(if (playing) "暂停" else if (state?.completed == true) "重播" else "播放",
                            if (playing) "pause" else "play", active || available && state?.error != null,true,78) {
                            owner()?.toggle()
                        }
                        Key("+5s",enabled=active,width=66) { jump(5) }
                        val speeds = menu == PanelMenu.SPEEDS
                        val label = speedLabel(state?.speed ?: 1f)
                        Row(Modifier.size(94.dp,58.dp).cabinetTap("播放倍速 $label",{
                            menu = if (speeds) PanelMenu.NONE else PanelMenu.SPEEDS
                        },active,selectedTone=speeds), verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.Center) {
                            Words(label,19,white,true)
                            Spacer(Modifier.width(5.dp))
                            PanelChevron(!speeds)
                        }
                    } else if (id != null) {
                        // Pick.LATER walks upward on the time rail. The rail's
                        // bottom-up order is the reverse of the archive list.
                        val count = remember(album.items,id) {
                            val order = album.items.asReversed().filterNot { it.missing }
                            "${order.indexOfFirst { it.id == id } + 1} / ${order.size}"
                        }
                        Words(count,21,white,true)
                    } else {
                        Key("随机放映","shuffle",available,true,88) { pick(Pick.RANDOM) }
                    }
                    Key("下一项","skipForward",available) { pick(Pick.LATER) }
                }
            }
        }
    }
}

@Composable
private fun DividerLine() {
    Canvas(Modifier.fillMaxWidth().height(1.dp)) {
        drawLine(Brush.horizontalGradient(listOf(Color.Transparent,white.copy(.36f),Color.Transparent)),
            Offset(0f,center.y),Offset(size.width,center.y),size.height)
    }
}

@Composable
private fun Timeline(position: Long, duration: Long, active: Boolean, current: () -> CinemaEngine?) {
    val owner by rememberUpdatedState(current)
    var pending by remember(duration,active) { mutableStateOf<Long?>(null) }
    val shown = pending ?: position
    val progress = if (duration <= 0) 0f else (shown.toFloat()/duration).coerceIn(0f,1f)
    val clockWidth = if (duration >= 3_600_000L) 90.dp else 58.dp
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Words(clock(shown),17,if (pending == null) white else ice,true,Modifier.width(clockWidth))
        Canvas(Modifier.weight(1f).height(60.dp).padding(horizontal=15.dp)
            .semantics { contentDescription = "播放进度，点按或拖动定位" }
            .pointerInput(duration,active) {
                if (!active || duration <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val player = owner() ?: return@awaitEachGesture
                    val resume = player.state.playing
                    val width = size.width.toFloat()
                    var lastSeek = down.uptimeMillis
                    var sent = -1L
                    if (resume) player.pause()
                    try {
                        pending = transportPosition(down.position.x,width,duration)
                        down.consume()
                        // Reopening a finished film creates a fresh decoder.
                        // Defer only that case to the final pointer position.
                        if (!player.state.completed) {
                            sent = checkNotNull(pending)
                            player.seekTo(sent)
                        }
                        while (true) {
                            val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (point.isConsumed || owner() !== player) break
                            val target = transportPosition(point.position.x,width,duration)
                            pending = target
                            point.consume()
                            // Move the handle on every event but coalesce rapid
                            // video seeks. Never discard the release position.
                            if (target != sent && (!point.pressed ||
                                !player.state.completed && point.uptimeMillis - lastSeek >= 70L)) {
                                player.seekTo(target)
                                lastSeek = point.uptimeMillis
                                sent = target
                            }
                            if (!point.pressed) break
                        }
                    } finally {
                        pending = null
                        if (resume && owner() === player && player.state.ready && !player.state.completed) player.play()
                    }
                }
            }) {
            val start = Offset(0f,center.y)
            val end = Offset(size.width,center.y)
            val thumb = Offset(size.width*progress,center.y)
            drawLine(Color.White.copy(.25f),start,end,7.dp.toPx(),StrokeCap.Round)
            drawLine(Brush.horizontalGradient(listOf(ice,white)),start,thumb,7.dp.toPx(),StrokeCap.Round)
            val radius = if (pending == null) 9.dp.toPx() else 12.dp.toPx()
            drawCircle(Brush.radialGradient(listOf(ice.copy(.28f),ice.copy(0f)),thumb,radius*2),radius*2,thumb)
            drawCircle(Brush.verticalGradient(listOf(white,ice,Color(0xff7ab4d4),white),
                thumb.y-radius,thumb.y+radius),radius,thumb)
            drawCircle(white.copy(.86f),radius*.27f,thumb-Offset(radius*.24f,radius*.40f))
        }
        Box(Modifier.width(clockWidth),contentAlignment=Alignment.CenterEnd) {
            Words(clock(duration),17,white.copy(.78f))
        }
    }
}
