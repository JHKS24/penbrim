package kr.penlens.sync

import kr.penlens.sync.RemoteFolder.Reply
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.net.ProtocolException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.net.ssl.HttpsURLConnection

interface DriveTokens {
    fun token(): String
    fun refused(token: String)
}

data class DriveAccount(val id: String, val email: String)

class GoogleDriveTarget(val tokens: DriveTokens, internal val api: String = DRIVE_API,
                        val seal: DriveSeal? = null, internal val accountId: String? = null) : CloudTarget {
    override fun toString() = "GoogleDriveTarget"
}

fun googleDriveAccount(target: GoogleDriveTarget): DriveAccount = DriveFolder(target).account()

internal const val DRIVE_API = "https://www.googleapis.com"

internal class DriveFolder(
    private val target: GoogleDriveTarget,
    private var indexDirectory: File? = null,
    private val connect: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }
) : RemoteFolder {
    private data class Item(val id: String, val version: Long, val created: String)
    private val api: URI = URI(target.api.trimEnd('/')).also {
        if (!it.scheme.equals("https", true) || it.host.isNullOrBlank() || it.rawUserInfo != null)
            throw IOException("Google Drive 주소가 올바르지 않아요.")
    }

    internal fun indexed(directory: File): DriveFolder { indexDirectory = directory; return this }
    private val index get() = indexDirectory?.let(DriveChanges::at)
    fun pollChanges(): Long = checkNotNull(index).poll(this)
    fun account(cached: Boolean = false): DriveAccount {
        if (cached) {
            target.accountId?.let { return DriveAccount(it, "") }
            synchronized(accounts) { accounts[target.tokens]?.let { return it } }
        }
        val user = json(call("GET", "/drive/v3/about?fields=" + enc("user(emailAddress,permissionId)")) { conn, code ->
            if (code != 200) failed(conn, code)
            body(conn)
        }).optJSONObject("user") ?: throw IOException("Google 계정 정보를 받지 못했어요.")
        val id = user.optString("permissionId")
        if (!Regex("[A-Za-z0-9_-]{1,128}").matches(id)) throw IOException("Google 계정 정보를 받지 못했어요.")
        return DriveAccount(id, user.optString("emailAddress").take(320)).also { synchronized(accounts) { accounts[target.tokens] = it } }
    }

    override fun ensureMode() { if (get(Keyring.NAME, 65536).code == 200) throw DriveLocked() }
    override fun settled() { index?.settle() }
    override fun objects(refresh: Boolean): List<RemoteFolder.ObjectInfo>? = index?.let { if (refresh) it.refresh(this) else it.current() }
    override fun refreshObject(name: String): RemoteFolder.ObjectInfo? = index?.lookup(this, name)
    override fun getObject(item: RemoteFolder.ObjectInfo, limit: Long): Reply {
        val out = ByteArrayOutputStream()
        return if (media(item.id, out, limit) == 404) Reply(404, null, byteArrayOf()) else Reply(200, item.tag, out.toByteArray())
    }
    override fun downloadObject(item: RemoteFolder.ObjectInfo, out: File, limit: Long) {
        val code = out.outputStream().use { media(item.id, it, limit) }
        if (code != 200) throw FileNotFoundException("Drive 파일이 없어졌어요.")
    }
    override fun deleteObject(item: RemoteFolder.ObjectInfo): Boolean {
        val current = call("GET", "/drive/v3/files/${item.id}?fields=id,version,size") { conn, code ->
            if (code == 404) null else { if (code != 200) failed(conn, code); json(body(conn)) }
        }
        if (current == null) { index?.remove(item.id); return true }
        if (item.tag != "\"${item.id}.${current.getString("version")}\"" || current.getString("size").toLong() != item.size) return false
        remove(item.id); index?.remove(item.id)
        return true
    }
    override fun putObject(name: String, body: File, properties: Map<String, String>, journal: File): Int =
        DriveUpload(this).put(name, body, properties, journal, index)

    override fun stamp(name: String): String = find(name)?.let { "\"${it.id}.${it.version}\"" } ?: "missing"

    override fun get(name: String, limit: Long): Reply {
        val item = find(name) ?: return Reply(404, null, byteArrayOf())
        val out = ByteArrayOutputStream()
        if (media(item.id, out, limit) == 404) return Reply(404, null, byteArrayOf())
        return Reply(200, "\"${item.id}.${item.version}\"", out.toByteArray())
    }

    override fun download(name: String, out: File, limit: Long, progress: ((Long) -> Unit)?) {
        val item = find(name) ?: index?.let { it.lookup(this, name); find(name) }
            ?: throw FileNotFoundException("Google Drive에서 노트 파일을 찾지 못했어요.")
        val code = out.outputStream().use { media(item.id, it.counting(progress), limit) }
        if (code != 200) throw FileNotFoundException("Google Drive에서 노트 파일을 찾지 못했어요.")
    }

    override fun delete(name: String) {
        for (item in list(name)) remove(item.id)
    }

    override fun acknowledge(name: String, tag: String?): Boolean {
        val parts = tag?.removeSurrounding("\"")?.split('.') ?: return false
        if (parts.size != 2 || !ID.matches(parts[0])) return false
        val current = list(name).firstOrNull { it.id == parts[0] } ?: return true
        if (current.version.toString() != parts[1]) return false
        remove(current.id)
        return true
    }

    override fun putNew(name: String, body: File): Int {
        if (find(name) != null) return 412
        create(name, "application/zip", body.length()) { out -> body.inputStream().use { it.copyTo(out) } }
        return 201
    }

    override fun putIndex(name: String, bytes: ByteArray, tag: String?): Int {
        if (tag == null) {
            if (find(name) != null) return 412
            val made = create(name, JSON_TYPE, bytes.size.toLong()) { it.write(bytes) }
            if (find(name)?.id != made) { SyncGate.attempt { remove(made) }; return 412 }
            return 201
        }
        val parts = tag.removeSurrounding("\"").split('.')
        val id = parts.getOrNull(0)?.takeIf { ID.matches(it) } ?: return 412
        val version = parts.getOrNull(1)?.toLongOrNull() ?: return 412
        if (parts.size != 2 || find(name)?.id != id) return 412
        val now = call("GET", "/drive/v3/files/$id?fields=" + enc("id,version")) { conn, code ->
            when (code) {
                200 -> json(body(conn)).optString("version").toLongOrNull()
                404 -> null
                else -> failed(conn, code)
            }
        }
        if (now != version) { index?.lookup(this, name); return 412 }
        call("PATCH", "/upload/drive/v3/files/$id?uploadType=media&fields=id", prepare = { conn ->
            send(conn, JSON_TYPE, bytes.size.toLong()) { it.write(bytes) }
        }) { conn, code -> if (code != 200) failed(conn, code) }
        index?.lookup(this, name)
        return 200
    }

    override val sizes get() = true

    override fun presence(): (String) -> Boolean {
        index?.let { val names = it.current().mapTo(hashSetOf()) { item -> item.name }; return { name -> name in names } }
        val known = names().toHashSet()
        return { it in known }
    }

    override fun size(name: String): Long? {
        require(REMOTE_NAME.matches(name))
        index?.let { return it.pick(name)?.size }
        val query = "spaces=appDataFolder&pageSize=100&q=" + enc("name = '$name' and trashed = false") +
            "&fields=" + enc("files(id,size,createdTime)")
        val files = json(call("GET", "/drive/v3/files?$query") { conn, code ->
            if (code != 200) failed(conn, code)
            body(conn)
        }).optJSONArray("files") ?: throw IOException("Google Drive 응답을 읽지 못했어요.")
        val first = (0 until files.length()).map { files.getJSONObject(it) }
            .minWithOrNull(compareBy({ it.optString("createdTime") }, { it.optString("id") })) ?: return null
        return first.optString("size").toLongOrNull() ?: throw IOException("Google Drive 응답을 읽지 못했어요.")
    }

    fun names(): List<String> {
        index?.let { return it.current().map { item -> item.name }.distinct() }
        val out = mutableListOf<String>()
        var page: String? = null
        do {
            val query = "spaces=appDataFolder&pageSize=1000&q=" + enc("trashed = false") +
                "&fields=" + enc("nextPageToken,files(name)") + (page?.let { "&pageToken=" + enc(it) } ?: "")
            val reply = json(call("GET", "/drive/v3/files?$query") { conn, code ->
                if (code != 200) failed(conn, code)
                body(conn)
            })
            val files = reply.optJSONArray("files") ?: throw IOException("Google Drive 응답을 읽지 못했어요.")
            for (i in 0 until files.length()) files.getJSONObject(i).optString("name").takeIf { REMOTE_NAME.matches(it) }?.let(out::add)
            page = reply.optString("nextPageToken").takeIf { it.isNotEmpty() }
        } while (page != null && out.size < 100_000)
        return out.distinct()
    }

    private fun list(name: String): List<Item> {
        require(REMOTE_NAME.matches(name))
        index?.let { cache ->
            return cache.current().filter { it.name == name }.map {
                Item(it.id, it.tag!!.removeSurrounding("\"").substringAfter('.').toLong(), it.created)
            }.sortedWith(compareBy({ it.created }, { it.id }))
        }
        val query = "spaces=appDataFolder&pageSize=100&q=" + enc("name = '$name' and trashed = false") +
            "&fields=" + enc("files(id,version,createdTime)")
        val files = json(call("GET", "/drive/v3/files?$query") { conn, code ->
            if (code != 200) failed(conn, code)
            body(conn)
        }).optJSONArray("files") ?: throw IOException("Google Drive 응답을 읽지 못했어요.")
        return List(files.length()) { i ->
            val file = files.getJSONObject(i)
            val id = file.optString("id")
            val version = file.optString("version").toLongOrNull()
            if (!ID.matches(id) || version == null) throw IOException("Google Drive 응답을 읽지 못했어요.")
            Item(id, version, file.optString("createdTime"))
        }.sortedWith(compareBy({ it.created }, { it.id }))
    }

    private fun find(name: String): Item? = list(name).firstOrNull()

    private fun media(id: String, out: OutputStream, limit: Long): Int =
        call("GET", "/drive/v3/files/$id?alt=media") { conn, code ->
            when (code) {
                200 -> { conn.inputStream.use { limitedCopy(it, out, limit) }; 200 }
                404 -> 404
                else -> failed(conn, code)
            }
        }

    private fun remove(id: String) {
        call("DELETE", "/drive/v3/files/$id") { conn, code ->
            if (code !in 200..299 && code != 404) failed(conn, code)
        }
        index?.remove(id)
    }

    internal fun uploadPath(session: String): String {
        val address = runCatching { URI(session) }.getOrNull()
        if (address == null || !address.scheme.equals("https", true) || address.host != api.host || address.port != api.port ||
            address.rawUserInfo != null || address.rawFragment != null || address.rawPath != "/upload/drive/v3/files" || address.rawQuery == null)
            throw IOException("Google Drive 업로드 주소가 올바르지 않아요.")
        return address.rawPath + "?" + address.rawQuery
    }
    private fun create(name: String, type: String, size: Long, write: (OutputStream) -> Unit): String {
        require(REMOTE_NAME.matches(name))
        val meta = JSONObject().put("name", name).put("parents", org.json.JSONArray().put("appDataFolder"))
            .toString().toByteArray(StandardCharsets.UTF_8)
        val session = call("POST", "/upload/drive/v3/files?uploadType=resumable&fields=id", prepare = { conn ->
            conn.setRequestProperty("X-Upload-Content-Type", type)
            conn.setRequestProperty("X-Upload-Content-Length", size.toString())
            send(conn, JSON_TYPE, meta.size.toLong()) { it.write(meta) }
        }) { conn, code ->
            if (code != 200) failed(conn, code)
            conn.getHeaderField("Location") ?: throw IOException("Google Drive 업로드를 시작하지 못했어요.")
        }
        val address = runCatching { URI(session) }.getOrNull()
        if (address == null || !address.scheme.equals("https", true) || address.host != api.host ||
            address.port != api.port || address.rawUserInfo != null || address.rawPath != "/upload/drive/v3/files"
        ) throw IOException("Google Drive 업로드 주소가 올바르지 않아요.")
        val path = address.rawPath + "?" + address.rawQuery
        val id = call("PUT", path, prepare = { conn -> send(conn, type, size, write) }) { conn, code ->
            if (code != 200 && code != 201) failed(conn, code)
            json(body(conn)).optString("id")
        }
        if (!ID.matches(id)) throw IOException("Google Drive 응답을 읽지 못했어요.")
        index?.lookup(this, name)
        return id
    }

    internal fun send(conn: HttpsURLConnection, type: String, size: Long, write: (OutputStream) -> Unit) {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", type)
        conn.setFixedLengthStreamingMode(size)
        conn.outputStream.use(write)
    }

    internal fun <T> call(method: String, path: String, prepare: (HttpsURLConnection) -> Unit = {},
                         result: (HttpsURLConnection, Int) -> T): T {
        SyncGate.checkpoint()
        fun access(): String = try { target.tokens.token() }
        catch (e: IOException) {
            if (e is SyncAuthorizationRequired) throw e
            throw SyncHttpFailure(e.message ?: "Google 계정에 연결할 수 없어요.", false).apply { initCause(e) }
        }
        var token = access()
        var refreshed = false
        var busy = 0
        while (true) {
            SyncGate.checkpoint()
            val conn = connect(URL(api.toString() + path))
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 12_000
                conn.readTimeout = 30_000
                try { conn.requestMethod = method } catch (_: ProtocolException) {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("X-HTTP-Method-Override", method)
                }
                if (token.isBlank() || token.any { it.isISOControl() || it.isWhitespace() })
                    throw SyncAuthorizationRequired("Google 계정 권한을 받지 못했어요.")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Accept-Encoding", "identity")
                prepare(conn)
                val code = conn.responseCode
                if (code == 401 && !refreshed) {
                    refreshed = true
                    target.tokens.refused(token)
                    token = access()
                    continue
                }
                if ((code == 429 || code in 500..504) && method in setOf("GET", "DELETE") && busy < 2 && !SyncGate.isBackground()) {
                    Thread.sleep(maxOf(SyncRetry.incrementalDelay(busy++), SyncRetry.retryAfter(conn.getHeaderField("Retry-After"))))
                    continue
                }
                if (code in 300..399 && !(code == 308 && method == "PUT" && path.startsWith("/upload/drive/v3/files"))) throw IOException("Google Drive가 다른 주소로 보내 중단했어요.")
                return result(conn, code)
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun body(conn: HttpsURLConnection): String = conn.inputStream.use { input ->
        val out = ByteArrayOutputStream()
        limitedCopy(input, out, 1L shl 20)
        out.toString(StandardCharsets.UTF_8.name())
    }

    internal fun json(text: String): JSONObject = try { JSONObject(text) } catch (_: JSONException) {
        throw IOException("Google Drive 응답을 읽지 못했어요.")
    }

    internal fun failed(conn: HttpsURLConnection, code: Int): Nothing {
        val detail = runCatching {
            conn.errorStream?.use { input ->
                val out = ByteArrayOutputStream()
                runCatching { limitedCopy(input, out, 64L * 1024) }
                out.toString(StandardCharsets.UTF_8.name())
            }
        }.getOrNull().orEmpty()
        fun has(vararg marks: String) = marks.any { detail.contains(it) }
        if (code == 401 || has("insufficientPermissions", "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "insufficientScopes"))
            throw SyncAuthorizationRequired("Google Drive 권한을 다시 확인해야 해요. 설정에서 Google Drive를 다시 연결해 주세요.")
        val retryAfter = conn.getHeaderField("Retry-After")
        throw SyncHttpFailure(when {
            code == 401 -> "Google 계정 권한이 끝났어요. 설정에서 Google Drive를 다시 연결해 주세요."
            has("accessNotConfigured", "SERVICE_DISABLED") ->
                "이 앱의 Google Cloud 프로젝트에서 Google Drive API가 꺼져 있어요."
            has("storageQuotaExceeded") -> "Google Drive 저장 공간이 부족해요."
            code == 429 || has("rateLimitExceeded", "userRateLimitExceeded", "RATE_LIMIT_EXCEEDED") ->
                "Google Drive 요청이 많아요. 잠시 뒤 다시 해 주세요."
            has("insufficientPermissions", "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "insufficientScopes") ->
                "Google Drive 권한이 부족해요. 설정에서 Google Drive를 다시 연결해 주세요."
            code in 500..599 -> "Google Drive가 응답하지 않아요. 잠시 뒤 다시 해 주세요. (HTTP $code)"
            else -> "Google Drive 요청을 완료하지 못했어요. (HTTP $code)"
        }, permanent = (code == 507 || code in 400..499 && code != 429 && !has("rateLimitExceeded", "userRateLimitExceeded", "RATE_LIMIT_EXCEEDED")),
            retryAfterMs = SyncRetry.retryAfter(retryAfter),
            folderWide = retryAfter != null || code in setOf(403, 429, 507) || has("storageQuotaExceeded", "rateLimitExceeded", "userRateLimitExceeded", "RATE_LIMIT_EXCEEDED"))
    }

    private fun enc(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private companion object {
        val accounts = java.util.WeakHashMap<DriveTokens, DriveAccount>()
        const val JSON_TYPE = "application/json; charset=UTF-8"
        val ID = Regex("[A-Za-z0-9_-]{1,200}")
    }
}
