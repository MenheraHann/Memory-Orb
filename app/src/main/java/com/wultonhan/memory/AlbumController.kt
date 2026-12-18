package com.wultonhan.memory

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

enum class Panel { CLOSED, COVERS, DETAILS, IMPORT, FORMAT, REMOVE, GUIDE }
class Notice(val text: String)

/** The console, projector and screen share a single selection and playback state. */
class AlbumController(private val app: MemoryApplication) {
    internal val productName = app.getString(R.string.product_name)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val worker = io.asCoroutineDispatcher()
    private val library by lazy { MediaLibrary(app) }
    private val prefs = app.getSharedPreferences("memory_view", Context.MODE_PRIVATE)
    internal val guide = AlbumGuide(prefs.getBoolean("guide_seen", false)) {
        prefs.edit().putBoolean("guide_seen", true).apply()
    }
    private val archivePrefs = app.getSharedPreferences("memory_archive_device_v1", Context.MODE_PRIVATE)
    internal var reviewStarter by mutableStateOf<String?>(null)
    internal var archive by mutableStateOf(MemoryArchive.restore(emptyList(), emptyMap<String, String>()))
        private set
    var shelf by mutableStateOf(Shelf(selected = prefs.getString("last", null)))
        private set
    var panel by mutableStateOf(Panel.CLOSED)
    var leftHand by mutableStateOf(prefs.getBoolean("projector_left", false))
        private set
    val items get() = archive.items
    // Deliver arrival feedback after the current interaction has finished.
    internal var arrivals by mutableStateOf(emptySet<String>())
        private set
    internal val waiting get() = if (arrivals.isEmpty()) archive.waiting else archive.waiting.filterNot { it.id in arrivals }
    internal val stored get() = archive.stored
    internal fun item(id: String) = archive.item(id)
    internal fun mark(id: String) = archive.mark(id)
    internal fun label(id: String, tone: MemoryTone?) = publish(archive.label(id, tone))
    internal fun place(id: String, slot: CabinetSlot) = publish(archive.place(id, slot))

    // SharedPreferences.apply updates the in-process snapshot before returning.
    // A refresh that started before a grab therefore sees the newest assignments.
    private fun publish(next: MemoryArchive?): Boolean {
        if (next == null) return false
        if (next === archive) return true
        val saved = archivePrefs.all
        val encoded = next.encoded()
        if (saved != encoded) {
            val edit = archivePrefs.edit()
            for (id in saved.keys) if (id !in encoded) edit.remove(id)
            for ((id, value) in encoded) if (saved[id] != value) edit.putString(id, value)
            edit.apply()
        }
        archive = next
        return true
    }
    var busy by mutableStateOf(false)
        private set
    var hasShowcase by mutableStateOf(false)
        private set
    var hasExtra by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var notice by mutableStateOf<Notice?>(null)
        private set
    var playingId by mutableStateOf<String?>(null)
        private set
    var resumeSignal by mutableStateOf(0)
        private set
    internal val path = ProjectionPath()
    private var noteSession: AlbumNotes? = null
    internal fun notes() = noteSession ?: AlbumNotes(path, TextNoteStore(app))
        .also { noteSession = it }

    internal fun detachNotes(owner: AlbumNotes) {
        if (noteSession === owner) noteSession = null
        owner.close()
    }
    internal val preview get() = path.previewId?.let(::item)?.takeUnless { it.missing }
    internal val reveal get() = path.reveal
    private var outstanding = 0
    private var picking by mutableStateOf(false)
    internal var inboxMode by mutableStateOf(InboxMode.OFF)
        private set
    internal var inboxRevision by mutableIntStateOf(0)
        private set
    internal var inboxProblem by mutableStateOf(false)
        private set
    internal val importing get() = picking || busy
    val filtered get() = if (shelf.filter == ALL) items else items.filter { it.mood == shelf.filter }
    val shown get() = filtered.drop(shelf.page * PAGE_SIZE).take(PAGE_SIZE)
    val selected get() = shelf.selected?.let(::item)
    val playing get() = playingId?.let(::item)
    private val keys get() = filtered.map { it.id }

    fun tell(text:String) {
        val message = Notice(text)
        notice = message
        main.postDelayed({ if (notice === message) notice = null }, 3900)
    }
    fun switchHand() {
        leftHand = !leftHand
        prefs.edit().putBoolean("projector_left", leftHand).apply()
    }
    fun toggle(page: Panel) {
        panel = if (panel == page) Panel.CLOSED else page
    }
    private fun applyShelf(s: Shelf) {
        shelf = s
        s.selected?.let { prefs.edit().putString("last", it).apply() }
        if (panel != Panel.CLOSED && panel != Panel.COVERS) panel = Panel.DETAILS
    }
    fun filter(mood:String) {
        applyShelf(Shelf(mood).normalized(items.filter { mood == ALL || it.mood == mood }.map { it.id }))
    }
    fun turn(by:Int) = applyShelf(shelf.turn(by, keys))
    fun select(id:String) {
        // Picking a rail bead should not allocate two copies of the album's IDs.
        val filter = shelf.filter
        if (filter != ALL && item(id)?.mood != filter) shelf = Shelf()
        if (shelf.filter == ALL) {
            val index = archive.rank[id]
            if (index != null) {
                applyShelf(shelf.copy(page = index / PAGE_SIZE, selected = id))
                return
            }
            shelf = Shelf()
        }
        applyShelf(shelf.normalized(keys,id))
    }

    // The worker can index a whole transfer while a hand is moving. Only the
    // newest snapshot is displayed, after an incompatible interaction finishes.
    private var pendingRows: List<MemoryItem>? = null
    private var hasSnapshot = false
    private var preferStarter = false
    internal val viewingStarter get() = items.firstOrNull()?.starter == true
    internal val hasPersonal get() = archive.rows.any { !it.builtin }
    internal val hasStarter get() = archive.rows.any { it.starter }

    internal fun switchAlbum() {
        if (importing || playingId != null || path.gripActive || path.previewId != null) {
            tell("请等相册更新完成，放回手中的球并结束放映后再切换")
            return
        }
        if (!hasStarter || !hasPersonal) return
        preferStarter = !viewingStarter
        showSources = false
        applyRows(pendingRows ?: archive.rows, switching = true)
        tell(if (viewingStarter) "体验相册 · 捏起一颗球，放进放映架的光柱里" else "已回到我的相册")
    }

    private fun receiveSnapshot(rows: List<MemoryItem>) {
        pendingRows = rows
        publishPending()
    }

    internal fun publishPending() {
        val rows = pendingRows ?: return
        if (importing || !canPublishInbox(rows, playing, path.gripActive, path.previewId)) return
        applyRows(rows)
    }

    private fun applyRows(rows:List<MemoryItem>, switching: Boolean = false) {
        pendingRows = null
        if (rows.none { !it.builtin }) preferStarter = false
        val next = MemoryArchive.device(rows, archivePrefs.all, preferStarter)
        arrivals = if (switching) emptySet() else next.pendingArrivals(if (hasSnapshot) archive else null, arrivals)
        publish(next)
        hasSnapshot = true
        if (shelf.filter != ALL && filtered.isEmpty() && rows.isNotEmpty()) shelf = Shelf()
        shelf = shelf.normalized(keys)
        if (playingId != null && playing?.missing != false) eject()
        if (path.previewId != null && preview == null) path.open()
        if (selected == null && (panel == Panel.FORMAT || panel == Panel.REMOVE)) panel = Panel.DETAILS
        loaded = true
    }

    // Serialise import, label changes and access checks. Never read media on the UI thread.
    private fun <T> task(work: () -> T, fail: (Exception) -> Unit = {
        tell((it as? LibraryProblem)?.description ?: "未能完成操作，请检查文件和剩余空间")
    }, success: (T) -> Unit) {
        outstanding++
        busy = true
        io.execute {
            val finish = {
                outstanding--
                busy = outstanding != 0
            }
            try {
                val result = work()
                main.post { finish(); success(result) }
            } catch (e: Exception) {
                main.post { finish(); loaded = true; fail(e) }
            }
        }
    }

    fun refresh() {
        if (!busy && !picking) task({
            library.list() to app.assets.list("showcase").orEmpty().toSet()
        }, { error ->
            android.util.Log.e("MemoryStage", "Album loading failed: " + error.javaClass.simpleName)
            tell("暂时无法读取相册，请稍后重试")
        }) { (rows, files) ->
            hasShowcase = files.containsAll(AppleShowcase.defaults)
            hasExtra = AppleShowcase.extra in files
            receiveSnapshot(rows)
        }
    }
    fun poster(item:MemoryItem):Bitmap? =
        if (item.missing) null else library.sharedPoster(MemoryArchive.posterSource(item))
    fun photo(item:MemoryItem):Bitmap? = if (item.missing) null else library.photo(item,2560)

    private val inboxEvents = Channel<Unit>(Channel.CONFLATED)
    private var checkingAlbum = false

    private var galleryPanel by mutableStateOf(GalleryPanel.CLOSED)
    internal var showSources: Boolean
        get() = galleryPanel != GalleryPanel.CLOSED
        set(value) { galleryPanel = if (value) GalleryPanel.SOURCES else GalleryPanel.CLOSED }
    internal val confirmingLoad get() = galleryPanel == GalleryPanel.LOAD || galleryPanel == GalleryPanel.AUTHORIZE
    internal var galleryFull by mutableStateOf(false)
        private set
    internal var galleryPartial by mutableStateOf(false)
        private set
    internal var galleryDenied by mutableStateOf(false)
        private set
    private var requestingPermission = false
    private var galleryConfirmed = prefs.getBoolean("gallery_confirmed", false)
    private var folderReadable by mutableStateOf(false)
    private val canLoad get() = galleryFull || galleryPartial || folderReadable
    internal val needsGalleryRequest get() = galleryPanel == GalleryPanel.AUTHORIZE || !canLoad

    private fun updateAccess() {
        galleryFull = DeviceGallery.canReadAll(app)
        galleryPartial = !galleryFull && DeviceGallery.canRead(app)
        if (galleryFull || galleryPartial) galleryDenied = false
    }

    // Opening the source manager or an explanation is never itself a manual scan.
    fun reloadAlbum(manage: Boolean = false) {
        if (picking || requestingPermission || confirmingLoad) return
        updateAccess()
        if (checkingAlbum && !manage) return
        galleryPanel = galleryPanelForTap(manage, !hasSnapshot || viewingStarter, canLoad)
        if (!showSources) beginScan()
    }

    // Access from the source manager must explain the transition as well.
    internal fun requestGallery() {
        if (requestingPermission || galleryPanel != GalleryPanel.SOURCES) return
        if (viewingStarter || !hasSnapshot) galleryPanel = GalleryPanel.AUTHORIZE
        else askPermission()
    }

    internal fun confirmLoad() {
        if (!confirmingLoad || picking || requestingPermission || checkingAlbum) return
        updateAccess()
        if (!galleryFull && needsGalleryRequest) askPermission() else beginScan()
    }

    private fun askPermission() {
        val host = app.stageHost?.get()
        if (host == null) {
            showSources = true
            tell("请回到应用后重试")
            return
        }
        requestingPermission = true
        showSources = false
        host.requestGallery()
    }

    internal fun galleryResult() {
        requestingPermission = false
        updateAccess()
        galleryDenied = !galleryFull && !galleryPartial
        showSources = galleryDenied
        inboxRevision++
        if (!galleryDenied) beginScan()
    }

    private fun beginScan() {
        showSources = false
        if (!galleryConfirmed && (galleryFull || galleryPartial)) {
            galleryConfirmed = true
            prefs.edit().putBoolean("gallery_confirmed", true).apply()
        }
        checkingAlbum = true
        tell("正在检查照片和视频")
        inboxEvents.trySend(Unit)
    }

    internal fun configureInbox(context: Context, phoneOnly: Boolean = false) {
        if (picking) return
        if (playingId != null || path.gripActive || path.previewId != null) {
            tell("放回手中的球并结束放映后，可设置相册来源")
            return
        }
        try {
            val intent = Intent(context, PhoneInboxActivity::class.java).putExtra("phone_only",phoneOnly)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: RuntimeException) { tell("无法打开相册来源设置") }
    }

    internal fun inboxChanged() {
        checkingAlbum = false
        inboxRevision++
        refresh()
    }

    internal fun showArrivals(): String? {
        val count = arrivals.count { item(it) != null }
        arrivals = emptySet()
        val failed = inboxProblem
        inboxProblem = false
        return when {
            count > 0 && failed -> "收到 ${count} 颗 · 部分文件待重试"
            count > 0 -> "收到 ${count} 颗新回忆"
            failed -> "部分文件暂时无法读取"
            else -> null
        }
    }

    private data class InboxAccess(
        val trees: Set<InboxFolder>, val gallery: Set<InboxFolder>,
        val modes: Collection<InboxMode>
    ) {
        val mode get() = if (trees.isNotEmpty() || gallery.isNotEmpty()) InboxMode.ACTIVE else
            listOf(InboxMode.ERROR, InboxMode.LOST, InboxMode.PAUSED).firstOrNull { it in modes } ?: InboxMode.OFF
    }

    // Run on the same serial executor as the picker. Never query or decode on the render thread.
    internal suspend fun watchInbox() {
        val folders = InboxFolder.entries.toSet()
        val session = InboxSession()
        var reportedSourceError = false
        var refreshOnCommit = false
        val receipts = app.getSharedPreferences("phone_inbox_receipts", Context.MODE_PRIVATE)
        PhoneInbox.watch(app.contentResolver, folders, inboxEvents) {
            if (importing) return@watch 250L
            // Establish the on-disk baseline before the device scan can
            // commit new files. A failed first read is not an empty album.
            if (!hasSnapshot) {
                refresh()
                return@watch 2_000L
            }
            val manual = checkingAlbum
            try {
                publishPending()
                val discover = allowGalleryDiscovery(galleryConfirmed, hasPersonal)
                val access = withContext(worker) {
                    val modes = try { PhoneInbox.modes(app) }
                    catch (_: Exception) { mapOf(InboxFolder.PHONE to InboxMode.ERROR) }
                    val trees = modes.filterValues { it == InboxMode.ACTIVE || manual && it == InboxMode.PAUSED }.keys
                    val gallery = if (discover && DeviceGallery.canRead(app))
                        folders.filterTo(linkedSetOf()) { manual || !PhoneInbox.paused(app, it) }
                        else emptySet()
                    InboxAccess(trees, gallery, modes.values)
                }
                updateAccess()
                folderReadable = access.modes.any { it == InboxMode.ACTIVE || it == InboxMode.PAUSED }
                inboxMode = access.mode
                val active = access.trees + access.gallery
                if (active.isEmpty()) {
                    if (manual) {
                        checkingAlbum = false
                        showSources = true
                        refresh()
                    }
                    // Stay subscribed. A new request or permission change wakes
                    // this same receiver even if there was no source at launch.
                    return@watch 30_000L
                }
                val (rows, result, unreadable) = withContext(worker) {
                    var unreadable = false
                    val video = manual || PhoneInbox.includesVideos(app)
                    val files = buildList {
                        for (folder in active) {
                            // SAF also covers unindexed files. Prefer it when both
                            // APIs describe the same physical file.
                            if (folder in access.trees) try {
                                addAll(PhoneInbox.entries(app.contentResolver, folder))
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { unreadable = true }
                            if (folder in access.gallery) try {
                                addAll(DeviceGallery.entries(app, folder))
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { unreadable = true }
                        }
                    }.distinctBy { it.documentId }
                    val changes = session.collect(
                        files.filter { it.allowed(video) }, SystemClock::elapsedRealtime,
                        seen = { receipts.getString(it, null) },
                        record = { entry -> receipts.edit { putString(entry.documentId, entry.stamp) } },
                        receive = { entry ->
                            ensureActive()
                            library.receive(entry) { ensureActive() }?.id
                        }
                    )
                    if (changes.ids.isNotEmpty()) refreshOnCommit = true
                    val updated = if (changes.shouldPublish(refreshOnCommit, manual)) library.list() else null
                    Triple(updated, changes, unreadable)
                }
                if (result.failed || unreadable && !reportedSourceError) inboxProblem = true
                reportedSourceError = unreadable
                if (rows != null) {
                    refreshOnCommit = false
                    if (preferStarter && leaveStarterAfterLoad(manual, rows)) preferStarter = false
                    receiveSnapshot(rows)
                }
                if (manual && (result.failed || !result.pending || session.onlyBackoff)) {
                    checkingAlbum = false
                    val scopeLabel = if (galleryPartial) "已授权的照片和视频" else active.joinToString("、") { it.label }
                    if (unreadable) showSources = true
                    val status = when {
                        unreadable || result.failed || session.onlyBackoff -> "部分文件暂时无法读取"
                        pendingRows != null -> "放回球或结束放映后显示新回忆"
                        viewingStarter && !hasPersonal -> "没有找到可载入的照片或视频，已保留体验相册"
                        arrivals.isNotEmpty() -> "收到 ${arrivals.size} 颗新回忆"
                        else -> "$scopeLabel · 已是最新"
                    }
                    tell(status)
                }
                session.nextDelay
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                inboxMode = InboxMode.ERROR
                if (checkingAlbum) {
                    checkingAlbum = false
                    tell("检查相册失败 · 长按载入管理来源")
                }
                8_000L
            }
        }
    }

    fun pick(context:Context, photos:Boolean, replace:String? = null) {
        if (picking || busy) return
        panel = Panel.DETAILS
        picking = true
        try { PickerActivity.open(context, photos, replace) }
        catch (_: Exception) { pickerExit("无法打开系统选择器，请从系统相册分享到 $productName") }
    }

    fun beginShare():Boolean {
        if (busy || picking) return false
        picking = true
        return true
    }

    fun pickerExit(message:String?) {
        picking = false
        if (!message.isNullOrBlank()) tell(message)
    }

    fun onPicked(uri: Uri, replaceId:String?, copy:Boolean, done:(Long?) -> Unit) {
        task({
            val added = library.importUri(uri, copy, replaceId)
            added to library.list()
        }, { e ->
            if (e is NeedsCopyException && !copy) {
                done(e.sizeBytes)
            } else {
                pickerExit(when (e) {
                    is LibraryProblem -> e.description
                    is SecurityException -> "无权读取原件，请重新选择"
                    is IllegalArgumentException -> "无法导入此文件，请选择有效的照片或视频"
                    else -> "导入失败，请检查原件、格式和剩余空间"
                })
                done(null)
            }
        }) { (result, rows) ->
            val existed = items.any { it.id == result.id }
            if (replaceId != null) prefs.edit().remove("resume_" + replaceId).apply()
            val switching = preferStarter
            preferStarter = false
            applyRows(rows, switching)
            select(result.id)
            pickerExit(when {
                replaceId != null -> "已重新关联原件"
                existed -> "这段回忆已在相册中，已为你选中"
                result.spatialPhoto -> "已加入空间照片 · HEIC"
                result.layout == Layout.MULTIVIEW -> "已加入空间视频 · MV-HEVC"
                result.layout == Layout.UNKNOWN && !result.isPhoto -> "已加入视频 · 等待标记"
                else -> "已加入相册"
            })
            done(null)
        }
    }

    private fun update(new:MemoryItem) {
        val rows = archive.rows.map { if (it.id == new.id) new else it }
        publish(MemoryArchive.device(rows, archivePrefs.all, preferStarter))
        if (new.id == shelf.selected && new.id !in keys) {
            shelf = Shelf().normalized(items.map { it.id },new.id)
            tell("心情已变更，已返回全部回忆")
        }
        shelf = shelf.normalized(keys)
    }

    fun mood(id:String,value:String) {
        if (MemoryArchive.isAlias(id)) return
        task({ library.setMood(id,value) }) { update(it) }
    }

    fun layout(id:String,value:Layout) {
        if (MemoryArchive.isAlias(id)) return
        task({ library.setLayout(id,value) }) {
            update(it)
            if (panel == Panel.FORMAT) panel = Panel.DETAILS
            tell("已保存画面格式 · " + value.label)
        }
    }

    fun addExtra() {
        task({ library.addExtraPhoto(); library.list() }) {
            applyRows(it)
            select(AppleShowcase.id(AppleShowcase.extra))
            panel = Panel.DETAILS
            tell("已加入备用空间照片 IMG_5887")
        }
    }

    fun restore() {
        task({ library.restoreDemos(); library.list() }) {
            applyRows(it)
            filter(ALL)
            tell("内置样片已就绪")
        }
    }

    fun remove(id:String,deleteCopy:Boolean=false) {
        if (MemoryArchive.isAlias(id)) return
        if (playingId == id) eject()
        panel = Panel.DETAILS
        task({ library.remove(id,deleteCopy); library.list() }) {
            notes().remove(id)
            prefs.edit().remove("resume_" + id).apply()
            applyRows(it)
            tell("已从相册移除")
        }
    }

    fun play(id:String) {
        val item = item(id) ?: return
        if (item.missing) {
            select(id)
            panel = Panel.DETAILS
            tell("找不到原件，请重新关联")
            return
        }
        if (playingId == id) resumeSignal++ else {
            // Stage the poster and the decoder at once. A committed swap
            // uses the same flash as the first ball, never a full-bright frame.
            path.open(if (path.mounted) 0f else 1f)
        }
        playingId = id
        panel = Panel.CLOSED
    }

    fun eject() {
        // Full contact can empty the socket while the other ball is still
        // pinched. Do not close that ball's decoder, sound or pose follower.
        if (path.previewId != null && path.previewId != playingId) path.animateReveal(0f)
        else path.open()
        playingId = null
    }
}
