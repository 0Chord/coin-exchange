package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.readNonNegativeCode
import com.exchange.core.api.trading.infrastructure.codec.requirePolicyCode
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.INDEPENDENT_SEQUENCES_FLAG
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.LZ4_FLAG
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_MESSAGE_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_RESULT_EVENTS
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.SCHEMA
import com.exchange.core.trading.policy.PolicyCodec
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import com.google.protobuf.WireFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class ResultDeliveryFrame(
    private val inputContractVersion: Int,
) {
    fun frame(
        kind: Int,
        message: Message,
        compress: Boolean = false,
    ): ByteArray = frame(kind, message.serializedSize, compress, descriptor = message.descriptorForType, writeBody = message::writeTo)

    inline fun frame(
        kind: Int,
        size: Int,
        compress: Boolean,
        compactFormat: CompactResultFormat? = null,
        independentSequences: Boolean = false,
        descriptor: Descriptor? = null,
        writeBody: (CodedOutputStream) -> Unit,
    ): ByteArray {
        require(size in 1..MAX_BODY_BYTES) { "result message exceeds frame limit" }
        val frameLength = HEADER_BYTES + size
        val sequenceFlag = if (independentSequences) INDEPENDENT_SEQUENCES_FLAG else 0
        val bytes = if (compress) SplitBatchCompression.rawBuffer(frameLength) else ByteArray(frameLength)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(SCHEMA.toShort())
            .putShort(inputContractVersion.toShort())
            .putShort(kind.toShort())
            .putShort(((compactFormat?.plainFlag ?: 0) or sequenceFlag).toShort())
            .putInt(size)
        val output = CodedOutputStream.newInstance(bytes, HEADER_BYTES, size)
        writeBody(output)
        output.checkNoSpaceLeft()
        if (descriptor != null) scan(bytes, HEADER_BYTES, size, descriptor)
        if (!compress) return bytes
        val compressed =
            SplitBatchCompression.compress(bytes, HEADER_BYTES, size, Int.SIZE_BYTES) ?: return bytes.copyOf(frameLength)
        ByteBuffer
            .wrap(compressed)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(
                6,
                ((compactFormat?.compressedFlag ?: LZ4_FLAG) or sequenceFlag).toShort(),
            ).putInt(8, compressed.size - HEADER_BYTES)
            .putInt(HEADER_BYTES, size)
        return compressed
    }

    fun readCommandBody(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitResultCommand {
        scan(bytes, offset, length, SplitResultCommand.getDescriptor())
        return SplitResultCommand.parser().parseFrom(bytes, offset, length)
    }

    fun readCompressedBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitResultCommand {
        val plainLength = expandedLength(bytes, offset, length, MAX_BODY_BYTES)
        val plain = SplitBatchCompression.rawBuffer(plainLength)
        SplitBatchCompression.decompress(bytes, offset + Int.SIZE_BYTES, length - Int.SIZE_BYTES, plain, 0, plainLength)
        val command = readCommandBody(plain, 0, plainLength)
        require(command.hasApplyBatch() && command.applyBatch.resultsCount in SplitBatchCompression.MIN_ENTRIES..MAX_BATCH_ENTRIES) {
            "invalid compressed result batch"
        }
        return command
    }

    fun expandedLength(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        maxBodyBytes: Int,
    ): Int {
        require(inputContractVersion == 2 && length > Int.SIZE_BYTES) { "invalid compressed result body" }
        val plainLength = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN).int
        require(plainLength in length + 1..maxBodyBytes) { "invalid expanded result length" }
        return plainLength
    }

    fun validate(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
        descriptor: Descriptor,
    ) {
        require(frameFlags(bytes, offset, length, kind) == 0) { "unsupported result flags" }
        scan(bytes, offset + HEADER_BYTES, length - HEADER_BYTES, descriptor)
    }

    fun frameFlags(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
    ): Int {
        require(offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES && offset <= bytes.size - length)
        val header = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        require(
            (header.short.toInt() and 65535) == SCHEMA && (header.short.toInt() and 65535) == inputContractVersion &&
                (header.short.toInt() and 65535) == kind,
        ) { "unsupported result header" }
        val flags = header.short.toInt() and 65535
        require(header.int == length - HEADER_BYTES) { "invalid result body length" }
        return flags
    }

    /** 생성 parser가 목록이나 긴 문자열을 할당하기 전에 크기·중복·타입을 제한한다. */
    fun scan(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        descriptor: Descriptor,
    ) {
        val input = CodedInputStream.newInstance(bytes, offset, length)
        input.setSizeLimit(MAX_MESSAGE_BYTES)

        fun visit(
            type: Descriptor,
            depth: Int,
        ) {
            require(depth <= 16)
            val counts = IntArray(type.fields.size)
            val oneofs = BooleanArray(type.oneofs.size)
            while (!input.isAtEnd) {
                val tag = input.readTag()
                require(tag != 0)
                val field = requireNotNull(type.findFieldByNumber(WireFormat.getTagFieldNumber(tag))) { "unknown result field" }
                if (type.name == "SplitResultCommand" && field.name == "apply_batch") require(inputContractVersion == 2)
                counts[field.index]++
                if (field.isRepeated) {
                    val maximum =
                        when (field.name) {
                            "results" -> MAX_BATCH_ENTRIES
                            "effects" -> MAX_RESULT_EVENTS + 1
                            else -> MAX_RESULT_EVENTS
                        }
                    require(counts[field.index] <= maximum) { "result repeated field exceeds bound" }
                } else {
                    require(counts[field.index] == 1) { "duplicate result field" }
                    field.containingOneof?.let {
                        require(!oneofs[it.index]) { "duplicate result oneof" }
                        oneofs[it.index] = true
                    }
                }
                val wireType = WireFormat.getTagWireType(tag)
                when (field.javaType) {
                    JavaType.MESSAGE -> {
                        require(wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                        val size = input.readRawVarint32()
                        require(size in 1..MAX_MESSAGE_BYTES)
                        val old = input.pushLimit(size)
                        visit(field.messageType, depth + 1)
                        require(input.bytesUntilLimit == 0)
                        input.popLimit(old)
                    }

                    JavaType.BYTE_STRING -> {
                        require(inputContractVersion == 2 && field.name == "policy_context")
                        require(wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                        val size = input.readRawVarint32()
                        require(size in 1..PolicyCodec.MAX_CONTEXT_BYTES)
                        input.skipRawBytes(size)
                    }

                    JavaType.STRING -> {
                        require(wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                        val size = input.readRawVarint32()
                        require(size in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
                        input.skipRawBytes(size)
                    }

                    JavaType.ENUM -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        val minimum = if (inputContractVersion == 1) 0L else 1L
                        val value = input.readNonNegativeCode("result enum", minimum)
                        require(value != 0 && field.enumType.findValueByNumber(value) != null) { "unknown result enum" }
                    }

                    JavaType.LONG -> {
                        if (field.type == FieldDescriptor.Type.FIXED64) {
                            require(wireType == WireFormat.WIRETYPE_FIXED64)
                            input.readFixed64()
                        } else {
                            require(wireType == WireFormat.WIRETYPE_VARINT)
                            input.readInt64()
                        }
                    }

                    JavaType.INT, JavaType.BOOLEAN -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        if (field.name == "order_policy_code") {
                            input.requirePolicyCode()
                            continue
                        }
                        val value = input.readInt64()
                        if (field.javaType == JavaType.BOOLEAN) {
                            require(value == 0L || value == 1L)
                        } else {
                            require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                        }
                    }

                    else -> {
                        throw IllegalArgumentException("unsupported result field type")
                    }
                }
            }
        }
        visit(descriptor, 0)
    }
}
