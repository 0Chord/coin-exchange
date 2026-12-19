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
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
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
import kotlin.test.assertNull

class KrwOrderMatchingTest {
    private val marketId = MarketId("BTC-KRW")
    private val rules =
        OrderRules.initial(
            AssetId("KRW"),
            8,
            listOf(PriceTickBand(10_000_000_000, 100_000_000), PriceTickBand(500_000_000_000, 500_000_000)),
            500_000_000_000,
            100_000_000_000_000_000,
        )
    private val btc = MarketDefinition(marketId, AssetId("BTC"), AssetId("KRW"), 8, 100_000_000, 1, 500, rules)
    private val price = Price(10_000_000_000_000_000)
    private val buy =
        SubmitOrderCommand(
            marketId,
            OrderId("bid"),
            UserId("buyer"),
            Side.BUY,
            OrderType.LIMIT,
            TimeInForce.GTC,
            price,
            Quantity(5_000),
            marketDefinition = btc,
        )
    private val sell =
        SubmitOrderCommand(
            marketId,
            OrderId("sell"),
            UserId("seller"),
            Side.SELL,
            OrderType.MARKET,
            TimeInForce.IOC,
            null,
            Quantity(5_000),
            marketDefinition = btc,
            takerFeePartsPerMillion = 333,
        )

    @Test
    fun `시장가 매도는 최우선 매수가 기준 원수량 한도를 넘으면 한 건도 체결하지 않는다`() {
        for (quantity in listOf(4_999L, 1_000_000_001L, Long.MAX_VALUE)) {
            val engine = MatchingEngine()
            engine.process(buy)
            val before = engine.restingOrders(marketId)
            val order = sell.copy(quantity = Quantity(quantity))
            val plan = engine.prepareSubmit(order)
            val ended = assertIs<MarketOrderTerminated>(plan.events.single())
            assertEquals(MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE, ended.reason)
            assertEquals(price, ended.referencePrice)
            assertEquals(order.quantity, ended.remainingQuantity)
            assertEquals(Quantity.ZERO, ended.executedQuantity)
            assertEquals(Amount.ZERO, ended.executedQuoteAmount)
            assertEquals(Amount.ZERO, ended.actualFee)
            engine.apply(plan)
            assertEquals(before, engine.restingOrders(marketId))
            assertFailsWith<MatchingResultException> {
                validate(
                    order,
                    listOf(ended.copy(reason = MarketOrderTerminationReason.NO_LIQUIDITY)),
                )
            }
            assertFailsWith<MatchingResultException> { validate(order, listOf(ended.copy(referencePrice = null))) }
            assertFailsWith<MatchingResultException> { validate(order, listOf(ended.copy(actualFee = Amount(1)))) }
            assertFailsWith<MatchingResultException> { validate(order, listOf(ended.copy(remainingQuantity = Quantity(1)))) }
            assertFailsWith<MatchingResultException> { validate(sell, listOf(ended.copy(remainingQuantity = sell.quantity))) }
        }
    }

    @Test
    fun `매수 호가가 없으면 평가하지 않고 두 금액 경계에서는 기존 유동성만큼 체결한다`() {
        val empty = MatchingEngine().process(sell.copy(quantity = Quantity(1))).single()
        assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, assertIs<MarketOrderTerminated>(empty).reason)
        assertNull(empty.referencePrice)
        for (quantity in listOf(5_000L, 1_000_000_000L)) {
            val engine = MatchingEngine()
            engine.process(buy)
            val events = engine.process(sell.copy(quantity = Quantity(quantity)))
            assertEquals(Quantity(5_000), assertIs<TradeExecuted>(events.first()).quantity)
            val reason = if (quantity == 5_000L) MarketOrderTerminationReason.QUANTITY_FILLED else MarketOrderTerminationReason.NO_LIQUIDITY
            val ended = assertIs<MarketOrderTerminated>(events.last())
            assertEquals(reason, ended.reason)
            val tooLarge = sell.copy(quantity = Quantity(1_000_000_001))
            val wrong = ended.copy(remainingQuantity = Quantity(1_000_000_001 - 5_000), reason = MarketOrderTerminationReason.NO_LIQUIDITY)
            assertFailsWith<MatchingResultException> { validate(tooLarge, listOf(events.first(), wrong)) }
            val disguised = wrong.copy(reason = MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE)
            assertFailsWith<MatchingResultException> { validate(tooLarge, listOf(events.first(), disguised)) }
        }
    }

    @Test
    fun `시장가 매수는 수수료 포함 예산으로 검사하고 매도 전용 종료 사유를 받지 않는다`() {
        val engine = MatchingEngine()
        val marketBuy = sell.copy(side = Side.BUY, quantity = null, quoteBudget = Amount(500_000_000_000))
        assertFailsWith<IllegalArgumentException> { engine.process(marketBuy.copy(quoteBudget = Amount(499_999_999_999))) }
        engine.process(buy.copy(side = Side.SELL))
        val events = engine.process(marketBuy)
        val end = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Quantity(4_998), end.executedQuantity)
        assertEquals(Amount(499_800_000_000), end.executedQuoteAmount)
        assertEquals(500_000_000_000, end.executedQuoteAmount.value + end.actualFee.value + requireNotNull(end.unusedQuoteBudget).value)
        val wrong = end.copy(reason = MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE)
        assertFailsWith<MatchingResultException> { validate(marketBuy, listOf(events.first(), wrong)) }
    }

    @Test
    fun `마켓 정책이 있는 지정가 명령은 비정상 호가와 미달 수량을 거절한다`() {
        val engine = MatchingEngine()
        val invalid = listOf(buy.copy(price = Price(price.value + 1)), buy.copy(quantity = Quantity(4_999)))
        for (order in invalid) {
            assertFailsWith<IllegalArgumentException> { engine.prepareSubmit(order) }
        }
        assertEquals(0L, engine.lastEngineSequence(marketId))
    }

    private fun validate(
        order: SubmitOrderCommand,
        events: List<MatchingEvent>,
    ) {
        MatchingResultValidator.validateCompleteEvents(
            order,
            events.size,
            events.first().engineSequence,
            events.last().engineSequence,
            events,
        )
    }
}
