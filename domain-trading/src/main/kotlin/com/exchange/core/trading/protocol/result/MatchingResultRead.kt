package com.exchange.core.trading.protocol.result

class MatchingResultRead(
    val status: MatchingResultReadStatus,
    entries: List<MatchingResultEnvelope> = emptyList(),
    val fundsSettledThrough: Long = 0,
    val resultIssued: Long = 0,
    val requiredBytes: Long = 0,
    val nextSequence: Long? = null,
) {
    val entries: List<MatchingResultEnvelope> = java.util.List.copyOf(entries)
}
