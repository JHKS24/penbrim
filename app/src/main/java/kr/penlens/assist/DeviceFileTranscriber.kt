package kr.penlens.assist

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kr.penlens.audio.FilePcmDecoder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DeviceFileTranscriber(context: Context) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    data class Segment(val startMillis: Long, val endMillis: Long, val text: String)
    data class Result(val language: String, val segments: List<Segment>) {
        fun text(): String = segments.joinToString("\n\n") { TranscriptText.paragraph(it.startMillis, it.text) }
    }
    interface Job { fun cancel() }
    data class FeedMetrics(val audioMillis: Long, val wallMillis: Long, val blockedWriteMillis: Long)
    @Volatile var lastFeedMetrics: FeedMetrics? = null
        private set
    fun availability(language: String, done: (LiveSpeech.Availability) -> Unit) = AndroidLiveSpeech.availability(context, language, done)
    fun download(language: String, done: (Boolean, String?) -> Unit) = AndroidLiveSpeech.download(context, language, done)
    fun start(audio: File, language: String, progress: (processedMillis: Long, totalMillis: Long) -> Unit,
              done: (kotlin.Result<Result>) -> Unit): Job {
        val task = Task(audio, language, progress, done)
        main.post { task.start() }
        return task
    }

    private inner class Task(val audio: File, val language: String, val progress: (Long, Long) -> Unit,
                             val done: (kotlin.Result<Result>) -> Unit) : Job, RecognitionListener {
        private val closed = AtomicBoolean()
        private val samples = AtomicLong()
        private val offeredSamples = AtomicLong()
        @Volatile private var total = 0L
        @Volatile private var lastActivity = SystemClock.elapsedRealtime()
        @Volatile private var inputEnded = false
        private var recognizer: SpeechRecognizer? = null
        private var probing = false
        private var pipe: Array<ParcelFileDescriptor>? = null
        private val segments = mutableListOf<Segment>()
        private var textLength = 0
        private var hasSegments = false
        private val watchdog = object : Runnable {
            override fun run() {
                if (closed.get()) return
                if (SystemClock.elapsedRealtime() - lastActivity > 30_000) finish(kotlin.Result.failure(IOException("기기 음성 인식기가 녹음에 응답하지 않아요.")))
                else main.postDelayed(this, 1000)
            }
        }
        fun start() {
            if (closed.get()) return
            if (language !in listOf("ko-KR", "en-US")) { fail("한국어 또는 영어를 선택해 주세요."); return }
            if (android.os.Build.VERSION.SDK_INT < 34) { fail("기기에서 녹음 파일을 전사하려면 Android 14 이상이 필요해요. 맥이나 OpenAI로 전사해 주세요."); return }
            if (!audio.isFile) { fail("녹음 파일이 없어요."); return }
            if (!SpeechRecognizerLease.acquire(this)) { fail("다른 음성 인식이 사용 중이에요. 받아쓰기나 강의 듣기를 멈춘 뒤 다시 시도해 주세요."); return }
            probing = true
            AndroidLiveSpeech.checkAvailability(context, language) { available, probe ->
                probing = false
                if (closed.get()) { probe?.destroy(); SpeechRecognizerLease.release(this); return@checkAvailability }
                if (available != LiveSpeech.Availability.ON_DEVICE || probe == null) {
                    probe?.destroy(); fail(if (language == "ko-KR") "이 기기에 한국어 음성 모델이 없어요." else "이 기기에 영어 음성 모델이 없어요.")
                    return@checkAvailability
                }
                recognizer = probe
                try {
                    val descriptors = ParcelFileDescriptor.createPipe(); pipe = descriptors
                    probe.setRecognitionListener(this)
                    probe.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        .putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, descriptors[0])
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE))
                    lastActivity = SystemClock.elapsedRealtime(); main.postDelayed(watchdog, 1000)
                    Thread({ feed(descriptors[1]) }, "penlens-file-speech").apply { isDaemon = true; start() }
                } catch (e: Exception) { finish(kotlin.Result.failure(IOException("기기 전사를 시작하지 못했어요.", e))) }
            }
        }
        private fun feed(writeEnd: ParcelFileDescriptor) {
            val began = SystemClock.elapsedRealtime(); var blocked = 0L; var lastReport = 0L
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                    FilePcmDecoder.decode(audio, closed::get, { total = it }) { mono ->
                        if (!closed.get()) {
                            val bytes = ByteArray(mono.size * 2)
                            mono.forEachIndexed { i, v -> bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v.toInt() shr 8).toByte() }
                            val before = SystemClock.elapsedRealtime()
                            offeredSamples.addAndGet(mono.size.toLong())
                            out.write(bytes)
                            val now = SystemClock.elapsedRealtime(); blocked += now - before
                            samples.addAndGet(mono.size.toLong()); lastActivity = now
                            if (now - lastReport >= 100) {
                                lastReport = now; val position = samples.get() / 16
                                main.post { if (!closed.get()) progress(position, total) }
                            }
                        }
                    }
                    inputEnded = true
                }
                lastFeedMetrics = FeedMetrics(samples.get() / 16, SystemClock.elapsedRealtime() - began, blocked)
                main.post { if (!closed.get()) progress(samples.get() / 16, total) }
            } catch (e: Exception) {
                main.post { if (!closed.get()) finish(kotlin.Result.failure(IOException("녹음을 기기 음성 인식기에 전달하지 못했어요.", e))) }
            }
        }
        override fun cancel() { main.post { finish(kotlin.Result.failure(CancellationException("기기 전사를 취소했어요."))) } }
        private fun fail(message: String) = finish(kotlin.Result.failure(IOException(message)))
        private fun finish(result: kotlin.Result<Result>) {
            if (!closed.compareAndSet(false, true)) return
            main.removeCallbacks(watchdog)
            pipe?.forEach { runCatching { it.close() } }; pipe = null
            runCatching { recognizer?.destroy() }; recognizer = null
            if (!probing) SpeechRecognizerLease.release(this)
            done(result)
        }
        private fun append(bundle: Bundle?) {
            val text = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty() || closed.get()) return
            if (segments.size >= 20000 || text.length > 16000 || textLength + text.length > 1_000_000) { fail("전사 결과가 너무 길어요."); return }
            if (android.os.Build.VERSION.SDK_INT < 34) { fail("기기에서 녹음 파일을 전사하려면 Android 14 이상이 필요해요."); return }
            val parts = bundle?.getParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java)
            if (parts.isNullOrEmpty()) {
                fail("이 기기의 음성 인식기가 녹음의 시간 정보를 제공하지 않아요."); return
            }
            val offsets = parts.map { it.timestampMillis }
            val start = offsets.first()
            val lastWord = offsets.last()
            val previous = segments.lastOrNull()
            if (offsets.any { it < 0 || it > offeredSamples.get() / 16 } ||
                offsets.zipWithNext().any { (a, b) -> b < a } ||
                (previous != null && (start <= previous.startMillis || start < previous.endMillis))) {
                fail("기기 음성 인식기가 녹음의 시간 정보를 올바르게 돌려주지 않았어요."); return
            }
            if (previous != null) segments[segments.lastIndex] = previous.copy(endMillis = start)
            segments += Segment(start, lastWord, text)
            textLength += text.length; lastActivity = SystemClock.elapsedRealtime()
        }
        private fun complete() {
            if (!inputEnded) { fail("이 기기의 음성 인식기가 파일 전사를 끝까지 처리하지 못했어요."); return }
            if (segments.isEmpty()) fail("녹음에서 알아들을 수 있는 말을 찾지 못했어요.")
            else {
                segments[segments.lastIndex] = segments.last().copy(endMillis = samples.get() / 16)
                finish(kotlin.Result.success(Result(language, segments.toList())))
            }
        }
        override fun onSegmentResults(segmentResults: Bundle) { hasSegments = true; append(segmentResults) }
        override fun onResults(results: Bundle?) { if (!hasSegments) append(results); complete() }
        override fun onEndOfSegmentedSession() = complete()
        override fun onError(error: Int) = fail(when (error) {
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "다른 음성 인식이 사용 중이에요. 끝난 뒤 다시 시도해 주세요."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> if (language == "ko-KR") "이 기기에 한국어 음성 모델이 없어요." else "이 기기에 영어 음성 모델이 없어요."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "음성 인식 권한이 필요해요. 앱 권한을 확인해 주세요."
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "녹음에서 알아들을 수 있는 말을 찾지 못했어요."
            else -> "기기 전사를 마치지 못했어요. (음성 인식 오류 $error)"
        })
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
