package kr.penlens.assist

import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLog
import kr.penlens.provider.AIConnections
import kr.penlens.provider.Credentials
import kr.penlens.sync.AIShareFormat
import kr.penlens.sync.DeltaFormat
import kr.penlens.sync.NearbyRemote
import kr.penlens.sync.NearbyTarget
import kr.penlens.sync.REMOTE_NAME
import kr.penlens.sync.RemoteFolder
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class NearbyFolder private constructor(private val socket: WebSocketClient) : NearbyRemote {
    private var catalog: Map<String, RemoteFolder.ObjectInfo>? = null
    private var closed = false

    companion object {
        const val KEY = "nearby.mac"
        fun saved(credentials: Credentials): String? = credentials.secret(KEY)
        fun target(code: String): NearbyTarget {
            val peers = MacPeer.notePeers(code)
            val pin = peers.first().pin
            return NearbyTarget(DeltaFormat.hash(pin.toByteArray())) {
                val link = connect(peers)
                try {
                    link.hello(pin)
                    link
                } catch (error: Exception) {
                    link.close()
                    throw error
                }
            }
        }
        fun verify(code: String) {
            connect(MacPeer.notePeers(code)).use { link ->
                link.request("hello")
                link.expect(link.header())
            }
        }
        private fun connect(peers: List<MacPeer>): NearbyFolder {
            for (peer in peers) {
                try {
                    val socket = peer.noteSocket()
                    socket.readTimeout(30000)
                    return NearbyFolder(socket)
                } catch (_: WebSocketClient.UpgradeException) {
                    throw CodedIOException(ErrorCode.DRV_037)
                } catch (error: IOException) {
                    if (peer === peers.last()) throw CodedIOException(ErrorCode.DRV_036)
                }
            }
            throw CodedIOException(ErrorCode.CHT_144)
        }
    }

    private fun hello(pin: String) {
        socket.text(JSONObject().put("op", "hello").put("ai", AIConnections.approved(pin)).toString())
        val hello = header()
        expect(hello)
        if (!hello.optBoolean("ai")) return
        val data = AIConnections.outgoing(pin) ?: return
        request("ai")
        socket.binary(AIShareFormat.bytes(data))
        val reply = header()
        if (reply.getInt("status") == 403) return
        expect(reply)
        AIConnections.accept(pin, bytes(reply, AIShareFormat.LIMIT))
    }

    private fun request(op: String, name: String? = null, tag: String? = null, size: Long? = null) {
        socket.text(JSONObject().put("op", op).put("name", name).put("tag", tag).put("size", size).toString())
    }
    private fun header() = MacPeer.event(socket)
    private fun expect(reply: JSONObject) {
        if (reply.getInt("status") != 200) throw CodedIOException(ErrorCode.DRV_038)
    }
    private fun body(reply: JSONObject, limit: Long, out: OutputStream, progress: ((Long) -> Unit)? = null) {
        val size = reply.getLong("size")
        if (size !in 0..limit) throw CodedIOException(ErrorCode.DRV_038)
        var received = 0L
        while (received < size) {
            val message = socket.read()
            if (message is WebSocketClient.Message.Pong) continue
            val part = (message as? WebSocketClient.Message.Binary)?.bytes ?: throw CodedIOException(ErrorCode.DRV_038)
            if (part.isEmpty() || received + part.size > size) throw CodedIOException(ErrorCode.DRV_038)
            out.write(part)
            received += part.size
            progress?.invoke(received)
        }
    }
    private fun bytes(reply: JSONObject, limit: Long) = ByteArrayOutputStream().also { body(reply, limit, it) }.toByteArray()

    override fun objects(refresh: Boolean): List<RemoteFolder.ObjectInfo> {
        if (!refresh) catalog?.let { return it.values.toList() }
        request("list")
        val reply = header()
        expect(reply)
        val rows = JSONArray(bytes(reply, 64L shl 20).toString(Charsets.UTF_8))
        val files = List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val name = row.getString("name")
            if (!REMOTE_NAME.matches(name)) throw CodedIOException(ErrorCode.DRV_038)
            RemoteFolder.ObjectInfo(name, name, row.getString("version"), row.getLong("size"), row.getString("created"))
        }
        catalog = files.associateBy { it.name }
        return files
    }

    override fun get(name: String, limit: Long): RemoteFolder.Reply {
        request("get", name)
        val row = header()
        if (row.getInt("status") == 404) return RemoteFolder.Reply(404, null, byteArrayOf())
        expect(row)
        return RemoteFolder.Reply(200, row.getString("tag"), bytes(row, limit))
    }
    override fun download(name: String, out: File, limit: Long, progress: ((Long) -> Unit)?) {
        request("get", name)
        val row = header()
        expect(row)
        out.outputStream().buffered().use { body(row, limit, it, progress) }
    }
    override fun delete(name: String) {
        request("delete", name)
        if (header().getInt("status") !in listOf(200, 404)) throw CodedIOException(ErrorCode.DRV_038)
        catalog = null
    }
    override fun deleteObject(item: RemoteFolder.ObjectInfo): Boolean {
        request("delete", item.name, item.tag)
        catalog = null
        return header().getInt("status") in listOf(200, 404)
    }

    private fun put(name: String, input: InputStream, size: Long, tag: String?): Int {
        request("put", name, tag, size)
        val block = ByteArray(131072)
        while (true) {
            val count = input.read(block)
            if (count < 0) break
            socket.binary(if (count == block.size) block else block.copyOf(count))
        }
        catalog = null
        val reply = header()
        if (reply.getInt("status") == 412) return 412
        expect(reply)
        return 200
    }
    override fun putNew(name: String, body: File) = body.inputStream().use { put(name, it, body.length(), null) }
    override fun putIndex(name: String, bytes: ByteArray, tag: String?) = put(name, bytes.inputStream(), bytes.size.toLong(), tag)
    override fun stamp(name: String) = catalog?.get(name)?.tag
    override fun size(name: String) = catalog?.get(name)?.size
    override val sizes get() = catalog != null
    override fun presence(): (String) -> Boolean = catalog?.keys?.let { known -> { name -> name in known } } ?: { true }
    override fun close() {
        if (closed) return
        closed = true
        try { request("end") } catch (error: IOException) { ErrorLog.swallowed(error, "nearby.end") }
        socket.abort()
    }
}
