package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReservedMatchingGtdTest {
    private val fixture = MatchingIntakeTestFixture()
    private val market = fixture.a.marketId
    private val deadline = 1_000L

    @Test
    fun `부분 체결 뒤 새 주문 없이 잔량을 만료하고 두 순번을 독립적으로 처리한다`() {
        val matching = owner()
        val maker = gtdSell()
        val taker = fixture.input(2, quantity = 1).copy(inputContractVersion = 2)

        assertEquals(MatchingIntakeStatus.APPLIED, matching.apply(maker, deadline - 2).status)
        val partial = assertNotNull(matching.apply(taker, deadline - 1).result)
        assertEquals(1L, (partial.events.single() as TradeExecuted).quantity.value)
        assertEquals(listOf(Quantity(2)), matching.restingOrders(market).map { it.remainingQuantity })
        assertTrue(matching.expireDue(market, deadline - 1).isEmpty())

        val expired = matching.expireDue(market, deadline).single()
        assertEquals(MatchingOutcome.EXPIRED, expired.outcome)
        assertEquals(deadline, expired.expiredAtEpochMillis)
        assertEquals(3L, expired.resultSequence)
        assertNull(expired.dispatchedInput)
        assertEquals(Quantity(2), expired.effects.single().beforeQuantity)
        assertTrue(matching.restingOrders(market).isEmpty())
        assertTrue(matching.expireDue(market, deadline + 1).isEmpty())
        assertNull(matching.nextExpirationEpochMillis())

        assertEquals(2L, matching.apply(taker, deadline + 1).ack?.through)
        val next = fixture.input(3, quantity = 1).copy(inputContractVersion = 2)
        val nextResult = assertNotNull(matching.apply(next, deadline + 1).result)
        assertEquals(4L, nextResult.resultSequence)
        assertEquals(3L, nextResult.dispatchedInput?.dispatchSequence)
        assertEquals(nextResult, matching.apply(next).result)

        val saved = matching.recoveryState()
        val recovered = ReservedMatchingState(matching.configuration)
        recovered.restore(saved)
        assertEquals(nextResult, recovered.apply(next).result)
        val ack = MatchingFundsSettledAck(recovered.configuration.resultStream(market), 3, fixture.contexts.first())
        assertEquals(MatchingResultAckStatus.ACKNOWLEDGED, recovered.acknowledgeFundsSettled(ack).status)
        assertEquals(
            2L,
            recovered
                .recoveryState()
                .streams
                .first()
                .settledDispatchThrough,
        )
        assertEquals(MatchingIntakeStatus.PRUNED, recovered.apply(taker).status)
        assertEquals(nextResult, recovered.apply(next).result)
    }

    @Test
    fun `보관 공간이 부족해도 마감된 호가와 체결하지 않고 반환 순번을 보존한다`() {
        val matching = owner(fixture.limits(resultEntries = 2))
        val maker = gtdSell()
        val resting = fixture.input(2, price = 90, quantity = 1).copy(inputContractVersion = 2)
        val crossing = fixture.input(3, quantity = 1).copy(inputContractVersion = 2)
        matching.apply(maker, deadline - 2)
        matching.apply(resting, deadline - 1)

        val full = matching.apply(crossing, deadline)
        assertEquals(MatchingIntakeStatus.BUSY, full.status)
        assertTrue(full.expirations.isEmpty())
        assertEquals(2L, matching.lastEngineSequence(market))

        val stream = matching.configuration.resultStream(market)
        matching.acknowledgeFundsSettled(MatchingFundsSettledAck(stream, 1, fixture.contexts.first()))
        val expiredButBusy = matching.apply(crossing, deadline)
        assertEquals(MatchingIntakeStatus.BUSY, expiredButBusy.status)
        val expiry = expiredButBusy.expirations.single()
        assertEquals(MatchingOutcome.EXPIRED, expiry.outcome)
        assertEquals(3L, expiry.resultSequence)
        assertTrue(matching.restingOrders(market).none { it.orderId == maker.order.orderId })

        matching.acknowledgeFundsSettled(MatchingFundsSettledAck(stream, 3, fixture.contexts.first()))
        val accepted = matching.apply(crossing, deadline)
        assertEquals(MatchingIntakeStatus.APPLIED, accepted.status)
        assertEquals(4L, accepted.result?.resultSequence)
        assertTrue(assertNotNull(accepted.result).events.none { it is TradeExecuted })
    }

    @Test
    fun `스냅샷을 읽은 뒤 낮아진 시각에 입력해도 이미 지난 마감은 되돌아오지 않는다`() {
        val matching = owner()
        val maker = gtdSell()
        matching.apply(maker, deadline - 1)
        matching.expireDue(fixture.b.marketId, deadline)

        val recovered = ReservedMatchingState(matching.configuration)
        recovered.restore(matching.recoveryState())
        assertEquals(0L, recovered.nextExpirationEpochMillis())

        val crossing = fixture.input(2, quantity = 1).copy(inputContractVersion = 2)
        val result = recovered.apply(crossing, deadline - 1)
        assertEquals(MatchingOutcome.EXPIRED, result.expirations.single().outcome)
        assertTrue(assertNotNull(result.result).events.none { it is TradeExecuted })
    }

    @Test
    fun `마감에 확정된 재전송 뒤 리더 시각이 낮아져도 만료 호가와 체결하지 않는다`() {
        for (pruned in listOf(false, true)) {
            val matching = owner()
            val maker = gtdSell()
            matching.apply(maker, deadline - 2)
            if (pruned) {
                val stream = matching.configuration.resultStream(market)
                matching.acknowledgeFundsSettled(MatchingFundsSettledAck(stream, 1, fixture.contexts.first()))
            }
            val replay = matching.apply(maker, deadline)
            val expected = if (pruned) MatchingIntakeStatus.PRUNED else MatchingIntakeStatus.DUPLICATE
            assertEquals(expected, replay.status)

            val restored = ReservedMatchingState(matching.configuration)
            restored.restore(matching.recoveryState())
            val crossing = fixture.input(2, quantity = 1).copy(inputContractVersion = 2)
            val result = restored.apply(crossing, deadline - 1)
            assertEquals(MatchingOutcome.EXPIRED, result.expirations.single().outcome)
            assertTrue(assertNotNull(result.result).events.none { it is TradeExecuted })
        }
    }

    @Test
    fun `처음 도착한 주문이 정각이면 호가를 등록하지 않고 승인 명령은 소비한다`() {
        val matching = owner()
        val maker = gtdSell()

        val reply = matching.apply(maker, deadline)
        val result = assertNotNull(reply.result)
        assertEquals(MatchingOutcome.NOT_EXECUTED, result.outcome)
        assertEquals(MatchingNotExecutedReason.EXPIRED, result.reason)
        assertEquals(deadline, result.expiredAtEpochMillis)
        assertEquals(maker, result.dispatchedInput)
        assertEquals(1L, reply.ack?.through)
        assertTrue(matching.restingOrders(market).isEmpty())
        assertTrue(result.events.isEmpty())
    }

    @Test
    fun `수동 취소와 자동 만료가 겹치면 먼저 확정된 처리만 수량을 제거한다`() {
        val maker = gtdSell()
        val cancellation =
            maker.copy(
                dispatchSequence = 2,
                cancel =
                    FundsCancelDispatch(
                        TradingIdentifiers.cancel(fixture.funds, 1),
                        RequestToken(maker.order.userId, 0, 1, 2),
                        1,
                        maker.dispatchSequence,
                    ),
            )

        val manual = owner()
        manual.apply(maker, deadline - 2)
        val cancelled = manual.apply(cancellation, deadline - 1)
        assertEquals(MatchingOutcome.CANCELLED, cancelled.result?.outcome)
        assertTrue(cancelled.expirations.isEmpty())
        assertTrue(manual.expireDue(market, deadline).isEmpty())

        val automatic = owner()
        automatic.apply(maker, deadline - 1)
        val expired = automatic.apply(cancellation, deadline)
        assertEquals(
            maker.order.orderId,
            expired.expirations
                .single()
                .effects
                .single()
                .orderId,
        )
        val rejectedCancellation = assertNotNull(expired.result)
        assertEquals(MatchingOutcome.CANCEL_REJECTED, rejectedCancellation.outcome)
        assertTrue(rejectedCancellation.effects.isEmpty())
        assertEquals(2L, expired.ack?.through)
        assertEquals(3L, rejectedCancellation.resultSequence)
    }

    @Test
    fun `여러 주문의 만료 시각이 같으면 최초 입력 순번으로 제거한다`() {
        val matching = owner()
        val orders = listOf(gtdSell(1, price = 101), gtdSell(2, price = 100), gtdSell(3, price = 102))
        for (order in orders) matching.apply(order, deadline - 1)

        val expired = matching.expireDue(market, deadline)
        assertEquals(orders.map { it.order.orderId }, expired.map { it.input.order.orderId })
        assertEquals(listOf(4L, 5L, 6L), expired.map { it.resultSequence })
        assertTrue(matching.restingOrders(market).isEmpty())
    }

    @Test
    fun `시장가 보호 기준은 만료된 최우선 호가 대신 다음 유효 호가를 쓴다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 500, inputContractVersion = 2)
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 120)
        f.fund(funds, f.seller, f.a.baseAssetId, 2)
        funds.rotateEpoch(f.seller, 0, 0)
        funds.rotateEpoch(f.buyer, 0, 0)
        val stream = f.configuration.stream(f.a.marketId)
        val expiresAt = f.at.toEpochMilli() + deadline
        val expiring =
            OrderIntent(
                marketId = f.a.marketId,
                expectedConfigurationVersion = 7,
                side = Side.SELL,
                orderType = OrderType.LIMIT,
                timeInForce = TimeInForce.GTD,
                price = Price(100),
                quantity = Quantity(1),
                expiresAtEpochMillis = expiresAt,
            )
        val expiringReceipt = assertIs<AdmissionReply.Recorded>(funds.admit(RequestToken(f.seller, 0, 1, 1), expiring, f.at))
        assertEquals(AdmissionCode.ACCEPTED, expiringReceipt.receipt.code)
        val expiredMaker = funds.pendingDispatch(stream, 1, 1, 1_048_576).entries.single()
        val liveMaker = f.admit(funds, 2, user = f.seller, side = Side.SELL, price = 120)
        matching.apply(expiredMaker, expiresAt - 1)
        matching.apply(liveMaker, expiresAt - 1)

        val marketBuy =
            OrderIntent(
                marketId = f.a.marketId,
                expectedConfigurationVersion = 7,
                side = Side.BUY,
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                quantity = null,
                quoteBudget = Amount(120),
            )
        val marketReceipt = assertIs<AdmissionReply.Recorded>(funds.admit(RequestToken(f.buyer, 0, 1, 1), marketBuy, f.at))
        assertEquals(AdmissionCode.ACCEPTED, marketReceipt.receipt.code)
        val taker = funds.pendingDispatch(stream, 3, 1, 1_048_576).entries.single()

        val matched = matching.apply(taker, expiresAt)
        assertEquals(
            expiredMaker.order.orderId,
            matched.expirations
                .single()
                .input.order.orderId,
        )
        val result = assertNotNull(matched.result)
        val trade = assertIs<TradeExecuted>(result.events.first())
        assertEquals(liveMaker.order.orderId, trade.makerOrderId)
        assertEquals(Price(120), trade.price)
        assertEquals(Price(120), assertIs<MarketOrderTerminated>(result.events.last()).referencePrice)
    }

    private fun owner(limits: MatchingIntakeLimits = fixture.limits()): ReservedMatchingState {
        val configuration = MatchingIntakeConfiguration(fixture.topology, fixture.declaration, limits, inputContractVersion = 2)
        return ReservedMatchingState(configuration).also { it.initialize() }
    }

    private fun gtdSell(
        dispatch: Long = 1,
        price: Long = 100,
    ): FundsOrderDispatch {
        val approval = fixture.input(dispatch, side = Side.SELL, price = price, user = "seller")
        return approval.copy(
            order = approval.order.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = deadline),
            inputContractVersion = 2,
        )
    }
}
