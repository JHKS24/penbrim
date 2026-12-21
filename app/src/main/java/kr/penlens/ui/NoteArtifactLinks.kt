package kr.penlens.ui

import android.content.Context

internal class NoteArtifactLinks(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("notebook-artifact-links-v1", Context.MODE_PRIVATE)

    fun read(notebookId: String): Set<String> {
        if (!BOOK.matches(notebookId)) return emptySet()
        return prefs.getStringSet(notebookId, emptySet()).orEmpty().filter(ARTIFACT::matches).toSet()
    }

    fun toggle(notebookId: String, artifactId: String): Boolean = synchronized(LOCK) {
        if (!BOOK.matches(notebookId) || !ARTIFACT.matches(artifactId)) return@synchronized false
        val current = read(notebookId)
        if (artifactId !in current && current.size >= MAX_LINKS) return@synchronized false
        val next = if (artifactId in current) current - artifactId else current + artifactId
        prefs.edit().putStringSet(notebookId, next).commit()
    }

    companion object {
        private const val MAX_LINKS = 2_000
        private val BOOK = Regex("[A-Za-z0-9_-]{1,80}")
        private val ARTIFACT = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        private val LOCK = Any()
    }
}
