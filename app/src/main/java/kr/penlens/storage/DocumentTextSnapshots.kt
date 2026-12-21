package kr.penlens.storage

import java.io.IOException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
internal class DocumentTextSnapshots(private val budgetBytes: Long = 8L * 1024 * 1024) {
    data class Page(val slot: Int, val number: Int, val text: String)
    data class Snapshot(val revision: DocumentTextRevisions.Revision, val recordingId: Any, val pages: List<Page>)
    private data class Entry(val revision: DocumentTextRevisions.Revision, val typed: Map<Int, String>,
        val pdf: Map<Int, String>, val bytes: Long)
    private val entries = LinkedHashMap<String, Entry>(16, .75f, true)
    private var bytes = 0L
    class Obsolete : CodedIOException(ErrorCode.EDT_532)
    fun load(id: String, recordingId: Any, order: List<Int>,
        allTyped: () -> Map<Int, String>, slotTyped: (Int) -> String,
        pdfText: () -> Map<Int, String> = { emptyMap() },
        expectedRevision: DocumentTextRevisions.Revision? = null): Snapshot {
        val rev = expectedRevision ?: DocumentTextRevisions.current(id)
        if (!DocumentTextRevisions.matches(rev)) throw Obsolete()
        val old = synchronized(this) { entries[id] }
        val typed = if (old == null || old.revision.typedEpoch != rev.typedEpoch) allTyped().toMap()
        else old.typed.toMutableMap().apply {
            (old.revision.slots.keys + rev.slots.keys).filter { old.revision.slots[it] != rev.slots[it] }
                .forEach { put(it, slotTyped(it)) }
        }.toMap()
        val pdf = if (old != null && old.revision.pdf == rev.pdf) old.pdf else pdfText().toMap()
        val snapshot = Snapshot(rev, recordingId, order.mapIndexed { i, slot ->
            Page(slot, i + 1, listOf(pdf[slot].orEmpty(), typed[slot].orEmpty()).filter { it.isNotBlank() }.joinToString("\n"))
        })
        synchronized(DocumentTextRevisions.lock) {
            if (!DocumentTextRevisions.matches(rev)) throw Obsolete()
            val cost = (typed.values + pdf.values).sumOf { it.length * 2L }
            synchronized(this) {
                entries.remove(id)?.let { bytes -= it.bytes }
                if (cost <= budgetBytes) { entries[id] = Entry(rev, typed, pdf, cost); bytes += cost }
                while (bytes > budgetBytes) { val key = entries.keys.first(); bytes -= entries.remove(key)!!.bytes }
            }
        }
        return snapshot
    }
    fun current(snapshot: Snapshot, recordingId: Any) = snapshot.recordingId === recordingId && DocumentTextRevisions.matches(snapshot.revision)
    @Synchronized fun trim(pinnedDocuments: Set<String> = emptySet()) {
        entries.keys.toList().filter { it !in pinnedDocuments }.forEach { bytes -= entries.remove(it)!!.bytes }
    }
}
