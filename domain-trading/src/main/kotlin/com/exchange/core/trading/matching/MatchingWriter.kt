package com.exchange.core.trading.matching

import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

/** 도중에 실패한 변경은 이후 조회와 다른 스레드의 직접 읽기에서 모두 차단한다. */
internal class MatchingWriter(
    val configuration: MatchingIntakeConfiguration,
) {
    class PublishedResults(
        val progress: MatchingProgress,
        val settled: Long,
        val issued: Long,
    )

    @Volatile
    var publishedResults: PublishedResults? = null

    var isBlocked: Boolean = false
        private set

    fun failStop() {
        isBlocked = true
        publishedResults = null
    }

    inline fun mutate(action: () -> Unit) {
        try {
            action()
        } catch (failure: Throwable) {
            failStop()
            throw failure
        }
    }

    fun canRetain(
        state: MatchingData,
        progress: MatchingProgress,
        result: MatchingResultEnvelope,
    ): Boolean {
        val local = configuration.limits.marketLimits.getValue(result.stream.marketId)
        if (state.resultEntries >= configuration.limits.maxResultEntries || progress.outstandingCount >= local.maxResultEntries) {
            return false
        }
        val bytes = result.canonicalBytes
        if (bytes > configuration.limits.maxResultBytes - state.resultBytes || bytes > local.maxResultBytes - progress.resultBytes) {
            return false
        }
        return state.queryResults?.canRecord(result.stream.marketId, configuration.queryResultCharge(result)) != false
    }
}

internal fun nextSequenceOrNull(value: Long): Long? = if (value == Long.MAX_VALUE) null else value + 1
