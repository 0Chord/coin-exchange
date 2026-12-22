package com.exchange.core.trading.funding.dispatch

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import java.util.concurrent.atomic.AtomicReferenceArray

internal class DispatchProgress(
    ringCapacity: Int,
) {
    var issued = 0L
    var matchingAppliedThrough = 0L
    var dispatchBytes = 0L
    var activeOrders = 0
    var activeBytes = 0L
    private val ring = if (ringCapacity > 0) AtomicReferenceArray<FundsOrderDispatch>(ringCapacity) else null
    private val outstanding = if (ring == null) linkedMapOf<Long, FundsOrderDispatch>() else null
    val outstandingCount: Long get() = issued - matchingAppliedThrough

    fun entryAt(sequence: Long): FundsOrderDispatch? {
        val slots = ring ?: return checkNotNull(outstanding)[sequence]
        val entry = slots.get(slot(sequence, slots.length()))
        return entry?.takeIf { it.dispatchSequence == sequence }
    }

    fun retain(entry: FundsOrderDispatch) {
        val slots = ring
        if (slots == null) {
            check(checkNotNull(outstanding).put(entry.dispatchSequence, entry) == null)
        } else {
            val index = slot(entry.dispatchSequence, slots.length())
            check(slots.get(index) == null)
            slots.lazySet(index, entry)
        }
    }

    fun retire(sequence: Long) {
        val slots = ring
        if (slots == null) {
            check(checkNotNull(outstanding).remove(sequence) != null)
        } else {
            val index = slot(sequence, slots.length())
            check(slots.get(index)?.dispatchSequence == sequence)
            slots.lazySet(index, null)
        }
    }

    fun outstandingEntries(): List<FundsOrderDispatch> {
        outstanding?.let { return it.values.toList() }
        return List(Math.toIntExact(outstandingCount)) { offset ->
            checkNotNull(entryAt(matchingAppliedThrough + offset + 1))
        }
    }

    private fun slot(
        sequence: Long,
        capacity: Int,
    ): Int = ((sequence - 1) % capacity).toInt()
}
