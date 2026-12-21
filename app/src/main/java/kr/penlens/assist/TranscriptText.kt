package kr.penlens.assist

import java.util.Locale

object TranscriptText {
    fun timestamp(millis: Long): String {
        val seconds = millis.coerceAtLeast(0) / 1000
        return if (seconds < 3600) String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        else String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
    fun paragraph(startMillis: Long, text: String): String = "[${timestamp(startMillis)}] ${text.trim()}"
}
