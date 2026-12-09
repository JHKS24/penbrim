package kr.penlens.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.hypot

@SuppressLint("ViewConstructor")
internal class GrabFrame(context: Context, private val start: (Float, Float) -> Unit, private val move: (Float, Float) -> Unit,
                         private val end: (Float, Float) -> Unit) : FrameLayout(context) {
    var grips: List<View> = emptyList()
    var tap: (() -> Unit)? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val hold = ViewConfiguration.getLongPressTimeout().toLong()
    private var downX = 0f
    private var downY = 0f
    private var armed = false
    private var moving = false
    private var pressing = false

    private val lift = Runnable {
        if (!armed) return@Runnable
        armed = false; moving = true
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        start(downX, downY)
    }

    private fun begin() {
        moving = true
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        start(downX, downY)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; moving = false; armed = false; pressing = false
                if (tap != null) { pressing = true; return true }
                if (grips.any { inside(it, ev.rawX, ev.rawY) }) { begin(); return true }
                if (clickableAt(this, ev.x, ev.y) == null) { armed = true; postDelayed(lift, hold) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (moving) return true
                if (armed && hypot(ev.rawX - downX, ev.rawY - downY) > slop) { armed = false; removeCallbacks(lift) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                armed = false; removeCallbacks(lift)
                if (moving) { moving = false; end(ev.rawX, ev.rawY) }
            }
        }
        return moving
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX; downY = event.rawY
                if (!moving && tap == null) { armed = true; postDelayed(lift, hold) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressing && !moving && hypot(event.rawX - downX, event.rawY - downY) > slop) { pressing = false; begin() }
                if (armed && hypot(event.rawX - downX, event.rawY - downY) > slop) { armed = false; removeCallbacks(lift) }
                if (moving) move(event.rawX, event.rawY)
            }
            MotionEvent.ACTION_UP -> {
                armed = false; removeCallbacks(lift)
                if (moving) { moving = false; end(event.rawX, event.rawY) }
                else if (pressing) { pressing = false; performClick(); tap?.invoke() }
            }
            MotionEvent.ACTION_CANCEL -> {
                armed = false; pressing = false; removeCallbacks(lift)
                if (moving) { moving = false; end(Float.NaN, Float.NaN) }
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun inside(v: View, rawX: Float, rawY: Float): Boolean {
        if (!v.isShown) return false
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        return rawX >= at[0] && rawX < at[0] + v.width && rawY >= at[1] && rawY < at[1] + v.height
    }

    private fun clickableAt(group: ViewGroup, x: Float, y: Float): View? {
        for (i in group.childCount - 1 downTo 0) {
            val c = group.getChildAt(i)
            if (c.visibility != View.VISIBLE) continue
            val cx = x + group.scrollX - c.left - c.translationX
            val cy = y + group.scrollY - c.top - c.translationY
            if (cx < 0 || cy < 0 || cx >= c.width || cy >= c.height) continue
            if (c is ViewGroup) clickableAt(c, cx, cy)?.let { return it }
            if (c.isClickable || c.isLongClickable) return c
        }
        return null
    }
}

@SuppressLint("ViewConstructor")
internal class DockOverlay(context: Context, private val ui: Ui) : View(context) {
    var area = RectF()
    var sides = true
    var target: Dock? = null
    var ghost = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val band = ui.dp(64).toFloat()

    init { isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun dockAt(x: Float, y: Float): Dock = when {
        y < area.top + band -> Dock.TOP
        y > area.bottom - band -> Dock.BOTTOM
        sides && x < area.left + band -> Dock.LEFT
        sides && x > area.right - band -> Dock.RIGHT
        else -> Dock.FLOAT
    }

    private fun rect(d: Dock): RectF? {
        val m = ui.dp(6).toFloat()
        return when (d) {
            Dock.TOP -> RectF(area.left + m, area.top + m, area.right - m, area.top + ui.dp(52) - m)
            Dock.BOTTOM -> RectF(area.left + m, area.bottom - ui.dp(52) + m, area.right - m, area.bottom - m)
            Dock.LEFT -> if (sides) RectF(area.left + m, area.top + ui.dp(58), area.left + ui.dp(56) - m, area.bottom - ui.dp(58)) else null
            Dock.RIGHT -> if (sides) RectF(area.right - ui.dp(56) + m, area.top + ui.dp(58), area.right - m, area.bottom - ui.dp(58)) else null
            Dock.FLOAT -> null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val r = ui.dp(14).toFloat()
        Dock.entries.forEach { d ->
            val box = rect(d) ?: return@forEach
            val on = d == target
            paint.style = Paint.Style.FILL; paint.color = if (on) Palette.accentA(0x40) else Palette.accentA(0x14)
            canvas.drawRoundRect(box, r, r, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = ui.dp(if (on) 2 else 1).toFloat()
            paint.color = if (on) Palette.accent else Palette.accentA(0x66)
            canvas.drawRoundRect(box, r, r, paint)
        }
        if (!ghost.isEmpty) {
            val upright = ghost.height() > ghost.width()
            val gr = minOf(ghost.width(), ghost.height()) / 2
            paint.style = Paint.Style.FILL; paint.color = 0x33000000
            canvas.drawRoundRect(RectF(ghost).apply { offset(0f, ui.dp(3).toFloat()) }, gr, gr, paint)
            paint.color = Palette.paper; canvas.drawRoundRect(ghost, gr, gr, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = ui.dp(2).toFloat()
            paint.color = if (target == Dock.FLOAT) Palette.accent else Palette.border
            canvas.drawRoundRect(ghost, gr, gr, paint)
            paint.style = Paint.Style.FILL; paint.color = Palette.quiet
            val n = 5
            for (i in 1..n) {
                if (upright) canvas.drawCircle(ghost.centerX(), ghost.top + ghost.height() / (n + 1) * i, ui.dp(4).toFloat(), paint)
                else canvas.drawCircle(ghost.left + ghost.width() / (n + 1) * i, ghost.centerY(), ui.dp(4).toFloat(), paint)
            }
        }
    }
}
