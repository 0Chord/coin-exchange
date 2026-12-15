package com.exchange.core.trading.funding.state

import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration

/** 수신 한 건과 정산 후 비교 원문의 마켓별·공통 보존 상한이다. */
data class FundsResultLimits(
    val maxResultEvents: Int = 1_024,
    val maxSingleResultBytes: Long = 1L * 1_024 * 1_024,
    val maxReceiptEntries: Int = 4_096,
    val maxReceiptBytes: Long = 4L * 1_024 * 1_024,
    val maxMarketReceiptEntries: Int = 2_048,
    val maxMarketReceiptBytes: Long = 2L * 1_024 * 1_024,
) {
    init {
        require(maxResultEvents in 1..1_000_000 && maxSingleResultBytes > 0)
        require(maxReceiptEntries > 0 && maxMarketReceiptEntries > 0)
        require(maxReceiptBytes >= maxSingleResultBytes && maxMarketReceiptBytes >= maxSingleResultBytes) {
            "result receipt budgets must retain one maximum result"
        }
    }

    /** 실제 분리 연결을 조립할 때 생산자의 허용 최대 결과를 빠짐없이 받을 수 있어야 한다. */
    fun requireCompatible(producer: MatchingIntakeLimits) {
        require(maxResultEvents >= producer.maxResultEvents && maxSingleResultBytes >= producer.maxSingleResultBytes) {
            "funds receiver cannot accept every permitted matching result"
        }
    }

    fun snapshotByteUpperBound(configuration: FundsDispatchConfiguration): Long {
        val bound =
            try {
                Math.addExact(
                    configuration.snapshotByteUpperBound,
                    Math.addExact(
                        Math.multiplyExact(maxReceiptBytes, 4L),
                        Math.addExact(maxReceiptEntries.toLong() * 32L, configuration.assignments.size.toLong() * 256L + 1_024L),
                    ),
                )
            } catch (failure: ArithmeticException) {
                throw IllegalArgumentException("funds result limits overflow the snapshot bound", failure)
            }
        require(bound <= FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES) { "funds results exceed the snapshot bound" }
        return bound
    }
}
