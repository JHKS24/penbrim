package kr.penlens.render

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Inflater
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class PdfIncremental(private val bytes: ByteArray) {

    sealed class Obj
    object Null : Obj()
    data class Bool(val v: Boolean) : Obj()
    data class Num(val v: Double, val int: Boolean) : Obj()
    data class Name(val v: String) : Obj()
    class Str(val v: ByteArray, val hex: Boolean) : Obj()
    data class Arr(val items: List<Obj>) : Obj()
    data class Dict(val map: LinkedHashMap<String, Obj>) : Obj() {
        operator fun get(key: String) = map[key]
    }
    data class Ref(val num: Int, val gen: Int) : Obj()
    class Stream(val dict: Dict, val raw: ByteArray) : Obj()

    data class Geometry(val left: Double, val bottom: Double, val right: Double, val top: Double, val rotate: Int) {
        val width get() = right - left
        val height get() = top - bottom
        val aspect get() = if (rotate % 180 == 0) width / height else height / width
    }

    class Overlay(val content: ByteArray, val resources: List<Resource>)
    class Resource(val kind: String, val name: String, val body: ByteArray, val mask: ByteArray? = null)

    companion object {
        const val MASK_REF = "@MASK@"
        val BLANK = Geometry(0.0, 0.0, 595.0, 842.0, 0)

        fun displayMatrix(g: Geometry, unitWidth: Double): String {
            val shown = if (g.rotate % 180 == 0) g.width else g.height
            val s = shown / unitWidth
            val m = when (g.rotate) {
                90 -> doubleArrayOf(0.0, 1.0, 1.0, 0.0, g.left, g.bottom)
                180 -> doubleArrayOf(-1.0, 0.0, 0.0, 1.0, g.right, g.bottom)
                270 -> doubleArrayOf(0.0, -1.0, -1.0, 0.0, g.right, g.top)
                else -> doubleArrayOf(1.0, 0.0, 0.0, -1.0, g.left, g.top)
            }
            return listOf(m[0] * s, m[1] * s, m[2] * s, m[3] * s, m[4], m[5]).joinToString(" ") { num(it) } + " cm"
        }

        fun num(v: Double): String {
            if (!v.isFinite()) return "0"
            val scaled = Math.round(v * 10_000)
            if (scaled == 0L) return "0"
            val neg = scaled < 0
            val a = if (neg) -scaled else scaled
            val whole = a / 10_000
            var frac = a % 10_000
            val sb = StringBuilder()
            if (neg) sb.append('-')
            sb.append(whole)
            if (frac != 0L) {
                var digits = 4
                while (frac % 10 == 0L) { frac /= 10; digits-- }
                sb.append('.')
                val f = frac.toString()
                repeat(digits - f.length) { sb.append('0') }
                sb.append(f)
            }
            return sb.toString()
        }

        fun deflate(data: ByteArray): ByteArray {
            val d = java.util.zip.Deflater(6)
            d.setInput(data); d.finish()
            val out = ByteArrayOutputStream(data.size / 3 + 64)
            val buf = ByteArray(16 * 1024)
            while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
            d.end()
            return out.toByteArray()
        }
    }

    private class Entry(val type: Int, val a: Long, val b: Int)

    private val xref = HashMap<Int, Entry>()
    private val pageTree: Ref
    private val trailer: Dict
    private val lastXref: Long
    private val lastWasStream: Boolean
    private val cache = HashMap<Int, Obj>()
    private val objectStreams = HashMap<Int, Pair<IntArray, IntArray>>()
    private val objectStreamData = HashMap<Int, ByteArray>()

    val pages: List<Pair<Ref, Geometry>>
    private val pageDicts = HashMap<Ref, Dict>()
    private val inheritedResources = HashMap<Ref, Obj?>()
    private val inherited = HashMap<Ref, Inherited>()

    class Inherited(val media: Arr?, val crop: Arr?, val rotate: Int?, val resources: Obj?)

    internal fun page(ref: Ref): Pair<Dict, Inherited>? = pageDicts[ref]?.let { it to inherited.getValue(ref) }

    init {
        val tail = String(bytes, (bytes.size - 2048).coerceAtLeast(0), bytes.size.coerceAtMost(2048), Charsets.ISO_8859_1)
        val at = tail.lastIndexOf("startxref")
        if (at < 0) throw CodedIOException(ErrorCode.EDT_510)
        val p = Parser(bytes, (bytes.size - tail.length + at + 9))
        lastXref = (p.next() as? Num)?.v?.toLong() ?: throw CodedIOException(ErrorCode.EDT_511)
        var first: Dict? = null
        var stream = false
        var offset: Long? = lastXref
        val seen = HashSet<Long>()
        while (offset != null && seen.add(offset)) {
            if (offset !in 0 until bytes.size) throw CodedIOException(ErrorCode.EDT_512)
            val section = readSection(offset.toInt())
            if (first == null) { first = section.first; stream = section.second }
            offset = (section.first["Prev"] as? Num)?.v?.toLong()
        }
        trailer = first ?: throw CodedIOException(ErrorCode.EDT_513)
        lastWasStream = stream
        if (trailer["Encrypt"] != null) throw Encrypted()
        val root = resolve(trailer["Root"]) as? Dict ?: throw CodedIOException(ErrorCode.EDT_514)
        pageTree = root["Pages"] as? Ref ?: throw CodedIOException(ErrorCode.EDT_515)
        val list = ArrayList<Pair<Ref, Geometry>>()
        walk(pageTree, null, null, 0, null, HashSet(), list)
        if (list.isEmpty()) throw CodedIOException(ErrorCode.EDT_516)
        pages = list
    }

    class Encrypted : CodedIOException(ErrorCode.EDT_011)

    private fun readSection(at: Int): Pair<Dict, Boolean> {
        val p = Parser(bytes, at)
        p.skipSpace()
        if (p.peekKeyword("xref")) {
            p.pos += 4
            while (true) {
                p.skipSpace()
                if (p.peekKeyword("trailer")) { p.pos += 7; break }
                val start = (p.next() as? Num)?.v?.toInt() ?: throw CodedIOException(ErrorCode.EDT_517)
                val count = (p.next() as? Num)?.v?.toInt() ?: throw CodedIOException(ErrorCode.EDT_517)
                for (i in 0 until count) {
                    val off = (p.next() as? Num)?.v?.toLong() ?: throw CodedIOException(ErrorCode.EDT_517)
                    val gen = (p.next() as? Num)?.v?.toInt() ?: 0
                    val kind = p.word()
                    val num = start + i
                    if (num !in xref) xref[num] = if (kind == "n") Entry(1, off, gen) else Entry(0, 0, gen)
                }
            }
            val dict = p.next() as? Dict ?: throw CodedIOException(ErrorCode.EDT_518)
            (dict["XRefStm"] as? Num)?.v?.toInt()?.let { side -> runCatching { readSection(side) } }
            return dict to false
        }
        val obj = p.indirect() ?: throw CodedIOException(ErrorCode.EDT_519)
        val s = obj.second as? Stream ?: throw CodedIOException(ErrorCode.EDT_519)
        val w = (s.dict["W"] as? Arr)?.items?.map { (it as Num).v.toInt() } ?: throw CodedIOException(ErrorCode.EDT_519)
        val size = (s.dict["Size"] as? Num)?.v?.toInt() ?: 0
        val index = (s.dict["Index"] as? Arr)?.items?.map { (it as Num).v.toInt() } ?: listOf(0, size)
        val data = decode(s)
        val row = w.sum()
        var r = 0
        for (k in index.indices step 2) {
            for (i in 0 until index[k + 1]) {
                if ((r + 1) * row > data.size) break
                fun field(f: Int, default: Long): Long {
                    if (w[f] == 0) return default
                    var v = 0L
                    val start = r * row + w.take(f).sum()
                    for (j in 0 until w[f]) v = (v shl 8) or (data[start + j].toLong() and 0xFF)
                    return v
                }
                val num = index[k] + i
                if (num !in xref) xref[num] = Entry(field(0, 1).toInt(), field(1, 0), field(2, 0).toInt())
                r++
            }
        }
        return s.dict to true
    }

    fun resolve(o: Obj?): Obj? = if (o is Ref) load(o.num) else o

    private fun load(num: Int): Obj? {
        cache[num]?.let { return it }
        val e = xref[num] ?: return null
        val obj = when (e.type) {
            1 -> Parser(bytes, e.a.toInt()).indirect()?.second
            2 -> fromObjectStream(e.a.toInt(), e.b)
            else -> null
        } ?: return null
        cache[num] = obj
        return obj
    }

    private fun fromObjectStream(stream: Int, index: Int): Obj? {
        val data = objectStreamData.getOrPut(stream) {
            val s = load(stream) as? Stream ?: return null
            decode(s).also { d ->
                val n = (s.dict["N"] as Num).v.toInt(); val first = (s.dict["First"] as Num).v.toInt()
                val p = Parser(d, 0)
                val nums = IntArray(n); val offs = IntArray(n)
                for (i in 0 until n) { nums[i] = (p.next() as Num).v.toInt(); offs[i] = first + (p.next() as Num).v.toInt() }
                objectStreams[stream] = nums to offs
            }
        }
        val (_, offs) = objectStreams[stream] ?: return null
        if (index !in offs.indices) return null
        return Parser(data, offs[index]).next()
    }

    private fun decode(s: Stream): ByteArray {
        val filters = when (val f = resolve(s.dict["Filter"])) {
            is Name -> listOf(f.v)
            is Arr -> f.items.map { (resolve(it) as Name).v }
            else -> emptyList()
        }
        var data = s.raw
        for (f in filters) {
            if (f != "FlateDecode") throw CodedIOException(ErrorCode.EDT_520, f)
            val inf = Inflater()
            inf.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3)
            val buf = ByteArray(16384)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
            }
            inf.end()
            data = out.toByteArray()
        }
        val parms = resolve(s.dict["DecodeParms"]).let { if (it is Arr) resolve(it.items.firstOrNull()) else it } as? Dict
        val predictor = (parms?.get("Predictor") as? Num)?.v?.toInt() ?: 1
        if (predictor >= 10) data = unpredict(data, (parms?.get("Columns") as? Num)?.v?.toInt() ?: 1)
        return data
    }

    private fun unpredict(data: ByteArray, columns: Int): ByteArray {
        val rowLen = columns + 1
        val rows = data.size / rowLen
        val out = ByteArray(rows * columns)
        val prev = ByteArray(columns)
        for (r in 0 until rows) {
            val type = data[r * rowLen].toInt()
            for (c in 0 until columns) {
                val x = data[r * rowLen + 1 + c].toInt() and 0xFF
                val left = if (c > 0) out[r * columns + c - 1].toInt() and 0xFF else 0
                val up = prev[c].toInt() and 0xFF
                val upLeft = if (c > 0) prev[c - 1].toInt() and 0xFF else 0
                val v = when (type) {
                    1 -> x + left
                    2 -> x + up
                    3 -> x + (left + up) / 2
                    4 -> { val p = left + up - upLeft; val pa = Math.abs(p - left); val pb = Math.abs(p - up); val pc = Math.abs(p - upLeft)
                        x + if (pa <= pb && pa <= pc) left else if (pb <= pc) up else upLeft }
                    else -> x
                }
                out[r * columns + c] = v.toByte()
            }
            System.arraycopy(out, r * columns, prev, 0, columns)
        }
        return out
    }

    private fun walk(node: Obj?, media: Arr?, crop: Arr?, rotate: Int, resources: Obj?, seen: HashSet<Int>,
                     out: MutableList<Pair<Ref, Geometry>>) {
        val ref = node as? Ref ?: return
        if (!seen.add(ref.num) || out.size > 20_000) return
        val dict = load(ref.num) as? Dict ?: return
        val m = resolve(dict["MediaBox"]) as? Arr ?: media
        val c = resolve(dict["CropBox"]) as? Arr ?: crop
        val r = (resolve(dict["Rotate"]) as? Num)?.v?.toInt() ?: rotate
        val res = dict["Resources"] ?: resources
        val type = (dict["Type"] as? Name)?.v
        val kids = resolve(dict["Kids"]) as? Arr
        if (type == "Pages" || (type == null && kids != null)) {
            kids?.items?.forEach { walk(it, m, c, r, res, seen, out) }
            return
        }
        fun box(a: Arr?) = a?.items?.mapNotNull { (resolve(it) as? Num)?.v }?.takeIf { it.size == 4 }
        val mb = box(m) ?: listOf(0.0, 0.0, 612.0, 792.0)
        val cb = box(c)?.let { listOf(maxOf(minOf(it[0], it[2]), minOf(mb[0], mb[2])), maxOf(minOf(it[1], it[3]), minOf(mb[1], mb[3])),
            minOf(maxOf(it[0], it[2]), maxOf(mb[0], mb[2])), minOf(maxOf(it[1], it[3]), maxOf(mb[1], mb[3]))) }
            ?: listOf(minOf(mb[0], mb[2]), minOf(mb[1], mb[3]), maxOf(mb[0], mb[2]), maxOf(mb[1], mb[3]))
        val geometry = Geometry(cb[0], cb[1], cb[2], cb[3], ((r % 360) + 360) % 360 / 90 * 90)
        pageDicts[ref] = dict
        inheritedResources[ref] = if (dict["Resources"] == null) resources else null
        inherited[ref] = Inherited(if (dict["MediaBox"] == null) media else null, if (dict["CropBox"] == null) crop else null,
            if (dict["Rotate"] == null && rotate != 0) rotate else null, if (dict["Resources"] == null) resources else null)
        out += ref to geometry
    }

    fun write(out: OutputStream, overlays: Map<Int, Overlay>, displayOrder: List<Int> = pages.indices.toList(),
              sources: Map<Int, Int> = emptyMap()) {
        val rebuildTree = displayOrder.size != pages.size || displayOrder.withIndex().any { (index, slot) ->
            index != slot || (sources[slot] ?: slot) != slot
        }
        out.write(bytes)
        if (overlays.isEmpty() && !rebuildTree) return
        var size = (trailer["Size"] as? Num)?.v?.toInt() ?: (xref.keys.maxOrNull() ?: 0) + 1
        var offset = bytes.size.toLong()
        val written = java.util.TreeMap<Int, Pair<Long, Int>>()
        fun emit(num: Int, gen: Int, body: ByteArray) {
            val head = "\n$num $gen obj\n".toByteArray(Charsets.ISO_8859_1)
            val tail = "\nendobj\n".toByteArray(Charsets.ISO_8859_1)
            written[num] = (offset + 1) to gen
            out.write(head); out.write(body); out.write(tail)
            offset += head.size + body.size + tail.size
        }
        fun stream(content: ByteArray): ByteArray =
            "<< /Length ${content.size} >>\nstream\n".toByteArray(Charsets.ISO_8859_1) + content + "\nendstream".toByteArray(Charsets.ISO_8859_1)
        fun packed(content: ByteArray): ByteArray {
            val z = deflate(content)
            return "<< /Length ${z.size} /Filter /FlateDecode >>\nstream\n".toByteArray(Charsets.ISO_8859_1) + z + "\nendstream".toByteArray(Charsets.ISO_8859_1)
        }

        val originalSlots = displayOrder.filterTo(HashSet()) { it in pages.indices && (sources[it] ?: it) == it }
        val usedOriginals = HashSet<Int>()
        val kids = ArrayList<Obj>()
        for (slot in displayOrder) {
            val overlay = overlays[slot]
            if (!rebuildTree && overlay == null) continue
            val source = sources[slot] ?: slot
            val sourceRef = if (source == -1) null else pages[source].first
            val ref = if (sourceRef != null && (source == slot || source !in originalSlots && usedOriginals.add(source))) sourceRef else Ref(size++, 0)
            val next = if (sourceRef == null) linkedMapOf<String, Obj>("Type" to Name("Page"),
                "MediaBox" to Arr(listOf(0.0, 0.0, BLANK.width, BLANK.height).map { Num(it, true) }), "Resources" to Dict(linkedMapOf()))
            else LinkedHashMap(pageDicts.getValue(sourceRef).map)
            if (rebuildTree) {
                if (sourceRef != null) {
                    val from = inherited.getValue(sourceRef)
                    from.media?.let { next["MediaBox"] = it }
                    from.crop?.let { next["CropBox"] = it }
                    from.rotate?.let { next["Rotate"] = Num(it.toDouble(), true) }
                    from.resources?.let { next["Resources"] = it }
                }
                next["Parent"] = pageTree
                kids += ref
            }
            if (overlay != null) {
                val before = size++; emit(before, 0, stream("q\n".toByteArray()))
                val after = size++; emit(after, 0, packed("Q\nq\n".toByteArray() + overlay.content + "\nQ\n".toByteArray()))
                val added = HashMap<String, LinkedHashMap<String, Obj>>()
                for (r in overlay.resources) {
                    var body = r.body
                    if (r.mask != null) {
                        val mask = size++
                        emit(mask, 0, r.mask)
                        body = replace(body, MASK_REF.toByteArray(Charsets.ISO_8859_1), "$mask 0 R".toByteArray(Charsets.ISO_8859_1))
                    }
                    val num = size++
                    emit(num, 0, body)
                    added.getOrPut(r.kind) { LinkedHashMap() }[r.name] = Ref(num, 0)
                }
                val contents = ArrayList<Obj>()
                contents += Ref(before, 0)
                when (val c = next["Contents"]) {
                    is Ref -> if (resolve(c) is Arr) contents += (resolve(c) as Arr).items else contents += c
                    is Arr -> contents += c.items
                    else -> {}
                }
                contents += Ref(after, 0)
                next["Contents"] = Arr(contents)
                if (added.isNotEmpty()) {
                    val base = (resolve(next["Resources"] ?: inheritedResources[sourceRef]) as? Dict)?.map ?: LinkedHashMap()
                    val res = LinkedHashMap(base)
                    for ((kind, entries) in added) {
                        val existing = (resolve(res[kind]) as? Dict)?.map ?: LinkedHashMap()
                        res[kind] = Dict(LinkedHashMap(existing).apply { putAll(entries) })
                    }
                    next["Resources"] = Dict(res)
                }
            }
            emit(ref.num, ref.gen, serialize(Dict(next)))
        }
        if (rebuildTree) {
            val tree = Dict(linkedMapOf("Type" to Name("Pages"), "Kids" to Arr(kids), "Count" to Num(kids.size.toDouble(), true)))
            emit(pageTree.num, pageTree.gen, serialize(tree))
        }

        val xrefAt = offset + 1
        if (lastWasStream) {
            val self = size++
            written[self] = xrefAt to 0
            val rows = ByteArrayOutputStream()
            val index = ArrayList<Int>()
            var runStart = -1; var prev = -2
            for ((num, at) in written) {
                if (num != prev + 1) { if (runStart >= 0) { index += runStart; index += prev - runStart + 1 }; runStart = num }
                prev = num
                rows.write(1)
                for (s in 3 downTo 0) rows.write(((at.first shr (8 * s)) and 0xFF).toInt())
                rows.write((at.second shr 8) and 0xFF); rows.write(at.second and 0xFF)
            }
            index += runStart; index += prev - runStart + 1
            val data = rows.toByteArray()
            val dict = StringBuilder("<< /Type /XRef /Size $size /W [1 4 2] /Index [${index.joinToString(" ")}] /Prev $lastXref")
            for (k in listOf("Root", "Info", "ID")) trailer[k]?.let { dict.append(" /$k ").append(String(serialize(it), Charsets.ISO_8859_1)) }
            dict.append(" /Length ${data.size} >>\nstream\n")
            val head = "\n$self 0 obj\n".toByteArray(Charsets.ISO_8859_1)
            out.write(head); out.write(dict.toString().toByteArray(Charsets.ISO_8859_1)); out.write(data)
            out.write("\nendstream\nendobj\nstartxref\n$xrefAt\n%%EOF\n".toByteArray(Charsets.ISO_8859_1))
        } else {
            val sb = StringBuilder("\nxref\n0 1\n0000000000 65535 f\r\n")
            var runStart = -1; var prev = -2
            val runs = ArrayList<Pair<Int, MutableList<String>>>()
            for ((num, at) in written) {
                if (num != prev + 1) runs += num to mutableListOf()
                runs.last().second += String.format("%010d %05d n\r\n", at.first, at.second)
                prev = num; if (runStart < 0) runStart = num
            }
            for ((start, lines) in runs) { sb.append("$start ${lines.size}\n"); lines.forEach { sb.append(it) } }
            sb.append("trailer\n<< /Size $size /Prev $lastXref")
            for (k in listOf("Root", "Info", "ID")) trailer[k]?.let { sb.append(" /$k ").append(String(serialize(it), Charsets.ISO_8859_1)) }
            sb.append(" >>\nstartxref\n$xrefAt\n%%EOF\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        }
    }

    private fun replace(body: ByteArray, what: ByteArray, with: ByteArray): ByteArray {
        outer@ for (i in 0..body.size - what.size) {
            for (j in what.indices) if (body[i + j] != what[j]) continue@outer
            return body.copyOfRange(0, i) + with + body.copyOfRange(i + what.size, body.size)
        }
        return body
    }

    internal fun serialize(o: Obj): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun put(o: Obj) {
            when (o) {
                is Null -> w("null")
                is Bool -> w(if (o.v) "true" else "false")
                is Num -> w(if (o.int) o.v.toLong().toString() else java.math.BigDecimal(o.v).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString())
                is Name -> { w("/"); o.v.forEach { ch -> if (ch.code in 33..126 && ch !in "()<>[]{}/%#") w(ch.toString()) else w(String.format("#%02X", ch.code and 0xFF)) } }
                is Str -> { w("<"); o.v.forEach { b -> w(String.format("%02X", b.toInt() and 0xFF)) }; w(">") }
                is Arr -> { w("["); o.items.forEachIndexed { i, x -> if (i > 0) w(" "); put(x) }; w("]") }
                is Dict -> { w("<<"); o.map.forEach { (k, v) -> put(Name(k)); w(" "); put(v); w(" ") }; w(">>") }
                is Ref -> w("${o.num} ${o.gen} R")
                is Stream -> throw CodedIOException(ErrorCode.EDT_521)
            }
        }
        put(o)
        return out.toByteArray()
    }

    private inner class Parser(val b: ByteArray, var pos: Int) {
        fun isSpace(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32
        fun isDelim(c: Int) = c == '('.code || c == ')'.code || c == '<'.code || c == '>'.code || c == '['.code ||
            c == ']'.code || c == '{'.code || c == '}'.code || c == '/'.code || c == '%'.code

        fun skipSpace() {
            while (pos < b.size) {
                val c = b[pos].toInt() and 0xFF
                if (isSpace(c)) pos++
                else if (c == '%'.code) { while (pos < b.size && b[pos].toInt() != 10 && b[pos].toInt() != 13) pos++ }
                else break
            }
        }

        fun peekKeyword(k: String): Boolean {
            if (pos + k.length > b.size) return false
            for (i in k.indices) if (b[pos + i].toInt() != k[i].code) return false
            return true
        }

        fun word(): String {
            skipSpace()
            val start = pos
            while (pos < b.size) { val c = b[pos].toInt() and 0xFF; if (isSpace(c) || isDelim(c)) break; pos++ }
            return String(b, start, pos - start, Charsets.ISO_8859_1)
        }

        fun indirect(): Pair<Int, Obj>? {
            val num = (next() as? Num)?.v?.toInt() ?: return null
            next()
            skipSpace()
            if (!peekKeyword("obj")) return null
            pos += 3
            val o = next()
            skipSpace()
            if (o is Dict && peekKeyword("stream")) {
                pos += 6
                if (pos < b.size && b[pos].toInt() == 13) pos++
                if (pos < b.size && b[pos].toInt() == 10) pos++
                val declared = (resolveLength(o["Length"]))
                val start = pos
                val end = if (declared != null && start + declared <= b.size && endstreamAt(start + declared)) start + declared
                    else findEndstream(start)
                pos = end
                return num to Stream(o, b.copyOfRange(start, end))
            }
            return num to o
        }

        private fun resolveLength(o: Obj?): Int? = when (o) {
            is Num -> o.v.toInt()
            is Ref -> (this@PdfIncremental.load(o.num) as? Num)?.v?.toInt()
            else -> null
        }

        private fun endstreamAt(at: Int): Boolean {
            var p = at
            while (p < b.size && isSpace(b[p].toInt() and 0xFF)) p++
            return String(b, p, minOf(9, b.size - p), Charsets.ISO_8859_1) == "endstream"
        }

        private fun findEndstream(start: Int): Int {
            val key = "endstream".toByteArray()
            var i = start
            while (i <= b.size - key.size) {
                var hit = true
                for (j in key.indices) if (b[i + j] != key[j]) { hit = false; break }
                if (hit) {
                    var end = i
                    if (end > start && b[end - 1].toInt() == 10) end--
                    if (end > start && b[end - 1].toInt() == 13) end--
                    return end
                }
                i++
            }
            throw CodedIOException(ErrorCode.EDT_522)
        }

        fun next(): Obj {
            skipSpace()
            if (pos >= b.size) throw CodedIOException(ErrorCode.EDT_523)
            val c = b[pos].toInt() and 0xFF
            when {
                c == '/'.code -> {
                    pos++
                    val sb = StringBuilder()
                    while (pos < b.size) {
                        val d = b[pos].toInt() and 0xFF
                        if (isSpace(d) || isDelim(d)) break
                        if (d == '#'.code && pos + 2 < b.size) {
                            sb.append(String(b, pos + 1, 2, Charsets.ISO_8859_1).toInt(16).toChar()); pos += 3
                        } else { sb.append(d.toChar()); pos++ }
                    }
                    return Name(sb.toString())
                }
                c == '['.code -> {
                    pos++
                    val items = ArrayList<Obj>()
                    while (true) {
                        skipSpace()
                        if (pos >= b.size) throw CodedIOException(ErrorCode.EDT_524)
                        if (b[pos].toInt() == ']'.code) { pos++; break }
                        items += next()
                        fold(items)
                    }
                    return Arr(items)
                }
                c == '<'.code && pos + 1 < b.size && b[pos + 1].toInt() == '<'.code -> {
                    pos += 2
                    val map = LinkedHashMap<String, Obj>()
                    while (true) {
                        skipSpace()
                        if (pos + 1 < b.size && b[pos].toInt() == '>'.code && b[pos + 1].toInt() == '>'.code) { pos += 2; break }
                        val key = next() as? Name ?: throw CodedIOException(ErrorCode.EDT_525)
                        val first = next()
                        val value = if (first is Num && first.int) {
                            val save = pos
                            val g = runCatching { next() }.getOrNull()
                            if (g is Num && g.int) { skipSpace(); if (peekKeyword("R")) { pos++; Ref(first.v.toInt(), g.v.toInt()) } else { pos = save; first } }
                            else { pos = save; first }
                        } else first
                        map[key.v] = value
                    }
                    return Dict(map)
                }
                c == '<'.code -> {
                    pos++
                    val sb = StringBuilder()
                    while (pos < b.size && b[pos].toInt() != '>'.code) { val d = b[pos].toInt().toChar(); if (d.isLetterOrDigit()) sb.append(d); pos++ }
                    pos++
                    if (sb.length % 2 == 1) sb.append('0')
                    return Str(ByteArray(sb.length / 2) { sb.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, true)
                }
                c == '('.code -> {
                    pos++
                    val out = ByteArrayOutputStream()
                    var depth = 1
                    while (pos < b.size) {
                        val d = b[pos].toInt() and 0xFF
                        if (d == '\\'.code && pos + 1 < b.size) {
                            val e = b[pos + 1].toInt() and 0xFF
                            pos += 2
                            when (e) {
                                'n'.code -> out.write(10); 'r'.code -> out.write(13); 't'.code -> out.write(9)
                                'b'.code -> out.write(8); 'f'.code -> out.write(12)
                                13 -> { if (pos < b.size && b[pos].toInt() == 10) pos++ }
                                10 -> {}
                                in '0'.code..'7'.code -> {
                                    var v = e - '0'.code; var k = 0
                                    while (k < 2 && pos < b.size && (b[pos].toInt() and 0xFF) in '0'.code..'7'.code) { v = v * 8 + (b[pos].toInt() - '0'.code); pos++; k++ }
                                    out.write(v and 0xFF)
                                }
                                else -> out.write(e)
                            }
                            continue
                        }
                        if (d == '('.code) depth++
                        if (d == ')'.code) { depth--; if (depth == 0) { pos++; break } }
                        out.write(d); pos++
                    }
                    return Str(out.toByteArray(), false)
                }
                else -> {
                    val w = word()
                    if (w.isEmpty()) { pos++; return Null }
                    return when (w) {
                        "true" -> Bool(true); "false" -> Bool(false); "null" -> Null
                        "R" -> Name("\u0000R")
                        else -> w.toDoubleOrNull()?.let { Num(it, !w.contains('.')) } ?: Name("\u0000$w")
                    }
                }
            }
        }

        private fun fold(items: ArrayList<Obj>) {
            val n = items.size
            if (n >= 3 && items[n - 1] == Name("\u0000R")) {
                val num = items[n - 3] as? Num; val gen = items[n - 2] as? Num
                if (num != null && gen != null && num.int && gen.int) {
                    items.removeAt(n - 1); items.removeAt(n - 2); items[n - 3] = Ref(num.v.toInt(), gen.v.toInt())
                }
            }
        }
    }
}
