package kr.penlens.assist

import android.graphics.Bitmap
import kr.penlens.domain.Region
import kr.penlens.ocr.OcrResult
import kr.penlens.render.TranslationOverlay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object TranslationLook {
    data class Piece(val text: String, val bounds: Region, val lines: List<OcrResult.Line>, val indent: Float = 0f) {
        val lineHeight: Float get() = lines.map { it.bounds.bottom - it.bounds.top }.sorted().let { it[it.size / 2] }
        fun block() = OcrResult.Block(text, bounds, lines)
    }

    data class Look(val paper: Int, val ink: Int, val weight: Int, val stroke: Float = 0f,
                    val leftLimit: Float = 0f, val rightLimit: Float = 1f,
                    val left: Float = 0f, val right: Float = 1f, val textStart: Float = -1f,
                    val size: Float = 0f)

    private const val SIZE_OF_BOX = .87f

    fun lines(blocks: List<OcrResult.Block>): List<OcrResult.Line> = blocks.flatMap(::linesOf)

    fun pieces(blocks: List<OcrResult.Block>): List<Piece> {
        val out = mutableListOf<Piece>()
        for (block in blocks) {
            val lines = linesOf(block)
            val usual = lines.map { it.bounds.bottom - it.bounds.top }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
            var run = mutableListOf<OcrResult.Line>()
            var indent = 0f
            fun flush() {
                if (run.isNotEmpty()) { out += piece(run, indent); run = mutableListOf() }
                indent = 0f
            }
            for (line in lines) {
                if (isMath(line.text)) { flush(); continue }
                val marked = afterMarker(line)
                if (run.isNotEmpty() && (marked != null || startsItem(line.text) ||
                        line.bounds.top - run.last().bounds.bottom > usual * .7f)) flush()
                if (marked != null) {
                    indent = marked.bounds.left - line.bounds.left
                    run += marked.copy(bounds = line.bounds)
                } else run += line
            }
            flush()
        }
        return out
    }

    private fun linesOf(block: OcrResult.Block): List<OcrResult.Line> {
        if (block.lines.isNotEmpty()) return block.lines
        val rows = block.text.lines().filter { it.isNotBlank() }.ifEmpty { return emptyList() }
        val b = block.bounds; val h = (b.bottom - b.top) / rows.size
        return rows.mapIndexed { i, t -> OcrResult.Line(t, Region(b.left, b.top + i * h, b.right, b.top + (i + 1) * h)) }
    }

    private fun piece(lines: List<OcrResult.Line>, indent: Float): Piece {
        val text = StringBuilder()
        for (line in lines) {
            val next = line.text.trim()
            if (text.isEmpty()) { text.append(next); continue }
            val last = text.last()
            when {
                last == '-' && text.length > 1 && text[text.length - 2].isLetter() && next.firstOrNull()?.isLowerCase() == true ->
                    text.setLength(text.length - 1)
                closeSet(last) && next.firstOrNull()?.let(::closeSet) == true -> Unit
                else -> text.append(' ')
            }
            text.append(next)
        }
        val l = lines.minOf { it.bounds.left }; val t = lines.minOf { it.bounds.top }
        val r = lines.maxOf { it.bounds.right }; val b = lines.maxOf { it.bounds.bottom }
        return Piece(text.toString(), Region(l, t, r, b), lines, indent)
    }

    private fun closeSet(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }

    private val ITEM = Regex("""^\s*([•·▪◦‣➢➤►▶■□○●◆◇※\-–—*]|\(?\d{1,2}[.)](\s|$)|\d{1,2}\s*[→⇒]\s*\d{1,2}\s|\(?[A-Za-z][.)]\s|[①-⑳]|\(?[가-하][.)]\s)""")

    fun startsItem(text: String) = ITEM.containsMatchIn(text)

    private const val BULLETS = "•·▪◦‣➢➤►▶■□○●◆◇※–—*\\-"
    private const val ARROWS = "→⇒–~\\-"
    private val MARKER = Regex("""^([$BULLETS]?(\(?\d{1,2}[.)]?|\d{1,2}[$ARROWS]\d{1,2}|[①-⑳]|\(?[A-Za-z가-하][.)])|[$BULLETS][\d.)]*)$""")

    fun afterMarker(line: OcrResult.Line): OcrResult.Line? {
        val words = line.words
        if (words.size < 2) return null
        val short = words.take(3).takeWhile { w -> w.text.length <= 5 && w.text.count { it.isLetter() } <= 1 }
        val taken = (min(short.size, words.size - 1) downTo 1).firstOrNull { k ->
            MARKER.matches(short.take(k).joinToString("") { it.text })
        } ?: return null
        val rest = words.drop(taken)
        if (rest.none { w -> w.text.any { it.isLetter() } }) return null
        val first = rest.first().bounds
        val text = line.text.trim().let { t ->
            var cut = 0
            repeat(taken) { cut = t.indexOf(words[it].text, cut).let { at -> if (at < 0) cut else at + words[it].text.length } }
            t.substring(cut).trim()
        }.ifEmpty { return null }
        return OcrResult.Line(text, Region(first.left, line.bounds.top, line.bounds.right, line.bounds.bottom), rest)
    }

    private val FUNCTIONS = setOf("sin", "cos", "tan", "cot", "sec", "csc", "log", "exp", "lim", "max", "min", "det",
        "sinh", "cosh", "tanh", "arg", "mod", "sup", "inf", "div", "grad", "curl")
    private const val RELATIONS = "=≈≠≤≥<>→⇒⇔∝≡∼≃←↔"
    private const val OPERATORS = "+−-×÷*/^_±∓·∙√∑∏∫∮∂∇∞%()[]{}|′″°ˆ˙"
    private const val VOWELS = "aeiouyàáâãäåæèéêëìíîïòóôõöøùúûüýÿœ"

    fun isMath(text: String): Boolean {
        var word = 0; var symbol = 0; var relation = false
        var capsRuns = 0; var capsLetters = 0
        val letters = StringBuilder()
        var latin = false
        fun endRun() {
            val run = letters.length
            if (run > 0) {
                val lower = letters.count { it.isLowerCase() }
                val name = letters.toString().lowercase()
                when {
                    name in FUNCTIONS -> Unit
                    run >= 3 && lower >= 2 && (!latin || name.any { it in VOWELS }) -> word += run
                    lower == 0 && run >= 4 -> { capsRuns++; capsLetters += run }
                }
            }
            letters.setLength(0); latin = false
        }
        for (ch in text) {
            val script = if (ch.isLetter()) Character.UnicodeScript.of(ch.code) else null
            if (script == Character.UnicodeScript.LATIN || script == Character.UnicodeScript.GREEK || script == Character.UnicodeScript.CYRILLIC) {
                letters.append(ch); if (script == Character.UnicodeScript.LATIN) latin = true
                continue
            }
            endRun()
            when {
                script != null -> word++
                ch.isDigit() -> symbol++
                ch in RELATIONS -> { relation = true; symbol++ }
                ch in OPERATORS || ch in '⁰'..'₟' || ch in '∀'..'⋿' -> symbol++
            }
        }
        endRun()
        if (capsRuns >= 2) word += capsLetters
        return when {
            word == 0 -> true
            relation -> symbol >= word
            else -> word <= 2 && symbol >= 3
        }
    }

    fun look(image: Bitmap, piece: Piece): Look {
        val w = image.width; val h = image.height
        fun px(r: Region): IntArray {
            val l = (r.left * w).toInt().coerceIn(0, w - 1); val t = (r.top * h).toInt().coerceIn(0, h - 1)
            return intArrayOf(l, t, (r.right * w).toInt().coerceIn(l + 1, w), (r.bottom * h).toInt().coerceIn(t + 1, h))
        }
        val (l, t, r, b) = px(piece.bounds).toList()
        val ring = ArrayList<Int>()
        val gap = 3
        for (x in l until r step 2) { ring += image.getPixel(x, (t - gap).coerceAtLeast(0)); ring += image.getPixel(x, (b + gap - 1).coerceAtMost(h - 1)) }
        for (y in t until b step 2) { ring += image.getPixel((l - gap).coerceAtLeast(0), y); ring += image.getPixel((r + gap - 1).coerceAtMost(w - 1), y) }
        val paper = median(ring)
        val paperLight = luminance(paper)
        class Band(val top: Int, val height: Int, val from: Int, val to: Int, val pixels: IntArray)
        val bands = piece.lines.mapIndexed { i, line ->
            val (ll, lt, lr, lb) = px(line.bounds).toList()
            val from = if (i == 0 && piece.indent > 0f) px(line.bounds.copy(left = line.bounds.left + piece.indent))[0] else ll
            Band(lt, lb - lt, from, lr, IntArray(w * (lb - lt)).also { image.getPixels(it, 0, w, 0, lt, w, lb - lt) })
        }
        val ink = ArrayList<Int>()
        for (band in bands) for (y in 0 until band.height) for (x in band.from until band.to) {
            val p = band.pixels[y * w + x]
            if (abs(luminance(p) - paperLight) > 70) ink += p
        }
        val inkColor = if (ink.isEmpty()) (if (paperLight > 128) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            else median(ink.sortedByDescending { abs(luminance(it) - paperLight) }.take(max(1, ink.size / 2)))
        val cut = max(40, abs(luminance(inkColor) - paperLight) / 2)
        val linePx = piece.lineHeight * h
        val wordGap = max(2f, linePx * .22f)
        var weighted = 0.0; var counted = 0
        val sizes = ArrayList<Float>()
        val anyInk = BooleanArray(w)
        var left = Int.MAX_VALUE; var right = Int.MIN_VALUE; var textStart = -1
        for ((i, band) in bands.withIndex()) {
            val on = BooleanArray(band.pixels.size) { abs(luminance(band.pixels[it]) - paperLight) > cut }
            val column = BooleanArray(w)
            val perRow = IntArray(band.height)
            var n = 0; var edges = 0
            for (y in 0 until band.height) for (x in 0 until w) {
                val k = y * w + x
                if (!on[k]) continue
                column[x] = true
                if (x < band.from || x >= band.to) continue
                n++; perRow[y]++
                if (x == band.from || !on[k - 1]) edges++
                if (y == 0 || !on[k - w]) edges++
            }
            for (x in 0 until w) if (column[x]) anyInk[x] = true
            if (n >= 12) {
                var seen = 0; var top = 0; var bottom = band.height - 1
                for (y in 0 until band.height) { seen += perRow[y]; if (seen > n * .05f) { top = y; break } }
                seen = 0
                for (y in band.height - 1 downTo 0) { seen += perRow[y]; if (seen > n * .05f) { bottom = y; break } }
                if (bottom > top) {
                    sizes += (bottom - top + 1).toFloat() / h
                    weighted += n.toDouble() / edges / (bottom - top + 1) * n
                    counted += n
                }
            }
            var lineLeft = band.from
            run { var k = band.from - 1; while (k >= 0 && lineLeft - k <= wordGap) { if (column[k]) lineLeft = k; k-- } }
            var lineRight = band.to - 1
            run { var k = band.to; while (k < w && k - lineRight <= wordGap) { if (column[k]) lineRight = k; k++ } }
            if (i == 0 && piece.indent <= 0f) {
                var c0 = lineLeft
                while (c0 < band.to && !column[c0]) c0++
                var c1 = c0
                while (c1 < band.to && column[c1]) c1++
                var c2 = c1
                while (c2 < band.to && !column[c2]) c2++
                if (c2 < band.to && c1 - c0 <= linePx * .45f && c2 - c1 >= linePx * .3f) {
                    var blobTop = band.height; var blobBottom = -1
                    for (y in 0 until band.height) for (x in c0 until c1) if (on[y * w + x]) { blobTop = min(blobTop, y); blobBottom = max(blobBottom, y) }
                    if (blobBottom >= blobTop && blobBottom - blobTop + 1 <= linePx * .4f) textStart = c2
                }
            }
            left = min(left, lineLeft); right = max(right, lineRight + 1)
        }
        val stroke = if (counted == 0) 0.0 else weighted / counted
        val weight = weightOf(stroke.toFloat())
        val skip = max(2, (linePx * .25f).toInt())
        var x = (if (left == Int.MAX_VALUE) l else left) - skip
        while (x >= 0 && !anyInk[x]) x--
        var x2 = (if (right == Int.MIN_VALUE) r else right) + skip
        while (x2 < w && !anyInk[x2]) x2++
        val gapPx = linePx * .6f
        val textLeft = if (left == Int.MAX_VALUE) piece.bounds.left else left.toFloat() / w
        val textRight = if (right == Int.MIN_VALUE) piece.bounds.right else right.toFloat() / w
        val leftLimit = if (x < 0) 0f else min(textLeft, (x + gapPx) / w)
        val rightLimit = if (x2 >= w) 1f else max(textRight, (x2 - gapPx) / w)
        return Look(paper or 0xFF000000.toInt(), inkColor or 0xFF000000.toInt(), weight, stroke.toFloat(), leftLimit, rightLimit,
            textLeft, textRight, if (textStart < 0) -1f else textStart.toFloat() / w,
            sizes.sorted().let { if (it.isEmpty()) piece.lineHeight * SIZE_OF_BOX else it[it.size / 2] })
    }

    fun overlays(pieces: List<Piece>, looks: List<Look>, texts: List<String?>, lines: List<OcrResult.Line>): List<TranslationOverlay.Item> {
        if (pieces.isEmpty()) return emptyList()
        val ratios = pieces.indices.map { looks[it].size / pieces[it].lineHeight }.filter { it > 0f }.sorted()
        val usualRatio = ratios.getOrNull(ratios.size / 2) ?: SIZE_OF_BOX
        val height = FloatArray(pieces.size) { k ->
            val box = pieces[k].lineHeight / latinReach(pieces[k].text); val size = looks[k].size
            if (size > 0f && size / box < usualRatio * .85f) size / usualRatio else box
        }
        val order = pieces.indices.sortedBy { height[it] }
        val group = IntArray(pieces.size)
        var g = 0
        for ((n, k) in order.withIndex()) {
            if (n > 0 && height[k] > height[order[n - 1]] * 1.15f) g++
            group[k] = g
        }
        val all = lines.ifEmpty { pieces.flatMap { it.lines } }
        val contentLeft = all.minOf { it.bounds.left }
        val contentRight = all.maxOf { it.bounds.right }
        val out = mutableListOf<TranslationOverlay.Item>()
        for ((i, piece) in pieces.withIndex()) {
            val text = texts.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (same(text, piece.text)) continue
            val look = looks[i]
            val kin = pieces.indices.filter { group[it] == group[i] }
            val lineHeight = kin.flatMap { k -> List(pieces[k].lines.size) { height[k] } }.sorted().let { it[it.size / 2] }
            val strokes = kin.map { looks[it].stroke }.sorted()
            val usual = strokes[strokes.size / 2]
            val stroke = if (abs(look.stroke - usual) <= .012f || piece.text.length < 6) usual else look.stroke
            val o = piece.bounds
            val b = Region(min(o.left, look.left), o.top, max(o.right, look.right), o.bottom)
            val indent = when {
                piece.indent > 0f -> o.left + piece.indent - b.left
                look.textStart > b.left -> look.textStart - b.left
                else -> 0f
            }
            fun own(line: OcrResult.Line) = piece.lines.any { it.bounds.top == line.bounds.top && it.bounds.bottom == line.bounds.bottom && it.bounds.right == line.bounds.right }
            var left = b.left; var right = b.right
            var align = TranslationOverlay.Align.LEFT
            if (piece.lines.size == 1) {
                val others = all.filterNot(::own)
                val leftShared = abs(o.left - contentLeft) < .02f || others.any { abs(it.bounds.left - o.left) < .008f }
                val rightMargin = contentRight - o.right < .02f
                val freeLeft = b.left - look.leftLimit; val freeRight = look.rightLimit - b.right
                val boxed = look.leftLimit > 0f && look.rightLimit < 1f && max(freeLeft, freeRight) < .2f &&
                    abs(freeLeft - freeRight) <= .35f * max(freeLeft, freeRight)
                align = when {
                    boxed -> TranslationOverlay.Align.CENTER
                    leftShared -> TranslationOverlay.Align.LEFT
                    rightMargin -> TranslationOverlay.Align.RIGHT
                    else -> TranslationOverlay.Align.LEFT
                }
                when (align) {
                    TranslationOverlay.Align.LEFT -> right = max(b.right, min(look.rightLimit, max(contentRight, 1f - contentLeft)))
                    TranslationOverlay.Align.RIGHT -> left = min(b.left, max(look.leftLimit, contentLeft))
                    TranslationOverlay.Align.CENTER -> {
                        val middle = (b.left + b.right) / 2
                        val half = min(middle - look.leftLimit, look.rightLimit - middle)
                        left = min(b.left, middle - half); right = max(b.right, middle + half)
                    }
                }
            }
            val pitch = if (piece.lines.size > 1) (b.bottom - b.top) / piece.lines.size else lineHeight * 1.3f
            var reach = min(1f, b.bottom + lineHeight * 2.2f)
            for (line in all) {
                val u = line.bounds
                if (u.top >= b.bottom - lineHeight * .3f && u.left < right && u.right > left && !own(line))
                    reach = min(reach, u.top - lineHeight * .15f)
            }
            out += TranslationOverlay.Item(b, text, lineHeight, pitch, max(reach, b.bottom), look.paper, look.ink,
                weightOf(stroke), indent, piece.lines.first().bounds.bottom, left, right, align, group[i])
        }
        return out
    }

    fun latinReach(text: String): Float {
        if (text.any { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN }) return 1f
        val rises = text.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt()[]{}|/" }
        val hangs = text.any { it in "gjpqy()[]{}|" }
        return when {
            rises && hangs -> 1f
            rises || hangs -> .76f
            text.any { it.isLetter() } -> .55f
            else -> 1f
        }
    }

    fun weightOf(stroke: Float) = when {
        stroke >= .112f -> 700
        stroke >= .097f -> 600
        else -> 400
    }

    private fun same(a: String, b: String): Boolean {
        fun squash(s: String) = s.filter { !it.isWhitespace() }.lowercase()
        return squash(a) == squash(b)
    }

    private fun luminance(c: Int) = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

    private fun median(colors: List<Int>): Int {
        if (colors.isEmpty()) return 0xFFFFFFFF.toInt()
        fun channel(shift: Int) = colors.map { (it shr shift) and 0xFF }.sorted()[colors.size / 2]
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
