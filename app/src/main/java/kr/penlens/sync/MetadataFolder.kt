package kr.penlens.sync

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class MetadataFolder(private val inner: RemoteFolder, private val directory: File) : RemoteFolder by inner {
    override fun get(name: String, limit: Long): RemoteFolder.Reply {
        if (name in AIShareFormat.names) return inner.get(name, limit)
        val stamp = inner.stamp(name)
        if (stamp == "missing") return RemoteFolder.Reply(404, null, byteArrayOf())
        val body = directory.resolve(name)
        val tag = directory.resolve("$name.tag")
        if (stamp != null && body.isFile && body.length() <= limit && tag.isFile && tag.readText() == stamp)
            return RemoteFolder.Reply(200, stamp, body.readBytes())
        val reply = inner.get(name, limit)
        if (reply.code == 200 && reply.tag != null && reply.tag == stamp) {
            directory.mkdirs()
            fun put(file: File, bytes: ByteArray) {
                val temp = File.createTempFile("metadata-", ".tmp", directory)
                try { temp.writeBytes(bytes); Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
                finally { temp.delete() }
            }
            tag.delete()
            put(body, reply.data)
            put(tag, reply.tag.toByteArray())
        } else { tag.delete(); body.delete() }
        return reply
    }
}
