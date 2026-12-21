package kr.penlens.assist

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kr.penlens.error.CodedIOException
import kr.penlens.error.CodedSocketTimeoutException
import kr.penlens.error.ErrorCode

internal class WebSocketClient private constructor(
    private val socket: Socket,
    private val input: InputStream,
    private val output: BufferedOutputStream,
) : Closeable {
    sealed class Message {
        data class Text(val text: String) : Message()
        data class Binary(val bytes: ByteArray) : Message()
        data class Pong(val bytes: ByteArray) : Message()
        data class Closed(val code: Int, val reason: String) : Message()
    }

    class UpgradeException(val status: Int) : CodedIOException(ErrorCode.TRN_587, status)
    private val writeLock = Any()
    private val random = SecureRandom()
    @Volatile private var closeSent = false
    private var fragmentOpcode = 0
    private var fragments: ByteArrayOutputStream? = null

    fun text(text: String) = frame(1, text.toByteArray(Charsets.UTF_8))
    fun binary(bytes: ByteArray) = frame(2, bytes)
    fun ping(bytes: ByteArray = byteArrayOf()) = frame(9, bytes)

    private fun frame(opcode: Int, bytes: ByteArray) = synchronized(writeLock) {
        require(bytes.size <= MAX_MESSAGE && (opcode < 8 || bytes.size <= 125))
        if (closeSent) throw CodedIOException(ErrorCode.TRN_588)
        if (opcode == 8) closeSent = true
        output.write(0x80 or opcode)
        when {
            bytes.size < 126 -> output.write(0x80 or bytes.size)
            bytes.size <= 65535 -> {
                output.write(0x80 or 126)
                output.write(bytes.size shr 8); output.write(bytes.size)
            }
            else -> {
                output.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) output.write((bytes.size.toLong() ushr shift).toInt())
            }
        }
        val mask = ByteArray(4).also(random::nextBytes)
        output.write(mask)
        val block = ByteArray(minOf(8192, bytes.size))
        var at = 0
        while (at < bytes.size) {
            val count = minOf(block.size, bytes.size - at)
            for (i in 0 until count) block[i] = (bytes[at + i].toInt() xor mask[(at + i) and 3].toInt()).toByte()
            output.write(block, 0, count)
            at += count
        }
        output.flush()
    }

    fun read(): Message {
        try {
            while (true) {
                val first = byte(input)
                val second = byte(input)
                val fin = first and 0x80 != 0
                val opcode = first and 15
                if (first and 0x70 != 0 || second and 0x80 != 0) throw CodedIOException(ErrorCode.TRN_589)
                var size = (second and 127).toLong()
                if (size == 126L) {
                    size = ((byte(input) shl 8) or byte(input)).toLong()
                    if (size < 126) throw CodedIOException(ErrorCode.TRN_590)
                } else if (size == 127L) {
                    size = 0
                    repeat(8) { i ->
                        val next = byte(input)
                        if (i == 0 && next and 0x80 != 0) throw CodedIOException(ErrorCode.TRN_590)
                        size = (size shl 8) or next.toLong()
                    }
                    if (size <= 65535) throw CodedIOException(ErrorCode.TRN_590)
                }
                if (size > MAX_MESSAGE || (opcode >= 8 && (!fin || size > 125))) throw CodedIOException(ErrorCode.TRN_591)
                val bytes = ByteArray(size.toInt())
                var at = 0
                while (at < bytes.size) {
                    val count = input.read(bytes, at, bytes.size - at)
                    if (count < 0) throw EOFException()
                    at += count
                }
                when (opcode) {
                    8 -> {
                        if (bytes.size == 1) throw CodedIOException(ErrorCode.TRN_592)
                        val code = if (bytes.isEmpty()) 1005 else ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255)
                        if (bytes.isNotEmpty() && !validClose(code)) throw CodedIOException(ErrorCode.TRN_593)
                        val reason = if (bytes.size > 2) utf8(bytes.copyOfRange(2, bytes.size)) else ""
                        if (!closeSent) frame(8, bytes)
                        abort()
                        return Message.Closed(code, reason)
                    }
                    9 -> { if (!closeSent) frame(10, bytes) }
                    10 -> return Message.Pong(bytes)
                    0, 1, 2 -> {
                        if (opcode == 0 && fragmentOpcode == 0 || opcode != 0 && fragmentOpcode != 0)
                            throw CodedIOException(ErrorCode.TRN_594)
                        if (opcode != 0) { fragmentOpcode = opcode; fragments = ByteArrayOutputStream() }
                        val message = checkNotNull(fragments)
                        if (message.size().toLong() + bytes.size > MAX_MESSAGE) throw CodedIOException(ErrorCode.TRN_595)
                        message.write(bytes)
                        if (fin) {
                            val type = fragmentOpcode
                            fragmentOpcode = 0; fragments = null
                            val whole = message.toByteArray()
                            return if (type == 1) Message.Text(utf8(whole)) else Message.Binary(whole)
                        }
                    }
                    else -> throw CodedIOException(ErrorCode.TRN_596)
                }
            }
        } catch (e: IOException) { abort(); throw e }
    }

    fun close(code: Int) {
        require(validClose(code))
        try { if (!closeSent) frame(8, byteArrayOf((code shr 8).toByte(), code.toByte())) }
        finally { abort() }
    }
    override fun close() = close(1000)
    fun readTimeout(millis: Int) { socket.soTimeout = millis }
    fun abort() { runCatching { socket.close() } }

    companion object {
        private val deadlines = Executors.newSingleThreadScheduledExecutor { Thread(it, "socket-deadline").apply { isDaemon = true } }
        private const val MAX_MESSAGE = 4 * 1024 * 1024
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private fun byte(input: InputStream): Int = input.read().also { if (it < 0) throw EOFException() }
        private fun validClose(code: Int) = code in 1000..1014 && code !in listOf(1004, 1005, 1006) || code in 3000..4999
        private fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()

        fun connect(uri: URI, headers: Map<String, String> = emptyMap(), allowLocalPlaintext: Boolean = false,
            attempt: ConnectionAttempt = ConnectionAttempt(), timeoutMillis: Long = 10_000,
            resolver: SocketResolver = SocketDns, socketFactory: () -> Socket = { Socket() },
            macTls: SSLSocketFactory? = null): WebSocketClient {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            fun remaining(): Int {
                attempt.check()
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) throw CodedSocketTimeoutException(ErrorCode.TRN_597)
                return left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            }
            val expiry = deadlines.schedule({ attempt.close() }, timeoutMillis, TimeUnit.MILLISECONDS)
            val tls = uri.scheme == "wss"
            require(tls || (allowLocalPlaintext && uri.scheme == "ws" && uri.host in listOf("127.0.0.1", "localhost", "[::1]")))
            require(uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null)
            for ((name, value) in headers) {
                require(name.matches(Regex("[A-Za-z0-9-]+")) && value.none { it == '\r' || it == '\n' })
                require(name.lowercase() !in listOf("host", "connection", "upgrade", "sec-websocket-key", "sec-websocket-version"))
            }
            val port = if (uri.port >= 0) uri.port else if (tls) 443 else 80
            var socket = socketFactory()
            try {
                attempt.own(socket)
                val address = resolver.resolve(uri.host, attempt, ::remaining).firstOrNull() ?: throw CodedIOException(ErrorCode.TRN_598)
                socket.connect(InetSocketAddress(address, port), remaining())
                socket.soTimeout = remaining()
                socket.tcpNoDelay = true
                if (tls) {
                    val raw = socket
                    val factory = macTls ?: SSLSocketFactory.getDefault() as SSLSocketFactory
                    socket = factory.createSocket(socket, if (macTls == null) uri.host else "penbrim.local", port, true)
                    attempt.own(socket)
                    attempt.disown(raw)
                    socket.soTimeout = remaining()
                    val ssl = socket as SSLSocket
                    ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    ssl.startHandshake()
                }
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                val nonce = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
                val path = uri.rawPath.orEmpty().ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                val request = buildString {
                    append("GET $path HTTP/1.1\r\nHost: ${uri.host}:$port\r\n")
                    append("Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n")
                    append("Sec-WebSocket-Key: $nonce\r\n")
                    for ((name, value) in headers) append("$name: $value\r\n")
                    append("\r\n")
                }
                output.write(request.toByteArray(Charsets.US_ASCII)); output.flush()
                var remaining = 16_384
                fun line(): String {
                    val bytes = ByteArrayOutputStream()
                    while (true) {
                        if (--remaining < 0) throw CodedIOException(ErrorCode.TRN_599)
                        socket.soTimeout = remaining()
                        val next = byte(input)
                        if (next == 13) {
                            if (--remaining < 0 || byte(input) != 10) throw CodedIOException(ErrorCode.TRN_600)
                            return bytes.toString("US-ASCII")
                        }
                        bytes.write(next)
                    }
                }
                val status = line().split(' ', limit = 3)
                if (status.size < 2 || status[0] != "HTTP/1.1") throw CodedIOException(ErrorCode.TRN_601)
                val code = status[1].toIntOrNull() ?: throw CodedIOException(ErrorCode.TRN_602)
                if (code != 101) throw UpgradeException(code)
                val response = mutableMapOf<String, String>()
                while (true) {
                    val line = line()
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon < 1) throw CodedIOException(ErrorCode.TRN_603)
                    val name = line.substring(0, colon).lowercase()
                    val value = line.substring(colon + 1).trim()
                    response[name] = response[name]?.let { "$it,$value" } ?: value
                }
                val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((nonce + GUID).toByteArray(Charsets.US_ASCII)))
                if (response["sec-websocket-accept"] != expected || !response["upgrade"].equals("websocket", true) ||
                    response["connection"].orEmpty().split(',').none { it.trim().equals("upgrade", true) } ||
                    response.containsKey("sec-websocket-extensions") || response.containsKey("sec-websocket-protocol"))
                    throw CodedIOException(ErrorCode.TRN_604)
                remaining()
                expiry.cancel(false)
                attempt.disown(socket)
                socket.soTimeout = 0
                return WebSocketClient(socket, input, output)
            } catch (e: Exception) { attempt.close(); runCatching { socket.close() }; throw e }
            finally { expiry.cancel(false) }
        }
    }
}
