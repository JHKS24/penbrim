package kr.penlens.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
        fun darkPage(): Boolean = false
        fun keeps(): Boolean? = null
        fun setKeeps(keep: Boolean) {}
        fun sealed(): Boolean? = null
        fun finished(record: TutorRecord, pin: Boolean) {}
        fun pinned(slot: Int): List<TutorRecord> = emptyList()
        fun unpin(record: TutorRecord) {}
        fun locate(slot: Int, area: Region, from: String, to: String, said: String, found: (Region) -> Unit) {}
    }

    enum class Kind { EXPLAIN, CHECK, ASK }

    private val dp1 = ui.dp(1).toFloat()
    private var open = false
    private var cardOn = false
    private var running = false
    private var session = 0
    private var slot = -1
    private var kind = Kind.EXPLAIN
    private var question = ""
    private var anchors: PageAnchors? = null
    private var raw = ""
    private var script: Script? = null
    private var index = -1
    private var status: String? = null
    private var note: String? = null
    private val answered = HashSet<Int>()
    private var typingSlot: Int? = null
    private var replaying: TutorRecord? = null
    private var recorded = false
    private var pinnedNow = false
    private var autoPlay = false

    private val places = HashMap<Int, Pair<Region, TutorPointer.Mark>>()
    private val seen = HashSet<Int>()
    private val located = HashSet<Int>()
    private var style = PointerStyle.load(ui.context)
    private var pointerFrom: PointF? = null
    private var pointerTo: PointF? = null
    private var pointerT = 1f
    private var tapT = 1f
    private var pointerAnim: ValueAnimator? = null
    private val advance = Runnable { if (autoPlay && index < (script?.steps?.size ?: 0) - 1) show(index + 1) else { autoPlay = false; paintCard() } }

    private val answers = AnswerViews(ui.context, onResize = { post { card.requestLayout() } })
    private val launcher = android.widget.ImageButton(ui.context)
    private val iconPosition = FloatPosition(launcher, "tutorButton")
    private val bar = ui.stack()
    private val barPosition = FloatPosition(bar, "tutorBar")
    private var showIcon = TutorChoices.showIcon(ui.context)
    private val field = EditText(ui.context)
    private val card = FloatCard(ui, "tutor", startWidth = 380, minWidth = 300, maxShare = .55f)
    private val badge = TextView(ui.context).apply { gravity = Gravity.CENTER; textSize = 12f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val followButton = ui.icon(R.drawable.ic_locate_fixed, ui.context.getString(R.string.tutor_follow), tint = Palette.muted) { card.position.follow(); paintCard() }
    private val pinButton = ui.icon(R.drawable.ic_pin, ui.context.getString(R.string.tutor_pin), tint = Palette.muted) { pin() }
    private val content = ui.stack()
    private var bodyText: TextView? = null
    private val marks: View = object : View(ui.context) {
        override fun onDraw(canvas: Canvas) = drawMarks(canvas)
        override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = taps
        override fun dispatchHoverEvent(e: android.view.MotionEvent): Boolean = taps.hover(e) || super.dispatchHoverEvent(e)
    }

    init {
        clipChildren = false
        addView(marks, LayoutParams(FILL, FILL))
        addView(launcher, LayoutParams(ui.dp(48), ui.dp(48), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = ui.dp(16); bottomMargin = ui.dp(16)
        })
        iconPosition.bind(launcher)
        launcher.setImageResource(R.drawable.ic_graduation_cap)
        launcher.setOnClickListener {
            if (cardOn) card.setFolded(false)
            else { open = true; paintChrome(); place() }
        }
        launcher.setOnLongClickListener {
            ui.menuCard(launcher, listOf(listOf(
                MenuEntry(context.getString(R.string.tutor_hide_icon)) { setIconVisible(false) },
                MenuEntry(context.getString(R.string.tutor_reset_position)) {
                    iconPosition.follow(); barPosition.follow()
                }
            )), width = 210)
            true
        }
        addView(bar, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = ui.dp(16); bottomMargin = ui.dp(16)
        })
        barPosition.autoPlacer = { _, _, w, h ->
            PointF(launcher.x + (launcher.width - w) / 2f, launcher.y + launcher.height - h)
        }
        addView(card, LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
        card.header.addView(badge, 0, LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)).apply { rightMargin = ui.dp(8) })
        ui.add(card.actions, followButton, 40, 40)
        ui.add(card.actions, pinButton, 40, 40)
        card.closable(ui.context.getString(R.string.tutor_done)) { closeCard() }
        card.onFoldChanged = {
            if (card.folded) { removeCallbacks(advance); autoPlay = false }
            else if (cardOn) paintCard()
            place()
        }
        card.position.autoPlacer = { pw, ph, w, h ->
            besideTarget(pw, ph, w, h) ?: PointF((pw - w) / 2f, (ph - h - ui.dp(60)).toFloat())
        }
        card.position.onPlaced = { paintCard() }
        card.position.onChanged = { marks.invalidate() }
        val scroll = ScrollView(ui.context).apply { isVerticalScrollBarEnabled = true; addView(content, FrameLayout.LayoutParams(FILL, WRAP)) }
        ui.pad(content, 14, 2, 10, 4)
        card.body.addView(scroll, FrameLayout.LayoutParams(FILL, WRAP))
        ui.pad(card.footer, 10, 4, 10, 10)
        field.apply {
            textSize = 15f; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false }
            setOnFocusChangeListener { _, focused -> if (focused) typingSlot = host.slotInView() }
        }
        paintChrome()
        place()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        showIcon = TutorChoices.showIcon(context)
        style = PointerStyle.load(context)
        paintChrome()
        card.paint()
        if (cardOn) paintCard()
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (open && (w < ui.dp(500)) != (oldw < ui.dp(500))) paintChrome()
        post { place() }
    }

    fun preparing(slot: Int) {
        recordId = java.util.UUID.randomUUID().toString().replace("-", "")
        reset()
        open = true; cardOn = true; running = true
        this.slot = slot
        status = context.getString(R.string.tutor_reading)
        hideKeyboard()
        paintCard(); place()
    }

    fun begin(slot: Int, anchors: PageAnchors, notice: String?, kind: Kind = Kind.EXPLAIN, question: String = "") {
        this.slot = slot; this.anchors = anchors; note = notice; this.kind = kind; this.question = question
        status = context.getString(R.string.tutor_thinking)
        paintCard(); place()
    }

    fun receive(text: String) {
        if (!running) return
        raw = text
        val before = script
        val next = TutorScript.parse(text, finished = false)
        script = next
        next.steps.indices.forEach { prefetch(it) }
        when {
            index < 0 && next.steps.isNotEmpty() -> { status = null; show(0) }
            before == null || before.steps.size != next.steps.size ||
                before.steps.getOrNull(index)?.complete != next.steps.getOrNull(index)?.complete -> { paintCard(); place() }
            else -> bodyText?.text = next.steps.getOrNull(index)?.body.orEmpty()
        }
    }

    fun finish(failure: String?) {
        if (!running) return
        running = false
        if (raw.isNotEmpty()) script = TutorScript.parse(raw, finished = true)
        val steps = script?.steps.orEmpty()
        status = failure ?: if (steps.isEmpty()) context.getString(R.string.tutor_empty) else null
        if (failure == null && steps.isNotEmpty()) record(pin = false)
        if (index < 0 && steps.isNotEmpty()) show(0) else { paintCard(); place() }
    }

    fun replay(record: TutorRecord) {
        if (running) host.stop()
        reset()
        open = true; cardOn = true
        replaying = record; recorded = true; pinnedNow = record.pinned
        slot = record.slot; kind = record.kind; question = record.question; raw = record.raw
        script = TutorScript.parse(record.raw, finished = true)
        record.steps.forEachIndexed { i, (region, mark) -> if (region != null && mark != null) places[i] = region to mark }
        if (script?.steps.isNullOrEmpty()) { status = context.getString(R.string.tutor_empty); paintCard(); place() } else show(0)
    }

    fun setIconVisible(show: Boolean) {
        showIcon = show
        TutorChoices.setShowIcon(context, show)
        place()
    }

    fun place() {
        launcher.visibility = if (showIcon && (!open || card.folded)) View.VISIBLE else View.INVISIBLE
        bar.visibility = if (open && !cardOn) View.VISIBLE else View.GONE
        card.visibility = if (cardOn && !card.folded) View.VISIBLE else View.GONE
        marks.invalidate()
        if (width == 0) return
        (bar.layoutParams as LayoutParams).let { p ->
            val w = minOf(ui.dp(660), (width - ui.dp(32)).coerceAtLeast(1))
            if (p.width != w) { p.width = w; bar.layoutParams = p }
        }
        if (cardOn) card.position.place()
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
        removeCallbacks(advance)
        answers.release()
    }

    private fun reset() {
        pointerAnim?.cancel()
        removeCallbacks(advance)
        session++
        running = false; cardOn = false; autoPlay = false
        card.setFolded(false)
        launcher.contentDescription = context.getString(R.string.tutor_open_desc)
        anchors = null; raw = ""; script = null; index = -1; status = null; note = null; question = ""
        replaying = null; recorded = false; pinnedNow = false
        answered.clear(); places.clear(); located.clear(); seen.clear()
        pointerFrom = null; pointerTo = null
        bodyText = null
    }

    private fun show(i: Int) {
        val steps = script?.steps ?: return
        if (i !in steps.indices) return
        index = i
        seen.add(i)
        removeCallbacks(advance)
        val target = place(i)
        if (target != null) {
            movePointer(TutorPointer.tip(target.first, target.second, style.shape))
            val box = onScreen(target.first)
            if (host.pageRect(slot) == null || box == null || box.top < 0 || box.bottom > height || box.left < 0 || box.right > width)
                host.reveal(slot, target.first)
            refine(i)
        } else {
            pointerFrom = null; pointerTo = null
        }
        paintCard(); place()
        if (autoPlay) postDelayed(advance, readingTime(steps[i].body))
    }

    private fun readingTime(body: String) = Motion.ms((3500L + body.length * 45L).coerceAtMost(16000L)).coerceAtLeast(1500L)

    private fun place(i: Int): Pair<Region, TutorPointer.Mark>? {
        places[i]?.let { return it }
        if (replaying != null) return null
        val step = script?.steps?.getOrNull(i) ?: return null
        val a = anchors ?: return null
        val found = when (val t = step.target) {
            is TutorTarget.Anchor -> {
                val anchor = a.anchor(t.id) ?: return null
                if (anchor.id.startsWith("H")) anchor.region to TutorPointer.Mark.INK
                else (t.quote?.let { TutorAnchors.quoteSpan(anchor, it) } ?: anchor.region) to TutorPointer.Mark.TEXT
            }
            is TutorTarget.Grid -> a.grid.region(t.from, t.to)?.let { it to TutorPointer.Mark.AREA }
            TutorTarget.None -> null
        }
        if (found != null) places[i] = found
        return found
    }

    private fun refine(i: Int) {
        if (replaying != null) return
        val step = script?.steps?.getOrNull(i) ?: return
        val t = step.target as? TutorTarget.Anchor ?: return
        val quote = t.quote?.takeIf { it.isNotBlank() } ?: return
        val line = anchors?.anchor(t.id)?.takeIf { it.id.startsWith("T") } ?: return
        val asked = session
        host.findQuote(slot, line.region, quote) { found ->
            if (found == null || asked != session) return@findQuote
            places[i] = found to TutorPointer.Mark.TEXT
            if (index == i) { movePointer(TutorPointer.tip(found, TutorPointer.Mark.TEXT, style.shape)); place() }
        }
    }

    private fun prefetch(i: Int) {
        if (replaying != null || i in located) return
        val step = script?.steps?.getOrNull(i)?.takeIf { it.complete } ?: return
        val t = step.target as? TutorTarget.Grid ?: return
        val area = anchors?.grid?.region(t.from, t.to) ?: return
        located += i
        val asked = session
        host.locate(slot, area, t.from, t.to, step.body) { box ->
            if (asked != session) return@locate
            places[i] = box to TutorPointer.Mark.AREA
            if (index == i) { movePointer(TutorPointer.tip(box, TutorPointer.Mark.AREA, style.shape)); place() }
            if (recorded && !running) record(pin = pinnedNow)
        }
    }

    private fun movePointer(to: PointF) {
        val from = pointerNow() ?: to
        pointerAnim?.cancel()
        pointerFrom = from; pointerTo = to; pointerT = 0f; tapT = 1f
        pointerAnim = ValueAnimator.ofFloat(0f, 1.6f).apply {
            duration = Motion.ms(800); interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val v = it.animatedValue as Float
                pointerT = Motion.settle.getInterpolation((v / .7f).coerceIn(0f, 1f))
                tapT = ((v - .7f) / .9f).coerceIn(0f, 1f).let { t -> if (v < .7f) 1f else t }
                marks.invalidate()
            }
            start()
        }
        if (pointerAnim?.duration == 0L) { pointerT = 1f; tapT = 1f }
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

    private fun besideTarget(pw: Int, ph: Int, w: Int, h: Int): PointF? {
        val box = places[index]?.first?.let(::onScreen) ?: return null
        val gap = ui.dp(28).toFloat(); val m = ui.dp(12).toFloat()
        val x = (box.centerX() - w / 2f)
        return when {
            box.bottom + gap + h <= ph - m -> PointF(x, box.bottom + gap)
            box.top - gap - h >= m -> PointF(x, box.top - gap - h)
            box.left - gap - w >= m -> PointF(box.left - gap - w, box.centerY() - h / 2f)
            box.right + gap + w <= pw - m -> PointF(box.right + gap, box.centerY() - h / 2f)
            else -> null
        }
    }

    private fun colorOf(i: Int) = TutorColors.step(i, host.darkPage())

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private class Hit(val rect: RectF, val name: String, val tap: () -> Unit)
    private val hits = ArrayList<Hit>()

    private val taps = TapNodes()

    private inner class TapNodes : AccessibilityNodeProvider() {
        private var focused = -1
        private var hovered = -1
        override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
            if (id == View.NO_ID) return AccessibilityNodeInfo(marks).also { info ->
                marks.onInitializeAccessibilityNodeInfo(info)
                hits.indices.forEach { info.addChild(marks, it) }
            }
            val hit = hits.getOrNull(id) ?: return null
            return AccessibilityNodeInfo(marks, id).apply {
                setParent(marks)
                packageName = context.packageName
                className = android.widget.Button::class.java.name
                contentDescription = hit.name
                isEnabled = true; isClickable = true; isFocusable = true; isVisibleToUser = true
                isAccessibilityFocused = focused == id
                addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                addAction(if (focused == id) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                          else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
                val at = IntArray(2).also { marks.getLocationOnScreen(it) }
                setBoundsInScreen(android.graphics.Rect().also { hit.rect.roundOut(it); it.offset(at[0], at[1]) })
            }
        }
        override fun performAction(id: Int, action: Int, arguments: android.os.Bundle?): Boolean {
            if (id == View.NO_ID) return marks.performAccessibilityAction(action, arguments)
            val hit = hits.getOrNull(id) ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> { hit.tap(); send(id, AccessibilityEvent.TYPE_VIEW_CLICKED); true }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (focused != id) { focused = id; marks.invalidate(); send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) }; true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    if (focused == id) { focused = -1; send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) }; true
                }
                else -> false
            }
        }
        fun hover(e: android.view.MotionEvent): Boolean {
            if (context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled != true) return false
            val id = when (e.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER, android.view.MotionEvent.ACTION_HOVER_MOVE -> hits.indexOfLast { it.rect.contains(e.x, e.y) }
                else -> -1
            }
            if (id != hovered) {
                if (hovered >= 0) send(hovered, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                hovered = id
                if (id >= 0) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            }
            return id >= 0
        }
        private fun send(id: Int, type: Int) {
            val event = AccessibilityEvent(type).apply {
                setSource(marks, id); packageName = context.packageName
                className = android.widget.Button::class.java.name; contentDescription = hits.getOrNull(id)?.name
            }
            marks.parent?.requestSendAccessibilityEvent(marks, event)
        }
    }

    private fun drawMarks(c: Canvas) {
        hits.clear()
        drawTabs(c)
        if (!cardOn || card.folded) return
        val page = host.pageRect(slot) ?: return
        seen.sorted().forEach { i -> if (i != index) places[i]?.let { (region, kind) -> drawMark(c, region, kind, i, faint = true) } }
        places[index]?.let { (region, kind) -> drawMark(c, region, kind, index, faint = false) }
        val p = pointerNow() ?: return
        val x = page.left + p.x * page.width(); val y = page.top + p.y * page.height()
        TutorPointer.draw(c, style.shape, x, y, style.colorFor(colorOf(index)), dp1, style.size, tapT, context, style.hotX, style.hotY)
    }

    private fun drawMark(c: Canvas, region: Region, kind: TutorPointer.Mark, i: Int, faint: Boolean) {
        val box = onScreen(region) ?: return
        val color = colorOf(i)
        fill.shader = null
        val a = if (faint) .45f else 1f
        when (kind) {
            TutorPointer.Mark.TEXT -> {
                box.inset(-3 * dp1, -2 * dp1)
                if (!faint) { fill.color = TutorColors.alpha(color, 0x26); c.drawRoundRect(box, 4 * dp1, 4 * dp1, fill) }
                fill.color = TutorColors.alpha(color, (255 * a).toInt())
                c.drawRoundRect(box.left, box.bottom - 2.5f * dp1, box.right, box.bottom, dp1, dp1, fill)
            }
            TutorPointer.Mark.INK -> {
                box.inset(-6 * dp1, -6 * dp1)
                if (!faint) { fill.color = TutorColors.alpha(color, 0x16); c.drawRoundRect(box, 8 * dp1, 8 * dp1, fill) }
                stroke.color = TutorColors.alpha(color, (255 * a).toInt()); stroke.strokeWidth = (if (faint) 1.2f else 2f) * dp1
                c.drawRoundRect(box, 8 * dp1, 8 * dp1, stroke)
            }
            TutorPointer.Mark.AREA -> {
                if (!faint) {
                    val radius = maxOf(box.width(), box.height()) * .75f + 12 * dp1
                    fill.shader = RadialGradient(box.centerX(), box.centerY(), radius,
                        intArrayOf(TutorColors.alpha(color, 0x38), TutorColors.alpha(color, 0x16), TutorColors.alpha(color, 0)), floatArrayOf(0f, .6f, 1f), Shader.TileMode.CLAMP)
                    c.drawCircle(box.centerX(), box.centerY(), radius, fill)
                    fill.shader = null
                }
                stroke.color = TutorColors.alpha(color, if (faint) 0x60 else 0x90); stroke.strokeWidth = 1.5f * dp1
                c.drawRoundRect(box, 10 * dp1, 10 * dp1, stroke)
            }
        }
        if (!faint) return
        val r = 9 * dp1
        val cx = box.left - r - 2 * dp1; val cy = box.top + minOf(box.height() / 2f, r + 2 * dp1)
        fill.color = TutorColors.alpha(color, 0xCC); c.drawCircle(cx, cy, r, fill)
        label.color = 0xFFFFFFFF.toInt(); label.textSize = 11 * dp1
        c.drawText((i + 1).toString(), cx, cy - (label.descent() + label.ascent()) / 2f, label)
        hits += Hit(RectF(cx - r - 6 * dp1, cy - r - 6 * dp1, cx + r + 6 * dp1, cy + r + 6 * dp1), context.getString(R.string.tutor_step_show, i + 1)) { show(i) }
    }

    private fun drawTabs(c: Canvas) {
        if (tabSlots.isEmpty()) return
        tabSlots.forEach { (s, records) ->
            val page = host.pageRect(s) ?: return@forEach
            records.forEachIndexed { k, record ->
                val y0 = record.steps.firstNotNullOfOrNull { it.first }?.top ?: (.08f + k * .06f)
                val h = 30 * dp1; val w = 26 * dp1
                val top = (page.top + y0 * page.height() + k * 4 * dp1).coerceIn(page.top, page.bottom - h)
                val tab = RectF(page.left - w, top, page.left + 2 * dp1, top + h)
                if (tab.bottom < 0 || tab.top > height) return@forEachIndexed
                fill.color = Palette.paper; fill.setShadowLayer(3 * dp1, 0f, dp1, 0x33000000)
                c.drawRoundRect(tab, 8 * dp1, 8 * dp1, fill); fill.clearShadowLayer()
                stroke.color = Palette.border; stroke.strokeWidth = dp1; c.drawRoundRect(tab, 8 * dp1, 8 * dp1, stroke)
                cap?.let { d ->
                    val sz = (16 * dp1).toInt()
                    val l = (tab.centerX() - sz / 2f - dp1).toInt(); val t = (tab.centerY() - sz / 2f).toInt()
                    d.setBounds(l, t, l + sz, t + sz); d.setTint(colorOf(0)); d.draw(c)
                }
                hits += Hit(RectF(tab).apply { inset(-4 * dp1, -2 * dp1) }, context.getString(R.string.tutor_tab_open)) { replay(record) }
            }
        }
    }

    private val cap = context.getDrawable(R.drawable.ic_graduation_cap)?.mutate()
    private var tabSlots: Map<Int, List<TutorRecord>> = emptyMap()

    fun pagesInView(slots: Collection<Int>) {
        tabSlots = slots.associateWith { host.pinned(it) }.filterValues { it.isNotEmpty() }
        marks.invalidate()
    }

    private var pressed: (() -> Unit)? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                pressed = hits.lastOrNull { it.rect.contains(e.x, e.y) }?.tap
                return pressed != null
            }
            android.view.MotionEvent.ACTION_UP -> { pressed?.invoke(); pressed = null; return true }
            android.view.MotionEvent.ACTION_CANCEL -> pressed = null
        }
        return pressed != null
    }

    private fun record(pin: Boolean) {
        val steps = script?.steps.orEmpty()
        if (steps.isEmpty()) return
        val id = replaying?.id ?: recordId
        val record = TutorRecord(id, replaying?.at ?: System.currentTimeMillis(), slot, kind, question, raw,
            steps.indices.map { i -> place(i).let { it?.first to it?.second } }, pin)
        recorded = true
        host.finished(record, pin)
        if (pin) pagesInView(tabSlots.keys + slot)
    }

    val sessionId: String get() = recordId
    private var recordId = java.util.UUID.randomUUID().toString().replace("-", "")

    private fun pin() {
        if (script?.steps.isNullOrEmpty()) return
        if (host.keeps() != true) { askKeep { pin() }; return }
        val record = replaying
        if (pinnedNow && record != null) { host.unpin(record); pinnedNow = false; pagesInView(tabSlots.keys); paintCard(); return }
        pinnedNow = true
        record(pin = true)
        Toast.makeText(context, context.getString(R.string.tutor_pinned), Toast.LENGTH_SHORT).show()
        paintCard()
    }

    private fun askKeep(then: (() -> Unit)? = null) {
        val where = when (host.sealed()) {
            true -> R.string.tutor_keep_sealed
            false -> R.string.tutor_keep_local
            null -> R.string.tutor_keep_device
        }
        PenDialog.Builder(context).setTitle(context.getString(R.string.tutor_keep_title))
            .setMessage(context.getString(R.string.tutor_keep_body) + "\n\n" + context.getString(where))
            .setPositiveButton(context.getString(R.string.tutor_keep_yes)) { _, _ ->
                host.setKeeps(true)
                if (!running && script?.steps?.isNotEmpty() == true && replaying == null) record(pin = false)
                then?.invoke(); paintCard()
            }
            .setNegativeButton(context.getString(R.string.tutor_keep_no)) { _, _ -> host.setKeeps(false); paintCard() }
            .show()
    }

    private fun chip(view: LinearLayout, radius: Int): Unit = with(ui) {
        view.background = shape(Palette.paper, radius, Palette.border)
        view.elevation = dp(6).toFloat()
        view.isClickable = true
    }

    private fun paintChrome(): Unit = with(ui) {
        launcher.background = shape(Palette.paper, 24, Palette.border)
        launcher.elevation = dp(6).toFloat()
        launcher.imageTintList = android.content.res.ColorStateList.valueOf(Palette.accent)
        launcher.contentDescription = context.getString(R.string.tutor_open_desc)

        val focused = field.hasFocus()
        (field.parent as? android.view.ViewGroup)?.removeView(field)
        bar.removeAllViews()
        bar.background = null; bar.elevation = 0f
        if (TutorChoices.picture(context) == null) {
            val ask = stack()
            chip(ask, 14)
            pad(ask, 14, 10, 10, 10)
            add(ask, text(context.getString(R.string.tutor_picture_ask), 14, Palette.ink), FILL, WRAP)
            val choices = row()
            TutorChoices.PICTURES.forEach { value ->
                add(choices, button(TutorChoices.pictureName(context, value), style = "outline", size = 13) {
                    TutorChoices.setPicture(context, value); paintChrome(); place()
                }, WRAP, 36, right = 6)
            }
            add(ask, HorizontalScrollView(context).apply { addView(choices) }, FILL, WRAP, top = 8)
            add(bar, ask, FILL, WRAP, bottom = 8)
        }
        val compact = width < dp(500)
        val panel = stack()
        chip(panel, 14)
        pad(panel, 8, 8)
        val line = row()
        add(panel, line, FILL, WRAP)
        add(line, moveGrip(R.string.tutor_move).also(barPosition::bind), 32, 44, right = 4)
        add(line, button(context.getString(R.string.tutor_explain), style = "primary") { host.ask(Kind.EXPLAIN, "", pickedSlot()) }, WRAP, 40, right = 6)
        add(line, button(context.getString(R.string.tutor_check), style = "outline") { host.ask(Kind.CHECK, "", pickedSlot()) }, WRAP, 40, right = 8)
        field.hint = context.getString(R.string.tutor_hint)
        field.setTextColor(Palette.ink); field.setHintTextColor(Palette.quiet)
        field.background = shape(Palette.neutral, 10, Palette.border)
        pad(field, 12, 0)
        val input = if (compact) {
            flex(line)
            row().also { add(panel, it, FILL, WRAP, top = 4) }
        } else line
        add(input, field, 0, 40, 1f, right = 4)
        add(input, icon(R.drawable.ic_send, context.getString(R.string.tutor_send), tint = Palette.accent) { sendTyped() }, 44, 44)
        add(line, icon(R.drawable.ic_x, context.getString(R.string.tutor_close)) { close() }, 44, 44)
        add(bar, panel, FILL, WRAP)
        if (focused) field.requestFocus()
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

    private fun paintCard(): Unit = with(ui) {
        content.removeAllViews(); card.footer.removeAllViews()
        bodyText = null
        val steps = script?.steps.orEmpty()
        val finished = script?.finished == true && !running
        val step = steps.getOrNull(index)
        val color = colorOf(index.coerceAtLeast(0))
        badge.visibility = if (step != null) View.VISIBLE else View.GONE
        badge.text = (index + 1).toString(); badge.setTextColor(0xFFFFFFFF.toInt()); badge.background = shape(color, 11)
        card.title.text = when {
            step != null -> context.getString(R.string.tutor_count, index + 1, steps.size)
            else -> context.getString(R.string.tutor_title)
        }
        card.title.contentDescription = if (step != null) context.getString(R.string.tutor_step_desc, index + 1, steps.size) else null
        launcher.contentDescription = if (step != null) context.getString(R.string.tutor_pill, index + 1, steps.size) else context.getString(R.string.tutor_unfold)
        followButton.visibility = if (card.position.placed) View.VISIBLE else View.GONE
        pinButton.visibility = if (step != null && finished) View.VISIBLE else View.GONE
        mark(pinButton, pinnedNow, Palette.muted)
        pinButton.contentDescription = context.getString(if (pinnedNow) R.string.tutor_unpin else R.string.tutor_pin)
        pinButton.tooltipText = pinButton.contentDescription

        when {
            step == null -> {
                add(content, text(status.orEmpty(), 15, Palette.muted).apply { gravity = Gravity.START }, FILL, WRAP, top = 2, bottom = 6)
                val plain = if (finished && raw.isNotBlank()) kr.penlens.tutor.TutorScript.plain(raw) else ""
                if (plain.isNotBlank()) answers.attach(content, "tutor:$session:plain", plain)
            }
            step.complete -> answers.attach(content, "tutor:$session:$index", step.body.ifBlank { " " })
            else -> {
                val words = text(step.body, 15).apply { gravity = Gravity.START; setLineSpacing(0f, 1.25f); setTextIsSelectable(false) }
                bodyText = words
                add(content, words, FILL, WRAP)
            }
        }
        val notes = listOfNotNull(note, status.takeIf { step != null })
        if (notes.isNotEmpty()) add(content, text(notes.joinToString("\n"), 13, Palette.quiet).apply { gravity = Gravity.START }, FILL, WRAP, top = 6)

        val last = index >= steps.size - 1
        if (step != null || running) {
            val foot = row()
            if (step != null) add(foot, button(context.getString(R.string.tutor_prev), style = "outline") { autoPlay = false; show(index - 1) }.apply {
                isEnabled = index > 0; alpha = if (index > 0) 1f else .4f
            }, WRAP, 38)
            flex(foot)
            if (running) add(foot, button(context.getString(R.string.tutor_stop)) { host.stop() }, WRAP, 38, right = 6)
            if (step != null && !last && finished) add(foot, icon(if (autoPlay) R.drawable.ic_pause else R.drawable.ic_play,
                context.getString(if (autoPlay) R.string.tutor_auto_stop else R.string.tutor_auto), tint = Palette.muted) {
                autoPlay = !autoPlay
                removeCallbacks(advance)
                if (autoPlay) postDelayed(advance, readingTime(step.body))
                paintCard()
            }, 40, 38, right = 4)
            if (step != null) {
                if (finished && last) add(foot, button(context.getString(R.string.tutor_done), style = "primary") { closeCard() }, WRAP, 38)
                else add(foot, button(context.getString(R.string.tutor_next), style = "primary") { autoPlay = false; show(index + 1) }.apply {
                    isEnabled = !last; alpha = if (!last) 1f else .4f
                }, WRAP, 38)
            }
            add(card.footer, foot, FILL, WRAP)
        }
        if (finished && last && replaying == null) {
            proposals()
            if (host.keeps() == null) keepQuestion()
        }
        card.requestLayout()
    }

    private fun keepQuestion(): Unit = with(ui) {
        val box = stack().apply { background = shape(Palette.neutral, 10); pad(this, 12, 10, 8, 8) }
        add(box, text(context.getString(R.string.tutor_keep_title), 13, Palette.muted, bold = true), WRAP, WRAP)
        val where = when (host.sealed()) { true -> R.string.tutor_keep_sealed; false -> R.string.tutor_keep_local; null -> R.string.tutor_keep_device }
        add(box, text(context.getString(where), 13, Palette.muted).apply { gravity = Gravity.START }, FILL, WRAP, top = 4)
        val choices = row()
        add(choices, button(context.getString(R.string.tutor_keep_yes), style = "primary") {
            host.setKeeps(true); record(pin = false); paintCard()
        }, WRAP, 36, right = 6)
        add(choices, button(context.getString(R.string.tutor_keep_no)) { host.setKeeps(false); paintCard() }, WRAP, 36)
        add(box, choices, FILL, WRAP, top = 8)
        add(content, box, FILL, WRAP, top = 10, bottom = 4)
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
            fun save(shared: Boolean) { answered += i; host.remember(proposal.text, shared); paintCard() }
            if (topic.isNotBlank()) add(choices, button(context.getString(R.string.tutor_memo_topic), style = if (sharedFirst) "outline" else "primary") { save(false) }, WRAP, 36, right = 6)
            add(choices, button(context.getString(R.string.tutor_memo_shared), style = if (sharedFirst) "primary" else "outline") { save(true) }, WRAP, 36, right = 6)
            add(choices, button(context.getString(R.string.tutor_memo_skip)) { answered += i; paintCard() }, WRAP, 36)
            add(box, choices, FILL, WRAP, top = 8)
            add(content, box, FILL, WRAP, top = 10)
        }
    }

    private fun closeCard() {
        if (running) host.stop()
        reset()
        recordId = java.util.UUID.randomUUID().toString().replace("-", "")
        place()
    }
}

internal class TutorRecord(
    val id: String,
    val at: Long,
    val slot: Int,
    val kind: TutorLayer.Kind,
    val question: String,
    val raw: String,
    val steps: List<Pair<Region?, TutorPointer.Mark?>>,
    val pinned: Boolean,
)

internal interface TutorHost {
    fun on(): Boolean
    fun sees(): Boolean?
    fun ask(ask: TutorAsk, raw: (String) -> Unit, done: (Result<String>) -> Unit)
    fun by(): String
    fun locates(): Boolean
    fun locate(pictureJpeg: String, area: String, said: String, done: (String?) -> Unit)
    fun sealed(): Boolean?
    fun logs(): kr.penlens.tutor.TutorLogStore
    fun lectures(): kr.penlens.tutor.LectureTextStore
}

internal class TutorAsk(
    val question: String,
    val picture: android.graphics.Bitmap,
    val anchors: PageAnchors,
    val slot: Int,
    val folder: String,
    val sees: Boolean,
    val stop: java.util.concurrent.CompletableFuture<Unit>,
    val extra: String = "",
    val kind: String,
    val sessionId: String,
)
