package kr.penlens.ocr

import android.graphics.Bitmap
import kr.penlens.domain.Region
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class OfflineOcr : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private val closed = AtomicBoolean(false)

    private var recognizer: TextRecognizer? = null
    private val running = mutableSetOf<Request>()

    class Request internal constructor(callback: (OcrResult) -> Unit) {
        private val completion = AtomicReference<((OcrResult) -> Unit)?>(callback)

        fun cancel() { completion.set(null) }

        internal fun pending(): Boolean = completion.get() != null
        internal fun deliver(result: OcrResult) { completion.getAndSet(null)?.invoke(result) }
    }

    fun recognize(bitmap: Bitmap, rotationDegrees: Int = 0, callback: (OcrResult) -> Unit): Request {
        val request = Request(callback)
        if (closed.get()) {
            main.post { request.deliver(OcrResult.Failure(IllegalStateException("OCR is closed"))) }
        } else {
            main.post { start(bitmap, rotationDegrees, request) }
        }
        return request
    }

    private fun start(bitmap: Bitmap, rotationDegrees: Int, request: Request) {
        if (closed.get()) {
            request.cancel()
            return
        }
        if (!request.pending()) return
        try {
            require(rotationDegrees in listOf(0, 90, 180, 270)) { "Unsupported image rotation: $rotationDegrees" }
            require(!bitmap.isRecycled) { "OCR image was recycled" }
            val image = InputImage.fromBitmap(bitmap, rotationDegrees)
            val client = recognizer ?: TextRecognition
                .getClient(KoreanTextRecognizerOptions.Builder().build())
                .also { recognizer = it }
            running += request
            client.process(image).addOnCompleteListener(mainExecutor) { task ->
                running -= request
                if (closed.get()) {
                    request.cancel()
                    closeClientWhenIdle()
                } else if (request.pending()) {
                    val result = if (task.isSuccessful) {
                        val text = task.result.text.trim()
                        if (text.isEmpty()) OcrResult.Empty else {
                            fun norm(box: android.graphics.Rect): Region? {
                                val l = (box.left.toFloat() / bitmap.width).coerceIn(0f,1f)
                                val t = (box.top.toFloat() / bitmap.height).coerceIn(0f,1f)
                                val r = (box.right.toFloat() / bitmap.width).coerceIn(0f,1f)
                                val d = (box.bottom.toFloat() / bitmap.height).coerceIn(0f,1f)
                                return if (r <= l || d <= t) null else Region(l, t, r, d)
                            }
                            val lines = if (rotationDegrees == 0) task.result.textBlocks.take(161).mapNotNull { b ->
                                val bounds = b.boundingBox?.let(::norm) ?: return@mapNotNull null
                                if (b.text.isBlank()) null
                                else OcrResult.Block(b.text, bounds, b.lines.mapNotNull { line ->
                                    val at = line.boundingBox?.let(::norm) ?: return@mapNotNull null
                                    val words = line.elements.mapNotNull { e ->
                                        e.boundingBox?.let(::norm)?.let { box -> OcrResult.Word(e.text, box) } }
                                    line.text.takeIf { it.isNotBlank() }?.let { OcrResult.Line(it, at, words) }
                                })
                            } else emptyList()
                            OcrResult.Success(text, lines)
                        }
                    } else {
                        OcrResult.Failure(task.exception ?: IllegalStateException("OCR did not complete"))
                    }
                    request.deliver(result)
                }
            }
        } catch (error: Exception) {
            running -= request
            if (closed.get()) {
                request.cancel()
                closeClientWhenIdle()
            } else {
                request.deliver(OcrResult.Failure(error))
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.post {
            running.forEach(Request::cancel)
            closeClientWhenIdle()
        }
    }

    private fun closeClientWhenIdle() {
        if (running.isNotEmpty()) return
        val client = recognizer
        recognizer = null
        client?.close()
    }
}
