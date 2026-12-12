package kr.penlens.render

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kr.penlens.domain.Editor
import kr.penlens.domain.InkGeometry
import kr.penlens.domain.PageImage
import kr.penlens.domain.Point
import kr.penlens.domain.Region
import kr.penlens.domain.ShapeRecognizer
import kr.penlens.domain.Stroke
import kr.penlens.domain.TextRole
import kr.penlens.domain.Tool
import kr.penlens.domain.TypedBlock
import kr.penlens.input.InkSettings
import kr.penlens.input.StylusClick
import kr.penlens.input.barrelPressed
import kr.penlens.input.penAt
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.pow

internal class PaperView(context: Context, private val editor: Editor, private val accent: Int,
                private val source: Source) : View(context) {

    interface Source {
        fun order(): List<Int>
        fun aspect(slot: Int): Float
        fun isPdf(): Boolean
        fun pdf(slot: Int, width: Int, ready: (Bitmap?) -> Unit): Bitmap?
        fun pdfCached(slot: Int, width: Int): Bitmap?
        fun pdfRegion(slot: Int, pageWidth: Int, clip: Rect, ready: (Bitmap?) -> Unit)
        fun pdf(slot: Int, width: Int, dark: Boolean, ready: (Bitmap?) -> Unit): Bitmap? {
            if (!dark) return pdf(slot, width, ready)
            val light = pdf(slot, width) { bitmap ->
                if (bitmap == null) ready(null)
                else PdfPagePictures.request(bitmap, ready)?.let(ready)
            }
            return light?.let { PdfPagePictures.request(it, ready) }
        }
        fun pdfCached(slot: Int, width: Int, dark: Boolean): Bitmap? =
            pdfCached(slot, width)?.let { if (dark) PdfPagePictures.cached(it) else it }
        fun pdfRegion(slot: Int, pageWidth: Int, clip: Rect, dark: Boolean, ready: (Bitmap?) -> Unit) {
            pdfRegion(slot, pageWidth, clip) { bitmap ->
                if (!dark || bitmap == null) ready(bitmap) else PdfPagePictures.tile(bitmap, ready)
            }
        }
        fun storedInk(slot: Int): List<Stroke>
        fun text(slot: Int): List<TypedBlock>
        fun template(): PaperTemplate
        fun background(): Int = Color.WHITE
        fun darkPaper(): Boolean = false
        fun editable(): Boolean
        fun visiblePage(slot: Int)
        fun pageFocused(slot: Int)
        fun penDown() {}
        fun zoomChanged(zoom: Float)
        fun inkCommitted(slot: Int, at: Point)
        fun recordingClock(): Long = 0L
        fun replayTap(at: Long) {}
        fun inkEdited(slot: Int) {}
        fun rangeChanged()
        fun selectionChanged()
        fun textTap(slot: Int, at: Point)
        fun bookmarked(slot: Int): Boolean = false
        fun boxTap(slot: Int, at: Point): Boolean = false
        fun textBoxesChanged(slot: Int, changed: List<TypedBlock>, removed: List<TypedBlock>) {}
        fun addPage()
        fun undoGesture()
        fun redoGesture()
        fun penCycle()
        fun images(slot: Int): List<PageImage>
        fun imageBitmap(image: PageImage, maxWidth: Int): Bitmap?
        fun imagesChanged(slot: Int, after: List<PageImage>, removed: List<PageImage>)
        fun longPress(slot: Int, at: Point, x: Float, y: Float) {}
        fun longPressMove(x: Float, y: Float) {}
        fun longPressEnd() {}
        fun inkMovedAcross(from: Int, to: Int, picturesStayed: Boolean) {}
        fun objectsMovedAcross(from: Int, to: Int, images: List<Pair<PageImage, PageImage>>,
                               boxes: List<Pair<TypedBlock, TypedBlock>>): ((Boolean) -> Unit)? = null
        fun noteTabs(slot: Int): List<Pair<String, Point>> = emptyList()
        fun notesCarried(moves: List<Triple<String, Int, Float>>): ((Boolean) -> Unit)? = null
        fun notesPicked(ids: Set<String>) {}
    }

    enum class Layout { CONTINUOUS, SINGLE }
    private val ROTATE_ARM = 30f
    private val GLOW_LIMIT = 300

    var layoutMode = Layout.CONTINUOUS
        set(value) { if (field != value) { field = value; zoom = 1f; scrollYf = 0f; scrollXf = 0f; relayout(); scrollToSlot(editor.notebook.page) } }
    var zoom = 1f
        private set
    private var scrollXf = 0f
    private var scrollYf = 0f

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private val input = InkSettings(context)
    private val click = StylusClick()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val scroller = OverScroller(context)
    private var velocity: VelocityTracker? = null
    private val predictor = InkPrediction.create(context)

    private var slots: List<Int> = emptyList()
    private var pageStarts = DoubleArray(0)
    private var fitWidth = 0f
    private var pageWidth = 0f
    private var contentHeight = 0f
    private val gap get() = dp(18f)
    private var margin = 0f
    private val addPageHeight get() = if (source.editable() && layoutMode == Layout.CONTINUOUS) dp(96f) else 0f

    private fun pageTop(i: Int) = (margin + i * gap + pageStarts[i] * pageWidth).toFloat()
    private fun pageHeight(i: Int) = ((pageStarts[i + 1] - pageStarts[i]) * pageWidth).toFloat()

    fun relayout() {
        slots = if (layoutMode == Layout.SINGLE) listOf(editor.notebook.page) else source.order()
        pageStarts = DoubleArray(slots.size + 1)
        if (width <= 0) return
        for (i in slots.indices) pageStarts[i + 1] = pageStarts[i] + 1.0 / source.aspect(slots[i])
        margin = dp(if (width > dp(700f)) 28f else 12f)
        fitWidth = width - 2 * margin
        if (layoutMode == Layout.SINGLE && slots.isNotEmpty())
            fitWidth = min(fitWidth, ((height - 2 * margin) / pageStarts[1]).toFloat())
        sizePages()
        clampScroll()
        dryDirty = true
        invalidate()
    }

    private fun sizePages() {
        pageWidth = (fitWidth * zoom).roundToInt().coerceAtLeast(1).toFloat()
        contentHeight = (pageStarts.last() * pageWidth + (slots.size - 1) * gap + 2 * margin + addPageHeight).toFloat()
    }

    private fun clampScroll() {
        val maxX = max(0f, (pageWidth + 2 * margin - width) / 2)
        scrollXf = scrollXf.coerceIn(-maxX, maxX)
        val maxY = max(0f, contentHeight - height)
        scrollYf = if (contentHeight <= height) -(height - contentHeight) / 2 else scrollYf.coerceIn(0f, maxY)
    }

    private fun pageRect(i: Int, out: RectF = RectF()): RectF {
        val left = ((width - pageWidth) / 2 - scrollXf).roundToInt().toFloat()
        val top = (pageTop(i) - scrollYf).roundToInt().toFloat()
        return out.apply { set(left, top, left + pageWidth, top + pageHeight(i)) }
    }

    private fun indexOf(slot: Int) = slots.indexOf(slot)

    fun slotAt(x: Float, y: Float): Int? = pageAt(x, y).takeIf { it in slots.indices }?.let { slots[it] }

    fun rectOf(slot: Int): RectF? = indexOf(slot).takeIf { it >= 0 && it + 1 < pageStarts.size }?.let { pageRect(it) }

    private fun pageAt(x: Float, y: Float, nearest: Boolean = false): Int {
        if (slots.isEmpty()) return -1
        val docY = y + scrollYf
        var lo = 0; var hi = slots.size - 1
        while (lo < hi) { val mid = (lo + hi + 1) / 2; if (pageTop(mid) <= docY) lo = mid else hi = mid - 1 }
        val r = pageRect(lo)
        if (r.contains(x, y)) return lo
        if (!nearest) return -1
        return lo
    }

    private fun visibleRange(): IntRange {
        if (slots.isEmpty()) return IntRange.EMPTY
        var first = -1; var last = -1
        for (i in slots.indices) {
            val top = pageTop(i) - scrollYf
            if (top + pageHeight(i) < -dp(40f)) continue
            if (top > height + dp(40f)) break
            if (first < 0) first = i
            last = i
        }
        return if (first < 0) IntRange.EMPTY else first..last
    }

    fun scrollToSlot(slot: Int, center: Point? = null) {
        val i = indexOf(slot)
        if (i < 0) return
        scroller.forceFinished(true)
        scrollYf = if (center == null) pageTop(i) - margin else pageTop(i) + center.y * pageHeight(i) - height / 2f
        if (center != null) scrollXf = (center.x - .5f) * pageWidth
        clampScroll()
        dryDirty = true
        reportVisible()
        invalidate()
    }

    fun fitPage() { zoom = 1f; scrollXf = 0f; relayout(); scrollToSlot(editor.notebook.page) }

    fun zoomBy(factor: Float) = zoomAround(width / 2f, height / 2f, (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM))
    fun zoomTo(next: Float) = zoomAround(width / 2f, height / 2f, next.coerceIn(MIN_ZOOM, MAX_ZOOM))

    private fun zoomAround(fx: Float, fy: Float, next: Float, toX: Float = fx, toY: Float = fy) {
        if (next == zoom) {
            if (fx != toX || fy != toY) scrollBy(fx - toX, fy - toY)
            return
        }
        val i = pageAt(fx, fy, nearest = true)
        if (i < 0 || pageWidth <= 0f) return
        val x = (fx + scrollXf - width / 2f) / pageWidth
        val offset = fy + scrollYf - pageTop(i)
        val inPage = offset.coerceIn(0f, pageHeight(i))
        val y = inPage / pageHeight(i)
        val inMargin = offset - inPage
        zoom = next
        sizePages()
        scrollXf = x * pageWidth - (toX - width / 2f)
        scrollYf = pageTop(i) + y * pageHeight(i) + inMargin - toY
        clampScroll()
        dryDirty = true
        reportVisible()
        source.zoomChanged(zoom)
        invalidate()
        if (!pinching) scheduleTiles()
    }

    var onViewport: (() -> Unit)? = null

    private var reportedSlot = -1
    private fun reportVisible() {
        onViewport?.invoke()
        showBar()
        if (slots.isEmpty()) return
        val i = pageAt(width / 2f, height / 2f, nearest = true).coerceIn(0, slots.lastIndex)
        val slot = slots[i]
        if (slot != reportedSlot) { reportedSlot = slot; source.visiblePage(slot) }
    }

    private inner class PageState(val slot: Int) {
        var aspect = source.aspect(slot)
        var ink: List<Stroke> = emptyList()
        var loaded = false
        var loading = false
        var text: List<TypedBlock> = emptyList()
        val paths = IdentityHashMap<Stroke, StrokePath>()
        val bg = RenderNode("bg-$slot")
        var dirty = true
        var baseInk: List<Stroke> = emptyList()
        var inkStale = false
        val node = RenderNode("page-$slot")
        var nodeStale = true
        val fresh = RenderNode("fresh-$slot")
        var freshDirty = false
        val bands = ArrayList<Band>()
        var bandsW = 0
        var bandsH = 0
        var bitmap: Bitmap? = null
        var dark = darkInk
        var pdfRequest = 0
        var tileRequest = 0
        var broken = false
        var requested = false
        var askedWidth = 0
        var tile: Bitmap? = null
        var tileArea: RectF? = null
        var images: List<PageImage> = emptyList()
        var bitmaps: Map<String, Bitmap> = emptyMap()
    }

    private fun readImages(slot: Int): Pair<List<PageImage>, Map<String, Bitmap>> {
        val list = runCatching { source.images(slot) }.getOrDefault(emptyList())
        if (list.isEmpty()) return list to emptyMap()
        val pagePx = pdfWidth().coerceAtMost(1800)
        val map = HashMap<String, Bitmap>()
        for (img in list) {
            val w = ((img.bounds.right - img.bounds.left) * pagePx).toInt().coerceIn(64, 2048)
            runCatching { source.imageBitmap(img, w) }.getOrNull()?.let { map[img.id] = it }
        }
        return list to map
    }

    fun imagesChanged(slot: Int = editor.notebook.page, select: String? = null) {
        val gen = generation
        loader.execute {
            val (list, map) = readImages(slot)
            post {
                if (gen != generation) return@post
                val st = pages[slot] ?: return@post
                st.images = list; st.bitmaps = map; st.dirty = true; dryDirty = true
                if (select != null && slot == editor.notebook.page && list.any { it.id == select }) {
                    selection = emptySet(); imageSelection = setOf(select); boxSelection = emptySet(); selectionSlot = slot
                    source.selectionChanged()
                }
                invalidate()
            }
        }
    }

    fun viewSpot(): Pair<Int, Point>? {
        if (slots.isEmpty() || width <= 0) return null
        val i = pageAt(width / 2f, height / 2f, nearest = true).coerceIn(0, slots.lastIndex)
        val r = pageRect(i)
        if (r.width() <= 0f || r.height() <= 0f) return null
        return slots[i] to Point(((width / 2f - r.left) / r.width()).coerceIn(0f, 1f), ((height / 2f - r.top) / r.height()).coerceIn(0f, 1f), 1f)
    }

    fun visibleCenter(): Point {
        val r = rectOf(editor.notebook.page) ?: return Point(.5f, .5f, 1f)
        val x = ((width / 2f - r.left) / r.width()).coerceIn(.2f, .8f)
        val top = ((0f - r.top) / r.height()).coerceAtLeast(0f); val bottom = ((height - r.top) / r.height()).coerceAtMost(1f)
        val y = ((top + bottom) / 2f).coerceIn(.15f, .85f)
        return Point(x, y, 1f)
    }

    private val pages = HashMap<Int, PageState>()
    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "penlens-page-loader").apply { isDaemon = true } }
    private var generation = 0

    private fun state(slot: Int): PageState = pages.getOrPut(slot) { PageState(slot) }

    private fun ensureLoaded(st: PageState) {
        if (st.slot == editor.notebook.page) {
            setInk(st, activeInk())
            if (!st.loaded && !st.loading) loadText(st)
            return
        }
        if (st.loaded || st.loading) return
        st.loading = true
        val gen = generation
        val slot = st.slot
        loader.execute {
            val ink = runCatching { source.storedInk(slot) }.getOrDefault(emptyList())
            val text = runCatching { source.text(slot) }.getOrDefault(emptyList())
            val (images, bitmaps) = readImages(slot)
            post {
                if (gen != generation) return@post
                val s = pages[slot] ?: return@post
                s.loading = false; s.loaded = true
                if (slot != editor.notebook.page) s.ink = ink
                s.text = text; s.images = images; s.bitmaps = bitmaps
                s.dirty = true; dryDirty = true; invalidate()
                if (slot == pendingFocus) { pendingFocus = -1; if (activePointer == -1 && scroller.isFinished) activate(slot) }
            }
        }
    }

    private fun loadText(st: PageState) {
        st.loading = true
        val gen = generation
        val slot = st.slot
        loader.execute {
            val text = runCatching { source.text(slot) }.getOrDefault(emptyList())
            val (images, bitmaps) = readImages(slot)
            post {
                if (gen != generation) return@post
                val s = pages[slot] ?: return@post
                s.loading = false; s.loaded = true; s.text = text; s.images = images; s.bitmaps = bitmaps
                s.dirty = true; dryDirty = true; invalidate()
            }
        }
    }

    private fun activeInk(): List<Stroke> = moveRest ?: remaining ?: editor.strokes

    private fun selectedInkNow(): List<Stroke> = (if (lassoBase != null) remaining else null) ?: editor.strokes

    fun pageChanged(slot: Int = editor.notebook.page) {
        clearSelection(notify = false)
        pages[slot]?.let { st ->
            if (slot == editor.notebook.page) {
                val before = st.ink
                setInk(st, activeInk())
                if (st.ink === before) st.dirty = true
            } else { st.loaded = false; st.loading = false; st.dirty = true }
        }
        dryDirty = true
        invalidate()
    }

    var hiddenText: String? = null
        private set

    fun hideText(slot: Int, id: String?) {
        if (hiddenText == id) return
        hiddenText = id
        textChanged(slot)
    }

    fun putText(slot: Int, blocks: List<TypedBlock>) {
        val st = pages[slot] ?: return
        if (!st.loaded || st.loading) { textChanged(slot); return }
        st.text = blocks
        st.dirty = true; dryDirty = true; invalidate()
    }

    fun nudge(dy: Float) { if (dy != 0f) scrollBy(0f, dy) }

    fun textChanged(slot: Int = editor.notebook.page) {
        pages[slot]?.let { it.loaded = false; it.loading = false; it.dirty = true }
        dryDirty = true
        invalidate()
    }

    fun reload() {
        generation++
        pages.values.forEach { discard(it) }
        pages.clear()
        clearSelection(notify = false)
        relayout()
    }

    var translations: List<TranslationOverlay.Item> = emptyList()
        set(value) {
            val before = translationSlot
            field = value; translationSlot = editor.notebook.page
            if (source.isPdf()) { pages[before]?.dirty = true; pages[translationSlot]?.dirty = true }
            dryDirty = true
            invalidate()
        }
    private var translationSlot = -1
    private var timelineAnchor: Point? = null

    var replay: InkReplay? = null
        set(value) {
            val old = field
            if (old == value) return
            field = value
            for (st in pages.values) restyle(st, old, value)
            dryDirty = true
            invalidate()
        }

    private fun restyle(st: PageState, old: InkReplay?, next: InkReplay?) {
        if (st.dirty) return
        fun turned(at: Long) = InkReplay.ahead(old, at) != InkReplay.ahead(next, at)
        if (st.text.any { turned(it.createdAt) }) st.dirty = true
        var any = false
        for (s in st.baseInk) if (turned(s.at)) { markBands(st, s); any = true }
        if (any) st.nodeStale = true
        if (!st.inkStale && st.ink.size > st.baseInk.size && st.ink.subList(st.baseInk.size, st.ink.size).any { turned(it.at) })
            st.freshDirty = true
    }

    private fun replayTap(x: Float, y: Float): Boolean {
        val replay = replay ?: return false
        val i = pageAt(x, y)
        if (i < 0) return false
        val slot = slots[i]
        val st = pages[slot] ?: return false
        val r = rectOf(slot)?.takeIf { it.width() > 0f } ?: return false
        val hit = InkReplay.hit(st.ink, replay, normal(slot, x, y), st.aspect, dp(14f) * UNIT / r.width()) ?: return false
        source.replayTap(hit.at)
        return true
    }

    fun followRecording(point: Point?) {
        timelineAnchor = point
        if (point != null) {
            val r = rectOf(editor.notebook.page)
            if (r == null || r.top > height || r.bottom < 0 || r.right < 0 || r.left > width) scrollToSlot(editor.notebook.page, point)
        }
        invalidate()
    }

    private fun pdfWidth(): Int = (min(width.toFloat(), 2400f).coerceAtLeast(600f)).toInt()

    private val UNIT = StrokeRenderer.UNIT

    private class Band(val top: Int, val bottom: Int, slot: Int) {
        val node = RenderNode("band-$slot-$top")
        var stale = true
    }

    private fun recordBackground(st: PageState) {
        val h = UNIT / st.aspect
        st.bg.setPosition(0, 0, UNIT.toInt(), ceil(h).toInt())
        val c = st.bg.beginRecording()
        try { drawPageContent(c, st, RectF(0f, 0f, UNIT, h), units = true, ink = emptyList()) } finally { st.bg.endRecording() }
        st.dirty = false
        if (st.paths.size > st.ink.size + 32) st.paths.keys.retainAll(identitySet(st.ink))
        if (st.ink !== st.baseInk) applyInk(st)
    }

    private fun takeInk(st: PageState) {
        st.baseInk = st.ink
        st.inkStale = false
        st.nodeStale = true
        st.fresh.discardDisplayList(); st.freshDirty = false
    }

    private fun applyInk(st: PageState) {
        val old = st.baseInk; val next = st.ink
        var i = 0; var j = 0
        val removed = ArrayList<Stroke>()
        while (i < old.size && j < next.size) { if (old[i] === next[j]) { i++; j++ } else removed += old[i++] }
        while (i < old.size) removed += old[i++]
        val added: List<Stroke>
        var reordered = false
        if (removed.isEmpty() || j == next.size) added = next.subList(j, next.size)
        else {
            val before = identitySet(old); val after = identitySet(next)
            removed.clear(); old.filterTo(removed) { it !in after }
            added = next.filter { it !in before }
            val kept = old.filter { it in after }
            var k = 0
            for (s in next) if (s in before) { if (kept[k] !== s) { reordered = true; break }; k++ }
        }
        if (reordered) st.bands.forEach { it.stale = true }
        for (s in removed) { markBands(st, s); st.paths.remove(s) }
        for (s in added) markBands(st, s)
        takeInk(st)
    }

    private fun revive(st: PageState) {
        if (!st.bg.hasDisplayList()) st.dirty = true
        if (!st.inkStale && st.ink.size > st.baseInk.size && !st.fresh.hasDisplayList()) st.freshDirty = true
    }

    private fun identitySet(list: List<Stroke>): MutableSet<Stroke> =
        java.util.Collections.newSetFromMap(IdentityHashMap<Stroke, Boolean>(list.size * 2)).apply { addAll(list) }

    private fun markBands(st: PageState, stroke: Stroke) {
        if (st.bandsW == 0) return
        val b = st.paths.getOrPut(stroke) { StrokeRenderer.build(stroke, st.aspect) }.bounds
        val k = st.bandsW / UNIT
        val top = b.top * k - BAND_SLACK; val bottom = b.bottom * k + BAND_SLACK
        for (band in st.bands) if (band.bottom > top && band.top < bottom) band.stale = true
    }

    private fun recordFresh(st: PageState) {
        val h = UNIT / st.aspect
        st.fresh.setPosition(0, 0, UNIT.toInt(), ceil(h).toInt())
        val c = st.fresh.beginRecording()
        try {
            StrokeRenderer.draw(c, RectF(0f, 0f, UNIT, h), st.aspect, st.ink.subList(st.baseInk.size, st.ink.size), st.paths, paint, dark = darkInk, replay = replay)
        } finally { st.fresh.endRecording() }
        st.freshDirty = false
    }

    private fun recordNode(st: PageState) {
        val t = if (Perf.on) Perf.now() else 0L
        val h = UNIT / st.aspect
        st.node.setPosition(0, 0, UNIT.toInt(), ceil(h).toInt())
        val c = st.node.beginRecording()
        try {
            c.drawRenderNode(st.bg)
            StrokeRenderer.draw(c, RectF(0f, 0f, UNIT, h), st.aspect, st.baseInk, st.paths, paint, dark = darkInk, replay = replay)
        } finally { st.node.endRecording() }
        st.nodeStale = false
        if (Perf.on) perfRec += Perf.now() - t
    }

    private fun recordBand(st: PageState, band: Band, w: Int) {
        val t = if (Perf.on) Perf.now() else 0L
        val s = w / UNIT
        band.node.setPosition(0, band.top, w, band.bottom)
        band.node.setUseCompositingLayer(true, null)
        val c = band.node.beginRecording()
        try {
            c.translate(0f, -band.top.toFloat())
            c.scale(s, s)
            c.drawRenderNode(st.bg)
            val area = RectF(0f, (band.top - BAND_SLACK) / s, UNIT, (band.bottom + BAND_SLACK) / s)
            StrokeRenderer.draw(c, RectF(0f, 0f, UNIT, UNIT / st.aspect), st.aspect, st.baseInk, st.paths, paint, visible = area, dark = darkInk, replay = replay)
        } finally { band.node.endRecording() }
        band.stale = false
        if (Perf.on) perfRec += Perf.now() - t
    }

    private fun layoutBands(st: PageState, w: Int, h: Int) {
        dropBands(st)
        var y = 0
        while (y < h) { st.bands += Band(y, min(h, y + BAND_PX), st.slot); y += BAND_PX }
        st.bandsW = w; st.bandsH = h
    }

    private fun dropBands(st: PageState) {
        st.bands.forEach { it.node.discardDisplayList() }
        st.bands.clear(); st.bandsW = 0; st.bandsH = 0
    }

    private fun setInk(st: PageState, next: List<Stroke>) {
        val old = st.ink
        if (next === old) return
        st.ink = next
        if (st.dirty) return
        val base = st.baseInk
        val extends = next.size >= base.size && base.indices.all { base[it] === next[it] }
        if (extends && next.size - base.size <= FRESH_MAX) {
            st.freshDirty = true; st.inkStale = false
            removeCallbacks(mergeFresh); postDelayed(mergeFresh, FRESH_IDLE_MS)
        } else st.inkStale = true
    }

    private val mergeFresh: Runnable = object : Runnable {
        override fun run() {
            if (activePointer != -1) { postDelayed(this, FRESH_IDLE_MS); return }
            var any = false
            for (st in pages.values) if (!st.dirty && st.ink !== st.baseInk) { st.inkStale = true; any = true }
            if (any) { dryDirty = true; invalidate() }
        }
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val typedPainter = TypedBlockPainter()
    private val darkInk get() = source.darkPaper()

    private fun drawPageContent(c: Canvas, st: PageState, rect: RectF, units: Boolean, ink: List<Stroke> = st.ink,
                                screen: Boolean = true) {
        val carrying = st.slot == editor.notebook.page && carrying()
        val shown = ((if (st.slot == editor.notebook.page) liveImages else null) ?: st.images)
            .let { list -> if (carrying) list.filter { it.id !in imageSelection } else list }
        val all = ((if (st.slot == editor.notebook.page) liveText else null) ?: st.text)
            .let { list -> if (carrying) list.filter { it.id !in boxSelection } else list }
        val text = hiddenText?.let { id -> all.filter { it.id != id } } ?: all
        val lightCopy = if (!screen && st.dark) st.bitmap?.let { NoteColors.darkCopy(it) } else null
        val pdf = if (screen) st.bitmap else lightCopy ?: st.bitmap
        val page = PagePainter.Page(st.aspect, if (source.isPdf()) null else source.template(), pdf, text, st.ink,
            source.isPdf() && st.broken, shown.mapNotNull { img -> st.bitmaps[img.id]?.let { img.bounds to it } },
            if (source.isPdf()) Color.WHITE else source.background(), screen && darkInk, replay,
            if (source.isPdf() && st.slot == translationSlot) translations else emptyList(), pdfDark = screen && st.dark)
        try {
            PagePainter.draw(c, rect, page, paint, typedPainter, if (units) st.paths else null,
                if (screen) st.tile else null, if (screen) st.tileArea else null, ink)
        } finally { lightCopy?.recycle() }
    }

    private val dryNode = RenderNode("paper")
    private var dryDirty = true
    private var layered = false

    private fun useLayer(on: Boolean) {
        if (layered == on) return
        layered = on
        dryNode.setUseCompositingLayer(on, null)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val kept = if (oldw > 0 && oldh > 0) centerSpot(oldh) else null
        val anchor = editor.notebook.page
        val scale = pageWidth
        relayout()
        if (oldw == 0) scrollToSlot(anchor)
        else if (kept != null && pageWidth != scale) keepCenter(kept, h)
        reportVisible()
    }

    private fun centerSpot(viewHeight: Int): Pair<Int, Float>? {
        if (slots.isEmpty() || pageStarts.size < slots.size + 1) return null
        val docY = scrollYf + viewHeight / 2f
        var i = 0
        while (i < slots.lastIndex && pageTop(i + 1) <= docY) i++
        return slots[i] to (docY - pageTop(i)) / pageHeight(i).coerceAtLeast(1f)
    }

    private fun keepCenter(kept: Pair<Int, Float>, viewHeight: Int) {
        val i = indexOf(kept.first).takeIf { it >= 0 } ?: return
        scrollYf = pageTop(i) + kept.second * pageHeight(i) - viewHeight / 2f
        clampScroll()
        dryDirty = true
        invalidate()
    }

    fun shapesChanged() {
        val kept = centerSpot(height)
        relayout()
        kept?.let { keepCenter(it, height) }
        reportVisible()
    }

    private var probe: FrameProbe? = null
    private var perfInput = 0L
    private var perfTouch = 0L
    private var perfRec = 0L
    private var perfDry = 0L
    private var perfWet = 0L
    private var perfKind = "-"

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Perf.on && probe == null) Perf.activity(context)?.window?.let { w -> probe = FrameProbe(w).also { it.start() } }
    }

    override fun onDraw(canvas: Canvas) {
        if (loader.isShutdown) return
        if (!Perf.on) { drawFrame(canvas); return }
        val t = Perf.now()
        perfRec = 0L; perfDry = 0L; perfWet = 0L
        drawFrame(canvas)
        probe?.note(drawingTime, FrameProbe.Note(perfInput, perfKind, perfTouch, Perf.now() - t, perfRec, perfDry, perfWet))
        perfInput = 0L; perfTouch = 0L
        if (activePointer == -1 && scroller.isFinished) perfKind = "-"
        if (Perf.pending("open")) pages[editor.notebook.page]?.let { st ->
            if (st.loaded && (!source.isPdf() || st.bitmap != null || st.broken)) Perf.end("open", "pdf=${source.isPdf()} pages=${slots.size}")
        }
    }

    private fun drawFrame(canvas: Canvas) {
        if (slots.isEmpty()) relayout()
        if (slots.isEmpty()) return
        val range = visibleRange()
        trim(range)
        val dark = darkInk
        for (st in pages.values) if (st.dark != dark) {
            st.dark = dark
            st.pdfRequest++; st.tileRequest++
            st.requested = false; st.broken = false
            if (source.isPdf()) st.bitmap = null
            st.tile?.recycle(); st.tile = null; st.tileArea = null
            discard(st); takeInk(st)
            st.dirty = true; dryDirty = true
            scheduleTiles()
        }
        for (i in range) {
            val st = state(slots[i])
            ensureLoaded(st)
            val sharper = st.bitmap != null && pdfWidth() > st.askedWidth * 5 / 4
            if (source.isPdf() && (st.bitmap == null || sharper) && !st.broken && !st.requested) {
                st.requested = true
                val slot = st.slot
                val asked = if (Perf.on) Perf.now() else 0L
                st.askedWidth = pdfWidth()
                val request = ++st.pdfRequest
                val bmp = source.pdf(slot, st.askedWidth, dark) { loaded ->
                    if (Perf.on) Perf.span("pdf.ready", asked, "page=$slot shown=${slot in visibleSlots()}")
                    val s = pages[slot] ?: return@pdf
                    if (s !== st || s.pdfRequest != request || s.dark != dark || darkInk != dark) return@pdf
                    if (loaded != null || s.bitmap == null) { s.bitmap = loaded; s.broken = loaded == null }
                    s.requested = false
                    s.dirty = true; dryDirty = true; invalidate()
                }
                if (bmp != null) { st.bitmap = bmp; st.requested = false; st.dirty = true }
            }
            revive(st)
            if (st.dirty || st.inkStale || st.freshDirty) {
                val t = if (Perf.on) Perf.now() else 0L
                when {
                    st.dirty -> recordBackground(st)
                    st.inkStale -> applyInk(st)
                    else -> recordFresh(st)
                }
                dryDirty = true
                if (Perf.on) perfRec += Perf.now() - t
            }
        }
        if (!canvas.isHardwareAccelerated) {
            drawDocument(canvas, range, direct = true)
        } else {
            if (dryDirty || !dryNode.hasDisplayList() || dryNode.width != width || dryNode.height != height) {
                val t = if (Perf.on) Perf.now() else 0L
                dryNode.setPosition(0, 0, width, height)
                val c = dryNode.beginRecording()
                try { drawDocument(c, range, direct = false) } finally { dryNode.endRecording() }
                dryDirty = false
                if (Perf.on) perfDry += Perf.now() - t
            }
            canvas.drawRenderNode(dryNode)
        }
        drawOverlays(canvas)
        drawBar(canvas)
    }

    private val pageBox = RectF()
    private fun drawDocument(c: Canvas, range: IntRange, direct: Boolean, screen: Boolean = true) {
        c.drawColor(kr.penlens.ui.Palette.canvas)
        for (i in range) {
            val r = pageRect(i, pageBox)
            val st = pages[slots[i]] ?: continue
            paint.reset(); paint.isAntiAlias = true
            paint.color = 0x1A1D2333
            c.drawRoundRect(r.left - dp(.5f), r.top + dp(1.5f), r.right + dp(.5f), r.bottom + dp(3f), dp(3f), dp(3f), paint)
            if (direct) drawPageContent(c, st, RectF(r), units = false, screen = screen)
            else drawPageNodes(c, st, r)
            if (!source.isPdf() && st.slot == translationSlot && translations.isNotEmpty()) TranslationOverlay.draw(c, r, translations, screen && darkInk)
        }
        if (addPageHeight > 0f && slots.isNotEmpty()) {
            val last = pageRect(slots.lastIndex)
            val box = RectF(last.left, last.bottom + gap, last.right, last.bottom + gap + addPageHeight - margin)
            if (box.top < height && box.bottom > 0) {
                paint.reset(); paint.isAntiAlias = true
                paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.5f); paint.color = if (kr.penlens.ui.Palette.dark) 0xFF4A505B.toInt() else 0xFFB4BCCB.toInt()
                paint.pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
                c.drawRoundRect(box, dp(10f), dp(10f), paint)
                paint.pathEffect = null; paint.style = Paint.Style.FILL; paint.color = kr.penlens.ui.Palette.muted
                paint.textAlign = Paint.Align.CENTER; paint.textSize = dp(15f)
                c.drawText(context.getString(kr.penlens.R.string.canvas_add_page), box.centerX(), box.centerY() + dp(5f), paint)
                paint.textAlign = Paint.Align.LEFT
            }
            addPageBox.set(box)
        } else addPageBox.setEmpty()
    }

    private val addPageBox = RectF()

    private fun drawPageNodes(c: Canvas, st: PageState, r: RectF) {
        val w = r.width().roundToInt(); val h = r.height().roundToInt()
        val banded = st.baseInk.size >= LAYER_STROKES && w in 1..LAYER_MAX_SIDE && h in 1..LAYER_MAX_SIDE
        if (banded && !pinching && (st.bandsW != w || st.bandsH != h)) layoutBands(st, w, h)
        val save = c.save()
        c.translate(r.left, r.top)
        if (banded && st.bandsW > 0) {
            val k = r.width() / st.bandsW
            if (st.bandsW != w) c.scale(k, k)
            for (band in st.bands) {
                val top = r.top + band.top * k; val bottom = r.top + band.bottom * k
                if (bottom < -BAND_PX || top > height + BAND_PX) continue
                if (band.stale || !band.node.hasDisplayList()) recordBand(st, band, st.bandsW)
                c.drawRenderNode(band.node)
            }
            c.scale(st.bandsW / UNIT, st.bandsW / UNIT)
        } else {
            if (!banded && st.bandsW != 0) dropBands(st)
            if (st.nodeStale || !st.node.hasDisplayList()) recordNode(st)
            c.scale(r.width() / UNIT, r.width() / UNIT)
            c.drawRenderNode(st.node)
        }
        c.drawRenderNode(st.fresh)
        c.restoreToCount(save)
    }

    private fun trim(range: IntRange) {
        if (range.isEmpty()) return
        val reach = if (source.isPdf()) 2 else 4
        val keep = (range.first - reach).coerceAtLeast(0)..(range.last + reach).coerceAtMost(slots.lastIndex)
        if (pages.size <= keep.count() + 1) return
        val keepSlots = keep.map { slots[it] }.toSet() + editor.notebook.page
        pages.keys.filter { it !in keepSlots }.forEach { slot -> pages.remove(slot)?.let { discard(it) } }
    }

    private fun discard(st: PageState) {
        st.bg.discardDisplayList(); st.node.discardDisplayList(); st.fresh.discardDisplayList(); dropBands(st)
    }

    var searchHits: Map<Int, List<Region>> = emptyMap()
        set(value) { field = value; invalidate() }
    var searchFocus: Pair<Int, Region>? = null
        set(value) { field = value; invalidate() }
    private val hitPage = RectF()
    private val hitBox = RectF()

    private fun drawBookmarks(canvas: Canvas) {
        for (i in visibleRange()) {
            if (!source.bookmarked(slots[i])) continue
            val page = pageRect(i)
            val w = dp(16f); val h = dp(24f); val right = page.right - dp(20f); val left = right - w
            val ribbon = Path().apply {
                moveTo(left, page.top); lineTo(right, page.top); lineTo(right, page.top + h)
                lineTo(left + w / 2, page.top + h - dp(6f)); lineTo(left, page.top + h); close()
            }
            paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.FILL; paint.color = accent
            canvas.drawPath(ribbon, paint)
        }
        paint.reset(); paint.isAntiAlias = true
    }

    private fun drawSearchHits(canvas: Canvas) {
        if (searchHits.isEmpty()) return
        val pad = dp(2f); val radius = dp(3f)
        for (i in visibleRange()) {
            val slot = slots[i]
            val hits = searchHits[slot] ?: continue
            val page = pageRect(i, hitPage)
            for (h in hits) {
                val focus = searchFocus?.let { it.first == slot && it.second == h } == true
                hitBox.set(page.left + h.left * page.width() - pad, page.top + h.top * page.height() - pad,
                    page.left + h.right * page.width() + pad, page.top + h.bottom * page.height() + pad)
                paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.FILL
                paint.color = if (focus) 0x66FF8A00 else 0x4DFFC21A
                canvas.drawRoundRect(hitBox, radius, radius, paint)
                if (focus) {
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2f); paint.color = 0xFFEF7D00.toInt()
                    canvas.drawRoundRect(hitBox, radius, radius, paint)
                }
            }
        }
        paint.reset(); paint.isAntiAlias = true
    }

    fun revealRegion(slot: Int, region: Region) {
        if (layoutMode == Layout.SINGLE && slot != editor.notebook.page && source.order().contains(slot)) { activate(slot); relayout() }
        val i = indexOf(slot)
        if (i < 0) return
        val page = pageRect(i, hitPage)
        val l = page.left + region.left * page.width(); val r = page.left + region.right * page.width()
        val t = page.top + region.top * page.height(); val b = page.top + region.bottom * page.height()
        val m = dp(24f)
        val onScreen = l >= m && r <= width - m && t >= m && b <= height - m
        if (slot != editor.notebook.page) activate(slot)
        if (!onScreen) {
            if (layoutMode == Layout.SINGLE) relayout()
            scrollToSlot(slot, Point((region.left + region.right) / 2f, (region.top + region.bottom) / 2f))
        }
        invalidate()
    }

    private fun drawOverlays(canvas: Canvas) {
        drawSearchHits(canvas)
        drawBookmarks(canvas)
        val slot = editor.notebook.page
        val i = indexOf(slot)
        if (i < 0) return
        val r = pageRect(i)
        drawing?.let { pts ->
            val t = if (Perf.on) Perf.now() else 0L
            val all = if (predicted.isEmpty()) pts else pts + predicted
            val stroke = currentStroke(all)
            val shape = StrokeRenderer.build(stroke, aspectOf(slot))
            if (Perf.on) perfWet += Perf.now() - t
            canvas.save()
            canvas.clipRect(r)
            canvas.translate(r.left, r.top)
            val s = r.width() / StrokeRenderer.UNIT
            canvas.scale(s, s)
            StrokeRenderer.drawStroke(canvas, paint, stroke, shape, darkInk)
            canvas.restore()
            paint.reset(); paint.isAntiAlias = true
        }
        if (carrying()) drawCarried(canvas, r)
        moveShapes?.takeIf { lassoMode == LassoMode.MOVE }?.let { shapes ->
            canvas.save()
            canvas.translate(r.left + moveDx * r.width(), r.top + moveDy * r.height())
            val s = r.width() / StrokeRenderer.UNIT
            canvas.scale(s, s)
            for ((stroke, shape) in shapes) StrokeRenderer.drawStroke(canvas, paint, stroke, shape, darkInk)
            canvas.restore()
            paint.reset(); paint.isAntiAlias = true
        }
        drawSelectionOverlay(canvas, r)
        editor.region?.let { drawRange(canvas, r, it) }
        penHover?.let { p -> drawPenHover(canvas, p) }
        eraserCursor?.let { p ->
            paint.reset(); paint.isAntiAlias = true
            paint.style = Paint.Style.FILL; paint.color = 0x1A364D9B
            canvas.drawCircle(p.x, p.y, eraserRadius(), paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.4f); paint.color = 0xB3434A5A.toInt()
            canvas.drawCircle(p.x, p.y, eraserRadius(), paint)
        }
        if (sizePreview > 0f) {
            paint.reset(); paint.isAntiAlias = true
            paint.style = Paint.Style.FILL; paint.color = 0x22364D9B
            canvas.drawCircle(width / 2f, height / 2f, sizePreview, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.6f); paint.color = accent
            canvas.drawCircle(width / 2f, height / 2f, sizePreview, paint)
        }
        timelineAnchor?.let { p ->
            paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2f); paint.color = accent
            canvas.drawCircle(r.left + p.x * r.width(), r.top + p.y * r.height(), dp(10f), paint)
        }
    }

    private var activePointer = -1
    private var activePen = false
    private var contactTool = Tool.PEN
    private var origin: Point? = null
    private var moved = false
    private var drawing: MutableList<Point>? = null
    private var predicted: List<Point> = emptyList()
    private var brushAtDown: InkSettings.Preset? = null
    private var strokeAt = 0L
    private var remaining: List<Stroke>? = null
    private var erasePrevious: Point? = null
    private var eraserCursor: PointF? = null
    private var holdStartedAt = 0L
    private var holdPoint: Point? = null
    private var correction: List<Point>? = null
    private var panning = false
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var pinching = false
    private var lastSpan = 0f
    private var lastFx = 0f
    private var lastFy = 0f
    private var tapFingers = 0
    private var tapStart = 0L
    private var tapMoved = false

    init {
        contentDescription = context.getString(kr.penlens.R.string.canvas_document)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
    }

    private fun aspectOf(slot: Int) = pages[slot]?.aspect ?: source.aspect(slot)

    fun inkPageAspect(): Float = aspectOf(editor.notebook.page)

    private fun normal(slot: Int, x: Float, y: Float, pressure: Float = 1f): Point {
        val r = rectOf(slot) ?: return Point(0f, 0f, pressure)
        return Point(((x - r.left) / r.width()).coerceIn(0f, 1f), ((y - r.top) / r.height()).coerceIn(0f, 1f), pressure)
    }

    private fun free(slot: Int, x: Float, y: Float): Point {
        val r = rectOf(slot) ?: return Point(0f, 0f)
        return Point((x - r.left) / r.width(), (y - r.top) / r.height())
    }

    private fun screen(slot: Int, p: Point): PointF {
        val r = rectOf(slot) ?: return PointF()
        return PointF(r.left + p.x * r.width(), r.top + p.y * r.height())
    }

    private fun force(raw: Float): Float {
        if (!activePen || !editor.pressure) return 1f
        val p = raw.coerceIn(0f, 1f).toDouble().pow(input.pressureCurve.toDouble()).toFloat()
        return p.coerceIn(.18f, 1f)
    }

    private fun toolAtDown(event: MotionEvent, i: Int): Tool {
        if (event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER || (event.penAt(i) && event.barrelPressed()))
            return if (editor.tool == Tool.AREA_ERASER || (editor.tool != Tool.ERASER && input.areaEraser)) Tool.AREA_ERASER else Tool.ERASER
        return editor.tool
    }

    private fun stylusButton(event: MotionEvent): Boolean {
        if (!event.penAt(0)) return false
        val changed = click.observe(event.barrelPressed(), activePointer != -1 && activePen, event.eventTime)
        if (changed && input.hoverButtonEnabled && activePointer == -1 && !pinching && editor.tool != Tool.SELECT) source.penCycle()
        return event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!event.penAt(0)) return super.onHoverEvent(event)
        if (event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) stylusButton(event)
        val exit = event.actionMasked == MotionEvent.ACTION_HOVER_EXIT
        penNear = !exit; penSeenAt = event.eventTime
        val erasing = editor.tool == Tool.ERASER || editor.tool == Tool.AREA_ERASER ||
            event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || event.barrelPressed()
        val inking = editor.tool == Tool.PEN || editor.tool == Tool.HIGHLIGHTER || colorPick != null
        val at = PointF(event.x, event.y)
        invalidateCursor()
        eraserCursor = if (!exit && source.editable() && erasing && colorPick == null) at else null
        penHover = if (!exit && (source.editable() || colorPick != null) && !erasing && inking) at else null
        invalidateCursor()
        return true
    }

    private var penHover: PointF? = null

    private fun hoverRadius(): Float {
        if (colorPick != null) return dp(9f)
        val w = StrokeRenderer.widthFor(editor.tool, editor.thickness) * pageWidth
        return (w / 2f).coerceAtLeast(dp(1.6f))
    }

    private fun invalidateCursor() {
        val r = (max(hoverRadius(), eraserRadius()) + dp(6f)).toInt()
        penHover?.let { invalidate((it.x - r).toInt(), (it.y - r).toInt(), (it.x + r).toInt(), (it.y + r).toInt()) }
        eraserCursor?.let { invalidate((it.x - r).toInt(), (it.y - r).toInt(), (it.x + r).toInt(), (it.y + r).toInt()) }
    }

    private fun drawPenHover(canvas: Canvas, p: PointF) {
        paint.reset(); paint.isAntiAlias = true
        val r = hoverRadius()
        if (colorPick != null) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.4f); paint.color = 0xCC202431.toInt()
            canvas.drawCircle(p.x, p.y, r, paint)
            canvas.drawLine(p.x - r - dp(4f), p.y, p.x - r + dp(3f), p.y, paint)
            canvas.drawLine(p.x + r - dp(3f), p.y, p.x + r + dp(4f), p.y, paint)
            canvas.drawLine(p.x, p.y - r - dp(4f), p.x, p.y - r + dp(3f), paint)
            canvas.drawLine(p.x, p.y + r - dp(3f), p.x, p.y + r + dp(4f), paint)
            return
        }
        paint.style = Paint.Style.FILL
        paint.color = StrokeRenderer.colorFor(editor.tool, NoteColors.shown(editor.color, darkInk), (editor.opacity * .85f).coerceAtLeast(.35f))
        if (editor.tool == Tool.HIGHLIGHTER) canvas.drawRect(p.x - r * .35f, p.y - r, p.x + r * .35f, p.y + r, paint)
        else canvas.drawCircle(p.x, p.y, r, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f); paint.color = 0x66202431
        if (editor.tool == Tool.HIGHLIGHTER) canvas.drawRect(p.x - r * .35f, p.y - r, p.x + r * .35f, p.y + r, paint)
        else canvas.drawCircle(p.x, p.y, r + dp(1.5f), paint)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val dy = -event.getAxisValue(MotionEvent.AXIS_VSCROLL) * dp(64f)
            if (event.metaState and android.view.KeyEvent.META_CTRL_ON != 0) zoomAround(event.x, event.y, (zoom * if (dy < 0) 1.1f else .9f).coerceIn(MIN_ZOOM, MAX_ZOOM))
            else scrollBy(0f, dy)
            return true
        }
        return stylusButton(event) || super.onGenericMotionEvent(event)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) { penNear = false; click.reset(); abort() }
    }

    private var barShownAt = 0L
    private var barDragging = false
    private var barGrab = 0f
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barFade = Runnable { invalidate() }
    private val barTrackTop get() = dp(10f)
    private val barTrackBottom get() = height - dp(10f)

    private fun showBar() {
        if (contentHeight <= height + 1f) return
        barShownAt = SystemClock.uptimeMillis()
        removeCallbacks(barFade)
        postDelayed(barFade, BAR_SHOW_MS - BAR_FADE_MS)
    }

    private fun barAlpha(): Float {
        if (barDragging) return 1f
        if (contentHeight <= height + 1f || barShownAt == 0L) return 0f
        val left = BAR_SHOW_MS - (SystemClock.uptimeMillis() - barShownAt)
        return (left.toFloat() / BAR_FADE_MS).coerceIn(0f, 1f)
    }

    private fun barThumb(out: RectF = RectF()): RectF? {
        val range = contentHeight - height
        if (range <= 1f || height <= 0) return null
        val track = barTrackBottom - barTrackTop
        val size = (track * height / contentHeight).coerceIn(dp(44f), track)
        val top = barTrackTop + (track - size) * (scrollYf / range).coerceIn(0f, 1f)
        val w = if (barDragging) dp(7f) else dp(4f)
        val right = width - dp(4f)
        return out.apply { set(right - w, top, right, top + size) }
    }

    private fun onBar(event: MotionEvent): Boolean {
        if (barAlpha() < .3f) return false
        val thumb = barThumb() ?: return false
        return event.x >= width - dp(32f) && event.y in (thumb.top - dp(14f))..(thumb.bottom + dp(14f))
    }

    private fun barEvent(event: MotionEvent): Boolean {
        val thumb = barThumb() ?: run { barDragging = false; return true }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                barDragging = true
                barGrab = (event.y - thumb.top).coerceIn(0f, thumb.height())
                scroller.forceFinished(true)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val track = barTrackBottom - barTrackTop - thumb.height()
                if (track > 0f) {
                    val fraction = ((event.y - barGrab - barTrackTop) / track).coerceIn(0f, 1f)
                    scrollYf = fraction * (contentHeight - height)
                    clampScroll(); dryDirty = true; reportVisible(); invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                barDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTiles(); settle(); showBar(); invalidate()
            }
        }
        return true
    }

    private val barBox = RectF()
    private fun drawBar(canvas: Canvas) {
        val alpha = barAlpha()
        if (alpha <= 0f) return
        val thumb = barThumb(barBox) ?: return
        val dark = kr.penlens.ui.Palette.dark
        barPaint.style = Paint.Style.FILL
        barPaint.color = if (barDragging) kr.penlens.ui.Palette.accent else if (dark) 0xFFA7AFBD.toInt() else 0xFF626B79.toInt()
        barPaint.alpha = ((if (barDragging) 255 else 150) * alpha).toInt()
        canvas.drawRoundRect(thumb, thumb.width() / 2, thumb.width() / 2, barPaint)
        if (barDragging && slots.isNotEmpty()) {
            val i = pageAt(width / 2f, height / 2f, nearest = true).coerceIn(0, slots.lastIndex)
            val label = "${i + 1} / ${slots.size}"
            barPaint.textSize = dp(15f); barPaint.typeface = Typeface.DEFAULT_BOLD
            val textW = barPaint.measureText(label)
            val bubble = RectF(thumb.left - dp(14f) - textW - dp(28f), thumb.centerY() - dp(19f), thumb.left - dp(14f), thumb.centerY() + dp(19f))
            barPaint.color = kr.penlens.ui.Palette.toast; barPaint.alpha = 240
            canvas.drawRoundRect(bubble, dp(19f), dp(19f), barPaint)
            barPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawText(label, bubble.left + dp(14f), bubble.centerY() - (barPaint.descent() + barPaint.ascent()) / 2, barPaint)
        }
        if (alpha < 1f) postInvalidateOnAnimation()
    }

    private fun scrollBy(dx: Float, dy: Float) {
        scrollXf += dx; scrollYf += dy
        clampScroll()
        dryDirty = true
        reportVisible()
        invalidate()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXf = scroller.currX.toFloat(); scrollYf = scroller.currY.toFloat()
            if (Perf.on) perfKind = "fling"
            clampScroll(); dryDirty = true; reportVisible()
            postInvalidateOnAnimation()
            if (scroller.isFinished) { scheduleTiles(); settle() }
        }
    }

    private var pendingFocus = -1

    private fun settle() {
        if (slots.isEmpty() || activePointer != -1 || pinching) return
        val i = pageAt(width / 2f, height / 2f, nearest = true).coerceIn(0, slots.lastIndex)
        val slot = slots[i]
        if (slot == editor.notebook.page) return
        val st = pages[slot]
        if (st != null && st.loaded) activate(slot) else pendingFocus = slot
    }

    private fun fling(vx: Float, vy: Float) {
        val maxX = max(0f, (pageWidth + 2 * margin - width) / 2).toInt()
        val maxY = max(0f, contentHeight - height).toInt()
        scroller.fling(scrollXf.toInt(), scrollYf.toInt(), (-vx).toInt(), (-vy).toInt(), -maxX, maxX, 0, maxY)
        postInvalidateOnAnimation()
    }

    private fun abort() {
        removeCallbacks(fingerHold)
        if (contactTool == Tool.SELECT && origin != null) editor.region = startRange
        origin = null; drawing = null; predicted = emptyList(); remaining = null; brushAtDown = null
        erasePrevious = null; lassoPath = null; lassoMode = LassoMode.NONE; lassoBase = null
        moveShapes = null; moveRest = null; removeCallbacks(edgeRoll); rollSince = 0L
        if (liveImages != null || liveText != null) { liveImages = null; liveText = null; pages[editor.notebook.page]?.dirty = true; dryDirty = true }
        imageBase = null; textBase = null; rotation = 0f
        activePointer = -1; activePen = false; panning = false; pinching = false; handle = -1; lensFocus = null
        correction = null; holdPoint = null; removeCallbacks(holdCheck)
        parent?.requestDisallowInterceptTouchEvent(false)
        pages[editor.notebook.page]?.let { setInk(it, editor.strokes) }
        invalidate()
    }

    private fun navigation(event: MotionEvent): Boolean {
        if (!source.editable()) return true
        val i = event.actionIndex
        if (event.penAt(i)) return false
        if (grabAt(event.getX(i), event.getY(i)) != LassoMode.DRAW) return false
        return !input.fingerDrawing && editor.tool != Tool.SELECT
    }

    val penInRange get() = penNear || activePen
    private var penNear = false
    private var penSeenAt = 0L
    private var palm = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!Perf.on) return touch(event)
        val t = Perf.now()
        if (perfInput == 0L) perfInput = Perf.eventNanos(event)
        try { return touch(event) } finally {
            perfTouch += Perf.now() - t
            perfKind = when {
                panning || pinching -> "pan"
                activePointer != -1 -> contactTool.name.lowercase()
                event.actionMasked == MotionEvent.ACTION_UP -> perfKind + "-up"
                else -> perfKind
            }
        }
    }

    private fun touch(event: MotionEvent): Boolean {
        if (barDragging) return barEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && activePointer == -1 && onBar(event)) return barEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            click.reset(); abort(); velocity?.recycle(); velocity = null; palm = false
            if (fingerHeld) source.longPressEnd()
            removeCallbacks(fingerHold); fingerHeld = false; panning = false
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            palm = !event.penAt(0) && !input.fingerDrawing && event.eventTime - penSeenAt < (if (penNear) 1500L else PALM_MS)
        if (palm) {
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.penAt(event.actionIndex) && source.editable()) {
                palm = false
                return beginPen(event, event.actionIndex)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP) palm = false
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            tapFingers = 1; tapStart = event.eventTime; tapMoved = false
        }
        if (activePointer != -1 && activePen && !panning) return penEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            removeCallbacks(fingerHold)
            if (fingerHeld) return true
            val i = event.actionIndex
            if (event.penAt(i) && source.editable()) { abort(); return beginPen(event, i) }
            tapFingers = max(tapFingers, event.pointerCount)
            if (event.pointerCount == 2) {
                if (activePointer != -1 && !panning) abort()
                startPinch(event)
            }
            return true
        }
        if (pinching) return pinchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && colorPick != null) return pickColorAt(event.x, event.y)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && navigation(event)) {
            panning = true
            activePointer = event.getPointerId(0)
            lastX = event.x; lastY = event.y; downX = event.x; downY = event.y
            velocity = VelocityTracker.obtain().also { it.addMovement(event) }
            moved = false
            fingerHeld = false
            removeCallbacks(fingerHold)
            if (source.editable() || source.isPdf()) postDelayed(fingerHold, ViewConfiguration.getLongPressTimeout().toLong())
            return true
        }
        if (panning) return panEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) return beginPen(event, 0)
        return penEvent(event)
    }

    private fun panEvent(event: MotionEvent): Boolean {
        velocity?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(activePointer).takeIf { it >= 0 } ?: return true
                val x = event.getX(i); val y = event.getY(i)
                if (fingerHeld) { source.longPressMove(x, y); return true }
                if (!moved && hypot(x - downX, y - downY) < slop) return true
                removeCallbacks(fingerHold)
                if (!moved) { moved = true; tapMoved = true; lastX = x; lastY = y; useLayer(false); parent?.requestDisallowInterceptTouchEvent(true) }
                scrollBy(lastX - x, lastY - y)
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(fingerHold)
                val vt = velocity
                if (fingerHeld) {
                    source.longPressEnd()
                } else if (moved && vt != null) {
                    vt.computeCurrentVelocity(1000)
                    val i = event.findPointerIndex(activePointer).takeIf { it >= 0 } ?: event.actionIndex
                    val dx = event.getX(i) - downX
                    val dy = event.getY(i) - downY
                    val flick = abs(vt.xVelocity) > 1200 && abs(vt.xVelocity) > abs(vt.yVelocity) * 1.5f
                    val drag = abs(dx) > max(dp(80f), width * .15f) && abs(dx) > abs(dy) * 1.5f
                    if (layoutMode == Layout.SINGLE && zoom <= 1.05f && (flick || drag)) {
                        flipPage(if ((if (flick) vt.xVelocity else dx) < 0) 1 else -1)
                    } else fling(vt.xVelocity, vt.yVelocity)
                } else if (!moved) tapAt(event.x, event.y)
                velocity?.recycle(); velocity = null
                panning = false; activePointer = -1; fingerHeld = false
                scheduleTiles()
                if (scroller.isFinished) settle()
            }
        }
        return true
    }

    private var fingerHeld = false
    private val fingerHold = Runnable {
        if (moved || activePointer == -1 || pinching) return@Runnable
        val i = pageAt(downX, downY)
        if (i < 0) return@Runnable
        val slot = slots[i]
        if (!panning) {
            val pointer = activePointer
            abort()
            activePointer = pointer
            panning = true
        }
        fingerHeld = true
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (source.editable()) activate(slot)
        source.longPress(slot, normal(slot, downX, downY), downX, downY)
    }

    private fun tapAt(x: Float, y: Float) {
        if (addPageBox.contains(x, y) && source.editable()) { source.addPage(); return }
        if (replayTap(x, y)) return
        if (hasSelection) {
            val box = selectionOnScreen()
            if (box == null || !box.contains(x, y)) { clearSelection(); return }
        }
        if (editor.tool == Tool.TEXT && source.editable()) {
            val i = pageAt(x, y)
            if (i >= 0) {
                val slot = slots[i]
                activate(slot)
                source.textTap(slot, normal(slot, x, y))
                return
            }
        }
        if (source.editable() && editor.tool != Tool.LASSO) {
            val i = pageAt(x, y)
            if (i >= 0 && source.boxTap(slots[i], normal(slots[i], x, y))) return
        }
        performClick()
    }

    private fun flipPage(step: Int) {
        val order = source.order()
        val next = order.getOrNull(order.indexOf(editor.notebook.page) + step) ?: return
        activate(next)
        relayout()
        scrollToSlot(next)
    }

    fun showSlot(slot: Int, center: Point? = null) {
        activate(slot)
        if (layoutMode == Layout.SINGLE) relayout()
        scrollToSlot(slot, center)
    }

    private fun startPinch(event: MotionEvent) {
        panning = false; activePointer = -1
        useLayer(false)
        pinching = true
        lastSpan = hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
        lastFx = (event.getX(0) + event.getX(1)) / 2f
        lastFy = (event.getY(0) + event.getY(1)) / 2f
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun pinchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> tapFingers = max(tapFingers, event.pointerCount)
            MotionEvent.ACTION_MOVE -> if (event.pointerCount >= 2) {
                val fx = (event.getX(0) + event.getX(1)) / 2f
                val fy = (event.getY(0) + event.getY(1)) / 2f
                val span = hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
                if (abs(span - lastSpan) > slop || hypot(fx - lastFx, fy - lastFy) > slop) tapMoved = true
                if (tapMoved) {
                    val next = if (lastSpan > dp(8f) && span > dp(8f) && !input.zoomLock)
                        (zoom * span / lastSpan).coerceIn(MIN_ZOOM, MAX_ZOOM) else zoom
                    zoomAround(lastFx, lastFy, next, fx, fy)
                    lastSpan = span; lastFx = fx; lastFy = fy
                }
            } else if (tapMoved) {
                val x = event.getX(0); val y = event.getY(0)
                scrollBy(lastFx - x, lastFy - y)
                lastFx = x; lastFy = y
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.pointerCount == 2) {
                lastSpan = 0f
                val keep = 1 - event.actionIndex
                lastFx = event.getX(keep); lastFy = event.getY(keep)
            }
            MotionEvent.ACTION_UP -> {
                val quick = event.eventTime - tapStart < 280
                if (!tapMoved && quick && source.editable()) {
                    if (tapFingers == 2) source.undoGesture() else if (tapFingers == 3) source.redoGesture()
                }
                pinching = false
                tapFingers = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTiles()
                settle()
            }
        }
        return true
    }

    private fun activate(slot: Int) {
        if (slot == editor.notebook.page) return
        val cached = pages[slot]?.takeIf { it.loaded }?.ink
        pendingFocus = -1
        editor.goTo(slot, cached)
        pages[slot]?.let { setInk(it, editor.strokes) }
        clearSelection()
        source.pageFocused(slot)
    }

    private fun beginPen(event: MotionEvent, i: Int): Boolean {
        if (colorPick != null) return pickColorAt(event.getX(i), event.getY(i))
        if (!source.editable()) return false
        val x = event.getX(i); val y = event.getY(i)
        val fromPen = event.penAt(i)
        val wanted = toolAtDown(event, i)
        val tool = if (wanted != Tool.ERASER && wanted != Tool.AREA_ERASER && grabAt(x, y) != LassoMode.DRAW) Tool.LASSO else wanted
        var index = pageAt(x, y)
        if (index < 0) {
            if (addPageBox.contains(x, y)) { source.addPage(); return true }
            if (tool == Tool.SELECT || tool == Tool.LASSO) index = pageAt(x, y, nearest = true)
            if (index < 0) return false
        }
        val slot = slots[index]
        if (slot != editor.notebook.page && !(tool == Tool.SELECT && handleAt(x, y) >= 0)) activate(slot)
        activePointer = event.getPointerId(i)
        activePen = fromPen
        useLayer(true)
        if (fromPen) {
            click.observe(event.barrelPressed(), true, event.eventTime)
            requestUnbufferedDispatch(event)
        } else if (source.isPdf() && event.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER) {
            downX = x; downY = y
            postDelayed(fingerHold, ViewConfiguration.getLongPressTimeout().toLong())
        }
        parent?.requestDisallowInterceptTouchEvent(true)
        moved = false
        contactTool = tool
        source.penDown()
        if (penHover != null) { invalidateCursor(); penHover = null }
        val p = normal(if (tool == Tool.SELECT && handleAt(x, y) >= 0) editor.notebook.page else slot, x, y, force(event.getPressure(i)))
        origin = p
        holdStartedAt = event.eventTime; holdPoint = p; correction = null
        when (tool) {
            Tool.SELECT -> {
                startRange = editor.region
                handle = handleAt(x, y)
                if (handle >= 0) lensFocus = p
            }
            Tool.ERASER, Tool.AREA_ERASER -> {
                clearSelection(); remaining = editor.strokes; erasePrevious = null; erase(p)
                eraserCursor = PointF(x, y)
            }
            Tool.LASSO -> startLasso(p, x, y)
            Tool.TEXT -> {}
            else -> startDrawing(tool, p)
        }
        invalidate()
        return true
    }

    private fun penEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(activePointer)
                if (i >= 0) move(event, i)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                if (event.getPointerId(i) != activePointer) return true
                if (event.flags and MotionEvent.FLAG_CANCELED != 0) { click.reset(); abort(); return true }
                if (activePen) click.observe(event.barrelPressed(), true, event.eventTime)
                if (origin != null) finish(event, i)
                abort()
            }
        }
        return true
    }

    private fun finish(event: MotionEvent, i: Int) {
        val slot = editor.notebook.page
        if (moved || contactTool == Tool.ERASER || contactTool == Tool.AREA_ERASER)
            move(event, i, history = false)
        when (contactTool) {
            Tool.SELECT -> { origin = null; source.rangeChanged() }
            Tool.TEXT -> if (!moved) source.textTap(slot, normal(slot, event.getX(i), event.getY(i)))
            Tool.LASSO -> finishLasso()
            else -> if (!moved && drawing != null && replay != null && replayTap(event.getX(i), event.getY(i))) {
                drawing = null; predicted = emptyList(); remaining = null
                invalidate()
            } else {
                var beforeCorrection: List<Stroke>? = null
                drawing?.let { pts ->
                    if (pts.isNotEmpty()) {
                        val stroke = currentStroke(pts)
                        if (correction != null) beforeCorrection = editor.strokes + stroke.copy(points = pts.toList())
                        remaining = (remaining ?: editor.strokes) + stroke
                    }
                }
                drawing = null; predicted = emptyList()
                val next = remaining
                if (next != null && next != editor.strokes) {
                    editor.changeInk(next, beforeCorrection)
                    pages[slot]?.let { setInk(it, editor.strokes) }
                    source.inkCommitted(slot, normal(slot, event.getX(i), event.getY(i)))
                }
                remaining = null
            }
        }
        if (!moved && contactTool != Tool.TEXT && contactTool != Tool.LASSO) performClick()
        eraserCursor = if (activePen && (editor.tool == Tool.ERASER || editor.tool == Tool.AREA_ERASER)) eraserCursor else null
    }

    override fun performClick(): Boolean = super.performClick()

    private fun startDrawing(tool: Tool, point: Point) {
        brushAtDown = InkSettings.Preset(tool, editor.color, editor.thickness, editor.brush, editor.opacity, editor.gradient)
        strokeAt = source.recordingClock()
        smoothing = input.stabilization
        drawing = mutableListOf(point)
        clearSelection()
    }

    private var smoothing = 1

    private fun currentStroke(points: List<Point>): Stroke {
        val b = brushAtDown ?: InkSettings.Preset(editor.tool, editor.color, editor.thickness, editor.brush, editor.opacity, editor.gradient)
        val line = correction ?: if (b.tool == Tool.HIGHLIGHTER && input.straightHighlighter && points.size > 1) straight(points)
            else null
        val gradient = if (b.tool == Tool.PEN) b.gradient else 0
        val color = if (gradient != 0) kr.penlens.domain.InkGradients.first(gradient) else b.color
        return Stroke(b.tool, StrokeRenderer.colorFor(b.tool, color, b.opacity), StrokeRenderer.widthFor(b.tool, b.thickness),
            line ?: stabilize(points, smoothing),
            if (b.tool == Tool.HIGHLIGHTER) kr.penlens.domain.Brush.BALLPOINT else b.brush, strokeAt, gradient)
    }

    private fun straight(points: List<Point>): List<Point> {
        val a = points.first(); var b = points.last()
        val aspect = aspectOf(editor.notebook.page)
        val dx = b.x - a.x; val dy = (b.y - a.y) / aspect
        if (kotlin.math.abs(dy) <= kotlin.math.abs(dx) * .1f) b = b.copy(y = a.y)
        val n = 8
        return List(n + 1) { i -> val t = i / n.toFloat(); Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, 1f) }
    }

    private fun stabilize(points: List<Point>, level: Int): List<Point> {
        if (level <= 0 || points.size < 4) return points.toList()
        val k = level * 2
        val n = points.size
        return List(n) { i ->
            val reach = minOf(k, i, n - 1 - i)
            if (reach == 0) points[i] else {
                var x = 0f; var y = 0f
                for (j in i - reach..i + reach) { x += points[j].x; y += points[j].y }
                val c = 2 * reach + 1
                Point(x / c, y / c, points[i].pressure)
            }
        }
    }

    var colorPick: ((Int) -> Unit)? = null
        set(value) { field = value; contentDescription = context.getString(if (value != null) kr.penlens.R.string.canvas_pick_color else kr.penlens.R.string.canvas_document) }

    private fun pickColorAt(x: Float, y: Float): Boolean {
        val done = colorPick ?: return false
        colorPick = null
        val shot = snapshotViewport(width.coerceAtLeast(height)) ?: return true
        val sx = (x / width * shot.width).toInt().coerceIn(0, shot.width - 1)
        val sy = (y / height * shot.height).toInt().coerceIn(0, shot.height - 1)
        val color = shot.getPixel(sx, sy) or 0xFF000000.toInt()
        shot.recycle()
        done(color)
        return true
    }

    private var sizePreview = 0f
    private val hideSizePreview = Runnable { sizePreview = 0f; invalidate() }

    fun previewEraser() {
        sizePreview = eraserRadius()
        removeCallbacks(hideSizePreview); postDelayed(hideSizePreview, 900)
        invalidate()
    }

    private fun move(event: MotionEvent, i: Int, history: Boolean = true) {
        val slot = editor.notebook.page
        val x = event.getX(i); val y = event.getY(i)
        if (activePen) click.observe(event.barrelPressed(), true, event.eventTime)
        val start = origin ?: return
        val carrying = contactTool == Tool.LASSO && lassoMode == LassoMode.MOVE
        val freeLasso = carrying || lassoMode == LassoMode.DRAW
        val p = if (freeLasso) free(slot, x, y) else normal(slot, x, y, force(event.getPressure(i)))
        if (carrying) { dragX = x; dragY = y; edgeScroll() }
        if (!moved && hypot((x - (screen(slot, start).x)), (y - screen(slot, start).y)) > dp(3f)) moved = true
        if (correction != null) {
            val tip = screen(slot, drawing!!.last())
            if (hypot(x - tip.x, y - tip.y) <= dp(4f)) return
            correction = null
        }
        fun sample(point: Point) {
            when (contactTool) {
                Tool.SELECT -> if (moved) resize(origin ?: point, point)
                Tool.ERASER, Tool.AREA_ERASER -> erase(point)
                Tool.LASSO -> lassoMove(point)
                Tool.TEXT -> {}
                else -> drawing?.let { d -> if (d.lastOrNull() != point) d.add(point) }
            }
        }
        if (history && contactTool != Tool.SELECT && lassoMode != LassoMode.MOVE && lassoMode != LassoMode.SCALE && lassoMode != LassoMode.ROTATE)
            for (h in 0 until event.historySize)
                if (freeLasso) sample(free(slot, event.getHistoricalX(i, h), event.getHistoricalY(i, h)))
                else sample(normal(slot, event.getHistoricalX(i, h), event.getHistoricalY(i, h), force(event.getHistoricalPressure(i, h))))
        sample(p)
        if (contactTool == Tool.ERASER || contactTool == Tool.AREA_ERASER) {
            eraserCursor = PointF(x, y)
            pages[slot]?.let { st -> setInk(st, remaining ?: editor.strokes) }
        }
        val predictor = predictor
        if (drawing != null && activePen && history && predictor != null) {
            predictor.record(event)
            predicted = runCatching { predictor.predict(12_000_000L) }.getOrNull()?.let { ev ->
                val j = ev.findPointerIndex(activePointer)
                val list = if (j < 0) emptyList() else List(ev.historySize) { h ->
                    normal(slot, ev.getHistoricalX(j, h), ev.getHistoricalY(j, h), force(ev.getHistoricalPressure(j, h)))
                } + normal(slot, ev.getX(j), ev.getY(j), force(ev.getPressure(j)))
                ev.recycle(); list.take(3)
            }.orEmpty()
        }
        checkHold(event, p)
        invalidate()
    }

    private fun checkHold(event: MotionEvent, p: Point) {
        if (drawing == null || !input.shapeAssist || correction != null) return
        val last = holdPoint
        val r = rectOf(editor.notebook.page) ?: return
        if (last == null || hypot((p.x - last.x) * r.width(), (p.y - last.y) * r.height()) > dp(4f)) {
            holdPoint = p; holdStartedAt = event.eventTime
            removeCallbacks(holdCheck)
            postDelayed(holdCheck, HOLD_MS)
        }
    }

    private val holdCheck = Runnable {
        val pts = drawing ?: return@Runnable
        if (correction != null || pts.size < 6 || activePointer == -1) return@Runnable
        if (SystemClock.uptimeMillis() - holdStartedAt < HOLD_MS - 20) return@Runnable
        val shape = ShapeRecognizer.recognize(pts, aspectOf(editor.notebook.page)) ?: return@Runnable
        correction = shape.points
        predicted = emptyList()
        performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
        invalidate()
    }

    private fun eraserRadius() = dp(input.eraserSize.toFloat())

    private fun erase(point: Point) {
        val slot = editor.notebook.page
        val r = rectOf(slot) ?: return
        val previous = erasePrevious ?: point
        erasePrevious = point
        val radius = eraserRadius() / r.width()
        val heightPerWidth = r.height() / r.width()
        val source0 = remaining ?: editor.strokes
        val onlyHighlighter = input.eraseHighlighterOnly
        if (contactTool == Tool.AREA_ERASER) {
            if (onlyHighlighter) {
                val erased = InkGeometry.eraseArea(source0, previous, point, radius, heightPerWidth) { it.tool == Tool.HIGHLIGHTER }
                if (erased === source0) return
                remaining = erased
            } else remaining = InkGeometry.eraseArea(source0, previous, point, radius, heightPerWidth)
            return
        }
        val st = pages[slot]
        val ux = point.x * StrokeRenderer.UNIT; val uy = point.y * StrokeRenderer.UNIT / aspectOf(slot)
        val px = previous.x * StrokeRenderer.UNIT; val py = previous.y * StrokeRenderer.UNIT / aspectOf(slot)
        val ru = radius * StrokeRenderer.UNIT
        val sweep = RectF(min(ux, px) - ru, min(uy, py) - ru, max(ux, px) + ru, max(uy, py) + ru)
        var next: MutableList<Stroke>? = null
        for ((i, stroke) in source0.withIndex()) {
            val hit = !(onlyHighlighter && stroke.tool != Tool.HIGHLIGHTER) &&
                st?.paths?.getOrPut(stroke) { StrokeRenderer.build(stroke, aspectOf(slot)) }
                    .let { shape -> shape == null || RectF.intersects(shape.bounds, sweep) } &&
                InkGeometry.strokeIntersectsSweep(stroke, previous, point, radius, heightPerWidth)
            if (hit && next == null) next = ArrayList<Stroke>(source0.size).apply { addAll(source0.subList(0, i)) }
            else if (!hit) next?.add(stroke)
        }
        next?.let { remaining = it }
    }

    private var startRange: Region? = null
    private var handle = -1
    private var lensFocus: Point? = null

    private fun corners(r: Region) = listOf(Point(r.left, r.top), Point(r.right, r.top), Point(r.left, r.bottom), Point(r.right, r.bottom))

    private fun handleAt(x: Float, y: Float): Int {
        val region = editor.region ?: return -1
        val hits = corners(region).map { screen(editor.notebook.page, it) }.map { hypot(it.x - x, it.y - y) }
        return hits.indices.minByOrNull { hits[it] }?.takeIf { hits[it] <= dp(28f) } ?: -1
    }

    private fun resize(start: Point, pointer: Point) {
        val range = startRange
        val anchor = if (range != null && handle >= 0) corners(range)[3 - handle] else start
        val x = if (handle >= 0) { if (handle % 2 == 0) min(pointer.x, anchor.x - .05f) else max(pointer.x, anchor.x + .05f) } else pointer.x
        val y = if (handle >= 0) { if (handle < 2) min(pointer.y, anchor.y - .04f) else max(pointer.y, anchor.y + .04f) } else pointer.y
        val left = min(x, anchor.x).coerceIn(0f, .95f)
        val top = min(y, anchor.y).coerceIn(0f, .96f)
        editor.region = Region(left, top, max(max(x, anchor.x), left + .05f).coerceAtMost(1f), max(max(y, anchor.y), top + .04f).coerceAtMost(1f))
        lensFocus = pointer
    }

    private fun drawRange(canvas: Canvas, page: RectF, area: Region) {
        val box = RectF(page.left + area.left * page.width(), page.top + area.top * page.height(),
            page.left + area.right * page.width(), page.top + area.bottom * page.height())
        val editing = editor.tool == Tool.SELECT
        paint.reset(); paint.isAntiAlias = true
        paint.color = (accent and 0xFFFFFF) or 0x17000000
        canvas.drawRoundRect(box, dp(4f), dp(4f), paint)
        paint.style = Paint.Style.STROKE; paint.color = accent; paint.strokeWidth = dp(2f)
        if (!editing) paint.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
        canvas.drawRoundRect(box, dp(4f), dp(4f), paint)
        paint.pathEffect = null; paint.style = Paint.Style.FILL
        if (!editing) return
        val pts = listOf(PointF(box.left, box.top), PointF(box.right, box.top), PointF(box.left, box.bottom), PointF(box.right, box.bottom))
        pts.forEach {
            paint.color = Color.WHITE; canvas.drawCircle(it.x, it.y, dp(8f), paint)
            paint.style = Paint.Style.STROKE; paint.color = accent; paint.strokeWidth = dp(2f)
            canvas.drawCircle(it.x, it.y, dp(8f), paint); paint.style = Paint.Style.FILL
        }
        val focus = lensFocus ?: return
        if (activePointer == -1 || handle < 0) return
        drawLens(canvas, pts[handle], focus)
    }

    private fun drawLens(canvas: Canvas, cursor: PointF, focus: Point) {
        val st = pages[editor.notebook.page] ?: return
        val page = rectOf(editor.notebook.page) ?: return
        val w = min(dp(276f), width - dp(24f)); val h = dp(120f)
        val left = (cursor.x + dp(40f)).coerceIn(dp(12f), width - w - dp(12f))
        val top = (cursor.y - dp(200f)).coerceIn(dp(10f), max(dp(10f), height - h))
        val box = RectF(left, top, left + w, top + h)
        paint.reset(); paint.isAntiAlias = true
        paint.color = 0x22000000; canvas.drawRoundRect(RectF(box).apply { offset(0f, dp(2f)) }, dp(14f), dp(14f), paint)
        paint.color = Color.WHITE; canvas.drawRoundRect(box, dp(14f), dp(14f), paint)
        canvas.save()
        val clip = Path().apply { addRoundRect(box, dp(14f), dp(14f), Path.Direction.CW) }
        canvas.clipPath(clip)
        val fx = page.left + focus.x * page.width(); val fy = page.top + focus.y * page.height()
        canvas.translate(box.centerX(), box.centerY()); canvas.scale(2f, 2f); canvas.translate(-fx, -fy)
        if (canvas.isHardwareAccelerated) {
            canvas.translate(page.left, page.top)
            val s = page.width() / StrokeRenderer.UNIT
            canvas.scale(s, s)
            if (st.nodeStale || !st.node.hasDisplayList()) recordNode(st)
            canvas.drawRenderNode(st.node)
            canvas.drawRenderNode(st.fresh)
        } else drawPageContent(canvas, st, RectF(page), units = false)
        canvas.restore()
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.5f); paint.color = accent
        canvas.drawRoundRect(box, dp(14f), dp(14f), paint)
        val cx = box.centerX(); val cy = box.centerY()
        paint.strokeWidth = dp(1f)
        canvas.drawLine(cx - dp(10f), cy, cx + dp(10f), cy, paint); canvas.drawLine(cx, cy - dp(10f), cx, cy + dp(10f), paint)
        paint.style = Paint.Style.FILL
    }

    private enum class LassoMode { NONE, DRAW, MOVE, SCALE, ROTATE }
    private var scaleCorner = 2
    private var lassoMode = LassoMode.NONE
    private var lassoPath: MutableList<Point>? = null
    private val lassoOutline = Path()
    private var rectLasso = false
    private var selection: Set<Int> = emptySet()
    private var imageSelection: Set<String> = emptySet()
    private var boxSelection: Set<String> = emptySet()
    private var noteSelection: Set<String> = emptySet()
        set(value) { if (field != value) { field = value; source.notesPicked(value) } }
    private var textBase: List<TypedBlock>? = null
    private var liveText: List<TypedBlock>? = null
    private var selectionSlot = -1
    private var lassoBase: List<Stroke>? = null
    private var imageBase: List<PageImage>? = null
    private var liveImages: List<PageImage>? = null
    private var moveShapes: List<Pair<Stroke, StrokePath>>? = null
    private var moveRest: List<Stroke>? = null
    private var rollSince = 0L
    private var rollLast = 0L
    private var moveDx = 0f
    private var moveDy = 0f
    private var dragX = 0f
    private var dragY = 0f

    private val edgeRoll = object : Runnable {
        override fun run() {
            if (lassoMode != LassoMode.MOVE || contactTool != Tool.LASSO || activePointer == -1) { rollSince = 0L; return }
            val edge = dp(72f)
            val pull = when {
                dragY < edge -> -(edge - dragY) / edge
                dragY > height - edge -> (dragY - (height - edge)) / edge
                else -> 0f
            }.coerceIn(-1f, 1f)
            val single = layoutMode == Layout.SINGLE
            val side = if (!single) 0 else if (dragX < edge) -1 else if (dragX > width - edge) 1 else 0
            if (pull == 0f && side == 0) { rollSince = 0L; return }
            val now = SystemClock.uptimeMillis()
            if (rollSince == 0L) { rollSince = now; rollLast = now }
            val dt = (now - rollLast).coerceIn(0L, 120L) / 1000f
            rollLast = now
            val held = (now - rollSince) / 1000f
            var rolled = false
            if (pull != 0f) {
                val speed = dp(900f) + dp(1800f) * min(held / 1.5f, 1f)
                val before = scrollYf
                scrollBy(0f, pull * speed * dt)
                rolled = scrollYf != before
                if (rolled) lassoMove(free(editor.notebook.page, dragX, dragY))
            }
            if (!rolled && !single) return
            if (!rolled && held >= .7f) {
                rollSince = 0L
                if (!carryToPage(if (side != 0) side else if (pull > 0f) 1 else -1)) return
            }
            postOnAnimation(this)
        }
    }

    private fun edgeScroll() {
        removeCallbacks(edgeRoll)
        val edge = dp(72f)
        val near = dragY < edge || dragY > height - edge ||
            (layoutMode == Layout.SINGLE && (dragX < edge || dragX > width - edge))
        if (near) postOnAnimation(edgeRoll) else rollSince = 0L
    }

    private fun carryToPage(step: Int): Boolean {
        val base = lassoBase ?: return false
        if (selection.isEmpty() && imageSelection.isEmpty() && boxSelection.isEmpty()) return false
        val from = editor.notebook.page
        val order = source.order()
        val to = order.getOrNull(order.indexOf(from) + step) ?: return false
        land(base, from, to, carriedTo(base, to, 1f) { x, y -> Point(x + moveDx, y + moveDy) })
        relayout()
        scrollToSlot(to)
        lassoBase = editor.strokes; imageBase = currentImages(); textBase = currentText()
        moveDx = 0f; moveDy = 0f
        val here = free(to, dragX, dragY)
        origin = here
        lassoMove(here)
        dryDirty = true
        invalidate()
        source.pageFocused(to)
        source.inkMovedAcross(from, to, false)
        return true
    }

    private class Carried(val ink: List<Stroke>, val images: List<Pair<PageImage, PageImage>>,
                          val boxes: List<Pair<TypedBlock, TypedBlock>>, val notes: List<Triple<String, Int, Float>>)

    private fun carriedTo(base: List<Stroke>, to: Int, k: Float, place: (Float, Float) -> Point): Carried {
        fun moved(r: Region): Region { val a = place(r.left, r.top); val b = place(r.right, r.bottom); return Region(a.x, a.y, b.x, b.y) }
        var ink = base.filterIndexed { i, _ -> i in selection }.map { st ->
            st.copy(width = st.width * k, points = st.points.map { q -> val p = place(q.x, q.y); q.copy(x = p.x, y = p.y) })
        }
        var images = (imageBase ?: currentImages()).filter { it.id in imageSelection }.map { it to it.copy(page = to, bounds = moved(it.bounds)) }
        var boxes = (textBase ?: currentText()).filter { it.id in boxSelection }.map { it to it.copy(page = to, bounds = moved(it.bounds)) }
        val notes = source.noteTabs(editor.notebook.page).filter { it.first in noteSelection }.map { (id, at) -> id to place(at.x, at.y).y }
        var l = 1f; var t = 1f; var r = 0f; var b = 0f
        fun take(x0: Float, y0: Float, x1: Float, y1: Float) { l = min(l, x0); t = min(t, y0); r = max(r, x1); b = max(b, y1) }
        for (st in ink) for (q in st.points) take(q.x, q.y, q.x, q.y)
        for ((_, m) in images) take(m.bounds.left, m.bounds.top, m.bounds.right, m.bounds.bottom)
        for ((_, m) in boxes) take(m.bounds.left, m.bounds.top, m.bounds.right, m.bounds.bottom)
        val sx = within(0f, -l, 1f - r); val sy = within(0f, -t, 1f - b)
        if (sx != 0f || sy != 0f) {
            fun shift(q: Region) = Region(q.left + sx, q.top + sy, q.right + sx, q.bottom + sy)
            ink = ink.map { st -> st.copy(points = st.points.map { q -> q.copy(x = q.x + sx, y = q.y + sy) }) }
            images = images.map { (o, m) -> o to m.copy(bounds = shift(m.bounds)) }
            boxes = boxes.map { (o, m) -> o to m.copy(bounds = shift(m.bounds)) }
        }
        return Carried(ink, images, boxes, notes.map { (id, y) -> Triple(id, to, (y + sy).coerceIn(.02f, .98f)) })
    }

    private fun land(base: List<Stroke>, from: Int, to: Int, c: Carried) {
        val rest = base.filterIndexed { i, _ -> i !in selection }
        val keptImages = (imageBase ?: currentImages()).filter { it.id !in imageSelection }
        val keptText = (textBase ?: currentText()).filter { it.id !in boxSelection }
        liveImages = null; imageBase = null; liveText = null; textBase = null; remaining = null; moveShapes = null; moveRest = null
        pendingFocus = -1
        pages[from]?.let { it.images = keptImages; it.text = keptText; it.dirty = true }
        val carriedBitmaps = pages[from]?.bitmaps.orEmpty().filterKeys { id -> c.images.any { it.second.id == id } }
        pages[to]?.let { st ->
            st.bitmaps = st.bitmaps + carriedBitmaps
            st.images = st.images.filter { i -> c.images.none { it.second.id == i.id } } + c.images.map { it.second }
            st.text = st.text.filter { x -> c.boxes.none { it.second.id == x.id } } + c.boxes.map { it.second }
            st.dirty = true
        }
        val objects = if (c.images.isEmpty() && c.boxes.isEmpty()) null else source.objectsMovedAcross(from, to, c.images, c.boxes)
        val notes = if (c.notes.isEmpty()) null else source.notesCarried(c.notes)
        val also: ((Boolean) -> Unit)? = if (objects == null) notes else if (notes == null) objects else { back -> objects(back); notes(back) }
        editor.moveInk(rest, to, c.ink, pages[to]?.takeIf { it.loaded }?.ink, also)
        pages[from]?.let { setInk(it, rest) }
        pages[to]?.let { setInk(it, editor.strokes) }
        selection = (editor.strokes.size - c.ink.size until editor.strokes.size).toSet()
        imageSelection = c.images.map { it.second.id }.toSet(); boxSelection = c.boxes.map { it.second.id }.toSet()
        selectionSlot = to
    }

    private fun currentImages(): List<PageImage> = liveImages ?: pages[editor.notebook.page]?.images.orEmpty()

    private fun carrying() = lassoMode == LassoMode.MOVE && moveShapes != null && (imageSelection.isNotEmpty() || boxSelection.isNotEmpty())

    private fun drawCarried(canvas: Canvas, r: RectF) {
        val st = pages[editor.notebook.page] ?: return
        val ox = moveDx * r.width(); val oy = moveDy * r.height()
        paint.reset(); paint.isAntiAlias = true; paint.isFilterBitmap = true
        for (img in imageBase.orEmpty()) {
            if (img.id !in imageSelection) continue
            val bitmap = st.bitmaps[img.id]?.takeUnless { it.isRecycled } ?: continue
            canvas.drawBitmap(bitmap, null, RectF(r.left + img.bounds.left * r.width() + ox, r.top + img.bounds.top * r.height() + oy,
                r.left + img.bounds.right * r.width() + ox, r.top + img.bounds.bottom * r.height() + oy), paint)
        }
        val boxes = textBase.orEmpty().filter { it.id in boxSelection }
        if (boxes.isNotEmpty()) typedPainter.draw(canvas, RectF(r).apply { offset(ox, oy) }, boxes, darkInk)
        paint.reset(); paint.isAntiAlias = true
    }
    private fun currentText(): List<TypedBlock> = liveText ?: pages[editor.notebook.page]?.text.orEmpty()

    private fun boxAt(p: Point): TypedBlock? = currentText().lastOrNull { b ->
        b.role == TextRole.BOX && p.x in b.bounds.left..b.bounds.right && p.y in b.bounds.top..b.bounds.bottom
    }

    private fun shifted(b: TypedBlock, dx: Float, dy: Float) =
        b.copy(bounds = Region(b.bounds.left + dx, b.bounds.top + dy, b.bounds.right + dx, b.bounds.bottom + dy))

    private fun commitBoxes(slot: Int, next: List<TypedBlock>) {
        val before = textBase.orEmpty().associateBy { it.id }
        val changed = next.filter { b -> b.id in boxSelection && before[b.id]?.bounds != b.bounds }
        pages[slot]?.let { it.text = next; it.dirty = true }
        if (changed.isNotEmpty()) source.textBoxesChanged(slot, changed, emptyList())
    }

    val hasSelection get() = (selection.isNotEmpty() || imageSelection.isNotEmpty() || boxSelection.isNotEmpty()) &&
        selectionSlot == editor.notebook.page

    var lockedIds: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            if (hasSelection && !selectionLocked && (imageSelection.any { it in value } || boxSelection.any { it in value })) {
                imageSelection = imageSelection - value; boxSelection = boxSelection - value
                if (selection.isEmpty() && imageSelection.isEmpty() && boxSelection.isEmpty()) selectionSlot = -1
                source.selectionChanged()
            }
            invalidate()
        }

    val selectionLocked get() = hasSelection && selection.isEmpty() && (imageSelection.isNotEmpty() || boxSelection.isNotEmpty()) &&
        imageSelection.all { it in lockedIds } && boxSelection.all { it in lockedIds }

    val selectedObjectIds: Set<String> get() = if (hasSelection) imageSelection + boxSelection else emptySet()

    fun selectObject(slot: Int, id: String) {
        if (slot != editor.notebook.page) return
        val image = currentImages().any { it.id == id }
        val box = !image && currentText().any { it.id == id && it.role == TextRole.BOX }
        if (!image && !box) return
        selection = emptySet(); noteSelection = emptySet()
        imageSelection = if (image) setOf(id) else emptySet(); boxSelection = if (box) setOf(id) else emptySet()
        selectionSlot = slot
        invalidate(); source.selectionChanged()
    }
    val hasBoxSelection get() = boxSelection.isNotEmpty() && selectionSlot == editor.notebook.page
    fun selectedBoxes(): List<TypedBlock> = if (!hasBoxSelection) emptyList() else currentText().filter { it.id in boxSelection }
    fun selectedImages(): List<PageImage> = if (!hasSelection) emptyList() else currentImages().filter { it.id in imageSelection }
    fun pageImageCount(): Int = currentImages().size
    val hasInkSelection get() = selection.isNotEmpty() && selectionSlot == editor.notebook.page

    fun selectedStrokes(): List<Stroke> = if (!hasSelection) emptyList() else editor.strokes.filterIndexed { i, _ -> i in selection }

    fun selectionBounds(strokes: List<Stroke> = editor.strokes, indices: Set<Int> = selection,
                        images: List<PageImage> = currentImages(), imageIds: Set<String> = imageSelection,
                        clamp: Boolean = lassoMode != LassoMode.MOVE, boxes: List<TypedBlock> = currentText(),
                        boxIds: Set<String> = boxSelection): Region? {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE; var any = false
        val aspect = aspectOf(editor.notebook.page)
        for (i in indices) {
            val s = strokes.getOrNull(i) ?: continue
            val padX = s.width / 2; val padY = s.width * aspect / 2
            for (p in s.points) { any = true; l = min(l, p.x - padX); t = min(t, p.y - padY); r = max(r, p.x + padX); b = max(b, p.y + padY) }
        }
        for (img in images) if (img.id in imageIds) {
            any = true; l = min(l, img.bounds.left); t = min(t, img.bounds.top); r = max(r, img.bounds.right); b = max(b, img.bounds.bottom)
        }
        for (box in boxes) if (box.id in boxIds) {
            any = true; l = min(l, box.bounds.left); t = min(t, box.bounds.top); r = max(r, box.bounds.right); b = max(b, box.bounds.bottom)
        }
        if (!any) return null
        return if (clamp) Region(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f)) else Region(l, t, r, b)
    }

    fun selectionOnScreen(): RectF? {
        if (!hasSelection) return null
        val area = selectionBounds(selectedInkNow()) ?: return null
        val page = rectOf(editor.notebook.page) ?: return null
        return RectF(page.left + area.left * page.width(), page.top + area.top * page.height(),
            page.left + area.right * page.width(), page.top + area.bottom * page.height())
    }

    fun clearSelection(notify: Boolean = true) {
        if (selection.isEmpty() && imageSelection.isEmpty() && boxSelection.isEmpty() && lassoPath == null) return
        if (liveImages != null || liveText != null) { pages[editor.notebook.page]?.dirty = true; dryDirty = true }
        selection = emptySet(); imageSelection = emptySet(); boxSelection = emptySet(); selectionSlot = -1; lassoPath = null; lassoMode = LassoMode.NONE
        noteSelection = emptySet()
        lassoBase = null; imageBase = null; liveImages = null; textBase = null; liveText = null
        invalidate()
        if (notify) source.selectionChanged()
    }

    fun selectAll() {
        selection = editor.strokes.indices.toSet(); selectionSlot = editor.notebook.page
        imageSelection = currentImages().filter { it.id !in lockedIds }.map { it.id }.toSet()
        boxSelection = currentText().filter { it.role == TextRole.BOX && it.id !in lockedIds }.map { it.id }.toSet()
        invalidate(); source.selectionChanged()
    }

    fun transformSelection(change: (Stroke) -> Stroke) {
        if (!hasSelection) return
        val next = editor.strokes.mapIndexed { i, s -> if (i in selection) change(s) else s }
        val keep = selection; val keepImages = imageSelection; val keepBoxes = boxSelection; val keepNotes = noteSelection
        editor.changeInk(next)
        pageChanged(); selection = keep; imageSelection = keepImages; boxSelection = keepBoxes; noteSelection = keepNotes; selectionSlot = editor.notebook.page
        source.selectionChanged()
    }

    fun deleteSelection(): Boolean {
        if (!hasSelection) return false
        if (imageSelection.any { it in lockedIds } || boxSelection.any { it in lockedIds }) {
            imageSelection = imageSelection - lockedIds; boxSelection = boxSelection - lockedIds
            if (!hasSelection) { clearSelection(); return false }
        }
        val ids = imageSelection
        if (ids.isNotEmpty()) {
            val slot = editor.notebook.page
            val all = currentImages()
            val kept = all.filter { it.id !in ids }
            pages[slot]?.let { it.images = kept; it.dirty = true }
            source.imagesChanged(slot, kept, all.filter { it.id in ids })
        }
        val boxIds = boxSelection
        if (boxIds.isNotEmpty()) {
            val slot = editor.notebook.page
            val all = currentText()
            pages[slot]?.let { it.text = all.filter { b -> b.id !in boxIds }; it.dirty = true }
            source.textBoxesChanged(slot, emptyList(), all.filter { it.id in boxIds })
        }
        val inkGone = selection.isNotEmpty()
        val next = editor.strokes.filterIndexed { i, _ -> i !in selection }
        clearSelection(notify = false)
        if (inkGone) editor.changeInk(next)
        pageChanged()
        source.selectionChanged()
        return true
    }

    fun selectNear(at: Point): Boolean {
        val slot = editor.notebook.page
        val r = rectOf(slot) ?: return false
        val aspect = aspectOf(slot)
        val ink = editor.strokes
        val reach = dp(14f) / r.width()
        fun near(s: Stroke): Boolean {
            val pad = reach + s.width / 2
            val pts = s.points
            if (pts.size == 1) return hypot(pts[0].x - at.x, (pts[0].y - at.y) / aspect) <= pad
            for (k in 1 until pts.size) {
                val ax = pts[k - 1].x; val ay = pts[k - 1].y / aspect; val bx = pts[k].x; val by = pts[k].y / aspect
                val px = at.x; val py = at.y / aspect
                val dx = bx - ax; val dy = by - ay
                val len = dx * dx + dy * dy
                val t = if (len < 1e-12f) 0f else (((px - ax) * dx + (py - ay) * dy) / len).coerceIn(0f, 1f)
                if (hypot(ax + t * dx - px, ay + t * dy - py) <= pad) return true
            }
            return false
        }
        val hits = ink.indices.filter { ink[it].tool != Tool.HIGHLIGHTER && ink[it].points.isNotEmpty() && near(ink[it]) }.toMutableSet()
        if (hits.isEmpty()) return false
        val boxes = ink.map { s ->
            var l = 1f; var t = 1f; var rr = 0f; var b = 0f
            for (q in s.points) { l = min(l, q.x); t = min(t, q.y); rr = max(rr, q.x); b = max(b, q.y) }
            RectF(l, t, rr, b)
        }
        repeat(2) {
            val group = RectF(boxes[hits.first()]).apply { hits.forEach { union(boxes[it]) } }
            group.inset(-.006f, -.006f * aspect)
            ink.indices.filterTo(hits) { it !in hits && ink[it].tool != Tool.HIGHLIGHTER && ink[it].points.isNotEmpty() && RectF.intersects(group, boxes[it]) }
        }
        selection = hits.toSet(); imageSelection = emptySet(); boxSelection = emptySet(); selectionSlot = slot
        invalidate(); source.selectionChanged()
        return true
    }

    fun pasted(slot: Int, inkStart: Int, boxes: List<TypedBlock>, images: List<PageImage>) {
        pageChanged(slot)
        if (slot == editor.notebook.page) {
            selection = (inkStart until editor.strokes.size).toSet()
            imageSelection = images.mapTo(mutableSetOf()) { it.id }
            boxSelection = boxes.mapTo(mutableSetOf()) { it.id }
            selectionSlot = slot
            pages[slot]?.let { page ->
                page.text = (page.text + boxes).distinctBy { it.id }
                page.images = (page.images + images).distinctBy { it.id }
                page.dirty = true
            }
        }
        if (images.isNotEmpty()) imagesChanged(slot)
        invalidate(); source.selectionChanged()
    }

    fun reorderSelection(front: Boolean) {
        if (!hasInkSelection) return
        val chosen = editor.strokes.filterIndexed { i, _ -> i in selection }
        val rest = editor.strokes.filterIndexed { i, _ -> i !in selection }
        val keepImages = imageSelection; val keepBoxes = boxSelection; val keepNotes = noteSelection
        val next = if (front) rest + chosen else chosen + rest
        if (next == editor.strokes) return
        editor.changeInk(next)
        pageChanged()
        selection = if (front) (rest.size until next.size).toSet() else chosen.indices.toSet()
        imageSelection = keepImages; boxSelection = keepBoxes; noteSelection = keepNotes; selectionSlot = editor.notebook.page
        invalidate(); source.selectionChanged()
    }

    private fun grabAt(x: Float, y: Float): LassoMode {
        if (selectionLocked) return LassoMode.DRAW
        val onScreen = selectionOnScreen()?.apply { inset(-dp(8f), -dp(8f)) } ?: return LassoMode.DRAW
        val corners = listOf(onScreen.left to onScreen.top, onScreen.right to onScreen.top, onScreen.right to onScreen.bottom, onScreen.left to onScreen.bottom)
        val corner = corners.indexOfFirst { (cx, cy) -> hypot(x - cx, y - cy) < dp(24f) }
        return when {
            selection.isNotEmpty() && hypot(x - onScreen.centerX(), y - (onScreen.top - dp(ROTATE_ARM))) < dp(24f) -> LassoMode.ROTATE
            corner >= 0 -> { scaleCorner = corner; LassoMode.SCALE }
            RectF(onScreen).apply { inset(-dp(10f), -dp(10f)) }.contains(x, y) -> LassoMode.MOVE
            else -> LassoMode.DRAW
        }
    }

    private fun startLasso(p: Point, x: Float, y: Float) {
        lassoMode = grabAt(x, y)
        moveShapes = null; moveRest = null; moveDx = 0f; moveDy = 0f
        if (lassoMode == LassoMode.DRAW) {
            selection = emptySet(); imageSelection = emptySet(); boxSelection = emptySet(); selectionSlot = -1; noteSelection = emptySet()
            rectLasso = input.lassoRect
            lassoPath = mutableListOf(p)
            source.selectionChanged()
        } else { lassoBase = editor.strokes; imageBase = currentImages(); textBase = currentText() }
    }

    private fun imageAt(p: Point): PageImage? = currentImages().lastOrNull { img ->
        p.x in img.bounds.left..img.bounds.right && p.y in img.bounds.top..img.bounds.bottom
    }

    private fun lassoMove(p: Point) {
        val anchor = origin ?: return
        when (lassoMode) {
            LassoMode.DRAW -> lassoPath?.let {
                if (rectLasso) {
                    it.clear(); it.add(anchor); it.add(Point(p.x, anchor.y)); it.add(p); it.add(Point(anchor.x, p.y))
                } else InkGeometry.extendLasso(it, p, pageWidth, pageWidth / aspectOf(editor.notebook.page))
            }
            LassoMode.ROTATE -> lassoBase?.let { base ->
                val box = selectionBounds(base, selection, imageBase.orEmpty(), boxes = textBase.orEmpty()) ?: return
                val aspect = aspectOf(editor.notebook.page)
                val cx = (box.left + box.right) / 2; val cy = (box.top + box.bottom) / 2
                var angle = kotlin.math.atan2((p.y - cy) / aspect, p.x - cx) - kotlin.math.atan2((anchor.y - cy) / aspect, anchor.x - cx)
                val quarter = (Math.PI / 2).toFloat()
                val nearest = Math.round(angle / quarter) * quarter
                if (kotlin.math.abs(angle - nearest) < Math.toRadians(4.0).toFloat()) angle = nearest
                rotation = angle
                remaining = InkGeometry.rotateSelection(base, selection, cx, cy, angle, aspect)
                imageBase?.let { imgs ->
                    val c = kotlin.math.cos(angle); val sn = kotlin.math.sin(angle)
                    liveImages = imgs.map { img ->
                        if (img.id !in imageSelection) img else {
                            val mx = (img.bounds.left + img.bounds.right) / 2 - cx; val my = ((img.bounds.top + img.bounds.bottom) / 2 - cy) / aspect
                            val nx = cx + mx * c - my * sn; val ny = cy + (mx * sn + my * c) * aspect
                            val hw = (img.bounds.right - img.bounds.left) / 2; val hh = (img.bounds.bottom - img.bounds.top) / 2
                            img.copy(bounds = Region(nx - hw, ny - hh, nx + hw, ny + hh))
                        }
                    }
                }
                if (boxSelection.isNotEmpty()) textBase?.let { blocks ->
                    val c = kotlin.math.cos(angle); val sn = kotlin.math.sin(angle)
                    liveText = blocks.map { b ->
                        if (b.id !in boxSelection) b else {
                            val mx = (b.bounds.left + b.bounds.right) / 2 - cx; val my = ((b.bounds.top + b.bounds.bottom) / 2 - cy) / aspect
                            val moved = shifted(b, cx + mx * c - my * sn - (cx + mx), cy + (mx * sn + my * c) * aspect - (cy + my * aspect))
                            val mb = moved.bounds
                            shifted(moved, within(0f, -mb.left, 1f - mb.right), within(0f, -mb.top, 1f - mb.bottom))
                        }
                    }
                }
                pages[editor.notebook.page]?.let { setInk(it, remaining!!); if (imageSelection.isNotEmpty() || boxSelection.isNotEmpty()) it.dirty = true }; dryDirty = true
            }
            LassoMode.MOVE -> lassoBase?.let { base ->
                val dx = p.x - anchor.x; val dy = p.y - anchor.y
                moveDx = dx; moveDy = dy
                remaining = base.mapIndexed { i, s -> if (i !in selection) s else s.copy(points = s.points.map { q -> q.copy(x = q.x + dx, y = q.y + dy) }) }
                imageBase?.let { imgs ->
                    liveImages = imgs.map { if (it.id !in imageSelection) it else it.copy(bounds = Region(it.bounds.left + dx,
                        it.bounds.top + dy, it.bounds.right + dx, it.bounds.bottom + dy)) }
                }
                if (boxSelection.isNotEmpty()) textBase?.let { blocks ->
                    liveText = blocks.map { if (it.id !in boxSelection) it else shifted(it, dx, dy) }
                }
                if (moveShapes == null) {
                    val aspect = aspectOf(editor.notebook.page)
                    moveShapes = base.filterIndexed { i, _ -> i in selection }.map { it to StrokeRenderer.build(it, aspect) }
                    val rest = base.filterIndexed { i, _ -> i !in selection }
                    moveRest = rest
                    pages[editor.notebook.page]?.let { st ->
                        setInk(st, rest)
                        if (imageSelection.isNotEmpty() || boxSelection.isNotEmpty()) st.dirty = true
                    }
                }
                dryDirty = true
            }
            LassoMode.SCALE -> lassoBase?.let { base ->
                val box = selectionBounds(base, selection, imageBase.orEmpty(), boxes = textBase.orEmpty(), clamp = false) ?: return
                val fx0 = if (scaleCorner == 1 || scaleCorner == 2) box.left else box.right
                val fy0 = if (scaleCorner >= 2) box.top else box.bottom
                fun factor(now: Float, start: Float, fixed: Float): Float {
                    val d = start - fixed
                    return if (kotlin.math.abs(d) < .002f) 1f else ((now - fixed) / d).coerceIn(.1f, 8f)
                }
                val sx = factor(p.x, anchor.x, fx0); val sy = factor(p.y, anchor.y, fy0)
                val boxesOnly = selection.isEmpty() && imageSelection.isEmpty()
                val uniform = !boxesOnly && (input.keepRatio || selection.isEmpty())
                val k = if (!uniform) 0f else {
                    val aspect = aspectOf(editor.notebook.page)
                    val vx = anchor.x - fx0; val vy = (anchor.y - fy0) / aspect
                    val wx = p.x - fx0; val wy = (p.y - fy0) / aspect
                    val len = vx * vx + vy * vy
                    if (len < 1e-6f) 1f else ((wx * vx + wy * vy) / len).coerceIn(.1f, 8f)
                }
                val fx = if (k > 0f) k else sx; val fy = if (k > 0f) k else sy
                remaining = base.mapIndexed { i, s ->
                    if (i !in selection) s else s.copy(width = s.width * kotlin.math.sqrt(fx * fy), points = s.points.map { q ->
                        q.copy(x = (fx0 + (q.x - fx0) * fx).coerceIn(0f, 1f), y = (fy0 + (q.y - fy0) * fy).coerceIn(0f, 1f))
                    })
                }
                imageBase?.let { imgs ->
                    liveImages = imgs.map { if (it.id !in imageSelection) it else {
                        val a = fx0 + (it.bounds.left - fx0) * fx; val b = fx0 + (it.bounds.right - fx0) * fx
                        val c = fy0 + (it.bounds.top - fy0) * fy; val d = fy0 + (it.bounds.bottom - fy0) * fy
                        it.copy(bounds = kr.penlens.storage.PageImages.clamp(Region(min(a, b), min(c, d), max(a, b), max(c, d))))
                    } }
                }
                if (boxSelection.isNotEmpty()) textBase?.let { blocks ->
                    val logicalH = TypedBlockPainter.logicalHeight(aspectOf(editor.notebook.page)) ?: 1414f
                    liveText = blocks.map { b -> if (b.id !in boxSelection) b else {
                        val a = fx0 + (b.bounds.left - fx0) * fx; val bb = fx0 + (b.bounds.right - fx0) * fx
                        val c = fy0 + (b.bounds.top - fy0) * fy; val d = fy0 + (b.bounds.bottom - fy0) * fy
                        val left = min(a, bb).coerceIn(0f, .94f); val top = min(c, d).coerceIn(0f, .99f)
                        val right = max(max(a, bb), left + .06f).coerceAtMost(1f)
                        val textH = (TypedBlockPainter.height(b.text, b.rich, (right - left) * TypedBlockPainter.LOGICAL_W) + 1f) / logicalH
                        b.copy(bounds = Region(left, top, right, max(max(c, d), top + max(.01f, textH)).coerceAtMost(1f)))
                    } }
                }
                pages[editor.notebook.page]?.let { setInk(it, remaining!!); if (imageSelection.isNotEmpty() || boxSelection.isNotEmpty()) it.dirty = true }; dryDirty = true
            }
            LassoMode.NONE -> {}
        }
    }

    private fun finishLasso() {
        when (lassoMode) {
            LassoMode.DRAW -> {
                val path = lassoPath.orEmpty()
                var length = 0f
                for (i in 1 until path.size) length += hypot(path[i].x - path[i - 1].x, path[i].y - path[i - 1].y)
                selection = if (path.size > 2) InkGeometry.selectLasso(editor.strokes, path, input.lassoPartial) else emptySet()
                imageSelection = if (length < .015f) {
                    listOfNotNull(origin?.let(::imageAt)?.id).toSet()
                } else currentImages().filter { img ->
                    img.id !in lockedIds && InkGeometry.inside(path, (img.bounds.left + img.bounds.right) / 2, (img.bounds.top + img.bounds.bottom) / 2)
                }.map { it.id }.toSet()
                if (length < .015f && imageSelection.isNotEmpty()) selection = emptySet()
                boxSelection = if (length < .015f) {
                    if (imageSelection.isEmpty()) listOfNotNull(origin?.let(::boxAt)?.id).toSet() else emptySet()
                } else currentText().filter { b ->
                    b.role == TextRole.BOX && b.id !in lockedIds && InkGeometry.inside(path, (b.bounds.left + b.bounds.right) / 2, (b.bounds.top + b.bounds.bottom) / 2)
                }.map { it.id }.toSet()
                if (length < .015f && boxSelection.isNotEmpty()) selection = emptySet()
                selectionSlot = if (selection.isEmpty() && imageSelection.isEmpty() && boxSelection.isEmpty()) -1 else editor.notebook.page
                noteSelection = if (length < .015f || selectionSlot < 0) emptySet()
                    else source.noteTabs(editor.notebook.page).filter { (_, at) -> InkGeometry.inside(path, at.x, at.y) }.map { it.first }.toSet()
                lassoPath = null
            }
            LassoMode.MOVE -> {
                removeCallbacks(edgeRoll); rollSince = 0L
                moveShapes = null; moveRest = null
                val base = lassoBase
                if (base == null || !dropElsewhere(base)) settleMove(base)
            }
            LassoMode.SCALE, LassoMode.ROTATE -> {
                rotation = 0f
                val next = remaining
                val keep = selection
                val keepImages = imageSelection
                val keepBoxes = boxSelection; val keepNotes = noteSelection
                val slot = editor.notebook.page
                val inkMoved = next != null && next != editor.strokes
                if (inkMoved) editor.changeInk(next!!)
                remaining = null
                val moved = liveImages
                val wasLive = moved != null || liveText != null
                if (moved != null && moved != imageBase) {
                    pages[slot]?.let { it.images = moved; it.dirty = true }
                    source.imagesChanged(slot, moved, emptyList())
                }
                liveText?.let { if (it != textBase) commitBoxes(slot, it) }
                liveImages = null; imageBase = null; liveText = null; textBase = null
                if (wasLive) pages[slot]?.dirty = true
                pageChanged()
                selection = keep; imageSelection = keepImages; boxSelection = keepBoxes; noteSelection = keepNotes; selectionSlot = slot
                if (inkMoved) source.inkEdited(slot)
            }
            LassoMode.NONE -> {}
        }
        lassoMode = LassoMode.NONE; lassoBase = null
        source.selectionChanged()
    }

    private fun groupBox(strokes: List<Stroke>, images: List<PageImage>, boxes: List<TypedBlock> = emptyList()): Region? {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE; var any = false
        for (i in selection) for (q in strokes.getOrNull(i)?.points.orEmpty()) {
            any = true; l = min(l, q.x); t = min(t, q.y); r = max(r, q.x); b = max(b, q.y)
        }
        for (img in images) if (img.id in imageSelection) {
            any = true; l = min(l, img.bounds.left); t = min(t, img.bounds.top); r = max(r, img.bounds.right); b = max(b, img.bounds.bottom)
        }
        for (box in boxes) if (box.id in boxSelection) {
            any = true; l = min(l, box.bounds.left); t = min(t, box.bounds.top); r = max(r, box.bounds.right); b = max(b, box.bounds.bottom)
        }
        return if (any) Region(l, t, r, b) else null
    }

    private fun within(shift: Float, low: Float, high: Float): Float = if (low > high) 0f else shift.coerceIn(low, high)

    private fun settleMove(base: List<Stroke>?) {
        val slot = editor.notebook.page
        val wasLive = liveImages != null || liveText != null
        val keep = selection
        val keepImages = imageSelection
        val keepBoxes = boxSelection; val keepNotes = noteSelection
        val box = groupBox(base.orEmpty(), imageBase.orEmpty(), textBase.orEmpty())
        val dx = if (box == null) 0f else within(moveDx, -box.left, 1f - box.right)
        val dy = if (box == null) 0f else within(moveDy, -box.top, 1f - box.bottom)
        val next = base?.mapIndexed { i, st -> if (i !in keep || (dx == 0f && dy == 0f)) st else st.copy(points = st.points.map { q -> q.copy(x = q.x + dx, y = q.y + dy) }) }
        val moved = imageBase?.map { if (it.id !in keepImages) it else it.copy(bounds = Region(it.bounds.left + dx, it.bounds.top + dy,
            it.bounds.right + dx, it.bounds.bottom + dy)) }
        val inkMoved = next != null && next != editor.strokes
        val notesMoved = if (noteSelection.isEmpty() || dy == 0f) null else source.notesCarried(
            source.noteTabs(slot).filter { it.first in noteSelection }.map { (id, at) -> Triple(id, slot, (at.y + dy).coerceIn(.02f, .98f)) })
        if (inkMoved) editor.changeInk(next!!, null, notesMoved) else if (notesMoved != null) editor.recordOther(notesMoved)
        remaining = null
        if (moved != null && moved != imageBase) {
            pages[slot]?.let { it.images = moved; it.dirty = true }
            source.imagesChanged(slot, moved, emptyList())
        }
        val movedText = textBase?.map { if (it.id !in keepBoxes || (dx == 0f && dy == 0f)) it else shifted(it, dx, dy) }
        if (movedText != null && movedText != textBase) commitBoxes(slot, movedText)
        liveImages = null; imageBase = null; liveText = null; textBase = null
        if (wasLive) pages[slot]?.dirty = true
        pageChanged()
        selection = keep; imageSelection = keepImages; boxSelection = keepBoxes; noteSelection = keepNotes; selectionSlot = slot
        if (inkMoved) source.inkEdited(slot)
    }

    private fun dropElsewhere(base: List<Stroke>): Boolean {
        if (selection.isEmpty() && imageSelection.isEmpty() && boxSelection.isEmpty()) return false
        val from = editor.notebook.page
        val a = rectOf(from) ?: return false
        val group = groupBox(base, imageBase ?: currentImages(), textBase ?: currentText()) ?: return false
        val cx = a.left + ((group.left + group.right) / 2 + moveDx) * a.width()
        val cy = a.top + ((group.top + group.bottom) / 2 + moveDy) * a.height()
        val index = pageAt(cx, cy, nearest = true)
        if (index < 0) return false
        val to = slots[index]
        if (to == from) return false
        val b = rectOf(to) ?: return false
        val k = a.width() / b.width()
        land(base, from, to, carriedTo(base, to, k) { x, y ->
            Point((a.left + (x + moveDx) * a.width() - b.left) / b.width(), (a.top + (y + moveDy) * a.height() - b.top) / b.height())
        })
        dryDirty = true
        invalidate()
        source.pageFocused(to)
        source.inkMovedAcross(from, to, false)
        return true
    }

    private fun drawSelectionOverlay(canvas: Canvas, page: RectF) {
        val path = lassoPath
        if (path != null && path.size > 1) {
            val shape = lassoOutline
            shape.rewind()
            shape.fillType = Path.FillType.WINDING
            path.forEachIndexed { i, p ->
                val x = page.left + p.x * page.width(); val y = page.top + p.y * page.height()
                if (i == 0) shape.moveTo(x, y) else shape.lineTo(x, y)
            }
            paint.reset(); paint.isAntiAlias = true
            paint.style = Paint.Style.FILL; paint.color = (accent and 0xFFFFFF) or 0x12000000
            canvas.drawPath(shape, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.6f); paint.color = accent
            paint.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
            canvas.drawPath(shape, paint)
            paint.pathEffect = null
        }
        if (!hasSelection) return
        val box = selectionOnScreen() ?: return
        if (selectionLocked) { drawLockedFrame(canvas, box); return }
        if (selection.size <= GLOW_LIMIT) {
            val ink = selectedInkNow()
            val bounds = RectF(box).apply { inset(-dp(12f), -dp(12f)) }
            val layer = canvas.saveLayerAlpha(bounds, 0x36)
            paint.reset(); paint.isAntiAlias = true
            paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
            paint.color = accent or 0xFF000000.toInt()
            for (i in selection) {
                val st = ink.getOrNull(i) ?: continue
                if (st.points.isEmpty()) continue
                paint.strokeWidth = (st.width * page.width() + dp(4f)).coerceAtLeast(dp(5f))
                val line = Path()
                st.points.forEachIndexed { k, q ->
                    val x = page.left + q.x * page.width(); val y = page.top + q.y * page.height()
                    if (k == 0) line.moveTo(x, y) else line.lineTo(x, y)
                }
                if (st.points.size == 1) line.lineTo(page.left + st.points[0].x * page.width() + .1f, page.top + st.points[0].y * page.height())
                canvas.drawPath(line, paint)
            }
            canvas.restoreToCount(layer)
        }
        if (boxSelection.isNotEmpty()) {
            paint.reset(); paint.isAntiAlias = true
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.2f); paint.color = accent
            paint.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
            for (b in currentText()) if (b.id in boxSelection) canvas.drawRect(page.left + b.bounds.left * page.width(),
                page.top + b.bounds.top * page.height(), page.left + b.bounds.right * page.width(), page.top + b.bounds.bottom * page.height(), paint)
            paint.pathEffect = null
        }
        box.inset(-dp(8f), -dp(8f))
        paint.reset(); paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.4f); paint.color = accent
        canvas.drawRect(box, paint)
        if (selection.isNotEmpty()) {
            val hx = box.centerX(); val hy = box.top - dp(ROTATE_ARM)
            canvas.drawLine(hx, box.top, hx, hy + dp(11f), paint)
            paint.style = Paint.Style.FILL; paint.color = Color.WHITE
            canvas.drawCircle(hx, hy, dp(11f), paint)
            paint.style = Paint.Style.STROKE; paint.color = accent; paint.strokeWidth = dp(1.6f)
            canvas.drawCircle(hx, hy, dp(11f), paint)
            val r = dp(5.5f)
            canvas.drawArc(RectF(hx - r, hy - r, hx + r, hy + r), -60f, 280f, false, paint)
            val ax = hx + r * kotlin.math.cos(Math.toRadians(-60.0)).toFloat(); val ay = hy + r * kotlin.math.sin(Math.toRadians(-60.0)).toFloat()
            canvas.drawLine(ax, ay, ax + dp(3.5f), ay - dp(.5f), paint)
            canvas.drawLine(ax, ay, ax + dp(.5f), ay - dp(3.5f), paint)
            if (rotation != 0f) {
                val deg = Math.round(Math.toDegrees(rotation.toDouble())).toInt()
                paint.style = Paint.Style.FILL; paint.color = accent; paint.textSize = dp(12f); paint.textAlign = Paint.Align.LEFT
                canvas.drawText("${deg}°", hx + dp(16f), hy + dp(4f), paint)
            }
        }
        for ((cx, cy) in listOf(box.left to box.top, box.right to box.top, box.right to box.bottom, box.left to box.bottom)) {
            paint.style = Paint.Style.FILL; paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, dp(7f), paint)
            paint.style = Paint.Style.STROKE; paint.color = accent; paint.strokeWidth = dp(1.6f)
            canvas.drawCircle(cx, cy, dp(7f), paint)
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawLockedFrame(canvas: Canvas, box: RectF) {
        box.inset(-dp(6f), -dp(6f))
        paint.reset(); paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.4f); paint.color = accent
        paint.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
        canvas.drawRect(box, paint)
        paint.pathEffect = null
        val cx = box.right; val cy = box.top; val r = dp(13f)
        paint.style = Paint.Style.FILL; paint.color = accent or 0xFF000000.toInt()
        canvas.drawCircle(cx, cy, r, paint)
        paint.color = Color.WHITE
        val bw = dp(10f); val bh = dp(7.5f); val top = cy - dp(1.5f)
        canvas.drawRoundRect(RectF(cx - bw / 2, top, cx + bw / 2, top + bh), dp(1.5f), dp(1.5f), paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.8f); paint.strokeCap = Paint.Cap.ROUND
        val sr = dp(3.2f)
        canvas.drawArc(RectF(cx - sr, top - sr * 1.9f, cx + sr, top + sr * .1f), 180f, 180f, false, paint)
        canvas.drawLine(cx - sr, top - sr * .9f, cx - sr, top, paint)
        canvas.drawLine(cx + sr, top - sr * .9f, cx + sr, top, paint)
        paint.reset(); paint.isAntiAlias = true
    }

    private var rotation = 0f

    private val tileTask = Runnable { requestTiles() }
    private fun scheduleTiles() {
        removeCallbacks(tileTask)
        if (source.isPdf() && zoom > 1.25f) postDelayed(tileTask, 180)
    }

    private fun requestTiles() {
        if (!source.isPdf() || zoom <= 1.25f || pinching || panning) return
        val range = visibleRange()
        if (range.isEmpty()) return
        val i = pageAt(width / 2f, height / 2f, nearest = true).coerceIn(range.first, range.last)
        val slot = slots[i]
        val page = pageRect(i)
        val visible = RectF(max(0f, page.left), max(0f, page.top), min(width.toFloat(), page.right), min(height.toFloat(), page.bottom))
        if (visible.isEmpty) return
        val clip = Rect((visible.left - page.left).toInt(), (visible.top - page.top).toInt(),
            (visible.right - page.left).toInt(), (visible.bottom - page.top).toInt())
        val widthPx = page.width().toInt()
        val area = RectF(clip.left / page.width(), clip.top / page.height(), clip.right / page.width(), clip.bottom / page.height())
        val state = pages[slot] ?: return
        val dark = darkInk
        val request = ++state.tileRequest
        source.pdfRegion(slot, widthPx, clip, dark) { bmp ->
            val st = pages[slot]
            if (st !== state || state.tileRequest != request || state.dark != dark || darkInk != dark) {
                bmp?.recycle(); return@pdfRegion
            }
            if (bmp == null || st == null) return@pdfRegion
            st.tile?.takeIf { it !== bmp }?.recycle()
            st.tile = bmp; st.tileArea = area; st.dirty = true; dryDirty = true; invalidate()
        }
    }

    internal fun canInsertText(area: Region, value: String) =
        TypedBlockPainter.fits(1450f, 1450f / inkPageAspect(), area, value)

    fun selectionPicture(): Bitmap? {
        if (!hasSelection || selectionSlot != editor.notebook.page) return null
        val slot = editor.notebook.page
        val area = selectionBounds(clamp = true) ?: return null
        val span = (area.right - area.left).coerceAtLeast(.01f)
        val bitmaps = pages[slot]?.bitmaps.orEmpty()
        val page = PagePainter.Page(aspectOf(slot), null, null,
            currentText().filter { it.id in boxSelection }, editor.strokes.filterIndexed { i, _ -> i in selection }, false,
            currentImages().filter { it.id in imageSelection }.mapNotNull { img -> bitmaps[img.id]?.let { img.bounds to it } }, Color.WHITE)
        return PagePainter.image(page, area, (1600 / span).toInt().coerceIn(1450, 6400))
    }

    fun crop(area: Region, includeTyped: Boolean = true, slot: Int = editor.notebook.page, includeInk: Boolean = true): Bitmap {
        val st = pages[slot]
        val lightCopy = if (source.isPdf() && st?.dark == true) st.bitmap?.let { NoteColors.darkCopy(it) } else null
        val pdf = if (source.isPdf()) source.pdfCached(slot, 1450, false) ?: lightCopy ?: st?.bitmap else null
        val text = if (!includeTyped) emptyList() else st?.takeIf { it.loaded }?.text
            ?: runCatching { source.text(slot) }.getOrDefault(emptyList())
        val ink = if (!includeInk) emptyList() else if (slot == editor.notebook.page) editor.strokes else st?.takeIf { it.loaded }?.ink ?: source.storedInk(slot)
        val (imgs, bmps) = st?.takeIf { it.loaded }?.let { (if (slot == editor.notebook.page) currentImages() else it.images) to it.bitmaps }
            ?: readImages(slot)
        val page = PagePainter.Page(aspectOf(slot), if (source.isPdf()) null else source.template(), pdf, text, ink,
            source.isPdf() && pdf == null, imgs.mapNotNull { img -> bmps[img.id]?.let { img.bounds to it } },
            if (source.isPdf()) Color.WHITE else source.background())
        return try { PagePainter.image(page, area, 1450) } finally { lightCopy?.recycle() }
    }

    fun snapshotViewport(maxEdge: Int = 1600): Bitmap? {
        if (width <= 0 || height <= 0 || slots.isEmpty()) return null
        val scale = min(1f, maxEdge / max(width, height).toFloat())
        val bitmap = Bitmap.createBitmap((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        c.scale(scale, scale)
        drawDocument(c, visibleRange(), direct = true, screen = false)
        return bitmap
    }

    fun visibleSlots(): List<Int> = visibleRange().map { slots[it] }

    fun hasRenderedPage(slot: Int = editor.notebook.page): Boolean = !source.isPdf() || pages[slot]?.broken != true

    fun withPageImage(slot: Int, then: (Boolean) -> Unit) {
        if (!source.isPdf() || source.pdfCached(slot, 1450, false) != null || pages[slot]?.bitmap != null) { then(true); return }
        if (pages[slot]?.broken == true) { then(false); return }
        source.pdf(slot, 1450, false) { bitmap -> post { then(bitmap != null) } }?.let { then(true) }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        penNear = false
        removeCallbacks(holdCheck); removeCallbacks(fingerHold); removeCallbacks(edgeRoll); removeCallbacks(tileTask)
        probe?.stop(); probe = null
    }

    fun release() {
        loader.shutdownNow()
        removeCallbacks(mergeFresh)
        pages.values.forEach { discard(it); it.tile?.recycle() }
        pages.clear()
        dryNode.discardDisplayList()
    }

    companion object {
        const val MIN_ZOOM = .4f
        const val MAX_ZOOM = 5f
        private const val HOLD_MS = 550L
        private const val PALM_MS = 300L
        private const val BAR_SHOW_MS = 1600L
        private const val BAR_FADE_MS = 350L
        private const val FRESH_MAX = 120
        private const val FRESH_IDLE_MS = 1500L
        private const val LAYER_STROKES = 80
        private const val LAYER_MAX_SIDE = 4096
        private const val BAND_PX = 256
        private const val BAND_SLACK = 2f
    }
}
