package com.exchange.core.api.trading.infrastructure.codec.bounded

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.order.TimeInForce
import com.google.protobuf.Message
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand as WireCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingReply as WireResponse

private val splitOnlyLimitDurations = setOf(TimeInForce.FOK, TimeInForce.GTD)

class BoundedTradingCodec {
    fun encode(
        correlationId: Long,
        command: BoundedTradingCommand,
    ): ByteArray {
        require(command !is BoundedTradingCommand.Admit || command.intent.timeInForce !in splitOnlyLimitDurations) {
            "FOK and GTD require split input contract 2"
        }
        return frame(COMMAND_KIND, BoundedCommandMapper.toWire(correlationId, command))
    }

    fun decode(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): BoundedCommandEnvelope =
        AdmissionMessageFormat.readValues {
            validate(bytes, offset, length, COMMAND_KIND)
            val wire = WireCommand.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            val envelope = BoundedCommandMapper.fromWire(wire)
            val admission = envelope.command as? BoundedTradingCommand.Admit
            require(admission == null || admission.intent.timeInForce !in splitOnlyLimitDurations) {
                "FOK and GTD require split input contract 2"
            }
            envelope
        }

    fun encode(response: BoundedTradingReply): ByteArray = frame(RESPONSE_KIND, BoundedResponseMapper.toWire(response))

    fun decodeResponse(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): BoundedTradingReply =
        AdmissionMessageFormat.readValues {
            validate(bytes, offset, length, RESPONSE_KIND)
            val w = WireResponse.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            BoundedResponseMapper.fromWire(w)
        }

    private fun frame(
        kind: Int,
        message: Message,
    ): ByteArray {
        val size = message.serializedSize
        require(size in 1..MAX_BODY_BYTES)
        return ByteArray(HEADER_BYTES + size).also { bytes ->
            ByteBuffer
                .wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort(size.toShort())
                .putShort(kind.toShort())
                .putShort(87)
                .putShort(3)
            val output =
                com.google.protobuf.CodedOutputStream
                    .newInstance(bytes, HEADER_BYTES, size)
            message.writeTo(output)
            output.checkNoSpaceLeft()
        }
    }

    private fun validate(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
    ) {
        require(offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES && offset <= bytes.size - length)
        val b = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        require(
            (b.short.toInt() and 65535) == length - HEADER_BYTES && (b.short.toInt() and 65535) == kind &&
                (b.short.toInt() and 65535) == 87 && (b.short.toInt() and 65535) == 3,
        ) { "unsupported bounded header" }
    }

    companion object {
        const val HEADER_BYTES = 8
        const val MAX_BODY_BYTES = 4_096 - HEADER_BYTES
        const val MAX_MESSAGE_BYTES = HEADER_BYTES + MAX_BODY_BYTES
        const val MAX_MANIFEST_BYTES = 3_072
        private const val COMMAND_KIND = 20
        private const val RESPONSE_KIND = 21
    }
}
