package com.exchange.core.trading.protocol.result

import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

/** 같은 원본을 참조하더라도 보관 책임마다 전송 한도를 따로 차감한다. */
object MatchingResultCharge {
    internal const val RESULT_FIXED_BYTES = MatchingResultEnvelope.HEADER_BYTES

    fun active(input: FundsOrderDispatch): Long = input.dispatchCanonicalBytes

    fun effect(effect: MatchingOrderEffect): Long = effect.canonicalBytes

    fun event(event: MatchingEvent): Long = matchingEventBytes(event)

    fun result(result: MatchingResultEnvelope): Long = result.canonicalBytes

    internal fun result(
        result: MatchingResultEnvelope,
        sizeResultIdWithoutString: Boolean,
    ): Long = result.measureCanonicalBytes(sizeResultIdWithoutString)
}
