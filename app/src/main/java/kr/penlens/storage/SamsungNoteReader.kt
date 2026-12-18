package kr.penlens.storage

import kr.penlens.domain.Brush
import kr.penlens.domain.PageOrder
import kr.penlens.domain.Point
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

/** Samsung WDoc stroke fields adapted from NoteKonverter (MIT), see assets/licenses/NoteKonverter.txt. */
internal object SamsungNoteReader {
    data class Document(val pages: Int, val title: String)
    data class Record(val type: Int, val start: Int, val length: Int)
    data class Page(val width: Int, val height: Int, val strokes: List<Stroke>, val other: List<Record>)
    private const val MEMBER_LIMIT = 64 * 1024 * 1024

    fun read(zip: ZipFile, documentBody: (ByteArray, Int, Int, Int) -> Unit = { _, _, _, _ -> },
             onPage: (Int, ByteArray, Page) -> Unit): Document {
        fun member(name: String): ByteArray {
            val entry = zip.getEntry(name) ?: throw CodedIOException(ErrorCode.EDT_560, name)
            if (entry.size !in 1..MEMBER_LIMIT.toLong()) throw CodedIOException(ErrorCode.EDT_561)
            return zip.getInputStream(entry).use { it.readNBytes(entry.size.toInt()) }
        }
        try {
            val document = member("note.note")
            val meta = document.little()
            val names = penNames(meta)
            val order = member("pageIdInfo.dat").little()
            order.position(32)
            val count = order.u16()
            require(count in 1..PageOrder.MAX_PAGES)
            meta.position(4)
            meta.mask()
            meta.mask()
            meta.skip(4)
            meta.utf16()
            meta.skip(4 + 8 + 8 + 4 + 4 + 4 + 4 + 4)
            val titleLength = meta.int
            require(titleLength in 0..meta.remaining())
            val title = titleText(document, meta.position(), titleLength)
            meta.skip(titleLength)
            val bodyLength = meta.int
            require(bodyLength in 0..meta.remaining())
            documentBody(document, meta.position(), bodyLength, count)
            repeat(count) { slot ->
                val id = order.utf16()
                order.skip(32)
                val raw = member("$id.page")
                onPage(slot, raw, page(raw, names))
            }
            return Document(count, title)
        } catch (e: BufferUnderflowException) {
            throw CodedIOException(ErrorCode.EDT_562, cause = e)
        } catch (e: IllegalArgumentException) {
            throw CodedIOException(ErrorCode.EDT_563, cause = e)
        }
    }

    private fun page(raw: ByteArray, names: Map<Int, String>): Page {
        val input = raw.little()
        val layerStart = input.int
        input.skip(4)
        input.mask()
        input.mask()
        input.skip(4)
        val width = input.int
        val height = input.int
        require(width > 0 && height > 0)
        input.position(layerStart)
        val layers = input.u16()
        input.skip(2)
        val strokes = ArrayList<Stroke>()
        val other = ArrayList<Record>()
        var points = 0
        repeat(layers) {
            val layer = input.position()
            val header = input.int
            require(header >= 4)
            input.position(layer + header)
            var remaining = input.int
            require(remaining >= 0)
            while (remaining > 0) {
                val type = input.u8()
                remaining += input.u16() - 1
                val length = input.int
                require(length in 32..input.remaining())
                val start = input.position()
                val stroke = if (type == 1 || type == 15)
                    stroke(ByteBuffer.wrap(raw, start, length - 32).slice().order(ByteOrder.LITTLE_ENDIAN), width, height, names)
                else null
                if (stroke != null) {
                    points += stroke.points.size
                    require(points <= InkCodec.MAX_POINTS && strokes.size < InkCodec.MAX_STROKES)
                    strokes += stroke
                } else other += Record(type, start, length - 32)
                input.position(start + length)
            }
            input.skip(32)
        }
        return Page(width, height, strokes, other)
    }

    private fun stroke(s: ByteBuffer, width: Int, height: Int, names: Map<Int, String>): Stroke? {
        val frame = s.int
        require(frame in 4 until s.limit())
        s.position(frame)
        val frameSize = s.int
        require(frameSize in 10..(s.limit() - frame))
        s.limit(frame + frameSize)
        if (s.u16() != 1) return null
        val style = s.int
        val properties = s.mask()
        val fields = s.mask()
        val count = s.u16()
        if (count == 0 || properties and 8L != 0L) return null
        val compressed = properties and 1L != 0L
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        var x = s.double
        var y = s.double
        for (i in 0 until count) {
            if (i > 0) {
                x = if (compressed) x + s.delta() / 32.0 else s.double
                y = if (compressed) y + s.delta() / 32.0 else s.double
            }
            xs[i] = (x / width).toFloat()
            ys[i] = (y / height).toFloat()
            require(xs[i].isFinite() && ys[i].isFinite())
        }
        var pressure = s.float
        val points = List(count) { i ->
            if (i > 0) pressure = if (compressed) pressure + s.delta() / 4096f else s.float
            require(pressure.isFinite())
            Point(xs[i], ys[i], pressure.coerceIn(0f, 1f))
        }
        require(frame + style >= s.position())
        s.position(frame + style)
        fun has(bit: Int) = fields and (1L shl bit) != 0L
        val legacy = if (has(0)) s.int else -1
        if (has(1)) s.skip(4)
        val color = if (has(2)) s.int else 0xff000000.toInt()
        val penWidth = if (has(3)) s.float else 4f
        require(penWidth.isFinite() && penWidth >= 0f)
        var pen = legacy
        if (!has(5) && !has(6)) {
            if (has(4)) s.skip(1)
            if (has(7)) pen = s.int
        }
        val name = names[pen].orEmpty().substringAfterLast('.')
        val marker = "Highlighter" in name || "Marker" in name
        val brush = when {
            "Fountain" in name -> Brush.FOUNTAIN
            "Pencil" in name -> Brush.PENCIL
            "Brush" in name -> Brush.BRUSH
            "Oblique" in name || "Calligraphy" in name -> Brush.CALLIGRAPHY
            else -> Brush.BALLPOINT
        }
        return Stroke(if (marker) Tool.HIGHLIGHTER else Tool.PEN, color, penWidth / width, points, brush)
    }

    private fun titleText(data: ByteArray, start: Int, length: Int): String {
        val s = ByteBuffer.wrap(data, start, length).slice().order(ByteOrder.LITTLE_ENDIAN)
        while (s.remaining() >= 12) {
            val base = s.position()
            val size = s.int
            if (size !in 12..(length - base)) break
            val type = s.u16()
            val flex = s.int
            s.mask()
            val fields = s.mask()
            if (type == 7 && fields and 1L != 0L && flex in 0..(size - 8)) {
                s.position(base + flex + 4)
                val chars = s.int
                if (chars in 1..(base + size - s.position()) / 2)
                    return String(CharArray(minOf(chars, 160)) { s.char }).trim()
            }
            s.position(base + size)
        }
        return ""
    }

    private fun penNames(s: ByteBuffer): Map<Int, String> {
        val flexible = s.int
        s.mask()
        val fields = s.mask()
        fun has(n: Int) = fields and (1L shl n) != 0L
        if (!has(10) || has(4) || has(5) || has(8)) return emptyMap()
        s.position(flexible)
        if (has(0)) s.utf16()
        if (has(1)) { s.skip(8); s.utf16() }
        if (has(2)) { repeat(3) { s.utf16() }; s.skip(4) }
        if (has(3)) s.skip(16)
        if (has(6)) s.utf16()
        if (has(7)) s.skip(4)
        if (has(9)) s.skip(12)
        s.skip(4)
        return buildMap { repeat(s.u16()) { put(s.int, s.utf16()) } }
    }

    private fun ByteArray.little(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u8() = get().toInt() and 255
    private fun ByteBuffer.u16() = short.toInt() and 65535
    private fun ByteBuffer.skip(n: Int) { position(position() + n) }
    private fun ByteBuffer.mask(): Long {
        var flags = 0L
        repeat(u8()) { i -> val byte = u8(); if (i < 8) flags = flags or (byte.toLong() shl (8 * i)) }
        return flags
    }
    private fun ByteBuffer.utf16(): String {
        val length = u16()
        if (length == 65535) return ""
        require(length <= remaining() / 2)
        return String(CharArray(length) { char })
    }
    private fun ByteBuffer.delta(): Int {
        val d = u16()
        return if (d and 32768 == 0) d else -(d and 32767)
    }
}
