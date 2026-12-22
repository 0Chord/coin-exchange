package com.exchange.core.trading.funding.state

import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

/** 보존된 영수증을 마켓별로 재생해 마지막 정산과 같은 지점에 도달했는지 검사한다. */
internal class ResultRecoveryCursor(
    private val entry: FundsResultStreamRecovery,
) {
    private var lastResult = entry.retiredThrough
    private var lastEngine = entry.retiredEngineSequence
    private var marketAdmission = entry.retiredMarketAdmissionSequence
    private var dispatch = entry.retiredDispatchThrough
    private var sourceAdmission = 0L
    private var count = 0
    private var bytes = 0L

    fun requireNext(result: MatchingResultEnvelope) {
        require(lastResult < Long.MAX_VALUE && result.resultSequence == lastResult + 1)
        require(result.engineSequenceBefore == lastEngine)
    }

    fun advance(
        result: MatchingResultEnvelope,
        seenAdmissions: MutableSet<Long>,
    ) {
        val consumed = result.dispatchedInput
        if (consumed == null) {
            require(result.input.dispatchSequence <= dispatch)
        } else {
            require(consumed.dispatchSequence == Math.addExact(dispatch, 1L))
            dispatch = consumed.dispatchSequence
        }
        if (consumed != null && !consumed.isCancellation) {
            require(seenAdmissions.add(result.input.admissionSequence))
            require(result.input.admissionSequence > sourceAdmission)
            require(result.input.marketAdmissionSequence == Math.addExact(marketAdmission, 1L))
            sourceAdmission = result.input.admissionSequence
            marketAdmission = result.input.marketAdmissionSequence
        } else {
            require(result.input.marketAdmissionSequence <= marketAdmission)
        }
        lastResult = result.resultSequence
        lastEngine = result.engineSequenceAfter
        count = Math.addExact(count, 1)
        bytes = Math.addExact(bytes, result.canonicalBytes)
    }

    fun requireComplete() {
        require(lastResult == entry.resultThrough && lastEngine == entry.settledEngineSequence)
        require(marketAdmission == entry.settledMarketAdmissionSequence && dispatch == entry.settledDispatchThrough)
        require(count == entry.receiptEntries && bytes == entry.receiptBytes)
    }
}
