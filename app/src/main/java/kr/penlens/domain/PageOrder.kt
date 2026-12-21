package kr.penlens.domain

import java.io.IOException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal sealed interface PageOperation {
    object INSERT : PageOperation
    object MOVE : PageOperation
    object DUPLICATE : PageOperation
    data class MoveGroup(val slots: Set<Int>) : PageOperation
    data class RestoreOrder(val slots: List<Int>) : PageOperation
}

internal object PageOrder {
    const val MAX_PAGES = 5000

    data class Change(val slots: List<Int>, val activeSlot: Int, val newSlot: Int?)

    fun identity(count: Int): List<Int> {
        if (count !in 1..MAX_PAGES) throw CodedIOException(ErrorCode.EDT_501)
        return (0 until count).toList()
    }

    fun validate(slots: List<Int>, count: Int = slots.size): List<Int> {
        if (count !in 1..MAX_PAGES || slots.size != count) throw CodedIOException(ErrorCode.EDT_502)
        val seen = BooleanArray(count)
        for (slot in slots) {
            if (slot !in seen.indices || seen[slot]) throw CodedIOException(ErrorCode.EDT_502)
            seen[slot] = true
        }
        return slots.toList()
    }

    fun plan(slots: List<Int>, operation: PageOperation, destination: Int, sourceSlot: Int): Change {
        val old = validate(slots)
        if (sourceSlot !in old.indices) throw CodedIOException(ErrorCode.EDT_503)
        if (operation is PageOperation.RestoreOrder) {
            val saved = operation.slots.toSet()
            val order = operation.slots.iterator()
            return Change(old.map { if (it in saved) order.next() else it }, sourceSlot, null)
        }
        val moving = when (operation) {
            PageOperation.MOVE -> setOf(sourceSlot)
            is PageOperation.MoveGroup -> operation.slots
            else -> emptySet()
        }
        val allocated = if (operation == PageOperation.INSERT || operation == PageOperation.DUPLICATE) old.size else null
        if (allocated != null && allocated >= MAX_PAGES) throw CodedIOException(ErrorCode.EDT_504)
        val sourceOrNew = allocated ?: sourceSlot
        val next = old.filterNotTo(mutableListOf()) { it in moving }
        if (destination !in 0..next.size) throw CodedIOException(ErrorCode.EDT_505)
        if (allocated == null) next.addAll(destination, old.filter { it in moving })
        else next.add(destination, allocated)
        return Change(next.toList(), sourceOrNew, allocated)
    }
}
