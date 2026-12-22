package com.exchange.core.api.trading.infrastructure.aeron.archive

import java.util.concurrent.atomic.LongAdder

/** Verified Archive replay diagnostics and fallback state for one source. */
class ArchiveReplayReuseMetrics(
    val reuseRecordingLog: Boolean = false,
) {
    val replayStarts = LongAdder()
    val reusedPages = LongAdder()
    val boundaryReopens = LongAdder()
    val transportReconnects = LongAdder()
    val verifiedPages = LongAdder()
    val verifiedApplicationFrames = LongAdder()
    val verifiedPayloadBytes = LongAdder()
    val verifiedLogSpanBytes = LongAdder()
    val recordingLogHandleReusedPages = LongAdder()
    val recordingLogFreshFallbacks = LongAdder()
    val recordingLogOverlapChecks = LongAdder()
    val lookaheadOfferedPages = LongAdder()
    val lookaheadOfferedWindowBytes = LongAdder()
    val previouslyOfferedBytesConsumed = LongAdder()

    @Volatile var fallbackReason: String? = null

    fun snapshot(): Map<String, Any?> =
        mapOf(
            "replayStarts" to replayStarts.sum(),
            "reusedPages" to reusedPages.sum(),
            "boundaryReopens" to boundaryReopens.sum(),
            "transportReconnects" to transportReconnects.sum(),
            "verifiedPages" to verifiedPages.sum(),
            "verifiedApplicationFrames" to verifiedApplicationFrames.sum(),
            "verifiedPayloadBytes" to verifiedPayloadBytes.sum(),
            "verifiedLogSpanBytes" to verifiedLogSpanBytes.sum(),
            "recordingLogHandleReusedPages" to recordingLogHandleReusedPages.sum(),
            "recordingLogFreshFallbacks" to recordingLogFreshFallbacks.sum(),
            "recordingLogOverlapChecks" to recordingLogOverlapChecks.sum(),
            "lookaheadOfferedPages" to lookaheadOfferedPages.sum(),
            "lookaheadOfferedWindowBytes" to lookaheadOfferedWindowBytes.sum(),
            "previouslyOfferedBytesConsumed" to previouslyOfferedBytesConsumed.sum(),
            "fallbackReason" to fallbackReason,
        )
}
