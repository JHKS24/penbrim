package kr.penlens.domain

internal data class TypedBlock(
    val id: String,
    val page: Int,
    val bounds: Region,
    val text: String,
    val createdAt: Long,
    val rich: RichText = RichText.PLAIN,
    val role: TextRole = TextRole.BOX,
) {
    internal fun isValid(): Boolean = ID.matches(id) && page in 0..MAX_PAGE &&
        createdAt in 1L..MAX_CREATED_AT && validBounds(bounds) && validText(text) && rich.valid(text)

    fun intersects(area: Region): Boolean =
        bounds.left < area.right && bounds.top < area.bottom &&
            bounds.right > area.left && bounds.bottom > area.top

    companion object {
        const val MAX_TEXT_POINTS = 64_000
        const val MAX_PAGE = 4_999
        private const val MAX_CREATED_AT = 253_402_300_799_999L
        internal const val ID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}"
        private val ID = Regex(ID_PATTERN)

        internal fun validBounds(bounds: Region): Boolean {
            val (left, top, right, bottom) = bounds
            return left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f &&
                left < right && top < bottom
        }

        internal fun validText(text: String): Boolean {
            if (text.isBlank() || text.length > MAX_TEXT_POINTS * 2) return false
            var count = 0
            var offset = 0
            while (offset < text.length) {
                val ch = text[offset++]
                if (ch.isHighSurrogate()) {
                    if (offset >= text.length || !text[offset++].isLowSurrogate()) return false
                } else if (ch.isLowSurrogate() || (ch.isISOControl() && ch != '\n' && ch != '\t')) {
                    return false
                }
                if (++count > MAX_TEXT_POINTS) return false
            }
            return true
        }
    }

    override fun toString() = "TypedBlock(id=$id, page=$page, bounds=$bounds, role=$role, createdAt=$createdAt)"
}
