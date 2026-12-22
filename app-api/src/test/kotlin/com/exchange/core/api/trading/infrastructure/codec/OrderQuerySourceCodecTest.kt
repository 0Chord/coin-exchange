package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.ledger.SettlementFactCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceEnvelope
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.common.Amount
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
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettledTrade
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.agrona.concurrent.UnsafeBuffer
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrderQuerySourceCodecTest {
    private val codec = OrderQuerySourceCodec()
    private val funds = ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE)
    private val matching = ClusterLineage(3, 4)
    private val consumer = "주문-조회"
    private val policy =
        TradingFeePolicySnapshot(
            FeeProductType.SPOT,
            FeeTier.VVIP,
            17,
            MakerTakerFeeRates(FeeRate(7_000), FeeRate(15_000)),
        )
    private val context =
        TradingMarketContext(
            MarketDefinition(MarketId("코인-원화"), AssetId("코인"), AssetId("원화"), 0, 1, 1),
            policy,
            7,
        )
    private val stream = MatchingResultStream(matching, funds, context.market.marketId, 13, 19)

    @Test
    fun `조회 제어 명령은 전역과 마켓 범위 및 누적 확인의 영 값을 보존한다`() {
        val commands =
            listOf(
                OrderQuerySourceCommand.Describe,
                OrderQuerySourceCommand.Read(consumer, null, 1),
                OrderQuerySourceCommand.Read(consumer, context.market.marketId.value, Long.MAX_VALUE),
                OrderQuerySourceCommand.Acknowledge(consumer, null, 0),
                OrderQuerySourceCommand.Acknowledge(consumer, context.market.marketId.value, Long.MAX_VALUE),
                OrderQuerySourceCommand.ReadSettlements(consumer, context.market.marketId.value, Long.MAX_VALUE),
                OrderQuerySourceCommand.AcknowledgeSettlements(consumer, context.market.marketId.value, 0),
            )
        for (command in commands) {
            val bytes = codec.encode(Long.MAX_VALUE, command)
            assertEquals(OrderQuerySourceEnvelope(Long.MAX_VALUE, command), codec.decode(bytes))
            val padded = ByteArray(7) + bytes + ByteArray(3)
            assertTrue(OrderQuerySourceCodec.isQueryFrame(UnsafeBuffer(padded), 7, bytes.size))
            assertFalse(OrderQuerySourceCodec.isQueryFrame(UnsafeBuffer(padded), 7, 3))
        }
    }

    @Test
    fun `조회 등록에서 호가표를 복원하고 중복과 훼손 및 예약된 필드를 거절한다`() {
        val fixed = context.copy(market = context.market.copy(quoteAssetId = AssetId("KRW")))
        val bands = listOf(PriceTickBand(1, 1), PriceTickBand(1_000, 10))
        val rules = OrderRules.initial(AssetId("KRW"), 8, bands, 100, 1_000_000)
        val tiered = fixed.copy(market = fixed.market.copy(rules = rules))
        val bytes = PolicyCodec.encodeInitialRules(rules)
        require(bytes.size < 128)
        val field = (byteArrayOf(0x62, bytes.size.toByte()) + bytes).toHexString()
        for (version in 1..2) {
            val decoder = OrderQuerySourceCodec(version)
            val source = metadata().copy(contexts = mapOf(fixed.market.marketId.value to fixed), inputContractVersion = version)
            val frame = decoder.encodeReply(source)
            assertEquals(source, decoder.decodeReply(frame))
            val expected = source.copy(contexts = mapOf(tiered.market.marketId.value to tiered))
            assertEquals(expected, decoder.decodeReply(appendContextField(frame, field)))
            assertEquals(expected, decoder.decodeReply(decoder.encodeReply(expected)))
            for (invalid in listOf("5001", "508180808010", "6200", "620101", field.dropLast(2), field + field)) {
                assertFailsWith<IllegalArgumentException>(invalid) { decoder.decodeReply(appendContextField(frame, invalid)) }
            }
        }
    }

    @Test
    fun `정산을 지원하는 소스만 새 응답과 보존 위치를 보낸다`() {
        val legacy = metadata()
        val legacyBytes = codec.encodeReply(legacy)
        assertEquals(1, legacyBytes[2].toInt())
        assertEquals(legacy, codec.decodeReply(legacyBytes))
        val progress = legacy.progress.last().copy(settlement = QueryFactsProgress(4, 3, 1, 140))
        val settlement = legacy.copy(capabilityVersion = 2, progress = listOf(legacy.progress.first(), progress))
        val settlementBytes = codec.encodeReply(settlement)
        assertEquals(2, settlementBytes[2].toInt())
        assertEquals(settlement, codec.decodeReply(settlementBytes))
    }

    @Test
    fun `정산 결과는 양쪽 수수료와 확정 시각 및 분개 순서를 그대로 전송한다`() {
        val market = context.market.marketId
        val trade =
            TradeExecuted(market, 8, OrderId("매도"), OrderId("매수"), UserId("maker"), UserId("taker"), Side.BUY, Price(100), Quantity(1))
        val asset = context.market.baseAssetId
        val transaction =
            LedgerTransaction(
                "정산-ID",
                "MATCHING:${market.value}:8",
                LedgerTransactionType.SETTLEMENT,
                Instant.ofEpochSecond(25, 123_456_789),
                listOf(
                    LedgerPosting("매도 주문 예약", asset, LedgerPostingSide.DEBIT, Amount(1)),
                    LedgerPosting("매수자 잔고", asset, LedgerPostingSide.CREDIT, Amount(1)),
                ),
            )
        val fact = SettlementFact(stream, 3, listOf(SettledTrade(trade, transaction, Amount(0), Amount(2))))
        val expected = OrderQuerySourceReply(9, "FACT", settlement = fact, capabilityVersion = 2)
        val bytes = codec.encodeReply(expected)
        assertEquals(expected, codec.decodeReply(bytes))
        assertEquals(fact, SettlementFactCodec.decode(SettlementFactCodec.encode(fact)))
        assertFailsWith<IllegalArgumentException> { codec.decodeReply(bytes + byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { SettlementFactCodec.decode(SettlementFactCodec.encode(fact).dropLast(1).toByteArray()) }
    }

    @Test
    fun `두 역할의 원본 정체성 정책 및 발급 회수 정산 위치를 보존한다`() {
        for (role in listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING)) {
            val expected = metadata(role)
            val restored = codec.decodeReply(codec.encodeReply(expected))
            assertEquals(expected, restored)
            assertEquals(context, restored.contexts.getValue(context.market.marketId.value))
            assertEquals(stream, restored.streams.getValue(context.market.marketId.value))
            assertEquals(3L, restored.progress.last().financialThrough)
            assertNull(restored.admission)
            assertNull(restored.result)
        }
        for (consumerId in listOf("", "-")) {
            val reply = metadata().copy(consumerId = consumerId)
            assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)))
        }
    }

    @Test
    fun `기존 역할의 최대 128마켓 배치표와 진행 위치를 제어 응답 상한 안에 보존한다`() {
        val contexts =
            (0 until 128).associate { i ->
                val marketId = MarketId("M$i-QUOTE")
                marketId.value to context.copy(market = context.market.copy(marketId = marketId), ordinal = i)
            }
        val streams = contexts.mapValues { (_, value) -> stream.copy(marketId = value.market.marketId) }
        val progress = listOf(OrderQuerySourceProgress(null, 0, 0)) + contexts.keys.map { OrderQuerySourceProgress(it, 0, 0) }
        val expected = metadata().copy(contexts = contexts, streams = streams, progress = progress)
        val bytes = codec.encodeReply(expected)
        assertTrue(bytes.size <= OrderQuerySourceCodec.MAX_CONTROL_BYTES)
        assertEquals(expected, codec.decodeReply(bytes))
    }

    @Test
    fun `빈 원본도 입력 계약을 알리고 미지원 버전을 준비 상태로 정규화하지 않는다`() {
        for (version in listOf(1, 2)) {
            val reply = metadata().copy(inputContractVersion = version)
            assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)))
        }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(metadata().copy(inputContractVersion = 3)) }
        val damaged = codec.encodeReply(metadata())
        ByteBuffer.wrap(damaged).putInt(damaged.size - 4, 3)
        assertFailsWith<IllegalArgumentException> { codec.decodeReply(damaged) }
    }

    @Test
    fun `기존 자금과 매칭 로그를 두 버전 모두 재생하고 같은 바이트를 발행한다`() {
        for (version in 1..2) {
            val query = OrderQuerySourceCodec(version)
            val order = input(version)
            val matching = result(order)
            val dispatchBytes = recordedFrame("dispatch-v$version")
            val resultBytes = recordedFrame("result-v$version")

            assertEquals(order, query.decodeReply(dispatchBytes).admission)
            assertEquals(matching, query.decodeReply(resultBytes).result)
            assertContentEquals(dispatchBytes, query.admissionBytes(99, order))
            assertContentEquals(resultBytes, query.resultBytes(83, matching))
        }
        val description = recordedFrame("source-funds")
        assertEquals(metadata(), codec.decodeReply(description))
        assertContentEquals(description, codec.encodeReply(metadata()))
    }

    private fun recordedFrame(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/trading/delivery/$name.bin")).use { it.readBytes() }

    @Test
    fun `접수와 전체 결과 응답은 기존 단일 원문 frame의 bytes와 정책을 그대로 유지한다`() {
        for (version in listOf(1, 2)) {
            val query = OrderQuerySourceCodec(version)
            val input = input(version)
            val originalAdmission = SplitOrderDeliveryCodec(version).encode(57, SplitOrderDeliveryCommand.Apply(input))
            assertContentEquals(originalAdmission, query.admissionBytes(57, input))
            assertContentEquals(originalAdmission, query.encodeReply(OrderQuerySourceReply(57, "FACT", admission = input)))
            val decodedAdmission = query.decodeReply(originalAdmission)
            assertEquals(57L, decodedAdmission.correlationId)
            assertEquals("FACT", decodedAdmission.code)
            assertEquals(input, decodedAdmission.admission)
            assertNull(decodedAdmission.result)

            val result = result(input)
            val originalResult = SplitResultDeliveryCodec(version).encode(58, SplitResultDeliveryCommand.Apply(result))
            assertContentEquals(originalResult, query.resultBytes(58, result))
            assertContentEquals(originalResult, query.encodeReply(OrderQuerySourceReply(58, "FACT", result = result)))
            val decodedResult = query.decodeReply(originalResult)
            assertEquals(58L, decodedResult.correlationId)
            assertEquals("FACT", decodedResult.code)
            assertEquals(result, decodedResult.result)
            assertEquals(result.effects, decodedResult.result!!.effects)
            assertNull(decodedResult.admission)
        }
    }

    @Test
    fun `최대 결과 frame도 작은 제어 응답 한도와 독립적으로 원문 그대로 운반한다`() {
        val maximum = SplitResultDeliveryBoundaryFixture.frame(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES, inputContractVersion = 2)
        assertTrue(maximum.bytes.size > OrderQuerySourceCodec.MAX_CONTROL_BYTES)
        assertContentEquals(maximum.bytes, codec.resultBytes(maximum.correlationId, maximum.result))
        assertContentEquals(maximum.bytes, codec.encodeReply(OrderQuerySourceReply(maximum.correlationId, "FACT", result = maximum.result)))
        val restored = codec.decodeReply(maximum.bytes)
        assertEquals(maximum.correlationId, restored.correlationId)
        assertEquals(maximum.result, restored.result)
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(maximum.bytes.copyOf(maximum.bytes.size - 1)) }
        assertFailsWith<AdmissionMessageException> { codec.decodeReply(maximum.bytes + 0) }
    }

    @Test
    fun `제어와 메타데이터의 모든 잘림과 잘못된 schema 버전 종류 및 뒤따른 bytes를 거절한다`() {
        val command = codec.encode(77, OrderQuerySourceCommand.Read(consumer, context.market.marketId.value, 1))
        val reply = codec.encodeReply(metadata())
        for (length in command.indices) {
            assertFailsWith<IllegalArgumentException>("command prefix $length") { codec.decode(command.copyOf(length)) }
        }
        for (length in reply.indices) {
            assertFailsWith<IllegalArgumentException>("reply prefix $length") { codec.decodeReply(reply.copyOf(length)) }
        }
        for (index in listOf(1, 2, 3)) {
            val damagedCommand = command.copyOf().also { it[index] = (it[index].toInt() + 1).toByte() }
            val damagedReply = reply.copyOf().also { it[index] = (it[index].toInt() + 1).toByte() }
            assertFailsWith<IllegalArgumentException> { codec.decode(damagedCommand) }
            assertFailsWith<IllegalArgumentException> { codec.decodeReply(damagedReply) }
        }
        val unknownCommand = codec.encode(77, OrderQuerySourceCommand.Describe).also { it[12] = 99 }
        assertFailsWith<IllegalArgumentException> { codec.decode(unknownCommand) }
        assertFailsWith<IllegalArgumentException> {
            codec.decodeReply(SplitOrderDeliveryCodec(2).encode(77, SplitOrderDeliveryCommand.DescribePeer))
        }
        assertFailsWith<IllegalArgumentException> {
            codec.decodeReply(SplitResultDeliveryCodec(2).encode(77, SplitResultDeliveryCommand.DescribePeer))
        }
        assertFailsWith<IllegalArgumentException> { codec.decode(command + 0) }
        assertFailsWith<IllegalArgumentException> { codec.decodeReply(reply + 0) }
        assertFailsWith<IllegalArgumentException> { codec.decode(ByteArray(OrderQuerySourceCodec.MAX_CONTROL_BYTES + 1)) }
        assertFailsWith<IllegalArgumentException> { codec.decodeReply(ByteArray(OrderQuerySourceCodec.MAX_CONTROL_BYTES + 1)) }
    }

    @Test
    fun `입력과 응답의 음수 미래 위치 및 과다 마켓 수를 정규화하지 않고 거절한다`() {
        val read = codec.encode(77, OrderQuerySourceCommand.Read(consumer, null, 1))
        val ack = codec.encode(77, OrderQuerySourceCommand.Acknowledge(consumer, null, 1))
        assertFailsWith<IllegalArgumentException> { codec.decode(replaceLong(read, 4, 0)) }
        assertFailsWith<IllegalArgumentException> { codec.decode(replaceLong(read, read.size - 8, 0)) }
        assertFailsWith<IllegalArgumentException> { codec.decode(replaceLong(ack, ack.size - 8, -1)) }
        assertFailsWith<IllegalArgumentException> { codec.encode(0, OrderQuerySourceCommand.Describe) }
        assertFailsWith<IllegalArgumentException> { codec.encode(77, OrderQuerySourceCommand.Read(consumer, null, 0)) }
        assertFailsWith<IllegalArgumentException> { codec.encode(77, OrderQuerySourceCommand.Acknowledge(consumer, null, -1)) }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(metadata().copy(correlationId = 0)) }
        assertFailsWith<IllegalArgumentException> {
            codec.encodeReply(metadata().copy(progress = listOf(OrderQuerySourceProgress(null, 1, 2))))
        }
        val metadata = codec.encodeReply(metadata(TradingServiceRole.MATCHING))
        for (damaged in listOf(
            replaceLong(metadata, 4, 0),
            replaceLong(metadata, metadata.size - 28, -1),
            replaceLong(metadata, metadata.size - 20, 6),
            replaceLong(metadata, metadata.size - 12, -1),
        )) {
            assertFailsWith<IllegalArgumentException> { codec.decodeReply(damaged) }
        }
        val tooManyMarkets = metadata.copyOf()
        ByteBuffer.wrap(tooManyMarkets).putInt(streamCountOffset(metadata), OrderQuerySourceCodec.MAX_MARKETS + 1)
        assertFailsWith<IllegalArgumentException> { codec.decodeReply(tooManyMarkets) }
    }

    @Test
    fun `소비자 식별자는 정확한 UTF8 byte 경계와 다국어 내용을 보존한다`() {
        val maximum = "한".repeat(85) + "a"
        assertEquals(256, maximum.toByteArray(Charsets.UTF_8).size)
        val command = OrderQuerySourceCommand.Read(maximum, context.market.marketId.value, 1)
        assertEquals(command, codec.decode(codec.encode(77, command)).command)
        assertFailsWith<IllegalArgumentException> { codec.encode(77, command.copy(consumerId = maximum + "b")) }
        assertFailsWith<IllegalArgumentException> { codec.decode(readFrame(maximum + "b")) }
        assertFailsWith<IllegalArgumentException> { codec.decode(readFrame(" ")) }
        val malformed = readFrame("abc")
        // header·correlation·종류·문자열 길이 뒤 첫 byte는 UTF8 시작 byte여야 한다.
        malformed[15] = 0xFF.toByte()
        assertFailsWith<IllegalArgumentException> { codec.decode(malformed) }
    }

    @Test
    fun `복구 증거는 자동 만료 뒤 주문 전달보다 앞선 정산 순번을 보존한다`() {
        val recovery = OrderQueryRecovery(1_024, 2, 2, 3, emptyList())
        val matching = metadata(TradingServiceRole.MATCHING).copy(code = "RECOVERY", capabilityVersion = 2, recovery = recovery)
        val funds =
            metadata().copy(
                code = "RECOVERY",
                capabilityVersion = 2,
                recovery = recovery,
                ledgerProgress = FundsLedgerProgress(0, 0, true, FundsLedgerBatch.GENESIS_DIGEST),
            )
        for (reply in listOf(funds, matching)) {
            assertEquals(recovery, codec.decodeReply(codec.encodeReply(reply)).recovery)
        }
        assertFailsWith<IllegalArgumentException> { recovery.copy(issued = 0, matchingAppliedThrough = 0) }
        assertFailsWith<IllegalArgumentException> { recovery.copy(matchingAppliedThrough = 3) }
    }

    @Test
    fun `금액형 미완료 예약의 복구 증거는 수량을 만들지 않고 자산과 남은 hold를 보존한다`() {
        val budgetOrder =
            OrderQueryRecoveryOrder(
                orderId = TradingIdentifiers.order(funds, 1),
                userId = UserId("budget-buyer"),
                remainingQuantity = null,
                assetId = context.market.quoteAssetId,
                hold = Amount(300),
            )
        val recovery = OrderQueryRecovery(32, 1, 0, 0, listOf(budgetOrder))
        val reply =
            metadata().copy(
                code = "RECOVERY",
                capabilityVersion = 2,
                recovery = recovery,
                ledgerProgress = FundsLedgerProgress(0, 0, true, FundsLedgerBatch.GENESIS_DIGEST),
            )

        val restored = codec.decodeReply(codec.encodeReply(reply))

        assertEquals(recovery, restored.recovery)
        assertNull(
            restored.recovery!!
                .orders
                .single()
                .remainingQuantity,
        )
        assertEquals(
            Amount(300),
            restored.recovery!!
                .orders
                .single()
                .hold,
        )
        assertFailsWith<IllegalArgumentException> { budgetOrder.copy(assetId = null, hold = null) }
        assertFailsWith<IllegalArgumentException> { budgetOrder.copy(hold = Amount.ZERO) }
        assertFailsWith<IllegalArgumentException> { budgetOrder.copy(remainingQuantity = Quantity.ZERO) }
    }

    private fun metadata(role: TradingServiceRole = TradingServiceRole.FUNDS): OrderQuerySourceReply =
        OrderQuerySourceReply(
            77,
            "DESCRIBED",
            role,
            if (role == TradingServiceRole.FUNDS) funds else matching,
            "a".repeat(64),
            consumer,
            mapOf(context.market.marketId.value to stream),
            mapOf(context.market.marketId.value to context),
            if (role == TradingServiceRole.FUNDS) {
                listOf(OrderQuerySourceProgress(null, 5, 2), OrderQuerySourceProgress(context.market.marketId.value, 0, 0, 3))
            } else {
                listOf(OrderQuerySourceProgress(context.market.marketId.value, 5, 2, 3))
            },
        )

    private fun input(version: Int): FundsOrderDispatch {
        val order =
            OrderAdmissionInput(
                context.market.marketId,
                TradingIdentifiers.order(funds, 5),
                UserId("구매자"),
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(100),
                Quantity(3),
            )
        val calculator = OrderReservationCalculator(TradingFeeReserveCalculator())
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                calculator.calculate(context.market, order.side, order.price, order.quantity, policy),
                policy,
            )
        return FundsOrderDispatch(
            FundsDispatchStream(funds, matching, order.marketId, 13, 19),
            3,
            5,
            3,
            order,
            reservation,
            context,
            inputContractVersion = version,
        )
    }

    private fun result(input: FundsOrderDispatch): MatchingResultEnvelope =
        MatchingResultEnvelope(
            stream,
            3,
            input,
            MatchingOutcome.MATCHED,
            null,
            7,
            8,
            listOf(OrderEnteredBook(input.order.marketId, 8, input.order.orderId, input.order.userId, Side.BUY, Price(100), Quantity(3))),
            listOf(MatchingOrderEffect(input, Quantity(3), Quantity(3), MatchingOrderDisposition.RESTING)),
        )

    private fun replaceLong(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ): ByteArray = bytes.copyOf().also { ByteBuffer.wrap(it).putLong(offset, value) }

    private fun appendContextField(
        bytes: ByteArray,
        hex: String,
    ): ByteArray {
        val field =
            java.util.HexFormat
                .of()
                .parseHex(hex)
        val offset =
            DataInputStream(ByteArrayInputStream(bytes)).use {
                it.skipNBytes(streamCountOffset(bytes).toLong())
                check(it.readInt() == 1)
                it.readUTF()
                it.skipNBytes(6L * Long.SIZE_BYTES)
                bytes.size - it.available()
            }
        val size = ByteBuffer.wrap(bytes).getInt(offset)
        val end = offset + Int.SIZE_BYTES + size
        val result = bytes.copyOf(end) + field + bytes.copyOfRange(end, bytes.size)
        ByteBuffer.wrap(result).putInt(offset, size + field.size)
        return result
    }

    private fun streamCountOffset(bytes: ByteArray): Int =
        DataInputStream(ByteArrayInputStream(bytes)).use {
            it.skipNBytes(12)
            it.readUTF()
            it.readUTF()
            it.skipNBytes(16)
            it.readUTF()
            if (it.readBoolean()) it.readUTF()
            bytes.size - it.available()
        }

    private fun readFrame(consumerId: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeShort(OrderQuerySourceCodec.SCHEMA)
            it.writeByte(1)
            it.writeByte(1)
            it.writeLong(77)
            it.writeByte(1)
            it.writeUTF(consumerId)
            it.writeBoolean(false)
            it.writeLong(1)
        }
        return bytes.toByteArray()
    }
}
