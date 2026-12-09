package kr.penlens.ui

import java.text.Collator
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook

internal enum class LibrarySort(val title: String) {
    RECENT("수정한 날짜(내림차순)"), OLDEST("수정한 날짜(오름차순)"),
    TITLE("이름(가나다순)"), TITLE_DESC("이름(가나다 역순)"), PAGES("쪽 많은 순");

    val byDate get() = this == RECENT || this == OLDEST
}

internal class LibrarySection(val title: String?, val notes: List<Notebook>)

internal object LibraryQuery {
    const val PINNED = "즐겨찾기"
    private const val DAY = 86_400_000L

    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    fun apply(documents: List<Notebook>, folder: String?, query: String, favoritesOnly: Boolean,
              favorites: Set<String>, pinned: Set<String>, sort: LibrarySort, locale: Locale = Locale.KOREAN): List<Notebook> {
        val terms = normalized(query).split(Regex("\\s+")).filter(String::isNotEmpty)
        val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        val titleOrder = Comparator<Notebook> { a, b -> collator.compare(normalized(a.name), normalized(b.name)) }
        val byId = compareBy<Notebook> { it.id }
        val secondary = when (sort) {
            LibrarySort.RECENT -> compareByDescending<Notebook> { it.modified }.then(titleOrder)
            LibrarySort.OLDEST -> compareBy<Notebook> { it.modified }.then(titleOrder)
            LibrarySort.TITLE -> titleOrder.thenByDescending { it.modified }
            LibrarySort.TITLE_DESC -> titleOrder.reversed().thenByDescending { it.modified }
            LibrarySort.PAGES -> compareByDescending<Notebook> { it.pages }.then(titleOrder)
        }
        return documents.asSequence()
            .filter { (folder == null || it.folder == folder) && (!favoritesOnly || it.id in favorites) }
            .filter {
                val haystack = normalized(listOf(it.name, it.title, it.folder, if (it.kind == Kind.PDF) "PDF" else "노트").joinToString(" "))
                terms.all(haystack::contains)
            }
            .sortedWith(compareByDescending<Notebook> { it.id in pinned }.then(secondary).then(byId))
            .toList()
    }

    fun sections(notes: List<Notebook>, pinned: Set<String>, byDate: Boolean, now: Long,
                 zone: TimeZone = TimeZone.getDefault()): List<LibrarySection> {
        val day = Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val today = day.timeInMillis
        val year = day.get(Calendar.YEAR)
        val month = Calendar.getInstance(zone)
        fun label(note: Notebook): String? = when {
            note.id in pinned -> PINNED
            !byDate -> null
            note.modified >= today -> "오늘"
            note.modified >= today - 6 * DAY -> "이번 주"
            note.modified >= today - 29 * DAY -> "이번 달"
            else -> {
                month.timeInMillis = note.modified
                val m = month.get(Calendar.MONTH) + 1
                if (month.get(Calendar.YEAR) == year) "${m}월" else "${month.get(Calendar.YEAR)}년 ${m}월"
            }
        }
        val out = ArrayList<LibrarySection>()
        var title: String? = null
        var run = ArrayList<Notebook>()
        for (note in notes) {
            val next = label(note)
            if (run.isNotEmpty() && next != title) { out.add(LibrarySection(title, run)); run = ArrayList() }
            title = next
            run.add(note)
        }
        if (run.isNotEmpty()) out.add(LibrarySection(title, run))
        return out
    }
}
