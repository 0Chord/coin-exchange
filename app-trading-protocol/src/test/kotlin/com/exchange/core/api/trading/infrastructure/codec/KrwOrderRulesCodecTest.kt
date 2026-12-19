package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketTerminationReason
import com.exchange.core.api.trading.infrastructure.codec.order.OrderDeliveryFrame
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.CompactBatchInput
import com.exchange.core.api.trading.infrastructure.codec.result.CompactOrderOrigins
import com.exchange.core.api.trading.infrastructure.codec.result.CompactResultFormat
import com.exchange.core.api.trading.infrastructure.codec.result.CompactResultRows
import com.exchange.core.api.trading.infrastructure.codec.result.CompactResultRules
import com.exchange.core.api.trading.infrastructure.codec.result.ResultDeliveryFrame
import com.exchange.core.api.trading.infrastructure.codec.result.SparseOrderOrigin
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.reservation.ReservedMarketBuy
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.UnknownFieldSet
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class KrwOrderRulesCodecTest {
    private val market =
        MarketDefinition(
            MarketId("PEPE-KRW"),
            AssetId("PEPE"),
            AssetId("KRW"),
            0,
            marketOrderProtectionBps = 100,
            rules =
                OrderRules.initial(
                    AssetId("KRW"),
                    8,
                    listOf(PriceTickBand(1, 1), PriceTickBand(1_000, 10)),
                    500_000_000_000L,
                    100_000_000_000_000_000L,
                ),
        )
    private val fees = admissionCommand().feePolicySnapshot
    private val context = TradingMarketContext(market, fees, 0)
    private val funds = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val stream = FundsDispatchStream(funds, matching, market.marketId, 1, 1)
    private val results = MatchingResultStream(matching, funds, market.marketId, 1, 1)
    private val minimum = Amount(500_000_000_000)

    @Test
    fun `최초 주문 규칙은 두 전송 형식 모두 원문으로 복원하고 누락된 조각과 중복 필드를 거절한다`() {
        val bands = listOf(PriceTickBand(1, 1), PriceTickBand(1_000, 5))
        val rules = OrderRules.initial(AssetId("KRW"), 8, bands, 300_000_000_000, 900_000_000_000)
        val configured = context.copy(market = market.copy(rules = rules))
        for (version in 1..2) {
            val codec = SplitOrderDeliveryCodec(version)
            val original = dispatch(1).copy(context = configured, inputContractVersion = version)
            val command = SplitOrderDeliveryCommand.Apply(original)
            assertEquals(command, codec.decode(codec.encode(1, command)).command)
            val wire = DispatchMapper(version).dispatch(original)
            val initial = wire.context.initialOrderRules
            val duplicate =
                UnknownFieldSet.Field
                    .newBuilder()
                    .addLengthDelimited(initial)
                    .build()
            val variants =
                listOf(
                    wire.context.toBuilder().setInitialOrderRules(ByteString.EMPTY),
                    wire.context.toBuilder().setInitialOrderRules(initial.substring(1)),
                    wire.context.toBuilder().setInitialOrderRules(initial.concat(initial)),
                    wire.context.toBuilder().mergeUnknownFields(UnknownFieldSet.newBuilder().addField(12, duplicate).build()),
                )
            for (variant in variants) {
                val altered = wire.toBuilder().setContext(variant)
                val message =
                    SplitDeliveryCommand
                        .newBuilder()
                        .setCorrelationId(1)
                        .setApply(altered)
                        .build()
                val frame = OrderDeliveryFrame(version).frame(1, message)
                assertFailsWith<AdmissionMessageException> { codec.decode(frame) }
            }
        }
    }

    @Test
    fun `고정 호가와 최초 정책 전송에서 예약된 필드를 주문과 결과 양쪽 모두 거부한다`() {
        val fixed = context.copy(market = market.copy(rules = OrderRules.fixed(market.priceTick)))
        for (version in 1..2) {
            val codec = SplitOrderDeliveryCodec(version)
            for (settings in listOf(fixed, context)) {
                val original = dispatch(1).copy(inputContractVersion = version, context = settings)
                val command = SplitOrderDeliveryCommand.Apply(original)
                assertEquals(command, codec.decode(codec.encode(1, command)).command)
                val wire = DispatchMapper(version).dispatch(original)
                val field =
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addVarint(1L)
                        .build()
                val unknown = UnknownFieldSet.newBuilder().addField(10, field).build()
                val altered = wire.toBuilder().setContext(wire.context.toBuilder().mergeUnknownFields(unknown))
                val message =
                    SplitDeliveryCommand
                        .newBuilder()
                        .setCorrelationId(1)
                        .setApply(altered)
                        .build()
                val frame = OrderDeliveryFrame(version).frame(1, message)
                assertFailsWith<AdmissionMessageException> { codec.decode(frame) }
                for (suffix in listOf("5001", "508100", "5081808080808080808002")) {
                    val bytes = wire.context.toByteArray() + suffix.hexToByteArray()
                    assertFailsWith<IllegalArgumentException> {
                        OrderDeliveryFrame(version).scanContractFields(bytes, 0, bytes.size, wire.context.descriptorForType)
                    }
                    assertFailsWith<IllegalArgumentException> {
                        ResultDeliveryFrame(version).scan(bytes, 0, bytes.size, wire.context.descriptorForType)
                    }
                }
            }
        }
    }

    @Test
    fun `시장가 종료 사유 5로 잘리는 잘못된 정수 인코딩을 양쪽 계약에서 거절한다`() {
        for (version in 1..2) {
            val frame = ResultDeliveryFrame(version)
            for (code in listOf("8500", "8580808010", "85808080808080808002")) {
                val bytes = "30$code".hexToByteArray()
                assertFailsWith<IllegalArgumentException> {
                    frame.scan(bytes, 0, bytes.size, SplitMarketOrderTerminated.getDescriptor())
                }
            }
        }
    }

    @Test
    fun `시장가 매수 압축 묶음은 마지막 행 예산까지 송수신 양쪽에서 검사한다`() {
        val codec = SplitOrderDeliveryCodec(2)
        val inputs = List(8) { dispatch(it + 1L) }

        fun encode(entries: List<FundsOrderDispatch>) =
            assertNotNull(codec.encodeApplyPrefix(1, entries, 0, 8, 1_344, compactMarketBatch = true)).first

        val bytes = encode(inputs)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4102, header.getShort(6).toInt())
        assertEquals(SplitOrderDeliveryCommand.ApplyBatch(inputs), codec.decode(bytes).command)
        val last = inputs.last()
        val tooSmall = Amount(minimum.value - 1)
        val forged =
            last.copy(
                order = last.order.copy(quoteBudget = tooSmall),
                reservation =
                    last.reservation.copy(order = ReservedMarketBuy(tooSmall), reservedAmount = tooSmall, remainingAmount = tooSmall),
            )
        assertFailsWith<IllegalArgumentException> { encode(inputs.dropLast(1) + forged) }

        val size = CodedOutputStream.computeUInt64SizeNoTag(minimum.value)
        val output = CodedOutputStream.newInstance(bytes, bytes.size - size, size)
        output.writeUInt64NoTag(tooSmall.value)
        output.checkNoSpaceLeft()
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes) }
    }

    @Test
    fun `축약된 별도 시장가 매수 원본도 첫 주문의 정책을 적용한다`() {
        val anchor = dispatch(1)

        fun restore(budget: Amount) =
            SparseOrderOrigin.restore(anchor, 2, UserId("buyer"), Side.BUY, null, null, budget, Amount.ZERO, budget)

        assertEquals(minimum, restore(minimum).order.quoteBudget)
        assertFailsWith<IllegalArgumentException> { restore(Amount(minimum.value - 1)) }
        assertFailsWith<IllegalArgumentException> { restore(Amount(100_000_000_000_000_001)) }
    }

    @Test
    fun `단일 체결 압축 형식은 금액 위반 종료를 거절하고 축약된 maker의 최초 가격과 수량도 검증한다`() {
        val filled = readCompactTrade(minimum.value, SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE)
        assertEquals(2, filled.events.size)
        for (invalidPrice in listOf(499_900_000_000L, 500_000_000_001L)) {
            assertFailsWith<IllegalArgumentException> {
                readCompactTrade(invalidPrice, SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE)
            }
        }
        val reason = MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE
        for (side in Side.entries) {
            assertFalse(CompactResultRules.validCompactTerminationReason(side, reason, 1))
        }
        assertFailsWith<IllegalArgumentException> { CompactResultRules.compactTerminationReason(reason) }
        assertFailsWith<IllegalArgumentException> { readCompactTrade(minimum.value, 5) }
    }

    @Test
    fun `금액 위반은 기준가가 있는 시장가 매도 전량 미체결로만 전송한다`() {
        val codec = SplitResultDeliveryCodec(2)
        val sell = dispatch(1, Side.SELL)
        val terminal =
            MarketOrderTerminated(
                market.marketId,
                1,
                sell.order.orderId,
                sell.order.userId,
                Side.SELL,
                MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE,
                Quantity.ZERO,
                Amount.ZERO,
                Amount.ZERO,
                sell.order.quantity,
                null,
                Price(6_000),
            )

        fun command(event: MarketOrderTerminated): SplitResultDeliveryCommand.Apply {
            val effect = MatchingOrderEffect(sell, sell.order.quantity, sell.order.quantity, MatchingOrderDisposition.MARKET_TERMINATED)
            val result = MatchingResultEnvelope(results, 1, sell, MatchingOutcome.MATCHED, null, 0, 1, listOf(event), listOf(effect))
            return SplitResultDeliveryCommand.Apply(result)
        }

        assertEquals(command(terminal), codec.decode(codec.encode(1, command(terminal))).command)
        for (invalid in listOf(
            terminal.copy(referencePrice = null),
            terminal.copy(referencePrice = Price(minimum.value)),
            terminal.copy(referencePrice = Price(6_001)),
            terminal.copy(reason = MarketOrderTerminationReason.NO_LIQUIDITY),
            terminal.copy(executedQuantity = Quantity(1)),
            terminal.copy(executedQuoteAmount = Amount(1)),
            terminal.copy(actualFee = Amount(1)),
            terminal.copy(remainingQuantity = Quantity.ZERO),
            terminal.copy(side = Side.BUY),
        )) {
            assertFailsWith<IllegalArgumentException> { codec.encode(1, command(invalid)) }
        }
    }

    private fun dispatch(
        sequence: Long,
        side: Side = Side.BUY,
    ): FundsOrderDispatch {
        val id = TradingIdentifiers.order(funds, sequence)
        val user = UserId("taker")
        val quantity = if (side == Side.SELL) Quantity(1) else null
        val budget = if (side == Side.BUY) minimum else null
        val order = OrderAdmissionInput(market.marketId, id, user, side, OrderType.MARKET, TimeInForce.IOC, null, quantity, budget)
        val reservation =
            OrderReservationCalculator(TradingFeeReserveCalculator())
                .open(market, id, user, side, null, quantity, fees, OrderType.MARKET, budget)
        return FundsOrderDispatch(stream, sequence, sequence, sequence, order, reservation, context, inputContractVersion = 2)
    }

    private fun readCompactTrade(
        makerPrice: Long,
        reason: Int,
    ): MatchingResultEnvelope {
        val body = ByteArrayOutputStream()
        val output = CodedOutputStream.newInstance(body)
        // 두 번째 주문이 첫 주문을 체결한다. 매도 원본은 주문 번호 차이, 사용자, 방향, 가격, 수량, 예약액, 수수료 순이다.
        output.writeSInt64NoTag(-1)
        output.writeStringNoTag("maker")
        listOf(2L, makerPrice, 1L, 1L, 0L).forEach(output::writeUInt64NoTag)
        // 매수·매도 원본 참조, 체결 전 수량, 종료 사유, 체결 수량·대금·수수료.
        listOf(1L, 2L, 1L, reason.toLong(), 1L, minimum.value, 0L).forEach(output::writeUInt64NoTag)
        output.flush()
        val input = CompactBatchInput(body.toByteArray(), 0, body.size(), ResultDeliveryFrame(2))
        val origins = CompactOrderOrigins.read(input, CompactResultFormat.MARKET, dispatch(2), 2)
        return CompactResultRows(input, origins, results, CompactResultFormat.MARKET).read(2, 2, 0)
    }
}
