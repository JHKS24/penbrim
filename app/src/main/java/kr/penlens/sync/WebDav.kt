package kr.penlens.sync

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kr.penlens.sync.RemoteFolder.Reply
import kr.penlens.error.CodedFileNotFoundException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.line

data class WebDavConfig(val collectionUrl: String, val username: String, val password: String) : CloudTarget {
    internal fun savedPasswordFor(folder: URI, user: String): String? {
        val saved = URI(collectionUrl)
        fun port(uri: URI) = if (uri.port == -1) 443 else uri.port
        return password.takeIf { username == user && saved.host.equals(folder.host, true) && port(saved) == port(folder) }
    }
    override fun toString() = "WebDavConfig([redacted])"
}

internal class WebDav(config: WebDavConfig, private val indexDirectory: File? = null, private val connect: (URL) -> HttpsURLConnection = {
    it.openConnection() as HttpsURLConnection
}) : RemoteFolder {
    private val root: URI
    private val authorization: String
    private var indexed: MutableMap<String, RemoteFolder.ObjectInfo>? = null
    private var syncToken: String? = null
    private var syncCollection = false

    init {
        val raw = try { URI(config.collectionUrl.trim()) } catch (_: Exception) {
            throw CodedIOException(ErrorCode.DRV_531)
        }
        if (!raw.scheme.equals("https", true) || raw.host.isNullOrBlank() || raw.rawUserInfo != null ||
            raw.rawQuery != null || raw.rawFragment != null || raw.rawPath.isNullOrEmpty() ||
            raw.normalize() != raw || raw.port == 0 || raw.port > 65535 ||
            Regex("(?i)%2e|%2f|%5c|%00").containsMatchIn(raw.rawPath)
        ) throw CodedIOException(ErrorCode.DRV_532)
        if (config.username.isBlank() || config.password.isEmpty() || ':' in config.username ||
            config.username.length > 512 || config.password.length > 4096 ||
            (config.username + config.password).any { it.isISOControl() }
        ) throw CodedIOException(ErrorCode.DRV_533)
        root = URI(raw.toASCIIString().trimEnd('/') + "/")
        authorization = "Basic " + Base64.getEncoder().encodeToString(
            "${config.username}:${config.password}".toByteArray(StandardCharsets.UTF_8))
    }

    fun checkCollection() {
        request("OPTIONS", "") { conn, code ->
            when {
                code !in 200..299 -> failed(code)
                conn.getHeaderField("DAV").isNullOrBlank() ->
                    throw CodedIOException(ErrorCode.DRV_534)
            }
            syncCollection = conn.getHeaderField("DAV").orEmpty().contains("sync-collection")
        }
    }

    override fun objects(refresh: Boolean): List<RemoteFolder.ObjectInfo>? {
        if (indexed == null) {
            runCatching {
                val o = org.json.JSONObject(indexDirectory!!.resolve("webdav-index.json").readText())
                val rows = o.getJSONArray("files")
                indexed = (0 until rows.length()).associateTo(linkedMapOf()) { i ->
                    val row = rows.getJSONObject(i); val name = row.getString("name"); require(REMOTE_NAME.matches(name))
                    name to RemoteFolder.ObjectInfo(name, name, row.optString("tag").takeIf { it.isNotEmpty() }, row.getLong("size"))
                }
                syncToken = o.optString("token").takeIf { it.isNotEmpty() }
            }
        }
        if (!refresh && indexed != null) return indexed!!.values.toList()
        fun xml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val report = syncCollection && syncToken != null
        val query = if (report) "<d:sync-collection xmlns:d=\"DAV:\"><d:sync-token>${xml(syncToken!!)}</d:sync-token><d:sync-level>1</d:sync-level><d:prop><d:getetag/><d:getcontentlength/></d:prop></d:sync-collection>"
            else "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getetag/><d:getcontentlength/><d:sync-token/></d:prop></d:propfind>"
        val reply = request(if (report) "REPORT" else "PROPFIND", "", prepare = { conn ->
            val bytes = query.toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Depth", "1"); conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
            conn.doOutput = true; conn.setFixedLengthStreamingMode(bytes.size); conn.outputStream.use { it.write(bytes) }
        }) { conn, code ->
            if (code in setOf(400, 404, 405, 409, 410, 501)) null
            else {
                if (code != 207) failed(code)
                val out = java.io.ByteArrayOutputStream(); conn.inputStream.use { limitedCopy(it, out, 32L * 1024 * 1024) }; out.toByteArray()
            }
        }
        if (reply == null) {
            if (report) { syncToken = null; return objects(true) }
            return null
        }
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true; isExpandEntityReferences = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val doc = factory.newDocumentBuilder().parse(reply.inputStream())
        if (doc.documentElement.localName != "multistatus" || doc.documentElement.namespaceURI != "DAV:") throw CodedIOException(ErrorCode.DRV_535)
        val result = if (report) LinkedHashMap(indexed.orEmpty()) else linkedMapOf()
        val responses = doc.getElementsByTagNameNS("DAV:", "response")
        for (i in 0 until responses.length) {
            val row = responses.item(i) as org.w3c.dom.Element
            fun text(key: String): String? = row.getElementsByTagNameNS("DAV:", key).item(0)?.textContent
            val href = text("href") ?: throw CodedIOException(ErrorCode.DRV_536)
            val uri = root.resolve(href)
            if (uri == root || uri.path.trimEnd('/') == root.path.trimEnd('/')) continue
            if (uri.scheme != root.scheme || uri.host != root.host || uri.port != root.port || uri.rawQuery != null || uri.rawFragment != null ||
                uri.normalize() != uri || !uri.path.startsWith(root.path)) throw CodedIOException(ErrorCode.DRV_537)
            val name = uri.path.removePrefix(root.path)
            if (!REMOTE_NAME.matches(name)) continue
            val status = text("status").orEmpty()
            if (" 404 " in status && report) { result.remove(name); continue }
            if (" 200 " !in status) throw CodedIOException(ErrorCode.DRV_538)
            val size = text("getcontentlength")?.toLongOrNull() ?: continue
            if (size < 0) throw CodedIOException(ErrorCode.DRV_539)
            result[name] = RemoteFolder.ObjectInfo(name, name, text("getetag"), size)
        }
        val nextToken = doc.getElementsByTagNameNS("DAV:", "sync-token").item(0)?.textContent?.takeIf { it.isNotBlank() }
        if (report && nextToken == null) throw CodedIOException(ErrorCode.DRV_540)
        val state = org.json.JSONObject().put("token", nextToken ?: "").put("files", org.json.JSONArray(result.values.map {
            org.json.JSONObject().put("name", it.name).put("tag", it.tag ?: "").put("size", it.size)
        }))
        indexDirectory?.let { DeltaStore.atomic(it.resolve("webdav-index.json"), state.toString().toByteArray()) }
        indexed = result; syncToken = nextToken
        return result.values.toList()
    }
    override fun refreshObject(name: String): RemoteFolder.ObjectInfo? = request("HEAD", name) { conn, code ->
        if (code == 404) null else {
            if (code != 200) failed(code)
            val size = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: return@request null
            RemoteFolder.ObjectInfo(name, name, conn.getHeaderField("ETag"), size).also { indexed?.put(name, it) }
        }
    }
    override fun putObject(name: String, body: File, properties: Map<String, String>, journal: File): Int =
        put(name, "application/octet-stream", body.length(), null) { dest -> body.inputStream().use { it.copyTo(dest) } }.also {
            if (it in 200..299) indexed?.put(name, RemoteFolder.ObjectInfo(name, name, null, body.length()))
        }
    override fun deleteObject(item: RemoteFolder.ObjectInfo): Boolean {
        val tag = item.tag?.takeIf { it.startsWith('"') && it.endsWith('"') } ?: return false
        return request("DELETE", item.name, prepare = { it.setRequestProperty("If-Match", tag) }) { _, code ->
            if (code == 412) false else { if (code !in 200..299 && code != 404) failed(code); indexed?.remove(item.name); true }
        }
    }
    override fun presence(): (String) -> Boolean = indexed?.keys?.toSet()?.let { known -> { name -> name in known } } ?: { true }

    override fun stamp(name: String): String? = request("HEAD", name) { conn, code ->
        when (code) {
            200 -> conn.getHeaderField("ETag")?.takeIf { it.startsWith("\"") && it.endsWith("\"") }
            404 -> "missing"
            405, 501 -> null
            else -> failed(code)
        }
    }

    override fun get(name: String, limit: Long): Reply = request("GET", name) { conn, code ->
        when (code) {
            200 -> Reply(code, conn.getHeaderField("ETag"), conn.inputStream.use {
                val output = java.io.ByteArrayOutputStream()
                limitedCopy(it, output, limit)
                output.toByteArray()
            })
            404 -> Reply(code, null, byteArrayOf())
            else -> failed(code)
        }
    }

    override fun download(name: String, out: File, limit: Long, progress: ((Long) -> Unit)?) = request("GET", name) { conn, code ->
        if (code == 404) throw CodedFileNotFoundException(ErrorCode.DRV_541)
        if (code != 200) failed(code)
        conn.inputStream.use { input -> out.outputStream().use { limitedCopy(input, it.counting(progress), limit) } }
        Unit
    }

    override fun delete(name: String) = request("DELETE", name) { _, code ->
        if (code !in 200..299 && code != 404) failed(code)
    }

    override fun putNew(name: String, body: File): Int = put(name, "application/zip", body.length(), null) { dest ->
        body.inputStream().use { it.copyTo(dest) }
    }

    override fun putIndex(name: String, bytes: ByteArray, tag: String?): Int = put(
        name, "application/json; charset=utf-8", bytes.size.toLong(), tag
    ) { it.write(bytes) }

    private fun put(name: String, type: String, size: Long, tag: String?, write: (OutputStream) -> Unit): Int =
        request("PUT", name, prepare = { conn ->
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", type)
            if (tag == null) conn.setRequestProperty("If-None-Match", "*")
            else conn.setRequestProperty("If-Match", tag)
            conn.setFixedLengthStreamingMode(size)
            conn.outputStream.use(write)
        }) { _, code ->
            if (code !in 200..299 && code != 412) failed(code)
            code
        }

    private fun <T> request(method: String, name: String, prepare: (HttpsURLConnection) -> Unit = {},
                            result: (HttpsURLConnection, Int) -> T): T {
        SyncGate.checkpoint()
        if (name.isNotEmpty()) require(REMOTE_NAME.matches(name))
        val conn = connect(root.resolve(name).toURL())
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 12_000
            conn.readTimeout = 25_000
            try { conn.requestMethod = method } catch (_: java.net.ProtocolException) {
                conn.requestMethod = "POST"; conn.setRequestProperty("X-HTTP-Method-Override", method)
            }
            conn.setRequestProperty("Authorization", authorization)
            conn.setRequestProperty("Accept-Encoding", "identity")
            prepare(conn)
            val code = conn.responseCode
            if (code in 300..399) throw CodedIOException(ErrorCode.DRV_542)
            if (code == 429 || code in 500..599) throw SyncHttpFailure(ErrorCode.DRV_543.line(code), code == 507, SyncRetry.retryAfter(conn.getHeaderField("Retry-After")))
            return result(conn, code)
        } finally {
            conn.disconnect()
        }
    }

    private fun failed(code: Int): Nothing {
        if (code == 401 || code == 403) throw SyncAuthorizationRequired(ErrorCode.DRV_544.line())
        throw CodedIOException(when (code) {
        401, 403 -> ErrorCode.DRV_554.line(code)
        404, 409 -> ErrorCode.DRV_555.line(code)
        405 -> ErrorCode.DRV_556.line()
        507 -> ErrorCode.DRV_557.line()
        else -> ErrorCode.DRV_543.line(code)
    })
    }
}

internal fun limitedCopy(input: InputStream, output: OutputStream, cap: Long): Long {
    val bytes = ByteArray(32 * 1024)
    var written = 0L
    while (true) {
        SyncGate.checkpoint()
        val count = input.read(bytes)
        if (count == -1) return written
        written += count
        if (written > cap) throw CodedIOException(ErrorCode.DRV_545)
        output.write(bytes, 0, count)
    }
}
