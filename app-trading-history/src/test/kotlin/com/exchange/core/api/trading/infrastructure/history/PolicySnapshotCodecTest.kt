package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsSnapshotProjection
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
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
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.policy.PolicyMember
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.policy.PolicyPreparation
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.TradingInboxChannelSnapshot
import com.exchange.core.trading.request.inbox.TradingInboxEntrySnapshot
import com.exchange.core.trading.request.inbox.TradingInboxSnapshot
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PolicySnapshotCodecTest {
    private val market = MarketDefinition(MarketId("A-B"), AssetId("A"), AssetId("B"), 0)
    private val fees = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO))
    private val static = TradingMarketContext(market, fees, 0)
    private val funds = ClusterLineage(1, 2)
    private val hash = "a".repeat(64)
    private val manifest = TradingClusterManifest(funds, "test", hash, hash, 1, listOf(static), TradingResourceLimits())
    private val stream = FundsDispatchStream(funds, ClusterLineage(3, 4), market.marketId, 1, 1)
    private val user = UserId("buyer")
    private val id: OrderId = TradingIdentifiers.order(funds, 1L)
    private val price = Price(100)
    private val quantity = Quantity(4)
    private val order: OrderAdmissionInput =
        OrderAdmissionInput(market.marketId, id, user, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, price, quantity)
    private val rules = OrderRules(listOf(PriceTickBand(1, 1), PriceTickBand(100, 10)), 100, 10_000)
    private val tier = FeeTier.of("FREQUENT")
    private val stamp = PolicyStamp(1, 3, 2, 1, tier.name, true, "A", hash, hash, hash)
    private val applied =
        PolicyOrigin.bind(
            TradingMarketContext(market.copy(entryStep = 2, rules = rules), fees.copy(feeTier = tier), 0, stamp),
            order,
            funds,
            1,
            1,
        )
    private val reservation =
        OrderReservationCalculator(TradingFeeReserveCalculator())
            .open(applied.market, id, user, Side.BUY, price, quantity, applied.feePolicySnapshot)
    private val pending = PolicyPreparation(3, "request", hash, hash, 9, listOf("YWJj", null), false)
    private val snapshot = PolicySnapshot(null, listOf(PolicyMember(user, 2, null)), null, pending, 14, 0)

    @Test
    fun `금융 투영과 스냅샷은 요청과 미결 주문의 접수 조건과 기본 복귀 및 수신 중인 조각을 유지한다`() {
        val codec = BoundedTradingStateCodec()
        val state = state(snapshot)
        val financial = FundsSnapshotProjection.fundingProjection(state)
        val bytes = ByteArrayOutputStream()
        codec.write(FundsSnapshotProjection.financialProjection(financial), 20, bytes)
        val saved = bytes.toByteArray()
        assertEquals(6, ByteBuffer.wrap(saved).getInt(4))
        val decoded = FundsSnapshotProjection.fundingProjection(codec.read(saved.inputStream(), manifest, 20))
        assertEquals(snapshot, decoded.policySnapshot)
        assertEquals(financial.inbox, decoded.inbox)
        assertEquals(financial.liveOrders, decoded.liveOrders)
        assertFailsWith<IllegalArgumentException> { codec.write(state(null), 20, ByteArrayOutputStream()) }
        assertFailsWith<IllegalArgumentException> { codec.write(state(snapshot, stamp), 20, ByteArrayOutputStream()) }
        val corrupted = saved.copyOf()
        corrupted[20 + codec.encodeManifest(manifest).size + 12] = 127
        assertFailsWith<IllegalArgumentException> { codec.read(corrupted.inputStream(), manifest, 20) }
    }

    @Test
    fun `전달 대기 중인 신규와 취소는 동일한 최초 조건을 사용하고 구조가 다른 마켓을 거부한다`() {
        val codec = MatchingResultSnapshotCodec()
        val input = FundsOrderDispatch(stream, 1, 1, 1, order, reservation, applied, inputContractVersion = 2)
        val cancel = FundsCancelDispatch(TradingIdentifiers.cancel(funds, 1), RequestToken(user, 0, 1, 2), 1, 1)
        for (entry in listOf(input, input.copy(dispatchSequence = 2, cancel = cancel))) {
            val bytes = ByteArrayOutputStream()
            codec.writeDispatch(DataOutputStream(bytes), entry, 2)

            fun read(context: TradingMarketContext) =
                codec.readDispatch(DataInputStream(bytes.toByteArray().inputStream()), { stream }, { context }, 2)
            assertEquals(entry, read(static))
            assertFailsWith<IllegalArgumentException> { read(static.copy(ordinal = 1)) }
            assertFailsWith<IllegalArgumentException> { read(static.copy(market = market.copy(quantityStep = 2))) }
        }
    }

    @Test
    fun `신규 등급 예약의 헤더가 구형으로 손상되면 복구를 중단한다`() {
        val codec = TradingHistoryCodec(64 * 1024)
        val bytes = codec.encodeReservation(reservation)
        assertEquals(reservation, codec.decodeReservation(bytes))
        ByteBuffer.wrap(bytes).putInt(4, 2)
        assertFailsWith<IllegalStateException> { codec.decodeReservation(bytes) }
    }

    private fun state(
        policy: PolicySnapshot?,
        receiptStamp: PolicyStamp? = applied.stamp,
    ): TradingRecoveryState {
        val intent =
            OrderIntent(
                market.marketId,
                1,
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                price,
                quantity,
                expectedMarketRevision = 2,
                expectedMemberRevision = 1,
            )
        val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, id, 1, 1, stamp = receiptStamp)
        val entry = TradingInboxEntrySnapshot(1, intent, receipt, applied)
        val channel = TradingInboxChannelSnapshot(user, 0, 1, 0, 1, listOf(entry))
        return TradingRecoveryState(
            manifest,
            TradingLifecycle.RUNNING,
            emptyList(),
            emptyMap(),
            emptyList(),
            emptyList(),
            listOf(user),
            listOf(TradingLiveOrderSnapshot(1, 1, order, reservation, LiveOrderPhase.PENDING, applied)),
            listOf(TradingMarketProgressSnapshot(market.marketId, 1, 0, listOf(1))),
            MatchingCheckpoint(emptyList()),
            TradingInboxSnapshot(listOf(channel)),
            1,
            0,
            0,
            policySnapshot = policy,
        )
    }
}
