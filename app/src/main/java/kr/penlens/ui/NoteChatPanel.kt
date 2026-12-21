package kr.penlens.ui

import android.content.Context
import android.graphics.Bitmap
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.roundToInt
import android.widget.Toast
import kr.penlens.R
import kr.penlens.assist.CatchUp
import kr.penlens.assist.LecturePlace
import kr.penlens.context.ConversationSpace
import kr.penlens.domain.Provider
import kr.penlens.provider.ModelApi

internal class NoteChatPanel(
    private val ui: Ui,
    private val providerReady: (Provider) -> Boolean,
    private val supportsSearch: (Provider) -> Boolean,
    private val activeSpace: () -> ConversationSpace,
    private val pageName: () -> String,
    private val hasRegion: () -> Boolean,
    private val capture: (Scope) -> Snapshot?,
    private val send: (Request, (Result<List<String>>) -> Unit) -> Unit,
    private val onClose: () -> Unit,
    private val settings: () -> Unit,
    private val manageConversation: ((String?) -> Unit) -> Unit,
    private val ownerScope: () -> String,
    private val newConversation: () -> Unit,
    private val flipSide: (() -> Unit)? = null,
    private val currentContextName: String? = null,
    private val allowRegion: Boolean = true,
    private val offerScreen: Boolean = true,
    private val sourcePage: () -> Int? = { null },
    private val openOrigin: ((String, kr.penlens.context.Turn) -> Unit)? = null,
    private val describe: (() -> String?)? = null,
    private val models: ModelChoice? = null,
    private val notePdf: Boolean = false,
    private val place: ((LecturePlace.Place) -> Unit)? = null,
    private val memo: ((String, String) -> Unit)? = null,
    private val tools: ((View) -> Unit)? = null,
    private val pin: ((String, String) -> Unit)? = null,
    private val remember: ((String) -> Unit)? = null,
    private val threads: Threads? = null,
    private val title: (() -> String)? = null,
    private val ai: Tools? = null,
) {
    class Tools(
        val attach: (Boolean, (List<ChatAttachment>) -> Unit) -> Unit,
        val compact: (Provider, String, (Result<String>) -> Unit) -> Unit,
        val contextWindow: (Provider) -> Int?,
        val suggest: (SuggestAsk, (Result<List<String>>) -> Unit) -> Boolean = { ask, _ -> ask.picture?.recycle(); false },
        val suggestOn: () -> Boolean = { false },
        val setSuggestOn: (Boolean) -> Unit = {},
        val fileOf: (kr.penlens.context.TurnFile) -> java.io.File? = { null },
        val openFile: (kr.penlens.context.TurnFile, java.io.File) -> Unit = { _, _ -> },
    )

    class SuggestAsk(val picture: Bitmap?, val text: String?, val quote: String?, val recent: List<String>, val provider: Provider?)
    class Threads(
        val add: (String) -> Unit, val setHistory: (Boolean) -> Unit, val setMemo: (String, Boolean) -> Unit,
        val select: (String) -> Unit, val remove: (String) -> Unit, val rename: (String, String) -> Unit,
        val addMemo: (String) -> Unit, val editMemo: (String, String) -> Unit, val removeMemo: (String) -> Unit,
    )

    class ModelChoice(
        val current: (Provider) -> String,
        val label: (Provider) -> String,
        val effort: (Provider) -> String,
        val efforts: (Provider, String) -> List<String>,
        val load: (Provider, Boolean, (CatalogView) -> Unit) -> Unit,
        val choose: (Provider, String) -> Unit,
        val chooseEffort: (Provider, String) -> Unit,
    )

    enum class Scope { PAGE, REGION, NONE }
    data class Snapshot(val label: String, val image: Bitmap, val region: Boolean = false, val displayLabel: String = label)
    data class Request(val provider: Provider, val query: String, val context: Snapshot?,
                       val includeReferences: Boolean, val web: Boolean, val conversationId: String,
                       val notes: String? = null, val pdf: Boolean = false,
                       val lecture: String? = null,
                       val lecturePages: Boolean = false,
                       val again: Int? = null,
                       val typed: Boolean = false, val id: String = java.util.UUID.randomUUID().toString(),
                       val stop: java.util.concurrent.CompletableFuture<Unit> = java.util.concurrent.CompletableFuture(), val replyTo: String? = null, val ownerScope: String = "", val pageSlot: Int? = null,
                       val attachments: List<ChatAttachment> = emptyList(),
                       val quote: String? = null)
    class Prepared(val query: String, val lecture: String, val pages: String = "", val bare: String = "")

    private val context get() = ui.context
    private val prefs = ui.context.getSharedPreferences("penlens-ai-panel", Context.MODE_PRIVATE)
    private val services = listOf(Provider.OPENAI, Provider.CHATGPT, Provider.CLAUDE, Provider.GEMINI, Provider.COMPATIBLE)
    private var provider: Provider? = services.firstOrNull { it.name == prefs.getString("provider", null) }
    private var shareScreen = prefs.getBoolean("share-screen", true)
    private var shareRegion = prefs.getBoolean("share-region", true)
    private var shareNote = prefs.getBoolean("share-note", true)
    private var sharePdf = prefs.getBoolean("share-pdf", true)
    private class Composer(var draft: String) {
        var sending: Request? = null
        var status: String? = null
        var failure: String? = null
        var visual: Snapshot? = null
        var replyTo: String? = null
        var quote: String? = null
        var deleted = false
        val attached = mutableListOf<ChatAttachment>()
    }
    private val drafts = context.getSharedPreferences(DRAFTS, Context.MODE_PRIVATE)
    private val composers = mutableMapOf<String, Composer>()
    private var threadId = activeSpace().active
    private var scopeKey = ownerScope()
    private fun composer(id: String, scope: String = scopeKey) = inFlight["$scope/$id"] ?: composers.getOrPut("$scope/$id") {
        Composer(drafts.getString("$scope/$id", "").orEmpty()).apply { quote = drafts.getString("$scope/$id$QUOTE_KEY", null) }
    }
    private var session = composer(threadId)
    private val busy get() = session.sending != null
    private var targetTurn: String? = null
    private fun saveDraft(id: String, value: String, scope: String = scopeKey) {
        val key = "$scope/$id"
        if (drafts.getString(key, "").orEmpty() != value) drafts.edit().putString(key, value.ifEmpty { null }).apply()
    }
    private fun saveQuote(owner: Composer, id: String = threadId, scope: String = scopeKey) {
        drafts.edit().putString("$scope/$id$QUOTE_KEY", owner.quote).apply()
    }
    private fun select(id: String) {
        val scope = ownerScope()
        if (id == threadId && scope == scopeKey) return
        saveDraft(threadId, session.draft)
        threadId = id
        scopeKey = scope
        shownChat = null
        session = composer(id)
        suggestToken++; suggesting = false; suggestKey = null
        suggested = emptyList(); suggestFailure = null
        paintSuggest?.invoke()
    }
    fun showSession(turn: String? = null) {
        select(activeSpace().active)
        targetTurn = turn
        refresh()
    }
    fun regenerate(turn: kr.penlens.context.Turn) {
        val index = activeSpace().current.turns.indexOfFirst { it.id == turn.id }
        if (index >= 0) chosen { regenerate(turn) }?.let { again(index, turn.question, it, false) }
    }
    fun seed(text: String, parent: String? = null) {
        session.replyTo = parent
        if (text.isNotEmpty()) session.draft = text
        refresh()
    }

    fun quote(text: String) {
        if (disposed) return
        val passage = kr.penlens.context.Quotes.clean(text).ifEmpty { return }
        session.quote = passage
        saveQuote(session)
        paintQuote?.invoke()
        focusInput(keyboard = true)
        suggestLater()
    }

    private fun suggestLater() {
        later.removeCallbacks(suggestSoon)
        if (disposed || mainView == null) return
        if (ai?.suggestOn?.invoke() != true) {
            if (suggested.isNotEmpty() || suggestFailure != null) { suggested = emptyList(); suggestFailure = null; suggestKey = null }
            paintSuggest?.invoke(); return
        }
        later.postDelayed(suggestSoon, SUGGEST_DELAY)
    }

    private fun turnSuggest(on: Boolean) {
        val tools = ai ?: return
        tools.setSuggestOn(on)
        later.removeCallbacks(suggestSoon)
        suggestToken++; suggesting = false; suggestKey = null
        suggested = emptyList(); suggestFailure = null
        if (on) suggest(false) else paintSuggest?.invoke()
        syncComposer?.invoke()
    }

    private fun suggest(force: Boolean) {
        val tools = ai ?: return
        if (disposed || mainView == null) return
        if (!tools.suggestOn()) { suggested = emptyList(); suggestFailure = null; paintSuggest?.invoke(); return }
        if (busy || asking) return
        val quote = session.quote
        val turns = activeSpace().current.turns
        val key = listOf(scopeKey, threadId, sourcePage()?.toString() ?: pageName(), quote?.hashCode(), turns.size).joinToString("|")
        if (!force && key == suggestKey) return
        val token = ++suggestToken
        suggestKey = key; suggesting = true; suggestFailure = null
        paintSuggest?.invoke()
        val picture = if (offerScreen) capture(Scope.PAGE)?.image else null
        val recent = turns.takeLast(3).map { kr.penlens.context.Quotes.question(it.question) }
        val sent = tools.suggest(SuggestAsk(picture, describe?.invoke(), quote, recent, readyProvider())) { result ->
            if (token != suggestToken || disposed) return@suggest
            suggesting = false
            result.onSuccess { suggested = it; suggestFailure = if (it.isEmpty()) context.getString(R.string.label_no_reply_received) else null }
                .onFailure { suggestFailure = it.shown(context).orEmpty(); suggestKey = null }
            paintSuggest?.invoke()
        }
        if (!sent) { suggesting = false; suggestKey = null; paintSuggest?.invoke() }
    }

    private fun suggestStrip(): View = with(ui) {
        val strip = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; visibility = View.GONE
            contentDescription = context.getString(R.string.suggest_heading)
        }
        val chips = row()
        strip.addView(chips)
        fun chip(words: String, color: Int, spoken: String?, click: () -> Unit) = text(words, 13, color).apply {
            maxWidth = dp(300); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(dp(1).toFloat(), 1f); pad(this, 12, 7)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x14)),
                shape(Palette.paper, 15, Palette.border), null)
            contentDescription = spoken
            setOnClickListener { click() }
        }
        paintSuggest = {
            chips.removeAllViews()
            val on = ai?.suggestOn?.invoke() == true
            strip.visibility = if (on && (suggesting || suggested.isNotEmpty() || suggestFailure != null)) View.VISIBLE else View.GONE
            if (strip.visibility == View.VISIBLE) {
                add(chips, iconMark(R.drawable.ic_sparkles, Palette.accent).apply { pad(this, 0, 0) }, 16, 16, right = 8)
                when {
                    suggesting -> add(chips, text(context.getString(R.string.suggest_loading), 13, Palette.muted), WRAP, WRAP)
                    suggestFailure != null -> add(chips, chip(context.getString(R.string.suggest_failed, suggestFailure).take(90), Palette.muted,
                        context.getString(R.string.suggest_again)) { suggest(true) }, WRAP, WRAP)
                    else -> {
                        suggested.forEach { q ->
                            val c = chip(q, Palette.ink, context.getString(R.string.suggest_send_desc, q)) { ask(q) }
                            c.setOnLongClickListener {
                                input?.let { field -> field.setText(q); field.setSelection(field.length()) }
                                focusInput(keyboard = true); true
                            }
                            add(chips, c, WRAP, WRAP, right = 6)
                        }
                        add(chips, icon(R.drawable.ic_refresh_cw, context.getString(R.string.suggest_again), tint = Palette.muted) {
                            suggest(true)
                        }, 32, 32)
                    }
                }
            }
        }
        paintSuggest?.invoke()
        strip
    }
    private var asking = false
    private var references = true
    private var web = prefs.getBoolean("web-search", false)
    private var disposed = false
    private var paintContext: (() -> Unit)? = null
    private var emptyHeading: android.widget.TextView? = null
    private var emptyAlong: android.widget.TextView? = null
    private var paintSubbar: (() -> Unit)? = null
    private var paintAttachTool: (() -> Unit)? = null
    private var compacting = false
    private var input: EditText? = null
    private var paintMessages: (() -> Unit)? = null
    private var shownTurns = SHOWN_TURNS
    private var shownChat: String? = null
    private var syncComposer: (() -> Unit)? = null
    private var paintSend: (() -> Unit)? = null
    private var answers: AnswerViews? = null
    private var drawerHost: android.widget.FrameLayout? = null
    private var mainView: View? = null
    private var drawer: View? = null
    private fun answerPages() = answers ?: AnswerViews(context, onQuote = ::quote).also { answers = it }
    private var paintQuote: (() -> Unit)? = null

    private var suggested: List<String> = emptyList()
    private var suggestKey: String? = null
    private var suggesting = false
    private var suggestFailure: String? = null
    private var suggestToken = 0
    private var paintSuggest: (() -> Unit)? = null
    private val later = android.os.Handler(android.os.Looper.getMainLooper())
    private val suggestSoon = Runnable { suggest(false) }

    fun dispose() {
        disposed = true
        hidden()
    }
    fun hidden() {
        saveDraft(threadId, session.draft)
        drawerHost = null; mainView = null; drawer = null; emptyHeading = null; emptyAlong = null; paintSend = null; paintContext = null; paintSubbar = null
        input = null; paintMessages = null; syncComposer = null; paintQuote = null; paintSuggest = null
        later.removeCallbacks(suggestSoon)
        if (suggesting) { suggestToken++; suggesting = false; suggestKey = null }
        answers?.release(); answers = null
    }
    private fun jumpButton(icon: Int, description: String) = ui.icon(icon, description) {}.apply {
        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.accentA(0x24)),
            ui.shape(Palette.glass(0xF2), 20, Palette.border), ui.shape(Palette.paper, 20))
        elevation = ui.dp(3).toFloat()
        visibility = View.INVISIBLE
    }

    private fun refresh() { paintSubbar?.invoke(); paintMessages?.invoke(); syncComposer?.invoke(); pageChanged() }

    fun reload() { if (!disposed) refresh() }

    val waiting get() = busy || asking


    fun selectVisual(snapshot: Snapshot) { session.visual = snapshot; pageChanged() }

    fun shareRange() { session.visual = null; shareRegion = true; prefs.edit().putBoolean("share-region", true).apply() }

    fun pageChanged() { paintContext?.invoke(); suggestLater() }

    private fun screenName() = currentContextName ?: context.getString(R.string.chat_visible_screen)
    private fun displayName(p: Provider) = if (p == Provider.COMPATIBLE) context.getString(R.string.chat2_other_api) else shortName(p)
    private fun pdfOffered() = notePdf && readyProvider() != Provider.COMPATIBLE

    private fun goesAlong(): List<String> {
        val region = allowRegion && hasRegion()
        val memos = activeSpace().memories.count { it.included }
        return buildList {
            val visual = session.visual
            if (visual != null) add(visual.displayLabel)
            else if (region && shareRegion) add(context.getString(R.string.chat_ctx_range)) else if (!region && offerScreen && shareScreen) add(screenName())
            if (shareNote && describe != null) add(context.getString(R.string.chat_note_attachment, pageName()))
            if (pdfOffered() && sharePdf) add(context.getString(R.string.chat_ctx_pdf))
            addAll(attachedNames(session.attached))
            if (references && memos > 0) add(context.resources.getQuantityString(R.plurals.chat2_memos_count, memos, memos))
        }
    }

    private fun attachedNames(list: List<ChatAttachment>): List<String> {
        val pictures = list.count { it.kind == ChatAttachment.Kind.PICTURE }
        return listOfNotNull(pictures.takeIf { it > 0 }?.let { context.getString(R.string.ai_attach_pictures_count, it) }) +
            list.filter { it.kind != ChatAttachment.Kind.PICTURE }.map { it.name }
    }

    private fun addAttachments(owner: Composer, picked: List<ChatAttachment>) {
        var pictures = owner.attached.count { it.kind == ChatAttachment.Kind.PICTURE }
        var files = owner.attached.size - pictures
        var dropped = 0
        for (item in picked) {
            val picture = item.kind == ChatAttachment.Kind.PICTURE
            if (picture && pictures >= kr.penlens.provider.ChatLimits.PICTURES || !picture && files >= kr.penlens.provider.ChatLimits.FILES) { dropped++; continue }
            owner.attached += item
            if (picture) pictures++ else files++
        }
        if (dropped > 0) toast(context.getString(R.string.ai_attach_too_many, kr.penlens.provider.ChatLimits.PICTURES, kr.penlens.provider.ChatLimits.FILES))
        if (!disposed) { paintAttachTool?.invoke(); pageChanged() }
    }

    private fun openAttach(anchor: View) {
        val tools = ai ?: return
        val owner = session
        ui.menuCard(anchor, side = android.view.Gravity.START, groups = listOf(listOf(
            MenuEntry(context.getString(R.string.ai_attach_picture), R.drawable.ic_image) { tools.attach(true) { addAttachments(owner, it) } },
            MenuEntry(context.getString(R.string.ai_attach_file), R.drawable.ic_file_text) { tools.attach(false) { addAttachments(owner, it) } })), width = 240)
    }

    private fun floatOver(anchor: View, content: View, width: Int, alignEnd: Boolean = false, below: Boolean = false): android.widget.PopupWindow {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = true; addView(content) }
        val card = android.widget.FrameLayout(context).apply {
            background = ui.shape(Palette.paper, 16, Palette.border)
            elevation = ui.dp(10).toFloat(); clipToOutline = true
            addView(scroll)
        }
        card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val top = anchor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars())?.top ?: 0
        val bottom = anchor.rootView.height - (anchor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars())?.bottom ?: 0)
        val room = if (below) bottom - (at[1] + anchor.height) - ui.dp(12) else at[1] - top - ui.dp(12)
        val height = minOf(card.measuredHeight, room, ui.dp(520))
        return android.widget.PopupWindow(card, width, height, true).apply {
            elevation = ui.dp(10).toFloat(); isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            showAsDropDown(anchor, if (alignEnd) anchor.width - width else 0, if (below) ui.dp(6) else -(anchor.height + height + ui.dp(6)))
        }
    }

    private val thumbnails = android.util.LruCache<String, Bitmap>(30)
    private val thumbnailWork by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private fun thumbnail(view: ImageView, file: java.io.File) {
        val key = file.path + "#" + file.lastModified()
        thumbnails.get(key)?.let { view.setImageBitmap(it); return }
        view.tag = key
        val edge = ui.dp(56) * 2
        thumbnailWork.execute {
            val picture = runCatching {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val long = maxOf(info.size.width, info.size.height)
                    if (long > edge) decoder.setTargetSampleSize(long / edge)
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull() ?: return@execute
            view.post {
                thumbnails.put(key, picture)
                if (view.tag == key) view.setImageBitmap(picture)
            }
        }
    }

    private fun rowRipple() = android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)), null, ui.shape(Palette.paper, 0))

    private fun openContext(anchor: View) {
        if (disposed) return
        val space = activeSpace()
        var window: android.widget.PopupWindow? = null
        val col = ui.stack()
        val head = ui.row().apply { ui.pad(this, 16, 0, 6, 0) }
        ui.add(head, ui.text(context.getString(R.string.chat2_context_title), 14, Palette.ink, true), 0, WRAP, 1f)
        ui.add(head, ui.icon(R.drawable.ic_x, context.getString(R.string.c_close), tint = Palette.muted) { window?.dismiss() }, 40, 40)
        ui.add(col, head, FILL, 48)
        ui.line(col)
        val list = ui.stack().apply { ui.pad(this, 0, 4) }
        fun item(name: String, about: String, on: Boolean?, picture: Bitmap? = null, toggle: ((Boolean) -> Unit)? = null): android.widget.TextView {
            val line = ui.row().apply { ui.pad(this, 16, 10, 14, 10) }
            picture?.let {
                ui.add(line, ImageView(context).apply {
                    setImageBitmap(it); scaleType = ImageView.ScaleType.CENTER_CROP
                    background = ui.shape(Palette.paper, 6, Palette.border); clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, 44, 32, right = 12)
            }
            val words = ui.stack()
            val heading = ui.text(name, 14, Palette.ink, true)
            ui.add(words, heading, FILL, WRAP)
            ui.add(words, ui.text(about, 12, Palette.quiet).apply { setLineSpacing(ui.dp(2).toFloat(), 1f) }, FILL, WRAP, top = 3)
            ui.add(line, words, 0, WRAP, 1f)
            if (on != null && toggle != null) {
                val switch = android.widget.Switch(context).apply {
                    isChecked = on; contentDescription = name
                    setOnCheckedChangeListener { _, value -> toggle(value); pageChanged() }
                }
                ui.add(line, switch, WRAP, WRAP, left = 10)
                line.setOnClickListener { switch.toggle() }
                line.background = rowRipple()
            }
            ui.add(list, line, FILL, WRAP)
            return heading
        }
        fun thumb(scope: Scope): Bitmap? = runCatching { capture(scope) }.getOrNull()?.image?.let { full ->
            val w = ui.dp(88); val h = ui.dp(64)
            val scale = maxOf(w.toFloat() / full.width, h.toFloat() / full.height)
            Bitmap.createScaledBitmap(full, (full.width * scale).toInt().coerceAtLeast(1), (full.height * scale).toInt().coerceAtLeast(1), true)
                .also { if (it !== full) full.recycle() }
        }
        val region = allowRegion && hasRegion()
        val visual = session.visual
        if (visual != null) item(visual.displayLabel, context.getString(R.string.chat2_attached_image), true) {
            if (!it) { session.visual = null; window?.dismiss(); pageChanged() }
        } else if (region) item(context.getString(R.string.chat_ctx_range), context.getString(R.string.chat2_range_image_about), shareRegion, thumb(Scope.REGION)) {
            shareRegion = it; prefs.edit().putBoolean("share-region", it).apply()
        } else if (offerScreen) item(screenName(), if (describe != null) context.getString(R.string.chat2_page_image_about, pageName()) else context.getString(R.string.chat2_screen_image_about),
            shareScreen, thumb(Scope.PAGE)) {
            shareScreen = it; prefs.edit().putBoolean("share-screen", it).apply()
        }
        if (describe != null) item(context.getString(R.string.chat2_this_note_item, pageName()), context.getString(R.string.chat2_note_text_about), shareNote) {
            shareNote = it; prefs.edit().putBoolean("share-note", it).apply()
        }
        if (pdfOffered()) item(context.getString(R.string.chat_ctx_pdf), context.getString(R.string.chat2_pdf_about), sharePdf) {
            sharePdf = it; prefs.edit().putBoolean("share-pdf", it).apply()
        }
        val owner = session
        owner.attached.toList().forEach { file ->
            val about = context.getString(when (file.kind) {
                ChatAttachment.Kind.PICTURE -> R.string.ai_attach_picture_about
                ChatAttachment.Kind.PDF -> R.string.ai_attach_pdf_about
                ChatAttachment.Kind.TEXT -> R.string.ai_attach_text_about
            })
            item(file.name, about, true) { on -> if (!on) { owner.attached.remove(file); paintAttachTool?.invoke() } }
        }
        val memos = space.memories
        if (memos.isNotEmpty()) {
            var picked = memos.count { it.included }
            val heading = item(context.getString(R.string.chat2_note_memos_picked, picked, memos.size), context.getString(R.string.chat2_checked_memos_go), null)
            val box = ui.stack().apply { background = ui.shape(Palette.bg, 10, Palette.border); ui.pad(this, 8, 4) }
            memos.forEach { memo ->
                ui.add(box, CheckBox(context).apply {
                    text = memo.text; textSize = 13f; setTextColor(Palette.ink); maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    isChecked = memo.included; isEnabled = threads != null
                    setOnCheckedChangeListener { _, value ->
                        threads?.setMemo?.invoke(memo.id, value)
                        picked += if (value) 1 else -1
                        heading.text = context.getString(R.string.chat2_note_memos_picked, picked, memos.size)
                        paintSubbar?.invoke(); pageChanged()
                    }
                }, FILL, WRAP)
            }
            ui.add(list, box, FILL, WRAP, left = 16, right = 16, bottom = 6)
        }
        threads?.let { t ->
            item(context.getString(R.string.chat2_send_prior_turns), context.getString(R.string.chat2_send_prior_turns_about), space.current.includePriorTurns) { t.setHistory(it) }
        }
        ui.add(col, list, FILL, WRAP)
        val foot = ui.text(context.getString(R.string.chat2_context_foot), 12, Palette.quiet).apply {
            setBackgroundColor(Palette.bg); ui.pad(this, 16, 10)
        }
        ui.add(col, foot, FILL, WRAP)
        window = floatOver(anchor, col, anchor.width)
    }

    private class Totals(chat: kr.penlens.context.Conversation) {
        val counted = chat.turns.mapNotNull { it.usage }
        val input = counted.sumOf { it.input }
        val cached = counted.sumOf { it.cached }
        val output = counted.sumOf { it.output }
        val priced = counted.mapNotNull { u -> kr.penlens.provider.ApiPrices.chat(u.model, u.input, u.cached, u.output)?.let { u to it } }
        val billed = priced.filterNot { it.first.plan }.sumOf { it.second }
        val plan = priced.filter { it.first.plan }.sumOf { it.second }
        val unpriced = counted.filter { u -> kr.penlens.provider.ApiPrices.tokensFor(u.model) == null }.map { it.model }.distinct()
        val last = chat.turns.lastOrNull { it.usage != null }?.usage
        val cacheRate get() = if (input > 0) cached.toDouble() / input else 0.0
    }

    private fun tokens(n: Long): String = when {
        n >= 1_000_000 -> String.format(java.util.Locale.US, "%.2fM", n / 1e6)
        n >= 10_000 -> String.format(java.util.Locale.US, "%.0fk", n / 1e3)
        n >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", n / 1e3)
        else -> n.toString()
    }

    private fun money(d: Double): String = when {
        d <= 0.0 -> "$0"
        d < 0.01 -> String.format(java.util.Locale.US, "$%.4f", d)
        d < 1.0 -> String.format(java.util.Locale.US, "$%.3f", d)
        else -> String.format(java.util.Locale.US, "$%.2f", d)
    }

    private fun percent(rate: Double) = String.format(java.util.Locale.US, "%.0f%%", rate * 100)

    private fun usageLine(u: kr.penlens.provider.TurnUsage): String {
        val counts = context.getString(R.string.ai_usage_line, tokens(u.input), percent(u.cacheRate), tokens(u.output))
        val price = kr.penlens.provider.ApiPrices.chat(u.model, u.input, u.cached, u.output)
        val cost = when {
            price == null -> context.getString(R.string.ai_usage_no_price)
            u.plan -> context.getString(R.string.ai_usage_plan_cost, money(price))
            else -> money(price)
        }
        return "$counts, $cost"
    }

    private fun contextWords(sum: Totals): String {
        val last = sum.last ?: return context.getString(R.string.ai_meter_empty)
        val window = readyProvider()?.let { p -> ai?.contextWindow?.invoke(p) }
        return if (window != null) context.getString(R.string.ai_meter_context_of, tokens(last.input), tokens(window.toLong()))
            else context.getString(R.string.ai_meter_context, tokens(last.input))
    }

    private fun costWords(sum: Totals): String =
        if (sum.priced.isEmpty()) context.getString(R.string.ai_usage_cost_title) else money(sum.billed + sum.plan)

    private enum class Usage { CONTEXT, COST }

    private fun openUsage(anchor: View, show: Usage) {
        if (disposed) return
        val chat = activeSpace().current
        val sum = Totals(chat)
        var window: android.widget.PopupWindow? = null
        val col = ui.stack()
        val head = ui.row().apply { ui.pad(this, 16, 0, 6, 0) }
        val title = if (show == Usage.CONTEXT) R.string.ai_usage_context_title else R.string.ai_usage_cost_title
        ui.add(head, ui.text(context.getString(title), 14, Palette.ink, true), 0, WRAP, 1f)
        ui.add(head, ui.icon(R.drawable.ic_x, context.getString(R.string.c_close), tint = Palette.muted) { window?.dismiss() }, 40, 40)
        ui.add(col, head, FILL, 48)
        ui.line(col)
        val body = ui.stack().apply { ui.pad(this, 16, 10, 16, 12) }
        fun section(title: String?, lines: List<String>) {
            if (title != null) ui.add(body, ui.text(title, 13, Palette.ink, true), FILL, WRAP, top = 4)
            ui.add(body, ui.text(lines.joinToString("\n"), 13, Palette.muted).apply { setLineSpacing(ui.dp(3).toFloat(), 1f); setTextIsSelectable(true) },
                FILL, WRAP, top = 4, bottom = 10)
        }
        val provider = readyProvider()
        val windowSize = provider?.let { p -> ai?.contextWindow?.invoke(p) }
        if (show == Usage.CONTEXT) section(null, buildList {
            val last = sum.last
            if (last == null) add(context.getString(R.string.ai_usage_context_none))
            else {
                add(context.getString(R.string.ai_usage_context_last, tokens(last.input), percent(last.cacheRate)))
                if (windowSize != null) add(context.getString(R.string.ai_usage_context_window, tokens(windowSize.toLong()), percent(last.input.toDouble() / windowSize)))
                else add(context.getString(R.string.ai_usage_context_window_unknown))
            }
            add(context.getString(R.string.ai_usage_context_next))
        })
        if (show == Usage.COST) section(null, buildList {
            if (sum.counted.isEmpty()) add(context.getString(R.string.ai_usage_cost_none))
            else {
                add(context.getString(R.string.ai_usage_cost_answers, sum.counted.size, tokens(sum.input), tokens(sum.output)))
                add(context.getString(R.string.ai_usage_cost_cache, percent(sum.cacheRate), tokens(sum.cached)))
                if (sum.priced.any { !it.first.plan }) add(context.getString(R.string.ai_usage_cost_billed, money(sum.billed)))
                if (sum.priced.any { it.first.plan }) add(context.getString(R.string.ai_usage_cost_plan, money(sum.plan)))
                if (sum.unpriced.isNotEmpty()) add(context.getString(R.string.ai_usage_cost_unpriced, sum.unpriced.joinToString(", ")))
                add(context.getString(R.string.ai_usage_cost_note, kr.penlens.provider.ApiPrices.CHECKED))
            }
        })
        if (show == Usage.CONTEXT) section(context.getString(R.string.ai_usage_limits_title), listOfNotNull(
            context.getString(R.string.ai_limit_question, kr.penlens.context.ConversationStore.QUESTION_LIMIT),
            context.getString(R.string.ai_limit_note, kr.penlens.context.ConversationStore.CONTEXT_LIMIT),
            context.getString(R.string.ai_limit_history,
                "%,d".format(kr.penlens.context.ConversationStore.historyBudget(windowSize)), kr.penlens.context.ConversationStore.HISTORY_BLOCK),
            context.getString(R.string.ai_limit_memos, kr.penlens.context.ConversationStore.MEMO_BUDGET),
            provider?.let { p -> context.getString(R.string.ai_limit_pdf, kr.penlens.provider.ModelApi.pdfPageLimit(p, windowSize),
                kr.penlens.provider.ModelApi.pdfLimit(p) / (1024 * 1024)) },
            context.getString(R.string.ai_limit_attach, kr.penlens.provider.ChatLimits.PICTURES, kr.penlens.provider.ChatLimits.PICTURE_EDGE,
                kr.penlens.provider.ChatLimits.FILES, kr.penlens.provider.ChatLimits.TEXT_CHARS),
            provider?.takeIf { it != Provider.CHATGPT && supportsSearch(it) }
                ?.let { context.getString(R.string.ai_limit_web, ModelApi.WEB_SEARCH_CAP) }))
        ui.add(col, body, FILL, WRAP)
        val tools = ai
        if (tools != null && show == Usage.CONTEXT) {
            ui.line(col)
            val answered = chat.turns.count { it.answer.isNotEmpty() && (it.status == null || it.status == "complete") }
            val foot = ui.stack().apply { ui.pad(this, 16, 10, 16, 12); setBackgroundColor(Palette.bg) }
            ui.add(foot, ui.text(context.getString(R.string.ai_compact_about), 12, Palette.quiet).apply { setLineSpacing(ui.dp(2).toFloat(), 1f) }, FILL, WRAP, bottom = 8)
            val run = ui.button(context.getString(R.string.ai_compact), AiMark.icon, "outline", 13) {
                window?.dismiss()
                if (compacting || busy) return@button
                val chosen = chosen { openUsage(anchor, show) } ?: return@button
                val owner = threadId
                compacting = true
                toast(context.getString(R.string.ai_compact_working))
                tools.compact(chosen, owner) { result ->
                    compacting = false
                    result.onFailure { toast(it.shown(context) ?: context.getString(R.string.label_no_reply_received)) }
                    if (!disposed) refresh()
                }
            }
            run.isEnabled = answered > 0 && !busy && !compacting; run.alpha = if (run.isEnabled) 1f else .4f
            ui.add(foot, run, WRAP, 36)
            ui.add(col, foot, FILL, WRAP)
        }
        window = floatOver(anchor, col, ui.dp(340).coerceAtMost(context.resources.displayMetrics.widthPixels - ui.dp(24)), alignEnd = true, below = true)
    }

    private fun openQuick(anchor: View) {
        if (disposed) return
        var window: android.widget.PopupWindow? = null
        val col = ui.stack().apply { ui.pad(this, 0, 6) }
        fun entry(label: String, about: String, quick: Quick? = null, run: () -> Unit) {
            val r = ui.row().apply {
                ui.pad(this, 16, 9, if (quick != null) 6 else 16, 9); background = rowRipple()
                contentDescription = "$label: $about"
                setOnClickListener { window?.dismiss(); run() }
                if (quick != null) setOnLongClickListener { window?.dismiss(); editPrompt(quickId(quick), label, quick.prompt); true }
            }
            val words = ui.stack()
            ui.add(words, ui.text(label, 14, Palette.ink, true), FILL, WRAP)
            ui.add(words, ui.text(about, 12, Palette.quiet).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP, top = 3)
            ui.add(r, words, 0, WRAP, 1f)
            if (quick != null) ui.add(r, ui.icon(R.drawable.ic_pencil, context.getString(R.string.lec2_quick_draft_named, label), tint = Palette.muted) {
                window?.dismiss(); prepare(promptOf(quick))
            }, 36, 36, left = 6)
            ui.add(col, r, FILL, WRAP)
        }
        QUICK.forEach { q -> entry(context.getString(q.label), ownWording(q) ?: context.getString(q.about), q) { ask(promptOf(q)) } }
        ui.add(col, ui.text(context.getString(R.string.lec2_quick_hold), 12, Palette.quiet), FILL, WRAP, left = 16, right = 16, top = 4, bottom = 4)
        tools?.let { open ->
            ui.dots(col)
            entry(context.getString(R.string.chat2_ai_tools), context.getString(R.string.chat2_ai_tools_about)) { open(anchor) }
        }
        window = floatOver(anchor, col, ui.dp(272))
    }

    private fun newChat() {
        if (busy || asking) { toast(context.getString(R.string.ui_waiting_for_the_previous_reply)); return }
        if (activeSpace().current.turns.isEmpty()) { focusInput(); return }
        runCatching { newConversation() }.onSuccess { showSession(); focusInput() }
            .onFailure { toast(it.shown(context) ?: context.getString(R.string.chat2_new_chat_failed)) }
    }

    private fun effortName(): String? {
        val p = readyProvider() ?: return null
        val m = models ?: return null
        val model = m.current(p).ifBlank { return null }
        if (m.efforts(p, model).none { it != "auto" }) return null
        return ConnectionScreen.effortName(ui.context, m.effort(p), ModelApi.metadata(p, model))
    }

    private fun chooseEffort(anchor: View) {
        val p = readyProvider() ?: return
        val m = models ?: return
        val info = ModelApi.metadata(p, m.current(p))
        val levels = listOf("auto") + m.efforts(p, m.current(p)).filter { it != "auto" }.ifEmpty { return }
        val now = m.effort(p)
        ui.menuCard(anchor, listOf(levels.map { e ->
            MenuEntry(ConnectionScreen.effortName(ui.context, e, info), chosen = e == now) { m.chooseEffort(p, e); syncComposer?.invoke() }
        }), width = 200)
    }

    fun prepare(question: String) {
        if (disposed) return
        val typed = (input?.text?.toString() ?: session.draft).trimEnd()
        val text = if (typed.isEmpty()) question else typed + "\n" + question
        val field = input
        if (field != null) field.setText(text) else { session.draft = text; refresh() }
        focusInput(keyboard = true)
    }

    private val wordings = context.getSharedPreferences("penlens-quick-prompts", Context.MODE_PRIVATE)

    fun promptFor(id: String, fallback: String): String = wordings.getString(id, null) ?: fallback

    private fun quickId(q: Quick) = context.resources.getResourceEntryName(q.label)
    private fun promptOf(q: Quick) = promptFor(quickId(q), q.prompt)
    private fun ownWording(q: Quick): String? = wordings.getString(quickId(q), null)

    fun editPrompt(id: String, label: String, fallback: String, note: String = context.getString(R.string.lec2_quick_edit_note)) {
        if (disposed) return
        val field = EditText(context).apply {
            setText(promptFor(id, fallback)); setSelection(length()); textSize = 15f; setTextColor(Palette.ink)
            isSingleLine = false; minLines = 3; maxLines = 8; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(2000))
            background = ui.shape(Palette.neutral, 10, Palette.border); ui.pad(this, 12, 10)
        }
        val box = ui.stack().apply { ui.pad(this, 16, 0, 16, 6) }
        ui.add(box, ui.text(note, 13, Palette.muted).apply {
            setLineSpacing(ui.dp(2).toFloat(), 1f) }, FILL, WRAP, bottom = 10)
        ui.add(box, field, FILL, WRAP)
        val builder = PenDialog.Builder(context).setTitle(context.getString(R.string.lec2_quick_edit_title, label)).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.c_save), null)
        if (wordings.contains(id)) builder.setNeutralButton(context.getString(R.string.lec2_quick_default)) { _, _ ->
            wordings.edit().remove(id).apply(); refresh(); toast(context.getString(R.string.lec2_quick_reset))
        }
        val dialog = builder.create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            if (value.isEmpty()) { field.error = context.getString(R.string.chat2_write_something); return@setOnClickListener }
            dialog.dismiss()
            wordings.edit().apply { if (value == fallback) remove(id) else putString(id, value) }.apply()
            refresh(); toast(context.getString(R.string.lec2_quick_saved))
        }
    }

    fun ask(question: String, withQuote: Boolean = true) {
        if (disposed) return
        if (busy || asking) { toast(context.getString(R.string.ui_waiting_for_the_previous_reply)); return }
        val chosen = chosen { ask(question, withQuote) } ?: return
        val quote = session.quote?.takeIf { withQuote && kr.penlens.context.Quotes.split(question).first == null }
        deliver(chosen, kr.penlens.context.Quotes.compose(quote, question), null, quote = quote)
    }

    fun focusInput(keyboard: Boolean = false) {
        input?.post {
            val field = input ?: return@post
            if (!field.requestFocus()) return@post
            field.setSelection(field.length())
            if (!keyboard) return@post
            val shown = context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field, 0) == true
            if (!shown) field.windowInsetsController?.show(android.view.WindowInsets.Type.ime())
        }
    }

    private fun openDrawer(memos: Boolean) {
        if (disposed) return
        if (busy || asking) { toast(context.getString(R.string.ui_waiting_for_the_previous_reply)); return }
        val host = drawerHost
        val t = threads
        if (host == null || t == null) { manageConversation(::showSession); return }
        drawer?.let { host.removeView(it) }
        val view = drawerView(t, memos)
        drawer = view
        host.addView(view, android.widget.FrameLayout.LayoutParams(FILL, FILL))
        mainView?.visibility = View.INVISIBLE
    }

    private fun closeDrawer() {
        drawer?.let { drawerHost?.removeView(it) }
        drawer = null
        mainView?.visibility = View.VISIBLE
        refresh()
    }

    private fun drawerView(t: Threads, memos: Boolean): View = with(ui) {
        val space = activeSpace()
        val root = stack().apply { setBackgroundColor(Palette.paper); isClickable = true }
        val head = row().apply { pad(this, 6, 0, 10, 0) }
        add(head, icon(R.drawable.ic_arrow_left, context.getString(R.string.chat2_close_drawer), tint = Palette.muted) { closeDrawer() }, 40, 40)
        add(head, text(context.getString(R.string.chat2_drawer_title), 15, Palette.ink, true), 0, WRAP, 1f, left = 4)
        if (!memos) add(head, button(context.getString(R.string.chat2_new_chat), R.drawable.ic_plus, "plain", 13) {
            closeDrawer(); newChat()
        }.apply {
            setTextColor(Palette.accent); compoundDrawablesRelative[0]?.setTint(Palette.accent); compoundDrawablePadding = dp(4)
            compoundDrawablesRelative[0]?.let { it.setBounds(0, 0, dp(16), dp(16)); setCompoundDrawablesRelative(it, null, null, null) }
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.accentA(0x24)),
                shape(Palette.active, 8), shape(Palette.paper, 8))
            pad(this, 10, 0)
        }, WRAP, 32)
        add(root, head, FILL, 52); line(root)
        val seg = row().apply { background = shape(Palette.neutral, 10); pad(this, 3, 3) }
        fun tab(label: String, on: Boolean, go: () -> Unit) = button(label, 0, "plain", 13) { if (!on) go() }.apply {
            setTextColor(if (on) Palette.accent else Palette.muted); isSelected = on
            background = if (on) shape(Palette.paper, 8, Palette.border) else null
        }
        add(seg, tab(context.getString(R.string.chat2_tab_chats, space.conversations.size), !memos) { openDrawer(false) }, 0, 34, 1f)
        add(seg, tab(context.getString(R.string.chat2_tab_memos, space.memories.size), memos) { openDrawer(true) }, 0, 34, 1f)
        add(root, seg, FILL, WRAP, left = 14, right = 14, top = 10, bottom = 10)
        val body = stack().apply { pad(this, 14, 0, 14, 16) }
        add(root, ScrollView(context).apply { addView(body); isFillViewport = true }, FILL, 0, 1f)
        fun card() = stack().apply { background = shape(Palette.paper, 14, Palette.border); clipToOutline = true }
        fun divider(parent: LinearLayout) = add(parent, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1)
        fun change(work: () -> Unit, after: () -> Unit) =
            runCatching(work).onSuccess { after() }.onFailure { toast(it.shown(context) ?: context.getString(R.string.ui_could_not_save)) }
        if (!memos) {
            val list = card()
            space.conversations.forEachIndexed { i, c ->
                if (i > 0) divider(list)
                val on = c.id == space.active
                val line = row().apply {
                    pad(this, 14, 10, 6, 10); minimumHeight = dp(60)
                    background = if (on) shape(Palette.active, 0) else rowRipple()
                    contentDescription = c.uiTitle(context) + ", " + context.resources.getQuantityString(R.plurals.chat2_questions_count, c.turns.size, c.turns.size) +
                        if (on) context.getString(R.string.chat2_current_suffix) else ""
                    setOnClickListener { if (on) closeDrawer() else change({ t.select(c.id) }) { closeDrawer() } }
                }
                val words = stack()
                add(words, text(c.uiTitle(context), 14, if (on) Palette.accent else Palette.ink, true).apply {
                    isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
                }, FILL, WRAP)
                add(words, text(context.resources.getQuantityString(R.plurals.chat2_questions_count, c.turns.size, c.turns.size) +
                    if (on) context.getString(R.string.chat2_current_suffix) else "", 12, Palette.quiet), FILL, WRAP, top = 2)
                add(line, words, 0, WRAP, 1f)
                add(line, icon(R.drawable.ic_pencil, context.getString(R.string.chat2_rename_named, c.uiTitle(context)), tint = Palette.muted) {
                    nameDialog(context.getString(R.string.ui_conversation_name), c.title.orEmpty()) { name -> change({ t.rename(c.id, name) }) { openDrawer(false) } }
                }.small(), 36, 36)
                add(line, icon(R.drawable.ic_trash_2, context.getString(R.string.chat2_delete_chat_named, c.uiTitle(context)), tint = Palette.muted) {
                    PenDialog.Builder(context).setTitle(context.getString(R.string.chat2_delete_chat))
                        .setMessage(context.resources.getQuantityString(R.plurals.chat2_delete_chat_message, c.turns.size, c.uiTitle(context), c.turns.size))
                        .setNegativeButton(context.getString(R.string.c_cancel), null)
                        .setPositiveButton(context.getString(R.string.ui_delete)) { _, _ -> change({ forgetDraft(context, scopeKey, c.id); t.remove(c.id) }) { openDrawer(false) } }.show()
                }.small(), 36, 36)
                add(list, line, FILL, WRAP)
            }
            add(body, list, FILL, WRAP)
            add(body, button(context.getString(R.string.chat2_all_chats), R.drawable.ic_message_square, "outline", 13,
                description = context.getString(R.string.chat2_all_chats_about)) {
                closeDrawer(); manageConversation(::showSession)
            }, FILL, 40, top = 12)
            add(body, text(context.getString(R.string.chat2_delete_note_openai), 12, Palette.quiet), FILL, WRAP, top = 10)
        } else {
            add(body, text(context.getString(R.string.chat2_checked_memos_next), 12, Palette.quiet), FILL, WRAP, bottom = 10)
            if (space.memories.isEmpty()) add(body, text(context.getString(R.string.chat2_no_memos), 13, Palette.muted)
                .apply { setLineSpacing(dp(2).toFloat(), 1f) }, FILL, WRAP, bottom = 4)
            else {
                val list = card()
                space.memories.forEachIndexed { i, memo ->
                    if (i > 0) divider(list)
                    val line = row().apply { pad(this, 8, 6, 6, 6); gravity = Gravity.TOP }
                    add(line, CheckBox(context).apply {
                        isChecked = memo.included; contentDescription = context.getString(R.string.chat2_send_memo_named, memo.text.take(40))
                        setOnCheckedChangeListener { _, on -> change({ t.setMemo(memo.id, on) }) {} }
                    }, WRAP, WRAP)
                    add(line, text(memo.text, 13, Palette.ink).apply {
                        setLineSpacing(dp(3).toFloat(), 1f); maxLines = 6; ellipsize = android.text.TextUtils.TruncateAt.END
                        pad(this, 2, 10, 4, 8); background = rowRipple()
                        contentDescription = context.getString(R.string.chat2_edit_memo_named, memo.text.take(40))
                        setOnClickListener { nameDialog(context.getString(R.string.chat2_edit_memo), memo.text, multiLine = true) { text -> change({ t.editMemo(memo.id, text) }) { openDrawer(true) } } }
                    }, 0, WRAP, 1f)
                    add(line, icon(R.drawable.ic_trash_2, context.getString(R.string.chat2_delete_memo_named, memo.text.take(40)), tint = Palette.muted) {
                        PenDialog.Builder(context).setTitle(context.getString(R.string.ui_delete_memo)).setMessage(context.getString(R.string.ui_this_memo_will_be_permanently_deleted))
                            .setNegativeButton(context.getString(R.string.c_cancel), null)
                            .setPositiveButton(context.getString(R.string.ui_delete)) { _, _ -> change({ t.removeMemo(memo.id) }) { openDrawer(true) } }.show()
                    }.small(), 36, 36, top = 4)
                    add(list, line, FILL, WRAP)
                }
                add(body, list, FILL, WRAP)
            }
            val adder = row()
            val field = EditText(context).apply {
                hint = context.getString(R.string.chat2_add_memo_hint); contentDescription = context.getString(R.string.chat2_new_memo); textSize = 13f; isSingleLine = false; maxLines = 4
                setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
                background = shape(Palette.bg, 10, Palette.border); pad(this, 12, 8)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            }
            add(adder, field, 0, WRAP, 1f)
            add(adder, button(context.getString(R.string.label_add), style = "primary", size = 13) {
                val text = field.text.toString().trim()
                if (text.isEmpty()) { field.error = context.getString(R.string.chat2_write_memo); return@button }
                change({ t.addMemo(text) }) { openDrawer(true) }
            }, WRAP, 38, left = 6)
            add(body, adder, FILL, WRAP, top = 10)
        }
        root
    }

    private fun android.widget.ImageButton.small() = apply { scaleType = ImageView.ScaleType.FIT_CENTER; ui.pad(this, 9, 9) }

    private fun nameDialog(title: String, initial: String, multiLine: Boolean = false, save: (String) -> Unit) {
        val field = EditText(context).apply {
            setText(initial); setSelection(length()); textSize = 15f; setTextColor(Palette.ink)
            isSingleLine = !multiLine; if (multiLine) { minLines = 3; maxLines = 10 }
            background = ui.shape(Palette.neutral, 10, Palette.border); ui.pad(this, 12, 10)
        }
        val box = ui.stack().apply { ui.pad(this, 16, 6) }
        ui.add(box, field, FILL, WRAP)
        val dialog = PenDialog.Builder(context).setTitle(title).setView(box).setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.c_save), null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            if (value.isEmpty()) field.error = context.getString(R.string.chat2_write_something) else { dialog.dismiss(); save(value) }
        }
    }

    private fun abilities(p: Provider, m: kr.penlens.provider.ApiModel) = listOfNotNull(
        context.getString(R.string.chat2_cap_image).takeIf { m.imageInput == true }, "PDF".takeIf { p != Provider.COMPATIBLE && m.imageInput != false },
        context.getString(R.string.chat_ctx_web).takeIf { m.webSearch == true }).joinToString(", ")

    private fun answers(id: String): Boolean {
        val name = id.lowercase()
        return listOf("transcribe", "tts", "whisper", "embedding", "moderation", "realtime", "audio", "dall-e", "gpt-image", "sora")
            .none { name.contains(it) }
    }

    private fun openModels(anchor: View, above: Boolean = false) {
        if (disposed) return
        val m = models
        val connected = services.filter(providerReady)
        val host = drawerHost ?: return
        val width = anchor.width - ui.dp(16)
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val hostAt = IntArray(2).also { host.getLocationInWindow(it) }
        val room = if (above) at[1] - hostAt[1] - ui.dp(52 + 12) else hostAt[1] + host.height - (at[1] + anchor.height) - ui.dp(24)
        var window: android.widget.PopupWindow? = null
        val col = ui.stack()
        if (m == null || connected.isEmpty()) {
            ui.pad(col, 16, 14)
            ui.add(col, ui.text(context.getString(R.string.chat2_no_ai), 14, Palette.ink, true), FILL, WRAP)
            ui.add(col, ui.text(context.getString(R.string.chat2_no_ai_about), 13, Palette.muted), FILL, WRAP, top = 4)
            ui.add(col, ui.button(context.getString(R.string.chat2_add_ai), R.drawable.ic_plus, "primary", 13) { window?.dismiss(); settings() }, WRAP, 38, top = 12)
        } else {
            val search = EditText(context).apply {
                hint = context.getString(R.string.chat2_search_models_hint); contentDescription = context.getString(R.string.chat2_search_models); textSize = 14f; isSingleLine = true
                setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
                background = ui.shape(Palette.paper, 10, Palette.border); ui.pad(this, 12, 0)
                setCompoundDrawablesRelative(context.getDrawable(R.drawable.ic_search)?.mutate()?.apply {
                    setTint(Palette.quiet); setBounds(0, 0, ui.dp(16), ui.dp(16)) }, null, null, null)
                compoundDrawablePadding = ui.dp(8)
                setOnFocusChangeListener { _, f -> background = ui.shape(Palette.paper, 10, if (f) Palette.accent else Palette.border) }
            }
            ui.add(col, search, FILL, 40, left = 10, right = 10, top = 10, bottom = 8)
            ui.line(col)
            val list = ui.stack().apply { ui.pad(this, 0, 2, 0, 8) }
            ui.add(col, ScrollView(context).apply { addView(list) }, FILL, 0, 1f)
            val effortBox = ui.stack().apply { setBackgroundColor(Palette.bg); ui.pad(this, 14, 10, 14, 10) }
            val catalogs = LinkedHashMap<Provider, CatalogView?>().apply { connected.forEach { put(it, null) } }
            fun paintEffort() {
                effortBox.removeAllViews()
                val p = readyProvider()
                val levels = p?.let { m.efforts(it, m.current(it)) }.orEmpty()
                if (p == null || levels.none { it != "auto" }) { effortBox.visibility = View.GONE; return }
                effortBox.visibility = View.VISIBLE
                ui.add(effortBox, ui.text(context.getString(R.string.chat2_effort_for, m.label(p).ifBlank { displayName(p) }), 12, Palette.muted, true).apply {
                    isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP, bottom = 6)
                val chips = ui.row()
                val now = m.effort(p)
                val info = ModelApi.metadata(p, m.current(p))
                (listOf("auto") + levels.filter { it != "auto" }).forEach { e ->
                    val on = e == now
                    ui.add(chips, ui.button(ConnectionScreen.effortName(ui.context, e, info), 0, "plain", 12) {
                        m.chooseEffort(p, e); syncComposer?.invoke(); paintEffort()
                    }.apply {
                        setTextColor(if (on) Palette.accent else Palette.muted); isSelected = on; ui.pad(this, 9, 0)
                        background = if (on) ui.shape(Palette.paper, 8, Palette.accent) else null
                        tooltipText = ConnectionScreen.effortHelp(e, info)
                        contentDescription = context.getString(R.string.chat2_effort_named, ConnectionScreen.effortName(ui.context, e, info)) + if (on) context.getString(R.string.chat2_in_use_suffix) else ""
                    }, WRAP, 30, right = 2)
                }
                ui.add(effortBox, android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, FILL, WRAP)
            }
            fun paint() {
                list.removeAllViews()
                val q = search.text.toString().trim().lowercase()
                var any = false
                catalogs.forEach { (p, cat) ->
                    val chat = cat?.models.orEmpty().filter { answers(it.id) }
                    val groups: List<Pair<String, List<kr.penlens.provider.ApiModel>>> = when {
                        cat == null -> listOf(displayName(p) to emptyList())
                        p == Provider.COMPATIBLE -> chat.groupBy {
                            it.label.substringAfterLast("  (", "").removeSuffix(")").ifBlank { context.getString(R.string.chat2_other_api) } }.toList()
                        else -> listOf(p.label to chat)
                    }
                    groups.forEach { (name, all) ->
                        val shown = if (q.isEmpty() || name.lowercase().contains(q)) all
                            else all.filter { it.label.lowercase().contains(q) || it.id.lowercase().contains(q) }
                        if (q.isNotEmpty() && shown.isEmpty()) return@forEach
                        any = true
                        ui.add(list, ui.text(name, 12, Palette.muted, true), FILL, WRAP, left = 14, right = 14, top = 10, bottom = 2)
                        if (cat == null) { ui.add(list, ui.text(context.getString(R.string.chat2_loading_models), 13, Palette.quiet), FILL, 36, left = 14); return@forEach }
                        val rows = if (all.isEmpty() && p != Provider.COMPATIBLE && m.current(p).isNotBlank())
                            listOf(kr.penlens.provider.ApiModel(m.current(p), m.label(p).ifBlank { m.current(p) })) else shown
                        if (all.isEmpty()) ui.add(list, ui.text(cat.message.ifBlank { context.getString(R.string.chat2_no_models) }, 13, Palette.quiet),
                            FILL, WRAP, left = 14, right = 14, bottom = 6)
                        rows.take(80).forEach { model ->
                            val chosen = readyProvider() == p && m.current(p) == model.id
                            val label = if (p == Provider.COMPATIBLE) model.label.substringBefore("  (") else model.label
                            val r = ui.row().apply {
                                ui.pad(this, 14, 7, 12, 7); minimumHeight = ui.dp(48)
                                background = if (chosen) ui.shape(Palette.active, 0) else rowRipple()
                                contentDescription = "$name $label" + if (chosen) context.getString(R.string.chat2_in_use_suffix) else ""
                                setOnClickListener {
                                    provider = p; prefs.edit().putString("provider", p.name).apply()
                                    m.choose(p, model.id)
                                    syncComposer?.invoke(); pageChanged(); paint(); paintEffort()
                                }
                            }
                            val words = ui.stack()
                            ui.add(words, ui.text(label, 14, if (chosen) Palette.accent else Palette.ink, chosen).apply {
                                isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP)
                            abilities(p, model).takeIf { it.isNotEmpty() }?.let { ui.add(words, ui.text(it, 12, Palette.quiet), FILL, WRAP, top = 1) }
                            ui.add(r, words, 0, WRAP, 1f)
                            if (chosen) ui.add(r, ui.iconMark(R.drawable.ic_check, Palette.accent), 18, 18, left = 8)
                            ui.add(list, r, FILL, WRAP)
                        }
                    }
                }
                if (!any) ui.add(list, ui.text(context.getString(R.string.chat2_no_model_match, search.text.toString()), 13, Palette.quiet), FILL, WRAP, left = 14, top = 14)
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = paint()
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            })
            paint(); paintEffort()
            ui.add(col, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1)
            ui.add(col, effortBox, FILL, WRAP)
            ui.add(col, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1)
            val foot = ui.row().apply { ui.pad(this, 14, 0, 6, 0) }
            ui.add(foot, ui.text(context.getString(R.string.chat2_only_connected), 12, Palette.quiet), 0, WRAP, 1f)
            ui.add(foot, ui.button(context.getString(R.string.chat2_manage_ai), 0, "plain", 12) { window?.dismiss(); settings() }.apply {
                setTextColor(Palette.accent); ui.pad(this, 10, 0) }, WRAP, 36)
            ui.add(col, foot, FILL, 44)
            connected.forEach { p ->
                m.load(p, false) { cat ->
                    if (disposed) return@load
                    val current = p == readyProvider()
                    if (current) syncComposer?.invoke()
                    if (window?.isShowing == false) return@load
                    catalogs[p] = cat
                    paint()
                    if (current) paintEffort()
                }
            }
        }
        val card = android.widget.FrameLayout(context).apply {
            background = ui.shape(Palette.paper, 16, Palette.border); elevation = ui.dp(10).toFloat(); clipToOutline = true
            addView(col, android.widget.FrameLayout.LayoutParams(FILL, FILL))
        }
        val height = if (m == null || connected.isEmpty()) WRAP else minOf(room, ui.dp(560)).coerceAtLeast(ui.dp(240))
        window = android.widget.PopupWindow(card, width, height, true).apply {
            elevation = ui.dp(10).toFloat(); isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (above) {
                card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val tall = if (height == WRAP) card.measuredHeight else height
                showAsDropDown(anchor, ui.dp(8), -(anchor.height + tall + ui.dp(6)))
            } else showAsDropDown(anchor, ui.dp(8), ui.dp(2))
        }
    }

    fun make(): View = with(ui) {
        val root = stack().apply { setBackgroundColor(Palette.paper) }
        val header = row().apply { pad(this, 6, 0, 6, 0) }
        val chatName = button("", 0, "plain", 15, alignLeft = true) { openDrawer(false) }.apply {
            setTextColor(Palette.ink); ellipsize = android.text.TextUtils.TruncateAt.END; pad(this, 8, 0)
        }
        add(header, chatName, 0, 40, 1f, right = 2)
        val contextMark = icon(R.drawable.ic_gauge, context.getString(R.string.chat2_context_icon), tint = Palette.muted) {}
        contextMark.setOnClickListener { if (!asking) openUsage(contextMark, Usage.CONTEXT) }
        val costMark = icon(R.drawable.ic_dollar_sign, context.getString(R.string.chat2_cost_icon), tint = Palette.muted) {}
        costMark.setOnClickListener { if (!asking) openUsage(costMark, Usage.COST) }
        if (ai != null) { add(header, contextMark, 40, 40); add(header, costMark, 40, 40) }
        add(header, icon(R.drawable.ic_plus, context.getString(R.string.chat2_new_chat), tint = Palette.muted) { newChat() }, 40, 40)
        add(header, icon(R.drawable.ic_history, context.getString(R.string.chat2_list_and_memos), tint = Palette.muted) { openDrawer(false) }, 40, 40)
        flipSide?.takeIf { ui.besideChat }?.let { flip -> add(header, icon(R.drawable.ic_panel_left, context.getString(R.string.ui_switch_ai_panel_side), tint = Palette.muted, action = flip), 40, 40) }
        add(header, icon(R.drawable.ic_x, context.getString(R.string.panel_close), tint = Palette.muted, action = onClose), 40, 40)
        add(root, header, FILL, 52); line(root)
        paintSubbar = {
            val space = activeSpace()
            chatName.text = space.current.uiTitle(context)
            chatName.contentDescription = context.getString(R.string.chat2_chat_name_desc, space.current.uiTitle(context))
            val sum = Totals(space.current)
            contextMark.tooltipText = contextWords(sum)
            costMark.tooltipText = costWords(sum)
        }

        val history = stack().apply { pad(this, 14, 10) }
        val scroller = object : ScrollView(context) {
            override fun computeScrollDeltaToGetChildRectOnScreen(rect: android.graphics.Rect?) = 0
        }.apply { addView(history); isFillViewport = true }
        var stick = true
        var searchAnchor: View? = null
        var lastTouch = 0L
        scroller.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) { searchAnchor = null; targetTurn = null }
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN || event.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
                lastTouch = android.os.SystemClock.uptimeMillis()
            }
            false
        }
        scroller.setOnGenericMotionListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_SCROLL) lastTouch = android.os.SystemClock.uptimeMillis()
            false
        }
        val toTop = jumpButton(R.drawable.ic_arrow_up_to_line, context.getString(R.string.chat_to_top))
        val toEnd = jumpButton(R.drawable.ic_arrow_down_to_line, context.getString(R.string.chat_to_end))
        val jumps = stack().apply { add(this, toTop, 40, 40, bottom = 8); add(this, toEnd, 40, 40); visibility = View.GONE }
        var renderedChat: kr.penlens.context.Conversation? = null
        var jumpsAwake = false
        var jumpsShown = false
        fun showJumps() {
            val room = history.height - scroller.height
            val y = scroller.scrollY
            val canTop = room > dp(8) && (y > dp(24) || shownTurns < (renderedChat?.turns?.size ?: 0))
            val canEnd = room > dp(8) && y < room - dp(24)
            toTop.visibility = if (canTop) View.VISIBLE else View.INVISIBLE
            toEnd.visibility = if (canEnd) View.VISIBLE else View.INVISIBLE
            val show = jumpsAwake && (canTop || canEnd)
            if (show == jumpsShown) return
            jumpsShown = show
            jumps.animate().cancel()
            if (show) {
                if (jumps.visibility != View.VISIBLE) { jumps.alpha = 0f; jumps.visibility = View.VISIBLE }
                jumps.animate().alpha(1f).setDuration(Motion.ms(150)).start()
            } else {
                jumps.animate().alpha(0f).setDuration(Motion.ms(300)).withEndAction { if (!jumpsShown) jumps.visibility = View.GONE }.start()
            }
        }
        val sleepJumps = Runnable { jumpsAwake = false; showJumps() }
        fun wakeJumps() {
            jumpsAwake = true
            later.removeCallbacks(sleepJumps); later.postDelayed(sleepJumps, 1500)
            showJumps()
        }
        var placeRow: View? = null
        var placeInto = 0f
        fun notePlace() {
            val y = scroller.scrollY
            placeRow = null
            for (i in 0 until history.childCount) {
                val row = history.getChildAt(i)
                if (row.visibility == View.VISIBLE && row.bottom > y) {
                    placeRow = row
                    placeInto = if (row.height > 0) (y - row.top).toFloat() / row.height else 0f
                    break
                }
            }
        }
        scroller.setOnScrollChangeListener { _, _, y, _, _ ->
            stick = y + scroller.height >= history.height - dp(24)
            notePlace()
            if (android.os.SystemClock.uptimeMillis() - lastTouch < 1500) wakeJumps() else showJumps()
        }
        scroller.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val anchor = searchAnchor
            val row = placeRow
            when {
                anchor != null && anchor.parent === history -> scroller.scrollTo(0, anchor.top)
                stick -> scroller.scrollTo(0, (history.height - scroller.height).coerceAtLeast(0))
                row != null && row.parent === history -> scroller.scrollTo(0, row.top + (placeInto * row.height).roundToInt())
            }
            showJumps()
        }
        val pages = answerPages()
        var keepFromEnd: Int? = null
        var toStart = false
        toTop.setOnClickListener {
            wakeJumps()
            targetTurn = null; searchAnchor = null
            stick = false
            val turnCount = renderedChat?.turns?.size ?: 0
            if (shownTurns < turnCount) { shownTurns = turnCount; toStart = true; paintMessages?.invoke() }
            else scroller.smoothScrollTo(0, 0)
        }
        toEnd.setOnClickListener {
            wakeJumps()
            targetTurn = null; searchAnchor = null
            stick = true
            scroller.smoothScrollTo(0, (history.height - scroller.height).coerceAtLeast(0))
        }
        fun bubble(words: String, color: Int, selectable: Boolean, top: Int, bottom: Int): View {
            val (quoted, asked) = kr.penlens.context.Quotes.split(words)
            val view = text(asked, 14, color).apply {
                setTextIsSelectable(selectable)
                setLineSpacing(dp(2).toFloat(), 1f)
                if (selectable) quotable(this)
            }
            val shown: View = if (quoted == null) view.apply { background = shape(Palette.active, 14); pad(this, 12, 9) }
            else stack().apply {
                background = shape(Palette.active, 14); pad(this, 12, 9)
                val passage = row().apply {
                    contentDescription = context.getString(R.string.quote_desc, quoted)
                    background = rowRipple()
                }
                add(passage, View(context).apply { background = shape(Palette.accentA(0x99), 2) }, 3, FILL)
                val lines = text(quoted, 13, Palette.muted).apply {
                    maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(dp(2).toFloat(), 1f)
                }
                add(passage, lines, WRAP, WRAP, left = 8)
                passage.setOnClickListener { lines.maxLines = if (lines.maxLines == 3) Int.MAX_VALUE else 3 }
                add(this, passage, WRAP, WRAP, bottom = 6)
                add(this, view, WRAP, WRAP)
            }
            add(history, shown, WRAP, WRAP, left = 40, top = top, bottom = bottom)
            (shown.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.END
            return shown
        }
        fun turnFiles(files: List<kr.penlens.context.TurnFile>) {
            val strip = row().apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            files.forEachIndexed { n, file ->
                val local = ai?.fileOf?.invoke(file)
                val view: View = if (file.kind == "picture") ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(Palette.neutral, 10, Palette.borderSoft); clipToOutline = true
                    contentDescription = context.getString(R.string.ai_turn_picture_desc, file.name)
                    if (local != null) thumbnail(this, local)
                } else row().apply {
                    background = shape(Palette.paper, 10, Palette.border); pad(this, 10, 0)
                    contentDescription = context.getString(R.string.ai_turn_file_desc, file.name)
                    add(this, ImageView(context).apply {
                        setImageResource(R.drawable.ic_file_text); setColorFilter(Palette.muted); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, 16, 16, right = 6)
                    add(this, text(file.name, 13, Palette.ink).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; maxWidth = dp(180)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, WRAP, WRAP)
                }
                if (local == null) view.alpha = .45f
                view.setOnClickListener {
                    if (local != null && local.isFile) ai?.openFile?.invoke(file, local) else toast(context.getString(R.string.ai_turn_file_missing))
                }
                add(strip, view, if (file.kind == "picture") 56 else WRAP, if (file.kind == "picture") 56 else 36, left = if (n == 0) 0 else 6)
            }
            val scroll = android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(strip) }
            add(history, scroll, WRAP, WRAP, left = 40, bottom = 8)
            (scroll.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.END
        }
        var partialView: android.widget.TextView? = null
        val liveViews = mutableMapOf<String, android.widget.TextView>()
        paintMessages = {
            partialView = null; searchAnchor = null; liveViews.clear()
            history.removeAllViews(); emptyHeading = null; emptyAlong = null
            val chat = activeSpace().current
            select(chat.id)
            if (chat.id != shownChat) { shownChat = chat.id; shownTurns = SHOWN_TURNS }
            val keep = keepFromEnd; keepFromEnd = null
            val start = toStart; toStart = false
            stick = keep == null && !start
            val turns = chat.turns
            renderedChat = chat
            val target = targetTurn
            var anchor: View? = null
            val match = turns.indexOfFirst { it.id == target }
            if (match >= 0) shownTurns = maxOf(shownTurns, turns.size - match)
            val earlier = turns.size - shownTurns
            if (earlier > 0) add(history, button(context.resources.getQuantityString(R.plurals.earlier_messages, earlier, earlier), style = "outline", size = 13,
                description = context.getString(R.string.ui_show_earlier_messages)) {
                keepFromEnd = history.height - scroller.scrollY
                shownTurns += SHOWN_TURNS
                paintMessages?.invoke()
            }, WRAP, 36, bottom = 10)
            turns.takeLast(shownTurns).forEachIndexed { offset, turn ->
                val index = earlier.coerceAtLeast(0) + offset
                if (turn.id == session.sending?.id) return@forEachIndexed
                val catchUp = CatchUp.isQuestion(turn.question)
                val again = offset > 0 && turn.revisionOf != null && turns[index - 1].id == turn.revisionOf
                if (!again || turn.id == target) {
                    val question = bubble(if (catchUp) CatchUp.LABEL else turn.question, Palette.ink, true, 4, if (turn.files.isEmpty()) 8 else 6)
                    if (turn.files.isNotEmpty()) turnFiles(turn.files)
                    if (turn.id == target) anchor = question
                }
                val state = listOf(ConversationUi.status(context, turn), turn.error?.let { ErrorShown.stored(context, it) }.orEmpty()).filter(String::isNotBlank).joinToString(" · ")
                if (state.isNotEmpty()) add(history, text(state, 13, Palette.muted), FILL, WRAP, bottom = 8)
                if (turn.answer.isEmpty()) return@forEachIndexed
                if (turn.status == "pending") {
                    liveViews[turn.id] = text(turn.answer, 14, Palette.ink).also { add(history, it, FILL, WRAP, bottom = 14) }
                    return@forEachIndexed
                }
                val (shown, spot) = if (place != null) LecturePlace.read(turn.answer, catchUp) else turn.answer to null
                pages.attach(history, "${chat.id}#$index#${turn.question.hashCode()}#${shown.hashCode()}", shown, right = 12, bottom = 2)
                val usage = turn.usage
                add(history, answerActions(index, turn, shown, spot, catchUp), FILL, WRAP, bottom = if (usage == null) 14 else 0)
                if (usage != null) add(history, text(usageLine(usage), 11, Palette.quiet).apply {
                    contentDescription = context.getString(R.string.ai_usage_desc, usageLine(usage))
                }, FILL, WRAP, left = 4, bottom = 14)
            }
            session.sending?.let { pending ->
                bubble(if (CatchUp.isQuestion(pending.query)) CatchUp.LABEL else pending.query, Palette.accent, false, 6, 6)
                val part = chat.turns.firstOrNull { it.id == pending.id }?.answer.orEmpty()
                val view = text(part.ifEmpty { session.status ?: context.getString(R.string.chat_waiting) }, 14,
                    if (part.isEmpty()) Palette.muted else Palette.ink)
                partialView = view
                add(history, view, FILL, WRAP)
            }
            session.failure?.let { add(history, text(it, 13, Palette.danger), FILL, WRAP, top = 6) }
            if (turns.isEmpty() && session.sending == null && session.failure == null) emptyState(history)
            scroller.post {
                when {
                    anchor != null -> {
                        stick = false; searchAnchor = anchor; scroller.scrollTo(0, anchor!!.top)
                    }
                    start -> scroller.scrollTo(0, 0)
                    keep != null -> scroller.scrollTo(0, (history.height - keep).coerceAtLeast(0))
                    else -> scroller.fullScroll(View.FOCUS_DOWN)
                }
                showJumps()
            }
        }
        fun growLive(chat: kr.penlens.context.Conversation): Boolean {
            val before = renderedChat ?: return false
            if (liveViews.isEmpty() || before.copy(turns = chat.turns) != chat || before.turns.size != chat.turns.size) return false
            for ((old, now) in before.turns.zip(chat.turns)) {
                if (old == now) continue
                if (old.id != now.id || now.status != "pending" || old.copy(answer = now.answer) != now || now.id !in liveViews) return false
            }
            for (turn in chat.turns) if (turn.status == "pending") liveViews[turn.id]?.text = turn.answer
            renderedChat = chat
            return true
        }
        val saved = context.getSharedPreferences(kr.penlens.context.ConversationStore.PREFS, Context.MODE_PRIVATE)
        val changed = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!disposed && key == scopeKey) {
                val chat = activeSpace().current
                if (chat.id != threadId) { select(chat.id); refresh() }
                else if (!busy && chat != renderedChat && !growLive(chat)) paintMessages?.invoke()
                else if (busy) chat.turns.firstOrNull { it.id == session.sending?.id }?.let {
                    if (it.status != "pending") root.post { if (!disposed) refresh() }
                    else if (it.answer.isNotEmpty()) partialView?.apply { text = it.answer; setTextColor(Palette.ink) }
                }
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            private val pointer = context.getSharedPreferences(kr.penlens.context.ConversationStore.NOTE_SESSION, Context.MODE_PRIVATE)
            private val switched = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> if (!disposed) refresh() }
            override fun onViewAttachedToWindow(v: View) {
                saved.registerOnSharedPreferenceChangeListener(changed)
                if (scopeKey.startsWith("note:")) pointer.registerOnSharedPreferenceChangeListener(switched)
            }
            override fun onViewDetachedFromWindow(v: View) { saveDraft(threadId, session.draft); saved.unregisterOnSharedPreferenceChangeListener(changed); pointer.unregisterOnSharedPreferenceChangeListener(switched) }
        })
        val answersBox = android.widget.FrameLayout(context)
        answersBox.addView(scroller, android.widget.FrameLayout.LayoutParams(FILL, FILL))
        answersBox.addView(jumps, android.widget.FrameLayout.LayoutParams(dp(40), WRAP, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(10), dp(10))
        })
        add(root, answersBox, FILL, 0, 1f)
        line(root)

        val footer = stack().apply { pad(this, 12, 10, 12, 12) }
        val box = stack().apply { background = shape(Palette.paper, 15, Palette.border); clipToOutline = true }
        val ctxBar = row().apply {
            pad(this, 10, 0, 10, 0)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x14)),
                android.graphics.drawable.ColorDrawable(Palette.bg), null)
        }
        add(ctxBar, iconMark(R.drawable.ic_layers, Palette.muted).apply { pad(this, 0, 0) }, 16, 16, right = 7)
        val ctxText = text("", 12, Palette.ink, true).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }
        add(ctxBar, ctxText, 0, WRAP, 1f)
        add(ctxBar, text(context.getString(R.string.chat2_change), 12, Palette.accent, true), WRAP, WRAP, left = 8)
        ctxBar.setOnClickListener { if (!busy && !asking) openContext(box) }
        add(box, ctxBar, FILL, 32)
        add(box, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1)
        val quoteRow = row().apply { pad(this, 12, 8, 4, 0); visibility = View.GONE }
        add(quoteRow, View(context).apply { background = shape(Palette.accent, 2) }, 3, FILL)
        val quoteText = text("", 13, Palette.muted).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(dp(2).toFloat(), 1f)
        }
        add(quoteRow, quoteText, 0, WRAP, 1f, left = 9)
        add(quoteRow, icon(R.drawable.ic_x, context.getString(R.string.quote_remove), tint = Palette.muted) {
            session.quote = null; saveQuote(session); paintQuote?.invoke(); suggestLater()
        }, 32, 32, left = 4)
        add(box, quoteRow, FILL, WRAP)
        paintQuote = {
            val passage = session.quote
            quoteRow.visibility = if (passage == null) View.GONE else View.VISIBLE
            quoteText.text = passage.orEmpty()
            quoteRow.contentDescription = passage?.let { context.getString(R.string.quote_desc, it) }
        }
        val field = EditText(context).apply {
            hint = context.getString(R.string.chat_ask_ph)
            contentDescription = context.getString(R.string.ui_ask_a_question)
            background = null; textSize = 14f; minHeight = dp(44)
            setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
            isSingleLine = false; maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(kr.penlens.context.ConversationStore.QUESTION_LIMIT))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            pad(this, 12, 10, 12, 6)
            setText(session.draft)
            val persistDraft = Runnable { saveDraft(threadId, session.draft) }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    if (session.draft != value) {
                        session.draft = value
                        removeCallbacks(persistDraft); postDelayed(persistDraft, 500)
                    }
                    paintSend?.invoke()
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            })
            setOnKeyListener { _, code, event ->
                val fromKeyboardApp = event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0
                if (code == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN && !event.isShiftPressed && !fromKeyboardApp) { submit(); true }
                else false
            }
        }
        input = field
        field.setOnFocusChangeListener { _, focused -> box.background = shape(Palette.paper, 15, if (focused) Palette.accent else Palette.border) }
        add(box, field, FILL, WRAP)
        val bar = row().apply { pad(this, 6, 2, 8, 8) }
        fun tool(label: String, icon: Int, description: String) = button(label, icon, "plain", 12, description = description) {}.apply {
            pad(this, 8, 0); compoundDrawablePadding = dp(5)
            compoundDrawablesRelative[0]?.let { it.setBounds(0, 0, dp(16), dp(16)); setCompoundDrawablesRelative(it, null, null, null) }
        }
        fun paintTool(b: Button, on: Boolean, enabled: Boolean) {
            b.background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.accentA(0x24)),
                shape(if (on) Palette.active else 0, 8), shape(Palette.paper, 8))
            val fg = if (on) Palette.accent else Palette.muted
            b.setTextColor(fg); b.compoundDrawablesRelative[0]?.setTint(fg)
            b.isSelected = on; b.isEnabled = enabled; b.alpha = if (enabled) 1f else .4f
        }
        val attachTool = tool("", R.drawable.ic_paperclip, context.getString(R.string.ai_attach))
        attachTool.setOnClickListener { if (!asking) openAttach(attachTool) }
        if (ai != null) add(bar, attachTool, WRAP, 30, right = 2)
        paintAttachTool = {
            val count = session.attached.size
            attachTool.text = if (count > 0) count.toString() else ""
            attachTool.contentDescription = if (count > 0) context.getString(R.string.ai_attach_count_desc, count) else context.getString(R.string.ai_attach)
            paintTool(attachTool, count > 0, true)
        }
        val quickTool = tool(context.getString(R.string.chat2_quick), R.drawable.ic_message_square, context.getString(R.string.chat2_quick_desc))
        quickTool.setOnClickListener { if (!busy && !asking) openQuick(quickTool) }
        add(bar, quickTool, WRAP, 30, right = 2)
        val webTool = tool(context.getString(R.string.chat2_web), R.drawable.ic_globe, context.getString(R.string.chat2_web_toggle))
        webTool.setOnClickListener { web = !web; prefs.edit().putBoolean("web-search", web).apply(); syncComposer?.invoke() }
        add(bar, webTool, WRAP, 30, right = 2)
        val suggestTool = tool(context.getString(R.string.chat2_suggest), R.drawable.ic_wand_sparkles, context.getString(R.string.chat2_suggest_on))
        suggestTool.setOnClickListener { if (!busy) turnSuggest(ai?.suggestOn?.invoke() != true) }
        if (ai != null) add(bar, suggestTool, WRAP, 30, right = 2)
        flex(bar)
        val modelTool = tool("", 0, context.getString(R.string.ui_choose_ai_provider_and_model)).apply {
            ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(180)
        }
        add(bar, modelTool, WRAP, 30, right = 6)
        val submitButton = icon(R.drawable.ic_arrow_up, context.getString(R.string.chat_send)) { if (busy) session.sending?.stop?.complete(Unit) else submit() }
        add(bar, submitButton, 34, 34)
        add(box, bar, FILL, WRAP)
        val named = listOf(quickTool to context.getString(R.string.chat2_quick), webTool to context.getString(R.string.chat2_web),
            suggestTool to context.getString(R.string.chat2_suggest))
        var fitted = -1
        fun fitBar() {
            val width = bar.width
            if (width <= 0) return
            fitted = width
            named.forEach { (b, name) -> b.text = name; b.compoundDrawablePadding = dp(5) }
            modelTool.maxWidth = dp(180)
            val any = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            fun need(skip: View? = null): Int {
                var sum = bar.paddingLeft + bar.paddingRight
                for (i in 0 until bar.childCount) {
                    val c = bar.getChildAt(i)
                    val lp = c.layoutParams as LinearLayout.LayoutParams
                    if (c.visibility == View.GONE || lp.weight > 0f) continue
                    sum += lp.leftMargin + lp.rightMargin
                    if (c === skip) continue
                    c.measure(if (lp.width > 0) View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY) else any, any)
                    sum += c.measuredWidth
                }
                return sum
            }
            if (need() > width) named.forEach { (b, _) -> b.text = ""; b.compoundDrawablePadding = 0 }
            modelTool.maxWidth = (width - need(skip = modelTool)).coerceIn(dp(48), dp(180))
        }
        bar.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ -> if (right - left != fitted) bar.post { fitBar() } }
        add(footer, suggestStrip(), FILL, WRAP, bottom = 8)
        add(footer, box, FILL, WRAP)
        add(root, footer, FILL, WRAP)
        paintSend = {
            val ready = !busy && session.draft.isNotBlank()
            val stoppable = busy && session.status == null
            submitButton.setImageResource(if (busy) R.drawable.ic_square else R.drawable.ic_arrow_up)
            submitButton.contentDescription = if (busy) context.getString(R.string.chat2_stop_answer) else context.getString(R.string.chat_send)
            submitButton.background = shape(if (ready || stoppable) Palette.accent else Palette.neutral, 10)
            submitButton.imageTintList = android.content.res.ColorStateList.valueOf(if (ready || stoppable) Palette.paper else Palette.quiet)
            submitButton.isEnabled = !busy || stoppable; submitButton.alpha = if (busy && !stoppable) .4f else 1f
        }
        paintContext = {
            val along = goesAlong()
            ctxText.text = along.joinToString(", ").ifEmpty { context.getString(R.string.chat2_nothing_attached) }
            ctxText.setTextColor(if (along.isEmpty()) Palette.quiet else Palette.ink)
            ctxBar.contentDescription = context.getString(R.string.chat2_context_desc, ctxText.text.toString())
            emptyHeading?.text = emptyTitle()
            emptyAlong?.text = alongSentence(along)
            field.hint = if (describe != null) context.getString(R.string.chat2_ask_about_page, pageName()) else context.getString(R.string.chat_ask_ph)
        }
        modelTool.setOnClickListener {
            if (models != null) { if (!busy && !asking) openModels(box, above = true); return@setOnClickListener }
            val connected = services.filter(providerReady)
            val ais = if (connected.isEmpty()) listOf(MenuEntry(context.getString(R.string.chat2_connect_ai)) { settings() })
                else connected.map { item ->
                    MenuEntry(item.label, chosen = item == provider) {
                        provider = item
                        prefs.edit().putString("provider", item.name).apply()
                        syncComposer?.invoke(); pageChanged()
                    }
                }
            val chosen = provider
            val choices = buildList {
                if (models != null && chosen != null && providerReady(chosen)) {
                    val model = models.current(chosen)
                    add(MenuEntry(if (model.isBlank()) context.getString(R.string.chat_choose_model) else context.getString(R.string.chat2_model_named, models.label(chosen)), more = true) { pickModel(chosen) })
                    effortName()?.let { add(MenuEntry(context.getString(R.string.chat2_effort_colon, it), more = true) { chooseEffort(modelTool) }) }
                }
            }
            menuCard(modelTool, listOf(ais, choices, listOf(MenuEntry(context.getString(R.string.chat2_add_ai_and_settings)) { settings() })), width = 300)
        }
        syncComposer = {
            if (provider == null || !providerReady(provider!!)) provider = services.firstOrNull(providerReady) ?: provider
            val chosenAi = provider
            val m = models
            val chip = when {
                chosenAi == null -> context.getString(R.string.chat_connect)
                !providerReady(chosenAi) -> context.getString(R.string.chat2_connect_provider, displayName(chosenAi))
                m == null || m.current(chosenAi).isBlank() -> displayName(chosenAi)
                else -> listOfNotNull(chipModel(m.label(chosenAi).ifBlank { m.current(chosenAi) }),
                    effortName()?.let { chipEffort(m.effort(chosenAi)) }).joinToString(" ")
            }
            if (modelTool.text.toString() != chip) bar.post { fitBar() }
            modelTool.text = chip
            modelTool.contentDescription = context.getString(R.string.chat2_model_chip_desc, chip)
            modelTool.tooltipText = chosenAi?.let { buttonName(it) }
            paintTool(modelTool, false, !busy)
            val p = readyProvider()
            val searchable = p != null && supportsSearch(p)
            paintTool(webTool, web && searchable, searchable && !busy)
            webTool.tooltipText = if (searchable) context.getString(R.string.chat2_web_toggle) else context.getString(R.string.chat2_no_web_search)
            webTool.contentDescription = if (web && searchable) context.getString(R.string.chat2_web_search_on) else context.getString(R.string.chat2_web_search_off)
            paintTool(quickTool, false, !busy)
            val suggestOn = ai?.suggestOn?.invoke() == true
            paintTool(suggestTool, suggestOn, !busy)
            suggestTool.contentDescription = context.getString(R.string.task_suggest)
            suggestTool.tooltipText = context.getString(if (suggestOn) R.string.chat2_suggest_off else R.string.chat2_suggest_on)
            paintAttachTool?.invoke()
            paintQuote?.invoke()
            field.isEnabled = true
            if (field.text.toString() != session.draft) field.setText(session.draft)
            paintSend?.invoke()
        }
        val frame = android.widget.FrameLayout(context)
        frame.addView(root, android.widget.FrameLayout.LayoutParams(FILL, FILL))
        drawerHost = frame; mainView = root; drawer = null
        refresh()
        frame
    }

    private fun emptyTitle(): CharSequence {
        val name = title?.invoke()?.takeIf { it.isNotBlank() } ?: return context.getString(R.string.chat_ask_ph)
        return android.text.SpannableStringBuilder(name).apply {
            if (describe != null) {
                val at = length; append("  ").append(pageName())
                setSpan(android.text.style.ForegroundColorSpan(Palette.muted), at, length, 0)
                setSpan(android.text.style.AbsoluteSizeSpan(14, true), at, length, 0)
            }
        }
    }

    private fun alongSentence(along: List<String>) = if (along.isEmpty()) context.getString(R.string.chat2_along_none)
        else context.getString(R.string.chat2_along_some, along.joinToString(", "))

    private fun emptyState(history: LinearLayout) = with(ui) {
        emptyHeading = text("", 17, Palette.ink, true).apply { text = emptyTitle(); setLineSpacing(dp(2).toFloat(), 1f) }
        add(history, emptyHeading!!, FILL, WRAP, top = 14)
        emptyAlong = text(alongSentence(goesAlong()), 13, Palette.muted).apply { setLineSpacing(dp(3).toFloat(), 1f) }
        add(history, emptyAlong!!, FILL, WRAP, top = 6)
        val card = stack().apply { background = shape(Palette.paper, 14, Palette.border); clipToOutline = true }
        SUGGESTED.mapNotNull { label -> QUICK.firstOrNull { it.label == label } }.forEachIndexed { i, q ->
            val sentence = ownWording(q) ?: context.getString(q.sentence); val label = context.getString(q.label)
            if (i > 0) add(card, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1, left = 14)
            val r = row().apply {
                pad(this, 14, 11, 4, 11); minimumHeight = dp(46); background = rowRipple()
                contentDescription = "$sentence, $label"
                setOnClickListener { ask(promptOf(q)) }
                setOnLongClickListener { editPrompt(quickId(q), label, q.prompt); true }
            }
            add(r, text(sentence, 14, Palette.ink).apply {
                setLineSpacing(dp(2).toFloat(), 1f); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            }, 0, WRAP, 1f)
            add(r, text(label, 12, Palette.quiet).apply { isSingleLine = true }, WRAP, WRAP, left = 10)
            add(r, icon(R.drawable.ic_pencil, context.getString(R.string.lec2_quick_draft_named, label), tint = Palette.muted) {
                prepare(promptOf(q))
            }, 36, 36, left = 4)
            add(card, r, FILL, WRAP)
        }
        add(history, card, FILL, WRAP, top = 18)
        val others = activeSpace().conversations.size - 1
        if (others > 0) add(history, button(context.resources.getQuantityString(R.plurals.chat2_other_chats, others, others), R.drawable.ic_history, "plain", 13) { openDrawer(false) }.apply {
            setTextColor(Palette.accent); compoundDrawablesRelative[0]?.setTint(Palette.accent); pad(this, 8, 0)
        }, WRAP, 36, top = 12)
    }

    private fun buttonName(p: Provider): String {
        val model = models?.takeIf { it.current(p).isNotBlank() }?.label?.invoke(p)
        return if (model.isNullOrBlank()) displayName(p) else if (p == Provider.COMPATIBLE) model else "${shortName(p)}: $model"
    }

    private fun answerActions(index: Int, turn: kr.penlens.context.Turn, shown: String, spot: LecturePlace.Place?,
                              catchUp: Boolean): View = with(ui) {
        val question = turn.question
        val by = turn.by
        val actions = row()
        if (turn.pageSlot != null && openOrigin != null) add(actions, icon(R.drawable.ic_file_text, context.getString(R.string.ui_open_the_page_for_this_question), tint = Palette.muted) {
            openOrigin.invoke(scopeKey, turn)
        }, 40, 40)
        if (spot != null && place != null) add(actions, button(context.getString(R.string.chat_go_to_page, spot.number), R.drawable.ic_locate_fixed, "outline", 13,
            description = context.getString(R.string.chat_reveal_passage, spot.number)) { place.invoke(spot) }, WRAP, 36, right = 6)
        if (catchUp && memo != null) add(actions, button(context.getString(R.string.ui_add_to_note_as_a_memo), R.drawable.ic_sticky_note, "primary", 13,
            description = context.getString(R.string.ui_insert_the_lecture_recap_as_a_memo_on_this_page)) { memo.invoke(shown, question) }, WRAP, 36, right = 6)
        add(actions, icon(R.drawable.ic_copy, context.getString(R.string.tool_copy), tint = Palette.muted) { copy(shown) }, 40, 40)
        if (!catchUp && (pin != null || remember != null)) add(actions, icon(R.drawable.ic_sticky_note, context.getString(R.string.chat_memo), tint = Palette.muted) { addMemo(shown, question) }, 40, 40)
        if (!catchUp) {
            val redo = icon(R.drawable.ic_refresh_cw, context.getString(R.string.chat_again), tint = Palette.muted) {}
            redo.setOnClickListener { againMenu(redo, index, question) }
            add(actions, redo, 40, 40)
        }
        if (by.isNotBlank()) add(actions, text(by, 12, Palette.quiet).apply {
            isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }, 0, WRAP, 1f, left = 6, right = 12)
        actions
    }

    private fun putBack(owner: Composer, question: String, id: String, scope: String) {
        val (quoted, words) = kr.penlens.context.Quotes.split(question)
        owner.draft = words
        if (quoted != null && owner.quote == null) { owner.quote = quoted; saveQuote(owner, id, scope) }
    }

    private fun quotable(view: android.widget.TextView) {
        view.customSelectionActionModeCallback = object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
                menu.add(android.view.Menu.NONE, QUOTE_ITEM, 0, context.getString(R.string.quote_action))
                return true
            }
            override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false
            override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                if (item.itemId != QUOTE_ITEM) return false
                val all = view.text
                val a = view.selectionStart.coerceIn(0, all.length); val b = view.selectionEnd.coerceIn(0, all.length)
                val picked = all.subSequence(minOf(a, b), maxOf(a, b)).toString()
                mode.finish()
                if (picked.isNotBlank()) quote(picked)
                return true
            }
            override fun onDestroyActionMode(mode: android.view.ActionMode) = Unit
        }
        view.widenPickOnHold()
    }

    private fun copy(text: String) {
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(context.getString(R.string.ui_ai_reply), text))
    }

    private fun addMemo(shown: String, question: String) {
        val field = EditText(context).apply {
            setText(plain(shown)); textSize = 14f; setTextColor(Palette.ink)
            background = ui.shape(Palette.neutral, 10, Palette.border); ui.pad(this, 12, 10)
            gravity = Gravity.TOP or Gravity.START
            isSingleLine = false; minLines = 4; maxLines = 14
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            contentDescription = context.getString(R.string.ui_text_for_the_memo)
        }
        val box = ui.stack().apply { ui.pad(this, 16, 6) }
        ui.add(box, ui.text(context.getString(R.string.ui_remove_any_text_you_do_not_want_to_insert), 13, Palette.muted), FILL, WRAP, bottom = 8)
        ui.add(box, field, FILL, WRAP)
        fun body() = field.text.toString().trim().ifEmpty { toast(context.getString(R.string.ui_enter_some_text_to_insert)); null }
        val builder = PenDialog.Builder(context).setTitle(context.getString(R.string.chat_memo)).setWidth(PenDialog.ROOMY).setView(box)
            .setNegativeButton(context.getString(R.string.c_cancel), null)
        val onPage = pin
        val toMemos = remember
        if (onPage != null) builder.setPositiveButton(context.getString(R.string.memo2_put_on_page)) { _, _ -> body()?.let { onPage(it, question) } }
        if (toMemos != null) {
            val save = android.content.DialogInterface.OnClickListener { _, _ -> body()?.let(toMemos) }
            if (onPage != null) builder.setNeutralButton(context.getString(R.string.ui_save_as_conversation_memo), save) else builder.setPositiveButton(context.getString(R.string.ui_save_as_conversation_memo), save)
        }
        builder.create().show()
    }

    private fun againMenu(anchor: View, index: Int, question: String) {
        val ready = services.filter(providerReady)
        if (ready.isEmpty()) { toast(context.getString(R.string.ui_connect_an_ai_provider_first)); settings(); return }
        var window: android.widget.PopupWindow? = null
        val col = ui.stack().apply { ui.pad(this, 0, 8, 0, 8) }
        fun heading(words: String) = ui.add(col, ui.text(words, 12, Palette.muted, true), FILL, WRAP, left = 16, right = 16, top = 4, bottom = 4)
        fun entry(icon: Int, title: String, about: String?, run: () -> Unit) {
            val r = ui.row().apply {
                ui.pad(this, 16, 8, 16, 8); minimumHeight = ui.dp(44); background = rowRipple()
                contentDescription = listOfNotNull(title, about).joinToString(", ")
                setOnClickListener { window?.dismiss(); run() }
            }
            if (icon != 0) ui.add(r, ui.iconMark(icon, Palette.muted), 18, 18, right = 10)
            val words = ui.stack()
            ui.add(words, ui.text(title, 14, Palette.ink), FILL, WRAP)
            about?.let { ui.add(words, ui.text(it, 12, Palette.quiet).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }, FILL, WRAP, top = 1) }
            ui.add(r, words, 0, WRAP, 1f)
            ui.add(col, r, FILL, WRAP)
        }
        val now = readyProvider()
        heading(context.getString(R.string.chat2_ask_again))
        if (now != null) entry(R.drawable.ic_refresh_cw, context.getString(R.string.chat2_again_same), buttonName(now)) { again(index, question, now, false) }
        val m = models
        if (now != null && m != null) {
            val levels = m.efforts(now, m.current(now)).filter { it != "auto" }
            val current = m.effort(now)
            val level = if (current == "auto") ModelApi.metadata(now, m.current(now))?.defaultEffort else current
            val at = level?.let { levels.indexOf(it) } ?: -1
            val higher = levels.getOrNull(if (at < 0) levels.size else at + 1)
            if (higher != null) entry(R.drawable.ic_settings2, context.getString(R.string.chat2_again_higher), context.getString(R.string.chat2_again_higher_about, ConnectionScreen.effortName(ui.context, higher))) {
                m.chooseEffort(now, higher); syncComposer?.invoke(); again(index, question, now, false)
            }
        }
        val others = ready.filter { it != now }
        if (others.isNotEmpty()) {
            ui.dots(col)
            heading(context.getString(R.string.chat2_again_other))
            others.forEach { p -> entry(0, buttonName(p), null) { again(index, question, p, false) } }
        }
        val card = android.widget.FrameLayout(context).apply {
            background = ui.shape(Palette.paper, 16, Palette.border); elevation = ui.dp(10).toFloat(); clipToOutline = true
            addView(ScrollView(context).apply { addView(col) })
        }
        val width = ui.dp(280)
        window = android.widget.PopupWindow(card, width, WRAP, true).apply {
            elevation = ui.dp(10).toFloat(); isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            showAsDropDown(anchor, anchor.width - width, ui.dp(2))
        }
    }

    private fun again(index: Int, question: String, p: Provider, pick: Boolean) {
        if (disposed) return
        if (busy || asking) { toast(context.getString(R.string.ui_waiting_for_the_previous_reply)); return }
        val choice = models
        if (choice != null && (pick || choice.current(p).isBlank())) { pickModel(p) { again(index, question, p, false) }; return }
        deliver(p, question, null, again = index)
    }

    private fun pickModel(p: Provider, then: (() -> Unit)? = null) {
        val choice = models ?: return
        toast(context.getString(R.string.ui_loading_models_2))
        choice.load(p, false) { catalog ->
            if (disposed) return@load
            if (catalog.models.isEmpty()) { toast(catalog.message.ifBlank { context.getString(R.string.ui_could_not_load_models) }); return@load }
            ConnectionScreen(ui).modelDialog(p, catalog, choice.current(p)) { id ->
                choice.choose(p, id)
                syncComposer?.invoke(); pageChanged()
                if (!disposed) then?.invoke()
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()

    private fun submit() {
        if (busy || asking || disposed) return
        val query = session.draft.trim()
        if (query.isBlank()) { toast(context.getString(R.string.chat_enter_question)); return }
        val chosen = chosen { submit() } ?: return
        val quote = session.quote
        deliver(chosen, kr.penlens.context.Quotes.compose(quote, query), null, typed = true, quote = quote)
    }

    fun catchUp(label: String, prepare: (progress: (String) -> Unit, ready: (Result<Prepared>) -> Unit) -> Unit) {
        if (disposed) return
        if (busy || asking) { toast(context.getString(R.string.ui_waiting_for_the_previous_reply)); return }
        val chosen = chosen { toast(context.getString(R.string.chat_picked_lecture_model)) } ?: return
        val waiting = Request(chosen, label, null, references, false, threadId, ownerScope = scopeKey)
        val owner = session
        owner.failure = null; owner.status = context.getString(R.string.label_checking_the_lecture_recording); owner.sending = waiting
        refresh()
        prepare({ text -> if (!disposed && owner.sending === waiting) { owner.status = text; if (session === owner) paintMessages?.invoke() } }) { result ->
            if (disposed || owner.sending !== waiting) return@prepare
            owner.sending = null; owner.status = null
            result.onFailure { owner.failure = it.shown(context) ?: context.getString(R.string.label_could_not_transcribe_the_lecture_recording) }
            refresh()
            result.onSuccess { ready ->
                val withText = shareNote && describe != null && ready.pages.isNotBlank()
                val places = if (withText) ready.pages else ready.bare
                deliver(chosen, ready.query, listOf(ready.lecture, places).filter { it.isNotBlank() }.joinToString("\n\n"), withText, thread = waiting.conversationId, ownerKey = waiting.ownerScope)
            }
        }
    }

    fun catchUpConsent(): Pair<String, List<String>>? {
        val chosen = readyProvider() ?: return null
        provider = chosen
        if (prefs.getBoolean("consent-${chosen.name}", false)) return null
        val region = allowRegion && hasRegion()
        val withText = shareNote && describe != null
        val parts = buildList {
            add(when {
                region && shareRegion -> context.getString(R.string.label_selected_area_including_handwriting)
                !region && shareScreen -> context.getString(R.string.label_visible_screen_including_handwriting)
                else -> context.getString(R.string.ui_no_image)
            })
            if (withText) add(context.getString(R.string.ui_note_title_page_count_current_page_and_text_boxes))
            if (notePdf && sharePdf && chosen != Provider.COMPATIBLE) add(context.getString(R.string.ui_entire_annotated_pdf))
            add(context.getString(R.string.ui_timestamped_lecture_transcript) + if (withText) context.getString(R.string.ui_and_text_from_matching_pages) else "")
            if (references && activeSpace().hasReferences()) add(context.getString(R.string.ui_previous_messages_in_this_conversation_and_selected_memos))
        }
        return chosen.label to parts
    }

    fun agreeCatchUp() {
        val chosen = readyProvider() ?: return
        provider = chosen
        prefs.edit().putBoolean("consent-${chosen.name}", true).apply()
    }

    private fun readyProvider(): Provider? = provider?.takeIf(providerReady) ?: services.firstOrNull(providerReady)

    private fun chosen(after: () -> Unit): Provider? {
        val chosen = readyProvider()
        if (chosen == null) { toast(context.getString(R.string.ui_connect_an_ai_provider_first)); settings(); return null }
        provider = chosen
        if (models != null && models.current(chosen).isBlank()) { pickModel(chosen, after); return null }
        return chosen
    }

    private fun deliver(chosen: Provider, query: String, lecture: String?, lecturePages: Boolean = false,
                        again: Int? = null, typed: Boolean = false, thread: String = threadId, ownerKey: String = scopeKey,
                        quote: String? = null) {
        val owner = composer(thread, ownerKey)
        val region = allowRegion && hasRegion()
        val scope = when {
            region && shareRegion -> Scope.REGION
            offerScreen && !region && shareScreen -> Scope.PAGE
            else -> Scope.NONE
        }
        val image = owner.visual ?: if (scope == Scope.NONE) null else capture(scope)
        if (scope != Scope.NONE && image == null) toast(context.getString(R.string.chat_no_image_send))
        val notes = if (shareNote) describe?.invoke() else null
        val space = activeSpace()
        val request = Request(chosen, query, image, references, lecture == null && web && supportsSearch(chosen), thread, notes,
            notePdf && sharePdf && chosen != Provider.COMPATIBLE, lecture, lecturePages, again, typed,
            replyTo = owner.replyTo, ownerScope = ownerKey, pageSlot = sourcePage(),
            attachments = if (again == null && lecture == null) owner.attached.toList() else emptyList(), quote = quote)
        if (prefs.getBoolean("consent-${chosen.name}", false)) { go(request); return }
        asking = true
        val box = ui.stack().apply { ui.pad(this, 16, 6) }
        ui.add(box, ui.text(query.trim(), 14).apply {
            maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END
            background = ui.shape(Palette.neutral, 10); ui.pad(this, 12, 8)
        }, FILL, WRAP, bottom = 10)
        val parts = buildList {
            add(image?.let { context.getString(R.string.chat_include_image, it.displayLabel) } ?: context.getString(R.string.ui_no_image))
            if (notes != null) add(context.getString(R.string.ui_note_title_page_count_current_page_and_text_boxes))
            if (request.pdf) add(context.getString(R.string.ui_entire_annotated_pdf))
            if (request.attachments.isNotEmpty()) add(context.getString(R.string.ai_attach_consent, attachedNames(request.attachments).joinToString(", ")))
            if (request.lecture != null) add(context.getString(R.string.ui_timestamped_lecture_transcript) + if (request.lecturePages) context.getString(R.string.ui_and_text_from_matching_pages) else "")
            if (references && space.hasReferences(thread)) add(context.getString(R.string.ui_previous_messages_in_this_conversation_and_selected_memos))
            if (request.web) add(context.getString(R.string.ui_allow_web_search))
        }
        ui.add(box, ui.text(parts.joinToString("\n") { "• $it" }, 14).apply { setLineSpacing(ui.dp(3).toFloat(), 1f) }, FILL, WRAP, bottom = 8)
        image?.let {
            ui.add(box, ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER; setImageBitmap(it.image)
                contentDescription = context.getString(R.string.ui_preview_the_screen_to_send)
            }, FILL, 150, bottom = 6)
        }
        val remember = CheckBox(context).apply { text = context.getString(R.string.ui_send_without_asking_next_time); isChecked = true }
        ui.add(box, remember, FILL, 48)
        ui.add(box, ui.text(context.getString(R.string.chat2_change_anytime), 13, Palette.muted), FILL, WRAP)
        var sent = false
        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.chat_consent_provider, chosen.label)).setWidth(PenDialog.ROOMY)
            .setView(ScrollView(context).apply { addView(box) })
            .setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.ui_send)) { _, _ ->
                sent = true
                if (remember.isChecked) prefs.edit().putBoolean("consent-${chosen.name}", true).apply()
                go(request)
            }.create()
        dialog.setOnDismissListener {
            asking = false
            if (!sent && !disposed && !request.typed && request.lecture == null && owner.draft.isBlank()) {
                putBack(owner, query, thread, ownerKey); refresh()
            }
        }
        dialog.show()
    }

    private fun go(request: Request) {
        if (disposed) return
        val field = input
        field?.let { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        targetTurn = null
        val old = request.query
        val typed = request.typed
        val id = request.conversationId
        val ownerKey = request.ownerScope
        val owner = composer(id, ownerKey)
        owner.failure = null; owner.sending = request; owner.status = null
        inFlight["$ownerKey/$id"] = owner
        if (typed) { owner.draft = ""; saveDraft(id, "", ownerKey); if (session === owner) field?.setText("") }
        if (request.quote != null) { owner.quote = null; saveQuote(owner, id, ownerKey) }
        refresh()
        send(request) { result ->
            inFlight.remove("$ownerKey/$id")
            owner.sending = null
            if (result.isFailure && !owner.deleted) {
                owner.failure = result.exceptionOrNull()?.shown(context) ?: context.getString(R.string.label_no_reply_received)
                if (owner.draft.isBlank() && (typed || request.lecture == null)) putBack(owner, old, id, ownerKey)
                saveDraft(id, owner.draft, ownerKey)
            } else { owner.replyTo = null; owner.attached.removeAll(request.attachments) }
            if (!disposed && session === owner) refresh()
        }
    }

    companion object {
        private const val DRAFTS = "penlens-ai-drafts"
        private val inFlight = mutableMapOf<String, Composer>()
        fun forgetDraft(context: Context, scope: String, id: String) {
            val key = "$scope/$id"
            inFlight[key]?.let { it.deleted = true; it.draft = ""; it.sending?.stop?.complete(Unit) }
            context.getSharedPreferences(DRAFTS, Context.MODE_PRIVATE).edit().remove(key).remove(key + QUOTE_KEY).apply()
        }
        private const val QUOTE_KEY = "#quote"
        private const val QUOTE_ITEM = 0x5155
        private const val SUGGEST_DELAY = 1200L
        private const val SHOWN_TURNS = 12

        class Quick(val label: Int, val about: Int, val sentence: Int, val prompt: String)

        val QUICK = listOf(
            Quick(R.string.quick_summary, R.string.chat2_quick_summary_about, R.string.chat2_quick_summary_sentence,
                "이 내용을 공부용으로 요약해 줘. 맨 위에 무엇에 관한 내용인지 한 문장, 그 아래 꼭 기억할 점 3~6개를 글머리로. " +
                    "정의와 식은 자료의 기호 그대로 쓰고, 자료에 없는 내용은 보태지 마."),
            Quick(R.string.quick_translate, R.string.chat2_quick_translate_about, R.string.chat2_quick_translate_sentence,
                "이 내용을 자연스러운 한국어로 옮겨 줘. 이미 한국어인 부분은 영어로. 전문 용어는 처음 나올 때 원어를 괄호에 함께 쓰고, " +
                    "수식, 기호, 코드, 고유명사는 그대로 둬. 문단과 목록은 원문 모양대로."),
            Quick(R.string.quick_explain, R.string.chat2_quick_explain_about, R.string.chat2_quick_explain_sentence,
                "이 내용을 처음 배우는 사람이 이해하도록 풀어 줘. 먼저 한두 문장으로 큰 그림을 말하고, 핵심 개념을 하나씩 " +
                    "왜 그런지와 함께 설명한 뒤, 짧은 예를 하나 들어 줘. 처음 나오는 용어는 바로 뜻을 붙이고 자료의 기호를 그대로 써."),
            Quick(R.string.quick_key_points, R.string.chat2_quick_key_points_about, R.string.chat2_quick_key_points_sentence,
                "이 내용에서 시험에 나올 만한 것을 표로 정리해 줘. 열은 개념, 정의나 식, 언제 쓰는지, 자주 하는 실수. " +
                    "식은 LaTeX로, 자료에 있는 것만 넣어 줘."),
            Quick(R.string.quick_solve, R.string.chat2_quick_solve_about, R.string.chat2_quick_solve_sentence,
                "이 문제를 풀어 줘. 주어진 것과 구할 것을 먼저 정리하고, 쓸 원리와 그 이유를 말한 뒤 단계별로 계산해 줘. " +
                    "단위와 부호를 확인하고 마지막 줄에 답을 굵게. 손글씨나 그림에서 읽기 애매한 값은 어떻게 읽었는지 먼저 밝혀 줘. " +
                    "내가 푼 흔적이 있으면 어디가 맞고 어디서 틀렸는지도 짚어 줘."),
            Quick(R.string.quick_polish, R.string.chat2_quick_polish_about, R.string.chat2_quick_polish_sentence,
                "이 글의 맞춤법, 띄어쓰기, 문장을 고쳐 줘. 뜻과 말투는 그대로 두고, 고친 곳만 표로(원래, 고친 글, 이유) 보여 준 뒤 " +
                    "맨 아래에 고친 전체 글을 붙여 줘."),
            Quick(R.string.quick_quiz, R.string.chat2_quick_quiz_about, R.string.chat2_quick_quiz_sentence,
                "이 내용으로 확인 문제 5개를 만들어 줘. 개념을 묻는 것 2개, 계산이나 적용 2개, 헷갈리기 쉬운 점을 묻는 것 1개로. " +
                    "문제를 먼저 다 쓰고, 답과 짧은 해설은 맨 아래 '답' 제목 밑에 따로 모아 줘."))
        private val SUGGESTED = listOf(R.string.quick_summary, R.string.quick_explain, R.string.quick_key_points, R.string.quick_quiz)

        fun chipModel(label: String): String {
            val plain = label.substringAfterLast(": ").substringBefore("  (").trim()
            val bare = plain.replace(Regex("^(models/)?(chatgpt|gpt|claude|gemini)[- ]", RegexOption.IGNORE_CASE), "")
                .replace(Regex("-(\\d{4}-\\d{2}-\\d{2}|\\d{8})$"), "")
            val words = mutableListOf<String>()
            for (w in bare.split(' ', '-', '_').filter { it.isNotBlank() }) {
                val last = words.lastOrNull()
                if (last != null && w.length <= 2 && last.length <= 2 && w.all(Char::isDigit) && last.all(Char::isDigit)) words[words.lastIndex] = "$last.$w"
                else words += w
            }
            return words.joinToString(" ") { w -> if (w.first().isLetter()) w.replaceFirstChar { it.uppercaseChar() } else w }.ifBlank { plain }
        }

        fun chipEffort(value: String): String? = when (value) {
            "", "auto" -> null
            "xhigh" -> "XHigh"
            "none", "minimal", "low", "medium", "high", "max" -> value.replaceFirstChar { it.uppercaseChar() }
            else -> value
        }

        fun shortName(p: Provider) = when (p) { Provider.OPENAI -> "OpenAI"; Provider.CHATGPT -> "ChatGPT"; Provider.CLAUDE -> "Claude"; Provider.GEMINI -> "Gemini"; Provider.COMPATIBLE -> "다른 API" }

        fun plain(markdown: String): String = markdown.lines()
            .filterNot { it.trim().matches(Regex("([-*_]\\s*){3,}")) || it.trim().startsWith("```") }
            .joinToString("\n") { line ->
                line.replace(Regex("^\\s{0,3}#{1,6}\\s+"), "")
                    .replace(Regex("^(\\s*)[-*+]\\s+"), "$1• ")
                    .replace(Regex("^\\s*>\\s?"), "")
                    .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1").replace(Regex("__(.+?)__"), "$1")
                    .replace("`", "")
            }.replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
