package kr.penlens.assist

import kr.penlens.error.ErrorLine

interface LiveSpeech {
    fun start(languages: List<String>, listener: Listener, hints: List<String> = emptyList())

    fun stop()

    fun hint(words: List<String>) {}

    val running: Boolean

    interface Listener {
        fun partial(text: String)

        fun final(text: String, startMillis: Long, endMillis: Long, language: String? = null)

        fun state(state: State, detail: ErrorLine? = null)
    }

    enum class State { STARTING, LISTENING, RECONNECTING, STOPPED, UNAVAILABLE, FAILED }

    enum class Availability { ON_DEVICE, DOWNLOADABLE, ONLINE, NONE }
}
