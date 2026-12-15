package com.exchange.core.trading.request

import com.exchange.core.common.OrderId
import com.exchange.core.trading.request.topology.ClusterLineage
import java.math.BigInteger
import java.util.Base64

/** 고정 길이 숫자를 그대로 encode한다. 시장 문자열 hash나 로컬 시각에 의존하지 않는다. */
object TradingIdentifiers {
    private const val ORDER_BODY_BYTES = 32
    private const val SETTLEMENT_BODY_BYTES = 38
    private val idEncoder = Base64.getUrlEncoder().withoutPadding()
    private val idBuffers = ThreadLocal.withInitial(::IdBuffers)

    private class IdBuffers {
        val orderSource = ByteArray(3 * Long.SIZE_BYTES)
        val orderEncoded = ByteArray(2 + ORDER_BODY_BYTES)
        val settlementSource = ByteArray(3 * Long.SIZE_BYTES + Int.SIZE_BYTES)
        val settlementEncoded = ByteArray(2 + SETTLEMENT_BODY_BYTES)
    }

    /** source lineage와 전역 취소 순번의 192-bit 고정폭 표현이다. */
    fun cancel(
        lineage: ClusterLineage,
        cancelSequence: Long,
    ): String {
        require(cancelSequence > 0)
        val bytes = ByteArray(24)
        writeLong(bytes, 0, lineage.high)
        writeLong(bytes, 8, lineage.low)
        writeLong(bytes, 16, cancelSequence)
        return "C2" +
            java.math
                .BigInteger(1, bytes)
                .toString(36)
                .padStart(38, '0')
    }

    internal fun cancelSequence(
        lineage: ClusterLineage,
        cancelId: String,
    ): Long {
        require(cancelId.length == 40 && cancelId.startsWith("C2"))
        val body = cancelId.substring(2)
        require(body.all { it in '0'..'9' || it in 'a'..'z' })
        val number = BigInteger(body, 36)
        val source = ByteArray(16)
        writeLong(source, 0, lineage.high)
        writeLong(source, 8, lineage.low)
        require(number.shiftRight(64) == BigInteger(1, source))
        val sequence =
            number
                .and(
                    BigInteger.ONE
                        .shiftLeft(64)
                        .subtract(BigInteger.ONE),
                ).longValueExact()
        require(sequence > 0 && cancel(lineage, sequence) == cancelId)
        return sequence
    }

    fun order(
        lineage: ClusterLineage,
        sequence: Long,
    ): OrderId = OrderId(id('O', lineage, sequence))

    /** 검증할 때는 주문 ID 문자열을 다시 만들지 않고 기존 형식과 바이트 단위로 대조한다. */
    fun matchesOrder(
        orderId: OrderId,
        lineage: ClusterLineage,
        sequence: Long,
    ): Boolean {
        val value = orderId.value
        if (sequence <= 0 || value.length != 2 + ORDER_BODY_BYTES || !value.startsWith("O2")) return false
        val body = encodeIdentity(lineage, sequence)
        for (index in 0 until ORDER_BODY_BYTES) {
            if (value[index + 2].code != body[index].toInt()) return false
        }
        return true
    }

    fun reserve(
        lineage: ClusterLineage,
        sequence: Long,
    ): String = id('R', lineage, sequence)

    fun opening(
        lineage: ClusterLineage,
        sequence: Long,
    ): String = id('B', lineage, sequence)

    fun admission(
        lineage: ClusterLineage,
        sequence: Long,
    ): AdmissionIdentifiers {
        val encoded = prefixedIdentity('O', lineage, sequence)
        val orderId = OrderId(String(encoded, Charsets.US_ASCII))
        encoded[0] = 'R'.code.toByte()
        return AdmissionIdentifiers(orderId, String(encoded, Charsets.US_ASCII))
    }

    fun settlement(
        lineage: ClusterLineage,
        marketOrdinal: Int,
        engineSequence: Long,
    ): String {
        require(marketOrdinal >= 0 && engineSequence > 0)
        val buffers = idBuffers.get()
        val source = buffers.settlementSource
        writeLong(source, 0, lineage.high)
        writeLong(source, 8, lineage.low)
        for (index in 0..3) source[16 + index] = (marketOrdinal ushr (24 - index * 8)).toByte()
        writeLong(source, 20, engineSequence)

        val encoded = buffers.settlementEncoded
        val bodyBytes = idEncoder.encode(source, encoded)
        encoded.copyInto(encoded, destinationOffset = 2, endIndex = bodyBytes)
        encoded[0] = 'S'.code.toByte()
        encoded[1] = '2'.code.toByte()
        return String(encoded, 0, 2 + bodyBytes, Charsets.US_ASCII)
    }

    private fun id(
        kind: Char,
        lineage: ClusterLineage,
        sequence: Long,
    ): String = String(prefixedIdentity(kind, lineage, sequence), Charsets.US_ASCII)

    private fun prefixedIdentity(
        kind: Char,
        lineage: ClusterLineage,
        sequence: Long,
    ): ByteArray {
        val encoded = encodeIdentity(lineage, sequence)
        encoded.copyInto(encoded, destinationOffset = 2, endIndex = ORDER_BODY_BYTES)
        encoded[0] = kind.code.toByte()
        encoded[1] = '2'.code.toByte()
        return encoded
    }

    private fun encodeIdentity(
        lineage: ClusterLineage,
        sequence: Long,
    ): ByteArray {
        require(sequence > 0)
        val buffers = idBuffers.get()
        val bytes = buffers.orderSource
        writeLong(bytes, 0, lineage.high)
        writeLong(bytes, 8, lineage.low)
        writeLong(bytes, 16, sequence)
        idEncoder.encode(bytes, buffers.orderEncoded)
        return buffers.orderEncoded
    }

    private fun writeLong(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (index in 0..7) bytes[offset + index] = (value ushr (56 - index * 8)).toByte()
    }
}
