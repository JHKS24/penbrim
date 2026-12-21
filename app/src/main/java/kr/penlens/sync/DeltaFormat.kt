package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal typealias DeltaClock = Map<String, Long>

internal object DeltaFormat {
    const val FORMAT = "penlens-format-v2.json"
    const val GC = "penlens-gc-v2.json"
    const val CATALOG = "penlens-catalog-v1.json"
    const val DELETIONS = "penlens-deletions-v1.json"
    const val MAX_COUNTER = 9_007_199_254_740_991L
    const val MAX_FILE = 1L shl 30
    const val MAX_NOTE = 2L shl 30
    const val MAX_MANIFEST = 8L shl 20
    const val MAX_ROW = 4096L
    const val MAX_CONTROL = 65536L
    val idPattern = Regex("[A-Za-z0-9_-]{1,80}")
    val hostPattern = Regex("[a-f0-9-]{36}")
    val hashPattern = Regex("[a-f0-9]{64}")
    val chunkPattern = Regex("penlens-chunk-v2-g([1-9][0-9]*)-([a-f0-9]{64})[.]bin")
    val manifestPattern = Regex("penlens-manifest-v2-g([1-9][0-9]*)-([a-f0-9]{64})[.]json")
    val rowPattern = Regex("penlens-row-v2-([a-f0-9]{64})-([1-9][0-9]*)[.]json")
    val markPattern = Regex("penlens-gc-mark-v2-([a-f0-9]{64})[.]json")
    val utf8Order = Comparator<String> { a, b ->
        val x = a.toByteArray(Charsets.UTF_8); val y = b.toByteArray(Charsets.UTF_8)
        var result = 0
        for (i in 0 until minOf(x.size, y.size)) { result = (x[i].toInt() and 255) - (y[i].toInt() and 255); if (result != 0) break }
        if (result != 0) result else x.size - y.size
    }
    data class Ref(val name: String, val sha256: String, val size: Long) {
        val generation: Int get() = (chunkPattern.matchEntire(name) ?: manifestPattern.matchEntire(name))!!.groupValues[1].toInt()
        fun json() = JSONObject().put("name", name).put("sha256", sha256).put("size", size)
    }
    data class FileRef(val path: String, val ref: Ref) {
        fun json() = ref.json().put("path", path)
    }
    data class Slot(val slot: Int, val birth: String, val v: DeltaClock) {
        fun json() = JSONObject().put("slot", slot).put("birth", birth).put("v", clockJson(v))
    }
    data class Manifest(val id: String, val clock: DeltaClock, val files: List<FileRef>, val slots: List<Slot>,
                        val revisions: Map<String, DeltaClock>) {
        val byPath get() = files.associate { it.path to it.ref }
        fun bytes(): ByteArray = canonical(JSONObject().put("version", 2).put("id", id).put("clock", clockJson(clock))
            .put("files", JSONArray(files.sortedWith(compareBy(utf8Order) { it.path }).map { it.json() }))
            .put("slots", JSONArray(slots.sortedBy { it.slot }.map { it.json() }))
            .put("revisions", JSONObject().also { o -> revisions.forEach { (k, v) -> o.put(k, clockJson(v)) } }))
            .also { manifest(it) }
    }
    data class Row(val id: String, val host: String, val seq: Long, val clock: DeltaClock, val deleted: Boolean, val manifest: Ref?, val recoveredInto: String? = null) {
        val name get() = "penlens-row-v2-${group(id, host)}-$seq.json"
        fun bytes(): ByteArray = canonical(JSONObject().put("version", 2).put("id", id).put("host", host).put("seq", seq)
            .put("clock", clockJson(clock)).put("deleted", deleted).also { if (!deleted) it.put("manifest", manifest!!.json()); recoveredInto?.let { origin -> it.put("recoveredInto", origin) } })
            .also { row(it, name) }
    }
    data class Legacy(val catalog: Ref, val deletions: Ref?, val retainHistoryUntil: Long) {
        fun json() = JSONObject().put("catalog", catalog.json()).put("deletions", deletions?.json() ?: JSONObject.NULL)
            .put("retainHistoryUntil", retainHistoryUntil)
    }
    data class Format(val owner: String, val legacy: Legacy?) {
        fun bytes() = canonical(JSONObject().put("version", 2).put("minReader", 2).put("catalog", "immutable-rows")
            .put("owner", owner).put("legacy", legacy?.json() ?: JSONObject.NULL))
    }
    class Unsupported : CodedIOException(ErrorCode.BAK_543)
    fun bad(): Nothing = throw CodedIOException(ErrorCode.BAK_544)
    fun integer(value: Any?, low: Long = 1, high: Long = MAX_COUNTER): Long {
        val n = when (value) { is Int -> value.toLong(); is Long -> value; else -> bad() }
        if (n !in low..high) bad()
        return n
    }
    fun string(value: Any?): String = value as? String ?: bad()
    fun clock(json: JSONObject): DeltaClock {
        if (json.length() !in 1..16) bad()
        return json.keys().asSequence().associateWith { host ->
            if (!hostPattern.matches(host)) bad()
            integer(json.get(host))
        }
    }
    fun clockJson(clock: DeltaClock) = JSONObject().also { o -> clock.forEach { (k, v) -> o.put(k, v) } }
    fun join(clocks: Iterable<DeltaClock>): DeltaClock {
        val result = sortedMapOf<String, Long>()
        clocks.forEach { clock -> clock.forEach { (h, n) -> result[h] = maxOf(result[h] ?: 0, n) } }
        if (result.size > 16) bad()
        return result
    }
    fun covers(a: DeltaClock, b: DeltaClock) = b.all { (h, n) -> (a[h] ?: 0) >= n }
    fun before(a: DeltaClock, b: DeltaClock) = a != b && covers(b, a)
    fun group(id: String, host: String) = hash((id + '\u0000' + host).toByteArray(Charsets.UTF_8))
    fun birth(id: String, slot: Int) = hash("penlens slot v2:$id:$slot".toByteArray(Charsets.UTF_8))
    fun conflictId(hash: String) = UUID.nameUUIDFromBytes("penlens-conflict-v1:$hash".toByteArray(Charsets.UTF_8)).toString()
    @OptIn(ExperimentalStdlibApi::class)
    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    @OptIn(ExperimentalStdlibApi::class)
    fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input -> val b = ByteArray(65536); while (true) { val n = input.read(b); if (n < 0) break; digest.update(b, 0, n) } }
        return digest.digest().toHexString()
    }
    fun ref(json: JSONObject, manifest: Boolean = false): Ref {
        val name = string(json.get("name")); val sha = string(json.get("sha256"))
        val match = (if (manifest) manifestPattern else chunkPattern).matchEntire(name) ?: bad()
        if ((match.groupValues[1].toLongOrNull() ?: bad()) !in 1..Int.MAX_VALUE.toLong() || sha != match.groupValues[2]) bad()
        return Ref(name, sha, integer(json.get("size"), 0, if (manifest) MAX_MANIFEST else MAX_FILE))
    }
    fun format(bytes: ByteArray): Format {
        val o = parse(bytes, MAX_CONTROL)
        if (integer(o.get("version")) != 2L || integer(o.get("minReader")) > 2) throw Unsupported()
        if (o.get("catalog") != "immutable-rows") throw Unsupported()
        val owner = string(o.get("owner")); if (!hostPattern.matches(owner)) bad()
        val legacy = if (o.isNull("legacy")) null else o.getJSONObject("legacy").let {
            Legacy(ref(it.getJSONObject("catalog")), if (it.isNull("deletions")) null else ref(it.getJSONObject("deletions")), integer(it.get("retainHistoryUntil")))
        }
        return Format(owner, legacy)
    }
    fun row(bytes: ByteArray, name: String? = null): Row = row(parse(bytes, MAX_ROW), name)
    fun row(o: JSONObject, name: String? = null): Row {
        if (integer(o.get("version")) != 2L) throw Unsupported()
        val id = string(o.get("id")); val host = string(o.get("host")); val seq = integer(o.get("seq")); val clock = clock(o.getJSONObject("clock"))
        if (!idPattern.matches(id) || !hostPattern.matches(host) || clock[host] != seq || o.get("deleted") !is Boolean) bad()
        val deleted = o.getBoolean("deleted")
        if (deleted && o.has("manifest")) bad()
        return Row(id, host, seq, clock, deleted, if (deleted) null else ref(o.getJSONObject("manifest"), true),
            if (o.has("recoveredInto")) string(o.get("recoveredInto")).also { if (!deleted || !idPattern.matches(it) || it == id) bad() } else null)
            .also { if (name != null && it.name != name) bad() }
    }
    fun manifest(bytes: ByteArray): Manifest = manifest(parse(bytes, MAX_MANIFEST))
    fun manifest(o: JSONObject): Manifest {
        if (integer(o.get("version")) != 2L) throw Unsupported()
        val id = string(o.get("id")); if (!idPattern.matches(id)) bad()
        val clock = clock(o.getJSONObject("clock"))
        val a = o.getJSONArray("files"); if (a.length() !in 1..8000) bad()
        val paths = mutableSetOf<String>(); var total = 0L
        val files = List(a.length()) { i ->
            val f = a.getJSONObject(i); val path = string(f.get("path"))
            if (!safePath(path) || !paths.add(path)) bad()
            val ref = ref(f); total += ref.size
            if (path == "notebook.json" && ref.size > 65536 || path.startsWith("ink/") && ref.size > (16L shl 20)) bad()
            FileRef(path, ref)
        }
        if ("notebook.json" !in paths || total > MAX_NOTE || files.map { it.path } != paths.sortedWith(utf8Order)) bad()
        val s = o.getJSONArray("slots"); if (s.length() !in 1..5000) bad()
        val slots = List(s.length()) { i ->
            val x = s.getJSONObject(i); val n = integer(x.get("slot"), 0, 4999).toInt(); val birth = string(x.get("birth")); val v = clock(x.getJSONObject("v"))
            if (!hashPattern.matches(birth) || !covers(clock, v)) bad()
            Slot(n, birth, v)
        }
        if (slots.map { it.slot }.sorted() != (0 until s.length()).toList()) bad()
        if (paths.any { it.startsWith("ink/") && it.substringAfter('/').substringBefore('.').toInt() >= s.length() }) bad()
        val r = o.getJSONObject("revisions"); if (r.length() > 16000) bad()
        val revisions = r.keys().asSequence().associateWith { key ->
            if (key !in setOf("meta/name", "meta/folder", "layout", "paper") &&
                !(key.startsWith("recording/") && Regex("[0-9]{10,19}[.]m4a").matches(key.substringAfter('/'))) &&
                !(key.startsWith("file/") && safePath(key.removePrefix("file/")))) bad()
            clock(r.getJSONObject(key)).also { if (!covers(clock, it)) bad() }
        }
        if (!revisions.keys.containsAll(listOf("meta/name", "meta/folder", "layout", "paper"))) bad()
        return Manifest(id, clock, files, slots.sortedBy { it.slot }, revisions)
    }
    fun safePath(path: String): Boolean = path in setOf("notebook.json", "source.pdf") ||
        Regex("ink/(0|[1-9][0-9]{0,3})[.]json").matches(path) ||
        Regex("audio/[0-9]{10,19}[.]m4a").matches(path) ||
        (path.startsWith("attach/") && path.removePrefix("attach/").let { it.isNotBlank() && it !in setOf(".", "..") &&
            it.toByteArray(Charsets.UTF_8).size <= 240 && it.none { c -> c == '/' || c == '\\' || c.isISOControl() } })
    fun canonical(value: Any?): ByteArray {
        fun text(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sortedWith(utf8Order).joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + text(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { text(value.get(it)) }
            is String -> JSONObject.quote(value)
            is Boolean, is Number -> value.toString()
            else -> bad()
        }
        return text(value).toByteArray(Charsets.UTF_8)
    }
    fun parse(bytes: ByteArray, limit: Long): JSONObject {
        if (bytes.size.toLong() !in 2..limit) bad()
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        StrictJson(text).validate()
        return JSONObject(text)
    }
}

private class StrictJson(private val source: String) {
    private var at = 0
    private fun bad(): Nothing = DeltaFormat.bad()
    private fun space() { while (at < source.length && source[at] in " \t\r\n") at++ }
    private fun take(c: Char): Boolean { space(); if (at < source.length && source[at] == c) { at++; return true }; return false }
    private fun string(): String {
        space(); val start = at
        if (!take('"')) bad()
        while (at < source.length) {
            val c = source[at++]
            if (c == '"') {
                val value = org.json.JSONTokener(source.substring(start, at)).nextValue() as? String ?: bad()
                var i = 0
                while (i < value.length) {
                    if (value[i].isHighSurrogate()) { if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) bad(); i++ }
                    else if (value[i].isLowSurrogate()) bad()
                    i++
                }
                return value
            }
            if (c.code < 32) bad()
            if (c == '\\') {
                if (at >= source.length) bad()
                when (source[at++]) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> { repeat(4) { if (at >= source.length || source[at++].digitToIntOrNull(16) == null) bad() } }
                    else -> bad()
                }
            }
        }
        bad()
    }
    private fun value(depth: Int) {
        if (depth > 64) bad()
        space(); if (at >= source.length) bad()
        when (source[at]) {
            '{' -> {
                at++; val keys = mutableSetOf<String>(); if (take('}')) return
                do { if (!keys.add(string()) || !take(':')) bad(); value(depth + 1) } while (take(','))
                if (!take('}')) bad()
            }
            '[' -> { at++; if (take(']')) return; do { value(depth + 1) } while (take(',')); if (!take(']')) bad() }
            '"' -> string()
            else -> {
                val start = at
                while (at < source.length && source[at] !in ",]} \t\r\n") at++
                val token = source.substring(start, at)
                if (token !in setOf("true", "false", "null") && !Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?").matches(token)) bad()
            }
        }
    }
    fun validate() { value(0); space(); if (at != source.length) bad() }
}
