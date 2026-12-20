package com.exchange.core.matching.engine

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class MixedRuleMatchingTest {
    private val id = MarketId("B-Q")
    private val previous = MarketDefinition(id, AssetId("B"), AssetId("Q"), 0, rules = OrderRules(listOf(PriceTickBand(1, 1)), null, null))
    private val current =
        previous.copy(
            priceTick = 10,
            entryStep = 10,
            marketOrderProtectionBps = 0,
            rules = OrderRules(listOf(PriceTickBand(10, 10)), 10_000, 12_000),
        )
    private val maker =
        SubmitOrderCommand(
            id,
            OrderId("a"),
            UserId("A"),
            Side.BUY,
            OrderType.LIMIT,
            TimeInForce.GTC,
            Price(1_001),
            Quantity(3),
            marketDefinition = previous,
        )
    private val sell =
        maker.copy(
            orderId = OrderId("b"),
            userId = UserId("B"),
            side = Side.SELL,
            price = Price(1_000),
            quantity = Quantity(10),
            marketDefinition = current,
        )
    private val marketSell =
        sell.copy(orderType = OrderType.MARKET, timeInForce = TimeInForce.IOC, price = null, takerFeePartsPerMillion = 800)

    @Test
    fun `기존 호가에 일부 체결된 잔량이 입력 간격과 최소액 미만이어도 복구 후 취소할 수 있다`() {
        val engine = MatchingEngine()
        engine.process(maker)
        assertFailsWith<IllegalArgumentException> { engine.process(sell.copy(price = maker.price)) }
        assertFailsWith<IllegalArgumentException> { engine.process(sell.copy(quantity = Quantity(11))) }
        val events = engine.process(sell)
        MatchingResultValidator.validateCompleteEvents(sell, 2, 2, 3, events)
        assertEquals(maker.price, assertIs<TradeExecuted>(events.first()).price)
        assertEquals(Quantity(7), assertIs<OrderEnteredBook>(events.last()).remainingQuantity)
        val restored = MatchingEngine()
        restored.restoreActiveCheckpoint(engine.activeCheckpoint())
        val cancel = CancelOrderCommand(id, sell.orderId, sell.userId)
        val cancelled = restored.process(cancel)
        assertEquals(engine.process(cancel), cancelled)
        assertEquals(Quantity(7), assertIs<OrderCancelled>(cancelled.single()).remainingQuantity)
    }

    @Test
    fun `시장가 매도는 구호가에 접수 당시 한도와 보호 폭을 적용한다`() {
        val engine = MatchingEngine()
        engine.process(maker)
        engine.process(maker.copy(orderId = OrderId("c"), price = Price(999)))
        assertFailsWith<IllegalArgumentException> { engine.process(marketSell.copy(quantity = Quantity(11))) }
        val over = marketSell.copy(orderId = OrderId("over"), quantity = Quantity(20))
        val rejected = assertIs<MarketOrderTerminated>(engine.process(over).single())
        assertEquals(MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE, rejected.reason)
        assertEquals(maker.price, rejected.referencePrice)
        val events = engine.process(marketSell)
        MatchingResultValidator.validateCompleteEvents(marketSell, 2, 4, 5, events)
        val end = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(MarketOrderTerminationReason.PRICE_PROTECTION, end.reason)
        assertEquals(maker.price, end.referencePrice)
        assertEquals(Quantity(7), end.remainingQuantity)
        assertEquals(Amount(3_003), end.executedQuoteAmount)
        assertEquals(Amount(2), end.actualFee)
    }

    @Test
    fun `체결 단위가 둘인 구호가 세 건에서 IOC는 잔량을 취소하고 FOK는 전량 체결 가능할 때만 소진한다`() {
        val before = previous.copy(quantityStep = 2)
        val after = current.copy(quantityStep = 2, entryStep = 10)
        val first = maker.copy(marketDefinition = before, price = Price(1_003), quantity = Quantity(4))
        val second = first.copy(orderId = OrderId("c"), price = Price(1_001))
        val engine = MatchingEngine()
        engine.process(first)
        engine.process(second)
        val snapshot = engine.activeCheckpoint()
        val fok = sell.copy(marketDefinition = after, timeInForce = TimeInForce.FOK)
        val cancelled = engine.process(fok)
        MatchingResultValidator.validateCompleteEvents(fok, 1, 3, 3, cancelled)
        assertEquals(Quantity(10), assertIs<LimitFokTerminated>(cancelled.single()).cancelledQuantity)
        assertEquals(listOf(4L, 4L), engine.restingOrders(id).map { it.remainingQuantity.value })
        val ioc = fok.copy(orderId = OrderId("ioc"), timeInForce = TimeInForce.IOC)
        val partial = engine.process(ioc)
        MatchingResultValidator.validateCompleteEvents(ioc, 3, 4, 6, partial)
        val end = assertIs<LimitIocTerminated>(partial.last())
        assertEquals(Quantity(8), end.filledQuantity)
        assertEquals(Quantity(2), end.cancelledQuantity)
        assertEquals(emptyList(), engine.restingOrders(id))
        val restored = MatchingEngine()
        restored.restoreActiveCheckpoint(snapshot)
        restored.process(second.copy(orderId = OrderId("d")))
        val full = restored.process(fok)
        MatchingResultValidator.validateCompleteEvents(fok, 4, 4, 7, full)
        assertEquals(listOf(4L, 4L, 2L), full.filterIsInstance<TradeExecuted>().map { it.quantity.value })
        assertEquals(Quantity(10), assertIs<LimitFokTerminated>(full.last()).filledQuantity)
        assertEquals(Quantity(2), restored.restingOrders(id).single().remainingQuantity)
    }

    @Test
    fun `시장가 매도는 최초 기준가로 계산한 원수량의 상한을 포함하고 정수 범위를 넘으면 체결하지 않는다`() {
        for (price in listOf(999L, 1_000L, 1_200L, 1_201L, Long.MAX_VALUE)) {
            val engine = MatchingEngine()
            engine.process(maker.copy(price = Price(price), quantity = Quantity(1)))
            val events = engine.process(marketSell)
            MatchingResultValidator.validateCompleteEvents(marketSell, events.size, 2, events.size + 1L, events)
            val result = assertIs<MarketOrderTerminated>(events.last())
            assertEquals(Price(price), result.referencePrice)
            if (price in 1_000L..1_200L) {
                assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, result.reason)
                assertEquals(Amount(price), result.executedQuoteAmount)
                assertEquals(Quantity(9), result.remainingQuantity)
            } else {
                assertEquals(MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE, result.reason)
                assertEquals(Quantity(10), result.remainingQuantity)
                assertEquals(Quantity(1), engine.restingOrders(id).single().remainingQuantity)
            }
        }
    }

    @Test
    fun `시장가 매수는 입력 간격보다 작은 수량도 예산과 체결 단위에 맞춰 매수한다`() {
        val engine = MatchingEngine()
        engine.process(maker.copy(side = Side.SELL, quantity = Quantity(15)))
        val buy = marketSell.copy(side = Side.BUY, quantity = null, quoteBudget = Amount(10_000))
        val events = engine.process(buy)
        MatchingResultValidator.validateCompleteEvents(buy, 2, 2, 3, events)
        val end = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Quantity(9), end.executedQuantity)
        assertEquals(Amount(984), end.unusedQuoteBudget)
        assertEquals(Quantity(6), engine.restingOrders(id).single().remainingQuantity)
    }
}
