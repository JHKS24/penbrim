package kr.penlens.sync

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream

sealed interface CloudTarget

internal class NearbyTarget(val scope: String, val open: () -> NearbyRemote) : CloudTarget
internal interface NearbyRemote : RemoteFolder, java.io.Closeable

internal interface RemoteFolder {
    data class Reply(val code: Int, val tag: String?, val data: ByteArray)
    data class ObjectInfo(val name: String, val id: String, val tag: String?, val size: Long,
                          val created: String = "", val properties: Map<String, String> = emptyMap())
    fun ensureMode() {}
    fun settled() {}
    fun rowGroup(group: String): String = group
    fun capabilityFolder(): RemoteFolder = this
    fun objects(refresh: Boolean = false): List<ObjectInfo>? = null
    fun remoteName(logical: String): String = logical
    fun getObject(item: ObjectInfo, limit: Long): Reply = get(item.name, limit)
    fun downloadObject(item: ObjectInfo, out: File, limit: Long) = download(item.name, out, limit)
    fun putObject(name: String, body: File, properties: Map<String, String>, journal: File): Int = putNew(name, body)
    fun deleteObject(item: ObjectInfo): Boolean = false
    fun refreshObject(name: String): ObjectInfo? = objects(true)?.firstOrNull { it.name == name }
    fun stamp(name: String): String? = null
    fun get(name: String, limit: Long): Reply
    fun download(name: String, out: File, limit: Long, progress: ((Long) -> Unit)? = null)
    fun delete(name: String)
    fun acknowledge(name: String, tag: String?): Boolean {
        val current = get(name, TranscriptionProtocol.MAX_BYTES.toLong())
        if (current.code == 404) return true
        if (current.tag != tag) return false
        delete(name)
        return true
    }
    fun putNew(name: String, body: File): Int
    fun putIndex(name: String, bytes: ByteArray, tag: String?): Int
    fun presence(): (String) -> Boolean = { true }
    val sizes: Boolean get() = false
    fun size(name: String): Long? = null
}

internal val REMOTE_NAME = Regex("[a-z0-9][a-z0-9.-]{0,150}")

internal fun OutputStream.counting(progress: ((Long) -> Unit)?): OutputStream = if (progress == null) this else
    object : FilterOutputStream(this) {
        private var total = 0L
        override fun write(b: Int) { out.write(b); progress(++total) }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); total += len; progress(total) }
    }
