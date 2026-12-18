package com.exchange.core.trading

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PolicyOriginTest {
    private val lineage = ClusterLineage(1, 2)

    @Test
    fun `접수 당시만의 주문과 정책을 묶는 지문은 기존 바이트 순서를 유지한다`() {
        val context = context(1, false, null, "VIP", "한글")
        val order =
            OrderAdmissionInput(
                context.market.marketId,
                OrderId("order"),
                UserId("user"),
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTD,
                Price(1000),
                Quantity(10),
                expiresAtEpochMillis = 123456,
            )
        val bound = PolicyOrigin.bind(context, order, lineage, 9, 5)
        assertEquals("7603fb16b9f1c34c968c4f710c7b9d3a5042510d59765e000426f692fd5d1d31", bound.stamp?.termsHash)
        PolicyOrigin.requireBound(bound, order, lineage, 9, 5)
        assertFailsWith<IllegalArgumentException> { PolicyOrigin.requireBound(bound, order.copy(price = Price(999)), lineage, 9, 5) }
        assertFailsWith<IllegalArgumentException> { PolicyOrigin.requireBound(bound, order, lineage, 9, 4) }
    }

    @Test
    fun `전달 용량은 다른 호가표와 회원 등급에서도 실제 정책 인코딩 크기와 같다`() {
        for (bands in listOf(1, 32)) {
            for (limits in listOf(true, false)) {
                for (protection in listOf(null, 0, 9_999)) {
                    val context = context(bands, limits, protection, "A".repeat(64), "요율".repeat(10))
                    val bytes = PolicyCodec.encodeContext(context)
                    assertEquals(bytes.size, PolicyCodec.contextSize(context))
                    assertEquals(context, PolicyCodec.decodeContext(bytes))
                }
            }
        }
    }

    private fun context(
        bands: Int,
        limits: Boolean,
        protection: Int?,
        tier: String,
        schedule: String,
    ): TradingMarketContext {
        val rules =
            OrderRules(
                List(bands) { PriceTickBand(it + 1L, 1) },
                if (limits) 1L else null,
                if (limits) Long.MAX_VALUE else null,
            )
        return TradingMarketContext(
            MarketDefinition(MarketId("자산-KRW"), AssetId("자산"), AssetId("KRW"), 0, marketOrderProtectionBps = protection, rules = rules),
            TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.of(tier), 3, MakerTakerFeeRates(FeeRate(5), FeeRate(15))),
            0,
            PolicyStamp(1, 2, 1, 2, tier, true, schedule, "a".repeat(64), "b".repeat(64), "0".repeat(64)),
        )
    }
}
