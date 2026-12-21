package kr.penlens.ui

import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kr.penlens.R

internal enum class Tone { OK, WARN, DANGER, NEUTRAL }

internal class SetRow(val view: LinearLayout, val main: LinearLayout, val title: TextView, val desc: TextView)

internal fun Ui.secHead(title: String, sub: String? = null, action: View? = null): LinearLayout {
    val head = row().apply { gravity = Gravity.BOTTOM }
    pad(head, 4, 0)
    val words = stack()
    add(words, text(title, 18, bold = true).apply { gravity = Gravity.START }, FILL, WRAP)
    if (!sub.isNullOrEmpty()) add(words, text(sub, 13, Palette.muted).apply {
        gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f)
    }, FILL, WRAP, top = 5)
    add(head, words, 0, WRAP, 1f)
    if (action != null) add(head, action, WRAP, 36, left = 12)
    return head
}

internal fun Ui.groupBox(radius: Int = 16): LinearLayout = stack().apply {
    background = shape(Palette.paper, radius)
    foreground = shape(0, radius, Palette.border)
    clipToOutline = true
    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    dividerDrawable = hairline()
}

internal fun Ui.hairline(): Drawable = GradientDrawable().apply { setColor(Palette.borderSoft); setSize(dp(1), dp(1)) }

internal fun Ui.rowRipple(): Drawable =
    RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, ColorDrawable(0xFFFFFFFF.toInt()))

internal fun Ui.listRow(title: String, desc: String? = null, right: View? = null, rightWidth: Int = WRAP, rightHeight: Int = WRAP,
                        topAlign: Boolean = false, tag: View? = null, click: (() -> Unit)? = null): SetRow {
    val line = row().apply { gravity = if (topAlign) Gravity.TOP else Gravity.CENTER_VERTICAL; minimumHeight = dp(60) }
    pad(line, 18, 14)
    val main = stack()
    val t = text(title, 15, bold = true).apply { gravity = Gravity.START }
    val d = text(desc.orEmpty(), 13, Palette.muted).apply {
        gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f)
        visibility = if (desc.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
    if (tag == null) add(main, t, FILL, WRAP)
    else add(main, row().also { head -> add(head, t, WRAP, WRAP); add(head, tag, WRAP, 21, left = 8) }, FILL, WRAP)
    add(main, d, FILL, WRAP, top = 4)
    add(line, main, 0, WRAP, 1f)
    if (right != null) add(line, right, rightWidth, rightHeight, left = 14)
    if (click != null) { line.background = rowRipple(); line.setOnClickListener { click() } }
    return SetRow(line, main, t, d)
}

internal fun Ui.switchListRow(title: String, desc: String?, on: Boolean, change: (Boolean) -> Unit): Pair<SetRow, android.widget.Switch> {
    val sw = penSwitch(title, on, change)
    val r = listRow(title, desc, sw)
    r.title.setOnClickListener { sw.toggle() }
    return r to sw
}

internal fun Ui.penSwitch(label: String, on: Boolean, change: (Boolean) -> Unit) = android.widget.Switch(context).apply {
    val checked = intArrayOf(android.R.attr.state_checked)
    trackDrawable = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat(); setSize(dp(48), dp(24))
        color = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(Palette.accent, Palette.border))
    }
    thumbDrawable = LayerDrawable(arrayOf(GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(Palette.paper); setSize(dp(18), dp(18))
    })).apply { setLayerInset(0, dp(3), dp(3), dp(3), dp(3)) }
    trackTintList = null; thumbTintList = null
    switchMinWidth = dp(48)
    showText = false
    text = ""
    isChecked = on
    contentDescription = label
    setOnCheckedChangeListener { _, value -> change(value) }
}

internal fun Ui.statusTag(label: String, tone: Tone, small: Boolean = false): TextView = text("", if (small) 11 else 12).apply {
    paintTag(this, label, tone)
    gravity = Gravity.CENTER
    pad(this, if (small) 8 else 9, 0)
    compoundDrawablePadding = dp(5)
    if (small) minHeight = dp(21)
}

internal fun Ui.paintTag(tag: TextView, label: String, tone: Tone) {
    val (fg, bg) = when (tone) {
        Tone.OK -> Palette.ok to Palette.okBg
        Tone.WARN -> Palette.warn to Palette.warnBg
        Tone.DANGER -> Palette.danger to Palette.dangerBg
        Tone.NEUTRAL -> Palette.muted to Palette.neutral
    }
    val dotColor = if (tone == Tone.NEUTRAL) Palette.quiet else fg
    tag.text = label
    tag.setTextColor(fg)
    tag.background = shape(bg, 999)
    val dot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dotColor); setBounds(0, 0, dp(6), dp(6)) }
    tag.setCompoundDrawablesRelative(dot, null, null, null)
}

internal fun Ui.radioMark(selected: Boolean): View = View(context).apply {
    val ring = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(0); setStroke(dp(2), if (selected) Palette.accent else Palette.quiet)
    }
    background = if (!selected) ring else LayerDrawable(arrayOf(ring,
        GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.accent) })).apply {
        setLayerInset(1, dp(5), dp(5), dp(5), dp(5))
    }
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

internal fun Ui.radioRow(title: String, desc: String?, selected: Boolean, tag: View? = null, spoken: String = title,
                         choose: () -> Unit): SetRow {
    val line = row().apply { gravity = Gravity.TOP; minimumHeight = dp(56) }
    pad(line, 18, 13)
    add(line, radioMark(selected), 18, 18, top = 2, right = 12)
    val main = stack()
    val head = row()
    val t = text(title, 15, bold = true).apply { gravity = Gravity.START }
    add(head, t, WRAP, WRAP)
    if (tag != null) add(head, tag, WRAP, 21, left = 8)
    add(main, head, FILL, WRAP)
    val d = text(desc.orEmpty(), 13, Palette.muted).apply {
        gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f)
        visibility = if (desc.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
    add(main, d, FILL, WRAP, top = 4)
    add(line, main, 0, WRAP, 1f)
    line.background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)),
        if (selected) ColorDrawable(Palette.bg) else null, ColorDrawable(0xFFFFFFFF.toInt()))
    line.contentDescription = spoken + if (selected) context.getString(R.string.ui_selected) else ""
    line.isSelected = selected
    line.setOnClickListener { choose() }
    return SetRow(line, main, t, d)
}

internal fun Ui.segInline(labels: List<String>, selected: Int, spoken: (String) -> String = { it }, choose: (Int) -> Unit): LinearLayout {
    val seg = row().apply { background = shape(Palette.neutral, 9) }
    pad(seg, 3, 3)
    val items = labels.mapIndexed { i, label ->
        text(label, 13, Palette.muted).apply {
            gravity = Gravity.CENTER
            pad(this, 12, 0)
            isClickable = true
        }.also { add(seg, it, WRAP, 30, left = if (i == 0) 0 else 2) }
    }
    fun paint(chosen: Int) = items.forEachIndexed { i, item ->
        val on = i == chosen
        item.background = if (on) shape(Palette.paper, 7) else null
        item.setTextColor(if (on) Palette.accent else Palette.muted)
        item.typeface = android.graphics.Typeface.create(if (on) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        item.contentDescription = spoken(labels[i]) + if (on) context.getString(R.string.ui_selected) else ""
    }
    items.forEachIndexed { i, item -> item.setOnClickListener { paint(i); choose(i) } }
    paint(selected)
    return seg
}

internal fun Ui.provBadge(letters: String, local: Boolean = false, size: Int = 13): TextView =
    text(letters, size, if (local) Palette.accent else Palette.ink, bold = true).apply {
        gravity = Gravity.CENTER
        background = shape(if (local) Palette.active else Palette.neutral, 10, if (local) Palette.chosen else Palette.border)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

internal fun Ui.chevron(): View = iconMark(R.drawable.ic_chevron_down, Palette.quiet).apply { pad(this, 0, 0) }

internal fun Ui.footnote(words: String): TextView = text(words, 13, Palette.quiet).apply {
    gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f); pad(this, 4, 0)
}

internal fun Ui.kvRow(key: String, value: String, mono: Boolean = false): Pair<LinearLayout, TextView> {
    val line = row()
    add(line, text(key, 13, Palette.muted), WRAP, WRAP)
    val v = text(value, if (mono) 12 else 13, Palette.ink, bold = !mono).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        if (mono) typeface = android.graphics.Typeface.MONOSPACE
    }
    add(line, v, 0, WRAP, 1f, left = 12)
    return line to v
}

internal fun Ui.banner(tone: Tone?, title: String?, desc: String?): LinearLayout = stack().apply {
    val (bg, edge, ink) = when (tone) {
        Tone.WARN -> Triple(Palette.warnBg, Palette.warnBorder, Palette.warn)
        Tone.DANGER -> Triple(Palette.dangerBg, Palette.dangerBorder, Palette.danger)
        else -> Triple(Palette.paper, Palette.border, Palette.ink)
    }
    background = shape(bg, 12, edge)
    pad(this, 14, 12)
    if (!title.isNullOrEmpty()) add(this, text(title, 14, ink, bold = true).apply { gravity = Gravity.START }, FILL, WRAP)
    if (!desc.isNullOrEmpty()) add(this, text(desc, 13, Palette.muted).apply {
        gravity = Gravity.START; setLineSpacing(dp(3).toFloat(), 1f)
    }, FILL, WRAP, top = if (title.isNullOrEmpty()) 0 else 6)
}

internal fun Ui.actionRow(leading: List<View>, trailing: List<View> = emptyList()): LinearLayout = row().apply {
    leading.forEachIndexed { i, b -> add(this, b, WRAP, 36, left = if (i == 0) 0 else 8) }
    if (trailing.isNotEmpty()) flex(this)
    trailing.forEachIndexed { i, b -> add(this, b, WRAP, 36, left = if (i == 0) 8 else 8) }
}

internal fun Ui.withChevron(b: android.widget.Button): android.widget.Button = b.apply {
    val arrow = context.getDrawable(R.drawable.ic_chevron_down)!!.mutate().apply { setTint(Palette.muted); setBounds(0, 0, dp(16), dp(16)) }
    setCompoundDrawablesRelative(compoundDrawablesRelative[0], null, arrow, null)
    compoundDrawablePadding = dp(6)
}

internal fun Ui.fieldLook(field: android.widget.EditText) {
    field.background = shape(Palette.paper, 10, Palette.border)
    pad(field, 12, 0)
}

internal fun TextView.collapseWhenEmpty(): TextView = apply {
    visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE }
        override fun afterTextChanged(s: android.text.Editable?) = Unit
    })
}
