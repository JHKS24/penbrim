package kr.penlens.storage

import kr.penlens.domain.Brush
import kr.penlens.domain.Point
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object InkCodec {
    private const val MAGIC = 0x504C4931
    private const val TIMES = 0x504C5431
    private const val GRADIENTS = 0x504C4731
    const val MAX_STROKES = 100_000
    const val MAX_POINTS = 2_000_000

    fun encode(strokes: List<Stroke>): ByteArray {
        val bytes = ByteArrayOutputStream(64 + strokes.sumOf { 24 + it.points.size * 12 })
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(strokes.size)
            for (stroke in strokes) {
                out.writeUTF(stroke.tool.name)
                out.writeUTF(stroke.brush.name)
                out.writeInt(stroke.color)
                out.writeFloat(stroke.width)
                out.writeInt(stroke.points.size)
                for (p in stroke.points) {
                    out.writeFloat(p.x); out.writeFloat(p.y); out.writeFloat(p.pressure)
                }
            }
            if (strokes.any { it.at > 0L }) {
                out.writeInt(TIMES)
                for (stroke in strokes) out.writeLong(stroke.at.coerceAtLeast(0L))
            }
            if (strokes.any { it.gradient != 0 }) {
                out.writeInt(GRADIENTS)
                for (stroke in strokes) out.writeInt(stroke.gradient)
            }
        }
        return bytes.toByteArray()
    }

    fun decode(file: File): List<Stroke> = DataInputStream(BufferedInputStream(file.inputStream(), 64 * 1024)).use { input ->
        if (input.readInt() != MAGIC) throw CodedIOException(ErrorCode.EDT_533)
        val count = input.readInt()
        if (count !in 0..MAX_STROKES) throw CodedIOException(ErrorCode.EDT_534)
        var total = 0
        val strokes = List(count) {
            val tool = runCatching { Tool.valueOf(input.readUTF()) }.getOrDefault(Tool.PEN)
            val brush = Brush.parse(input.readUTF())
            val color = input.readInt()
            val width = input.readFloat()
            val n = input.readInt()
            total += n
            if (n !in 0..MAX_POINTS || total > MAX_POINTS || !width.isFinite()) throw CodedIOException(ErrorCode.BAK_020)
            val points = ArrayList<Point>(n)
            repeat(n) {
                val x = input.readFloat(); val y = input.readFloat(); val p = input.readFloat()
                if (!x.isFinite() || !y.isFinite() || !p.isFinite()) throw CodedIOException(ErrorCode.CHT_527)
                points.add(Point(x, y, p))
            }
            Stroke(tool, color, width, points, brush)
        }
        var result = strokes
        while (true) {
            when (runCatching { input.readInt() }.getOrNull()) {
                TIMES -> {
                    val times = runCatching { LongArray(count) { input.readLong() } }.getOrNull() ?: break
                    result = result.mapIndexed { i, s -> s.copy(at = times[i].coerceAtLeast(0L)) }
                }
                GRADIENTS -> {
                    val ids = runCatching { IntArray(count) { input.readInt() } }.getOrNull() ?: break
                    result = result.mapIndexed { i, s -> s.copy(gradient = ids[i]) }
                }
                else -> break
            }
        }
        result
    }

    fun decodeJson(raw: String): List<Stroke> {
        val records = JSONArray(raw)
        return List(records.length()) { i ->
            val item = records.getJSONArray(i)
            val points = item.getJSONArray(3)
            Stroke(Tool.valueOf(item.getString(0)), item.getInt(1), item.getDouble(2).toFloat(),
                List(points.length()) { j ->
                    val point = points.getJSONArray(j)
                    Point(point.getDouble(0).toFloat(), point.getDouble(1).toFloat(), point.getDouble(2).toFloat())
                }, Brush.parse(item.optString(4, "")), item.optLong(5, 0L).coerceAtLeast(0L), item.optInt(6, 0))
        }
    }

    private fun row(stroke: Stroke, compact: Boolean): JSONArray {
        fun number(v: Float): Number = if (compact && v.toRawBits() != Int.MIN_VALUE) v else v.toDouble()
        val points = JSONArray()
        for (p in stroke.points) points.put(JSONArray().put(number(p.x)).put(number(p.y)).put(number(p.pressure)))
        val row = JSONArray().put(stroke.tool.name).put(stroke.color).put(number(stroke.width)).put(points)
        if (stroke.brush != Brush.BALLPOINT || stroke.at > 0L || stroke.gradient != 0) row.put(stroke.brush.name)
        if (stroke.at > 0L || stroke.gradient != 0) row.put(stroke.at.coerceAtLeast(0L))
        if (stroke.gradient != 0) row.put(stroke.gradient)
        return row
    }

    fun encodeJson(strokes: List<Stroke>) = JSONArray().apply { strokes.forEach { put(row(it, false)) } }

    fun wire(strokes: List<Stroke>): String {
        fun encode(compact: Boolean): String? = buildString {
            append('[')
            for ((index, stroke) in strokes.withIndex()) {
                if (index != 0) append(',')
                append(row(stroke, compact).toString())
                if (!compact && length >= (16 shl 20)) return null
            }
            append(']')
        }
        return encode(false) ?: checkNotNull(encode(true))
    }
}

internal class InkStore(private val root: File, private val legacy: android.content.SharedPreferences,
                        private val beforePublish: (id: String, slot: Int) -> Unit = { _, _ -> }) {
    private val lock = Any()
    private val pending = LinkedHashMap<String, List<Stroke>>()
    private val scheduled = HashSet<String>()
    private val failed = HashSet<String>()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "penlens-ink-writer").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    @Volatile var lastError: Throwable? = null
        private set

    private fun key(id: String, slot: Int) = "$id/$slot"
    private fun dir(id: String) = File(root, id)
    fun file(id: String, slot: Int) = File(dir(id), "$slot.pli")

    fun read(id: String, slot: Int): List<Stroke> {
        synchronized(lock) { pending[key(id, slot)]?.let { return it } }
        val file = file(id, slot)
        if (file.isFile) {
            try { return InkCodec.decode(file) } catch (error: Exception) {
                file.renameTo(File(file.parentFile, "${file.name}.damaged-${System.currentTimeMillis()}"))
                lastError = error
            }
        }
        val raw = legacy.getString(key(id, slot), null) ?: return emptyList()
        return runCatching { InkCodec.decodeJson(raw) }.getOrElse { lastError = it; emptyList() }
    }

    fun exists(id: String, slot: Int): Boolean =
        synchronized(lock) { key(id, slot) in pending } || file(id, slot).isFile || legacy.contains(key(id, slot))

    fun write(id: String, slot: Int, strokes: List<Stroke>) {
        val key = key(id, slot)
        val submit: Boolean
        synchronized(lock) {
            pending[key] = strokes
            submit = scheduled.add(key)
        }
        if (submit) writer.execute { drain(id, slot, key) }
    }

    private fun drain(id: String, slot: Int, key: String) {
        val value = synchronized(lock) {
            scheduled.remove(key)
            pending[key]
        } ?: return
        try {
            writeNow(id, slot, value)
            synchronized(lock) {
                failed.remove(key)
                if (pending[key] === value) pending.remove(key)
            }
            if (legacy.contains(key)) legacy.edit().remove(key).apply()
        } catch (error: Exception) {
            synchronized(lock) { failed.add(key) }
            lastError = error
        }
    }

    private fun writeNow(id: String, slot: Int, strokes: List<Stroke>) {
        val target = file(id, slot)
        val parent = target.parentFile!!
        if (!parent.isDirectory && !parent.mkdirs()) throw CodedIOException(ErrorCode.EDT_535)
        val temp = File(parent, "$slot.pli.tmp")
        try {
            FileOutputStream(temp).use { out ->
                BufferedOutputStream(out, 64 * 1024).apply { write(InkCodec.encode(strokes)); flush() }
                out.fd.sync()
            }
            beforePublish(id, slot)
            synchronized(lock) { Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        } finally { temp.delete() }
    }

    fun flush(timeoutMs: Long = 15_000, id: String? = null) {
        val retry = synchronized(lock) {
            if (id != null && pending.keys.none { it.startsWith("$id/") }) return
            pending.keys.filter { it !in scheduled && (id == null || it.startsWith("$id/")) }.onEach { scheduled.add(it) }
        }
        for (key in retry) {
            val id = key.substringBeforeLast('/')
            val slot = key.substringAfterLast('/').toInt()
            writer.execute { drain(id, slot, key) }
        }
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw CodedIOException(ErrorCode.EDT_536)
        if (synchronized(lock) { failed.any { it in pending && (id == null || it.startsWith("$id/")) } }) throw CodedIOException(ErrorCode.EDT_537, cause = lastError)
    }

    fun hasPending(): Boolean = synchronized(lock) { pending.isNotEmpty() || scheduled.isNotEmpty() }

    fun prepare(rows: File, into: File): File {
        into.mkdirs()
        rows.listFiles().orEmpty().forEach { row ->
            File(into, "${row.nameWithoutExtension}.pli").outputStream().use { out ->
                out.write(InkCodec.encode(InkCodec.decodeJson(row.readText())))
                out.fd.sync()
            }
        }
        return into
    }

    fun install(id: String, prepared: File, backup: File) = synchronized(lock) {
        check(pending.keys.none { it.startsWith("$id/") }) { "Incoming ink would discard a pending edit" }
        root.mkdirs()
        if (dir(id).exists()) Files.move(dir(id).toPath(), backup.toPath(), ATOMIC_MOVE)
        Files.move(prepared.toPath(), dir(id).toPath(), ATOMIC_MOVE)
        failed.removeAll { it.startsWith("$id/") }
        val old = legacy.all.keys.filter { it.startsWith("$id/") && it.substringAfterLast('/').toIntOrNull() != null }
        if (old.isNotEmpty()) legacy.edit().apply { old.forEach { remove(it) } }.apply()
    }

    fun settle(id: String, timeoutMs: Long = 15_000) {
        synchronized(lock) {
            pending.keys.removeAll { it.startsWith("$id/") }
            failed.removeAll { it.startsWith("$id/") }
        }
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw CodedIOException(ErrorCode.EDT_536)
    }

    fun deleteNote(id: String) {
        synchronized(lock) {
            pending.keys.removeAll { it.startsWith("$id/") }
            failed.removeAll { it.startsWith("$id/") }
        }
        dir(id).listFiles().orEmpty().forEach { it.delete() }
        dir(id).delete()
        val keys = legacy.all.keys.filter { it.startsWith("$id/") && it.substringAfter('/').toIntOrNull() != null }
        if (keys.isNotEmpty()) legacy.edit().apply { keys.forEach { remove(it) } }.apply()
    }

    fun stage(id: String, into: File, slots: Set<Int>? = null, copies: NotebookStage.Copies? = null): Pair<Map<Int, List<Stroke>>, Map<Int, String>> = synchronized(lock) {
        fun wanted(slot: Int?) = slot != null && (slots == null || slot in slots)
        val queued = pending.filterKeys { it.startsWith("$id/") && wanted(it.substringAfterLast('/').toIntOrNull()) }.mapKeys { it.key.substringAfterLast('/').toInt() }
            .mapValues { (_, strokes) -> strokes.map { it.copy(points = it.points.toList()) } }
        dir(id).listFiles().orEmpty().filter { it.name.endsWith(".pli") && wanted(it.nameWithoutExtension.toIntOrNull()) }.forEach {
            if (it.nameWithoutExtension.toIntOrNull() !in queued) {
                if (copies != null) copies.link(it, File(into, it.name)) else NotebookStage.link(it, File(into, it.name))
            }
        }
        val old = legacy.all.filterKeys { it.startsWith("$id/") && wanted(it.substringAfterLast('/').toIntOrNull()) }
            .mapKeys { it.key.substringAfterLast('/').toInt() }.mapValues { it.value as String }
        queued to old
    }

    fun signature(id: String): String {
        val files = dir(id).listFiles().orEmpty().filter { it.name.endsWith(".pli") }.sortedBy { it.name }
        return files.joinToString(";") { "${it.name}:${it.length()}:${it.lastModified()}" } +
            "|" + legacy.all.keys.count { it.startsWith("$id/") }
    }

    fun migrateLegacy(onDone: (Int) -> Unit = {}) {
        writer.execute {
            var moved = 0
            val done = mutableListOf<String>()
            val rows = legacy.all.filterKeys { k ->
                val slash = k.lastIndexOf('/')
                slash > 0 && k.substring(slash + 1).toIntOrNull()?.let { it >= 0 } == true
            }
            for ((key, raw) in rows) {
                val id = key.substringBeforeLast('/')
                val slot = key.substringAfterLast('/').toInt()
                try {
                    val queued = synchronized(lock) { key in pending }
                    if (!queued && !file(id, slot).isFile) {
                        writeNow(id, slot, InkCodec.decodeJson(raw as? String ?: continue))
                        moved++
                    }
                    done += key
                } catch (error: Exception) { lastError = error }
            }
            if (done.isNotEmpty()) legacy.edit().apply { done.forEach { remove(it) } }.apply()
            onDone(moved)
        }
    }
}
