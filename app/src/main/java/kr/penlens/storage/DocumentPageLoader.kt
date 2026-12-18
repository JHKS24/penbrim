package kr.penlens.storage

import android.content.Context
import android.os.Handler
import android.os.Looper
import kr.penlens.domain.Notebook
import kr.penlens.domain.Kind
import kr.penlens.render.PdfPages
import kr.penlens.memory.DerivedMemoryOwner
import kr.penlens.memory.MemoryPins
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.checkCoded

internal class DocumentPageLoader(context: Context,
    private val externalInvalidation: (String) -> Unit = DocumentTextRevisions::replace,
) : Closeable, DerivedMemoryOwner {
    private val app = context.applicationContext
    private val typed = TypedBlocks(app)
    private val storage = LocalNotebooks(app)
    private val layout = PageManagement(app, storage, typed)
    private val pdf = PdfPages { id -> File(app.filesDir, "documents/$id.pdf") }
    private val cache = DocumentTextSnapshots()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "document-text").apply { isDaemon = true } }
    @Volatile private var closed = false
    private data class Projection(val id: String, val revision: Long, val pages: Int, val slots: List<Int>)
    private var projection: Projection? = null
    fun invalidate(id: String) = externalInvalidation(id)
    fun load(book: Notebook, recordingId: Any, done: (Result<DocumentTextSnapshots.Snapshot>) -> Unit) {
        worker.execute {
            val result = runCatching {
                val revision = DocumentTextRevisions.current(book.id)
                if (revision.pending) throw DocumentTextSnapshots.Obsolete()
                val live = storage.notebooks().firstOrNull { it.id == book.id } ?: throw CodedIOException(ErrorCode.EDT_530)
                val order = projection?.takeIf { it.id == live.id && it.revision == revision.order && it.pages == live.pages }?.slots
                    ?: layout.order(live).also {
                        if (!DocumentTextRevisions.matches(revision)) throw DocumentTextSnapshots.Obsolete()
                        projection = Projection(live.id, revision.order, live.pages, it)
                    }
                cache.load(book.id, recordingId, order,
                    { typed.all(book.id).groupBy { it.page }.mapValues { (_, blocks) -> blocks.joinToString("\n") { it.text } } },
                    { slot -> typed.page(book.id, slot).joinToString("\n") { it.text } },
                    {
                        if (live.kind != Kind.PDF) emptyMap() else {
                            val latch = CountDownLatch(1)
                            var text = emptyMap<Int, String>()
                            pdf.texts(book.id, order) { text = it; latch.countDown() }
                            checkCoded(latch.await(15, TimeUnit.SECONDS), ErrorCode.EDT_531)
                            text
                        }
                    }, expectedRevision = revision)
            }
            main.post { if (!closed) done(result.mapCatching {
                if (!cache.current(it, recordingId)) throw DocumentTextSnapshots.Obsolete()
                it
            }) }
        }
    }
    fun current(snapshot: DocumentTextSnapshots.Snapshot, recordingId: Any) = cache.current(snapshot, recordingId)
    override fun trimDerived(level: Int, pins: MemoryPins) { cache.trim(pins.pdfDocuments); pdf.trimDerived(level, pins) }
    override fun resumeDerived() = pdf.resumeDerived()
    override fun close() { closed = true; worker.shutdownNow(); pdf.dispose() }
}
