package kr.penlens.storage

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kr.penlens.audio.MicCapture
import kr.penlens.audio.PcmChunk
import kr.penlens.audio.PcmQueue
import kr.penlens.audio.PcmSink
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

class LocalRecorder(private val context: Context) {
    enum class Outcome { COMPLETE, PARTIAL, FAILED }
    data class SessionResult(val sessionId: String, val outcome: Outcome, val file: File?, val raw: File?,
        val error: IOException?, val samples: Long, val durationMillis: Long)
    class StartRequest internal constructor(val sessionId: String, private val stop: () -> Unit, private val detailed: ((SessionResult) -> Unit) -> Boolean) : java.io.Closeable {
        override fun close() = stop()
        fun cancel() = close()
        fun stopDetailed(done: (SessionResult) -> Unit = {}): Boolean = detailed(done)
    }
    private class Run(val id: String, var source: File, var target: File, val onFailure: (IOException) -> Unit) {
        @Volatile var encoding: Encoding? = null
        @Volatile var lease: MicCapture.Lease? = null
        @Volatile var cancelled = false
        @Volatile var published = false
        @Volatile var asyncStart = false
        @Volatile var power: kr.penlens.audio.RecordingPower? = null
        val initialized = CountDownLatch(1)
        val callbackDone = CountDownLatch(1)
        val callbacks = mutableListOf<(SessionResult) -> Unit>()
        var result: SessionResult? = null
        val delivered = java.util.concurrent.atomic.AtomicBoolean()
        val failureSent = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile var error: IOException? = null
        fun fail(error: IOException) {
            synchronized(this) { if (this.error == null) this.error = error }
            if ((published || asyncStart) && failureSent.compareAndSet(false, true)) Handler(Looper.getMainLooper()).post { onFailure(this.error!!) }
        }
    }
    private val capture = MicCapture.get(context)
    private val main = Handler(Looper.getMainLooper())
    private var active: Run? = null
    private var lastStopping: Run? = null
    val currentFile: File? @Synchronized get() = active?.takeIf { it.published && !it.cancelled }?.target
    val currentStream: File? @Synchronized get() = active?.takeIf { it.published && !it.cancelled }?.source
    @Volatile var since: Long? = null
        private set

    private fun allocate(notebookId: String, onFailure: (IOException) -> Unit): Run = synchronized(this) {
        check(active == null) { "A recording is already running" }
        val folder = File(context.filesDir, "recordings/$notebookId")
        val stamp = System.currentTimeMillis()
        val run = Run(java.util.UUID.randomUUID().toString(), File(folder, "$stamp.aac"), File(folder, "$stamp.m4a"), onFailure)
        val owner = Any()
        reservations[run] = owner
        active = run
        kr.penlens.audio.RecordingSessions.register(owner, run.id, { run.fail(it) }) { stopRun(run) }
        run
    }

    fun start(notebookId: String, onFailure: (IOException) -> Unit = {}) {
        val run = allocate(notebookId, onFailure)
        initialize(run)
        run.error?.let { throw it }
    }

    fun startAsync(notebookId: String, onStarted: (StartRequest) -> Unit = {},
        onFailure: (IOException) -> Unit = {}): StartRequest {
        val run = allocate(notebookId, onFailure)
        run.asyncStart = true
        val request = StartRequest(run.id, { stopRun(run) }, { done -> stopRun(run, done) })
        kr.penlens.audio.RecordingSessions.workers.execute {
            initialize(run)
            if (run.error != null) run.fail(run.error!!)
            else main.post { if (synchronized(this) { active === run && !run.cancelled && run.published }) onStarted(request) }
        }
        return request
    }

    private fun initialize(run: Run) {
        val startup = kr.penlens.audio.RecordingSessions.timer.schedule({
            if (!run.published && !run.cancelled) {
                run.fail(CodedIOException(ErrorCode.TRN_521)); stopRun(run)
            }
        }, 10, TimeUnit.SECONDS)
        try {
            kr.penlens.audio.RecordingRuntime.begin(context, run.id)
            if (run.cancelled) throw CodedIOException(ErrorCode.TRN_522)
            val folder = run.source.parentFile!!
            if (!folder.isDirectory && !folder.mkdirs()) throw CodedIOException(ErrorCode.TRN_523)
            var stamp = run.source.nameWithoutExtension.toLong()
            val owner = reservations.getValue(run)
            while (true) {
                val source = File(folder, "$stamp.aac")
                if (!source.exists() && !File(folder, "$stamp.m4a").exists() && kr.penlens.audio.RecordingSessions.reserve(source, owner)) {
                    run.source = source; run.target = File(folder, "$stamp.m4a"); break
                }
                stamp++
            }
            run.power = kr.penlens.audio.RecordingPower(context) {
                run.fail(CodedIOException(ErrorCode.TRN_524)); stopRun(run)
            }
            if (run.cancelled) throw CodedIOException(ErrorCode.TRN_522)
            val encoding = Encoding(run.source, { error -> run.fail(error); stopRun(run) }, run.id) { run.power?.progress() }
            run.encoding = encoding
            val hold = capture.acquire(encoding)
            run.lease = hold
            if (run.cancelled) throw CodedIOException(ErrorCode.TRN_522)
            encoding.failure?.let { throw it }
            synchronized(this) {
                if (active !== run || run.cancelled) throw CodedIOException(ErrorCode.TRN_522)
                since = encoding.firstSampleNanos / 1_000_000
                run.published = true
            }
            run.power?.recording()
            kr.penlens.audio.RecordingRuntime.phase(run.id, "RECORDING")
            encoding.started()
        } catch (e: Exception) {
            run.error = run.error ?: CodedIOException(ErrorCode.TRN_525, cause = e)
            synchronized(this) { if (active === run) { active = null; since = null } }
            if (!run.cancelled) stopRun(run)
        } finally { startup.cancel(false); run.initialized.countDown() }
    }

    fun stop(saved: (File?) -> Unit = {}): Boolean = stopDetailed { result ->
        saved(result.file.takeIf { result.outcome == Outcome.COMPLETE })
    }
    fun stopDetailed(done: (SessionResult) -> Unit = {}): Boolean {
        val run = synchronized(this) { active ?: lastStopping } ?: return false
        return stopRun(run, done)
    }
    private fun stopRun(run: Run, done: (SessionResult) -> Unit = {}): Boolean {
        synchronized(run) {
            run.result?.let { result -> kr.penlens.audio.RecordingSessions.workers.execute { done(result) }; return true }
            run.callbacks += done
            if (run.cancelled) return true
            run.cancelled = true
        }
        synchronized(this) { lastStopping = run }
        synchronized(this) { if (active === run) { active = null; since = null } }
        val owner = reservations[run] ?: return false
        kr.penlens.audio.RecordingSessions.draining(owner)
        run.power?.draining()
        kr.penlens.audio.RecordingRuntime.phase(run.id, "DRAINING")
        val terminalDeadline = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>()
        fun deliver(result: SessionResult) {
            if (!run.delivered.compareAndSet(false, true)) return
            terminalDeadline.get()?.cancel(false)
            result.error?.let(run::fail)
            run.power?.close()
            kr.penlens.audio.RecordingRuntime.phase(run.id, result.outcome.name,
                if (result.error == null) "STOP" else "AUDIO_FAILURE", result.outcome == Outcome.COMPLETE)
            kr.penlens.audio.RecordingSessions.audioFinished(owner)
            try {
                val callbacks = synchronized(run) {
                    run.result = result
                    run.callbacks.toList().also { run.callbacks.clear() }
                }
                callbacks.forEach { callback -> runCatching { callback(result) } }
            } finally { run.callbackDone.countDown() }
        }
        val timeout = kr.penlens.audio.RecordingSessions.timer.schedule({
            val error = CodedIOException(ErrorCode.TRN_526)
            kr.penlens.audio.RecordingSessions.workers.execute { deliver(SessionResult(run.id, Outcome.PARTIAL, null, run.source, run.error ?: error,
                run.encoding?.submittedSamples ?: 0, (run.encoding?.submittedSamples ?: 0) * 1000 / SAMPLE_RATE)) }
        }, 15, TimeUnit.SECONDS)
        terminalDeadline.set(timeout)
        kr.penlens.audio.RecordingSessions.workers.execute {
            try {
                run.initialized.await()
                run.lease?.close()
                run.encoding?.finish()
                run.encoding?.done?.await()
                val encoding = run.encoding
                val error = run.error ?: encoding?.failure
                if (error != null) run.fail(error)
                if (!run.delivered.get()) {
                    val audio = kr.penlens.assist.AdtsIndex(run.source).apply { refresh() }
                    val duration = audio.millisAt(audio.count)
                    val mux = runCatching { AacMuxer.finish(run.source, run.target) }
                    val file = mux.getOrNull()
                    val problem = error ?: mux.exceptionOrNull()?.let { CodedIOException(ErrorCode.TRN_527, cause = it) }
                    if (problem != null) run.fail(problem)
                    val outcome = if (file != null && problem == null && run.published) Outcome.COMPLETE
                        else if (run.source.length() > 0) Outcome.PARTIAL else Outcome.FAILED
                    if (file != null) kr.penlens.assist.RecordingTimeline.recover(file, duration)
                    deliver(SessionResult(run.id, outcome, file, run.source.takeIf { it.exists() }, problem,
                        encoding?.submittedSamples ?: 0, duration))
                    if (outcome == Outcome.COMPLETE && synchronized(run) { run.result?.outcome == Outcome.COMPLETE }) run.source.delete()
                }
            } catch (error: Exception) {
                val problem = CodedIOException(ErrorCode.TRN_528, cause = error)
                run.fail(problem)
                deliver(SessionResult(run.id, if (run.source.length() > 0) Outcome.PARTIAL else Outcome.FAILED,
                    null, run.source.takeIf { it.exists() }, run.error, run.encoding?.submittedSamples ?: 0, 0))
            } finally {
                timeout.cancel(false)
                if (run.delivered.get()) run.callbackDone.await()
                run.power?.close()
                kr.penlens.audio.RecordingSessions.audioFinished(owner)
                kr.penlens.audio.RecordingSessions.release(run.source, owner)
                reservations.remove(run)
            }
        }
        return true
    }

    private class Encoding(file: File, private val onFailure: (IOException) -> Unit, private val id: String, private val progress: () -> Unit) : PcmSink {
        private val queue = PcmQueue(500)
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val output: FileOutputStream
        val done = CountDownLatch(1)
        @Volatile var failure: IOException? = null
            private set
        @Volatile var firstSampleNanos = -1L
            private set
        @Volatile var submittedSamples = 0L
            private set
        private var writtenBytes = 0L
        private var published = false
        private var notified = false
        private val main = Handler(Looper.getMainLooper())

        @Synchronized fun started() {
            published = true
            failure?.let { report(it) }
        }

        @Synchronized private fun report(error: IOException) {
            if (failure == null) failure = error
            if (published && !notified) {
                notified = true
                val first = checkNotNull(failure)
                main.post { onFailure(first) }
            }
        }

        init {
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                output = FileOutputStream(file)
            } catch (e: Exception) { codec.release(); throw e }
            Thread({ encode() }, "penlens-aac").apply { isDaemon = true; start() }
        }

        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int) =
            pcm(samples, count, sampleRate, SystemClock.elapsedRealtimeNanos())
        override fun pcm(samples: ShortArray, count: Int, sampleRate: Int, firstSampleNanos: Long) {
            if (this.firstSampleNanos < 0) this.firstSampleNanos = firstSampleNanos
            kr.penlens.audio.RecordingRuntime.pcm(id, this.firstSampleNanos, firstSampleNanos)
            queue.offer(samples, count, sampleRate, firstSampleNanos)
        }
        override fun failed(error: IOException) { report(error); finish() }
        fun finish() = queue.finish()

        private fun encode() {
            val info = MediaCodec.BufferInfo()
            var pending: PcmChunk? = null
            var offset = 0
            var origin = -1L
            var submitted = 0L
            var inputEnded = false
            var deadline = Long.MAX_VALUE
            try {
                beforeEncodeForTest?.invoke()
                while (true) {
                    if (queue.closed && deadline == Long.MAX_VALUE) deadline = SystemClock.elapsedRealtime() + 10_000
                    if (SystemClock.elapsedRealtime() > deadline) throw CodedIOException(ErrorCode.TRN_529)
                    if (!inputEnded) {
                        if (pending == null) { pending = queue.poll(10); offset = 0 }
                        val chunk = pending
                        if (chunk != null || (queue.closed && queue.empty)) {
                            val inputIndex = codec.dequeueInputBuffer(10_000)
                            if (inputIndex >= 0) {
                                val buffer = checkNotNull(codec.getInputBuffer(inputIndex)).order(ByteOrder.LITTLE_ENDIAN)
                                buffer.clear()
                                val pts = submitted * 1_000_000 / SAMPLE_RATE
                                if (chunk == null) {
                                    codec.queueInputBuffer(inputIndex, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEnded = true
                                } else {
                                    if (origin < 0) origin = firstSampleNanos
                                    val position = ((chunk.firstSampleNanos - origin) * SAMPLE_RATE + 500_000_000L) / 1_000_000_000L + offset
                                    val gap = (position - submitted).coerceAtLeast(0)
                                    val count = if (gap > 0) minOf(gap, (buffer.remaining() / 2).toLong()).toInt()
                                        else minOf(chunk.samples.size - offset, buffer.remaining() / 2)
                                    repeat(count) { buffer.putShort(if (gap > 0) 0 else chunk.samples[offset + it]) }
                                    codec.queueInputBuffer(inputIndex, 0, count * 2, pts, 0)
                                    submitted += count
                                    submittedSamples = submitted
                                    if (gap == 0L) {
                                        offset += count
                                        if (offset == chunk.samples.size) pending = null
                                    }
                                }
                            }
                        }
                    }
                    var end = false
                    while (true) {
                        val index = codec.dequeueOutputBuffer(info, if (inputEnded) 10_000 else 0)
                        if (index < 0) break
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val buffer = checkNotNull(codec.getOutputBuffer(index))
                                buffer.position(info.offset); buffer.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                buffer.get(bytes)
                                AdtsWriter.write(output, bytes)
                                writtenBytes += bytes.size + 7
                                progress()
                                kr.penlens.audio.RecordingRuntime.encoded(id, submittedSamples, writtenBytes, queue.droppedSamples)
                            }
                            end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally { codec.releaseOutputBuffer(index, false) }
                        if (end) break
                    }
                    if (end) break
                }
            } catch (e: Exception) { report(CodedIOException(ErrorCode.TRN_527, cause = e)) }
            finally {
                queue.finish()
                runCatching { try { output.fd.sync() } finally { output.close() } }.onFailure { report(CodedIOException(ErrorCode.TRN_527, cause = it)) }
                runCatching { codec.stop() }
                runCatching { codec.release() }
                done.countDown()
            }
        }
    }

    fun recover(done: (Int) -> Unit = {}) {
        kr.penlens.audio.RecordingSessions.workers.execute { pass(done, true) }
    }
    private fun pass(done: (Int) -> Unit, again: Boolean) {
        var count = 0; var recent = false
        File(context.filesDir, "recordings").listFiles().orEmpty().filter { it.isDirectory }.forEach { folder ->
            folder.listFiles().orEmpty().filter { it.isFile && LEFT.matches(it.name) }.forEach stream@{ left ->
                val owner = Any()
                if (!kr.penlens.audio.RecordingSessions.reserve(left, owner)) return@stream
                try {
                    if (System.currentTimeMillis() - left.lastModified() < 10_000) { recent = true; return@stream }
                    val m4a = File(folder, left.nameWithoutExtension + ".m4a")
                    val index = kr.penlens.assist.AdtsIndex(left)
                    index.refresh()
                    val duration = index.millisAt(index.count)
                    if (m4a.isFile && m4a.length() > 0) {
                        kr.penlens.assist.RecordingTimeline.recover(m4a, duration)
                        return@stream
                    }
                    val id = kr.penlens.audio.RecordingRuntime.begin(context)
                    val power = runCatching { kr.penlens.audio.RecordingPower(context) {} }.getOrElse {
                        kr.penlens.audio.RecordingRuntime.phase(id, "FAILED", "POWER_FAILURE"); return@stream
                    }
                    val expired = java.util.concurrent.atomic.AtomicBoolean()
                    power.draining()
                    kr.penlens.audio.RecordingRuntime.phase(id, "RECOVERING")
                    val timeout = kr.penlens.audio.RecordingSessions.timer.schedule({
                        expired.set(true); power.close()
                        kr.penlens.audio.RecordingRuntime.phase(id, "PARTIAL", "RECOVERY_TIMEOUT")
                    }, 15, TimeUnit.SECONDS)
                    try {
                        val written = runCatching { AacMuxer.finish(left, m4a) }.getOrNull()
                        if (written != null && !expired.get()) {
                            kr.penlens.assist.RecordingTimeline.recover(written, duration)
                            left.delete(); count++
                            kr.penlens.audio.RecordingRuntime.phase(id, "COMPLETE", "RECOVERED", true)
                        } else kr.penlens.audio.RecordingRuntime.phase(id, "PARTIAL", "RECOVERY_FAILURE")
                    } finally { timeout.cancel(false); power.close() }
                } finally { kr.penlens.audio.RecordingSessions.release(left, owner) }
            }
        }
        runCatching { done(count) }
        if (recent && again) kr.penlens.audio.RecordingSessions.timer.schedule({ pass(done, false) }, 15, TimeUnit.SECONDS)
    }

    companion object {
        const val SAMPLE_RATE = 32_000
        const val BIT_RATE = 48_000
        @Volatile internal var beforeEncodeForTest: (() -> Unit)? = null
        private val reservations = java.util.concurrent.ConcurrentHashMap<Run, Any>()
        private val LEFT = Regex("[0-9]{10,19}[.]aac")
    }
}
