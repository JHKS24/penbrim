package kr.penlens.storage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object SamsungObjectData {
    class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width get() = right - left
        val height get() = bottom - top
        fun usable() = left.isFinite() && top.isFinite() && width.isFinite() && height.isFinite() && width > 0 && height > 0
    }

    data class Placement(val media: Int, val index: Int, val box: Box)
    data class Background(val color: Int?, val pdf: List<Placement>, val other: Boolean)
    data class Record(val type: Int, val start: Int, val length: Int)
    data class Content(val text: String, val sections: List<Pair<Int, Int>>, val children: List<Record>)
    data class ObjectData(val box: Box, val angle: Float, val page: Int?, val media: Int?,
                          val content: Content?, val imageTransform: Boolean, val crop: Box?, val pivot: Pair<Float, Float>?)

    private class Reader(val bytes: ByteArray, start: Int, length: Int) {
        val end = start + length
        val buffer: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(start)
            limit(end)
        }
        val pos get() = buffer.position()
        fun byte() = buffer.get().toInt() and 255
        fun short() = buffer.short.toInt() and 65535
        fun int() = buffer.int
        fun float() = buffer.float
        fun double() = buffer.double.toFloat()
        fun skip(size: Int) { if (size !in 0..buffer.remaining()) invalid(); buffer.position(pos + size) }
        fun part(size: Int): Reader {
            val start = pos
            skip(size)
            return Reader(bytes, start, size)
        }
        fun flags(): Int {
            val size = byte()
            if (size > 4) invalid()
            var result = 0
            repeat(size) { result = result or (byte() shl (8 * it)) }
            return result
        }
        fun text(chars: Int = short()): String {
            if (chars !in 0..buffer.remaining() / 2) invalid()
            val start = pos
            skip(chars * 2)
            return String(bytes, start, chars * 2, Charsets.UTF_16LE)
        }
        fun box() = Box(double(), double(), double(), double())
    }

    private fun invalid(): Nothing = throw CodedIOException(ErrorCode.EDT_564)
    private fun Int.has(bit: Int) = (this ushr bit) and 1 != 0

    fun media(bytes: ByteArray): Map<Int, String> {
        val r = Reader(bytes, 0, bytes.size)
        val modern = bytes.takeLast(4).toByteArray().contentEquals("EOFX".toByteArray())
        if (modern) r.skip(4)
        return buildMap {
            repeat(r.short()) {
                val entry = if (modern) r.part(r.int()) else r
                val id = entry.int()
                put(id, entry.text())
                if (!modern) entry.skip(64 + 2 + 8)
            }
        }
    }

    fun background(bytes: ByteArray): Background {
        val header = Reader(bytes, 0, bytes.size)
        val size = header.int()
        val r = Reader(bytes, 4, size - 4)
        val flex = r.int()
        r.flags()
        val flags = r.flags()
        r.skip(20)
        r.text()
        r.skip(8)
        val version = r.int()
        r.skip(flex - r.pos)
        if (flags.has(0)) r.skip(32)
        if (flags.has(1)) repeat(r.short()) { r.text() }
        val template = if (flags.has(2)) r.text() else ""
        val image = if (flags.has(3)) r.int() else -1
        if (flags.has(4)) r.skip(4)
        val color = if (flags.has(5)) r.int() else null
        if (flags.has(6)) r.skip(4)
        if (flags.has(7)) r.skip(4)
        val pdf = if (flags.has(8)) List(r.short()) {
            val media = r.int()
            val pageIndex = r.int()
            val box = if (version < 2034) r.box()
                else Box(r.int().toFloat(), r.int().toFloat(), r.int().toFloat(), r.int().toFloat())
            Placement(media, pageIndex, box)
        } else emptyList()
        val paper = if (flags.has(9)) r.int() else 0
        return Background(color, pdf, image >= 0 || template.isNotBlank() || paper !in listOf(0, 16))
    }

    fun read(data: ByteArray, start: Int, length: Int): ObjectData? {
        val objects = Reader(data, start, length)
        var box: Box? = null
        var angle = 0f
        var page: Int? = null
        var version = 0
        var media: Int? = null
        var content: Content? = null
        var imageTransform = false
        var crop: Box? = null
        var pivot: Pair<Float, Float>? = null
        while (objects.pos < objects.end) {
            val offset = objects.pos
            val f = objects.part(objects.int() - 4)
            val type = f.short()
            val flex = f.int()
            val props = f.flags()
            val fields = f.flags()
            if (type == 0) {
                version = f.int()
                f.skip(f.short() + 8)
                box = f.box()
            }
            if (flex == 0) continue
            f.skip(offset + flex - f.pos)
            when (type) {
                0 -> {
                    if (fields.has(0)) angle = f.float()
                    if ((fields.has(18) || fields.has(20)) && (1 until 20).all { !fields.has(it) || it in ownerPrefix || it == 18 }) {
                        for ((bit, size) in ownerPrefix) if (fields.has(bit)) f.skip(size)
                        if (fields.has(18)) pivot = f.double() to f.double()
                        if (fields.has(20)) page = f.int()
                    }
                }
                7 -> {
                    imageTransform = props and 3 != 0
                    if (fields.has(0)) content = text(f.part(f.int()), version)
                    if (fields.has(1)) f.skip(1)
                    for (bit in 2..4) if (fields.has(bit)) f.skip(4)
                    if (fields.has(5)) {
                        val fill = f.part(f.int())
                        if (fill.byte() == 2) {
                            val mode = fill.byte()
                            media = fill.int()
                            val settings = List(9) { fill.float() }
                            val rotatable = fill.byte()
                            val ninePatch = List(4) { fill.int() }
                            imageTransform = imageTransform || mode != 0 || settings.take(6).any { it != 0f } ||
                                settings[6] != 100f || settings[7] != 100f || settings[8] != 0f || rotatable != 0 ||
                                (ninePatch[2] > ninePatch[0] && ninePatch[3] > ninePatch[1])
                        }
                    }
                }
                3 -> {
                    if (fields.has(1)) crop = Box(f.int().toFloat(), f.int().toFloat(), f.int().toFloat(), f.int().toFloat())
                    if (fields and ((1 shl 1) or (1 shl 17)).inv() != 0) imageTransform = true
                }
            }
        }
        return box?.let { ObjectData(it, angle, page, media, content, imageTransform, crop, pivot) }
    }

    private val ownerPrefix = mapOf(7 to 8, 8 to 8, 13 to 8, 14 to 8, 15 to 1, 16 to 20, 17 to 4)

    private fun text(r: Reader, version: Int): Content {
        val value = r.text(r.int())
        repeat(2) {
            val count = r.int()
            if (count !in 0..(r.end - r.pos) / 2) invalid()
            repeat(count) { r.skip(r.short()) }
        }
        r.skip(17)
        val sections = List(r.short()) { r.int() to r.int() }
        val children = mutableListOf<Record>()
        if (version >= 2035 && r.end - r.pos >= 8) {
            val flags = r.int()
            r.skip(4)
            if (flags.has(0)) {
                val count = r.int()
                if (count !in 0..(r.end - r.pos) / 12) invalid()
                repeat(count) {
                    val entry = r.part(r.int())
                    val size = entry.int()
                    val type = entry.int()
                    children += Record(type, entry.pos, size)
                    entry.skip(size)
                }
            }
        }
        return Content(value, sections, children)
    }
}
