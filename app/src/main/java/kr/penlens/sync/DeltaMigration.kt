package kr.penlens.sync

import org.json.JSONObject
import java.io.File
import java.io.IOException

internal class DeltaMigration(private val source: RemoteFolder, private val destination: RemoteFolder, private val directory: File) {
    fun run(): List<String> {
        val sealedSource = source.remoteName(DeltaFormat.FORMAT).startsWith("penlens-e1-")
        val inventory = (source.objects(true) ?: return emptyList()).filter { it.name.startsWith("penlens-e1-") == sealedSource }
        val formatReply = source.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL)
        if (formatReply.code == 404) return emptyList()
        val format = DeltaFormat.format(formatReply.data)
        directory.mkdirs()
        val logical = linkedSetOf(DeltaFormat.CATALOG, DeltaFormat.FORMAT)
        val known = linkedMapOf<String, Long>()
        fun ref(r: DeltaFormat.Ref) { logical += r.name; known[r.name] = r.size }
        val gcReply = source.get(DeltaFormat.GC, DeltaFormat.MAX_CONTROL)
        var generation = 1
        if (gcReply.code == 200) {
            logical += DeltaFormat.GC
            val gc = DeltaFormat.parse(gcReply.data, DeltaFormat.MAX_CONTROL); generation = gc.getInt("generation")
            val marks = gc.getJSONArray("marks")
            for (i in 0 until marks.length()) logical += marks.getJSONObject(i).getString("name")
        }
        format.legacy?.let { old ->
            ref(old.catalog); old.deletions?.let(::ref)
            val catalog = source.get(old.catalog.name, old.catalog.size)
            if (catalog.code != 200 || DeltaFormat.hash(catalog.data) != old.catalog.sha256) DeltaFormat.bad()
            val entries = DeltaFormat.parse(catalog.data, 8L shl 20).getJSONArray("entries")
            for (i in 0 until entries.length()) logical += "penlens-v1-${entries.getJSONObject(i).getString("sha256")}.zip"
        }
        for (item in inventory) {
            if (DeltaFormat.rowPattern.matches(item.name) || item.properties["plType"] == "row-v2" ||
                (item.name.startsWith("penlens-e1-") && item.properties.isEmpty() && item.size <= SyncCrypto.sealedSize(DeltaFormat.MAX_ROW))) {
                val reply = source.getObject(item, DeltaFormat.MAX_ROW)
                val o = runCatching { DeltaFormat.parse(reply.data, DeltaFormat.MAX_ROW) }.getOrNull() ?: continue
                if (!o.has("host") || !o.has("seq") || !o.has("clock")) continue
                val row = DeltaFormat.row(reply.data)
                if (source.remoteName(row.name) != item.name) DeltaFormat.bad()
                logical += row.name
                row.manifest?.let(::ref)
            }
            if (DeltaFormat.chunkPattern.matches(item.name) || DeltaFormat.manifestPattern.matches(item.name) || DeltaFormat.markPattern.matches(item.name)) logical += item.name
        }
        for (name in logical.toList().filter { DeltaFormat.manifestPattern.matches(it) }) {
            val data = source.get(name, DeltaFormat.MAX_MANIFEST).data
            val m = DeltaFormat.manifest(data)
            if (DeltaFormat.hash(data) != DeltaFormat.manifestPattern.matchEntire(name)!!.groupValues[2]) DeltaFormat.bad()
            m.files.forEach { ref(it.ref) }
        }
        for (item in inventory.filter { it.properties["plType"] in setOf("chunk-v2", "manifest-v2") && logical.none { name -> source.remoteName(name) == it.name } }) {
            val bytes = directory.resolve("orphan.part")
            source.downloadObject(item, bytes, DeltaFormat.MAX_FILE)
            val gen = item.properties["plGen"]?.toIntOrNull()?.takeIf { it in 1..Int.MAX_VALUE } ?: DeltaFormat.bad()
            val manifest = item.properties["plType"] == "manifest-v2"
            if (manifest) { if (bytes.length() > DeltaFormat.MAX_MANIFEST) DeltaFormat.bad(); DeltaFormat.manifest(bytes.readBytes()) }
            val r = DeltaStore.reference(DeltaFormat.hash(bytes), bytes.length(), gen, manifest)
            if (source.remoteName(r.name) != item.name) DeltaFormat.bad()
            ref(r); bytes.delete()
        }
        val journal = directory.resolve("journal.json")
        DeltaStore.atomic(journal, DeltaFormat.canonical(JSONObject().put("version", 2).put("names", org.json.JSONArray(logical.toList()))))
        val migrated = mutableListOf<String>()
        for (name in logical.sortedBy { if (it == DeltaFormat.FORMAT) 1 else 0 }) {
            val sourceFile = inventory.filter { it.name == source.remoteName(name) }.minWithOrNull(compareBy({ it.created }, { it.id })) ?: continue
            val body = directory.resolve(name)
            val limit = when { name.endsWith(".zip") -> 192L shl 20; name == DeltaFormat.FORMAT || name == DeltaFormat.GC -> DeltaFormat.MAX_CONTROL
                DeltaFormat.rowPattern.matches(name) -> DeltaFormat.MAX_ROW; DeltaFormat.manifestPattern.matches(name) -> DeltaFormat.MAX_MANIFEST
                else -> known[name] ?: DeltaFormat.MAX_FILE }
            val identity = "${sourceFile.id}\n${sourceFile.tag}\n${sourceFile.size}"
            val stamp = directory.resolve("$name.source")
            if (!stamp.isFile || stamp.readText() != identity) {
                body.delete(); directory.resolve("$name.upload").delete(); directory.resolve("$name.upload.sealed").delete()
                source.downloadObject(sourceFile, body, limit)
                DeltaStore.atomic(stamp, identity.toByteArray())
            } else if (!body.isFile) source.downloadObject(sourceFile, body, limit)
            val hash = DeltaFormat.hash(body)
            val existing = destination.refreshObject(name)
            val verified = directory.resolve("$name.verified")
            if (existing != null) {
                destination.download(name, verified, limit)
                if (verified.length() != body.length() || DeltaFormat.hash(verified) != hash) {
                    if (name !in setOf(DeltaFormat.FORMAT, DeltaFormat.GC, DeltaFormat.CATALOG)) DeltaFormat.bad()
                    if (destination.putIndex(name, body.readBytes(), existing.tag) == 412) throw CloudNotebooks.Contention()
                }
            } else {
                val properties = sourceFile.properties.toMutableMap()
                if (DeltaFormat.rowPattern.matches(name)) {
                    val r = DeltaFormat.row(body.readBytes()); properties["plGroup"] = DeltaFormat.group(r.id, r.host)
                }
                val code = destination.putObject(name, body, properties, directory.resolve("$name.upload"))
                if (code !in listOf(200, 201, 204, 412)) throw IOException("증분 백업의 암호화 전환을 마치지 못했어요.")
            }
            destination.download(name, verified, limit)
            if (verified.length() != body.length() || DeltaFormat.hash(verified) != hash) DeltaFormat.bad()
            verified.delete(); migrated += name
        }
        return migrated
    }
}
