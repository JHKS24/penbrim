package kr.penlens.math

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.logging.Logger

internal class MathFormulas(private val file: File) {
    data class Saved(val id: String, val name: String, val tex: String, val createdAt: Long)

    private var saved = listOf<Saved>()
    private var recent = listOf<String>()

    init {
        if (file.isFile) {
            try {
                val root = mathJson(file.readText())
                val entries = root.rows("saved") {
                    val time = get("createdAt")
                    if (time !is Long && time !is Int) throw JSONException("Expected millisecond timestamp")
                    Saved(string("id"), string("name").cleanName(), string("tex").capped(4000), (time as Number).toLong())
                }
                val history = root.getJSONArray("recent")
                recent = List(history.length()) {
                    (history.get(it) as? String ?: throw JSONException("Expected recent TeX")).capped(4000)
                }.distinct().take(24)
                saved = entries.sortedByDescending { it.createdAt }.distinctBy { it.tex }.take(500)
            } catch (_: JSONException) {
                val broken = File(file.path + ".broken")
                val target = if (broken.exists()) File(file.path + "." + UUID.randomUUID() + ".broken") else broken
                Files.move(file.toPath(), target.toPath())
            }
        }
    }

    @Synchronized fun saved(): List<Saved> = saved.toList()
    @Synchronized fun recent(): List<String> = recent.toList()

    @Synchronized
    fun save(name: String, tex: String, now: Long = System.currentTimeMillis()): Saved {
        val value = tex.capped(4000)
        val old = saved.find { it.tex == value }
        val entry = Saved(old?.id ?: UUID.randomUUID().toString(), name.cleanName(), value, old?.createdAt ?: now)
        saved = if (old != null) {
            saved.map { if (it == old) entry else it }
        } else {
            (listOf(entry) + saved).sortedByDescending { it.createdAt }.take(500)
        }
        write()
        return entry
    }

    @Synchronized
    fun rename(id: String, name: String) {
        val item = saved.find { it.id == id } ?: return
        save(name, item.tex)
    }

    @Synchronized
    fun remove(id: String) {
        saved = saved.filterNot { it.id == id }
        write()
    }

    @Synchronized
    fun used(tex: String) {
        val value = tex.capped(4000)
        recent = (listOf(value) + (recent - value)).take(24)
        write()
    }

    private fun write() {
        val rows = JSONArray()
        for (s in saved) rows.put(JSONObject().put("id", s.id).put("name", s.name)
            .put("tex", s.tex).put("createdAt", s.createdAt))
        val data = JSONObject().put("saved", rows).put("recent", JSONArray(recent))
        try {
            val dir = Files.createDirectories(file.absoluteFile.parentFile!!.toPath())
            val tmp = Files.createTempFile(dir, ".formulas-", ".tmp")
            try {
                tmp.toFile().writeText(data.toString())
                Files.move(tmp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
        } catch (error: IOException) {
            Logger.getLogger("MathFormulas").warning("Formulas updated in memory only: $error")
        }
    }

    private fun String.cleanName() = trim().capped(80).trimEnd()

    private fun String.capped(limit: Int): String {
        if (length <= limit) return this
        return take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit)
    }
}
