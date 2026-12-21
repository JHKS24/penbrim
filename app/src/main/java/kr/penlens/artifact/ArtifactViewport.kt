package kr.penlens.artifact

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import kr.penlens.R
import kr.penlens.input.StylusClick
import kotlin.math.abs
import kotlin.math.roundToInt

internal class ArtifactViewport(
    context: Context,
    private val content: View,
    private val item: Artifact,
    private val store: ArtifactStore
) : FrameLayout(context) {
    private val original = try { store.notes(item) } catch (_: Exception) { null }
    private var positionX = original?.scrollX ?: 0f
    private var positionY = original?.scrollY ?: 0f
    private var strokes = original?.strokes.orEmpty()
    private var dirty = false
    private var persistenceFailed = false
    private var released = false
    private var restoreUntil = 0L
    private var usedPageReadyGrace = false
    private var lastDomRecovery = 0L
    private var waitingPageReady = content is WebView
    private var holdPosition = original != null && (positionX > 0f || positionY > 0f)
    private val ink = ArtifactInkView(context, strokes, ::coordinates,
        changed = {
            strokes = it
            markDirty()
        },
        limited = { tell(context.getString(R.string.art_ink_full)) })
    private val stylusClick = StylusClick()
    private var stylusContact = false
    var onStylusPreset: (() -> Unit)? = null
    private val saveTask = Runnable { persist() }

    private val recover = object : Runnable {
        override fun run() {
            if (released || !holdPosition) return
            val scale = scale()
            val tx = (positionX * scale).roundToInt()
            val ty = (positionY * scale).roundToInt()
            if (content.width > 0 && content.height > 0 &&
                (abs(content.scrollX - tx) > 2 || abs(content.scrollY - ty) > 2)) {
                content.scrollTo(tx, ty)
                if (content is WebView && content.settings.javaScriptEnabled && !waitingPageReady &&
                    SystemClock.elapsedRealtime() - lastDomRecovery > 420L) {
                    lastDomRecovery = SystemClock.elapsedRealtime()
                    content.evaluateJavascript("window.scrollTo({left:$positionX,top:$positionY,behavior:'instant'})", null)
                }
            }
            ink.invalidate()
            if (SystemClock.elapsedRealtime() < restoreUntil) postDelayed(this, 150)
            else {
                holdPosition = waitingPageReady || abs(content.scrollX - tx) > 2 || abs(content.scrollY - ty) > 2
            }
        }
    }

    init {
        isMotionEventSplittingEnabled = true
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(ink, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content.setOnScrollChangeListener { _, _, _, _, _ ->
            ink.invalidate()
            if (!holdPosition) updatePosition()
        }
        if (original == null) tell(context.getString(R.string.art_ink_unreadable))
        if (holdPosition) resume()
    }

    @Suppress("DEPRECATION")
    private fun scale(): Float = when (content) {
        is WebView -> content.scale.takeIf { it.isFinite() && it > 0f } ?: resources.displayMetrics.density
        else -> resources.displayMetrics.density
    }

    private fun coordinates() = Triple(content.scrollX.toFloat(), content.scrollY.toFloat(), scale())

    private fun updatePosition() {
        val sx = content.scrollX.coerceAtLeast(0) / scale()
        val sy = content.scrollY.coerceAtLeast(0) / scale()
        if (!ArtifactNoteCodec.valid(sx) || !ArtifactNoteCodec.valid(sy)) return
        if (abs(sx - positionX) >= .05f || abs(sy - positionY) >= .05f) {
            positionX = sx
            positionY = sy
            markDirty()
        }
    }

    private fun markDirty() {
        if (original == null || released) return
        dirty = true
        removeCallbacks(saveTask)
        postDelayed(saveTask, 350)
    }

    private fun resume() {
        holdPosition = true
        restoreUntil = SystemClock.elapsedRealtime() + 4_500L
        removeCallbacks(recover)
        post(recover)
    }

    private fun interruptRestore() {
        removeCallbacks(recover)
        holdPosition = false
    }

    fun setInkMode(mode: ArtifactInkMode) {
        if (original != null) ink.mode = mode
    }
    fun setInkStyle(highlighter: Boolean, style: ArtifactInkStyle) {
        if (!style.valid()) return
        if (highlighter) ink.highlightStyle = style else ink.penStyle = style
    }
    fun undoInk() = ink.undo()
    fun redoInk() = ink.redo()
    fun deleteInkSelection() = ink.deleteSelection()
    fun observeInkSelection(listener: (Boolean) -> Unit) {
        ink.onSelectionChanged = listener
        listener(false)
    }
    fun scaleChanged() { ink.invalidate() }

    fun pageReady() {
        waitingPageReady = false
        if (holdPosition && !released && !usedPageReadyGrace) {
            usedPageReadyGrace = true
            resume()
        }
    }

    fun goToLastInk() {
        val location = ink.lastPoint() ?: return tell(context.getString(R.string.art_no_ink))
        positionX = (location.x - content.width / scale() * .38f).coerceAtLeast(0f)
        positionY = (location.y - content.height / scale() * .35f).coerceAtLeast(0f)
        markDirty()
        resume()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) interruptRestore()
        val isPen = (0 until event.pointerCount).any { event.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS }
        if (isPen) {
            stylusContact = true
            stylusClick.observe(stylusButtonHeld(event), touching = true, eventTime = event.eventTime)
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            stylusContact = false
            stylusClick.reset()
        } else if (event.actionMasked == MotionEvent.ACTION_UP ||
            (event.actionMasked == MotionEvent.ACTION_POINTER_UP &&
             event.getToolType(event.actionIndex) == MotionEvent.TOOL_TYPE_STYLUS)) stylusContact = false
        return handled
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS && !stylusContact) stylusClick.reset()
        } else if (observeStylus(event)) return true
        return super.dispatchHoverEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) interruptRestore()
        if (event.actionMasked in setOf(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE) &&
            observeStylus(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            stylusContact = false
            stylusClick.reset()
        }
    }

    private fun observeStylus(event: MotionEvent): Boolean {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return false
        val pressed = when (event.actionMasked) {
            MotionEvent.ACTION_BUTTON_RELEASE -> false
            MotionEvent.ACTION_BUTTON_PRESS -> stylusButtonHeld(event) ||
                event.actionButton and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0
            else -> stylusButtonHeld(event)
        }
        if (stylusClick.observe(pressed, touching = stylusContact, eventTime = event.eventTime)) {
            onStylusPreset?.invoke()
            return true
        }
        return false
    }

    fun persist() {
        removeCallbacks(saveTask)
        if (!holdPosition && !released) updatePosition()
        removeCallbacks(saveTask)
        if (!dirty || original == null) return
        try {
            store.saveNotes(item, ArtifactNotes(positionX, positionY, strokes))
            dirty = false
            persistenceFailed = false
        } catch (_: Exception) {
            if (!persistenceFailed) tell(context.getString(R.string.art_ink_save_failed))
            persistenceFailed = true
        }
    }

    fun release() {
        persist()
        released = true
        onStylusPreset = null
        ink.onSelectionChanged = null
        stylusClick.reset()
        removeCallbacks(recover)
        removeCallbacks(saveTask)
        content.setOnScrollChangeListener(null)
    }

    private fun tell(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

}
