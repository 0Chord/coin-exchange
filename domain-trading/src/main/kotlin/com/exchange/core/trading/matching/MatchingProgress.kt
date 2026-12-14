package com.exchange.core.trading.matching

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicReferenceArray

internal class MatchingProgress(
    ringCapacity: Int,
) {
    var appliedThrough = 0L
    var lastSourceAdmissionSequence = 0L
    var lastSourceMarketAdmissionSequence = 0L
    var resultIssued = 0L
    var fundsSettledThrough = 0L
    var settledDispatchThrough = 0L
    var settledEngineSequence = 0L
    var resultBytes = 0L
    var activeOrders = 0
    var activeBytes = 0L
    private val ring = if (ringCapacity > 0) AtomicReferenceArray<MatchingResultEnvelope>(ringCapacity) else null
    private val outstanding = if (ring == null) linkedMapOf<Long, MatchingResultEnvelope>() else null
    private var shiftedDispatchResults: MutableMap<Long, MatchingResultEnvelope>? = null
    private var expirations: TreeSet<FundsOrderDispatch>? = null
    val outstandingCount: Long get() = resultIssued - fundsSettledThrough

    fun resultForDispatch(sequence: Long): MatchingResultEnvelope? =
        shiftedDispatchResults?.get(sequence)
            ?: resultAt(sequence)?.takeIf { it.dispatchedInput?.dispatchSequence == sequence }

    fun nextExpiration(): FundsOrderDispatch? = expirations?.first()

    fun trackExpiration(input: FundsOrderDispatch) {
        if (input.order.expiresAtEpochMillis == null) return
        val deadlines = expirations ?: TreeSet(expirationOrder).also { expirations = it }
        check(deadlines.add(input))
    }

    fun forgetExpiration(input: FundsOrderDispatch) {
        if (input.order.expiresAtEpochMillis == null) return
        val deadlines = checkNotNull(expirations)
        check(deadlines.remove(input))
        if (deadlines.isEmpty()) expirations = null
    }

    fun resultAt(sequence: Long): MatchingResultEnvelope? {
        val slots = ring ?: return checkNotNull(outstanding)[sequence]
        if (sequence <= 0) return null
        val result = slots.get(slot(sequence, slots.length()))
        return result?.takeIf { it.resultSequence == sequence }
    }

    fun retain(result: MatchingResultEnvelope) {
        val dispatch = result.dispatchedInput?.dispatchSequence
        if (dispatch != null && dispatch != result.resultSequence) {
            val index = shiftedDispatchResults ?: HashMap<Long, MatchingResultEnvelope>().also { shiftedDispatchResults = it }
            check(index.put(dispatch, result) == null)
        }
        val slots = ring
        if (slots == null) {
            check(checkNotNull(outstanding).put(result.resultSequence, result) == null)
        } else {
            val index = slot(result.resultSequence, slots.length())
            check(slots.get(index) == null)
            slots.lazySet(index, result)
        }
    }

    fun retire(result: MatchingResultEnvelope) {
        val dispatch = result.dispatchedInput?.dispatchSequence
        if (dispatch != null && dispatch != result.resultSequence) {
            val index = checkNotNull(shiftedDispatchResults)
            check(index.remove(dispatch) === result)
            if (index.isEmpty()) shiftedDispatchResults = null
        }
        val slots = ring
        if (slots == null) {
            check(checkNotNull(outstanding).remove(result.resultSequence) === result)
        } else {
            val index = slot(result.resultSequence, slots.length())
            check(slots.get(index) === result)
            slots.lazySet(index, null)
        }
    }

    fun outstandingThrough(through: Long): List<MatchingResultEnvelope> {
        outstanding?.let { return it.values.takeWhile { result -> result.resultSequence <= through } }
        val count = Math.toIntExact(through - fundsSettledThrough)
        return List(count) { offset -> checkNotNull(resultAt(fundsSettledThrough + offset + 1)) }
    }

    private fun slot(
        sequence: Long,
        capacity: Int,
    ): Int = ((sequence - 1) % capacity).toInt()

    companion object {
        val expirationOrder =
            compareBy<FundsOrderDispatch> { checkNotNull(it.order.expiresAtEpochMillis) }.thenBy { it.dispatchSequence }
    }
}
