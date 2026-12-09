package kr.penlens.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

private const val BASIC = "기본"
private const val STUDY = "학업"
private const val PLAN = "계획"

internal enum class PaperTemplate(val label: String, val group: String) {
    PLAIN("빈 페이지", BASIC), RULED("줄", BASIC), RULED_NARROW("좁은 줄", BASIC), RULED_WIDE("넓은 줄", BASIC),
    GRID("격자", BASIC), GRID_NARROW("좁은 격자", BASIC), GRID_WIDE("넓은 격자", BASIC),
    DOT("점", BASIC), DOT_NARROW("좁은 점", BASIC), DOT_WIDE("넓은 점", BASIC), OXFORD("옥스퍼드", BASIC),
    CORNELL("코넬 노트", STUDY), MUSIC("오선지", STUDY), CHECKLIST("체크리스트", PLAN),
    WEEKLY("주간 계획", PLAN), MONTHLY("월간 계획", PLAN);

    fun draw(canvas: Canvas, bounds: RectF, paint: Paint, dark: Boolean = false) {
        if (this == PLAIN) return
        val mm = bounds.width() / 210f
        if (!mm.isFinite() || mm <= 0f) return
        paint.style = Paint.Style.FILL
        paint.color = tone(LINE, dark)
        paint.strokeWidth = (mm * .22f).coerceAtLeast(.6f)
        when (this) {
            RULED, RULED_NARROW, RULED_WIDE -> ruled(canvas, bounds, paint, mm, when (this) { RULED_NARROW -> 6f; RULED_WIDE -> 11f; else -> 8f })
            GRID, GRID_NARROW, GRID_WIDE -> {
                val gap = mm * when (this) { GRID_NARROW -> 4f; GRID_WIDE -> 9f; else -> 6f }
                paint.color = tone(GRID_LINE, dark)
                var x = bounds.left + gap
                while (x < bounds.right - 1f) { canvas.drawLine(x, bounds.top, x, bounds.bottom, paint); x += gap }
                var y = bounds.top + gap
                while (y < bounds.bottom - 1f) { canvas.drawLine(bounds.left, y, bounds.right, y, paint); y += gap }
            }
            DOT, DOT_NARROW, DOT_WIDE -> {
                val gap = mm * when (this) { DOT_NARROW -> 4f; DOT_WIDE -> 9f; else -> 6f }
                val r = (mm * .3f).coerceAtLeast(.9f)
                paint.color = tone(DOT_COLOR, dark)
                var y = bounds.top + gap
                while (y < bounds.bottom - 1f) {
                    var x = bounds.left + gap
                    while (x < bounds.right - 1f) { canvas.drawCircle(x, y, r, paint); x += gap }
                    y += gap
                }
            }
            OXFORD -> {
                ruled(canvas, bounds, paint, mm, 7f, left = 30f, right = 8f, top = 26f)
                paint.color = tone(MARGIN, dark)
                paint.strokeWidth = (mm * .3f).coerceAtLeast(.8f)
                canvas.drawLine(bounds.left + 28f * mm, bounds.top, bounds.left + 28f * mm, bounds.bottom, paint)
                paint.color = tone(RULE, dark)
                canvas.drawLine(bounds.left, bounds.top + 19f * mm, bounds.right, bounds.top + 19f * mm, paint)
            }
            CORNELL -> {
                val gap = 8f * mm
                val summary = bounds.bottom - 50f * mm
                val cue = bounds.left + 62f * mm
                var y = bounds.top + 30f * mm
                while (y < summary - 2f * mm) {
                    canvas.drawLine(cue, y, bounds.right - 8f * mm, y, paint)
                    y += gap
                }
                paint.color = tone(RULE, dark)
                paint.strokeWidth = (mm * .4f).coerceAtLeast(1f)
                canvas.drawLine(bounds.left + 8f * mm, bounds.top + 22f * mm, bounds.right - 8f * mm, bounds.top + 22f * mm, paint)
                canvas.drawLine(cue, bounds.top + 22f * mm, cue, summary, paint)
                canvas.drawLine(bounds.left + 8f * mm, summary, bounds.right - 8f * mm, summary, paint)
            }
            MUSIC -> {
                val line = 2f * mm
                var top = bounds.top + 25f * mm
                while (top + 4 * line < bounds.bottom - 15f * mm) {
                    for (i in 0..4) canvas.drawLine(bounds.left + 12f * mm, top + i * line, bounds.right - 12f * mm, top + i * line, paint)
                    top += 4 * line + 12f * mm
                }
            }
            CHECKLIST -> {
                val gap = 11f * mm
                val box = 4.4f * mm
                var y = bounds.top + 24f * mm
                while (y < bounds.bottom - 12f * mm) {
                    paint.color = tone(LINE, dark); paint.style = Paint.Style.FILL
                    canvas.drawLine(bounds.left + 22f * mm, y, bounds.right - 10f * mm, y, paint)
                    paint.color = tone(RULE, dark); paint.style = Paint.Style.STROKE
                    canvas.drawRoundRect(RectF(bounds.left + 12f * mm, y - box - 1.4f * mm, bounds.left + 12f * mm + box, y - 1.4f * mm),
                        mm * .8f, mm * .8f, paint)
                    y += gap
                }
                paint.style = Paint.Style.FILL
            }
            WEEKLY -> planner(canvas, bounds, paint, mm, weekly = true, dark = dark)
            MONTHLY -> planner(canvas, bounds, paint, mm, weekly = false, dark = dark)
            PLAIN -> {}
        }
    }

    private fun ruled(canvas: Canvas, bounds: RectF, paint: Paint, mm: Float, gapMm: Float,
                      left: Float = 8f, right: Float = 8f, top: Float = 22f) {
        val gap = gapMm * mm
        var y = bounds.top + top * mm
        while (y < bounds.bottom - 10f * mm) {
            canvas.drawLine(bounds.left + left * mm, y, bounds.right - right * mm, y, paint)
            y += gap
        }
    }

    private fun planner(canvas: Canvas, bounds: RectF, paint: Paint, mm: Float, weekly: Boolean, dark: Boolean) {
        val m = 10f * mm
        val top = bounds.top + 24f * mm
        val area = RectF(bounds.left + m, top, bounds.right - m, bounds.bottom - m)
        paint.color = tone(RULE, dark); paint.strokeWidth = (mm * .3f).coerceAtLeast(.8f)
        canvas.drawLine(area.left, bounds.top + 18f * mm, area.right, bounds.top + 18f * mm, paint)
        paint.textSize = (3.6f * mm).coerceAtLeast(6f)
        paint.color = tone(LABEL, dark)
        val days = listOf("월", "화", "수", "목", "금", "토", "일")
        if (weekly) {
            val cols = 2; val rows = 4
            val cw = area.width() / cols; val ch = area.height() / rows
            for (i in 0 until cols * rows) {
                val c = i % cols; val r = i / cols
                val cell = RectF(area.left + c * cw, area.top + r * ch, area.left + (c + 1) * cw, area.top + (r + 1) * ch)
                paint.color = tone(LINE, dark); paint.style = Paint.Style.STROKE
                canvas.drawRect(cell, paint)
                paint.style = Paint.Style.FILL; paint.color = tone(LABEL, dark)
                canvas.drawText(if (i < 7) days[i] else "메모", cell.left + 3f * mm, cell.top + 6f * mm, paint)
                paint.color = tone(LINE, dark)
                var y = cell.top + 15f * mm
                while (y < cell.bottom - 3f * mm) { canvas.drawLine(cell.left + 3f * mm, y, cell.right - 3f * mm, y, paint); y += 8f * mm }
            }
        } else {
            val cw = area.width() / 7
            val headH = 8f * mm
            val ch = (area.height() - headH) / 6
            for (c in 0 until 7) canvas.drawText(days[c], area.left + c * cw + 3f * mm, area.top + 5.6f * mm, paint)
            paint.color = tone(LINE, dark); paint.style = Paint.Style.STROKE
            for (r in 0 until 6) for (c in 0 until 7)
                canvas.drawRect(area.left + c * cw, area.top + headH + r * ch, area.left + (c + 1) * cw, area.top + headH + (r + 1) * ch, paint)
            paint.style = Paint.Style.FILL
        }
        paint.style = Paint.Style.FILL
    }

    companion object {
        private const val LINE = 0xFFC9D3E3.toInt()
        private const val GRID_LINE = 0xFFDCE3EE.toInt()
        private const val DOT_COLOR = 0xFFB8C2D2.toInt()
        private const val RULE = 0xFFA9B6CA.toInt()
        private const val MARGIN = 0xFFE7A3A3.toInt()
        private const val LABEL = 0xFF8C97AA.toInt()
        private fun tone(color: Int, dark: Boolean) = NoteColors.shown(color, dark)
        val DEFAULT = PLAIN
        val GROUPS = listOf(BASIC, STUDY, PLAN)
    }
}
