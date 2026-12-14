package com.exchange.core.trading

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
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

class FundsResultLimitIocTest {
    @Test
    fun `지정가 IOC 매수 전량 체결도 대금과 수수료 차액을 반환한다`() {
        assertIoc(Side.BUY, matchable = 3, filled = 3, totalFee = 54, returned = 303, quoteReceived = 2_673)
    }

    @Test
    fun `지정가 IOC 매수 부분 체결은 차액과 미체결 예약액을 모두 반환한다`() {
        assertIoc(Side.BUY, matchable = 1, filled = 1, totalFee = 18, returned = 2_121, quoteReceived = 891)
    }

    @Test
    fun `지정가 IOC 매수 미체결은 최초 예약을 전액 반환한다`() {
        assertIoc(Side.BUY, matchable = 0, filled = 0, totalFee = 0, returned = 3_030, quoteReceived = 0)
    }

    @Test
    fun `지정가 IOC 매도 전량 체결은 수량을 전부 쓰고 실제 수수료만 청구한다`() {
        assertIoc(Side.SELL, matchable = 3, filled = 3, totalFee = 66, returned = 0, quoteReceived = 3_267)
    }

    @Test
    fun `지정가 IOC 매도 부분 체결은 미체결 수량만 반환한다`() {
        assertIoc(Side.SELL, matchable = 1, filled = 1, totalFee = 22, returned = 2, quoteReceived = 1_089)
    }

    @Test
    fun `지정가 IOC 매도 미체결은 최초 예약 수량을 전부 반환한다`() {
        assertIoc(Side.SELL, matchable = 0, filled = 0, totalFee = 0, returned = 3, quoteReceived = 0)
    }

    @Test
    fun `예전 명령의 지정가 IOC 거절은 같은 토큰에서 승인으로 바뀌지 않는다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        funds.rotateEpoch(fixture.buyer, 0, 0)
        val oldToken = RequestToken(fixture.buyer, 0, 1, 1)
        val intent = limitIoc(fixture, Side.BUY)
        val rejected = assertIs<AdmissionReply.Recorded>(funds.admit(oldToken, intent, fixture.at))
        assertEquals(AdmissionCode.REJECTED, rejected.receipt.code)
        assertEquals(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION, rejected.receipt.reason)
        val unchanged = funds.fundsRecoveryState()
        val replay = assertIs<AdmissionReply.Recorded>(funds.admit(oldToken, intent, fixture.at, allowLimitIoc = true))
        assertEquals(rejected.receipt, replay.receipt)
        fixture.assertSame(unchanged, funds.fundsRecoveryState())
        val newToken = RequestToken(fixture.buyer, 0, 1, 2)
        val accepted = assertIs<AdmissionReply.Recorded>(funds.admit(newToken, intent, fixture.at, allowLimitIoc = true))
        assertEquals(AdmissionCode.ACCEPTED, accepted.receipt.code)
    }

    @Test
    fun `결과 공간 회수 전에는 지정가 IOC 예약을 유지하고 크기 초과 확정 뒤 한 번 반환한다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        val marketId = fixture.a.marketId
        val matchingLimits =
            MatchingIntakeLimits(
                fixture.matchingConfiguration.limits.marketLimits,
                maxResultEntries = 1,
                maxResultEvents = 1,
            )
        val matching = fixture.matching(matchingLimits)
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        fixture.fund(funds, fixture.seller, fixture.a.baseAssetId, 10)
        val maker = fixture.admit(funds, 1, fixture.seller, Side.SELL, price = 900)
        val makerResult = fixture.match(matching, maker)
        val originalBook = matching.restingOrders(marketId)

        funds.rotateEpoch(fixture.buyer, 0, 0)
        val token = RequestToken(fixture.buyer, 0, 1, 1)
        val intent = limitIoc(fixture, Side.BUY)
        val admission = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, fixture.at, allowLimitIoc = true))
        assertEquals(AdmissionCode.ACCEPTED, admission.receipt.code)
        val admissionSequence = assertNotNull(admission.receipt.marketAdmissionSequence)
        val input = funds.pendingDispatch(maker.stream, admissionSequence, 1, 1_048_576).entries.single()

        // maker 체결 한 건과 IOC 종료 한 건이 필요하다. 앞 결과 보관 중에는 최종 거절도 보관할 수 없다.
        val beforeBusy = funds.fundsRecoveryState()
        val busy = matching.apply(input)
        assertEquals(MatchingIntakeStatus.BUSY, busy.status)
        assertNull(busy.result)
        assertNull(busy.ack)
        assertEquals(originalBook, matching.restingOrders(marketId))
        assertEquals(1L, matching.lastEngineSequence(marketId))
        val retained = matching.recoveryState().streams.single { it.stream.marketId == marketId }
        assertEquals(1L, retained.appliedThrough)
        assertEquals(listOf(makerResult), retained.outstanding)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 7_000, hold = 3_000)
        fixture.assertSame(beforeBusy, funds.fundsRecoveryState())

        val makerSettlement = fixture.apply(funds, makerResult)
        assertEquals(FundsResultStatus.APPLIED, makerSettlement.status)
        assertEquals(MatchingResultAckStatus.ACKNOWLEDGED, matching.acknowledgeFundsSettled(assertNotNull(makerSettlement.ack)).status)
        val rejected = fixture.match(matching, input)
        assertEquals(2L, rejected.resultSequence)
        assertEquals(MatchingOutcome.NOT_EXECUTED, rejected.outcome)
        assertEquals(MatchingNotExecutedReason.RESULT_TOO_LARGE, rejected.reason)
        assertTrue(rejected.events.isEmpty())
        assertEquals(originalBook, matching.restingOrders(marketId))
        assertEquals(1L, matching.lastEngineSequence(marketId))
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 7_000, hold = 3_000)

        val rejectedSettlement = fixture.apply(funds, rejected)
        assertEquals(FundsResultStatus.APPLIED, rejectedSettlement.status)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 10_000)
        fixture.assertBalance(funds, fixture.buyer, fixture.a.baseAssetId, available = 0)
        fixture.assertBalance(funds, fixture.seller, fixture.a.baseAssetId, available = 9, hold = 1)
        fixture.assertBalance(funds, fixture.seller, fixture.quote, available = 0)
        val afterRelease = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(funds, rejected).status)
        fixture.assertSame(afterRelease, funds.fundsRecoveryState())

        val rejectedAck = assertNotNull(rejectedSettlement.ack)
        assertEquals(MatchingResultAckStatus.ACKNOWLEDGED, matching.acknowledgeFundsSettled(rejectedAck).status)
        val next = fixture.admit(funds, 2, price = 1_000)
        val nextResult = fixture.match(matching, next)
        assertEquals(3L, nextResult.resultSequence)
        val trade = assertIs<TradeExecuted>(nextResult.events.single())
        assertEquals(2L, trade.engineSequence)
        assertEquals(maker.order.orderId, trade.makerOrderId)
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, nextResult).status)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 9_100)
        fixture.assertConserved(funds)
    }

    private fun assertIoc(
        side: Side,
        matchable: Long,
        filled: Long,
        totalFee: Long,
        returned: Long,
        quoteReceived: Long,
    ) {
        val fixture = FundsResultTestFixture(makerPpm = 10_000, takerPpm = 10_000, inputContractVersion = 2)
        val funds = fixture.owner()
        val matching = fixture.matching()
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        fixture.fund(funds, fixture.seller, fixture.a.baseAssetId, 10)
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        val maker = if (side == Side.BUY) fixture.seller else fixture.buyer
        val taker = if (side == Side.BUY) fixture.buyer else fixture.seller
        val makerPrice = if (side == Side.BUY) 900L else 1_100L
        val outsidePrice = if (side == Side.BUY) 1_100L else 900L
        var makerSequence = 1L
        if (matchable > 0) {
            val makerInput = fixture.admit(funds, makerSequence++, maker, makerSide, makerPrice, matchable)
            assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, fixture.match(matching, makerInput)).status)
        }
        val outsideQuantity = 3L - matchable
        val outsideOrder =
            if (outsideQuantity > 0) {
                val makerInput = fixture.admit(funds, makerSequence, maker, makerSide, outsidePrice, outsideQuantity)
                assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, fixture.match(matching, makerInput)).status)
                makerInput.order.orderId
            } else {
                null
            }
        funds.rotateEpoch(taker, 0, 0)
        val token = RequestToken(taker, 0, 1, 1)
        val intent = limitIoc(fixture, side)
        val admission = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, fixture.at, allowLimitIoc = true))
        assertEquals(AdmissionCode.ACCEPTED, admission.receipt.code)
        val stream = fixture.configuration.stream(fixture.a.marketId)
        val admissionSequence = checkNotNull(admission.receipt.marketAdmissionSequence)
        val input = funds.pendingDispatch(stream, admissionSequence, 1, 1_048_576).entries.single()
        if (side == Side.BUY) {
            fixture.assertBalance(funds, taker, fixture.quote, available = 6_970, hold = 3_030)
        } else {
            fixture.assertBalance(funds, taker, fixture.a.baseAssetId, available = 7, hold = 3)
        }

        val result = fixture.match(matching, input)
        val termination = assertIs<LimitIocTerminated>(result.events.last())
        assertEquals(Quantity(filled), termination.filledQuantity)
        assertEquals(Quantity(3 - filled), termination.cancelledQuantity)
        val trades = result.events.filterIsInstance<TradeExecuted>()
        assertEquals(filled, trades.sumOf { it.quantity.value })
        assertTrue(trades.all { it.price == Price(makerPrice) })
        val remainingOrders = matching.restingOrders(fixture.a.marketId)
        assertEquals(listOfNotNull(outsideOrder), remainingOrders.map { it.orderId })
        if (outsideOrder != null) {
            assertEquals(Quantity(outsideQuantity), remainingOrders.single().remainingQuantity)
        }

        val fundsBeforeSettlement = funds.fundsRecoveryState()
        val restored = fixture.owner(initialize = false)
        restored.restoreFundsRecoveryState(fundsBeforeSettlement, fixture.calculator)
        val incorrectTermination = termination.copy(cancelledQuantity = Quantity(4 - filled))
        val changed = fixture.changed(result, events = result.events.dropLast(1) + incorrectTermination)
        assertEquals(FundsResultStatus.INVALID_RESULT, fixture.apply(restored, changed).status)
        fixture.assertSame(fundsBeforeSettlement, restored.fundsRecoveryState())

        assertEquals(FundsResultStatus.APPLIED, fixture.apply(restored, result).status)
        if (side == Side.BUY) {
            fixture.assertBalance(restored, taker, fixture.quote, available = 6_970 + returned)
        } else {
            fixture.assertBalance(restored, taker, fixture.a.baseAssetId, available = 7 + returned)
        }
        fixture.assertBalance(restored, fixture.buyer, fixture.a.baseAssetId, available = filled)
        fixture.assertBalance(restored, fixture.seller, fixture.quote, available = quoteReceived)
        val settled = restored.fundsRecoveryState()
        assertEquals(BigInteger.valueOf(totalFee), settled.financial.feeRevenueByAsset[fixture.quote] ?: BigInteger.ZERO)
        assertTrue(settled.financial.liveOrders.none { it.order.orderId == input.order.orderId })
        val reopened = fixture.owner(initialize = false)
        reopened.restoreFundsRecoveryState(settled, fixture.calculator)
        val retry = assertIs<AdmissionReply.Recorded>(reopened.admit(token, intent, fixture.at, allowLimitIoc = true))
        assertEquals(admission.receipt, retry.receipt)
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(reopened, result).status)
        fixture.assertSame(settled, reopened.fundsRecoveryState())
        fixture.assertConserved(reopened)
    }

    private fun limitIoc(
        fixture: FundsResultTestFixture,
        side: Side,
    ): OrderIntent = OrderIntent(fixture.a.marketId, 7, side, OrderType.LIMIT, TimeInForce.IOC, Price(1_000), Quantity(3))
}
