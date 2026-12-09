package kr.penlens.artifact

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class ArtifactInkMode { VIEW, PEN, HIGHLIGHT, ERASE, AREA_ERASE, LASSO }

internal fun stylusButtonHeld(event: MotionEvent) =
    event.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0

internal class ArtifactInkView(
    context: Context,
    initial: List<ArtifactStroke>,
    private val viewport: () -> Triple<Float, Float, Float>,
    private val changed: (List<ArtifactStroke>) -> Unit,
    private val limited: () -> Unit
) : View(context) {
    private data class Shape(val path: Path, val bounds: RectF)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF355890.toInt()
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var paths = initial.map(::shape).toMutableList()
    private var lines = initial.toMutableList()
    private val undo = ArrayDeque<List<ArtifactStroke>>()
    private val redo = ArrayDeque<List<ArtifactStroke>>()
    private var current: MutableList<ArtifactPoint>? = null
    private var currentPath: Path? = null
    private var erasedBefore: List<ArtifactStroke>? = null
    private var active = -1
    private var activeMode = ArtifactInkMode.VIEW
    private var lastErasePoint: ArtifactPoint? = null
    private var reportedLimit = false
    private var polygon: MutableList<ArtifactPoint>? = null
    private var selected = emptySet<Int>()
    private var selectionBounds: RectF? = null
    private var dragStart: ArtifactPoint? = null
    private var dragX = 0f
    private var dragY = 0f
    var onSelectionChanged: ((Boolean) -> Unit)? = null
    private var activeTool = MotionEvent.TOOL_TYPE_UNKNOWN
    private var activeHighlighter = false
    private var activeStyle: ArtifactInkStyle? = null
    var penStyle = ArtifactInkStyle.PEN
    var highlightStyle = ArtifactInkStyle.HIGHLIGHT
    private val inputPrefs = context.getSharedPreferences("penlens-ink-input", 0)
    private var points = initial.sumOf { it.points.size }
    var mode = ArtifactInkMode.VIEW
        set(value) {
            if (field != value) {
                cancel()
                clearSelection()
                field = value
            }
        }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun lastPoint(): ArtifactPoint? = lines.lastOrNull()?.points?.lastOrNull()

    fun undo() {
        cancel()
        clearSelection()
        val previous = undo.removeLastOrNull() ?: return
        redo.addLast(lines.toList())
        restore(previous)
        changed(lines.toList())
    }

    fun redo() {
        cancel()
        clearSelection()
        val next = redo.removeLastOrNull() ?: return
        undo.addLast(lines.toList())
        restore(next)
        changed(lines.toList())
    }

    fun deleteSelection(): Boolean {
        if (active != -1 || selected.isEmpty()) return false
        val previous = lines.toList()
        val kept = previous.filterIndexed { index, _ -> index !in selected }
        clearSelection()
        remember(previous)
        restore(kept)
        changed(lines.toList())
        return true
    }

    private fun clearSelection() {
        selected = emptySet()
        selectionBounds = null
        onSelectionChanged?.invoke(false)
        invalidate()
    }

    private fun refreshSelection(indices: Set<Int>) {
        selected = indices
        var x1 = Float.POSITIVE_INFINITY
        var y1 = Float.POSITIVE_INFINITY
        var x2 = Float.NEGATIVE_INFINITY
        var y2 = Float.NEGATIVE_INFINITY
        for (i in indices) for (p in lines[i].points) {
            x1 = min(x1, p.x); y1 = min(y1, p.y)
            x2 = max(x2, p.x); y2 = max(y2, p.y)
        }
        selectionBounds = if (indices.isEmpty()) null else RectF(x1,y1,x2,y2)
        onSelectionChanged?.invoke(indices.isNotEmpty())
        invalidate()
    }

    private fun restore(snapshot: List<ArtifactStroke>) {
        lines = snapshot.toMutableList()
        paths = lines.map(::shape).toMutableList()
        points = lines.sumOf { it.points.size }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val (sx, sy, scale) = viewport()
        if (scale <= 0f || !scale.isFinite()) return
        val visible = RectF(sx / scale, sy / scale, (sx + width) / scale, (sy + height) / scale)
        canvas.save()
        canvas.translate(-sx, -sy)
        canvas.scale(scale, scale)
        for (i in lines.indices) {
            val model = paths[i]
            val moving = dragStart != null && i in selected && (dragX != 0f || dragY != 0f)
            val box = if (moving) RectF(model.bounds).apply { offset(dragX,dragY) } else model.bounds
            if (!RectF.intersects(visible, box)) continue
            if (moving) {
                canvas.save()
                canvas.translate(dragX,dragY)
            }
            drawLine(canvas, lines[i].points, model.path, lines[i].highlighter, lines[i].resolvedStyle())
            if (moving) canvas.restore()
        }
        current?.let { drawLine(canvas, it, currentPath ?: return@let, activeHighlighter,
            activeStyle ?: if (activeHighlighter) ArtifactInkStyle.HIGHLIGHT else ArtifactInkStyle.PEN) }
        drawSelection(canvas,scale)
        canvas.restore()
    }

    private fun drawSelection(canvas: Canvas, scale: Float) {
        val padding = selectionPadding(scale)
        paint.color = 0xFF40619A.toInt()
        paint.strokeWidth = (resources.displayMetrics.density * 1.7f) / scale
        paint.style = Paint.Style.STROKE
        val dash = 5f * resources.displayMetrics.density / scale
        paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(dash,dash),0f)
        polygon?.takeIf { it.size > 1 }?.let { points ->
            val path = Path().apply {
                moveTo(points[0].x,points[0].y)
                for (i in 1 until points.size) lineTo(points[i].x,points[i].y)
            }
            canvas.drawPath(path,paint)
        }
        selectionBounds?.let { box ->
            val visibleBox = RectF(box).apply { inset(-padding,-padding); offset(dragX,dragY) }
            canvas.drawRoundRect(visibleBox,padding * .45f,padding * .45f,paint)
        }
        paint.pathEffect = null
    }

    private fun selectionPadding(scale: Float) = 10f * resources.displayMetrics.density / scale

    private fun drawLine(canvas: Canvas, points: List<ArtifactPoint>, path: Path, highlighter: Boolean, style: ArtifactInkStyle) {
        paint.color = if (highlighter) (style.color and 0x00FFFFFF) or 0x66000000 else style.color
        paint.strokeWidth = style.width
        if (points.size == 1) {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(points[0].x, points[0].y, paint.strokeWidth / 2f, paint)
        } else {
            paint.style = Paint.Style.STROKE
            canvas.drawPath(path, paint)
        }
    }

    private fun shape(stroke: ArtifactStroke): Shape {
        val ps = stroke.points
        val bounds = RectF(ps.first().x, ps.first().y, ps.first().x, ps.first().y)
        val path = Path().apply { moveTo(ps.first().x, ps.first().y) }
        ps.drop(1).forEach {
            path.lineTo(it.x, it.y)
            bounds.left = min(bounds.left, it.x)
            bounds.top = min(bounds.top, it.y)
            bounds.right = max(bounds.right, it.x)
            bounds.bottom = max(bounds.bottom, it.y)
        }
        val radius = stroke.resolvedStyle().width / 2f + 1.5f
        bounds.inset(-radius, -radius)
        return Shape(path, bounds)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode == ArtifactInkMode.VIEW) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeTool = event.getToolType(0)
                val drawing = activeTool == MotionEvent.TOOL_TYPE_STYLUS || activeTool == MotionEvent.TOOL_TYPE_ERASER ||
                    (activeTool == MotionEvent.TOOL_TYPE_FINGER &&
                        (mode == ArtifactInkMode.LASSO || inputPrefs.getBoolean("finger-drawing", false)))
                if (!drawing) return false
                active = event.getPointerId(0)
                beginSegment(modeFor(event))
                update(event.x, event.y)
            }
            MotionEvent.ACTION_CANCEL -> cancel()
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(active)
                if (index >= 0) {
                    val nextMode = modeFor(event)
                    if (nextMode != activeMode) {
                        finishSegment()
                        beginSegment(nextMode)
                    } else {
                        for (i in 0 until event.historySize) update(event.getHistoricalX(index, i), event.getHistoricalY(index, i))
                    }
                    update(event.getX(index), event.getY(index))
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (active != -1 && event.getPointerId(event.actionIndex) == active) {
                    if (event.flags and MotionEvent.FLAG_CANCELED == 0) {
                        update(event.getX(event.actionIndex), event.getY(event.actionIndex))
                        finishSegment()
                        resetGesture()
                    } else cancel()
                }
            }
        }
        return true
    }

    private fun modeFor(event: MotionEvent): ArtifactInkMode {
        if (mode == ArtifactInkMode.AREA_ERASE) return mode
        return if (activeTool == MotionEvent.TOOL_TYPE_ERASER ||
            (activeTool == MotionEvent.TOOL_TYPE_STYLUS && stylusButtonHeld(event))) ArtifactInkMode.ERASE else mode
    }

    private fun beginSegment(tool: ArtifactInkMode) {
        reportedLimit = false
        activeMode = tool
        lastErasePoint = null
        activeHighlighter = mode == ArtifactInkMode.HIGHLIGHT
        activeStyle = if (activeHighlighter) highlightStyle.takeUnless { it == ArtifactInkStyle.HIGHLIGHT }
            else penStyle.takeUnless { it == ArtifactInkStyle.PEN }
        when (tool) {
            ArtifactInkMode.ERASE, ArtifactInkMode.AREA_ERASE -> { clearSelection(); return }
            ArtifactInkMode.LASSO, ArtifactInkMode.VIEW -> return
            else -> Unit
        }
        if (lines.size >= ArtifactNoteCodec.MAX_STROKES || points >= ArtifactNoteCodec.MAX_POINTS) {
            limited()
            return
        }
        current = mutableListOf()
        currentPath = Path()
    }

    private fun finishSegment() {
        if (activeMode == ArtifactInkMode.LASSO) {
            val contour = polygon
            if (dragStart != null && (dragX != 0f || dragY != 0f)) {
                val previous = lines.toList()
                val next = previous.mapIndexed { i, line ->
                    if (i !in selected) line else line.copy(points = line.points.map {
                        ArtifactPoint((it.x.toDouble() + dragX).toFloat().coerceIn(0f,ArtifactNoteCodec.MAX_COORD),
                            (it.y.toDouble() + dragY).toFloat().coerceIn(0f,ArtifactNoteCodec.MAX_COORD))
                    })
                }
                if (next != previous) {
                    remember(previous)
                    restore(next)
                    refreshSelection(selected)
                    changed(lines.toList())
                }
            } else if (contour != null) {
                val l = contour.minOf { it.x }
                val t = contour.minOf { it.y }
                val r = contour.maxOf { it.x }
                val b = contour.maxOf { it.y }
                val candidates = lines.indices.filter { i ->
                    val p = paths[i].bounds
                    p.right >= l && p.left <= r && p.bottom >= t && p.top <= b
                }
                refreshSelection(ArtifactInkGeometry.select(candidates.map(lines::get),contour).mapTo(linkedSetOf()) {
                    candidates[it]
                })
            }
            polygon = null
            dragStart = null
            dragX = 0f
            dragY = 0f
            invalidate()
            return
        }
        val previous = erasedBefore
        val stroke = current?.takeIf { it.isNotEmpty() }?.let { ArtifactStroke(it.toList(), activeHighlighter, activeStyle) }
        if (previous != null) {
            remember(previous)
            changed(lines.toList())
        } else if (stroke != null) {
            remember(lines.toList())
            points += stroke.points.size
            lines += stroke
            paths += shape(stroke)
            changed(lines.toList())
        }
        current = null
        currentPath = null
        erasedBefore = null
        invalidate()
    }

    private fun remember(snapshot: List<ArtifactStroke>) {
        undo.addLast(snapshot)
        redo.clear()
        if (undo.size > 16) undo.removeFirst()
    }

    private fun resetGesture() {
        active = -1
        activeMode = ArtifactInkMode.VIEW
        lastErasePoint = null
        polygon = null
        dragStart = null
        dragX = 0f
        dragY = 0f
        activeTool = MotionEvent.TOOL_TYPE_UNKNOWN
        current = null
        currentPath = null
        erasedBefore = null
        invalidate()
    }

    private fun cancel() {
        erasedBefore?.let(::restore)
        resetGesture()
    }

    private fun update(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x > width || y > height) return
        val (sx, sy, scale) = viewport()
        if (scale <= 0 || !scale.isFinite()) return
        val cx = (x + sx) / scale
        val cy = (y + sy) / scale
        if (!ArtifactNoteCodec.valid(cx) || !ArtifactNoteCodec.valid(cy)) return
        val location = ArtifactPoint(cx,cy)
        if (activeMode == ArtifactInkMode.LASSO) {
            updateLasso(location,scale)
        } else if (activeMode == ArtifactInkMode.AREA_ERASE) {
            eraseArea(lastErasePoint ?: location,location,(14 * resources.displayMetrics.density) / scale)
            lastErasePoint = location
        } else if (activeMode == ArtifactInkMode.ERASE) {
            val radius = (14 * resources.displayMetrics.density) / scale
            var i = lines.lastIndex
            while (i >= 0) {
                val box = paths[i].bounds
                if (cx >= box.left - radius && cx <= box.right + radius && cy >= box.top - radius && cy <= box.bottom + radius &&
                    hits(lines[i].points, cx, cy, radius + lines[i].resolvedStyle().width / 2f)) {
                    if (erasedBefore == null) erasedBefore = lines.toList()
                    points -= lines.removeAt(i).points.size
                    paths.removeAt(i)
                }
                i--
            }
        } else {
            val input = current ?: return
            if (points + input.size >= ArtifactNoteCodec.MAX_POINTS) return
            val last = input.lastOrNull()
            if (last != null && abs(last.x - cx) + abs(last.y - cy) < .6f) return
            input += ArtifactPoint(cx, cy)
            if (last == null) currentPath?.moveTo(cx, cy) else currentPath?.lineTo(cx, cy)
        }
        invalidate()
    }

    private fun updateLasso(point: ArtifactPoint, scale: Float) {
        dragStart?.let { start ->
            val box = selectionBounds ?: return
            dragX = (point.x - start.x).coerceIn(-box.left,ArtifactNoteCodec.MAX_COORD - box.right)
            dragY = (point.y - start.y).coerceIn(-box.top,ArtifactNoteCodec.MAX_COORD - box.bottom)
            return
        }
        val path = polygon
        if (path == null) {
            val pad = selectionPadding(scale)
            val box = selectionBounds
            if (box != null && point.x >= box.left - pad && point.x <= box.right + pad &&
                point.y >= box.top - pad && point.y <= box.bottom + pad) {
                dragStart = point
            } else {
                clearSelection()
                polygon = mutableListOf(point)
            }
        } else if (path.size < 1_024) {
            val last = path.last()
            if (abs(last.x-point.x) + abs(last.y-point.y) >= 1.5f / scale) path.add(point)
        }
    }

    private fun eraseArea(from: ArtifactPoint, to: ArtifactPoint, radius: Float) {
        val left = min(from.x,to.x) - radius
        val top = min(from.y,to.y) - radius
        val right = max(from.x,to.x) + radius
        val bottom = max(from.y,to.y) + radius
        var keptPoints = points
        val replacements = mutableListOf<Pair<Int,List<ArtifactStroke>>>()
        for (i in lines.indices) {
            val box = paths[i].bounds
            if (box.right < left || box.left > right || box.bottom < top || box.top > bottom) continue
            val source = lines[i]
            val cut = ArtifactInkGeometry.erase(source,from,to,radius + source.resolvedStyle().width / 2f)
            if (cut.singleOrNull() === source) continue
            replacements.add(i to cut)
            keptPoints += cut.sumOf { it.points.size } - source.points.size
        }
        if (replacements.isEmpty()) return
        val keptCount = lines.size + replacements.sumOf { it.second.size - 1 }
        if (keptCount > ArtifactNoteCodec.MAX_STROKES || keptPoints > ArtifactNoteCodec.MAX_POINTS) {
            if (!reportedLimit) { limited(); reportedLimit = true }
            return
        }
        if (erasedBefore == null) erasedBefore = lines.toList()
        for ((i, pieces) in replacements.asReversed()) {
            lines.removeAt(i)
            paths.removeAt(i)
            lines.addAll(i,pieces)
            paths.addAll(i,pieces.map(::shape))
        }
        points = keptPoints
    }

    private fun hits(points: List<ArtifactPoint>, x: Float, y: Float, radius: Float): Boolean {
        val rr = radius * radius
        var p = points.first()
        for (q in points) {
            val dx = q.x - p.x
            val dy = q.y - p.y
            val dd = dx * dx + dy * dy
            val t = if (dd == 0f) 0f else ((dx * (x - p.x) + dy * (y - p.y)) / dd).coerceIn(0f, 1f)
            val ex = x - p.x - t * dx
            val ey = y - p.y - t * dy
            if (ex * ex + ey * ey <= rr) return true
            p = q
        }
        return false
    }
}
