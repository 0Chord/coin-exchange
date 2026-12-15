package com.exchange.core.trading.protocol.result

import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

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

    @Volatile
    private var cachedCanonicalBytes = 0L

    val canonicalBytes: Long
        get() {
            val cached = cachedCanonicalBytes
            if (cached != 0L) return cached
            val bytes = measureCanonicalBytes()
            cachedCanonicalBytes = bytes
            return bytes
        }

    private fun measureCanonicalBytes(): Long {
        val expiryBytes = if (expiredAtEpochMillis == null) 0L else Long.SIZE_BYTES.toLong()
        val textBytes = stream.fixedResultTextBytes() + decimalWidth(formatVersion.toLong()) + decimalWidth(resultSequence)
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

    override fun hashCode(): Int {
        var hash = 31 + stream.hashCode()
        hash = 31 * hash + resultSequence.hashCode()
        hash = 31 * hash + input.hashCode()
        hash = 31 * hash + outcome.hashCode()
        hash = 31 * hash + reason.hashCode()
        hash = 31 * hash + engineSequenceBefore.hashCode()
        hash = 31 * hash + engineSequenceAfter.hashCode()
        hash = 31 * hash + events.hashCode()
        hash = 31 * hash + effects.hashCode()
        return 31 * hash + expiredAtEpochMillis.hashCode()
    }

    internal companion object {
        const val HEADER_BYTES = 104L
    }
}
