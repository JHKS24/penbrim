package kr.penlens.assist
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
internal class ConnectionAttempt : Closeable {
    private var cancelled = false
    private val resources = mutableSetOf<Closeable>()
    @Synchronized fun own(resource: Closeable) {
        if (cancelled) { resource.close(); throw CodedIOException(ErrorCode.TRN_579) }
        resources += resource
    }
    @Synchronized fun disown(resource: Closeable) { resources.remove(resource) }
    @Synchronized fun check() { if (cancelled) throw CodedIOException(ErrorCode.TRN_579) }
    override fun close() {
        val close = synchronized(this) { cancelled = true; resources.toList().also { resources.clear() } }
        close.forEach { runCatching { it.close() } }
    }
}
internal fun interface SocketResolver {
    fun resolve(host: String, attempt: ConnectionAttempt, remainingMillis: () -> Int): List<InetAddress>
}
