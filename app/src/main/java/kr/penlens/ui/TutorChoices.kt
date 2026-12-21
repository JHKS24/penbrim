package kr.penlens.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import kr.penlens.R

internal object TutorChoices {
    private const val PREFS = "penlens-tutor"
    val PICTURES = listOf("often", "helps", "words")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun showIcon(context: Context) = prefs(context).getBoolean("showIcon", true)

    fun setShowIcon(context: Context, show: Boolean) = prefs(context).edit().putBoolean("showIcon", show).apply()

    fun picture(context: Context): String? = prefs(context).getString("tutor.visual", null)?.takeIf { it in PICTURES }

    fun setPicture(context: Context, value: String) = prefs(context).edit().putString("tutor.visual", value).apply()

    fun pictureName(context: Context, value: String?): String = context.getString(when (value) {
        "often" -> R.string.tutor_picture_often
        "helps" -> R.string.tutor_picture_helps
        "words" -> R.string.tutor_picture_words
        else -> R.string.tutor_picture_unset
    })

    fun askPicture(context: Context, done: () -> Unit) {
        val now = PICTURES.indexOf(picture(context))
        PenDialog.Builder(context).setTitle(context.getString(R.string.tutor_picture_title))
            .setMessage(context.getString(R.string.tutor_picture_ask))
            .setSingleChoiceItems(PICTURES.map { pictureName(context, it) }.toTypedArray(), now) { dialog, i ->
                setPicture(context, PICTURES[i]); dialog.dismiss(); done()
            }
            .setNegativeButton(context.getString(R.string.c_close), null).show()
    }

    fun shapeName(context: Context, shape: PointerStyle.Shape): String = context.getString(when (shape) {
        PointerStyle.Shape.ARROW -> R.string.tutor_pointer_arrow
        PointerStyle.Shape.FINGER -> R.string.tutor_pointer_finger
        PointerStyle.Shape.STICK -> R.string.tutor_pointer_stick
        PointerStyle.Shape.LASER -> R.string.tutor_pointer_laser
        PointerStyle.Shape.RING -> R.string.tutor_pointer_ring
        PointerStyle.Shape.IMAGE -> R.string.tutor_pointer_image
    })

    fun pointerName(context: Context, style: PointerStyle): String = context.getString(R.string.tutor_pointer_summary,
        shapeName(context, style.shape),
        context.getString(if (style.color == PointerStyle.STEP) R.string.tutor_pointer_step_color else R.string.tutor_pointer_own_color))

    private val QUICK = intArrayOf(0xFFE5484D.toInt(), 0xFFF08C00.toInt(), 0xFF2F9E44.toInt(), 0xFF1C7ED6.toInt(), 0xFF7048E8.toInt(), 0xFF1F2328.toInt())

    fun pointerSheet(context: Context, done: () -> Unit) {
        val ui = Ui(context)
        val start = PointerStyle.load(context)
        var shape = start.shape
        var color = start.color
        var size = start.size
        var hotX = start.hotX
        var hotY = start.hotY
        val previewStep = TutorColors.step(0)
        with(ui) {
            val box = stack().apply { pad(this, 4, 4, 4, 0) }
            val big = TutorPointer.Preview(context, shape, color.takeIf { it != PointerStyle.STEP } ?: previewStep, size, hotX, hotY).apply {
                background = shape(Palette.neutral, 14)
            }
            add(box, big, FILL, 96)

            add(box, text(context.getString(R.string.tutor_pointer_shape), 13, Palette.muted), FILL, WRAP, top = 14)
            val shapeCells = mutableListOf<Pair<PointerStyle.Shape, FrameLayout>>()
            val previews = mutableListOf<TutorPointer.Preview>()
            fun paintShapes() = shapeCells.forEach { (s, cell) ->
                cell.background = shape(if (s == shape) Palette.accentA(0x1F) else Palette.paper, 12, if (s == shape) Palette.accent else Palette.border)
            }
            fun choose(s: PointerStyle.Shape) {
                shape = s; big.shape = s; big.hotX = hotX; big.hotY = hotY; big.invalidate()
                previews.forEach { it.hotX = hotX; it.hotY = hotY; it.invalidate() }
                paintShapes()
            }
            fun ownPicture() {
                val activity = context as? MainActivity ?: return
                activity.openOne(arrayOf("image/*")) { uri ->
                    if (uri == null) return@openOne
                    if (!PointerStyle.keepImage(context, uri)) { Toast.makeText(context, R.string.tutor_pointer_image_pick, Toast.LENGTH_SHORT).show(); return@openOne }
                    pickSpot(context, hotX, hotY) { x, y -> hotX = x; hotY = y; choose(PointerStyle.Shape.IMAGE) }
                }
            }
            val entries = PointerStyle.Shape.entries
            entries.chunked(3).forEachIndexed { r, line ->
                val shapes = row()
                line.forEachIndexed { i, s ->
                    val cell = FrameLayout(context)
                    cell.contentDescription = shapeName(context, s)
                    val preview = TutorPointer.Preview(context, s, previewStep, .8f, hotX, hotY)
                    previews += preview
                    cell.addView(preview, FrameLayout.LayoutParams(FILL, dp(44), Gravity.TOP))
                    cell.addView(text(shapeName(context, s), 12, Palette.ink).apply { gravity = Gravity.CENTER },
                        FrameLayout.LayoutParams(FILL, WRAP, Gravity.BOTTOM).apply { bottomMargin = dp(6) })
                    cell.setOnClickListener {
                        if (s == PointerStyle.Shape.IMAGE && (shape == PointerStyle.Shape.IMAGE || !PointerStyle.imageFile(context).isFile)) ownPicture()
                        else choose(s)
                    }
                    shapeCells += s to cell
                    add(shapes, cell, 0, 72, 1f, right = if (i == line.lastIndex) 0 else 8)
                }
                add(box, shapes, FILL, WRAP, top = if (r == 0) 6 else 8)
            }
            paintShapes()

            add(box, text(context.getString(R.string.tutor_pointer_color), 13, Palette.muted), FILL, WRAP, top = 14)
            val colors = row()
            val chips = mutableListOf<Pair<Int, View>>()
            fun paintColors() = chips.forEach { (c, v) ->
                val on = c == color || (c == CUSTOM && color != PointerStyle.STEP && color !in QUICK)
                v.foreground = if (on) shape(0, 15, Palette.accent).apply { setStroke(dp(2), Palette.accent) } else null
            }
            fun pick(c: Int) {
                color = c
                big.color = if (c == PointerStyle.STEP) previewStep else c; big.invalidate(); paintColors()
            }
            val step = View(context).apply {
                contentDescription = context.getString(R.string.tutor_pointer_step_color)
                background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    IntArray(6) { TutorColors.step(it) }).apply { cornerRadius = dp(15).toFloat() }
                setOnClickListener { pick(PointerStyle.STEP) }
            }
            chips += PointerStyle.STEP to step
            add(colors, step, 56, 30, right = 8)
            QUICK.forEach { c ->
                val chip = View(context).apply {
                    background = shape(c, 15, Palette.border); setOnClickListener { pick(c) }
                    contentDescription = String.format("#%06X", c and 0xFFFFFF)
                }
                chips += c to chip
                add(colors, chip, 30, 30, right = 8)
            }
            val custom = icon(R.drawable.ic_palette, context.getString(R.string.tutor_pointer_custom), tint = Palette.muted) {
                PenColorPicker.show(context, if (color == PointerStyle.STEP) previewStep else color, { c -> pick(c or 0xFF000000.toInt()) })
            }.apply { background = shape(Palette.paper, 15, Palette.border) }
            chips += CUSTOM to custom
            add(colors, custom, 30, 30)
            paintColors()
            add(box, colors, FILL, WRAP, top = 6)

            add(box, text(context.getString(R.string.tutor_pointer_size), 13, Palette.muted), FILL, WRAP, top = 14)
            val bar = SeekBar(context).apply {
                max = 100
                progress = (((size - PointerStyle.MIN_SIZE) / (PointerStyle.MAX_SIZE - PointerStyle.MIN_SIZE)) * 100).toInt()
                contentDescription = context.getString(R.string.tutor_pointer_size)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seek: SeekBar, value: Int, fromUser: Boolean) {
                        size = PointerStyle.MIN_SIZE + (PointerStyle.MAX_SIZE - PointerStyle.MIN_SIZE) * value / 100f
                        big.scale = size; big.invalidate()
                    }
                    override fun onStartTrackingTouch(seek: SeekBar) {}
                    override fun onStopTrackingTouch(seek: SeekBar) {}
                })
            }
            add(box, bar, FILL, 40, top = 2)

            PenDialog.Builder(context).setTitle(context.getString(R.string.tutor_pointer_title)).setView(box).setWidth(420)
                .setPositiveButton(context.getString(R.string.c_done)) { _, _ ->
                    PointerStyle.save(context, PointerStyle(shape, color, size, hotX, hotY)); done()
                }
                .setNegativeButton(context.getString(R.string.c_cancel), null).show()
        }
    }

    private const val CUSTOM = 1

    private fun pickSpot(context: Context, startX: Float, startY: Float, done: (Float, Float) -> Unit) {
        val ui = Ui(context)
        val bitmap = android.graphics.BitmapFactory.decodeFile(PointerStyle.imageFile(context).path) ?: return
        var x = startX; var y = startY
        val view = object : View(context) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
            private val box = android.graphics.RectF()
            override fun onDraw(canvas: android.graphics.Canvas) {
                val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
                val w = bitmap.width * scale; val h = bitmap.height * scale
                box.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
                canvas.drawBitmap(bitmap, null, box, paint)
                val cx = box.left + x * w; val cy = box.top + y * h; val r = ui.dp(10).toFloat()
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = ui.dp(4).toFloat(); paint.color = 0xFFFFFFFF.toInt()
                canvas.drawLine(cx - r, cy, cx + r, cy, paint); canvas.drawLine(cx, cy - r, cx, cy + r, paint)
                paint.strokeWidth = ui.dp(2).toFloat(); paint.color = 0xFFD9363E.toInt()
                canvas.drawLine(cx - r, cy, cx + r, cy, paint); canvas.drawLine(cx, cy - r, cx, cy + r, paint)
                paint.style = android.graphics.Paint.Style.FILL
            }
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
                if (box.width() <= 0f) return false
                x = ((e.x - box.left) / box.width()).coerceIn(0f, 1f); y = ((e.y - box.top) / box.height()).coerceIn(0f, 1f)
                invalidate(); return true
            }
        }.apply { background = ui.shape(Palette.neutral, 14) }
        val box = ui.stack()
        ui.add(box, ui.text(context.getString(R.string.tutor_pointer_image_tip), 14, Palette.muted), FILL, WRAP)
        ui.add(box, view, FILL, 240, top = 10)
        PenDialog.Builder(context).setTitle(context.getString(R.string.tutor_pointer_image)).setView(box).setWidth(380)
            .setPositiveButton(context.getString(R.string.c_done)) { _, _ -> done(x, y) }
            .setNegativeButton(context.getString(R.string.c_cancel), null).show()
    }
}
