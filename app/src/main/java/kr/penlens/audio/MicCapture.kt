package kr.penlens.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Process
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

class MicCapture private constructor(private val context: Context) : PcmFeed {
    private var active: Capture? = null
    private var sourceForTest: (() -> PcmSource)? = null
    private val main = Handler(Looper.getMainLooper())
    private val silenceListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private var silenced = false
    private var watchedSource: PcmSource? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }
    override val permitted get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun acquire(sink: PcmSink): Lease {
        if (!permitted) throw CodedIOException(START_ERROR)
        val lease = synchronized(this) {
            active?.takeIf { !it.alive }?.let {
                it.stopSource()
                it.thread.join(1_000)
                if (it.thread.isAlive) throw CodedIOException(START_ERROR)
                active = null
            }
            val capture = active ?: Capture(sourceForTest ?: { Microphone() }).also { active = it }
            Lease(capture, sink).also {
                capture.sinks.add(it)
                if (capture.thread.state == Thread.State.NEW) capture.thread.start()
            }
        }
        try {
            if (!lease.ready.await(3, TimeUnit.SECONDS) || lease.error != null) throw CodedIOException(START_ERROR, cause = lease.error)
        } catch (e: Exception) {
            lease.close()
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw CodedIOException(START_ERROR, cause = e)
        }
        return lease
    }

    fun addSilenceListener(listener: (Boolean) -> Unit): Closeable {
        silenceListeners.add(listener)
        main.post { if (listener in silenceListeners) listener(silenced) }
        return Closeable { silenceListeners.remove(listener) }
    }

    private fun silence(value: Boolean) {
        if (silenced == value) return
        silenced = value
        RecordingRuntime.silence(value)
        silenceListeners.forEach { runCatching { it(value) } }
    }

    private fun watch(capture: Capture, source: PcmSource) {
        val id = source.audioSessionId ?: return
        main.post {
            if (!capture.alive || capture.source !== source) return@post
            val manager = audioManager ?: return@post
            recordingCallback?.let { manager.unregisterAudioRecordingCallback(it) }
            watchedSource = source
            fun update(configs: List<AudioRecordingConfiguration>) {
                if (watchedSource !== source || !capture.alive || capture.source !== source) return
                configs.firstOrNull { it.clientAudioSessionId == id }?.let { silence(it.isClientSilenced) }
            }
            val callback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) = update(configs)
            }
            recordingCallback = callback
            manager.registerAudioRecordingCallback(callback, main)
            update(manager.activeRecordingConfigurations)
        }
    }

    private fun unwatch(source: PcmSource) = main.post {
        if (watchedSource !== source) return@post
        recordingCallback?.let { audioManager?.unregisterAudioRecordingCallback(it) }
        recordingCallback = null
        watchedSource = null
        silence(false)
    }

    inner class Lease internal constructor(private val capture: Capture, private val sink: PcmSink) : Closeable {
        internal val ready = CountDownLatch(1)
        @Volatile internal var error: IOException? = null
        @Volatile var firstSampleNanos: Long = -1L
            private set
        private var closed = false

        @Synchronized internal fun deliver(samples: ShortArray, count: Int, time: Long) {
            if (closed) return
            if (firstSampleNanos < 0) firstSampleNanos = time
            try { sink.pcm(samples, count, SAMPLE_RATE, time) }
            catch (e: Exception) { fail(CodedIOException(ErrorCode.TRN_516, cause = e)) }
            finally { ready.countDown() }
        }

        @Synchronized internal fun fail(e: IOException) {
            if (closed || error != null) return
            error = e
            ready.countDown()
            if (!closed) runCatching { sink.failed(e) }
        }

        override fun close() = release(this, capture)
        @Synchronized internal fun detach() { closed = true }
    }

    @Synchronized private fun release(lease: Lease, capture: Capture) {
        lease.detach()
        capture.sinks.remove(lease)
        if (capture.sinks.isNotEmpty()) return
        capture.alive = false
        capture.stopSource()
        if (Thread.currentThread() != capture.thread) capture.thread.join(1_000)
        if (active === capture && !capture.thread.isAlive) active = null
    }

    internal inner class Capture(private val createSource: () -> PcmSource) {
        @Volatile var source: PcmSource? = null
            private set
        private val sourceLock = Any()
        val sinks = CopyOnWriteArrayList<Lease>()
        @Volatile var alive = true
        fun stopSource() = synchronized(sourceLock) { runCatching { source?.stop() }; Unit }
        private fun closeSource() = synchronized(sourceLock) {
            source?.let {
                runCatching { it.stop() }
                runCatching { it.close() }
                unwatch(it)
            }
            source = null
        }
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val samples = ShortArray(SAMPLE_RATE / 50)
            var read = 0L
            var origin: Long? = null
            var nextSampleNanos = 0L
            var readErrors = 0
            try {
                while (alive) {
                    try {
                        val current = source ?: synchronized(sourceLock) {
                            if (!alive) null else createSource().also {
                                source = it
                                it.start()
                                watch(this, it)
                            }
                        } ?: break
                        val count = current.read(samples)
                        if (!alive) break
                        if (count <= 0) throw CodedIOException(ErrorCode.TRN_605, count)
                        val measured = current.firstSampleNanos(read)
                        if (origin == null) origin = measured
                            ?: (SystemClock.elapsedRealtimeNanos() - count * 1_000_000_000L / SAMPLE_RATE)
                        val time = maxOf(nextSampleNanos, measured ?: (origin!! + read * 1_000_000_000L / SAMPLE_RATE))
                        origin = time - read * 1_000_000_000L / SAMPLE_RATE
                        nextSampleNanos = time + count * 1_000_000_000L / SAMPLE_RATE
                        for (sink in sinks) sink.deliver(samples, count, time)
                        read += count
                        readErrors = 0
                    } catch (e: Exception) {
                        closeSource()
                        if (!alive) break
                        RecordingRuntime.readError(readErrors < 2)
                        if (++readErrors > 2) throw e
                        Thread.sleep(100L * readErrors)
                        read = 0L
                        origin = null
                    }
                }
            } catch (e: Exception) {
                if (alive) for (sink in sinks) sink.fail(CodedIOException(START_ERROR, cause = e))
            } finally {
                alive = false
                closeSource()
            }
        }, "penlens-microphone").apply { isDaemon = true }
    }

    internal val sinkCount: Int @Synchronized get() = active?.sinks?.size ?: 0

    @Synchronized internal fun useSourceForTest(factory: (() -> PcmSource)?) {
        check(active == null) { "Stop every capture lease before replacing the source" }
        sourceForTest = factory
    }

    internal interface PcmSource : Closeable {
        val audioSessionId: Int? get() = null
        fun start()
        fun read(samples: ShortArray): Int
        fun firstSampleNanos(framesRead: Long): Long? = null
        fun stop()
    }

    private class Microphone : PcmSource {
        private val recorder: AudioRecord
        override val audioSessionId get() = recorder.audioSessionId
        init {
            val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) throw CodedIOException(START_ERROR)
            recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum * 2, SAMPLE_RATE / 5 * 2)).build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw CodedIOException(START_ERROR)
            }
        }
        override fun start() {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw CodedIOException(START_ERROR)
        }
        override fun read(samples: ShortArray) = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
        override fun firstSampleNanos(framesRead: Long): Long? {
            val timestamp = AudioTimestamp()
            return if (recorder.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS && timestamp.nanoTime > 0)
                timestamp.nanoTime + (framesRead - timestamp.framePosition) * 1_000_000_000L / SAMPLE_RATE else null
        }
        override fun stop() { recorder.stop() }
        override fun close() { recorder.release() }
    }

    companion object {
        const val SAMPLE_RATE = 32_000
        private val START_ERROR = ErrorCode.TRN_525
        @Volatile private var instance: MicCapture? = null
        fun get(context: Context): MicCapture = instance ?: synchronized(this) {
            instance ?: MicCapture(context.applicationContext).also { instance = it }
        }
    }
}
