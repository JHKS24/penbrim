package kr.penlens.ocr

import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max
import kr.penlens.error.ErrorLog

internal class InkSearchIndex(cacheDir: File) {
    class Read(val line: InkLines.Line, val candidates: List<String>)

    private val root = File(cacheDir, "ink-search")
    private val memory = HashMap<String, Pair<Long, List<Read>>>()
    private val disk = Executors.newSingleThreadExecutor { r -> Thread(r, "penlens-ink-index").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var client: DigitalInkRecognizer? = null
    private var closed = false
    var broken = false
        private set

    fun reset() {
        broken = false
        runCatching { client?.close() }
        client = null
    }

    fun page(id: String, slot: Int, strokes: List<Stroke>, aspect: Float, alive: () -> Boolean, done: (List<Read>?) -> Unit) {
        if (closed) { done(null); return }
        val key = "$id/$slot"
        val sign = signature(strokes, aspect)
        memory[key]?.let { (s, reads) -> if (s == sign) { done(reads); return } }
        val lines = InkLines.group(strokes, aspect)
        if (lines.isEmpty()) { memory[key] = sign to emptyList(); done(emptyList()); return }
        val file = File(root, "${id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)}/$slot.json")
        disk.execute {
            val cached = runCatching { decode(file.readText(), sign, lines.size) }.getOrNull()
            main.post {
                if (closed || !alive()) { done(null); return@post }
                if (cached != null) {
                    val reads = lines.zip(cached) { line, texts -> Read(line, texts) }
                    memory[key] = sign to reads; done(reads); return@post
                }
                recognize(lines, strokes, aspect, alive) { reads ->
                    if (reads != null) {
                        memory[key] = sign to reads
                        val text = encode(sign, reads)
                        disk.execute { ErrorLog.attempt("InkSearchIndex.write") { file.parentFile?.mkdirs(); file.writeText(text) } }
                    }
                    done(reads)
                }
            }
        }
    }

    private fun recognize(lines: List<InkLines.Line>, strokes: List<Stroke>, aspect: Float, alive: () -> Boolean,
                          done: (List<Read>?) -> Unit) {
        val recognizer = client ?: runCatching { KoreanInk.client() }.getOrNull()?.also { client = it }
        if (recognizer == null) { done(null); return }
        val sq = 1000f / aspect
        val out = ArrayList<Read>(lines.size)
        var failures = 0
        fun next(i: Int) {
            if (closed || !alive()) { done(null); return }
            if (i == lines.size) {
                if (failures == lines.size) { broken = true; runCatching { client?.close() }; client = null; done(null) } else done(out)
                return
            }
            val line = lines[i]
            val left = line.box.left * 1000f
            val top = line.box.top * sq
            val ink = Ink.builder()
            for (k in line.strokes) {
                val stroke = Ink.Stroke.builder()
                for (p in strokes[k].points) stroke.addPoint(Ink.Point.create(p.x * 1000f - left, p.y * sq - top))
                ink.addStroke(stroke.build())
            }
            val area = WritingArea(max((line.box.right - line.box.left) * 1000f, 1f), max((line.box.bottom - line.box.top) * sq, 1f))
            val context = RecognitionContext.builder().setPreContext("").setWritingArea(area).build()
            runCatching { recognizer.recognize(ink.build(), context) }.fold({ task ->
                task.addOnCompleteListener { result ->
                    val texts = if (result.isSuccessful) result.result.candidates.asSequence().map { it.text.trim() }
                        .filter { it.isNotEmpty() }.distinct().take(3).toList() else { failures++; emptyList() }
                    out += Read(line, texts)
                    next(i + 1)
                }
            }, { failures++; out += Read(line, emptyList()); next(i + 1) })
        }
        next(0)
    }

    fun close() {
        closed = true
        runCatching { client?.close() }
        client = null
        memory.clear()
        disk.shutdown()
    }

    private fun encode(sign: Long, reads: List<Read>): String = JSONObject().put("v", VERSION).put("sign", sign)
        .put("lines", JSONArray().apply { reads.forEach { put(JSONArray(it.candidates)) } }).toString()

    private fun decode(raw: String, sign: Long, count: Int): List<List<String>>? {
        val json = JSONObject(raw)
        if (json.optInt("v") != VERSION || json.optLong("sign") != sign) return null
        val lines = json.getJSONArray("lines")
        if (lines.length() != count) return null
        return List(count) { i -> lines.getJSONArray(i).let { a -> List(a.length()) { a.getString(it) } } }
    }

    private companion object {
        const val VERSION = 2

        fun signature(strokes: List<Stroke>, aspect: Float): Long {
            var h = VERSION * 1_000_003L + java.lang.Float.floatToIntBits(aspect)
            for (s in strokes) {
                if (s.tool != Tool.PEN) continue
                h = h * 31 + s.points.size
                for (p in s.points) { h = h * 31 + java.lang.Float.floatToIntBits(p.x); h = h * 31 + java.lang.Float.floatToIntBits(p.y) }
            }
            return h
        }
    }
}
