package com.exchange.core.trading

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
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

class FundsResultLimitFokTest {
    @Test
    fun `지정가 FOK 매수 전량은 대금 2900과 수수료 29 정산 후 101을 반환한다`() {
        verifySettlement(Side.BUY, canFill = true, available = 7_071, sellerQuote = 2_900, fee = 29)
    }

    @Test
    fun `지정가 FOK 매수 가능 수량이 2개면 체결 없이 3030을 반환한다`() {
        verifySettlement(Side.BUY, canFill = false, available = 10_000, sellerQuote = 0, fee = 0)
    }

    @Test
    fun `지정가 FOK 매도 전량은 코인 3개를 쓰고 수수료를 빼 3069를 받는다`() {
        verifySettlement(Side.SELL, canFill = true, available = 7, sellerQuote = 3_069, fee = 31)
    }

    @Test
    fun `지정가 FOK 매도 가능 수량이 2개면 체결 없이 코인 3개를 반환한다`() {
        verifySettlement(Side.SELL, canFill = false, available = 10, sellerQuote = 0, fee = 0)
    }

    @Test
    fun `결과 보관 중에는 예약을 유지하고 크기 초과 확정 뒤 전액을 반환한다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        val marketId = fixture.a.marketId
        val matching =
            fixture.matching(
                MatchingIntakeLimits(fixture.matchingConfiguration.limits.marketLimits, maxResultEntries = 1, maxResultEvents = 1),
            )
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        fixture.fund(funds, fixture.seller, fixture.a.baseAssetId, 10)
        val maker = fixture.admit(funds, 1, fixture.seller, Side.SELL, price = 900, quantity = 3)
        val retainedMaker = fixture.match(matching, maker)
        val originalBook = matching.restingOrders(marketId)

        funds.rotateEpoch(fixture.buyer, 0, 0)
        val token = RequestToken(fixture.buyer, 0, 1, 1)
        val receipt = admitFok(fixture, funds, token, Side.BUY)
        val input = dispatched(fixture, funds, receipt)
        val beforeBusy = funds.fundsRecoveryState()
        val busy = matching.apply(input)
        assertEquals(MatchingIntakeStatus.BUSY, busy.status)
        assertNull(busy.result)
        assertNull(busy.ack)
        assertEquals(originalBook, matching.restingOrders(marketId))
        val progress = matching.recoveryState().streams.single { it.stream.marketId == marketId }
        assertEquals(1L, progress.appliedThrough)
        assertEquals(listOf(retainedMaker), progress.outstanding)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 7_000, hold = 3_000)
        fixture.assertSame(beforeBusy, funds.fundsRecoveryState())

        val acknowledged = assertNotNull(fixture.apply(funds, retainedMaker).ack)
        assertEquals(MatchingResultAckStatus.ACKNOWLEDGED, matching.acknowledgeFundsSettled(acknowledged).status)
        val rejected = fixture.match(matching, input)
        assertEquals(2L, rejected.resultSequence)
        assertEquals(MatchingOutcome.NOT_EXECUTED, rejected.outcome)
        assertEquals(MatchingNotExecutedReason.RESULT_TOO_LARGE, rejected.reason)
        assertTrue(rejected.events.isEmpty())
        assertEquals(originalBook, matching.restingOrders(marketId))
        assertEquals(1L, matching.lastEngineSequence(marketId))
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 7_000, hold = 3_000)

        assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, rejected).status)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 10_000)
        fixture.assertBalance(funds, fixture.seller, fixture.a.baseAssetId, available = 7, hold = 3)
        val afterRelease = funds.fundsRecoveryState()
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(funds, rejected).status)
        fixture.assertSame(afterRelease, funds.fundsRecoveryState())
        fixture.assertConserved(funds)
    }

    @Test
    fun `기존 토큰 원문과 거절 기록은 FOK 허용 전후에 유지된다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        funds.rotateEpoch(fixture.buyer, 0, 0)
        val fok = fokIntent(fixture, Side.BUY)
        val gtc = fok.copy(timeInForce = TimeInForce.GTC)
        val gtcToken = RequestToken(fixture.buyer, 0, 1, 1)
        val fokToken = RequestToken(fixture.buyer, 0, 1, 2)
        val iocToken = RequestToken(fixture.buyer, 0, 1, 3)
        val accepted = assertIs<AdmissionReply.Recorded>(funds.admit(gtcToken, gtc, fixture.at))
        assertEquals(AdmissionCode.ACCEPTED, accepted.receipt.code)
        val refused = assertIs<AdmissionReply.Recorded>(funds.admit(fokToken, fok, fixture.at))
        assertEquals(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION, refused.receipt.reason)

        val ioc = fok.copy(timeInForce = TimeInForce.IOC)
        val acceptedIoc = assertIs<AdmissionReply.Recorded>(funds.admit(iocToken, ioc, fixture.at, allowLimitIoc = true))
        assertEquals(AdmissionCode.ACCEPTED, acceptedIoc.receipt.code)
        val saved = funds.fundsRecoveryState()
        val restored = fixture.owner(initialize = false)
        restored.restoreFundsRecoveryState(saved, fixture.calculator)
        assertEquals(accepted.receipt, assertIs<AdmissionReply.Recorded>(restored.admit(gtcToken, gtc, fixture.at)).receipt)
        val conflict = assertIs<AdmissionReply.Refused>(restored.admit(gtcToken, fok, fixture.at, allowLimitFok = true))
        assertEquals("REQUEST_CONTENT_CONFLICT", conflict.reason)
        val repeatedIoc = assertIs<AdmissionReply.Recorded>(restored.admit(iocToken, ioc, fixture.at, allowLimitIoc = true))
        assertEquals(acceptedIoc.receipt, repeatedIoc.receipt)
        val conflictIoc = assertIs<AdmissionReply.Refused>(restored.admit(iocToken, fok, fixture.at, allowLimitFok = true))
        assertEquals("REQUEST_CONTENT_CONFLICT", conflictIoc.reason)
        val repeated = assertIs<AdmissionReply.Recorded>(restored.admit(fokToken, fok, fixture.at, allowLimitFok = true))
        assertEquals(refused.receipt, repeated.receipt)
        fixture.assertSame(saved, restored.fundsRecoveryState())
    }

    private fun verifySettlement(
        side: Side,
        canFill: Boolean,
        available: Long,
        sellerQuote: Long,
        fee: Long,
    ) {
        val fixture = FundsResultTestFixture(takerPpm = 10_000, inputContractVersion = 2)
        val funds = fixture.owner()
        val matching = fixture.matching()
        fixture.fund(funds, fixture.buyer, fixture.quote, 10_000)
        fixture.fund(funds, fixture.seller, fixture.a.baseAssetId, 10)
        val maker = if (side == Side.BUY) fixture.seller else fixture.buyer
        val taker = if (side == Side.BUY) fixture.buyer else fixture.seller
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        val betterPrice = if (side == Side.BUY) 900L else 1_100L
        val outsidePrice = if (side == Side.BUY) 1_100L else 900L
        val first = fixture.admit(funds, 1, maker, makerSide, betterPrice, quantity = if (canFill) 1 else 2)
        val second = fixture.admit(funds, 2, maker, makerSide, if (canFill) 1_000 else outsidePrice, quantity = if (canFill) 2 else 1)
        for (order in listOf(first, second)) {
            val entered = fixture.match(matching, order)
            assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, entered).status)
        }
        val originalBook = matching.restingOrders(fixture.a.marketId)
        val reservedAsset = if (side == Side.BUY) fixture.quote else fixture.a.baseAssetId
        funds.rotateEpoch(taker, 0, 0)
        val token = RequestToken(taker, 0, 1, 1)
        val receipt = admitFok(fixture, funds, token, side)
        val input = dispatched(fixture, funds, receipt)
        if (side == Side.BUY) {
            fixture.assertBalance(funds, taker, reservedAsset, available = 6_970, hold = 3_030)
        } else {
            fixture.assertBalance(funds, taker, reservedAsset, available = 7, hold = 3)
        }

        val result = fixture.match(matching, input)
        val termination = assertIs<LimitFokTerminated>(result.events.last())
        val trades = result.events.filterIsInstance<TradeExecuted>()
        if (canFill) {
            assertEquals(Quantity(3), termination.filledQuantity)
            assertEquals(Quantity.ZERO, termination.cancelledQuantity)
            assertEquals(listOf(first.order.orderId, second.order.orderId), trades.map { it.makerOrderId })
            assertEquals(listOf(Quantity(1), Quantity(2)), trades.map { it.quantity })
            assertEquals(listOf(Price(betterPrice), Price(1_000)), trades.map { it.price })
            assertTrue(matching.restingOrders(fixture.a.marketId).isEmpty())
        } else {
            assertEquals(Quantity.ZERO, termination.filledQuantity)
            assertEquals(Quantity(3), termination.cancelledQuantity)
            assertTrue(trades.isEmpty())
            assertEquals(originalBook, matching.restingOrders(fixture.a.marketId))
        }

        val pending = funds.fundsRecoveryState()
        val restored = fixture.owner(initialize = false)
        restored.restoreFundsRecoveryState(pending, fixture.calculator)
        val invalid = fixture.changed(result, events = result.events.dropLast(1) + termination.copy(filledQuantity = Quantity(1)))
        assertEquals(FundsResultStatus.INVALID_RESULT, fixture.apply(restored, invalid).status)
        fixture.assertSame(pending, restored.fundsRecoveryState())
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(restored, result).status)
        fixture.assertBalance(restored, taker, reservedAsset, available)
        fixture.assertBalance(restored, fixture.buyer, fixture.a.baseAssetId, available = if (canFill) 3 else 0)
        fixture.assertBalance(restored, fixture.seller, fixture.quote, available = sellerQuote)
        val settled = restored.fundsRecoveryState()
        assertEquals(BigInteger.valueOf(fee), settled.financial.feeRevenueByAsset[fixture.quote] ?: BigInteger.ZERO)
        assertTrue(settled.financial.liveOrders.none { it.order.orderId == input.order.orderId })
        val reopened = fixture.owner(initialize = false)
        reopened.restoreFundsRecoveryState(settled, fixture.calculator)
        assertEquals(receipt, admitFok(fixture, reopened, token, side))
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(reopened, result).status)
        fixture.assertSame(settled, reopened.fundsRecoveryState())
        fixture.assertConserved(reopened)
    }

    private fun admitFok(
        fixture: FundsResultTestFixture,
        funds: BoundedFundingState,
        token: RequestToken,
        side: Side,
    ): AdmissionReceipt {
        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(token, fokIntent(fixture, side), fixture.at, allowLimitFok = true))
        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        return admitted.receipt
    }

    private fun fokIntent(
        fixture: FundsResultTestFixture,
        side: Side,
    ): OrderIntent = OrderIntent(fixture.a.marketId, 7, side, OrderType.LIMIT, TimeInForce.FOK, Price(1_000), Quantity(3))

    private fun dispatched(
        fixture: FundsResultTestFixture,
        funds: BoundedFundingState,
        receipt: AdmissionReceipt,
    ): FundsOrderDispatch =
        funds
            .pendingDispatch(
                fixture.configuration.stream(fixture.a.marketId),
                assertNotNull(receipt.marketAdmissionSequence),
                1,
                1_048_576,
            ).entries
            .single()
}
