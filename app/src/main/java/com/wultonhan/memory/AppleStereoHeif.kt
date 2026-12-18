package com.wultonhan.memory

import java.nio.ByteBuffer
import java.util.UUID

/**
 * A HEIF stereo pair. Keep [source] unchanged while using this object. Each decoder input
 * is a private copy with only the primary item ID changed. This keeps absolute offsets,
 * grid tiles, colour profiles and each eye's own orientation intact. The copies still
 * contain all original items and metadata and are intended for decoding, not export.
 */
internal class AppleStereoHeif private constructor(
    private val source: ByteArray,
    private val primaryOffset: Int,
    private val primarySize: Int,
    val leftId: Int,
    val rightId: Int,
    val width: Int,
    val height: Int,
    val disparityAdjustment: Int
) {
    fun left(): ByteArray = select(leftId)
    fun right(): ByteArray = select(rightId)

    private fun select(id: Int): ByteArray = source.copyOf().also {
        val output = ByteBuffer.wrap(it)
        if (primarySize == 2) output.putShort(primaryOffset, id.toShort())
        else output.putInt(primaryOffset, id)
    }

    companion object {
        const val MAX_BYTES = 64 * 1024 * 1024
        private val disparityUuid = UUID.fromString("de225085-36cb-4365-8743-2f8705e7c78a")

        /** Metadata detection only. The platform decoder still verifies the compressed image. */
        fun parse(bytes: ByteArray): AppleStereoHeif? {
            if (bytes.size !in 8..MAX_BYTES) return null
            return try {
                Parser(bytes).pair()
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private class Parser(private val bytes: ByteArray) {
        private val input = ByteBuffer.wrap(bytes)
        private var boxBudget = 8192

        private inner class Box(val name: String, val start: Int, val size: Int) {
            fun uint(offset: Int, count: Int = 4): Int {
                require(offset in 0..size - count)
                val at = start + offset
                return when (count) {
                    1 -> input.get(at).toInt() and 0xff
                    2 -> input.getShort(at).toInt() and 0xffff
                    else -> input.getInt(at).also { require(it >= 0) }
                }
            }

            fun type(offset: Int): String {
                require(offset in 0..size - 4)
                return String(bytes, start + offset, 4, Charsets.ISO_8859_1)
            }

            fun children(skip: Int = 0): List<Box> = buildList {
                var pos = skip
                while (pos < this@Box.size) {
                    require(--boxBudget >= 0)
                    val length = uint(pos)
                    val name = type(pos + 4)
                    val remaining = this@Box.size - pos
                    val header = if (length == 1) 16 else 8
                    val total = when (length) {
                        0 -> remaining
                        1 -> {
                            require(uint(pos + 8) == 0)
                            uint(pos + 12)
                        }
                        else -> length
                    }
                    require(total in header..remaining)
                    add(Box(name, start + pos + header, total - header))
                    pos += total
                }
                require(pos == this@Box.size)
            }

            // pitm, iref and ipma use 16-bit item IDs in version 0, 32-bit in version 1.
            fun idSize(): Int = when (uint(0, 1)) {
                0 -> 2
                1 -> 4
                else -> throw IllegalArgumentException()
            }
        }

        private fun List<Box>.one(name: String) = requireNotNull(singleOrNull { it.name == name })

        fun pair(): AppleStereoHeif? {
            val root = Box("", 0, bytes.size).children()
            if (root.none { it.name == "ftyp" && it.size >= 8 }) return null
            val meta = root.one("meta").children(4)
            if (root.none { it.name == "mdat" && it.size > 0 } &&
                meta.none { it.name == "idat" && it.size > 0 }
            ) return null
            val groups = meta.singleOrNull { it.name == "grpl" } ?: return null
            val pair = groups.children().singleOrNull { it.name == "ster" } ?: return null
            // The entity order in 'ster' is left then right, independent of pitm or item order.
            require(pair.size == 20 && pair.uint(0) == 0 && pair.uint(8) == 2)
            val left = pair.uint(12)
            val right = pair.uint(16)
            require(left > 0 && right > 0 && left != right)
            val primary = meta.one("pitm")
            val idSize = primary.idSize()
            require(primary.size == 4 + idSize && (idSize == 4 || maxOf(left, right) <= 65535))

            val ids = setOf(left, right)
            checkItems(meta, ids)
            val properties = readProperties(meta.one("iprp"), ids)
            val (w, h) = dimensions(properties.getValue(left))
            require(dimensions(properties.getValue(right)) == (w to h))
            // Apple's GroupImageDisparityAdjustment is a signed, big-endian value.
            // Read only properties associated with these eyes, never arbitrary byte matches.
            val adjustment = properties.values.flatten().mapNotNull {
                if (it.name == "uuid" && it.size == 20 &&
                    input.getLong(it.start) == disparityUuid.mostSignificantBits &&
                    input.getLong(it.start + 8) == disparityUuid.leastSignificantBits
                ) input.getInt(it.start + 16) else null
            }.distinct().singleOrNull() ?: 0
            return AppleStereoHeif(bytes, primary.start + 4, idSize, left, right, w, h, adjustment)
        }

        private fun checkItems(meta: List<Box>, ids: Set<Int>) {
            val info = meta.one("iinf")
            val countSize = if (info.uint(0, 1) == 0) 2 else 4
            val items = info.children(4 + countSize)
            require(items.size == info.uint(4, countSize))
            val seen = mutableSetOf<Int>()
            for (item in items) {
                if (item.name != "infe") continue
                val idSize = when (item.uint(0, 1)) {
                    2 -> 2
                    3 -> 4
                    else -> continue
                }
                val id = item.uint(4, idSize)
                if (id in ids) {
                    require(seen.add(id))
                    require(item.uint(4 + idSize, 2) == 0) // no protected image items
                    val type = item.type(6 + idSize)
                    require(type == "grid" || type == "hvc1")
                }
            }
            require(seen == ids)
            for (refs in meta.filter { it.name == "iref" }) {
                for (ref in refs.children(4)) {
                    if (ref.name == "thmb" || ref.name == "auxl") {
                        require(ref.uint(0, refs.idSize()) !in ids)
                    }
                }
            }
        }

        private fun readProperties(iprp: Box, ids: Set<Int>): Map<Int, List<Box>> {
            val properties = iprp.children()
            val table = properties.one("ipco").children()
            val associations = ids.associateWith { mutableListOf<Box>() }
            var remaining = 8192
            for (map in properties.filter { it.name == "ipma" }) {
                val itemSize = map.idSize()
                val indexSize = 1 + (map.uint(3, 1) and 1)
                val mask = if (indexSize == 1) 0x7f else 0x7fff
                var pos = 8
                val count = map.uint(4)
                require(count <= remaining)
                remaining -= count
                repeat(count) {
                    val target = associations[map.uint(pos, itemSize)]
                    pos += itemSize
                    val n = map.uint(pos++, 1)
                    if (target != null) {
                        require(target.size + n <= 255)
                        repeat(n) { i ->
                            val index = map.uint(pos + i * indexSize, indexSize) and mask
                            if (index > 0) target.add(requireNotNull(table.getOrNull(index - 1)))
                        }
                    }
                    pos += n * indexSize
                }
                require(pos == map.size)
            }
            return associations
        }

        private fun dimensions(props: List<Box>): Pair<Int, Int> {
            require(props.none { it.name == "auxC" })
            val extent = props.one("ispe")
            require(extent.size == 12 && extent.uint(0) == 0)
            val w = extent.uint(4)
            val h = extent.uint(8)
            require(w in 1..16384 && h in 1..16384 && w * h <= 64 * 1024 * 1024)
            val rotation = if (props.none { it.name == "irot" }) 0 else props.one("irot").uint(0, 1)
            require(rotation in 0..3)
            return if (rotation and 1 == 0) w to h else h to w
        }
    }
}
