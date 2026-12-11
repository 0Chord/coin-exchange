package com.exchange.core.matching.engine

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultException
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class LimitIocMatchingTest {
    private val market = MarketId("A-Q")

    @Test
    fun `지정가 IOC 매수 전량을 더 낮은 가격으로 체결한다`() {
        assertOutcome(Side.BUY, makers = listOf(900L to 3L), tradePrice = 900, filled = 3, cancelled = 0)
    }

    @Test
    fun `지정가 IOC 매수는 한도 안의 한 개를 체결하고 잔량을 종료한다`() {
        assertOutcome(Side.BUY, makers = listOf(900L to 1L, 1_100L to 2L), tradePrice = 900, filled = 1, cancelled = 2)
    }

    @Test
    fun `지정가 IOC 매수는 한도 밖 매도 호가를 그대로 둔다`() {
        assertOutcome(Side.BUY, makers = listOf(1_100L to 3L), tradePrice = null, filled = 0, cancelled = 3)
    }

    @Test
    fun `지정가 IOC 매도 전량을 더 높은 가격으로 체결한다`() {
        assertOutcome(Side.SELL, makers = listOf(1_100L to 3L), tradePrice = 1_100, filled = 3, cancelled = 0)
    }

    @Test
    fun `지정가 IOC 매도는 한도 안의 한 개를 체결하고 잔량을 종료한다`() {
        assertOutcome(Side.SELL, makers = listOf(1_100L to 1L, 900L to 2L), tradePrice = 1_100, filled = 1, cancelled = 2)
    }

    @Test
    fun `지정가 IOC 매도는 한도 밖 매수 호가를 그대로 둔다`() {
        assertOutcome(Side.SELL, makers = listOf(900L to 3L), tradePrice = null, filled = 0, cancelled = 3)
    }

    @Test
    fun `가격 한도와 같은 호가는 양쪽 모두 FIFO로 체결한다`() {
        for (side in Side.entries) {
            val engine = MatchingEngine()
            val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
            engine.process(submit("first", makerSide, 1_000, 1))
            engine.process(submit("second", makerSide, 1_000, 3))
            val command = submit("ioc", side, 1_000, 3, TimeInForce.IOC)

            val events = engine.process(command)

            val trades = events.filterIsInstance<TradeExecuted>()
            assertEquals(listOf(OrderId("first"), OrderId("second")), trades.map { it.makerOrderId })
            assertEquals(listOf(Quantity(1), Quantity(2)), trades.map { it.quantity })
            assertEquals(listOf(Price(1_000), Price(1_000)), trades.map { it.price })
            assertEquals(LimitIocTerminated(market, 5L, command.orderId, Quantity(3), Quantity.ZERO), events.last())
            val remaining = engine.restingOrders(market).single()
            assertEquals(OrderId("second"), remaining.orderId)
            assertEquals(Quantity(1), remaining.remainingQuantity)
        }
    }

    @Test
    fun `종료 이벤트까지 결과 한도에 들어가야 전체 체결을 적용한다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker", Side.SELL, 900, 3))
        val before = engine.restingOrders(market)
        val command = submit("ioc", Side.BUY, 1_000, 3, TimeInForce.IOC)

        assertEquals(BoundedSubmitPreparation.TooLarge, engine.prepareSubmitBounded(command, 1))
        assertEquals(before, engine.restingOrders(market))
        assertEquals(1L, engine.lastEngineSequence(market))

        val plan = assertIs<BoundedSubmitPreparation.Prepared>(engine.prepareSubmitBounded(command, 2)).plan
        val events = engine.apply(plan)
        assertEquals(LimitIocTerminated(market, 3L, command.orderId, Quantity(3), Quantity.ZERO), events.last())
        assertEquals(emptyList(), engine.restingOrders(market))
    }

    @Test
    fun `기록된 자동 종료 수량과 주문 조건을 복원 전에 대조한다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker", Side.SELL, 900, 1))
        val command = submit("ioc", Side.BUY, 1_000, 3, TimeInForce.IOC)
        val events = engine.process(command)
        val end = assertIs<LimitIocTerminated>(events.last())

        MatchingResultValidator.validateCompleteEvents(command, 2, 2L, 3L, events)
        assertFailsWith<MatchingResultException> {
            MatchingResultValidator.validateCompleteEvents(
                command,
                2,
                2L,
                3L,
                listOf(events.first(), end.copy(filledQuantity = Quantity(2), cancelledQuantity = Quantity(1))),
            )
        }
        val wrongCancelledQuantity = listOf(events.first(), end.copy(cancelledQuantity = Quantity(1)))
        assertFailsWith<MatchingResultException> {
            MatchingResultValidator.validateCompleteEvents(command, 2, 2L, 3L, wrongCancelledQuantity)
        }
        assertFailsWith<MatchingResultException> {
            MatchingResultValidator.validateCompleteEvents(command.copy(timeInForce = TimeInForce.GTC), 2, 2L, 3L, events)
        }
    }

    private fun assertOutcome(
        side: Side,
        makers: List<Pair<Long, Long>>,
        tradePrice: Long?,
        filled: Long,
        cancelled: Long,
    ) {
        val engine = MatchingEngine()
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        for ((index, maker) in makers.withIndex()) {
            val (price, quantity) = maker
            engine.process(submit("maker-$index", makerSide, price, quantity))
        }
        val command = submit("ioc", side, 1_000, 3, TimeInForce.IOC)

        val events = engine.process(command)

        val firstSequence = makers.size + 1L
        val endSequence = if (tradePrice == null) firstSequence else firstSequence + 1L
        val expectedEnd = LimitIocTerminated(market, endSequence, command.orderId, Quantity(filled), Quantity(cancelled))
        if (tradePrice != null) {
            assertEquals(2, events.size)
            val trade = assertIs<TradeExecuted>(events.first())
            assertEquals(firstSequence, trade.engineSequence)
            assertEquals(OrderId("maker-0"), trade.makerOrderId)
            assertEquals(command.orderId, trade.takerOrderId)
            assertEquals(side, trade.side)
            assertEquals(Price(tradePrice), trade.price)
            assertEquals(Quantity(filled), trade.quantity)
        } else {
            assertEquals(1, events.size)
        }
        assertEquals(expectedEnd, events.last())
        assertEquals(expectedEnd.engineSequence, engine.lastEngineSequence(market))
        val remainingMakers = if (filled == 0L) makers else makers.drop(1)
        assertEquals(remainingMakers, engine.restingOrders(market).map { it.price.value to it.remainingQuantity.value })
    }

    private fun submit(
        id: String,
        side: Side,
        price: Long,
        quantity: Long,
        timeInForce: TimeInForce = TimeInForce.GTC,
    ) = SubmitOrderCommand(market, OrderId(id), UserId(id), side, OrderType.LIMIT, timeInForce, Price(price), Quantity(quantity))
}
