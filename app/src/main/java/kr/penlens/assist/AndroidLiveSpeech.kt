package kr.penlens.assist

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kr.penlens.audio.MicCapture
import kr.penlens.audio.PcmQueue
import kr.penlens.audio.PcmResampler
import kr.penlens.audio.PcmSink
import kr.penlens.audio.pcmBytes
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorCode
import kr.penlens.error.line

class AndroidLiveSpeech(
    context: Context,
    private val capture: MicCapture,
    private val onlineAllowed: () -> Boolean = { true },
) : LiveSpeech {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var listener: LiveSpeech.Listener? = null
    internal var language = "ko-KR"
        private set
    private var wanted = false
    private var generation = 0
    private var retries = 0
    private var heardText = false
    private var unheardRestarts = 0
    private var session: Session? = null
    private var probing = false
    @Volatile override var running = false
        private set

    override fun start(languages: List<String>, listener: LiveSpeech.Listener, hints: List<String>) = onMain {
        if (running) return@onMain
        this.listener = listener
        if (!capture.permitted) { listener.state(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_610.line()); return@onMain }
        if (!SpeechRecognizerLease.acquire(this)) {
            listener.state(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_617.line()); return@onMain
        }
        language = languages.firstOrNull()?.takeIf { it.isNotBlank() } ?: "ko-KR"
        wanted = true; running = true; retries = 0
        heardText = false; unheardRestarts = 0
        ++generation
        listener.state(LiveSpeech.State.STARTING)
        begin()
    }

    override fun stop() = onMain {
        if (!running || !wanted) return@onMain
        wanted = false
        generation++
        val current = session
        if (current == null) { end(LiveSpeech.State.STOPPED); return@onMain }
        current.finish()
        main.postDelayed({
            if (session === current && !wanted) {
                current.finalText(null)
                end(LiveSpeech.State.STOPPED)
            }
        }, 8_000)
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    private fun begin() {
        if (!wanted) return
        check(session == null)
        val token = generation
        probing = true
        checkAvailability(context, language) { available, probe ->
            probing = false
            if (token != generation || !wanted) {
                runCatching { probe?.destroy() }
                if (!running) SpeechRecognizerLease.release(this)
                return@checkAvailability
            }
            try {
                val onDevice = available == LiveSpeech.Availability.ON_DEVICE
                if (!onDevice && (!onlineAllowed() || !SpeechRecognizer.isRecognitionAvailable(context))) {
                    runCatching { probe?.destroy() }
                    end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_618.line())
                    return@checkAvailability
                }
                val current = Session(onDevice, probe)
                session = current
                current.start()
            } catch (_: Exception) {
                runCatching { probe?.destroy() }
                end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_619.line())
            }
        }
    }

    private fun terminal(current: Session, error: Int? = null) {
        if (session !== current) return
        current.finalText(null)
        current.dispose()
        session = null
        if (!wanted) { end(LiveSpeech.State.STOPPED); return }
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_610.line()); return }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_620.line()); return
            }
            SpeechRecognizer.ERROR_AUDIO -> {
                end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_621.line()); return
            }
        }
        if (error != null && error !in listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) retries++
        if ((current.onDevice && error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED && retries > 1) || retries > 6) {
            end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_622.line())
            return
        }
        val busy = error in listOf(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS, SpeechRecognizer.ERROR_CLIENT)
        val delay = if (error == null) 150L else if (busy) (500L shl retries.coerceAtMost(4)) else (400L shl retries.coerceAtMost(4))
        listener?.state(LiveSpeech.State.RECONNECTING)
        val token = generation
        main.postDelayed({ if (wanted && token == generation) begin() }, delay)
    }

    private fun end(state: LiveSpeech.State, detail: ErrorLine? = null) {
        wanted = false; running = false; generation++
        session?.dispose(); session = null
        if (!probing) SpeechRecognizerLease.release(this)
        listener?.state(state, detail)
    }

    private fun receivedText() {
        heardText = true
        unheardRestarts = 0
        retries = 0
    }

    private inner class Session(val onDevice: Boolean, private var probe: SpeechRecognizer?) : PcmSink, RecognitionListener {
        private val pipe = ParcelFileDescriptor.createPipe()
        private var recognizer: SpeechRecognizer? = null
        private var lease: MicCapture.Lease? = null
        private val queue = PcmQueue(150)
        private val turns = SpeechTurns()
        private var partial = ""
        @Volatile private var disposed = false
        @Volatile private var finishing = false
        private val unheardSamples = AtomicLong()
        @Volatile private var lastWrite = SystemClock.elapsedRealtime()
        private val watchdog = object : Runnable {
            override fun run() {
                if (session !== this@Session || disposed) return
                if (!wanted) return
                if (SystemClock.elapsedRealtime() - lastWrite > 8_000) {
                    end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_623.line())
                } else if (unheardSamples.get() >= MicCapture.SAMPLE_RATE * 8) {
                    if (unheardRestarts >= 3) {
                        end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_623.line())
                    } else {
                        unheardRestarts++
                        terminal(this@Session)
                    }
                } else main.postDelayed(this, 1_000)
            }
        }

        fun start() {
            recognizer = if (onDevice) checkNotNull(probe).also { probe = null } else SpeechRecognizer.createSpeechRecognizer(context)
            recognizer!!.setRecognitionListener(this)
            val request = request(language)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            recognizer!!.startListening(request)
            Thread({ feed() }, "penlens-speech-pipe").apply { isDaemon = true; start() }
        }

        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int) =
            pcm(samples, count, sampleRate, SystemClock.elapsedRealtimeNanos())
        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int, firstSampleNanos: Long) =
            queue.offer(samples, count, sampleRate, firstSampleNanos)
        override fun failed(error: IOException) = onMain {
            if (session === this) end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_611.line())
        }

        private fun feed() {
            if (disposed) return
            val hold = try { capture.acquire(this) }
            catch (_: Exception) {
                onMain { if (!disposed && session === this) end(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_611.line()) }
                return
            }
            val keep = synchronized(this) {
                if (disposed || finishing) false else { lease = hold; true }
            }
            if (!keep) hold.close()
            onMain {
                if (!disposed && !finishing && session === this) {
                    lastWrite = SystemClock.elapsedRealtime()
                    main.postDelayed(watchdog, 1_000)
                    listener?.state(LiveSpeech.State.LISTENING)
                }
            }
            val resampler = PcmResampler(32_000, 16_000)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                    while (!disposed) {
                        val chunk = queue.poll(100)
                        if (chunk != null) {
                            turns.audio(chunk)
                            if (chunk.voiced()) unheardSamples.addAndGet(chunk.samples.size.toLong())
                            output.write(resampler.process(chunk.samples).pcmBytes())
                            lastWrite = SystemClock.elapsedRealtime()
                        } else if (queue.closed) break
                    }
                    if (!disposed) repeat(75) {
                        if (!disposed) { output.write(ByteArray(640)); Thread.sleep(20) }
                    }
                }
            } catch (_: Exception) {
                onMain { if (!disposed && wanted && session === this) terminal(this, SpeechRecognizer.ERROR_AUDIO) }
            }
        }

        fun finish() {
            val hold = synchronized(this) {
                finishing = true
                lease.also { lease = null }
            }
            hold?.close()
            queue.finish()
        }
        fun dispose() {
            if (disposed) return
            disposed = true
            finish(); queue.clear()
            main.removeCallbacks(watchdog)
            runCatching { recognizer?.destroy() }; recognizer = null
            runCatching { probe?.destroy() }; probe = null
            pipe.forEach { runCatching { it.close() } }
        }

        private fun text(bundle: Bundle?) = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
        fun finalText(bundle: Bundle?) {
            val result = text(bundle)?.takeIf { it.isNotEmpty() }
            if (result != null) receivedText()
            val text = result ?: partial
            partial = ""
            if (text.isNotEmpty()) {
                val span = turns.take()
                if (span != null) listener?.final(text, span.startMillis, span.endMillis, language)
                unheardSamples.set(0); retries = 0
            }
            listener?.partial("")
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (session !== this || disposed) return
            val text = text(partialResults) ?: return
            if (text.isNotEmpty()) { unheardSamples.set(0); receivedText(); partial = text }
            listener?.partial(text)
        }
        override fun onSegmentResults(segmentResults: Bundle) {
            if (session === this && !disposed) finalText(segmentResults)
        }
        override fun onResults(results: Bundle?) {
            if (session !== this || disposed) return
            finalText(results)
            terminal(this)
        }
        override fun onEndOfSegmentedSession() { terminal(this) }
        override fun onError(error: Int) { terminal(this, error) }
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        private fun request(language: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)

        private fun matches(available: String, requested: String): Boolean =
            available.equals(requested, true) || available.equals(requested.substringBefore('-'), true)

        private val known = HashMap<String, LiveSpeech.Availability>()

        fun availability(context: Context, language: String, done: (LiveSpeech.Availability) -> Unit) {
            Handler(Looper.getMainLooper()).post {
                val token = Any()
                if (!SpeechRecognizerLease.acquire(token)) {
                    val listening = (SpeechRecognizerLease.holder as? AndroidLiveSpeech)?.takeIf { it.running }?.language
                    done(known[language] ?: when {
                        listening != null && matches(listening, language) -> LiveSpeech.Availability.ON_DEVICE
                        SpeechRecognizer.isRecognitionAvailable(context) -> LiveSpeech.Availability.ONLINE
                        else -> LiveSpeech.Availability.NONE
                    })
                    return@post
                }
                checkAvailability(context, language) { available, recognizer ->
                    runCatching { recognizer?.destroy() }
                    SpeechRecognizerLease.release(token)
                    known[language] = available
                    done(available)
                }
            }
        }

        internal fun checkAvailability(context: Context, language: String, done: (LiveSpeech.Availability, SpeechRecognizer?) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            main.post {
                val fallback = if (SpeechRecognizer.isRecognitionAvailable(context)) LiveSpeech.Availability.ONLINE else LiveSpeech.Availability.NONE
                if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) { done(fallback, null); return@post }
                var recognizer: SpeechRecognizer? = null
                var finished = false
                fun complete(value: LiveSpeech.Availability) {
                    if (finished) return
                    finished = true
                    done(value, recognizer)
                }
                main.postDelayed({ complete(fallback) }, 5_000)
                try {
                    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    recognizer!!.checkRecognitionSupport(request(language), Executor { main.post(it) }, object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            complete(when {
                                support.installedOnDeviceLanguages.any { matches(it, language) } -> LiveSpeech.Availability.ON_DEVICE
                                (support.supportedOnDeviceLanguages + support.pendingOnDeviceLanguages).any { matches(it, language) } -> LiveSpeech.Availability.DOWNLOADABLE
                                else -> fallback
                            })
                        }
                        override fun onError(error: Int) { complete(fallback) }
                    })
                } catch (_: Exception) { complete(fallback) }
            }
        }

        fun download(context: Context, language: String, done: (Boolean, String?) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            availability(context, language) { available ->
                if (available == LiveSpeech.Availability.ON_DEVICE) { done(true, null); return@availability }
                if (available != LiveSpeech.Availability.DOWNLOADABLE) {
                    done(false, "이 기기에서는 해당 음성 모델을 내려받을 수 없어요."); return@availability
                }
                if (android.os.Build.VERSION.SDK_INT < 34) {
                    done(false, "Android 13에서는 앱에서 음성 모델을 내려받을 수 없어요. 기기 설정의 음성 인식에서 언어를 내려받은 뒤 다시 시도해 주세요.")
                    return@availability
                }
                val token = Any()
                if (!SpeechRecognizerLease.acquire(token)) {
                    done(false, "다른 음성 인식이 끝난 뒤 다시 시도해 주세요."); return@availability
                }
                var recognizer: SpeechRecognizer? = null
                var finished = false
                fun complete(ok: Boolean, reason: String?) {
                    if (finished) return
                    finished = true
                    runCatching { recognizer?.destroy() }
                    SpeechRecognizerLease.release(token)
                    done(ok, reason)
                }
                main.postDelayed({ complete(false, "음성 모델 다운로드 확인 시간이 지났어요. 다시 시도해 주세요.") }, 300_000)
                try {
                    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    recognizer!!.triggerModelDownload(request(language), Executor { main.post(it) }, object : ModelDownloadListener {
                        override fun onProgress(completedPercent: Int) {}
                        override fun onSuccess() { complete(true, null) }
                        override fun onScheduled() { complete(true, null) }
                        override fun onError(error: Int) { complete(false, "음성 모델을 내려받지 못했어요. 네트워크와 언어 설정을 확인해 주세요.") }
                    })
                } catch (_: Exception) { complete(false, "음성 모델 다운로드를 시작할 수 없어요.") }
            }
        }
    }
}
