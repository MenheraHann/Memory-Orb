package com.wultonhan.memory

internal data class CabinetSlot(val column: Int, val row: Int) {
    val valid get() = column in MemoryTone.entries.indices && row in 0..2
}

internal data class MemoryMark(val tone: MemoryTone, val slot: CabinetSlot?)

/** An immutable album view. A mark can exist without a free space in its colour column. */
internal class MemoryArchive private constructor(
    val rows: List<MemoryItem>,
    val items: List<MemoryItem>,
    private val marks: Map<String, MemoryMark>,
    // Shared by selection, the two track windows and colour-only edits.
    val rank: Map<String,Int> = index(items)
) {
    private val occupied = marks.values.mapNotNullTo(hashSetOf()) { it.slot }
    // Legacy cabinet views are not needed in the rail scene.
    val waiting by lazy { items.filter { marks[it.id]?.slot == null } }
    val stored by lazy {
        items.filter { marks[it.id]?.slot != null }.sortedBy {
            val slot = checkNotNull(marks[it.id]?.slot)
            slot.column * 3 + slot.row
        }
    }

    fun item(id: String) = rank[id]?.let { items[it] }
    fun mark(id: String) = marks[id]

    fun label(id: String, tone: MemoryTone?): MemoryArchive? {
        if (id !in rank) return null
        if (tone == null) return change(id, null)
        val old = marks[id]
        // A second press on an already stored colour respects a manual placement.
        if (old?.tone == tone && old.slot != null) return this
        val slot = listOf(1, 0, 2).map { CabinetSlot(tone.ordinal, it) }
            .firstOrNull { it == old?.slot || it !in occupied }
        return change(id, MemoryMark(tone, slot))
    }

    fun place(id: String, slot: CabinetSlot): MemoryArchive? {
        if (id !in rank || !slot.valid) return null
        val old = marks[id]
        if (old?.slot == slot) return this
        if (slot in occupied) return null
        return change(id, MemoryMark(old?.tone ?: MemoryTone.entries[slot.column], slot))
    }

    private fun change(id: String, value: MemoryMark?): MemoryArchive {
        if (marks[id] == value) return this
        val next = if (value == null) marks - id else marks + (id to value)
        return MemoryArchive(rows, items, next, rank)
    }

    // A blank entry distinguishes a manually cleared sample from a first launch.
    fun encoded(): Map<String, String> = buildMap {
        for ((id, mark) in marks) {
            val slot = mark.slot
            put(id, if (slot == null) mark.tone.name else "${mark.tone.name}:${slot.column}:${slot.row}")
        }
        for (id in seeds.keys + examples.keys) if (id in rank && id !in marks) put(id, "")
    }

    companion object {
        fun index(rows: List<MemoryItem>): Map<String,Int> {
            val result = HashMap<String,Int>(rows.size * 4 / 3 + 1)
            rows.forEachIndexed { i,item -> result[item.id] = i }
            return result
        }

        private const val MOVIE = "IMG_5888.mov"
        private val originalId = AppleShowcase.id(MOVIE)
        private val aliases = (1..10).map { "$originalId-demo-$it" }
        private val seeds = MemoryTone.entries.associate { tone ->
            aliases[tone.ordinal] to MemoryMark(tone, CabinetSlot(tone.ordinal, 1))
        }

        // Only bundled example media can seed a demo. Never duplicate an import or write
        // sample files to the library. Stable IDs keep manual tags across updates.
        private val examples = (0 until 45).associate { i ->
            val source = AppleShowcase.all[(i * 7 + 4) % AppleShowcase.all.size]
            "rail-example-$i" to AppleShowcase.id(source)
        }
        private val demoTones = examples.keys.withIndex().associate { (i, id) ->
            val index = when {
                i % 4 == 0 -> 0
                i % 5 == 1 -> -1
                else -> 1 + ((i * 5) % 7)
            }
            id to MemoryTone.entries.getOrNull(index)?.let { MemoryMark(it, null) }
        }

        fun isAlias(id: String) = id in aliases || id in examples

        // MediaLibrary keys its disk thumbnail by id, even if two items share a coverPath.
        fun posterSource(item: MemoryItem) =
            if (isAlias(item.id)) item.copy(id = examples[item.id] ?: originalId) else item

        /** The live app never makes aliases or infers tags from sample IDs.
         * Keep the legacy synthetic catalogue isolated for the codec tests. */
        fun device(rows: List<MemoryItem>, saved: Map<String, *>, showStarter: Boolean = false): MemoryArchive {
            val personal = rows.filterNot { it.builtin || isAlias(it.id) }.distinctBy { it.id }
            val samples = rows.filter { it.starter && !it.missing }.distinctBy { it.id }
            val visible = when {
                samples.isNotEmpty() && (personal.isEmpty() || showStarter) -> samples
                personal.isNotEmpty() -> personal
                else -> rows.filter { it.builtin && it.isPhoto && !it.missing && it.id == "apple-5884" }.take(1)
            }
            // Keep hidden marks in the persisted snapshot during a source switch.
            val all = if (samples.isEmpty()) visible else personal + samples
            val labels = buildMap {
                for (file in all) {
                    val label = decode(saved[file.id] as? String) ?: continue
                    put(file.id, label)
                }
            }
            return MemoryArchive(all,visible,labels)
        }

        fun restore(rows: List<MemoryItem>, saved: Map<String, *>, railDemo: Boolean = false): MemoryArchive {
            val movie = rows.firstOrNull {
                it.id == originalId && it.builtin && !it.isPhoto && !it.missing &&
                    it.source == AppleShowcase.source(MOVIE)
            }
            val items = if (movie == null) rows else {
                val existing = rows.mapTo(hashSetOf()) { it.id }
                val older = aliases.filterNot { it in existing }.map { movie.copy(id = it) }
                if (!railDemo) rows + older else buildList {
                    addAll(rows)
                    val originals = rows.filter { it.builtin && !it.missing }.associateBy { it.id }
                    val fixtures = examples.mapNotNull { (id, source) ->
                        originals[source]?.takeUnless { id in existing }?.copy(id = id)
                    }
                    for (i in 0 until maxOf(older.size, (fixtures.size + 4) / 5)) {
                        older.getOrNull(i)?.let { add(it) }
                        addAll(fixtures.drop(5 * i).take(5))
                    }
                }
            }
            val used = hashSetOf<CabinetSlot>()
            val marks = buildMap {
                // Real library rows have priority over fixtures. A damaged or duplicate
                // position must never overwrite another ball or erase a valid colour.
                for (item in items) {
                    val id = item.id
                    val mark = (if (id in saved) decode(saved[id] as? String) else seeds[id] ?: demoTones[id]) ?: continue
                    put(id, if (mark.slot == null || used.add(mark.slot)) mark else mark.copy(slot = null))
                }
            }
            return MemoryArchive(rows, items, marks)
        }

        private fun decode(raw: String?): MemoryMark? {
            if (raw.isNullOrEmpty() || raw.length > 64) return null
            val fields = raw.split(':')
            val tone = MemoryTone.entries.firstOrNull { it.name == fields[0] } ?: return null
            val slot = if (fields.size == 3) CabinetSlot(
                fields[1].toIntOrNull() ?: -1, fields[2].toIntOrNull() ?: -1
            ).takeIf { it.valid } else null
            return MemoryMark(tone, slot)
        }
    }
}
