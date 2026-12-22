package com.exchange.core.trading

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class TradingPolicyLifecycleTest {
    private val f = FundsResultTestFixture(300, 500, inputContractVersion = 2, quoteAssetScale = 0)
    private var funds = f.owner()
    private var matching = f.matching()
    private val stream = f.configuration.stream(f.a.marketId)
    private val baseline = PolicyTopology.seed(f.manifest, f.configuration.assignments)
    private val p7 = PolicyValidation.revise(baseline, baseline.copy(version = 7))
    private val first = TradingPolicyChange("1:2", 1, "p7", "", 7, 0, p7)
    private val newTier = "PARTNER"

    private fun second(): TradingPolicyChange {
        val p8 =
            p7.copy(
                version = 8,
                parentVersion = 7,
                tiers = p7.tiers + PolicyTier(newTier, "제휴", true),
                markets =
                    p7.markets.map { market ->
                        market.copy(
                            scheduleVersion = 2,
                            rates =
                                mapOf(
                                    "NORMAL" to MakerTakerFeeRates(FeeRate(300), FeeRate(800)),
                                    newTier to MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO),
                                ),
                            bands = listOf(PriceTickBand(10, 10)),
                            limits = market.limits.map { it.copy(minimumAmount = 3_000, maximumAmount = 100_000) },
                        )
                    },
            )
        return TradingPolicyChange(
            "1:2",
            2,
            "p8",
            PolicyCodec.hash(PolicyCodec.encodeChange(first)),
            7,
            7,
            PolicyValidation.revise(p7, p8),
            listOf(PolicyMemberChange(f.buyer, 0, newTier)),
        )
    }

    private fun activate(
        change: TradingPolicyChange,
        position: Long,
    ) {
        val replies = PolicyTransfer.transfer(change).mapIndexed { index, frame -> funds.policy(frame, position + index) }
        assertEquals(PolicyOutcome.APPLIED, replies.last().decision?.outcome, replies.toString())
        assertEquals(replies.last(), funds.policy(PolicyTransfer.transfer(change).last(), position + 9))
    }

    private fun submit(
        user: UserId,
        n: Long,
        side: Side,
        price: Long,
        quantity: Long,
        revision: Long,
    ): AdmissionReply =
        funds.admit(
            RequestToken(user, 0, 1, n),
            OrderIntent(
                f.a.marketId,
                7,
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(price),
                Quantity(quantity),
                expectedMarketRevision = revision,
                expectedMemberRevision = 0,
            ),
            f.at,
        )

    private fun execute(sequence: Long) {
        val input = funds.pendingDispatch(stream, sequence, 1, 65_536).entries.single()
        val result = f.match(matching, input)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
    }

    private fun restore() {
        val checkpoint = matching.recoveryState()
        matching = ReservedMatchingState(checkpoint.configuration).also { it.restore(checkpoint) }
        funds = f.owner(false).also { it.restoreFundsRecoveryState(funds.fundsRecoveryState(), f.calculator) }
    }

    @Test
    fun `새 호가와 등급 적용 뒤 이전 주문은 원래 가격과 나머지로 체결하고 미달 잔량도 한번만 취소한다`() {
        f.fund(funds, f.buyer, f.quote, 10_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 10)
        funds.rotateEpoch(f.buyer, 0, 0)
        funds.rotateEpoch(f.seller, 0, 0)
        activate(first, 10)
        submit(f.seller, 1, Side.SELL, 1_000, 1, 7)
        execute(1)
        val buy = assertIs<AdmissionReply.Recorded>(submit(f.buyer, 1, Side.BUY, 1_001, 3, 7))
        assertEquals(7L, assertNotNull(buy.receipt.stamp).marketRevision)
        f.assertBalance(funds, f.buyer, f.quote, 6_995, 3_005)
        execute(2)
        f.assertBalance(funds, f.buyer, f.quote, 6_996, 2_004)
        assertEquals(
            500_000L,
            funds
                .fundsRecoveryState()
                .financial.liveOrders
                .single()
                .reservation.feeRemainder.numerator,
        )
        activate(second(), 30)
        restore()
        assertEquals(buy.copy(newlyRecorded = false), submit(f.buyer, 1, Side.BUY, 1_001, 3, 7))
        assertEquals(AdmissionReply.Refused("POLICY_CHANGED"), submit(f.seller, 2, Side.SELL, 1_000, 4, 7))
        val sell = assertIs<AdmissionReply.Recorded>(submit(f.seller, 2, Side.SELL, 1_000, 4, 8))
        assertEquals(AdmissionCode.ACCEPTED, sell.receipt.code)
        restore()
        execute(3)
        f.assertBalance(funds, f.buyer, f.quote, 6_997)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 3)
        f.assertBalance(funds, f.seller, f.quote, 3_001)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 5, 2)
        assertEquals(BigInteger.TWO, funds.fundsRecoveryState().financial.feeRevenueByAsset[f.quote])
        val cancel = CancelIntent(f.a.marketId, assertNotNull(sell.receipt.orderId), 7)
        val token = RequestToken(f.seller, 0, 1, 3)
        val reply = assertIs<CancelReply.Recorded>(funds.admitCancel(token, cancel))
        restore()
        execute(4)
        restore()
        assertEquals(reply.copy(newlyRecorded = false), funds.admitCancel(token, cancel))
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 7)
        f.assertConserved(funds)
    }
}
