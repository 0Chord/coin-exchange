package com.exchange.core.trading

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TradingPolicyExpirationTest {
    private val f = FundsResultTestFixture(300, 500, inputContractVersion = 2, quoteAssetScale = 0)
    private val market = f.a.marketId
    private val stream = f.configuration.stream(market)
    private var funds = f.owner()
    private var matching = f.matching()
    private val seed = PolicyTopology.seed(f.manifest, f.configuration.assignments)
    private val original = PolicyValidation.revise(seed, seed.copy(version = 7))
    private val first = TradingPolicyChange("1:2", 1, "gt7", "", 7, 0, original)

    private fun activate(
        change: TradingPolicyChange,
        position: Long,
    ) {
        val results = PolicyTransfer.transfer(change).mapIndexed { index, frame -> funds.policy(frame, position + index) }
        assertEquals(PolicyOutcome.APPLIED, results.last().decision?.outcome, results.toString())
    }

    private fun immediateOnly(): TradingPolicyChange {
        val markets =
            original.markets.map {
                it.copy(
                    entryStep = 4,
                    bands = listOf(PriceTickBand(10, 10)),
                    scheduleVersion = 2,
                    rates = mapOf("NORMAL" to MakerTakerFeeRates(FeeRate(900), FeeRate(800))),
                    limits =
                        it.limits.map { limit ->
                            limit.copy(minimumAmount = 4_000, maximumAmount = 10_000, allowed = setOf(TimeInForce.IOC))
                        },
                )
            }
        val next = PolicyValidation.revise(original, original.copy(version = 8, parentVersion = 7, markets = markets))
        return TradingPolicyChange("1:2", 2, "ioc8", PolicyCodec.hash(PolicyCodec.encodeChange(first)), 7, 7, next)
    }

    private fun restore() {
        val saved = matching.recoveryState()
        matching = ReservedMatchingState(saved.configuration).also { it.restore(saved) }
        funds = f.owner(false).also { it.restoreFundsRecoveryState(funds.fundsRecoveryState(), f.calculator) }
    }

    private fun execute(sequence: Long) {
        val dispatch = funds.pendingDispatch(stream, sequence, 1, 65_536).entries.single()
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, dispatch)).status)
    }

    @Test
    fun `GTD 중단 뒤에도 기존 주문만 원래 호가와 수수료로 부분 체결하고 복구 후 만료시 한 번 반환한다`() {
        val deadline = f.at.plusSeconds(60)
        f.fund(funds, f.buyer, f.quote, 10_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 4)
        funds.rotateEpoch(f.buyer, 0, 0)
        funds.rotateEpoch(f.seller, 0, 0)
        activate(first, 10)
        val token = RequestToken(f.buyer, 0, 1, 1)
        val intent =
            OrderIntent(
                market,
                7,
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTD,
                Price(1_001),
                Quantity(5),
                expiresAtEpochMillis = deadline.toEpochMilli(),
                expectedMarketRevision = 7,
                expectedMemberRevision = 0,
            )
        val receipt = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at))
        assertEquals(AdmissionCode.ACCEPTED, receipt.receipt.code)
        execute(1)
        activate(immediateOnly(), 30)
        restore()
        val disabled = intent.copy(price = Price(1_000), quantity = Quantity(4), expectedMarketRevision = 8)
        val denied = funds.admit(token.copy(sequence = 2), disabled, f.at)
        assertEquals(AdmissionCode.REJECTED, assertIs<AdmissionReply.Recorded>(denied).receipt.code)
        val cross = disabled.copy(side = Side.SELL, timeInForce = TimeInForce.IOC, expiresAtEpochMillis = null)
        val seller = RequestToken(f.seller, 0, 1, 1)
        val blocked = assertIs<AdmissionReply.Recorded>(funds.admit(seller, cross, f.at))
        assertEquals(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION, blocked.receipt.reason)
        assertEquals(blocked.copy(newlyRecorded = false), funds.admit(seller, cross, f.at, allowLimitIoc = true))
        val fok = cross.copy(timeInForce = TimeInForce.FOK)
        val disallowed = funds.admit(seller.copy(sequence = 2), fok, f.at, allowLimitFok = true)
        assertEquals(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION, assertIs<AdmissionReply.Recorded>(disallowed).receipt.reason)
        val taken = funds.admit(seller.copy(sequence = 3), cross, f.at, allowLimitIoc = true)
        assertEquals(AdmissionCode.ACCEPTED, assertIs<AdmissionReply.Recorded>(taken).receipt.code, taken.toString())
        execute(2)
        assertEquals(Quantity(1), matching.restingOrders(market).single().remainingQuantity)
        f.assertBalance(funds, f.seller, f.quote, 4_001)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 4)
        assertEquals(BigInteger.valueOf(4), funds.fundsRecoveryState().financial.feeRevenueByAsset[f.quote])
        restore()
        assertTrue(matching.expireDue(market, deadline.toEpochMilli() - 1).isEmpty())
        val expired = matching.expireDue(market, deadline.toEpochMilli()).single()
        assertEquals(MatchingOutcome.EXPIRED, expired.outcome)
        assertEquals(Quantity(1), expired.effects.single().beforeQuantity)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, expired, deadline).status)
        restore()
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, expired, deadline.plusMillis(1)).status)
        assertTrue(matching.expireDue(market, deadline.toEpochMilli() + 1).isEmpty())
        assertEquals(receipt.copy(newlyRecorded = false), funds.admit(token, intent, deadline))
        f.assertBalance(funds, f.buyer, f.quote, 5_995)
        f.assertConserved(funds)
    }
}
