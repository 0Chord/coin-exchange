package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FundsResultMarketOrderValidationTest {
    @Test
    fun `시장가 단일 체결은 V2에서 수수료와 미사용 예약을 양 방향 모두 한 번 적용한다`() {
        for (side in Side.entries) {
            for (unused in listOf(0L, 1L)) {
                val f = FundsResultTestFixture(makerPpm = 20_000, takerPpm = 10_000, marketProtectionBps = 1_000, inputContractVersion = 2)
                val funds = f.owner()
                val matching = f.matching()
                f.fund(funds, f.buyer, f.quote, 1_000)
                f.fund(funds, f.seller, f.a.baseAssetId, 5)
                val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
                val maker = if (side == Side.BUY) f.seller else f.buyer
                val makerQuantity = if (side == Side.BUY) 2L else 1L
                f.apply(funds, f.match(matching, f.admit(funds, 1, maker, makerSide, quantity = makerQuantity)))
                val input =
                    if (side == Side.BUY) {
                        marketAdmission(f, funds, f.buyer, side, budget = 101 + unused)
                    } else {
                        marketAdmission(f, funds, f.seller, side, quantity = 1 + unused)
                    }
                val result = f.match(matching, input)
                assertEquals(1, result.events.count { it is TradeExecuted })
                val ended = assertIs<MarketOrderTerminated>(result.events.last())
                assertEquals(Amount(1), ended.actualFee)
                assertEquals(if (side == Side.BUY) Amount(unused) else null, ended.unusedQuoteBudget)
                assertEquals(if (side == Side.SELL) Quantity(unused) else null, ended.remainingQuantity)

                val before = funds.fundsRecoveryState()
                val wrongFee = f.changed(result, events = result.events.dropLast(1) + ended.copy(actualFee = Amount(2)))
                val rejected = f.apply(funds, wrongFee)
                assertEquals(FundsResultStatus.INVALID_RESULT, rejected.status)
                assertNull(rejected.ack)
                f.assertSame(before, funds.fundsRecoveryState())

                assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
                if (side == Side.BUY) {
                    f.assertBalance(funds, f.buyer, f.quote, 899)
                    f.assertBalance(funds, f.seller, f.a.baseAssetId, 3, 1)
                    f.assertBalance(funds, f.seller, f.quote, 98)
                } else {
                    f.assertBalance(funds, f.buyer, f.quote, 898)
                    f.assertBalance(funds, f.seller, f.a.baseAssetId, 4)
                    f.assertBalance(funds, f.seller, f.quote, 99)
                }
                f.assertBalance(funds, f.buyer, f.a.baseAssetId, 1)
                val applied = funds.fundsRecoveryState()
                assertEquals(BigInteger.valueOf(3), applied.financial.feeRevenueByAsset[f.quote])
                assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
                f.assertSame(applied, funds.fundsRecoveryState())
                f.assertConserved(funds)
            }
        }
    }

    @Test
    fun `시장가 매수는 수수료 포함 300에서 212를 지출하고 88을 한 번 반환한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 2)
        for ((sequence, price) in listOf(1L to 100L, 2L to 110L)) {
            f.apply(funds, f.match(matching, f.admit(funds, sequence, f.seller, Side.SELL, price)))
        }
        val input = marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300)
        f.assertBalance(funds, f.buyer, f.quote, 700, 300)
        val result = f.match(matching, input)
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        assertEquals(Amount(210), ended.executedQuoteAmount)
        assertEquals(Amount(2), ended.actualFee)
        assertEquals(Amount(88), ended.unusedQuoteBudget)
        assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, ended.reason)

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.buyer, f.quote, 788)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 2)
        f.assertBalance(funds, f.seller, f.quote, 210)
        assertEquals(0, funds.fundsRecoveryState().dispatch.activeOrders)
        val after = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertSame(after, funds.fundsRecoveryState())
        f.assertConserved(funds)
    }

    @Test
    fun `시장가 매도는 2개 대금199를 정산하고 미체결1개를 한 번 반환한다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 3)
        for ((sequence, price) in listOf(1L to 100L, 2L to 99L)) {
            f.apply(funds, f.match(matching, f.admit(funds, sequence, price = price)))
        }
        val input = marketAdmission(f, funds, f.seller, Side.SELL, quantity = 3)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0, 3)
        val result = f.match(matching, input)
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        assertEquals(Amount(199), ended.executedQuoteAmount)
        assertEquals(Quantity(1), ended.remainingQuantity)

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.seller, f.a.baseAssetId, 1)
        f.assertBalance(funds, f.seller, f.quote, 199)
        f.assertBalance(funds, f.buyer, f.quote, 801)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 2)
        val after = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertSame(after, funds.fundsRecoveryState())
        f.assertConserved(funds)
    }

    @Test
    fun `빈 주문장의 시장가 매수는 전액을 반환하고 같은 종료를 다시 정산하지 않는다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300))
        val ended = assertIs<MarketOrderTerminated>(result.events.single())
        assertNull(ended.referencePrice)
        assertEquals(MarketOrderTerminationReason.NO_LIQUIDITY, ended.reason)
        val before = funds.fundsRecoveryState()
        val falseBudgetExhaustion = ended.copy(reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED, referencePrice = Price(100))
        val rejected = f.apply(funds, f.changed(result, events = listOf(falseBudgetExhaustion)))
        assertEquals(FundsResultStatus.INVALID_RESULT, rejected.status)
        assertNull(rejected.ack)
        f.assertSame(before, funds.fundsRecoveryState())

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.buyer, f.quote, 1_000)
        val after = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertSame(after, funds.fundsRecoveryState())
        f.assertConserved(funds)
    }

    @Test
    fun `최소 수량의 수수료가 부족한 매수는 maker 예약을 보존하고 예산을 전액 반환한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 1)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL)))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 100))
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, assertIs<MarketOrderTerminated>(result.events.single()).reason)

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.buyer, f.quote, 1_000)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0, 1)
        assertEquals(Quantity(1), matching.restingOrders(f.a.marketId).single().remainingQuantity)
        f.assertConserved(funds)
    }

    @Test
    fun `maker 일부를 남기는 매수는 다음 step 수수료까지 불가능할 때 정산한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 5)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL, quantity = 5)))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 302))
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        assertEquals(Quantity(2), ended.executedQuantity)
        assertEquals(Amount(2), ended.actualFee)
        assertEquals(Amount(100), ended.unusedQuoteBudget)

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.buyer, f.quote, 798)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 2)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0, 3)
        f.assertConserved(funds)
    }

    @Test
    fun `두 호가에서 마지막 maker 일부만 체결한 매수는 대금을 바꾸면 정산을 거절한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 3)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL, price = 100)))
        f.apply(funds, f.match(matching, f.admit(funds, 2, f.seller, Side.SELL, price = 110, quantity = 2)))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 322))
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, ended.reason)
        assertEquals(Amount(210), ended.executedQuoteAmount)
        assertEquals(Amount(2), ended.actualFee)
        assertEquals(Amount(110), ended.unusedQuoteBudget)
        assertEquals(Quantity(1), result.effects.last().afterQuantity)

        val before = funds.fundsRecoveryState()
        val forged = ended.copy(executedQuoteAmount = Amount(211), unusedQuoteBudget = Amount(109))
        val rejected = f.apply(funds, f.changed(result, events = result.events.dropLast(1) + forged))
        assertEquals(FundsResultStatus.INVALID_RESULT, rejected.status)
        assertNull(rejected.ack)
        f.assertSame(before, funds.fundsRecoveryState())

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertBalance(funds, f.buyer, f.quote, 788)
        f.assertBalance(funds, f.seller, f.quote, 210)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0, 1)
        f.assertConserved(funds)
    }

    @Test
    fun `시장가 매수의 수수료와 예산 합계와 가격 기준을 바꾼 결과는 금전 효과 없이 거절한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 1)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL)))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300))
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        val before = funds.fundsRecoveryState()
        val invalid =
            listOf(
                ended.copy(actualFee = Amount.ZERO, unusedQuoteBudget = Amount(200)),
                ended.copy(unusedQuoteBudget = Amount(200)),
                ended.copy(referencePrice = Price(99)),
                ended.copy(remainingQuantity = Quantity.ZERO),
                ended.copy(reason = MarketOrderTerminationReason.QUANTITY_FILLED),
            )

        for (termination in invalid) {
            val reply = f.apply(funds, f.changed(result, events = result.events.dropLast(1) + termination))
            assertEquals(FundsResultStatus.INVALID_RESULT, reply.status)
            assertNull(reply.ack)
            f.assertSame(before, funds.fundsRecoveryState())
        }
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
        f.assertBalance(funds, f.buyer, f.quote, 899)
    }

    @Test
    fun `아직 살 수 있는 maker 수량을 남기고 예산 부족으로 끝낸 결과는 거절한다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 3)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL, quantity = 3)))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300))
        val trade = assertIs<TradeExecuted>(result.events.first())
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        val forged =
            f.changed(
                result,
                events =
                    listOf(
                        trade.copy(quantity = Quantity(1)),
                        ended.copy(executedQuantity = Quantity(1), executedQuoteAmount = Amount(100), unusedQuoteBudget = Amount(200)),
                    ),
                effects =
                    listOf(
                        result.effects[0],
                        result.effects[1].copy(afterQuantity = Quantity(2), disposition = MatchingOrderDisposition.RESTING),
                    ),
            )
        val before = funds.fundsRecoveryState()

        val reply = f.apply(funds, forged)

        assertEquals(FundsResultStatus.INVALID_RESULT, reply.status)
        assertNull(reply.ack)
        f.assertSame(before, funds.fundsRecoveryState())
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
        f.assertBalance(funds, f.buyer, f.quote, 700)
    }

    @Test
    fun `시장가 매수도 첫 maker의 수량을 남기고 다음 maker로 넘어갈 수 없다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 3)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.seller, Side.SELL, quantity = 2)))
        val second = f.admit(funds, 2, f.seller, Side.SELL, price = 100)
        f.apply(funds, f.match(matching, second))
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 200))
        val trade = assertIs<TradeExecuted>(result.events.first())
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        val forged =
            f.changed(
                result,
                after = result.engineSequenceAfter + 1,
                events =
                    listOf(
                        trade.copy(quantity = Quantity(1)),
                        trade.copy(
                            engineSequence = trade.engineSequence + 1,
                            makerOrderId = second.order.orderId,
                            price = Price(100),
                            quantity = Quantity(1),
                        ),
                        ended.copy(
                            engineSequence = ended.engineSequence + 1,
                            executedQuoteAmount = Amount(200),
                            unusedQuoteBudget = Amount.ZERO,
                        ),
                    ),
                effects =
                    listOf(
                        result.effects[0],
                        result.effects[1].copy(afterQuantity = Quantity(1), disposition = MatchingOrderDisposition.RESTING),
                        MatchingOrderEffect(second, Quantity(1), Quantity.ZERO, MatchingOrderDisposition.TERMINAL),
                    ),
            )
        val before = funds.fundsRecoveryState()

        val reply = f.apply(funds, forged)

        assertEquals(FundsResultStatus.INVALID_RESULT, reply.status)
        assertNull(reply.ack)
        f.assertSame(before, funds.fundsRecoveryState())
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
    }

    @Test
    fun `보호 경계 밖의 maker를 추가한 결과는 체결가와 예산 합계가 맞아도 거절한다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 3)
        val makers =
            listOf(100L, 110L, 111L).mapIndexed { index, price ->
                val input = f.admit(funds, index.toLong() + 1, f.seller, Side.SELL, price)
                f.apply(funds, f.match(matching, input))
                input
            }
        val result = f.match(matching, marketAdmission(f, funds, f.buyer, Side.BUY, budget = 500))
        val ended = assertIs<MarketOrderTerminated>(result.events.last())
        val lastTrade = assertIs<TradeExecuted>(result.events[result.events.lastIndex - 1])
        val outsideMaker = makers.last()
        val outsideTrade =
            lastTrade.copy(
                engineSequence = ended.engineSequence,
                makerOrderId = outsideMaker.order.orderId,
                price = Price(111),
            )
        val forged =
            f.changed(
                result,
                after = result.engineSequenceAfter + 1,
                events =
                    result.events.dropLast(1) + outsideTrade +
                        ended.copy(
                            engineSequence = ended.engineSequence + 1,
                            executedQuantity = Quantity(3),
                            executedQuoteAmount = Amount(321),
                            unusedQuoteBudget = Amount(179),
                        ),
                effects =
                    result.effects +
                        MatchingOrderEffect(
                            outsideMaker,
                            Quantity(1),
                            Quantity.ZERO,
                            MatchingOrderDisposition.TERMINAL,
                        ),
            )
        val before = funds.fundsRecoveryState()

        val reply = f.apply(funds, forged)

        assertEquals(FundsResultStatus.INVALID_RESULT, reply.status)
        assertNull(reply.ack)
        f.assertSame(before, funds.fundsRecoveryState())
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
        f.assertBalance(funds, f.buyer, f.quote, 790)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0, 1)
        f.assertConserved(funds)
    }

    @Test
    fun `시장가도 기존 자가체결을 정산하고 합쳐진 잔고에서 수수료만 지출한다`() {
        val f = FundsResultTestFixture(takerPpm = 10_000, marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.buyer, f.a.baseAssetId, 2)
        f.apply(funds, f.match(matching, f.admit(funds, 1, f.buyer, Side.SELL, quantity = 2)))
        val input = marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300, requestSequence = 2)
        val result = f.match(matching, input)

        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)

        f.assertBalance(funds, f.buyer, f.quote, 998)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 2)
        val after = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertSame(after, funds.fundsRecoveryState())
        f.assertConserved(funds)
    }

    @Test
    fun `빈 시장가를 반복하고 정산 확인하면 종료 식별자가 엔진에 쌓이지 않는다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        for (request in 1L..12L) {
            val input = marketAdmission(f, funds, f.buyer, Side.BUY, budget = 300, requestSequence = request)
            val result = f.match(matching, input)
            val settled = f.apply(funds, result)
            assertEquals(FundsResultStatus.APPLIED, settled.status)
            assertEquals(
                MatchingResultAckStatus.ACKNOWLEDGED,
                matching.acknowledgeFundsSettled(assertNotNull(settled.ack)).status,
            )
        }

        f.assertBalance(funds, f.buyer, f.quote, 1_000)
        assertEquals(0, matching.recoveryState().activeOrders)
        assertEquals(0, matching.recoveryState().resultEntries)
        assertTrue(matching.restingOrders(f.a.marketId).isEmpty())
        val data = TradingStateFailureTestSupport.read(matching, "data")
        val engine = TradingStateFailureTestSupport.read(data, "engine")
        assertEquals(0, TradingStateFailureTestSupport.retainedOrderIdSetCount(engine))
        f.assertConserved(funds)
    }

    private fun marketAdmission(
        f: FundsResultTestFixture,
        funds: BoundedFundingState,
        user: UserId,
        side: Side,
        quantity: Long? = null,
        budget: Long? = null,
        requestSequence: Long = 1,
    ): FundsOrderDispatch {
        funds.rotateEpoch(user, 0, 0)
        val admitted =
            assertIs<AdmissionReply.Recorded>(
                funds.admit(
                    RequestToken(user, 0, 1, requestSequence),
                    OrderIntent(
                        marketId = f.a.marketId,
                        expectedConfigurationVersion = 7,
                        side = side,
                        orderType = OrderType.MARKET,
                        timeInForce = TimeInForce.IOC,
                        price = null,
                        quantity = quantity?.let(::Quantity),
                        quoteBudget = budget?.let(::Amount),
                    ),
                    f.at,
                ),
            )
        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        return funds
            .pendingDispatch(
                f.configuration.stream(f.a.marketId),
                assertNotNull(admitted.receipt.marketAdmissionSequence),
                1,
                1_048_576,
            ).entries
            .single()
    }
}
