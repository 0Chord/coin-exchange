package com.exchange.core.marketdata.book

import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PublicOrderBookAggregationTest {
    private val market = MarketId("BTC-USDT")
    private val book = PublicOrderBook(market)

    @Test
    fun `마켓이나 순번이 다르면 건너뛰지 않고 빈 결과도 한 번만 처리한다`() {
        assertFailsWith<IllegalArgumentException> { book.apply(BookUpdate(MarketId("SUI-USDT"), 1, emptyList())) }
        assertFailsWith<IllegalArgumentException> { book.apply(BookUpdate(market, 0, emptyList())) }
        assertFailsWith<IllegalArgumentException> { book.apply(BookUpdate(market, 2, emptyList())) }
        assertEquals(0L, book.appliedThrough)

        book.apply(BookUpdate(market, 1, emptyList()))
        assertFailsWith<IllegalArgumentException> { book.apply(BookUpdate(market, 1, emptyList())) }
        assertEquals(PublicOrderBookSnapshot(1, emptyList(), emptyList()), book.snapshot())
    }

    @Test
    fun `나중에 합이 양수가 되더라도 중간 잔량이 음수인 결과는 통째로 거절한다`() {
        val bid = BookLevelChange(BookSide.BUY, Price(92), 10)
        val ask = BookLevelChange(BookSide.SELL, Price(95), 4)
        book.apply(BookUpdate(market, 1, listOf(bid, ask)))
        val before = book.snapshot()
        val changes = listOf(bid.copy(quantityDelta = -5), ask.copy(quantityDelta = -6), ask)
        assertFailsWith<IllegalArgumentException> { book.apply(BookUpdate(market, 2, changes)) }
        assertEquals(before, book.snapshot())

        book.apply(BookUpdate(market, 2, listOf(ask.copy(quantityDelta = -4))))
        assertEquals(PublicOrderBookSnapshot(2, before.bids, emptyList()), book.snapshot())
        assertEquals(listOf(PublicOrderBookLevel(95, "4")), before.asks)
    }

    @Test
    fun `공개 깊이를 넘어선 가격대와 Long 범위를 넘은 수량이 보존된다`() {
        val bids = (100L..110L).map { BookLevelChange(BookSide.BUY, Price(it), 1) }.toMutableList()
        bids.add(BookLevelChange(BookSide.BUY, Price(100), Long.MAX_VALUE))
        val first = BookUpdate(market, 1, bids)
        bids.clear()
        book.apply(first)
        assertEquals((110L downTo 101L).toList(), book.snapshot().bids.map { it.price })

        book.apply(BookUpdate(market, 2, listOf(BookLevelChange(BookSide.BUY, Price(110), -1))))
        val remaining = book.snapshot().bids
        assertEquals((109L downTo 100L).toList(), remaining.map { it.price })
        assertEquals("9223372036854775808", remaining.last().quantity)
    }
}
