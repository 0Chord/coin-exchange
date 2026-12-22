package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream

internal object BatchRowReader {
    fun readRowSequence(input: CodedInputStream): Long = readRowUnsigned(input).also { require(it > 0) }

    fun readRowUnsigned(input: CodedInputStream): Long {
        val start = input.totalBytesRead
        val value = input.readUInt64()
        require(value >= 0 && input.totalBytesRead - start == CodedOutputStream.computeUInt64SizeNoTag(value))
        return value
    }

    fun readRowText(
        input: CodedInputStream,
        bytes: ByteArray,
        start: Int,
        end: Int,
    ): String {
        val offset = start + input.totalBytesRead
        require(offset < end)
        val low = bytes[offset].toInt() and 255
        val size =
            if (low < 128) {
                low
            } else {
                require(offset + 1 < end)
                val high = bytes[offset + 1].toInt() and 255
                require(high in 1..2)
                (low and 127) + (high shl 7)
            }
        require(size in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
        return OrderWireChecks.text(input.readStringRequireUtf8())
    }
}
