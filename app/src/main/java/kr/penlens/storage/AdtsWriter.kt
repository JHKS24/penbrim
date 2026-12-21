package kr.penlens.storage

import java.io.OutputStream

internal object AdtsWriter {
    fun write(output: OutputStream, payload: ByteArray) {
        val length = payload.size + 7
        require(payload.isNotEmpty() && length <= 8191)
        output.write(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x54,
            (0x40 or (length shr 11)).toByte(), (length shr 3).toByte(),
            (((length and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte()))
        output.write(payload)
    }
}
