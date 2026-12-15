package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.history.query.QueryFactsAckStatus
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.history.query.QueryRetentionLimits
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MarketMatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingServiceRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MarketOrderRecoveryBoundaryTest {
    @Test
    fun `시장가 활성 마켓의 조회 보관 한도는 최대 예산형 원문까지 담아야 한다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val context = f.contexts.first()
        val largestLimit =
            OrderAdmissionInput(
                context.market.marketId,
                TradingIdentifiers.order(f.manifest.lineage, Long.MAX_VALUE),
                UserId("u".repeat(f.manifest.limits.maxIdentifierBytes)),
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(1),
                Quantity(1),
            )
        val largestMarket =
            largestLimit.copy(
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                quantity = null,
                quoteBudget = Amount(300),
            )
        val limitBytes = FundsDispatchCharge.dispatch(largestLimit, context)
        val marketBytes = FundsDispatchCharge.dispatch(largestMarket, context)
        assertTrue(marketBytes > limitBytes)

        fun query(bytes: Long) =
            QueryRetentionConfiguration(
                "query",
                f.contexts.associate { it.market.marketId to QueryRetentionLimits(maxBytes = bytes) },
                maxBytes = bytes,
            )
        assertFailsWith<IllegalArgumentException> { FundsDispatchConfiguration(f.topology, queryRetention = query(limitBytes)) }
        val configuration = FundsDispatchConfiguration(f.topology, queryRetention = query(marketBytes))
        val calculator = OrderAdmissionCalculator(OrderReservationCalculator(TradingFeeReserveCalculator()))
        val funds = BoundedFundingState(calculator, f.manifest, configuration)
        funds.initialize(f.manifest)
        val user = UserId("😀".repeat(64))
        funds.prepareDevelopmentBalance(OpeningBalance("wide-query-user", user, f.quote, Amount(1_000)), f.at)
        funds.rotateEpoch(user, 0, 0)
        val token = RequestToken(user, 0, 1, 1)
        val intent = OrderIntent(context.market.marketId, 7, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(300))

        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at))

        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        assertEquals(marketBytes, assertNotNull(funds.queryAdmissionsProgress()).retainedBytes)
        val beforeRetry = funds.fundsRecoveryState()
        assertFalse(assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at)).newlyRecorded)
        f.assertSame(beforeRetry, funds.fundsRecoveryState())
        assertEquals(QueryFactsAckStatus.ACKNOWLEDGED, funds.acknowledgeQueryAdmissions("query", 1).status)
        assertEquals(0L, assertNotNull(funds.queryAdmissionsProgress()).retainedBytes)
    }

    @Test
    fun `매칭 전 취소를 접수한 시장가 매수는 예산 원문을 복원하고 한 번만 반환한다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000, inputContractVersion = 2)
        val funds = f.owner()
        f.fund(funds, f.buyer, f.quote, 1_000)
        funds.rotateEpoch(f.buyer, 0, 0)
        val intent = OrderIntent(f.a.marketId, 7, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(300))
        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(RequestToken(f.buyer, 0, 1, 1), intent, f.at))
        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        val cancellation =
            assertIs<CancelReply.Recorded>(
                funds.admitCancel(RequestToken(f.buyer, 0, 1, 2), CancelIntent(f.a.marketId, admitted.receipt.orderId!!, 7)),
            )
        assertEquals(CancelCode.ACCEPTED, cancellation.receipt.code)
        val saved = funds.fundsRecoveryState()
        val restored = f.owner(initialize = false)
        restored.restoreFundsRecoveryState(saved, f.calculator)
        f.assertBalance(restored, f.buyer, f.quote, 700, 300)
        val inputs = restored.pendingDispatch(f.configuration.stream(f.a.marketId), 1, 2, 1_048_576).entries
        assertEquals(2, inputs.size)
        val matching = f.matching()
        val marketResult = f.match(matching, inputs[0])
        assertEquals(FundsResultStatus.APPLIED, f.apply(restored, marketResult).status)
        val cancelResult = f.match(matching, inputs[1])
        assertEquals(MatchingOutcome.CANCEL_REJECTED, cancelResult.outcome)
        assertEquals(FundsResultStatus.APPLIED, f.apply(restored, cancelResult).status)
        f.assertBalance(restored, f.buyer, f.quote, 1_000)
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(restored, marketResult).status)
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(restored, cancelResult).status)
        val finalOwner = f.owner(initialize = false)
        finalOwner.restoreFundsRecoveryState(restored.fundsRecoveryState(), f.calculator)
        f.assertBalance(finalOwner, f.buyer, f.quote, 1_000)
        f.assertConserved(finalOwner)
    }

    @Test
    fun `허용된 매칭 결과 상한은 최대 사용자 시장가의 실행 전 거절을 담는다`() {
        val f = FundsResultTestFixture(marketProtectionBps = 1_000)
        val declaration =
            TradingRoleDeclaration(
                TradingServiceRole.MATCHING,
                ClusterLineage(3, 4),
                7,
                f.contexts,
                f.contexts.associate { it.market.marketId to 1L },
            )

        fun configuration(cap: Long) =
            MatchingIntakeConfiguration(
                f.topology,
                declaration,
                MatchingIntakeLimits(
                    f.contexts.associate { it.market.marketId to MarketMatchingIntakeLimits() },
                    maxSingleResultBytes = cap,
                ),
            )
        assertFailsWith<IllegalArgumentException> { configuration(2_089) }
        var low = 1L
        var high = 10_000L
        while (low < high) {
            val middle = low + (high - low) / 2
            try {
                configuration(middle)
                high = middle
            } catch (_: IllegalArgumentException) {
                low = middle + 1
            }
        }
        val matching = ReservedMatchingState(configuration(low))
        matching.initialize()
        val funds = f.owner()
        val wideUser = UserId("😀".repeat(64))
        funds.prepareDevelopmentBalance(OpeningBalance("wide-user", wideUser, f.quote, Amount(1_000)), f.at)
        funds.rotateEpoch(wideUser, 0, 0)
        val intent = OrderIntent(f.a.marketId, 7, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(300))
        val admitted = assertIs<AdmissionReply.Recorded>(funds.admit(RequestToken(wideUser, 0, 1, 1), intent, f.at))
        assertEquals(AdmissionCode.ACCEPTED, admitted.receipt.code)
        val input = funds.pendingDispatch(f.configuration.stream(f.a.marketId), 1, 1, 1_048_576).entries.single()
        val applied = matching.apply(input)
        assertEquals(MatchingIntakeStatus.APPLIED, applied.status)
        val rejection = requireNotNull(applied.result)
        assertEquals(MatchingOutcome.NOT_EXECUTED, rejection.outcome)
        assertEquals(MatchingNotExecutedReason.RESULT_TOO_LARGE, rejection.reason)
        assertEquals(0L, matching.lastEngineSequence(f.a.marketId))
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, rejection).status)
        f.assertBalance(funds, wideUser, f.quote, 1_000)
    }
}
