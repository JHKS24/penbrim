package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.util.UUID
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class DriveUpload(private val drive: DriveFolder) {
    fun put(name: String, file: File, properties: Map<String, String>, journal: File, index: DriveChanges?): Int {
        require(REMOTE_NAME.matches(name))
        if (index?.pick(name) != null) { journal.delete(); return 412 }
        val prior = journal.takeIf { it.isFile }?.let { JSONObject(it.readText()) }
        fun existsOnDrive(): Boolean = if (index != null) index.lookup(drive, name) != null else drive.size(name) != null
        if (prior != null && existsOnDrive()) { journal.delete(); return 412 }
        val state = prior ?: JSONObject().put("name", name).put("size", file.length()).put("offset", 0)
        if (state.getString("name") != name || state.getLong("size") != file.length()) throw CodedIOException(ErrorCode.DRV_520)
        fun save() = DriveChanges.atomic(journal, state.toString().toByteArray())
        save()
        val meta = JSONObject().put("name", name).put("parents", JSONArray().put("appDataFolder")).put("properties", JSONObject(properties))
        val info = if (file.length() <= 5_000_000) {
            val boundary = "penlens-${UUID.randomUUID()}"
            val prefix = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray()
            val suffix = "\r\n--$boundary--\r\n".toByteArray()
            drive.call("POST", "/upload/drive/v3/files?uploadType=multipart&fields=${DriveChanges.enc(DriveChanges.FIELDS)}", prepare = { conn ->
                drive.send(conn, "multipart/related; boundary=$boundary", prefix.size + file.length() + suffix.size) { out ->
                    out.write(prefix); file.inputStream().use { it.copyTo(out) }; out.write(suffix)
                }
            }) { conn, code -> if (code !in 200..201) drive.failed(conn, code); drive.json(drive.body(conn)) }
        } else {
            var complete: JSONObject? = null
            var probeSavedSession = state.has("session")
            var expired = false
            var restarts = 0
            fun expireSession(): JSONObject? {
                state.remove("session")
                state.put("offset", 0)
                save()
                expired = true
                return null
            }
            while (complete == null) {
                SyncGate.checkpoint()
                if (!state.has("session")) {
                    if (expired) {
                        if (existsOnDrive()) { journal.delete(); return 412 }
                        if (restarts >= MAX_SESSION_RESTARTS) throw CodedIOException(ErrorCode.DRV_522)
                        restarts++
                        expired = false
                    }
                    val bytes = meta.toString().toByteArray()
                    val session = drive.call("POST", "/upload/drive/v3/files?uploadType=resumable&fields=${DriveChanges.enc(DriveChanges.FIELDS)}", prepare = { conn ->
                        conn.setRequestProperty("X-Upload-Content-Type", "application/octet-stream")
                        conn.setRequestProperty("X-Upload-Content-Length", file.length().toString())
                        drive.send(conn, "application/json; charset=UTF-8", bytes.size.toLong()) { it.write(bytes) }
                    }) { conn, code -> if (code != 200) drive.failed(conn, code); conn.getHeaderField("Location") ?: throw CodedIOException(ErrorCode.DRV_521) }
                    state.put("session", drive.uploadPath(session)).put("offset", 0)
                    save()
                } else if (probeSavedSession) {
                    probeSavedSession = false
                    complete = drive.call("PUT", state.getString("session"), prepare = { conn ->
                        conn.setRequestProperty("Content-Range", "bytes */${file.length()}")
                        drive.send(conn, "application/octet-stream", 0) {}
                    }) { conn, code ->
                        when (code) {
                            200, 201 -> drive.json(drive.body(conn))
                            308 -> { state.put("offset", offset(conn.getHeaderField("Range"), file.length())); save(); null }
                            404, 410 -> expireSession()
                            else -> drive.failed(conn, code)
                        }
                    }
                    if (complete != null || !state.has("session")) continue
                }
                val position = state.getLong("offset")
                val count = minOf(8L * 1024 * 1024, file.length() - position)
                if (count <= 0) throw CodedIOException(ErrorCode.DRV_522)
                complete = drive.call("PUT", state.getString("session"), prepare = { conn ->
                    conn.setRequestProperty("Content-Range", "bytes $position-${position + count - 1}/${file.length()}")
                    drive.send(conn, "application/octet-stream", count) { out ->
                        RandomAccessFile(file, "r").use { input ->
                            input.seek(position); var remaining = count; val b = ByteArray(65536)
                            while (remaining > 0) { val n = input.read(b, 0, minOf(b.size.toLong(), remaining).toInt()); if (n < 0) throw CodedIOException(ErrorCode.DRV_523); out.write(b, 0, n); remaining -= n }
                        }
                    }
                }) { conn, code ->
                    when (code) {
                        200, 201 -> drive.json(drive.body(conn))
                        308 -> { val next = offset(conn.getHeaderField("Range"), file.length()); if (next <= position) throw CodedIOException(ErrorCode.DRV_524); state.put("offset", next); save(); null }
                        404, 410 -> expireSession()
                        else -> drive.failed(conn, code)
                    }
                }
            }
            checkNotNull(complete)
        }
        val item = DriveChanges.remote(info) ?: throw CodedIOException(ErrorCode.DRV_525)
        if (item.name != name || item.size != file.length()) throw CodedIOException(ErrorCode.DRV_526)
        index?.remember(item)
        journal.delete()
        return 201
    }
    private companion object {
        const val MAX_SESSION_RESTARTS = 2
    }

    private fun offset(range: String?, size: Long): Long {
        if (range == null) return 0
        val last = Regex("bytes=0-([0-9]+)").matchEntire(range)?.groupValues?.get(1)?.toLongOrNull() ?: throw CodedIOException(ErrorCode.DRV_527)
        return (last + 1).also { if (it !in 1..size) throw CodedIOException(ErrorCode.DRV_528) }
    }
}
