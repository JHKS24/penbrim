package kr.penlens.ocr

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea

internal object KoreanInk {
    private val model by lazy {
        DigitalInkRecognitionModel.builder(
            checkNotNull(DigitalInkRecognitionModelIdentifier.fromLanguageTag("ko"))
        ).build()
    }
    fun ready(done: (Result<Boolean>) -> Unit) {
        runCatching { RemoteModelManager.getInstance().isModelDownloaded(model) }.fold({ task ->
            task.addOnCompleteListener { done(if (it.isSuccessful) Result.success(it.result)
                else Result.failure(it.exception ?: IllegalStateException())) }
        }, { done(Result.failure(it)) })
    }
    fun download(done: (Result<Unit>) -> Unit) {
        runCatching { RemoteModelManager.getInstance().download(model, DownloadConditions.Builder().build()) }
            .fold({ task ->
                task.addOnCompleteListener { done(if (it.isSuccessful) Result.success(Unit)
                    else Result.failure(it.exception ?: IllegalStateException())) }
            }, { done(Result.failure(it)) })
    }
    fun reinstall(done: (Result<Unit>) -> Unit) {
        runCatching { RemoteModelManager.getInstance().deleteDownloadedModel(model) }.fold({ task ->
            task.addOnCompleteListener { download(done) }
        }, { download(done) })
    }

    fun client() = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).build())

    fun recognize(selection: InkSelection, done: (Result<List<String>>) -> Unit) {
        val setup = runCatching {
            val ink = Ink.builder()
            for (points in selection.strokes) {
                val stroke = Ink.Stroke.builder()
                for (p in points) stroke.addPoint(Ink.Point.create(p.x, p.y))
                ink.addStroke(stroke.build())
            }
            val context = RecognitionContext.builder().setPreContext("").setWritingArea(WritingArea(selection.width, selection.height)).build()
            Triple(DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).build()), ink.build(), context)
        }
        val (client, ink, context) = setup.getOrElse { done(Result.failure(it)); return }
        runCatching { client.recognize(ink, context) }.fold({ task ->
            task.addOnCompleteListener {
                client.close()
                done(if (it.isSuccessful) {
                    Result.success(it.result.candidates.asSequence().map { item -> item.text.trim() }
                        .filter { s -> s.isNotEmpty() }.distinct().take(4).toList())
                } else Result.failure(it.exception ?: IllegalStateException()))
            }
        }, { client.close(); done(Result.failure(it)) })
    }
}
