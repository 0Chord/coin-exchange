package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchBatch
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPRESSED_BATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_MESSAGE_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SCHEMA
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.VERSION_OFFSET
import com.exchange.core.api.trading.infrastructure.codec.requirePolicyCode
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import com.google.protobuf.WireFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class OrderDeliveryFrame(
    private val inputContractVersion: Int,
) {
    fun frame(
        kind: Int,
        message: Message,
        schema: Int = SCHEMA,
        version: Int = inputContractVersion,
        maxBytes: Int = MAX_MESSAGE_BYTES,
        compress: Boolean = false,
    ): ByteArray {
        val size = message.serializedSize
        require(size in 1..maxBytes - HEADER_BYTES) { "split message exceeds frame limit" }
        val frameLength = HEADER_BYTES + size
        val bytes = if (compress) SplitBatchCompression.rawBuffer(frameLength) else ByteArray(frameLength)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(size.toShort())
            .putShort(kind.toShort())
            .putShort(schema.toShort())
            .putShort(version.toShort())
        val output = CodedOutputStream.newInstance(bytes, HEADER_BYTES, size)
        message.writeTo(output)
        output.checkNoSpaceLeft()
        if (!compress) return bytes

        val compressed =
            SplitBatchCompression.compress(bytes, HEADER_BYTES, size, Short.SIZE_BYTES) ?: return bytes.copyOf(frameLength)
        ByteBuffer
            .wrap(compressed)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0, (compressed.size - HEADER_BYTES).toShort())
            .putShort(VERSION_OFFSET, COMPRESSED_BATCH_VERSION.toShort())
            .putShort(HEADER_BYTES, size.toShort())
        return compressed
    }

    fun readCommandBody(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitDeliveryCommand {
        scanContractFields(bytes, offset, length, SplitDeliveryCommand.getDescriptor())
        return SplitDeliveryCommand.parser().parseFrom(bytes, offset, length)
    }

    fun readCompressedDispatchBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitDeliveryCommand {
        require(length > Short.SIZE_BYTES) { "compressed dispatch body is missing" }
        val plainLength =
            ByteBuffer
                .wrap(bytes, offset, Short.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .short
                .toInt() and 65535
        require(plainLength in length + 1..MAX_BODY_BYTES) { "invalid compressed dispatch body length" }
        val plain = SplitBatchCompression.rawBuffer(plainLength)
        SplitBatchCompression.decompress(bytes, offset + Short.SIZE_BYTES, length - Short.SIZE_BYTES, plain, 0, plainLength)
        val command = readCommandBody(plain, 0, plainLength)
        require(command.hasApplyBatch() && command.applyBatch.entriesCount in SplitBatchCompression.MIN_ENTRIES..MAX_BATCH_ENTRIES) {
            "invalid compressed dispatch batch"
        }
        return command
    }

    fun validate(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
        version: Int = inputContractVersion,
    ) {
        require(offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES && offset <= bytes.size - length) {
            "invalid split frame bounds"
        }
        val header = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        require(
            (header.short.toInt() and 65535) == length - HEADER_BYTES && (header.short.toInt() and 65535) == kind &&
                (header.short.toInt() and 65535) == SCHEMA && (header.short.toInt() and 65535) == version,
        ) { "unsupported split header" }
    }

    /** v1의 기존 해석은 유지하고 v2는 문자열·enum·타입까지 한 번의 스캔에서 검증한다. */
    fun scanContractFields(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        descriptor: Descriptor,
    ) {
        val input = CodedInputStream.newInstance(bytes, offset, length)

        fun visit(type: Descriptor) {
            val seen = BooleanArray(type.fields.size)
            val oneofs = BooleanArray(type.oneofs.size)
            var dispatchEntries = 0
            while (!input.isAtEnd) {
                val tag = input.readTag()
                require(tag != 0)
                val field = requireNotNull(type.findFieldByNumber(WireFormat.getTagFieldNumber(tag))) { "unknown split field" }
                val newer =
                    when (type.name) {
                        "SplitDeliveryCommand" -> {
                            field.name == "cancel" || field.name == "apply_batch" || field.name == "apply_policy"
                        }

                        "SplitDeliveryReply" -> {
                            field.name == "cancellation" || field.name == "settlement_progress" ||
                                field.name == "policy"
                        }

                        "SplitDispatch" -> {
                            field.number >= 9
                        }

                        "BoundedOrderCommand" -> {
                            field.number >= 16
                        }

                        "BoundedAdmissionReceipt" -> {
                            field.name == "policy_stamp"
                        }

                        "SplitFeePolicy" -> {
                            field.name == "tier_id"
                        }

                        "SplitMarketContext" -> {
                            field.name == "policy_context"
                        }

                        else -> {
                            false
                        }
                    }
                require(inputContractVersion == 2 || !newer) { "new fields require split wire contract 2" }
                if (type.name == "SplitDispatchBatch") {
                    require(++dispatchEntries <= MAX_BATCH_ENTRIES) { "dispatch batch exceeds entry limit" }
                }
                val policyCode = field.name == "order_policy_code"
                if ((inputContractVersion == 2 || policyCode) && !field.isRepeated) {
                    require(!seen[field.index]) { "duplicate split field" }
                    seen[field.index] = true
                    field.containingOneof?.let {
                        require(!oneofs[it.index]) { "duplicate split oneof" }
                        oneofs[it.index] = true
                    }
                }
                val wireType = WireFormat.getTagWireType(tag)
                if (inputContractVersion == 2 || policyCode) {
                    require(wireType == field.liteType.wireType) { "wrong split field wire type" }
                }
                when {
                    policyCode -> {
                        input.requirePolicyCode()
                    }

                    field.javaType == JavaType.MESSAGE && wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                        val size = input.readRawVarint32()
                        require(size in 0..MAX_MESSAGE_BYTES)
                        val old = input.pushLimit(size)
                        visit(field.messageType)
                        require(input.bytesUntilLimit == 0)
                        input.popLimit(old)
                    }

                    inputContractVersion == 2 && field.javaType == JavaType.STRING -> {
                        OrderWireChecks.text(input.readStringRequireUtf8())
                    }

                    inputContractVersion == 2 && field.javaType == JavaType.ENUM -> {
                        val value = input.readInt64()
                        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "split enum overflows" }
                        require(field.enumType.findValueByNumber(value.toInt()) != null) { "unknown split enum" }
                    }

                    inputContractVersion == 2 && (field.javaType == JavaType.INT || field.javaType == JavaType.BOOLEAN) -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        val value = input.readInt64()
                        if (field.javaType == JavaType.BOOLEAN) {
                            require(value == 0L || value == 1L) { "invalid split boolean" }
                        } else {
                            require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "split int32 overflows" }
                        }
                    }

                    else -> {
                        require(input.skipField(tag))
                    }
                }
            }
        }
        visit(descriptor)
    }
}
