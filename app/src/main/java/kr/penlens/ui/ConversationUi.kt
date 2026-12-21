package kr.penlens.ui

import kr.penlens.R

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import kr.penlens.context.Conversation
import kr.penlens.context.ConversationStore
import kr.penlens.context.AiRecord
import kr.penlens.context.Turn
import java.text.DateFormat
import java.util.Date

internal fun kr.penlens.context.Conversation.uiTitle(context: Context): String {
    if (name.isNotBlank() && !(id == "first" && name == "기본 대화")) return name
    val question = turns.firstOrNull()?.question ?: return context.getString(R.string.chat_unnamed)
    if (kr.penlens.assist.CatchUp.isQuestion(question)) return kr.penlens.assist.CatchUp.LABEL
    return question.lineSequence().firstOrNull { it.isNotBlank() }?.take(80)
        ?: context.getString(R.string.chat_unnamed)
}

internal object ConversationUi {
    fun record(turns: List<kr.penlens.context.Turn>): String = turns.joinToString("\n\n---\n\n") { turn ->
        val catchUp = kr.penlens.assist.CatchUp.isQuestion(turn.question)
        val question = if (catchUp) kr.penlens.assist.CatchUp.LABEL else turn.question
        var answer = if (turn.answer.isEmpty()) "저장된 답변이 없어요."
            else kr.penlens.assist.LecturePlace.read(turn.answer, catchUp).first
        if (answer.lines().count { FENCE.matches(it) } % 2 == 1) answer += "\n```"
        "**질문**\n\n" + question.trim().lines().joinToString("\n") { "> $it" } + "\n\n" + answer
    }
    private val FENCE = Regex("^\\s*(```|~~~).*$")

    fun status(context: Context, turn: Turn): String = when (turn.status) {
        "pending" -> context.getString(R.string.chat_wait_reply)
        "interrupted" -> context.getString(R.string.chat_interrupted)
        "failed" -> context.getString(R.string.chat_failed)
        else -> if (turn.answer.isEmpty()) context.getString(R.string.chat_no_answer) else ""
    }

    fun sessions(ui: Ui, store: ConversationStore, scope: String?, sourceName: (String) -> String,
                 open: (String, String, String?) -> Unit, search: () -> Unit,
                 export: (Conversation) -> Unit, owner: (String, () -> Unit) -> Unit = { _, then -> then() }) = with(ui) {
        val ctx = ui.context
        val body = stack()
        val controls = row()
        val list = android.widget.ListView(ctx)
        add(body, controls, FILL, WRAP)
        add(body, list, FILL, (ctx.resources.configuration.screenHeightDp * .50f).toInt())
        val dialog = PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.library_chats)).setWidth(PenDialog.ROOMY).setView(body)
            .setNegativeButton(ui.context.getString(R.string.c_close), null).create()
        val groups = mutableMapOf<String, List<Conversation>>()
        fun load(key: String) { groups[key] = store.sessions(key) }
        val noteList = scope?.startsWith("note:") == true
        fun loadScopes() {
            groups.clear()
            val scopes = when {
                scope == null -> store.sessionScopes()
                noteList && store.shareNoteSession -> store.sessionScopes().filter { it.startsWith("note:") }.toSet() + scope
                else -> setOf(scope)
            }
            scopes.forEach(::load)
        }
        loadScopes()
        var sessions = emptyList<Pair<String, Conversation>>()
        fun choose(key: String, id: String) { dialog.dismiss(); open(key, id, null) }
        add(controls, button(ui.context.getString(R.string.chat_unnamed), style = "primary") {
            val key = scope ?: "global"; choose(key, store.addThread(key))
        }, 0, 42, 1f)
        add(controls, button(ui.context.getString(R.string.ui_search_conversations), style = "outline") { dialog.dismiss(); search() }, 0, 42, 1f)
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = sessions.size
            override fun getItem(position: Int) = sessions[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val (key, chat) = getItem(position)
                val line = row()
                val labels = stack().apply { pad(this, 12, 7); setOnClickListener { choose(key, chat.id) } }
                add(labels, text(chat.uiTitle(ctx), 16, bold = true).apply { maxLines = 1 }, FILL, WRAP)
                val last = chat.turns.lastOrNull()
                val preview = last?.answer?.takeIf(String::isNotBlank) ?: last?.let { status(ctx, it) }.orEmpty()
                add(labels, text(listOf(sourceName(key), preview.replace('\n', ' ').take(100)).filter(String::isNotBlank)
                    .joinToString(" · "), 13, Palette.muted).apply { maxLines = 2 }, FILL, WRAP)
                add(line, labels, 0, WRAP, 1f)
                val more = icon(kr.penlens.R.drawable.ic_ellipsis_vertical, ui.context.getString(R.string.chat_named_menu, chat.uiTitle(ctx))) {}
                more.setOnClickListener {
                    android.widget.PopupMenu(ctx, more).apply {
                        menu.add(ui.context.getString(R.string.chat_rename)).setOnMenuItemClickListener {
                            textInput(ctx, ui.context.getString(R.string.ui_conversation_name), chat.title) { name -> owner(key) { store.rename(key, name, chat.id) } }; true
                        }
                        menu.add(ui.context.getString(R.string.chat_export)).setOnMenuItemClickListener { export(chat); true }
                        menu.add(ui.context.getString(R.string.chat_context_memos)).setOnMenuItemClickListener {
                            owner(key) { store.select(key, chat.id); settings(ui, store, key) }; true
                        }
                        menu.add(ui.context.getString(R.string.chat_delete)).setOnMenuItemClickListener {
                            PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.chat_delete_q)).setMessage(chat.title)
                                .setNegativeButton(ui.context.getString(R.string.c_cancel), null).setPositiveButton(ui.context.getString(R.string.c_delete)) { _, _ ->
                                    owner(key) {
                                        val gone = runCatching { store.removeThread(key, chat.id) }.isSuccess &&
                                            store.sessions(key).none { it.id == chat.id }
                                        if (gone) NoteChatPanel.forgetDraft(ctx, key, chat.id)
                                        else android.widget.Toast.makeText(ctx, R.string.chat_delete_failed, android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }.show()
                            true
                        }
                    }.show()
                }
                add(line, more, 44, 48)
                return line
            }
        }
        list.adapter = adapter
        val empty = text(ui.context.getString(R.string.chat_list_empty), 14, Palette.muted).apply { pad(this, 12, 12) }
        add(body, empty, FILL, WRAP)
        list.emptyView = empty
        fun update() {
            sessions = groups.flatMap { (key, chats) -> chats.map { key to it } }
                .sortedByDescending { (_, chat) -> chat.turns.lastOrNull()?.createdAt ?: chat.order ?: 0L }
            adapter.notifyDataSetChanged()
        }
        if (scope == null || noteList) {
            val mode = button("", style = "plain", size = 13, description = ui.context.getString(R.string.ui_conversation_when_switching_notes)) {}
            fun label() { mode.text = if (store.shareNoteSession) ui.context.getString(R.string.ui_keep_conversation) else ui.context.getString(R.string.ui_conversation_per_note) }
            label()
            mode.setOnClickListener {
                PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.chat_mode_label)).setItems(arrayOf(ui.context.getString(R.string.chat_mode_keep), ui.context.getString(R.string.chat_mode_note))) { _, which ->
                    store.setNoteMode(which == 0, scope)
                    label(); loadScopes(); update()
                }.show()
            }
            add(controls, mode, WRAP, 42)
        }
        val prefs = ctx.getSharedPreferences(ConversationStore.PREFS, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && (scope == null || scope == key || noteList && store.shareNoteSession && key.startsWith("note:"))) {
                if (prefs.contains(key) || key == scope || key == "global") load(key) else groups.remove(key)
                update()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        dialog.setOnDismissListener { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        update(); dialog.show()
    }

    fun records(ui: Ui, store: ConversationStore, scope: String?, title: (String) -> String,
                pageNumber: (AiRecord) -> Int?, openPage: (AiRecord) -> Unit,
                open: (AiRecord) -> Unit, ask: (AiRecord, Boolean) -> Unit,
                owner: (String, () -> Unit) -> Unit = { _, then -> then() }) = with(ui) {
        val ctx = ui.context
        val body = stack()
        val search = EditText(ctx).apply { hint = ui.context.getString(R.string.ui_search_questions_replies_notes_and_models); isSingleLine = true }
        add(body, search, FILL, 48)
        val all = CheckBox(ctx).apply { text = ui.context.getString(R.string.ui_search_all_records) }
        if (scope != null) add(body, all, FILL, 40)
        val list = android.widget.ListView(ctx)
        add(body, list, FILL, (ctx.resources.configuration.screenHeightDp * .45f).toInt())
        val builder = PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.ui_search_conversations)).setWidth(PenDialog.ROOMY).setView(body).setNegativeButton(ui.context.getString(R.string.c_close), null)
        val dialog = builder.create()
        val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        fun meta(item: AiRecord) = listOfNotNull(title(item.scope), item.threadName,
            item.turn.sourceNoteId?.let { "note:$it" }?.takeIf { it != item.scope }?.let(title), pageNumber(item)?.let { ui.context.getString(R.string.chat_page_number, it) },
            item.turn.createdAt?.let { dates.format(Date(it)) }, item.turn.by.takeIf(String::isNotBlank),
            status(ctx, item.turn).takeIf(String::isNotBlank), item.turn.revisionOf?.let { ui.context.getString(R.string.ui_regenerate) }).joinToString(" · ")
        class Row(val item: AiRecord) {
            val details = meta(item)
            private val question = if (kr.penlens.assist.CatchUp.isQuestion(item.turn.question)) kr.penlens.assist.CatchUp.LABEL
                else kr.penlens.context.Quotes.question(item.turn.question)
            private val label = question.replace('\n', ' ').take(110) + "\n" + details
            override fun toString() = label
        }
        val indexed = mutableMapOf<String?, List<Row>>()
        fun rows(key: String?) = indexed.getOrPut(key) { store.records(key).map(::Row) }
        val adapter = android.widget.ArrayAdapter<Row>(ctx, android.R.layout.simple_list_item_1)
        list.adapter = adapter
        val empty = text("", 14, Palette.muted).apply { pad(this, 12, 12) }
        add(body, empty, FILL, WRAP)
        list.emptyView = empty
        fun filter() {
            val q = search.text.toString().trim()
            val source = rows(if (all.isChecked) null else scope)
            val visible = if (q.isEmpty()) source else source.filter { row ->
                row.item.turn.question.contains(q, true) || row.item.turn.answer.contains(q, true) || row.details.contains(q, true)
            }
            empty.text = if (q.isEmpty()) ui.context.getString(R.string.ui_no_saved_questions_yet) else ui.context.getString(R.string.chat_list_none)
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(visible)
            adapter.notifyDataSetChanged()
        }
        val prefs = ctx.getSharedPreferences(ConversationStore.PREFS, Context.MODE_PRIVATE)
        val changed = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null) {
                indexed.remove(key)
                indexed[null]?.let { previous ->
                    indexed[null] = (previous.filterNot { it.item.scope == key } + rows(key))
                        .sortedWith(compareByDescending<Row> { it.item.turn.createdAt }.thenByDescending { it.item.turn.order })
                }
                if (key == scope || scope == null || all.isChecked) filter()
            }
        }
        all.setOnCheckedChangeListener { _, _ -> filter() }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = filter()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        list.setOnItemClickListener { _, _, index, _ ->
            adapter.getItem(index)?.let { dialog.dismiss(); open(it.item) }
        }
        list.setOnItemLongClickListener { _, _, index, _ ->
            val row = adapter.getItem(index) ?: return@setOnItemLongClickListener false
            val item = row.item
            val content = stack().apply { pad(this, 16, 10) }
            val pages = AnswerViews(ctx)
            add(content, text(row.details, 13, Palette.muted), FILL, WRAP, bottom = 6)
            pages.attach(content, item.turn.id, record(listOf(item.turn)))
            item.turn.error?.let { add(content, text(it, 13, Palette.danger), FILL, WRAP) }
            val detail = PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.ui_questions_and_replies)).setWidth(PenDialog.ROOMY)
                .setView(ScrollView(ctx).apply { addView(content) }).setNegativeButton(ui.context.getString(R.string.c_close), null).create()
            fun leave(action: () -> Unit) { detail.dismiss(); dialog.dismiss(); action() }
            if (pageNumber(item) != null) add(content, button(ui.context.getString(R.string.ui_open_original_page), style="outline") {
                leave { openPage(item) }
            }, FILL, 42)
            else if (item.turn.pageSlot != null) add(content, text(ui.context.getString(R.string.ui_could_not_find_the_original_page), 13, Palette.muted), FILL, WRAP)
            add(content, button(ui.context.getString(R.string.chat_followup), style="outline") { leave { ask(item, false) } }, FILL, 42)
            add(content, button(ui.context.getString(R.string.ui_regenerate_reply), style="outline") { leave { ask(item, true) } }, FILL, 42)
            add(content, button(ui.context.getString(R.string.ui_delete_this_record), style="plain") {
                PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.ui_delete_this_record_2)).setMessage(ui.context.getString(R.string.ui_delete_the_question_and_reply_if_openai_stores_a_copy_penlens_wil))
                    .setNegativeButton(ui.context.getString(R.string.c_cancel), null).setPositiveButton(ui.context.getString(R.string.ui_delete)) { _, _ ->
                        owner(item.scope) {
                            val gone = runCatching { store.removeRecord(item) }.isSuccess &&
                                store.sessions(item.scope).none { chat -> chat.id == item.thread && chat.turns.any { it.id == item.turn.id } }
                            if (gone) detail.dismiss()
                            else android.widget.Toast.makeText(ctx, R.string.chat_delete_failed, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }.show()
            }, FILL, 42)
            detail.setOnDismissListener { pages.release() }
            detail.show(); true
        }
        filter()
        prefs.registerOnSharedPreferenceChangeListener(changed)
        dialog.setOnDismissListener { prefs.unregisterOnSharedPreferenceChangeListener(changed) }
        dialog.show()
    }

    private fun settings(ui: Ui, store: ConversationStore, id: String, onClose: (() -> Unit)? = null) {
        val ctx = ui.context
        val model = store.read(id)
        val chat = model.current
        val holder = ui.stack().apply { ui.pad(this, 14, 8, 14, 11) }
        val scroll = ScrollView(ctx).apply { addView(holder) }
        val dialog = PenDialog.Builder(ctx).setTitle(ui.context.getString(R.string.chat_context_memos)).setWidth(PenDialog.ROOMY).setView(scroll).setNegativeButton(ui.context.getString(R.string.c_close),null).create()
        dialog.setOnDismissListener { onClose?.invoke() }
        fun openAgain(work: () -> Unit) {
            try { work(); dialog.dismiss(); settings(ui,store,id,onClose) }
            catch (e: Exception) { android.widget.Toast.makeText(ctx,e.shown(ctx) ?: ui.context.getString(R.string.ui_could_not_save),android.widget.Toast.LENGTH_SHORT).show() }
        }
        fun confirm(title: String, message: String, action: String, work: () -> Unit) {
            PenDialog.Builder(ctx).setTitle(title).setMessage(message).setNegativeButton(ui.context.getString(R.string.c_cancel), null)
                .setPositiveButton(action) { _, _ -> openAgain(work) }.show()
        }
        with(ui) {
            add(holder,CheckBox(ctx).apply {
                text=ui.context.getString(R.string.ui_include_earlier_questions_and_replies_as_context)
                isChecked=chat.includePriorTurns
                setOnCheckedChangeListener { _,checked -> store.setIncludePriorTurns(id,checked) }
            },FILL,44)
            line(holder)
            add(holder,text(ui.context.getString(R.string.ui_include_selected_memos_with_the_next_question),14,Palette.muted,true),FILL,WRAP,top=10,bottom=5)
            add(holder,button(ui.context.getString(R.string.chat_memo),style="outline") {
                textInput(ctx,ui.context.getString(R.string.chat_memo),"") { openAgain { store.remember(id,it) } }
            },FILL,41)
            for (memo in model.memories) {
                val content=row()
                add(content,CheckBox(ctx).apply {
                    text=memo.text.take(110)
                    isChecked=memo.included
                    setOnCheckedChangeListener { _,on -> store.setMemory(id,memo.id,on) }
                },0,WRAP,1f)
                add(content,button(ui.context.getString(R.string.ui_edit),style="outline",size=12) {
                    textInput(ctx,ui.context.getString(R.string.ui_edit_memo),memo.text) { openAgain { store.editMemory(id,memo.id,it) } }
                },52,38,right=4)
                add(content,button(ui.context.getString(R.string.ui_delete),style="outline",size=12,description=ui.context.getString(R.string.chat_delete_named_memo, memo.text.take(40))) {
                    confirm(ui.context.getString(R.string.ui_delete_memo), ui.context.getString(R.string.ui_this_memo_will_be_permanently_deleted), ui.context.getString(R.string.ui_delete)) { store.removeMemory(id,memo.id) }
                },60,38)
                add(holder,content,FILL,WRAP,top=4)
            }
        }
        dialog.show()
    }

    private fun textInput(context: Context, label: String, initial: String, save: (String)->Unit) {
        val input=EditText(context).apply { setText(initial); maxLines=5; isSingleLine=false }
        val dialog=PenDialog.Builder(context).setTitle(label).setView(input).setNegativeButton(context.getString(R.string.c_cancel),null).setPositiveButton(context.getString(R.string.c_save),null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value=input.text.toString().trim()
            if (value.isEmpty()) input.error=context.getString(R.string.memo_enter_content)
            else { save(value); dialog.dismiss() }
        }
    }
}

internal class AssistantCrop(context: Context, private val source: Bitmap) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val imageBounds = RectF()
    private val choice = RectF(0f,0f,1f,1f)
    private var startX=0f
    private var startY=0f
    private var startT=0f
    private var startU=0f
    init { contentDescription=context.getString(R.string.artifact_crop_description) }
    override fun onDraw(canvas: Canvas) {
        val scale=minOf(width.toFloat()/source.width,height.toFloat()/source.height)
        val w=source.width*scale; val h=source.height*scale
        imageBounds.set((width-w)/2,(height-h)/2,(width+w)/2,(height+h)/2)
        canvas.drawColor(Palette.canvas)
        canvas.drawBitmap(source,null,imageBounds,paint)
        val selected=RectF(imageBounds.left+choice.left*w,imageBounds.top+choice.top*h,
            imageBounds.left+choice.right*w,imageBounds.top+choice.bottom*h)
        paint.color=0x70303044
        canvas.drawRect(imageBounds.left,imageBounds.top,imageBounds.right,selected.top,paint)
        canvas.drawRect(imageBounds.left,selected.bottom,imageBounds.right,imageBounds.bottom,paint)
        canvas.drawRect(imageBounds.left,selected.top,selected.left,selected.bottom,paint)
        canvas.drawRect(selected.right,selected.top,imageBounds.right,selected.bottom,paint)
        paint.color=Palette.accent; paint.strokeWidth=3f; paint.style=Paint.Style.STROKE
        canvas.drawRect(selected,paint); paint.style=Paint.Style.FILL
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageBounds.isEmpty) return false
        val x=((event.x-imageBounds.left)/imageBounds.width()).coerceIn(0f,1f)
        val y=((event.y-imageBounds.top)/imageBounds.height()).coerceIn(0f,1f)
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!imageBounds.contains(event.x,event.y)) return false
                startX=x; startY=y; startT=event.x; startU=event.y
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP -> {
                if (kotlin.math.abs(event.x-startT)>8 && kotlin.math.abs(event.y-startU)>8) {
                    choice.set(minOf(x,startX),minOf(y,startY),maxOf(x,startX),maxOf(y,startY))
                    invalidate()
                }
                if (event.actionMasked==MotionEvent.ACTION_UP) parent.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
    fun crop(): Bitmap {
        val left=(choice.left*source.width).toInt().coerceIn(0,source.width-1)
        val top=(choice.top*source.height).toInt().coerceIn(0,source.height-1)
        val w=((choice.right-choice.left)*source.width).toInt().coerceIn(1,source.width-left)
        val h=((choice.bottom-choice.top)*source.height).toInt().coerceIn(1,source.height-top)
        return Bitmap.createBitmap(source,left,top,w,h)
    }
}
