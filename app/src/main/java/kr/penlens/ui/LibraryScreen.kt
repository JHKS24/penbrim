package kr.penlens.ui

import android.annotation.SuppressLint
import android.app.Dialog
import kr.penlens.storage.NotebookChanges
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.Kind
import kr.penlens.domain.FolderPath
import kr.penlens.domain.Notebook
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val VIDEO_STUDY_READY = false

internal interface LibraryActions {
    fun navigate(section: String)
    fun open(note: Notebook)
    fun openWindow(note: Notebook)
    fun newNote()
    fun newNoteStyled() = newNote()
    fun importPdf()
    fun importFolder() {}
    fun importSamsungNote()
    fun addFolder(parent: String = "")
    fun renameFolder(name: String)
    fun removeFolder(name: String)
    fun rename(note: Notebook)
    fun move(notes: List<Notebook>)
    fun trash(notes: List<Notebook>)
    fun restore(notes: List<Notebook>)
    fun purge(notes: List<Notebook>)
    fun emptyTrash()
    fun hasRecovery(id: String): Boolean
    fun restoreRecovery(note: Notebook)
    val recoveryIds: Set<String> get() = emptySet()
    fun duplicate(note: Notebook)
    fun share(note: Notebook)
    fun exportPdf(note: Notebook)
    fun artifacts()
    fun records()
    fun video()
    fun settings()
    fun sync()
    fun pageCount(note: Notebook): Int = note.pages
    fun away(note: Notebook): Boolean = false
    fun driveMarks(): kr.penlens.sync.DriveOnlyNotes.Marks? = null
    fun markNotes(notes: List<Notebook>, on: Boolean) {}
    fun markFolder(folder: String, on: Boolean) {}
}

internal enum class LibraryView(val title: String) { LARGE("큰 격자"), SMALL("작은 격자"), LIST("목록"), SIMPLE("간단한 목록") }

internal data class LibrarySyncBadge(val label: String, val color: Int)

internal class LibraryScreen(private val ui: Ui, private val thumbnail: (Notebook, Int, Int, (Bitmap?) -> Unit) -> Unit) {
    private val context get() = ui.context
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val waiting = HashMap<String, MutableSet<ImageView>>()
    private var disposed = false

    companion object {
        private const val RAIL_WIDTH = 240
        const val ALL = "보관함"
        const val RECENT = "최근 문서"
        const val FAVORITES = "즐겨찾기"
        const val TRASH = "휴지통"
        const val RECOVERY = "/recovery"
        const val FOLDERS = "/"
        val RESERVED = setOf(ALL, RECENT, FAVORITES, TRASH, RECOVERY, FOLDERS)

        fun up(section: String): String = when {
            section == ALL -> ALL
            section in RESERVED -> ALL
            '/' in section -> FolderPath.parent(section)
            else -> FOLDERS
        }
        private const val PREFS = "penlens-library-view"

        val FOLDER_COLORS = intArrayOf(0xFFA3ABB8.toInt(), 0xFF5B8DEF.toInt(), 0xFFF5C451.toInt(), 0xFFF39A4A.toInt(),
            0xFFE86A6A.toInt(), 0xFF5DB884.toInt(), 0xFF9A7BE3.toInt(), 0xFFE883B5.toInt())

        fun folderColor(context: Context, name: String): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("folder-color/$name", FOLDER_COLORS[0])

        fun renameFolderColor(context: Context, from: String, to: String) {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val edit = p.edit()
            colored(p, from).forEach { path ->
                edit.putInt("folder-color/${FolderPath.rename(path, from, to)}", p.getInt("folder-color/$path", FOLDER_COLORS[0]))
                    .remove("folder-color/$path")
            }
            edit.apply()
        }

        fun forgetFolderColor(context: Context, name: String) {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val edit = p.edit()
            colored(p, name).forEach { edit.remove("folder-color/$it") }
            edit.apply()
        }

        private fun colored(p: android.content.SharedPreferences, folder: String): List<String> =
            p.all.keys.filter { it.startsWith("folder-color/") }.map { it.removePrefix("folder-color/") }
                .filter { folder.isNotEmpty() && FolderPath.within(it, folder) }

        private val thumbs = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
        fun trimThumbnails() = thumbs.evictAll()
    }

    private lateinit var actions: LibraryActions
    private var documents = emptyList<Notebook>()
    private var trashed = emptyList<Pair<Notebook, Long>>()
    private var folders = emptyList<String>()
    private var selected = ALL
    private var seenCovers = NotebookChanges.coverGeneration
    private var shownDate = java.time.LocalDate.now()
    private var cloud: LibrarySyncBadge? = null
    private var recoveryIds = emptySet<String>()
    private val recovery get() = selected == RECOVERY
    private val trash get() = selected == TRASH || recovery
    private val trashCount get() = trashed.count { it.first.id !in recoveryIds }
    private val trashTimes = HashMap<String, Long>()
    private var folderCounts = emptyMap<String, Int>()
    private val inFolders get() = selected == FOLDERS || selected !in RESERVED
    private val here get() = if (selected == FOLDERS || selected in RESERVED) "" else selected
    private var tiles = emptyList<String>()

    private var sort = LibrarySort.entries.firstOrNull { it.name == prefs.getString("sort", null) } ?: LibrarySort.RECENT
    private var view = LibraryView.entries.firstOrNull { it.name == prefs.getString("view", null) }
        ?: if (prefs.getBoolean("list", false)) LibraryView.LIST else LibraryView.LARGE
    private var grouped = prefs.getBoolean("group-by-date", true)
    private var favoritesTop = prefs.getBoolean("favorites-top", false)
    private var favorites = prefs.getStringSet("favorites", emptySet()).orEmpty().toSet()

    init {
        val pins = prefs.getStringSet("pinned", emptySet()).orEmpty()
        if (pins.isNotEmpty()) {
            favorites = favorites + pins; favoritesTop = true
            prefs.edit().putStringSet("favorites", favorites).putBoolean("favorites-top", true).remove("pinned").apply()
        }
    }

    private var query = ""
    private var searching = false
    private var selecting = false
    private val chosen = LinkedHashSet<String>()
    private var visible = emptyList<Notebook>()
    private var pins = emptySet<String>()
    private var rows = emptyList<Row>()
    private var columns = 2
    private var cell = 0
    private var folderColumns = 4
    private var folderCell = 0

    private var screenRoot: LinearLayout? = null
    private var railView: View? = null
    private var railLine: View? = null
    private var barLine: View? = null
    private var railBox: FrameLayout? = null
    private var railMotion: android.animation.ValueAnimator? = null
    private var railShown = prefs.getBoolean("rail-shown", true)
    private val openFolders = HashSet<String>(prefs.getStringSet("folders-open", emptySet()).orEmpty())
    private lateinit var bar: LinearLayout
    private lateinit var list: ListView
    private lateinit var fab: ImageButton
    private lateinit var selectionBar: LinearLayout
    private lateinit var smallTitle: TextView
    private var selectionTitle: TextView? = null
    private var selectAll: CheckBox? = null
    private val adapter = RowAdapter()

    private sealed class Row(val type: Int) {
        object Title : Row(0)
        class Head(val text: String) : Row(1)
        class Folders(val names: List<String>) : Row(2)
        class Notes(val notes: List<Notebook>) : Row(3)
        class Item(val note: Notebook) : Row(4)
        object Empty : Row(5)
    }

    fun dispose() { disposed = true; waiting.clear(); syncButton = null }

    fun back(): Boolean = when {
        selecting -> { endSelection(); true }
        searching -> { closeSearch(); true }
        else -> false
    }

    fun make(documents: List<Notebook>, trashed: List<Pair<Notebook, Long>>, folders: List<String>, selected: String,
             cloud: LibrarySyncBadge?, actions: LibraryActions): View = with(ui) {
        this@LibraryScreen.actions = actions
        recoveryIds = actions.recoveryIds
        this@LibraryScreen.documents = documents
        this@LibraryScreen.trashed = trashed
        this@LibraryScreen.folders = folders
        this@LibraryScreen.selected = selected
        this@LibraryScreen.cloud = cloud
        trashTimes.clear(); trashed.forEach { trashTimes[it.first.id] = it.second }
        folderCounts = FolderPath.counts(documents.map { it.folder })

        val root = row().apply { gravity = Gravity.TOP; setBackgroundColor(Palette.bg) }
        screenRoot = root
        if (wide) {
            val box = FrameLayout(context).apply { clipChildren = true; visibility = if (railShown) View.VISIBLE else View.GONE }
            box.addView(rail(null).also { railView = it }, FrameLayout.LayoutParams(dp(RAIL_WIDTH), FILL, Gravity.END))
            railBox = box
            add(root, box, RAIL_WIDTH, FILL)
            add(root, View(context).apply {
                setBackgroundColor(Palette.border); railLine = this; visibility = if (railShown) View.VISIBLE else View.GONE
            }, 1, FILL)
        } else { railView = null; railLine = null; railBox = null }
        val main = FrameLayout(context)
        add(root, main, 0, FILL, 1f)
        val column = stack()
        main.addView(column, FrameLayout.LayoutParams(FILL, FILL))
        bar = row().apply { pad(this, if (wide) 20 else 4, 0, if (wide) 14 else 4, 0) }
        add(column, bar, FILL, 60)
        barLine = View(context).apply { setBackgroundColor(Palette.border); alpha = 0f }
        add(column, barLine!!, FILL, 1)
        smallTitle = text("", 19, bold = true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; alpha = 0f }
        val side = if (wide) 28 else 16
        list = ListView(context).apply {
            divider = null; dividerHeight = 0
            selector = ColorDrawable(0)
            clipToPadding = false
            setPadding(dp(side), 0, dp(side), dp(132))
            isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true
            adapter = this@LibraryScreen.adapter
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: AbsListView, state: Int) = Unit
                override fun onScroll(v: AbsListView, first: Int, count: Int, total: Int) = updateSmallTitle()
            })
            addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
                if (r - l != oldR - oldL) post { if (!disposed && measureColumns()) rebuild() }
            }
        }
        add(column, list, FILL, 0, 1f)

        fab = ImageButton(context).apply {
            setImageResource(R.drawable.ic_square_pen)
            imageTintList = ColorStateList.valueOf(Palette.paper)
            scaleType = ImageView.ScaleType.CENTER
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(Palette.accent, 30), null)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            elevation = dp(8).toFloat()
            contentDescription = context.getString(R.string.library_new_note)
            tooltipText = context.getString(R.string.ui_new_note_touch_and_hold_to_choose_a_template)
            setOnClickListener { actions.newNote() }
            setOnLongClickListener { actions.newNoteStyled(); true }
            stylusHint(this)
        }
        main.addView(fab, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(if (wide) 32 else 22), dp(if (wide) 32 else 26))
        })
        selectionBar = row().apply {
            gravity = Gravity.CENTER
            background = shape(Palette.paper, 30, Palette.border)
            elevation = dp(12).toFloat()
            pad(this, 10, 0)
            visibility = View.GONE
        }
        main.addView(selectionBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(72),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(22) })

        measureColumns()
        paintBar()
        refresh()
        root
    }

    fun update(documents: List<Notebook>, trashed: List<Pair<Notebook, Long>>, folders: List<String>) =
        update(documents, trashed, folders, false)

    fun update(documents: List<Notebook>, trashed: List<Pair<Notebook, Long>>, folders: List<String>, localityChanged: Boolean) {
        if (disposed) return
        val generation = NotebookChanges.coverGeneration
        val today = java.time.LocalDate.now()
        val archive = actions.recoveryIds
        if (archive == recoveryIds && !localityChanged && today == shownDate && generation == seenCovers && this.documents == documents && this.trashed == trashed && this.folders == folders) return
        seenCovers = generation
        shownDate = today
        val counts = FolderPath.counts(documents.map { it.folder })
        val railChanged = archive != recoveryIds || this.folders != folders || counts != folderCounts || this.documents.size != documents.size ||
            this.trashed.size != trashed.size || this.documents.count { it.id in favorites } != documents.count { it.id in favorites }
        this.documents = documents
        recoveryIds = archive
        this.trashed = trashed
        this.folders = folders
        trashTimes.clear(); trashed.forEach { trashTimes[it.first.id] = it.second }
        folderCounts = counts
        refresh()
        if (!railChanged) return
        val box = railBox ?: return
        val old = railView ?: return
        val fresh = rail(null).apply { visibility = old.visibility }
        box.removeView(old)
        box.addView(fresh, old.layoutParams)
        railView = fresh
    }

    private fun refresh() {
        val all = if (trash) trashed.map { it.first }.filter { (it.id in recoveryIds) == recovery } else documents
        val (base, filter) = when {
            !inFolders -> all to null
            query.isNotBlank() -> all.filter { FolderPath.within(it.folder, here) } to null
            else -> all to here
        }
        pins = if (trash || !favoritesTop || selected == FAVORITES) emptySet() else favorites
        val order = if (trash) LibrarySort.RECENT else sort
        visible = LibraryQuery.apply(base, filter, query, selected == FAVORITES, favorites, pins, order, locale)
            .let { if (selected == RECENT) it.take(40) else it }
        chosen.retainAll(visible.mapTo(HashSet()) { it.id })
        rebuild()
        fab.visibility = if (trash || selecting) View.GONE else View.VISIBLE
        if (selecting) selectionChanged()
    }

    private fun rebuild() {
        val out = ArrayList<Row>()
        out.add(Row.Title)
        tiles = if (inFolders && query.isBlank()) FolderPath.children(here, folders) else emptyList()
        val showFolders = tiles.isNotEmpty()
        if (showFolders) tiles.chunked(folderColumns).forEach { out.add(Row.Folders(it)) }
        if (visible.isEmpty()) { if (!showFolders) out.add(Row.Empty) }
        else {
            val order = if (trash) LibrarySort.RECENT else sort
            val sections = LibraryQuery.sections(visible, pins, grouped && order.byDate && !trash, System.currentTimeMillis())
            sections.forEachIndexed { i, section ->
                val title = when (section.title) {
                    null -> null
                    LibraryQuery.PINNED -> context.getString(R.string.library_favorites)
                    "오늘" -> context.getString(R.string.generic_date_today)
                    "이번 주" -> context.getString(R.string.generic_date_week)
                    "이번 달" -> context.getString(R.string.generic_date_month)
                    else -> {
                        val date = Calendar.getInstance().apply { timeInMillis = section.notes.first().modified }
                        val skeleton = if (date.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)) "MMMM" else "yMMMM"
                        SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton), locale)
                            .format(Date(section.notes.first().modified))
                    }
                } ?: if (i == 0 && showFolders) context.getString(R.string.chat_export_note) else null
                if (title != null) out.add(Row.Head(title))
                if (view == LibraryView.LARGE || view == LibraryView.SMALL) section.notes.chunked(columns).forEach { out.add(Row.Notes(it)) }
                else section.notes.forEach { out.add(Row.Item(it)) }
            }
        }
        rows = out
        adapter.notifyDataSetChanged()
    }

    private fun measureColumns(): Boolean = with(ui) {
        val side = dp(if (wide) 28 else 16)
        val outer = list.width.takeIf { it > 0 }
            ?: (context.resources.displayMetrics.widthPixels - if (wide) dp(265) else 0)
        val width = outer - 2 * side
        val gap = dp(if (view == LibraryView.SMALL) 12 else 16)
        val min = dp(when (view) { LibraryView.SMALL -> if (wide) 128 else 98; else -> if (wide) 180 else 146 })
        val nextColumns = ((width + gap) / (min + gap)).coerceAtLeast(2)
        val nextCell = (width - gap * (nextColumns - 1)) / nextColumns
        val fgap = dp(12)
        val nextFolders = ((width + fgap) / (dp(if (wide) 128 else 78) + fgap)).coerceIn(3, 9)
        val changed = nextColumns != columns || nextCell != cell || nextFolders != folderColumns
        columns = nextColumns; cell = nextCell
        folderColumns = nextFolders; folderCell = (width - fgap * (folderColumns - 1)) / folderColumns
        changed
    }

    private fun titleText() = when {
        selected == ALL -> context.getString(R.string.ui_all_notes)
        selected == FOLDERS -> context.getString(R.string.library_folders)
        selected == RECENT -> context.getString(R.string.library_recent)
        selected == FAVORITES -> context.getString(R.string.library_favorites)
        selected == TRASH -> context.getString(R.string.library_trash)
        recovery -> context.getString(R.string.library_recovery)
        else -> FolderPath.name(selected)
    }

    private fun noteCount(n: Int) = context.resources.getQuantityString(R.plurals.note_count, n, n)

    private fun subtitle(): String {
        val counts = when {
            query.isNotBlank() -> context.resources.getQuantityString(R.plurals.search_results, visible.size, visible.size)
            recovery -> context.getString(R.string.library_recovery_count, trashed.size - trashCount)
            trash -> if (trashCount == 0) context.getString(R.string.library_trash_empty) else noteCount(trashCount)
            inFolders && tiles.isNotEmpty() -> context.getString(R.string.library_counts, context.resources.getQuantityString(R.plurals.folder_count, tiles.size, tiles.size), noteCount(visible.size))
            else -> noteCount(visible.size)
        }
        val parent = if (selected !in RESERVED) FolderPath.parent(selected) else ""
        return if (parent.isEmpty()) counts else context.getString(R.string.library_in_folder_counts, FolderPath.label(parent), counts)
    }

    private fun updateSmallTitle() {
        if (!::list.isInitialized) return
        val first = list.getChildAt(0)
        val scrolled = list.firstVisiblePosition > 0 || (first != null && first.top < -first.height / 2)
        val target = if (scrolled || searching) 1f else 0f
        if (smallTitle.tag != target) {
            smallTitle.tag = target
            smallTitle.animate().alpha(target).setDuration(Motion.ms(160)).setInterpolator(Motion.easeOut).start()
            barLine?.animate()?.alpha(target)?.setDuration(Motion.ms(160))?.setInterpolator(Motion.easeOut)?.start()
        }
    }

    private fun paintBar() = with(ui) {
        bar.removeAllViews()
        (smallTitle.parent as? ViewGroup)?.removeView(smallTitle)
        selectionTitle = null; selectAll = null
        when {
            selecting -> {
                val all = CheckBox(context).apply {
                    text = context.getString(R.string.library_sel_all); textSize = 14f; setTextColor(Palette.muted)
                    setOnClickListener {
                        if (chosen.size == visible.size) chosen.clear() else visible.forEach { chosen.add(it.id) }
                        selectionChanged()
                    }
                }
                selectAll = all
                add(bar, all, WRAP, 48, left = 8)
                val title = text("", 20, bold = true).apply { isSingleLine = true }
                selectionTitle = title
                add(bar, title, 0, 48, 1f, left = 12)
                add(bar, button(context.getString(R.string.c_done), size = 15) { endSelection() }, WRAP, 44)
                selectionChanged()
            }
            searching -> {
                add(bar, icon(R.drawable.ic_arrow_left, context.getString(R.string.library_close_search)) { closeSearch() }, 48, 48)
                val field = EditText(context).apply {
                    isSingleLine = true
                    imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    hint = context.getString(R.string.library_search_ph); contentDescription = context.getString(R.string.ui_search_notes)
                    textSize = 16f; setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
                    background = shape(Palette.neutral, 22)
                    pad(this, 16, 0)
                    setText(query); setSelection(query.length)
                    setOnEditorActionListener { _, action, _ ->
                        if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
                            clearFocus(); true
                        }
                    }
                }
                val update = Runnable { if (!disposed) refresh() }
                field.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        query = s?.toString().orEmpty()
                        field.removeCallbacks(update); field.postDelayed(update, 120L)
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
                add(bar, field, 0, 44, 1f, left = 4, right = 10)
                field.post {
                    field.requestFocus()
                    context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field, 0)
                }
            }
            else -> {
                if (selected !in RESERVED) add(bar, icon(R.drawable.ic_arrow_left,
                    if ('/' in selected) context.getString(R.string.library_back_named, FolderPath.name(FolderPath.parent(selected))) else context.getString(R.string.ui_back_to_folders)) { actions.navigate(up(selected)) }, 48, 48)
                else if (!wide) add(bar, icon(R.drawable.ic_menu, context.getString(R.string.ui_menu)) { openDrawer() }, 48, 48)
                else if (!railShown) add(bar, icon(R.drawable.ic_panel_left, context.getString(R.string.library_show_sidebar)) { showRail(true) }, 48, 48)
                smallTitle.text = titleText()
                add(bar, smallTitle, 0, 48, 1f, left = 8)
                if (trash) {
                    if (!recovery && trashCount > 0) add(bar, button(context.getString(R.string.ui_empty), size = 15) { actions.emptyTrash() }, WRAP, 44)
                } else add(bar, button(context.getString(R.string.ui_import_pdf), R.drawable.ic_file_input, "plain", 15) {}.apply {
                    setOnClickListener { anchor -> importMenu(anchor) }
                    setTextColor(Palette.ink); compoundDrawablesRelative[0]?.setTint(Palette.ink)
                }, WRAP, 44, right = 2)
                if (!trash) {
                    val sortButton = icon(R.drawable.ic_sort, context.getString(R.string.library_sort)) {}
                    sortButton.setOnClickListener { sortMenu(sortButton) }
                    add(bar, sortButton, 48, 48)
                }
                val viewButton = icon(R.drawable.ic_layout_grid, context.getString(R.string.library_view)) {}
                viewButton.setOnClickListener { viewMenu(viewButton) }
                add(bar, viewButton, 48, 48)
                add(bar, icon(R.drawable.ic_search, context.getString(R.string.library_search)) { openSearch() }, 48, 48)
                val more = icon(R.drawable.ic_ellipsis_vertical, context.getString(R.string.c_more)) {}
                more.setOnClickListener { moreMenu(more) }
                add(bar, more, 48, 48)
                updateSmallTitle()
            }
        }
    }

    private fun openSearch() { searching = true; paintBar(); updateSmallTitle() }

    private fun closeSearch() {
        searching = false
        bar.findFocus()?.let { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        query = ""
        paintBar(); refresh()
    }

    private fun moreMenu(anchor: View) {
        val groups = ArrayList<List<MenuEntry>>()
        groups += listOf(
            MenuEntry(context.getString(R.string.library_select), R.drawable.ic_square_check, enabled = visible.isNotEmpty()) { startSelection(null) },
            MenuEntry(context.getString(R.string.library_view), R.drawable.ic_layout_grid, more = true) { anchor.post { viewMenu(anchor) } },
            MenuEntry(context.getString(R.string.library_sort), R.drawable.ic_sort, enabled = !trash, more = true) { anchor.post { sortMenu(anchor) } })
        if (!trash) groups += listOf(MenuEntry(context.getString(R.string.imp_title), R.drawable.ic_file_input) { actions.importSamsungNote() })
        if (!recovery) groups += if (trash) listOf(MenuEntry(context.getString(R.string.library_empty_trash), R.drawable.ic_trash_2, enabled = trashCount > 0, danger = true) { actions.emptyTrash() })
        else listOf(MenuEntry(if (inFolders && here.isNotEmpty()) context.getString(R.string.ui_add_a_subfolder) else context.getString(R.string.library_add_folder), R.drawable.ic_folder_plus) {
                actions.addFolder(if (inFolders) here else "")
            },
            MenuEntry(context.getString(R.string.library_manage_folders), R.drawable.ic_folder, enabled = folders.isNotEmpty()) { manageFolders() })
        ui.menuCard(anchor, groups, width = 268)
    }

    private fun viewMenu(anchor: View) {
        ui.menuCard(anchor, listOf(LibraryView.entries.map { option ->
            MenuEntry(context.getString(when (option) { LibraryView.LARGE -> R.string.view_big; LibraryView.SMALL -> R.string.view_small; LibraryView.LIST -> R.string.view_list; LibraryView.SIMPLE -> R.string.view_compact }), chosen = option == view) {
                view = option
                prefs.edit().putString("view", view.name).remove("list").apply()
                measureColumns(); rebuild()
            }
        }), width = 220)
    }

    private fun importMenu(anchor: View) {
        ui.menuCard(anchor, listOf(listOf(
            MenuEntry(context.getString(R.string.lib2_pick_files)) { actions.importPdf() },
            MenuEntry(context.getString(R.string.lib2_import_folder)) { actions.importFolder() })), width = 268)
    }

    private fun sortMenu(anchor: View) {
        ui.menuCard(anchor, listOf(
            LibrarySort.entries.map { option ->
                MenuEntry(context.getString(when (option) { LibrarySort.RECENT -> R.string.order_recent; LibrarySort.OLDEST -> R.string.order_oldest; LibrarySort.TITLE -> R.string.order_az; LibrarySort.TITLE_DESC -> R.string.order_za; LibrarySort.PAGES -> R.string.order_pages }), chosen = option == sort) {
                    sort = option
                    prefs.edit().putString("sort", sort.name).apply()
                    refresh()
                }
            },
            listOf(
                MenuEntry(context.getString(R.string.library_group_by_date), enabled = sort.byDate, checked = grouped) {
                    grouped = !grouped
                    prefs.edit().putBoolean("group-by-date", grouped).apply()
                    refresh()
                },
                MenuEntry(context.getString(R.string.library_fav_top), checked = favoritesTop) {
                    favoritesTop = !favoritesTop
                    prefs.edit().putBoolean("favorites-top", favoritesTop).apply()
                    refresh()
                })), width = 268)
    }

    private fun folderMenu(anchor: View, name: String) {
        ui.menuCard(anchor, listOf(listOf(
            MenuEntry(context.getString(R.string.ui_add_a_subfolder), R.drawable.ic_folder_plus) { actions.addFolder(name) },
            MenuEntry(context.getString(R.string.c_rename), R.drawable.ic_pen_line) { actions.renameFolder(name) },
            MenuEntry(context.getString(R.string.ui_change_folder_color), R.drawable.ic_palette) { chooseFolderColor(name) }),
            listOfNotNull(folderMarkEntry(name)),
            listOf(MenuEntry(context.getString(R.string.ui_delete_folder), R.drawable.ic_trash_2, danger = true) { actions.removeFolder(name) }))
            .filter { it.isNotEmpty() }, width = 260)
    }

    private fun manageFolders() {
        PenDialog.Builder(context).setTitle(context.getString(R.string.library_manage_folders)).setItems(folders.map(FolderPath::label).toTypedArray()) { _, which ->
            val name = folders[which]
            val mark = folderMarkEntry(name)?.takeIf { it.enabled }
            val choices = listOfNotNull<Pair<String, () -> Unit>>(
                context.getString(R.string.ui_add_a_subfolder) to { actions.addFolder(name) },
                context.getString(R.string.c_rename) to { actions.renameFolder(name) },
                context.getString(R.string.ui_change_folder_color) to { chooseFolderColor(name) },
                mark?.let { context.getString(if (it.checked == true) R.string.drive_mark_off else R.string.drive_only_mode) to it.run },
                context.getString(R.string.ui_delete_folder) to { actions.removeFolder(name) })
            PenDialog.Builder(context).setTitle(FolderPath.label(name))
                .setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
                .setNegativeButton(context.getString(R.string.c_close), null).show()
        }.setNegativeButton(context.getString(R.string.c_close), null).show()
    }

    private fun chooseFolderColor(name: String) = with(ui) {
        val current = folderColor(context, name)
        var dialog: PenDialog? = null
        val swatches = row().apply { gravity = Gravity.CENTER; pad(this, 16, 12) }
        FOLDER_COLORS.forEach { color ->
            val dot = object : View(context) {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val r = width / 2f
                    paint.style = Paint.Style.FILL; paint.color = color
                    canvas.drawCircle(r, r, r - dp(5), paint)
                    if (color == current) {
                        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = Palette.ink
                        canvas.drawCircle(r, r, r - dp(1), paint)
                    }
                }
            }.apply {
                contentDescription = context.getString(R.string.ui_folder_color)
                setOnClickListener {
                    prefs.edit().putInt("folder-color/$name", color).apply()
                    dialog?.dismiss()
                    actions.navigate(selected)
                }
            }
            add(swatches, dot, 44, 44, left = 3, right = 3)
        }
        val scroll = android.widget.HorizontalScrollView(context).apply { addView(swatches) }
        dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.ui_folder_color)).setView(scroll).setNegativeButton(context.getString(R.string.c_close), null).show()
    }

    private fun startSelection(first: Notebook?) {
        if (searching) {
            searching = false
            bar.findFocus()?.let { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        }
        selecting = true
        chosen.clear(); first?.let { chosen.add(it.id) }
        fab.visibility = View.GONE
        paintBar()
        adapter.notifyDataSetChanged()
    }

    private fun endSelection() {
        selecting = false
        chosen.clear()
        selectionBar.visibility = View.GONE
        fab.visibility = if (trash) View.GONE else View.VISIBLE
        paintBar()
        adapter.notifyDataSetChanged()
    }

    private fun toggle(note: Notebook) {
        if (!chosen.add(note.id)) chosen.remove(note.id)
        selectionChanged()
        adapter.notifyDataSetChanged()
    }

    private fun selectionChanged() {
        selectionTitle?.text = if (chosen.isEmpty()) context.getString(R.string.library_sel_none) else context.getString(R.string.library_num_selected, chosen.size)
        selectAll?.isChecked = visible.isNotEmpty() && chosen.size == visible.size
        paintSelectionBar()
        adapter.notifyDataSetChanged()
    }

    private fun paintSelectionBar() = with(ui) {
        selectionBar.removeAllViews()
        selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        if (!selecting) return
        val picked = visible.filter { it.id in chosen }
        val any = picked.isNotEmpty()
        val one = picked.size == 1
        fun item(label: String, icon: Int, enabled: Boolean, danger: Boolean = false, run: (View) -> Unit) {
            val tint = if (danger) Palette.danger else Palette.ink
            val cell = stack().apply {
                gravity = Gravity.CENTER
                isEnabled = enabled; alpha = if (enabled) 1f else .35f
                background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 16))
                contentDescription = label
                setOnClickListener { if (enabled) run(this) }
            }
            add(cell, iconMark(icon, tint).apply { pad(this, 0, 0) }, 24, 24)
            add(cell, text(label, 12, tint).apply { gravity = Gravity.CENTER }, WRAP, 18, top = 5)
            add(selectionBar, cell, 78, 64)
        }
        if (recovery) {
            item(context.getString(R.string.library_recovery_restore), R.drawable.ic_rotate_ccw, one) { actions.restoreRecovery(picked.single()) }
            return
        }
        if (trash) {
            item(context.getString(R.string.library_sel_restore), R.drawable.ic_rotate_ccw, any) { actions.restore(picked) }
            item(context.getString(R.string.library_sel_purge), R.drawable.ic_trash_2, any, danger = true) { actions.purge(picked) }
            return
        }
        item(context.getString(R.string.c_go), R.drawable.ic_folder_input, any) { actions.move(picked) }
        item(context.getString(R.string.library_sel_share), R.drawable.ic_share, one) { actions.share(picked[0]) }
        val allFavorite = any && picked.all { it.id in favorites }
        item(if (allFavorite) context.getString(R.string.library_sel_unfav) else context.getString(R.string.library_favorites), R.drawable.ic_star, any) {
            val ids = picked.map { it.id }
            favorites = if (allFavorite) favorites - ids.toSet() else favorites + ids
            prefs.edit().putStringSet("favorites", favorites).apply()
            endSelection(); refresh()
        }
        item(context.getString(R.string.c_delete), R.drawable.ic_trash_2, any) { actions.trash(picked) }
        item(context.getString(R.string.c_more), R.drawable.ic_ellipsis_vertical, any) { anchor ->
            val note = picked[0]
            val groups = mutableListOf(listOf(
                MenuEntry(context.getString(R.string.library_open_window), R.drawable.ic_app_window, one) { actions.openWindow(note); endSelection() },
                MenuEntry(context.getString(R.string.c_rename), R.drawable.ic_pen_line, one) { actions.rename(note) },
                MenuEntry(context.getString(R.string.library_copy_note), R.drawable.ic_copy_plus, one) { actions.duplicate(note) },
                MenuEntry(context.getString(R.string.library_save_pdf), R.drawable.ic_file_down, one) { actions.exportPdf(note) }) +
                if (one && actions.hasRecovery(note.id)) listOf(MenuEntry(context.getString(R.string.ui_restore_the_previous_version), R.drawable.ic_rotate_ccw) { actions.restoreRecovery(note) }) else emptyList())
            driveMarkEntry(picked)?.let { groups.add(listOf(it)) }
            menuCard(anchor, groups, width = 260)
        }
    }

    private fun driveMarkEntry(picked: List<Notebook>): MenuEntry? {
        val marks = actions.driveMarks() ?: return null
        val byFolder = picked.all { marks.folderMark(it.folder) != null }
        val on = picked.all(marks::covers)
        val label = context.getString(if (byFolder) R.string.drive_mark_by_folder else R.string.drive_only_mode)
        return MenuEntry(label, R.drawable.ic_cloud, enabled = !byFolder, checked = on) {
            actions.markNotes(picked.filter { marks.folderMark(it.folder) == null }, !on); endSelection()
        }
    }

    private fun folderMarkEntry(name: String): MenuEntry? {
        val marks = actions.driveMarks() ?: return null
        val around = marks.folderMark(FolderPath.parent(name))
        return MenuEntry(context.getString(if (around != null) R.string.drive_mark_by_folder else R.string.drive_only_mode), R.drawable.ic_cloud,
            enabled = around == null, checked = around != null || name in marks.folders) { actions.markFolder(name, name !in marks.folders) }
    }

    private fun rail(dismiss: (() -> Unit)?): View = with(ui) {
        val outer = stack().apply { setBackgroundColor(Palette.rail); pad(this, 12, 16, 12, 12) }
        fun go(run: () -> Unit) { dismiss?.invoke(); run() }
        val head = row()
        add(head, ImageView(context).apply { setImageResource(R.drawable.penlens) }, 32, 32, left = 6)
        add(head, text("Penbrim", 19, Palette.ink, true).apply { isSingleLine = true }, 0, 40, 1f, left = 10)
        if (dismiss == null) add(head, icon(R.drawable.ic_panel_left, context.getString(R.string.library_hide_sidebar)) { showRail(false) }, 44, 44)
        add(head, icon(R.drawable.ic_settings, context.getString(R.string.library_settings)) { go(actions::settings) }, 44, 44)
        add(outer, head, FILL, 48, bottom = 12)
        val col = stack()
        fun entry(label: String, icon: Int, title: String, count: Int?, tint: Int? = null, indent: Int = 0,
                  cloud: Boolean = false, arrow: View? = null, arrowRoom: Boolean = false, long: ((View) -> Unit)? = null): LinearLayout {
            val active = selected == label
            val line = row().apply {
                pad(this, (if (arrowRoom) 2 else 14) + 16 * indent, 0, 12, 0)
                background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), if (active) selectionMark() else null, shape(Palette.paper, 6))
                contentDescription = title + (if (count != null) ", $count" else "") + if (active) context.getString(R.string.ui_selected) else ""
                setOnClickListener { go { actions.navigate(label) } }
                if (long != null) setOnLongClickListener { long(this); true }
                pressable(this)
            }
            if (arrowRoom) add(line, arrow ?: View(context), 24, 40)
            add(line, iconMark(icon, tint ?: if (active) Palette.accent else Palette.muted).apply { pad(this, 0, 0) }, 20, 20, right = 12)
            add(line, text(title, 14, if (active) Palette.ink else Palette.muted, active).apply {
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }, 0, 40, 1f)
            if (cloud) {
                add(line, iconMark(R.drawable.ic_cloud, Palette.quiet).apply { pad(this, 0, 0) }, 16, 16, left = 6)
                line.contentDescription = "${line.contentDescription}, ${context.getString(R.string.drive_only_mode)}"
            }
            if (count != null) add(line, text("$count", 13, Palette.quiet), WRAP, 40, left = 8)
            add(col, line, FILL, 40, bottom = 2)
            return line
        }
        entry(ALL, R.drawable.ic_library_big, context.getString(R.string.ui_all_notes), documents.size)
        entry(FOLDERS, R.drawable.ic_folder, context.getString(R.string.library_folders), null)
        entry(RECENT, R.drawable.ic_history, context.getString(R.string.library_recent), null)
        entry(FAVORITES, R.drawable.ic_star, context.getString(R.string.library_favorites), documents.count { it.id in favorites })
        entry(TRASH, R.drawable.ic_trash_2, context.getString(R.string.library_trash), trashCount)
        if (recoveryIds.isNotEmpty()) entry(RECOVERY, R.drawable.ic_rotate_ccw, context.getString(R.string.library_recovery), trashed.size - trashCount)
        dots(col, 8, 8, 6)
        val heading = row()
        add(heading, text(context.getString(R.string.library_folders), 13, Palette.muted, true), 0, 36, 1f, left = 12)
        add(heading, icon(R.drawable.ic_folder_plus, context.getString(R.string.library_add_folder)) { go { actions.addFolder("") } }, 40, 40)
        add(col, heading, FILL, 40)
        val marks = actions.driveMarks()
        val parents = folders.map(FolderPath::parent).filter { it.isNotEmpty() }.toSet()
        if (selected !in RESERVED) {
            var above = FolderPath.parent(selected)
            while (above.isNotEmpty()) { openFolders.add(above); above = FolderPath.parent(above) }
        }
        val rows = LinkedHashMap<String, View>()
        val arrows = HashMap<String, View>()
        fun fold(turning: String? = null) {
            for ((folder, line) in rows) {
                var above = FolderPath.parent(folder)
                var shown = true
                while (above.isNotEmpty()) { if (above !in openFolders) { shown = false; break }; above = FolderPath.parent(above) }
                line.visibility = if (shown) View.VISIBLE else View.GONE
            }
            for ((folder, arrow) in arrows) {
                val open = folder in openFolders
                if (folder == turning) arrow.animate().rotation(if (open) 90f else 0f).setDuration(Motion.ms(160)).setInterpolator(Motion.easeOut).start()
                else arrow.rotation = if (open) 90f else 0f
                arrow.contentDescription = context.getString(if (open) R.string.library_folder_collapse else R.string.library_folder_expand, FolderPath.name(folder))
            }
        }
        folders.forEach { folder ->
            val arrow = if (folder !in parents) null else iconMark(R.drawable.ic_chevron_right, Palette.quiet).apply {
                pad(this, 5, 13)
                setOnClickListener {
                    if (!openFolders.add(folder)) openFolders.remove(folder)
                    prefs.edit().putStringSet("folders-open", openFolders.filter { it in folders }.toSet()).apply()
                    fold(turning = folder)
                }
            }
            if (arrow != null) arrows[folder] = arrow
            rows[folder] = entry(folder, R.drawable.ic_folder, FolderPath.name(folder), folderCounts[folder] ?: 0, folderColor(context, folder),
                indent = minOf(FolderPath.depth(folder), 4), cloud = folder in marks?.folders.orEmpty(),
                arrow = arrow, arrowRoom = parents.isNotEmpty()) { anchor ->
                if (dismiss == null) folderMenu(anchor, folder) else go { manageFolders() }
            }
        }
        fold()
        if (folders.isEmpty()) add(col, text(context.getString(R.string.library_no_folders), 12, Palette.muted), FILL, WRAP, left = 12, top = 2, bottom = 6)
        dots(col, 8, 8, 6)
        add(col, button(context.getString(R.string.library_artifacts), R.drawable.ic_app_window, size = 15, alignLeft = true) { go(actions::artifacts) }, FILL, 44)
        add(col, button(context.getString(R.string.library_chats), R.drawable.ic_history, size = 15, alignLeft = true) { go(actions::records) }, FILL, 44)
        if (VIDEO_STUDY_READY) add(col, button(context.getString(R.string.library_video), R.drawable.ic_book_open, size = 15, alignLeft = true) { go(actions::video) }, FILL, 44)
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true; addView(col) }
        add(outer, scroll, FILL, 0, 1f)
        val sync = button("", R.drawable.ic_refresh_cw, "outline", 13, alignLeft = true) {
            go { actions.sync() }
        }
        sync.ellipsize = TextUtils.TruncateAt.END
        syncButton = sync
        paintSync(cloud)
        add(outer, sync, FILL, 44, top = 8)
        outer
    }

    private var syncButton: android.widget.TextView? = null

    fun paintSync(badge: LibrarySyncBadge?) = with(ui) {
        cloud = badge
        val sync = syncButton ?: return@with
        val label = badge?.label
        val text = label ?: context.getString(R.string.sync_connect)
        val dot = badge?.color ?: Palette.quiet
        if (sync.text == text && sync.tag == dot) return@with
        sync.tag = dot
        sync.text = text
        sync.setCompoundDrawablesRelative(sync.compoundDrawablesRelative[0], null,
            shape(dot, 5).apply { setBounds(0, 0, dp(10), dp(10)) }, null)
        sync.contentDescription = (label ?: context.getString(R.string.ui_sync_disconnected)) + if (label == null) context.getString(R.string.ui_tap_to_connect) else context.getString(R.string.ui_tap_to_sync_now)
    }

    private fun showRail(shown: Boolean) {
        if (disposed || railShown == shown) return
        railShown = shown
        prefs.edit().putBoolean("rail-shown", shown).apply()
        val rail = railBox
        if (rail == null) { paintBar(); return }
        railMotion?.cancel()
        val full = ui.dp(RAIL_WIDTH)
        val params = rail.layoutParams
        val from = if (rail.visibility != View.VISIBLE) 0 else if (params.width >= 0) params.width else full
        rail.visibility = View.VISIBLE
        railLine?.visibility = View.VISIBLE
        railMotion = android.animation.ValueAnimator.ofInt(from, if (shown) full else 0).apply {
            duration = Motion.ms(200)
            interpolator = Motion.settle
            addUpdateListener { params.width = it.animatedValue as Int; rail.layoutParams = params }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled || disposed) return
                    if (!shown) { rail.visibility = View.GONE; railLine?.visibility = View.GONE }
                    params.width = full; rail.layoutParams = params
                }
            })
            start()
        }
        paintBar()
    }

    private fun openDrawer() {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar)
        val panel = rail { dialog.dismiss() }
        panel.background = GradientDrawable().apply {
            setColor(Palette.rail)
            val r = ui.dp(24).toFloat()
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        dialog.setContentView(panel)
        dialog.show()
        dialog.window?.apply {
            setGravity(Gravity.START)
            setLayout(ui.dp(300), ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(0))
        }
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 6
        override fun getItemViewType(position: Int) = rows[position].type
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = when (val row = rows[position]) {
            Row.Title -> titleRow()
            is Row.Head -> ((convertView as? TextView) ?: ui.text("", 17, Palette.ink, true).apply {
                ui.pad(this, 2, 22, 2, 12); gravity = Gravity.BOTTOM
                layoutParams = AbsListView.LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT)
            }).apply { text = row.text }
            is Row.Folders -> ((convertView as? FolderRow) ?: FolderRow()).apply { bind(row.names) }
            is Row.Notes -> ((convertView as? NotesRow) ?: NotesRow()).apply { bind(row.notes) }
            is Row.Item -> ((convertView as? ItemRow) ?: ItemRow()).apply { bind(row.note) }
            Row.Empty -> ui.text(when {
                query.isNotBlank() -> context.getString(R.string.library_empty_search)
                trash -> context.getString(R.string.ui_trash_is_empty)
                selected == FAVORITES -> context.getString(R.string.ui_no_favorite_notes_ntouch_and_hold_a_note_then_tap_favorites)
                inFolders && here.isNotEmpty() -> context.getString(R.string.ui_this_folder_is_empty_ntap_the_button_at_the_bottom_right_to_add_a)
                else -> context.getString(R.string.ui_no_notes_yet_nuse_the_button_at_the_bottom_right_to_create_a_note)
            }, 15, Palette.muted).apply {
                gravity = Gravity.CENTER; ui.pad(this, 12, 56, 12, 24)
                layoutParams = AbsListView.LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun titleRow(): View = with(ui) {
        val col = stack().apply {
            gravity = if (wide) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
            if (wide) pad(this, 2, 2, 2, 8) else pad(this, 8, 0, 8, 12)
            layoutParams = AbsListView.LayoutParams(FILL, dp(if (wide) 92 else 196))
        }
        add(col, text(titleText(), if (wide) 30 else 32, bold = true).apply {
            isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
            gravity = if (wide) Gravity.START else Gravity.CENTER
        }, FILL, WRAP)
        add(col, text(subtitle(), 14, Palette.muted).apply { gravity = if (wide) Gravity.START else Gravity.CENTER }, FILL, WRAP, top = 8)
        col
    }

    private val locale = context.resources.configuration.locales[0]
    private val clock = android.text.format.DateFormat.getTimeFormat(context)
    private val dayFormat = SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd"), locale)
    private val yearFormat = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, locale)

    private fun timeLabel(time: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = time }
        return when {
            now.get(Calendar.YEAR) != then.get(Calendar.YEAR) -> yearFormat.format(Date(time))
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR) -> clock.format(Date(time))
            else -> dayFormat.format(Date(time))
        }
    }

    private fun detailOf(note: Notebook): String = if (recovery) timeLabel(note.modified) else trashTimes[note.id]?.takeIf { it > 1L }?.let { context.getString(R.string.library_trashed_date, dayFormat.format(Date(it))) } ?: timeLabel(note.modified)

    private fun click(note: Notebook) { if (selecting) toggle(note) else if (trash) startSelection(note) else actions.open(note) }
    private fun longClick(note: Notebook) { if (selecting) toggle(note) else startSelection(note) }

    private fun loadThumb(image: ImageView, note: Notebook, w: Int, h: Int) {
        val key = "${note.id}:${NotebookChanges.coverVersion(context.filesDir, note.id)}:${actions.away(note)}:${w}x$h" + if (kr.penlens.render.NoteColors.screen) ":dark" else ""
        if (image.tag == key && image.drawable != null) return
        image.tag = key
        thumbs.get(key)?.let { image.setImageBitmap(it); return }
        image.setImageDrawable(null)
        waiting[key]?.let { it.add(image); return }
        waiting[key] = mutableSetOf(image)
        thumbnail(note, w, h) { bitmap ->
            val views = waiting.remove(key)
            if (disposed || bitmap == null) return@thumbnail
            thumbs.put(key, bitmap)
            views?.forEach { if (it.tag == key) it.setImageBitmap(bitmap) }
        }
    }

    private inner class NotesRow : LinearLayout(context) {
        private val cells = ArrayList<NoteCell>()
        private var builtFor = ""

        init { layoutParams = AbsListView.LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT); ui.pad(this, 0, 0, 0, 20) }

        fun bind(notes: List<Notebook>) {
            val spec = "$columns:$cell:${view.name}"
            if (spec != builtFor) {
                builtFor = spec
                removeAllViews(); cells.clear()
                val gap = ui.dp(if (view == LibraryView.SMALL) 12 else 16)
                repeat(columns) { i ->
                    val c = NoteCell(view == LibraryView.SMALL)
                    cells.add(c)
                    addView(c, LayoutParams(cell, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = gap })
                }
            }
            cells.forEachIndexed { i, c ->
                if (i < notes.size) { c.visibility = View.VISIBLE; c.bind(notes[i]) } else c.visibility = View.INVISIBLE
            }
        }
    }

    private inner class NoteCell(small: Boolean) : LinearLayout(context) {
        private val frame = FrameLayout(context)
        private val image = CoverImage(context)
        private val star = ui.iconMark(R.drawable.ic_star, 0xFFE8A93A.toInt()).apply { ui.pad(this, 0, 0) }
        private val badge = ui.text(context.getString(R.string.library_import_pdf), 10, android.graphics.Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = ui.shape(0xCC202431.toInt(), 6); ui.pad(this, 6, 0)
        }
        private val cloud = ui.iconMark(R.drawable.ic_cloud_download, android.graphics.Color.WHITE).apply {
            background = ui.shape(0xCC202431.toInt(), 6); ui.pad(this, 4, 1)
        }
        private val check = CheckMark(context)
        private val title = ui.text("", if (small) 13 else 14, Palette.ink, true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(0f, 1.1f)
        }
        private val detail = ui.text("", 12, Palette.muted).apply { isSingleLine = true; gravity = Gravity.CENTER_HORIZONTAL }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            frame.background = ui.shape(Palette.paper, 14, Palette.border)
            frame.outlineProvider = ViewOutlineProvider.BACKGROUND
            frame.clipToOutline = true
            frame.addView(image, FrameLayout.LayoutParams(FILL, FILL))
            frame.addView(star, FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.TOP or Gravity.END).apply { setMargins(0, ui.dp(8), ui.dp(8), 0) })
            frame.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(18), Gravity.BOTTOM or Gravity.START).apply {
                setMargins(ui.dp(8), 0, 0, ui.dp(8)) })
            frame.addView(cloud, FrameLayout.LayoutParams(ui.dp(26), ui.dp(18), Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, ui.dp(8), ui.dp(8)) })
            frame.addView(check, FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.TOP or Gravity.START).apply { setMargins(ui.dp(8), ui.dp(8), 0, 0) })
            addView(frame, LayoutParams(FILL, cell))
            addView(title, LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(10) })
            addView(detail, LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x14)), null, ui.shape(Palette.paper, 16))
        }

        fun bind(note: Notebook) {
            title.text = note.name
            detail.text = detailOf(note)
            val favorite = note.id in favorites
            star.visibility = if (favorite && !selecting) View.VISIBLE else View.GONE
            badge.visibility = if (note.kind == Kind.PDF) View.VISIBLE else View.GONE
            val away = actions.away(note)
            cloud.visibility = if (away) View.VISIBLE else View.GONE
            val on = note.id in chosen
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            check.on = on
            frame.foreground = if (on) ui.shape(0, 14, null).apply { setStroke(ui.dp(3), Palette.accent) } else null
            contentDescription = buildString {
                append(note.name).append(", ").append(detail.text)
                if (note.kind == Kind.PDF) append(", PDF")
                if (away) append(context.getString(R.string.ui_only_in_drive))
                if (favorite) append(context.getString(R.string.ui_favorite))
                if (selecting) append(if (on) context.getString(R.string.ui_selected) else context.getString(R.string.ui_not_selected))
            }
            setOnClickListener { click(note) }
            setOnLongClickListener { longClick(note); true }
            loadThumb(image, note, cell, cell)
        }
    }

    private inner class ItemRow : LinearLayout(context) {
        private val frame = FrameLayout(context)
        private val image = CoverImage(context)
        private val kind = ui.iconMark(R.drawable.ic_notebook_text, Palette.muted).apply { ui.pad(this, 0, 0) }
        private val check = CheckMark(context)
        private val title = ui.text("", 16, Palette.ink, true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
        private val detail = ui.text("", 13, Palette.muted).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
        private val star = ui.iconMark(R.drawable.ic_star, 0xFFE8A93A.toInt()).apply { ui.pad(this, 0, 0) }
        private val cloud = ui.iconMark(R.drawable.ic_cloud_download, Palette.muted).apply { ui.pad(this, 0, 0) }
        private var simple = false

        init {
            gravity = Gravity.CENTER_VERTICAL
            frame.background = ui.shape(Palette.paper, 10, Palette.border)
            frame.outlineProvider = ViewOutlineProvider.BACKGROUND
            frame.clipToOutline = true
            frame.addView(image, FrameLayout.LayoutParams(FILL, FILL))
            addView(check, LayoutParams(ui.dp(26), ui.dp(26)).apply { rightMargin = ui.dp(12) })
            addView(frame, LayoutParams(ui.dp(64), ui.dp(64)))
            addView(kind, LayoutParams(ui.dp(22), ui.dp(22)).apply { leftMargin = ui.dp(4) })
            val texts = LinearLayout(context).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL
                addView(title, LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(detail, LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
            }
            addView(texts, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ui.dp(16) })
            addView(cloud, LayoutParams(ui.dp(20), ui.dp(20)).apply { leftMargin = ui.dp(8) })
            addView(star, LayoutParams(ui.dp(18), ui.dp(18)).apply { leftMargin = ui.dp(8); rightMargin = ui.dp(8) })
            background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x14)), null, ui.shape(Palette.paper, 12))
            ui.pad(this, 8, 0, 8, 0)
        }

        fun bind(note: Notebook) {
            val nextSimple = view == LibraryView.SIMPLE
            if (nextSimple != simple || layoutParams == null) {
                simple = nextSimple
                layoutParams = AbsListView.LayoutParams(FILL, ui.dp(if (simple) 60 else 84))
            }
            frame.visibility = if (simple) View.GONE else View.VISIBLE
            kind.visibility = if (simple) View.VISIBLE else View.GONE
            kind.setImageResource(if (note.kind == Kind.PDF) R.drawable.ic_file_text else R.drawable.ic_notebook_text)
            title.text = note.name
            detail.text = if (simple) detailOf(note) else buildString {
                append(if (note.kind == Kind.PDF) context.getString(R.string.library_import_pdf) else context.getString(R.string.chat_export_note)).append(", ").append(context.resources.getQuantityString(R.plurals.page_count, actions.pageCount(note), actions.pageCount(note))).append(", ")
                append(detailOf(note))
                if (note.folder.isNotBlank() && !(inFolders && query.isBlank())) append(", ").append(FolderPath.label(note.folder))
            }
            val favorite = note.id in favorites
            star.visibility = if (favorite) View.VISIBLE else View.INVISIBLE
            val away = actions.away(note)
            cloud.visibility = if (away) View.VISIBLE else View.GONE
            val on = note.id in chosen
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            check.on = on
            setBackgroundColor(0)
            background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x14)), if (on) ui.shape(Palette.active, 12) else null, ui.shape(Palette.paper, 12))
            contentDescription = "${note.name}, ${detail.text}" + (if (away) context.getString(R.string.ui_only_in_drive) else "") +
                (if (favorite) context.getString(R.string.ui_favorite) else "") + (if (selecting) (if (on) context.getString(R.string.ui_selected) else context.getString(R.string.ui_not_selected)) else "")
            setOnClickListener { click(note) }
            setOnLongClickListener { longClick(note); true }
            if (!simple) loadThumb(image, note, ui.dp(64), ui.dp(64))
        }
    }

    private inner class FolderRow : LinearLayout(context) {
        private val tiles = ArrayList<FolderTile>()
        private var builtFor = ""

        init { layoutParams = AbsListView.LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT); ui.pad(this, 0, 0, 0, 12) }

        fun bind(names: List<String>) {
            val spec = "$folderColumns:$folderCell"
            if (spec != builtFor) {
                builtFor = spec
                removeAllViews(); tiles.clear()
                repeat(folderColumns) { i ->
                    val t = FolderTile()
                    tiles.add(t)
                    addView(t, LayoutParams(folderCell, folderCell).apply { if (i > 0) leftMargin = ui.dp(12) })
                }
            }
            tiles.forEachIndexed { i, t ->
                if (i < names.size) { t.visibility = View.VISIBLE; t.bind(names[i]) } else t.visibility = View.INVISIBLE
            }
        }
    }

    private inner class FolderTile : FrameLayout(context) {
        private val art = FolderArt(context)
        private val count = ui.text("", 12)
        private val name = ui.text("", 15, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.BOTTOM }
        private val cloud = ui.iconMark(R.drawable.ic_cloud, 0).apply { ui.pad(this, 0, 0) }

        init {
            addView(art, LayoutParams(FILL, FILL))
            addView(cloud, LayoutParams(ui.dp(16), ui.dp(16), Gravity.TOP or Gravity.END))
            addView(count, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            addView(name, LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(ui.dp(12), 0, ui.dp(10), ui.dp(12)) })
            foreground = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x22)), null, ui.shape(Palette.paper, 16))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            (count.layoutParams as LayoutParams).setMargins(ui.dp(12), (h * .30f).toInt() + ui.dp(8), 0, 0)
            (cloud.layoutParams as LayoutParams).setMargins(0, (h * .30f).toInt() + ui.dp(9), ui.dp(12), 0)
            count.requestLayout(); cloud.requestLayout()
        }

        fun bind(folder: String) {
            val color = folderColor(context, folder)
            art.color = color; art.invalidate()
            val l = Color.luminance(color)
            val dark = 0xFF202431.toInt()
            val ink = if ((l + .05f) / (Color.luminance(dark) + .05f) >= 1.05f / (l + .05f)) dark else 0xFFFFFFFF.toInt()
            count.setTextColor(ink); name.setTextColor(ink)
            cloud.imageTintList = ColorStateList.valueOf(ink)
            val marked = folder in actions.driveMarks()?.folders.orEmpty()
            cloud.visibility = if (marked) View.VISIBLE else View.GONE
            name.textSize = if (folderCell < ui.dp(100)) 13f else 15f
            val n = folderCounts[folder] ?: 0
            count.text = "$n"
            name.text = FolderPath.name(folder)
            contentDescription = context.getString(R.string.library_folder_desc, FolderPath.name(folder), noteCount(n)) +
                if (marked) ", " + context.getString(R.string.drive_only_mode) else ""
            setOnClickListener { if (!selecting) actions.navigate(folder) }
            setOnLongClickListener { folderMenu(this, folder); true }
        }
    }
}

@SuppressLint("AppCompatCustomView")
private class CoverImage(context: Context) : ImageView(context) {
    private val fit = Matrix()

    init { scaleType = ScaleType.MATRIX; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun setFrame(l: Int, t: Int, r: Int, b: Int): Boolean = super.setFrame(l, t, r, b).also { cover() }
    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); cover() }

    private fun cover() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val s = maxOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        fit.setScale(s, s)
        imageMatrix = fit
    }
}

private class CheckMark(context: Context) : View(context) {
    var on = false
        set(value) { if (field != value) { field = value; invalidate() } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f
        val r = minOf(width, height) / 2f - d
        paint.style = Paint.Style.FILL; paint.color = if (on) Palette.accent else 0xF2FFFFFF.toInt()
        canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.6f * d
        paint.color = if (on) Palette.accent else 0xFF8C93A1.toInt()
        canvas.drawCircle(cx, cy, r, paint)
        if (!on) return
        paint.color = Palette.paper; paint.strokeWidth = 2.2f * d
        paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
        path.reset()
        path.moveTo(cx - r * .45f, cy + r * .02f)
        path.lineTo(cx - r * .1f, cy + r * .36f)
        path.lineTo(cx + r * .48f, cy - r * .32f)
        canvas.drawPath(path, paint)
    }
}

private class FolderArt(context: Context) : View(context) {
    var color = LibraryScreen.FOLDER_COLORS[0]
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    private fun shade(c: Int, f: Float) = Color.rgb((Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) * .12f
        paint.style = Paint.Style.FILL
        paint.color = shade(color, .82f)
        box.set(0f, h * .06f, w * .48f, h * .4f); canvas.drawRoundRect(box, r * .7f, r * .7f, paint)
        box.set(0f, h * .13f, w, h); canvas.drawRoundRect(box, r, r, paint)
        paint.color = 0xFFE9ECF1.toInt()
        box.set(w * .16f, h * .17f, w * .78f, h * .7f); canvas.drawRoundRect(box, r * .5f, r * .5f, paint)
        paint.color = 0xFFFFFFFF.toInt()
        box.set(w * .24f, h * .11f, w * .88f, h * .7f); canvas.drawRoundRect(box, r * .5f, r * .5f, paint)
        paint.color = color
        box.set(0f, h * .30f, w, h); canvas.drawRoundRect(box, r, r, paint)
    }
}
