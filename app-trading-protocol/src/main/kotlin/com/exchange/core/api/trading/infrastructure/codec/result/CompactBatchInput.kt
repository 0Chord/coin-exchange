package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.BatchPolicyStamp
import com.exchange.core.common.UserId
import com.exchange.core.trading.request.topology.PolicyStamp
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Message
import com.google.protobuf.Parser

internal class CompactBatchInput(
    private val bytes: ByteArray,
    private val offset: Int,
    private val length: Int,
    private val frames: ResultDeliveryFrame,
) {
    private val input = CodedInputStream.newInstance(bytes, offset, length)

    val isAtEnd: Boolean get() = input.isAtEnd

    fun <T : Message> message(
        parser: Parser<T>,
        descriptor: Descriptor,
    ): T {
        val size = readUnsigned()
        require(size in 1..(length - input.totalBytesRead).toLong())
        val start = offset + input.totalBytesRead
        frames.scan(bytes, start, size.toInt(), descriptor)
        val message = parser.parseFrom(bytes, start, size.toInt())
        input.skipRawBytes(size.toInt())
        return message
    }

    fun readUnsigned(): Long {
        val start = input.totalBytesRead
        val value = input.readUInt64()
        require(value >= 0 && input.totalBytesRead - start == CodedOutputStream.computeUInt64SizeNoTag(value))
        return value
    }

    fun readRelativeTo(value: Long): Long {
        val delta = readDelta()
        require(delta >= -value && delta <= Long.MAX_VALUE - value) { "compact result value exceeds range" }
        return value + delta
    }

    /** Protobuf의 64비트 절삭으로 잘못된 마지막 바이트가 정상 값으로 해석되는 것을 막는다. */
    private fun readDelta(): Long {
        val start = input.totalBytesRead
        val value = input.readSInt64()
        val consumed = input.totalBytesRead - start
        require(
            consumed == CodedOutputStream.computeSInt64SizeNoTag(value) &&
                (consumed != 10 || bytes[offset + input.totalBytesRead - 1] == 1.toByte()),
        )
        return value
    }

    fun readPolicyStamp(first: PolicyStamp): PolicyStamp = BatchPolicyStamp.readWithHash(input, first)

    fun readUserId(): UserId {
        val stringStart = offset + input.totalBytesRead
        require(stringStart < offset + length)
        val firstByte = bytes[stringStart].toInt() and 0xFF
        val userLength =
            if (firstByte < 128) {
                firstByte
            } else {
                require(stringStart + 1 < offset + length)
                val secondByte = bytes[stringStart + 1].toInt() and 0xFF
                require(secondByte in 1..2)
                (firstByte and 0x7F) + 128 * secondByte
            }
        require(userLength in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
        return UserId(ResultWireChecks.text(input.readStringRequireUtf8()))
    }
}
