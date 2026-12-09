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

internal object NoteAssistDialog {
    private val languages = listOf("한국어", "영어", "일본어", "중국어", "직접 입력")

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
            PenDialog.Builder(context).setTitle("노트 도우미")
                .setMessage("설정에서 OpenAI, ChatGPT 또는 Claude를 연결해야 사용할 수 있어요.")
                .setPositiveButton("닫기", null).show()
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
        caption("범위")
        val scope = options("원문 범위", sources.map(AssistScope::label))
        scope.setSelection(sources.indexOf(initialScope).coerceAtLeast(0))
        caption("작업")
        val action = options("노트 작업", AssistAction.entries.map(AssistAction::label))
        val languageCaption = caption("번역 대상 언어")
        val language = options("번역 대상 언어", languages)
        language.setSelection(1)
        val other = EditText(context).apply {
            hint = "언어 이름"
            contentDescription = "번역 대상 언어 직접 입력"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            visibility = View.GONE
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        caption("전송할 제공자")
        val provider = options("AI 제공자", services.map(Provider::label))
        val disclosure = caption("", false)
        val previewLabel = caption("원문 미리보기(전송 전에 고칠 수 있어요)")
        val preview = EditText(context).apply {
            hint = "작업할 텍스트"
            contentDescription = "전송할 원문 미리보기"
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
        val dialog = PenDialog.Builder(context).setTitle("노트 도우미").setWidth(PenDialog.ROOMY).setView(scroll)
            .setNegativeButton("닫기", null).setPositiveButton("원문 전송 및 실행", null).create()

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
            disclosure.text = "실행하면 아래 원문을 ${chosen.label}에 전송해요. 이미지는 보내지 않고 원본도 바꾸지 않아요."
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
            status.text = if (loading) "원문을 준비하는 중이에요…" else ""
            updateControls()
            if (chosen == AssistScope.TEXT) return
            val callback: (Result<String>) -> Unit = { result ->
                main.post {
                    if (!closed && scopeSerial == requestSerial) {
                        loading = false
                        result.fold(
                            onSuccess = { value ->
                                preview.setText(value)
                                status.text = if (value.isBlank()) "인식한 텍스트가 없어요. 직접 입력할 수 있어요."
                                else if (value.length > NoteAssist.MAX_SOURCE_CHARS)
                                    "현재 ${value.length}자예요. 실행하려면 8,000자 이하로 줄여 주세요." else ""
                            },
                            onFailure = { error -> status.text = error.message ?: "원문을 준비하지 못했어요." }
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
            catch (error: Exception) { status.text = error.message; return@setOnClickListener }
            sending = true
            status.text = "${currentProvider.label}에서 처리 중이에요…"
            updateControls()
            val callback: (Result<String>) -> Unit = { result ->
                main.post {
                    if (!closed) {
                        sending = false
                        result.fold(
                            onSuccess = { text ->
                                status.text = "결과를 준비했어요."
                                updateControls()
                                showResult(context, selected.label, text, onInsert)
                            },
                            onFailure = { error ->
                                status.text = error.message ?: "요청을 완료하지 못했어요."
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
        PenDialog.Builder(context).setTitle("${actionLabel} 결과").setWidth(PenDialog.ROOMY).setView(scroll)
            .setNegativeButton("닫기", null)
            .setPositiveButton("복사") { _, _ ->
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                if (clipboard != null) {
                    val clip = ClipData.newPlainText("노트 도우미 결과", result)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(context, "결과를 복사했어요.", Toast.LENGTH_SHORT).show()
                }
            }.apply { if (onInsert != null) setNeutralButton("페이지에 넣기") { _, _ -> onInsert(result) } }.show()
    }
}
