package kr.penlens.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kr.penlens.R
import kr.penlens.assist.ReviewBook
import kr.penlens.assist.ReviewSession
import kr.penlens.assist.StudyTerm
import kr.penlens.assist.TermReference
import kr.penlens.storage.DocumentTextRevisions
import java.util.concurrent.Executors

internal class ReviewHistory(context: Context, private val note: String) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("speech-references", Context.MODE_PRIVATE)
    private val book = ReviewBook(app.filesDir, note) { message(R.string.error_trn_636) }
    private val language = context.resources.configuration.locales[0].language
    var automatic: Boolean
        get() = preferences.getBoolean(note, false)
        set(value) { preferences.edit().putBoolean(note, value).apply() }

    fun archive(origin: String, text: String, page: String = "", at: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        val pending = DocumentTextRevisions.beginEdit(note)
        disk.execute {
            val result = runCatching { book.add(origin, text, page, at) }
            pending.resolve(result.isSuccess)
            result.onSuccess { if (automatic) enrich(it) }.onFailure { message(R.string.error_trn_636) }
        }
    }

    fun load(change: (ReviewBook.() -> Unit)? = null, done: (List<ReviewSession>) -> Unit) {
        val pending = change?.let { DocumentTextRevisions.beginEdit(note) }
        disk.execute {
            val result = runCatching { change?.invoke(book); book.list() }
            pending?.resolve(result.isSuccess)
            result.onSuccess { rows ->
                if (change != null) kr.penlens.sync.AutoSync.saved(note)
                main.post { done(rows) }
            }.onFailure { message(R.string.error_trn_636) }
        }
    }

    fun enrich(session: ReviewSession, done: (() -> Unit)? = null) {
        network.execute {
            for (entry in session.latest.filter { it.action == "suggest" && it.link.isEmpty() }.take(6)) {
                if (!automatic) break
                val result = runCatching { TermReference.lookup(entry, language) }
                if (result.isFailure) { message(R.string.error_trn_637); break }
                result.getOrNull()?.singleOrNull()?.let { match ->
                    disk.execute { runCatching { book.update(session.id, match) }.onFailure { message(R.string.error_trn_636) } }
                }
            }
            if (done != null) main.post { done() }
        }
    }

    fun lookup(term: StudyTerm, done: (Result<List<StudyTerm>>) -> Unit) {
        network.execute {
            val result = runCatching { TermReference.lookup(term, language) }
            main.post { done(result) }
        }
    }

    private fun message(id: Int) { main.post { Toast.makeText(app, id, Toast.LENGTH_LONG).show() } }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val disk = Executors.newSingleThreadExecutor()
        private val network = Executors.newSingleThreadExecutor()
    }
}
