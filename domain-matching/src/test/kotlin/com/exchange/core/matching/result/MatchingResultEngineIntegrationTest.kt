package com.exchange.core.matching.result

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class MatchingResultEngineIntegrationTest : MatchingResultTestFixture() {
    @Test
    fun `시장가 매도 합계가 같아도 가격 우선순위나 잔량과 종료 사유가 틀리면 등록하지 않는다`() {
        val engine = MatchingEngine()
        val state = MatchingResultState()
        val firstBid = submit("B1", "U-B1", Side.BUY, 100, 1)
        val secondBid = submit("B2", "U-B2", Side.BUY, 95, 1)
        state.register("C1", firstBid, 1, 1, 1, engine.process(firstBid))
        state.register("C2", secondBid, 1, 2, 2, engine.process(secondBid))
        val sell =
            submit("S1", "U-S1", Side.SELL, 100, 3).copy(
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                marketDefinition = MarketDefinition(market, AssetId("BTC"), AssetId("USDT"), 0, marketOrderProtectionBps = 1_000),
                takerFeePartsPerMillion = 0,
            )
        val events = engine.process(sell)
        val first = assertIs<TradeExecuted>(events[0])
        val second = assertIs<TradeExecuted>(events[1])
        val end = assertIs<MarketOrderTerminated>(events.last())

        val reversed = listOf(second.copy(engineSequence = 3), first.copy(engineSequence = 4), end.copy(referencePrice = second.price))
        assertRejectedWithoutChanges(state) { state.register("C3", sell, 3, 3, 5, reversed) }
        for (invalid in listOf(
            end.copy(referencePrice = second.price),
            end.copy(remainingQuantity = Quantity(2)),
            end.copy(reason = MarketOrderTerminationReason.QUANTITY_FILLED),
        )) {
            assertRejectedWithoutChanges(state) { state.register("C3", sell, 3, 3, 5, listOf(first, second, invalid)) }
        }
        assertEquals(events, state.register("C3", sell, 3, 3, 5, events).events)
    }

    @Test
    fun `GTC로 변환하지 않은 GTD는 후보 생성 전에 거절하고 주문장과 주문 ID와 순번을 보존한다`() {
        val engine = MatchingEngine()
        engine.process(submit("S1", "U-S1", Side.SELL, 90, 1))
        val before = engine.restingOrders(market)
        val gtd = buy().copy(timeInForce = TimeInForce.GTD)

        assertFailsWith<IllegalArgumentException> { engine.prepareSubmit(gtd) }
        assertFailsWith<IllegalArgumentException> { engine.prepareSubmitBounded(gtd, 1) }
        assertFailsWith<IllegalArgumentException> { engine.process(gtd) }
        assertEquals(before, engine.restingOrders(market))
        assertEquals(1L, engine.lastEngineSequence(market))

        val events = engine.process(gtd.copy(timeInForce = TimeInForce.GTC))
        assertEquals(firstTrade().copy(engineSequence = 2), events.first())
        assertEquals(entered(3, "B1", "U-B1", Side.BUY, 100, 2), events.last())
    }

    @Test
    fun `직접 받은 GTD의 IOC 종료 기록은 주문 조건 오류로 거절하고 같은 명령 ID의 정상 기록을 허용한다`() {
        val state = MatchingResultState()
        val gtd = buy().copy(timeInForce = TimeInForce.GTD)
        val events = listOf(LimitIocTerminated(market, 1, gtd.orderId, Quantity.ZERO, Quantity(3)))

        val error = assertFailsWith<MatchingResultException> { state.register("C1", gtd, 1, 1, 1, events) }

        assertEquals(MatchingResultException.Reason.INVALID_RESULT, error.reason)
        assertContains(error.message.orEmpty(), "GTD")
        val ioc = gtd.copy(timeInForce = TimeInForce.IOC)
        assertEquals(events, state.register("C1", ioc, 1, 1, 1, events).events)
    }

    @Test
    fun `잘못된 지정가는 엔진과 결과 등록에서 각각 거절되고 같은 주문 ID와 순번을 다시 쓸 수 있다`() {
        val engine = MatchingEngine()
        val state = MatchingResultState()
        val order = buy()
        val events = listOf(entered(1, "B1", "U-B1", Side.BUY, 100, 3))
        val invalidOrders =
            listOf(
                order.copy(price = null),
                order.copy(quantity = null),
                order.copy(quoteBudget = Amount(300)),
                order.copy(price = null, quantity = null, quoteBudget = Amount(300)),
            )

        for (invalid in invalidOrders) {
            val error = assertFailsWith<IllegalArgumentException> { engine.process(invalid) }
            assertEquals(IllegalArgumentException::class, error::class)
            assertEquals(emptyList(), engine.restingOrders(market))
            assertEquals(0L, engine.lastEngineSequence(market))
            assertRejectedWithoutChanges(state) {
                state.register("C1", invalid, 1, 1, 1, events)
            }
        }

        val accepted = engine.process(order)
        assertEquals(events, accepted)
        assertEquals(events, state.register("C1", order, 1, 1, 1, accepted).events)
    }

    @Test
    fun `실제 엔진의 S1 S2 B1 결과를 고정 oracle과 대조해 한 묶음씩 등록한다`() {
        val engine = MatchingEngine()
        val state = MatchingResultState()
        val first = submit("S1", "U-S1", Side.SELL, 90, 1)
        val second = submit("S2", "U-S2", Side.SELL, 95, 1)
        val buy = buy()
        val firstEvents = engine.process(first)
        val secondEvents = engine.process(second)

        assertEquals(listOf(entered(1, "S1", "U-S1", Side.SELL, 90, 1)), firstEvents)
        assertEquals(listOf(entered(2, "S2", "U-S2", Side.SELL, 95, 1)), secondEvents)
        state.register("C1", first, 1, 1, 1, firstEvents)
        state.register("C2", second, 1, 2, 2, secondEvents)

        val events = engine.process(buy)
        val result = state.register("C3", buy, 3, 3, 5, events)

        assertEquals(buyEvents(), events)
        assertEquals(buyEvents(), result.events)
        assertEquals(buy, result.command)
        assertEquals(3, result.expectedEventCount)
        assertEquals(3L, result.firstEngineSequence)
        assertEquals(5L, result.lastEngineSequence)
        assertSame(result, state.find(market, "C3"))
        assertEquals(listOf("C1", "C2", "C3"), state.snapshot().results.map { it.commandId })
        assertEquals(mapOf(market to 5L), state.snapshot().lastEngineSequences)

        val cancellation = CancelOrderCommand(market, OrderId("B1"), UserId("U-B1"))
        val cancelledEvents = engine.process(cancellation)
        val expectedCancellation = OrderCancelled(market, 6, OrderId("B1"), UserId("U-B1"), Quantity(1))
        assertEquals(listOf(expectedCancellation), cancelledEvents)
        state.register("C4", cancellation, 1, 6, 6, cancelledEvents)
        assertEquals(buyEvents(), result.events)
        assertSame(result, state.register("C3", buy, 3, 3, 5, events))
        assertEquals(mapOf(market to 6L), state.snapshot().lastEngineSequences)
    }

    @Test
    fun `실제 엔진의 매도 결과도 높은 maker 가격 두 건과 마지막 잔량을 보존한다`() {
        val engine = MatchingEngine()
        val state = MatchingResultState()
        val first = submit("B1", "U-B1", Side.BUY, 110, 1)
        val second = submit("B2", "U-B2", Side.BUY, 105, 1)
        val sell = submit("S1", "U-S1", Side.SELL, 100, 3)
        val firstEvents = engine.process(first)
        val secondEvents = engine.process(second)
        assertEquals(listOf(entered(1, "B1", "U-B1", Side.BUY, 110, 1)), firstEvents)
        assertEquals(listOf(entered(2, "B2", "U-B2", Side.BUY, 105, 1)), secondEvents)
        state.register("C1", first, 1, 1, 1, firstEvents)
        state.register("C2", second, 1, 2, 2, secondEvents)
        val expected =
            listOf(
                trade(3, "B1", "S1", "U-B1", "U-S1", Side.SELL, 110, 1),
                trade(4, "B2", "S1", "U-B2", "U-S1", Side.SELL, 105, 1),
                entered(5, "S1", "U-S1", Side.SELL, 100, 1),
            )

        val events = engine.process(sell)
        val result = state.register("C3", sell, 3, 3, 5, events)

        assertEquals(expected, events)
        assertEquals(expected, result.events)
        assertEquals(sell, result.command)
        assertEquals(listOf("C1", "C2", "C3"), state.snapshot().results.map { it.commandId })
        assertEquals(mapOf(market to 5L), state.snapshot().lastEngineSequences)
    }
}
