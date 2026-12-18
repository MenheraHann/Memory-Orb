package com.wultonhan.memory

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.Entity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.AttachmentPanelStyle
import androidx.compose.ui.layout.onGloballyPositioned
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.Material
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

private val label = Color(0xFFF9FAFE)
private val secondary = Color(0xDCE1E6F0)

@Composable
internal fun GalleryAccessCard(album: AlbumController, eyeHeight: Float) {
    val context = LocalContext.current
    val tint = Color(0xFFB6DDFF)
    var credits by remember(album.confirmingLoad) { mutableStateOf(false) }
    CardPanel(eyeHeight, 492, 246, null) {
        Column(Modifier.fillMaxSize().noteGlass(tint,true).padding(28.dp),
            verticalArrangement = Arrangement.SpaceBetween) {
            if (album.confirmingLoad) {
                val request = album.needsGalleryRequest
                val limited = album.galleryPartial && !request
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Words("要载入你的照片和视频吗？", 24, label, true, Modifier.weight(1f))
                    CabinetButton("关闭", "close", compact = true) { album.showSources = false }
                }
                Words(galleryLoadMessage(album.viewingStarter, limited), 18, secondary, lines = 3)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    CabinetButton("暂不载入") { album.showSources = false }
                    val action = when {
                        request -> "授权并载入"
                        limited -> "载入已授权内容"
                        else -> "确认载入"
                    }
                    CabinetButton(action, "accept", primary = true) { album.confirmLoad() }
                }
                return@Column
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Words(if (credits) "体验素材清单" else "照片与视频", 24, label, true, Modifier.weight(1f))
                if (album.hasStarter) CabinetButton(if (credits) "返回" else "素材署名") { credits = !credits }
                CabinetButton("关闭","close",compact=true) { album.showSources = false }
            }
            if (credits) {
                val text by produceState("正在载入…") {
                    value = withContext(Dispatchers.IO) {
                        try {
                            context.assets.open("starter/credits.txt").bufferedReader().use { it.readText() }
                        } catch (_: java.io.IOException) { "暂时无法读取，请检查安装包是否完整。" }
                    }
                }
                Words(text, 16, secondary, modifier = Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState()), lines = Int.MAX_VALUE)
                return@Column
            }
            Words(when {
                album.galleryDenied -> "未获得图库权限，相册保持不变。可重试或在 PICO 设置中允许读取照片和视频。"
                album.viewingStarter -> "载入个人照片或视频后，预载示例会隐藏，只显示你的内容。设备原件会保留，随时可以切回体验相册。"
                album.galleryFull -> "已开启相册读取。点按载入会检查手机传入和头显相机里的照片与视频。"
                album.galleryPartial -> "目前只读取已授权的内容。可以添加更多照片和视频。"
                else -> "允许后，${album.productName} 会读取手机传入和头显相机里的照片与视频。原件保留在本机。"
            }, 18, secondary, lines = 3)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                CabinetButton("更多来源") {
                    album.showSources = false
                    album.configureInbox(context)
                }
                if (album.hasStarter && album.hasPersonal) {
                    CabinetButton(if (album.viewingStarter) "我的相册" else "体验相册", enabled = !album.importing) {
                        album.switchAlbum()
                    }
                }
                if (album.galleryFull) CabinetButton("完成") { album.showSources = false }
                else CabinetButton(if (album.galleryPartial) "管理授权" else "允许读取") {
                    album.requestGallery()
                }
            }
        }
    }
}

@Composable
internal fun RailNotice(eyeHeight: Float, notice: String?) {
    if (notice.isNullOrBlank()) return
    CardPanel(eyeHeight, 560, 72, null) {
        Box(Modifier.fillMaxSize().noteGlass(label,true).padding(8.dp), contentAlignment = Alignment.Center) {
            Words(notice, 19, label)
        }
    }
}

private data class EditorPlacement(
    val item: MemoryItem, val tone: MemoryTone?, val source: StagePoint, val anchor: StagePoint?
)

@Composable
internal fun MemoryEditor(
    eyeHeight: Float, item: MemoryItem?, tone: MemoryTone?, notes: AlbumNotes,
    onTone: (MemoryTone?) -> Unit, onDismiss: () -> Unit
) {
    // Keep the last attachment for the short return flight only. Changes to
    // the note or its tag never move it or restart the opening animation.
    var last by remember { mutableStateOf<EditorPlacement?>(null) }
    val requested = if (item != null) notes.cardSource?.let {
        EditorPlacement(item,tone,it,notes.cardPoint)
    } else null
    val card = requested ?: last ?: return
    if (requested != null) SideEffect { last = requested }
    val open = requested != null
    val pinned = card.anchor != null
    key(card.item.id,pinned) {
        val flight = remember { Animatable(0f) }
        LaunchedEffect(open) {
            val duration = if (open) PaletteArc.OPEN_MS else PaletteArc.CLOSE_MS
            flight.animateTo(if (open) 1f else 0f,tween(duration, easing = LinearEasing))
            if (!open) last = null
        }
        val t = PaletteArc.cardProgress(flight.value * PaletteArc.OPEN_MS)
        val from = if (open) card.source else notes.returnPoint(card.item.id) ?: card.source
        val target = card.anchor ?: StagePoint(0f,30f,-800f)
        val pose = from.interpolate(target,t).copy(scale = t.coerceAtLeast(.001f))
        val height = if (pinned) 396 else 506
        CardPanel(eyeHeight, if (pinned) 398 else 442, height, card.anchor, pose) {
            MemoryCard(notes,card.item,card.tone,pinned,onTone,onDismiss)
            if (!open || t < .96f) {
                Box(Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null
                ) {})
            }
        }
    }
}

@Composable
internal fun CardPanel(
    eyeHeight: Float, width: Int, height: Int, anchor: StagePoint?, pose: StagePoint? = null,
    transport: Boolean = false, facing: PanelFacing? = null, guide: Boolean = false, body: @Composable () -> Unit
) {
    val id = when {
        guide -> "memory_guide"
        transport -> "memory_transport"
        height == 86 -> "memory_pointer_access"
        anchor != null -> "memory_pinned_card"
        height == 72 -> "cabinet_notice"
        height == 246 -> "memory_gallery_access"
        else -> "memory_note_editor"
    }
    val panel by rememberUpdatedState(body)
    val physicalWidth = when {
        transport -> .348f
        anchor != null -> .17f
        else -> width * .00094f
    }
    val localWidth = LocalPhysicalLengthConverter.current.dpToLength(width.dp, LengthUnit.Meters)
    val scale = (pose?.scale ?: 1f) * physicalWidth / localWidth
    val finish = LocalRailGlass.current
    val plate = remember(id,width,height,localWidth,finish) { LiquidPanel(width,height,localWidth/width,finish) }
    DisposableEffect(plate) { onDispose { plate.close() } }
    val material = remember(plate) {
        AttachmentPanelStyle(backgroundMaterial = Material.None,
            cornerRadius = plate.radius.dp)
    }
    val notice = height == 72
    val origin = pose ?: StagePoint(0f, if (notice) -435f else 30f,-800f)
    val attach = remember(origin, eyeHeight, scale, plate, facing) {
        { node: Entity ->
            plate.bind(node)
            node.components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(origin.x*.001f,eyeHeight+origin.y*.001f,origin.z*.001f))
                if (facing != null) {
                    setEulerAngles(EulerAngles(facing.pitch,facing.yaw,0f))
                } else if (anchor == null) {
                    setEulerAngles(EulerAngles(if (notice) -28.5f else 2f,0f,0f))
                }
                setScaleVector(Vector3(scale,scale,scale))
            }
            Unit
        }
    }
    key(plate) {
        SpatialView(
            attachments = {
                AttachmentPanel(id = id, style = material) {
                    CompositionLocalProvider(LocalLiquidPanel provides plate) {
                        Box(Modifier.requiredSize(width.dp,height.dp).onGloballyPositioned(plate::layout)) { panel() }
                    }
                }
            },
            initial = { content, attachments ->
                attachments.entity(id)?.let { node ->
                    content.addEntity(node)
                    attach(node)
                    if (anchor != null && facing == null) node.faceViewer()
                }
            },
            update = { _, attachments -> attachments.entity(id)?.let(attach) }
        )
    }
}

@Composable
internal fun Modifier.cabinetTap(
    description: String, onPress: () -> Unit, enabled: Boolean = true, selectedTone: Boolean? = null,
    primary: Boolean = false, raised: Boolean = true
): Modifier {
    val input = remember { MutableInteractionSource() }
    val down by input.collectIsPressedAsState()
    val focused by input.collectIsFocusedAsState()
    val pressure by animateFloatAsState(if (down) .975f else 1f, tween(105), label = "CabinetPress")
    val glow = when {
        down -> Color(0x3AFFFFFF)
        focused -> Color(0x2AFFFFFF)
        else -> Color.Transparent
    }
    // OS-composited gaze highlight does not require raw gaze coordinates.
    val surface = if (raised) glassKey(primary) else clip(RoundedCornerShape(26.dp))
    return surface.graphicsLayer { scaleX = pressure; scaleY = pressure; alpha = if (enabled) 1f else .38f }
        .then(if (enabled) Modifier.spatialHoverEffect() else Modifier)
        .background(glow)
        .clickable(interactionSource = input, indication = null, enabled = enabled, onClick = onPress)
        .clearAndSetSemantics {
            contentDescription = description
            role = Role.Button
            if (selectedTone != null) selected = selectedTone
            if (enabled) onClick { onPress(); true } else disabled()
        }
}

@Composable
private fun CabinetButton(
    text: String, icon: String = "", compact: Boolean = false, enabled: Boolean = true,
    primary: Boolean = false, onPress: () -> Unit
) {
    Row(Modifier.height(52.dp).then(if (compact) Modifier.width(52.dp) else Modifier)
        .cabinetTap(text, onPress, enabled, primary = primary)
        .padding(horizontal = if (compact) 0.dp else 21.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon.isNotEmpty()) {
            Insignia(icon, label)
            if (!compact) Spacer(Modifier.width(9.dp))
        }
        if (!compact) Words(text, 18, label, true)
    }
}

@Composable
private fun Insignia(name: String, color: Color) {
    Canvas(Modifier.size(if (name == "edit") 27.dp else 23.dp)) {
        withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
            val stroke = Stroke(1.72f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun line(path: Path.() -> Unit) = drawPath(Path().apply(path), color, style = stroke)
            when (name) {
                "accept" -> line { moveTo(3f,12f); lineTo(9f,18f); lineTo(21f,5f) }
                "edit" -> line {
                    moveTo(3f,21f); lineTo(4.3f,15.4f); lineTo(16.1f,3.6f)
                    quadraticTo(17.5f,2.2f,18.9f,3.6f); lineTo(20.4f,5.1f)
                    quadraticTo(21.8f,6.5f,20.4f,7.9f); lineTo(8.6f,19.7f); close()
                    moveTo(13.8f,5.9f); lineTo(18.1f,10.2f)
                    moveTo(12.5f,21f); lineTo(21f,21f)
                }
                "trash" -> line {
                    moveTo(3f,6f); lineTo(21f,6f)
                    moveTo(9f,6f); lineTo(9f,3f); lineTo(15f,3f); lineTo(15f,6f)
                    moveTo(5.5f,6f); lineTo(6.5f,19f); quadraticTo(6.6f,21f,8.5f,21f)
                    lineTo(15.5f,21f); quadraticTo(17.4f,21f,17.5f,19f); lineTo(18.5f,6f)
                    moveTo(10f,10f); lineTo(10f,17f); moveTo(14f,10f); lineTo(14f,17f)
                }
                "tag" -> {
                    line {
                        moveTo(3f, 5f); quadraticTo(3f, 3f, 5f, 3f); lineTo(11f, 3f)
                        quadraticTo(12f, 3f, 13f, 4f); lineTo(21f, 12f)
                        quadraticTo(22f, 13f, 21f, 14f); lineTo(14f, 21f)
                        quadraticTo(13f, 22f, 12f, 21f); lineTo(4f, 13f)
                        quadraticTo(3f, 12f, 3f, 11f); close()
                    }
                    drawCircle(color, 1.55f, Offset(8f, 8f))
                }
                "slot" -> for (x in listOf(3f, 13.5f)) for (y in listOf(3f, 13.5f))
                    drawRoundRect(color, Offset(x,y), Size(7.5f,7.5f), CornerRadius(2.1f),
                        style = if (x > 10f && y < 10f) androidx.compose.ui.graphics.drawscope.Fill else stroke)
                "clear" -> {
                    drawCircle(color, 8.75f, Offset(12f,12f), style = stroke)
                    line { moveTo(5.8f,18.2f); lineTo(18.2f,5.8f) }
                }
                "add" -> line { moveTo(5f,12f); lineTo(19f,12f); moveTo(12f,5f); lineTo(12f,19f) }
                "phone" -> {
                    drawRoundRect(color, Offset(5.5f, 2f), Size(13f, 20f), CornerRadius(3f), style = stroke)
                    line { moveTo(10.5f, 18.5f); lineTo(13.5f, 18.5f) }
                }
                "close" -> line { moveTo(6f,6f); lineTo(18f,18f); moveTo(6f,18f); lineTo(18f,6f) }
                "prev", "next" -> {
                    val x = if (name == "prev") 15f else 9f
                    line { moveTo(x,5f); lineTo(24f-x,12f); lineTo(x,19f) }
                }
            }
        }
    }
}

@Composable
internal fun NoteEditButton(enabled: Boolean = true, onPress: () -> Unit) {
    CabinetButton("编辑回忆备注","edit",compact=true,enabled=enabled,primary=true,onPress=onPress)
}

@Composable
internal fun NoteEditActions(notes: AlbumNotes, id: String, isCurrent: () -> Boolean = { true }) {
    val keyboard = LocalSoftwareKeyboardController.current
    CabinetButton("取消编辑备注","close",compact=true) {
        if (isCurrent() && notes.editingId == id) {
            notes.dismiss(id)
            keyboard?.hide()
        }
    }
    CabinetButton("保存备注","accept",compact=true,primary=true) {
        if (isCurrent() && notes.save(id)) keyboard?.hide()
    }
}

@Composable
internal fun NoteEditFooter(
    notes: AlbumNotes, id: String, hasNote: Boolean, isCurrent: () -> Boolean = { true }
) {
    val keyboard = LocalSoftwareKeyboardController.current
    var confirm by remember(id) { mutableStateOf(false) }
    LaunchedEffect(confirm) {
        if (confirm) { delay(3000L); confirm = false }
    }
    Row(Modifier.fillMaxWidth().padding(start=8.dp), verticalAlignment=Alignment.CenterVertically) {
        Words(notes.error ?: "按回车保存",16,
            if (notes.error == null) secondary else Color(0xFFFFB8A7),
            modifier=Modifier.weight(1f),lines=2)
        if (hasNote) {
            CabinetButton(if (confirm) "确认清除" else "清除备注",
                icon=if (confirm) "" else "trash",compact=!confirm) {
                if (isCurrent() && notes.editingId == id) {
                    if (confirm) {
                        notes.remove(id)
                        keyboard?.hide()
                    } else confirm = true
                }
            }
        }
    }
}

@Composable
private fun GlassSwatch(hue: Color, active: Boolean) {
    Canvas(Modifier.size(44.dp).glassKey(false)) {
        // Local 74-unit canvas. The lower caustic, soft shoulder and reflected
        // window share the light direction used by the physical memory orbs.
        withTransform({ scale(size.width/74f, size.height/74f, Offset.Zero) }) {
            val mid = Offset(37f,37f)
            val milk = lerp(hue, Color.White, .54f)
            val deep = lerp(hue, Color(0xFF120F23), .56f)
            drawCircle(Brush.radialGradient(listOf(hue.copy(.44f), hue.copy(0f)), mid, 37f), 37f, mid)
            drawCircle(Brush.radialGradient(
                0f to milk, .34f to hue, .78f to deep, 1f to hue,
                center = Offset(32f,30f), radius = 34f
            ), 25f, mid)
            drawCircle(Brush.radialGradient(
                .54f to Color.Transparent, .89f to hue.copy(.5f), 1f to milk,
                center = mid, radius = 25f
            ), 25f, mid)
            drawOval(Brush.radialGradient(listOf(Color.White.copy(.8f), milk.copy(0f)), Offset(42f,56f), 14f),
                Offset(27f,47f), Size(28f,14f))
            drawArc(Color.White.copy(.35f), 224f, 85f, false, Offset(16f,16f), Size(42f,42f),
                style = Stroke(width = 1.55f, cap = StrokeCap.Round))
            drawOval(Color.White.copy(.89f), Offset(24f,21f), Size(9f,6f))
            drawCircle(Color.White.copy(.74f), 1.5f, Offset(22.5f,30f))
            if (active) {
                drawCircle(label, 29.5f, mid, style = Stroke(2f))
                drawCircle(label, 10f, Offset(58f,57f))
                drawPath(Path().apply { moveTo(53.5f,57f); lineTo(57f,60f); lineTo(63f,53.5f) },
                    Color(0xFF182029), style = Stroke(2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@Composable
private fun Details(item: MemoryItem) {
    if (item.starter) {
        Words("${item.starterType}  ·  ${item.title}", 17, secondary, modifier = Modifier.padding(start = 8.dp))
        return
    }
    val context = LocalContext.current.applicationContext
    val meta by produceState(CardMetadata.fromCatalog(item),item) { value = CardMetadata.load(context,item) }
    if (meta.captured == null && meta.added == null && meta.location == null) return
    @Composable fun field(name: String, value: String?) {
        if (value == null) return
        Row(Modifier.fillMaxWidth().height(30.dp),verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Words(name,16,secondary,modifier=Modifier.width(82.dp))
            Words(value,17,label)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        field("拍摄时间",meta.captured)
        field("添加时间",meta.added)
        field("拍摄地点",meta.location)
    }
}

@Composable
internal fun NoteField(notes: AlbumNotes, id: String) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    var value by remember(id) {
        mutableStateOf(TextFieldValue(notes.editedText, TextRange(notes.editedText.length)))
    }
    fun commit() {
        if (notes.save(id)) keyboard?.hide()
    }
    // The PICO field's opaque focus fill can overpaint both the compositor
    // and the text. Keep a single glass well and the system IME connection.
    BasicTextField(
        value = value,
        textStyle = TextStyle(color = Color.White, fontSize = 20.sp),
        cursorBrush = SolidColor(Color.White),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min=66.dp).padding(horizontal=18.dp),
                contentAlignment=Alignment.CenterStart) {
                if (value.text.isEmpty()) Words("添加回忆备注",20,Color.White.copy(.62f))
                inner()
            }
        },
        onValueChange = { next ->
            // Keep the IME's composing range intact while selecting Chinese candidates.
            val enter = next.text.endsWith('\n') || next.text.endsWith('\r')
            value = next
            notes.editedText = next.text.trimEnd('\n','\r')
            if (enter && next.composition == null) commit()
        },
        modifier = Modifier.fillMaxWidth().glassWell().focusRequester(focus)
            .semantics { contentDescription = "回忆备注" }
            .onFocusChanged { focused = it.hasFocus }
            .onKeyEvent { event ->
                val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                if (enter && event.type == KeyEventType.KeyUp && value.composition == null) {
                    commit()
                    true
                } else false
            },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit() },onSend = { commit() },onGo = { commit() })
    )
    LaunchedEffect(focus) {
        if (notes.pinnedId == id) delay(PaletteArc.CLOSE_MS.toLong())
        if (notes.editingId == id) focus.requestFocus()
    }
    LaunchedEffect(focused, keyboard) {
        if (focused) {
            withFrameNanos {}
            keyboard?.show()
        }
    }
}

@Composable
private fun MemoryCard(
    notes: AlbumNotes, item: MemoryItem, tone: MemoryTone?, pinned: Boolean,
    onTone: (MemoryTone?) -> Unit = {}, onDismiss: () -> Unit = {}
) {
    val id = item.id
    val note = remember(id,notes.revision) { notes.get(id) }
    val editing = notes.editingId == id
    val tint = tone?.let { Color(it.argb) } ?: Color(0xFFBCD8FA)
    var saved by remember(id) { mutableStateOf(false) }
    val initialVersion = remember(id) { notes.revision }
    LaunchedEffect(notes.revision) {
        saved = note != null && initialVersion != notes.revision
        if (saved) {
            delay(1700L)
            saved = false
        }
    }
    fun edit() = notes.beginEdit(id)
    Column(Modifier.fillMaxSize()
        .noteGlass(tint, lightOnLeft = pinned && (notes.cardPoint?.x ?: 0f) > 0f)
        .then(if (pinned && !editing) Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null, onClickLabel = "填写备注", onClick = ::edit
        ) else Modifier)
        .padding(24.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment=Alignment.CenterVertically) {
            if (tone != null) {
                Box(Modifier.size(19.dp).background(Brush.verticalGradient(listOf(
                    lerp(tint,Color.White,.6f),tint,lerp(tint,Ink,.28f))),CircleShape)
                    .border(1.dp,Color.White.copy(.52f),CircleShape)
                    .clearAndSetSemantics { contentDescription = tone.title })
            }
            Words("回忆备注",24,Color.White,true,Modifier.weight(1f))
            if (editing) {
                NoteEditActions(notes,id)
            } else {
                if (saved) Words("已保存",16,Color.White)
                NoteEditButton(onPress=::edit)
                if (!pinned) CabinetButton("关闭","close",compact=true,onPress=onDismiss)
            }
        }
        if (editing) {
            Column(Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement=Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                NoteField(notes,id)
                NoteEditFooter(notes,id,hasNote=note != null)
            }
        } else {
            val scroll = rememberScrollState()
            Box(Modifier.weight(1f).fillMaxWidth()
                .cabinetTap(note?.let { "编辑备注，$it" } ?: "填写备注",::edit)
                .padding(18.dp),contentAlignment=if (note == null) Alignment.Center else Alignment.TopStart) {
                if (note == null) {
                    Words("写下这段回忆",20,Color.White)
                } else Words(note,21,Color.White,modifier=Modifier.verticalScroll(scroll),lines=Int.MAX_VALUE)
            }
        }
        Details(item)
        if (!pinned && !editing) {
            Row(Modifier.fillMaxWidth().height(46.dp),verticalAlignment=Alignment.CenterVertically) {
                for (entry in MemoryTone.entries) {
                    val active = tone == entry
                    Box(Modifier.weight(1f).height(46.dp)
                        .cabinetTap(if (active) "取消标色" else entry.title,
                            onPress={ onTone(if (active) null else entry) },selectedTone=active,raised=false),
                        contentAlignment=Alignment.Center) { GlassSwatch(Color(entry.argb),active) }
                }
            }
        }
    }
}
