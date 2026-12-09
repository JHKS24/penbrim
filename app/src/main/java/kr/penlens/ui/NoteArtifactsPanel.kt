package kr.penlens.ui

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import java.text.Normalizer
import java.util.Locale
import kr.penlens.R
import kr.penlens.artifact.Artifact
import kr.penlens.artifact.ArtifactFiles
import kr.penlens.artifact.ArtifactStore

internal object NoteArtifactsPanel {
    fun show(activity: Activity, store: ArtifactStore, notebookId: String, export: (Artifact) -> Unit,
             importFile: () -> Unit, selectForNote: (Artifact, Bitmap) -> Unit, initial: Artifact? = null,
             context: ((Artifact) -> Unit)? = null, ask: ((Artifact, Bitmap) -> Unit)? = null,
             chat: ((Artifact, () -> Bitmap?, () -> Unit) -> View)? = null): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper())
        val ui = Ui(activity)
        val screen = ArtifactScreen(ui, store)
        val links = NoteArtifactLinks(activity)
        var active: Artifact? = null
        var disposed = false
        var query = ""
        var linkedOnly = false
        var firstVisible = 0
        var firstTop = 0
        lateinit var picker: () -> Unit
        val dialog = object : Dialog(activity) {
            @Deprecated("Compatibility with Android dialog back dispatch")
            override fun onBackPressed() {
                if (active == null) super.onBackPressed() else picker()
            }
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOnDismissListener {
            disposed = true
            screen.dispose()
        }
        fun tell(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
        fun browser(item: Artifact) {
            if (!ArtifactFiles.validLink(item.entry)) return tell(activity.getString(R.string.art_invalid_link))
            try { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.entry))) }
            catch (_: ActivityNotFoundException) { tell(activity.getString(R.string.art_no_browser)) }
        }
        fun open(item: Artifact) {
            if (disposed) return
            screen.dispose()
            active = item
            val allowed = store.scriptsAllowed(item)
            val variant = screen.detail(item, allowed, picker, toggle = {
                if (allowed) {
                    store.setScriptsAllowed(item, false)
                    open(item)
                } else {
                    PenDialog.Builder(activity).setTitle(activity.getString(R.string.art_run_scripts))
                        .setMessage(activity.getString(R.string.art_script_details))
                        .setNegativeButton(ui.context.getString(R.string.c_cancel), null)
                        .setPositiveButton(activity.getString(R.string.art_run)) { _, _ ->
                            if (!disposed && active == item) {
                                store.setScriptsAllowed(item, true)
                                open(item)
                            }
                        }.show()
                }
            }, export = { export(item) },
                contextManager = context?.let { work -> { work(item) } },
                selectForNote = { image -> dialog.dismiss(); selectForNote(item, image) },
                ask = ask?.let { work -> { snap -> work(item, snap) } },
                chat = chat?.let { work -> { capture, close -> work(item, capture, close) } }, browser = { browser(item) })
            dialog.setContentView(variant)
        }

        fun normalize(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        picker = fun() = with(ui) {
            if (disposed) return@with
            screen.dispose()
            active = null
            val page = stack().apply { setBackgroundColor(Palette.bg); pad(this, 18, 12, 18, 16) }
            val head = row()
            add(head, button("", R.drawable.ic_arrow_left, description = activity.getString(R.string.art_back_note)) { dialog.dismiss() }, 44, 44)
            add(head, text(activity.getString(R.string.art_note_artifacts), 22, bold = true), 0, 44, 1f, left = 8)
            add(page, head, FILL, 47, bottom = 9)
            add(page, button(activity.getString(R.string.art_import_link), R.drawable.ic_upload, "primary", action = importFile), FILL, 44, bottom = 9)
            val filters = row()
            val all = button(activity.getString(R.string.art_all), style = "outline", size = 14) {}
            val related = button(activity.getString(R.string.art_linked_here), style = "outline", size = 14) {}
            add(filters, all, WRAP, 39, right = 6)
            add(filters, related, WRAP, 39)
            add(page, filters, FILL, 42, bottom = 6)
            val search = EditText(activity).apply {
                setSingleLine(true)
                hint = activity.getString(R.string.art_search_titles)
                contentDescription = activity.getString(R.string.art_search_titles)
                setText(query)
                textSize = 15f
                background = shape(Palette.paper, 9, Palette.border)
                pad(this, 12, 0)
            }
            add(page, search, FILL, 43, bottom = 8)
            val collection = ListView(activity).apply {
                dividerHeight = dp(2)
                isVerticalScrollBarEnabled = true
            }
            val empty = text("", 14, Palette.muted)
            add(page, empty, FILL, WRAP)
            add(page, collection, FILL, 0, 1f)
            var rows = emptyList<Artifact>()
            val artifacts = store.list()
            var linked = links.read(notebookId)
            lateinit var refresh: () -> Unit
            val adapter = object : BaseAdapter() {
                override fun getCount() = rows.size
                override fun getItem(position: Int) = rows[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = rows[position]
                    val box = row().apply {
                        background = shape(Palette.paper, 9, Palette.border)
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(55)
                    }
                    val status = activity.getString(when (item.type) {
                        "web" -> R.string.art_offline
                        "link" -> R.string.art_shared_link
                        else -> R.string.art_source
                    })
                    add(box, button(activity.getString(R.string.art_title_status, item.title, status), R.drawable.ic_book_open, size = 14, alignLeft = true) {
                        firstVisible = collection.firstVisiblePosition
                        firstTop = collection.getChildAt(0)?.top ?: 0
                        open(item)
                    }.apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, 0, 55, 1f)
                    val isLinked = item.id in linked
                    add(box, button(if (isLinked) ui.context.getString(R.string.set_account_connected) else activity.getString(R.string.art_link), style = if (isLinked) "active" else "outline", size = 13,
                        description = activity.getString(if (isLinked) R.string.art_unlink_named else R.string.art_link_named, item.title)) {
                        if (!links.toggle(notebookId, item.id)) tell(activity.getString(R.string.art_link_failed))
                        linked = links.read(notebookId)
                        refresh()
                    }, WRAP, 43, right = 6)
                    return box
                }
            }
            collection.adapter = adapter
            refresh = {
                val tokens = normalize(query).split(Regex("\\s+")).filter(String::isNotBlank)
                rows = artifacts.filter { item ->
                    (!linkedOnly || item.id in linked) && tokens.all(normalize(item.title)::contains)
                }.sortedByDescending { it.id in linked }
                adapter.notifyDataSetChanged()
                empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                empty.text = when {
                    query.isNotBlank() -> activity.getString(R.string.art_search_empty)
                    linkedOnly -> activity.getString(R.string.art_no_linked)
                    else -> activity.getString(R.string.art_import_first)
                }
                all.isSelected = !linkedOnly
                related.isSelected = linkedOnly
                all.background = shape(if (all.isSelected) Palette.active else Palette.paper, 9, Palette.border)
                related.background = shape(if (related.isSelected) Palette.active else Palette.paper, 9, Palette.border)
            }
            all.setOnClickListener { linkedOnly = false; refresh(); collection.setSelection(0) }
            related.setOnClickListener { linkedOnly = true; refresh(); collection.setSelection(0) }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) {
                    query = value?.toString().orEmpty()
                    refresh()
                    collection.setSelection(0)
                }
                override fun afterTextChanged(value: Editable?) = Unit
            })
            refresh()
            page.isFocusableInTouchMode = true
            page.requestFocus()
            dialog.setContentView(page)
            if (rows.isNotEmpty()) collection.setSelectionFromTop(firstVisible.coerceIn(0, rows.lastIndex), firstTop)
        }
        if (initial == null) picker() else open(initial)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        return AutoCloseable {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (!disposed) dialog.dismiss()
            } else activity.runOnUiThread { if (!disposed) dialog.dismiss() }
        }
    }
}
