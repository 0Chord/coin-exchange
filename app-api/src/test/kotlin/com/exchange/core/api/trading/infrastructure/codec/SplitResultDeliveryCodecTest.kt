package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEffect
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEvent
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingOutcome
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResult
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResultBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderDisposition
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultStream
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRole
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitTradeExecuted
import com.exchange.core.api.trading.infrastructure.codec.result.CompactGtcProofFixture
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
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
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.CodedInputStream
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import net.jpountz.lz4.LZ4Factory
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SplitResultDeliveryCodecTest {
    private val codec = SplitResultDeliveryCodec()
    private val cancellationCodec = SplitResultDeliveryCodec(inputContractVersion = 2)
    private val compressedCodec = SplitResultDeliveryCodec(inputContractVersion = 2, batchCompressionEnabled = true)
    private val funds = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val policy =
        TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.VVIP, 17, MakerTakerFeeRates(FeeRate(7_000), FeeRate(15_000)))
    private val context = TradingMarketContext(MarketDefinition(MarketId("X-Q"), AssetId("X"), AssetId("Q"), 0), policy, 7)
    private val stream = MatchingResultStream(matching, funds, context.market.marketId, 13, 19)
    private val reservations = OrderReservationCalculator(TradingFeeReserveCalculator())
    private val resultFieldPresence =
        mapOf(
            SplitMatchingResult.getDescriptor() to
                (
                    setOf(
                        "format_version",
                        "stream",
                        "result_sequence",
                        "input",
                        "outcome",
                        "engine_sequence_before",
                        "engine_sequence_after",
                        "event_count",
                    ) to setOf("reason", "events", "effects", "expired_at_epoch_millis")
                ),
            SplitResultStream.getDescriptor() to
                (
                    setOf(
                        "matching_lineage",
                        "funds_lineage",
                        "market_id",
                        "direction",
                        "ownership_epoch",
                        "configuration_version",
                    ) to emptySet()
                ),
            SplitMatchingEffect.getDescriptor() to
                (setOf("origin", "disposition") to setOf("before_quantity", "after_quantity", "input_origin")),
            SplitTradeExecuted.getDescriptor() to
                (
                    setOf(
                        "market_id",
                        "engine_sequence",
                        "maker_order_id",
                        "taker_order_id",
                        "maker_user_id",
                        "taker_user_id",
                        "side",
                        "price",
                        "quantity",
                    ) to emptySet()
                ),
        )

    @Test
    fun `배치는 전체 결과를 순번대로 보존하고 간격이 있는 결과를 거절한다`() {
        val first = versionTwo(result(0))
        val second = versionTwo(result(1))
        val batch = SplitResultDeliveryCommand.ApplyBatch(listOf(first, second))
        val bytes = cancellationCodec.encode(91, batch)
        assertEquals(SplitResultDeliveryEnvelope(91, batch), cancellationCodec.decode(bytes))
        assertFailsWith<IllegalArgumentException> { codec.encode(91, batch) }
        assertFailsWith<IllegalArgumentException> {
            cancellationCodec.encode(91, SplitResultDeliveryCommand.ApplyBatch(listOf(first, versionTwo(result(2)))))
        }

        val wire = command(bytes)
        val one = wire.applyBatch.getResults(0)
        val two = wire.applyBatch.getResults(1)
        val skipped = wire.applyBatch.toBuilder().setResults(1, two.toBuilder().setResultSequence(3))
        val oversized = SplitMatchingResultBatch.newBuilder().addAllResults(List(65) { one })
        for (invalid in listOf(skipped, oversized)) {
            val bad = frame(1, wire.toBuilder().setApplyBatch(invalid).build(), 2)
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(bad) }
        }
    }

    @Test
    fun `64건 배치를 보존하고 65건은 송신과 wire 경계에서 거절한다`() {
        val results = List(64) { versionTwo(result(it)) }
        val batch = SplitResultDeliveryCommand.ApplyBatch(results)
        val bytes = cancellationCodec.encode(91, batch)
        assertEquals(SplitResultDeliveryEnvelope(91, batch), cancellationCodec.decode(bytes))
        assertTrue(bytes.size <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)

        val excessive = results + versionTwo(result(64))
        assertFailsWith<IllegalArgumentException> { cancellationCodec.encode(91, SplitResultDeliveryCommand.ApplyBatch(excessive)) }
        val wire = command(bytes)
        val next = command(cancellationCodec.encode(92, SplitResultDeliveryCommand.Apply(excessive.last()))).apply
        val invalid = wire.toBuilder().setApplyBatch(wire.applyBatch.toBuilder().addResults(next)).build()
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(frame(1, invalid, 2)) }
    }

    @Test
    fun `압축은 opt in 한 8건부터 적용하고 기본 프레임과 7건 bytes는 보존한다`() {
        for (count in listOf(7, 8)) {
            val batch = SplitResultDeliveryCommand.ApplyBatch(List(count) { versionTwo(result(it)) })
            val plain = cancellationCodec.encode(91, batch)
            val encoded = compressedCodec.encode(91, batch)
            assertEquals(0, flags(plain))
            if (count == 7) {
                assertEquals(0, flags(encoded))
                assertContentEquals(plain, encoded)
            } else {
                assertEquals(3, flags(encoded))
                assertTrue(encoded.size < plain.size)
                val header = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(encoded.size - 12, header.getInt(8))
                assertEquals(plain.size - 12, header.getInt(12))
            }
            val expected = SplitResultDeliveryEnvelope(91, batch)
            assertEquals(expected, compressedCodec.decode(encoded))
            assertEquals(expected, cancellationCodec.decode(encoded))
            assertContentEquals(encoded, compressedCodec.encode(91, cancellationCodec.decode(encoded).command))
        }
    }

    @Test
    fun `기존 압축 프레임에서 64건의 매칭 결과와 원본 예약을 복원한다`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/trading/delivery/compact-v2.bin")).use { it.readBytes() }
        val results = compactResults(64)
        val expected = SplitResultDeliveryCommand.ApplyBatch(results)
        assertEquals(SplitResultDeliveryEnvelope(91, expected), cancellationCodec.decode(bytes))
        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
        assertContentEquals(uncompressedCompactFrame(bytes), uncompressedCompactFrame(encoded))
    }

    @Test
    fun `동일 지정가 전량 체결 64건과 96건은 최초 예약과 maker 잔량을 그대로 복원한다`() {
        for (count in listOf(64, 96)) {
            val results = compactResults(count)
            val command = SplitResultDeliveryCommand.ApplyBatch(results)
            val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
            assertEquals(11, flags(encoded))
            val expected = SplitResultDeliveryEnvelope(91, command)
            val padded = byteArrayOf(1, 2, 3) + encoded + byteArrayOf(4)
            assertEquals(expected, cancellationCodec.decode(padded, 3, encoded.size, allowImmediateLimitCompact = false))
            assertEquals(expected, cancellationCodec.decode(uncompressedCompactFrame(encoded)))
            assertContentEquals(encoded, cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size))
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size - 1))
            assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
            if (count == 64) {
                assertEquals(0, flags(cancellationCodec.encode(91, command)))
                assertTrue(encoded.size < compressedCodec.encode(91, command).size)
            } else {
                assertFailsWith<IllegalArgumentException> { cancellationCodec.encode(91, command) }
            }
        }
    }

    @Test
    fun `32건 GTC 압축은 허용한 경우에만 송신하며 두 순번 형식을 그대로 복원한다`() {
        for (offset in listOf(0L, 1L)) {
            val results = compactResults(32, resultSequenceOffset = offset)
            val command = SplitResultDeliveryCommand.ApplyBatch(results)
            val expected = SplitResultDeliveryEnvelope(91, command)
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
            val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700, allowCompactGtc32 = true))
            val sequenceFlag = if (offset == 0L) 0 else 0x20
            assertEquals(21 or sequenceFlag, flags(encoded))
            val plain = uncompressedCompactFrame(encoded)
            assertEquals(20 or sequenceFlag, flags(plain))
            assertEquals(expected, cancellationCodec.decode(encoded))
            assertEquals(expected, cancellationCodec.decode(plain))
            assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(encoded, allowCompactGtc32 = false) }
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size - 1, allowCompactGtc32 = true))

            val oldFlag = plain.copyOf()
            ByteBuffer.wrap(oldFlag).order(ByteOrder.LITTLE_ENDIAN).putShort(6, (10 or sequenceFlag).toShort())
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(oldFlag) }
            plain[SplitResultDeliveryCodec.HEADER_BYTES + 1] = 64 // The correlation ID and this count each use one byte.
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(plain) }
        }
    }

    @Test
    fun `GTC 압축의 공통 원본 검증을 한 번 해도 모든 크기와 순번을 복원한다`() {
        val proof = CompactGtcProofFixture()
        val candidate = proof.codec
        var proved = 0L
        for (count in listOf(32, 64, 96)) {
            for (side in Side.entries) {
                for (offset in listOf(0L, 1L)) {
                    val results = compactResults(count, side = side, resultSequenceOffset = offset)
                    val encoded =
                        assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 8_192, allowCompactGtc32 = true))
                    val ordinary = SplitResultDeliveryCommand.ApplyBatch(results)
                    for (frame in listOf(encoded, uncompressedCompactFrame(encoded))) {
                        val decoded = candidate.decode(frame)
                        assertEquals(SplitResultDeliveryEnvelope(91, ordinary), decoded)
                        assertEquals(cancellationCodec.decode(frame), decoded)
                        if (count <= SplitResultDeliveryCodec.MAX_BATCH_ENTRIES) {
                            assertContentEquals(cancellationCodec.encode(91, ordinary), candidate.encode(91, decoded.command))
                        }
                        proved += count
                    }
                }
            }
        }
        val ioc = compactResults(64, limitIoc = { it == 63 })
        val mixedFrame = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, ioc, 8_192))
        assertEquals(cancellationCodec.decode(mixedFrame), candidate.decode(mixedFrame))
        assertEquals(proved, proof.provenRows)
    }

    @Test
    fun `GTC 압축 원본 검사 재사용 중 잘못된 스트림과 마지막 행을 거절한다`() {
        val results = compactResults(32)
        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 8_192, allowCompactGtc32 = true))
        val plain = uncompressedCompactFrame(encoded)
        val headerBytes = SplitResultDeliveryCodec.HEADER_BYTES
        val body = CodedInputStream.newInstance(plain, headerBytes, plain.size - headerBytes)
        repeat(4) { body.readUInt64() } // Correlation, count, first result sequence, and first engine sequence.
        val wireStream = body.readByteArray()
        val streamStart = headerBytes + body.totalBytesRead - wireStream.size
        val parsed = SplitResultStream.parseFrom(wireStream)
        val differentMarket =
            parsed
                .toBuilder()
                .setMarketId("Y-Q")
                .build()
                .toByteArray()
        val differentEpoch =
            parsed
                .toBuilder()
                .setOwnershipEpoch(parsed.ownershipEpoch + 1)
                .build()
                .toByteArray()
        assertEquals(wireStream.size, differentMarket.size)
        assertEquals(wireStream.size, differentEpoch.size)
        val wrongMarket = plain.copyOf().also { differentMarket.copyInto(it, streamStart) }
        val wrongEpoch = plain.copyOf().also { differentEpoch.copyInto(it, streamStart) }

        body.readUInt64() // Origin count.
        body.readByteArray() // Anchor dispatch.
        val firstDelta = headerBytes + body.totalBytesRead
        body.readSInt64()
        val afterFirstDelta = headerBytes + body.totalBytesRead
        val duplicateOrigin = plain.copyOfRange(0, firstDelta) + byteArrayOf(0) + plain.copyOfRange(afterFirstDelta, plain.size)
        val truncatedLastRow = plain.copyOf(plain.size - 1)
        val trailingBytes = plain + byteArrayOf(0)
        val proof = CompactGtcProofFixture()
        val candidate = proof.codec
        for (invalid in listOf(wrongMarket, wrongEpoch, duplicateOrigin, truncatedLastRow, trailingBytes)) {
            ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(8, invalid.size - headerBytes)
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(invalid) }
            assertFailsWith<AdmissionMessageException> { candidate.decode(invalid) }
        }
        assertEquals(0L, proof.provenRows)
        assertEquals(cancellationCodec.decode(plain), candidate.decode(plain))
        assertEquals(32L, proof.provenRows)
    }

    @Test
    fun `32건 GTC 압축을 켜도 다른 주문과 기존 묶음의 형식은 유지한다`() {
        val legacy = compactResults(64)
        val encodedLegacy = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, legacy, 2_700))
        assertContentEquals(encodedLegacy, cancellationCodec.tryEncodeCompactBatch(91, legacy, 2_700, allowCompactGtc32 = true))
        assertEquals(
            SplitResultDeliveryEnvelope(91, SplitResultDeliveryCommand.ApplyBatch(legacy)),
            cancellationCodec.decode(encodedLegacy),
        )

        val ioc = compactResults(32, limitIoc = { it == 31 })
        val fok = ioc.dropLast(1) + fokResult(ioc.last(), filled = true)
        for (results in listOf(ioc, fok, compactMarketResults(32, Side.BUY))) {
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700, allowMarket = true, allowCompactGtc32 = true))
            val command = SplitResultDeliveryCommand.ApplyBatch(results)
            assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(cancellationCodec.encode(91, command)))
        }
    }

    @Test
    fun `지정가 IOC와 혼합 묶음의 주문 조건 전체 체결 및 순번을 복원한다`() {
        val patterns = listOf<(Int) -> Boolean>({ true }, { it % 2 == 0 }, { it % 2 != 0 })
        for (side in Side.entries) {
            for (count in listOf(64, 96)) {
                for (limitIoc in patterns) {
                    val results = compactResults(count, side = side, limitIoc = limitIoc)
                    val command = SplitResultDeliveryCommand.ApplyBatch(results)
                    val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
                    val expected = SplitResultDeliveryEnvelope(91, command)
                    assertEquals(15, flags(encoded))
                    assertEquals(expected, cancellationCodec.decode(encoded))
                    val plain = uncompressedCompactFrame(encoded)
                    assertEquals(expected, cancellationCodec.decode(plain))
                    assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
                    assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(encoded, allowImmediateLimitCompact = false) }
                    assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(plain, allowImmediateLimitCompact = false) }
                    assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size - 1))
                    if (count == 64) {
                        assertTrue(encoded.size < compressedCodec.encode(91, command).size)
                    }
                }
            }
        }
    }

    @Test
    fun `GTD 만료 원문과 초기 마감 거절을 전송과 스냅샷에 보존한다`() {
        val deadline = 5_000L
        val admitted = input(1, quantity = 3).copy(inputContractVersion = 2)
        val gtd = admitted.copy(order = admitted.order.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = deadline))
        val remaining = Quantity(2)
        val expiration =
            MatchingResultEnvelope(
                stream,
                resultSequence = 3,
                input = gtd,
                outcome = MatchingOutcome.EXPIRED,
                reason = null,
                engineSequenceBefore = 2,
                engineSequenceAfter = 3,
                events = listOf(OrderCancelled(stream.marketId, 3, gtd.order.orderId, gtd.order.userId, remaining)),
                effects = listOf(MatchingOrderEffect(gtd, remaining, Quantity.ZERO, MatchingOrderDisposition.EXPIRED)),
                expiredAtEpochMillis = deadline,
            )
        val lateInput =
            MatchingResultEnvelope(
                stream,
                resultSequence = 2,
                input = gtd,
                outcome = MatchingOutcome.NOT_EXECUTED,
                reason = MatchingNotExecutedReason.EXPIRED,
                engineSequenceBefore = 1,
                engineSequenceAfter = 1,
                events = emptyList(),
                effects = listOf(MatchingOrderEffect(gtd, gtd.order.quantity, gtd.order.quantity, MatchingOrderDisposition.NOT_EXECUTED)),
                expiredAtEpochMillis = deadline,
            )
        assertNull(expiration.dispatchedInput)
        assertEquals(gtd, lateInput.dispatchedInput)
        for (result in listOf(expiration, lateInput)) {
            val apply = SplitResultDeliveryCommand.Apply(result)
            val bytes = cancellationCodec.encode(29, apply)
            assertEquals(SplitResultDeliveryEnvelope(29, apply), cancellationCodec.decode(bytes))
            val wire = command(bytes)
            val early = wire.apply.toBuilder().setExpiredAtEpochMillis(deadline - 1)
            assertFailsWith<AdmissionMessageException> {
                cancellationCodec.decode(frame(1, wire.toBuilder().setApply(early).build(), version = 2))
            }

            val snapshots = MatchingResultSnapshotCodec()
            val snapshot = ByteArrayOutputStream()
            snapshots.writeResult(DataOutputStream(snapshot), result, 2)
            assertEquals(
                result,
                snapshots.readResult(DataInputStream(ByteArrayInputStream(snapshot.toByteArray())), gtd.stream, context, 1, 2),
            )
        }
        val wake = SplitResultDeliveryCommand.ExpireDue
        assertEquals(SplitResultDeliveryEnvelope(31, wake), cancellationCodec.decode(cancellationCodec.encode(31, wake)))
        assertFailsWith<IllegalArgumentException> { codec.encode(31, wake) }
    }

    @Test
    fun `만료 뒤 GTC 결과 묶음은 전달 순번과 결과 순번을 따로 압축한다`() {
        val results =
            compactResults(64).map { row ->
                MatchingResultEnvelope(
                    row.stream,
                    row.resultSequence + 1,
                    row.input,
                    row.outcome,
                    row.reason,
                    row.engineSequenceBefore,
                    row.engineSequenceAfter,
                    row.events,
                    row.effects,
                )
            }
        val command = SplitResultDeliveryCommand.ApplyBatch(results)
        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
        assertEquals(0x2b, flags(encoded))
        val plain = uncompressedCompactFrame(encoded)
        assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(encoded))
        assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(plain))
        ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 10)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(plain) }
    }

    @Test
    fun `부분 체결한 지정가 IOC는 일반 묶음에서 취소 잔량을 보존한다`() {
        val results = compactResults(64, limitIoc = { true }, partialLast = true)
        val last = results.last()
        val termination = last.events[1] as LimitIocTerminated
        assertEquals(Quantity(2), termination.filledQuantity)
        assertEquals(Quantity(1), termination.cancelledQuantity)
        assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
        val command = SplitResultDeliveryCommand.ApplyBatch(results)
        val encoded = compressedCodec.encode(91, command)
        assertEquals(3, flags(encoded))
        assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(encoded))

        val single = cancellationCodec.encode(91, SplitResultDeliveryCommand.Apply(last))
        assertFailsWith<AdmissionMessageException> { codec.decode(single) }
    }

    @Test
    fun `지정가 FOK 단일 체결 64건과 96건은 압축해도 원문과 종료를 복원한다`() {
        for (side in Side.entries) {
            for (count in listOf(64, 96)) {
                val patterns = listOf<(Int) -> Boolean>({ true }, { it % 3 == 1 })
                for (fok in patterns) {
                    val baseline = compactResults(count, side = side, limitIoc = { fok(it) || it % 3 == 2 })
                    val results = baseline.mapIndexed { index, result -> if (fok(index)) fokResult(result, filled = true) else result }
                    val command = SplitResultDeliveryCommand.ApplyBatch(results)
                    val expected = SplitResultDeliveryEnvelope(91, command)
                    val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
                    val plain = uncompressedCompactFrame(encoded)
                    assertEquals(17, flags(encoded))
                    assertEquals(16, flags(plain))
                    assertEquals(expected, cancellationCodec.decode(encoded))
                    assertEquals(expected, cancellationCodec.decode(plain))
                    assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(encoded, allowImmediateLimitCompact = false) }
                    assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size - 1))
                    if (count == 64) assertTrue(encoded.size < compressedCodec.encode(91, command).size)

                    ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 14.toShort())
                    assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(plain) }
                }
            }
        }

        val ioc = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, compactResults(64, limitIoc = { true }), 2_700))
        val falseFokHeader = uncompressedCompactFrame(ioc)
        ByteBuffer.wrap(falseFokHeader).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 16.toShort())
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(falseFokHeader) }
    }

    @Test
    fun `지정가 FOK 전량 체결과 미체결은 wire와 스냅샷에서 그대로 복원한다`() {
        val baseline = compactResults(64, limitIoc = { true })
        assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, baseline, 2_700))
        val full = baseline.map { fokResult(it, filled = true) }
        val killed = fokResult(baseline.last(), filled = false)
        val multi = twoMakerFokResult(full.last())
        for (replacement in listOf(killed, multi)) {
            val ordinary = full.dropLast(1) + replacement
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, ordinary, 2_700))
            val batch = SplitResultDeliveryCommand.ApplyBatch(ordinary)
            val wire = compressedCodec.encode(91, batch)
            assertEquals(3, flags(wire))
            assertEquals(SplitResultDeliveryEnvelope(91, batch), cancellationCodec.decode(wire))
        }

        val batch = SplitResultDeliveryCommand.ApplyBatch(full)
        val ordinaryBytes = cancellationCodec.encode(91, batch)
        assertEquals(0, flags(ordinaryBytes))
        assertEquals(SplitResultDeliveryEnvelope(91, batch), cancellationCodec.decode(ordinaryBytes))

        for (result in listOf(full.first(), killed)) {
            val command = SplitResultDeliveryCommand.Apply(result)
            val frame = cancellationCodec.encode(91, command)
            assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(frame))
            assertFailsWith<AdmissionMessageException> { codec.decode(frame) }
        }

        // 기존 지정가 원문의 스냅샷 순서와 종료 종류도 함께 확인한다.
        assertEquals(0, TimeInForce.GTC.ordinal)
        assertEquals(1, TimeInForce.IOC.ordinal)
        val snapshots = MatchingResultSnapshotCodec()
        val gtc = compactResults(64).first()
        for (result in listOf(gtc, baseline.first(), full.first(), killed)) {
            val bytes = ByteArrayOutputStream()
            snapshots.writeResult(DataOutputStream(bytes), result, 2)
            val restored =
                snapshots.readResult(DataInputStream(ByteArrayInputStream(bytes.toByteArray())), result.input.stream, context, 2, 2)
            assertEquals(result, restored)
        }
    }

    @Test
    fun `FOK 원문에서 체결량과 종료량이 다르면 거절한다`() {
        val full = fokResult(compactResults(64, limitIoc = { true }).first(), filled = true)
        val wire = command(cancellationCodec.encode(91, SplitResultDeliveryCommand.Apply(full)))
        val trade = wire.apply.getEvents(0)
        val partial = trade.toBuilder().setTrade(trade.trade.toBuilder().setQuantity(1))
        val altered = wire.toBuilder().setApply(wire.apply.toBuilder().setEvents(0, partial)).build()
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(frame(1, altered, 2)) }
    }

    private fun fokResult(
        original: MatchingResultEnvelope,
        filled: Boolean,
    ): MatchingResultEnvelope {
        val input = original.input.copy(order = original.input.order.copy(timeInForce = TimeInForce.FOK))
        val quantity = requireNotNull(input.order.quantity)
        val filledQuantity = if (filled) quantity else Quantity.ZERO
        val cancelledQuantity = quantity - filledQuantity
        val terminalSequence = original.engineSequenceBefore + if (filled) 2 else 1
        val terminal = LimitFokTerminated(stream.marketId, terminalSequence, input.order.orderId, filledQuantity, cancelledQuantity)
        val events = if (filled) listOf(original.events.first(), terminal) else listOf(terminal)
        val taker = MatchingOrderEffect(input, quantity, cancelledQuantity, MatchingOrderDisposition.FOK_TERMINATED)
        val effects = if (filled) listOf(taker, original.effects[1]) else listOf(taker)
        return MatchingResultEnvelope(
            stream = stream,
            resultSequence = original.resultSequence,
            input = input,
            outcome = MatchingOutcome.MATCHED,
            reason = null,
            engineSequenceBefore = original.engineSequenceBefore,
            engineSequenceAfter = terminalSequence,
            events = events,
            effects = effects,
        )
    }

    private fun twoMakerFokResult(singleMaker: MatchingResultEnvelope): MatchingResultEnvelope {
        val trade = singleMaker.events.first() as TradeExecuted
        val terminal = singleMaker.events.last() as LimitFokTerminated
        val maker = singleMaker.effects[1]
        val secondMaker = input(101, maker.side, 1, "추가 호가").copy(inputContractVersion = 2)
        val firstTrade = trade.copy(quantity = Quantity(1))
        val secondTrade =
            trade.copy(
                engineSequence = trade.engineSequence + 1,
                makerOrderId = secondMaker.order.orderId,
                makerUserId = secondMaker.order.userId,
                quantity = Quantity(1),
            )
        val engineAfter = terminal.engineSequence + 1
        return MatchingResultEnvelope(
            singleMaker.stream,
            singleMaker.resultSequence,
            singleMaker.input,
            MatchingOutcome.MATCHED,
            null,
            singleMaker.engineSequenceBefore,
            engineAfter,
            listOf(firstTrade, secondTrade, terminal.copy(engineSequence = engineAfter)),
            listOf(
                singleMaker.effects.first(),
                maker.copy(afterQuantity = requireNotNull(maker.beforeQuantity) - Quantity(1)),
                MatchingOrderEffect(secondMaker, Quantity(1), Quantity.ZERO, MatchingOrderDisposition.TERMINAL),
            ),
        )
    }

    @Test
    fun `혼합 압축 묶음의 타입과 누적 사건 순번이 다르면 거절한다`() {
        val results = compactResults(64, limitIoc = { it % 2 == 1 })
        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
        val plain = uncompressedCompactFrame(encoded)
        val gtcHeader = plain.copyOf()
        ByteBuffer.wrap(gtcHeader).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 10.toShort())
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(gtcHeader) }

        val gtc = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, compactResults(64), 2_700))
        val falseIocHeader = uncompressedCompactFrame(gtc)
        ByteBuffer.wrap(falseIocHeader).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 14.toShort())
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(falseIocHeader) }

        val body = CodedInputStream.newInstance(plain, 12, plain.size - 12)
        body.readUInt64()
        body.readUInt32()
        body.readUInt64()
        val engineOffset = 12 + body.totalBytesRead
        body.readUInt64()
        val afterEngine = 12 + body.totalBytesRead
        // 64개 단일 사건은 맞지만 IOC 종료 사건을 더하면 Long 범위를 넘는다.
        val almostMax =
            ByteArray(9) { index ->
                when (index) {
                    0 -> 0xBF.toByte()
                    8 -> 0x7F.toByte()
                    else -> 0xFF.toByte()
                }
            }
        val overflow = plain.copyOfRange(0, engineOffset) + almostMax + plain.copyOfRange(afterEngine, plain.size)
        ByteBuffer.wrap(overflow).order(ByteOrder.LITTLE_ENDIAN).putInt(8, overflow.size - 12)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(overflow) }
    }

    @Test
    fun `시장가 한 번 체결 묶음은 실제 주문장 결과와 예산·수수료·남은 maker를 복원한다`() {
        for (side in Side.entries) {
            for (count in listOf(64, 96)) {
                val results = compactMarketResults(count, side)
                val command = SplitResultDeliveryCommand.ApplyBatch(results)
                assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
                val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700, allowMarket = true))
                assertEquals(13, flags(encoded))
                assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(encoded))
                assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(uncompressedCompactFrame(encoded)))
                assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, encoded.size - 1, allowMarket = true))
                assertFailsWith<AdmissionMessageException> { codec.decode(encoded) }
                if (count == 64) assertTrue(encoded.size < compressedCodec.encode(91, command).size)
                val last = results.last()
                val termination = last.events.last() as MarketOrderTerminated
                assertEquals(Quantity(1), last.effects[1].afterQuantity)
                assertEquals(Amount(3), termination.actualFee)
                if (side == Side.BUY) {
                    assertEquals(MarketOrderTerminationReason.BUDGET_EXHAUSTED, termination.reason)
                    assertEquals(Amount(1), termination.unusedQuoteBudget)
                    assertNull(termination.remainingQuantity)
                } else {
                    assertEquals(MarketOrderTerminationReason.QUANTITY_FILLED, termination.reason)
                    assertEquals(Quantity.ZERO, termination.remainingQuantity)
                    assertNull(termination.unusedQuoteBudget)
                }
            }
        }
    }

    @Test
    fun `시장가 짧은 묶음이 표현할 수 없는 종료나 예산 불일치는 조용히 축약하지 않는다`() {
        val results = compactMarketResults(64, Side.BUY)
        val last = results.last()
        val termination = last.events[1] as MarketOrderTerminated
        val altered =
            MatchingResultEnvelope(
                last.stream,
                last.resultSequence,
                last.input,
                last.outcome,
                last.reason,
                last.engineSequenceBefore,
                last.engineSequenceAfter,
                listOf(last.events[0], termination.copy(unusedQuoteBudget = Amount(2))),
                last.effects,
            )
        assertNull(cancellationCodec.tryEncodeCompactBatch(91, results.dropLast(1) + altered, 2_700, allowMarket = true))
        val noFills = List(64) { marketTerminationResult(it + 1L, Side.BUY) }
        assertNull(cancellationCodec.tryEncodeCompactBatch(91, noFills, 2_700, allowMarket = true))

        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700, allowMarket = true))
        val plain = uncompressedCompactFrame(encoded)
        assertEquals(12, flags(plain))
        // 마지막 행의 수수료 3을 남은 예산보다 큰 값으로 바꿔도 일부 행을 반환하면 안 된다.
        plain[plain.lastIndex] = 127
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(plain) }
    }

    @Test
    fun `시장가 취소 연속하지 않은 엔진 순번과 다른 매수 원본은 기존 프레임을 사용한다`() {
        val candidates =
            listOf(
                List(64) { marketTerminationResult(it + 1L, Side.BUY) },
                List(64) { cancellationResult(sequence = it + 2L) },
                compactResults(64).let { it.take(63) + compactResults(1, firstSequence = 1_063L, firstEngine = 1_064L) },
                compactResults(64).let { it.take(63) + compactResults(1, admissionOffset = 1, firstSequence = 1_063L) },
            )
        for (results in candidates) {
            assertNull(cancellationCodec.tryEncodeCompactBatch(91, results, 2_700))
        }
        for (results in candidates) {
            val command = SplitResultDeliveryCommand.ApplyBatch(results)
            val encoded = compressedCodec.encode(91, command)
            assertEquals(3, flags(encoded))
            assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(encoded))
        }
    }

    @Test
    fun `짧은 프레임의 과대 본문 길이 순번 overflow와 trailing data를 거절한다`() {
        val encoded = assertNotNull(cancellationCodec.tryEncodeCompactBatch(91, compactResults(64), 2_700))
        val oversized = encoded.copyOf()
        ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN).putInt(12, 72 * 1_024 + 1)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(oversized) }

        val plain = uncompressedCompactFrame(encoded)
        val body = CodedInputStream.newInstance(plain, 12, plain.size - 12)
        body.readUInt64()
        body.readUInt32()
        val sequenceOffset = 12 + body.totalBytesRead
        body.readUInt64()
        val afterSequence = 12 + body.totalBytesRead
        val maxSequence = ByteArray(9) { index -> if (index == 8) 0x7F.toByte() else 0xFF.toByte() }
        val overflow = plain.copyOfRange(0, sequenceOffset) + maxSequence + plain.copyOfRange(afterSequence, plain.size)
        ByteBuffer.wrap(overflow).order(ByteOrder.LITTLE_ENDIAN).putInt(8, overflow.size - 12)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(overflow) }

        val trailing = plain + byteArrayOf(0)
        ByteBuffer.wrap(trailing).order(ByteOrder.LITTLE_ENDIAN).putInt(8, trailing.size - 12)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(trailing) }
    }

    @Test
    fun `압축 64건은 지정가 시장가 종료와 취소 전체 원문을 기본 decoder에서도 복원한다`() {
        val batches =
            listOf(
                List(64) { versionTwo(result(it)) },
                List(64) { marketTerminationResult(it + 1L, if (it % 2 == 0) Side.BUY else Side.SELL) },
                List(64) { cancellationResult(rejected = it % 2 == 1, sequence = it + 2L) },
            )
        for (results in batches) {
            val batch = SplitResultDeliveryCommand.ApplyBatch(results)
            val encoded = compressedCodec.encode(91, batch)
            assertEquals(3, flags(encoded))
            assertTrue(encoded.size < cancellationCodec.encode(91, batch).size)
            val expected = SplitResultDeliveryEnvelope(91, batch)
            assertEquals(expected, compressedCodec.decode(encoded))
            assertEquals(expected, cancellationCodec.decode(encoded))
            val padded = ByteArray(encoded.size + 8).also { encoded.copyInto(it, 4) }
            assertEquals(expected, cancellationCodec.decode(padded, 4, encoded.size))
            assertContentEquals(encoded, compressedCodec.encode(91, cancellationCodec.decode(encoded).command))
        }
    }

    @Test
    fun `압축 배치의 8건 하한과 64건 상한은 수신에도 적용한다`() {
        val results = List(65) { versionTwo(result(it)) }
        assertFailsWith<IllegalArgumentException> {
            compressedCodec.encode(91, SplitResultDeliveryCommand.ApplyBatch(results))
        }
        val wire = command(cancellationCodec.encode(91, SplitResultDeliveryCommand.ApplyBatch(results.take(64))))
        val next = command(cancellationCodec.encode(91, SplitResultDeliveryCommand.Apply(results.last()))).apply
        for (invalid in listOf(
            wire
                .toBuilder()
                .setApplyBatch(
                    wire.applyBatch
                        .toBuilder()
                        .clearResults()
                        .addAllResults(wire.applyBatch.resultsList.take(7)),
                ).build(),
            wire.toBuilder().setApplyBatch(wire.applyBatch.toBuilder().addResults(next)).build(),
        )) {
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(compressedFrameBody(1, invalid.toByteArray())) }
        }
    }

    @Test
    fun `압축 길이 상계와 LZ4 잘림 잉여 bytes 및 header 길이 모순을 거절한다`() {
        val batch = SplitResultDeliveryCommand.ApplyBatch(List(8) { versionTwo(result(it)) })
        val encoded = compressedCodec.encode(91, batch)
        val plainLength = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        for (invalidLength in listOf(
            Int.MIN_VALUE,
            -1,
            0,
            encoded.size - 12,
            plainLength - 1,
            plainLength + 1,
            SplitResultDeliveryCodec.MAX_BODY_BYTES + 1,
            Int.MAX_VALUE,
        )) {
            val invalid = encoded.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(12, invalidLength) }
            assertFailsWith<AdmissionMessageException>("expanded length $invalidLength") { cancellationCodec.decode(invalid) }
        }
        for (invalid in listOf(
            encoded.copyOf(16),
            encoded.copyOf(encoded.size - 1),
            encoded + 0,
        )) {
            ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(8, invalid.size - 12)
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(invalid) }
        }
        for (declared in listOf(encoded.size - 13, encoded.size - 11)) {
            val invalid = encoded.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(8, declared) }
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(invalid) }
        }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(encoded.copyOf(encoded.size - 1)) }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(encoded + 0) }
    }

    @Test
    fun `압축 flag는 v2 배치에만 허용하고 v1 unknown flag 단일 명령과 응답을 거절한다`() {
        val batch = SplitResultDeliveryCommand.ApplyBatch(List(8) { versionTwo(result(it)) })
        val encoded = compressedCodec.encode(91, batch)
        for (invalidFlag in listOf(1, 2, 4, 7, 65_535)) {
            val invalid = encoded.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(6, invalidFlag.toShort()) }
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(invalid) }
        }
        val oldVersion = encoded.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(2, 1) }
        assertFailsWith<AdmissionMessageException> { codec.decode(oldVersion) }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(oldVersion) }
        assertFailsWith<IllegalArgumentException> { SplitResultDeliveryCodec(inputContractVersion = 1, batchCompressionEnabled = true) }
        for (value in listOf(
            SplitResultDeliveryCommand.DescribePeer,
            SplitResultDeliveryCommand.Apply(versionTwo(result(8))),
            SplitResultDeliveryCommand.Progress(stream, context),
            SplitResultDeliveryCommand.RecordAck(MatchingFundsSettledAck(stream, 8, context)),
        )) {
            val plain = cancellationCodec.encode(91, value)
            assertFailsWith<AdmissionMessageException> {
                cancellationCodec.decode(compressedFrameBody(1, plain.copyOfRange(12, plain.size)))
            }
        }
        val plainReply = cancellationCodec.encodeReply(reply())
        assertFailsWith<AdmissionMessageException> {
            cancellationCodec.decodeReply(compressedFrameBody(2, plainReply.copyOfRange(12, plainReply.size)))
        }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decodeReply(encoded) }
    }

    @Test
    fun `압축 해제 뒤에도 protobuf 중복 unknown 문자열 enum과 repeated 상한을 검사한다`() {
        val batch = SplitResultDeliveryCommand.ApplyBatch(List(8) { versionTwo(result(it)) })
        val wire = command(cancellationCodec.encode(91, batch))
        val first = wire.applyBatch.getResults(0)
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
        val overflowEnum =
            UnknownFieldSet
                .newBuilder()
                .addField(
                    5,
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addVarint((1L shl 32) + SplitMatchingOutcome.SPLIT_MATCHED.number)
                        .build(),
                ).build()
        val invalid =
            listOf(
                "duplicate field" to (wire.toByteArray() + byteArrayOf(8, 91)),
                "duplicate oneof" to (wire.toByteArray() + byteArrayOf(80, 1)),
                "unknown field" to
                    wire
                        .toBuilder()
                        .setUnknownFields(unknown)
                        .build()
                        .toByteArray(),
                "nested unknown field" to
                    withFirstResult(wire, first.toBuilder().setInput(first.input.toBuilder().setUnknownFields(unknown))).toByteArray(),
                "oversized string" to
                    withFirstResult(
                        wire,
                        first.toBuilder().setInput(
                            first.input.toBuilder().setOrder(
                                first.input.order
                                    .toBuilder()
                                    .setUserId("x".repeat(257)),
                            ),
                        ),
                    ).toByteArray(),
                "enum overflow" to withFirstResult(wire, first.toBuilder().clearOutcome().setUnknownFields(overflowEnum)).toByteArray(),
                "repeated overflow" to
                    withFirstResult(
                        wire,
                        first.toBuilder().clearEvents().addAllEvents(
                            List(SplitResultDeliveryCodec.MAX_RESULT_EVENTS + 1) { first.getEvents(0) },
                        ),
                    ).toByteArray(),
                "truncated protobuf" to wire.toByteArray().let { it.copyOf(it.size - 1) },
            )
        for ((label, body) in invalid) {
            val error = assertFailsWith<AdmissionMessageException>(label) { cancellationCodec.decode(compressedFrameBody(1, body)) }
            val cause =
                when (label) {
                    "duplicate field" -> "duplicate result field"
                    "duplicate oneof" -> "duplicate result oneof"
                    "unknown field", "nested unknown field" -> "unknown result field"
                    "enum overflow" -> "result enum exceeds int32"
                    "repeated overflow" -> "result repeated field exceeds bound"
                    else -> null
                }
            if (cause != null) assertEquals(cause, error.cause?.message)
        }
    }

    @Test
    fun `압축 해제한 결과도 필수 원본 profile 사건 수와 연속 순번을 검증한다`() {
        val batch = SplitResultDeliveryCommand.ApplyBatch(List(8) { versionTwo(result(it)) })
        val wire = command(cancellationCodec.encode(91, batch))
        val first = wire.applyBatch.getResults(0)
        for (invalid in listOf(
            first.toBuilder().clearInput(),
            first.toBuilder().setFormatVersion(1),
            first.toBuilder().setEventCount(first.eventCount + 1),
            first.toBuilder().setResultSequence(first.resultSequence + 1),
            first.toBuilder().setInput(first.input.toBuilder().setDispatchSequence(99)),
        )) {
            val body = withFirstResult(wire, invalid).toByteArray()
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(compressedFrameBody(1, body)) }
        }
        val skipped = wire.toBuilder().setApplyBatch(wire.applyBatch.toBuilder().setResults(1, wire.applyBatch.getResults(2))).build()
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(compressedFrameBody(1, skipped.toByteArray())) }
    }

    @Test
    fun `압축을 켜도 단일 결과 제어 명령과 응답 bytes는 그대로다`() {
        for (value in listOf(
            SplitResultDeliveryCommand.DescribePeer,
            SplitResultDeliveryCommand.Apply(versionTwo(result(8))),
            SplitResultDeliveryCommand.Apply(cancellationResult()),
            SplitResultDeliveryCommand.Progress(stream, context),
            SplitResultDeliveryCommand.RecordAck(MatchingFundsSettledAck(stream, Long.MAX_VALUE, context)),
        )) {
            val bytes = compressedCodec.encode(91, value)
            assertEquals(0, flags(bytes))
            assertContentEquals(cancellationCodec.encode(91, value), bytes)
            assertEquals(SplitResultDeliveryEnvelope(91, value), cancellationCodec.decode(bytes))
        }
        val value = reply().copy(ack = MatchingFundsSettledAck(stream, Long.MAX_VALUE, context), expectedSequence = Long.MAX_VALUE)
        val bytes = compressedCodec.encodeReply(value)
        assertEquals(0, flags(bytes))
        assertContentEquals(cancellationCodec.encodeReply(value), bytes)
        assertEquals(value, cancellationCodec.decodeReply(bytes))
    }

    @Test
    fun `LZ4와 길이 prefix가 원문보다 작지 않으면 압축을 선택하지 않는다`() {
        val bytes = ByteArray(12 + 32_768).also { Random(91).nextBytes(it) }
        assertNull(SplitBatchCompression.compress(bytes, 12, bytes.size - 12, Int.SIZE_BYTES))
    }

    @Test
    fun `명시한 취소 결과는 취소 원문 대상 최초 원본과 빈 효과 거절을 보존한다`() {
        for (rejected in listOf(false, true)) {
            val value = cancellationResult(rejected)
            val bytes = cancellationCodec.encode(91, SplitResultDeliveryCommand.Apply(value))
            assertEquals(
                2,
                ByteBuffer
                    .wrap(bytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getShort(2)
                    .toInt(),
            )
            val restored = (cancellationCodec.decode(bytes).command as SplitResultDeliveryCommand.Apply).result
            assertEquals(value, restored)
            assertEquals(value.input.cancel, restored.input.cancel)
            assertEquals(if (rejected) emptyList() else listOf(input(1).copy(inputContractVersion = 2)), restored.effects.map { it.origin })
            assertContentEquals(bytes, cancellationCodec.encode(91, SplitResultDeliveryCommand.Apply(restored)))
        }
    }

    @Test
    fun `v1 고정 최소 bytes와 enum 번호를 유지하고 두 profile의 원문과 확인을 섞지 않는다`() {
        val legacy = byteArrayOf(89, 0, 1, 0, 1, 0, 0, 0, 4, 0, 0, 0, 8, 1, 80, 1)
        assertContentEquals(legacy, codec.encode(1, SplitResultDeliveryCommand.DescribePeer))
        assertContentEquals(legacy.copyOf().also { it[2] = 2 }, cancellationCodec.encode(1, SplitResultDeliveryCommand.DescribePeer))
        assertEquals(1, SplitMatchingOutcome.SPLIT_MATCHED.number)
        assertEquals(2, SplitMatchingOutcome.SPLIT_NOT_EXECUTED.number)
        assertEquals(3, SplitOrderDisposition.SPLIT_ORDER_NOT_EXECUTED.number)
        assertFailsWith<IllegalArgumentException> { SplitResultDeliveryCodec(0) }
        assertFailsWith<IllegalArgumentException> { SplitResultDeliveryCodec(3) }
        val ack = MatchingFundsSettledAck(stream, Long.MAX_VALUE, context)
        val commands =
            listOf(
                SplitResultDeliveryCommand.DescribePeer,
                SplitResultDeliveryCommand.Progress(stream, context),
                SplitResultDeliveryCommand.RecordAck(ack),
            )
        for (command in commands) {
            val old = codec.encode(91, command)
            val current = cancellationCodec.encode(91, command)
            assertEquals(SplitResultDeliveryEnvelope(91, command), cancellationCodec.decode(current))
            assertFailsWith<AdmissionMessageException> { codec.decode(current) }
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(old) }
        }
        val reply = reply().copy(ack = ack, expectedSequence = Long.MAX_VALUE, resultIssued = Long.MAX_VALUE)
        val oldReply = codec.encodeReply(reply)
        val currentReply = cancellationCodec.encodeReply(reply)
        assertEquals(reply, cancellationCodec.decodeReply(currentReply))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(currentReply) }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decodeReply(oldReply) }
    }

    @Test
    fun `v2 신규와 취소 전체 결과는 같은 profile의 입력과 효과 원본만 운반한다`() {
        val old = result(2)
        val current = versionTwo(old)
        assertEquals(
            current,
            (
                cancellationCodec.decode(cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(current))).command as
                    SplitResultDeliveryCommand.Apply
            ).result,
        )
        assertFailsWith<IllegalArgumentException> { codec.encode(1, SplitResultDeliveryCommand.Apply(current)) }
        assertFailsWith<IllegalArgumentException> { codec.encode(1, SplitResultDeliveryCommand.Apply(cancellationResult())) }
        assertFailsWith<IllegalArgumentException> { cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(old)) }
        val wire = command(cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(current)))
        for (bad in listOf(
            wire.apply.toBuilder().setFormatVersion(1),
            wire.apply.toBuilder().setInput(
                wire.apply.input
                    .toBuilder()
                    .setFormatVersion(1),
            ),
            wire.apply.toBuilder().setEffects(
                0,
                wire.apply
                    .getEffects(0)
                    .toBuilder()
                    .setOrigin(
                        wire.apply
                            .getEffects(0)
                            .origin
                            .toBuilder()
                            .setFormatVersion(1),
                    ),
            ),
        )) {
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(frame(1, wire.toBuilder().setApply(bad).build(), 2)) }
        }
    }

    @Test
    fun `취소 사건과 최초 원본의 누락 중첩 unknown 변조를 wire 경계에서 거절한다`() {
        for (rejected in listOf(false, true)) {
            val wire = command(cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(cancellationResult(rejected))))
            for (unknown in listOf(false, true)) {
                for ((path, invalid) in mutations(wire, unknown)) {
                    assertFailsWith<AdmissionMessageException>(path) { cancellationCodec.decode(frame(1, invalid, 2)) }
                }
            }
            val value = wire.apply
            val invalid =
                listOf(
                    value.toBuilder().setOutcome(SplitMatchingOutcome.SPLIT_MATCHED),
                    value.toBuilder().setEngineSequenceBefore(Long.MAX_VALUE).setEngineSequenceAfter(Long.MAX_VALUE),
                    value.toBuilder().setEventCount(2),
                    value.toBuilder().clearEvents(),
                    value.toBuilder().setInput(value.input.toBuilder().clearCancellation()),
                )
            for (bad in invalid) {
                assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(frame(1, wire.toBuilder().setApply(bad).build(), 2)) }
            }
        }
        val success = command(cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(cancellationResult())))
        val value = success.apply
        val overflowOutcome =
            UnknownFieldSet
                .newBuilder()
                .addField(
                    5,
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addVarint((1L shl 32) + SplitMatchingOutcome.SPLIT_CANCELLED.number)
                        .build(),
                ).build()
        val overflow = value.toBuilder().clearOutcome().setUnknownFields(overflowOutcome)
        val overflowError =
            assertFailsWith<AdmissionMessageException> {
                cancellationCodec.decode(frame(1, success.toBuilder().setApply(overflow).build(), 2))
            }
        assertEquals("result enum exceeds int32", overflowError.cause?.message)
        for (bad in listOf(
            value.toBuilder().clearEffects(),
            value.toBuilder().setEffects(0, value.getEffects(0).toBuilder().setAfterQuantity(1)),
            value.toBuilder().setEffects(0, value.getEffects(0).toBuilder().setDisposition(SplitOrderDisposition.SPLIT_TERMINAL)),
            value.toBuilder().setEvents(
                0,
                value.getEvents(0).toBuilder().setCancelled(
                    value
                        .getEvents(0)
                        .cancelled
                        .toBuilder()
                        .setRemainingQuantity(1),
                ),
            ),
            value.toBuilder().setEvents(
                0,
                value.getEvents(0).toBuilder().setCancelled(
                    value
                        .getEvents(0)
                        .cancelled
                        .toBuilder()
                        .setOrderId("other"),
                ),
            ),
        )) {
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(frame(1, success.toBuilder().setApply(bad).build(), 2)) }
        }
        val exactEngineEnd =
            value
                .toBuilder()
                .setEngineSequenceBefore(Long.MAX_VALUE - 1)
                .setEngineSequenceAfter(Long.MAX_VALUE)
                .setEvents(
                    0,
                    value.getEvents(0).toBuilder().setCancelled(
                        value
                            .getEvents(0)
                            .cancelled
                            .toBuilder()
                            .setEngineSequence(Long.MAX_VALUE),
                    ),
                )
        val exactBytes = frame(1, success.toBuilder().setApply(exactEngineEnd).build(), 2)
        val exact = (cancellationCodec.decode(exactBytes).command as SplitResultDeliveryCommand.Apply).result
        assertEquals(Long.MAX_VALUE, exact.engineSequenceAfter)
        assertContentEquals(exactBytes, cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(exact)))
        val rejection = command(cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(cancellationResult(true))))
        val event = rejection.apply.getEvents(0)
        val missingReason = event.toBuilder().setCancelRejected(event.cancelRejected.toBuilder().clearReason())
        assertFailsWith<AdmissionMessageException> {
            cancellationCodec.decode(
                frame(1, rejection.toBuilder().setApply(rejection.apply.toBuilder().setEvents(0, missingReason)).build(), 2),
            )
        }
        assertFailsWith<AdmissionMessageException> {
            cancellationCodec.decode(
                frame(
                    1,
                    rejection
                        .toBuilder()
                        .setApply(
                            rejection.apply.toBuilder().setEvents(
                                0,
                                event.toBuilder().setCancelRejected(event.cancelRejected.toBuilder().setReason("order owner mismatch")),
                            ),
                        ).build(),
                    2,
                ),
            )
        }
    }

    @Test
    fun `v2 잘림 길이 예약 비트와 포화 사건 효과를 생성 parser 전에 거절한다`() {
        val bytes = cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(cancellationResult()))
        for (length in listOf(0, 11, bytes.size - 1)) {
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(bytes.copyOf(length)) }
        }
        for (index in listOf(0, 2, 4, 6, 8)) {
            val damaged = bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(damaged) }
        }
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(bytes + 0) }
        val wire = command(bytes)
        val incompleteEffect = SplitMatchingEffect.newBuilder().setBeforeQuantity(1).build()
        for (bad in listOf(
            wire.apply.toBuilder().clearEvents().addAllEvents(
                List(SplitResultDeliveryCodec.MAX_RESULT_EVENTS + 1) { wire.apply.getEvents(0) },
            ),
            wire.apply
                .toBuilder()
                .clearEffects()
                .addAllEffects(List(SplitResultDeliveryCodec.MAX_RESULT_EVENTS + 2) { incompleteEffect }),
        )) {
            val overflowing = frame(1, wire.toBuilder().setApply(bad).build(), 2)
            assertTrue(overflowing.size <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
            val error = assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(overflowing) }
            assertEquals("result repeated field exceeds bound", error.cause?.message)
        }
        val padded = ByteArray(bytes.size + 8).also { bytes.copyInto(it, 4) }
        assertEquals(cancellationCodec.decode(bytes), cancellationCodec.decode(padded, 4, bytes.size))
    }

    @Test
    fun `v2 descriptor 상계가 신규 취소성공과 빈 효과 거절의 실제 charge를 수용한다`() {
        SplitResultDeliveryCodec.verifySizingContract(inputContractVersion = 2)
        val bound = SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 1_024, inputContractVersion = 2)
        assertEquals(1_377_824L, bound)
        assertTrue(bound < SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        assertEquals(bound, SplitResultDeliveryCodec.upperBound(1_048_576, 1_024, inputContractVersion = 2))
        assertFailsWith<ArithmeticException> { SplitResultDeliveryCodec.maximumResultFrameBytes(Long.MAX_VALUE, 1_024, 2) }
        assertFailsWith<IllegalArgumentException> { SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 1_024, 3) }
        for (value in listOf(versionTwo(result(50)), cancellationResult(), cancellationResult(true))) {
            assertTrue(
                cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(value)).size <=
                    SplitResultDeliveryCodec.maximumResultFrameBytes(value.canonicalBytes, maxOf(1, value.eventCount), 2),
            )
        }
    }

    @Test
    fun `v2 정확한 최대 frame을 수용하고 한바이트 초과의 송수신을 거절한다`() {
        val maximum = SplitResultDeliveryBoundaryFixture.frame(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES, inputContractVersion = 2)
        assertEquals(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES, maximum.bytes.size)
        val restored = cancellationCodec.decode(maximum.bytes)
        assertEquals(maximum.result, (restored.command as SplitResultDeliveryCommand.Apply).result)
        assertContentEquals(
            maximum.bytes,
            cancellationCodec.encode(maximum.correlationId, SplitResultDeliveryCommand.Apply(maximum.result)),
        )
        val oversized = SplitResultDeliveryBoundaryFixture.frame(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + 1, inputContractVersion = 2)
        assertEquals(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + 1, oversized.bytes.size)
        assertFailsWith<AdmissionMessageException> { cancellationCodec.decode(oversized.bytes) }
        assertFailsWith<IllegalArgumentException> {
            cancellationCodec.encode(oversized.correlationId, SplitResultDeliveryCommand.Apply(oversized.result))
        }
    }

    @Test
    fun `전체 체결 대기 사건과 각 maker 최초 원본을 보존한다`() {
        val value = result(1)
        val bytes = codec.encode(91, SplitResultDeliveryCommand.Apply(value))
        assertEquals(
            89,
            ByteBuffer
                .wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .short
                .toInt(),
        )
        assertEquals(bytes.size - 12, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(8))
        val restored = (codec.decode(bytes).command as SplitResultDeliveryCommand.Apply).result
        assertEquals(value, restored)
        assertEquals(value.resultId, restored.resultId)
        assertNotEquals(restored.input, restored.effects[1].origin)
        assertEquals(listOf(Quantity(2), Quantity(1)), restored.effects.map { it.beforeQuantity })
        assertContentEquals(bytes, codec.encode(91, SplitResultDeliveryCommand.Apply(restored)))
        assertTrue(
            command(bytes)
                .apply.descriptorForType.fields
                .none { it.name == "result_id" },
        )
    }

    @Test
    fun `여러 체결 효과에 같은 maker가 두 번 나오면 거절한다`() {
        val wire = command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(2))))
        val value = wire.apply
        val repeatedMaker = value.toBuilder().setEffects(2, value.getEffects(1)).build()

        assertFailsWith<AdmissionMessageException> {
            codec.decode(frame(1, wire.toBuilder().setApply(repeatedMaker).build()))
        }
    }

    @Test
    fun `조회 확인 최종 거절과 typed 응답을 별도 명령으로 왕복한다`() {
        val input = input(3)
        val rejected =
            MatchingResultEnvelope(
                stream,
                3,
                input,
                MatchingOutcome.NOT_EXECUTED,
                MatchingNotExecutedReason.ACTIVE_ORDER_LIMIT,
                5,
                5,
                emptyList(),
                listOf(MatchingOrderEffect(input, input.order.quantity, input.order.quantity, MatchingOrderDisposition.NOT_EXECUTED)),
            )
        val ack = MatchingFundsSettledAck(stream, Long.MAX_VALUE, context)
        for (command in listOf(
            SplitResultDeliveryCommand.DescribePeer,
            SplitResultDeliveryCommand.Apply(rejected),
            SplitResultDeliveryCommand.Progress(stream, context),
            SplitResultDeliveryCommand.RecordAck(ack),
        )) {
            assertEquals(SplitResultDeliveryEnvelope(91, command), codec.decode(codec.encode(91, command)))
        }
        val reply = reply().copy(ack = ack, expectedSequence = Long.MAX_VALUE, resultIssued = Long.MAX_VALUE)
        assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)))
        val absent = reply.copy(ack = null, expectedSequence = null, resultIssued = null, lifecycle = null)
        assertEquals(absent, codec.decodeReply(codec.encodeReply(absent)))
    }

    @Test
    fun `최대 UTF8 lineage 순번과 파생 ID256초과를 수용한다`() {
        val longFunds = ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE)
        val longMatching = ClusterLineage(-1, -2)
        val maximum = "한".repeat(85) + "a"
        val fixed =
            TradingMarketContext(
                MarketDefinition(MarketId(maximum), AssetId("b".repeat(256)), AssetId("q".repeat(256)), 0),
                policy.copy(scheduleVersion = Long.MAX_VALUE),
                Int.MAX_VALUE,
            )
        val input = input(Long.MAX_VALUE, user = maximum, fixed = fixed, source = longFunds, destination = longMatching)
        val resultStream = MatchingResultStream(longMatching, longFunds, fixed.market.marketId, Long.MAX_VALUE, Long.MAX_VALUE)
        val original = input.copy(stream = input.stream.copy(ownershipEpoch = Long.MAX_VALUE, configurationVersion = Long.MAX_VALUE))
        val result =
            MatchingResultEnvelope(
                resultStream,
                Long.MAX_VALUE,
                original,
                MatchingOutcome.NOT_EXECUTED,
                MatchingNotExecutedReason.RESULT_TOO_LARGE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                emptyList(),
                listOf(
                    MatchingOrderEffect(original, original.order.quantity, original.order.quantity, MatchingOrderDisposition.NOT_EXECUTED),
                ),
            )
        assertTrue(result.resultId.toByteArray().size > 256)
        assertEquals(
            result,
            (
                codec.decode(codec.encode(Long.MAX_VALUE, SplitResultDeliveryCommand.Apply(result))).command as
                    SplitResultDeliveryCommand.Apply
            ).result,
        )
    }

    @Test
    fun `descriptor와 실제 논리 charge를 대조한 상계가 기본한도 전체를 수용한다`() {
        SplitResultDeliveryCodec.verifySizingContract()
        assertEquals(1_377_824L, SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 1_024))
        assertTrue(SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 1_024) < SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        assertFailsWith<ArithmeticException> { SplitResultDeliveryCodec.maximumResultFrameBytes(Long.MAX_VALUE, 1_024) }
        assertFailsWith<IllegalArgumentException> { SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 16_385) }
        val original = input(7, user = "한".repeat(85) + "a")
        val order = original.order
        val market = original.context.market
        // charge의 원본ID 추가1개를 포함한12문자열과 고정293바이트를 도메인 실제 값에 대조한다.
        val strings =
            listOf(
                order.marketId.value,
                order.orderId.value,
                order.marketId.value,
                order.orderId.value,
                order.userId.value,
                order.marketId.value,
                order.orderId.value,
                order.userId.value,
                market.quoteAssetId.value,
                market.marketId.value,
                market.baseAssetId.value,
                market.quoteAssetId.value,
            )
        assertEquals(293L + strings.sumOf { it.toByteArray().size.toLong() }, original.dispatchCanonicalBytes)
        val value = result(50)
        assertTrue(
            codec.encode(91, SplitResultDeliveryCommand.Apply(value)).size <=
                SplitResultDeliveryCodec.maximumResultFrameBytes(value.canonicalBytes, value.eventCount),
        )
    }

    @Test
    fun `실제 매칭 owner가 기본 단일 논리상한에 가까운 정상 결과를 만들고32KiB를 넘어 전달한다`() {
        val fixed = context.copy(feePolicySnapshot = policy.copy(feeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)))
        val topology =
            TradingRoleTopology(
                TradingClusterManifest(
                    funds,
                    "result-wire-test",
                    "0".repeat(64),
                    "1".repeat(64),
                    19,
                    listOf(fixed),
                    TradingResourceLimits(),
                ),
                listOf(TradingMarketAssignment(fixed.market.marketId, matching, 13)),
            )
        val configuration =
            MatchingIntakeConfiguration(
                topology,
                TradingRoleDeclaration(TradingServiceRole.MATCHING, matching, 19, listOf(fixed), mapOf(fixed.market.marketId to 13L)),
            )
        val maximumUser = "한".repeat(85) + "a"
        var n = 1
        var upper = 1_023
        while (n < upper) {
            val middle = (n + upper + 1) / 2
            if (result(middle, maximumUser, fixed).canonicalBytes <= 1_048_576) n = middle else upper = middle - 1
        }
        val owner = ReservedMatchingState(configuration).also { it.initialize() }
        for (index in 1..n) {
            val applied = owner.apply(input(index.toLong(), Side.SELL, 1, maximumUser, fixed))
            assertEquals(MatchingIntakeStatus.APPLIED, applied.status)
            owner.acknowledgeFundsSettled(MatchingFundsSettledAck(stream, index.toLong(), fixed))
        }
        val reply = owner.apply(input(n + 1L, Side.BUY, n + 1L, maximumUser, fixed))
        assertEquals(MatchingIntakeStatus.APPLIED, reply.status)
        val value = assertNotNull(reply.result)
        assertTrue(value.canonicalBytes in 1_040_000..1_048_576)
        val bytes = codec.encode(1, SplitResultDeliveryCommand.Apply(value))
        assertTrue(bytes.size > 32_768)
        assertTrue(bytes.size <= SplitResultDeliveryCodec.maximumResultFrameBytes(1_048_576, 1_024))
        assertEquals(value, (codec.decode(bytes).command as SplitResultDeliveryCommand.Apply).result)
    }

    @Test
    fun `필수 원문 필드 누락과 모든 중첩 unknown field는 성공하지 않는다`() {
        val wire = command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(2))))
        for ((path, missing) in mutations(wire, unknown = false)) {
            assertFailsWith<AdmissionMessageException>(path) { codec.decode(frame(1, missing)) }
        }
        for ((path, unknown) in mutations(wire, unknown = true)) {
            assertFailsWith<AdmissionMessageException>(path) { codec.decode(frame(1, unknown)) }
        }
    }

    @Test
    fun `typed 결과 필드의 필수와 선택 계약이 descriptor 전체를 빠짐없이 나눈다`() {
        for ((descriptor, presence) in resultFieldPresence) {
            val (required, optional) = presence
            assertTrue(required.intersect(optional).isEmpty(), descriptor.fullName)
            assertEquals(descriptor.fields.map { it.name }.toSet(), required + optional, descriptor.fullName)
        }
    }

    @Test
    fun `정책 도입 전 v1과 v2의 모든 typed 결과 노드에서 각 필수 필드 누락을 거절한다`() {
        val nodePaths =
            mapOf(
                SplitMatchingResult.getDescriptor() to listOf("SplitResultCommand.apply"),
                SplitResultStream.getDescriptor() to listOf("SplitResultCommand.apply.stream"),
                SplitMatchingEffect.getDescriptor() to
                    listOf(
                        "SplitResultCommand.apply.effects[0]",
                        "SplitResultCommand.apply.effects[1]",
                        "SplitResultCommand.apply.effects[2]",
                    ),
                SplitTradeExecuted.getDescriptor() to
                    listOf(
                        "SplitResultCommand.apply.events[0].trade",
                        "SplitResultCommand.apply.events[1].trade",
                    ),
            )
        val expectedPaths =
            resultFieldPresence
                .flatMap { (descriptor, presence) ->
                    nodePaths.getValue(descriptor).flatMap { path -> presence.first.map { "$path/${descriptor.name}.$it" } }
                }.toSet()
        for ((version, decoder, value) in listOf(
            Triple(1, codec, result(2)),
            Triple(2, cancellationCodec, versionTwo(result(2))),
        )) {
            val apply = SplitResultDeliveryCommand.Apply(value)
            val bytes = decoder.encode(1, apply)
            assertEquals(SplitResultDeliveryEnvelope(1, apply), decoder.decode(bytes), "profile $version")
            val missingFields = missingRequiredResultFields(command(bytes))
            assertEquals(expectedPaths, missingFields.map { it.first }.toSet(), "profile $version")
            assertEquals(expectedPaths.size, missingFields.size, "profile $version")
            for ((path, missing) in missingFields) {
                val failure =
                    assertFailsWith<AdmissionMessageException>("profile $version $path") {
                        decoder.decode(frame(1, missing, version))
                    }
                val messageType = path.substringAfterLast('/').substringBefore('.')
                assertEquals("missing result $messageType field", failure.cause?.message, "profile $version $path")
            }
        }
    }

    @Test
    fun `정책 도입 전 결과는 주문 원문을 입력 참조로 바꿀 수 없다`() {
        for ((version, decoder, value) in listOf(
            Triple(1, codec, result(2)),
            Triple(2, cancellationCodec, versionTwo(result(2))),
        )) {
            val wire = command(decoder.encode(1, SplitResultDeliveryCommand.Apply(value)))
            for ((index, effect) in wire.apply.effectsList.withIndex()) {
                assertTrue(effect.hasOrigin() && !effect.hasInputOrigin())
                val reference = effect.toBuilder().setInputOrigin(true)
                for (invalid in listOf(reference.build(), reference.clearOrigin().build())) {
                    val changed = wire.toBuilder().setApply(wire.apply.toBuilder().setEffects(index, invalid)).build()
                    assertFailsWith<AdmissionMessageException>("profile $version effect $index") {
                        decoder.decode(frame(1, changed, version))
                    }
                }
            }
        }
    }

    @Test
    fun `v1과 v2의 명시한 0 engine frontier는 필드 누락이 아니다`() {
        for ((decoder, value) in listOf(codec to result(0), cancellationCodec to versionTwo(result(0)))) {
            val apply = SplitResultDeliveryCommand.Apply(value)
            val bytes = decoder.encode(1, apply)
            val wire = command(bytes).apply
            assertTrue(wire.hasEngineSequenceBefore())
            assertEquals(0L, wire.engineSequenceBefore)
            assertEquals(SplitResultDeliveryEnvelope(1, apply), decoder.decode(bytes))
        }
    }

    @Test
    fun `시장가 BUY 효과의 before와 after 수량은 생략할 수 있다`() {
        val value = marketTerminationResult(1, Side.BUY)
        val bytes = cancellationCodec.encode(1, SplitResultDeliveryCommand.Apply(value))
        val effect = command(bytes).apply.effectsList.single()
        assertTrue(!effect.hasBeforeQuantity())
        assertTrue(!effect.hasAfterQuantity())
        val restored = (cancellationCodec.decode(bytes).command as SplitResultDeliveryCommand.Apply).result
        assertEquals(value, restored)
        assertNull(restored.effects.single().beforeQuantity)
        assertNull(restored.effects.single().afterQuantity)
    }

    @Test
    fun `count 방향 enum context와 순번 모순은 거절한다`() {
        val wire = command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(2))))
        val value = wire.apply
        val invalid =
            listOf(
                value.toBuilder().setFormatVersion(2),
                value.toBuilder().setResultSequence(0),
                value.toBuilder().setResultSequence(100),
                value.toBuilder().setEventCount(value.eventCount + 1),
                value.toBuilder().setOutcomeValue(0),
                value.toBuilder().setOutcomeValue(99),
                value.toBuilder().setEngineSequenceBefore(-1),
                value.toBuilder().setStream(value.stream.toBuilder().setDirectionValue(99)),
                value.toBuilder().setStream(value.stream.toBuilder().clearFundsLineage()),
                value.toBuilder().setInput(
                    value.input.toBuilder().setContext(
                        value.input.context
                            .toBuilder()
                            .setOrdinal(8),
                    ),
                ),
                value.toBuilder().setEffects(1, value.getEffects(1).toBuilder().setDispositionValue(99)),
                value.toBuilder().setEffects(1, value.getEffects(1).toBuilder().setOrigin(value.input)),
            )
        for ((index, bad) in invalid.withIndex()) {
            assertFailsWith<AdmissionMessageException>("invalid result $index") {
                codec.decode(frame(1, wire.toBuilder().setApply(bad).build()))
            }
        }
        val ack = command(codec.encode(1, SplitResultDeliveryCommand.RecordAck(MatchingFundsSettledAck(stream, 1, context))))
        assertFailsWith<AdmissionMessageException> {
            codec.decode(frame(1, ack.toBuilder().setRecordAck(ack.recordAck.toBuilder().setThrough(-1)).build()))
        }
        val response = response(codec.encodeReply(reply()))
        for (bad in listOf(
            response.toBuilder().setRole(SplitRole.SPLIT_ROLE_UNSPECIFIED),
            response.toBuilder().setExpectedSequence(0),
            response.toBuilder().setResultIssued(-1),
            response.toBuilder().setLifecycle("UNRECOGNIZED"),
            response.toBuilder().setTopologySha256("g".repeat(64)),
        )) {
            assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, bad.build())) }
        }
    }

    @Test
    fun `engine frontier overflow is malformed while exact Long MAX frontier is preserved`() {
        val original = command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(1))))
        val result = original.apply
        val overflow = result.toBuilder().setEngineSequenceBefore(Long.MAX_VALUE).setEngineSequenceAfter(Long.MAX_VALUE)
        assertFailsWith<AdmissionMessageException> {
            codec.decode(frame(1, original.toBuilder().setApply(overflow).build()))
        }
        val exact =
            result
                .toBuilder()
                .setEngineSequenceBefore(Long.MAX_VALUE - 2)
                .setEngineSequenceAfter(Long.MAX_VALUE)
                .setEvents(
                    0,
                    result.getEvents(0).toBuilder().setTrade(
                        result
                            .getEvents(0)
                            .trade
                            .toBuilder()
                            .setEngineSequence(Long.MAX_VALUE - 1),
                    ),
                ).setEvents(
                    1,
                    result.getEvents(1).toBuilder().setEntered(
                        result
                            .getEvents(1)
                            .entered
                            .toBuilder()
                            .setEngineSequence(Long.MAX_VALUE),
                    ),
                ).build()
        val bytes = frame(1, original.toBuilder().setApply(exact).build())
        val restored = (codec.decode(bytes).command as SplitResultDeliveryCommand.Apply).result
        assertEquals(Long.MAX_VALUE, restored.engineSequenceAfter)
        assertEquals(listOf(Long.MAX_VALUE - 1, Long.MAX_VALUE), restored.events.map { it.engineSequence })
        assertContentEquals(bytes, codec.encode(1, SplitResultDeliveryCommand.Apply(restored)))
    }

    @Test
    fun `exact maximum frame is accepted and one more byte is rejected for encode and decode`() {
        val maximum = SplitResultDeliveryBoundaryFixture.frame(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        assertEquals(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES, maximum.bytes.size)
        val decoded = codec.decode(maximum.bytes)
        assertEquals(maximum.correlationId, decoded.correlationId)
        assertEquals(maximum.result, (decoded.command as SplitResultDeliveryCommand.Apply).result)
        assertContentEquals(maximum.bytes, codec.encode(maximum.correlationId, SplitResultDeliveryCommand.Apply(maximum.result)))

        val oversized = SplitResultDeliveryBoundaryFixture.frame(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + 1)
        assertEquals(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + 1, oversized.bytes.size)
        assertFailsWith<AdmissionMessageException> { codec.decode(oversized.bytes) }
        assertFailsWith<IllegalArgumentException> {
            codec.encode(oversized.correlationId, SplitResultDeliveryCommand.Apply(oversized.result))
        }
    }

    @Test
    fun `잘린 header 길이 범위 예약 비트와 구형schema를 거절한다`() {
        val bytes = codec.encode(1, SplitResultDeliveryCommand.DescribePeer)
        for (index in listOf(0, 2, 4, 6, 8)) {
            val damaged = bytes.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertFailsWith<AdmissionMessageException> { codec.decode(damaged) }
        }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes.copyOf(bytes.size - 1)) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes + 0) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes, -1) }
        assertFailsWith<AdmissionMessageException> { codec.decode(ByteArray(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + 1)) }
        val padded = ByteArray(bytes.size + 8).also { bytes.copyInto(it, 4) }
        assertEquals(codec.decode(bytes), codec.decode(padded, 4, bytes.size))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(bytes) }
    }

    @Test
    fun `중복과 많은 빈 repeated 원문을 생성 parser 할당 전에 거절한다`() {
        val bytes = codec.encode(1, SplitResultDeliveryCommand.DescribePeer)
        val body = bytes.copyOfRange(12, bytes.size)
        assertFailsWith<AdmissionMessageException> { codec.decode(frameBody(1, body + body)) }
        val entered = command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(2)))).apply.getEvents(2).entered
        val repeated =
            SplitResultCommand
                .newBuilder()
                .setCorrelationId(1)
                .setApply(
                    command(codec.encode(1, SplitResultDeliveryCommand.Apply(result(2))))
                        .apply
                        .toBuilder()
                        .clearEvents()
                        .addAllEvents(
                            List(SplitResultDeliveryCodec.MAX_RESULT_EVENTS + 1) {
                                SplitMatchingEvent
                                    .newBuilder()
                                    .setEntered(
                                        entered,
                                    ).build()
                            },
                        ),
                ).build()
        assertFailsWith<AdmissionMessageException> { codec.decode(frame(1, repeated)) }
        val response = response(codec.encodeReply(reply()))
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(frame(2, response.toBuilder().setCode("x".repeat(257)).build())) }
    }

    private fun compactResults(
        count: Int,
        admissionOffset: Long = 0,
        firstSequence: Long = 1_000L,
        firstEngine: Long = firstSequence,
        side: Side = Side.BUY,
        limitIoc: (Int) -> Boolean = { false },
        partialLast: Boolean = false,
        resultSequenceOffset: Long = 0,
    ): List<MatchingResultEnvelope> {
        val filled = Quantity(2)
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        val makerQuantity = if (partialLast) 2L * count else 192L
        val maker = input(100, makerSide, makerQuantity, "호가").copy(inputContractVersion = 2)
        var engineBefore = firstEngine - 1L
        return List(count) { index ->
            val sequence = firstSequence + index
            val immediate = limitIoc(index)
            val cancelled = if (partialLast && index == count - 1) Quantity(1) else Quantity.ZERO
            val initial = filled + cancelled
            val admission = input(sequence + admissionOffset, side, initial.value, "매수")
            val taker =
                admission.copy(
                    order = if (immediate) admission.order.copy(timeInForce = TimeInForce.IOC) else admission.order,
                    dispatchSequence = sequence,
                    marketAdmissionSequence = sequence,
                    inputContractVersion = 2,
                )
            val makerBefore = requireNotNull(maker.order.quantity) - Quantity(2L * index)
            val makerAfter = makerBefore - filled
            val trade =
                TradeExecuted(
                    taker.order.marketId,
                    engineBefore + 1,
                    maker.order.orderId,
                    taker.order.orderId,
                    maker.order.userId,
                    taker.order.userId,
                    taker.order.side,
                    requireNotNull(maker.order.price),
                    filled,
                )
            val events =
                if (immediate) {
                    listOf(trade, LimitIocTerminated(stream.marketId, engineBefore + 2, taker.order.orderId, filled, cancelled))
                } else {
                    listOf(trade)
                }
            val engineAfter = engineBefore + events.size
            val takerDisposition = if (immediate) MatchingOrderDisposition.IOC_TERMINATED else MatchingOrderDisposition.TERMINAL
            val result =
                MatchingResultEnvelope(
                    stream = stream,
                    resultSequence = sequence + resultSequenceOffset,
                    input = taker,
                    outcome = MatchingOutcome.MATCHED,
                    reason = null,
                    engineSequenceBefore = engineBefore,
                    engineSequenceAfter = engineAfter,
                    events = events,
                    effects =
                        listOf(
                            MatchingOrderEffect(taker, initial, cancelled, takerDisposition),
                            MatchingOrderEffect(
                                maker,
                                makerBefore,
                                makerAfter,
                                if (makerAfter.isZero()) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING,
                            ),
                        ),
                )
            engineBefore = engineAfter
            result
        }
    }

    private fun uncompressedCompactFrame(encoded: ByteArray): ByteArray {
        val header = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        val bodyLength = header.getInt(12)
        val plain = encoded.copyOf(12 + bodyLength)
        LZ4Factory.fastestJavaInstance().safeDecompressor().decompress(encoded, 16, encoded.size - 16, plain, 12, bodyLength)
        ByteBuffer
            .wrap(plain)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(6, (flags(encoded) - 1).toShort())
            .putInt(8, bodyLength)
        return plain
    }

    private fun result(
        makers: Int,
        user: String = "buyer",
        fixed: TradingMarketContext = context,
    ): MatchingResultEnvelope {
        val taker = input(makers + 1L, Side.BUY, makers + 1L, user, fixed)
        val origins = (1..makers).map { input(it.toLong(), Side.SELL, 1, user, fixed) }
        val events =
            origins.mapIndexed { index, maker ->
                TradeExecuted(
                    fixed.market.marketId,
                    makers + index + 1L,
                    maker.order.orderId,
                    taker.order.orderId,
                    maker.order.userId,
                    taker.order.userId,
                    Side.BUY,
                    requireNotNull(maker.order.price),
                    Quantity(1),
                )
            } +
                OrderEnteredBook(
                    fixed.market.marketId,
                    2L * makers + 1,
                    taker.order.orderId,
                    taker.order.userId,
                    Side.BUY,
                    Price(100),
                    Quantity(1),
                )
        return MatchingResultEnvelope(
            stream,
            makers + 1L,
            taker,
            MatchingOutcome.MATCHED,
            null,
            makers.toLong(),
            2L * makers + 1,
            events,
            listOf(MatchingOrderEffect(taker, taker.order.quantity, Quantity(1), MatchingOrderDisposition.RESTING)) +
                origins.map { MatchingOrderEffect(it, Quantity(1), Quantity.ZERO, MatchingOrderDisposition.TERMINAL) },
        )
    }

    private fun marketTerminationResult(
        sequence: Long,
        side: Side,
    ): MatchingResultEnvelope {
        val fixed = context.copy(market = context.market.copy(marketOrderProtectionBps = 1_000))
        val quantity = if (side == Side.SELL) Quantity(3) else null
        val budget = if (side == Side.BUY) Amount(300) else null
        val dispatch = marketInput(sequence, side, quantity, budget, fixed)
        val order = dispatch.order
        val terminated =
            MarketOrderTerminated(
                fixed.market.marketId,
                sequence,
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
            stream,
            sequence,
            dispatch,
            MatchingOutcome.MATCHED,
            null,
            sequence - 1,
            sequence,
            listOf(terminated),
            listOf(MatchingOrderEffect(dispatch, quantity, quantity, MatchingOrderDisposition.MARKET_TERMINATED)),
        )
    }

    private fun compactMarketResults(
        count: Int,
        side: Side,
    ): List<MatchingResultEnvelope> {
        val fixed = context.copy(market = context.market.copy(marketOrderProtectionBps = 1_000))
        val configuration =
            MatchingIntakeConfiguration(
                TradingRoleTopology(
                    TradingClusterManifest(
                        funds,
                        "result-wire-market",
                        "0".repeat(64),
                        "1".repeat(64),
                        19,
                        listOf(fixed),
                        TradingResourceLimits(),
                    ),
                    listOf(TradingMarketAssignment(fixed.market.marketId, matching, 13)),
                ),
                TradingRoleDeclaration(TradingServiceRole.MATCHING, matching, 19, listOf(fixed), mapOf(fixed.market.marketId to 13L)),
                inputContractVersion = 2,
            )
        val owner = ReservedMatchingState(configuration).also { it.initialize() }
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        val maker = input(1, makerSide, 2L * count + 1, "공급자", fixed).copy(inputContractVersion = 2)
        assertEquals(MatchingIntakeStatus.APPLIED, owner.apply(maker).status)
        return List(count) { index ->
            val sequence = index + 2L
            val quantity = if (side == Side.SELL) Quantity(2) else null
            val budget = if (side == Side.BUY) Amount(204) else null
            val applied = owner.apply(marketInput(sequence, side, quantity, budget, fixed))
            assertEquals(MatchingIntakeStatus.APPLIED, applied.status)
            assertNotNull(applied.result)
        }
    }

    private fun marketInput(
        sequence: Long,
        side: Side,
        quantity: Quantity?,
        budget: Amount?,
        fixed: TradingMarketContext,
    ): FundsOrderDispatch {
        val order =
            input(sequence, side, fixed = fixed).order.copy(
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                quantity = quantity,
                quoteBudget = budget,
            )
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                side,
                null,
                quantity,
                reservations.calculate(fixed.market, side, null, quantity, policy, OrderType.MARKET, budget),
                policy,
                OrderType.MARKET,
                budget,
            )
        return FundsOrderDispatch(
            FundsDispatchStream(funds, matching, fixed.market.marketId, 13, 19),
            sequence,
            sequence,
            sequence,
            order,
            reservation,
            fixed,
            inputContractVersion = 2,
        )
    }

    private fun cancellationResult(
        rejected: Boolean = false,
        sequence: Long = 2,
    ): MatchingResultEnvelope {
        val origin = input(sequence - 1).copy(inputContractVersion = 2)
        val cancellation =
            origin.copy(
                dispatchSequence = sequence,
                cancel =
                    FundsCancelDispatch(
                        TradingIdentifiers.cancel(funds, sequence + 5),
                        RequestToken(origin.order.userId, 3, 11, 5),
                        sequence + 5,
                        sequence - 1,
                    ),
            )
        return MatchingResultEnvelope(
            stream,
            sequence,
            cancellation,
            if (rejected) MatchingOutcome.CANCEL_REJECTED else MatchingOutcome.CANCELLED,
            null,
            sequence - 1,
            sequence,
            listOf(
                if (rejected) {
                    OrderCancelRejected(context.market.marketId, sequence, origin.order.orderId, origin.order.userId, "order not found")
                } else {
                    OrderCancelled(context.market.marketId, sequence, origin.order.orderId, origin.order.userId, Quantity(2))
                },
            ),
            if (rejected) {
                emptyList()
            } else {
                listOf(
                    MatchingOrderEffect(origin, Quantity(2), Quantity.ZERO, MatchingOrderDisposition.CANCELLED),
                )
            },
        )
    }

    private fun versionTwo(value: MatchingResultEnvelope): MatchingResultEnvelope =
        MatchingResultEnvelope(
            value.stream,
            value.resultSequence,
            value.input.copy(inputContractVersion = 2),
            value.outcome,
            value.reason,
            value.engineSequenceBefore,
            value.engineSequenceAfter,
            value.events,
            value.effects.map { it.copy(origin = it.origin.copy(inputContractVersion = 2)) },
        )

    private fun input(
        sequence: Long,
        side: Side = Side.BUY,
        quantity: Long = 2,
        user: String = "buyer",
        fixed: TradingMarketContext = context,
        source: ClusterLineage = funds,
        destination: ClusterLineage = matching,
    ): FundsOrderDispatch {
        val order =
            OrderAdmissionInput(
                fixed.market.marketId,
                TradingIdentifiers.order(source, sequence),
                UserId(user),
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(100),
                Quantity(quantity),
            )
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                side,
                order.price,
                order.quantity,
                reservations.calculate(fixed.market, side, order.price, order.quantity, fixed.feePolicySnapshot),
                fixed.feePolicySnapshot,
            )
        return FundsOrderDispatch(
            FundsDispatchStream(source, destination, order.marketId, 13, 19),
            sequence,
            sequence,
            sequence,
            order,
            reservation,
            fixed,
        )
    }

    private fun reply() =
        SplitResultDeliveryReply(
            91,
            "APPLIED",
            TradingServiceRole.FUNDS,
            funds,
            "a".repeat(64),
            8192,
            lifecycle = TradingLifecycle.RUNNING,
        )

    private fun command(bytes: ByteArray): SplitResultCommand = SplitResultCommand.parser().parseFrom(bytes, 12, bytes.size - 12)

    private fun response(bytes: ByteArray): SplitResultReply = SplitResultReply.parser().parseFrom(bytes, 12, bytes.size - 12)

    private fun flags(bytes: ByteArray): Int =
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getShort(6)
            .toInt() and 65_535

    private fun withFirstResult(
        wire: SplitResultCommand,
        result: SplitMatchingResult.Builder,
    ): SplitResultCommand = wire.toBuilder().setApplyBatch(wire.applyBatch.toBuilder().setResults(0, result)).build()

    private fun compressedFrameBody(
        kind: Int,
        body: ByteArray,
    ): ByteArray {
        val compressed = LZ4Factory.fastestJavaInstance().fastCompressor().compress(body)
        val payload = ByteArray(Int.SIZE_BYTES + compressed.size)
        ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size)
        compressed.copyInto(payload, Int.SIZE_BYTES)
        return frameBody(kind, payload, 2).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(6, 3) }
    }

    private fun frame(
        kind: Int,
        message: Message,
        version: Int = 1,
    ): ByteArray = frameBody(kind, message.toByteArray(), version)

    private fun frameBody(
        kind: Int,
        body: ByteArray,
        version: Int = 1,
    ): ByteArray =
        ByteArray(12 + body.size).also {
            ByteBuffer
                .wrap(it)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort(89)
                .putShort(version.toShort())
                .putShort(kind.toShort())
                .putShort(0)
                .putInt(body.size)
            body.copyInto(it, 12)
        }

    private fun mutations(
        message: Message,
        unknown: Boolean,
    ): List<Pair<String, Message>> {
        val result = mutableListOf<Pair<String, Message>>()
        val unknownFields =
            UnknownFieldSet
                .newBuilder()
                .addField(
                    127,
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addVarint(1)
                        .build(),
                ).build()
        if (unknown) result += message.descriptorForType.name to message.toBuilder().setUnknownFields(unknownFields).build()
        for ((field, value) in message.allFields) {
            if (!unknown && field.name !in setOf("reason", "released_amount")) {
                result += field.fullName to message.toBuilder().clearField(field).build()
            }
            if (value is Message) {
                for ((path, nested) in mutations(value, unknown)) result += path to message.toBuilder().setField(field, nested).build()
            } else if (value is List<*>) {
                value.forEachIndexed { index, row ->
                    if (row is Message) {
                        for ((path, nested) in mutations(row, unknown)) {
                            result += path to message.toBuilder().setRepeatedField(field, index, nested).build()
                        }
                    }
                }
            }
        }
        return result
    }

    private fun missingRequiredResultFields(
        message: Message,
        path: String = message.descriptorForType.name,
    ): List<Pair<String, Message>> {
        val result = mutableListOf<Pair<String, Message>>()
        val required = resultFieldPresence[message.descriptorForType]?.first.orEmpty()
        for ((field, value) in message.allFields) {
            if (field.name in required) {
                result += "$path/${message.descriptorForType.name}.${field.name}" to message.toBuilder().clearField(field).build()
            }
            if (value is Message) {
                for ((nestedPath, nested) in missingRequiredResultFields(value, "$path.${field.name}")) {
                    result += nestedPath to message.toBuilder().setField(field, nested).build()
                }
            } else if (value is List<*>) {
                value.forEachIndexed { index, row ->
                    if (row is Message) {
                        for ((nestedPath, nested) in missingRequiredResultFields(row, "$path.${field.name}[$index]")) {
                            result += nestedPath to message.toBuilder().setRepeatedField(field, index, nested).build()
                        }
                    }
                }
            }
        }
        return result
    }
}
