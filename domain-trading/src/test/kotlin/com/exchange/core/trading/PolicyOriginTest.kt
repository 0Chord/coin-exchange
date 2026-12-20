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
import com.exchange.core.trading.policy.PolicyContextDecoder
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.policy.PolicyWriter
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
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
        assertFailsWith<CharacterCodingException> {
            PolicyOrigin.bind(context, order.copy(userId = UserId("bad\uD800")), lineage, 9, 5)
        }
        assertEquals(bound, PolicyOrigin.bind(context, order, lineage, 9, 5))
    }

    @Test
    fun `같은 발행본에서 정책 한 항목만 달라도 공통 바이트와 주문 지문을 다시 계산한다`() {
        val original = context(1, true, 50, "VIP", "기본")
        val stamp = requireNotNull(original.stamp)
        val fees = original.feePolicySnapshot
        val revisions =
            listOf(
                stamp.copy(configurationVersion = 2),
                stamp.copy(policyVersion = 3),
                stamp.copy(marketRevision = 2),
                stamp.copy(memberRevision = 3),
                stamp.copy(assigned = false),
                stamp.copy(scheduleId = "추가"),
                stamp.copy(releaseHash = "c".repeat(64)),
                stamp.copy(configurationHash = "d".repeat(64)),
            ).map { original.copy(stamp = it) }
        val alternatives =
            revisions +
                listOf(
                    original.copy(ordinal = 1),
                    original.copy(feePolicySnapshot = fees.copy(scheduleVersion = 4)),
                    original.copy(feePolicySnapshot = fees.copy(feeRates = MakerTakerFeeRates(FeeRate(2), FeeRate(7)))),
                    context(1, true, 50, "NORMAL", "기본"),
                    context(1, false, 50, "VIP", "기본"),
                    context(1, true, 51, "VIP", "기본"),
                    context(32, true, 50, "VIP", "기본"),
                )
        val order =
            OrderAdmissionInput(
                original.market.marketId,
                OrderId("주문-1"),
                UserId("회원"),
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(1000),
                Quantity(10),
            )
        val bound = PolicyOrigin.bind(original, order, lineage, 5, 3)
        for (changed in alternatives) {
            val expected =
                PolicyWriter()
                    .apply {
                        int(0x43545801)
                        context(changed)
                    }.bytes()
            val bytes = PolicyCodec.encodeContext(changed)
            assertContentEquals(expected, bytes)
            bytes.fill(0)
            assertContentEquals(expected, PolicyCodec.encodeContext(changed))
            val forged = changed.copy(stamp = requireNotNull(changed.stamp).copy(termsHash = requireNotNull(bound.stamp).termsHash))
            assertFailsWith<IllegalArgumentException> { PolicyOrigin.requireBound(forged, order, lineage, 5, 3) }
            PolicyOrigin.requireBound(bound, order, lineage, 5, 3)
        }
    }

    @Test
    fun `긴 주문과 짧은 주문을 여러 스레드에서 번갈아 계산해도 개별 지문을 보존한다`() {
        val policy = context(32, true, 50, "VIP", "기본")
        val orders =
            List(8) { index ->
                OrderAdmissionInput(
                    policy.market.marketId,
                    OrderId("주문-$index"),
                    UserId("가".repeat(if (index % 2 == 0) 200 else 1)),
                    Side.SELL,
                    OrderType.MARKET,
                    TimeInForce.IOC,
                    null,
                    Quantity(10),
                )
            }
        val expected = orders.mapIndexed { i, order -> PolicyOrigin.bind(policy, order, lineage, i + 1L, 1) }
        Executors.newFixedThreadPool(4).use { pool ->
            val tasks =
                List(4) { worker ->
                    pool.submit {
                        repeat(100) {
                            val i = (it + worker) % orders.size
                            val actual = PolicyOrigin.bind(policy, orders[i], lineage, i + 1L, 1)
                            assertEquals(expected[i], PolicyCodec.decodeContext(PolicyCodec.encodeContext(actual)))
                            PolicyOrigin.requireBound(actual, orders[i], lineage, i + 1L, 1)
                        }
                    }
                }
            tasks.forEach { it.get() }
        }
    }

    @Test
    fun `최초 정책은 256바이트 자산 ID와 32개 구간까지 복원하며 한도 밖의 ID는 기록하지 않는다`() {
        val quote = String(Character.toChars(0x10000)).repeat(64)
        val bands = (1L..32L).map { PriceTickBand(it, 1) }
        val rules = OrderRules.initial(AssetId(quote), 8, bands, 1, Long.MAX_VALUE)
        val bytes = PolicyCodec.encodeInitialRules(rules)
        assertEquals(800, bytes.size)
        assertEquals(PolicyCodec.MAX_INITIAL_RULE_BYTES, bytes.size)
        assertEquals(PolicyCodec.initialRuleSize(rules), bytes.size)
        assertEquals(rules, PolicyCodec.decodeInitialRules(bytes))
        val oversized = OrderRules.initial(AssetId(quote + "a"), 8, bands.take(1), 1, 100)
        assertFailsWith<IllegalArgumentException> { PolicyCodec.encodeInitialRules(oversized) }
        assertFailsWith<IllegalArgumentException> { PolicyCodec.decodeInitialRules(bytes + 0.toByte()) }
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

    @Test
    fun `ASCII와 다국어 요율표의 길이와 지문을 보존하고 잘못된 UTF-8은 거절한다`() {
        for (name in listOf("SPOT", "한글-😀", "A\uFFFD")) {
            val original = context(2, true, 50, "VIP", name)
            val bytes = PolicyCodec.encodeContext(original)
            val decoded = PolicyCodec.decodeContext(bytes)
            assertEquals(original, decoded)
            assertEquals(bytes.size, PolicyCodec.contextSize(decoded))
            val scheduleOffset = bytes.size - 3 * 32 - name.toByteArray().size
            bytes[scheduleOffset] = 0xff.toByte()
            assertFailsWith<IllegalArgumentException> { PolicyCodec.decodeContext(bytes) }
            assertFailsWith<IllegalArgumentException> { PolicyCodec.decodeContext(PolicyCodec.encodeContext(original) + 0) }
        }
        assertFailsWith<CharacterCodingException> { PolicyCodec.encodeContext(context(1, false, null, "VIP", "X\uD800")) }
    }

    @Test
    fun `어디서 잘린 정책이든 승인하지 않는다`() {
        val bytes = PolicyCodec.encodeContext(context(2, true, 50, "VIP", "기본"))
        for (length in bytes.indices) {
            assertFailsWith<IllegalArgumentException>("length $length") { PolicyCodec.decodeContext(bytes.copyOf(length)) }
        }
    }

    @Test
    fun `같은 버전의 여러 정책과 개별 주문 지문을 섞어 읽어도 입력 배열을 붙잡지 않는다`() {
        val decoder = PolicyContextDecoder()
        val first = context(1, true, null, "VIP", "기본")
        val second = context(1, true, null, "VIP", "추가")
        val third = context(32, false, 20, "VIP", "기본")
        val reused = PolicyCodec.encodeContext(first)
        assertEquals(first, decoder.decode(reused))
        PolicyCodec.encodeContext(second).copyInto(reused)
        assertEquals(second, decoder.decode(reused))

        for ((index, template) in listOf(first, second, third, first, third, second).withIndex()) {
            val stamp = requireNotNull(template.stamp).copy(termsHash = index.toString().repeat(64))
            val order = template.copy(stamp = stamp)
            val bytes = PolicyCodec.encodeContext(order)
            assertEquals(order, decoder.decode(bytes))
            assertEquals(PolicyCodec.decodeContext(bytes), decoder.decode(bytes))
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
