package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class DriveChanges private constructor(private val directory: File) {
    private val files = linkedMapOf<String, RemoteFolder.ObjectInfo>()
    private val pending = linkedSetOf<String>()
    private var token: String? = null
    private var version = 0L
    private var loaded = false
    private var fallback = false
    private var fallbackAt = 0L
    private var rebuilt = 0L
    internal var clock: () -> Long = { System.currentTimeMillis() }
    private val rows get() = directory.resolve("files")
    private val state get() = directory.resolve("state.json")
    private val journal get() = directory.resolve("transaction.json")
    private fun encoded(item: RemoteFolder.ObjectInfo) = JSONObject().put("id", item.id).put("name", item.name).put("size", item.size)
        .put("tag", item.tag ?: JSONObject.NULL).put("created", item.created).put("properties", JSONObject(item.properties))
    private fun decoded(o: JSONObject): RemoteFolder.ObjectInfo {
        val id = o.getString("id"); val name = o.getString("name"); val size = o.getLong("size")
        if (!ID.matches(id) || !REMOTE_NAME.matches(name) || size < 0) throw CodedIOException(ErrorCode.DRV_504)
        val props = o.optJSONObject("properties") ?: JSONObject()
        return RemoteFolder.ObjectInfo(name, id, if (o.isNull("tag")) null else o.getString("tag"), size, o.optString("created"),
            props.keys().asSequence().associateWith { props.getString(it) })
    }
    private fun load() {
        if (loaded) return
        rows.mkdirs()
        try {
            if (journal.isFile) applyTransaction(JSONObject(journal.readText()))
            val s = JSONObject(state.readText())
            token = s.getString("token").takeIf { it.isNotEmpty() }
            fallback = s.optBoolean("fallback", false)
            fallbackAt = s.optLong("fallbackAt", 0L)
            rebuilt = s.optLong("rebuilt", 0L)
            val ids = s.optJSONArray("pending") ?: JSONArray()
            repeat(ids.length()) { pending += ids.getString(it) }
            rows.listFiles().orEmpty().filter { it.extension == "json" }.forEach { file -> decoded(JSONObject(file.readText())).let { files[it.id] = it } }
        } catch (_: Exception) { files.clear(); pending.clear(); token = null; fallback = false; fallbackAt = 0L; rebuilt = 0L; rows.deleteRecursively(); rows.mkdirs(); state.delete(); journal.delete() }
        loaded = true
    }
    fun current(): List<RemoteFolder.ObjectInfo> { load(); return files.values.toList() }
    private fun applyTransaction(tx: JSONObject) {
        rows.mkdirs()
        val updates = tx.getJSONArray("updates")
        repeat(updates.length()) { i ->
            val o = updates.getJSONObject(i); val id = o.getString("id"); if (!ID.matches(id)) throw CodedIOException(ErrorCode.DRV_505)
            if (o.optBoolean("removed", false)) rows.resolve("$id.json").delete()
            else atomic(rows.resolve("$id.json"), o.toString().toByteArray())
        }
        atomic(state, tx.getJSONObject("state").toString().toByteArray())
        journal.delete()
    }
    private fun commit(next: String?, updates: Map<String, RemoteFolder.ObjectInfo?>, reset: Boolean = false) {
        if (!reset && updates.all { (id, file) -> files[id] == file }) { token = next; return }
        val nextFiles = if (reset) linkedMapOf() else LinkedHashMap(files)
        updates.forEach { (id, item) -> if (item == null) nextFiles.remove(id) else nextFiles[id] = item }
        val nextPending = pending + updates.keys
        val changes = LinkedHashMap(updates)
        if (reset) (files.keys - nextFiles.keys).forEach { changes[it] = null }
        val nextRebuilt = if (reset) clock() else rebuilt
        val tx = JSONObject().put("updates", JSONArray(changes.map { (id, item) -> item?.let(::encoded) ?: JSONObject().put("id", id).put("removed", true) }))
            .put("state", stateJson(next, nextPending, nextRebuilt))
        atomic(journal, tx.toString().toByteArray())
        applyTransaction(tx)
        version++
        files.clear(); files.putAll(nextFiles); token = next; pending.clear(); pending.addAll(nextPending); rebuilt = nextRebuilt
    }
    fun remember(item: RemoteFolder.ObjectInfo) { load(); commit(token, mapOf(item.id to item)) }
    fun remove(id: String) { load(); commit(token, mapOf(id to null)) }
    fun settle() {
        load()
        if (pending.isEmpty()) return
        pending.clear()
        atomic(state, stateJson(token, emptyList(), rebuilt).toString().toByteArray())
    }
    private fun stateJson(next: String?, pending: Collection<String>, rebuilt: Long) = JSONObject().put("token", next ?: "")
        .put("fallback", fallback).put("fallbackAt", fallbackAt).put("pending", JSONArray(pending.toList())).put("rebuilt", rebuilt)
    fun refresh(drive: DriveFolder): List<RemoteFolder.ObjectInfo> { poll(drive); return current() }
    fun poll(drive: DriveFolder): Long {
        load()
        val now = clock()
        if (now - rebuilt !in 0 until DAY_MS) token = null
        if (fallback && now - fallbackAt !in 0 until DAY_MS) fallback = false
        if (token == null || fallback) {
            val start = if (fallback) null else drive.call("GET", "/drive/v3/changes/startPageToken?fields=startPageToken") { conn, code ->
                when (code) {
                    200 -> drive.json(drive.body(conn)).getString("startPageToken")
                    404, 405, 501 -> { fallback = true; fallbackAt = now; null }
                    else -> drive.failed(conn, code)
                }
            }
            val all = listing(drive)
            if (start == null) { commit(null, all.associateBy { it.id }, reset = true); return version }
            val caught = changes(drive, start, all.associate { it.id to (it as RemoteFolder.ObjectInfo?) }.toMutableMap())
            commit(caught.first, caught.second, reset = true)
        } else {
            try {
                val caught = changes(drive, token!!, mutableMapOf())
                commit(caught.first, caught.second)
            } catch (_: RejectedToken) {
                token = null
                return poll(drive)
            }
        }
        return version
    }
    fun lookup(drive: DriveFolder, name: String): RemoteFolder.ObjectInfo? {
        load()
        val found = listing(drive, "name = '$name' and trashed = false")
        val updates = found.associateByTo(linkedMapOf()) { it.id }.mapValuesTo(linkedMapOf<String, RemoteFolder.ObjectInfo?>()) { it.value }
        files.values.filter { it.name == name && it.id !in updates }.forEach { updates[it.id] = null }
        commit(token, updates)
        return pick(name)
    }
    fun pick(name: String): RemoteFolder.ObjectInfo? = current().filter { it.name == name }.minWithOrNull(compareBy({ it.created }, { it.id }))
    private fun listing(drive: DriveFolder, query: String = "trashed = false"): List<RemoteFolder.ObjectInfo> {
        val all = mutableListOf<RemoteFolder.ObjectInfo>(); var page: String? = null; val seen = mutableSetOf<String>()
        do {
            val path = "/drive/v3/files?spaces=appDataFolder&pageSize=1000&q=${enc(query)}&fields=${enc("nextPageToken,incompleteSearch,files($FIELDS)")}" +
                (page?.let { "&pageToken=${enc(it)}" } ?: "")
            val reply = drive.call("GET", path) { conn, code -> if (code != 200) drive.failed(conn, code); drive.json(drive.body(conn)) }
            if (reply.optBoolean("incompleteSearch", false)) throw CodedIOException(ErrorCode.DRV_506)
            val list = reply.getJSONArray("files")
            repeat(list.length()) { remote(list.getJSONObject(it))?.let(all::add) }
            if (all.size > 1_000_000) throw CodedIOException(ErrorCode.DRV_507)
            page = reply.optString("nextPageToken").takeIf { it.isNotEmpty() }
            if (page != null && !seen.add(page!!)) throw CodedIOException(ErrorCode.DRV_508)
        } while (page != null)
        return all
    }
    private fun changes(drive: DriveFolder, start: String, updates: MutableMap<String, RemoteFolder.ObjectInfo?>): Pair<String, Map<String, RemoteFolder.ObjectInfo?>> {
        var page = start; val seen = mutableSetOf<String>()
        while (true) {
            if (!seen.add(page)) throw CodedIOException(ErrorCode.DRV_509)
            val path = "/drive/v3/changes?pageToken=${enc(page)}&spaces=appDataFolder&restrictToMyDrive=false&includeRemoved=true&pageSize=1000&fields=" +
                enc("nextPageToken,newStartPageToken,changes(fileId,removed,time,file($FIELDS))")
            val reply = drive.call("GET", path) { conn, code ->
                if (code == 410 || code == 400) throw RejectedToken()
                if (code != 200) drive.failed(conn, code)
                drive.json(drive.body(conn))
            }
            val list = reply.getJSONArray("changes")
            repeat(list.length()) { i ->
                val change = list.getJSONObject(i); val id = change.optString("fileId")
                if (!ID.matches(id)) return@repeat
                val file = change.optJSONObject("file")
                updates[id] = if (change.optBoolean("removed", false) || file?.optBoolean("trashed", false) == true) null
                    else file?.let(::remote)
            }
            val next = reply.optString("nextPageToken")
            if (next.isNotEmpty()) { page = next; continue }
            val token = reply.optString("newStartPageToken")
            if (token.isEmpty()) throw CodedIOException(ErrorCode.DRV_510)
            return token to updates
        }
    }
    private class RejectedToken : IOException()
    companion object {
        private val instances = mutableMapOf<String, DriveChanges>()
        fun at(directory: File): DriveChanges = synchronized(instances) { instances.getOrPut(directory.absolutePath) { DriveChanges(directory) } }
        const val FIELDS = "id,name,size,version,createdTime,modifiedTime,properties,trashed"
        val ID = Regex("[A-Za-z0-9_-]{1,256}")
        private const val DAY_MS = 86_400_000L
        fun remote(o: JSONObject): RemoteFolder.ObjectInfo? {
            val name = o.optString("name"); if (!REMOTE_NAME.matches(name) || o.optBoolean("trashed", false)) return null
            val id = o.getString("id"); val version = o.getString("version"); val size = o.optString("size", "0").toLongOrNull()
            if (!ID.matches(id) || version.toLongOrNull() == null || size == null || size < 0) throw CodedIOException(ErrorCode.DRV_511)
            val props = o.optJSONObject("properties") ?: JSONObject()
            return RemoteFolder.ObjectInfo(name, id, "\"$id.$version\"", size, o.optString("createdTime"), props.keys().asSequence().associateWith { props.getString(it) })
        }
        fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        fun atomic(file: File, bytes: ByteArray) {
            file.parentFile!!.mkdirs()
            val temp = File.createTempFile(".delta-", ".tmp", file.parentFile)
            try { temp.outputStream().use { it.write(bytes); it.fd.sync() }; Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
            finally { temp.delete() }
        }
    }
}
