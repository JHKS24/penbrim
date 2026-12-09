package kr.penlens.assist

internal object SpeechRecognizerLease {
    private val owner = java.util.concurrent.atomic.AtomicReference<Any?>()
    fun acquire(token: Any): Boolean = owner.compareAndSet(null, token)
    fun release(token: Any) { owner.compareAndSet(token, null) }
    val busy: Boolean get() = owner.get() != null
    val holder: Any? get() = owner.get()
}
