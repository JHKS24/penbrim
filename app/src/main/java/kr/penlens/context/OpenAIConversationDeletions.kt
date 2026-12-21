package kr.penlens.context

import kr.penlens.storage.NotebookChanges
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class OpenAIConversationDeletions(private val root: File) {
    private val file get() = File(root, "openai-conversation-deletions.json")
    fun pending(): List<String> = synchronized(NotebookChanges.lock) {
        if (!file.isFile) emptyList() else JSONArray(file.readText()).let { a -> List(a.length()) { a.getString(it) } }
    }
    fun enqueue(ids: List<String>) {
        if (ids.isEmpty()) return
        synchronized(NotebookChanges.lock) { save((pending() + ids).distinct().sorted()) }
        hooks[root.absolutePath]?.invoke()
    }
    fun retry(delete: (String) -> Unit) {
        for (id in pending()) {
            delete(id)
            synchronized(NotebookChanges.lock) { save(pending().filterNot { it == id }) }
        }
    }
    private fun save(ids: List<String>) {
        root.mkdirs()
        val staged = File(root, ".openai-conversation-deletions.tmp")
        staged.writeText(JSONArray(ids).toString())
        java.nio.file.Files.move(staged.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    companion object {
        private val hooks = ConcurrentHashMap<String, () -> Unit>()
        fun register(root: File, retry: () -> Unit) { hooks[root.absolutePath] = retry }
    }
}
