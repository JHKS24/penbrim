package kr.penlens.memory

data class MemoryPins(val pdfBitmaps: Set<String> = emptySet(), val pdfDocuments: Set<String> = emptySet(),
    val answers: Set<String> = emptySet())
interface DerivedMemoryOwner {
    fun trimDerived(level: Int, pins: MemoryPins = MemoryPins()) {}
    fun resumeDerived() {}
}
class CacheAdmission {
    private var generation = 0L
    private var hidden = false
    private var pinned = emptySet<String>()
    @Synchronized fun token() = generation
    @Synchronized fun accepts(token: Long, key: String) = token == generation && (!hidden || key in pinned)
    @Synchronized fun trim(pins: Set<String>) { generation++; hidden = true; pinned = pins.toSet() }
    @Synchronized fun resume() { generation++; hidden = false; pinned = emptySet() }
}
class DerivedCache<K, V>(private val budget: Long, private val cost: (V) -> Long) {
    private val values = LinkedHashMap<K, V>(16, .75f, true)
    private var bytes = 0L
    @Synchronized operator fun get(key: K): V? = values[key]
    @Synchronized fun put(key: K, value: V) {
        remove(key)
        val size = cost(value)
        if (size > budget) return
        values[key] = value; bytes += size
        while (bytes > budget && values.isNotEmpty()) remove(values.keys.first())
    }
    @Synchronized fun remove(key: K) { values.remove(key)?.let { bytes -= cost(it) } }
    @Synchronized fun retain(keep: (K) -> Boolean) { values.keys.toList().filterNot(keep).forEach(::remove) }
    @Synchronized fun sizeBytes() = bytes
}
class RecordingMemoryPolicy(private val owners: List<DerivedMemoryOwner> = emptyList(),
    private val diagnostics: (Int) -> Unit = {}) {
    fun trim(level: Int, pins: MemoryPins = MemoryPins()) {
        diagnostics(level)
        if (level >= 20) owners.forEach { it.trimDerived(level, pins) }
    }
    fun resume() { owners.forEach { it.resumeDerived() } }
}
