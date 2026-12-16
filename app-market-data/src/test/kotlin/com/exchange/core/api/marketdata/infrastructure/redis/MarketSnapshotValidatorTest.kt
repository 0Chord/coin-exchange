package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.LatestSettledTrade
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookLevel
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarketSnapshotValidatorTest {
    private val market = "BTC-USDT"
    private val bid = PublicOrderBookLevel(99, "18446744073709551614")
    private val ask = PublicOrderBookLevel(100, "2")
    private val book = PublicOrderBookQueryResult(OrderQueryCode.ORDER_BOOK_FOUND, market, 42, listOf(bid), listOf(ask))

    @Test
    fun `호가는 Long을 넘는 합산 수량을 허용하되 모든 가격과 수량이 양수여야 한다`() {
        assertTrue(MarketSnapshotValidator.validBook(market, book))
        for (quantity in listOf("", "0", "-9", "01", "1.5", "2e7", "1 ")) {
            val invalid = book.copy(asks = listOf(ask, PublicOrderBookLevel(101, quantity)))
            assertFalse(MarketSnapshotValidator.validBook(market, invalid), quantity)
        }
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(bids = listOf(bid.copy(price = 0)))))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(asOfMatchingResultSequence = 0)))
        val empty = book.copy(asOfMatchingResultSequence = 0, bids = emptyList(), asks = emptyList())
        assertTrue(MarketSnapshotValidator.validBook(market, empty))
    }

    @Test
    fun `정렬되지 않거나 겹치거나 공개 깊이를 넘은 호가는 거절한다`() {
        val bids = (99L downTo 90L).map { bid.copy(price = it) }
        val asks = (100L..109L).map { ask.copy(price = it) }
        assertTrue(MarketSnapshotValidator.validBook(market, book.copy(bids = bids, asks = asks)))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(bids = bids.reversed())))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(asks = asks.reversed())))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(asks = listOf(ask, ask))))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(bids = listOf(ask))))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(bids = bids + bid.copy(price = 89))))
    }

    @Test
    fun `체결 내역이 없거나 원본이 준비되지 않았으면 가격을 함께 노출하지 않는다`() {
        val trade = LatestSettledTrade(101, 1, Instant.EPOCH)
        val latest = LatestSettledTradeQueryResult(OrderQueryCode.LATEST_SETTLED_TRADE, market, 2, trade)
        assertTrue(MarketSnapshotValidator.validTrade(market, latest))
        assertFalse(MarketSnapshotValidator.validTrade(market, latest.copy(trade = trade.copy(price = -1))))
        assertFalse(MarketSnapshotValidator.validTrade(market, latest.copy(trade = trade.copy(quantity = 0))))
        assertFalse(MarketSnapshotValidator.validTrade(market, latest.copy(asOfSettlementResultSequence = 0)))
        assertFalse(MarketSnapshotValidator.validTrade(market, latest.copy(code = OrderQueryCode.NO_SETTLED_TRADE_AS_OF)))
        assertFalse(MarketSnapshotValidator.validTrade(market, latest.copy(code = OrderQueryCode.QUERY_UNAVAILABLE)))
        assertFalse(MarketSnapshotValidator.validBook(market, book.copy(code = OrderQueryCode.QUERY_NOT_READY)))
    }
}
