package kr.penlens.input

class StylusClick {
    private companion object {
        const val MAX_CLICK_MS = 350L
    }

    private var startedAt: Long? = null
    private var touchedDuringPress = false
    private var waitingForRelease = false
    private var lastEventTime: Long? = null

    fun observe(pressed: Boolean, touching: Boolean, eventTime: Long): Boolean {
        val previousTime = lastEventTime
        if (eventTime < 0L || (previousTime != null && eventTime < previousTime)) {
            reset()
            return false
        }
        lastEventTime = eventTime
        if (waitingForRelease) {
            if (!pressed) waitingForRelease = false
            return false
        }

        val start = startedAt
        if (start == null) {
            if (pressed) {
                startedAt = eventTime
                touchedDuringPress = touching
            }
            return false
        }

        touchedDuringPress = touchedDuringPress || touching
        if (pressed) return false

        val click = !touchedDuringPress && eventTime - start <= MAX_CLICK_MS
        startedAt = null
        touchedDuringPress = false
        return click
    }

    fun reset() {
        startedAt = null
        touchedDuringPress = false
        waitingForRelease = true
        lastEventTime = null
    }
}
