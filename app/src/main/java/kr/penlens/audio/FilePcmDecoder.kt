package kr.penlens.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object FilePcmDecoder {
    fun decode(file: File, cancelled: () -> Boolean, duration: (Long) -> Unit, consume: (ShortArray) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw CodedIOException(ErrorCode.TRN_513)
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            duration(if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0)
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            val decoder = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            codec = decoder
            decoder.configure(format, null, null, 0); decoder.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var resampler: PcmResampler? = null
            var resampleRate = 0
            var inputEnded = false
            val info = MediaCodec.BufferInfo()
            var lastOutput = System.nanoTime()
            while (!cancelled()) {
                if (!inputEnded) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = checkNotNull(decoder.getInputBuffer(index))
                        val count = extractor.readSampleData(buffer, 0)
                        if (count < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded = true
                        } else {
                            decoder.queueInputBuffer(index, 0, count, extractor.sampleTime, 0); extractor.advance()
                        }
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) out.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                } else if (index >= 0) {
                    try {
                        require(rate in 8000..192000 && channels in 1..8 && info.size <= 1024 * 1024)
                        val bytes = when (encoding) {
                            AudioFormat.ENCODING_PCM_16BIT -> 2
                            AudioFormat.ENCODING_PCM_FLOAT -> 4
                            else -> throw CodedIOException(ErrorCode.TRN_514)
                        }
                        val buffer = checkNotNull(decoder.getOutputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN)
                        buffer.position(info.offset); buffer.limit(info.offset + info.size)
                        require(info.size % (channels * bytes) == 0)
                        val mono = ShortArray(info.size / (channels * bytes)) {
                            var sum = 0.0
                            repeat(channels) { sum += if (bytes == 2) buffer.short.toDouble() else buffer.float.toDouble() * 32768 }
                            (sum / channels).roundToInt().coerceIn(-32768, 32767).toShort()
                        }
                        if (rate != resampleRate) { resampler = if (rate == 16000) null else PcmResampler(rate, 16000); resampleRate = rate }
                        if (mono.isNotEmpty()) consume(resampler?.process(mono) ?: mono)
                        lastOutput = System.nanoTime()
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    } finally { decoder.releaseOutputBuffer(index, false) }
                } else if (System.nanoTime() - lastOutput > 30_000_000_000L) throw CodedIOException(ErrorCode.TRN_515)
            }
        } finally {
            codec?.let { runCatching { it.stop() }; it.release() }
            extractor.release()
        }
    }
}
