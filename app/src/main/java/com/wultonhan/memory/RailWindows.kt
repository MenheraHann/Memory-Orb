package com.wultonhan.memory

import kotlin.math.roundToInt
import kotlin.math.ceil
import kotlin.math.floor

/** An album ID identifies the file. A second render key is only an address on the colour side. */
internal data class RailSpot(
    val ball: StageBall, val lane: Int, val row: Float, val firstRow: Int,
    val slot: Int, val scale: Float = 1f, val slide: Float = 0f,
) {
    val key get() = if (lane == RailWindows.TIME) ball.id else colourKey(ball.id)
    fun point(swapped: Boolean): StagePoint {
        val p = if (lane == RailWindows.TIME)
            TimeRail.point(TimeRail.stop(slot, firstRow), firstRow % 2 != 0, swapped, slide)
            else GlassRailGeometry.column(lane, row, swapped)
        return if (scale == 1f) p else p.copy(scale = scale)
    }
    companion object {
        fun colourKey(id: String) = "\u0000color/" + id
    }
}

internal class RailWindows {
    companion object {
        // White groups unlabelled items. It is not a mark or a palette entry.
        const val WHITE = 8
        const val TIME = WHITE + 1
        const val PAGE_UP = TIME + 1
        const val PAGE_DOWN = PAGE_UP + 1
        const val ROWS = 5
        const val ACROSS = 6
        const val HEIGHT = 10
        fun socket(left: Boolean) = StagePoint(if (left) -212f else 212f, -315f, -535f)
    }
    // StageShelf publishes immutable snapshots. Taking or docking a ball
    // just hides up to two ranks on each side; never copy the whole album
    // to remove them. The two ranks are in original (unfiltered) coordinates.
    private class Feed {
        private val balls = ArrayList<StageBall>()
        private val ranks = HashMap<String,Int>()
        private var first = Int.MAX_VALUE
        private var second = Int.MAX_VALUE
        var size = 0
            private set

        private var written = 0
        private var reorder = false
        // A metadata refresh can replace a StageBall without moving any
        // ranks. Reuse the index unless identities or their order changed.
        fun write(ball: StageBall) {
            if (written == balls.size) {
                if (!reorder) ranks[ball.id] = written
                balls.add(ball)
            } else if (balls[written] !== ball) {
                if (balls[written].id != ball.id) reorder = true
                balls[written] = ball
            }
            written++
        }

        fun finish() {
            if (written < balls.size) {
                balls.subList(written,balls.size).clear()
                reorder = true
            }
            if (reorder) {
                ranks.clear()
                for (i in balls.indices) ranks[balls[i].id] = i
            }
            written = 0
            reorder = false
        }

        fun exclude(held: String?, seated: String?) {
            val a = held?.let(ranks::get) ?: Int.MAX_VALUE
            val b = seated?.takeUnless { it == held }?.let(ranks::get) ?: Int.MAX_VALUE
            first = minOf(a,b)
            second = maxOf(a,b)
            size = balls.size
            if (first < balls.size) size--
            if (second < balls.size) size--
        }

        operator fun get(index: Int): StageBall {
            var i = index
            if (i >= first) i++
            if (i >= second) i++
            return balls[i]
        }

        fun getOrNull(index: Int) = if (index in 0 until size) get(index) else null

        fun rank(id: String): Int {
            val raw = ranks[id] ?: return -1
            if (raw == first || raw == second) return -1
            return raw - (if (raw > second) 2 else if (raw > first) 1 else 0)
        }

        fun byId(id: String) = ranks[id]?.let(balls::get)

        // The playing ball is hidden from the rack, but it still anchors
        // navigation in the original order, even outside the visible window.
        fun neighbour(id: String, newer: Boolean): StageBall? {
            var i = ranks[id] ?: return null
            repeat(balls.size - 1) {
                i = if (newer) {
                    if (i == balls.lastIndex) 0 else i + 1
                } else if (i == 0) balls.lastIndex else i - 1
                val ball = balls[i]
                if (!ball.missing && i != first && i != second) return ball
            }
            return null
        }
    }

    // All positions are physical, counted from the bottom. AlbumStage
    // supplies the catalogue and the label history oldest first.
    private val pendingTag = arrayOfNulls<String>(WHITE)
    private val feeds = Array(TIME+1) { Feed() }
    private var pageSource: List<StageBall>? = null
    private var colourSource: List<StageBall>? = null
    fun item(id: String) = feeds[TIME].byId(id)
    private val anchors = arrayOfNulls<String>(TIME+1)
    private val scroll = FloatArray(TIME+1)
    private val coloursByLane = IntArray(WHITE) { MemoryTone.entries[it].argb }
    fun colourLane(ball: StageBall) =
        if (ball.argb == MemoryTone.CLEAR) WHITE else coloursByLane.indexOf(ball.argb)

    fun neighbour(id: String, horizontal: Boolean, newer: Boolean): StageBall? {
        val lane = if (horizontal) TIME else colourLane(item(id) ?: return null)
        return feeds.getOrNull(lane)?.neighbour(id, newer)
    }

    /** Only move the relevant window, and expose the whole ball at the nearer lip. */
    fun reveal(id: String, lane: Int): Boolean {
        val index = feeds.getOrNull(lane)?.rank(id) ?: return false
        if (index < 0) return false
        val row = if (lane == TIME) TimeRail.row(index) else index
        val height = if (lane == TIME) ROWS else HEIGHT
        return move(lane, scroll[lane].coerceIn((row + 1 - height).toFloat(), row.toFloat()))
    }
    val timelineSize get() = feeds[TIME].size
    fun count(lane: Int) = feeds[lane].size
    private var previousHand: String? = null
    private var previousSeat: String? = null
    private var returningHand: String? = null
    private var returningSeat: String? = null
    private fun returning(id: String) = id == returningHand || id == returningSeat
    fun rejoining(spot: RailSpot) = returning(spot.ball.id)
    private val trailing = arrayOfNulls<String>(TIME + 1)
    private val pinEnd = IntArray(TIME + 1)
    fun entersAbove(spot: RailSpot) = trailing[spot.lane] == spot.ball.id
    fun maximum(lane: Int) = maxOf(pinEnd[lane], normalLimit(lane))
    private fun rows() = if (timelineSize == 0) 0 else TimeRail.row(timelineSize-1) + 1
    private fun normalLimit(lane: Int): Int = if (lane == TIME)
        (rows() - ROWS).coerceAtLeast(0)
        else (feeds[lane].size - HEIGHT).coerceAtLeast(0)
    fun position(lane: Int) = scroll[lane]
    fun fraction(lane: Int) = scroll[lane] / maximum(lane).coerceAtLeast(1)
    fun move(lane: Int, to: Float): Boolean {
        if (!to.isFinite()) return false
        val next = to.coerceIn(0f, maximum(lane).toFloat())
        if (next == scroll[lane]) return false
        scroll[lane] = next
        return true
    }

    /** Contents are sorted before they reach this window. A delayed import must not
     * throw someone browsing an old column back to the start of that column. */
    fun bind(page: List<StageBall>, colours: List<StageBall>, held: String?, seated: String?) {
        returningHand = previousHand?.takeUnless { it == held || it == seated }
        returningSeat = previousSeat?.takeUnless { it == held || it == seated }
        previousHand = held
        previousSeat = seated
        for (lane in feeds.indices) {
            val at = scroll[lane].toInt()
            val after = if (lane == TIME) TimeRail.first(at + ROWS) else at + HEIGHT
            trailing[lane] = feeds[lane].getOrNull(after)?.id
            anchors[lane] = if (at == 0) null else feeds[lane].getOrNull(if (lane == TIME) TimeRail.first(at) else at)?.id
        }
        val populated = pageSource?.isNotEmpty() == true
        if (pageSource !== page) {
            // Without a mark there is no label timestamp. Reuse catalogue
            // order and the very same StageBall, including its media ID.
            for (b in page) {
                feeds[TIME].write(b)
                if (b.argb == MemoryTone.CLEAR) feeds[WHITE].write(b)
            }
            feeds[TIME].finish()
            feeds[WHITE].finish()
            pageSource = page
        }
        if (colourSource !== colours) {
            for (b in colours) {
                val lane = coloursByLane.indexOf(b.argb)
                if (lane >= 0) {
                    val feed = feeds[lane]
                    // A new label may arrive while its ball is still held.
                    // Delay just this colour copy until the hand releases.
                    if (populated && colourSource != null && feed.byId(b.id) == null)
                        pendingTag[lane] = b.id
                    feed.write(b)
                }
            }
            for (lane in 0 until WHITE) feeds[lane].finish()
            colourSource = colours
        }
        for (lane in feeds.indices) {
            feeds[lane].exclude(held,seated)
            val earlier = anchors[lane]
            val old = scroll[lane]
            val start = old.toInt()
            val base = if (lane == TIME) TimeRail.first(start) else start
            val shift = if (earlier == null) 0 else {
                val rank = feeds[lane].rank(earlier)
                // Small edits (a hand and a projector) compact the current
                // view. Only scroll the window for a whole row of arrivals.
                when {
                    rank < 0 || (rank == base+1 && returning(feeds[lane][base].id)) -> 0
                    lane != TIME -> rank - base
                    rank in (TimeRail.first(start-1)+1) until TimeRail.first(start+1) -> 0
                    else -> TimeRail.row(rank) - start
                }
            }
            // Removing a held/seated file can make the last visible row
            // incomplete. Pin the lower edge instead of shifting the entire
            // page under the hand. Never retain a completely empty page.
            val reserved = held != null || seated != null
            pinEnd[lane] = if (reserved && old > normalLimit(lane) &&
                base < feeds[lane].size) ceil(old).toInt() else 0
            move(lane, old+shift)
        }
    }

    fun openLatest() {
        for (lane in feeds.indices) move(lane,maximum(lane).toFloat())
    }

    /** Reserve a suffix in each affected lane. Count actual contact positions,
     * not a fixed number of columns per row. The window moves before any new
     * model is released. Older offscreen arrivals need no model or texture. */
    fun intake(ids: Set<String>): RailIntake? {
        var batch: RailIntake? = null
        for (lane in feeds.indices) {
            val feed = feeds[lane]
            var tag = pendingTag.getOrNull(lane)
            if (tag != null) {
                if (feed.byId(tag) == null || feed.rank(tag) >= 0) pendingTag[lane] = null
                else tag = null
            }
            if (feed.size == 0 || (ids.isEmpty() && tag == null)) continue
            val top = normalLimit(lane)
            val base = if (lane == TIME) TimeRail.first(top) else top
            var first = feed.size
            while (first > 0) {
                val id = feed[first-1].id
                if (id != tag && id !in ids) break
                first--
            }
            if (first == feed.size) continue
            // A short chain starts just beyond its own upper bend. Once
            // full, the mouth stays at the crest above the fifth row.
            val mouth = if (lane == TIME) {
                val row = TimeRail.row(feed.size-1)
                val crest = TimeRail.first(row+1)
                crest - base + if (row < top+ROWS-1) 1 else 0
            } else HEIGHT
            val plan = batch ?: RailIntake().also { batch = it }
            plan.add(lane,scroll[lane],top,base,first,mouth)
            for (index in maxOf(base,first) until feed.size) plan.covers.add(feed[index].id)
        }
        return batch
    }

    // Within a fractional row no ball changes its address, reflection or
    // horizontal angle. Crossing either lip changes membership, including at
    // exactly an integer position, and requires a full reconciliation.
    fun sameRows(lane: Int, before: Float): Boolean {
        val now = scroll[lane]
        val height = if (lane == TIME) ROWS else HEIGHT
        return floor(before) == floor(now) && ceil(before+height) == ceil(now+height)
    }

    private fun scale(row: Float, time: Boolean) =
        minOf(row+1f,(if (time) ROWS else HEIGHT)-row).coerceIn(.02f,1f)

    fun shifted(lane: Int, slot: Int, prior: StagePoint): StagePoint {
        val time = lane == TIME
        val p = scroll[lane]
        val base = p.toInt()
        val line = if (time) TimeRail.row(TimeRail.first(base) + slot) else base + slot
        val row = line - p
        val y = if (time) TimeRail.height(TimeRail.stop(slot,base), p-base)
            else GlassRailGeometry.BOTTOM + row*GlassRailGeometry.BALL_STEP
        return prior.copy(y=y,scale=scale(row,time))
    }

    /** Page by physical rows, including the nearer half of each bend.
     * Half-open ranges keep a bead at the crest on just one page. */
    fun visible(lane: Int, emit: (RailSpot) -> Unit) {
        val p = scroll[lane]
        val time = lane == TIME
        val base = floor(p).toInt()
        val limit = ceil(p + if (time) ROWS else HEIGHT).toInt()
        val feed = feeds[lane]
        val first = if (time) TimeRail.first(base) else base
        val end = minOf(if (time) TimeRail.first(limit) else limit, feed.size)
        for (index in first until end) {
            val row = (if (time) TimeRail.row(index) else index) - p
            emit(RailSpot(feed[index],lane,row,base,index - first,scale(row,time),p-base))
        }
    }
    /** Adjacent IDs only. Don't ask for the entire album while seeking. */
    fun neighbours(lane: Int): Set<String> {
        val feed = feeds[lane]
        if (maximum(lane) <= 0) return emptySet()
        val time = lane == TIME
        val offset = scroll[lane]
        val low = offset.toInt()
        val high = ceil(offset + if (time) ROWS else HEIGHT).toInt()
        val depth = if (time) 1 else 3
        fun first(row: Int) = if (time) TimeRail.first(row) else row
        return buildSet {
            for (i in first((low-depth).coerceAtLeast(0)) until first(low))
                feed.getOrNull(i)?.let { add(it.id) }
            for (i in first(high) until first(high+depth))
                feed.getOrNull(i)?.let { add(it.id) }
        }
    }

    fun slide(lane: Int) = scroll[lane] - scroll[lane].toInt()
    fun pageTarget(up: Boolean, start: Float = position(TIME)) = (start.roundToInt().toFloat() + if (up) ROWS else -ROWS)
        .coerceIn(0f,maximum(TIME).toFloat())

    fun describe(lane: Int, row: Float = position(lane)): String {
        val start = row.roundToInt().coerceIn(0,maximum(lane))
        val name = when (lane) {
            TIME -> "时间"
            WHITE -> "未标色"
            else -> MemoryTone.entries[lane].title
        }
        val total = if (lane == TIME) rows() else count(lane)
        val end = minOf(total, start + if (lane == TIME) ROWS else HEIGHT)
        return if (total == 0) "$name · 暂无回忆" else
            "$name　${start+1} – $end / $total" + if (lane == TIME) " 行" else " 颗"
    }
}
