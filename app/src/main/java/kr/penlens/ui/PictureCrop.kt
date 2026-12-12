package kr.penlens.ui

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kr.penlens.R
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal class PictureCrop(private val ui: Ui, private val picture: Bitmap, private val freeform: Boolean,
                           private val done: (Bitmap, RectF) -> Unit) {

    fun show() {
        val context = ui.context
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val area = CropArea()
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        root.addView(area, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply {
            topMargin = ui.dp(64); bottomMargin = ui.dp(84)
        })
        val head = ui.stack().apply { gravity = Gravity.CENTER_HORIZONTAL }
        head.addView(ui.text(context.getString(if (freeform) R.string.obj_lasso_crop else R.string.obj_crop), 17, Color.WHITE, true))
        head.addView(ui.text(context.getString(if (freeform) R.string.crop_free_hint else R.string.crop_hint), 13, 0xB3FFFFFF.toInt()))
        root.addView(head, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, ui.dp(64), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = ui.dp(10)
        })
        val foot = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; ui.pad(this, 20, 0) }
        fun light(label: String, run: () -> Unit) = ui.button(label, size = 15) { run() }.apply { setTextColor(Color.WHITE) }
        ui.add(foot, light(context.getString(R.string.c_cancel)) { dialog.dismiss() }, LinearLayout.LayoutParams.WRAP_CONTENT, 44)
        ui.flex(foot)
        ui.add(foot, light(context.getString(R.string.crop_reset)) { area.reset() }, LinearLayout.LayoutParams.WRAP_CONTENT, 44, right = 8)
        ui.add(foot, ui.button(context.getString(R.string.obj_crop), style = "primary", size = 15) {
            val kept = area.result() ?: return@button
            dialog.dismiss()
            done(kept.first, kept.second)
        }, LinearLayout.LayoutParams.WRAP_CONTENT, 44)
        root.addView(foot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ui.dp(84), Gravity.BOTTOM))
        dialog.setContentView(root)
        dialog.show()
    }

    private inner class CropArea : View(ui.context) {
        private val shown = RectF()
        private val frame = RectF(0f, 0f, 1f, 1f)
        private val loop = mutableListOf<PointF>()
        private var grab = 0
        private var last = PointF()
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val shade = Paint().apply { color = 0x99000000.toInt() }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = ui.dp(2).toFloat() }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        fun reset() { frame.set(0f, 0f, 1f, 1f); loop.clear(); invalidate() }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val margin = ui.dp(28).toFloat()
            val k = min((w - 2 * margin) / picture.width, (h - 2 * margin) / picture.height)
            val pw = picture.width * k; val ph = picture.height * k
            shown.set((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
        }

        private fun toView(fx: Float, fy: Float) = PointF(shown.left + fx * shown.width(), shown.top + fy * shown.height())
        private fun toPicture(x: Float, y: Float) =
            PointF(((x - shown.left) / shown.width()).coerceIn(0f, 1f), ((y - shown.top) / shown.height()).coerceIn(0f, 1f))

        private fun loopPath(): Path = Path().apply {
            loop.forEachIndexed { i, p -> val v = toView(p.x, p.y); if (i == 0) moveTo(v.x, v.y) else lineTo(v.x, v.y) }
            close()
        }

        override fun onDraw(canvas: Canvas) {
            if (shown.isEmpty) return
            canvas.drawBitmap(picture, null, shown, bitmapPaint)
            val away = Path().apply { fillType = Path.FillType.EVEN_ODD; addRect(shown, Path.Direction.CW) }
            if (freeform) {
                if (loop.size > 2) { away.addPath(loopPath()); canvas.drawPath(away, shade); canvas.drawPath(loopPath(), line) }
                return
            }
            val f = RectF(toView(frame.left, frame.top).x, toView(frame.left, frame.top).y, toView(frame.right, frame.bottom).x, toView(frame.right, frame.bottom).y)
            away.addRect(f, Path.Direction.CW)
            canvas.drawPath(away, shade)
            canvas.drawRect(f, line)
            val r = ui.dp(7).toFloat()
            for ((x, y) in listOf(f.left to f.top, f.right to f.top, f.left to f.bottom, f.right to f.bottom)) canvas.drawCircle(x, y, r, knob)
            for ((x, y) in listOf(f.centerX() to f.top, f.centerX() to f.bottom, f.left to f.centerY(), f.right to f.centerY())) canvas.drawCircle(x, y, r * .7f, knob)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (shown.isEmpty) return false
            if (freeform) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { loop.clear(); loop += toPicture(e.x, e.y) }
                    MotionEvent.ACTION_MOVE -> {
                        val p = toPicture(e.x, e.y)
                        val q = loop.lastOrNull()
                        if (q == null || hypot((p.x - q.x) * shown.width(), (p.y - q.y) * shown.height()) > 3) loop += p
                    }
                }
                invalidate()
                return true
            }
            val f = RectF(toView(frame.left, frame.top).x, toView(frame.left, frame.top).y, toView(frame.right, frame.bottom).x, toView(frame.right, frame.bottom).y)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val reach = ui.dp(28).toFloat()
                    val nearL = abs(e.x - f.left) < reach; val nearR = abs(e.x - f.right) < reach
                    val nearT = abs(e.y - f.top) < reach; val nearB = abs(e.y - f.bottom) < reach
                    val inY = e.y > f.top - reach && e.y < f.bottom + reach; val inX = e.x > f.left - reach && e.x < f.right + reach
                    grab = (if (nearL && inY) 1 else 0) or (if (nearT && inX) 2 else 0) or (if (nearR && inY && !nearL) 4 else 0) or
                        (if (nearB && inX && !nearT) 8 else 0)
                    if (grab == 0 && f.contains(e.x, e.y)) grab = 16
                    last = PointF(e.x, e.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (grab == 0) return true
                    val dx = (e.x - last.x) / shown.width(); val dy = (e.y - last.y) / shown.height()
                    last = PointF(e.x, e.y)
                    val leastX = (ui.dp(32) / shown.width()).coerceIn(.05f, 1f)
                    val leastY = (ui.dp(32) / shown.height()).coerceIn(.05f, 1f)
                    if (grab == 16) {
                        val mx = dx.coerceIn(-frame.left, 1 - frame.right); val my = dy.coerceIn(-frame.top, 1 - frame.bottom)
                        frame.offset(mx, my)
                    } else {
                        if (grab and 1 != 0) frame.left = (frame.left + dx).coerceIn(0f, (frame.right - leastX).coerceAtLeast(0f))
                        if (grab and 4 != 0) frame.right = (frame.right + dx).coerceIn((frame.left + leastX).coerceAtMost(1f), 1f)
                        if (grab and 2 != 0) frame.top = (frame.top + dy).coerceIn(0f, (frame.bottom - leastY).coerceAtLeast(0f))
                        if (grab and 8 != 0) frame.bottom = (frame.bottom + dy).coerceIn((frame.top + leastY).coerceAtMost(1f), 1f)
                    }
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> grab = 0
            }
            return true
        }

        fun result(): Pair<Bitmap, RectF>? {
            val w = picture.width; val h = picture.height
            if (!freeform) {
                val x0 = (frame.left * w).toInt().coerceIn(0, w - 1); val y0 = (frame.top * h).toInt().coerceIn(0, h - 1)
                val x1 = (frame.right * w).toInt().coerceIn(x0 + 1, w); val y1 = (frame.bottom * h).toInt().coerceIn(y0 + 1, h)
                if (x0 == 0 && y0 == 0 && x1 == w && y1 == h) return null
                return Bitmap.createBitmap(picture, x0, y0, x1 - x0, y1 - y0) to
                    RectF(x0.toFloat() / w, y0.toFloat() / h, x1.toFloat() / w, y1.toFloat() / h)
            }
            if (loop.size < 3) return null
            val l = loop.minOf { it.x }; val t = loop.minOf { it.y }; val r = loop.maxOf { it.x }; val b = loop.maxOf { it.y }
            val x0 = (l * w).toInt().coerceIn(0, w - 1); val y0 = (t * h).toInt().coerceIn(0, h - 1)
            val x1 = (r * w).toInt().coerceIn(x0 + 1, w); val y1 = (b * h).toInt().coerceIn(y0 + 1, h)
            if (x1 - x0 < 8 || y1 - y0 < 8) return null
            val out = Bitmap.createBitmap(x1 - x0, y1 - y0, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val path = Path().apply {
                loop.forEachIndexed { i, p -> val x = p.x * w - x0; val y = p.y * h - y0; if (i == 0) moveTo(x, y) else lineTo(x, y) }
                close()
            }
            canvas.clipPath(path)
            canvas.drawBitmap(picture, -x0.toFloat(), -y0.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            return out to RectF(x0.toFloat() / w, y0.toFloat() / h, x1.toFloat() / w, y1.toFloat() / h)
        }
    }
}
