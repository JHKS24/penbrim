package kr.penlens.sync

import kr.penlens.sync.RemoteFolder.Reply
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kr.penlens.error.CodedEOFException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

class DriveSeal(val id: String, internal val key: ByteArray) {
    init { require(KEYRING_ID.matches(id) && key.size == 32) }
    fun encoded(): String = id + ":" + Base64.getEncoder().encodeToString(key)
    override fun toString() = "DriveSeal($id)"

    companion object {
        fun decode(text: String?): DriveSeal? = runCatching {
            DriveSeal(text!!.substringBefore(':'), Base64.getDecoder().decode(text.substringAfter(':')))
        }.getOrNull()
    }
}

class DriveLocked : CodedIOException(ErrorCode.ENC_501)

class DriveUnsealed : CodedIOException(ErrorCode.ENC_502)

internal val KEYRING_ID = Regex("[0-9a-f]{32}")

internal class Keyring(val id: String, val iterations: Int, val salt: ByteArray, val nonce: ByteArray,
                       val wrapped: ByteArray) {
    fun json(): ByteArray = JSONObject().put("version", 1).put("id", id).put("kdf", "pbkdf2-sha256")
        .put("iterations", iterations).put("salt", b64(salt)).put("nonce", b64(nonce)).put("key", b64(wrapped))
        .toString().toByteArray(UTF_8)

    fun unlock(passphrase: String): DriveSeal? {
        val kek = SyncCrypto.pbkdf2(passphrase, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad(id))
            DriveSeal(id, cipher.doFinal(wrapped))
        } catch (_: AEADBadTagException) { null }
    }

    fun rewrap(seal: DriveSeal, passphrase: String): Keyring = wrap(seal, passphrase)

    companion object {
        const val NAME = "penlens-keyring-v1.json"
        private fun aad(id: String) = "penlens-keyring-v1:$id".toByteArray(UTF_8)
        private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

        fun create(passphrase: String): Pair<Keyring, DriveSeal> {
            val seal = DriveSeal(SyncCrypto.hex(SyncCrypto.random(16)), SyncCrypto.random(32))
            return wrap(seal, passphrase) to seal
        }

        private fun wrap(seal: DriveSeal, passphrase: String): Keyring {
            val salt = SyncCrypto.random(16)
            val nonce = SyncCrypto.random(12)
            val kek = SyncCrypto.pbkdf2(passphrase, salt, SyncCrypto.ITERATIONS)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad(seal.id))
            return Keyring(seal.id, SyncCrypto.ITERATIONS, salt, nonce, cipher.doFinal(seal.key))
        }

        fun parse(bytes: ByteArray): Keyring = try {
            val json = JSONObject(String(bytes, UTF_8))
            val d = Base64.getDecoder()
            val ring = Keyring(json.getString("id"), json.getInt("iterations"), d.decode(json.getString("salt")),
                d.decode(json.getString("nonce")), d.decode(json.getString("key")))
            if (json.getInt("version") != 1 || json.getString("kdf") != "pbkdf2-sha256" || !KEYRING_ID.matches(ring.id) ||
                ring.iterations !in 100_000..10_000_000 || ring.salt.size !in 16..64 || ring.nonce.size != 12 ||
                ring.wrapped.size != 48) throw IOException()
            ring
        } catch (_: JSONException) { throw CodedIOException(ErrorCode.ENC_001) }
          catch (_: IllegalArgumentException) { throw CodedIOException(ErrorCode.ENC_001) }
          catch (_: IOException) { throw CodedIOException(ErrorCode.ENC_001) }
    }
}

internal object SyncCrypto {
    const val ITERATIONS = 600_000
    const val CHUNK = 1 shl 20
    private const val TAG = 16
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'L'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())
    private const val HEADER = 4 + 16
    private val random = SecureRandom()

    fun random(size: Int) = ByteArray(size).also { random.nextBytes(it) }
    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun pbkdf2(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val password = Normalizer.normalize(passphrase, Normalizer.Form.NFC).toByteArray(UTF_8)
        require(password.isNotEmpty())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        val u = mac.doFinal()
        val out = u.copyOf()
        repeat(iterations - 1) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (j in out.indices) out[j] = (out[j].toInt() xor u[j].toInt()).toByte()
        }
        return out
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray?, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray(UTF_8))
        mac.update(1)
        return mac.doFinal()
    }

    fun remoteName(nameKey: ByteArray, name: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(nameKey, "HmacSHA256"))
        return "penlens-e1-" + hex(mac.doFinal(name.toByteArray(UTF_8)))
    }

    fun sealedSize(plain: Long): Long = HEADER + plain + TAG * maxOf(1L, (plain + CHUNK - 1) / CHUNK)

    fun seal(input: InputStream, length: Long, out: OutputStream, key: ByteArray, remote: String) {
        val salt = random(16)
        val fileKey = SecretKeySpec(hkdf(key, salt, "penlens file v1"), "AES")
        out.write(MAGIC); out.write(salt)
        val buffer = ByteArray(CHUNK)
        var left = length
        var index = 0L
        do {
            val size = minOf(left, CHUNK.toLong()).toInt()
            readFully(input, buffer, size)
            left -= size
            out.write(cipher(Cipher.ENCRYPT_MODE, fileKey, remote, index++, left == 0L).doFinal(buffer, 0, size))
        } while (left > 0)
        if (input.read() != -1) throw CodedIOException(ErrorCode.ENC_503)
    }

    fun open(input: InputStream, length: Long, out: OutputStream, key: ByteArray, remote: String, limit: Long) {
        if (length < HEADER + TAG || length > sealedSize(limit)) throw CodedIOException(ErrorCode.ENC_004)
        val head = ByteArray(HEADER)
        readFully(input, head, HEADER)
        if (!head.copyOfRange(0, 4).contentEquals(MAGIC)) throw CodedIOException(ErrorCode.ENC_005)
        val fileKey = SecretKeySpec(hkdf(key, head.copyOfRange(4, HEADER), "penlens file v1"), "AES")
        val buffer = ByteArray(CHUNK + TAG)
        var left = length - HEADER
        var index = 0L
        while (true) {
            val last = left <= CHUNK + TAG
            val size = (if (last) left else (CHUNK + TAG).toLong()).toInt()
            if (size < TAG) throw CodedIOException(ErrorCode.ENC_504)
            readFully(input, buffer, size)
            try {
                out.write(cipher(Cipher.DECRYPT_MODE, fileKey, remote, index++, last).doFinal(buffer, 0, size))
            } catch (_: GeneralSecurityException) {
                throw CodedIOException(ErrorCode.ENC_006)
            }
            left -= size
            if (last) break
        }
    }

    fun seal(bytes: ByteArray, key: ByteArray, remote: String): ByteArray = ByteArrayOutputStream().also {
        seal(bytes.inputStream(), bytes.size.toLong(), it, key, remote)
    }.toByteArray()

    fun open(bytes: ByteArray, key: ByteArray, remote: String, limit: Long): ByteArray = ByteArrayOutputStream().also {
        open(bytes.inputStream(), bytes.size.toLong(), it, key, remote, limit)
    }.toByteArray()

    private fun cipher(mode: Int, key: SecretKeySpec, remote: String, index: Long, last: Boolean): Cipher {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[4 + i] = (index ushr (56 - 8 * i)).toByte()
        val aad = ByteArrayOutputStream().apply {
            write("penlens-e1".toByteArray(UTF_8)); write(0)
            write(remote.toByteArray(UTF_8)); write(0)
            for (i in 0 until 8) write((index ushr (56 - 8 * i)).toInt() and 255)
            write(if (last) 1 else 0)
        }.toByteArray()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(aad)
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, size: Int) {
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n < 0) throw CodedEOFException(ErrorCode.ENC_504)
            read += n
        }
    }
}

internal class EncryptedFolder(private val inner: RemoteFolder, seal: DriveSeal) : RemoteFolder {
    private val key = seal.key
    private val keyId = seal.id
    private val names = SyncCrypto.hkdf(key, null, "penlens names v1")

    fun remote(name: String): String = SyncCrypto.remoteName(names, name)
    override fun ensureMode() {
        val ring = inner.get(Keyring.NAME, 65536)
        if (ring.code == 404) throw DriveUnsealed()
        if (Keyring.parse(ring.data).id != keyId) throw DriveLocked()
    }
    override fun settled() = inner.settled()
    override fun rowGroup(group: String) = SyncCrypto.remoteName(names, "penlens row group v2:$group").removePrefix("penlens-e1-")
    override fun capabilityFolder() = inner.capabilityFolder()
    override fun remoteName(logical: String) = remote(logical)
    override fun objects(refresh: Boolean) = inner.objects(refresh)
    override fun refreshObject(name: String) = inner.refreshObject(remote(name))
    override fun getObject(item: RemoteFolder.ObjectInfo, limit: Long): Reply {
        val reply = inner.getObject(item, SyncCrypto.sealedSize(limit))
        return if (reply.code == 200) Reply(200, reply.tag, SyncCrypto.open(reply.data, key, item.name, limit)) else reply
    }
    override fun downloadObject(item: RemoteFolder.ObjectInfo, out: File, limit: Long) {
        val sealed = File(out.path + ".sealed")
        try {
            inner.downloadObject(item, sealed, SyncCrypto.sealedSize(limit))
            sealed.inputStream().buffered().use { input -> out.outputStream().buffered().use { SyncCrypto.open(input, sealed.length(), it, key, item.name, limit) } }
        } finally { sealed.delete() }
    }
    override fun deleteObject(item: RemoteFolder.ObjectInfo) = inner.deleteObject(item)
    override fun putObject(name: String, body: File, properties: Map<String, String>, journal: File): Int {
        val remote = remote(name)
        val sealed = File(journal.path + ".sealed")
        if (!sealed.isFile) {
            sealed.parentFile!!.mkdirs()
            val temp = File(sealed.path + ".part")
            try {
                body.inputStream().buffered().use { input -> temp.outputStream().buffered().use { SyncCrypto.seal(input, body.length(), it, key, remote) } }
                java.nio.file.Files.move(temp.toPath(), sealed.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { temp.delete() }
        }
        val hints = properties.toMutableMap()
        hints["plGroup"]?.let { hints["plGroup"] = SyncCrypto.remoteName(names, "penlens row group v2:$it").removePrefix("penlens-e1-") }
        return inner.putObject(remote, sealed, hints, journal)
    }

    override fun get(name: String, limit: Long): Reply {
        val remote = remote(name)
        val reply = inner.get(remote, SyncCrypto.sealedSize(limit))
        if (reply.code != 200) return reply
        return Reply(200, reply.tag, SyncCrypto.open(reply.data, key, remote, limit))
    }

    override fun download(name: String, out: File, limit: Long, progress: ((Long) -> Unit)?) {
        val remote = remote(name)
        val sealed = File(out.path + ".sealed")
        try {
            inner.download(remote, sealed, SyncCrypto.sealedSize(limit), progress)
            sealed.inputStream().buffered().use { input ->
                out.outputStream().buffered().use { SyncCrypto.open(input, sealed.length(), it, key, remote, limit) }
            }
        } finally { sealed.delete() }
    }

    override fun delete(name: String) = inner.delete(remote(name))
    override fun acknowledge(name: String, tag: String?) = inner.acknowledge(remote(name), tag)
    override fun presence(): (String) -> Boolean {
        val known = inner.presence()
        return { known(remote(it)) }
    }

    override val sizes get() = inner.sizes

    override fun size(name: String): Long? = inner.size(remote(name))

    override fun putNew(name: String, body: File): Int {
        val remote = remote(name)
        val sealed = File(body.path + ".sealed")
        try {
            body.inputStream().buffered().use { input ->
                sealed.outputStream().buffered().use { SyncCrypto.seal(input, body.length(), it, key, remote) }
            }
            return inner.putNew(remote, sealed)
        } finally { sealed.delete() }
    }

    override fun putIndex(name: String, bytes: ByteArray, tag: String?): Int {
        val remote = remote(name)
        return inner.putIndex(remote, SyncCrypto.seal(bytes, key, remote), tag)
    }
}
