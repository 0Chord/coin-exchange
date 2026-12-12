package com.exchange.core.matching.engine

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedMarketBuyOrder
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultException
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.market.calculateMarketOrderFee
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarketOrderMatchingTest {
    private val marketId = MarketId("BTC-USDT")
    private val market = MarketDefinition(marketId, AssetId("BTC"), AssetId("USDT"), 0, marketOrderProtectionBps = 1_000)

    @Test
    fun `시장가 가격 보호 비교는 Long 범위 안팎에서 정확한 경계와 같다`() {
        val maximum = Long.MAX_VALUE
        val prices = listOf(1L, 89L, 90L, 100L, 110L, 111L, maximum / 10_000, maximum / 10_000 + 1, maximum - 1, maximum)
        for (side in Side.entries) {
            for (basisPoints in listOf(0, 1, 1_000, 9_999)) {
                val command =
                    (if (side == Side.BUY) marketOrder(side, budget = 300) else marketOrder(side, quantity = 1))
                        .copy(marketDefinition = market.copy(marketOrderProtectionBps = basisPoints))
                val factor = if (side == Side.BUY) 10_000L + basisPoints else 10_000L - basisPoints
                for (reference in prices) {
                    val boundary = BigInteger.valueOf(reference).multiply(BigInteger.valueOf(factor))
                    for (maker in prices) {
                        val compare = BigInteger.valueOf(maker).multiply(BigInteger.valueOf(10_000L)).compareTo(boundary)
                        val expected = if (side == Side.BUY) compare <= 0 else compare >= 0
                        assertEquals(expected, ValidatedMarketOrder.from(command).isPriceProtected(Price(reference), Price(maker)))
                    }
                }
            }
        }
    }

    @Test
    fun `시장가 매도는 즉시 체결한 뒤 잔량을 종료하고 지정가는 대기한다`() {
        val marketEngine = engineWithBids(100L to 1L, 99L to 1L)
        val limitEngine = engineWithBids(100L to 1L, 99L to 1L)

        val events = marketEngine.process(marketOrder(Side.SELL, quantity = 3))
        val limitEvents = limitEngine.process(limit("seller", Side.SELL, 90, 3))

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(listOf(100L, 99L), events.filterIsInstance<TradeExecuted>().map { it.price.value })
        assertEquals(Quantity(2), ended.executedQuantity)
        assertEquals(Amount(199), ended.executedQuoteAmount)
        assertEquals(Quantity(1), ended.remainingQuantity)
        assertNull(ended.unusedQuoteBudget)
        assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, ended.reason)
        assertTrue(marketEngine.restingOrders(marketId).isEmpty())
        assertIs<OrderEnteredBook>(limitEvents.last())
        assertEquals(Quantity(1), limitEngine.restingOrders(marketId).single().remainingQuantity)
        validate(events, marketOrder(Side.SELL, quantity = 3))
    }

    @Test
    fun `수수료 포함 예산과 여러 체결의 소수 나머지를 보존한다`() {
        val engine = engineWithAsks(50L to 1L, 50L to 1L)
        val command = marketOrder(Side.BUY, budget = 101, feeRate = 10_000)

        val events = engine.process(command)

        val trades = events.filterIsInstance<TradeExecuted>()
        assertEquals(listOf(OrderId("maker-0"), OrderId("maker-1")), trades.map { it.makerOrderId })
        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Quantity(2), ended.executedQuantity)
        assertEquals(Amount(100), ended.executedQuoteAmount)
        assertEquals(Amount(1), ended.actualFee)
        assertEquals(Amount.ZERO, ended.unusedQuoteBudget)
        assertNull(ended.remainingQuantity)
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, ended.reason)
        assertTrue(engine.restingOrders(marketId).isEmpty())
        validate(events, command)
    }

    @Test
    fun `시장가 매도 수수료는 각 체결에서 버림하지 않고 가격이 다른 체결 대금을 합산해 계산한다`() {
        val engine = engineWithBids(101L to 1L, 99L to 1L, 98L to 1L)
        val command = marketOrder(Side.SELL, quantity = 3, feeRate = 10_000)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Amount(298), ended.executedQuoteAmount)
        assertEquals(Amount(2), ended.actualFee)
        assertEquals(Quantity.ZERO, ended.remainingQuantity)
        assertEquals(MarketOrderTerminationReason.QUANTITY_FILLED, ended.reason)
        validate(events, command)
    }

    @Test
    fun `수수료까지 예산을 모두 쓰면 다음 호가가 보호 범위 밖이어도 예산 소진으로 종료한다`() {
        val engine = engineWithAsks(100L to 1L, 111L to 1L)
        val command = marketOrder(Side.BUY, budget = 101, feeRate = 10_000)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, ended.reason)
        assertEquals(Amount.ZERO, ended.unusedQuoteBudget)
        assertEquals(Amount(1), ended.actualFee)
        assertEquals(OrderId("maker-1"), engine.restingOrders(marketId).single().orderId)
        validate(events, command)
    }

    @Test
    fun `최대 대금을 체결해도 예산이 남으면 다음 호가와 maker 잔량으로 종료 이유를 구분한다`() {
        val command = marketOrder(Side.BUY, budget = 5, feeRate = 1_000_000)
        val cases =
            listOf(
                engineWithAsks(1L to 2L) to MarketOrderTerminationReason.NO_LIQUIDITY,
                engineWithAsks(1L to 2L, 2L to 1L) to MarketOrderTerminationReason.PRICE_PROTECTION,
                engineWithAsks(1L to 2L, 1L to 1L) to MarketOrderTerminationReason.BUDGET_EXHAUSTED,
                engineWithAsks(1L to 3L) to MarketOrderTerminationReason.BUDGET_EXHAUSTED,
            )
        for ((engine, expectedReason) in cases) {
            val before = engine.restingOrders(marketId)
            val events = engine.process(command)

            val ended = assertIs<MarketOrderTerminated>(events.last())
            assertEquals(expectedReason, ended.reason)
            assertEquals(Quantity(2), ended.executedQuantity)
            assertEquals(Amount(2), ended.executedQuoteAmount)
            assertEquals(Amount(2), ended.actualFee)
            assertEquals(Amount(1), ended.unusedQuoteBudget)
            val remaining = engine.restingOrders(marketId).sumOf { it.remainingQuantity.value }
            assertEquals(before.sumOf { it.remainingQuantity.value } - 2, remaining)
            validate(events, command)
        }
    }

    @Test
    fun `대금만 예산에 맞아도 수수료를 낼 수 없으면 maker를 보존한다`() {
        val engine = engineWithAsks(100L to 1L)
        val before = engine.restingOrders(marketId)
        val command = marketOrder(Side.BUY, budget = 100, feeRate = 10_000)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.single())
        assertEquals(Quantity.ZERO, ended.executedQuantity)
        assertEquals(Amount.ZERO, ended.actualFee)
        assertEquals(Amount(100), ended.unusedQuoteBudget)
        assertEquals(Price(100), ended.referencePrice)
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, ended.reason)
        assertEquals(before, engine.restingOrders(marketId))
        validate(events, command)
    }

    @Test
    fun `시장가 매수는 고정된 시작 호가의 포함 경계까지만 체결한다`() {
        val engine = engineWithAsks(100L to 1L, 110L to 1L, 111L to 1L)
        val command = marketOrder(Side.BUY, budget = 500)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(listOf(100L, 110L), events.filterIsInstance<TradeExecuted>().map { it.price.value })
        assertEquals(Price(100), ended.referencePrice)
        assertEquals(Amount(290), ended.unusedQuoteBudget)
        assertEquals(MarketOrderTerminationReason.PRICE_PROTECTION, ended.reason)
        assertEquals(OrderId("maker-2"), engine.restingOrders(marketId).single().orderId)
        validate(events, command)
    }

    @Test
    fun `시장가 매도는 하단 보호 경계를 포함하고 전량 수량 달성을 구분한다`() {
        val protectedEngine = engineWithBids(100L to 1L, 90L to 1L, 89L to 1L)
        val completeEngine = engineWithBids(100L to 1L, 99L to 2L)
        val command = marketOrder(Side.SELL, quantity = 3)

        val protectedEvents = protectedEngine.process(command)
        val completeEvents = completeEngine.process(command)

        val protected = assertIs<MarketOrderTerminated>(protectedEvents.last())
        assertEquals(Amount(190), protected.executedQuoteAmount)
        assertEquals(Quantity(1), protected.remainingQuantity)
        assertEquals(MarketOrderTerminationReason.PRICE_PROTECTION, protected.reason)
        val complete = assertIs<MarketOrderTerminated>(completeEvents.last())
        assertEquals(Amount(298), complete.executedQuoteAmount)
        assertEquals(Quantity.ZERO, complete.remainingQuantity)
        assertEquals(MarketOrderTerminationReason.QUANTITY_FILLED, complete.reason)
        validate(protectedEvents, command)
        validate(completeEvents, command)
    }

    @Test
    fun `빈 주문장도 기준 가격 없이 종료 사건 하나를 보존한다`() {
        val engine = MatchingEngine()
        val command = marketOrder(Side.BUY, budget = 300)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.single())
        assertNull(ended.referencePrice)
        assertEquals(Amount(300), ended.unusedQuoteBudget)
        assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, ended.reason)
        assertTrue(engine.restingOrders(marketId).isEmpty())
        validate(events, command)
    }

    @Test
    fun `종료 사건까지 결과 한도에 들어가지 않으면 체결 후보 전체를 버린다`() {
        val engine = engineWithAsks(100L to 1L, 110L to 1L)
        val before = engine.restingOrders(marketId)
        val sequence = engine.lastEngineSequence(marketId)
        val command = marketOrder(Side.BUY, budget = 300)

        assertIs<BoundedSubmitPreparation.TooLarge>(engine.prepareSubmitBounded(command, 2))
        assertEquals(before, engine.restingOrders(marketId))
        assertEquals(sequence, engine.lastEngineSequence(marketId))

        val prepared = assertIs<BoundedSubmitPreparation.Prepared>(engine.prepareSubmitBounded(command, 3))
        val events = engine.apply(prepared.plan)
        assertEquals(3, events.size)
        assertTrue(engine.restingOrders(marketId).isEmpty())
        assertFailsWith<IllegalArgumentException> { engine.process(command) }
    }

    @Test
    fun `예산이 maker 일부만 살 수 있으면 수량 step으로 선택한다`() {
        val engine = engineWithAsks(100L to 10L)
        val command = marketOrder(Side.BUY, budget = 302, feeRate = 10_000)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Quantity(2), ended.executedQuantity)
        assertEquals(Amount(200), ended.executedQuoteAmount)
        assertEquals(Amount(2), ended.actualFee)
        assertEquals(Amount(100), ended.unusedQuoteBudget)
        assertEquals(Quantity(8), engine.restingOrders(marketId).single().remainingQuantity)
        validate(events, command)
    }

    @Test
    fun `역사 결과의 잘못된 예산 합계와 전량 체결 표시를 거절한다`() {
        val engine = engineWithAsks(100L to 1L)
        val command = marketOrder(Side.BUY, budget = 300)
        val events = engine.process(command)
        val ended = assertIs<MarketOrderTerminated>(events.last())

        assertFailsWith<MatchingResultException> {
            validate(events.dropLast(1) + ended.copy(unusedQuoteBudget = Amount(201)), command)
        }
        assertFailsWith<MatchingResultException> {
            validate(events.dropLast(1) + ended.copy(reason = MarketOrderTerminationReason.QUANTITY_FILLED), command)
        }
        assertFailsWith<MatchingResultException> { validate(events.dropLast(1), command) }
    }

    @Test
    fun `시장가의 가격 위장과 잘못된 입력 조합은 효과 전에 거절한다`() {
        val engine = engineWithAsks(100L to 1L)
        val before = engine.restingOrders(marketId)
        val command = marketOrder(Side.BUY, budget = 300)

        for (invalid in listOf(
            command.copy(price = Price(100)),
            command.copy(quantity = Quantity(1)),
            command.copy(timeInForce = TimeInForce.GTC),
            command.copy(marketDefinition = market.copy(marketOrderProtectionBps = null)),
        )) {
            assertFailsWith<IllegalArgumentException> { engine.process(invalid) }
            assertEquals(before, engine.restingOrders(marketId))
        }
        engine.process(command)
    }

    @Test
    fun `큰 maker 수량의 중간 대금이 넘쳐도 예산으로 살 수 있는 최대 수량을 찾는다`() {
        val engine = engineWithAsks(Long.MAX_VALUE to Long.MAX_VALUE)
        val command = marketOrder(Side.BUY, budget = Long.MAX_VALUE)

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.last())
        assertEquals(Quantity(1), ended.executedQuantity)
        assertEquals(Amount(Long.MAX_VALUE), ended.executedQuoteAmount)
        assertEquals(Amount.ZERO, ended.unusedQuoteBudget)
        assertEquals(Quantity(Long.MAX_VALUE - 1), engine.restingOrders(marketId).single().remainingQuantity)
        validate(events, command)
    }

    @Test
    fun `가격 tick 사이의 보호 경계를 바깥으로 반올림하지 않는다`() {
        val tickMarket = market.copy(priceTick = 3)
        val buyEngine = engineWithAsks(99L to 1L, 108L to 1L, 111L to 1L)
        val sellEngine = engineWithBids(99L to 1L, 90L to 1L, 87L to 1L)
        val buy = marketOrder(Side.BUY, budget = 500).copy(marketDefinition = tickMarket)
        val sell = marketOrder(Side.SELL, quantity = 3).copy(marketDefinition = tickMarket)

        val buyEvents = buyEngine.process(buy)
        val sellEvents = sellEngine.process(sell)

        assertEquals(listOf(99L, 108L), buyEvents.filterIsInstance<TradeExecuted>().map { it.price.value })
        assertEquals(listOf(99L, 90L), sellEvents.filterIsInstance<TradeExecuted>().map { it.price.value })
        assertEquals(MarketOrderTerminationReason.PRICE_PROTECTION, assertIs<MarketOrderTerminated>(buyEvents.last()).reason)
        assertEquals(MarketOrderTerminationReason.PRICE_PROTECTION, assertIs<MarketOrderTerminated>(sellEvents.last()).reason)
        validate(buyEvents, buy)
        validate(sellEvents, sell)
    }

    @Test
    fun `시장에서 살 수 있는 최대 수량은 scale과 step과 누적 수수료에 관계없이 완전 탐색과 같다`() {
        val markets =
            listOf(
                market,
                market.copy(baseAssetScale = 2, priceTick = 4, quantityStep = 25),
                market.copy(baseAssetScale = 8, priceTick = 100, quantityStep = 1_000_000),
                market.copy(baseAssetScale = 18, priceTick = 1_000_000_000_000_000_000, quantityStep = 1),
            )
        for (definition in markets) {
            for (priceMultiplier in listOf(1L, 3L, 7L)) {
                val price = Price(definition.priceTick * priceMultiplier)
                for (makerSteps in listOf(1L, 2L, 7L, 25L)) {
                    val makerQuantity = Quantity(makerSteps * definition.quantityStep)
                    for (feeRate in listOf(0L, 1L, 9_999L, 10_000L, 500_000L, 1_000_000L)) {
                        for (previousQuote in listOf(0L, 1L, 99L)) {
                            val previousFee = calculateMarketOrderFee(Amount(previousQuote), feeRate).value
                            for (extraBudget in listOf(0L, 1L, 25L, 101L)) {
                                val budget = previousQuote + previousFee + extraBudget
                                if (budget == 0L) continue
                                val command = marketOrder(Side.BUY, budget = budget, feeRate = feeRate).copy(marketDefinition = definition)
                                var expectedSteps = 0L
                                for (steps in 1..makerSteps) {
                                    val quantity = Quantity(steps * definition.quantityStep)
                                    val totalQuote = previousQuote + definition.quoteAmount(price, quantity).value
                                    val totalFee = calculateMarketOrderFee(Amount(totalQuote), feeRate).value
                                    if (totalQuote + totalFee <= budget) expectedSteps = steps
                                }

                                assertEquals(
                                    Quantity(expectedSteps * definition.quantityStep),
                                    assertIs<ValidatedMarketBuyOrder>(
                                        ValidatedMarketOrder.from(command),
                                    ).affordableQuantity(price, makerQuantity, previousQuote),
                                    "scale=${definition.baseAssetScale}, step=${definition.quantityStep}, price=$price, " +
                                        "makerSteps=$makerSteps, fee=$feeRate, previous=$previousQuote, budget=$budget",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `최소 step의 대금부터 Long 범위를 넘으면 매수하지 않고 예산을 반환한다`() {
        val engine = engineWithAsks(Long.MAX_VALUE to 2L)
        val command = marketOrder(Side.BUY, budget = Long.MAX_VALUE).copy(marketDefinition = market.copy(quantityStep = 2))

        val events = engine.process(command)

        val ended = assertIs<MarketOrderTerminated>(events.single())
        assertEquals(Quantity.ZERO, ended.executedQuantity)
        assertEquals(Amount(Long.MAX_VALUE), ended.unusedQuoteBudget)
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, ended.reason)
        assertEquals(Quantity(2), engine.restingOrders(marketId).single().remainingQuantity)
        validate(events, command)
    }

    @Test
    fun `역산한 최대 대금은 Long 최대 예산에서도 수수료를 더하면 예산 이내이고 한 단위만 늘려도 초과한다`() {
        val denominator = BigInteger.valueOf(1_000_000L)
        val budgets = listOf(1L, 2L, 5L, 99L, 100L, 101L, 999_999L, 1_000_000L, 1_000_001L, Long.MAX_VALUE - 1, Long.MAX_VALUE)
        for (rate in listOf(0L, 1L, 9_999L, 10_000L, 333_333L, 500_000L, 999_999L, 1_000_000L)) {
            fun totalSpend(quote: BigInteger): BigInteger = quote + quote * BigInteger.valueOf(rate) / denominator
            for (budget in budgets) {
                val command = marketOrder(Side.BUY, budget = budget, feeRate = rate)
                val buy = assertIs<ValidatedMarketBuyOrder>(ValidatedMarketOrder.from(command))
                val maximum = BigInteger.valueOf(buy.maximumQuote)
                val message = "budget=$budget, feeRate=$rate, maximum=$maximum"

                assertTrue(totalSpend(maximum) <= BigInteger.valueOf(budget), message)
                assertTrue(totalSpend(maximum + BigInteger.ONE) > BigInteger.valueOf(budget), message)
            }
        }
    }

    @Test
    fun `Long 최대 예산과 누적 대금에서도 수수료 포함 상한을 넘지 않는다`() {
        val maximum = Long.MAX_VALUE
        val fullFeeCommand = marketOrder(Side.BUY, budget = maximum, feeRate = 1_000_000)
        for ((previousQuote, expectedQuantity) in listOf(0L to maximum / 2, maximum / 2 to 0L, maximum / 2 - 1 to 1L)) {
            assertEquals(
                Quantity(expectedQuantity),
                assertIs<ValidatedMarketBuyOrder>(
                    ValidatedMarketOrder.from(fullFeeCommand),
                ).affordableQuantity(Price(1), Quantity(maximum), previousQuote),
            )
        }
        val zeroFeeCommand = marketOrder(Side.BUY, budget = maximum)
        assertEquals(
            Quantity(1),
            assertIs<ValidatedMarketBuyOrder>(ValidatedMarketOrder.from(zeroFeeCommand)).affordableQuantity(
                Price(1),
                Quantity(maximum),
                maximum - 1,
            ),
        )

        val scaledCommand =
            zeroFeeCommand.copy(
                marketDefinition = market.copy(baseAssetScale = 18, priceTick = 1_000_000_000_000_000_000, quantityStep = 1),
            )
        assertEquals(
            Quantity(maximum),
            assertIs<ValidatedMarketBuyOrder>(
                ValidatedMarketOrder.from(scaledCommand),
            ).affordableQuantity(Price(1_000_000_000_000_000_000), Quantity(maximum), 0),
        )
    }

    private fun engineWithAsks(vararg orders: Pair<Long, Long>): MatchingEngine = engineWithMakers(Side.SELL, orders)

    private fun engineWithBids(vararg orders: Pair<Long, Long>): MatchingEngine = engineWithMakers(Side.BUY, orders)

    private fun engineWithMakers(
        side: Side,
        orders: Array<out Pair<Long, Long>>,
    ): MatchingEngine {
        val engine = MatchingEngine()
        orders.forEachIndexed { index, (price, quantity) ->
            engine.process(limit("maker-$index", side, price, quantity))
        }
        return engine
    }

    private fun marketOrder(
        side: Side,
        quantity: Long? = null,
        budget: Long? = null,
        feeRate: Long = 0,
    ): SubmitOrderCommand =
        SubmitOrderCommand(
            marketId = marketId,
            orderId = OrderId("taker"),
            userId = UserId("taker-user"),
            side = side,
            orderType = OrderType.MARKET,
            timeInForce = TimeInForce.IOC,
            price = null,
            quantity = quantity?.let(::Quantity),
            quoteBudget = budget?.let(::Amount),
            marketDefinition = market,
            takerFeePartsPerMillion = feeRate,
        )

    private fun limit(
        id: String,
        side: Side,
        price: Long,
        quantity: Long,
    ): SubmitOrderCommand =
        SubmitOrderCommand(
            marketId,
            OrderId(id),
            UserId("user-$id"),
            side,
            OrderType.LIMIT,
            TimeInForce.GTC,
            Price(price),
            Quantity(quantity),
        )

    private fun validate(
        events: List<MatchingEvent>,
        command: SubmitOrderCommand,
    ) {
        MatchingResultValidator.validateCompleteEvents(
            command,
            events.size,
            events.first().engineSequence,
            events.last().engineSequence,
            events,
        )
    }
}
