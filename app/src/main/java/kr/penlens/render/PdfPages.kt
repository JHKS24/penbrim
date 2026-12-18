package kr.penlens.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kr.penlens.storage.PdfPageSources
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

class PdfPages(private val file: (String) -> File) : kr.penlens.memory.DerivedMemoryOwner {
    private val admission = kr.penlens.memory.CacheAdmission()
    private val textAdmission = kr.penlens.memory.CacheAdmission()
    @Volatile private var pins = kr.penlens.memory.MemoryPins()
    @Volatile private var background = false
    var textBudgetBytes: Long = 8L * 1024 * 1024
    private var textBytes = 0L
    private val cache = object : LruCache<String, Bitmap>(72 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), { task ->
        Thread(task, "penlens-pdf").apply { isDaemon = true }
    }, ThreadPoolExecutor.DiscardPolicy())
    private val main = Handler(Looper.getMainLooper())

    private fun queue(task: () -> Unit) {
        if (worker.isShutdown) return
        try { worker.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) { return }
    }
    private val pending = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val sizes = java.util.concurrent.ConcurrentHashMap<String, IntArray>()
    private val texts = LinkedHashMap<String, String>(16, .75f, true)
    private val textGenerations = HashMap<String, Int>()
    private val lock = Any()
    @Volatile private var tileDocument: String? = null
    private val tileSerial = java.util.concurrent.atomic.AtomicInteger()
    private var sources = emptyMap<Int, Int>()
    private var openId: String? = null
    private var openGeneration = -1L
    private fun pdfGeneration(id: String) = kr.penlens.storage.DocumentTextRevisions.current(id).pdf
    private var fd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var older: PdfText.Older? = null
    private var olderId: String? = null
    private var olderGeneration = -1L
    private fun closeOlder() { runCatching { older?.close() }; older = null; olderId = null }
    @Volatile private var disposed = false
    private val watching = java.util.concurrent.ConcurrentHashMap<String, java.io.Closeable>()
    private fun watch(id: String) = synchronized(watching) {
        if (disposed) return@synchronized
        watching.computeIfAbsent(id) {
            var generation = kr.penlens.storage.DocumentTextRevisions.current(id).pdf
            kr.penlens.storage.DocumentTextRevisions.watch(id) {
                val next = kr.penlens.storage.DocumentTextRevisions.current(id).pdf
                if (next != generation) { generation = next; invalidate(id) }
            }
        }
    }

    private fun open(id: String): PdfRenderer {
        check(!disposed) { "PDF reader is closed" }
        watch(id)
        val generation = pdfGeneration(id)
        if (openId == id && openGeneration == generation) renderer?.let { return it }
        runCatching { renderer?.close() }; runCatching { fd?.close() }
        renderer = null; fd = null; openId = null; closeOlder()
        val source = file(id)
        sources = PdfPageSources.read(PdfPageSources.fileFor(source))
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val opened = try { PdfRenderer(descriptor) } catch (t: Throwable) { descriptor.close(); throw t }
        fd = descriptor; renderer = opened; openId = id; openGeneration = generation
        return opened
    }

    fun pageCount(id: String): Int = synchronized(lock) { maxOf(open(id).pageCount, (sources.keys.maxOrNull() ?: -1) + 1) }

    private fun <T> textPage(id: String, index: Int, read: (PdfTextPage) -> T): T? {
        val pdf = open(id)
        val original = sources[index] ?: index
        if (original == -1) return null
        if (android.os.Build.VERSION.SDK_INT >= 35) return pdf.openPage(original).use { read(PdfText.page(it)) }
        val generation = pdfGeneration(id)
        if (olderId != id || olderGeneration != generation) {
            closeOlder()
            older = PdfText.Older.open(file(id)); olderId = id; olderGeneration = generation
        }
        return older?.page(original, read)
    }

    fun sizes(id: String): IntArray = sizes[id] ?: synchronized(lock) {
        val documentGeneration = pdfGeneration(id)
        val pdf = open(id)
        val count = maxOf(pdf.pageCount, (sources.keys.maxOrNull() ?: -1) + 1)
        IntArray(count * 2).also { out ->
            for (i in 0 until pdf.pageCount) pdf.openPage(i).use { out[i * 2] = it.width; out[i * 2 + 1] = it.height }
            for ((slot, original) in sources) {
                out[slot * 2] = if (original == -1) PdfPageSources.BLANK_WIDTH else out[original * 2]
                out[slot * 2 + 1] = if (original == -1) PdfPageSources.BLANK_HEIGHT else out[original * 2 + 1]
            }
            synchronized(kr.penlens.storage.DocumentTextRevisions.lock) {
                if (pdfGeneration(id) != documentGeneration) throw CodedIOException(ErrorCode.EDT_529)
                sizes[id] = out
            }
        }
    }

    fun cachedSizes(id: String): IntArray? = sizes[id]

    fun loadSizes(id: String, done: (IntArray?) -> Unit) {
        sizes[id]?.let { done(it); return }
        val documentGeneration = pdfGeneration(id)
        queue {
            val result = runCatching { sizes(id) }.getOrNull()
            main.post { done(result.takeIf { pdfGeneration(id) == documentGeneration }) }
        }
    }

    fun page(id: String, index: Int, width: Int = 1700, dark: Boolean = false): Bitmap =
        renderPage(id, index, width, dark, admission.token(), pdfGeneration(id))
    private fun renderPage(id: String, index: Int, width: Int, dark: Boolean, generation: Long, documentGeneration: Long): Bitmap = synchronized(lock) {
        val key = pictureKey(id, index, width, dark)
        if (pdfGeneration(id) != documentGeneration) throw CodedIOException(ErrorCode.EDT_529)
        cache.get(key)?.let { return it }
        val pdf = open(id)
        val started = Perf.now()
        val original = sources[index] ?: index
        return (if (original == -1) null else pdf.openPage(original)).use { page ->
            val w = page?.width ?: PdfPageSources.BLANK_WIDTH
            val h = page?.height ?: PdfPageSources.BLANK_HEIGHT
            val scale = width.toFloat() / maxOf(w, h)
            Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                page?.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                if (dark) NoteColors.darkBitmap(this)
                synchronized(kr.penlens.storage.DocumentTextRevisions.lock) {
                    if (pdfGeneration(id) != documentGeneration) throw CodedIOException(ErrorCode.EDT_529)
                    synchronized(admission) { if (admission.accepts(generation, key)) cache.put(key, this) }
                }
                Perf.span("pdf.render", started, "page=$index px=${width}")
            }
        }
    }

    fun cached(id: String, index: Int, width: Int, dark: Boolean = false): Bitmap? = cache.get(pictureKey(id, index, width, dark))

    private fun pictureKey(id: String, index: Int, width: Int, dark: Boolean) =
        "$id/$index/$width" + if (dark) "/dark" else ""

    fun request(id: String, index: Int, width: Int, done: (Bitmap?) -> Unit) = request(id, index, width, false, done)

    fun request(id: String, index: Int, width: Int, dark: Boolean, done: (Bitmap?) -> Unit) {
        cached(id, index, width, dark)?.let { done(it); return }
        val key = pictureKey(id, index, width, dark)
        synchronized(pending) {
            pending[key]?.let { it += done; return }
            pending[key] = mutableListOf(done)
        }
        val generation = admission.token()
        val documentGeneration = pdfGeneration(id)
        queue {
            val result = runCatching { renderPage(id, index, width, dark, generation, documentGeneration) }.getOrNull()
            val callbacks = synchronized(pending) { pending.remove(key).orEmpty() }
            main.post { callbacks.forEach { it(result.takeIf { pdfGeneration(id) == documentGeneration }) } }
        }
    }

    fun region(id: String, index: Int, pageWidth: Int, clip: Rect, done: (Bitmap?) -> Unit) =
        region(id, index, pageWidth, clip, false, done)

    fun region(id: String, index: Int, pageWidth: Int, clip: Rect, dark: Boolean, done: (Bitmap?) -> Unit) {
        tileDocument = id
        val documentGeneration = pdfGeneration(id)
        val serial = tileSerial.incrementAndGet()
        queue {
            if (serial != tileSerial.get()) return@queue
            val result = runCatching {
                synchronized(lock) {
                    val pdf = open(id)
                    val original = sources[index] ?: index
                    val bitmap = Bitmap.createBitmap(clip.width().coerceIn(1, 4096), clip.height().coerceIn(1, 4096), Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    if (original != -1) pdf.openPage(original).use { page ->
                        val scale = pageWidth.toFloat() / page.width
                        val matrix = Matrix().apply { setScale(scale, scale); postTranslate(-clip.left.toFloat(), -clip.top.toFloat()) }
                        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                    if (dark) NoteColors.darkBitmap(bitmap)
                    bitmap
                }
            }.getOrNull()
            main.post {
                when {
                    serial != tileSerial.get() -> result?.recycle()
                    pdfGeneration(id) != documentGeneration -> { result?.recycle(); done(null) }
                    else -> done(result)
                }
            }
        }
    }

    fun search(id: String, pages: List<Int>, query: String, alive: () -> Boolean,
               found: (Int, List<kr.penlens.domain.Region>) -> Unit, finished: () -> Unit) {
        fun step(at: Int) {
            if (disposed || !alive()) return
            if (at >= pages.size) { main.post { if (alive()) finished() }; return }
            val index = pages[at]
            run {
                val boxes = runCatching {
                    synchronized(lock) {
                        textPage(id, index) { page ->
                            val w = page.width.toFloat(); val h = page.height.toFloat()
                            page.search(query).flatMap { match ->
                                match.map { r ->
                                    kr.penlens.domain.Region((r.left / w).coerceIn(0f, 1f), (r.top / h).coerceIn(0f, 1f),
                                        (r.right / w).coerceIn(0f, 1f), (r.bottom / h).coerceIn(0f, 1f))
                                }
                            }.filter { it.right > it.left && it.bottom > it.top }
                        }.orEmpty()
                    }
                }.getOrDefault(emptyList())
                if (boxes.isNotEmpty()) main.post { if (alive()) found(index, boxes) }
            }
            queue { step(at + 1) }
        }
        queue { step(0) }
    }

    fun texts(id: String, pages: List<Int>, done: (Map<Int, String>) -> Unit) {
        watch(id)
        val out = HashMap<Int, String>()
        val requestGeneration = synchronized(texts) { textGenerations[id] ?: 0 }
        val admissionGeneration = textAdmission.token()
        fun step(at: Int) {
            if (disposed) return
            if (synchronized(texts) { (textGenerations[id] ?: 0) != requestGeneration }) {
                main.post { done(emptyMap()) }; return
            }
            if (at >= pages.size) { main.post {
                done(if (synchronized(texts) { (textGenerations[id] ?: 0) == requestGeneration }) out else emptyMap())
            }; return }
            val index = pages[at]
            val key = "$id/$index"
            val (known, generation) = synchronized(texts) { texts[key] to textGenerations[id] }
            out[index] = known ?: runCatching {
                synchronized(lock) {
                    textPage(id, index) { page -> page.contents.joinToString("\n") { it.first } }.orEmpty()
                }
            }.getOrDefault("").also { read ->
                synchronized(textAdmission) { synchronized(texts) { if (textGenerations[id] == generation && (!background || id in pins.pdfDocuments) &&
                        textAdmission.accepts(admissionGeneration, id) && read.length.toLong() * 2 <= textBudgetBytes) {
                        textBytes -= (texts.remove(key)?.length ?: 0) * 2L
                        texts[key] = read; textBytes += read.length * 2L
                        while (textBytes > textBudgetBytes && texts.isNotEmpty()) {
                            val old = texts.keys.first(); textBytes -= texts.remove(old)!!.length * 2L
                        }
                    } } }
            }
            queue { step(at + 1) }
        }
        queue { step(0) }
    }

    fun textAreas(id: String, index: Int, done: (List<kr.penlens.domain.Region>) -> Unit) {
        val documentGeneration = pdfGeneration(id)
        queue {
            val boxes = runCatching {
                synchronized(lock) {
                    textPage(id, index) { page ->
                        val w = page.width.toFloat(); val h = page.height.toFloat()
                        val contents = page.contents
                        val direct = contents.flatMap { it.second }
                        val rects = direct.ifEmpty {
                            contents.joinToString("\n") { it.first }.lines().map { it.trim() }
                                .filter { it.length >= 2 }.distinct().take(MAX_TEXT_LOOKUPS).flatMap { line ->
                                    page.search(line).flatten().ifEmpty {
                                        line.split(' ').filter { it.length >= 2 }.distinct().take(12)
                                            .flatMap { word -> page.search(word).flatten() }
                                    }
                                }
                        }
                        rects.map { r ->
                            kr.penlens.domain.Region((r.left / w).coerceIn(0f, 1f), (r.top / h).coerceIn(0f, 1f),
                                (r.right / w).coerceIn(0f, 1f), (r.bottom / h).coerceIn(0f, 1f))
                        }.filter { it.right > it.left && it.bottom > it.top }
                    }.orEmpty()
                }
            }.getOrDefault(emptyList())
            main.post { done(if (pdfGeneration(id) == documentGeneration) boxes else emptyList()) }
        }
    }

    data class Pick(val text: String, val rects: List<kr.penlens.domain.Region>)

    fun select(id: String, index: Int, start: android.graphics.PointF, stop: android.graphics.PointF, whole: Boolean = false,
               done: (Pick?) -> Unit) {
        val documentGeneration = pdfGeneration(id)
        queue {
            val pick = runCatching {
                synchronized(lock) {
                    textPage(id, index) { page ->
                        val w = page.width.toFloat(); val h = page.height.toFloat()
                        val (text, rects) = if (whole) {
                            page.selectAll()
                        } else {
                            page.select(android.graphics.PointF(start.x * w, start.y * h), android.graphics.PointF(stop.x * w, stop.y * h))
                        } ?: return@textPage null
                        Pick(text, rects.map { r ->
                            kr.penlens.domain.Region((r.left / w).coerceIn(0f, 1f), (r.top / h).coerceIn(0f, 1f),
                                (r.right / w).coerceIn(0f, 1f), (r.bottom / h).coerceIn(0f, 1f))
                        }.filter { it.right > it.left && it.bottom > it.top })
                    }
                }
            }.getOrNull()
            main.post { done(if (pdfGeneration(id) == documentGeneration) pick else null) }
        }
    }

    fun textLines(id: String, index: Int, done: (List<Pair<String, kr.penlens.domain.Region>>) -> Unit) {
        val documentGeneration = pdfGeneration(id)
        queue {
            val lines = runCatching {
                synchronized(lock) {
                    textPage(id, index) { page ->
                        val w = page.width.toFloat(); val h = page.height.toFloat()
                        page.lines().map { (text, r) ->
                            text to kr.penlens.domain.Region((r.left / w).coerceIn(0f, 1f), (r.top / h).coerceIn(0f, 1f),
                                (r.right / w).coerceIn(0f, 1f), (r.bottom / h).coerceIn(0f, 1f))
                        }.filter { it.second.right > it.second.left && it.second.bottom > it.second.top }
                    }.orEmpty()
                }
            }.getOrDefault(emptyList())
            main.post { done(if (pdfGeneration(id) == documentGeneration) lines else emptyList()) }
        }
    }

    fun textWithin(id: String, index: Int, area: kr.penlens.domain.Region, done: (String?) -> Unit) {
        val documentGeneration = pdfGeneration(id)
        queue {
            val text = runCatching {
                synchronized(lock) {
                    textPage(id, index) { page ->
                        val w = page.width.toFloat(); val h = page.height.toFloat()
                        page.within(android.graphics.RectF(area.left * w, area.top * h, area.right * w, area.bottom * h))?.first
                    }
                }
            }.getOrNull()
            main.post { done(if (pdfGeneration(id) == documentGeneration) text else null) }
        }
    }

    fun thumbnail(id: String, index: Int, width: Int, done: (Bitmap?) -> Unit) = request(id, index, width, done)

    fun close() = queue {
        synchronized(lock) {
            runCatching { renderer?.close() }; runCatching { fd?.close() }
            renderer = null; fd = null; openId = null; closeOlder()
        }
    }

    fun dispose() {
        PdfPagePictures.trim()
        synchronized(watching) {
            if (disposed) return
            disposed = true
            watching.values.forEach { it.close() }; watching.clear()
        }
        synchronized(admission) { admission.trim(emptySet()); cache.evictAll() }
        synchronized(textAdmission) {
            textAdmission.trim(emptySet())
            synchronized(texts) { texts.clear(); textBytes = 0 }
            sizes.clear()
        }
        close()
        worker.shutdown()
    }

    fun forget(id: String) {
        kr.penlens.storage.DocumentTextRevisions.pdf(id)
        invalidate(id)
    }
    private fun invalidate(id: String) {
        sizes.remove(id)
        synchronized(texts) {
            textGenerations[id] = (textGenerations[id] ?: 0) + 1
            texts.keys.filter { it.startsWith("$id/") }.toList().forEach { textBytes -= texts.remove(it)!!.length * 2L }
        }
        cache.snapshot().keys.filter { it.startsWith("$id/") }.forEach { cache.remove(it) }
        queue {
            synchronized(lock) {
                if (openId == id) {
                    runCatching { renderer?.close() }; runCatching { fd?.close() }
                    renderer = null; fd = null; openId = null; closeOlder()
                }
            }
        }
    }

    override fun trimDerived(level: Int, pins: kr.penlens.memory.MemoryPins) {
        PdfPagePictures.trim()
        this.pins = pins
        synchronized(admission) {
            val keys = pins.pdfBitmaps + pins.pdfBitmaps.map { "$it/dark" }
            admission.trim(keys)
            cache.snapshot().keys.filter { it !in keys }.forEach { cache.remove(it) }
        }
        if (tileDocument !in pins.pdfDocuments) tileSerial.incrementAndGet()
        if (level >= 40) {
            background = true
            synchronized(textAdmission) {
            textAdmission.trim(pins.pdfDocuments)
            synchronized(texts) {
                texts.keys.filter { it.substringBefore('/') !in pins.pdfDocuments }.toList().forEach {
                    textBytes -= texts.remove(it)!!.length * 2L
                }
            }
            sizes.keys.filter { it !in pins.pdfDocuments }.forEach { sizes.remove(it) }
            }
            val generation = textAdmission.token()
            queue { synchronized(lock) {
                if (textAdmission.token() == generation && openId !in pins.pdfDocuments) {
                    runCatching { renderer?.close() }; runCatching { fd?.close() }
                    renderer = null; fd = null; openId = null; closeOlder()
                }
            } }
        }
    }
    override fun resumeDerived() { background = false; admission.resume(); textAdmission.resume() }

    private companion object {
        const val MAX_TEXT_LOOKUPS = 80
    }
}

internal object PdfPagePictures {
    private data class Key(val bitmap: Bitmap, val generation: Int, val dark: Boolean = true)
    private val cache = kr.penlens.memory.DerivedCache<Key, Bitmap>(32L * 1024 * 1024) { it.byteCount.toLong() }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "penlens-pdf-colors").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val admission = kr.penlens.memory.CacheAdmission()

    fun cached(bitmap: Bitmap): Bitmap? = cache[Key(bitmap, bitmap.generationId)]

    fun turned(bitmap: Bitmap, dark: Boolean = true): Bitmap {
        val key = Key(bitmap, bitmap.generationId, dark)
        cache[key]?.let { return it }
        val token = admission.token()
        return NoteColors.darkCopy(bitmap).also { copy ->
            synchronized(admission) { if (admission.accepts(token, "")) cache.put(key, copy) }
        }
    }

    fun request(bitmap: Bitmap, ready: (Bitmap?) -> Unit): Bitmap? {
        cached(bitmap)?.let { return it }
        worker.execute {
            val copy = runCatching { turned(bitmap) }.getOrNull()
            main.post { ready(copy) }
        }
        return null
    }

    fun tile(bitmap: Bitmap, ready: (Bitmap?) -> Unit) {
        worker.execute {
            val copy = try { runCatching { NoteColors.darkCopy(bitmap) }.getOrNull() } finally { bitmap.recycle() }
            main.post { ready(copy) }
        }
    }

    fun trim() = synchronized(admission) { admission.trim(emptySet()); cache.retain { false }; admission.resume() }
}
