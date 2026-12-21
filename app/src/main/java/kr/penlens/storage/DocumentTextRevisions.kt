package kr.penlens.storage

import java.io.Closeable
internal object DocumentTextRevisions {
    val lock = Any()
    data class Revision(val document: String, val value: Long, val typedEpoch: Long, val slots: Map<Int, Long>,
        val order: Long, val pdf: Long, val pending: Boolean)
    private class State {
        var revision = 0L; var typed = 0L; var order = 0L; var pdf = 0L; var unsafe = false
        val slots = mutableMapOf<Int, Long>(); val edits = mutableSetOf<Any>()
    }
    private val states = mutableMapOf<String, State>()
    private val listeners = mutableMapOf<String, MutableSet<() -> Unit>>()
    private var serial = 0L
    private fun state(id: String) = states.getOrPut(id) { State() }
    fun current(id: String): Revision = synchronized(lock) {
        val s = state(id); Revision(id, s.revision, s.typed, s.slots.toMap(), s.order, s.pdf, s.unsafe || s.edits.isNotEmpty())
    }
    fun requiresRecovery(id: String): Boolean = synchronized(lock) { state(id).unsafe }
    fun matches(revision: Revision) = synchronized(lock) { !revision.pending && current(revision.document) == revision }
    private fun changed(id: String, update: (State) -> Unit = {}) = synchronized(lock) {
        val s = state(id); update(s); s.revision = ++serial
        listeners[id]?.toList()?.forEach { runCatching { it() } }
    }
    fun typed(id: String, slot: Int) = changed(id) { it.slots[slot] = ++serial }
    fun order(id: String) = changed(id) { it.order = ++serial }
    fun pdf(id: String) = changed(id) { it.pdf = ++serial }
    fun replace(id: String) = changed(id) { it.typed = ++serial; it.pdf = ++serial; it.order = ++serial; it.slots.clear() }
    fun reloaded(id: String) = changed(id) { it.unsafe = false; it.typed = ++serial; it.pdf = ++serial; it.order = ++serial }
    class PendingEdit internal constructor(private val id: String, private val token: Any, private val initial: Revision) {
        private var resolved = false
        fun resolve(committed: Boolean = true) = synchronized(lock) {
            if (resolved) return@synchronized
            resolved = true
            changed(id) { it.edits.remove(token); if (committed && it.typed == initial.typedEpoch && it.slots == initial.slots) it.typed = ++serial }
        }
    }
    fun beginEdit(id: String): PendingEdit = synchronized(lock) {
        val token = Any(); changed(id) { it.edits += token }; PendingEdit(id, token, current(id))
    }
    fun <T> publication(id: String, replacement: Boolean = true, body: () -> T): T {
        val token = Any()
        changed(id) { it.edits += token }
        try {
            val result = body()
            changed(id) {
                it.edits.remove(token)
                if (replacement) { it.typed = ++serial; it.pdf = ++serial; it.slots.clear() }
                it.order = ++serial
            }
            return result
        } catch (error: Throwable) {
            changed(id) { it.edits.remove(token); it.unsafe = true }
            throw error
        }
    }
    fun watch(id: String, listener: () -> Unit): Closeable = synchronized(lock) {
        listeners.getOrPut(id) { mutableSetOf() }.add(listener)
        Closeable { synchronized(lock) { listeners[id]?.remove(listener) } }
    }
}
