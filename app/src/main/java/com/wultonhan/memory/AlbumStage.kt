package com.wultonhan.memory

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Immutable rail order. Only the active window owns bitmaps, so completing
 * one asynchronous decode cannot rebuild or re-sort the other album rows. */
internal class AlbumTrackIndex(
    private val archive: MemoryArchive, arrivals: Set<String>, admitted: Set<String>,
    labelOrder: Map<String, Long>
) {
    private val timeline = if (arrivals.isEmpty()) archive.items else
        archive.items.filterNot { it.id in arrivals && it.id !in admitted }
    private val rank = if (timeline.size == archive.items.size) archive.rank else MemoryArchive.index(timeline)
    val balls = timeline.map(::metadata)
    val marked: List<StageBall> = balls.filterTo(ArrayList()) { it.argb != MemoryTone.CLEAR }.apply {
        // A stable sort preserves catalogue order when two marks share a
        // timestamp. Compare primitive values instead of boxing per comparison.
        sortWith { a,b -> (labelOrder[b.id] ?: 0L).compareTo(labelOrder[a.id] ?: 0L) }
    }

    // MediaLibrary is newest first (added DESC, rowid DESC), and our
    // poster/decode priority uses that order. Rail slot zero is the bottom.
    // Cache reversed views rather than copying either list on each frame.
    val timeBottomUp = balls.asReversed()
    val colourBottomUp = marked.asReversed()

    fun ball(id: String) = rank[id]?.let { balls[it] }

    private fun metadata(item: MemoryItem) = StageBall(
        item.id, archive.mark(item.id)?.tone?.argb ?: MemoryTone.CLEAR,
        animated = item.animated, transparent = item.transparent, missing = item.missing)

    // A projection requested during staged arrivals can precede the
    // catalogue animation that would make the item visible on the rail.
    fun docked(item: MemoryItem) = ball(item.id) ?: metadata(item)

    // Preserve catalogue order for animation priority and duplicate sources,
    // regardless of the order in which the two rails emitted their IDs.
    fun visible(window: Set<String>, preview: String?, playing: String?): List<MemoryItem> {
        val indices = IntArray(window.size + 2)
        var count = 0
        for (id in window) rank[id]?.let { indices[count++] = it }
        if (preview != null && preview !in window) rank[preview]?.let { indices[count++] = it }
        if (playing != null && playing != preview && playing !in window)
            rank[playing]?.let { indices[count++] = it }
        indices.sort(0, count)
        return List(count) { timeline[indices[it]] }
    }

    // A neighbouring bead may already be visible on the opposite track. Avoid
    // warming legacy sources that cannot be reused by the revision-aware cache.
    fun neighbours(ids: Set<String>, window: Set<String>, preview: String?, playing: String?) =
        ids.mapNotNull { id ->
            if (id in window || id == preview || id == playing) null
            else rank[id]?.let { timeline[it] }?.takeIf {
                !it.missing && (it.builtin || !it.contentHash.isNullOrBlank())
            }
        }
}

@Composable
private fun rememberRailCover(
    queue: RailPosterQueue<OrbCover>, item: MemoryItem, priority: Boolean
): OrbCover? {
    val result = remember(queue, item.source, item.missing, item.layout, item.sizeBytes,
        item.isPhoto, item.coverPath, item.contentHash) { mutableStateOf<OrbCover?>(null) }
    LaunchedEffect(result, priority) {
        if (result.value == null) result.value = queue.load(item, priority)
    }
    return result.value
}

@Composable
fun AlbumStage(c: AlbumController, eyeHeight: Float) {
    CompositionLocalProvider(LocalRailGlass provides c.path.railGlass) {
        AlbumScene(c,eyeHeight)
    }
}

@Composable
private fun AlbumScene(c: AlbumController, eyeHeight: Float) {
    val owner = LocalLifecycleOwner.current
    val notes = remember(c) { c.notes() }
    DisposableEffect(notes) { onDispose { c.detachNotes(notes) } }
    val context = LocalContext.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _,event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> c.refresh()
                Lifecycle.Event.ON_DESTROY -> {
                    c.eject()
                    c.panel = Panel.CLOSED
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(c) { if (!c.loaded) c.refresh() }
    LaunchedEffect(c, owner, c.inboxRevision) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { c.watchInbox() }
    }

    LaunchedEffect(c.loaded, c.path.mounted, c.reviewStarter) {
        val requested = c.reviewStarter ?: return@LaunchedEffect
        if (!c.loaded || !c.path.mounted) return@LaunchedEffect
        c.reviewStarter = null
        val selected = c.item(requested)?.takeIf { it.starter } ?: return@LaunchedEffect
        if (c.path.controls.driver?.emptyStage != true) {
            c.select(selected.id)
            c.play(selected.id)
        }
        android.util.Log.i("MemoryReview","Selected " + selected.id)
    }
    val prefs = remember { context.getSharedPreferences("memory_rails_1", 0) }
    var window by remember { mutableStateOf(emptySet<String>()) }
    var nearby by remember { mutableStateOf(emptySet<String>()) }
    var editing by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Notice?>(null) }
    var labelOrder by remember {
        mutableStateOf(prefs.all.mapNotNull { (k,v) -> (v as? Long)?.let { k to it } }.toMap())
    }
    fun tag(id: String, tone: MemoryTone?): Boolean {
        val before = c.mark(id)?.tone
        if (!c.label(id, tone)) return false
        if (tone != before) {
            val order = maxOf(System.currentTimeMillis(), (labelOrder.values.maxOrNull() ?: 0L) + 1L)
            val edit = prefs.edit()
            if (tone == null) edit.remove(id) else edit.putLong(id, order)
            edit.apply()
            labelOrder = if (tone == null) labelOrder - id else labelOrder + (id to order)
        }
        return true
    }
    val guide = c.guide
    LaunchedEffect(confirmation) {
        if (confirmation != null) { delay(2600L); confirmation = null }
    }
    LaunchedEffect(c.notice) { c.notice?.let { confirmation = it } }
    // The first real photo can retire the demo while its editor is open.
    val editorId = editing
    val editItem = editorId?.let(c::item)
    DisposableEffect(notes, editItem?.id) {
        onDispose { editItem?.let { notes.dismiss(it.id) } }
    }
    fun dismissEditor() {
        editing?.let(notes::dismiss)
        editing = null
    }
    LaunchedEffect(editorId, editItem) {
        if (editorId != null && editItem == null) dismissEditor()
    }
    val ready = c.loaded && !guide.visible && !c.importing && !c.path.gripActive && c.path.previewId == null && editItem == null
    // Explain direct touch once, after seating, when the hand can actually
    // perform it. Don't cover the editor or displace an import/error message.
    LaunchedEffect(c.playingId, ready, c.showSources) {
        if (c.playingId == null || !ready || c.showSources || c.items.size < 2 ||
            prefs.getBoolean("projected_hint",false)) return@LaunchedEffect
        delay(850L)
        if (confirmation == null && c.reveal == 1f &&
            context.checkSelfPermission(HAND_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            confirmation = Notice("轻点放映球看详情，手背左右拨换时间，上下拨换同色")
            prefs.edit().putBoolean("projected_hint",true).apply()
        }
    }
    var trackingEnabled by remember {
        mutableStateOf(context.checkSelfPermission(HAND_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                trackingEnabled = context.checkSelfPermission(HAND_PERMISSION) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                delay(1000)
            }
        }
    }
    LaunchedEffect(trackingEnabled, ready, c.showSources) {
        if (!trackingEnabled || !ready || c.showSources || prefs.getBoolean("palm_up_hint",false)) return@LaunchedEffect
        delay(950)
        snapshotFlow { confirmation == null }.first { it }
        if (c.path.controls.center == null)
            confirmation = Notice("手心朝上，点手腕旁的问号重看教程")
        prefs.edit().putBoolean("palm_up_hint",true).apply()
    }
    LaunchedEffect(ready, c.playingId) {
        if (ready) c.publishPending()
    }
    // The scene needs the complete delta before it can reserve the top of
    // the S. Present the old queue first, even on a cold start, then admit
    // every new ID in the same frame. Keep the batch stable across poster
    // updates and notice dismissal so neither can restart the motion.
    val arrivals = c.arrivals
    var incoming by remember(c) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(ready, arrivals, c.inboxProblem, c.path.mounted) {
        if (!ready || arrivals.isEmpty() && !c.inboxProblem) return@LaunchedEffect
        // A small phone transfer can finish before PICO has mounted the
        // 3D scene. Deliver the delta only after its baseline can be seen.
        if (arrivals.isNotEmpty()) {
            if (!c.path.mounted) return@LaunchedEffect
            withFrameNanos { }
            if (!c.path.mounted) return@LaunchedEffect
        }
        if (arrivals != c.arrivals || c.importing || c.path.gripActive ||
            c.path.previewId != null || editing?.let(c::item) != null) return@LaunchedEffect
        if (arrivals.isNotEmpty()) incoming = arrivals
        c.showArrivals()?.let { confirmation = Notice(it) }
    }

    val archive = c.archive
    val tracks = remember(archive, arrivals, labelOrder) {
        AlbumTrackIndex(archive, arrivals, emptySet(), labelOrder)
    }
    val playing = c.playing
    val preview = c.path.previewId
    val visible = remember(tracks,window,preview,playing?.id) {
        tracks.visible(window,preview,playing?.id)
    }
    val queue = remember(c, context) {
        RailPosterQueue<OrbCover>(bytes = { checkNotNull(it.eyes).allocationByteCount }) { item ->
            val pair = loadOrbStereo(context.applicationContext, item)
            if (pair != null) OrbCover(pair) else withContext(Dispatchers.IO) {
                runCatching { c.poster(item) }.getOrNull()?.let { OrbCover(it, stereo = false) }
            }
        }
    }
    val neighbours = remember(tracks, nearby, window, preview, playing?.id) {
        tracks.neighbours(nearby, window, preview, playing?.id)
    }
    LaunchedEffect(owner, queue, neighbours) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { queue.prefetch(neighbours) }
    }
    val frames = c.path.photos
    val revealed = remember(c) { derivedStateOf { c.reveal > 0f } }.value
    SideEffect { frames.sync(preview, playing?.takeIf { it.animated }?.id, revealed) }
    // Keep the player through grabs and label changes. Only a new visible
    // projection rewinds it. Suspend decoding when the scene goes away.
    val animations = remember(visible,preview,playing?.id) { activeAnimations(visible, preview, playing?.id) }
    for (item in animations) {
        key(item.id) {
            val active by rememberUpdatedState(item.id == preview || item.id == playing?.id)
            LaunchedEffect(owner, frames, item.source, item.contentHash) {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    // Do not open an animated decoder for a passing row. A grab
                    // wakes the wait immediately without restarting a live player.
                    if (!active) withTimeoutOrNull(80L) { snapshotFlow { active }.first { it } }
                    frames.start(context, item).use { awaitCancellation() }
                }
            }
        }
    }
    val covered = HashMap<String, StageBall>(visible.size * 4 / 3 + 1)
    for (item in visible) {
        // The live catalogue has UNIQUE(source), with one ID shared by both
        // rails. Artwork leaving the window must not remain on the base lists.
        key(item.id) {
            val cover = rememberRailCover(queue, item, item.id == preview || item.id == playing?.id)
            if (cover?.eyes != null) {
                val base = checkNotNull(tracks.ball(item.id))
                covered[item.id] = remember(base, cover) { base.copy(cover = cover.eyes, stereo = cover.stereo) }
            }
        }
    }
    MemoryStage(
        path = c.path, notes = notes, balls = tracks.timeBottomUp, stored = tracks.colourBottomUp,
        incoming = incoming, playingId = playing?.id,
        eyeHeight = eyeHeight, leftHand = c.leftHand,
        onSelect = { c.showSources = false; dismissEditor(); c.select(it) },
        onTap = { id -> c.showSources = false; dismissEditor(); if (editorId != id) editing = id },
        onHeldTone = { id,tone -> tag(id,tone) },
        onPlay = { c.select(it); c.play(it); c.playingId == it },
        onEject = { c.eject() }, dockedBall = playing?.let { covered[it.id] ?: tracks.docked(it) },
        covered = covered, allowBrush = editItem == null && !c.showSources && !c.importing,
        pointerOnly = !trackingEnabled && c.path.controls.driver == null,
        onReload = { c.reloadAlbum() },
        onManage = { c.reloadAlbum(manage = true) },
        onGuide = guide::open,
        guideOpen = guide.visible,
        onWindow = { if (window != it) window = it },
        onPrefetch = { if (nearby != it) nearby = it },
        onHint = { confirmation = Notice(it) },
        onUnavailable = { android.util.Log.e("MemoryStage", "Orb stage unavailable") }
    )
    val card = preview?.takeIf { it == notes.pinnedId }?.let(c::item) ?: editItem
    // Stay mounted through the exit flight, including a re-grab or pinch release.
    MemoryEditor(eyeHeight, card, card?.let { c.mark(it.id)?.tone }, notes,
        onTone = { tone -> if (editItem != null) tag(editItem.id, tone) },
        onDismiss = ::dismissEditor)
    val controls = c.path.controls
    if (guide.visible || c.showSources || card != null) {
        SideEffect { controls.hide() }
    } else if (preview == null) {
        val center = controls.center
        if (center != null && playing != null) PlayerPanel(c,eyeHeight,center, onTone = ::tag, notes = notes)
    }
    if (guide.visible) {
        CardPanel(eyeHeight, 960, 540, null, pose = StagePoint(0f, 30f, -1000f), guide = true) {
            GuideCard(guide.page, guide::move, guide::close, onLayout = guide.onLayout)
        }
    } else if (c.showSources && preview == null && editItem == null) {
        GalleryAccessCard(c, eyeHeight)
    } else if (editItem == null && (ready || (preview == null && confirmation != null))) {
        RailNotice(eyeHeight,
            confirmation?.text ?: if (c.loaded && c.items.isEmpty()) "点按载入，接收手机照片" else null)
    }
}

internal fun AlbumController.orbOptics(id: String, p: Optics = OrbLab.tuning.params) =
    p.copy(labelColor = mark(id)?.tone?.argb ?: MemoryTone.CLEAR)

@Composable
fun Artwork(item:MemoryItem,bmp:Bitmap?,modifier:Modifier,play:(()->Unit)?=null) {
    val shade=hue(item.mood)
    Box(modifier.clip(RoundedCornerShape(18.dp)).background(Ink)) {
        if(bmp!=null && !item.missing) Image(bmp.asImageBitmap(),item.title,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        else Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(shade.copy(.24f),Ink))),
            contentAlignment=Alignment.Center) {
            if(item.missing) Words("需要重新关联",17,Paper,true)
            else Mark(if(item.isPhoto) "photo" else "orbit",shade,58)
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            listOf(Color.Transparent,Color.Transparent,Color(0x99040C13)))))
        Words(when {
            item.spatialPhoto -> "空间照片"
            item.animated -> "动图"
            item.isPhoto -> "照片"
            item.layout == Layout.MULTIVIEW -> "空间视频  " + clock(item.durationMs)
            else -> clock(item.durationMs)
        },14,Paper,true,
            Modifier.align(Alignment.BottomEnd).padding(11.dp)
                .background(Color(0xA6000916),RoundedCornerShape(8.dp)).padding(horizontal=8.dp,vertical=3.dp))
        if(play!=null && !item.missing) Box(Modifier.align(Alignment.Center)
            .size(54.dp).background(Color(0x920D1423),RoundedCornerShape(27.dp))
            .border(1.dp,Color(0x7EFFFFFF),RoundedCornerShape(27.dp)).action("放映"+item.title,block=play),
            contentAlignment=Alignment.Center) { Mark("play",Paper,23) }
    }
}

