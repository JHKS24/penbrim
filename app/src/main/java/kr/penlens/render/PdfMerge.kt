package kr.penlens.render

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class PdfMerge(private val out: OutputStream) {
    private var offset = 0L
    private val offsets = ArrayList<Long>()
    private val kids = ArrayList<Int>()

    init {
        write("%PDF-1.7\n%âãÏÓ\n".toByteArray(Charsets.ISO_8859_1))
        offsets += -1L; offsets += -1L
    }

    val pages get() = kids.size

    fun addPdf(bytes: ByteArray, pruneHiddenPages: Boolean = false): Int {
        val src = PdfIncremental(bytes)
        val part = Part()
        try { return copyPages(src, part, pruneHiddenPages) } catch (e: Throwable) { part.abandon(); throw e }
    }

    private fun copyPages(src: PdfIncremental, part: Part, pruneHiddenPages: Boolean): Int {
        val pageNums = HashMap<Int, Int>()
        for ((ref, _) in src.pages) pageNums[ref.num] = part.allocate()
        val mapped = HashMap<Int, Int>()
        val queue = ArrayDeque<Int>()
        fun ref(num: Int): Int = pageNums[num] ?: mapped.getOrPut(num) { queue.addLast(num); part.allocate() }
        fun copy(o: PdfIncremental.Obj?): PdfIncremental.Obj = when (o) {
            null -> PdfIncremental.Null
            is PdfIncremental.Ref -> {
                val target = if (pruneHiddenPages && o.num !in pageNums) src.resolve(o) as? PdfIncremental.Dict else null
                if ((target?.map?.get("Type") as? PdfIncremental.Name)?.v == "Page") PdfIncremental.Null
                else PdfIncremental.Ref(ref(o.num), 0)
            }
            is PdfIncremental.Arr -> PdfIncremental.Arr(o.items.map { copy(it) })
            is PdfIncremental.Dict -> PdfIncremental.Dict(LinkedHashMap<String, PdfIncremental.Obj>().also { m -> o.map.forEach { (k, v) -> m[k] = copy(v) } })
            else -> o
        }
        for ((ref, _) in src.pages) {
            val (dict, inherit) = src.page(ref) ?: throw CodedIOException(ErrorCode.EDT_526)
            val map = LinkedHashMap<String, PdfIncremental.Obj>()
            for ((k, v) in dict.map) if (k != "Parent") map[k] = copy(v)
            inherit.media?.let { map["MediaBox"] = copy(it) }
            inherit.crop?.let { map["CropBox"] = copy(it) }
            inherit.rotate?.let { map["Rotate"] = PdfIncremental.Num(it.toDouble(), true) }
            inherit.resources?.let { map["Resources"] = copy(it) }
            if (map["MediaBox"] == null) map["MediaBox"] = box(612.0, 792.0)
            map["Parent"] = PdfIncremental.Ref(2, 0)
            part.emit(pageNums.getValue(ref.num), src.serialize(PdfIncremental.Dict(map)))
        }
        while (queue.isNotEmpty()) {
            val num = queue.removeFirst()
            when (val o = runCatching { src.resolve(PdfIncremental.Ref(num, 0)) }.getOrNull()) {
                is PdfIncremental.Stream -> {
                    val d = LinkedHashMap<String, PdfIncremental.Obj>()
                    for ((k, v) in o.dict.map) if (k != "Length") d[k] = copy(v)
                    d["Length"] = PdfIncremental.Num(o.raw.size.toDouble(), true)
                    part.emit(mapped.getValue(num), src.serialize(PdfIncremental.Dict(d)) + STREAM + o.raw + ENDSTREAM)
                }
                else -> part.emit(mapped.getValue(num), src.serialize(copy(o)))
            }
        }
        part.commit()
        kids += src.pages.map { pageNums.getValue(it.first.num) }
        return src.pages.size
    }

    fun addJpeg(jpeg: ByteArray, width: Int, height: Int) {
        require(width > 0 && height > 0)
        val part = Part()
        try { jpegPage(part, jpeg, width, height) } catch (e: Throwable) { part.abandon(); throw e }
    }

    private fun jpegPage(part: Part, jpeg: ByteArray, width: Int, height: Int) {
        val long = 842.0
        val w = long * width / maxOf(width, height); val h = long * height / maxOf(width, height)
        val image = part.allocate(); val content = part.allocate(); val page = part.allocate()
        part.emit(image, ("<< /Type /XObject /Subtype /Image /Width $width /Height $height /ColorSpace /DeviceRGB " +
            "/BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>").latin1() + STREAM + jpeg + ENDSTREAM)
        val draw = "q ${PdfIncremental.num(w)} 0 0 ${PdfIncremental.num(h)} 0 0 cm /Im0 Do Q".latin1()
        part.emit(content, "<< /Length ${draw.size} >>".latin1() + STREAM + draw + ENDSTREAM)
        part.emit(page, ("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${PdfIncremental.num(w)} ${PdfIncremental.num(h)}] " +
            "/Resources << /XObject << /Im0 $image 0 R >> >> /Contents $content 0 R >>").latin1())
        part.commit()
        kids += page
    }

    fun finish(): Int {
        if (kids.isEmpty()) throw CodedIOException(ErrorCode.EDT_527)
        object1(2, "<< /Type /Pages /Kids [${kids.joinToString(" ") { "$it 0 R" }}] /Count ${kids.size} >>")
        object1(1, "<< /Type /Catalog /Pages 2 0 R >>")
        val xrefAt = offset
        val sb = StringBuilder("xref\n0 ${offsets.size + 1}\n0000000000 65535 f\r\n")
        for (at in offsets) sb.append(String.format("%010d 00000 n\r\n", at))
        sb.append("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xrefAt\n%%EOF\n")
        write(sb.toString().latin1())
        out.flush()
        return kids.size
    }

    private fun object1(num: Int, body: String) {
        offsets[num - 1] = offset
        write("$num 0 obj\n$body\nendobj\n".latin1())
    }

    private inner class Part {
        private val start = offsets.size
        private val buffer = ByteArrayOutputStream()
        private val at = HashMap<Int, Long>()

        fun allocate(): Int { offsets += -1L; return offsets.size }

        fun emit(num: Int, body: ByteArray) {
            at[num] = buffer.size().toLong()
            buffer.write("$num 0 obj\n".latin1()); buffer.write(body); buffer.write("\nendobj\n".latin1())
        }

        fun abandon() { while (offsets.size > start) offsets.removeAt(offsets.lastIndex) }

        fun commit() {
            for (num in start + 1..offsets.size) offsets[num - 1] = offset + (at[num] ?: throw CodedIOException(ErrorCode.EDT_528, num))
            buffer.writeTo(out); offset += buffer.size()
        }
    }

    private fun write(b: ByteArray) { out.write(b); offset += b.size }

    private fun box(w: Double, h: Double) = PdfIncremental.Arr(listOf(0.0, 0.0, w, h).map { PdfIncremental.Num(it, true) })

    private companion object {
        val STREAM = "\nstream\n".latin1()
        val ENDSTREAM = "\nendstream".latin1()
        fun String.latin1() = toByteArray(Charsets.ISO_8859_1)
    }
}
