package kr.penlens.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.Region
import kr.penlens.tutor.PageAnchors
import kr.penlens.tutor.Script
import kr.penlens.tutor.Step
import kr.penlens.tutor.TutorAnchors
import kr.penlens.tutor.TutorScript
import kr.penlens.tutor.Target as TutorTarget

@SuppressLint("ViewConstructor")
internal class TutorLayer(private val ui: Ui, private val host: Host) : FrameLayout(ui.context) {
    interface Host {
        fun pageRect(slot: Int): RectF?
        fun reveal(slot: Int, region: Region)
        fun ask(kind: Kind, typed: String, slot: Int?)
        fun slotInView(): Int
        fun stop()
        fun findQuote(slot: Int, line: Region, quote: String, found: (Region?) -> Unit)
        fun remember(text: String, shared: Boolean)
        fun topic(): String
    }

    enum class Kind { EXPLAIN, CHECK, ASK }
    private enum class Mark { TEXT, INK, AREA }

    private val dp1 = ui.dp(1).toFloat()
    private var open = false
    private var bubbleOn = false
    private var folded = false
    private var running = false
    private var session = 0
    private var slot = -1
    private var anchors: PageAnchors? = null
    private var raw = ""
    private var script: Script? = null
    private var index = -1
    private var status: String? = null
    private var note: String? = null
    private val answered = HashSet<Int>()
    private var typingSlot: Int? = null

    private var markRegion: Region? = null
    private var mark = Mark.TEXT
    private var pointerFrom: PointF? = null
    private var pointerTo: PointF? = null
    private var pointerT = 1f
    private var pointerAnim: ValueAnimator? = null

    private val answers = AnswerViews(ui.context, onResize = { post { place() } })
    private val launcher = ui.row()
    private val bar = ui.row()
    private val field = EditText(ui.context)
    private val bubble = ui.stack()
    private var bodyText: TextView? = null
    private val marks = object : View(ui.context) {
        override fun onDraw(canvas: Canvas) = drawMarks(canvas)
    }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    init {
        clipChildren = false
        addView(marks, LayoutParams(FILL, FILL))
        addView(launcher, LayoutParams(WRAP, ui.dp(40), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = ui.dp(16); bottomMargin = ui.dp(16)
        })
        addView(bar, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = ui.dp(16); bottomMargin = ui.dp(16)
        })
        addView(bubble, LayoutParams(ui.dp(360), WRAP, Gravity.TOP or Gravity.START))
        field.apply {
            textSize = 15f; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false }
            setOnFocusChangeListener { _, focused -> if (focused) typingSlot = host.slotInView() }
        }
        bubble.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) post { place() }
        }
        paintChrome()
        place()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        paintChrome()
        if (bubbleOn) paintBubble()
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { place() }
    }

    fun preparing(slot: Int) {
        reset()
        open = true; bubbleOn = true; running = true
        this.slot = slot
        status = context.getString(R.string.tutor_reading)
        hideKeyboard()
        paintBubble(); place()
    }

    fun begin(slot: Int, anchors: PageAnchors, notice: String?) {
        this.slot = slot; this.anchors = anchors; note = notice
        status = context.getString(R.string.tutor_thinking)
        paintBubble(); place()
    }

    fun receive(text: String) {
        if (!running) return
        raw = text
        val before = script
        val next = TutorScript.parse(text, finished = false)
        script = next
        when {
            index < 0 && next.steps.isNotEmpty() -> { status = null; show(0) }
            before == null || before.steps.size != next.steps.size ||
                before.steps.getOrNull(index)?.complete != next.steps.getOrNull(index)?.complete -> { paintBubble(); place() }
            else -> bodyText?.text = next.steps.getOrNull(index)?.body.orEmpty()
        }
    }

    fun finish(failure: String?) {
        if (!running) return
        running = false
        if (raw.isNotEmpty()) script = TutorScript.parse(raw, finished = true)
        val steps = script?.steps.orEmpty()
        status = failure ?: if (steps.isEmpty()) context.getString(R.string.tutor_empty) else null
        if (index < 0 && steps.isNotEmpty()) show(0) else { paintBubble(); place() }
    }

    fun place() {
        launcher.visibility = if (open) View.GONE else View.VISIBLE
        bar.visibility = if (open && !bubbleOn) View.VISIBLE else View.GONE
        bubble.visibility = if (bubbleOn) View.VISIBLE else View.GONE
        marks.invalidate()
        if (width == 0) return
        (bar.layoutParams as LayoutParams).let { p ->
            val w = minOf(ui.dp(640), width - ui.dp(32))
            if (p.width != w) { p.width = w; bar.layoutParams = p }
        }
        if (!bubbleOn) return
        val w = minOf(ui.dp(380), width - ui.dp(24))
        (bubble.layoutParams as LayoutParams).let { p -> if (p.width != w) { p.width = w; bubble.layoutParams = p } }
        val h = bubble.height.takeIf { it > 0 } ?: ui.dp(160)
        val m = ui.dp(12).toFloat()
        val box = markRegion?.let(::onScreen)
        var x = (width - w) / 2f
        var y = height - h - ui.dp(72).toFloat()
        if (box != null) {
            val gap = ui.dp(30)
            y = when {
                box.bottom + gap + h <= height - m -> box.bottom + gap
                box.top - gap - h >= m -> box.top - gap - h
                else -> height - h - m
            }
            x = box.centerX() - w / 2f
        }
        bubble.translationX = x.coerceIn(m, maxOf(m, width - w - m))
        bubble.translationY = y.coerceIn(m, maxOf(m, height - h - m))
    }

    val isOpen get() = open

    fun close() {
        if (running) host.stop()
        reset()
        open = false
        hideKeyboard()
        place()
    }

    fun release() {
        pointerAnim?.cancel()
        answers.release()
    }

    private fun reset() {
        pointerAnim?.cancel()
        session++
        running = false; bubbleOn = false; folded = false
        anchors = null; raw = ""; script = null; index = -1; status = null; note = null
        answered.clear()
        markRegion = null; pointerFrom = null; pointerTo = null
        bodyText = null
    }

    private fun show(i: Int) {
        val steps = script?.steps ?: return
        if (i !in steps.indices) return
        index = i
        val target = target(steps[i])
        if (target != null) {
            markRegion = target.first; mark = target.second
            movePointer(tip(target.first, target.second))
            val page = host.pageRect(slot)
            val box = onScreen(target.first)
            if (page == null || box == null || box.top < 0 || box.bottom > height || box.left < 0 || box.right > width)
                host.reveal(slot, target.first)
            refine(i)
        } else {
            markRegion = null; pointerFrom = null; pointerTo = null
        }
        paintBubble(); place()
    }

    private fun target(step: Step): Pair<Region, Mark>? {
        val a = anchors ?: return null
        return when (val t = step.target) {
            is TutorTarget.Anchor -> {
                val anchor = a.anchor(t.id) ?: return null
                if (anchor.id.startsWith("H")) anchor.region to Mark.INK
                else (t.quote?.let { TutorAnchors.quoteSpan(anchor, it) } ?: anchor.region) to Mark.TEXT
            }
            is TutorTarget.Grid -> a.grid.region(t.from, t.to)?.let { it to Mark.AREA }
            TutorTarget.None -> null
        }
    }

    private fun refine(i: Int) {
        val step = script?.steps?.getOrNull(i) ?: return
        val t = step.target as? TutorTarget.Anchor ?: return
        val quote = t.quote?.takeIf { it.isNotBlank() } ?: return
        val line = anchors?.anchor(t.id)?.takeIf { it.id.startsWith("T") } ?: return
        val asked = session
        host.findQuote(slot, line.region, quote) { found ->
            if (found == null || asked != session || index != i) return@findQuote
            markRegion = found; mark = Mark.TEXT
            movePointer(tip(found, Mark.TEXT))
            place()
        }
    }

    private fun tip(region: Region, kind: Mark) = when (kind) {
        Mark.AREA -> PointF((region.left + region.right) / 2f, (region.top + region.bottom) / 2f)
        else -> PointF(minOf(region.right + .004f, .995f), (region.top + region.bottom) / 2f)
    }

    private fun movePointer(to: PointF) {
        val from = pointerNow() ?: to
        pointerAnim?.cancel()
        pointerFrom = from; pointerTo = to; pointerT = 0f
        pointerAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.ms(350); interpolator = Motion.settle
            addUpdateListener { pointerT = it.animatedValue as Float; marks.invalidate() }
            start()
        }
        if (pointerAnim?.duration == 0L) pointerT = 1f
    }

    private fun pointerNow(): PointF? {
        val to = pointerTo ?: return null
        val from = pointerFrom ?: return to
        return PointF(from.x + (to.x - from.x) * pointerT, from.y + (to.y - from.y) * pointerT)
    }

    private fun onScreen(region: Region): RectF? {
        val r = host.pageRect(slot) ?: return null
        return RectF(r.left + region.left * r.width(), r.top + region.top * r.height(),
            r.left + region.right * r.width(), r.top + region.bottom * r.height())
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arrow = Path()

    private fun drawMarks(c: Canvas) {
        if (!bubbleOn) return
        val page = host.pageRect(slot) ?: return
        markRegion?.let(::onScreen)?.let { box ->
            fill.shader = null
            when (mark) {
                Mark.TEXT -> {
                    box.inset(-3 * dp1, -2 * dp1)
                    fill.color = Palette.accentA(0x24); c.drawRoundRect(box, 4 * dp1, 4 * dp1, fill)
                    fill.color = Palette.accent
                    c.drawRoundRect(box.left, box.bottom - 2.5f * dp1, box.right, box.bottom, dp1, dp1, fill)
                }
                Mark.INK -> {
                    box.inset(-6 * dp1, -6 * dp1)
                    fill.color = Palette.accentA(0x14); c.drawRoundRect(box, 8 * dp1, 8 * dp1, fill)
                    stroke.color = Palette.accent; stroke.strokeWidth = 2 * dp1
                    c.drawRoundRect(box, 8 * dp1, 8 * dp1, stroke)
                }
                Mark.AREA -> {
                    val radius = maxOf(box.width(), box.height()) * .75f + 12 * dp1
                    fill.shader = RadialGradient(box.centerX(), box.centerY(), radius,
                        intArrayOf(Palette.accentA(0x38), Palette.accentA(0x18), Palette.accentA(0)), floatArrayOf(0f, .6f, 1f), Shader.TileMode.CLAMP)
                    c.drawCircle(box.centerX(), box.centerY(), radius, fill)
                    fill.shader = null
                    stroke.color = Palette.accentA(0x70); stroke.strokeWidth = 1.5f * dp1
                    c.drawRoundRect(box, 10 * dp1, 10 * dp1, stroke)
                }
            }
        }
        val p = pointerNow() ?: return
        val x = page.left + p.x * page.width(); val y = page.top + p.y * page.height()
        val s = 1.2f * dp1
        arrow.reset()
        arrow.moveTo(x, y)
        arrow.lineTo(x, y + 19 * s); arrow.lineTo(x + 4.6f * s, y + 14.8f * s); arrow.lineTo(x + 8f * s, y + 22.4f * s)
        arrow.lineTo(x + 11.2f * s, y + 21f * s); arrow.lineTo(x + 7.8f * s, y + 13.6f * s); arrow.lineTo(x + 13.8f * s, y + 13.6f * s)
        arrow.close()
        fill.color = Palette.accent
        fill.setShadowLayer(3 * dp1, 0f, dp1, 0x44000000)
        c.drawPath(arrow, fill)
        fill.clearShadowLayer()
        stroke.color = 0xFFFFFFFF.toInt(); stroke.strokeWidth = 1.5f * dp1; stroke.strokeJoin = Paint.Join.ROUND
        c.drawPath(arrow, stroke)
    }

    private fun card(view: LinearLayout, radius: Int): Unit = with(ui) {
        view.background = shape(Palette.paper, radius, Palette.border)
        view.elevation = dp(6).toFloat()
        view.isClickable = true
    }

    private fun paintChrome(): Unit = with(ui) {
        launcher.removeAllViews()
        card(launcher, 20)
        pad(launcher, 12, 0, 16, 0)
        launcher.contentDescription = context.getString(R.string.tutor_open_desc)
        launcher.setOnClickListener { open = true; place() }
        pressable(launcher)
        add(launcher, ImageView(context).apply {
            setImageResource(R.drawable.ic_graduation_cap)
            imageTintList = android.content.res.ColorStateList.valueOf(Palette.accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, 20, 20, right = 8)
        add(launcher, text(context.getString(R.string.tutor_button), 15, Palette.ink, bold = true), WRAP, WRAP)

        (field.parent as? android.view.ViewGroup)?.removeView(field)
        bar.removeAllViews()
        card(bar, 14)
        pad(bar, 8, 8)
        add(bar, button(context.getString(R.string.tutor_explain), style = "primary") { host.ask(Kind.EXPLAIN, "", pickedSlot()) }, WRAP, 40, right = 6)
        add(bar, button(context.getString(R.string.tutor_check), style = "outline") { host.ask(Kind.CHECK, "", pickedSlot()) }, WRAP, 40, right = 8)
        field.hint = context.getString(R.string.tutor_hint)
        field.setTextColor(Palette.ink); field.setHintTextColor(Palette.quiet)
        field.background = shape(Palette.neutral, 10, Palette.border)
        pad(field, 12, 0)
        add(bar, field, 0, 40, 1f, right = 4)
        add(bar, icon(R.drawable.ic_send, context.getString(R.string.tutor_send), tint = Palette.accent) { sendTyped() }, 44, 44)
        add(bar, icon(R.drawable.ic_x, context.getString(R.string.tutor_close)) { close() }, 44, 44)
    }

    private fun sendTyped() {
        val typed = field.text.toString().trim()
        if (typed.isEmpty()) return
        val slot = pickedSlot()
        field.setText("")
        host.ask(Kind.ASK, typed, slot)
    }

    private fun pickedSlot() = if (field.hasFocus()) typingSlot else null

    private fun hideKeyboard() {
        if (!field.hasFocus()) return
        field.clearFocus()
        (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(field.windowToken, 0)
    }

    private fun paintBubble(): Unit = with(ui) {
        bubble.removeAllViews()
        bodyText = null
        card(bubble, 14)
        pad(bubble, 14, 8, 6, 10)
        val steps = script?.steps.orEmpty()
        val finished = script?.finished == true && !running
        val head = row()
        val step = steps.getOrNull(index)
        val count = if (step != null) context.getString(R.string.tutor_count, index + 1, steps.size) else ""
        add(head, text(count, 13, Palette.muted, bold = true).apply {
            if (step != null) contentDescription = context.getString(R.string.tutor_step_desc, index + 1, steps.size)
        }, WRAP, WRAP)
        flex(head)
        add(head, icon(if (folded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_up,
            context.getString(if (folded) R.string.tutor_unfold else R.string.tutor_fold), tint = Palette.muted) {
            folded = !folded; paintBubble(); place()
        }, 40, 40)
        add(head, icon(R.drawable.ic_x, context.getString(R.string.tutor_done), tint = Palette.muted) { closeBubble() }, 40, 40)
        add(bubble, head, FILL, WRAP)
        if (folded) return@with

        val scroll = CappedScroll()
        val body = stack()
        scroll.addView(body, FrameLayout.LayoutParams(FILL, WRAP))
        when {
            step == null -> add(body, text(status.orEmpty(), 15, Palette.muted).apply { gravity = Gravity.START }, FILL, WRAP, right = 8)
            step.complete -> answers.attach(body, "tutor:$session:$index", step.body.ifBlank { " " }, right = 8)
            else -> {
                val words = text(step.body, 15).apply { gravity = Gravity.START; setLineSpacing(0f, 1.25f); setTextIsSelectable(false) }
                bodyText = words
                add(body, words, FILL, WRAP, right = 8)
            }
        }
        add(bubble, scroll, FILL, WRAP)
        val notes = listOfNotNull(note, status.takeIf { step != null })
        if (notes.isNotEmpty()) add(bubble, text(notes.joinToString("\n"), 13, Palette.quiet).apply { gravity = Gravity.START }, FILL, WRAP, top = 6, right = 8)

        val last = index >= steps.size - 1
        if (step != null || running) {
            val foot = row()
            if (step != null) add(foot, button(context.getString(R.string.tutor_prev), style = "outline") { show(index - 1) }.apply {
                isEnabled = index > 0; alpha = if (index > 0) 1f else .4f
            }, WRAP, 38)
            flex(foot)
            if (running) add(foot, button(context.getString(R.string.tutor_stop), R.drawable.ic_square) { host.stop() }, WRAP, 38, right = if (step != null) 6 else 8)
            if (step != null) {
                if (finished && last) add(foot, button(context.getString(R.string.tutor_done), style = "primary") { closeBubble() }, WRAP, 38, right = 8)
                else add(foot, button(context.getString(R.string.tutor_next), style = "primary") { show(index + 1) }.apply {
                    isEnabled = !last; alpha = if (!last) 1f else .4f
                }, WRAP, 38, right = 8)
            }
            add(bubble, foot, FILL, WRAP, top = 10)
        }

        if (finished && last) proposals()
    }

    private fun proposals(): Unit = with(ui) {
        val topic = host.topic()
        script?.proposals.orEmpty().forEachIndexed { i, proposal ->
            if (i in answered) return@forEachIndexed
            val box = stack().apply { background = shape(Palette.neutral, 10); pad(this, 12, 10, 8, 8) }
            add(box, text(context.getString(R.string.tutor_memo_title), 13, Palette.muted, bold = true), WRAP, WRAP)
            add(box, text(proposal.text, 14).apply { gravity = Gravity.START; setLineSpacing(0f, 1.2f) }, FILL, WRAP, top = 6, right = 4)
            if (topic.isNotBlank() && !proposal.shared)
                add(box, text(context.getString(R.string.tutor_memo_where, topic), 12, Palette.quiet), WRAP, WRAP, top = 4)
            val choices = row()
            val sharedFirst = proposal.shared || topic.isBlank()
            fun save(shared: Boolean) { answered += i; host.remember(proposal.text, shared); paintBubble(); place() }
            if (topic.isNotBlank()) add(choices, button(context.getString(R.string.tutor_memo_topic), style = if (sharedFirst) "outline" else "primary") { save(false) }, WRAP, 36, right = 6)
            add(choices, button(context.getString(R.string.tutor_memo_shared), style = if (sharedFirst) "primary" else "outline") { save(true) }, WRAP, 36, right = 6)
            add(choices, button(context.getString(R.string.tutor_memo_skip)) { answered += i; paintBubble(); place() }, WRAP, 36)
            add(box, choices, FILL, WRAP, top = 8)
            add(bubble, box, FILL, WRAP, top = 10, right = 8)
        }
    }

    private fun closeBubble() {
        if (running) host.stop()
        reset()
        place()
    }

    private inner class CappedScroll : ScrollView(ui.context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = (this@TutorLayer.height * .42f).toInt().coerceIn(ui.dp(120), ui.dp(360))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        }
    }
}

internal interface TutorHost {
    fun on(): Boolean
    fun sees(): Boolean?
    fun ask(ask: TutorAsk, raw: (String) -> Unit, done: (Result<String>) -> Unit)
}

internal class TutorAsk(
    val question: String,
    val picture: android.graphics.Bitmap,
    val anchors: PageAnchors,
    val slot: Int,
    val folder: String,
    val sees: Boolean,
    val stop: java.util.concurrent.CompletableFuture<Unit>,
)
