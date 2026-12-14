package com.exchange.core.trading

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FundsResultLimitGtdTest {
    @Test
    fun `만료 시각부터 새 접수를 거절하고 같은 토큰은 만료 후에도 최초 결과를 돌려준다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        fixture.fund(funds, fixture.buyer, fixture.quote, 1_000)
        funds.rotateEpoch(fixture.buyer, 0, 0)
        val expiresAt = fixture.at.plusSeconds(60)
        val intent = intent(fixture, expiresAt)
        val firstToken = RequestToken(fixture.buyer, 0, 1, 1)

        val accepted = assertIs<AdmissionReply.Recorded>(funds.admit(firstToken, intent, expiresAt.minusMillis(1)))
        assertEquals(AdmissionCode.ACCEPTED, accepted.receipt.code)
        val repeated = assertIs<AdmissionReply.Recorded>(funds.admit(firstToken, intent, expiresAt))
        assertEquals(AdmissionReply.Recorded(accepted.receipt, newlyRecorded = false), repeated)
        val changed = intent.copy(expiresAtEpochMillis = expiresAt.toEpochMilli() + 1)
        assertEquals(AdmissionReply.Refused("REQUEST_CONTENT_CONFLICT"), funds.admit(firstToken, changed, expiresAt))

        val expired = assertIs<AdmissionReply.Recorded>(funds.admit(firstToken.copy(sequence = 2), intent, expiresAt))
        assertEquals(AdmissionCode.REJECTED, expired.receipt.code)
        assertEquals(OrderAdmissionResult.Reason.EXPIRED_AT_ADMISSION, expired.receipt.reason)
        assertEquals(1L, funds.progress().lastAdmissionSequence)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 700, hold = 300)
    }

    @Test
    fun `부분 체결의 만료는 예약 200을 한 번만 반환하고 미완료 취소를 복원한다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        val matching = fixture.matching()
        val market = fixture.a.marketId
        val expiration = fixture.at.plusSeconds(60)
        fixture.fund(funds, fixture.buyer, fixture.quote, 1_000)
        fixture.fund(funds, fixture.seller, fixture.a.baseAssetId, 1)
        funds.rotateEpoch(fixture.buyer, 0, 0)
        val buyerToken = RequestToken(fixture.buyer, 0, 1, 1)
        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(buyerToken, intent(fixture, expiration), fixture.at))
        val stream = fixture.configuration.stream(market)
        val order = funds.pendingDispatch(stream, 1, 1, 1_048_576).entries.single()
        val resting = fixture.match(matching, order)
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, resting).status)

        val seller = fixture.admit(funds, 1, fixture.seller, Side.SELL, price = 100)
        val partialFill = fixture.match(matching, seller)
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, partialFill).status)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 700, hold = 200)

        val target = assertNotNull(admitted.receipt.orderId)
        val cancelToken = buyerToken.copy(sequence = 2)
        val cancel = assertIs<CancelReply.Recorded>(funds.admitCancel(cancelToken, CancelIntent(market, target, 7)))
        assertEquals(CancelCode.ACCEPTED, cancel.receipt.code)
        val cancellation = funds.pendingDispatch(stream, 3, 1, 1_048_576).entries.single()

        val expired = matching.expireDue(market, expiration.toEpochMilli()).single()
        assertEquals(MatchingOutcome.EXPIRED, expired.outcome)
        assertEquals(3L, expired.resultSequence)
        val firstRelease = fixture.apply(funds, expired, expiration)
        assertEquals(FundsResultStatus.APPLIED, firstRelease.status)
        assertEquals(3L, assertNotNull(firstRelease.ack).through)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 900)
        fixture.assertBalance(funds, fixture.buyer, fixture.a.baseAssetId, available = 1)
        fixture.assertBalance(funds, fixture.seller, fixture.quote, available = 100)

        val saved = funds.fundsRecoveryState()
        val progress = assertNotNull(saved.results).streams.single { it.stream.marketId == market }
        assertEquals(2L, progress.settledDispatchThrough)
        assertEquals(3L, progress.resultThrough)
        assertEquals(3L, saved.cancellations.single().terminalResultSequence)
        val restored = fixture.owner(initialize = false)
        restored.restoreFundsRecoveryState(saved, fixture.calculator)
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(restored, expired, expiration.plusMillis(1)).status)
        fixture.assertBalance(restored, fixture.buyer, fixture.quote, available = 900)

        val rejectedCancel = assertNotNull(matching.apply(cancellation, expiration.toEpochMilli() + 1).result)
        assertEquals(MatchingOutcome.CANCEL_REJECTED, rejectedCancel.outcome)
        assertEquals(3L, rejectedCancel.input.dispatchSequence)
        assertEquals(4L, rejectedCancel.resultSequence)
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(restored, rejectedCancel, expiration.plusMillis(2)).status)
        assertTrue(restored.fundsRecoveryState().cancellations.isEmpty())
        fixture.assertBalance(restored, fixture.buyer, fixture.quote, available = 900)
        fixture.assertConserved(restored)
    }

    @Test
    fun `접수 뒤 처음 매칭에 도착했을 때 이미 만료되면 예약 전액을 돌려준다`() {
        val fixture = FundsResultTestFixture(inputContractVersion = 2)
        val funds = fixture.owner()
        val matching = fixture.matching()
        val market = fixture.a.marketId
        fixture.fund(funds, fixture.buyer, fixture.quote, 1_000)
        funds.rotateEpoch(fixture.buyer, 0, 0)
        val expiresAt = fixture.at.plusSeconds(1)
        val token = RequestToken(fixture.buyer, 0, 1, 1)
        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent(fixture, expiresAt), fixture.at))
        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        val input = funds.pendingDispatch(fixture.configuration.stream(market), 1, 1, 1_048_576).entries.single()

        val expired = assertNotNull(matching.apply(input, expiresAt.toEpochMilli()).result)
        assertEquals(MatchingNotExecutedReason.EXPIRED, expired.reason)
        assertTrue(matching.restingOrders(market).isEmpty())
        assertEquals(FundsResultStatus.APPLIED, fixture.apply(funds, expired, expiresAt).status)
        assertEquals(
            1L,
            funds
                .progress()
                .markets
                .single { it.marketId == market }
                .settledDispatchThrough,
        )
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 1_000)
        assertEquals(FundsResultStatus.DUPLICATE, fixture.apply(funds, expired, expiresAt).status)
        fixture.assertBalance(funds, fixture.buyer, fixture.quote, available = 1_000)
    }

    private fun intent(
        fixture: FundsResultTestFixture,
        expiration: Instant,
    ): OrderIntent =
        OrderIntent(
            fixture.a.marketId,
            7,
            Side.BUY,
            OrderType.LIMIT,
            TimeInForce.GTD,
            Price(100),
            Quantity(3),
            expiresAtEpochMillis = expiration.toEpochMilli(),
        )
}
