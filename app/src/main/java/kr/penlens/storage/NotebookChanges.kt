package kr.penlens.storage

import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object NotebookChanges {
    val lock get() = DocumentTextRevisions.lock
    private val stores = mutableMapOf<String, android.content.SharedPreferences>()
    private val revisions = mutableMapOf<Pair<String, String>, String>()
    private val listeners = mutableMapOf<String, MutableSet<(String) -> Unit>>()
    private val syncVersions = ConcurrentHashMap<String, AtomicLong>()
    fun syncVersion(root: File) = syncVersions[root.absolutePath]?.get() ?: 0L
    fun wakeSync(root: File) { syncVersions.computeIfAbsent(root.absolutePath) { AtomicLong() }.incrementAndGet() }

    private val editors = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private class Cover(@Volatile var page: Int = 0, @Volatile var version: Long = 0)
    private val covers = ConcurrentHashMap<Pair<String, String>, Cover>()
    @Volatile var coverGeneration = 0L
        private set
    fun coverVersion(root: File, id: String): Long = covers.computeIfAbsent(key(root, id)) { Cover() }.version
    fun coverPage(root: File, id: String, page: Int) { covers[key(root, id)]?.page = page }

    private val remote = ThreadLocal.withInitial { false }
    private val received = ThreadLocal<MutableSet<String>?>()
    private fun key(root: File, id: String) = root.absolutePath to id

    fun bind(root: File, prefs: android.content.SharedPreferences) = synchronized(lock) { stores[root.absolutePath] = prefs }
    fun revision(root: File, id: String): String = synchronized(lock) {
        revisions[key(root, id)] ?: stores[root.absolutePath]?.getString(id, "0") ?: "0"
    }
    fun pathRevision(root: File, id: String, path: String): String = synchronized(lock) {
        fun token(part: String) = revisions[key(root, "path/$id/$part")] ?: stores[root.absolutePath]?.getString("path/$id/$part", "0") ?: "0"
        listOf(token("*"), token(path.substringBefore('/') + "/"), token(path)).joinToString("/")
    }
    fun willChange(root: File, id: String, vararg paths: String) = synchronized(lock) {
        val revision = UUID.randomUUID().toString()
        val edit = stores[root.absolutePath]?.edit()?.putString(id, revision)
        revisions[key(root, id)] = revision
        for (path in paths.ifEmpty { arrayOf("*") }) {
            revisions[key(root, "path/$id/$path")] = revision
            edit?.putString("path/$id/$path", revision)
        }
        if (edit?.commit() == false) throw CodedIOException(ErrorCode.EDT_544)
    }
    fun willPublish(file: File) {
        val parent = file.parentFile ?: return
        if (parent.name.endsWith("-attachments") && parent.parentFile?.name == "documents")
            willChange(parent.parentFile!!.parentFile!!, parent.name.removeSuffix("-attachments"), "attach/${file.name}")
    }
    fun changed(root: File, id: String, vararg paths: String): Unit = synchronized(lock) {
        val key = key(root, id)
        covers[key]?.let { cover ->
            val page = cover.page
            if (paths.isEmpty() || paths.any { path ->
                path == "source.pdf" || path == "ink/" || path == "ink/$page.json" || path == "attach/" ||
                    path.startsWith("attach/penlens-page-text-v1-$page-") || path.startsWith("attach/penlens-page-image-v1-$page-") ||
                    path.startsWith("attach/penlens-note-") || path == "attach/penlens-page-order-v1.json" ||
                    path == "attach/penlens-page-hidden-v1.json" || path == "attach/penlens-pdf-pages-v1.json"
            }) cover.version = ++coverGeneration
        }
        val revision = UUID.randomUUID().toString()
        revisions[key] = revision
        val edit = stores[root.absolutePath]?.edit()?.putString(id, revision)
        for (path in paths.ifEmpty { arrayOf("*") }) {
            revisions[key(root, "path/$id/$path")] = revision
            edit?.putString("path/$id/$path", revision)
        }
        edit?.apply()
        signal(root, id)
    }
    fun signal(root: File, id: String) = synchronized(lock) {
        wakeSync(root)
        if (remote.get()) received.get()?.add(id)
        else listeners[root.absolutePath]?.toList()?.forEach { runCatching { it(id) } }
        Unit
    }
    fun forget(root: File, id: String) = synchronized(lock) {
        val store = stores[root.absolutePath] ?: return@synchronized
        val gone = store.all.keys.filter { it.startsWith("path/$id/") }
        revisions.keys.removeAll { it.first == root.absolutePath && it.second.startsWith("path/$id/") }
        if (gone.isNotEmpty()) store.edit().apply { gone.forEach { remove(it) } }.apply()
    }
    fun observe(root: File, listener: (String) -> Unit): Closeable = synchronized(lock) {
        listeners.getOrPut(root.absolutePath) { mutableSetOf() }.add(listener)
        Closeable { synchronized(lock) { listeners[root.absolutePath]?.remove(listener) } }
    }
    fun editor(root: File, id: String, open: Boolean) = synchronized(lock) {
        if (open) editors.add(key(root, id)) else if (editors.remove(key(root, id))) wakeSync(root)
    }
    fun isOpen(root: File, id: String): Boolean = synchronized(lock) { key(root, id) in editors }
    fun <T> receiving(changed: (Set<String>) -> Unit = {}, body: () -> T): T {
        val previous = remote.get()
        val previousIds = received.get()
        val ids = mutableSetOf<String>()
        remote.set(true); received.set(ids)
        return try { body() } finally {
            remote.set(previous); received.set(previousIds)
            previousIds?.addAll(ids)
            changed(ids)
        }
    }
}
