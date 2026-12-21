package kr.penlens.assist

import android.app.Activity
import kr.penlens.ui.PenDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kr.penlens.domain.Provider
import kr.penlens.R
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.ui.ErrorShown
import kr.penlens.ui.shown

internal object NoteAssistDialog {
    private val languages = listOf("한국어", "영어", "일본어", "중국어", "직접 입력")
    private val languageNames = listOf(R.string.assist_lang_korean, R.string.assist_lang_english, R.string.assist_lang_japanese,
        R.string.assist_lang_chinese, R.string.assist_lang_other)

    private fun scopeName(scope: AssistScope) = when (scope) {
        AssistScope.AREA -> R.string.assist_scope_area
        AssistScope.PAGE -> R.string.assist_scope_page
        AssistScope.NOTE -> R.string.assist_scope_note
        AssistScope.TEXT -> R.string.assist_scope_text
    }

    private fun actionName(action: AssistAction) = when (action) {
        AssistAction.TRANSLATE -> R.string.assist_do_translate
        AssistAction.SUMMARIZE -> R.string.assist_do_summarize
        AssistAction.PROOFREAD -> R.string.assist_do_proofread
        AssistAction.FORMAT -> R.string.assist_do_format
    }

    fun show(
        context: Context,
        scopes: List<AssistScope>,
        initialScope: AssistScope,
        providers: List<Provider>,
        loadSource: (AssistScope, (Result<String>) -> Unit) -> Unit,
        submit: (Provider, AssistRequest, (Result<String>) -> Unit) -> Unit,
        onInsert: ((String) -> Unit)? = null
    ) {
        val sources = scopes.distinct().ifEmpty { listOf(AssistScope.TEXT) }
        val services = providers.distinct()
        if (services.isEmpty()) {
            PenDialog.Builder(context).setTitle(context.getString(R.string.ai_menu_assist))
                .setMessage(context.getString(R.string.assist_needs_provider))
                .setPositiveButton(context.getString(R.string.c_close), null).show()
            return
        }
        val main = Handler(Looper.getMainLooper())
        fun dp(n: Int) = (n * context.resources.displayMetrics.density + .5f).toInt()
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(12))
        }
        fun caption(name: String, bold: Boolean = true) = TextView(context).apply {
            text = name
            setTypeface(typeface, if (bold) Typeface.BOLD else Typeface.NORMAL)
            textSize = 13f
        }.also { t ->
            form.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        fun options(label: String, values: List<String>) = Spinner(context).apply {
            contentDescription = label
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, values).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, dp(45))) }
        fun select(spinner: Spinner, change: () -> Unit) {
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = change()
            }
        }
        caption(context.getString(R.string.assist_scope))
        val scope = options(context.getString(R.string.assist_scope_d), sources.map { context.getString(scopeName(it)) })
        scope.setSelection(sources.indexOf(initialScope).coerceAtLeast(0))
        caption(context.getString(R.string.assist_action))
        val action = options(context.getString(R.string.assist_action_d), AssistAction.entries.map { context.getString(actionName(it)) })
        val languageCaption = caption(context.getString(R.string.assist_language))
        val language = options(context.getString(R.string.assist_language), languageNames.map(context::getString))
        language.setSelection(1)
        val other = EditText(context).apply {
            hint = context.getString(R.string.assist_language_hint)
            contentDescription = context.getString(R.string.assist_language_d)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            visibility = View.GONE
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        caption(context.getString(R.string.assist_provider))
        val provider = options(context.getString(R.string.assist_provider_d), services.map(Provider::label))
        val disclosure = caption("", false)
        val previewLabel = caption(context.getString(R.string.assist_preview))
        val preview = EditText(context).apply {
            hint = context.getString(R.string.assist_preview_hint)
            contentDescription = context.getString(R.string.assist_preview_d)
            textSize = 15f
            minLines = 3
            maxLines = 7
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP
            isVerticalScrollBarEnabled = true
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        val progress = ProgressBar(context).apply { visibility = View.GONE }.also {
            form.addView(it, LinearLayout.LayoutParams(dp(27), dp(27)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        val status = caption("", false).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val scroll = ScrollView(context).apply { isFillViewport = true; addView(form) }
        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.ai_menu_assist)).setWidth(PenDialog.ROOMY).setView(scroll)
            .setNegativeButton(context.getString(R.string.c_close), null).setPositiveButton(context.getString(R.string.assist_run), null).create()

        var currentScope: AssistScope? = null
        var scopeSerial = 0
        var loading = false
        var sending = false
        var closed = false
        fun updateControls() {
            val showLanguage = action.selectedItemPosition == AssistAction.TRANSLATE.ordinal
            languageCaption.visibility = if (showLanguage) View.VISIBLE else View.GONE
            language.visibility = if (showLanguage) View.VISIBLE else View.GONE
            other.visibility = if (showLanguage && language.selectedItemPosition == languages.lastIndex) View.VISIBLE else View.GONE
            val chosen = services.getOrNull(provider.selectedItemPosition) ?: services.first()
            disclosure.text = context.getString(R.string.assist_disclosure, chosen.label)
            previewLabel.visibility = View.VISIBLE
            progress.visibility = if (loading || sending) View.VISIBLE else View.GONE
            preview.isEnabled = !loading && !sending
            listOf(scope, action, provider, language, other).forEach { it.isEnabled = !sending }
            dialog.getButton(PenDialog.BUTTON_POSITIVE)?.isEnabled = !loading && !sending
        }
        fun load() {
            val chosen = sources.getOrNull(scope.selectedItemPosition) ?: sources.first()
            if (currentScope == chosen) return
            currentScope = chosen
            val requestSerial = ++scopeSerial
            preview.setText("")
            loading = chosen != AssistScope.TEXT
            status.text = if (loading) context.getString(R.string.assist_loading) else ""
            updateControls()
            if (chosen == AssistScope.TEXT) return
            val callback: (Result<String>) -> Unit = { result ->
                main.post {
                    if (!closed && scopeSerial == requestSerial) {
                        loading = false
                        result.fold(
                            onSuccess = { value ->
                                preview.setText(value)
                                status.text = if (value.isBlank()) context.getString(R.string.assist_nothing_read)
                                else if (value.length > NoteAssist.MAX_SOURCE_CHARS)
                                    context.getString(R.string.assist_too_long, value.length) else ""
                            },
                            onFailure = { error -> status.text = error.shown(context) ?: ErrorShown.line(context, ErrorCode.CHT_582.line()) }
                        )
                        updateControls()
                    }
                }
            }
            try { loadSource(chosen, callback) }
            catch (error: Exception) { callback(Result.failure(error)) }
        }
        dialog.setOnDismissListener { closed = true; ++scopeSerial }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        select(scope, ::load)
        select(action, ::updateControls)
        select(language, ::updateControls)
        select(provider, ::updateControls)
        updateControls()
        load()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            if (loading || sending || closed) return@setOnClickListener
            val selected = AssistAction.entries.getOrElse(action.selectedItemPosition) { AssistAction.TRANSLATE }
            val currentProvider = services.getOrElse(provider.selectedItemPosition) { services.first() }
            val target = if (selected != AssistAction.TRANSLATE) null else
                if (language.selectedItemPosition == languages.lastIndex) other.text.toString()
                else languages.getOrElse(language.selectedItemPosition) { "영어" }
            val request = AssistRequest(selected, preview.text.toString(), target)
            try { NoteAssist.validate(request) }
            catch (error: Exception) { status.text = error.shown(context); return@setOnClickListener }
            sending = true
            status.text = context.getString(R.string.assist_working, currentProvider.label)
            updateControls()
            val callback: (Result<String>) -> Unit = { result ->
                main.post {
                    if (!closed) {
                        sending = false
                        result.fold(
                            onSuccess = { text ->
                                status.text = context.getString(R.string.assist_ready)
                                updateControls()
                                showResult(context, context.getString(actionName(selected)), text, onInsert)
                            },
                            onFailure = { error ->
                                status.text = error.shown(context) ?: ErrorShown.line(context, ErrorCode.CHT_583.line())
                                updateControls()
                            })
                    }
                }
            }
            try { submit(currentProvider, request, callback) }
            catch (error: Exception) { callback(Result.failure(error)) }
        }
    }

    private fun showResult(context: Context, actionLabel: String, result: String, onInsert: ((String) -> Unit)?) {
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return
        val pad = (22 * context.resources.displayMetrics.density).toInt()
        val text = TextView(context).apply {
            setText(result)
            setTextIsSelectable(true)
            textSize = 16f
            setPadding(pad, pad / 2, pad, pad)
        }
        val scroll = ScrollView(context).apply { addView(text) }
        PenDialog.Builder(context).setTitle(context.getString(R.string.assist_result_title, actionLabel)).setWidth(PenDialog.ROOMY).setView(scroll)
            .setNegativeButton(context.getString(R.string.c_close), null)
            .setPositiveButton(context.getString(R.string.assist_copy)) { _, _ ->
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                if (clipboard != null) {
                    val clip = ClipData.newPlainText(context.getString(R.string.assist_clip_label), result)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(context, context.getString(R.string.assist_copied), Toast.LENGTH_SHORT).show()
                }
            }.apply { if (onInsert != null) setNeutralButton(context.getString(R.string.assist_insert)) { _, _ -> onInsert(result) } }.show()
    }
}
