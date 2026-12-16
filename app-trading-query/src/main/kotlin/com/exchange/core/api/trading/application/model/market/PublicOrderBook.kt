package com.exchange.core.api.trading.application.model.market

import com.exchange.core.order.Side
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import java.math.BigInteger
import java.util.Collections
import java.util.TreeMap

/** Archive 재생 작업 하나가 검증된 매칭 결과를 받아 호가를 갱신한다. */
class PublicOrderBook(
    private val expectedStream: MatchingResultStream,
) {
    private data class LevelKey(
        val side: Side,
        val price: Long,
    )

    private val bids = TreeMap<Long, BigInteger>(reverseOrder())
    private val asks = TreeMap<Long, BigInteger>()

    var appliedThrough: Long = 0
        private set

    /** 거절도 순번을 소비한다. 여러 호가가 바뀌는 결과는 전체를 검증한 후 반영한다. */
    fun apply(result: MatchingResultEnvelope) {
        require(result.stream == expectedStream) { "호가 매칭 결과의 출처가 다릅니다" }
        val sequence = result.resultSequence
        require(sequence > 0 && sequence - 1 == appliedThrough) {
            "호가 매칭 결과가 연속되지 않습니다: 처리=$appliedThrough, 수신=$sequence"
        }

        val updated = HashMap<LevelKey, BigInteger>()
        when (result.outcome) {
            MatchingOutcome.MATCHED -> {
                val taker = result.effects.first()
                if (taker.disposition == MatchingOrderDisposition.RESTING) {
                    stageQuantity(updated, taker, requireNotNull(taker.afterQuantity).value)
                }
                for (index in 1 until result.effects.size) {
                    val maker = result.effects[index]
                    val change = requireNotNull(maker.afterQuantity).value - requireNotNull(maker.beforeQuantity).value
                    stageQuantity(updated, maker, change)
                }
            }

            MatchingOutcome.CANCELLED, MatchingOutcome.EXPIRED -> {
                val cancelled = result.effects.single()
                stageQuantity(updated, cancelled, -requireNotNull(cancelled.beforeQuantity).value)
            }

            MatchingOutcome.NOT_EXECUTED, MatchingOutcome.CANCEL_REJECTED -> {
            }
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

    private fun stageQuantity(
        updated: MutableMap<LevelKey, BigInteger>,
        effect: MatchingOrderEffect,
        change: Long,
    ) {
        val key = LevelKey(effect.side, requireNotNull(effect.origin.order.price).value)
        val previous = updated[key] ?: levels(key.side)[key.price] ?: BigInteger.ZERO
        val quantity = previous.add(BigInteger.valueOf(change))
        require(quantity.signum() >= 0) { "호가 잔량이 음수입니다: ${key.side} ${key.price}" }
        updated[key] = quantity
    }

    private fun levels(side: Side): TreeMap<Long, BigInteger> = if (side == Side.BUY) bids else asks

    private fun bestLevels(levels: Map<Long, BigInteger>): List<PublicOrderBookLevel> {
        val best = ArrayList<PublicOrderBookLevel>(minOf(DEPTH, levels.size))
        for ((price, quantity) in levels) {
            best.add(PublicOrderBookLevel(price, quantity.toString()))
            if (best.size == DEPTH) break
        }
        return Collections.unmodifiableList(best)
    }

    private companion object {
        const val DEPTH = 10
    }
}
