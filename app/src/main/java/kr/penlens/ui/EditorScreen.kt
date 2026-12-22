package kr.penlens.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.Chronometer
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kr.penlens.R
import kr.penlens.assist.AssistRequest
import kr.penlens.assist.AssistScope
import kr.penlens.assist.LecturePlace
import kr.penlens.assist.NoteAssistDialog
import kr.penlens.assist.RecordingTimeline
import kr.penlens.assist.TranslationLook
import kr.penlens.render.TranslationOverlay
import kr.penlens.domain.*
import kr.penlens.input.InkSettings
import kr.penlens.ocr.InkSelection
import kr.penlens.ocr.KoreanInk
import kr.penlens.ocr.OcrResult
import kr.penlens.ocr.OcrResult.Block
import kr.penlens.ocr.OfflineOcr
import kr.penlens.render.PaperTemplate
import kr.penlens.render.PaperView
import kr.penlens.render.PdfPages
import kr.penlens.render.StrokeRenderer
import kr.penlens.storage.ClipboardSelection
import kr.penlens.storage.SelectionClipboard
import kr.penlens.storage.PageImages
import kr.penlens.storage.TypedBlocks
import kr.penlens.storage.NotebookChanges
import java.io.IOException
import java.util.UUID
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kr.penlens.error.ErrorCode
import kr.penlens.error.CodedIOException
import kr.penlens.error.CodedIllegalStateException

internal class EditorScreen(
    private val ui: Ui, val editor: Editor,
    private val pdf: PdfPages,
    private val aspectOf: (Int) -> Float,
    private val thumbnail: (Int, Int, (Bitmap?) -> Unit) -> Unit,
    private val redraw: () -> Unit,
    private val goBack: () -> Unit, private val record: () -> Unit, private val attach: () -> Unit,
    private val recordingSince: () -> Long?,
    private val media: () -> Unit,
    private val openSettings: () -> Unit,
    private val hasProvider: (Provider) -> Boolean,
    private val providerSetting: (Provider) -> String?,
    private val exportPdf: () -> Unit,
    private val newConversation: () -> Unit,
    private val chatOwner: () -> String,
    private val openChatOrigin: (String, kr.penlens.context.Turn) -> Unit,
    private val currentConversation: () -> kr.penlens.context.ConversationSpace,
    private val dockConversation: ((String?) -> Unit) -> Unit,
    private val dockSubmit: (NoteChatPanel.Request, (Result<List<String>>) -> Unit) -> Unit,
    private val browseNoteArtifacts: () -> Unit,
    private val canSearch: (Provider) -> Boolean,
    private val rememberAnswer: (String) -> Unit,
    private val ocr: OfflineOcr,
    private val markRecording: (Int, Point?) -> Unit,
    private val textOnPage: (Int) -> Result<List<TypedBlock>>,
    private val inkOnPage: (Int) -> List<Stroke>,
    private val displayOrder: (Notebook) -> List<Int>,
    private val pageEdit: (PageOperation, Int, (Result<Notebook>) -> Unit) -> Unit,
    private val saveText: (Int, Region, String, RichText, TextRole, (Result<TypedBlock>) -> Unit) -> Unit,
    private val updateText: (TypedBlock, Region, String, RichText, (Result<TypedBlock>) -> Unit) -> Unit,
    private val removeText: (TypedBlock, (Result<Unit>) -> Unit) -> Unit,
    private val currentTemplate: () -> PaperTemplate,
    private val setTemplate: (PaperTemplate, (Result<Unit>) -> Unit) -> Unit,
    private val paperSize: () -> PaperSize,
    private val setPaperSize: (PaperSize, (Result<Unit>) -> Unit) -> Unit,
    private val rename: (String) -> Unit,
    private val otherPageSnapshot: (Int, (Result<Bitmap>) -> Unit) -> Unit,
    private val assist: (Provider, AssistRequest, (Result<String>) -> Unit) -> Unit,
    private val translateOverlay: (Provider, String, String?, List<Block>, (Result<List<Pair<Region, String>>>) -> Unit) -> Unit,
    private val pageImages: kr.penlens.storage.PageImages,
    private val pickImage: (ImagePick) -> Unit,
    private val hidePage: (Int, Int?, (Result<Notebook>) -> Unit) -> Unit,
    private val pickArtifact: ((Bitmap) -> Unit) -> Unit,
    private val print: () -> Unit,
    private val share: () -> Unit,
    private val models: NoteChatPanel.ModelChoice? = null,
    private val lecture: LectureButton? = null,
    private val dictation: LiveListening? = null,
    private val microphone: (() -> Unit) -> Unit = { it() },
    private val deviceTranslator: (() -> kr.penlens.assist.DeviceTranslateEngine?)? = null,
    private val recordingClock: () -> Long = { 0L },
    private val replayTap: (Long) -> Unit = {},
    private val moveText: ((TypedBlock, Int, Region, (Result<TypedBlock>) -> Unit) -> Unit)? = null,
    private val aiReader: ((Bitmap, (Result<String>) -> Unit) -> Boolean)? = null,
    private val chatThreads: NoteChatPanel.Threads? = null,
    private val chatTools: NoteChatPanel.Tools? = null,
    private val tutor: TutorHost? = null,
    private val noteColors: Pair<() -> Boolean, (Boolean) -> Unit>? = null,
    private val wordMeaning: ((Provider, String, (Result<kr.penlens.assist.WordLookup.Lookup>) -> Unit) -> Unit)? = null,
) {
    private val context get() = ui.context
    private val notebook get() = editor.notebook
    private val inkInput by lazy { InkSettings(context) }
    private val wholePage = Region(0f, 0f, 1f, 1f)
    private var template = PaperTemplate.DEFAULT
    private var paperColor = kr.penlens.storage.NotePaper.WHITE
    private var slotOrder = listOf<Int>()
    private lateinit var paper: PaperView

    private val toolButtons = mutableMapOf<Tool, ImageButton>()
    private var undoButton: ImageButton? = null
    private var redoButton: ImageButton? = null
    private var favorites: LinearLayout? = null
    private var toolsBox: View? = null
    private var readButton: ImageButton? = null
    private var selectionBar: LinearLayout? = null
    private var rangeTray: View? = null
    private var ask: View? = null
    private var askOwn: View? = null
    private var ocrButton: View? = null
    private var rangeHint: View? = null
    private var inkButton: View? = null
    private var rail: ListView? = null
    private var railTapped = 0L
    private var popup: PopupWindow? = null

    private var readMode = false
    private var railOpen = true
    private var pageEditBusy = false
    private var visibleSlot = -1

    private val thumbs = object : LruCache<Int, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val thumbLoading = mutableMapOf<Pair<Int, Int>, Any>()
    private val thumbViews = java.util.WeakHashMap<ImageView, Int>()
    private val editedThumbs = mutableSetOf<Int>()
    private val thumbAdapters = mutableListOf<BaseAdapter>()
    private var drawnDark = kr.penlens.render.NoteColors.screen

    private var chatOpen = false
    private var flipChatSide: (() -> Unit)? = null
    private val chatPanelLazy = lazy {
        NoteChatPanel(ui, hasProvider, canSearch, currentConversation,
            { context.getString(R.string.page_number, displayNumber(if (visibleSlot >= 0) visibleSlot else notebook.page)) }, { editor.region != null },
            ::capture, dockSubmit,
            onClose = ::closeChat, settings = openSettings, manageConversation = dockConversation,
            ownerScope = chatOwner, sourcePage = ::slotInView, openOrigin = openChatOrigin, newConversation = newConversation, flipSide = { flipChatSide?.invoke() },
            describe = ::describeNote, models = models, notePdf = true,
            place = { showLecturePlace(it.number, it.phrase) }, memo = ::missedMemo, tools = ::aiMenu,
            pin = ::answerMemo, remember = rememberAnswer, threads = chatThreads, title = { notebook.title }, ai = chatTools)
    }
    private val chatPanel by chatPanelLazy
    private var toolBeforeRange = Tool.PEN

    fun reloadConversation() { if (chatOpen && !isDisposed) chatPanel.reload() }

    private fun closeChat() {
        chatOpen = false
        chatPanel.hidden()
        if (editor.tool == Tool.SELECT) setTool(toolBeforeRange.takeIf { it != Tool.SELECT } ?: Tool.PEN)
        redraw()
    }
    private val providerChoices = listOf(Provider.OPENAI, Provider.CLAUDE, Provider.CHATGPT, Provider.GEMINI, Provider.COMPATIBLE)
    private var cancelOcr: (() -> Unit)? = null
    private var isDisposed = false
    private var ocrBusy = false
    private var inkBusy = false
    private val translated = HashMap<Int, List<TranslationOverlay.Item>>()
    private val pageImageReady = HashSet<Int>()
    private var translateMode = false
    private val googleTranslated = HashSet<Int>()
    private var deviceRequest: kr.penlens.assist.DeviceTranslateEngine.Request? = null
    private val deviceTranslate by lazy { deviceTranslator?.invoke() }
    private var translateCredit: ImageView? = null
    private var translating = -1
    @Volatile private var translationTicket = 0
    private var translateButton: ImageButton? = null
    private var aiButton: ImageButton? = null
    private var fullScreen = false
    private val translatePrefs = context.getSharedPreferences("penlens-translate", android.content.Context.MODE_PRIVATE)
    private var overlayBusy = false
    private var typing = false
    private var currentAnchor: RecordingTimeline.Anchor? = null
    private var searching = false
    private var headerBox: FrameLayout? = null
    private var inkIndex: kr.penlens.ocr.InkSearchIndex? = null
    private val search by lazy {
        NoteSearch(ui, { paper }, pdf, { inkIndex ?: kr.penlens.ocr.InkSearchIndex(context.cacheDir).also { inkIndex = it } },
            { notebook }, { slotOrder }, aspectOf,
            text = { slot -> textOnPage(slot).getOrDefault(emptyList()) },
            ink = { slot -> if (slot == notebook.page) editor.strokes else inkOnPage(slot) },
            io = io, notice = { m, a, run -> notice(m, a, true, run) }, toast = ::toast, close = { showSearch(false) })
    }

    init {
        template = runCatching(currentTemplate).getOrDefault(PaperTemplate.DEFAULT)
        paperColor = readPaperColor()
        railOpen = ui.wide && context.getSharedPreferences("penlens-note-view", android.content.Context.MODE_PRIVATE).getBoolean("rail", false)
        val pen = inkInput.last(Tool.PEN)
        editor.tool = Tool.PEN
        editor.color = pen.color; editor.thickness = pen.thickness; editor.brush = pen.brush; editor.opacity = pen.opacity
        editor.gradient = pen.gradient
    }

    internal fun displayNumber(slot: Int) = (slotOrder.indexOf(slot).takeIf { it >= 0 } ?: slot) + 1

    private val source = object : PaperView.Source {
        override fun order() = slotOrder
        override fun aspect(slot: Int) = aspectOf(slot)
        override fun isPdf() = notebook.kind == Kind.PDF
        override fun pdf(slot: Int, width: Int, ready: (Bitmap?) -> Unit): Bitmap? =
            pdf.cached(notebook.id, slot, width) ?: run { pdf.request(notebook.id, slot, width, ready); null }
        override fun pdfCached(slot: Int, width: Int) = pdf.cached(notebook.id, slot, width)
        override fun pdfRegion(slot: Int, pageWidth: Int, clip: android.graphics.Rect, ready: (Bitmap?) -> Unit) =
            pdf.region(notebook.id, slot, pageWidth, clip, ready)
        override fun pdf(slot: Int, width: Int, dark: Boolean, ready: (Bitmap?) -> Unit): Bitmap? =
            pdf.cached(notebook.id, slot, width, dark) ?: run { pdf.request(notebook.id, slot, width, dark, ready); null }
        override fun pdfCached(slot: Int, width: Int, dark: Boolean) = pdf.cached(notebook.id, slot, width, dark)
        override fun pdfRegion(slot: Int, pageWidth: Int, clip: android.graphics.Rect, dark: Boolean, ready: (Bitmap?) -> Unit) =
            pdf.region(notebook.id, slot, pageWidth, clip, dark, ready)
        override fun storedInk(slot: Int) = inkOnPage(slot)
        override fun text(slot: Int) = textOnPage(slot).getOrDefault(emptyList())
        override fun template() = template
        override fun background() = paperColor
        override fun darkPaper() = kr.penlens.render.NoteColors.screen
        override fun editable() = !readMode
        override fun typing(): Boolean = textEditor.typingOpen || noteFrame?.findFocus() is EditText
        override fun visiblePage(slot: Int) {
            val moved = slot != visibleSlot
            visibleSlot = slot; updateBookmark()
            if (!moved) return
            followRail(slot)
            if (chatOpen) chatPanel.pageChanged()
            if (translationOpen) paintTranslationCard()
            if (tutorLazy.isInitialized()) tutorLayer.pagesInView(paper.visibleSlots())
        }
        override fun pageFocused(slot: Int) = focused(slot)
        override fun zoomChanged(zoom: Float) = flashZoom(zoom)
        override fun inkCommitted(slot: Int, at: Point) {
            markRecording(slot, at)
            pageEdited(slot)
            if (textEditor.active && !textEditor.typingOpen) textEditor.commit()
        }
        override fun recordingClock() = this@EditorScreen.recordingClock()
        override fun replayTap(at: Long) = this@EditorScreen.replayTap(at)
        override fun rangeChanged() = updateRangeTray()
        override fun inkEdited(slot: Int) = pageEdited(slot)
        override fun selectionChanged() = placeSelectionBar()
        override fun textTap(slot: Int, at: Point) = textAt(slot, at)
        override fun boxTap(slot: Int, at: Point) = holdBox(slot, at)
        override fun bookmarked(slot: Int) = slot in bookmarks()
        override fun textBoxesChanged(slot: Int, changed: List<TypedBlock>, removed: List<TypedBlock>) = saveBoxes(slot, changed, removed)
        override fun addPage() = appendPage()
        override fun undoGesture() = undo()
        override fun redoGesture() = redo()
        override fun penCycle() = stylusButtonClick()
        override fun images(slot: Int) = runCatching { pageImages.page(notebook.id, slot) }.getOrDefault(emptyList())
        override fun imageBitmap(image: PageImage, maxWidth: Int): Bitmap? {
            val key = "${image.id}@${(maxWidth + 255) / 256}"
            imageCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
            return pageImages.decode(notebook.id, image, maxWidth)?.also { imageCache.put(key, it) }
        }
        override fun imagesChanged(slot: Int, after: List<PageImage>, removed: List<PageImage>) = savePictures(slot, after, removed)
        override fun longPress(slot: Int, at: Point, x: Float, y: Float) = holdMenu(slot, at, x, y)
        override fun longPressMove(x: Float, y: Float) { if (pdfPickLazy.isInitialized()) pdfPick.holdMove(x, y) }
        override fun longPressEnd() { if (pdfPickLazy.isInitialized()) pdfPick.holdEnd() }
        override fun inkMovedAcross(from: Int, to: Int, picturesStayed: Boolean) {
            pageEdited(from); pageEdited(to)
            if (picturesStayed) toast(context.getString(R.string.ui_pictures_stayed_on_their_original_page))
        }
        override fun objectsMovedAcross(from: Int, to: Int, images: List<Pair<PageImage, PageImage>>,
                                        boxes: List<Pair<TypedBlock, TypedBlock>>) = carryObjects(from, to, images, boxes)
        override fun noteTabs(slot: Int) = if (notesLayerLazy.isInitialized()) notesLayer.tabCenters(slot) else emptyList()
        override fun notesCarried(moves: List<Triple<String, Int, Float>>) =
            if (notesLayerLazy.isInitialized()) notesLayer.relocate(moves) else null
        override fun notesPicked(ids: Set<String>) { if (notesLayerLazy.isInitialized()) notesLayer.mark(ids) }
        override fun penDown() = letGoOfTyping()
    }

    private val imageCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "penlens-editor-io").apply { isDaemon = true } }
    private val webTranslate = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "penlens-web-translate").apply { isDaemon = true } }

    fun insertImage(from: android.graphics.ImageDecoder.Source, cleanup: () -> Unit = {}) = place(cleanup) {
        android.graphics.ImageDecoder.decodeBitmap(from) { decoder, info, _ ->
            val w = info.size.width; val h = info.size.height
            val scale = kotlin.math.min(1f, 2400f / kotlin.math.max(w, h).coerceAtLeast(1))
            if (scale < 1f) decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    private fun place(cleanup: () -> Unit, produce: () -> Bitmap) {
        if (isDisposed || !::paper.isInitialized) { cleanup(); return }
        if (readMode) toggleRead()
        val slot = notebook.page
        val center = paper.visibleCenter()
        val aspect = aspectOf(slot)
        val id = notebook.id
        io.execute {
            val result = runCatching {
                val bitmap = produce()
                var w = .5f
                var h = w * bitmap.height / bitmap.width.coerceAtLeast(1) * aspect
                if (h > .5f) { val k = .5f / h; w *= k; h *= k }
                val left = (center.x - w / 2).coerceIn(.02f, (.98f - w).coerceAtLeast(.02f))
                val top = (center.y - h / 2).coerceIn(.02f, (.98f - h).coerceAtLeast(.02f))
                pageImages.add(id, slot, Region(left, top, left + w, top + h), bitmap).also { bitmap.recycle() }
            }
            cleanup()
            paper.post {
                if (isDisposed) return@post
                result.onSuccess { image ->
                    if (editor.tool != Tool.LASSO) setTool(Tool.LASSO)
                    paper.imagesChanged(slot, select = image.id)
                    pageEdited(slot)
                    toast(context.getString(R.string.ui_picture_added_drag_to_move_it_or_drag_the_lower_right_handle_to_r))
                }.onFailure { toast(it.shownKnown(context) ?: context.getString(R.string.ui_could_not_read_this_picture)) }
            }
        }
    }

    private fun savePictures(slot: Int, after: List<PageImage>, removed: List<PageImage>) {
        val id = notebook.id
        io.execute {
            val kept = removed.mapNotNull { img -> runCatching { img to pageImages.file(id, img).readBytes() }.getOrNull() }
            removed.forEach { runCatching { pageImages.remove(id, it) } }
            val failed = after.count { runCatching { pageImages.update(id, it) }.isFailure }
            paper.post {
                if (isDisposed) return@post
                pageEdited(slot)
                if (failed > 0) toast(context.getString(R.string.ui_could_not_save_the_picture_position))
                if (kept.isNotEmpty()) notice(context.getString(R.string.label_pictures_deleted, kept.size), context.getString(R.string.ui_undo)) {
                    io.execute {
                        kept.forEach { (img, bytes) -> runCatching { pageImages.restore(id, img, bytes) } }
                        paper.post { if (!isDisposed) { paper.imagesChanged(slot); pageEdited(slot) } }
                    }
                }
            }
        }
    }

    private fun carryObjects(from: Int, to: Int, images: List<Pair<PageImage, PageImage>>,
                             boxes: List<Pair<TypedBlock, TypedBlock>>): (Boolean) -> Unit {
        val id = notebook.id
        fun carry(back: Boolean) {
            val source = if (back) to else from
            val target = if (back) from else to
            io.execute {
                var failed: Throwable? = null
                val here = runCatching { pageImages.page(id, source) }.getOrDefault(emptyList()).associateBy { it.id }
                for ((was, now) in images) {
                    val current = here[now.id] ?: continue
                    runCatching { pageImages.move(id, current, target, if (back) was.bounds else now.bounds) }.onFailure { failed = it }
                }
                paper.post {
                    if (isDisposed) return@post
                    moveBoxes(source, target, boxes.map { (was, now) -> now.id to if (back) was.bounds else now.bounds }) { error ->
                        if (isDisposed) return@moveBoxes
                        (failed ?: error)?.let { toast(it.shown(context) ?: context.getString(R.string.ed2_move_objects_failed)) }
                        paper.imagesChanged(source); paper.imagesChanged(target)
                        textOnPage(source).onSuccess { paper.putText(source, it) }
                        textOnPage(target).onSuccess { paper.putText(target, it) }
                        pageEdited(source); pageEdited(target)
                    }
                }
            }
        }
        carry(false)
        return { back -> carry(back) }
    }

    private fun letGoOfTyping() {
        if (textEditor.active) return
        val focused = paper.rootView?.findFocus() as? EditText ?: return
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }

    private fun carryHeldBox(block: TypedBlock, to: Int, bounds: Region) {
        val from = block.page
        val moved = block.copy(page = to, bounds = bounds)
        textOnPage(from).onSuccess { list -> paper.putText(from, list.filter { it.id != block.id }) }
        textOnPage(to).onSuccess { list -> paper.putText(to, list.filter { it.id != block.id } + moved) }
        editor.recordOther(carryObjects(from, to, emptyList(), listOf(block to moved)))
        pageEdited(from); pageEdited(to)
    }

    private fun moveBoxes(from: Int, to: Int, moves: List<Pair<String, Region>>, done: (Throwable?) -> Unit) {
        if (moves.isEmpty()) { done(null); return }
        val move = moveText ?: run { done(CodedIOException(ErrorCode.SYS_001, context.getString(R.string.ed2_text_box_cannot_move))); return }
        val stored = textOnPage(from).getOrElse { done(it); return }.associateBy { it.id }
        val found = moves.mapNotNull { (box, bounds) -> stored[box]?.let { it to bounds } }
        if (found.isEmpty()) { done(null); return }
        var left = found.size
        var failed: Throwable? = null
        found.forEach { (box, bounds) ->
            move(box, to, bounds) { result -> result.exceptionOrNull()?.let { failed = it }; if (--left == 0) done(failed) }
        }
    }

    private var noticeBar: LinearLayout? = null
    private val hideNotice = Runnable { noticeBar?.visibility = View.GONE }

    private fun notice(message: String, action: String, run: () -> Unit) = notice(message, action, false, run)

    private fun notice(message: String, action: String, sticky: Boolean, run: () -> Unit): Unit = with(ui) {
        val bar = noticeBar ?: return
        bar.removeAllViews()
        add(bar, text(message, 14, 0xFFFFFFFF.toInt()), WRAP, 40, right = 6)
        add(bar, button(action, size = 14) { bar.visibility = View.GONE; run() }.apply { setTextColor(0xFFB9C8FF.toInt()) }, WRAP, 40)
        bar.visibility = View.VISIBLE
        bar.removeCallbacks(hideNotice); if (!sticky) bar.postDelayed(hideNotice, 5000)
        Unit
    }

    private fun canvas(): PaperView {
        if (!::paper.isInitialized) {
            paper = PaperView(context, editor, Palette.accent, source).apply {
                lockedIds = locks()
                layoutMode = if (turnsSideways()) PaperView.Layout.SINGLE else PaperView.Layout.CONTINUOUS
                onViewport = { placeSelectionBar(); textEditor.place(); if (pdfPickLazy.isInitialized()) pdfPick.place()
                    if (notesLayerLazy.isInitialized()) notesLayer.place(); if (tutorLazy.isInitialized()) tutorLayer.place() }
            }
        }
        (paper.parent as? ViewGroup)?.removeView(paper)
        paper.translations = if (translateMode) translated[notebook.page].orEmpty() else emptyList()
        return paper
    }

    private fun focused(slot: Int) {
        if (isDisposed) return
        paper.translations = if (translateMode) translated[slot].orEmpty() else emptyList()
        paintTranslateCredit()
        if (translateMode) translateSlot(slot)
        markRecording(slot, null)
        refreshHints(slot)
        updateBookmark(); updateRangeTray(); refreshThumbs()
        if (chatOpen) chatPanel.pageChanged()
    }

    private fun pageEdited(slot: Int) {
        thumbs.remove(slot)
        thumbLoading.keys.removeAll { it.first == slot }
        editedThumbs += slot
        refreshUndo()
        thumbRefresh.let { r -> paper.removeCallbacks(r); paper.postDelayed(r, 700) }
    }

    private val thumbRefresh = Runnable {
        for ((view, width) in thumbViews.toMap()) {
            val slot = view.tag as Int
            if (slot in editedThumbs && view.isShown) requestThumb(slot, width, view)
        }
        editedThumbs.clear()
    }

    fun make(): View = with(ui) {
        if (drawnDark != kr.penlens.render.NoteColors.screen) {
            drawnDark = kr.penlens.render.NoteColors.screen
            if (::paper.isInitialized) paper.reload()
            clearThumbs()
        }
        barHolders.clear()
        slotOrder = displayOrder(notebook)
        thumbAdapters.clear()
        rail = null
        val root = stack().apply { setBackgroundColor(Palette.bg) }
        if (!fullScreen) {
            val box = FrameLayout(context)
            box.addView(if (searching) search.bar() else header(), FrameLayout.LayoutParams(FILL, FILL))
            headerBox = box
            add(root, box, FILL, 56)
            line(root)
        } else headerBox = null
        val dock = toolbarPrefs.dock
        var tools: View? = null
        if (dock == Dock.TOP || dock == Dock.BOTTOM) {
            val box = stack()
            if (dock == Dock.BOTTOM) line(box)
            add(box, dockedBar(false), FILL, 52)
            if (dock == Dock.TOP) line(box)
            tools = box
            if (dock == Dock.TOP) add(root, box, FILL, WRAP)
        }
        val body = if (besideChat) row().apply { gravity = Gravity.TOP } else stack()
        val left = row().apply { gravity = Gravity.TOP }
        if (wide && railOpen) {
            add(left, pageRail(), 128, FILL)
            add(left, View(context).apply { setBackgroundColor(Palette.border) }, 1, FILL)
        }
        val side = if (dock.upright) row().apply {
            if (dock == Dock.RIGHT) add(this, View(context).apply { setBackgroundColor(Palette.border) }, 1, FILL)
            add(this, dockedBar(true), 56, FILL)
            if (dock == Dock.LEFT) add(this, View(context).apply { setBackgroundColor(Palette.border) }, 1, FILL)
        } else null
        if (side != null) tools = side
        if (dock == Dock.LEFT && side != null) add(left, side, WRAP, FILL)
        val frame = WritingFrame(context).apply { setBackgroundColor(Palette.canvas) }
        noteFrame = frame
        frame.addView(canvas(), FrameLayout.LayoutParams(FILL, FILL))
        (textLayer.parent as? ViewGroup)?.removeView(textLayer)
        frame.addView(textLayer, FrameLayout.LayoutParams(FILL, FILL))
        if (textEditor.active) textLayer.post { if (!isDisposed) textEditor.refocus() }
        if (notebook.kind == Kind.PDF) {
            (pdfPick.parent as? ViewGroup)?.removeView(pdfPick)
            frame.addView(pdfPick, FrameLayout.LayoutParams(FILL, FILL))
        }
        (notesLayer.parent as? ViewGroup)?.removeView(notesLayer)
        frame.addView(notesLayer, FrameLayout.LayoutParams(FILL, FILL))
        notesLayer.place()
        currentAnchor?.takeIf { it.page == notebook.page }?.let { marker ->
            if (marker.x != null && marker.y != null) paper.followRecording(Point(marker.x, marker.y))
        }
        frame.addView(selectionBar(), FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
        frame.addView(rangeTray(), FrameLayout.LayoutParams(WRAP, dp(64), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(10); leftMargin = dp(4); rightMargin = dp(4)
        })
        toolBadge = row().apply {
            background = shape(Palette.glass(0xF7), 18, Palette.border)
            elevation = dp(4).toFloat(); pad(this, 12, 0, 14, 0); visibility = View.GONE
            gravity = Gravity.CENTER_VERTICAL
        }
        frame.addView(toolBadge, FrameLayout.LayoutParams(WRAP, dp(36), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14) })
        noticeBar = row().apply {
            background = shape(Palette.toastA(0xF0), 12); elevation = dp(6).toFloat(); pad(this, 16, 0, 6, 0)
            gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
        }
        frame.addView(noticeBar, FrameLayout.LayoutParams(WRAP, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(80) })
        dictation?.let { live ->
            frame.addView(dictationStrip(), FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
            live.onChange = { if (!isDisposed) paintDictation() }
            live.hints = { if (live.paid) hintWords else emptyList() }
            paintDictation()
        }
        frame.addView(zoomChip(), FrameLayout.LayoutParams(WRAP, dp(34), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(14); rightMargin = dp(14)
        })
        frame.addView(translateCreditChip(), FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(14); leftMargin = dp(14)
        })
        if (fullScreen && (readMode || editor.tool == Tool.TEXT || ToolItem.FULLSCREEN !in toolbarPrefs.items)) frame.addView(icon(R.drawable.ic_minimize_2, context.getString(R.string.editor_fullscreen_exit)) { fullScreen = false; redraw() }.apply {
            background = shape(Palette.glass(0xF2), 22, Palette.border); elevation = dp(4).toFloat()
        }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply { topMargin = dp(12); rightMargin = dp(12) })
        (translationCard.parent as? ViewGroup)?.removeView(translationCard)
        if (translationOpen && translateMode) {
            frame.addView(translationCard, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
            translationCard.paint()
            paintTranslationCard()
        }
        if (tutorLazy.isInitialized()) (tutorLayer.parent as? ViewGroup)?.removeView(tutorLayer)
        if (tutor?.on() == true) {
            frame.addView(tutorLayer, FrameLayout.LayoutParams(FILL, FILL))
            tutorLog().let { if (it.sessions.any { s -> s.pinned }) tutorLayer.post { if (!isDisposed) tutorLayer.pagesInView(paper.visibleSlots()) } }
        }
        if (dock == Dock.FLOAT) {
            val floating = floatingBar(frame)
            frame.addView(floating, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
            tools = floating
        }
        add(left, frame, 0, FILL, 1f)
        if (dock == Dock.RIGHT && side != null) add(left, side, WRAP, FILL)
        flipChatSide = null
        if (besideChat) {
            add(body, left, 0, FILL, 1f)
            if (chatOpen) {
                val panel = chatPanel.make()
                val edge = panelEdge(panel, beside = true)
                add(body, edge, SPLITTER, FILL)
                add(body, panel, panelSize(beside = true), FILL)
                fun placePanel() {
                    if (panelPrefs.getBoolean("left", false)) { edge.bringToFront(); left.bringToFront() }
                    else { edge.bringToFront(); panel.bringToFront() }
                }
                placePanel()
                flipChatSide = {
                    panelPrefs.edit().putBoolean("left", !panelPrefs.getBoolean("left", false)).apply()
                    placePanel()
                }
            }
        } else {
            add(body, left, FILL, 0, 1f)
            if (chatOpen) {
                val panel = chatPanel.make()
                add(body, panelEdge(panel, beside = false), FILL, SPLITTER)
                add(body, panel, FILL, panelSize(beside = false))
            }
        }
        add(root, body, FILL, 0, 1f)
        if (dock == Dock.BOTTOM) tools?.let { add(root, it, FILL, WRAP) }
        val hidden = readMode
        tools?.visibility = if (hidden) View.GONE else View.VISIBLE
        toolsBox = tools
        val outer = FrameLayout(context)
        outer.addView(root, FrameLayout.LayoutParams(FILL, FILL))
        val overlay = DockOverlay(context, ui).apply { visibility = View.INVISIBLE }
        dockOverlay = overlay
        outer.addView(overlay, FrameLayout.LayoutParams(FILL, FILL))
        refreshTools()
        updateRangeTray()
        root.post { placeSelectionBar(); updateBookmark(); restoreView() }
        if (!hidden && !toolbarPrefs.moveTipShown) {
            toolbarPrefs.moveTipShown = true
            root.postDelayed({ if (!isDisposed) toast(context.getString(R.string.editor_toolbar_tip)) }, 900)
        }
        outer
    }

    private val compactHeader get() = context.resources.configuration.screenWidthDp < if (recordingSince() == null) 460 else 600

    private fun header() = with(ui) {
        row().apply {
            val start = recordingSince()
            val recordingCompact = compactHeader && start != null
            setBackgroundColor(Palette.paper); pad(this, 6, 0, 8, 0)
            add(this, icon(R.drawable.ic_arrow_left, context.getString(R.string.ui_back_to_library)) { textEditor.commit(goBack) }, 44, 44)
            if (ui.wide) add(this, icon(R.drawable.ic_panel_left, context.getString(R.string.menu_show_rail), selected = railOpen) { toggleRail() }, 44, 44)
            val title = text(notebook.title, 18, bold = true).apply {
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
                contentDescription = context.getString(R.string.editor_named_note, notebook.title)
                setOnClickListener { renameNote() }
            }
            add(this, title, 0, 44, 1f, left = 4, right = 4)
            val mark = icon(R.drawable.ic_bookmark, context.getString(R.string.editor_bookmark)) { toggleBookmark() }
            mark.setOnLongClickListener { bookmarkList(mark); true }
            bookmarkButton = mark
            if (!recordingCompact) add(this, mark, 44, 44, right = 4)
            updateBookmark()
            if (start != null) {
                val fixed = if (recordingCompact) 14 + 44 + 8 + 6 + 44 * 2 + 36
                    else 14 + 44 + 8 + 48 + 6 + 44 * 4 + (if (translateMode) 44 else 0) + 96
                add(this, recordingBar(start, context.resources.configuration.screenWidthDp - fixed), WRAP, 48, right = 6)
            } else { placeChip = null; silencedLabel = null }
            if (translateMode && !compactHeader) {
                val tr = icon(R.drawable.ic_languages, context.getString(R.string.ui_show_original), true) { toggleTranslate() }
                translateButton = tr
                add(this, tr, 44, 44)
            } else translateButton = null
            if (start == null && !compactHeader) add(this, icon(R.drawable.ic_mic, context.getString(R.string.editor_record), action = record).apply {
                setOnLongClickListener { media(); true }
            }, 44, 44)
            readButton = icon(R.drawable.ic_book_open, if (readMode) context.getString(R.string.editor_read_off) else context.getString(R.string.editor_read), readMode) { toggleRead() }
            if (!compactHeader) add(this, readButton!!, 44, 44)
            if (!recordingCompact && !(AiMark.toolbarOnly && ToolItem.AI in toolbarPrefs.items))
                add(this, icon(R.drawable.ic_sparkles, context.getString(if (chatOpen) R.string.panel_close else R.string.panel_open), chatOpen) { toggleChat() }, 44, 44)
            val insert = icon(R.drawable.ic_plus, context.getString(R.string.ui_insert_a_photo_camera_image_recording_text_box_or_page)) {}
            insert.setOnClickListener { insertMenu(insert) }
            add(this, insert, 44, 44)
            val more = icon(R.drawable.ic_ellipsis_vertical, context.getString(R.string.editor_more)) {}
            more.setOnClickListener { moreMenu(more) }
            add(this, more, 44, 44)
        }
    }

    private val panelPrefs by lazy { context.getSharedPreferences("penlens-ai-panel", android.content.Context.MODE_PRIVATE) }

    private fun panelSize(beside: Boolean): Int {
        val (fallback, range) = panelRange(beside)
        val saved = panelPrefs.getInt(if (beside) "width" else "height", 0)
        return (if (saved > 0) saved else fallback).coerceIn(range)
    }

    private fun panelRange(beside: Boolean): Pair<Int, IntRange> {
        val config = context.resources.configuration
        return if (beside) (if (config.screenWidthDp >= 1180) 400 else 352) to 300..(config.screenWidthDp - 128 - 12 - 320).coerceAtLeast(301)
        else (config.screenHeightDp * .48f).toInt() to 220..(config.screenHeightDp - 120 - 300).coerceAtLeast(221)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun panelEdge(panel: View, beside: Boolean): View = with(ui) {
        val edge = FrameLayout(context).apply { contentDescription = if (beside) context.getString(R.string.ui_resize_ai_panel_width) else context.getString(R.string.ui_resize_ai_panel_height) }
        edge.addView(View(context).apply { setBackgroundColor(Palette.border) },
            if (beside) FrameLayout.LayoutParams(1, FILL, Gravity.CENTER) else FrameLayout.LayoutParams(FILL, 1, Gravity.CENTER))
        val grip = View(context).apply { background = shape(Palette.border, 3) }
        edge.addView(grip, if (beside) FrameLayout.LayoutParams(dp(5), dp(44), Gravity.CENTER)
            else FrameLayout.LayoutParams(dp(44), dp(5), Gravity.CENTER))
        val (fallback, range) = panelRange(beside)
        var from = 0f
        var start = 0
        var size = panelSize(beside)
        val taps = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                size = fallback
                panel.layoutParams = panel.layoutParams.apply { if (beside) width = dp(size) else height = dp(size) }
                panelPrefs.edit().remove(if (beside) "width" else "height").apply()
                return true
            }
        })
        edge.setOnTouchListener { _, event ->
            taps.onTouchEvent(event)
            val at = if (beside) event.rawX else event.rawY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    from = at; start = size
                    grip.background = shape(Palette.accent, 3)
                    edge.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (at - from) / context.resources.displayMetrics.density
                    val next = (start + if (beside && panelPrefs.getBoolean("left", false)) delta else -delta).toInt().coerceIn(range)
                    if (next != size) {
                        size = next
                        panel.layoutParams = panel.layoutParams.apply { if (beside) width = dp(size) else height = dp(size) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    grip.background = shape(Palette.border, 3)
                    if (size != start) panelPrefs.edit().putInt(if (beside) "width" else "height", size).apply()
                }
            }
            true
        }
        edge
    }

    private var placeChip: android.widget.Button? = null
    private var silencedLabel: TextView? = null
    private var silenced = false

    fun microphoneSilenced(value: Boolean) {
        silenced = value
        silencedLabel?.visibility = if (value) View.VISIBLE else View.GONE
    }

    private fun recordingBar(start: Long, roomDp: Int): View = with(ui) {
        val narrow = context.resources.configuration.screenWidthDp < 1000
        val bar = row().apply { background = shape(Palette.neutral, 24, Palette.border); pad(this, 4, 0, 4, 0) }
        val moving = row()
        val clock = row().apply {
            gravity = Gravity.CENTER_VERTICAL; pad(this, 10, 0, 6, 0)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.accentA(0x24)),
                null, shape(Palette.paper, 20))
            if (lecture != null) setOnClickListener { showLecturePlaceNow() }
        }
        add(clock, View(context).apply { background = shape(Palette.danger, 4) }, 8, 8, right = 7)
        val ticker = Chronometer(context).apply {
            base = start.coerceAtMost(SystemClock.elapsedRealtime()); setTextColor(Palette.ink)
            textSize = 14f; typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            format = "%s"; gravity = Gravity.CENTER_VERTICAL; contentDescription = context.getString(R.string.rec_time); start()
        }
        add(clock, ticker, WRAP, 40)
        if (lecture?.live?.invoke() == true)
            add(clock, text(context.getString(R.string.rec_transcribing), 12, Palette.muted).apply { gravity = Gravity.CENTER_VERTICAL; contentDescription = context.getString(R.string.ui_transcribing_recording) }, WRAP, 40, left = 8)
        val blocked = text(context.getString(R.string.rec_blocked), 12, Palette.danger, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = context.getString(R.string.ui_microphone_blocked_no_sound_is_being_recorded)
            visibility = if (silenced) View.VISIBLE else View.GONE
        }
        silencedLabel = blocked
        add(clock, blocked, WRAP, 40, left = 8)
        lecture?.let { help ->
            add(clock, View(context).apply { setBackgroundColor(Palette.border) }, 1, 18, left = 8, right = 2)
            val chip = button("", R.drawable.ic_locate_fixed, "plain", 13) { showLecturePlaceNow() }.apply {
                background = null; pad(this, 6, 0)
            }
            placeChip = chip
            paintPlace(chip, help.place())
            add(clock, chip, WRAP, 40)
        } ?: run { placeChip = null }
        add(moving, clock, WRAP, 44)
        fun action(label: String, symbol: Int, style: String, description: String, run: () -> Unit) =
            button(if (narrow) "" else label, symbol, style, 13, description = description, action = run).apply {
                if (narrow) { compoundDrawablePadding = 0; gravity = Gravity.CENTER; pad(this, 12, 0); tooltipText = label }
            }
        add(moving, action(context.getString(R.string.rec_memo), R.drawable.ic_sticky_note, "outline", context.getString(R.string.ui_add_a_memo_at_the_current_recording_time_on_this_page)) { recordingMemo() },
            if (narrow) 44 else WRAP, 40, left = 4)
        if (dictation != null) {
            val on = dictation.running(LiveListening.Use.DICTATION)
            add(moving, action(context.getString(R.string.insert_dictation), R.drawable.ic_captions, if (on) "active" else "outline",
                if (on) context.getString(R.string.dict_off) else context.getString(R.string.ui_dictate_text_and_insert_it_into_the_note)) { toggleDictation() },
                if (narrow) 44 else WRAP, 40, left = 4)
        }
        lecture?.let { help ->
            val on = help.api()
            add(moving, action(context.getString(R.string.ed2_api_transcribe), R.drawable.ic_mic, if (on) "active" else "outline",
                context.getString(if (on) R.string.speech_fee_off else R.string.speech_fee_on, help.destination())) {
                help.toggleApi()
            }, if (narrow) 44 else WRAP, 40, left = 4)
        }
        lecture?.let { help ->
            val missed = action(context.getString(R.string.rec_missed), if (AiMark.toolbarOnly) R.drawable.ic_captions else R.drawable.ic_sparkles, "active",
                context.getString(R.string.label_what_did_i_miss_transcribe_this_lecture_and)) { help.ask() }
            missed.setOnLongClickListener { help.menu(it); true }
            add(moving, missed, if (narrow) 44 else WRAP, 40, left = 4)
        }
        moving.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val stopDp = 4 + 4 + 40 + 4
        val movingDp = (moving.measuredWidth / context.resources.displayMetrics.density).toInt() + 1
        if (movingDp + stopDp <= roomDp) add(bar, moving, WRAP, 44)
        else add(bar, HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(dp(18))
            addView(moving, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        }, (roomDp - stopDp).coerceAtLeast(72), 44)
        add(bar, icon(R.drawable.ic_square, context.getString(R.string.insert_stop_record), tint = Palette.danger, action = record).apply {
            background = shape(Palette.dangerBg, 20)
        }, 40, 40, left = 4)
        bar
    }

    private fun paintPlace(chip: android.widget.Button, guess: LecturePlace.Guess?) {
        val hearing = lecture?.listening?.invoke() == true
        val live = hearing || lecture?.live?.invoke() == true
        val narrow = context.resources.configuration.screenWidthDp < 1000
        chip.text = when {
            guess != null -> if (narrow) context.getString(R.string.label_page, guess.page.number) else context.getString(R.string.label_discussing_page, guess.page.number)
            narrow -> ""
            live -> context.getString(R.string.rec_finding)
            else -> context.getString(R.string.rec_place)
        }
        chip.compoundDrawablePadding = if (chip.text.isEmpty()) 0 else ui.dp(6)
        chip.contentDescription = when {
            guess != null -> context.getString(R.string.label_the_lecture_appears_to_be_on_page_tap, guess.page.number)
            hearing -> context.getString(R.string.ui_matching_speech_to_a_page)
            live -> context.getString(R.string.ui_matching_the_recording_to_a_page_in_30_second_segments)
            else -> context.getString(R.string.ui_track_pages_by_transcribing_the_recording)
        }
        chip.setTextColor(if (guess != null) Palette.accent else Palette.muted)
        chip.compoundDrawablesRelative[0]?.setTint(if (guess != null) Palette.accent else Palette.muted)
    }

    private fun showLecturePlaceNow() {
        val help = lecture ?: return
        val guess = help.place()
        when {
            guess != null -> showLecturePlace(guess.page.number, guess.shared.firstOrNull())
            help.listening() -> toast(context.getString(R.string.ui_looking_for_the_page_being_discussed_pages_need_pdf_text_or_text))
            help.live() -> toast(context.getString(R.string.ui_transcribing_30_second_segments_to_find_the_page_pages_need_pdf_t))
            else -> help.follow()
        }
    }

    fun lecturePlaceChanged(guess: LecturePlace.Guess?) {
        if (isDisposed) return
        placeChip?.let { paintPlace(it, guess) }
        val page = guess?.page ?: return
        if (page.slot == slotInView() || searching) return
        notice(context.getString(R.string.label_the_lecture_appears_to_have_moved_to_page, page.number), context.getString(R.string.label_view_page, page.number)) {
            showLecturePlace(page.number, guess.shared.firstOrNull())
        }
    }

    fun offerLecturePlace(start: () -> Unit) {
        if (isDisposed || searching) return
        notice(context.getString(R.string.ui_find_the_current_page_from_speech), context.getString(R.string.ui_find)) { start() }
    }

    private fun recordingMemo() {
        if (isDisposed || typing) return
        val since = recordingSince() ?: return
        val at = SystemClock.elapsedRealtime() - since
        val stamp = kr.penlens.assist.CatchUp.clock(at)
        val slot = slotInView()
        val number = displayNumber(slot)
        val form = ui.stack().apply { ui.pad(this, 20, 4) }
        ui.add(form, ui.text(context.getString(R.string.record_stamp_page, stamp, number), 13, Palette.accent, true), FILL, WRAP, bottom = 10)
        var label: String? = null
        val labels = ui.row()
        val chips = MEMO_LABELS.map { (_, labelRes) ->
            ui.button(context.getString(labelRes), style = "outline", size = 13) {}.also { chip -> ui.add(labels, chip, WRAP, 40, right = 6) }
        }
        fun paint() = chips.forEachIndexed { i, chip ->
            val on = MEMO_LABELS[i].first == label
            chip.setTextColor(if (on) Palette.accent else Palette.muted)
            chip.background = ui.shape(if (on) Palette.active else Palette.paper, 10, if (on) Palette.accent else Palette.border)
        }
        chips.forEachIndexed { i, chip -> chip.setOnClickListener { label = MEMO_LABELS[i].first.takeIf { it != label }; paint() } }
        ui.add(form, android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(labels) }, FILL, 44, bottom = 10)
        val entry = EditText(context).apply {
            contentDescription = context.getString(R.string.ui_memo_text); hint = context.getString(R.string.ui_enter_a_memo)
            gravity = Gravity.TOP; minLines = 3; maxLines = 8; textSize = 15f
            background = ui.shape(Palette.paper, 12, Palette.border); ui.pad(this, 12, 10)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        ui.add(form, entry, FILL, WRAP)
        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.rec_memo_title)).setView(form)
            .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.memo2_put), null).create()
        dialog.setOnDismissListener { typing = false }
        typing = true
        dialog.show()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        entry.requestFocus()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val body = entry.text.toString().replace("\r\n", "\n").replace('\r', '\n').trim()
            if (body.isEmpty() && label == null) { entry.error = context.getString(R.string.label_enter_a_memo_or_choose_a_tag); return@setOnClickListener }
            val note = notesLayer.tuck(slot, stamp + (label?.let { " $it" } ?: ""), body) ?: return@setOnClickListener
            dialog.dismiss()
            markRecording(slot, tabPoint(note))
        }
    }

    private fun missedMemo(answer: String, question: String) {
        if (isDisposed) return
        val body = kr.penlens.assist.CatchUp.missed(answer)
        if (body.isBlank()) { toast(context.getString(R.string.ui_could_not_find_content_to_insert_from_the_reply)); return }
        val from = Regex("필기가 멈춘 ([0-9:]+)").find(question)?.groupValues?.get(1)
        val to = Regex("지금 ([0-9]+:[0-9]{2}(?::[0-9]{2})?)").find(question)?.groupValues?.get(1)
        val span = when {
            from != null && to != null -> " $from~$to"
            to != null -> " ~$to"
            else -> ""
        }
        val slot = slotInView()
        if (notesLayer.tuck(slot, "AI 놓친 부분$span", body) != null) toast(context.getString(R.string.note_memo_page, displayNumber(slot)))
    }

    private fun tabPoint(note: kr.penlens.storage.PageNote): Point =
        notesLayer.tabCenters(note.slot).firstOrNull { it.first == note.id }?.second
            ?.let { Point(it.x.coerceIn(0f, 1f), it.y) } ?: Point(1f, note.y)

    private fun putMemo(slot: Int, value: String, width: Float, done: (Region) -> Unit) {
        val text = value.take(TypedBlock.MAX_TEXT_POINTS)
        val rect = paper.rectOf(slot)
        val view = paper.height.toFloat()
        val visibleTop = if (rect != null) (((-rect.top).coerceAtLeast(0f) + ui.dp(24)) / rect.height()) else BODY_TOP
        val visibleBottom = if (rect != null) ((view - rect.top) / rect.height()).coerceAtMost(1f) else 1f
        val book = notebook
        io.execute {
            val boxes = textOnPage(slot).getOrNull().orEmpty().map { it.bounds }
            paper.post {
                if (isDisposed) return@post
                fun place(printed: List<Region>) {
                    if (isDisposed) return
                    val right = (BODY_LEFT + width).coerceAtMost(.97f)
                    fun box(top: Float) = Region(BODY_LEFT, top, right, (top + .06f).coerceAtMost(.98f))
                    val taken = boxes + printed
                    val lowest = boxes.maxOfOrNull { it.bottom }
                    val belowAll = (taken.maxOfOrNull { it.bottom } ?: BODY_TOP) + .015f
                    val gaps = (listOf(maxOf(visibleTop, BODY_TOP)) + taken.map { it.bottom + .015f }).sorted()
                    val clear = (listOf(belowAll) + gaps)
                        .filter { it >= maxOf(visibleTop, BODY_TOP) && it <= visibleBottom - .06f }.distinct()
                        .firstNotNullOfOrNull { top ->
                            fitArea(box(top), text)?.takeIf { area ->
                                area.bottom <= visibleBottom && taken.none { it.overlaps(area) }
                            }
                        }
                    val anywhere = fitArea(box(belowAll), text)?.takeIf { area -> area.bottom <= .98f && taken.none { it.overlaps(area) } }
                    val under = (lowest ?: BODY_TOP) + .015f
                    val top = (if (under in visibleTop..(visibleBottom - .08f)) under else maxOf(visibleTop, BODY_TOP)).coerceIn(.01f, .9f)
                    val area = clear ?: anywhere ?: fitArea(box(top), text) ?: fitArea(Region(BODY_LEFT, .05f, .95f, .1f), text)
                        ?: run { toast(context.getString(R.string.ui_this_memo_does_not_fit_on_the_page_shorten_it_and_try_again)); return }
                    saveText(slot, area, text, RichText.PLAIN, TextRole.BOX) { result ->
                        if (isDisposed) return@saveText
                        result.fold({ paper.textChanged(slot); pageEdited(slot); done(area) },
                            { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_insert_the_memo)) })
                    }
                }
                if (book.kind == Kind.PDF) pdf.textAreas(book.id, slot, ::place) else place(emptyList())
            }
        }
    }

    private fun Region.overlaps(other: Region) =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    private var dictationBox: FloatCard? = null
    private var dictationDot: View? = null
    private var dictationStatus: TextView? = null
    private var dictationLanguage: android.widget.Button? = null
    private var dictationPut: android.widget.Button? = null
    private var dictationPin: View? = null
    private var dictationHold: ImageButton? = null
    private var reviewPage = ""
    private var dictationScroll: android.widget.ScrollView? = null
    private var dictationText: TextView? = null
    private var hintWords: List<String> = emptyList()

    private fun dictationStrip(): View = with(ui) {
        val card = FloatCard(ui, "dictation", startWidth = DICTATION_WIDTH, minWidth = 340, minHeight = 184, maxShare = .5f).apply { visibility = View.GONE }
        val dot = View(context).apply { background = shape(Palette.danger, 4) }
        card.header.addView(dot, 0, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
        card.title.text = context.getString(R.string.dict_listening)
        card.title.textSize = 15f
        card.title.setTextColor(Palette.ink)
        val language = button("", R.drawable.ic_languages, "plain", 13) {}.apply {
            setTextColor(Palette.muted); compoundDrawablesRelative[0]?.setTint(Palette.muted)
        }
        language.setOnClickListener { dictationMenu(language) }
        add(card.actions, language, WRAP, 40, right = 2)
        line(card.footer)
        val bar = row()
        pad(bar, 10, 7, 24, 9)
        val hold = icon(R.drawable.ic_pause, context.getString(R.string.dict_pause), selected = true) { dictation?.toggleHold() }
        add(bar, hold, 44, 44)
        dictationHold = hold
        val pin = icon(R.drawable.ic_sticky_note, context.getString(R.string.float_pin_dictation), tint = Palette.muted) { pinDictation() }
        add(bar, pin, 44, 44, left = 4)
        val terms = button(context.getString(R.string.review_vocabulary), R.drawable.ic_book_open, "plain", 14,
            description = context.getString(R.string.review_menu)) { openVocabulary() }
        add(bar, terms, WRAP, 44, left = 2)
        flex(bar)
        val put = button(context.getString(R.string.rec_memo_put), R.drawable.ic_text_box, "primary", 15,
            description = context.getString(R.string.ui_add_dictated_text_to_this_page_as_a_text_box)) {
            dictation?.finishSentence { if (!isDisposed) insertDictation() }
        }
        add(bar, put, WRAP, 44)
        bar.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val label = if (r - l >= dp(420)) context.getString(R.string.review_vocabulary) else ""
            if (label != terms.text.toString()) { terms.text = label; terms.compoundDrawablePadding = if (label.isBlank()) 0 else dp(6) }
        }
        add(card.footer, bar, FILL, WRAP)
        card.closable(context.getString(R.string.dict_off)) { closeDictation() }
        val body = TextView(context).apply {
            textSize = 19f; setTextColor(Palette.ink); setLineSpacing(dp(5).toFloat(), 1f)
            lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
            setTextIsSelectable(false)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            minHeight = dp(DICTATION_LINES_DP)
        }
        val scroll = android.widget.ScrollView(context).apply { isVerticalScrollBarEnabled = false; addView(body) }
        pad(scroll, 18, 9, 18, 12)
        card.body.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        dictationBox = card; dictationDot = dot; dictationStatus = card.title; dictationLanguage = language
        dictationPut = put; dictationPin = pin; dictationScroll = scroll; dictationText = body
        card
    }

    private var vocabulary: VocabularyDialog? = null
    fun reloadVocabulary() { vocabulary?.reload() }

    private fun openVocabulary() {
        vocabulary = VocabularyDialog(ui, notebook.id) { value ->
            if (readMode) toast(context.getString(R.string.ui_turn_off_read_mode_to_insert_text))
            else if (!isDisposed) {
                val slot = slotInView()
                putMemo(slot, value, width = .9f) { toast(context.getString(R.string.note_inserted_page, displayNumber(slot))) }
            }
        }.also { it.show { vocabulary = null } }
    }

    private fun pinDictation() {
        val live = dictation ?: return
        val words = (live.unkept().trim() + " " + live.partial.trim()).trim()
        if (words.isEmpty()) { toast(context.getString(R.string.dict_empty)); return }
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        val stamp = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
        if (notesLayer.tuck(slot, context.getString(R.string.float_pin_dictation_title, stamp), words) != null)
            toast(context.getString(R.string.float_pinned, displayNumber(slot)))
    }

    private fun paintDictation() {
        val live = dictation ?: return
        val box = dictationBox ?: return
        val on = live.running(LiveListening.Use.DICTATION)
        box.visibility = if (on) View.VISIBLE else View.GONE
        (noticeBar?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            val lift = if (on && !box.position.placed) ui.dp(60 + 12) + box.height.coerceAtLeast(ui.dp(120)) else ui.dp(80)
            if (params.bottomMargin != lift) { params.bottomMargin = lift; noticeBar?.layoutParams = params }
        }
        if (!on) return
        val state = if (live.held) kr.penlens.assist.LiveSpeech.State.STOPPED else live.state
        val failed = state == kr.penlens.assist.LiveSpeech.State.FAILED
        dictationHold?.let { hold ->
            hold.setImageResource(when { failed -> R.drawable.ic_refresh_cw; live.held -> R.drawable.ic_play; else -> R.drawable.ic_pause })
            val description = context.getString(when { failed -> R.string.dict_retry; live.held -> R.string.dict_play; else -> R.string.dict_pause })
            hold.contentDescription = description; hold.tooltipText = description
        }
        dictationStatus?.text = when (state) {
            kr.penlens.assist.LiveSpeech.State.STARTING -> context.getString(R.string.ui_getting_ready_to_listen)
            kr.penlens.assist.LiveSpeech.State.RECONNECTING -> context.getString(R.string.ui_reconnecting)
            kr.penlens.assist.LiveSpeech.State.STOPPED -> context.getString(R.string.label_paused)
            kr.penlens.assist.LiveSpeech.State.FAILED -> context.getString(R.string.speech_interrupted)
            else -> context.getString(R.string.dict_listening)
        }
        dictationDot?.background = ui.shape(when {
            failed || live.held -> Palette.warn
            state == kr.penlens.assist.LiveSpeech.State.LISTENING -> Palette.danger
            else -> Palette.quiet
        }, 4)
        dictationLanguage?.text = when {
            live.viaMac -> context.getString(if (live.language == LiveListening.KO) R.string.speech_mac_ko else R.string.speech_mac_en)
            live.paid -> context.getString(R.string.dict_mixed_short)
            live.language == LiveListening.EN -> "English"
            else -> context.getString(R.string.set_lang_ko)
        }
        dictationLanguage?.contentDescription = context.getString(R.string.label_dictation_language_tap_to_change, dictationLanguage?.text)
        val waiting = live.unkept()
        val canPut = (waiting.isNotBlank() || live.partial.isNotBlank() && !live.held) && !readMode
        dictationPut?.isEnabled = canPut
        dictationPut?.alpha = if (canPut) 1f else .45f
        val canPin = waiting.isNotBlank() || live.partial.isNotBlank()
        dictationPin?.isEnabled = canPin
        dictationPin?.alpha = if (canPin) 1f else .45f
        dictationPut?.contentDescription = if (readMode) context.getString(R.string.ui_turn_off_read_mode_to_insert_text) else context.getString(R.string.ui_add_dictated_text_to_this_page_as_a_text_box)
        val shown = android.text.SpannableStringBuilder()
        if (waiting.isNotBlank()) shown.append(waiting)
        if (live.partial.isNotBlank()) {
            if (shown.isNotEmpty()) shown.append(' ')
            val from = shown.length
            shown.append(live.partial.trim())
            shown.setSpan(android.text.style.ForegroundColorSpan(Palette.inkA(0xE0)), from, shown.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val body = dictationText ?: return
        val follow = dictationScroll?.canScrollVertically(1) == false
        if (shown.isEmpty()) {
            body.text = if (failed) live.detail else if (live.kept > 0) context.getString(R.string.ui_inserted_continue_dictating_to_add_more_text) else context.getString(R.string.dict_waiting)
            body.setTextColor(Palette.muted)
        } else {
            body.text = shown
            body.setTextColor(Palette.ink)
        }
        if (follow) dictationScroll?.let { scroll -> scroll.post { scroll.scrollTo(0, body.height) } }
    }

    private fun toggleDictation() {
        val live = dictation ?: return
        if (live.running(LiveListening.Use.DICTATION)) { closeDictation(); return }
        if (readMode) { toast(context.getString(R.string.ui_turn_off_read_mode_to_write)); return }
        microphone {
            if (isDisposed) return@microphone
            val history = ReviewHistory(context, notebook.id)
            val started = System.currentTimeMillis()
            val origin = context.getString(R.string.dict_live)
            reviewPage = ""
            live.startDictation { lines ->
                val first = lines.firstOrNull()?.start ?: 0L
                val text = lines.joinToString("\n") { kr.penlens.assist.TranscriptText.paragraph(it.start - first, it.text) }
                history.archive(origin, text, reviewPage, started)
            }
            refreshHints(slotInView(), starting = true)
            refreshHeader()
        }
    }

    private fun closeDictation() {
        val live = dictation ?: return
        if (live.unkept().isBlank() && live.partial.isBlank()) { live.stop(LiveListening.Use.DICTATION); refreshHeader(); return }
        PenDialog.Builder(context).setTitle(context.getString(R.string.dict_off)).setMessage(context.getString(R.string.dict_finish_prompt))
            .setWidth(520)
            .setNeutralButton(context.getString(R.string.ui_discard_and_stop)) { _, _ -> live.stop(LiveListening.Use.DICTATION, discard = true); refreshHeader() }
            .setNegativeButton(context.getString(R.string.dict_history_only)) { _, _ -> live.stop(LiveListening.Use.DICTATION); refreshHeader() }
            .setPositiveButton(context.getString(R.string.ui_insert_and_stop)) { _, _ -> stopAndKeep() }
            .show()
    }

    private fun stopAndKeep() {
        val live = dictation ?: return
        if (readMode) { toast(context.getString(R.string.ui_turn_off_read_mode_to_insert_this)); return }
        if (!live.running(LiveListening.Use.DICTATION)) { insertDictation(); return }
        val id = live.draftId
        val from = live.kept
        val slot = slotInView()
        val since = recordingSince()
        live.onDraftDrained = drained@{ drained ->
            if (drained != id) return@drained
            live.onDraftDrained = null
            if (isDisposed) return@drained
            val all = live.draftTurns(id)
            val fresh = all.drop(from).filter { it.text.isNotBlank() }
            if (fresh.isEmpty()) { live.releaseDraft(id); return@drained }
            val text = StringBuilder(fresh.first().text.trim()).apply {
                fresh.zipWithNext().forEach { (a, b) -> append(if (b.start - a.end > DICTATION_PARAGRAPH_GAP) "\n" else " ").append(b.text.trim()) }
            }.toString()
            val head = if (since != null && fresh.first().start >= since)
                "[받아쓰기 ${kr.penlens.assist.CatchUp.clock(fresh.first().start - since)}~${kr.penlens.assist.CatchUp.clock(fresh.last().end - since)}]\n" else ""
            putMemo(slot, head + text, width = .9f) { placed ->
                if (live.draftId == id) live.kept = all.size
                live.releaseDraft(id)
                paintDictation()
                if (since != null) markRecording(slot, Point(placed.left, placed.top))
                toast(context.getString(R.string.note_inserted_page, displayNumber(slot)))
            }
        }
        live.stop(LiveListening.Use.DICTATION)
        refreshHeader()
    }

    private fun insertDictation(after: () -> Unit = {}) {
        val live = dictation ?: return
        if (readMode) { toast(context.getString(R.string.ui_turn_off_read_mode_to_insert_this)); return }
        val text = live.unkept()
        if (text.isBlank()) { after(); return }
        val count = live.turns.size
        val since = recordingSince()
        val span = live.span()
        val head = if (since != null && span != null && span.first >= since)
            "[받아쓰기 ${kr.penlens.assist.CatchUp.clock(span.first - since)}~${kr.penlens.assist.CatchUp.clock(span.second - since)}]\n" else ""
        val slot = slotInView()
        putMemo(slot, head + text, width = .9f) { placed ->
            live.kept = count
            paintDictation()
            if (since != null) markRecording(slot, Point(placed.left, placed.top))
            toast(context.getString(R.string.note_inserted_page, displayNumber(slot)))
            after()
        }
    }

    private fun dictationMenu(anchor: View) {
        dictation?.languageMenu(ui, anchor) { refreshHints(slotInView()); refreshHeader(); paintDictation() }
    }

    private fun refreshHints(slot: Int, starting: Boolean = false) {
        val live = dictation ?: return
        if (!starting && !live.running(LiveListening.Use.DICTATION) && !(live.paid && live.running(LiveListening.Use.PLACE))) return
        val book = notebook
        fun take(text: String) {
            if (isDisposed) return
            if (text.isNotBlank() && text !in reviewPage) reviewPage = (reviewPage + "\n" + text).takeLast(40_000)
            if (live.paid) { hintWords = LiveListening.words(text); live.pageChanged() }
        }
        io.execute {
            val typed = textOnPage(slot).getOrNull().orEmpty().joinToString("\n") { it.text }
            paper.post {
                if (isDisposed) return@post
                if (book.kind == Kind.PDF) pdf.texts(book.id, listOf(slot)) { printed -> take(typed + "\n" + printed[slot].orEmpty()) }
                else take(typed)
            }
        }
    }

    private val toolbarPrefs by lazy { ToolbarPrefs(context) }
    private val toggleButtons = mutableMapOf<ToolItem, ImageButton>()
    private var quickColorRow: LinearLayout? = null
    private var quickSizeRow: LinearLayout? = null
    private var stripsUpright = false
    private var collapsedFace: ImageView? = null
    private var noteFrame: FrameLayout? = null
    private var dockOverlay: DockOverlay? = null
    private var moving: View? = null
    private var favoritesOpen: View? = null

    private fun toolbarContent(upright: Boolean): LinearLayout = with(ui) {
        val strip = if (upright) stack().apply { gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP; pad(this, 0, 8) }
            else row().apply { gravity = Gravity.CENTER; pad(this, 6, 0) }
        toolButtons.clear(); toggleButtons.clear()
        undoButton = null; redoButton = null; aiButton = null; favorites = null; quickColorRow = null; quickSizeRow = null
        stripsUpright = upright
        if (editor.tool == Tool.TEXT) return textBar.build(upright)
        var afterRule = true
        fun put(v: View) { afterRule = false; if (upright) add(strip, v, 46, 44, bottom = 2) else add(strip, v, 48, 46, right = 2) }
        fun rule() {
            if (afterRule) return
            afterRule = true
            if (upright) add(strip, View(context).apply { setBackgroundColor(Palette.border) }, 26, 1, top = 6, bottom = 8)
            else add(strip, View(context).apply { setBackgroundColor(Palette.border) }, 1, 26, left = 4, right = 8)
        }
        fun group(): LinearLayout = (if (upright) stack() else row()).apply { gravity = Gravity.CENTER }
        fun tool(t: Tool, symbol: Int, label: String) {
            val b = icon(symbol, label) {}
            b.setOnClickListener {
                val active = editor.tool == t || (t == Tool.ERASER && editor.tool == Tool.AREA_ERASER)
                if (active) settings(b, t) else setTool(if (t == Tool.ERASER && inkInput.areaEraser) Tool.AREA_ERASER else t)
            }
            toolButtons[t] = b
            put(b)
        }
        tool(Tool.TEXT, R.drawable.ic_keyboard, context.getString(R.string.tool_text))
        tool(Tool.PEN, R.drawable.ic_pen_line, context.getString(R.string.tool_pen_d))
        tool(Tool.HIGHLIGHTER, R.drawable.ic_highlighter, context.getString(R.string.tool_highlighter_d))
        tool(Tool.ERASER, R.drawable.ic_eraser, context.getString(R.string.tool_eraser_d))
        tool(Tool.LASSO, R.drawable.ic_lasso, context.getString(R.string.tool_lasso_d))
        val fit = (0..3).firstOrNull { toolbarLength(upright, it) <= toolbarRoom(upright) } ?: 3
        fitColors = if (fit >= 2) minOf(toolbarPrefs.quickColorCount, 3) else toolbarPrefs.quickColorCount
        fitSizes = if (fit >= 2) minOf(toolbarPrefs.quickSizeCount, 2) else toolbarPrefs.quickSizeCount
        fitFavorites = fit < 3
        toolbarPrefs.items.forEach { item ->
            if (fit >= 1 && item in SWITCHES) return@forEach
            when (item) {
                ToolItem.AI -> {
                    val ai = icon(item.icon, context.getString(R.string.tool_ai_d)) {}
                    ai.setOnClickListener { toggleChat() }
                    ai.setOnLongClickListener { aiMenu(ai); true }
                    aiButton = ai; put(ai)
                }
                ToolItem.FULLSCREEN -> put(icon(if (fullScreen) R.drawable.ic_minimize_2 else item.icon,
                    if (fullScreen) context.getString(R.string.editor_fullscreen_exit) else context.getString(item.labelRes)) { fullScreen = !fullScreen; redraw() })
                ToolItem.UNDO -> icon(item.icon, context.getString(R.string.ui_undo)) { undo() }.also { undoButton = it; put(it) }
                ToolItem.REDO -> icon(item.icon, context.getString(R.string.ui_redo)) { redo() }.also { redoButton = it; put(it) }
                ToolItem.FAVORITES -> { rule(); val g = group(); favorites = g; add(strip, g, WRAP, WRAP); afterRule = false; rule() }
                ToolItem.QUICK_COLOR -> { rule(); val g = group(); quickColorRow = g; add(strip, g, WRAP, WRAP); afterRule = false; rule() }
                ToolItem.QUICK_SIZE -> { rule(); val g = group(); quickSizeRow = g; add(strip, g, WRAP, WRAP); afterRule = false; rule() }
                ToolItem.SHAPE, ToolItem.CANVAS_LOCK, ToolItem.FINGER ->
                    icon(item.icon, context.getString(item.labelRes)) { toggleTool(item) }.also { toggleButtons[item] = it; put(it) }
            }
        }
        rule()
        put(icon(R.drawable.ic_toolbar_edit, context.getString(R.string.tool_edit)) { openToolbarEditor() })
        strip
    }

    private var fitColors = 5
    private var fitSizes = 3
    private var fitFavorites = true

    private fun toolbarLength(upright: Boolean, level: Int): Int {
        val put = if (upright) 46 else 50
        val rule = if (upright) 15 else 13
        val colors = if (level >= 2) minOf(toolbarPrefs.quickColorCount, 3) else toolbarPrefs.quickColorCount
        val sizes = if (level >= 2) minOf(toolbarPrefs.quickSizeCount, 2) else toolbarPrefs.quickSizeCount
        var length = (if (upright) 16 else 12) + 5 * put
        toolbarPrefs.items.forEach { item ->
            length += when (item) {
                ToolItem.FAVORITES -> 2 * rule + (if (upright) 42 else 44) +
                    if (level >= 3) 0 else inkInput.pens().size * (if (upright) 42 else 38) + 40
                ToolItem.QUICK_COLOR -> 2 * rule + colors * 36
                ToolItem.QUICK_SIZE -> 2 * rule + sizes * 40
                in SWITCHES -> if (level >= 1) 0 else put
                else -> put
            }
        }
        return length + rule + put
    }

    private fun toolbarRoom(upright: Boolean): Int {
        val config = context.resources.configuration
        if (upright) return config.screenHeightDp - (if (fullScreen) 0 else 57) - 72 - 32
        var room = config.screenWidthDp
        if (toolbarPrefs.dock == Dock.FLOAT) {
            if (ui.wide && railOpen) room -= 129
            if (ui.besideChat && chatOpen) room -= panelSize(beside = true) + SPLITTER
            room -= 16 + 28 + 46 + 16
        } else room -= 32
        return room
    }

    private fun toggleChat() {
        if (chatOpen) closeChat() else openChat()
    }

    private fun dockedBar(upright: Boolean): View = with(ui) {
        val content = toolbarContent(upright)
        val scroll: FrameLayout = if (upright) ScrollView(context).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(content) }
            else HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(content) }
        barHolders += scroll to upright
        lateinit var grab: GrabFrame
        grab = GrabFrame(context, { x, y -> beginMove(grab, x, y) }, ::updateMove, ::finishMove)
        grab.setBackgroundColor(Palette.paper)
        val grip = moveGrip(R.string.ui_move_toolbar)
        grab.grips = listOf(grip)
        grab.addView(grip, if (upright) FrameLayout.LayoutParams(FILL, dp(32)) else FrameLayout.LayoutParams(dp(32), FILL))
        grab.addView(scroll, FrameLayout.LayoutParams(FILL, FILL).apply {
            if (upright) topMargin = dp(32) else leftMargin = dp(32)
        })
        grab
    }

    private fun floatingBar(frame: FrameLayout): View = with(ui) {
        lateinit var grab: GrabFrame
        grab = GrabFrame(context, { x, y -> beginMove(grab, x, y) }, ::updateMove, ::finishMove)
        grab.elevation = dp(4).toFloat()
        if (toolbarPrefs.collapsed) {
            toolButtons.clear(); toggleButtons.clear()
            undoButton = null; redoButton = null; aiButton = null; favorites = null; quickColorRow = null; quickSizeRow = null
            grab.background = shape(Palette.paper, 26, Palette.border)
            val face = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            collapsedFace = face
            grab.addView(face, FrameLayout.LayoutParams(dp(52), dp(52)))
            grab.contentDescription = context.getString(R.string.toolbar_expand)
            grab.tooltipText = context.getString(R.string.toolbar_expand)
            grab.tap = {}
            grab.setOnClickListener { toolbarPrefs.collapsed = false; redraw() }
        } else {
            collapsedFace = null
            grab.background = shape(Palette.paper, 26, Palette.border)
            val pill = row()
            val grip = moveGrip(R.string.ui_move_toolbar)
            add(pill, grip, 22, 52, left = 6)
            val scroll = object : HorizontalScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val room = (noteFrame?.width?.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels) - dp(16 + 28 + 46)
                    val given = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) room else minOf(room, MeasureSpec.getSize(widthMeasureSpec))
                    super.onMeasure(MeasureSpec.makeMeasureSpec(given.coerceAtLeast(dp(120)), MeasureSpec.AT_MOST), heightMeasureSpec)
                }
            }.apply { isHorizontalScrollBarEnabled = false; addView(toolbarContent(false).apply { pad(this, 2, 0) }) }
            barHolders += scroll to false
            add(pill, scroll, WRAP, 52)
            add(pill, icon(R.drawable.ic_minimize_2, context.getString(R.string.toolbar_collapse)) { toolbarPrefs.collapsed = true; redraw() }, 40, 40, right = 6)
            grab.grips = listOf(grip)
            grab.addView(pill, FrameLayout.LayoutParams(WRAP, dp(52)))
        }
        fun place() {
            val w = grab.width; val h = grab.height
            if (frame.width == 0 || w == 0) return
            val (cx, top) = toolbarPrefs.floatAt
            val m = dp(8).toFloat()
            grab.translationX = (cx * frame.width - w / 2f).coerceIn(m, (frame.width - w - m).coerceAtLeast(m))
            grab.translationY = (top * frame.height).coerceIn(m, (frame.height - h - m).coerceAtLeast(m))
        }
        grab.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        frame.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) grab.requestLayout(); place() }
        grab
    }

    private fun openToolbarEditor() {
        popup?.dismiss()
        ToolbarEditor(ui, toolbarPrefs) { if (!isDisposed) redraw() }.show()
    }

    private fun beginMove(source: View, x: Float, y: Float) {
        val overlay = dockOverlay ?: return
        popup?.dismiss()
        val at = IntArray(2).also { overlay.getLocationOnScreen(it) }
        val top = headerBox?.takeIf { it.isShown }?.let { h -> IntArray(2).also { h.getLocationOnScreen(it) }[1] + h.height - at[1] } ?: 0
        overlay.area = android.graphics.RectF(0f, top.toFloat(), overlay.width.toFloat(), overlay.height.toFloat())
        overlay.sides = toolbarPrefs.sideRoom
        moving = source
        source.animate().alpha(.35f).setDuration(120).start()
        overlay.visibility = View.VISIBLE
        updateMove(x, y)
    }

    private fun updateMove(x: Float, y: Float) {
        val overlay = dockOverlay ?: return
        if (moving == null) return
        val at = IntArray(2).also { overlay.getLocationOnScreen(it) }
        val lx = x - at[0]; val ly = y - at[1]
        val target = overlay.dockAt(lx, ly)
        overlay.target = target
        val long = minOf(ui.dp(300), overlay.width - ui.dp(16), overlay.height - ui.dp(16)).toFloat()
        val w = if (target.upright) ui.dp(52).toFloat() else long
        val h = if (target.upright) long else ui.dp(52).toFloat()
        val area = overlay.area
        val left = (lx - w / 2).coerceIn(area.left + ui.dp(8), (area.right - w - ui.dp(8)).coerceAtLeast(area.left + ui.dp(8)))
        val top = (ly - h / 2).coerceIn(area.top + ui.dp(8), (area.bottom - h - ui.dp(8)).coerceAtLeast(area.top + ui.dp(8)))
        overlay.ghost = android.graphics.RectF(left, top, left + w, top + h)
        overlay.invalidate()
    }

    private fun finishMove(x: Float, y: Float) {
        val overlay = dockOverlay ?: return
        val source = moving ?: return
        if (!x.isNaN() && !y.isNaN()) updateMove(x, y)
        moving = null
        overlay.visibility = View.INVISIBLE
        source.animate().alpha(1f).setDuration(120).start()
        if (x.isNaN() || y.isNaN()) return
        val target = overlay.target ?: return
        if (target == Dock.FLOAT) {
            val frame = noteFrame ?: return
            val oAt = IntArray(2).also { overlay.getLocationOnScreen(it) }
            val fAt = IntArray(2).also { frame.getLocationOnScreen(it) }
            val g = overlay.ghost
            val cx = (g.centerX() + oAt[0] - fAt[0]) / frame.width.coerceAtLeast(1)
            val top = (g.top + oAt[1] - fAt[1]) / frame.height.coerceAtLeast(1)
            toolbarPrefs.floatAt = cx to top
        } else toolbarPrefs.collapsed = false
        toolbarPrefs.dock = target
        redraw()
    }

    private fun toggleTool(item: ToolItem) {
        when (item) {
            ToolItem.SHAPE -> {
                inkInput.shapeAssist = !inkInput.shapeAssist
                toast(if (inkInput.shapeAssist) context.getString(R.string.ui_shape_correction_on_pause_at_the_end_of_a_line_or_shape_to_straig) else context.getString(R.string.ui_shape_correction_off))
            }
            ToolItem.CANVAS_LOCK -> {
                inkInput.zoomLock = !inkInput.zoomLock
                toast(if (inkInput.zoomLock) context.getString(R.string.lock_on) else context.getString(R.string.lock_off))
                if (::paper.isInitialized) flashZoom(paper.zoom)
            }
            ToolItem.FINGER -> {
                inkInput.fingerDrawing = !inkInput.fingerDrawing
                toast(if (inkInput.fingerDrawing) context.getString(R.string.finger_on) else context.getString(R.string.finger_off))
            }
            else -> return
        }
        refreshToggles()
    }

    private fun refreshToggles() {
        toggleButtons.forEach { (item, b) ->
            val on = when (item) {
                ToolItem.SHAPE -> inkInput.shapeAssist
                ToolItem.CANVAS_LOCK -> inkInput.zoomLock
                ToolItem.FINGER -> inkInput.fingerDrawing
                else -> false
            }
            ui.mark(b, on)
            b.contentDescription = context.getString(item.labelRes) + if (on) context.getString(R.string.ui_on) else context.getString(R.string.ui_off)
        }
    }

    private val penInHand get() = editor.tool == Tool.PEN || editor.tool == Tool.HIGHLIGHTER

    private fun applyQuickColor(c: Int) {
        if (!penInHand) setTool(Tool.PEN)
        editor.color = c; editor.gradient = 0; inkInput.useColor(c); penChanged()
    }

    private fun applyQuickSize(size: Float) {
        if (!penInHand) setTool(Tool.PEN)
        val (lo, hi) = range(editor.tool)
        editor.thickness = size.coerceIn(lo, hi); penChanged()
    }

    private fun refreshQuickColors(): Unit = with(ui) {
        val strip = quickColorRow ?: return
        strip.removeAllViews()
        val colors = toolbarPrefs.quickColors.take(fitColors)
        colors.forEachIndexed { slot, c ->
            val chosen = penInHand && editor.gradient == 0 && (editor.color or 0xFF000000.toInt()) == (c or 0xFF000000.toInt())
            val cell = FrameLayout(context).apply {
                contentDescription = context.getString(R.string.ui_pen_color) + (ColorSets.nameOf(context, c) ?: "#" + Integer.toHexString(c and 0xFFFFFF).padStart(6, '0').uppercase()) +
                    if (chosen) context.getString(R.string.ui_selected_tap_again_to_change_color) else ""
                tooltipText = contentDescription
                setOnClickListener { if (chosen) quickColorEditor(this, slot) else applyQuickColor(c) }
                setOnLongClickListener { quickColorEditor(this, slot); true }
            }
            cell.addView(View(context).apply {
                background = shape(0, 20).apply { setStroke(dp(2), Palette.accent) }
                visibility = if (chosen) View.VISIBLE else View.INVISIBLE
            }, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
            cell.addView(View(context).apply {
                background = shape(onPage(c), 20, Palette.swatchEdge(onPage(c)))
            }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            if (stripsUpright) add(strip, cell, 46, 36) else add(strip, cell, 36, 46)
        }
    }

    private fun refreshQuickSizes(): Unit = with(ui) {
        val strip = quickSizeRow ?: return
        strip.removeAllViews()
        val sizes = toolbarPrefs.quickSizes.take(fitSizes)
        val ink = if (penInHand) StrokeRenderer.colorFor(Tool.PEN, onPage(editor.color), 1f) else Palette.ink
        sizes.forEachIndexed { slot, size ->
            val chosen = penInHand && abs(editor.thickness - size) < .026f
            val cell = FrameLayout(context).apply {
                contentDescription = context.getString(R.string.a11y_width_value, (size / .05f).roundToInt()) + if (chosen) context.getString(R.string.ui_selected_tap_again_to_change_width) else ""
                tooltipText = contentDescription
                background = if (chosen) shape(Palette.active, 12) else null
                setOnClickListener { if (chosen) quickSizeEditor(this, slot) else applyQuickSize(size) }
                setOnLongClickListener { quickSizeEditor(this, slot); true }
            }
            val d = (3 + size * 9).roundToInt().coerceIn(3, 22)
            cell.addView(View(context).apply {
                background = shape(ink, 12, Palette.swatchEdge(ink))
            }, FrameLayout.LayoutParams(dp(d), dp(d), Gravity.CENTER))
            if (stripsUpright) add(strip, cell, 46, 38, bottom = 2) else add(strip, cell, 38, 46, right = 2)
        }
    }

    private fun quickColorEditor(anchor: View, slot: Int): Unit = with(ui) {
        popup?.dismiss()
        val col = stack()
        cardHead(ui, col, context.getString(R.string.tool_color)) { popup?.dismiss() }
        fun keep(c: Int) { toolbarPrefs.quickColors = toolbarPrefs.quickColors.toMutableList().also { it[slot] = c }; applyQuickColor(c) }
        val now = toolbarPrefs.quickColors[slot]
        add(col, colorPages(ui, inkInput.recentColors(), chosenSets(), now, inkInput.myColor, pick = { c -> keep(c); popup?.dismiss() },
            spectrum = {
                popup?.dismiss()
                PenColorPicker.show(context, now, onApply = { c -> inkInput.myColor = c; keep(c) },
                    eyedropper = { got -> paper.colorPick = got; toast(context.getString(R.string.ui_tap_a_color_to_sample_it)) })
            },
            eyedropper = {
                popup?.dismiss()
                paper.colorPick = { c -> keep(c); toast(context.getString(R.string.ui_color_sampled)) }
                toast(context.getString(R.string.ui_tap_a_color_to_sample_it))
            },
            chooseSets = { popup?.dismiss(); colorSetDialog(ui, inkInput.colorSets) { inkInput.colorSets = it; quickColorEditor(anchor, slot) } }),
            FILL, WRAP, top = 2)
        add(col, text(context.getString(R.string.ui_choose_a_color_for_this_toolbar_slot), 13, Palette.muted), FILL, WRAP, left = 4, top = 4)
        popup = popover(anchor, col, 384)
    }

    private fun quickSizeEditor(anchor: View, slot: Int): Unit = with(ui) {
        popup?.dismiss()
        val col = stack()
        cardHead(ui, col, context.getString(R.string.tool_pen_size)) { popup?.dismiss() }
        val tool = if (editor.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
        val (lo, hi) = range(tool)
        val sizes = toolbarPrefs.quickSizes.toMutableList()
        fun level(v: Float) = levelOf(v, lo, hi, 2f)
        fun keep() { toolbarPrefs.quickSizes = sizes; applyQuickSize(sizes[slot]) }
        val slider = LevelSlider(context, level(sizes[slot]), { p -> "${(valueAt(p, lo, hi, 2f, .05f) / .05f).roundToInt()}" }) { p, done ->
            sizes[slot] = valueAt(p, lo, hi, 2f, .05f); if (done) keep()
        }
        fun nudge(d: Float) { sizes[slot] = (((sizes[slot] + d) / .05f).roundToInt() * .05f).coerceIn(lo, hi); slider.set(level(sizes[slot])); keep() }
        levelRow(col, slider, { nudge(-.05f) }, { nudge(.05f) }, context.getString(R.string.pen_size))
        add(col, text(context.getString(R.string.ui_set_the_width_for_this_toolbar_slot), 13, Palette.muted), FILL, WRAP, left = 4, top = 6)
        popup = popover(anchor, col, 340)
    }

    private fun chosenSets(): List<ColorSets.Set> = inkInput.colorSets.mapNotNull { ColorSets.byId(it) }

    private fun currentPen() = InkSettings.Preset(editor.tool, editor.color, editor.thickness,
        if (editor.tool == Tool.HIGHLIGHTER) Brush.BALLPOINT else editor.brush, editor.opacity,
        if (editor.tool == Tool.PEN) editor.gradient else 0)

    private fun setTool(tool: Tool) {
        val previous = editor.tool
        if (textEditor.active && tool != previous && (tool != Tool.TEXT || !textEditor.typingOpen)) {
            textEditor.commit { setTool(tool) }
            return
        }
        if (tool != previous && pdfPickLazy.isInitialized()) pdfPick.clear()
        if (tool == Tool.TEXT && previous != Tool.TEXT) toolBeforeText = previous
        if (tool == Tool.SELECT && previous != Tool.SELECT) toolBeforeRange = previous
        if (previous == Tool.PEN || previous == Tool.HIGHLIGHTER) inkInput.remember(currentPen())
        if (tool == Tool.PEN || tool == Tool.HIGHLIGHTER) {
            val p = inkInput.last(tool)
            editor.color = p.color; editor.thickness = p.thickness; editor.brush = p.brush; editor.opacity = p.opacity
            editor.gradient = p.gradient
        }
        editor.tool = tool
        if (tool != Tool.SELECT && tool != previous) editor.region = null
        if (tool != Tool.LASSO && ::paper.isInitialized) paper.clearSelection()
        if ((tool == Tool.TEXT) != (previous == Tool.TEXT)) {
            if (fullScreen) redraw() else swapToolbar()
        }
        if (tool == Tool.TEXT && previous != Tool.TEXT && !readMode && ::paper.isInitialized) bodyAtEnd(notebook.page)
        refreshTools()
        updateRangeTray()
        if (::paper.isInitialized) paper.invalidate()
    }

    private fun choosePen(pen: InkSettings.Preset) {
        if (editor.tool == Tool.PEN || editor.tool == Tool.HIGHLIGHTER) inkInput.remember(currentPen())
        editor.region = null
        editor.tool = pen.tool
        editor.color = pen.color
        editor.thickness = pen.thickness
        editor.brush = pen.brush
        editor.opacity = pen.opacity
        editor.gradient = if (pen.tool == Tool.PEN) pen.gradient else 0
        inkInput.remember(pen)
        if (::paper.isInitialized) paper.clearSelection()
        refreshTools()
        updateRangeTray()
    }

    private var toolBeforeEraser = Tool.PEN
    private fun stylusButtonClick() {
        if (readMode) return
        if (inkInput.buttonSwitchesEraser) swapEraser() else nextFavoritePen()
    }

    private fun nextFavoritePen() {
        choosePen(inkInput.next(currentPen()))
        showToolBadge()
    }

    private fun swapEraser() {
        if (editor.tool == Tool.ERASER || editor.tool == Tool.AREA_ERASER) setTool(toolBeforeEraser)
        else {
            toolBeforeEraser = if (editor.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
            setTool(if (inkInput.areaEraser) Tool.AREA_ERASER else Tool.ERASER)
        }
        showToolBadge()
    }

    private fun remotePen(eraser: Boolean): Boolean {
        if (isDisposed || readMode || textEditor.active) return false
        if (paper.penInRange) return true
        if (eraser) swapEraser() else nextFavoritePen()
        return true
    }

    fun airAction(code: Int): Boolean {
        if (isDisposed || !::paper.isInitialized) return false
        return when (code) {
            KeyEvent.KEYCODE_AT -> remotePen(eraser = false)
            KeyEvent.KEYCODE_POUND -> remotePen(eraser = true)
            KeyEvent.KEYCODE_F7 -> { if (textEditor.active) textEditor.undo() else undo(); true }
            KeyEvent.KEYCODE_F8 -> { if (textEditor.active) textEditor.redo() else redo(); true }
            else -> false
        }
    }

    private var toolBadge: LinearLayout? = null
    private val hideBadge = Runnable { toolBadge?.animate()?.alpha(0f)?.setDuration(160)?.withEndAction { toolBadge?.visibility = View.GONE } }

    private fun showToolBadge(): Unit = with(ui) {
        val badge = toolBadge ?: return
        badge.removeAllViews()
        val pen = editor.tool == Tool.PEN || editor.tool == Tool.HIGHLIGHTER
        if (pen) add(badge, View(context).apply {
            background = shape(StrokeRenderer.colorFor(editor.tool, editor.color, editor.opacity.coerceAtLeast(.5f)), 20,
                if ((editor.color and 0xFFFFFF) == 0xFFFFFF) Palette.border else null)
        }, 14, 14, right = 8)
        else add(badge, iconMark(R.drawable.ic_eraser, Palette.ink), 28, 28, right = 2)
        val name = when (editor.tool) {
            Tool.PEN -> "${context.brushName(editor.brush)} ${String.format("%.2f", editor.thickness)}"
            Tool.HIGHLIGHTER -> context.getString(R.string.label_highlighter, String.format("%.2f", editor.thickness))
            Tool.AREA_ERASER -> context.getString(R.string.ui_partial_eraser)
            else -> context.getString(R.string.tool_eraser)
        }
        add(badge, text(name, 13, Palette.ink, true), WRAP, 28)
        badge.visibility = View.VISIBLE
        badge.alpha = 1f
        badge.removeCallbacks(hideBadge); badge.postDelayed(hideBadge, 1100)
        Unit
    }

    private fun refreshTools() {
        toolButtons.forEach { (tool, b) ->
            val on = editor.tool == tool || (tool == Tool.ERASER && editor.tool == Tool.AREA_ERASER)
            val tint = if ((tool == Tool.PEN || tool == Tool.HIGHLIGHTER) && editor.tool == tool) editor.color else Palette.ink
            ui.mark(b, on)
            if (on && (tool == Tool.PEN || tool == Tool.HIGHLIGHTER))
                b.imageTintList = android.content.res.ColorStateList.valueOf(darkEnough(tint))
        }
        aiButton?.let { ui.mark(it, editor.tool == Tool.SELECT || chatOpen) }
        refreshFavorites()
        refreshQuickColors()
        refreshQuickSizes()
        refreshToggles()
        refreshUndo()
        refreshTextBar()
        collapsedFace?.let { face ->
            val symbol = when (editor.tool) {
                Tool.TEXT -> R.drawable.ic_keyboard; Tool.HIGHLIGHTER -> R.drawable.ic_highlighter
                Tool.ERASER, Tool.AREA_ERASER -> R.drawable.ic_eraser; Tool.LASSO -> R.drawable.ic_lasso
                Tool.SELECT -> R.drawable.ic_sparkles; else -> R.drawable.ic_pen_line
            }
            face.setImageResource(symbol)
            face.imageTintList = android.content.res.ColorStateList.valueOf(if (penInHand) darkEnough(editor.color) else Palette.ink)
        }
    }

    private fun onPage(color: Int) = kr.penlens.render.NoteColors.shown(color)

    private fun darkEnough(stored: Int): Int {
        val color = onPage(stored)
        val r = (color shr 16) and 255; val g = (color shr 8) and 255; val b = color and 255
        val brightness = r * .299 + g * .587 + b * .114
        return when {
            brightness > 200 -> if (Palette.dark) color or 0xFF000000.toInt() else Palette.accent
            Palette.dark && brightness < 70 -> Palette.ink
            else -> color or 0xFF000000.toInt()
        }
    }

    private fun refreshUndo() {
        undoButton?.let { it.isEnabled = editor.canUndo; it.alpha = if (editor.canUndo) 1f else .35f }
        redoButton?.let { it.isEnabled = editor.canRedo; it.alpha = if (editor.canRedo) 1f else .35f }
        refreshTextBar()
    }

    private fun symbolFor(pen: InkSettings.Preset) = if (pen.tool == Tool.HIGHLIGHTER) R.drawable.ic_highlighter else when (pen.brush) {
        Brush.FOUNTAIN -> R.drawable.ic_pen_tool; Brush.PENCIL -> R.drawable.ic_pencil
        Brush.BRUSH -> R.drawable.ic_brush; Brush.CALLIGRAPHY -> R.drawable.ic_feather; else -> R.drawable.ic_pen_line
    }

    private fun penName(pen: InkSettings.Preset) = if (pen.tool == Tool.HIGHLIGHTER) context.getString(R.string.tool_highlighter) else context.brushName(pen.brush)

    private fun refreshFavorites(): Unit = with(ui) {
        val strip = favorites ?: return
        strip.removeAllViews()
        val current = currentPen()
        val open = icon(R.drawable.ic_pen_star, context.getString(R.string.tool_favorites)) {}
        open.setOnClickListener { favoritesCard(open) }
        favoritesOpen = open
        if (stripsUpright) add(strip, open, 46, 42) else add(strip, open, 44, 46)
        if (!fitFavorites) return@with
        inkInput.pens().forEach { pen ->
            val chosen = pen == current
            val chip = stack().apply {
                gravity = Gravity.CENTER
                contentDescription = context.getString(R.string.a11y_favorite_width, penName(pen), (pen.thickness / .05f).roundToInt()) + if (chosen) context.getString(R.string.ui_in_use) else ""
                tooltipText = contentDescription
                isFocusable = true
                background = if (chosen) shape(Palette.active, 12) else null
                setOnClickListener { choosePen(pen) }
                setOnLongClickListener { favoriteMenu(this, pen); true }
            }
            add(chip, View(context), 1, 7)
            add(chip, iconMark(symbolFor(pen), darkEnough(pen.color)).apply { pad(this, 0, 0) }, 22, 22)
            add(chip, View(context).apply {
                background = shape(StrokeRenderer.colorFor(pen.tool, onPage(pen.color), pen.opacity.coerceAtLeast(.6f)), 2,
                    Palette.swatchEdge(onPage(pen.color)))
            }, 18, 4, top = 3)
            if (stripsUpright) add(strip, chip, 46, 40, bottom = 2) else add(strip, chip, 36, 46, right = 2)
        }
        val plus = icon(R.drawable.ic_plus, context.getString(R.string.ui_add_current_pen_to_favorites)) { pinCurrentPen() }
        if (stripsUpright) add(strip, plus, 46, 40) else add(strip, plus, 40, 46)
    }

    private fun favoriteMenu(anchor: View, pen: InkSettings.Preset) {
        val more = inkInput.pens().size > 1
        ui.menuCard(anchor, listOf(listOf(
            MenuEntry(context.getString(R.string.ui_remove_from_favorites), R.drawable.ic_trash_2, enabled = more, danger = true) { inkInput.forget(pen); refreshFavorites() },
            MenuEntry(context.getString(R.string.ui_manage_favorite_pens), R.drawable.ic_pen_star) { favoritesCard(anchor) },
        )), width = 232)
    }

    private fun pinCurrentPen() {
        if (!penInHand) { toast(context.getString(R.string.ui_select_a_pen_or_highlighter_first)); return }
        toast(when (inkInput.pin(currentPen())) {
            InkSettings.Pin.ADDED -> context.getString(R.string.ui_added_to_favorite_pens)
            InkSettings.Pin.ALREADY -> context.getString(R.string.ui_already_saved)
            InkSettings.Pin.FULL -> context.getString(R.string.ui_favorite_pens_are_full_remove_a_pen_and_try_again)
        })
        refreshFavorites()
    }

    private fun toggleRead() {
        if (textEditor.active) { textEditor.commit { toggleRead() }; return }
        readMode = !readMode
        if (readMode && ::paper.isInitialized) { paper.clearSelection(); editor.region = null }
        toolsBox?.visibility = if (readMode) View.GONE else View.VISIBLE
        readButton?.let { ui.mark(it, readMode); it.contentDescription = if (readMode) context.getString(R.string.editor_read_off) else context.getString(R.string.editor_read) }
        updateRangeTray(); placeSelectionBar(); paintDictation()
        toast(if (readMode) context.getString(R.string.ui_read_mode_is_on_the_pen_scrolls_the_page) else context.getString(R.string.editor_read_off_toast))
    }

    private fun settings(anchor: View, tool: Tool) {
        popup?.dismiss()
        val content = when (tool) {
            Tool.PEN, Tool.HIGHLIGHTER -> penCard(tool)
            Tool.ERASER, Tool.AREA_ERASER -> eraserCard()
            Tool.LASSO -> lassoCard()
            else -> return
        }
        popup = ui.popover(anchor, content, if (tool == Tool.PEN || tool == Tool.HIGHLIGHTER) 384 else 340)
    }

    private fun capped(content: View, maxDp: Int): View {
        val limit = ui.dp(maxDp)
        return object : ScrollView(context) {
            override fun onMeasure(w: Int, h: Int) {
                val avail = (resources.displayMetrics.heightPixels * .78f).toInt().coerceAtMost(limit)
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(avail, View.MeasureSpec.AT_MOST))
            }
        }.apply { isVerticalScrollBarEnabled = true; addView(content) }
    }

    private fun fineRow(col: LinearLayout, label: String, lo: Float, hi: Float, step: Float, initial: Float,
                        show: (Float) -> String, curve: Float = 1f, live: (Float) -> Unit, done: () -> Unit = {}): SeekBar = with(ui) {
        var current = initial.coerceIn(lo, hi)
        val line = row()
        add(line, text(label, 13, Palette.muted, true).apply { isSingleLine = true }, 76, 32)
        val value = text(show(current), 13, Palette.ink, true).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val seek = SeekBar(context).apply { max = 1000; contentDescription = label }
        fun toProgress(v: Float) = (((v - lo) / (hi - lo)).coerceIn(0f, 1f).toDouble().pow(1.0 / curve) * 1000).roundToInt()
        fun fromProgress(p: Int) = lo + (hi - lo) * (p / 1000.0).pow(curve.toDouble()).toFloat()
        fun snap(v: Float) = ((((v - lo) / step).roundToInt()) * step + lo).coerceIn(lo, hi)
        fun set(v: Float, fromSeek: Boolean) {
            current = snap(v); value.text = show(current)
            if (!fromSeek) seek.progress = toProgress(current)
            live(current)
        }
        seek.progress = toProgress(current)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, p: Int, user: Boolean) { if (user) set(fromProgress(p), true) }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = done()
        })
        add(line, icon(R.drawable.ic_minus, context.getString(R.string.label_decrease, label)) { set(current - step, false); done() }, 44, 44)
        add(line, seek, 0, 44, 1f)
        add(line, icon(R.drawable.ic_plus, context.getString(R.string.label_increase, label)) { set(current + step, false); done() }, 44, 44)
        add(line, value, 50, 32)
        add(col, line, FILL, WRAP, bottom = 2)
        seek
    }

    private fun segmented(col: LinearLayout, first: String, second: String, secondOn: Boolean, choose: (Boolean) -> Unit) = with(ui) {
        val kinds = row().apply { background = shape(Palette.neutral, 22); pad(this, 3, 3) }
        val a = button(first, style = if (!secondOn) "active" else "plain", size = 14) {}
        val b = button(second, style = if (secondOn) "active" else "plain", size = 14) {}
        fun paint(on: Boolean) {
            a.background = shape(if (!on) Palette.paper else 0, 19, if (!on) Palette.border else null)
            b.background = shape(if (on) Palette.paper else 0, 19, if (on) Palette.border else null)
            a.setTextColor(if (!on) Palette.ink else Palette.muted)
            b.setTextColor(if (on) Palette.ink else Palette.muted)
        }
        paint(secondOn)
        a.setOnClickListener { paint(false); choose(false) }
        b.setOnClickListener { paint(true); choose(true) }
        add(kinds, a, 0, 38, 1f)
        add(kinds, b, 0, 38, 1f)
        add(col, kinds, FILL, 44, bottom = 8)
    }

    private fun levelRow(col: LinearLayout, slider: LevelSlider, minus: () -> Unit, plus: () -> Unit, label: String) = with(ui) {
        val line = row()
        add(line, icon(R.drawable.ic_minus, context.getString(R.string.label_decrease, label)) { minus() }, 38, 38)
        add(line, slider, 0, 42, 1f, left = 4, right = 4)
        add(line, icon(R.drawable.ic_plus, context.getString(R.string.label_increase, label)) { plus() }, 38, 38)
        add(col, line, FILL, 46, bottom = 6)
    }

    private val sampleBrushes = listOf(Brush.CALLIGRAPHY, Brush.FOUNTAIN, Brush.BALLPOINT, Brush.PENCIL, Brush.BRUSH)

    private fun penCard(tool: Tool, foot: View? = null): View = with(ui) {
        val col = stack()
        if (foot != null) cardHead(ui, col, context.getString(R.string.ui_add_favorite_pen)) { popup?.dismiss() }
        else {
            val favs = icon(R.drawable.ic_pen_star, context.getString(R.string.ui_favorite_pen_mode)) { popup?.dismiss(); toolButtons[tool]?.let { favoritesCard(it) } }
            cardHead(ui, col, null, lead = favs, actions = listOf(icon(R.drawable.ic_star, context.getString(R.string.ui_add_favorite_pen)) { pinCurrentPen() })) { popup?.dismiss() }
        }
        val nibs = if (tool == Tool.PEN) listOf(Nib.CALLIGRAPHY to context.getString(R.string.ui_calligraphy_pen), Nib.FOUNTAIN to context.getString(R.string.ui_brush_fountain), Nib.BALLPOINT to context.getString(R.string.ui_brush_ball),
            Nib.PENCIL to context.getString(R.string.ui_brush_pencil), Nib.BRUSH to context.getString(R.string.ui_brush)) else listOf(Nib.CHISEL to context.getString(R.string.ui_straight_highlighter), Nib.ROUND to context.getString(R.string.ui_freehand_highlighter))
        val chosen = if (tool == Tool.PEN) sampleBrushes.indexOf(editor.brush).coerceAtLeast(0) else if (inkInput.straightHighlighter) 0 else 1
        val shelf = PenShelf(context, nibs, chosen, { editor.color }, ::drawSample) { i ->
            if (tool == Tool.PEN) editor.brush = sampleBrushes[i] else inkInput.straightHighlighter = i == 0
            penChanged()
        }
        add(col, shelf, FILL, 150)
        line(col)
        val (lo, hi) = range(tool)
        fun level(v: Float) = levelOf(v, lo, hi, 2f)
        val slider = LevelSlider(context, level(editor.thickness), { p -> "${(valueAt(p, lo, hi, 2f, .05f) / .05f).roundToInt()}" }) { p, done ->
            editor.thickness = valueAt(p, lo, hi, 2f, .05f); shelf.invalidate(); if (done) penChanged()
        }
        fun nudge(d: Float) { editor.thickness = ((editor.thickness + d) / .05f).roundToInt() * .05f; editor.thickness = editor.thickness.coerceIn(lo, hi)
            slider.set(level(editor.thickness)); shelf.invalidate(); penChanged() }
        add(col, View(context), FILL, 10)
        levelRow(col, slider, { nudge(-.05f) }, { nudge(.05f) }, context.getString(R.string.pen_size))
        var opacity: LevelSlider? = null
        var curveRow: View? = null
        if (tool == Tool.PEN) {
            segmented(col, context.getString(R.string.pen_fixed), context.getString(R.string.pen_pressure), editor.pressure) { on ->
                editor.pressure = on; shelf.invalidate()
                curveRow?.alpha = if (on) 1f else .4f
            }
            switchRow(ui, col, context.getString(R.string.tool_shape), inkInput.shapeAssist) { inkInput.shapeAssist = it; refreshToggles() }
        } else {
            fun op(p: Float) = (((.1f + .9f * p) / .05f).roundToInt() * .05f).coerceIn(.1f, 1f)
            val o = LevelSlider(context, ((editor.opacity - .1f) / .9f).coerceIn(0f, 1f), { p -> "${(op(p) * 100).roundToInt()}" }, editor.color) { p, done ->
                editor.opacity = op(p); shelf.invalidate(); if (done) penChanged()
            }
            opacity = o
            levelRow(col, o, { editor.opacity = (editor.opacity - .05f).coerceIn(.1f, 1f); o.set((editor.opacity - .1f) / .9f); penChanged() },
                { editor.opacity = (editor.opacity + .05f).coerceIn(.1f, 1f); o.set((editor.opacity - .1f) / .9f); penChanged() }, context.getString(R.string.pen_opacity))
        }
        add(col, colorPages(ui, inkInput.recentColors(), chosenSets(), editor.color, inkInput.myColor, pick = { c ->
            editor.color = c; editor.gradient = 0; inkInput.useColor(c); shelf.invalidate(); opacity?.let { it.gradient = c; it.invalidate() }; penChanged()
        }, spectrum = {
            if (foot == null) popup?.dismiss()
            PenColorPicker.show(context, editor.color, onApply = { custom ->
                inkInput.myColor = custom; editor.color = custom; editor.gradient = 0; inkInput.useColor(custom); shelf.invalidate(); penChanged()
            }, eyedropper = { got -> paper.colorPick = got; toast(context.getString(R.string.ui_tap_a_color_to_sample_it)) })
        }, eyedropper = {
            popup?.dismiss()
            paper.colorPick = { c -> editor.color = c; editor.gradient = 0; inkInput.useColor(c); penChanged(); toast(context.getString(R.string.ui_color_sampled)) }
            toast(context.getString(R.string.ui_tap_a_color_to_sample_it))
        }, chooseSets = {
            if (foot == null) popup?.dismiss()
            colorSetDialog(ui, inkInput.colorSets) { sets ->
                inkInput.colorSets = sets
                if (foot == null) toolButtons[tool]?.let { settings(it, tool) }
            }
        }, gradient = if (tool == Tool.PEN) editor.gradient else 0, pickGradient = if (tool != Tool.PEN) null else { id ->
            editor.gradient = id; editor.color = kr.penlens.domain.InkGradients.first(id); shelf.invalidate(); penChanged()
        }), FILL, WRAP, top = 4)
        if (tool == Tool.PEN) {
            val more = stack().apply { visibility = View.GONE; pad(this, 0, 6, 0, 0) }
            dots(col, 8, 2, 0)
            val toggle = button(context.getString(R.string.ui_advanced_settings), R.drawable.ic_chevron_down, size = 13) {}
            fun showMore(open: Boolean) {
                more.visibility = if (open) View.VISIBLE else View.GONE
                val chevron = context.getDrawable(if (open) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down)!!.mutate()
                chevron.setTint(toggle.currentTextColor); chevron.setBounds(0, 0, dp(19), dp(19))
                toggle.setCompoundDrawablesRelative(chevron, null, null, null)
                toggle.stateDescription = if (open) context.getString(R.string.ui_expanded) else context.getString(R.string.ui_collapsed)
            }
            toggle.setOnClickListener { showMore(more.visibility == View.GONE) }
            toggle.stateDescription = context.getString(R.string.ui_collapsed)
            add(col, toggle, WRAP, 36)
            val curve = stack()
            fineRow(curve, context.getString(R.string.ui_pressure_sensitivity), .4f, 2.5f, .1f, inkInput.pressureCurve,
                { v -> when { v < .8f -> context.getString(R.string.ui_light); v > 1.3f -> context.getString(R.string.ui_firm); else -> context.getString(R.string.effort_medium) } },
                live = { inkInput.pressureCurve = it })
            curve.alpha = if (editor.pressure) 1f else .4f
            curveRow = curve
            add(more, curve, FILL, WRAP)
            fineRow(more, context.getString(R.string.ui_stroke_smoothing), 0f, 4f, 1f, inkInput.stabilization.toFloat(),
                { v -> if (v < .5f) context.getString(R.string.ui_use_the_s_pen_button_near_the_screen) else context.getString(R.string.label_level, v.roundToInt()) }, live = { inkInput.stabilization = it.roundToInt() })
            fineRow(more, context.getString(R.string.pen_opacity), .1f, 1f, .05f, editor.opacity, { "${(it * 100).roundToInt()}%" },
                live = { editor.opacity = it; shelf.invalidate() }, done = ::penChanged)
            val hoverActions = stack().apply { visibility = if (inkInput.hoverButtonEnabled) View.VISIBLE else View.GONE }
            switchRow(ui, more, context.getString(R.string.label_use_s_pen_button_actions_near_the_screen), inkInput.hoverButtonEnabled) { enabled ->
                inkInput.hoverButtonEnabled = enabled
                hoverActions.visibility = if (enabled) View.VISIBLE else View.GONE
            }
            segmented(hoverActions, context.getString(R.string.ui_next_favorite_pen), context.getString(R.string.ui_switch_between_pen_and_eraser), inkInput.buttonSwitchesEraser) { inkInput.buttonSwitchesEraser = it }
            add(more, hoverActions, FILL, WRAP)
            add(col, more, FILL, WRAP)
        }
        foot?.let { add(col, it, FILL, 48, top = 6) }
        capped(col, 700)
    }

    private val samplePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun drawSample(canvas: Canvas, r: RectF) {
        val n = 36
        val tool = if (editor.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
        val aspect = r.width() / r.height()
        val points = List(n) { i ->
            val t = i / (n - 1f)
            val pressure = if (editor.pressure && tool == Tool.PEN)
                (.35f + .65f * kotlin.math.sin(t * Math.PI).toFloat()).toDouble().pow(inkInput.pressureCurve.toDouble()).toFloat().coerceIn(.18f, 1f) else 1f
            Point(.08f + .84f * t, if (tool == Tool.HIGHLIGHTER) .5f else .5f + .28f * kotlin.math.sin(t * 2 * Math.PI).toFloat(), pressure)
        }
        val root = if (::paper.isInitialized && paper.width > 0) paper.width * .9f else r.width() * 6
        val scale = (root / r.width()).coerceIn(.6f, 12f)
        val width = (StrokeRenderer.widthFor(tool, editor.thickness) * scale).coerceAtMost(.7f / aspect)
        val stroke = Stroke(tool, StrokeRenderer.colorFor(tool, editor.color, editor.opacity), width, points,
            if (tool == Tool.HIGHLIGHTER) Brush.BALLPOINT else editor.brush, 0L, if (tool == Tool.PEN) editor.gradient else 0)
        StrokeRenderer.draw(canvas, r, aspect, listOf(stroke), null, samplePaint)
    }

    private fun favoritesCard(from: View, deleting: Boolean = false): Unit = with(ui) {
        popup?.dismiss()
        val anchor = from.takeIf { it.isAttachedToWindow } ?: favoritesOpen?.takeIf { it.isAttachedToWindow }
            ?: toolButtons[Tool.PEN]?.takeIf { it.isAttachedToWindow } ?: from
        val col = stack()
        val list = inkInput.pens()
        val gone = mutableSetOf<InkSettings.Preset>()
        if (!deleting) {
            val penMode = icon(R.drawable.ic_pen_line, context.getString(R.string.ui_pen_mode)) {
                popup?.dismiss()
                val t = if (editor.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
                if (editor.tool != t) setTool(t)
                toolButtons[t]?.let { settings(it, t) }
            }
            val bin = icon(R.drawable.ic_trash_2, context.getString(R.string.c_delete)) { favoritesCard(anchor, true) }.apply {
                isEnabled = list.size > 1; alpha = if (list.size > 1) 1f else .4f
            }
            cardHead(ui, col, null, lead = penMode, actions = listOf(icon(R.drawable.ic_plus, context.getString(R.string.ui_add_favorite_pen)) { newFavorite(anchor) }, bin)) { popup?.dismiss() }
        } else add(col, text(context.getString(R.string.ui_remove_favorite_pen), 17, bold = true), FILL, 40, left = 6, bottom = 4)
        val grid = stack()
        val current = currentPen()
        lateinit var render: () -> Unit
        fun tile(pen: InkSettings.Preset?): View {
            val cell = stack().apply { gravity = Gravity.CENTER_HORIZONTAL; pad(this, 0, 6, 0, 2) }
            if (pen == null) {
                cell.contentDescription = context.getString(R.string.ui_add_favorite_pen)
                val plus = FrameLayout(context).apply { background = shape(Palette.neutral, 22, Palette.border) }
                plus.addView(iconMark(R.drawable.ic_plus, Palette.ink).apply { pad(this, 0, 0) }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                add(cell, plus, 44, 44, top = 2)
                cell.setOnClickListener { newFavorite(anchor) }
                return cell
            }
            cell.contentDescription = context.getString(R.string.a11y_pen_width, penName(pen), (pen.thickness / .05f).roundToInt()) +
                if (deleting) context.getString(R.string.ui_tap_to_remove) else if (pen == current) context.getString(R.string.ui_in_use) else ""
            if (!deleting && pen == current) cell.background = shape(Palette.active, 12)
            val face = FrameLayout(context)
            face.addView(iconMark(symbolFor(pen), darkEnough(pen.color)), FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
            if (deleting) face.addView(object : View(context) {
                private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val r = width / 2f
                    paint.style = android.graphics.Paint.Style.FILL; paint.color = 0xFFE5484D.toInt(); canvas.drawCircle(r, r, r, paint)
                    paint.color = 0xFFFFFFFF.toInt(); canvas.drawRoundRect(r * .45f, r * .88f, r * 1.55f, r * 1.12f, r * .12f, r * .12f, paint)
                }
            }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.START))
            add(cell, face, 46, 44)
            add(cell, View(context).apply {
                background = shape(StrokeRenderer.colorFor(pen.tool, onPage(pen.color), pen.opacity.coerceAtLeast(.6f)), 2,
                    Palette.swatchEdge(onPage(pen.color)))
            }, 22, 4, top = 2)
            add(cell, text("${(pen.thickness / .05f).roundToInt()}", 12, Palette.muted).apply { gravity = Gravity.CENTER }, FILL, 16, top = 2)
            cell.setOnClickListener {
                if (deleting) {
                    if (list.size - gone.size <= 1) { toast(context.getString(R.string.ui_keep_at_least_one_favorite_pen)); return@setOnClickListener }
                    gone += pen; render()
                } else { popup?.dismiss(); choosePen(pen) }
            }
            if (!deleting) cell.setOnLongClickListener {
                val i = list.indexOf(pen)
                fun moveTo(j: Int) {
                    inkInput.reorder(list.toMutableList().apply { removeAt(i); add(j, pen) })
                    refreshFavorites(); favoritesCard(anchor)
                }
                ui.menuCard(cell, listOf(
                    listOf(
                        MenuEntry(context.getString(R.string.ui_move_forward), R.drawable.ic_arrow_left, enabled = i > 0) { moveTo(i - 1) },
                        MenuEntry(context.getString(R.string.ui_move_backward), R.drawable.ic_arrow_right, enabled = i < list.lastIndex) { moveTo(i + 1) },
                    ),
                    listOf(MenuEntry(context.getString(R.string.ui_remove_from_favorites), R.drawable.ic_trash_2, enabled = list.size > 1, danger = true) {
                        inkInput.forget(pen); refreshFavorites(); favoritesCard(anchor)
                    })), width = 220)
                true
            }
            return cell
        }
        render = {
            grid.removeAllViews()
            val shown = list.filter { it !in gone }
            val cells: List<InkSettings.Preset?> = if (deleting) shown else shown + listOf(null)
            cells.chunked(6).forEach { chunk ->
                val line = row().apply { gravity = Gravity.TOP }
                chunk.forEach { add(line, tile(it), 0, WRAP, 1f, right = 4) }
                repeat(6 - chunk.size) { add(line, View(context), 0, 1, 1f, right = 4) }
                add(grid, line, FILL, WRAP, bottom = 2)
            }
        }
        render()
        add(col, capped(grid, 330), FILL, WRAP)
        if (deleting) {
            val foot = row().apply { gravity = Gravity.CENTER }
            add(foot, button(context.getString(R.string.c_cancel), size = 16) { favoritesCard(anchor) }.apply { setTextColor(Palette.ink) }, 0, 44, 1f)
            add(foot, View(context).apply { setBackgroundColor((Palette.ink and 0x00FFFFFF) or 0x3B000000) }, 1, 16)
            add(foot, button(context.getString(R.string.c_done), size = 16) {
                inkInput.forgetAll(gone); refreshFavorites(); favoritesCard(anchor)
            }.apply { setTextColor(Palette.ink) }, 0, 44, 1f)
            add(col, foot, FILL, 48, top = 6)
        } else add(col, text(context.getString(R.string.pen_remote_instructions, list.size, InkSettings.MAX_FAVORITES),
            12, Palette.muted).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }, FILL, WRAP, left = 4, top = 6)
        popup = popover(anchor, col, 384)
    }

    private fun newFavorite(anchor: View): Unit = with(ui) {
        popup?.dismiss()
        val before = editor.tool
        val tool = if (editor.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
        if (editor.tool != tool) setTool(tool)
        val base = currentPen(); val basePressure = editor.pressure
        var kept = false
        val foot = row().apply { gravity = Gravity.CENTER }
        add(foot, button(context.getString(R.string.c_cancel), size = 16) { popup?.dismiss() }.apply { setTextColor(Palette.ink) }, 0, 44, 1f)
        add(foot, View(context).apply { setBackgroundColor((Palette.ink and 0x00FFFFFF) or 0x3B000000) }, 1, 16)
        add(foot, button(context.getString(R.string.c_done), size = 16) {
            kept = true
            toast(when (inkInput.pin(currentPen())) {
                InkSettings.Pin.ADDED -> context.getString(R.string.ui_added_to_favorite_pens)
                InkSettings.Pin.ALREADY -> context.getString(R.string.ui_already_saved)
                InkSettings.Pin.FULL -> context.getString(R.string.ui_favorite_pens_are_full_remove_a_pen_and_try_again)
            })
            popup?.dismiss(); refreshTools()
        }.apply { setTextColor(Palette.ink) }, 0, 44, 1f)
        val card = penCard(tool, foot)
        popup = popover(toolButtons[tool] ?: anchor, card, 384).apply {
            setOnDismissListener {
                if (kept || isDisposed) return@setOnDismissListener
                editor.color = base.color; editor.thickness = base.thickness; editor.brush = base.brush
                editor.opacity = base.opacity; editor.pressure = basePressure
                inkInput.remember(base)
                if (before != editor.tool) setTool(before) else refreshTools()
            }
        }
    }

    private fun range(tool: Tool) = if (tool == Tool.HIGHLIGHTER) .3f to 5f else .1f to 5f

    private fun penChanged() {
        inkInput.remember(currentPen())
        refreshTools()
    }

    private fun eraserCard(): View = with(ui) {
        val col = stack()
        cardHead(ui, col, context.getString(R.string.tool_eraser)) { popup?.dismiss() }
        radioRows(ui, col, listOf(context.getString(R.string.eraser_stroke) to 0, context.getString(R.string.tool_badge_area) to 0), if (inkInput.areaEraser) 1 else 0) { i ->
            inkInput.areaEraser = i == 1
            editor.tool = if (i == 1) Tool.AREA_ERASER else Tool.ERASER
        }
        fun pos(v: Int) = ((v - 4) / 56f).coerceIn(0f, 1f)
        val size = LevelSlider(context, pos(inkInput.eraserSize), { p -> "${(4 + 56 * p).roundToInt()}" }) { p, _ ->
            inkInput.eraserSize = (4 + 56 * p).roundToInt(); paper.previewEraser()
        }
        add(col, text(context.getString(R.string.eraser_size), 13, Palette.muted, true), FILL, 22, top = 6)
        levelRow(col, size, { inkInput.eraserSize = inkInput.eraserSize - 1; size.set(pos(inkInput.eraserSize)); paper.previewEraser() },
            { inkInput.eraserSize = inkInput.eraserSize + 1; size.set(pos(inkInput.eraserSize)); paper.previewEraser() }, context.getString(R.string.ui_eraser_size))
        switchRow(ui, col, context.getString(R.string.eraser_hl_only), inkInput.eraseHighlighterOnly) { inkInput.eraseHighlighterOnly = it }
        dots(col, 6, 2, 0)
        add(col, button(context.getString(R.string.eraser_clear_page), size = 15) {
            popup?.dismiss()
            if (editor.strokes.isEmpty()) { toast(context.getString(R.string.eraser_nothing)); return@button }
            PenDialog.Builder(context).setTitle(context.getString(R.string.page_ink_clear, displayNumber(notebook.page)))
                .setMessage(context.getString(R.string.eraser_clear_msg))
                .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.eraser_clear_ok)) { _, _ ->
                    editor.changeInk(emptyList())
                    paper.pageChanged()
                    pageEdited(notebook.page)
                }.show()
        }.apply { setTextColor(Palette.danger) }, FILL, 46)
        col
    }

    private fun lassoCard(): View = with(ui) {
        val col = stack()
        cardHead(ui, col, context.getString(R.string.select_title)) { popup?.dismiss() }
        radioRows(ui, col, listOf(context.getString(R.string.select_free) to R.drawable.ic_lasso, context.getString(R.string.select_rect) to R.drawable.ic_square_dashed),
            if (inkInput.lassoRect) 1 else 0) { inkInput.lassoRect = it == 1 }
        dots(col, 4, 4, 0)
        switchRow(ui, col, context.getString(R.string.select_partial), inkInput.lassoPartial) { inkInput.lassoPartial = it }
        switchRow(ui, col, context.getString(R.string.select_ratio), inkInput.keepRatio) { inkInput.keepRatio = it }
        dots(col, 4, 8, 0)
        val acts = row()
        add(acts, button(context.getString(R.string.select_all), R.drawable.ic_square_dashed_mouse_pointer, "outline", 14) {
            popup?.dismiss(); paper.selectAll()
        }, 0, 48, 1f, right = 8)
        add(acts, button(context.getString(R.string.tool_paste), R.drawable.ic_clipboard_paste, "outline", 14) {
            popup?.dismiss(); paste()
        }.apply { isEnabled = canPaste(); alpha = if (isEnabled) 1f else .45f }, 0, 48, 1f)
        add(col, acts, FILL, 48, bottom = 2)
        col
    }

    private fun selectionBar(): View = with(ui) {
        val bar = row().apply {
            background = shape(Palette.paper, 22, Palette.border)
            elevation = dp(8).toFloat()
            pad(this, 8, 2)
            visibility = View.GONE
        }
        fun word(label: String, run: () -> Unit) = button(label, size = 15) { run() }.apply { setTextColor(Palette.ink) }
        val cut = word(context.getString(R.string.tool_cut)) { copySelection(cut = true) }
        val copy = word(context.getString(R.string.tool_copy)) { copySelection(cut = false) }
        val pasteButton = word(context.getString(R.string.tool_paste)) { paste() }
        val delete = word(context.getString(R.string.c_delete)) { paper.deleteSelection(); pageEdited(notebook.page) }
        val lock = word(context.getString(R.string.object_lock)) { setLocked(paper.selectedObjectIds, true) }
        val unlock = word(context.getString(R.string.object_unlock)) { setLocked(paper.selectedObjectIds, false) }
        add(bar, cut, WRAP, 42)
        add(bar, copy, WRAP, 42)
        add(bar, pasteButton, WRAP, 42)
        add(bar, delete, WRAP, 42)
        add(bar, lock, WRAP, 42)
        add(bar, unlock, WRAP, 42)
        val restyle = word(context.getString(R.string.select_restyle)) {}
        restyle.setOnClickListener { restyleSelection(restyle) }
        val toText = word(context.getString(R.string.select_to_text)) { selectionToText() }
        val find = word(context.getString(R.string.library_search)) {}
        find.setOnClickListener { searchMenu(find) }
        add(bar, restyle, WRAP, 42)
        add(bar, toText, WRAP, 42)
        add(bar, find, WRAP, 42)
        val more = icon(R.drawable.ic_ellipsis_vertical, context.getString(R.string.select_more)) {}
        more.setOnClickListener { selectionMenu(more) }
        add(bar, more, 40, 42)
        inkOnlyActions = listOf(restyle, toText, find)
        wideActions = listOf(restyle, toText, find)
        pasteAction = pasteButton
        changeActions = listOf(cut, delete, more)
        lockAction = lock; unlockAction = unlock
        selectionBar = bar
        bar
    }

    private var inkOnlyActions: List<View> = emptyList()
    private var changeActions: List<View> = emptyList()
    private var lockAction: View? = null
    private var unlockAction: View? = null
    private var wideActions: List<View> = emptyList()
    private var pasteAction: View? = null

    private fun selectionMenu(anchor: View) {
        val ink = paper.hasInkSelection
        val locked = paper.selectionLocked
        val pictures = paper.selectedImages().isNotEmpty()
        val arrange = !locked && (ink || (pictures && paper.pageImageCount() > paper.selectedImages().size))
        val picture = paper.selectedImages().singleOrNull()?.takeIf { !ink && !paper.hasBoxSelection }
        val pictureTools = if (picture == null) emptyList() else listOf(listOf(
            MenuEntry(context.getString(R.string.obj_crop), R.drawable.ic_crop, enabled = !locked) { cropPicture(picture, false) },
            MenuEntry(context.getString(R.string.obj_lasso_crop), R.drawable.ic_crop_free, enabled = !locked) { cropPicture(picture, true) },
            MenuEntry(context.getString(R.string.obj_rotate), R.drawable.ic_rotate_cw, enabled = !locked) { rotatePicture(picture) },
            MenuEntry(context.getString(R.string.obj_extract_text), R.drawable.ic_scan_text) { readPicture(picture) },
        ))
        ui.menuCard(anchor, pictureTools + listOf(
            listOf(
                MenuEntry(context.getString(R.string.select_restyle), R.drawable.ic_palette, enabled = ink) { restyleSelection(anchor) },
                MenuEntry(context.getString(R.string.select_to_text), R.drawable.ic_type, enabled = ink) { selectionToText() },
                MenuEntry(context.getString(R.string.menu_ask_ai), AiMark.icon) { askAboutSelection() },
            ),
            listOf(
                MenuEntry(context.getString(R.string.ui_find_in_this_note), R.drawable.ic_search, enabled = ink) { searchSelection(false) },
                MenuEntry(context.getString(R.string.ui_search_the_web), R.drawable.ic_globe, enabled = ink) { searchSelection(true) },
            ),
            listOf(
                MenuEntry(context.getString(R.string.ui_bring_forward), R.drawable.ic_bring_to_front, enabled = arrange) { reorder(true) },
                MenuEntry(context.getString(R.string.ui_send_backward), R.drawable.ic_send_to_back, enabled = arrange) { reorder(false) },
                MenuEntry(context.getString(R.string.ui_select_all_on_this_page), R.drawable.ic_square_dashed_mouse_pointer) { paper.selectAll() },
            ),
            listOf(
                MenuEntry(context.getString(R.string.obj_save_image), R.drawable.ic_image_down) { saveSelectionImage(picture) },
                MenuEntry(context.getString(R.string.obj_share), R.drawable.ic_share) { shareSelectionImage(picture) },
            ),
        ), width = 248)
    }

    private fun reorder(front: Boolean) {
        val slot = notebook.page
        if (paper.hasInkSelection) { paper.reorderSelection(front); pageEdited(slot) }
        val chosen = paper.selectedImages()
        if (chosen.isEmpty()) return
        val id = notebook.id
        val ids = chosen.map { it.id }.toSet()
        io.execute {
            val done = runCatching {
                synchronized(NotebookChanges.lock) {
                    val rows = pageImages.page(id, slot)
                    val rest = rows.filter { it.id !in ids }
                    val edge = if (front) (rest.maxOfOrNull { it.createdAt } ?: 0L) + 1 else (rest.minOfOrNull { it.createdAt } ?: 2L) - chosen.size
                    chosen.sortedBy { it.createdAt }.forEachIndexed { i, img -> pageImages.update(id, img.copy(createdAt = (edge + i).coerceAtLeast(1L))) }
                    rows.filter { it.id in ids }.associate { it.id to it.createdAt }
                }
            }
            paper.post {
                if (isDisposed) return@post
                paper.imagesChanged(slot, select = chosen.singleOrNull()?.id)
                pageEdited(slot)
                done.onSuccess { was ->
                    notice(context.getString(R.string.obj_reordered), context.getString(R.string.ui_undo)) {
                        io.execute {
                            runCatching {
                                synchronized(NotebookChanges.lock) {
                                    pageImages.page(id, slot).forEach { row -> was[row.id]?.let { pageImages.update(id, row.copy(createdAt = it)) } }
                                }
                            }
                            paper.post { if (!isDisposed) { paper.imagesChanged(slot, select = chosen.singleOrNull()?.id); pageEdited(slot) } }
                        }
                    }
                }.onFailure { toast(context.getString(R.string.obj_edit_failed)) }
            }
        }
    }

    private fun pictureBitmap(image: PageImage): Bitmap? =
        runCatching { android.graphics.BitmapFactory.decodeFile(pageImages.file(notebook.id, image).path) }.getOrNull()

    private fun replacePicture(image: PageImage, next: Bitmap, bounds: Region, done: String) {
        val id = notebook.id
        val slot = image.page
        io.execute {
            val result = runCatching {
                val old = pageImages.file(id, image).readBytes()
                val (ext, bytes) = PageImages.encode(next)
                val row = PageImage(UUID.randomUUID().toString(), slot, bounds, image.createdAt, ext)
                synchronized(NotebookChanges.lock) {
                    pageImages.restore(id, row, bytes)
                    pageImages.remove(id, image)
                }
                row to old
            }
            next.recycle()
            paper.post {
                if (isDisposed) return@post
                result.onSuccess { (row, old) ->
                    paper.imagesChanged(slot, select = row.id)
                    pageEdited(slot)
                    notice(done, context.getString(R.string.ui_undo)) {
                        io.execute {
                            runCatching { synchronized(NotebookChanges.lock) { pageImages.restore(id, image, old); pageImages.remove(id, row) } }
                            paper.post { if (!isDisposed) { paper.imagesChanged(slot, select = image.id); pageEdited(slot) } }
                        }
                    }
                }.onFailure { toast(context.getString(R.string.obj_edit_failed)) }
            }
        }
    }

    private fun cropPicture(image: PageImage, freeform: Boolean) {
        if (isLocked(image.id)) { toast(context.getString(R.string.object_locked_toast)); return }
        val bitmap = pictureBitmap(image) ?: run { toast(context.getString(R.string.ui_could_not_read_this_picture)); return }
        PictureCrop(ui, bitmap, freeform) { kept, part ->
            val b = image.bounds
            val w = b.right - b.left; val h = b.bottom - b.top
            replacePicture(image, kept, Region(b.left + part.left * w, b.top + part.top * h, b.left + part.right * w, b.top + part.bottom * h),
                context.getString(R.string.obj_cropped))
        }.show()
    }

    private fun rotatePicture(image: PageImage) {
        if (isLocked(image.id)) { toast(context.getString(R.string.object_locked_toast)); return }
        val bitmap = pictureBitmap(image) ?: run { toast(context.getString(R.string.ui_could_not_read_this_picture)); return }
        val turned = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, android.graphics.Matrix().apply { postRotate(90f) }, true)
        if (turned !== bitmap) bitmap.recycle()
        val aspect = aspectOf(image.page)
        val b = image.bounds
        var w = (b.bottom - b.top) / aspect; var h = (b.right - b.left) * aspect
        val fit = minOf(1f, .96f / w, .96f / h); w *= fit; h *= fit
        val cx = (b.left + b.right) / 2; val cy = (b.top + b.bottom) / 2
        val left = (cx - w / 2).coerceIn(.02f, (.98f - w).coerceAtLeast(.02f))
        val top = (cy - h / 2).coerceIn(.02f, (.98f - h).coerceAtLeast(.02f))
        replacePicture(image, turned, Region(left, top, left + w, top + h), context.getString(R.string.obj_rotated))
    }

    private fun readPicture(image: PageImage) {
        val bitmap = pictureBitmap(image) ?: run { toast(context.getString(R.string.ui_could_not_read_this_picture)); return }
        readBitmap(bitmap)
    }

    private fun selectionImageFile(picture: PageImage?, done: (java.io.File?, String) -> Unit) {
        val id = notebook.id
        val drawn = if (picture == null) paper.selectionPicture() else null
        if (picture == null && drawn == null) { done(null, ""); return }
        io.execute {
            val result = runCatching {
                val folder = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
                if (picture != null) {
                    val out = java.io.File(folder, "Penbrim_$stamp.${picture.ext}")
                    pageImages.file(id, picture).copyTo(out, overwrite = true)
                    out to (if (picture.ext == "png") "image/png" else "image/jpeg")
                } else {
                    val out = java.io.File(folder, "Penbrim_$stamp.png")
                    out.outputStream().use { drawn!!.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    drawn!!.recycle()
                    out to "image/png"
                }
            }
            paper.post { if (!isDisposed) result.fold({ (file, type) -> done(file, type) }, { done(null, "") }) }
        }
    }

    private fun saveSelectionImage(picture: PageImage?) = selectionImageFile(picture) { file, type ->
        if (file == null) { toast(context.getString(R.string.obj_save_failed)); return@selectionImageFile }
        io.execute {
            val saved = runCatching {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, file.name)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, type)
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/Penbrim")
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
                try {
                    resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw IOException()
                    resolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
            }
            file.delete()
            paper.post { if (!isDisposed) toast(context.getString(if (saved.isSuccess) R.string.obj_saved_image else R.string.obj_save_failed)) }
        }
    }

    private fun shareSelectionImage(picture: PageImage?) = selectionImageFile(picture) { file, type ->
        if (file == null) { toast(context.getString(R.string.obj_save_failed)); return@selectionImageFile }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.note-files", file)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType(type)
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        share(send)
    }

    private fun shareText(text: String) =
        share(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text))

    private fun share(send: android.content.Intent) {
        try { context.startActivity(android.content.Intent.createChooser(send, context.getString(R.string.obj_share))) }
        catch (_: android.content.ActivityNotFoundException) { toast(context.getString(R.string.no_app_to_share)) }
    }

    private fun placeSelectionBar() {
        val bar = selectionBar ?: return
        if (!::paper.isInitialized) return
        val ink = paper.hasInkSelection
        val locked = paper.selectionLocked
        inkOnlyActions.forEach { it.visibility = if (ink) View.VISIBLE else View.GONE }
        pasteAction?.visibility = if (canPaste() && !locked) View.VISIBLE else View.GONE
        changeActions.forEach { it.visibility = if (locked) View.GONE else View.VISIBLE }
        lockAction?.visibility = if (!locked && paper.selectedObjectIds.isNotEmpty()) View.VISIBLE else View.GONE
        unlockAction?.visibility = if (locked) View.VISIBLE else View.GONE
        val box = if (!readMode) paper.selectionOnScreen() else null
        if (box == null || paper.width == 0) { bar.visibility = View.GONE; return }
        bar.visibility = View.VISIBLE
        bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        if (bar.measuredWidth > paper.width - ui.dp(16)) {
            wideActions.forEach { it.visibility = View.GONE }
            bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        }
        val w = bar.measuredWidth; val h = bar.measuredHeight
        val gap = ui.dp(if (ink) 62 else 18)
        val x = (box.centerX() - w / 2f).coerceIn(ui.dp(8).toFloat(), (paper.width - w - ui.dp(8)).toFloat().coerceAtLeast(ui.dp(8).toFloat()))
        val y = if (box.top - h - gap > ui.dp(4)) box.top - h - gap
            else (box.bottom + ui.dp(22)).coerceAtMost((paper.height - h - ui.dp(80)).toFloat().coerceAtLeast(0f))
        bar.translationX = x; bar.translationY = y
    }

    private val selectionClipboard by lazy { SelectionClipboard(context) }
    private val systemClipboard get() = context.getSystemService(ClipboardManager::class.java)
    private val clipboardMain = android.os.Handler(android.os.Looper.getMainLooper())

    private fun canPaste(): Boolean {
        val description = systemClipboard.primaryClipDescription ?: return false
        return description.hasMimeType("text/*") || description.hasMimeType("image/*") || description.hasMimeType("application/octet-stream")
    }

    private fun copySelection(cut: Boolean, held: TypedBlock? = null) {
        if (cut && held == null && paper.selectionLocked) { toast(context.getString(R.string.object_locked_toast)); return }
        val slot = notebook.page
        val bounds = held?.bounds ?: paper.selectionBounds(clamp = false) ?: return
        val boxes = held?.let { listOf(it) } ?: paper.selectedBoxes()
        val pictures = if (held == null) paper.selectedImages() else emptyList()
        val ink = if (held == null) paper.selectedStrokes() else emptyList()
        val selected = ClipboardSelection(paper.inkPageAspect(), bounds, ink, boxes,
            pictures.map { ClipboardSelection.Picture(it.bounds, it.ext, pageImages.file(notebook.id, it)) })
        io.execute {
            val result = runCatching { selectionClipboard.copy(selected) }
            clipboardMain.post {
                if (isDisposed) { result.getOrNull()?.let(selectionClipboard::discardUnpublished); return@post }
                result.mapCatching { clip -> systemClipboard.setPrimaryClip(clip); clip }.onSuccess { clip ->
                    selectionClipboard.published(clip)?.let { old -> io.execute { old.deleteRecursively() } }
                    if (cut && notebook.page == slot) {
                        if (held != null) {
                            if (textEditor.heldBlock() == held) deleteOpenBox()
                        } else if (ink == paper.selectedStrokes() && boxes == paper.selectedBoxes() && pictures == paper.selectedImages()) {
                            paper.deleteSelection(); pageEdited(slot)
                        }
                    }
                    toast(if (ink.isNotEmpty()) context.getString(R.string.ui_handwriting_copied_it_pastes_as_an_image_in_samsung_notes) else context.getString(R.string.ui_selection_copied))
                    placeSelectionBar()
                }.onFailure {
                    result.getOrNull()?.let(selectionClipboard::discardUnpublished)
                    toast(context.getString(R.string.ui_could_not_copy_the_selection_is_still_in_place))
                }
            }
        }
    }

    private fun paste(at: Point? = null) {
        if (readMode) return
        val clip = systemClipboard.primaryClip ?: run { toast(context.getString(R.string.ui_clipboard_is_empty)); return }
        val slot = notebook.page
        val id = notebook.id
        val aspect = paper.inkPageAspect()
        io.execute {
            val result = runCatching {
                val scratch = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "clip-paste-").toFile()
                try {
                    val selected = selectionClipboard.read(clip, aspect, scratch).placed(aspect, at)
                    val textStore = TypedBlocks(context)
                    val boxes = mutableListOf<TypedBlock>()
                    val pictures = mutableListOf<PageImage>()
                    synchronized(NotebookChanges.lock) {
                        if (selected.pictures.isNotEmpty() && pageImages.page(id, slot).size + selected.pictures.size > PageImages.MAX_PAGE_IMAGES)
                            throw CodedIOException(ErrorCode.SYS_001, context.getString(R.string.ui_this_page_cannot_hold_any_more_pictures))
                        try {
                            for (box in selected.boxes) boxes += textStore.append(id, slot, box.bounds, box.text, box.rich, box.role)
                            val now = System.currentTimeMillis()
                            for ((i, picture) in selected.pictures.withIndex()) {
                                val image = PageImage(UUID.randomUUID().toString(), slot, picture.bounds, now + i, picture.ext)
                                pictures += image
                                pageImages.restore(id, image, picture.file.readBytes())
                            }
                        } catch (e: Exception) {
                            pictures.forEach { pageImages.remove(id, it) }
                            boxes.forEach { textStore.remove(id, it) }
                            throw e
                        }
                    }
                    Triple(selected.ink, boxes, pictures)
                } finally { scratch.deleteRecursively() }
            }
            clipboardMain.post {
                result.onSuccess { (ink, boxes, pictures) ->
                    val start = editor.strokes.size
                    editor.appendInk(slot, ink)
                    if (!isDisposed) {
                        paper.pasted(slot, start, boxes, pictures)
                        pageEdited(slot)
                    }
                }.onFailure {
                    if (!isDisposed) toast(it.shownKnown(context)
                        ?: context.getString(R.string.ui_could_not_read_the_clipboard_text_or_image_copy_it_again_in_the_s))
                }
            }
        }
    }

    private fun holdMenu(slot: Int, at: Point, x: Float, y: Float) {
        if (isDisposed) return
        fun selectInkOrOpenMenu() {
            if (!readMode && notebook.page == slot && !paper.selectNear(at)) spotMenu(slot, at, x, y)
        }
        if (notebook.kind == Kind.PDF) {
            pdfPick.wordAt(slot, at) { found ->
                if (found) paper.clearSelection() else selectInkOrOpenMenu()
            }
        } else selectInkOrOpenMenu()
    }

    private fun spotMenu(slot: Int, at: Point, x: Float, y: Float) {
        paper.selectionOnScreen()?.let { if (!it.contains(x, y)) paper.clearSelection() }
        val host = selectionBar?.parent as? FrameLayout ?: return
        val onText = textOnPage(slot).getOrNull().orEmpty().any { b ->
            at.x in b.bounds.left..b.bounds.right && at.y in b.bounds.top..b.bounds.bottom
        }
        popup?.dismiss()
        val pin = View(context)
        host.addView(pin, FrameLayout.LayoutParams(1, 1).apply { leftMargin = x.toInt(); topMargin = y.toInt() })
        pin.post {
            if (isDisposed || pin.parent == null) return@post
            val recording = recordingSince() != null
            val entries = listOf(
                listOf(
                    MenuEntry(context.getString(R.string.tool_paste), R.drawable.ic_clipboard_paste, enabled = canPaste()) { paste(at) },
                    if (onText) MenuEntry(context.getString(R.string.ui_edit_text), R.drawable.ic_type) { textAt(slot, at) }
                    else MenuEntry(context.getString(R.string.insert_textbox), R.drawable.ic_text_box) { textBoxAt(slot, at) },
                    MenuEntry(context.getString(R.string.insert_image), R.drawable.ic_image) { pickImage(ImagePick.GALLERY) },
                    MenuEntry(context.getString(R.string.insert_camera), R.drawable.ic_camera) { pickImage(ImagePick.CAMERA) },
                ),
                listOfNotNull(
                    MenuEntry(if (recording) context.getString(R.string.insert_stop_record) else context.getString(R.string.insert_record), R.drawable.ic_mic, danger = recording) { record() },
                    dictation?.let { live -> MenuEntry(context.getString(R.string.insert_dictation), R.drawable.ic_captions, checked = live.running(LiveListening.Use.DICTATION)) { toggleDictation() } },
                    MenuEntry(context.getString(R.string.insert_file), R.drawable.ic_paperclip) { attach() },
                    MenuEntry(context.getString(R.string.library_artifacts), R.drawable.ic_app_window) { pickArtifact { picture -> place({}) { picture } } },
                ),
                listOfNotNull(
                    MenuEntry(context.getString(R.string.library_search), R.drawable.ic_search) { showSearch(true) },
                    MenuEntry(context.getString(R.string.menu_ask_ai), AiMark.icon) { openChat(typing = true) },
                    MenuEntry(context.getString(R.string.ui_select_all_on_this_page), R.drawable.ic_square_dashed_mouse_pointer) { paper.selectAll() },
                    MenuEntry(context.getString(R.string.menu_add_page), R.drawable.ic_file_plus, enabled = !pageEditBusy, more = true) {
                        host.post { pinned(host, x, y) { addPageMenu(it) } }
                    },
                ),
            )
            ui.menuCard(pin, entries, width = 232).setOnDismissListener { host.removeView(pin) }
        }
    }

    private fun textBoxAt(slot: Int, at: Point) {
        if (readMode || isDisposed || textEditor.saving) return
        if (editor.tool != Tool.TEXT) setTool(Tool.TEXT)
        val open = open@{
            val logicalH = kr.penlens.render.TypedBlockPainter.logicalHeight(aspectOf(slot)) ?: return@open
            val tall = kr.penlens.render.TypedBlockPainter.height("가\n가", RichText.PLAIN, 1000f) / logicalH
            val top = at.y.coerceIn(.01f, (.99f - tall).coerceAtLeast(.01f))
            val left = at.x.coerceIn(.02f, .53f)
            textEditor.open(slot, null, TextRole.BOX, Region(left, top, left + .45f, (top + tall).coerceAtMost(1f)), "", RichText.PLAIN, null)
        }
        if (textEditor.active) textEditor.commit { open() } else open()
    }

    private fun restyleSelection(anchor: View) = with(ui) {
        val col = stack()
        cardHead(ui, col, context.getString(R.string.select_restyle)) { popup?.dismiss() }
        val line = row()
        ColorSets.all.first().colors.forEach { c ->
            add(line, View(context).apply {
                background = shape(c, 20, if ((c and 0xFFFFFF) == 0xFFFFFF) Palette.border else null)
                contentDescription = context.getString(R.string.label_color) + Integer.toHexString(c and 0xFFFFFF).padStart(6, '0').uppercase()
                setOnClickListener {
                    paper.transformSelection { s -> s.copy(color = StrokeRenderer.colorFor(s.tool, c, ((s.color ushr 24) / 255f).coerceAtLeast(.1f)), gradient = 0) }
                    pageEdited(notebook.page)
                }
            }, 28, 28, right = 8)
        }
        add(col, line, FILL, 40, bottom = 6)
        val sizes = row()
        add(sizes, button(context.getString(R.string.tool_fine), R.drawable.ic_minus, "outline", 14) {
            paper.transformSelection { s -> s.copy(width = (s.width * .8f).coerceAtLeast(.0005f)) }; pageEdited(notebook.page)
        }, 0, 42, 1f, right = 8)
        add(sizes, button(context.getString(R.string.tool_bold), R.drawable.ic_plus, "outline", 14) {
            paper.transformSelection { s -> s.copy(width = (s.width * 1.25f).coerceAtMost(.11f)) }; pageEdited(notebook.page)
        }, 0, 42, 1f)
        add(col, sizes, FILL, 42, bottom = 8)
        add(col, button(context.getString(R.string.ui_apply_current_pen_style), R.drawable.ic_pen_line, "primary", 14) {
            val pen = inkInput.last(Tool.PEN)
            paper.transformSelection { s ->
                if (s.tool == Tool.HIGHLIGHTER) s
                else s.copy(color = StrokeRenderer.colorFor(Tool.PEN, if (pen.gradient != 0) kr.penlens.domain.InkGradients.first(pen.gradient) else pen.color, pen.opacity),
                    width = StrokeRenderer.widthFor(Tool.PEN, pen.thickness), brush = pen.brush, gradient = pen.gradient)
            }
            pageEdited(notebook.page); popup?.dismiss()
        }, FILL, 42)
        popup?.dismiss()
        popup = popover(anchor, col, 340)
    }

    private fun selectionToText() {
        val chosen = paper.selectedStrokes().filter { it.tool != Tool.HIGHLIGHTER }
        val bounds = paper.selectionBounds() ?: return
        if (chosen.isEmpty()) { toast(context.getString(R.string.ui_select_pen_strokes_first)); return }
        recognizeStrokes(chosen, bounds)
    }

    private fun askAboutSelection() {
        val bounds = paper.selectionBounds() ?: return
        val pad = .015f
        editor.region = Region((bounds.left - pad).coerceAtLeast(0f), (bounds.top - pad).coerceAtLeast(0f),
            (bounds.right + pad).coerceAtMost(1f), (bounds.bottom + pad).coerceAtMost(1f))
        paper.clearSelection()
        chatPanel.shareRange()
        openChat(rangeQuestion())
    }

    private fun searchSelection(web: Boolean) {
        val chosen = paper.selectedStrokes().filter { it.tool != Tool.HIGHLIGHTER }
        val bounds = paper.selectionBounds() ?: return
        if (chosen.isEmpty()) { toast(context.getString(R.string.ui_select_the_handwriting_first)); return }
        recognizeStrokes(chosen, bounds) { read ->
            val words = read.replace(Regex("\\s+"), " ").trim()
            when {
                words.isEmpty() -> toast(context.getString(R.string.ui_could_not_read_the_text_select_one_line_at_a_time))
                web -> webSearch(words)
                else -> { paper.clearSelection(); showSearch(true, words) }
            }
        }
    }

    private fun webSearch(words: String) {
        val ask = android.content.Intent(android.content.Intent.ACTION_WEB_SEARCH)
            .putExtra(android.app.SearchManager.QUERY, words)
        val page = android.content.Intent(android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(words)))
        for (intent in listOf(ask, page)) {
            try { context.startActivity(intent); return } catch (_: android.content.ActivityNotFoundException) { continue }
        }
        toast(context.getString(R.string.ui_no_app_is_available_for_web_search))
    }

    private fun searchMenu(anchor: View) {
        ui.menuCard(anchor, listOf(listOf(
            MenuEntry(context.getString(R.string.ui_find_in_this_note), R.drawable.ic_search) { searchSelection(false) },
            MenuEntry(context.getString(R.string.ui_search_the_web), R.drawable.ic_globe) { searchSelection(true) },
        )), width = 220)
    }

    private fun rangeTray(): View = with(ui) {
        val tray = row().apply {
            background = shape(Palette.paper, 14, Palette.border)
            pad(this, 8, 5)
            elevation = dp(6).toFloat()
        }
        val grip = moveGrip(R.string.move_range_tray)
        add(tray, grip, 32, 44, right = 4)
        val hint = text(context.getString(R.string.range_hint), 14, Palette.muted, true)
        rangeHint = hint
        add(tray, hint, WRAP, 44, left = 2, right = 10)
        val action = button(context.getString(R.string.range_explain), AiMark.icon, "primary") { chatPanel.shareRange(); openChat(rangeQuestion()) }
        action.setOnLongClickListener {
            chatPanel.editPrompt(RANGE_QUESTION, context.getString(R.string.range_explain), context.getString(R.string.range_explain_q)); true
        }
        ask = action
        add(tray, action, WRAP, 44, right = 6)
        val direct = button(context.getString(R.string.range_ask), R.drawable.ic_message_square, "outline", 14) { chatPanel.shareRange(); openChat(typing = true) }
        askOwn = direct
        add(tray, direct, WRAP, 44, right = 6)
        val ocrAction = button(context.getString(R.string.range_ocr), R.drawable.ic_scan_line, "outline", 14) { editor.region?.let(::recognizeRegion) }
        ocrButton = ocrAction
        add(tray, ocrAction, WRAP, 44, right = 6)
        val inkAction = button(context.getString(R.string.range_ink), R.drawable.ic_type, "outline", 14) { recognizeInk() }
        inkButton = inkAction
        add(tray, inkAction, WRAP, 44, right = 6)
        add(tray, icon(R.drawable.ic_x, context.getString(R.string.c_close)) { editor.region = null; setTool(Tool.PEN) }, 44, 44)
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; pad(this, 10, 0, 10, 10); addView(tray) }
        FloatPosition(scroll, "range").bind(grip)
        rangeTray = scroll
        scroll
    }

    private fun updateRangeTray() {
        val tray = rangeTray ?: return
        tray.visibility = if (editor.tool == Tool.SELECT && !readMode) View.VISIBLE else View.GONE
        val has = editor.region != null
        rangeHint?.visibility = if (has) View.GONE else View.VISIBLE
        ask?.visibility = if (has) View.VISIBLE else View.GONE
        askOwn?.visibility = if (has) View.VISIBLE else View.GONE
        ocrButton?.visibility = if (has) View.VISIBLE else View.GONE
        inkButton?.visibility = if (has) View.VISIBLE else View.GONE
        ocrButton?.isEnabled = !ocrBusy; ocrButton?.alpha = if (!ocrBusy) 1f else .5f
        if (chatOpen) chatPanel.pageChanged()
    }

    private fun updateBookmark() {
        val slot = slotInView()
        bookmarkButton?.let { b ->
            val marked = slot in bookmarks()
            b.setImageResource(if (marked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark)
            ui.mark(b, false, if (marked) Palette.accent else Palette.ink)
            val tip = if (marked) context.getString(R.string.ui_remove_page_bookmark_touch_and_hold_for_bookmarks) else context.getString(R.string.ui_bookmark_page_touch_and_hold_for_bookmarks)
            b.contentDescription = tip; b.tooltipText = tip
        }
    }

    private var bookmarkButton: android.widget.ImageButton? = null

    private val objectLocks by lazy { kr.penlens.storage.ObjectLocks(context) }
    private var lockCache: Set<String>? = null
    private fun locks(): Set<String> = lockCache ?: runCatching { objectLocks.read(notebook.id) }.getOrDefault(emptySet()).also { lockCache = it }
    private fun isLocked(id: String) = id in locks()

    private fun setLocked(ids: Set<String>, locked: Boolean, slot: Int = notebook.page) {
        if (ids.isEmpty() || isDisposed) return
        val now = locks()
        val next = if (locked) now + ids.filter(LOCK_ID::matches) else now - ids
        if (next == now) { if (locked) toast(context.getString(R.string.object_lock_failed)); return }
        runCatching { objectLocks.write(notebook.id, next) }
            .onSuccess {
                lockCache = next
                if (::paper.isInitialized) {
                    paper.lockedIds = next
                    if (locked && ids.size == 1) paper.selectObject(slot, ids.first())
                }
                placeSelectionBar()
                toast(context.getString(if (locked) R.string.object_locked_done else R.string.object_unlocked_done))
            }
            .onFailure { toast(context.getString(R.string.object_lock_failed)) }
    }

    private fun showLocked(slot: Int, id: String) {
        if (textEditor.active) { textEditor.commit { if (!isDisposed) paper.selectObject(slot, id) }; return }
        paper.selectObject(slot, id)
    }

    private val pageBookmarks by lazy { kr.penlens.storage.PageBookmarks(context) }
    private var bookmarkCache: Set<Int>? = null
    private fun bookmarks(): Set<Int> = bookmarkCache ?: runCatching { pageBookmarks.read(notebook.id) }.getOrDefault(emptySet()).also { bookmarkCache = it }

    private fun toggleBookmark() {
        if (isDisposed) return
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        val now = bookmarks()
        val marked = slot !in now
        val next = if (marked) now + slot else now - slot
        runCatching { pageBookmarks.save(notebook.id, next) }
            .onSuccess {
                bookmarkCache = next
                toast(if (marked) context.getString(R.string.bookmarked_page, displayNumber(slot)) else context.getString(R.string.unbookmarked_page, displayNumber(slot)))
                updateBookmark()
                if (::paper.isInitialized) paper.invalidate()
                thumbAdapters.forEach { it.notifyDataSetChanged() }
            }
            .onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_save_the_bookmark)) }
    }

    private fun bookmarkList(anchor: View) {
        val marked = bookmarks()
        val notes = notesLayer.all
        val pages = slotOrder.filter { it in marked || notes.any { n -> n.slot == it } }
        if (pages.isEmpty()) { toast(context.getString(R.string.ed2_no_bookmarks_or_notes)); return }
        popup?.dismiss()
        popup = ui.menuCard(anchor, listOf(pages.flatMap { slot ->
            listOfNotNull(
                if (slot in marked) MenuEntry(context.getString(R.string.page_number, displayNumber(slot)), R.drawable.ic_bookmark_filled) { goToSlot(slot) } else null,
            ) + notes.filter { it.slot == slot }.map { n ->
                MenuEntry(context.getString(R.string.ed2_page_note_entry, displayNumber(slot), n.label.take(40)), R.drawable.ic_sticky_note) { goToPageNote(n) }
            }
        }), width = 280)
    }

    private val tutorLazy = lazy {
        TutorLayer(ui, object : TutorLayer.Host {
            override fun pageRect(slot: Int): RectF? = if (::paper.isInitialized && !isDisposed) paper.rectOf(slot) else null
            override fun reveal(slot: Int, region: Region) { if (::paper.isInitialized && !isDisposed) paper.revealRegion(slot, region) }
            override fun ask(kind: TutorLayer.Kind, typed: String, slot: Int?) = startTutor(kind, typed, slot)
            override fun slotInView(): Int = this@EditorScreen.slotInView()
            override fun stop() { tutorStop?.complete(Unit) }
            override fun findQuote(slot: Int, line: Region, quote: String, found: (Region?) -> Unit) = findTutorQuote(slot, line, quote, found)
            override fun remember(text: String, shared: Boolean) = rememberAnswer(kr.penlens.tutor.TutorMemory.compose(
                if (shared || notebook.folder.isBlank()) kr.penlens.tutor.TutorMemory.Tag.Shared
                else kr.penlens.tutor.TutorMemory.Tag.Topic(notebook.folder), text))
            override fun topic(): String = notebook.folder
            override fun darkPage(): Boolean = kr.penlens.render.NoteColors.screen
            override fun keeps(): Boolean? = tutorLog().keep
            override fun setKeeps(keep: Boolean) {
                runCatching { tutor?.logs()?.choose(notebook.id, keep) }.onFailure { toast(it.shown(context).orEmpty()) }
                tutorLogCache = null
            }
            override fun sealed(): Boolean? = tutor?.sealed()
            override fun finished(record: TutorRecord, pin: Boolean) {
                val logs = tutor?.logs() ?: return
                if (tutorLog().keep != true) return
                val session = kr.penlens.tutor.TutorSession(record.id, record.at, record.slot, displayNumber(record.slot),
                    record.kind.name.lowercase(), record.question, tutor?.by().orEmpty(), record.raw,
                    record.steps.map { (region, mark) -> kr.penlens.tutor.TutorLogStep(region, mark?.name?.lowercase() ?: "none") }, pin)
                runCatching { logs.append(notebook.id, session) }.onFailure { toast(it.shown(context).orEmpty()) }
                tutorLogCache = null
            }
            override fun pinned(slot: Int): List<TutorRecord> = tutorLog().sessions.filter { it.pinned && it.slot == slot }.map { s ->
                TutorRecord(s.id, s.at, s.slot, TutorLayer.Kind.entries.firstOrNull { it.name.lowercase() == s.kind } ?: TutorLayer.Kind.EXPLAIN,
                    s.question, s.raw, s.steps.map { st -> st.region to TutorPointer.Mark.entries.firstOrNull { it.name.lowercase() == st.mark } }, true)
            }
            override fun unpin(record: TutorRecord) {
                runCatching { tutor?.logs()?.pin(notebook.id, record.id, false) }
                tutorLogCache = null
            }
            override fun locate(slot: Int, area: Region, from: String, to: String, said: String, found: (Region) -> Unit) {
                val input = tutorLocateInput?.takeIf { it.slot == slot } ?: return
                tutor?.locate(input.jpeg, if (from == to) "G:$from" else "G:$from-$to", said) { answer ->
                    if (answer == null || isDisposed) return@locate
                    kr.penlens.tutor.TutorLocate.box(answer, input.picture, input.band, input.page, input.grid, from, to)?.let(found)
                }
            }
        })
    }

    private var tutorLogCache: kr.penlens.tutor.TutorLog? = null
    private fun tutorLog(): kr.penlens.tutor.TutorLog = tutorLogCache
        ?: (runCatching { tutor?.logs()?.read(notebook.id) }.getOrNull() ?: kr.penlens.tutor.TutorLog()).also { tutorLogCache = it }

    private class LocateInput(val slot: Int, val jpeg: String, val picture: kr.penlens.tutor.Size, val band: Int,
                              val page: kr.penlens.tutor.Size, val grid: kr.penlens.tutor.Grid)
    private var tutorLocateInput: LocateInput? = null
    private val tutorLayer by tutorLazy
    private var tutorStop: java.util.concurrent.CompletableFuture<Unit>? = null
    private var tutorToken: Any? = null

    fun tutorChanged() {
        if (tutor?.on() != true && tutorLazy.isInitialized()) tutorLayer.close()
        redraw()
    }

    private fun startTutor(kind: TutorLayer.Kind, typed: String, picked: Int?) {
        val host = tutor ?: return
        if (!::paper.isInitialized || isDisposed) return
        tutorStop?.complete(Unit); tutorStop = null
        val slot = picked?.takeIf { it in slotOrder } ?: slotInView()
        val book = notebook
        val token = Any(); tutorToken = token
        val alive = { tutorToken === token && !isDisposed }
        tutorLayer.preparing(slot)
        val sees = host.sees()
        if (sees == null) { tutorLayer.finish(context.getString(R.string.tutor_no_ai)); return }
        paper.withPageImage(slot) { ok ->
            if (!alive()) return@withPageImage
            val aspect = aspectOf(slot)
            val ink = if (slot == notebook.page) editor.strokes else inkOnPage(slot)
            val written = kr.penlens.tutor.TutorAnchors.written(kr.penlens.ocr.InkLines.group(ink, aspect))
            fun go(lines: List<Pair<String, Region>>) {
                if (!alive()) return
                val number = displayNumber(slot)
                val anchors = kr.penlens.tutor.PageAnchors(number, kr.penlens.tutor.TutorAnchors.printed(lines), written,
                    kr.penlens.tutor.Grid.forAspect(aspect))
                val crop = paper.crop(wholePage, slot = slot)
                val band = kr.penlens.tutor.TutorPicture.band(crop)
                val pageSize = kr.penlens.tutor.Size(crop.width, crop.height)
                val picture = try { kr.penlens.tutor.TutorPicture.mark(crop, anchors) } finally { crop.recycle() }
                tutorLocateInput = if (sees && host.locates()) LocateInput(slot, kr.penlens.provider.ModelApi.jpeg(picture),
                    kr.penlens.tutor.Size(picture.width, picture.height), band, pageSize, anchors.grid) else null
                val question = when (kind) {
                    TutorLayer.Kind.EXPLAIN -> context.getString(R.string.tutor_q_explain, number)
                    TutorLayer.Kind.CHECK -> context.getString(R.string.tutor_q_check, number)
                    TutorLayer.Kind.ASK -> context.getString(R.string.tutor_q_custom, number, typed)
                }
                val stop = java.util.concurrent.CompletableFuture<Unit>()
                tutorStop = stop
                val notice = listOfNotNull(
                    context.getString(R.string.tutor_grid_only).takeIf { book.kind == Kind.PDF && anchors.printed.isEmpty() },
                    context.getString(R.string.tutor_no_picture).takeIf { !sees },
                ).joinToString("\n").ifEmpty { null }
                tutorLayer.begin(slot, anchors, notice, kind, question)
                host.ask(TutorAsk(question, picture, anchors, slot, book.folder, sees, stop, tutorExtra(slot, lines), kind.name.lowercase(), tutorLayer.sessionId),
                    { raw -> if (alive()) tutorLayer.receive(raw) }) { result ->
                    if (tutorStop === stop) tutorStop = null
                    if (!alive()) return@ask
                    result.fold({ whole -> tutorLayer.receive(whole); tutorLayer.finish(null) },
                        { tutorLayer.finish(it.shown(context).orEmpty().ifBlank { context.getString(R.string.tutor_stopped) }) })
                }
            }
            if (ok && book.kind == Kind.PDF) pdf.textLines(book.id, slot) { lines -> go(lines) } else go(emptyList())
        }
    }

    private fun tutorExtra(slot: Int, lines: List<Pair<String, Region>>): String {
        val host = tutor ?: return ""
        val pageText = (lines.map { it.first } + textOnPage(slot).getOrDefault(emptyList()).map { it.text }).joinToString("\n")
        val lectures = runCatching { host.lectures().list(notebook.id) }.getOrDefault(emptyList())
        val passages = if (lectures.isEmpty()) "" else kr.penlens.tutor.LectureText.passagesFor(pageText, lectures)
        return listOf(
            kr.penlens.tutor.TutorPrefs.pictureLine(TutorChoices.picture(context)),
            passages.takeIf { it.isNotBlank() }?.let { "Lecture transcript passages for this page:\n$it" }.orEmpty(),
        ).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private fun findTutorQuote(slot: Int, line: Region, quote: String, found: (Region?) -> Unit) {
        if (notebook.kind != Kind.PDF || isDisposed) { found(null); return }
        val token = tutorToken
        val alive = { tutorToken === token && !isDisposed }
        var hit: Region? = null
        val h = line.bottom - line.top
        pdf.search(notebook.id, listOf(slot), quote, alive, { _, boxes ->
            if (hit == null) hit = boxes.filter { b ->
                val y = (b.top + b.bottom) / 2f
                y >= line.top - h * .5f && y <= line.bottom + h * .5f
            }.minByOrNull { it.left }
        }) { if (alive()) found(hit) }
    }

    private val pageNotes by lazy { kr.penlens.storage.PageNotes(context) }
    private fun readPageNotes() = runCatching { pageNotes.read(notebook.id) }.getOrDefault(emptyList())

    private val notesLayerLazy = lazy {
        PageNotesLayer(ui, object : PageNotesLayer.Host {
            override fun pageRect(slot: Int): RectF? = if (::paper.isInitialized && !isDisposed) paper.rectOf(slot) else null
            override fun slotAt(y: Float): Int? = if (!::paper.isInitialized || isDisposed) null
                else paper.visibleSlots().firstOrNull { s -> paper.rectOf(s)?.let { y >= it.top && y <= it.bottom } == true }
            override fun save(notes: List<kr.penlens.storage.PageNote>): Boolean =
                runCatching { pageNotes.save(notebook.id, notes) }
                    .onSuccess { thumbAdapters.forEach { it.notifyDataSetChanged() } }
                    .onFailure { toast(it.shown(context) ?: context.getString(R.string.ed2_note_save_failed)) }.isSuccess
            override fun removed(note: kr.penlens.storage.PageNote, undo: () -> Unit) = notice(context.getString(R.string.ed2_note_deleted), context.getString(R.string.ui_undo), undo)
        }).also { it.load(readPageNotes()) }
    }
    private val notesLayer by notesLayerLazy

    private fun addPageNote() {
        if (isDisposed) return
        popup?.dismiss()
        notesLayer.add(if (visibleSlot >= 0) visibleSlot else notebook.page)
    }

    private fun goToPageNote(n: kr.penlens.storage.PageNote) {
        if (!::paper.isInitialized) return
        paper.showSlot(n.slot, Point(.5f, n.y))
        refreshThumbs()
        paper.post { if (!isDisposed) { notesLayer.place(); notesLayer.open(n.id) } }
    }

    private var zoomLabel: TextView? = null
    private val zoomHide = Runnable { zoomLabel?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction { zoomLabel?.visibility = View.GONE } }

    private fun zoomChip(): View = with(ui) {
        val label = text("", 13, Palette.ink, true).apply {
            gravity = Gravity.CENTER
            background = shape(Palette.glass(0xF2), 17, Palette.border)
            pad(this, 12, 0)
            elevation = dp(3).toFloat()
            visibility = View.GONE
            contentDescription = context.getString(R.string.ui_zoom_level_tap_to_change)
            setOnClickListener { zoomMenu(this) }
        }
        FloatPosition(label, "zoom").bind(label)
        zoomLabel = label
        label
    }

    private fun flashZoom(zoom: Float) {
        val z = zoomLabel ?: return
        z.text = (if (inkInput.zoomLock) context.getString(R.string.ui_locked) else "") + "${(zoom * 100 + .5f).toInt()}%"
        z.visibility = View.VISIBLE; z.alpha = 1f
        z.removeCallbacks(zoomHide); z.postDelayed(zoomHide, 2600)
    }

    private fun zoomMenu(anchor: View) {
        anchor.removeCallbacks(zoomHide)
        val now = (paper.zoom * 100).roundToInt()
        ui.menuCard(anchor, listOf(
            listOf(MenuEntry(context.getString(R.string.zoom_fit), chosen = now == 100) { paper.fitPage(); flashZoom(paper.zoom) }) +
                listOf(50, 75, 150, 200, 300, 400).map { pct -> MenuEntry("$pct%", chosen = now == pct) { paper.zoomTo(pct / 100f) } },
            listOf(MenuEntry(context.getString(R.string.zoom_lock), checked = inkInput.zoomLock) {
                inkInput.zoomLock = !inkInput.zoomLock
                toast(if (inkInput.zoomLock) context.getString(R.string.zoom_lock_on) else context.getString(R.string.zoom_lock_off))
                flashZoom(paper.zoom)
            }),
        ), width = 232).setOnDismissListener { anchor.postDelayed(zoomHide, 1800) }
    }

    private fun undo() {
        if (readMode) return
        val before = notebook.page
        val slot = editor.undo() ?: return
        afterHistory(before, slot)
    }

    private fun redo() {
        if (readMode) return
        val before = notebook.page
        val slot = editor.redo() ?: return
        afterHistory(before, slot)
    }

    private fun afterHistory(before: Int, slot: Int) {
        if (!::paper.isInitialized) return
        val pages = (editor.touched + slot).distinct()
        pages.forEach { paper.pageChanged(it) }
        if (slot != before) { paper.scrollToSlot(slot); focused(slot) }
        pages.forEach { pageEdited(it) }
    }

    fun key(code: Int, event: KeyEvent): Boolean {
        if (!event.isCtrlPressed || !::paper.isInitialized) return false
        if (textEditor.active && (code == KeyEvent.KEYCODE_Z || code == KeyEvent.KEYCODE_Y)) {
            if (code == KeyEvent.KEYCODE_Y || event.isShiftPressed) textEditor.redo() else textEditor.undo()
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_V -> {
                if (readMode || textEditor.typingOpen || (context as? android.app.Activity)?.currentFocus is EditText) return false
                if (event.repeatCount == 0) {
                    val held = textEditor.heldBlock()
                    if (code == KeyEvent.KEYCODE_V) paste()
                    else if (held != null || paper.hasSelection) copySelection(code == KeyEvent.KEYCODE_X, held)
                    else return false
                }
            }
            KeyEvent.KEYCODE_Z -> if (event.isShiftPressed) redo() else undo()
            KeyEvent.KEYCODE_Y -> redo()
            KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> paper.zoomBy(1.2f)
            KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> paper.zoomBy(1 / 1.2f)
            KeyEvent.KEYCODE_0 -> paper.fitPage()
            KeyEvent.KEYCODE_F -> showSearch(true)
            else -> return false
        }
        return true
    }

    private fun showSearch(on: Boolean, query: String? = null) {
        if (isDisposed) return
        popup?.dismiss()
        val start = { if (query != null) search.find(query) else search.focus() }
        if (on && fullScreen) { fullScreen = false; searching = true; redraw(); headerBox?.post { start() }; return }
        if (searching == on) { if (on) start(); return }
        searching = on
        if (!on) { search.stop(); noticeBar?.visibility = View.GONE }
        val box = headerBox ?: run { redraw(); return }
        box.removeAllViews()
        box.addView(if (on) search.bar() else header(), FrameLayout.LayoutParams(FILL, FILL))
        if (on) start() else paper.requestFocus()
    }

    private fun refreshHeader() {
        if (isDisposed || searching) return
        val box = headerBox ?: return
        box.removeAllViews()
        box.addView(header(), FrameLayout.LayoutParams(FILL, FILL))
    }

    fun back(): Boolean {
        if (tutorLazy.isInitialized() && tutorLayer.isOpen) { tutorLayer.close(); return true }
        if (textEditor.active) { textEditor.commit(); return true }
        if (notesLayerLazy.isInitialized() && notesLayer.close()) return true
        if (searching) { showSearch(false); return true }
        return false
    }

    private fun moreMenu(anchor: View) {
        val recordingCompact = compactHeader && recordingSince() != null
        ui.menuCard(anchor, listOf(
            listOfNotNull(
                MenuEntry(context.getString(R.string.library_search), R.drawable.ic_search) { showSearch(true) },
                if (recordingCompact) MenuEntry(context.getString(R.string.editor_bookmark), R.drawable.ic_bookmark,
                    checked = (if (visibleSlot >= 0) visibleSlot else notebook.page) in bookmarks()) { toggleBookmark() } else null,
                MenuEntry(context.getString(R.string.ed2_bookmarks_and_notes), R.drawable.ic_bookmark) { bookmarkList(anchor) },
                MenuEntry(context.getString(R.string.ed2_add_page_note), R.drawable.ic_sticky_note) { addPageNote() },
                MenuEntry(context.getString(R.string.menu_pages), R.drawable.ic_layout_grid) { pageOverview() },
                MenuEntry(context.getString(R.string.menu_page_settings), R.drawable.ic_settings2) { pageSettings() },
            ),
            listOfNotNull(
                MenuEntry(context.getString(R.string.tool_fullscreen), R.drawable.ic_maximize) { fullScreen = true; popup?.dismiss(); redraw() },
                if (tutor?.on() == true) MenuEntry(context.getString(R.string.tutor_show_icon), R.drawable.ic_graduation_cap,
                    checked = TutorChoices.showIcon(context)) {
                    tutorLayer.setIconVisible(!TutorChoices.showIcon(context))
                } else null,
                if (compactHeader) MenuEntry(context.getString(R.string.editor_read), R.drawable.ic_book_open, checked = readMode) { toggleRead() } else null,
                if (compactHeader && translateMode) MenuEntry(context.getString(R.string.ui_show_original), R.drawable.ic_languages) { toggleTranslate() } else null,
                if (recordingCompact) MenuEntry(context.getString(if (chatOpen) R.string.panel_close else R.string.panel_open),
                    R.drawable.ic_sparkles) { toggleChat() } else null,
                if (ui.wide) MenuEntry(context.getString(R.string.menu_show_rail), R.drawable.ic_panel_left, checked = railOpen) {
                    toggleRail()
                } else null,
                noteColors?.takeIf { Palette.dark }?.let { (on, set) ->
                    MenuEntry(context.getString(R.string.menu_note_invert), R.drawable.ic_contrast, checked = on()) { set(!on()) }
                },
                MenuEntry(context.getString(R.string.tool_finger), R.drawable.ic_hand, checked = inkInput.fingerDrawing) {
                    inkInput.fingerDrawing = !inkInput.fingerDrawing
                    toast(if (inkInput.fingerDrawing) context.getString(R.string.finger_on) else context.getString(R.string.finger_off))
                    refreshToggles()
                },
                MenuEntry(context.getString(R.string.tool_lock), R.drawable.ic_lock, checked = inkInput.zoomLock) {
                    inkInput.zoomLock = !inkInput.zoomLock
                    toast(if (inkInput.zoomLock) context.getString(R.string.lock_on) else context.getString(R.string.lock_off))
                    refreshToggles()
                },
                MenuEntry(context.getString(R.string.tool_edit), R.drawable.ic_toolbar_edit) { openToolbarEditor() },
            ),
            listOf(
                MenuEntry(context.getString(R.string.library_chats), R.drawable.ic_history, run = ::conversations),
                MenuEntry(context.getString(R.string.library_artifacts), R.drawable.ic_app_window, run = browseNoteArtifacts),
                MenuEntry(context.getString(R.string.menu_media), R.drawable.ic_paperclip, run = media),
            ),
        ), icons = listOf(
            MenuEntry(context.getString(R.string.menu_save_pdf), R.drawable.ic_file_down) { textEditor.commit(exportPdf) },
            MenuEntry(context.getString(R.string.library_sel_share), R.drawable.ic_share) { textEditor.commit(share) },
            MenuEntry(context.getString(R.string.menu_print), R.drawable.ic_printer) { textEditor.commit(print) },
            MenuEntry(context.getString(R.string.library_settings), R.drawable.ic_settings, run = openSettings),
        ))
    }

    private fun insertMenu(anchor: View) {
        val recording = recordingSince() != null
        ui.menuCard(anchor, listOf(
            listOfNotNull(MenuEntry(if (recording) context.getString(R.string.insert_stop_record) else context.getString(R.string.insert_record), R.drawable.ic_mic, danger = recording) { record() },
                dictation?.let { live -> MenuEntry(context.getString(R.string.insert_dictation), R.drawable.ic_captions, checked = live.running(LiveListening.Use.DICTATION)) { toggleDictation() } },
                dictation?.let { MenuEntry(context.getString(R.string.review_menu), R.drawable.ic_book_open) { openVocabulary() } }),
            listOf(
                MenuEntry(context.getString(R.string.insert_image), R.drawable.ic_image) { pickImage(ImagePick.GALLERY) },
                MenuEntry(context.getString(R.string.insert_camera), R.drawable.ic_camera) { pickImage(ImagePick.CAMERA) },
                MenuEntry(context.getString(R.string.insert_textbox), R.drawable.ic_text_box) { insertTextBox() },
                MenuEntry(context.getString(R.string.math_open), R.drawable.ic_sigma, enabled = !readMode) { openMath() },
                MenuEntry(context.getString(R.string.calc_open), R.drawable.ic_calculator) { openCalculator() },
                MenuEntry(context.getString(R.string.library_artifacts), R.drawable.ic_app_window) { pickArtifact { picture -> place({}) { picture } } },
                MenuEntry(context.getString(R.string.insert_file), R.drawable.ic_paperclip) { attach() },
            ),
            listOf(MenuEntry(context.getString(R.string.menu_add_page), R.drawable.ic_file_plus, enabled = !pageEditBusy, more = true) { anchor.post { addPageMenu(anchor) } }),
        ), width = 240)
    }

    private fun aiMenu(anchor: View) {
        ui.menuCard(anchor, listOf(
            listOf(
                if (chatOpen) MenuEntry(context.getString(R.string.ai_menu_close), R.drawable.ic_x) { closeChat() }
                else MenuEntry(context.getString(R.string.ai_menu_open), R.drawable.ic_message_square) { openChat() },
                MenuEntry(context.getString(R.string.ai_menu_range), R.drawable.ic_scan_text) { setTool(Tool.SELECT) },
            ),
            listOfNotNull(
                MenuEntry(context.getString(R.string.ai_menu_translate), R.drawable.ic_languages, checked = translateMode) { toggleTranslate() },
                if (translateMode) MenuEntry(context.getString(R.string.ai_menu_translation_text), R.drawable.ic_file_text) {
                    val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
                    if (translated[slot].isNullOrEmpty()) toast(context.getString(R.string.ui_no_translation_for_this_page_yet))
                    else { translationOpen = true; paintTranslationCard() }
                } else null,
                MenuEntry(context.getString(R.string.ai_translation_settings), R.drawable.ic_settings2) {
                    translateSetup(connectedProviders(), context.getString(R.string.ai_translation_settings), null)
                },
            ),
            listOf(
                MenuEntry(context.getString(R.string.range_ink), R.drawable.ic_type) { recognizeInk() },
                MenuEntry(context.getString(R.string.ai_menu_ocr), R.drawable.ic_scan_line, enabled = !ocrBusy) { recognizeRegion(wholePage) },
                MenuEntry(context.getString(R.string.ai_menu_assist), if (AiMark.toolbarOnly) 0 else R.drawable.ic_wand_sparkles) { openNoteAssist() },
            ),
            listOf(MenuEntry(context.getString(R.string.lecture_text_menu), R.drawable.ic_captions) { lectureTexts() }),
        ), width = 288)
    }

    private fun lectureTexts() {
        val store = tutor?.lectures() ?: return
        val files = runCatching { store.list(notebook.id) }.getOrDefault(emptyList())
        val box = ui.stack()
        lateinit var dialog: PenDialog
        if (files.isEmpty()) ui.add(box, ui.text(context.getString(R.string.lecture_text_empty), 14, Palette.muted).apply {
            setLineSpacing(ui.dp(2).toFloat(), 1f)
        }, FILL, WRAP)
        files.sortedBy { it.importedAt }.forEach { file ->
            val line = ui.row()
            val words = ui.stack()
            ui.add(words, ui.text(file.name, 15, Palette.ink).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, FILL, WRAP)
            val timed = file.lines.any { it.startMs != null }
            ui.add(words, ui.text(context.getString(if (timed) R.string.lecture_text_lines_timed else R.string.lecture_text_lines, file.lines.size), 12, Palette.muted), FILL, WRAP, top = 2)
            ui.add(line, words, 0, WRAP, 1f)
            ui.add(line, ui.icon(R.drawable.ic_trash_2, context.getString(R.string.lecture_text_remove, file.name), tint = Palette.muted) {
                runCatching { store.remove(notebook.id, file.id) }.onFailure { toast(it.shown(context).orEmpty()) }
                dialog.dismiss(); lectureTexts()
            }, 40, 40)
            ui.add(box, line, FILL, WRAP, bottom = 6)
        }
        dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.lecture_text_title))
            .setMessage(context.getString(R.string.lecture_text_about)).setView(box).setWidth(440)
            .setPositiveButton(context.getString(R.string.lecture_text_add)) { _, _ -> addLectureText() }
            .setNegativeButton(context.getString(R.string.c_close), null).show()
    }

    private fun addLectureText() {
        val activity = context as? MainActivity ?: return
        activity.openOne(arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream")) { uri ->
            if (uri == null || isDisposed) return@openOne
            val store = tutor?.lectures() ?: return@openOne
            val book = notebook.id
            val resolver = context.contentResolver
            Thread {
                val result = runCatching {
                    val name = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "lecture.txt"
                    val bytes = resolver.openInputStream(uri)?.use { input -> input.readNBytes(LECTURE_TEXT_MAX + 1) } ?: ByteArray(0)
                    require(bytes.size <= LECTURE_TEXT_MAX) { context.getString(R.string.lecture_text_too_big) }
                    store.add(book, name, bytes)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (isDisposed) return@post
                    result.fold({ file ->
                        if (file.lines.isEmpty()) toast(context.getString(R.string.lecture_text_nothing))
                        else toast(context.getString(R.string.lecture_text_added, file.name, file.lines.size))
                        lectureTexts()
                    }, { toast(it.shown(context) ?: context.getString(R.string.lecture_text_nothing)) })
                }
            }.start()
        }
    }

    private fun pageSettings() = with(ui) {
        val col = stack().apply { pad(this, 22, 18, 22, 8) }
        add(col, text(context.getString(R.string.menu_page_settings), 20, bold = true), FILL, 30, bottom = 14)
        add(col, text(context.getString(R.string.psettings_turn), 13, Palette.muted, true), FILL, 22, bottom = 2)
        val single = paper.layoutMode == PaperView.Layout.SINGLE
        val group = android.widget.RadioGroup(context)
        val vertical = android.widget.RadioButton(context).apply { text = context.getString(R.string.psettings_vertical); textSize = 16f; id = View.generateViewId() }
        val horizontal = android.widget.RadioButton(context).apply { text = context.getString(R.string.psettings_horizontal); textSize = 16f; id = View.generateViewId() }
        group.addView(vertical, android.widget.RadioGroup.LayoutParams(FILL, dp(48)))
        group.addView(horizontal, android.widget.RadioGroup.LayoutParams(FILL, dp(48)))
        group.check(if (single) horizontal.id else vertical.id)
        group.setOnCheckedChangeListener { _, id ->
            val toSingle = id == horizontal.id
            val layout = if (toSingle) kr.penlens.domain.NoteLayout.SINGLE else kr.penlens.domain.NoteLayout.CONTINUOUS
            runCatching { kr.penlens.storage.NotePaper(context).saveLayout(notebook, layout) }
                .onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_change_the_note_style)) }
            paper.layoutMode = if (toSingle) PaperView.Layout.SINGLE else PaperView.Layout.CONTINUOUS
        }
        add(col, group, FILL, WRAP)
        if (notebook.kind == Kind.NOTE) {
            dots(col, 8, 8, 0)
            add(col, text(context.getString(R.string.psettings_paper), 13, Palette.muted, true), FILL, 22, bottom = 4)
            val shape = row()
            add(shape, button(context.getString(R.string.note_style_value, context.templateName(template)), R.drawable.ic_notebook_text, "outline", 14) { dialog?.dismiss(); chooseTemplate() }, 0, 44, 1f, right = 8)
            add(shape, button(context.getString(R.string.note_orientation_value, context.getString(if (paperSize() == kr.penlens.domain.PaperSize.LANDSCAPE) R.string.paper_landscape else R.string.paper_portrait)), R.drawable.ic_rotate_ccw, "outline", 14) { dialog?.dismiss(); choosePaperSize() }, 0, 44, 1f)
            add(col, shape, FILL, 44, bottom = 6)
            dots(col, 8, 8, 0)
            add(col, text(context.getString(R.string.psettings_bg), 13, Palette.muted, true), FILL, 22, bottom = 6)
            val swatches = row()
            kr.penlens.storage.NotePaper.COLORS.forEach { color ->
                val chosen = color == paperColor
                val dot = object : View(context) {
                    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val r = minOf(width, height) / 2f
                        p.style = android.graphics.Paint.Style.FILL; p.color = color
                        canvas.drawCircle(width / 2f, height / 2f, r - dp(4), p)
                        p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = dp(if (chosen) 2 else 1).toFloat()
                        p.color = if (chosen) Palette.accent else Palette.border
                        canvas.drawCircle(width / 2f, height / 2f, r - dp(if (chosen) 1 else 4), p)
                    }
                }.apply {
                    contentDescription = if (color == kr.penlens.storage.NotePaper.WHITE) context.getString(R.string.ui_white_background) else context.getString(R.string.psettings_bg)
                    setOnClickListener { dialog?.dismiss(); setPaperColor(color) }
                }
                add(swatches, dot, 40, 40, right = 4)
            }
            add(col, swatches, FILL, 44, bottom = 6)
        }
        dialog = PenDialog.Builder(context).setView(col).setPositiveButton(context.getString(R.string.c_close), null).show()
    }
    private var dialog: PenDialog? = null

    private fun turnsSideways(): Boolean =
        runCatching { kr.penlens.storage.NotePaper(context).layout(notebook) }.getOrNull()
            ?.let { it == kr.penlens.domain.NoteLayout.SINGLE } ?: inkInput.singlePage

    private fun readPaperColor(): Int = if (notebook.kind != Kind.NOTE) kr.penlens.storage.NotePaper.WHITE
        else runCatching { kr.penlens.storage.NotePaper(context).color(notebook) }.getOrDefault(kr.penlens.storage.NotePaper.WHITE)

    private fun setPaperColor(color: Int) {
        if (notebook.kind != Kind.NOTE || color == paperColor) return
        runCatching { kr.penlens.storage.NotePaper(context).saveColor(notebook, color) }
            .onSuccess {
                paperColor = color; clearThumbs()
                paper.reload(); refreshThumbs()
            }.onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_change_the_background_color)) }
    }

    private fun renameNote() {
        val input = EditText(context).apply {
            setText(notebook.title); selectAll(); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = ui.stack().apply { ui.pad(this, 20, 6) }
        ui.add(box, input, FILL, WRAP)
        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.c_rename)).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.c_save), null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isEmpty() || name.length > 120) { input.error = context.getString(R.string.ui_enter_a_name_between_1_and_120_characters); return@setOnClickListener }
            dialog.dismiss()
            rename(name)
            redraw()
        }
    }

    private fun chooseTemplate() {
        if (isDisposed || notebook.kind != Kind.NOTE) return
        templateDialog(ui, context.getString(R.string.psettings_template), template, aspectOf(notebook.page), false, context.getString(R.string.ui_apply)) { picked, sameForNew, _ ->
            if (sameForNew) inkInput.newNoteTemplate = picked.name
            if (picked == template) return@templateDialog
            setTemplate(picked) { result ->
                if (!isDisposed) result.onSuccess {
                    template = picked; clearThumbs()
                    paper.reload(); refreshThumbs()
                }.onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_change_the_note_style)) }
            }
        }
    }

    private fun choosePaperSize() {
        val current = paperSize()
        val sizes = PaperSize.entries
        PenDialog.Builder(context).setTitle(context.getString(R.string.ui_paper_orientation))
            .setSingleChoiceItems(sizes.map { context.getString(if (it == kr.penlens.domain.PaperSize.LANDSCAPE) R.string.paper_landscape else R.string.paper_portrait) }.toTypedArray(), sizes.indexOf(current)) { dialog, which ->
                dialog.dismiss()
                val next = sizes[which]
                if (next == current) return@setSingleChoiceItems
                val written = slotOrder.any { inkOnPage(it).isNotEmpty() || textOnPage(it).getOrDefault(emptyList()).isNotEmpty() }
                if (written) { toast(context.getString(R.string.ui_select_an_orientation_in_a_new_note_before_writing)); return@setSingleChoiceItems }
                setPaperSize(next) { result ->
                    if (!isDisposed) result.onSuccess {
                        clearThumbs()
                        paper.reload(); refreshThumbs()
                    }.onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_change_the_paper_orientation)) }
                }
            }.setNegativeButton(context.getString(R.string.c_close), null).show()
    }

    private fun clearThumbs() {
        thumbs.evictAll()
        thumbLoading.clear()
    }

    private fun requestThumb(slot: Int, widthPx: Int, into: ImageView) {
        if (into.tag != slot) into.setImageDrawable(null)
        into.tag = slot
        thumbViews[into] = widthPx
        val cached = thumbs.get(slot)
        if (cached != null) {
            into.setImageBitmap(cached)
            if (cached.width >= widthPx) return
        }
        val key = slot to widthPx
        if (key in thumbLoading) return
        val request = Any()
        thumbLoading[key] = request
        thumbnail(slot, widthPx) { bitmap ->
            if (thumbLoading[key] !== request || isDisposed) return@thumbnail
            thumbLoading.remove(key)
            if (bitmap == null) return@thumbnail
            if ((thumbs.get(slot)?.width ?: 0) <= bitmap.width) thumbs.put(slot, bitmap)
            for ((view, width) in thumbViews) {
                if (view.tag == slot && width == widthPx) view.setImageBitmap(bitmap)
            }
        }
    }

    private fun refreshThumbs() {
        thumbAdapters.forEach { it.notifyDataSetChanged() }
    }

    private fun thumbTile(withNumber: Boolean = true): LinearLayout = with(ui) {
        stack().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            pad(this, 6, 6)
            add(this, ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = shape(Palette.paper, 4, Palette.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FILL, 0, 1f)
            if (withNumber) add(this, text("", 12, Palette.muted, true).apply { gravity = Gravity.CENTER }, FILL, 20)
        }
    }

    private inner class PageAdapter(private val thumbWidthDp: Int) : BaseAdapter() {
        override fun getCount() = slotOrder.size
        override fun getItem(position: Int) = slotOrder[position]
        override fun getItemId(position: Int) = slotOrder[position].toLong()
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val slot = slotOrder[position]
            val aspect = aspectOf(slot).takeIf { it.isFinite() && it > 0f } ?: 1f
            val h = (thumbWidthDp / aspect).toInt() + 34
            val tile = (convertView as? LinearLayout) ?: thumbTile()
            tile.layoutParams = android.widget.AbsListView.LayoutParams(FILL, ui.dp(h))
            val chosen = slot == (visibleSlot.takeIf { it >= 0 } ?: notebook.page)
            tile.background = if (chosen) ui.shape(Palette.active, 10, if (Palette.dark) Palette.accentA(0x99) else 0xFFB8C5EB.toInt()) else null
            tile.contentDescription = context.getString(R.string.page_number, position + 1)
            requestThumb(slot, ui.dp(thumbWidthDp), tile.getChildAt(0) as ImageView)
            (tile.getChildAt(1) as TextView).apply {
                text = "${position + 1}"
                setTextColor(if (chosen) Palette.accent else Palette.muted)
                val marked = slot in bookmarks()
                val ribbon = if (marked) context.getDrawable(R.drawable.ic_bookmark_filled)?.mutate()?.apply {
                    setTint(Palette.accent); setBounds(0, 0, ui.dp(12), ui.dp(12))
                } else null
                setCompoundDrawablesRelative(null, null, ribbon, null)
                compoundDrawablePadding = ui.dp(2)
                tile.contentDescription = if (marked) context.getString(R.string.page_open_named, position + 1) else context.getString(R.string.page_number, position + 1)
            }
            return tile
        }
    }

    private fun pageRail() = with(ui) {
        val col = stack().apply { setBackgroundColor(Palette.neutral) }
        val adapter = PageAdapter(RAIL_THUMB)
        thumbAdapters += adapter
        val list = ListView(context).apply {
            dividerHeight = 0
            this.adapter = adapter
            setOnItemClickListener { _, _, index, _ -> railTapped = android.os.SystemClock.uptimeMillis(); slotOrder.getOrNull(index)?.let(::goToSlot) }
            setOnItemLongClickListener { _, view, index, _ ->
                slotOrder.getOrNull(index)?.let { pageActions(view, it) }; true
            }
            setSelection((displayNumber(notebook.page) - 2).coerceAtLeast(0))
        }
        rail = list
        add(col, list, FILL, 0, 1f)
        val adder = icon(R.drawable.ic_file_plus, context.getString(R.string.ui_add_page)) {}
        adder.setOnClickListener { addPageMenu(adder, atEnd = true) }
        add(col, adder, FILL, 44, bottom = 4)
        col
    }

    fun showRecordPage(slot: Int) {
        if (slot in slotOrder) goToSlot(slot) else toast(context.getString(R.string.ui_this_page_was_deleted))
    }

    private fun toggleRail() {
        railOpen = !railOpen; viewPrefs.edit().putBoolean("rail", railOpen).apply(); redraw()
    }

    private fun followRail(slot: Int) {
        val list = rail ?: return
        (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
        val index = slotOrder.indexOf(slot)
        if (index < 0 || android.os.SystemClock.uptimeMillis() - railTapped < 600) return
        val aspect = aspectOf(slot).takeIf { it.isFinite() && it > 0f } ?: 1f
        val tile = ui.dp((RAIL_THUMB / aspect).toInt() + 34)
        val top = ((list.height - tile) / 2).coerceAtLeast(0)
        if (Motion.ms(200) == 0L) list.setSelectionFromTop(index, top) else list.smoothScrollToPositionFromTop(index, top, 200)
    }

    private fun goToSlot(slot: Int) {
        if (!::paper.isInitialized) return
        paper.showSlot(slot)
        refreshThumbs()
    }

    private fun pageOverview() = with(ui) {
        val dlg = object : android.app.Dialog(context, android.R.style.Theme_DeviceDefault_Light_NoActionBar) {
            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                super.onCreate(savedInstanceState)
                window?.let { w ->
                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Palette.bg))
                    w.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT)
                    @Suppress("DEPRECATION")
                    w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
            }
        }
        val col = stack().apply { setBackgroundColor(Palette.bg); fitsSystemWindows = true }
        val note = notebook.kind == Kind.NOTE
        val picked = linkedSetOf<Int>()
        var picking = false
        val head = FrameLayout(context).apply { setBackgroundColor(Palette.paper) }
        val browse = row().apply { pad(this, 6, 0, 12, 0) }
        add(browse, icon(R.drawable.ic_arrow_left, context.getString(R.string.c_close)) { dlg.dismiss() }, 44, 44)
        val title = text("", 18, bold = true)
        add(browse, title, 0, 44, 1f, left = 4)
        val number = EditText(context).apply {
            hint = context.getString(R.string.pm_number); inputType = InputType.TYPE_CLASS_NUMBER; isSingleLine = true; textSize = 15f
            gravity = Gravity.CENTER; background = shape(Palette.neutral, 12, Palette.border); pad(this, 8, 0)
            contentDescription = context.getString(R.string.jump_number); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        fun jump(): Boolean {
            val n = number.text.toString().trim().toIntOrNull()
            if (n == null || n !in 1..slotOrder.size) { number.error = context.getString(R.string.page_range, slotOrder.size); return false }
            dlg.dismiss(); goToSlot(slotOrder[n - 1]); return true
        }
        number.setOnEditorActionListener { _, _, _ -> jump(); true }
        add(browse, number, 96, 44)
        add(browse, button(context.getString(R.string.c_go), style = "outline", size = 14) { jump() }, WRAP, 44, left = 6)
        val pickButton = button(context.getString(R.string.library_select), R.drawable.ic_square_check, "plain", 14) {}
        add(browse, pickButton, WRAP, 44, left = 6)
        val choose = row().apply { pad(this, 6, 0, 12, 0); visibility = View.GONE }
        add(choose, icon(R.drawable.ic_x, context.getString(R.string.pm_done)) {}.also { it.tag = "close" }, 44, 44)
        val count = text("", 18, bold = true)
        add(choose, count, 0, 44, 1f, left = 4)
        val all = button(context.getString(R.string.select_all), style = "plain", size = 14) {}
        val copy = button(context.getString(R.string.page_duplicate), R.drawable.ic_copy_plus, "outline", 14) {}
        val remove = button(context.getString(R.string.c_delete), R.drawable.ic_trash_2, "danger", 14) {}
        add(choose, all, WRAP, 44, left = 6)
        add(choose, copy, WRAP, 44, left = 6)
        if (note) add(choose, remove, WRAP, 44, left = 6)
        head.addView(browse, FrameLayout.LayoutParams(FILL, FILL))
        head.addView(choose, FrameLayout.LayoutParams(FILL, FILL))
        add(col, head, FILL, 56)
        line(col)
        val columns = (context.resources.configuration.screenWidthDp / 190).coerceIn(3, 7)
        val width = (context.resources.configuration.screenWidthDp - 24) / columns - 16
        val grid = GridView(context)
        data class PageDrag(val source: Int, val slots: Set<Int>)
        lateinit var adapter: BaseAdapter
        fun retitle() {
            title.text = context.getString(R.string.page_manager_heading, displayNumber(notebook.page), slotOrder.size)
            picked.retainAll(slotOrder.toSet())
            count.text = if (picked.isEmpty()) context.getString(R.string.pm_select_pages) else context.resources.getQuantityString(R.plurals.selected_pages, picked.size, picked.size)
            all.text = if (picked.size == slotOrder.size) context.getString(R.string.pm_none) else context.getString(R.string.select_all)
            listOf(copy, remove).forEach { it.isEnabled = picked.isNotEmpty() && !pageEditBusy; it.alpha = if (it.isEnabled) 1f else .45f }
        }
        fun pick(on: Boolean) {
            picking = on
            if (!on) picked.clear()
            browse.visibility = if (on) View.GONE else View.VISIBLE
            choose.visibility = if (on) View.VISIBLE else View.GONE
            retitle(); adapter.notifyDataSetChanged()
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = slotOrder.size + if (!picking) 1 else 0
            override fun getItem(position: Int) = slotOrder.getOrNull(position) ?: -1
            override fun getItemId(position: Int) = (slotOrder.getOrNull(position) ?: -1).toLong()
            override fun hasStableIds() = true
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = with(ui) {
                val slot = slotOrder.getOrNull(position)
                val aspect = slot?.let { aspectOf(it).takeIf { a -> a.isFinite() && a > 0f } } ?: aspectOf(notebook.page)
                val h = (width / aspect).toInt()
                val cell = (convertView as? LinearLayout) ?: stack().apply { gravity = Gravity.CENTER_HORIZONTAL; pad(this, 4, 6) }
                val oldFrame = cell.getChildAt(0) as? FrameLayout
                val image = oldFrame?.getChildAt(0) as? ImageView ?: ImageView(context)
                oldFrame?.removeView(image)
                cell.removeAllViews()
                cell.foreground = null
                cell.setOnLongClickListener(null)
                cell.isLongClickable = false
                if (slot == null) {
                    cell.contentDescription = context.getString(R.string.menu_add_page)
                    cell.setOnClickListener { addPageMenu(cell, atEnd = true) }
                    add(cell, iconMark(R.drawable.ic_plus, Palette.muted).apply {
                        background = shape(Palette.paper, 8, Palette.border); scaleType = ImageView.ScaleType.CENTER
                        contentDescription = context.getString(R.string.menu_add_page)
                    }, FILL, h)
                    add(cell, View(context), FILL, 26)
                    return cell
                }
                val frame = FrameLayout(context)
                val here = slot == notebook.page
                val on = slot in picked
                image.apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = shape(Palette.paper, 8).apply {
                        setStroke(dp(if (here || on) 2 else 1), if (here || on) Palette.accent else Palette.border)
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                frame.addView(image, FrameLayout.LayoutParams(FILL, FILL))
                if (picking) {
                    frame.addView(iconMark(if (on) R.drawable.ic_square_check else R.drawable.ic_square,
                        if (on) Palette.accent else Palette.quiet).apply {
                        background = shape(Palette.glass(0xF2), 8); pad(this, 6, 6)
                    }, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.TOP or Gravity.START).apply { topMargin = dp(6); leftMargin = dp(6) })
                } else {
                    val more = icon(R.drawable.ic_ellipsis_vertical, context.getString(R.string.page_menu_at, position + 1)) {}
                    more.background = android.graphics.drawable.InsetDrawable(shape(Palette.glass(0xE6), 17, Palette.border), dp(7))
                    more.setOnClickListener { pageActions(more, slot) }
                    frame.addView(more, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END))
                }
                add(cell, frame, FILL, h)
                add(cell, text("${position + 1}", 14, if (here) Palette.accent else Palette.muted, true).apply {
                    gravity = Gravity.CENTER }, FILL, 26)
                cell.contentDescription = context.getString(R.string.page_number, position + 1) + (if (here) context.getString(R.string.ui_current_page) else "") + (if (picking) if (on) context.getString(R.string.ui_selected) else context.getString(R.string.ui_not_selected) else "")
                cell.setOnClickListener {
                    if (picking) {
                        if (!picked.remove(slot)) picked += slot
                        retitle(); notifyDataSetChanged()
                    } else { dlg.dismiss(); goToSlot(slot) }
                }
                cell.setOnLongClickListener {
                    if (slot !in picked) picked.clear()
                    picked += slot
                    val drag = PageDrag(slot, picked.toSet())
                    cell.startDragAndDrop(null, View.DragShadowBuilder(cell), drag, 0)
                    pick(true)
                    true
                }
                requestThumb(slot, dp(width), image)
                return cell
            }
        }
        thumbAdapters += adapter
        retitle()
        pickButton.setOnClickListener { pick(true) }
        choose.findViewWithTag<View>("close").setOnClickListener { pick(false) }
        all.setOnClickListener {
            if (picked.size == slotOrder.size) picked.clear() else picked.addAll(slotOrder)
            retitle(); adapter.notifyDataSetChanged()
        }
        copy.setOnClickListener {
            val chosen = slotOrder.filter { it in picked }
            duplicatePages(chosen) { pick(false) }
        }
        remove.setOnClickListener {
            val chosen = slotOrder.filter { it in picked }
            deletePages(chosen) { pick(false) }
        }
        grid.apply {
            numColumns = columns; verticalSpacing = dp(10); horizontalSpacing = dp(12)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH; clipToPadding = false
            setPadding(dp(12), dp(12), dp(12), dp(24))
            this.adapter = adapter
            selector = android.graphics.drawable.ColorDrawable(0)
            var over: View? = null
            var after = false
            var scrollDirection = 0
            fun dropCell(x: Float, y: Float): View? {
                val position = pointToPosition(x.toInt(), y.toInt())
                if (position >= 0) return getChildAt(position - firstVisiblePosition)
                return (0 until childCount).map(::getChildAt).minByOrNull { child ->
                    val dx = maxOf(child.left - x, x - child.right, 0f)
                    val dy = maxOf(child.top - y, y - child.bottom, 0f)
                    dx * dx + dy * dy
                }
            }
            setOnDragListener { _, event ->
                val drag = event.localState as? PageDrag ?: return@setOnDragListener false
                when (event.action) {
                    DragEvent.ACTION_DRAG_LOCATION, DragEvent.ACTION_DROP -> {
                        val cell = dropCell(event.x, event.y)
                        val index = cell?.let { firstVisiblePosition + indexOfChild(it) } ?: -1
                        val target = cell?.takeIf { slotOrder.getOrNull(index)?.let { it !in drag.slots } == true }
                        val right = target != null && event.x >= (target.left + target.right) / 2f
                        if (target !== over || right != after) {
                            over?.foreground = null
                            over = target
                            after = right
                            target?.foreground = android.graphics.drawable.LayerDrawable(arrayOf(
                                android.graphics.drawable.ColorDrawable(Palette.accent))).apply {
                                setLayerWidth(0, dp(4))
                                setLayerGravity(0, (if (right) Gravity.RIGHT else Gravity.LEFT) or Gravity.FILL_VERTICAL)
                            }
                        }
                        if (event.action == DragEvent.ACTION_DROP) {
                            if (target != null) {
                                val destination = slotOrder.take(index).count { it !in drag.slots } + if (right) 1 else 0
                                val move = if (drag.slots.size == 1) PageOperation.MOVE else PageOperation.MoveGroup(drag.slots)
                                changePages(move, destination, drag.source)
                            }
                            return@setOnDragListener true
                        }
                        val direction = when {
                            event.y < dp(42) -> -1
                            event.y > height - dp(42) -> 1
                            else -> 0
                        }
                        if (direction != scrollDirection) {
                            scrollDirection = direction
                            if (direction == 0) smoothScrollBy(0, 0)
                            else smoothScrollToPosition(if (direction < 0) 0 else grid.count - 1)
                        }
                    }
                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                        over?.foreground = null; over = null
                        if (scrollDirection != 0) smoothScrollBy(0, 0)
                        scrollDirection = 0
                    }
                }
                true
            }
        }
        val body = FrameLayout(context)
        body.addView(grid, FrameLayout.LayoutParams(FILL, FILL))
        val bar = row().apply {
            background = shape(Palette.toastA(0xF0), 12); elevation = dp(6).toFloat(); pad(this, 16, 0, 6, 0)
            gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
        }
        body.addView(bar, FrameLayout.LayoutParams(WRAP, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(24) })
        add(col, body, FILL, 0, 1f)
        val editorNotice = noticeBar
        noticeBar = bar
        pageManagerShown = { retitle(); adapter.notifyDataSetChanged() }
        dlg.setContentView(col)
        dlg.setOnDismissListener {
            thumbAdapters.remove(adapter)
            pageManagerShown = null
            bar.removeCallbacks(hideNotice)
            if (noticeBar === bar) noticeBar = editorNotice
        }
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dlg.show()
        grid.setSelection((displayNumber(notebook.page) - 1).coerceAtLeast(0))
    }

    private fun pageActions(anchor: View, slot: Int) {
        val position = slotOrder.indexOf(slot)
        fun go(run: () -> Unit) = run()
        ui.menuCard(anchor, listOfNotNull(
            listOf(
                MenuEntry(context.getString(R.string.page_after), R.drawable.ic_file_plus) { go { changePages(PageOperation.INSERT, position + 1, slot) } },
                MenuEntry(context.getString(R.string.page_before), R.drawable.ic_file_plus) { go { changePages(PageOperation.INSERT, position, slot) } },
                MenuEntry(context.getString(R.string.page_duplicate), R.drawable.ic_copy_plus) { go { changePages(PageOperation.DUPLICATE, position + 1, slot) } },
            ),
            listOf(
                MenuEntry(context.getString(R.string.page_earlier), R.drawable.ic_chevron_left, enabled = position > 0) { go { changePages(PageOperation.MOVE, position - 1, slot) } },
                MenuEntry(context.getString(R.string.page_later), R.drawable.ic_chevron_right, enabled = position < slotOrder.lastIndex) { go { changePages(PageOperation.MOVE, position + 1, slot) } },
                MenuEntry(context.getString(R.string.page_move_to), R.drawable.ic_arrow_down_up, enabled = slotOrder.size > 1) { go { movePageTo(slot) } },
            ),
            if (notebook.kind == Kind.NOTE) listOf(
                MenuEntry(context.getString(R.string.page_clear), R.drawable.ic_eraser) { go { clearPage(slot) } },
                MenuEntry(context.getString(R.string.page_delete), R.drawable.ic_trash_2, enabled = slotOrder.size > 1, danger = true) { go { deletePage(slot) } },
            ) else null,
        ), width = 248)
    }

    private fun clearPage(slot: Int) {
        goToSlot(slot)
        paper.post {
            if (isDisposed || notebook.page != slot) return@post
            if (editor.strokes.isEmpty()) { toast(context.getString(R.string.eraser_nothing)); return@post }
            editor.changeInk(emptyList()); paper.pageChanged(); pageEdited(slot)
            notice(context.getString(R.string.cleared_page_ink, displayNumber(slot)), context.getString(R.string.ui_undo)) { undo() }
        }
    }

    private fun deletePage(slot: Int) {
        if (pageEditBusy || isDisposed || notebook.kind != Kind.NOTE) return
        if (recordingSince() != null) { toast(context.getString(R.string.ui_finish_recording_before_changing_pages)); return }
        val position = slotOrder.indexOf(slot)
        val number = position + 1
        pageEditBusy = true
        paper.clearSelection(notify = false)
        hidePage(slot, null) { result ->
            if (isDisposed) return@hidePage
            pageEditBusy = false
            result.fold({ updated ->
                afterPageLayout(updated)
                notice(context.getString(R.string.removed_page_number, number), context.getString(R.string.ui_undo)) {
                    if (pageEditBusy || isDisposed) return@notice
                    pageEditBusy = true
                    hidePage(slot, position) { back ->
                        if (isDisposed) return@hidePage
                        pageEditBusy = false
                        back.fold({ afterPageLayout(it) }, { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_restore_the_page)) })
                    }
                }
            }, { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_delete_the_page)) })
        }
    }

    private fun deletePages(slots: List<Int>, done: () -> Unit) {
        if (pageEditBusy || isDisposed || notebook.kind != Kind.NOTE || slots.isEmpty()) return
        if (recordingSince() != null) { toast(context.getString(R.string.ui_finish_recording_before_changing_pages)); return }
        if (slotOrder.all { it in slots }) { toast(context.getString(R.string.ui_keep_at_least_one_page_in_the_note)); return }
        val removed = slots.map { it to slotOrder.indexOf(it) }.filter { it.second >= 0 }.sortedBy { it.second }
        pageEditBusy = true
        paper.clearSelection(notify = false)
        fun restore(i: Int) {
            if (i >= removed.size || isDisposed) { pageEditBusy = false; return }
            hidePage(removed[i].first, removed[i].second) { back ->
                if (isDisposed) return@hidePage
                back.fold({ afterPageLayout(it); restore(i + 1) }, { pageEditBusy = false; toast(it.shown(context) ?: context.getString(R.string.ui_could_not_restore_the_page)) })
            }
        }
        fun step(i: Int) {
            if (i >= removed.size) {
                pageEditBusy = false
                notice(context.getString(R.string.label_pages_deleted, removed.size), context.getString(R.string.ui_undo)) {
                    if (pageEditBusy || isDisposed) return@notice
                    pageEditBusy = true
                    restore(0)
                }
                done(); return
            }
            hidePage(removed[i].first, null) { result ->
                if (isDisposed) return@hidePage
                result.fold({ afterPageLayout(it); step(i + 1) }, {
                    pageEditBusy = false
                    toast(it.shown(context) ?: context.getString(R.string.ui_could_not_delete_the_page))
                    done()
                })
            }
        }
        step(0)
    }

    private fun duplicatePages(slots: List<Int>, done: () -> Unit) {
        if (isDisposed) return
        val slot = slots.firstOrNull() ?: run { done(); return }
        if (pageEditBusy) return
        if (recordingSince() != null) { toast(context.getString(R.string.ui_finish_recording_before_changing_pages)); return }
        val position = slotOrder.indexOf(slot)
        if (position < 0) { duplicatePages(slots.drop(1), done); return }
        if (slot != notebook.page) paper.showSlot(slot)
        pageEditBusy = true
        pageEdit(PageOperation.DUPLICATE, position + 1) { result ->
            if (isDisposed) return@pageEdit
            pageEditBusy = false
            result.fold({ afterPageLayout(it); duplicatePages(slots.drop(1), done) }, {
                toast(it.shown(context) ?: context.getString(R.string.ui_could_not_duplicate_the_page))
                done()
            })
        }
    }

    private var pageManagerShown: (() -> Unit)? = null

    private fun afterPageLayout(updated: Notebook) {
        slotOrder = displayOrder(updated)
        editor.replacePageMetadata(updated, slotOrder.toSet())
        currentAnchor = null
        paper.clearSelection(notify = false)
        paper.relayout()
        paper.showSlot(updated.page)
        focused(updated.page)
        refreshUndo()
        pageManagerShown?.invoke()
    }

    private fun movePageTo(slot: Int) {
        val max = slotOrder.size
        val entry = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; contentDescription = context.getString(R.string.ui_new_page_position)
            setText((slotOrder.indexOf(slot) + 1).toString()); selectAll()
        }
        val box = ui.stack().apply { ui.pad(this, 20, 6) }
        ui.add(box, entry, FILL, WRAP)
        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.page_choose_position, max)).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.ui_move), null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = entry.text.toString().toIntOrNull()
            if (n == null || n !in 1..max) entry.error = context.getString(R.string.ui_check_the_page_position)
            else { dialog.dismiss(); changePages(PageOperation.MOVE, n - 1, slot) }
        }
    }

    private fun addPageAfterCurrent() {
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        val position = slotOrder.indexOf(slot).takeIf { it >= 0 } ?: (slotOrder.size - 1)
        changePages(PageOperation.INSERT, position + 1, slot)
    }

    private fun appendPage() {
        changePages(PageOperation.INSERT, slotOrder.size, notebook.page)
    }

    private var pagesAfter: Int? = null

    private fun pagePosition(atEnd: Boolean): Int {
        if (atEnd) return slotOrder.size - 1
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        return slotOrder.indexOf(slot).takeIf { it >= 0 } ?: (slotOrder.size - 1)
    }

    private fun addPageMenu(anchor: View, atEnd: Boolean = false): android.widget.PopupWindow? {
        if (isDisposed) return null
        return ui.menuCard(anchor, listOf(listOfNotNull(
            MenuEntry(context.getString(R.string.paper_plain), R.drawable.ic_file_plus, enabled = !pageEditBusy) { if (atEnd) appendPage() else addPageAfterCurrent() },
            if (notebook.kind == Kind.NOTE) MenuEntry(context.getString(R.string.addpage_images), R.drawable.ic_image_plus, enabled = !pageEditBusy) {
                pagesAfter = pagePosition(atEnd); pickImage(ImagePick.PAGE_IMAGES)
            } else null,
            if (notebook.kind == Kind.NOTE) MenuEntry(context.getString(R.string.addpage_pdf), R.drawable.ic_file_text, enabled = !pageEditBusy) {
                pagesAfter = pagePosition(atEnd); pickImage(ImagePick.PAGE_PDF)
            } else null)), width = 220)
    }

    private fun pinned(host: FrameLayout, x: Float, y: Float, show: (View) -> android.widget.PopupWindow?) {
        if (isDisposed) return
        val pin = View(context)
        host.addView(pin, FrameLayout.LayoutParams(1, 1).apply { leftMargin = x.toInt(); topMargin = y.toInt() })
        pin.post {
            if (isDisposed || pin.parent == null) return@post
            val card = show(pin)
            if (card == null) host.removeView(pin) else card.setOnDismissListener { host.removeView(pin) }
        }
    }

    private class PageSource(val count: Int, val read: (Int) -> Bitmap?, val close: () -> Unit)

    fun insertPages(uris: List<android.net.Uri>, pdf: Boolean) {
        val after = pagesAfter ?: pagePosition(false)
        pagesAfter = null
        if (isDisposed || notebook.kind != Kind.NOTE || uris.isEmpty()) return
        if (pageEditBusy) { toast(context.getString(R.string.ui_updating_pages_try_again_in_a_moment)); return }
        if (readMode) toggleRead()
        val resolver = context.contentResolver
        pageEditBusy = true
        toast(if (pdf) context.getString(R.string.ui_inserting_pdf_pages) else context.getString(R.string.ui_inserting_images))
        io.execute {
            val source = runCatching { if (pdf) pdfSource(resolver, uris.first()) else imageSource(resolver, uris) }
            paper.post {
                pageEditBusy = false
                if (isDisposed) { source.getOrNull()?.let { s -> io.execute { runCatching { s.close() } } }; return@post }
                source.fold({ pagesFrom(it, 0, after, 0, 0) },
                    { toast(it.shownKnown(context) ?: context.getString(R.string.ui_could_not_read_the_file)) })
            }
        }
    }

    private fun imageSource(resolver: android.content.ContentResolver, uris: List<android.net.Uri>) = PageSource(uris.size, { i ->
        runCatching {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(resolver, uris[i])) { decoder, info, _ ->
                val w = info.size.width; val h = info.size.height
                val scale = kotlin.math.min(1f, 2400f / kotlin.math.max(w, h).coerceAtLeast(1))
                if (scale < 1f) decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }.getOrNull()
    }, {})

    private fun pdfSource(resolver: android.content.ContentResolver, uri: android.net.Uri): PageSource {
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw CodedIOException(ErrorCode.SYS_001, context.getString(R.string.ui_could_not_open_the_pdf))
        val renderer = try { android.graphics.pdf.PdfRenderer(fd) } catch (e: Exception) {
            fd.close()
            throw CodedIOException(ErrorCode.SYS_001, if (e is SecurityException) context.getString(R.string.label_cannot_insert_a_password_protected_pdf) else context.getString(R.string.ui_could_not_open_the_pdf))
        }
        val count = renderer.pageCount
        if (count !in 1..PDF_PAGE_LIMIT) {
            renderer.close(); fd.close()
            throw CodedIOException(ErrorCode.SYS_001, if (count == 0) context.getString(R.string.ui_the_pdf_has_no_pages) else context.getString(R.string.label_cannot_insert_a_pdf_with_more_than_pages, PDF_PAGE_LIMIT))
        }
        return PageSource(count, { i ->
            renderer.openPage(i).use { page ->
                val height = (1800f * page.height / page.width.coerceAtLeast(1)).toInt().coerceIn(1, 7200)
                Bitmap.createBitmap(1800, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap.setHasAlpha(false)
                }
            }
        }, { renderer.close(); fd.close() })
    }

    private fun fitPage(bitmap: Bitmap, aspect: Float): Region {
        val picture = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
        val w = if (picture >= aspect) 1f else picture / aspect
        val h = if (picture >= aspect) aspect / picture else 1f
        return Region((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
    }

    private fun pagesFrom(source: PageSource, index: Int, position: Int, added: Int, skipped: Int) {
        fun close() = io.execute { runCatching { source.close() } }
        fun finish(problem: Throwable?) {
            close()
            pageEditBusy = false
            when {
                problem != null -> toast(problem.shownKnown(context) ?: context.getString(R.string.ui_could_not_add_the_page))
                added == 0 -> toast(context.getString(R.string.ui_no_readable_images_found))
                skipped > 0 -> toast(context.getString(R.string.page_insert_skipped, added, skipped))
                else -> toast(context.getString(R.string.page_insert_count, position - added + 2, added))
            }
        }
        if (isDisposed) { close(); return }
        if (index >= source.count) { finish(null); return }
        pageEditBusy = true
        io.execute {
            val bitmap = runCatching { source.read(index) }.getOrNull()
            paper.post {
                if (isDisposed) { bitmap?.recycle(); close(); return@post }
                if (bitmap == null) { pagesFrom(source, index + 1, position, added, skipped + 1); return@post }
                pageEdit(PageOperation.INSERT, position + 1) { result ->
                    if (isDisposed) { bitmap.recycle(); close(); return@pageEdit }
                    result.fold({ updated ->
                        afterPageLayout(updated)
                        val slot = updated.page
                        val id = updated.id
                        val bounds = fitPage(bitmap, aspectOf(slot))
                        io.execute {
                            val saved = runCatching { try { pageImages.add(id, slot, bounds, bitmap) } finally { bitmap.recycle() } }
                            paper.post {
                                if (isDisposed) { close(); return@post }
                                saved.fold({
                                    paper.imagesChanged(slot)
                                    pageEdited(slot)
                                    pagesFrom(source, index + 1, position + 1, added + 1, skipped)
                                }, { finish(it) })
                            }
                        }
                    }, { bitmap.recycle(); finish(it) })
                }
            }
        }
    }

    private fun changePages(op: PageOperation, destination: Int, sourceSlot: Int) {
        if (pageEditBusy || isDisposed) return
        if (recordingSince() != null && op != PageOperation.INSERT) {
            toast(context.getString(R.string.ui_finish_recording_before_changing_pages))
            return
        }
        val previousOrder = slotOrder
        if (sourceSlot != notebook.page) paper.showSlot(sourceSlot)
        pageEditBusy = true
        pageEdit(op, destination) { result ->
            if (isDisposed) return@pageEdit
            pageEditBusy = false
            result.fold({ updated ->
                afterPageLayout(updated)
                if ((op == PageOperation.MOVE || op is PageOperation.MoveGroup) && slotOrder != previousOrder) {
                    notice(context.getString(R.string.ui_page_order_changed), context.getString(R.string.ui_undo)) { changePages(PageOperation.RestoreOrder(previousOrder), 0, sourceSlot) }
                }
            }, { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_change_the_pages)) })
        }
    }

    private val barHolders = mutableListOf<Pair<ViewGroup, Boolean>>()
    private var toolBeforeText = Tool.PEN
    private val textLayer by lazy { FrameLayout(context).apply { isMotionEventSplittingEnabled = false } }

    private val pdfPickLazy = lazy {
        PdfTextPick(ui, object : PdfTextPick.Host {
            override fun pageRect(slot: Int): RectF? = if (::paper.isInitialized && !isDisposed) paper.rectOf(slot) else null
            override fun select(slot: Int, start: android.graphics.PointF, stop: android.graphics.PointF, whole: Boolean,
                                done: (kr.penlens.render.PdfPages.Pick?) -> Unit) {
                if (isDisposed) return
                pdf.select(notebook.id, slot, start, stop, whole) { if (!isDisposed) done(it) }
            }
            override fun copy(text: String) {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(context.getString(R.string.ui_pdf_text), text))
                toast(context.getString(R.string.ui_text_copied))
            }
            override fun quote(text: String) {
                if (!chatOpen) { chatOpen = true; redraw() }
                chatPanel.quote(text)
            }
            override fun ask(text: String) = openChat(kr.penlens.context.Quotes.compose(text, pdfQuestion()))
            override fun editAsk() = chatPanel.editPrompt(PDF_QUESTION, context.getString(R.string.menu_ask_ai),
                context.getString(R.string.pdf_ask_q), context.getString(R.string.pdf_ask_note))
            override fun translate(text: String, line: String?, at: RectF) = translateWord(text, line, at)
            override fun webSearch(text: String) = this@EditorScreen.webSearch(text.replace(Regex("\\s+"), " ").trim().take(300))
            override fun share(text: String) = shareText(text)
            override fun find(text: String) = showSearch(true, text.replace(Regex("\\s+"), " ").trim().take(120))
        })
    }
    private val pdfPick by pdfPickLazy

    private val textEditor: PageTextEditor by lazy {
        PageTextEditor(ui, textLayer, object : PageTextEditor.Host {
            override fun pageRect(slot: Int): RectF? = if (::paper.isInitialized && !isDisposed) paper.rectOf(slot) else null
            override fun aspect(slot: Int) = aspectOf(slot)
            override fun darkPage() = kr.penlens.render.NoteColors.screen
            override fun save(slot: Int, before: TypedBlock?, role: TextRole, bounds: Region, text: String, rich: RichText,
                              done: (Result<TypedBlock?>) -> Unit) {
                val finish = { r: Result<TypedBlock?> ->
                    if (r.isSuccess && !isDisposed) {
                        textOnPage(slot).onSuccess { paper.putText(slot, it) }.onFailure { paper.textChanged(slot) }
                        pageEdited(slot)
                    }
                    done(r)
                }
                when {
                    before == null -> saveText(slot, bounds, text, rich, role) { r -> finish(r.map { it }) }
                    text.isBlank() -> removeText(before) { r -> finish(r.map { null }) }
                    else -> updateText(before, bounds, text, rich) { r -> finish(r.map { it }) }
                }
            }
            override fun hide(slot: Int, id: String?) { if (::paper.isInitialized && !isDisposed) paper.hideText(slot, id) }
            override fun changed() { refreshTextBar(); placeHeldBar(); textLayer.post { placeHeldBar() } }
            override fun moved() = placeHeldBar()
            override fun pageAt(x: Float, y: Float) = if (::paper.isInitialized && !isDisposed) paper.slotAt(x, y) else null
            override fun carryBox(block: TypedBlock, to: Int, bounds: Region) = carryHeldBox(block, to, bounds)
            override fun translate(text: String, line: String?, at: RectF, anchor: View) =
                translateWord(text, line?.takeIf { it != text }, at, anchor)
            override fun webSearch(text: String) = this@EditorScreen.webSearch(text.replace(Regex("\\s+"), " ").trim().take(300))
            override fun scrollBy(dy: Float) { if (::paper.isInitialized && !isDisposed) paper.nudge(dy) }
            override fun boxMenu(anchor: View, x: Float, y: Float) = textBoxMenu(anchor.left + x, anchor.top + y)
            override fun toast(message: String) = this@EditorScreen.toast(message)
            override fun live() = !isDisposed
            override fun startedTyping() { if (editor.tool != Tool.TEXT) setTool(Tool.TEXT) }
            override fun openBoxAt(x: Float, y: Float): Boolean {
                if (isDisposed || !::paper.isInitialized) return false
                val slot = textEditor.slot ?: return false
                val rect = paper.rectOf(slot) ?: return false
                val box = boxUnder(slot, Point((x - rect.left) / rect.width(), (y - rect.top) / rect.height())) ?: return false
                if (isLocked(box.id)) { showLocked(slot, box.id); return true }
                textEditor.commit {
                    if (!isDisposed) textEditor.open(slot, box, TextRole.BOX, box.bounds, box.text, box.rich, android.graphics.PointF(x, y))
                }
                return true
            }
        })
    }

    private val textBar: TextToolbar by lazy {
        TextToolbar(ui, textEditor, object : TextToolbar.Host {
            override fun handwriting() = setTool(if (toolBeforeText == Tool.TEXT) Tool.PEN else toolBeforeText)
            override fun ai(anchor: View) = aiMenu(anchor)
            override fun insertBox() = insertTextBox()
            override fun undo() = this@EditorScreen.undo()
            override fun redo() = this@EditorScreen.redo()
            override fun canUndo() = editor.canUndo
            override fun canRedo() = editor.canRedo
            override fun colorSets() = chosenSets()
            override fun colorSetIds() = inkInput.colorSets
            override fun setColorSets(ids: List<Int>) { inkInput.colorSets = ids }
            override fun myColor() = inkInput.myColor
            override fun setMyColor(color: Int) { inkInput.myColor = color }
            override fun showPopup(popup: PopupWindow?) { this@EditorScreen.popup = popup }
            override fun dismissPopup() { popup?.dismiss(); popup = null }
            override fun faceChanged() { textEditor.commit { if (::paper.isInitialized && !isDisposed) paper.reload() } }
            override fun math() = openMath()
            override fun calculator() = openCalculator()
        })
    }

    private fun refreshTextBar() { if (editor.tool == Tool.TEXT) textBar.refresh() }

    private fun swapToolbar() {
        popup?.dismiss()
        if (editor.tool == Tool.TEXT && toolbarPrefs.dock == Dock.FLOAT && toolbarPrefs.collapsed) {
            toolbarPrefs.collapsed = false; redraw(); return
        }
        barHolders.forEach { (holder, upright) ->
            holder.removeAllViews()
            holder.addView(toolbarContent(upright))
        }
    }

    private fun textAt(slot: Int, at: Point) {
        if (isDisposed || readMode || textEditor.saving) return
        if (textEditor.active) { textEditor.commit { textAt(slot, at) }; return }
        val blocks = textOnPage(slot).getOrElse { toast(it.shown(context) ?: context.getString(R.string.label_could_not_read_the_text_on_this_page)); return }
        val rect = paper.rectOf(slot) ?: return
        val screen = android.graphics.PointF(rect.left + at.x * rect.width(), rect.top + at.y * rect.height())
        val box = blocks.lastOrNull { b -> b.role == TextRole.BOX && at.x in b.bounds.left..b.bounds.right && at.y in b.bounds.top..b.bounds.bottom }
        if (box != null) {
            if (isLocked(box.id)) { paper.selectObject(slot, box.id); toast(context.getString(R.string.object_locked_toast)); return }
            textEditor.open(slot, box, TextRole.BOX, box.bounds, box.text, box.rich, screen); return
        }
        val body = blocks.firstOrNull { it.role == TextRole.BODY }
        if (body != null && at.y <= body.bounds.bottom) {
            textEditor.open(slot, body, TextRole.BODY, body.bounds, body.text, body.rich, screen); return
        }
        val logicalH = kr.penlens.render.TypedBlockPainter.logicalHeight(aspectOf(slot)) ?: return
        val pad = kr.penlens.render.TypedBlockPainter.PAD
        val line = kr.penlens.render.TypedBlockPainter.height("가", RichText.PLAIN, 1000f) - 2 * pad
        val tapY = at.y * logicalH
        val bounds = body?.bounds ?: Region(BODY_LEFT, BODY_TOP, BODY_RIGHT, BODY_TOP + .02f)
        val breaks = if (body != null) kotlin.math.floor((tapY - (body.bounds.bottom * logicalH - pad)) / line).toInt() + 1
            else kotlin.math.floor((tapY - (bounds.top * logicalH + pad)) / line).toInt()
        val base = body?.text.orEmpty()
        val room = (TypedBlock.MAX_TEXT_POINTS - base.codePointCount(0, base.length)).coerceAtLeast(0)
        val text = base + "\n".repeat(breaks.coerceIn(0, room))
        textEditor.open(slot, body, TextRole.BODY, bounds, text, body?.rich ?: RichText.PLAIN, null)
    }

    private fun boxUnder(slot: Int, at: Point): TypedBlock? = textOnPage(slot).getOrNull()?.lastOrNull { b ->
        b.role == TextRole.BOX && at.x in b.bounds.left..b.bounds.right && at.y in b.bounds.top..b.bounds.bottom
    }

    private fun holdBox(slot: Int, at: Point): Boolean {
        if (isDisposed || readMode || textEditor.saving) return false
        val box = boxUnder(slot, at)
        if (textEditor.active) {
            textEditor.commit { if (box != null && !isDisposed) { if (isLocked(box.id)) paper.selectObject(slot, box.id) else holdOpen(slot, box) } }
            return true
        }
        if (box == null) return false
        if (isLocked(box.id)) { showLocked(slot, box.id); return true }
        holdOpen(slot, box)
        return true
    }

    private fun holdOpen(slot: Int, box: TypedBlock) =
        textEditor.open(slot, box, TextRole.BOX, box.bounds, box.text, box.rich, null, focus = false)

    private fun saveBoxes(slot: Int, changed: List<TypedBlock>, removed: List<TypedBlock>) {
        val stored = textOnPage(slot).getOrNull().orEmpty().associateBy { it.id }
        var left = changed.size + removed.size
        if (left == 0) return
        var failed: Throwable? = null
        val finish = { r: Result<*> ->
            r.exceptionOrNull()?.let { failed = it }
            if (--left == 0 && !isDisposed) {
                failed?.let { toast(it.shown(context) ?: context.getString(R.string.label_could_not_save_the_text_box)) }
                textOnPage(slot).onSuccess { paper.putText(slot, it) }.onFailure { paper.textChanged(slot) }
                pageEdited(slot)
                if (failed == null) offerBoxesBack(slot, removed.map { stored[it.id] ?: it })
            }
        }
        changed.forEach { b -> val before = stored[b.id] ?: b; updateText(before, b.bounds, before.text, before.rich) { finish(it) } }
        removed.forEach { b -> removeText(stored[b.id] ?: b) { finish(it) } }
    }

    private fun bodyAtEnd(slot: Int) {
        if (isDisposed || readMode || textEditor.active || textEditor.saving) return
        val blocks = textOnPage(slot).getOrElse { return }
        val body = blocks.firstOrNull { it.role == TextRole.BODY }
        val bounds = body?.bounds ?: Region(BODY_LEFT, BODY_TOP, BODY_RIGHT, BODY_TOP + .02f)
        textEditor.open(slot, body, TextRole.BODY, bounds, body?.text.orEmpty(), body?.rich ?: RichText.PLAIN, null)
    }

    private val mathPanel by lazy { MathPanel(ui) }
    private val calculatorPanel by lazy { CalculatorPanel(ui) }

    private fun openMath() {
        if (readMode || isDisposed) return
        val here = if (textEditor.active) textEditor.mathAtCursor() else null
        mathPanel.show(here) { tex, display ->
            if (isDisposed) return@show
            if (textEditor.active) textEditor.insertMath(tex, display, here?.range)
            else insertTextBox { textEditor.insertMath(tex, display) }
        }
    }

    private fun openCalculator() {
        if (isDisposed) return
        calculatorPanel.show { value ->
            if (isDisposed || readMode) return@show
            if (textEditor.active) textEditor.insertText(value) else insertTextBox { textEditor.insertText(value) }
        }
    }

    private fun insertTextBox(then: (() -> Unit)? = null) {
        if (readMode || isDisposed || textEditor.saving) return
        if (editor.tool != Tool.TEXT) setTool(Tool.TEXT)
        val caret = textEditor.boxSpot()
        val open = open@{
            val slot = caret?.first ?: notebook.page
            val rect = paper.rectOf(slot) ?: return@open
            val logicalH = kr.penlens.render.TypedBlockPainter.logicalHeight(aspectOf(slot)) ?: return@open
            val oneLine = kr.penlens.render.TypedBlockPainter.height("가", RichText.PLAIN, 1000f) / logicalH
            val tall = kr.penlens.render.TypedBlockPainter.height("가\n가", RichText.PLAIN, 1000f) / logicalH
            val view = paper.height.toFloat()
            val visibleTop = ((-rect.top).coerceAtLeast(0f) + ui.dp(24)) / rect.height()
            val visibleBottom = ((view - rect.top) / rect.height()).coerceAtMost(1f)
            val y = caret?.second ?: run {
                val lowest = textOnPage(slot).getOrNull().orEmpty().maxOfOrNull { it.bounds.bottom }
                val under = (lowest ?: BODY_TOP) + oneLine * .5f
                if (under in visibleTop..(visibleBottom - tall)) under else maxOf(visibleTop, BODY_TOP)
            }
            val top = y.coerceIn(.01f, (.99f - tall).coerceAtLeast(.01f))
            val bounds = Region(BODY_LEFT, top, BODY_LEFT + .45f, (top + tall).coerceAtMost(1f))
            textEditor.open(slot, null, TextRole.BOX, bounds, "", RichText.PLAIN, null)
            then?.invoke()
        }
        if (textEditor.active) textEditor.commit { open() } else open()
    }

    private fun textBoxMenu(x: Float, y: Float) {
        popup?.dismiss()
        val pin = View(context)
        textLayer.addView(pin, FrameLayout.LayoutParams(1, 1).apply { leftMargin = x.toInt(); topMargin = y.toInt() })
        pin.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                pin.removeOnLayoutChangeListener(this)
                if (isDisposed || !pin.isAttachedToWindow) { textLayer.removeView(pin); return }
                popup = ui.menuCard(pin, listOf(listOf(MenuEntry(context.getString(R.string.c_delete), R.drawable.ic_trash_2, danger = true) { deleteOpenBox() })),
                    width = 180, focusable = false).apply { setOnDismissListener { textLayer.removeView(pin) } }
            }
        })
    }

    private var heldBar: View? = null

    private fun placeHeldBar() {
        val r = if (isDisposed) null else textEditor.heldRect()
        val shown = heldBar
        if (r == null) { shown?.visibility = View.GONE; return }
        val bar = shown ?: with(ui) {
            row().apply {
                background = shape(Palette.paper, 22, Palette.border)
                elevation = dp(8).toFloat()
                pad(this, 8, 2)
                fun word(label: String, run: () -> Unit) = add(this, button(label, size = 15) { run() }.apply { setTextColor(Palette.ink) }, WRAP, 42)
                word(context.getString(R.string.tool_cut)) { textEditor.heldBlock()?.let { copySelection(true, it) } }
                word(context.getString(R.string.tool_copy)) { textEditor.heldBlock()?.let { copySelection(false, it) } }
                word(context.getString(R.string.c_delete)) { deleteOpenBox() }
                word(context.getString(R.string.object_lock)) {
                    val slot = textEditor.slot
                    val id = textEditor.heldBlock()?.id
                    if (slot != null && id != null) textEditor.commit { if (!isDisposed) setLocked(setOf(id), true, slot) }
                }
            }
        }.also { heldBar = it; textLayer.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, ui.dp(46))) }
        bar.visibility = View.VISIBLE
        bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = bar.measuredWidth.toFloat(); val h = ui.dp(46).toFloat(); val gap = ui.dp(16).toFloat()
        val room = textLayer.width.toFloat()
        bar.translationX = (r.centerX() - w / 2).coerceIn(ui.dp(8).toFloat(), (room - w - ui.dp(8)).coerceAtLeast(ui.dp(8).toFloat()))
        bar.translationY = if (r.top - gap - h >= ui.dp(8)) r.top - gap - h else r.bottom + gap
        bar.bringToFront()
    }

    private fun deleteOpenBox() {
        val slot = textEditor.slot
        val block = textEditor.block
        textEditor.deleteBox { removed -> if (removed && slot != null && block != null && !isDisposed) offerBoxesBack(slot, listOf(block)) }
    }

    private fun offerBoxesBack(slot: Int, removed: List<TypedBlock>) {
        if (removed.isEmpty()) return
        notice(if (removed.size == 1) context.getString(R.string.label_text_box_deleted) else context.getString(R.string.label_text_boxes_deleted, removed.size), context.getString(R.string.ui_undo)) {
            var left = removed.size
            removed.forEach { b ->
                saveText(slot, b.bounds, b.text, b.rich, TextRole.BOX) { result ->
                    result.onFailure { if (!isDisposed) toast(it.shown(context) ?: context.getString(R.string.label_could_not_restore_the_text_box)) }
                    if (--left == 0 && !isDisposed) {
                        textOnPage(slot).onSuccess { paper.putText(slot, it) }.onFailure { paper.textChanged(slot) }
                        pageEdited(slot)
                    }
                }
            }
        }
    }

    private fun fitArea(start: Region, value: String): Region? {
        var area = start
        repeat(40) {
            if (paper.canInsertText(area, value)) return area
            area = if (area.bottom < .98f) area.copy(bottom = (area.bottom + .04f).coerceAtMost(.98f))
            else if (area.left > .03f) area.copy(left = (area.left - .05f).coerceAtLeast(.03f))
            else if (area.right < .97f) area.copy(right = (area.right + .05f).coerceAtMost(.97f))
            else return null
        }
        return null
    }

    private fun textDialog(title: String, initial: String, delete: (() -> Unit)?, save: (String, PenDialog) -> Unit) {
        val entry = EditText(context).apply {
            contentDescription = context.getString(R.string.a11y_box_contents); hint = context.getString(R.string.a11y_type_text)
            gravity = Gravity.TOP; minLines = 3; maxLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(initial); setSelection(initial.length)
        }
        val box = ui.stack().apply { ui.pad(this, 20, 6) }
        ui.add(box, entry, FILL, WRAP)
        val builder = PenDialog.Builder(context).setTitle(title).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.c_save), null)
        if (delete != null) builder.setNeutralButton(context.getString(R.string.c_delete), null)
        val dialog = builder.create()
        dialog.setOnDismissListener { typing = false }
        typing = true
        dialog.show()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        entry.requestFocus()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = entry.text.toString().replace("\r\n", "\n").replace('\r', '\n')
            if (value.isBlank()) { entry.error = context.getString(R.string.ui_enter_some_text); return@setOnClickListener }
            save(value, dialog)
        }
        dialog.getButton(PenDialog.BUTTON_NEUTRAL)?.setOnClickListener { dialog.dismiss(); delete?.invoke() }
    }

    private fun insertTyped(seed: String = "") {
        if (typing || isDisposed) return
        val slot = notebook.page
        val near = editor.region ?: paper.selectionBounds()
        val at = if (near != null) Point(near.left, (near.bottom + .01f).coerceAtMost(.9f)) else Point(.08f, .08f)
        val start = Region(at.x.coerceIn(.02f, .8f), at.y, (at.x.coerceIn(.02f, .8f) + .6f).coerceAtMost(.97f), (at.y + .06f).coerceAtMost(.98f))
        textDialog(context.getString(R.string.label_add_text_box), seed, null) { value, dialog ->
            val area = fitArea(start, value) ?: fitArea(Region(.05f, .05f, .95f, .1f), value)
                ?: run { toast(context.getString(R.string.ui_the_text_does_not_fit_on_this_page_insert_it_in_smaller_sections)); return@textDialog }
            saveText(slot, area, value, RichText.PLAIN, TextRole.BOX) { result ->
                if (isDisposed) return@saveText
                result.fold({ dialog.dismiss(); paper.textChanged(slot); pageEdited(slot) }, { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_save)) })
            }
        }
    }

    fun askAboutLecture(label: String, prepare: (progress: (String) -> Unit, ready: (Result<NoteChatPanel.Prepared>) -> Unit) -> Unit) {
        if (!chatOpen) { chatOpen = true; redraw() }
        chatPanel.catchUp(label, prepare)
    }

    fun lectureConsent(): Pair<String, List<String>>? = chatPanel.catchUpConsent()
    fun agreeLectureConsent() = chatPanel.agreeCatchUp()

    fun slotInView() = if (visibleSlot >= 0) visibleSlot else notebook.page

    fun lecturePages(done: (List<LecturePlace.Page>) -> Unit) {
        val book = notebook
        val order = slotOrder.toList()
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var boxes: Map<Int, String>? = null
        var printed: Map<Int, String>? = if (book.kind == Kind.PDF) null else emptyMap()
        fun both() {
            val typed = boxes ?: return
            val pdfText = printed ?: return
            if (isDisposed) return
            done(order.mapIndexed { i, slot ->
                LecturePlace.Page(slot, i + 1, listOf(pdfText[slot].orEmpty(), typed[slot].orEmpty()).filter { it.isNotBlank() }.joinToString("\n"))
            })
        }
        io.execute {
            val read = order.associateWith { slot -> textOnPage(slot).getOrNull().orEmpty().joinToString("\n") { it.text } }
            main.post { boxes = read; both() }
        }
        if (printed == null) pdf.texts(book.id, order) { printed = it; both() }
    }

    private var placeToken: Any? = null

    fun showLecturePlace(number: Int, phrase: String?) {
        if (isDisposed || !::paper.isInitialized) return
        val slot = slotOrder.getOrNull(number - 1) ?: run { toast(context.getString(R.string.note_missing_page, number)); return }
        val token = Any()
        placeToken = token
        goToSlot(slot)
        val words = phrase?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (searching) return
        val alive = { placeToken === token && !isDisposed && !searching }
        val book = notebook
        val aspect = aspectOf(slot)
        val tries = (listOf(words) + LecturePlace.keys(words)).distinct()
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        io.execute {
            val blocks = textOnPage(slot).getOrNull().orEmpty()
            val inBoxes = tries.map { w ->
                blocks.flatMap { block -> TextMatch.find(block.text, w).flatMap { kr.penlens.render.TypedBlockPainter.boxes(aspect, block, it) } }
            }
            main.post { if (alive()) findPlace(book, slot, tries, inBoxes, 0, alive) }
        }
    }

    private fun findPlace(book: Notebook, slot: Int, tries: List<String>, inBoxes: List<List<Region>>, i: Int, alive: () -> Boolean) {
        if (i >= tries.size || !alive()) return
        if (inBoxes[i].isNotEmpty()) { markPlace(slot, inBoxes[i]); return }
        if (book.kind != Kind.PDF) { findPlace(book, slot, tries, inBoxes, i + 1, alive); return }
        var hit = false
        pdf.search(book.id, listOf(slot), tries[i], alive, { page, boxes -> hit = true; markPlace(page, boxes) }) {
            if (!hit) findPlace(book, slot, tries, inBoxes, i + 1, alive)
        }
    }

    private fun markPlace(slot: Int, boxes: List<Region>) {
        if (boxes.isEmpty()) return
        val hits = mapOf(slot to boxes)
        paper.searchHits = hits
        paper.searchFocus = slot to boxes.first()
        paper.revealRegion(slot, boxes.first())
        paper.postDelayed({
            if (!isDisposed && paper.searchHits === hits) { paper.searchHits = emptyMap(); paper.searchFocus = null }
        }, PLACE_MARK_MILLIS)
    }

    private fun conversations() { dockConversation(::openSession) }

    fun openSession(turn: String?) {
        if (!chatOpen) { chatOpen = true; redraw() }
        chatPanel.showSession(turn)
    }

    private fun answerMemo(text: String, question: String) {
        if (isDisposed) return
        val slot = slotInView()
        val title = kr.penlens.context.Quotes.question(question).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(60)
        if (notesLayer.tuck(slot, title.ifEmpty { context.getString(R.string.memo2_ai_answer) }, text) != null)
            toast(context.getString(R.string.note_memo_page, displayNumber(slot)))
    }

    fun attachVisual(title: String, image: Bitmap) {
        chatPanel.selectVisual(NoteChatPanel.Snapshot(title, image))
        openChat(typing = true)
    }

    private fun openChat(question: String? = null, typing: Boolean = false) {
        if (!chatOpen) { chatOpen = true; redraw() }
        if (question != null) chatPanel.ask(question, withQuote = false) else chatPanel.focusInput(typing)
    }

    private fun rangeQuestion() = chatPanel.promptFor(RANGE_QUESTION, context.getString(R.string.range_explain_q))

    private fun pdfQuestion() = chatPanel.promptFor(PDF_QUESTION, context.getString(R.string.pdf_ask_q))

    private fun capture(scope: NoteChatPanel.Scope): NoteChatPanel.Snapshot? {
        if (!::paper.isInitialized) return null
        return when (scope) {
            NoteChatPanel.Scope.REGION -> editor.region?.let { r ->
                val bitmap = paper.crop(r)
                if (bitmap.width < 24 || bitmap.height < 24) { bitmap.recycle(); null }
                else NoteChatPanel.Snapshot("${displayNumber(notebook.page)}쪽 선택 범위", bitmap, region = true,
                    displayLabel = context.getString(R.string.chat_ref_note_selection, displayNumber(notebook.page)))
            }
            NoteChatPanel.Scope.PAGE -> paper.snapshotViewport()?.let { bitmap ->
                val shown = paper.visibleSlots().map(::displayNumber)
                NoteChatPanel.Snapshot("현재 화면 (" + (if (shown.size > 1) "${shown.first()}-${shown.last()}쪽" else "${shown.firstOrNull() ?: 1}쪽") + ")", bitmap,
                    displayLabel = if (shown.size > 1) context.getString(R.string.chat_ref_screen_pages, shown.first(), shown.last())
                    else context.getString(R.string.chat_ref_screen_page, shown.firstOrNull() ?: 1))
            }
            NoteChatPanel.Scope.NONE -> null
        }
    }

    private fun describeNote(): String {
        val shown = if (::paper.isInitialized) paper.visibleSlots() else listOf(notebook.page)
        val lines = mutableListOf(
            "노트 이름: ${notebook.title}",
            "종류: ${if (notebook.kind == Kind.PDF) "가져온 PDF 문서에 필기" else "손글씨 노트"}, 전체 ${notebook.pages}쪽",
            "지금 보는 쪽: " + shown.joinToString(", ") { "${displayNumber(it)}쪽" })
        if (notebook.folder.isNotBlank()) lines += "폴더: ${notebook.folder}"
        shown.take(3).forEach { slot ->
            val blocks = textOnPage(slot).getOrNull().orEmpty()
            if (blocks.isNotEmpty()) lines += "${displayNumber(slot)}쪽 글상자:\n" + blocks.joinToString("\n") { it.text }.take(1500)
        }
        shown.forEach { slot ->
            translated[slot]?.takeIf { it.isNotEmpty() }?.let { rows ->
                lines += "${displayNumber(slot)}쪽 번역문:\n" + rows.joinToString("\n") { it.text }.take(1500)
            }
        }
        return lines.joinToString("\n").take(4000)
    }

    private fun mergeOcr(index: Int, range: Region, text: String): String {
        val blocks = textOnPage(index).getOrThrow().filter { it.intersects(range) }
        return (listOf(text) + blocks.map { it.text }).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private fun connectedProviders() = providerChoices.filter(hasProvider)

    private fun openNoteAssist() {
        val range = editor.region
        val choices = buildList {
            if (range != null) add(AssistScope.AREA)
            add(AssistScope.PAGE)
            if (notebook.pages > 1) add(AssistScope.NOTE)
            add(AssistScope.TEXT)
        }
        val currentPage = notebook.page
        val sourcePage = paper
        NoteAssistDialog.show(context, choices, choices.first(), connectedProviders(), { scope, result ->
            fun read(bitmap: Bitmap, done: (Result<String>) -> Unit) {
                ocr.recognize(bitmap) { output ->
                    bitmap.recycle()
                    done(when (output) {
                        is OcrResult.Success -> Result.success(output.text)
                        OcrResult.Empty -> Result.success("")
                        is OcrResult.Failure -> Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.label_could_not_read_all_the_text_on_this)))
                    })
                }
            }
            when (scope) {
                AssistScope.AREA, AssistScope.PAGE -> {
                    sourcePage.withPageImage(currentPage) { ok ->
                        if (!ok) { result(Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.ui_could_not_open_this_pdf_page)))); return@withPageImage }
                        val scopeArea = if (scope == AssistScope.AREA) range ?: wholePage else wholePage
                        read(sourcePage.crop(scopeArea, includeTyped = false, slot = currentPage)) { output ->
                            result(output.mapCatching { mergeOcr(currentPage, scopeArea, it).ifBlank { error(context.getString(R.string.ui_no_readable_text_found)) } })
                        }
                    }
                }
                AssistScope.NOTE -> {
                    val order = slotOrder.toList()
                    val count = order.size
                    if (count > 12) {
                        result(Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.ui_whole_note_reading_supports_up_to_12_pages_select_a_page_or_regio))))
                    } else {
                        val text = StringBuilder()
                        fun next(index: Int) {
                            if (isDisposed) { result(Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.ui_note_closed)))); return }
                            if (index == count) {
                                result(runCatching { text.toString().ifBlank { error(context.getString(R.string.ui_no_readable_text_found)) } })
                                return
                            }
                            val slot = order[index]
                            val parsed: (Result<String>) -> Unit = { rec ->
                                rec.mapCatching { mergeOcr(slot, wholePage, it) }.fold({ value ->
                                    if (value.isNotBlank()) {
                                        if (text.isNotEmpty()) text.append("\n\n")
                                        text.append("[${index + 1}쪽]\n").append(value)
                                    }
                                    if (text.length > 8_000) result(Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.ui_text_exceeds_8_000_characters_select_a_page_or_region))))
                                    else next(index + 1)
                                }, { result(Result.failure(CodedIllegalStateException(ErrorCode.SYS_001, context.getString(R.string.label_could_not_read_text_on_page, index + 1)))) })
                            }
                            otherPageSnapshot(slot) { shot -> shot.fold({ read(it, parsed) }, { parsed(Result.failure(it)) }) }
                        }
                        next(0)
                    }
                }
                AssistScope.TEXT -> result(Result.success(""))
            }
        }, assist, onInsert = { insertTyped(it) })
    }

    private val translateLanguages get() = listOf(context.getString(R.string.set_lang_ko) to "Korean", context.getString(R.string.set_lang_en) to "English", context.getString(R.string.set_lang_ja) to "Japanese",
        context.getString(R.string.label_simplified_chinese) to "Simplified Chinese", context.getString(R.string.label_spanish) to "Spanish", context.getString(R.string.label_french) to "French", context.getString(R.string.label_german) to "German")

    private fun cancelPageTranslation() {
        translationTicket++
        deviceRequest?.cancel(); deviceRequest = null
        if (translating >= 0) { translating = -1; showTranslating(false) }
    }

    private fun toggleTranslate() {
        if (translateMode) {
            translateMode = false
            translationOpen = false
            cancelPageTranslation()
            paper.translations = emptyList()
            paintTranslateCredit()
            redraw()
            toast(context.getString(R.string.ui_showing_the_original))
            return
        }
        val providers = connectedProviders()
        val saved = translateEngine()
        val language = translatePrefs.getString("language", null)
        val ready = when (saved) {
            GOOGLE_WEB -> true
            DEVICE_TRANSLATE -> deviceTranslate != null
            else -> providers.any { it.name == saved } && translatePrefs.getBoolean("consent-$saved", false)
        }
        if (!ready || language == null) translateSetup(providers) else startTranslate()
    }

    private fun translateSetup(providers: List<Provider>, title: String? = null, then: (() -> Unit)? = ::startTranslate) = with(ui) {
        val box = stack().apply { pad(this, 20, 8, 20, 0) }
        add(box, text(context.getString(R.string.translate_from), 13, Palette.muted, true), FILL, 24)
        val from = sourceSpinner()
        add(box, from, FILL, 48, bottom = 8)
        add(box, text(context.getString(R.string.set_translate_to), 13, Palette.muted, true), FILL, 24)
        val lang = android.widget.Spinner(context).apply {
            adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, translateLanguages.map { it.first })
            setSelection(translateLanguages.indexOfFirst { it.second == translateTarget() }.coerceAtLeast(0))
        }
        add(box, lang, FILL, 48, bottom = 8)
        add(box, text(context.getString(R.string.ui_translation_service), 13, Palette.muted, true), FILL, 24)
        val engines = buildList {
            add(GOOGLE_WEB to context.getString(R.string.translate_google_web))
            if (deviceTranslate != null) add(DEVICE_TRANSLATE to context.getString(R.string.ui_on_this_device_free))
            providers.forEach { add(it.name to it.label) }
        }
        val saved = translateEngine()
        val how = android.widget.Spinner(context).apply {
            adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, engines.map { it.second })
            setSelection(engines.indexOfFirst { it.first == saved }.coerceAtLeast(0))
        }
        add(box, how, FILL, 48, bottom = 8)
        val note = text("", 13, Palette.muted).apply { setLineSpacing(dp(3).toFloat(), 1f) }
        add(box, note, FILL, WRAP)
        fun explain() {
            note.text = when (engines.getOrNull(how.selectedItemPosition)?.first) {
                DEVICE_TRANSLATE -> context.getString(R.string.label_text_recognition_and_translation_run_on_this_device)
                GOOGLE_WEB -> context.getString(R.string.translate_google_web_note)
                else -> context.getString(R.string.ui_reads_text_on_this_device_and_sends_it_to_the_selected_ai_provide)
            }
        }
        how.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = explain()
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        explain()
        PenDialog.Builder(context).setTitle(title ?: context.getString(R.string.ui_show_translation)).setView(box).setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(if (title == null) R.string.set_crypto_on_btn else R.string.ui_ok)) { _, _ ->
                val engine = engines[how.selectedItemPosition.coerceIn(0, engines.lastIndex)].first
                val target = translateLanguages[lang.selectedItemPosition.coerceIn(0, translateLanguages.lastIndex)].second
                val source = sourceChoices.getOrNull(from.selectedItemPosition)?.second
                val changed = translateEngine() != engine
                translatePrefs.edit().putString("provider", engine)
                    .apply { if (engine != DEVICE_TRANSLATE && engine != GOOGLE_WEB) putBoolean("consent-$engine", true) }.apply()
                saveLanguages(source, target, changed)
                then?.invoke()
            }.show()
        Unit
    }

    private val sourceChoices get() = listOf(context.getString(R.string.translate_auto) to null) + translateLanguages.map { it.first to it.second }

    private fun sourceSpinner() = android.widget.Spinner(context).apply {
        adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, sourceChoices.map { it.first })
        setSelection(sourceChoices.indexOfFirst { it.second == translateSource() }.coerceAtLeast(0))
    }

    private fun translateTarget() = translatePrefs.getString("language", null)
        ?: if (context.resources.configuration.locales[0].language == "en") "English" else "Korean"

    private fun translateSource(): String? = translatePrefs.getString("source", null)?.takeIf { s -> translateLanguages.any { it.second == s } }

    private fun languageLabel(key: String?) = translateLanguages.firstOrNull { it.second == key }?.first ?: context.getString(R.string.translate_auto)

    private fun saveLanguages(source: String?, target: String, changed: Boolean) {
        if (!changed && translateSource() == source && translatePrefs.getString("language", null) == target) return
        translatePrefs.edit().putString("language", target).apply { if (source == null) remove("source") else putString("source", source) }.apply()
        translated.clear(); googleTranslated.clear()
        if (translateMode && !isDisposed) {
            cancelPageTranslation()
            paper.translations = emptyList()
            paintTranslateCredit()
            if (translationOpen) paintTranslationCard()
            translateSlot(if (visibleSlot >= 0) visibleSlot else notebook.page)
        }
    }

    private var wordCard: PopupWindow? = null
    private var wordRequest: kr.penlens.assist.DeviceTranslateEngine.Request? = null
    private var wordTicket = 0

    private fun translateWord(text: String, line: String?, at: RectF, origin: View? = null) {
        if (isDisposed) return
        val providers = connectedProviders()
        val saved = translateEngine()
        val ready = translatePrefs.getString("language", null) != null && when (saved) {
            GOOGLE_WEB -> true
            DEVICE_TRANSLATE -> deviceTranslate != null
            else -> wordMeaning != null && providers.any { it.name == saved } && translatePrefs.getBoolean("consent-$saved", false)
        }
        if (!ready) { translateSetup(providers, context.getString(R.string.word_languages)) { translateWord(text, line, at, origin) }; return }
        lookUpWord(text, line, at, if (saved == DEVICE_TRANSLATE || saved == GOOGLE_WEB) null else providers.first { it.name == saved }, origin)
    }

    private fun lookUpWord(text: String, line: String?, at: RectF, ai: Provider?, origin: View? = null): Unit = with(ui) {
        val place = origin ?: pdfPick
        val target = translateTarget()
        val from = translateSource()
        wordRequest?.cancel(); wordRequest = null
        val ticket = ++wordTicket
        val box = stack()
        val head = row()
        add(head, button("${languageLabel(from)} → ${languageLabel(target)}", R.drawable.ic_languages, size = 13) {
            wordCard?.dismiss()
            translateSetup(connectedProviders(), context.getString(R.string.word_languages)) { translateWord(text, line, at, origin) }
        }.apply { contentDescription = context.getString(R.string.word_languages) }, WRAP, 34)
        flex(head)
        add(head, icon(R.drawable.ic_x, context.getString(R.string.c_close)) { wordCard?.dismiss() }, 34, 34)
        add(box, head, FILL, WRAP, bottom = 4)
        add(box, text(text, 13, Palette.muted).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP, left = 4, right = 4)
        val body = stack()
        add(box, body, FILL, WRAP, left = 4, top = 8, right = 4)
        add(body, text(context.getString(R.string.ui_translating), 15, Palette.quiet), FILL, WRAP)
        val foot = row()
        add(box, foot, FILL, WRAP, top = 10)
        wordCard?.dismiss()
        val card = FrameLayout(context).apply {
            background = shape(Palette.paper, 18, Palette.border)
            elevation = dp(10).toFloat()
            pad(this, 10, 8, 10, 10)
            addView(box)
        }
        val width = dp(320)
        val popup = PopupWindow(card, width, WRAP, false).apply {
            elevation = dp(10).toFloat(); isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            setOnDismissListener { if (wordCard === this) { wordCard = null; wordRequest?.cancel(); wordRequest = null } }
        }
        fun spot(): Pair<Int, Int> {
            val corner = IntArray(2).also { place.getLocationInWindow(it) }
            val room = place.rootView
            card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
            val x = (corner[0] + at.centerX() - width / 2f).toInt().coerceAtMost(room.width - width - dp(12)).coerceAtLeast(dp(12))
            val below = (corner[1] + at.bottom).toInt() + dp(10)
            val above = (corner[1] + at.top).toInt() - dp(10) - card.measuredHeight
            val y = if (below + card.measuredHeight <= room.height - dp(24) || above < dp(12)) below else above
            return x to y.coerceAtLeast(dp(12))
        }
        val (x0, y0) = spot()
        popup.showAtLocation(place, Gravity.TOP or Gravity.START, x0, y0)
        wordCard = popup

        fun show(result: Result<kr.penlens.assist.WordLookup.Lookup>, by: View?, google: Boolean) {
            if (isDisposed || ticket != wordTicket || wordCard !== popup) return
            body.removeAllViews(); foot.removeAllViews()
            result.onFailure { add(body, text(it.shown(context) ?: context.getString(R.string.ui_could_not_translate), 14, Palette.danger), FILL, WRAP) }
            result.onSuccess { found ->
                add(body, text(found.translation, 19, Palette.ink, true).apply { setTextIsSelectable(true) }, FILL, WRAP)
                if (found.reading.isNotBlank()) add(body, text(found.reading, 13, Palette.muted), FILL, WRAP, top = 2)
                found.senses.forEach { sense ->
                    val entry = row().apply { gravity = Gravity.TOP }
                    if (sense.pos.isNotBlank()) add(entry, text(sense.pos, 12, Palette.accent, true), WRAP, WRAP, top = 1, right = 8)
                    add(entry, text(sense.meaning, 14, Palette.ink).apply { setTextIsSelectable(true) }, 0, WRAP, 1f)
                    add(body, entry, FILL, WRAP, top = 8)
                }
            }
            if (by != null) add(foot, by, 0, WRAP, 1f, left = 4) else flex(foot)
            if (google) add(foot, translateCreditBadge(), WRAP, 24, right = 4)
            result.onSuccess { found ->
                add(foot, button(context.getString(R.string.tool_copy), R.drawable.ic_copy, size = 13) {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(text, found.translation))
                    toast(context.getString(R.string.ui_text_copied))
                }, WRAP, 34)
            }
            val asker = if (ai == null && wordMeaning != null) connectedProviders().let { list ->
                list.firstOrNull { translatePrefs.getBoolean("consent-${it.name}", false) } ?: list.firstOrNull() } else null
            if (asker != null) add(foot, button(context.getString(R.string.word_ai_meaning), R.drawable.ic_sparkles, size = 13) {
                if (translatePrefs.getBoolean("consent-${asker.name}", false)) lookUpWord(text, line, at, asker, origin)
                else PenDialog.Builder(context).setTitle(context.getString(R.string.word_ai_meaning))
                    .setMessage(context.getString(R.string.ui_reads_text_on_this_device_and_sends_it_to_the_selected_ai_provide))
                    .setNegativeButton(context.getString(R.string.c_cancel), null)
                    .setPositiveButton(context.getString(R.string.ui_ok)) { _, _ ->
                        translatePrefs.edit().putBoolean("consent-${asker.name}", true).apply()
                        lookUpWord(text, line, at, asker, origin)
                    }.show()
            }, WRAP, 34)
            val (x, y) = spot()
            popup.update(x, y, -1, -1)
        }
        fun note(words: String) = text(words, 12, Palette.quiet).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }

        fun onDevice(afterWeb: Boolean = false) {
            val engine = deviceTranslate
            if (engine == null) {
                show(Result.failure(CodedIOException(ErrorCode.SYS_001, context.getString(R.string.translate_google_web_offline))), null, false)
                return
            }
            wordRequest = engine.translateText(from, target, text) { result ->
                if (isDisposed || ticket != wordTicket) return@translateText
                wordRequest = null
                val error = result.exceptionOrNull()
                if (error is kr.penlens.assist.DeviceTranslateEngine.ModelsNeeded) {
                    if (afterWeb && !online()) {
                        show(Result.failure(CodedIOException(ErrorCode.SYS_001, context.getString(R.string.translate_google_web_offline))), null, false)
                        return@translateText
                    }
                    popup.dismiss()
                    offerTranslateModels(engine, error.availability, -1) { lookUpWord(text, line, at, null, origin) }
                    return@translateText
                }
                val done = result.getOrNull()
                show(result.map { kr.penlens.assist.WordLookup.Lookup(it.text, emptyList(), "") },
                    note(context.getString(R.string.word_on_device)), done?.requiresGoogleAttribution == true)
            }
        }

        if (ai == null && translateEngine() == GOOGLE_WEB) {
            webTranslate.execute {
                val result = runCatching { kr.penlens.assist.GoogleWebTranslate.lookup(text, from, target) }
                paper.post {
                    if (isDisposed || ticket != wordTicket || wordCard !== popup) return@post
                    if (result.isFailure && deviceTranslate != null) onDevice(afterWeb = true)
                    else show(result, note(context.getString(R.string.translate_google_web)), true)
                }
            }
        } else if (ai == null) {
            onDevice()
        } else {
            val ask = wordMeaning ?: return@with
            ask(ai, kr.penlens.assist.WordLookup.source(text, line, from, target)) { result ->
                show(result, note(context.getString(R.string.word_by_ai, ai.label)), false)
            }
        }
    }

    private fun translateEngine(): String = translatePrefs.getString("provider", null) ?: GOOGLE_WEB

    private fun startTranslate() {
        translateMode = true
        redraw()
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        translateSlot(slot)
    }

    private fun online(): Boolean = runCatching {
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    private fun translateSlot(slot: Int) {
        if (!translateMode || isDisposed) return
        translated[slot]?.let { if (slot == notebook.page) { paper.translations = it; paintTranslateCredit() }; return }
        if (translating >= 0) return
        val choice = translateEngine()
        val onWeb = choice == GOOGLE_WEB
        val onDevice = choice == DEVICE_TRANSLATE
        val engine = deviceTranslate
        val provider = if (onDevice || onWeb) null else connectedProviders().firstOrNull { it.name == choice }
        if (!onWeb && ((onDevice && engine == null) || (!onDevice && provider == null))) {
            toast(context.getString(R.string.ui_the_translation_provider_was_disconnected_connect_it_again)); translateMode = false; return
        }
        val ticket = translationTicket
        fun active() = !isDisposed && translateMode && ticket == translationTicket
        val language = translateTarget()
        val from = translateSource()
        val pdf = notebook.kind == Kind.PDF
        if (pdf && !pageImageReady.contains(slot)) {
            translating = slot
            showTranslating(true)
            paper.withPageImage(slot) { ok ->
                if (!active()) return@withPageImage
                translating = -1
                if (ok) { pageImageReady += slot; translateSlot(slot); return@withPageImage }
                showTranslating(false)
                translated[slot] = emptyList()
                if (slot == notebook.page) toast(context.getString(R.string.ui_could_not_open_this_pdf_page))
            }
            return
        }
        pageImageReady -= slot
        val bitmap = paper.crop(wholePage, includeTyped = !pdf, slot = slot, includeInk = !pdf)
        translating = slot
        showTranslating(true)
        fun translateBlocks(pieces: List<TranslationLook.Piece>, looks: List<TranslationLook.Look>, lines: List<OcrResult.Line>) {
            val inputs = TranslationLook.inputs(pieces, looks).toMutableList()
            val parts = mutableListOf<List<Int>>()
            var part = mutableListOf<Int>(); var size = 0
            inputs.forEachIndexed { k, request ->
                val p = request.block
                if (part.isNotEmpty() && (part.size >= 60 || size + p.text.length > 2600)) { parts += part; part = mutableListOf(); size = 0 }
                part += k; size += p.text.length
            }
            if (part.isNotEmpty()) parts += part
            val texts = arrayOfNulls<String>(inputs.size)
            fun shown() = TranslationLook.overlays(pieces, looks, texts.asList(), lines, inputs)
            var google = false
            fun fail(error: Throwable) {
                translating = -1; showTranslating(false)
                if (error is kr.penlens.assist.DeviceTranslateEngine.ModelsNeeded && engine != null) offerTranslateModels(engine, error.availability, slot)
                else toast(error.shown(context) ?: context.getString(R.string.ui_could_not_translate))
            }
            fun got(indices: List<Int>, out: List<String>) {
                val retry = mutableListOf<Int>()
                indices.forEachIndexed { j, k ->
                    val text = out.getOrNull(j) ?: return@forEachIndexed
                    if (inputs[k].duplicated(text)) {
                        inputs[k] = TranslationLook.Input(pieces[k].block(), emptyList())
                        retry += k
                    } else texts[k] = text
                }
                if (retry.isNotEmpty()) parts += retry
                if (indices.last() < inputs.lastIndex && slot == notebook.page) paper.translations = shown()
            }
            fun run(i: Int) {
                if (i >= parts.size) {
                    translating = -1; showTranslating(false)
                    val all = shown()
                    translated[slot] = all
                    if (translationOpen && slot == visibleSlot) paintTranslationCard()
                    if (google) googleTranslated += slot
                    if (slot == notebook.page) { paper.translations = all; paintTranslateCredit() }
                    nextTranslation()
                    return
                }
                val indices = parts[i]
                val input = indices.map { inputs[it].block }
                fun local(engine: kr.penlens.assist.DeviceTranslateEngine) {
                    val styled = indices.indices.filter { j -> inputs[indices[j]].accents.any { !it.repeated } }
                    val originals = styled.map { j -> pieces[indices[j]].block() }
                    deviceRequest = engine.translate(language, input + originals, from) { output ->
                        if (!active()) return@translate
                        output.fold({ result ->
                            if (result.requiresGoogleAttribution) google = true
                            val values = result.blocks.take(input.size).map { it.second }.toMutableList()
                            styled.forEachIndexed { pos, j ->
                                values[j] = TranslationLook.alignLocal(result.blocks[input.size + pos].second, values[j])
                            }
                            got(indices, values)
                            run(i + 1)
                        }) { error ->
                            if (onWeb && error is kr.penlens.assist.DeviceTranslateEngine.ModelsNeeded && !online())
                                fail(CodedIOException(ErrorCode.SYS_001, context.getString(R.string.translate_google_web_offline)))
                            else fail(error)
                        }
                    }
                }
                if (onWeb) {
                    webTranslate.execute {
                        val result = runCatching {
                            kr.penlens.assist.GoogleWebTranslate.translate(input.map { it.text }, from, language) { ticket == translationTicket }
                        }
                        paper.post {
                            if (!active()) return@post
                            result.fold({ google = true; got(indices, it); run(i + 1) }) { error ->
                                if (engine != null) local(engine) else fail(error)
                            }
                        }
                    }
                    return
                }
                if (engine != null && provider == null) { local(engine); return }
                translateOverlay(provider!!, language, from, input) { output ->
                    if (!active()) return@translateOverlay
                    output.fold({ got(indices, it.map { p -> p.second }); run(i + 1) }, ::fail)
                }
            }
            run(0)
        }
        ocr.recognize(bitmap) { recognized ->
            if (!active()) { bitmap.recycle(); return@recognize }
            if (recognized is OcrResult.Failure) {
                bitmap.recycle()
                translating = -1; showTranslating(false)
                if (slot == notebook.page) toast(context.getString(R.string.label_could_not_read_all_the_text_on_this))
                else nextTranslation()
                return@recognize
            }
            io.execute {
                val blocks = (recognized as? OcrResult.Success)?.blocks.orEmpty()
                val pieces = TranslationLook.pieces(blocks)
                val looks = pieces.map { TranslationLook.look(bitmap, it) }
                val lines = TranslationLook.lines(blocks)
                bitmap.recycle()
                paper.post {
                    if (!active()) return@post
                    if (pieces.isEmpty()) {
                        translated[slot] = emptyList(); translating = -1; showTranslating(false)
                        if (slot == notebook.page) toast(context.getString(R.string.translate_page_empty))
                        nextTranslation()
                        return@post
                    }
                    translateBlocks(pieces, looks, lines)
                }
            }
        }
    }

    private fun offerTranslateModels(engine: kr.penlens.assist.DeviceTranslateEngine,
        needed: kr.penlens.assist.DeviceTranslateEngine.Availability.NeedsDownload, slot: Int, word: (() -> Unit)? = null) {
        if (isDisposed || (word == null && !translateMode)) return
        val names = needed.models.map { languageName(it.language) }.distinct()
        val megabytes = ((needed.approximateBytes + (1 shl 20) - 1) shr 20).coerceAtLeast(1)
        val box = ui.stack().apply { ui.pad(this, 20, 8, 20, 0) }
        ui.add(box, ui.text(context.getString(R.string.translate_model_explain, names.joinToString(", "), megabytes),
            14).apply { setLineSpacing(ui.dp(3).toFloat(), 1f) }, FILL, WRAP, bottom = 6)
        val metered = android.widget.CheckBox(context).apply { text = context.getString(R.string.ui_allow_download_over_mobile_data); isChecked = false }
        ui.add(box, metered, FILL, 48)
        PenDialog.Builder(context).setTitle(context.getString(R.string.ui_download_translation_model)).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel)) { _, _ ->
                if (word == null) { translateMode = false; paper.translations = emptyList(); paintTranslateCredit(); redraw() }
            }
            .setPositiveButton(context.getString(R.string.ui_download)) { _, _ ->
                if (isDisposed || (word == null && !translateMode)) return@setPositiveButton
                val wifiOnly = !metered.isChecked
                val onWifi = context.getSystemService(android.net.ConnectivityManager::class.java)?.let { cm ->
                    cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                } == true
                if (word != null) {
                    toast(context.getString(if (wifiOnly && !onWifi) R.string.ui_the_model_will_download_over_wi_fi else R.string.ui_downloading_model))
                    wordRequest = engine.download(needed.models, wifiOnly) { result ->
                        if (isDisposed) return@download
                        result.fold({ word() }, { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_download_the_translation_model_check_the_internet_conne)) })
                    }
                    return@setPositiveButton
                }
                translating = slot
                zoomLabel?.let { z ->
                    z.removeCallbacks(zoomHide); z.visibility = View.VISIBLE; z.alpha = 1f
                    z.text = if (wifiOnly && !onWifi) context.getString(R.string.ui_waiting_for_wi_fi) else context.getString(R.string.ui_downloading_model)
                }
                if (wifiOnly && !onWifi) toast(context.getString(R.string.ui_the_model_will_download_over_wi_fi))
                val ticket = translationTicket
                deviceRequest = engine.download(needed.models, wifiOnly) { result ->
                    if (isDisposed || ticket != translationTicket) return@download
                    translating = -1; showTranslating(false)
                    result.fold({ if (translateMode) translateSlot(slot) }, {
                        toast(it.shown(context) ?: context.getString(R.string.ui_could_not_download_the_translation_model_check_the_internet_conne))
                        translateMode = false; paper.translations = emptyList(); paintTranslateCredit(); redraw()
                    })
                }
            }.show()
    }

    private fun languageName(code: String): String =
        java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.KOREAN).takeIf { it.isNotBlank() && it != code } ?: code

    private fun translateCreditChip(): View = with(ui) {
        val badge = translateCreditBadge().apply {
            background = shape(Palette.glass(0xF2), 14, Palette.border)
            pad(this, 10, 6)
            visibility = View.GONE
        }
        translateCredit = badge
        paintTranslateCredit()
        badge
    }

    private fun translateCreditBadge() = ImageView(context).apply {
        setImageResource(R.drawable.google_translate_attribution)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = "translated by Google"
    }

    private fun paintTranslateCredit() {
        translateCredit?.visibility = if (translateMode && notebook.page in googleTranslated && translated[notebook.page]?.isNotEmpty() == true) View.VISIBLE else View.GONE
    }

    private fun nextTranslation() {
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        if (translateMode && translated[slot] == null) translateSlot(slot)
    }

    private fun showTranslating(on: Boolean) {
        val z = zoomLabel ?: return
        if (on) { z.removeCallbacks(zoomHide); z.text = context.getString(R.string.ui_translating); z.visibility = View.VISIBLE; z.alpha = 1f }
        else z.postDelayed(zoomHide, 400)
    }

    private var translationOpen = false
    private var translationWords: TextView? = null
    private var translationShown = -1

    private val translationCard: FloatCard by lazy {
        with(ui) {
            val card = FloatCard(ui, "translation", startWidth = 460, maxShare = .6f)
            card.position.autoPlacer = { pw, _, w, _ -> android.graphics.PointF((pw - w - dp(24)).toFloat(), dp(120).toFloat()) }
            add(card.actions, icon(R.drawable.ic_copy, context.getString(R.string.tool_copy), tint = Palette.muted) {
                val text = translationWords?.text?.toString().orEmpty()
                if (text.isNotBlank()) context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.label_penlens_translation), text))
            }, 40, 40)
            add(card.actions, icon(R.drawable.ic_sticky_note, context.getString(R.string.float_pin_translation), tint = Palette.muted) {
                val slot = translationShown
                val text = translationWords?.text?.toString().orEmpty()
                if (slot >= 0 && text.isNotBlank() &&
                    notesLayer.add(slot, context.getString(R.string.float_pin_translation_title, displayNumber(slot)), text))
                    toast(context.getString(R.string.float_pinned, displayNumber(slot)))
            }, 40, 40)
            card.closable(context.getString(R.string.c_close)) {
                translationOpen = false
                (card.parent as? ViewGroup)?.removeView(card)
            }
            val box = stack().apply { pad(this, 16, 2, 16, 14) }
            val words = text("", 15).apply { setTextIsSelectable(true); gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }
            add(box, words, FILL, WRAP)
            translationWords = words
            card.body.addView(ScrollView(context).apply { addView(box) }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            card
        }
    }

    private fun paintTranslationCard() {
        if (!translationOpen || isDisposed) return
        if (translationCard.parent == null) { redraw(); return }
        val slot = if (visibleSlot >= 0) visibleSlot else notebook.page
        translationShown = slot
        val items = translated[slot].orEmpty()
        translationCard.title.text = context.getString(R.string.label_translation_of_page, displayNumber(slot))
        translationWords?.text = if (items.isEmpty()) context.getString(R.string.ui_no_translation_for_this_page_yet)
            else items.joinToString("\n\n") { it.text }
        translationWords?.setTextColor(if (items.isEmpty()) Palette.muted else Palette.ink)
        translationCard.requestLayout()
    }

    private fun recognizeInk() {
        val range = editor.region ?: run { toast(context.getString(R.string.ui_select_one_line_of_handwriting_to_convert)); return }
        recognizeStrokes(editor.strokes, range)
    }

    private fun recognizeStrokes(strokes: List<Stroke>, range: Region, then: ((String) -> Unit)? = null) {
        if (inkBusy || isDisposed) return
        val slot = notebook.page
        val snapshot = runCatching { InkSelection.from(strokes, range, paper.inkPageAspect()) }.getOrElse {
            toast(it.shown(context) ?: context.getString(R.string.ui_select_the_handwriting_again)); return
        }
        if (snapshot.strokes.isEmpty()) { toast(context.getString(R.string.ui_no_pen_strokes_in_this_selection_include_a_full_line)); return }
        fun current() = !isDisposed && notebook.page == slot
        fun recognize() {
            toast(context.getString(R.string.ui_reading_handwriting_on_this_device))
            KoreanInk.recognize(snapshot) { result ->
                inkBusy = false
                if (current()) result.fold({ candidates ->
                    if (candidates.isEmpty()) toast(context.getString(R.string.ui_could_not_read_the_text_select_one_line_at_a_time))
                    else if (then != null) then(candidates.first())
                    else showInkText(candidates, slot)
                }, {
                    PenDialog.Builder(context).setTitle(context.getString(R.string.ui_could_not_read_the_handwriting))
                        .setMessage(context.getString(R.string.ui_the_handwriting_model_may_not_have_downloaded_completely_download))
                        .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.ui_download_again)) { _, _ ->
                            toast(context.getString(R.string.ui_downloading_the_handwriting_model_again))
                            KoreanInk.reinstall { r -> if (!isDisposed) toast(if (r.isSuccess) context.getString(R.string.ui_model_downloaded_try_again) else context.getString(R.string.ui_could_not_download_the_model_check_your_connection)) }
                        }.show()
                })
            }
        }
        inkBusy = true
        KoreanInk.ready { ready ->
            if (!current()) { inkBusy = false; return@ready }
            ready.fold({ installed ->
                if (installed) recognize()
                else {
                    inkBusy = false
                    PenDialog.Builder(context).setTitle(context.getString(R.string.ui_handwriting_recognition_model))
                        .setMessage(context.getString(R.string.ui_download_about_20_mb_once_your_handwriting_stays_on_the_device_an))
                        .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.ui_download_2)) { _, _ ->
                            if (!current() || inkBusy) return@setPositiveButton
                            inkBusy = true
                            toast(context.getString(R.string.ui_downloading_the_handwriting_model))
                            KoreanInk.download { result ->
                                if (current() && result.isSuccess) recognize()
                                else {
                                    inkBusy = false
                                    if (!isDisposed) toast(if (result.isSuccess) context.getString(R.string.ui_model_downloaded_tap_again_to_continue)
                                        else context.getString(R.string.ui_could_not_download_the_model_check_your_connection))
                                }
                            }
                        }.show()
                }
            }, { inkBusy = false; toast(context.getString(R.string.ui_could_not_check_the_handwriting_model)) })
        }
    }

    private fun showInkText(candidates: List<String>, slot: Int) {
        val form = ui.stack().apply { ui.pad(this, 20, 8) }
        val entry = EditText(context).apply {
            contentDescription = context.getString(R.string.ui_edit_recognized_text); minLines = 2
            setText(candidates.first())
        }
        if (candidates.size > 1) ui.add(form, ui.button(context.getString(R.string.ui_other_suggestions), style = "outline") {
            PenDialog.Builder(context).setTitle(context.getString(R.string.ui_recognition_suggestions)).setItems(candidates.toTypedArray()) { _, which ->
                entry.setText(candidates[which])
            }.show()
        }, WRAP, 42)
        ui.add(form, entry, FILL, WRAP)
        fun valid() = !isDisposed && notebook.page == slot
        PenDialog.Builder(context).setTitle(context.getString(R.string.ui_convert_handwriting_to_text)).setView(form)
            .setMessage(context.getString(R.string.ui_the_original_handwriting_is_kept))
            .setNegativeButton(context.getString(R.string.c_close), null)
            .setNeutralButton(context.getString(R.string.tool_copy)) { _, _ ->
                if (valid()) context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.label_penlens_handwriting), entry.text.toString()))
            }
            .setPositiveButton(context.getString(R.string.ocr_insert)) { _, _ -> if (valid()) insertTyped(entry.text.toString()) }.show()
    }

    private fun recognizeRegion(range: Region) {
        if (ocrBusy || isDisposed || !::paper.isInitialized) return
        if (notebook.kind == Kind.PDF) {
            ocrBusy = true
            updateRangeTray()
            pdf.textWithin(notebook.id, notebook.page, range) { found ->
                if (isDisposed) return@textWithin
                ocrBusy = false
                val text = found?.trim().orEmpty()
                if (text.isNotEmpty()) { updateRangeTray(); showReadText(context.getString(R.string.ui_pdf_text_2), text) } else recognizePicture(range)
            }
            return
        }
        recognizePicture(range)
    }

    private fun showReadText(title: String, recognized: String) {
        val view = ui.text(recognized, 15).apply { setTextIsSelectable(true); ui.pad(this, 20, 14) }
        PenDialog.Builder(context).setTitle(title).setView(ScrollView(context).apply { addView(view) })
            .setNegativeButton(context.getString(R.string.c_close), null)
            .setNeutralButton(context.getString(R.string.tool_copy)) { _, _ ->
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Penbrim OCR", recognized))
            }
            .setPositiveButton(context.getString(R.string.ocr_insert)) { _, _ -> insertTyped(recognized.take(TypedBlock.MAX_TEXT_POINTS)) }
            .show()
    }

    private fun recognizePicture(range: Region) {
        if (ocrBusy || isDisposed || !::paper.isInitialized) return
        readBitmap(paper.crop(range))
    }

    private fun readBitmap(crop: Bitmap) {
        if (ocrBusy || isDisposed || !::paper.isInitialized) return
        if (crop.width < 32 || crop.height < 32) { toast(context.getString(R.string.ui_select_a_larger_area)); return }
        ocrBusy = true
        updateRangeTray()
        val byAi = aiReader?.invoke(crop) { result ->
            if (isDisposed) return@invoke
            ocrBusy = false
            updateRangeTray()
            result.fold({ text -> if (text.isBlank()) toast(context.getString(R.string.ed2_no_readable_text)) else showReadText(context.getString(R.string.ed2_read_text), text) },
                { toast(it.shown(context) ?: context.getString(R.string.ed2_read_failed)) })
        } == true
        if (byAi) { toast(context.getString(R.string.ed2_reading_with_ai)); return }
        toast(context.getString(R.string.ui_reading_text_on_this_device))
        val request = ocr.recognize(crop) { result ->
            if (isDisposed) return@recognize
            ocrBusy = false
            updateRangeTray()
            when (result) {
                is OcrResult.Success -> showReadText(context.getString(R.string.label_recognized_text), result.text)
                OcrResult.Empty -> toast(context.getString(R.string.ui_no_readable_text_found))
                is OcrResult.Failure -> toast(context.getString(R.string.ocr_try_another_area))
            }
        }
        cancelOcr = request::cancel
    }

    fun followRecording(anchor: RecordingTimeline.Anchor) {
        if (isDisposed || anchor.page !in 0 until notebook.pages || !::paper.isInitialized) return
        currentAnchor = anchor
        val point = if (anchor.x != null && anchor.y != null) Point(anchor.x, anchor.y) else null
        if (anchor.page != notebook.page) paper.showSlot(anchor.page, point)
        paper.followRecording(point)
    }

    fun clearRecordingAnchor() {
        currentAnchor = null
        if (::paper.isInitialized) { paper.followRecording(null); paper.replay = null }
    }

    fun replay(moment: kr.penlens.render.InkReplay?) {
        if (!isDisposed && ::paper.isInitialized) paper.replay = moment
    }

    fun pageShapesChanged() { if (::paper.isInitialized) paper.shapesChanged() }

    fun reloadNote(next: Notebook) {
        if (isDisposed) return
        editor.replacePageMetadata(next)
        slotOrder = displayOrder(notebook)
        template = runCatching(currentTemplate).getOrDefault(PaperTemplate.DEFAULT)
        paperColor = readPaperColor()
        clearThumbs()
        bookmarkCache = null
        lockCache = null
        if (notesLayerLazy.isInitialized()) notesLayer.load(readPageNotes())
        if (::paper.isInitialized) { paper.lockedIds = locks(); paper.reload() }
        updateBookmark()
    }

    fun finishTyping() { if (textEditor.active) textEditor.commit() }

    fun dispose() {
        if (notesLayerLazy.isInitialized()) notesLayer.flush()
        tutorStop?.complete(Unit); tutorStop = null; tutorToken = null
        if (tutorLazy.isInitialized()) tutorLayer.release()
        dictation?.let { live -> live.onChange = null; live.stop(LiveListening.Use.DICTATION) }
        finishTyping()
        if (searching) search.stop()
        inkIndex?.close(); inkIndex = null
        isDisposed = true
        popup?.dismiss()
        wordCard?.dismiss(); wordRequest?.cancel(); wordRequest = null
        if (chatPanelLazy.isInitialized()) chatPanel.dispose()
        cancelOcr?.invoke(); cancelOcr = null
        cancelPageTranslation()
        if (editor.tool == Tool.PEN || editor.tool == Tool.HIGHLIGHTER) inkInput.remember(currentPen())
        rememberView()
        if (::paper.isInitialized) { paper.removeCallbacks(thumbRefresh); paper.release() }
        thumbs.evictAll()
        imageCache.evictAll()
        io.shutdown()
        webTranslate.shutdown()
    }

    private fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()

    private val viewPrefs = context.getSharedPreferences("penlens-note-view", android.content.Context.MODE_PRIVATE)
    private var viewRestored = false
    private fun restoreView() {
        if (viewRestored || !::paper.isInitialized) return
        viewRestored = true
        val id = notebook.id
        val zoom = viewPrefs.getFloat("zoom-$id", 1f).takeIf { it.isFinite() && it > 0f } ?: 1f
        val x = viewPrefs.getFloat("x-$id", Float.NaN); val y = viewPrefs.getFloat("y-$id", Float.NaN)
        val spot = if (viewPrefs.getInt("slot-$id", -1) == notebook.page && x.isFinite() && y.isFinite()) Point(x, y, 1f) else null
        if (zoom != 1f || spot != null) paper.post {
            if (isDisposed) return@post
            if (zoom != 1f) paper.zoomTo(zoom)
            paper.scrollToSlot(notebook.page, spot)
        }
    }

    fun rememberView() {
        if (!::paper.isInitialized || !viewRestored) return
        val edit = viewPrefs.edit().putFloat("zoom-${notebook.id}", paper.zoom)
        paper.viewSpot()?.let { (slot, at) ->
            edit.putInt("slot-${notebook.id}", slot).putFloat("x-${notebook.id}", at.x).putFloat("y-${notebook.id}", at.y)
        }
        edit.apply()
    }

    companion object {
        private const val RAIL_THUMB = 96
        private val LOCK_ID = Regex("[0-9a-f-]{36}")
        private const val RANGE_QUESTION = "range_explain"
        private const val PDF_QUESTION = "pdf_ask"
        const val DEVICE_TRANSLATE = "device"
        const val GOOGLE_WEB = "google-web"
        private const val DICTATION_PARAGRAPH_GAP = 4_000L
        private const val BODY_LEFT = .045f
        private const val BODY_RIGHT = .955f
        private const val BODY_TOP = .035f
        private const val PLACE_MARK_MILLIS = 8_000L
        private const val SPLITTER = 12
        private val MEMO_LABELS = listOf("시험 중요" to R.string.memo_exam, "다시 듣기" to R.string.memo_review, "질문할 것" to R.string.memo_question, "과제" to R.string.memo_assignment)
        private const val DICTATION_WIDTH = 640
        private const val LECTURE_TEXT_MAX = 8 * 1024 * 1024
        private const val DICTATION_LINES_DP = 78
        private val SWITCHES = setOf(ToolItem.SHAPE, ToolItem.CANVAS_LOCK, ToolItem.FINGER)
    }
}

internal enum class ImagePick { GALLERY, CAMERA, PAGE_IMAGES, PAGE_PDF }

internal const val PDF_PAGE_LIMIT = 100
