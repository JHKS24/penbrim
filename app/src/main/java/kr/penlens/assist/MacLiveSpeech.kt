package kr.penlens.assist

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import kr.penlens.audio.MicCapture
import kr.penlens.audio.PcmFeed
import kr.penlens.audio.PcmQueue
import kr.penlens.audio.PcmResampler
import kr.penlens.audio.PcmSink
import kr.penlens.audio.pcmBytes
import kr.penlens.error.Coded
import kr.penlens.error.ErrorCode
import kr.penlens.error.line

internal class MacLiveSpeech(private val capture: PcmFeed, private val peer: MacPeer) : LiveSpeech {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Session? = null
    override val running get() = current != null

    override fun start(languages: List<String>, listener: LiveSpeech.Listener, hints: List<String>) {
        if (running) return
        val call = Session(listener)
        current = call
        listener.state(LiveSpeech.State.STARTING)
        Thread({ call.run(languages.first()) }, "penbrim-mac-speech").apply { isDaemon = true; start() }
    }

    override fun stop() { current?.stop() }

    private inner class Session(val listener: LiveSpeech.Listener) : PcmSink {
        val queue = PcmQueue(400)
        val connection = ConnectionAttempt()
        @Volatile var error: ErrorCode? = null
        @Volatile var origin = 0L
        @Volatile var connected = false

        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int) =
            pcm(samples, count, sampleRate, SystemClock.elapsedRealtimeNanos())

        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int, firstSampleNanos: Long) {
            queue.offer(samples, count, sampleRate, firstSampleNanos)
        }

        override fun failed(error: IOException) { this.error = ErrorCode.TRN_611; queue.finish() }

        fun stop() {
            queue.finish()
            if (!connected) connection.close()
        }

        fun run(language: String) {
            val result = runCatching {
                connection.use {
                    capture.acquire(this).use {
                        val socket = peer.connect(language, connection)
                        connected = true
                        main.post { listener.state(LiveSpeech.State.LISTENING) }
                        val reader = java.util.concurrent.FutureTask {
                            try {
                                while (true) {
                                    val item = MacPeer.event(socket)
                                    val text = item.optString("text")
                                    when (item.getString("kind")) {
                                        "end" -> break
                                        "partial" -> main.post { listener.partial(text) }
                                        "final" -> {
                                            val start = origin + item.getLong("start")
                                            val end = origin + item.getLong("end")
                                            main.post { listener.final(text, start, end, language) }
                                        }
                                        "error" -> { error = ErrorCode.TRN_631; break }
                                    }
                                }
                            } finally { queue.finish(); socket.abort() }
                        }
                        Thread(reader, "penbrim-mac-replies").apply { isDaemon = true; start() }
                        val downsample = PcmResampler(MicCapture.SAMPLE_RATE, 16000)
                        while (!queue.closed || !queue.empty) {
                            val packet = queue.poll() ?: continue
                            if (origin == 0L) origin = packet.startMillis
                            if (queue.droppedSamples > 0L) { error = ErrorCode.TRN_616; break }
                            socket.binary(downsample.process(packet.samples).pcmBytes())
                        }
                        socket.text("end")
                        reader
                    }.get()
                }
            }
            val failure = result.exceptionOrNull()
            val code = error ?: when {
                failure == null || !connected && queue.closed -> null
                failure is Coded && failure.errorCode == ErrorCode.TRN_630 -> ErrorCode.TRN_630
                connected -> ErrorCode.TRN_632
                else -> ErrorCode.TRN_629
            }
            current = null
            main.post {
                if (code == null) listener.state(LiveSpeech.State.STOPPED)
                else listener.state(LiveSpeech.State.FAILED, code.line())
            }
        }
    }
}
