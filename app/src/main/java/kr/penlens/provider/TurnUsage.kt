package kr.penlens.provider

internal data class TurnUsage(val model: String, val input: Long, val cached: Long, val output: Long, val plan: Boolean = false) {
    val cacheRate: Double get() = if (input > 0) cached.toDouble() / input else 0.0
}
