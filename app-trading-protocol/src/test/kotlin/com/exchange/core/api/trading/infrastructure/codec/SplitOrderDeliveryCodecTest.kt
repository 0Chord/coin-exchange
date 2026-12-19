package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedMarketProgress
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedResponseMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDirection
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitInputKind
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRole
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.reservation.ReservedMarketBuy
import com.exchange.core.order.reservation.ReservedMarketSell
import com.exchange.core.order.reservation.ReservedQuantityOrder
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import net.jpountz.lz4.LZ4Factory
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide

class SplitOrderDeliveryCodecTest {
    private val codec = SplitOrderDeliveryCodec()
    private val source = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val topology = "a".repeat(64)
    private val policy =
        TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.VVIP, 17, MakerTakerFeeRates(FeeRate(7_000), FeeRate(15_000)))
    private val context =
        TradingMarketContext(MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), AssetId("USDT"), 0, 2, 3), policy, 7)
    private val calculator = OrderReservationCalculator(TradingFeeReserveCalculator())

    @Test
    fun `묶음은 주문과 취소의 연속 순번을 보존하고 wire 한도에서는 단건으로 나눈다`() {
        val batchingCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val original = dispatch().copy(inputContractVersion = 2)
        val inputs = listOf(original, cancellation(original))
        val batch = SplitOrderDeliveryCommand.ApplyBatch(inputs)
        val batchBytes = batchingCodec.encode(91, batch)
        val single = SplitOrderDeliveryCommand.Apply(original)
        val singleBytes = batchingCodec.encode(91, single)
        assertEquals(SplitOrderDeliveryEnvelope(91, batch), batchingCodec.decode(batchBytes))
        assertFailsWith<IllegalArgumentException> { codec.encode(91, batch) }

        val (encodedBatch, batchCount) = assertNotNull(batchingCodec.encodeApplyPrefix(91, inputs, 0, 2, batchBytes.size))
        assertContentEquals(batchBytes, encodedBatch)
        assertEquals(2, batchCount)
        val (encodedSingle, singleCount) = assertNotNull(batchingCodec.encodeApplyPrefix(91, inputs, 0, 2, batchBytes.size - 1))
        assertContentEquals(singleBytes, encodedSingle)
        assertEquals(1, singleCount)
        assertNull(batchingCodec.encodeApplyPrefix(91, inputs, 0, 2, singleBytes.size - 1))
    }

    @Test
    fun `공통 가격과 수량의 지정가 64건은 한 단편에 들어가고 원본 그대로 복원된다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        for (side in Side.entries) {
            val inputs = compactLimitInputs(side)
            val command = SplitOrderDeliveryCommand.ApplyBatch(inputs)
            val ordinary = wireV2.encode(91, command)
            val (encoded, count) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, inputs.size, 1_344, compactLimitBatch = true))
            assertEquals(64, count)
            assertTrue(encoded.size < ordinary.size)
            assertEquals(
                0x4202,
                ByteBuffer
                    .wrap(encoded)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getShort(6)
                    .toInt(),
            )
            val padded = byteArrayOf(1, 2) + encoded + byteArrayOf(3)
            assertEquals(SplitOrderDeliveryEnvelope(91, command), wireV2.decode(padded, 2, encoded.size))
            assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
            val (uncompressed, _) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, inputs.size, ordinary.size, compactMarketBatch = true))
            assertContentEquals(ordinary, uncompressed)

            val (prefix, _) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, 8, 1_344, compactLimitBatch = true))
            val (fitted, selected) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, inputs.size, prefix.size, compactLimitBatch = true))
            assertEquals(8, selected)
            assertContentEquals(prefix, fitted)
        }
    }

    @Test
    fun `다른 지정가 조건과 취소 원본은 일반 전달 형식에 남긴다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val inputs = compactLimitInputs(Side.BUY).take(8)
        val last = inputs.last()
        val changedPrice = Price(102)
        val otherPrice =
            last.copy(
                order = last.order.copy(price = changedPrice),
                reservation =
                    OrderReservation.create(
                        last.order.marketId,
                        last.order.orderId,
                        last.order.userId,
                        last.order.side,
                        changedPrice,
                        last.order.quantity,
                        calculator.calculate(context.market, last.order.side, changedPrice, last.order.quantity, policy),
                        policy,
                    ),
            )
        val immediate = last.copy(order = last.order.copy(timeInForce = TimeInForce.IOC))
        val cancel = cancellation(inputs[inputs.lastIndex - 1])
        for (tail in listOf(otherPrice, immediate, cancel)) {
            val mixed = inputs.dropLast(1) + tail
            val command = SplitOrderDeliveryCommand.ApplyBatch(mixed)
            val ordinary = wireV2.encode(91, command)
            val (encoded, count) =
                assertNotNull(wireV2.encodeApplyPrefix(91, mixed, 0, mixed.size, ordinary.size, compactLimitBatch = true))
            assertEquals(8, count)
            assertContentEquals(ordinary, encoded)
            assertEquals(SplitOrderDeliveryEnvelope(91, command), wireV2.decode(encoded))
        }
    }

    @Test
    fun `입력 계약 2는 두 지정가 형식을 읽고 잘못된 순번과 잘린 행을 거절한다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val inputs = compactLimitInputs(Side.BUY).take(8)
        val command = SplitOrderDeliveryCommand.ApplyBatch(inputs)
        val (frame, _) = assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, inputs.size, 1_344, compactLimitBatch = true))
        val expected = SplitOrderDeliveryEnvelope(91, command)
        assertEquals(expected, wireV2.decode(wireV2.encode(91, command)))
        assertEquals(expected, wireV2.decode(frame))

        fun header(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rowsStart = 11 + (header(frame).getShort(9).toInt() and 65_535)
        val invalid =
            listOf(
                frame.copyOf().also { it[8] = 7 },
                frame.copyOf().also { header(it).putShort(11 + 6, 0x4202) },
                frame.copyOf().also { it[rowsStart] = 0 },
                frame.copyOf(frame.size - 1),
                frame.copyOf(frame.size + 1),
            )
        for (bytes in invalid) {
            header(bytes).putShort(0, (bytes.size - 8).toShort())
            assertFailsWith<AdmissionMessageException> { wireV2.decode(bytes) }
        }
    }

    @Test
    fun `시장가 전달 묶음은 서로 다른 승인 순번 사용자와 예산 또는 수량을 그대로 복원한다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        for (side in Side.entries) {
            val inputs = compactMarketInputs(side)
            val originals = inputs.drop(2)
            val command = SplitOrderDeliveryCommand.ApplyBatch(originals)
            val ordinary = wireV2.encode(91, command)
            val (encoded, count) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 2, originals.size, ordinary.size, compactMarketBatch = true))
            assertEquals(originals.size, count)
            assertTrue(encoded.size < ordinary.size)
            assertEquals(
                0x4102,
                ByteBuffer
                    .wrap(encoded)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getShort(6)
                    .toInt(),
            )
            val padded = byteArrayOf(1, 2) + encoded + byteArrayOf(3)
            assertEquals(SplitOrderDeliveryEnvelope(91, command), wireV2.decode(padded, 2, encoded.size))
            assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }

            val (firstEight, _) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 2, 8, ordinary.size, compactMarketBatch = true))
            val (smallerFrame, smallerCount) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 2, originals.size, firstEight.size, compactMarketBatch = true))
            assertEquals(8, smallerCount)
            assertContentEquals(firstEight, smallerFrame)
        }
    }

    @Test
    fun `시장가 전달 묶음으로 복원할 수 없는 예약 원본은 일반 형식에 남긴다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val inputs = compactMarketInputs(Side.BUY).take(8)
        val partial = inputs.last().let { it.copy(reservation = it.reservation.copy(remainingAmount = Amount(1))) }
        val mixed = inputs.dropLast(1) + partial
        val command = SplitOrderDeliveryCommand.ApplyBatch(mixed)
        val ordinary = wireV2.encode(91, command)
        val (selected, count) = assertNotNull(wireV2.encodeApplyPrefix(91, mixed, 0, 8, ordinary.size, compactMarketBatch = true))
        assertEquals(8, count)
        assertContentEquals(ordinary, selected)
        assertEquals(SplitOrderDeliveryEnvelope(91, command), wireV2.decode(selected))
    }

    @Test
    fun `시장가 전달 묶음의 원본 헤더와 마지막 행까지 검사해 잘린 레코드를 거절한다`() {
        val reader = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val (frame, count) =
            assertNotNull(reader.encodeApplyPrefix(91, compactMarketInputs(Side.BUY), 0, 8, 32_768, compactMarketBatch = true))
        assertEquals(8, count)

        fun header(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rowsStart = 11 + (header(frame).getShort(9).toInt() and 65_535)
        val overlongAdmission =
            frame.copyOfRange(0, rowsStart) + byteArrayOf((frame[rowsStart].toInt() or 128).toByte(), 0) +
                frame.copyOfRange(rowsStart + 1, frame.size)
        val invalid =
            listOf(
                frame.copyOf().also { it[8] = 7 },
                frame.copyOf().also { it[8] = 65 },
                frame.copyOf().also { header(it).putShort(9, 0) },
                frame.copyOf().also { header(it).putShort(11 + 6, 0x4102) },
                frame.copyOf().also { it[rowsStart] = 0 },
                frame.copyOf().also { it[rowsStart + 1] = 127 },
                // 첫 행의 두 순번은 각각 1바이트, 사용자 길이 바로 뒤가 UTF-8 본문이다.
                frame.copyOf().also { it[rowsStart + 3] = 0xff.toByte() },
                frame.copyOf(frame.size - 1),
                frame.copyOf(frame.size + 1),
                overlongAdmission,
            )
        for (bytes in invalid) {
            header(bytes).putShort(0, (bytes.size - 8).toShort())
            assertFailsWith<AdmissionMessageException> { reader.decode(bytes) }
        }
    }

    @Test
    fun `전송 압축은 선택한 8건 이상에서만 시장가 주문과 취소 원본을 줄인다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val buy = marketDispatch(2, Side.BUY, 1_000)
        val sell = marketDispatch(2, Side.SELL, 1_000)
        val inputs =
            listOf(buy, cancellation(buy)) +
                List(62) { index ->
                    val original = if (index % 2 == 0) sell else buy
                    val sequence = index + 5L
                    val orderId = TradingIdentifiers.order(source, sequence)
                    original.copy(
                        dispatchSequence = sequence,
                        marketAdmissionSequence = sequence,
                        admissionSequence = sequence,
                        order = original.order.copy(orderId = orderId),
                        reservation = original.reservation.copy(orderId = orderId),
                    )
                }

        for (count in listOf(7, 8, 64)) {
            val command = SplitOrderDeliveryCommand.ApplyBatch(inputs.take(count))
            val plain = wireV2.encode(91, command)
            val (default, defaultCount) = assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, count, plain.size))
            assertContentEquals(plain, default)
            assertEquals(count, defaultCount)
            val (encoded, encodedCount) =
                assertNotNull(wireV2.encodeApplyPrefix(91, inputs, 0, count, plain.size, compressBatch = true))
            assertEquals(count, encodedCount)
            if (count < 8) {
                assertContentEquals(plain, encoded)
            } else {
                assertTrue(encoded.size < plain.size)
                val header = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(0x4002, header.getShort(6).toInt())
                assertEquals(plain.size - 8, header.getShort(8).toInt())
                assertContentEquals(compressedDispatchFrame(plain), encoded)
            }
            val padded = byteArrayOf(1, 2) + encoded + byteArrayOf(3)
            assertEquals(SplitOrderDeliveryEnvelope(91, command), wireV2.decode(padded, 2, encoded.size))
            assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
        }
    }

    @Test
    fun `압축된 비묶음과 작은 묶음 및 잘못된 해제 길이를 거절한다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val original = dispatch().copy(inputContractVersion = 2)
        val entries = List(8) { original.copy(dispatchSequence = original.dispatchSequence + it) }
        val invalidCommands =
            listOf(
                SplitOrderDeliveryCommand.Apply(original),
                SplitOrderDeliveryCommand.ApplyBatch(entries.take(7)),
            )
        for (command in invalidCommands) {
            val frame = compressedDispatchFrame(wireV2.encode(91, command))
            assertFailsWith<AdmissionMessageException> { wireV2.decode(frame) }
        }

        val encoded = compressedDispatchFrame(wireV2.encode(91, SplitOrderDeliveryCommand.ApplyBatch(entries)))
        for (invalidLength in listOf(0, 32_761)) {
            val mutated = encoded.copyOf()
            ByteBuffer.wrap(mutated).order(ByteOrder.LITTLE_ENDIAN).putShort(8, invalidLength.toShort())
            assertFailsWith<AdmissionMessageException> { wireV2.decode(mutated) }
        }
        val truncated = encoded.copyOf(encoded.size - 1)
        ByteBuffer.wrap(truncated).order(ByteOrder.LITTLE_ENDIAN).putShort(0, (truncated.size - 8).toShort())
        assertFailsWith<AdmissionMessageException> { wireV2.decode(truncated) }
    }

    @Test
    fun `wire 묶음의 누락 역순 중복 다른 소유자는 원본으로 디코딩하지 않는다`() {
        val batchingCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val original = dispatch().copy(inputContractVersion = 2)
        val next = cancellation(original)
        val differentOwner = next.copy(stream = next.stream.copy(matchingLineage = ClusterLineage(7, 8)))
        val commands =
            listOf(
                listOf(original),
                listOf(original, next.copy(dispatchSequence = 5)),
                listOf(next, original),
                listOf(original, original),
                listOf(original, differentOwner),
                List(65) { original.copy(dispatchSequence = original.dispatchSequence + it) },
            )
        for (inputs in commands) {
            val batch = SplitDispatchBatch.newBuilder().addAllEntries(inputs.map(DispatchMapper(2)::dispatch))
            val wire =
                SplitDeliveryCommand
                    .newBuilder()
                    .setCorrelationId(91)
                    .setApplyBatch(batch)
                    .build()
            assertFailsWith<AdmissionMessageException> { batchingCodec.decode(frame(1, wire, 2)) }
            assertFailsWith<IllegalArgumentException> { batchingCodec.encode(91, SplitOrderDeliveryCommand.ApplyBatch(inputs)) }
        }
    }

    @Test
    fun `새 계약은 신규와 취소의 공통 순서와 최초 대상 원본을 바이트로 보존한다`() {
        val cancellationCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val original = dispatch().copy(inputContractVersion = 2)
        val cancellation = cancellation(original)
        val following = original.copy(dispatchSequence = 5, marketAdmissionSequence = 4, admissionSequence = 6)
        for (input in listOf(original, cancellation, following)) {
            val bytes = cancellationCodec.encode(91, SplitOrderDeliveryCommand.Apply(input))
            assertEquals(
                2,
                ByteBuffer
                    .wrap(bytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getShort(6)
                    .toInt(),
            )
            assertEquals(
                if (input.isCancellation) SplitInputKind.SPLIT_CANCEL else SplitInputKind.SPLIT_NEW,
                command(bytes).apply.inputKind,
            )
            assertEquals(SplitOrderDeliveryEnvelope(91, SplitOrderDeliveryCommand.Apply(input)), cancellationCodec.decode(bytes))
        }
        assertEquals(3L, cancellation.cancel?.targetInputSequence)
        assertEquals(3L, cancellation.marketAdmissionSequence)
        assertEquals(4L, cancellation.dispatchSequence)
        assertEquals(original.order, cancellation.order)
        assertEquals(original.reservation, cancellation.reservation)
    }

    @Test
    fun `기존 계약은 새 원본을 조용히 신규 주문으로 직렬화하지 않는다`() {
        val original = dispatch().copy(inputContractVersion = 2)
        for (input in listOf(original, cancellation(original))) {
            assertFailsWith<IllegalArgumentException> { codec.encode(91, SplitOrderDeliveryCommand.Apply(input)) }
        }
    }

    @Test
    fun `기존 peer 조회 프레임 바이트는 새 계약을 추가해도 그대로다`() {
        val golden = byteArrayOf(4, 0, 1, 0, 88, 0, 1, 0, 8, 0, 80, 1)
        assertContentEquals(
            golden,
            codec.encode(0, SplitOrderDeliveryCommand.DescribePeer),
        )
        assertEquals(SplitOrderDeliveryEnvelope(0, SplitOrderDeliveryCommand.DescribePeer), codec.decode(golden))
    }

    @Test
    fun `직접 bounded body 연결도 두 split 계약의 기존 제어 바이트와 원본을 유지한다`() {
        for (version in 1..2) {
            val split = SplitOrderDeliveryCodec(version)
            val progress = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
            val golden = byteArrayOf(9, 0, 1, 0, 88, 0, version.toByte(), 0, 8, 91, 98, 5, 8, 91, 0x80.toByte(), 1, 1)
            assertContentEquals(golden, split.encode(91, progress))
            assertEquals(SplitOrderDeliveryEnvelope(91, progress), split.decode(golden))
            for (side in listOf(Side.BUY, Side.SELL)) {
                val order = marketDispatch(version, side, 1_000).order
                val intent =
                    OrderIntent(order.marketId, 1, side, order.orderType, order.timeInForce, order.price, order.quantity, order.quoteBudget)
                val admission = BoundedTradingCommand.Admit(RequestToken(order.userId, 0, 1, 1), intent)
                val bytes = split.encode(91, SplitOrderDeliveryCommand.Control(admission))
                assertEquals(BoundedCommandMapper.toWire(91, admission), command(bytes).control)
                assertEquals(SplitOrderDeliveryEnvelope(91, SplitOrderDeliveryCommand.Control(admission)), split.decode(bytes))
            }
            val control = BoundedTradingReply(91, "PROGRESS", 8192, markets = listOf(BoundedMarketProgress("BTC-USDT", 1, 0)))
            val expected = reply("PROGRESS").copy(control = control)
            val bytes = split.encodeReply(expected)
            assertEquals(BoundedResponseMapper.toWire(control), response(bytes).control)
            assertEquals(expected, split.decodeReply(bytes))
        }
    }

    @Test
    fun `분리 v2 접수와 주문 전달은 지정가 FOK 원문을 보존한다`() {
        val wireV2 = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val original = dispatch()
        val fok = original.order.copy(timeInForce = TimeInForce.FOK)
        val intent = OrderIntent(fok.marketId, 1, fok.side, fok.orderType, fok.timeInForce, fok.price, fok.quantity)
        val token = RequestToken(fok.userId, 0, 1, 1)
        val admission = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(token, intent, allowLimitFok = true))
        val admissionBytes = wireV2.encode(91, admission)
        assertEquals(SplitOrderDeliveryEnvelope(91, admission), wireV2.decode(admissionBytes))
        assertFailsWith<IllegalArgumentException> { codec.encode(91, admission) }
        assertFailsWith<AdmissionMessageException> {
            codec.decode(admissionBytes.copyOf().also { it[6] = 1 })
        }

        val toMatch = SplitOrderDeliveryCommand.Apply(original.copy(order = fok, inputContractVersion = 2))
        assertEquals(SplitOrderDeliveryEnvelope(92, toMatch), wireV2.decode(wireV2.encode(92, toMatch)))
    }

    @Test
    fun `v1은 뒤의 정상 문자열이 덮어쓴 앞의 값을 유지하고 v2는 중복 자체를 거절한다`() {
        val expected = reply("DESCRIBED")
        val valid = response(codec.encodeReply(expected)).toByteArray()
        for (shadowed in listOf(" ", "bad\u0000code", "x".repeat(257))) {
            val duplicated = lengthDelimited(2, shadowed.toByteArray(Charsets.UTF_8)) + valid
            assertEquals(expected, codec.decodeReply(frame(2, duplicated, 1)))
            assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(2).decodeReply(frame(2, duplicated, 2)) }
        }
    }

    @Test
    fun `v2 원본 스캔은 제어 묶음과 응답의 모든 중첩 문자열 enum과 scalar wire type을 검증한다`() {
        val v2 = SplitOrderDeliveryCodec(2)
        val original = dispatch().copy(inputContractVersion = 2)
        val admission =
            BoundedTradingCommand.Admit(
                RequestToken(UserId("U1"), 0, 1, 1),
                OrderIntent(context.market.marketId, 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(6)),
            )
        val progress =
            BoundedTradingReply(
                91,
                "PROGRESS",
                8192,
                markets = listOf(BoundedMarketProgress("BTC-USDT", 1, 0), BoundedMarketProgress("ETH-USDT", 2, 1)),
                lifecycle = "RUNNING",
            )
        val messages =
            listOf(
                1 to command(v2.encode(91, SplitOrderDeliveryCommand.Control(admission))),
                1 to command(v2.encode(91, SplitOrderDeliveryCommand.ApplyBatch(listOf(original, cancellation(original))))),
                2 to response(v2.encodeReply(reply("PROGRESS").copy(role = TradingServiceRole.FUNDS, control = progress))),
            )
        val badText = listOf(byteArrayOf(), byteArrayOf(32), byteArrayOf(0), ByteArray(257) { 97 }, byteArrayOf(0xc0.toByte()))
        for ((kind, message) in messages) {
            fun reject(
                path: String,
                body: ByteArray,
            ) {
                assertFailsWith<AdmissionMessageException>(path) {
                    if (kind == 1) v2.decode(frame(kind, body, 2)) else v2.decodeReply(frame(kind, body, 2))
                }
            }
            for (invalid in badText) {
                val damaged =
                    malformedFields(message) { field ->
                        if (field.javaType == FieldDescriptor.JavaType.STRING) lengthDelimited(field.number, invalid) else null
                    }
                assertTrue(damaged.isNotEmpty())
                for ((path, body) in damaged) reject(path, body)
            }
            val unknownEnums =
                malformedFields(message) { field ->
                    if (field.javaType == FieldDescriptor.JavaType.ENUM) varint(field.number * 8L) + varint(99) else null
                }
            for ((path, body) in unknownEnums) reject(path, body)
            val wrongTypes =
                malformedFields(message) { field ->
                    if (field.javaType == FieldDescriptor.JavaType.MESSAGE) null else varint(field.number * 8L + 5) + ByteArray(4)
                }
            assertTrue(wrongTypes.isNotEmpty())
            for ((path, body) in wrongTypes) reject(path, body)
        }
    }

    @Test
    fun `v2 bounded 인코딩도 빈 문자열과 NUL이 섞인 제어와 응답을 전송하지 않는다`() {
        val v2 = SplitOrderDeliveryCodec(2)
        for (invalid in listOf(" ", "bad\u0000id")) {
            val funding =
                BoundedTradingCommand.Funding(
                    DevelopmentBalanceCommandPayload(
                        OpeningBalance("P1", UserId("U1"), AssetId("USDT"), Amount(1000)),
                        invalid,
                        Instant.EPOCH,
                    ),
                )
            assertFailsWith<IllegalArgumentException> { v2.encode(91, SplitOrderDeliveryCommand.Control(funding)) }
            val control = BoundedTradingReply(91, "PROGRESS", 8192, lifecycle = invalid)
            assertFailsWith<IllegalArgumentException> { v2.encodeReply(reply("PROGRESS").copy(control = control)) }
        }
    }

    @Test
    fun `새 계약의 취소 접수는 요청 토큰 대상과 최초 응답을 운반한다`() {
        val cancellationCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val input = cancellation(dispatch().copy(inputContractVersion = 2))
        val cancel = requireNotNull(input.cancel)
        val request =
            SplitOrderDeliveryCommand.Cancel(
                cancel.requestToken,
                CancelIntent(input.stream.marketId, input.order.orderId, input.stream.configurationVersion),
            )
        assertEquals(SplitOrderDeliveryEnvelope(91, request), cancellationCodec.decode(cancellationCodec.encode(91, request)))
        val accepted = CancelReceipt(CancelCode.ACCEPTED, cancel.cancelId, input.order.orderId, input.dispatchSequence)
        val rejected = CancelReceipt(CancelCode.REJECTED, targetOrderId = input.order.orderId, reason = "CANCEL_PENDING")
        for (receipt in listOf(accepted, rejected)) {
            val response = reply(receipt.code.name).copy(cancellation = receipt)
            assertEquals(response, cancellationCodec.decodeReply(cancellationCodec.encodeReply(response)))
        }
        assertFailsWith<IllegalArgumentException> { codec.encode(91, request) }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(reply("ACCEPTED").copy(cancellation = accepted)) }
    }

    @Test
    fun `계약 버전이 다른 명령과 응답은 헤더를 바꾸어도 섞을 수 없다`() {
        val v2 = SplitOrderDeliveryCodec(2)
        val input = cancellation(dispatch().copy(inputContractVersion = 2))
        val bytes = v2.encode(91, SplitOrderDeliveryCommand.Apply(input))
        val legacy = codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch()))
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes) }
        assertFailsWith<AdmissionMessageException> { v2.decode(legacy) }
        assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, command(bytes), version = 1)) }
        assertFailsWith<AdmissionMessageException> { v2.decode(frame(1, command(legacy), version = 2)) }
        val reply = reply("ACCEPTED")
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(v2.encodeReply(reply)) }
        assertFailsWith<AdmissionMessageException> { v2.decodeReply(codec.encodeReply(reply)) }
        assertFailsWith<IllegalArgumentException> { v2.encode(91, SplitOrderDeliveryCommand.Apply(dispatch())) }
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(0) }
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(3) }
    }

    @Test
    fun `신규 전용 reader는 기본 enum 값으로 숨긴 새 필드와 새 접수 응답도 거절한다`() {
        val legacy = command(codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch())))
        val applyBody = legacy.apply.toByteArray() + byteArrayOf(72, 0)
        val body = byteArrayOf(8, 91, 106) + varint(applyBody.size.toLong()) + applyBody
        assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, body, 1)) }
        val receipt = CancelReceipt(CancelCode.REJECTED, reason = "CANCEL_PENDING")
        val response = response(SplitOrderDeliveryCodec(2).encodeReply(reply("REJECTED").copy(cancellation = receipt)))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, response, 1)) }
    }

    @Test
    fun `취소 종류 식별자 요청자 대상 순서 변조와 필수 토큰 누락은 거절한다`() {
        val v2 = SplitOrderDeliveryCodec(2)
        val valid = command(v2.encode(91, SplitOrderDeliveryCommand.Apply(cancellation(dispatch().copy(inputContractVersion = 2)))))
        val input = valid.apply
        val cancel = input.cancellation
        val invalid =
            listOf(
                input.toBuilder().clearInputKind(),
                input.toBuilder().setInputKindValue(99),
                input.toBuilder().setInputKind(SplitInputKind.SPLIT_NEW),
                input.toBuilder().clearCancellation(),
                input.toBuilder().setCancellation(cancel.toBuilder().setCancelId(TradingIdentifiers.cancel(source, 8))),
                input.toBuilder().setCancellation(cancel.toBuilder().setCancelSequence(0)),
                input.toBuilder().setCancellation(cancel.toBuilder().setTargetInputSequence(0)),
                input.toBuilder().setCancellation(cancel.toBuilder().setTargetInputSequence(input.dispatchSequence)),
                input.toBuilder().setCancellation(cancel.toBuilder().setRequestToken(cancel.requestToken.toBuilder().setUserId("other"))),
                input.toBuilder().setCancellation(cancel.toBuilder().setRequestToken(cancel.requestToken.toBuilder().setChannel(-1))),
                input.toBuilder().setCancellation(cancel.toBuilder().setRequestToken(cancel.requestToken.toBuilder().setEpoch(0))),
                input.toBuilder().setCancellation(cancel.toBuilder().setRequestToken(cancel.requestToken.toBuilder().setSequence(0))),
            )
        for ((index, damaged) in invalid.withIndex()) {
            assertFailsWith<AdmissionMessageException>("변조 $index") { v2.decode(frame(1, valid.toBuilder().setApply(damaged).build(), 2)) }
        }
        for ((path, incomplete) in missingRequired(cancel)) {
            val damaged =
                input.toBuilder().setCancellation(
                    incomplete as com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancellation,
                )
            assertFailsWith<AdmissionMessageException>(path) { v2.decode(frame(1, valid.toBuilder().setApply(damaged).build(), 2)) }
        }
        for ((path, damaged) in unknownFields(valid)) {
            assertFailsWith<AdmissionMessageException>(path) { v2.decode(frame(1, damaged, 2)) }
        }
    }

    @Test
    fun `취소 접수의 잘린 int32와 중복 필드는 parser의 정상 값으로 바뀌지 않는다`() {
        val v2 = SplitOrderDeliveryCodec(2)

        fun request(channel: ByteArray): ByteArray {
            val token = byteArrayOf(10, 2, 85, 49, 16) + channel + byteArrayOf(24, 1, 32, 1)
            val intent = byteArrayOf(10, 1, 109, 18, 1, 111, 24, 1)
            val cancel = byteArrayOf(10) + varint(token.size.toLong()) + token + byteArrayOf(18) + varint(intent.size.toLong()) + intent
            return byteArrayOf(8, 91, 122) + varint(cancel.size.toLong()) + cancel
        }
        val maximum = request(varint(Int.MAX_VALUE.toLong()))
        val decoded = v2.decode(frame(1, maximum, 2)).command as SplitOrderDeliveryCommand.Cancel
        assertEquals(Int.MAX_VALUE, decoded.token.channel)
        for (overflow in listOf(Int.MAX_VALUE.toLong() + 1, 1L shl 32, (1L shl 32) + 1)) {
            assertFailsWith<AdmissionMessageException> { v2.decode(frame(1, request(varint(overflow)), 2)) }
        }
        val valid = command(v2.encode(91, SplitOrderDeliveryCommand.Apply(dispatch().copy(inputContractVersion = 2))))
        val kindOverflow =
            valid.apply
                .toBuilder()
                .clearInputKind()
                .build()
                .toByteArray() + byteArrayOf(72) + varint((1L shl 32) + 1)
        val body = byteArrayOf(8, 91, 106) + varint(kindOverflow.size.toLong()) + kindOverflow
        assertFailsWith<AdmissionMessageException> { v2.decode(frame(1, body, 2)) }
        assertFailsWith<AdmissionMessageException> { v2.decode(frame(1, byteArrayOf(8, 91, 80, 2), 2)) }
        assertFailsWith<AdmissionMessageException> { v2.decode(frame(1, maximum + byteArrayOf(8, 91), 2)) }
    }

    @Test
    fun `취소 최초 응답은 성공과 거절의 필드 조합을 바꾸거나 누락할 수 없다`() {
        val v2 = SplitOrderDeliveryCodec(2)
        val accepted = CancelReceipt(CancelCode.ACCEPTED, TradingIdentifiers.cancel(source, 7), dispatch().order.orderId, 4)
        val valid = response(v2.encodeReply(reply("ACCEPTED").copy(cancellation = accepted)))
        val receipt = valid.cancellation
        val invalid =
            listOf(
                receipt.toBuilder().clearCode(),
                receipt.toBuilder().setCodeValue(99),
                receipt.toBuilder().clearCancelId(),
                receipt.toBuilder().clearTargetOrderId(),
                receipt.toBuilder().clearInputSequence(),
                receipt.toBuilder().setInputSequence(0),
                receipt.toBuilder().setReason("CANCEL_PENDING"),
                receipt.toBuilder().setCode(
                    com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelCode.SPLIT_CANCEL_REJECTED,
                ),
            )
        for ((index, damaged) in invalid.withIndex()) {
            assertFailsWith<AdmissionMessageException>("응답 변조 $index") {
                v2.decodeReply(frame(2, valid.toBuilder().setCancellation(damaged).build(), 2))
            }
        }
        for ((path, damaged) in unknownFields(valid)) {
            assertFailsWith<AdmissionMessageException>(path) { v2.decodeReply(frame(2, damaged, 2)) }
        }
    }

    @Test
    fun `typed dispatch preserves both lineages original order full reservation and fixed context`() {
        for (side in Side.entries) {
            val input = dispatch(side)
            val bytes = codec.encode(91, SplitOrderDeliveryCommand.Apply(input))
            val wire = command(bytes)
            assertEquals(1, wire.apply.formatVersion)
            assertEquals(SplitDirection.SPLIT_FUNDS_TO_MATCHING, wire.apply.stream.direction)
            assertEquals(17L, wire.apply.reservation.feePolicy.scheduleVersion)
            assertEquals(7_000L, wire.apply.context.feePolicy.makerPpm)
            assertEquals(15_000L, wire.apply.context.feePolicy.takerPpm)
            assertEquals(SplitOrderDeliveryEnvelope(91, SplitOrderDeliveryCommand.Apply(input)), codec.decode(bytes))
            assertEquals(if (side == Side.BUY) 609L else 6L, input.reservation.reservedAmount.value)
        }
    }

    @Test
    fun `reservation optional released amount and nonzero remainder are preserved without snapshots`() {
        val input = dispatch()
        val initial = input.reservation
        val order = initial.order as ReservedQuantityOrder
        val partial =
            initial.copy(
                order = order.withRemainingQuantity(Quantity(3)),
                remainingAmount = Amount(304),
                remainingFeeReserveAmount = Amount(4),
                feeRemainder = FeeRemainder(123_456),
            )
        val released = partial.release()
        val settled =
            initial.copy(
                order = order.withRemainingQuantity(Quantity.ZERO),
                remainingAmount = Amount.ZERO,
                remainingFeeReserveAmount = Amount.ZERO,
                status = OrderReservationStatus.SETTLED,
                feeRemainder = FeeRemainder(999_999),
            )
        for (reservation in listOf(input.reservation, partial, released, settled)) {
            val original = input.copy(reservation = reservation)
            val bytes = codec.encode(1, SplitOrderDeliveryCommand.Apply(original))
            assertEquals(reservation.releasedAmount != null, command(bytes).apply.reservation.hasReleasedAmount())
            assertEquals(SplitOrderDeliveryCommand.Apply(original), codec.decode(bytes).command)
        }
        assertEquals(304L, released.releasedAmount?.value)
        assertEquals(123_456L, released.feeRemainder.numerator)
    }

    @Test
    fun `peer initialization bounded development control and cumulative ack roundtrip`() {
        val input = dispatch()
        val commands =
            listOf(
                SplitOrderDeliveryCommand.DescribePeer,
                SplitOrderDeliveryCommand.InitializeRole(topology),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(UserId("U1"), 0, 0)),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(UserId("U1"), 0, 1)),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Acknowledge(UserId("U1"), 0, 1, 0)),
                SplitOrderDeliveryCommand.Control(
                    BoundedTradingCommand.Funding(
                        DevelopmentBalanceCommandPayload(
                            OpeningBalance("P1", UserId("U1"), AssetId("USDT"), Amount(1_000)),
                            "L1",
                            Instant.ofEpochSecond(123, 456),
                        ),
                    ),
                ),
                SplitOrderDeliveryCommand.Control(
                    BoundedTradingCommand.Admit(
                        RequestToken(UserId("U1"), 0, 1, 1),
                        OrderIntent(context.market.marketId, 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(6)),
                    ),
                ),
                SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(input.stream, 0, input.context)),
                SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(input.stream, Long.MAX_VALUE, input.context)),
            )
        for (value in commands) assertEquals(SplitOrderDeliveryEnvelope(0, value), codec.decode(codec.encode(0, value)))
        val manifest = byteArrayOf(1, 2, 3)
        val initialize = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Initialize(manifest))
        val decoded = codec.decode(codec.encode(1, initialize)).command as SplitOrderDeliveryCommand.Control
        assertContentEquals(manifest, (decoded.command as BoundedTradingCommand.Initialize).manifest)
    }

    @Test
    fun `small replies preserve committed position ack gap control and uninitialized peer status`() {
        val input = dispatch()
        val replies =
            listOf(
                reply("DESCRIBED").copy(lifecycle = TradingLifecycle.UNINITIALIZED.name, appliedLogPosition = 0),
                reply("APPLIED").copy(ack = FundsMatchingAppliedAck(input.stream, 1, input.context)),
                reply("GAP").copy(expectedSequence = Long.MAX_VALUE),
                reply("ACKNOWLEDGED").copy(role = TradingServiceRole.FUNDS, lineage = source),
                reply("ACCEPTED").copy(control = BoundedTradingReply(91, "ACCEPTED", 8192, lifecycle = "RUNNING")),
            )
        for (value in replies) assertEquals(value, codec.decodeReply(codec.encodeReply(value)))
        assertTrue(codec.encodeReply(replies[1]).size < codec.encode(91, SplitOrderDeliveryCommand.Apply(input)).size)
    }

    @Test
    fun `진척 응답은 기존 정산 순번과 만료 뒤 전달 순번을 각각 읽는다`() {
        val splitCodec = SplitOrderDeliveryCodec(inputContractVersion = 2)
        val sui = BoundedMarketProgress("SUI-USDT", lastAssigned = 0, executedThrough = 0)
        val eth = BoundedMarketProgress("ETH-USDT", lastAssigned = 1, executedThrough = 1)
        val control = BoundedTradingReply(91, "PROGRESS", 8192, markets = listOf(sui, eth))
        val legacy = reply("PROGRESS").copy(role = TradingServiceRole.FUNDS, lineage = source, control = control)
        val markets =
            listOf(
                sui.copy(dispatchIssued = 0, settledResultThrough = 0, settledDispatchThrough = 0),
                eth.copy(dispatchIssued = 2, settledResultThrough = 3, settledDispatchThrough = 2),
            )
        val response = legacy.copy(control = control.copy(markets = markets))

        assertEquals(legacy, splitCodec.decodeReply(splitCodec.encodeReply(legacy)))
        assertEquals(response, splitCodec.decodeReply(splitCodec.encodeReply(response)))
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(response) }
    }

    @Test
    fun `split 응답 한도 안이어도 내부 bounded 본문은 4088 byte 경계를 지킨다`() {
        val markets =
            List(16) { index ->
                BoundedMarketProgress("한".repeat(85) + ('a' + index), lastAssigned = index.toLong(), executedThrough = 0)
            }
        assertEquals(16, markets.map { it.marketId }.toSet().size)
        assertTrue(markets.all { it.marketId.toByteArray(Charsets.UTF_8).size == 256 })
        val oversizedControl = BoundedTradingReply(91, "PROGRESS", 8192, markets = markets)
        val boundaryMarkets = markets.dropLast(1) + markets.last().copy(marketId = "s".repeat(75))
        val boundaryControl = oversizedControl.copy(markets = boundaryMarkets)
        val boundaryBody = BoundedResponseMapper.toWire(boundaryControl)
        val oversizedBody = BoundedResponseMapper.toWire(oversizedControl)
        assertEquals(BoundedTradingCodec.MAX_BODY_BYTES, boundaryBody.serializedSize)
        assertTrue(oversizedBody.serializedSize > BoundedTradingCodec.MAX_BODY_BYTES)

        for (version in 1..2) {
            val split = SplitOrderDeliveryCodec(version)
            val boundaryReply = reply("PROGRESS").copy(role = TradingServiceRole.FUNDS, lineage = source, control = boundaryControl)
            val encoded = split.encodeReply(boundaryReply)
            assertEquals(boundaryReply, split.decodeReply(encoded))
            val oversizedWire = response(encoded).toBuilder().setControl(oversizedBody).build()
            assertTrue(oversizedWire.serializedSize <= SplitOrderDeliveryCodec.MAX_BODY_BYTES)
            assertFailsWith<IllegalArgumentException> { split.encodeReply(boundaryReply.copy(control = oversizedControl)) }
            assertFailsWith<AdmissionMessageException> { split.decodeReply(frame(2, oversizedWire, version)) }
        }
    }

    @Test
    fun `frame has separate little endian schema and accepts only the explicit offset slice`() {
        val bytes = codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch()))
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(bytes.size - 8, header.short.toInt() and 65535)
        assertEquals(1, header.short.toInt())
        assertEquals(88, header.short.toInt())
        assertEquals(1, header.short.toInt())
        val sliced = ByteArray(5) + bytes + ByteArray(11)
        assertEquals(codec.decode(bytes), codec.decode(sliced, 5, bytes.size))
        val reply = codec.encodeReply(reply("DESCRIBED"))
        assertEquals(
            2,
            ByteBuffer
                .wrap(reply)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getShort(2)
                .toInt(),
        )
        assertEquals(codec.decodeReply(reply), codec.decodeReply(ByteArray(7) + reply, 7))
        val bounded = BoundedTradingCodec().encode(91, BoundedTradingCommand.Progress)
        assertFailsWith<AdmissionMessageException> { codec.decode(bounded) }
        assertFailsWith<AdmissionMessageException> { BoundedTradingCodec().decode(bytes) }
        assertFailsWith<AdmissionMessageException> { codec.decode(reply) }
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(bytes) }
    }

    @Test
    fun `truncation concatenation incorrect headers lengths offsets and oversized frames fail before a command`() {
        val bytes = codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch()))
        for (length in listOf(0, 7, 8, bytes.size - 1)) {
            assertFailsWith<AdmissionMessageException> { codec.decode(bytes.copyOf(length)) }
        }
        for (index in listOf(0, 2, 4, 6)) {
            assertFailsWith<AdmissionMessageException> { codec.decode(bytes.copyOf().also { it[index] = 99 }) }
        }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes + bytes) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes, -1, bytes.size) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes, 1, bytes.size) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes, Int.MAX_VALUE, Int.MAX_VALUE) }
        assertEquals(32_768, SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
        assertFailsWith<AdmissionMessageException> { codec.decode(ByteArray(32_769)) }
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(ByteArray(32_769)) }
    }

    @Test
    fun `missing command body correlation and every required nested dispatch field are rejected`() {
        val valid = command(codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch())))
        assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, valid.toBuilder().clearCorrelationId().build())) }
        assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, valid.toBuilder().clearBody().build())) }
        for ((path, incomplete) in missingRequired(valid.apply)) {
            val bytes =
                frame(
                    1,
                    valid
                        .toBuilder()
                        .setApply(
                            incomplete as com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch,
                        ).build(),
                )
            assertFailsWith<AdmissionMessageException>(path) { codec.decode(bytes) }
        }
        val ack = command(codec.encode(1, SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(dispatch().stream, 1, context))))
        for ((path, incomplete) in missingRequired(ack.recordAck)) {
            val bytes =
                frame(
                    1,
                    ack
                        .toBuilder()
                        .setRecordAck(
                            incomplete as com.exchange.core.api.trading.infrastructure.codec.generated.SplitAppliedAck,
                        ).build(),
                )
            assertFailsWith<AdmissionMessageException>(path) { codec.decode(bytes) }
        }
    }

    @Test
    fun `직접 presence 검사는 스키마 전체 필드를 분류하고 두 계약의 모든 필수 필드 누락을 거절한다`() {
        val requiredFields =
            mapOf(
                "SplitDispatch" to
                    setOf(
                        "format_version",
                        "stream",
                        "dispatch_sequence",
                        "admission_sequence",
                        "market_admission_sequence",
                        "order",
                        "reservation",
                        "context",
                    ),
                "SplitDispatchStream" to
                    setOf("funds_lineage", "matching_lineage", "market_id", "direction", "ownership_epoch", "configuration_version"),
                "SplitOrderInput" to setOf("market_id", "order_id", "user_id", "side", "order_type", "time_in_force"),
                "SplitMarketContext" to
                    setOf(
                        "market_id",
                        "base_asset_id",
                        "quote_asset_id",
                        "base_asset_scale",
                        "price_tick",
                        "quantity_step",
                        "fee_policy",
                        "ordinal",
                    ),
                "SplitReservation" to
                    setOf(
                        "market_id",
                        "order_id",
                        "user_id",
                        "side",
                        "asset_id",
                        "reserved_amount",
                        "remaining_amount",
                        "fee_policy",
                        "initial_fee_reserve_amount",
                        "remaining_fee_reserve_amount",
                        "status",
                        "fee_remainder",
                    ),
                "SplitLineage" to setOf("high", "low"),
            )
        val optionalFields =
            mapOf(
                "SplitDispatch" to setOf("input_kind", "cancellation"),
                "SplitDispatchStream" to emptySet(),
                "SplitOrderInput" to setOf("price", "quantity", "quote_budget", "expires_at_epoch_millis"),
                "SplitMarketContext" to setOf("market_order_protection_bps", "policy_context", "initial_order_rules"),
                "SplitReservation" to
                    setOf("released_amount", "limit_price", "initial_quantity", "remaining_quantity", "order_type", "quote_budget"),
                "SplitLineage" to emptySet(),
            )
        assertEquals(requiredFields.keys, optionalFields.keys)
        for (version in 1..2) {
            val reader = SplitOrderDeliveryCodec(version)
            val original = dispatch().copy(inputContractVersion = version)
            val valid = command(reader.encode(91, SplitOrderDeliveryCommand.Apply(original)))
            assertTrue(
                valid.apply.context.descriptorForType
                    .isReservedNumber(10),
            )
            val messages =
                listOf(
                    valid.apply,
                    valid.apply.stream,
                    valid.apply.order,
                    valid.apply.context,
                    valid.apply.reservation,
                    valid.apply.stream.fundsLineage,
                )
            for (message in messages) {
                val type = message.descriptorForType
                val required = requiredFields.getValue(type.name)
                val optional = optionalFields.getValue(type.name)
                assertTrue(required.intersect(optional).isEmpty(), type.name)
                assertEquals(type.fields.map { it.name }.toSet(), required + optional, type.name)
            }
            assertEquals(SplitOrderDeliveryEnvelope(91, SplitOrderDeliveryCommand.Apply(original)), reader.decode(frame(1, valid, version)))
            val damaged = missingTypedRequired(valid.apply, requiredFields)
            // stream 안의 funds/matching lineage는 같은 두 필드를 각각 검사한다.
            assertEquals(requiredFields.values.sumOf { it.size } + requiredFields.getValue("SplitLineage").size, damaged.size)
            for ((path, incomplete) in damaged) {
                val wire = valid.toBuilder().setField(valid.descriptorForType.findFieldByName("apply"), incomplete).build()
                assertFailsWith<AdmissionMessageException>("v$version $path") { reader.decode(frame(1, wire, version)) }
            }
        }
    }

    @Test
    fun `시장가 BUY SELL과 취소는 선택 필드를 유지하고 보호 비율과 예약 예산의 경계를 검증한다`() {
        for (version in 1..2) {
            val reader = SplitOrderDeliveryCodec(version)
            for (side in listOf(Side.BUY, Side.SELL)) {
                for (protection in listOf(0, 9_999)) {
                    val original = marketDispatch(version, side, protection)
                    val inputs = if (version == 2) listOf(original, cancellation(original)) else listOf(original)
                    for (input in inputs) {
                        val delivery = SplitOrderDeliveryCommand.Apply(input)
                        val bytes = reader.encode(91, delivery)
                        assertEquals(SplitOrderDeliveryEnvelope(91, delivery), reader.decode(bytes))
                        val wire = command(bytes)
                        assertFalse(wire.apply.order.hasPrice())
                        assertFalse(wire.apply.reservation.hasLimitPrice())
                        assertEquals(side == Side.BUY, wire.apply.order.hasQuoteBudget())
                        assertEquals(side == Side.SELL, wire.apply.order.hasQuantity())
                        for (invalid in listOf(-1, 10_000)) {
                            val damaged =
                                wire.apply.toBuilder().setContext(
                                    wire.apply.context
                                        .toBuilder()
                                        .setMarketOrderProtectionBps(invalid),
                                )
                            assertFailsWith<AdmissionMessageException> {
                                reader.decode(frame(1, wire.toBuilder().setApply(damaged).build(), version))
                            }
                        }
                        if (side == Side.BUY) {
                            val damaged =
                                wire.apply.toBuilder().setReservation(
                                    wire.apply.reservation
                                        .toBuilder()
                                        .setQuoteBudget(0),
                                )
                            assertFailsWith<AdmissionMessageException> {
                                reader.decode(frame(1, wire.toBuilder().setApply(damaged).build(), version))
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `required reply identity fields remain required even when their numeric value is zero`() {
        val valid = response(codec.encodeReply(reply("DESCRIBED")))
        for ((path, incomplete) in missingRequired(valid, setOf("ack", "expected_sequence", "control", "lifecycle"))) {
            assertFailsWith<AdmissionMessageException>(path) { codec.decodeReply(frame(2, incomplete)) }
        }
        assertEquals(
            0L,
            codec.decodeReply(codec.encodeReply(reply("DESCRIBED").copy(correlationId = 0, appliedLogPosition = 0))).correlationId,
        )
    }

    @Test
    fun `unknown fields and enum values are rejected at every typed nesting level`() {
        val valid = command(codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch())))
        for ((path, damaged) in unknownFields(valid)) {
            assertFailsWith<AdmissionMessageException>(path) { codec.decode(frame(1, damaged)) }
        }
        val unknownDirection =
            valid.apply.stream
                .toBuilder()
                .setDirectionValue(99)
                .build()
        val unknownSide =
            valid.apply.order
                .toBuilder()
                .setSideValue(99)
                .build()
        val unspecifiedSide =
            valid.apply.order
                .toBuilder()
                .setSide(WireSide.SIDE_UNSPECIFIED)
                .build()
        val unknownFee =
            valid.apply.context.feePolicy
                .toBuilder()
                .setFeeTierValue(99)
                .build()
        val unknownStatus =
            valid.apply.reservation
                .toBuilder()
                .setStatusValue(99)
                .build()
        val inputs =
            listOf(
                valid.apply
                    .toBuilder()
                    .setStream(unknownDirection)
                    .build(),
                valid.apply
                    .toBuilder()
                    .setOrder(unknownSide)
                    .build(),
                valid.apply
                    .toBuilder()
                    .setOrder(unspecifiedSide)
                    .build(),
                valid.apply
                    .toBuilder()
                    .setContext(
                        valid.apply.context
                            .toBuilder()
                            .setFeePolicy(unknownFee),
                    ).build(),
                valid.apply
                    .toBuilder()
                    .setReservation(unknownStatus)
                    .build(),
            )
        for (input in inputs) {
            assertFailsWith<AdmissionMessageException> {
                codec.decode(
                    frame(1, valid.toBuilder().setApply(input).build()),
                )
            }
        }
        val reply = response(codec.encodeReply(reply("DESCRIBED")))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, reply.toBuilder().setRoleValue(99).build())) }
        assertFailsWith<AdmissionMessageException> {
            codec.decodeReply(frame(2, reply.toBuilder().setRole(SplitRole.SPLIT_ROLE_UNSPECIFIED).build()))
        }
    }

    @Test
    fun `invalid domain constructor combinations and numeric ranges are not normalized`() {
        val valid = command(codec.encode(91, SplitOrderDeliveryCommand.Apply(dispatch())))
        val input = valid.apply
        val invalid =
            listOf(
                input.toBuilder().setFormatVersion(2),
                input.toBuilder().setDispatchSequence(0),
                input.toBuilder().setAdmissionSequence(-1),
                input.toBuilder().setMarketAdmissionSequence(0),
                input.toBuilder().setStream(input.stream.toBuilder().setOwnershipEpoch(0)),
                input.toBuilder().setStream(input.stream.toBuilder().setConfigurationVersion(-1)),
                input.toBuilder().setStream(input.stream.toBuilder().setMatchingLineage(input.stream.fundsLineage)),
                input.toBuilder().setOrder(input.order.toBuilder().setPrice(0)),
                input.toBuilder().setOrder(input.order.toBuilder().setQuantity(0)),
                input.toBuilder().setContext(input.context.toBuilder().setOrdinal(-1)),
                input.toBuilder().setContext(input.context.toBuilder().setBaseAssetScale(19)),
                input.toBuilder().setContext(input.context.toBuilder().setQuoteAssetId(input.context.baseAssetId)),
                input.toBuilder().setContext(
                    input.context.toBuilder().setFeePolicy(
                        input.context.feePolicy
                            .toBuilder()
                            .setMakerPpm(1_000_001),
                    ),
                ),
                input.toBuilder().setContext(
                    input.context.toBuilder().setFeePolicy(
                        input.context.feePolicy
                            .toBuilder()
                            .setScheduleVersion(0),
                    ),
                ),
                input.toBuilder().setReservation(input.reservation.toBuilder().setRemainingQuantity(7)),
                input.toBuilder().setReservation(input.reservation.toBuilder().setRemainingAmount(0)),
                input.toBuilder().setReservation(input.reservation.toBuilder().setRemainingFeeReserveAmount(10)),
                input.toBuilder().setReservation(input.reservation.toBuilder().setFeeRemainder(1_000_000)),
                input.toBuilder().setReservation(input.reservation.toBuilder().setReleasedAmount(1)),
            )
        for ((index, builder) in invalid.withIndex()) {
            assertFailsWith<AdmissionMessageException>(
                "invalid input $index",
            ) { codec.decode(frame(1, valid.toBuilder().setApply(builder).build())) }
        }
        assertFailsWith<IllegalArgumentException> { codec.encode(-1, SplitOrderDeliveryCommand.DescribePeer) }
        assertFailsWith<IllegalArgumentException> {
            codec.encode(1, SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(dispatch().stream, -1, context)))
        }
        val ack = command(codec.encode(1, SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(dispatch().stream, 1, context))))
        assertFailsWith<AdmissionMessageException> {
            codec.decode(frame(1, ack.toBuilder().setRecordAck(ack.recordAck.toBuilder().setThrough(-1)).build()))
        }
        val reply = response(codec.encodeReply(reply("GAP")))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, reply.toBuilder().setExpectedSequence(0).build())) }
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, reply.toBuilder().setAppliedLogPosition(-1).build())) }
    }

    @Test
    fun `utf8 byte limit accepts exactly 256 bytes and refuses one more malformed text blank and nul`() {
        val input = dispatch()
        val maximum = "한".repeat(85) + "a"
        assertEquals(256, maximum.toByteArray(Charsets.UTF_8).size)
        val request = SplitOrderDeliveryCommand.Apply(input.copy(order = input.order.copy(userId = UserId(maximum))))
        assertEquals(request, codec.decode(codec.encode(1, request)).command)
        val wire = command(codec.encode(1, request))
        for (invalid in listOf(maximum + "b", " ", "bad\u0000id")) {
            val damaged =
                wire.apply.toBuilder().setOrder(
                    wire.apply.order
                        .toBuilder()
                        .setUserId(invalid),
                )
            assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, wire.toBuilder().setApply(damaged).build())) }
        }
        for (invalid in listOf(maximum + "b", "bad\u0000id", "\uD800")) {
            val bad = input.copy(order = input.order.copy(userId = UserId(invalid)))
            assertFailsWith<IllegalArgumentException> { codec.encode(1, SplitOrderDeliveryCommand.Apply(bad)) }
        }
        val malformedUtf8 = codec.encode(1, SplitOrderDeliveryCommand.Apply(input))
        val userOffset =
            (8 until malformedUtf8.lastIndex).first {
                malformedUtf8[it] == 'U'.code.toByte() &&
                    malformedUtf8[it + 1] == '1'.code.toByte()
            }
        malformedUtf8[userOffset] = 0xFF.toByte()
        assertFailsWith<AdmissionMessageException> { codec.decode(malformedUtf8) }
        assertFailsWith<IllegalArgumentException> { codec.encode(1, SplitOrderDeliveryCommand.InitializeRole("A".repeat(64))) }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(reply("DESCRIBED").copy(topologySha256 = "a".repeat(63))) }
    }

    @Test
    fun `maximum normal identifiers long sequences and lineages produce a fragmented but bounded frame`() {
        val market = MarketDefinition(MarketId("m".repeat(256)), AssetId("b".repeat(256)), AssetId("q".repeat(256)), 0)
        val fixed = TradingMarketContext(market, policy.copy(scheduleVersion = Long.MAX_VALUE), Int.MAX_VALUE)
        val order =
            OrderAdmissionInput(
                market.marketId,
                TradingIdentifiers.order(ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE), Long.MAX_VALUE),
                UserId("한".repeat(85) + "a"),
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(100),
                Quantity(6),
            )
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                calculator.calculate(market, order.side, order.price, order.quantity, fixed.feePolicySnapshot),
                fixed.feePolicySnapshot,
            )
        val input =
            FundsOrderDispatch(
                FundsDispatchStream(
                    ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE),
                    ClusterLineage(-1, -2),
                    market.marketId,
                    Long.MAX_VALUE,
                    Long.MAX_VALUE,
                ),
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                order,
                reservation,
                fixed,
            )
        val bytes = codec.encode(Long.MAX_VALUE, SplitOrderDeliveryCommand.Apply(input))
        assertTrue(bytes.size > 1376, "maximum identifiers exceed one MTU payload")
        val maximumFrame = SplitOrderDeliveryCodec.maximumDispatchFrameBytes()
        assertTrue(bytes.size <= maximumFrame)
        assertTrue(maximumFrame <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
        assertEquals(SplitOrderDeliveryEnvelope(Long.MAX_VALUE, SplitOrderDeliveryCommand.Apply(input)), codec.decode(bytes))

        val v2 = SplitOrderDeliveryCodec(2)
        val original =
            input.copy(
                dispatchSequence = Long.MAX_VALUE - 1,
                marketAdmissionSequence = Long.MAX_VALUE - 2,
                inputContractVersion = 2,
            )
        val cancel =
            cancellation(original).copy(
                cancel =
                    FundsCancelDispatch(
                        TradingIdentifiers.cancel(original.stream.fundsLineage, Long.MAX_VALUE),
                        RequestToken(original.order.userId, Int.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
                        Long.MAX_VALUE,
                        original.dispatchSequence,
                    ),
            )
        val cancelledBytes = v2.encode(Long.MAX_VALUE, SplitOrderDeliveryCommand.Apply(cancel))
        val cancelMaximumFrame = SplitOrderDeliveryCodec.maximumDispatchFrameBytes(2)
        assertTrue(cancelledBytes.size > bytes.size)
        assertTrue(cancelledBytes.size <= cancelMaximumFrame)
        assertTrue(cancelMaximumFrame <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
        assertEquals(SplitOrderDeliveryEnvelope(Long.MAX_VALUE, SplitOrderDeliveryCommand.Apply(cancel)), v2.decode(cancelledBytes))
        assertEquals(v2.decode(cancelledBytes), v2.decode(ByteArray(9) + cancelledBytes + ByteArray(7), 9, cancelledBytes.size))
        assertFailsWith<AdmissionMessageException> { v2.decode(cancelledBytes.copyOf(cancelledBytes.size - 1)) }
        assertFailsWith<AdmissionMessageException> { v2.decode(cancelledBytes + cancelledBytes) }
        assertFailsWith<AdmissionMessageException> { v2.decode(ByteArray(SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES + 1)) }
    }

    @Test
    fun `integrated execution quarantine and mismatched nested correlations cannot enter split control`() {
        val excluded =
            listOf(
                BoundedTradingCommand.Execution(ExecuteAdmission(source, context.market.marketId, 1, 1)),
                BoundedTradingCommand.Quarantine(1, "STATE_MISMATCH"),
            )
        for (control in excluded) {
            assertFailsWith<IllegalArgumentException> { codec.encode(91, SplitOrderDeliveryCommand.Control(control)) }
            val bytes = BoundedTradingCodec().encode(91, control)
            val nested =
                com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand.parser().parseFrom(
                    bytes,
                    8,
                    bytes.size - 8,
                )
            val wire =
                SplitDeliveryCommand
                    .newBuilder()
                    .setCorrelationId(91)
                    .setControl(nested)
                    .build()
            assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, wire)) }
        }
        val valid = command(codec.encode(91, SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)))
        assertFailsWith<AdmissionMessageException> {
            codec.decode(frame(1, valid.toBuilder().setControl(valid.control.toBuilder().setCorrelationId(92)).build()))
        }
        assertFailsWith<IllegalArgumentException> {
            codec.encodeReply(
                reply("ACCEPTED").copy(control = BoundedTradingReply(92, "ACCEPTED", 1)),
            )
        }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(reply("DESCRIBED").copy(role = TradingServiceRole.INTEGRATED)) }
    }

    private fun dispatch(side: Side = Side.BUY): FundsOrderDispatch {
        val order =
            OrderAdmissionInput(
                context.market.marketId,
                TradingIdentifiers.order(source, 5),
                UserId("U1"),
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(100),
                Quantity(6),
            )
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                calculator.calculate(context.market, side, order.price, order.quantity, policy),
                policy,
            )
        return FundsOrderDispatch(FundsDispatchStream(source, matching, order.marketId, 13, 19), 3, 5, 3, order, reservation, context)
    }

    private fun reply(code: String): SplitOrderDeliveryReply =
        SplitOrderDeliveryReply(91, code, TradingServiceRole.MATCHING, matching, topology, 8192, lifecycle = TradingLifecycle.RUNNING.name)

    private fun compactLimitInputs(side: Side): List<FundsOrderDispatch> {
        val anchor = dispatch(side).copy(inputContractVersion = 2)
        return List(64) { index ->
            val admissionSequence = 15_000_000L + index * 2
            val user = if (index == 5) UserId("매매회원") else UserId("member$index")
            val id = TradingIdentifiers.order(source, admissionSequence)
            anchor.copy(
                dispatchSequence = 14_000_000L + index,
                admissionSequence = admissionSequence,
                marketAdmissionSequence = 12_000_000L + index,
                order = anchor.order.copy(orderId = id, userId = user),
                reservation = anchor.reservation.copy(orderId = id, userId = user),
            )
        }
    }

    private fun compactMarketInputs(side: Side): List<FundsOrderDispatch> {
        val anchor = marketDispatch(2, side, 1_000)
        return List(64) { index ->
            val admissionSequence = 11L + index * 2
            val user = UserId("사용자$index")
            val id = TradingIdentifiers.order(source, admissionSequence)
            val amount = Amount(if (side == Side.BUY) 300L + index else 6L + index * 3)
            val budget = if (side == Side.BUY) amount else null
            val quantity = if (side == Side.SELL) Quantity(amount.value) else null
            anchor.copy(
                dispatchSequence = 5L + index,
                admissionSequence = admissionSequence,
                marketAdmissionSequence = 3L + index,
                order = anchor.order.copy(orderId = id, userId = user, quantity = quantity, quoteBudget = budget),
                reservation =
                    anchor.reservation.copy(
                        orderId = id,
                        userId = user,
                        order =
                            if (side == Side.BUY) {
                                ReservedMarketBuy(amount)
                            } else {
                                ReservedMarketSell(requireNotNull(quantity))
                            },
                        reservedAmount = amount,
                        remainingAmount = amount,
                    ),
            )
        }
    }

    private fun marketDispatch(
        version: Int,
        side: Side,
        protection: Int,
    ): FundsOrderDispatch {
        val fixed = context.copy(market = context.market.copy(marketOrderProtectionBps = protection))
        val quantity = if (side == Side.SELL) Quantity(6) else null
        val budget = if (side == Side.BUY) Amount(300) else null
        val original = dispatch(side)
        val order =
            original.order.copy(
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                quantity = quantity,
                quoteBudget = budget,
            )
        val requirement = calculator.calculate(fixed.market, side, null, quantity, policy, OrderType.MARKET, budget)
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                side,
                null,
                quantity,
                requirement,
                policy,
                OrderType.MARKET,
                budget,
            )
        return original.copy(order = order, reservation = reservation, context = fixed, inputContractVersion = version)
    }

    private fun cancellation(original: FundsOrderDispatch): FundsOrderDispatch =
        original.copy(
            dispatchSequence = original.dispatchSequence + 1,
            cancel =
                FundsCancelDispatch(
                    TradingIdentifiers.cancel(original.stream.fundsLineage, 7),
                    RequestToken(original.order.userId, 2, 11, 13),
                    7,
                    original.dispatchSequence,
                ),
        )

    private fun command(bytes: ByteArray): SplitDeliveryCommand = SplitDeliveryCommand.parser().parseFrom(bytes, 8, bytes.size - 8)

    private fun response(bytes: ByteArray): SplitDeliveryReply = SplitDeliveryReply.parser().parseFrom(bytes, 8, bytes.size - 8)

    private fun compressedDispatchFrame(plain: ByteArray): ByteArray {
        val plainBody = plain.copyOfRange(8, plain.size)
        val compressed = LZ4Factory.fastestJavaInstance().fastCompressor().compress(plainBody)
        val body = ByteArray(Short.SIZE_BYTES + compressed.size)
        ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).putShort(plainBody.size.toShort())
        compressed.copyInto(body, Short.SIZE_BYTES)
        return frame(1, body, 0x4002)
    }

    private fun frame(
        kind: Int,
        message: Message,
        version: Int = 1,
    ): ByteArray = frame(kind, message.toByteArray(), version)

    private fun frame(
        kind: Int,
        body: ByteArray,
        version: Int,
    ): ByteArray {
        val bytes = ByteArray(8 + body.size)
        ByteBuffer
            .wrap(
                bytes,
            ).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(body.size.toShort())
            .putShort(kind.toShort())
            .putShort(88)
            .putShort(version.toShort())
        body.copyInto(bytes, 8)
        return bytes
    }

    private fun varint(value: Long): ByteArray {
        require(value >= 0)
        val bytes = mutableListOf<Byte>()
        var remainder = value
        while (remainder > 127) {
            bytes += ((remainder and 127) or 128).toByte()
            remainder = remainder ushr 7
        }
        bytes += remainder.toByte()
        return bytes.toByteArray()
    }

    private fun lengthDelimited(
        number: Int,
        body: ByteArray,
    ): ByteArray = varint(number * 8L + 2) + varint(body.size.toLong()) + body

    /** 원본의 한 필드만 바꾸며 반복 메시지의 마지막 행까지 같은 진입점으로 검사한다. */
    private fun malformedFields(
        message: Message,
        replacement: (FieldDescriptor) -> ByteArray?,
    ): List<Pair<String, ByteArray>> {
        val result = mutableListOf<Pair<String, ByteArray>>()
        for ((field, value) in message.allFields) {
            val damaged = replacement(field)
            val nested = field.javaType == FieldDescriptor.JavaType.MESSAGE
            if (damaged == null && !nested) continue
            val preserved =
                message
                    .toBuilder()
                    .clearField(field)
                    .build()
                    .toByteArray()
            if (damaged != null) result += "${message.descriptorForType.name}.${field.name}" to (preserved + damaged)
            if (!nested) continue
            val children = if (field.isRepeated) (value as List<*>).map { it as Message } else listOf(value as Message)
            for ((index, child) in children.withIndex()) {
                for ((path, body) in malformedFields(child, replacement)) {
                    var rebuilt = preserved
                    for ((position, sibling) in children.withIndex()) {
                        rebuilt += lengthDelimited(field.number, if (position == index) body else sibling.toByteArray())
                    }
                    result += "${message.descriptorForType.name}.${field.name}[$index].$path" to rebuilt
                }
            }
        }
        return result
    }

    private fun missingRequired(
        message: Message,
        optional: Set<String> = emptySet(),
    ): List<Pair<String, Message>> {
        val result = mutableListOf<Pair<String, Message>>()
        for ((field, value) in message.allFields) {
            if (field.name !in optional && field.name != "released_amount") {
                result += "${message.descriptorForType.name}.${field.name}" to message.toBuilder().clearField(field).build()
            }
            if (value is Message) {
                for ((path, nested) in missingRequired(value)) result += path to message.toBuilder().setField(field, nested).build()
            }
        }
        return result
    }

    private fun missingTypedRequired(
        message: Message,
        requiredByType: Map<String, Set<String>>,
    ): List<Pair<String, Message>> {
        val result = mutableListOf<Pair<String, Message>>()
        val type = message.descriptorForType
        for (name in requiredByType[type.name].orEmpty()) {
            val field = requireNotNull(type.findFieldByName(name))
            assertTrue(message.hasField(field), "${type.name}.$name must be present in the valid fixture")
            result += "${type.name}.$name" to message.toBuilder().clearField(field).build()
        }
        for ((field, value) in message.allFields) {
            if (value is Message) {
                for ((path, nested) in missingTypedRequired(value, requiredByType)) {
                    result += "${type.name}.${field.name}.$path" to message.toBuilder().setField(field, nested).build()
                }
            }
        }
        return result
    }

    private fun unknownFields(message: Message): List<Pair<String, Message>> {
        val unknown =
            UnknownFieldSet
                .newBuilder()
                .addField(
                    127,
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addVarint(1)
                        .build(),
                ).build()
        val result = mutableListOf(message.descriptorForType.name to message.toBuilder().setUnknownFields(unknown).build())
        for ((field, value) in message.allFields) {
            if (value is Message) {
                for ((path, nested) in unknownFields(value)) result += path to message.toBuilder().setField(field, nested).build()
            }
        }
        return result
    }
}
