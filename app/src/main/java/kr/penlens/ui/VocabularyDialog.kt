package kr.penlens.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.EditText
import android.widget.Toast
import kr.penlens.R
import kr.penlens.assist.ReviewBook
import kr.penlens.assist.ReviewSession
import kr.penlens.assist.StudyTerm
import java.text.DateFormat
import java.util.Date

internal class VocabularyDialog(
    private val ui: Ui, private val note: String, private val insert: (String) -> Unit,
) {
    private val context = ui.context
    private val history = ReviewHistory(context, note)
    private val root = ui.stack()
    private val rows = ui.stack()
    private val tabs = ui.row()
    private val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.review_menu))
        .setWidth(660).setView(root).setPositiveButton(context.getString(R.string.c_done), null).create()
    private var sessions = emptyList<ReviewSession>()
    private var tab = 0
    private var limit = 12
    private var searching = false
    private var syncStatus: android.widget.TextView? = null

    private fun paintSync() {
        val view = syncStatus ?: return
        val badge = (context as MainActivity).cloudLabel()
        view.text = badge?.label ?: context.getString(R.string.review_local)
        view.setTextColor(badge?.color ?: Palette.muted)
        view.isClickable = badge != null
    }
    private fun stamp(at: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))

    fun show(onClose: () -> Unit) = with(ui) {
        val watch = kr.penlens.sync.AutoSync.observe { paintSync() }
        dialog.setOnDismissListener { watch.close(); onClose() }
        pad(root, 20, 2, 20, 10)
        tabs.background = shape(Palette.neutral, 13)
        pad(tabs, 4, 4)
        add(root, tabs, FILL, WRAP)
        add(root, rows, FILL, WRAP, top = 8)
        dialog.show()
        reload()
    }

    fun reload(change: (ReviewBook.() -> Unit)? = null) {
        history.load(change) {
            if (!dialog.isShowing) return@load
            sessions = it
            render()
        }
    }

    private fun render(): Unit = with(ui) {
        syncStatus = null
        rows.removeAllViews()
        tabs.removeAllViews()
        val entries = sessions.flatMap { row -> row.latest.map { row to it } }
        val pending = entries.filter { it.second.action in listOf("suggest", "lookup") }
        val saved = entries.filter { it.second.saved }.sortedByDescending { it.second.at }.distinctBy { it.second.word.lowercase() }
        val labels = listOf(context.getString(R.string.review_queue_n, pending.size),
            context.getString(R.string.review_saved_n, saved.size), context.getString(R.string.review_log))
        labels.forEachIndexed { index, label ->
            add(tabs, button(label, style = if (index == tab) "outline" else "plain") {
                tab = index; limit = 12; render()
            }.apply { if (index == tab) setTextColor(Palette.accent); isSelected = index == tab }, 0, 42, 1f)
        }
        val bar = row()
        add(rows, bar, FILL, WRAP, bottom = 2)
        val badge = text("", 13, Palette.muted).apply {
            setOnClickListener { (context as MainActivity).syncNow() }
            minimumHeight = dp(44)
            gravity = android.view.Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        syncStatus = badge
        paintSync()
        add(bar, badge, 0, WRAP, 1f, left = 6)
        if (tab == 2) {
            add(bar, button(context.getString(R.string.review_export), R.drawable.ic_file_down, "plain") {
                (context as MainActivity).exportReview(note)
            }.apply { isEnabled = sessions.isNotEmpty() }, WRAP, 46)
            for (s in sessions.take(limit)) {
                line(rows)
                val cell = row()
                val group = stack()
                add(group, text(stamp(s.at) + "   " + s.origin, 14, Palette.accent, true), FILL, WRAP)
                add(group, text(s.revised.ifBlank { s.latest.firstOrNull()?.title.orEmpty() }, 16).apply {
                    maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                }, FILL, WRAP, top = 6)
                add(cell, group, 0, WRAP, 1f, left = 6, top = 13, bottom = 13, right = 8)
                add(cell, iconMark(R.drawable.ic_chevron_right, Palette.muted), 40, 40)
                cell.setOnClickListener { details(s) }
                add(rows, cell, FILL, WRAP)
            }
            if (sessions.isEmpty()) empty(R.string.review_empty_log)
        } else {
            val displayed = if (tab == 0) pending else saved
            if (tab == 0) {
                val auto = history.automatic
                val toggle = button(context.getString(if (searching) R.string.review_looking else R.string.review_auto_hint),
                    if (auto) R.drawable.ic_check else R.drawable.ic_globe, if (auto) "active" else "plain", 13) {
                    if (auto) { history.automatic = false; render() } else approve()
                }
                toggle.isSelected = auto
                add(bar, toggle, WRAP, 42)
            }
            add(bar, icon(R.drawable.ic_plus, context.getString(R.string.review_new)) { edit(null, StudyTerm("", "", "")) }, 46, 46)
            for ((session, term) in displayed.take(limit)) {
                line(rows)
                val cell = row()
                val group = stack()
                val title = if (term.corrected && !term.saved) term.heard + "  →  " + term.title else term.title
                add(group, text(title, 17, if (term.corrected) Palette.accent else Palette.ink, true), FILL, WRAP)
                val subtitle = term.meaning.ifBlank { term.sentence }
                if (subtitle.isNotEmpty()) add(group, text(subtitle, 14, Palette.muted).apply {
                    maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(dp(2).toFloat(), 1f)
                }, FILL, WRAP, top = 5)
                if (term.source.isNotBlank()) add(group, text(source(term), 12, Palette.muted), FILL, WRAP, top = 4)
                pad(group, 6, 14, 8, 14)
                group.minimumHeight = dp(56)
                group.setOnClickListener { edit(session, term) }
                add(cell, group, 0, WRAP, 1f)
                if (tab == 0) add(cell, icon(R.drawable.ic_plus, context.getString(R.string.review_accept, term.word), true) {
                    reload { update(session.id, term.copy(action = "save", at = System.currentTimeMillis())) }
                }, 44, 44)
                else add(cell, icon(R.drawable.ic_text_box, context.getString(R.string.review_insert)) {
                    put(listOf(term.title, term.meaning, term.link.ifBlank { source(term) }).filter { it.isNotBlank() }.joinToString("\n"))
                }, 46, 46)
                add(rows, cell, FILL, WRAP, bottom = 2)
            }
            if (displayed.isEmpty()) empty(if (tab == 0) R.string.review_empty else R.string.review_saved_empty)
        }
        val size = when (tab) { 0 -> pending.size; 1 -> saved.size; else -> sessions.size }
        if (size > limit) add(rows, button(context.getString(R.string.review_more)) { limit += 12; render() }, FILL, 44)
    }

    private fun empty(label: Int) = with(ui) {
        add(rows, text(context.getString(label), 16, Palette.ink, true), FILL, WRAP, left = 6, top = 24)
        add(rows, text(context.getString(R.string.review_empty_d), 14, Palette.muted), FILL, WRAP, left = 6, top = 8, bottom = 28)
    }

    private fun approve() {
        PenDialog.Builder(context).setTitle(context.getString(R.string.review_auto)).setMessage(context.getString(R.string.review_auto_d))
            .setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.review_auto_go)) { _, _ ->
                history.automatic = true
                sessions.firstOrNull()?.let {
                    searching = true
                    history.enrich(it) { searching = false; if (dialog.isShowing) reload() }
                }
                render()
            }.show()
    }

    private fun source(item: StudyTerm) = when (item.source) {
        "note" -> context.getString(R.string.review_this_note)
        "transcript" -> context.getString(R.string.review_transcript)
        "" -> ""
        else -> "Wikidata   " + item.source
    }

    private fun put(value: String) {
        dialog.dismiss()
        insert(value)
    }

    private fun edit(session: ReviewSession?, initial: StudyTerm): Unit = with(ui) {
        var term = initial
        val box = stack()
        pad(box, 24, 0, 24, 16)
        if (term.sentence.isNotEmpty()) {
            add(box, text(term.sentence, 15).apply {
                background = shape(Palette.neutral, 12)
                pad(this, 14, 12)
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextIsSelectable(true)
            }, FILL, WRAP)
        }
        fun input(label: Int, value: String, multiline: Boolean = false): EditText {
            val title = context.getString(label)
            add(box, text(title, 13, Palette.muted, true), FILL, WRAP, top = 14)
            val field = EditText(context).apply {
                contentDescription = title
                setText(value)
                setTextColor(Palette.ink)
                textSize = 16f
                setSingleLine(!multiline)
                if (multiline) { minLines = 2; maxLines = 6 }
                background = shape(Palette.paper, 10, Palette.border)
                pad(this, 12, 10)
            }
            add(box, field, FILL, WRAP, top = 5)
            return field
        }
        val word = input(R.string.review_word, term.word)
        val alternate = input(R.string.review_alternate, term.alternate)
        val meaning = input(R.string.review_meaning, term.meaning, true)
        val bar = row()
        val citation = text(source(term), 13, Palette.accent)
        citation.setOnClickListener {
            if (term.link.isNotEmpty()) {
                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(term.link))) }
                catch (_: ActivityNotFoundException) { Toast.makeText(context, R.string.art_no_browser, Toast.LENGTH_SHORT).show() }
            }
        }
        add(bar, citation, 0, 46, 1f)
        val lookup = button(context.getString(R.string.review_lookup), R.drawable.ic_search, "outline", 13) {}
        add(bar, lookup, WRAP, 42)
        add(box, bar, FILL, WRAP, top = 10)
        val builder = PenDialog.Builder(context).setWidth(540).setTitle(
            if (session == null) context.getString(R.string.review_new) else context.getString(R.string.review_edit) + "   " + term.heard)
            .setView(box).setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(if (term.saved) R.string.c_save else R.string.review_save), null)
        if (session != null) builder.setNeutralButton(context.getString(R.string.review_skip)) { _, _ ->
            reload { update(session.id, initial.copy(action = "hold", at = System.currentTimeMillis())) }
        }
        val sheet = builder.create()
        if (session != null) {
            @Suppress("DEPRECATION")
            sheet.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        sheet.show()
        lookup.setOnClickListener {
            val query = word.text.toString().trim()
            if (query.isBlank()) { word.requestFocus(); return@setOnClickListener }
            lookup.isEnabled = false
            citation.text = context.getString(R.string.review_looking)
            history.lookup(term.copy(word = query)) { result ->
                lookup.isEnabled = true
                val hits = result.getOrNull().orEmpty()
                if (!sheet.isShowing) return@lookup
                if (query != word.text.toString().trim()) { citation.text = source(term); return@lookup }
                citation.text = source(term)
                fun select(hit: StudyTerm) {
                    if (session != null) history.load({ update(session.id, hit.copy(action = "search")) }) {}
                    term = hit
                    alternate.setText(hit.alternate)
                    meaning.setText(hit.meaning)
                    citation.text = source(hit)
                }
                when (hits.size) {
                    0 -> Toast.makeText(context, if (result.isFailure) R.string.error_trn_637 else R.string.review_none, Toast.LENGTH_LONG).show()
                    1 -> select(hits.single())
                    else -> PenDialog.Builder(context).setTitle(context.getString(R.string.review_sense))
                        .setItems(hits.map { it.title + "\n" + it.meaning }.toTypedArray()) { _, index -> select(hits[index]) }
                        .setNegativeButton(context.getString(R.string.c_cancel), null).show()
                }
            }
        }
        sheet.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val title = word.text.toString().trim()
            if (title.isEmpty()) { word.requestFocus(); return@setOnClickListener }
            val entry = term.copy(word = title, heard = term.heard.ifBlank { title },
                alternate = alternate.text.toString().trim(), meaning = meaning.text.toString().trim(),
                source = if (title == term.word) term.source else "", action = "save", at = System.currentTimeMillis())
            sheet.dismiss()
            if (session == null) tab = 1
            reload { if (session == null) addWord(context.getString(R.string.review_manual), entry) else update(session.id, entry) }
        }
    }

    private fun revise(session: ReviewSession, draft: String, parent: PenDialog): Unit = with(ui) {
        val box = stack()
        pad(box, 24, 4, 24, 16)
        val field = EditText(context).apply {
            contentDescription = context.getString(R.string.review_revised)
            setText(draft)
            setTextColor(Palette.ink)
            textSize = 16f
            minLines = 5
            maxLines = 14
            background = shape(Palette.paper, 10, Palette.border)
            pad(this, 12, 10)
        }
        add(box, field, FILL, WRAP)
        val editor = PenDialog.Builder(context).setTitle(context.getString(R.string.review_revise)).setWidth(640)
            .setView(box).setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.c_save), null).create()
        editor.show()
        editor.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            if (value.isBlank()) { field.requestFocus(); return@setOnClickListener }
            editor.dismiss()
            parent.dismiss()
            reload { revise(session.id, value) }
        }
    }

    private fun details(session: ReviewSession): Unit = with(ui) {
        val box = stack()
        pad(box, 24, 0, 24, 16)
        val sheet = PenDialog.Builder(context).setTitle(stamp(session.at) + "   " + session.origin).setWidth(640)
            .setView(box).setNegativeButton(context.getString(R.string.c_close), null)
            .setNeutralButton(context.getString(R.string.c_delete)) { _, _ ->
                PenDialog.Builder(context).setTitle(context.getString(R.string.review_delete_title))
                    .setMessage(context.getString(R.string.review_delete_note))
                    .setNegativeButton(context.getString(R.string.c_cancel), null)
                    .setPositiveButton(context.getString(R.string.c_delete)) { _, _ -> reload { remove(session.id) } }.show()
            }.create()
        fun passage(label: Int, content: String) {
            val bar = row()
            add(bar, text(context.getString(label), 15, Palette.accent, true), 0, WRAP, 1f)
            add(bar, button(context.getString(R.string.rec_memo_put), R.drawable.ic_text_box, "plain", 13) {
                sheet.dismiss(); put(content)
            }, WRAP, 44)
            add(box, bar, FILL, WRAP)
            add(box, text(content, 16).apply { setTextIsSelectable(true); setLineSpacing(dp(4).toFloat(), 1f) }, FILL, WRAP, bottom = 14)
        }
        val revised = session.revised
        if (session.original.isNotBlank()) {
            add(box, button(context.getString(R.string.review_revise), R.drawable.ic_pencil, "outline") {
                revise(session, revised, sheet)
            }, FILL, 44, bottom = 6)
            if (revised != session.original) passage(R.string.review_revised, revised)
            passage(R.string.review_raw, session.original)
        }
        for (edit in session.edits.asReversed()) {
            line(box)
            val item = stack()
            add(item, text(stamp(edit.at) + "   " + context.getString(R.string.review_revised), 13, Palette.accent), FILL, WRAP)
            add(item, text(edit.text, 15).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP, top = 5)
            pad(item, 0, 12)
            item.setOnClickListener { revise(session, edit.text, sheet) }
            add(box, item, FILL, WRAP)
        }
        if (session.events.isNotEmpty()) add(box, text(context.getString(R.string.review_history), 15, Palette.accent, true), FILL, WRAP, top = 10, bottom = 10)
        for (event in session.events.asReversed()) {
            val label = context.getString(when (event.action) {
                "save" -> R.string.review_added
                "hold" -> R.string.review_hold_state
                "lookup", "search" -> R.string.review_found
                else -> R.string.review_suggest
            })
            line(box)
            val row = stack()
            add(row, text(stamp(event.at) + "   " + label + "   " + source(event), 12, Palette.muted), FILL, WRAP)
            val title = if (event.corrected) event.heard + "  →  " + event.title else event.title
            add(row, text(title, 16, Palette.ink, true), FILL, WRAP, top = 5)
            if (event.meaning.isNotBlank()) add(row, text(event.meaning, 14, Palette.muted), FILL, WRAP, top = 4)
            pad(row, 0, 12)
            row.setOnClickListener { sheet.dismiss(); edit(session, event) }
            add(box, row, FILL, WRAP)
        }
        sheet.show()
    }
}
