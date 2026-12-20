package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingOutcome
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResult
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.order.OrderDeliveryFrame
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.ResultDeliveryFrame
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.google.protobuf.ByteString
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublishedPolicyCodecTest {
    private val orders = SplitOrderDeliveryCodec(2)
    private val funds = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val market = MarketDefinition(MarketId("A-B"), AssetId("A"), AssetId("B"), 0)
    private val dispatchStream = FundsDispatchStream(funds, matching, market.marketId, 1, 1)
    private val resultStream = MatchingResultStream(matching, funds, market.marketId, 1, 1)
    private val quantity = Quantity(4)

    @Test
    fun `신규 승인 결과는 발행된 주문 원문을 한 번만 보내고 상대 주문의 원문을 보존한다`() {
        val command = SplitResultDeliveryCommand.Apply(trade(1))
        val codec = SplitResultDeliveryCodec(2)
        val encoded = codec.encode(1, command)
        val result = extract(encoded)
        val taker = result.getEffects(0)
        assertTrue(taker.hasInputOrigin() && taker.inputOrigin && !taker.hasOrigin())
        assertTrue(result.getEffects(1).hasOrigin() && !result.getEffects(1).hasInputOrigin())
        val old = result.toBuilder().setEffects(0, taker.toBuilder().clearInputOrigin().setOrigin(result.input))
        val expanded = frame(old)
        assertTrue(expanded.size > encoded.size + result.input.serializedSize - 2)
        assertEquals(command, codec.decode(encoded).command)
        assertEquals(command, codec.decode(expanded).command)
    }

    @Test
    fun `중복 또는 빈 주문 참조와 상대 주문의 원문 대체는 거절한다`() {
        val codec = SplitResultDeliveryCodec(2)
        val result = extract(codec.encode(1, SplitResultDeliveryCommand.Apply(trade(1))))
        val first = result.getEffects(0)
        val second = result.getEffects(1)
        val legacy = extract(codec.encode(1, SplitResultDeliveryCommand.Apply(trade(2, 0))))
        assertTrue(legacy.effectsList.all { it.hasOrigin() && !it.hasInputOrigin() })
        val damaged =
            listOf(
                result.toBuilder().setEffects(0, first.toBuilder().setOrigin(result.input)),
                result.toBuilder().setEffects(0, first.toBuilder().clearInputOrigin()),
                result.toBuilder().setEffects(0, first.toBuilder().setInputOrigin(false)),
                result.toBuilder().setEffects(1, second.toBuilder().clearOrigin().setInputOrigin(true)),
                result.toBuilder().setEffects(1, second.toBuilder().setOrigin(result.input)),
                result.toBuilder().setEffects(0, first.toBuilder().clearInputOrigin().setOrigin(second.origin)),
                result.toBuilder().setOutcome(SplitMatchingOutcome.SPLIT_EXPIRED),
                result.toBuilder().setOutcome(SplitMatchingOutcome.SPLIT_CANCELLED),
                legacy.toBuilder().setEffects(
                    0,
                    legacy
                        .getEffects(0)
                        .toBuilder()
                        .clearOrigin()
                        .setInputOrigin(true),
                ),
            )
        for (wire in damaged) assertFailsWith<AdmissionMessageException> { codec.decode(frame(wire)) }
    }

    private fun extract(encoded: ByteArray): SplitMatchingResult =
        SplitResultCommand.parseFrom(encoded.copyOfRange(SplitResultDeliveryCodec.HEADER_BYTES, encoded.size)).apply

    private fun frame(wire: SplitMatchingResult.Builder): ByteArray =
        ResultDeliveryFrame(2).frame(
            1,
            SplitResultCommand
                .newBuilder()
                .setCorrelationId(1)
                .setApply(wire)
                .build(),
        )

    @Test
    fun `압축 입력에서 기존 주문과 다른 등급과 발행본의 원문을 복원하고 비압축 길이를 제한한다`() {
        val inputs = List(16) { index -> dispatch(index + 1L, Side.SELL, index % 3L) }
        val batch = SplitOrderDeliveryCommand.ApplyBatch(inputs)
        val plain = orders.encode(1, batch)
        val (compressed, count) =
            assertNotNull(orders.encodeApplyPrefix(1, inputs, 0, inputs.size, plain.size, compressBatch = true, compactLimitBatch = true))
        assertEquals(inputs.size, count)
        assertTrue(compressed.size < plain.size)
        assertEquals(batch, orders.decode(compressed).command)
        assertEquals(batch, orders.decode(plain).command)
        val limited = assertNotNull(orders.encodeApplyPrefix(1, inputs, 0, inputs.size, plain.size - 1, compressBatch = true))
        assertEquals(inputs.lastIndex, limited.second)
        assertEquals(SplitOrderDeliveryCommand.ApplyBatch(inputs.dropLast(1)), orders.decode(limited.first).command)
    }

    @Test
    fun `단건과 여덟 건 미만은 기다리지 않고 일반 형식으로 보낸다`() {
        val inputs = List(7) { dispatch(it + 1L, Side.BUY, 1) }
        for (size in 1..7) {
            val batch = inputs.take(size)
            val (frame, count) = prefix(batch)
            val command = if (size == 1) SplitOrderDeliveryCommand.Apply(inputs.first()) else SplitOrderDeliveryCommand.ApplyBatch(batch)
            assertEquals(size, count)
            assertEquals(command, orders.decode(frame).command)
            assertTrue(orders.encode(1, command).contentEquals(frame))
        }
    }

    @Test
    fun `같은 정책의 지정가는 각 주문의 지문과 독립된 접수 순번을 보존한다`() {
        for (side in Side.entries) {
            val inputs =
                List(64) {
                    val original = dispatch(100L + 2 * it, side, 1)
                    val context = PolicyOrigin.bind(original.context, original.order, funds, original.admissionSequence, it + 1L)
                    original.copy(dispatchSequence = it + 11L, marketAdmissionSequence = it + 1L, context = context)
                }
            val (frame, count) = prefix(inputs)
            assertEquals(64, count)
            val header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x4302, header.getShort(6).toInt())
            val padded = byteArrayOf(9) + frame + byteArrayOf(7)
            assertEquals(SplitOrderDeliveryCommand.ApplyBatch(inputs), orders.decode(padded, 1, frame.size).command)
            assertEquals(63, prefix(inputs, frame.size - 1).second)
            assertEquals(64, prefix(inputs, frame.size).second)
            assertNull(orders.encodeApplyPrefix(1, inputs, 0, 64, 1, compactLimitBatch = true))
            val legacy = assertNotNull(orders.encodeApplyPrefix(1, inputs, 0, 64, 32_768))
            assertTrue(frame.size < legacy.first.size)
            assertEquals(SplitOrderDeliveryCommand.ApplyBatch(inputs.take(legacy.second)), orders.decode(legacy.first).command)
        }
    }

    @Test
    fun `등급과 발행본이 교차해도 뒤의 주문을 앞당기지 않고 승인 당시 원문을 복원한다`() {
        val inputs =
            List(24) { index ->
                val version = if (index in 9..12) index % 3L else 1L
                val input = dispatch(index + 1L, Side.SELL, version)
                if (index != 8) return@List input
                val stamp = assertNotNull(input.context.stamp).copy(memberRevision = 3)
                val context = input.context.copy(stamp = stamp)
                input.copy(context = PolicyOrigin.bind(context, input.order, funds, input.admissionSequence, input.marketAdmissionSequence))
            }
        val (first, count) = prefix(inputs)
        assertEquals(8, count)
        val next = assertNotNull(orders.encodeApplyPrefix(2, inputs, count, 64, 32_768, compressBatch = true, compactLimitBatch = true))
        val firstOrders = (orders.decode(first).command as SplitOrderDeliveryCommand.ApplyBatch).inputs
        val remaining = (orders.decode(next.first).command as SplitOrderDeliveryCommand.ApplyBatch).inputs
        assertEquals(inputs, firstOrders + remaining)
    }

    @Test
    fun `주문 지문을 바꾸거나 누락하거나 이전 형식의 헤더를 쓰면 묶음을 거절한다`() {
        val inputs = List(8) { dispatch(it + 1L, Side.BUY, 1) }
        val (frame, _) = prefix(inputs)
        val invalid = inputs.last().copy(context = inputs.first().context)
        assertFailsWith<IllegalArgumentException> { prefix(inputs.dropLast(1) + invalid) }
        val wrongHash = HexFormat.of().parseHex(assertNotNull(inputs.first().context.stamp).termsHash)
        val damaged = frame.copyOf().also { wrongHash.copyInto(it, it.size - wrongHash.size) }
        val old = frame.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 0x4202) }
        val short = frame.copyOf(frame.size - 1)
        ByteBuffer.wrap(short).order(ByteOrder.LITTLE_ENDIAN).putShort(0, (short.size - 8).toShort())
        for (bytes in listOf(damaged, old, short)) {
            assertFailsWith<AdmissionMessageException> { orders.decode(bytes) }
        }
        assertEquals(SplitOrderDeliveryCommand.ApplyBatch(inputs), orders.decode(frame).command)
    }

    private fun prefix(
        inputs: List<FundsOrderDispatch>,
        budget: Int = SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES,
    ) = assertNotNull(orders.encodeApplyPrefix(1, inputs, 0, inputs.size, budget, compactLimitBatch = true))

    @Test
    fun `접수 원본을 바꾸거나 정적 설정과 섞으면 주문을 거부한다`() {
        val mapper = DispatchMapper(2)
        val first = dispatch(1, Side.BUY, 2)
        val second = dispatch(2, Side.BUY, 2)
        val wire = mapper.dispatch(first)
        assertEquals("PARTNER_2", wire.reservation.feePolicy.tierId)
        assertFailsWith<IllegalArgumentException> { mapper.dispatch(first.copy(context = second.context)) }
        assertFailsWith<IllegalArgumentException> { mapper.dispatch(first.copy(context = first.context.copy(stamp = null))) }
        val forged =
            listOf(
                mapper.dispatch(second).context,
                wire.context
                    .toBuilder()
                    .setPriceTick(1)
                    .build(),
                wire.context
                    .toBuilder()
                    .setPolicyContext(wire.context.policyContext.substring(1))
                    .build(),
            )
        for (context in forged) {
            val body =
                SplitDeliveryCommand
                    .newBuilder()
                    .setCorrelationId(1)
                    .setApply(wire.toBuilder().setContext(context))
                    .build()
            assertFailsWith<AdmissionMessageException> { orders.decode(OrderDeliveryFrame(2).frame(1, body)) }
        }
    }

    @Test
    fun `호가표와 등급이 다른 양쪽 체결 원본을 일반과 LZ4 결과 배치에 보존한다`() {
        val results = List(32) { index -> trade(index.toLong() + 1) }
        val codec = SplitResultDeliveryCodec(2, batchCompressionEnabled = true)
        val batch = SplitResultDeliveryCommand.ApplyBatch(results)
        assertNull(codec.tryEncodeCompactBatch(1, results, 32_768, allowCompactGtc32 = true))
        val plain = SplitResultDeliveryCodec(2).encode(1, batch)
        val compressed = codec.encode(1, batch)
        assertTrue(compressed.size < plain.size)
        assertEquals(batch, codec.decode(plain).command)
        assertEquals(batch, codec.decode(compressed).command)
        val single = results.first()
        val encoded = codec.encode(1, SplitResultDeliveryCommand.Apply(single))
        assertTrue(encoded.size <= SplitResultDeliveryCodec.maximumResultFrameBytes(single.canonicalBytes, 1, 2))
    }

    @Test
    fun `같은 정책으로 부분 체결한 GTC 묶음도 양쪽 지문과 원래 순번을 유지한다`() {
        val codec = SplitResultDeliveryCodec(2, batchCompressionEnabled = true)
        for (count in listOf(32, 64, 96)) {
            for (gap in listOf(0L, 5L)) {
                val results = policyFills(count, gap)
                val encoded = assertNotNull(codec.tryEncodeCompactBatch(7, results, 65_536, allowCompactGtc32 = true))
                val expected = SplitResultDeliveryCommand.ApplyBatch(results)
                val offset = byteArrayOf(1, 2, 3) + encoded + 0.toByte()
                assertEquals(expected, SplitResultDeliveryCodec(2).decode(offset, 3, encoded.size).command)
                val flags = header(encoded).getShort(6).toInt()
                assertEquals(if (gap == 0L) 0 else 32, flags and 32)
                assertEquals(if (count == 32) 24 else 22, flags and 30)
                assertNull(codec.tryEncodeCompactBatch(7, results, encoded.size - 1, allowCompactGtc32 = true))
                if (count == 32) {
                    assertNull(codec.tryEncodeCompactBatch(7, results, 65_536))
                    assertFailsWith<AdmissionMessageException> { codec.decode(encoded, allowCompactGtc32 = false) }
                }
                if (count <= 64) assertTrue(encoded.size < codec.encode(7, expected).size)
            }
        }
    }

    @Test
    fun `희소 원문의 maker와 taker 지문을 훼손하거나 바꿔도 체결 결과를 거부한다`() {
        val codec = SplitResultDeliveryCodec(2)
        val results = policyFills(64)
        val encoded = assertNotNull(codec.tryEncodeCompactBatch(1, results, 65_536))
        val plain = uncompressed(encoded)
        assertEquals(SplitResultDeliveryCommand.ApplyBatch(results), codec.decode(plain).command)
        val maker = results[0].effects[1].origin
        val hashes =
            listOf(maker, results[1].input, results.last().input).map {
                val stamp = assertNotNull(it.context.stamp)
                HexFormat.of().parseHex(stamp.termsHash)
            }
        for ((i, hash) in hashes.withIndex()) {
            val start = (0..plain.size - hash.size).single { java.util.Arrays.equals(plain, it, it + hash.size, hash, 0, hash.size) }
            val changed = plain.copyOf()
            hashes[(i + 1) % hashes.size].copyInto(changed, start)
            assertFailsWith<AdmissionMessageException> { codec.decode(changed) }
        }
        val previous = plain.copyOf()
        header(previous).putShort(6, 10)
        assertFailsWith<AdmissionMessageException> { codec.decode(previous) }
        for (malformed in listOf(plain.copyOf(plain.size - 1), plain + 0.toByte())) {
            header(malformed).putInt(8, malformed.size - 12)
            assertFailsWith<AdmissionMessageException> { codec.decode(malformed) }
        }
        val damaged = maker.copy(context = maker.context.copy(stamp = assertNotNull(maker.context.stamp).copy(termsHash = "0".repeat(64))))
        assertFailsWith<IllegalArgumentException> { codec.tryEncodeCompactBatch(1, policyFills(64, maker = damaged), 65_536) }
    }

    private fun header(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun uncompressed(encoded: ByteArray): ByteArray {
        val header = header(encoded)
        if (header.getShort(6).toInt() == 22) return encoded
        assertEquals(23, header.getShort(6).toInt())
        val size = header.getInt(12)
        val plain = encoded.copyOf(12 + size)
        SplitBatchCompression.decompress(encoded, 16, encoded.size - 16, plain, 12, size)
        header(plain).putShort(6, 22).putInt(8, size)
        return plain
    }

    private fun policyFills(
        count: Int,
        gap: Long = 0,
        maker: FundsOrderDispatch = dispatch(1, Side.SELL, 2, Quantity(quantity.value * (count + 1))),
    ): List<MatchingResultEnvelope> =
        List(count) { index ->
            val sequence = index + 2L
            val taker = dispatch(sequence, Side.BUY, 2)
            val trade =
                TradeExecuted(
                    market.marketId,
                    sequence,
                    maker.order.orderId,
                    taker.order.orderId,
                    maker.order.userId,
                    taker.order.userId,
                    Side.BUY,
                    requireNotNull(maker.order.price),
                    quantity,
                )
            val before = requireNotNull(maker.order.quantity).value - quantity.value * index
            val effects =
                listOf(
                    MatchingOrderEffect(taker, quantity, Quantity.ZERO, MatchingOrderDisposition.TERMINAL),
                    MatchingOrderEffect(maker, Quantity(before), Quantity(before - quantity.value), MatchingOrderDisposition.RESTING),
                )
            MatchingResultEnvelope(
                resultStream,
                sequence + gap,
                taker,
                MatchingOutcome.MATCHED,
                null,
                sequence - 1,
                sequence,
                listOf(trade),
                effects,
            )
        }

    @Test
    fun `최대 호가표와 긴 등급은 입력과 매칭 결과의 원본별 전송 예산에 포함한다`() {
        val result = trade(1)
        val taker = largest(result.input)
        val maker = largest(result.effects[1].origin)
        val effects = listOf(taker, maker).map { MatchingOrderEffect(it, quantity, Quantity.ZERO, MatchingOrderDisposition.TERMINAL) }
        val expanded =
            MatchingResultEnvelope(resultStream, 33, taker, result.outcome, null, 32, 33, result.events, effects)
        val inputBytes = orders.encode(1, SplitOrderDeliveryCommand.Apply(taker))
        assertTrue(inputBytes.size <= SplitOrderDeliveryCodec.maximumDispatchFrameBytes(2))
        val codec = SplitResultDeliveryCodec(2)
        val expected = SplitResultDeliveryCommand.Apply(expanded)
        val bytes = codec.encode(1, expected)
        assertEquals(expected, codec.decode(bytes).command)
        assertTrue(bytes.size <= SplitResultDeliveryCodec.maximumResultFrameBytes(expanded.canonicalBytes, 1, 2))
        val delta = expanded.canonicalBytes - result.canonicalBytes
        val takerBytes = PolicyCodec.encodeContext(taker.context).size - PolicyCodec.encodeContext(result.input.context).size
        val makerBytes = PolicyCodec.encodeContext(maker.context).size - PolicyCodec.encodeContext(result.effects[1].origin.context).size
        assertTrue(delta >= 2L * takerBytes + makerBytes)
    }

    @Test
    fun `검증한 원본을 복사해 주문이나 정책을 바꿔도 이전 검증 결과를 쓸 수 없다`() {
        val mapper = DispatchMapper(2)
        val approved = dispatch(2, Side.SELL, 2)
        val received = mapper.dispatch(mapper.dispatch(approved))
        val stamp = requireNotNull(received.context.stamp)
        val changed =
            listOf(
                received.copy(order = received.order.copy(userId = UserId("another"))),
                received.copy(order = received.order.copy(price = Price(120))),
                received.copy(admissionSequence = 3),
                received.copy(marketAdmissionSequence = 1),
                received.copy(stream = dispatchStream.copy(fundsLineage = ClusterLineage(1, 99))),
                received.copy(context = received.context.copy(stamp = stamp.copy(memberRevision = 3))),
                received.copy(context = received.context.copy(stamp = stamp.copy(termsHash = "0".repeat(64)))),
                received.copy(context = received.context.copy(market = received.context.market.copy(entryStep = 1))),
            )
        repeat(2) {
            assertEquals(approved, mapper.dispatch(mapper.dispatch(received)))
            for (item in changed) assertFailsWith<IllegalArgumentException> { mapper.dispatch(item) }
        }
    }

    @Test
    fun `같은 정책이 이어져도 전달된 모든 바이트와 각 주문의 지문을 검증한다`() {
        val mapper = DispatchMapper(2)
        val input = dispatch(1, Side.BUY, 2)
        val wire = mapper.dispatch(input)
        val bytes = wire.context.policyContext.toByteArray()
        for (index in bytes.indices) {
            assertEquals(input, mapper.dispatch(wire))
            val damaged = bytes.clone()
            damaged[index] = (damaged[index].toInt() xor 1).toByte()
            val changed = wire.context.toBuilder().setPolicyContext(ByteString.copyFrom(damaged))
            assertFailsWith<IllegalArgumentException>("byte $index") { mapper.dispatch(wire.toBuilder().setContext(changed).build()) }
        }
        assertEquals(input, mapper.dispatch(wire))
    }

    @Test
    fun `전달기를 공유한 주문들의 정책 버전과 주문 지문이 섞이지 않는다`() {
        val mapper = DispatchMapper(2)
        val inputs = List(12) { dispatch(it + 1L, Side.BUY, it / 4L) }
        val messages = inputs.map { mapper.dispatch(it) }
        Executors.newFixedThreadPool(4).use { workers ->
            val tasks =
                List(4) { worker ->
                    workers.submit {
                        repeat(120) {
                            val index = (it + worker) % inputs.size
                            assertEquals(inputs[index], mapper.dispatch(messages[index]))
                        }
                    }
                }
            tasks.forEach { it.get() }
        }
    }

    private fun largest(input: FundsOrderDispatch): FundsOrderDispatch {
        val context = input.context
        val tier = FeeTier.of("A".repeat(64))
        val fees = context.feePolicySnapshot.copy(feeTier = tier)
        val stamp = requireNotNull(context.stamp).copy(tierId = tier.name, scheduleId = "S".repeat(64))
        val tick = context.market.priceTick
        val rules = OrderRules(List(32) { PriceTickBand((it + 1L) * tick, tick) }, 1, 1_000_000)
        val updated = context.copy(market = context.market.copy(rules = rules), feePolicySnapshot = fees, stamp = stamp)
        val bound = PolicyOrigin.bind(updated, input.order, funds, input.admissionSequence, input.marketAdmissionSequence)
        return input.copy(context = bound, reservation = input.reservation.copy(feePolicySnapshot = fees))
    }

    private fun dispatch(
        sequence: Long,
        side: Side,
        version: Long,
        quantity: Quantity = this.quantity,
    ): FundsOrderDispatch {
        val id = TradingIdentifiers.order(funds, sequence)
        val user = UserId("user-$sequence")
        val price = if (version == 2L) Price(110) else Price(101)
        val order = OrderAdmissionInput(market.marketId, id, user, side, OrderType.LIMIT, TimeInForce.GTC, price, quantity)
        val context = context(order, version, sequence)
        val reservation =
            OrderReservationCalculator(TradingFeeReserveCalculator())
                .open(context.market, id, user, side, price, quantity, context.feePolicySnapshot)
        return FundsOrderDispatch(dispatchStream, sequence, sequence, sequence, order, reservation, context, inputContractVersion = 2)
    }

    private fun context(
        order: OrderAdmissionInput,
        version: Long,
        sequence: Long,
    ): TradingMarketContext {
        val fees = admissionCommand().feePolicySnapshot
        if (version == 0L) return TradingMarketContext(market, fees, 0)
        val tier = FeeTier.of("PARTNER_$version")
        val tick = if (version == 1L) 1L else 10L
        val rules = OrderRules(listOf(PriceTickBand(tick, tick), PriceTickBand(1_000, 100)), 1, 1_000_000)
        val published = market.copy(priceTick = tick, rules = rules, entryStep = 2)
        val stamp = PolicyStamp(1, version, version, version, tier.name, true, "SPOT", "a".repeat(64), "b".repeat(64), "0".repeat(64))
        val context = TradingMarketContext(published, fees.copy(feeTier = tier, scheduleVersion = version), 0, stamp)
        return PolicyOrigin.bind(context, order, funds, sequence, sequence)
    }

    private fun trade(
        index: Long,
        takerVersion: Long = 2,
    ): MatchingResultEnvelope {
        val maker = dispatch(index, Side.SELL, index % 2)
        val taker = dispatch(index + 32, Side.BUY, takerVersion)
        val trade =
            TradeExecuted(
                market.marketId,
                index + 32,
                maker.order.orderId,
                taker.order.orderId,
                maker.order.userId,
                taker.order.userId,
                Side.BUY,
                requireNotNull(maker.order.price),
                quantity,
            )
        val effects = listOf(taker, maker).map { MatchingOrderEffect(it, quantity, Quantity.ZERO, MatchingOrderDisposition.TERMINAL) }
        return MatchingResultEnvelope(
            resultStream,
            index + 32,
            taker,
            MatchingOutcome.MATCHED,
            null,
            index + 31,
            index + 32,
            listOf(trade),
            effects,
        )
    }
}
