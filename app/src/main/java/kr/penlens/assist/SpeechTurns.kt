package kr.penlens.assist

import kr.penlens.audio.PcmChunk

internal data class SpeechSpan(val startMillis: Long, val endMillis: Long)

internal class SpeechTurns {
    private val ended = ArrayDeque<SpeechSpan>()
    private var first: Long? = null
    private var last = 0L
    private var fallbackFirst: Long? = null
    private var fallbackLast = 0L

    @Synchronized fun audio(chunk: PcmChunk) {
        if (fallbackFirst == null) fallbackFirst = chunk.startMillis
        fallbackLast = chunk.endMillis
        if (chunk.voiced()) {
            if (first == null) first = chunk.startMillis
            last = chunk.endMillis
        } else if (first != null && chunk.endMillis - last >= 700) {
            ended.addLast(SpeechSpan(first!!, last))
            first = null
            if (ended.size > 64) ended.removeFirst()
        }
    }

    @Synchronized fun take(): SpeechSpan? {
        val span = if (ended.isNotEmpty()) ended.removeFirst() else first?.let {
            first = null
            SpeechSpan(it, last)
        } ?: fallbackFirst?.let { SpeechSpan(it, fallbackLast) }
        fallbackFirst = null
        return span
    }
}
