package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.CRC32C
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarketOrderCodecTest {
    private val funds = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val market = MarketDefinition(MarketId("X-Q"), AssetId("X"), AssetId("Q"), 0, marketOrderProtectionBps = 1_000)
    private val policy = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate(0), FeeRate(10_000)))
    private val context = TradingMarketContext(market, policy, 0)
    private val stream = FundsDispatchStream(funds, matching, market.marketId, 1, 1)

    @Test
    fun `시장가 원본 정책과 미실행 종료는 wire와 snapshot에서 같은 값으로 복원된다`() {
        for (side in listOf(Side.BUY, Side.SELL)) {
            val result = emptyResult(side)
            val orderCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
            val delivery = SplitOrderDeliveryCommand.Apply(result.input)
            assertEquals(SplitOrderDeliveryEnvelope(1, delivery), orderCodec.decode(orderCodec.encode(1, delivery)))
            val resultCodec = SplitResultDeliveryCodec(inputContractVersion = 2)
            val command = SplitResultDeliveryCommand.Apply(result)
            val encoded = resultCodec.encode(2, command)
            assertEquals(SplitResultDeliveryEnvelope(2, command), resultCodec.decode(encoded))
            assertTrue(encoded.size <= SplitResultDeliveryCodec.maximumResultFrameBytes(result.canonicalBytes, result.eventCount, 2))

            val snapshots = MatchingResultSnapshotCodec()
            val bytes = ByteArrayOutputStream()
            snapshots.writeResult(DataOutputStream(bytes), result, 2)
            val restored = snapshots.readResult(DataInputStream(ByteArrayInputStream(bytes.toByteArray())), stream, context, 10, 2)
            assertEquals(result, restored)
            val history = TradingHistoryCodec(64 * 1_024)
            assertEquals(result.input.reservation, history.decodeReservation(history.encodeReservation(result.input.reservation)))
        }
    }

    @Test
    fun `보호 설정은 manifest 지문에 포함되고 기존 미설정 마켓은 비활성으로 복원된다`() {
        val codec = BoundedTradingStateCodec()
        for (definition in listOf(market, market.copy(marketOrderProtectionBps = null))) {
            val manifest =
                TradingClusterManifest(
                    funds,
                    "market-orders",
                    "a".repeat(64),
                    "b".repeat(64),
                    1,
                    listOf(context.copy(market = definition)),
                    TradingResourceLimits(),
                )
            assertEquals(manifest, codec.decodeManifest(codec.encodeManifest(manifest)))
        }
    }

    @Test
    fun `기존 v1 지정가 예약 기록은 시장가 필드를 주입하지 않고 읽는다`() {
        val orderId = TradingIdentifiers.order(funds, 1)
        val expected =
            OrderReservation.restore(
                market.marketId,
                orderId,
                UserId("user"),
                Side.BUY,
                market.quoteAssetId,
                Price(100),
                Quantity(1),
                Quantity(1),
                Amount(101),
                Amount(101),
                policy,
                Amount(1),
                Amount(1),
                OrderReservationStatus.ACTIVE,
            )
        val bodyBytes = ByteArrayOutputStream()
        DataOutputStream(bodyBytes).use { body ->
            fun text(value: String) {
                body.writeInt(value.length)
                value.forEach { body.writeChar(it.code) }
            }
            text(market.marketId.value)
            text(orderId.value)
            text("user")
            text("BUY")
            text("Q")
            listOf(100L, 1L, 1L, 101L, 101L).forEach(body::writeLong)
            text("SPOT")
            text("NORMAL")
            listOf(1L, 0L, 10_000L, 1L, 1L).forEach(body::writeLong)
            text("ACTIVE")
            body.writeLong(0)
            body.writeBoolean(false)
        }
        val payload = bodyBytes.toByteArray()
        val framed = ByteArrayOutputStream()
        DataOutputStream(framed).use { output ->
            output.writeInt(0x54484831)
            output.writeInt(1)
            output.writeInt(5)
            output.writeInt(payload.size)
            output.write(payload)
            val checksum = CRC32C()
            checksum.update(payload)
            output.writeInt(checksum.value.toInt())
        }
        assertEquals(expected, TradingHistoryCodec(64 * 1_024).decodeReservation(framed.toByteArray()))
    }

    private fun emptyResult(side: Side): MatchingResultEnvelope {
        val quantity = if (side == Side.SELL) Quantity(3) else null
        val budget = if (side == Side.BUY) Amount(300) else null
        val order =
            OrderAdmissionInput(
                market.marketId,
                TradingIdentifiers.order(funds, 1),
                UserId("user"),
                side,
                OrderType.MARKET,
                TimeInForce.IOC,
                null,
                quantity,
                budget,
            )
        val reserved = budget ?: Amount(3)
        val reservation =
            OrderReservation.restore(
                market.marketId,
                order.orderId,
                order.userId,
                side,
                if (side == Side.BUY) market.quoteAssetId else market.baseAssetId,
                null,
                quantity,
                quantity,
                reserved,
                reserved,
                policy,
                Amount.ZERO,
                Amount.ZERO,
                OrderReservationStatus.ACTIVE,
                orderType = OrderType.MARKET,
                quoteBudget = budget,
            )
        val input = FundsOrderDispatch(stream, 1, 1, 1, order, reservation, context, inputContractVersion = 2)
        val terminated =
            MarketOrderTerminated(
                market.marketId,
                1,
                order.orderId,
                order.userId,
                side,
                MarketOrderTerminationReason.NO_LIQUIDITY,
                Quantity.ZERO,
                Amount.ZERO,
                Amount.ZERO,
                quantity,
                budget,
                null,
            )
        return MatchingResultEnvelope(
            MatchingResultStream(matching, funds, market.marketId, 1, 1),
            1,
            input,
            MatchingOutcome.MATCHED,
            null,
            0,
            1,
            listOf(terminated),
            listOf(MatchingOrderEffect(input, quantity, quantity, MatchingOrderDisposition.MARKET_TERMINATED)),
        )
    }
}
