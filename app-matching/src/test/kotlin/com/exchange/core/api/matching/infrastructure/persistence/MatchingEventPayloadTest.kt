package com.exchange.core.api.matching.infrastructure.persistence

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.Side
import kotlin.test.Test
import kotlin.test.assertEquals

class MatchingEventPayloadTest {
    @Test
    fun `trade executed event를 payload로 변환한다`() {
        val event =
            TradeExecuted(
                marketId = MarketId("BTC-KRW"),
                engineSequence = 10,
                makerOrderId = OrderId("ask-1"),
                takerOrderId = OrderId("bid-1"),
                makerUserId = UserId("seller-1"),
                takerUserId = UserId("buyer-1"),
                side = Side.BUY,
                price = Price(100),
                quantity = Quantity(3),
            )

        val payload = MatchingEventPayloadMapper.from(event)

        assertEquals(MatchingEventType.TRADE_EXECUTED, payload.type)
        assertEquals("BTC-KRW", payload.marketId)
        assertEquals(10, payload.engineSequence)
        assertEquals("ask-1", payload.makerOrderId)
        assertEquals("bid-1", payload.takerOrderId)
        assertEquals("seller-1", payload.makerUserId)
        assertEquals("buyer-1", payload.takerUserId)
        assertEquals("BUY", payload.side)
        assertEquals(100, payload.price)
        assertEquals(3, payload.quantity)
    }

    @Test
    fun `order entered event를 payload로 변환한다`() {
        val event =
            OrderEnteredBook(
                marketId = MarketId("BTC-KRW"),
                engineSequence = 1,
                orderId = OrderId("bid-1"),
                userId = UserId("user-1"),
                side = Side.BUY,
                price = Price(100),
                remainingQuantity = Quantity(5),
            )

        val payload = MatchingEventPayloadMapper.from(event)

        assertEquals(MatchingEventType.ORDER_ENTERED_BOOK, payload.type)
        assertEquals("BTC-KRW", payload.marketId)
        assertEquals(1, payload.engineSequence)
        assertEquals("bid-1", payload.orderId)
        assertEquals("user-1", payload.userId)
        assertEquals("BUY", payload.side)
        assertEquals(100, payload.price)
        assertEquals(5, payload.remainingQuantity)
    }

    @Test
    fun `order cancelled event를 payload로 변환한다`() {
        val event =
            OrderCancelled(
                marketId = MarketId("BTC-KRW"),
                engineSequence = 2,
                orderId = OrderId("bid-1"),
                userId = UserId("user-1"),
                remainingQuantity = Quantity(5),
            )

        val payload = MatchingEventPayloadMapper.from(event)

        assertEquals(MatchingEventType.ORDER_CANCELLED, payload.type)
        assertEquals("BTC-KRW", payload.marketId)
        assertEquals(2, payload.engineSequence)
        assertEquals("bid-1", payload.orderId)
        assertEquals("user-1", payload.userId)
        assertEquals(5, payload.remainingQuantity)
    }

    @Test
    fun `cancel rejected event를 payload로 변환한다`() {
        val event =
            OrderCancelRejected(
                marketId = MarketId("BTC-KRW"),
                engineSequence = 3,
                orderId = OrderId("missing"),
                userId = UserId("user-1"),
                reason = "order not found",
            )

        val payload = MatchingEventPayloadMapper.from(event)

        assertEquals(MatchingEventType.ORDER_CANCEL_REJECTED, payload.type)
        assertEquals("BTC-KRW", payload.marketId)
        assertEquals(3, payload.engineSequence)
        assertEquals("missing", payload.orderId)
        assertEquals("user-1", payload.userId)
        assertEquals("order not found", payload.reason)
    }

    @Test
    fun `즉시 종료된 지정가 주문은 정책별로 체결 수량과 취소 수량을 구분해 기록한다`() {
        val market = MarketId("BTC-KRW")
        val orderId = OrderId("bid-9")
        val ioc = LimitIocTerminated(market, 42, orderId, Quantity(3), Quantity(2))
        val fok = LimitFokTerminated(market, 43, orderId, Quantity(0), Quantity(5))

        assertEquals(
            MatchingEventPayload(
                MatchingEventType.LIMIT_IOC_TERMINATED,
                "BTC-KRW",
                42,
                orderId = "bid-9",
                quantity = 3,
                remainingQuantity = 2,
            ),
            MatchingEventPayloadMapper.from(ioc),
        )
        assertEquals(
            MatchingEventPayload(
                MatchingEventType.LIMIT_FOK_TERMINATED,
                "BTC-KRW",
                43,
                orderId = "bid-9",
                quantity = 0,
                remainingQuantity = 5,
            ),
            MatchingEventPayloadMapper.from(fok),
        )
    }

    @Test
    fun `시장가 매수 종료는 미사용 예산과 기준가를 담고 검색 컬럼은 같은 payload에서 만든다`() {
        val event =
            MarketOrderTerminated(
                MarketId("BTC-KRW"),
                44,
                OrderId("buy-2"),
                UserId("user-4"),
                Side.BUY,
                MarketOrderTerminationReason.PRICE_PROTECTION,
                Quantity(2),
                Amount(200),
                Amount(1),
                remainingQuantity = null,
                unusedQuoteBudget = Amount(99),
                referencePrice = Price(100),
            )
        val payload = MatchingEventPayloadMapper.from(event)
        assertEquals(MatchingEventType.MARKET_ORDER_TERMINATED, payload.type)
        assertEquals("PRICE_PROTECTION", payload.reason)
        assertEquals(2L, payload.quantity)
        assertEquals(null, payload.remainingQuantity)
        assertEquals(200L, payload.executedQuoteAmount)
        assertEquals(1L, payload.actualFee)
        assertEquals(99L, payload.unusedQuoteBudget)
        assertEquals(100L, payload.referencePrice)
        val entity = MatchingEventEntity.of(payload, "{}")
        assertEquals(payload.type, entity.eventType)
        assertEquals(payload.engineSequence, entity.engineSequence)
        assertEquals(payload.marketId, entity.marketId)
        assertEquals(payload.orderId, entity.orderId)
        assertEquals(payload.reason, entity.reason)
    }
}
