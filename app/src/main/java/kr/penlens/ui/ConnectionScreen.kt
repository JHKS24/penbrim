package kr.penlens.ui

import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.AdapterView
import android.widget.Spinner
import kr.penlens.provider.ApiModel
import kr.penlens.provider.ModelApi
import java.util.Locale
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.Provider
import kr.penlens.provider.OtherApi
import kr.penlens.provider.OtherApis
import kr.penlens.provider.TaskModels.Choice as JobChoice
import kr.penlens.provider.TaskModels.Task as JobTask
import kr.penlens.sync.AutoSync
import kr.penlens.error.ErrorCode
import kr.penlens.error.CodedIllegalArgumentException

internal data class CatalogView(
    val models: List<ApiModel> = emptyList(),
    val message: String = "",
)

internal interface OtherApiAccess {
    fun list(): List<kr.penlens.provider.OtherApi>
    fun hasKey(id: String): Boolean
    fun save(api: kr.penlens.provider.OtherApi, key: String)
    fun remove(id: String)
    fun models(api: kr.penlens.provider.OtherApi, done: (CatalogView) -> Unit)
}

internal interface TaskAccess {
    fun get(task: kr.penlens.provider.TaskModels.Task): kr.penlens.provider.TaskModels.Choice?
    fun set(task: kr.penlens.provider.TaskModels.Task, choice: kr.penlens.provider.TaskModels.Choice?)
    fun suggestOn(): Boolean = false
    fun setSuggestOn(on: Boolean) {}
    fun tutorOn(): Boolean = false
    fun setTutorOn(on: Boolean) {}
    fun nameOn(): Boolean = false
    fun setNameOn(on: Boolean) {}
}

internal interface AdvancedAccess {
    fun cacheBytes(): Long
    fun clearCache()
    fun resetConsents()
}

internal class ConnectionScreen(private val ui: Ui, private val openSync: Boolean = false) {
    private var shown: Int
        get() = lastSection
        set(value) { lastSection = value }

    private class RailEntry(val view: LinearLayout, val icon: ImageView, val label: TextView, val badge: TextView)
    private var rail: List<RailEntry> = emptyList()
    private var railPages: List<View> = emptyList()

    private fun input(hintText: String, preset: String = "", inputKind: Int = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                      privateValue: Boolean = false) = with(ui) {
        EditText(context).apply {
            isSingleLine = true
            hint = hintText
            contentDescription = hintText
            setText(preset)
            inputType = InputType.TYPE_CLASS_TEXT or inputKind
            typeface = android.graphics.Typeface.DEFAULT
            setTextSize(15f)
            setTextColor(Palette.ink)
            setHintTextColor(Palette.quiet)
            isSaveEnabled = !privateValue
            if (privateValue) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            fieldLook(this)
        }
    }

    private fun nearbyRows(box: LinearLayout, status: TextView) = with(ui) {
        val activity = context as MainActivity
        val pin = activity.nearbyPin()
        fun confirm(code: String) {
            PenDialog.Builder(context).setTitle(tx(R.string.nearby_confirm)).setMessage(tx(R.string.nearby_confirm_d))
                .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.nearby_connect)) { _, _ ->
                    activity.pairMac(code) { status.text = it }
                }.show()
        }
        fun scan() = activity.scanMacCode { result ->
            result.onSuccess { confirm(it) }.onFailure { status.text = tx(R.string.error_cht_144) }
        }
        fun enter() {
            val field = input(tx(R.string.nearby_paste), inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
            val dialog = PenDialog.Builder(context).setTitle(tx(R.string.nearby_code)).setView(field)
                .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.nearby_next)) { _, _ ->
                    confirm(field.text.toString().trim())
                }.show()
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        val slides = listOf(R.string.nearby_title to R.string.nearby_intro, R.string.nearby_travel to R.string.nearby_travel_d,
            R.string.nearby_cloud to R.string.nearby_cloud_d)
        val guide = stack()
        fun page(at: Int) {
            guide.removeAllViews()
            val (title, copy) = slides[at]
            val content = listRow(tx(title), tx(copy), tag = statusTag(if (at == 0) tx(R.string.nearby_recommend) else "${at+1}/3",
                if (at == 0) Tone.OK else Tone.NEUTRAL, small = true))
            val controls = row()
            if (at > 0) add(controls, button(tx(R.string.nearby_previous), size = 13) { page(at - 1) }, WRAP, 38)
            add(controls, button(tx(if (at < 2) R.string.nearby_next else R.string.nearby_start), size = 13) { page((at + 1) % 3) }, WRAP, 38)
            add(controls, View(context), 0, 1, 1f)
            add(controls, button(tx(R.string.nearby_code), style = "outline", size = 13) { enter() }, WRAP, 38)
            add(controls, button(tx(R.string.nearby_scan), style = "primary", size = 13) { scan() }, WRAP, 38, left = 8)
            add(content.main, controls, FILL, WRAP, top = 10)
            add(guide, content.view, FILL, WRAP)
        }
        if (pin.isEmpty()) {
            status.text = tx(R.string.nearby_contact)
            page(0)
            add(box, guide, FILL, WRAP)
        } else {
            val disconnect = button(tx(R.string.nearby_disconnect), style = "outline", size = 13) {
                PenDialog.Builder(context).setTitle(tx(R.string.nearby_disconnect)).setMessage(tx(R.string.nearby_disconnect_d))
                    .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set_disconnect)) { _, _ ->
                        activity.disconnectMac()
                    }.show()
            }
            add(box, listRow(tx(R.string.nearby_title), tx(R.string.nearby_status), disconnect).view, FILL, WRAP)
            val allowed = kr.penlens.provider.AIConnections.approved(pin)
            val action = button(tx(if (allowed) R.string.nearby_stop else R.string.nearby_allow), style = "outline", size = 13) {
                if (allowed) activity.shareMacCredentials(false)
                else PenDialog.Builder(context).setTitle(tx(R.string.nearby_ai_ask)).setMessage(tx(R.string.nearby_ai_what))
                    .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.nearby_allow)) { _, _ ->
                        activity.shareMacCredentials(true)
                    }.show()
            }
            add(box, listRow(tx(R.string.nearby_ai), tx(R.string.nearby_ai_d), action,
                tag = statusTag(tx(if (allowed) R.string.nearby_allowed else R.string.nearby_off),
                    if (allowed) Tone.OK else Tone.NEUTRAL, small = true)).view, FILL, WRAP)
        }
        pad(status, 18, 8)
        add(box, status, FILL, WRAP)
    }

    private fun tx(id: Int, vararg args: Any): String = ui.context.getString(id, *args)
    private fun txn(id: Int, count: Int, vararg args: Any): String = ui.context.resources.getQuantityString(id, count, *args)

    private fun label(words: String) = ui.text(words, 13, Palette.muted, bold = true).apply { gravity = Gravity.START }

    fun make(
        back: () -> Unit,
        hasKey: (Provider) -> Boolean, currentModel: (Provider) -> String,
        currentEffort: (Provider) -> String, efforts: (Provider, String) -> List<String>,
        saveKey: (Provider, String) -> Unit,
        loadCatalog: (Provider, Boolean, (CatalogView) -> Unit) -> Unit,
        chooseModel: (Provider, String) -> Unit, chooseEffort: (Provider, String) -> Unit,
        oauthAccount: ((String, (String) -> Unit) -> Unit)? = null,
        cloudUrl: String, cloudUser: String, hasCloudPassword: Boolean,
        saveCloud: (String, String, String) -> Unit,
        cloudAction: (String, (String) -> Unit) -> Unit,
        syncState: String?,
        updater: kr.penlens.update.NextUpdater? = null,
        keptOnOpenAi: (() -> Boolean)? = null,
        keepOnOpenAi: ((Boolean) -> Unit)? = null,
        openAiKeepLength: Pair<() -> String, (String) -> Unit>? = null,
        aiCache: Pair<() -> Boolean, (Boolean) -> Unit>? = null,
        translation: (() -> kr.penlens.assist.DeviceTranslateEngine?)? = null,
        screenMode: Pair<() -> String, (String) -> Unit>? = null,
        noteDark: Pair<() -> Boolean, (Boolean) -> Unit>? = null,
        aiMarkToolbar: Pair<() -> Boolean, (Boolean) -> Unit>? = null,
        apiAutoStart: Pair<() -> Boolean, (Boolean) -> Unit>? = null,
        speechSettings: SpeechSettings? = null,
        usage: kr.penlens.provider.ApiUsage? = null,
        oauthInfo: (() -> Pair<String, String?>)? = null,
        forgetKey: ((Provider) -> Unit)? = null,
        other: OtherApiAccess? = null,
        tasks: TaskAccess? = null,
        advanced: AdvancedAccess? = null
    ): View = with(ui) {
        val root = stack().apply { setBackgroundColor(Palette.bg); pad(this, 10, 6, 18, 10) }
        val bar = row()
        add(bar, icon(R.drawable.ic_arrow_left, tx(R.string.set_close), action = back), 48, 48)
        add(bar, text(tx(R.string.library_settings), 20, bold = true), 0, 48, 1f, left = 6)
        add(root, bar, FILL, 56, bottom = 4)

        val builtIns = listOfNotNull(Provider.OPENAI, Provider.CLAUDE, Provider.CHATGPT.takeIf { oauthAccount != null }, Provider.GEMINI)
        val added = mutableSetOf<Provider>()
        var railNote: () -> Unit = {}
        var openSection: (Int) -> Unit = {}
        fun chatState(): Pair<String, String?> = oauthInfo?.invoke() ?: ((if (hasKey(Provider.CHATGPT)) "ok" else "none") to null)

        val aiPage = stack()
        val aiList = groupBox()
        var openRow: String? = null
        val closers = HashMap<String, () -> Unit>()
        lateinit var paintAi: () -> Unit

        fun letters(p: Provider) = when (p) {
            Provider.OPENAI -> "OA"; Provider.CLAUDE -> "CL"; Provider.GEMINI -> "GM"; Provider.CHATGPT -> "CG"; else -> "API"
        }
        fun letters(kind: String) = when (kind) {
            "deepseek" -> "DS"; "openrouter" -> "OR"; "wiro" -> "WR"; "groq" -> "GQ"; "together" -> "TG"
            "mistral" -> "MS"; "xai" -> "XA"; "moonshot" -> "KM"; "local" -> "PC"; else -> "API"
        }
        fun about(p: Provider) = when (p) {
            Provider.CHATGPT -> tx(R.string.set2_chatgpt_about)
            Provider.OPENAI -> tx(R.string.set2_openai_about)
            Provider.CLAUDE -> tx(R.string.set2_claude_about)
            Provider.GEMINI -> tx(R.string.set2_gemini_about)
            else -> ""
        }
        fun abilities(m: ApiModel) = buildList {
            if (m.imageInput == true) add(tx(R.string.insert_image))
            if (m.webSearch == true) add(tx(R.string.chat_ctx_web))
            if (!m.effortLevels.isNullOrEmpty()) add(tx(R.string.set2_reasoning_control))
        }.joinToString(", ").ifEmpty { if (m.imageInput == false) tx(R.string.set2_text_only) else "" }
        fun plain(m: ApiModel) = m.copy(id = OtherApis.split(m.id)?.second ?: m.id, label = m.label.substringBefore("  ("))

        fun preview(box: LinearLayout, catalog: CatalogView) {
            box.removeAllViews()
            box.visibility = if (catalog.models.isEmpty()) View.GONE else View.VISIBLE
            if (catalog.models.isEmpty()) return
            add(box, label(txn(R.plurals.set2_loaded_models, catalog.models.size, catalog.models.size)), FILL, WRAP, bottom = 6)
            val list = groupBox(10)
            catalog.models.take(8).map(::plain).forEach { m ->
                val line = row()
                pad(line, 12, 8)
                val name = android.text.SpannableStringBuilder(m.label).apply {
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, length, 0)
                    if (m.id != m.label) {
                        val at = length
                        append("  ").append(m.id)
                        setSpan(android.text.style.ForegroundColorSpan(Palette.quiet), at, length, 0)
                        setSpan(android.text.style.RelativeSizeSpan(.86f), at, length, 0)
                        setSpan(android.text.style.TypefaceSpan("monospace"), at, length, 0)
                    }
                }
                add(line, text("", 13).apply { text = name; gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                    0, WRAP, 1f)
                add(line, text(abilities(m), 12, Palette.quiet), WRAP, WRAP, left = 10)
                add(list, line, FILL, WRAP)
            }
            if (catalog.models.size > 8) add(list, text(txn(R.plurals.set2_more_models, catalog.models.size - 8, catalog.models.size - 8), 12, Palette.quiet).apply {
                gravity = Gravity.START; pad(this, 12, 8)
            }, FILL, WRAP)
            add(box, list, FILL, WRAP)
        }

        fun connectionRow(key: String, badge: String, local: Boolean, name: String, sub: TextView, tag: TextView, detail: LinearLayout): View {
            val box = stack().apply { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = hairline() }
            val head = row().apply { minimumHeight = dp(70) }
            pad(head, 18, 14)
            add(head, provBadge(badge, local), 38, 38, right = 14)
            val words = stack()
            add(words, text(name, 15, bold = true).apply { gravity = Gravity.START }, FILL, WRAP)
            sub.gravity = Gravity.START
            add(words, sub, FILL, WRAP, top = 4)
            add(head, words, 0, WRAP, 1f)
            add(head, tag, WRAP, 24, left = 10)
            val arrow = chevron()
            add(head, arrow, 20, 20, left = 10)
            head.background = rowRipple()
            detail.setBackgroundColor(Palette.bg)
            pad(detail, 70, 14, 18, 16)
            fun show(open: Boolean, animate: Boolean) {
                detail.visibility = if (open) View.VISIBLE else View.GONE
                if (animate) arrow.animate().rotation(if (open) 180f else 0f).setDuration(Motion.ms(160)).setInterpolator(Motion.easeOut).start()
                else arrow.rotation = if (open) 180f else 0f
                head.contentDescription = tx(if (open) R.string.set2_collapse_named else R.string.set2_details_named, name)
            }
            closers[key] = { show(false, true) }
            head.setOnClickListener {
                val opening = detail.visibility != View.VISIBLE
                if (opening) { openRow?.takeIf { it != key }?.let { closers[it]?.invoke() }; openRow = key }
                else if (openRow == key) openRow = null
                show(opening, true)
            }
            show(openRow == key, false)
            add(box, head, FILL, WRAP)
            add(box, detail, FILL, WRAP)
            return box
        }

        fun builtInRow(p: Provider): View {
            val isChat = p == Provider.CHATGPT
            val sub = text("", 13, Palette.muted)
            val tag = statusTag("", Tone.OK)
            val detail = stack()
            val status = text("", 13, Palette.muted).apply { gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }.collapseWhenEmpty()
            var available = CatalogView()
            val models = stack()
            val refresh = button(tx(R.string.set_refresh_models), style = "outline", size = 13) {}
            val model = withChevron(button(tx(R.string.ui_choose_model_2), style = "outline", size = 13, description = tx(R.string.set2_choose_model_named, p.label)) {})
            val effort = withChevron(button(tx(R.string.chat_effort_title), style = "outline", size = 13, description = tx(R.string.set2_effort_named, p.label)) {})
            val choices = stack()
            fun choiceRow(words: String, b: View) = row().also { r ->
                add(r, text(words, 13, Palette.muted), 0, WRAP, 1f)
                add(r, b, WRAP, 36, left = 12)
            }
            add(choices, choiceRow(tx(R.string.set2_model_for_questions), model), FILL, WRAP)
            add(choices, choiceRow(tx(R.string.chat_effort_title), effort), FILL, WRAP, top = 8)
            val modelNote = text("", 12, Palette.warn).apply { gravity = Gravity.START }
            add(choices, modelNote, FILL, WRAP, top = 6)
            val effortNote = text("", 12, Palette.muted).collapseWhenEmpty()
            add(choices, effortNote, FILL, WRAP, top = 6)
            var chat = "none"
            var email: String? = null
            fun summary() {
                val n = available.models.size
                val count = if (n > 0) txn(R.plurals.set2_comma_models, n, n) else ""
                if (isChat) {
                    when (chat) {
                        "ok" -> { sub.text = (email ?: tx(R.string.set2_chatgpt_account)) + count; paintTag(tag, tx(R.string.set2_signed_in), Tone.OK) }
                        "expired" -> { sub.text = (email?.let { "$it, " } ?: "") + tx(R.string.set2_sign_in_expired); paintTag(tag, tx(R.string.set2_expired), Tone.WARN) }
                        else -> { sub.text = tx(R.string.set2_chatgpt_about); paintTag(tag, tx(R.string.set2_not_signed_in), Tone.NEUTRAL) }
                    }
                } else if (hasKey(p)) { sub.text = tx(R.string.set2_api_key_saved) + count; paintTag(tag, tx(R.string.set_account_connected), Tone.OK) }
                else { sub.text = tx(R.string.set2_enter_api_key); paintTag(tag, tx(R.string.set2_key_needed), Tone.WARN) }
            }
            fun update() {
                val selection = currentModel(p)
                val shownName = available.models.firstOrNull { it.id == selection }?.label ?: selection
                model.text = shownName.ifBlank { tx(R.string.ui_choose_model_2) }
                val options = efforts(p, selection)
                effort.text = effortName(context, currentEffort(p), ModelApi.metadata(p, selection)) + if (options.isEmpty()) tx(R.string.ui_fixed) else ""
                effortNote.text = effortHelp(currentEffort(p), ModelApi.metadata(p, selection)).orEmpty()
                effort.isEnabled = options.isNotEmpty(); effort.alpha = if (options.isEmpty()) .5f else 1f
                modelNote.text = when {
                    available.models.isEmpty() -> ""
                    selection.isBlank() -> tx(R.string.ui_choose_a_model_for_your_questions)
                    available.models.none { it.id == selection } -> tx(R.string.ui_the_selected_model_is_unavailable_choose_another_model)
                    else -> ""
                }
                modelNote.visibility = if (modelNote.text.isEmpty()) View.GONE else View.VISIBLE
                choices.visibility = if (isChat && chat == "none") View.GONE else View.VISIBLE
                preview(models, available)
                summary()
            }
            fun load(force: Boolean) {
                if (!hasKey(p)) { if (!isChat) status.text = tx(R.string.ui_enter_a_valid_api_key); return }
                refresh.isEnabled = false
                status.text = tx(R.string.set2_loading_models)
                loadCatalog(p, force) { loaded ->
                    available = loaded
                    status.text = loaded.message
                    refresh.isEnabled = true
                    update()
                }
            }
            refresh.setOnClickListener { load(true) }
            model.setOnClickListener {
                if (available.models.isEmpty()) { if (refresh.isEnabled) load(true) }
                else modelDialog(p, available, currentModel(p)) { selected -> chooseModel(p, selected); update() }
            }
            effort.setOnClickListener {
                effortDialog(efforts(p, currentModel(p)), currentEffort(p), ModelApi.metadata(p, currentModel(p))) { option -> chooseEffort(p, option); update() }
            }
            if (isChat) {
                val account = stack()
                var pending: android.widget.Button? = null
                fun describe() { chatState().let { (now, mail) -> chat = now; email = mail } }
                fun accountPart() {
                    account.removeAllViews()
                    (refresh.parent as? android.view.ViewGroup)?.removeView(refresh)
                    fun start(action: String, words: String, style: String) = button(words, style = style, size = 13) {}.also { b ->
                        b.setOnClickListener {
                            if (pending === b) {
                                oauthAccount?.invoke("cancel") { pending = null; describe(); status.text = it; accountPart(); update() }
                                return@setOnClickListener
                            }
                            if (pending != null) return@setOnClickListener
                            pending = b; b.text = tx(R.string.ui_cancel_sign_in)
                            status.text = tx(R.string.ui_sign_in_to_chatgpt_in_your_browser)
                            oauthAccount?.invoke(action) { message ->
                                pending = null; describe(); status.text = message; accountPart(); update()
                                if (chat == "ok") load(true)
                            }
                        }
                    }
                    val signOut = button(tx(R.string.set_disconnect), style = "danger", size = 13) {
                        PenDialog.Builder(context).setTitle(tx(R.string.ui_disconnect_chatgpt))
                            .setMessage(tx(R.string.ui_disconnect_this_device_your_notes_and_conversations_will_stay))
                            .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set_disconnect)) { _, _ ->
                                oauthAccount?.invoke("signout") { describe(); status.text = it; available = CatalogView(); accountPart(); update() }
                            }.show()
                    }
                    val box = when (chat) {
                        "ok" -> banner(null, null, null).also { b ->
                            add(b, kvRow(tx(R.string.set2_connected_account), email ?: tx(R.string.set2_checking)).first, FILL, WRAP)
                            add(b, kvRow(tx(R.string.set2_plan), tx(R.string.set2_plan_value)).first, FILL, WRAP, top = 6)
                            add(b, actionRow(listOf(start("switch", tx(R.string.set2_switch_account), "outline"), refresh), listOf(signOut)), FILL, WRAP, top = 10)
                        }
                        "expired" -> banner(Tone.WARN, tx(R.string.set2_sign_in_expired_title), tx(R.string.set2_sign_in_expired_d)).also { b ->
                            add(b, actionRow(listOf(start("relogin", tx(R.string.set2_sign_in_again), "primary"), start("switch", tx(R.string.set2_use_other_account), "outline")),
                                listOf(signOut)), FILL, WRAP, top = 10)
                        }
                        else -> banner(null, tx(R.string.set2_chatgpt_browser_title),
                            tx(R.string.set2_chatgpt_browser_d)).also { b ->
                            add(b, actionRow(listOf(start("signin", tx(R.string.set_chatgpt_sign), "primary"))), FILL, WRAP, top = 10)
                        }
                    }
                    add(account, box, FILL, WRAP)
                }
                describe()
                accountPart()
                add(detail, account, FILL, WRAP)
                add(detail, choices, FILL, WRAP, top = 12)
            } else {
                val key = input(tx(R.string.set2_key_named, p.label), inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
                if (hasKey(p)) key.hint = tx(R.string.set2_new_key_hint)
                val (keyLine, keyValue) = kvRow(tx(R.string.set2_api_key), "")
                fun keyShown() { keyValue.text = if (hasKey(p)) tx(R.string.set2_saved_encrypted) else tx(R.string.set2_not_saved) }
                keyShown()
                add(detail, keyLine, FILL, WRAP)
                add(detail, choices, FILL, WRAP, top = 12)
                val keyRow = row()
                add(keyRow, key, 0, 40, 1f)
                lateinit var save: android.widget.Button
                save = button(if (hasKey(p)) tx(R.string.set2_change_key) else tx(R.string.set_key_save), style = "outline", size = 13) {
                    try {
                        saveKey(p, key.text.toString())
                        key.text.clear()
                        save.text = tx(R.string.set2_change_key)
                        keyShown()
                        available = CatalogView()
                        update()
                        load(true)
                    } catch (e: IllegalArgumentException) { status.text = e.shown(ui.context) ?: tx(R.string.ui_check_your_entry) }
                    catch (_: Exception) { status.text = tx(R.string.ui_could_not_encrypt_and_save_the_key) }
                }
                add(keyRow, save, WRAP, 40, left = 8)
                add(detail, keyRow, FILL, WRAP, top = 12)
                val trailing = listOfNotNull(forgetKey?.let { forget ->
                    button(tx(R.string.set_disconnect), style = "danger", size = 13) {
                        PenDialog.Builder(context).setTitle(tx(R.string.set2_disconnect_named, p.label))
                            .setMessage(tx(R.string.set2_disconnect_key_d))
                            .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set_disconnect)) { _, _ ->
                                forget(p); added -= p
                                if (openRow == p.name) openRow = null
                                toast(tx(R.string.set2_key_removed_named, p.label))
                                paintAi()
                            }.show()
                    }
                })
                add(detail, actionRow(listOf(refresh), trailing), FILL, WRAP, top = 12)
            }
            add(detail, status, FILL, WRAP, top = 10)
            add(detail, models, FILL, WRAP, top = 12)
            update()
            if (hasKey(p)) detail.post { if (detail.isAttachedToWindow) load(false) }
            return connectionRow(p.name, letters(p), false, p.label, sub, tag, detail)
        }

        fun otherRow(saved: OtherApi): View {
            val access = other ?: return View(context)
            val api = saved
            val sub = text("", 13, Palette.muted)
            val tag = statusTag(if (api.local) tx(R.string.set2_my_network) else tx(R.string.set_account_connected), Tone.OK)
            val detail = stack()
            val status = text("", 13, Palette.muted).apply { gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }.collapseWhenEmpty()
            var catalog = CatalogView()
            val models = stack()
            add(detail, kvRow(tx(R.string.set2_address), api.baseUrl, mono = true).first, FILL, WRAP)
            add(detail, kvRow(if (api.local) tx(R.string.set2_auth) else tx(R.string.set2_api_key), if (access.hasKey(api.id)) tx(R.string.set2_saved_encrypted)
                else if (api.local) tx(R.string.set2_not_used) else tx(R.string.set2_not_saved)).first, FILL, WRAP, top = 6)
            val ask = withChevron(button(tx(R.string.set2_ask_with_connection), style = "outline", size = 13, description = tx(R.string.set2_choose_model_named, api.name)) {})
            fun showModel() {
                val current = currentModel(Provider.COMPATIBLE)
                val mine = OtherApis.split(current)?.first == api.id
                val name = catalog.models.firstOrNull { it.id == current }?.let { plain(it).label } ?: current.substringAfter('/')
                ask.text = if (mine) name else tx(R.string.set2_choose_connection_model)
            }
            fun summary() { sub.text = api.baseUrl + if (catalog.models.isNotEmpty()) txn(R.plurals.set2_comma_models, catalog.models.size, catalog.models.size) else "" }
            fun loadModels() {
                status.text = tx(R.string.set2_loading_models)
                access.models(api) { loaded -> catalog = loaded; status.text = loaded.message; showModel(); preview(models, loaded); summary() }
            }
            ask.setOnClickListener {
                if (catalog.models.isEmpty()) loadModels()
                else modelDialog(Provider.COMPATIBLE, catalog.copy(models = catalog.models.map { it.copy(label = it.label.substringBefore("  (")) }),
                    currentModel(Provider.COMPATIBLE), api.name) { chosen -> chooseModel(Provider.COMPATIBLE, chosen); showModel() }
            }
            add(detail, row().also { r ->
                add(r, text(tx(R.string.set2_model_for_questions), 13, Palette.muted), 0, WRAP, 1f)
                add(r, ask, WRAP, 36, left = 12)
            }, FILL, WRAP, top = 12)
            val form = stack().apply { visibility = View.GONE }
            val name = input(tx(R.string.set2_connection_name), api.name)
            val url = input(tx(R.string.set2_address_hint), api.baseUrl, InputType.TYPE_TEXT_VARIATION_URI)
            val key = input(if (access.hasKey(api.id)) tx(R.string.set2_key_saved_hint) else tx(R.string.set2_key_optional_hint),
                inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
            add(form, label(tx(R.string.set2_display_name)), FILL, WRAP)
            add(form, name, FILL, 42, top = 6)
            add(form, label(tx(R.string.set2_base_url)), FILL, WRAP, top = 10)
            add(form, url, FILL, 42, top = 6)
            add(form, label(if (api.local) tx(R.string.set2_auth_token_optional) else tx(R.string.set2_api_key)), FILL, WRAP, top = 10)
            add(form, key, FILL, 42, top = 6)
            add(form, actionRow(listOf(button(tx(R.string.c_save), style = "primary", size = 13) {
                try {
                    access.save(api.copy(name = name.text.toString(), baseUrl = url.text.toString()), key.text.toString().trim())
                    key.text.clear()
                    toast(tx(R.string.set2_connection_updated, name.text.toString().trim()))
                    paintAi()
                } catch (e: IllegalArgumentException) { status.text = e.shown(ui.context) ?: tx(R.string.ui_check_your_entry) }
                catch (_: Exception) { status.text = tx(R.string.set2_could_not_save_connection) }
            })), FILL, WRAP, top = 10)
            add(detail, actionRow(listOf(
                button(tx(R.string.set_refresh_models), style = "outline", size = 13) { loadModels() },
                button(tx(R.string.set2_edit), style = "outline", size = 13) { form.visibility = if (form.visibility == View.VISIBLE) View.GONE else View.VISIBLE },
            ), listOf(button(tx(R.string.set2_remove_connection), style = "danger", size = 13) {
                PenDialog.Builder(context).setTitle(tx(R.string.set2_remove_connection_named, api.name))
                    .setMessage(tx(R.string.set2_remove_connection_d))
                    .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.ui_delete)) { _, _ ->
                        access.remove(api.id)
                        if (openRow == "other:${api.id}") openRow = null
                        toast(tx(R.string.set2_connection_removed_named, api.name))
                        paintAi()
                    }.show()
            })), FILL, WRAP, top = 12)
            add(detail, form, FILL, WRAP, top = 12)
            add(detail, status, FILL, WRAP, top = 10)
            add(detail, models, FILL, WRAP, top = 12)
            showModel(); summary(); preview(models, catalog)
            detail.post { if (detail.isAttachedToWindow) loadModels() }
            return connectionRow("other:${api.id}", letters(api.kind), api.local, api.name, sub, tag, detail)
        }

        fun keyDialog(p: Provider) {
            val body = stack()
            add(body, label(tx(R.string.set2_api_key)), FILL, WRAP)
            val key = input(tx(R.string.set2_key_named, p.label), inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
            add(body, key, FILL, 44, top = 6)
            val note = text(about(p), 13, Palette.muted).apply { gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }
            add(body, note, FILL, WRAP, top = 10)
            val result = stack().apply { visibility = View.GONE }
            add(body, result, FILL, WRAP, top = 12)
            var saved = false
            var done = false
            val dialog = PenDialog.Builder(context).setTitle(tx(R.string.set2_add_named, p.label)).setView(body)
                .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set2_save_and_load), null).setWidth(520)
                .setOnDismissListener { if (saved) { openRow = p.name; paintAi() } }.create()
            val go = dialog.getButton(PenDialog.BUTTON_POSITIVE)
            go.setOnClickListener {
                if (done) { dialog.dismiss(); return@setOnClickListener }
                try { saveKey(p, key.text.toString()) }
                catch (e: IllegalArgumentException) { note.text = e.shown(ui.context) ?: tx(R.string.ui_check_your_entry); note.setTextColor(Palette.danger); return@setOnClickListener }
                catch (_: Exception) { note.text = tx(R.string.ui_could_not_encrypt_and_save_the_key); note.setTextColor(Palette.danger); return@setOnClickListener }
                saved = true; added += p
                key.text.clear(); key.isEnabled = false
                note.setTextColor(Palette.muted); note.text = tx(R.string.set2_key_saved_loading)
                go.isEnabled = false
                loadCatalog(p, true) { loaded ->
                    go.isEnabled = true; done = true; go.text = tx(R.string.c_done)
                    if (loaded.models.isNotEmpty()) {
                        note.setTextColor(Palette.ok); note.text = txn(R.plurals.set2_connected_loaded, loaded.models.size, loaded.models.size)
                        preview(result, loaded)
                    } else note.text = loaded.message.ifBlank { tx(R.string.set2_key_saved_no_models) }
                }
            }
            dialog.show()
        }

        fun otherDialog(kind: OtherApis.Kind) {
            val access = other ?: return
            val body = stack()
            val name = input(tx(R.string.set2_connection_name), ProviderLabels.kindName(context, kind))
            val url = input(tx(R.string.set2_address_hint), kind.baseUrl, InputType.TYPE_TEXT_VARIATION_URI)
            val key = input(if (kind.needsKey) tx(R.string.set2_paste_key_named, ProviderLabels.kindName(context, kind)) else tx(R.string.set2_can_leave_blank),
                inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
            add(body, label(tx(R.string.set2_display_name)), FILL, WRAP)
            add(body, name, FILL, 44, top = 6)
            add(body, label(tx(R.string.set2_base_url)), FILL, WRAP, top = 12)
            add(body, url.apply { typeface = android.graphics.Typeface.MONOSPACE; textSize = 14f }, FILL, 44, top = 6)
            add(body, label(if (kind.needsKey) tx(R.string.set2_api_key) else tx(R.string.set2_auth_token_optional)), FILL, WRAP, top = 12)
            add(body, key, FILL, 44, top = 6)
            val note = text(ProviderLabels.kindAbout(context, kind), 13, Palette.muted).apply { gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }
            add(body, note, FILL, WRAP, top = 10)
            val result = stack().apply { visibility = View.GONE }
            add(body, result, FILL, WRAP, top = 12)
            var saved: OtherApi? = null
            var done = false
            val dialog = PenDialog.Builder(context).setTitle(tx(R.string.set2_add_named, ProviderLabels.kindName(context, kind))).setView(body)
                .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set2_save_and_load), null).setWidth(520)
                .setOnDismissListener { saved?.let { openRow = "other:${it.id}"; paintAi() } }.create()
            val go = dialog.getButton(PenDialog.BUTTON_POSITIVE)
            go.setOnClickListener {
                if (done) { dialog.dismiss(); return@setOnClickListener }
                val next = (saved ?: OtherApi(OtherApis.newId(), ProviderLabels.kindName(context, kind), kind.baseUrl, kind.id))
                    .copy(name = name.text.toString(), baseUrl = url.text.toString())
                val typed = key.text.toString().trim()
                try {
                    if (saved == null && typed.isEmpty() && kind.needsKey && !OtherApis.isLocal(next.baseUrl))
                        throw CodedIllegalArgumentException(ErrorCode.SYS_001, tx(R.string.set2_enter_api_key))
                    access.save(next, typed)
                } catch (e: IllegalArgumentException) { note.text = e.shown(ui.context) ?: tx(R.string.ui_check_your_entry); note.setTextColor(Palette.danger); return@setOnClickListener }
                catch (_: Exception) { note.text = tx(R.string.set2_could_not_save_connection); note.setTextColor(Palette.danger); return@setOnClickListener }
                val api = access.list().firstOrNull { it.id == next.id } ?: next
                saved = api
                key.text.clear()
                note.setTextColor(Palette.muted); note.text = tx(R.string.set2_saved_loading)
                go.isEnabled = false
                access.models(api) { loaded ->
                    go.isEnabled = true
                    if (loaded.models.isNotEmpty()) {
                        done = true; go.text = tx(R.string.c_done)
                        note.setTextColor(Palette.ok); note.text = txn(R.plurals.set2_connected_loaded, loaded.models.size, loaded.models.size)
                        preview(result, loaded)
                    } else {
                        go.text = tx(R.string.set2_check_again)
                        note.setTextColor(Palette.danger); note.text = loaded.message.ifBlank { tx(R.string.set2_models_failed_check) }
                    }
                }
            }
            dialog.show()
        }

        fun addDialog() {
            class Pick(val letters: String, val local: Boolean, val name: String, val about: String, val taken: Boolean, val go: () -> Unit)
            val kinds = if (other != null) OtherApis.kinds else emptyList()
            val usedKinds = other?.list()?.map { it.kind }?.toSet().orEmpty()
            fun builtIn(p: Provider) = Pick(letters(p), false, if (p == Provider.CHATGPT) tx(R.string.set2_chatgpt_account) else p.label, about(p),
                hasKey(p) || p in added) {
                if (p == Provider.CHATGPT) { added += p; openRow = p.name; paintAi() } else keyDialog(p)
            }
            fun kind(k: OtherApis.Kind) = Pick(letters(k.id), k.id == "local", ProviderLabels.kindName(context, k), ProviderLabels.kindAbout(context, k),
                k.id != "local" && k.id != "custom" && k.id in usedKinds) { otherDialog(k) }
            val groups = listOf(
                tx(R.string.set2_group_account) to builtIns.filter { it == Provider.CHATGPT }.map(::builtIn),
                tx(R.string.set2_group_official) to builtIns.filter { it != Provider.CHATGPT }.map(::builtIn),
                tx(R.string.set2_group_third_party) to kinds.filter { it.id != "local" && it.id != "custom" }.map(::kind),
                tx(R.string.set2_group_local) to kinds.filter { it.id == "local" || it.id == "custom" }.map(::kind),
            )
            val body = stack()
            add(body, text(tx(R.string.set2_add_intro), 13, Palette.muted)
                .apply { gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f) }, FILL, WRAP)
            lateinit var dialog: PenDialog
            groups.filter { it.second.isNotEmpty() }.forEach { (title, picks) ->
                add(body, label(title), FILL, WRAP, top = 16, bottom = 6, left = 2)
                val list = groupBox(12)
                picks.forEach { pick ->
                    val line = row().apply { minimumHeight = dp(58) }
                    pad(line, 14, 10)
                    add(line, provBadge(pick.letters, pick.local, 12), 32, 32, right = 12)
                    val words = stack()
                    add(words, text(pick.name, 14, bold = true).apply { gravity = Gravity.START }, FILL, WRAP)
                    add(words, text(pick.about, 12, Palette.muted).apply { gravity = Gravity.START; setLineSpacing(dp(2).toFloat(), 1f) },
                        FILL, WRAP, top = 3)
                    add(line, words, 0, WRAP, 1f)
                    if (pick.taken) add(line, text(tx(R.string.set2_added), 12, Palette.quiet), WRAP, WRAP, left = 10)
                    else add(line, iconMark(R.drawable.ic_chevron_right, Palette.quiet).apply { pad(this, 0, 0) }, 18, 18, left = 10)
                    line.contentDescription = pick.name + if (pick.taken) tx(R.string.set2_comma_added) else ""
                    if (pick.taken) line.alpha = .48f
                    else { line.background = rowRipple(); line.setOnClickListener { dialog.dismiss(); pick.go() } }
                    add(list, line, FILL, WRAP)
                }
                add(body, list, FILL, WRAP)
            }
            pad(body, 24, 0, 24, 4)
            dialog = PenDialog.Builder(context).setTitle(tx(R.string.set2_add_ai_connection)).setView(body).setNegativeButton(tx(R.string.c_close), null).setWidth(560).create()
            dialog.show()
        }

        fun emptyAi(): View = stack().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            pad(this, 24, 34)
            add(this, text(tx(R.string.set2_no_ai_yet), 15, bold = true).apply { gravity = Gravity.CENTER }, FILL, WRAP)
            add(this, text(tx(R.string.set2_no_ai_yet_d), 13, Palette.muted).apply { gravity = Gravity.CENTER; setLineSpacing(dp(3).toFloat(), 1f) },
                FILL, WRAP, top = 6)
            add(this, button(tx(R.string.set2_add_first_ai), style = "primary", size = 14) { addDialog() }, WRAP, 42, top = 14)
        }

        paintAi = {
            aiList.removeAllViews(); closers.clear()
            builtIns.filter { hasKey(it) || it in added }.forEach { add(aiList, builtInRow(it), FILL, WRAP) }
            other?.list()?.forEach { add(aiList, otherRow(it), FILL, WRAP) }
            if (aiList.childCount == 0) add(aiList, emptyAi(), FILL, WRAP)
            railNote()
        }
        add(aiPage, secHead(tx(R.string.set2_my_ai_connections), tx(R.string.set2_my_ai_connections_d),
            button(tx(R.string.set2_add_connection), R.drawable.ic_plus, "primary", 13, description = tx(R.string.set2_add_ai_connection)) { addDialog() }), FILL, WRAP)
        add(aiPage, aiList, FILL, WRAP, top = 14)
        add(aiPage, footnote(tx(R.string.set2_ai_footnote)), FILL, WRAP, top = 14)
        paintAi()

        val taskPage = stack()
        if (tasks != null) {
            fun connectedNow() = builtIns.filter(hasKey) + listOfNotNull(Provider.COMPATIBLE.takeIf { other?.list()?.isNotEmpty() == true })
            fun name(p: Provider) = NoteChatPanel.shortName(p)
            val translatePrefs = context.getSharedPreferences("penlens-translate", android.content.Context.MODE_PRIVATE)
            fun translateEngine() = translatePrefs.getString("provider", null) ?: EditorScreen.GOOGLE_WEB
            fun describe(task: JobTask): String {
                if (task == JobTask.TRANSLATE) when (translateEngine()) {
                    EditorScreen.GOOGLE_WEB -> return tx(R.string.translate_google_web)
                    EditorScreen.DEVICE_TRANSLATE -> return tx(R.string.set2_this_device_free)
                }
                val choice = tasks.get(task)
                val p = choice?.provider ?: return when {
                    task == JobTask.TUTOR_POINT -> tx(R.string.set2_tutor_point_off)
                    choice != null || task == JobTask.OCR -> tx(R.string.set2_this_device_free)
                    task == JobTask.TRANSLATE -> tx(R.string.set2_choose_when_translating)
                    else -> tx(R.string.set2_same_as_chat)
                }
                return name(p) + ": " + (choice.model.substringAfter('/').ifBlank { tx(R.string.set2_chat_model) })
            }
            fun pickAi(task: JobTask, after: () -> Unit) {
                val options = mutableListOf<Pair<String, () -> Unit>>()
                when (task) {
                    JobTask.SUMMARY, JobTask.SUGGEST, JobTask.NAME, JobTask.TUTOR -> options += tx(R.string.set2_same_as_chat) to { tasks.set(task, null); after() }
                    JobTask.TRANSLATE -> {
                        options += tx(R.string.translate_google_web) to {
                            tasks.set(task, null)
                            translatePrefs.edit().putString("provider", EditorScreen.GOOGLE_WEB).apply()
                            after()
                        }
                        options += tx(R.string.set2_on_device_free_mlkit) to { tasks.set(task, JobChoice(null)); after() }
                    }
                    JobTask.TUTOR_POINT -> options += tx(R.string.set2_tutor_point_off) to { tasks.set(task, null); after() }
                    JobTask.OCR -> Unit
                }
                connectedNow().forEach { p ->
                    val chat = currentModel(p).let { if (p == Provider.COMPATIBLE) it.substringAfter('/') else it }
                    options += tx(R.string.set2_chat_model_of, name(p), chat.ifBlank { tx(R.string.set2_none_chosen) }) to { tasks.set(task, JobChoice(p)); after() }
                    options += tx(R.string.set2_choose_model_of, if (p == Provider.COMPATIBLE) tx(R.string.set2_other_api) else name(p)) to {
                        loadCatalog(p, false) { listed ->
                            val catalog = if (task != JobTask.OCR && task != JobTask.TUTOR_POINT) listed else listed.copy(models = listed.models.filter { it.imageInput != false })
                            if (catalog.models.isEmpty()) { toast(catalog.message.ifBlank { tx(R.string.ui_could_not_load_models) }); return@loadCatalog }
                            val picked = tasks.get(task)?.takeIf { it.provider == p }?.model.orEmpty()
                            modelDialog(p, catalog, picked, tx(R.string.set2_for_task_named, ProviderLabels.task(context, task), name(p))) { id -> tasks.set(task, JobChoice(p, id)); after() }
                        }
                    }
                }
                if (options.isEmpty()) { toast(tx(R.string.set2_connect_first)); return }
                PenDialog.Builder(context).setTitle(tx(R.string.set2_ai_for_task, ProviderLabels.task(context, task)))
                    .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
                    .setNegativeButton(tx(R.string.c_close), null).show()
            }
            fun jobAbout(task: JobTask): String = when (task) {
                JobTask.TRANSLATE -> when (translateEngine()) {
                    EditorScreen.GOOGLE_WEB -> tx(R.string.set2_translate_d_google)
                    EditorScreen.DEVICE_TRANSLATE -> tx(R.string.set2_translate_d_device)
                    else -> tx(R.string.set2_translate_d_ai)
                }
                JobTask.SUMMARY -> tx(R.string.set2_summary_d)
                JobTask.OCR, JobTask.SUGGEST, JobTask.NAME, JobTask.TUTOR, JobTask.TUTOR_POINT -> ""
            }
            add(taskPage, secHead(tx(R.string.set2_task_models_title), tx(R.string.set2_task_models_d),
                button(tx(R.string.set2_manage_ai), style = "outline", size = 13) { openSection(0) }), FILL, WRAP)
            val jobs = groupBox()
            listOf(JobTask.TRANSLATE, JobTask.SUMMARY).forEach { task ->
                val pick = withChevron(button(describe(task), style = "outline", size = 13, description = tx(R.string.set2_ai_for_task, ProviderLabels.task(context, task))) {}).apply {
                    maxWidth = dp(320); ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val r = listRow(ProviderLabels.task(context, task), jobAbout(task), pick, rightHeight = 36)
                pick.setOnClickListener { pickAi(task) { pick.text = describe(task); r.desc.text = jobAbout(task) } }
                add(jobs, r.view, FILL, WRAP)
            }
            add(taskPage, jobs, FILL, WRAP, top = 14)

            fun switchedJob(task: JobTask, texts: IntArray, isOn: () -> Boolean, setOn: (Boolean) -> Unit,
                            followWords: Int = R.string.set2_effort_same,
                            more: ((LinearLayout, () -> Unit) -> Unit)? = null) {
                add(taskPage, secHead(tx(texts[0]), tx(texts[1])), FILL, WRAP, top = 26)
                val box = groupBox()
                fun paint() {
                    box.removeAllViews()
                    val on = isOn()
                    val (row, _) = switchListRow(tx(texts[2]), tx(if (on) texts[3] else texts[4]), on) { now ->
                        setOn(now); box.post { paint() }
                    }
                    add(box, row.view, FILL, WRAP)
                    if (!on) return
                    val pick = withChevron(button(describe(task), style = "outline", size = 13,
                        description = tx(R.string.set2_ai_for_task, ProviderLabels.task(context, task))) {
                        pickAi(task) { paint() }
                    }).apply { maxWidth = dp(320); ellipsize = android.text.TextUtils.TruncateAt.END }
                    add(box, listRow(tx(texts[5]), tx(texts[6]), pick, rightHeight = 36).view, FILL, WRAP)
                    val choice = tasks.get(task)
                    val p = choice?.provider
                    val model = choice?.model.orEmpty().ifBlank { p?.let(currentModel).orEmpty() }
                    val levels = if (p == null || model.isBlank()) emptyList() else efforts(p, model).filter { it != "auto" }
                    val level = choice?.effort?.takeIf { it in levels } ?: "auto"
                    val info = p?.let { ModelApi.metadata(it, model) }
                    val effortWords = when {
                        p == null -> tx(followWords)
                        levels.isEmpty() -> effortName(context, level, info) + tx(R.string.ui_fixed)
                        else -> effortName(context, level, info)
                    }
                    val effortButton = withChevron(button(effortWords,
                        style = "outline", size = 13, description = tx(texts[7])) {
                        if (p != null && choice != null) effortDialog(levels, level, info) { option ->
                            tasks.set(task, choice.copy(effort = if (option == "auto") "" else option)); paint()
                        }
                    }).apply { isEnabled = levels.isNotEmpty(); alpha = if (levels.isEmpty()) .5f else 1f }
                    add(box, listRow(tx(texts[7]), tx(if (p == null) texts[8] else texts[9]), effortButton, rightHeight = 36).view, FILL, WRAP)
                    more?.invoke(box) { paint() }
                }
                paint()
                add(taskPage, box, FILL, WRAP, top = 14)
            }

            switchedJob(JobTask.SUGGEST, intArrayOf(R.string.task_suggest, R.string.set2_suggest_head_d, R.string.set2_suggest_switch,
                R.string.set2_suggest_d_on, R.string.set2_suggest_d_off, R.string.set2_suggest_model, R.string.set2_suggest_model_d,
                R.string.set2_suggest_effort, R.string.set2_suggest_effort_chat, R.string.set2_suggest_effort_d),
                tasks::suggestOn, tasks::setSuggestOn)
            switchedJob(JobTask.NAME, intArrayOf(R.string.task_name, R.string.set2_name_head_d, R.string.set2_name_switch,
                R.string.set2_name_d_on, R.string.set2_name_d_off, R.string.set2_name_model, R.string.set2_name_model_d,
                R.string.set2_suggest_effort, R.string.set2_name_effort_chat, R.string.set2_suggest_effort_d),
                tasks::nameOn, tasks::setNameOn, followWords = R.string.set2_effort_lowest)
            switchedJob(JobTask.TUTOR, intArrayOf(R.string.task_tutor, R.string.set2_tutor_head_d, R.string.set2_tutor_switch,
                R.string.set2_tutor_d_on, R.string.set2_tutor_d_off, R.string.set2_tutor_model, R.string.set2_tutor_model_d,
                R.string.set2_suggest_effort, R.string.set2_suggest_effort_chat, R.string.set2_tutor_effort_d),
                tasks::tutorOn, tasks::setTutorOn) { box, repaint ->
                val icon = switchListRow(tx(R.string.tutor_show_icon), tx(R.string.tutor_icon_hint), TutorChoices.showIcon(context)) {
                    TutorChoices.setShowIcon(context, it)
                }
                add(box, icon.first.view, FILL, WRAP)
                val point = withChevron(button(describe(JobTask.TUTOR_POINT), style = "outline", size = 13,
                    description = tx(R.string.set2_ai_for_task, ProviderLabels.task(context, JobTask.TUTOR_POINT))) {
                    pickAi(JobTask.TUTOR_POINT) { repaint() }
                }).apply { maxWidth = dp(320); ellipsize = android.text.TextUtils.TruncateAt.END }
                add(box, listRow(tx(R.string.task_tutor_point), tx(R.string.set2_tutor_point_d), point, rightHeight = 36).view, FILL, WRAP)
                val picture = withChevron(button(TutorChoices.pictureName(context, TutorChoices.picture(context)), style = "outline", size = 13,
                    description = tx(R.string.tutor_picture_title)) {
                    TutorChoices.askPicture(context) { repaint() }
                })
                add(box, listRow(tx(R.string.tutor_picture_title), tx(R.string.set2_tutor_picture_d), picture, rightHeight = 36).view, FILL, WRAP)
                val look = withChevron(button(TutorChoices.pointerName(context, PointerStyle.load(context)), style = "outline", size = 13,
                    description = tx(R.string.tutor_pointer_title)) {
                    TutorChoices.pointerSheet(context) { repaint() }
                })
                add(box, listRow(tx(R.string.tutor_pointer_title), tx(R.string.set2_tutor_pointer_d), look, rightHeight = 36).view, FILL, WRAP)
            }

            add(taskPage, secHead(tx(R.string.set_ocr_lang), tx(R.string.set2_ocr_d)), FILL, WRAP, top = 26)
            val ocr = groupBox()
            fun paintOcr() {
                ocr.removeAllViews()
                val choice = tasks.get(JobTask.OCR)
                val locals = other?.list()?.filter { it.local }.orEmpty()
                val onLocal = choice != null && choice.provider == Provider.COMPATIBLE && OtherApis.split(choice.model)?.first in locals.map { it.id }
                val onDevice = choice?.provider == null
                val onAi = !onDevice && !onLocal
                add(ocr, radioRow(tx(R.string.set2_device_ocr), tx(R.string.set2_device_ocr_d), onDevice,
                    statusTag(tx(R.string.set2_free_offline), Tone.NEUTRAL, small = true)) {
                    tasks.set(JobTask.OCR, JobChoice(null)); paintOcr()
                }.view, FILL, WRAP)
                val ai = radioRow(tx(R.string.set2_ai_vision), tx(R.string.set2_ai_vision_d), onAi,
                    statusTag(txn(R.plurals.set2_n_connections, connectedNow().size, connectedNow().size), Tone.NEUTRAL, small = true)) { pickAi(JobTask.OCR) { paintOcr() } }
                if (onAi) add(ai.main, withChevron(button(describe(JobTask.OCR), style = "outline", size = 13, description = tx(R.string.set2_ai_for_ocr)) {
                    pickAi(JobTask.OCR) { paintOcr() }
                }), WRAP, 36, top = 10)
                add(ocr, ai.view, FILL, WRAP)
                fun pickLocal() {
                    val access = other
                    if (access == null || locals.isEmpty()) { toast(tx(R.string.set2_add_local_first)); return }
                    fun from(api: OtherApi) = access.models(api) { listed ->
                        val catalog = listed.copy(models = listed.models.filter { it.imageInput != false }.map { it.copy(label = it.label.substringBefore("  (")) })
                        if (catalog.models.isEmpty()) { toast(listed.message.ifBlank { tx(R.string.ui_could_not_load_models) }); return@models }
                        val picked = choice?.takeIf { it.provider == Provider.COMPATIBLE }?.model.orEmpty()
                        modelDialog(Provider.COMPATIBLE, catalog, picked, tx(R.string.set2_for_ocr_named, api.name)) { id ->
                            tasks.set(JobTask.OCR, JobChoice(Provider.COMPATIBLE, id)); paintOcr()
                        }
                    }
                    if (locals.size == 1) from(locals[0])
                    else PenDialog.Builder(context).setTitle(tx(R.string.set2_which_server))
                        .setItems(locals.map { it.name }.toTypedArray()) { _, i -> from(locals[i]) }
                        .setNegativeButton(tx(R.string.c_close), null).show()
                }
                val local = radioRow(tx(R.string.set2_local_ocr), tx(R.string.set2_local_ocr_d), onLocal,
                    statusTag(locals.firstOrNull()?.name ?: tx(R.string.set2_server_needed), if (locals.isEmpty()) Tone.WARN else Tone.OK, small = true)) { pickLocal() }
                if (onLocal) add(local.main, withChevron(button(choice?.model?.substringAfter('/').orEmpty(), style = "outline", size = 13,
                    description = tx(R.string.set2_local_model_for_ocr)) { pickLocal() }), WRAP, 36, top = 10)
                add(ocr, local.view, FILL, WRAP)
            }
            paintOcr()
            add(taskPage, ocr, FILL, WRAP, top = 14)
        }
        apiAutoStart?.let { (on, set) ->
            add(taskPage, secHead(tx(R.string.set2_transcription), tx(R.string.set2_transcription_d)), FILL, WRAP, top = if (taskPage.childCount > 0) 26 else 0)
            val rec = groupBox()
            if (speechSettings != null) {
                val pick = withChevron(button(speechSettings.title(), style = "outline", size = 13, description = tx(R.string.speech_pick)) {})
                val live = withChevron(button(speechSettings.liveTitle(), style = "outline", size = 13, description = tx(R.string.speech_live_pick)) {})
                pick.setOnClickListener {
                    speechSettings.choose { pick.text = speechSettings.title(); live.text = speechSettings.liveTitle() }
                }
                live.setOnClickListener { speechSettings.chooseLive(live) { live.text = speechSettings.liveTitle() } }
                add(rec, listRow(tx(R.string.speech_choose), tx(R.string.speech_choose_d), pick).view, FILL, WRAP)
                add(rec, listRow(tx(R.string.speech_live_service), tx(R.string.speech_live_d), live).view, FILL, WRAP)
            }
            add(rec, switchListRow(tx(R.string.set2_api_autostart), tx(R.string.speech_auto_detail), on()) { set(it) }.first.view, FILL, WRAP)
            add(taskPage, rec, FILL, WRAP, top = 14)
        }

        val costPage = stack()
        usage?.let { u ->
            fun money(amount: Double) = tx(R.string.set2_about_amount, kr.penlens.provider.ApiPrices.dollars(amount))
            fun count(n: Long) = String.format(Locale.KOREA, "%,d", n)
            lateinit var paintCost: () -> Unit
            paintCost = {
                costPage.removeAllViews()
                val now = java.time.YearMonth.now()
                add(costPage, secHead(tx(R.string.set2_cost), tx(R.string.set2_cost_d),
                    button(tx(R.string.set2_clear_month), style = "outline", size = 13) {
                        PenDialog.Builder(context).setTitle(tx(R.string.set2_clear_month))
                            .setMessage(tx(R.string.set2_clear_month_d))
                            .setNegativeButton(tx(R.string.c_cancel), null).setPositiveButton(tx(R.string.set2_clear)) { _, _ -> u.clearMonth(); paintCost() }.show()
                    }), FILL, WRAP)
                val months = groupBox()
                listOf(now to tx(R.string.generic_date_month), now.minusMonths(1) to tx(R.string.set2_last_month)).forEachIndexed { i, (month, title) ->
                    val m = u.month(month)
                    val (dollars, unpriced) = m.cost()
                    val parts = buildList {
                        if (m.tokens.isNotEmpty()) add(tx(R.string.set2_ai_tokens, count(m.tokenCount)))
                        if (m.audioSeconds.isNotEmpty()) add(tx(R.string.set2_transcription_minutes, "%.0f".format(m.audioMinutes)))
                    }
                    val value = text(if (parts.isEmpty()) "$0" else money(dollars), 17, if (i == 0) Palette.ink else Palette.muted, bold = true)
                        .apply { fontFeatureSettings = "tnum" }
                    add(months, listRow(tx(R.string.set2_month_title, title, month.year, month.monthValue),
                        (if (parts.isEmpty()) tx(R.string.set2_nothing_used) else parts.joinToString(", ")) +
                            (if (unpriced.isEmpty()) "" else "\n" + tx(R.string.set2_unpriced, unpriced.joinToString(", "))), value).view, FILL, WRAP)
                }
                add(costPage, months, FILL, WRAP, top = 14)
                val m = u.month(now)
                class Line(val name: String, val detail: String, val cost: Double?)
                val lines = (m.tokens.map { (model, t) ->
                    val cached = if (t[0] > 0 && t[1] > 0) tx(R.string.set2_cache_hit, t[1] * 100 / t[0]) else ""
                    Line(OtherApis.split(model)?.second ?: model, tx(R.string.set2_tokens, count(t[0] + t[2])) + cached,
                        kr.penlens.provider.ApiPrices.chat(model, t[0], t[1], t[2]))
                } + m.audioSeconds.map { (model, seconds) ->
                    Line(tx(R.string.set2_model_transcription, model), tx(R.string.set2_audio_minutes, "%.0f".format(seconds / 60)), kr.penlens.provider.ApiPrices.audio(model, seconds))
                }).sortedByDescending { it.cost ?: -1.0 }
                if (lines.isNotEmpty()) {
                    add(costPage, secHead(tx(R.string.set2_month_by_model)), FILL, WRAP, top = 26)
                    val total = lines.sumOf { it.cost ?: 0.0 }
                    val box = groupBox()
                    lines.forEach { line ->
                        val right = row()
                        if (line.cost != null && total > 0) {
                            val track = android.widget.FrameLayout(context).apply { background = shape(Palette.neutral, 3); clipToOutline = true }
                            track.addView(View(context).apply { background = shape(Palette.accent, 3) },
                                android.widget.FrameLayout.LayoutParams(maxOf(dp(3), (dp(110) * line.cost / total).toInt()), FILL))
                            add(right, track, 110, 6)
                        }
                        add(right, text(line.cost?.let(::money) ?: tx(R.string.set2_price_unknown), 14, if (line.cost != null) Palette.ink else Palette.quiet,
                            bold = line.cost != null).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; fontFeatureSettings = "tnum" },
                            84, WRAP, left = 12)
                        add(box, listRow(line.name, line.detail, right).view, FILL, WRAP)
                    }
                    add(costPage, box, FILL, WRAP, top = 14)
                }
                add(costPage, footnote(tx(R.string.set2_cost_footnote, kr.penlens.provider.ApiPrices.CHECKED)), FILL, WRAP, top = 14)
            }
            paintCost()
        }

        val syncPage = stack()
        val syncStatus = text(syncState ?: tx(R.string.ui_connect_a_backup_account), 13, Palette.muted).apply { gravity = Gravity.START }
        val syncButton = button(tx(R.string.set_sync_now), R.drawable.ic_cloud, "primary", 13) { cloudAction("sync") { syncStatus.text = it } }
        fun syncReady(ready: Boolean) { syncButton.isEnabled = ready; syncButton.alpha = if (ready) 1f else .4f }
        syncReady(syncState != null)
        add(syncPage, secHead(tx(R.string.set_sec_sync), tx(R.string.nearby_plain), syncButton), FILL, WRAP)
        val drive = groupBox()
        nearbyRows(drive, syncStatus)
        val triggerRows = mutableListOf<View>()
        fun showTriggers(on: Boolean) = triggerRows.forEach { it.visibility = if (on) View.VISIBLE else View.GONE }
        add(drive, switchListRow(context.getString(R.string.sync_automatic), context.getString(R.string.sync_automatic_d),
            AutoSync.enabled) { on -> AutoSync.enabled = on; showTriggers(on) }.first.view, FILL, WRAP)
        val delay = Spinner(context).apply {
            contentDescription = context.getString(R.string.sync_idle_delay)
            val options = (5..300 step 5).map { context.getString(R.string.sync_seconds, it) }
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, options).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(AutoSync.idleSeconds / 5 - 1)
            isEnabled = AutoSync.onIdle
            alpha = if (AutoSync.onIdle) 1f else .4f
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    val seconds = (position + 1) * 5
                    if (seconds != AutoSync.idleSeconds) AutoSync.idleSeconds = seconds
                }
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
            }
        }
        val idle = switchListRow(context.getString(R.string.sync_when_idle), null, AutoSync.onIdle) { on ->
            AutoSync.onIdle = on; delay.isEnabled = on; delay.alpha = if (on) 1f else .4f
        }.first
        val wait = listRow(context.getString(R.string.sync_idle_delay), null, delay, rightHeight = 40)
        val leave = switchListRow(context.getString(R.string.sync_on_leave), null, AutoSync.onLeave) { AutoSync.onLeave = it }.first
        val exit = switchListRow(context.getString(R.string.sync_on_exit), context.getString(R.string.sync_exit_note), AutoSync.onExit) { AutoSync.onExit = it }.first
        val screenOff = switchListRow(context.getString(R.string.sync_on_screen_off), null, AutoSync.onScreenOff) { AutoSync.onScreenOff = it }.first
        listOf(idle, wait, leave, exit, screenOff).forEach {
            it.view.setBackgroundColor(Palette.bg); it.title.textSize = 14f; it.view.minimumHeight = dp(52)
            add(drive, it.view, FILL, WRAP); triggerRows += it.view
        }
        showTriggers(AutoSync.enabled)
        add(drive, switchListRow(context.getString(R.string.sync_allow_mobile), context.getString(R.string.sync_metered_note),
            AutoSync.allowMobileData) { AutoSync.allowMobileData = it }.first.view, FILL, WRAP)
        syncStatus.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            var watch: java.io.Closeable? = null
            override fun onViewAttachedToWindow(v: View) {
                if (syncState == null) return
                val waiting = context.getString(R.string.sync_wait_wifi_hint)
                val offline = context.getString(R.string.sync_wait_network_hint)
                watch = AutoSync.observe { state ->
                    syncStatus.text = when (state) {
                        AutoSync.State.WaitingForWifi -> waiting
                        AutoSync.State.WaitingForNetwork -> offline
                        AutoSync.State.Off -> syncState
                        else -> (context as MainActivity).cloudLabel()?.label ?: syncState
                    }
                }
            }
            override fun onViewDetachedFromWindow(v: View) { watch?.close() }
        })
        add(syncPage, drive, FILL, WRAP, top = 14)
        val davBox = groupBox()
        val davOpen = hasCloudPassword && (context as MainActivity).nearbyPin().isEmpty()
        val davArrow = chevron()
        val dav = stack().apply { setBackgroundColor(Palette.bg); pad(this, 18, 14, 18, 16) }
        val davRow = listRow(tx(R.string.set2_webdav_row), when {
            !hasCloudPassword -> tx(R.string.set_webdav_unused)
            else -> tx(R.string.ui_connection_details_saved)
        }, davArrow, 20, 20, click = {})
        fun davShow(open: Boolean, animate: Boolean) {
            dav.visibility = if (open) View.VISIBLE else View.GONE
            if (animate) davArrow.animate().rotation(if (open) 180f else 0f).setDuration(Motion.ms(160)).start() else davArrow.rotation = if (open) 180f else 0f
            davRow.view.contentDescription = if (open) tx(R.string.ui_hide_webdav_settings) else tx(R.string.ui_show_webdav_settings)
        }
        davRow.view.setOnClickListener { davShow(dav.visibility != View.VISIBLE, true) }
        add(dav, text(tx(R.string.set2_webdav_d), 13, Palette.muted).apply { gravity = Gravity.START }, FILL, WRAP)
        val url = input(tx(R.string.ui_https_webdav_folder_url), cloudUrl, InputType.TYPE_TEXT_VARIATION_URI)
        val user = input(tx(R.string.ui_webdav_username), cloudUser)
        val password = input(tx(R.string.ui_webdav_app_password), inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
        add(dav, url, FILL, 42, top = 10)
        add(dav, row().also { r -> add(r, user, 0, 42, 1f); add(r, password, 0, 42, 1f, left = 8) }, FILL, WRAP, top = 8)
        val davStatus = text("", 13, Palette.muted).apply { gravity = Gravity.START; visibility = View.GONE }
        fun davSay(words: String) { davStatus.text = words; davStatus.visibility = View.VISIBLE }
        add(dav, actionRow(listOf(button(tx(R.string.ui_save_details), style = "outline", size = 13) {
            try {
                saveCloud(url.text.toString(), user.text.toString(), password.text.toString())
                password.text.clear(); davSay(tx(R.string.ui_saved_check_the_connection_to_continue))
                syncReady(true)
            } catch (e: IllegalArgumentException) { davSay(e.shown(ui.context) ?: tx(R.string.ui_check_your_entry)) }
            catch (_: Exception) { davSay(tx(R.string.ui_could_not_save_connection_details)) }
        }, button(tx(R.string.ui_check_connection), style = "outline", size = 13) { cloudAction("test") { davSay(it) } })), FILL, WRAP, top = 10)
        add(dav, davStatus, FILL, WRAP, top = 8)
        davShow(davOpen, false)
        add(davBox, davRow.view, FILL, WRAP)
        add(davBox, dav, FILL, WRAP)
        add(syncPage, davBox, FILL, WRAP, top = 18)
        add(syncPage, footnote(tx(R.string.set2_conflict_note)), FILL, WRAP, top = 14)

        val displayPage = stack()
        screenMode?.let { (current, choose) ->
            add(displayPage, secHead(tx(R.string.set_sec_display), tx(R.string.set2_display_d)), FILL, WRAP)
            val box = groupBox()
            val now = current()
            listOf(Triple("system", tx(R.string.set_lang_system), tx(R.string.set2_mode_system_d)),
                Triple("light", tx(R.string.set_screen_light), tx(R.string.set2_mode_light_d)),
                Triple("dark", tx(R.string.set_screen_dark), tx(R.string.set2_mode_dark_d))).forEach { (mode, title, desc) ->
                add(box, radioRow(title, desc, mode == now, spoken = tx(R.string.set2_screen_mode_named, title)) { if (mode != current()) choose(mode) }.view, FILL, WRAP)
            }
            noteDark?.let { (on, set) ->
                add(box, switchListRow(tx(R.string.set_note_dark), tx(R.string.set2_note_dark_d), on()) { set(it) }.first.view, FILL, WRAP)
            }
            aiMarkToolbar?.let { (on, set) ->
                add(box, switchListRow(tx(R.string.set2_ai_mark), tx(R.string.set2_ai_mark_d), on()) { set(it) }.first.view, FILL, WRAP)
            }
            add(displayPage, box, FILL, WRAP, top = 14)
        }
        run {
            if (displayPage.childCount == 0) add(displayPage, secHead(tx(R.string.set_sec_display), tx(R.string.set2_display_d)), FILL, WRAP)
            add(displayPage, label(context.getString(R.string.app_language)), FILL, WRAP, top = 22)
            val box = groupBox()
            val locales = context.getSystemService(android.app.LocaleManager::class.java)
            val chosen = locales.applicationLocales.get(0)?.language.orEmpty()
            listOf("" to context.getString(R.string.language_system), "ko" to "한국어", "en" to "English").forEach { (tag, name) ->
                add(box, radioRow(name, null, chosen == tag, spoken = context.getString(R.string.app_language) + ": " + name) {
                    if (chosen != tag) locales.applicationLocales = android.os.LocaleList.forLanguageTags(tag)
                }.view, FILL, WRAP)
            }
            add(displayPage, box, FILL, WRAP, top = 8)
        }

        val advPage = stack()
        add(advPage, secHead(tx(R.string.set2_advanced), tx(R.string.set2_advanced_d)), FILL, WRAP)
        val sending = groupBox()
        if (keptOnOpenAi != null && keepOnOpenAi != null) {
            val lengths = stack().apply { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = hairline() }
            fun fillLengths() {
                lengths.removeAllViews()
                val (now, set) = openAiKeepLength ?: return
                val chosen = now()
                listOf(Triple("days30", tx(R.string.set2_keep_30), tx(R.string.set2_keep_30_d)),
                    Triple("untilDeleted", tx(R.string.set2_keep_until), tx(R.string.set2_keep_until_d))).forEach { (value, title, desc) ->
                    add(lengths, radioRow(title, desc, value == chosen, spoken = tx(R.string.set2_keep_length_named, title)) {
                        if (value != now()) { set(value); fillLengths() }
                    }.view, FILL, WRAP)
                }
            }
            fun showLengths(on: Boolean) { lengths.visibility = if (on && openAiKeepLength != null) View.VISIBLE else View.GONE }
            add(sending, switchListRow(tx(R.string.set_keep_openai), tx(R.string.set2_keep_openai_d), keptOnOpenAi()) {
                keepOnOpenAi(it); showLengths(it)
            }.first.view, FILL, WRAP)
            fillLengths(); showLengths(keptOnOpenAi())
            add(sending, lengths, FILL, WRAP)
        }
        aiCache?.let { (on, set) -> add(sending, switchListRow(tx(R.string.set2_ai_cache), tx(R.string.set2_ai_cache_d), on()) { set(it) }.first.view, FILL, WRAP) }
        if (advanced != null) add(sending, listRow(tx(R.string.set2_reset_consents), tx(R.string.set2_reset_consents_d),
            button(tx(R.string.set2_ask_again), style = "outline", size = 13) {
                advanced.resetConsents(); toast(tx(R.string.set2_will_ask_again))
            }, rightHeight = 36).view, FILL, WRAP)
        if (sending.childCount > 0) add(advPage, sending, FILL, WRAP, top = 14)
        translation?.invoke()?.let { engine -> add(advPage, translationGroup(engine), FILL, WRAP, top = 18) }
        updater?.let { add(advPage, updateGroup(it), FILL, WRAP, top = 18) }
        advanced?.let { a ->
            val box = groupBox()
            fun size(bytes: Long) = if (bytes < 1 shl 20) "${(bytes + 1023) / 1024}KB" else "%.1fMB".format(bytes / 1048576.0)
            fun words() = tx(R.string.set2_cache_d, size(a.cacheBytes()))
            lateinit var r: SetRow
            r = listRow(tx(R.string.set2_temp_files), words(), button(tx(R.string.set2_clear), style = "outline", size = 13) { a.clearCache(); r.desc.text = words() }, rightHeight = 36)
            add(box, r.view, FILL, WRAP)
            add(advPage, box, FILL, WRAP, top = 18)
        }
        if (updater != null) add(advPage, footnote(tx(R.string.set2_update_footnote)), FILL, WRAP, top = 14)
        val icons = button(tx(R.string.art_view), style = "outline", size = 13) {
            val notice = try {
                context.assets.open("licenses/Lucide-LICENSE.txt").bufferedReader().use { it.readText() }
            } catch (error: java.io.IOException) {
                error.shown(context) ?: tx(R.string.fallback_file_read_failed)
            }
            PenDialog.Builder(context).setTitle(tx(R.string.set2_icon_license)).setMessage(notice)
                .setWidth(640).setPositiveButton(tx(R.string.c_close), null).show()
        }
        add(advPage, groupBox().apply {
            add(this, listRow(tx(R.string.set2_icon_license), tx(R.string.set2_icon_authors), icons, rightHeight = 36).view, FILL, WRAP)
        }, FILL, WRAP, top = 18)

        val sections = listOfNotNull(
            Triple(tx(R.string.set2_ai_connections), if (AiMark.toolbarOnly) R.drawable.ic_message_square else R.drawable.ic_sparkles, aiPage),
            if (taskPage.childCount > 0) Triple(tx(R.string.set2_task_models), R.drawable.ic_settings2, taskPage) else null,
            if (costPage.childCount > 0) Triple(tx(R.string.set2_cost), R.drawable.ic_coins, costPage) else null,
            Triple(tx(R.string.set_sec_sync), R.drawable.ic_cloud, syncPage),
            if (displayPage.childCount > 0) Triple(tx(R.string.set_sec_display), R.drawable.ic_monitor, displayPage) else null,
            if (advPage.childCount > 1) Triple(tx(R.string.set2_advanced), R.drawable.ic_settings, advPage) else null,
        )
        if (openSync) shown = sections.indexOfFirst { it.third === syncPage }
        if (!wide) {
            val body = stack().apply { pad(this, 6, 4, 6, 28) }
            sections.forEachIndexed { i, (_, _, view) -> add(body, view, FILL, WRAP, top = if (i == 0) 0 else 34) }
            val scroll = ScrollView(context).apply { isFillViewport = true; addView(body) }
            openSection = { i -> sections.getOrNull(i)?.third?.let { page -> scroll.post { scroll.smoothScrollTo(0, page.top) } } }
            add(root, scroll, FILL, 0, 1f)
            if (openSync) scroll.post { scroll.scrollTo(0, syncPage.top) }
            return root
        }
        val split = row().apply { gravity = Gravity.TOP }
        val nav = stack().apply { pad(this, 0, 4, 0, 0) }
        val pane = android.widget.FrameLayout(context)
        railPages = sections.map { (_, _, view) ->
            ScrollView(context).apply {
                isFillViewport = true
                val inner = object : LinearLayout(context) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                        val most = dp(820)
                        val given = View.MeasureSpec.getSize(widthMeasureSpec)
                        super.onMeasure(if (given > most) View.MeasureSpec.makeMeasureSpec(most, View.MeasureSpec.EXACTLY) else widthMeasureSpec,
                            heightMeasureSpec)
                    }
                }.apply { orientation = LinearLayout.VERTICAL; pad(this, 4, 4, 4, 32) }
                inner.addView(view, LinearLayout.LayoutParams(FILL, WRAP))
                addView(inner, android.widget.FrameLayout.LayoutParams(FILL, WRAP))
            }.also { pane.addView(it, android.widget.FrameLayout.LayoutParams(FILL, FILL)) }
        }
        rail = sections.mapIndexed { i, (words, symbol, _) ->
            val line = row()
            pad(line, 14, 0)
            val mark = ImageView(context).apply { setImageResource(symbol); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            add(line, mark, 20, 20, right = 12)
            val name = text(words, 15).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            add(line, name, 0, WRAP, 1f)
            val badge = text("", 12, Palette.quiet).apply { compoundDrawablePadding = 0 }
            add(line, badge, WRAP, WRAP, left = 8)
            line.setOnClickListener { shown = i; paintNav() }
            add(nav, line, FILL, 48, bottom = 2)
            RailEntry(line, mark, name, badge)
        }
        railNote = {
            rail.firstOrNull()?.badge?.let { badge ->
                val issue = (Provider.CHATGPT in builtIns) && (hasKey(Provider.CHATGPT) || Provider.CHATGPT in added) && chatState().first == "expired"
                if (issue) {
                    badge.text = ""
                    badge.setCompoundDrawablesRelative(android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Palette.danger); setBounds(0, 0, dp(7), dp(7))
                    }, null, null, null)
                    badge.contentDescription = tx(R.string.set2_check_needed)
                } else {
                    val n = builtIns.count { hasKey(it) || it in added } + (other?.list()?.size ?: 0)
                    badge.setCompoundDrawablesRelative(null, null, null, null)
                    badge.text = if (n > 0) "$n" else ""
                    badge.contentDescription = if (n > 0) txn(R.plurals.set2_n_connections, n, n) else null
                }
                paintNav()
            }
        }
        openSection = { i -> shown = i; paintNav() }
        railNote()
        paintNav()
        add(split, nav, 232, FILL, right = 18)
        add(split, pane, 0, FILL, 1f)
        add(root, split, FILL, 0, 1f)
        root
    }

    private fun translationGroup(engine: kr.penlens.assist.DeviceTranslateEngine): View = with(ui) {
        val box = groupBox()
        add(box, listRow(tx(R.string.set2_translate_models), tx(R.string.set2_translate_models_d),
            button(tx(R.string.set_translate_notice), style = "plain", size = 13) {
                val notice = stack().apply { pad(this, 24, 0, 24, 16) }
                add(notice, ImageView(context).apply {
                    setImageResource(R.drawable.google_translate_attribution)
                    scaleType = ImageView.ScaleType.CENTER
                    contentDescription = "translated by Google"
                }, WRAP, WRAP)
                add(notice, text(tx(R.string.ui_on_device_translation_uses_google_ml_kit), 14, Palette.muted), FILL, WRAP, top = 12)
                add(notice, text(GOOGLE_DISCLAIMER, 14, Palette.muted), FILL, WRAP, top = 12)
                PenDialog.Builder(context).setTitle(tx(R.string.set_translate_notice)).setView(notice).setPositiveButton(tx(R.string.c_close), null).show()
            }.apply { setTextColor(Palette.accent) }, rightHeight = 36).view, FILL, WRAP)
        val packs = stack().apply { setBackgroundColor(Palette.bg); showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = hairline() }
        add(box, packs, FILL, WRAP)
        fun name(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.KOREAN).ifBlank { code }
        fun line(words: String, action: View? = null) = listRow(words, null, action, rightHeight = 36).also {
            it.title.textSize = 14f; it.view.minimumHeight = dp(52)
            if (action == null) { it.title.setTextColor(Palette.muted); it.title.typeface = android.graphics.Typeface.DEFAULT }
        }.view
        fun load() {
            packs.removeAllViews()
            add(packs, line(tx(R.string.set2_checking_models)), FILL, WRAP)
            engine.downloadedModels { result ->
                packs.removeAllViews()
                val models = result.getOrNull().orEmpty().filter { it.language != "en" }
                when {
                    result.isFailure -> add(packs, line(result.exceptionOrNull()?.shown(ui.context) ?: tx(R.string.ui_could_not_read_the_downloaded_models)), FILL, WRAP)
                    models.isEmpty() -> add(packs, line(tx(R.string.ui_no_language_models_downloaded)), FILL, WRAP)
                    else -> models.forEach { model ->
                        add(packs, line(tx(R.string.setting_model_size, name(model.language), (model.approximateBytes shr 20).toInt()), button(tx(R.string.ui_delete), style = "outline", size = 13) {
                            engine.deleteModel(model.language) { gone ->
                                gone.onFailure { toast(it.shown(ui.context) ?: ui.context.getString(R.string.ui_could_not_delete_the_model)) }
                                load()
                            }
                        }), FILL, WRAP)
                    }
                }
            }
        }
        load()
        box
    }

    private fun updateGroup(updater: kr.penlens.update.NextUpdater): View = with(ui) {
        val box = groupBox()
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
        val status = text(updater.latestStatus, 13, Palette.muted).apply {
            gravity = Gravity.START; visibility = if (updater.latestStatus.isBlank()) View.GONE else View.VISIBLE
        }
        fun say(words: String) { status.text = words; status.visibility = if (words.isBlank()) View.GONE else View.VISIBLE }
        status.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { updater.onStatus = ::say; say(updater.latestStatus) }
            override fun onViewDetachedFromWindow(v: View) { updater.onStatus = null }
        })
        val right = row()
        add(right, button(tx(R.string.set2_check_now), style = "outline", size = 13, description = tx(R.string.set_update_check)) {
            updater.checkForUpdates(true); say(updater.latestStatus)
        }, WRAP, 36)
        lateinit var auto: android.widget.Switch
        auto = penSwitch(tx(R.string.set2_auto_update), updater.auto) { on ->
            runCatching { updater.save(updater.currentRepo, "", false, on) }
                .onSuccess { say(updater.latestStatus) }
                .onFailure { say(it.shown(ui.context) ?: tx(R.string.ui_could_not_save_update_settings)); auto.post { auto.isChecked = updater.auto } }
        }
        add(right, auto, WRAP, WRAP, left = 12)
        val head = listRow(tx(R.string.set2_auto_update), tx(R.string.set2_auto_update_d, version), right)
        add(head.main, status, FILL, WRAP, top = 4)
        add(box, head.view, FILL, WRAP)
        val custom = stack().apply { setBackgroundColor(Palette.bg); pad(this, 18, 14, 18, 16) }
        val arrow = chevron()
        val repoRow = listRow(tx(R.string.set2_other_repo), tx(R.string.set2_other_repo_d, kr.penlens.update.GitHubRelease.PUBLIC_REPO),
            arrow, 20, 20, click = {})
        fun open(on: Boolean, animate: Boolean) {
            custom.visibility = if (on) View.VISIBLE else View.GONE
            if (animate) arrow.animate().rotation(if (on) 180f else 0f).setDuration(Motion.ms(160)).start() else arrow.rotation = if (on) 180f else 0f
            repoRow.view.contentDescription = tx(if (on) R.string.set2_other_repo_collapse else R.string.set2_other_repo_expand)
        }
        repoRow.view.setOnClickListener { open(custom.visibility != View.VISIBLE, true) }
        val repository = input(tx(R.string.set2_repo_hint, kr.penlens.update.GitHubRelease.PUBLIC_REPO), updater.currentRepo)
        val token = input(tx(R.string.ui_read_token_for_a_private_repository_leave_blank_for_public_reposi), inputKind = InputType.TYPE_TEXT_VARIATION_PASSWORD, privateValue = true)
        add(custom, repository, FILL, 42)
        add(custom, token, FILL, 42, top = 8)
        val wipeToken = CheckBox(context).apply {
            text = tx(R.string.ui_delete_saved_token); setTextColor(Palette.ink)
            visibility = if (updater.tokenSaved) View.VISIBLE else View.GONE
        }
        add(custom, wipeToken, FILL, 40, top = 4)
        add(custom, actionRow(listOf(button(tx(R.string.c_save), style = "outline", size = 13, description = tx(R.string.ui_save_update_settings)) {
            runCatching { updater.save(repository.text.toString(), token.text.toString(), wipeToken.isChecked, auto.isChecked) }
                .onSuccess {
                    token.text.clear(); wipeToken.isChecked = false
                    wipeToken.visibility = if (updater.tokenSaved) View.VISIBLE else View.GONE
                    say(updater.latestStatus)
                }.onFailure { say(it.shown(ui.context) ?: tx(R.string.ui_could_not_save_update_settings)) }
        })), FILL, WRAP, top = 8)
        open(!updater.currentRepo.equals(kr.penlens.update.GitHubRelease.PUBLIC_REPO, ignoreCase = true), false)
        add(box, repoRow.view, FILL, WRAP)
        add(box, custom, FILL, WRAP)
        box
    }

    private fun toast(message: String) = android.widget.Toast.makeText(ui.context, message, android.widget.Toast.LENGTH_SHORT).show()

    private fun paintNav() = with(ui) {
        if (shown !in railPages.indices) shown = 0
        rail.forEachIndexed { i, e ->
            val on = i == shown
            e.view.background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)),
                if (on) shape(Palette.active, 12) else null, shape(Palette.paper, 12))
            e.label.setTextColor(if (on) Palette.accent else Palette.ink)
            e.label.typeface = android.graphics.Typeface.create(if (on) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
            e.icon.imageTintList = android.content.res.ColorStateList.valueOf(if (on) Palette.accent else Palette.muted)
            e.badge.setTextColor(if (on) Palette.accent else Palette.quiet)
            e.view.contentDescription = e.label.text.toString() + (e.badge.contentDescription?.let { ", $it" } ?: "") + if (on) tx(R.string.ui_selected) else ""
        }
        railPages.forEachIndexed { i, page -> page.visibility = if (i == shown) View.VISIBLE else View.GONE }
    }

    internal fun effortDialog(levels: List<String>, current: String, model: ApiModel?, onChoose: (String) -> Unit) = with(ui) {
        val options = listOf("auto") + levels.filter { it != "auto" }
        if (options.size > 1) {
            val rows = stack().apply { pad(this, 14, 4, 14, 8) }
            val d = PenDialog.Builder(context).setTitle(ui.context.getString(R.string.chat_effort_title)).setView(rows)
                .setNegativeButton(ui.context.getString(R.string.c_close), null).create()
            for (option in options) {
                add(rows, button(effortName(context, option, model), style = if (current == option) "active" else "outline") {
                    onChoose(option); d.dismiss()
                }, FILL, 43, bottom = 4)
                effortHelp(option, model)?.let { add(rows, text(it, 12, Palette.muted), FILL, WRAP, bottom = 8) }
            }
            d.show()
        }
    }

    internal fun modelDialog(provider: Provider, data: CatalogView, picked: String, title: String? = null, onSelect: (String) -> Unit) =
        with(ui) {
            val box = stack().apply { pad(this, 15, 7, 15, 4) }
            val filter = input(ui.context.getString(R.string.chat_model_search)).apply { setSelectAllOnFocus(false) }
            val rows = stack()
            val list = ScrollView(context).apply { addView(rows) }
            var pageLimit = 60
            val dialog = PenDialog.Builder(context).setTitle(tx(R.string.set2_models_named, title ?: provider.label)).setView(box)
                .setNegativeButton(tx(R.string.c_close), null).create()
            fun updateList(query: String) {
                val pattern = query.trim().lowercase(Locale.ROOT)
                val entries = data.models.filter { pattern in it.label.lowercase(Locale.ROOT) || pattern in it.id.lowercase(Locale.ROOT) }
                    .sortedWith(compareBy<ApiModel> { it.imageInput == false }.thenBy { it.label.lowercase(Locale.ROOT) })
                rows.removeAllViews()
                for (entry in entries.take(pageLimit)) {
                    val label = (if(entry.id==picked) "✓ " else "") + entry.label +
                        (if(entry.imageInput==false) ui.context.getString(R.string.ui_no_image_support) else "")
                    val item = button(label,style=if(entry.id==picked) "active" else "outline",alignLeft=true) {
                        onSelect(entry.id); dialog.dismiss()
                    }.apply {
                        val shownId = if (provider == Provider.COMPATIBLE) entry.id.substringAfter('/') else entry.id
                        contentDescription=entry.label; if (shownId != entry.label) text="$label\n$shownId"; isSingleLine=false
                    }
                    add(rows,item,FILL,51,bottom=4)
                }
                if(entries.size>pageLimit) add(rows,button(ui.context.getString(R.string.ui_show_more_models),style="outline") {
                    pageLimit+=60; updateList(query)
                },FILL,45)
                if(entries.isEmpty()) add(rows,text(ui.context.getString(R.string.chat_list_none),14,Palette.muted),FILL,42)
            }
            add(box, filter, FILL, 44, bottom = 6)
            add(box, list, FILL, 295)
            filter.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { pageLimit=60; updateList(s?.toString().orEmpty()) }
                override fun afterTextChanged(s: Editable?) {}
            })
            updateList("")
            dialog.show()
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }

    companion object {
        const val GOOGLE_DISCLAIMER = "THIS SERVICE MAY CONTAIN TRANSLATIONS POWERED BY GOOGLE. GOOGLE DISCLAIMS ALL WARRANTIES RELATED TO THE TRANSLATIONS, EXPRESS OR IMPLIED, INCLUDING ANY WARRANTIES OF ACCURACY, RELIABILITY, AND ANY IMPLIED WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT."
        private var lastSection = 0
        fun effortHelp(value: String, model: ApiModel?): String? {
            val level = if (value == "auto") model?.defaultEffort ?: return null else value
            return model?.effortDescriptions?.get(level)
        }

        fun effortName(context: android.content.Context, value: String, model: ApiModel? = null): String = when (value) {
            "auto" -> context.getString(R.string.effort_auto) + model?.defaultEffort?.let { " (${effortName(context, it)})" }.orEmpty()
            "none" -> context.getString(R.string.effort_none)
            "minimal" -> context.getString(R.string.effort_minimal)
            "low" -> context.getString(R.string.effort_low)
            "medium" -> context.getString(R.string.effort_medium)
            "high" -> context.getString(R.string.effort_high)
            "xhigh" -> context.getString(R.string.effort_xhigh)
            "max" -> context.getString(R.string.effort_max)
            else -> value
        }
    }

}
