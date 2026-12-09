package kr.penlens.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal object SyncCapabilities {
    const val PREFIX = "penlens-device-v1-"
    const val OWNER = "penlens-format-owner-v1.json"
    const val COLLECTOR = "penlens-gc-collector-v1.json"
    const val COLLECTOR_REFRESH_MS = 86_400_000L
    const val HEARTBEAT_MS = 3_600_000L
    const val HORIZON = 30L * 86400000
    data class Device(val host: String, val app: String, val seen: Long, val reads: Set<Long>, val writes: Set<Long>) {
        val supportsV2 get() = 2L in reads && 2L in writes
        fun bytes() = DeltaFormat.canonical(JSONObject().put("version", 1).put("host", host).put("app", app)
            .put("seenAt", seen).put("reads", JSONArray(reads.sorted())).put("writes", JSONArray(writes.sorted())))
    }
    fun parse(bytes: ByteArray): Device {
        val o = DeltaFormat.parse(bytes, 16384)
        val host = o.getString("host"); val app = o.getString("app"); val seen = DeltaFormat.integer(o.get("seenAt"))
        if (o.getInt("version") != 1 || !Regex("[a-f0-9-]{36}").matches(host) || app.toByteArray().size > 256 || seen <= 0) DeltaFormat.bad()
        fun values(key: String) = o.getJSONArray(key).let { a -> (0 until a.length()).map { DeltaFormat.integer(a.get(it)) }.toSet() }
        return Device(host, app, seen, values("reads"), values("writes"))
    }
    fun owner(devices: List<Device>, legacy: Map<String, Long>, now: Long): String? {
        val active = devices.filter { it.seen >= now - HORIZON }
        if (active.isEmpty() || active.any { !it.supportsV2 }) return null
        val supported = active.map { it.host }.toSet()
        if (legacy.any { (host, at) -> at >= now - HORIZON && host !in supported }) return null
        return active.minOf { it.host }
    }
    fun check(context: Context, sync: DeltaSync, now: Long = System.currentTimeMillis(), alreadyV2: Boolean = false) {
        val heartbeat = sync.store.directory.resolve("capability-heartbeat")
        val last = heartbeat.takeIf { it.isFile }?.readText()?.toLongOrNull() ?: 0
        sync.heartbeat = last
        if (alreadyV2 && now - last in 0 until HEARTBEAT_MS) return
        val folder = sync.folder.capabilityFolder()
        val inventory = folder.objects(true) ?: return
        val cache = sync.store.directory.resolve("capabilities").apply { mkdirs() }
        fun read(item: RemoteFolder.ObjectInfo): RemoteFolder.Reply {
            val key = DeltaFormat.hash("${item.id}\n${item.tag}\n${item.size}".toByteArray())
            val file = cache.resolve(key)
            if (item.tag != null && file.isFile) return RemoteFolder.Reply(200,item.tag,file.readBytes())
            val reply = folder.getObject(item,16384)
            if (reply.code == 200 && item.tag != null) DeltaStore.atomic(file,reply.data)
            return reply
        }
        val host = sync.store.host; val name = "$PREFIX$host.json"
        val prior = inventory.filter { it.name == name }.minWithOrNull(compareBy({ it.created }, { it.id }))?.let(::read) ?: folder.get(name, 16384)
        val old = prior.takeIf { it.code == 200 }?.let { parse(it.data) }
        if (old == null || now - old.seen >= HEARTBEAT_MS || !old.supportsV2) {
            val bytes = Device(host, "android/${appVersion(context)}", now, setOf(1, 2), setOf(1, 2)).bytes()
            if (folder.putIndex(name, bytes, prior.tag) == 412) return
        }
        DeltaStore.atomic(heartbeat, now.toString().toByteArray())
        sync.heartbeat = now
        if (sync.folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200) return
        val devices = (folder.objects(true) ?: return).filter { it.name.startsWith(PREFIX) }.map {
            val reply = read(it)
            if (reply.code != 200) DeltaFormat.bad()
            parse(reply.data).also { d -> if (it.name != "$PREFIX${d.host}.json") DeltaFormat.bad() }
        }
        val catalog = sync.folder.get(DeltaFormat.CATALOG, 2L shl 20)
        val legacy = mutableMapOf<String, Long>()
        if (catalog.code == 200) {
            val o = DeltaFormat.parse(catalog.data, 2L shl 20)
            if (o.getInt("version") != 1) return
            val entries = o.getJSONArray("entries")
            for (i in 0 until entries.length()) {
                val row = entries.getJSONObject(i); val h = row.getString("host")
                val remote = sync.folder.remoteName("penlens-v1-${row.getString("sha256")}.zip")
                val item = inventory.filter { it.name == remote }.minWithOrNull(compareBy({ it.created }, { it.id }))
                val at = item?.created?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: now
                legacy[h] = maxOf(legacy[h] ?: 0, at)
            }
        }
        if (owner(devices, legacy, now) != host) return
        val existing = folder.get(OWNER, 16384)
        val ownerBytes = DeltaFormat.canonical(JSONObject().put("version", 1).put("host", host))
        if (!existing.data.contentEquals(ownerBytes)) {
            if (existing.code == 200) {
                val oldHost = DeltaFormat.parse(existing.data, 16384).getString("host")
                if (devices.any { it.host == oldHost && it.seen >= now - HORIZON }) return
            }
            if (folder.putIndex(OWNER, ownerBytes, existing.tag) == 412) return
        }
        sync.enable()
    }
    fun collects(folder: RemoteFolder, store: DeltaStore, formatOwner: String, now: Long): Boolean {
        val reply = folder.get(COLLECTOR, 16384)
        if (reply.code != 200 && reply.code != 404) return false
        val claim = if (reply.code != 200) null else runCatching {
            DeltaFormat.parse(reply.data, 16384).let { it.getString("host") to DeltaFormat.integer(it.get("seenAt")) }
        }.getOrNull()
        val current = claim?.first ?: formatOwner
        val mine = store.owns(current)
        if (mine && claim != null && now - claim.second in 0 until COLLECTOR_REFRESH_MS) return true
        if (!mine) {
            val since = claim?.second ?: folder.get("$PREFIX$current.json", 16384).let { d ->
                when (d.code) { 200 -> runCatching { parse(d.data).seen }.getOrDefault(now); 404 -> 0L; else -> now }
            }
            if (now - since < HORIZON) return false
        }
        val bytes = DeltaFormat.canonical(JSONObject().put("version", 1).put("host", if (mine) current else store.host).put("seenAt", now))
        return folder.putIndex(COLLECTOR, bytes, if (reply.code == 200) reply.tag else null) != 412
    }
    @Suppress("DEPRECATION")
    private fun appVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "development"
    }.getOrDefault("development")
}
