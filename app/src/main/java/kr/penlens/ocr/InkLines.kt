package kr.penlens.ocr

import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object InkLines {
    data class Line(val strokes: List<Int>, val box: Region, val words: List<Region>, val glyphs: List<List<Region>>)

    private const val W = 1000f
    private const val MAX_LINES = 160

    private class Box(val index: Int, val l: Float, val t: Float, val r: Float, val b: Float) {
        val h get() = b - t
        val cy get() = (t + b) / 2f
    }

    private class Acc(first: Box, h: Float) {
        val members = arrayListOf(first)
        var l = first.l; var t = first.t; var r = first.r; var b = first.b
        var centers = first.cy
        var heights = h
        val cy get() = centers / members.size
        fun add(s: Box, h: Float) { members += s; l = min(l, s.l); t = min(t, s.t); r = max(r, s.r); b = max(b, s.b); centers += s.cy; heights += h }
    }

    fun group(strokes: List<Stroke>, aspect: Float): List<Line> {
        if (!aspect.isFinite() || aspect <= 0f) return emptyList()
        val sq = W / aspect
        val boxes = strokes.mapIndexedNotNull { i, s ->
            if (s.tool != Tool.PEN || s.points.isEmpty()) return@mapIndexedNotNull null
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (p in s.points) { l = min(l, p.x); r = max(r, p.x); t = min(t, p.y); b = max(b, p.y) }
            Box(i, l * W, t * sq, r * W, b * sq)
        }
        if (boxes.isEmpty()) return emptyList()
        val tall = boxes.map { it.h }.filter { it > 4f }.sorted()
        val unit = (if (tall.isEmpty()) 20f else tall[tall.size / 2]).coerceIn(8f, 160f)
        val writing = boxes.filter { it.h <= max(unit * 4.5f, 140f) && (it.r - it.l) <= max(unit * 30f, 400f) }

        val lines = ArrayList<Acc>()
        fun bandHalf(acc: Acc) = acc.heights / acc.members.size / 2f
        fun place(s: Box, small: Boolean) {
            val half = max(s.h, unit * .6f) / 2f
            val st = s.cy - half; val sb = s.cy + half
            var best: Acc? = null
            var bestDistance = Float.MAX_VALUE
            for (acc in lines) {
                val lh = bandHalf(acc)
                val lt = acc.cy - lh; val lb = acc.cy + lh
                val fits = if (small) s.cy in (lt - lh)..(lb + lh)
                    else min(sb, lb) - max(st, lt) >= .45f * min(sb - st, lb - lt)
                if (!fits) continue
                val gap = max(0f, max(acc.l - s.r, s.l - acc.r))
                if (gap > unit * 5f) continue
                val d = abs(acc.cy - s.cy)
                if (d < bestDistance) { bestDistance = d; best = acc }
            }
            if (best == null) lines += Acc(s, max(s.h, unit * .6f)) else best.add(s, max(s.h, unit * .6f))
        }
        val (letters, marks) = writing.partition { it.h >= unit * .5f }
        letters.sortedBy { it.cy }.forEach { place(it, false) }
        marks.sortedBy { it.cy }.forEach { place(it, true) }

        val aspectY = 1f / sq
        fun region(l: Float, t: Float, r: Float, b: Float) = Region(l / W, t * aspectY, r / W, b * aspectY)
        return lines.sortedWith(compareBy<Acc> { it.t }.thenBy { it.l }).take(MAX_LINES).map { acc ->
            val lineH = max(bandHalf(acc) * 2f, unit)
            val glyphs = ArrayList<FloatArray>()
            for (s in acc.members.sortedBy { it.l }) {
                val last = glyphs.lastOrNull()
                if (last != null && s.l <= last[2] + lineH * .08f) {
                    last[1] = min(last[1], s.t); last[2] = max(last[2], s.r); last[3] = max(last[3], s.b)
                } else glyphs += floatArrayOf(s.l, s.t, s.r, s.b)
            }
            val gaps = (1 until glyphs.size).map { glyphs[it][0] - glyphs[it - 1][2] }
            val usual = gaps.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
            val wordGap = min(max(lineH * .35f, usual * 1.8f), lineH * 1.2f)
            val words = ArrayList<Region>()
            val letters = ArrayList<List<Region>>()
            var run = arrayListOf(glyphs[0])
            fun close() {
                words += region(run.minOf { it[0] }, run.minOf { it[1] }, run.maxOf { it[2] }, run.maxOf { it[3] })
                letters += run.map { region(it[0], it[1], it[2], it[3]) }
            }
            for (k in 1 until glyphs.size) {
                if (gaps[k - 1] > wordGap) { close(); run = arrayListOf(glyphs[k]) } else run += glyphs[k]
            }
            close()
            Line(acc.members.map { it.index }.sorted(), region(acc.l, acc.t, acc.r, acc.b), words, letters)
        }
    }

    fun fit(line: Line, text: String): Int {
        val tokens = Regex("\\S+").findAll(text).count()
        val chars = text.count { !it.isWhitespace() }
        return (if (tokens == line.words.size) 2 else 0) + (if (chars == line.glyphs.sumOf { it.size }) 1 else 0)
    }

    fun spans(line: Line, text: String, range: IntRange): List<Region> {
        if (range.isEmpty()) return emptyList()
        val box = line.box
        fun across(from: Region, to: Region) = Region(from.left, box.top, to.right, box.bottom)
        val tokens = Regex("\\S+").findAll(text).map { it.range }.toList()
        if (tokens.isNotEmpty() && tokens.size == line.words.size) {
            val out = ArrayList<Region>()
            for ((k, token) in tokens.withIndex()) {
                val s = max(token.first, range.first); val e = min(token.last, range.last)
                if (s > e) continue
                val letters = line.glyphs[k]
                if (letters.size == token.last - token.first + 1) {
                    out += across(letters[s - token.first], letters[e - token.first])
                } else {
                    val n = (token.last - token.first + 1).toFloat()
                    val w = line.words[k]
                    val a = (s - token.first) / n; val b = (e - token.first + 1) / n
                    out += Region(w.left + a * (w.right - w.left), box.top, w.left + b * (w.right - w.left), box.bottom)
                }
            }
            return out
        }
        val kept = text.indices.filter { !text[it].isWhitespace() }
        if (kept.isEmpty()) return emptyList()
        val first = kept.indexOfFirst { it >= range.first }
        val last = kept.indexOfLast { it <= range.last }
        if (first < 0 || last < first) return emptyList()
        val letters = line.glyphs.flatten()
        if (letters.size == kept.size) return listOf(across(letters[first], letters[last]))
        val n = kept.size.toFloat()
        val width = box.right - box.left
        return listOf(Region(box.left + first / n * width, box.top, box.left + (last + 1) / n * width, box.bottom))
    }
}
