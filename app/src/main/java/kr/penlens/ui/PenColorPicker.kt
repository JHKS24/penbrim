package kr.penlens.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import kr.penlens.R
import kr.penlens.domain.PenColorValues as Values
import kotlin.math.roundToInt

internal object PenColorPicker {
    private const val PREFS = "penlens-color-picker-v1"
    private const val RECENT_KEY = "confirmed-rgb"
    private const val TAB_KEY = "tab"

    private val STANDARD: Array<IntArray> = arrayOf(
        "FFFFFF FFE3E3 FFECDE FFF5DB FFFDDB F0FFE8 E3FCED E3FFFB DBECFF DBE2FF EEDBFF FFE3FE FFE3EE",
        "E6E6E6 FFC9C9 FFDEC4 FFEEBF FFFCBF E7FFD9 CDFADF CCFFF8 BFDEFF BFCCFF E6C9FF FFCFFD FFCCE0",
        "CCCCCC FFA2A1 FFCBA3 FFE699 FFFA99 D8FFC2 B1FACE ADFFF4 99CAFF 99AFFF D5A6FF FFB3FC FFADCD",
        "B3B3B3 FF817D FFB882 FFDC73 FFF873 CAFFAB 94F7BC 8FFFF0 73B7FF 7391FF C685FF FF96FC FF8FBA",
        "999999 FF5959 FFA45E FFD557 FFF64D BEFF99 7DF5AD 78FFED 4DA3FF 4D73FF B56BFF FF78FA FF70A7",
        "808080 FF3636 FF913D FFCB30 FCF519 9EFF66 4EF591 33FFE4 3396FF 335FFF A74FFF FF66FA FF5C9A",
        "666666 FF1212 FF7D1A F7BA00 F7EB00 9CF763 47ED87 31F7DD 0F87FF 1447FF 9933FF FF40F9 FF458C",
        "4D4D4D E81010 EB7317 EBB000 EBDF00 91EB5E 37DE7A 2FEBD2 0071EB 0738EB 8B17FF EB3BE5 ED3B7F",
        "404040 D41111 D96A16 D9A300 D9CE00 86D957 34CF72 2BD9C2 0069D9 002FD9 7500EB D936D3 D92B6E",
        "333333 B80D0D B85A12 B88A00 B8AE00 72B849 2CB05F 23B8A4 0059B8 0028B8 6600CC B82EB3 B8255D",
        "252525 990B0B 994200 997300 999100 5F993D 249150 1E9482 004A99 002199 5200A3 A629A2 9E2050",
        "1A1A1A 6E0808 6E3000 6E4700 6E6800 426B2B 1A693A 146359 00356E 00186E 400080 6E1B6B 7D193E",
        "000000 400404 522300 523600 524E00 2D4A1D 124727 0E4A42 002752 001052 300061 4A1248 5E122F",
    ).map { row -> row.split(' ').map { (it.toInt(16) or 0xFF000000.toInt()) }.toIntArray() }.toTypedArray()

    private val HUES = intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED)

    fun show(context: Context, initialColor: Int, onApply: (Int) -> Unit,
             eyedropper: (((Int) -> Unit) -> Unit)? = null, start: Int = initialColor) {
        val ui = Ui(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val recent = runCatching { Values.decodeRecent(prefs.getString(RECENT_KEY, "").orEmpty()) }.getOrDefault(emptyList())
        val original = Values.opaque(initialColor)
        var rgb = Values.opaque(start)
        var hsv = Values.toHsv(rgb)
        var tab = prefs.getInt(TAB_KEY, 0).coerceIn(0, 1)
        var changing = false

        val screen = context.resources.configuration
        val dialogW = minOf(screen.screenWidthDp - 32, 420)
        val inner = dialogW - 40
        val body = ui.stack().apply { ui.pad(this, 20, 18, 20, 4) }
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; addView(body) }
        val dialog = PenDialog.Builder(context).setView(scroll).setWidth(dialogW).create()

        val tabs = ui.row().apply { background = ui.shape(Palette.neutral, 22); ui.pad(this, 4, 4) }
        ui.add(body, tabs, FILL, 48, bottom = 14)
        val gridH = (inner * 1.04f).roundToInt()
        val content = FrameLayout(context)
        ui.add(body, content, FILL, gridH)
        val grid = SwatchGrid(context, STANDARD)
        content.addView(grid, FrameLayout.LayoutParams(FILL, FILL))
        val custom = ui.stack()
        val field = SpectrumField(context, HUES)
        ui.add(custom, field, FILL, gridH - 56)
        val brightRow = ui.row()
        val bright = BrightnessBar(context)
        ui.add(brightRow, bright, 0, 44, 1f)
        val percent = ui.text("", 15, Palette.muted).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        ui.add(brightRow, percent, 52, 44, left = 10)
        ui.add(custom, brightRow, FILL, 44, top = 12)
        content.addView(custom, FrameLayout.LayoutParams(FILL, FILL))

        val info = ui.row()
        val preview = Preview(context, original)
        ui.add(info, preview, 84, 48)
        fun column(label: String, width: Int, weight: Float): EditText {
            val col = ui.stack().apply { gravity = Gravity.CENTER_HORIZONTAL }
            ui.add(col, ui.text(label, 13, Palette.muted).apply { gravity = Gravity.CENTER }, FILL, 20)
            val edit = EditText(context).apply {
                background = null; setPadding(0, 0, 0, 0); gravity = Gravity.CENTER
                textSize = 17f; setTextColor(Palette.ink); setSingleLine()
                contentDescription = label
                imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                setSelectAllOnFocus(true)
            }
            ui.add(col, edit, FILL, 30)
            ui.add(info, col, width, 52, weight)
            return edit
        }
        val hex = column(context.getString(R.string.picker_hex), 0, 1.5f).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(7))
        }
        val channels = listOf(context.getString(R.string.picker_red), context.getString(R.string.picker_green), context.getString(R.string.picker_blue)).map { name ->
            column(name, 0, 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER; filters = arrayOf(InputFilter.LengthFilter(3)) }
        }
        ui.add(body, info, FILL, 56, top = 16)

        val recentHead = ui.row()
        ui.add(recentHead, ui.text(context.getString(R.string.picker_recent), 15, bold = true), WRAP, 28)
        ui.add(recentHead, DottedLine(context), 0, 28, 1f, left = 12)
        ui.add(body, recentHead, FILL, 28, top = 14)
        val recentRow = ui.row()
        ui.add(body, recentRow, FILL, 56, top = 6)

        lateinit var refresh: (Boolean) -> Unit
        fun take(color: Int, keepHue: Boolean = true) {
            rgb = Values.opaque(color)
            hsv = Values.toHsv(rgb, if (keepHue) hsv.hue else 0f)
            refresh(true)
        }
        fun takeHsv(next: Values.Hsv) { hsv = next; rgb = Values.fromHsv(next); refresh(true) }

        repeat(5) { i ->
            val color = recent.getOrNull(i)
            ui.add(recentRow, RecentDot(context, color).apply {
                contentDescription = if (color != null) context.getString(R.string.picker_recent_hex, Values.hex(color)) else context.getString(R.string.picker_empty)
                if (color != null) setOnClickListener { take(color) }
            }, 0, 52, 1f)
        }
        if (eyedropper != null) ui.add(recentRow, ui.icon(R.drawable.ic_pipette, context.getString(R.string.picker_eyedropper)) {
            dialog.dismiss()
            eyedropper { picked -> show(context, initialColor, onApply, eyedropper, picked) }
        }, 48, 48, left = 4)

        val buttons = ui.row()
        fun action(label: String, run: () -> Unit) = ui.button(label, size = 17) { run() }.apply {
            setTextColor(Palette.ink); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        ui.add(buttons, action(context.getString(R.string.picker_cancel)) { dialog.dismiss() }, 0, 52, 1f)
        ui.add(buttons, View(context).apply { setBackgroundColor(Palette.border) }, 1, 20)
        ui.add(buttons, action(context.getString(R.string.picker_done)) {
            val stored = runCatching { Values.decodeRecent(prefs.getString(RECENT_KEY, "").orEmpty()) }.getOrDefault(recent)
            prefs.edit().putString(RECENT_KEY, Values.encodeRecent(Values.withRecent(rgb, stored))).putInt(TAB_KEY, tab).apply()
            dialog.dismiss()
            onApply(rgb)
        }, 0, 52, 1f)
        ui.add(body, buttons, FILL, 52, top = 10)

        fun paintTabs() {
            tabs.removeAllViews()
            listOf(context.getString(R.string.picker_standard), context.getString(R.string.picker_custom)).forEachIndexed { i, label ->
                val on = i == tab
                ui.add(tabs, ui.button(label, size = 15) { tab = i; paintTabs(); refresh(false) }.apply {
                    background = ui.shape(if (on) Palette.paper else 0, 20, if (on) Palette.border else null)
                    setTextColor(if (on) Palette.ink else Palette.muted)
                    contentDescription = label + if (on) context.getString(R.string.picker_selected) else ""
                }, 0, 40, 1f)
            }
            grid.visibility = if (tab == 0) View.VISIBLE else View.GONE
            custom.visibility = if (tab == 1) View.VISIBLE else View.GONE
        }
        refresh = { writeFields ->
            changing = true
            grid.selected = rgb
            field.hsv = hsv
            bright.hsv = hsv
            percent.text = "${(hsv.value * 100).roundToInt()}%"
            preview.color = rgb
            if (writeFields) {
                val text = "#" + Values.hex(rgb)
                if (hex.text.toString().uppercase() != text) hex.setText(text)
                val (r, g, b) = Values.rgb(rgb)
                listOf(r, g, b).forEachIndexed { i, v -> if (channels[i].text.toString() != v.toString()) channels[i].setText(v.toString()) }
            }
            changing = false
        }
        grid.onPick = { take(it, keepHue = false) }
        field.onChange = { h, s -> takeHsv(hsv.copy(hue = h, saturation = s, value = if (hsv.value < .05f) 1f else hsv.value)) }
        bright.onChange = { v -> takeHsv(hsv.copy(value = v)) }
        hex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (changing) return
                Values.parseHex(s?.toString().orEmpty())?.let { rgb = it; hsv = Values.toHsv(it, hsv.hue); changing = true
                    val (r, g, b) = Values.rgb(it); listOf(r, g, b).forEachIndexed { i, v -> channels[i].setText(v.toString()) }
                    changing = false; refresh(false) }
            }
        })
        channels.forEach { edit ->
            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (changing) return
                    val v = channels.map { it.text.toString().toIntOrNull() }
                    if (v.any { it == null || it !in 0..255 }) return
                    rgb = Values.color(v[0]!!, v[1]!!, v[2]!!); hsv = Values.toHsv(rgb, hsv.hue)
                    changing = true; hex.setText("#" + Values.hex(rgb)); changing = false
                    refresh(false)
                }
            })
        }

        (channels + hex).forEach { edit ->
            edit.setOnFocusChangeListener { _, focused -> if (!focused) refresh(true) }
            edit.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) refresh(true); false }
        }

        paintTabs()
        dialog.setOnShowListener {
            dialog.window?.apply {
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            body.isFocusableInTouchMode = true
            body.requestFocus()
            refresh(true)
        }
        dialog.show()
    }

    private class SwatchGrid(context: Context, private val rows: Array<IntArray>) : View(context) {
        var onPick: (Int) -> Unit = {}
        var selected = 0
            set(value) { field = value; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = Path()
        private val cell = RectF()
        private val d = resources.displayMetrics.density
        init { contentDescription = context.getString(R.string.picker_grid_hint) }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            clip.reset(); clip.addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 10 * d, 10 * d, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            val cw = width / rows[0].size.toFloat(); val ch = height / rows.size.toFloat()
            var lifted: Pair<Int, Int>? = null
            canvas.save(); canvas.clipPath(clip)
            paint.style = Paint.Style.FILL
            for ((r, row) in rows.withIndex()) for ((c, color) in row.withIndex()) {
                paint.color = color
                canvas.drawRect(c * cw, r * ch, (c + 1) * cw + .5f, (r + 1) * ch + .5f, paint)
                if (color == selected && lifted == null) lifted = r to c
            }
            canvas.restore()
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Palette.border
            canvas.drawRoundRect(.5f, .5f, width - .5f, height - .5f, 10 * d, 10 * d, paint)
            lifted?.let { (r, c) ->
                val grow = 3 * d
                cell.set(c * cw - grow, r * ch - grow, (c + 1) * cw + grow, (r + 1) * ch + grow)
                cell.offsetTo(cell.left.coerceIn(0f, width - cell.width()), cell.top.coerceIn(0f, height - cell.height()))
                paint.style = Paint.Style.FILL; paint.color = 0x33000000
                canvas.drawRoundRect(cell.left, cell.top + 2 * d, cell.right, cell.bottom + 2 * d, 7 * d, 7 * d, paint)
                paint.color = rows[r][c]
                canvas.drawRoundRect(cell, 7 * d, 7 * d, paint)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2.5f * d; paint.color = Color.WHITE
                canvas.drawRoundRect(cell, 7 * d, 7 * d, paint)
                paint.strokeWidth = 1f; paint.color = 0x55000000
                canvas.drawRoundRect(cell.left - d, cell.top - d, cell.right + d, cell.bottom + d, 8 * d, 8 * d, paint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); if (event.actionMasked == MotionEvent.ACTION_UP) performClick() }
            }
            val c = (event.x / width * rows[0].size).toInt().coerceIn(0, rows[0].size - 1)
            val r = (event.y / height * rows.size).toInt().coerceIn(0, rows.size - 1)
            val color = rows[r][c]
            if (color != selected) onPick(color)
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private class SpectrumField(context: Context, private val hues: IntArray) : View(context) {
        var onChange: (Float, Float) -> Unit = { _, _ -> }
        var hsv = Values.Hsv(0f, 0f, 1f)
            set(value) { field = value; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()
        private val d = resources.displayMetrics.density
        private var hueShader: Shader? = null
        private var whiteShader: Shader? = null
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val inset = 14 * d
            box.set(inset, inset, w - inset, h - inset)
            hueShader = LinearGradient(box.left, 0f, box.right, 0f, hues, null, Shader.TileMode.CLAMP)
            whiteShader = LinearGradient(0f, box.top, 0f, box.bottom, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP)
        }

        override fun onDraw(canvas: Canvas) {
            val r = 8 * d
            paint.style = Paint.Style.FILL
            paint.shader = hueShader; canvas.drawRoundRect(box, r, r, paint)
            paint.shader = whiteShader; canvas.drawRoundRect(box, r, r, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Palette.border
            canvas.drawRoundRect(box, r, r, paint)
            val x = box.left + hsv.hue / 360f * box.width()
            val y = box.top + hsv.saturation * box.height()
            paint.style = Paint.Style.FILL; paint.color = 0x40000000
            canvas.drawCircle(x, y + d, 14 * d, paint)
            paint.color = Values.fromHsv(hsv.copy(value = 1f))
            canvas.drawCircle(x, y, 13 * d, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 3 * d; paint.color = Color.WHITE
            canvas.drawCircle(x, y, 12 * d, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP -> { parent?.requestDisallowInterceptTouchEvent(false); performClick() }
                MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); return true }
            }
            if (box.width() <= 0f) return true
            onChange(((event.x - box.left) / box.width()).coerceIn(0f, 1f) * 359.9f, ((event.y - box.top) / box.height()).coerceIn(0f, 1f))
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private class BrightnessBar(context: Context) : View(context) {
        var onChange: (Float) -> Unit = {}
        var hsv = Values.Hsv(0f, 0f, 1f)
            set(value) { field = value; contentDescription = context.getString(R.string.picker_brightness, (value.value * 100).roundToInt()); invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val d = resources.displayMetrics.density

        override fun onDraw(canvas: Canvas) {
            val h = 30 * d; val top = (height - h) / 2f
            val left = h / 2f; val right = width - h / 2f
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(left, 0f, right, 0f, Color.BLACK, Values.fromHsv(hsv.copy(value = 1f)), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(0f, top, width.toFloat(), top + h, h / 2f, h / 2f, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Palette.border
            canvas.drawRoundRect(.5f, top + .5f, width - .5f, top + h - .5f, h / 2f, h / 2f, paint)
            val x = left + hsv.value * (right - left)
            paint.style = Paint.Style.FILL; paint.color = 0x40000000
            canvas.drawCircle(x, height / 2f + d, 13 * d, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(x, height / 2f, 12 * d, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP -> { parent?.requestDisallowInterceptTouchEvent(false); performClick() }
                MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); return true }
            }
            val pad = 15 * d
            onChange(((event.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f))
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private class Preview(context: Context, private val before: Int) : View(context) {
        var color = before
            set(value) { field = value; contentDescription = context.getString(R.string.picker_preview, Values.hex(before), Values.hex(value)); invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val d = resources.displayMetrics.density
        private val clip = Path()

        override fun onDraw(canvas: Canvas) {
            val r = 12 * d
            clip.reset(); clip.addRoundRect(RectF(1f, 1f, width - 1f, height - 1f), r, r, Path.Direction.CW)
            canvas.save(); canvas.clipPath(clip)
            paint.style = Paint.Style.FILL
            paint.color = before; canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), paint)
            paint.color = color; canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), paint)
            canvas.restore()
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f; paint.color = Palette.border
            canvas.drawRoundRect(1f, 1f, width - 1f, height - 1f, r, r, paint)
            canvas.drawLine(width / 2f, 1f, width / 2f, height - 1f, paint)
        }
    }

    private class RecentDot(context: Context, private val color: Int?) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val d = resources.displayMetrics.density
        override fun onDraw(canvas: Canvas) {
            val r = minOf(width, height) / 2f - 4 * d
            if (color != null) {
                paint.style = Paint.Style.FILL; paint.color = color
                canvas.drawCircle(width / 2f, height / 2f, r, paint)
            }
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.2f * d; paint.color = Palette.border
            canvas.drawCircle(width / 2f, height / 2f, r, paint)
        }
    }

    private class DottedLine(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFFC3C8D2.toInt()
            val d = context.resources.displayMetrics.density
            strokeWidth = 1.5f * d; pathEffect = DashPathEffect(floatArrayOf(1.5f * d, 4f * d), 0f); strokeCap = Paint.Cap.ROUND
        }
        override fun onDraw(canvas: Canvas) = canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, paint)
    }
}
