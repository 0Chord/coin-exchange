package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.marketdata.book.BookLevelChange
import com.exchange.core.marketdata.book.BookSide
import com.exchange.core.marketdata.book.BookUpdate
import com.exchange.core.marketdata.book.PublicOrderBook
import com.exchange.core.marketdata.book.PublicOrderBookSnapshot
import com.exchange.core.order.Side
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal class MatchingOrderBook(
    private val expectedStream: MatchingResultStream,
) {
    private val book = PublicOrderBook(expectedStream.marketId)

    val appliedThrough: Long get() = book.appliedThrough

    fun snapshot(): PublicOrderBookSnapshot = book.snapshot()

    fun apply(result: MatchingResultEnvelope) {
        require(result.stream == expectedStream) { "호가 매칭 결과의 출처가 다릅니다" }
        val changes =
            when (result.outcome) {
                MatchingOutcome.MATCHED -> matchedLevels(result.effects)
                MatchingOutcome.CANCELLED, MatchingOutcome.EXPIRED -> listOf(removal(result.effects.single()))
                MatchingOutcome.NOT_EXECUTED, MatchingOutcome.CANCEL_REJECTED -> emptyList()
            }

        book.apply(BookUpdate(result.stream.marketId, result.resultSequence, changes))
    }

    private fun matchedLevels(effects: List<MatchingOrderEffect>): List<BookLevelChange> =
        buildList {
            val taker = effects.first()
            if (taker.disposition == MatchingOrderDisposition.RESTING) {
                add(change(taker, requireNotNull(taker.afterQuantity).value))
            }
            for (index in 1 until effects.size) {
                val maker = effects[index]
                val delta = requireNotNull(maker.afterQuantity).value - requireNotNull(maker.beforeQuantity).value
                add(change(maker, delta))
            }
        }

    private fun removal(effect: MatchingOrderEffect): BookLevelChange = change(effect, -requireNotNull(effect.beforeQuantity).value)

    private fun change(
        effect: MatchingOrderEffect,
        delta: Long,
    ): BookLevelChange {
        val side =
            when (effect.side) {
                Side.BUY -> BookSide.BUY
                Side.SELL -> BookSide.SELL
            }
        return BookLevelChange(side, requireNotNull(effect.origin.order.price), delta)
    }
}
