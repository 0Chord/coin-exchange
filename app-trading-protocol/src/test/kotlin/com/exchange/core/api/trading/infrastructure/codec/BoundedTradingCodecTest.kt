package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandEnvelope
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedResponseMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.topology.ClusterLineage
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand as WireCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingReply as WireResponse

class BoundedTradingCodecTest {
    private val codec = BoundedTradingCodec()
    private val token = RequestToken(UserId("U1"), 0, 1, 7)
    private val intent = OrderIntent(MarketId("BTC-USDT"), 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(200_000_000))

    @Test
    fun `시장 버전과 회원 버전 0을 모두 재생하고 한 쪽만 있는 요청은 거부한다`() {
        val old = BoundedCommandMapper.toWire(17, BoundedTradingCommand.Admit(token, intent))

        fun revised(vararg bytes: Byte): WireCommand = old.toBuilder().setAdmission(old.admission.toBuilder().mergeFrom(bytes)).build()

        // int64 fields 16 and 17. Presence of member revision zero matters.
        val wire = revised(0x80.toByte(), 1, 4, 0x88.toByte(), 1, 0)
        val decoded = BoundedCommandMapper.fromWire(wire)
        assertEquals(wire, BoundedCommandMapper.toWire(decoded.correlationId, decoded.command))
        assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(revised(0x80.toByte(), 1, 4)) }
        assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(revised(0x88.toByte(), 1, 0)) }
    }

    @Test
    fun `정책 변경 재확인과 정책에 따른 최종 거절을 구분한다`() {
        val retry = BoundedTradingReply(17, "POLICY_CHANGED", 88)
        assertEquals(retry, codec.decodeResponse(codec.encode(retry)))
        for (reason in listOf(OrderAdmissionResult.Reason.MARKET_CLOSED, OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION)) {
            val receipt = AdmissionReceipt(AdmissionCode.REJECTED, reason = reason)
            val rejection = BoundedTradingReply(17, "REJECTED", 88, receipt)
            assertEquals(rejection, codec.decodeResponse(codec.encode(rejection)))
        }
    }

    @Test
    fun `body 매핑과 공개 v3 wrapper는 같은 원본과 golden 바이트를 유지한다`() {
        val progress = codec.encode(17, BoundedTradingCommand.Progress)
        assertContentEquals(byteArrayOf(5, 0, 20, 0, 87, 0, 3, 0, 8, 17, 0x80.toByte(), 1, 1), progress)
        val response = BoundedTradingReply(17, "OK", 0)
        assertContentEquals(byteArrayOf(8, 0, 21, 0, 87, 0, 3, 0, 8, 17, 18, 2, 79, 75, 24, 0), codec.encode(response))
        val intents =
            listOf(
                intent,
                OrderIntent(intent.marketId, 1, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(300)),
                OrderIntent(intent.marketId, 1, Side.SELL, OrderType.MARKET, TimeInForce.IOC, null, Quantity(3)),
            )
        for (value in intents) {
            val command = BoundedTradingCommand.Admit(token, value)
            val body = BoundedCommandMapper.toWire(17, command)
            val framed = codec.encode(17, command)
            assertContentEquals(body.toByteArray(), framed.copyOfRange(8, framed.size))
            assertEquals(codec.decode(framed), BoundedCommandMapper.fromWire(body))
        }
        val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, OrderId("O2example"), 4, 2)
        for (reply in listOf(response, BoundedTradingReply(17, "ACCEPTED", 640, receipt, lineage = ClusterLineage(1, 2)))) {
            val body = BoundedResponseMapper.toWire(reply)
            val framed = codec.encode(reply)
            assertContentEquals(body.toByteArray(), framed.copyOfRange(8, framed.size))
            assertEquals(codec.decodeResponse(framed), BoundedResponseMapper.fromWire(body))
            assertFailsWith<AdmissionMessageException> { codec.decodeResponse(framed.copyOf(framed.size - 1)) }
        }
    }

    @Test
    fun `지정가 IOC 접수는 예전 원문과 구분되어 재생된다`() {
        val ioc = intent.copy(timeInForce = TimeInForce.IOC)
        val old = BoundedTradingCommand.Admit(token, ioc)
        val supported = old.copy(allowLimitIoc = true)

        val oldBody = BoundedCommandMapper.toWire(17, old)
        val supportedBody = BoundedCommandMapper.toWire(17, supported)
        assertEquals(false, oldBody.admission.hasAllowLimitIoc())
        assertEquals(true, supportedBody.admission.allowLimitIoc)
        assertEquals(old, codec.decode(codec.encode(17, old)).command)
        assertEquals(supported, codec.decode(codec.encode(17, supported)).command)
    }

    @Test
    fun `지정가 FOK 접수는 명시적으로 표시하고 구형 marker 없는 원문을 거절한다`() {
        val fok = intent.copy(timeInForce = TimeInForce.FOK)
        val supported = BoundedTradingCommand.Admit(token, fok, allowLimitFok = true)
        val supportedBody = BoundedCommandMapper.toWire(17, supported)
        assertEquals(3, supportedBody.admission.timeInForceValue)
        assertEquals(true, supportedBody.admission.allowLimitFok)
        assertEquals(BoundedCommandEnvelope(17, supported), BoundedCommandMapper.fromWire(supportedBody))
        assertFailsWith<IllegalArgumentException> { codec.encode(17, supported) }
        assertFailsWith<AdmissionMessageException> { codec.decode(boundedFrame(20, supportedBody)) }

        val old = BoundedTradingCommand.Admit(token, intent.copy(timeInForce = TimeInForce.IOC), allowLimitIoc = true)
        val oldBody = BoundedCommandMapper.toWire(17, old)
        assertEquals(2, oldBody.admission.timeInForceValue)
        assertEquals(false, oldBody.admission.hasAllowLimitFok())
        assertEquals(old, codec.decode(codec.encode(17, old)).command)

        for (unmarked in listOf(
            supportedBody.admission.toBuilder().clearAllowLimitFok(),
            supportedBody.admission.toBuilder().setAllowLimitFok(false),
        )) {
            val raw = supportedBody.toBuilder().setAdmission(unmarked).build()
            assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(raw) }
        }
        val wrongMarker = oldBody.toBuilder().setAdmission(oldBody.admission.toBuilder().setAllowLimitFok(true)).build()
        assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(wrongMarker) }
    }

    @Test
    fun `지정가 GTD 시각을 split 원문에 보존하고 누락 또는 잘못된 주문 조합을 거절한다`() {
        val gtd = intent.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = 1_799_000_000_123)
        val command = BoundedTradingCommand.Admit(token, gtd)
        val body = BoundedCommandMapper.toWire(17, command)
        assertEquals(4, body.admission.timeInForceValue)
        assertEquals(gtd.expiresAtEpochMillis, body.admission.expiresAtEpochMillis)
        assertEquals(BoundedCommandEnvelope(17, command), BoundedCommandMapper.fromWire(body))
        assertFailsWith<IllegalArgumentException> { codec.encode(17, command) }
        assertFailsWith<AdmissionMessageException> { codec.decode(boundedFrame(20, body)) }

        val missing = body.toBuilder().setAdmission(body.admission.toBuilder().clearExpiresAtEpochMillis()).build()
        assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(missing) }
        val gtc = BoundedCommandMapper.toWire(17, BoundedTradingCommand.Admit(token, intent))
        val unexpected = gtc.toBuilder().setAdmission(gtc.admission.toBuilder().setExpiresAtEpochMillis(1)).build()
        assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(unexpected) }
    }

    @Test
    fun `body reader도 unknown 필드와 필수값 누락을 공개 wrapper와 같이 거절한다`() {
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
        val command = BoundedCommandMapper.toWire(17, BoundedTradingCommand.Admit(token, intent))
        val badCommands = mutableListOf(command.toBuilder().setUnknownFields(unknown).build(), WireCommand.getDefaultInstance())
        badCommands += command.toBuilder().setAdmission(command.admission.toBuilder().setUnknownFields(unknown)).build()
        badCommands += command.toBuilder().setAdmission(command.admission.toBuilder().setSideValue(99)).build()
        badCommands += command.toBuilder().clearCorrelationId().build()
        for ((field, _) in command.admission.allFields) {
            val incomplete =
                command.admission
                    .toBuilder()
                    .clearField(field)
                    .build()
            badCommands += command.toBuilder().setAdmission(incomplete).build()
        }
        for (body in badCommands) {
            assertFailsWith<AdmissionMessageException> { BoundedCommandMapper.fromWire(body) }
            assertFailsWith<AdmissionMessageException> { codec.decode(boundedFrame(20, body)) }
        }
        val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, OrderId("O2example"), 4, 2)
        val reply = BoundedResponseMapper.toWire(BoundedTradingReply(17, "ACCEPTED", 640, receipt))
        val badReplies =
            mutableListOf(
                reply.toBuilder().setUnknownFields(unknown).build(),
                reply.toBuilder().setAdmission(reply.admission.toBuilder().setUnknownFields(unknown)).build(),
                WireResponse.getDefaultInstance(),
            )
        for (name in listOf("correlation_id", "code", "applied_log_position")) {
            badReplies += reply.toBuilder().clearField(reply.descriptorForType.findFieldByName(name)).build()
        }
        for (body in badReplies) {
            assertFailsWith<AdmissionMessageException> { BoundedResponseMapper.fromWire(body) }
            assertFailsWith<AdmissionMessageException> { codec.decodeResponse(boundedFrame(21, body)) }
        }
    }

    @Test
    fun `시장가 매수 예산과 매도 수량은 생략 필드를 채우지 않고 보존한다`() {
        val marketIntents =
            listOf(
                OrderIntent(intent.marketId, 1, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(300)),
                OrderIntent(intent.marketId, 1, Side.SELL, OrderType.MARKET, TimeInForce.IOC, null, Quantity(3)),
            )
        for (marketIntent in marketIntents) {
            val command = BoundedTradingCommand.Admit(token, marketIntent)
            assertEquals(BoundedCommandEnvelope(17, command), codec.decode(codec.encode(17, command)))
        }
        val conflicting = marketIntents.first().copy(quantity = Quantity(3))
        assertFailsWith<AdmissionMessageException> {
            codec.decode(codec.encode(17, BoundedTradingCommand.Admit(token, conflicting)))
        }
    }

    @Test
    fun `version3 preserves request token intent and internal execution identity`() {
        val commands =
            listOf(
                BoundedTradingCommand.Admit(token, intent),
                BoundedTradingCommand.Execution(ExecuteAdmission(ClusterLineage(1, 2), intent.marketId, 3, 9)),
                BoundedTradingCommand.Acknowledge(token.userId, 0, 1, 6),
                BoundedTradingCommand.Rotate(token.userId, 0, 1),
                BoundedTradingCommand.Quarantine(100, "STATE_MISMATCH"),
                BoundedTradingCommand.Progress,
            )
        for (command in commands) assertEquals(BoundedCommandEnvelope(17, command), codec.decode(codec.encode(17, command)))
    }

    @Test
    fun `legacy header truncated and concatenated messages do not enter bounded protocol`() {
        val bytes = codec.encode(17, BoundedTradingCommand.Admit(token, intent))
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes.copyOf().also { it[6] = 2 }) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes.copyOf(bytes.size - 1)) }
        assertFailsWith<AdmissionMessageException> { codec.decode(bytes + bytes) }
    }

    @Test
    fun `small accepted and rejected receipts roundtrip without a candidate graph`() {
        val accepted = AdmissionReceipt(AdmissionCode.ACCEPTED, OrderId("O2example"), 4, 2)
        val rejected =
            AdmissionReceipt(
                AdmissionCode.REJECTED,
                reason = OrderAdmissionResult.Reason.INSUFFICIENT_BALANCE,
                insufficientBalance = OrderAdmissionResult.InsufficientBalance(AssetId("USDT"), Amount(200), Amount(300), Amount(100)),
            )
        for (receipt in listOf(accepted, rejected)) {
            val response = BoundedTradingReply(17, receipt.code.name, 640, receipt)
            assertEquals(response, codec.decodeResponse(codec.encode(response)))
        }
    }

    @Test
    fun `4096 byte frame and 3072 byte initialization limits reject limit plus one`() {
        assertEquals(4096, BoundedTradingCodec.MAX_MESSAGE_BYTES)
        assertEquals(3072, BoundedTradingCodec.MAX_MANIFEST_BYTES)
        val maximum = ByteArray(BoundedTradingCodec.MAX_MANIFEST_BYTES) { 1 }
        val decoded = codec.decode(codec.encode(1, BoundedTradingCommand.Initialize(maximum)))
        kotlin.test.assertContentEquals(maximum, (decoded.command as BoundedTradingCommand.Initialize).manifest)
        assertFailsWith<IllegalArgumentException> { codec.encode(1, BoundedTradingCommand.Initialize(maximum + byteArrayOf(1))) }
        val oversized =
            com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand
                .newBuilder()
                .setCorrelationId(
                    1,
                ).setInitializeManifest(
                    com.google.protobuf.ByteString
                        .copyFrom(maximum + byteArrayOf(1)),
                ).build()
                .toByteArray()
        val framed = ByteArray(8 + oversized.size)
        java.nio.ByteBuffer
            .wrap(
                framed,
            ).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putShort(oversized.size.toShort())
            .putShort(20)
            .putShort(87)
            .putShort(3)
        oversized.copyInto(framed, 8)
        assertFailsWith<AdmissionMessageException> { codec.decode(framed) }
        assertFailsWith<AdmissionMessageException> { codec.decode(ByteArray(BoundedTradingCodec.MAX_MESSAGE_BYTES + 1)) }
        assertFailsWith<AdmissionMessageException> { codec.decodeResponse(ByteArray(BoundedTradingCodec.MAX_MESSAGE_BYTES + 1)) }
    }

    private fun boundedFrame(
        kind: Int,
        body: Message,
    ): ByteArray {
        val bytes = ByteArray(BoundedTradingCodec.HEADER_BYTES + body.serializedSize)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(body.serializedSize.toShort())
            .putShort(kind.toShort())
            .putShort(87)
            .putShort(3)
        body.toByteArray().copyInto(bytes, BoundedTradingCodec.HEADER_BYTES)
        return bytes
    }
}
