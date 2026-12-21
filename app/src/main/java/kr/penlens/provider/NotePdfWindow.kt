package kr.penlens.provider

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class NotePdfCoverage(val kind: String, val firstPage: Int, val lastPage: Int, val totalPages: Int,
                                    val reason: String? = null, val changed: String? = null) {
    val contextLine: String? get() = if (kind == "part")
        "노트 PDF는 크기나 쪽 수 제한 때문에 전체 ${totalPages}쪽 중 ${firstPage}쪽부터 ${lastPage}쪽까지 담고 있습니다." else null

    companion object {
        fun pageChange(positions: List<Int>, total: Int): String {
            fun span(first: Int, last: Int) = if (first == last) "$first" else "$first-$last"
            fun runs(values: List<Int>): List<Pair<Int, Int>> = values.fold(mutableListOf()) { runs, value ->
                runs.apply { if (isNotEmpty() && last().second + 1 == value) this[lastIndex] = last().first to value else add(value to value) }
            }
            var pdfPage = 1
            val mapped = runs(positions).joinToString(", ") { (first, last) ->
                val pdfFirst = pdfPage
                pdfPage += last - first + 1
                if (first == last) "PDF page $pdfFirst is note page ${first + 1}"
                else "PDF pages ${span(pdfFirst, pdfPage - 1)} are note pages ${span(first + 1, last + 1)}"
            }
            val shown = positions.toSet()
            val missing = (0 until total).filter { it !in shown }
            val absent = when (missing.size) {
                0 -> null
                1 -> "Note page ${missing[0] + 1} is not in the PDF."
                else -> "Note pages ${runs(missing).joinToString(", ") { (first, last) -> span(first + 1, last + 1) }} are not in the PDF."
            }
            return listOfNotNull("The note has changed since the PDF above was made. It now has $total ${if (total == 1) "page" else "pages"}.",
                "$mapped.", absent, "When you mention a page, use the note's page numbers.").joinToString(" ")
        }
    }
}

internal object NotePdfWindow {
    data class Result(val file: File?, val coverage: NotePdfCoverage)
    fun indices(total: Int, center: Int, count: Int): List<Int> {
        if (total <= 0) return emptyList()
        val middle = center.coerceIn(0, total - 1)
        val picked = mutableListOf(middle)
        var distance = 1
        while (picked.size < count.coerceIn(1, total)) {
            if (middle + distance < total) picked += middle + distance
            if (picked.size < count && middle - distance >= 0) picked += middle - distance
            distance++
        }
        return picked.sorted()
    }

    @Synchronized
    fun prepare(order: List<Int>, slot: Int?, byteLimit: Long, pageLimit: Int, output: File,
                continuing: Boolean = false, cache: Boolean = false, parts: (List<Int>) -> NotePdfParts,
                pictured: Boolean = true, export: (List<Int>, File) -> NotePdfParts?): Result {
        require(order.isNotEmpty() && byteLimit > 0 && pageLimit > 0)
        val metadata = File(output.path + ".range.json")
        val center = order.indexOf(slot).coerceAtLeast(0)
        if (cache && continuing && output.length() in 1..byteLimit) {
            val saved = runCatching { JSONObject(metadata.readText()) }.getOrNull()
            val cached = runCatching {
                if (saved == null) return@runCatching null
                val slots = saved.getJSONArray("slots")
                val sent = NotePdfParts.decode(saved.getJSONObject("parts"))
                val positions = sent.slots.map(order::indexOf)
                if (slots.length() <= pageLimit && (saved.getString("kind") == "whole" ||
                        (0 until slots.length()).any { slots.getInt(it) == order[center] }) &&
                    sent.slots == (0 until slots.length()).map(slots::getInt) &&
                    positions.zipWithNext().all { (before, after) -> before < after } &&
                    sent.remainIn(parts(sent.slots.filter(order::contains))) &&
                    (pictured || sent.pages.firstOrNull { it.slot == order[center] }?.let { kept -> parts(listOf(kept.slot)).pages.singleOrNull() == kept } == true)) {
                    output.setLastModified(System.currentTimeMillis()); metadata.setLastModified(System.currentTimeMillis())
                    val first = saved.getInt("first"); val last = saved.getInt("last"); val total = saved.getInt("total")
                    val moved = positions.first() + 1 != first || positions.last() + 1 != last || order.size != total
                    Result(output, NotePdfCoverage(saved.getString("kind"), first, last, total,
                        changed = if (moved) NotePdfCoverage.pageChange(positions, order.size) else null))
                } else null
            }.getOrNull()
            if (cached != null) return cached
        }
        val temp = File.createTempFile("note-window-", ".pdf", output.parentFile)
        try {
            fun finish(chosen: List<Int>, kind: String, drawn: NotePdfParts?): Result {
                val slots = chosen.map(order::get)
                if (cache) metadata.delete()
                if (!temp.renameTo(output)) temp.copyTo(output, overwrite = true)
                val coverage = NotePdfCoverage(kind, chosen.first() + 1, chosen.last() + 1, order.size)
                if (cache) metadata.writeText(JSONObject().put("kind", kind).put("first", coverage.firstPage)
                    .put("last", coverage.lastPage).put("total", order.size).put("slots", JSONArray(slots))
                    .apply { if (drawn != null && drawn.slots == slots) put("parts", drawn.json()) }.toString())
                return Result(output, coverage)
            }
            val target = byteLimit * 9 / 10
            var count = minOf(order.size, pageLimit)
            if (order.size <= pageLimit) {
                val drawn = export(order, temp)
                val fullSize = temp.length()
                if (fullSize in 1..byteLimit) return finish(order.indices.toList(), "whole", drawn)
                val average = ((fullSize + order.size - 1) / order.size).coerceAtLeast(1)
                count = (target / average).coerceIn(1, count.toLong()).toInt()
            }
            for (attempt in 0..3) {
                val chosen = indices(order.size, center, count)
                val drawn = export(chosen.map(order::get), temp)
                val size = temp.length()
                if (size in 1..target) return finish(chosen, "part", drawn)
                if (count == 1) break
                count = if (attempt == 2) 1 else minOf(count - 1, (count.toLong() * target / size.coerceAtLeast(1)).toInt()).coerceAtLeast(1)
            }
            return Result(null, NotePdfCoverage("none", center + 1, center + 1, order.size, "singlePageTooLarge"))
        } finally { temp.delete() }
    }
}
