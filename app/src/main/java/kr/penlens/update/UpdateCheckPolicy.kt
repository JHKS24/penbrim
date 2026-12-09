package kr.penlens.update

internal object UpdateCheckPolicy {
    const val INTERVAL = 30L * 60 * 1000
    fun due(now: Long, last: Long, automatic: Boolean, explicit: Boolean): Boolean =
        explicit || (automatic && (last <= 0 || now < last || now - last >= INTERVAL))
}
