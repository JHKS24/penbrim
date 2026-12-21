package kr.penlens.ui

import android.annotation.SuppressLint
import android.text.Selection
import android.text.Spannable
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView
import java.text.BreakIterator
import kotlin.math.hypot

@SuppressLint("ClickableViewAccessibility")
internal fun TextView.widenPickOnHold() {
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    var held = false
    var anchorStart = -1
    var anchorEnd = -1
    var picked: Pair<Int, Int>? = null
    val hold = Runnable { held = true; parent?.requestDisallowInterceptTouchEvent(true) }
    setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; held = false; anchorStart = -1; anchorEnd = -1; picked = null
                removeCallbacks(hold)
                postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (!held) {
                    if (hypot(event.x - downX, event.y - downY) > slop) removeCallbacks(hold)
                    return@setOnTouchListener false
                }
                val words = text as? Spannable ?: return@setOnTouchListener false
                if (anchorStart < 0) {
                    if (selectionStart < 0 || selectionStart == selectionEnd) return@setOnTouchListener false
                    anchorStart = minOf(selectionStart, selectionEnd); anchorEnd = maxOf(selectionStart, selectionEnd)
                }
                val (start, end) = wordAt(words, getOffsetForPosition(event.x, event.y))
                picked = if (end <= anchorStart) anchorEnd to start else anchorStart to maxOf(end, anchorEnd)
                picked?.let { (fixed, moving) -> Selection.setSelection(words, fixed, moving) }
                return@setOnTouchListener true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                picked?.let { (fixed, moving) ->
                    post { (text as? Spannable)?.let { if (fixed <= it.length && moving <= it.length) Selection.setSelection(it, fixed, moving) } }
                }
                held = false
            }
        }
        false
    }
}

internal fun wordAt(text: CharSequence, offset: Int): Pair<Int, Int> {
    val length = text.length
    if (length == 0) return 0 to 0
    val at = offset.coerceIn(0, length - 1)
    val words = BreakIterator.getWordInstance().apply { setText(text.toString()) }
    val start = if (words.isBoundary(at)) at else words.preceding(at).coerceAtLeast(0)
    val end = words.following(at).let { if (it == BreakIterator.DONE) length else it }
    return if (text.subSequence(start, end).isBlank()) start to start else start to end
}
