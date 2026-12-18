package kr.penlens.assist

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import kr.penlens.audio.MicCapture
import kr.penlens.audio.PcmChunk
import kr.penlens.audio.PcmFeed
import kr.penlens.audio.PcmQueue
import kr.penlens.audio.PcmResampler
import kr.penlens.audio.PcmSink
import kr.penlens.audio.pcmBytes
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorLog
import kr.penlens.error.ErrorText

class OpenAiLiveSpeech internal constructor(
    private val capture: PcmFeed,
    private val key: () -> String?,
    private val post: (() -> Unit) -> Unit,
    private val connect: (String) -> WebSocketClient,
    private val now: () -> Long,
    private val cancellableConnect: ((String, ConnectionAttempt) -> WebSocketClient)? = null,
    private val turnDeadlineMillis: Long = 30_000,
) : LiveSpeech {
    constructor(capture: MicCapture, key: () -> String?) : this(capture, key, ::speechMain,
        { token -> WebSocketClient.connect(URI("wss://api.openai.com/v1/realtime?intent=transcription"), mapOf("Authorization" to "Bearer $token")) }, ::speechNow, { token, attempt -> WebSocketClient.connect(URI("wss://api.openai.com/v1/realtime?intent=transcription"), mapOf("Authorization" to "Bearer $token"), attempt = attempt) })

    @Volatile private var current: Run? = null
    override val running get() = current != null

    @Synchronized override fun start(languages: List<String>, listener: LiveSpeech.Listener, hints: List<String>) {
        if (current != null) return
        if (!capture.permitted) { post { listener.state(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_610.line()) }; return }
        val run = Run(languages.map { it.substringBefore('-').lowercase(Locale.ROOT) }.filter { it.isNotBlank() }.distinct().ifEmpty { listOf("ko") }, listener, keywords(hints))
        current = run
        post { listener.state(LiveSpeech.State.STARTING) }
        Thread({ run.work() }, "penlens-live-openai").apply { isDaemon = true; start() }
    }

    override fun stop() { current?.stop() }
    override fun hint(words: List<String>) { current?.hints = keywords(words) }

    private class Turn(val start: Long, var end: Long) {
        var id: String? = null
        var text = ""
        var finished = false
        var ordinal = -1L
        var committedAt = 0L
        var resolved = false
    }
    private class Fatal(val state: LiveSpeech.State, val detail: ErrorLine) : IOException()
    private class ProgressProblem(line: ErrorLine) : CodedIOException(line)
    private class NetworkEvent(val message: WebSocketClient.Message)

    private inner class Run(val languages: List<String>, val listener: LiveSpeech.Listener, initialHints: List<String>) : PcmSink {
        private val audio = PcmQueue(1500)
        @Volatile var hints = initialHints
        @Volatile private var stopping = false
        @Volatile private var stoppedAt = Long.MAX_VALUE
        @Volatile private var lease: Closeable? = null
        @Volatile private var socket: WebSocketClient? = null
        @Volatile private var writingAt = Long.MAX_VALUE
        @Volatile private var captureError: IOException? = null
        private var active: Turn? = null
        private val pending = ArrayDeque<Turn>()
        private val items = mutableMapOf<String, Turn>()
        private val completed = LinkedHashSet<String>()
        private var displayed: Turn? = null
        private var ordinal = 0L
        private var displayedOrdinal = -1L
        private var lastBound: String? = null
        private val acknowledgements = linkedMapOf<String, String?>()
        private val early = mutableMapOf<String, MutableList<JSONObject>>()
        @Volatile private var earlyBytes = 0L
        private val incomingBytes = java.util.concurrent.atomic.AtomicLong()
        @Volatile private var connecting: ConnectionAttempt? = null
        private val terminated = java.util.concurrent.atomic.AtomicBoolean()
        private fun terminal(state: LiveSpeech.State, detail: ErrorLine?) {
            if (!terminated.compareAndSet(false, true)) return
            post {
                synchronized(this@OpenAiLiveSpeech) { if (current === this) current = null }
                listener.state(state, detail)
            }
        }

        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int) = pcm(samples, count, sampleRate, now() * 1_000_000)
        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int, firstSampleNanos: Long) = audio.offer(samples, count, sampleRate, firstSampleNanos)
        override fun failed(error: IOException) { captureError = error }
        fun stop() {
            val (attempt, closing) = synchronized(this) {
                if (stopping) return
                stoppedAt = now(); stopping = true
                (connecting to lease).also { lease = null }
            }
            attempt?.close()
            audio.finish()
            Thread({ closing?.close() }, "speech-release").apply { isDaemon = true; start() }
        }

        fun work() {
            var result = LiveSpeech.State.STOPPED
            var detail: ErrorLine? = null
            val guard = Executors.newSingleThreadScheduledExecutor { Thread(it, "penlens-speech-timeout").apply { isDaemon = true } }
            guard.scheduleAtFixedRate({
                if (now() - writingAt > 10_000 || (stopping && now() - stoppedAt > 10_000)) {
                    connecting?.close(); socket?.abort()
                    if (stopping) terminal(LiveSpeech.State.STOPPED, ErrorCode.TRN_616.line())
                }
            }, 1, 1, TimeUnit.SECONDS)
            try {
                if (stopping) return
                try { lease = capture.acquire(this) }
                catch (_: Exception) { throw Fatal(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_611.line()) }
                if (stopping) { lease?.close(); lease = null; if (audio.empty) return }
                var failures = 0
                while (true) {
                    if (pending.any { !it.resolved && now() - it.committedAt >= turnDeadlineMillis })
                        throw ProgressProblem(ErrorCode.TRN_507.line())
                    if (captureError != null) throw Fatal(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_611.line())
                    val token = key()?.trim()?.takeIf { it.isNotEmpty() } ?: throw Fatal(LiveSpeech.State.FAILED, ErrorCode.TRN_612.line())
                    var connectionProblem: ErrorLine? = null
                    try {
                        val attempt = ConnectionAttempt()
                        synchronized(this) {
                            if (!stopping) connecting = attempt
                        }
                        if (stopping) { attempt.close(); break }
                        val connection = cancellableConnect?.invoke(token, attempt) ?: connect(token)
                        val accepted = synchronized(this) {
                            connecting = null
                            if (stopping || terminated.get()) false else { socket = connection; true }
                        }
                        if (!accepted) { connection.abort(); break }
                        connected(connection)
                        break
                    } catch (e: Fatal) { throw e }
                    catch (e: ProgressProblem) { connectionProblem = ErrorText.of(e) }
                    catch (e: WebSocketClient.UpgradeException) {
                        if (e.status == 401 || e.status == 403) throw Fatal(LiveSpeech.State.FAILED, ErrorCode.TRN_612.line())
                        if (e.status in 400..499 && e.status != 429) throw Fatal(LiveSpeech.State.FAILED, ErrorCode.TRN_613.line())
                    } catch (e: Exception) {
                        ErrorLog.swallowed(e, "OpenAiLiveSpeech.connect")
                    } finally {
                        connecting?.close(); connecting = null
                        socket?.abort(); socket = null
                    }
                    finishKnownTurns()
                    if (stopping) break
                    post { if (!terminated.get()) listener.state(LiveSpeech.State.RECONNECTING, connectionProblem) }
                    val until = now() + minOf(8_000L, 400L shl failures.coerceAtMost(5))
                    failures++
                    while (!stopping && now() < until) Thread.sleep(50)
                    if (stopping) break
                }
            } catch (e: Fatal) { result = e.state; detail = e.detail }
            catch (_: Exception) { result = LiveSpeech.State.FAILED; detail = ErrorCode.TRN_615.line() }
            finally {
                lease?.close(); lease = null
                audio.finish(); audio.clear()
                socket?.abort(); socket = null
                guard.shutdownNow()
                finishKnownTurns()
                val state = result
                val reason = detail
                terminal(state, reason)
            }
        }

        private fun send(connection: WebSocketClient, message: JSONObject) {
            writingAt = now()
            try { connection.text(message.toString()) }
            finally { writingAt = Long.MAX_VALUE }
        }

        private fun connected(connection: WebSocketClient) {
            incomingBytes.set(0)
            val events = ArrayBlockingQueue<NetworkEvent>(256)
            val readError = AtomicReference<Exception?>()
            val reader = Thread({
                try {
                    while (true) {
                        val message = connection.read()
                        val bytes = when (message) {
                            is WebSocketClient.Message.Text -> message.text.toByteArray(Charsets.UTF_8).size
                            is WebSocketClient.Message.Binary -> message.bytes.size
                            else -> 128
                        }
                        if (incomingBytes.addAndGet(bytes.toLong()) + earlyBytes > 8L * 1024 * 1024) throw ProgressProblem(ErrorCode.TRN_508.line())
                        if (!events.offer(NetworkEvent(message))) throw CodedIOException(ErrorCode.TRN_580)
                        if (message is WebSocketClient.Message.Closed) break
                    }
                } catch (e: Exception) { readError.set(e); connection.abort() }
            }, "penlens-openai-events").apply { isDaemon = true; start() }
            var sentBytes = 0L
            try {
                var sentHints = hints
                var update = 0
                var waitingHint: String? = null
                var canUpdateHints = true
                send(connection, configuration(languages, sentHints, "initial"))
                val opened = now()
                var ready = false
                var lastReceived = now()
                var lastPing = now()
                val resampler = PcmResampler(32_000, 24_000)
                val batch = ByteArrayOutputStream()
                val preRoll = ArrayDeque<PcmChunk>()
                var lastAudioEnd: Long? = null
                var turnBytes = 0
                fun flush() {
                    if (batch.size() == 0) return
                    send(connection, JSONObject().put("type", "input_audio_buffer.append")
                        .put("audio", Base64.getEncoder().encodeToString(batch.toByteArray())))
                    sentBytes += batch.size()
                    if (sentBytes >= 1_440_000) { kr.penlens.provider.ApiUsage.shared?.addAudio(LIVE_MODEL, sentBytes / 48_000.0); sentBytes = 0 }
                    batch.reset()
                }
                fun append(chunk: PcmChunk) {
                    val bytes = resampler.process(chunk.samples).pcmBytes()
                    batch.write(bytes)
                    turnBytes += bytes.size
                    if (batch.size() >= 4_800) flush()
                }
                fun commit() {
                    val turn = active ?: return
                    if (turnBytes < 4_800) batch.write(ByteArray(4_800 - turnBytes))
                    flush()
                    turnBytes = 0
                    if (pending.size >= 32) throw ProgressProblem(ErrorCode.TRN_509.line())
                    turn.ordinal = ordinal++; turn.committedAt = now()
                    pending.addLast(turn)
                    active = null
                    send(connection, JSONObject().put("type", "input_audio_buffer.commit"))
                }
                while (true) {
                    if (pending.any { !it.resolved && now() - it.committedAt >= turnDeadlineMillis })
                        throw ProgressProblem(ErrorCode.TRN_507.line())
                    if (captureError != null) throw Fatal(LiveSpeech.State.UNAVAILABLE, ErrorCode.TRN_611.line())
                    if (stopping && now() - stoppedAt > 10_000) break
                    var event = events.poll()
                    while (event != null) {
                        lastReceived = now()
                        val message = event.message
                        incomingBytes.addAndGet(-when (message) {
                            is WebSocketClient.Message.Text -> message.text.toByteArray(Charsets.UTF_8).size.toLong()
                            is WebSocketClient.Message.Binary -> message.bytes.size.toLong()
                            else -> 128L
                        })
                        when (message) {
                            is WebSocketClient.Message.Closed -> throw CodedIOException(ErrorCode.TRN_581)
                            is WebSocketClient.Message.Text -> {
                                val json = JSONObject(message.text)
                                when (json.optString("type")) {
                                    "session.updated" -> {
                                        if (!ready) { ready = true; post { listener.state(LiveSpeech.State.LISTENING) } }
                                        waitingHint = null
                                    }
                                    "error" -> {
                                        val error = json.optJSONObject("error") ?: json
                                        val code = error.optString("code")
                                        val status = error.optInt("status", error.optInt("status_code", json.optInt("status", json.optInt("status_code", 0))))
                                        if (status == 401 || status == 403 || error.optString("type") == "authentication_error" || code in listOf("401", "403", "invalid_api_key", "authentication_error", "permission_denied", "insufficient_permissions"))
                                            throw Fatal(LiveSpeech.State.FAILED, ErrorCode.TRN_612.line())
                                        if (ready && waitingHint != null && (error.optString("event_id").isEmpty() || error.optString("event_id") == waitingHint)) {
                                            canUpdateHints = false; waitingHint = null
                                        } else if (code in listOf("server_error", "rate_limit_exceeded")) throw CodedIOException(ErrorCode.TRN_582)
                                        else throw Fatal(LiveSpeech.State.FAILED, ErrorCode.TRN_614.line())
                                    }
                                    else -> transcript(json)
                                }
                            }
                            else -> Unit
                        }
                        event = events.poll()
                    }
                    readError.get()?.let { throw it }
                    if (!ready) {
                        if (now() - opened > 10_000) throw CodedIOException(ErrorCode.TRN_583)
                        Thread.sleep(10); continue
                    }
                    if (canUpdateHints && waitingHint == null && hints != sentHints) {
                        sentHints = hints
                        waitingHint = "hints-${++update}"
                        send(connection, configuration(languages, sentHints, waitingHint))
                    }
                    val chunk = audio.poll(20)
                    if (chunk != null) {
                        if (lastAudioEnd != null && chunk.startMillis - lastAudioEnd!! > 100) { commit(); preRoll.clear() }
                        lastAudioEnd = chunk.endMillis
                        val voiced = chunk.voiced()
                        if (active == null && voiced) {
                            active = Turn(chunk.startMillis, chunk.endMillis)
                            preRoll.forEach(::append); preRoll.clear()
                        }
                        val turn = active
                        if (turn != null) {
                            append(chunk)
                            if (voiced) turn.end = chunk.endMillis
                            if (chunk.endMillis - turn.end >= 700 || chunk.endMillis - turn.start >= 12_000) commit()
                        } else {
                            preRoll.addLast(chunk)
                            if (preRoll.size > 10) preRoll.removeFirst()
                        }
                    } else if (stopping && audio.empty) {
                        commit()
                        if (pending.isEmpty()) break
                    }
                    if (now() - lastPing > 10_000) {
                        writingAt = now()
                        try { connection.ping() } finally { writingAt = Long.MAX_VALUE }
                        lastPing = now()
                    }
                    if (now() - lastReceived > 30_000) throw CodedIOException(ErrorCode.TRN_584)
                }
                writingAt = now()
                try { connection.close() } finally { writingAt = Long.MAX_VALUE }
            } finally {
                if (sentBytes > 0) kr.penlens.provider.ApiUsage.shared?.addAudio(LIVE_MODEL, sentBytes / 48_000.0)
                connection.abort()
                reader.join(1_000)
            }
        }

        private fun transcript(event: JSONObject) {
            val type = event.optString("type")
            if (type !in listOf("input_audio_buffer.committed", "conversation.item.input_audio_transcription.delta",
                    "conversation.item.input_audio_transcription.completed", "conversation.item.input_audio_transcription.failed")) return
            val id = event.optString("item_id")
            if (id.isEmpty() || id in completed) return
            if (type == "input_audio_buffer.committed") {
                if (id in items || id in acknowledgements) return
                acknowledgements[id] = event.optString("previous_item_id").takeIf { it.isNotEmpty() && it != "null" }
                while (true) {
                    val ack = acknowledgements.entries.firstOrNull { it.value == lastBound } ?: break
                    val turn = pending.firstOrNull { it.id == null } ?: break
                    turn.id = ack.key; items[ack.key] = turn; lastBound = ack.key
                    acknowledgements.remove(ack.key)
                    early.remove(ack.key)?.forEach { saved ->
                        earlyBytes -= saved.toString().toByteArray(Charsets.UTF_8).size
                        transcript(saved)
                    }
                }
                if (acknowledgements.size > 32) throw ProgressProblem(ErrorCode.TRN_510.line())
                return
            }
            val turn = items[id] ?: run {
                if (early.values.sumOf { it.size } >= 256 || earlyBytes + event.toString().toByteArray(Charsets.UTF_8).size > 8L * 1024 * 1024)
                    throw ProgressProblem(ErrorCode.TRN_508.line())
                early.getOrPut(id) { mutableListOf() }.add(event)
                earlyBytes += event.toString().toByteArray(Charsets.UTF_8).size
                return
            }
            if (turn.resolved) return
            when (type) {
                "conversation.item.input_audio_transcription.delta" -> {
                    val delta = event.optString("delta")
                    if ((turn.text + delta).toByteArray(Charsets.UTF_8).size > 256 * 1024) throw ProgressProblem(ErrorCode.TRN_511.line())
                    turn.text += delta
                    if (turn.ordinal >= displayedOrdinal) {
                        displayed = turn; displayedOrdinal = turn.ordinal
                        val text = turn.text.trim()
                        post { if (!terminated.get()) listener.partial(text) }
                    }
                }
                "conversation.item.input_audio_transcription.completed" -> {
                    val text = if (event.has("transcript")) event.optString("transcript").trim() else turn.text.trim()
                    if (text.toByteArray(Charsets.UTF_8).size > 256 * 1024) throw ProgressProblem(ErrorCode.TRN_511.line())
                    finishTurn(turn, text)
                }
                "conversation.item.input_audio_transcription.failed" -> {
                    finishTurn(turn, turn.text.trim())
                    throw ProgressProblem(ErrorCode.TRN_512.line())
                }
            }
        }

        private fun remember(id: String) {
            completed.add(id)
            if (completed.size > 256) completed.remove(completed.first())
            items.remove(id)
        }

        private fun finishTurn(turn: Turn, text: String) {
            if (turn.resolved) return
            turn.text = text
            turn.resolved = true
            while (pending.firstOrNull()?.resolved == true) {
                val next = pending.removeFirst()
                next.finished = true
                next.id?.let(::remember)
                val span = SpeechSpan(next.start, next.end)
                if (next.text.isNotEmpty()) post { listener.final(next.text, span.startMillis, span.endMillis, null) }
                if (displayed === next) { displayed = null; post { if (!terminated.get()) listener.partial("") } }
            }
        }

        private fun finishKnownTurns() {
            active?.let { it.ordinal = ordinal++; pending.addLast(it) }
            for (turn in pending.toList()) if (!turn.resolved) finishTurn(turn, turn.text.trim())
            active = null; pending.clear(); items.clear(); completed.clear()
            acknowledgements.clear(); early.clear(); earlyBytes = 0; lastBound = null
        }
    }

    companion object {
        internal const val LIVE_MODEL = "gpt-live-transcribe"
        internal fun keywords(words: List<String>): List<String> = words.map { it.replace(Regex("[<>\\r\\n]"), " ").trim() }
            .filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }.take(50)

        internal fun configuration(languages: List<String>, hints: List<String>, eventId: String): JSONObject = JSONObject()
            .put("type", "session.update").put("event_id", eventId)
            .put("session", JSONObject().put("type", "transcription").put("audio", JSONObject().put("input", JSONObject()
                .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
                .put("transcription", JSONObject().put("model", LIVE_MODEL).put("languages", JSONArray(languages))
                    .put("keywords", JSONArray(hints)).put("prompt", "A university lecture in Korean with English technical terms.").put("delay", "low"))
                .put("turn_detection", JSONObject.NULL))))
    }
}
