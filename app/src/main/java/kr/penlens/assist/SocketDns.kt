package kr.penlens.assist
import android.net.DnsResolver
import android.os.CancellationSignal
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
internal object SocketDns : SocketResolver {
    override fun resolve(host: String, attempt: ConnectionAttempt, remainingMillis: () -> Int): List<InetAddress> {
        val signal = CancellationSignal()
        val cancel = Closeable { signal.cancel() }
        attempt.own(cancel)
        val ready = CountDownLatch(1)
        var addresses: List<InetAddress> = emptyList()
        var failure: Exception? = null
        try {
            DnsResolver.getInstance().query(null, host, DnsResolver.FLAG_EMPTY, { it.run() }, signal,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) { addresses = answer; ready.countDown() }
                    override fun onError(error: DnsResolver.DnsException) { failure = error; ready.countDown() }
                })
            while (!ready.await(minOf(50, remainingMillis()).toLong(), TimeUnit.MILLISECONDS)) attempt.check()
            attempt.check()
            failure?.let { throw CodedIOException(ErrorCode.TRN_585, cause = it) }
            if (addresses.isEmpty()) throw CodedIOException(ErrorCode.TRN_586)
            return addresses
        } finally { signal.cancel(); attempt.disown(cancel) }
    }
}
