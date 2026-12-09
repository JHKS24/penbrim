package kr.penlens.audio

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

interface PcmSink {
    fun pcm(samples: ShortArray, count: Int, sampleRate: Int)

    fun pcm(samples: ShortArray, count: Int, sampleRate: Int, firstSampleNanos: Long) = pcm(samples, count, sampleRate)
    fun failed(error: IOException) {}
}

internal interface PcmFeed {
    val permitted: Boolean
    fun acquire(sink: PcmSink): Closeable
}

internal data class PcmChunk(val samples: ShortArray, val sampleRate: Int, val firstSampleNanos: Long) {
    val startMillis get() = firstSampleNanos / 1_000_000
    val endMillis get() = (firstSampleNanos + (samples.size - 1).coerceAtLeast(0) * 1_000_000_000L / sampleRate) / 1_000_000
    fun voiced(): Boolean {
        var energy = 0.0
        for (sample in samples) energy += sample.toDouble() * sample
        return samples.isNotEmpty() && energy / samples.size > 230.0 * 230.0
    }
}

internal class PcmQueue(buffers: Int) {
    private val queue = ArrayBlockingQueue<PcmChunk>(buffers)
    @Volatile var closed = false
        private set
    @Volatile var droppedSamples = 0L
        private set

    @Synchronized fun offer(samples: ShortArray, count: Int, rate: Int, nanos: Long) {
        if (closed) return
        val chunk = PcmChunk(samples.copyOf(count), rate, nanos)
        while (!queue.offer(chunk)) droppedSamples += queue.poll()?.samples?.size ?: 0
    }

    fun poll(millis: Long = 100): PcmChunk? = queue.poll(millis, TimeUnit.MILLISECONDS)
    val empty get() = queue.isEmpty()
    @Synchronized fun finish() { closed = true }
    @Synchronized fun clear() { queue.clear() }
}

internal fun ShortArray.pcmBytes(): ByteArray = ByteArray(size * 2).also { bytes ->
    for (i in indices) {
        bytes[i * 2] = this[i].toByte()
        bytes[i * 2 + 1] = (this[i].toInt() shr 8).toByte()
    }
}
