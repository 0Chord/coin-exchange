package com.exchange.core.marketdata.book

import com.exchange.core.common.MarketId
import java.math.BigInteger
import java.util.Collections
import java.util.TreeMap

class PublicOrderBook(
    private val marketId: MarketId,
) {
    private val bids = TreeMap<Long, BigInteger>(reverseOrder())
    private val asks = TreeMap<Long, BigInteger>()

    var appliedThrough: Long = 0
        private set

    /** 거절도 순번을 소비한다. 여러 호가가 바뀌는 결과는 전체를 검증한 후 반영한다. */
    fun apply(update: BookUpdate) {
        require(update.marketId == marketId) { "호가 매칭 결과의 마켓이 다릅니다" }
        val sequence = update.resultSequence
        require(sequence > 0 && sequence - 1 == appliedThrough) {
            "호가 매칭 결과가 연속되지 않습니다: 처리=$appliedThrough, 수신=$sequence"
        }

        val updated = HashMap<PriceLevelKey, BigInteger>()
        for (change in update.changes) {
            val key = PriceLevelKey(change.side, change.price.value)
            val previous = updated[key] ?: levels(key.side)[key.price] ?: BigInteger.ZERO
            val quantity = previous.add(BigInteger.valueOf(change.quantityDelta))
            require(quantity.signum() >= 0) { "호가 잔량이 음수입니다: ${key.side} ${key.price}" }
            updated[key] = quantity
        }

        for ((key, quantity) in updated) {
            val levels = levels(key.side)
            if (quantity.signum() == 0) levels.remove(key.price) else levels[key.price] = quantity
        }
        appliedThrough = sequence
    }

    fun snapshot(): PublicOrderBookSnapshot =
        PublicOrderBookSnapshot(
            asOfMatchingResultSequence = appliedThrough,
            bids = bestLevels(bids),
            asks = bestLevels(asks),
        )

    private fun levels(side: BookSide): TreeMap<Long, BigInteger> = if (side == BookSide.BUY) bids else asks

    private fun bestLevels(levels: Map<Long, BigInteger>): List<PublicOrderBookLevel> {
        val best = ArrayList<PublicOrderBookLevel>(minOf(DEPTH, levels.size))
        for ((price, quantity) in levels) {
            best.add(PublicOrderBookLevel(price, quantity.toString()))
            if (best.size == DEPTH) break
        }
        return Collections.unmodifiableList(best)
    }

    companion object {
        const val DEPTH = 10
    }
}
