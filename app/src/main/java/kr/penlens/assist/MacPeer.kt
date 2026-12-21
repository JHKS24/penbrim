package kr.penlens.assist

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kr.penlens.audio.FilePcmDecoder
import kr.penlens.audio.pcmBytes
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.provider.OtherApis
import org.json.JSONObject

internal class MacPeer private constructor(val address: String, val pin: String, private val token: String) {
    internal fun tls(): SSLSocketFactory {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException()
                leaf.checkValidity()
                val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                if (!MessageDigest.isEqual(digest, Base64.getDecoder().decode(pin))) throw CertificateException()
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    }

    fun noteSocket(): WebSocketClient = WebSocketClient.connect(URI("wss://$address/notes"),
        mapOf("Authorization" to "Bearer $token"), timeoutMillis = 3500, macTls = tls(),
        resolver = SocketResolver { host, _, _ -> listOf(java.net.InetAddress.getByName(host)) })

    fun connect(language: String, attempt: ConnectionAttempt): WebSocketClient {
        val socket = WebSocketClient.connect(URI("wss://$address/transcribe"),
            mapOf("Authorization" to "Bearer $token"), attempt = attempt, macTls = tls(),
            resolver = SocketResolver { host, _, _ -> listOf(java.net.InetAddress.getByName(host)) })
        attempt.own(socket)
        socket.readTimeout(30_000)
        socket.text(language)
        when (event(socket).getString("kind")) {
            "ready" -> { socket.readTimeout(0); return socket }
            "model" -> throw AudioTranscription.Failure(ErrorCode.TRN_630.line(), 409)
            else -> throw AudioTranscription.Failure(ErrorCode.TRN_631.line(), 409)
        }
    }

    fun transcribe(file: File, language: String, attempt: ConnectionAttempt, cancelled: () -> Boolean): String {
        attempt.use {
            val socket = connect(language, attempt)
            val answer = StringBuilder()
            val read = java.util.concurrent.FutureTask {
                try {
                    while (true) {
                        val item = event(socket)
                        when (item.getString("kind")) {
                            "end" -> break
                            "final" -> {
                                if (answer.isNotEmpty()) answer.append(' ')
                                answer.append(item.getString("text"))
                            }
                            "error" -> throw CodedIOException(ErrorCode.TRN_631)
                        }
                    }
                } finally { socket.abort() }
            }
            Thread(read, "penbrim-mac-result").apply { isDaemon = true; start() }
            FilePcmDecoder.decode(file, cancelled, {}) { socket.binary(it.pcmBytes()) }
            attempt.check()
            socket.text("end")
            read.get()
            return answer.toString().trim()
        }
    }

    companion object {
        fun notePeers(code: String): List<MacPeer> {
            val parts = code.trim().split('|')
            if (parts.size != 4 || parts[0] != "PB2") throw CodedIOException(ErrorCode.CHT_144)
            return parts[1].split(',').map { host ->
                try { parse("PB1|$host|"+parts[2]+"|"+parts[3]) }
                catch (_: CodedIOException) { throw CodedIOException(ErrorCode.CHT_144) }
            }
        }

        fun parse(code: String): MacPeer {
            val parts = code.trim().split('|')
            val uri = parts.getOrNull(1)?.let { runCatching { URI("wss://$it") }.getOrNull() }
            if (parts.size != 4 || parts[0] != "PB1" || uri?.host == null || !OtherApis.isLocalHost(uri.host) ||
                uri.port !in 1..65535 || parts[1] != "${uri.host}:${uri.port}" ||
                !parts[2].matches(Regex("[a-zA-Z0-9+/]{43}=")) || !parts[3].matches(Regex("[a-fA-F0-9-]{36}")))
                throw CodedIOException(ErrorCode.TRN_628)
            return MacPeer(parts[1], parts[2], parts[3])
        }

        fun event(socket: WebSocketClient): JSONObject {
            while (true) when (val message = socket.read()) {
                is WebSocketClient.Message.Text -> return JSONObject(message.text)
                is WebSocketClient.Message.Pong -> continue
                else -> throw CodedIOException(ErrorCode.TRN_632)
            }
        }
    }
}
