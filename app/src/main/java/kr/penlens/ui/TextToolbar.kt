package kr.penlens.ui

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SweepGradient
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.ListKind
import kr.penlens.domain.TEXT_BACKGROUNDS
import kr.penlens.domain.TEXT_SIZES
import kr.penlens.domain.TextAlign
import kr.penlens.domain.TextFormat
import kr.penlens.render.TypedBlockPainter
import kotlin.math.roundToInt

internal class TextToolbar(private val ui: Ui, private val editor: PageTextEditor, private val host: Host) {
    interface Host {
        fun handwriting()
        fun ai(anchor: View)
        fun insertBox()
        fun undo()
        fun redo()
        fun canUndo(): Boolean
        fun canRedo(): Boolean
        fun colorSets(): List<ColorSets.Set>
        fun colorSetIds(): List<Int>
        fun setColorSets(ids: List<Int>)
        fun myColor(): Int
        fun setMyColor(color: Int)
        fun showPopup(popup: PopupWindow?)
        fun dismissPopup()
        fun faceChanged() {}
        fun math() {}
        fun calculator() {}
    }

    private val toggles = mutableMapOf<String, ImageButton>()
    private var colorBar: View? = null
    private var bgBar: View? = null
    private var sizeLabel: TextView? = null
    private var alignIcon: android.widget.ImageView? = null
    private var alignButton: View? = null
    private var undoButton: ImageButton? = null
    private var redoButton: ImageButton? = null
    private var outdentButton: ImageButton? = null
    private var formatButton: View? = null
    private var sizeButton: View? = null

    fun build(upright: Boolean): LinearLayout = with(ui) {
        toggles.clear()
        val strip = if (upright) stack().apply { gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP; pad(this, 0, 8) }
            else row().apply { gravity = Gravity.CENTER; pad(this, 10, 0) }
        fun put(v: View, w: Int = 48) { if (upright) add(strip, v, 46, 44, bottom = 2) else add(strip, v, w, 46, right = 4) }
        fun rule() {
            if (upright) add(strip, View(context).apply { setBackgroundColor(Palette.border) }, 26, 1, top = 6, bottom = 8)
            else add(strip, View(context).apply { setBackgroundColor(Palette.border) }, 1, 26, left = 4, right = 8)
        }
        fun toggle(key: String, symbol: Int, label: String, run: () -> Unit) =
            icon(symbol, label) { run() }.also { toggles[key] = it; put(it) }

        put(icon(R.drawable.ic_handwriting, ui.context.getString(R.string.ui_handwriting_mode)) { host.handwriting() }.apply {
            background = shape(0, 24, Palette.border)
        })
        rule()
        toggle("check", R.drawable.ic_square_check, ui.context.getString(R.string.paper_checklist)) { editor.list(ListKind.CHECK) }
        val color = colorButton(R.drawable.ic_text_color, ui.context.getString(R.string.ui_text_color)) { textColorCard(it) }
        colorBar = color.second; put(color.first)
        val bg = colorButton(R.drawable.ic_text_bg, ui.context.getString(R.string.ui_text_background)) { backgroundCard(it) }
        bgBar = bg.second; put(bg.first)
        val format = dropButton(null, R.drawable.ic_text_format, ui.context.getString(R.string.ui_text_style)) { formatMenu(it) }
        formatButton = format; put(format, 60)
        val sizeText = text("15", 16, Palette.ink).apply { gravity = Gravity.CENTER; minWidth = dp(22) }
        sizeLabel = sizeText
        val size = dropButton(sizeText, 0, ui.context.getString(R.string.text_size)) { sizeList(it) }
        sizeButton = size; put(size, 60)
        val ai = icon(R.drawable.ic_sparkles, ui.context.getString(R.string.ui_note_assist)) {}
        ai.setOnClickListener { host.ai(ai) }
        put(ai)
        undoButton = icon(R.drawable.ic_undo_2, ui.context.getString(R.string.ui_undo)) { if (editor.active) editor.undo() else host.undo() }.also { put(it) }
        redoButton = icon(R.drawable.ic_redo_2, ui.context.getString(R.string.ui_redo)) { if (editor.active) editor.redo() else host.redo() }.also { put(it) }
        rule()
        toggle("bold", R.drawable.ic_bold, ui.context.getString(R.string.ui_bold)) { editor.toggle({ it.bold }, { s, on -> s.copy(bold = on) }) }
        toggle("italic", R.drawable.ic_italic, ui.context.getString(R.string.ui_italic)) { editor.toggle({ it.italic }, { s, on -> s.copy(italic = on) }) }
        toggle("underline", R.drawable.ic_underline, ui.context.getString(R.string.ui_underline)) { editor.toggle({ it.underline }, { s, on -> s.copy(underline = on) }) }
        toggle("strike", R.drawable.ic_strikethrough, ui.context.getString(R.string.ui_strikethrough)) { editor.toggle({ it.strike }, { s, on -> s.copy(strike = on) }) }
        rule()
        toggle("number", R.drawable.ic_list_ordered, ui.context.getString(R.string.ui_numbered_list)) { editor.list(ListKind.NUMBER) }
        toggle("bullet", R.drawable.ic_list_bullet, ui.context.getString(R.string.ui_bulleted_list)) { editor.list(ListKind.BULLET) }
        val align = dropButton(null, R.drawable.ic_align_left, ui.context.getString(R.string.ui_alignment)) { alignCard(it) }
        alignIcon = (align as LinearLayout).getChildAt(0) as android.widget.ImageView
        alignButton = align; put(align, 60)
        put(icon(R.drawable.ic_indent_increase, ui.context.getString(R.string.ui_increase_indent)) { editor.indent(1) })
        outdentButton = icon(R.drawable.ic_indent_decrease, ui.context.getString(R.string.ui_decrease_indent)) { editor.indent(-1) }.also { put(it) }
        rule()
        put(icon(R.drawable.ic_text_box, ui.context.getString(R.string.insert_textbox)) { host.insertBox() })
        put(icon(R.drawable.ic_sigma, ui.context.getString(R.string.math_open)) { host.math() })
        put(icon(R.drawable.ic_calculator, ui.context.getString(R.string.calc_open)) { host.calculator() })
        refresh()
        strip
    }

    fun refresh() {
        val st = editor.state()
        val s = st.style
        fun on(key: String, value: Boolean) { toggles[key]?.let { ui.mark(it, value) } }
        on("bold", s.bold); on("italic", s.italic); on("underline", s.underline); on("strike", s.strike)
        on("check", st.para.list == ListKind.CHECK); on("number", st.para.list == ListKind.NUMBER); on("bullet", st.para.list == ListKind.BULLET)
        colorBar?.background = ui.shape(s.color ?: TypedBlockPainter.INK, 2)
        bgBar?.background = s.background?.let { ui.shape(it, 2, Palette.swatchEdge(it)) }
            ?: ui.shape(0, 2, Palette.border)
        sizeLabel?.text = formatSize(s.size)
        sizeButton?.contentDescription = ui.context.getString(R.string.text_size_description, formatSize(s.size))
        formatButton?.contentDescription = ui.context.getString(R.string.ui_text_style) + (TextFormat.of(s)?.let { ", ${formatLabel(it)}" } ?: "")
        alignIcon?.setImageResource(alignSymbol(st.para.align))
        alignButton?.contentDescription = ui.context.getString(R.string.ui_alignment_2) + alignLabel(st.para.align)
        val canUndo = if (st.editing) st.canUndo else host.canUndo()
        val canRedo = if (st.editing) st.canRedo else host.canRedo()
        undoButton?.let { it.isEnabled = canUndo; it.alpha = if (canUndo) 1f else .35f }
        redoButton?.let { it.isEnabled = canRedo; it.alpha = if (canRedo) 1f else .35f }
        outdentButton?.let { val ok = st.para.indent > 0; it.isEnabled = ok; it.alpha = if (ok) 1f else .35f }
    }

    private fun formatSize(size: Float) = if (size == size.roundToInt().toFloat()) size.roundToInt().toString() else String.format("%.1f", size)

    private fun alignSymbol(a: TextAlign) = when (a) {
        TextAlign.LEFT -> R.drawable.ic_align_left; TextAlign.CENTER -> R.drawable.ic_align_center; TextAlign.RIGHT -> R.drawable.ic_align_right
    }

    private fun alignLabel(a: TextAlign) = when (a) { TextAlign.LEFT -> ui.context.getString(R.string.ui_align_left); TextAlign.CENTER -> ui.context.getString(R.string.ui_center); TextAlign.RIGHT -> ui.context.getString(R.string.ui_align_right) }

    private fun colorButton(symbol: Int, label: String, open: (View) -> Unit): Pair<View, View> = with(ui) {
        val frame = FrameLayout(context).apply {
            contentDescription = label; tooltipText = label
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.accentA(0x24)), null, shape(Palette.paper, 12))
        }
        frame.setOnClickListener { open(frame) }
        frame.addView(iconMark(symbol, Palette.ink).apply { pad(this, 0, 0) }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER).apply { bottomMargin = dp(5) })
        val bar = View(context)
        frame.addView(bar, FrameLayout.LayoutParams(dp(20), dp(4), Gravity.CENTER).apply { topMargin = dp(15) })
        stylusHint(frame)
        frame to bar
    }

    private fun dropButton(label: TextView?, symbol: Int, description: String, open: (View) -> Unit): View = with(ui) {
        val box = row().apply {
            gravity = Gravity.CENTER
            contentDescription = description; tooltipText = description
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.accentA(0x24)), null, shape(Palette.paper, 12))
        }
        box.setOnClickListener { open(box) }
        if (label != null) add(box, label, WRAP, WRAP) else add(box, iconMark(symbol, Palette.ink).apply { pad(this, 0, 0) }, 24, 24)
        add(box, iconMark(R.drawable.ic_caret_down, Palette.ink).apply { pad(this, 0, 0) }, 10, 10, left = 1)
        stylusHint(box)
        box
    }

    private fun textColorCard(anchor: View): Unit = with(ui) {
        host.dismissPopup()
        val col = stack()
        val current = editor.state().style.color ?: DEFAULT_SWATCH
        val sets = colorSetsButton(ui) {
            host.dismissPopup()
            colorSetDialog(ui, host.colorSetIds()) { ids -> host.setColorSets(ids); textColorCard(anchor) }
        }
        cardHead(ui, col, ui.context.getString(R.string.ui_text_color), actions = listOf(sets)) { host.dismissPopup() }
        add(col, colorPages(ui, emptyList(), host.colorSets(), current, host.myColor(),
            pick = { c -> editor.style { it.copy(color = c) }; host.dismissPopup() },
            spectrum = {
                host.dismissPopup()
                PenColorPicker.show(context, current, onApply = { c -> host.setMyColor(c); editor.style { it.copy(color = c) } })
            },
            eyedropper = {}, chooseSets = {}, recentPage = false, checkMark = true), FILL, WRAP, top = 2)
        host.showPopup(popover(anchor, col, 384, focusable = false))
    }

    private fun backgroundCard(anchor: View): Unit = with(ui) {
        host.dismissPopup()
        val col = stack()
        cardHead(ui, col, ui.context.getString(R.string.ui_text_background)) { host.dismissPopup() }
        val current = editor.state().style.background
        val line = row()
        val names = context.resources.getStringArray(R.array.text_background_names)
        TEXT_BACKGROUNDS.forEachIndexed { index, (c, _) ->
            val cell = FrameLayout(context).apply {
                contentDescription = names[index] + if (c == current) ui.context.getString(R.string.ui_selected) else ""
                setOnClickListener { editor.style { it.copy(background = c) }; host.dismissPopup() }
            }
            val face = View(context).apply {
                background = shape(c ?: Color.WHITE, 20, if (c == null) Palette.border else Palette.swatchEdge(c))
            }
            cell.addView(face, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            if (c == current) cell.addView(swatchCheck(ui, c), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            add(line, cell, 0, 40, 1f)
        }
        val spectrum = object : View(context) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val cx = width / 2f; val cy = height / 2f
                p.shader = SweepGradient(cx, cy, intArrayOf(0xFFFF3B30.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(),
                    0xFF32ADE6.toInt(), 0xFF5856D6.toInt(), 0xFFFF2D55.toInt(), 0xFFFF3B30.toInt()), null)
                canvas.drawCircle(cx, cy, dp(13).toFloat(), p)
            }
        }.apply {
            contentDescription = ui.context.getString(R.string.ui_spectrum); tooltipText = ui.context.getString(R.string.ui_spectrum)
            setOnClickListener {
                host.dismissPopup()
                PenColorPicker.show(context, current ?: 0xFFFFF400.toInt(), onApply = { c -> editor.style { it.copy(background = c) } })
            }
        }
        add(line, spectrum, 0, 40, 1f)
        add(col, line, FILL, 44, top = 2)
        host.showPopup(popover(anchor, col, 384, focusable = false))
    }

    private fun formatMenu(anchor: View): Unit = with(ui) {
        host.dismissPopup()
        val now = TextFormat.of(editor.state().style)
        val list = stack().apply { pad(this, 0, 4) }
        TextFormat.entries.forEach { f ->
            val chosen = f == now
            val line = row().apply {
                pad(this, 20, 0, 14, 0)
                contentDescription = formatLabel(f) + if (chosen) ui.context.getString(R.string.ui_selected) else ""
                background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 0))
                setOnClickListener { editor.format(f); host.dismissPopup() }
            }
            val label = text(formatLabel(f), 15, if (chosen) Palette.accent else Palette.ink).apply {
                textSize = f.size * FORMAT_PREVIEW; isSingleLine = true
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF,
                    if (f.bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            add(line, label, 0, WRAP, 1f)
            if (chosen) add(line, iconMark(R.drawable.ic_check, Palette.accent).apply { pad(this, 0, 0) }, 20, 20)
            add(list, line, FILL, 54)
        }
        add(list, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1, top = 4, bottom = 4)
        add(list, text(context.getString(R.string.textbox2_font), 13, Palette.muted).apply { pad(this, 20, 6, 14, 2) }, FILL, WRAP)
        kr.penlens.render.TextFace.Family.entries.forEach { f ->
            val chosen = f == kr.penlens.render.TextFace.family
            val line = row().apply {
                pad(this, 20, 0, 14, 0)
                contentDescription = context.getString(R.string.textbox2_font_named, kr.penlens.render.TextFace.label(f)) + if (chosen) context.getString(R.string.ui_selected) else ""
                background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 0))
                setOnClickListener {
                    host.dismissPopup()
                    if (!chosen) { kr.penlens.render.TextFace.setFamily(context, f); host.faceChanged() }
                }
            }
            add(line, text(kr.penlens.render.TextFace.label(f), 16, if (chosen) Palette.accent else Palette.ink).apply { typeface = f.base; isSingleLine = true }, 0, WRAP, 1f)
            if (chosen) add(line, iconMark(R.drawable.ic_check, Palette.accent).apply { pad(this, 0, 0) }, 20, 20)
            add(list, line, FILL, 48)
        }
        host.showPopup(popover(anchor, list, 220, focusable = false, radius = 24, padH = 0, padV = 6))
    }

    private fun formatLabel(format: TextFormat) = ui.context.getString(when (format) {
        TextFormat.HEADING_1 -> R.string.text_heading_1
        TextFormat.HEADING_2 -> R.string.text_heading_2
        TextFormat.HEADING_3 -> R.string.text_heading_3
        TextFormat.BODY_1 -> R.string.text_body_1
        TextFormat.BODY_2 -> R.string.text_body_2
    })

    private fun sizeList(anchor: View): Unit = with(ui) {
        host.dismissPopup()
        val now = editor.state().style.size
        val list = stack().apply { pad(this, 0, 4) }
        var mark: View? = null
        TEXT_SIZES.forEach { n ->
            val chosen = n.toFloat() == now
            val line = row().apply {
                pad(this, 18, 0, 12, 0)
                contentDescription = "$n" + if (chosen) ui.context.getString(R.string.ui_selected) else ""
                background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 0))
                setOnClickListener { editor.style { it.copy(size = n.toFloat()) }; host.dismissPopup() }
            }
            add(line, text("$n", 16, if (chosen) Palette.accent else Palette.ink, chosen), 0, 44, 1f)
            if (chosen) { add(line, iconMark(R.drawable.ic_check, Palette.accent).apply { pad(this, 0, 0) }, 18, 18); mark = line }
            add(list, line, FILL, 44)
        }
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = true; addView(list) }
        val box = stack()
        box.addView(scroll, LinearLayout.LayoutParams(dp(132), dp(44 * 5 + 8)))
        val start = kr.penlens.render.TextFace.newSize
        val keep = text(if (start == now) context.getString(R.string.textbox2_default_size) else context.getString(R.string.textbox2_make_default), 13,
            if (start == now) Palette.muted else Palette.accent).apply {
            pad(this, 14, 8, 10, 8); maxLines = 2
            contentDescription = if (start == now) context.getString(R.string.textbox2_is_default_desc) else context.getString(R.string.textbox2_make_default_desc, formatSize(now))
            if (start != now) setOnClickListener {
                kr.penlens.render.TextFace.setNewSize(context, now); host.dismissPopup()
                android.widget.Toast.makeText(context, context.getString(R.string.textbox2_default_set, formatSize(now)), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        box.addView(View(context).apply { setBackgroundColor(Palette.border) }, LinearLayout.LayoutParams(dp(132), 1))
        box.addView(keep, LinearLayout.LayoutParams(dp(132), LinearLayout.LayoutParams.WRAP_CONTENT))
        val popup = popover(anchor, box, WRAP, focusable = false)
        mark?.let { m -> scroll.post { scroll.scrollTo(0, (m.top - dp(4)).coerceAtLeast(0)) } }
        host.showPopup(popup)
    }

    private fun alignCard(anchor: View): Unit = with(ui) {
        host.dismissPopup()
        val now = editor.state().para.align
        val line = row()
        TextAlign.entries.forEachIndexed { i, a ->
            val b = icon(alignSymbol(a), alignLabel(a)) { editor.align(a); host.dismissPopup() }
            b.isSelected = a == now
            b.background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Palette.accentA(0x24)),
                if (a == now) shape(Palette.active, 22) else null, shape(Palette.paper, 22))
            if (a == now) b.imageTintList = ColorStateList.valueOf(Palette.accent)
            add(line, b, 44, 44, left = if (i == 0) 0 else 6)
        }
        host.showPopup(popover(anchor, line, WRAP, focusable = false, radius = 30, padH = 8, padV = 6))
    }

    private companion object {
        const val DEFAULT_SWATCH = 0xFF252525.toInt()
        const val FORMAT_PREVIEW = 1.2f
    }
}
