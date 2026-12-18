package kr.penlens.assist

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class AdtsIndex(val file: File) {
    var sampleRate = 0
        private set
    var channels = 0
        private set
    var profile = -1
        private set
    private var rateIndex = -1
    private var offsets = LongArray(1024)
    private var sizes = IntArray(1024)
    private var headers = ByteArray(1024)
    var count = 0
        private set
    var scanned = 0L
        private set
    private var aligned = false

    fun refresh(): Int {
        if (!file.isFile) return count
        RandomAccessFile(file, "r").use { input ->
            val end = input.length()
            var buffer: ByteArray? = null
            while (scanned + 7 <= end) {
                val window = buffer ?: ByteArray(minOf(end - scanned, WINDOW.toLong()).toInt().coerceAtLeast(64)).also { buffer = it }
                input.seek(scanned)
                val got = input.read(window, 0, minOf(window.size.toLong(), end - scanned).toInt())
                if (got <= 0) break
                val toEnd = scanned + got == end
                var at = 0
                var waiting = false
                var boundary = aligned
                while (at + 7 <= got) {
                    val header = parse(window, at)
                    if (header == null || !sameStream(header)) { at++; boundary = false; continue }
                    val next = at + header.length
                    if (next > got) {
                        if (!boundary && (at + 1 until got).any { chained(window, it, got) }) { at++; continue }
                        waiting = true; break
                    }
                    val confirmed = when {
                        toEnd && next == got -> true
                        next + 7 <= got -> parse(window, next)?.let(::sameStream) == true
                        toEnd -> window[next].toInt() and 0xFF == 0xFF &&
                            (next + 1 >= got || window[next + 1].toInt() and 0xF6 == 0xF0)
                        else -> null
                    }
                    if (confirmed == null) { waiting = true; break }
                    if (!confirmed) { at++; boundary = false; continue }
                    adopt(header)
                    append(scanned + at, header.length, header.headerLength)
                    at = next
                    boundary = true
                }
                scanned += at
                aligned = boundary
                if (toEnd || (waiting && at == 0)) break
            }
        }
        return count
    }

    fun millisAt(frame: Int): Long = if (sampleRate <= 0) 0 else frame.toLong() * SAMPLES * 1000 / sampleRate

    fun frameAt(millis: Long): Int =
        if (sampleRate <= 0) 0 else ((millis.coerceAtLeast(0) * sampleRate + SAMPLES * 1000L - 1) / (SAMPLES * 1000L))
            .coerceAtMost(count.toLong()).toInt()

    fun framesFor(millis: Long): Int =
        if (sampleRate <= 0) 1 else ((millis * sampleRate) / (SAMPLES * 1000L)).toInt().coerceAtLeast(1)

    fun payloads(from: Int, to: Int, each: (index: Int, data: ByteArray) -> Unit) {
        require(from in 0..to && to <= count)
        if (from == to) return
        RandomAccessFile(file, "r").use { input ->
            for (i in from until to) {
                val skip = headers[i].toInt()
                val data = ByteArray(sizes[i] - skip)
                input.seek(offsets[i] + skip)
                input.readFully(data)
                each(i, data)
            }
        }
    }

    fun audioSpecificConfig(): ByteArray {
        check(profile >= 0) { "No frames yet" }
        val type = profile + 1
        return byteArrayOf(((type shl 3) or (rateIndex shr 1)).toByte(), (((rateIndex and 1) shl 7) or (channels shl 3)).toByte())
    }

    private fun chained(b: ByteArray, at: Int, got: Int): Boolean {
        val h = parse(b, at)?.takeIf(::sameStream) ?: return false
        if (at + h.length + 7 > got) return false
        val n = parse(b, at + h.length) ?: return false
        return n.profile == h.profile && n.rateIndex == h.rateIndex && n.channels == h.channels
    }

    private fun sameStream(h: Header) = profile < 0 || (h.rateIndex == rateIndex && h.channels == channels && h.profile == profile)

    private fun adopt(h: Header) {
        if (profile >= 0) return
        profile = h.profile; rateIndex = h.rateIndex; channels = h.channels; sampleRate = RATES[h.rateIndex]
    }

    private fun append(offset: Long, length: Int, headerLength: Int) {
        if (count == offsets.size) {
            offsets = offsets.copyOf(count * 2); sizes = sizes.copyOf(count * 2); headers = headers.copyOf(count * 2)
        }
        offsets[count] = offset; sizes[count] = length; headers[count] = headerLength.toByte()
        count++
    }

    internal class Header(val profile: Int, val rateIndex: Int, val channels: Int, val length: Int, val headerLength: Int)

    companion object {
        const val SAMPLES = 1024
        private const val WINDOW = 1 shl 20
        private const val MAX_FRAME = 8191
        val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        fun parse(b: ByteArray, at: Int): Header? {
            if (at + 7 > b.size) return null
            val b1 = b[at + 1].toInt() and 0xFF
            if (b[at].toInt() and 0xFF != 0xFF || b1 and 0xF6 != 0xF0) return null
            val b2 = b[at + 2].toInt() and 0xFF
            val b3 = b[at + 3].toInt() and 0xFF
            val profile = b2 shr 6
            val rate = (b2 shr 2) and 0xF
            val channels = ((b2 and 1) shl 2) or (b3 shr 6)
            val length = ((b3 and 3) shl 11) or ((b[at + 4].toInt() and 0xFF) shl 3) or ((b[at + 5].toInt() and 0xFF) shr 5)
            val blocks = b[at + 6].toInt() and 3
            val headerLength = if (b1 and 1 == 1) 7 else 9
            if (profile == 3 || rate >= RATES.size || channels == 0 || blocks != 0 || length <= headerLength) return null
            return Header(profile, rate, channels, length, headerLength)
        }

        fun frame(payload: ByteArray, rateIndex: Int, channels: Int = 1, profile: Int = 1): ByteArray {
            val length = payload.size + 7
            if (length > MAX_FRAME) throw CodedIOException(ErrorCode.TRN_578)
            val header = byteArrayOf(0xFF.toByte(), 0xF1.toByte(),
                ((profile shl 6) or (rateIndex shl 2) or (channels shr 2)).toByte(),
                (((channels and 3) shl 6) or (length shr 11)).toByte(),
                ((length shr 3) and 0xFF).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte())
            return header + payload
        }
    }
}
