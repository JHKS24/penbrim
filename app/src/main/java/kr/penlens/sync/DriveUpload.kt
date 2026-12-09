package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.util.UUID

internal class DriveUpload(private val drive: DriveFolder) {
    fun put(name: String, file: File, properties: Map<String, String>, journal: File, index: DriveChanges?): Int {
        require(REMOTE_NAME.matches(name))
        if (index?.pick(name) != null) return 412
        val prior = journal.takeIf { it.isFile }?.let { JSONObject(it.readText()) }
        if (prior != null && index?.lookup(drive, name) != null) return 412
        val state = prior ?: JSONObject().put("name", name).put("size", file.length()).put("offset", 0)
        if (state.getString("name") != name || state.getLong("size") != file.length()) throw IOException("업로드 재시도 파일이 달라요.")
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
            var resumes = 0
            while (complete == null) {
                SyncGate.checkpoint()
                if (!state.has("session")) {
                    val bytes = meta.toString().toByteArray()
                    val session = drive.call("POST", "/upload/drive/v3/files?uploadType=resumable&fields=${DriveChanges.enc(DriveChanges.FIELDS)}", prepare = { conn ->
                        conn.setRequestProperty("X-Upload-Content-Type", "application/octet-stream")
                        conn.setRequestProperty("X-Upload-Content-Length", file.length().toString())
                        drive.send(conn, "application/json; charset=UTF-8", bytes.size.toLong()) { it.write(bytes) }
                    }) { conn, code -> if (code != 200) drive.failed(conn, code); conn.getHeaderField("Location") ?: throw IOException("Drive 업로드 주소가 없어요.") }
                    state.put("session", drive.uploadPath(session)).put("offset", 0)
                    save()
                } else if (resumes++ == 0) {
                    complete = drive.call("PUT", state.getString("session"), prepare = { conn ->
                        conn.setRequestProperty("Content-Range", "bytes */${file.length()}")
                        drive.send(conn, "application/octet-stream", 0) {}
                    }) { conn, code ->
                        when (code) {
                            200, 201 -> drive.json(drive.body(conn))
                            308 -> { state.put("offset", offset(conn.getHeaderField("Range"), file.length())); save(); null }
                            404, 410 -> { state.remove("session"); state.put("offset", 0); save(); null }
                            else -> drive.failed(conn, code)
                        }
                    }
                    if (complete != null || !state.has("session")) continue
                }
                val position = state.getLong("offset")
                val count = minOf(8L * 1024 * 1024, file.length() - position)
                if (count <= 0) throw IOException("Drive 업로드 완료를 확인하지 못했어요. 다시 시도해 주세요.")
                complete = drive.call("PUT", state.getString("session"), prepare = { conn ->
                    conn.setRequestProperty("Content-Range", "bytes $position-${position + count - 1}/${file.length()}")
                    drive.send(conn, "application/octet-stream", count) { out ->
                        RandomAccessFile(file, "r").use { input ->
                            input.seek(position); var remaining = count; val b = ByteArray(65536)
                            while (remaining > 0) { val n = input.read(b, 0, minOf(b.size.toLong(), remaining).toInt()); if (n < 0) throw IOException("업로드 파일이 짧아졌어요."); out.write(b, 0, n); remaining -= n }
                        }
                    }
                }) { conn, code ->
                    when (code) {
                        200, 201 -> drive.json(drive.body(conn))
                        308 -> { val next = offset(conn.getHeaderField("Range"), file.length()); if (next <= position) throw IOException("Drive 업로드가 진행되지 않아요."); state.put("offset", next); save(); null }
                        404, 410 -> { state.remove("session"); state.put("offset", 0); save(); null }
                        else -> drive.failed(conn, code)
                    }
                }
            }
            checkNotNull(complete)
        }
        val item = DriveChanges.remote(info) ?: throw IOException("Drive 업로드 확인이 올바르지 않아요.")
        if (item.name != name || item.size != file.length()) throw IOException("Drive에 저장한 크기가 달라요.")
        index?.remember(item)
        journal.delete()
        return 201
    }
    private fun offset(range: String?, size: Long): Long {
        if (range == null) return 0
        val last = Regex("bytes=0-([0-9]+)").matchEntire(range)?.groupValues?.get(1)?.toLongOrNull() ?: throw IOException("Drive 재개 범위가 올바르지 않아요.")
        return (last + 1).also { if (it !in 1..size) throw IOException("Drive 재개 범위가 파일을 넘었어요.") }
    }
}
