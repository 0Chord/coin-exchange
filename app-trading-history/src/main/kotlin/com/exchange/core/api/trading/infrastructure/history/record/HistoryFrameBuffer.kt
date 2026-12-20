package com.exchange.core.api.trading.infrastructure.history.record

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec.Companion.MAGIC
import java.io.OutputStream
import java.util.Objects
import java.util.zip.CRC32C

/** 인코딩마다 버퍼를 따로 소유한다. 헤더 자리를 남겨 두고 완성된 frame만 복사한다. */
internal class HistoryFrameBuffer(
    maximumValueBytes: Int,
) : OutputStream() {
    private val maximumBodyEnd = maximumValueBytes - Int.SIZE_BYTES
    private var bytes = ByteArray(minOf(maximumBodyEnd, 1_024))
    private var position = HEADER_BYTES

    override fun write(value: Int) {
        reserve(1)
        bytes[position++] = value.toByte()
    }

    override fun write(
        value: ByteArray,
        offset: Int,
        length: Int,
    ) {
        Objects.checkFromIndexSize(offset, length, value.size)
        reserve(length)
        value.copyInto(bytes, position, offset, offset + length)
        position += length
    }

    private fun reserve(length: Int) {
        check(length <= maximumBodyEnd - position) { "history value exceeds its byte limit" }
        val required = position + length
        if (required > bytes.size) {
            bytes = bytes.copyOf(minOf(maximumBodyEnd, maxOf(required, bytes.size * 2)))
        }
    }

    fun finish(
        kind: Int,
        version: Int,
    ): ByteArray {
        val bodyLength = position - HEADER_BYTES
        val checksum = CRC32C().apply { update(bytes, HEADER_BYTES, bodyLength) }.value.toInt()
        val frame = bytes.copyOf(position + Int.SIZE_BYTES)
        putInt(frame, 0, MAGIC)
        putInt(frame, 4, version)
        putInt(frame, 8, kind)
        putInt(frame, 12, bodyLength)
        putInt(frame, position, checksum)
        return frame
    }

    private fun putInt(
        target: ByteArray,
        offset: Int,
        value: Int,
    ) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
