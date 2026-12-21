package kr.penlens.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.LinearLayout
import android.widget.TextView
import kr.penlens.R

internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal const val FILL = ViewGroup.LayoutParams.MATCH_PARENT

internal object Palette {
    @Volatile var dark = false
    val ink get() = if (dark) 0xFFE3E6EC.toInt() else 0xFF1F2330.toInt()
    val muted get() = if (dark) 0xFFA7AFBD.toInt() else 0xFF5B6476.toInt()
    val quiet get() = if (dark) 0xFF8E97A6.toInt() else 0xFF626B79.toInt()
    val bg get() = if (dark) 0xFF15171B.toInt() else 0xFFF8F9FB.toInt()
    val paper get() = if (dark) 0xFF1F2228.toInt() else 0xFFFFFFFF.toInt()
    val rail get() = if (dark) 0xFF1C1F26.toInt() else 0xFFFFFFFF.toInt()
    val canvas get() = if (dark) 0xFF101215.toInt() else 0xFFEDEFF3.toInt()
    val neutral get() = if (dark) 0xFF272B32.toInt() else 0xFFF4F5F8.toInt()
    val border get() = if (dark) 0xFF373C46.toInt() else 0xFFDCE1EA.toInt()
    val accent get() = if (dark) 0xFF93A8F2.toInt() else 0xFF364D9B.toInt()
    val active get() = if (dark) 0xFF283152.toInt() else 0xFFE8EDFC.toInt()
    val danger get() = if (dark) 0xFFF0939B.toInt() else 0xFFA32F3B.toInt()
    val dangerBg get() = if (dark) 0xFF3A2328.toInt() else 0xFFFCEEF0.toInt()
    val dangerBorder get() = if (dark) 0xFF5E343C.toInt() else 0xFFEBC5CA.toInt()
    val ok get() = if (dark) 0xFF7EC99E.toInt() else 0xFF216645.toInt()
    val okBg get() = if (dark) 0xFF1B3025.toInt() else 0xFFEAF5EF.toInt()
    val warn get() = if (dark) 0xFFE5B967.toInt() else 0xFF8A5A14.toInt()
    val warnBg get() = if (dark) 0xFF332919.toInt() else 0xFFFBF4E6.toInt()
    val warnBorder get() = if (dark) 0xFF574525.toInt() else 0xFFE8D5B0.toInt()
    val borderSoft get() = if (dark) 0xFF2C3039.toInt() else 0xFFE7EBF1.toInt()
    val chosen get() = if (dark) 0xFF4A5A8F.toInt() else 0xFFB8C5EB.toInt()
    val toast get() = if (dark) 0xFF3A3F4A.toInt() else 0xFF202431.toInt()
    val pens = intArrayOf(0xFF355888.toInt(), 0xFF242832.toInt(), 0xFFE8BA53.toInt(), 0xFFA45B4E.toInt())

    private fun alpha(color: Int, a: Int) = (color and 0x00FFFFFF) or (a shl 24)
    fun inkA(a: Int) = alpha(ink, a)
    fun accentA(a: Int) = alpha(accent, a)
    fun glass(a: Int) = alpha(paper, a)
    fun toastA(a: Int) = alpha(toast, a)
    fun swatchEdge(color: Int): Int? {
        if ((color ushr 24) < 0x80) return border
        val l = android.graphics.Color.luminance(color)
        return if (dark) (if (l < .08f) 0xFF5A606C.toInt() else null) else if (l > .85f) border else null
    }
}

internal object AiMark {
    @Volatile var toolbarOnly = false
    val icon: Int get() = if (toolbarOnly) 0 else R.drawable.ic_sparkles
}

internal class MenuEntry(val label: String, val icon: Int = 0, val enabled: Boolean = true, val checked: Boolean? = null,
                         val more: Boolean = false, val danger: Boolean = false, val chosen: Boolean = false, val run: () -> Unit)

internal object Motion {
    val easeOut: android.view.animation.Interpolator = android.view.animation.PathInterpolator(0f, 0f, 0.58f, 1f)
    val settle: android.view.animation.Interpolator = android.view.animation.PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    fun ms(duration: Long) = if (android.animation.ValueAnimator.areAnimatorsEnabled()) duration else 0L
}

internal class Ui(val context: Context) {
    fun dp(n: Int) = if (n < 0) n else (n * context.resources.displayMetrics.density + .5f).toInt()
    val wide get() = context.resources.configuration.screenWidthDp >= 900
    val besideChat get() = context.resources.configuration.screenWidthDp >= 700
    fun stack() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    fun pad(view: View, left: Int, top: Int, right: Int = left, bottom: Int = top) =
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom))

    fun shape(fill: Int, radius: Int = 0, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    fun text(text: String, size: Int = 15, color: Int = Palette.ink, bold: Boolean = false) =
        TextView(context).apply {
            this.text = text; textSize = size.toFloat(); setTextColor(color)
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }

    fun add(parent: LinearLayout, child: View, w: Int = WRAP, h: Int = WRAP, weight: Float = 0f,
            left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
        parent.addView(child, LinearLayout.LayoutParams(dp(w), dp(h), weight).apply {
            setMargins(dp(left), dp(top), dp(right), dp(bottom))
        })
    }

    fun gap(parent: LinearLayout, size: Int) {
        if (parent.orientation == LinearLayout.VERTICAL) add(parent, View(context), 1, size)
        else add(parent, View(context), size, 1)
    }

    fun flex(parent: LinearLayout) {
        if (parent.orientation == LinearLayout.VERTICAL) add(parent, View(context), 1, 0, 1f)
        else add(parent, View(context), 0, 1, 1f)
    }

    fun line(parent: LinearLayout) {
        val div = View(context).apply { setBackgroundColor(Palette.border) }
        if (parent.orientation == LinearLayout.VERTICAL) add(parent, div, FILL, 1)
        else add(parent, div, 1, 26, left = 8, right = 8)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun pressable(view: View) = view.setOnTouchListener { v, e ->
        val to = when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> .97f
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> 1f
            else -> null
        }
        if (to != null) v.animate().scaleX(to).scaleY(to).setDuration(Motion.ms(120)).setInterpolator(Motion.easeOut).start()
        false
    }

    fun selectionMark(): android.graphics.drawable.Drawable =
        android.graphics.drawable.LayerDrawable(arrayOf(shape(Palette.accentA(0x0F), 6), shape(Palette.accent, 2))).apply {
            setLayerGravity(1, Gravity.START or Gravity.CENTER_VERTICAL)
            setLayerSize(1, dp(3), dp(20))
        }

    fun moveGrip(label: Int) = iconMark(R.drawable.ic_grip_vertical, Palette.quiet).apply {
        pad(this, 0, 0)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(label)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, v.width, v.height))
        }
    }

    fun iconMark(icon: Int, tint: Int, highlighted: Boolean = false) = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(tint)
        if (highlighted) background = shape(Palette.active, 10)
        pad(this, 9, 9)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun icon(icon: Int, description: String, selected: Boolean = false, tint: Int = Palette.ink,
             action: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        tooltipText = description
        setOnClickListener { action() }
        mark(this, selected, tint)
        stylusHint(this)
    }

    private var hint: PopupWindow? = null
    private var pendingHint: Runnable? = null

    fun stylusHint(view: View) {
        view.setOnHoverListener { v, e ->
            if (e.getToolType(0) != android.view.MotionEvent.TOOL_TYPE_STYLUS) return@setOnHoverListener false
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER -> {
                    v.isHovered = true
                    pendingHint?.let { v.removeCallbacks(it) }
                    val show = Runnable { showHint(v) }
                    pendingHint = show
                    v.postDelayed(show, 320)
                }
                android.view.MotionEvent.ACTION_HOVER_EXIT -> {
                    v.isHovered = false
                    pendingHint?.let { v.removeCallbacks(it) }; pendingHint = null
                    hint?.dismiss(); hint = null
                }
            }
            true
        }
    }

    private fun showHint(anchor: View) {
        val label = anchor.contentDescription?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (!anchor.isAttachedToWindow) return
        hint?.dismiss()
        val view = TextView(context).apply {
            text = label; textSize = 12f; setTextColor(0xFFFFFFFF.toInt())
            background = shape(Palette.toastA(0xE6), 8)
            pad(this, 10, 6)
        }
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        hint = PopupWindow(view, WRAP, WRAP, false).apply {
            isTouchable = false
            elevation = dp(6).toFloat()
            showAsDropDown(anchor, (anchor.width - view.measuredWidth) / 2, dp(4))
        }
    }

    fun mark(view: ImageButton, selected: Boolean, tint: Int = Palette.ink) {
        view.isSelected = selected
        view.imageTintList = ColorStateList.valueOf(if (selected) Palette.accent else tint)
        view.background = RippleDrawable(ColorStateList.valueOf(Palette.accentA(0x24)),
            if (selected) shape(Palette.active, 12) else null, shape(Palette.paper, 12))
    }

    fun popover(anchor: View, content: View, width: Int = WRAP, above: Boolean = false, focusable: Boolean = true,
                radius: Int = 16, padH: Int = 14, padV: Int = 12): PopupWindow {
        val card = android.widget.FrameLayout(context).apply {
            background = shape(Palette.paper, radius, Palette.border)
            elevation = dp(10).toFloat()
            pad(this, padH, padV)
            addView(content)
        }
        return PopupWindow(card, if (width == WRAP) WRAP else dp(width), WRAP, focusable).apply {
            elevation = dp(10).toFloat()
            isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val cardWidth = if (width == WRAP) card.measuredWidth else dp(width)
            val at = IntArray(2).also { anchor.getLocationInWindow(it) }
            val windowWidth = anchor.rootView.width
            val margin = dp(12)
            val left = (at[0] + anchor.width / 2 - cardWidth / 2)
                .coerceAtMost(windowWidth - margin - cardWidth).coerceAtLeast(margin)
            val xoff = left - at[0]
            if (above) showAsDropDown(anchor, xoff, -(anchor.height + card.measuredHeight + dp(6)))
            else showAsDropDown(anchor, xoff, dp(4))
        }
    }

    fun dots(parent: LinearLayout, top: Int = 4, bottom: Int = 4, side: Int = 18) {
        val rule = object : View(context) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Palette.border; strokeWidth = dp(1).toFloat().coerceAtLeast(1.5f)
                pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(2).toFloat(), dp(3).toFloat()), 0f)
            }
            override fun onDraw(canvas: android.graphics.Canvas) {
                canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, paint)
            }
        }
        add(parent, rule, FILL, 3, left = side, top = top, right = side, bottom = bottom)
    }

    fun menuCard(anchor: View, groups: List<List<MenuEntry>>, icons: List<MenuEntry> = emptyList(), width: Int = 272,
                 focusable: Boolean = true, side: Int? = null): PopupWindow {
        val col = stack().apply { pad(this, 0, 6) }
        var window: PopupWindow? = null
        val indent = groups.any { g -> g.any { it.icon != 0 } }
        groups.filter { it.isNotEmpty() }.forEachIndexed { i, group ->
            if (i > 0) dots(col)
            group.forEach { entry ->
                val line = row().apply {
                    pad(this, 20, 0, 16, 0)
                    isEnabled = entry.enabled; alpha = if (entry.enabled) 1f else .4f
                    background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 0))
                    contentDescription = entry.label + if (entry.chosen) context.getString(R.string.ui_selected) else ""
                    setOnClickListener { window?.dismiss(); entry.run() }
                }
                if (entry.icon != 0) add(line, iconMark(entry.icon, if (entry.danger) Palette.danger else Palette.ink).apply { pad(this, 0, 0) }, 21, 21, right = 14)
                else if (indent) add(line, View(context), 21, 1, right = 14)
                add(line, text(entry.label, 15, if (entry.danger) Palette.danger else if (entry.chosen) Palette.accent else Palette.ink, entry.chosen).apply {
                    isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }, 0, 46, 1f)
                if (entry.chosen) add(line, iconMark(R.drawable.ic_check, Palette.accent).apply { pad(this, 0, 0) }, 20, 20)
                if (entry.checked != null) add(line, android.widget.Switch(context).apply {
                    isChecked = entry.checked; isClickable = false; isFocusable = false
                }, WRAP, WRAP)
                if (entry.more) add(line, iconMark(R.drawable.ic_chevron_right, Palette.quiet).apply { pad(this, 0, 0) }, 18, 18)
                add(col, line, FILL, 46)
            }
        }
        val outer = stack()
        val anchorAt = IntArray(2).also { anchor.getLocationInWindow(it) }
        val screenH = context.resources.displayMetrics.heightPixels
        val navBar = anchor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars())?.bottom ?: 0
        val below = screenH - anchorAt[1] - anchor.height - dp(20) - navBar
        val above = anchorAt[1] - dp(28)
        val foot = dp(if (icons.isEmpty()) 0 else 76)
        var room = below - foot
        outer.addView(object : android.widget.ScrollView(context) {
            override fun onMeasure(w: Int, h: Int) =
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(room.coerceAtLeast(dp(140)), View.MeasureSpec.AT_MOST))
        }.apply { isVerticalScrollBarEnabled = true; addView(col) })
        if (icons.isNotEmpty()) {
            val foot = stack()
            dots(foot, 0, 2)
            val bar = row().apply { gravity = Gravity.CENTER }
            icons.forEach { entry ->
                val b = stack().apply {
                    gravity = Gravity.CENTER
                    contentDescription = entry.label
                    isEnabled = entry.enabled; alpha = if (entry.enabled) 1f else .4f
                    background = RippleDrawable(ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 12))
                    setOnClickListener { window?.dismiss(); entry.run() }
                }
                stylusHint(b)
                add(b, iconMark(entry.icon, Palette.ink).apply { pad(this, 0, 0) }, 22, 22, bottom = 5)
                add(b, text(entry.label, 12, Palette.muted).apply {
                    gravity = Gravity.CENTER; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
                }, FILL, WRAP)
                add(bar, b, 0, 60, 1f, left = 2, right = 2)
            }
            add(foot, bar, FILL, 64, left = 6, right = 6, bottom = 6)
            outer.addView(foot)
        }
        val card = android.widget.FrameLayout(context).apply {
            background = shape(Palette.paper, 22, Palette.border)
            elevation = dp(12).toFloat()
            addView(outer)
        }
        val popup = PopupWindow(card, dp(width), WRAP, focusable).apply {
            elevation = dp(12).toFloat(); isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        }
        window = popup
        val right = anchorAt[0] + anchor.width / 2 > context.resources.displayMetrics.widthPixels / 2
        room = Int.MAX_VALUE / 4
        card.measure(View.MeasureSpec.makeMeasureSpec(dp(width), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val want = card.measuredHeight
        val upward = want > below && above > below
        room = (if (upward) above else below) - foot
        card.measure(View.MeasureSpec.makeMeasureSpec(dp(width), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val yoff = if (upward) -(anchor.height + card.measuredHeight + dp(4)) else dp(4)
        popup.showAsDropDown(anchor, 0, yoff, side ?: if (right) Gravity.END else Gravity.START)
        return popup
    }

    fun button(label: String, icon: Int = 0, style: String = "plain", size: Int = 14,
               description: String? = null, alignLeft: Boolean = false, action: () -> Unit) =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = size.toFloat()
            isAllCaps = false
            includeFontPadding = false
            isSingleLine = true
            minHeight = 0; minWidth = 0; minimumHeight = 0; minimumWidth = 0
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            gravity = Gravity.CENTER_VERTICAL or if (alignLeft) Gravity.START else Gravity.CENTER_HORIZONTAL
            val bg = when (style) {
                "primary" -> Palette.accent
                "active" -> Palette.active
                "outline" -> Palette.paper
                "danger" -> Palette.dangerBg
                else -> 0
            }
            val fg = when (style) {
                "primary" -> Palette.paper
                "active" -> Palette.accent
                "danger" -> Palette.danger
                else -> Palette.muted
            }
            setTextColor(fg)
            background = RippleDrawable(
                ColorStateList.valueOf(Palette.accentA(0x24)),
                shape(bg, 10, if (style == "outline") Palette.border else null),
                shape(Palette.paper, 10)
            )
            pad(this, 10, 0)
            if (icon != 0) {
                val symbol = context.getDrawable(icon)!!.mutate().apply {
                    setTint(fg); setBounds(0, 0, dp(19), dp(19))
                }
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesRelative(symbol, null, null, null)
            }
            contentDescription = description
            setOnClickListener { action() }
            pressable(this)
        }
}
