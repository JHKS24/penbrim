package kr.penlens.domain

internal object FolderPath {
    const val MAX = 256

    fun name(path: String): String = path.substringAfterLast('/')

    fun parent(path: String): String = if ('/' in path) path.substringBeforeLast('/') else ""

    fun depth(path: String): Int = path.count { it == '/' }

    fun child(parent: String, name: String): String = if (parent.isEmpty()) name else "$parent/$name"

    fun within(path: String, folder: String): Boolean = folder.isEmpty() || path == folder || path.startsWith("$folder/")

    fun label(path: String): String = path.split('/').joinToString(" › ")

    fun rename(path: String, from: String, to: String): String = when {
        path == from -> to
        path.startsWith("$from/") -> to + path.substring(from.length)
        else -> path
    }

    fun tree(paths: Collection<String>): List<String> {
        val all = LinkedHashSet<String>()
        for (path in paths) {
            if (path.isBlank()) continue
            var at = path
            while (true) {
                all.add(at)
                if ('/' !in at) break
                at = parent(at)
            }
        }
        return all.filter { it.isNotBlank() }.sortedWith(ORDER)
    }

    fun children(parent: String, tree: Collection<String>): List<String> =
        tree.filter { it.isNotEmpty() && it != parent && parent(it) == parent }.sortedWith(ORDER)

    fun counts(folders: Iterable<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (folder in folders) {
            if (folder.isBlank()) continue
            var at = folder
            while (true) {
                out[at] = (out[at] ?: 0) + 1
                if ('/' !in at) break
                at = parent(at)
            }
        }
        return out
    }

    fun problem(name: String, parent: String): String? = when {
        name.isBlank() -> "폴더 이름을 써 주세요."
        '/' in name -> "폴더 이름에는 /를 쓸 수 없어요."
        child(parent, name.trim()).length > MAX -> "폴더 이름이 너무 길어요."
        else -> null
    }

    private val ORDER = Comparator<String> { a, b ->
        val x = a.split('/')
        val y = b.split('/')
        for (i in 0 until minOf(x.size, y.size)) {
            val c = x[i].compareTo(y[i])
            if (c != 0) return@Comparator c
        }
        x.size - y.size
    }
}
