package kr.penlens.sync

import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.TrashMark
import org.json.JSONObject

internal object TrashSync {
    const val NAME = "penlens-trash-v1.json"
    private const val LIMIT = 4L shl 20

    private fun read(folder: RemoteFolder): Pair<Map<String, TrashMark>, String?> {
        val name = folder.remoteName(NAME)
        if (folder.objects()?.none { it.name == name } == true) return emptyMap<String, TrashMark>() to null
        val reply = folder.get(NAME, LIMIT)
        if (reply.code == 404) return emptyMap<String, TrashMark>() to null
        if (reply.code != 200) DeltaFormat.bad()
        val body = DeltaFormat.parse(reply.data, LIMIT)
        if (DeltaFormat.integer(body.opt("version") ?: DeltaFormat.bad()) != 1L) throw DeltaFormat.Unsupported()
        val marks = body.optJSONObject("marks") ?: DeltaFormat.bad()
        return marks.keys().asSequence().associateWith { id ->
            if (!DeltaFormat.idPattern.matches(id)) DeltaFormat.bad()
            val mark = marks.optJSONObject(id) ?: DeltaFormat.bad()
            TrashMark(DeltaFormat.integer(mark.opt("at") ?: DeltaFormat.bad()), mark.opt("trashed") as? Boolean ?: DeltaFormat.bad())
        } to reply.tag
    }

    private fun merge(folder: RemoteFolder, incoming: Map<String, TrashMark>, remote: Map<String, TrashMark>, tag: String?): Boolean {
        val changes = incoming.filter { (id, mark) -> mark.newerThan(remote[id]) }
        if (changes.isEmpty()) return false
        val items = JSONObject()
        for ((id, mark) in remote + changes) items.put(id, JSONObject().put("at", mark.at).put("trashed", mark.trashed))
        val body = DeltaFormat.canonical(JSONObject().put("version", 1).put("marks", items))
        when (folder.putIndex(NAME, body, tag)) {
            200, 201, 204 -> return true
            412 -> throw CloudNotebooks.Contention()
            else -> DeltaFormat.bad()
        }
    }

    fun exchange(folder: RemoteFolder, storage: LocalNotebooks, pull: Boolean, live: (String) -> Boolean): Boolean {
        val (remote, tag) = read(folder)
        val sent = merge(folder, storage.trashMarks().filterKeys(live), remote, tag)
        val received = pull && storage.applyTrash(remote.filterKeys(live)) > 0
        return sent || received
    }

    fun restore(folder: RemoteFolder) = read(folder).first

    fun migrate(source: RemoteFolder, destination: RemoteFolder): List<String> {
        val previous = read(source).first
        if (previous.isEmpty()) return emptyList()
        val (current, tag) = read(destination)
        merge(destination, previous, current, tag)
        return listOf(NAME)
    }
}
