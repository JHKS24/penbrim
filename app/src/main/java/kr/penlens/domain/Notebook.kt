package kr.penlens.domain

import java.io.InputStream
import java.util.UUID

enum class NoteLayout { CONTINUOUS, SINGLE }

enum class Kind { PDF, NOTE }
enum class Tool { PEN, HIGHLIGHTER, ERASER, SELECT, AREA_ERASER, LASSO, TEXT }

enum class Brush(val label: String) {
    BALLPOINT("볼펜"), FOUNTAIN("만년필"), PENCIL("연필"), BRUSH("붓펜"), CALLIGRAPHY("캘리그래피");
    companion object {
        fun parse(name: String?): Brush = entries.firstOrNull { it.name == name } ?: BALLPOINT
    }
}

enum class PaperSize(val label: String, val aspect: Float) {
    LANDSCAPE("가로", 850f / 568f), PORTRAIT("세로", 1f / 1.41421f);
}

data class Point(val x: Float, val y: Float, val pressure: Float = 1f)
data class Region(val left: Float, val top: Float, val right: Float, val bottom: Float)
data class PageImage(val id: String, val page: Int, val bounds: Region, val createdAt: Long, val ext: String)
data class Stroke(val tool: Tool, val color: Int, val width: Float, val points: List<Point>,
                  val brush: Brush = Brush.BALLPOINT, val at: Long = 0L, val gradient: Int = 0)
data class Notebook(
    val id: String, val name: String, val kind: Kind, val folder: String,
    val pages: Int = 1, val page: Int = 0, val modified: Long = 0
) {
    val title get() = name
}

interface NotebookStore {
    fun notebooks(): List<Notebook>
    fun folders(): List<String>
    fun addFolder(name: String)
    fun save(notebook: Notebook)
    fun ink(id: String, page: Int): List<Stroke>
    fun saveInk(id: String, page: Int, strokes: List<Stroke>)
    fun writePdf(id: String, input: InputStream)
    fun removePdf(id: String)
    fun attach(id: String, filename: String, input: InputStream)
}

class Library(private val store: NotebookStore, private val pageCount: (String) -> Int) {
    fun all() = store.notebooks().sortedByDescending { it.modified }
    fun folders() = store.folders()
    fun addFolder(name: String) = store.addFolder(name)
    fun newNote(title: String, folder: String) =
        Notebook(UUID.randomUUID().toString(), title, Kind.NOTE, folder, modified = System.currentTimeMillis())
            .also(store::save)

    fun importPdf(title: String, folder: String, input: InputStream): Notebook {
        val id = UUID.randomUUID().toString()
        val pages = try {
            store.writePdf(id, input)
            pageCount(id)
        } catch (error: Exception) {
            store.removePdf(id)
            throw error
        }
        return Notebook(id, title, Kind.PDF, folder, pages, modified = System.currentTimeMillis()).also(store::save)
    }

    fun open(notebook: Notebook) = Editor(
        notebook.copy(modified = System.currentTimeMillis()).also(store::save), store
    )
}

class Editor(initial: Notebook, private val store: NotebookStore) {
    var notebook = initial
        private set
    var tool = Tool.PEN
    var color = 0xFF252525.toInt()
    var thickness = .6f
    var brush = Brush.BALLPOINT
    var opacity = 1f
    var gradient = 0
    var pressure = true
    var zoom = 1f
    var panX = 0f
    var panY = 0f
    var region: Region? = null
    var strokes = store.ink(notebook.id, notebook.page)
        private set

    private data class Part(val slot: Int, val before: List<Stroke>, val after: List<Stroke>)
    private data class Change(val parts: List<Part>, val also: ((undo: Boolean) -> Unit)? = null)
    private val undo = ArrayDeque<Change>()
    private val redo = ArrayDeque<Change>()
    var touched: List<Int> = emptyList()
        private set
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun goTo(page: Int, preloaded: List<Stroke>? = null) {
        if (page !in 0 until notebook.pages || page == notebook.page) return
        notebook = notebook.copy(page = page)
        store.save(notebook)
        strokes = preloaded ?: store.ink(notebook.id, page)
        region = null
        panX = 0f
        panY = 0f
    }

    internal fun replacePageMetadata(next: Notebook, historySlots: Set<Int> = emptySet()) {
        require(next.id == notebook.id && next.kind == notebook.kind)
        notebook = next
        strokes = store.ink(next.id, next.page)
        region = null
        panX = 0f
        panY = 0f
        undo.removeAll { step -> step.parts.any { it.slot !in historySlots } }
        redo.removeAll { step -> step.parts.any { it.slot !in historySlots } }
    }

    internal fun updateFiling(book: Notebook) {
        notebook = notebook.copy(name = book.name, folder = book.folder)
    }

    internal fun rename(name: String) {
        notebook = notebook.copy(name = name)
        store.save(notebook)
    }

    fun addPage() {
        notebook = notebook.copy(pages = notebook.pages + 1)
        goTo(notebook.pages - 1)
    }

    fun appendInk(page: Int, added: List<Stroke>) {
        if (added.isEmpty()) return
        if (page == notebook.page) changeInk(strokes + added)
        else {
            val before = store.ink(notebook.id, page)
            val after = before + added
            store.saveInk(notebook.id, page, after)
            record(Change(listOf(Part(page, before, after))))
        }
    }

    fun changeInk(next: List<Stroke>) = changeInk(next, null)

    internal fun changeInk(next: List<Stroke>, beforeCorrection: List<Stroke>?, also: ((undo: Boolean) -> Unit)? = null) {
        if (next === strokes || next == strokes) return
        if (beforeCorrection != null) record(Change(listOf(Part(notebook.page, strokes, beforeCorrection))))
        record(Change(listOf(Part(notebook.page, beforeCorrection ?: strokes, next)), also))
        saveInk(next)
    }

    fun moveInk(keep: List<Stroke>, page: Int, added: List<Stroke>, preloaded: List<Stroke>? = null,
                also: ((undo: Boolean) -> Unit)? = null) {
        if (page !in 0 until notebook.pages || page == notebook.page) return
        val from = Part(notebook.page, strokes, keep)
        goTo(page, preloaded)
        val to = Part(page, strokes, strokes + added)
        saveInk(to.after)
        store.saveInk(notebook.id, from.slot, keep)
        record(Change(listOf(from, to), also))
    }

    fun recordOther(also: (undo: Boolean) -> Unit) = record(Change(emptyList(), also))

    private fun record(change: Change) {
        undo.addLast(change)
        while (undo.size > HISTORY) undo.removeFirst()
        redo.clear()
    }

    fun undo(): Int? {
        val step = undo.removeLastOrNull() ?: return null
        redo.addLast(step)
        for (part in step.parts.asReversed()) { show(part.slot); saveInk(part.before) }
        step.also?.invoke(true)
        touched = step.parts.map { it.slot }
        return notebook.page
    }

    fun redo(): Int? {
        val step = redo.removeLastOrNull() ?: return null
        undo.addLast(step)
        for (part in step.parts) { show(part.slot); saveInk(part.after) }
        step.also?.invoke(false)
        touched = step.parts.map { it.slot }
        return notebook.page
    }

    private fun show(slot: Int) {
        if (slot == notebook.page || slot !in 0 until notebook.pages) return
        val x = panX
        goTo(slot)
        panX = x
    }

    fun attach(filename: String, input: InputStream) = store.attach(notebook.id, filename, input)

    private fun saveInk(next: List<Stroke>) {
        strokes = next
        store.saveInk(notebook.id, notebook.page, next)
    }

    companion object { const val HISTORY = 300 }
}

enum class Provider(val label: String) {
    OPENAI("OpenAI API"), CHATGPT("ChatGPT OAuth"), CLAUDE("Claude API"), GEMINI("Gemini API"),
    COMPATIBLE("다른 API")
}

data class Question(val notebook: Notebook, val region: Region, val text: String, val provider: Provider)
data class Answer(val paragraphs: List<String>, val equation: String? = null)
fun interface QuestionService { fun answer(question: Question): Answer }
