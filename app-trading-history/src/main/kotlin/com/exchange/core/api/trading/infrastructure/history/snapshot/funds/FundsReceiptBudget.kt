package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.common.MarketId
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.funding.state.FundsResultStreamRecovery

/** 잔여 한도는 스냅샷의 프레임 길이가 아닌 복원한 매칭 결과의 정규 크기로 계산한다. */
internal class FundsReceiptBudget(
    private val streams: List<FundsResultStreamRecovery>,
    private val limits: FundsResultLimits,
    private val bytes: Long,
) {
    private val declaredByMarket = streams.associateBy { it.stream.marketId }
    private val marketCounts = mutableMapOf<MarketId, Int>()
    private val actualMarketBytes = mutableMapOf<MarketId, Long>()
    private var actualBytes = 0L
    val receiptCount: Int

    init {
        require(bytes in 0..limits.maxReceiptBytes) { "funds receipt bytes exceed their bound" }
        var declaredBytes = 0L
        var declaredEntries = 0
        for (stream in streams) {
            require(stream.receiptBytes in 0..limits.maxMarketReceiptBytes) { "funds market receipt bytes exceed their bound" }
            require(stream.receiptEntries in 0..limits.maxMarketReceiptEntries) { "funds market receipt count exceeds its bound" }
            declaredBytes = Math.addExact(declaredBytes, stream.receiptBytes)
            declaredEntries = Math.addExact(declaredEntries, stream.receiptEntries)
        }
        require(declaredBytes == bytes) { "funds declared receipt byte totals differ" }
        receiptCount = declaredEntries
    }

    fun beginReceipt(market: MarketId) {
        require(market in declaredByMarket) { "funds receipt market differs" }
        val count = Math.addExact(marketCounts[market] ?: 0, 1)
        val declared = declaredByMarket.getValue(market)
        require(count <= declared.receiptEntries) { "funds market receipt count exceeds its declared bound" }
        marketCounts[market] = count
    }

    fun remainingFor(market: MarketId): Long {
        val declared = declaredByMarket.getValue(market)
        val marketBytes = actualMarketBytes[market] ?: 0L
        return minOf(
            limits.maxSingleResultBytes,
            limits.maxReceiptBytes - actualBytes,
            limits.maxMarketReceiptBytes - marketBytes,
            bytes - actualBytes,
            declared.receiptBytes - marketBytes,
        ).also {
            require(it > 0) { "funds receipt logical byte budget exhausted" }
        }
    }

    fun record(
        market: MarketId,
        charge: Long,
    ) {
        require(charge in 1..remainingFor(market)) { "funds receipt result exceeds its remaining logical bound" }
        actualBytes = Math.addExact(actualBytes, charge)
        actualMarketBytes[market] = Math.addExact(actualMarketBytes[market] ?: 0L, charge)
    }

    fun verifyTotals() {
        require(actualBytes == bytes) { "funds receipt byte total differs" }
        for (stream in streams) {
            require((actualMarketBytes[stream.stream.marketId] ?: 0L) == stream.receiptBytes) { "funds market receipt byte total differs" }
            require((marketCounts[stream.stream.marketId] ?: 0) == stream.receiptEntries) { "funds market receipt entry total differs" }
        }
    }
}
