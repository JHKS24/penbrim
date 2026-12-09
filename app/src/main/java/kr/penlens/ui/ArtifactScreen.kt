package kr.penlens.ui

import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.view.View
import android.webkit.WebView
import android.widget.ScrollView
import android.widget.HorizontalScrollView
import kr.penlens.R
import kr.penlens.artifact.Artifact
import kr.penlens.artifact.ArtifactInkMode
import kr.penlens.artifact.ArtifactInkStyle
import kr.penlens.artifact.ArtifactPreview
import kr.penlens.artifact.ArtifactViewport
import kr.penlens.artifact.ArtifactStore
import java.io.File

internal class ArtifactScreen(private val ui: Ui, private val store: ArtifactStore) {
    var web: WebView? = null
        private set
    private var viewport: ArtifactViewport? = null

    fun persistNow() { viewport?.persist() }

    fun dispose() {
        viewport?.release()
        viewport = null
        web?.let {
            it.stopLoading()
            (it.parent as? android.view.ViewGroup)?.removeView(it)
            it.destroy()
        }
        web = null
    }

    fun list(back: () -> Unit, import: () -> Unit, paste: () -> Unit, link: () -> Unit,
        choose: (Artifact) -> Unit): View = with(ui) {
        val root = stack().apply { setBackgroundColor(Palette.bg); pad(this, 22, 15, 22, 14) }
        val toolbar = row()
        add(toolbar, button("", R.drawable.ic_arrow_left, description = context.getString(R.string.art_back_library), action = back), 44, 44)
        add(toolbar, text(ui.context.getString(R.string.library_artifacts), 28, bold = true), 0, 46, 1f, left = 12)
        add(root, toolbar, FILL, 48, bottom = 13)
        val scroll = ScrollView(context).apply { isFillViewport = true }
        val body = stack()
        add(body, text(context.getString(R.string.art_import_intro), 16, Palette.muted), FILL, WRAP, bottom = 13)
        add(body, button(context.getString(R.string.art_import_file), R.drawable.ic_upload, "primary", action = import), FILL, 46, bottom = 8)
        add(body, button(context.getString(R.string.art_paste_image_code), R.drawable.ic_plus, "outline", action = paste), FILL, 45, bottom = 8)
        add(body, button(context.getString(R.string.art_save_link), R.drawable.ic_book_open, "outline", action = link), FILL, 45, bottom = 18)
        add(body, text(context.getString(R.string.art_offline_formats), 13, Palette.muted),
            FILL, WRAP, bottom = 20)
        line(body)
        val list = store.list()
        if (list.isEmpty()) add(body, text(context.getString(R.string.art_none), 15, Palette.muted), top = 17)
        list.forEach { item ->
            val badge = context.getString(when (item.type) {
                "web" -> R.string.art_offline
                "link" -> R.string.art_shared_link
                else -> R.string.art_source
            })
            add(body, button(context.getString(R.string.art_title_status, item.title, badge), R.drawable.ic_book_open, "outline", 15, alignLeft = true) { choose(item) },
                FILL, 48, top = 8)
        }
        scroll.addView(body)
        add(root, scroll, FILL, 0, 1f)
        root
    }

    fun detail(item: Artifact, run: Boolean, back: () -> Unit, toggle: () -> Unit,
        export: () -> Unit = {}, contextManager: (() -> Unit)? = null,
        ask: ((Bitmap) -> Unit)? = null, selectForNote: ((Bitmap) -> Unit)? = null,
        chat: ((capture: () -> Bitmap?, close: () -> Unit) -> View)? = null,
        browser: () -> Unit): View = with(ui) {
        val root = stack().apply { setBackgroundColor(Palette.bg) }
        val header = stack().apply { setBackgroundColor(Palette.paper); pad(this, 10, 6, 10, 5) }
        val toolbar = row()
        add(toolbar, button("", R.drawable.ic_arrow_left, description = context.getString(R.string.art_back_list), action = back), 44, 44)
        val heading = stack().apply { gravity = Gravity.CENTER_VERTICAL }
        add(heading, text(item.title, 19, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, FILL, 25)
        add(heading, text(when (item.type) {
            "web" -> if (run) context.getString(R.string.art_scripts_on) else context.getString(R.string.art_scripts_off)
            "text" -> context.getString(R.string.art_local_source)
            else -> context.getString(R.string.art_bookmark)
        }, 11, Palette.muted).apply { maxLines = 1 }, FILL, WRAP)
        add(toolbar, heading, 0, 48, 1f, left = 6)
        add(header, toolbar, FILL, 50)
        add(root, header, FILL, WRAP)
        when (item.type) {
            "web", "text" -> {
                val view: View = if (item.type == "web") {
                    ArtifactPreview.make(context, item, store.file(item), run,
                        onScaleChanged = { source -> if (web === source) viewport?.scaleChanged() },
                        onPageReady = { source -> if (web === source) viewport?.pageReady() }).also { web = it }
                } else {
                    val code = runCatching { File(store.file(item), item.entry).readText() }
                        .getOrElse { context.getString(R.string.art_cannot_open) }
                    ScrollView(context).apply {
                        addView(text(code, 14).apply {
                            typeface = Typeface.MONOSPACE
                            setTextIsSelectable(true)
                            pad(this, 12, 14)
                        })
                    }
                }
                val canvas = ArtifactViewport(context, view, item, store)
                viewport = canvas
                fun capture(): Bitmap? {
                    if (viewport !== canvas || !canvas.isAttachedToWindow || canvas.width <= 0 || canvas.height <= 0) return null
                    return runCatching {
                        val ratio = minOf(1f, 1600f / maxOf(canvas.width, canvas.height))
                        Bitmap.createBitmap((canvas.width * ratio).toInt().coerceAtLeast(1),
                            (canvas.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
                            canvas.draw(Canvas(it).apply { scale(ratio, ratio) })
                        }
                    }.getOrNull()
                }
                val askVisible = ask?.let { submit -> { capture()?.let(submit); Unit } }
                val content = LinearLayout(context)
                fun sideBySide() = context.resources.configuration.screenWidthDp >= 720 &&
                    context.resources.configuration.screenWidthDp > context.resources.configuration.screenHeightDp
                fun params(weight: Float) = if (content.orientation == LinearLayout.HORIZONTAL)
                    LinearLayout.LayoutParams(0, FILL, weight) else LinearLayout.LayoutParams(FILL, 0, weight)
                content.orientation = if (sideBySide()) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                content.addView(canvas, params(1f))
                val layout = FrameLayout(context).apply {
                    visibility = View.GONE
                    background = shape(Palette.paper, 0, Palette.border)
                }
                content.addView(layout, params(.78f))
                val chatButton = chat?.let { renderChat ->
                    val button = button(context.getString(R.string.art_chat), AiMark.icon, "primary", 13,
                        description = context.getString(R.string.art_open_chat)) {}
                    fun closeChat() {
                        layout.visibility = View.GONE
                        button.isSelected = false
                        button.contentDescription = context.getString(R.string.art_open_chat)
                    }
                    button.setOnClickListener {
                        if (layout.visibility == View.VISIBLE) closeChat()
                        else {
                            content.orientation = if (sideBySide()) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                            canvas.layoutParams = params(1f)
                            layout.layoutParams = params(.78f)
                            if (layout.childCount == 0) layout.addView(renderChat(::capture, ::closeChat),
                                FrameLayout.LayoutParams(FILL, FILL))
                            layout.visibility = View.VISIBLE
                            button.isSelected = true
                            button.contentDescription = context.getString(R.string.art_close_chat)
                        }
                    }
                    button
                }
                if (selectForNote != null) add(toolbar, button(context.getString(R.string.art_note_reference), R.drawable.ic_paperclip, "outline", 13,
                    description = context.getString(R.string.art_select_reference)) { capture()?.let(selectForNote) }, WRAP, 42, left = 5)
                if (chatButton != null) add(toolbar, chatButton, WRAP, 42, left = 5)
                else if (askVisible != null) add(toolbar, button(context.getString(R.string.art_ask_region), AiMark.icon, "primary", 13,
                    description = context.getString(R.string.art_ask_visible), action = askVisible), WRAP, 42, left = 5)
                add(header, annotationBar(canvas, export = { canvas.persist(); export() }, contextManager = contextManager,
                    askVisible = if (chatButton != null) askVisible else null, script = if (item.type == "web") {
                        (if (run) context.getString(R.string.art_stop_scripts) else context.getString(R.string.art_run_scripts)) to toggle
                    } else null), FILL, WRAP)
                add(root, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1)
                add(root, content, FILL, 0, 1f)
            }
            "link" -> {
                val link = stack().apply { pad(this, 16, 12) }
                add(root, link, FILL, WRAP)
                if (contextManager != null) add(link, button(ui.context.getString(R.string.library_chats), style = "outline",action = contextManager),
                    FILL, 42, bottom = 5)
                add(link, text(item.entry, 14, Palette.muted).apply { setTextIsSelectable(true) }, FILL, WRAP, bottom = 10)
                add(link, button(context.getString(R.string.art_open_link), R.drawable.ic_arrow_right, "primary", action = browser), FILL, 45, bottom = 12)
                add(link, text(context.getString(R.string.art_get_local_copy), 14, Palette.muted))
                add(link, button(context.getString(R.string.art_export_bookmark), R.drawable.ic_upload, "outline", action = export), FILL, 44, top = 10)
            }
        }
        root
    }

    private fun annotationBar(canvas: ArtifactViewport, export: () -> Unit,
                              contextManager: (() -> Unit)?, askVisible: (() -> Unit)?,
                              script: Pair<String, () -> Unit>?): View = with(ui) {
        val bars = stack()
        val strip = row()
        val secondary = row()
        var current = ArtifactInkMode.VIEW
        var lastPreset = ArtifactInkMode.PEN
        val inputPrefs = context.getSharedPreferences("penlens-ink-input", 0)
        val presets = context.getSharedPreferences("penlens-artifact-ink-style-v1", 0)
        fun load(mode: ArtifactInkMode): ArtifactInkStyle {
            val sample = if (mode == ArtifactInkMode.HIGHLIGHT) ArtifactInkStyle.HIGHLIGHT else ArtifactInkStyle.PEN
            return ArtifactInkStyle(presets.getInt("${mode.name}.color", sample.color),
                presets.getFloat("${mode.name}.width", sample.width)).takeIf { it.valid() } ?: sample
        }
        val style = mutableMapOf(ArtifactInkMode.PEN to load(ArtifactInkMode.PEN),
            ArtifactInkMode.HIGHLIGHT to load(ArtifactInkMode.HIGHLIGHT))
        style.forEach { (mode, ink) -> canvas.setInkStyle(mode == ArtifactInkMode.HIGHLIGHT, ink) }
        fun currentStyle() = style.getValue(lastPreset)
        val color = FrameLayout(context).apply {
            isFocusable = true
            isClickable = true
            background = shape(Palette.paper, 9, Palette.border)
        }
        val swatch = View(context)
        color.addView(swatch, FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
        val width = button("", style = "outline", size = 12) {}
        fun updateStyleControls() {
            val styleName = if (lastPreset == ArtifactInkMode.PEN) ui.context.getString(R.string.tool_pen) else ui.context.getString(R.string.tool_highlighter)
            val value = currentStyle()
            swatch.background = shape(value.color, 18, Palette.border)
            color.contentDescription = context.getString(R.string.art_tool_color, styleName)
            width.text = if (value.width % 1f == 0f) "${value.width.toInt()} px" else "${value.width} px"
            width.contentDescription = context.getString(R.string.art_tool_width, styleName, width.text)
        }
        val buttons = linkedMapOf<ArtifactInkMode, android.widget.Button>()
        fun select(mode: ArtifactInkMode) {
            current = mode
            if (mode == ArtifactInkMode.PEN || mode == ArtifactInkMode.HIGHLIGHT) lastPreset = mode
            canvas.setInkMode(mode)
            buttons.forEach { (key, b) ->
                b.isSelected = key == current
                b.background = shape(if (key == current) Palette.active else Palette.paper, 9, Palette.border)
            }
            updateStyleControls()
        }
        fun save(mode: ArtifactInkMode, value: ArtifactInkStyle) {
            style[mode] = value
            presets.edit().putInt("${mode.name}.color", value.color).putFloat("${mode.name}.width", value.width).apply()
            canvas.setInkStyle(mode == ArtifactInkMode.HIGHLIGHT, value)
            select(mode)
        }
        for ((mode, title, icon) in listOf(
            Triple(ArtifactInkMode.VIEW, context.getString(R.string.art_view), R.drawable.ic_book_open),
            Triple(ArtifactInkMode.PEN, ui.context.getString(R.string.tool_pen), R.drawable.ic_pen_line),
            Triple(ArtifactInkMode.HIGHLIGHT, ui.context.getString(R.string.tool_highlighter), R.drawable.ic_highlighter),
            Triple(ArtifactInkMode.ERASE, ui.context.getString(R.string.tool_eraser), R.drawable.ic_eraser)
        )) {
            val tool = button(title, icon, "outline", 13) { select(mode) }
            buttons[mode] = tool
            add(strip, tool, WRAP, 40, right = 5)
        }
        color.setOnClickListener {
            val mode = lastPreset
            val value = style.getValue(mode)
            PenColorPicker.show(context, value.color, onApply = { selected ->
                save(mode, value.copy(color = selected or 0xFF000000.toInt()))
            })
        }
        width.setOnClickListener {
            val mode = lastPreset
            val sizes = if (mode == ArtifactInkMode.PEN) listOf(1f, 1.6f, 2.4f, 4f, 6f, 9f)
                else listOf(6f, 9f, 12f, 16f, 22f, 28f)
            PopupMenu(context, width).apply {
                sizes.forEach { size -> menu.add("${if (size % 1f == 0f) size.toInt().toString() else size.toString()} px")
                    .setOnMenuItemClickListener { save(mode, style.getValue(mode).copy(width = size)); true } }
            }.show()
        }
        add(strip, color, 44, 40, right = 5)
        add(strip, width, WRAP, 40, right = 5)
        add(strip, button("", R.drawable.ic_undo2, "outline", description = context.getString(R.string.art_undo_ink)) { canvas.undoInk() },
            42, 40, right = 5)
        add(strip, button("", R.drawable.ic_redo2, "outline", description = context.getString(R.string.art_redo_ink)) { canvas.redoInk() }, 42, 40)
        for ((mode, title) in listOf(ArtifactInkMode.AREA_ERASE to ui.context.getString(R.string.tool_badge_area), ArtifactInkMode.LASSO to ui.context.getString(R.string.tool_lasso_mac))) {
            val tool = button(title, style = "outline", size = 12) { select(mode) }
            buttons[mode] = tool
            add(secondary, tool, WRAP, 38, right = 5)
        }
        val deleteInk = button(context.getString(R.string.art_delete_selection), style = "outline", size = 12) { canvas.deleteInkSelection() }
        add(secondary, deleteInk, WRAP, 38, right = 5)
        canvas.observeInkSelection { hasSelection ->
            deleteInk.visibility = if (hasSelection) View.VISIBLE else View.GONE
        }
        select(current)
        canvas.onStylusPreset = {
            if (current != ArtifactInkMode.VIEW) select(
                if (lastPreset == ArtifactInkMode.PEN) ArtifactInkMode.HIGHLIGHT else ArtifactInkMode.PEN
            )
        }
        fun fingerLabel() = if (inputPrefs.getBoolean("finger-drawing", false)) context.getString(R.string.art_finger_on) else context.getString(R.string.art_finger_off)
        val finger = button(fingerLabel(), style = "outline", size = 12) {}
        finger.setOnClickListener {
            inputPrefs.edit().putBoolean("finger-drawing", !inputPrefs.getBoolean("finger-drawing", false)).apply()
            finger.text = fingerLabel()
            finger.contentDescription = fingerLabel()
        }
        if (script != null) add(secondary, button(script.first, style = "outline", size = 12,
            action = script.second), WRAP, 38, right = 5)
        if (askVisible != null) add(secondary, button(context.getString(R.string.art_ask_region), AiMark.icon, "outline", 12,
            action = askVisible), WRAP, 38, right = 5)
        add(secondary, finger, WRAP, 38, right = 5)
        add(secondary, button(context.getString(R.string.art_last_ink), R.drawable.ic_history, "outline", 12) {
            select(ArtifactInkMode.VIEW)
            canvas.goToLastInk()
        }, WRAP, 38, right = 5)
        if (contextManager != null) add(secondary, button(ui.context.getString(R.string.library_chats), style = "outline", size = 12,
            action = contextManager), WRAP, 38, right = 5)
        add(secondary, button(context.getString(R.string.art_export_zip), R.drawable.ic_upload, "outline", 12, action = export), WRAP, 38)
        fun scrolling(row: View) = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        add(bars, scrolling(strip), FILL, 44, bottom = 3)
        add(bars, scrolling(secondary), FILL, 41)
        bars
    }
}
