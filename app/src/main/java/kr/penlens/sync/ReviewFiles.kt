package kr.penlens.sync

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kr.penlens.storage.NotebookChanges

internal object ReviewFiles {
    const val PREFIX = "penlens-speech-v1-"
    private const val ID = "[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"
    private val pattern = Regex("$PREFIX($ID)(?:[.]$ID)?[.]json")
    fun session(name: String) = pattern.matchEntire(name)?.groupValues?.get(1)
    fun isPath(path: String) = path.startsWith("attach/$PREFIX") && session(path.substringAfter('/')) != null

    fun migrate(files: File, note: String) {
        val legacy = File(files, "speech-history/$note")
        if (!legacy.isDirectory) return
        synchronized(NotebookChanges.lock) {
            val dir = File(files, "documents/$note-attachments")
            for (file in legacy.listFiles().orEmpty()) {
                val name = PREFIX + file.name
                if (session(name) == null || !file.isFile || dir.resolve(name).exists()) continue
                dir.mkdirs()
                NotebookChanges.willChange(files, note, "attach/$name")
                Files.move(file.toPath(), dir.resolve(name).toPath(), ATOMIC_MOVE)
                NotebookChanges.changed(files, note, "attach/$name")
            }
            legacy.delete()
        }
    }
}
