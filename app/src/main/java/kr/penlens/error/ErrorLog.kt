package kr.penlens.error

object ErrorLog {
    @Volatile var sink: (String) -> Unit = { System.err.println("PenbrimError $it") }

    fun swallowed(error: Throwable, place: String) {
        val code = ErrorText.code(error)
        sink(if (code == ErrorCode.SYS_001) "${code.id} $place ${error.javaClass.name}" else "${code.id} $place")
    }

    fun attempt(place: String, work: () -> Unit): Boolean = try {
        work()
        true
    } catch (error: Throwable) {
        swallowed(error, place)
        false
    }
}
