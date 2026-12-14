package com.exchange.core.trading.protocol.result

import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.tradingTextBytes

/** 신규의 대기·최종 거절과 취소의 성공·거절도 모두 완결된 전달 결과다. */
class MatchingResultEnvelope(
    val stream: MatchingResultStream,
    val resultSequence: Long,
    val input: FundsOrderDispatch,
    val outcome: MatchingOutcome,
    val reason: MatchingNotExecutedReason?,
    val engineSequenceBefore: Long,
    val engineSequenceAfter: Long,
    events: List<MatchingEvent>,
    effects: List<MatchingOrderEffect>,
    val expiredAtEpochMillis: Long? = null,
) {
    val events: List<MatchingEvent> = java.util.List.copyOf(events)
    val effects: List<MatchingOrderEffect> = java.util.List.copyOf(effects)
    val formatVersion: Int get() = input.inputContractVersion
    val dispatchedInput: FundsOrderDispatch? get() = input.takeUnless { outcome == MatchingOutcome.EXPIRED }
    val eventCount: Int get() = events.size
    val resultId: String get() =
        "M$formatVersion:${stream.matchingLineage.high}:${stream.matchingLineage.low}:" +
            "${stream.fundsLineage.high}:${stream.fundsLineage.low}:${stream.marketId.value}:" +
            "${stream.ownershipEpoch}:${stream.configurationVersion}:$resultSequence"

    // 같은 불변 결과를 서비스와 전달 작업이 읽는다. 계산된 크기만 공유한다.
    @Volatile
    private var cachedCanonicalBytes = 0L

    val canonicalBytes: Long
        get() {
            val cached = cachedCanonicalBytes
            if (cached != 0L) return cached
            val bytes = measureCanonicalBytes(TradingSizeOptions.measureIdWithoutString)
            cachedCanonicalBytes = bytes
            return bytes
        }

    internal fun measureCanonicalBytes(sizeResultIdWithoutString: Boolean): Long {
        val expiryBytes = if (expiredAtEpochMillis == null) 0L else Long.SIZE_BYTES.toLong()
        val textBytes =
            if (sizeResultIdWithoutString) {
                stream.fixedResultTextBytes() + formatVersion.toLong().decimalWidth() + resultSequence.decimalWidth()
            } else {
                2L * Int.SIZE_BYTES + tradingTextBytes(stream.marketId.value) + tradingTextBytes(resultId)
            }
        val header = HEADER_BYTES + expiryBytes + textBytes
        var bytes = Math.addExact(header, input.dispatchCanonicalBytes)
        for (event in events) bytes = Math.addExact(bytes, matchingEventBytes(event))
        for (effect in effects) bytes = Math.addExact(bytes, effect.canonicalBytes)
        return bytes
    }

    override fun equals(other: Any?): Boolean =
        other is MatchingResultEnvelope && stream == other.stream && resultSequence == other.resultSequence &&
            input == other.input && outcome == other.outcome && reason == other.reason &&
            engineSequenceBefore == other.engineSequenceBefore &&
            engineSequenceAfter == other.engineSequenceAfter && events == other.events && effects == other.effects &&
            expiredAtEpochMillis == other.expiredAtEpochMillis

    override fun hashCode(): Int =
        listOf(
            stream,
            resultSequence,
            input,
            outcome,
            reason,
            engineSequenceBefore,
            engineSequenceAfter,
            events,
            effects,
            expiredAtEpochMillis,
        ).hashCode()

    internal companion object {
        const val HEADER_BYTES = 104L
    }
}
