package com.wultonhan.memory

import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer

/** The signal to send the player. Recognition never implies confirmed binocular playback. */
enum class Layout(val label: String) {
    MONO("平面"), SBS("左右并排"), TOP_BOTTOM("上下排列"), MULTIVIEW("多视图"), UNKNOWN("待确认")
}

/**
 * Reads bounded slices of ISO BMFF/QuickTime metadata, skipping mdat even when moov is at
 * the end. A leftover camera baseline (blin), a square frame, or a .mov extension alone
 * cannot establish that there are two views.
 */
internal object MediaProbe {
    data class Signal(val layout: Layout = Layout.UNKNOWN, val codec: String = "")

    private val horizontal = Regex("""(?:^|[\s._-])(?:f?sbs|hsbs|side[-_ ]?by[-_ ]?side|左右(?:并排)?)(?:$|[\s._-])""", RegexOption.IGNORE_CASE)
    private val vertical = Regex("""(?:^|[\s._-])(?:tab|h?ou|top[-_ ]?(?:and[-_ ]?)?bottom|上下(?:排列)?)(?:$|[\s._-])""", RegexOption.IGNORE_CASE)

    fun suggest(signal: Signal, name: String, width: Int, height: Int): Layout = when {
        signal.layout != Layout.UNKNOWN -> signal.layout
        horizontal.containsMatchIn(name) -> Layout.SBS
        vertical.containsMatchIn(name) -> Layout.TOP_BOTTOM
        width <= 0 || height <= 0 || width > 2.5 * height || height > 2.5 * width -> Layout.UNKNOWN
        signal.codec == "HEVC" || signal.codec.isEmpty() -> Layout.UNKNOWN
        else -> Layout.MONO
    }

    fun inspect(length: Long, readAt: (Long, Int) -> ByteArray): Signal = try {
        Boxes(readAt).video(length)
    } catch (_: IOException) {
        Signal()
    }

    private class Boxes(val readAt: (Long, Int) -> ByteArray) {
        data class Box(val name: String, val start: Long, val end: Long)
        private var remaining = 1024

        private fun data(pos: Long, count: Int): ByteBuffer {
            val bytes = readAt(pos, count)
            if (bytes.size != count) throw EOFException()
            return ByteBuffer.wrap(bytes)
        }

        private fun children(parent: Box, skip: Int = 0): List<Box> {
            val result = ArrayList<Box>()
            if (parent.end - parent.start < skip) return result
            var p = parent.start + skip
            while (parent.end - p >= 8 && remaining-- > 0) {
                val header = data(p, 8)
                val size32 = header.int.toLong() and 0xffffffffL
                val name = String(header.array(), 4, 4, Charsets.ISO_8859_1)
                val headerSize = if (size32 == 1L) 16 else 8
                if (parent.end - p < headerSize) break
                val size = when (size32) {
                    0L -> parent.end - p
                    1L -> data(p + 8, 8).long
                    else -> size32
                }
                if (size < headerSize || size > parent.end - p) break
                result.add(Box(name, p + headerSize, p + size))
                p += size
            }
            return result
        }

        private fun child(box: Box, name: String) = children(box).firstOrNull { it.name == name }

        fun video(length: Long): Signal {
            if (length < 8) return Signal()
            val moov = child(Box("root", 0, length), "moov") ?: return Signal()
            for (track in children(moov).filter { it.name == "trak" }) {
                val mdia = child(track, "mdia") ?: continue
                val minf = child(mdia, "minf") ?: continue
                val stbl = child(minf, "stbl") ?: continue
                val stsd = child(stbl, "stsd") ?: continue
                for (sample in children(stsd, 8)) {
                    val codec = when (sample.name) {
                        "hvc1", "hev1" -> "HEVC"
                        "avc1", "avc3" -> "H.264"
                        "vp09" -> "VP9"
                        "av01" -> "AV1"
                        "mp4v" -> "MPEG-4"
                        else -> continue
                    }
                    // VisualSampleEntry has 78 bytes of fixed fields after its box header.
                    val atoms = children(sample, 78)
                    val st3d = atoms.find { it.name == "st3d" }
                    val eyes = atoms.find { it.name == "vexu" }?.let { child(it, "eyes") }
                    val views = eyes?.let { child(it, "stri") }?.let(::flag)
                    val hvcc = atoms.find { it.name == "hvcC" }
                    val lhv = atoms.find { it.name == "lhvC" }
                    if (codec == "HEVC" && hvcc != null && hvcc.end - hvcc.start >= 23 &&
                        ((lhv != null && lhv.end - lhv.start > 6 && views == 3) ||
                            (views == 3 && hasMultipleLayers(hvcc)))
                    ) return Signal(Layout.MULTIVIEW, "MV-HEVC")
                    val layout = when (st3d?.let(::flag)) {
                        0 -> Layout.MONO
                        1 -> Layout.TOP_BOTTOM
                        2 -> Layout.SBS
                        else -> Layout.UNKNOWN
                    }
                    return Signal(layout, codec)
                }
            }
            return Signal()
        }

        private fun flag(box: Box): Int? {
            if (box.end - box.start < 5) return null
            val input = data(box.start, 5)
            if (input.int != 0) return null
            return input.get().toInt() and 255
        }

        // Some HEVC writers keep parameter sets in hvcC alone. Check vps_max_layers_minus1
        // together with the stereo-view flag to avoid mistaking a single-layer HEVC for MV.
        private fun hasMultipleLayers(box: Box): Boolean {
            val bytes = data(box.start, minOf(box.end - box.start, 65536L).toInt())
            bytes.position(22)
            val arrays = bytes.get().toInt() and 255
            repeat(arrays) {
                if (bytes.remaining() < 3) return false
                val type = bytes.get().toInt() and 63
                val count = bytes.short.toInt() and 65535
                repeat(count) {
                    if (bytes.remaining() < 2) return false
                    val size = bytes.short.toInt() and 65535
                    if (bytes.remaining() < size) return false
                    if (type == 32 && size >= 4 && ((bytes.getShort(bytes.position() + 2).toInt() ushr 4) and 63) > 0) return true
                    bytes.position(bytes.position() + size)
                }
            }
            return false
        }
    }
}
