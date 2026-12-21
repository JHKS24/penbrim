package kr.penlens.tutor

internal object TutorPrefs {
    fun pictureLine(preference: String?): String = when (preference) {
        "often" -> "Student's picture preference: draw a picture in most steps where one helps."
        "helps" -> "Student's picture preference: draw only when a picture explains better than words."
        "words" -> "Student's picture preference: words only; draw nothing unless asked."
        else -> ""
    }
}
