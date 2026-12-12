package com.exchange.core.matching.engine

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitFokTerminated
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

class LimitFokMatchingTest {
    private val market = MarketId("A-Q")

    @Test
    fun `지정가 FOK 매수는 가격 우선과 같은 가격의 FIFO 순으로 전량 체결한다`() {
        assertFullFill(Side.BUY, bestPrice = 900, outsidePrice = 1_100)
    }

    @Test
    fun `지정가 FOK 매도는 가격 우선과 같은 가격의 FIFO 순으로 전량 체결한다`() {
        assertFullFill(Side.SELL, bestPrice = 1_100, outsidePrice = 900)
    }

    @Test
    fun `지정가 FOK 매수는 일부만 가능하면 체결 없이 상대 주문장을 보존한다`() {
        assertUnfilled(Side.BUY, eligiblePrice = 900, outsidePrice = 1_100)
    }

    @Test
    fun `지정가 FOK 매도는 일부만 가능하면 체결 없이 상대 주문장을 보존한다`() {
        assertUnfilled(Side.SELL, eligiblePrice = 1_100, outsidePrice = 900)
    }

    @Test
    fun `같은 유동성을 노린 뒤 주문은 앞 주문 적용 뒤 전량 체결 가능 여부를 다시 판단한다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker", Side.SELL, 900, 4))
        val first = engine.prepareSubmit(fok("first", Side.BUY))
        val second = fok("second", Side.BUY)
        val staleSecondPlan = engine.prepareSubmit(second)

        val firstEvents = engine.apply(first)
        val afterFirst = engine.restingOrders(market)
        assertEquals(Quantity(3), assertIs<LimitFokTerminated>(firstEvents.last()).filledQuantity)
        assertEquals(Quantity(1), afterFirst.single().remainingQuantity)
        assertFailsWith<IllegalStateException> { engine.apply(staleSecondPlan) }
        assertEquals(afterFirst, engine.restingOrders(market))

        assertEquals(listOf(LimitFokTerminated(market, 4L, second.orderId, Quantity.ZERO, Quantity(3))), engine.process(second))
        assertEquals(afterFirst, engine.restingOrders(market))
    }

    @Test
    fun `전량 체결과 종료가 한도를 넘으면 후보 없이 상대 주문을 유지한다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker", Side.SELL, 900, 3))
        val before = engine.restingOrders(market)
        val command = fok("taker", Side.BUY)

        assertEquals(BoundedSubmitPreparation.TooLarge, engine.prepareSubmitBounded(command, 1))
        assertEquals(before, engine.restingOrders(market))
        assertEquals(1L, engine.lastEngineSequence(market))
    }

    @Test
    fun `체결 이벤트 한도를 넘긴 뒤에도 다음 주문으로 전량이 채워지면 FOK를 미체결로 종료하지 않는다`() {
        val engine = MatchingEngine()
        repeat(3) { engine.process(submit("maker-$it", Side.SELL, 900, 1)) }
        val before = engine.restingOrders(market)
        val command = fok("taker", Side.BUY)

        assertEquals(BoundedSubmitPreparation.TooLarge, engine.prepareSubmitBounded(command, 1))
        assertEquals(before, engine.restingOrders(market))
        assertEquals(3L, engine.lastEngineSequence(market))

        val retry = assertIs<BoundedSubmitPreparation.Prepared>(engine.prepareSubmitBounded(command, 4))
        assertEquals(LimitFokTerminated(market, 7L, command.orderId, Quantity(3), Quantity.ZERO), engine.apply(retry.plan).last())
        assertEquals(emptyList(), engine.restingOrders(market))
    }

    @Test
    fun `순번이 하나 남았을 때 FOK 전량 체결은 거절하고 수량 부족은 마지막 순번으로 종료한다`() {
        val engine = MatchingEngine()
        val makers =
            List(2) { MatchingCheckpoint.Order(OrderId("maker-$it"), UserId("seller"), Side.SELL, Price(900), Quantity(1), Quantity(1)) }
        engine.restoreActiveCheckpoint(MatchingCheckpoint(listOf(MatchingCheckpoint.Market(market, Long.MAX_VALUE - 1, makers))))
        val before = engine.restingOrders(market)
        val command = fok("taker", Side.BUY)

        assertEquals(BoundedSubmitPreparation.SequenceExhausted, engine.prepareSubmitBounded(command.copy(quantity = Quantity(2)), 1))
        assertEquals(Long.MAX_VALUE - 1, engine.lastEngineSequence(market))

        val result = assertIs<BoundedSubmitPreparation.Prepared>(engine.prepareSubmitBounded(command, 1))
        val expected = LimitFokTerminated(market, Long.MAX_VALUE, command.orderId, Quantity.ZERO, Quantity(3))
        assertEquals(listOf(expected), engine.apply(result.plan))
        assertEquals(before, engine.restingOrders(market))
    }

    @Test
    fun `수량 부족으로 폐기할 후보가 많아도 종료 이벤트만 결과 한도에 들어간다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker-0", Side.SELL, 900, 1))
        engine.process(submit("maker-1", Side.SELL, 900, 1))
        val before = engine.restingOrders(market)
        val command = fok("taker", Side.BUY)

        val result = assertIs<BoundedSubmitPreparation.Prepared>(engine.prepareSubmitBounded(command, 1))
        assertEquals(listOf(LimitFokTerminated(market, 3L, command.orderId, Quantity.ZERO, Quantity(3))), engine.apply(result.plan))
        assertEquals(before, engine.restingOrders(market))
    }

    @Test
    fun `FOK의 부분 체결 기록과 IOC로 바뀐 종료 기록은 복원할 수 없다`() {
        val engine = MatchingEngine()
        engine.process(submit("maker", Side.SELL, 900, 1))
        val command = fok("taker", Side.BUY)
        val events = engine.process(command)
        val end = assertIs<LimitFokTerminated>(events.single())
        MatchingResultValidator.validateCompleteEvents(command, 1, 2L, 2L, events)

        val trade = assertIs<TradeExecuted>(engine.process(command.copy(orderId = OrderId("other"), timeInForce = TimeInForce.IOC)).first())
        val partialTrade = trade.copy(engineSequence = 2L, takerOrderId = command.orderId)
        val partialEnd = end.copy(engineSequence = 3L, filledQuantity = Quantity(1), cancelledQuantity = Quantity(2))
        assertFailsWith<MatchingResultException> {
            MatchingResultValidator.validateCompleteEvents(command, 2, 2L, 3L, listOf(partialTrade, partialEnd))
        }
        val wrongCondition = LimitIocTerminated(market, 2L, command.orderId, Quantity.ZERO, Quantity(3))
        assertFailsWith<MatchingResultException> {
            MatchingResultValidator.validateCompleteEvents(command, 1, 2L, 2L, listOf(wrongCondition))
        }
    }

    private fun assertFullFill(
        side: Side,
        bestPrice: Long,
        outsidePrice: Long,
    ) {
        val engine = MatchingEngine()
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        engine.process(submit("earlier-at-limit", makerSide, 1_000, 1))
        engine.process(submit("best", makerSide, bestPrice, 1))
        engine.process(submit("later-at-limit", makerSide, 1_000, 3))
        engine.process(submit("outside", makerSide, outsidePrice, 1))
        val command = fok("taker", side)
        val before = engine.restingOrders(market)

        val plan = engine.prepareSubmit(command)
        assertEquals(before, engine.restingOrders(market))
        val events = engine.apply(plan)

        val trades = events.filterIsInstance<TradeExecuted>()
        assertEquals(listOf(OrderId("best"), OrderId("earlier-at-limit"), OrderId("later-at-limit")), trades.map { it.makerOrderId })
        assertEquals(listOf(Price(bestPrice), Price(1_000), Price(1_000)), trades.map { it.price })
        assertEquals(listOf(Quantity(1), Quantity(1), Quantity(1)), trades.map { it.quantity })
        assertEquals(LimitFokTerminated(market, 8L, command.orderId, Quantity(3), Quantity.ZERO), events.last())
        assertEquals(listOf(OrderId("later-at-limit"), OrderId("outside")), engine.restingOrders(market).map { it.orderId })
        assertEquals(listOf(Quantity(2), Quantity(1)), engine.restingOrders(market).map { it.remainingQuantity })
    }

    private fun assertUnfilled(
        side: Side,
        eligiblePrice: Long,
        outsidePrice: Long,
    ) {
        val engine = MatchingEngine()
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        engine.process(submit("earlier", makerSide, eligiblePrice, 1))
        engine.process(submit("later", makerSide, eligiblePrice, 1))
        engine.process(submit("outside", makerSide, outsidePrice, 1))
        val before = engine.restingOrders(market)
        val command = fok("taker", side)

        val result = engine.process(command)

        assertEquals(listOf(LimitFokTerminated(market, 4L, command.orderId, Quantity.ZERO, Quantity(3))), result)
        assertEquals(before, engine.restingOrders(market))
        assertEquals(4L, engine.lastEngineSequence(market))
        val nextTrade = assertIs<TradeExecuted>(engine.process(submit("next", side, 1_000, 1)).single())
        assertEquals(OrderId("earlier"), nextTrade.makerOrderId)
    }

    private fun fok(
        id: String,
        side: Side,
    ): SubmitOrderCommand = submit(id, side, 1_000, 3).copy(timeInForce = TimeInForce.FOK)

    private fun submit(
        id: String,
        side: Side,
        price: Long,
        quantity: Long,
    ) = SubmitOrderCommand(market, OrderId(id), UserId(id), side, OrderType.LIMIT, TimeInForce.GTC, Price(price), Quantity(quantity))
}
